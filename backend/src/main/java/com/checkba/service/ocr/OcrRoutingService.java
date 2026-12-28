// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ocr;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.*;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.tools.ToolContextHolder;
import org.springframework.stereotype.Service;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/** User choices come only from authenticated UI requests, never model tool parameters. */
@Service
public class OcrRoutingService {
    public static final String VERSION = "2026-10-21";
    public static final String NOTICE = "云端识别会将这份文档的页面图片发送至阿里云 OCR；平台通道按识别页数从账户余额扣费，自备服务按供应商规则计费。结果为识别内容，不保证保留原版布局。";
    public static final String NOTICE_EN = "Cloud OCR sends page images of this document to Alibaba Cloud OCR; the platform channel charges your account balance per page, while BYOK services bill according to the provider's rules. Results are recognized text and are not guaranteed to preserve the original layout.";

    /**
     * 全部界面语言的识别说明（dev-board#1911）。zh-CN / en-US 原文不动（{@link #VERSION} 的同意不失效），
     * zh-TW 走 {@link LangText} 的简转繁回退；阿拉伯语里的拉丁片段用 FSI/PDI（U+2068/U+2069）隔离，
     * RTL 下标点与括号不跳位。
     */
    static final Map<String, String> NOTICE_I18N = Map.ofEntries(
            Map.entry("zh-CN", NOTICE),
            Map.entry("en-US", NOTICE_EN),
            Map.entry("ja-JP", "クラウド OCR は、この文書のページ画像を Alibaba Cloud OCR に送信します。プラットフォームチャネルでは認識ページ数に応じてアカウント残高から差し引かれ、自分のキー（BYOK）のサービスはプロバイダーの規定に従って課金されます。結果は認識されたテキストであり、元のレイアウトの保持は保証されません。"),
            Map.entry("ko-KR", "클라우드 OCR은 이 문서의 페이지 이미지를 Alibaba Cloud OCR로 전송합니다. 플랫폼 채널은 인식한 페이지 수에 따라 계정 잔액에서 차감되며, 직접 등록한 키(BYOK) 서비스는 제공업체 규정에 따라 과금됩니다. 결과는 인식된 텍스트이며 원본 레이아웃 유지는 보장되지 않습니다."),
            Map.entry("th-TH", "OCR บนคลาวด์จะส่งภาพหน้าของเอกสารนี้ไปยัง Alibaba Cloud OCR ช่องทางของแพลตฟอร์มจะหักจากยอดเงินในบัญชีตามจำนวนหน้าที่รู้จำ ส่วนบริการที่ใช้คีย์ของคุณเอง (BYOK) จะคิดค่าบริการตามเงื่อนไขของผู้ให้บริการ ผลลัพธ์เป็นข้อความที่รู้จำได้ และไม่รับประกันว่าจะคงเลย์เอาต์เดิมไว้"),
            Map.entry("ms-MY", "OCR awan menghantar imej halaman dokumen ini kepada Alibaba Cloud OCR; saluran platform menolak baki akaun anda mengikut bilangan halaman yang dikenal pasti, manakala perkhidmatan kunci anda sendiri (BYOK) dicaj mengikut peraturan pembekal. Hasilnya ialah teks yang dikenal pasti dan susun atur asal tidak dijamin kekal."),
            Map.entry("id-ID", "OCR cloud mengirim gambar halaman dokumen ini ke Alibaba Cloud OCR; saluran platform memotong saldo akun Anda sesuai jumlah halaman yang dikenali, sedangkan layanan dengan kunci Anda sendiri (BYOK) ditagih menurut ketentuan penyedia. Hasilnya berupa teks yang dikenali dan tata letak asli tidak dijamin tetap utuh."),
            Map.entry("vi-VN", "OCR đám mây sẽ gửi hình ảnh các trang của tài liệu này tới Alibaba Cloud OCR; kênh nền tảng trừ vào số dư tài khoản theo số trang được nhận dạng, còn dịch vụ dùng khóa riêng (BYOK) được tính phí theo quy định của nhà cung cấp. Kết quả là văn bản được nhận dạng và không đảm bảo giữ nguyên bố cục gốc."),
            Map.entry("fr-FR", "L’OCR dans le cloud envoie les images des pages de ce document à Alibaba Cloud OCR ; le canal de la plateforme débite le solde de votre compte par page reconnue, tandis que les services avec votre propre clé (BYOK) sont facturés selon les règles du fournisseur. Le résultat est du texte reconnu ; la mise en page d’origine n’est pas garantie."),
            Map.entry("de-DE", "Cloud-OCR sendet Seitenbilder dieses Dokuments an Alibaba Cloud OCR; der Plattformkanal wird pro erkannter Seite vom Kontoguthaben abgebucht, Dienste mit eigenem Schlüssel (BYOK) werden nach den Regeln des Anbieters abgerechnet. Das Ergebnis ist erkannter Text; das ursprüngliche Layout bleibt nicht garantiert erhalten."),
            Map.entry("es-ES", "El OCR en la nube envía imágenes de las páginas de este documento a Alibaba Cloud OCR; el canal de la plataforma descuenta del saldo de tu cuenta por cada página reconocida, mientras que los servicios con tu propia clave (BYOK) se facturan según las reglas del proveedor. El resultado es texto reconocido y no se garantiza conservar el diseño original."),
            Map.entry("pt-BR", "O OCR na nuvem envia imagens das páginas deste documento para o Alibaba Cloud OCR; o canal da plataforma desconta do saldo da sua conta por página reconhecida, enquanto serviços com sua própria chave (BYOK) são cobrados conforme as regras do provedor. O resultado é texto reconhecido e não há garantia de preservar o layout original."),
            Map.entry("it-IT", "L’OCR in cloud invia le immagini delle pagine di questo documento ad Alibaba Cloud OCR; il canale della piattaforma scala dal saldo del tuo account per ogni pagina riconosciuta, mentre i servizi con la tua chiave (BYOK) sono fatturati secondo le regole del fornitore. Il risultato è testo riconosciuto e non è garantito il mantenimento del layout originale."),
            Map.entry("ru-RU", "Облачное OCR (распознавание текста) отправляет изображения страниц этого документа в Alibaba Cloud OCR; платформенный канал списывает средства с баланса аккаунта за каждую распознанную страницу, а сервисы с собственным ключом (BYOK) тарифицируются по правилам провайдера. Результат — распознанный текст; сохранение исходной вёрстки не гарантируется."),
            Map.entry("el-GR", "Το OCR στο cloud στέλνει εικόνες των σελίδων αυτού του εγγράφου στο Alibaba Cloud OCR· το κανάλι της πλατφόρμας χρεώνει το υπόλοιπο του λογαριασμού σας ανά αναγνωρισμένη σελίδα, ενώ οι υπηρεσίες με δικό σας κλειδί (BYOK) χρεώνονται σύμφωνα με τους κανόνες του παρόχου. Το αποτέλεσμα είναι αναγνωρισμένο κείμενο και δεν εγγυάται η διατήρηση της αρχικής διάταξης."),
            Map.entry("tr-TR", "Bulut OCR, bu belgenin sayfa görüntülerini Alibaba Cloud OCR’a gönderir; platform kanalı tanınan sayfa başına hesap bakiyenizden düşer, kendi anahtarınızla (BYOK) kullanılan hizmetler ise sağlayıcının kurallarına göre ücretlendirilir. Sonuç tanınmış metindir ve özgün düzenin korunacağı garanti edilmez."),
            Map.entry("nl-NL", "Cloud-OCR stuurt pagina-afbeeldingen van dit document naar Alibaba Cloud OCR; het platformkanaal schrijft per herkende pagina af van je accountsaldo, terwijl diensten met je eigen sleutel (BYOK) worden gefactureerd volgens de regels van de aanbieder. Het resultaat is herkende tekst; de oorspronkelijke opmaak blijft niet gegarandeerd behouden."),
            Map.entry("hi-IN", "क्लाउड OCR इस दस्तावेज़ के पृष्ठों की छवियाँ Alibaba Cloud OCR को भेजता है; प्लेटफ़ॉर्म चैनल पहचाने गए प्रति पृष्ठ के हिसाब से खाते के बैलेंस से शुल्क काटता है, जबकि अपनी कुंजी (BYOK) वाली सेवाओं का शुल्क प्रदाता के नियमों के अनुसार लगता है। परिणाम पहचाना गया पाठ है और मूल लेआउट बने रहने की गारंटी नहीं है।"),
            Map.entry("ar-SA", "يرسل التعرف الضوئي السحابي (\u2068OCR\u2069) صور صفحات هذا المستند إلى \u2068Alibaba Cloud OCR\u2069؛ وتخصم قناة المنصة من رصيد حسابك بحسب عدد الصفحات المتعرَّف عليها، أما الخدمات التي تستخدم مفتاحك الخاص (\u2068BYOK\u2069) فتُحتسب رسومها وفق قواعد المزوِّد. النتيجة نص متعرَّف عليه، ولا يُضمن الحفاظ على التخطيط الأصلي."));

    /** 当前界面语言的识别说明（设置页、OCR 同意弹层、回退弹层都用这一句）。 */
    public static String notice() {
        return LangText.of(NOTICE_I18N);
    }
    public enum Route { ASK, LOCAL, CLOUD, CANCELLED }
    private record Scope(Long user, String conversation, Long project, Long file, String stamp) {}
    private static final class Decision {
        final String id = UUID.randomUUID().toString();
        final Scope scope;
        final Instant expires;
        final boolean localAvailable;
        Route choice = Route.ASK;
        boolean remembered;
        boolean cancelled;
        final String offeredRun = currentRun();
        String authorizedRun;
        Decision(Scope scope, Instant expires, boolean localAvailable) {
            this.scope = scope; this.expires = expires; this.localAvailable = localAvailable;
        }
    }
    private final SystemSettingService settings;
    private final ProjectAiMessageService messages;
    private final ProjectFileAccessService access;
    private final ProjectFileRepository files;
    private final EditorBridgeService bridge;
    private final Clock clock;
    private final Map<Scope, Decision> decisions = new HashMap<>();
    private final Map<String, Decision> superseded = new HashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public OcrRoutingService(SystemSettingService settings, ProjectAiMessageService messages,
            ProjectFileAccessService access, ProjectFileRepository files, EditorBridgeService bridge) {
        this(settings, messages, access, files, bridge, Clock.systemUTC());
    }
    OcrRoutingService(SystemSettingService settings, ProjectAiMessageService messages,
            ProjectFileAccessService access, ProjectFileRepository files, EditorBridgeService bridge, Clock clock) {
        this.settings = settings; this.messages = messages; this.access = access;
        this.files = files; this.bridge = bridge; this.clock = clock;
    }
    private static String key(Long user) {
        if (user == null || user <= 0) throw new IllegalArgumentException(LangText.of("无法确认当前用户，请重新打开会话", "Unable to verify current user; please reopen the conversation"));
        return "user." + user + ".ocr.fallback";
    }
    public Map<String, Object> preference(Long user) {
        return Map.of("choice", choice(settings, user), "notice", notice(), "version", VERSION);
    }
    /** The saved choice (ask / cloud / local); cloud consent given for an older notice version counts as ask. */
    static String choice(SystemSettingService settings, Long user) {
        String key = key(user);
        String value = settings.get(key, "ask");
        if ("cloud".equals(value) && !VERSION.equals(settings.get(key + ".version", ""))) value = "ask";
        if (value == null || !Set.of("ask", "cloud", "local").contains(value)) value = "ask";
        return value;
    }
    public synchronized void savePreference(Long user, String choice, String version) {
        if (!Set.of("ask", "cloud", "local").contains(choice)) throw new IllegalArgumentException(LangText.of("识别方式无效", "Invalid OCR mode"));
        if ("cloud".equals(choice) && !VERSION.equals(version)) throw new IllegalArgumentException(LangText.of("识别说明已更新，请重新确认", "OCR notice has been updated; please confirm again"));
        String key = key(user);
        if (!"cloud".equals(choice)) decisions.values().stream().filter(d -> d.scope.user().equals(user) && d.choice == Route.CLOUD).forEach(d -> d.choice = Route.ASK);
        settings.setMany(Map.of(key, choice, key + ".version", VERSION, key + ".at", clock.instant().toString()));
    }
    private Scope scope(ProjectFile file, Path path) throws Exception {
        Long user = PlatformAiUserScope.current();
        key(user);
        String conversation = bridge.getCurrentConversationId();
        if (!messages.isConversationOwnedBy(conversation, user)) throw new IllegalArgumentException(LangText.of("当前会话不可用", "Current conversation is unavailable"));
        access.requireRead(file, user);
        return new Scope(user, conversation, file.getProjectId(), file.getId(),
                path.toRealPath() + ":" + Files.size(path) + ":" + Files.getLastModifiedTime(path).toMillis());
    }
    private static String currentRun() {
        var context = ToolContextHolder.get();
        return context == null ? null : context.runId();
    }
    private void expire() {
        decisions.values().removeIf(d -> !d.expires.isAfter(clock.instant()));
        superseded.values().removeIf(d -> !d.expires.isAfter(clock.instant()));
    }
    private boolean cancelledRun(Decision decision) {
        String run = currentRun();
        return decision.cancelled && (run == null || Objects.equals(run, decision.offeredRun)
                || Objects.equals(run, decision.authorizedRun));
    }
    public synchronized Route route(ProjectFile file, Path path) throws Exception {
        Scope scope = scope(file, path); expire();
        if (java.util.stream.Stream.concat(decisions.values().stream(), superseded.values().stream())
                .anyMatch(d -> d.scope.user().equals(scope.user()) && d.scope.conversation().equals(scope.conversation())
                        && d.scope.file().equals(scope.file()) && cancelledRun(d))) return Route.CANCELLED;
        Decision decision = decisions.get(scope);
        if (decision != null) {
            String run = currentRun();
            if (decision.cancelled) {
                // A fresh run may ask again, but cannot inherit cloud consent from the cancelled task.
                return cancelledRun(decision) ? Route.CANCELLED : Route.ASK;
            }
            if (decision.choice == Route.CLOUD) {
                if (decision.authorizedRun == null) decision.authorizedRun = run;
                else if (!Objects.equals(run, decision.authorizedRun)) return Route.ASK;
            }
            return decision.choice;
        }
        return Route.valueOf(preference(scope.user()).get("choice").toString().toUpperCase(Locale.ROOT));
    }
    public synchronized void requireCloudPermission(ProjectFile original, Path path) throws Exception {
        ProjectFile current = files.findById(original.getId()).orElseThrow(() -> new IllegalArgumentException(LangText.of("文件已不可用", "File is no longer available")));
        if (!Objects.equals(current.getProjectId(), original.getProjectId())) throw new IllegalArgumentException(LangText.of("文件项目已改变", "File project has changed"));
        if (route(current, path) != Route.CLOUD) throw new IllegalStateException(LangText.of("云端识别授权已撤回或过期，后续页面未上传", "Cloud OCR authorization was revoked or expired; remaining pages were not uploaded"));
    }
    public synchronized boolean cloudChosenForTask(ProjectFile file, Path path) throws Exception {
        Scope scope = scope(file, path); expire();
        Decision decision = decisions.get(scope);
        return decision != null && !decision.cancelled && decision.choice == Route.CLOUD
                && (decision.authorizedRun == null || Objects.equals(currentRun(), decision.authorizedRun));
    }
    public synchronized void offer(ProjectFile file, Path path, String reason, boolean localAvailable) throws Exception {
        Scope scope = scope(file, path); expire();
        // Supersede this file's earlier decisions, including a failed one-time cloud attempt.
        decisions.entrySet().removeIf(entry -> {
            Scope previous = entry.getKey();
            if (!previous.user().equals(scope.user()) || !previous.conversation().equals(scope.conversation()) || !previous.file().equals(scope.file())) return false;
            superseded.put(entry.getValue().id, entry.getValue());
            return true;
        });
        Decision decision = new Decision(scope, clock.instant().plus(Duration.ofMinutes(30)), localAvailable);
        decisions.put(scope, decision);
        bridge.sendOcrRouteRequiredAction(Map.of("decisionId", decision.id, "conversationId", scope.conversation(),
                "fileId", file.getId(), "reason", reason, "notice", notice(), "version", VERSION,
                "localAvailable", localAvailable));
    }
    public synchronized void choose(Long user, String conversation, String id, String choice, boolean remember, String version) {
        key(user); expire();
        Decision decision = decisions.values().stream().filter(d -> d.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("此选择已过期，请在原会话重新发起转换", "This choice has expired; please restart conversion in the original conversation")));
        if (decision.cancelled) throw new IllegalArgumentException(LangText.of("此识别任务已取消，请重新选择识别方式", "This OCR task was cancelled; please select an OCR mode again"));
        Scope s = decision.scope;
        if (!s.user().equals(user) || !s.conversation().equals(conversation)
                || !messages.isConversationOwnedBy(conversation, user)) throw new IllegalArgumentException(LangText.of("此选择不属于当前会话", "This choice does not belong to the current conversation"));
        ProjectFile file = files.findById(s.file()).orElseThrow(() -> new IllegalArgumentException(LangText.of("文件已不可用", "File is no longer available")));
        if (!Objects.equals(file.getProjectId(), s.project())) throw new IllegalArgumentException(LangText.of("文件项目已改变", "File project has changed"));
        access.requireRead(file, user);
        Route target = switch (choice) { case "cloud" -> Route.CLOUD; case "local" -> Route.LOCAL; default -> throw new IllegalArgumentException(LangText.of("识别方式无效", "Invalid OCR mode")); };
        if (target == Route.CLOUD && !VERSION.equals(version)) throw new IllegalArgumentException(LangText.of("识别说明已更新，请重新确认", "OCR notice has been updated; please confirm again"));
        if (target == Route.LOCAL && !decision.localAvailable) throw new IllegalArgumentException(LangText.of("当前本地组件需要更新后才能继续", "The local OCR component requires an update before continuing"));
        if (decision.choice != Route.ASK) {
            if (decision.choice != target || decision.remembered != remember) throw new IllegalArgumentException(LangText.of("此选择已经处理，请重新发起转换", "This choice has already been processed; please restart conversion"));
            return; // Duplicate UI clicks are idempotent.
        }
        if (remember) savePreference(user, choice, version);
        decision.choice = target;
        decision.remembered = remember;
    }
    /** Cancel only this task. Keep its nonce as a tombstone so a late choice cannot revive it. */
    public synchronized void cancel(Long user, String conversation, String id) {
        key(user); expire();
        Decision decision = decisions.values().stream().filter(d -> d.id.equals(id)).findFirst().orElse(null);
        if (decision == null) decision = superseded.get(id);
        if (decision == null) return; // Expired nonces already reject choose.
        if (!decision.scope.user().equals(user) || !decision.scope.conversation().equals(conversation)
                || !messages.isConversationOwnedBy(conversation, user)) throw new IllegalArgumentException(LangText.of("此选择不属于当前会话", "This choice does not belong to the current conversation"));
        decision.cancelled = true;
    }
    public synchronized void complete(ProjectFile file, Path path) throws Exception {
        Scope scope = scope(file, path);
        Decision decision = decisions.get(scope);
        if (decision != null && !decision.cancelled && (decision.authorizedRun == null
                || Objects.equals(currentRun(), decision.authorizedRun))) decisions.remove(scope);
    }
}
