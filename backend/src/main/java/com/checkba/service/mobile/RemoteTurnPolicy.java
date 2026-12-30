// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.controller.ai.AiAgentController;
import com.checkba.service.LangText;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.checkba.util.ZhHantConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

/**
 * 从手机或网页远程发起的一轮（dev-board#1918）在引擎里的唯一判定：只读。
 *
 * <p>标记跟着<b>轮次</b>走，不跟会话走：请求里的 {@code remoteReadOnly} → 收件箱落库的那份请求 → 编排器的 RunGuard →
 * {@link ToolContext}（含子 Agent）。同一对话在电脑上发的下一条没有这个标记，工具照旧。
 * 开关只管入口 {@link #prepare}；已经带标记的一轮不看开关，关掉开关不会把它放开。
 */
@Component
public class RemoteTurnPolicy {

    /**
     * 远程一轮能用的全部工具——默认拒绝，不在这份名单里的一律不下发、不列出、不执行（内置、插件、MCP 都一样）。
     * 加一个之前先确认：不新建、不改、不移动、不删除电脑上的任何文件，不跑命令或代码，不建交办，不进插件；
     * 工具下面还会去别处取东西的，也要确认那一层认这个标记（{@link #inRemoteCall}）。
     * 识别扫描件、查法规和企业信息会连外部服务，按用户在电脑上已同意的设置走；没同意过的，远程不问，请用户到电脑上完成。
     * {@code browse_url} 不在内，网址本身能夹带内容。
     */
    public static final Set<String> READ_ONLY_TOOLS = Set.of(
            "ask_user", "calculate", "dispatch_subtask", "list_tools", "todo_write", "use_skill",
            // 项目里的文件
            "search_project_content", "search_project_files", "doc_list_project_files", "list_files", "read_file",
            "extract_file_text", "review_files", "pdf_inspect", "pptx_inspect_format", "compare_docx_summary",
            "casefile_crosscheck", "doc_list_evidence", "list_attached_files", "tabular_list_tables", "tabular_query_table",
            // 日程、标签、会议、记忆、知识库、期限
            "tag_list", "task_list", "meeting_list", "meeting_get_transcript", "retrieve_evidence", "query_memory",
            "memory_list", "memory_read", "memory_search", "vault_search", "vault_read", "deadline_compute",
            // 外部检索
            "law_search", "case_search", "get_law_article", "courtlistener_search_cases", "courtlistener_get_opinion",
            "qichacha_query", "qichacha_equity_penetration", "qichacha_ipr", "tushare_query", "search_web");

    /** 同一份名单去掉子 Agent 本来就不该有的：再派子任务、问用户。 */
    public static final Set<String> SUB_AGENT_TOOLS = READ_ONLY_TOOLS.stream()
            .filter(t -> !Set.of("dispatch_subtask", "ask_user").contains(t))
            .collect(java.util.stream.Collectors.toUnmodifiableSet());

    private static final Map<String, String> REFUSAL = LangText.table(Map.ofEntries(
            Map.entry("zh-CN", "这一步要在电脑上做。从手机或网页发起的对话只能查看和检索，不会改动电脑上的文件。"),
            Map.entry("zh-TW", "這一步要在電腦上做。從手機或網頁發起的對話只能查看和檢索，不會更動電腦上的檔案。"),
            Map.entry("en-US", "This step has to be done on your computer. A chat sent from a phone or the web can only read and look things up; it does not change files on the computer."),
            Map.entry("ja-JP", "この操作はパソコンで行ってください。スマートフォンやウェブから送った会話では閲覧と検索だけができ、パソコン上のファイルは変更されません。"),
            Map.entry("ko-KR", "이 작업은 컴퓨터에서 해야 합니다. 휴대폰이나 웹에서 보낸 대화는 보기와 검색만 할 수 있으며 컴퓨터의 파일을 변경하지 않습니다."),
            Map.entry("th-TH", "ขั้นตอนนี้ต้องทำบนคอมพิวเตอร์ การสนทนาที่ส่งจากโทรศัพท์หรือเว็บทำได้เฉพาะการดูและค้นหา และจะไม่เปลี่ยนแปลงไฟล์บนคอมพิวเตอร์"),
            Map.entry("ms-MY", "Langkah ini perlu dilakukan pada komputer. Sembang yang dihantar dari telefon atau web hanya boleh membaca dan mencari; fail pada komputer tidak diubah."),
            Map.entry("id-ID", "Langkah ini harus dilakukan di komputer. Obrolan yang dikirim dari ponsel atau web hanya dapat membaca dan mencari; file di komputer tidak diubah."),
            Map.entry("vi-VN", "Bước này phải thực hiện trên máy tính. Cuộc trò chuyện gửi từ điện thoại hoặc web chỉ có thể xem và tra cứu, không thay đổi tệp trên máy tính."),
            Map.entry("fr-FR", "Cette étape doit être effectuée sur votre ordinateur. Une conversation envoyée depuis un téléphone ou le web permet seulement de consulter et de rechercher ; elle ne modifie pas les fichiers de l'ordinateur."),
            Map.entry("de-DE", "Dieser Schritt muss am Computer ausgeführt werden. Ein vom Telefon oder aus dem Web gesendeter Chat kann nur lesen und recherchieren; Dateien auf dem Computer werden nicht geändert."),
            Map.entry("es-ES", "Este paso debe hacerse en el ordenador. Un chat enviado desde el teléfono o la web solo puede consultar y buscar; no modifica los archivos del ordenador."),
            Map.entry("pt-BR", "Esta etapa precisa ser feita no computador. Uma conversa enviada pelo celular ou pela web só pode consultar e pesquisar; ela não altera os arquivos do computador."),
            Map.entry("it-IT", "Questo passaggio va eseguito sul computer. Una chat inviata dal telefono o dal web può solo consultare e cercare; non modifica i file sul computer."),
            Map.entry("ru-RU", "Это действие нужно выполнить на компьютере. В чате, отправленном с телефона или из веб-версии, можно только просматривать и искать; файлы на компьютере не изменяются."),
            Map.entry("el-GR", "Αυτό το βήμα πρέπει να γίνει στον υπολογιστή. Μια συνομιλία από κινητό ή από τον ιστό επιτρέπει μόνο ανάγνωση και αναζήτηση· δεν αλλάζει τα αρχεία του υπολογιστή."),
            Map.entry("tr-TR", "Bu adımın bilgisayarda yapılması gerekir. Telefondan veya web'den gönderilen bir sohbet yalnızca okuyabilir ve arama yapabilir; bilgisayardaki dosyaları değiştirmez."),
            Map.entry("nl-NL", "Deze stap moet op de computer worden uitgevoerd. Een chat vanaf een telefoon of het web kan alleen lezen en zoeken; bestanden op de computer worden niet gewijzigd."),
            Map.entry("hi-IN", "यह काम कंप्यूटर पर करना होगा। फ़ोन या वेब से भेजी गई चैट केवल देख और खोज सकती है; वह कंप्यूटर की फ़ाइलें नहीं बदलती।"),
            Map.entry("ar-SA", "يجب تنفيذ هذه الخطوة على الكمبيوتر. المحادثة المرسلة من الهاتف أو الويب يمكنها الاطلاع والبحث فقط، ولا تغيّر الملفات الموجودة على الكمبيوتر.")));

    private static final Map<String, String> PRICE_REFUSAL = LangText.table(Map.ofEntries(
            Map.entry("zh-CN", "这项检索按次收费，还没有在电脑上同意过价格，所以没有查，也没有扣费。请在电脑上查一次并同意价格，之后从手机或网页也能查。"),
            Map.entry("zh-TW", "這項檢索按次收費，還沒有在電腦上同意過價格，所以沒有查，也沒有扣費。請在電腦上查一次並同意價格，之後從手機或網頁也能查。"),
            Map.entry("en-US", "This lookup is charged per use and its price has not been agreed to on your computer, so it was not run and nothing was charged. Run it once on the computer and agree to the price; after that it also works from a phone or the web."),
            Map.entry("ja-JP", "この検索は利用ごとに料金がかかり、パソコンでまだ料金に同意していないため、実行されず料金も発生していません。パソコンで一度検索して料金に同意すると、スマートフォンやウェブからも使えます。"),
            Map.entry("ko-KR", "이 검색은 건당 요금이 부과되며 아직 컴퓨터에서 요금에 동의하지 않아 실행되지 않았고 요금도 청구되지 않았습니다. 컴퓨터에서 한 번 검색하며 요금에 동의하면 이후 휴대폰이나 웹에서도 사용할 수 있습니다."),
            Map.entry("th-TH", "การค้นหานี้คิดค่าบริการต่อครั้ง และยังไม่ได้ยอมรับราคาบนคอมพิวเตอร์ จึงไม่ได้ค้นหาและไม่มีการคิดเงิน โปรดค้นหาหนึ่งครั้งบนคอมพิวเตอร์และยอมรับราคา หลังจากนั้นจะใช้จากโทรศัพท์หรือเว็บได้"),
            Map.entry("ms-MY", "Carian ini dikenakan bayaran setiap kali dan harganya belum dipersetujui pada komputer, jadi carian tidak dijalankan dan tiada bayaran dikenakan. Jalankannya sekali pada komputer dan setujui harganya; selepas itu ia juga boleh digunakan dari telefon atau web."),
            Map.entry("id-ID", "Pencarian ini dikenai biaya per penggunaan dan harganya belum disetujui di komputer, jadi tidak dijalankan dan tidak ada biaya. Jalankan sekali di komputer dan setujui harganya; setelah itu bisa juga dipakai dari ponsel atau web."),
            Map.entry("vi-VN", "Lượt tra cứu này tính phí theo lần và bạn chưa đồng ý mức giá trên máy tính, nên chưa được thực hiện và chưa bị tính phí. Hãy tra cứu một lần trên máy tính và đồng ý mức giá; sau đó có thể dùng từ điện thoại hoặc web."),
            Map.entry("fr-FR", "Cette recherche est facturée à l'utilisation et son prix n'a pas encore été accepté sur votre ordinateur : elle n'a pas été lancée et rien n'a été facturé. Lancez-la une fois sur l'ordinateur et acceptez le prix ; elle fonctionnera ensuite aussi depuis un téléphone ou le web."),
            Map.entry("de-DE", "Diese Abfrage wird pro Nutzung berechnet, und ihrem Preis wurde am Computer noch nicht zugestimmt. Sie wurde daher nicht ausgeführt und nichts wurde berechnet. Führen Sie sie einmal am Computer aus und stimmen Sie dem Preis zu; danach funktioniert sie auch vom Telefon oder aus dem Web."),
            Map.entry("es-ES", "Esta consulta se cobra por uso y su precio aún no se ha aceptado en el ordenador, así que no se ha realizado ni se ha cobrado nada. Hágala una vez en el ordenador y acepte el precio; después también funcionará desde el teléfono o la web."),
            Map.entry("pt-BR", "Esta consulta é cobrada por uso e o preço ainda não foi aceito no computador, por isso ela não foi feita e nada foi cobrado. Faça-a uma vez no computador e aceite o preço; depois disso, ela também funciona pelo celular ou pela web."),
            Map.entry("it-IT", "Questa ricerca è a pagamento per ogni uso e il prezzo non è ancora stato accettato sul computer, quindi non è stata eseguita e non è stato addebitato nulla. Eseguila una volta sul computer e accetta il prezzo; dopo funzionerà anche dal telefono o dal web."),
            Map.entry("ru-RU", "Этот запрос оплачивается за каждое использование, а его цена ещё не подтверждена на компьютере, поэтому он не выполнен и деньги не списаны. Выполните его один раз на компьютере и согласитесь с ценой; после этого он будет доступен и с телефона, и из веб-версии."),
            Map.entry("el-GR", "Αυτή η αναζήτηση χρεώνεται ανά χρήση και η τιμή της δεν έχει γίνει ακόμη αποδεκτή στον υπολογιστή, οπότε δεν εκτελέστηκε και δεν χρεώθηκε τίποτα. Εκτελέστε την μία φορά στον υπολογιστή και αποδεχτείτε την τιμή· μετά θα λειτουργεί και από κινητό ή από τον ιστό."),
            Map.entry("tr-TR", "Bu arama kullanım başına ücretlidir ve fiyatı bilgisayarda henüz onaylanmadı; bu nedenle yapılmadı ve ücret alınmadı. Bilgisayarda bir kez yapıp fiyatı onaylayın; sonrasında telefondan veya web'den de çalışır."),
            Map.entry("nl-NL", "Deze zoekopdracht wordt per keer in rekening gebracht en de prijs is nog niet op de computer geaccepteerd. Daarom is de opdracht niet uitgevoerd en is er niets in rekening gebracht. Voer hem één keer op de computer uit en ga akkoord met de prijs; daarna werkt het ook vanaf een telefoon of het web."),
            Map.entry("hi-IN", "इस खोज का शुल्क हर बार लगता है और कंप्यूटर पर इसकी कीमत अभी स्वीकार नहीं की गई है, इसलिए खोज नहीं की गई और कोई शुल्क नहीं लगा। इसे एक बार कंप्यूटर पर चलाकर कीमत स्वीकार करें; उसके बाद यह फ़ोन या वेब से भी चलेगी।"),
            Map.entry("ar-SA", "تُحتسب رسوم هذا البحث عند كل استخدام، ولم تتم الموافقة على سعره على الكمبيوتر بعد، لذلك لم يُنفَّذ ولم يُخصم أي مبلغ. نفّذه مرة واحدة على الكمبيوتر ووافق على السعر، وبعدها يمكن استخدامه أيضًا من الهاتف أو الويب.")));

    private static final String NO_RETRY_ZH = "（不要重试，也不要换参数或换别的工具再试：结果不会变。直接把这一点告诉用户，其余能做的照常做完。）";
    private static final String NO_RETRY_EN = "(Do not retry, and do not try again with other arguments or another tool: the result will not change. Tell the user this, and finish whatever else you can.)";

    /** 工具已经在跑，走到了远程一轮不许走的那一步（例如要在电脑上启动本机程序）。ToolRegistry 把它换成 {@link #toolRefusal}。 */
    public static class Refused extends RuntimeException {
        public Refused() {
            super(refusal());
        }
    }

    private final boolean enabled;

    public RemoteTurnPolicy(@Value("${mobile.relay.workbench-enabled:false}") boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * 远程发来的一条消息进收件箱之前必须先过这里：标成只读，没有编辑器、没有当前文档。开关关着就拒绝，什么都不改。
     * 之后照常 {@code AgentInboxService.submit} + {@code AgentOrchestrator.acceptInboxSubmission}；
     * 不要在提交时登记会话能力（ClientCapabilityService 是会话级的，会碰到电脑上正在跑的那一轮），起跑时会登记。
     * 权限、助理已删、同意与付费这些检查不在这里，由接入方照 {@code POST /api/agent/chat} 做。
     */
    public AiAgentController.AgentChatRequest prepare(AiAgentController.AgentChatRequest request) {
        if (!enabled) throw new IllegalStateException("Remote workbench is turned off (mobile.relay.workbench-enabled)");
        request.setRemoteReadOnly(true);
        request.setClientCapability("none");
        request.setActiveContext(null);
        request.setDecisionAssistEnabled(false);
        return request;
    }

    /** 给用户看的一句话：这一步要在电脑上做。 */
    public static String refusal() {
        return LangText.of(REFUSAL);
    }

    /** 给模型看的工具结果：那句白话，加上不可重试的说明。 */
    public static String toolRefusal() {
        return "Error: " + refusal() + " " + LangText.of(NO_RETRY_ZH, NO_RETRY_EN);
    }

    /** 收费检索还没在电脑上同意过价格：远程的回答不算同意付费，不出价格卡。 */
    public static String priceRefusal() {
        return "Error: " + LangText.of(PRICE_REFUSAL) + " " + LangText.of(NO_RETRY_ZH, NO_RETRY_EN);
    }

    /** 这条工具结果是不是远程一轮的拒绝：不可重试，不计连续失败，也不附「改正参数重试」之类的提示。 */
    public static boolean isToolRefusal(String result) {
        return result != null && (result.contains(NO_RETRY_ZH) || result.contains(NO_RETRY_EN)
                // zh-TW 的说明由 LangText 转成繁体；三种写法都认，不看当前线程的语言
                || result.contains(ZhHantConverter.toTraditional(NO_RETRY_ZH)));
    }

    /** 当前线程上正在执行的工具是不是远程一轮调起来的（插件宿主的第二道闸、工具里再调工具时用）。 */
    public static boolean inRemoteCall() {
        ToolContext ctx = ToolContextHolder.get();
        return ctx != null && ctx.remoteReadOnly();
    }
}
