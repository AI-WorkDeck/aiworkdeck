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
    public void assigned(String pluginId, Long projectId, String tableId, Long fileId, Long actor, Long recipient, String eventId) {
        if (Objects.equals(actor, recipient)) return;
        emit(pluginId, projectId, tableId, fileId, null, actor, recipient, "ROW_ASSIGNED", eventId);
    }

    @Transactional
    public void commented(TabularCellComment comment, Long replyAuthor) {
        Long projectId = comment.getProjectId();
        Set<Long> candidates = new LinkedHashSet<>();
        projects.findById(projectId).ifPresent(p -> candidates.add(p.getUserId()));
        members.findByProjectId(projectId).forEach(m -> candidates.add(m.getUserId()));
        Map<String, List<Long>> names = new HashMap<>();
        for (var user : users.findAllById(candidates)) {
            if (!eligible(projectId, user.getId())) continue;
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
        Set<Long> recipients = new LinkedHashSet<>(mentioned);
        if (replyAuthor != null && eligible(projectId, replyAuthor)) recipients.add(replyAuthor);
        for (Long recipient : recipients) {
            if (Objects.equals(recipient, comment.getAuthorUserId())) continue;
            emit(comment.getPluginId(), projectId, comment.getTableRef(), comment.getFileId(), comment.getColumnId(),
                    comment.getAuthorUserId(), recipient, mentioned.contains(recipient) ? "COMMENT_MENTION" : "COMMENT_REPLY", comment.getId());
        }
    }

    @Transactional
    public void completed(ExtractionRun run) {
        if (run.getFilesTotal() < 10) return;
        emit(run.getPluginId(), run.getProjectId(), run.getTableRef(), null, null, run.getUserId(), run.getUserId(),
                "TABLE_RUN_COMPLETED", run.getId());
    }

    private void emit(String pluginId, Long projectId, String tableId, Long fileId, String columnId,
            Long actor, Long recipient, String kind, String eventId) {
        if (!eligible(projectId, actor) || !eligible(projectId, recipient)) return;
        Map<String, Object> target = new LinkedHashMap<>(Map.of("kind", "plugin", "pluginId", pluginId,
                "view", "table", "recordId", tableId, "projectId", projectId, "tableId", tableId));
        if (fileId != null) target.put("fileId", fileId);
        if (columnId != null) target.put("columnId", columnId);
        String title = TabularText.get(kind);
        // Trusted domain call: read-only staff may reply, and completion is a system event.
        center.publishAuthorizedBusiness(source(pluginId), TabularText.get("source"), actor,
                List.of(recipient), projectId, kind + ":" + eventId, kind, title, "", "none", target);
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
