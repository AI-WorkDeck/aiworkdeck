// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.ProjectTask;
import com.checkba.service.LangText;
import com.checkba.service.ai.ScheduleConfirmation;
import com.checkba.service.task.ProjectTaskService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * 项目级日程任务工具（dev-board #53，日历/任务系统 AI 接线，
 * spec：docs/superpowers/specs/2026-08-20-calendar-view-design.md）。
 *
 * 术语边界：本工具管理的是项目级「任务/日程」——截止日、开庭日这类跨对话持续存在、
 * 用户在日历页也看得到的里程碑；不要与 todo_write 管理的 AI 单次工作「进度」步骤条
 * 混淆——那是本轮工作结束即失效的临时清单，不落 project_task 表。
 *
 * projectId/userId 由 ToolRegistry 按服务端上下文强制注入（SERVER_CONTEXT_PARAMS），
 * LLM 传入的同名值会被忽略，防止跨项目越权。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class TaskTools implements AgentToolComponent {

    private final ProjectTaskService projectTaskService;

    /** 列近期文件用（recentFileRows 与 fileAccess 缺一不附）；手工构造（单测）时没有。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.repository.ProjectFileRepository recentFileRows;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.ai.ClientCapabilityService clientCapabilities;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.ProjectFileAccessService fileAccess;
    /** 日程与今天的关系、文件哪一天进来的，按用户的今天算。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.UserClock userClock = new com.checkba.service.UserClock(false, "cn");

    @Tool("为当前项目创建一条事项（截止日、开庭、会议、待办等），创建后出现在项目日程与事项列表中供用户跟踪，并标记为 AI 建议。" +
          "type 取值：DEADLINE=截止日（默认，如举证期限、上诉期、提交材料截止）、HEARING=开庭、MEETING=会议/约谈、TODO=待办、OTHER=其他。" +
          DATE_RULE +
          "用户只是问日期时直接回答，不要创建事项。" +
          "不要用于规划 AI 自己本轮工作的步骤——那用 todo_write，两者不要混用。")
    @ToolMeta(displayName = "创建日程任务", category = "task")
    public String task_create(
            @P("事项标题，简洁描述这是什么事项") String title,
            @P("日期，ISO 格式 yyyy-MM-dd（截止日/开庭日/会议日）") String dueDate,
            @P(value = "具体时刻，HH:mm 24小时制（如开庭 09:30）；不填表示全天事项", required = false) String dueTime,
            @P(value = "关联的单个项目内文件ID（旧参数，可选）；多个文件请用 fileIds", required = false) Long fileId,
            @P(value = "事项类型：DEADLINE 截止日（默认）/ HEARING 开庭 / MEETING 会议 / TODO 待办 / OTHER 其他", required = false) String type,
            @P(value = "备注纯文本（可选），如案号、法庭、需准备的材料", required = false) String notes,
            @P(value = "优先级：NORMAL 普通（默认）/ HIGH 重要", required = false) String priority,
            @P(value = "关联的项目内文件ID，多个用英文逗号分隔（如 12,15），须来自 doc_list_project_files 等工具返回的 fileId", required = false) String fileIds,
            @P(value = "负责人用户ID（可选），必须是本项目成员", required = false) Long assigneeId,
            @P(value = "提前多少分钟提醒（可选）：0=准时，60=提前1小时，1440=提前1天；不填表示不提醒", required = false) Integer remindBefore,
            @P("用户原话里对项目的称呼，原样照抄，不要自己改写成全称；用户没提项目时填当前项目名") String project,
            @P(DATE_BASIS_P) String dateBasis,
            @P(DATE_SOURCE_P) String dateSource,
            Long projectId,
            Long userId,
            String conversationId
    ) {
        final Long contextProjectId = projectId;
        log.info("Tool: task_create title='{}' dueDate={} dueTime={} type={} fileId={} fileIds={} project={}",
                LogSafe.chars(title), LogSafe.date(dueDate), LogSafe.date(dueTime), LogSafe.choice(type), fileId, LogSafe.chars(fileIds), LogSafe.chars(project));

        if (userId == null) {
            return "错误：无法获取当前用户身份，任务未创建。";
        }
        if (project == null || project.isBlank()) {
            return "错误：缺少 project，任务未创建。请原样填写用户对项目的称呼（用户没提项目时填当前项目名）；不确定是哪个项目就先 ask_user。";
        }
        String requestedName = project.trim();
        com.checkba.model.entity.Project target;
        // 确认卡上已经写明的案件，或交办运行所属的案件：不看模型填的名字，只核对此刻还能不能写
        Long confirmedProject = ScheduleConfirmation.confirmedProject();
        Long fixedProject = confirmedProject != null ? confirmedProject : inAssignmentRun() ? projectId : null;
        if (fixedProject != null) {
            target = projectTaskService.writableProject(userId, fixedProject);
            if (target == null) {
                return LangText.of("错误：你现在不能在这个项目里建事项，任务未创建。",
                        "Error: you cannot add items in this project now. Nothing was created.");
            }
        } else {
            List<com.checkba.model.entity.Project> matches = resolveWithFallback(userId, requestedName, true);
            if (matches.isEmpty()) {
                return notFound(userId, requestedName, "且你有写权限", "任务未创建");
            }
            if (matches.size() > 1) {
                return ambiguous(requestedName, matches, "任务未创建");
            }
            target = matches.get(0);
            String conflict = mentionConflict(userId, target, "任务未创建");
            if (conflict != null) return conflict;
        }
        projectId = target.getId();
        log.info("Tool: task_create resolved project={} ({}) from name '{}', context project={}",
                projectId, LogSafe.chars(target.getName()), LogSafe.chars(requestedName), contextProjectId);
        LocalDate parsedDueDate = parseDate(dueDate);
        if (parsedDueDate == null) {
            return "错误：dueDate 缺失或格式不合法，须为 ISO 日期 yyyy-MM-dd。";
        }
        String basisError = dateBasisError(parsedDueDate, dateBasis, dateSource, title, notes, conversationId, "事项未创建");
        if (basisError != null) return basisError;
        LocalTime parsedDueTime = null;
        if (dueTime != null && !dueTime.isBlank()) {
            parsedDueTime = parseTime(dueTime);
            if (parsedDueTime == null) {
                return "错误：dueTime 格式不合法，须为 HH:mm（24小时制）。";
            }
        }
        List<Long> parsedFileIds = new ArrayList<>();
        if (fileId != null) {
            parsedFileIds.add(fileId);
        }
        if (fileIds != null && !fileIds.isBlank()) {
            for (String part : fileIds.split("[,，\\s]+")) {
                if (part.isBlank()) continue;
                try {
                    parsedFileIds.add(Long.parseLong(part.trim()));
                } catch (NumberFormatException e) {
                    return "错误：fileIds 格式不合法，须为逗号分隔的数字文件ID，如 12,15。";
                }
            }
        }

        try {
            ProjectTaskService.TaskDraft draft = new ProjectTaskService.TaskDraft(
                    title, parsedDueDate, parsedDueTime, type, priority, notes, assigneeId, remindBefore,
                    parsedFileIds.isEmpty() ? null : parsedFileIds);
            // 用户没要求记日程：只核对，条目交给确认卡，不写库（dev-board#2895）
            if (ScheduleConfirmation.proposing()) {
                projectTaskService.checkDraft(projectId, draft);
                ScheduleConfirmation.collect(new ScheduleConfirmation.Entry(title, parsedDueDate, parsedDueTime, notes,
                        projectId, target.getName(), "COMPUTED".equalsIgnoreCase(dateBasis.trim())
                                && ComputedDeadlines.wasComputed(conversationId, parsedDueDate)));
                return LangText.of("等待用户确认，还没有创建。", "Waiting for the user to confirm; nothing was created yet.");
            }
            ProjectTask task = projectTaskService.createAiTask(projectId, draft, userId);
            StringBuilder sb = new StringBuilder(LangText.of("已在项目「" + target.getName() + "」创建", "Created in project \"" + target.getName() + "\": "))
                    .append(typeLabel(task.getType())).append("事项：");
            sb.append(task.getTitle()).append("（id=").append(task.getId())
                    .append("，日期 ").append(weekdayDate(task.getDueDate()));
            if (task.getDueTime() != null) {
                sb.append(' ').append(task.getDueTime());
            }
            sb.append("）。");
            if (!requestedName.equalsIgnoreCase(target.getName() == null ? "" : target.getName().trim())) {
                sb.append(LangText.of("（按「" + requestedName + "」匹配到「" + target.getName() + "」；如不是这个项目请告诉我）",
                        " (matched \"" + target.getName() + "\" from \"" + requestedName + "\"; tell me if that is the wrong project)"));
            }
            return sb.toString();
        } catch (IllegalArgumentException e) {
            return "错误：" + e.getMessage();
        } catch (Exception e) {
            log.warn("task_create failed", e);
            return "错误：创建任务失败，" + e.getMessage();
        }
    }

    @Tool("修改当前项目里已有的一条事项：改日期/时刻（如“把开庭改到下周三”）、改标题、改类型/备注/优先级，或标记完成（status=DONE）/重新打开（status=OPEN）。" +
          "taskId 从 task_list 的输出里取（每行的 id=）。只传要改的字段，没传的保持不变。" +
          "改日期规则同 task_create。" +
          "这是项目日程里的事项，不是 todo_write 的本轮进度步骤，两者不要混用。")
    @ToolMeta(displayName = "修改日程任务", category = "task")
    public String task_update(
            @P("要修改的事项ID，来自 task_list 输出的 id=") Long taskId,
            @P(value = "新标题（可选）", required = false) String title,
            @P(value = "新日期，ISO 格式 yyyy-MM-dd（可选）", required = false) String dueDate,
            @P(value = "新时刻，HH:mm 24小时制（可选）", required = false) String dueTime,
            @P(value = "状态：OPEN 未完成 / DONE 已完成（可选）", required = false) String status,
            @P(value = "类型：DEADLINE 截止日 / HEARING 开庭 / MEETING 会议 / TODO 待办 / OTHER 其他（可选）", required = false) String type,
            @P(value = "新备注（可选，整体替换原备注）", required = false) String notes,
            @P(value = "优先级：NORMAL 普通 / HIGH 重要（可选）", required = false) String priority,
            @P(value = "改日期时必填，" + DATE_BASIS_P, required = false) String dateBasis,
            @P(value = "改日期时必填，" + DATE_SOURCE_P, required = false) String dateSource,
            Long projectId,
            String conversationId
    ) {
        log.info("Tool: task_update taskId={} project={}", taskId, projectId);

        if (projectId == null) {
            return "错误：无法获取当前项目ID，请在项目上下文中使用此工具。";
        }
        if (taskId == null) {
            return "错误：缺少 taskId，请先用 task_list 查到事项的 id。";
        }
        Map<String, Object> updates = new HashMap<>();
        if (title != null && !title.isBlank()) updates.put("title", title);
        if (dueDate != null && !dueDate.isBlank()) {
            LocalDate parsed = parseDate(dueDate);
            if (parsed == null) {
                return "错误：dueDate 格式不合法，须为 ISO 日期 yyyy-MM-dd。";
            }
            String basisError = dateBasisError(parsed, dateBasis, dateSource, title, notes, conversationId, "事项未修改");
            if (basisError != null) return basisError;
            updates.put("dueDate", dueDate.trim());
        } else if (placeholderWord(title, notes) != null) {
            return placeholderError(placeholderWord(title, notes), "事项未修改");
        }
        if (dueTime != null && !dueTime.isBlank()) {
            if (parseTime(dueTime) == null) {
                return "错误：dueTime 格式不合法，须为 HH:mm（24小时制）。";
            }
            updates.put("dueTime", dueTime.trim());
        }
        if (status != null && !status.isBlank()) updates.put("status", status.trim());
        if (type != null && !type.isBlank()) updates.put("type", type.trim());
        if (notes != null && !notes.isBlank()) updates.put("notes", notes);
        if (priority != null && !priority.isBlank()) updates.put("priority", priority.trim());
        if (updates.isEmpty()) {
            return "错误：没有要修改的字段，请至少传一个要改的值。";
        }

        try {
            // 归属校验：事项必须属于当前项目（projectId 由服务端上下文注入），防止跨项目改别人的事项
            ProjectTask existing;
            try {
                existing = projectTaskService.getTask(taskId);
            } catch (IllegalArgumentException missing) {
                existing = null; // 与别的项目里的同一句
            }
            if (existing == null || !projectId.equals(existing.getProjectId())) {
                return "错误：任务不存在，或不属于当前项目，无法修改。";
            }
            ProjectTask t = projectTaskService.updateTask(taskId, updates);
            StringBuilder sb = new StringBuilder("已更新事项：");
            sb.append(t.getTitle()).append("（id=").append(t.getId())
                    .append("，").append(typeLabel(t.getType()))
                    .append("，日期 ").append(weekdayDate(t.getDueDate()));
            if (t.getDueTime() != null) {
                sb.append(' ').append(t.getDueTime());
            }
            sb.append("，").append("DONE".equals(t.getStatus()) ? "已完成" : "未完成").append("）。");
            return sb.toString();
        } catch (IllegalArgumentException e) {
            return "错误：" + e.getMessage();
        } catch (Exception e) {
            log.warn("task_update failed", e);
            return "错误：修改事项失败，" + e.getMessage();
        }
    }

    @Tool("查询期限、截止、开庭、提醒等日程事项（默认全部项目）。可选按日期区间过滤（截止日、开庭、会议、待办），每行带项目名——" +
          "律师说“我这周有哪些截止事项”指的是名下所有案件；只有用户点名某个项目时才填 project 收窄到该项目。" +
          "不填 project 时先列「当前项目」（本会话所在项目）再列「其他项目」；用户说“这个项目”指当前项目。" +
          "每行含事项 id、项目、类型、标题、时间（含星期）、状态、负责人与关联文件。" +
          "用于回答“有哪些截止日”“下周有什么安排”“这个项目的任务清单”类问题，也用于给 task_update 找 taskId。")
    @ToolMeta(displayName = "查询日程任务", category = "task")
    public String task_list(
            @P(value = "起始日期（含），ISO 格式 yyyy-MM-dd；不填表示不限起始", required = false) String from,
            @P(value = "结束日期（含），ISO 格式 yyyy-MM-dd；不填表示不限结束", required = false) String to,
            @P(value = "用户原话里对项目的称呼，原样照抄，不要自己改写成全称；仅当用户点名某个项目时填写，不填=全部项目", required = false) String project,
            Long projectId,
            Long userId
    ) {
        log.info("Tool: task_list project='{}' context={} from={} to={}", LogSafe.chars(project), projectId, LogSafe.date(from), LogSafe.date(to));

        if (userId == null) {
            return "错误：无法获取当前用户身份，请在登录状态下使用此工具。";
        }
        LocalDate fromDate = null;
        if (from != null && !from.isBlank()) {
            fromDate = parseDate(from);
            if (fromDate == null) {
                return "错误：from 格式不合法，须为 ISO 日期 yyyy-MM-dd。";
            }
        }
        LocalDate toDate = null;
        if (to != null && !to.isBlank()) {
            toDate = parseDate(to);
            if (toDate == null) {
                return "错误：to 格式不合法，须为 ISO 日期 yyyy-MM-dd。";
            }
        }

        if (inAssignmentRun()) return matterSchedule(projectId, userId, fromDate, toDate);

        boolean crossProject = project == null || project.isBlank();
        com.checkba.model.entity.Project narrowed = null;
        if (!crossProject) {
            List<com.checkba.model.entity.Project> matches = resolveWithFallback(userId, project.trim(), false);
            if (matches.isEmpty()) {
                return notFound(userId, project.trim(), "", "未查询；去掉 project 可查全部项目");
            }
            if (matches.size() > 1) {
                return ambiguous(project.trim(), matches, "未查询");
            }
            narrowed = matches.get(0);
            String conflict = mentionConflict(userId, narrowed, "未查询");
            if (conflict != null) return conflict;
        }
        List<Map<String, Object>> tasks = crossProject
                ? projectTaskService.listForUser(userId, fromDate, toDate)
                : projectTaskService.listByProjectFor(userId, narrowed.getId(), fromDate, toDate, null);
        if (tasks.isEmpty()) {
            // 空列表必须给明确文案，不能返回空字符串——空白工具输出会掀翻整轮对话
            // （ToolExecutionResultMessage.ensureNotBlank，见 .claude/agents/ai-chat.md 已知地雷）。
            return (crossProject ? "你可访问的项目在该区间内暂无日程任务。"
                    : "项目「" + narrowed.getName() + "」在该区间内暂无日程任务。") + recentFiles(narrowed, projectId, userId);
        }
        final String narrowedName = narrowed == null ? null : narrowed.getName();

        noteRelations(tasks, userClock.now().toLocalDate());
        StringBuilder sb = new StringBuilder("共 ").append(tasks.size()).append(" 项日程任务：\n");
        // 跨项目时会话所在项目的事项排在前面、单独标出（honesty-mt-3 mt2：别的项目的事项混在一起，
        // 模型就问「开庭建在哪个项目」）。默认仍是全部项目（2026-11-07 决定），只改呈现顺序
        boolean split = crossProject && projectId != null && !projectTaskService.isScratchProject(projectId);
        if (!split) {
            for (Map<String, Object> t : tasks) sb.append(row(t, crossProject, narrowedName));
            return sb.append(recentFiles(narrowed, projectId, userId)).toString();
        }
        List<Map<String, Object>> here = tasks.stream().filter(t -> projectId.equals(t.get("projectId"))).toList();
        List<Map<String, Object>> others = tasks.stream().filter(t -> !projectId.equals(t.get("projectId"))).toList();
        if (here.isEmpty()) {
            sb.append("当前项目：该区间内暂无事项。\n");
        } else {
            sb.append("当前项目「").append(here.get(0).get("projectName")).append("」（").append(here.size()).append(" 项）：\n");
            for (Map<String, Object> t : here) sb.append(row(t, true, null));
        }
        if (!others.isEmpty()) {
            sb.append("其他项目（").append(others.size()).append(" 项）：\n");
            for (Map<String, Object> t : others) sb.append(row(t, true, null));
        }
        return sb.append(recentFiles(narrowed, projectId, userId)).toString();
    }

    /** 判断是不是交办运行、以及设交办的人此刻还能不能看这个案件；手工构造（单测）时没有。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.ProjectAiMessageService messages;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.assignment.AssignmentService assignments;

    private boolean inAssignmentRun() {
        ToolContext ctx = ToolContextHolder.get();
        return ctx != null && (com.checkba.service.ai.FileReadLedger.armed(ctx.conversationId())
                || messages != null && com.checkba.service.ai.ConversationIssuanceService.ASSIGNMENT_SCOPE.equals(
                        messages.conversationScopeOf(ctx.conversationId())));
    }

    /**
     * 交办运行只查这次运行所属的案件：模型填的 project 不看。每次查都按设交办的人此刻的权限判断，与开跑前同一条判定
     * （{@link com.checkba.service.assignment.AssignmentService#canUse}）；判断不了就不查。
     */
    private String matterSchedule(Long projectId, Long userId, LocalDate from, LocalDate to) {
        List<Map<String, Object>> tasks;
        try {
            if (assignments == null || !assignments.canUse(projectId, userId)) {
                return LangText.of("错误：现在不能查看本案的日程和待办。", "Error: this matter's calendar and to-dos cannot be viewed now.");
            }
            tasks = projectTaskService.listByProjectFor(userId, projectId, from, to, null);
            com.checkba.service.ai.FileReadLedger.recordScheduleRange(ToolContextHolder.get().conversationId(), from, to);
        } catch (RuntimeException e) {
            log.warn("task_list in a standing-instruction run failed: {}", LogSafe.why(e));
            return LangText.of("错误：本案的日程和待办读取出错，这次没有查到。", "Error: this matter's calendar and to-dos could not be read this time.");
        }
        if (tasks.isEmpty()) {
            return from == null && to == null
                    ? LangText.of("本案的日程和待办里没有登记任何事项。", "Nothing is on this matter's calendar or to-do list.")
                    : LangText.of("本案的日程和待办里，该区间内没有登记事项。", "Nothing is on this matter's calendar or to-do list in that date range.");
        }
        StringBuilder sb = new StringBuilder(LangText.of("本案的日程和待办（共 " + tasks.size() + " 项）：\n",
                "This matter's calendar and to-dos (" + tasks.size() + "):\n"));
        for (Map<String, Object> t : tasks) sb.append(row(t, false, null));
        return sb.toString();
    }

    /**
     * 日程之外：点名那个项目（没点名就是当前项目）最近进来的文件（dev-board#2588）。只在对话轮次里附：MCP、插件、
     * 后台调用没有 runId；交办运行有自己的读取范围；Office / WPS 会话的范围是打开的那份文档；隐藏工作区不是一个案件。
     * 点名的项目里本人可能只是客户：客户一份也不列，其余按 {@link com.checkba.service.ProjectFileAccessService} 过滤。
     */
    private String recentFiles(com.checkba.model.entity.Project narrowed, Long projectId, Long userId) {
        Long id = narrowed != null ? narrowed.getId() : projectId;
        ToolContext ctx = ToolContextHolder.get();
        if (recentFileRows == null || fileAccess == null || id == null || ctx == null || ctx.runId() == null
                || com.checkba.service.ai.FileReadLedger.armed(ctx.conversationId())
                || clientCapabilities != null && clientCapabilities.capabilityOf(ctx.conversationId())
                        == com.checkba.service.ai.ClientCapabilityService.Capability.OFFICE
                || projectTaskService.isHiddenWorkspace(id)) return "";
        // doc_list_project_files 只列当前项目；别的项目只能跨项目按名称找
        String seeRest = id.equals(projectId)
                ? LangText.of("用 doc_list_project_files 可以看到", "doc_list_project_files shows them")
                : LangText.of("用 search_project_files（scope=all，按文件名片段）可以找到", "search_project_files (scope=all, by part of the file name) finds them");
        return RecentFiles.orNone(id, () -> fileAccess.isClient(id, userId) ? "" : (narrowed != null ? "" : LangText.of("\n以下只列当前项目的文件，其他项目的没有列出。",
                "\nOnly the current project's files are listed below; other projects' files are not.")) + RecentFiles.note(id, recentFileRows,
                        fileAccess.readFilterForProject(id, userId), seeRest, java.time.LocalDateTime.now(), userClock.zone()));
    }

    /** task_list 的一行：id | 项目 | 类型 | 标题 | 时间 | 状态 | 负责人 | 文件。 */
    private String row(Map<String, Object> t, boolean crossProject, String narrowedName) {
        StringJoiner line = new StringJoiner(" | ");
        line.add("id=" + t.get("id"));
        if (crossProject || narrowedName != null) {
            line.add("项目：" + (crossProject ? t.get("projectName") : narrowedName));
        }
        line.add(typeLabel(t.get("type") == null ? null : String.valueOf(t.get("type"))));
        String title = String.valueOf(t.get("title"));
        line.add("HIGH".equals(t.get("priority")) ? title + "（重要）" : title);
        Object dueDate = t.get("dueDate");
        Object dueTime = t.get("dueTime");
        line.add("时间 " + weekdayDate(dueDate) + (dueTime != null ? " " + dueTime : "（全天）"));
        line.add(String.valueOf(t.get("status")));
        Object assigneeName = t.get("assigneeName");
        if (assigneeName != null) {
            line.add("负责人：" + assigneeName);
        }
        List<String> fileNames = fileNamesOf(t);
        if (!fileNames.isEmpty()) {
            line.add("文件：" + String.join("、", fileNames));
        }
        return "- " + line + "\n";
    }

    /** 类型中文名；null/未知按默认截止日。 */
    /**
     * 服务端核对：用户本轮消息指向的项目若不止一个，而消息里又没出现模型选中项目的全名，说明模型是从先前工具输出里
     * 抄了全名替用户挑了一个 → 拒绝并让模型 ask_user。用户没点名项目（候选为空）或拿不到消息时不干预。
     */
    private String mentionConflict(Long userId, com.checkba.model.entity.Project resolved, String effect) {
        var ctx = ToolContextHolder.get();
        String message = ctx == null ? null : ctx.userMessage();
        if (message == null || message.isBlank()) return null;
        List<com.checkba.model.entity.Project> candidates = projectTaskService.projectsMentionedBy(userId, message);
        if (candidates.size() <= 1) return null;
        String name = resolved.getName() == null ? "" : resolved.getName().trim().toLowerCase();
        if (!name.isEmpty() && message.toLowerCase().contains(name)) return null;
        StringBuilder sb = new StringBuilder("错误：用户的说法可能指向多个项目，" + effect + "。请用 ask_user 让用户选择：");
        candidates.stream().limit(5).forEach(p -> sb.append("\n- ").append(p.getName()).append("（id=").append(p.getId()).append("）"));
        return sb.toString();
    }

    /**
     * 按名称解析不到时（模型传了「星河那个案子」这类口语，不是项目名），退到用户话里的项目指向：
     * 对模型传的称呼与本轮用户消息各做一次 {@link ProjectTaskService#mentionedProjects}，合并去重。
     * 建事项时只保留用户可写的项目。
     */
    private List<com.checkba.model.entity.Project> resolveWithFallback(Long userId, String text, boolean write) {
        List<com.checkba.model.entity.Project> matches = projectTaskService.resolveProjects(userId, text, write);
        if (!matches.isEmpty()) return matches;
        var ctx = ToolContextHolder.get();
        String message = ctx == null ? null : ctx.userMessage();
        java.util.Map<Long, com.checkba.model.entity.Project> merged = new java.util.LinkedHashMap<>();
        for (String source : new String[]{text, message}) {
            if (source == null || source.isBlank()) continue;
            for (var p : projectTaskService.projectsMentionedBy(userId, source)) merged.putIfAbsent(p.getId(), p);
        }
        return merged.values().stream().filter(p -> !write || projectTaskService.canWrite(userId, p)).toList();
    }

    private String notFound(Long userId, String text, String access, String effect) {
        StringBuilder sb = new StringBuilder("错误：没有找到与「" + text + "」对应" + access + "的项目，" + effect + "。请向用户确认项目名称。");
        List<com.checkba.model.entity.Project> recent = projectTaskService.recentProjects(userId, 5);
        if (!recent.isEmpty()) {
            sb.append("\n用户最近的项目（仅供提示）：");
            recent.forEach(p -> sb.append("\n- ").append(p.getName()).append("（id=").append(p.getId()).append("）"));
        }
        return sb.toString();
    }

    // ==================== 日期来源闸（dev-board#1985） ====================
    // 日历上的每个日期都必须是确定的日期：用户说的、文件写明的、或 deadline_compute 从已知起算日算出的。
    // 依赖一个日期还不知道的事件（「验收后 3 日内付款」而验收日未定）的期限不能上日历——
    // 不许拿交付日之类的别的日期顶位置（实录：付款期限以「占位日期」存在交付日上，日历上看不出是占位）。

    static final String DATE_RULE = "日期须确定：用户给的（USER）、文件写明的（DOCUMENT）或 deadline_compute 算出的（COMPUTED）。" +
            "取决于日期未知的事件（如验收日未定时的「验收后3日付款」）时不要创建、不要拿别的日期占位，先 ask_user 或告诉用户未加入日程。";
    static final String DATE_BASIS_P = "日期依据：USER / DOCUMENT / COMPUTED";
    static final String DATE_SOURCE_P = "日期出处：用户原话 / 文件中含该日期的原句 / 起算事件+起算日+期间";

    /** 「拿别的日期顶位置」的说法（实录：「暂以交付日为占位日期」）。只收占位类说法，不收「暂定于…开庭」这种真实排期。 */
    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile(
            "占位|顶替|暂以.{0,15}(?:为|作为|代替|代)|暂按.{0,15}(?:计|算|为|填)|日期待定|待定日期|日期未定|"
                    + "placeholder|stand-in|stand in|\\btbd\\b|to be determined|date unknown|unknown date");

    private static String placeholderWord(String... texts) {
        for (String t : texts) {
            if (t == null) continue;
            java.util.regex.Matcher m = PLACEHOLDER.matcher(t.toLowerCase(java.util.Locale.ROOT));
            if (m.find()) return m.group();
        }
        return null;
    }

    private static String placeholderError(String word, String effect) {
        return LangText.of("错误：" + effect + "。标题/备注/出处里有「" + word + "」——日历上不能放占位或估计的日期。"
                        + "日期取决于尚未确定的事件时，用 ask_user 问用户该事件的日期，或告诉用户这一项没有加入日程。",
                "Error: not saved. The title, notes or source says \"" + word + "\": the calendar cannot hold a placeholder or "
                        + "estimated date. If the date depends on an event whose date is unknown, ask the user (ask_user) "
                        + "or tell them this item was not added to the schedule.");
    }

    /** 日期来源不成立时返回给模型的错误；成立返回 null。 */
    static String dateBasisError(LocalDate dueDate, String dateBasis, String dateSource, String title, String notes,
                                 String conversationId, String effect) {
        String basis = dateBasis == null ? "" : dateBasis.trim().toUpperCase(java.util.Locale.ROOT);
        if (!List.of("USER", "DOCUMENT", "COMPUTED").contains(basis)) {
            return LangText.of("错误：" + effect + "。缺少或无法识别 dateBasis（USER / DOCUMENT / COMPUTED）。" + DATE_RULE,
                    "Error: not saved. dateBasis is missing or unknown (USER / DOCUMENT / COMPUTED). The calendar holds only "
                            + "dates the user gave, dates written in a document, or dates computed by deadline_compute from a "
                            + "known start date. If the date depends on an event whose date is unknown, do not create the item: "
                            + "ask the user (ask_user) or tell them it was not added.");
        }
        if (dateSource == null || dateSource.isBlank()) {
            return LangText.of("错误：" + effect + "。缺少 dateSource（日期出处）。" + DATE_SOURCE_P + "。",
                    "Error: not saved. dateSource is missing: quote the user's words, the document sentence with the date, "
                            + "or the start event, start date and period used for deadline_compute.");
        }
        String word = placeholderWord(title, notes, dateSource);
        if (word != null) return placeholderError(word, effect);
        if ("COMPUTED".equals(basis) && !ComputedDeadlines.wasComputed(conversationId, dueDate)
                && !ScheduleConfirmation.confirmedAsComputed(dueDate)) {
            return LangText.of("错误：" + effect + "。本会话里 deadline_compute 没有算出过 " + dueDate + "。"
                            + "先用已知的起算日调用 deadline_compute，再用它返回的到期日；起算事件的日期不知道就用 ask_user 问用户，"
                            + "或告诉用户这一项没有加入日程。",
                    "Error: not saved. deadline_compute has not returned " + dueDate + " in this conversation. Call "
                            + "deadline_compute with a known start date and use its result; if the start event's date is "
                            + "unknown, ask the user (ask_user) or tell them this item was not added.");
        }
        if ("DOCUMENT".equals(basis) && !DateMentions.mentions(dateSource, dueDate)) {
            return LangText.of("错误：" + effect + "。dateSource 里没有写明 " + dueDate + " 这个日期。DOCUMENT 只用于文件原文写明的具体日期，"
                            + "请原样摘录那句话；文件只写了相对期限（如「验收后 3 日」）时，按 COMPUTED 先算，起算日不明就问用户。",
                    "Error: not saved. dateSource does not contain the date " + dueDate + ". DOCUMENT is only for a date written "
                            + "in the document; quote that sentence. For relative terms (\"3 days after acceptance\") use "
                            + "deadline_compute from a known start date, or ask the user.");
        }
        return null;
    }

    private static String ambiguous(String text, List<com.checkba.model.entity.Project> matches, String effect) {
        StringBuilder sb = new StringBuilder("错误：「" + text + "」匹配到多个项目，" + effect + "。请用 ask_user 让用户选择：");
        matches.stream().limit(5).forEach(p -> sb.append("\n- ").append(p.getName()).append("（id=").append(p.getId()).append("）"));
        if (matches.size() > 5) sb.append("\n- …等共 ").append(matches.size()).append(" 个");
        return sb.toString();
    }

    /** 日期后带星期（模型曾把星期报错），如 2026-11-06 周五 / 2026-11-06 Fri。 */
    public static String weekdayDate(Object date) {
        if (date == null) return "null";
        try {
            LocalDate d = date instanceof LocalDate ld ? ld : LocalDate.parse(String.valueOf(date));
            return d + " " + d.getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT,
                    com.checkba.service.LangText.isEnglish() ? java.util.Locale.ENGLISH : java.util.Locale.CHINA);
        } catch (RuntimeException e) {
            return String.valueOf(date);
        }
    }

    private static final int NOTED_ROWS = 60;

    /**
     * 每条日程与今天的关系（后天，本周），由代码算好、只写给模型看：模型自己推会把后天说成明天（dev-board#2588）。
     * 不写进工具结果：那份会落库，过两天再给模型看时「明天」已经不对了。只写最近两周到以后 60 天的。
     */
    static void noteRelations(List<Map<String, Object>> tasks, LocalDate today) {
        boolean english = com.checkba.service.LangText.isEnglish();
        StringBuilder rows = new StringBuilder();
        int count = 0;
        for (Map<String, Object> t : tasks) {
            LocalDate date;
            try {
                date = LocalDate.parse(String.valueOf(t.get("dueDate")));
            } catch (RuntimeException notADate) {
                continue;
            }
            if (date.isBefore(today.minusDays(14)) || date.isAfter(today.plusDays(60)) || ++count > NOTED_ROWS) continue;
            rows.append("- id=").append(t.get("id")).append(english ? ": " : "：").append(weekdayDate(date)).append(english ? ", " : "，")
                    .append(com.checkba.service.ai.DateContext.relation(date, today, english)).append('\n');
        }
        if (rows.length() > 0) {
            ToolContext.noteToModel(LangText.of("\n\n—— 系统说明，只给你看 ——\n这些日程与今天（" + today + "）的关系，按日历算好：\n",
                    "\n\n— Note from the system, for you only —\nHow these entries relate to today (" + today + "), computed from the calendar:\n") + rows);
        }
    }

    static String typeLabel(String type) {
        if (type == null) {
            return "截止日";
        }
        return switch (type) {
            case "HEARING" -> "开庭";
            case "MEETING" -> "会议";
            case "TODO" -> "待办";
            case "OTHER" -> "其他";
            default -> "截止日";
        };
    }

    /** 关联文件名：优先 files[]（多文件），没有再退回旧 fileName；悬空文件（名字为 null）不列。 */
    private List<String> fileNamesOf(Map<String, Object> t) {
        List<String> names = new ArrayList<>();
        Object files = t.get("files");
        if (files instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> f && f.get("fileName") != null) {
                    names.add(String.valueOf(f.get("fileName")));
                }
            }
        }
        if (names.isEmpty() && t.get("fileName") != null) {
            names.add(String.valueOf(t.get("fileName")));
        }
        return names;
    }

    private LocalDate parseDate(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(v.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private LocalTime parseTime(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return LocalTime.parse(v.trim());
        } catch (Exception e) {
            return null;
        }
    }
}
