// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.ai.MobileChatText;
import com.checkba.util.AppLocale;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for OwnAiProvider.hasImageModel, OfficialImagePermits (replay, concurrency, expiry,
 * scope mismatch, restart, zero log leaks), and OfficialImageConfirmation (cards, all 20 locales,
 * free text, multi-select, wording rules).
 */
class OfficialImageConfirmationAndPermitsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private ListAppender<ILoggingEvent> logAppender;
    private Level previousRootLevel;

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advance(Duration d) {
            now.updateAndGet(t -> t.plus(d));
        }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    @BeforeEach
    void setUp() {
        LangText.reset();
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        previousRootLevel = root.getLevel();
        logAppender = new ListAppender<>();
        logAppender.start();
        root.setLevel(Level.DEBUG);
        root.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
        Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        root.detachAppender(logAppender);
        root.setLevel(previousRootLevel);
        if (logAppender != null) logAppender.stop();
    }

    @Test
    void ownAiProviderHasImageModelMatchesContract() {
        assertTrue(OwnAiProvider.OPENROUTER.hasImageModel());
        assertFalse(OwnAiProvider.DEEPSEEK.hasImageModel());
        assertFalse(OwnAiProvider.CLAUDE.hasImageModel());
        assertFalse(OwnAiProvider.OPENAI.hasImageModel());
        assertFalse(OwnAiProvider.CUSTOM.hasImageModel());

        assertTrue(OwnAiProvider.hasImageModel("openrouter"));
        assertFalse(OwnAiProvider.hasImageModel("deepseek"));
        assertFalse(OwnAiProvider.hasImageModel("claude"));
        assertFalse(OwnAiProvider.hasImageModel("openai"));
        assertFalse(OwnAiProvider.hasImageModel("custom"));
        assertFalse(OwnAiProvider.hasImageModel("claude-plan"));
        assertFalse(OwnAiProvider.hasImageModel("chatgpt-plan"));
        assertFalse(OwnAiProvider.hasImageModel(null));
    }

    @Test
    void permitsEnforceSingleUseConcurrencyExpiryScopeBindingRestartAndNoLogs() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        OfficialImagePermits permits = new OfficialImagePermits(clock);

        OfficialImagePermits.Scope deckScope = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-1", "deepseek", "年度汇报", 0L, "report", "商务", "zh");
        assertNotNull(deckScope.contentDigest());
        assertEquals(64, deckScope.contentDigest().length());
        assertFalse(deckScope.toString().contains(deckScope.contentDigest()),
                "Scope.toString must never include contentDigest");

        // 1. Issue & single consume + replay blocked
        String p1 = permits.issue(deckScope);
        assertNotNull(p1);
        assertTrue(p1.length() >= 40, "32-byte random permit token expected");
        assertTrue(permits.consume(p1, deckScope));
        assertFalse(permits.consume(p1, deckScope), "replaying same permit must fail");

        // 2. Concurrent consume: 16 threads race on same permit -> EXACTLY 1 succeeds
        String pConcurrent = permits.issue(deckScope);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            CountDownLatch ready = new CountDownLatch(16);
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger wins = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try { go.await(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                    if (permits.consume(pConcurrent, deckScope)) {
                        wins.incrementAndGet();
                    }
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) f.get();
            assertEquals(1, wins.get(), "concurrent consume must succeed exactly once");
        } finally {
            pool.shutdownNow();
        }

        // 3. Expiry at 30 minutes
        String pExp = permits.issue(deckScope);
        clock.advance(Duration.ofMinutes(30));
        assertFalse(permits.consume(pExp, deckScope), "permit must expire after 30 minutes");

        // 4. Topic changed -> fails AND burns permit so original scope also fails afterwards
        String pTopic = permits.issue(deckScope);
        OfficialImagePermits.Scope changedTopic = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-1", "deepseek", "改了主题", 0L, "report", "商务", "zh");
        assertFalse(permits.consume(pTopic, changedTopic));
        assertFalse(permits.consume(pTopic, deckScope), "mismatch must burn permit (remove-before-compare)");

        // 5. Switched account -> fails and burns
        String pAccount = permits.issue(deckScope);
        OfficialImagePermits.Scope switchedAccount = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-1", "claude", "年度汇报", 0L, "report", "商务", "zh");
        assertFalse(permits.consume(pAccount, switchedAccount));
        assertFalse(permits.consume(pAccount, deckScope));

        // 6. Switched conversation -> fails and burns
        String pConv = permits.issue(deckScope);
        OfficialImagePermits.Scope switchedConv = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-2", "deepseek", "年度汇报", 0L, "report", "商务", "zh");
        assertFalse(permits.consume(pConv, switchedConv));
        assertFalse(permits.consume(pConv, deckScope));

        // 7. Switched user / project / action -> fails
        String pUser = permits.issue(deckScope);
        assertFalse(permits.consume(pUser, OfficialImagePermits.Scope.forDeck(
                99L, 20L, "conv-1", "deepseek", "年度汇报", 0L, "report", "商务", "zh")));
        String pProj = permits.issue(deckScope);
        assertFalse(permits.consume(pProj, OfficialImagePermits.Scope.forDeck(
                10L, 99L, "conv-1", "deepseek", "年度汇报", 0L, "report", "商务", "zh")));
        String pAct = permits.issue(deckScope);
        assertFalse(permits.consume(pAct, new OfficialImagePermits.Scope(
                10L, 20L, "conv-1", OfficialImagePermits.Action.IMAGE, "deepseek", deckScope.contentDigest())));

        // 8. Backend restart (fresh instance) -> previous permit invalid
        String pRestart = permits.issue(deckScope);
        OfficialImagePermits afterRestart = new OfficialImagePermits(clock);
        assertFalse(afterRestart.consume(pRestart, deckScope));

        // 9. Zero log leaks of permit IDs or SHA-256 content digests
        List<String> secrets = List.of(p1, pConcurrent, pExp, pTopic, pAccount, pConv, pRestart, deckScope.contentDigest());
        for (ILoggingEvent ev : List.copyOf(logAppender.list)) {
            String msg = ev.getFormattedMessage();
            for (String s : secrets) {
                assertFalse(msg.contains(s), "Permit ID or digest leaked into log: " + ev.getLoggerName());
            }
        }
    }

    @Test
    void confirmationCardMatchesExactShapeLabelsDescriptionsTopicTruncationAndWording() throws Exception {
        String longTopic = "一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十超长尾巴";
        assertTrue(longTopic.length() > 40);

        // Deck card (zh-CN): 3 buttons, exact wording
        AskUserQuestion deckZh = AppLanguageScope.call("zh-CN", () ->
                OfficialImageConfirmation.question(OfficialImageConfirmation.TOOL_PPTX_GENERATE,
                        "{\"topic\":\"" + longTopic + "\"}", "openai", "ask-deck-1"));
        assertFalse(deckZh.allowOther());
        assertFalse(deckZh.multiSelect());
        assertEquals("official_image", deckZh.confirmKind());
        assertEquals(3, deckZh.options().size());
        assertEquals("用官方 AI 做这一次（从余额扣费）", deckZh.options().get(0).label());
        assertEquals("这次的内容会发给官方 AI；只对这一次有效", deckZh.options().get(0).description());
        assertEquals("换账户", deckZh.options().get(1).label());
        assertEquals("打开设置，由你来选；现在什么都不会改", deckZh.options().get(1).description());
        assertEquals("让 AI 在打开的 PPT 里逐页写", deckZh.options().get(2).label());
        assertEquals("用你自己的账户，没有 AI 配图", deckZh.options().get(2).description());
        assertTrue(deckZh.question().contains("用你自己的 OpenAI 账户，暂时不能在这里生成图片"),
                "must use non-misleading wording: " + deckZh.question());
        assertFalse(deckZh.question().contains("没有图片模型"), "must NOT claim provider lacks image model");
        assertFalse(deckZh.question().contains("超长尾巴"), "topic must be truncated at 40 chars");
        assertFalse(deckZh.question().contains("¥") || deckZh.question().contains("$"), "must not state money amounts");

        JsonNode eventJson = JSON.readTree(deckZh.toEventJson());
        assertFalse(eventJson.path("allowOther").asBoolean(true));
        assertFalse(eventJson.path("multiSelect").asBoolean(true));
        assertEquals("official_image", eventJson.path("confirmKind").asText());
        assertTrue(deckZh.toMarkup().contains("confirm=\"official_image\""));
        assertTrue(deckZh.toMarkup().contains("other=\"false\""));

        // Deck card (en-US): exact English labels
        AskUserQuestion deckEn = AppLanguageScope.call("en-US", () ->
                OfficialImageConfirmation.question(OfficialImageConfirmation.TOOL_PPTX_GENERATE,
                        "{\"topic\":\"Annual review\"}", "openai", "ask-deck-2"));
        assertEquals("Use Official AI once (charged to balance)", deckEn.options().get(0).label());
        assertEquals("Switch account", deckEn.options().get(1).label());
        assertEquals("Let AI write it slide by slide", deckEn.options().get(2).label());

        // Image card: 2 buttons only
        AskUserQuestion imgZh = AppLanguageScope.call("zh-CN", () ->
                OfficialImageConfirmation.question(OfficialImageConfirmation.TOOL_IMAGE_GENERATE,
                        "{\"requestKey\":\"k1\",\"prompt\":\"a gavel\"}", "deepseek", "ask-img-1"));
        assertEquals(2, imgZh.options().size());
        assertEquals("official_image", imgZh.confirmKind());
        assertFalse(imgZh.allowOther());
        assertEquals("用官方 AI 做这一次（从余额扣费）", imgZh.options().get(0).label());
        assertEquals("换账户", imgZh.options().get(1).label());
        assertTrue(imgZh.question().contains("用你自己的 DeepSeek 账户，暂时不能在这里生成图片"));
        assertFalse(imgZh.question().contains("没有图片模型"));
    }

    @Test
    void parseAnswerRecognizesAll20LocalesAndRejectsFreeTextMultiSelectAndDestructiveRun() {
        for (AppLocale locale : AppLocale.values()) {
            AskUserQuestion q = AppLanguageScope.call(locale.code(), () ->
                    OfficialImageConfirmation.question(OfficialImageConfirmation.TOOL_PPTX_GENERATE,
                            "{\"topic\":\"test\"}", "deepseek", "ask-" + locale.slug()));
            assertEquals(3, q.options().size(), "locale " + locale.code());

            MobileChatText.Question mq = MobileChatText.question(q.toMarkup());
            assertNotNull(mq, "markup parseable for " + locale.code());

            assertEquals(OfficialImageConfirmation.Choice.USE_OFFICIAL_ONCE,
                    OfficialImageConfirmation.parseAnswer(mq.answer(q.options().get(0).label()), true),
                    "Button 1 must match in " + locale.code());
            assertEquals(OfficialImageConfirmation.Choice.SWITCH_ACCOUNT,
                    OfficialImageConfirmation.parseAnswer(mq.answer(q.options().get(1).label()), true),
                    "Button 2 must match in " + locale.code());
            assertEquals(OfficialImageConfirmation.Choice.SLIDE_BY_SLIDE,
                    OfficialImageConfirmation.parseAnswer(mq.answer(q.options().get(2).label()), true),
                    "Button 3 must match on deck in " + locale.code());
            assertEquals(OfficialImageConfirmation.Choice.INVALID,
                    OfficialImageConfirmation.parseAnswer(mq.answer(q.options().get(2).label()), false),
                    "Button 3 must be rejected on image_generate_asset in " + locale.code());
        }

        // Free text / Other / multi-select / destructive "执行" / "Run" / plain text -> INVALID
        assertEquals(OfficialImageConfirmation.Choice.INVALID,
                OfficialImageConfirmation.parseAnswer(
                        "<ask_user_answer id=\"ask-1\">\nQuestion: q\nSelected:\n- 用官方 AI 做这一次（从余额扣费）\nOther: extra\n</ask_user_answer>",
                        true));
        assertEquals(OfficialImageConfirmation.Choice.INVALID,
                OfficialImageConfirmation.parseAnswer(
                        "<ask_user_answer id=\"ask-1\">\nQuestion: q\nSelected:\n- 用官方 AI 做这一次（从余额扣费）\n- 换账户\n</ask_user_answer>",
                        true));
        assertEquals(OfficialImageConfirmation.Choice.INVALID,
                OfficialImageConfirmation.parseAnswer(
                        "<ask_user_answer id=\"ask-1\">\nQuestion: q\nSelected:\n- 执行\n</ask_user_answer>",
                        true));
        assertEquals(OfficialImageConfirmation.Choice.INVALID,
                OfficialImageConfirmation.parseAnswer(
                        "<ask_user_answer id=\"ask-1\">\nQuestion: q\nSelected:\n- Run\n</ask_user_answer>",
                        true));
        assertEquals(OfficialImageConfirmation.Choice.INVALID,
                OfficialImageConfirmation.parseAnswer("帮我改一下别的文件", true));
        assertEquals(OfficialImageConfirmation.Choice.INVALID,
                OfficialImageConfirmation.parseAnswer(null, true));
    }

    @Test
    void parseAnswerToleratesSpacingAndStaysFastOnLongWhitespace() {
        assertEquals(OfficialImageConfirmation.Choice.SWITCH_ACCOUNT,
                OfficialImageConfirmation.parseAnswer("Selected:\r\n-\t 换账户 \t\r\n</ask_user_answer>", true));
        assertEquals(OfficialImageConfirmation.Choice.INVALID,
                OfficialImageConfirmation.parseAnswer("Selected:\n-   \n</ask_user_answer>", true));

        String blanks = "\t".repeat(200_000);
        for (String line : List.of("-" + blanks + "x" + blanks + "x", "-a" + blanks + "x")) {
            assertEquals(OfficialImageConfirmation.Choice.INVALID,
                    assertTimeoutPreemptively(Duration.ofSeconds(5),
                            () -> OfficialImageConfirmation.parseAnswer("Selected:\n" + line, true)));
        }
    }

    @Test
    void requiresConfirmationAndNotesFollowContract() {
        OwnAiAccounts accounts = new OwnAiAccounts();
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("sk-ds", null),
                "openrouter", new OwnAiAccounts.Account("sk-or", null)
        ));
        Map<String, String> db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true);
        OwnAiRouting routing = new OwnAiRouting(accounts, selection);

        // Official AI -> never asks
        assertFalse(OfficialImageConfirmation.requiresConfirmation("pptx_generate", routing));
        assertFalse(OfficialImageConfirmation.requiresConfirmation("image_generate_asset", routing));

        // OpenRouter -> has image model -> never asks
        db.put(OwnAiSelection.KEY_ACTIVE, "openrouter");
        assertFalse(OfficialImageConfirmation.requiresConfirmation("pptx_generate", routing));
        assertFalse(OfficialImageConfirmation.requiresConfirmation("image_generate_asset", routing));

        // DeepSeek -> asks for pptx_generate & new image_generate_asset; skips existing requestKey
        db.put(OwnAiSelection.KEY_ACTIVE, "deepseek");
        assertTrue(OfficialImageConfirmation.requiresConfirmation("pptx_generate", routing));
        assertTrue(OfficialImageConfirmation.requiresConfirmation("image_generate_asset",
                "{\"requestKey\":\"k_new\"}", routing, k -> false));
        assertFalse(OfficialImageConfirmation.requiresConfirmation("image_generate_asset",
                "{\"requestKey\":\"k_existing\"}", routing, "k_existing"::equals));
        assertFalse(OfficialImageConfirmation.requiresConfirmation("pptx_outline", routing));
        assertFalse(OfficialImageConfirmation.requiresConfirmation("pptx_export_editable", routing));

        // Wording check on notes & refusals
        for (String text : List.of(
                OfficialImageConfirmation.switchAccountNote(),
                OfficialImageConfirmation.slideBySlideNote(),
                OfficialImageConfirmation.cancelledNote(),
                OfficialImageConfirmation.cardNoLongerValidNote(),
                OfficialImageConfirmation.nonInteractiveRefusal("openai"),
                OfficialImageConfirmation.outlineOrEditableRefusal("openai"),
                OfficialImageConfirmation.permitInvalidMessage(),
                OfficialImageConfirmation.retryImageRequiredMessage("openai"))) {
            assertFalse(text.isBlank());
            assertFalse(text.contains("没有图片模型"), "Must not claim provider lacks image model: " + text);
        }
        assertTrue(OfficialImageConfirmation.outlineOrEditableRefusal("openai").contains("要用官方 AI，请先生成整份 PPT 或换账户"));
    }

    @Test
    void all20LocaleLabelsAndDescriptionsMatchFrontend03bff1b3aVerbatim() {
        Map<String, List<String>> expected = Map.ofEntries(
                Map.entry("ar-SA", List.of(
                        "استخدام الذكاء الاصطناعي الرسمي هذه المرة (يُخصم من الرصيد)",
                        "سيُرسل محتوى هذا الطلب إلى الذكاء الاصطناعي الرسمي؛ صالح لهذه المرة فقط",
                        "تبديل الحساب",
                        "يفتح الإعدادات لتختار بنفسك؛ لن يتغير شيء الآن")),
                Map.entry("de-DE", List.of(
                        "Einmalig offizielle KI nutzen (über Guthaben)",
                        "Der Inhalt dieser Anfrage wird an die offizielle KI gesendet; gilt nur für dieses eine Mal",
                        "Konto wechseln",
                        "Öffnet die Einstellungen zur Auswahl; jetzt wird noch nichts geändert")),
                Map.entry("el-GR", List.of(
                        "Χρήση επίσημου AI αυτή τη φορά (χρέωση από υπόλοιπο)",
                        "Το περιεχόμενο αυτού του αιτήματος θα σταλεί στο επίσημο AI· ισχύει μόνο για αυτή τη φορά",
                        "Αλλαγή λογαριασμού",
                        "Ανοίγει τις Ρυθμίσεις για να επιλέξετε· τίποτα δεν αλλάζει ακόμη")),
                Map.entry("en-US", List.of(
                        "Use Official AI once (charged to balance)",
                        "This request’s content will be sent to Official AI; valid for this one time only",
                        "Switch account",
                        "Open Settings so you can choose; nothing changes right now")),
                Map.entry("es-ES", List.of(
                        "Usar la IA oficial esta vez (se descuenta del saldo)",
                        "El contenido de esta solicitud se enviará a la IA oficial; solo es válido para esta vez",
                        "Cambiar de cuenta",
                        "Abre Ajustes para que elijas; no se cambiará nada ahora mismo")),
                Map.entry("fr-FR", List.of(
                        "Utiliser l’IA officielle cette fois (débité du solde)",
                        "Le contenu de cette demande sera envoyé à l’IA officielle ; valable uniquement cette fois-ci",
                        "Changer de compte",
                        "Ouvre les Paramètres pour vous laisser choisir ; rien n’est modifié pour l’instant")),
                Map.entry("hi-IN", List.of(
                        "इस बार आधिकारिक AI उपयोग करें (शेष राशि से शुल्क)",
                        "इस अनुरोध की सामग्री आधिकारिक AI को भेजी जाएगी; केवल इसी एक बार के लिए मान्य",
                        "खाता बदलें",
                        "चुनने के लिए सेटिंग्स खोलता है; अभी कुछ नहीं बदलेगा")),
                Map.entry("id-ID", List.of(
                        "Gunakan AI resmi kali ini (dipotong dari saldo)",
                        "Konten permintaan ini akan dikirim ke AI resmi; hanya berlaku untuk kali ini",
                        "Ganti akun",
                        "Membuka Pengaturan agar Anda memilih sendiri; belum ada yang diubah sekarang")),
                Map.entry("it-IT", List.of(
                        "Usa l’AI ufficiale questa volta (addebitato dal saldo)",
                        "Il contenuto di questa richiesta sarà inviato all’AI ufficiale; valido solo per questa volta",
                        "Cambia account",
                        "Apre le Impostazioni per farti scegliere; per ora non cambia nulla")),
                Map.entry("ja-JP", List.of(
                        "今回だけ公式 AI を使う（残高から引き落とし）",
                        "今回の内容が公式 AI に送信されます。今回 1 回のみ有効です",
                        "アカウントを切り替える",
                        "設定を開いて自分で選びます。今はまだ何も変更されません")),
                Map.entry("ko-KR", List.of(
                        "이번 한 번만 공식 AI 사용(잔액 차감)",
                        "이번 요청 내용이 공식 AI로 전송되며 이번 한 번만 유효합니다",
                        "계정 전환",
                        "설정을 열어 직접 선택합니다. 지금은 아무것도 변경되지 않습니다")),
                Map.entry("ms-MY", List.of(
                        "Gunakan AI rasmi kali ini (ditolak daripada baki)",
                        "Kandungan permintaan ini akan dihantar ke AI rasmi; sah untuk kali ini sahaja",
                        "Tukar akaun",
                        "Membuka Tetapan supaya anda pilih sendiri; tiada apa yang diubah sekarang")),
                Map.entry("nl-NL", List.of(
                        "Officiële AI deze keer gebruiken (van je saldo)",
                        "De inhoud van dit verzoek wordt naar de officiële AI gestuurd; geldt alleen voor deze keer",
                        "Account wisselen",
                        "Opent Instellingen zodat je zelf kiest; er wordt nu niets gewijzigd")),
                Map.entry("pt-BR", List.of(
                        "Usar a IA oficial desta vez (cobrado do saldo)",
                        "O conteúdo desta solicitação será enviado à IA oficial; válido apenas para esta vez",
                        "Trocar conta",
                        "Abre as Configurações para você escolher; nada muda agora")),
                Map.entry("ru-RU", List.of(
                        "Использовать официальный AI в этот раз (списание с баланса)",
                        "Содержимое этого запроса будет отправлено в официальный AI; действует только в этот раз",
                        "Сменить аккаунт",
                        "Откроются Настройки, чтобы вы выбрали сами; сейчас ничего не изменится")),
                Map.entry("th-TH", List.of(
                        "ใช้ AI อย่างเป็นทางการเฉพาะครั้งนี้ (หักจากยอดคงเหลือ)",
                        "เนื้อหาของคำขอนี้จะถูกส่งไปยัง AI อย่างเป็นทางการ และใช้ได้เฉพาะครั้งนี้เท่านั้น",
                        "เปลี่ยนบัญชี",
                        "เปิดหน้าการตั้งค่าเพื่อให้คุณเลือกเอง ตอนนี้ยังไม่มีอะไรเปลี่ยนแปลง")),
                Map.entry("tr-TR", List.of(
                        "Bu seferlik resmî AI kullan (bakiyeden düşülür)",
                        "Bu isteğin içeriği resmî AI’ya gönderilir; yalnızca bu sefer için geçerlidir",
                        "Hesap değiştir",
                        "Seçmeniz için Ayarlar’ı açar; şu anda hiçbir şey değiştirilmez")),
                Map.entry("vi-VN", List.of(
                        "Dùng AI chính thức lần này (trừ vào số dư)",
                        "Nội dung yêu cầu lần này sẽ được gửi tới AI chính thức; chỉ có hiệu lực cho lần này",
                        "Đổi tài khoản",
                        "Mở Cài đặt để bạn tự chọn; hiện tại chưa có gì thay đổi")),
                Map.entry("zh-CN", List.of(
                        "用官方 AI 做这一次（从余额扣费）",
                        "这次的内容会发给官方 AI；只对这一次有效",
                        "换账户",
                        "打开设置，由你来选；现在什么都不会改")),
                Map.entry("zh-TW", List.of(
                        "用官方 AI 做這一次（從餘額扣費）",
                        "這次的內容會傳給官方 AI；只對這一次有效",
                        "換帳戶",
                        "開啟設定，由你來選；現在什麼都不會改"))
        );
        assertEquals(20, expected.size());
        for (AppLocale locale : AppLocale.values()) {
            List<String> exp = expected.get(locale.code());
            assertNotNull(exp, "missing expected locale " + locale.code());
            AskUserQuestion q = AppLanguageScope.call(locale.code(), () ->
                    OfficialImageConfirmation.question(OfficialImageConfirmation.TOOL_PPTX_GENERATE,
                            "{\"topic\":\"test\"}", "deepseek", "ask-fe-" + locale.slug()));
            assertEquals(exp.get(0), q.options().get(0).label(), locale.code() + " useOfficialLabel");
            assertEquals(exp.get(1), q.options().get(0).description(), locale.code() + " useOfficialDesc");
            assertEquals(exp.get(2), q.options().get(1).label(), locale.code() + " switchAccountLabel");
            assertEquals(exp.get(3), q.options().get(1).description(), locale.code() + " switchAccountDesc");
        }
    }

    @Test
    void accountChangesInvalidatePermitsWhileIdenticalRedeliveryPreservesThemAndNeverLeaksKeys() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        Map<String, String> db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());

        OwnAiAccounts accounts = new OwnAiAccounts();
        String key1 = "sk-synthetic-initial-secret-1";
        String key2 = "sk-synthetic-rotated-secret-2";
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account(key1, null),
                "claude", new OwnAiAccounts.Account("sk-synthetic-claude-1", null)
        ));
        OwnAiSelection selection = new OwnAiSelection(accounts, settings, true);
        OfficialImagePermits permits = new OfficialImagePermits(clock, accounts, selection);
        selection.setActive("deepseek");

        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-acct", "deepseek", "报告", 0L, "deck", "商务", "zh");

        // 1. Identical desktop re-delivery (including "" vs null baseUrl) MUST NOT revoke permit
        String pIdentical = permits.issue(scope);
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account(key1, ""),
                "claude", new OwnAiAccounts.Account("sk-synthetic-claude-1", null)
        ));
        assertTrue(permits.consume(pIdentical, scope), "identical redelivery must preserve permit");

        // 2. Setting same active provider again MUST NOT revoke permit
        String pSameActive = permits.issue(scope);
        selection.setActive("deepseek");
        assertTrue(permits.consume(pSameActive, scope), "no-op setActive must preserve permit");

        // 3. Switching away and back revokes old permit
        String pAwayBack = permits.issue(scope);
        selection.setActive("claude");
        selection.setActive("deepseek");
        assertFalse(permits.consume(pAwayBack, scope), "switch away and back must invalidate permit");

        // 4. Replacing credential on same provider revokes old permit
        String pKeyChange = permits.issue(scope);
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account(key2, null),
                "claude", new OwnAiAccounts.Account("sk-synthetic-claude-1", null)
        ));
        assertFalse(permits.consume(pKeyChange, scope), "key rotation must invalidate permit");

        // 5. Removing an account revokes old permit
        String pRemoved = permits.issue(scope);
        accounts.replaceAll(Map.of("claude", new OwnAiAccounts.Account("sk-synthetic-claude-1", null)));
        assertFalse(permits.consume(pRemoved, scope), "account removal must invalidate permit");

        // 6. Keys never appear in Scope or logs
        assertFalse(scope.toString().contains(key1));
        assertFalse(scope.toString().contains(key2));
        for (ILoggingEvent ev : List.copyOf(logAppender.list)) {
            String msg = ev.getFormattedMessage();
            for (String s : List.of(key1, key2, pIdentical, pAwayBack, pKeyChange, pRemoved)) {
                assertFalse(msg.contains(s), "Secret leaked into log: " + ev.getLoggerName());
            }
        }
    }

    @Test
    void revokeForConversationIsolatesUserAndConversationAndClearsMatchingReplay() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        OfficialImagePermits permits = new OfficialImagePermits(clock);

        OfficialImagePermits.Scope u1c1Deck = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-1", "deepseek", "t1", 0L, "f", "s", "zh");
        OfficialImagePermits.Scope u1c1Retry = OfficialImagePermits.Scope.forRetry(
                10L, 20L, "conv-1", "deepseek", 555L, false, "zh");
        OfficialImagePermits.Scope u1c2Deck = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-2", "deepseek", "t2", 0L, "f", "s", "zh");
        OfficialImagePermits.Scope u2c1Deck = OfficialImagePermits.Scope.forDeck(
                99L, 20L, "conv-1", "deepseek", "t3", 0L, "f", "s", "zh");

        String p1 = permits.issue(u1c1Deck);
        String p2 = permits.issue(u1c1Retry);
        String pOtherConv = permits.issue(u1c2Deck);
        String pOtherUser = permits.issue(u2c1Deck);

        OfficialImageConfirmation.approveReplay("conv-1", OfficialImagePermits.Action.DECK, p1);
        OfficialImageConfirmation.approveReplay("conv-2", OfficialImagePermits.Action.DECK, pOtherConv);

        assertEquals(0, permits.revokeForConversation(null, "conv-1"));
        assertEquals(0, permits.revokeForConversation(10L, "  "));
        assertEquals(2, permits.revokeForConversation(10L, " conv-1 "));

        assertFalse(permits.consume(p1, u1c1Deck));
        assertFalse(permits.consume(p2, u1c1Retry));
        assertNull(OfficialImageConfirmation.takeApprovedPermit("conv-1", OfficialImagePermits.Action.DECK));

        assertTrue(permits.consume(pOtherConv, u1c2Deck));
        assertEquals(pOtherConv, OfficialImageConfirmation.takeApprovedPermit("conv-2", OfficialImagePermits.Action.DECK));
        assertTrue(permits.consume(pOtherUser, u2c1Deck));

        // Revoking wrong user on conv-1 must NOT wipe another user's staged replay
        String pOtherUserReplay = permits.issue(u2c1Deck);
        OfficialImageConfirmation.approveReplay("conv-1", OfficialImagePermits.Action.DECK, pOtherUserReplay);
        assertEquals(0, permits.revokeForConversation(10L, "conv-1"));
        assertEquals(pOtherUserReplay, OfficialImageConfirmation.takeApprovedPermit("conv-1", OfficialImagePermits.Action.DECK));
        assertTrue(permits.consume(pOtherUserReplay, u2c1Deck));

        for (ILoggingEvent ev : List.copyOf(logAppender.list)) {
            String msg = ev.getFormattedMessage();
            for (String s : List.of(p1, p2, pOtherConv, pOtherUser, pOtherUserReplay)) {
                assertFalse(msg.contains(s), "Permit leaked into log: " + ev.getLoggerName());
            }
        }
    }

    @Test
    void waitingForTheConsentKeepsOneCardForOnePermitAndAddsNoTime() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        OfficialImagePermits permits = new OfficialImagePermits(clock, Duration.ofMinutes(10));
        OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forImage(1L, 2L, "conv-wait", "deepseek", "k", "p", "1:1", null);
        permits.registerCard("card", 1L, "conv-wait", "deepseek");
        permits.registerCard("late", 1L, "conv-wait", "deepseek");
        permits.holdCardForConsent("card");
        permits.holdCardForConsent("late");
        clock.advance(Duration.ofMinutes(8));
        permits.holdCardForConsent("card");
        permits.holdCardForConsent("late");
        assertFalse(permits.cardWaiting("card", 9L, "conv-wait", "deepseek"), "another user's card");
        assertFalse(permits.takeExpiredCard("card"));

        String[] issued = new String[1];
        assertTrue(permits.approveCard("card", 1L, "conv-wait", "deepseek", OfficialImagePermits.Action.IMAGE,
                () -> issued[0] = permits.issue(scope)));
        assertTrue(permits.holds(issued[0], scope));
        assertTrue(permits.holds(issued[0], scope), "looking takes nothing");
        clock.advance(Duration.ofMinutes(2));
        assertFalse(permits.holds(issued[0], scope), "ends ten minutes after the first press, not after the permit");
        assertFalse(permits.consume(issued[0], scope));

        assertFalse(permits.approveCard("late", 1L, "conv-wait", "deepseek", OfficialImagePermits.Action.IMAGE,
                () -> { throw new AssertionError("no permit after the wait has run out"); }));
        assertTrue(permits.takeExpiredCard("late"));
        assertFalse(permits.takeExpiredCard("late"));
        OfficialImageConfirmation.withdrawReplay("conv-wait");
    }

    @Test
    void folderNormalizationEquatesOnlyRootZeroAndNullAndBindsAliasesAndFrozenDefault() {
        OfficialImagePermits.Scope deckZero = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-1", "deepseek", "t", 0L, "f", "s", "zh");
        OfficialImagePermits.Scope deckNull = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-1", "deepseek", "t", null, "f", "s", "zh");
        OfficialImagePermits.Scope deckFolder5 = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-1", "deepseek", "t", 5L, "f", "s", "zh");
        assertEquals(deckZero, deckNull, "root 0L and null must match");
        assertNotEquals(deckNull, deckFolder5, "non-root folder must NOT match null");
        assertNotEquals(deckZero, deckFolder5, "non-root folder must NOT match 0L");

        OfficialImagePermits.Scope imgZero = OfficialImagePermits.Scope.forImage(
                10L, 20L, "conv-1", "deepseek", "k1", "p", "16:9", 0L);
        OfficialImagePermits.Scope imgNull = OfficialImagePermits.Scope.forImage(
                10L, 20L, "conv-1", "deepseek", "k1", "p", "16:9", null);
        OfficialImagePermits.Scope imgFolder5 = OfficialImagePermits.Scope.forImage(
                10L, 20L, "conv-1", "deepseek", "k1", "p", "16:9", 5L);
        assertEquals(imgZero, imgNull, "image root 0L and null must match");
        assertNotEquals(imgNull, imgFolder5, "image non-root folder must NOT match null");

        ProjectFileService files = mock(ProjectFileService.class);
        ProjectFile folder77 = new ProjectFile();
        folder77.setId(77L);
        folder77.setProjectId(20L);
        folder77.setIsFolder(true);
        folder77.setIsDeleted(false);
        folder77.setName("briefs");
        when(files.findFile(77L)).thenReturn(java.util.Optional.of(folder77));

        // Omitted parentId inherits frozen defaultOutputFolderId (77L) and alias "filename" binds fileName
        OfficialImageConfirmation.DeckArgs inherited = OfficialImageConfirmation.normalizeDeckArgs(
                "{\"topic\":\"t\",\"filename\":\"aliased\",\"style\":\"s\",\"language\":\"zh\"}",
                files, 20L, 77L);
        assertEquals(77L, inherited.parentId());
        assertEquals("aliased", inherited.fileName());
        assertTrue(inherited.toArgsJson().contains("\"parentId\":77"));

        // Explicit parentId: 0 overrides defaultOutputFolderId (77L) to root (null), frozen as parentId: 0 in JSON
        OfficialImageConfirmation.DeckArgs explicitRoot = OfficialImageConfirmation.normalizeDeckArgs(
                "{\"topic\":\"t\",\"parentId\":0,\"name\":\"root-deck\",\"style\":\"s\",\"language\":\"zh\"}",
                files, 20L, 77L);
        assertNull(explicitRoot.parentId());
        assertEquals("root-deck", explicitRoot.fileName());
        assertTrue(explicitRoot.toArgsJson().contains("\"parentId\":0"));

        // Image aliases: parentId / parent_id -> parentFolderId
        OfficialImageConfirmation.ImageArgs imgAliasedRoot = OfficialImageConfirmation.normalizeImageArgs(
                "{\"requestKey\":\"k1\",\"prompt\":\"p\",\"aspectRatio\":\"16:9\",\"parentId\":0}");
        assertNull(imgAliasedRoot.parentFolderId());
        OfficialImageConfirmation.ImageArgs imgAliasedFolder = OfficialImageConfirmation.normalizeImageArgs(
                "{\"requestKey\":\"k1\",\"prompt\":\"p\",\"aspectRatio\":\"16:9\",\"parent_id\":77}");
        assertEquals(77L, imgAliasedFolder.parentFolderId());

        // Normalized permit issuance matches execution scope
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        OfficialImagePermits permits = new OfficialImagePermits(clock);
        String imgPermit = OfficialImageConfirmation.issueImagePermit(
                permits, 10L, 20L, "conv-1", "deepseek", imgAliasedFolder);
        assertTrue(permits.consume(imgPermit, OfficialImagePermits.Scope.forImage(
                10L, 20L, "conv-1", "deepseek", "k1", "p", "16:9", 77L)));
    }

    @Test
    void invalidateProviderRevokesOnlyTargetProviderPermitsAndReplays() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        OfficialImagePermits permits = new OfficialImagePermits(clock);

        OfficialImagePermits.Scope dsScope = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-ds", "deepseek", "t1", null, "f", "s", "zh");
        OfficialImagePermits.Scope claudeScope = OfficialImagePermits.Scope.forDeck(
                10L, 20L, "conv-cl", "claude", "t2", null, "f", "s", "zh");

        String pDs = permits.issue(dsScope);
        String pCl = permits.issue(claudeScope);
        OfficialImageConfirmation.approveReplay("conv-ds", OfficialImagePermits.Action.DECK, pDs);
        OfficialImageConfirmation.approveReplay("conv-cl", OfficialImagePermits.Action.DECK, pCl);

        permits.invalidateProvider("CLAUDE");

        assertFalse(permits.consume(pCl, claudeScope), "target provider permit must be revoked");
        assertNull(OfficialImageConfirmation.takeApprovedPermit("conv-cl", OfficialImagePermits.Action.DECK),
                "target provider replay must be withdrawn");

        assertTrue(permits.consume(pDs, dsScope), "other provider permit must stay valid");
        assertEquals(pDs, OfficialImageConfirmation.takeApprovedPermit("conv-ds", OfficialImagePermits.Action.DECK),
                "other provider replay must stay intact");
    }
}
