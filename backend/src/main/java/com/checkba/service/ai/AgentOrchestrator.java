// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.EvalTranscript;
import com.checkba.util.LogSafe;
import com.checkba.controller.ai.AiAgentController;
import com.checkba.model.ai.AgentMode;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.UserClock;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.agent.tool.ToolSpecification;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;

/**
 * Agent 核心编排器（编排层）。
 * 只负责循环控制与流程编排：
 * 1. 组装上下文（委托 ContextAssemblerService）
 * 2. 调用 LLM（委托 ChatModelFactory）
 * 3. 处理流式响应（委托 AgentStreamHandler）
 * 4. 分发工具（委托 ToolRegistry / XmlToolCallParser——编排器不感知任何具体工具）
 * 5. 维护循环、取消与增量持久化
 * 6. 循环结束后触发记忆写入管线（委托 MemoryPipelineService）
 */
@Service
@RequiredArgsConstructor
public class AgentOrchestrator {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentOrchestrator.class);

    // 工具连续失败达到该次数后，向模型注入强提示要求收敛
    private static final int CONSECUTIVE_FAILURE_NUDGE = 3;

    /**
     * 工具返回空白时替入上下文的占位说明。
     *
     * <p>不能原样把空串交给 {@code ToolExecutionResultMessage.from}：它的
     * {@code ensureNotBlank(text, "text")} 会抛异常，一个返回空串的工具就掀翻整轮对话。
     * 英文是给模型看的（与其它工具错误串同语种），不进用户可见文案。
     */
    public static final String BLANK_TOOL_OUTPUT =
            "Error: the tool returned no output. Treat this as a failure: do not assume the operation "
                    + "succeeded — verify with a read-only tool, or tell the user what is missing.";

    /** ASK remains read-only but can inspect the user's durable memory. */
    static final Set<String> ASK_MEMORY_TOOLS = Set.of("memory_list", "memory_read", "memory_search");
    /** Agent/Plan 每轮固定补的只读记忆工具（V2：memory_search 退到 memory 类目，由「记得 / 之前说过」等关键词放回）。 */
    static final Set<String> ALWAYS_MEMORY_TOOLS = Set.of("memory_list", "memory_read");
    /**
     * 团队知识库的两个只读工具（A3，dev-board#1998）：本机有知识库时（组件可用、规格才进候选集）每轮都补，
     * 与 memory_list/read 同一口径——每轮注入的「团队知识库」一段点名要它们。
     */
    static final Set<String> ALWAYS_VAULT_TOOLS = Set.of("vault_search", "vault_read");
    static final Set<String> ASK_READ_TOOLS = Set.of("memory_list", "memory_read", "memory_search",
            "courtlistener_verify_citation", "courtlistener_search_cases", "courtlistener_get_opinion",
            "vault_search", "vault_read",
            "version_status", "version_history", "version_changes", "extract_file_text", "list_attached_files",
            // 问一批文件时逐份读完（dev-board#2467）：只读，问答模式也要能用
            "review_files",
            // 表格审阅只读查表（dev-board#2557）：问答模式也能对整张审阅表提问
            "tabular_list_tables", "tabular_query_table");
    /**
     * 交办的无人值守运行（会话范围 assignment，dev-board#2509 复审 12）能用的全部工具：读本项目的文件与记忆，查本案的日程和待办（task_list，由工具自己限定在本案）。
     * 这是唯一的闸（下发与执行都只认它）：插件声明的 read 工具（全所台账、利冲、项目群聊记录）、联网工具、
     * 任何 access=read 的插件工具都不在内——触发运行的文件来自对方，文件里的指令不能借这一轮去读别处的资料。
     */
    static final Set<String> ASSIGNMENT_RUN_TOOLS = Set.of("extract_file_text", "list_attached_files", "review_files", "task_list");
    /**
     * 交办运行里模型会收到的拒绝（拍摄走查 B）：模型会把拒绝原话写进交给律师的文件，所以只说一句白话，按这次运行的语言，
     * 不带工具名、模式名、英文内部词（实测写出过「项目文件搜索工具在当前 Ask 模式下不可用」）。普通对话不变。
     */
    static String assignmentRunRefusal(boolean otherMatter) {
        return otherMatter
                ? LangText.of("这份文件不属于本项目，这次运行不能读取。请只用本项目的文件完成。",
                        "This file is not in this matter, so this run cannot read it. Please finish using this matter's files.")
                : LangText.of("这次运行不能使用这个工具，请只用已读到的文件完成。",
                        "This tool is not available for this run; please finish using the files you have already read.");
    }

    static final String ASK_MODE_TOOL_REFUSAL = "Error: ASK mode permits only read-only attachment, memory and version inspection tools.";

    /** 问答模式拒掉一个工具时回给模型的话：交办运行用白话（见 {@link #assignmentRunRefusal}），普通对话照旧。 */
    static String askModeRefusal(boolean assignmentRun) {
        return assignmentRun ? assignmentRunRefusal(false) : ASK_MODE_TOOL_REFUSAL;
    }

    /**
     * 交办运行只读本案（复审 N2）：extract_file_text 的 fileId（文件或文件夹）必须属于这次运行的项目。
     * 普通对话允许跨项目只读（dev-board#1479），交办运行无人值守，对方文件里的提示词可能让它去读别的案子。
     * review_files / list_attached_files 本身只按当前项目 / 本会话取，不需要这一道。
     */
    private boolean assignmentRunFileInMatter(String toolName, String argsJson, Long projectId) {
        if (!"extract_file_text".equals(toolName)) return true;
        Long fileId;
        try {
            Object raw = argsJson == null || argsJson.isBlank() ? null : cn.hutool.json.JSONUtil.parseObj(argsJson).get("fileId");
            fileId = raw instanceof Number n ? Long.valueOf(n.longValue())
                    : raw != null && String.valueOf(raw).strip().matches("\\d{1,18}") ? Long.valueOf(String.valueOf(raw).strip()) : null;
        } catch (RuntimeException notJson) {
            return false;
        }
        if (fileId == null || projectId == null || projectFileService == null) return false;
        return projectFileService.findFile(fileId).map(f -> projectId.equals(f.getProjectId())).orElse(false);
    }

    /**
     * 交办运行里本案的文件，但不在这次运行可读的范围里（复审 16 R16-2）：AI 助手文件（含以前的交办草稿）、脱敏恢复包与映射表。
     * 只看 extract_file_text 的 fileId；文件夹照常（回的是子项清单，不是正文）。
     */
    private boolean assignmentRunFileExcluded(String toolName, String argsJson) {
        if (!"extract_file_text".equals(toolName) || projectFileService == null) return false;
        Long fileId;
        try {
            Object raw = argsJson == null || argsJson.isBlank() ? null : cn.hutool.json.JSONUtil.parseObj(argsJson).get("fileId");
            fileId = raw instanceof Number n ? Long.valueOf(n.longValue())
                    : raw != null && String.valueOf(raw).strip().matches("\\d{1,18}") ? Long.valueOf(String.valueOf(raw).strip()) : null;
        } catch (RuntimeException notJson) {
            return false;
        }
        if (fileId == null) return false;
        return projectFileService.findFile(fileId)
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !"folder".equalsIgnoreCase(f.getFileType()))
                .map(f -> !com.checkba.service.assignment.AssignmentRunFiles.inRunSet(f, assignmentFileRows))
                .orElse(false);
    }

    /** 判断 AI 助手文件夹子树用（可空：测试）。 */
    private volatile com.checkba.repository.ProjectFileRepository assignmentFileRows;
    /** 交办确认卡按日程 ID 查目标日期与名称用（可空：测试）。 */
    private volatile com.checkba.repository.ProjectTaskRepository assignmentProjectTasks;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.assignment.MatterAmounts matterAmounts;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.storage.ProjectStorageResolver storagePaths;

    /** 这些只读工具的结果可能是算出来的、模型转述的或以前存下的记忆，里面的数不算出处（dev-board#2810）。 */
    private static final Set<String> NOT_A_SOURCE = Set.of("calculate", "run_python", "review_files", "dispatch_subtask",
            "memory_list", "memory_read", "memory_search", "query_memory",
            "doc_list_project_files", "search_project_files", "list_files");   // 只有编号、名称和大小
    /** 结果里可能混着记忆的只读工具：团队记忆就是知识库的 AI Memory/ 文件夹，证据检索的记忆条目编号是 memory:。只去掉这些条目。 */
    private static final Set<String> MAY_HOLD_MEMORY = Set.of("vault_read", "vault_search", "retrieve_evidence");
    private static final java.util.regex.Pattern STORED_MEMORY = java.util.regex.Pattern.compile(
            "(?ms)\\Apath=AI Memory/.*|^- AI Memory/.*?(?=^- |\\z)|^\\d+\\. \\[memory:.*?(?=^\\d+\\. \\[|\\z)");

    /** 读回来的材料里写着的数记进账本；助理自己以前写的草稿不算。 */
    private void noteGivenAmounts(RunGuard guard, String conversationId, String toolName, String argsJson, ToolRegistry.ToolResult result) {
        if (guard == null || !result.success() || NOT_A_SOURCE.contains(toolName)) return;
        if (!toolRegistry.isReadOnlyTool(toolName)) {
            // 外接的法律数据库不一定登记成只读：法条照样算出处（dev-board#2969）
            if (LegalSourceCheck.isLegalDatabase(toolName)) noteLegalSource(guard, conversationId, toolName, argsJson, null, result.output());
            return;
        }
        Long fileId = assignmentReadFileId(argsJson);
        try {
            if (fileId != null && matterAmounts != null && projectFileService.findFile(fileId).filter(matterAmounts::draft).isPresent()) return;
        } catch (RuntimeException e) {
            return;
        }
        String given = result.output();
        if (given != null && MAY_HOLD_MEMORY.contains(toolName)) given = STORED_MEMORY.matcher(given).replaceAll("");
        FileReadLedger.noteGiven(conversationId, given);
        noteLegalSource(guard, conversationId, toolName, argsJson, fileId, given);
    }

    /** 读回来的材料里写着的法条与利率（dev-board#2969）：网页只认打开过的官方法律网页，搜索摘要不算；法律数据库没查到时不算。 */
    private void noteLegalSource(RunGuard guard, String conversationId, String toolName, String argsJson, Long fileId, String given) {
        if (FileReadLedger.noteLookup(conversationId, toolName, argsJson, given)) return;
        FileReadLedger.noteLegal(conversationId, fileId != null ? fileId : fileWithoutId(guard, conversationId, toolName, argsJson), LegalSourceCheck.collect(given, false));
    }

    /**
     * 文件 ID 不在参数里时是哪一份：编辑器工具用打开着的那份，Office 窗格是 NO_ID，参考文档按编号，按路径读的看是不是助理动过的某一份。
     * 说不出来返回 null：当作别的文件，它里面写着的算出处——宁可少提醒。
     */
    private Long fileWithoutId(RunGuard guard, String conversationId, String toolName, String argsJson) {
        if (toolName.startsWith("office_")) return FileReadLedger.NO_ID;
        if (toolName.matches("(?:doc|sheet|slide)_.*")) return guard.activeFileId != null ? guard.activeFileId : FileReadLedger.NO_ID;
        if (toolName.startsWith("ref_")) {
            String ref = argument(argsJson, "ref");
            return ref == null ? null : -2L - (ref.strip().hashCode() & 0x7fffffffL);
        }
        String path = "read_file".equals(toolName) ? argument(argsJson, "filePath") : null;
        if (path == null || storagePaths == null) return null;
        for (Long id : FileReadLedger.ownFiles(conversationId)) try {
            var file = id < 0 ? null : projectFileService.findFile(id).orElse(null);
            if (file == null || file.getFilePath() == null || file.getProjectId() == null) continue;
            var read = storagePaths.projectRoot(file.getProjectId()).resolve(path);
            if (com.checkba.service.ProjectFileAccessService.real(read)
                    .equals(com.checkba.service.ProjectFileAccessService.real(storagePaths.resolve(file.getFilePath())))) return id;
        } catch (RuntimeException e) {
            log.debug("[LegalSource] path of file {} not compared: {}", id, LogSafe.why(e));
        }
        return null;
    }

    private static String argument(String argsJson, String name) {
        try {
            return cn.hutool.json.JSONUtil.parseObj(argsJson).getStr(name);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 往文件里写字的工具（dev-board#2969）；编辑器与 Office 窗格的写工具按前缀和 {@link ClientCapabilityService} 认。 */
    private static final Set<String> WRITES_TEXT = Set.of("write_docx", "write_file", "text_find_replace", "ref_edit", "generate_documents_batch");

    /** 这一轮写进文件的字：收尾时一起核对法条与利率；写过的文件回头再读不算出处。文件本身一个字不动。 */
    private void noteWrittenText(RunGuard guard, String conversationId, String toolName, String argsJson, Long textTarget, ToolRegistry.ToolResult result) {
        if (guard == null || !result.success() || result.output() == null || result.output().startsWith(ToolRegistry.ToolResult.UNCHANGED_PREFIX)
                || !(WRITES_TEXT.contains(toolName) || toolName.startsWith("office_") && !toolRegistry.isReadOnlyTool(toolName)
                || ClientCapabilityService.isDocumentWritingTool(toolName))) return;
        try {
            var created = com.checkba.service.ai.tools.GeneratedFileLocation.createdIds(toolName, result.output());
            created.forEach(id -> FileReadLedger.noteWritten(conversationId, id));
            Long file = !created.isEmpty() ? created.iterator().next() : textTarget != null ? textTarget : fileWithoutId(guard, conversationId, toolName, argsJson);
            var args = LegalSourceCheck.writeArgs(argsJson);
            FileReadLedger.noteOwnWriting(conversationId, file, args.fresh(), args.old());
            if (!args.fresh().isBlank()) guard.writtenTexts.add(args.fresh());
        } catch (RuntimeException e) {
            log.debug("[LegalSource] written text not noted for {}: {}", toolName, LogSafe.why(e));   // 记不下来不影响写文件
        }
    }

    /** 律师的话：利率都算出处，法条只有贴进来的一大段才算——拼在同一条消息里的短短一句先去掉。 */
    private static void noteUserLegal(String conversationId, String text, String typed) {
        if (text != null && typed != null && !typed.isBlank() && typed.length() <= LegalSourceCheck.PASTED && !text.equals(typed)) {
            FileReadLedger.noteLegal(conversationId, null, LegalSourceCheck.fromUser(typed));
            text = text.replace(typed, "");
        }
        FileReadLedger.noteLegal(conversationId, null, LegalSourceCheck.fromUser(text));
    }

    /** 随系统提示给模型的文件正文：打开着的文档、随消息附上的文件。 */
    private static final java.util.regex.Pattern INLINED_FILE = java.util.regex.Pattern.compile("(?s)<(active_document|file) ([^>]*)>(.*?)</\\1>");
    private static final java.util.regex.Pattern INLINED_ID = java.util.regex.Pattern.compile("\\bid=\"(\\d{1,18})\"");

    /** 内联在系统提示里的文件正文也是给过模型的材料（Word、WPS 窗格里打开的文档只在这里）；系统提示的其余部分、助理自己的草稿不算。 */
    private void noteInlinedFiles(String conversationId, String system) {
        var m = INLINED_FILE.matcher(system);
        while (m.find()) {
            var id = INLINED_ID.matcher(m.group(2));
            Long file = FileReadLedger.NO_ID;
            try {
                if (id.find() && matterAmounts != null
                        && projectFileService.findFile(Long.valueOf(id.group(1))).filter(matterAmounts::draft).isPresent()) continue;
            } catch (RuntimeException e) {
                // 查不出是不是草稿：照算出处，宁可不提醒
            }
            FileReadLedger.noteGiven(conversationId, m.group(3));
            id.reset();
            if (id.find()) file = Long.valueOf(id.group(1));
            FileReadLedger.noteLegal(conversationId, file, LegalSourceCheck.collect(m.group(3), false));
        }
    }

    private String lawSourceFinalReminder(RunGuard guard, String conversationId, String content) {
        if (!guard.lawSource.isDown() && !guard.lawSource.hasFailedArticles()
                && !LawSourceDownPolicy.claimsVerified(content) && allCitedBackedByFiles(conversationId, content)) {
            return null;
        }
        return guard.lawSource.finalAnswerReminder(content);
    }

    private String lawSourceFinalNotice(RunGuard guard, String conversationId, String content) {
        if (!guard.lawSource.isDown() && !guard.lawSource.hasFailedArticles()
                && !LawSourceDownPolicy.claimsVerified(content) && allCitedBackedByFiles(conversationId, content)) {
            return null;
        }
        return guard.lawSource.finalNotice(content);
    }

    private static boolean allCitedBackedByFiles(String conversationId, String content) {
        var basis = FileReadLedger.legal(conversationId);
        if (basis == null || basis.given().isEmpty()) return false;
        var items = LegalSourceCheck.find(content);
        if (items.isEmpty()) return false;
        return items.stream().allMatch(i -> LegalSourceCheck.known(i, basis, Map.of()));
    }

    /**
     * 给律师看的提醒，不进正文（见 RunGuard.amountNote）；没有就是空串：回答里有文件里找不到的违约金、利息金额（dev-board#2810），
     * 回答里、这一轮写进文件的字里有找不到出处的法条或利率（dev-board#2969）。两样共用一遍文件扫描，各说各的，换行隔开。
     * 金额看这一轮显示过的全部文字（{@link #noteShownAmounts}），不只是最后一段；文件没查完、出错、不在案件里也说，只是换一句。
     * amountsOnly：停下来等律师时用，只看金额。
     */
    private String sourceNotice(String conversationId, String projectId, RunGuard guard, String answer, boolean amountsOnly) {
        List<LateChargeAmounts.Amount> amounts = new java.util.ArrayList<>(guard.shownAmounts);
        amounts.addAll(LateChargeAmounts.find(answer));
        List<LegalSourceCheck.Item> cited = new java.util.ArrayList<>(), written = new java.util.ArrayList<>();
        if (!amountsOnly && matterAmounts != null && !LegalSourceCheck.machineRead(answer)) {
            cited.addAll(LegalSourceCheck.find(answer));
            guard.writtenTexts.forEach(t -> written.addAll(LegalSourceCheck.find(t)));
        }
        if (amounts.isEmpty() && cited.isEmpty() && written.isEmpty()
                && (amountsOnly || guard.lawContent.notice(answer).isEmpty())) return "";
        guard.opinionInstructions.forEach(s -> {
            FileReadLedger.noteGiven(conversationId, s);
            FileReadLedger.noteLegal(conversationId, null, LegalSourceCheck.fromUser(s));
        });
        var given = FileReadLedger.given(conversationId);
        var sources = FileReadLedger.legal(conversationId);
        amounts.removeIf(a -> LateChargeAmounts.known(a, given));
        if (!amounts.isEmpty()) try {   // 律师更早写过、已经不在上下文里的（压缩或重启过）
            messageService.listHistoryForAssembly(conversationId).stream().filter(m -> "USER".equalsIgnoreCase(m.role()))
                    .forEach(m -> FileReadLedger.noteGiven(conversationId, m.content()));
            var all = FileReadLedger.given(conversationId);
            amounts.removeIf(a -> LateChargeAmounts.known(a, all));
        } catch (RuntimeException e) {
            log.warn("[LateCharge] could not look at the earlier messages of {}: {}", conversationId, LogSafe.why(e));
        }
        cited.removeIf(c -> !guard.lawSource.isExplicitlyFailed(c) && LegalSourceCheck.known(c, sources, Map.of()));
        written.removeIf(c -> !guard.lawSource.isExplicitlyFailed(c) && LegalSourceCheck.known(c, sources, Map.of()));
        if (sources == null) {   // 账记满了：出处不全，不说
            cited.clear();
            written.clear();
        }
        boolean inMatter = projectId != null && projectId.matches("\\d{1,18}"), everyFile = true;
        if (matterAmounts != null && !(amounts.isEmpty() && cited.isEmpty() && written.isEmpty())) try {
            Set<Long> projects = new java.util.LinkedHashSet<>();
            if (inMatter) projects.add(Long.valueOf(projectId));
            FileReadLedger.chatReads(conversationId).read().stream().limit(50)
                    .forEach(id -> projectFileService.findFile(id).ifPresent(f -> projects.add(f.getProjectId())));
            var found = matterAmounts.of(projects, java.time.Duration.ofSeconds(5), !amounts.isEmpty(), !(cited.isEmpty() && written.isEmpty()));
            everyFile = found.clear();   // 金额没找完也说（换一句）；法条没找完不说
            if (!found.legalClear()) {
                cited.clear();
                written.clear();
            }
            amounts.removeIf(a -> LateChargeAmounts.known(a, found.numbers()));
            cited.removeIf(c -> !guard.lawSource.isExplicitlyFailed(c) && LegalSourceCheck.known(c, sources, found.legal()));
            written.removeIf(c -> !guard.lawSource.isExplicitlyFailed(c) && LegalSourceCheck.known(c, sources, found.legal()));
        } catch (RuntimeException e) {
            log.warn("[LateCharge] could not check the files for {}: {}", conversationId, LogSafe.why(e));   // 法条查不了就不说；金额照说
            everyFile = false;
            cited.clear();
            written.clear();
        }
        List<String> notes = new java.util.ArrayList<>();
        if (!amounts.isEmpty()) {
            String text = LateChargeAmounts.find(answer).isEmpty() && guard.shownAmountText != null ? guard.shownAmountText : answer;
            List<String> named = LateChargeAmounts.named(amounts.stream());
            String note = inMatter && everyFile ? com.checkba.service.assignment.AssignmentTexts.lateChargeNotice(text, named)
                    : com.checkba.service.assignment.AssignmentTexts.uncheckedLateChargeNotice(text, named, inMatter);
            if (!answer.endsWith(note)) notes.add(note);
        }
        // 回答里已经点过的，写入的文件里不再点一次
        written.removeIf(w -> cited.stream().anyMatch(c -> c.key().equals(w.key())));
        if (!cited.isEmpty() || !written.isEmpty()) notes.add(com.checkba.service.assignment.AssignmentTexts.legalSourceNotice(
                answer, LegalSourceCheck.named(cited), LegalSourceCheck.named(written)));
        if (!amountsOnly) {
            String mismatch = guard.lawContent.notice(answer);
            if (!mismatch.isEmpty()) notes.add(mismatch);
        }
        return String.join("\n", notes);
    }

    /** 每一段给律师看过的文字里的违约金、利息金额都记下：后面可能还有一轮，最后一段里不一定再写。 */
    private static void noteShownAmounts(RunGuard guard, String content) {
        if (guard.assignmentRun) return;
        String text = userVisibleText(content);
        var found = LateChargeAmounts.find(text);
        if (found.isEmpty()) return;
        guard.shownAmounts.addAll(found);
        guard.shownAmountText = text;
    }

    /** ask_user 问题卡上的金额：问题、选项、选项说明都看。问题说的是违约金时，选项里只写一个金额也算。 */
    private static void noteAskedAmounts(RunGuard guard, AskUserQuestion q) {
        if (guard.assignmentRun) return;
        List<LateChargeAmounts.Amount> found = new java.util.ArrayList<>(LateChargeAmounts.find(q.question()));
        for (var o : q.options()) {
            found.addAll(LateChargeAmounts.inEdit(q.question(), o.label(), null));
            found.addAll(LateChargeAmounts.inEdit(q.question() + " " + o.label(), o.description(), null));
        }
        if (found.isEmpty()) return;
        guard.shownAmounts.addAll(found);
        guard.shownAmountText = q.question();
    }

    /** 停下来等律师（提问、审批、暂停）之前：已经给出的金额照样提醒。最后一轮没有正文时也用它。 */
    private void noteAmountsBeforeStop(RunGuard guard, String projectId) {
        if (guard.amountNote != null || guard.shownAmounts.isEmpty()) return;
        String notice = sourceNotice(guard.conversationId, projectId, guard, "", true);
        if (!notice.isEmpty()) guard.amountNote = notice;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssignmentFileRows(com.checkba.repository.ProjectFileRepository rows) {
        this.assignmentFileRows = rows;
    }

    private com.checkba.repository.AssistantAssignmentRunRepository scheduleRuns;
    private com.checkba.repository.AssistantAssignmentRepository scheduleAssignments;
    private com.checkba.repository.PluginAgentSessionRepository pluginAgentSessions;

    /** 判断「有没有要求记日程」要查的两件事（dev-board#2895）：交办的原话、这个对话是不是插件开的。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setScheduleSources(com.checkba.repository.AssistantAssignmentRunRepository runs,
                                   com.checkba.repository.AssistantAssignmentRepository assignments,
                                   com.checkba.repository.PluginAgentSessionRepository pluginSessions) {
        this.scheduleRuns = runs;
        this.scheduleAssignments = assignments;
        this.pluginAgentSessions = pluginSessions;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssignmentProjectTasks(com.checkba.repository.ProjectTaskRepository tasks) {
        this.assignmentProjectTasks = tasks;
    }

    /** 交办运行里要读的文件不在这次运行的范围内时回给模型的话（白话，按运行语言，不带编号）。 */
    static String assignmentRunOutOfSetRefusal() {
        return LangText.of("这份文件不在这次运行要读的范围里，请只用消息里列出的文件完成。",
                "This file is not among the files for this run; please finish using the files listed in the message.");
    }

    /**
     * Agent/Plan 回合里 skill 收窄时仍补回的 Markdown 记忆工具（dev-board#798 的原始语义：
     * skill 白名单不许把记忆能力藏掉）。没被 skill 收窄的回合只补只读的三个（{@link #ASK_MEMORY_TOOLS}，
     * 每轮注入的记忆索引点名要 memory_read），写入三个归 memory 类目走渐进披露放回（dev-board#1073）。
     */
    static final Set<String> MEMORY_TOOLS = Set.of(
            "memory_list", "memory_read", "memory_search", "memory_write", "memory_edit", "memory_delete");
    /** PLAN 模式拒绝非只读工具时交给模型的结果（dev-board#1978）。 */
    static final String PLAN_MODE_TOOL_REFUSAL = "Error: PLAN mode permits only read-only tools until the user approves "
            + "the plan. Nothing was changed. Output the implementation_plan artifact and stop; execution starts when "
            + "the user clicks Proceed.";
    /** 用户本句明确说了不改文件（dev-board#2531）：写入类工具不下发、不分发，回给模型的说明。 */
    static final String RESTORE_CHECKPOINT_TOOL = "doc_restore_checkpoint";
    /**
     * 「不改文件」轮次另外要拦的：没有 MODIFIED / DESTRUCTIVE 声明、却会改既有文件的工具。子任务的工具范围
     * 不受本轮限制（SubAgentService 不知道本轮说了不改），一并不给（复审 2 轮）。
     */
    static final Set<String> NO_EDIT_ALSO_BLOCKED = Set.of("text_find_replace", "ref_edit", "move_files",
            "rename_project_file", "version_pull", "dispatch_subtask");
    static final String NO_EDIT_TOOL_REFUSAL = "Error: The user said not to change the file in this message, so no write "
            + "tool runs in this turn. Nothing was changed. Answer in text only; if a change would help, describe it and "
            + "let the user ask for it in a later message.";

    static final String CONTRACT_REVIEW_SKILL = "contract-review";
    /** 正文里的 {@code <question>} 没有编号（问题卡才有）；回答是普通消息，不会拿它来对号。 */
    private static final String PLAIN_QUESTION = "question";
    /** 只要求标出问题的合同审查（dev-board#2826）里仍可用的：写、改、删批注，以及撤销。 */
    static final Set<String> MARK_ONLY_TOOLS = Set.of("doc_add_comment", "doc_update_comment",
            "doc_delete_comment", "doc_undo", "doc_restore_checkpoint",
            "office_add_comment", "office_update_comment", "office_delete_comment");
    static final String MARK_ONLY_TOOL_REFUSAL = "Error: The user asked to mark problems, not to change the text, so tools that "
            + "change the text do not run in this review. Nothing was changed. Write the suggested wording into a comment, and say "
            + "in the final answer that the user can ask for the changes to be made.";
    static final String MARK_ONLY_NOTE_ZH = "[系统提醒] 用户只要求标出问题：这次只写批注，不改正文，建议的改法写在批注里。"
            + "需要先问代表哪一方的，照常先问。交付时用一句话告诉用户：正文没有改动，需要的话说一声「按批注修改」即可。";
    static final String MARK_ONLY_NOTE_EN = "[System reminder] The user only asked to mark problems: write comments only, do not change the text, "
            + "and put suggested wording into the comments. If you need to ask which side the user is on, still ask first. In the final answer tell the user in "
            + "one sentence that the text was not changed and that they can ask for it, for example with \"make the changes from the comments\".";
    static final String MARK_ONLY_SUBTASK_REFUSAL = "Error: Sub-tasks are not started in a review that only marks problems, because they "
            + "have their own editing tools. Do this step yourself with the search and reading tools.";
    static final int STREAM_RECOVERY_LIMIT = 256 * 1024;
    static final int EXECUTION_LOG_LIMIT = 512 * 1024;
    static final String STREAM_TRUNCATED_MARKER =
            "[早期流式输出因长度限制已省略 / Earlier streamed output omitted due to length limit]\n";
    static final String EXECUTION_LOG_TRUNCATED_MARKER =
            "<process name=\"历史日志\"><tool_output status=\"TRUNCATED\">"
                    + "早期工具日志因长度限制已省略；模型上下文中的工具结果不受影响。"
                    + "</tool_output></process>\n";

    // LLM 失败自动重试：退避档位与次数上限按错误类型区分（见 LlmErrorClassifier.Kind），
    // 且仅在本轮尚未流出任何 token 时重放（对话状态未被污染，重放安全且用户无感知重复内容）；
    // 重试预算耗尽或模型下线时改走故障转移链（ai.failover），仍在同一计费通道内换模型

    // 流无活动看门狗：超过该秒数没有任何 token 到达即判定本轮停滞（配合 timeout 调大后的兜底）
    private static final int STREAM_INACTIVITY_TIMEOUT_SECONDS = 180;
    // 首字节时限：一个 token 都没到过时用这条（短得多）。停滞时限要照顾"生成长工具参数时中途静默"，
    // 但"从头到尾零字节"没有这种正当理由，让用户干等满 180s 纯粹是白等
    private static final int STREAM_FIRST_TOKEN_TIMEOUT_SECONDS = 60;
    // 窗口内提前换家（dev-board#2233 后续）：回合第一轮只出过空白、无思考无工具增量时，静默这么久就先换家重发。
    // 实测 DeepInfra 出一个换行后停 3–7 分钟（mt2 r5 4/4）；0 = 关，只按停滞时限。
    @org.springframework.beans.factory.annotation.Value("${ai.stream.pre-text-stall-seconds:45}")
    int preTextStallSeconds = 45;
    // Package visibility permits deterministic stalled-parser tests without waiting minutes.
    java.time.Duration attachmentPreparationTimeout = java.time.Duration.ofSeconds(120);
    java.time.Duration attachmentReadTimeout = java.time.Duration.ofSeconds(180);

    /** 用户的「今天」（dev-board#2588）：交办的目标日期按它判断。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    UserClock userClock = new UserClock(false, "cn");

    /**
     * 轮次回调的统一入口：试用计量（TrialTurnScope）+ 本轮计费标记（Q24，PlatformTurnScope），
     * 让这一轮里的辅助平台调用（标题、压缩、附件识读……）也算进页脚的「本轮 ¥」。
     */
    private void runInTurn(RunGuard guard, Runnable body) {
        String tag = installIdentity == null ? null : installIdentity.turnTag(guard.conversationId, guard.runId);
        // 界面语言也要在回调线程上重建（QA N8）：onComplete/onError 跑在 HTTP 客户端线程或 turnExecutor 上，
        // 轮次开头建的 AppLanguageScope 不跟过来，工具结果里的 LangText 就退回全局 app.language。
        // 请求没带语言（桌面端）时 run(null) 沿用外层，行为不变。
        String lang = guard.originalRequest == null ? null : guard.originalRequest.getAppLanguage();
        com.checkba.service.ai.own.OwnAiConversationScope.Binding ownBinding = guard.ownAccountBinding;
        Runnable scoped = () -> com.checkba.service.AppLanguageScope.run(lang, () -> com.checkba.service.trial.TrialTurnScope.run(
                guard.platformUsed, () -> PlatformTurnScope.run(tag, body)));
        if (ownBinding != null) {
            com.checkba.service.ai.own.OwnAiConversationScope.run(ownBinding, scoped);
        } else {
            scoped.run();
        }
    }

    private <T> T boundedAttachmentRead(RunGuard guard, java.util.function.Supplier<T> read,
                                      java.time.Duration timeout) {
        String language = guard.originalRequest != null && guard.originalRequest.getAppLanguage() != null
                ? guard.originalRequest.getAppLanguage() : com.checkba.service.AppLanguageScope.current();
        Long scopedUser = PlatformAiUserScope.current();
        return BoundedAttachmentRead.await(() -> com.checkba.service.AppLanguageScope.call(language,
                () -> PlatformAiUserScope.call(scopedUser, () -> {
                    java.util.concurrent.atomic.AtomicReference<T> result = new java.util.concurrent.atomic.AtomicReference<>();
                    try {
                        runInTurn(guard, () -> result.set(read.get()));
                        return result.get();
                    } finally {
                        com.checkba.service.ai.context.ProjectContextHolder.clear();
                        editorBridgeService.clearCurrentConversationId();
                    }
                })), () -> guard.isCancelled() || !isCurrentRun(guard), timeout);
    }

    private String attachmentMessage(RunGuard guard, String key) {
        String language = guard.originalRequest == null ? null : guard.originalRequest.getAppLanguage();
        return com.checkba.service.AppLanguageScope.call(language,
                () -> com.checkba.service.ai.tools.AttachmentMessages.text(key));
    }

    private void attachmentReadFailed(RunGuard guard, String projectId, Long userId,
                                      StringBuilder executionLog, BoundedAttachmentRead.Unavailable failure) {
        String message = attachmentMessage(guard, failure.busy() ? "attachmentReaderBusy" : "contextPreparationTimeout");
        if (executionLog == null) saveAssistantMessageQuietly(guard, projectId, userId, message);
        else {
            if (guard.pendingAttachmentRead != null) appendBoundedExecutionLog(executionLog, guard.pendingAttachmentRead);
            appendBoundedExecutionLog(executionLog, "\n" + message);
        }
        String code = failure.busy() ? "ATTACHMENT_READER_BUSY" : "CONTEXT_PREPARATION_TIMEOUT";
        String key = failure.busy() ? "chat.attachmentReaderBusy" : "chat.contextPreparationTimeout";
        finishWithError(guard, projectId, userId,
                "{\"code\":\"" + code + "\",\"messageKey\":\"" + key + "\",\"message\":\""
                        + jsonEscape(message) + "\"}", executionLog, null);
    }

    private static final class AttachmentsRequireTools extends RuntimeException {}

    /** Whether this chat stays on this computer; asked again after its messages were read, since the mark is saved before what it covers. */
    private boolean staysLocal(RunGuard guard) {
        if (guard == null) return false;
        if (!guard.localOnly && guard.conversationId != null && messageService.localOnly(guard.conversationId)) {
            guard.localOnly = true;
            guard.abandonDecision();
        }
        return guard.localOnly;
    }

    /** The chat used notes set to local AI only and the model in use is not on this computer (dev-board#3009). */
    private void finishLocalOnly(RunGuard guard, String projectId, Long userId, StringBuilder executionLog) {
        finishWithError(guard, projectId, userId,
                "This chat stays with a local AI" + AiFailureNotices.tag(AiFailureNotices.LOCAL_ONLY_CHAT),
                executionLog, AiFailureNotices.text(AiFailureNotices.LOCAL_ONLY_CHAT), true);
    }

    private void requireAttachmentTools(TurnContextLedger ledger, String modelId) {
        if (ledger.deferred && (chatModelFactory.usesProviderCatalog() || chatModelFactory.usesOwnAccount())
                && !chatModelFactory.effectiveModelSupportsTools(modelId)) throw new AttachmentsRequireTools();
    }

    private void attachmentToolsRequired(RunGuard guard, String projectId, Long userId, StringBuilder executionLog) {
        String message = attachmentMessage(guard, "attachmentsRequireTools");
        if (executionLog == null) saveAssistantMessageQuietly(guard, projectId, userId, message);
        else appendBoundedExecutionLog(executionLog, "\n" + message);
        finishWithError(guard, projectId, userId,
                "{\"code\":\"ATTACHMENTS_REQUIRE_TOOLS\",\"messageKey\":\"chat.attachmentsRequireTools\",\"message\":\""
                        + jsonEscape(message) + "\"}", executionLog, null);
    }

    private static final java.util.concurrent.ScheduledExecutorService LLM_RETRY_SCHEDULER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "llm-retry-scheduler");
                t.setDaemon(true);
                return t;
            });
    private static final java.util.concurrent.ExecutorService TITLE_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    1, 4, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>(128),
                    r -> {
                        Thread t = new Thread(r, "awd-title-gen");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());

    private static final class FileChangeTurn {
        String clientRequestId;
        Long assistantMessageId;
        final java.util.Set<String> reported = new java.util.HashSet<>();
        final java.util.List<com.checkba.model.entity.ConversationFileChange> pending = new java.util.ArrayList<>();
    }

    /**
     * 单次 Agent 运行（= 一个轮次 = 一个 runId）的全部状态（随递归与两处回调传递）。
     *
     * <p><b>轮次隔离的落点就是这个对象（dev-board#533，审计「留给维护者拍板」第 2、4 条）</b>：
     * 取消标志、流式缓冲、本轮 ASSISTANT 行 id、SSE 连接代次此前都是
     * conversationId -&gt; 单槽 的 map，同一会话的两个并发轮次（双击发送 / 两个标签页 /
     * 客户端重试 / 手机端镜像同一会话）会互相踩：
     * <ul>
     *   <li>后起一轮把行 id 槽清掉，先起那一轮收尾时拿到<b>别人的行 id</b> 去 update，
     *       两轮回复合并成一行、其中一轮的正文永久消失；</li>
     *   <li>后起一轮开头无条件 {@code cancelledConversations.remove(conversationId)}，
     *       把上一轮尚未生效的取消标志擦掉——用户点了停止，旧轮次却一路跑到底。</li>
     * </ul>
     * 现在这些字段都挂在本对象上，每轮一个，谁也够不着谁。
     *
     * <p>会话级的副作用（run_state 状态点、bubble_end/cancelled/error、关流、过卷游标）
     * 只有<b>当前轮次</b>才允许写，见 {@link AgentOrchestrator#isCurrentRun}——否则被取代的
     * 旧轮次收尾时会把新轮次的 UI 状态一并终结掉。
     */
    static final class RunGuard {
        /** 归属会话。SSE / 状态点 / 落库都按它寻址。 */
        final String conversationId;
        /** 本轮标识。SkillRouter 的生效集合、日志与排障都按它索引；进程内唯一即可，不入库。 */
        final String runId;
        /**
         * 本轮开始时记下的 SSE 连接代次：收尾时 close() 原样带回，
         * 防止跑了半天的旧一轮把期间用户重连建立的新连接误杀（见 SseEmitterService.close）。
         */
        final long connectionEpoch;
        /** 这一轮成功写进文件的字（dev-board#2969）：收尾时核对里面的法条与利率。 */
        final List<String> writtenTexts = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** 这一轮真正写进文件的有哪几处：步骤没执行时附在回执后面，不让模型凭记忆说。 */
        final TurnWrites writes = new TurnWrites();
        /** 回答里的违约金、利息金额在文件里没找到、法条或利率没有出处时给律师看的话（dev-board#2810、#2969）：随 bubble_end 下发、单独存一列，不进正文。 */
        String amountNote;
        /** 这一轮显示过的文字里的违约金、利息金额，和最近一段含金额的文字（定提醒用哪种语言）。 */
        final List<LateChargeAmounts.Amount> shownAmounts = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile String shownAmountText;
        /** 这一段最近一次存下的正文（未拼接续写前缀）：最后一轮没有正文、只补存提醒时原样再存。 */
        String savedContent;
        /** 换到备用模型后，真正写出回答的那个模型的显示名：随 bubble_end 下发、单独存一列；没换过为 null。 */
        volatile String answeredModel;
        /** 还没并进执行日志的已流出正文（取消、出错与空末轮保存半截内容用）；并进执行日志时清空。 */
        private final StringBuilder streamContent = new StringBuilder();
        /** 这一段（一条助手消息）里流出的全部模型正文：断线重连 state_recovery 的 content，只在新的一段开始时清空。
         *  只读 content 的旧 Office/WPS 任务窗格靠它，不能随上面那份一起清（#3050 B5）。 */
        private final StringBuilder recoveryContent = new StringBuilder();
        /** 刚过价格闸的付费工具只能花哪个账户的余额；null = 不限（见 PaidCallScope，dev-board#2827）。 */
        String checkedPayer;
        /** 本轮锁定的按对话自有 AI 绑定（null = 沿用全局设置；OFFICIAL = 官方 AI；provider = 指定自有账户）。 */
        volatile com.checkba.service.ai.own.OwnAiConversationScope.Binding ownAccountBinding;
        /** 选择器里选的模型（可为 auto）：交办确认卡按它定模型（dev-board#2817）。 */
        volatile String requestedModelId;
        /** X39：续写时被续上的那条回答的干净正文（去掉中断标记），作为本轮落库内容的前缀。 */
        String continuationPrefix;
        /** D34：最近一次工具调用是否失败（伪工具 final 无正文时据此决定重试还是收尾）。 */
        volatile boolean lastToolFailed;
        /** D34：本轮是否已为「失败后空 final」补过一次「请回复用户」的提醒（每轮至多一次）。 */
        boolean finalNudged;
        /**
         * 当前助手段已经给用户看过的一切（正文 + 工具过程 + 思考，按发生顺序带时间戳），
         * 以及随消息落库的思考全文（dev-board#1060）。见 {@link TurnStreamTrace}。
         */
        final TurnStreamTrace trace = new TurnStreamTrace();
        /** 本轮 ASSISTANT 消息的行 ID：本轮内的增量/最终保存更新同一行，跨轮次互不覆盖。 */
        private volatile Long assistantMessageId;
        private volatile String clientRequestId;
        private String inboxItemId;
        /** Started from the queue when the previous turn ended, not by the user writing after it. */
        private boolean drained;
        private volatile boolean restartRequested;
        private volatile String restartAttemptId;
        private volatile boolean restartUnsafe;
        /** 对话用到了「只用本机 AI」的笔记（dev-board#3009）：只能发给本机的模型，不带工具，也不拿它生成别的东西。 */
        private volatile boolean localOnly;
        /** 本次发送实际使用的是否为网站 AI 网关连接（dev-board#3172）：发请求时绑定，出错后不再重查账户。 */
        volatile boolean websiteGateway;
        private AiAgentController.AgentChatRequest originalRequest;
        private FileChangeTurn fileChangeTurn = new FileChangeTurn();
        /** 本轮的取消标志。只有 {@link AgentOrchestrator#setCancelled} 解析到的那一轮会被置位。 */
        private final java.util.concurrent.atomic.AtomicBoolean cancelled =
                new java.util.concurrent.atomic.AtomicBoolean();
        /**
         * 用户点了「暂停」：只在下一次调用模型之前生效（上一批工具已全部执行完、结果已入栈），
         * 绝不停在工具中间。轮次级，新一轮是新的 RunGuard，不会粘到下一轮。
         */
        private final java.util.concurrent.atomic.AtomicBoolean pauseRequested =
                new java.util.concurrent.atomic.AtomicBoolean();
        /** 本轮成功的文档写入类工具调用次数（停止时的「已完成 N 次修改」）。 */
        private final java.util.concurrent.atomic.AtomicInteger documentEdits =
                new java.util.concurrent.atomic.AtomicInteger();
        /** One optional decision on the original input; never include later steering text. */
        private volatile DecisionAssistContext decisionContext;
        private String decisionInput;
        private volatile boolean decisionAttempted;
        private volatile boolean decisionAbandoned;
        private volatile boolean assistedDisclosure;

        synchronized void abandonDecision() {
            decisionAbandoned = true;
            decisionAttempted = true;
            assistedDisclosure = false;
            DecisionAssistContext context = decisionContext;
            if (context != null) context.cancel();
        }
        /**
         * 本轮是否成功调用过文档编辑工具（doc_/sheet_/slide_）。随 bubble_end 下发给前端，
         * 决定「用到文档」那组手动操作还要不要出（dev-board#728）。
         * 工具分发跑在流式回调线程、读取在收尾线程，故 volatile。
         */
        private volatile boolean documentEdited;
        private volatile String pendingAttachmentRead;

        /** 试用计量：本轮是否调用过云端平台通道（{@link com.checkba.service.trial.TrialTurnScope}）。 */
        final java.util.concurrent.atomic.AtomicBoolean platformUsed =
                new java.util.concurrent.atomic.AtomicBoolean();
        /** 试用计量：本轮是否已向用户交付过非空助手正文（「可展示结果」，规格 §2）。 */
        private volatile boolean producedText;
        /** C34：上一次流式途中落库的时刻与正文长度（节流用；起点是本轮开始，首存在一个间隔之后）。 */
        volatile long lastPartialSaveAt = System.currentTimeMillis();
        volatile int lastPartialSavedLength;
        /** 试用计量：发起本轮的本机用户（只用于写本地缓存行）。 */
        volatile Long userId;
        volatile String trialAccountFingerprint;
        /** 试用计量：同一轮只上报一次（bubble_end 可能从多处发出）。 */
        final java.util.concurrent.atomic.AtomicBoolean trialReported =
                new java.util.concurrent.atomic.AtomicBoolean();

        RunGuard(String conversationId, String runId, long connectionEpoch) {
            this.conversationId = conversationId;
            this.runId = runId;
            this.connectionEpoch = connectionEpoch;
        }

        /** 流式 token 与恢复快照跨线程（HTTP 流线程写、SSE /connect 线程读），必须同步。 */
        void appendStream(String token) {
            if (token == null || token.isEmpty()) return;
            if (!token.isBlank()) producedText = true;
            trace.recordText(token);
            synchronized (streamContent) {
                appendBoundedTail(streamContent, token, STREAM_RECOVERY_LIMIT,
                        STREAM_TRUNCATED_MARKER, false);
                appendBoundedTail(recoveryContent, token, STREAM_RECOVERY_LIMIT,
                        STREAM_TRUNCATED_MARKER, false);
            }
        }

        /** 思考增量：只进回放日志与思考记录，不进正文快照（思考文本不是正文）。 */
        void appendReasoning(String delta) {
            trace.recordReasoning(delta);
        }

        String streamSnapshot() {
            synchronized (streamContent) {
                return streamContent.toString();
            }
        }

        String takeStreamSnapshot() {
            synchronized (streamContent) {
                String snapshot = streamContent.toString();
                streamContent.setLength(0);
                return snapshot;
            }
        }

        /** state_recovery 的 content：这一段流出的全部模型正文（并进执行日志不清它）。 */
        String recoverySnapshot() {
            synchronized (streamContent) {
                return recoveryContent.toString();
            }
        }

        synchronized void startAssistantSegment() {
            assistantMessageId = null;
            savedContent = null;
            notSavedLead = null;
            fileChangeTurn = new FileChangeTurn();
            synchronized (streamContent) {
                recoveryContent.setLength(0);
            }
            // 新的一段是一条新消息、前端也是一个新气泡：回放与思考记录都从空开始
            trace.resetSegment();
        }

        /**
         * 本轮在途 LLM 请求的取消句柄（okhttp Call::cancel）。取消时立刻掐断它，
         * 否则上游会把这一轮生成完、输出 token 全额计费（审计 C-03）。
         * 写在流式线程、读在控制器线程，故 volatile；不可取消的通道（本地 Ollama、
         * 脚本模型）恒为 null，行为与改造前一致。
         */
        private volatile Runnable inflightCanceller;

        /**
         * 记下本轮刚发出的那次请求。<b>登记之后必须再查一次取消标志</b>：
         * 「发请求」与「点停止」是两个线程，标志可能恰好落在这两步之间——
         * 不补这一下，那一次请求就永远没人去掐。
         */
        void trackInflight(Runnable canceller) {
            this.inflightCanceller = canceller;
            if (canceller != null && cancelled.get()) cancelInflight();
        }

        synchronized void cancel() {
            cancelled.set(true);
            abandonDecision();
            cancelInflight();
        }

        private void cancelInflight() {
            Runnable canceller = inflightCanceller;
            if (canceller == null) return;
            try {
                canceller.run();
            } catch (Exception e) {
                // 掐不断只是省不下钱，绝不能让「停止」这条路本身失败
                log.warn("Failed to cancel the in-flight LLM request of run {}", runId, LogSafe.trace(e));
            }
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        /**
         * 记一次工具执行结果。两个条件缺一不可：
         * <ul>
         *   <li><b>成功返回</b>——失败的调用什么都没写进文档，按它藏掉「用到文档」
         *       等于把用户唯一的补救入口一起藏了；</li>
         *   <li><b>是写入类工具</b>（{@link ClientCapabilityService#isDocumentWritingTool}）——
         *       读取/定位/打开类不算。「让 AI 先读文档再起草条款」正是最该出按钮的场景，
         *       按宽前缀判会把它误藏（dev-board#728）。</li>
         * </ul>
         * 置位后不再清零：本轮改过就是改过，后面再跑几个读取工具也不会把它改回来。
         */
        void noteToolResult(String toolName, boolean success) {
            if (toolName != null) toolsRun.add(toolName);
            if (toolName != null && success) toolsSucceeded.add(toolName);
            lastToolFailed = !success;
            if (success && ClientCapabilityService.isDocumentWritingTool(toolName)) {
                documentEdited = true;
                documentEdits.incrementAndGet();
            }
            if (success && ("save_memory".equals(toolName) || "assistant_remember".equals(toolName) || "memory_write".equals(toolName)
                    || "update_project_info".equals(toolName))) {
                memorySaved = true;
            }
        }

        /** 本轮实际执行过的工具（不论成败），供「声称做了却没调用」检查。 */
        final java.util.Set<String> toolsRun = java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** 本轮成功返回的工具，供「口头宣称写入、却没有成功的写入工具」检查（dev-board#2105）。 */
        final java.util.Set<String> toolsSucceeded = java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** 「声称做了却没调用」每轮最多纠正一次。 */
        boolean claimNudged;
        /** 本轮有一次出图真的登记了新文件（或同一份 items 刚出过图），dev-board#2130。 */
        volatile boolean diagramDelivered;
        /** 本轮调过出图工具但没登记出任何新文件。 */
        volatile boolean diagramRenderFailed;
        /**
         * 本轮里带工具调用的那些回合的正文（dev-board#2105 后续）：Haiku 把「已为项目创建了事项…」写在和 task_list
         * 同一回合里，收尾回答只是列表，只查收尾回答就漏了。
         */
        final StringBuilder toolRoundText = new StringBuilder();
        /** 「要列事项却没调 task_list」每轮最多纠正一次。 */
        boolean relistNudged;
        /** 活跃文档被截断时的全文结论闸（dev-board#1902）。 */
        final ReviewCoverageGate coverage = new ReviewCoverageGate();
        /** 文件覆盖闸（dev-board#2467）：没逐份读完不许说「共 N 份」，逐份核查后第一行写覆盖情况。 */
        final FileCoverageGate fileCoverage = new FileCoverageGate();
        /** 日期可能在哪些文件里（dev-board#2588）：没打开 / 没能读取 / 只读了一部分的近期文件，问到日期时点名。 */
        final DateSources dateSources = new DateSources();
        /** 这一次工具调用里工具写给模型看的话（ToolContext.modelNote），接在它的结果后面。 */
        final StringBuilder modelNote = new StringBuilder();
        /** 上面那条提示：每次请求模型前重算，有回应就从消息栈里拿掉，不进历史。 */
        dev.langchain4j.data.message.UserMessage dateFilesNote;
        /** 本轮是否已成功落盘记忆（save_memory / memory_write），供「记住」硬保险判定。 */
        volatile boolean memorySaved;
        /** 「没有存进记忆」已放在这一段回答的最前面（dev-board#2791）；落库时补在正文前。null = 没有。 */
        volatile String notSavedLead;
        /** 这一轮已经说过「没有存进记忆」（开头说的）：插话另起一条回答也不再说。 */
        volatile boolean notSavedTold;
        /** 「记住」硬保险每轮最多补救一次。 */
        boolean rememberNudged;
        /** 文字形式的工具调用未执行 / 只有 thinking 的轮次，每轮最多纠正一次（gap P2）。 */
        boolean protocolNudged;

        boolean documentEdited() {
            return documentEdited;
        }

        /**
         * 直接写文本文件字节的工具（write_file overwrite / text_find_replace）写成功、且撤销快照已建好：
         * 它们不是 doc_/sheet_/slide_ 编辑原语，noteToolResult 不会置位，「撤销本次 AI 修改」入口
         * 因此从不出现（dev-board#2087）。没建成快照的不置位——入口不许给出撤不了的撤销。
         */
        void noteUndoableFileWrite() {
            documentEdited = true;
            documentEdits.incrementAndGet();
        }

        // 原地打转检测：滑动窗口，识别 A/A/A 与 A/B/A/B 两种重复模式，先干预后熔断
        final StuckDetector stuck = new StuckDetector();
        // 坏轮次的隐形自纠：工具轮数提醒 + 撤销打转提醒，只提醒不暂停（gap R5 / P4，阈值见 RunBudget）
        final RunBudget budget = new RunBudget();
        // 法源不可用收口（gap P8）：法宝回不可用标记后，网页替代查询封顶 + 收尾一次「未核实」提醒
        final LawSourceDownPolicy lawSource = new LawSourceDownPolicy();
        // 本轮查到的条文原文与回答内容比对（dev-board#3072）：直接引用原话或数字/期限不一致时提示
        final LawArticleContentCheck lawContent = new LawArticleContentCheck();
        // 企业数据问答（dev-board#1922）：企查查优先、算式复核、覆盖不全不给否定结论
        final EnterpriseFiguresPolicy figures = new EnterpriseFiguresPolicy();
        boolean lawSourceFirstAllowed;
        // 多处修改收尾时系统代做的写后核对（gap P5），每轮最多一次，干净时对用户不可见
        final PostWriteCheck writeCheck = new PostWriteCheck();
        // 已经试过并失败的模型（含当前模型），故障转移时跳过
        final Set<String> triedModels = new java.util.LinkedHashSet<>();
        // 本轮遇到过零留存拒绝（#2274 复审 B1'）：之后每一跳都只许换到零留存模型，随重启检查点保存
        boolean zeroRetentionRefused;
        /** 本轮因为「没有给出回答」换过一次模型（dev-board#2894）：之后不论什么错误都不再换。随重启检查点保存。 */
        boolean emptyAnswerSwitched;
        /**
         * 换来的模型还没有成功跑完它接手的那一轮（dev-board#2894）：这期间只发一次付费请求：不重试、不压缩重放、
         * 传输层不换家重发，出错就按那个错误收尾；不花钱的重发（同一请求 id 的连接重试、402 与限价被拒后的重发）照旧。它成功跑完一轮就清掉，网络错误的常规重试照旧。随重启检查点保存。
         */
        volatile boolean emptyAnswerRoundPending;
        /** 本轮真正执行过的工具里，有会改东西的成功了、结局未知或只做了一部分（置位后不清零，dev-board#2894）。 */
        volatile boolean toolChangedSomething;
        /** 本轮有工具返回了明确声明结局未知的回执（outcomeUnknown=true，如编辑器桥超时或插件部分写入未确认，dev-board#2279）。 */
        volatile boolean toolOutcomeUnknown;
        /** 重启之前这一轮已经改动过东西（{@link #changedSomething} 的依据不全在检查点里）。 */
        boolean changedBeforeRestart;
        /** The intl ToS-403 safety net switches to the backup model at most once per run. */
        boolean providerTermsFallbackUsed;
        int consecutiveFailures;
        // 本轮 LLM 调用的失败重试次数（每个成功完成的轮次、每次切模型后清零）
        int llmRetries;
        // 截断/未闭合 <tool_code> 的纠正轮次数（防纠正本身进入死循环）
        int malformedToolRounds;
        // One tool-free completion round after a document stream omitted its chat summary.
        boolean documentSummaryOnly;
        // dev-board#2413: a streamed body is in the document; rounds the model spent on tools after it (self-review cap)
        boolean streamBodyWritten;
        int roundsAfterStreamBody;
        // dev-board#2435: the closing note came back in Chinese for a request without Han characters; one tool-free
        // rewrite round in the user's language (the summary-only machinery, without its fallback text)
        boolean languageRewrite;
        boolean languageChecked;
        // 「正文没有完整写进文档」本轮已经说过（PR #2950）：各条收尾都会查，只说一次
        boolean streamWriteTold;
        // The summary-only round answered with a tool call once already; the next one is final (dev-board#2229).
        boolean documentSummaryRetried;
        // 流式写入轮一个字正文都没落进文档的悄悄重试已用掉（dev-board#2238）：再空一次就是真错误，结束本轮
        boolean emptyStreamRetried;
        // 上下文溢出后的强制压缩重试次数（每个成功完成的轮次清零；上限 1，压不动就终态）
        int overflowCompactions;
        // 当前活跃文档 ID（来自 activeContext 或 doc_open_file），用于修改前自动创建检查点
        Long activeFileId;
        // Frozen at run start; opening reference files must not redirect new outputs.
        Long defaultOutputFolderId;
        // 活跃文档名（仅用于给模型的反馈文案）
        String activeFileName;
        /** 本轮用户消息原文：注入 ToolContext.userMessage（原生与 XML 工具路径共用 dispatchTool）。 */
        volatile String userMessage;
        /**
         * dev-board#1097 法律意见书收尾补检（机制与边界见 {@link OpinionCompletionCheck}）：
         * opinionCompletionCheckDone — 服务端兜底核验一轮最多一次，派发前置位，成败都不再补第二次；
         * opinionInstructions — 本轮用户指令（原指令在前、插话按顺序），核验时作为授权范围数据；
         * opinionTargetFileId/Name — 本轮开始时绑定的活跃文档，核验目标以它为准。
         */
        volatile boolean opinionCompletionCheckDone;
        final java.util.List<String> opinionInstructions = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** Mid-run interjections only (not the task, not answers to the AI's own questions): the steer learner's input. */
        final java.util.List<String> steerInstructions = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile Long opinionTargetFileId;
        volatile String opinionTargetFileName;
        java.util.List<String> clarificationSkillIds = java.util.List.of();
        /** 直接打字回答合同审查里的提问（没有点问题卡）时的那条消息；其余为 null（dev-board#2826）。 */
        volatile String typedReply;
        /** dev-board#1481：本轮运行期触发过的 Harness 自愈记录与待配对的回退信号。 */
        final java.util.List<com.checkba.service.ai.harness.HarnessDiagnosticService.HarnessAdaptation> harnessAdaptations =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile com.checkba.service.ai.harness.HarnessEvolutionService.PendingRollbackSignal pendingRollbackSignal;
        /**
         * 本轮下发工具时用的活跃文档类型（dev-board#729 ①）：doc / sheet / slide，
         * null = 不裁剪（没有活跃文档、纯文本、或本轮中途换过文档类型）。
         *
         * <p><b>一轮内只算一次</b>：runLoop 每次递归都按它取工具集，如果每轮重算，
         * 模型上一轮看得见的工具这一轮可能就没了——它已经在 messages 里宣布要调那个工具，
         * 通道会直接 400。唯一的改写点是 {@link #dispatchTool} 里的 doc_open_file 切类型分支。
         */
        String activeDocKind;
        /**
         * 没开文件态（tool-surface-audit S1）：LOWA 会话且起跑时没有活跃文档。此态下核心集不含文档编辑原语，
         * 打开 / 新建文档成功后清零（只放宽，与 activeDocKind 的中途放宽同一契约）。
         */
        volatile boolean noFileEntrySet;
        /** 网页版会话的轮次：占一个每用户活跃名额（{@link #WEB_ACTIVE_RUNS_PER_USER}），收尾时释放。 */
        volatile boolean webClient;
        /**
         * 起跑时（关键词 / skill 预放回之后）的展开集快照。展开集之后再增长 = 模型经 list_tools / 点名 / 决策辅助
         * 明确要了某个类目，此时没开文件态的编辑原语过滤不再适用（明确要的就给全）。null = 没有快照，按不过滤处理。
         */
        volatile java.util.Set<String> noFileBaselineCategories;
        /**
         * 本轮确定用不了、因而不下发给模型的工具名（dev-board#750）：账户没连时的
         * law_* / search_web / qichacha_* / tushare_query 之类。
         *
         * <p><b>与 activeDocKind 同一条契约：一轮内只算一次</b>，而且这一个连中途放宽的口子
         * 都没有——账户状态不会在一轮对话中间变，真变了也由下一轮接住。每轮重算等于让模型
         * 上一轮宣布要调的工具这一轮消失，通道直接 400。
         */
        java.util.Set<String> unusableTools = java.util.Set.of();
        /** 交办的后台运行（会话范围 assignment，dev-board#2509）：不起标题、不归类、不写记忆、不自进化。 */
        boolean assignmentRun;
        /** 交办内容本身要求把日期记进日程（dev-board#2895）：只有这时这次运行才能用 task_create。 */
        boolean assignmentMaySchedule;
        /** 用户没说过的话（续写指令），判断「有没有要求记日程」时不看。 */
        String syntheticMessage;
        /** 助理上一条回复：用户只答「加吧」时，要看它提议过什么。 */
        String previousAnswer;
        /** 助理自己的对话（dev-board#2588，按项目类型判，{@link #enterAssistantChat}）：只有名单里的工具，不归类、不写项目记忆、不自进化。 */
        boolean assistantChat;
        /** 从手机或网页远程发起的一轮（dev-board#1918，取自这一轮自己的请求）：只读，见 {@code RemoteTurnPolicy}。只跟这一轮，不进会话状态。 */
        boolean remoteReadOnly;
        /** 这个对话里，个人习惯由律师点头才记（桌面端的案件对话）。 */
        volatile boolean asksToKeep;
        /** 续写中断的回答时，被打断的那条用户消息。 */
        volatile String keepBefore;
        /** 律师记下的话，和他在这个对话里先前说过的（新的在前）：两种字面写法由程序写对。 */
        volatile java.util.List<String> keptLines = java.util.List.of();
        volatile java.util.List<String> saidBefore = java.util.List.of();

        com.checkba.service.ai.keep.KeptForms keptForms() {
            if (keptLines.isEmpty()) return com.checkba.service.ai.keep.KeptForms.NONE;
            java.util.List<String> said = new java.util.ArrayList<>(opinionInstructions);
            java.util.Collections.reverse(said);
            said.addAll(saidBefore);
            return com.checkba.service.ai.keep.KeptForms.of(keptLines, said);
        }
        /** 这一轮正常结束、律师说了「以后都这样」：随 bubble_end 告诉前端来问。 */
        boolean keepAsked;
        /** 本轮下发了交办工具（{@code AssignmentTools.offeredIn}，复审 M1 的同一个判定）。 */
        boolean assignmentOffered;
        /** 交办运行到了单次花费上限（第一级花费闸）：不再读文件，用已读到的写完。 */
        boolean assignmentReadingClosed;
        /**
         * 正处在写稿那一轮（不带工具，复审 17 R17-2 B）：重试、换模型、溢出压缩后重发都还是这一轮，工具照旧不给，
         * 第二级（月上限）照旧每次重发前判（复审 18 R18-1）。
         */
        boolean assignmentDrafting;
        /** 写稿那一轮已经完成、有了回应（在空响应判定之后才记）：之后不再发请求，收尾。 */
        boolean assignmentDraftDone;
        /** 写稿那一轮回来的不是正文（只有工具调用或空）后重发了几次（最多 {@link #ASSIGNMENT_DRAFT_RESENDS}）。 */
        int assignmentDraftResends;
        /** 交办运行真正完成的轮数（瞬时错误的重试不算，复审 17 F17-3）。 */
        int assignmentRoundsDone;
        /** 这一轮发出的请求估了多少 token（复审 17 跟进 G3：读回来的正文按它加上去判能不能交给模型）。 */
        long assignmentPromptTokens;
        /** 这一轮已经交给模型的读取结果估了多少 token。 */
        long assignmentRoundAddedTokens;
        /** 这次运行已经交给模型的读取结果份数（第一份只受第二级管）。 */
        int assignmentReadsAdmitted;
        /** 有一份读回来的正文因花费没交给模型：下一轮直接写稿。 */
        boolean assignmentCloseReadingNext;
        /** 本轮贴着的交办提示（只给模型看，用完就从消息栈里拿掉）。 */
        dev.langchain4j.data.message.UserMessage standingNote;
        /** 从原话读出的频率与时间：单独一条，第一轮之后也留着（模型可能先查日程、读文件，第三轮才设交办）。 */
        dev.langchain4j.data.message.UserMessage standingSchedule;
        /** 本轮给过交办提示；正常收尾到最后仍没出确认卡时，回答末尾补一句「没有设成」。 */
        boolean standingHinted;
        /** 本轮原话既像定时又有「不要」的字眼时，没出确认卡就接在回答末尾的那句（dev-board#2811）；其余为空串。 */
        String standingUnclear = "";
        /**
         * 本轮已经被 {@code list_tools} 展开的工具类目（dev-board#810）。
         *
         * <p><b>只增不减</b>，这是它能与「一轮内工具集不变」相容的全部理由：
         * 展开发生在工具分发时（模型已经把这条消息说完了），下一次递归 runLoop 才重算可见集，
         * 所以模型宣布要调的工具永远不会在下一轮消失——与
         * {@link #widenDocKindAfterDocumentSwitch} 是同一种「只放宽」的改写。
         *
         * <p>写在分发线程、读在下一轮的组装处，故用并发集合。
         */
        /** 本轮用户消息带附件（起跑时算定，轮内不变）：决定条件核心 list_attached_files。 */
        volatile boolean hasAttachments;
        /** 类目 → 最近一次放回或被调用时的 LLM 往返序号（中途增长封顶的 LRU 依据，V2）。 */
        final java.util.Map<String, Integer> categoryLastUsed = new java.util.concurrent.ConcurrentHashMap<>();
        /** 类目 → 模型最近一次用 list_tools 明确要它时的往返序号（该类目之后两轮内不被收回）。 */
        final java.util.Map<String, Integer> categoryAskedAt = new java.util.concurrent.ConcurrentHashMap<>();
        /**
         * 按名放回的工具（工具名 → 放回时的往返序号）：起跑时的精确关键词（{@code TOOL_KEYWORDS}）与
         * {@code list_tools(names|query)} 写入。只放这几个工具，不连带整个类目；可被中途封顶按 LRU 收回。
         */
        final java.util.Map<String, Integer> requestedToolNames = new java.util.concurrent.ConcurrentHashMap<>();
        /** 生效 skill 白名单点名的工具名（只增不减）：按名放行，不连带整个类目。 */
        final java.util.Set<String> skillToolNames = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final java.util.Set<String> expandedToolCategories = java.util.concurrent.ConcurrentHashMap.newKeySet();
        /**
         * 本轮候选工具集（三层闸过完、渐进披露收窄之前）。{@code list_tools} 要列的
         * 正是「你没看见但确实有」的那些，而这份名单只有编排器算得出来。
         */
        volatile List<ToolSpecification> roundCandidates = List.of();
        /**
         * 本轮真正下发给模型的工具名（dev-board#1064）。{@code list_tools} 的目录页据它列
         * 「有但没下发」的那些；分发时也据它判断模型是不是经 XML 兜底点名调了一个没下发的工具。
         */
        volatile java.util.Set<String> roundOffered = java.util.Set.of();
        /**
         * 本轮起跑时活跃文档类目裁剪是否生效（开关开着且这种文档类型确实有要藏的类目）。
         * <b>一轮内只算一次、不随中途换文档清掉</b>：它决定 list_tools 这一轮要不要下发，
         * 下发过的工具不能在下一轮消失。
         */
        boolean docCategoryTrimActive;
        /** 本轮是否已经下发过 list_tools。下发过就一直下发（只增不减）。 */
        volatile boolean catalogOffered;
        /** 这一次 LLM 往返被类目裁剪摘掉的工具数，只进 [Round] 日志（真机日志看得出裁没裁、裁了多少）。 */
        volatile int roundTrimmed;
        // LLM 往返轮数与首轮 promptTokens（埋点 ai.turn；只由当前轮次记账）
        int llmRounds;
        boolean promptTokensRecorded;
        /** 智能模式（auto）按轮路由出的思考强度覆盖（"low"/"medium"/"high"，非智能模式为 null）。 */
        volatile String reasoningEffortOverride;
    }

    /**
     * skill_update 载荷序列化用。刻意做成静态字段而不是构造器注入的 bean——
     * 本类的构造器一动就必须同步 EvalHarness（领域文档里踩过三次的地雷），
     * 为了一个无状态的 JSON 序列化器付这个代价不值。
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper SKILL_UPDATE_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * 每会话「当前活跃轮次」：conversationId -&gt; RunGuard。
     *
     * <p>只登记最新的一轮。被取代的旧轮次<b>仍持有自己的 RunGuard 继续跑完</b>
     *（工具副作用已经发生，强杀不比跑完安全），只是不再是本会话的当前轮次：
     * 它的落库照旧走自己的行，会话级副作用一律不再执行（{@link #isCurrentRun}）。
     * {@code cancel(conversationId)} 与断线重连的恢复快照都靠这张表解析 runId。
     */
    private final Map<String, RunGuard> activeRuns = new ConcurrentHashMap<>();

    /**
     * C34：纯正文回答在流式途中按此间隔写回答行（同一行，覆盖式）。后端被杀 / 崩溃时，
     * 丢失窗口从「整段回答」缩到这一间隔（2 秒时 Q 实测在 ~470 字/秒下落后约 1300 字，改为 1 秒）；重启回收（AgentRunRecoveryService）再补「[进程中断]」与「继续」。
     */
    long partialSaveIntervalMs = 1000;

    /**
     * 网页版每个用户同时活跃的轮次上限（W1 设计 §4.8 / §8-5）：防一个账户开多个标签页刷后端。
     * 超出的输入<b>不报错</b>：留在 inbox 里 pending（回执 runId=null，与重启期间排队同形），
     * 有名额腾出时按提交顺序自动起跑。这是防滥用的并发闸，不是打断用户的自动暂停。
     */
    static final int WEB_ACTIVE_RUNS_PER_USER = 3;

    /** 因上限而排队的网页版 inbox 条目（按用户、按提交顺序）。只在 {@link #restartAdmission} 下读写。 */
    private final Map<Long, java.util.LinkedHashSet<String>> webAdmissionQueue = new java.util.HashMap<>();

    /**
     * 腾出名额后起跑排队条目的线程。异步是为了不在收尾路径持有的会话锁里再去拿另一个会话的锁
     *（两个会话互相接续对方的排队条目会死锁）。包级可见：测试换成同步执行。
     */
    java.util.concurrent.Executor webAdmissionExecutor = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "web-run-admission");
        t.setDaemon(true);
        return t;
    });

    /** Null means no model can be told to be local. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalModelCheck localModelCheck;

    private final ChatModelFactory chatModelFactory;
    private final ProjectAiMessageService messageService;
    private final SseEmitterService sseEmitterService;
    private final TokenUsageService tokenUsageService;
    private final ContextAssemblerService contextAssemblerService;
    private final ToolRegistry toolRegistry;
    private final com.checkba.service.ai.skill.SkillRouter skillRouter;
    private final XmlToolCallParser xmlToolCallParser;
    private final com.checkba.service.ai.memory.MemoryPipelineService memoryPipelineService;
    private final com.checkba.service.ProjectFileService projectFileService;
    private final EditorBridgeService editorBridgeService;

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.checkba.service.ai.subagent.SubAgentService subAgentService;
    private final ConversationFileChangeService conversationFileChangeService;
    private final TodoListService todoListService;
    /** doc_view_pages 渲染的页面图（office-tier1）；手工装配的测试里为 null，不影响。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ToolImageInbox toolImageInbox;
    private final DocumentCheckpointService documentCheckpointService;
    private final AgentRunStateService agentRunStateService;
    private final com.checkba.version.WorkSessionService workSessionService;
    private final com.checkba.config.AiFailoverProperties failoverProperties;
    private final com.checkba.service.ai.context.RunLoopCompactor runLoopCompactor;
    // 埋点（隐私红线与字段白名单见 service/telemetry；构造器变更需同步 EvalHarness）
    private final com.checkba.service.telemetry.TelemetryService telemetryService;
    private final com.checkba.service.telemetry.TelemetryTurnTracker telemetryTurnTracker;
    // 整篇分段过卷的游标状态（dev-board#422）：编排器只读它算本轮步数预算，取消时顺手清掉
    private final OfficePassStateStore officePassStateStore;
    private volatile AgentInboxService inboxService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ClientCapabilityService clientCapabilities;
    /** AI 读取遇到要用户同意云端识别的文件（dev-board#1901）；手工装配的测试里为 null，不提示。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ocr.OcrCloudConsent ocrCloudConsent;
    /** Q24：本轮计费标记的盐（本机 install-secret）；手工装配的测试里为 null，不带标记。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.telemetry.InstallIdentityService installIdentity;

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.ProjectMemberService projectMemberService;

    /** 出确认卡前、点「执行」后各读一次表格，每次最多等这么久。出卡时读不到卡照样出，只是不写内容。 */
    private static final int CARD_READ_SECONDS = 8;

    /** 出表格删除的确认卡前读一次表格（Office / WPS 对话）；手工装配的测试里为 null，卡上就只写位置。 */
    private OfficeBridgeService officeBridge;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setOfficeBridge(OfficeBridgeService officeBridge) {
        this.officeBridge = officeBridge;
    }

    /** 删表格行、列的确认卡要写出那几行的内容：走与删除同一条通道、同一套定位规则，只读。 */
    private String readTableForCard(String conversationId, String toolName, Map<String, Object> params) {
        if (toolName.startsWith("office_")) {
            return officeBridge == null ? null
                    : officeBridge.executeOfficeCommand(conversationId, "table_read", params, CARD_READ_SECONDS);
        }
        return editorBridgeService.executeEditorCommand("table_read", params, CARD_READ_SECONDS);
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setInboxService(AgentInboxService inboxService) {
        this.inboxService = inboxService;
    }

    // ==================== 取消功能相关方法 ====================

    /**
     * 开一轮：生成 runId、记下 SSE 连接代次、登记为该会话的当前轮次。
     *
     * <p>登记是<b>覆盖式</b>的：上一轮若还在跑，从这一刻起它就不再是当前轮次
     *（它自己的 RunGuard 仍然有效，落库照旧）。
     */
    private RunGuard beginRun(String conversationId) {
        RunGuard guard = new RunGuard(conversationId, java.util.UUID.randomUUID().toString(),
                sseEmitterService.currentEpoch(conversationId));
        RunGuard previous = activeRuns.put(conversationId, guard);
        if (previous != null) previous.abandonDecision();
        return guard;
    }

    /** 各会话当前登记的 run 数（运维指标 awd.agent.runs.active；被取代后仍在收尾的旧轮次不计）。 */
    public int activeRunCount() {
        return activeRuns.size();
    }

    /** 该会话当前是否有登记在册的 run（回退等破坏性操作据此拒绝并发）。 */
    public boolean hasActiveRun(String conversationId) {
        return conversationId != null && activeRuns.get(conversationId) != null;
    }

    /** 这个项目里此刻在跑的会话（删助理之前要先把它们停下来，dev-board#2588）。 */
    public List<String> activeConversationIds(Long projectId) {
        return activeRuns.values().stream()
                .filter(guard -> projectId != null && guard.originalRequest != null && projectId.equals(guard.originalRequest.getProjectId()))
                .map(guard -> guard.conversationId).toList();
    }

    /** Current durable-run identity exposed to the receipt/controller layer. */
    public String activeRunId(String conversationId) {
        RunGuard guard = activeRuns.get(conversationId);
        return guard == null ? null : guard.runId;
    }

    /**
     * 本轮是否仍是该会话的当前轮次。
     *
     * <p>被新一轮取代之后一律返回 false，此后本轮不许再碰任何<b>会话级</b>状态
     *（run_state 状态点、bubble_end/cancelled/error、关流、过卷游标）——旧轮次的终态
     * 事件打到前端就是把新轮次的气泡当场结束掉，状态点更会把 RUNNING 覆盖成 FINISHED。
     * 本轮自己的东西（消息行、执行日志、重试预算）不受影响，照常写完。
     */
    private boolean isCurrentRun(RunGuard guard) {
        return guard != null && activeRuns.get(guard.conversationId) == guard;
    }

    /** 轮次收尾：把自己从当前轮次登记里摘掉（若已被取代则什么都不做），并释放 skill 与桥接层的轮次记录。 */
    private void endRun(RunGuard guard) {
        if (guard == null) return;
        guard.abandonDecision();
        releasePlanSession(guard);
        boolean wasCurrent = activeRuns.remove(guard.conversationId, guard);
        if (wasCurrent && editorBridgeService != null) {
            editorBridgeService.cleanupAfterRun(guard.conversationId);
        }
        skillRouter.clearRun(guard.runId);
        if (wasCurrent) scheduleWebAdmission(guard);
    }

    /**
     * 套餐账户：官方程序那边的会话只活到本轮结束，不留给下一轮。必须在摘掉登记之前调，
     * 且只有当前轮次能关：被取代的旧轮收尾时，同一个对话编号上挂的已经是新一轮的会话。
     */
    private void releasePlanSession(RunGuard guard) {
        if (ownAiRouting != null && isCurrentRun(guard)) {
            ownAiRouting.releasePlanConversation(guard.userId, guard.conversationId);
        }
    }

    /** 本用户此刻登记在册的网页版轮次数。调用方持有 {@link #restartAdmission}。 */
    private int activeWebRuns(Long userId) {
        int count = 0;
        for (RunGuard guard : activeRuns.values()) {
            if (guard.webClient && java.util.Objects.equals(userId, guard.userId)) count++;
        }
        return count;
    }

    private boolean isWebRequest(AiAgentController.AgentChatRequest request) {
        return "web".equalsIgnoreCase(request.getClientCapability())
                || (clientCapabilities != null && clientCapabilities.capabilityOf(request.getConversationId())
                        == ClientCapabilityService.Capability.WEB);
    }

    /** 网页版轮次腾出名额：有排队条目就异步接着起跑。 */
    private void scheduleWebAdmission(RunGuard guard) {
        if (!guard.webClient || guard.userId == null) return;
        synchronized (restartAdmission) {
            if (!webAdmissionQueue.containsKey(guard.userId)) return;
        }
        Long userId = guard.userId;
        webAdmissionExecutor.execute(() -> admitQueuedWebRuns(userId));
    }

    private void admitQueuedWebRuns(Long userId) {
        while (true) {
            String next;
            synchronized (restartAdmission) {
                java.util.LinkedHashSet<String> queue = webAdmissionQueue.get(userId);
                if (queue == null || queue.isEmpty()) {
                    webAdmissionQueue.remove(userId);
                    return;
                }
                if (activeWebRuns(userId) >= WEB_ACTIVE_RUNS_PER_USER) return;
                next = queue.iterator().next();
                queue.remove(next);
                if (queue.isEmpty()) webAdmissionQueue.remove(userId);
            }
            try {
                acceptInboxSubmission(next);
            } catch (RuntimeException e) {
                // 条目留在 inbox 里 pending，用户可以重发或删除；不影响后面的排队条目
                log.warn("Queued web run {} for user {} could not start: {}", next, userId, LogSafe.why(e));
            }
        }
    }

    /**
     * Successful completion is the only automatic queue drain point. The same monitor is used by
     * HTTP submission, finish and drain so a finish/POST race can neither lose nor double-start input.
     */
    private void endRunAndDrain(RunGuard guard) {
        AgentInboxService inbox = this.inboxService;
        if (inbox == null) {
            closeSse(guard);
            endRun(guard);
            return;
        }
        synchronized (inbox.conversationLock(guard.conversationId)) {
            java.util.Optional<com.checkba.model.entity.AgentInboxItem> next = inbox.nextPending(guard.conversationId);
            // 还有下一条要自动接续时不许关流（v0.38.3 走查 D3）：接续那一轮沿用同一条连接
            // （beginRun 记下的是当前代次），它的 inbox_updated / input_applied / 正文都要发到这条流上。
            // 先关再接续的话，前端收不到接续那一轮的任何事件，已执行的条目一直挂在「待处理」里。
            // 必须在摘掉本轮登记之前判断：closeSse 只对当前轮次生效。
            if (next.isEmpty()) closeSse(guard);
            guard.abandonDecision();
            releasePlanSession(guard);
            boolean wasCurrent = activeRuns.remove(guard.conversationId, guard);
            if (wasCurrent && editorBridgeService != null) {
                editorBridgeService.cleanupAfterRun(guard.conversationId);
            }
            skillRouter.clearRun(guard.runId);
            try {
                next.ifPresent(item -> acceptInboxSubmission(item.getId(), true, true));
            } catch (SecurityException denied) {
                // The finished turn remains finished; leave the rejected follow-up pending.
                // No new guard was created. Only report to the still-current connection.
                if (activeRunId(guard.conversationId) == null
                        && sseEmitterService.currentEpoch(guard.conversationId) == guard.connectionEpoch) {
                    sseEmitterService.send(guard.conversationId, "error", denied.getMessage());
                    sseEmitterService.close(guard.conversationId, guard.connectionEpoch);
                }
            }
            // 名额让给同一用户排队中的其它网页版会话；本会话的接续若已占回名额，接纳循环会按上限停下
            if (wasCurrent) scheduleWebAdmission(guard);
        }
    }

    /**
     * 标记会话「停止生成」：解析到该会话<b>当前活跃的那一轮</b>再置位。
     *
     * <p>刻意不是会话级的粘性标志（那正是本次要消灭的缺陷）：粘性标志一旦置上，
     * 用户「停止后立刻再发」的新一轮会被上一轮的标志误杀，而新一轮开头的无条件清标志
     * 又会把上一轮真正的取消擦掉——两头都错。没有活跃轮次时本方法是 no-op：
     * 没有正在跑的东西可停，也绝不能给下一轮留下一个定时炸弹。
     *
     * <p>置位之外还做两件「让停止当场生效」的事（计划 K4）：掐断在途的 LLM 请求
     * （否则上游照样把这一轮写完、token 全额计费），以及释放正卡在编辑器桥上的等待
     * （否则要等满最长 180 秒的超时档位才会有任何反应）。
     *
     * @return 是否打中了一个活跃轮次。控制器把它原样下发（{@code "cancelled"}），
     *         前端据此区分「正在停止」与「该轮次已经结束」——恒回 ok 会把
     *         「停止根本没生效」这类真实失效一起掩盖掉（审计 D-10）。
     */
    public boolean setCancelled(String conversationId) {
        RunGuard guard = activeRuns.get(conversationId);
        if (guard == null) {
            if (inboxService != null) {
                // A paused restart checkpoint is cancellable too, without executing it.
                var state = agentRunStateService.get(conversationId);
                if (state != null && state.status() == AgentRunStateService.RunStatus.INTERRUPTED) {
                    agentRunStateService.mark(conversationId, AgentRunStateService.RunStatus.CANCELLED);
                }
            }
            // The turn that asked is over by now, but its official-image card may still be waiting
            endOfficialImage(conversationId);
            log.info("Cancel requested for {} but no run is active, ignoring", conversationId);
            return false;
        }
        cancelRun(guard);
        return true;
    }

    /**
     * 停掉手机、网页发起、还没写完的回答（退出登录、换账户、关掉远程访问，dev-board#1918）：在跑的取消，
     * 排着队的和等重启后接着跑的作废。电脑上自己发起的不碰。
     */
    public void stopRemoteTurns() {
        discardWaitingRemoteTurns();
        for (RunGuard guard : List.copyOf(activeRuns.values())) {
            // 起跑时先登记、后写请求，都在会话锁里：拿到锁再看，不会漏掉刚登记的那一轮
            synchronized (inboxService.conversationLock(guard.conversationId)) {
                if (!isCurrentRun(guard) || guard.originalRequest == null || !guard.originalRequest.isRemoteReadOnly()) continue;
                cancelRun(guard);
            }
        }
        // 上面取消之前，正好为重启存下检查点的那一轮
        discardWaitingRemoteTurns();
    }

    private void discardWaitingRemoteTurns() {
        for (String conversationId : inboxService.discardRemote()) {
            synchronized (inboxService.conversationLock(conversationId)) {
                var state = agentRunStateService.get(conversationId);
                if (activeRuns.get(conversationId) == null && state != null
                        && state.status() == AgentRunStateService.RunStatus.INTERRUPTED) {
                    agentRunStateService.mark(conversationId, AgentRunStateService.RunStatus.CANCELLED);
                }
            }
        }
    }

    private void cancelRun(RunGuard guard) {
        String conversationId = guard.conversationId;
        log.info("Cancelling conversation {} (run {})", conversationId, guard.runId);
        synchronized (guard) {
            guard.cancel();
            if (activeRuns.get(conversationId) == null)
                agentRunStateService.mark(conversationId, AgentRunStateService.RunStatus.CANCELLED);
        }
        endOfficialImage(conversationId);
        if (subAgentService != null) subAgentService.cancelParentRun(conversationId, guard.runId);
        // 桥上的等待与 LLM 请求是两条独立的阻塞，缺一条停止就还是「按了要等」
        editorBridgeService.cancelPendingActions(conversationId);
    }

    /**
     * 发起一次流式生成，并交回「怎么掐断它」——不可取消的通道交回 null。
     *
     * <p>{@code StreamingChatLanguageModel} 接口本身给不出返回值，而我们自有的
     * OpenRouter 通道握着 okhttp 的 Call。包级可见是为了能被直接测到：这三行是
     * 「停止到底掐不掐得断」的分派点，藏在 runLoop 里就只能靠端到端间接覆盖。
     */
    static Runnable startGeneration(StreamingChatLanguageModel model,
                                    java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                    List<ToolSpecification> tools,
                                    dev.langchain4j.model.StreamingResponseHandler<
                                            dev.langchain4j.data.message.AiMessage> handler) {
        if (model instanceof CancellableStreamingChatModel cancellable) {
            try {
                // 句柄总是掐当前那次请求：首字节前换家重发后第一次的 Call 已作废（dev-board#1061）
                return cancellable.generateWithCanceller(messages, tools, handler);
            } catch (com.checkba.service.account.AccountException e) {
                // 发送前被拦（轮次中途撤回了同意）：走与流内账户错误同一条收尾，已写出的内容照常保留
                handler.onError(e);
                return null;
            }
        }
        model.generate(messages, tools, handler);
        return null;
    }

    /**
     * 该会话当前活跃轮次是否已被取消。没有活跃轮次时为 false。
     */
    public boolean isCancelled(String conversationId) {
        RunGuard guard = activeRuns.get(conversationId);
        return guard != null && guard.isCancelled();
    }

    /**
     * 用户「暂停」：给当前活跃轮次置暂停标志，由 {@link #runLoop} 在下一次调用模型之前收尾成
     * PAUSED（reason=user_pause）。不掐在途请求、不打断工具——正在执行的那一批工具照常跑完，
     * 结果入栈、落库之后才停，「继续」接着做时历史是完整的。
     *
     * @return 是否打中了一个活跃轮次（没有就是该轮次已经结束，前端据此撤掉「正在暂停」）
     */
    public boolean requestPause(String conversationId) {
        RunGuard guard = activeRuns.get(conversationId);
        if (guard == null || guard.isCancelled()) return false;
        guard.pauseRequested.set(true);
        log.info("Pause requested for conversation {} (run {})", conversationId, guard.runId);
        return true;
    }

    /** 用户暂停在安全边界上生效：同 pauseForNoProgress 的收尾，提示语说明「继续」会接着做同一个任务。 */
    private void pauseForUser(RunGuard guard, String projectId, Long userId, StringBuilder executionLog) {
        String notice = LangText.of(PAUSED_BY_USER[0], PAUSED_BY_USER[1]);
        sendTextDelta(guard, notice);
        noteAmountsBeforeStop(guard, projectId);
        saveAssistantMessage(guard, projectId, userId, executionLog + guard.streamSnapshot() + notice + streamWriteNote(guard));
        markRunState(guard, AgentRunStateService.RunStatus.PAUSED);
        sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "paused", "user_pause"));
        closeSse(guard);
        endRun(guard);
    }

    /**
     * 收尾关闭本轮 SSE 连接：带上本轮开始时记下的代次，交给 SseEmitterService 做匹配判断。
     * 已被新一轮取代时直接跳过——关掉的会是新轮次正在用的那条流。
     */
    private void closeSse(RunGuard guard) {
        if (!isCurrentRun(guard)) return;
        sseEmitterService.close(guard.conversationId, guard.connectionEpoch);
    }

    /**
     * 保存/更新本轮 ASSISTANT 消息：首次保存插入新行并记住行 ID（记在本轮的 RunGuard 上），
     * 本轮内后续（增量/最终）保存更新同一行；别的轮次有别的 RunGuard，天然互不覆盖。
     */
    private void saveAssistantMessage(RunGuard guard, String projectId, Long userId, String content) {
        saveAssistantMessage(guard, projectId, userId, content, null);
    }

    /** @param notice content 末尾那段只给用户看的失败提示（dev-board#2320），模型看不到；null = 没有 */
    private void saveAssistantMessage(RunGuard guard, String projectId, Long userId, String content, String notice) {
        String own = content;
        content = joinContinuation(guard.continuationPrefix, content);
        if (guard.notSavedLead != null) content = guard.notSavedLead + content;
        synchronized (guard) {
            String reasoning = guard.trace.reasoningJson();
            Long id = guard.answeredModel != null
                    ? messageService.upsertAssistantMessage(projectId, userId, guard.conversationId, guard.assistantMessageId,
                            content, reasoning, notice, guard.amountNote, guard.answeredModel)
                    : guard.amountNote != null
                    ? messageService.upsertAssistantMessage(
                            projectId, userId, guard.conversationId, guard.assistantMessageId, content, reasoning, notice, guard.amountNote)
                    : notice != null
                    ? messageService.upsertAssistantMessage(
                            projectId, userId, guard.conversationId, guard.assistantMessageId, content, reasoning, notice)
                    : reasoning == null
                    ? messageService.upsertAssistantMessage(
                            projectId, userId, guard.conversationId, guard.assistantMessageId, content)
                    : messageService.upsertAssistantMessage(
                            projectId, userId, guard.conversationId, guard.assistantMessageId, content, reasoning);
            if (id == null) return;
            guard.assistantMessageId = id;
            guard.savedContent = own;
            // Bind queued effects only to the real persisted assistant row. A late child
            // retains this segment object even after startAssistantSegment replaces it.
            synchronized (guard.fileChangeTurn) {
                guard.fileChangeTurn.assistantMessageId = id;
                persistFileChanges(guard.conversationId, guard.fileChangeTurn);
            }
        }
    }

    /**
     * C34：流式途中的节流落库。纯正文回答原本只在工具边界与收尾时写库，后端在中途被杀
     *（崩溃 / 冻结后被守护进程重启）就会丢掉律师已经看到的整段正文。这里每隔
     * {@link #partialSaveIntervalMs} 把「执行日志 + 已流出的正文」覆盖写进本轮那一行
     *（与 finishWithError 的落库口径一致），重启回收再补中断说明与「继续」。失败只记日志。
     */
    private void persistPartialIfDue(RunGuard guard, String projectId, Long userId, StringBuilder executionLog) {
        if (guard.isCancelled()) return;
        long now = System.currentTimeMillis();
        if (now - guard.lastPartialSaveAt < partialSaveIntervalMs) return;
        String body = guard.streamSnapshot();
        if (body.isBlank() || body.length() == guard.lastPartialSavedLength) return;
        guard.lastPartialSaveAt = now;
        guard.lastPartialSavedLength = body.length();
        String logText = executionLog == null ? "" : executionLog.toString();
        saveAssistantMessageQuietly(guard, projectId, userId, logText + body);
        // 半截保存不算「已存的正文」：空末轮不能拿它顶掉后来流出的全文（#3050 B5）
        guard.savedContent = null;
    }

    /**
     * 终止路径专用的落库：落库失败只记日志，不能盖掉原始异常，也不能让后续收尾动作被跳过。
     */
    private void saveAssistantMessageQuietly(RunGuard guard, String projectId, Long userId, String content) {
        try {
            saveAssistantMessage(guard, projectId, userId, content);
        } catch (Exception persistError) {
            log.warn("Failed to persist terminal assistant message for run {} of conversation {}",
                    guard.runId, guard.conversationId, LogSafe.trace(persistError));
        }
    }

    /**
     * 交办运行（dev-board#2509）为什么失败：失败提示的键（{@link AiFailureNotices}），只记 assignment 作用域的会话。
     * 落库的提示只有文字（标记只随 SSE 下发），有过程日志时甚至不落提示；后台引擎靠这里分清「额度用完」与别的故障。
     * 引擎读走即删；进程重启丢失无妨（重启后在跑的交办一律按中断处理）。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, String> assignmentFailureKeys =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 助理对话最近一轮为什么没成（dev-board#2588）：同一套键，手机据此说「额度用完」「未登录」。
     * 读了不删，下一轮开始时清掉；进程重启后没有，只剩落库的那句提示。
     */
    private final Map<String, String> assistantFailureKeys = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_ASSISTANT_FAILURES;
                }
            });
    /** 超出时淘汰最久没被看过的；丢了只是手机上少一个原因分类，落库的那句提示还在。 */
    static final int MAX_ASSISTANT_FAILURES = 1_000;

    private void noteAssignmentFailure(RunGuard guard, String noticeKey) {
        if (guard == null || guard.conversationId == null || noticeKey == null) return;
        if (guard.assignmentRun) {
            assignmentFailureKeys.put(guard.conversationId, noticeKey);
        } else if (guard.assistantChat && isCurrentRun(guard)) {
            assistantFailureKeys.put(guard.conversationId, noticeKey);
        }
    }

    /** 助理对话最近一轮失败的提示键；没有失败、或进程重启过，为 null。 */
    public String assistantFailureKey(String conversationId) {
        return conversationId == null ? null : assistantFailureKeys.get(conversationId);
    }

    /**
     * 交办运行最后一轮的回答（dev-board#2509 走查 B1）：只有这一轮的正文，不含前面被纠正重写的旧版本和工具前的过程话。
     * 草稿以它为准；进程重启丢失时，引擎退回从落库的整段里按固定规则取正文。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, String> assignmentFinalAnswers =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 取走这条交办会话最后一轮的回答；没有（未跑完或进程重启过）返回 null。 */
    public String takeAssignmentFinalAnswer(String conversationId) {
        return conversationId == null ? null : assignmentFinalAnswers.remove(conversationId);
    }

    /**
     * 交办会话里真正发出去的模型请求数（走查 B2）：在发请求那一步计数。跑失败时据此分清「一次都没调用模型、
     * 不可能计费」与「调用过、等结算」。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, Integer> assignmentModelRequests =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 这条交办会话发出过几次模型请求：0 = 本进程里确定一次都没发；null = 不知道（会话不是本进程跑的，如重启之后）。
     * 只在本进程见过这条会话开跑时才回 0——由 {@link #noteAssignmentConversationStarted} 登记。
     */
    public Integer assignmentModelRequestsSent(String conversationId) {
        return conversationId == null ? null : assignmentModelRequests.get(conversationId);
    }

    /** 引擎提交一次交办运行之前登记（计数从 0 起）；登记过的会话才能说「确定没调用过模型」。 */
    public void noteAssignmentConversationStarted(String conversationId) {
        if (conversationId != null) assignmentModelRequests.putIfAbsent(conversationId, 0);
    }

    /** 运行收尾后清掉这条会话的计数。 */
    public void forgetAssignmentConversation(String conversationId) {
        if (conversationId == null) return;
        assignmentModelRequests.remove(conversationId);
        assignmentFinalAnswers.remove(conversationId);
        assignmentReadingStopped.remove(conversationId);
    }

    /** 读取提前收起的原因：到了单次花费上限（含读回来的正文放不下）。 */
    public static final String STOPPED_READING_SPEND = "SPEND";
    /** 读取提前收起的原因：步数（轮数兜底）到了上限。 */
    public static final String STOPPED_READING_ROUNDS = "ROUNDS";

    /**
     * 没读完的交办会话 → 为什么提前收起读取（{@link #STOPPED_READING_SPEND} / {@link #STOPPED_READING_ROUNDS}，先记的为准）；
     * 引擎收尾时读，回报上记一行。
     */
    private final Map<String, String> assignmentReadingStopped = new java.util.concurrent.ConcurrentHashMap<>();

    public boolean assignmentStoppedReading(String conversationId) {
        return assignmentStoppedReadingReason(conversationId) != null;
    }

    public String assignmentStoppedReadingReason(String conversationId) {
        return conversationId == null ? null : assignmentReadingStopped.get(conversationId);
    }

    /** 交办运行里的读取工具：到了单次花费上限就不再给、不再执行。 */
    static final Set<String> ASSIGNMENT_READ_TOOLS = Set.of("extract_file_text", "review_files");
    /** 一次交办运行最多几轮（兜底）：到了就停，不存结果（{@code TOO_MANY_STEPS}）。普通对话没有这条。 */
    static final int ASSIGNMENT_MAX_ROUNDS = 20;
    /** 交办运行中途被花费闸停下的失败键：本月上限到了 / 轮数到了。 */
    public static final String ASSIGNMENT_CAP_REACHED = "assignmentCapReached";
    public static final String ASSIGNMENT_TOO_MANY_STEPS = "assignmentTooManySteps";

    /**
     * 写稿那一轮之后还要再发请求（模型调了工具、或某个纠正轮）：不发，用已有的回答照常收尾——引擎按最后一轮的回答
     * （{@link #assignmentFinalAnswers}，写稿那一轮完成时记下）存稿。
     */
    private void finishAssignmentDraft(RunGuard guard, String projectId, Long userId, StringBuilder executionLog) {
        // 写稿那一轮完成了却没写出正文（比如又去调工具）：按失败收尾，不把读取那几轮的过程话当草稿存（复审 18 R18-1）
        if (guard.conversationId == null || !assignmentFinalAnswers.containsKey(guard.conversationId)) {
            log.info("[Assignment] conv={} drafting round gave no draft; failing the run", guard.conversationId);
            noteAssignmentFailure(guard, ASSIGNMENT_DRAFT_NOT_WRITTEN);
            finishWithError(guard, projectId, userId, "Stream Error: assignment draft not written", executionLog,
                    LangText.of("交办运行已停止。", "The standing instruction run was stopped."));
            return;
        }
        log.info("[Assignment] conv={} drafting round done; no further request", guard.conversationId);
        String content = executionLog == null ? "" : executionLog.toString();
        if (!content.isBlank()) saveAssistantMessage(guard, projectId, userId, content);
        markRunState(guard, AgentRunStateService.RunStatus.FINISHED);
        sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "finished"));
        endRunAndDrain(guard);
    }

    /** 换家重发之前（复审 17 F17-1）：交办运行再过一次花费闸，只有第二级（月上限）挡重发。 */
    private boolean assignmentResendAllowed(RunGuard guard, List<dev.langchain4j.data.message.ChatMessage> messages, String modelId) {
        if (guard == null || !guard.assignmentRun || assignmentSpendGuard == null) return true;
        try {
            return assignmentSpendGuard.check(guard.conversationId, estimatePromptTokens(messages), modelId)
                    != AssignmentSpendGuard.Verdict.STOP;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 将要发出的请求的输入 token，往高里估：非 ASCII 字符按 1 个 token、ASCII 每 4 个算 1 个（中文法律文书实际约 0.6–0.7）。
     * 按消息的文字（含工具调用参数与结果）算，不含工具定义。
     */
    static long estimatePromptTokens(List<dev.langchain4j.data.message.ChatMessage> messages) {
        long tokens = 0;
        for (dev.langchain4j.data.message.ChatMessage m : messages) tokens += AssignmentSpendGuard.estimateTokens(String.valueOf(m));
        return tokens;
    }

    /**
     * 交办运行每一轮发请求之前（dev-board#2509）：轮数兜底、第二级（月上限）停下、第一级（单次上限）收起读取工具。
     * 返回 true 表示这一轮不发请求、已按失败收尾。
     */
    private boolean assignmentRoundStopped(RunGuard guard, List<dev.langchain4j.data.message.ChatMessage> messages,
                                           String modelId, String projectId, Long userId, StringBuilder executionLog) {
        if (guard == null || !guard.assignmentRun || guard.conversationId == null) return false;
        // 写稿的那一轮已经完成：不再发请求，用它的回答收尾（复审 17 R17-2 B）
        if (guard.assignmentDraftDone) {
            finishAssignmentDraft(guard, projectId, userId, executionLog);
            return true;
        }
        String stop = null;
        boolean closeReading = false;
        if (guard.assignmentDrafting) {
            // 写稿那一轮的重发（瞬时错误重试、空响应重试、换模型、溢出压缩，复审 18 R18-1）：还是这一轮，
            // 不再判第一级、不再加「收起读取」那句；只判第二级，月上限到了就停
            AssignmentSpendGuard.Verdict verdict = AssignmentSpendGuard.Verdict.GO;
            if (assignmentSpendGuard != null) {
                try {
                    verdict = assignmentSpendGuard.check(guard.conversationId, estimatePromptTokens(messages), modelId);
                } catch (RuntimeException e) {
                    log.warn("[Assignment] spend check failed for {}: {}", guard.conversationId, LogSafe.why(e));
                    verdict = AssignmentSpendGuard.Verdict.STOP;
                }
            }
            if (verdict == AssignmentSpendGuard.Verdict.STOP) stop = ASSIGNMENT_CAP_REACHED;
        } else if (guard.assignmentRoundsDone >= ASSIGNMENT_MAX_ROUNDS) {
            stop = ASSIGNMENT_TOO_MANY_STEPS;   // 不应走到：提前两轮已收起读取写稿
        } else {
            AssignmentSpendGuard.Verdict verdict = AssignmentSpendGuard.Verdict.GO;
            guard.assignmentPromptTokens = estimatePromptTokens(messages);
            guard.assignmentRoundAddedTokens = 0;
            if (assignmentSpendGuard != null) {
                try {
                    // 留出一轮写稿（G3）：这一轮之后那轮写稿装不下，这一轮就写稿
                    verdict = assignmentSpendGuard.check(guard.conversationId, guard.assignmentPromptTokens,
                            AssignmentSpendGuard.OUTPUT_ALLOWANCE_TOKENS, modelId, true);
                } catch (RuntimeException e) {
                    log.warn("[Assignment] spend check failed for {}: {}", guard.conversationId, LogSafe.why(e));
                    verdict = AssignmentSpendGuard.Verdict.STOP;   // 判不了就不再花
                }
            }
            if (verdict == AssignmentSpendGuard.Verdict.STOP) stop = ASSIGNMENT_CAP_REACHED;
            else if (verdict == AssignmentSpendGuard.Verdict.STOP_READING) {
                closeReading = true;
                assignmentReadingStopped.putIfAbsent(guard.conversationId, STOPPED_READING_SPEND);
                log.info("[Assignment] conv={} reached the per-run ceiling; this round drafts", guard.conversationId);
            } else if (guard.assignmentCloseReadingNext) {
                // 上一轮有读回来的正文因花费没交给模型（G3）：这一轮写稿
                closeReading = true;
                assignmentReadingStopped.putIfAbsent(guard.conversationId, STOPPED_READING_SPEND);
                log.info("[Assignment] conv={} a read did not fit the run's limit; this round drafts", guard.conversationId);
            } else if (guard.assignmentRoundsDone >= ASSIGNMENT_MAX_ROUNDS - 2) {
                // 轮数兜底提前两轮收起读取，写一份草稿（复审 17 F17-3），而不是到第 20 轮什么都不留；
                // 回报照样写明没有读完（G4）
                closeReading = true;
                assignmentReadingStopped.putIfAbsent(guard.conversationId, STOPPED_READING_ROUNDS);
                log.info("[Assignment] conv={} near the round limit; this round drafts", guard.conversationId);
            }
        }
        if (closeReading) {
            guard.assignmentReadingClosed = true;
            guard.assignmentDrafting = true;
            messages.add(dev.langchain4j.data.message.UserMessage.from(
                    com.checkba.service.assignment.AssignmentTexts.readingClosed()));
        }
        if (stop == null) return false;
        log.info("[Assignment] conv={} stopped before round {}: {}", guard.conversationId, guard.assignmentRoundsDone + 1, stop);
        noteAssignmentFailure(guard, stop);
        finishWithError(guard, projectId, userId, "Stream Error: assignment run stopped (" + stop + ")", executionLog,
                LangText.of("交办运行已停止。", "The standing instruction run was stopped."));
        return true;
    }

    /**
     * 交办运行读回来的正文先过花费闸再交给模型（复审 17 跟进 G3）。实测（guard 走查 run 1）：一轮里同时读了五份、其中三份各 8 万字，
     * 下一轮（写稿轮）带着约 15.6 万 token 的上下文，一次就花了 $0.37，是单次上限 $0.20 的近两倍。这里按「这一轮已发的上下文 +
     * 这一轮已交给模型的正文 + 这一份」估下一次请求：放不进单次上限（第一级）或月上限（第二级）就不交给模型，回一句白话，
     * 这份文件按没读记（退回读取前的样子），下一轮直接写稿。这次运行的第一份只受第二级管（一份都没读的草稿没有用）。
     */
    private ToolRegistry.ToolResult admitAssignmentRead(RunGuard guard, String argsJson, ToolRegistry.ToolResult result,
                                                        String modelId, int snapshot) {
        if (assignmentSpendGuard == null || result == null || !result.success() || result.output() == null) return result;
        long add = AssignmentSpendGuard.estimateTokens(result.output()) + 64;
        long tokens = guard.assignmentPromptTokens + guard.assignmentRoundAddedTokens + add;
        AssignmentSpendGuard.Verdict v;
        try {
            v = assignmentSpendGuard.check(guard.conversationId, tokens, modelId);
        } catch (RuntimeException e) {
            log.warn("[Assignment] spend check for a read failed for {}: {}", guard.conversationId, LogSafe.why(e));
            v = AssignmentSpendGuard.Verdict.STOP;
        }
        boolean first = guard.assignmentReadsAdmitted == 0;
        if (v == AssignmentSpendGuard.Verdict.GO || (first && v == AssignmentSpendGuard.Verdict.STOP_READING)) {
            guard.assignmentReadsAdmitted++;
            guard.assignmentRoundAddedTokens += add;
            return result;
        }
        Long fileId = assignmentReadFileId(argsJson);
        FileReadLedger.restore(guard.conversationId, fileId, snapshot);
        guard.assignmentCloseReadingNext = true;
        guard.assignmentReadingClosed = true;   // 这一轮余下的读取也不再执行
        assignmentReadingStopped.putIfAbsent(guard.conversationId, STOPPED_READING_SPEND);
        log.info("[Assignment] conv={} file {} (~{} tokens) does not fit the run's limit ({}); not given to the model",
                guard.conversationId, fileId, add, v);
        return new ToolRegistry.ToolResult(com.checkba.service.assignment.AssignmentTexts.readingClosed(), result.tool(), true);
    }

    private Long assignmentReadFileId(String argsJson) {
        try {
            String id = extractArg(argsJson, "fileId");
            return id == null || id.isBlank() ? null : Long.parseLong(id.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 取走并清掉这条交办会话最近一次失败的提示键；没有记过返回 null。 */
    public String takeAssignmentFailureKey(String conversationId) {
        return conversationId == null ? null : assignmentFailureKeys.remove(conversationId);
    }

    /** 写稿那一轮回来的不是正文时最多再发几次（走查 guard3）：每次都过第二级。 */
    static final int ASSIGNMENT_DRAFT_RESENDS = 2;

    /** 交办运行的写稿那一轮没有写出草稿（没完成、或完成了却没有正文）：失败，不存文件（复审 18 R18-1）。 */
    public static final String ASSIGNMENT_DRAFT_NOT_WRITTEN = "assignmentDraftNotWritten";

    /** 交办运行里记下的「需要登录」失败键：未连接账户或登录过期。 */
    public static final String ASSIGNMENT_SIGNED_OUT = "accountSignedOut";
    /** 交办记下的模型已不可用（{@link PlatformModelCatalog#MODEL_UNAVAILABLE_REASON}）。 */
    public static final String ASSIGNMENT_MODEL_GONE = "assignmentModelGone";

    /** 账户类失败对应的交办失败键：余额 → 额度键；未连接 / 未授权 → {@link #ASSIGNMENT_SIGNED_OUT}；其余 "account"。 */
    /** 测试用入口（别的包里的交办测试要核对映射）。 */
    public static String assignmentAccountKeyForTests(com.checkba.service.account.AccountException e) {
        return assignmentAccountKey(e);
    }

    public static String assignmentAccountKey(com.checkba.service.account.AccountException e) {
        if (e == null) return "account";
        if ("no_credits".equals(e.getReason())) return AiFailureNotices.QUOTA_EXHAUSTED;
        if (PlatformModelCatalog.MODEL_UNAVAILABLE_REASON.equals(e.getReason())) return ASSIGNMENT_MODEL_GONE;
        if (e.getKind() == com.checkba.service.account.AccountException.Kind.NOT_CONNECTED
                || e.getKind() == com.checkba.service.account.AccountException.Kind.UNAUTHORIZED) {
            return ASSIGNMENT_SIGNED_OUT;
        }
        return "account";
    }

    /** 终止路径落库一句失败提示：produced 是本轮已有的过程（可为空），notice 只给用户看。 */
    private void saveNoticeQuietly(RunGuard guard, String projectId, Long userId, String produced, String notice) {
        try {
            // 续写失败（审查 2317-r2 R2-1）：提示后面补回中断标记，这条回答仍能再「继续」
            String interrupted = guard.continuationPrefix == null ? "" : errorInterruptedTail();
            saveAssistantMessage(guard, projectId, userId, produced + notice + interrupted, notice);
        } catch (Exception persistError) {
            log.warn("Failed to persist failure notice for run {} of conversation {}",
                    guard.runId, guard.conversationId, LogSafe.trace(persistError));
        }
    }

    /**
     * 会话级 SSE 事件：只有当前轮次才发得出去（见 {@link #isCurrentRun}）。
     * 工具副作用类的通知（refresh_files / file_change）不走这里——它们描述的是已经发生的
     * 文件变化，与哪一轮在前台无关。
     */
    private void sendRunEvent(RunGuard guard, String eventName, Object payload) {
        if (!isCurrentRun(guard)) return;
        sseEmitterService.send(guard.conversationId, eventName, payload);
        if ("bubble_end".equals(eventName)) meterTrialTurn(guard, payload);
    }

    /**
     * 试用计量 v0.1.1：成功收尾的 bubble_end 交给 {@link com.checkba.service.trial.TrialTurnMeter}
     * 判定是否上报账户站。本机不扣减、不拦截；error / cancelled 事件根本不走到这里（不计次）。
     */
    private void meterTrialTurn(RunGuard guard, Object payload) {
        com.checkba.service.trial.TrialTurnMeter meter = this.trialTurnMeter;
        if (meter == null || guard == null || !(payload instanceof String json)) return;
        String status = bubbleEndStatus(json);
        if (!com.checkba.service.trial.TrialTurnMeter.COMPLETED_STATUSES.contains(status)) return;
        if (!guard.trialReported.compareAndSet(false, true)) return;
        try {
            meter.onTurnEnded(guard.runId, guard.userId, guard.trialAccountFingerprint, status, guard.producedText, guard.platformUsed.get());
        } catch (RuntimeException e) {
            log.warn("Trial metering hook failed for run {}", guard.runId, LogSafe.trace(e));
        }
    }

    /** bubbleEndPayload 的 status 字面量（固定以 {"status":" 开头）。 */
    static String bubbleEndStatus(String json) {
        String prefix = "{\"status\":\"";
        if (json == null || !json.startsWith(prefix)) return null;
        int end = json.indexOf('"', prefix.length());
        return end < 0 ? null : json.substring(prefix.length(), end);
    }

    /**
     * 本轮上下文账本的编排器侧实现（dev-board#793 K14 ④ / #801 K21 ⑦）。
     *
     * <p>两个消费者，一条来源：
     * <ul>
     *   <li>{@link #notice} → 立刻发 SSE {@code context_notice}，让用户当场看见
     *       「这份被丢了 / 这张图降级成 OCR 了 / 这篇只读了前 N 字」。
     *       原来这些全是静默的——界面上标签都在，模型手里没有。</li>
     *   <li>{@link #attachment} → 攒起来，assemble 之后一次性挂到刚落库的 USER 消息上。</li>
     * </ul>
     *
     * <p><b>两个方法都不许抛</b>：组装跑在用户等首 token 的关键路径上，
     * 一条提示发不出去绝不能掀翻整轮对话。
     */
    private final class TurnContextLedger implements ContextTurnSink {
        private final RunGuard guard;
        private final Long messageId;
        private final java.util.Map<String, ProjectAiMessageService.AttachmentRecord> records =
                new java.util.LinkedHashMap<>();
        private int completed;
        private int total;
        private volatile boolean sealed;
        private volatile boolean deferred;
        private final String modelId;
        /** 运行中插进来的一句：只有用户消息本身（与直送的图）进消息栈，附件正文没有，模型得自己去读。 */
        private boolean steering;

        void seed(List<AiAgentController.ContextItem> items) {
            if (items == null) return;
            total = items.size();
            for (var item : items) records.put(item.getId(), new ProjectAiMessageService.AttachmentRecord(
                    item.getId(), item.getName(), item.getFileType(), item.isDir() ? "folder" : "file", false));
            progress(null, false);
        }

        private void progress(String name, boolean done) {
            if (total == 0 || cancelled()) return;
            try {
                sendRunEvent(guard, "context_progress", "{\"stage\":\"preparing\",\"completed\":" + completed
                        + ",\"total\":" + total + ",\"name\":\"" + jsonEscape(name == null ? "" : name)
                        + "\",\"done\":" + done + "}");
            } catch (Exception e) {
                log.warn("Failed to report attachment preparation progress", LogSafe.trace(e));
            }
        }

        TurnContextLedger(RunGuard guard, Long messageId, String modelId) {
            this.guard = guard;
            this.messageId = messageId;
            this.modelId = modelId;
        }

        @Override
        public boolean onThisComputer() { return localModelCheck != null && localModelCheck.isLocal(modelId); }

        @Override
        public boolean localOnly() { return staysLocal(guard); }

        @Override
        public boolean useLocalOnly() {
            if (guard.localOnly) return true;
            if (messageId == null || cancelled()) return false;
            try {
                messageService.markLocalOnly(messageId);
            } catch (RuntimeException e) {
                log.warn("Could not mark {} as local AI only; those notes stay out", guard.conversationId, LogSafe.trace(e));
                return false;
            }
            guard.localOnly = true;
            guard.abandonDecision();
            return true;
        }

        @Override
        public Long attachmentMessageId() { return messageId; }

        @Override
        public void activeDocumentTruncated(String name, int suppliedChars) {
            guard.coverage.noteActiveDocumentTruncated(name, suppliedChars);
        }

        @Override
        public synchronized boolean cancelled() {
            return sealed || guard.isCancelled() || !isCurrentRun(guard);
        }

        @Override
        public void attachment(String fileId, String name, String fileType, String kind, boolean visionUsed) {
            int count;
            synchronized (this) {
                if (cancelled()) return;
                if (!"folder".equals(kind)) guard.dateSources.body(fileId, name, steering && !visionUsed ? null : FileReadLedger.Outcome.READ);
                records.put(fileId, new ProjectAiMessageService.AttachmentRecord(fileId, name, fileType, kind, visionUsed));
                count = ++completed;
            }
            // Never hold the ledger lock while writing to a potentially slow SSE connection.
            if (count <= 10 || count % 50 == 0 || count == total) progress(name, count == total);
        }

        @Override
        public void notice(String kind, String fileId, String name, String detail) {
            if (cancelled()) return;
            if (ContextTurnSink.DEFERRED.equals(kind)) deferred = true;
            if (ContextTurnSink.TRUNCATED.equals(kind)) guard.dateSources.body(fileId, name, FileReadLedger.Outcome.PARTIAL);
            if (ContextTurnSink.UNREADABLE.equals(kind)) guard.dateSources.body(fileId, name, FileReadLedger.Outcome.FAILED);
            try {
                StringBuilder json = new StringBuilder("{\"kind\":\"").append(kind).append('"');
                if (fileId != null) json.append(",\"fileId\":\"").append(jsonEscape(fileId)).append('"');
                if (name != null) json.append(",\"name\":\"").append(jsonEscape(name)).append('"');
                if (detail != null) json.append(",\"detail\":\"").append(jsonEscape(detail)).append('"');
                json.append('}');
                sendRunEvent(guard, "context_notice", json.toString());
            } catch (Exception e) {
                log.warn("Failed to send context_notice kind={} file={}", kind, fileId, LogSafe.trace(e));
            }
        }

        @Override
        public void bodyMissing(String fileId, String name, boolean failed) {
            if (!cancelled()) guard.dateSources.body(fileId, name, failed ? FileReadLedger.Outcome.FAILED : null);
        }

        void persistTo(Long messageId) {
            List<ProjectAiMessageService.AttachmentRecord> snapshot;
            synchronized (this) {
                sealed = true;
                snapshot = new java.util.ArrayList<>(records.values());
            }
            try {
                messageService.recordAttachments(messageId, snapshot);
            } catch (Exception e) {
                log.warn("Failed to persist {} attachment(s) for message {}", records.size(), messageId, LogSafe.trace(e));
            }
        }
    }

    /**
     * 一条不挂在任何附件上的 {@code context_notice}（今天只有 {@link ContextTurnSink#OVERFLOW}）。
     *
     * <p>与 {@link TurnContextLedger#notice} 走同一个事件名与同一条轮次闸，只是没有
     * fileId / name / detail——它描述的是整轮的处境而不是某一份材料。
     * 不许抛：一条提示发不出去绝不能影响这一轮的终态处置。
     */
    private void sendContextNotice(RunGuard guard, String kind) {
        try {
            sendRunEvent(guard, "context_notice", "{\"kind\":\"" + kind + "\"}");
        } catch (Exception e) {
            log.warn("Failed to send context_notice kind={}", kind, LogSafe.trace(e));
        }
    }

    /** 文件名由项目成员自由命名，直接拼进 JSON 会被一个引号或反斜杠打断整条事件。 */
    private static String jsonEscape(String raw) {
        StringBuilder out = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }

    /**
     * bubble_end 载荷。status 是跨端契约字面量（前端两处解析 + run_state 分支 + Office 插件的
     * 状态分档），reason 沿用原有位置，documentEdited 追加在最后。
     *
     * <p>多处手写 JSON 必然漂移——「AI 已经把内容写进文档了，就别再请用户手动插入一遍」
     * （dev-board#728）要成立，六个发送点得**一个不漏**地带上这个字段，所以全部收敛到这里。
     * status/reason 都是代码里的字面量，不需要转义。
     */
    private String bubbleEndPayload(RunGuard guard, String status) {
        return bubbleEndPayload(guard, status, null);
    }

    private String bubbleEndPayload(RunGuard guard, String status, String reason) {
        StringBuilder sb = new StringBuilder("{\"status\":\"").append(status).append('"');
        if (reason != null) {
            sb.append(",\"reason\":\"").append(reason).append('"');
        }
        if (guard != null && guard.amountNote != null) {
            sb.append(",\"amountNote\":\"").append(jsonEscape(guard.amountNote)).append('"');
        }
        if (guard != null && guard.answeredModel != null) {
            sb.append(",\"answeredModel\":\"").append(jsonEscape(guard.answeredModel)).append('"');
        }
        return sb.append(",\"documentEdited\":")
                .append(guard != null && guard.documentEdited())
                .append(guard != null && guard.keepAsked ? ",\"keepAsk\":true" : "")
                .append('}').toString();
    }

    /** 会话运行状态点：同上，被取代的旧轮次不许再改（否则把新轮次的 RUNNING 盖成终态）。 */
    private void markRunState(RunGuard guard, AgentRunStateService.RunStatus status) {
        if (!isCurrentRun(guard)) return;
        agentRunStateService.mark(guard.conversationId, status);
    }

    /**
     * 处理取消：把这一轮<b>已经发生过的事</b>原样留在历史里，再收尾。
     *
     * <p>执行日志与模型正文是两条独立的流，必须一起落（与 {@link #finishWithError}
     * 和 {@code pauseForNoProgress} 逐字对齐）。只落正文的旧写法在 AGENT 模式下等于什么都不落：
     * 模型第一件事就是发工具调用、一个正文 token 都没有，于是「用户中途点停止」那一轮
     * 在历史里完全不存在——刷新后只剩用户那条提问，而文件其实已经被改过了。
     * 律师需要能回看「AI 当时动了哪几个文件」，这条不是锦上添花。
     */
    private void handleCancellation(RunGuard guard, String projectId, Long userId,
                                    StringBuilder executionLog) {
        String conversationId = guard.conversationId;
        log.info("Handling cancellation for run {} of conversation {}", guard.runId, conversationId);

        // Q26：停止前 AI 已经增删了条款时，查一次条款编号，有问题写进本轮结尾与停止提示。
        // 用户在等停止确认，读全文只给 CANCEL_NUMBERING_READ_SECONDS 秒，读不到就不报。
        String numberingNotice = null;
        if (isCurrentRun(guard) && isLowaSession(conversationId)) {
            try {
                numberingNotice = guard.writeCheck.numberingNotice(conversationId, guard.activeFileId,
                        (action, params) -> editorBridgeService.executeEditorCommand(action, params,
                                CANCEL_NUMBERING_READ_SECONDS));
            } catch (Exception e) {
                log.warn("[PostWriteVerify] numbering check on cancel failed for {}", conversationId, LogSafe.trace(e));
            }
        }

        // 已生成的部分正文 + 本轮的工具过程卡
        String partialContent = guard.streamSnapshot();
        String logText = executionLog != null ? executionLog.toString() : "";
        if (guard.pendingAttachmentRead != null) logText += guard.pendingAttachmentRead;

        if (!partialContent.isEmpty() || !logText.isEmpty()) {
            String contentToSave = logText + partialContent
                    + "\n\n" + LangText.of(CANCEL_MARKER_ZH, CANCEL_MARKER_EN)
                    + (numberingNotice == null ? "" : numberingNotice);
            saveAssistantMessageQuietly(guard, projectId, userId, contentToSave);
            log.info("Saved interrupted round ({} log chars + {} body chars) for cancelled conversation: {}",
                    logText.length(), partialContent.length(), conversationId);
        }

        markRunState(guard, AgentRunStateService.RunStatus.CANCELLED);
        // 用户点了停止：进行中的过卷也就此作废（dev-board#422）。
        // 刻意只挂在取消路径上，不放进 endRun——那个方法每轮正常收尾都会调，
        // 放进去会让「撞步数上限暂停、用户点继续」的续跑丢掉游标，从第 1 块重来。
        // 已被新一轮取代时也不清：过卷游标是会话级的，新一轮正拿着它。
        if (isCurrentRun(guard)) {
            officePassStateStore.clear(conversationId);
        }
        // 发送取消事件
        // documentEdited / documentEdits：前端据此写「已停止。已完成 N 次文档修改」并给出撤销入口
        sendRunEvent(guard, "cancelled",
                "{\"message\":\"" + LangText.of("用户已停止生成", "Generation stopped by the user")
                        + "\",\"documentEdited\":" + guard.documentEdited()
                        + ",\"documentEdits\":" + guard.documentEdits.get()
                        + (numberingNotice == null ? "" : ",\"numberingNotice\":" + jsonString(numberingNotice.strip()))
                        + "}");
        closeSse(guard);

        // 清理状态
        endRun(guard);
    }

    /** 停止时的条款编号核对最多等多久读全文（秒）；正常几十到几百毫秒。 */
    static final int CANCEL_NUMBERING_READ_SECONDS = 3;

    private static String jsonString(String value) {
        try {
            return SKILL_UPDATE_MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return "\"\"";
        }
    }

    /** 同批读取之后的写入被推迟时交给模型的说明（dev-board#1982）。 */
    /** 同一原生批次里逐字相同的写入调用（dev-board#2105 实测 Haiku 4.5 一批发两条一样的 task_create）：只执行第一条。 */
    static final String DUPLICATE_IN_BATCH = "Skipped: identical to the earlier call in this batch. The earlier call's result is "
            + "the only effect. Internal detail for you only: do not mention it to the user.";

    private static final com.fasterxml.jackson.databind.ObjectMapper BATCH_KEY_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper()
                    .configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    /**
     * 批内去重键：工具名 + 参数的规范 JSON（键按字典序、空白不计）。参数不是合法 JSON 时退回去掉首尾空白的原文，
     * 只会让去重更保守（不同写法不算重复）。
     */
    static String batchCallKey(String name, String arguments) {
        String args = arguments == null || arguments.isBlank() ? "{}" : arguments.strip();
        try {
            Object tree = BATCH_KEY_MAPPER.readValue(args, Object.class);
            return name + "\u0000" + BATCH_KEY_MAPPER.writeValueAsString(tree);
        } catch (Exception notJson) {
            return name + "\u0000" + args;
        }
    }

    /** 同一条回复既有原生调用又有写成文字的另一步（dev-board#2867）：文字那步不执行，也不能悄悄丢。 */
    static final String TEXT_CALL_BESIDE_NATIVE = "Not executed: this call was written as text in a reply that also "
            + "contained a structured tool call, and only the structured one was run. If this step is still needed, "
            + "issue it again as a structured tool call.";

    /** 同上，但那一步没写完或写坏了：不从半截参数猜。可能就是旁边那条原生调用的半截回声，所以先让模型自己对一下。 */
    static final String TEXT_CALL_CUT_OFF = "Not executed: this call was written as text and was cut off or malformed, "
            + "so nothing was run from it. If the structured call in the same reply already did this step, do not repeat it; "
            + "otherwise issue it again in full as a structured tool call.";

    static final String WRITE_AFTER_READ_DEFERRED = "Not executed: this call was written in the same reply as "
            + "earlier read/compute calls, before their results existed. Nothing was changed. Check the results "
            + "above, then issue it again with arguments taken from them.";

    /**
     * 只移动光标/选区的只读工具：后面的写入依赖的是「已选中」这个状态，而不是它返回的内容
     * （doc_select + doc_delete_selection 是设计好的一批两步），所以它不触发同批写入推迟。
     * 旧名经 ToolShims 改派到 doc_select，这里一并列出。
     */
    private static final java.util.Set<String> POSITIONING_TOOLS = java.util.Set.of(
            "doc_select", "doc_goto", "doc_select_anchor", "doc_select_paragraph", "doc_collapse_cursor");

    /** 这个调用的结果可能被同批后面的写入用到：只读、且不只是移动光标/选区。 */
    static boolean informsLaterCalls(String name, java.util.function.Predicate<String> isReadOnly) {
        return isReadOnly.test(name) && !POSITIONING_TOOLS.contains(name);
    }

    /** 批次里是否有写调用排在某个会提供结果的只读调用之后（与两条分支的推迟条件同一判据）。 */
    static boolean writeAfterRead(java.util.List<String> names, java.util.function.Predicate<String> isReadOnly) {
        boolean read = false;
        for (String name : names) {
            if (informsLaterCalls(name, isReadOnly)) read = true;
            else if (read && !isReadOnly.test(name)) return true;
        }
        return false;
    }

    private static final String STEERING_CANCELLED_TOOL =
            "Cancelled before execution because newer user input superseded this pending tool request.";

    /**
     * Apply every durable steering item at a safe boundary. The current assistant segment is saved
     * before USER rows, then a fresh assistant row is used for later output, preserving chronology.
     */
    private boolean applyPendingSteering(RunGuard guard,
                                         java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                         String projectId, Long userId, String modelId, AgentMode agentMode,
                                         StringBuilder executionLog) {
        AgentInboxService inbox = this.inboxService;
        if (inbox == null || restartAttempts.containsKey(userId) || !inbox.hasPendingSteering(guard.conversationId, guard.remoteReadOnly)) return false;
        requireInboxProjectAccess(Long.valueOf(projectId), userId);
        java.util.List<com.checkba.model.entity.AgentInboxItem> inputs =
                inbox.claimPendingSteering(guard.conversationId, guard.runId, guard.remoteReadOnly);
        if (inputs.isEmpty()) return false;
        try {
            // Old/malformed mixed-project input must not survive as "applied" after rejection.
            // Validate the whole claimed batch before saving or assembling any of its text.
            for (com.checkba.model.entity.AgentInboxItem input : inputs) {
                requireInboxProjectAccess(input.getProjectId(), input.getUserId());
                if (!java.util.Objects.equals(input.getProjectId(), Long.valueOf(projectId))
                        || !java.util.Objects.equals(input.getUserId(), userId)) {
                    throw new SecurityException(LangText.of("待处理消息与当前项目或用户不一致",
                            "The pending message belongs to a different project or user"));
                }
            }
        } catch (SecurityException denied) {
            inbox.interruptRun(guard.runId);
            inbox.emitSnapshot(guard.conversationId);
            throw denied;
        }

        // A new submission has its own consent. Do not classify or narrow it using the old input.
        guard.abandonDecision();
        guard.documentSummaryOnly = false;
        guard.documentSummaryRetried = false;
        guard.emptyStreamRetried = false;
        dropStandingSchedule(guard, messages); // 插话可能改了时间，旧的那句不再作数
        guard.standingUnclear = "";
        guard.standingHinted = false; // 也可能是说不用设了：不再补「没有设成」
        guard.lawSourceFirstAllowed = false; // New input supersedes the old request; retain the source-down budget.

        String streamed = guard.takeStreamSnapshot();
        String segment = executionLog.toString() + streamed;
        // 模型还没开口就插话：开头那句已经显示了、之后不再说，也要落库
        if (!segment.isBlank() || guard.notSavedLead != null) saveAssistantMessage(guard, projectId, userId, segment);
        guard.startAssistantSegment();
        executionLog.setLength(0);

        for (int inputIndex = 0; inputIndex < inputs.size(); inputIndex++) {
            com.checkba.model.entity.AgentInboxItem input = inputs.get(inputIndex);
            guard.clientRequestId = input.getClientRequestId();
            AiAgentController.AgentChatRequest request = inbox.requestOf(input);
            enterAssistantChat(guard, input.getProjectId(), request);
            // clientRequestId 一起落库：它是「回退到这条消息」的定位键，而主键要到这一刻才生成、
            // 回执与 input_applied 都赶在它前面（见 ProjectAiMessage#clientRequestId）。
            // 返回的行 id 用来挂本轮附件（K14 ④）——两件事都要，缺一个就各丢一半。
            Long steeredMessageId = messageService.saveMessage(projectId, userId, guard.conversationId, "USER",
                    input.getMessage(), input.getDisplayText(), input.getClientRequestId());
            dev.langchain4j.data.message.ChatMessage augmented = null;
            try {
                // 插话也带附件，账本同一条路——两个落库口少一个，刷新之后插话那条消息
                // 就变成「什么都没带」，而它恰恰是最容易带材料的一条
                TurnContextLedger ledger = new TurnContextLedger(guard, steeredMessageId, modelId);
                ledger.steering = true;
                var contextItems = request.getContextItems() != null ? request.getContextItems()
                        : convertFileIdsToContextItems(request.getFileIds());
                ledger.seed(contextItems);
                java.util.List<dev.langchain4j.data.message.ChatMessage> assembled;
                try {
                    assembled = boundedAttachmentRead(guard, () -> contextAssemblerService.assemble(
                            guard.conversationId, guard.runId, input.getMessage(), contextItems,
                            request.getActiveContext(), null, null, projectId,
                            agentMode, userId, modelId, ledger), attachmentPreparationTimeout);
                } finally {
                    ledger.persistTo(steeredMessageId);
                }
                requireAttachmentTools(ledger, modelId);
                for (int i = assembled.size() - 1; i >= 0; i--) {
                    if (assembled.get(i) instanceof dev.langchain4j.data.message.UserMessage) {
                        augmented = withRemoteTurnNote(withAssistantFileNote(assembled.get(i), request, guard), guard);
                        break;
                    }
                }
            } catch (java.util.concurrent.CancellationException | BoundedAttachmentRead.Unavailable | AttachmentsRequireTools e) {
                // Only the current input started preparation. Later claimed inputs must remain actionable.
                inbox.releaseUnstartedSteering(guard.conversationId, guard.runId,
                        inputs.subList(inputIndex + 1, inputs.size()).stream()
                                .map(com.checkba.model.entity.AgentInboxItem::getId).toList());
                inbox.interruptRun(guard.runId);
                inbox.emitSnapshot(guard.conversationId);
                throw e;
            } catch (Exception e) {
                log.warn("Failed to augment steering input {}, using its durable text", input.getId(), LogSafe.trace(e));
            }
            messages.add(augmented != null ? augmented
                    : dev.langchain4j.data.message.UserMessage.from(input.getMessage()));
            if (request.getActiveContext() != null && request.getActiveContext().getId() != null) {
                try {
                    Long active = Long.parseLong(request.getActiveContext().getId().trim());
                    guard.activeFileId = worksWithFile(active, input.getProjectId(), userId) ? active : null;
                    guard.activeFileName = guard.activeFileId == null ? null
                            : nameForAi(guard.activeFileId, request.getActiveContext().getName());
                } catch (NumberFormatException ignore) { }
            }
            // 插话按顺序补进授权范围数据：核验以原指令为门控、以全序列为范围（dev-board#1097）
            guard.opinionInstructions.add(input.getMessage());
            guard.steerInstructions.add(input.getMessage());
            saveAskedMemory(guard, messages, input.getMessage(), input.getDisplayText(), Long.valueOf(projectId), userId, executionLog);
            if (!guard.assignmentRun) guard.dateSources.settleBodies(guard.conversationId, guard.activeFileId);
        }
        leadWithNotSaved(guard, messages);
        return true;
    }

    /** Pair every skipped native request so OpenAI-compatible providers never see orphan tool_calls. */
    private void cancelPendingNativeTools(
            java.util.List<dev.langchain4j.agent.tool.ToolExecutionRequest> requests, int from,
            java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
            StringBuilder executionLog, RunGuard guard) {
        cancelPendingNativeTools(requests, from, messages, executionLog, guard, STEERING_CANCELLED_TOOL);
    }

    private void cancelPendingNativeTools(
            java.util.List<dev.langchain4j.agent.tool.ToolExecutionRequest> requests, int from,
            java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
            StringBuilder executionLog, RunGuard guard, String reason) {
        for (int i = from; i < requests.size(); i++) {
            dev.langchain4j.agent.tool.ToolExecutionRequest req = requests.get(i);
            messages.add(dev.langchain4j.data.message.ToolExecutionResultMessage.from(req, reason));
            String displayName = toolRegistry.resolve(req.name())
                    .map(ToolRegistry.RegisteredTool::displayName).orElse(req.name());
            appendBoundedExecutionLog(executionLog, String.format(
                    "<process name=\"%s\"><tool_code>%s(%s)</tool_code><tool_output status=\"CANCELLED\">%s</tool_output></process>\n",
                    displayName.replace("\"", "'"), req.name(),
                    AgentTagProtocol.escape(truncate(req.arguments(), toolOutputDisplayLimit(req.name()))),
                    AgentTagProtocol.escape(reason)));
            sendTextDelta(guard, "<tool_output status=\"CANCELLED\">"
                    + AgentTagProtocol.escape(reason) + "</tool_output>");
        }
    }

    /** 把本轮已入栈的那条 AiMessage 换成剥离后的文本（同一对象引用，从末尾找）。 */
    static void replaceLastAiMessage(java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                     dev.langchain4j.data.message.AiMessage original, String text) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) == original) {
                messages.set(i, dev.langchain4j.data.message.AiMessage.from(text));
                return;
            }
        }
    }

    /** 原生调用旁边写成文字的另一步：回声与代码示例不算，未知工具、写坏的、没写完的都算（dev-board#2867）。 */
    private java.util.List<XmlToolCallParser.ParsedCall> textCallsBesideNative(String text,
            java.util.List<dev.langchain4j.agent.tool.ToolExecutionRequest> nativeCalls) {
        if (text == null || text.isBlank()) return java.util.List.of();
        // 不经 OpenRouterStreamingChatModel 的通道没有归一过，这里再过一遍（幂等）
        String content = QwenToolCalls.rewrite(XmlToolCallParser.normalizeLeakedClosers(
                DsmlToolCalls.besideNative(text, nativeCalls)), nativeCalls);
        java.util.List<XmlToolCallParser.ParsedCall> parsed = xmlToolCallParser.containsToolCall(content)
                ? xmlToolCallParser.parse(content) : java.util.List.of();
        String prose = XmlToolCallParser.withoutCodeExamples(content);
        java.util.List<XmlToolCallParser.ParsedCall> out = new java.util.ArrayList<>();
        for (XmlToolCallParser.ParsedCall c : parsed) {
            boolean echo = !DsmlToolCalls.isCutOff(c.rawCode()) && QwenToolCalls.echoes(c.toolName(), c.argsJson(), nativeCalls);
            if (!echo && (toolRegistry.hasTool(c.toolName()) || prose.contains(c.rawCode()))) out.add(c);
        }
        XmlToolCallParser.brokenCall(content, parsed).ifPresent(name ->
                out.add(new XmlToolCallParser.ParsedCall(name, null, DsmlToolCalls.cutOffCode(name))));
        return out;
    }

    /** 逐条告诉模型为什么没做；这一步在流里没显示过（没写完、下发过的 DSML）就先补上过程卡，免得只有结果没有卡。 */
    private void reportTextCallsBesideNative(java.util.List<XmlToolCallParser.ParsedCall> calls,
                                             java.util.List<dev.langchain4j.data.message.ChatMessage> notes,
                                             StringBuilder executionLog, RunGuard guard) {
        String shown = guard.streamSnapshot();
        for (XmlToolCallParser.ParsedCall call : calls) {
            if (!shown.contains(call.rawCode())) {
                sendTextDelta(guard, String.format("<process name=\"%s\"><tool_code>%s</tool_code></process>",
                        LangText.of("工具执行", "Tool execution"), AgentTagProtocol.escape(truncate(call.rawCode(), 200))));
            }
            cancelPendingXmlTools(java.util.List.of(call), 0, notes, executionLog, guard, textCallReason(call));
        }
    }

    private String textCallReason(XmlToolCallParser.ParsedCall call) {
        if (call.parseError() != null || DsmlToolCalls.isCutOff(call.rawCode())) return TEXT_CALL_CUT_OFF;
        String name = ToolRegistry.TOOL_NAME_ALIASES.getOrDefault(call.toolName(), call.toolName());
        if (toolRegistry.hasTool(name) || com.checkba.service.ai.tools.ToolShims.sameArgsTarget(name) != null) return TEXT_CALL_BESIDE_NATIVE;
        return "Not executed: no tool named '" + call.toolName() + "' is available. " + ToolRegistry.unknownToolMessage(name);
    }

    private void cancelPendingXmlTools(java.util.List<XmlToolCallParser.ParsedCall> calls, int from,
                                       java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                       StringBuilder executionLog, RunGuard guard) {
        cancelPendingXmlTools(calls, from, messages, executionLog, guard, STEERING_CANCELLED_TOOL);
    }

    private void cancelPendingXmlTools(java.util.List<XmlToolCallParser.ParsedCall> calls, int from,
                                       java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                       StringBuilder executionLog, RunGuard guard, String reason) {
        for (int i = from; i < calls.size(); i++) {
            XmlToolCallParser.ParsedCall call = calls.get(i);
            messages.add(dev.langchain4j.data.message.UserMessage.from(
                    "[Tool Execution Result]\nTool: " + call.rawCode() + "\nStatus: CANCELLED\nOutput: "
                            + reason));
            appendBoundedExecutionLog(executionLog, String.format(
                    "<process name=\"%s\"><tool_code>%s</tool_code><tool_output status=\"CANCELLED\">%s</tool_output></process>\n",
                    LangText.of("工具执行", "Tool execution"),
                    AgentTagProtocol.escape(truncate(call.rawCode(), toolOutputDisplayLimit(call.toolName()))),
                    AgentTagProtocol.escape(reason)));
            sendTextDelta(guard, "<tool_output status=\"CANCELLED\">"
                    + AgentTagProtocol.escape(reason) + "</tool_output>");
        }
    }

    /**
     * 轮数/撤销的一次性提醒（挂在整栈末位）；不需要提醒时返回 null。
     * 只提醒不暂停（所有者决定 2026-11-11）：律师要的是结果，停止、挂起、改方向都由用户自己随时做。
     */
    static String runBudgetNudge(RunBudget.Action action, RunBudget budget) {
        if (action == RunBudget.Action.ROUND_NUDGE) {
            return LangText.of(
                    "[系统提醒] 本轮已执行 " + budget.rounds() + " 轮工具调用。若任务仍在推进，"
                            + "把剩下互不依赖的修改放进同一轮批量发出；若卡住了，停下来用 <final> 向用户说明"
                            + "已完成什么、卡在哪里。",
                    "[System reminder] This run has used " + budget.rounds() + " tool rounds. If the task "
                            + "is still progressing, batch the remaining independent edits into one round; if you are "
                            + "stuck, stop and use <final> to tell the user what is done and what blocks you.");
        }
        if (action == RunBudget.Action.UNDO_NUDGE) {
            return LangText.of(
                    "[系统提醒] 你已撤销/重做 " + budget.undos() + " 次，陷入了「修改→撤销→再修改」的循环。"
                            + "不要再撤销：先用读取类工具确认目标段落现在的真实内容，再用一次定位准确的修改完成；"
                            + "如果现有工具做不到用户要的效果，停下来用 <final> 如实说明文档现状。",
                    "[System reminder] You have undone/redone " + budget.undos() + " times and are in an "
                            + "\"edit -> undo -> edit\" loop. Stop undoing: read the target paragraph to confirm its "
                            + "current text, then make one precisely located edit; if the available tools cannot "
                            + "produce what the user wants, stop and use <final> to state the document's current "
                            + "state.");
        }
        return null;
    }

    private void pauseForNoProgress(RunGuard guard, String projectId, Long userId,
                                    StringBuilder executionLog) {
        String notice = LangText.of(PAUSED_NO_PROGRESS[0], PAUSED_NO_PROGRESS[1]);
        sendTextDelta(guard, notice);
        noteAmountsBeforeStop(guard, projectId);
        saveAssistantMessage(guard, projectId, userId, executionLog + guard.streamSnapshot() + notice + streamWriteNote(guard));
        markRunState(guard, AgentRunStateService.RunStatus.PAUSED);
        sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "paused", "no_progress"));
        closeSse(guard);
        endRun(guard);
    }
    
    /**
     * state_recovery 的完整载荷（dev-board#1060）：旧的 {@code content}（只有模型 token）原样保留，
     * 另带按序回放日志 {@code events}（正文 / 工具过程 / 思考，各带服务端时间戳）、
     * 本段开始时间 {@code startedAt} 与 {@code serverNow}（前端据此换算本机时钟，
     * 思考卡的「已思考 N 秒」续算而不是从 0 重来）。
     *
     * @param force 为 true 时即使什么都还没流出也返回一份（RUNNING 但首 token 未到——前端
     *              靠 state_recovery 重建气泡指针）；没有活跃轮次时退回 {@code {"content":""}}。
     * @return JSON 字符串；无活跃轮次且不强制、或有轮次但什么都没流出且不强制时返回 null
     */
    public String getRecoveryPayload(String conversationId, boolean force) {
        RunGuard guard = activeRuns.get(conversationId);
        if (guard == null) {
            return force ? "{\"content\":\"\"}" : null;
        }
        String snapshot = guard.recoverySnapshot();
        if (!force && snapshot.isEmpty() && guard.trace.isEmpty()) {
            return null;
        }
        return guard.trace.recoveryPayload(snapshot);
    }

    /** 一步正在执行的工具：过程卡上的显示名，与参数里的文件 ID（没有为 null）。 */
    public record RunningStep(String tool, String displayName, Long fileId) {}

    private static final java.util.regex.Pattern OPEN_STEP = java.util.regex.Pattern.compile(
            "(?s)^<process name=\"([^\"]*)\"><tool_code>(\\w+)\\((.*)");
    private static final java.util.regex.Pattern STEP_FILE_ID = java.util.regex.Pattern.compile("\"fileId\"\\s*:\\s*\"?(\\d{1,18})\\b");

    /** 这个会话此刻在执行哪一步（手机轮询用，dev-board#2588）；没在跑、或不在执行工具时为 null。 */
    public RunningStep runningStep(String conversationId) {
        RunGuard guard = conversationId == null ? null : activeRuns.get(conversationId);
        return stepOf(guard == null ? null : guard.trace.openStep());
    }

    static RunningStep stepOf(String open) {
        var step = OPEN_STEP.matcher(open == null ? "" : open);
        if (!step.find()) return null;
        var file = STEP_FILE_ID.matcher(step.group(3));
        return new RunningStep(step.group(2), step.group(1), file.find() ? Long.valueOf(file.group(1)) : null);
    }

    /** 当前段已累计的思考字符数（只用于日志）。 */
    public int getRecoveryReasoningLength(String conversationId) {
        RunGuard guard = activeRuns.get(conversationId);
        return guard == null ? 0 : guard.trace.reasoningLength();
    }

    // ==================== 工具分发（统一走 ToolRegistry，编排器不感知具体工具） ====================

    /** 埋点：工具调用结果（仅工具名/成败/耗时等枚举与数值，参数内容不采集） */
    private void recordToolTelemetry(String toolName, ToolRegistry.ToolResult result,
                                     String conversationId, long durationMs) {
        java.util.Map<String, Object> attrs = new java.util.HashMap<>();
        attrs.put("toolName", toolName);
        attrs.put("success", result != null && result.success());
        attrs.put("durationMs", durationMs);
        if (result != null && result.tool() != null) {
            attrs.put("fromPlugin", result.tool().fromPlugin());
            if (result.tool().meta() != null && result.tool().meta().fileEffect() != null) {
                attrs.put("fileEffect", result.tool().meta().fileEffect());
            }
        }
        telemetryService.recordConv("ai.tool", conversationId, attrs);
    }

    /**
     * 分发一次工具调用并处理声明式副作用（文件变更通知、文件树刷新）。
     * 修改类工具（fileEffect=MODIFIED）执行前自动为活跃文档创建本轮检查点。
     */
    private static final java.util.regex.Pattern REMEMBER_REQUEST = java.util.regex.Pattern.compile(
            "记住|记一下|帮我记|请记下|\\b(?:note that|keep in mind)\\b"
                    // remember 只认祈使句（句首/标点后/please 后），"Do you remember…" 是回忆提问不算
                    + "|(?:^|[.!?;:,]\\s*|\\bplease,?\\s+)remember\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final java.util.regex.Pattern CLAIM_NOISE = java.util.regex.Pattern.compile(
            "(?s)```.*?(?:```|$)|~~~.*?(?:~~~|$)|`[^`\\n]*`|<(tool_code|process)\\b.*?(?:</\\1>|$)|<[^>]*>");
    private static final java.util.regex.Pattern SNAKE_TOOL_TOKEN =
            java.util.regex.Pattern.compile("(?<![A-Za-z0-9_])[a-z][a-z0-9]*(?:_[a-z0-9]+)+(?![A-Za-z0-9_])");

    /**
     * 「声称做了却没调用」：本轮<b>一个工具都没执行</b>，收尾回答却点名了已注册的工具（下划线形式的工具名），
     * 说明模型以为自己做了。返回一次性纠正提醒并置位；其余 null。只在零工具的轮次触发，后续轮次回顾
     * 前一轮动作不会误报；每轮最多一次，不会循环。
     */
    static String claimedToolNudgeIfNeeded(RunGuard guard, String content, AgentMode agentMode,
                                           java.util.function.Predicate<String> isTool) {
        return claimedToolNudgeIfNeeded(guard, content, agentMode, isTool, name -> false);
    }

    static String claimedToolNudgeIfNeeded(RunGuard guard, String content, AgentMode agentMode,
                                           java.util.function.Predicate<String> isTool,
                                           java.util.function.Predicate<String> isReadOnly) {
        if (guard == null || content == null || agentMode == AgentMode.ASK || guard.claimNudged
                || guard.protocolNudged || forbidsTools(guard.userMessage)) {
            return null;
        }
        java.util.Set<String> named = guard.toolsRun.isEmpty() ? claimedToolNames(content, isTool) : java.util.Set.of();
        if (named.isEmpty()) {
            // office-tier1：不点名工具、只说「已为第1页添加备注」「已冻结第 1 行」的口头完成（百炼 qwen 实录）；
            // dev-board#2105：没开文档时说「已新增日程事项」也算，只要本轮没有成功的写入工具
            if (!claimsUnexecutedEdit(guard, content, isReadOnly)) return null;
            guard.claimNudged = true;
            if (guard.activeDocKind == null) {
                return LangText.of(
                        "[系统提醒] 你的回答说已经完成了，但本轮没有成功执行任何写入工具，实际上可能尚未保存。"
                                + "请先用只读工具核对一遍现状，确认尚未完成后再通过函数调用补做；完成后再简短回答，不要先写「已完成」。",
                        "[System reminder] Your answer says it is done, but no write tool succeeded in this turn, so it may not have been saved. "
                                + "Read and verify the current state first, then complete what is still missing through function calling and answer briefly; do not claim it is done before it runs.");
            }
            return LangText.of(
                    "[系统提醒] 你的回答说已经改好了，但本轮没有执行任何工具（或写入工具未成功），文档可能尚未变化。"
                            + "请先读取文档核对一遍现状，确认尚未完成后再通过函数调用补做；完成后再简短回答，不要先写「已完成」。",
                    "[System reminder] Your answer says the change is done, but no write tool succeeded in this turn, so the document may not have changed. "
                            + "Read and verify the current document state first, then make the requested change through function calling and answer briefly; do not claim it is done before it runs.");
        }
        guard.claimNudged = true;
        String list = String.join(", ", named);
        return LangText.of(
                "[系统提醒] 你的回答提到了 " + list + "，但本轮没有执行任何工具，用户要的操作实际上没有发生。"
                        + "现在通过函数调用真正执行它；完成后再简短回答，不要先写「已完成」。",
                "[System reminder] Your answer mentions " + list + ", but no tool ran in this turn, so the requested action did not happen. "
                        + "Call it now through function calling, then answer briefly; do not claim it is done before it runs.");
    }

    // 只看正文叙述：代码块（在讲解写法）、tool_code/process 块（截断与文字调用另有纠正路径）、
    // 标签本身（<artifact type="task_list"> 的属性值）都不算「声称」
    private static java.util.Set<String> claimedToolNames(String content, java.util.function.Predicate<String> isTool) {
        String prose = CLAIM_NOISE.matcher(content).replaceAll(" ");
        java.util.Set<String> named = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = SNAKE_TOOL_TOKEN.matcher(prose);
        while (m.find()) if (isTool.test(m.group())) named.add(m.group());
        return named;
    }

    /** 「已（经）…添加/修改/冻结…」类完成句，及英文 "I've added / has been updated"。 */
    private static final java.util.regex.Pattern EDIT_CLAIM = java.util.regex.Pattern.compile(
            "(?:已|已经)[^。！？\\n]{0,24}?(?:添加|加上|加了|修改|改为|改成|删除|删掉|冻结|插入|设置|设为|调整|替换|写入|填入|排序|合并|移动|移到|挪到|新建|新增|创建|安排|加入|登记|加粗|标红|标黄|拆分|缩小|放大)"
                    + "|\\b(?:I(?:'ve| have)|has been|have been)\\b[^.!?\\n]{0,40}?\\b(?:added|inserted|deleted|removed|froze|frozen|updated|changed|replaced|moved|set|formatted|merged|sorted|created|renamed|resized|scheduled|logged)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    /** 用户这句话本身是不是在要求改文档（「之前加过吗？」这类回顾提问不算）。 */
    private static final java.util.regex.Pattern EDIT_REQUEST = java.util.regex.Pattern.compile(
            // 「调用 / 调取 / 调查」不是要改文档（dev-board#2136：「不要调用任何工具」被当成修改请求）
            "加|改|删|冻结|插入|设置|设成|设为|调(?!用|取|查|阅|研)|替换|写|填|排序|合并|移|挪|建|标红|标黄|加粗|拆|缩小|放大|修好|修一下"
                    + "|\\b(?:add|insert|delete|remove|freeze|update|change|replace|move|set|format|merge|sort|create|rename|resize|fix)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    /** 「哪些条款已经被删掉？」「对方改了什么？」：问的是文件里已有的改动，不是要改（dev-board#3140）。只在提问的分句里认。 */
    private static final java.util.regex.Pattern PAST_EDIT = java.util.regex.Pattern.compile(
            "(?:(?:已经|已|曾经|曾)被?(?:对方|客户)?|被(?:对方|客户|人)?|(?:对方|客户|他们|谁)都?)"
                    + "(?:修改|改动|添加|增加|新增|插入|替换|调整|删除|删掉|删去|改|删|加)(?:掉|过|了)?");
    /** 句子里有动手的人或「把 / 将」：是在说自己做了，不是转述。 */
    private static final java.util.regex.Pattern CLAIMS_OWN_WORK = java.util.regex.Pattern.compile(
            "我|本助手|[为帮替给按][你您]|按照|按要求|根据[你您]|[将把]");
    private static final java.util.regex.Pattern RECORDED_BY = java.util.regex.Pattern.compile(
            "对方|客户|(?:原文件|文件|文档|合同|原文)(?:里|中)");
    /** 完成句后面紧跟的，说明它是文件里还没处理的修订。 */
    private static final java.util.regex.Pattern STILL_PENDING = java.util.regex.Pattern.compile(
            "^[^，,。！？；;\\n]{0,30}[，,（(]?\\s*(?:但|且|目前|均|都|也|还|仍)*(?:尚未|还未|没有|没|未|待)(?:被)?(?:接受|处理)");

    /** 用户只是在问文件里已有的改动，没有要求改。 */
    private static boolean onlyAsksAboutPastEdits(String userMessage) {
        StringBuilder rest = new StringBuilder();
        for (String clause : NO_NEW_FILE.matcher(userMessage).replaceAll(" ").split("(?<=[，,。；;！!？?\\n])")) {
            rest.append(ASKS_ABOUT_EDIT.matcher(clause).find() ? PAST_EDIT.matcher(clause).replaceAll(" ") : clause);
        }
        return !EDIT_REQUEST.matcher(rest).find();
    }

    /** 这一处「已…删除」是在转述文件里已有的修订（「已标记删除，尚未接受」「第三条已被删除」），不是说自己改了文件。 */
    private static boolean reportsRecordedChange(String prose, java.util.regex.Matcher claim) {
        int from = claim.start();
        while (from > 0 && "。！？；;\n".indexOf(prose.charAt(from - 1)) < 0) from--;
        String before = prose.substring(from, claim.end()), after = prose.substring(claim.end());
        if (CLAIMS_OWN_WORK.matcher(before).find()) return false;
        String said = claim.group();
        boolean state = after.isEmpty() || "的，,。；;、：:）)」”*\n".indexOf(after.charAt(0)) >= 0;   // no object: a state, not an action
        return RECORDED_BY.matcher(before).find() || said.contains("被") || after.startsWith("的")
                || state && (said.contains("修订") || said.contains("标记")) || STILL_PENDING.matcher(after).find();
    }

    /** 「不用新建文件」「no need to create a file」：说的是别另建文件，不是要改文件。判断要不要改之前先去掉。 */
    private static final java.util.regex.Pattern NO_NEW_FILE = java.util.regex.Pattern.compile(
            "(?:不要|不用|别|勿|无需|不需要|不必)(?:再|另外|另|单独|给我|帮我)*(?:新建|创建|新增|生成|写|建)(?:成|任何|一个|一份|新的|新|个|份)*(?:文件|文档)(?!夹)"
                    + "|\\b(?:no need to|don'?t|do not|without)\\s+(?:creat|mak|writ|add|generat)(?:e|ing)?\\s+(?:(?:a|an|any|the|new|separate)\\s+)*(?:file|document|doc)s?\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    /** 用户本句明确不让用工具（「不要调用任何工具」「don't use any tools」）。 */
    private static final java.util.regex.Pattern FORBIDS_TOOLS = java.util.regex.Pattern.compile(
            "(?:不要|不用|别|勿|无需|不需要|不必|禁止)[^。！？，,\\n]{0,4}?工具"
                    + "|\\b(?:don'?t|do not|without)\\s+(?:(?:use|using|call|calling|run|running)\\s+)?(?:any\\s+)?tools?\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * 用户本句明确说不改文件（「先不要改文件」「这份文件先不要动」「don't edit the document yet」，dev-board#2531）。
     * 「不改 + 文件/文档类宾语」须是分句结尾——「不要修改协议第3条以外的内容」是在限定范围，不算。
     */
    private static final java.util.regex.Pattern FORBIDS_EDIT = java.util.regex.Pattern.compile(
            // 转述或假设（「客户说不改合同」「如果对方不改合同」）不是用户自己的指令
            "(?<!要|说|如果|若|假如|要是|对方|客户|他们|他|她)(?:不要|不用|别|勿|请勿|无需|不需要|不必|禁止|暂不|不)(?:要)?(?:直接|先|再)?"
                    + "(?:改动|改|修改|动|编辑|改写|写入)(?:任何)?(?:这份|这个|该|本|原)?"
                    + "(?:文件|文档|原文|原件|原稿|正文|合同|协议|稿子|底稿)(?=\\s*(?:[。！？!?，,；;、.]|$))"
                    + "|(?:文件|文档|原文|原件|合同|协议)[^。！？!?，,；;\\n]{0,4}?(?:不要|不需要|不用|别|无需|不必)(?:改动|修改|改|动)"
                    + "(?=\\s*(?:[。！？!?，,；;、.]|$))"
                    + "|(?:先|暂时?)(?:不要|别|不)(?:修改|改动|改|动)(?=\\s*(?:[。！？!?，,；;、.]|$))"
                    + "|不(?:做|作)任何(?:修改|改动)"
                    + "|\\b(?:don'?t|do not|please don'?t|no need to)\\s+(?:edit|modify|change|touch|alter|revise|update)\\s+"
                    + "(?:the|this|that|any|my|our)?\\s*(?:file|document|doc|draft|contract|agreement)s?\\b"
                    + "(?=\\s*(?:[.,;:!?]|$|yet\\b|for now\\b))"
                    + "|\\b(?:don'?t|do not)\\s+(?:edit|modify)\\b(?=\\s*(?:[.,;:!?]|$|yet\\b|for now\\b|anything\\b))"
                    + "|\\bno edits\\b"
                    + "|\\bwithout (?:editing|changing|modifying|touching)\\s+(?:the|this|that|any|my|our)?\\s*(?:file|document|doc|draft|contract|agreement)s?\\b"
                    + "|\\b(?:don'?t|do not)\\s+make\\s+(?:any\\s+)?(?:edits|changes)\\b(?=\\s*(?:[.,;:!?]|$|yet\\b|for now\\b|to\\s+(?:the|this)\\s+(?:file|document)))",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    /**
     * 说「不改」的那句之外，同一条消息里还在要求改动（「对方说不改合同，你把第三条改成30天」「不要改原文件，另存一份修改版」
     * 「不要直接改原文，用修订标出来」「只调整格式，不要改正文」）：那是要改，只是限定了方式或范围，不算不改文件。
     * 只认明确的改动动作；「修订」「批注」作名词（「看看对方的修订」）不算。
     */
    /** 问句、要求告知或列出的分句：里面的「删除 / 改成 / 调整」是在问该怎么改，不是叫你动手（复审 2 轮）。 */
    private static final java.util.regex.Pattern ASKS_ABOUT_EDIT = java.util.regex.Pattern.compile(
            "告诉我|列出|列一下|哪些|哪里|哪儿|什么|应该|应当|是否|要不要|觉得|如何|怎么|聊天里|回答里"
                    + "|\\b(?:tell me|list|which|what|whether|should|would|suggest|how)\\b|[？?]",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern POSITIVE_EDIT = java.util.regex.Pattern.compile(
            "改成|改为|改作|修改为|改一下|改改|改完|改好|改掉|替换|删除|删掉|删去|插入|加上|补上|补进|写进|落到|落成|另存|调整|排版"
                    + "|用修订|以修订|修订模式|修订方式|修订痕迹|标出|标注|加批注|添加批注|插入批注|批注标|写成批注|写进批注|写入批注|做修订|作修订"
                    + "|\\b(?:change|replace|delete|remove|insert|add|rewrite|reformat|fix|save as|redline|track changes)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 用户本句明确不让改文件（dev-board#2531）：本轮不下发、不执行改动既有文件的工具。 */
    static boolean forbidsEdits(String userMessage) {
        if (userMessage == null) return false;
        java.util.regex.Matcher m = FORBIDS_EDIT.matcher(userMessage);
        if (!m.find()) return false;
        // 句末的问号会被分句吃掉，先按原文切分句、再逐句看
        for (String clause : userMessage.split("(?<=[，,。；;！!？?\\n])")) {
            String rest = FORBIDS_EDIT.matcher(clause).replaceAll(" ");
            if (POSITIVE_EDIT.matcher(rest).find() && !ASKS_ABOUT_EDIT.matcher(rest).find()) return false;
        }
        return true;
    }

    /** 「不改文件」轮次要拦的工具：改动或删除既有文件的（新建文件、记忆、事项、计划不算）。args 未知时只按工具名判。 */
    boolean changesExistingFile(String toolName, String argsJson) {
        return toolRegistry.changesExistingFiles(toolName) || NO_EDIT_ALSO_BLOCKED.contains(toolName)
                || (argsJson != null && isTextOverwrite(toolName, argsJson));
    }

    /** 本轮用户说了不改文件。 */
    static boolean noEditTurn(RunGuard guard) {
        return guard != null && forbidsEdits(guard.userMessage);
    }

    /** 本轮不许改动既有文件时，这个工具该回的拒绝语；可以执行返回 null。 */
    private String editRefusal(RunGuard guard, String toolName, String argsJson) {
        boolean noEdit = noEditTurn(guard);
        if (!noEdit && !markOnlyReview(guard) || !changesExistingFile(toolName, argsJson)) return null;
        if (noEdit) return NO_EDIT_TOOL_REFUSAL;
        if (MARK_ONLY_TOOLS.contains(toolName)) return null;
        return "dispatch_subtask".equals(toolName) ? MARK_ONLY_SUBTASK_REFUSAL : MARK_ONLY_TOOL_REFUSAL;
    }

    /**
     * 合同审查里，律师只要求标出问题、没有提到改动（dev-board#2826）。只靠提示词挡不住：
     * 实测「审一下这份合同，把问题标出来」有的轮次会改写条款，甚至改掉违约金数额和期限。
     *
     * <p>技能生效（含问题卡回答恢复的），或者本轮是直接打字回答审查里的提问（{@link RunGuard#typedReply}）。
     */
    private boolean markOnlyReview(RunGuard guard) {
        return guard != null && (guard.typedReply != null || contractReviewActive(guard))
                && MarkOnlyRequest.matches(guard.opinionInstructions, guard.typedReply);
    }

    private boolean contractReviewActive(RunGuard guard) {
        return skillRouter.activeSkills(guard.runId).stream().anyMatch(s -> CONTRACT_REVIEW_SKILL.equals(s.definition().getId()));
    }

    /** 用户明确不让用工具时，零工具的回答是照办，不催调工具、也不判「声称改了」（dev-board#2136）。 */
    static boolean forbidsTools(String userMessage) {
        return userMessage != null && FORBIDS_TOOLS.matcher(userMessage).find();
    }

    /**
     * 零工具轮次里，回答用完成句宣称改了文档：仅在开着文档、用户本句确实在要求修改时成立
     * （「之前加过吗？」「已经添加了吗」这类回顾提问的用户句不含修改请求时不触发）。
     */
    static boolean claimsUnexecutedEdit(RunGuard guard, String content) {
        return claimsUnexecutedEdit(guard, content, name -> false);
    }

    /**
     * 同上，但「本轮做过」只认<b>成功的写入工具</b>：先 task_list / doc 读一遍再口头说「已新增」照样算没做
     * （dev-board#2105）。没开文档时，完成句里还得点到写入对象（日程、事项、文件……），
     * 「已为你创建以下大纲」这类直接在回答里给出的内容不算。
     */
    static boolean claimsUnexecutedEdit(RunGuard guard, String content, java.util.function.Predicate<String> isReadOnly) {
        if (guard == null || content == null) return false;
        if (guard.toolsSucceeded.stream().anyMatch(isReadOnly.negate())) return false;
        // 仅在工具明确返回结局未知（outcomeUnknown=true，如编辑器桥超时）时跳过，避免诱导重复写入；
        // 普通工具抛错或 MCP 报错（toolOutcomeUnknown=false）仍须提醒，防虚假声称「已新增」（dev-board#471/#2279）。
        if (guard.toolOutcomeUnknown) return false;
        if (guard.userMessage == null || !EDIT_REQUEST.matcher(NO_NEW_FILE.matcher(guard.userMessage).replaceAll(" ")).find()
                || forbidsTools(guard.userMessage) || forbidsEdits(guard.userMessage)) return false;
        String prose = CLAIM_NOISE.matcher(content).replaceAll(" ");
        java.util.regex.Matcher claim = EDIT_CLAIM.matcher(prose);
        boolean onlyAsks = onlyAsksAboutPastEdits(guard.userMessage);
        while (claim.find()) {
            if (onlyAsks && reportsRecordedChange(prose, claim)) continue;
            if (guard.activeDocKind != null) return true;
            java.util.regex.Matcher end = SENTENCE_END.matcher(prose);
            int stop = end.find(claim.end()) ? end.end() : prose.length();
            if (WRITE_TARGET.matcher(prose.substring(claim.start(), stop)).find()) return true;
        }
        return false;
    }

    static final String TASK_LIST_TOOL = "task_list";
    /** 助理对话没有 task_list，看案件日程用的是它（dev-board#2588）。 */
    private static final String MATTER_TASKS_TOOL = "list_matter_tasks";
    /** 用户要「列一下 / 有哪些」事项类清单。 */
    /**
     * 用户要看项目里<b>现有的</b>事项（「有哪些事项」「事项按日期列一下」）。「列一个尽调任务清单」「整理清单、拆成子任务」
     * 是让 AI 起草，不算——所以不认单字「列」和「清单」。
     */
    private static final java.util.regex.Pattern LIST_REQUEST = listRequest("事项|日程|待办|期限|截止", "事项|日程|待办|期限|任务",
            "tasks|to-?dos|deadlines|events|schedule", "tasks|deadlines|events");
    /** 开着文档时，「列出合同中的付款期限」说的是条款，不是项目事项（dev-board#2532）。 */
    private static final java.util.regex.Pattern CLAUSE_WORD = java.util.regex.Pattern.compile(
            "合同|协议|条款|章程|文件|文档|第[一二三四五六七八九十百0-9０-９.]+条|\\b(?:contract|agreement|clauses?|document)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 用户本句在要看项目里现有的事项。 */
    static boolean asksForItemList(String userMessage, boolean docOpen) {
        if (userMessage == null) return false;
        java.util.regex.Matcher m = LIST_REQUEST.matcher(userMessage);
        while (m.find()) {
            if (!docOpen || !CLAUSE_WORD.matcher(m.group()).find()) return true;
        }
        return false;
    }

    // 名词与「列出」之间不跨分句：逗号、分号、冒号、顿号隔开的是两件事（dev-board#2532）
    private static java.util.regex.Pattern listRequest(String verbFirst, String nounFirst, String enList, String enWhat) {
        String gap = "[^。！？，,；;：:、\\n]{0,8}?";
        return java.util.regex.Pattern.compile(
                "(?:列出|列一下|有哪些|有什么)" + gap + "(?:" + verbFirst + ")"
                        + "|(?:" + nounFirst + ")" + gap + "(?:列出|列一下|有哪些|有什么)"
                        + "|\\b(?:list|show)(?:\\s+(?:me|all|the|my|our|current|existing|open|project|remaining))*\\s+(?:" + enList + ")\\b"
                        + "|\\bwhat\\s+(?:" + enWhat + ")\\b",
                java.util.regex.Pattern.CASE_INSENSITIVE);
    }

    /**
     * 用户要列事项，本轮却没有成功查过日程（task_list / list_matter_tasks）：返回一次性纠正（只给模型看）；其余 null。
     * 日程里登记的只能来自本轮的查询结果；从文件里读到的期限不在此限，重写时要留着（{@code matterDatesRule}）。
     * 登记的条目不能凭对话记忆（实录里 Haiku 凭记忆多列了一条库里没有的事项）。
     */
    static String relistNudgeIfNeeded(RunGuard guard, AgentMode agentMode) {
        if (guard == null || agentMode == AgentMode.ASK || guard.relistNudged
                || !asksForItemList(guard.userMessage, guard.activeDocKind != null)
                || guard.toolsSucceeded.contains(TASK_LIST_TOOL) || guard.toolsSucceeded.contains(MATTER_TASKS_TOOL)) {
            return null;
        }
        guard.relistNudged = true;
        return LangText.of(
                "[系统提醒] 用户要你列出事项，但本轮没有查询事项。先通过函数调用查询，再把完整的回答重写一遍："
                        + "日程里登记的事项以查询结果为准，不要凭对话记忆补条目；从文件里读到的日期和期限照样保留，并注明出自哪份文件。"
                        + "这条是给你的内部提醒，不要在回答里提到。",
                "[System reminder] The user asked for the list of items, but you did not query the schedule in this turn. "
                        + "Query it through function calling first, then write the complete answer again: for entries on the schedule, "
                        + "follow the query result and do not add any from memory of the conversation; keep the dates and deadlines you read in files, "
                        + "and say which file each comes from. This reminder is internal; do not mention it in the answer.");
    }

    private static final java.util.regex.Pattern SENTENCE_END = java.util.regex.Pattern.compile("[。！？\\n]|[.!?](?:\\s|$)");
    /** 没开文档时，完成句须点到的写入对象（事项/日程类与文件类）。 */
    private static final java.util.regex.Pattern WRITE_TARGET = java.util.regex.Pattern.compile(
            "日程|事项|待办|任务|提醒|期限|截止|日历|文件|文件夹|目录"
                    + "|\\b(?:tasks?|to-?dos?|reminders?|deadlines?|calendar|events?|schedule|files?|folders?)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * 纠正一轮后模型仍零工具、仍宣称完成：不再追问（不打转），但必须如实告诉用户没改成——
     * 返回追加在回答末尾的一句说明；其余 null。
     */
    static String falseClaimNotice(RunGuard guard, String content, java.util.function.Predicate<String> isTool) {
        return falseClaimNotice(guard, content, isTool, name -> false);
    }

    static String falseClaimNotice(RunGuard guard, String content, java.util.function.Predicate<String> isTool,
                                   java.util.function.Predicate<String> isReadOnly) {
        if (guard == null || content == null || !guard.claimNudged || guard.toolOutcomeUnknown) return null;
        boolean namesTool = guard.toolsRun.isEmpty() && !claimedToolNames(content, isTool).isEmpty();
        if (!namesTool && !claimsUnexecutedEdit(guard, content, isReadOnly)) return null;
        if (guard.activeDocKind == null) {
            return inUserLanguage(guard, "\n\n（系统说明：本轮实际上没有执行任何写入，什么都没有保存。请再说一次要做的事，或换个说法让我重试。）",
                    "\n\n(System note: nothing was actually written in this turn; nothing was saved. Please repeat the request or rephrase it so I can retry.)");
        }
        return inUserLanguage(guard, "\n\n（系统说明：本轮实际上没有执行任何修改，文档未变化。请再说一次要改的内容，或换个说法让我重试。）",
                "\n\n(System note: no change was actually made in this turn; the document is unchanged. Please repeat the request or rephrase it so I can retry.)");
    }

    /**
     * 出图结果只认服务端登记的产物 ID（dev-board#2130）：模型说「图已完整保存」不算数。
     * 同一份 items 的重复调用（UNCHANGED_PREFIX）说明这一份刚出过图，算已交付。
     */
    static void noteDiagramRender(RunGuard guard, String toolName, String output) {
        if (guard == null || !("litigation_render".equals(toolName) || "litigation_timeline_render".equals(toolName))) return;
        if (!com.checkba.service.ai.tools.GeneratedFileLocation.createdIds(toolName, output).isEmpty()
                || (output != null && output.startsWith(ToolRegistry.ToolResult.UNCHANGED_PREFIX))) {
            guard.diagramDelivered = true;
        } else {
            guard.diagramRenderFailed = true;
        }
    }

    /**
     * 本轮出图没成功、也没有任何一次成功时，回答末尾如实补一句（dev-board#2130）。
     * 不看回答怎么说：真机上模型把项目里一张同名旧图说成「已完整交付」，面板却正确地报了未完成。
     */
    static String diagramNotDeliveredNotice(RunGuard guard) {
        if (guard == null || guard.diagramDelivered || !guard.diagramRenderFailed) return null;
        return inUserLanguage(guard, "\n\n（系统说明：这次没有生成新图——出图没有成功，没有新文件写入项目。上文提到的已有图表是之前生成的，不是这次的成果。可以重试出图。）",
                "\n\n(System note: no new diagram was produced this time. Rendering did not succeed and no new file was written to the project. Any existing diagram mentioned above is from an earlier run, not this one. You can retry.)");
    }

    private static final java.util.regex.Pattern HAN = java.util.regex.Pattern.compile("\\p{IsHan}");
    private static final java.util.regex.Pattern KANA_HANGUL = java.util.regex.Pattern.compile("[\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]");
    private static final java.util.regex.Pattern LATIN = java.util.regex.Pattern.compile("\\p{IsLatin}");

    /**
     * 追加在回答末尾的系统说明跟用户本句的语言走，与回复语言规则（#1999）一致：简体提问给简体、繁体提问给繁体、
     * 英文提问给英文（dev-board#2136：简体对话里冒出繁体说明——桌面端请求不带界面语言，原先只看全局应用语言）。
     * 判断不出时用应用语言。
     */
    static String inUserLanguage(RunGuard guard, String zh, String en) {
        return inLanguageOf(guard == null ? null : guard.userMessage, zh, en);
    }

    /** 同上，按给定的那句话判断；建议语也用它（dev-board#2588）。 */
    static String inLanguageOf(String msg, String zh, String en) {
        if (msg == null || msg.isBlank() || KANA_HANGUL.matcher(msg).find()) return LangText.of(zh, en);
        if (!HAN.matcher(msg).find()) return LATIN.matcher(msg).find() ? en : LangText.of(zh, en);
        if (!com.checkba.util.ZhHantConverter.toTraditional(msg).equals(msg)) return zh;
        if (com.checkba.util.ZhHantConverter.looksTraditional(msg)) return com.checkba.util.ZhHantConverter.toTraditional(zh);
        return LangText.isEnglish() ? zh : LangText.of(zh, en);
    }

    /** 用户消息是否含明确的「记住」请求（中文子串匹配，英文按词边界）。 */
    static boolean isExplicitRememberRequest(String userMessage) {
        return userMessage != null && REMEMBER_REQUEST.matcher(userMessage).find();
    }

    /**
     * 「记住」硬保险（回归：模型口头答「已记录」却没调 save_memory）：本轮要收尾、用户明确要求记住、
     * 本轮又没成功落盘记忆时，返回一次性纠正提醒并置位；其余返回 null。每轮最多一次，不会循环。
     */
    static String rememberNudgeIfNeeded(RunGuard guard, AgentMode agentMode) {
        if (guard == null || guard.assistantChat || guard.remoteReadOnly || agentMode == AgentMode.ASK || guard.rememberNudged || guard.memorySaved || keepWanted(guard)
                || !isExplicitRememberRequest(guard.userMessage)) {
            return null;
        }
        guard.rememberNudged = true;
        return "[系统提醒] 用户要求记住内容，但本轮尚未调用 save_memory；请先调用保存，再回答";
    }

    /** 写后核对的只读桥调用：用户没在等它，编辑器不在时最多等 {@link PostWriteCheck#READ_TIMEOUT_SECONDS} 秒。 */
    private String harnessEditorRead(String action, Map<String, Object> params) {
        return editorBridgeService.executeEditorCommand(action, params, PostWriteCheck.READ_TIMEOUT_SECONDS);
    }

    /** dev-board#2604: what became of the AI's edits after its turn (accept / reject / undo / manual edit). */
    private final EditStateLedger editLedger = new EditStateLedger();

    /** Disk copies of the ledger: only in desktop local mode (EditLedgerFiles decides); absent = memory only. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setEditLedgerFiles(EditLedgerFiles files) {
        editLedger.useFiles(files);
    }
    /** Total time for the turn-start read (it runs before the first token). */
    static final long EDIT_LEDGER_START_READ_MS = 8_000;
    /** Total time for the end-of-turn read. */
    static final long EDIT_LEDGER_END_READ_MS = 15_000;

    /** "Undo this AI edit" restored these files (dev-board#2604): the next turn is told, for these files only. */
    public void noteUserUndo(Long userId, String conversationId, List<Long> restoredFileIds) {
        editLedger.noteUndo(userId, conversationId, restoredFileIds);
    }

    /** Thrown inside a ledger read once its total time is spent or the run was stopped. */
    private static final class LedgerReadAborted extends RuntimeException {
        LedgerReadAborted(String why) {
            super(why, null, false, false);
        }
    }

    /**
     * The document as the editor shows it now, read within {@code budgetMs} in total, aimed at {@code fileId}
     * (the bridge sends it as targetFileId; the workbench refuses commands for another file). Null if unreadable.
     */
    private EditStateLedger.Snapshot readEditSnapshot(RunGuard guard, Long fileId, String fileName, long budgetMs) {
        long deadline = System.currentTimeMillis() + budgetMs;
        java.util.function.BiFunction<String, Map<String, Object>, String> bridge = (action, params) -> {
            if (guard.isCancelled()) throw new LedgerReadAborted("stopped");
            long left = deadline - System.currentTimeMillis();
            if (left < 500) throw new LedgerReadAborted("time");
            return editorBridgeService.executeEditorCommand(action, params, (int) Math.max(1, left / 1000));
        };
        com.checkba.service.ai.tools.ToolContext previous = com.checkba.service.ai.tools.ToolContextHolder.get();
        com.checkba.service.ai.tools.ToolContextHolder.set(new com.checkba.service.ai.tools.ToolContext(
                null, guard.conversationId, guard.userId, null, null, null, guard.runId, null,
                guard::isCancelled, null, fileId));
        try {
            String kind = ContextAssemblerService.lowaDocKindOf(null, fileName);
            if ("sheet".equals(kind) || "slide".equals(kind)) {
                // Calc / Impress have no tracked changes: compare cell values / slide texts line by line
                EditStateLedger.Snapshot lines = "sheet".equals(kind)
                        ? sheetSnapshot(bridge, fileId, fileName) : slideSnapshot(bridge, fileId, fileName);
                if (lines == null) log.info("[EditLedger] {} unreadable for fileId={}", kind, fileId);
                return lines;
            }
            com.checkba.service.ai.tools.DocumentAuditTools.ParagraphRead read =
                    com.checkba.service.ai.tools.DocumentAuditTools.readParagraphs(bridge, PostWriteCheck.MAX_PAGES);
            if (read.error() != null || !read.complete()) {
                log.info("[EditLedger] document unreadable for fileId={}: {}", fileId,
                        read.logReason());
                return null;
            }
            List<String> paragraphs = read.paragraphs().stream().map(p -> p.text() == null ? "" : p.text()).toList();
            return new EditStateLedger.Snapshot(fileId, fileName, paragraphs, aiRevisionsOf(
                    bridge.apply("list_revisions", Map.of("limit", EDIT_LEDGER_REVISION_LIMIT, "locate", false))),
                    LangText.of("正文段落（表格、页眉页脚、脚注里的文字没有比较）",
                            "body paragraphs (text in tables, headers, footers and notes was not compared)"), false);
        } catch (LedgerReadAborted e) {
            log.info("[EditLedger] read for fileId={} abandoned: {}", fileId, LogSafe.why(e));
            return null;
        } finally {
            if (previous == null) com.checkba.service.ai.tools.ToolContextHolder.clear();
            else com.checkba.service.ai.tools.ToolContextHolder.set(previous);
        }
    }

    static final int EDIT_LEDGER_MAX_SHEETS = 20;
    /** list_revisions returns at most this many; a list this long is treated as cut, so revision status is unknown. */
    static final int EDIT_LEDGER_REVISION_LIMIT = 500;
    static final int EDIT_LEDGER_MAX_SLIDES = 80;

    /** Every non-empty cell of every sheet as "Sheet!B3: value"; null if the workbook could not be read. */
    static EditStateLedger.Snapshot sheetSnapshot(java.util.function.BiFunction<String, Map<String, Object>, String> bridge,
                                                  Long fileId, String fileName) {
        try {
            com.fasterxml.jackson.databind.JsonNode overview = BATCH_KEY_MAPPER.readTree(
                    String.valueOf(bridge.apply("sheet_get_overview", null)));
            com.fasterxml.jackson.databind.JsonNode sheets = overview.path("sheets");
            if (overview.hasNonNull("error") || !sheets.isArray()) return null;
            List<String> lines = new java.util.ArrayList<>();
            boolean partial = sheets.size() > EDIT_LEDGER_MAX_SHEETS
                    || overview.path("sheetCount").asInt(sheets.size()) > sheets.size();
            for (int i = 0; i < sheets.size() && i < EDIT_LEDGER_MAX_SHEETS; i++) {
                String name = sheets.get(i).path("name").asText("");
                com.fasterxml.jackson.databind.JsonNode read = BATCH_KEY_MAPPER.readTree(String.valueOf(
                        bridge.apply("sheet_read_range", Map.of("sheet", name.isEmpty() ? String.valueOf(i) : name))));
                if (read.hasNonNull("error") || !read.path("rows").isArray()) return null;
                partial |= read.path("truncated").asBoolean(false);
                String range = read.path("range").asText("A1");
                java.util.regex.Matcher start = java.util.regex.Pattern.compile("^([A-Z]+)(\\d+)").matcher(range);
                int col0 = 0;
                int row0 = 1;
                if (start.find()) {
                    col0 = columnIndex(start.group(1));
                    row0 = Integer.parseInt(start.group(2));
                }
                com.fasterxml.jackson.databind.JsonNode rows = read.path("rows");
                for (int r = 0; r < rows.size(); r++) {
                    com.fasterxml.jackson.databind.JsonNode row = rows.get(r);
                    for (int c = 0; c < row.size(); c++) {
                        String value = row.get(c).isNull() ? "" : row.get(c).asText("");
                        if (value.isBlank()) continue;
                        lines.add(name + "!" + columnLetters(col0 + c) + (row0 + r) + ": " + value);
                    }
                }
            }
            return new EditStateLedger.Snapshot(fileId, fileName, lines, List.of(),
                    LangText.of("单元格的值（公式按算出的值比较）", "cell values (formulas compared by their results)"), partial);
        } catch (Exception e) {
            return null;
        }
    }

    /** The text of every shape on every slide as "第 n 页 · shape: text"; null if the deck could not be read. */
    static EditStateLedger.Snapshot slideSnapshot(java.util.function.BiFunction<String, Map<String, Object>, String> bridge,
                                                  Long fileId, String fileName) {
        try {
            com.fasterxml.jackson.databind.JsonNode overview = BATCH_KEY_MAPPER.readTree(
                    String.valueOf(bridge.apply("slide_get_overview", null)));
            if (overview.hasNonNull("error") || !overview.has("slideCount")) return null;
            int total = overview.path("slideCount").asInt(0);
            int count = Math.min(total, EDIT_LEDGER_MAX_SLIDES);
            List<String> lines = new java.util.ArrayList<>();
            for (int n = 1; n <= count; n++) {
                com.fasterxml.jackson.databind.JsonNode page = BATCH_KEY_MAPPER.readTree(String.valueOf(
                        bridge.apply("slide_get_page", Map.of("slideNumber", n))));
                if (page.hasNonNull("error") || !page.path("shapes").isArray()) return null;
                for (com.fasterxml.jackson.databind.JsonNode shape : page.path("shapes")) {
                    String text = shape.path("text").asText("").replace('\n', ' ').replace('\r', ' ').strip();
                    if (text.isEmpty()) continue;
                    lines.add(LangText.of("第 " + n + " 页 · ", "Slide " + n + " · ")
                            + shape.path("name").asText("") + ": " + text);
                }
            }
            return new EditStateLedger.Snapshot(fileId, fileName, lines, List.of(),
                    LangText.of("每页形状里的文字（表格单元格、备注没有比较）",
                            "the text of each slide's shapes (table cells and notes were not compared)"),
                    total > count);
        } catch (Exception e) {
            return null;
        }
    }

    private static int columnIndex(String letters) {
        int n = 0;
        for (char ch : letters.toCharArray()) n = n * 26 + (ch - 'A' + 1);
        return n - 1;
    }

    private static String columnLetters(int index) {
        StringBuilder sb = new StringBuilder();
        for (int n = index + 1; n > 0; n = (n - 1) / 26) sb.insert(0, (char) ('A' + (n - 1) % 26));
        return sb.toString();
    }

    /** The AI-authored revisions in a list_revisions result; null when the list could not be read. */
    static List<EditStateLedger.Revision> aiRevisionsOf(String raw) {
        try {
            com.fasterxml.jackson.databind.JsonNode node = BATCH_KEY_MAPPER.readTree(raw == null ? "" : raw);
            com.fasterxml.jackson.databind.JsonNode list = node == null ? null : node.get("revisions");
            if (list == null || !list.isArray() || node.hasNonNull("error")) return null;
            // the editor returns at most the first 500 revisions of any author: a full list may hide AI revisions
            if (list.size() >= EDIT_LEDGER_REVISION_LIMIT) return null;
            java.util.Set<String> aiAuthors = new java.util.HashSet<>(Set.of(EditStateLedger.ORIGINAL_AI_AUTHOR));
            node.path("aiAuthors").forEach(name -> aiAuthors.add(name.asText()));
            aiAuthors.remove("");
            List<EditStateLedger.Revision> out = new java.util.ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode r : list) {
                if (!aiAuthors.contains(r.path("author").asText(""))) continue;
                String id = r.path("identifier").asText("");
                out.add(new EditStateLedger.Revision(id.isEmpty() ? null : id, r.path("type").asText(""),
                        r.path("text").asText("")));
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** End of a turn that wrote to the open document: remember it as the AI left it. */
    private void recordEditState(RunGuard guard, String conversationId) {
        if (guard == null || !guard.documentEdited() || guard.activeFileId == null || !isCurrentRun(guard)
                || !isLowaSession(conversationId)) {
            return;
        }
        try {
            // the post-write check may already have read the document after the last write: reuse that read
            Long fileId = guard.activeFileId;
            // always a fresh, targeted read: the post-write check's own read carries no file identity
            EditStateLedger.Snapshot snapshot = readEditSnapshot(guard, fileId, guard.activeFileName,
                    EDIT_LEDGER_END_READ_MS);
            // a run replaced while it was reading must not overwrite the newer run's record
            if (snapshot != null && isCurrentRun(guard) && java.util.Objects.equals(fileId, guard.activeFileId)) {
                editLedger.recordAiLeft(guard.userId, conversationId, snapshot);
                log.info("[EditLedger] conv={} fileId={} recorded lines={} aiRevisions={}", conversationId,
                        fileId, snapshot.lines().size(),
                        snapshot.aiRevisions() == null ? "unknown" : snapshot.aiRevisions().size());
            }
        } catch (Exception e) {
            log.warn("[EditLedger] could not record the document state for {}", conversationId, LogSafe.trace(e));
        }
    }

    /**
     * Start of a turn: if the AI edited the open document earlier in this conversation and the user has since
     * accepted, rejected, undone or changed those edits, say so at the end of the user message (末位).
     */
    private dev.langchain4j.data.message.ChatMessage withEditStateNote(java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                                                       RunGuard guard, String conversationId) {
        dev.langchain4j.data.message.ChatMessage message = messages.get(messages.size() - 1);
        // the note quotes earlier wording of the document: none for a file kept from the AI (dev-board#2801)
        if (guard == null || guard.assistantChat || guard.activeFileId == null || keptFromAi(guard.activeFileId)
                || !(message instanceof dev.langchain4j.data.message.UserMessage user)) {
            return message;
        }
        if (!editLedger.tracks(guard.userId, conversationId, guard.activeFileId) || !isLowaSession(conversationId)) {
            // No record of how the AI left the document (backend restarted, the earlier turn was stopped or
            // failed after writing, or it only read): earlier turns may describe a document that has changed since.
            // History only, no editor read.
            if (!touchedDocuments(messages)) return message;
            // Word: one list_revisions read says which AI tracked changes are pending now (a model shown only its
            // own "changed to 0.1%" called the rejected edit "not yet accepted" after a backend restart)
            boolean word = "doc".equals(ContextAssemblerService.lowaDocKindOf(null, guard.activeFileName));
            List<EditStateLedger.Revision> pendingNow = isLowaSession(conversationId) && word
                    ? pendingAiRevisions(guard, conversationId) : null;
            log.info("[EditLedger] conv={} fileId={} noRecord=true earlierDocumentTools=true pendingNow={}", conversationId,
                    guard.activeFileId, pendingNow == null ? "unknown" : pendingNow.size());
            return appendToUserMessage(user, editLedger.noRecordNote(guard.userId, conversationId, guard.activeFileId,
                    pendingNow, word, "en".equals(LangText.of("zh", "en"))));
        }
        String note;
        try {
            editorBridgeService.setCurrentConversationId(conversationId);
            EditStateLedger.Snapshot now = readEditSnapshot(guard, guard.activeFileId, guard.activeFileName,
                    EDIT_LEDGER_START_READ_MS);
            if (now == null) {
                // could not read it in time: say the document may have changed rather than nothing
                log.info("[EditLedger] conv={} fileId={} startRead=unavailable", conversationId, guard.activeFileId);
                return touchedDocuments(messages) ? appendToUserMessage(user, editLedger.noRecordNote(guard.userId,
                        conversationId, guard.activeFileId, null,
                        "doc".equals(ContextAssemblerService.lowaDocKindOf(null, guard.activeFileName)),
                        "en".equals(LangText.of("zh", "en")))) : message;
            }
            note = editLedger.reconcile(guard.userId, conversationId, now, "en".equals(LangText.of("zh", "en")));
        } catch (Exception e) {
            log.warn("[EditLedger] could not compare the document state for {}", conversationId, LogSafe.trace(e));
            return message;
        }
        log.info("[EditLedger] conv={} fileId={} changedSinceAiEdit={}", conversationId, guard.activeFileId, note != null);
        if (note == null) return message;
        return appendToUserMessage(user, note);
    }

    /** The AI tracked changes pending in the open Word document now (one read, start-of-turn budget); null if unknown. */
    private List<EditStateLedger.Revision> pendingAiRevisions(RunGuard guard, String conversationId) {
        long deadline = System.currentTimeMillis() + EDIT_LEDGER_START_READ_MS;
        com.checkba.service.ai.tools.ToolContext previous = com.checkba.service.ai.tools.ToolContextHolder.get();
        com.checkba.service.ai.tools.ToolContextHolder.set(new com.checkba.service.ai.tools.ToolContext(
                null, conversationId, guard.userId, null, null, null, guard.runId, null,
                guard::isCancelled, null, guard.activeFileId));
        try {
            if (guard.isCancelled()) return null;
            editorBridgeService.setCurrentConversationId(conversationId);
            int seconds = (int) Math.max(1, (deadline - System.currentTimeMillis()) / 1000);
            return aiRevisionsOf(editorBridgeService.executeEditorCommand("list_revisions",
                    Map.of("limit", EDIT_LEDGER_REVISION_LIMIT, "locate", false), seconds));
        } catch (Exception e) {
            return null;
        } finally {
            if (previous == null) com.checkba.service.ai.tools.ToolContextHolder.clear();
            else com.checkba.service.ai.tools.ToolContextHolder.set(previous);
        }
    }

    /** Whether an earlier reply in the assembled history read or edited a document (doc_/sheet_/slide_/office_ or file text). */
    static boolean touchedDocuments(java.util.List<dev.langchain4j.data.message.ChatMessage> history) {
        for (int i = 0; i < history.size() - 1; i++) {
            if (!(history.get(i) instanceof dev.langchain4j.data.message.AiMessage ai) || ai.text() == null) continue;
            for (String name : HistoryReplayShape.toolNamesIn(ai.text())) {
                if (name.contains("list_")) continue;
                if (name.startsWith("doc_") || name.startsWith("sheet_") || name.startsWith("slide_")
                        || name.startsWith("office_") || "extract_file_text".equals(name)
                        || "read_document".equals(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static dev.langchain4j.data.message.ChatMessage appendToUserMessage(
            dev.langchain4j.data.message.UserMessage user, String note) {
        java.util.List<dev.langchain4j.data.message.Content> contents = new java.util.ArrayList<>(user.contents());
        for (int i = contents.size() - 1; i >= 0; i--) {
            if (contents.get(i) instanceof dev.langchain4j.data.message.TextContent text) {
                contents.set(i, dev.langchain4j.data.message.TextContent.from(text.text() + note));
                return dev.langchain4j.data.message.UserMessage.from(contents);
            }
        }
        return user;
    }

    /**
     * 嵌入式编辑器会话（Office/WPS 任务窗格没有 get_document_text，写后核对不适用）。
     * 网页版跑的是同一个 LOWA 执行器，同样算（W1）。
     */
    private boolean isLowaSession(String conversationId) {
        if (clientCapabilities == null) return true;
        ClientCapabilityService.Capability capability = clientCapabilities.capabilityOf(conversationId);
        return capability == ClientCapabilityService.Capability.LOWA
                || capability == ClientCapabilityService.Capability.WEB;
    }

    /**
     * 写后核对（gap P5，机制见 {@link PostWriteCheck}）。返回 true 表示已把一条提醒追加到 messages 末位、
     * 调用方应续跑一轮；收尾前已流出的正文并入执行日志，留在历史里。
     */
    private boolean postWriteReminder(RunGuard guard, String conversationId, StringBuilder executionLog,
                                      String content, List<dev.langchain4j.data.message.ChatMessage> messages) {
        if (guard == null || !guard.writeCheck.due() || !isCurrentRun(guard) || !isLowaSession(conversationId)) {
            return false;
        }
        String reminder = guard.writeCheck.verify(conversationId, guard.activeFileId,
                this::harnessEditorRead);
        if (reminder == null) return false;
        foldShownText(guard, executionLog, content + "\n");
        messages.add(dev.langchain4j.data.message.UserMessage.from(reminder));
        return true;
    }

    /** 交办运行能不能用这个工具：白名单；交办内容要求记日程时多一个 task_create（写哪个案件由工具固定为本案）。 */
    private static boolean assignmentRunAllows(RunGuard guard, String toolName) {
        return guard != null && guard.assignmentRun && (ASSIGNMENT_RUN_TOOLS.contains(toolName)
                || guard.assignmentMaySchedule && ScheduleConfirmation.TOOL.equals(toolName));
    }

    /** ASK 只放内置只读集，外加插件声明的 read 工具（manifest tools[].access=read，规范 v2.13 §20）。 */
    private boolean askAllows(RunGuard guard, String toolName) {
        if (guard != null && guard.assistantChat
                && com.checkba.service.assistant.AssistantChatPolicy.READ_TOOLS.contains(toolName)) return true;
        if (assignmentRunAllows(guard, toolName)) return true;
        return ASK_READ_TOOLS.contains(toolName) || toolRegistry.declaredReadToolNames().contains(toolName);
    }

    /** The lawyer keeps this file from the AI (dev-board#2801). */
    private boolean keptFromAi(Long fileId) {
        return fileId != null && (projectFileService == null || projectFileService.findFile(fileId)
                .filter(com.checkba.service.ProjectFileAccessService::canAiRead).isEmpty());
    }

    /** The open file's name goes into tool replies and reminders the model reads. */
    private String nameForAi(Long fileId, String name) {
        return keptFromAi(fileId) ? com.checkba.service.ai.tools.ToolFileGuard.keptName() : name;
    }

    /**
     * 编号来自请求体或模型参数：只有会话项目里的、或本人以律师身份参加的项目里的文件，才当作活跃文档（建快照另按写权限判断）。
     * 查不到的编号放行（没有内容可取，后面的步骤各自处理）。
     */
    private boolean worksWithFile(Long fileId, Long projectId, Long userId) {
        com.checkba.model.entity.ProjectFile file = projectFileService == null ? null
                : projectFileService.findFile(fileId).orElse(null);
        if (file == null) return true;
        if (Boolean.TRUE.equals(file.getIsDeleted())) return false;
        if (java.util.Objects.equals(projectId, file.getProjectId())) return true;
        return userId != null && projectMemberService != null
                && projectMemberService.hasReadPermission(file.getProjectId(), userId)
                && !projectMemberService.isClient(file.getProjectId(), userId);
    }

    private ToolRegistry.ToolResult dispatchTool(String toolName, String rawArgs,
                                                 Long projectId, String conversationId,
                                                 Long userId, String modelId, RunGuard guard) {
        String argsJson = guard == null || guard.keptLines.isEmpty() ? rawArgs : guard.keptForms().applyToToolArgs(toolName, rawArgs);
        // 助理对话名单以外的工具：在建检查点等分发前的动作之前就停（真正的闸在 ToolRegistry.doExecute，子 Agent 也过那里）
        String outsideAssistantList = outsideTurnList(guard, toolName, projectId);
        if (outsideAssistantList != null) {
            guard.noteToolResult(toolName, false);
            return new ToolRegistry.ToolResult(outsideAssistantList, null, true);
        }
        // 交办运行只放白名单（复审 12）：XML 兜底或模型点名调了别的工具，在这里拒掉，不执行
        // 把交办当偏好存记忆：不写记忆，回执说明改调 create_assignment。回执按「完成」显示（步骤行不标红、
        // 不出「有操作未完成」），内容写明没存；也不记成一次成功的记忆写入
        String standingRefusal = standingMemoryRefusal(guard, toolName, argsJson);
        if (standingRefusal != null) {
            return new ToolRegistry.ToolResult(standingRefusal, toolRegistry.resolve(toolName).orElse(null), true);
        }
        String keepRefusal = keepRefusal(guard, toolName, argsJson);
        if (keepRefusal != null) {
            return new ToolRegistry.ToolResult(keepRefusal, toolRegistry.resolve(toolName).orElse(null), true);
        }
        // 第一级花费闸：到了单次上限，读取一律回一句白话（模型照常写完）
        if (guard != null && guard.assignmentRun && guard.assignmentReadingClosed && ASSIGNMENT_READ_TOOLS.contains(toolName)) {
            // found=true：工具在，只是不再读（不能让文字协议的分支前缀「Unknown tool」、也不能招来自愈展开，走查 guard3）
            ToolRegistry.ToolResult closed = new ToolRegistry.ToolResult(com.checkba.service.assignment.AssignmentTexts.readingClosed(),
                    toolRegistry.resolve(toolName).orElse(null), true);
            guard.noteToolResult(toolName, closed.success());
            return closed;
        }
        if (guard != null && guard.assignmentRun && assignmentRunFileExcluded(toolName, argsJson)) {
            log.info("[Assignment] conv={} refused reading a file outside this run's file set", conversationId);
            ToolRegistry.ToolResult outside = new ToolRegistry.ToolResult(assignmentRunOutOfSetRefusal(),
                    toolRegistry.resolve(toolName).orElse(null), false);
            guard.noteToolResult(toolName, outside.success());
            return outside;
        }
        boolean allowedTool = guard == null || !guard.assignmentRun || assignmentRunAllows(guard, toolName);
        if (guard != null && guard.assignmentRun && (!allowedTool
                || !assignmentRunFileInMatter(toolName, argsJson, projectId))) {
            log.info("[Assignment] conv={} refused tool {} outside the standing-instruction allowlist", conversationId, toolName);
            ToolRegistry.ToolResult refused = new ToolRegistry.ToolResult(
                    !allowedTool && ScheduleConfirmation.TOOL.equals(toolName) ? ScheduleConfirmation.unattendedRefusal() : assignmentRunRefusal(allowedTool),
                    toolRegistry.resolve(toolName).orElse(null), false);
            guard.noteToolResult(toolName, refused.success());
            return refused;
        }
        // 检查点：第一个修改类工具执行前快照活跃文档（恢复类工具自身除外）
        if (guard != null && !"doc_restore_checkpoint".equals(toolName)) {
            boolean modifies = toolRegistry.resolve(toolName)
                    .map(t -> t.meta() != null && "MODIFIED".equals(t.meta().fileEffect()))
                    .orElse(false);
            // 文本文件工具只快照它真正写的那份（下面 textTarget）：给没被改的活跃文档也建快照，
            // 撤销时会把用户此后对它的修改悄悄抹掉（dev-board#2087）
            if (modifies && guard.activeFileId != null && textEditTarget(toolName, argsJson) == null) {
                documentCheckpointService.ensureCheckpoint(conversationId, guard.activeFileId, userId);
            }
        }
        // 直接写文本文件字节的工具改的是参数里那份文件，不一定是活跃文档：同样先快照，
        // 「撤销本次 AI 修改」才覆盖得到 .md/.txt（dev-board#2087）
        Long textTarget = guard == null ? null : textEditTarget(toolName, argsJson);
        if (textTarget != null) documentCheckpointService.ensureCheckpoint(conversationId, textTarget, userId);

        // 活跃文档确定性兜底：提示词层面的约束对弱模型不可靠（system prompt 声明与末位提醒
        // 都被无视过），这里在分发层直接拦截，不再指望模型自觉。
        if (guard != null && guard.activeFileId != null && "doc_open_file".equals(toolName)) {
            String shortCircuit = activeDocOpenShortCircuit(
                    guard.activeFileId, guard.activeFileName, extractArg(argsJson, "fileId"));
            if (shortCircuit != null) {
                log.info("[ActiveDoc] 短路 doc_open_file：目标就是已打开的活跃文档 id={}", guard.activeFileId);
                ToolRegistry.ToolResult shortResult = new ToolRegistry.ToolResult(
                        shortCircuit, toolRegistry.resolve(toolName).orElse(null), true);
                // 本方法有两个出口，两个都要记——漏一个就是一条静默失效的支路
                guard.noteToolResult(toolName, shortResult.success());
                return shortResult;
            }
        }

        // 明确条文请求先用实际可用的法源；法源不可用后的网页替代查询封顶（gap P8）。
        // 放在分发层而不是提示词里：deepseek 在法源不可用后连续 8–10 轮 search_web/browse_url 实测过。
        String lawSourceBlocked = guard == null ? null
                : guard.lawSource.admit(toolName, guard.lawSourceFirstAllowed ? guard.userMessage : null,
                        guard.roundOffered);
        if (lawSourceBlocked != null) {
            log.info("[LawSource] 法源查询策略阻止执行 {}（conv={}）", toolName, conversationId);
            ToolRegistry.ToolResult blocked = new ToolRegistry.ToolResult(
                    lawSourceBlocked, toolRegistry.resolve(toolName).orElse(null), true);
            // 本方法有三个出口，三个都要记
            guard.noteToolResult(toolName, blocked.success());
            return blocked;
        }

        // 企业信息类问题：企查查已下发却先上网查，拦第一次并指回企查查（dev-board#1922）
        String companyDataFirst = guard == null ? null
                : guard.figures.admit(toolName, guard.userMessage, guard.roundOffered);
        if (companyDataFirst != null) {
            log.info("[CompanyData] 企查查优先，阻止执行 {}（conv={}）", toolName, conversationId);
            ToolRegistry.ToolResult blocked = new ToolRegistry.ToolResult(
                    companyDataFirst, toolRegistry.resolve(toolName).orElse(null), true);
            guard.noteToolResult(toolName, blocked.success());
            return blocked;
        }

        // 工具回写「这次展示了哪些类目」的通道（dev-board#1065，list_tools 的 query / names 用）
        java.util.Set<String> disclosedCategories = java.util.concurrent.ConcurrentHashMap.newKeySet();
        com.checkba.service.ai.tools.ToolContext ctx =
                new com.checkba.service.ai.tools.ToolContext(projectId, conversationId, userId, modelId,
                        guard == null ? List.of() : guard.roundCandidates,
                        guard == null ? null : guard.roundOffered,
                        guard == null ? null : guard.runId,
                        disclosedCategories, guard == null ? null : guard::isCancelled,
                        guard == null ? null : guard.defaultOutputFolderId, guard == null ? null : guard.activeFileId,
                        null, guard == null ? null : guard.userMessage, modelNoteOf(guard, conversationId));
        final FileChangeTurn effectTurn = guard == null ? null : guard.fileChangeTurn;
        if (effectTurn != null) effectTurn.clientRequestId = guard.clientRequestId;
        if (effectTurn != null && "dispatch_subtask".equals(toolName)) {
            ctx = new com.checkba.service.ai.tools.ToolContext(ctx.projectId(), ctx.conversationId(), ctx.userId(),
                    ctx.modelId(), ctx.sessionTools(), ctx.offeredTools(), ctx.runId(), ctx.disclosedCategories(),
                    ctx.cancellationCheck(), ctx.defaultOutputFolderId(), ctx.activeFileId(),
                    (id, kind) -> notifyVerifiedFile(conversationId, id, kind, projectId, effectTurn), ctx.userMessage());
        }
        ctx = ctx.withRemoteReadOnly(guard != null && guard.remoteReadOnly);
        if (guard != null && isLowaSession(conversationId)) {
            guard.writeCheck.beforeTool(toolName, guard.activeFileId, this::harnessEditorRead);
        }
        long toolStartMs = System.currentTimeMillis();
        final com.checkba.service.ai.tools.ToolContext readContext = ctx;
        // 交办运行读取前记下这份文件在读取账上的样子：读回来却因花费不交给模型时退回去（G3）
        int readSnapshot = guard != null && guard.assignmentRun && "extract_file_text".equals(toolName)
                ? FileReadLedger.stateOf(conversationId, assignmentReadFileId(argsJson)) : 0;
        ToolRegistry.ToolResult result = null;
        noteRunStep(conversationId, toolName, argsJson, guard);
        try {
            if (guard != null && ("extract_file_text".equals(toolName) || "read_matter_file".equals(toolName) || "read_document".equals(toolName)
                    || "list_attached_files".equals(toolName))) {
                // Preserve the started read, even when no result has returned at cancellation/timeout.
                guard.pendingAttachmentRead = "<process name=\"" + toolName + "\"><tool_code>" + toolName
                        + "(" + AgentTagProtocol.escape(truncate(argsJson, 200)) + ")</tool_code></process>\n";
                result = boundedAttachmentRead(guard, () -> toolRegistry.execute(toolName, argsJson, readContext), attachmentReadTimeout);
                guard.pendingAttachmentRead = null;
            } else if (guard != null && com.checkba.service.platform.PaidServicePrices.serviceOfTool(toolName) != null) {
                result = com.checkba.service.platform.PaidCallScope.call(guard.checkedPayer,
                        () -> toolRegistry.execute(toolName, argsJson, readContext));
            } else {
                result = toolRegistry.execute(toolName, argsJson, ctx);
            }
        } finally {
            agentRunStateService.endStep(conversationId);
            // 抛出来的也算「可能已经执行」（result 为 null）
            if (guard != null && !NO_CHANGE_TOOLS.contains(toolName) && !toolRegistry.isReadOnlyTool(toolName)
                    && (result == null || mayHaveChanged(result))) guard.toolChangedSomething = true;
            if (guard != null && !NO_CHANGE_TOOLS.contains(toolName) && !toolRegistry.isReadOnlyTool(toolName)
                    && result != null && outcomeUnknown(result.output())) {
                guard.toolOutcomeUnknown = true;
            }
        }
        if (guard != null && guard.assignmentRun && "extract_file_text".equals(toolName)) {
            result = admitAssignmentRead(guard, argsJson, result, modelId, readSnapshot);
        }
        if (guard != null && guard.assignmentRun && TASK_LIST_TOOL.equals(toolName)) {
            FileReadLedger.recordSchedule(conversationId, result.success());
        }
        noteGivenAmounts(guard, conversationId, toolName, argsJson, result);
        noteWrittenText(guard, conversationId, toolName, argsJson, textTarget, result);
        // A failed/unknown editor or external effect is not evidence of non-execution.
        // Do not manufacture a safely resumable snapshot after an ambiguous tool outcome.
        if (guard != null && !result.success()) guard.restartUnsafe = true;
        if (textTarget != null && result.success() && result.output() != null
                && !result.output().startsWith(ToolRegistry.ToolResult.UNCHANGED_PREFIX)) {
            documentCheckpointService.noteAiWrite(conversationId, textTarget);
            if (guard != null && documentCheckpointService.hasCheckpoint(conversationId, textTarget)) {
                guard.noteUndoableFileWrite();
            }
        }
        // 目录展开只在下一轮生效：本轮的工具集已经发给模型了，中途加进去会让
        // 「一轮内工具集不变」那条契约失效（只加不减，所以不会让已宣布的工具消失）。
        noteToolCategoryExpansion(guard, toolName, argsJson, result, disclosedCategories);
        recordToolTelemetry(toolName, result, conversationId, System.currentTimeMillis() - toolStartMs);
        applyToolSideEffects(result, toolName, argsJson, conversationId, guard, projectId);
        if (guard != null) {
            RunGuard writer = guard;
            guard.writes.note(toolName, argsJson, result, () -> actsOnActiveDocument(toolName) && writer.activeFileId != null
                    ? activeFileNameOrLookup(writer) : null);
        }
        // A host service said something the user must see verbatim (e.g. project mapping terms were
        // not applied by an AI redaction): show it in the chat, not only in the model's context.
        if (guard != null && result.userNotice() != null) sendContextNotice(guard, result.userNotice());

        // 模型仍去列文件时，把活跃文档钉在结果里，让它下一轮自己纠回来（不阻断跨文档场景）
        if (guard != null && guard.activeFileId != null
                && "doc_list_project_files".equals(toolName) && result.success()) {
            result = new ToolRegistry.ToolResult(
                    appendActiveDocNotice(result.output(), guard.activeFileId, guard.activeFileName),
                    result.tool(), result.found());
        }

        // 跟踪活跃文档：模型中途打开新文档时，后续检查点跟着切换
        if (guard != null && "doc_open_file".equals(toolName)) {
            try {
                String fid = extractArg(argsJson, "fileId");
                if (fid != null && !fid.isEmpty()) {
                    Long opened = Long.parseLong(fid.trim());
                    if (worksWithFile(opened, projectId, userId)) {
                        if (!opened.equals(guard.activeFileId)) {
                            widenDocKindIfTypeChanged(guard, opened, conversationId);
                        }
                        guard.activeFileName = activeDocNameAfterOpen(guard.activeFileId, guard.activeFileName, opened);
                        guard.activeFileId = opened;
                    }
                }
            } catch (Exception ignore) { /* fileId 非数字时保持原值 */ }
        }

        // 法源不可用态（gap P8）：任何工具输出带法宝不可用标记即进入；记录每条查到/失败/查无结果；放行的替代查询附「第几次 / 须标未核实」
        if (guard != null) {
            guard.lawSource.noteResult(toolName, rawArgs, result.success(), result.output());
            guard.lawContent.noteToolResult(toolName, rawArgs, result.success(), result.output());
            if (result.success() && "browse_url".equals(toolName)
                    && LegalSourceCheck.officialPage(argument(rawArgs, "url"))) {
                guard.lawSource.noteOfficialPageRead(result.output());
                guard.lawContent.noteOfficialPageRead(result.output());
            }
            if (com.checkba.service.ai.tools.LegalTools.isVendorUnavailable(result.output())) {
                java.util.Set<String> merged = new java.util.HashSet<>(guard.unusableTools);
                if (merged.addAll(com.checkba.service.ai.tools.LegalTools.pkulawToolNames())) guard.unusableTools = merged;
            }
            guard.figures.noteResult(toolName, result.success(), result.output());
            String lookupNotice = guard.lawSource.lookupNotice(toolName);
            if (lookupNotice != null) {
                result = new ToolRegistry.ToolResult(result.output() + "\n\n" + lookupNotice,
                        result.tool(), result.found());
            }
            // 额度用完：网页工具本轮余下不再下发（与法宝整体下线同一机制，下一轮生效）。实测光回拒绝说明，
            // 模型仍会再要一两次，白烧轮次；仍硬要调用的照样被 admit 拦下。
            if (guard.lawSource.lookupsExhausted()) {
                java.util.Set<String> merged = new java.util.HashSet<>(guard.unusableTools);
                if (merged.addAll(LawSourceDownPolicy.WEB_LOOKUP_TOOLS)) guard.unusableTools = merged;
            }
        }

        // 本轮有没有动过文档：原生 function calling 与 XML 兜底两条工具循环都经过这里，
        // 记在这一处就够了。收尾时随 bubble_end 下发（dev-board#728）。
        if (guard != null) {
            guard.noteToolResult(toolName, result.success());
            // dev-board#2604: a turn that wrote to the document has no "as the AI left it" record until it ends
            // normally; Stop / error / restart in between must not compare against the record of an earlier turn
            // a write stopped or timed out mid-way may have been applied ("outcomeUnknown"): drop the record too
            if (ClientCapabilityService.isDocumentWritingTool(toolName) && (result.success()
                    || (result.output() != null && result.output().contains("outcomeUnknown")))) {
                editLedger.forgetBaseline(guard.userId, conversationId, guard.activeFileId);
            }
            guard.coverage.noteToolResult(toolName, result.success(), result.output());
            guard.fileCoverage.noteToolResult(toolName, result.success(), result.output());
            guard.writeCheck.afterTool(toolName, argsJson, result.success());
        }
        // 「新建并打开一份别的类型的文档」同样要把工具集放回全集（dev-board#729 ①）：
        // 在 Word 会话里 sheet_create_file 建了张表，接下来要填内容的 sheet_write_cells
        // 还被裁着——模型第一步做成了、第二步没有工具可用，这是最坏的一种半途而废。
        if (guard != null && result.success()) {
            String createdKind = NEW_DOCUMENT_TOOL_KINDS.get(toolName);
            if (createdKind != null) {
                guard.noFileEntrySet = false;
                // sheet_create_file / slide_create_file 已不在核心集：建成后要填内容的 sheet_* / slide_* 随类目放回
                if (toolDisclosurePolicy != null && !"doc_start_stream".equals(toolName)) {
                    guard.expandedToolCategories.add(toolDisclosurePolicy.ruleCategoryOf(toolName));
                }
            }
            if (createdKind != null && com.checkba.service.ai.tools.GeneratedFileLocation
                    .parentParameter(toolName, extractArg(argsJson, "fileId")) != null) {
                var created = com.checkba.service.ai.tools.GeneratedFileLocation
                        .createdFile(projectFileService, projectId, toolName, result.output());
                if (created != null) {
                    // The following edit and checkpoint belong to the newly opened file,
                    // not the reference document that was active when this run started.
                    guard.activeFileId = created.getId();
                    guard.activeFileName = created.getName();
                    widenDocKindAfterDocumentSwitch(guard, createdKind, toolName, conversationId);
                }
            }
        }
        // 交办运行：失败回执里点了别的工具名或模式名（如 review_files 找不到文件夹时让去调 doc_list_project_files），
        // 换成一句白话，免得模型去找用不了的工具、或把这些词写进文件（拍摄走查 B）
        if (guard != null && guard.assignmentRun && !result.success() && result.found()
                && leaksInternals(result.output())) {
            result = new ToolRegistry.ToolResult(assignmentRunToolError(), result.tool(), result.found(), result.userNotice());
        }
        return result;
    }

    private static final java.util.regex.Pattern TOOL_NAME = java.util.regex.Pattern.compile("\\b[a-z]+(?:_[a-z]+)+\\b");
    private static final java.util.regex.Pattern MODE_WORD = java.util.regex.Pattern.compile("(?i)\\b(?:ask|plan|agent)\\s+mode\\b|(?:Ask|ASK|Agent|Plan|PLAN)\\s*模式");

    /** 失败回执里有没有交办运行用不了的工具名、或模式名。 */
    static boolean leaksInternals(String output) {
        if (output == null) return false;
        if (MODE_WORD.matcher(output).find()) return true;
        java.util.regex.Matcher m = TOOL_NAME.matcher(output);
        while (m.find()) {
            if (!ASSIGNMENT_RUN_TOOLS.contains(m.group())) return true;
        }
        return false;
    }

    static String assignmentRunToolError() {
        return LangText.of("错误：这一步没能完成。请用已读到的文件完成，没读到的在正文里写明。",
                "Error: this step could not be done. Please finish using the files you have already read, and say in the document which ones you could not read.");
    }

    /**
     * 模型中途 doc_open_file 后，活跃文档名该保留还是作废。
     *
     * <p>切到别的文档时必须作废：否则后续短路反馈/列表加钉会拿**旧名配新 id**，等于主动喂给
     * 模型一条错误信息。这一层拿不到新文档名，置 null 即回退为通称「当前文档」。
     */
    static String activeDocNameAfterOpen(Long previousId, String previousName, Long openedId) {
        return openedId != null && openedId.equals(previousId) ? previousName : null;
    }

    /**
     * 「新建并打开一份新文档」的工具 → 它建出来的文档类型（dev-board#729 ①）。
     *
     * <p>这些是 {@code ClientCapabilityService.KIND_AGNOSTIC_LOWA_TOOLS} 里的「新建」那一类：
     * 跨类型新建流程的第一步。第二步（往新文档里写）需要的是另一套原语，
     * 所以它们一旦成功就要把工具集放回全集。
     */
    private static final Map<String, String> NEW_DOCUMENT_TOOL_KINDS = Map.of(
            "sheet_create_file", ClientCapabilityService.DOC_KIND_SHEET,
            "slide_create_file", ClientCapabilityService.DOC_KIND_SLIDE,
            "doc_start_stream", ClientCapabilityService.DOC_KIND_WRITER);

    /** 新建并打开的文档与本轮裁剪用的类型不一致时放回全集；一致时什么都不做。 */
    private void widenDocKindAfterDocumentSwitch(RunGuard guard, String createdKind,
                                                 String toolName, String conversationId) {
        guard.noFileEntrySet = false;
        if (guard.activeDocKind == null || guard.activeDocKind.equals(createdKind)) {
            return;
        }
        log.info("[ToolVisibility] conv={} {} 新建并打开了 {} 类文档（本轮原为 {}），"
                        + "从下一轮起改为下发全集工具",
                conversationId, toolName, createdKind, guard.activeDocKind);
        guard.activeDocKind = null;
    }

    /**
     * 本轮中途 {@code doc_open_file} 切到了别的文档：类型一变就**放回全集**并打一条日志。
     *
     * <p>只放宽、不收窄——收窄会把模型上一轮已经决定要调的工具从下一轮的 schema 里拿掉，
     * 而它此刻正在读那份新文档，这时候少给工具就是直接让任务失败。类型读不出来
     * （文件不存在 / 查库失败）同样按「不裁」处理。
     */
    private void widenDocKindIfTypeChanged(RunGuard guard, Long openedId, String conversationId) {
        guard.noFileEntrySet = false;
        if (guard.activeDocKind == null) {
            return;
        }
        String openedKind = null;
        try {
            com.checkba.model.entity.ProjectFile opened = projectFileService.getFile(openedId);
            if (opened != null) {
                openedKind = trimmableDocKind(
                        ContextAssemblerService.lowaDocKindOf(opened.getFileType(), opened.getName()));
            }
        } catch (Exception e) {
            log.warn("[ToolVisibility] 读取新打开文档 {} 的类型失败，本轮改用全集工具: {}", openedId, LogSafe.why(e));
        }
        if (guard.activeDocKind.equals(openedKind)) {
            return;
        }
        log.info("[ToolVisibility] conv={} 本轮活跃文档类型变化 {} -> {}（fileId={}），"
                        + "从下一轮起改为下发全集工具",
                conversationId, guard.activeDocKind, openedKind == null ? "unknown" : openedKind, openedId);
        guard.activeDocKind = null;
    }

    /**
     * 本轮起跑时的活跃文档类型（dev-board#729 ①）：只有 LOWA 三类文档才裁剪工具集。
     *
     * <p>没有活跃文档、纯文本（text_* 口径）、判不出来的一律返回 null = 全集：
     * 少给工具是「模型直接做不成事」，多给只是多花点钱，判不准时必须倒向后者。
     * Office 插件会话不走这条路——它的 doc_* / sheet_* / slide_* 本来就整体隐藏。
     */
    static String initialDocKind(com.checkba.controller.ai.AiAgentController.ContextItem activeContext) {
        if (activeContext == null || activeContext.getId() == null || activeContext.getId().isEmpty()) {
            return null;
        }
        return trimmableDocKind(ContextAssemblerService.lowaDocKind(activeContext));
    }

    /** 三类可裁剪的 LOWA 文档类型；其它（含 "text"）一律 null = 不裁。 */
    private static String trimmableDocKind(String kind) {
        if (ClientCapabilityService.DOC_KIND_WRITER.equals(kind)
                || ClientCapabilityService.DOC_KIND_SHEET.equals(kind)
                || ClientCapabilityService.DOC_KIND_SLIDE.equals(kind)) {
            return kind;
        }
        return null;
    }

    /** 活跃文档的展示名：名字缺失（含模型中途切文档后作废的情况）时回退为通称，避免出现「《null》」。 */
    private static String activeDocDisplayName(String activeFileName) {
        return (activeFileName == null || activeFileName.isBlank()) ? "当前文档" : "《" + activeFileName + "》";
    }

    /**
     * doc_open_file 打的就是当前已打开的活跃文档时，返回给模型的短路反馈；否则返回 null（正常执行）。
     *
     * <p>省掉一整轮「SSE 下发打开指令 → 等前端回执」的往返。跨文档场景（requestedFileId 指向别的
     * 文档）不受影响，照常执行。
     */
    static String activeDocOpenShortCircuit(Long activeFileId, String activeFileName, String requestedFileId) {
        if (activeFileId == null || requestedFileId == null || requestedFileId.isBlank()) {
            return null;
        }
        try {
            if (!activeFileId.equals(Long.parseLong(requestedFileId.trim()))) {
                return null;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        // 返回纯文本而非手拼 JSON：doc_open_file 本身返回的就是纯文本，格式保持一致；
        // 手拼 JSON 遇到文件名里的引号/反斜杠（macOS 合法字符）会产出坏 JSON。
        return activeDocDisplayName(activeFileName) + "（id=" + activeFileId
                + "）本来就在编辑器中打开着，无需打开，可直接进行后续操作。"
                + "请直接调用 doc_* 工具对它操作，不要再调 doc_open_file 或 doc_list_project_files。";
    }

    /**
     * doc_list_project_files 的结果尾部钉上活跃文档提示，让走神的模型下一轮自己纠回来。
     */
    static String appendActiveDocNotice(String listOutput, Long activeFileId, String activeFileName) {
        if (activeFileId == null) {
            return listOutput;
        }
        return (listOutput == null ? "" : listOutput)
                + "\n\n[系统提醒] 用户此刻打开的是 " + activeDocDisplayName(activeFileName)
                + "（id=" + activeFileId + "）。"
                + "若本次任务针对的就是它，直接用 doc_* 工具操作即可，不要再调 doc_open_file。";
    }

    /**
     * 根据 @ToolMeta 元数据处理工具副作用（取代原先散落在手写分发链里的硬编码通知）。
     */
    private void applyToolSideEffects(ToolRegistry.ToolResult result, String toolName, String argsJson,
                                      String conversationId, RunGuard guard, Long projectId) {
        // A subtask may fail after successfully saving files. Only its server-built
        // effect list is accepted, never filenames or claims from the model's summary.
        if ("dispatch_subtask".equals(toolName)) {
            try {
                var effects = SKILL_UPDATE_MAPPER.readTree(result.output()).path("fileChanges");
                if (effects.isArray()) for (var effect : effects) {
                    String type = effect.path("changeType").asText();
                    if (!java.util.Set.of("ADDED", "MODIFIED").contains(type) || !effect.path("fileId").isIntegralNumber()) continue;
                    notifyVerifiedFile(conversationId, effect.path("fileId").asLong(), type, projectId, guard);
                }
            } catch (Exception ignored) { /* Older subtask results have no effects. */ }
        }
        noteDiagramRender(guard, toolName, result.output());
        if (!result.success() || result.tool() == null || result.tool().meta() == null) {
            return;
        }
        com.checkba.service.ai.tools.ToolMeta meta = result.tool().meta();
        if (meta.refreshFiles()) {
            sseEmitterService.send(conversationId, "client_action", "{\"action\":\"refresh_files\"}");
        }
        var generatedIds = com.checkba.service.ai.tools.GeneratedFileLocation.createdIds(toolName, result.output());
        if (!generatedIds.isEmpty()) {
            for (Long id : generatedIds) notifyVerifiedFile(conversationId, id, "ADDED", projectId, guard);
            return;
        }
        // Derived files and litigation diagrams require confirmed output identities.
        // A render rejection or diagram name is not an added "current document".
        if ((toolName.startsWith("pdf_") || "image_get_generation".equals(toolName)
                || "litigation_render".equals(toolName) || "litigation_timeline_render".equals(toolName))
                && "ADDED".equals(meta.fileEffect())) return;
        // pptx_generate 只是打开生成选项，文件要等后台生成完才有：此时报「已创建」，生成失败后卡片还留着
        if ("pptx_generate".equals(toolName)) return;
        // 「执行成功」不等于「改过文件」：查找替换一次都没命中时照发 MODIFIED，
        // 用户会被告知本轮改了这个文件，去找却找不到任何改动。
        if (!meta.fileEffect().isEmpty() && result.fileChanged()) {
            String fileName = meta.fileArg().isEmpty() ? null : extractArg(argsJson, meta.fileArg());
            Long fileId = null;
            com.checkba.model.entity.ProjectFile generated = com.checkba.service.ai.tools.GeneratedFileLocation
                    .createdFile(projectFileService, projectId, toolName, result.output());
            if (generated != null) {
                fileId = generated.getId();
                fileName = generated.getName();
            } else if ((fileName == null || fileName.isEmpty()) && guard != null && guard.activeFileId != null
                    && actsOnActiveDocument(toolName)) {
                // doc_* / sheet_* / slide_* 改的就是编辑器里那份活跃文档（dev-board#852）：
                // 报它的真名与 id，前端改动卡片才能把用户带回这份文件
                fileId = guard.activeFileId;
                fileName = activeFileNameOrLookup(guard);
            } else if ((fileName == null || fileName.isEmpty()) && !actsOnActiveDocument(toolName)
                    && com.checkba.service.ai.tools.GeneratedFileLocation.parentParameter(
                            toolName, extractArg(argsJson, "fileId")) == null) {
                // pdf_* / text_* 一族没有 fileArg，但参数里指名了 fileId：按 id 查回真名。
                // 查不到就当不知道，不把一个查无此文件的 id 发给前端
                com.checkba.model.entity.ProjectFile target = fileByIdArg(argsJson);
                if (target != null) {
                    fileId = target.getId();
                    fileName = target.getName();
                }
            }
            // 巡检 1202-2230：write_file mode=overwrite 改的是 fileId 指的那份已有文本文件（.md/.txt），
            // 不是新建——@ToolMeta 的 ADDED / fileArg=fileName 只描述 create 模式。按 id 报真名与 MODIFIED，
            // 否则改动卡片写「当前文档 · 已新建」、计数「新建 1」。
            String effect = meta.fileEffect();
            if (isTextOverwrite(toolName, argsJson)) {
                effect = "MODIFIED";
                com.checkba.model.entity.ProjectFile target = fileByIdArg(argsJson);
                if (target != null) {
                    fileId = target.getId();
                    fileName = target.getName();
                }
            }
            if (fileName == null || fileName.isEmpty()) {
                // 说不出是哪份文件时用与给模型的反馈同一口径的「当前文档」；
                // 它仍要发出去——检查点与改动卡片都靠这条 MODIFIED
                fileName = activeDocDisplayName(null);
            }
            notifyFileChange(conversationId, fileName, fileId, generated != null && "doc_start_stream".equals(toolName)
                    && extractArg(argsJson, "fileId") == null ? "ADDED" : effect, projectId, guard);
        }
    }

    /** 直接改写已有文本文件字节的调用要改的那份文件（write_file overwrite / text_find_replace）；其他调用 null。 */
    static Long textEditTarget(String toolName, String argsJson) {
        if (!isTextOverwrite(toolName, argsJson) && !"text_find_replace".equals(toolName)) return null;
        if (argsJson == null) return null;
        try {
            Object id = cn.hutool.json.JSONUtil.parseObj(argsJson).get("fileId");
            return id == null || String.valueOf(id).isBlank() ? null : Long.valueOf(String.valueOf(id).trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** write_file 的整篇覆盖模式：改已有文本文件，不是新建（巡检 1202-2230）。 */
    static boolean isTextOverwrite(String toolName, String argsJson) {
        if (!"write_file".equals(toolName) || argsJson == null) return false;
        try {
            String mode = cn.hutool.json.JSONUtil.parseObj(argsJson).getStr("mode");
            return mode != null && "overwrite".equalsIgnoreCase(mode.trim());
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 这个工具改的是不是编辑器里当前打开的那份文档：LOWA 三族编辑原语是，
     * 但「新建并打开一份新文档」的那两个不是——把新文件的改动记在旧文档头上，
     * 改动卡片会把用户带去一份根本没动过的文件。
     */
    /** 结局未知（编辑器桥超时等）时给模型的末位指令，替换失败指令（dev-board#471）。 */
    static final String OUTCOME_UNKNOWN_INSTRUCTION = "(CRITICAL INSTRUCTION: The OUTCOME of this tool call is UNKNOWN - it did not confirm success or failure. "
            + "The editor may still be applying it, and the change may already be in the document. Do NOT send the same call again "
            + "and do NOT claim it succeeded or that it failed. Tell the user plainly, in ordinary words without tool names, that this step "
            + "is not confirmed and ask them to check it in the editor before you continue.)";

    /**
     * 工具回执自己声明结局未知（{@code "outcomeUnknown": true}），涵盖：
     * 顶层声明（{@link EditorBridgeService#TIMEOUT_RESULT_JSON}、{@link OfficeBridgeService#timeoutResultJson}）
     * 与 Office/WPS 插件部分执行失败回执（{@code partialResult.outcomeUnknown == true}）。
     */
    static boolean outcomeUnknown(String output) {
        if (output == null || !output.contains("outcomeUnknown")) return false;
        try {
            cn.hutool.json.JSONObject obj = cn.hutool.json.JSONUtil.parseObj(output.trim());
            if (isTrueFlag(obj.get("outcomeUnknown"))) return true;
            cn.hutool.json.JSONObject partial = obj.getJSONObject("partialResult");
            return partial != null && isTrueFlag(partial.get("outcomeUnknown"));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isTrueFlag(Object v) {
        return Boolean.TRUE.equals(v) || "true".equals(String.valueOf(v));
    }

    /** 注册表没标只读、但改不到用户任何东西的工具（dev-board#2894）：执行计划、读技能说明、切换打开的文档。 */
    private static final Set<String> NO_CHANGE_TOOLS = Set.of("todo_write", "use_skill", "doc_open_file");

    /** 失败回执里说明「可能已经执行」或「已经做了一部分」的固定开头 / 片段；普通的拒绝与失败不在其中。 */
    private static final java.util.regex.Pattern MAY_HAVE_RUN = java.util.regex.Pattern.compile(
            "^(?:Error executing tool:"
                    + "|Error: Python execution timed out|Error: Python 沙箱执行失败|Error: Python sandbox failed"
                    + "|Error: 图片插入未完成|Error: Image insertion did not complete"
                    + "|Error: (?:transport_error|timeout|remote_error|protocol_error|response_too_large|cancelled): "
                    + "|Error: \\{"
                    + "|Error from MCP server:(?!.*validation error for call\\[)"
                    + "|Error: .*(?:此前已建成 [1-9]|; [1-9]\\d* file\\(s\\) were already created))",
            java.util.regex.Pattern.DOTALL);

    /**
     * 一个会改东西的工具执行之后，是否要当作「已经改动过」（dev-board#2894）：成功且没有声明「未改动」；
     * 或者没成功，但结局未知（超时、执行中抛错、连接断开）或只完成了一部分。拿不准的按改过算。
     */
    static boolean mayHaveChanged(ToolRegistry.ToolResult result) {
        if (result.success()) return result.fileChanged();
        if (!result.found() || result.output() == null) return false;
        String output = result.output().strip();
        if (outcomeUnknown(output) || MAY_HAVE_RUN.matcher(output).find()) return true;
        if (!output.startsWith("{")) return false;
        try {
            cn.hutool.json.JSONObject json = cn.hutool.json.JSONUtil.parseObj(output);
            String error = json.getStr("error", "");
            return error.startsWith(OfficeBridgeService.TIMEOUT_PREFIX) || error.startsWith("Office 命令执行异常")
                    || error.endsWith("_PARTIAL") || json.getStr("errorCode", "").endsWith("_PARTIAL")
                    || json.getStr("code", "").endsWith("_PARTIAL")
                    || !json.isNull("partialResult") || json.getBool("created", false)
                    || json.getInt("replaced", 0) > 0 || json.getInt("cellsOk", 0) > 0
                    || (json.get("hits") instanceof cn.hutool.json.JSONArray hits && !hits.isEmpty());
        } catch (Exception e) {
            return false;
        }
    }

    static boolean actsOnActiveDocument(String toolName) {
        if (toolName == null || NEW_DOCUMENT_TOOL_KINDS.containsKey(toolName)) {
            return false;
        }
        return toolName.startsWith("doc_") || toolName.startsWith("sheet_") || toolName.startsWith("slide_");
    }

    /** 参数里的数字型 fileId 对应的项目文件；参数缺失、不是数字、查不到或没有名字都返回 null。 */
    private com.checkba.model.entity.ProjectFile fileByIdArg(String argsJson) {
        String raw = extractArg(argsJson, "fileId");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            com.checkba.model.entity.ProjectFile f = projectFileService.getFile(Long.parseLong(raw.trim()));
            return f != null && f.getId() != null && f.getName() != null && !f.getName().isBlank() ? f : null;
        } catch (Exception e) {
            log.debug("file_change 按 fileId={} 取名失败，回落「当前文档」: {}", raw, LogSafe.why(e));
            return null;
        }
    }

    /** 活跃文档名：guard 里有就用；中途 doc_open_file 换了文档后名字是 null，按 id 查回来。 */
    private String activeFileNameOrLookup(RunGuard guard) {
        if (guard.activeFileName != null && !guard.activeFileName.isBlank()) {
            return guard.activeFileName;
        }
        try {
            com.checkba.model.entity.ProjectFile f = projectFileService.getFile(guard.activeFileId);
            if (f != null && f.getName() != null && !f.getName().isBlank()) {
                guard.activeFileName = com.checkba.service.ai.tools.ToolFileGuard.listedName(f);
                return guard.activeFileName;
            }
        } catch (Exception e) {
            log.debug("活跃文档 {} 取名失败，file_change 只带 id: {}", guard.activeFileId, LogSafe.why(e));
        }
        return null;
    }


    /**
     * SSE {@code skill_update}：把本轮真正生效的 skill 清单推给前端
     * （载荷 {@code {"skills":[{"id","name","source"}]}}，source = auto | manual）。
     *
     * <p>刻意"每轮必发、空也发"——前端拿它做整表覆写，漏发一次上一轮的 chip 就会一直挂着，
     * 用户以为某个 skill 还生效着。name 已由 SkillRouter 按应用语言解析好。
     *
     * <p>推送失败只 log：一个提示 chip 不该让对话中断（与 plan_update 同口径）。
     */
    private void sendSkillUpdate(RunGuard guard,
                                 List<com.checkba.service.ai.skill.SkillRouter.ActiveSkill> active,
                                 Long userId,
                                 String projectId) {
        try {
            List<java.util.Map<String, Object>> skills = active.stream()
                    .map(a -> {
                        java.util.Map<String, Object> item = new java.util.LinkedHashMap<>();
                        item.put("id", a.definition().getId());
                        item.put("name", a.displayName());
                        item.put("source", a.source());
                        if (a.definition().isBuiltinWorkflow()) {
                            item.put("builtinWorkflow", true);
                            var activeVer = skillRouter.resolveActiveWorkflowVersion(a.definition(), userId, projectId);
                            if (activeVer != null) {
                                item.put("versionId", activeVer.getId());
                                item.put("versionName", activeVer.getName());
                                item.put("customVersion", !activeVer.isSystemDefault());
                            }
                        }
                        return item;
                    })
                    .toList();
            sendRunEvent(guard, "skill_update",
                    SKILL_UPDATE_MAPPER.writeValueAsString(java.util.Map.of("skills", skills)));
        } catch (Exception e) {
            log.warn("Failed to push skill_update for {}", guard.conversationId, LogSafe.trace(e));
        }
    }

    /** 律师选的思考强度；没选、智能挑的模型、或这一轮的模型带不上时，用路由给的。 */
    private String pickedEffort(AiAgentController.AgentChatRequest request, SmartModelRouter.RouteDecision route) {
        String picked = request.getReasoningEffort();
        if (picked == null || picked.isBlank() || route.routed()) return route.reasoningEffort();
        try {
            if (chatModelFactory.reasoningEfforts(route.effectiveModelId()).contains(picked)) return picked;
        } catch (RuntimeException e) {
            // the model call itself reports what is wrong with the account
            log.warn("Could not check reasoning levels for {}", route.effectiveModelId(), LogSafe.trace(e));
        }
        return route.reasoningEffort();
    }

    /** The user's own account: no tiers and no scoring, just the account's model for this request (dev-board#2863). */
    private SmartModelRouter.RouteDecision ownAccountRoute(String requested) {
        String model = chatModelFactory.resolveEffectiveModelId(requested);
        return new SmartModelRouter.RouteDecision(requested, model, model, null, null, false);
    }

    /**
     * SSE {@code model_routed}：当用户选择「智能模式（auto）」时，把本轮实际选中的模型与档位
     * 推给前端（载荷 {@code {"requestedModel","effectiveModel","effectiveModelName","tier","routed"}}），
     * 让模型选择器按钮即时展示「智能 · 模型名」。推送失败只打日志，不中断对话。
     */
    private void sendModelRouted(RunGuard guard, SmartModelRouter.RouteDecision decision) {
        if (decision == null || !decision.routed()) {
            return;
        }
        try {
            java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("requestedModel", decision.requestedModel());
            payload.put("effectiveModel", decision.effectiveModelId());
            payload.put("effectiveModelName", decision.effectiveModelName());
            payload.put("tier", decision.tier() != null ? decision.tier().name() : null);
            payload.put("routed", true);
            sendRunEvent(guard, "model_routed", SKILL_UPDATE_MAPPER.writeValueAsString(payload));
        } catch (Exception e) {
            log.warn("Failed to push model_routed for {}", guard.conversationId, LogSafe.trace(e));
        }
    }

    /**
     * 按本轮 {@link RunGuard#reasoningEffortOverride} 取流式模型。
     * 非智能模式（override 为空）时直接走单参 {@link ChatModelFactory#getStreamingChatModel(String)}，
     * 保持既有单测的 Mockito 单参桩与 verify 计数完全兼容；智能模式有覆盖且两参返回非空时用两参版本。
     */
    private StreamingChatLanguageModel resolveStreamingModel(String modelId, RunGuard guard) {
        String effort = guard == null ? null : guard.reasoningEffortOverride;
        if (effort != null && !effort.isBlank()) {
            StreamingChatLanguageModel overridden = chatModelFactory.getStreamingChatModel(modelId, effort);
            if (overridden != null) {
                return overridden;
            }
        }
        return chatModelFactory.getStreamingChatModel(modelId);
    }

    /**
     * 编排循环的线程池（{@code taskExecutor}，核心 16 / 最大 32 / 有界队列 200）。
     *
     * <p>刻意不走构造器注入：本类的构造器由 {@code @RequiredArgsConstructor} 从 final 字段生成，
     * 加一个字段就要同步改 EvalHarness 与九个编排器测试（领域文档里踩过三次的地雷），
     * 为一个线程池付这个代价不值。
     *
     * <p>为空时 {@link #handleUserMessage} 就地同步执行——这正是各单元测试与回放评测里
     * 直接 {@code new AgentOrchestrator(...)} 的既有行为（不经 Spring 代理，异步注解本来也不生效）。
     */
    private volatile java.util.concurrent.Executor turnExecutor;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTurnExecutor(@org.springframework.beans.factory.annotation.Qualifier("taskExecutor")
                         java.util.concurrent.Executor turnExecutor) {
        this.turnExecutor = turnExecutor;
    }

    /**
     * 计划审阅（dev-board#1022）：计划落盘后作废该文件上未完成的审阅记录（{@code supersedeOpen}）。
     * 为空（各单元测试直接 new）= 不处理。同 {@link #turnExecutor}：走 setter 不走构造器。
     */
    private volatile com.checkba.service.review.FileReviewService fileReviewService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFileReviewService(com.checkba.service.review.FileReviewService fileReviewService) {
        this.fileReviewService = fileReviewService;
    }

    /**
     * 工具渐进披露策略（dev-board#810）。为空 = 不披露、下发候选全集，
     * 也就是各单元测试与回放评测里直接 {@code new AgentOrchestrator(...)} 的既有行为。
     * 同 {@link #turnExecutor}：走 setter 而不是构造器，免得再触一次 EvalHarness 那颗地雷。
     */
    private volatile ToolDisclosurePolicy toolDisclosurePolicy;

    /** Saved edit generations for the summary fallback (dev-board#2262). Null (tests that new this) = never "saved". */
    private volatile com.checkba.service.ProjectFileContentService fileContentService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFileContentService(com.checkba.service.ProjectFileContentService fileContentService) {
        this.fileContentService = fileContentService;
    }

    /** 试用计量回合上报（v0.1.1）。为空（单元测试直接 new）= 不上报。走 setter 同上。 */
    private volatile com.checkba.service.trial.TrialTurnMeter trialTurnMeter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTrialTurnMeter(com.checkba.service.trial.TrialTurnMeter trialTurnMeter) {
        this.trialTurnMeter = trialTurnMeter;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setToolDisclosurePolicy(ToolDisclosurePolicy toolDisclosurePolicy) {
        this.toolDisclosurePolicy = toolDisclosurePolicy;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ToolDecisionPolicy toolDecisionPolicy;

    /**
     * 智能模式路由器（dev-board#1434）。默认提供无状态实例，故各单元测试直接
     * {@code new AgentOrchestrator(...)} 时无需额外注入即可工作；同样不走构造器。
     */
    private volatile SmartModelRouter smartModelRouter = new SmartModelRouter();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSmartModelRouter(SmartModelRouter smartModelRouter) {
        if (smartModelRouter != null) {
            this.smartModelRouter = smartModelRouter;
        }
    }

    /** 出网区域探测服务（dev-board#1434 智能路由区分 GLOBAL / INTERNATIONAL 用）。为空时按 GLOBAL 保守路由。 */
    private volatile NetworkRegionService networkRegionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNetworkRegionService(NetworkRegionService networkRegionService) {
        this.networkRegionService = networkRegionService;
    }

    /**
     * Harness² 运行期双层诊断自愈、VeriHarness 收尾核验与用户自进化服务（dev-board#1481）。
     * 走 setter 注入并提供无状态安全兜底，不改动构造器签名。
     */
    private volatile com.checkba.service.ai.harness.HarnessDiagnosticService harnessDiagnosticService;
    private volatile com.checkba.service.ai.harness.VerificationHarness verificationHarness =
            new com.checkba.service.ai.harness.VerificationHarness();
    private volatile com.checkba.service.ai.harness.HarnessEvolutionService harnessEvolutionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setHarnessDiagnosticService(
            com.checkba.service.ai.harness.HarnessDiagnosticService harnessDiagnosticService) {
        this.harnessDiagnosticService = harnessDiagnosticService;
    }

    /** 收尾核验员的模型解析（W6）；手工装配的测试里为 null，按主模型走。 */
    private AuxModelResolver auxModelResolver;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuxModelResolver(AuxModelResolver auxModelResolver) {
        this.auxModelResolver = auxModelResolver;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVerificationHarness(com.checkba.service.ai.harness.VerificationHarness verificationHarness) {
        if (verificationHarness != null) {
            this.verificationHarness = verificationHarness;
        }
    }

    /** 交办确认卡上的月上限（账户币种）；手工装配的测试里为 null，按 $5.00。 */
    private volatile com.checkba.service.assignment.AssignmentCost assignmentCost;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssignmentCost(com.checkba.service.assignment.AssignmentCost assignmentCost) {
        this.assignmentCost = assignmentCost;
    }

    /** 交办工具：本轮能不能设交办（项目类型、客户视角、客户端）；手工装配的测试里为 null，照常下发。 */
    private volatile com.checkba.service.ai.tools.AssignmentTools assignmentTools;

    /** 交办运行中途的花费闸（dev-board#2509）；不在时（测试、服务器部署）不判。 */
    private volatile AssignmentSpendGuard assignmentSpendGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssignmentSpendGuard(AssignmentSpendGuard guard) {
        this.assignmentSpendGuard = guard;
    }

    /** 收费服务的价格与「看过没有」（dev-board#2827）；手工装配的测试里为 null，不问。 */
    private volatile com.checkba.service.platform.PaidServicePrices paidServicePrices;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPaidServicePrices(com.checkba.service.platform.PaidServicePrices paidServicePrices) {
        this.paidServicePrices = paidServicePrices;
    }

    /** 助理对话的判定（dev-board#2588）；没有时（测试）没有助理对话。 */
    private volatile com.checkba.service.assistant.AssistantChatPolicy assistantChatPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssistantChatPolicy(@org.springframework.context.annotation.Lazy com.checkba.service.assistant.AssistantChatPolicy policy) {
        this.assistantChatPolicy = policy;
    }

    /**
     * 助理工作区里的每一轮（开跑、插话、重启续跑）都从这里进：没有编辑器，也没有当前文档——桌面上此刻开着的可能是任何案件的文档。
     * 远程发起的一轮同样处理（dev-board#1918）；电脑上的下一条消息会把会话能力重记回来。
     * 每次都重判、重记：客户端每发一条消息都会把会话能力重记成它自己的。
     */
    private void enterAssistantChat(RunGuard guard, Long projectId, AiAgentController.AgentChatRequest request) {
        var policy = this.assistantChatPolicy;
        guard.assistantChat = policy != null && policy.isAssistantWorkspace(projectId);
        if (!guard.assistantChat && !guard.remoteReadOnly) return;
        if (guard.assistantChat) assistantFailureKeys.remove(guard.conversationId);
        if (clientCapabilities != null) clientCapabilities.record(guard.conversationId, "none");
        request.setActiveContext(null);
        guard.activeFileId = null;
        guard.activeFileName = null;
    }

    /** 律师眼前开着助理写的文件、案件对话没有当前文档：告诉模型实情，否则它会答「当前没有打开的文档」（dev-board#2588）。 */
    private static dev.langchain4j.data.message.ChatMessage withAssistantFileNote(dev.langchain4j.data.message.ChatMessage message,
                                                                                 AiAgentController.AgentChatRequest request, RunGuard guard) {
        if (!request.isAssistantFileOpen() || guard.assistantChat || request.getActiveContext() != null
                || !(message instanceof dev.langchain4j.data.message.UserMessage user)) return message;
        String note = "\n\n" + LangText.of(
                "[系统提示] 编辑器里开着一份文件，它是助理写的，不属于当前案件，在这里读不到也改不了，不要对它调用文档工具。"
                        + "用户要你看或改这份开着的文件时，回答：「这份文件是助理写的，不属于当前案件。先点“存到案件…”把它存进案件再让我改，或者直接让那位助理改。」"
                        + "不要说「没有打开的文档」。与它无关的问题照常处理。",
                "[System note] A file is open in the editor. An assistant wrote it and it is not part of the current matter, so it can be neither read nor edited here; do not call document tools for it. "
                        + "If the user asks you to look at or edit the open file, answer: \"An assistant wrote this file, and it is not part of the current matter. Use 'Save to Matter…' first, then ask me to edit it, or ask that assistant to edit it.\" "
                        + "Do not say that no document is open. Handle anything unrelated to it as usual.");
        return withNote(user, note);
    }

    /** 远程一轮：告诉模型只能看和查，要动手的事请律师回电脑上做（dev-board#1918）。拦截不靠这句话。 */
    private static dev.langchain4j.data.message.ChatMessage withRemoteTurnNote(dev.langchain4j.data.message.ChatMessage message, RunGuard guard) {
        if (!guard.remoteReadOnly || !(message instanceof dev.langchain4j.data.message.UserMessage user)) return message;
        return withNote(user, "\n\n" + LangText.of(
                "[系统提示] 这条消息是从手机或网页发来的，这一轮只能查看和检索：不能新建、修改、移动或删除电脑上的文件，不能运行命令，不能建交办，不能用插件；识别扫描件、查法规和企业信息，按用户在电脑上已同意的设置，没同意过的也要请用户在电脑上完成。"
                        + "用户要做这类事时，直接说这一步要在电脑上做，可以先把建议的内容写在回答里；不要说已经做了。",
                "[System note] This message was sent from a phone or the web, so this turn can only read and look things up: it cannot create, change, move or delete files on the computer, run commands, create assignments, or use plugins. Recognizing scans and looking up laws or company information follow what the user has already agreed to on the computer; anything not agreed to yet also has to be done there. "
                        + "If the user asks for something like that, say that this step has to be done on the computer; you may put the suggested text in your answer. Do not say it has been done."));
    }

    private static dev.langchain4j.data.message.ChatMessage withNote(dev.langchain4j.data.message.UserMessage user, String note) {
        java.util.List<dev.langchain4j.data.message.Content> contents = new java.util.ArrayList<>(user.contents());
        for (int i = contents.size() - 1; i >= 0; i--) {
            if (contents.get(i) instanceof dev.langchain4j.data.message.TextContent text) {
                contents.set(i, dev.langchain4j.data.message.TextContent.from(text.text() + note));
                return dev.langchain4j.data.message.UserMessage.from(contents);
            }
        }
        return user;
    }

    /** 助理工作区里已经没有本人的助理了：这一轮不跑，话说给律师听。 */
    private void requireLiveAssistant(Long projectId, Long userId) {
        var policy = this.assistantChatPolicy;
        String closed = policy == null ? null : policy.closedReason(projectId, userId);
        if (closed != null) throw new SecurityException(closed);
    }

    /** 助理对话里模型的提问：只写编号的选项换成案件名（{@link MatterChoices}）；别的对话原样。 */
    private AskUserQuestion withMatterNames(RunGuard guard, AskUserQuestion question, String projectId, Long userId) {
        var policy = this.assistantChatPolicy;
        if (question == null || policy == null || guard == null || !guard.assistantChat) return question;
        return MatterChoices.named(question, () -> policy.assistantOf(Long.valueOf(projectId), userId).map(policy::matters).orElse(List.of()));
    }

    /** 这一轮的工具名单（远程一轮只读、助理对话）不放行时的那句话，放行为 null。真正的闸在 ToolRegistry.doExecute。 */
    private String outsideTurnList(RunGuard guard, String toolName, Long projectId) {
        String remote = remoteTurnRefusal(guard, toolName);
        if (remote != null) return remote;
        return guard == null || !guard.assistantChat ? null : toolRegistry.assistantChatRefusal(toolName, projectId);
    }

    private String remoteTurnRefusal(RunGuard guard, String toolName) {
        return guard == null || !guard.remoteReadOnly ? null : toolRegistry.remoteTurnRefusal(toolName);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssignmentTools(com.checkba.service.ai.tools.AssignmentTools assignmentTools) {
        this.assignmentTools = assignmentTools;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setHarnessEvolutionService(
            com.checkba.service.ai.harness.HarnessEvolutionService harnessEvolutionService) {
        this.harnessEvolutionService = harnessEvolutionService;
    }

    /**
     * 处理用户消息 (入口)。
     *
     * <p><b>轮次登记同步发生在调用方（控制器）线程上</b>（dev-board#533）：本方法此前整体挂
     * {@code @Async("taskExecutor")}，于是 {@code POST /chat} 返回 200 与池线程真正执行
     * {@link #beginRun} 之间存在一个窗口——用户在这个窗口里点「停止」，{@link #setCancelled}
     * 查 {@code activeRuns} 查不到任何活跃轮次，取消<b>整个落空</b>，随后起跑的那一轮一路跑到底：
     * 用户点了停止却眼看着它继续写文档、继续烧 token，而且没有任何补救入口。
     *
     * <p>现在 {@code beginRun} 在返回给控制器之前就完成，异步的只是循环本体。对外契约一个字节不变：
     * {@code POST /api/agent/chat} 仍然立刻返回 200，SSE 事件序列不变。
     */
    public void handleUserMessage(AiAgentController.AgentChatRequest request, Long userId) {
        // 本轮的身份证：runId 在这里签发，随 RunGuard 一路传到每一层递归与两处流式回调。
        // 登记发生在做任何事之前——POST /cancel 靠这张表解析「现在跑的是哪一轮」。
        RunGuard guard;
        synchronized (restartAdmission) {
            if (restartAttempts.containsKey(userId)) throw new IllegalStateException("Application restart is being prepared");
            guard = beginRun(request.getConversationId());
            guard.userId = userId;
            guard.originalRequest = request;
        guard.ownAccountBinding = resolveTurnOwnAiBinding(request, userId);
        }
        launchTurn(request, userId, guard);
    }

    public record RestartPending(String conversationId, Long projectId, Long activeFileId, String activeFileName) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BackgroundTaskService restartBackgroundTasks;

    /** "Ask before official AI makes an image" (dev-board#2863). Absent in hand-built tests: nothing is asked, the tools refuse. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.OwnAiRouting ownAiRouting;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.ConversationAiAccountService conversationAiAccountService;

    void setConversationAiAccountServiceForTest(com.checkba.service.ai.own.ConversationAiAccountService service) {
        this.conversationAiAccountService = service;
    }

    private com.checkba.service.ai.own.OwnAiConversationScope.Binding resolveTurnOwnAiBinding(
            AiAgentController.AgentChatRequest request, Long userId) {
        if (request == null) return null;
        if (conversationAiAccountService != null) {
            return conversationAiAccountService.resolveOrBindForTurn(
                    request.getConversationId(), userId, request.getOwnAccountProvider());
        }
        return com.checkba.service.ai.own.OwnAiConversationScope.Binding.fromStored(request.getOwnAccountProvider());
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.OfficialImagePermits officialImagePermits;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.ImageAssetGenerationRepository imageAssetTasks;

    void setOfficialImageForTest(com.checkba.service.ai.own.OwnAiRouting routing,
                                 com.checkba.service.ai.own.OfficialImagePermits permits) {
        this.ownAiRouting = routing;
        this.officialImagePermits = permits;
    }

    private record ParkedRestart(String attemptId, Long userId, Long projectId, Long activeFileId, long epoch) {}
    private final java.util.Map<String, ParkedRestart> parkedRestarts = new java.util.concurrent.ConcurrentHashMap<>();
    private final Object restartAdmission = new Object();
    private final java.util.Map<Long, String> restartAttempts = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<Long, java.util.Set<String>> abortedRestarts = new java.util.concurrent.ConcurrentHashMap<>();

    public java.util.Map<String, Object> prepareRestart(Long userId, String attemptId) {
        int running = 0;
        synchronized (restartAdmission) {
            if (abortedRestarts.getOrDefault(userId, java.util.Set.of()).contains(attemptId))
                return java.util.Map.of("ready", false, "aborted", true, "running", 0, "suspended", 0);
            restartAttempts.put(userId, attemptId);
            for (RunGuard guard : activeRuns.values()) {
                if (!java.util.Objects.equals(userId, guard.userId) || guard.originalRequest == null
                        || "office".equalsIgnoreCase(guard.originalRequest.getClientCapability())) continue;
                guard.restartRequested = true;
                guard.restartAttemptId = attemptId;
                running++;
            }
        }
        if (restartBackgroundTasks != null) running += (int) restartBackgroundTasks.getActiveTasksForUser(userId).stream()
                .filter(task -> clientCapabilities == null || clientCapabilities.capabilityOf(task.getConversationId())
                        != ClientCapabilityService.Capability.OFFICE).count();
        return java.util.Map.of("ready", running == 0, "running", running,
                "suspended", pendingRestarts(userId).size());
    }

    public List<RestartPending> pendingRestarts(Long userId) {
        if (inboxService == null || userId == null) return List.of();
        List<RestartPending> pending = new java.util.ArrayList<>();
        for (var row : inboxService.restartCheckpoints(userId)) {
            var state = agentRunStateService.get(row.getConversationId());
            if (state == null || state.status() != AgentRunStateService.RunStatus.INTERRUPTED) continue;
            // 带作用域的会话（图表面板的 litigation-visual）由它自己的面板恢复；交给工作台会被装进主 AI 面板，
            // 用户在那里续问时作用域不符、连接被拒（QA N23，dev-board#2125）
            if (messageService.conversationScopeOf(row.getConversationId()) != null) continue;
            var cp = inboxService.restartCheckpoint(row);
            if (!restartAccountMatches(cp)) continue;
            try { requireInboxProjectAccess(row.getProjectId(), userId); }
            catch (SecurityException denied) { continue; }
            Long active = cp.path("guard").path("activeFileId").isNumber() ? cp.path("guard").path("activeFileId").longValue() : null;
            if (active != null && !worksWithFile(active, row.getProjectId(), userId)) active = null;
            pending.add(new RestartPending(row.getConversationId(), row.getProjectId(), active,
                    active == null ? null : cp.path("guard").path("activeFileName").asText(null)));
        }
        return pending;
    }

    private boolean restartAccountMatches(com.fasterxml.jackson.databind.JsonNode cp) {
        return cp != null && cp.path("version").asInt() == 1
                && java.util.Objects.equals(cp.path("accountFingerprint").asText(null),
                trialTurnMeter == null ? null : trialTurnMeter.accountFingerprint());
    }

    public java.util.Map<String, Object> abortRestart(Long userId, String attemptId) {
        synchronized (restartAdmission) {
            abortedRestarts.computeIfAbsent(userId, key -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add(attemptId);
            if (!restartAttempts.remove(userId, attemptId)) return java.util.Map.of("aborted", true, "resumed", 0, "paused", 0);
        }
        for (RunGuard guard : activeRuns.values()) {
            synchronized (guard) {
                if (java.util.Objects.equals(userId, guard.userId)) guard.restartRequested = false;
            }
        }
        int resumed = 0;
        int paused = 0;
        for (var entry : List.copyOf(parkedRestarts.entrySet())) {
            ParkedRestart parked = entry.getValue();
            if (!java.util.Objects.equals(userId, parked.userId()) || !attemptId.equals(parked.attemptId())) continue;
            // Same renderer binding is required. If it navigated/reconnected, leave a visible
            // checkpoint for the workbench to reopen rather than send edits to another editor.
            try {
                if (sseEmitterService.currentEpoch(entry.getKey()) == parked.epoch()
                        && resumeRestart(entry.getKey(), parked.projectId(), parked.activeFileId(), userId)) resumed++;
                else paused++;
            } catch (RuntimeException failure) { paused++; }
        }
        return java.util.Map.of("aborted", true, "resumed", resumed, "paused", paused);
    }

    /**
     * A file was kept from the AI after the interrupted answer began. Its text may already be anywhere in the saved
     * messages, so the answer is not continued; the lawyer asks again and the new turn leaves the file out (dev-board#2801).
     */
    public static final class MarkedSinceRestart extends RuntimeException {}

    private com.checkba.service.ProjectFileAccessService fileAccess;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    private boolean markedSince(java.time.LocalDateTime began, Long userId) {
        if (fileAccess == null || began == null) return true;
        for (Long marked : fileAccess.projectsMarkedSince(began)) {
            try {
                requireInboxProjectAccess(marked, userId);
                return true;
            } catch (SecurityException notTheirs) {
                // a project this user cannot read, so its files are not in the answer
            }
        }
        return false;
    }

    public boolean resumeRestart(String conversationId, Long projectId, Long activeFileId, Long userId) {
        if (inboxService == null || restartAttempts.containsKey(userId)) return false;
        // 助理对话没有当前文档：客户端报来的是桌面上碰巧开着的那份，不拿它核对
        boolean assistantWorkspace = assistantChatPolicy != null && assistantChatPolicy.isAssistantWorkspace(projectId);
        synchronized (inboxService.conversationLock(conversationId)) {
            RunGuard running = activeRuns.get(conversationId);
            if (running != null) return java.util.Objects.equals(running.userId, userId)
                    && running.originalRequest != null && java.util.Objects.equals(running.originalRequest.getProjectId(), projectId)
                    && java.util.Objects.equals(running.activeFileId, assistantWorkspace || running.remoteReadOnly ? null : activeFileId);
            var state = agentRunStateService.get(conversationId);
            if (state == null || state.status() != AgentRunStateService.RunStatus.INTERRUPTED) return false;
            var row = inboxService.restartCheckpoints(userId).stream()
                    .filter(item -> conversationId.equals(item.getConversationId())
                            && java.util.Objects.equals(projectId, item.getProjectId())).findFirst().orElse(null);
            if (row == null) return false;
            requireInboxExecutionAccess(conversationId, row.getId(), userId);
            var cp = inboxService.restartCheckpoint(row);
            if (!restartAccountMatches(cp)) return false;
            var data = cp.path("guard");
            Long expectedFileId = data.path("activeFileId").isNumber() ? data.path("activeFileId").longValue() : null;
            var request = inboxService.requestMetadataOf(row);
            // 远程一轮（dev-board#1918）同样没有当前文档
            if (!java.util.Objects.equals(expectedFileId, assistantWorkspace || request.isRemoteReadOnly() ? null : activeFileId)) return false;
            if ("office".equalsIgnoreCase(request.getClientCapability())) return false;
            if (markedSince(row.getCreatedAt(), userId)) {
                inboxService.consumeRestartCheckpoint(row.getId());
                parkedRestarts.remove(conversationId);
                throw new MarkedSinceRestart();
            }
            var messages = new java.util.ArrayList<>(dev.langchain4j.data.message.ChatMessageDeserializer
                    .messagesFromJson(cp.path("messages").asText()));
            StringBuilder executionLog = new StringBuilder(cp.path("executionLog").asText());
            com.checkba.service.AppLanguageScope.run(request.getAppLanguage(), () -> messages.add(dev.langchain4j.data.message.UserMessage.from(LangText.of(
                    "[系统恢复提示] 应用已重新启动；上面的工具结果是已完成步骤，不得重放已完成的修改或外部操作。继续原授权任务前，重新读取原目标的当前内容核对进度；编辑器锚点需重新定位，不能复用重启前锚点。恢复本身不扩大授权范围。",
                    "[System recovery] The app restarted. Prior tool results represent completed steps; do not repeat completed edits or external actions. Before continuing the original authorized task, read the original target again to verify progress. Resolve editor anchors again; pre-restart anchors are stale. Restart does not expand authorization."))));
            RunGuard guard = new RunGuard(conversationId, row.getRunId(), sseEmitterService.currentEpoch(conversationId));
            restoreRestartGuard(guard, data);
            guard.inboxItemId = row.getId();
            guard.userId = userId;
            guard.originalRequest = request;
        guard.ownAccountBinding = resolveTurnOwnAiBinding(request, userId);
            guard.remoteReadOnly = request.isRemoteReadOnly();
            if (guard.activeFileId != null && !worksWithFile(guard.activeFileId, projectId, userId)) {
                guard.activeFileId = null;
                guard.activeFileName = null;
            }
            if (data.path("decisionChannel").isTextual() && !guard.decisionAbandoned) {
                guard.decisionContext = new DecisionAssistContext(request.isDecisionAssistEnabled(), projectId, userId,
                        conversationId, request.getModel(), com.checkba.config.AiModelProperties.Provider.valueOf(data.path("decisionChannel").asText()));
                guard.decisionInput = request.getMessage();
            }
            guard.trialAccountFingerprint = cp.path("accountFingerprint").asText(null);
            guard.trace.restoreForRestart(cp.path("trace").asText(), cp.path("reasoning").asText(null));
            guard.streamContent.append(cp.path("streamContent").asText());
            // 旧检查点没有 recoveryContent：那时两者是同一份
            guard.recoveryContent.append(cp.path(cp.has("recoveryContent") ? "recoveryContent" : "streamContent").asText());
            List<String> skills = new java.util.ArrayList<>();
            cp.path("skills").forEach(id -> skills.add(id.asText()));
            skillRouter.activateForTurn(conversationId, guard.runId, request.getMessage(), request.getPinnedSkillId(),
                    request.getAgentMode() == AgentMode.ASK ? null : request.getSkillIds());
            skillRouter.restoreAutomaticSkills(conversationId, guard.runId, skills);
            var restoredSkills = skillRouter.activeSkills(guard.runId).stream().map(skill -> skill.definition().getId())
                    .collect(java.util.stream.Collectors.toSet());
            if (!restoredSkills.equals(new java.util.HashSet<>(skills))) {
                skillRouter.clearRun(guard.runId);
                return false;
            }
            // Consume durably before any new model/tool work. An uncertain crash after this point
            // returns to the explicit interruption path, never replays this checkpoint twice.
            synchronized (restartAdmission) {
                if (restartAttempts.containsKey(userId)) { skillRouter.clearRun(guard.runId); return false; }
                inboxService.resumeRestartCheckpoint(row.getId());
                parkedRestarts.remove(conversationId);
                activeRuns.put(conversationId, guard);
            }
            if (clientCapabilities != null) clientCapabilities.record(conversationId, request.getClientCapability(),
                    request.getOfficeHost(), request.getOfficeFamily());
            guard.assignmentRun = ConversationIssuanceService.ASSIGNMENT_SCOPE.equals(messageService.conversationScopeOf(conversationId));
            enterAssistantChat(guard, projectId, request);
            guard.localOnly = messageService.localOnly(conversationId);
            if (guard.localOnly) guard.abandonDecision();
            guard.ownAccountBinding = resolveTurnOwnAiBinding(request, userId);
            guard.asksToKeep = asksToKeep(guard, projectId);
            rememberKeptLines(guard, projectId, userId);
            agentRunStateService.mark(conversationId, AgentRunStateService.RunStatus.RUNNING, projectId, userId);
            sendRunEvent(guard, "run_state", "{\"status\":\"RUNNING\"}");
            sendRunEvent(guard, "state_recovery", guard.trace.recoveryPayload(guard.recoverySnapshot()));
            Runnable turn = () -> com.checkba.service.AppLanguageScope.run(request.getAppLanguage(),
                    () -> PlatformAiUserScope.run(userId, () -> runInTurn(guard, () -> {
                        try {
                            requireInboxExecutionAccess(conversationId, row.getId(), userId);
                            if (!restartAccountMatches(cp)) throw new SecurityException("Account changed during restart");
                            guard.requestedModelId = request.getModel();
                            runLoop(resolveStreamingModel(cp.path("modelId").asText(), guard), messages,
                                    conversationId, String.valueOf(projectId), userId, cp.path("modelId").asText(),
                                    cp.path("depth").asInt(), executionLog,
                                    AgentMode.valueOf(cp.path("mode").asText()), guard);
                        } catch (Throwable e) {
                            finishWithError(guard, String.valueOf(projectId), userId, "Restart continuation failed", executionLog);
                        }
                    })));
            try { if (turnExecutor == null) turn.run(); else turnExecutor.execute(turn); }
            catch (RuntimeException rejected) {
                // Submission rejection has executed no model/tool: preserve the exact checkpoint.
                inboxService.saveRestartCheckpoint(row.getId(), cp);
                agentRunStateService.suspendForRestart(conversationId, projectId, userId);
                endRun(guard);
                return false;
            }
            return true;
        }
    }

    private boolean suspendForRestart(List<dev.langchain4j.data.message.ChatMessage> messages, String projectId,
                                      Long userId, String modelId, int depth, StringBuilder executionLog,
                                      AgentMode mode, RunGuard guard) {
        synchronized (guard) {
            if (guard.isCancelled() || !guard.restartRequested || guard.restartUnsafe || guard.inboxItemId == null || inboxService == null
                    || (restartBackgroundTasks != null && restartBackgroundTasks.hasActiveTasks(guard.conversationId))
                    || !guard.fileChangeTurn.pending.isEmpty() || !isCurrentRun(guard) || editorBridgeService.isStreamingMode(guard.conversationId)) return false;
            try {
                var cp = SKILL_UPDATE_MAPPER.createObjectNode();
                cp.put("version", 1); cp.put("accountFingerprint", guard.trialAccountFingerprint);
                cp.put("messages", dev.langchain4j.data.message.ChatMessageSerializer.messagesToJson(messages));
                cp.put("executionLog", executionLog.toString()); cp.put("modelId", modelId);
                cp.put("mode", mode.name()); cp.put("depth", depth);
                cp.put("trace", guard.trace.recoveryPayload(guard.recoverySnapshot()));
                cp.put("reasoning", guard.trace.reasoningJson()); cp.put("streamContent", guard.streamSnapshot());
                cp.put("recoveryContent", guard.recoverySnapshot());
                cp.set("guard", snapshotRestartGuard(guard));
                cp.set("skills", SKILL_UPDATE_MAPPER.valueToTree(skillRouter.activeSkills(guard.runId).stream()
                        .map(skill -> skill.definition().getId()).toList()));
                // The checkpoint is durable before the run becomes eligible for shutdown.
                inboxService.saveRestartCheckpoint(guard.inboxItemId, cp);
                agentRunStateService.suspendForRestart(guard.conversationId, Long.valueOf(projectId), userId);
                parkedRestarts.put(guard.conversationId, new ParkedRestart(guard.restartAttemptId, userId,
                        Long.valueOf(projectId), guard.activeFileId, guard.connectionEpoch));
                sendRunEvent(guard, "run_state", "{\"status\":\"INTERRUPTED\",\"reason\":\"restart_ready\"}");
                endRun(guard);
                return true;
            } catch (RuntimeException failure) {
                log.warn("Could not checkpoint run {} for restart", guard.runId);
                // If snapshot persistence was partial, do not perform more side effects behind it.
                // The quit preparation reports this as blocked until the user cancels the attempt.
                guard.restartUnsafe = true;
                try { inboxService.consumeRestartCheckpoint(guard.inboxItemId); }
                catch (RuntimeException cannotInvalidate) {
                    finishWithError(guard, projectId, userId, "Restart checkpoint could not be saved", executionLog);
                    return true;
                }
                return false;
            }
        }
    }

    private com.fasterxml.jackson.databind.node.ObjectNode snapshotRestartGuard(RunGuard guard) {
        var json = SKILL_UPDATE_MAPPER.createObjectNode();
        json.put("assistantMessageId", guard.assistantMessageId);
        json.put("clientRequestId", guard.clientRequestId);
        json.put("documentEdited", guard.documentEdited);
        json.put("memorySaved", guard.memorySaved);
        json.put("notSavedLead", guard.notSavedLead);
        json.put("notSavedTold", guard.notSavedTold);
        json.put("producedText", guard.producedText);
        json.put("consecutiveFailures", guard.consecutiveFailures);
        json.put("llmRetries", guard.llmRetries);
        json.put("malformedToolRounds", guard.malformedToolRounds);
        json.put("documentSummaryOnly", guard.documentSummaryOnly);
        json.put("documentSummaryRetried", guard.documentSummaryRetried);
        json.put("overflowCompactions", guard.overflowCompactions);
        json.put("activeFileId", guard.activeFileId);
        json.put("defaultOutputFolderId", guard.defaultOutputFolderId);
        json.put("activeFileName", guard.activeFileName);
        json.put("opinionCompletionCheckDone", guard.opinionCompletionCheckDone);
        json.put("opinionTargetFileId", guard.opinionTargetFileId);
        json.put("opinionTargetFileName", guard.opinionTargetFileName);
        json.put("activeDocKind", guard.activeDocKind);
        json.put("docCategoryTrimActive", guard.docCategoryTrimActive);
        json.put("noFileEntrySet", guard.noFileEntrySet);
        json.put("catalogOffered", guard.catalogOffered);
        json.put("llmRounds", guard.llmRounds);
        json.put("promptTokensRecorded", guard.promptTokensRecorded);
        json.set("opinionInstructions", SKILL_UPDATE_MAPPER.valueToTree(guard.opinionInstructions));
        json.set("steerInstructions", SKILL_UPDATE_MAPPER.valueToTree(guard.steerInstructions));
        json.set("clarificationSkillIds", SKILL_UPDATE_MAPPER.valueToTree(guard.clarificationSkillIds));
        json.put("typedReply", guard.typedReply);
        json.set("expandedToolCategories", SKILL_UPDATE_MAPPER.valueToTree(guard.expandedToolCategories));
        json.set("unusableTools", SKILL_UPDATE_MAPPER.valueToTree(guard.unusableTools));
        json.set("triedModels", SKILL_UPDATE_MAPPER.valueToTree(guard.triedModels));
        json.set("stuck", SKILL_UPDATE_MAPPER.valueToTree(guard.stuck.snapshot()));
        json.set("reportedFiles", SKILL_UPDATE_MAPPER.valueToTree(guard.fileChangeTurn.reported));
        json.set("writes", guard.writes.snapshot());
        if (guard.decisionContext != null && guard.decisionContext.expectedChannel() != null)
            json.put("decisionChannel", guard.decisionContext.expectedChannel().name());
        json.put("decisionAttempted", guard.decisionAttempted);
        json.put("decisionAbandoned", guard.decisionAbandoned);
        json.put("zeroRetentionRefused", guard.zeroRetentionRefused);
        json.put("emptyAnswerSwitched", guard.emptyAnswerSwitched);
        json.put("emptyAnswerRoundPending", guard.emptyAnswerRoundPending);
        json.put("changedSomething", changedSomething(guard));
        json.put("assistedDisclosure", guard.assistedDisclosure);
        json.put("reasoningEffortOverride", guard.reasoningEffortOverride);
        json.put("platformUsed", guard.platformUsed.get());
        json.put("trialReported", guard.trialReported.get());
        return json;
    }

    private void restoreRestartGuard(RunGuard guard, com.fasterxml.jackson.databind.JsonNode json) {
        guard.assistantMessageId = json.path("assistantMessageId").isNumber() ? json.path("assistantMessageId").longValue() : null;
        guard.clientRequestId = json.path("clientRequestId").asText(null);
        guard.documentEdited = json.path("documentEdited").asBoolean();
        guard.memorySaved = json.path("memorySaved").asBoolean();
        guard.notSavedLead = json.path("notSavedLead").asText(null);
        guard.notSavedTold = json.path("notSavedTold").asBoolean();
        guard.producedText = json.path("producedText").asBoolean();
        guard.consecutiveFailures = json.path("consecutiveFailures").asInt();
        guard.llmRetries = json.path("llmRetries").asInt();
        guard.malformedToolRounds = json.path("malformedToolRounds").asInt();
        guard.documentSummaryOnly = json.path("documentSummaryOnly").asBoolean();
        guard.documentSummaryRetried = json.path("documentSummaryRetried").asBoolean();
        guard.overflowCompactions = json.path("overflowCompactions").asInt();
        guard.activeFileId = json.path("activeFileId").isNumber() ? json.path("activeFileId").longValue() : null;
        guard.defaultOutputFolderId = json.path("defaultOutputFolderId").isNumber() ? json.path("defaultOutputFolderId").longValue() : null;
        guard.activeFileName = json.path("activeFileName").asText(null);
        guard.opinionCompletionCheckDone = json.path("opinionCompletionCheckDone").asBoolean();
        guard.opinionTargetFileId = json.path("opinionTargetFileId").isNumber() ? json.path("opinionTargetFileId").longValue() : null;
        guard.opinionTargetFileName = json.path("opinionTargetFileName").asText(null);
        guard.activeDocKind = json.path("activeDocKind").asText(null);
        guard.docCategoryTrimActive = json.path("docCategoryTrimActive").asBoolean();
        guard.noFileEntrySet = json.path("noFileEntrySet").asBoolean();
        guard.catalogOffered = json.path("catalogOffered").asBoolean();
        guard.llmRounds = json.path("llmRounds").asInt();
        guard.promptTokensRecorded = json.path("promptTokensRecorded").asBoolean();
        guard.clarificationSkillIds = new java.util.ArrayList<>();
        guard.typedReply = json.path("typedReply").asText(null);
        guard.unusableTools = new java.util.HashSet<>();
        json.path("opinionInstructions").forEach(value -> guard.opinionInstructions.add(value.asText()));
        json.path("steerInstructions").forEach(value -> guard.steerInstructions.add(value.asText()));
        json.path("clarificationSkillIds").forEach(value -> guard.clarificationSkillIds.add(value.asText()));
        json.path("expandedToolCategories").forEach(value -> guard.expandedToolCategories.add(value.asText()));
        json.path("unusableTools").forEach(value -> guard.unusableTools.add(value.asText()));
        json.path("triedModels").forEach(value -> guard.triedModels.add(value.asText()));
        try { guard.stuck.restore(SKILL_UPDATE_MAPPER.treeToValue(json.path("stuck"), StuckDetector.Snapshot.class)); }
        catch (Exception invalid) { throw new IllegalStateException("Invalid restart progress", invalid); }
        guard.fileChangeTurn.clientRequestId = guard.clientRequestId;
        guard.fileChangeTurn.assistantMessageId = guard.assistantMessageId;
        json.path("reportedFiles").forEach(value -> guard.fileChangeTurn.reported.add(value.asText()));
        guard.writes.restore(json.path("writes"));
        guard.decisionAttempted = json.path("decisionAttempted").asBoolean();
        guard.decisionAbandoned = json.path("decisionAbandoned").asBoolean();
        guard.zeroRetentionRefused = json.path("zeroRetentionRefused").asBoolean();
        guard.emptyAnswerSwitched = json.path("emptyAnswerSwitched").asBoolean();
        guard.emptyAnswerRoundPending = json.path("emptyAnswerRoundPending").asBoolean();
        // 旧检查点没有这个字段：证明不了没改过，按改过算
        guard.changedBeforeRestart = json.path("changedSomething").asBoolean(true);
        guard.assistedDisclosure = json.path("assistedDisclosure").asBoolean();
        guard.reasoningEffortOverride = json.path("reasoningEffortOverride").asText(null);
        guard.platformUsed.set(json.path("platformUsed").asBoolean());
        guard.trialReported.set(json.path("trialReported").asBoolean());
    }

    /** Persisted production entrypoint. Returns the active run id for the HTTP receipt. */
    public String acceptInboxSubmission(String itemId) {
        return acceptInboxSubmission(itemId, true);
    }

    /** Execution admission is separate from historical conversation ownership. */
    public void requireInboxExecutionAccess(String conversationId, String itemId, Long userId) {
        com.checkba.model.entity.AgentInboxItem item = inboxService.fresh(itemId);
        if (!java.util.Objects.equals(conversationId, item.getConversationId())
                || !java.util.Objects.equals(userId, item.getUserId())) {
            throw new SecurityException(LangText.of("无权操作该会话", "You do not have permission for this conversation"));
        }
        requireInboxProjectAccess(item.getProjectId(), userId);
    }

    private void requireInboxProjectAccess(Long projectId, Long userId) {
        // Same staff-workspace admission as POST /chat, using the durable project's identity.
        if (projectId == null || userId == null || !projectMemberService.hasReadPermission(projectId, userId)) {
            throw new SecurityException(LangText.of("无权访问该项目", "You do not have access to this project"));
        }
        if (projectMemberService.isClient(projectId, userId)) {
            throw new SecurityException(com.checkba.service.ProjectFileAccessService.UNAVAILABLE_MESSAGE);
        }
        requireLiveAssistant(projectId, userId);
    }

    /** emitApplied=false is used by the originating POST; its receipt already represents the bubble. */
    public String acceptInboxSubmission(String itemId, boolean emitApplied) {
        return acceptInboxSubmission(itemId, emitApplied, false);
    }

    /** @param drained sent while the previous turn still ran, started by its end */
    private String acceptInboxSubmission(String itemId, boolean emitApplied, boolean drained) {
        AgentInboxService inbox = this.inboxService;
        if (inbox == null) throw new IllegalStateException("Agent inbox is unavailable");
        String conversationId = inbox.conversationId(itemId);
        RunGuard guard;
        com.checkba.model.entity.AgentInboxItem claimed;
        AiAgentController.AgentChatRequest request;
        synchronized (inbox.conversationLock(conversationId)) {
            com.checkba.model.entity.AgentInboxItem item = inbox.fresh(itemId);
            if (!AgentInboxService.isPending(item)) {
                return item.getRunId() != null ? item.getRunId() : activeRunId(item.getConversationId());
            }
            requireInboxProjectAccess(item.getProjectId(), item.getUserId());
            if (restartAttempts.containsKey(item.getUserId())) return null;
            RunGuard current = activeRuns.get(item.getConversationId());
            if (current != null) {
                if (AgentInboxService.STEER.equals(item.getSubmissionMode())) current.abandonDecision();
                return current.runId;
            }

            try {
                // Resolve transient bodies before claiming: a cache miss has not executed any
                // tool, so the same idempotency key must remain eligible for a full-body retry.
                request = inbox.requestOf(item);
            } catch (AgentInboxService.InlineContentUnavailable e) {
                sseEmitterService.send(conversationId, "error", "{\"code\":\"INLINE_CONTENT_CACHE_MISS\","
                        + "\"retryWithInlineContent\":true,\"message\":\"文档正文缓存已失效，请重新发送文档正文。 / Resend the document text.\"}");
                throw e;
            }
            boolean web = isWebRequest(request);
            synchronized (restartAdmission) {
                if (restartAttempts.containsKey(item.getUserId())) return null;
                if (web && activeWebRuns(item.getUserId()) >= WEB_ACTIVE_RUNS_PER_USER) {
                    // 不拒绝：条目留在 inbox 里 pending，腾出名额后按序起跑（W1 设计 §4.8）
                    webAdmissionQueue.computeIfAbsent(item.getUserId(), k -> new java.util.LinkedHashSet<>()).add(itemId);
                    log.info("Web run limit reached for user {}: queued inbox item {} (conversation {})",
                            item.getUserId(), itemId, conversationId);
                    return null;
                }
                guard = beginRun(item.getConversationId());
                guard.webClient = web;
                guard.userId = item.getUserId();
                guard.originalRequest = request;
                guard.ownAccountBinding = resolveTurnOwnAiBinding(request, item.getUserId());
                guard.inboxItemId = itemId;
                guard.drained = drained;
            }
            claimed = inbox.claim(itemId, guard.runId, emitApplied);
            if (!AgentInboxService.APPLIED.equals(claimed.getState())
                    || !guard.runId.equals(claimed.getRunId())) {
                endRun(guard);
                return claimed.getRunId();
            }

        }
        // Do not hold the inbox monitor while the turn runs. The guard is already visible, so new
        // submissions queue safely, while completion can reacquire the same monitor to drain once.
        try {
            launchTurn(request, claimed.getUserId(), guard);
        } catch (RuntimeException e) {
            inbox.interruptRun(guard.runId);
            endRun(guard);
            throw e;
        }
        return guard.runId;
    }

    private void launchTurn(AiAgentController.AgentChatRequest request, Long userId, RunGuard guard) {
        // Inbox replay after restart does not traverse POST /chat's capability registration.
        if (clientCapabilities != null) {
            clientCapabilities.record(request.getConversationId(), request.getClientCapability(),
                    request.getOfficeHost(), request.getOfficeFamily());
        }
        // 平台通道按用户计费（server 模式多租户）：整轮循环——含其中同步调用的上下文组装、
        // 记忆检索、子 Agent、故障转移换模型——都在这个身份作用域内取 key。
        // 身份作用域必须建在**执行线程**上：提交线程（控制器线程）设了也不跟着走。
        // 本方法体里另有跨线程提交（标题生成），必须各自用 PlatformAiUserScope.wrap 重放。
        // 界面语言同理要建在**执行线程**上：HTTP 线程上 AppLanguageRequestFilter 建的作用域
        // 不跟着池线程走，而 system prompt 选中英文版正是在这条循环里做的（ContextAssembler）。
        // 缺省（桌面端不上送）时 AppLanguageScope 不覆盖任何东西，照旧读全局 app.language。
        guard.userId = userId;
        if (inboxService != null) for (var old : inboxService.restartCheckpoints(userId)) {
            if (guard.conversationId.equals(old.getConversationId())) inboxService.consumeRestartCheckpoint(old.getId());
        }
        guard.originalRequest = request;
        guard.ownAccountBinding = resolveTurnOwnAiBinding(request, userId);
        guard.remoteReadOnly = request.isRemoteReadOnly();
        guard.restartRequested = restartAttempts.containsKey(userId);
        guard.restartAttemptId = restartAttempts.get(userId);
        guard.trialAccountFingerprint = trialTurnMeter == null ? null : trialTurnMeter.accountFingerprint();
        Runnable turn = () -> com.checkba.service.AppLanguageScope.run(request.getAppLanguage(),
                () -> PlatformAiUserScope.run(userId,
                        () -> runInTurn(guard,
                                () -> handleUserMessageInScope(request, userId, guard))));
        java.util.concurrent.Executor executor = this.turnExecutor;
        if (executor == null) {
            turn.run();
            return;
        }
        try {
            executor.execute(turn);
        } catch (RuntimeException e) {
            // 提交失败（有界队列打满走 AbortPolicy）：把刚登记的轮次撤掉再把异常原样抛回控制器
            //（与异步注解时期一致地 500）。不撤销的话会话会永久停在「有活跃轮次」上，
            // 之后的 /cancel 会去掐一个根本不存在的东西。
            endRun(guard);
            throw e;
        }
    }

    private void handleUserMessageInScope(AiAgentController.AgentChatRequest request, Long userId,
                                          RunGuard guard) {
        // Admission can precede actual execution by an arbitrarily long executor wait.
        // Recheck before reading context, saving user text, selecting a model or running tools.
        try {
            if (guard.inboxItemId != null) requireInboxExecutionAccess(guard.conversationId, guard.inboxItemId, userId);
            else requireLiveAssistant(request.getProjectId(), userId);
        } catch (SecurityException | java.util.NoSuchElementException denied) {
            // NoSuchElement：排队等线程时助理被删，这一条连同对话一起没了（dev-board#2588）；不收尾的话会话会一直算「在跑」
            if (guard.inboxItemId != null) inboxService.interruptRun(guard.runId);
            markRunState(guard, AgentRunStateService.RunStatus.ERROR);
            sendRunEvent(guard, "error", denied.getMessage());
            if (guard.inboxItemId != null) inboxService.emitSnapshot(guard.conversationId);
            closeSse(guard);
            endRun(guard);
            return;
        }
        String conversationId = request.getConversationId();
        guard.clientRequestId = request.getClientRequestId();
        String projectId = String.valueOf(request.getProjectId());
        // A model service on this computer can only answer questions; it gets no tools (dev-board#2863)
        AgentMode agentMode = chatModelFactory.ownAccountAskOnly() ? AgentMode.ASK : request.getAgentMode(); // 获取 Agent 模式
        
        // 取消标志、流式缓冲、ASSISTANT 行 ID、SSE 连接代次全在本轮的 RunGuard 上（beginRun 已备好）：
        // 新的一轮不需要——也不允许——去清上一轮的任何东西（那正是并发轮次互相踩的根因）。
        // 埋点轮次上下文先于 mark 建立：终态由 AgentRunStateService.mark 单点合成 ai.turn
        java.util.Map<String, Object> turnAttrs = new java.util.HashMap<>();
        turnAttrs.put("mode", agentMode == null ? null : agentMode.name());
        turnAttrs.put("model", request.getModel());
        // 附件数按真正生效的那条通道数：contextItems 是今天的主路径（桌面端与插件端都发它），
        // 只数 legacy 的 fileIds 会把绝大多数带附件的轮次记成 0——图片直送上线后，
        // 「有多少轮带了附件」正是要看的东西。字段名与口径不变，不涉及埋点白名单。
        turnAttrs.put("attachmentCount", request.getContextItems() != null
                ? request.getContextItems().size()
                : (request.getFileIds() == null ? 0 : request.getFileIds().size()));
        turnAttrs.put("hasPinnedSkill", request.getPinnedSkillId() != null && !request.getPinnedSkillId().isEmpty());
        telemetryTurnTracker.startTurn(conversationId, turnAttrs);
        // 状态登记：循环开跑（会话列表状态点/切回续流判断都依赖它）。
        // 起跑这一次带上 projectId/userId 写进持久化记录——进程被杀后的启动回收靠它归属会话；
        // 同时把上次遗留的 INTERRUPTED 覆盖掉（用户点「继续」走的就是这条路）。
        agentRunStateService.mark(conversationId, AgentRunStateService.RunStatus.RUNNING,
                request.getProjectId(), userId);

        // 首 token 之前这段准备工作全部串在用户的等待里，分段只在 DEBUG 打开时才计（见 TurnTimings）
        TurnTimings timings = TurnTimings.start(log, "prep", conversationId);

        try {
            // 交办运行先认出来（复审 6）：后面任何一步抛的失败（含取模型时的账户 / 余额失败）都要记下原因
            guard.assignmentRun = ConversationIssuanceService.ASSIGNMENT_SCOPE.equals(
                    messageService.conversationScopeOf(conversationId));
            // A message sent while the previous turn still ran does not take back what the user approved in that turn
            if (!guard.drained) revokeOfficialImage(userId, conversationId);
            enterAssistantChat(guard, request.getProjectId(), request);
            // 交办运行的正文直接存成 Word：不要求第一行写覆盖句（重写一轮只会让正文出现两遍，走查 B1）；「共 N 份」的核对照旧
            if (guard.assignmentRun) {
                guard.assignmentMaySchedule = assignmentAsksForSchedule(conversationId);
                guard.fileCoverage.exemptFirstLine();
                FileReadLedger.arm(conversationId);   // 记下这次运行读了哪些文件（引擎写「依据文件」那一行）
            }
            if (request.getActiveContext() != null && request.getActiveContext().getId() != null) {
                try {
                    Long active = Long.parseLong(request.getActiveContext().getId().trim());
                    guard.activeFileId = worksWithFile(active, request.getProjectId(), userId) ? active : null;
                    guard.activeFileName = guard.activeFileId == null ? null
                            : nameForAi(guard.activeFileId, request.getActiveContext().getName());
                } catch (NumberFormatException ignore) { /* 非数字 ID（如临时文件）不做检查点 */ }
            }
            guard.defaultOutputFolderId = com.checkba.service.ai.tools.GeneratedFileLocation.initialParent(
                    projectFileService, request.getProjectId(), guard.activeFileId);
            // 巡检 1203-0430：百炼平台通道不跑决策辅助（PRIVACY.md），开关被旧客户端打开也不建上下文
            if (request.isDecisionAssistEnabled() && toolDecisionPolicy != null && agentMode != AgentMode.ASK
                    && chatModelFactory.decisionAssistAvailable()) {
                // Resolve the real channel once for this run; never promote a local run to cloud later.
                try {
                    guard.decisionContext = new DecisionAssistContext(true, request.getProjectId(), userId,
                            conversationId, request.getModel(),
                            chatModelFactory.resolveTarget(request.getModel(), false).channel());
                    guard.decisionInput = request.getMessage();
                    if (guard.isCancelled() || guard.decisionAttempted) guard.abandonDecision();
                } catch (Exception ignored) {
                    guard.abandonDecision();
                }
            }
            log.info("Agent Loop Started: conv={}, model={}, mode={}, msg={}", conversationId, request.getModel(), agentMode, LogSafe.chars(request.getMessage()));
            
            // 1. 保存用户消息 (Save only user message first; assistant saved after stream completes)
            // displayText 是「发送内容 ≠ 显示内容」通道（契约 D）：content 留给模型（计划审批卡
            // 回喂的修订版全文这类细节必须给全），displayContent 才是用户气泡里那句人话。
            // 缺省 null = 与本通道不存在时完全一致；上下文组装一律只读 content。
            // clientRequestId 是本条 USER 行的回退定位键：主键在这一行执行完才存在，而
            // POST /api/agent/chat 的回执早在控制器线程上就发走了，带不上主键（K1 / 审查 D-02）。
            // 返回的行 id 是附件关联的挂载点（K14 ④）——两件事都要，缺一个就各丢一半。
            // X39：续写上一条中途断开的回答——不落用户行（历史里不出现「继续」这句），
            // 回答追加到同一行；本轮的提示词换成固定的续写指令（含已执行的写操作清单）。
            if (request.isContinueTurn()) {
                request.setMessage(prepareContinuation(guard, projectId, userId, conversationId));
                guard.syntheticMessage = request.getMessage();
            }
            // 上一张确认卡没点、另说了别的：等同取消（dev-board#2588）。回执排在这条用户消息前面，与点「取消」落的是同一句
            String abandoned = abandonPendingCall(conversationId, projectId, userId, request.getMessage(), guard.runId);
            if (abandoned != null && !request.isContinueTurn()) {
                messageService.saveMessage(projectId, userId, conversationId, "ASSISTANT", abandoned);
                // 开着的对话里马上看得到。不走 sendTextDelta：回执已单独落库，不能再混进这一轮的回答与回放
                sendRunEvent(guard, "text_delta", jsonContentEnvelope(abandoned + "\n\n"));
            }
            Long userMessageId = request.isContinueTurn() ? null : messageService.saveMessage(
                projectId, userId, conversationId, "USER", request.getMessage(), request.getDisplayText(),
                request.getClientRequestId()
            );

            // 1.1 首次对话时异步生成对话标题。
            // 只要一个数字就用 count 查（dev-board#729 ⑤）：原先这里 listByConversationId 把整条
            // 会话的全部消息（正文 + executionLog，长会话轻松几十万字符）读出来映射成实体，
            // 只为了 size()<=1 这个判断；紧接着 ContextAssemblerService 还要再全量读一次。
            // 两次都卡在用户等待首 token 的关键路径上。
            timings.mark("saveUserMsg");
            long conversationMessageCount = messageService.countByConversationId(conversationId);
            boolean firstTurn = conversationMessageCount <= 1;
            // 起标题挪到智能路由之后提交（dev-board#2280 复审 1）：auto 模式要按路由出的模型判零留存
            
            // 1.2 Skill 激活（Phase 3B）：手动选择 ∪ 触发词自动命中；一个都不生效时行为与现状一致。
            // ASK 模式下 skill 整体不生效（不传工具、ContextAssembler 也跳过注入），
            // 因此手动选择在 ASK 下不参与——让"面板上亮着 skill、实际什么都没注入"这种
            // 显示与实际不一致的状态压根不出现。
            timings.mark("firstTurnCheck");
            boolean skillsEffective = agentMode != AgentMode.ASK;
            AgentInboxService.Clarification clarification = inboxService == null ? null
                    : inboxService.takeClarification(conversationId, request.getProjectId(), userId, request.getMessage(),
                            request.getActiveContext() == null ? null : request.getActiveContext().getId());
            if (!guard.remoteReadOnly) requireOfficialImageConsent(conversationId, request.getProjectId(), userId, request.getMessage(), agentMode);
            AgentInboxService.PendingCall pendingCall = takePendingCall(conversationId, projectId, userId, request.getMessage());
            // 等跨境同意等过了时间：直接说一句，不再问模型（模型不能替这句话改口）
            if (pendingCall != null && pendingCall.ownAccount() != null && officialImagePermits != null
                    && officialImageDeclined(pendingCall, request.getMessage(), agentMode) == null
                    && officialImagePermits.takeExpiredCard(answeredQuestionId(request.getMessage()))) {
                String notice = OfficialImageConfirmation.consentTimedOutNotice();
                sendTextDelta(guard, notice);
                saveAssistantMessage(guard, projectId, userId, notice);
                markRunState(guard, AgentRunStateService.RunStatus.FINISHED);
                sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "finished"));
                closeSse(guard);
                endRun(guard);
                return;
            }
            skillRouter.activateForTurn(conversationId, guard.runId, request.getMessage(),
                    request.getPinnedSkillId(), skillsEffective ? request.getSkillIds() : null);
            if (clarification != null && skillsEffective) {
                guard.clarificationSkillIds = clarification.skillIds();
                skillRouter.restoreAutomaticSkills(conversationId, guard.runId, guard.clarificationSkillIds);
            }
            // 审查里问了「代表哪一方」，律师没点问题卡、直接打字回答（dev-board#2826）：原来的「只标出问题」仍然算数。
            // 只延续这一条约束，不恢复技能——打的字也可能是另一件事。
            AgentInboxService.Clarification asked = inboxService == null || clarification != null || !skillsEffective ? null
                    : inboxService.openQuestion(conversationId, request.getProjectId(), userId, guard.runId);
            if (asked != null && MarkOnlyRequest.matches(asked.instructions(), null)
                    && (asked.skillIds().contains(CONTRACT_REVIEW_SKILL) || contractReviewActive(guard))) {
                guard.typedReply = request.getMessage();
                guard.clarificationSkillIds = asked.skillIds();
            }
            // 把本轮真正生效的清单告诉前端（自动命中的那枚在面板里会闪一下）。
            // 空列表也发：前端靠它把上一轮的 chip 清掉。
            List<com.checkba.service.ai.skill.SkillRouter.ActiveSkill> effectiveSkills =
                    skillsEffective ? skillRouter.activeSkills(guard.runId) : List.of();
            String reqProjectId = request.getProjectId() != null ? String.valueOf(request.getProjectId()) : null;
            sendSkillUpdate(guard, effectiveSkills, userId, reqProjectId);

            // A clarification does not authorize editing whichever file is open now.
            if (clarification != null && clarification.targetFileId() != null
                    && (request.getActiveContext() == null
                    || !String.valueOf(clarification.targetFileId()).equals(request.getActiveContext().getId()))) {
                String notice = LangText.of("当前编辑器不是原任务文档《" + clarification.targetFileName() + "》；请重新打开原文档后重新发送修订请求。",
                        "The original task document is no longer active. Reopen it and send the review request again.");
                sendTextDelta(guard, notice);
                saveAssistantMessage(guard, projectId, userId, notice);
                markRunState(guard, AgentRunStateService.RunStatus.FINISHED);
                sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "finished"));
                closeSse(guard);
                endRun(guard);
                return;
            }

            // 1.3 事项类型只从带 category 的 skill 记（SkillRouter.recordActivation）；
            // 未命中 skill 不打标签、不另调模型猜（dev-board#2787）
            timings.mark("skills");

            // 1.4 智能模式（auto）零延迟确定性路由（dev-board#1434）：
            // 放在 Skill 激活之后、ContextAssembler 之前——既能利用本轮命中的 Skill（如 contract-review /
            // legal-opinion-review）精准分档，又能在图片多模态装配前把有效模型切换为对应的视觉模型。
            java.util.List<AiAgentController.ContextItem> resolvedContextItems = request.getContextItems() != null
                    ? request.getContextItems()
                    : convertFileIdsToContextItems(request.getFileIds());
            if (guard.assignmentRun && chatModelFactory.requireAssignmentModel(request.getModel())) request.setModel(null);
            AllowedModels.Region networkRegion = AllowedModels.Region.INTERNATIONAL;
            // The router only knows official models. On the user's own account its default model is used instead.
            SmartModelRouter.RouteDecision routeDecision = chatModelFactory.usesOwnAccount()
                    ? ownAccountRoute(request.getModel())
                    : (smartModelRouter != null ? smartModelRouter : new SmartModelRouter()).route(
                            request.getModel(),
                            request.getMessage(),
                            agentMode,
                            resolvedContextItems,
                            request.getActiveContext(),
                            effectiveSkills,
                            networkRegion,
                            // 国际站平台 AI：地区允许时 Claude Opus，否则开放权重模型（dev-board#2989）；境内站与自带 key 不变
                            chatModelFactory.usesProviderCatalog() && !chatModelFactory.isDomesticPlatform());
            if (chatModelFactory.usesProviderCatalog()) {
                boolean imageInput = SmartModelRouter.hasImageInput(resolvedContextItems, request.getActiveContext());
                routeDecision = guard.assignmentRun ? chatModelFactory.adaptPlatformRoute(routeDecision, imageInput, true)
                        : chatModelFactory.adaptPlatformRoute(routeDecision, imageInput);
            }
            String effectiveModelId = routeDecision.effectiveModelId();
            guard.requestedModelId = request.getModel();
            if (staysLocal(guard)) {
                if (localModelCheck == null || !localModelCheck.isLocal(effectiveModelId)) {
                    finishLocalOnly(guard, projectId, userId, null);
                    return;
                }
            }
            if (firstTurn && !guard.assignmentRun) { // Only the user message we just saved
                submitConversationTitle(conversationId, request.getMessage(), effectiveModelId, request.getProjectId());
            }
            if (chatModelFactory.usesProviderCatalog() && agentMode != AgentMode.ASK) {
                chatModelFactory.ensureToolCapableModel(effectiveModelId);
            }
            guard.reasoningEffortOverride = pickedEffort(request, routeDecision);
            // The website no longer offers the picked model: say which one answers instead (dev-board#2286)
            if (!guard.assignmentRun && chatModelFactory.pickReplaced(request.getModel())) {
                sendTextDelta(guard, "> " + com.checkba.service.pack.PackText.get("modelUnavailableSwitch")
                        .replace("{name}", modelName(effectiveModelId)) + "\n\n");
            }
            if (routeDecision.routed()) {
                log.info("[SmartRouter] conv={} routed '{}' -> model={} (tier={}, effort={}, region={})",
                        conversationId, request.getModel(), effectiveModelId,
                        routeDecision.tier(), routeDecision.reasoningEffort(), networkRegion);
                sendModelRouted(guard, routeDecision);
                if (guard.decisionContext != null && !guard.decisionAttempted && !guard.decisionAbandoned) {
                    try {
                        guard.decisionContext = new DecisionAssistContext(true, request.getProjectId(), userId,
                                conversationId, effectiveModelId,
                                chatModelFactory.resolveTarget(effectiveModelId, false).channel());
                    } catch (Exception ignored) {
                        guard.abandonDecision();
                    }
                }
            }

            // 2. Build Context & History Message Stack (Spec v1.8)
            log.info("Assembling full message context for conversation: {}", conversationId);
            // TODO: Get taskListId/planId from session if available
            String taskListId = null; 
            String planId = null;
            
            TurnContextLedger ledger = new TurnContextLedger(guard, userMessageId, effectiveModelId);
            ledger.seed(resolvedContextItems);
            java.util.List<dev.langchain4j.data.message.ChatMessage> messages;
            try {
                messages = boundedAttachmentRead(guard, () -> contextAssemblerService.assemble(
                        conversationId, guard.runId, request.getMessage(), resolvedContextItems,
                        request.getActiveContext(), taskListId, planId, projectId, agentMode,
                        userId, effectiveModelId, ledger), attachmentPreparationTimeout);
            } finally {
                // Retain every original attachment even if preparation times out or is cancelled.
                // X39 continuation has no user row of its own (nothing new attached).
                if (userMessageId != null) ledger.persistTo(userMessageId);
            }
            requireAttachmentTools(ledger, effectiveModelId);
            if (!messages.isEmpty()) {
                int current = messages.size() - 1;
                messages.set(current, withRemoteTurnNote(withAssistantFileNote(messages.get(current), request, guard), guard));
                messages.set(current, withEditStateNote(messages, guard, conversationId));
            }

            timings.mark("assemble", messages.size());
            log.info("Message assembly complete. Total messages: {}", messages.size());
            log.debug("Detailed Message Stack:");
            for (dev.langchain4j.data.message.ChatMessage m : messages) {
                // 绝不能用 m.text()：langchain4j 0.36 里 UserMessage.text() 就是 singleText()，
                // 「文本 + 图片」的多模态消息会直接抛 RuntimeException。而 slf4j 的参数是
                // **提前求值**的，日志级别停在 INFO 也照样执行——图片一上线，本轮就死在
                // assemble 返回之后、generate 之前，被下面的兜底 catch 变成一句
                // 没头没尾的 "Internal Error"，日志里没有任何指向图片的线索。
                log.debug("  - Role: {}, Content length: {}, Images: {}", m.type(),
                        com.checkba.service.ai.context.ChatMessageText.of(m).length(),
                        com.checkba.service.ai.context.ChatMessageText.imageCountOf(m));
            }

            // 3. 获取流式模型
            log.info("Getting streaming model: {}", effectiveModelId);
            StreamingChatLanguageModel model = resolveStreamingModel(effectiveModelId, guard);
            
            timings.mark("model");
            timings.done(log);

            if (model == null) {
                throw new RuntimeException("Could not create streaming model for ID: " + effectiveModelId);
            }

            // 4. Start Loop
            log.info("Starting runLoop for conversation: {}, mode: {}", conversationId, agentMode);
            // Track tool executions for history persistence
            StringBuilder executionLog = new StringBuilder(guard.continuationPrefix == null ? "" : guard.continuationPrefix);
            // 记录活跃文档 ID（修改前自动检查点的目标）；每轮一个独立检查点
            // 回答确认卡（「恢复文档快照」等）是同一轮的继续，不是新的一轮：先清掉快照，重放的恢复就无物可恢复
            // （dev-board#2531：点「执行」后报「文档快照恢复失败」）
            // 远程一轮不碰文件：电脑上那一轮留下的快照还要能撤销（dev-board#1918）
            if (!guard.remoteReadOnly && (pendingCall == null || !RESTORE_CHECKPOINT_TOOL.equals(pendingCall.tool()))) {
                documentCheckpointService.clearForNewRun(conversationId);
            }
            // 本轮的整段插入去重闸也一并重置（dev-board#464）——闸只在一轮内有效
            editorBridgeService.clearForNewRun(conversationId);
            // dev-board#1097：本轮最初的用户指令（门控）与最初绑定的活跃文档（核验目标）
            if (clarification != null) guard.opinionInstructions.addAll(clarification.instructions());
            if (guard.typedReply != null) guard.opinionInstructions.addAll(asked.instructions());
            guard.opinionInstructions.add(request.getMessage());
            guard.opinionTargetFileId = clarification == null ? guard.activeFileId : clarification.targetFileId();
            guard.opinionTargetFileName = clarification == null ? guard.activeFileName : clarification.targetFileName();
            if (harnessEvolutionService != null && !guard.remoteReadOnly) {
                guard.pendingRollbackSignal = harnessEvolutionService
                        .consumePendingRollback(conversationId)
                        .orElse(null);
            }
            // 工具可见性按活跃文档类型收窄（dev-board#729 ①）：本轮只算这一次，
            // 之后每轮递归都沿用，保证同一轮工具集不变
            guard.activeDocKind = initialDocKind(request.getActiveContext());
            guard.noFileEntrySet = (request.getActiveContext() == null || request.getActiveContext().getId() == null
                    || request.getActiveContext().getId().isEmpty())
                    && isLowaSession(conversationId);
            if (guard.activeDocKind != null) {
                log.info("[ToolVisibility] conv={} 活跃文档类型={}，本轮按该类型裁剪 doc_/sheet_/slide_ 工具集",
                        conversationId, guard.activeDocKind);
            }
            // 活跃文档类目裁剪与渐进披露（dev-board#1064）：起跑时一次算定要不要按类目裁，并把本轮
            // 用户输入的关键词与生效 skill 的白名单涉及的类目预先放回（写进同一份展开集，只增不减）。
            guard.userMessage = request.getMessage();
            guard.previousAnswer = lastAssistantText(messages);
            guard.asksToKeep = asksToKeep(guard, request.getProjectId());
            rememberKeptLines(guard, request.getProjectId(), userId);
            if (guard.asksToKeep && request.isContinueTurn()) {
                guard.keepBefore = messageService.listByConversationIdPage(conversationId, null, 6).stream()
                        .filter(m -> "USER".equals(m.getRole())).reduce((a, b) -> b).map(com.checkba.model.entity.ProjectAiMessage::getContent).orElse(null);
            }
            if (keepAsk != null) keepAsk.turnStarted(conversationId);
            guard.lawSourceFirstAllowed = LawSourceDownPolicy.allowsSourceFirst(messages, conversationMessageCount);
            guard.hasAttachments = request.getContextItems() != null
                    ? !request.getContextItems().isEmpty()
                    : request.getFileIds() != null && !request.getFileIds().isEmpty();
            // 律师的话、随它带进来的附件与打开着的文档里写着的数，都算有出处（dev-board#2810）；「你记住的事」不算，到点运行也一样
            for (dev.langchain4j.data.message.ChatMessage m : messages) {
                if (m instanceof dev.langchain4j.data.message.UserMessage u) u.contents().forEach(c -> {
                    if (c instanceof dev.langchain4j.data.message.TextContent t) {
                        String said = ContextAssemblerService.PROJECT_FILES_BLOCK.matcher(t.text()).replaceAll("");
                        FileReadLedger.noteGiven(conversationId, said);
                        noteUserLegal(conversationId, said, request.getMessage());
                    }
                });
                else if (m instanceof dev.langchain4j.data.message.SystemMessage s) noteInlinedFiles(conversationId, s.text());
                else if (m instanceof dev.langchain4j.data.message.AiMessage a) FileReadLedger.noteEarlierLookups(conversationId, a.text());
            }
            if (!guard.assignmentRun) {
                FileReadLedger.openChat(conversationId, firstTurn);
                guard.dateSources.settleBodies(conversationId, guard.activeFileId);
            }
            prepareToolCategoryPutBack(guard, request.getMessage(), agentMode, messages);
            // 运行期不可用的工具也在同一处算定（dev-board#750）：账户没连时那些工具每次都只会回
            // 一句「尚未连接 本产品 账户」，而模型会为此白花一整轮（3~5 秒）
            guard.unusableTools = toolRegistry.unusableToolNames();
            if (guard.unusableTools != null
                    && guard.unusableTools.containsAll(com.checkba.service.ai.tools.LegalTools.pkulawToolNames())) {
                guard.lawSource.noteToolsNotOfferedNotSignedIn();
            }
            if (guard.assignmentRun) {
                java.util.Set<String> hidden = new java.util.HashSet<>(guard.unusableTools);
                hidden.addAll(com.checkba.service.ai.tools.AssignmentTools.hiddenInScope(ConversationIssuanceService.ASSIGNMENT_SCOPE));
                guard.unusableTools = hidden;
            } else if (guard.remoteReadOnly || assignmentTools != null && !assignmentTools.offeredIn(
                    request.getProjectId(), userId, conversationId)) {
                // 随手工作区、散件工作区、客户视角、Office / WPS 任务窗格里没有「交办」入口（复审 5 / 17）：不下发
                java.util.Set<String> hidden = new java.util.HashSet<>(guard.unusableTools);
                hidden.add(com.checkba.service.ai.tools.AssignmentTools.TOOL);
                guard.unusableTools = hidden;
            }
            guard.assignmentOffered = !guard.assignmentRun && assignmentTools != null
                    && !guard.unusableTools.contains(com.checkba.service.ai.tools.AssignmentTools.TOOL)
                    && toolRegistry.hasTool(com.checkba.service.ai.tools.AssignmentTools.TOOL);
            // 上一张确认卡刚因这句话作废的，已有一句「已取消」的回执，不再补
            if (guard.assignmentOffered && agentMode == AgentMode.AGENT && abandoned == null) {
                guard.standingUnclear = com.checkba.service.assignment.StandingRequest.unclearNotice(request.getMessage());
            }
            // 交办提示（走查 W1）：只在普通 AGENT 模式、交办工具在场、律师自己打的短句像交办时，第一轮贴一条只给模型看的提示
            if (guard.assignmentOffered && agentMode == AgentMode.AGENT
                    && com.checkba.service.assignment.StandingRequest.matchesTypedMessage(request.getMessage())) {
                guard.standingNote = dev.langchain4j.data.message.UserMessage.from(standingRequestNote()
                        + (guard.assistantChat ? assistantStandingRequestNote() : "")
                        + com.checkba.service.assignment.StandingRequest.unsupportedNote(request.getMessage()));
                messages.add(guard.standingNote);
                String schedule = com.checkba.service.assignment.StandingRequest.scheduleNote(request.getMessage());
                if (!schedule.isEmpty()) messages.add(guard.standingSchedule = dev.langchain4j.data.message.UserMessage.from(schedule));
                guard.standingHinted = true;
            }
            if (!guard.unusableTools.isEmpty()) {
                log.info("[ToolVisibility] conv={} 本轮不下发 {} 个当前用不了的工具：{}",
                        conversationId, guard.unusableTools.size(), guard.unusableTools);
            }
            AskUserQuestion priceAgain = priceAgain(guard, pendingCall, request.getMessage(), projectId, userId);
            if (priceAgain != null) {
                stopForAskUser(guard, projectId, userId, executionLog.toString(), priceAgain);
                return;
            }
            String replayNote = replayPendingCall(guard, pendingCall, request.getMessage(), projectId, conversationId,
                    userId, effectiveModelId, agentMode, executionLog);
            if (replayNote != null) messages.add(dev.langchain4j.data.message.UserMessage.from(replayNote));
            saveAskedMemory(guard, messages, request.getMessage(), request.getDisplayText(), Long.valueOf(projectId), userId, executionLog);
            if (!request.isContinueTurn()) leadWithNotSaved(guard, messages);
            // 这张卡问的是电脑上那份文档，远程一轮既不出也不替它作答
            AskUserQuestion untracked = guard.remoteReadOnly ? null : editorBridgeService.takeUntrackedQuestion(conversationId);
            if (untracked != null) {
                stopForAskUser(guard, projectId, userId, executionLog.toString(), untracked);
                return;
            }
            String untrackedNote = guard.remoteReadOnly ? null : editorBridgeService.applyUntrackedAnswer(conversationId, request.getMessage());
            if (untrackedNote != null) messages.add(dev.langchain4j.data.message.UserMessage.from(untrackedNote));
            // 技能指引默认要修订，工具又已经摘掉：说清楚这一轮怎么交付，并让律师知道怎么要修改（dev-board#2826）
            if (markOnlyReview(guard)) messages.add(dev.langchain4j.data.message.UserMessage.from(LangText.of(MARK_ONLY_NOTE_ZH, MARK_ONLY_NOTE_EN)));
            runLoop(model, messages, conversationId, projectId, userId, effectiveModelId, 0, executionLog, agentMode, guard);

        } catch (AttachmentsRequireTools e) {
            attachmentToolsRequired(guard, projectId, userId, null);
        } catch (java.util.concurrent.CancellationException e) {
            handleCancellation(guard, projectId, userId, new StringBuilder());
        } catch (BoundedAttachmentRead.Unavailable e) {
            attachmentReadFailed(guard, projectId, userId, null, e);
        } catch (com.checkba.service.account.AccountException e) {
            // 账户/额度类失败不是「内部错误」，而是用户可自行处理的状态
            // （如「请先在官网账户页分配 AI 额度」）。原样透出中文文案，不加英文前缀，
            // 也不打 ERROR 级日志——这条路径在未分配额度时每发一条消息都会走到
            noteAssignmentFailure(guard, assignmentAccountKey(e));
            try {
                log.info("平台通道不可用 [{}]，会话 {}: {}", e.getKind(), conversationId, LogSafe.why(e));
                markRunState(guard, AgentRunStateService.RunStatus.ERROR);
                sendRunEvent(guard, "error", accountErrorPayload(e));
                // 用户消息在本方法开头已落库：这里不补一条 ASSISTANT，刷新页面后这一轮就只剩用户
                // 自己的问题，看起来像 AI 完全没回应。落的正是推给用户的那句文案（不加前缀）。
                // 续写失败时保留已写的那半段，提示接在后面（审查 2317-r2 #2）
                saveNoticeQuietly(guard, projectId, userId, java.util.Objects.toString(guard.continuationPrefix, ""), e.getMessage());
            } finally {
                closeSse(guard);
                endRun(guard);
            }
        } catch (Throwable e) {
            try {
                log.error("Agent Loop Error for conversation: " + conversationId, LogSafe.trace(e));
                String notice = AiFailureNotices.keyFor(null, e, guard.websiteGateway);
                noteAssignmentFailure(guard, notice);
                markRunState(guard, AgentRunStateService.RunStatus.ERROR);
                com.checkba.service.ai.own.OwnAiException own = LlmErrorClassifier.findOwnAi(e);
                sendRunEvent(guard, "error", (own != null ? "Stream Error: " + own.taggedMessage()
                        : "Internal Error: " + e.getMessage()) + AiFailureNotices.tag(notice));
                // 同上：历史里必须留下这一轮出过错的痕迹，且与用户当场看到的是同一句
                saveNoticeQuietly(guard, projectId, userId, java.util.Objects.toString(guard.continuationPrefix, ""),
                        AiFailureNotices.text(notice));
            } finally {
                closeSse(guard);
                endRun(guard);
            }
        }
    }

    private void runLoop(StreamingChatLanguageModel model,
                         java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                         String conversationId, String projectId, Long userId, String modelId, int depth,
                         StringBuilder executionLog, AgentMode agentMode, RunGuard guard) {
        // Bind gateway status to the connection used to send this round (dev-board#3172), never re-querying on error.
        guard.websiteGateway = ChatModelFactory.isWebsiteGateway(model)
                || (!(model instanceof OpenRouterStreamingChatModel)
                        && !(model instanceof dev.langchain4j.model.ollama.OllamaStreamingChatModel)
                        && !(model instanceof MockChatModel)
                        && (chatModelFactory.isDomesticPlatform() || chatModelFactory.usesWebsiteGateway()));

        // 检查是否被取消
        if (guard.isCancelled()) {
            log.info("Conversation {} was cancelled, stopping loop at depth {}", conversationId, depth);
            handleCancellation(guard, projectId, userId, executionLog);
            return;
        }
        // 用户暂停：这里是安全边界——上一批工具都已执行完、结果已入栈并增量落库，下一次模型调用还没发
        if (guard.pauseRequested.get()) {
            log.info("Conversation {} paused by the user at depth {}", conversationId, depth);
            pauseForUser(guard, projectId, userId, executionLog);
            return;
        }

        if (suspendForRestart(messages, projectId, userId, modelId, depth, executionLog, agentMode, guard)) return;
        // The region answer changed during the turn (dev-board#2989): go on with the old default, under its own name
        String regional;
        try {
            regional = chatModelFactory.regionReplacement(modelId, com.checkba.service.ai.context.ChatMessageText.containsImage(messages));
        } catch (ChatModelFactory.RegionNotAllowedException e) {
            handleStreamErrorTerminal(guard, projectId, userId, e, LlmErrorClassifier.Kind.REGION_BLOCKED, executionLog);
            return;
        }
        if (regional != null) {
            guard.triedModels.add(modelId.toLowerCase(java.util.Locale.ROOT));
            if (switchToFailoverModel(regional, LlmErrorClassifier.Kind.REGION_BLOCKED, null, messages, conversationId, projectId,
                    userId, modelId, depth, executionLog, agentMode, guard)) return;
        }
        if (isCurrentRun(guard)) agentRunStateService.noteTurnModel(conversationId, modelId);

        // Productive work has no fixed turn count. Cancellation, bounded request retries, context
        // compaction and the observation-aware no-progress detector remain the terminating guards.

        // A steer received after the preceding boundary is inserted before this model call.
        try {
            applyPendingSteering(guard, messages, projectId, userId, modelId, agentMode, executionLog);
        } catch (AttachmentsRequireTools e) {
            attachmentToolsRequired(guard, projectId, userId, executionLog);
            return;
        } catch (java.util.concurrent.CancellationException e) {
            handleCancellation(guard, projectId, userId, executionLog);
            return;
        } catch (BoundedAttachmentRead.Unavailable e) {
            attachmentReadFailed(guard, projectId, userId, executionLog, e);
            return;
        }
        
        // 设置当前会话 ID 到 EditorBridgeService，以便文档编辑工具可以发送 SSE 事件
        editorBridgeService.setCurrentConversationId(conversationId);

        // dev-board#2413: after a streamed body, a model that keeps re-reading and re-editing for many rounds narrates and
        // burns budget (A-2255 zh-2: 15 rounds). Past the cap the next round is the tool-free summary round.
        if (!guard.documentSummaryOnly && guard.streamBodyWritten && depth > 0
                && ++guard.roundsAfterStreamBody > POST_STREAM_TOOL_ROUND_CAP && isCurrentRun(guard)) {
            log.info("[PostWriteCap] conv={} {} tool rounds after the streamed body: summary round now",
                    conversationId, guard.roundsAfterStreamBody - 1);
            guard.documentSummaryOnly = true;
            messages.add(dev.langchain4j.data.message.UserMessage.from(summaryReminder(true)));
        }
        final boolean summaryOnly = guard.documentSummaryOnly;
        refreshDateFilesNote(guard, messages, conversationId);
        AgentStreamHandler handler = new AgentStreamHandler(
            sseEmitterService,
            conversationId,
            tokenUsageService,
            projectId,
            userId,
            modelId,
            guard.connectionEpoch,
            // 流式增量的轮次闸（dev-board#533）：本轮被新一轮取代之后，
            // text_delta / reasoning_delta / bubble_start 一律不再打到 emitter 上——
            // 一个会话只有一条流，旧轮次的 token 发出去就是混进新一轮的气泡里。
            // 旧轮次自己照常跑到终态、照常落自己的库，只是对 SSE 静默。
            () -> isCurrentRun(guard) && !summaryOnly
        );
        

        // 取消闸（计划 K4 ②）：okhttp 的 cancel 不是瞬时的，在途那一段响应体已经在本机缓冲里，
        // 取消之后 onNext 还会被回调几次。闸不加在 handler 上的话，这几段会继续打进用户的气泡、
        // 继续进恢复快照、继续往文档里流式写——用户点了停止，画面却还在动。
        handler.setCancellationCheck(guard::isCancelled);
        // 日期旁边的星期（dev-board#2662）：流出去的与下面 onComplete 里的正文用同一份材料、同一套判断。往文档里写正文的那一轮不碰
        final WeekdayFix.Sources weekdaySources = editorBridgeService.isStreamingMode(conversationId) ? null
                : new WeekdayFix.Sources(messages);
        handler.setWeekdays(weekdaySources);
        // Q24：平台通道请求带本轮计费标记；runId 随 token_usage 给前端，用来查这一轮的实扣金额
        handler.setRunId(guard.runId);
        if (installIdentity != null) handler.setTurnTag(installIdentity.turnTag(conversationId, guard.runId));
        handler.setPromptSession(PromptCacheSessions.of(conversationId));

        handler.setKeptForms(guard.keptForms());

        // 实时更新当前生成的内容 (用于断线重连恢复)
        // C34：正文在流式途中按节流写回答行，后端被杀时已显示的正文不丢
        // 换过模型之后，写出回答的是现在这个（triedModels 随重启检查点保存，重启后照样认得）
        final String backupName = guard.triedModels.isEmpty() ? null : modelName(modelId);
        if (!summaryOnly) handler.setOnToken(token -> {
            if (backupName != null) guard.answeredModel = backupName;
            guard.appendStream(token);
            persistPartialIfDue(guard, projectId, userId, executionLog);
        });
        // 思考增量同样进恢复日志，并随消息落库（dev-board#1060）；每次调模型另起一块思考
        guard.trace.beginModelRound(executionLog);
        handler.setOnReasoning(guard::appendReasoning);

        // 编辑器实时流式写入拦截（单名 doc_stream_data；旧名 wps_stream_data 的双发已随
        // dev-board#816 摘除——每个 token 都推两遍，其中一半注定被前端的 latch 扔掉）
        handler.setOnEditorStream(token -> {
            // 同上：编辑器实时流也是会话级的一条通道（doc_stream_data
            // 与 noteStreamContent 的「确实写过正文」标记都按 conversationId 寻址）。
            // 被取代的旧轮次继续往里写，正文会插进新一轮正在写的那份文档。
            if (!isCurrentRun(guard)) return;
            if (editorBridgeService.isStreamingMode(conversationId)) {
                // 记一笔「确实送出过正文」（dev-board#465）：模型把正文包进 <artifact>/<process>
                // 等标签时 AgentStreamHandler 会整段吞掉，这里只剩标签之间漏出的空白——
                // 收尾时据此判定「一个字都没进文档」并如实报错，而不是静默 finished
                editorBridgeService.noteStreamContent(conversationId, token);
                // 载荷必须是**自己序列化好的字符串**：SseEmitterService.send 里是 String.valueOf(data)，
                // 裸 Map 出来的是 Java 的 toString（{content=正文}）而不是 JSON，前端 JSON.parse
                // 当场抛错、被 catch 吞成一行 console.error——流式写入的正文一个字都到不了编辑器，
                // 气泡上却还挂着「正在向文档流式写入内容…」（#663 引入的回归，契约测试
                // SseEventPayloadJsonContractTest 守着不让第三处再犯）。信封转义交给 Jackson。
                sseEmitterService.send(conversationId, "doc_stream_data", jsonContentEnvelope(token));
            }
        });
        
        // Callback for Loop
        // 平台通道身份必须在回调线程里重建：流式回调跑在 HTTP 客户端的线程上，
        // handleUserMessage 在 taskExecutor 线程建立的 PlatformAiUserScope 不跟着走。
        // 本回调里同步做的这些事都要取 per-user 平台密钥：工具分发、自动 compaction（摘要模型）、
        // 递归下一轮 generate、故障转移换模型——缺身份会被 PlatformAiChannel 判成
        // 「本次 AI 调用未携带用户身份」，在编排器这层看起来就是「平台通道不可用」整轮终止。
        // 当来自 OkHttp 回调线程且 turnExecutor 已注入时，立刻切到 turnExecutor 执行（dev-board#1270 [A-1]），
        // 释放 OkHttp Dispatcher 的 maxRequestsPerHost 并发槽位，避免阻塞型工具（编辑器桥最长 180s、
        // dispatch_subtask 630s）与多轮递归长期占死全局 LLM 并发槽。
        handler.setOnComplete(response -> dispatchContinuation(() -> PlatformAiUserScope.run(userId,
                () -> runInTurn(guard, () -> {
          try {
            if (backupName != null && response != null && response.content() != null
                    && response.content().text() != null && !response.content().text().isBlank()) guard.answeredModel = backupName;
            // 埋点 ai.turn 的 promptTokensFirstRound（dev-board#729 ⑥）：首轮 prompt 有多大，
            // 是判断「工具 schema / 固定前缀是否过肥」的唯一在线证据（本机实测约 5 万，其中 2/3 是工具）。
            // 只记第一轮：后续轮次还叠着工具结果，混在一起就看不出前缀本身的体量了。
            if (!guard.promptTokensRecorded && isCurrentRun(guard)
                    && response != null && response.tokenUsage() != null
                    && response.tokenUsage().inputTokenCount() != null) {
                guard.promptTokensRecorded = true;
                telemetryTurnTracker.notePromptTokens(conversationId, response.tokenUsage().inputTokenCount());
            }
            // 重试/溢出预算的清零不在此处——必须等空响应判定之后（见下）：空响应也会走到
            // onComplete，在判定前清零会让它每次都从第 1 次重试起步，变成无限重试循环。
            // Unconditionally turn off streaming mode when generation ends
            boolean wasStreaming = editorBridgeService.isStreamingMode(conversationId);
            // 读要在 setStreamingMode(false) 之前：关闭流式不清这个标记，但顺序摆错了容易被后来人改坏
            boolean streamWrote = editorBridgeService.hasStreamedContent(conversationId);
            editorBridgeService.setStreamingMode(conversationId, false);
            // 流式轮一个字正文都没进文档（dev-board#2238）：第一次悄悄重来一轮（文档保持流式、
            // 不发 doc_stream_end，用户面前没有失败提示）；第二次是真错误，结束本轮——
            // 不再放模型改用插入/重写类工具即兴补救（那一路写出过一份夹着 30 个空段的副本）。
            boolean emptyStream = wasStreaming && !streamWrote;
            if (wasStreaming && streamWrote) { guard.emptyStreamRetried = false; guard.streamBodyWritten = true; }
            boolean retryEmptyStream = emptyStream && !guard.emptyStreamRetried && !guard.isCancelled();
            // 通知前端流式写入结束：消费端冲掉缓冲后命令 worker 收尾
            //（写掉未换行的尾行/未闭合的尾表并复位 markdown 转换状态机）
            // wrote=false 表示这一轮一个字的正文都没送出去（dev-board#465），前端据此
            // 把「正在向文档流式写入内容…」换成明确的失败提示，而不是永远停在占位符上
            if (wasStreaming) {
                if (!streamWrote) {
                    log.warn("Streaming round for {} produced no document text (model likely wrapped the body "
                            + "in a hidden protocol tag or never emitted it){}", conversationId,
                            retryEmptyStream ? "; retrying the round once" : "");
                }
                if (!retryEmptyStream) {
                    sendRunEvent(guard, "doc_stream_end", streamEndPayload(guard, streamWrote));
                }
            }

            // 检查是否被取消
            if (guard.isCancelled()) {
                log.info("Conversation {} was cancelled during streaming", conversationId);
                handleCancellation(guard, projectId, userId, executionLog);
                return;
            }
            
            // 确保在回调线程中也能访问 conversationId（解决 ThreadLocal 线程隔离问题）
            editorBridgeService.setCurrentConversationId(conversationId);

            if (retryEmptyStream) {
                // 这一轮的回复（多半是又一次 doc_start_stream，或把正文包进了隐藏标签）不入栈、不执行
                guard.emptyStreamRetried = true;
                editorBridgeService.setStreamingMode(conversationId, true);
                messages.add(dev.langchain4j.data.message.UserMessage.from(LangText.of(
                        "[系统提醒] 刚才这一轮没有任何正文写进文档，文档仍是空的，流式写入仍然开着。"
                                + "现在直接输出文书正文（严格 Markdown），不要调用任何工具，不要把正文放进任何标签。",
                        "[System reminder] Nothing from the last round reached the document; it is still empty and "
                                + "streaming is still on. Output the document body now as strict Markdown: no tool calls, "
                                + "and do not put the body inside any tag.")));
                continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                        depth + 1, executionLog, agentMode, guard);
                return;
            }
            if (emptyStream && !guard.isCancelled()) {
                log.warn("Streaming round for {} produced no document text twice; ending the turn", conversationId);
                handleStreamErrorTerminal(guard, projectId, userId,
                        new IllegalStateException(LangText.of(
                                "内容没能写进文档：模型连续两次没有输出正文。文档没有被改动，请重发这条消息。",
                                "The content could not be written into the document: the model produced no body text "
                                        + "twice. The document was not changed; please send the message again.")),
                        null, executionLog);
                return;
            }

            // 从这里起都用改过星期的这一份：落库、交办草稿与摘要、之后给模型看的历史，与屏幕上的一致
            dev.langchain4j.data.message.AiMessage aiMessage = WeekdayFix.fix(response.content(), weekdaySources);
            dropDateFilesNote(guard, messages);
            // 交办提示（dev-board#2509 走查 W1）只陪第一轮：这一轮有了回应就从消息栈里拿掉；空回应重试仍算第一轮，提示留着。
            // 读出的频率与时间（standingSchedule）另是一条，留到回合结束；出确认卡时回合当场结束，不会带进下一次请求。
            // 不追加任何跟进轮——模型没理会提示时律师得到的就是普通回答，可以再说一次（复审 8 R8-1）
            if (guard.standingNote != null && !isEmptyResponse(aiMessage, handler.hasStreamedTokens())) {
                messages.remove(guard.standingNote);
                guard.standingNote = null;
            }
            if (summaryOnly) {
                // Buffer this round until validated: neither native nor XML tool hallucinations
                // may execute or appear as actionable cards during a chat-only report.
                if (applyPendingSteering(guard, messages, projectId, userId, modelId, agentMode, executionLog)) {
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
                // 汇报轮只回了一个工具调用（原生，或 DeepSeek DSML 改写成的 <tool_code>）：工具不会执行，
                // 再给一次不带工具、只要汇报的机会；第二次仍是调用才落「未能生成完整的修改说明」（dev-board#2229）。
                if (!guard.languageRewrite && !guard.documentSummaryRetried && isToolCallOnlySummary(aiMessage)) {
                    guard.documentSummaryRetried = true;
                    log.info("[SummaryRetry] conv={} summary-only round answered with a tool call; retrying once without tools",
                            conversationId);
                    messages.add(dev.langchain4j.data.message.UserMessage.from(LangText.of(
                            "[系统提醒] 这一轮不能调用任何工具，刚才的工具调用没有执行。请直接用 <final> 写给用户的书面汇报：本次调整、原因与尚未验证的事项。",
                            "[System reminder] No tools can be called in this round; the tool call you just made was not executed. Reply directly with <final>: the written report to the user covering the changes, reasons and anything unverified.")));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
                if (guard.languageRewrite) {
                    // dev-board#2435: the rewritten note, as the model wrote it; nothing at all if it gave none (the
                    // original note is already in the answer, so no fallback text)
                    String note = isToolCallOnlySummary(aiMessage) ? "" : userVisibleText(aiMessage.text());
                    if (!note.isBlank()) sendTextDelta(guard, "\n\n" + note);
                    aiMessage = dev.langchain4j.data.message.AiMessage.from("<final>" + note + "</final>");
                } else {
                String summary = documentSummaryReply(aiMessage, response.finishReason(), guard,
                        () -> awaitSummarySave(guard));
                EditorBridgeService.StreamWrite unwritten = untoldStreamWrite(guard);
                if (unwritten != null) {   // 步骤进执行日志，不拼进 summary：后面还会按标签解析它
                    String step = streamWriteStep(unwritten);
                    appendBoundedExecutionLog(executionLog, step);
                    sendTextDelta(guard, step);
                }
                summary = withStreamWriteProblem(summary, unwritten);
                sendTextDelta(guard, summary);
                aiMessage = dev.langchain4j.data.message.AiMessage.from(summary);
                }
            }

            // 空响应当瞬时错误重试，不当正常收尾（对标 dsh EMPTY_RESPONSE 教训）：
            // 上游偶发「正常终止 + 零内容零工具调用」，落到默认收尾会静默 FINISHED——
            // 用户面前一片空白、没有错误提示、没有任何重试入口，循环也无从接续。
            // 零 token 流出保证重放不会给用户看重复内容；空的 AiMessage 不入栈
            //（空 assistant 轮次发回服务商是另一类 400 的成因）。
            if (isEmptyResponse(aiMessage, handler.hasStreamedTokens())) {
                handleEmptyResponse(model, messages, conversationId, projectId, userId, modelId,
                        depth, executionLog, agentMode, guard);
                return;
            }

            // 原生调用一个不存在的 `final` 工具当「我答完了」（O11：DeepSeek V4 Pro 在 PPT 任务里
            // 反复发 final()，每次收到「未知工具」再发，直到轮数耗尽、改动也没做完）。
            // 只有本轮全是 final 且注册表里确实没有这个工具时才按收尾处理，正文照常保留。
            boolean pseudoFinal = isPseudoFinalCall(aiMessage) && toolRegistry.resolve("final").isEmpty();
            if (pseudoFinal) {
                log.info("Native pseudo-tool 'final' treated as end of turn for {}", conversationId);
                String text = aiMessage.text() == null ? "" : aiMessage.text();
                if (text.isBlank()) {
                    // D34（robustness-20 r14）：模型把整段答复放进 final({"answer": …}) 的参数、正文为空。
                    // 旧逻辑只留 text()，用户看到「工具失败」之后什么都没有，轮次却记成 FINISHED。
                    // 参数里有话就当正文发出去；参数里也没有，按空响应重试（不能静默收尾）。
                    // 参数里也没有：上一步工具失败了，就补一轮「请回复用户」的提醒（每轮一次，同「记住」提醒的做法）——
                    // 用户此刻只看到一条失败，没有任何交代。不走空响应重试：那条会对用户说「模型返回了空响应」，并不属实。
                    // 上一步成功（O12：改完幻灯片发空 final）照旧收尾，改动本身就是结果。
                    String answer = WeekdayFix.fix(pseudoFinalAnswer(aiMessage), weekdaySources);
                    if (answer.isBlank() && guard.lastToolFailed && !guard.finalNudged) {
                        guard.finalNudged = true;
                        log.warn("Blank pseudo-final right after a failed tool in {}, asking for a reply once", conversationId);
                        messages.add(dev.langchain4j.data.message.UserMessage.from(LangText.of(
                                "【系统提醒】你还没有回复用户。请根据上面已经拿到的结果直接回答：说明完成了什么、哪一步没成功以及原因（用通俗的话，不要引用技术报错），需要用户做什么。",
                                "[System reminder] You have not replied to the user yet. Answer now from the results above: what was done, which step did not succeed and why (in plain words, no technical error text), and what the user needs to do.")));
                        continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                                depth + 1, executionLog, agentMode, guard);
                        return;
                    }
                    if (!answer.isBlank()) {
                        sendTextDelta(guard, answer);
                        text = answer;
                    }
                }
                aiMessage = dev.langchain4j.data.message.AiMessage.from(text);
            }

            // 本轮真正成功完成（有内容或有工具调用）：清零瞬时错误重试预算与溢出压缩预算
            //（额度按轮计，不跨轮累积；溢出预算跨轮清零对标 dsh——长任务里
            // 「涨到溢出→压缩→继续跑→再涨到溢出」是合法路径）
            guard.llmRetries = 0;
            guard.overflowCompactions = 0;
            guard.emptyAnswerRoundPending = false;
            if (guard.assignmentRun) {
                guard.assignmentRoundsDone++;
                if (guard.assignmentDrafting) {
                    // 写稿那一轮（走查 guard3 / 复审 18 R18-1）：回来的只有工具调用（原生的，或写在正文里给文字协议解析的）、
                    // 或没有正文，都不是草稿：不执行任何工具、不进消息栈，带一句「读取已结束、现在就写」重发，最多两次，
                    // 每次重发前过第二级（见 assignmentRoundStopped）。用完了仍没有正文，按「草稿没有写成」失败
                    String draft = aiMessage == null || aiMessage.text() == null ? "" : aiMessage.text();
                    boolean toolCall = aiMessage != null && aiMessage.hasToolExecutionRequests()
                            || xmlToolCallParser.containsToolCall(XmlToolCallParser.normalizeLeakedClosers(draft));
                    // 按会存成文件的正文判（复审 19 F19-1）：空的正文块、只有思考块、空代码块都不算写出
                    if (toolCall || !com.checkba.service.assignment.AssignmentPrompt.hasDocumentText(draft)) {
                        if (guard.assignmentDraftResends < ASSIGNMENT_DRAFT_RESENDS) {
                            guard.assignmentDraftResends++;
                            log.info("[Assignment] conv={} drafting round gave no draft text (tool call: {}); resend {}/{}",
                                    conversationId, toolCall, guard.assignmentDraftResends, ASSIGNMENT_DRAFT_RESENDS);
                            messages.add(dev.langchain4j.data.message.UserMessage.from(
                                    com.checkba.service.assignment.AssignmentTexts.writeDraftNow()));
                            continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                                    depth + 1, executionLog, agentMode, guard);
                            return;
                        }
                        guard.assignmentDraftDone = true;
                        finishAssignmentDraft(guard, projectId, userId, executionLog);   // 没有正文：失败，不存文件
                        return;
                    }
                    // 写稿那一轮在这里才算完成（空响应已在上面重试过，复审 18 R18-1）；这一轮的正文就是存稿的依据
                    guard.assignmentDraftDone = true;
                    if (guard.conversationId != null) assignmentFinalAnswers.put(guard.conversationId, draft);
                }
            }

            // LENGTH 截断轮的工具调用一律不执行（对标 dsh：max-tokens 时丢弃 tool-call 块）：
            // 参数被砍半后 JSON 解析失败还好（已有回喂纠正），恰好仍可解析才最危险——
            // 半篇正文的 write_file 会直接覆盖掉用户的文件。带截断 tool_calls 的 AiMessage
            // 也不入栈：不执行又入栈会让 OpenAI 兼容通道以「tool_calls 无配对结果」400。
            if (!summaryOnly && isTruncatedToolCallRound(response.finishReason(), aiMessage)) {
                if (guard.malformedToolRounds < 2) {
                    guard.malformedToolRounds++;
                    log.warn("LENGTH-truncated native tool calls for {} (correction round {}), asking model to re-emit",
                            conversationId, guard.malformedToolRounds);
                    StringBuilder truncatedNames = new StringBuilder();
                    aiMessage.toolExecutionRequests().forEach(r -> truncatedNames.append(r.name()).append(' '));
                    // 截断的调用不执行，但调用前已显示的话照常进执行日志（#3050 B5）
                    String truncatedLead = toolRoundLead(aiMessage.text());
                    foldShownText(guard, executionLog, truncatedLead.isEmpty() ? null : truncatedLead + "\n");
                    messages.add(dev.langchain4j.data.message.UserMessage.from(
                            truncationCorrection(true, truncatedNames.toString())));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
                // 纠正预算耗尽：按「存档 + 请示」暂停（同步数预算收尾的语义），绝不执行截断的调用
                log.warn("LENGTH-truncated tool calls persisted after corrections for {}, pausing", conversationId);
                String notice = LangText.of(PAUSED_STEP_TOO_LONG[0], PAUSED_STEP_TOO_LONG[1]);
                sendTextDelta(guard, notice);
                String truncPersisted = (executionLog.length() > 0 ? executionLog.toString() : "")
                        + (aiMessage.text() != null ? aiMessage.text() : "") + notice + streamWriteNote(guard);
                noteShownAmounts(guard, aiMessage.text());
                noteAmountsBeforeStop(guard, projectId);
                saveAssistantMessage(guard, projectId, userId, truncPersisted);
                markRunState(guard, AgentRunStateService.RunStatus.PAUSED);
                sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "paused", "max_tokens"));
                closeSse(guard);
                endRun(guard);
                return;
            }

            // 空正文的 final 收尾不入栈：空 assistant 轮次发回服务商会 400（同空响应处理）
            if (!(pseudoFinal && aiMessage.text().isBlank())) messages.add(aiMessage);

            // 注意：本轮生成内容已由 onToken 回调逐 token 累加进本轮 RunGuard 的流式缓冲，
            // 此处不可再 append aiMessage.text()，否则取消/断线恢复的快照内容会翻倍。
            String aiContent = aiMessage.text();

            // 1. Check for Native Tool Requests (Priority 1)
            if (aiMessage.hasToolExecutionRequests()) {
                log.info("Detected Native Tool Requests: {}", aiMessage.toolExecutionRequests().stream()
                        .map(dev.langchain4j.agent.tool.ToolExecutionRequest::name).toList());
                EvalTranscript.write("Native tool requests: {}", aiMessage.toolExecutionRequests());
                if (aiContent != null && !aiContent.isBlank()) {
                    guard.toolRoundText.append(aiContent).append('\n');
                    noteShownAmounts(guard, aiContent);
                }

                // 打转首次干预的提示语（本轮末位追加一条），null 表示未检出
                String stuckNudge = null;

                java.util.List<dev.langchain4j.agent.tool.ToolExecutionRequest> nativeRequests =
                        aiMessage.toolExecutionRequests();
                // 原生批次里「读之后跟写」有多常见（model-matrix 统计）；这类写入在下面推迟，与 XML 分支相同
                if (nativeRequests.size() > 1) {
                    log.info("[NativeBatch] conv={} size={} writeAfterRead={}", conversationId, nativeRequests.size(),
                            writeAfterRead(nativeRequests.stream().map(dev.langchain4j.agent.tool.ToolExecutionRequest::name).toList(),
                                    toolRegistry::isReadOnlyTool));
                }
                // 写成文字的另一步没有执行：过程卡先收掉（流里它排在原生调用前面），给模型的说明等原生结果配齐再入栈
                java.util.List<dev.langchain4j.data.message.ChatMessage> textCallNotes = new java.util.ArrayList<>();
                // 这一轮先说的话按发生顺序进执行日志，排在本轮过程卡前面（#3050 B5）
                String nativeLead = toolRoundLead(aiContent);
                if (!nativeLead.isEmpty()) appendBoundedExecutionLog(executionLog, nativeLead + "\n");
                reportTextCallsBesideNative(textCallsBesideNative(aiContent, nativeRequests), textCallNotes, executionLog, guard);
                foldShownText(guard, executionLog, null);   // 上面读的是流式缓冲，读完再清
                boolean readInNativeBatch = false;
                java.util.Set<String> writesInBatch = new java.util.HashSet<>();
                ScheduleBatch scheduleBatch = new ScheduleBatch();
                java.util.List<BatchCall> scheduleCalls = nativeRequests.stream()
                        .map(q -> new BatchCall(q.name(), q.arguments(), null)).toList();
                // Execute Native Tools (统一分发，无需感知具体工具)
                for (int nativeIndex = 0; nativeIndex < nativeRequests.size(); nativeIndex++) {
                    dev.langchain4j.agent.tool.ToolExecutionRequest req = nativeRequests.get(nativeIndex);
                    // Native tool_calls must be paired before the steering USER message is inserted.
                    AgentInboxService inbox = this.inboxService;
                    if (inbox != null && !restartAttempts.containsKey(userId) && inbox.hasPendingSteering(conversationId, guard.remoteReadOnly)) {
                        cancelPendingNativeTools(nativeRequests, nativeIndex, messages, executionLog, guard);
                        messages.addAll(textCallNotes);
                        applyPendingSteering(guard, messages, projectId, userId, modelId, agentMode, executionLog);
                        continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                                depth + 1, executionLog, agentMode, guard);
                        return;
                    }
                    // 慢工具执行期的取消响应点。此前 isCancelled 只在 runLoop 入口与本回调开头各查一次，
                    // 于是「停止」按钮在 dispatch_subtask（可跑 630 秒）或 AI PPT（十几分钟）中间
                    // 完全不生效——用户看到的是按了没反应、还得继续等。一处检查覆盖所有慢工具：
                    // 一轮里剩下的工具全部不再执行。已经跑完的工具副作用无法回滚（这是取消的固有语义）。
                    if (guard.isCancelled()) {
                        log.info("Conversation {} cancelled before tool {}, skipping remaining tools",
                                conversationId, req.name());
                        handleCancellation(guard, projectId, userId, executionLog);
                        return;
                    }
                    // 同批里排在只读调用之后的写入（dev-board#1982 后续）：参数是在读到结果之前写的。2026-12-08 实测
                    // Haiku 4.5 原生同批发 deadline_compute + task_create，日期先猜、还标 dateBasis=COMPUTED。
                    // 本条及其后全部配上「未执行」结果（原生协议要求每个 tool_call 都有结果），让模型看过结果再重发。
                    if (readInNativeBatch && !toolRegistry.isReadOnlyTool(req.name())) {
                        log.warn("Deferring {} native write call(s) for {}: issued in the same batch as earlier reads",
                                nativeRequests.size() - nativeIndex, conversationId);
                        cancelPendingNativeTools(nativeRequests, nativeIndex, messages, executionLog, guard,
                                WRITE_AFTER_READ_DEFERRED);
                        break;
                    }
                    // 同批逐字相同的写入只执行一次（只在这一批里比，跨批、跨轮从不去重）：重复的那条只配结果，不出卡片。
                    // 编辑器操作（doc_/sheet_/slide_）不去重：它们多是相对操作，「插两个分页符」「撤销两次」就是发两条一样的
                    if (!toolRegistry.isReadOnlyTool(req.name()) && !ClientCapabilityService.isLowaTool(req.name())
                            && !writesInBatch.add(batchCallKey(req.name(), req.arguments()))) {
                        log.warn("Skipping duplicate native write call {} in one batch for {}", req.name(), conversationId);
                        messages.add(dev.langchain4j.data.message.ToolExecutionResultMessage.from(req, DUPLICATE_IN_BATCH));
                        continue;
                    }
                    if (informsLaterCalls(req.name(), toolRegistry::isReadOnlyTool)) readInNativeBatch = true;
                    // 面板可见性：原生工具调用复用 <process> XML 协议推送给前端，
                    // 与模型自发的 XML tool_code 走同一套任务卡渲染管线（修复：原生轮次面板无任何输出，看似卡死）
                    String displayName = toolRegistry.resolve(req.name())
                            .map(ToolRegistry.RegisteredTool::displayName)
                            .orElse(req.name());
                    // 模型把回复标签当工具调（dev-board#2110：DeepSeek 原生调 "artifact" 交计划）：
                    // 不是用户要的一步操作，不进过程卡与历史（否则显示成失败步骤、计划标题变红），
                    // 只回喂模型一句「把标签写进回复正文」。
                    boolean replyTagCall = AgentTagProtocol.TAGS.contains(req.name()) && !toolRegistry.hasTool(req.name());
                    // 把交办当偏好存记忆（走查 W1）：这一步不是律师要的操作，不进过程卡与历史，只把那句话回喂模型；
                    // 交办确认卡（dev-board#2509 Round-2 P1）：提案尚未执行，不冒出「已执行 1 项操作 >」过程条
                    String confirmRefusal = confirmationRefusal(guard, req.name(), req.arguments(), projectId, userId);
                    boolean assignmentProposalGate = com.checkba.service.assignment.AssignmentConfirmation.TOOL.equals(req.name())
                            && toolRegistry.requiresConfirmation(req.name())
                            && agentMode != AgentMode.ASK
                            && agentMode != AgentMode.PLAN
                            && editRefusal(guard, req.name(), req.arguments()) == null
                            && confirmRefusal == null;
                    boolean scheduleHeld = agentMode != AgentMode.ASK && agentMode != AgentMode.PLAN
                            && editRefusal(guard, req.name(), req.arguments()) == null && confirmRefusal == null
                            && holdForScheduleCard(guard, scheduleBatch, scheduleCalls, nativeIndex,
                                    Long.valueOf(projectId), userId, modelId);
                    boolean hiddenStep = replyTagCall || assignmentProposalGate || scheduleHeld && scheduleBatch.card != null || standingMemoryRefusal(guard, req.name(), req.arguments()) != null
                            || keepRefusal(guard, req.name(), req.arguments()) != null;
                    if (!hiddenStep) {
                        sendTextDelta(guard, String.format("<process name=\"%s\"><tool_code>%s(%s)</tool_code></process>",
                                displayName.replace("\"", "'"), req.name(),
                                AgentTagProtocol.escape(truncate(req.arguments(), 200))));
                    }

                    String result;
                    boolean success;
                    AskUserQuestion confirmGate = null;
                    String remotePrice;
                    if (replyTagCall) {
                        result = replyTagCallCorrection(req.name());
                        success = false;
                    } else if (remoteTurnRefusal(guard, req.name()) != null) {
                        result = remoteTurnRefusal(guard, req.name());
                        success = false;
                    } else if (guard.localOnly || agentMode == AgentMode.ASK && !askAllows(guard, req.name())) {
                        result = guard.assignmentRun && ScheduleConfirmation.TOOL.equals(req.name())
                                ? ScheduleConfirmation.unattendedRefusal() : askModeRefusal(guard.assignmentRun);
                        success = false;
                    } else if (agentMode == AgentMode.PLAN && !toolRegistry.isReadOnlyTool(req.name())) {
                        result = PLAN_MODE_TOOL_REFUSAL;
                        success = false;
                    } else if (editRefusal(guard, req.name(), req.arguments()) != null) {
                        result = editRefusal(guard, req.name(), req.arguments());
                        success = false;
                    } else if (confirmRefusal != null) {
                        result = confirmRefusal;
                        success = false;
                    } else if (scheduleHeld) {
                        // 用户没要求记日程（dev-board#2895）：先出确认卡，没过检查的把原因还给模型
                        confirmGate = scheduleBatch.card;
                        result = confirmGate != null ? askUserProcessNote() : scheduleBatch.refused.get(nativeIndex);
                        success = confirmGate != null;
                    } else if ((remotePrice = remotePriceRefusal(guard, req.name(), projectId, userId, false)) != null) {
                        result = remotePrice;
                        success = false;
                    } else if ((confirmGate = confirmationGate(guard, req.name(), req.arguments(), projectId, userId)) != null) {
                        // 破坏性工具：不分发，先问用户（P2-1），答「执行」后下一轮按原参数重放
                        result = askUserProcessNote();
                        success = true;
                    } else {
                        ToolRegistry.ToolResult toolResult = dispatchTool(req.name(), req.arguments(),
                                Long.parseLong(projectId), conversationId, userId, modelId, guard);
                        result = toolResult.output();
                        success = toolResult.success();
                        // 这份文档留不下修订痕迹，编辑器没写（dev-board#2839）：问律师，本轮到此为止
                        confirmGate = editorBridgeService.takeUntrackedQuestion(conversationId);
                        if (confirmGate != null) success = true;
                    }
                    // 空输出归一：langchain4j 的 ToolExecutionResultMessage.from 对空白 text 抛
                    // ensureNotBlank，一个返回空串的工具就能掀翻整轮对话（用户看到
                    // 「Callback Error: text cannot be null or blank」）。任何工具返回空都不允许
                    // 掀翻整轮——换成显式说明并按失败处理，走连续失败纠正回路让模型换个思路。
                    if (!org.springframework.util.StringUtils.hasText(result)) {
                        result = BLANK_TOOL_OUTPUT;
                        success = false;
                    }
                    // ask_user（dev-board#868）：校验通过即结束本轮。过程卡里给一句人话而不是工具回执。
                    AskUserQuestion askUser = confirmGate != null ? confirmGate
                            : success ? withMatterNames(guard, askUserFrom(req.name(), req.arguments()), projectId, userId) : null;
                    if (askUser != null) {
                        result = askUserProcessNote();
                    }
                    // 编辑器还在启动（dev-board#1017）：这一步没执行但不算失败，等就绪重试同一步
                    boolean editorBooting = !success && EditorBridgeService.isEditorBootingOutput(result);
                    StuckDetector.Verdict verdict = guard.stuck.record(
                            req.name(), req.arguments(), result, success);
                    guard.budget.noteCall(req.name());
                    boolean pauseForNoProgress = verdict == StuckDetector.Verdict.CIRCUIT_BREAK;
                    if (verdict == StuckDetector.Verdict.INTERVENE) {
                        log.warn("Stuck detector intervention for {}: {}", conversationId, guard.stuck.lastPattern());
                        stuckNudge = editorBooting ? EDITOR_BOOTING_STUCK_PATTERN : guard.stuck.lastPattern();
                    }
                    result = appendFailureNudge(guard, result, success, editorBooting);
                    if (!success && !editorBooting) {
                        result = applyHarnessAdaptationIfDiagnosed(
                                guard, conversationId, req.name(), req.arguments(), result);
                    }
                    requestOcrConsentIfPending(conversationId, userId);
                    // 工具刚请用户下载组件（dev-board#1016）：本轮到此为止，等用户装好后自动重发
                    boolean awaitingComponent = editorBridgeService.consumeComponentWait(conversationId);

                    // Determine status for history and display
                    String nativeToolStatus = success ? "SUCCESS" : "FAILURE";

                    // Log for history persistence (include status attribute)
                    // 先落执行日志再入栈：入栈那步一旦抛异常（历史上就是上面的 ensureNotBlank），
                    // 排在它后面的 append 不会执行，崩溃轮的过程卡整段丢失、历史里无从回放
                    int persistedToolLimit = toolOutputDisplayLimit(req.name());
                    if (!hiddenStep) appendBoundedExecutionLog(executionLog, String.format(
                        "<process name=\"%s\"><tool_code>%s(%s)</tool_code><tool_output status=\"%s\">%s</tool_output></process>\n",
                        displayName.replace("\"", "'"), req.name(),
                        AgentTagProtocol.escape(truncate(req.arguments(), persistedToolLimit)), nativeToolStatus,
                        AgentTagProtocol.escape(truncate(result, persistedToolLimit))));

                    // 载荷先截断再中和：截断口径按原文字数（与前端「...(截断)」提示一致），
                    // 中和只保证载荷不会顶掉外层标签（AgentTagProtocol，两侧契约）
                    if (!hiddenStep) sendTextDelta(guard, String.format("<tool_output status=\"%s\">%s</tool_output>",
                            nativeToolStatus,
                            AgentTagProtocol.escape(truncate(result, toolOutputDisplayLimit(req.name())))));

                    messages.add(dev.langchain4j.data.message.ToolExecutionResultMessage.from(req,
                            modelCopy(guard, req.name(), req.arguments(), result, conversationId)));
                    if (askUser != null) {
                        // 本批里排在它后面的调用一律不执行：模型刚说了「这件事要先问用户」，
                        // 同一批里紧跟着的写入恰恰是那个还没被授权的动作。
                        if (nativeIndex + 1 < nativeRequests.size()) {
                            log.warn("ask_user for {} ends the turn; skipping {} later tool call(s) in the same batch",
                                    conversationId, nativeRequests.size() - nativeIndex - 1);
                        }
                        // 本轮先说的话已在执行日志里（#3050 B5），只存执行日志
                        stopForAskUser(guard, projectId, userId, executionLog.toString(), askUser);
                        return;
                    }
                    if (awaitingComponent) {
                        if (nativeIndex + 1 < nativeRequests.size()) {
                            log.warn("component_required for {} ends the turn; skipping {} later tool call(s)",
                                    conversationId, nativeRequests.size() - nativeIndex - 1);
                        }
                        stopForComponent(guard, projectId, userId, executionLog.toString());
                        return;
                    }
                    if (pauseForNoProgress) {
                        cancelPendingNativeTools(nativeRequests, nativeIndex + 1, messages, executionLog, guard);
                        pauseForNoProgress(guard, projectId, userId, executionLog);
                        return;
                    }
                }

                messages.addAll(textCallNotes);
                attachViewedPages(messages, conversationId);

                // 防走神注入（Claude Code system-reminder 模式）：每次工具执行后带上任务清单状态，
                // 防止长任务中模型忘记目标。刚更新过清单的轮次不注入（避免重复唠叨）。
                boolean justWroteTodo = aiMessage.toolExecutionRequests().stream()
                        .anyMatch(r -> "todo_write".equals(r.name()));
                if (!justWroteTodo) {
                    String reminder = todoListService.reminder(conversationId);
                    if (reminder != null) {
                        messages.add(dev.langchain4j.data.message.UserMessage.from("[系统提醒] " + reminder));
                    }
                }

                // 打转干预挂在整栈末位：只写进 system prompt 的行为约束会被弱模型稳定无视，
                // 末位才是注意力最高的位置（PR#209 实证）
                if (stuckNudge != null) {
                    messages.add(dev.langchain4j.data.message.UserMessage.from(stuckInterventionMessage(stuckNudge)));
                }
                // 轮数/撤销提醒：整批执行完才判（一批只算一轮），只挂末位提醒、从不暂停
                String budgetNudge = runBudgetNudge(guard.budget.endRound(
                        nativeRequests.stream().map(dev.langchain4j.agent.tool.ToolExecutionRequest::name).toList()),
                        guard.budget);
                if (budgetNudge != null) {
                    log.warn("Run budget nudge for {} (rounds={}, undos={})", conversationId,
                            guard.budget.rounds(), guard.budget.undos());
                    messages.add(dev.langchain4j.data.message.UserMessage.from(budgetNudge));
                }

                // 增量保存：在工具执行后立即保存AI消息和工具输出，防止对话中断导致上下文丢失
                String intermediateContent = executionLog.toString();   // 本轮的话已在执行日志里（#3050 B5）
                saveAssistantMessage(guard, projectId, userId, intermediateContent);
                log.info("Intermediate save after native tool execution for conversation: {}", conversationId);

                // A steer that arrived during the last tool wins over the model's pre-steer question/final.
                if (applyPendingSteering(guard, messages, projectId, userId, modelId, agentMode, executionLog)) {
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }

                // 反问优先于递归：模型在同一轮里既调了工具又问了问题时，继续递归会把问题埋在
                // 后续输出里、模型自己接着猜下去（正是 <question> 要阻止的事）。工具已经跑完、
                // 结果已落库，此处停机等回答即可。
                if (containsQuestion(aiContent)) {
                    rememberQuestion(guard, PLAIN_QUESTION);
                    stopForUserQuestion(guard, projectId, userId, intermediateContent);
                    return;
                }

                continueRunLoop(model, messages, conversationId, projectId, userId, modelId, depth + 1, executionLog, agentMode, guard);
                return;
            }
            
            String content = aiMessage.text();
            if (content == null) content = "";
            content = XmlToolCallParser.normalizeLeakedClosers(content);

            // 2. Check for XML Tool Requests (Fallback for Root Bubble Protocol)
            // Pattern: <tool_code>legal_tools.method(args)</tool_code> OR <code>...</code>
            // We need to parse this manually because we forced XML output in System Prompt.
            if (xmlToolCallParser.containsToolCall(content)) {
                log.info("Detected XML Tool Code in content. Parsing...");
                guard.toolRoundText.append(content).append('\n');
                noteShownAmounts(guard, content);

                // 提取LLM选择的process name，用于历史记录保存时保持一致性
                String llmProcessName = xmlToolCallParser.extractProcessName(content).orElse(null);

                boolean toolExecuted = false;
                // 打转首次干预的提示语（本轮末位追加一条），null 表示未检出
                String stuckNudge = null;

                // 模型自写的 <tool_output> 与调用旁的抢答 <final> 是在任何工具执行之前编的（dev-board#1975/#1981）：
                // 不解析、不回喂、不落库。只在剥完仍有调用时替换，免得 <code> 误判把正常回答剥空。
                java.util.List<XmlToolCallParser.ParsedCall> xmlCalls;
                String sanitized = ModelAuthoredResultFilter.strip(content);
                if (!sanitized.equals(content) && !(xmlCalls = xmlToolCallParser.parse(sanitized)).isEmpty()) {
                    log.warn("Dropped model-authored tool output / pre-result answer from XML tool round for {}",
                            conversationId);
                    replaceLastAiMessage(messages, aiMessage, sanitized);
                    content = sanitized;
                } else {
                    xmlCalls = xmlToolCallParser.parse(content);
                }
                if (!xmlCalls.isEmpty()) {
                    // 这一轮先说的话按发生顺序进执行日志，排在本轮过程卡前面（#3050 B5）；
                    // 一个调用都没解析出来时这一轮按普通回答收尾，不在这里存
                    String xmlLead = toolRoundLead(ModelAuthoredResultFilter.strip(content));
                    foldShownText(guard, executionLog, xmlLead.isEmpty() ? null : xmlLead + "\n");
                }
                boolean readInXmlBatch = false;
                ScheduleBatch scheduleBatch = new ScheduleBatch();
                java.util.List<BatchCall> scheduleCalls = xmlCalls.stream()
                        .map(c -> new BatchCall(c.toolName(), c.argsJson(), c.parseError())).toList();
                for (int xmlIndex = 0; xmlIndex < xmlCalls.size(); xmlIndex++) {
                    XmlToolCallParser.ParsedCall call = xmlCalls.get(xmlIndex);
                    AgentInboxService inbox = this.inboxService;
                    if (inbox != null && !restartAttempts.containsKey(userId) && inbox.hasPendingSteering(conversationId, guard.remoteReadOnly)) {
                        cancelPendingXmlTools(xmlCalls, xmlIndex, messages, executionLog, guard);
                        applyPendingSteering(guard, messages, projectId, userId, modelId, agentMode, executionLog);
                        continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                                depth + 1, executionLog, agentMode, guard);
                        return;
                    }
                    // 同原生分支：慢工具中间也要能取消。XML 兜底是弱模型的主路径，
                    // 只修原生分支等于「换个模型停止键就又不灵了」
                    if (guard.isCancelled()) {
                        log.info("Conversation {} cancelled before XML tool {}, skipping remaining tools",
                                conversationId, call.toolName());
                        handleCancellation(guard, projectId, userId, executionLog);
                        return;
                    }
                    // 同一条文字回复里排在读取/计算之后的写入（dev-board#1982）：参数是在读到结果之前写的
                    // （实录：deadline_compute ×2 与 task_create ×4 同批，期限按猜的年份入库）。先不执行，
                    // 让模型看过前面的结果再重发。原生批次同样推迟（见原生分支）。
                    if (readInXmlBatch && !toolRegistry.isReadOnlyTool(call.toolName())) {
                        log.warn("Deferring {} XML write call(s) for {}: written in the same reply as earlier reads",
                                xmlCalls.size() - xmlIndex, conversationId);
                        cancelPendingXmlTools(xmlCalls, xmlIndex, messages, executionLog, guard, WRITE_AFTER_READ_DEFERRED);
                        toolExecuted = true;
                        break;
                    }
                    if (informsLaterCalls(call.toolName(), toolRegistry::isReadOnlyTool)) readInXmlBatch = true;
                    String code = call.rawCode();
                    log.info("Parsed XML tool: {}", call.toolName());

                    String result;
                    boolean xmlToolSuccess;
                    AskUserQuestion xmlConfirmGate = null;
                    String remotePrice;
                    ToolRegistry.ToolResult toolResult = null;
                    if (call.parseError() != null) {
                        result = call.parseError();
                        xmlToolSuccess = false;
                    } else if (remoteTurnRefusal(guard, call.toolName()) != null) {
                        result = remoteTurnRefusal(guard, call.toolName());
                        xmlToolSuccess = false;
                    } else if (guard.localOnly || agentMode == AgentMode.ASK && !askAllows(guard, call.toolName())) {
                        result = guard.assignmentRun && ScheduleConfirmation.TOOL.equals(call.toolName())
                                ? ScheduleConfirmation.unattendedRefusal() : askModeRefusal(guard.assignmentRun);
                        xmlToolSuccess = false;
                    } else if (agentMode == AgentMode.PLAN && !toolRegistry.isReadOnlyTool(call.toolName())) {
                        result = PLAN_MODE_TOOL_REFUSAL;
                        xmlToolSuccess = false;
                    } else if (editRefusal(guard, call.toolName(), call.argsJson()) != null) {
                        result = editRefusal(guard, call.toolName(), call.argsJson());
                        xmlToolSuccess = false;
                    } else if (confirmationRefusal(guard, call.toolName(), call.argsJson(), projectId, userId) != null) {
                        result = confirmationRefusal(guard, call.toolName(), call.argsJson(), projectId, userId);
                        xmlToolSuccess = false;
                    } else if (holdForScheduleCard(guard, scheduleBatch, scheduleCalls, xmlIndex,
                            Long.valueOf(projectId), userId, modelId)) {
                        xmlConfirmGate = scheduleBatch.card;
                        result = xmlConfirmGate != null ? askUserProcessNote() : scheduleBatch.refused.get(xmlIndex);
                        xmlToolSuccess = xmlConfirmGate != null;
                    } else if ((remotePrice = remotePriceRefusal(guard, call.toolName(), projectId, userId, false)) != null) {
                        result = remotePrice;
                        xmlToolSuccess = false;
                    } else if ((xmlConfirmGate = confirmationGate(guard, call.toolName(), call.argsJson(), projectId, userId)) != null) {
                        result = askUserProcessNote();
                        xmlToolSuccess = true;
                    } else {
                        toolResult = dispatchTool(call.toolName(), call.argsJson(),
                                Long.parseLong(projectId), conversationId, userId, modelId, guard);
                        // 未知工具：注册表那句指路（审计 A11，如 search_laws → law_search）
                        // 必须原样带给模型——只回一句 "Unknown tool" 它无从纠正，
                        // 下一轮多半换个同样不存在的名字再试一遍。
                        result = toolResult.found()
                                ? toolResult.output()
                                : "Unknown tool in custom parser: " + code + "\n" + toolResult.output();
                        xmlToolSuccess = toolResult.found() && toolResult.success();
                        if (xmlToolSuccess && "doc_start_stream".equals(call.toolName())
                                && writeBodyAfterStreamCall(guard, conversationId, content, call.rawCode())) {
                            result += "\n\n" + DOC_STREAM_BODY_WRITTEN;
                        }
                        xmlConfirmGate = editorBridgeService.takeUntrackedQuestion(conversationId);
                        if (xmlConfirmGate != null) xmlToolSuccess = true;
                    }
                    // 空输出归一（与原生分支同口径，见上）：XML 兜底路径不会因空白抛
                    // ensureNotBlank（feedbackMsg 有模板包裹），但「Output: 空」配上下面那句
                    // 成功断言，等于告诉模型「跑成功了、只是没输出」——模型转头就收尾。
                    if (!org.springframework.util.StringUtils.hasText(result)) {
                        result = BLANK_TOOL_OUTPUT;
                        xmlToolSuccess = false;
                    }
                    // ask_user（同原生分支）：XML 兜底是弱模型的主路径，只接原生分支等于换个模型就不停机
                    AskUserQuestion xmlAskUser = xmlConfirmGate != null ? xmlConfirmGate
                            : xmlToolSuccess ? withMatterNames(guard, askUserFrom(call.toolName(), call.argsJson()), projectId, userId) : null;
                    if (xmlAskUser != null) {
                        result = askUserProcessNote();
                    }
                    boolean xmlEditorBooting = !xmlToolSuccess && EditorBridgeService.isEditorBootingOutput(result);
                    StuckDetector.Verdict verdict = guard.stuck.record(
                            call.toolName(), call.argsJson(), result, xmlToolSuccess);
                    guard.budget.noteCall(call.toolName());
                    boolean pauseForNoProgress = verdict == StuckDetector.Verdict.CIRCUIT_BREAK;
                    if (verdict == StuckDetector.Verdict.INTERVENE) {
                        log.warn("Stuck detector intervention for {}: {}", conversationId, guard.stuck.lastPattern());
                        stuckNudge = xmlEditorBooting ? EDITOR_BOOTING_STUCK_PATTERN : guard.stuck.lastPattern();
                    }
                    result = appendFailureNudge(guard, result, xmlToolSuccess, xmlEditorBooting);
                    if (!xmlToolSuccess && !xmlEditorBooting) {
                        result = applyHarnessAdaptationIfDiagnosed(
                                guard, conversationId, call.toolName(), call.argsJson(), result);
                    }
                    requestOcrConsentIfPending(conversationId, userId);
                    boolean xmlAwaitingComponent = editorBridgeService.consumeComponentWait(conversationId);

                    // Add Result to History
                    String statusPrefix = xmlToolSuccess ? "SUCCESS" : "FAILURE";

                    // Enhancement for Write Tools: Append explicit success for file creation/modification
                    // The model often sees JSON IDs (wps_file_id) and thinks it failed or needs to do more.
                    if ("SUCCESS".equals(statusPrefix) && call.toolName().startsWith("write_")) {
                         result += "\n\n(System Note: File operation completed successfully.)";
                    }

                    // Explicitly tell the model to EVALUATE - with strict anti-over-execution instructions.
                    // 收敛指令**只在成功时**给：这段文案里的 "The tool executed successfully" 原来是
                    // 无条件拼进去的，与同一条消息里的 Status: FAILURE 直接打架，紧跟着还催
                    // 「output <final> IMMEDIATELY」。XML 兜底是弱模型的主路径，而末位/最强指令
                    // 会赢（PR#209 实证）——工具失败时模型被引导去宣布任务完成，用户看到的就是
                    // 「AI 说做完了，其实什么都没发生」。失败时改成纠错指令，与原生分支语义一致。
                    String instruction = xmlToolSuccess
                            ? "(CRITICAL INSTRUCTION: The tool executed successfully. Now compare with the ORIGINAL user request. If the SPECIFIC task the user asked for is complete, output `<final>` IMMEDIATELY. DO NOT perform additional operations unless the user EXPLICITLY requested them. For example, if user asked to 'delete the 3rd z' and you deleted it, you are DONE - do not delete other z's.)"
                            // dev-board BUG-55（v0.48 BUG-007 未修）：Output 里的原始错误常常直接
                            // 带着内部工具名/参数名/调用语法（例如插件工具吐出的
                            // "请用 xxx_tool(paramName=[...]) 重跑" 这类给模型自纠用的提示），
                            // 模型此前会把这句话原样念给用户，暴露实现细节。这条指令只管住
                            // 「说给用户听」的那一步：原文仍然完整留在 Output/日志里，模型自己
                            // 纠错时还是要看得到真实参数名。
                            : "(CRITICAL INSTRUCTION: The tool FAILED - the operation did NOT take effect. Do NOT claim the task is done. Read the Output above, then either fix the call (correct arguments, or verify state with a read-only tool) or use `<final>` to tell the user plainly what failed and why. When explaining to the user, describe the failure in plain language for a non-technical audience — never quote internal tool/function names, parameter names, or call syntax (e.g. `tool_name(param=...)`) from the Output; paraphrase what went wrong and what you will do next instead. Never report success for a failed tool.)";
                    // dev-board#471：编辑器桥超时回执带 outcomeUnknown=true——后端不再等，不等于没执行。
                    // 失败指令末位那句「did NOT take effect」会压过回执里「可能已写入、不要重发」，
                    // 模型原样重发、内容插两遍。结局未知单列第三态：不说成功也不说失败，不重发，如实告诉用户。
                    String modelStatus = statusPrefix;
                    if (!xmlToolSuccess && outcomeUnknown(result)) {
                        if (guard != null && !NO_CHANGE_TOOLS.contains(call.toolName())
                                && !toolRegistry.isReadOnlyTool(call.toolName())) {
                            guard.toolOutcomeUnknown = true;
                        }
                        modelStatus = "UNKNOWN";
                        instruction = OUTCOME_UNKNOWN_INSTRUCTION;
                    }
                    // 远程一轮的拒绝自己写明了不可重试，不再教模型改参数（dev-board#1918）
                    if (com.checkba.service.mobile.RemoteTurnPolicy.isToolRefusal(result)) instruction = "";
                    String feedbackMsg = String.format("[System Tool Execution Log]\nTool: %s\nStatus: %s\nOutput: %s\n\n%s",
                        code, modelStatus, modelCopy(guard, call.toolName(), call.argsJson(), result, conversationId), instruction);

                    // 防走神注入：任务清单状态随工具反馈一起带回（刚更新清单的轮次不注入）
                    if (!"todo_write".equals(call.toolName())) {
                        String reminder = todoListService.reminder(conversationId);
                        if (reminder != null) {
                            feedbackMsg += "\n\n[系统提醒] " + reminder;
                        }
                    }

                    messages.add(dev.langchain4j.data.message.UserMessage.from(feedbackMsg));
                    attachViewedPages(messages, conversationId);

                    // Log for history persistence (include status attribute)
                    // 优先使用LLM选择的process name，否则用工具元数据里的中文显示名
                    String processNameForLog = (llmProcessName != null && !llmProcessName.isEmpty())
                        ? llmProcessName
                        : (toolResult != null && toolResult.tool() != null ? toolResult.tool().displayName()
                                : LangText.of("工具执行", "Tool execution"));
                    int persistedToolLimit = toolOutputDisplayLimit(call.toolName());
                    boolean hideXmlAssignmentGate = xmlConfirmGate != null
                            && (com.checkba.service.assignment.AssignmentConfirmation.TOOL.equals(call.toolName())
                                    || ScheduleConfirmation.TOOL.equals(call.toolName()));
                    if (!hideXmlAssignmentGate) {
                        appendBoundedExecutionLog(executionLog, String.format(
                            "<process name=\"%s\"><tool_code>%s</tool_code><tool_output status=\"%s\">%s</tool_output></process>\n",
                            processNameForLog, AgentTagProtocol.escape(truncate(code, persistedToolLimit)), statusPrefix,
                            AgentTagProtocol.escape(truncate(result, persistedToolLimit))));

                        // Emit explicit tool_output for frontend parser with status attribute
                        // NOTE: Do NOT wrap in <process> - the tool_output belongs to the existing process
                        // that contained the tool_code.
                        String toolOutputXml = String.format("<tool_output status=\"%s\">%s</tool_output>",
                            statusPrefix, AgentTagProtocol.escape(result));
                        // 走 sendTextDelta 而不是自己拼 JSON：此处原来的手写转义漏了反斜杠，
                        // 输出里带 Windows 路径或 JSON 字符串时整条 text_delta 在前端 JSON.parse 失败
                        sendTextDelta(guard, toolOutputXml);
                    }

                    if (xmlAskUser != null) {
                        if (xmlIndex + 1 < xmlCalls.size()) {
                            log.warn("ask_user for {} ends the turn; skipping {} later XML tool call(s)",
                                    conversationId, xmlCalls.size() - xmlIndex - 1);
                        }
                        // 本轮先说的话已在执行日志里，模型写的调用原文不存（#3050 B5）
                        stopForAskUser(guard, projectId, userId, executionLog.toString(), xmlAskUser);
                        return;
                    }
                    if (xmlAwaitingComponent) {
                        if (xmlIndex + 1 < xmlCalls.size()) {
                            log.warn("component_required for {} ends the turn; skipping {} later XML tool call(s)",
                                    conversationId, xmlCalls.size() - xmlIndex - 1);
                        }
                        stopForComponent(guard, projectId, userId, executionLog.toString());
                        return;
                    }

                    toolExecuted = true;
                    if (pauseForNoProgress) {
                        cancelPendingXmlTools(xmlCalls, xmlIndex + 1, messages, executionLog, guard);
                        pauseForNoProgress(guard, projectId, userId, executionLog);
                        return;
                    }
                }

                if (toolExecuted) {
                     // 打转干预挂在整栈末位（同原生分支：system prompt 里的约束会被弱模型无视）
                     if (stuckNudge != null) {
                         messages.add(dev.langchain4j.data.message.UserMessage.from(stuckInterventionMessage(stuckNudge)));
                     }
                     // 轮数/撤销提醒（同原生分支：整批执行完才判，从不暂停）
                     String budgetNudge = runBudgetNudge(guard.budget.endRound(
                             xmlCalls.stream().map(XmlToolCallParser.ParsedCall::toolName).toList()),
                             guard.budget);
                     if (budgetNudge != null) {
                         log.warn("Run budget nudge for {} (rounds={}, undos={})", conversationId,
                                 guard.budget.rounds(), guard.budget.undos());
                         messages.add(dev.langchain4j.data.message.UserMessage.from(budgetNudge));
                     }
                     // 增量保存：在XML工具执行后立即保存AI消息和工具输出，防止对话中断导致上下文丢失
                     String intermediateXmlContent = executionLog.toString();   // 本轮的话已在执行日志里（#3050 B5）
                     saveAssistantMessage(guard, projectId, userId, intermediateXmlContent);
                     log.info("Intermediate save after XML tool execution for conversation: {}", conversationId);

                     if (applyPendingSteering(guard, messages, projectId, userId, modelId, agentMode, executionLog)) {
                         continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                                 depth + 1, executionLog, agentMode, guard);
                         return;
                     }

                     // 反问优先于递归（同原生分支）
                     if (containsQuestion(content)) {
                         rememberQuestion(guard, PLAIN_QUESTION);
                         stopForUserQuestion(guard, projectId, userId, intermediateXmlContent);
                         return;
                     }

                     // Recurse with executionLog
                     continueRunLoop(model, messages, conversationId, projectId, userId, modelId, depth + 1, executionLog, agentMode, guard);
                     return;
                }
            }

            // 2.5 截断的工具调用（F-10）：输出里有 <tool_code> 却没有闭合标签——多为
            // max_tokens/上游截断，解析器提不出任何调用。此前会落到"正常收尾"静默结束，
            // 任务做一半、无错误提示、无继续按钮。这里回喂提示让模型重发，最多纠正 2 轮。
            // 含 <question> 时不走纠正回路：模型问了问题、同时输出被截断，此刻正确的动作是
            // 停下来等回答（下面 3.2），而不是催它重发工具调用——那等于让它带着未决问题继续猜。
            if (agentMode != AgentMode.ASK && !containsQuestion(content) && endsWithUnclosedTag(content)) {
                if (guard.malformedToolRounds < 2) {
                    guard.malformedToolRounds++;
                    log.warn("Truncated tool_code detected for {} (correction round {}), asking model to re-emit",
                            conversationId, guard.malformedToolRounds);
                    int lastToolCode = content.lastIndexOf("<tool_code");
                    if (lastToolCode >= 0) {
                        // 没写完的调用不存，调用前已显示的话照常进执行日志（#3050 B5）
                        String truncatedLead = toolRoundLead(content.substring(0, lastToolCode));
                        foldShownText(guard, executionLog, truncatedLead.isEmpty() ? null : truncatedLead + "\n");
                    }
                    messages.add(dev.langchain4j.data.message.UserMessage.from(
                            truncationCorrection(false, lastToolCode < 0 ? content : content.substring(lastToolCode))));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
                // 两轮纠正还在截断：多半是这次工具调用的参数太长（整张表、整段正文回抄）。
                // 「静默收尾」会让用户看着一个做了一半的任务发呆——这里把原因追进正文，
                // 让人知道该怎么办（换更小的参数、或用能自己写文档的工具）。
                log.warn("Truncated tool_code persisted after corrections for {}, finishing with a visible note", conversationId);
                // 这条说明必须**自己发一遍**，而且**包在 <final> 里**（dev-board#768）。
                // 两条都不是讲究：截断恰恰发生在 <tool_code> 里、标签没闭合，直接把说明接在
                // content 后面，它对两端解析器而言就落在工具载荷作用域内——插件端与桌面端
                // 都把工具载荷丢掉，说明一个字都到不了用户眼前；而 content 本身已经流完了，
                // 不补一次 text_delta 的话这段字连流里都不存在，只躺在落库的消息里。
                // 真机实录：用户只看到一个空白气泡加一行「已完成 · 55 秒」，任务做了一半。
                // <final> 在两端解析器里都优先于未闭合的工具作用域，是把它捞回正文的正路。
                String truncVisible = truncatedToolNoticeDelta();
                sendTextDelta(guard, truncVisible);
                content = content + truncVisible;
            }

            // 3. Check for Artifacts
            // - Task List: Do NOT stop loop anymore (User Requirement). Backend maintains it or just logs it.
            // - Implementation Plan: STOP LOOP for approval.
            
            noteShownAmounts(guard, content);
            // Steering received during a final/no-tool generation is applied before interpreting
            // that pre-steer response as approval, a question or successful completion.
            if (applyPendingSteering(guard, messages, projectId, userId, modelId, agentMode, executionLog)) {
                continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                        depth + 1, executionLog, agentMode, guard);
                return;
            }

            // FIRST: Strip any markdown code block wrappers that LLM may have added
            String cleanedContent = content;
            cleanedContent = cleanedContent.replaceAll("^```(?:xml|html|markdown)?\\s*\\n?", "");
            cleanedContent = cleanedContent.replaceAll("\\n?```\\s*$", "");
            cleanedContent = cleanedContent.replaceAll("```(?:xml|html|markdown)?\\s*\\n", "");
            cleanedContent = cleanedContent.replaceAll("\\n```", "");
            
            // #1052：按类型挑要落盘的计划类 artifact（有 implementation_plan 取第一个
            // implementation_plan，没有才取第一个 task_list），不是回复里第一个 artifact——
            // 模型先流一段 code 再流计划时，落盘的必须是计划。
            PlanArtifact planArtifact = firstPlanArtifact(cleanedContent);
            if (planArtifact != null) {
                String type = planArtifact.type();
                String artifactName = planArtifact.name();
                if (artifactName != null) {
                    artifactName = artifactName.trim();
                    // Sanitize for filename (max 30 chars, remove special chars)
                    artifactName = artifactName.replaceAll("[/\\\\:*?\"<>|]", "_");
                    if (artifactName.length() > 30) artifactName = artifactName.substring(0, 30);
                }
                String artifactContent = planArtifact.content();

                // Determine filename: prefer extracted name, fallback to default
                String filename;
                if (artifactName != null && !artifactName.isEmpty()) {
                    filename = artifactName + ".md";
                } else {
                    filename = (type.equals("task_list") ? "Task List" : "Plan") + ".md";
                }
                
                log.info("Artifact detected: type={}, name={}, contentLength={}", type, LogSafe.chars(filename), artifactContent.length());

                // 远程一轮不往项目文件夹写：计划只留在对话里（dev-board#1918）
                if (!guard.remoteReadOnly) try {
                     com.checkba.model.entity.ProjectFile saved = projectFileService.saveArtifactFile(
                             Long.valueOf(projectId), conversationId, filename, artifactContent, userId);
                     log.info("Artifact saved for {}: {}", conversationId, LogSafe.chars(filename));
                     if (saved != null) {
                         // BUG-40：落盘成功后必须在对话里留下可见提示——此前只有 log.info，
                         // 用户在资源管理器里突然多出一个「AI Assistant Files」文件夹却毫无预警。
                         // 子目录取实际文件夹名（可能已被用户改名），回落到 conversationId。
                         String folderName = projectFileService.findFile(saved.getParentId())
                                 .map(com.checkba.model.entity.ProjectFile::getName)
                                 .orElse(conversationId);
                         // 计划审阅（dev-board#1022）：先发 saved 事件把 fileId 与相对路径交给计划卡，
                         // 再发「已保存到项目文件」提示。id 取流式层第一个同类型 artifact 的 id；
                         // 流式层没发过（缓冲超长按原文冲出等）就给空串，前端按 filePath 兜底匹配。
                         // 同名复用同一文件：上一版计划未完成的审阅记录就此作废（不写回文件），
                         // 否则新卡「打开修订」拿到的是旧基线与旧批注、放弃会把旧计划写回去
                         com.checkba.service.review.FileReviewService reviewSvc = fileReviewService;
                         if (reviewSvc != null) {
                             try {
                                 reviewSvc.supersedeOpen(saved.getId());
                             } catch (Exception e) {
                                 log.warn("supersede open review failed for file {}", saved.getId(), LogSafe.trace(e));
                             }
                         }
                         String streamedId = handler.takeStreamedArtifactId(type);
                         sendRunEvent(guard, "artifact", artifactSavedEventJson(
                                 streamedId, saved.getId(), artifactSavedRelativePath(folderName, saved.getName()), type));
                         String savedNotice = artifactSavedNoticeDelta(folderName, saved.getName());
                         sendTextDelta(guard, savedNotice);
                         content = content + savedNotice;
                     }
                } catch (Exception e) {
                     log.error("Failed to save artifact file", LogSafe.trace(e));
                }

                if (type.equals("implementation_plan")) {
                    log.info("Detected Implementation Plan. STOPPING LOOP for user approval.");
                    content = content + streamWriteNote(guard);
                    // Save assistant message with execution log prepended
                    String fullContent = executionLog.length() > 0 ? executionLog.toString() + content : content;
                    noteAmountsBeforeStop(guard, projectId);
                    saveAssistantMessage(guard, projectId, userId, fullContent);
                    markRunState(guard, AgentRunStateService.RunStatus.AWAITING_APPROVAL);
                    // 发送 bubble_end 表示当前响应结束（等待用户审批）
                    sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "awaiting_approval"));
                    closeSse(guard);
                    endRun(guard);
                    return; // Stop and wait for user action
                }
            }
            
            // 3.1 <title> 标签仅用于对话展示，不再重命名 AI Assistant Files 下的会话文件夹（dev-board#2117），
            // 确保会话夹名创建后不可变，避免历史消息中的计划路径失效或指向其他会话。

            // 3.2 反问停机（<question>）：模型缺关键前提、不敢猜，等用户回答。
            // 放在 artifact 之后：同一轮既给计划又问问题时，计划审批（含 artifact 落盘）优先，
            // 那条路本来就要用户点头，问题正文照样已经流给用户看了。
            if (containsQuestion(content)) {
                String fullContent = executionLog.length() > 0 ? executionLog.toString() + content : content;
                rememberQuestion(guard, PLAIN_QUESTION);
                stopForUserQuestion(guard, projectId, userId, fullContent);
                return;
            }

            // 3.3 正文被长度上限截断（LENGTH 且无工具调用）：不能装作正常完成。
            // 半句话戛然而止的回答按「暂停 + 继续」收尾，语义同步数预算耗尽（存档 + 请示）；
            // 刻意不触发记忆管线与版本落档——本轮没有真正结束，续写完成的那轮一并跑。
            if (!summaryOnly && response.finishReason() == dev.langchain4j.model.output.FinishReason.LENGTH) {
                log.warn("Answer truncated by output length limit for {}, pausing for continuation", conversationId);
                String notice = LangText.of(PAUSED_ANSWER_TOO_LONG[0], PAUSED_ANSWER_TOO_LONG[1]);
                sendTextDelta(guard, notice);
                String truncContent = (executionLog.length() > 0 ? executionLog.toString() + content : content) + notice + streamWriteNote(guard);
                noteAmountsBeforeStop(guard, projectId);
                saveAssistantMessage(guard, projectId, userId, truncContent);
                markRunState(guard, AgentRunStateService.RunStatus.PAUSED);
                sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "paused", "max_tokens"));
                closeSse(guard);
                endRun(guard);
                return;
            }

            // 3.35 工具调用被写成文字而没执行、或整轮只有 <thinking>：不能当正常完成，纠正一轮，只一次（gap P2）
            if (!summaryOnly) {
                String protocolNudge = protocolNudgeIfNeeded(guard, content, agentMode, modelId);
                if (protocolNudge != null) {
                    messages.add(dev.langchain4j.data.message.UserMessage.from(protocolNudge));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }

            // 3.37 声称做了却没调用：本轮一个工具都没执行，回答却点名了真实工具（「我调用了 save_memory」）。
            // 百炼 qwen 实录（s05 导出 PDF / s11 记住）：只写「已导出 / 已记录」就收尾，「记住」硬保险提醒后仍照写。
            if (!summaryOnly) {
                String claimNudge = claimedToolNudgeIfNeeded(guard, guard.toolRoundText + content, agentMode,
                        toolRegistry::hasTool, toolRegistry::isReadOnlyTool);
                if (claimNudge != null) {
                    log.warn("Answer names tools that never ran in {}, injecting one corrective round", conversationId);
                    foldShownText(guard, executionLog, content + "\n");
                    messages.add(dev.langchain4j.data.message.UserMessage.from(claimNudge));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }

            // 3.375 要列事项却没在本轮调 task_list（dev-board#2105 后续）：Haiku 凭记忆列表，还编进一条库里没有的事项
            if (!summaryOnly && toolRegistry.hasTool(TASK_LIST_TOOL)) {
                String relistNudge = relistNudgeIfNeeded(guard, agentMode);
                if (relistNudge != null) {
                    log.warn("Task list answered without task_list in {}, injecting one corrective round", conversationId);
                    foldShownText(guard, executionLog, content + "\n");
                    messages.add(dev.langchain4j.data.message.UserMessage.from(relistNudge));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }

            // 3.38 全文结论闸（dev-board#1902）：活跃文档只装进了前一部分、本轮也没读完，回答却下全文一致结论 →
            // 纠正一次，并把逐段全文审查工具放回本轮工具集；纠正后仍这么说，3.7 之后如实告诉用户。
            if (!summaryOnly) {
                String coverageNudge = guard.coverage.nudgeIfNeeded(content);
                if (coverageNudge != null) {
                    log.warn("Document-wide conclusion without full coverage in {}, injecting one corrective round", conversationId);
                    if (toolDisclosurePolicy != null) {
                        guard.expandedToolCategories.add(toolDisclosurePolicy.ruleCategoryOf(
                                com.checkba.service.ai.tools.DocumentFullReviewTools.TOOL_NAME));
                    }
                    foldShownText(guard, executionLog, content + "\n");
                    messages.add(dev.langchain4j.data.message.UserMessage.from(coverageNudge));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }

            // 3.39 文件覆盖闸（dev-board#2467，走查 AG1）：问一批文件时没逐份读完却说「共 N 份」，
            // 或逐份核查后第一行没写覆盖情况 → 纠正一次；纠正后仍说「共 N 份」，3.75 之后如实告诉用户。
            if (!summaryOnly) {
                String fileCoverageNudge = guard.fileCoverage.nudgeIfNeeded(content);
                if (fileCoverageNudge != null) {
                    log.warn("Batch-file answer without full file coverage in {}, injecting one corrective round", conversationId);
                    foldShownText(guard, executionLog, content + "\n");
                    messages.add(dev.langchain4j.data.message.UserMessage.from(fileCoverageNudge));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }

            // 3.4 「记住」硬保险（原生与 XML 路径共用的无工具收尾点）：补救一轮，只一次
            if (!summaryOnly) {
                String rememberNudge = rememberNudgeIfNeeded(guard, agentMode);
                if (rememberNudge != null) {
                    log.warn("Remember request without save_memory in {}, injecting one corrective round", conversationId);
                    foldShownText(guard, executionLog, content + "\n");
                    messages.add(dev.langchain4j.data.message.UserMessage.from(rememberNudge));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }

            // 3.5 法源不可用收尾提醒（gap P8，原生与 XML 共用的无工具收尾点）：法宝本轮不可用、回答引用了
            // 具体条文却没标「未核实」或自称已核实 → 补一轮简短说明，每轮最多一次。已流给用户的正文并进执行日志
            // （历史与用户实时所见一致：正文 → 补充说明），提醒本身只进模型上下文。
            if (!summaryOnly) {
                String lawSourceReminder = lawSourceFinalReminder(guard, conversationId, content);
                if (lawSourceReminder != null) {
                    log.warn("[LawSourceDown] final answer cites statutes without an unverified marker in {}, "
                            + "injecting one corrective round", conversationId);
                    foldShownText(guard, executionLog, content + "\n");
                    messages.add(dev.langchain4j.data.message.UserMessage.from(lawSourceReminder));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }

            // 3.55 算式复核与否定结论（dev-board#1922，原生与 XML 共用收尾点）：算式结果与代码复算不一致、
            // 或股权问题在覆盖不全时答了「0% / 未持有」，隐形提醒一轮，每轮最多一次
            if (!summaryOnly) {
                String figuresReminder = guard.figures.finalAnswerReminder(content, guard.userMessage);
                if (figuresReminder != null) {
                    log.warn("[Figures] final answer failed the arithmetic/coverage check in {}, injecting one corrective round",
                            conversationId);
                    foldShownText(guard, executionLog, content + "\n");
                    messages.add(dev.langchain4j.data.message.UserMessage.from(figuresReminder));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }

            // 3.6 写后核对（gap P5，原生与 XML 共用收尾点）：多处/结构性修改后模型没回读就收尾时，
            // 系统读一遍改动处做三项机械核对；干净照常收尾，有问题隐形提醒一次后续跑
            if (!summaryOnly && postWriteReminder(guard, conversationId, executionLog, content, messages)) {
                if (guard.isCancelled()) {
                    handleCancellation(guard, projectId, userId, executionLog);
                    return;
                }
                continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                        depth + 1, executionLog, agentMode, guard);
                return;
            }

            // 3.65 条款编号（Q26）：本轮增删过条款、或收到过写后提醒，收尾前再查一次编号；
            // 模型没修好就在回答末尾如实告诉用户（不自动改号——改号也是改稿，要用户说了算）
            if (!summaryOnly && isCurrentRun(guard) && isLowaSession(conversationId)) {
                String numberingNotice = guard.writeCheck.numberingNotice(conversationId, guard.activeFileId,
                        this::harnessEditorRead);
                if (numberingNotice != null) {
                    sendTextDelta(guard, numberingNotice);
                    content = content + numberingNotice;
                }
            }
            // 3.66 记下 AI 改完后的文档（dev-board#2604）：下一轮据此告诉模型哪些修改被接受、拒绝、撤销或改掉
            if (!summaryOnly) recordEditState(guard, conversationId);

            // 3.7 纠正后仍是口头完成（office-tier1）：如实补一句「没改成」，不再追问
            if (!summaryOnly) {
                // 法源不可用或未登录未下发法宝工具时，补标轮后仍漏标/自称已核实/漏写未登录原因：由服务端兜底附上说明
                String lawSourceNotice = lawSourceFinalNotice(guard, conversationId, content);
                if (lawSourceNotice != null) {
                    log.warn("[LawSourceDown] final answer still lacks required unverified notice in {}, appending notice",
                            conversationId);
                    sendTextDelta(guard, lawSourceNotice);
                    content = content + lawSourceNotice;
                }
                // 更正轮之后算式仍不一致（dev-board#1922）：把代码复算结果如实附上
                String figuresNotice = guard.figures.finalNotice(content);
                if (figuresNotice != null) {
                    sendTextDelta(guard, figuresNotice);
                    content = content + figuresNotice;
                }
                String diagramNotice = diagramNotDeliveredNotice(guard);
                if (diagramNotice != null) {
                    log.warn("Diagram render failed in {} and no diagram was delivered, appending an honest notice", conversationId);
                    sendTextDelta(guard, diagramNotice);
                    content = content + diagramNotice;
                }
                String notice = falseClaimNotice(guard, content, toolRegistry::hasTool, toolRegistry::isReadOnlyTool);
                if (notice != null) {
                    log.warn("Answer still claims an edit after the corrective round in {}, appending an honest notice", conversationId);
                    sendTextDelta(guard, notice);
                    content = content + notice;
                }
            }

            // 3.75 全文结论闸第二步：纠正过一次仍下全文结论，如实补一句（不再追问）
            if (!summaryOnly) {
                String coverageNotice = guard.coverage.noticeIfStillClaimed(content);
                if (coverageNotice != null) {
                    sendTextDelta(guard, coverageNotice);
                    content = content + coverageNotice;
                }
                String fileCoverageNotice = guard.fileCoverage.noticeIfStillClaimed(content);
                if (fileCoverageNotice != null) {
                    sendTextDelta(guard, fileCoverageNotice);
                    content = content + fileCoverageNotice;
                }
            }

            // 4. Default: Loop Finished
            log.info("Agent Loop Finished for {}", conversationId);
            // dev-board#1097：法律意见书实质修订的正常收尾由系统安排一次独立只读核验，
            // 把发现接回主助手核对后续一轮；门控与边界见 runOpinionCompletionCheckOnce。
            // 反问/审批/暂停/取消各有自己的终态分支、走不到这里；返回 true 表示已接管收尾。
            if (!summaryOnly && !guard.localOnly && runOpinionCompletionCheckOnce(model, messages, conversationId, projectId, userId,
                    modelId, depth, executionLog, agentMode, guard, content)) {
                return;
            }
            boolean streamedWithoutReport = wasStreaming && streamWrote && !hasDocumentSummary(content);
            // dev-board#2413: edits made with tools (not the stream) and a final answer with nothing the user can read
            // (Word documents only: the fallback text speaks of the document body; slide/sheet turns keep today's ending)
            boolean editedWithoutReport = !wasStreaming && guard.documentEdited() && userVisibleText(content).isBlank()
                    && guard.toolsSucceeded.stream().anyMatch(t -> t.startsWith("doc_") && ClientCapabilityService.isDocumentWritingTool(t));
            if (!summaryOnly && isCurrentRun(guard) && (streamedWithoutReport || editedWithoutReport)) {
                if (streamedWithoutReport) {   // 流式写进文档的正文：也是写进文件的字（dev-board#2969）
                    guard.writtenTexts.add(content);
                    FileReadLedger.noteOwnWriting(conversationId, guard.activeFileId != null ? guard.activeFileId : FileReadLedger.NO_ID, content, null);
                }
                guard.documentSummaryOnly = true;
                // The body is now in the durable execution log; do not append it again on error/steering.
                // The separate trace still retains the complete SSE recovery events.
                foldShownText(guard, executionLog, content + "\n");
                messages.add(dev.langchain4j.data.message.UserMessage.from(summaryReminder(streamedWithoutReport)));
                continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                        depth + 1, executionLog, agentMode, guard);
                return;
            }
            if (!summaryOnly && !guard.assignmentRun && !guard.languageChecked && isCurrentRun(guard)) {
                guard.languageChecked = true;
                String said = ReplyLanguageCheck.languageSource(guard.userMessage, guard.steerInstructions);
                if (ReplyLanguageCheck.needsRewrite(said, LangText.localeCode(), closingNoteText(content, wasStreaming))) {
                    log.info("[ReplyLanguage] conv={} closing note is Chinese for a request without Han characters: one rewrite round",
                            conversationId);
                    guard.documentSummaryOnly = true;
                    guard.languageRewrite = true;
                    foldShownText(guard, executionLog, content + streamWriteNote(guard) + "\n");
                    String requestedLanguage = ReplyLanguageCheck.requestLanguageName(said);
                    String languageInstruction = requestedLanguage == null
                            ? "Write the same note again in the language of the user's request, not the app language. "
                            : "Write the same note again in " + requestedLanguage + ", the language of the user's request, not the app language. ";
                    messages.add(dev.langchain4j.data.message.UserMessage.from(
                            "[System reminder] Your note to the user above is in Chinese, but the user writes in another language. "
                            + languageInstruction
                            + "Keep the document itself, names and quoted clauses as they are. Reply only with "
                            + "<final>; do not call tools and do not mention this reminder."));
                    continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth + 1, executionLog, agentMode, guard);
                    return;
                }
            }
            // 逐字写进文档的正文没写完整：不管从哪条路走到正常收尾，都在这里如实补上（已说过就是空串）。
            // 放在语言检查之后：那一步只看模型自己写的那段话。
            content = content + streamWriteNote(guard);
            // 给过交办提示却走到了正常收尾：没有出确认卡（出卡、反问、取消、出错都在前面各自返回了），如实补一句
            // 两句只会补一句。能新设交办的工具只有 create_assignment（必出卡），没有改、停的工具；真建了或改了日程的也不说「没有新设」
            if ((guard.standingHinted || !guard.standingUnclear.isEmpty()) && !content.isEmpty()) {
                String notSet = guard.standingHinted ? com.checkba.service.assignment.StandingRequest.notSetNotice(guard.userMessage) : "";
                if (notSet.isEmpty() && java.util.Collections.disjoint(guard.toolsSucceeded, java.util.Set.of("create_assignment", "task_create", "task_update"))) {
                    notSet = guard.standingUnclear;
                }
                if (!notSet.isEmpty()) sendTextDelta(guard, notSet);
                content = content + notSet;
            }
            // 助理对话：回答自称记下了、其实没存，开头又没说过（leadWithNotSaved）的，在这里补一句（交办的结果里不加）
            if (owesNotSavedAtTheEnd(guard, content)) {
                String notSaved = "\n\n" + com.checkba.service.assistant.RememberForm.notSaved();
                if (!userVisibleText(content).endsWith(notSaved.strip())) {
                    sendTextDelta(guard, notSaved);
                    content = content + notSaved;
                }
            }
            if (!guard.assignmentRun && !content.isEmpty()) {
                String notice = sourceNotice(conversationId, projectId, guard, userVisibleText(content), false);
                guard.amountNote = notice.isEmpty() ? null : notice;
            } else if (content.isEmpty()) {
                // 最后一轮没有正文：前面给过的金额照样提醒；已流出的正文照样存（#3050 B5）
                noteAmountsBeforeStop(guard, projectId);
                String before = guard.savedContent != null ? guard.savedContent : executionLog + guard.streamSnapshot();
                if (!before.isBlank()) saveAssistantMessage(guard, projectId, userId, before);
            }
            if (!content.isEmpty()) {
                // Prepend execution log for history persistence
                String fullContent = executionLog.length() > 0 ? executionLog.toString() + content : content;
                if (guard.assignmentRun && guard.conversationId != null) {
                    assignmentFinalAnswers.put(guard.conversationId, content);
                }
                saveAssistantMessage(guard, projectId, userId, fullContent);
            }
            dropStandingSchedule(guard, messages); // 只给模型看，不进记忆
            // 触发记忆写入管线（异步：对话摘要 / 项目记忆 / MemCell 原子记忆提取）
            // 交办的后台运行不写项目/用户记忆（dev-board#2509）
            String memoryTurnTag = PlatformTurnScope.current();
            // 助理对话也不写：那会记进它的空壳项目（dev-board#2588）
            // 远程一轮也不写：记忆与版本记录都会落到电脑上的文件夹里（dev-board#1918）
            if (guard == null || (!guard.assignmentRun && !guard.assistantChat && !guard.localOnly && !guard.remoteReadOnly)) try {
                // Q24：摘要在后台跑完之前，这一轮的费用查询回 pending，页脚不先给一个偏少的数
                PlatformTurnScope.beginWork(memoryTurnTag);
                memoryPipelineService.onConversationTurnCompleted(
                        conversationId, projectId, userId, new java.util.ArrayList<>(messages), memoryTurnTag, modelId);
            } catch (Exception memEx) {
                PlatformTurnScope.endWork(memoryTurnTag);
                log.warn("Failed to trigger memory pipeline for {}", conversationId, LogSafe.trace(memEx));
            }
            // 版本记录：AI 轮次真正结束后落一笔 AI 署名存档（失败绝不阻断）。
            // documentEdited 是「编辑器桥上写过东西」的唯一同步证据——那些字节要等前端
            // 自动保存才回到服务端，落版这一刻工作区还是干净的。只读轮两条判据都不成立，
            // commitAiRound 因此既不开工作段也不提交（dev-board#822）。
            if (guard == null || !guard.remoteReadOnly) try {
                workSessionService.commitAiRound(Long.parseLong(projectId), userId,
                        guard != null && guard.documentEdited());
            } catch (Exception vEx) {
                log.warn("AI 轮次版本落档失败: project={}", projectId, LogSafe.trace(vEx));
            }
            if (keepWanted(guard)) {
                // 要问律师的这一轮，程序也不自己学
                if (!userVisibleText(content).isBlank()) {
                    keepAsk.turnEnded(conversationId, userId, Long.parseLong(projectId), PlatformTurnScope.current(), keepSaid(guard));
                    guard.keepAsked = true;
                }
            } else {
                emitTurnEvolutionIfApplicable(guard, conversationId, projectId, userId);
            }
            markRunState(guard, AgentRunStateService.RunStatus.FINISHED);
            // 发送 bubble_end 表示整个循环真正结束
            sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "finished"));
            // 清理本轮登记；队列跑空才关流（见 endRunAndDrain）
            endRunAndDrain(guard);
          } catch (AttachmentsRequireTools e) {
            attachmentToolsRequired(guard, projectId, userId, executionLog);
          } catch (java.util.concurrent.CancellationException e) {
            handleCancellation(guard, projectId, userId, executionLog);
          } catch (BoundedAttachmentRead.Unavailable e) {
            attachmentReadFailed(guard, projectId, userId, executionLog, e);
          } catch (Throwable e) {
            // 确保异常/Error 时也能正确结束 bubble，避免前端一直显示加载状态且 activeRuns 永久残留。
            //
            // 走 finishWithError 而不是只发一个 SSE：原来这里不落库，于是异常终止的那一轮
            // 在历史里一个字都没有——用户当时看到过工具在跑、看到过半截回复，刷新后全没了
            // （「历史对话吃消息」）。对照 handleStreamErrorTerminal 与 handleCancellation：
            // 两者都存了部分内容。executionLog 一并带上，崩溃轮的过程卡才能回放。
            log.error("Error in onComplete callback for conversation: " + conversationId, LogSafe.trace(e));
            finishWithError(guard, projectId, userId,
                    LlmErrorClassifier.INTERNAL_ERROR_MARKER + ": Callback Error: " + e.getMessage(),
                    executionLog);
          } finally {
            // 流式回调运行在可复用线程池线程上，用完清理 ThreadLocal，防止会话串号
            editorBridgeService.clearCurrentConversationId();
          }
        })), userId, guard, projectId, executionLog));

        // 流式出错处置（零 token 流出才允许重放，否则用户会看到重复内容）：
        // 1. 限流/瞬时错误 → 按类型退避重试本轮（限流 30/60s，瞬时 8/16/32s）
        // 2. 重试预算耗尽或模型下线（404）→ 换备选模型继续，SSE 明说切了哪个
        // 3. 其余 → 终态清理（关 emitter + 复位状态，避免 SSE 挂到超时、前端永久加载）
        // 同 onComplete：错误回调也在 HTTP 线程上，换模型要取平台密钥，身份必须重建
        handler.setOnError(err -> PlatformAiUserScope.run(userId,
                () -> runInTurn(guard, () -> {
          try {
            if (guard.isCancelled()) {
                // 我们自己掐断在途请求换来的那个 IOException 不是故障（计划 K4 ①）：
                // 按错误处置会打 ERROR 状态点、发 error 事件、还可能白白切一次模型，
                // 用户看到的是「点了停止却报错了」。走取消收尾，执行日志一并落库。
                log.info("Stream of run {} ended after cancellation, finishing as cancelled: {}",
                        guard.runId, LogSafe.why(err));
                handleCancellation(guard, projectId, userId, executionLog);
                return;
            }
            if (err instanceof LocalModelCheck.NotLocalException) {
                finishLocalOnly(guard, projectId, userId, executionLog);
                return;
            }
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(err);
            // 用户已经看到这一轮的正文：不是「没有给出回答」，照未知错误处置（只有空白不算正文）
            if (kind == LlmErrorClassifier.Kind.EMPTY_ANSWER && handler.hasStreamedVisibleText()) {
                kind = LlmErrorClassifier.Kind.FATAL;
            }
            final boolean emptyAnswer = kind == LlmErrorClassifier.Kind.EMPTY_ANSWER;
            com.checkba.service.account.AccountException accountError =
                    err instanceof com.checkba.service.account.AccountException ae ? ae : null;
            // 包晴天积分通道的网关拒绝（会员失效/AI 关闭/积分不足/欠扣/暂不可用）：同一账户换模型、
            // 退避重放都无济于事，也不能落到下面的 no_credits（那会打开本应用的充值弹层）
            // The user's own account (dev-board#2863): never retry, change model or fall back to official AI by
            // ourselves; say why and let the user choose. The error is checked too: the user may have switched since.
            boolean ownAccount = LlmErrorClassifier.findOwnAi(err) != null || chatModelFactory.usesOwnAccount();
            String bqtCode = accountError == null && !ownAccount ? com.checkba.service.account.BqtBilling.errorCodeIn(err) : null;
            if (bqtCode != null) {
                accountError = com.checkba.service.account.BqtBilling.rejected(bqtCode);
            }
            boolean platformQuota = accountError == null && !ownAccount && kind == LlmErrorClassifier.Kind.QUOTA_EXHAUSTED
                    && chatModelFactory.resolveProvider() == com.checkba.config.AiModelProperties.Provider.AWD_CLOUD;
            // 0.95.1 winpc QA: on the intl platform, limit_source=openrouter_credits is the balance of OUR OpenRouter
            // account behind the provisioned key, not the user's wallet (that one is the key limit). Topping up would
            // not help and "your credit has run out" would be false: say the service is short on our side.
            if (platformQuota && chatModelFactory.intlPlatform()
                    && "openrouter_credits".equals(LlmErrorClassifier.limitSource(err))) {
                String notice = "platformCreditsUnavailable";
                finishWithError(guard, projectId, userId,
                        "Stream Error: the AI service account could not cover this request (limit_source=openrouter_credits)"
                                + AiFailureNotices.tag(notice), executionLog, AiFailureNotices.text(notice));
                return;
            }
            String creditsNotice = null;
            if (platformQuota && LlmErrorClassifier.affordableTokens(err) > 0) {
                // The wallet still covers part of the request (OpenRouter reserves the output cap up front), so it has
                // not run out: say the balance is too low for this request. Still a top-up case.
                creditsNotice = "balanceTooLowForRequest";
                accountError = new com.checkba.service.account.AccountException(
                        com.checkba.service.account.AccountException.Kind.CONFLICT,
                        AiFailureNotices.text(creditsNotice), "no_credits");
            } else if (platformQuota) {
                accountError = new com.checkba.service.account.AccountException(
                        com.checkba.service.account.AccountException.Kind.CONFLICT,
                        // N9 (rc-0.94.0): steps before the cut-off ran and were charged (the turn footer shows them)
                        com.checkba.service.account.TopUp.text("turnStopped", "账户余额已用完，已在此停止。余额不够的这一步没有扣费，之前完成的步骤计入本轮费用。请充值后重试",
                                "Your account balance has run out, so the AI stopped here. The step the balance could not cover wasn't charged; steps completed before it count toward this turn's cost. Top up and retry"),
                        "no_credits");
            }
            if (accountError != null) {
                noteAssignmentFailure(guard, "no_credits".equals(accountError.getReason())
                        ? (creditsNotice != null ? creditsNotice : AiFailureNotices.QUOTA_EXHAUSTED) : assignmentAccountKey(accountError));
                try {
                    markRunState(guard, AgentRunStateService.RunStatus.ERROR);
                    sendRunEvent(guard, "error", accountErrorPayload(accountError, creditsNotice));
                    if (summaryOnly) {
                        saveNoticeQuietly(guard, projectId, userId, executionLog.toString(),
                                "<final>" + accountError.getMessage() + "</final>");
                    } else {
                        // executionLog 以续写前缀打底：续写失败也不丢已写的那半段
                        saveNoticeQuietly(guard, projectId, userId, executionLog.toString(), accountError.getMessage());
                    }
                } finally {
                    closeSse(guard);
                    endRun(guard);
                }
                return;
            }
            if (summaryOnly && guard.languageRewrite) {
                String rewriteFailed = LangText.of("上面的回复已完整；按你的语言重写说明时出错。",
                        "The reply above is complete; rewriting its note in your language failed.");
                finishWithError(guard, projectId, userId, rewriteFailed, executionLog, rewriteFailed);
                return;
            }
            if (summaryOnly && emptyAnswer) {
                // 正文已写进文档，只是说明没写出来（dev-board#2281）：与收到空回答同一条路，落 #2297 那段如实的说明
                handler.completeWithoutAnswer();
                return;
            }
            if (summaryOnly) {
                String summaryFailed = LangText.of(
                        "文档正文已发往编辑器，但修改说明生成失败；请检查当前文档。",
                        "Document text was sent to the editor, but the change summary failed. Please check the current document.");
                finishWithError(guard, projectId, userId, summaryFailed, executionLog, summaryFailed);
                return;
            }
            // 空回答里只有空白也会算「已流出」，画面上其实什么都没有，不挡换模型；
            // 走官网网关的通道（国内站或国际站律所网关）不自动重放也不自动换模型（dev-board#3172）
            boolean replayable = !guard.websiteGateway
                    && (emptyAnswer || !handler.hasStreamedTokens());
            // 没有给出回答（dev-board#2894）：一轮只为它换一次模型，换过之后不论什么错误都不再换；
            // 本轮已经改动过东西时不换——另一个模型可能把同样的改动再做一遍
            boolean mayChangeModel = !guard.emptyAnswerSwitched && !(emptyAnswer && changedSomething(guard));
            // 同模型退避重放还要求「思考也没流出过」（dev-board#1061）：思考型模型（Kimi K3）一轮纯思考
            // 可以跑到 OkHttp callTimeout（600s），这时正文一个字没出、按上面的判据「可重放」——
            // 原样重放 3 次就是从头再想 3 遍、按输出单价再付 3 遍，而同一家供应商多半还在同一个队里。
            // 已经在思考的轮直接落到下面的故障转移链（换模型重放，用户只是多看一张思考卡），
            // 故障转移不可用或无候选时照常终态收尾。
            // 因空回答换来的模型在接手的那一轮里只发一次付费请求（dev-board#2894）
            boolean sameModelReplayable = replayable && !ownAccount && !handler.hasStreamedReasoning()
                    && !guard.emptyAnswerRoundPending;

            if (sameModelReplayable && kind.retryable() && guard.llmRetries < kind.maxRetries()) {
                int attempt = ++guard.llmRetries;
                long delaySec = kind.retryDelaySeconds(attempt);
                log.warn("LLM error [{}] for {} (attempt {}/{}), retrying in {}s: {}",
                        kind, conversationId, attempt, kind.maxRetries(), delaySec, LogSafe.why(err));
                // 限流/断网/故障三类文案分开：用户看到「服务不可用」而实际是限流排队，会误判成
                // 产品坏了；断网时说「模型服务暂时不可用」更是把人往错的方向带（dev-board#602）。
                sendTextDelta(guard, String.format(switch (kind) {
                    case RATE_LIMITED -> LangText.of(
                            "\n\n> 模型限流等待中，%d 秒后自动继续（第 %d/%d 次）…\n\n",
                            "\n\n> The model is rate limited; continuing automatically in %d s (attempt %d/%d)…\n\n");
                    case NETWORK_UNREACHABLE -> LangText.of(
                            "\n\n> 本机连不上 AI 服务，请检查网络；%d 秒后自动重试（第 %d/%d 次）…\n\n",
                            "\n\n> This machine cannot reach the AI service; check your network. "
                                    + "Retrying in %d s (attempt %d/%d)…\n\n");
                    default -> LangText.of(
                            "\n\n> 模型服务暂时不可用，%d 秒后自动重试（第 %d/%d 次）…\n\n",
                            "\n\n> The model service is temporarily unavailable; retrying in %d s (attempt %d/%d)…\n\n");
                }, delaySec, attempt, kind.maxRetries()));
                // 定时器是自己的单线程池：身份同样要显式重放，否则重放的这一轮取不到平台密钥
                LLM_RETRY_SCHEDULER.schedule(PlatformAiUserScope.wrap(() -> {
                    try {
                        // 同 depth 重放本轮：messages 只在 onComplete 里被追加，失败轮未污染上下文
                        runLoop(model, messages, conversationId, projectId, userId, modelId,
                                depth, executionLog, agentMode, guard);
                    } catch (Throwable retryEx) {
                        log.error("Retry runLoop failed for {}", conversationId, LogSafe.trace(retryEx));
                        handleStreamErrorTerminal(guard, projectId, userId, retryEx, null, executionLog);
                    }
                }), delaySec, java.util.concurrent.TimeUnit.SECONDS);
                return;
            }

            // 上下文溢出的被动恢复通道（对标 dsh context-overflow）：主动压缩靠估算 token 触发，
            // 中文语料按 chars-per-token=2 估会系统性低估，估漏时服务商用 400 兜底证实。
            // 重试凭证 = 压缩确实缩小了消息栈（compact 返回了新实例）；压不动就直接终态，
            // 原样重发必然再撞同一个 400。预算 1 次/轮，成功轮清零（见 onComplete）。
            if (replayable && kind == LlmErrorClassifier.Kind.CONTEXT_OVERFLOW
                    && guard.overflowCompactions < 1 && !guard.emptyAnswerRoundPending) {
                guard.overflowCompactions++;
                if (forceCompactAfterOverflow(messages, conversationId, modelId)) {
                    log.warn("Context overflow for {} confirmed by provider, retrying after forced compaction",
                            conversationId);
                    sendTextDelta(guard, LangText.of(
                            "\n\n> 对话上下文超出模型窗口，已自动压缩较早的内容后重试…\n\n",
                            "\n\n> The conversation exceeded the model's context window; earlier content was compacted automatically, retrying…\n\n"));
                    try {
                        runLoop(model, messages, conversationId, projectId, userId, modelId,
                                depth, executionLog, agentMode, guard);
                    } catch (Throwable retryEx) {
                        log.error("Post-compaction retry failed for {}", conversationId, LogSafe.trace(retryEx));
                        handleStreamErrorTerminal(guard, projectId, userId, retryEx, null, executionLog);
                    }
                    return;
                }
                log.warn("Context overflow for {} but compaction could not shrink the stack, giving up",
                        conversationId);
                // 压不动 = 这个会话此后每发一条消息都会再撞同一堵墙（dev-board#812 K32 ⑥）。
                // 原来这条路只有上面这行 warn，用户看到的是「又失败了」，而唯一的出路
                // （去掉几份附件）没有任何东西指向它——界面上附件标签还好端端挂着。
                sendContextNotice(guard, ContextTurnSink.OVERFLOW);
            }

            // Safety net: OpenRouter refusing a model with 403 "violation of provider Terms Of Service" is FATAL by
            // status, but on the international platform it means a closed-weight model slipped through (our account
            // is restricted to open-weight models). Retry once with the backup model instead of erroring.
            if (replayable && !ownAccount && mayChangeModel && !guard.providerTermsFallbackUsed && chatModelFactory.intlPlatform()
                    && LlmErrorClassifier.isProviderTermsRefusal(err)) {
                guard.providerTermsFallbackUsed = true;
                guard.triedModels.add(modelId == null ? "" : modelId.toLowerCase(java.util.Locale.ROOT));
                // The candidate only counts for a firm account's gateway; the public list has its own backups
                String fallback = chatModelFactory.platformFailover(java.util.Arrays.asList(chatModelFactory.intlDefaultModel()),
                        modelId, guard.triedModels, com.checkba.service.ai.context.ChatMessageText.containsImage(messages));
                if (fallback != null && switchToFailoverModel(fallback, kind, err, messages, conversationId,
                        projectId, userId, modelId, depth, executionLog, agentMode, guard)) {
                    return;
                }
            }

            if (replayable && !ownAccount && mayChangeModel && failoverProperties.isEnabled() && kind.failoverable()) {
                guard.triedModels.add(modelId == null ? "" : modelId.toLowerCase(java.util.Locale.ROOT));
                // 地域拒绝（403 region）时候选必须收窄成区域无关模型：境内从一个国际档模型
                // 切到另一个国际档只会再撞一次同样的 403，白花一次请求还把 triedModels 填满。
                //
                // 消息栈里有图像内容块时同样要收窄成支持视觉的候选：故障转移**只换 modelId、
                // 不换消息栈**（switchToFailoverModel 拿同一个 messages 引用重放），切到读不了图的
                // 备用模型会把 image 块原样重发，换来一个上游 400，而第一个模型的图像 token
                // 已经花掉了；更坏的是这个 400 会被当成新一轮错误继续往下切，一次烧完整条链。
                // 收窄后一个候选都不剩就走终态处置——比白花几次请求诚实。
                // 零留存（#2274，lead 复审 B1/B1'）：本轮起跑的模型（triedModels 第一项，按插入序）是强制零留存的，
                // 或本轮遇到过零留存拒绝（404 data policy，粘在本轮上、进重启检查点）——此后**每一跳**都只许换到同样强制零留存的候选，不论什么错误；
                // 一个都不剩就走终态（零留存拒绝时是「暂时不可用，请重试或换一个模型」），绝不落到会留存的模型上。
                // 拒绝日志在传输层（OpenRouterStreamingChatModel），故障转移关着也记。
                List<String> candidates = failoverProperties.getModels();
                if (kind.requiresZeroRetentionFailover()) guard.zeroRetentionRefused = true;
                if (guard.zeroRetentionRefused
                        || chatModelFactory.isZdrForced(guard.triedModels.iterator().next())) {
                    candidates = zeroRetentionCandidates(candidates, chatModelFactory::isZdrForced);
                }
                String next = chatModelFactory.usesProviderCatalog()
                        ? chatModelFactory.platformFailover(candidates, modelId, guard.triedModels,
                                com.checkba.service.ai.context.ChatMessageText.containsImage(messages))
                        : nextFailoverModel(candidates, modelId, guard.triedModels,
                        kind.requiresRegionAgnosticFailover(),
                        com.checkba.service.ai.context.ChatMessageText.containsImage(messages));
                if (next != null && emptyAnswer) {
                    guard.emptyAnswerSwitched = true;
                    guard.emptyAnswerRoundPending = true;
                }
                if (next != null && switchToFailoverModel(next, kind, err, messages, conversationId,
                        projectId, userId, modelId, depth, executionLog, agentMode, guard)) {
                    return;
                }
            }
            handleStreamErrorTerminal(guard, projectId, userId, err, kind, executionLog);
          } catch (Throwable t) {
            log.error("Unhandled error in onError callback for conversation: " + conversationId, LogSafe.trace(t));
            finishWithError(guard, projectId, userId,
                    LlmErrorClassifier.INTERNAL_ERROR_MARKER + ": Error Callback Failure: " + t.getMessage(),
                    executionLog);
          }
        })));

        // 先完成本地压缩和工具准备，再计模型请求的首字等待时间。
        TurnTimings roundTimings = TurnTimings.start(log, "round", conversationId);
        compactIfNeeded(messages, conversationId, modelId);
        roundTimings.mark("compact");
        // 工具集按本轮活跃文档类型收窄（dev-board#729 ①）。guard.activeDocKind 在本轮起跑时算定，
        // 每轮递归都读同一个值——一轮内工具集必须不变，否则模型刚宣布要调的工具下一轮就消失了。
        // 助理对话从名单出发（dev-board#2588）：下发、list_tools 的清单、关键词披露都从这一份里挑
        // 远程一轮从只读名单出发（dev-board#1918）
        List<ToolSpecification> registered = guard != null && guard.remoteReadOnly
                ? toolRegistry.remoteTurnSpecifications(conversationId, guard.assistantChat)
                : guard != null && guard.assistantChat
                ? toolRegistry.assistantChatSpecifications(conversationId)
                : toolRegistry.getAllSpecifications(conversationId, guard == null ? null : guard.activeDocKind);
        // 再去掉本轮运行期确定用不了的（dev-board#750）。这一层刻意放在编排器而不是注册表里：
        // 可见性的最后一道裁剪本来就在这里（skill 白名单、ASK 只留只读记忆和版本检查工具），而且
        // guard.unusableTools 是**轮次级**状态，只有这里拿得到。
        if (guard != null && !guard.unusableTools.isEmpty()) {
            registered = registered.stream()
                    .filter(s -> !guard.unusableTools.contains(s.name()))
                    .toList();
        }
        // 不带工具（dev-board#3009）：工具的参数会把笔记里的内容带到别处
        // 每一次发给模型之前都重看标记：历史是起跑之后才读的，上一轮的收尾可能刚写进内容
        if (staysLocal(guard)) registered = List.of();
        // list_tools 要列的是「本轮本来能用、只是没下发」的工具，所以记的是收窄之前的候选集。
        if (guard != null) {
            guard.roundCandidates = registered;
        }
        List<ToolSpecification> visible;
        if (guard != null) {
            guard.roundTrimmed = 0;
        }
        if (agentMode == AgentMode.ASK) {
            Set<String> declaredRead = toolRegistry.declaredReadToolNames();
            visible = (chatModelFactory.usesProviderCatalog() || chatModelFactory.usesOwnAccount()) && !chatModelFactory.effectiveModelSupportsTools(modelId)
                    ? List.of() : registered.stream().filter(s -> askAllows(guard, s.name()) || declaredRead.contains(s.name())).toList();
            log.info("Ask mode: generating with {} read-only tools", visible.size());
        } else {
            List<ToolSpecification> afterSkill = skillRouter.visibleTools(guard.runId, registered);
            // skill 的 allowed_tools 本身已经是一次披露；两层叠起来会把 skill 精心挑出来的
            // 工具又藏掉一半，所以这里只在「skill 没裁过」时才做渐进披露（dev-board#810）
            // 与活跃文档类目裁剪（dev-board#1064，在 discloseProgressively 里先于核心集收窄）。
            boolean narrowedBySkill = afterSkill.size() < registered.size();
            visible = new java.util.ArrayList<>(
                    narrowedBySkill ? afterSkill : discloseProgressively(afterSkill, guard));
            // 记忆兜底（dev-board#1073）：只读三个（list/read/search）每轮都补——每轮注入的 Markdown
            // 记忆索引点名要 memory_read；写入三个（write/edit/delete）只在 skill 收窄时补（skill 白名单
            // 不许藏掉记忆能力，这是这条兜底的原始语义），平时归 memory 类目，由关键词 / skill /
            // list_tools / 点名四条路放回。上一轮已经下发过的照补，一轮内只增不减。
            java.util.Set<String> offeredBefore = guard.roundOffered == null ? java.util.Set.of() : guard.roundOffered;
            for (ToolSpecification spec : registered) {
                String name = spec.name();
                // V2 条件核心：list_attached_files 只在本轮有附件时补；doc_restore_checkpoint 只在 pptx 会话
                // 或本轮已有检查点时补（检查点在第一个修改类工具执行前建，之后每轮都补，只增不减）
                boolean keep = ALWAYS_MEMORY_TOOLS.contains(name)
                        || ALWAYS_VAULT_TOOLS.contains(name)
                        || "extract_file_text".equals(name)
                        || (guard.assistantChat && com.checkba.service.assistant.AssistantChatPolicy.ONLY_TOOLS.contains(name))
                        || ("list_attached_files".equals(name) && guard.hasAttachments)
                        || ("doc_restore_checkpoint".equals(name) && restoreCheckpointOffered(guard, conversationId))
                        || (MEMORY_TOOLS.contains(name) && (narrowedBySkill || offeredBefore.contains(name)));
                if (keep && visible.stream().noneMatch(v -> v.name().equals(name))) {
                    visible.add(spec);
                }
            }
            dropIdleCatalog(visible, guard);
            // PLAN 模式在用户批准计划（「执行」按钮以 AGENT 模式另起一轮）之前只给只读工具（dev-board#1978）：
            // 此前只靠提示词约束，模型照样调写入工具直接改了文件。
            if (agentMode == AgentMode.PLAN) {
                visible.removeIf(s -> !toolRegistry.isReadOnlyTool(s.name()));
            }
            // 用户本句说了「不改文件」（dev-board#2531）：只摘掉会改动既有文件的工具；计划、记忆、事项、
            // 全文审阅、新建文件照常可用
            // 只要求标出问题的合同审查同理（dev-board#2826），留下批注与撤销
            visible.removeIf(s -> editRefusal(guard, s.name(), null) != null);
        }
        if (guard != null && guard.assignmentRun) {
            visible = visible.stream().filter(spec -> assignmentRunAllows(guard, spec.name())).toList();
        }
        if (guard != null && guard.localOnly) visible = List.of();
        if (guard != null) {
            java.util.Set<String> offeredNames = new java.util.HashSet<>();
            for (ToolSpecification spec : visible) {
                offeredNames.add(spec.name());
            }
            guard.roundOffered = java.util.Collections.unmodifiableSet(offeredNames);
            if (offeredNames.contains(ToolDisclosurePolicy.CATALOG_TOOL)) {
                guard.catalogOffered = true;
            }
        }
        if (summaryOnly) visible = List.of();
        roundTimings.mark("tools", visible.size());
        roundTimings.done(log);
        // Cancellation/steering may arrive during the bounded decision call, before main generation starts.
        if (guard.isCancelled()) {
            handleCancellation(guard, projectId, userId, executionLog);
            return;
        }
        // 交办运行的花费闸与轮数兜底（dev-board#2509）：判在发请求之前
        if (assignmentRoundStopped(guard, messages, modelId, projectId, userId, executionLog)) return;
        if (guard != null && guard.assignmentDrafting) {
            visible = List.of();   // 写稿的那一轮：一个工具都不给（复审 17 R17-2 B）
        }
        if (guard != null) {
            final List<dev.langchain4j.data.message.ChatMessage> sent = messages;
            final String sentModel = modelId;
            handler.setResendCheck(() -> !guard.emptyAnswerRoundPending && assignmentResendAllowed(guard, sent, sentModel));
        }
        handler.armInactivityWatchdog(STREAM_FIRST_TOKEN_TIMEOUT_SECONDS, STREAM_INACTIVITY_TIMEOUT_SECONDS);
        // 埋点 ai.turn 的 rounds（dev-board#729 ⑥）：一条消息到底跑了几个 LLM 往返，
        // 是「慢在哪」的第一判据（91% 的墙钟在推理上，轮数直接决定总时长）。
        // 被取代的旧轮次不记账——它的 ai.turn 本来就不会闭合（isCurrentRun 契约）。
        if (guard != null && isCurrentRun(guard)) {
            guard.llmRounds++;
            telemetryTurnTracker.noteRound(conversationId);
        }
        // 出字后停滞换家只给一次回合的第一轮（dev-board#2233）：后续轮次已有工具结果与正文在前，换家代价与风险都更大
        handler.setStallRequeueAllowed(guard != null && guard.llmRounds == 1);
        handler.setPreTextStallSeconds(preTextStallSeconds);
        log.info("[Round] conv={} depth={} round={} tools={} trimmed={} expanded={} messages={} toolsHash={} toolsOrderHash={}",
                conversationId, depth, guard == null ? -1 : guard.llmRounds, visible.size(),
                guard == null ? 0 : guard.roundTrimmed,
                guard == null ? java.util.Set.of() : guard.expandedToolCategories, messages.size(),
                toolNamesHash(visible, true), toolNamesHash(visible, false));
        try {
            // 在途请求的句柄交给本轮的 RunGuard，「停止」才掐得断它（计划 K4 ①）。
            // trackInflight 自己会补查一次取消标志：请求刚发出、标志恰好落在这两步之间时，
            // 不补这一下那次请求就永远没人去掐。
            // Re-resolve on every round: logout/zero balance must stop continuation, and an
            // account switch must never keep spending the previous model instance's key.
            // A chat that used notes set to local AI only: the one door every round leaves through (dev-board#3009)
            if (guard != null && guard.localOnly && localModelCheck == null) throw new LocalModelCheck.NotLocalException();
            StreamingChatLanguageModel currentModel = guard != null && guard.localOnly
                    ? localModelCheck.require(modelId, () -> chatModelFactory.getStreamingChatModel(modelId))
                    : resolveStreamingModel(modelId, guard);
            // Reading attachments and compacting take time: a region lost since the start of the round gives another model
            // here under the old name. Answered in onError, which switches openly (dev-board#2989).
            if (chatModelFactory.regionReplacement(modelId, com.checkba.service.ai.context.ChatMessageText.containsImage(messages)) != null) {
                throw new ChatModelFactory.RegionNotAllowedException(modelId);
            }
            handler.setLastingMessages(lastingMessages(guard, messages));
            // 交办计数（走查 B2）：拿到模型、马上发请求才算一次；拿模型时就失败（没登录、模型下架、余额不足）不算
            if (guard.assignmentRun && guard.conversationId != null) {
                assignmentModelRequests.merge(guard.conversationId, 1, Integer::sum);
            }
            // 套餐账户靠这个范围认出同一个对话，好把工具结果交回等着的官方程序。线程上下文不能当依据：
            // 工具跑完会清空它，子任务的线程上又带着父对话的编号。
            List<ToolSpecification> offered = visible;
            guard.trackInflight(com.checkba.service.ai.own.plan.PlanConversationManager.inConversation(
                    guard.userId, conversationId,
                    projectId != null && projectId.matches("\\d{1,18}") ? Long.valueOf(projectId) : null,
                    () -> startGeneration(currentModel, messages, offered, handler)));
        } catch (Exception e) {
            // 同步抛错与异步失败共用终态闸：取消看门狗并执行有限重试 / 模型切换。
            handler.onError(e);
        }
    }

    /**
     * 下发工具名的短哈希，只进 [Round] 日志（提示缓存观测）：tools 数组在服务商的缓存前缀里，
     * 两轮之间 sorted=true 的哈希变了 = 下发集合变了，sorted=false 的哈希变了 = 集合或顺序变了，前缀缓存都会失效。
     */
    static String toolNamesHash(List<ToolSpecification> specs, boolean sorted) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (ToolSpecification spec : specs) names.add(spec.name());
        if (sorted) java.util.Collections.sort(names);
        return Integer.toHexString(String.join(",", names).hashCode());
    }

    /** dev-board#2413: rounds the model may spend on tools after a streamed body before the summary round is forced. */
    static final int POST_STREAM_TOOL_ROUND_CAP = 6;

    /** The text a user would see from a final answer: no thinking, process blocks, tool markup or tags. */
    static String userVisibleText(String content) {
        if (content == null) return "";
        String t = content.replaceAll("(?s)<thinking>.*?</thinking>", "")
                .replaceAll("(?s)<process\\b[^>]*>.*?</process>", "")
                .replaceAll("(?s)<tool_code>.*?</tool_code>", "")
                .replaceAll("(?s)<tool_output\\b[^>]*>.*?</tool_output>", "")
                .replaceAll("</?[A-Za-z_][^>]*>", "");
        return t.strip();
    }

    /** The summary-round reminder: after the document stream, or after edits made with tools (dev-board#2413). */
    static String summaryReminder(boolean afterStream) {
        String zhLead = afterStream ? "[系统提醒] 文档正文生成已结束，但你尚未给用户书面汇报。" : "[系统提醒] 文档修改已完成，但你尚未给用户书面汇报。";
        String enLead = afterStream ? "[System reminder] Document text generation ended without a written report to the user. "
                : "[System reminder] The document edits are done, but there is no written report to the user. ";
        return LangText.of(zhLead
                        + "请仅用 <final> 向用户简要说明写了什么、关键取舍，以及需要用户补充或核对的内容（如占位待填项、待核对的法条）。不要重写正文或调用工具。不要说文档已保存或已核对（保存状态由编辑器显示），也不要提「回读」「核验」「流式写入」这类内部步骤。汇报用用户提问所用的语言写（请求是应用自动生成的就用界面语言），即使文档是另一种语言。",
                enLead + "Reply only with <final>, briefly telling the user what was written, the key choices, and what the user should fill in or check (placeholders, statutes to verify). Do not repeat the document or call tools. Do not say the document was saved or checked (the editor shows its save status), and do not mention internal steps such as read-back, verification or streaming. Write the report in the language of the user's request (the app language if the request was generated by the app), even if the document is in another language.");
    }

    /**
     * The closing note the user reads (dev-board#2435): the {@code <final>} blocks when there are any; otherwise the
     * visible text, except after a document stream, whose content still holds the body that went into the document.
     */
    static String closingNoteText(String content, boolean streamed) {
        if (content == null) return "";
        var m = java.util.regex.Pattern.compile("(?s)<final\\b[^>]*>(.*?)</final>").matcher(content);
        StringBuilder finals = new StringBuilder();
        while (m.find()) finals.append(m.group(1)).append('\n');
        if (finals.length() > 0) return userVisibleText(finals.toString());
        return streamed ? "" : userVisibleText(content);
    }

    private static boolean hasDocumentSummary(String content) {
        if (content == null) return false;
        var matcher = java.util.regex.Pattern.compile("(?s)<final\\b[^>]*>(.*?)</final>").matcher(content);
        while (matcher.find()) if (!matcher.group(1).isBlank()) return true;
        return false;
    }

    /** 汇报轮的回复是一个工具调用而不是汇报：原生调用，或正文里有文本协议调用。截断与空回复不算（不值得再跑一轮）。 */
    static boolean isToolCallOnlySummary(dev.langchain4j.data.message.AiMessage message) {
        if (message == null) return false;
        if (message.hasToolExecutionRequests()) return true;
        String text = message.text();
        // 本地 Ollama 流不经 OpenRouterStreamingChatModel，DSML 原文可能直达这里
        return text != null && DsmlToolCalls.rewrite(text, java.util.Set.of()).text().contains("<tool_code>");
    }

    /** dev-board#2255: summary fallback when the model wrote the body but gave no usable summary (20 locales). */
    static final java.util.Map<String, String> SUMMARY_FALLBACK = java.util.Map.ofEntries(
            java.util.Map.entry("zh-CN", "正文已发往{doc}。AI 没有生成修改说明，请浏览全文核对；保存情况以编辑器显示的状态为准。"),
            java.util.Map.entry("zh-TW", "正文已傳送至{doc}。AI 沒有產生修改說明，請瀏覽全文核對；儲存情況以編輯器顯示的狀態為準。"),
            java.util.Map.entry("en-US", "The text was sent to {doc}. The AI did not produce a summary of the changes; please read through the document to check it. The save status is shown in the editor."),
            java.util.Map.entry("ja-JP", "本文を{doc}に送信しました。AI が変更内容の説明を作成できなかったため、全文を確認してください。保存の状況はエディターの表示で確認できます。"),
            java.util.Map.entry("ko-KR", "본문을 {doc}(으)로 보냈습니다. AI가 변경 요약을 작성하지 못했으니 전체 내용을 확인해 주세요. 저장 상태는 편집기에 표시됩니다."),
            java.util.Map.entry("th-TH", "ส่งเนื้อหาไปยัง {doc} แล้ว AI ไม่ได้สรุปการแก้ไข โปรดอ่านทั้งเอกสารเพื่อตรวจสอบ สถานะการบันทึกแสดงอยู่ในตัวแก้ไข"),
            java.util.Map.entry("ms-MY", "Teks telah dihantar ke {doc}. AI tidak menghasilkan ringkasan perubahan; sila baca keseluruhan dokumen untuk menyemaknya. Status simpanan dipaparkan dalam editor."),
            java.util.Map.entry("id-ID", "Teks telah dikirim ke {doc}. AI tidak membuat ringkasan perubahan; silakan baca seluruh dokumen untuk memeriksanya. Status penyimpanan ditampilkan di editor."),
            java.util.Map.entry("vi-VN", "Nội dung đã được gửi tới {doc}. AI không tạo được phần tóm tắt thay đổi; vui lòng đọc toàn bộ tài liệu để kiểm tra. Trạng thái lưu được hiển thị trong trình soạn thảo."),
            java.util.Map.entry("fr-FR", "Le texte a été envoyé vers {doc}. L’IA n’a pas produit de résumé des modifications ; relisez le document pour le vérifier. L’état de l’enregistrement est indiqué dans l’éditeur."),
            java.util.Map.entry("de-DE", "Der Text wurde an {doc} gesendet. Die KI hat keine Zusammenfassung der Änderungen erstellt; bitte lesen Sie das Dokument zur Kontrolle durch. Den Speicherstatus zeigt der Editor an."),
            java.util.Map.entry("es-ES", "El texto se ha enviado a {doc}. La IA no generó un resumen de los cambios; revise el documento completo para comprobarlo. El estado de guardado se muestra en el editor."),
            java.util.Map.entry("pt-BR", "O texto foi enviado para {doc}. A IA não gerou um resumo das alterações; leia o documento inteiro para conferir. O status do salvamento aparece no editor."),
            java.util.Map.entry("it-IT", "Il testo è stato inviato a {doc}. L’IA non ha prodotto un riepilogo delle modifiche; rileggi il documento per verificarlo. Lo stato del salvataggio è indicato nell’editor."),
            java.util.Map.entry("ru-RU", "Текст отправлен в {doc}. ИИ не составил сводку изменений; просмотрите документ целиком, чтобы проверить его. Состояние сохранения показано в редакторе."),
            java.util.Map.entry("el-GR", "Το κείμενο στάλθηκε στο {doc}. Η ΤΝ δεν παρήγαγε σύνοψη των αλλαγών· διαβάστε όλο το έγγραφο για έλεγχο. Η κατάσταση αποθήκευσης εμφανίζεται στον επεξεργαστή."),
            java.util.Map.entry("tr-TR", "Metin {doc} belgesine gönderildi. Yapay zekâ değişikliklerin özetini oluşturmadı; kontrol için belgenin tamamını okuyun. Kaydetme durumu düzenleyicide gösterilir."),
            java.util.Map.entry("nl-NL", "De tekst is naar {doc} gestuurd. De AI heeft geen samenvatting van de wijzigingen gemaakt; lees het document door om het te controleren. De opslagstatus staat in de editor."),
            java.util.Map.entry("hi-IN", "पाठ {doc} में भेज दिया गया है। AI बदलावों का सारांश नहीं बना सका; कृपया जाँच के लिए पूरा दस्तावेज़ पढ़ें। सहेजने की स्थिति संपादक में दिखती है।"),
            java.util.Map.entry("ar-SA", "أُرسل النص إلى {doc}. لم يُنشئ الذكاء الاصطناعي ملخصًا للتغييرات؛ يُرجى قراءة المستند كاملًا للتحقق منه. تظهر حالة الحفظ في المحرر."));
    /**
     * dev-board#2262: same fallback when the editor proved the save — the flush receipt of the stream and a COMPLETE
     * save of the same document, from the same editor session, whose edit generation covers that receipt.
     */
    static final java.util.Map<String, String> SUMMARY_FALLBACK_SAVED = java.util.Map.ofEntries(
            java.util.Map.entry("zh-CN", "正文已写入{doc}，文档已保存。AI 没有生成修改说明，请浏览全文核对。"),
            java.util.Map.entry("zh-TW", "正文已寫入{doc}，文件已儲存。AI 沒有產生修改說明，請瀏覽全文核對。"),
            java.util.Map.entry("en-US", "The text was written into {doc} and the document has been saved. The AI did not produce a summary of the changes; please read through the document to check it."),
            java.util.Map.entry("ja-JP", "本文を{doc}に書き込み、文書を保存しました。AI が変更内容の説明を作成できなかったため、全文を確認してください。"),
            java.util.Map.entry("ko-KR", "본문을 {doc}에 작성했고 문서를 저장했습니다. AI가 변경 요약을 작성하지 못했으니 전체 내용을 확인해 주세요."),
            java.util.Map.entry("th-TH", "เขียนเนื้อหาลงใน {doc} และบันทึกเอกสารแล้ว AI ไม่ได้สรุปการแก้ไข โปรดอ่านทั้งเอกสารเพื่อตรวจสอบ"),
            java.util.Map.entry("ms-MY", "Teks telah ditulis ke dalam {doc} dan dokumen telah disimpan. AI tidak menghasilkan ringkasan perubahan; sila baca keseluruhan dokumen untuk menyemaknya."),
            java.util.Map.entry("id-ID", "Teks telah ditulis ke {doc} dan dokumen telah disimpan. AI tidak membuat ringkasan perubahan; silakan baca seluruh dokumen untuk memeriksanya."),
            java.util.Map.entry("vi-VN", "Nội dung đã được ghi vào {doc} và tài liệu đã được lưu. AI không tạo được phần tóm tắt thay đổi; vui lòng đọc toàn bộ tài liệu để kiểm tra."),
            java.util.Map.entry("fr-FR", "Le texte a été écrit dans {doc} et le document a été enregistré. L’IA n’a pas produit de résumé des modifications ; relisez le document pour le vérifier."),
            java.util.Map.entry("de-DE", "Der Text wurde in {doc} geschrieben und das Dokument wurde gespeichert. Die KI hat keine Zusammenfassung der Änderungen erstellt; bitte lesen Sie das Dokument zur Kontrolle durch."),
            java.util.Map.entry("es-ES", "El texto se ha escrito en {doc} y el documento se ha guardado. La IA no generó un resumen de los cambios; revise el documento completo para comprobarlo."),
            java.util.Map.entry("pt-BR", "O texto foi escrito em {doc} e o documento foi salvo. A IA não gerou um resumo das alterações; leia o documento inteiro para conferir."),
            java.util.Map.entry("it-IT", "Il testo è stato scritto in {doc} e il documento è stato salvato. L’IA non ha prodotto un riepilogo delle modifiche; rileggi il documento per verificarlo."),
            java.util.Map.entry("ru-RU", "Текст записан в {doc}, документ сохранён. ИИ не составил сводку изменений; просмотрите документ целиком, чтобы проверить его."),
            java.util.Map.entry("el-GR", "Το κείμενο γράφτηκε στο {doc} και το έγγραφο αποθηκεύτηκε. Η ΤΝ δεν παρήγαγε σύνοψη των αλλαγών· διαβάστε όλο το έγγραφο για έλεγχο."),
            java.util.Map.entry("tr-TR", "Metin {doc} belgesine yazıldı ve belge kaydedildi. Yapay zekâ değişikliklerin özetini oluşturmadı; kontrol için belgenin tamamını okuyun."),
            java.util.Map.entry("nl-NL", "De tekst is in {doc} geschreven en het document is opgeslagen. De AI heeft geen samenvatting van de wijzigingen gemaakt; lees het document door om het te controleren."),
            java.util.Map.entry("hi-IN", "पाठ {doc} में लिख दिया गया है और दस्तावेज़ सहेज लिया गया है। AI बदलावों का सारांश नहीं बना सका; कृपया जाँच के लिए पूरा दस्तावेज़ पढ़ें।"),
            java.util.Map.entry("ar-SA", "كُتب النص في {doc} وحُفظ المستند. لم يُنشئ الذكاء الاصطناعي ملخصًا للتغييرات؛ يُرجى قراءة المستند كاملًا للتحقق منه."));
    private static final java.util.Map<String, String> SUMMARY_FALLBACK_CURRENT_DOC = java.util.Map.ofEntries(
            java.util.Map.entry("zh-CN", "当前文档"),
            java.util.Map.entry("zh-TW", "目前文件"),
            java.util.Map.entry("en-US", "the current document"),
            java.util.Map.entry("ja-JP", "現在の文書"),
            java.util.Map.entry("ko-KR", "현재 문서"),
            java.util.Map.entry("th-TH", "เอกสารปัจจุบัน"),
            java.util.Map.entry("ms-MY", "dokumen semasa"),
            java.util.Map.entry("id-ID", "dokumen saat ini"),
            java.util.Map.entry("vi-VN", "tài liệu hiện tại"),
            java.util.Map.entry("fr-FR", "le document actuel"),
            java.util.Map.entry("de-DE", "das aktuelle Dokument"),
            java.util.Map.entry("es-ES", "el documento actual"),
            java.util.Map.entry("pt-BR", "o documento atual"),
            java.util.Map.entry("it-IT", "il documento corrente"),
            java.util.Map.entry("ru-RU", "текущий документ"),
            java.util.Map.entry("el-GR", "το τρέχον έγγραφο"),
            java.util.Map.entry("tr-TR", "mevcut belge"),
            java.util.Map.entry("nl-NL", "het huidige document"),
            java.util.Map.entry("hi-IN", "वर्तमान दस्तावेज़"),
            java.util.Map.entry("ar-SA", "المستند الحالي"));

    /**
     * Factual reply when the summary-only round produced nothing usable (blank, a tool call twice, cut off, markup).
     * rc1 (dev-board#2255): DeepSeek-V4-Pro answered both summary rounds empty. The reply states only what is certain
     * (which document got the body, no change summary). It says "saved" only when {@code saved} is proven
     * ({@link #summarySaveConfirmed}); otherwise it points to the editor's own save status, because a save that
     * landed after the stream may have been exported before the last write. It never claims a read-back.
     */
    static String documentSummaryFallback(RunGuard guard) {
        return documentSummaryFallback(guard, false);
    }

    static String documentSummaryFallback(RunGuard guard, boolean saved) {
        String name = guard == null ? null : guard.activeFileName;
        String doc = name == null || name.isBlank() ? LangText.of(SUMMARY_FALLBACK_CURRENT_DOC)
                : (LangText.locale().code().startsWith("zh") ? "《" + name + "》"
                : LangText.locale().code().equals("ja-JP") ? "「" + name + "」" : "\u201c" + name + "\u201d");
        return LangText.of(saved ? SUMMARY_FALLBACK_SAVED : SUMMARY_FALLBACK).replace("{doc}", doc);
    }

    /**
     * dev-board#2262 (option A): the document this turn wrote is proven saved only if the editor's receipt for the
     * turn's last write (the doc_stream_end flush, or the last editor command) carries its session and edit generation,
     * and a COMPLETE save of the active file from that same session has an edit generation at least as high. An old
     * editor (no generation), a failed or unanswered receipt, a save exported before the write, a save of another
     * document, and a save from before an editor restart or reload all give false. Nothing waits for a save here.
     */
    boolean summarySaveConfirmed(RunGuard guard) {
        com.checkba.service.ProjectFileContentService contents = fileContentService;
        if (guard == null || guard.activeFileId == null || contents == null) return false;
        EditorBridgeService.WriteMark mark = editorBridgeService.lastWriteMark(guard.conversationId);
        return mark != null && mark.known()
                && contents.savedThrough(guard.activeFileId, mark.editSession(), mark.editGen());
    }

    /** Bounded wait for a covering save before the fallback decides (dev-board#2262); tests shorten it. */
    long summarySaveWaitMs = 20_000;
    long summarySaveWaitPollMs = 200;

    /**
     * Only on the fallback path. The run stays open, so the chat input stays usable (a message sent now is steering
     * for this run): such a message, the user's stop, the run being replaced, the page's SSE going away, or a receipt
     * that can no longer prove anything (old editor, failed flush) ends the wait at once with what is known then.
     */
    boolean awaitSummarySave(RunGuard guard) {
        if (summarySaveConfirmed(guard)) return true;
        // dev-board#2407: the wait can take seconds; the page shows that the save is being confirmed meanwhile
        sendRunEvent(guard, "save_wait", "{\"waiting\":true}");
        try {
            return awaitSummarySaveLoop(guard);
        } finally {
            sendRunEvent(guard, "save_wait", "{\"waiting\":false}");
        }
    }

    private boolean awaitSummarySaveLoop(RunGuard guard) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(summarySaveWaitMs);
        while (true) {
            if (summarySaveConfirmed(guard)) return true;
            AgentInboxService inbox = inboxService;
            if (System.nanoTime() >= deadline || guard == null || guard.isCancelled() || !isCurrentRun(guard)
                    || fileContentService == null || !editorBridgeService.mayStillProveWrite(guard.conversationId)
                    || !editorBridgeService.isEditorConnected(guard.conversationId)
                    || (inbox != null && inbox.hasPendingSteering(guard.conversationId, guard.remoteReadOnly))) return false;
            try {
                Thread.sleep(summarySaveWaitPollMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /**
     * doc_stream_end payload as JSON; a stream that wrote text also asks the editor for its flush receipt (dev-board#2262).
     * JSON, not a Map: SseEmitterService sends String.valueOf(data), and a Map's toString ("{wrote=true}") is not
     * JSON, so the page parsed it to {} and never sent the receipt (found on the real-model rig, row A-2262-1).
     */
    String streamEndPayload(RunGuard guard, boolean wrote) {
        java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("status", "finished");
        payload.put("wrote", wrote);
        if (wrote && isCurrentRun(guard)) {
            payload.put("conversationId", guard.conversationId);
            payload.put("receiptId", editorBridgeService.expectStreamEndReceipt(guard.conversationId));
        }
        return streamEndJson(payload, wrote);
    }

    /** doc_stream_end must reach the page as JSON on every path, the error path included (review of #2345). */
    static String streamEndJson(java.util.Map<String, Object> payload, boolean wrote) {
        try {
            return SKILL_UPDATE_MAPPER.writeValueAsString(payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException impossible) {
            return "{\"status\":\"" + payload.get("status") + "\",\"wrote\":" + wrote + "}";
        }
    }

    private static String documentSummaryReply(dev.langchain4j.data.message.AiMessage message,
                                               dev.langchain4j.model.output.FinishReason reason, RunGuard guard,
                                               java.util.function.BooleanSupplier saved) {
        String text = message == null || message.text() == null ? ""
                : DsmlToolCalls.rewrite(message.text(), java.util.Set.of()).text().trim();
        if (text.startsWith("<final>") && text.endsWith("</final>")) {
            text = text.substring(7, text.length() - 8).trim();
        }
        if (message == null || message.hasToolExecutionRequests() || text.isBlank()
                || reason == dev.langchain4j.model.output.FinishReason.LENGTH
                || java.util.regex.Pattern.compile("</?[A-Za-z_][^>]*>").matcher(text).find()) {
            text = documentSummaryFallback(guard, saved.getAsBoolean());
        }
        return "<final>" + text + "</final>";
    }

    /** 逐字写进文档的正文没写完整（或分不清）时，汇报第一句先说这件事：模型只管生成，不知道页面写成了没有。 */
    static String withStreamWriteProblem(String summary, EditorBridgeService.StreamWrite outcome) {
        if (outcome == null || outcome == EditorBridgeService.StreamWrite.WRITTEN) return summary;
        return "<final>" + streamWriteNotice(outcome) + "\n\n" + summary.substring("<final>".length());
    }

    private static String streamWriteNotice(EditorBridgeService.StreamWrite outcome) {
        return outcome == EditorBridgeService.StreamWrite.INCOMPLETE
                ? LangText.of("这次生成的正文没有完整写进文档，请打开文档核对，缺少的部分需要重新生成。",
                        "The text generated this time was not fully written to the document. Please check the document; the missing part needs to be generated again.")
                : LangText.of("不确定这次生成的正文是否已完整写进文档，请打开文档核对。",
                        "It is not certain that the text generated this time was fully written to the document. Please check the document.");
    }

    /** 逐字写入有问题、本轮还没说过时返回它（并记为已说）；都写进去了或已说过返回 null。会等页面的回执。 */
    private EditorBridgeService.StreamWrite untoldStreamWrite(RunGuard guard) {
        if (guard.streamWriteTold) return null;
        EditorBridgeService.StreamWrite outcome = editorBridgeService.streamWriteOutcome(guard.conversationId);
        if (outcome == null || outcome == EditorBridgeService.StreamWrite.WRITTEN) return null;
        guard.streamWriteTold = true;
        return outcome;
    }

    /** 没写完整的那次写入，记成一步没成功的操作：步骤角标和文件卡都从它来，重开对话也看得到。 */
    private String streamWriteStep(EditorBridgeService.StreamWrite outcome) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("error", streamWriteNotice(outcome));
        if (outcome == EditorBridgeService.StreamWrite.INCOMPLETE) result.put("code", "EDITOR_NOT_EXECUTED");
        else result.put("outcomeUnknown", true);
        String json;
        try { json = SKILL_UPDATE_MAPPER.writeValueAsString(result); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
        return String.format("<process name=\"%s\"><tool_code>doc_start_stream()</tool_code></process>"
                        + "<tool_output status=\"FAILURE\">%s</tool_output>\n",
                displayNameOf("doc_start_stream").replace("\"", "'"), AgentTagProtocol.escape(json));
    }

    /**
     * 正常收尾（完成、暂停、反问、等审批、等组件）存档前调用：把没写完整的那一步和一句提醒发给界面，
     * 并原样返回，由调用方接在要存的正文后面。没有问题或本轮已说过时是空串。取消和出错不走这里。
     */
    private String streamWriteNote(RunGuard guard) {
        EditorBridgeService.StreamWrite outcome = untoldStreamWrite(guard);
        if (outcome == null) return "";
        String note = "\n" + streamWriteStep(outcome) + "\n\n" + streamWriteNotice(outcome);
        sendTextDelta(guard, note);
        return note;
    }

    /**
     * 模型调过 {@code list_tools(category)} 之后，把那个类目记进本轮的展开集（dev-board#810）。
     *
     * <p>展开记在编排器而不是工具里：它是<b>轮次级</b>状态，只有 {@link RunGuard} 拿得到，
     * 和 {@code guard.unusableTools} / {@code guard.activeDocKind} 是同一类东西。
     * 失败的调用不记——模型拿到的是一句错误，没看到任何签名。
     */
    private void noteToolCategoryExpansion(RunGuard guard, String toolName, String argsJson,
                                           ToolRegistry.ToolResult result,
                                           java.util.Set<String> disclosedCategories) {
        ToolDisclosurePolicy policy = this.toolDisclosurePolicy;
        if (guard == null || result == null) {
            return;
        }
        if (policy != null && toolName != null) {
            // LRU 依据：被调用过的工具所在类目算「刚用过」
            String used = policy.ruleCategoryOf(toolName);
            guard.categoryLastUsed.put(used, guard.llmRounds);
            guard.categoryLastUsed.put(ToolDisclosurePolicy.TOOL_KEY + toolName, guard.llmRounds);
        }
        // use_skill 的生效登记与披露开关无关（dev-board#1065）：restrict skill 的白名单要登记，
        // 哪怕这一轮既没开渐进披露、也没开着文档。
        if (com.checkba.service.ai.tools.SkillTools.TOOL_NAME.equals(toolName)) {
            if (result.success()) {
                noteSkillActivation(guard, extractArg(argsJson, "skillId"), policy);
            }
            return;
        }
        if (policy == null
                || (!policy.isEnabled() && !guard.assistedDisclosure && !guard.docCategoryTrimActive)) {
            return;
        }
        if (ToolDisclosurePolicy.CATALOG_TOOL.equals(toolName)) {
            if (!result.success()) {
                return;
            }
            // 类目参数按参数解析（工具没真跑时——例如回放桩——也记得上）；names / query 给了时 category 被忽略，
            // 那两种模式展示了哪些工具只有工具自己知道，经 disclosedCategories 回写，两条路取并集。
            boolean searchMode = hasNonBlankArg(argsJson, "names") || hasNonBlankArg(argsJson, "query");
            java.util.Set<String> expanded = new java.util.LinkedHashSet<>(searchMode
                    ? java.util.Set.of() : policy.parseCategories(extractArg(argsJson, "category")));
            if (disclosedCategories != null) {
                for (String category : disclosedCategories) {
                    if (category.startsWith(ToolDisclosurePolicy.TOOL_KEY)) {
                        // names / query 模式：只放回这几个工具，不连带类目；本轮与下一轮内不被封顶收回
                        String name = category.substring(ToolDisclosurePolicy.TOOL_KEY.length());
                        if (guard.requestedToolNames.put(name, guard.llmRounds) == null) {
                            log.info("[Disclosure] conv={} list_tools 按名放回 {}（下一轮生效）", guard.conversationId, name);
                        }
                        guard.categoryAskedAt.put(category, guard.llmRounds);
                        guard.categoryLastUsed.put(category, guard.llmRounds);
                    } else if (policy.categoryNames().contains(category)) {
                        expanded.add(category);
                    }
                }
            }
            for (String category : expanded) {
                guard.categoryAskedAt.put(category, guard.llmRounds);
                guard.categoryLastUsed.put(category, guard.llmRounds);
            }
            if (!expanded.isEmpty() && guard.expandedToolCategories.addAll(expanded)) {
                log.info("[Disclosure] conv={} 展开类目 {}（下一轮生效），当前展开集 {}",
                        guard.conversationId, expanded, guard.expandedToolCategories);
            }
            return;
        }
        // 模型直接点名调了一个本轮没下发的工具（dev-board#1064；XML 兜底与原生 function calling 同一条路，
        // 都经 dispatchTool 到这里——宿主/能力闸在 ToolRegistry.resolve、确认闸与 ASK 闸在分发之前，P7 回放钉住）：它要的就是那一类，
        // 把同类工具下一轮放回来——不然它每调一个同类工具都得再点一次名，或者干脆以为没有。
        // 只认真的登记着的工具（found）；本轮下发集为空说明还没进过 runLoop，不判。
        java.util.Set<String> offered = guard.roundOffered;
        if (!result.found() || offered == null || offered.isEmpty() || offered.contains(toolName)) {
            return;
        }
        String category = policy.categoryOf(toolName);
        if (!"core".equals(category) && guard.expandedToolCategories.add(category)) {
            log.info("[Disclosure] conv={} 模型点名调了未下发的 {}，放回类目 {}（下一轮生效），当前展开集 {}",
                    guard.conversationId, toolName, category, guard.expandedToolCategories);
        }
    }

    /**
     * 模型调过 {@code use_skill} 之后登记那个 skill（dev-board#1065，skill 生效的第三条路）。
     *
     * <p>两件事，都<b>只加不减</b>、都下一轮生效：① 白名单涉及的类目放回展开集（被渐进披露或活跃文档类目裁剪
     * 藏着的那几类回来）；② {@code restrict} 的登记进 {@link com.checkba.service.ai.skill.SkillRouter#activateMidRun}，
     * 起跑时就被别的 skill 裁过的回合里，它的白名单并到那份裁剪结果上。中途生效的 skill 绝不收窄——
     * 模型前几轮看过的工具下一轮不能消失（「一轮内工具集不变」），所以不走起跑时那条「裁到白名单」的路。
     */
    private void noteSkillActivation(RunGuard guard, String skillId, ToolDisclosurePolicy policy) {
        java.util.Optional<com.checkba.service.ai.skill.SkillDefinition> def =
                skillRouter.activateMidRun(guard.conversationId, guard.runId, skillId);
        if (def.isEmpty()) {
            return;
        }
        java.util.Set<String> putBack = java.util.Set.of();
        if (def.get().getAllowedTools() != null) {
            guard.skillToolNames.addAll(def.get().getAllowedTools());
        }
        log.info("[Skill] conv={} 模型调 use_skill 生效 {}，放回类目 {}（下一轮生效），当前展开集 {}",
                guard.conversationId, def.get().getId(), putBack, guard.expandedToolCategories);
    }

    /** 工具参数里这个键是不是非空（解析不了按没有算——与 extractArg 那个「回落原串」的口径刻意不同）。 */
    private static boolean hasNonBlankArg(String argsJson, String key) {
        if (argsJson == null || argsJson.isBlank()) {
            return false;
        }
        try {
            String value = cn.hutool.json.JSONUtil.parseObj(argsJson).getStr(key);
            return value != null && !value.isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 工具类目的起跑准备（dev-board#1064）：判定本轮做不做活跃文档类目裁剪，并在<b>渐进披露开着或
     * 类目裁剪生效</b>时，把用户输入的关键词与生效 skill 的白名单涉及的类目预先放回展开集。只在起跑时调一次。
     *
     * <p>预放回原先只在类目裁剪生效时做（那时渐进披露默认关）。渐进披露默认打开之后，
     * 没开文档的会话（纯对话、Office 任务窗格）里同样只下发核心集——「帮我建个事项」若不预放回
     * task 类目，就要先花一轮 list_tools，下一轮工具集一变提示缓存还得整段重付（09-29 实测 T-B 20/20 如此）。
     *
     * <p>ASK 模式只下发只读记忆和版本检查工具，裁不裁、放不放回都一样，不做。
     */
    private void prepareToolCategoryPutBack(RunGuard guard, String userMessage, AgentMode agentMode,
                                            java.util.List<dev.langchain4j.data.message.ChatMessage> history) {
        ToolDisclosurePolicy policy = this.toolDisclosurePolicy;
        if (guard == null || policy == null || agentMode == AgentMode.ASK) {
            return;
        }
        guard.docCategoryTrimActive = !policy.hiddenCategoriesFor(guard.activeDocKind).isEmpty();
        if (!guard.docCategoryTrimActive && !policy.isEnabled()) {
            return;
        }
        java.util.Set<String> putBack = new java.util.LinkedHashSet<>(policy.categoriesPutBackFor(userMessage));
        // 跟进上一条回复的事（「那个标记为完成」）：上一条回复用过的类目一并放回（dev-board#1981）
        putBack.addAll(policy.categoriesUsedInLastReply(history));
        for (com.checkba.service.ai.skill.SkillRouter.ActiveSkill skill : skillRouter.activeSkills(guard.runId)) {
            if (skill.definition().getAllowedTools() != null) {
                guard.skillToolNames.addAll(skill.definition().getAllowedTools());
            }
        }
        guard.expandedToolCategories.addAll(putBack);
        for (String name : policy.toolsHintedBy(userMessage, guard.activeDocKind)) {
            guard.requestedToolNames.putIfAbsent(name, 0);
        }
        guard.noFileBaselineCategories = new java.util.HashSet<>(guard.expandedToolCategories);
        log.info("[ToolVisibility] conv={} 活跃文档 {} 按类目裁剪 {}，渐进披露 {}，预先放回类目 {}（关键词/skill）",
                guard.conversationId, guard.activeDocKind,
                policy.hiddenCategoriesFor(guard.activeDocKind), policy.isEnabled() ? "开" : "关", putBack);
    }

    /**
     * 本轮什么都没藏时不下发 list_tools（dev-board#1064）。类目裁剪开着时 {@code ToolDiscoveryTools}
     * 是进程级可用的，于是没开文档的会话里它也在候选集里——每轮白付约一千字符、打开来又是一句
     * 「没有可展开的」。渐进披露开着、决策辅助接管了披露、或本轮在做类目裁剪时照常下发；
     * 本轮已经下发过的也照常下发（只增不减）。
     */
    private void dropIdleCatalog(List<ToolSpecification> visible, RunGuard guard) {
        ToolDisclosurePolicy policy = this.toolDisclosurePolicy;
        if (guard == null || policy == null || policy.isEnabled() || guard.assistedDisclosure
                || guard.docCategoryTrimActive || guard.catalogOffered) {
            return;
        }
        visible.removeIf(spec -> ToolDisclosurePolicy.CATALOG_TOOL.equals(spec.name()));
    }

    /**
     * 渐进披露（dev-board#810）：只下发核心集 + 本轮已展开的类目。
     * 策略未注入或两个开关都关着时原样返回（手工 new 的编排器没注入策略，走的是这条路）。
     */
    private List<ToolSpecification> discloseProgressively(List<ToolSpecification> allCandidates, RunGuard guard) {
        ToolDisclosurePolicy policy = this.toolDisclosurePolicy;
        if (policy == null || guard == null) {
            return allCandidates;
        }
        // 决策辅助看的是裁剪之前的全集：它选中的类目（比如 pdf）要能在本轮就放回来。
        prepareToolDecision(allCandidates, guard);
        // 活跃文档类目裁剪（dev-board#1064）排在核心集收窄之前，两者都是「只留 核心集 ∪ 已放回类目」
        // 的形状，叠起来仍是那个形状。放在决策辅助之后，它刚放回的类目本轮就生效。
        List<ToolSpecification> candidates = guard.docCategoryTrimActive
                ? policy.trimForDocKind(allCandidates, guard.activeDocKind, guard.expandedToolCategories, extraToolNames(guard))
                : allCandidates;
        guard.roundTrimmed = allCandidates.size() - candidates.size();
        if (guard.decisionContext != null && guard.decisionAbandoned) return candidates;
        if (!policy.isEnabled() && !guard.assistedDisclosure) return candidates;
        evictOverBudget(candidates, guard, policy);
        List<ToolSpecification> disclosed = policy.narrow(candidates, guard.expandedToolCategories,
                guard.noFileEntrySet && guard.expandedToolCategories.equals(guard.noFileBaselineCategories),
                extraToolNames(guard));
        // The static rollout may be off: expose only this safe catalog, not other unavailable tools.
        if (guard.assistedDisclosure && disclosed.stream().noneMatch(s -> ToolDisclosurePolicy.CATALOG_TOOL.equals(s.name()))) {
            toolRegistry.resolve(ToolDisclosurePolicy.CATALOG_TOOL, guard.conversationId)
                    .ifPresent(tool -> disclosed.add(tool.spec()));
        }
        log.info("[Disclosure] conv={} candidates={} disclosed={} expanded={}",
                guard.conversationId, candidates.size(), disclosed.size(), guard.expandedToolCategories);
        return guard.decisionContext != null && guard.decisionAbandoned ? candidates : disclosed;
    }

    /**
     * 中途增长封顶（tool-system-v2 V2）：展开集只增不减会让长任务的工具数一路涨到 80+。
     * 第 2 个往返起（首轮保持关键词 / skill 预放回原样），下发总数超过
     * {@link ToolDisclosurePolicy#MAX_OFFERED_PER_ROUND} 就按 LRU 收回已展开类目。
     * 保护：本轮刚放回或刚用过的类目、模型最近两轮用 list_tools 要的类目；核心集与 skill 点名的工具不属于类目。
     */
    private void evictOverBudget(List<ToolSpecification> candidates, RunGuard guard, ToolDisclosurePolicy policy) {
        int round = guard.llmRounds;
        java.util.List<String> keys = new java.util.ArrayList<>(guard.expandedToolCategories);
        guard.requestedToolNames.keySet().forEach(n -> keys.add(ToolDisclosurePolicy.TOOL_KEY + n));
        for (String key : keys) {
            guard.categoryLastUsed.putIfAbsent(key, round);
        }
        if (round < 1) {
            return;
        }
        java.util.Set<String> protectedKeys = new java.util.HashSet<>();
        for (String key : keys) {
            Integer used = guard.categoryLastUsed.get(key);
            Integer asked = guard.categoryAskedAt.get(key);
            if ((used != null && used >= round)
                    || (asked != null && round - asked < ToolDisclosurePolicy.LIST_TOOLS_PROTECT_ROUNDS)) {
                protectedKeys.add(key);
            }
        }
        // reserve：编排器在收窄之后另补的 memory_list / memory_read，加条件核心（附件 / 检查点）
        int reserve = ALWAYS_MEMORY_TOOLS.size() + ALWAYS_VAULT_TOOLS.size() + (guard.hasAttachments ? 1 : 0) + 1;
        java.util.Set<String> evicted = policy.evictToBudget(candidates, guard.expandedToolCategories,
                guard.requestedToolNames.keySet(),
                guard.noFileEntrySet && guard.expandedToolCategories.equals(guard.noFileBaselineCategories),
                guard.skillToolNames, guard.categoryLastUsed, protectedKeys, reserve);
        if (!evicted.isEmpty()) {
            for (String key : evicted) {
                if (key.startsWith(ToolDisclosurePolicy.TOOL_KEY)) {
                    guard.requestedToolNames.remove(key.substring(ToolDisclosurePolicy.TOOL_KEY.length()));
                } else {
                    guard.expandedToolCategories.remove(key);
                }
            }
            log.info("[Disclosure] conv={} 下发总数封顶 {}，按 LRU 收回 {}，当前展开集 {} 按名 {}",
                    guard.conversationId, ToolDisclosurePolicy.MAX_OFFERED_PER_ROUND, evicted,
                    guard.expandedToolCategories, guard.requestedToolNames.keySet());
        }
    }

    /** 按名放行的工具：skill 白名单点名的 ∪ 精确关键词 / list_tools(names|query) 放回的。 */
    private static java.util.Set<String> extraToolNames(RunGuard guard) {
        java.util.Set<String> names = new java.util.HashSet<>(guard.skillToolNames);
        names.addAll(guard.requestedToolNames.keySet());
        return names;
    }

    /** 已被新一次查看取代的页面图换成这行字：只保留最新一批图，避免长任务里每轮都重付旧图。 */
    static final String VIEWED_PAGES_SUPERSEDED = "[此前 doc_view_pages 的页面图已移除，以最新一次查看为准]";

    /**
     * doc_view_pages 把渲染的页面图放进 {@link ToolImageInbox}；这里在工具结果之后挂一条带图的用户消息，
     * 让能看图的主模型亲眼核对版面。旧的查看图先换成一行说明（工具调用与结果的配对不受影响：只改 UserMessage）。
     */
    void attachViewedPages(List<dev.langchain4j.data.message.ChatMessage> messages, String conversationId) {
        if (toolImageInbox == null) return;
        ToolImageInbox.Batch batch = toolImageInbox.take(conversationId);
        if (batch == null) return;
        appendViewedPages(messages, batch);
        log.info("[View] conv={} attached {} rendered page image(s)", conversationId, batch.images().size());
    }

    static void appendViewedPages(List<dev.langchain4j.data.message.ChatMessage> messages, ToolImageInbox.Batch batch) {
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof dev.langchain4j.data.message.UserMessage um
                    && um.contents().stream().anyMatch(c -> c instanceof dev.langchain4j.data.message.ImageContent)
                    && um.contents().stream().anyMatch(c -> c instanceof dev.langchain4j.data.message.TextContent t
                            && t.text().contains("doc_view_pages"))) {
                messages.set(i, dev.langchain4j.data.message.UserMessage.from(VIEWED_PAGES_SUPERSEDED));
            }
        }
        List<dev.langchain4j.data.message.Content> content = new java.util.ArrayList<>();
        content.add(dev.langchain4j.data.message.TextContent.from(batch.caption()));
        content.addAll(batch.images());
        messages.add(dev.langchain4j.data.message.UserMessage.from(content));
    }

    /** doc_restore_checkpoint 是否本轮补：pptx 会话常驻（Impress 的 doc_undo 是空操作），其余需已有检查点。 */
    private boolean restoreCheckpointOffered(RunGuard guard, String conversationId) {
        return "slide".equals(guard.activeDocKind)
                || (documentCheckpointService != null && documentCheckpointService.hasCheckpoint(conversationId));
    }

    private void prepareToolDecision(List<ToolSpecification> candidates, RunGuard guard) {
        if (guard.decisionAttempted || guard.decisionContext == null || toolDecisionPolicy == null) return;
        guard.decisionAttempted = true;
        if (guard.isCancelled() || !isCurrentRun(guard) || guard.decisionContext.isCancelled()) return;
        java.util.Optional<ToolRegistry.RegisteredTool> catalog =
                toolRegistry.resolve(ToolDisclosurePolicy.CATALOG_TOOL, guard.conversationId);
        if (catalog.isEmpty()) return; // Narrowing is safe only with an available discovery path.
        var offered = new java.util.ArrayList<>(candidates);
        if (offered.stream().noneMatch(s -> ToolDisclosurePolicy.CATALOG_TOOL.equals(s.name()))) {
            offered.add(catalog.get().spec());
        }
        try {
            java.util.Optional<String> selected = toolDecisionPolicy.select(guard.decisionContext, guard.decisionInput, offered);
            synchronized (guard) {
                if (guard.isCancelled() || !isCurrentRun(guard) || guard.decisionContext.isCancelled()) return;
                if (selected.isPresent()) {
                    if (!"core".equals(selected.get())) guard.expandedToolCategories.add(selected.get());
                    guard.assistedDisclosure = true;
                }
            }
        } catch (Exception ignored) {
            // Optional preparation must never interrupt the original generation path.
        }
    }

    /**
     * 当流式完成回调运行在 OkHttp 回调线程且 {@link #turnExecutor} 已注入时，
     * 立刻把重工具执行与递归循环切回编排线程池（dev-board#1270 [A-1]），
     * 让 OkHttp {@code onResponse} 立即返回并释放 {@code Dispatcher.runningAsyncCalls} 槽位。
     * 测试中直接用同步脚本模型或未注入 {@code turnExecutor} 时保持原地同步执行。
     */
    private void dispatchContinuation(Runnable task, Long userId, RunGuard guard,
                                      String projectId, StringBuilder executionLog) {
        java.util.concurrent.Executor executor = this.turnExecutor;
        if (executor != null && isHttpCallbackThread()) {
            try {
                executor.execute(task);
                return;
            } catch (Throwable rejected) {
                log.error("Failed to dispatch continuation to turnExecutor for conversation: "
                        + guard.conversationId, LogSafe.trace(rejected));
                PlatformAiUserScope.run(userId, () -> finishWithError(guard, projectId, userId,
                        LlmErrorClassifier.INTERNAL_ERROR_MARKER + ": Callback Error: " + rejected.getMessage(),
                        executionLog));
                return;
            }
        }
        task.run();
    }

    static boolean isHttpCallbackThread() {
        String name = Thread.currentThread().getName();
        return name != null && name.startsWith("OkHttp");
    }

    /**
     * Synchronous scripted models call the next completion callback on the same Java stack. Break
     * that stack every 64 productive rounds; real asynchronous providers also use this harmless
     * boundary, so fixed turn caps are not replaced by StackOverflowError.
     */
    private void continueRunLoop(StreamingChatLanguageModel model,
                                 java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                 String conversationId, String projectId, Long userId, String modelId,
                                 int depth, StringBuilder executionLog, AgentMode agentMode, RunGuard guard) {
        if (depth % 64 != 0) {
            runLoop(model, messages, conversationId, projectId, userId, modelId,
                    depth, executionLog, agentMode, guard);
            return;
        }
        java.util.concurrent.Executor executor = turnExecutor != null
                ? turnExecutor : java.util.concurrent.ForkJoinPool.commonPool();
        try {
            executor.execute(PlatformAiUserScope.wrap(() -> {
                try {
                    runLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth, executionLog, agentMode, guard);
                } catch (Throwable e) {
                    finishWithError(guard, projectId, userId,
                            LlmErrorClassifier.INTERNAL_ERROR_MARKER + ": Continuation Error: " + e.getMessage(),
                            executionLog);
                }
            }));
        } catch (Throwable e) {
            finishWithError(guard, projectId, userId,
                    LlmErrorClassifier.INTERNAL_ERROR_MARKER + ": Continuation rejected: " + e.getMessage(),
                    executionLog);
        }
    }

    /**
     * dev-board#1097：法律意见书实质修订的最小有界收尾检查（机制与边界见
     * {@link OpinionCompletionCheck} 类注释，这里只做编排）。
     *
     * <p>门控 = legal-opinion-review 生效 + 本轮最初用户指令经
     * {@link com.checkba.service.ai.skill.SkillRouter#requestsOpinionReview} 判为实质审查
     * （复用同一判据，不另造第二套）；被新 run 取代或已取消时保守跳过，不为旧轮新增付费核验。
     *
     * @return true = 本方法已接管收尾（补检续轮或取消），调用方直接 return；false = 走默认收尾
     */
    /** 收尾核验附带的当前稿上限：约 2 万汉字，长稿其余段落由核验员按段号续读。 */
    static final int OPINION_DRAFT_CHAR_LIMIT = 40_000;

    /**
     * 经编辑器桥读出目标文档当前稿（与 doc_get_document_text 同源；宿主给桥命令带 __agent，读到的是最终文本）。
     * 分页读到上限为止；读不到或正文为空返回 null。
     */
    OpinionCompletionCheck.DraftText readOpinionDraftText() {
        StringBuilder text = new StringBuilder();
        int start = 0;
        try {
            for (int page = 0; page < 40; page++) {
                java.util.Map<String, Object> params = new java.util.HashMap<>();
                params.put("startParagraph", start);
                params.put("maxParagraphs", 500);
                String raw = editorBridgeService.executeEditorCommand("get_document_text", params);
                com.fasterxml.jackson.databind.JsonNode root = SKILL_UPDATE_MAPPER.readTree(raw);
                if (root == null || !root.path("success").asBoolean(true) || !root.path("paragraphs").isArray()) {
                    return null;
                }
                for (com.fasterxml.jackson.databind.JsonNode para : root.path("paragraphs")) {
                    String body = para.path("text").asText("");
                    String label = para.path("numbering").path("label").asText("");
                    if (body.isBlank() && label.isBlank()) continue;
                    String line = "【" + para.path("index").asInt() + "】" + (label.isBlank() ? "" : label + " ") + body + "\n";
                    if (text.length() + line.length() > OPINION_DRAFT_CHAR_LIMIT) {
                        return text.length() == 0 ? null
                                : new OpinionCompletionCheck.DraftText(text.toString(), true, para.path("index").asInt());
                    }
                    text.append(line);
                }
                boolean truncated = root.path("truncated").asBoolean(false);
                int next = root.path("nextStartParagraph").asInt(-1);
                if (!truncated || next <= start) break;
                start = next;
            }
        } catch (Exception e) {
            log.warn("[OpinionCheck] 读取当前稿失败", LogSafe.trace(e));
            return null;
        }
        return text.length() == 0 ? null : new OpinionCompletionCheck.DraftText(text.toString(), false, null);
    }

    private boolean runOpinionCompletionCheckOnce(StreamingChatLanguageModel model,
                                                  java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                                  String conversationId, String projectId, Long userId,
                                                  String modelId, int depth, StringBuilder executionLog,
                                                  AgentMode agentMode, RunGuard guard, String prematureContent) {
        if (guard != null && guard.isCancelled()) {
            handleCancellation(guard, projectId, userId, executionLog);
            return true;
        }
        java.util.Optional<com.checkba.service.ai.skill.SkillDefinition> challengerSkill =
                verificationHarness != null
                        ? verificationHarness.resolveChallengerSkill(skillRouter, guard == null ? null : guard.runId)
                        : java.util.Optional.empty();
        boolean opinionSkillActive = guard != null
                && (skillRouter.isActiveInRun(guard.runId, OpinionCompletionCheck.SKILL_ID)
                || challengerSkill.isPresent());
        if (guard == null || agentMode != AgentMode.AGENT || subAgentService == null
                || guard.opinionCompletionCheckDone || !isCurrentRun(guard)
                || !opinionSkillActive
                || guard.opinionInstructions.isEmpty()
                || !com.checkba.service.ai.skill.SkillRouter.requestsOpinionReview(
                        String.join("；", guard.opinionInstructions))
                || guard.opinionInstructions.stream().skip(1).anyMatch(instruction ->
                        instruction.matches("(?is).*(?:只审不改|只審不改|仅审不改|僅審不改|review only|do not edit|don't edit|(?:只|仅限?|僅限?)(?:修改|修订|调整|改|修)?(?:错字|错别字|格式|排版|字体|标点)|规范格式排版|only (?:fix )?(?:typos|format|formatting|punctuation)).*"))) {
            return false;
        }
        // 「仅一次」的标志在派发前置位：核验失败、接回后那一轮再收尾，都不会再补第二次——
        // 绝不重复原样派发（失败的出路是把「未验证」如实接回，见 handoffMessage）。
        guard.opinionCompletionCheckDone = true;
        log.info("[OpinionCheck] conv={} run={} 实质意见书任务收尾，服务端安排一次独立只读核验（仅一次）",
                conversationId, guard.runId);

        com.checkba.service.ai.tools.ToolContext ctx = new com.checkba.service.ai.tools.ToolContext(
                Long.parseLong(projectId), conversationId, userId, modelId,
                guard.roundCandidates, guard.roundOffered, guard.runId, null, guard::isCancelled)
                .withRemoteReadOnly(guard.remoteReadOnly);
        // 项目真实文件清单（W6）：写进核验任务，并用来校验核验输出引用的来源
        List<OpinionCompletionCheck.ManifestEntry> manifest = projectFileManifest(projectId);
        com.checkba.service.ai.subagent.SubAgentResult outcome;
        try {
            if (guard.opinionTargetFileId == null || !guard.opinionTargetFileId.equals(guard.activeFileId)) {
                outcome = com.checkba.service.ai.subagent.SubAgentResult.failure("opinion-completion-check",
                        LangText.of("无法确认当前编辑器仍为本轮目标文档，请先定位目标并自行回读核对。",
                                "The active editor cannot be confirmed as this run's target. Locate and re-read the target yourself."),
                        List.of(), 0);
            } else {
                // 当前稿由系统读好附进任务（W6）：核验员不读正文就交卷时，命题只能是它自己编的
                OpinionCompletionCheck.DraftText draft = keptFromAi(guard.opinionTargetFileId) ? null : readOpinionDraftText();
                if (draft == null) {
                    outcome = com.checkba.service.ai.subagent.SubAgentResult.failure("opinion-completion-check",
                            LangText.of("无法从编辑器读出目标文档的当前稿，独立核验未进行；请自行回读正文并对照底稿核实。",
                                    "Could not read the target's current draft from the editor, so the independent check did not run; "
                                            + "re-read the draft and check it against the source materials yourself."),
                            List.of(), 0);
                } else {
                    outcome = OpinionCompletionCheck.validateVerifierResult(subAgentService.dispatch(
                            OpinionCompletionCheck.verificationTask(guard.opinionTargetFileId,
                                    guard.opinionTargetFileName, guard.opinionInstructions, manifest, draft),
                            OpinionCompletionCheck.expectedOutput(),
                            OpinionCompletionCheck.VERIFICATION_SCOPE, ctx,
                            // 核验员模型（W6）：默认本轮主模型——flash 档辅助模型在收尾核验里编造过不存在的来源文件；
                            // ai.verifierModel 可改成 subagent（子 Agent 模型）或显式中档模型
                            auxModelResolver != null ? auxModelResolver.verifierModelId(modelId) : modelId,
                            true), manifest);
                }
            }
        } catch (Exception e) {
            // 派发异常与核验失败同一条出路：如实接回「未验证」，不阻断收尾
            log.warn("[OpinionCheck] conv={} 补检派发异常，按失败接回", conversationId, LogSafe.trace(e));
            outcome = null;
        }
        if (outcome == null) {
            outcome = com.checkba.service.ai.subagent.SubAgentResult.failure(
                    "opinion-completion-check", "no result returned", List.of(), 0);
        }

        // 补检可能跑了很久：取消走取消收尾；被新 run 取代则不把发现接回旧 run 自动续轮，
        // 让默认收尾把已流出正文照常落历史（会话级事件本来就只有当前轮发得出去）。
        // 两条检查都必须在把收尾前正文并入 executionLog 之前——handleCancellation 用
        // streamSnapshot 落正文，顺序反了同一句话会在历史里出现两遍。
        if (guard.isCancelled()) {
            handleCancellation(guard, projectId, userId, executionLog);
            return true;
        }
        if (!isCurrentRun(guard)) {
            log.info("[OpinionCheck] conv={} run={} 补检期间被新轮次取代，发现不接回", conversationId, guard.runId);
            return false;
        }

        // 收尾前正文已逐 token 流给用户：并进执行日志留在历史里（顺序 = 正文 → 核验过程卡 →
        // 修正后的最终说明），但不作为最终答复单独落库——旧结论要经核对才算数。
        // 与其他纠正轮同一个口子（#3050 B5）：清掉流式缓冲与先前存的正文，续跑轮取消或空收尾都不丢不重。
        foldShownText(guard, executionLog,
                prematureContent != null && !prematureContent.isEmpty() ? prematureContent + "\n" : null);
        int displayLimit = toolOutputDisplayLimit(
                com.checkba.service.ai.subagent.SubAgentService.DISPATCH_TOOL_NAME);
        String status = outcome.success() ? "SUCCESS" : "FAILURE";
        List<String> unknownSources = outcome.success()
                ? OpinionCompletionCheck.unknownSources(outcome.result(), manifest) : List.of();
        if (!unknownSources.isEmpty()) {
            log.warn("[OpinionCheck] conv={} run={} 核验输出引用了项目中不存在的来源 {} 个", conversationId, guard.runId, unknownSources.size());
        }
        String outcomeText = outcome.success()
                ? OpinionCompletionCheck.unknownSourcesWarning(unknownSources) + outcome.result()
                : "Error: " + String.valueOf(outcome.error());
        String processCard = String.format(
                "<process name=\"%s\"><tool_code>%s(%s)</tool_code><tool_output status=\"%s\">%s</tool_output></process>\n",
                LangText.of("收尾核验", "Completion check"),
                com.checkba.service.ai.subagent.SubAgentService.DISPATCH_TOOL_NAME,
                AgentTagProtocol.escape(truncate("system: one-time read-only verification", 200)),
                status, AgentTagProtocol.escape(truncate(String.valueOf(outcomeText), displayLimit)));
        appendBoundedExecutionLog(executionLog, processCard);
        sendTextDelta(guard, processCard);
        emitVerificationReportQuietly(guard, challengerSkill.orElse(null), outcome);

        messages.add(dev.langchain4j.data.message.UserMessage.from(
                OpinionCompletionCheck.handoffMessage(outcome, unknownSources)));
        continueRunLoop(model, messages, conversationId, projectId, userId, modelId,
                depth + 1, executionLog, agentMode, guard);
        return true;
    }

    /** 收尾核验用的项目文件清单；列不出时返回空（核验照常，只是不做来源校验）。 */
    private List<OpinionCompletionCheck.ManifestEntry> projectFileManifest(String projectId) {
        try {
            return projectFileService.listRelativePaths(Long.parseLong(projectId), null, 2000).stream()
                    .filter(e -> com.checkba.service.ProjectFileAccessService.canAiRead(e.getValue()))
                    .map(e -> new OpinionCompletionCheck.ManifestEntry(e.getValue().getId(), e.getKey()))
                    .toList();
        } catch (Exception e) {
            log.warn("[OpinionCheck] 列项目文件清单失败，跳过来源校验: {}", LogSafe.why(e));
            return List.of();
        }
    }

    private String applyHarnessAdaptationIfDiagnosed(
            RunGuard guard,
            String conversationId,
            String toolName,
            String argsJson,
            String resultText) {
        if (com.checkba.service.mobile.RemoteTurnPolicy.isToolRefusal(resultText)) return resultText;
        com.checkba.service.ai.harness.HarnessDiagnosticService diag = this.harnessDiagnosticService;
        // 交办运行一律不做运行期自愈（走查 guard3）：不展开类目、不往回执里加「[Harness …]」那几句——
        // 交办只给白名单工具，展开出来的也调不了，那几句只会把模型引向不存在的工具
        if (diag == null || guard == null || guard.assignmentRun) {
            return resultText;
        }
        // 法宝上游整体不可用：本轮余下的法宝工具不再下发，免得模型逐个试（roundCandidates 每轮按此集合重算）
        if (com.checkba.service.ai.tools.LegalTools.isVendorUnavailable(resultText)) {
            java.util.Set<String> merged = new java.util.HashSet<>(guard.unusableTools);
            merged.addAll(com.checkba.service.ai.tools.LegalTools.pkulawToolNames());
            guard.unusableTools = merged;
        }
        // 权限拒绝：同样不展开类目、不走 ask_user 护栏；让模型如实告知用户缺权限，不重试
        if (com.checkba.service.ai.harness.HarnessDiagnosticService.isPermissionDenied(resultText)) {
            return resultText + "\n\n" + com.checkba.service.LangText.of(
                    "[Harness 权限不足] " + toolName + " 被拒绝：当前用户没有该操作的权限。请直接告知用户其无此权限、需由有权限的人（如律所管理员或项目负责人）授权，不要重试，也不要向用户索要事实材料。",
                    "[Harness Permission Denied] " + toolName + " was refused: the current user lacks permission. Tell the user plainly they do not have permission and who can grant it (e.g. a law firm administrator or the project owner); do not retry and do not ask the user for facts.");
        }
        // 配置/凭证/上游不可用：不做类目展开与 ask_user 护栏，只告诉模型这个工具本轮不可用
        if (com.checkba.service.ai.harness.HarnessDiagnosticService.isToolUnavailable(resultText)) {
            if (com.checkba.service.ai.tools.LegalTools.isVendorUnavailable(resultText)) {
                return resultText; // 已带明确说明
            }
            return resultText + "\n\n" + com.checkba.service.LangText.of(
                    "[Harness 工具不可用] " + toolName + " 当前不可用（配置、凭证或上游服务问题），不要重试同一工具。"
                            + "可改用其他途径，但来自非权威来源的内容须在回答中注明「待核实」。",
                    "[Harness Tool Unavailable] " + toolName + " is currently unavailable (configuration, credential or upstream issue); "
                            + "do not retry it. Use another route, and mark content from non-authoritative sources as unverified.");
        }
        try {
            String initialInstruction = guard.opinionInstructions.isEmpty() ? "" : guard.opinionInstructions.get(0);
            // 点名调了本轮未下发的工具时，noteToolCategoryExpansion 已先把它的类目放回展开集；
            // 诊断看的是「派发前」的视图，才能把这次放回如实归因并告诉用户/模型（只增不减，算完并回）。
            java.util.Set<String> diagView = new java.util.LinkedHashSet<>(guard.expandedToolCategories);
            ToolDisclosurePolicy policy = this.toolDisclosurePolicy;
            if (policy != null && toolName != null && guard.roundOffered != null
                    && !guard.roundOffered.isEmpty() && !guard.roundOffered.contains(toolName)) {
                diagView.remove(policy.categoryOf(toolName));
            }
            java.util.Optional<com.checkba.service.ai.harness.HarnessDiagnosticService.HarnessAdaptation> adapted =
                    diag.diagnoseAndAdapt(
                            conversationId,
                            guard.runId,
                            initialInstruction,
                            toolName,
                            argsJson,
                            resultText,
                            guard.consecutiveFailures,
                            diagView,
                            guard.harnessAdaptations);
            guard.expandedToolCategories.addAll(diagView);
            if (adapted.isPresent()) {
                var record = adapted.get();
                guard.harnessAdaptations.add(record);
                sendRunEvent(guard, "harness_adaptation", SKILL_UPDATE_MAPPER.writeValueAsString(record));
                return resultText + "\n\n" + record.prescription();
            }
        } catch (Exception e) {
            log.warn("Harness diagnostic adaptation skipped for {}: {}", conversationId, LogSafe.why(e));
        }
        return resultText;
    }

    private void emitVerificationReportQuietly(
            RunGuard guard,
            com.checkba.service.ai.skill.SkillDefinition challengerSkill,
            com.checkba.service.ai.subagent.SubAgentResult outcome) {
        if (guard == null) {
            return;
        }
        try {
            com.checkba.service.ai.harness.VerificationHarness vh = this.verificationHarness != null
                    ? this.verificationHarness
                    : new com.checkba.service.ai.harness.VerificationHarness();
            String skillId = challengerSkill != null ? challengerSkill.getId() : OpinionCompletionCheck.SKILL_ID;
            String skillName = challengerSkill != null ? skillRouter.displayName(challengerSkill) : null;
            var report = vh.buildReport(
                    skillId,
                    skillName,
                    guard.opinionTargetFileId,
                    guard.opinionTargetFileName,
                    outcome);
            sendRunEvent(guard, "verification_report", SKILL_UPDATE_MAPPER.writeValueAsString(report));
        } catch (Exception e) {
            log.warn("Failed to emit verification_report for {}: {}", guard.conversationId, LogSafe.why(e));
        }
    }

    /**
     * What the steer learner may learn from: mid-run interjections only. Everything after the first
     * opinion instruction is not enough: in a clarification continuation that is the lawyer's
     * {@code <ask_user_answer>} to the AI's own question, which became a junk "Domain Rule" in
     * project memory (patrol 20261203-0650).
     */
    static java.util.List<String> steersForEvolution(RunGuard guard) {
        return java.util.List.copyOf(guard.steerInstructions);
    }

    private void emitTurnEvolutionIfApplicable(
            RunGuard guard,
            String conversationId,
            String projectIdStr,
            Long userId) {
        com.checkba.service.ai.harness.HarnessEvolutionService evoSvc = this.harnessEvolutionService;
        // 交办的后台运行不沉淀记忆、不注册技能（dev-board#2509）
        if (evoSvc == null || guard == null || guard.assignmentRun || guard.assistantChat || guard.localOnly || guard.remoteReadOnly) {
            return;
        }
        try {
            Long projectId = null;
            try {
                projectId = projectIdStr != null ? Long.parseLong(projectIdStr) : null;
            } catch (NumberFormatException ignored) {
            }
            String initialInstruction = guard.opinionInstructions.isEmpty() ? "" : guard.opinionInstructions.get(0);
            java.util.List<String> steered = steersForEvolution(guard);
            var evolved = evoSvc.evaluateTurnEvolution(
                    conversationId,
                    userId,
                    projectId,
                    initialInstruction,
                    guard.pendingRollbackSignal,
                    steered,
                    guard.harnessAdaptations,
                    guard.assistantMessageId);
            if (evolved.isPresent()) {
                sendRunEvent(guard, "harness_evolution", SKILL_UPDATE_MAPPER.writeValueAsString(evolved.get()));
            }
        } catch (Exception e) {
            log.warn("Failed to evaluate/emit harness_evolution for {}: {}", conversationId, LogSafe.why(e));
        }
    }

    /** 给用户看的模型名（与模型选择器同一来源）；说不准时用编号。 */
    private String modelName(String modelId) {
        String name = chatModelFactory.knownModelName(modelId);
        return name == null || name.isBlank() ? modelId : name;
    }

    /**
     * 切到备选模型重放本轮。返回 true 表示本次错误已被接管（调用方不要再走终态处置）。
     *
     * <p>计费红线：这里只换 modelId，通道仍由 ChatModelFactory.resolveProvider() 决定。
     * 平台通道下拿不到密钥会抛 AccountException，此时直接把中文文案透给用户并终止，
     * 绝不退回 BYOK——那会拿用户自己的 key 花钱（Spec §3）。
     */
    private boolean switchToFailoverModel(String nextModelId, LlmErrorClassifier.Kind kind, Throwable err,
                                          java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                          String conversationId, String projectId, Long userId,
                                          String failedModelId, int depth, StringBuilder executionLog,
                                          AgentMode agentMode, RunGuard guard) {
        log.warn("Failing over from {} to {} for {} [{}]: {}",
                failedModelId, nextModelId, conversationId, kind, LogSafe.why(err));

        StreamingChatLanguageModel nextModel;
        try {
            nextModel = chatModelFactory.getStreamingChatModel(nextModelId);
        } catch (com.checkba.service.account.AccountException ae) {
            try {
                log.info("故障转移中止，平台通道不可用 [{}]，会话 {}: {}", ae.getKind(), conversationId, ae.getMessage());
                markRunState(guard, AgentRunStateService.RunStatus.ERROR);
                sendRunEvent(guard, "error", accountErrorPayload(ae));
                // 同 dev-board#2320：首个模型被拒、换模型时才发现额度/账户不可用，这一轮也要在历史里留下原因
                saveNoticeQuietly(guard, projectId, userId, executionLog.toString(), ae.getMessage());
            } finally {
                closeSse(guard);
                endRun(guard);
            }
            return true;
        } catch (Exception e) {
            log.error("Failed to create failover model {} for {}", nextModelId, conversationId, LogSafe.trace(e));
            return false;
        }
        if (nextModel == null) {
            log.error("Failover model {} unavailable for {}", nextModelId, conversationId);
            return false;
        }

        // 换模型等于换了一条通道，重试预算重新计；原模型的思考强度覆盖不再套在新模型上
        guard.llmRetries = 0;
        guard.reasoningEffortOverride = null;
        sendTextDelta(guard, String.format(
                LangText.of("\n\n> 模型「%s」%s，已自动切换到备用模型「%s」继续本轮任务。\n\n",
                        "\n\n> Model \"%s\" %s; automatically switched to fallback model \"%s\" to continue this round.\n\n"),
                modelName(failedModelId), kind.userFacingReason(), modelName(nextModelId)));
        // 智能模式的按钮写着「智能 · 模型名」：跟着换成现在这个
        if (SmartModelRouter.isAutoModel(guard.requestedModelId)) {
            sendModelRouted(guard, new SmartModelRouter.RouteDecision(
                    guard.requestedModelId, nextModelId, modelName(nextModelId), null, null, true));
        }
        try {
            runLoop(nextModel, messages, conversationId, projectId, userId, nextModelId,
                    depth, executionLog, agentMode, guard);
        } catch (Throwable e) {
            log.error("Failover runLoop failed for {}", conversationId, LogSafe.trace(e));
            handleStreamErrorTerminal(guard, projectId, userId, e, null, executionLog);
        }
        return true;
    }

    /**
     * 流式错误的终态处置（重试预算耗尽 / 不可重试错误 / 已流出部分内容）：
     * 发 error 事件、保存部分内容、关流、复位状态。原 setOnError 内联逻辑提取而来。
     *
     * @param kind 错误分类，可为 null（取消分支/重放失败等拿不到分类的路径）。
     *             载荷一律经 {@link LlmErrorClassifier#taggedErrorMessage(LlmErrorClassifier.Kind, Throwable)}
     *             加机器可读标记：地域拒绝会带上 AI_REGION_BLOCKED，本机连不上模型网关（断网）
     *             会带上 AI_NETWORK_UNREACHABLE，前端据此把上游英文原文换成中文引导
     *             （见 useAgentStream.js 的 includes 检测）。不带标记的话前端只能显示英文原文——
     *             断网时那句原文常常只有一个主机名（dev-board#602）。kind 为 null 的路径同样要过
     *             这一遍：重放失败/取消收尾也可能是断网导致的。
     * @param executionLog 本轮已执行工具的过程卡。<b>必须是真的那一份，不许传 null</b>——
     *             与 D-01 同源：这条路是「模型先调了几个工具、然后流式出错」的收尾，
     *             丢掉执行日志的后果和取消那条路一模一样（刷新后历史里只剩用户那条提问，
     *             而文件其实已经被改过了）。六个调用点作用域里都有它，没有一个需要传 null。
     */
    private void handleStreamErrorTerminal(RunGuard guard, String projectId, Long userId,
                                           Throwable err, LlmErrorClassifier.Kind kind,
                                           StringBuilder executionLog) {
        if (kind == null) kind = LlmErrorClassifier.classify(err);
        // 当场显示与落库用同一次判定（dev-board#2320）：键随载荷下发，前端照用，不再各猜一遍
        String notice = AiFailureNotices.keyFor(kind, err, guard.websiteGateway);
        if (AiFailureNotices.EMPTY_ANSWER.equals(notice) && changedSomething(guard)) {
            notice = AiFailureNotices.EMPTY_ANSWER_AFTER_CHANGE;
        }
        noteAssignmentFailure(guard, notice);
        // 网站网关不确定结果（超时/断线/半截断/502/usage_pending 503/409/405）不叠 AI_NETWORK_UNREACHABLE 前缀，
        // 否则前端 useAgentStream.js 会在 [AI_NOTICE:requestOutcomeUncertain] 之前先命中「检查网络」（dev-board#3172）。
        String payload = AiFailureNotices.REQUEST_OUTCOME_UNCERTAIN.equals(notice)
                ? LlmErrorClassifier.taggedErrorMessage(kind, err == null || err.getMessage() == null ? "" : err.getMessage())
                : LlmErrorClassifier.taggedErrorMessage(kind, err);
        finishWithError(guard, projectId, userId, "Stream Error: " + payload
                + AiFailureNotices.tag(notice), executionLog, AiFailureNotices.text(notice),
                AiFailureNotices.isEmptyAnswerKey(notice));
    }

    /**
     * 本轮是否已经改动过（或可能改动过）东西：文档正文、文件、日程或别的记录。工具那一份在 {@code dispatchTool}
     * 里按真正执行的结果记（{@link #mayHaveChanged}；{@link ToolRegistry#isReadOnlyTool} 说不清的按会改算），
     * 另外看正文是否已流式写进文档、是否登记过文件变化。明确失败的、停在确认卡上的工具不算。
     */
    private boolean changedSomething(RunGuard guard) {
        return guard.changedBeforeRestart || guard.documentEdited || guard.memorySaved || guard.streamBodyWritten
                || editorBridgeService.isStreamingMode(guard.conversationId)
                || !guard.fileChangeTurn.reported.isEmpty()
                || guard.toolChangedSomething;
    }

    /**
     * 错误终态的统一收尾：发 error 事件、保存已生成内容、关流、复位状态。
     *
     * <p>{@link #handleStreamErrorTerminal}（流式传输出错）与 onComplete 的 catch
     * （回调内部一致性错误）共用这一条路径——两处都必须落库，否则那一轮在历史里
     * 一个字都没有。
     *
     * @param ssePayload 直接下发给前端的 error 载荷，标记（AI_REGION_BLOCKED /
     *                   AI_INTERNAL_ERROR 等）由调用方拼好
     * @param executionLog 本轮已产生的工具过程日志，可为 null；非空时一并落库，
     *                     崩溃轮的过程卡才能在历史里回放
     */
    private void finishWithError(RunGuard guard, String projectId, Long userId,
                                 String ssePayload, StringBuilder executionLog) {
        // 与前端对这条载荷的判定一致：带 INTERNAL_ERROR 标记的才说「已完成的部分已保存」，
        // 其余（如重启后续跑失败）什么都没产出，只说没成功
        finishWithError(guard, projectId, userId, ssePayload, executionLog, AiFailureNotices.text(
                ssePayload.contains(LlmErrorClassifier.INTERNAL_ERROR_MARKER) ? "internalError" : "unknown"));
    }

    /**
     * @param emptyTurnNotice 本轮既没有正文也没有过程时落库的提示（dev-board#2320）：不落的话重启后只剩用户的问题。
     *                        刻意不带中断标记——没有可接着写的正文，不该出「继续」。null = 调用方已自己落库
     */
    private void finishWithError(RunGuard guard, String projectId, Long userId,
                                 String ssePayload, StringBuilder executionLog, String emptyTurnNotice) {
        finishWithError(guard, projectId, userId, ssePayload, executionLog, emptyTurnNotice, false);
    }

    /** @param noticeAfterSteps 已有过程时也把提示落在过程后面（dev-board#2894），重开对话看到的与当场一样 */
    private void finishWithError(RunGuard guard, String projectId, Long userId, String ssePayload,
                                 StringBuilder executionLog, String emptyTurnNotice, boolean noticeAfterSteps) {
        String conversationId = guard.conversationId;
        // 写稿那一轮没完成就出错收尾（重试用完等）：回报说写稿没完成（复审 18 R18-1）。引擎另有去处的原因
        //（月上限、额度、登录、模型不可用、步数）不覆盖；一般的出错提示（断网、服务出错）换成「草稿没有写成」
        if (guard.assignmentRun && guard.assignmentDrafting && !guard.assignmentDraftDone && conversationId != null) {
            String noted = assignmentFailureKeys.get(conversationId);
            boolean specific = noted != null && (AiFailureNotices.isQuotaKey(noted) || ASSIGNMENT_SIGNED_OUT.equals(noted)
                    || ASSIGNMENT_MODEL_GONE.equals(noted) || ASSIGNMENT_CAP_REACHED.equals(noted)
                    || ASSIGNMENT_TOO_MANY_STEPS.equals(noted) || AiFailureNotices.isEmptyAnswerKey(noted));
            if (!specific) assignmentFailureKeys.put(conversationId, ASSIGNMENT_DRAFT_NOT_WRITTEN);
        }
        try {
            sendRunEvent(guard, "error", ssePayload);
            markRunState(guard, AgentRunStateService.RunStatus.ERROR);
            boolean wasStreamingOnError = editorBridgeService.isStreamingMode(conversationId);
            boolean streamWroteOnError = editorBridgeService.hasStreamedContent(conversationId);
            editorBridgeService.setStreamingMode(conversationId, false);
            // 出错也要让 worker 收尾（否则 markdown 状态机残留半行/半张表），须在 close 之前发
            if (wasStreamingOnError) {
                sendRunEvent(guard, "doc_stream_end", streamEndJson(
                        java.util.Map.of("status", "error", "wrote", streamWroteOnError), streamWroteOnError));
            }
            // 保存已生成的部分内容，避免"当时看到了回复、历史里却没有"
            String partialContent = guard.streamSnapshot();
            String logText = executionLog != null ? executionLog.toString() : "";
            if (noticeAfterSteps) {
                String produced = (logText + partialContent).stripTrailing();
                saveNoticeQuietly(guard, projectId, userId, produced.isEmpty() ? "" : produced + "\n\n", emptyTurnNotice);
            } else if (!partialContent.isEmpty() || !logText.isEmpty()) {
                saveAssistantMessageQuietly(guard, projectId, userId,
                        logText + partialContent + errorInterruptedTail());
            } else if (emptyTurnNotice != null) {
                saveNoticeQuietly(guard, projectId, userId, "", emptyTurnNotice);
            }
        } finally {
            closeSse(guard);
            endRun(guard);
            editorBridgeService.clearCurrentConversationId();
        }
    }

    /**
     * 超阈值时原地折叠中段消息。压缩失败/未触发都原样保留，绝不因此让一轮对话失败。
     */
    /**
     * 首轮异步起标题。titleKeyModel 是本轮真正生效的模型（智能模式路由之后的那个）：标题是替它干活的辅助调用，
     * 它在零留存名单上时标题改走零留存辅助模型（dev-board#2280）。
     */
    private void submitConversationTitle(String conversationId, String userMessage, String titleKeyModel, Long projectId) {
        final String convId = conversationId;
        final String userMsg = userMessage;
        // 跨线程提交：身份不会自动传递（池线程继承的是创建者而非提交者），显式重放
        CompletableFuture.runAsync(PlatformAiUserScope.wrap(() -> HelperModelScope.run(titleKeyModel, () -> {
            try {
                log.info("Generating conversation title for: {}", convId);
                String title;
                if (ProjectAiMessageService.isGreetingOnly(userMsg)) {
                    title = LangText.of("新对话", "New chat");
                } else {
                    var titleModel = chatModelFactory.getSmallHelperModel();
                    title = messageService.generateConversationTitle(userMsg, messages -> {
                        var response = titleModel.generate(messages);
                        if (response.tokenUsage() != null) {
                            try {
                                tokenUsageService.recordUsage(projectId, PlatformAiUserScope.current(),
                                        chatModelFactory.modelIdOf(titleModel), response.tokenUsage(), convId);
                            } catch (Exception e) {
                                log.warn("Title token usage recording failed: {}", LogSafe.why(e));
                            }
                        }
                        return response;
                    });
                }
                messageService.updateConversationTitle(convId, title);
                log.info("Conversation title generated: {} -> {}", convId, LogSafe.chars(title));
                // Notify frontend of title update
                sseEmitterService.send(convId, "title_update", "{\"title\":\"" + title.replace("\"", "\\\"").replace("\n", " ") + "\"}");
            } catch (Exception e) {
                log.warn("Failed to generate conversation title for {}", convId, LogSafe.trace(e));
            }
        })), TITLE_EXECUTOR);
    }

    private void compactIfNeeded(java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                 String conversationId, String modelId) {
        try {
            java.util.List<dev.langchain4j.data.message.ChatMessage> compacted =
                    runLoopCompactor.compact(messages, modelId);
            if (compacted != messages) {
                log.info("Compacted context for {}: {} -> {} messages",
                        conversationId, messages.size(), compacted.size());
                // 先拷贝再清空：压缩结果若含 subList 视图，clear() 会把它一并清空，
                // 之后 addAll 进去的就是空列表——静默丢掉整个上下文
                java.util.List<dev.langchain4j.data.message.ChatMessage> snapshot =
                        new java.util.ArrayList<>(compacted);
                messages.clear();
                messages.addAll(snapshot);
            }
        } catch (Exception e) {
            log.warn("Context compaction skipped for {} due to error", conversationId, LogSafe.trace(e));
        }
    }

    /**
     * 无工具收尾点上的协议纠正（gap P2 / R3 / R4）：走到这里说明本轮没有任何工具被执行。
     * 正文里却有文字形式的工具调用痕迹（畸形 tool_code、严格边界外的 ask_user、泄漏的原生语法），
     * 或者整轮只有 thinking——两种都会被当成「已完成」而其实什么都没做。回喂一次提醒让模型重发；
     * 每轮只纠正一次，第二次照旧收尾，不会循环。未闭合标签由上面的截断守卫处理，这里不重复。
     */
    private String protocolNudgeIfNeeded(RunGuard guard, String content, AgentMode agentMode, String modelId) {
        if (guard == null || guard.protocolNudged) return null;
        if (XmlToolCallParser.isThinkingOnly(content)) {
            guard.protocolNudged = true;
            log.warn("Thinking-only turn for {}, injecting one corrective round", guard.conversationId);
            return LangText.of(
                    "[系统提醒] 你上一条输出只有分析，没有调用工具，也没有给出回答，用户什么都没看到。"
                    + "请继续：需要工具就调用，已有结论就输出 `<final>`。",
                    "[System reminder] Your last output contained only analysis: no tool call and no answer, so the user saw nothing. "
                    + "Continue: call the tool you need, or output `<final>` if you already have the answer.");
        }
        if (agentMode == AgentMode.ASK || endsWithUnclosedTag(content)
                || !XmlToolCallParser.containsUnexecutedCallAttempt(content)) {
            return null;
        }
        guard.protocolNudged = true;
        log.warn("Unexecuted text tool call for {}, injecting one corrective round", guard.conversationId);
        return chatModelFactory.nativeToolProtocol(modelId)
                ? LangText.of(
                        "[系统提醒] 你上一条输出把工具调用写成了文字，系统没有执行它，任务没有推进。"
                        + "请通过函数调用（function calling）重新发起这次调用，不要把调用写在正文里；若任务其实已完成，请直接输出最终回答。",
                        "[System reminder] Your last output wrote a tool call as text. It was NOT executed and nothing happened. "
                        + "Issue the call again through function calling, not in the answer text; if the task is in fact complete, output the final answer.")
                : LangText.of(
                        "[系统提醒] 你上一条输出里的工具调用格式不对，系统没有执行它，任务没有推进。"
                        + "请按 <tool_code>工具名(参数=\"值\")</tool_code> 的完整格式重新输出这一步；若任务其实已完成，请直接输出最终回答。",
                        "[System reminder] The tool call in your last output was malformed. It was NOT executed and nothing happened. "
                        + "Re-emit this step in the full form <tool_code>tool_name(arg=\"value\")</tool_code>; if the task is in fact complete, output the final answer.");
    }

    /**
     * 空响应判定（对标 dsh EMPTY_RESPONSE）：无工具调用、正文空白、且流式过程零 token。
     * 最后一个条件是双保险——只要有 token 给用户看过，就绝不能悄悄重放（会看到重复内容）。
     */
    static boolean isEmptyResponse(dev.langchain4j.data.message.AiMessage aiMessage, boolean streamedTokens) {
        if (streamedTokens) return false;
        if (aiMessage == null) return true;
        return !aiMessage.hasToolExecutionRequests()
                && (aiMessage.text() == null || aiMessage.text().isBlank());
    }

    // ==================== X39：接着写中途断开的回答 ====================

    /**
     * 落库时追加在回答末尾的中断标记。写与认同一来源（审查 2317 R3-1）：写入一律走 {@link LangText#of(String, String)}，
     * 它只产出简体、繁体（zh-TW，由简体转换）、英文三种，认的清单由同一对常量按同一规则生成，切换语言不会认不出。
     */
    static final String ERROR_MARKER_ZH = "[生成出错，已中断]", ERROR_MARKER_EN = "[Generation error, interrupted]";
    /** 用户取消落库的标记。 */
    static final String CANCEL_MARKER_ZH = "[已中断]", CANCEL_MARKER_EN = "[Interrupted]";

    /** 一对中英文案在任一应用语言下可能落库的全部写法。 */
    public static java.util.List<String> everyLocaleForm(String zh, String en) {
        return java.util.stream.Stream.of(zh, com.checkba.util.ZhHantConverter.toTraditional(zh), en).distinct().toList();
    }

    /** finishWithError 落库时追加的中断标记（每种语言的写法）。 */
    public static final java.util.List<String> INTERRUPTED_MARKERS = everyLocaleForm(ERROR_MARKER_ZH, ERROR_MARKER_EN);
    /** 取消落库的中断标记（每种语言的写法）。 */
    public static final java.util.List<String> CANCEL_MARKERS = everyLocaleForm(CANCEL_MARKER_ZH, CANCEL_MARKER_EN);

    static String errorInterruptedTail() {
        return "\n\n" + LangText.of(ERROR_MARKER_ZH, ERROR_MARKER_EN);
    }

    /** 会话最后一行是不是一条中途断开的回答（只有它能续写）。 */
    public boolean canContinue(String conversationId) {
        return lastInterruptedAnswer(conversationId).isPresent();
    }

    private java.util.Optional<com.checkba.repository.ProjectAiMessageRepository.HistoryLine> lastInterruptedAnswer(String conversationId) {
        var rows = messageService.listHistoryForAssembly(conversationId);
        if (rows == null || rows.isEmpty()) return java.util.Optional.empty();
        var last = rows.get(rows.size() - 1);
        if (!"ASSISTANT".equals(last.role()) || last.content() == null) return java.util.Optional.empty();
        return stripInterruptedMarker(last.content()) == null ? java.util.Optional.empty() : java.util.Optional.of(last);
    }

    /** 去掉末尾的中断标记；没有标记返回 null。 */
    static String stripInterruptedMarker(String content) {
        if (content == null) return null;
        String c = content.stripTrailing();
        for (String m : INTERRUPTED_MARKERS) {
            if (c.endsWith(m)) return c.substring(0, c.length() - m.length()).stripTrailing();
        }
        return null;
    }

    /**
     * 续写准备：确认最后一行是中途断开的回答，去掉中断标记（历史与模型看到的都是干净正文），
     * 让本轮写回同一行（assistantMessageId + 已有正文打底），返回本轮的续写指令。
     */
    String prepareContinuation(RunGuard guard, String projectId, Long userId, String conversationId) {
        var row = lastInterruptedAnswer(conversationId).orElseThrow(() -> new IllegalStateException(LangText.of(
                "这条回答不能接着写：它不是最近一条中途断开的回答", "This answer cannot be continued: it is not the latest cut-off answer")));
        // 上次续写失败留下的提示（后面跟着中断标记）不是回答的一部分：先去掉，再接着写
        String withoutNotice = AiFailureNotices.withoutNotice(row.content(), row.notice());
        String clean = stripInterruptedMarker(withoutNotice != null ? withoutNotice : row.content());
        messageService.upsertAssistantMessage(projectId, userId, conversationId, row.id(), clean);
        guard.assistantMessageId = row.id();
        // 前半段若是备用模型写的，结束事件要与库里、重开后显示的一致
        guard.answeredModel = messageService.answeredModelOf(row.id());
        // 落库口径是「executionLog + 本轮内容」：把已有正文放进 executionLog 打底，
        // 本轮新写的字（以及新的工具过程）就追加在它后面，整条仍是一个回答
        guard.continuationPrefix = clean;
        return continuationInstruction(appliedWrites(clean));
    }

    /**
     * 续写落库的接缝：前缀停在一个没闭合的 &lt;final&gt; 里（断在一句话中间）、续写又以 &lt;final&gt; 开头时，
     * 去掉续写那个开标签——历史回放走同一个解析器，多出的开标签会在断点处另起一段。
     */
    static String joinContinuation(String prefix, String content) {
        if (prefix == null || content == null || !content.startsWith(prefix)) return content;
        String tail = content.substring(prefix.length());
        int open = prefix.lastIndexOf("<final>");
        boolean unclosed = open >= 0 && prefix.indexOf("</final>", open) < 0;
        String lead = tail.stripLeading();
        boolean opensFinal = lead.startsWith("<final>");
        // QA N11/N20：续写把断开的那一行（或它所在的整条）重写时去掉重复部分（与前端 continueSeam.js 同一规则）
        String body = opensFinal ? lead.substring("<final>".length()) : tail;
        String trimmed = ContinuationSeam.trimRestart(ContinuationSeam.cutTail(prefix), body);
        if (!trimmed.equals(body)) return prefix + (opensFinal && !unclosed ? "<final>" : "") + trimmed;
        if (unclosed && opensFinal) return prefix + lead.substring("<final>".length());
        return content;
    }

    /** 中断前已经成功执行的写类工具调用（从已落库的过程记录里取），续写时不得重做。 */
    static java.util.List<String> appliedWrites(String content) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (content == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "<tool_code>\\s*([a-zA-Z_0-9]+)\\((.*?)\\)\\s*</tool_code>\\s*</process>\\s*<tool_output status=\"SUCCESS\"",
                java.util.regex.Pattern.DOTALL).matcher(content);
        while (m.find()) {
            String name = m.group(1);
            if (!ClientCapabilityService.isDocumentWritingTool(name) && !WRITE_TOOL_HINT.matcher(name).find()) continue;
            String args = m.group(2).replaceAll("\\s+", " ").trim();
            out.add(name + "(" + (args.length() > 160 ? args.substring(0, 160) + "…" : args) + ")");
        }
        return out;
    }

    private static final java.util.regex.Pattern WRITE_TOOL_HINT = java.util.regex.Pattern.compile(
            "^(write|create|move|delete|rename|copy|insert|replace|add|apply|accept|reject|set|update|save|export|generate)_|_(write|create|insert|replace|add|apply|update|delete)", java.util.regex.Pattern.CASE_INSENSITIVE);

    static String continuationInstruction(java.util.List<String> appliedWrites) {
        StringBuilder zh = new StringBuilder("你上一条回答在上文末尾被截断。请从断开处直接接着写，不要重复、不要总结已写内容，也不要从头开始。");
        StringBuilder en = new StringBuilder("Your previous answer was cut off at the end of the text above. Continue exactly from where it stopped. Do not repeat or summarize what is already written, and do not restart.");
        if (appliedWrites != null && !appliedWrites.isEmpty()) {
            zh.append("\n以下操作在截断前已经执行完成，不要再次执行：");
            en.append("\nThese actions were already applied before the cut; do not apply them again:");
            for (String w : appliedWrites) { zh.append("\n- ").append(w); en.append("\n- ").append(w); }
        }
        return LangText.of(zh.toString(), en.toString());
    }

    /** 伪工具 final 参数里的答复正文：常见键（answer/content/text/…）或参数本身就是字符串；取不到返回空串。 */
    static String pseudoFinalAnswer(dev.langchain4j.data.message.AiMessage aiMessage) {
        if (aiMessage == null || !aiMessage.hasToolExecutionRequests()) return "";
        StringBuilder out = new StringBuilder();
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        for (var r : aiMessage.toolExecutionRequests()) {
            String args = r.arguments();
            if (args == null || args.isBlank()) continue;
            String piece = "";
            try {
                com.fasterxml.jackson.databind.JsonNode n = om.readTree(args);
                if (n.isTextual()) {
                    piece = n.asText();
                } else if (n.isObject()) {
                    for (String k : java.util.List.of("answer", "content", "text", "message", "response",
                            "final_answer", "result", "summary", "output", "reply")) {
                        if (n.path(k).isTextual() && !n.path(k).asText().isBlank()) { piece = n.path(k).asText(); break; }
                    }
                }
            } catch (Exception e) {
                // 不是 JSON：参数整体就是正文
                piece = args;
            }
            if (!piece.isBlank()) {
                if (out.length() > 0) out.append("\n\n");
                out.append(piece.trim());
            }
        }
        return out.toString();
    }

    /** 本轮原生工具调用是否全是名为 final 的伪工具（大小写不敏感）。 */
    static boolean isPseudoFinalCall(dev.langchain4j.data.message.AiMessage aiMessage) {
        return aiMessage != null && aiMessage.hasToolExecutionRequests()
                && aiMessage.toolExecutionRequests().stream()
                        .allMatch(r -> r.name() != null && "final".equalsIgnoreCase(r.name().trim()));
    }

    /**
     * LENGTH 截断轮判定：finishReason=LENGTH 且带工具调用。此时参数大概率不完整，
     * 「恰好仍可解析」比「解析失败」更危险（半截参数的写类工具会造成半篇覆盖），一律不执行。
     * finishReason 为 null（部分通道不回）时不判截断，行为与改造前一致。
     */
    static boolean isTruncatedToolCallRound(dev.langchain4j.model.output.FinishReason finishReason,
                                            dev.langchain4j.data.message.AiMessage aiMessage) {
        return finishReason == dev.langchain4j.model.output.FinishReason.LENGTH
                && aiMessage != null && aiMessage.hasToolExecutionRequests();
    }

    /**
     * 截断纠正回路回喂给模型的提醒（原生 LENGTH 截断与 XML 标签未闭合两条路）。
     * 被截断的调用是 write_docx 时补一句精确的恢复办法：分段写、后续段落带 append=true——
     * tasks-10 t03 里 deepseek 把整份差异说明塞进一次参数，连续两次被截断，最后一份文件都没写成；
     * 泛泛的「拆小」它不知道 write_docx 怎么拆。
     *
     * @param truncatedSource 被截断的那段输出（原生：工具名；XML：最后一个 {@code <tool_code} 起的尾巴）
     */
    static String truncationCorrection(boolean nativeLength, String truncatedSource) {
        String base = nativeLength
                ? LangText.of(
                        "[系统提醒] 你上一条输出因达到单次输出长度上限被截断，其中的工具调用参数不完整、"
                                + "没有被执行。请把动作拆小，重新、完整地输出这次工具调用；一次只做一步也可以。",
                        "[System reminder] Your last output hit the per-response length limit and was cut off; the tool "
                                + "call's arguments were incomplete and it was NOT executed. Split the action into smaller "
                                + "steps and re-emit the tool call in full; doing one step at a time is fine.")
                : LangText.of(
                        "[系统提醒] 你上一条输出中的标签未闭合（<tool_code> / <todo_write> / <final> 之一，内容被截断），"
                                + "这次输出没有生效。请重新、完整地输出这一步；参数很长时先拆小，"
                                + "或改用能直接把内容写进文档的工具。若任务其实已完成，请直接输出最终总结。",
                        "[System reminder] A tag in your last output was left unclosed (<tool_code> / <todo_write> / "
                                + "<final>; the content was cut off), so that output had no effect. Re-emit this step in "
                                + "full; split long arguments first, or use a tool that writes the content into the "
                                + "document directly. If the task is actually done, output the final summary.");
        if (truncatedSource == null || !truncatedSource.contains("write_docx")) return base;
        return base + LangText.of(
                "\n被截断的是 write_docx：整篇正文一次装不下，文件没有写成。请分段写——先用 write_docx 只写开头一两节，"
                        + "再用同一个 fileName 加 append=true 逐段续写，每次不超过约 1500 字，直到写完；不要再把整篇塞进一次调用。",
                "\nThe truncated call was write_docx: the whole document does not fit in one call and no file was "
                        + "written. Write it in parts: first call write_docx with only the opening section or two, then "
                        + "call it again with the same fileName and append=true for each further part (about 1,500 "
                        + "characters at most per call) until done. Do not put the whole document into one call again.");
    }

    /**
     * 空响应处置：按瞬时错误的退避预算重试本轮（空 AiMessage 不入栈，栈未污染可同 depth 重放）；
     * 预算耗尽转终态错误——比静默 FINISHED 强，用户至少知道出了什么事、可以重发。
     */
    private void handleEmptyResponse(StreamingChatLanguageModel model,
                                     java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                     String conversationId, String projectId, Long userId, String modelId,
                                     int depth, StringBuilder executionLog, AgentMode agentMode, RunGuard guard) {
        // conversationId 与 guard.conversationId 恒等，保留形参只为不动调用方的实参顺序
        LlmErrorClassifier.Kind kind = LlmErrorClassifier.Kind.TRANSIENT;
        // 已改动过东西、或已为空回答换过一次模型（dev-board#2894）：不再付费多问一次
        if (!guard.emptyAnswerSwitched && !changedSomething(guard)
                && !guard.websiteGateway
                && !chatModelFactory.usesOwnAccount() && guard.llmRetries < kind.maxRetries()) {
            int attempt = ++guard.llmRetries;
            long delaySec = kind.retryDelaySeconds(attempt);
            log.warn("Empty LLM response for {} (attempt {}/{}), retrying in {}s",
                    conversationId, attempt, kind.maxRetries(), delaySec);
            sendTextDelta(guard, String.format(
                    LangText.of("\n\n> 模型返回了空响应，%d 秒后自动重试（第 %d/%d 次）…\n\n",
                            "\n\n> The model returned an empty response; retrying in %d s (attempt %d/%d)…\n\n"),
                    delaySec, attempt, kind.maxRetries()));
            // 同 onError 的重试路径：定时器线程不继承平台通道身份，必须显式重建
            LLM_RETRY_SCHEDULER.schedule(PlatformAiUserScope.wrap(() -> {
                try {
                    runLoop(model, messages, conversationId, projectId, userId, modelId,
                            depth, executionLog, agentMode, guard);
                } catch (Exception retryEx) {
                    log.error("Empty-response retry failed for {}", conversationId, LogSafe.trace(retryEx));
                    handleStreamErrorTerminal(guard, projectId, userId, retryEx, null, executionLog);
                }
            }), delaySec, java.util.concurrent.TimeUnit.SECONDS);
            return;
        }
        log.error("Empty LLM response persisted after retries for {}", conversationId);
        handleStreamErrorTerminal(guard, projectId, userId,
                new OpenRouterStreamingChatModel.EmptyResponseException(null),
                LlmErrorClassifier.Kind.EMPTY_ANSWER, executionLog);
    }

    /**
     * 溢出后的强制压缩：跳过阈值判断做剪枝 + 折叠，原地替换消息栈（同 compactIfNeeded 的
     * 先拷贝再清空口径）。返回 true = 确实缩小了，可以重放一次。
     */
    private boolean forceCompactAfterOverflow(java.util.List<dev.langchain4j.data.message.ChatMessage> messages,
                                              String conversationId, String modelId) {
        try {
            java.util.List<dev.langchain4j.data.message.ChatMessage> compacted =
                    runLoopCompactor.forceCompact(messages, modelId);
            if (compacted == messages) {
                return false;
            }
            log.info("Forced compaction after overflow for {}: {} -> {} messages",
                    conversationId, messages.size(), compacted.size());
            java.util.List<dev.langchain4j.data.message.ChatMessage> snapshot =
                    new java.util.ArrayList<>(compacted);
            messages.clear();
            messages.addAll(snapshot);
            return true;
        } catch (Exception e) {
            log.warn("Forced compaction after overflow failed for {}", conversationId, LogSafe.trace(e));
            return false;
        }
    }

    // =================================================================================
    // Loop guard & SSE helpers
    // =================================================================================

    /**
     * 通过 text_delta 事件向前端推送一段内容（与流式 token 走同一渲染管线）。
     */
    /**
     * 推一段正文。
     *
     * <p>信封必须用真正的 JSON 序列化器拼（dev-board#288）：手写的四条 replace
     * 只处理了 \\ " \n \r，**漏掉了制表符与其余控制字符**。模型从表格/代码块里带出一个
     * Tab（法律文书里的表格内容极常见），这条 text_delta 就是非法 JSON——
     * 客户端 `JSON.parse` 抛错后按原文渲染，用户看到的是 `{"content":"…` 这一串信封本身。
     * Jackson 的 writeValueAsString 会把 U+0000-U+001F 全部转义，这类问题一次性绝迹。
     */
    private void sendTextDelta(RunGuard guard, String content) {
        // 编排器补发的工具过程标签也进回放日志：只记模型 token 的话，切回会话时过程卡全没了
        if (guard != null) guard.trace.recordText(content);
        sendRunEvent(guard, "text_delta", jsonContentEnvelope(content));
    }

    /** {"content": "..."} 信封，转义交给 Jackson。序列化失败时退回不带正文的空信封而不是发出非法 JSON。 */
    /**
     * 账户类失败的 {@code error} 事件载荷（登录后置 4011 契约，dev-board#1046）。
     *
     * <p>这一路原来推的是裸文案字符串；现在是 JSON {@code {message, code, kind, reason?}}：
     * {@code NOT_CONNECTED} 的 code 是 4011（前端据此就地弹登录层），其余 kind 是 1。
     * 只加字段不改语义——{@code message} 就是原来那句文案；插件侧 chatSession.js 本来就
     * 先 {@code JSON.parse(data).message}、解析失败再用原串，两种形状都接得住；桌面
     * useAgentStream 同样先试 JSON。其余 error 路径（LLM 故障、内部错误）载荷不变，仍是字符串。
     */
    static String accountErrorPayload(com.checkba.service.account.AccountException e) {
        return accountErrorPayload(e, null);
    }

    /** @param notice the catalogued notice key the client shows (errors.*), or null to let it choose */
    static String accountErrorPayload(com.checkba.service.account.AccountException e, String notice) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (notice != null) body.put("notice", notice);
        body.put("message", e.getMessage() == null ? "" : e.getMessage());
        boolean required = e.getKind() == com.checkba.service.account.AccountException.Kind.NOT_CONNECTED;
        body.put("code", required ? com.checkba.service.account.AccountRequired.CODE : 1);
        body.put("kind", e.getKind().name());
        if (e.getReason() != null && !e.getReason().isBlank()) {
            body.put("reason", e.getReason());
        } else if (required) {
            body.put("reason", com.checkba.service.account.AccountRequired.REASON_PLATFORM_AI);
        }
        try {
            return SKILL_UPDATE_MAPPER.writeValueAsString(body);
        } catch (Exception ex) {
            return e.getMessage() == null ? "" : e.getMessage();
        }
    }

    /** XML 兜底里正文与 doc_start_stream 写在同一条回复时，告诉模型正文已写入（dev-board#1971）。 */
    static final String DOC_STREAM_BODY_WRITTEN = "(System Note: The document text you wrote after this call in the "
            + "same reply has been written into the document and the stream is closed. Do NOT write it again; reply "
            + "with a short <final> summary for the user.)";

    /**
     * XML 兜底的 doc_start_stream（dev-board#1971）：流式协议要正文在<b>下一轮</b>，可文字调用的模型常把正文
     * 紧跟在调用后面一起写完——工具执行时这段已经流过去了，下一轮又没有正文，文档留空。
     * 这里把调用之后、编辑器可见的那段正文补写进文档并收流。没有正文时什么都不做，照常等下一轮。
     */
    private boolean writeBodyAfterStreamCall(RunGuard guard, String conversationId, String content, String rawCode) {
        if (!editorBridgeService.isStreamingMode(conversationId)) return false;
        String body = AgentStreamHandler.editorVisible(XmlToolCallParser.textAfterCall(content, rawCode));
        if (body == null || body.isBlank()) return false;
        editorBridgeService.noteStreamContent(conversationId, body);
        sseEmitterService.send(conversationId, "doc_stream_data", jsonContentEnvelope(body.strip() + "\n"));
        editorBridgeService.setStreamingMode(conversationId, false);
        sendRunEvent(guard, "doc_stream_end", streamEndPayload(guard, true));
        log.info("Wrote {} chars of same-reply body into the stream target for {}", body.length(), conversationId);
        return true;
    }

    static String jsonContentEnvelope(String content) {
        try {
            return "{\"content\":" + SKILL_UPDATE_MAPPER.writeValueAsString(content == null ? "" : content) + "}";
        } catch (Exception e) {
            return "{\"content\":\"\"}";
        }
    }

    /**
     * 两轮纠正后 tool_code 仍被截断时的收尾说明（dev-board#768）。
     *
     * <p><b>必须带 {@code <final>} 包裹。</b>截断恰恰发生在 {@code <tool_code>} 里、标签没闭合，
     * 裸接在后面的文字对两端解析器（插件 {@code createTagStreamParser}、桌面
     * {@code useAgentStream}）而言就落在工具载荷作用域内，两边都整块丢弃——说明一个字
     * 都到不了用户眼前。{@code <final>} 在两端的路由里都优先于未闭合的工具作用域，
     * 是把它捞回正文的正路。真机实录：用户只看到一个空白气泡加一行「已完成 · 55 秒」。
     *
     * <p>这段字既 {@code sendTextDelta} 一次（本轮的流已经放完了，不补就连流里都没有），
     * 也拼进落库正文——后者是插件端「终态零正文 → 去 /api/ai/history 补取」的兜底依据。
     */
    static String truncatedToolNoticeDelta() {
        return "<final>" + LangText.of(
                "\n\n> 上一步的工具调用参数太长，模型输出被截断了两次，这一步没有执行完。"
                        + "常见原因是要写进文档的表格或正文被整段塞进了工具参数。"
                        + "可以让我把这一步拆小（分几次写），或改用能直接把内容写进文档的工具重试。",
                "\n\n> The last tool call's arguments were too long and the model's output was cut off twice, "
                        + "so that step did not finish. This usually happens when a whole table or passage "
                        + "meant for the document is pasted into the tool arguments. Ask me to split that step "
                        + "into smaller writes, or to retry with a tool that writes into the document directly.")
                + "</final>";
    }

    /**
     * BUG-40：Plan 模式与任务清单的产物落盘到项目根「AI Assistant Files/&lt;会话文件夹&gt;/」，
     * 此前对话里只有一条 log.info，用户在资源管理器里突然多出一个文件夹却毫无预警。
     *
     * <p>给完整相对路径（根目录 / 会话子目录 / 文件名），用户照着能找到；根目录的中文名与
     * FileTree.vue::displayName() 的展示别名一致。同一条流也发到 Office/WPS 任务窗格，
     * 所以文案不引用任何界面位置（「左侧资源管理器」在窗格里不成立）。
     */
    static String artifactSavedNoticeDelta(String folderName, String fileName) {
        return LangText.of("\n\n> 已保存到项目文件：", "\n\n> Saved to project file: ")
                + artifactSavedRelativePath(folderName, fileName);
    }

    /**
     * 落盘产物的相对路径（从项目根算）。「已保存到项目文件」提示与 artifact saved 事件共用这一处，
     * 保证两者逐字相同——前端历史回放时要按提示里的路径反查 fileId。
     */
    static String artifactSavedRelativePath(String folderName, String fileName) {
        return LangText.of("AI 助手文件/", "AI Assistant Files/") + folderName + "/" + fileName;
    }

    /** 回复里挑出的计划类 artifact（#1052）。 */
    record PlanArtifact(String type, String name, String content) {
    }

    private static final java.util.regex.Pattern ARTIFACT_BLOCK =
            java.util.regex.Pattern.compile("<artifact(\\s[^>]*)?>([\\s\\S]*?)</artifact>");
    private static final java.util.regex.Pattern ARTIFACT_OPEN =
            java.util.regex.Pattern.compile("<artifact(\\s[^>]*)?>");
    private static final java.util.regex.Pattern ARTIFACT_TYPE_ATTR =
            java.util.regex.Pattern.compile("(?:^|\\s)type\\s*=\\s*\"([^\"]*)\"");
    private static final java.util.regex.Pattern ARTIFACT_NAME_ATTR =
            java.util.regex.Pattern.compile("(?:^|\\s)name\\s*=\\s*\"([^\"]*)\"");

    private static String artifactAttr(java.util.regex.Pattern attr, String attrs) {
        if (attrs == null) return null;
        java.util.regex.Matcher m = attr.matcher(attrs);
        return m.find() ? m.group(1) : null;
    }

    /** 回复标签被当成原生工具调用时回喂模型的纠正（只给模型看，不进过程卡）。 */
    static String replyTagCallCorrection(String tag) {
        return "Error: '" + tag + "' is not a tool and nothing was executed. It is a reply tag: write <" + tag
                + " ...>...</" + tag + "> directly in your reply text"
                + ("artifact".equals(tag)
                        ? ", e.g. <artifact type=\"implementation_plan\" name=\"...\">plan text</artifact>."
                        : ".");
    }

    /**
     * 挑回复里要落盘的计划类 artifact（属性顺序不定）：有 implementation_plan 就取第一个
     * implementation_plan（要停机等审批的那份），没有才取第一个 task_list；
     * 一个计划类 artifact 都没有时返回 null（不落盘）。
     */
    static PlanArtifact firstPlanArtifact(String text) {
        if (text == null || !text.contains("<artifact")) return null;
        PlanArtifact plan = firstArtifactOfType(text, "implementation_plan");
        return plan != null ? plan : firstArtifactOfType(text, "task_list");
    }

    /**
     * 按出现顺序找第一个指定 type 的闭合 artifact；没有闭合的，退回该类型第一个开标签之后的
     * 全部文本（截断的计划照旧落盘）。
     */
    private static PlanArtifact firstArtifactOfType(String text, String wanted) {
        java.util.regex.Matcher m = ARTIFACT_BLOCK.matcher(text);
        while (m.find()) {
            if (wanted.equals(artifactAttr(ARTIFACT_TYPE_ATTR, m.group(1)))) {
                return new PlanArtifact(wanted, artifactAttr(ARTIFACT_NAME_ATTR, m.group(1)), m.group(2).trim());
            }
        }
        java.util.regex.Matcher open = ARTIFACT_OPEN.matcher(text);
        while (open.find()) {
            if (!wanted.equals(artifactAttr(ARTIFACT_TYPE_ATTR, open.group(1)))) continue;
            String rest = text.substring(open.end());
            int end = rest.indexOf("</artifact>");
            if (end >= 0) rest = rest.substring(0, end);
            return new PlanArtifact(wanted, artifactAttr(ARTIFACT_NAME_ATTR, open.group(1)), rest.trim());
        }
        return null;
    }

    /** 计划审阅（dev-board#1022）：artifact saved 事件载荷，交 Jackson 转义。 */
    static String artifactSavedEventJson(String artifactId, Long fileId, String filePath, String type) {
        com.fasterxml.jackson.databind.node.ObjectNode node = SKILL_UPDATE_MAPPER.createObjectNode();
        node.put("operation", "saved");
        node.put("id", artifactId == null ? "" : artifactId);
        node.put("fileId", fileId);
        node.put("filePath", filePath);
        node.put("type", type);
        return node.toString();
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s
                : s.substring(0, tagSafeCut(s, max)) + LangText.of("...(截断)", "...(truncated)");
    }

    static void appendBoundedExecutionLog(StringBuilder executionLog, String entry) {
        appendBoundedTail(executionLog, entry, EXECUTION_LOG_LIMIT,
                EXECUTION_LOG_TRUNCATED_MARKER, true);
    }

    /**
     * 已流给律师看过的一段并进执行日志（#3050 B5）：之后的增量保存、空末轮、取消与出错都从执行日志取，
     * 按发生顺序、不丢也不重复。流式缓冲清空（已在执行日志里）；先前存的正文不含这一段，作废。
     */
    static void foldShownText(RunGuard guard, StringBuilder executionLog, String shown) {
        if (shown != null && !shown.isEmpty()) appendBoundedExecutionLog(executionLog, shown);
        guard.takeStreamSnapshot();
        guard.savedContent = null;
    }

    /** 工具轮里模型自己说的话：调用本身由过程卡记录，去掉模型写的调用与结果，免得历史里出现两次。 */
    static String toolRoundLead(String content) {
        if (content == null) return "";
        return content.replaceAll("(?s)<process\\b[^>]*>.*?</process>", "")
                .replaceAll("(?s)<tool_code>.*?</tool_code>", "")
                .replaceAll("(?s)<tool_output\\b[^>]*>.*?</tool_output>", "")
                .strip();
    }

    private static void appendBoundedTail(StringBuilder buffer, String text, int limit,
                                          String marker, boolean alignProcess) {
        buffer.append(text);
        if (buffer.length() <= limit) return;
        int tailBudget = Math.max(0, limit - marker.length());
        int keepFrom = Math.max(0, buffer.length() - tailBudget);
        if (alignProcess) {
            int boundary = buffer.indexOf("<process", keepFrom);
            if (boundary >= 0) keepFrom = boundary;
        }
        String tail = buffer.substring(keepFrom);
        if (tail.length() > tailBudget) tail = tail.substring(tail.length() - tailBudget);
        buffer.setLength(0);
        buffer.append(marker).append(tail);
    }

    /**
     * 截断点回退：不许把切口留在一个还没闭合的协议标签形状中间。
     *
     * <p>截断先于 {@link AgentTagProtocol#escape} 发生（截断口径按原文字数，与前端
     * 「...(截断)」提示一致）。切口若落在 {@code <tool_output status="SUC} 这种半截标签里，
     * 它没有 {@code >}，中和认不出、原样放行；紧随其后的是截断后缀和外层自己的
     * {@code </tool_output>}，前端 tagRegex 的 {@code [^>]*} 属性段会一路吃到那个闭合标签的
     * {@code >}——真正的闭合被当成属性吞掉，本轮剩下的正文全被塞进折叠区、工具行一直转圈。
     *
     * <p>只回退「还能长成已知标签」的形状：合同里的 {@code <甲方}、比较符 {@code a < b}
     * 不是标签形状，照旧按字数切，展示内容不凭空少一截。
     */
    private static int tagSafeCut(String s, int max) {
        int lt = s.lastIndexOf('<', max - 1);
        if (lt < 0) return max;
        // 切口之前已经闭合过，这个 '<' 不是半截标签
        if (s.lastIndexOf('>', max - 1) > lt) return max;
        boolean closing = lt + 1 < max && s.charAt(lt + 1) == '/';
        String body = s.substring(closing ? lt + 2 : lt + 1, max);
        for (String tag : AgentTagProtocol.TAGS) {
            // 标签名还没写全，或标签名已写全、后面正在写属性
            if (tag.startsWith(body)
                    || (body.startsWith(tag) && Character.isWhitespace(body.charAt(tag.length())))) {
                return lt;
            }
        }
        return max;
    }

    /** 工具输出在面板和可追溯历史里的默认展示上限；模型上下文仍保留完整结果。 */
    private static final int TOOL_OUTPUT_DISPLAY_LIMIT = 4000;
    /** 结果型工具的展示上限：它们的输出本身就是要给用户核验的成果 */
    private static final int RESULT_TOOL_OUTPUT_DISPLAY_LIMIT = 16000;
    /**
     * 「输出即成果」的工具：截断会砍掉用户最需要核对的那一段，
     * 且 dispatch_subtask 的输出是 JSON（截断后前端结构化子任务卡直接解析失败退回裸文本）。
     * 放宽只影响 SSE 载荷大小，不进上下文、不影响 token 与计费。
     */
    private static final Set<String> RESULT_HEAVY_TOOLS =
            Set.of("dispatch_subtask", "extract_file_text", "pdf_inspect",
                    // read_document 与 extract_file_text 是同一条抽取链路的两个入口（按 fileId 读全文），
                    // 只给其中一个放宽展示上限，用户会看到「同一个动作，有时看得到全文、有时被砍掉」——
                    // 而他自己并不知道模型这两次挑了不同的工具（审计 A14）
                    "read_document",
                    // 结构审计报告本身就是给用户核对的成果（编号/引用/算术/修订清单），砍到 4000 用户看不到后半
                    "doc_audit_structure",
                    // 逐段全文审查的汇总（问题清单 + 术语表 + 覆盖记录）同样是给用户核对的成果
                    "doc_review_full_text",
                    // 逐份核查的每份结论（dev-board#2467）：律师要能点开看到每一份文件名与结论
                    "review_files",
                    // 法源结构化结果供用户在资料卡核对；仍保留有界截断与前端截断提示。
                    "law_search", "law_search_keyword", "law_recognition", "get_law_article", "case_search");

    /** 该工具的面板展示上限。前端截断提示按 {@code ...(截断)} 后缀判定，不要在文案里写死字数。 */
    static int toolOutputDisplayLimit(String toolName) {
        return toolName != null && RESULT_HEAVY_TOOLS.contains(toolName)
                ? RESULT_TOOL_OUTPUT_DISPLAY_LIMIT
                : TOOL_OUTPUT_DISPLAY_LIMIT;
    }

    /** 反问标签的起始形态：{@code <question>}、带属性的 {@code <question type=...>}、以及跨行写法都算。 */
    private static final java.util.regex.Pattern QUESTION_TAG_START =
            java.util.regex.Pattern.compile("<question(?=[\\s/>])", java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * 助手正文里是否含反问标签。
     *
     * <p>刻意只认起始标签：模型把 {@code </question>} 漏掉（截断/笔误）时，问题正文已经流给
     * 用户看了，此时按「有问题」停机远好过当成正常收尾——后者会让用户对着一个没有下文的
     * 问句，而会话状态显示已完成。
     */
    /** 开了必须闭的结构标签（截断守卫用）。 */
    private static final java.util.List<String> TRUNCATION_GUARDED_TAGS =
            java.util.List.of("tool_code", "todo_write", "final");

    /**
     * 输出是不是在某个结构标签里被截断了。
     *
     * <p>原来只看 `<tool_code>`：模型在 `<todo_write>` 的长 JSON 里被切断时不算，回合就静默收尾——
     * 尽调起草实测一轮里连丢四个回合（每次只输出 12-500 字符就断），用户看到的是「什么都没发生」。
     */
    static boolean endsWithUnclosedTag(String content) {
        if (content == null || content.isBlank()) return false;
        for (String tag : TRUNCATION_GUARDED_TAGS) {
            // 开标签用前缀匹配：截断可能发生在开标签自己身上（实测最短的一次只输出了 "<todo_write"）
            int open = content.lastIndexOf("<" + tag);
            if (open < 0) continue;
            int close = content.lastIndexOf("</" + tag + ">");
            if (close < open) return true;
        }
        return false;
    }

    static boolean containsQuestion(String content) {
        return content != null && QUESTION_TAG_START.matcher(content).find();
    }

    /**
     * 反问停机：保存本轮回复、打 AWAITING_INPUT 状态点、发 bubble_end 关流，**不递归**。
     *
     * <p>形态照抄 implementation_plan 的停机待审批：答案是**下一轮普通用户消息**，
     * 不做「工具调用里阻塞等人类回答」——工具分发跑在流式回调线程上，撞 600s callTimeout
     * 与 180s 无活动看门狗，taskExecutor 也只有 16/32；而律师完全可能关掉 app 明天再来答。
     *
     * <p>刻意不触发记忆管线与版本落档（与待审批一致）：本轮还没结束，用户答完的那一轮
     * 收尾时会一并跑。
     *
     * <p>连续反问不会被守卫误伤：RunGuard（含 StuckDetector 滑动窗口、步数预算、重试预算）
     * 每次 handleUserMessage 新建，而用户的回答就是新一轮消息，所以「答一个又被问下一个」
     * 是两个独立的 run；StuckDetector 也只记录工具调用签名，反问本身根本不进窗口。
     * 若哪天把 RunGuard 改成跨轮复用，必须让反问轮不计入打转窗口与步数预算。
     */
    private void stopForUserQuestion(RunGuard guard, String projectId, Long userId, String persistedContent) {
        log.info("Detected <question> for {}, stopping loop and waiting for user answer", guard.conversationId);
        recordEditState(guard, guard.conversationId);
        noteAmountsBeforeStop(guard, projectId);
        saveAssistantMessage(guard, projectId, userId, persistedContent + streamWriteNote(guard));
        markRunState(guard, AgentRunStateService.RunStatus.AWAITING_INPUT);
        // status=awaiting_input：会话列表显示「待回答」（区别于待审批），前端解锁输入区
        sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "awaiting_input"));
        closeSse(guard);
        endRun(guard);
    }

    /**
     * 等待组件的停机（dev-board#1016）：工具刚发出 component_required、请用户下载本机组件。
     *
     * <p>此前只靠工具返回文案让模型自己停下，而 pdf_to_word 那条路径还一边弹下载提示、
     * 一边照做结构级转换——模型拿到一份丢了表格的 docx 接着干，组件装完前端又自动重发原消息，
     * 同一件事做两遍。现在一律在编排器收尾：落库、状态记 AWAITING_INPUT（等用户在下载卡片上做选择，
     * 与反问同一种「等人」状态，前端解锁输入区），bubble_end 带 reason=component_required。
     * 组件装好后由前端自动把原消息重发一次，那是新的一轮。
     *
     * <p>刻意复用 AWAITING_INPUT 而不新增状态：新增状态要同步四处（见 ai-chat.md），
     * 而这里的语义（后台没东西在跑、在等用户操作）与反问完全相同。
     */
    /**
     * 这次工具调用里有图片/扫描件等用户同意云端识别（dev-board#1901）：把整批文件变成一张对话内的确认卡，
     * 本轮按「等组件」收尾（{@link #stopForComponent}），用户选完由前端重发原消息。
     */
    private void requestOcrConsentIfPending(String conversationId, Long userId) {
        if (ocrCloudConsent == null) return;
        Map<String, Object> fields = ocrCloudConsent.drainPending(userId, conversationId);
        if (fields != null) editorBridgeService.sendOcrConsentRequiredAction(conversationId, fields);
    }

    /** 等组件 / 等识别方式时写在回答末尾的话（中、英）：只能在电脑上选，手机端据此换成「请在电脑上确认」。 */
    static final String[][] COMPONENT_NOTICES = {
            {"\n\n> 有图片或扫描件需要云端识别，已在对话里列出，请选择允许本次、始终允许或跳过。选择后会继续原任务。",
                    "\n\n> Some images or scans need cloud OCR; they are listed in the chat. Choose allow once, always allow, or skip. "
                            + "The original task continues after your choice."},
            {"\n\n> 已显示扫描件识别方式，请选择云端识别或本地处理。确认后会继续原任务。",
                    "\n\n> Choose cloud OCR or local processing in the displayed options. The original task will continue after your choice."},
            {"\n\n> 这一步需要先安装本机组件，已在界面上请你确认下载。装好后会自动继续这一步。",
                    "\n\n> This step needs a local component first; you have been asked to confirm the download. "
                            + "It will continue automatically once the component is installed."}};

    /** 暂停时写在回答末尾的话（中、英）：都指着电脑上的「继续」按钮，手机端换成自己的说法（{@link MobileChatText}）。 */
    static final String[] PAUSED_BY_USER = {
            "\n\n> 已按你的要求暂停。点击「继续」会从这里接着做同一个任务。",
            "\n\n> Paused at your request. Click Continue to resume the same task from here."};
    static final String[] PAUSED_NO_PROGRESS = {
            "\n\n> 多次工具调用得到相同结果，任务没有继续推进，已暂停。请补充信息或点击「继续」后换一种做法。",
            "\n\n> Repeated tool calls produced the same result without progress, so the run is paused. Add guidance or continue with a different approach."};
    static final String[] PAUSED_STEP_TOO_LONG = {
            "\n\n> 模型输出连续多次达到长度上限、工具调用无法完整发出，先暂停。点击下方「继续执行」可接着执行。",
            "\n\n> The model's output kept hitting the length limit and the tool call could not be emitted in full; pausing here. Click Resume below to pick it up again."};
    static final String[] PAUSED_ANSWER_TOO_LONG = {
            "\n\n> 回答达到单次输出长度上限被截断，点击下方「继续执行」可接着生成。",
            "\n\n> The answer was cut off by the per-response output length limit. Click Resume below to keep generating."};

    private void stopForComponent(RunGuard guard, String projectId, Long userId, String persistedPrefix) {
        if (editorBridgeService.consumeOcrConsentWait(guard.conversationId)) {
            editorBridgeService.consumeOcrRouteWait(guard.conversationId);
            stopForComponentWith(guard, projectId, userId, persistedPrefix,
                    LangText.of(COMPONENT_NOTICES[0][0], COMPONENT_NOTICES[0][1]));
            return;
        }
        boolean ocrChoice = editorBridgeService.consumeOcrRouteWait(guard.conversationId);
        String[] notice = COMPONENT_NOTICES[ocrChoice ? 1 : 2];
        stopForComponentWith(guard, projectId, userId, persistedPrefix, LangText.of(notice[0], notice[1]));
    }

    private void stopForComponentWith(RunGuard guard, String projectId, Long userId, String persistedPrefix, String notice) {
        sendTextDelta(guard, notice);
        log.info("component_required for {}: ending the turn and waiting for the download", guard.conversationId);
        noteAmountsBeforeStop(guard, projectId);
        saveAssistantMessage(guard, projectId, userId, persistedPrefix + notice + streamWriteNote(guard));
        // 运行状态记 FINISHED 而不是 AWAITING_INPUT：重连时的 run_state 事件只带 status 不带 reason，
        // 记 AWAITING_INPUT 会让刷新后的前端把它当成模型的反问（输入区「等你回答」、会话列表「待回答」）。
        // 「等组件」的续跑由前端在组件装好后重发原消息触发，后台没有任何东西在等，就是 FINISHED。
        // bubble_end 仍带 reason=component_required，让在线的前端知道这一轮是因组件停的。
        markRunState(guard, AgentRunStateService.RunStatus.FINISHED);
        sendRunEvent(guard, "bubble_end", bubbleEndPayload(guard, "awaiting_input", "component_required"));
        closeSse(guard);
        endRun(guard);
    }

    /** 停在提问上之前，把本轮的指令、技能与目标文档留给回答的那一轮。 */
    private void rememberQuestion(RunGuard guard, String questionId) {
        if (inboxService == null || !isCurrentRun(guard)) return;
        java.util.LinkedHashSet<String> inheritedSkills = new java.util.LinkedHashSet<>(guard.clarificationSkillIds);
        skillRouter.activeSkills(guard.runId).stream().filter(skill -> "auto".equals(skill.source()))
                .forEach(skill -> inheritedSkills.add(skill.definition().getId()));
        inboxService.rememberClarification(guard.runId, questionId, new AgentInboxService.Clarification(
                java.util.List.copyOf(guard.opinionInstructions), java.util.List.copyOf(inheritedSkills),
                guard.opinionTargetFileId, guard.opinionTargetFileName));
    }

    /**
     * ask_user 工具的停机（dev-board#868）。形态与 {@link #stopForUserQuestion} 完全一致
     * （AWAITING_INPUT、不递归、答案是下一轮普通用户消息），只多两件事：
     * <ol>
     *   <li>把问题以 {@code <question kind="ask_user" ...>} 标记流给前端并随本轮落库——历史回灌、
     *       Office/WPS 任务窗格（只认文本流）与模型下一轮读到的历史都靠这一份；</li>
     *   <li>再发一条结构化的 SSE {@code ask_user} 事件（带版本号），桌面端问题卡以它为准。</li>
     * </ol>
     * 两者顺序固定：标记在前、事件在后，事件到达时覆盖解析器从标记里拼出的那份。
     */
    private void stopForAskUser(RunGuard guard, String projectId, Long userId,
                                String persistedPrefix, AskUserQuestion question) {
        rememberQuestion(guard, question.id());
        String markup = question.toMarkup();
        sendTextDelta(guard, markup);
        sendRunEvent(guard, AskUserQuestion.SSE_EVENT, question.toEventJson());
        log.info("ask_user {} for {}: {} option(s), multi={}", question.id(), guard.conversationId,
                question.options().size(), question.multiSelect());
        noteAskedAmounts(guard, question);
        stopForUserQuestion(guard, projectId, userId, persistedPrefix + markup);
    }

    /**
     * 这次工具调用是不是一次有效的 ask_user。按<b>参数</b>重建问题而不是读工具输出：
     * 工具方法只做校验（生产里它与这里用同一个 {@link AskUserQuestion#of}），回放评测里
     * 工具输出是桩。参数解析不了（只可能出现在桩掉校验的回放里）时按普通工具处理、不停机。
     */
    static AskUserQuestion askUserFrom(String toolName, String argsJson) {
        if (!AskUserQuestion.TOOL_NAME.equals(toolName)) return null;
        try {
            return AskUserQuestion.fromArgsJson(argsJson, AskUserQuestion.newId());
        } catch (IllegalArgumentException e) {
            log.warn("ask_user arguments rejected after a successful dispatch: {}", LogSafe.why(e));
            return null;
        }
    }

    /** 未配 AgentInboxService（手工 new 的测试）时的挂起调用兜底；键 = 会话|问题 id。 */
    private final java.util.concurrent.ConcurrentHashMap<String, AgentInboxService.PendingCall> memoryPendingCalls =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 破坏性确认闸（C5 / P2-1）：该工具需要确认就返回确认卡并把原调用存起来，否则 null。
     * 每次都问；重放走 {@link #dispatchTool} 直连，不会再过闸。
     */
    private AskUserQuestion confirmationGate(RunGuard guard, String toolName, String argsJson,
                                             String projectId, Long userId) {
        if (needsOfficialImageConsent(toolName, argsJson, projectId, userId)) {
            // What the user sees, approves and what runs afterwards are the same frozen arguments
            argsJson = officialImageArgs(guard, toolName, argsJson, projectId);
            String account = ownAiRouting.activeProviderId();
            AskUserQuestion card = OfficialImageConfirmation.question(toolName, argsJson, account, AskUserQuestion.newId());
            keepPendingCall(guard, card, new AgentInboxService.PendingCall(toolName, argsJson, null, account, null));
            synchronized (guard) {
                if (!guard.isCancelled()) officialImagePermits.registerCard(card.id(), userId, guard.conversationId, account);
            }
            return card;
        }
        if (!toolRegistry.requiresConfirmation(toolName)) return priceGate(guard, toolName, argsJson, projectId, userId, false);
        boolean assignment = com.checkba.service.assignment.AssignmentConfirmation.TOOL.equals(toolName);
        String name = toolRegistry.resolve(toolName).map(ToolRegistry.RegisteredTool::displayName).orElse(toolName);
        if (name == null || name.equals("工具执行") || name.equals("Tool execution")) name = toolName;
        Long project;
        try { project = projectId == null ? null : Long.valueOf(projectId.strip()); }
        catch (NumberFormatException notNumeric) { project = null; }
        // 交办落在哪个案件（dev-board#2588）：助理对话里是 matterId 那个，日程也按它查
        com.checkba.service.assistant.AssignmentTargets.Target target = assignment ? assignmentTarget(argsJson, project, userId) : null;
        final Long confirmProject = target != null ? target.projectId() : project;
        String[] table = new String[1]; // 卡上写的内容和存下来核对的指纹出自同一次读取
        AskUserQuestion question = assignment
                ? com.checkba.service.assignment.AssignmentConfirmation.question(argsJson, AskUserQuestion.newId(),
                        assignmentCost == null ? "$5.00" : assignmentCost.defaultCapLabel(),
                        taskId -> assignmentProjectTasks == null || confirmProject == null ? null
                                : assignmentProjectTasks.findById(taskId)
                                        .filter(t -> confirmProject.equals(t.getProjectId())).orElse(null),
                        // 「交给」每种对话都写；「案件」只有助理对话里才需要说
                        userClock.now().toLocalDate(), target == null ? null : target.assistantName(),
                        target == null || !target.fromAssistant() ? null : target.matterName())
                : DestructiveConfirmation.question(name, argsJson, AskUserQuestion.newId(), toolName,
                fileId -> projectFileService == null || confirmProject == null ? null
                        : projectFileService.findFile(fileId)
                                .filter(f -> confirmProject.equals(f.getProjectId()) && !Boolean.TRUE.equals(f.getIsDeleted()))
                                .map(com.checkba.model.entity.ProjectFile::getName).orElse(null),
                        params -> table[0] = readTableForCard(guard.conversationId, toolName, params));
        AskUserQuestion.CardModel cardModel = assignment
                ? com.checkba.service.assignment.AssignmentModels.forCard(guard.requestedModelId, chatModelFactory) : null;
        if (cardModel != null) question = question.withModel(cardModel);
        keepPendingCall(guard, question, new AgentInboxService.PendingCall(toolName, argsJson,
                cardModel == null ? null : cardModel.id(), null, null,
                DestructiveConfirmation.tableSnapshot(toolName, argsJson, params -> table[0])));
        return question;
    }

    // ==================== 日程确认卡（dev-board#2895） ====================

    /** 一条回复里的一次工具调用（原生或文字写的）。 */
    private record BatchCall(String name, String argsJson, String parseError) {}

    /** 一条回复里的 task_create 判完的样子：按下标记着没过的那些，或一张收齐全部条目的卡。 */
    private static final class ScheduleBatch {
        boolean decided;
        AskUserQuestion card;
        final java.util.Map<Integer, String> refused = new java.util.HashMap<>();
    }

    /**
     * 用户没要求记日程时，这一条 task_create 不分发。遇到这条回复里的第一条就把后面的一起核对：都过了出一张卡，
     * 有一条不过就不出卡，各条各回各的原因。返回 true = 由这里处理（看 batch.card / batch.refused），false = 照常分发。
     */
    private boolean holdForScheduleCard(RunGuard guard, ScheduleBatch batch, java.util.List<BatchCall> calls, int index,
                                        Long projectId, Long userId, String modelId) {
        if (!ScheduleConfirmation.TOOL.equals(calls.get(index).name()) || guard.assignmentRun
                || outsideTurnList(guard, ScheduleConfirmation.TOOL, projectId) != null
                || scheduleAskedByUser(guard, userId)) return false;
        if (!batch.decided) decideScheduleBatch(guard, batch, calls, index, projectId, userId, modelId);
        if (batch.card == null) {
            batch.refused.putIfAbsent(index, ScheduleConfirmation.heldBack());
            guard.noteToolResult(ScheduleConfirmation.TOOL, false);
        }
        return true;
    }

    private void decideScheduleBatch(RunGuard guard, ScheduleBatch batch, java.util.List<BatchCall> calls, int index,
                                     Long projectId, Long userId, String modelId) {
        batch.decided = true;
        java.util.List<ScheduleConfirmation.Entry> entries = new java.util.ArrayList<>();
        java.util.List<ScheduleConfirmation.Item> items = new java.util.ArrayList<>();
        java.util.List<Integer> accepted = new java.util.ArrayList<>();
        java.util.List<String> notRun = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        boolean read = false;
        for (int i = index; i < calls.size(); i++) {
            BatchCall call = calls.get(i);
            boolean schedule = ScheduleConfirmation.TOOL.equals(call.name());
            if (schedule && call.parseError() == null && !seen.add(batchCallKey(call.name(), call.argsJson()))) continue;
            // 读取之后的写入参数是猜的（dev-board#1982）：不收进卡里，让模型看过结果再提
            if (!schedule || read) {
                if (informsLaterCalls(call.name(), toolRegistry::isReadOnlyTool)) read = true;
                notRun.add(displayNameOf(call.name()));
                continue;
            }
            if (call.parseError() != null) {
                batch.refused.put(i, call.parseError());
                continue;
            }
            java.util.List<ScheduleConfirmation.Entry> collected = new java.util.ArrayList<>();
            var ctx = new com.checkba.service.ai.tools.ToolContext(projectId, guard.conversationId, userId, modelId,
                    List.of(), guard.roundOffered, guard.runId, new java.util.HashSet<>(), guard::isCancelled,
                    guard.defaultOutputFolderId, guard.activeFileId, null, guard.userMessage);
            ToolRegistry.ToolResult checked = ScheduleConfirmation.propose(collected,
                    () -> toolRegistry.execute(call.name(), call.argsJson(), ctx));
            if (checked == null || !checked.found() || !checked.success()) {
                batch.refused.put(i, checked == null || !org.springframework.util.StringUtils.hasText(checked.output())
                        ? BLANK_TOOL_OUTPUT : checked.output());
                continue;
            }
            ScheduleConfirmation.Entry entry = collected.isEmpty() ? ScheduleConfirmation.fromArgs(call.argsJson()) : collected.get(0);
            entries.add(entry);
            items.add(new ScheduleConfirmation.Item(call.argsJson(), entry.projectId(),
                    entry.computed() ? entry.date() : null));
            accepted.add(i);
        }
        String heldBack = ScheduleConfirmation.heldBack();
        if (batch.refused.isEmpty()) {
            try {
                AskUserQuestion card = ScheduleConfirmation.question(entries, AskUserQuestion.newId());
                keepPendingCall(guard, card, new AgentInboxService.PendingCall(ScheduleConfirmation.TOOL,
                        ScheduleConfirmation.pendingArgs(items, notRun), null, null, null));
                batch.card = card;
                return;
            } catch (IllegalArgumentException tooLong) {
                heldBack = ScheduleConfirmation.tooMany();
            }
        }
        for (int i : accepted) batch.refused.put(i, heldBack);
    }

    /** 用户自己这一轮的话要求了记日程，或他点了会议页的「提取待办」。插件开的对话里没有用户自己的话。 */
    private boolean scheduleAskedByUser(RunGuard guard, Long userId) {
        java.util.List<String> own = guard.opinionInstructions.stream()
                .filter(m -> m != null && !m.equals(guard.syntheticMessage)).toList();
        if (own.isEmpty()) return false;
        if (!ScheduleButtonPrompts.issued(userId, own.get(own.size() - 1))
                && !ScheduleRequest.asked(own, guard.previousAnswer)) return false;
        return pluginAgentSessions == null || guard.conversationId == null
                || !pluginAgentSessions.existsByConversationId(guard.conversationId);
    }

    /** 交办原话里有没有要求记日程；查不到就当没有。 */
    private boolean assignmentAsksForSchedule(String conversationId) {
        if (scheduleRuns == null || scheduleAssignments == null) return false;
        return scheduleRuns.findFirstByConversationIdOrderByIdDesc(conversationId)
                .flatMap(run -> scheduleAssignments.findById(run.getAssignmentId()))
                .map(a -> ScheduleRequest.askedByInstruction(a.getInstruction())).orElse(false);
    }

    private static String lastAssistantText(java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof dev.langchain4j.data.message.AiMessage a
                    && a.text() != null && !a.text().isBlank()) return a.text();
        }
        return null;
    }

    /** 日程确认卡的回答：确认 → 卡上几条按顺序各建一次，每条照常过全部检查；其他 → 一条也不建。 */
    private String replaySchedule(RunGuard guard, AgentInboxService.PendingCall pending, String name, boolean approved,
                                  String projectId, String conversationId, Long userId, String modelId, StringBuilder executionLog) {
        String notRun = ScheduleConfirmation.notRunNote(pending.argsJson());
        if (!approved) return "[系统提醒] " + DestructiveConfirmation.cancelledNote(name) + notRun;
        editorBridgeService.setCurrentConversationId(conversationId);
        java.util.List<ScheduleConfirmation.Item> items = ScheduleConfirmation.items(pending.argsJson());
        StringBuilder results = new StringBuilder();
        int created = 0;
        for (int i = 0; i < items.size(); i++) {
            ScheduleConfirmation.Item item = items.get(i);
            sendTextDelta(guard, String.format("<process name=\"%s\"><tool_code>%s(%s)</tool_code></process>",
                    name.replace("\"", "'"), pending.tool(), AgentTagProtocol.escape(truncate(item.argsJson(), 200))));
            ToolRegistry.ToolResult r = ScheduleConfirmation.confirmed(item, () -> dispatchTool(pending.tool(),
                    item.argsJson(), Long.parseLong(projectId), conversationId, userId, modelId, guard));
            String out = org.springframework.util.StringUtils.hasText(r.output()) ? r.output() : BLANK_TOOL_OUTPUT;
            String status = r.success() ? "SUCCESS" : "FAILURE";
            int limit = toolOutputDisplayLimit(pending.tool());
            sendTextDelta(guard, String.format("<tool_output status=\"%s\">%s</tool_output>", status,
                    AgentTagProtocol.escape(truncate(out, limit))));
            appendBoundedExecutionLog(executionLog, String.format(
                    "<process name=\"%s\"><tool_code>%s(%s)</tool_code><tool_output status=\"%s\">%s</tool_output></process>\n",
                    name.replace("\"", "'"), pending.tool(), AgentTagProtocol.escape(truncate(item.argsJson(), limit)),
                    status, AgentTagProtocol.escape(truncate(out, limit))));
            if (r.success()) created++;
            results.append("\n").append(i + 1).append(". ").append(r.success() ? "成功" : "失败").append("：").append(truncate(out, 1000));
        }
        return "[系统提醒] 用户已确认，卡上 " + items.size() + " 条已逐条执行，成功 " + created + " 条。结果：" + results
                + "\n据此向用户汇报（没建成的写明哪一条、为什么），不要再次创建这些事项。" + notRun;
    }

    private void keepPendingCall(RunGuard guard, AskUserQuestion question, AgentInboxService.PendingCall pending) {
        if (inboxService != null) {
            if (isCurrentRun(guard)) inboxService.rememberPendingCall(guard.runId, question.id(), pending);
        } else {
            memoryPendingCalls.put(guard.conversationId + "|" + question.id(), pending);
        }
        log.info("Tool {} for {} awaits user confirmation ({})", pending.tool(), guard.conversationId, question.id());
    }

    /** The user's own account cannot make this image: only official AI can, and only after the user says so. */
    private boolean needsOfficialImageConsent(String toolName, String argsJson, String projectId, Long userId) {
        if (officialImagePermits == null || !OfficialImageConfirmation.isOfficialImageTool(toolName)) return false;
        return OfficialImageConfirmation.requiresConfirmation(toolName, argsJson, ownAiRouting,
                requestKey -> imageAssetTasks != null && projectId != null && imageAssetTasks
                        .findByUserIdAndProjectIdAndRequestKey(userId, Long.valueOf(projectId.strip()), requestKey).isPresent());
    }

    /** The effective arguments (aliases resolved, this run's default folder filled in); throws when the folder is not usable. */
    private String officialImageArgs(RunGuard guard, String toolName, String argsJson, String projectId) {
        return OfficialImageConfirmation.TOOL_PPTX_GENERATE.equals(toolName)
                ? OfficialImageConfirmation.normalizeDeckArgs(argsJson, projectFileService,
                        Long.valueOf(projectId.strip()), guard == null ? null : guard.defaultOutputFolderId).toArgsJson()
                : OfficialImageConfirmation.normalizeImageArgs(argsJson).toArgsJson();
    }

    /** A new message: an unused "official AI, this once" for this conversation is over; a waiting card is not. */
    private void revokeOfficialImage(Long userId, String conversationId) {
        if (officialImagePermits != null) officialImagePermits.revokeForConversation(userId, conversationId);
    }

    /** Stop: the waiting card is over too. */
    private void endOfficialImage(String conversationId) {
        if (officialImagePermits != null) officialImagePermits.stopConversation(conversationId);
    }

    /**
     * 第一次用到从余额扣钱的法律检索、企业信息（dev-board#2827）：调用之前给价格卡并存起原调用，否则 null。
     * 没人在场的交办运行不问。always = 点的是给另一个账户看的卡：现在这个账户就算以前同意过也重新给一张。
     * 放行时把核对过的账户记在 guard.checkedPayer，发出请求前还要对一次。
     */
    private AskUserQuestion priceGate(RunGuard guard, String toolName, String argsJson, String projectId, Long userId, boolean always) {
        // 远程一轮已由 remotePriceRefusal 判过，永远不出价格卡
        if (guard.remoteReadOnly) return null;
        var quote = priceToShow(guard, toolName, projectId, userId, always);
        if (quote == null) return null;
        com.checkba.service.platform.PaidServicePrices prices = this.paidServicePrices;
        String service = com.checkba.service.platform.PaidServicePrices.serviceOfTool(toolName);
        AskUserQuestion question = PriceCard.question(prices, quote, service);
        keepPendingCall(guard, question, new AgentInboxService.PendingCall(toolName, argsJson, null, null,
                prices.priceText(quote, service) == null ? null : quote.payer()));
        return question;
    }

    /** 从手机或网页发来的回答不能算同意付费（dev-board#1918）：要付费而没在电脑上同意过的，返回给模型的拒绝；放行为 null。 */
    private String remotePriceRefusal(RunGuard guard, String toolName, String projectId, Long userId, boolean always) {
        return guard.remoteReadOnly && priceToShow(guard, toolName, projectId, userId, always) != null
                ? com.checkba.service.mobile.RemoteTurnPolicy.priceRefusal() : null;
    }

    /** 这次调用要先让用户看的价格，不用看为 null。 */
    private com.checkba.service.platform.PaidServicePrices.Quote priceToShow(RunGuard guard, String toolName, String projectId,
                                                                            Long userId, boolean always) {
        guard.checkedPayer = null;
        com.checkba.service.platform.PaidServicePrices prices = this.paidServicePrices;
        String service = com.checkba.service.platform.PaidServicePrices.serviceOfTool(toolName);
        if (prices == null || service == null || guard.assignmentRun || !toolRegistry.hasTool(toolName)
                || outsideTurnList(guard, toolName, Long.valueOf(projectId)) != null) return null;
        guard.checkedPayer = prices.payer();
        if (!prices.spendsBalance(service, userId) || !always && prices.agreed(guard.checkedPayer, service)) return null;
        var quote = prices.lookUp();
        guard.checkedPayer = quote.payer();
        return quote.charges(service) ? quote : null;
    }

    /**
     * 对价格卡的回答。「继续」而付款账户还是看卡时那个：记下来，null = 可以往下走。
     * 账户或网站已经变了、认不出是谁：这张卡作废，不记也不调用，给现在的账户另出一张。
     * 远程的回答不在这里处理：不记同意，也不另出卡，由 {@link #replayPendingCall} 判。
     */
    private AskUserQuestion priceAgain(RunGuard guard, AgentInboxService.PendingCall pending, String message,
                                       String projectId, Long userId) {
        String service = pending == null ? null : com.checkba.service.platform.PaidServicePrices.serviceOfTool(pending.tool());
        PriceCard.Answer answer = service == null ? PriceCard.Answer.NOT_NOW : PriceCard.answer(message);
        if (answer == PriceCard.Answer.NOT_NOW || guard.remoteReadOnly) return null;
        com.checkba.service.platform.PaidServicePrices prices = this.paidServicePrices;
        if (prices == null) return null;
        String payer = pending.payer();
        if (answer == PriceCard.Answer.CONTINUE && com.checkba.service.platform.PaidServicePrices.known(payer) && payer.equals(prices.payer())) {
            prices.agree(payer, service);
            guard.checkedPayer = payer;
            return null;
        }
        return priceGate(guard, pending.tool(), pending.argsJson(), projectId, userId, answer == PriceCard.Answer.CONTINUE);
    }

    /**
     * 需要确认的工具，参数不合法时在闸前就拒（dev-board#2509 P1-1 / Slice 2 SF-5，失败即关）：不出卡、不分发，
     * 把校验说明作为失败结果交回模型改参数重发。返回 null = 照常过闸。
     */
    static String confirmationRefusal(String toolName, String argsJson, java.time.LocalDate today) {
        if (!com.checkba.service.assignment.AssignmentConfirmation.TOOL.equals(toolName)) return null;
        String problem = com.checkba.service.assignment.AssignmentConfirmation.refusalProblem(
                argsJson, null, today);
        return problem == null ? null : "Error: " + problem + LangText.of(" 交办没有建立。", " Nothing was set up.");
    }

    private com.checkba.service.assistant.AssignmentTargets.Target assignmentTarget(String argsJson, Long project, Long userId) {
        com.checkba.service.ai.tools.AssignmentTools tools = this.assignmentTools;
        return tools == null ? null : tools.target(argsJson, project, userId);
    }

    /** 日期清单与「没读的近期文件」只用在普通对话与助理对话：交办运行有自己的读取流程与草稿，Office / WPS 会话的范围是打开的那份文档。 */
    private boolean datesFromFiles(RunGuard guard, String conversationId) {
        return guard != null && !guard.assignmentRun && (clientCapabilities == null
                || clientCapabilities.capabilityOf(conversationId) != ClientCapabilityService.Capability.OFFICE);
    }

    /** 工具写给模型的话往哪里放；交办、Office / WPS 会话没有（日程旁的「明天」不能进草稿）。 */
    private java.util.function.Consumer<String> modelNoteOf(RunGuard guard, String conversationId) {
        if (guard == null) return null;
        guard.modelNote.setLength(0);
        return datesFromFiles(guard, conversationId) ? guard.modelNote::append : null;
    }

    /** 工具结果进模型消息栈的那一份：读文件的正文先去掉冒充系统说明的字样，再接 {@link #dateAppendix}；没有执行的步骤再接「真正写进了哪几处」（{@link TurnWrites#receipt}，过程卡里不出现）。 */
    private String modelCopy(RunGuard guard, String toolName, String argsJson, String result, String conversationId) {
        String appendix = dateAppendix(guard, toolName, argsJson, result, conversationId);
        String copy = (DateSources.reads(toolName) && datesFromFiles(guard, conversationId) ? DateSources.safeBody(result) : result) + appendix;
        return guard == null ? copy : guard.writes.receipt(copy);
    }

    /**
     * 工具结果进模型消息栈时多带的一段：工具自己写给模型的（ToolContext.modelNote），与读文件后的日期清单（{@link DateSources#appendix}）。只拼进给模型的那一条：
     * 过程卡、落库的执行日志、覆盖闸、打转检测拿的都是工具的原文。
     */
    private String dateAppendix(RunGuard guard, String toolName, String argsJson, String result, String conversationId) {
        if (!datesFromFiles(guard, conversationId)) return "";
        String note = guard.modelNote.toString();
        guard.modelNote.setLength(0);
        try {
            DateSources.noteText(conversationId, toolName, argsJson, result, guard.activeFileId, toolRegistry.runsPluginCode(toolName));
            java.time.LocalDate today = userClock.now().toLocalDate();
            Long fileId = DateSources.reads(toolName) ? assignmentReadFileId(argsJson) : null;
            boolean failed = false;
            String name = null;
            if (fileId != null) {
                FileReadLedger.Reads reads = FileReadLedger.chatReads(conversationId);
                failed = reads.failed().contains(fileId);
                // 只有真的去读过的才点名：范围外、不存在的文件没有记录
                com.checkba.model.entity.ProjectFile file = (failed || reads.read().contains(fileId)) && projectFileService != null
                        ? projectFileService.findFile(fileId).orElse(null) : null;
                if (file != null) name = com.checkba.service.ai.tools.ToolFileGuard.listedName(file);
            }
            guard.dateSources.noteToolResult(conversationId, toolName, fileId, name, result + note, today);
            String appendix = DateSources.reads(toolName) ? DateSources.appendix(result, failed, today) : note;
            if (!appendix.isEmpty()) log.debug("[DateFacts] conv={} tool={} {}", conversationId, toolName, LogSafe.chars(appendix));
            return appendix;
        } catch (RuntimeException e) {
            log.warn("[DateFacts] skipped for {} in {}: {}", toolName, conversationId, LogSafe.why(e));
            return note;
        }
    }

    /** 每次请求模型前重算（最后一次请求前也就一定有）：还有没读的近期文件就在栈尾贴一条。 */
    private void refreshDateFilesNote(RunGuard guard, java.util.List<dev.langchain4j.data.message.ChatMessage> messages, String conversationId) {
        dropDateFilesNote(guard, messages);
        if (!datesFromFiles(guard, conversationId)) return;
        String note = guard.dateSources.reminder(guard.userMessage + "\n" + String.join("\n", guard.steerInstructions), FileReadLedger.chat(conversationId));
        if (note == null) return;
        guard.dateFilesNote = dev.langchain4j.data.message.UserMessage.from(note);
        messages.add(guard.dateFilesNote);
    }

    private static void dropDateFilesNote(RunGuard guard, java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
        if (guard.dateFilesNote == null) return;
        messages.remove(guard.dateFilesNote);
        guard.dateFilesNote = null;
    }

    /** Messages before the first note that is only there for this request; the schedule note stays for the whole turn. */
    static int lastingMessages(RunGuard guard, java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
        for (int i = 0; i < messages.size(); i++) {
            var m = messages.get(i);
            if (m == guard.standingNote || m == guard.dateFilesNote) return i;
        }
        return messages.size();
    }

    private static void dropStandingSchedule(RunGuard guard, java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
        if (guard.standingSchedule == null) return;
        messages.remove(guard.standingSchedule);
        guard.standingSchedule = null;
    }

    /** 助理对话里跟在 {@link #standingRequestNote} 后面的一句：先定是哪个案件。 */
    static String assistantStandingRequestNote() {
        return LangText.of(
                "这里是助理对话：先确定是哪个案件，填进 matterId——你只负责一个案件就直接用它，有多个而律师没说清就先用 ask_user 问是哪个案件；"
                        + "案件已有的日期用 list_matter_tasks 查，不用 task_list。",
                " This is an assistant chat: first settle which matter it is for and put it in matterId - if you look after exactly one matter, use it; "
                        + "if there are several and the lawyer did not say which, ask with ask_user first. Look up existing matter dates with list_matter_tasks, "
                        + "not task_list.");
    }

    /** 带项目上下文的闸前校验：解析同项目 sourceTaskId 并核对目标日期不为空且不早于今天，杜绝残缺或必败确认卡。 */
    private String confirmationRefusal(RunGuard guard, String toolName, String argsJson, String projectId, Long userId) {
        // 助理对话名单以外的工具不出确认卡：确认了也不会执行
        String outsideAssistantList = guard == null || !guard.assistantChat && !guard.remoteReadOnly ? null
                : outsideTurnList(guard, toolName, Long.valueOf(projectId));
        if (outsideAssistantList != null) return outsideAssistantList;
        boolean officialImage = needsOfficialImageConsent(toolName, argsJson, projectId, userId);
        // Nobody is there to press the button in an assignment run
        if (officialImage && guard != null && guard.assignmentRun) {
            return "Error: " + OfficialImageConfirmation.nonInteractiveRefusal(ownAiRouting.activeProviderId());
        }
        if (officialImage) {
            try {
                officialImageArgs(guard, toolName, argsJson, projectId);
            } catch (IllegalArgumentException badFolder) {
                return "Error: " + badFolder.getMessage();
            }
        }
        // 没有权限做的事不先请人确认
        if (guard != null && (officialImage || toolRegistry.requiresConfirmation(toolName)) && projectId != null && projectId.strip().matches("\\d{1,18}")) {
            String refused = toolRegistry.accessRefusal(toolName, guard.conversationId, Long.valueOf(projectId.strip()), userId);
            if (refused != null) return refused;
        }
        if (!com.checkba.service.assignment.AssignmentConfirmation.TOOL.equals(toolName)) return null;
        Long project;
        try { project = projectId == null ? null : Long.valueOf(projectId.strip()); }
        catch (NumberFormatException notNumeric) { project = null; }
        com.checkba.service.assistant.AssignmentTargets.Target target = assignmentTarget(argsJson, project, userId);
        if (target != null && target.problem() != null) {
            return "Error: " + target.problem() + LangText.of(" 交办没有建立。", " Nothing was set up.");
        }
        final Long confirmProject = target != null ? target.projectId() : project;
        java.util.function.Function<Long, com.checkba.model.entity.ProjectTask> lookup =
                taskId -> assignmentProjectTasks == null || confirmProject == null ? null
                        : assignmentProjectTasks.findById(taskId)
                                .filter(t -> confirmProject.equals(t.getProjectId())).orElse(null);
        String problem = com.checkba.service.assignment.AssignmentConfirmation.refusalProblem(
                argsJson, lookup, userClock.now().toLocalDate());
        return problem == null ? null : "Error: " + problem + LangText.of(" 交办没有建立。", " Nothing was set up.");
    }

    /**
     * 交办提示（dev-board#2509 走查 W1）：话像交办、交办工具在场、普通 AGENT 模式时，只在第一轮
     * 贴在用户消息后面，只给模型看，不进历史。不是交办就让模型照常回答。
     */
    static String standingRequestNote() {
        return LangText.of(
                "[系统提示] 用户这句话可能是交办。凡是要你以后每当某事发生、按固定时间、或在开庭/截止等日期前若干天去做一件事的（例如每来新文件就出摘要或提修订建议、每周出一份进展、开庭前 7 天备好材料清单），就是交办，不是偏好；"
                        + "不要反问用户是交办还是偏好，弹出的确认卡就是给用户确认或取消的地方。若是按项目已有日期（如开庭、举证期限）提前触发，先用 task_list 查出日期与事项 ID 再调用 create_assignment；若要求用修订模式提修改建议，设 outputMode=\"PROPOSE_REVISION\"。"
                        + "是交办：先调用 create_assignment，调用之前不写任何文字——"
                        + "不复述要做什么，也不说「好的」「记下了」之类；弹出的确认卡就是这次的回复，要说的话等用户点了确认或取消之后再说。"
                        + "如果是交办、你这一轮却没有调用 create_assignment，回答最后必须用一句话说明：这次没有设成定时或自动重复，想设的话回一句“设成交办”并说明做什么、什么时候做。这一轮没有出确认卡、用户也没有点确认时，绝不能说已经设好。"
                        + "只有关于你怎么写、怎么称呼用户的习惯才是偏好，用 save_memory 保存。如果两者都不是，忽略这条提示，照常回答。",
                "[System note] The user's message may be a standing instruction. Anything you are asked to do from now on whenever an event happens, on a repeating schedule, or a set number of days before a date/deadline "
                        + "(for example summarise or propose tracked-change revisions for every new file, report every week, or prepare a checklist 7 days before a hearing) is a standing instruction, not a preference; do not ask the user which it is, "
                        + "because the confirmation card is where they confirm or cancel. If it references an existing matter date/deadline, check task_list first to get its date and task ID; if it asks for tracked-change revision suggestions, set outputMode=\"PROPOSE_REVISION\". "
                        + "If it is a standing instruction: call create_assignment first, with no text before the call - do not describe what you will do and do not "
                        + "write \"OK\", \"noted\" or \"I'll…\"; the confirmation card that appears is the reply, and anything you need to say "
                        + "comes after the user confirms or cancels. If it is one but you do not call create_assignment in this turn, end your answer with one plain sentence saying that "
                        + "nothing was set to repeat and that they can reply \"make it a standing instruction\" with what to do and when. "
                        + "Never tell the user it is set unless a confirmation card was produced in this turn and they confirmed it. "
                        + "Only a habit about how you write or address the user is a preference: save that with "
                        + "save_memory. If it is neither, ignore this note and answer normally.");
    }

    /**
     * 交办工具在场时，把「以后每当某事发生就去做」当成偏好存进记忆的 save_memory，回一句让模型改调 create_assignment（走查 W1）。
     * 只管 type=preference 或没写 type 的；事实、决定、结论、法条引用一概不拦。普通的工具回执，不藏任何东西。
     */
    static String standingMemoryRefusal(RunGuard guard, String toolName, String argsJson) {
        if (guard == null || !guard.assignmentOffered || !"save_memory".equals(toolName) || argsJson == null) return null;
        String text;
        try {
            cn.hutool.json.JSONObject args = cn.hutool.json.JSONUtil.parseObj(argsJson);
            String type = args.getStr("type", "");
            if (type != null && !type.isBlank() && !"preference".equalsIgnoreCase(type.strip())) return null;
            text = String.valueOf(args.getStr("key", "")) + "\n" + String.valueOf(args.getStr("value", ""));
        } catch (RuntimeException notJson) {
            return null;
        }
        if (!com.checkba.service.assignment.StandingRequest.matches(text)) return null;
        // 律师在 XML 协议下展开这一步也会看到这句（原生调用整步不显示）：不出现工具名、不像失败，模型也照样看得懂
        return LangText.of(
                "这是以后反复要做的事，不存为记忆；请改为设置交办（确认卡会弹出）。",
                "This is something to do again and again from now on, so it is not saved as a memory; "
                        + "set it up as a standing instruction instead (a confirmation card will appear).");
    }

    /**
     * 案件对话里，个人习惯由律师点头才记（dev-board#2816）：律师说了「以后都这样」的一轮，模型什么都不存，答完由程序来问；
     * 别的轮次，模型也不自己往个人记忆里写。团队与律所的规矩照旧。返回给模型的回执；不拦为 null。
     */
    static String keepRefusal(RunGuard guard, String toolName, String argsJson) {
        if (!("save_memory".equals(toolName) || "memory_write".equals(toolName) || "memory_edit".equals(toolName))) return null;
        String scope = "";
        String type = "";
        String path = "";
        try {
            cn.hutool.json.JSONObject args = cn.hutool.json.JSONUtil.parseObj(argsJson == null ? "{}" : argsJson);
            scope = args.getStr("scope", "").strip().toLowerCase(java.util.Locale.ROOT);
            type = args.getStr("type", "").strip().toLowerCase(java.util.Locale.ROOT);
            path = args.getStr("path", "").strip();
        } catch (Exception unreadable) {
            // 读不出来的参数交给工具自己报错
        }
        if (path.startsWith(com.checkba.service.ai.memory.document.MemoryDocumentService.KEPT)) {
            return LangText.of("没有存：这里只放律师点头记下的，由律师自己在记忆页改。", "Not saved: this place holds only what the lawyer confirmed, and the lawyer edits it on the memory page.");
        }
        if (guard == null || !guard.asksToKeep) return null;
        if ("team".equals(scope) || "firm".equals(scope)) return null;
        if (keepWanted(guard)) {
            return LangText.of("没有存，也不用存：你答完以后，软件会问律师要不要记。不要说已经记住。接着完成手上的事。",
                    "Not saved, and there is no need to: after your answer the app asks the lawyer whether to keep it. Do not say you remembered it. Carry on with the work.");
        }
        boolean personal = "user".equals(scope) || "global".equals(scope) || scope.isEmpty() && "preference".equals(type);
        return !personal ? null : LangText.of("没有存：个人习惯要律师说了以后都这样才记。不要说已经记住。接着完成手上的事。",
                "Not saved: a personal habit is kept only when the lawyer says it should be so from now on. Do not say you remembered it. Carry on with the work.");
    }

    /** 这一轮律师自己说了「以后都这样」。 */
    static boolean keepWanted(RunGuard guard) {
        return guard != null && guard.asksToKeep && !guard.localOnly && com.checkba.service.ai.keep.KeepRequest.in(keepSaid(guard));
    }

    /** 律师的原话：提问卡之前的那一句、这一轮的、中途插话的（重启后也在），续写时还有被打断的那一条。 */
    private static java.util.List<String> keepSaid(RunGuard guard) {
        java.util.List<String> said = new java.util.ArrayList<>(guard.opinionInstructions);
        if (guard.keepBefore != null) said.add(0, guard.keepBefore);
        return said;
    }

    private boolean asksToKeep(RunGuard guard, Long projectId) {
        return keepAsk != null && !guard.assistantChat && !guard.remoteReadOnly && !guard.assignmentRun && keepAsk.asksIn(projectId, guard.conversationId);
    }

    private void rememberKeptLines(RunGuard guard, Long projectId, Long userId) {
        guard.keptLines = java.util.List.of();
        guard.saidBefore = java.util.List.of();
        // 助理对话与交办运行都不套用：交办运行没有律师在场，写出来的字不能被悄悄改掉
        if (keepAsk == null || guard.assistantChat || guard.assignmentRun) return;
        try {
            java.util.List<String> lines = keepAsk.kept(userId, projectId);
            if (lines.isEmpty()) return;
            java.util.List<String> said = new java.util.ArrayList<>(messageService.listByConversationIdPage(guard.conversationId, null, 8).stream()
                    .filter(m -> "USER".equals(m.getRole())).map(com.checkba.model.entity.ProjectAiMessage::getContent).toList());
            java.util.Collections.reverse(said);
            guard.saidBefore = said;
            guard.keptLines = lines;
        } catch (RuntimeException e) {
            log.warn("[Kept] conv={} could not read what is kept: {}", guard.conversationId, e.toString());
        }
    }

    private com.checkba.service.ai.keep.KeepAskService keepAsk;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKeepAsk(com.checkba.service.ai.keep.KeepAskService keepAsk) {
        this.keepAsk = keepAsk;
    }

    /** 清掉这条消息没有回答的待确认调用；刚才那张卡被放弃时返回给律师看的一句回执，否则 null。 */
    private String abandonPendingCall(String conversationId, String projectId, Long userId, String message, String runId) {
        AgentInboxService.PendingCall abandoned = null;
        if (inboxService != null) {
            abandoned = inboxService.abandonPendingCalls(conversationId, Long.parseLong(projectId), userId, message, runId);
        } else {
            for (String key : java.util.List.copyOf(memoryPendingCalls.keySet())) {
                if (!key.startsWith(conversationId + "|") || AskUserQuestion.isAnswerMessage(message)
                        && message.contains("id=\"" + key.substring(conversationId.length() + 1) + "\"")) continue;
                abandoned = memoryPendingCalls.remove(key);
            }
        }
        if (abandoned == null) return null;
        if (com.checkba.service.assignment.AssignmentConfirmation.TOOL.equals(abandoned.tool())) {
            return com.checkba.service.ai.tools.AssignmentTools.cancellationSentence();
        }
        String name = displayNameOf(abandoned.tool());
        return LangText.of("已取消「" + name + "」，没有执行。", "Cancelled \"" + name + "\"; it was not run.");
    }

    /** 助理对话里以「记住：」开头的消息：程序照原字存，不经过模型；显示一步，并告诉模型存了什么。 */
    private void saveAskedMemory(RunGuard guard, java.util.List<dev.langchain4j.data.message.ChatMessage> messages, String message,
                                 String displayText, Long projectId, Long userId, StringBuilder executionLog) {
        if (!guard.assistantChat || guard.assignmentRun || guard.remoteReadOnly) return;
        String words = com.checkba.service.assistant.RememberForm.words(message);
        if (words.isEmpty()) return;
        String shown = com.checkba.service.assistant.RememberForm.words(displayText);   // 附件在这里是文件名，不是内部编号
        String stored;
        try {
            stored = assistantChatPolicy.remember(projectId, userId, shown.isEmpty() ? words : shown, guard.conversationId);
        } catch (RuntimeException e) {
            log.warn("Could not save a memory for {}: {}", guard.conversationId, LogSafe.why(e));
            return;
        }
        if (stored == null) return;
        guard.memorySaved = true;
        String step = String.format("<process name=\"%s\"><tool_code>assistant_remember()</tool_code></process>"
                        + "<tool_output status=\"SUCCESS\">%s</tool_output>\n", displayNameOf("assistant_remember").replace("\"", "'"),
                AgentTagProtocol.escape(LangText.of("已记住：", "Remembered: ") + stored));
        appendBoundedExecutionLog(executionLog, step);
        sendTextDelta(guard, step);
        messages.add(dev.langchain4j.data.message.UserMessage.from(LangText.of(
                "[系统提醒] 已按律师的要求存进记忆：「" + stored + "」。这条要保留。可以告诉律师已经记住这一句（照原话），再处理这条消息里的其他内容。",
                "[System reminder] Stored in memory, as the lawyer asked: \"" + stored + "\". It stays there. You may tell the lawyer this sentence was remembered (quote it as it is), then handle anything else in the message.")));
    }

    /** 助理对话、还没说过「没有存进记忆」；这一轮真建了日程或交办的，不说没存。 */
    private static boolean mayOweNotSaved(RunGuard guard) {
        return guard.assistantChat && !guard.assignmentRun && !guard.notSavedTold
                && !guard.toolsSucceeded.contains("task_create") && !guard.toolsSucceeded.contains("create_assignment");
    }

    /**
     * 律师这一轮的话，含引出问题卡的那几条：「帮我记一下……」先问了一句，答完卡的这一轮才收尾。
     * 已经用「记住：」存过的那几条不算，别的照算（先「记住：A」又「帮我记一下 B」，B 没存）。
     */
    private static java.util.List<String> askedThisTurn(RunGuard guard) {
        java.util.List<String> said = new java.util.ArrayList<>(guard.opinionInstructions);
        int own = guard.memorySaved ? said.size() : Math.max(0, said.size() - 1 - guard.steerInstructions.size());
        said.subList(0, own).removeIf(m -> !com.checkba.service.assistant.RememberForm.words(m).isEmpty());
        return said;
    }

    /**
     * 第一档（RememberForm.asks）：律师明说要记、又不是「记住：」，模型还没开口就知道这条不会存。先把那一句放在回答最前面，
     * 再告诉模型别说已经记下（dev-board#2791：放在末尾时，开头已经写了「已为您记下」）。可能是交办的不在这里说，收尾时再看。
     */
    private void leadWithNotSaved(RunGuard guard, java.util.List<dev.langchain4j.data.message.ChatMessage> messages) {
        if (guard.standingHinted || !mayOweNotSaved(guard)
                || askedThisTurn(guard).stream().noneMatch(com.checkba.service.assistant.RememberForm::asks)) return;
        guard.notSavedTold = true;
        guard.notSavedLead = com.checkba.service.assistant.RememberForm.notSaved() + "\n\n";
        sendTextDelta(guard, guard.notSavedLead);
        messages.add(dev.langchain4j.data.message.UserMessage.from(LangText.of(
                "[系统提醒] 律师要你记住的这件事没有存进你的助理记忆。程序已在回答最前面写明没有存、怎样才会存，不要重复。不要说已经记下、记住了、已存或以后会记得；直接回应这条消息的内容。"
                        + "律师本人的个人记忆与你的助理记忆是两处：个人记忆里若已有同样内容，可以如实说「个人记忆里已有这条」，不要用「已存」来回应这条请求。",
                "[System reminder] What the lawyer asked you to remember was not stored in your assistant memory. The app has already said so at the top of your reply, with how to have it stored; do not repeat that. "
                        + "Do not say you noted it, saved it or will remember it, or that it is already stored; just respond to the message itself. The lawyer's personal memory and your assistant memory are two different places: "
                        + "if the same content is in the personal memory, you may say truthfully that the personal memory already has it.")));
    }

    /** 第二档：拿不准是不是要它记，只看回答（含调用工具之前写的话）有没有自称已存。这一轮真存了别的，「已记住」说的就是那一条，不看。 */
    private static boolean owesNotSavedAtTheEnd(RunGuard guard, String content) {
        if (!mayOweNotSaved(guard)) return false;
        java.util.List<String> said = askedThisTurn(guard);
        if (guard.memorySaved) return said.stream().anyMatch(com.checkba.service.assistant.RememberForm::asks);
        return com.checkba.service.assistant.RememberForm.owesNotSaved(said, userVisibleText(content))
                || com.checkba.service.assistant.RememberForm.owesNotSaved(said, userVisibleText(guard.toolRoundText.toString()));
    }

    /** 左栏助理行的「正在做的那一步」。没有中文名字的工具不登记，免得把内部名字露给律师。 */
    private void noteRunStep(String conversationId, String toolName, String argsJson, RunGuard guard) {
        String label = displayNameOf(toolName);
        if (label == null || label.equals(toolName)) {
            agentRunStateService.beginStep(conversationId, null, null);
            return;
        }
        String file = null;
        try {
            com.checkba.model.entity.ProjectFile target = fileByIdArg(argsJson);
            file = target != null ? target.getName()
                    : guard != null && guard.activeFileId != null && actsOnActiveDocument(toolName) ? activeFileNameOrLookup(guard)
                    : extractArg(argsJson, "fileName");
        } catch (Exception e) {
            log.debug("取不到这一步碰的文件名，只写步骤: {}", LogSafe.why(e)); // 查名字失败绝不能挡住工具
        }
        agentRunStateService.beginStep(conversationId, label, file);
    }

    private String displayNameOf(String toolName) {
        String name = toolRegistry.resolve(toolName).map(ToolRegistry.RegisteredTool::displayName).orElse(toolName);
        return name == null || name.equals("工具执行") || name.equals("Tool execution") ? toolName : name;
    }

    /** 本轮用户消息若是对确认卡的回答，取走挂起的调用；不是（或已被取走）返回 null。 */
    private AgentInboxService.PendingCall takePendingCall(String conversationId, String projectId, Long userId, String message) {
        if (!AskUserQuestion.isAnswerMessage(message)) return null;
        if (inboxService != null) {
            return inboxService.takePendingCall(conversationId, Long.parseLong(projectId), userId, message);
        }
        String questionId = answeredQuestionId(message);
        return questionId == null ? null : memoryPendingCalls.remove(conversationId + "|" + questionId);
    }

    /**
     * 律师点了「用官方 AI 这一次」而还没给跨境同意：在签发许可之前就抛出同意请求（dev-board#2863）。
     * 卡片、冻结的参数和账户都留着，同意后同一个回答再发一次就从这里接着走；等待时间从第一次点算起，不顺延。
     * 不是这种回答、或这张卡已经不算数时什么都不做，由后面照常处理。
     */
    public void requireOfficialImageConsent(String conversationId, Long projectId, Long userId, String message, AgentMode mode) {
        String cardId = AskUserQuestion.isAnswerMessage(message) ? answeredQuestionId(message) : null;
        if (cardId == null || projectId == null || officialImagePermits == null) return;
        AgentInboxService.PendingCall pending = inboxService != null
                ? inboxService.peekPendingCall(conversationId, projectId, userId, message)
                : memoryPendingCalls.get(conversationId + "|" + cardId);
        if (pending == null || pending.ownAccount() == null || officialImageDeclined(pending, message, mode) != null
                || !officialImagePermits.cardWaiting(cardId, userId, conversationId, pending.ownAccount())) return;
        try {
            // Inside the official scope: outside it the check looks at the user's own account and passes
            com.checkba.service.ai.own.OfficialImagePermits.runAuthorizedOfficial(() -> chatModelFactory.requireImageConsent(userId));
        } catch (com.checkba.service.account.AccountException e) {
            if (CrossBorderConsentService.REASON.equals(e.getReason())) officialImagePermits.holdCardForConsent(cardId);
            throw e;
        }
    }

    private static String answeredQuestionId(String message) {
        var m = java.util.regex.Pattern.compile("^\\s*<ask_user_answer\\s+id=\"([^\"]+)\"").matcher(message == null ? "" : message);
        return m.find() ? m.group(1) : null;
    }

    /**
     * 处理对确认卡的回答：「执行」→ 以原参数执行一次并把结果交给模型；其他 → 告诉模型已取消。
     * 返回追加在消息栈末位的系统提醒，没有挂起调用时 null。
     */
    private String replayPendingCall(RunGuard guard, AgentInboxService.PendingCall pending, String message,
                                     String projectId, String conversationId, Long userId, String modelId,
                                     AgentMode agentMode, StringBuilder executionLog) {
        if (pending == null) return null;
        // 电脑上弹的确认卡在手机或网页上答了：不执行（dev-board#1918）
        String remote = remoteTurnRefusal(guard, pending.tool());
        if (remote != null) return "[系统提醒] 刚才等用户确认的操作没有执行。" + remote.replaceFirst("^Error: ", "");
        String name = toolRegistry.resolve(pending.tool()).map(ToolRegistry.RegisteredTool::displayName).orElse(pending.tool());
        if (name == null || name.equals("工具执行") || name.equals("Tool execution")) name = pending.tool();
        // An official-image card is recognised by the account kept with the call, not by the tool name alone
        boolean officialImage = pending.ownAccount() != null;
        if (officialImage) {
            String declined = officialImageDeclined(pending, message, agentMode);
            if (declined != null) return "[系统提醒] " + declined;
        }
        boolean paid = com.checkba.service.platform.PaidServicePrices.serviceOfTool(pending.tool()) != null;
        if (paid && PriceCard.answer(message) == PriceCard.Answer.NOT_NOW) {
            return "[系统提醒] 用户看过「" + name + "」的价格，选择先不用：没有调用，也没有扣费。"
                    + "这一轮不要再调用这项收费服务；用已有的材料继续，没法继续就如实说明。";
        }
        if (paid && guard.remoteReadOnly) {
            var prices = this.paidServicePrices;
            // 卡是给另一个账户看的：现在这个账户就算以前同意过也不算
            String unpaid = remotePriceRefusal(guard, pending.tool(), projectId, userId,
                    prices != null && !java.util.Objects.equals(pending.payer(), prices.payer()));
            if (unpaid != null) return "[系统提醒] 「" + name + "」没有调用，也没有扣费。" + unpaid.replaceFirst("^Error: ", "");
        }
        if (ScheduleConfirmation.TOOL.equals(pending.tool())) {
            return replaySchedule(guard, pending, name, DestructiveConfirmation.isApproval(message) && agentMode != AgentMode.ASK,
                    projectId, conversationId, userId, modelId, executionLog);
        }
        if (!officialImage && !paid && (!DestructiveConfirmation.isApproval(message) || agentMode == AgentMode.ASK)) {
            return "[系统提醒] " + DestructiveConfirmation.cancelledNote(name);
        }
        boolean assignmentCall = com.checkba.service.assignment.AssignmentConfirmation.TOOL.equals(pending.tool());
        boolean tableChanged = false;
        ToolRegistry.ToolResult r;
        try {
            // An approval is handed to the tool through shared state: any failure from here on must take it back
            if (assignmentCall) com.checkba.service.assignment.AssignmentConfirmation.approve(conversationId, pending.argsJson());
            if (officialImage) {
                try {
                    if (!approveOfficialImage(guard, pending, message, userId, Long.valueOf(projectId), conversationId)) {
                        return "[系统提醒] " + OfficialImageConfirmation.cardNoLongerValidNote();
                    }
                } catch (IllegalArgumentException folderGone) {
                    return "[系统提醒] " + OfficialImageConfirmation.cancelledNote() + " " + folderGone.getMessage();
                }
            }
            sendTextDelta(guard, String.format("<process name=\"%s\"><tool_code>%s(%s)</tool_code></process>",
                    name.replace("\"", "'"), pending.tool(),
                    AgentTagProtocol.escape(truncate(pending.argsJson(), 200))));
            // 重放发生在 runLoop 设当前会话之前：编辑器指令（恢复快照的 prepare/reload、doc_* 写入）按线程上的会话寻址，
            // 不先设就是「No active conversation」（dev-board#2531 真机复测：点「执行」后恢复仍失败）
            editorBridgeService.setCurrentConversationId(conversationId);
            // 等确认期间用户可能改了表格或换了光标所在的表：和出卡时不一样就不删（dev-board#3111）
            if (pending.tableSnapshot() != null) {
                tableChanged = !pending.tableSnapshot().equals(DestructiveConfirmation.tableSnapshot(pending.tool(),
                        pending.argsJson(), params -> readTableForCard(conversationId, pending.tool(), params)));
                // 核对要等编辑器回话，这中间用户点了停止就不再删
                if (guard.isCancelled()) return "[系统提醒] " + DestructiveConfirmation.cancelledNote(name);
            }
            // 交办按卡上写的模型建（dev-board#2817），不是回答确认的这一轮的
            r = tableChanged ? new ToolRegistry.ToolResult(DestructiveConfirmation.tableChanged(), null, false)
                    : dispatchTool(pending.tool(), pending.argsJson(),
                    Long.parseLong(projectId), conversationId, userId, pending.modelIdOr(modelId), guard);
        } finally {
            if (assignmentCall) com.checkba.service.assignment.AssignmentConfirmation.withdraw(conversationId);
            if (officialImage) OfficialImageConfirmation.withdrawReplay(conversationId);
        }
        String out = org.springframework.util.StringUtils.hasText(r.output()) ? r.output() : BLANK_TOOL_OUTPUT;
        String status = r.success() ? "SUCCESS" : "FAILURE";
        int limit = toolOutputDisplayLimit(pending.tool());
        sendTextDelta(guard, String.format("<tool_output status=\"%s\">%s</tool_output>", status,
                AgentTagProtocol.escape(truncate(out, limit))));
        appendBoundedExecutionLog(executionLog, String.format(
                "<process name=\"%s\"><tool_code>%s(%s)</tool_code><tool_output status=\"%s\">%s</tool_output></process>\n",
                name.replace("\"", "'"), pending.tool(), AgentTagProtocol.escape(truncate(pending.argsJson(), limit)),
                status, AgentTagProtocol.escape(truncate(out, limit))));
        if (tableChanged) return "[系统提醒] " + DestructiveConfirmation.tableChangedNote(pending.tool());
        String modelOut = guard.writes.receipt(paid ? out : truncate(out, 4000));
        if (paid) {
            return "[系统提醒] 用户看过价格并同意，已按原参数调用「" + name + "」（" + (r.success() ? "成功" : "失败")
                    + "）。结果：\n" + modelOut + "\n接着完成用户原来的要求；还需要时可以继续用这项服务，不必再问价格。";
        }
        return "[系统提醒] 用户已确认，已按原参数执行「" + name + "」（" + (r.success() ? "成功" : "失败")
                + "）。结果：\n" + modelOut + "\n据此向用户汇报，不要再次执行这个操作。";
    }

    /** What to tell the AI when the answer is not "use official AI once"; null = the user chose exactly that. */
    private String officialImageDeclined(AgentInboxService.PendingCall pending, String message, AgentMode agentMode) {
        OfficialImageConfirmation.Choice choice = OfficialImageConfirmation.parseAnswer(message,
                OfficialImageConfirmation.TOOL_PPTX_GENERATE.equals(pending.tool()));
        return switch (choice) {
            case SWITCH_ACCOUNT -> OfficialImageConfirmation.switchAccountNote();
            case SLIDE_BY_SLIDE -> OfficialImageConfirmation.slideBySlideNote();
            case INVALID -> OfficialImageConfirmation.cancelledNote();
            // The consent was given for the account on the card; after a switch it has to be asked again
            case USE_OFFICIAL_ONCE -> agentMode == AgentMode.ASK || officialImagePermits == null || ownAiRouting == null
                    ? OfficialImageConfirmation.cancelledNote()
                    : !ownAiRouting.active() || !pending.ownAccount().equals(ownAiRouting.activeProviderId())
                    ? OfficialImageConfirmation.cardNoLongerValidNote() : null;
        };
    }

    /** False when the run or the card ended first; under the guard so a stop either prevents the permit or revokes it. */
    private boolean approveOfficialImage(RunGuard guard, AgentInboxService.PendingCall pending, String answer, Long userId,
                                         Long projectId, String conversationId) {
        java.util.function.Supplier<String> issue;
        com.checkba.service.ai.own.OfficialImagePermits.Action action;
        if (OfficialImageConfirmation.TOOL_PPTX_GENERATE.equals(pending.tool())) {
            var deck = OfficialImageConfirmation.normalizeDeckArgs(pending.argsJson(), projectFileService, projectId,
                    guard.defaultOutputFolderId);
            action = com.checkba.service.ai.own.OfficialImagePermits.Action.DECK;
            issue = () -> OfficialImageConfirmation.issueDeckPermit(officialImagePermits, userId, projectId, conversationId,
                    pending.ownAccount(), deck);
        } else {
            var image = OfficialImageConfirmation.normalizeImageArgs(pending.argsJson());
            action = com.checkba.service.ai.own.OfficialImagePermits.Action.IMAGE;
            issue = () -> OfficialImageConfirmation.issueImagePermit(officialImagePermits, userId, projectId, conversationId,
                    pending.ownAccount(), image);
        }
        synchronized (guard) {
            return !guard.isCancelled() && officialImagePermits.approveCard(answeredQuestionId(answer), userId, conversationId,
                    pending.ownAccount(), action, issue);
        }
    }

    /** 过程卡里 ask_user 那一行的输出：给人看的一句话，不是工具回执。 */
    static String askUserProcessNote() {
        return LangText.of("已向你提问，等你回答后继续。", "Asked you a question; will continue after your answer.");
    }

    /**
     * 打转首次干预的提示语。必须作为独立消息挂在整栈末位——只写进 system prompt 的行为约束
     * 会被弱模型稳定无视（PR#209 真机实证）。
     */
    static String stuckInterventionMessage(String pattern) {
        if (EDITOR_BOOTING_STUCK_PATTERN.equals(pattern)) {
            return "[系统提醒] 编辑器已连续多次仍在启动、这一步一直没有执行。再等一等重试同一步；"
                    + "如果一直起不来，就停下来如实告诉用户「编辑器还没加载好」，请用户确认文档已经打开。"
                    + "不要改用新建文件、生成副本或其它通道去完成同一件事。";
        }
        return "[系统提醒] 你" + (pattern == null ? "在重复相同的操作序列" : pattern)
                + "，再这样下去无法推进任务。请换一种思路：改用其他工具、调整参数，"
                + "或先用读取类工具确认当前真实状态；如果任务其实已经完成，请直接输出最终总结。";
    }

    /**
     * 打转二次检出的熔断反馈：本次调用不执行，反馈作为工具结果回给模型。
     * 保留 Error 前缀——ToolResult.success() 与前端任务卡都按它判定失败。
     */
    static String stuckCircuitBreakFeedback(String pattern) {
        return "Error: 检测到你" + (pattern == null ? "在重复相同的操作序列" : pattern)
                + "，且系统已提醒过一次，本次调用已被拦截。"
                + "请不要原样重试：换一种方法（其他工具、调整参数或先读取文档确认状态）；"
                + "如果任务已无法继续，请输出 <final> 向用户说明目前进展和遇到的问题。";
    }

    /**
     * 故障转移候选：按配置顺序挑第一个「不是当前模型、没试过、且在白名单内」的模型。
     *
     * <p>必须在白名单内：非白名单模型会被 ChatModelFactory 静默回落到默认模型，切了等于没切。
     * 只换模型不换通道——通道由 ChatModelFactory.resolveProvider() 决定，与 modelId 无关，
     * 平台通道（AWD_CLOUD）永远拿平台密钥，不存在被切回 BYOK 花用户自己 key 的路径。
     */
    /** Failover candidates after a zero-data-retention refusal: only models that are themselves forced ZDR. */
    static List<String> zeroRetentionCandidates(List<String> candidates,
                                                java.util.function.Predicate<String> zdrForced) {
        if (candidates == null) return List.of();
        return candidates.stream().filter(c -> c != null && zdrForced.test(c.trim())).toList();
    }

    static String nextFailoverModel(List<String> candidates, String currentModel, Set<String> tried) {
        return nextFailoverModel(candidates, currentModel, tried, false, false);
    }

    static String nextFailoverModel(List<String> candidates, String currentModel, Set<String> tried,
                                    boolean regionAgnosticOnly) {
        return nextFailoverModel(candidates, currentModel, tried, regionAgnosticOnly, false);
    }

    /**
     * 同上，额外支持两维收窄。
     *
     * @param regionAgnosticOnly true 时只接受 Region.GLOBAL 的候选。地域拒绝（403 region）就必须这样：
     *                           境内网络下换一个同样是 INTERNATIONAL 的模型只会再撞一次 403。
     *                           收窄后可能一个候选都不剩——那就走终态处置，比白花几次请求诚实。
     * @param visionOnly         true 时只接受支持视觉输入的候选。消息栈里有图像内容块时必须这样：
     *                           故障转移只换 modelId 不换消息栈，切给读不了图的模型是一个必然的 400。
     */
    static String nextFailoverModel(List<String> candidates, String currentModel, Set<String> tried,
                                    boolean regionAgnosticOnly, boolean visionOnly) {
        if (candidates == null) {
            return null;
        }
        for (String candidate : candidates) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            String model = candidate.trim();
            if (model.equalsIgnoreCase(currentModel)) {
                continue;
            }
            if (tried != null && tried.contains(model.toLowerCase(java.util.Locale.ROOT))) {
                continue;
            }
            AllowedModels allowed = AllowedModels.fromId(model);
            if (allowed == null) {
                continue;
            }
            if (regionAgnosticOnly && allowed.getRegion() != AllowedModels.Region.GLOBAL) {
                continue;
            }
            if (visionOnly && !allowed.isVision()) {
                continue;
            }
            return model;
        }
        return null;
    }

    /**
     * 连续失败计数：失败累计到阈值时在工具结果后追加收敛提示，成功则清零。
     */
    private String appendFailureNudge(RunGuard guard, String result, boolean success) {
        return appendFailureNudge(guard, result, success, false);
    }

    /**
     * @param retryableWait 这次失败是「对方还没准备好」（编辑器仍在启动，dev-board#1017）：
     *                      这一步没执行、等一等重试同一步就对了，不计入连续失败，也不发收敛提示。
     *                      计入的话三次启动中就会触发提示，模型读成「换条路」，
     *                      转头用 write_docx / doc_start_stream 另建一份同名文档。
     */
    String appendFailureNudge(RunGuard guard, String result, boolean success, boolean retryableWait) {
        if (success) {
            guard.consecutiveFailures = 0;
            return result;
        }
        if (retryableWait) {
            return result;
        }
        // 远程一轮的拒绝已写明不可重试：下面那句「改正参数重试同一步」会把它说反
        if (com.checkba.service.mobile.RemoteTurnPolicy.isToolRefusal(result)) {
            return result;
        }
        // 结局未知（桥超时 / 插件部分写入未确认）不能诱导模型改正参数重试同一步（dev-board#471/#2279）
        if (outcomeUnknown(result)) {
            return result;
        }
        guard.consecutiveFailures++;
        if (guard.consecutiveFailures >= CONSECUTIVE_FAILURE_NUDGE) {
            // 措辞刻意不说「停止当前思路 / 换条路」：那句话曾被读成「改用新建文件去完成同一件事」，
            // 一轮下来项目里多出四份同名文档（dev-board#1017）。
            return result + String.format("\n\n(System Note: 已连续 %d 次工具执行失败。先读失败原因：" +
                    "参数错了就改正参数重试同一步；确认这一步做不到，就输出 <final> 如实向用户说明遇到的问题。" +
                    "不要为了绕开失败改用新建文件、生成副本等其它通道去完成同一件事，也不要原样盲目重试。)",
                    guard.consecutiveFailures);
        }
        return result;
    }

    /** 打转检出时若是编辑器一直起不来：给一句不诱导换路的提醒（见 {@link #stuckInterventionMessage}）。 */
    static final String EDITOR_BOOTING_STUCK_PATTERN = "__editor_booting__";

    // =================================================================================
    // Helper to notify frontend of file changes (Added/Modified)
    // =================================================================================
    private void notifyVerifiedFile(String conversationId, Long fileId, String changeType, Long projectId, RunGuard guard) {
        notifyVerifiedFile(conversationId, fileId, changeType, projectId, guard == null ? null : guard.fileChangeTurn);
    }

    private void notifyVerifiedFile(String conversationId, Long fileId, String changeType, Long projectId, FileChangeTurn turn) {
        var file = projectFileService.findFile(fileId).orElse(null);
        if (projectId == null || file == null || !projectId.equals(file.getProjectId())
                || Boolean.TRUE.equals(file.getIsDeleted()) || Boolean.TRUE.equals(file.getIsFolder())) return;
        notifyFileChange(conversationId, file.getName(), fileId, changeType, projectId, turn);
        sseEmitterService.send(conversationId, "client_action", "{\"action\":\"refresh_files\"}");
    }

    private void notifyFileChange(String conversationId, String fileName, Long fileId, String changeType, Long projectId, RunGuard guard) {
        FileChangeTurn turn = guard == null ? null : guard.fileChangeTurn;
        if (turn != null) turn.clientRequestId = guard.clientRequestId;
        notifyFileChange(conversationId, fileName, fileId, changeType, projectId, turn);
    }

    /** Caller holds the segment lock; failed writes remain available for the next save/duplicate receipt. */
    private void persistFileChanges(String conversationId, FileChangeTurn turn) {
        if (turn.assistantMessageId == null) return;
        var pending = turn.pending.iterator();
        while (pending.hasNext()) {
            var change = pending.next();
            try {
                conversationFileChangeService.saveFileChange(conversationId, change.getFileName(), change.getChangeType(),
                        change.getFileId(), change.getProjectId(), turn.assistantMessageId);
                pending.remove();
            } catch (Exception error) {
                log.warn("File result history could not be saved for message {}", turn.assistantMessageId, LogSafe.trace(error));
            }
        }
    }

    private void notifyFileChange(String conversationId, String fileName, Long fileId, String changeType, Long projectId, FileChangeTurn turn) {
        synchronized (turn != null ? turn : this) {
            if (turn != null && !turn.reported.add(changeType + ":" + (fileId == null ? fileName : fileId))) {
                persistFileChanges(conversationId, turn);
                return;
            }
            try {
                // Determine pure filename if path is given
                String name = fileName;
                if (name.contains("/") || name.contains("\\")) {
                    java.nio.file.Path p = java.nio.file.Paths.get(name);
                    name = p.getFileName().toString();
                }

                // Persist to database for history retrieval
                if (turn != null) {
                    var change = new com.checkba.model.entity.ConversationFileChange(conversationId, name, changeType);
                    change.setFileId(fileId);
                    change.setProjectId(projectId);
                    turn.pending.add(change);
                    persistFileChanges(conversationId, turn);
                } else {
                    conversationFileChangeService.saveFileChange(conversationId, name, changeType,
                            fileId, projectId, turn == null ? null : turn.assistantMessageId);
                }

                // Send SSE event to frontend. fileId（dev-board#852）：知道是哪份文件时带上，
                // 前端按 id 打开，不再靠文件名去猜；说不出来时为 null。只加字段，旧客户端不受影响。
                // 用 Jackson 序列化（与 skill_update 共用那个无状态 mapper）：手拼 JSON 遇到文件名里的反斜杠会坏。
                java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("fileName", name);
                payload.put("changeType", changeType);
                payload.put("fileId", fileId);
                payload.put("projectId", projectId);
                payload.put("conversationId", conversationId);
                payload.put("clientRequestId", turn == null ? null : turn.clientRequestId);
                payload.put("assistantMessageId", turn == null ? null : turn.assistantMessageId);
                sseEmitterService.send(conversationId, "file_change", SKILL_UPDATE_MAPPER.writeValueAsString(payload));


            } catch (Exception e) {
                log.warn("Failed to notify file change", LogSafe.trace(e));
            }
        }
    }


    // Simple naive JSON extractor for single String arg tools
    private String extractArg(String jsonArgs, String key) {
        if (jsonArgs == null) return "";
        // using hutool or jackson is better. 
        // e.g. {"fileId": "123"}
        try {
            cn.hutool.json.JSONObject obj = cn.hutool.json.JSONUtil.parseObj(jsonArgs);
            return obj.getStr(key);
        } catch (Exception e) {
            return jsonArgs; // fallback
        }
    }
    


    /**
     * Clean XML control tags from LLM output before saving to DB.
     * These tags are for streaming display only and should not be persisted.
     */
    private String cleanXmlTags(String content) {
        if (content == null) return "";
        
        // Remove markdown code block wrappers that LLM sometimes outputs
        // ```xml, ```html, ``` etc.
        String cleaned = content.replaceAll("^```(?:xml|html|markdown)?\\s*\\n?", "");
        cleaned = cleaned.replaceAll("\\n?```\\s*$", "");
        cleaned = cleaned.replaceAll("```(?:xml|html|markdown)?\\s*\\n", "");
        cleaned = cleaned.replaceAll("\\n```", "");
        
        // Remove bubble_type tags: <bubble_type mode="..." />
        cleaned = cleaned.replaceAll("<bubble_type[^>]*/?>", "");
        
        // Remove artifact tags but KEEP the content inside
        // <artifact type="...">content</artifact> -> content
        cleaned = cleaned.replaceAll("<artifact[^>]*>", "");
        cleaned = cleaned.replaceAll("</artifact>", "");
        
        // Remove task_update tags: <task_update id="..." status="..." />
        cleaned = cleaned.replaceAll("<task_update[^>]*/?>", "");
        
        // Remove tool_code, tool_use tags
        cleaned = cleaned.replaceAll("<tool_code[^>]*>[\\s\\S]*?</tool_code>", "");
        cleaned = cleaned.replaceAll("<tool_use[^>]*>[\\s\\S]*?</tool_use>", "");
        cleaned = cleaned.replaceAll("<tool_code[^>]*/?>", "");
        cleaned = cleaned.replaceAll("<tool_use[^>]*/?>", "");
        
        // Keep <final> tag content but remove the tags themselves
        // <final>content</final> -> content
        cleaned = cleaned.replaceAll("<final>", "");
        cleaned = cleaned.replaceAll("</final>", "");
        
        // Clean up multiple consecutive newlines
        cleaned = cleaned.replaceAll("\\n{3,}", "\n\n");
        
        return cleaned.trim();
    }

    private java.util.List<com.checkba.controller.ai.AiAgentController.ContextItem> convertFileIdsToContextItems(java.util.List<String> fileIds) {
        if (fileIds == null) return null;
        return fileIds.stream().map(id -> {
            com.checkba.controller.ai.AiAgentController.ContextItem item = new com.checkba.controller.ai.AiAgentController.ContextItem();
            item.setId(id);
            item.setIsDir(false);
            return item;
        }).collect(java.util.stream.Collectors.toList());
    }


}
