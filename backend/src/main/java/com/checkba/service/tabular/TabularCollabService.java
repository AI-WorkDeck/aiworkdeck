// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.ExtractionRun;
import com.checkba.model.entity.PluginDocEntry;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.TabularAuditEvent;
import com.checkba.model.entity.TabularCellComment;
import com.checkba.model.entity.TabularRowAssignment;
import com.checkba.model.entity.User;
import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TabularAuditEventRepository;
import com.checkba.repository.TabularCellCommentRepository;
import com.checkba.repository.TabularRowAssignmentRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LangText;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.evidence.Ulid;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginDocService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Tabular Review collaboration service (dev-board#2558):
 * <ul>
 *   <li>Per-row lawyer assignments (single &amp; batch, validated against active non-CLIENT project members).</li>
 *   <li>Cell-level threaded comments (post, reply, resolve/reopen, counts).</li>
 *   <li>Append-only immutable audit log (AI extractions, reruns, lawyer confirms/edits, lock/unlock, risk flags, assignee changes).</li>
 *   <li>Server-side lock enforcement so locked cells are never overwritten by reruns.</li>
 * </ul>
 */
@Service
@Slf4j
public class TabularCollabService implements TabularAuditHook, PluginDocService.TableDeletionListener {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    public static final int MAX_COMMENT_LENGTH = 4_000;
    public static final int MAX_BATCH_ASSIGN = 500;
    public static final int DEFAULT_AUDIT_LIMIT = 100;
    public static final int MAX_AUDIT_LIMIT = 500;

    private static final Pattern COL_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Set<String> LAWYER_AUDIT_TYPES = Set.of(
            TabularAuditEvent.LAWYER_CONFIRMED,
            TabularAuditEvent.LAWYER_UNCONFIRMED,
            TabularAuditEvent.LAWYER_EDITED,
            TabularAuditEvent.CELL_LOCKED,
            TabularAuditEvent.CELL_UNLOCKED,
            TabularAuditEvent.RISK_FLAG_CHANGED
    );
    private static final ObjectMapper JSON = new ObjectMapper();

    private final PluginDocService docService;
    private final PluginDocEntryRepository docEntries;
    private final ProjectMemberService memberService;
    private final ProjectMemberRepository memberRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final TabularRowAssignmentRepository assignments;
    private final TabularCellCommentRepository comments;
    private final TabularAuditEventRepository auditEvents;
    private TabularNotificationService notifications;

    @org.springframework.beans.factory.annotation.Autowired
    public void setNotifications(TabularNotificationService notifications) { this.notifications = notifications; }

    private boolean localMode = false;
    private String publicBaseUrl = "";

    public TabularCollabService(PluginDocService docService,
                                PluginDocEntryRepository docEntries,
                                ProjectMemberService memberService,
                                ProjectMemberRepository memberRepository,
                                ProjectRepository projectRepository,
                                UserRepository userRepository,
                                TabularRowAssignmentRepository assignments,
                                TabularCellCommentRepository comments,
                                TabularAuditEventRepository auditEvents) {
        this.docService = docService;
        this.docEntries = docEntries;
        this.memberService = memberService;
        this.memberRepository = memberRepository;
        this.projectRepository = projectRepository;
        this.userRepository = userRepository;
        this.assignments = assignments;
        this.comments = comments;
        this.auditEvents = auditEvents;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDeploymentMode(
            @org.springframework.beans.factory.annotation.Value("${security.local-mode:false}") boolean localMode,
            @org.springframework.beans.factory.annotation.Value("${app.public-base-url:}") String publicBaseUrl) {
        this.localMode = localMode;
        this.publicBaseUrl = publicBaseUrl == null ? "" : publicBaseUrl.trim().replaceAll("/+$", "");
    }

    // ------------------------------------------------------------------ members & permissions

    /**
     * Lists active non-CLIENT project members eligible for row assignment, plus caller capabilities.
     * Excludes phone/email/username; returns only userId, displayName, role, owner, isCurrentUser.
     */
    public Map<String, Object> listAssignableMembers(Long projectId, Long callerUserId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> PluginBridgeException.notFound(LangText.of("项目不存在", "Project not found")));
        List<ProjectMember> rows = memberRepository.findByProjectId(projectId);
        Set<Long> ids = new LinkedHashSet<>();
        if (project.getUserId() != null) ids.add(project.getUserId());
        for (ProjectMember m : rows) {
            if (m.getRole() != null && m.getRole().startsWith("CLIENT")) continue;
            ids.add(m.getUserId());
        }
        Map<Long, User> userById = new HashMap<>();
        for (User u : userRepository.findAllById(ids)) userById.put(u.getId(), u);

        Map<Long, String> roleByUser = new LinkedHashMap<>();
        if (project.getUserId() != null) roleByUser.put(project.getUserId(), "OWNER");
        for (ProjectMember m : rows) {
            if (m.getRole() != null && m.getRole().startsWith("CLIENT")) continue;
            roleByUser.putIfAbsent(m.getUserId(), m.getRole());
        }

        List<Map<String, Object>> members = new ArrayList<>();
        for (Map.Entry<Long, String> entry : roleByUser.entrySet()) {
            Long uid = entry.getKey();
            User u = userById.get(uid);
            if (u != null && "CLIENT".equalsIgnoreCase(u.getRole())) continue;
            if (u == null && accountNames != null && accountNames.gone(uid)) continue; // nothing can be given to a closed account
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("userId", uid);
            item.put("displayName", displayNameOf(u, uid));
            item.put("role", entry.getValue());
            item.put("owner", Objects.equals(project.getUserId(), uid));
            item.put("isCurrentUser", Objects.equals(callerUserId, uid));
            members.add(item);
        }

        boolean canWrite = memberService.hasWritePermission(projectId, callerUserId);
        boolean admin = isProjectAdmin(project, callerUserId);
        boolean shareSupported = !localMode;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currentUserId", callerUserId);
        out.put("canWrite", canWrite);
        out.put("canShare", admin && shareSupported);
        out.put("shareUnavailableReason", admin && !shareSupported ? "local_mode" : null);
        out.put("members", members);
        return out;
    }

    public boolean isProjectAdmin(Long projectId, Long userId) {
        if (projectId == null || userId == null) return false;
        if (memberService.isClient(projectId, userId)) return false;
        Project project = projectRepository.findById(projectId).orElse(null);
        return isProjectAdmin(project, userId);
    }

    /** False once the case has been deleted; the external share links ask this before showing anything. */
    boolean projectExists(Long projectId) {
        return projectId != null && projectRepository.existsById(projectId);
    }

    private boolean isProjectAdmin(Project project, Long userId) {
        if (project == null || userId == null) return false;
        if (memberService.isClient(project.getId(), userId)) return false;
        if (Objects.equals(project.getUserId(), userId)) return true;
        return memberRepository.findByProjectIdAndUserId(project.getId(), userId)
                .map(m -> "ADMIN".equals(m.getRole()))
                .orElse(false);
    }

    // ------------------------------------------------------------------ row assignments

    public Map<String, Object> listAssignments(String pluginId, Long projectId, String tableRef) {
        docService.require(pluginId, projectId, tableRef);
        List<TabularRowAssignment> rows = assignments.findByPluginIdAndProjectIdAndTableRef(pluginId, projectId, tableRef);
        Set<Long> uids = new HashSet<>();
        for (TabularRowAssignment a : rows) {
            uids.add(a.getAssigneeUserId());
            uids.add(a.getAssignedBy());
        }
        Map<Long, String> names = resolveDisplayNames(uids);
        Map<String, Object> byFile = new LinkedHashMap<>();
        for (TabularRowAssignment a : rows) {
            byFile.put(String.valueOf(a.getFileId()), assignmentView(a, names));
        }
        return Map.of("assignments", byFile);
    }

    /**
     * Single-row or batch assignment. Passing {@code assigneeUserId == null} unassigns the rows.
     * Strictly rejects non-members and CLIENT users.
     */
    @Transactional
    public Map<String, Object> assignRows(String pluginId, Long projectId, String tableRef,
                                          Long actorUserId, List<Long> fileIds, Long assigneeUserId) {
        docService.require(pluginId, projectId, tableRef);
        if (fileIds == null || fileIds.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of("请至少选择一行文件", "Select at least one file row"));
        }
        if (fileIds.size() > MAX_BATCH_ASSIGN) {
            throw PluginBridgeException.quota(LangText.of("一次最多指派 " + MAX_BATCH_ASSIGN + " 行",
                    "At most " + MAX_BATCH_ASSIGN + " rows can be assigned at once"));
        }
        LinkedHashSet<Long> uniqueIds = new LinkedHashSet<>();
        for (Long fid : fileIds) {
            if (fid == null || fid <= 0) {
                throw PluginBridgeException.invalid(LangText.of("文件 ID 无效", "Invalid fileId"));
            }
            uniqueIds.add(fid);
        }

        String newAssigneeName = null;
        if (assigneeUserId != null) {
            if (!isActiveAssignableMember(projectId, assigneeUserId)) {
                throw PluginBridgeException.invalid(LangText.of(
                        "只能指派给当前项目的活跃团队成员",
                        "Assignee must be an active non-client member of this project"));
            }
            newAssigneeName = resolveDisplayName(assigneeUserId);
        }

        Map<Long, TabularRowAssignment> existing = new HashMap<>();
        for (TabularRowAssignment a : assignments.findByPluginIdAndProjectIdAndTableRefAndFileIdIn(
                pluginId, projectId, tableRef, uniqueIds)) {
            existing.put(a.getFileId(), a);
        }
        Set<Long> oldUids = new HashSet<>();
        for (TabularRowAssignment a : existing.values()) oldUids.add(a.getAssigneeUserId());
        oldUids.add(actorUserId);
        Map<Long, String> names = resolveDisplayNames(oldUids);
        if (assigneeUserId != null) names.put(assigneeUserId, newAssigneeName);
        String actorName = names.getOrDefault(actorUserId, resolveDisplayName(actorUserId));

        LocalDateTime now = LocalDateTime.now();
        List<TabularRowAssignment> toSave = new ArrayList<>();
        List<TabularRowAssignment> toDelete = new ArrayList<>();
        List<TabularAuditEvent> auditBatch = new ArrayList<>();
        Map<String, Object> updated = new LinkedHashMap<>();

        for (Long fid : uniqueIds) {
            TabularRowAssignment cur = existing.get(fid);
            Long oldAssigneeId = cur == null ? null : cur.getAssigneeUserId();
            if (Objects.equals(oldAssigneeId, assigneeUserId)) {
                if (cur != null) updated.put(String.valueOf(fid), assignmentView(cur, names));
                else updated.put(String.valueOf(fid), null);
                continue;
            }
            String oldName = oldAssigneeId == null ? null : names.getOrDefault(oldAssigneeId, String.valueOf(oldAssigneeId));
            if (assigneeUserId == null) {
                if (cur != null) toDelete.add(cur);
                updated.put(String.valueOf(fid), null);
            } else {
                TabularRowAssignment row = cur != null ? cur : new TabularRowAssignment();
                row.setPluginId(pluginId);
                row.setProjectId(projectId);
                row.setTableRef(tableRef);
                row.setFileId(fid);
                row.setAssigneeUserId(assigneeUserId);
                row.setAssignedBy(actorUserId);
                row.setAssignedAt(now);
                row.setUpdatedAt(now);
                toSave.add(row);
                updated.put(String.valueOf(fid), assignmentView(row, names));
            }
            TabularAuditEvent ev = newAudit(pluginId, projectId, tableRef, fid, null,
                    TabularAuditEvent.ASSIGNEE_CHANGED, TabularAuditEvent.ACTOR_USER,
                    actorUserId, actorName, null, oldName, newAssigneeName,
                    jsonOrNull(Map.of(
                            "oldAssigneeUserId", oldAssigneeId == null ? "" : String.valueOf(oldAssigneeId),
                            "newAssigneeUserId", assigneeUserId == null ? "" : String.valueOf(assigneeUserId)
                    )), now);
            auditBatch.add(ev);
        }

        if (!toDelete.isEmpty()) assignments.deleteAll(toDelete);
        if (!toSave.isEmpty()) assignments.saveAll(toSave);
        if (!auditBatch.isEmpty()) auditEvents.saveAll(auditBatch);
        if (notifications != null && assigneeUserId != null && !auditBatch.isEmpty()) {
            TabularAuditEvent first = auditBatch.get(0);
            notifications.assigned(pluginId, projectId, tableRef, first.getFileId(), actorUserId,
                    assigneeUserId, first.getId(), auditBatch.size());
        }
        return Map.of("assignments", updated);
    }

    private boolean isActiveAssignableMember(Long projectId, Long candidateUserId) {
        if (projectId == null || candidateUserId == null) return false;
        if (userRepository.findById(candidateUserId).isEmpty()) return false;
        return memberService.hasReadPermission(projectId, candidateUserId)
                && !memberService.isClient(projectId, candidateUserId);
    }

    // ------------------------------------------------------------------ cell comments

    public Map<String, Object> commentCounts(String pluginId, Long projectId, String tableRef) {
        docService.require(pluginId, projectId, tableRef);
        List<TabularCellComment> all = comments.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtAsc(
                pluginId, projectId, tableRef);
        Map<String, int[]> agg = new LinkedHashMap<>();
        for (TabularCellComment c : all) {
            String key = c.getFileId() + ":" + c.getColumnId();
            int[] pair = agg.computeIfAbsent(key, k -> new int[2]);
            pair[1]++;
            // Only count unresolved top-level threads or open comments in open count
            if (!c.isResolved() && c.getParentId() == null) pair[0]++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, int[]> e : agg.entrySet()) {
            out.put(e.getKey(), Map.of("open", e.getValue()[0], "total", e.getValue()[1]));
        }
        return Map.of("counts", out);
    }

    public Map<String, Object> listComments(String pluginId, Long projectId, String tableRef,
                                            Long fileId, String columnId) {
        docService.require(pluginId, projectId, tableRef);
        List<TabularCellComment> rows;
        if (fileId != null && columnId != null && !columnId.isBlank()) {
            validateColumnId(columnId);
            rows = comments.findByPluginIdAndProjectIdAndTableRefAndFileIdAndColumnIdOrderByCreatedAtAsc(
                    pluginId, projectId, tableRef, fileId, columnId);
        } else {
            rows = comments.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtAsc(pluginId, projectId, tableRef);
        }
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (TabularCellComment c : rows) out.add(commentView(c));
        return Map.of("comments", out);
    }

    @Transactional
    public Map<String, Object> addComment(String pluginId, Long projectId, String tableRef,
                                          Long fileId, String columnId, String parentId,
                                          Long actorUserId, String rawBody) {
        docService.require(pluginId, projectId, tableRef);
        if (fileId == null || fileId <= 0) {
            throw PluginBridgeException.invalid(LangText.of("文件 ID 无效", "Invalid fileId"));
        }
        validateColumnId(columnId);
        String body = rawBody == null ? "" : rawBody.trim();
        if (body.isEmpty() || body.length() > MAX_COMMENT_LENGTH) {
            throw PluginBridgeException.invalid(LangText.of("评论内容应为 1–" + MAX_COMMENT_LENGTH + " 字",
                    "Comment must be 1-" + MAX_COMMENT_LENGTH + " characters"));
        }
        String cleanParent = parentId == null || parentId.isBlank() ? null : parentId.trim();
        Long replyAuthor = null;
        if (cleanParent != null) {
            TabularCellComment parent = comments.findById(cleanParent).orElse(null);
            if (parent == null
                    || !pluginId.equals(parent.getPluginId())
                    || !projectId.equals(parent.getProjectId())
                    || !tableRef.equals(parent.getTableRef())
                    || !fileId.equals(parent.getFileId())
                    || !columnId.equals(parent.getColumnId())) {
                throw PluginBridgeException.notFound(LangText.of("原评论不存在", "Parent comment not found"));
            }
            // Flatten replies under the root comment so threads stay clean and readable
            replyAuthor = parent.getAuthorUserId();
            if (parent.getParentId() != null) cleanParent = parent.getParentId();
        }

        String actorName = resolveDisplayName(actorUserId);
        LocalDateTime now = LocalDateTime.now();
        TabularCellComment c = new TabularCellComment();
        c.setId(Ulid.next());
        c.setPluginId(pluginId);
        c.setProjectId(projectId);
        c.setTableRef(tableRef);
        c.setFileId(fileId);
        c.setColumnId(columnId);
        c.setParentId(cleanParent);
        c.setAuthorUserId(actorUserId);
        c.setAuthorName(actorName);
        c.setBody(body);
        c.setResolved(false);
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        comments.save(c);

        auditEvents.save(newAudit(pluginId, projectId, tableRef, fileId, columnId,
                TabularAuditEvent.COMMENT_ADDED, TabularAuditEvent.ACTOR_USER,
                actorUserId, actorName, null, null, body,
                jsonOrNull(Map.of("commentId", c.getId(), "reply", cleanParent != null)), now));

        if (notifications != null) notifications.commented(c, replyAuthor);
        return Map.of("comment", commentView(c));
    }

    @Transactional
    public Map<String, Object> resolveComment(String pluginId, Long projectId, String tableRef,
                                              String commentId, Long actorUserId, boolean resolved) {
        docService.require(pluginId, projectId, tableRef);
        memberService.requireActiveOwner(projectId);
        if (commentId == null || commentId.isBlank()) {
            throw PluginBridgeException.invalid(LangText.of("缺少评论 ID", "Missing commentId"));
        }
        TabularCellComment c = comments.findById(commentId.trim()).orElse(null);
        if (c == null
                || !pluginId.equals(c.getPluginId())
                || !projectId.equals(c.getProjectId())
                || !tableRef.equals(c.getTableRef())) {
            throw PluginBridgeException.notFound(LangText.of("评论不存在", "Comment not found"));
        }
        String actorName = resolveDisplayName(actorUserId);
        LocalDateTime now = LocalDateTime.now();
        boolean changed = c.isResolved() != resolved;
        c.setResolved(resolved);
        if (resolved) {
            c.setResolvedBy(actorUserId);
            c.setResolvedByName(actorName);
            c.setResolvedAt(now);
        } else {
            c.setResolvedBy(null);
            c.setResolvedByName(null);
            c.setResolvedAt(null);
        }
        c.setUpdatedAt(now);
        comments.save(c);

        if (changed) {
            auditEvents.save(newAudit(pluginId, projectId, tableRef, c.getFileId(), c.getColumnId(),
                    resolved ? TabularAuditEvent.COMMENT_RESOLVED : TabularAuditEvent.COMMENT_REOPENED,
                    TabularAuditEvent.ACTOR_USER, actorUserId, actorName, null, null, c.getBody(),
                    jsonOrNull(Map.of("commentId", c.getId())), now));
        }
        return Map.of("comment", commentView(c));
    }

    // ------------------------------------------------------------------ immutable audit log

    @Transactional
    public Map<String, Object> recordCellAudit(String pluginId, Long projectId, String tableRef,
                                               Long actorUserId, Long fileId, String columnId,
                                               String eventType, String oldValue, String newValue,
                                               Map<String, Object> detail) {
        docService.require(pluginId, projectId, tableRef);
        if (fileId == null || fileId <= 0) {
            throw PluginBridgeException.invalid(LangText.of("文件 ID 无效", "Invalid fileId"));
        }
        validateColumnId(columnId);
        if (eventType == null || !LAWYER_AUDIT_TYPES.contains(eventType)) {
            throw PluginBridgeException.invalid(LangText.of("不支持的审计事件类型", "Unsupported audit event type"));
        }
        String actorName = resolveDisplayName(actorUserId);
        LocalDateTime now = LocalDateTime.now();
        TabularAuditEvent ev = newAudit(pluginId, projectId, tableRef, fileId, columnId,
                eventType, TabularAuditEvent.ACTOR_USER, actorUserId, actorName, null,
                oldValue, newValue,
                jsonOrNull(detail), now);
        auditEvents.save(ev);
        return Map.of("event", auditView(ev, accountNames));
    }

    /** Internal helper used by TabularShareService to append share lifecycle events. */
    public void recordShareAudit(String pluginId, Long projectId, String tableRef,
                                 Long actorUserId, String eventType, String shareId, String title) {
        try {
            String actorName = resolveDisplayName(actorUserId);
            auditEvents.save(newAudit(pluginId, projectId, tableRef, null, null,
                    eventType, TabularAuditEvent.ACTOR_USER, actorUserId, actorName, null,
                    null, title, jsonOrNull(Map.of("shareId", shareId)), LocalDateTime.now()));
        } catch (Exception e) {
            log.warn("Failed to record tabular share audit event: type={}, shareId={}", eventType, shareId, e);
        }
    }

    public Map<String, Object> listAudit(String pluginId, Long projectId, String tableRef,
                                         Long fileId, String columnId, Integer limitRaw) {
        docService.require(pluginId, projectId, tableRef);
        int limit = limitRaw == null ? DEFAULT_AUDIT_LIMIT : Math.max(1, Math.min(MAX_AUDIT_LIMIT, limitRaw));
        List<TabularAuditEvent> rows;
        if (fileId != null && columnId != null && !columnId.isBlank()) {
            validateColumnId(columnId);
            rows = auditEvents.findCellTimeline(pluginId, projectId, tableRef, fileId, columnId, PageRequest.of(0, limit));
        } else {
            rows = auditEvents.findTableTimeline(pluginId, projectId, tableRef, PageRequest.of(0, limit));
        }
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (TabularAuditEvent e : rows) out.add(auditView(e, accountNames));
        return Map.of("events", out);
    }

    // ------------------------------------------------------------------ TabularAuditHook

    @Override
    public Set<String> lockedCellKeys(String pluginId, Long projectId, String tableRef, Collection<Long> fileIds) {
        if (tableRef == null || fileIds == null || fileIds.isEmpty()) return Set.of();
        Set<String> fileIdStrings = new HashSet<>();
        for (Long fid : fileIds) if (fid != null) fileIdStrings.add(String.valueOf(fid));
        List<PluginDocEntry> rvEntries = TabularTableReaderService.loadAllEntries(docEntries, tableRef, "rv:%");
        Set<String> locked = new HashSet<>();
        for (PluginDocEntry e : rvEntries) {
            String key = e.getEntryKey();
            if (key == null || !key.startsWith("rv:")) continue;
            String rest = key.substring(3);
            int colon = rest.indexOf(':');
            if (colon <= 0) continue;
            String fid = rest.substring(0, colon);
            if (!fileIdStrings.contains(fid)) continue;
            try {
                JsonNode node = JSON.readTree(e.getEntryValue());
                if (node != null && node.path("locked").asBoolean(false)) {
                    locked.add(rest);
                }
            } catch (Exception ignored) {
                // malformed entry ignored safely
            }
        }
        return locked;
    }

    @Override
    public void onCellsExtracted(ExtractionRun run, Long fileId, List<ExtractedCellEvent> events) {
        if (run == null || fileId == null || events == null || events.isEmpty()) return;
        try {
            LocalDateTime now = LocalDateTime.now();
            String model = run.getModelId() == null || run.getModelId().isBlank() ? "AI" : run.getModelId();
            List<TabularAuditEvent> batch = new ArrayList<>(events.size());
            for (ExtractedCellEvent ev : events) {
                if (ev == null || ev.columnId() == null) continue;
                String type = ev.rerun() ? TabularAuditEvent.AI_RERUN : TabularAuditEvent.AI_EXTRACTED;
                batch.add(newAudit(run.getPluginId(), run.getProjectId(), run.getTableRef(),
                        fileId, ev.columnId(), type, TabularAuditEvent.ACTOR_AI,
                        null, model, model,
                        ev.oldValue(), ev.newValue(),
                        jsonOrNull(Map.of("runId", run.getId(), "batchId", run.getId(),
                                "sourceVersion", ev.sourceVersion() == null ? "" : ev.sourceVersion(),
                                "basis", ev.basis() == null ? "" : ev.basis())),
                        now));
            }
            if (!batch.isEmpty()) auditEvents.saveAll(batch);
        } catch (Exception e) {
            log.warn("Failed to record AI extraction audit events for run {}: {}", run.getId(), e.toString());
        }
    }

    @Override
    public void onTableDeleted(String pluginId, Long projectId, String tableRef) {
        onTableDeleted(pluginId, projectId, tableRef, null);
    }

    @Override
    public void onTableDeleted(String pluginId, Long projectId, String tableRef, Long actorUserId) {
        auditEvents.archiveTable(pluginId, projectId, tableRef, LocalDateTime.now(), actorUserId);
        assignments.deleteTable(pluginId, projectId, tableRef);
        comments.deleteTable(pluginId, projectId, tableRef);
    }

    @Override
    public void onRunCompleted(ExtractionRun run) {
        if (notifications != null) notifications.completed(run);
    }

    // ------------------------------------------------------------------ helpers

    private static void validateColumnId(String colId) {
        if (colId == null || !COL_ID_PATTERN.matcher(colId).matches()) {
            throw PluginBridgeException.invalid(LangText.of("列 ID 无效", "Invalid columnId"));
        }
    }

    private Map<Long, String> resolveDisplayNames(Set<Long> userIds) {
        Map<Long, String> map = new HashMap<>();
        if (userIds == null || userIds.isEmpty()) return map;
        for (User u : userRepository.findAllById(userIds)) {
            map.put(u.getId(), displayNameOf(u, u.getId()));
        }
        for (Long id : userIds) {
            if (id != null && !map.containsKey(id)) map.put(id, resolveDisplayName(id));
        }
        return map;
    }

    private String resolveDisplayName(Long userId) {
        if (userId == null) return "";
        return userRepository.findById(userId)
                .map(u -> displayNameOf(u, userId))
                .orElseGet(() -> com.checkba.service.account.AccountNames.shown(accountNames, userId, "User #" + userId));
    }

    static String displayNameOf(User u, Long fallbackId) {
        if (u != null && u.getDisplayName() != null && !u.getDisplayName().isBlank()) {
            return LocalIdentityService.displayNameOf(u.getDisplayName());
        }
        if (u != null && u.getUsername() != null && !u.getUsername().isBlank()) {
            return u.getUsername();
        }
        return fallbackId == null ? "" : "User #" + fallbackId;
    }

    private static Map<String, Object> assignmentView(TabularRowAssignment a, Map<Long, String> names) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fileId", String.valueOf(a.getFileId()));
        m.put("assigneeUserId", a.getAssigneeUserId());
        m.put("assigneeName", names.getOrDefault(a.getAssigneeUserId(), "User #" + a.getAssigneeUserId()));
        m.put("assignedBy", a.getAssignedBy());
        m.put("assignedByName", names.getOrDefault(a.getAssignedBy(), "User #" + a.getAssignedBy()));
        m.put("assignedAt", iso(a.getAssignedAt()));
        return m;
    }

    private Map<String, Object> commentView(TabularCellComment c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("fileId", String.valueOf(c.getFileId()));
        m.put("columnId", c.getColumnId());
        m.put("parentId", c.getParentId());
        m.put("authorUserId", c.getAuthorUserId());
        m.put("authorName", com.checkba.service.account.AccountNames.shown(accountNames, c.getAuthorUserId(), LocalIdentityService.displayNameOf(c.getAuthorName())));
        m.put("body", c.getBody());
        m.put("resolved", c.isResolved());
        m.put("resolvedBy", c.getResolvedBy());
        m.put("resolvedByName", com.checkba.service.account.AccountNames.shown(accountNames, c.getResolvedBy(), LocalIdentityService.displayNameOf(c.getResolvedByName())));
        m.put("resolvedAt", iso(c.getResolvedAt()));
        m.put("createdAt", iso(c.getCreatedAt()));
        return m;
    }

    static Map<String, Object> auditView(TabularAuditEvent e, com.checkba.service.account.AccountNames accountNames) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("projectId", e.getProjectId());
        m.put("tableId", e.getTableRef());
        m.put("sourceVersion", e.getSourceVersion());
        m.put("batchId", e.getBatchId());
        m.put("archivedAt", iso(e.getArchivedAt()));
        m.put("archivedBy", e.getArchivedBy());
        m.put("fileId", e.getFileId() == null ? null : String.valueOf(e.getFileId()));
        m.put("columnId", e.getColumnId());
        m.put("eventType", e.getEventType());
        m.put("actorType", e.getActorType());
        m.put("actorUserId", e.getActorUserId());
        m.put("actorName", com.checkba.service.account.AccountNames.shown(accountNames, e.getActorUserId(), LocalIdentityService.displayNameOf(e.getActorName())));
        m.put("modelName", e.getModelName());
        boolean names = TabularAuditEvent.ASSIGNEE_CHANGED.equals(e.getEventType());
        JsonNode detail = null;
        if (e.getDetailJson() != null) {
            try {
                detail = JSON.readTree(e.getDetailJson());
                m.put("detail", JSON.convertValue(detail, Object.class));
            } catch (Exception ignored) {
                // omit unparseable detail
            }
        }
        m.put("oldValue", names ? assigneeName(accountNames, detail, "oldAssigneeUserId", e.getOldValue()) : e.getOldValue());
        m.put("newValue", names ? assigneeName(accountNames, detail, "newAssigneeUserId", e.getNewValue()) : e.getNewValue());
        m.put("createdAt", iso(e.getCreatedAt()));
        return m;
    }

    /** Who a table row was given to; the number is in the detail, as text, empty for nobody. */
    private static String assigneeName(com.checkba.service.account.AccountNames accountNames, JsonNode detail, String field, String recorded) {
        String id = detail == null ? "" : detail.path(field).asText("");
        return com.checkba.service.account.AccountNames.shown(accountNames, id.matches("\\d{1,18}") ? Long.valueOf(id) : null, LocalIdentityService.displayNameOf(recorded));
    }

    private static TabularAuditEvent newAudit(String pluginId, Long projectId, String tableRef,
                                              Long fileId, String columnId, String eventType,
                                              String actorType, Long actorUserId, String actorName,
                                              String modelName, String oldValue, String newValue,
                                              String detailJson, LocalDateTime now) {
        TabularAuditEvent e = new TabularAuditEvent();
        e.setId(Ulid.next());
        e.setPluginId(pluginId);
        e.setProjectId(projectId);
        e.setTableRef(tableRef);
        e.setFileId(fileId);
        e.setColumnId(columnId);
        e.setEventType(eventType);
        e.setActorType(actorType);
        e.setActorUserId(actorUserId);
        e.setActorName(cap(actorName, 128));
        e.setModelName(cap(modelName, 128));
        e.setOldValue(oldValue);
        e.setNewValue(newValue);
        e.setDetailJson(detailJson);
        if (detailJson != null) {
            try {
                JsonNode detail = JSON.readTree(detailJson);
                e.setSourceVersion(detail.hasNonNull("sourceVersion") ? cap(detail.get("sourceVersion").asText(), 128) : null);
                e.setBatchId(detail.hasNonNull("batchId") ? cap(detail.get("batchId").asText(), 64) : null);
            } catch (Exception ignored) { /* Legacy detail can be absent. */ }
        }
        e.setCreatedAt(now);
        return e;
    }

    static String iso(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant().toString();
    }

    static String cap(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String jsonOrNull(Object o) {
        if (o == null) return null;
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }
}
