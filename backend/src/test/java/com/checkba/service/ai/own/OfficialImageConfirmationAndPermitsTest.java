// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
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
                OfficialImageConfirmation.nonInteractiveRefusal("openai"),
                OfficialImageConfirmation.outlineOrEditableRefusal("openai"),
                OfficialImageConfirmation.permitInvalidMessage(),
                OfficialImageConfirmation.retryImageRequiredMessage("openai"))) {
            assertFalse(text.isBlank());
            assertFalse(text.contains("没有图片模型"), "Must not claim provider lacks image model: " + text);
        }
        assertTrue(OfficialImageConfirmation.outlineOrEditableRefusal("openai").contains("要用官方 AI，请先生成整份 PPT 或换账户"));
    }
}
