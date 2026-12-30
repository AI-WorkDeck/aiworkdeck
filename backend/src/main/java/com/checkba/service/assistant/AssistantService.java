// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.User;
import com.checkba.model.entity.UserAssistant;
import com.checkba.model.entity.UserAssistantMatter;
import com.checkba.model.entity.UserAssistantMemory;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserAssistantMatterRepository;
import com.checkba.repository.UserAssistantMemoryRepository;
import com.checkba.repository.UserAssistantRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectService;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 助理（dev-board#2588）：本人名下的助理、负责范围、记忆，以及交办按助理的归属与汇总。
 * 接口契约见 docs/superpowers/specs/2026-12-22-assistants-api-contract.md。
 * 写操作都在用户行锁里做（{@link #locked}），同一用户的并发请求不会建出两个默认助理，也不会把刚删的写回来。
 */
@Service
@Slf4j
public class AssistantService {
    public static final int MAX_NAME = 40;
    public static final int MAX_AVATAR = 32;
    public static final int MAX_PERSONA = 4000;
    public static final int MAX_MEMORY = 500;
    private static final String DEFAULT_TONE = "pine";
    private static final Pattern AVATAR = Pattern.compile("(?:pine|slate|sand|plum|ink):(\\X)");
    private static final Pattern FIRST_GLYPH = Pattern.compile("\\X");

    private final UserAssistantRepository assistants;
    private final UserAssistantMatterRepository matters;
    private final UserAssistantMemoryRepository memories;
    private final AssistantAssignmentRepository assignments;
    private final AssistantAssignmentRunRepository runs;
    private final ProjectRepository projects;
    private final UserRepository users;
    private final ProjectService projectService;
    private final AssignmentService assignmentService;
    private final AssignmentCost cost;
    private final TransactionTemplate tx;
    /** 编排器经 AssistantChatPolicy 要用本服务，这一侧惰性注入。 */
    private AssistantChats chats;

    @Autowired
    public void setChats(@Lazy AssistantChats chats) {
        this.chats = chats;
    }

    @Autowired
    public AssistantService(UserAssistantRepository assistants, UserAssistantMatterRepository matters,
                            UserAssistantMemoryRepository memories, AssistantAssignmentRepository assignments,
                            AssistantAssignmentRunRepository runs, ProjectRepository projects, UserRepository users,
                            ProjectService projectService, AssignmentService assignmentService, AssignmentCost cost,
                            PlatformTransactionManager transactions) {
        this.assistants = assistants;
        this.matters = matters;
        this.memories = memories;
        this.assignments = assignments;
        this.runs = runs;
        this.projects = projects;
        this.users = users;
        this.projectService = projectService;
        this.assignmentService = assignmentService;
        this.cost = cost;
        this.tx = new TransactionTemplate(transactions);
    }

    // ---------------------------------------------------------------- default assistant and migration

    /**
     * 保证用户有一个默认助理，并把他还没有归属的交办（含已删除的，以及归属的助理已不在的）都归给它。幂等；并发时后到的在用户行锁上等，再读到同一个。
     */
    public UserAssistant ensureDefault(Long userId) {
        UserAssistant existing = findDefault(userId).orElse(null);
        if (existing == null) {
            // The owner lock serializes creators, including when no assistant row exists yet.
            // Re-read with FOR UPDATE: H2 can otherwise reuse the empty result from before the wait.
            existing = locked(userId, () -> assistants.findTopByUserIdAndIsDefaultTrueAndDeletedFalseOrderByIdAsc(userId)
                    .orElseGet(() -> insert(userId,
                    AssistantTemplates.defaultName(), null, AssistantTemplates.BLANK,
                    AssistantTemplates.persona(AssistantTemplates.BLANK), true, true)));
        }
        assignments.adoptUnassigned(userId, existing.getId());
        return withHome(existing);
    }

    /** 自有工作区被删掉了就重建一个，否则这个助理再也不能对话；旧对话不恢复。 */
    private UserAssistant withHome(UserAssistant a) {
        if (projects.existsById(a.getHomeProjectId())) return a;
        Long userId = a.getUserId();
        return locked(userId, () -> {
            requireOwn(userId, a.getId());   // 助理是真删的：连同工作区一起没了的，不能替它再建一个
            Long home = assistants.homeProjectIdOf(a.getId());
            if (home == null || !projects.existsById(home)) home = projectService.createAssistantWorkspace(userId).getId();
            // 并发的另一个请求已补好时写回的是同一个值；更新会清掉会话里的旧实体，下面读到的是新的
            assistants.updateHomeProject(a.getId(), home);
            return requireOwn(userId, a.getId());
        });
    }

    private Optional<UserAssistant> findDefault(Long userId) {
        return assistants.findFirstByUserIdAndIsDefaultTrueAndDeletedFalseOrderByIdAsc(userId);
    }

    /** 在一个事务里先锁住用户行再做。客户身份没有助理。 */
    private <T> T locked(Long userId, Supplier<T> body) {
        return tx.execute(status -> {
            User user = userId == null ? null : users.lockStorageOwner(userId).orElse(null);
            if (user == null) {
                throw new IllegalArgumentException(LangText.of("用户不存在", "User not found"));
            }
            if ("CLIENT".equalsIgnoreCase(user.getRole())) {
                throw new IllegalArgumentException(LangText.of("客户账号不能使用助理", "Assistants aren't available to client accounts"));
            }
            return body.get();
        });
    }

    private UserAssistant insert(Long userId, String name, String avatar, String templateKey, String persona,
                                 boolean isDefault, boolean coversAll) {
        LocalDateTime now = now();
        UserAssistant a = new UserAssistant();
        a.setUserId(userId);
        a.setName(name);
        a.setAvatar(avatar);
        a.setTemplateKey(templateKey);
        a.setPersona(persona);
        a.setIsDefault(isDefault);
        a.setCoversAll(coversAll);
        a.setHomeProjectId(projectService.createAssistantWorkspace(userId).getId());
        a.setCreatedAt(now);
        a.setUpdatedAt(now);
        return assistants.save(a);
    }

    // ---------------------------------------------------------------- lookups (also used by the chat engine)

    public UserAssistant requireOwn(Long userId, Long assistantId) {
        return (assistantId == null || userId == null ? Optional.<UserAssistant>empty()
                : assistants.findByIdAndUserIdAndDeletedFalse(assistantId, userId))
                .orElseThrow(() -> new AssistantException(404, LangText.of("这个助理不存在", "This assistant doesn't exist")));
    }

    /** 同上，并保证它的自有工作区还在：要用它对话时走这个。 */
    public UserAssistant requireOwnForChat(Long userId, Long assistantId) {
        return withHome(requireOwn(userId, assistantId));
    }

    /** 这个项目是哪个助理的自有工作区；不是助理工作区、或助理已删除时为空。 */
    public Optional<UserAssistant> findByHomeProject(Long projectId) {
        return projectId == null ? Optional.empty() : assistants.findFirstByHomeProjectIdAndDeletedFalse(projectId);
    }

    /** 交办归属的助理；没有归属、或归属的助理已删除时算默认助理（还没有默认助理时为空）。只读。 */
    public Optional<UserAssistant> findForAssignment(AssistantAssignment a) {
        if (a == null || a.getUserId() == null) return Optional.empty();
        Optional<UserAssistant> own = a.getAssistantId() == null ? Optional.empty()
                : assistants.findByIdAndUserIdAndDeletedFalse(a.getAssistantId(), a.getUserId());
        return own.isPresent() ? own : findDefault(a.getUserId());
    }

    /** 负责该案件的助理；多于一个、或一个都没有时是默认助理（没有就建）。 */
    public UserAssistant resolveForMatter(Long userId, Long projectId) {
        ensureDefault(userId);
        return findForMatter(userId, projectId).orElseThrow();
    }

    /** 同 {@link #resolveForMatter}，但只读：没有默认助理时不建，可能为空。 */
    public Optional<UserAssistant> findForMatter(Long userId, Long projectId) {
        Set<Long> listed = matters.findByProjectId(projectId).stream()
                .map(UserAssistantMatter::getAssistantId).collect(Collectors.toSet());
        List<UserAssistant> covering = assistants.findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(userId).stream()
                .filter(a -> a.getCoversAll() || listed.contains(a.getId())).toList();
        return covering.size() == 1 ? Optional.of(covering.get(0)) : findDefault(userId);
    }

    /** 助理此刻负责、且本人仍可用的案件（逐次核对权限，已删除或失去权限的自然不在内）。 */
    public List<Project> coveredMatters(UserAssistant a) {
        List<Project> usable = usableMatters(a.getUserId());
        if (a.getCoversAll()) return usable;
        Set<Long> listed = listedProjectIds(a.getId());
        return usable.stream().filter(p -> listed.contains(p.getId())).toList();
    }

    public boolean covers(UserAssistant a, Long projectId) {
        if (projectId == null || !assignmentService.canUse(projectId, a.getUserId())) return false;
        Project p = projects.findById(projectId).orElse(null);
        return p != null && !p.isHiddenWorkspace()
                && (a.getCoversAll() || matters.existsByAssistantIdAndProjectId(a.getId(), projectId));
    }

    public List<UserAssistantMemory> memories(Long assistantId) {
        return memories.findByAssistantIdAndDeletedFalseOrderByCreatedAtDescIdDesc(assistantId);
    }

    /** 本人可用的案件：项目列表（不含隐藏工作区）里能读、且不是客户身份的。 */
    private List<Project> usableMatters(Long userId) {
        return projectService.getUserProjects(userId).stream()
                .filter(p -> assignmentService.canUse(p.getId(), userId)).toList();
    }

    private Set<Long> listedProjectIds(Long assistantId) {
        return matters.findByAssistantId(assistantId).stream()
                .map(UserAssistantMatter::getProjectId).collect(Collectors.toSet());
    }

    // ---------------------------------------------------------------- create / edit / delete

    /** persona 为空（没传）时用模板的设定；coversAll 没传时，给了案件就只负责那些，否则负责全部。 */
    public UserAssistant create(Long userId, String name, String avatar, String templateKey, String persona,
                                Boolean coversAll, Collection<Long> projectIds) {
        String cleanName = cleanName(name);
        String cleanAvatar = cleanAvatar(avatar);
        String template = templateKey == null || templateKey.isBlank() ? AssistantTemplates.BLANK : templateKey.strip();
        if (!AssistantTemplates.KEYS.contains(template)) {
            throw new IllegalArgumentException(LangText.of("模板不存在", "Unknown template"));
        }
        String cleanPersona = persona == null ? AssistantTemplates.persona(template) : cleanPersona(persona);
        boolean all = coversAll != null ? coversAll : projectIds == null || projectIds.isEmpty();
        Set<Long> scope = all ? Set.of() : requireUsable(userId, projectIds);
        return locked(userId, () -> {
            UserAssistant a = insert(userId, cleanName, cleanAvatar, template, cleanPersona, false, all);
            saveScope(a.getId(), scope);
            return a;
        });
    }

    /** 只改传了的（null = 不动）。 */
    public UserAssistant update(Long userId, Long id, String name, String avatar, String persona) {
        String cleanName = name == null ? null : cleanName(name);
        String cleanAvatar = cleanAvatar(avatar);
        String cleanPersona = persona == null ? null : cleanPersona(persona);
        return locked(userId, () -> {
            requireOwn(userId, id);
            assistants.updateProfile(id, cleanName, cleanAvatar, cleanPersona, now());
            return requireOwn(userId, id);
        });
    }

    /**
     * 删助理：先停掉它正在跑的对话；每件交办转给此刻负责那个案件的助理，没有恰好一个负责的就归默认助理；然后真删——
     * 记忆、负责范围、助理本身，连同自有工作区里的对话、文件与磁盘目录。返回转走的未删除交办数。
     */
    public long delete(Long userId, Long id) {
        Long home = requireDeletable(userId, id).getHomeProjectId();
        chats.stop(home);
        long handed = locked(userId, () -> {
            requireDeletable(userId, id);
            long moved = assignments.countByAssistantIdAndStateNot(id, AssistantAssignment.DELETED);
            matters.deleteByAssistantId(id);
            memories.deleteByAssistantId(id);
            assistants.deleteRow(id);
            handOver(userId, id);
            // 剩下的（没有人负责那个案件）归默认助理，不能指向已经不在的助理。ensureDefault 会收走这种交办，必须在后
            assignments.moveAll(id, ensureDefault(userId).getId());
            projectService.deleteAssistantWorkspace(home);
            return moved;
        });
        // 收尾之后、提交之前才起跑的那一轮：提交之后再起跑的会被编排器自己的闸拒绝
        chats.cancelAll(home);
        try {
            projectService.purgeDeletedAssistantWorkspace(home);
        } catch (RuntimeException e) {
            // 助理已经删掉了，不能因为补清失败就报「删除失败」
            log.warn("Could not clear late rows of deleted assistant workspace {}: {}", home, e.getClass().getSimpleName());
        }
        return handed;
    }

    private UserAssistant requireDeletable(Long userId, Long id) {
        UserAssistant a = requireOwn(userId, id);
        if (a.getIsDefault()) {
            throw new AssistantException(409, LangText.of("默认助理不能删除", "The default assistant can't be deleted"));
        }
        return a;
    }

    private record HandOver(long count, List<String> names, boolean toDefault) {}

    /**
     * 这个助理已不负责的案件，里面的交办转给此刻负责它的助理（{@link #findForMatter}）；接手的也不负责（或本人已用不了
     * 这个案件）就留在原处。只写 assistant_id。返回转走的未删除交办数与接手的助理名。
     */
    private HandOver handOver(Long userId, Long from) {
        UserAssistant current = assistants.findByIdAndUserIdAndDeletedFalse(from, userId).orElse(null);
        long count = 0;
        Set<String> names = new LinkedHashSet<>();
        boolean toDefault = false;
        for (Long projectId : assignments.findProjectIdsOf(from)) {
            if (current != null && covers(current, projectId)) continue;
            UserAssistant to = findForMatter(userId, projectId).orElse(null);
            if (to == null || to.getId().equals(from) || !covers(to, projectId)) continue;
            long live = assignments.countByAssistantIdAndProjectIdAndStateNot(from, projectId, AssistantAssignment.DELETED);
            assignments.moveMatter(from, projectId, to.getId());
            if (live == 0) continue;
            count += live;
            names.add(to.getName());
            toDefault |= Boolean.TRUE.equals(to.getIsDefault());
        }
        return new HandOver(count, List.copyOf(names), toDefault);
    }

    // ---------------------------------------------------------------- matters

    public Map<String, Object> mattersView(Long userId, Long id) {
        UserAssistant a = requireOwn(userId, id);
        Set<Long> listed = a.getCoversAll() ? Set.of() : listedProjectIds(id);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Project p : usableMatters(userId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("projectId", p.getId());
            m.put("name", p.getName());
            m.put("covered", a.getCoversAll() || listed.contains(p.getId()));
            m.put("writable", assignmentService.canWrite(p.getId(), userId));
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("coversAll", a.getCoversAll());
        out.put("matters", rows);
        return out;
    }

    /** 回包同 {@link #mattersView}，另加 movedAssignments / movedTo / movedToDefault：因此转走的交办数、接手的助理名、其中有没有默认助理。 */
    public Map<String, Object> setMatters(Long userId, Long id, Boolean coversAll, Collection<Long> projectIds) {
        requireOwn(userId, id);
        boolean all = Boolean.TRUE.equals(coversAll);
        if (!all && projectIds == null) {
            throw new IllegalArgumentException(LangText.of("请选择负责的案件", "Choose the matters this assistant handles"));
        }
        Set<Long> scope = all ? Set.of() : requireUsable(userId, projectIds);
        HandOver handed = locked(userId, () -> {
            requireOwn(userId, id);
            assistants.updateCoversAll(id, all, now());
            saveScope(id, scope);
            return handOver(userId, id);
        });
        Map<String, Object> out = mattersView(userId, id);
        out.put("movedAssignments", handed.count());
        out.put("movedTo", handed.names());
        out.put("movedToDefault", handed.toDefault());
        return out;
    }

    private Set<Long> requireUsable(Long userId, Collection<Long> projectIds) {
        Set<Long> wanted = projectIds == null ? Set.of() : new LinkedHashSet<>(projectIds);
        Set<Long> usable = usableMatters(userId).stream().map(Project::getId).collect(Collectors.toSet());
        if (!usable.containsAll(wanted)) {
            throw new IllegalArgumentException(LangText.of("所选案件里有你无权使用的，请刷新后重选",
                    "One of the selected matters isn't available to you. Refresh and choose again"));
        }
        return wanted;
    }

    /** 只删多的、只加少的：先删后插同一对会撞唯一约束。 */
    private void saveScope(Long assistantId, Set<Long> wanted) {
        List<UserAssistantMatter> current = matters.findByAssistantId(assistantId);
        matters.deleteAll(current.stream().filter(m -> !wanted.contains(m.getProjectId())).toList());
        Set<Long> missing = new LinkedHashSet<>(wanted);
        current.forEach(m -> missing.remove(m.getProjectId()));
        for (Long projectId : missing) {
            UserAssistantMatter m = new UserAssistantMatter();
            m.setAssistantId(assistantId);
            m.setProjectId(projectId);
            m.setCreatedAt(now());
            matters.save(m);
        }
    }

    // ---------------------------------------------------------------- memories

    /** sourceConversationId：在哪段对话里记下的；用户自己写的为空。 */
    public UserAssistantMemory addMemory(Long userId, Long assistantId, String text, String sourceConversationId) {
        String clean = cleanMemory(text);
        return locked(userId, () -> {
            requireOwn(userId, assistantId);
            UserAssistantMemory m = new UserAssistantMemory();
            m.setAssistantId(assistantId);
            m.setText(clean);
            m.setSourceConversationId(sourceConversationId);
            m.setCreatedAt(now());
            m.setUpdatedAt(m.getCreatedAt());
            return memories.save(m);
        });
    }

    /** 对话里记一条（dev-board#2588 S2）：已有一字不差的同一条就返回它，不重复写。 */
    public UserAssistantMemory remember(Long userId, Long assistantId, String text, String conversationId) {
        String clean = cleanMemory(text);
        return locked(userId, () -> memories(assistantId).stream().filter(m -> clean.equals(m.getText())).findFirst()
                .orElseGet(() -> addMemory(userId, assistantId, clean, conversationId)));
    }

    public UserAssistantMemory updateMemory(Long userId, Long assistantId, Long memoryId, String text) {
        String clean = cleanMemory(text);
        return locked(userId, () -> {
            UserAssistantMemory m = requireMemory(userId, assistantId, memoryId);
            m.setText(clean);
            m.setUpdatedAt(now());
            return memories.save(m);
        });
    }

    /** 「忘记」就是删掉这一行；界面上的撤销是重新记一条。 */
    public void deleteMemory(Long userId, Long assistantId, Long memoryId) {
        locked(userId, () -> {
            memories.delete(requireMemory(userId, assistantId, memoryId));
            return null;
        });
    }

    private UserAssistantMemory requireMemory(Long userId, Long assistantId, Long memoryId) {
        requireOwn(userId, assistantId);
        return memories.findByIdAndAssistantIdAndDeletedFalse(memoryId, assistantId)
                .orElseThrow(() -> new AssistantException(404, LangText.of("这条记忆不存在", "This memory doesn't exist")));
    }

    // ---------------------------------------------------------------- assignments

    /** 助理名下未删除、本人仍可用其案件的交办，新的在前。 */
    public List<Map<String, Object>> assignmentsView(Long userId, Long id) {
        requireOwn(userId, id);
        Map<Long, String> names = usableMatters(userId).stream().collect(Collectors.toMap(Project::getId, Project::getName));
        List<Map<String, Object>> out = new ArrayList<>();
        for (AssistantAssignment a : assignments.findByAssistantIdAndUserIdAndStateNotOrderByCreatedAtDesc(
                id, userId, AssistantAssignment.DELETED)) {
            if (!names.containsKey(a.getProjectId())) continue;
            Map<String, Object> view = assignmentService.assignmentView(a);
            view.put("projectName", names.get(a.getProjectId()));
            out.add(view);
        }
        return out;
    }

    // ---------------------------------------------------------------- views

    /** 首次调用时建默认助理并完成迁移。 */
    public Map<String, Object> listView(Long userId) {
        ensureDefault(userId);
        List<UserAssistant> own = assistants.findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(userId).stream()
                .map(this::withHome).toList();
        Totals totals = totals(userId, own);
        List<Map<String, Object>> rows = own.stream().map(a -> view(a, totals)).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assistants", rows);
        out.put("pendingTotal", rows.stream().mapToLong(r -> (Long) r.get("pendingCount")).sum());
        return out;
    }

    public Map<String, Object> detailView(Long userId, Long id) {
        UserAssistant a = withHome(requireOwn(userId, id));
        Map<String, Object> m = view(a, totals(userId, List.of(a)));
        m.put("persona", a.getPersona() == null ? "" : a.getPersona());
        return m;
    }

    private record Totals(Map<Long, Long> matters, Map<Long, Long> pending, Map<Long, Long> running, Map<Long, Long> active,
                          Map<Long, AssignmentCost.Money> spent) {}

    /** 一次把几个助理的数都查出来：每样一条查询，不逐个助理、逐件交办查。 */
    private Totals totals(Long userId, List<UserAssistant> own) {
        Set<Long> usable = usableMatters(userId).stream().map(Project::getId).collect(Collectors.toSet());
        Map<Long, Set<Long>> listed = new HashMap<>();
        for (UserAssistantMatter m : matters.findByAssistantIdIn(own.stream().map(UserAssistant::getId).toList())) {
            if (usable.contains(m.getProjectId())) {
                listed.computeIfAbsent(m.getAssistantId(), k -> new HashSet<>()).add(m.getProjectId());
            }
        }
        Map<Long, Long> matterCounts = new HashMap<>();
        for (UserAssistant a : own) {
            matterCounts.put(a.getId(), (long) (a.getCoversAll() ? usable : listed.getOrDefault(a.getId(), Set.of())).size());
        }
        Map<Long, Long> pending = new HashMap<>();
        Map<Long, Long> running = new HashMap<>();
        for (Object[] row : runs.countByAssistantAndProject(userId)) {
            if (row[0] == null || !usable.contains((Long) row[1])) continue;
            pending.merge((Long) row[0], ((Number) row[2]).longValue(), Long::sum);
            running.merge((Long) row[0], ((Number) row[3]).longValue(), Long::sum);
        }
        List<AssistantAssignment> all = assignments.findByUserId(userId);
        Map<Long, Long> active = all.stream()
                .filter(a -> a.getAssistantId() != null && usable.contains(a.getProjectId()))
                .filter(a -> AssistantAssignment.ACTIVE.equals(a.getState()))
                .collect(Collectors.groupingBy(AssistantAssignment::getAssistantId, Collectors.counting()));
        return new Totals(matterCounts, pending, running, active, cost.monthSpentByAssistant(userId, all, now()));
    }

    private Map<String, Object> view(UserAssistant a, Totals t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("name", a.getName());
        m.put("avatar", a.getAvatar() != null ? a.getAvatar() : DEFAULT_TONE + ":" + firstGlyph(a.getName()));
        m.put("templateKey", a.getTemplateKey());
        m.put("isDefault", a.getIsDefault());
        m.put("coversAll", a.getCoversAll());
        m.put("homeProjectId", a.getHomeProjectId());
        m.put("matterCount", t.matters().getOrDefault(a.getId(), 0L));
        m.put("pendingCount", t.pending().getOrDefault(a.getId(), 0L));
        m.put("runningCount", t.running().getOrDefault(a.getId(), 0L));
        m.put("activeAssignmentCount", t.active().getOrDefault(a.getId(), 0L));
        AssignmentCost.Money spent = t.spent().get(a.getId());
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("cents", spent == null ? 0L : spent.cents());
        s.put("currency", spent == null ? cost.accountCurrency() : spent.currency());
        s.put("pending", spent != null && spent.pending());
        s.put("estimate", spent != null && spent.estimate());
        s.put("unknown", spent != null && spent.unknown());
        m.put("monthSpent", s);
        m.put("createdAt", a.getCreatedAt());
        m.put("updatedAt", a.getUpdatedAt());
        return m;
    }

    public static Map<String, Object> memoryView(UserAssistantMemory memory) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", memory.getId());
        m.put("text", memory.getText());
        m.put("createdAt", memory.getCreatedAt());
        m.put("updatedAt", memory.getUpdatedAt());
        m.put("fromChat", memory.getSourceConversationId() != null);
        return m;
    }

    // ---------------------------------------------------------------- input

    private static String cleanName(String raw) {
        String name = raw == null ? "" : raw.replaceAll("\\s+", " ").strip();
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw new IllegalArgumentException(LangText.of("名字不能为空，也不能超过 40 字",
                    "The name can't be empty or longer than 40 characters"));
        }
        return name;
    }

    /** 没传为 null（显示时取名字首字）。 */
    private static String cleanAvatar(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String avatar = raw.strip();
        Matcher m = AVATAR.matcher(avatar);
        if (avatar.length() > MAX_AVATAR || !m.matches() || m.group(1).isBlank()) {
            throw new IllegalArgumentException(LangText.of("头像无效", "Invalid avatar"));
        }
        return avatar;
    }

    private static String cleanPersona(String raw) {
        String persona = raw.strip();
        if (persona.length() > MAX_PERSONA) {
            throw new IllegalArgumentException(LangText.of("设定不能超过 4000 字",
                    "The profile can't be longer than 4,000 characters"));
        }
        return persona;
    }

    private static String cleanMemory(String raw) {
        String text = raw == null ? "" : raw.strip();
        if (text.isEmpty() || text.length() > MAX_MEMORY) {
            throw new IllegalArgumentException(LangText.of("记忆不能为空，也不能超过 500 字",
                    "A memory can't be empty or longer than 500 characters"));
        }
        return text;
    }

    private static String firstGlyph(String name) {
        Matcher m = FIRST_GLYPH.matcher(name);
        return m.find() ? m.group() : "";
    }

    private static LocalDateTime now() {
        return LocalDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }
}
