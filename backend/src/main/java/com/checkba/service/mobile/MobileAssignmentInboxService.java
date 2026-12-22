// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.model.entity.MobileProjectDir;
import com.checkba.model.entity.Project;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.assignment.AssignmentTexts;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 手机端「待你决定」交办回报服务（dev-board#2509 Slice 3）。
 *
 * <p>两种运行形态共享同一套授权与响应契约：
 * <ul>
 *   <li>桌面本地模式（{@code security.local-mode=true}）：直接读/改本机交办运行表，
 *       完整执行登录态、属主、项目可读、非客户与终态 {@code ACCEPTED} 不可逆校验；</li>
 *   <li>云中转模式（{@code security.local-mode=false}）：不建云端库表、不落盘；通过既有
 *       {@link DesktopStreamService} 门铃与 {@link MobileAssignmentRelayStore} 内存登记簿
 *       实时转发给在线桌面端，桌面端离线或未响应时平静返回 {@code desktopOnline=false} 状态，
 *       绝不伪报「0 条待处理」或抛出 500。</li>
 * </ul>
 */
@Service
@Slf4j
public class MobileAssignmentInboxService {

    public static final String STATUS_ONLINE = "ONLINE";
    public static final String STATUS_OFFLINE = "OFFLINE";
    public static final String STATUS_NO_DESKTOP = "NO_DESKTOP";
    public static final String STATUS_TIMEOUT = "TIMEOUT";
    /** 桌面端不认识这个动作：手机提示更新电脑上的 AI WorkDeck（dev-board#2588）。 */
    public static final String STATUS_UPDATE_REQUIRED = "UPDATE_REQUIRED";

    public static final String NUDGE_KIND = "assignment";
    private static final Set<String> TERMINAL = Set.of(AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.FAILED);
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 100;

    private final boolean localMode;
    private final AssignmentService assignments;
    private final AssistantAssignmentRunRepository runs;
    private final AssistantAssignmentRepository assignmentRepo;
    private final ProjectRepository projects;
    private final AssignmentCost cost;
    private final DesktopStreamService stream;
    private final MobileAssignmentRelayStore relayStore;
    private final MobileDeviceStateRepository deviceStates;
    private final MobileProjectDirRepository projectDirs;
    private final Clock clock;
    private final long waitMillis;

    @Autowired
    public MobileAssignmentInboxService(
            @Value("${security.local-mode:false}") boolean localMode,
            AssignmentService assignments,
            AssistantAssignmentRunRepository runs,
            AssistantAssignmentRepository assignmentRepo,
            ProjectRepository projects,
            AssignmentCost cost,
            DesktopStreamService stream,
            MobileAssignmentRelayStore relayStore,
            MobileDeviceStateRepository deviceStates,
            MobileProjectDirRepository projectDirs) {
        this(localMode, assignments, runs, assignmentRepo, projects, cost,
                stream, relayStore, deviceStates, projectDirs,
                Clock.systemDefaultZone(), MobileAssignmentRelayStore.TTL_MS);
    }

    public MobileAssignmentInboxService(
            boolean localMode,
            AssignmentService assignments,
            AssistantAssignmentRunRepository runs,
            AssistantAssignmentRepository assignmentRepo,
            ProjectRepository projects,
            AssignmentCost cost,
            DesktopStreamService stream,
            MobileAssignmentRelayStore relayStore,
            MobileDeviceStateRepository deviceStates,
            MobileProjectDirRepository projectDirs,
            Clock clock,
            long waitMillis) {
        this.localMode = localMode;
        this.assignments = assignments;
        this.runs = runs;
        this.assignmentRepo = assignmentRepo;
        this.projects = projects;
        this.cost = cost;
        this.stream = stream;
        this.relayStore = relayStore;
        this.deviceStates = deviceStates;
        this.projectDirs = projectDirs;
        this.clock = clock;
        this.waitMillis = waitMillis;
    }

    /** 列出「待你决定」交办回报，可按项目（projectId）和状态（pending / handled / all）筛选。 */
    public Map<String, Object> listInbox(Long userId, Long projectId, String statusFilter, String deviceId, Integer limit) {
        return listInbox(userId, projectId, null, statusFilter, deviceId, limit);
    }

    /** 同上；assistantId 非空时只列这个助理名下的（dev-board#2588）。 */
    public Map<String, Object> listInbox(Long userId, Long projectId, Long assistantId, String statusFilter,
                                         String deviceId, Integer limit) {
        String normalizedFilter = normalizeStatusFilter(statusFilter);
        int boundedLimit = clampLimit(limit);
        if (localMode) {
            return listLocal(userId, projectId, normalizedFilter, boundedLimit, assistantId);
        }
        return listViaRelay(userId, projectId, assistantId, normalizedFilter, deviceId, boundedLimit);
    }

    /** 读取单条交办回报详情。只读，不修改决定状态。 */
    public Map<String, Object> getEntry(Long userId, Long runId, String deviceId) {
        if (runId == null || runId <= 0) {
            throw new IllegalArgumentException(LangText.of("这条回报不存在", "This report doesn't exist"));
        }
        if (localMode) {
            return getEntryLocal(userId, runId);
        }
        return getEntryViaRelay(userId, runId, deviceId);
    }

    /** 对交办回报作出决定（ACCEPTED / IGNORED / PENDING 撤销忽略）。终态 ACCEPTED 不可逆。 */
    public Map<String, Object> decide(Long userId, Long runId, String decision, String deviceId) {
        if (runId == null || runId <= 0) {
            throw new IllegalArgumentException(LangText.of("这条回报不存在", "This report doesn't exist"));
        }
        String normalizedDecision = normalizeDecision(decision);
        if (localMode) {
            return decideLocal(userId, runId, normalizedDecision);
        }
        return decideViaRelay(userId, runId, normalizedDecision, deviceId);
    }

    // ---------------------------------------------------------------- local (desktop)

    /** 一个助理名下的回报（dev-board#2588，仅桌面）：条目与收件箱同形，另带 assistantId。调用方已核对助理属于本人。 */
    public Map<String, Object> listForAssistant(Long userId, Long assistantId, String statusFilter, Integer limit) {
        Map<String, Object> all = listLocal(userId, null, normalizeStatusFilter(statusFilter), clampLimit(limit), assistantId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pendingCount", all.get("pendingCount"));
        out.put("entries", all.get("entries"));
        return out;
    }

    Map<String, Object> listLocal(Long userId, Long projectId, String statusFilter, int limit) {
        return listLocal(userId, projectId, statusFilter, limit, null);
    }

    /** assistantId 非空时只算这个助理名下的（计数与条目都是）。调用方已核对助理属于本人。 */
    Map<String, Object> listLocal(Long userId, Long projectId, String statusFilter, int limit, Long assistantId) {
        if (projectId != null) {
            assignments.requireProject(projectId, userId);
        }
        List<AssistantAssignmentRun> allRuns = runs.findByUserIdAndStatusInOrderByFinishedAtDesc(userId, TERMINAL);
        Map<Long, Boolean> accessCache = new HashMap<>();
        Map<Long, AssistantAssignment> assignmentCache = new HashMap<>();
        Map<Long, String> projectNameCache = new HashMap<>();
        Map<Long, ProjectCount> projectCounts = new LinkedHashMap<>();

        long pendingCount = 0;
        long unreadCount = 0;
        List<Map<String, Object>> filtered = new ArrayList<>();

        for (AssistantAssignmentRun r : allRuns) {
            Long pid = r.getProjectId();
            if (!accessCache.computeIfAbsent(pid, p -> assignments.canUse(p, userId))) {
                continue;
            }
            AssistantAssignment a = assistantId == null ? null : assignmentCache.computeIfAbsent(r.getAssignmentId(),
                    id -> assignmentRepo.findById(id).orElse(null));
            if (assistantId != null && (a == null || !assistantId.equals(a.getAssistantId()))) {
                continue;
            }
            String pName = projectNameCache.computeIfAbsent(pid,
                    p -> projects.findById(p).map(Project::getName).orElse(""));
            boolean isPending = isPendingDecision(r.getDecision());
            if (isPending) pendingCount++;
            if (r.getReadAt() == null) unreadCount++;

            ProjectCount pc = projectCounts.computeIfAbsent(pid, k -> new ProjectCount(pid, pName));
            if (isPending) pc.pendingCount++;

            if (projectId != null && !projectId.equals(pid)) {
                continue;
            }
            if (!matchesFilter(r.getDecision(), statusFilter)) {
                continue;
            }
            if (a == null) {
                a = assignmentCache.computeIfAbsent(r.getAssignmentId(), id -> assignmentRepo.findById(id).orElse(null));
            }
            filtered.add(mobileEntryView(r, a, pName));
        }

        if (cost != null) {
            try {
                cost.refreshRecentAsync();
            } catch (RuntimeException ignored) {
                // 费用刷新异步兜底，不影响列表读取
            }
        }

        List<Map<String, Object>> projectList = new ArrayList<>(projectCounts.size());
        for (ProjectCount pc : projectCounts.values()) {
            Map<String, Object> pm = new LinkedHashMap<>();
            pm.put("projectId", pc.projectId);
            pm.put("projectName", pc.projectName);
            pm.put("pendingCount", pc.pendingCount);
            projectList.add(pm);
        }

        List<Map<String, Object>> page = filtered.size() > limit ? filtered.subList(0, limit) : filtered;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("desktopOnline", true);
        out.put("desktopStatus", STATUS_ONLINE);
        out.put("deviceId", null);
        out.put("deviceName", null);
        out.put("lastSeenAt", null);
        out.put("pendingCount", pendingCount);
        out.put("unreadCount", unreadCount);
        out.put("totalCount", filtered.size());
        out.put("projects", projectList);
        out.put("entries", new ArrayList<>(page));
        return out;
    }

    Map<String, Object> getEntryLocal(Long userId, Long runId) {
        AssistantAssignmentRun r = assignments.requireOwnEntry(runId, userId);
        if (!TERMINAL.contains(r.getStatus())) {
            throw new IllegalArgumentException(LangText.of("这次运行还没结束", "This run hasn't finished yet"));
        }
        if (cost != null && AssistantAssignmentRun.COST_PENDING.equals(r.getCostState())) {
            try {
                cost.settle(r);
                r = assignments.requireOwnEntry(runId, userId);
            } catch (RuntimeException ignored) {
                // 查不到结算照旧显示「结算中」
            }
        }
        AssistantAssignment a = assignmentRepo.findById(r.getAssignmentId()).orElse(null);
        String pName = projects.findById(r.getProjectId()).map(Project::getName).orElse("");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("desktopOnline", true);
        out.put("desktopStatus", STATUS_ONLINE);
        out.put("deviceId", null);
        out.put("deviceName", null);
        out.put("lastSeenAt", null);
        out.put("entry", mobileEntryView(r, a, pName));
        return out;
    }

    Map<String, Object> decideLocal(Long userId, Long runId, String decision) {
        assignments.decide(runId, userId, decision);
        AssistantAssignmentRun r = assignments.requireOwnEntry(runId, userId);
        AssistantAssignment a = assignmentRepo.findById(r.getAssignmentId()).orElse(null);
        String pName = projects.findById(r.getProjectId()).map(Project::getName).orElse("");
        long pendingCount = countPendingLocal(userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("desktopOnline", true);
        out.put("desktopStatus", STATUS_ONLINE);
        out.put("deviceId", null);
        out.put("deviceName", null);
        out.put("lastSeenAt", null);
        out.put("entry", mobileEntryView(r, a, pName));
        out.put("pendingCount", pendingCount);
        return out;
    }

    private long countPendingLocal(Long userId) {
        Map<Long, Boolean> accessCache = new HashMap<>();
        long count = 0;
        for (AssistantAssignmentRun r : runs.findByUserIdAndStatusInOrderByFinishedAtDesc(userId, TERMINAL)) {
            if (!accessCache.computeIfAbsent(r.getProjectId(), p -> assignments.canUse(p, userId))) {
                continue;
            }
            if (isPendingDecision(r.getDecision())) count++;
        }
        return count;
    }

    private Map<String, Object> mobileEntryView(AssistantAssignmentRun r, AssistantAssignment a, String projectName) {
        Map<String, Object> base = assignments.entryView(r);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("assignmentId", r.getAssignmentId());
        m.put("assignmentTitle", base.get("assignmentTitle"));
        m.put("assistantId", base.get("assistantId"));
        m.put("assistantName", base.get("assistantName"));
        m.put("projectId", r.getProjectId());
        m.put("projectName", projectName != null && !projectName.isBlank() ? projectName : base.get("projectName"));
        m.put("title", entryTitle(r, a));
        m.put("status", r.getStatus());
        m.put("decision", r.getDecision() == null ? AssistantAssignmentRun.PENDING : r.getDecision());
        m.put("read", r.getReadAt() != null);
        m.put("did", base.get("did"));
        m.put("needs", base.get("needs"));
        m.put("remarks", base.get("remarks"));
        m.put("outputFile", base.get("outputFile"));
        m.put("triggerLabel", base.get("triggerLabel"));
        m.put("trigger", base.get("trigger"));
        m.put("cost", base.get("cost"));
        m.put("failure", base.get("failure"));
        m.put("pausedAssignment", base.get("pausedAssignment"));
        m.put("stoppedReadingAtLimit", base.get("stoppedReadingAtLimit"));
        m.put("stoppedReadingReason", base.get("stoppedReadingReason"));
        m.put("waitingFiles", base.get("waitingFiles"));
        m.put("unreadableFiles", base.get("unreadableFiles"));
        m.put("outputMode", base.get("outputMode"));
        // 有修订提议的只能在电脑上逐条看：手机据此停用「接受」（dev-board#2588）
        Map<String, Object> revision = null;
        if (r.getPendingRevisionId() != null && base.get("revisionProposal") instanceof Map<?, ?> proposal) {
            revision = new LinkedHashMap<>();
            revision.put("editCount", proposal.get("editCount"));
            revision.put("fileName", proposal.get("fileName"));
        }
        m.put("revisionProposal", revision);
        m.put("nonDestructive", revision == null);
        m.put("canRetry", base.get("canRetry"));
        m.put("createdAt", formatLocalTime(r.getQueuedAt()));
        m.put("finishedAt", formatLocalTime(r.getFinishedAt()));
        return m;
    }

    private static String entryTitle(AssistantAssignmentRun r, AssistantAssignment a) {
        if (AssistantAssignmentRun.FAILED.equals(r.getStatus())) {
            return AssignmentTexts.failureHeading(r.getFailureCode(), r.getFailureMessage());
        }
        if (r.getTitle() != null && !r.getTitle().isBlank()) return r.getTitle();
        if (a != null && a.getTitle() != null && !a.getTitle().isBlank()) return a.getTitle();
        return AssignmentTexts.sourceName();
    }

    private static String formatLocalTime(LocalDateTime value) {
        return value == null ? null : value.toString();
    }

    // ---------------------------------------------------------------- cloud relay

    private Map<String, Object> listViaRelay(Long userId, Long projectId, Long assistantId, String statusFilter,
                                             String requestedDeviceId, int limit) {
        TargetDevice target = resolveTargetDevice(userId, requestedDeviceId);
        if (target == null) {
            return offlineListResponse(STATUS_NO_DESKTOP, null, null, null);
        }
        if (!target.online()) {
            return offlineListResponse(STATUS_OFFLINE, target.deviceId(), target.deviceName(), target.lastSeenAt());
        }
        Map<String, Object> params = new LinkedHashMap<>();
        if (projectId != null) params.put("projectId", projectId);
        if (assistantId != null) params.put("assistantId", assistantId);
        params.put("status", statusFilter);
        params.put("limit", limit);
        RelayOutcome outcome = exchangeWithDesktop(userId, target, "LIST", params);
        if (outcome.timedOut()) {
            return offlineListResponse(STATUS_TIMEOUT, target.deviceId(), target.deviceName(), target.lastSeenAt());
        }
        if (!outcome.ok()) {
            throw new IllegalArgumentException(outcome.error());
        }
        // 不认识助理的旧桌面会忽略 assistantId、把所有回报都给回来：不能当成这个助理的
        if (assistantId != null && !relayStore.knowsAssistants(userId, target.deviceId())) {
            return offlineListResponse(STATUS_UPDATE_REQUIRED, target.deviceId(), target.deviceName(), target.lastSeenAt());
        }
        Map<String, Object> data = new LinkedHashMap<>(outcome.data());
        data.put("desktopOnline", true);
        data.put("desktopStatus", STATUS_ONLINE);
        data.put("deviceId", target.deviceId());
        data.put("deviceName", target.deviceName());
        data.put("lastSeenAt", target.lastSeenAt());
        return data;
    }

    /**
     * 助理的一次中转（dev-board#2588）：桌面不在线、超时或版本太旧时回 empty 加上状态外壳，桌面拒绝时抛
     * {@link MobileAssistantRelayException}。
     */
    Map<String, Object> relayAssistant(Long userId, String requestedDeviceId, String action, Map<String, Object> params,
                                       Map<String, Object> empty) {
        TargetDevice target = resolveTargetDevice(userId, requestedDeviceId);
        if (target == null) return withDesktop(empty, STATUS_NO_DESKTOP, null);
        if (!target.online()) return withDesktop(empty, STATUS_OFFLINE, target);
        RelayOutcome outcome = exchangeWithDesktop(userId, target, action, params);
        if (outcome.timedOut()) {
            // 连着门铃却从没来取过件：是还没有这条中转的旧版本，不是没开着
            return withDesktop(empty, relayStore.everPolled(userId, target.deviceId())
                    ? STATUS_TIMEOUT : STATUS_UPDATE_REQUIRED, target);
        }
        if (MobileAssistantRelayException.UNKNOWN_ACTION.equals(outcome.code())) {
            return withDesktop(empty, STATUS_UPDATE_REQUIRED, target);
        }
        if (!outcome.ok()) throw MobileAssistantRelayException.fromDesktop(outcome.code(), outcome.error());
        return withDesktop(outcome.data(), STATUS_ONLINE, target);
    }

    static Map<String, Object> withDesktop(Map<String, Object> data, String status) {
        return withDesktop(data, status, null);
    }

    private static Map<String, Object> withDesktop(Map<String, Object> data, String status, TargetDevice target) {
        Map<String, Object> out = new LinkedHashMap<>(data);
        out.put("desktopOnline", STATUS_ONLINE.equals(status));
        out.put("desktopStatus", status);
        out.put("deviceId", target == null ? null : target.deviceId());
        out.put("deviceName", target == null ? null : target.deviceName());
        out.put("lastSeenAt", target == null ? null : target.lastSeenAt());
        return out;
    }

    private Map<String, Object> getEntryViaRelay(Long userId, Long runId, String requestedDeviceId) {
        TargetDevice target = resolveTargetDevice(userId, requestedDeviceId);
        if (target == null) {
            return offlineEntryResponse(STATUS_NO_DESKTOP, null, null, null);
        }
        if (!target.online()) {
            return offlineEntryResponse(STATUS_OFFLINE, target.deviceId(), target.deviceName(), target.lastSeenAt());
        }
        RelayOutcome outcome = exchangeWithDesktop(userId, target, "DETAIL", Map.of("runId", runId));
        if (outcome.timedOut()) {
            return offlineEntryResponse(STATUS_TIMEOUT, target.deviceId(), target.deviceName(), target.lastSeenAt());
        }
        if (!outcome.ok()) {
            throw new IllegalArgumentException(outcome.error());
        }
        Map<String, Object> data = new LinkedHashMap<>(outcome.data());
        data.put("desktopOnline", true);
        data.put("desktopStatus", STATUS_ONLINE);
        data.put("deviceId", target.deviceId());
        data.put("deviceName", target.deviceName());
        data.put("lastSeenAt", target.lastSeenAt());
        return data;
    }

    private Map<String, Object> decideViaRelay(Long userId, Long runId, String decision, String requestedDeviceId) {
        TargetDevice target = resolveTargetDevice(userId, requestedDeviceId);
        if (target == null) {
            throw new IllegalArgumentException(LangText.of(
                    "尚未连接桌面端，暂时无法同步这项决定。",
                    "No desktop app is connected yet, so this decision cannot be synced."));
        }
        if (!target.online()) {
            throw new IllegalArgumentException(LangText.of(
                    "桌面端当前未在线，请打开电脑上的 AI WorkDeck 后再试。",
                    "Your desktop app is currently offline. Open AI WorkDeck on your computer and try again."));
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("runId", runId);
        params.put("decision", decision);
        RelayOutcome outcome = exchangeWithDesktop(userId, target, "DECIDE", params);
        if (outcome.timedOut()) {
            throw new IllegalArgumentException(LangText.of(
                    "桌面端暂时没有回应，请确认电脑上的 AI WorkDeck 在线后重试。",
                    "Your desktop app did not respond in time. Check that AI WorkDeck is open and try again."));
        }
        if (!outcome.ok()) {
            throw new IllegalArgumentException(outcome.error());
        }
        Map<String, Object> data = new LinkedHashMap<>(outcome.data());
        data.put("desktopOnline", true);
        data.put("desktopStatus", STATUS_ONLINE);
        data.put("deviceId", target.deviceId());
        data.put("deviceName", target.deviceName());
        data.put("lastSeenAt", target.lastSeenAt());
        return data;
    }

    private record TargetDevice(String deviceId, String deviceName, boolean online, String lastSeenAt) {}

    private TargetDevice resolveTargetDevice(Long userId, String requestedDeviceId) {
        Map<String, DeviceInfo> known = new LinkedHashMap<>();
        if (deviceStates != null) {
            List<MobileDeviceState> rawStates = deviceStates.findByUserId(userId);
            List<MobileDeviceState> states = rawStates == null ? new ArrayList<>() : new ArrayList<>(rawStates);
            states.sort(Comparator.comparing(MobileDeviceState::getLastSeenAt,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            for (MobileDeviceState s : states) {
                if (s.getDeviceId() == null || s.getDeviceId().isBlank()) continue;
                String iso = s.getLastSeenAt() == null ? null : s.getLastSeenAt().atZone(clock.getZone()).toInstant().toString();
                known.putIfAbsent(s.getDeviceId(), new DeviceInfo(s.getDeviceId(), s.getDeviceName(), iso));
            }
        }
        if (projectDirs != null) {
            for (MobileProjectDir dir : projectDirs.findByUserIdOrderByUpdatedAtDesc(userId)) {
                if (dir.getDeviceId() == null || dir.getDeviceId().isBlank()) continue;
                known.compute(dir.getDeviceId(), (id, cur) -> {
                    String name = (cur != null && cur.name != null && !cur.name.isBlank()) ? cur.name : dir.getDeviceName();
                    String lastSeen = cur != null ? cur.lastSeenAt : null;
                    return new DeviceInfo(id, name, lastSeen);
                });
            }
        }

        if (requestedDeviceId != null && !requestedDeviceId.isBlank()) {
            String trimmed = requestedDeviceId.strip();
            boolean online = stream != null && stream.isOnline(userId, trimmed);
            DeviceInfo info = known.get(trimmed);
            if (!online && info == null) {
                return null;
            }
            return new TargetDevice(trimmed, info == null ? null : info.name, online,
                    resolveLastSeen(userId, trimmed, info == null ? null : info.lastSeenAt));
        }

        for (DeviceInfo info : known.values()) {
            if (stream != null && stream.isOnline(userId, info.deviceId)) {
                return new TargetDevice(info.deviceId, info.name, true,
                        resolveLastSeen(userId, info.deviceId, info.lastSeenAt));
            }
        }
        if (!known.isEmpty()) {
            DeviceInfo recent = known.values().iterator().next();
            return new TargetDevice(recent.deviceId, recent.name, false,
                    resolveLastSeen(userId, recent.deviceId, recent.lastSeenAt));
        }
        return null;
    }

    private String resolveLastSeen(Long userId, String deviceId, String fallbackIso) {
        if (stream != null) {
            OptionalLong ms = stream.lastSeenMs(userId, deviceId);
            if (ms.isPresent()) return Instant.ofEpochMilli(ms.getAsLong()).toString();
        }
        return fallbackIso;
    }

    /** code：桌面拒绝时的机器码（可空，见 {@link MobileAssistantRelayException}）。 */
    private record RelayOutcome(boolean ok, boolean timedOut, Map<String, Object> data, String error, String code) {
        RelayOutcome(boolean ok, boolean timedOut, Map<String, Object> data, String error) {
            this(ok, timedOut, data, error, null);
        }
    }

    @SuppressWarnings("unchecked")
    private RelayOutcome exchangeWithDesktop(Long userId, TargetDevice target, String action, Map<String, Object> params) {
        MobileAssignmentRelayStore.Pending pending = relayStore.submit(userId, target.deviceId(), action, params);
        boolean nudged = stream != null && stream.nudge(userId, target.deviceId(), NUDGE_KIND);
        if (!nudged) {
            log.debug("交办手机中转门铃未直达，等待轮询兜底：id={}, action={}", pending.id(), action);
        }
        try {
            Map<String, Object> reply = pending.future().get(waitMillis, TimeUnit.MILLISECONDS);
            if (reply == null) {
                return new RelayOutcome(false, true, Map.of(), null);
            }
            if (Boolean.TRUE.equals(reply.get("timeout"))) {
                return new RelayOutcome(false, true, Map.of(), null);
            }
            if (Boolean.TRUE.equals(reply.get("ok"))) {
                Object rawData = reply.get("data");
                Map<String, Object> data = rawData instanceof Map<?, ?> m
                        ? (Map<String, Object>) m : Map.of();
                return new RelayOutcome(true, false, data, null);
            }
            String err = reply.get("error") instanceof String s && !s.isBlank()
                    ? s
                    : LangText.of("桌面端暂时无法处理该请求，请稍后重试。", "Desktop could not handle the request. Try again later.");
            return new RelayOutcome(false, false, Map.of(), err, reply.get("code") instanceof String c ? c : null);
        } catch (TimeoutException e) {
            return new RelayOutcome(false, true, Map.of(), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new RelayOutcome(false, true, Map.of(), null);
        } catch (ExecutionException e) {
            return new RelayOutcome(false, false, Map.of(),
                    LangText.of("桌面端暂时无法处理该请求，请稍后重试。", "Desktop could not handle the request. Try again later."));
        } finally {
            // B-1：超时或中断时立即摘除挂起请求（0 秒残留），杜绝取消后的 DECIDE 写操作被桌面端滞后取走执行
            relayStore.cancel(pending.id());
        }
    }

    private static Map<String, Object> offlineListResponse(String status, String deviceId, String deviceName, String lastSeenAt) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("desktopOnline", false);
        out.put("desktopStatus", status);
        out.put("deviceId", deviceId);
        out.put("deviceName", deviceName);
        out.put("lastSeenAt", lastSeenAt);
        out.put("pendingCount", null);
        out.put("unreadCount", null);
        out.put("totalCount", 0);
        out.put("projects", List.of());
        out.put("entries", List.of());
        return out;
    }

    private static Map<String, Object> offlineEntryResponse(String status, String deviceId, String deviceName, String lastSeenAt) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("desktopOnline", false);
        out.put("desktopStatus", status);
        out.put("deviceId", deviceId);
        out.put("deviceName", deviceName);
        out.put("lastSeenAt", lastSeenAt);
        out.put("entry", null);
        return out;
    }

    // ---------------------------------------------------------------- helpers

    static String normalizeStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) return "pending";
        String lower = raw.strip().toLowerCase(Locale.ROOT);
        if ("pending".equals(lower) || "handled".equals(lower) || "all".equals(lower)) return lower;
        throw new IllegalArgumentException(LangText.of("筛选状态无效", "Invalid status filter"));
    }

    static String normalizeDecision(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(LangText.of("处理方式无效", "Invalid decision"));
        }
        String upper = raw.strip().toUpperCase(Locale.ROOT);
        if (AssistantAssignmentRun.ACCEPTED.equals(upper)
                || AssistantAssignmentRun.IGNORED.equals(upper)
                || AssistantAssignmentRun.PENDING.equals(upper)) {
            return upper;
        }
        throw new IllegalArgumentException(LangText.of("处理方式无效", "Invalid decision"));
    }

    static int clampLimit(Integer limit) {
        if (limit == null) return DEFAULT_LIMIT;
        return Math.max(1, Math.min(MAX_LIMIT, limit));
    }

    private static boolean isPendingDecision(String decision) {
        return decision == null || AssistantAssignmentRun.PENDING.equals(decision);
    }

    private static boolean matchesFilter(String decision, String filter) {
        return switch (filter) {
            case "pending" -> isPendingDecision(decision);
            case "handled" -> AssistantAssignmentRun.ACCEPTED.equals(decision)
                    || AssistantAssignmentRun.IGNORED.equals(decision);
            default -> true;
        };
    }

    private static final class ProjectCount {
        final Long projectId;
        final String projectName;
        long pendingCount;

        ProjectCount(Long projectId, String projectName) {
            this.projectId = projectId;
            this.projectName = projectName;
        }
    }

    private record DeviceInfo(String deviceId, String name, String lastSeenAt) {}
}
