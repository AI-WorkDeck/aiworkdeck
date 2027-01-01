// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.tabular;

import com.checkba.model.entity.ExtractionRun;
import com.checkba.model.entity.TabularCellComment;
import com.checkba.repository.MessageCenterNoticeRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.messagecenter.MessageCenterService;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginProjectGate;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.regex.Pattern;

/** Persists deliveries in the existing message center; no second unread/read state. */
@Service
public class TabularNotificationService {
    private final MessageCenterService center;
    private final MessageCenterNoticeRepository notices;
    private final ProjectMemberService permissions;
    private final ProjectMemberRepository members;
    private final ProjectRepository projects;
    private final UserRepository users;
    private final PluginProjectGate gate;
    private final ObjectMapper json;

    public TabularNotificationService(MessageCenterService center, MessageCenterNoticeRepository notices,
            ProjectMemberService permissions, ProjectMemberRepository members, ProjectRepository projects,
            UserRepository users, PluginProjectGate gate, ObjectMapper json) {
        this.center = center; this.notices = notices; this.permissions = permissions; this.members = members;
        this.projects = projects; this.users = users; this.gate = gate; this.json = json;
    }

    private String source(String pluginId) { return "plugin-" + pluginId; }

    private boolean eligible(Long projectId, Long userId) {
        return userId != null && users.existsById(userId) && permissions.hasReadPermission(projectId, userId)
                && !permissions.isClient(projectId, userId);
    }

    @Transactional
    public void assigned(String pluginId, Long projectId, String tableId, Long fileId, Long actor, Long recipient, String eventId, int rowCount) {
        if (rowCount < 1 || Objects.equals(actor, recipient) || !eligible(projectId, actor) || !eligible(projectId, recipient)) return;
        emit(pluginId, projectId, tableId, fileId, null, actor, List.of(recipient), "ROW_ASSIGNED", eventId, rowCount);
    }

    @Transactional
    public void commented(TabularCellComment comment, Long replyAuthor) {
        Long projectId = comment.getProjectId();
        var project = projects.findById(projectId).orElse(null);
        if (project == null) return;
        Set<Long> candidates = new LinkedHashSet<>();
        candidates.add(project.getUserId());
        for (var member : members.findByProjectId(projectId)) {
            if (!Set.of("CLIENT", "CLIENT_NAMED", "CLIENT_GENERIC").contains(member.getRole())) candidates.add(member.getUserId());
        }
        var eligibleUsers = users.findAllById(candidates).stream()
                .filter(user -> !"CLIENT".equalsIgnoreCase(user.getRole())).toList();
        Set<Long> eligibleIds = new HashSet<>();
        eligibleUsers.forEach(user -> eligibleIds.add(user.getId()));
        if (!eligibleIds.contains(comment.getAuthorUserId())) return;
        Map<String, List<Long>> names = new HashMap<>();
        for (var user : eligibleUsers) {
            names.computeIfAbsent(TabularCollabService.displayNameOf(user, user.getId()), k -> new ArrayList<>()).add(user.getId());
        }
        Set<Long> mentioned = new LinkedHashSet<>();
        for (var entry : names.entrySet()) {
            // Ambiguous display names require the explicit picker token @[name](userId).
            if (entry.getValue().size() == 1 && Pattern.compile("(?<![\\p{L}\\p{N}_@])@"
                    + Pattern.quote(entry.getKey()) + "(?![\\p{L}\\p{N}_])").matcher(comment.getBody()).find())
                mentioned.add(entry.getValue().get(0));
            for (Long id : entry.getValue()) {
                if (comment.getBody().contains("@[" + entry.getKey() + "](" + id + ")")) mentioned.add(id);
            }
        }
        mentioned.remove(comment.getAuthorUserId());
        emit(comment.getPluginId(), projectId, comment.getTableRef(), comment.getFileId(), comment.getColumnId(),
                comment.getAuthorUserId(), new ArrayList<>(mentioned), "COMMENT_MENTION", comment.getId(), null);
        if (replyAuthor != null && eligibleIds.contains(replyAuthor) && !mentioned.contains(replyAuthor)
                && !Objects.equals(replyAuthor, comment.getAuthorUserId())) {
            emit(comment.getPluginId(), projectId, comment.getTableRef(), comment.getFileId(), comment.getColumnId(),
                    comment.getAuthorUserId(), List.of(replyAuthor), "COMMENT_REPLY", comment.getId(), null);
        }
    }

    @Transactional
    public void completed(ExtractionRun run) {
        if (run.getFilesTotal() < 10 || !eligible(run.getProjectId(), run.getUserId())) return;
        emit(run.getPluginId(), run.getProjectId(), run.getTableRef(), null, null, run.getUserId(), List.of(run.getUserId()),
                "TABLE_RUN_COMPLETED", run.getId(), null);
        // 消息中心先锁收件人那一行，案卷行只能排在它后面锁：这时案卷已删就整笔作罢（dev-board#3032）
        if (projects.lockForImWrite(run.getProjectId()).isEmpty()) throw new com.checkba.exception.ProjectDeletedException();
    }

    private void emit(String pluginId, Long projectId, String tableId, Long fileId, String columnId,
            Long actor, List<Long> recipients, String kind, String eventId, Integer rowCount) {
        if (recipients.isEmpty()) return;
        Map<String, Object> target = new LinkedHashMap<>(Map.of("kind", "plugin", "pluginId", pluginId,
                "view", "table", "recordId", tableId, "projectId", projectId, "tableId", tableId));
        if (fileId != null) target.put("fileId", fileId);
        if (columnId != null) target.put("columnId", columnId);
        if (rowCount != null) target.put("rowCount", rowCount);
        String title = TabularText.get(kind).replace("{count}", String.valueOf(rowCount));
        // Trusted domain call: read-only staff may reply, and completion is a system event.
        // The message center accepts at most 100 recipients per publication.
        for (int start = 0; start < recipients.size(); start += 100) {
            center.publishAuthorizedBusiness(source(pluginId), TabularText.get("source"), actor,
                    recipients.subList(start, Math.min(start + 100, recipients.size())), projectId,
                    kind + ":" + eventId, kind, title, "", "none", target);
        }
    }

    public Map<String, Object> list(String pluginId, Long projectId, Long userId, int page) {
        gate.require(pluginId, projectId, userId, false);
        if (page < 0) throw PluginBridgeException.invalid(TabularText.get("invalid"));
        var rows = notices.findByRecipientIdAndSourceIdAndProjectIdOrderByCreatedAtDesc(userId, source(pluginId), projectId,
                PageRequest.of(page, 50));
        List<Map<String, Object>> items = new ArrayList<>();
        for (var row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.getId()); item.put("kind", row.getKind()); item.put("read", row.getReadAt() != null);
            item.put("createdAt", row.getCreatedAt().toString());
            try { item.put("target", json.readValue(row.getTargetJson(), new TypeReference<Map<String, Object>>() {})); }
            catch (Exception e) { throw new IllegalStateException("Invalid persisted notification target", e); }
            items.add(item);
        }
        return Map.of("notifications", items, "unread", notices.countByRecipientIdAndSourceIdAndProjectIdAndReadAtIsNull(
                userId, source(pluginId), projectId), "hasMore", rows.size() == 50);
    }

    @Transactional
    public Map<String, Object> read(String pluginId, Long projectId, Long userId, String id) {
        gate.require(pluginId, projectId, userId, false);
        var row = notices.findById(id).filter(n -> userId.equals(n.getRecipientId()) && projectId.equals(n.getProjectId())
                && source(pluginId).equals(n.getSourceId())).orElseThrow(() -> PluginBridgeException.denied(
                        TabularText.get("denied")));
        return center.read(userId, "notice:" + row.getId(), false);
    }
}
