// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ClientInvitationService;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Case-server runtime of the client Q&A agent (dev-board#1896, phases B2/B3).
 *
 * <ul>
 *   <li>Lawyers (writable, non-client members of the case) publish, pause and delete the agent, and work through
 *       the escalations (their to-dos).</li>
 *   <li>Access-code clients ask questions. The code is re-checked on every request and pins the client to its own
 *       case, the same gate as the portal's project chat; only codes issued to one named client may use it. A client
 *       sees only their own conversation.</li>
 *   <li>Answers are generated off the request thread and billed to the publishing lawyer's per-user platform key.
 *       If that fails, the question goes to the lawyer instead of failing silently.</li>
 * </ul>
 */
@Service
public class ClientAgentService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    private static final Logger log = LoggerFactory.getLogger(ClientAgentService.class);

    public static final int MAX_QUESTION_CHARS = 1000;
    static final int CLIENT_PER_10_MIN = 10;
    static final int CLIENT_PER_DAY = 60;
    static final int AGENT_PER_DAY = 300;
    static final int MAX_DOC_PATH = 500;
    static final int ANNOUNCE_AT_ONCE = 200;

    /** Refusals a portal client gets; the codes match the portal chat's so the UI handles both alike. */
    public static class ClientDenied extends RuntimeException {
        private final String reason;
        public ClientDenied(String reason, String message) { super(message); this.reason = reason; }
        public String reason() { return reason; }
    }
    /** A lawyer endpoint called by someone who is not a writable, non-client member of the case. */
    public static class Forbidden extends RuntimeException {
        public Forbidden() { super(LangText.of("无权管理这份案卷的客户问答助手", "You can't manage this case's client Q&A assistant")); }
    }
    /** Too many questions; {@code retrySeconds} is a hint for the UI. */
    public static class Limited extends RuntimeException {
        private final long retrySeconds;
        public Limited(long retrySeconds, String message) { super(message); this.retrySeconds = retrySeconds; }
        public long retrySeconds() { return retrySeconds; }
    }

    private final ClientAgentRepository agents;
    private final ClientAgentDocRepository docs;
    private final ClientAgentMessageRepository messages;
    private final ClientAgentEscalationRepository escalations;
    private final UserRepository users;
    private final ProjectMemberService permissions;
    private final ClientInvitationService invitations;
    private final ClientAgentRunner runner;
    private final ClientAgentBudget budget;
    private final ProjectInvitationRepository codes;
    private final ClientAgentSpendRepository spendRows;
    private final ProjectRepository projects;
    private final TransactionTemplate tx;
    private final Executor executor;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Loaded> cache = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private com.checkba.service.ai.PlatformAiKeyService platformKeys;

    private record Loaded(ClientAgentDefinition def, ClientAgentKnowledge knowledge, List<String> outline) {}

    @Autowired
    public ClientAgentService(ClientAgentRepository agents, ClientAgentDocRepository docs, ClientAgentMessageRepository messages,
                              ClientAgentEscalationRepository escalations, UserRepository users, ProjectMemberService permissions,
                              ClientInvitationService invitations, ClientAgentRunner runner, ClientAgentBudget budget,
                              ProjectInvitationRepository codes, ClientAgentSpendRepository spendRows, ProjectRepository projects, PlatformTransactionManager transactions) {
        this(agents, docs, messages, escalations, users, permissions, invitations, runner, budget, codes, spendRows, projects, transactions,
                new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), task -> {
                    Thread t = new Thread(task, "client-agent"); t.setDaemon(true); return t;
                }, new ThreadPoolExecutor.AbortPolicy()));
    }

    ClientAgentService(ClientAgentRepository agents, ClientAgentDocRepository docs, ClientAgentMessageRepository messages,
                       ClientAgentEscalationRepository escalations, UserRepository users, ProjectMemberService permissions,
                       ClientInvitationService invitations, ClientAgentRunner runner, ClientAgentBudget budget,
                       ProjectInvitationRepository codes, ClientAgentSpendRepository spendRows, ProjectRepository projects, PlatformTransactionManager transactions,
                       Executor executor) {
        this.agents = agents; this.docs = docs; this.messages = messages; this.escalations = escalations; this.users = users;
        this.permissions = permissions; this.invitations = invitations; this.runner = runner; this.budget = budget; this.codes = codes; this.spendRows = spendRows; this.projects = projects; this.executor = executor;
        this.tx = new TransactionTemplate(transactions);
        // Generation may start from afterCommit of the asking transaction (the busy fallback; tests run it inline).
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * False when the case has been deleted. Before changing what belongs to a case: takes the same lock as deleting it, so nothing is
     * written to a case that is being deleted (dev-board#3020). In every transaction this lock comes before the client's month,
     * its holds and the assistant.
     */
    private boolean lockCase(Long projectId) { return projects.lockForImWrite(projectId).isPresent(); }

    // ------------------------------------------------------------------ lawyer side

    public void requireLawyer(Long projectId, Long userId) {
        if (projectId == null || userId == null || isClientUser(userId) || permissions.isClient(projectId, userId)
                || !permissions.hasWriteRole(projectId, userId)) throw new Forbidden();
    }

    /** Publishes (or republishes) the agent with a fresh knowledge snapshot; the publisher becomes the payer. */
    public Map<String, Object> publish(Long projectId, Long userId, Map<String, Object> body) {
        requireLawyer(projectId, userId);
        permissions.requireActiveOwner(projectId);
        ClientAgentDefinition def = ClientAgentDefinition.from(body == null ? null : asMap(body.get("definition")));
        List<ClientAgentKnowledge.Doc> snapshot = docsFrom(body == null ? null : body.get("docs"));
        return tx.execute(status -> {
            if (!lockCase(projectId)) throw new Forbidden();
            ClientAgent agent = agents.findByProjectId(projectId).orElseGet(ClientAgent::new);
            Instant now = Instant.now();
            // An older assistant keeps "no limit chosen": it follows the default (dev-board#3010).
            if (agent.getId() == null) agent.setClientMonthlyLimitCents(budget.defaultCents());
            agent.setNoBalanceAt(null); agent.setNoBalanceReadAt(null); // perhaps another payer now
            agent.setProjectId(projectId);
            agent.setOwnerUserId(userId);
            agent.setDefinitionJson(write(def.toMap()));
            agent.setStatus("ACTIVE");
            agent.setVersion(agent.getVersion() + 1);
            agent.setDocCount(snapshot.size());
            agent.setTotalChars(snapshot.stream().mapToLong(d -> d.content().length()).sum());
            agent.setPublishedAt(now);
            agent.setUpdatedAt(now);
            agent = agents.saveAndFlush(agent);
            docs.deleteByAgentId(agent.getId());
            for (ClientAgentKnowledge.Doc d : snapshot) {
                ClientAgentDoc row = new ClientAgentDoc();
                row.setAgentId(agent.getId()); row.setPath(d.path()); row.setContent(d.content());
                docs.save(row);
            }
            return view(agent, userId);
        });
    }

    public Map<String, Object> get(Long projectId, Long userId) {
        requireLawyer(projectId, userId);
        return agents.findByProjectId(projectId).map(a -> view(a, userId)).orElseGet(() ->
                Map.of("exists", false, "limit", Map.of("currency", budget.currency(), "monthlyCents", budget.defaultCents())));
    }

    public Map<String, Object> setStatus(Long projectId, Long userId, String status) {
        requireLawyer(projectId, userId);
        if ("ACTIVE".equals(status)) permissions.requireActiveOwner(projectId);
        if (!"ACTIVE".equals(status) && !"PAUSED".equals(status)) throw new IllegalArgumentException(LangText.of("状态无效", "Invalid status"));
        return tx.execute(s -> {
            if (!lockCase(projectId)) throw new Forbidden();
            ClientAgent agent = agents.findByProjectId(projectId).orElseThrow(this::notPublished);
            agent.setStatus(status); agent.setUpdatedAt(Instant.now());
            return view(agents.saveAndFlush(agent), userId);
        });
    }

    /** What each client may cost per calendar month, in hundredths; counts from the next question on. 0 = every question goes to the lawyer. */
    public Map<String, Object> setLimit(Long projectId, Long userId, Object monthlyCents) {
        requireLawyer(projectId, userId);
        permissions.requireActiveOwner(projectId);
        if (!(monthlyCents instanceof Integer cents) || cents < 0 || cents > ClientAgentBudget.MAX_LIMIT_CENTS)
            throw new IllegalArgumentException(LangText.of("每月上限请填 0 到 " + ClientAgentBudget.MAX_LIMIT_CENTS / 100 + " 之间的金额",
                    "Enter a monthly limit between 0 and " + ClientAgentBudget.MAX_LIMIT_CENTS / 100));
        return tx.execute(s -> {
            if (!lockCase(projectId)) throw new Forbidden();
            List<ClientAgentSpend> month = budget.lockMonth(projectId);
            ClientAgent agent = agents.findByProjectId(projectId).orElseThrow(this::notPublished);
            Instant now = Instant.now();
            agent.setClientMonthlyLimitCents(cents); agent.setUpdatedAt(now);
            if (agent.getLimitNoticeAt() != null && agent.getLimitNoticeReadAt() == null) agent.setLimitNoticeReadAt(now);
            agent = agents.saveAndFlush(agent);
            budget.limitChanged(agent, month);
            return view(agent, userId);
        });
    }

    /** Reminders about money for the lawyers' message center: a client's month, the payer's balance, the default limit of older assistants. */
    public List<Map<String, Object>> notices(Long userId) {
        if (userId == null || isClientUser(userId)) throw new Forbidden();
        List<Map<String, Object>> out = new ArrayList<>();
        Map<Long, Optional<ClientAgent>> mine = new HashMap<>();
        java.util.function.Function<Long, Optional<ClientAgent>> agentOf = p -> mine.computeIfAbsent(p, id ->
                !permissions.isClient(id, userId) && permissions.hasWriteRole(id, userId) ? agents.findByProjectId(id) : Optional.empty());
        for (ClientAgent row : agents.findByNoBalanceAtIsNotNullOrLimitNoticeAtIsNotNull()) agentOf.apply(row.getProjectId()).ifPresent(a -> {
            if (a.getNoBalanceAt() != null) out.add(notice(a, "balance", "NO_CREDITS", a.getNoBalanceAt(), a.getNoBalanceReadAt()));
            // Said once: gone some time after it was read.
            if (a.getLimitNoticeAt() != null && (a.getLimitNoticeReadAt() == null || a.getLimitNoticeReadAt().isAfter(Instant.now().minus(Duration.ofDays(30)))))
                out.add(notice(a, "default", "DEFAULT_LIMIT", a.getLimitNoticeAt(), a.getLimitNoticeReadAt()));
        });
        for (ClientAgentSpend spend : spendRows.findByMonthAndNoticeLevelGreaterThanOrderByIdDesc(budget.month(), 0)) {
            agentOf.apply(spend.getProjectId()).ifPresent(a -> {
                int level = spend.getNoticeLevel();
                Map<String, Object> n = notice(a, "spend-" + spend.getId(), level >= ClientAgentBudget.USED_UP ? "LIMIT_REACHED" : level >= ClientAgentBudget.SHORT ? "LIMIT_SHORT" : "LIMIT_NEAR",
                        spend.getNoticeAt(), spend.getReadAt());
                n.put("clientName", displayName(spend.getClientUserId()));
                n.put("usedCents", ClientAgentBudget.cents(spend.getUsedMicros()));
                if (spend.getRefusedMicros() != null) n.put("questionCents", ClientAgentBudget.cents(spend.getRefusedMicros()));
                out.add(n);
            });
            if (out.size() >= 200) break;
        }
        return out;
    }

    private Map<String, Object> notice(ClientAgent a, String key, String kind, Instant at, Instant readAt) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);
        out.put("kind", kind);
        out.put("projectId", a.getProjectId());
        out.put("currency", budget.currency());
        out.put("monthlyCents", budget.limitCents(a));
        out.put("at", at.toString());
        out.put("readAt", readAt == null ? null : readAt.toString());
        return out;
    }

    public void markNoticeRead(Long projectId, Long userId, String key) {
        requireLawyer(projectId, userId);
        Instant now = Instant.now();
        tx.executeWithoutResult(s -> {
            if (key != null && key.matches("spend-[1-9][0-9]{0,17}")) {
                spendRows.findById(Long.valueOf(key.substring(6))).filter(x -> projectId.equals(x.getProjectId()) && x.getReadAt() == null)
                        .ifPresent(x -> spendRows.read(x.getId(), x.getNoticeLevel(), now));
            } else if ("balance".equals(key)) agents.noBalanceRead(projectId, now);
            else if ("default".equals(key)) agents.limitNoticeRead(projectId, now);
            else throw new IllegalArgumentException(LangText.of("这条提醒不存在", "Reminder not found"));
        });
    }

    /** Removes the agent, its knowledge, its conversations and its to-dos. What its clients cost this month stays counted. */
    public void delete(Long projectId, Long userId) {
        requireLawyer(projectId, userId);
        tx.executeWithoutResult(s -> projects.lockForImWrite(projectId).flatMap(p -> agents.findByProjectId(projectId)).ifPresent(agent -> {
            docs.deleteByAgentId(agent.getId());
            messages.deleteByAgentId(agent.getId());
            escalations.deleteByAgentId(agent.getId());
            agents.delete(agent);
        }));
    }

    public List<Map<String, Object>> escalations(Long projectId, Long userId) {
        requireLawyer(projectId, userId);
        return escalations.findByProjectIdOrderByIdDesc(projectId, PageRequest.of(0, 200)).stream().map(this::escalationView).toList();
    }

    /** Open to-dos across every case where this lawyer may act: the desktop message center reads this. */
    public List<Map<String, Object>> mine(Long userId) {
        if (userId == null || isClientUser(userId)) throw new Forbidden();
        List<Map<String, Object>> out = new ArrayList<>();
        Map<Long, Boolean> allowed = new HashMap<>();
        for (ClientAgentEscalation e : escalations.findByStatusOrderByIdDesc("OPEN", PageRequest.of(0, 1000))) {
            boolean ok = allowed.computeIfAbsent(e.getProjectId(), p -> !permissions.isClient(p, userId) && permissions.hasWriteRole(p, userId));
            if (ok) out.add(escalationView(e));
            if (out.size() >= 200) break;
        }
        return out;
    }

    /** Marks a to-do done; a non-blank reply is posted into the client's conversation as the lawyer's. */
    public Map<String, Object> resolve(Long projectId, Long userId, Long escalationId, String reply) {
        requireLawyer(projectId, userId);
        String text = reply == null ? "" : reply.strip();
        if (text.length() > 4000) throw new IllegalArgumentException(LangText.of("回复不能超过 4000 字", "A reply can't exceed 4000 characters"));
        return tx.execute(s -> {
            if (!lockCase(projectId)) throw new Forbidden();
            ClientAgentEscalation e = escalations.findById(escalationId).filter(x -> projectId.equals(x.getProjectId()))
                    .orElseThrow(() -> new IllegalArgumentException(LangText.of("待办不存在", "To-do not found")));
            if ("DONE".equals(e.getStatus())) return escalationView(e);
            Instant now = Instant.now();
            if (!text.isEmpty()) {
                ClientAgentMessage m = new ClientAgentMessage();
                m.setAgentId(e.getAgentId()); m.setProjectId(projectId); m.setClientUserId(e.getClientUserId());
                m.setRole("LAWYER"); m.setText(text); m.setStatus("done"); m.setEscalationId(e.getId());
                m.setAuthorName(clip(lawyerSignature(e.getAgentId(), userId), 100)); m.setCreatedAt(now);
                messages.save(m);
                e.setReply(text);
            }
            e.setStatus("DONE"); e.setHandledBy(userId); e.setHandledAt(now);
            if (e.getReadAt() == null) e.setReadAt(now);
            return escalationView(escalations.saveAndFlush(e));
        });
    }

    public void markRead(Long projectId, Long userId, Long escalationId) {
        requireLawyer(projectId, userId);
        tx.executeWithoutResult(s -> escalations.findById(escalationId).filter(x -> projectId.equals(x.getProjectId()))
                .filter(x -> x.getReadAt() == null).ifPresent(x -> { x.setReadAt(Instant.now()); escalations.save(x); }));
    }

    private Map<String, Object> view(ClientAgent a, Long viewer) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("exists", true);
        out.put("status", a.getStatus());
        // With the version, how a computer recognises what it published: another number once deleted and published anew (dev-board#3010).
        out.put("agentId", a.getId());
        out.put("version", a.getVersion());
        out.put("publishedAt", a.getPublishedAt().toString());
        out.put("docCount", a.getDocCount());
        out.put("totalChars", a.getTotalChars());
        out.put("definition", definition(a).toMap());
        out.put("publishedBy", displayName(a.getOwnerUserId()));
        out.put("publishedByMe", Objects.equals(a.getOwnerUserId(), viewer));
        out.put("openEscalations", escalations.countByProjectIdAndStatus(a.getProjectId(), "OPEN"));
        // Whether the payer's account is bridged with an AI key here; without one every question goes to the lawyer.
        out.put("billingReady", platformKeys == null || platformKeys.resolve(a.getOwnerUserId()).isPresent());
        out.put("limit", limitView(a));
        out.put("noBalanceAt", a.getNoBalanceAt() == null ? null : a.getNoBalanceAt().toString());
        return out;
    }

    /** The desktop takes a missing "limit" for a case library that does not have limits yet. */
    private Map<String, Object> limitView(ClientAgent a) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("currency", budget.currency());
        out.put("monthlyCents", budget.limitCents(a));
        out.put("isDefault", budget.limitCents(a) == budget.defaultCents());
        out.put("maxCents", ClientAgentBudget.MAX_LIMIT_CENTS);
        out.put("month", budget.month());
        out.put("clients", codes.findByProjectIdAndType(a.getProjectId(), "CLIENT_NAMED").stream().map(ProjectInvitation::getRelatedUserId)
                .filter(Objects::nonNull).distinct().filter(id -> users.findById(id).flatMap(invitations::activeInvitationFor)
                        .filter(c -> a.getProjectId().equals(c.getProjectId())).isPresent()).count());
        Map<Long, Long> unconfirmed = budget.unconfirmed(a.getProjectId());
        out.put("spent", budget.thisMonth(a.getProjectId()).stream().filter(x -> x.getUsedMicros() > 0 || x.getNoticeLevel() > 0).map(x -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("clientName", displayName(x.getClientUserId()));
            row.put("cents", ClientAgentBudget.cents(x.getUsedMicros()));
            row.put("heldCents", ClientAgentBudget.cents(unconfirmed.getOrDefault(x.getClientUserId(), 0L))); // part of "cents"
            row.put("level", x.getNoticeLevel());
            return row;
        }).toList());
        return out;
    }

    private Map<String, Object> escalationView(ClientAgentEscalation e) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", e.getId());
        out.put("projectId", e.getProjectId());
        out.put("clientName", com.checkba.service.account.AccountNames.shown(accountNames, e.getClientUserId(),
                com.checkba.service.LocalIdentityService.displayNameOf(e.getClientName())));
        out.put("question", e.getQuestion());
        out.put("reason", forClient(e.getReason())); // an older desktop has no words for the newer reasons
        out.put("reasonCode", e.getReason());
        out.put("detail", e.getDetail());
        out.put("status", e.getStatus());
        out.put("reply", e.getReply());
        out.put("createdAt", e.getCreatedAt().toString());
        out.put("handledAt", e.getHandledAt() == null ? null : e.getHandledAt().toString());
        out.put("readAt", e.getReadAt() == null ? null : e.getReadAt().toString());
        return out;
    }

    // ------------------------------------------------------------------ client side

    /** The project this access-code client may use the agent in; throws {@link ClientDenied} otherwise. */
    public Long requireClient(Long userId) {
        User caller = userId == null ? null : users.findById(userId).orElse(null);
        if (caller == null || !"CLIENT".equals(caller.getRole()))
            throw new ClientDenied("ACTION_NOT_ALLOWED", LangText.of("仅受邀客户可以使用", "Only invited clients can use this"));
        ProjectInvitation code = invitations.activeInvitationFor(caller).orElse(null);
        if (code == null) {
            // Someone still in the project whose shared code is closed to new sign-ins keeps the shared-code answer.
            switch (invitations.inactiveCodeReason(caller)) {
                case ACCESS_REVOKED -> throw new ClientDenied("ACCESS_REVOKED", LangText.of("律师已收回你的访问权限", "Your lawyer has withdrawn your access"));
                case SHARED_CODE -> throw genericCodeDenied();
                case CASE_DELETED -> throw caseDeleted();
                default -> throw new ClientDenied("CODE_INACTIVE", LangText.of("访问码已失效，请向律师索取新的访问码", "This access code is no longer valid; ask your lawyer for a new one"));
            }
        }
        if (!"CLIENT_NAMED".equals(code.getType())) throw genericCodeDenied();
        return code.getProjectId();
    }

    private static ClientDenied caseDeleted() {
        return new ClientDenied("CASE_CLOSED", LangText.of("这份案卷已停用，不能再向 AI 问答助手提问，请直接联系律师",
                "This case has been closed, so the AI assistant can no longer be used; please contact your lawyer directly"));
    }

    private static ClientDenied genericCodeDenied() {
        return new ClientDenied("GENERIC_CODE", LangText.of("请使用律师为你单独签发的访问码", "Please use the access code your lawyer issued to you personally"));
    }

    public Map<String, Object> portal(Long userId) {
        Long projectId = requireClient(userId);
        ClientAgent agent = agents.findByProjectId(projectId).filter(a -> "ACTIVE".equals(a.getStatus())).orElse(null);
        if (agent == null) return Map.of("available", false);
        ClientAgentDefinition def = definition(agent);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("available", true);
        out.put("projectId", projectId);
        out.put("name", def.displayName());
        out.put("greeting", def.greeting());
        out.put("lawyerName", def.lawyerLabel());
        out.put("lawyerSignature", lawyerSignature(agent, null));
        return out;
    }

    public Map<String, Object> clientMessages(Long userId, Long afterId) {
        Long projectId = requireClient(userId);
        ClientAgent agent = agents.findByProjectId(projectId).orElse(null);
        if (agent == null) return Map.of("messages", List.of());
        List<ClientAgentMessage> rows;
        if (afterId != null && afterId > 0) {
            rows = messages.findByAgentIdAndClientUserIdAndIdGreaterThanOrderByIdAsc(agent.getId(), userId, afterId, PageRequest.of(0, 100));
        } else {
            rows = new ArrayList<>(messages.findByAgentIdAndClientUserIdOrderByIdDesc(agent.getId(), userId, PageRequest.of(0, 100)));
            Collections.reverse(rows);
        }
        return Map.of("messages", rows.stream().map(this::messageView).toList());
    }

    /** Pending/updated lines must be re-read: returns the given ids' current state too. */
    public List<Map<String, Object>> clientMessagesById(Long userId, Collection<Long> ids) {
        Long projectId = requireClient(userId);
        ClientAgent agent = agents.findByProjectId(projectId).orElse(null);
        if (agent == null || ids == null || ids.isEmpty()) return List.of();
        return messages.findAllById(ids.stream().limit(50).toList()).stream()
                .filter(m -> agent.getId().equals(m.getAgentId()) && userId.equals(m.getClientUserId()))
                .sorted(Comparator.comparing(ClientAgentMessage::getId)).map(this::messageView).toList();
    }

    public Map<String, Object> ask(Long userId, String text, String clientMessageId) {
        Long projectId = requireClient(userId);
        String question = text == null ? "" : text.strip();
        if (question.isEmpty()) throw new IllegalArgumentException(LangText.of("请输入问题", "Please type a question"));
        if (question.length() > MAX_QUESTION_CHARS)
            throw new IllegalArgumentException(LangText.of("问题不能超过 " + MAX_QUESTION_CHARS + " 字", "A question can't exceed " + MAX_QUESTION_CHARS + " characters"));
        String key = clientMessageId == null ? null : clip(clientMessageId.strip(), 64);
        String language = LangText.localeCode();
        Map<String, Object> result = tx.execute(s -> {
            users.lockStorageOwner(userId);
            if (!lockCase(projectId)) throw caseDeleted();
            ClientAgent agent = agents.findByProjectId(projectId).filter(a -> "ACTIVE".equals(a.getStatus()))
                    .orElseThrow(() -> new IllegalArgumentException(LangText.of("律师暂未开放 AI 问答助手", "Your lawyer hasn't opened the AI assistant")));
            if (key != null && !key.isEmpty()) {
                Optional<ClientAgentMessage> same = messages.findFirstByAgentIdAndClientUserIdAndClientMessageId(agent.getId(), userId, key);
                if (same.isPresent()) return Map.<String, Object>of("question", messageView(same.get()), "replay", true);
            }
            permissions.requireActiveOwner(projectId);
            Instant now = Instant.now();
            if (messages.existsByClientUserIdAndStatus(userId, "pending"))
                throw new Limited(5, LangText.of("上一个问题还在回答中，请稍候", "The previous question is still being answered; please wait"));
            if (messages.countByClientUserIdAndRoleAndCreatedAtAfter(userId, "CLIENT", now.minus(Duration.ofMinutes(10))) >= CLIENT_PER_10_MIN)
                throw new Limited(600, LangText.of("提问太频繁，请过几分钟再问", "You're asking too often; please try again in a few minutes"));
            if (messages.countByClientUserIdAndRoleAndCreatedAtAfter(userId, "CLIENT", now.minus(Duration.ofDays(1))) >= CLIENT_PER_DAY)
                throw new Limited(3600, LangText.of("今天的提问次数已用完，请明天再问，或直接联系律师", "You've reached today's limit; please try tomorrow or contact your lawyer directly"));
            boolean agentBusy = messages.countByAgentIdAndRoleAndCreatedAtAfter(agent.getId(), "AI", now.minus(Duration.ofDays(1))) >= AGENT_PER_DAY;
            ClientAgentMessage q = new ClientAgentMessage();
            q.setAgentId(agent.getId()); q.setProjectId(projectId); q.setClientUserId(userId); q.setRole("CLIENT");
            q.setText(question); q.setStatus("done"); q.setClientMessageId(key == null || key.isEmpty() ? null : key); q.setCreatedAt(now);
            q.setAuthorName(clip(displayName(userId), 100));
            q = messages.saveAndFlush(q);
            ClientAgentMessage a = new ClientAgentMessage();
            a.setAgentId(agent.getId()); a.setProjectId(projectId); a.setClientUserId(userId); a.setRole("AI");
            a.setText(""); a.setStatus("pending"); a.setCreatedAt(now);
            a = messages.saveAndFlush(a);
            if (agentBusy) {
                // The lawyer's daily budget is spent: no model call, the question goes to the lawyer.
                finishEscalated(a, q, agent, ClientAgentPolicy.Result.escalate(ClientAgentPolicy.Reason.UNAVAILABLE, "daily limit"));
                return Map.<String, Object>of("question", messageView(q), "answer", messageView(a));
            }
            long answerId = a.getId();
            Runnable launch = () -> {
                try { executor.execute(() -> com.checkba.service.AppLanguageScope.run(language, () -> generate(answerId))); }
                catch (RejectedExecutionException busy) { generateFallback(answerId); }
            };
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCommit() { launch.run(); }
                });
            } else launch.run();
            return Map.<String, Object>of("question", messageView(q), "answer", messageView(a));
        });
        return result;
    }

    /** The client presses 「请律师处理」 under an AI reply: its question becomes a to-do (once). */
    public Map<String, Object> requestLawyer(Long userId, Long answerMessageId) {
        Long projectId = requireClient(userId);
        return tx.execute(s -> {
            if (!lockCase(projectId)) throw caseDeleted();
            ClientAgentMessage a = messages.findById(answerMessageId == null ? -1L : answerMessageId)
                    .filter(m -> userId.equals(m.getClientUserId()) && projectId.equals(m.getProjectId()) && "AI".equals(m.getRole()))
                    .orElseThrow(() -> new IllegalArgumentException(LangText.of("消息不存在", "Message not found")));
            if (a.getEscalationId() != null || "pending".equals(a.getStatus())) return messageView(a);
            ClientAgent agent = agents.findById(a.getAgentId()).orElseThrow(this::notPublished);
            ClientAgentMessage q = questionBefore(a);
            ClientAgentEscalation e = escalate(agent, q, ClientAgentPolicy.Reason.ASKED_FOR_LAWYER, "");
            a.setEscalationId(e.getId());
            return messageView(messages.saveAndFlush(a));
        });
    }

    private static String forClient(String reason) {
        return reason == null ? null : ClientAgentPolicy.Reason.valueOf(reason).forClient().name();
    }

    private Map<String, Object> messageView(ClientAgentMessage m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", m.getId());
        out.put("role", m.getRole());
        out.put("text", m.getText());
        out.put("status", m.getStatus());
        out.put("outcome", m.getOutcome());
        out.put("reason", forClient(m.getReason()));
        out.put("escalated", m.getEscalationId() != null);
        // dev-board#2142: a client never sees a lawyer's phone or email, even masked; older rows are blanked on read.
        out.put("authorName", "CLIENT".equals(m.getRole()) ? null
                : "LAWYER".equals(m.getRole()) ? lawyerName(m) : com.checkba.service.LocalIdentityService.displayNameOf(m.getAuthorName()));
        List<String> sources = m.getSourcesJson() == null ? List.of() : readList(m.getSourcesJson());
        out.put("sources", sources.stream().map(ClientAgentKnowledge::title).toList());
        out.put("createdAt", m.getCreatedAt().toString());
        return out;
    }

    /** The answer itself records only a name; who gave it is on the question it answers. */
    private String lawyerName(ClientAgentMessage m) {
        Long lawyer = accountNames == null || m.getEscalationId() == null ? null
                : escalations.findById(m.getEscalationId()).map(ClientAgentEscalation::getHandledBy).orElse(null);
        return com.checkba.service.account.AccountNames.shown(accountNames, lawyer, com.checkba.service.ContactDetails.looksLike(m.getAuthorName()) ? ""
                : com.checkba.service.LocalIdentityService.displayNameOf(m.getAuthorName()));
    }

    // ------------------------------------------------------------------ generation

    void generate(long answerId) {
        ClientAgentMessage a = messages.findById(answerId).orElse(null);
        if (a == null || !"pending".equals(a.getStatus())) return;
        ClientAgent agent = agents.findById(a.getAgentId()).orElse(null);
        if (agent == null) return; // deleted with its case; nothing below would be written either
        ClientAgentMessage q;
        try {
            q = questionBefore(a);
        } catch (IllegalStateException missing) {
            if (!messages.existsById(answerId)) return; // the case went between the two reads, both rows with it
            throw missing;
        }
        ClientAgentPolicy.Result result;
        if (!"ACTIVE".equals(agent.getStatus())) {
            result = ClientAgentPolicy.Result.escalate(ClientAgentPolicy.Reason.UNAVAILABLE, "paused");
        } else if (isClientUser(agent.getOwnerUserId()) || !permissions.hasWritePermission(agent.getProjectId(), agent.getOwnerUserId())) {
            // The paying lawyer has left the case: nobody may be billed, so the lawyers handle it.
            result = ClientAgentPolicy.Result.escalate(ClientAgentPolicy.Reason.UNAVAILABLE, "owner left");
        } else {
            try {
                Loaded loaded = load(agent);
                // The lawyer pays, the client asks: the region check needs both (dev-board#2990).
                result = com.checkba.service.ai.PlatformAiUserScope.callAskedBy(a.getClientUserId(), () ->
                        runner.answer(agent.getOwnerUserId(), loaded.def(), loaded.knowledge(), loaded.outline(),
                                history(a), q.getText(), "client-agent:" + agent.getId(), budget.meter(agent, a.getClientUserId())));
            } catch (RuntimeException failure) {
                log.warn("client agent {} answer {} failed: {}", agent.getId(), answerId, LogSafe.why(failure));
                boolean noBalance = com.checkba.service.ai.LlmErrorClassifier.isPayerBalance(failure);
                if (noBalance) tx.executeWithoutResult(s -> agents.noBalance(agent.getId(), Instant.now()));
                result = ClientAgentPolicy.Result.escalate(noBalance ? ClientAgentPolicy.Reason.NO_CREDITS : ClientAgentPolicy.Reason.UNAVAILABLE, noBalance ? "" : clip(failure instanceof com.checkba.service.account.AccountException ? failure.getMessage() : failure.getClass().getSimpleName(), 300));
            }
        }
        ClientAgentPolicy.Result done = result;
        tx.executeWithoutResult(s -> {
            if (!lockCase(a.getProjectId())) return; // the case was deleted meanwhile, its conversations with it
            ClientAgentMessage fresh = messages.findById(answerId).orElse(null);
            if (fresh == null || !"pending".equals(fresh.getStatus())) return;
            ClientAgent current = agents.findById(fresh.getAgentId()).orElse(null);
            if (current == null) return;
            if (done.outcome() == ClientAgentPolicy.Outcome.ANSWERED) {
                fresh.setText(done.answer()); fresh.setOutcome("ANSWERED"); fresh.setStatus("done");
                fresh.setSourcesJson(clip(write(done.sources()), 2000));
                fresh.setAuthorName(clip(definition(current).displayName(), 100));
                messages.save(fresh);
            } else {
                finishEscalated(fresh, questionBefore(fresh), current, done);
            }
        });
    }

    private void generateFallback(long answerId) {
        tx.executeWithoutResult(s -> messages.findById(answerId).filter(m -> "pending".equals(m.getStatus()) && lockCase(m.getProjectId())).ifPresent(a -> {
            ClientAgent agent = agents.findById(a.getAgentId()).orElse(null);
            if (agent != null) finishEscalated(a, questionBefore(a), agent, ClientAgentPolicy.Result.escalate(ClientAgentPolicy.Reason.UNAVAILABLE, "busy"));
        }));
    }

    private void finishEscalated(ClientAgentMessage a, ClientAgentMessage q, ClientAgent agent, ClientAgentPolicy.Result result) {
        ClientAgentDefinition def = definition(agent);
        ClientAgentEscalation e = escalate(agent, q, result.reason(), result.detail());
        a.setText(ClientAgentPolicy.escalatedText(def));
        a.setOutcome("ESCALATED"); a.setReason(result.reason().forClient().name()); a.setStatus("done"); a.setEscalationId(e.getId());
        a.setAuthorName(clip(def.displayName(), 100));
        messages.save(a);
    }

    private ClientAgentEscalation escalate(ClientAgent agent, ClientAgentMessage q, ClientAgentPolicy.Reason reason, String detail) {
        Optional<ClientAgentEscalation> existing = escalations.findFirstByQuestionMessageId(q.getId());
        if (existing.isPresent()) return existing.get();
        ClientAgentEscalation e = new ClientAgentEscalation();
        e.setAgentId(agent.getId()); e.setProjectId(agent.getProjectId()); e.setClientUserId(q.getClientUserId());
        e.setClientName(clip(displayName(q.getClientUserId()), 100)); e.setQuestionMessageId(q.getId());
        e.setQuestion(clip(q.getText(), 4000)); e.setReason(reason.name()); e.setDetail(clip(detail, 300));
        e.setStatus("OPEN"); e.setCreatedAt(Instant.now());
        return escalations.saveAndFlush(e);
    }

    private ClientAgentMessage questionBefore(ClientAgentMessage a) {
        return messages.findByAgentIdAndClientUserIdOrderByIdDesc(a.getAgentId(), a.getClientUserId(), PageRequest.of(0, 50)).stream()
                .filter(m -> m.getId() < a.getId() && "CLIENT".equals(m.getRole())).findFirst()
                .orElseThrow(() -> new IllegalStateException("question missing"));
    }

    private List<ClientAgentPolicy.Turn> history(ClientAgentMessage a) {
        List<ClientAgentMessage> rows = new ArrayList<>(messages.findByAgentIdAndClientUserIdOrderByIdDesc(a.getAgentId(), a.getClientUserId(), PageRequest.of(0, 20)));
        Collections.reverse(rows);
        List<ClientAgentPolicy.Turn> out = new ArrayList<>();
        String pending = null;
        for (ClientAgentMessage m : rows) {
            if (m.getId() >= a.getId()) break;
            if ("CLIENT".equals(m.getRole())) pending = m.getText();
            else if (pending != null && "ANSWERED".equals(m.getOutcome())) { out.add(new ClientAgentPolicy.Turn(pending, m.getText())); pending = null; }
        }
        // The last CLIENT line before this answer is the question itself, not history.
        return out;
    }

    private Loaded load(ClientAgent agent) {
        String key = agent.getId() + ":" + agent.getVersion();
        Loaded hit = cache.get(key);
        if (hit != null) return hit;
        List<ClientAgentKnowledge.Doc> list = docs.findByAgentIdOrderByPathAsc(agent.getId()).stream()
                .filter(d -> !ClientAgentDefinition.isInternalMemoryPath(d.getPath()))
                .map(d -> new ClientAgentKnowledge.Doc(d.getPath(), d.getContent())).toList();
        Loaded loaded = new Loaded(definition(agent), new ClientAgentKnowledge(list), ClientAgentKnowledge.titles(list, 60));
        cache.keySet().removeIf(k -> k.startsWith(agent.getId() + ":"));
        cache.put(key, loaded);
        return loaded;
    }

    /** Notes of assistants that are gone leave the memory too, whoever deleted them and on whichever server. */
    @Scheduled(fixedDelay = 300_000)
    public void forgetDeleted() { cache.keySet().removeIf(k -> !agents.existsById(Long.valueOf(k.substring(0, k.indexOf(':'))))); }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        tx.executeWithoutResult(s -> {
            for (ClientAgentMessage a : messages.findByStatus("pending")) {
                a.setStatus("failed");
                a.setText(LangText.of("服务重新启动，这个问题没有答完，请重新提问", "The service restarted before this was answered; please ask again"));
                messages.save(a);
            }
        });
    }

    /** Assistants published before limits existed now follow the default: their lawyers are told once (dev-board#3010). */
    @EventListener(ApplicationReadyEvent.class)
    public void announceDefaultLimit() {
        long after = 0;
        while (true) { // a few at a time: publishing and answering go on meanwhile
            List<Long> some = agents.withoutLimitNotice(after, PageRequest.of(0, ANNOUNCE_AT_ONCE));
            if (some.isEmpty()) return;
            tx.executeWithoutResult(s -> agents.announceDefaultLimit(some, Instant.now()));
            after = some.get(some.size() - 1);
        }
    }

    @PreDestroy
    public void close() { if (executor instanceof ExecutorService service) service.shutdownNow(); }

    // ------------------------------------------------------------------ helpers

    static List<ClientAgentKnowledge.Doc> docsFrom(Object raw) {
        List<ClientAgentKnowledge.Doc> out = new ArrayList<>();
        if (!(raw instanceof Collection<?> list)) return out;
        if (list.size() > ClientAgentKnowledge.MAX_DOCS)
            throw new IllegalArgumentException(LangText.of("资料不能超过 " + ClientAgentKnowledge.MAX_DOCS + " 篇笔记", "At most " + ClientAgentKnowledge.MAX_DOCS + " notes can be published"));
        long total = 0;
        Set<String> seen = new HashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("path") instanceof String path) || !(m.get("content") instanceof String content)) continue;
            String p = path.strip();
            if (p.isEmpty() || p.length() > MAX_DOC_PATH || ClientAgentDefinition.isInternalMemoryPath(p) || !seen.add(p)) continue;
            total += content.length();
            if (total > ClientAgentKnowledge.MAX_TOTAL_CHARS)
                throw new IllegalArgumentException(LangText.of("资料总量超过上限（200 万字），请少选几个文件夹", "The notes exceed the 2-million-character limit; please select fewer folders"));
            out.add(new ClientAgentKnowledge.Doc(p, content));
        }
        return out;
    }

    private ClientAgentDefinition definition(ClientAgent agent) { return ClientAgentDefinition.from(read(agent.getDefinitionJson())); }

    private boolean isClientUser(Long userId) {
        return userId != null && users.findById(userId).map(User::getRole).filter("CLIENT"::equals).isPresent();
    }

    private String displayName(Long userId) {
        return userId == null ? "" : users.findById(userId).map(u -> u.getDisplayName() != null && !u.getDisplayName().isBlank()
                ? u.getDisplayName() : Objects.toString(u.getUsername(), "")).orElseGet(() -> com.checkba.service.account.AccountNames.shown(accountNames, userId, ""));
    }

    /**
     * dev-board#2142: how a lawyer's reply is signed for the client. The assistant's lawyer name first, then the lawyer's
     * display name if it is a name (a website-bridged account's display name is its masked phone), else blank: the portal
     * then shows a neutral "Lawyer". Never the username, phone or email.
     */
    private String lawyerSignature(Long agentId, Long lawyerUserId) {
        return lawyerSignature(agentId == null ? null : agents.findById(agentId).orElse(null), lawyerUserId);
    }

    private String lawyerSignature(ClientAgent agent, Long lawyerUserId) {
        String named = agent == null ? "" : Objects.toString(definition(agent).lawyerName(), "").strip();
        if (!named.isEmpty() && !com.checkba.service.ContactDetails.looksLike(named)) return named;
        String shown = lawyerUserId == null ? "" : users.findById(lawyerUserId).map(u -> Objects.toString(u.getDisplayName(), "").strip()).orElse("");
        return com.checkba.service.ContactDetails.looksLike(shown) ? "" : shown;
    }

    private IllegalArgumentException notPublished() {
        return new IllegalArgumentException(LangText.of("这份案卷还没有发布客户问答助手", "This case has no published client Q&A assistant"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) { return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of(); }

    private String write(Object o) {
        try { return json.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private Map<String, Object> read(String s) {
        try { return json.readValue(s, new TypeReference<Map<String, Object>>() {}); } catch (Exception e) { return Map.of(); }
    }

    private List<String> readList(String s) {
        try { return json.readValue(s, new TypeReference<List<String>>() {}); } catch (Exception e) { return List.of(); }
    }

    static String clip(String s, int max) { return s == null ? null : s.length() > max ? s.substring(0, max) : s; }
}
