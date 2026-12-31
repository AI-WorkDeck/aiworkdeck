// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.task;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectTask;
import com.checkba.model.entity.ProjectTaskFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectTaskFileRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LangText;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 日历/任务系统的任务读写（dev-board #49，spec：
 * docs/superpowers/specs/2026-08-20-calendar-view-design.md）。
 *
 * 归属校验（任务所属项目是否为当前用户可访问项目、fileId 是否属于该项目）由调用方
 * （TaskController/CalendarController）在拿到 projectId 前完成或传入；本服务内部
 * 只做「fileId 若非空必须属于 projectId」这一条与业务数据强相关的校验，因为它需要
 * 联表查 ProjectFile，放在 controller 里会多一次重复查询。
 *
 * dev-board#895（spec：docs/superpowers/specs/2026-09-25-task-calendar-redesign.md 第一节）扩展：
 * type/priority/notes/assigneeId/remindBefore 五列 + project_task_file 多文件关联。
 * 这些字段的业务校验（枚举、负责人是项目成员、每个文件属于项目）同样落在本服务，
 * controller 与 AI 工具共用一份，不各写一遍。
 */
@Service
public class ProjectTaskService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    private static final String STATUS_OPEN = "OPEN";
    private static final String STATUS_DONE = "DONE";
    private static final String SOURCE_USER = "user";
    private static final String SOURCE_AI = "ai";
    /** 由「下一步」记下的事项。接口只认请求里的 origin=next_step。 */
    public static final String SOURCE_NEXT_STEP = "next_step";

    /** 事项类型枚举（dev-board#895），第一个是默认值。 */
    public static final List<String> TYPES = List.of("DEADLINE", "HEARING", "MEETING", "TODO", "OTHER");
    public static final String DEFAULT_TYPE = "DEADLINE";
    /** 优先级枚举，第一个是默认值。 */
    public static final List<String> PRIORITIES = List.of("NORMAL", "HIGH");
    public static final String DEFAULT_PRIORITY = "NORMAL";
    private static final int NOTES_MAX = 4000;

    private final ProjectTaskRepository taskRepository;
    private final ProjectFileRepository projectFileRepository;
    private final ProjectTaskFileRepository taskFileRepository;
    private final UserRepository userRepository;
    private final ProjectMemberService projectMemberService;
    private final ProjectService projectService;
    private final ProjectFileAccessService fileAccess;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.checkba.service.UserClock userClock = new com.checkba.service.UserClock(false, "cn");

    public ProjectTaskService(ProjectTaskRepository taskRepository,
                              ProjectFileRepository projectFileRepository,
                              ProjectTaskFileRepository taskFileRepository,
                              UserRepository userRepository,
                              ProjectMemberService projectMemberService,
                              ProjectService projectService) {
        this.taskRepository = taskRepository;
        this.projectFileRepository = projectFileRepository;
        this.taskFileRepository = taskFileRepository;
        this.userRepository = userRepository;
        this.projectMemberService = projectMemberService;
        this.projectService = projectService;
        this.fileAccess = new ProjectFileAccessService(projectMemberService, userRepository, projectFileRepository);
    }

    /**
     * 创建事项的完整入参（dev-board#895）。title/dueDate 必填，其余可空：
     * type/priority 为 null 取默认；fileIds 为 null 或空表示不关联文件（顺序即关联顺序，重复自动去重）。
     */
    public record TaskDraft(String title, LocalDate dueDate, LocalTime dueTime,
                            String type, String priority, String notes,
                            Long assigneeId, Integer remindBefore, List<Long> fileIds) {

        /** 旧口径（只有单个 fileId）到新入参的桥。 */
        public static TaskDraft basic(String title, LocalDate dueDate, LocalTime dueTime, Long fileId) {
            return new TaskDraft(title, dueDate, dueTime, null, null, null, null, null,
                    fileId == null ? null : List.of(fileId));
        }
    }

    /** 创建任务。source 为 user，status 恒为 OPEN，uid 现场生成。 */
    @Transactional
    public ProjectTask createTask(Long projectId, Long fileId, String title, LocalDate dueDate, LocalTime dueTime, Long userId) {
        return createTask(projectId, TaskDraft.basic(title, dueDate, dueTime, fileId), userId);
    }

    /** 用户创建事项（完整字段，dev-board#895）。 */
    @Transactional
    public ProjectTask createTask(Long projectId, TaskDraft draft, Long userId) {
        return doCreate(projectId, draft, userId, SOURCE_USER);
    }

    /** 由项目档案的「下一步」记下的事项：来源另记，客户看不到（用户 2026-12-23 决定）。其余规则与 {@link #createTask} 一致。 */
    @Transactional
    public ProjectTask createNextStepTask(Long projectId, TaskDraft draft, Long userId) {
        return doCreate(projectId, draft, userId, SOURCE_NEXT_STEP);
    }

    // ==================== 手填的下一步标为完成 / 撤销（ProjectNextStepService，须在它的事务里调用） ====================

    private static final int TITLE_MAX = 500;
    private static final java.util.regex.Pattern UID = java.util.regex.Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** 客户端生成的任务 uid：只收完整的 UUID 写法（UUID.fromString 会接受 1-1-1-1-1），统一成小写。 */
    public static String requireUid(String uid) {
        if (uid == null || !UID.matcher(uid).matches()) throw taskNotFound();
        return uid.toLowerCase(java.util.Locale.ROOT);
    }

    /** 本项目里这个 uid 的任务，已锁；没有为 null。只在别的项目里有：与写法不对的 uid 同一个回答，不透露它存在。 */
    public ProjectTask lockByUid(Long projectId, String uid) {
        List<Object[]> found = taskRepository.findIdAndProjectIdByUid(uid);
        for (Object[] row : found) {
            if (projectId.equals(row[1])) return taskRepository.lockById((Long) row[0]).orElse(null);
        }
        if (!found.isEmpty()) throw taskNotFound();
        return null;
    }

    /** 把做完的下一步记成一条已完成的任务。标题最多 500 字，超出时全文进备注；日期是用户的今天。 */
    @Transactional
    public ProjectTask recordDoneNextStep(Long projectId, String uid, String text, Long userId) {
        String title = text;
        if (text.length() > TITLE_MAX) {
            int end = Character.isHighSurrogate(text.charAt(TITLE_MAX - 1)) ? TITLE_MAX - 1 : TITLE_MAX;
            title = text.substring(0, end);
        }
        TaskDraft draft = new TaskDraft(title, userClock.now().toLocalDate(), null, "TODO", null,
                text.length() > TITLE_MAX ? text : null, null, null, null);
        ProjectTask task = doCreate(projectId, draft, userId, SOURCE_NEXT_STEP, uid, STATUS_DONE);
        taskRepository.markUntouched(task.getId());
        return getTask(task.getId());
    }

    /** 删掉由 {@link #recordDoneNextStep} 记下、之后没人动过的任务；动过的不删，返回 false。 */
    @Transactional
    public boolean deleteIfUntouchedNextStep(ProjectTask task) {
        boolean untouched = SOURCE_NEXT_STEP.equals(task.getSource()) && STATUS_DONE.equals(task.getStatus())
                && task.getCreatedAt() != null && task.getCreatedAt().equals(task.getUpdatedAt());
        if (untouched) deleteTask(task.getId());
        return untouched;
    }

    private static IllegalArgumentException taskNotFound() {
        return new IllegalArgumentException(LangText.of("任务不存在", "Task not found"));
    }

    /**
     * AI 创建任务：source 恒为 ai（界面据此与用户手动创建区分），其余规则与 {@link #createTask}
     * 完全一致。供 AI 编排器的 task_create 工具调用（dev-board #53）。
     */
    @Transactional
    public ProjectTask createAiTask(Long projectId, Long fileId, String title, LocalDate dueDate, LocalTime dueTime, Long userId) {
        return createAiTask(projectId, TaskDraft.basic(title, dueDate, dueTime, fileId), userId);
    }

    /** AI 创建事项（完整字段，dev-board#895）。 */
    @Transactional
    public ProjectTask createAiTask(Long projectId, TaskDraft draft, Long userId) {
        return doCreate(projectId, draft, userId, SOURCE_AI);
    }

    private ProjectTask doCreate(Long projectId, TaskDraft draft, Long userId, String source) {
        return doCreate(projectId, draft, userId, source, UUID.randomUUID().toString(), STATUS_OPEN);
    }

    /**
     * 只查不写：这份草稿能不能建（dev-board#2895）。确认卡出卡前先过一遍，卡上不会有一条确认了却建不成的事项；
     * 真正写入时 {@link #doCreate} 照样再查一次。
     */
    @Transactional(readOnly = true)
    public void checkDraft(Long projectId, TaskDraft draft) {
        checked(projectId, draft);
        if (draft.title().length() > TITLE_MAX) {
            throw new IllegalArgumentException(LangText.of("标题最长 " + TITLE_MAX + " 字", "The title can have at most " + TITLE_MAX + " characters"));
        }
    }

    /** 用户能写日程的这个项目；不是成员、只读、客户或随手工作区返回 null。 */
    public Project writableProject(Long userId, Long projectId) {
        return projectService.getUserProjects(userId).stream()
                .filter(p -> p.getId().equals(projectId) && !p.isScratchWorkspace() && canWrite(userId, p))
                .findFirst().orElse(null);
    }

    private record Checked(String type, String priority, String notes, List<Long> fileIds) {}

    private Checked checked(Long projectId, TaskDraft draft) {
        if (draft.title() == null || draft.title().isBlank()) {
            throw new IllegalArgumentException(LangText.of("标题不能为空", "Title must not be empty"));
        }
        if (draft.dueDate() == null) {
            throw new IllegalArgumentException(LangText.of("截止日不能为空", "Due date must not be empty"));
        }
        String type = normalizeType(draft.type());
        String priority = normalizePriority(draft.priority());
        String notes = normalizeNotes(draft.notes());
        validateAssignee(draft.assigneeId(), projectId);
        validateRemindBefore(draft.remindBefore());
        return new Checked(type, priority, notes, normalizeFileIds(draft.fileIds(), projectId));
    }

    private ProjectTask doCreate(Long projectId, TaskDraft draft, Long userId, String source, String uid, String status) {
        Checked ok = checked(projectId, draft);
        List<Long> fileIds = ok.fileIds();

        ProjectTask task = new ProjectTask();
        task.setUid(uid);
        task.setProjectId(projectId);
        task.setFileId(fileIds.isEmpty() ? null : fileIds.get(0));
        task.setTitle(draft.title());
        task.setDueDate(draft.dueDate());
        task.setDueTime(draft.dueTime());
        task.setStatus(status);
        task.setSource(source);
        task.setUserId(userId);
        task.setType(ok.type());
        task.setPriority(ok.priority());
        task.setNotes(ok.notes());
        task.setAssigneeId(draft.assigneeId());
        task.setRemindBefore(draft.remindBefore());
        ProjectTask saved = taskRepository.save(task);
        for (Long fid : fileIds) {
            taskFileRepository.save(new ProjectTaskFile(saved.getId(), fid));
        }
        return saved;
    }

    /**
     * 部分更新：title/dueDate/status 缺席时不动，显式传 null 视为非法（notNull 列）；
     * dueTime 缺席时不动，显式传 null 视为清空（回到全天事项）。
     * updates 用 containsKey 判「字段缺席」与「传 null」的区别。
     *
     * dev-board#895 新字段同一口径：type/priority 显式 null 回到默认值；notes/assigneeId/remindBefore
     * 显式 null 清空；fileIds 出现即整体替换关联集合（null 或 [] 清空），fileId 列随之改成新集合首个。
     */
    @Transactional
    public ProjectTask updateTask(Long taskId, Map<String, Object> updates) {
        ProjectTask task = getTask(taskId);
        rejectIfChangedSince(task, updates.get("expectedUpdatedAt"));

        if (updates.containsKey("title")) {
            Object v = updates.get("title");
            if (!(v instanceof String) || ((String) v).isBlank()) {
                throw new IllegalArgumentException(LangText.of("标题不能为空", "Title must not be empty"));
            }
            task.setTitle((String) v);
        }
        if (updates.containsKey("dueDate")) {
            Object v = updates.get("dueDate");
            if (v == null) {
                throw new IllegalArgumentException(LangText.of("截止日不能为空", "Due date must not be empty"));
            }
            task.setDueDate(parseLocalDate(v));
        }
        if (updates.containsKey("dueTime")) {
            Object v = updates.get("dueTime");
            task.setDueTime(v == null ? null : parseLocalTime(v));
        }
        if (updates.containsKey("status")) {
            Object v = updates.get("status");
            String status = v == null ? null : String.valueOf(v).toUpperCase();
            if (!STATUS_OPEN.equals(status) && !STATUS_DONE.equals(status)) {
                throw new IllegalArgumentException(LangText.of("status 只能是 OPEN 或 DONE", "status must be OPEN or DONE"));
            }
            task.setStatus(status);
        }
        if (updates.containsKey("type")) {
            task.setType(normalizeType(asText(updates.get("type"), "type")));
        }
        if (updates.containsKey("priority")) {
            task.setPriority(normalizePriority(asText(updates.get("priority"), "priority")));
        }
        if (updates.containsKey("notes")) {
            task.setNotes(normalizeNotes(asText(updates.get("notes"), "notes")));
        }
        if (updates.containsKey("assigneeId")) {
            Long assigneeId = asLong(updates.get("assigneeId"), "assigneeId");
            validateAssignee(assigneeId, task.getProjectId());
            task.setAssigneeId(assigneeId);
        }
        if (updates.containsKey("remindBefore")) {
            Integer remindBefore = asInteger(updates.get("remindBefore"), "remindBefore");
            validateRemindBefore(remindBefore);
            task.setRemindBefore(remindBefore);
        }
        if (updates.containsKey("fileIds")) {
            List<Long> fileIds = normalizeFileIds(asLongList(updates.get("fileIds")), task.getProjectId());
            taskFileRepository.deleteAllByTaskId(task.getId());
            for (Long fid : fileIds) {
                taskFileRepository.save(new ProjectTaskFile(task.getId(), fid));
            }
            task.setFileId(fileIds.isEmpty() ? null : fileIds.get(0));
        }
        return taskRepository.save(task);
    }

    /**
     * 乐观并发（dev-board#1980）：编辑弹窗带上打开时的 updatedAt，库里的已更新（AI、另一窗口、手机同步改过）
     * 就整单拒绝，不让旧快照把较新的截止时间悄悄改回去。不带的调用方（AI 工具、插件、拖拽改期）照旧。
     * 比到毫秒：响应里的时间可能比库里多出微秒以下的位数。
     */
    private static void rejectIfChangedSince(ProjectTask task, Object expected) {
        if (expected == null || task.getUpdatedAt() == null) return;
        LocalDateTime seen;
        try {
            seen = LocalDateTime.parse(String.valueOf(expected));
        } catch (Exception e) {
            throw new IllegalArgumentException(LangText.of("expectedUpdatedAt 格式不合法", "expectedUpdatedAt has an invalid format"));
        }
        if (!seen.truncatedTo(ChronoUnit.MILLIS).equals(task.getUpdatedAt().truncatedTo(ChronoUnit.MILLIS))) {
            throw new TaskChangedException();
        }
    }

    /** 删事项时显式删关联行（不靠 JPA cascade，关联是裸 Long）。 */
    @Transactional
    public void deleteTask(Long taskId) {
        ProjectTask task = getTask(taskId);
        taskFileRepository.deleteAllByTaskId(task.getId());
        taskRepository.delete(task);
    }

    /** 归属校验用：拿到任务实体（含 projectId），不存在则抛错。 */
    public ProjectTask getTask(Long taskId) {
        return taskRepository.findById(taskId)
                .orElseThrow(ProjectTaskService::taskNotFound);
    }

    /**
     * 单项目任务列表（fileName 已 join，悬空/已删为 null）。fileId 非空时只返回旧列 file_id 或关联表命中该文件的
     * 事项（dev-board#895）。未按看的人过滤，所以不对外。
     */
    private List<Map<String, Object>> listByProject(Long projectId, LocalDate from, LocalDate to, Long fileId) {
        List<ProjectTask> tasks = fileId == null
                ? taskRepository.findByProjectIdAndDueDateRange(projectId, lowerBound(from), upperBound(to))
                : taskRepository.findByProjectIdAndFileIdAndDueDateRange(projectId, fileId, lowerBound(from), upperBound(to));
        return toMaps(tasks);
    }

    /** 单项目任务列表，给某个人看（按 {@link #forViewer} 过滤）。接口、工具、插件与手机同步一律用这个。 */
    public List<Map<String, Object>> listByProjectFor(Long viewerId, Long projectId, LocalDate from, LocalDate to, Long fileId) {
        // 客户看不到关联文件，按文件筛选对客户恒为空
        if (fileId != null && fileAccess.isClient(projectId, viewerId)) return List.of();
        return forViewer(viewerId, listByProject(projectId, from, to, fileId));
    }

    /** 客户能看到的事项字段（用户 2026-12-23 决定：标题、状态、日期）；其余字段一律置空。新增字段默认不给客户。 */
    private static final Set<String> CLIENT_FIELDS =
            Set.of("id", "uid", "projectId", "projectName", "title", "status", "dueDate", "dueTime");

    /** 由「下一步」记下的事项只给律师看；其余事项客户能看到 {@link #CLIENT_FIELDS}。律师看到的不变。 */
    private List<Map<String, Object>> forViewer(Long viewerId, List<Map<String, Object>> tasks) {
        Map<Long, Boolean> client = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>(tasks.size());
        for (Map<String, Object> t : tasks) {
            if (client.computeIfAbsent((Long) t.get("projectId"), id -> fileAccess.isClient(id, viewerId))) {
                if (SOURCE_NEXT_STEP.equals(t.get("source"))) continue;
                t.replaceAll((key, value) -> CLIENT_FIELDS.contains(key) ? value : "files".equals(key) ? List.of() : null);
            }
            out.add(t);
        }
        return out;
    }

    /** 跨项目聚合（不含 projectName——由调用方按自己已有的 projectId→name 映射补上）。未按看的人过滤，所以不对外。 */
    List<Map<String, Object>> listAcrossProjects(List<Long> projectIds, LocalDate from, LocalDate to) {
        if (projectIds == null || projectIds.isEmpty()) {
            return List.of();
        }
        List<ProjectTask> tasks = taskRepository.findByProjectIdInAndDueDateRange(projectIds, lowerBound(from), upperBound(to));
        return toMaps(tasks);
    }

    /*
     * 日期区间空端换成哨兵值再下发：PostgreSQL 推不出空 LocalDate 参数的类型，
     * 「:from IS NULL OR …」会炸 could not determine data type of parameter（H2 不炸，单测测不出）。
     * due_date 列 NOT NULL，哨兵与「不限」语义等价。
     */
    static final LocalDate NO_LOWER_BOUND = LocalDate.of(1900, 1, 1);
    static final LocalDate NO_UPPER_BOUND = LocalDate.of(9999, 12, 31);

    private static LocalDate lowerBound(LocalDate from) {
        return from == null ? NO_LOWER_BOUND : from;
    }

    private static LocalDate upperBound(LocalDate to) {
        return to == null ? NO_UPPER_BOUND : to;
    }

    /**
     * 用户可见全部项目（ProjectService.getTaskVisibleProjects：创建的 ∪ 成员项目，再加本人的临时项目
     * 与独立文件工作区）在日期区间内的事项，每条带 projectName。日历页 GET /api/calendar、
     * 「我的待办」、本机提醒与 AI 工具 task_list（跨项目）共用。
     */
    public List<Map<String, Object>> listForUser(Long userId, LocalDate from, LocalDate to) {
        Map<Long, String> projectNames = new HashMap<>();
        for (Project p : projectService.getTaskVisibleProjects(userId)) {
            projectNames.put(p.getId(), p.getName());
        }
        List<Map<String, Object>> tasks = forViewer(userId, listAcrossProjects(List.copyOf(projectNames.keySet()), from, to));
        for (Map<String, Object> task : tasks) {
            task.put("projectName", projectNames.get(task.get("projectId")));
        }
        return tasks;
    }

    /** 隐藏的随手工作区（SCRATCH）与助理自有工作区（ASSISTANT）：写入类工具不得把它当作用户指的项目。查不到视为否。 */
    public boolean isScratchProject(Long projectId) {
        if (projectId == null) return false;
        try {
            Project p = projectService.getProject(projectId);
            return p.isScratchWorkspace() || p.isAssistantWorkspace();
        } catch (RuntimeException notFound) {
            return false;
        }
    }

    /** 不是正式项目（独立文件 / 随手 / 助理自有工作区）：里面的文件不能当作一个案件的文件。查不到视为否。 */
    public boolean isHiddenWorkspace(Long projectId) {
        if (projectId == null) return false;
        try {
            return projectService.getProject(projectId).isHiddenWorkspace();
        } catch (RuntimeException notFound) {
            return false;
        }
    }

    /**
     * 把用户原话里的项目称呼解析到用户可访问的非 SCRATCH 项目（含没有任何事项的项目）。
     * 称呼与某项目全名完全相等（忽略大小写），且没有其他项目名包含该称呼 → 只返回它（无歧义）；
     * 否则返回所有「项目名包含称呼」或「称呼包含项目名」的项目。0 个 = 没找到，1 个 = 唯一，多个 = 歧义。
     *
     * @param write true 时只考虑用户可写且非 CLIENT 的项目（建事项）；false 只需可读（查事项）
     */
    public List<Project> resolveProjects(Long userId, String text, boolean write) {
        String needle = text == null ? "" : text.trim().toLowerCase();
        if (needle.isEmpty()) return List.of();
        List<Project> candidates = projectService.getUserProjects(userId).stream()
                .filter(p -> !p.isScratchWorkspace() && p.getName() != null && !p.getName().isBlank())
                .filter(p -> !write || (projectMemberService.hasWritePermission(p.getId(), userId)
                        && !projectMemberService.isClient(p.getId(), userId)))
                .toList();
        List<Project> exact = candidates.stream().filter(p -> p.getName().trim().toLowerCase().equals(needle)).toList();
        List<Project> related = candidates.stream().filter(p -> {
            String name = p.getName().trim().toLowerCase();
            return name.contains(needle) || needle.contains(name);
        }).toList();
        if (exact.size() == 1 && related.stream().noneMatch(p -> !p.getId().equals(exact.get(0).getId())
                && p.getName().trim().toLowerCase().contains(needle))) {
            return exact;
        }
        return related;
    }

    /** 项目名/用户消息归一化时先剔掉的泛称（长词在前）。 */
    private static final List<String> GENERIC_WORDS = List.of("有限公司", "一案", "项目", "案件", "纠纷", "合同", "公司", "事项",
            "matter", "case", "project", "案", "诉", "与", "关于", "的");

    private static String normalizeForMention(String text, char separator) {
        String t = text == null ? "" : text.toLowerCase();
        for (String w : GENERIC_WORDS) t = t.replace(w, String.valueOf(separator));
        StringBuilder sb = new StringBuilder();
        for (char c : t.toCharArray()) sb.append(Character.isLetterOrDigit(c) ? c : separator);
        return sb.toString();
    }

    private static String longestCommonSubstring(String a, String b) {
        int best = 0, end = 0;
        int[] prev = new int[b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            int[] cur = new int[b.length() + 1];
            for (int j = 1; j <= b.length(); j++) {
                if (a.charAt(i - 1) == b.charAt(j - 1)) {
                    cur[j] = prev[j - 1] + 1;
                    if (cur[j] > best) { best = cur[j]; end = i; }
                }
            }
            prev = cur;
        }
        return a.substring(end - best, end);
    }

    /**
     * 用户这句话指向哪些项目（服务端确定性判定，不信模型传来的称呼）：名称与消息各自剔掉泛称后取最长公共子串，
     * 长度须达阈值（含 CJK ≥2，纯拉丁 ≥4）；取全体最大长度 M，达到 M 的项目即候选。空 = 用户没点名项目。
     */
    public static List<Project> mentionedProjects(List<Project> projects, String message) {
        if (message == null || message.isBlank() || projects == null) return List.of();
        String normalizedMessage = normalizeForMention(message.length() > 2000 ? message.substring(0, 2000) : message, '\u0002');
        int max = 0;
        java.util.Map<Project, Integer> lengths = new java.util.LinkedHashMap<>();
        for (Project p : projects) {
            if (p.getName() == null) continue;
            String common = longestCommonSubstring(normalizeForMention(p.getName(), '\u0001'), normalizedMessage);
            boolean cjk = common.chars().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN
                    || (c >= 0x3040 && c <= 0x30ff) || (c >= 0xac00 && c <= 0xd7af));
            if (common.length() >= (cjk ? 2 : 4)) {
                lengths.put(p, common.length());
                max = Math.max(max, common.length());
            }
        }
        final int m = max;
        return lengths.entrySet().stream().filter(e -> e.getValue() == m).map(java.util.Map.Entry::getKey).toList();
    }

    /** 用户可写且非 CLIENT（建事项的前提）。 */
    public boolean canWrite(Long userId, Project project) {
        return projectMemberService.hasWritePermission(project.getId(), userId)
                && !projectMemberService.isClient(project.getId(), userId);
    }

    /** 用户可访问的非 SCRATCH 项目里最近的 limit 个（getUserProjects 按创建时间倒序），给「没找到」提示做候选。 */
    public List<Project> recentProjects(Long userId, int limit) {
        return projectService.getUserProjects(userId).stream().filter(p -> !p.isScratchWorkspace()).limit(limit).toList();
    }

    /** 同 {@link #mentionedProjects(List, String)}，范围为用户可访问的非 SCRATCH 项目。 */
    public List<Project> projectsMentionedBy(Long userId, String message) {
        return mentionedProjects(projectService.getUserProjects(userId).stream()
                .filter(p -> !p.isScratchWorkspace()).toList(), message);
    }

    /** 单任务响应体（含 fileName）。create/update 端点用，字段集与列表端点完全一致。 */
    public Map<String, Object> toResponseMap(ProjectTask t) {
        return toMaps(List.of(t)).get(0);
    }

    /** 事项概览计数（dev-board#895），today 取用户的今天（dev-board#2588），不取服务器时区。 */
    public Map<String, Object> summarize(Long viewerId, List<Long> projectIds) {
        return summarize(viewerId, projectIds, userClock.now().toLocalDate());
    }

    /**
     * 事项概览计数：只算 OPEN。
     * overdue = dueDate 早于今天；today = dueDate 是今天；week = 今天起 7 天内（含今天，即 today..today+6）；
     * nextDue = 按 dueDate/dueTime 排序后第一条 dueDate 不早于今天的事项 DTO，没有则 null。
     */
    public Map<String, Object> summarize(Long viewerId, List<Long> projectIds, LocalDate today) {
        List<ProjectTask> open = (projectIds == null || projectIds.isEmpty())
                ? List.of()
                : visibleTo(viewerId, taskRepository.findByProjectIdInAndStatus(projectIds, STATUS_OPEN));
        LocalDate weekEnd = today.plusDays(6);
        int overdue = 0;
        int todayCount = 0;
        int week = 0;
        ProjectTask next = null;
        for (ProjectTask t : open) {
            LocalDate d = t.getDueDate();
            if (d.isBefore(today)) {
                overdue++;
                continue;
            }
            if (d.isEqual(today)) {
                todayCount++;
            }
            if (!d.isAfter(weekEnd)) {
                week++;
            }
            if (next == null) {
                next = t;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("overdue", overdue);
        m.put("today", todayCount);
        m.put("week", week);
        m.put("nextDue", next == null ? null : forViewer(viewerId, toMaps(List.of(next))).get(0));
        return m;
    }

    private List<ProjectTask> visibleTo(Long viewerId, List<ProjectTask> tasks) {
        return tasks.stream().filter(t -> !SOURCE_NEXT_STEP.equals(t.getSource())
                || !fileAccess.isClient(t.getProjectId(), viewerId)).toList();
    }

    private void validateFileInProject(Long fileId, Long projectId) {
        ProjectFile file = projectFileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在", "File not found")));
        if (!projectId.equals(file.getProjectId())) {
            throw new IllegalArgumentException(LangText.of("文件不属于该项目", "This file does not belong to this project"));
        }
    }

    /**
     * 批量组 DTO：一次性取关联行、文件名、负责人名，避免逐条查询。
     * 文件名：悬空 id 或已软删的文件一律 fileName=null（沿用 #49 口径）。
     */
    private List<Map<String, Object>> toMaps(List<ProjectTask> tasks) {
        if (tasks.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Long, List<Long>> links = loadLinks(tasks);
        Set<Long> allFileIds = new LinkedHashSet<>();
        for (ProjectTask t : tasks) {
            allFileIds.addAll(fileIdsOf(t, links));
        }
        Map<Long, String> fileNames = loadFileNames(allFileIds);
        Map<Long, String> assigneeNames = loadUserNames(tasks.stream()
                .map(ProjectTask::getAssigneeId).filter(Objects::nonNull).collect(Collectors.toSet()));
        List<Map<String, Object>> result = new ArrayList<>(tasks.size());
        for (ProjectTask t : tasks) {
            result.add(toMap(t, fileIdsOf(t, links), fileNames, assigneeNames));
        }
        return result;
    }

    /** 事项的关联文件：关联表有行就用关联表；没有但旧列 fileId 非空（#895 之前建的事项）就当单文件。 */
    private List<Long> fileIdsOf(ProjectTask t, Map<Long, List<Long>> links) {
        List<Long> linked = links.get(t.getId());
        if (linked != null && !linked.isEmpty()) {
            return linked;
        }
        return t.getFileId() == null ? List.of() : List.of(t.getFileId());
    }

    private Map<Long, List<Long>> loadLinks(List<ProjectTask> tasks) {
        List<Long> taskIds = tasks.stream().map(ProjectTask::getId).filter(Objects::nonNull).collect(Collectors.toList());
        if (taskIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<Long>> result = new HashMap<>();
        for (ProjectTaskFile link : taskFileRepository.findByTaskIdInOrderByIdAsc(taskIds)) {
            result.computeIfAbsent(link.getTaskId(), k -> new ArrayList<>()).add(link.getFileId());
        }
        return result;
    }

    /** 批量取 fileId→fileName，悬空 id 或已软删的文件一律不进 map（调用方据此落 null）。 */
    private Map<Long, String> loadFileNames(Collection<Long> fileIds) {
        if (fileIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> result = new HashMap<>();
        for (ProjectFile f : projectFileRepository.findAllById(fileIds)) {
            if (!Boolean.TRUE.equals(f.getIsDeleted())) {
                result.put(f.getId(), f.getName());
            }
        }
        return result;
    }

    /** 批量取 userId→展示名，口径同成员列表（LocalIdentityService.displayNameOf 本地化本机用户哨兵值）。 */
    private Map<Long, String> loadUserNames(Set<Long> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> result = new HashMap<>();
        for (User u : userRepository.findAllById(userIds)) {
            result.put(u.getId(), LocalIdentityService.displayNameOf(u.getDisplayName()));
        }
        for (Long id : userIds) {
            String missing = result.containsKey(id) ? null : com.checkba.service.account.AccountNames.shown(accountNames, id, null);
            if (missing != null) result.put(id, missing);
        }
        return result;
    }

    private Map<String, Object> toMap(ProjectTask t, List<Long> fileIds,
                                      Map<Long, String> fileNames, Map<Long, String> assigneeNames) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("uid", t.getUid());
        m.put("projectId", t.getProjectId());
        m.put("title", t.getTitle());
        m.put("type", t.getType() == null ? DEFAULT_TYPE : t.getType());
        m.put("priority", t.getPriority() == null ? DEFAULT_PRIORITY : t.getPriority());
        m.put("notes", t.getNotes());
        m.put("dueDate", t.getDueDate());
        m.put("dueTime", t.getDueTime());
        m.put("status", t.getStatus());
        m.put("source", t.getSource());
        m.put("assigneeId", t.getAssigneeId());
        m.put("assigneeName", t.getAssigneeId() == null ? null : assigneeNames.get(t.getAssigneeId()));
        m.put("remindBefore", t.getRemindBefore());
        m.put("fileId", t.getFileId());
        m.put("fileName", t.getFileId() == null ? null : fileNames.get(t.getFileId()));
        List<Map<String, Object>> files = new ArrayList<>(fileIds.size());
        for (Long fid : fileIds) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("fileId", fid);
            f.put("fileName", fileNames.get(fid));
            files.add(f);
        }
        m.put("files", files);
        m.put("createdAt", t.getCreatedAt());
        m.put("updatedAt", t.getUpdatedAt());
        return m;
    }

    // ==================== 新字段校验（dev-board#895） ====================

    /** null/空白 → 默认 DEADLINE；大小写不敏感；不在枚举内拒绝。 */
    private String normalizeType(String type) {
        if (type == null || type.isBlank()) {
            return DEFAULT_TYPE;
        }
        String up = type.trim().toUpperCase();
        if (!TYPES.contains(up)) {
            throw new IllegalArgumentException(LangText.of(
                    "type 只能是 " + String.join("/", TYPES), "type must be one of " + String.join("/", TYPES)));
        }
        return up;
    }

    /** null/空白 → 默认 NORMAL；大小写不敏感；不在枚举内拒绝。 */
    private String normalizePriority(String priority) {
        if (priority == null || priority.isBlank()) {
            return DEFAULT_PRIORITY;
        }
        String up = priority.trim().toUpperCase();
        if (!PRIORITIES.contains(up)) {
            throw new IllegalArgumentException(LangText.of(
                    "priority 只能是 NORMAL 或 HIGH", "priority must be NORMAL or HIGH"));
        }
        return up;
    }

    /** 空白备注存 null；超过列宽拒绝（否则落库时才炸成 500）。 */
    private String normalizeNotes(String notes) {
        if (notes == null || notes.isBlank()) {
            return null;
        }
        if (notes.length() > NOTES_MAX) {
            throw new IllegalArgumentException(LangText.of(
                    "备注不能超过 " + NOTES_MAX + " 字", "Notes must not exceed " + NOTES_MAX + " characters"));
        }
        return notes;
    }

    /** 负责人必须是项目成员或 owner——直接复用 hasReadPermission 的判定（owner ∪ 成员表），不另造。 */
    private void validateAssignee(Long assigneeId, Long projectId) {
        if (assigneeId == null) {
            return;
        }
        if (!projectMemberService.hasReadPermission(projectId, assigneeId)) {
            throw new IllegalArgumentException(LangText.of(
                    "负责人不是该项目成员", "The assignee is not a member of this project"));
        }
    }

    private void validateRemindBefore(Integer remindBefore) {
        if (remindBefore != null && remindBefore < 0) {
            throw new IllegalArgumentException(LangText.of(
                    "remindBefore 不能为负数", "remindBefore must not be negative"));
        }
    }

    /** 去重保序，逐个校验属于项目；null 视为空集合。 */
    private List<Long> normalizeFileIds(List<Long> fileIds, Long projectId) {
        if (fileIds == null || fileIds.isEmpty()) {
            return List.of();
        }
        List<Long> result = new ArrayList<>(new LinkedHashSet<>(
                fileIds.stream().filter(Objects::nonNull).collect(Collectors.toList())));
        for (Long fid : result) {
            validateFileInProject(fid, projectId);
        }
        return result;
    }

    private String asText(Object v, String field) {
        if (v == null) return null;
        if (v instanceof String str) return str;
        throw new IllegalArgumentException(LangText.of(field + " 必须是文本", field + " must be text"));
    }

    private Long asLong(Object v, String field) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(LangText.of(field + " 必须是数字", field + " must be a number"));
        }
    }

    private Integer asInteger(Object v, String field) {
        Long l = asLong(v, field);
        if (l == null) return null;
        if (l > Integer.MAX_VALUE || l < Integer.MIN_VALUE) {
            throw new IllegalArgumentException(LangText.of(field + " 超出范围", field + " is out of range"));
        }
        return l.intValue();
    }

    private List<Long> asLongList(Object v) {
        if (v == null) return List.of();
        if (!(v instanceof Collection<?> c)) {
            throw new IllegalArgumentException(LangText.of("fileIds 必须是数组", "fileIds must be an array"));
        }
        List<Long> result = new ArrayList<>(c.size());
        for (Object o : c) {
            Long l = asLong(o, "fileIds");
            if (l != null) result.add(l);
        }
        return result;
    }

    private LocalDate parseLocalDate(Object v) {
        try {
            return LocalDate.parse(String.valueOf(v));
        } catch (Exception e) {
            throw new IllegalArgumentException(LangText.of("dueDate 格式不合法", "dueDate has an invalid format"));
        }
    }

    private LocalTime parseLocalTime(Object v) {
        try {
            return LocalTime.parse(String.valueOf(v));
        } catch (Exception e) {
            throw new IllegalArgumentException(LangText.of("dueTime 格式不合法", "dueTime has an invalid format"));
        }
    }
}
