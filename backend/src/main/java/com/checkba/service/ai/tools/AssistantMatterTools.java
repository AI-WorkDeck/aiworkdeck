// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.UserAssistant;
import com.checkba.model.entity.UserAssistantMemory;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.assistant.AssistantChatPolicy;
import com.checkba.service.assistant.AssistantPrompt;
import com.checkba.service.assistant.AssistantService;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import com.checkba.service.task.ProjectTaskService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 助理对话专用的工具（dev-board#2588 S2）：看负责的案件（只读），记一条 / 忘一条。
 *
 * <p>规格一律 {@code offerToModel = false}：普通对话、交办运行、子 Agent、MCP 都看不到，只有编排器在助理对话里补上
 * （{@link #offeredIn}）。每次执行都重新核对：对话是本人助理的 ∧ 案件在它负责的范围内 ∧ 本人此刻能用这个案件。
 */
@Component
public class AssistantMatterTools implements AgentToolComponent {

    static final int PAGE = 200;

    private final AssistantChatPolicy policy;
    private final AssistantService assistants;
    private final ProjectFileRepository files;
    private final FileTools fileTools;
    private final ProjectTaskService tasks;
    private final ProjectAiMessageService messages;
    private final ClientCapabilityService capabilities;
    private final boolean localMode;
    /** 日程与今天的关系、文件哪一天进来的，按用户的今天算（桌面 = 电脑的时区）；手工构造（单测）时按大陆站。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.UserClock userClock = new com.checkba.service.UserClock(false, "cn");

    public AssistantMatterTools(AssistantChatPolicy policy, AssistantService assistants, ProjectFileRepository files,
                                FileTools fileTools, ProjectTaskService tasks, ProjectAiMessageService messages,
                                ClientCapabilityService capabilities,
                                @Value("${security.local-mode:false}") boolean localMode) {
        this.policy = policy;
        this.assistants = assistants;
        this.files = files;
        this.fileTools = fileTools;
        this.tasks = tasks;
        this.messages = messages;
        this.capabilities = capabilities;
        this.localMode = localMode;
    }

    @Override
    public boolean isAvailable() {
        return localMode;
    }

    /** 这次对话是不是桌面端的助理对话（工具下发与提示装配共用）；是则返回那个助理，否则 null。 */
    public UserAssistant offeredIn(Long projectId, Long userId, String conversationId) {
        if (!localMode) return null;
        if (conversationId != null) {
            ClientCapabilityService.Capability cap = capabilities.capabilityOf(conversationId);
            if (cap == ClientCapabilityService.Capability.OFFICE || cap == ClientCapabilityService.Capability.WEB) return null;
            if (ConversationIssuanceService.ASSIGNMENT_SCOPE.equals(messages.conversationScopeOf(conversationId))) return null;
        }
        return policy.assistantOf(projectId, userId).orElse(null);
    }

    @Tool("列出你负责的案件：案件 ID、名字、文件数、最近更新时间。看案件、设交办之前先用它拿到案件 ID。")
    @ToolMeta(displayName = "查看负责的案件", category = "assistant", access = ToolMeta.Access.READ, offerToModel = false)
    public String list_matters(Long projectId, String conversationId, Long userId) {
        UserAssistant a = offeredIn(projectId, userId, conversationId);
        if (a == null) return notHere();
        List<Project> matters = assistants.coveredMatters(a);
        if (matters.isEmpty()) return LangText.of("你还没有负责的案件。", "You don't look after any matter yet.");
        Map<Long, Long> counts = new HashMap<>();
        Map<Long, LocalDateTime> latest = new HashMap<>();
        for (Object[] row : files.countFilesByProjectIds(matters.stream().map(Project::getId).toList())) {
            counts.put((Long) row[0], ((Number) row[1]).longValue());
            latest.put((Long) row[0], later((LocalDateTime) row[2], (LocalDateTime) row[3]));
        }
        StringBuilder sb = new StringBuilder(LangText.of("负责的案件（共 " + matters.size() + " 个）：\n",
                "Matters you look after (" + matters.size() + "):\n"));
        for (Project p : matters.stream().limit(PAGE).toList()) {
            sb.append("- matterId=").append(p.getId()).append(LangText.of("，", ", ")).append(AssistantPrompt.oneLine(p.getName(), 200))
                    .append(LangText.of("，文件 " + counts.getOrDefault(p.getId(), 0L) + " 份", ", files: " + counts.getOrDefault(p.getId(), 0L)));
            if (p.getUpdatedAt() != null) sb.append(LangText.of("，更新于 ", ", updated ")).append(p.getUpdatedAt().toLocalDate());
            if (latest.get(p.getId()) != null) sb.append(LangText.of("，最近一份文件进来或更新于 ", ", latest file came in or updated ")).append(latest.get(p.getId()).toLocalDate());
            sb.append('\n');
        }
        if (matters.size() > PAGE) {
            sb.append(LangText.of("只列出前 " + PAGE + " 个。", "Only the first " + PAGE + " are listed."));
        }
        return sb.toString();
    }

    @Tool("列出一个负责的案件里的文件：文件 ID、路径、更新时间，每次最多 " + PAGE + " 份。要看内容再用 read_matter_file。"
            + "找近期的传票、通知、来函时用 newestFirst 或 recentDays。")
    @ToolMeta(displayName = "查看案件文件", category = "assistant", access = ToolMeta.Access.READ, offerToModel = false)
    public String list_matter_files(
            @P("案件 ID，来自 list_matters") Long matterId,
            @P(value = "可选。只列这个文件夹（项目相对路径，如 证据/原告）里的", required = false) String folder,
            @P(value = "可选。续页位置，用上次回执的 nextOffset", required = false) Integer offset,
            @P(value = "可选。只列最近这么多天新进或更新的，最近的在前", required = false) Integer recentDays,
            @P(value = "可选。true = 最近更新的在前", required = false) Boolean newestFirst,
            Long projectId, String conversationId, Long userId) {
        String refused = refuse(matterId, projectId, conversationId, userId);
        if (refused != null) return refused;
        List<ProjectFile> all = files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(matterId);
        Map<Long, ProjectFile> byId = new HashMap<>();
        all.forEach(f -> byId.put(f.getId(), f));
        String under = folder == null ? "" : folder.strip().replace('\\', '/').replaceAll("^/+|/+$", "");
        boolean recentOnly = recentDays != null && recentDays > 0;
        boolean byTime = recentOnly || Boolean.TRUE.equals(newestFirst);
        LocalDateTime since = recentOnly ? LocalDateTime.now().minusDays(recentDays) : null;
        // sortOrder 与时间都不唯一，加 ID 兜底，续页才稳定
        Comparator<ProjectFile> order = byTime
                ? Comparator.comparing(AssistantMatterTools::lastTouched, Comparator.nullsFirst(Comparator.<LocalDateTime>naturalOrder()))
                        .thenComparing(ProjectFile::getId).reversed()
                : Comparator.comparing(ProjectFile::getSortOrder, Comparator.nullsFirst(Integer::compareTo)).thenComparing(ProjectFile::getId);
        List<String> rows = all.stream()
                .sorted(order)
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !"folder".equalsIgnoreCase(f.getFileType()))
                .filter(f -> !SensitiveRecoveryKit.isRecoveryFile(f.getName()) && !SensitiveRecoveryKit.isRecoveryFile(f.getFilePath()))
                .map(f -> Map.entry(f, FileTools.relativeProjectPath(f, byId)))
                .filter(e -> !recentOnly || lastTouched(e.getKey()) != null && !lastTouched(e.getKey()).isBefore(since))
                .filter(e -> under.isEmpty() || e.getValue().toLowerCase(Locale.ROOT).startsWith(under.toLowerCase(Locale.ROOT) + "/"))
                .map(e -> "- fileId=" + e.getKey().getId() + LangText.of("，", ", ") + AssistantPrompt.oneLine(e.getValue(), 300)
                        + dated(e.getKey(), byTime) + "\n")
                .toList();
        int start = offset == null ? 0 : Math.max(0, offset);
        if (rows.isEmpty()) {
            if (!under.isEmpty() && all.stream().noneMatch(f -> isOrIsIn(f, byId, under))) {
                return "Error: " + LangText.of("这个案件里找不到文件夹〈" + AssistantPrompt.oneLine(under, 200) + "〉。去掉 folder 可以看整个案件的文件。",
                        "There is no folder “" + AssistantPrompt.oneLine(under, 200) + "” in this matter. Leave out folder to see the whole matter.");
            }
            if (recentOnly && !under.isEmpty()) {
                String in = AssistantPrompt.oneLine(under, 200);
                return LangText.of("在〈" + in + "〉里，最近 " + recentDays + " 天没有新进或更新的文件；只看了这个文件夹，去掉 folder 可以看整个案件的近期文件。",
                        "In “" + in + "”, no files came in or changed in the last " + recentDays
                                + " days. Only this folder was checked; leave out folder to see recent files in the whole matter.");
            }
            if (recentOnly) {
                return LangText.of("最近 " + recentDays + " 天没有新进或更新的文件；更早的没有列出，不带 recentDays 再列一次可以看到。",
                        "No files came in or changed in the last " + recentDays + " days. Older ones are not listed; call again without recentDays to see them.");
            }
            return (under.isEmpty() ? LangText.of("这个案件里还没有文件。", "This matter has no files yet.")
                    : LangText.of("这个文件夹里没有文件。", "There are no files in that folder."))
                    + MissingFileSchedule.note(matterId, userId, all, tasks, userClock.now().toLocalDate());
        }
        if (start >= rows.size()) {
            return "Error: " + LangText.of("已经列完，没有更多文件了。", "The list has ended; there are no more files.");
        }
        int end = Math.min(rows.size(), start + PAGE);
        StringBuilder sb = new StringBuilder(LangText.of("文件（共 " + rows.size() + " 份）：\n", "Files (" + rows.size() + "):\n"));
        rows.subList(start, end).forEach(sb::append);
        if (end < rows.size()) {
            sb.append(LangText.of("还有 " + (rows.size() - end) + " 份没有列出，", (rows.size() - end) + " more not listed, "))
                    .append("nextOffset=").append(end);
        }
        return sb.append(MissingFileSchedule.note(matterId, userId, all, tasks, userClock.now().toLocalDate())).toString();
    }

    /** 是不是这个文件夹，或在它里面。 */
    private static boolean isOrIsIn(ProjectFile f, Map<Long, ProjectFile> byId, String folder) {
        String path = FileTools.relativeProjectPath(f, byId).toLowerCase(Locale.ROOT), wanted = folder.toLowerCase(Locale.ROOT);
        return path.startsWith(wanted + "/") || Boolean.TRUE.equals(f.getIsFolder()) && path.equals(wanted);
    }

    /** 按时间列时写排序用的那个日期：模型靠它判断是不是最近进来的。 */
    private static String dated(ProjectFile f, boolean byTime) {
        LocalDateTime at = byTime ? lastTouched(f) : f.getUpdatedAt();
        return at == null ? "" : (byTime ? LangText.of("，进来或更新于 ", ", came in or updated ") : LangText.of("，更新于 ", ", updated ")) + at.toLocalDate();
    }

    /** 进来或更新的时间，取较晚的：导入的文件可能带着原来的更新时间。 */
    private static LocalDateTime lastTouched(ProjectFile f) {
        return later(f.getCreatedAt(), f.getUpdatedAt());
    }

    private static LocalDateTime later(LocalDateTime created, LocalDateTime updated) {
        return created == null || updated != null && updated.isAfter(created) ? updated : created;
    }

    @Tool("读一个负责的案件里某份文件的正文（Word、Excel、PowerPoint、PDF、纯文本、图片）。只读。文件太长时按回执里的位置用 offset 续读。")
    @ToolMeta(displayName = "读取案件文件", category = "assistant", access = ToolMeta.Access.READ, offerToModel = false)
    public String read_matter_file(
            @P("案件 ID，来自 list_matters") Long matterId,
            @P("文件 ID，来自 list_matter_files") Long fileId,
            @P(value = "可选。续读的起始位置（0 起），用上次回执里的 offset", required = false) Integer offset,
            Long projectId, String conversationId, Long userId) {
        String refused = refuse(matterId, projectId, conversationId, userId);
        if (refused != null) return refused;
        ProjectFile f = fileId == null ? null : files.findById(fileId).orElse(null);
        if (f == null || Boolean.TRUE.equals(f.getIsDeleted()) || !matterId.equals(f.getProjectId())) {
            return "Error: " + LangText.of("这个案件里没有这份文件。", "There is no such file in this matter.");
        }
        // 与手动对话同一个入口：权限（ToolFileGuard）、脱敏恢复包、扫描件识别设置、长度上限都在里面。
        // 不切换上下文项目，也就没有要还原的东西
        return fileTools.extract_file_text(fileId, offset, null);
    }

    @Tool("列出一个负责的案件的日程与任务：事项 ID、标题、日期、状态。")
    @ToolMeta(displayName = "查看案件日程", category = "assistant", access = ToolMeta.Access.READ, offerToModel = false)
    public String list_matter_tasks(
            @P("案件 ID，来自 list_matters") Long matterId,
            Long projectId, String conversationId, Long userId) {
        String refused = refuse(matterId, projectId, conversationId, userId);
        if (refused != null) return refused;
        List<Map<String, Object>> rows = tasks.listByProjectFor(userId, matterId, null, null, null);
        TaskTools.noteRelations(rows, userClock.now().toLocalDate());
        // refuse() 已核对本人能用这个案件（可读且不是客户），不必逐份再过滤
        String recent = RecentFiles.orNone(matterId, () -> RecentFiles.note(matterId, files, f -> true,
                LangText.of("用 list_matter_files（recentDays=" + RecentFiles.DAYS + "）可以看到", "list_matter_files (recentDays=" + RecentFiles.DAYS + ") shows them"), LocalDateTime.now(), userClock.zone()));
        if (rows.isEmpty()) return LangText.of("这个案件的日程里没有登记日期或任务。", "Nothing is on this matter's schedule.") + recent;
        StringBuilder sb = new StringBuilder(LangText.of("日程与任务（共 " + rows.size() + " 项）：\n", "Dates and tasks (" + rows.size() + "):\n"));
        // 最近的日期最要紧：超出上限时留靠后的
        for (Map<String, Object> t : rows.subList(Math.max(0, rows.size() - PAGE), rows.size())) {
            sb.append("- id=").append(t.get("id")).append(" | ").append(AssistantPrompt.oneLine(String.valueOf(t.get("title")), 200))
                    .append(" | ").append(TaskTools.weekdayDate(t.get("dueDate")));
            if (t.get("dueTime") != null) sb.append(' ').append(t.get("dueTime"));
            sb.append(" | ").append("DONE".equals(t.get("status")) ? LangText.of("已完成", "done") : LangText.of("未完成", "open")).append('\n');
        }
        if (rows.size() > PAGE) {
            sb.append(LangText.of("只列出日期最靠后的 " + PAGE + " 项，更早的 " + (rows.size() - PAGE) + " 项没有列出。",
                    "Only the " + PAGE + " with the latest dates are listed; " + (rows.size() - PAGE) + " earlier ones are not."));
        }
        return sb.append(recent).toString();
    }

    @Tool("记住一件事，以后每次对话和交办都会带上：关于律师本人、他的偏好、办案习惯或某个案件的办法。一次一件，一句话，用律师的原话或贴近原话，不改写成第三人称，500 字以内。"
            + "只在律师要你记住、或明确说了以后都这样时用。要你以后每当某事发生或按固定时间去做一件事的，是交办，用 create_assignment。")
    @ToolMeta(displayName = "记一条", category = "assistant", access = ToolMeta.Access.WRITE, offerToModel = false)
    public String assistant_remember(@P("要记住的事，尽量照律师的原话，如律师说「我习惯先看结论再看依据」就写「我习惯先看结论再看依据」") String text, Long projectId, String conversationId, Long userId) {
        UserAssistant a = offeredIn(projectId, userId, conversationId);
        if (a == null) return notHere();
        try {
            UserAssistantMemory m = assistants.remember(userId, a.getId(), text, conversationId);
            return LangText.of("已记住：", "Remembered: ") + m.getText();
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        }
    }

    @Tool("忘掉记住的一件事。memoryId 与 text 给一个：memoryId 是记忆列表里的 ID；text 是那条记忆的原文或其中一段。")
    @ToolMeta(displayName = "忘掉一条", category = "assistant", access = ToolMeta.Access.WRITE, offerToModel = false)
    public String assistant_forget(
            @P(value = "记忆 ID", required = false) Long memoryId,
            @P(value = "那条记忆的原文或其中一段", required = false) String text,
            Long projectId, String conversationId, Long userId) {
        UserAssistant a = offeredIn(projectId, userId, conversationId);
        if (a == null) return notHere();
        String wanted = text == null ? "" : text.strip();
        List<UserAssistantMemory> own = assistants.memories(a.getId());
        List<UserAssistantMemory> hits = own.stream()
                .filter(m -> memoryId != null ? memoryId.equals(m.getId()) : !wanted.isEmpty() && m.getText().equals(wanted)).toList();
        if (hits.isEmpty() && memoryId == null && !wanted.isEmpty()) {
            hits = own.stream().filter(m -> m.getText().contains(wanted)).toList();
        }
        if (hits.isEmpty()) return "Error: " + LangText.of("没有找到这条记忆。", "That memory was not found.");
        if (hits.size() > 1) {
            StringBuilder sb = new StringBuilder("Error: ").append(LangText.of("有几条都对得上，请说明是哪一条：\n",
                    "Several memories match; say which one:\n"));
            hits.stream().limit(10).forEach(m -> sb.append("- ID ").append(m.getId()).append(": ")
                    .append(AssistantPrompt.oneLine(m.getText(), 120)).append('\n'));
            return sb.toString();
        }
        assistants.deleteMemory(userId, a.getId(), hits.get(0).getId());
        return LangText.of("已忘掉：", "Forgotten: ") + hits.get(0).getText();
    }

    /** 不能看这个案件时的一句话；能看为 null。范围外、没权限、不存在说同一句，不透露是哪一种。 */
    private String refuse(Long matterId, Long projectId, String conversationId, Long userId) {
        UserAssistant a = offeredIn(projectId, userId, conversationId);
        if (a == null) return notHere();
        return assistants.covers(a, matterId) ? null
                : "Error: " + LangText.of("这个案件不在你负责的范围里，看不了。", "You don't look after that matter, so you can't open it.");
    }

    private static String notHere() {
        return "Error: " + LangText.of("只有在助理对话里才能这样做。", "This is only available in an assistant's own chat.");
    }
}
