// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.tools.AttachmentMessages;
import com.checkba.service.ai.tools.ToolFileGuard;
import com.checkba.service.assistant.AssistantPrompt;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一轮对话里「日期可能在哪些文件里」（dev-board#2588）。两件事，都只给模型看：读文件的结果后面附 {@link DateFacts} 清单与
 * 「没读全 / 没能读取」；问到日期而近期文件没打开、没能读取、只读了一部分时，由代码点名（{@link #reminder}）。
 * 不碰模型的回答。每个 RunGuard 一份。
 */
@lombok.extern.slf4j.Slf4j
public final class DateSources {

    static final int RECENT_DAYS = 14;
    private static final int MAX_NAMED = 20;
    private static final Set<String> READERS = Set.of("read_matter_file", "extract_file_text");
    private static final Set<String> LISTERS = Set.of("list_matter_files", "list_matter_tasks", "task_list");
    /**
     * 只给出文件名、不给正文的工具，与自己记账的（{@link FileReadLedger#record}）：不算给过内容。其余工具只要参数或结果里指到某份文件，
     * 就当模型可能看过它，不再说它「没打开」——说错一句「没读过」是假话，漏点一次名不是。
     */
    private static final Set<String> NO_TEXT = Set.of("extract_file_text", "read_matter_file", "review_files", "list_matters", "list_matter_files",
            "list_matter_tasks", "task_list", "task_create", "task_update", "list_files", "search_project_files", "doc_list_project_files", "list_attached_files",
            "ref_list", "list_tools", "use_skill", "ask_user", "todo_write", "move_files", "copy_files", "rename_project_file", "move_to_trash", "create_folder",
            "tag_file", "tag_list", "tag_remove_from_file", "create_assignment", "assistant_remember", "assistant_forget");
    /** 说不清读了哪些文件的：跑过以后，这个对话里不再说哪份「没打开」。 */
    private static final Set<String> OPAQUE = Set.of("run_python", "casefile_crosscheck", "litigation_timeline_start", "retrieve_evidence", "evidence_verify",
            "generate_documents_batch", "dd_export", "tabular_query_table", "tabular_generate_dd_report");
    private static final Pattern FILE_IDS = Pattern.compile("(?i)(?:file_?ids?|document_?ids?|cloud)[\\\\\"']{0,3}\\s*[:=(]\\s*[\\[\\\\\"']{0,4}(\\d{1,18}(?:[\\\\\"', ]{1,6}\\d{1,18}){0,200})");
    private static final Pattern FILE_NAMES = Pattern.compile("([^/\\\\\"'\\n:]{1,200}\\.[A-Za-z][A-Za-z0-9]{1,4})(?=[\\\\\"'\\n]|\\z)");
    /** 三个列表工具写文件的同一种行（AssistantMatterTools、RecentFiles）。 */
    private static final Pattern ROW = Pattern.compile(
            "(?m)^- fileId=(\\d{1,18})(?:，|, )(.+)(?:，(?:进来或)?更新于 |, (?:came in or )?updated )(\\d{4}-\\d{2}-\\d{2})$");
    private static final Pattern DATE_QUESTION = Pattern.compile(
            "日期|期限|开庭|開庭|截止|到期|举证|舉證|日程|哪天|哪一天|几号|幾號|什么时候|什麼時候|何时|何時|星期|礼拜|禮拜|[这這本下上][个個]?[周週]|今天|明天|后天|後天"
                    + "|\\b(?:deadlines?|hearings?|due|(?:this|next) (?:week|month)|(?:what|which|key|important|upcoming) (?:dates?|day)|dates?|calendar|schedule|coming up|today|tomorrow|when is)\\b",
            Pattern.CASE_INSENSITIVE);

    /** 本轮列出过的近期文件、随消息附上的与试着读过的文件：ID → 名字。 */
    private final Map<Long, String> files = new LinkedHashMap<>();
    /** 附件与打开着的文档，这一轮正文给了多少；null = 留着没读。 */
    private final Map<Long, FileReadLedger.Outcome> bodies = new LinkedHashMap<>();

    /** 组装上下文时报来的一份附件（或打开着的文档）：正文给全了、截断了、读不出来，还是留着没读（null）。 */
    void body(String fileId, String name, FileReadLedger.Outcome outcome) {
        Long id = fileId == null || !fileId.strip().matches("\\d{1,18}") ? null : Long.valueOf(fileId.strip());
        if (id == null) return;
        // 「给全了」是缺省，先报来的截断 / 读不出来算数
        if (outcome == FileReadLedger.Outcome.READ) bodies.putIfAbsent(id, outcome);
        else bodies.put(id, outcome);
        if (name != null) files.putIfAbsent(id, AssistantPrompt.oneLine(name, 200));
    }

    /** 组装完了：记进这个对话的账。打开着的文档没有另外报来的，当作模型看得到。 */
    void settleBodies(String conversationId, Long activeFileId) {
        bodies.forEach((id, outcome) -> {
            if (outcome != null) FileReadLedger.record(conversationId, id, outcome);
        });
        if (activeFileId != null && !bodies.containsKey(activeFileId)) FileReadLedger.touch(conversationId, activeFileId, null);
    }

    /**
     * 进模型消息栈的那一份正文：把冒充系统说明的标题字样改掉，会被当成换行的特殊分行符换成普通换行。
     * 其余一个字不动——模型要照着它逐字引用、定位、改文件。工具返回值与落库的都是原文。
     */
    static String safeBody(String output) {
        return DateFacts.unsigned(output.replaceAll("\\r(?!\\n)|[\\u2028\\u2029\\u0085\\u000b\\f]", "\n"));
    }

    /** 一次工具调用之后：它有没有把哪份文件的内容给了模型。子 Agent 里的调用也要过这里。 */
    public static void noteText(String conversationId, String toolName, String argsJson, String output, Long activeFileId, boolean opaque) {
        if (conversationId == null || toolName == null || output == null || NO_TEXT.contains(toolName)
                || !new ToolRegistry.ToolResult(output, null, true).success()) return;
        if (opaque || OPAQUE.contains(toolName)) FileReadLedger.loseTrack(conversationId);
        argsJson = argsJson == null ? null : unescape(argsJson);
        for (String text : new String[] {argsJson == null ? "" : argsJson, output}) {
            for (Matcher m = FILE_IDS.matcher(text); m.find(); ) {
                for (String id : m.group(1).split("\\D+")) FileReadLedger.touch(conversationId, Long.valueOf(id), null);
            }
        }
        if (argsJson != null) {
            for (Matcher m = FILE_NAMES.matcher(argsJson); m.find(); ) FileReadLedger.touch(conversationId, null, m.group(1));
        }
        if (activeFileId != null && toolName.matches("(?:doc|sheet|slide|text|office)_.*")) FileReadLedger.touch(conversationId, activeFileId, null);
    }

    static boolean asksAboutDates(String userMessage) {
        return userMessage != null && DATE_QUESTION.matcher(userMessage).find();
    }

    static boolean reads(String toolName) {
        return READERS.contains(toolName);
    }

    /** 有的模型把中文写成 \\uXXXX：认文件名之前先还原。 */
    private static String unescape(String json) {
        return json.indexOf("\\u") < 0 ? json : Pattern.compile("\\\\u([0-9a-fA-F]{4})").matcher(json)
                .replaceAll(m -> Matcher.quoteReplacement(String.valueOf((char) Integer.parseInt(m.group(1), 16))));
    }

    /** 记下这次结果（与它写给模型的那一段）列出的近期文件、或读的是哪一份；别的工具的结果里提到列出过的文件，就当模型看过它。 */
    void noteToolResult(String conversationId, String toolName, Long fileId, String fileName, String output, LocalDate today) {
        if (output == null) return;
        if (LISTERS.contains(toolName)) {
            for (Matcher m = ROW.matcher(output); m.find(); ) {
                if (!LocalDate.parse(m.group(3)).isBefore(today.minusDays(RECENT_DAYS))) files.putIfAbsent(Long.valueOf(m.group(1)), m.group(2));
            }
        } else if (reads(toolName)) {
            if (fileId != null && fileName != null) files.putIfAbsent(fileId, AssistantPrompt.oneLine(fileName, 200));
        } else if (!NO_TEXT.contains(toolName)) {
            files.forEach((id, name) -> {
                if (output.contains(baseName(name))) FileReadLedger.touch(conversationId, id, null);
            });
        }
    }

    private static String baseName(String path) {
        return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
    }

    /**
     * 接在读文件结果后面、只进模型消息栈的一段：没能读取 / 只读到前 N 字，再加日期清单。正文在前、已经截断过，这里不改。
     *
     * @param failed 读取工具记下这一份没读到正文（{@link FileReadLedger}）
     */
    static String appendix(String output, boolean failed, LocalDate today) {
        if (output == null || output.startsWith("[" + AttachmentMessages.text("folder") + " ")) return "";
        if (failed) {
            return LangText.of("\n\n—— 系统说明 ——\n这份文件没能读取，里面可能还有日期。回答日期问题时要点名说这份文件没能读取。",
                    "\n\n— Note from the system —\nThis file could not be read; it may contain dates. When answering about dates, name it and say it could not be read.");
        }
        if (output.startsWith("Error") || output.startsWith("Warning:")) return "";
        Integer upTo = ToolFileGuard.unreadFrom(output);
        // 直接从中间读起的那几页，前面的也可能没读
        String partial = upTo == null ? "" : output.substring(0, output.indexOf('\n')).contains("本次返回第") ? LangText.of(
                "\n\n—— 系统说明 ——\n这份文件还没有读完（这一次读到第 " + upTo + " 字），没读的内容里可能还有日期。回答日期问题时，没有接着读就要点名说这份文件只读了一部分。",
                "\n\n— Note from the system —\nThis file has not been read to the end (this page ends at character " + upTo + "); the unread text may contain more dates. When answering about dates, unless you read on, name it and say only part of it was read.")
                : LangText.of(
                "\n\n—— 系统说明 ——\n这份文件只读到前 " + upTo + " 字，后面的内容里可能还有日期。回答日期问题时，没有接着读就要点名说这份文件只读了一部分。",
                "\n\n— Note from the system —\nOnly the first " + upTo + " characters of this file were read; the rest may contain more dates. When answering about dates, unless you read on, name it and say only part of it was read.");
        try {
            return partial + DateFacts.block(output, today, upTo != null, LangText.isEnglish(), ToolFileGuard.pageOf(output));
        } catch (DateFacts.OverBudget e) {
            log.debug("[DateFacts] over budget, no list appended ({} chars)", output.length());
            return partial + LangText.of("\n\n（这份内容的日期没有逐条核算。）", "\n\n(The dates in this text were not worked out one by one.)");
        }
    }

    /**
     * 问到日期、而有近期文件或附件没打开 / 没能读取 / 只读了一部分：给模型的一条提示，点名并标明是哪一种；没有就是 null。
     * 「没打开」只在账是从对话第一句记起时才说（应用重启过的对话，没有记录不等于没读过）。
     */
    String reminder(String userMessage, FileReadLedger.Chat chat) {
        if (!asksAboutDates(userMessage)) return null;
        StringBuilder rows = new StringBuilder();
        int count = 0;
        for (Map.Entry<Long, String> f : files.entrySet()) {
            Long id = f.getKey();
            FileReadLedger.Reads reads = chat.reads();
            if (chat.touched().contains(id) || chat.names().contains(baseName(f.getValue()).toLowerCase(java.util.Locale.ROOT))) continue;
            String state = reads.failed().contains(id) ? LangText.of("没能读取", "could not be read")
                    : reads.partial().contains(id) ? LangText.of("只读了一部分", "only part of it was read")
                    : reads.read().contains(id) || !chat.tracked() ? null : LangText.of("没打开", "not opened");
            if (state == null) continue;
            String shown = AssistantPrompt.oneLine(baseName(f.getValue()), 80).replaceAll("[〈〉“”「」]", " ").strip();
            if (++count <= MAX_NAMED) rows.append("- ").append(LangText.of("〈" + shown + "〉：", "“" + shown + "”: ")).append(state).append('\n');
        }
        if (count == 0) return null;
        if (count > MAX_NAMED) rows.append(LangText.of("- 另有 " + (count - MAX_NAMED) + " 份\n", "- and " + (count - MAX_NAMED) + " more\n"));
        return LangText.of(
                "[系统提醒] 用户问的是日期。到目前为止，下面这些文件的内容你没有读到或没有读全，里面可能还有日期：\n" + rows
                        + "现在可以接着读；不读就直接回答时，必须在回答里逐份点名，按上面标的情况说明，例如「〈文件名〉还没读，里面可能还有日期」，"
                        + "不能说没有别的日期。这条是给你的内部提醒，不要在回答里提到。",
                "[System reminder] The user is asking about dates. So far you have not read these files, or not all of them, and they may contain more dates:\n" + rows
                        + "You may read them now; if you answer without reading them, you must name each one in the answer and say which case it is, "
                        + "for example \"I have not read ‹file name› yet; it may contain more dates\", and never say there are no other dates. "
                        + "This reminder is internal; do not mention it in the answer.");
    }
}
