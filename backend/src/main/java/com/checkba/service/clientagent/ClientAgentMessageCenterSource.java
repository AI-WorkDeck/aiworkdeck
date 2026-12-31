// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.TopUp;
import com.checkba.service.messagecenter.MessageCenterSource;
import com.checkba.util.LogSafe;
import com.checkba.version.CloudSyncService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/**
 * Lawyer to-dos from client Q&A agents (dev-board#1896) in the desktop message center: every open escalation on the
 * case libraries this lawyer is connected to, one request per connection, shown as a pending item that opens the
 * case's 「客户问答助手」 tab, plus the reminders about money (limits, balance). Read state lives on the case server; the to-do is closed only in the builder.
 * The reminder to publish again (dev-board#3010) is worked out on this computer, and its read state stays here.
 */
@Component
public class ClientAgentMessageCenterSource implements MessageCenterSource {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ClientAgentMessageCenterSource.class);

    /** A newer case library may send kinds this desktop has no words for: those are left out. */
    private static final Set<String> KINDS = Set.of("LIMIT_NEAR", "LIMIT_SHORT", "LIMIT_REACHED", "NO_CREDITS", "DEFAULT_LIMIT");
    private static final String OUTDATED = "knowledge";

    private final ProjectRepository projects;
    private final ProjectRemoteRepository remotes;
    private final CloudConnectionRepository connections;
    private final ProjectMemberService permissions;
    private final AccountService account;
    private final CloudSyncService cloud;
    private final ClientAgentBuilderService builder;
    private final ObjectMapper json = new ObjectMapper();

    public ClientAgentMessageCenterSource(ProjectRepository projects, ProjectRemoteRepository remotes, CloudConnectionRepository connections,
                                          ProjectMemberService permissions, AccountService account, CloudSyncService cloud,
                                          ClientAgentBuilderService builder) {
        this.projects = projects; this.remotes = remotes; this.connections = connections; this.permissions = permissions;
        this.account = account; this.cloud = cloud; this.builder = builder;
    }

    @Override public String id() { return "client-agent"; }
    @Override public boolean localOnly() { return true; }

    @Override
    public Snapshot list(Long userId, int limit) {
        try { return listOrThrow(userId, limit); }
        catch (RuntimeException e) { log.warn("client agent to-dos unavailable: {}", LogSafe.why(e)); throw e; }
    }

    private Snapshot listOrThrow(Long userId, int limit) {
        List<Entry> rows = new ArrayList<>();
        List<Entry> notices = new ArrayList<>();
        List<String> unavailable = new ArrayList<>();
        for (Map.Entry<CloudConnection, Map<String, Long>> group : projectsByConnection(userId).entrySet()) {
            try {
                for (Map<String, Object> e : fetch(cloud.clientAgentEscalationsMine(group.getKey()))) {
                    Long local = group.getValue().get(String.valueOf(e.get("projectId")));
                    if (local != null) rows.add(entry(local, e));
                }
                // After the to-dos: a client waiting for the lawyer is shown even when the reminders cannot be read.
                for (Map<String, Object> n : fetch(cloud.clientAgentNoticesMine(group.getKey()))) {
                    Long local = group.getValue().get(String.valueOf(n.get("projectId")));
                    if (local != null && KINDS.contains(String.valueOf(n.get("kind")))) notices.add(notice(local, n));
                }
                boolean compared = true;
                for (Long local : group.getValue().values()) {
                    try {
                        Entry e = outdated(local);
                        if (e != null) notices.add(e);
                    } catch (java.io.IOException | RuntimeException e) { compared = false; log.warn("client agent: updates of project {} not compared: {}", local, LogSafe.why(e)); }
                }
                if (!compared) throw new IllegalStateException("updates not compared");
            } catch (RuntimeException e) { unavailable.add("client-agent:" + group.getKey().getId()); }
        }
        int pending = rows.size();
        rows.addAll(notices);
        rows.sort(Comparator.comparing(Entry::createdAt, Comparator.nullsLast(Comparator.reverseOrder())));
        return new Snapshot(rows.stream().limit(limit).toList(), rows.stream().filter(e -> !e.read()).count(),
                pending, unavailable, rows.size() > limit);
    }

    @Override
    public void markRead(Long userId, String itemId) {
        String[] parts = parts(itemId);
        Long projectId = Long.valueOf(parts[0]);
        requireAccess(userId, projectId);
        if (parts[1].equals(OUTDATED)) {
            try { builder.reminderRead(projectId); return; } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        }
        cloud.proxyClientAgent(projectId, "POST", (parts[1].matches("[0-9]+") ? "/escalations/" : "/notices/") + parts[1] + "/read", "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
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

    /** Reminders about money (dev-board#3010): something to know, not a client waiting, so never "pending". */
    private Entry notice(Long localProjectId, Map<String, Object> n) {
        String name = projects.findById(localProjectId).map(Project::getName).orElse("");
        String client = Objects.toString(n.get("clientName"), "").isBlank() ? LangText.of("客户", "A client") : String.valueOf(n.get("clientName"));
        String limit = money(n.get("monthlyCents"), n.get("currency")), used = money(n.get("usedCents"), n.get("currency"));
        String where = LangText.of("上限可以在该案卷的「客户问答助手」里改。", " You can change the limit in this case's Client Q&A Assistant.");
        String kind = Objects.toString(n.get("kind"), "");
        String title, body;
        switch (kind) {
            case "LIMIT_NEAR" -> {
                title = LangText.of(client + " 本月的 AI 费用已用到上限的八成", client + " has used 80% of this month's AI limit");
                body = LangText.of("本月已用约 " + used + "，上限约 " + limit + "。到上限后，这位客户的问题会直接转给你。" + where,
                        "About " + used + " used this month, limit about " + limit + ". Once the limit is reached, this client's questions go straight to you." + where);
            }
            case "LIMIT_SHORT" -> {
                String question = money(n.get("questionCents"), n.get("currency"));
                title = LangText.of(client + " 本月 AI 费用上限的剩余金额不够回答刚才的问题", "Too little of " + client + "'s AI limit is left for their last question");
                body = LangText.of("那个问题预计最多约 " + question + "；本月已用约 " + used + "，上限约 " + limit + "。问题已直接转给你；费用较低的问题仍可能由 AI 回答。" + where,
                        "That question could cost up to about " + question + "; about " + used + " used this month, limit about " + limit + ". It went straight to you; cheaper questions may still be answered by AI." + where);
            }
            case "LIMIT_REACHED" -> {
                title = LangText.of(client + " 本月的 AI 费用已到上限", client + " has reached this month's AI limit");
                body = LangText.of("本月已用约 " + used + "，上限约 " + limit + "。这位客户的问题现在直接转给你，下个月 1 日恢复。" + where,
                        "About " + used + " used this month, limit about " + limit + ". This client's questions now go straight to you until the 1st of next month." + where);
            }
            case "NO_CREDITS" -> {
                title = LangText.of("账户余额不足，客户问答助手无法回答", "Client Q&A Assistant can't answer: account balance too low");
                body = TopUp.text("clientAgentNoBalance", "发布者的账户余额不足，客户的问题现在都转给你。充值后，从客户的下一个问题起自动恢复。",
                        "The publisher's account balance is too low, so client questions now come to you. After a top-up, answers resume with the next question.");
            }
            case "DEFAULT_LIMIT" -> {
                title = LangText.of("客户问答助手现在有每月费用上限：每位客户约 " + limit, "Client Q&A Assistant now has a monthly limit: about " + limit + " per client");
                body = LangText.of("到上限后，该客户的问题会直接转给你，下个月 1 日恢复。费用按模型用量保守估算，未完成的请求可能暂计预估费用；客户看不到金额和上限。" + where,
                        "Once a client reaches it, their questions go straight to you until the 1st of next month. Costs are cautious estimates based on model usage, and unfinished requests may count at their expected cost for now; clients never see amounts or limits." + where);
            }
            default -> throw new IllegalStateException("unknown reminder " + kind);
        }
        return new Entry(localProjectId + ":" + n.get("key"), id(), LangText.of("客户问答助手", "Client Q&A Assistant"), "CLIENT_AGENT_" + kind,
                title, body, localProjectId, "local-project:" + localProjectId, name, instant(n.get("at")), instant(n.get("readAt")),
                "none", target(localProjectId));
    }

    /** The notes moved on since this computer published them; null when not, when this computer did not publish them, or when no client sees that copy. */
    private Entry outdated(Long localProjectId) throws java.io.IOException {
        ClientAgentPublishedCopy.Changes changes = builder.changesSinceMyVersion(localProjectId);
        if (changes == null) return null;
        if (changes.none()) { builder.reminderOver(localProjectId); return null; }
        CloudSyncService.RawResponse r = cloud.proxyClientAgent(localProjectId, "GET", "", null);
        if (r.status() == 403 || r.status() == 404) return null;   // no longer this lawyer's case there
        if (r.status() != 200) throw new IllegalStateException("HTTP " + r.status());
        Map<String, Object> body = json.readValue(r.body(), new TypeReference<Map<String, Object>>() {});
        if (!(body.get("data") instanceof Map<?, ?> agent) || !Boolean.TRUE.equals(agent.get("exists")) || !"ACTIVE".equals(agent.get("status"))) return null;
        if (!(agent.get("agentId") instanceof Number agentId) || !(agent.get("version") instanceof Number version)
                || !builder.isMyVersion(localProjectId, agentId.longValue(), version.longValue())) return null;
        String publishedAt = Objects.toString(agent.get("publishedAt"), "");
        // Read first, so that an answer without a readable time never counts as reminded.
        String day = Instant.parse(publishedAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString();
        ClientAgentBuilderService.Reminder reminder = builder.remind(localProjectId, changes);
        String how = LangText.of("要让客户看到新内容，请打开「客户问答助手」点「更新发布」。", "To give clients the new content, open Client Q&A Assistant and click Update.");
        String title, text;
        if (changes.blocked() > 0) {
            title = LangText.of("已发布给客户的笔记里，有 " + changes.blocked() + " 篇现在不给云端 AI 看", "Published notes now kept from cloud AI: " + changes.blocked());
            text = LangText.of("助手用的仍是 " + day + " 发布的版本，客户仍可能看到这部分旧内容。请打开「客户问答助手」先暂停助手，或点「更新发布」不再使用它们；设为“只用本机 AI”的文件夹要先取消选择，才能更新发布。",
                    "The assistant still uses the version published on " + day + ", so clients may still see that content. Open Client Q&A Assistant and pause the assistant, or click Update to stop using these notes; folders set to local AI only must be deselected before you can update.");
        } else if (changes.updates() > 0) {
            title = LangText.of("客户问答助手的资料有 " + changes.updates() + " 处更新，尚未发布", "Client Q&A Assistant: updates not published yet: " + changes.updates());
            text = LangText.of("客户看到的仍是 " + day + " 的版本。" + how, "Clients still see the version of " + day + ". " + how);
        } else {
            title = LangText.of("客户问答助手有 " + changes.unreadable() + " 篇笔记这次读不出，判断不了有没有更新", "Client Q&A Assistant: notes that can't be read, so updates are unknown: " + changes.unreadable());
            text = LangText.of("客户看到的仍是 " + day + " 的版本。请看看这些笔记能不能在知识库里打开；能读出后会自动再比对。",
                    "Clients still see the version of " + day + ". Check that these notes open in your vault; they are compared again once they can be read.");
        }
        if (changes.found() && changes.unreadable() > 0) text += LangText.of("另外，有 " + changes.unreadable() + " 篇笔记这次读不出，判断不了有没有变化，标题里的数字可能不准。",
                " Notes that can't be read right now: " + changes.unreadable() + ". Whether they changed is unknown, so the number in the title may be off.");
        // Nothing certain and nothing said before: listed, but not as something new to read.
        String since = reminder == null ? publishedAt : reminder.since(), readAt = reminder == null ? publishedAt : reminder.readAt();
        String name = projects.findById(localProjectId).map(Project::getName).orElse("");
        return new Entry(localProjectId + ":" + OUTDATED, id(), LangText.of("客户问答助手", "Client Q&A Assistant"), "CLIENT_AGENT_OUTDATED",
                title, text, localProjectId, "local-project:" + localProjectId, name, instant(since), instant(readAt),
                "none", target(localProjectId));
    }

    private static String money(Object cents, Object currency) {
        if (!(cents instanceof Number n)) return "";
        String amount = java.math.BigDecimal.valueOf(n.longValue(), 2).stripTrailingZeros().toPlainString();
        return "CNY".equals(currency) ? LangText.of(amount + " 元", "¥" + amount) : LangText.of(amount + " 美元", "US$" + amount);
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

    private List<Map<String, Object>> fetch(CloudSyncService.RawResponse r) {
        if (r.status() == 404) return List.of();   // case library without client agents, or without reminders yet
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
        if (value == null || !value.matches("[1-9][0-9]{0,18}:([1-9][0-9]{0,18}|balance|default|" + OUTDATED + "|spend-[1-9][0-9]{0,17})"))
            throw new IllegalArgumentException(LangText.of("这条待办暂不可用", "This to-do is unavailable"));
        return value.split(":", 2);
    }

    private static Instant instant(Object v) {
        if (!(v instanceof String s) || s.isBlank()) return null;
        try { return Instant.parse(s); } catch (RuntimeException e) { return null; }
    }
}
