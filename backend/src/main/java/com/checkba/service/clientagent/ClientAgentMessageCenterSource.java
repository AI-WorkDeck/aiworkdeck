// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.account.AccountService;
import com.checkba.service.messagecenter.MessageCenterSource;
import com.checkba.version.CloudSyncService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/**
 * Lawyer to-dos from client Q&A agents (dev-board#1896) in the desktop message center: every open escalation on the
 * case libraries this lawyer is connected to, one request per connection, shown as a pending item that opens the
 * case's 「客户问答助手」 tab. Read state lives on the case server; the to-do is closed only in the builder.
 */
@Component
public class ClientAgentMessageCenterSource implements MessageCenterSource {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ClientAgentMessageCenterSource.class);

    private final ProjectRepository projects;
    private final ProjectRemoteRepository remotes;
    private final CloudConnectionRepository connections;
    private final ProjectMemberService permissions;
    private final AccountService account;
    private final CloudSyncService cloud;
    private final ObjectMapper json = new ObjectMapper();

    public ClientAgentMessageCenterSource(ProjectRepository projects, ProjectRemoteRepository remotes, CloudConnectionRepository connections,
                                          ProjectMemberService permissions, AccountService account, CloudSyncService cloud) {
        this.projects = projects; this.remotes = remotes; this.connections = connections; this.permissions = permissions;
        this.account = account; this.cloud = cloud;
    }

    @Override public String id() { return "client-agent"; }
    @Override public boolean localOnly() { return true; }

    @Override
    public Snapshot list(Long userId, int limit) {
        try { return listOrThrow(userId, limit); }
        catch (RuntimeException e) { log.warn("client agent to-dos unavailable: {}", e.toString()); throw e; }
    }

    private Snapshot listOrThrow(Long userId, int limit) {
        List<Entry> rows = new ArrayList<>();
        List<String> unavailable = new ArrayList<>();
        for (Map.Entry<CloudConnection, Map<String, Long>> group : projectsByConnection(userId).entrySet()) {
            List<Map<String, Object>> open;
            try { open = fetch(group.getKey()); }
            catch (RuntimeException e) { unavailable.add("client-agent:" + group.getKey().getId()); continue; }
            for (Map<String, Object> e : open) {
                Long local = group.getValue().get(String.valueOf(e.get("projectId")));
                if (local == null) continue;
                rows.add(entry(local, e));
            }
        }
        rows.sort(Comparator.comparing(Entry::createdAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return new Snapshot(rows.stream().limit(limit).toList(), rows.stream().filter(e -> !e.read()).count(),
                rows.size(), unavailable, rows.size() > limit);
    }

    @Override
    public void markRead(Long userId, String itemId) {
        String[] parts = parts(itemId);
        Long projectId = Long.valueOf(parts[0]);
        requireAccess(userId, projectId);
        cloud.proxyClientAgent(projectId, "POST", "/escalations/" + parts[1] + "/read", "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public Map<String, Object> target(Long userId, String itemId) {
        Long projectId = Long.valueOf(parts(itemId)[0]);
        requireAccess(userId, projectId);
        return target(projectId);
    }

    private Entry entry(Long localProjectId, Map<String, Object> e) {
        String name = projects.findById(localProjectId).map(Project::getName).orElse("");
        String client = Objects.toString(e.get("clientName"), "");
        String question = Objects.toString(e.get("question"), "");
        String title = LangText.of("客户提问待处理：", "Client question to handle: ") + (client.isBlank() ? "" : client + " · ")
                + (question.length() > 80 ? question.substring(0, 80) + "…" : question);
        return new Entry(localProjectId + ":" + e.get("id"), id(), LangText.of("客户问答助手", "Client Q&A Assistant"), "CLIENT_AGENT_ESCALATION",
                title, "", localProjectId, "local-project:" + localProjectId, name, instant(e.get("createdAt")), instant(e.get("readAt")),
                "pending", target(localProjectId));
    }

    private static Map<String, Object> target(Long projectId) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("kind", "client-agent");
        t.put("projectId", projectId);
        return t;
    }

    /** Connections this user owns under the current account, with remote project id -> local project id. */
    private Map<CloudConnection, Map<String, Long>> projectsByConnection(Long userId) {
        String scope = account.accountFingerprintOrNull();
        Map<Long, CloudConnection> byId = new HashMap<>();
        Map<CloudConnection, Map<String, Long>> out = new LinkedHashMap<>();
        for (ProjectRemote remote : remotes.findAll()) {
            CloudConnection c = byId.computeIfAbsent(remote.getConnectionId(), id -> connections.findById(id).orElse(null));
            if (c == null || !Objects.equals(c.getUserId(), userId)
                    || (c.getAccountFingerprint() != null && !Objects.equals(scope, c.getAccountFingerprint()))) continue;
            if (permissions.isClient(remote.getProjectId(), userId) || !permissions.hasWritePermission(remote.getProjectId(), userId)) continue;
            out.computeIfAbsent(c, k -> new HashMap<>()).put(remote.getRemoteProjectId(), remote.getProjectId());
        }
        return out;
    }

    private List<Map<String, Object>> fetch(CloudConnection c) {
        CloudSyncService.RawResponse r = cloud.clientAgentEscalationsMine(c);
        if (r.status() == 404) return List.of();   // case library without client agents yet
        if (r.status() != 200) throw new IllegalStateException("HTTP " + r.status());
        try {
            Map<String, Object> body = json.readValue(r.body(), new TypeReference<Map<String, Object>>() {});
            List<Map<String, Object>> out = new ArrayList<>();
            if (body.get("data") instanceof List<?> list) for (Object o : list) if (o instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked") Map<String, Object> row = (Map<String, Object>) m;
                out.add(row);
            }
            return out;
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    private void requireAccess(Long userId, Long projectId) {
        if (remotes.findByProjectId(projectId).isEmpty() || permissions.isClient(projectId, userId) || !permissions.hasWritePermission(projectId, userId))
            throw new IllegalArgumentException(LangText.of("这条待办暂不可用，或已失去该案卷的权限", "This to-do is unavailable, or you no longer have access to the case"));
    }

    private static String[] parts(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}:[1-9][0-9]{0,18}"))
            throw new IllegalArgumentException(LangText.of("这条待办暂不可用", "This to-do is unavailable"));
        return value.split(":", 2);
    }

    private static Instant instant(Object v) {
        if (!(v instanceof String s) || s.isBlank()) return null;
        try { return Instant.parse(s); } catch (RuntimeException e) { return null; }
    }
}
