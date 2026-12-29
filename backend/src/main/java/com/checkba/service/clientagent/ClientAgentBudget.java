// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.ClientAgent;
import com.checkba.model.entity.ClientAgentHold;
import com.checkba.model.entity.ClientAgentSpend;
import com.checkba.repository.ClientAgentHoldRepository;
import com.checkba.repository.ClientAgentRepository;
import com.checkba.repository.ClientAgentSpendRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ai.LlmErrorClassifier;
import com.checkba.util.LogSafe;
import dev.langchain4j.model.output.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * The monthly limit of what each client of a client assistant may cost the paying lawyer (dev-board#3010). The most a
 * question can cost is written down before the model is asked, one {@link ClientAgentHold} per model, and corrected
 * afterwards. {@link #tidy} deals with those nobody corrected: what was never sent is given back, what was sent counts
 * at the most it can have cost. Only lawyers ever see any of this.
 *
 * <p>Locks are always taken in this order: the case, the client's month, its holds, the assistant.
 */
@Service
public class ClientAgentBudget {

    static final int DEFAULT_CNY_CENTS = 3000, DEFAULT_USD_CENTS = 500;
    static final int MAX_LIMIT_CENTS = 1_000_000;
    /** {@link ClientAgentSpend#getNoticeLevel()}: 80% used, a question did not fit into what is left, all used. */
    static final int REMIND_AT = 80, SHORT = 90, USED_UP = 100;
    /** A question takes a minute at most; whatever is still open after this has nobody waiting for it. */
    static final Duration ABANDONED = Duration.ofMinutes(10);

    private static final Logger log = LoggerFactory.getLogger(ClientAgentBudget.class);

    private final ClientAgentSpendRepository spends;
    private final ClientAgentHoldRepository holds;
    private final ClientAgentRepository agents;
    private final ProjectRepository projects;
    private final ClientAgentCost cost;
    private final TransactionTemplate tx;

    public ClientAgentBudget(ClientAgentSpendRepository spends, ClientAgentHoldRepository holds, ClientAgentRepository agents, ProjectRepository projects, ClientAgentCost cost, PlatformTransactionManager transactions) {
        this.spends = spends; this.holds = holds; this.agents = agents; this.projects = projects; this.cost = cost;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public String currency() { return cost.currency(); }
    public String month() { return cost.month(Instant.now()); }
    public int defaultCents() { return "CNY".equals(cost.currency()) ? DEFAULT_CNY_CENTS : DEFAULT_USD_CENTS; }
    public int limitCents(ClientAgent agent) { return agent.getClientMonthlyLimitCents() == null ? defaultCents() : agent.getClientMonthlyLimitCents(); }
    static long micros(int cents) { return cents * 10_000L; }
    /** Rounded up: shown as "about", never less than what was counted. */
    public static long cents(long micros) { return (micros + 9_999) / 10_000; }

    public List<ClientAgentSpend> thisMonth(Long projectId) { return spends.findByProjectIdAndMonthOrderByIdAsc(projectId, month()); }

    /** Per client, the part of this month's millionths that is counted at the most because the real usage is not known (yet). */
    public Map<Long, Long> unconfirmed(Long projectId) {
        Map<Long, Long> out = new HashMap<>();
        for (Object[] row : holds.unconfirmed(projectId, month())) out.put((Long) row[0], ((Number) row[1]).longValue());
        return out;
    }

    public Meter meter(ClientAgent agent, Long clientUserId) {
        return new Meter(agent.getId(), agent.getProjectId(), clientUserId, agent.getOwnerUserId(), cost.month(Instant.now()));
    }

    /** Before the limit is changed: the amounts first, the assistant after them, as everywhere. Joins the caller's transaction. */
    List<ClientAgentSpend> lockMonth(Long projectId) { return spends.lockAll(projectId, month()); }

    /** After the lawyer changed the limit. Joins the caller's transaction. */
    void limitChanged(ClientAgent agent, List<ClientAgentSpend> locked) {
        for (ClientAgentSpend row : locked) recompute(row, micros(limitCents(agent)));
    }

    /**
     * Brings the reminder in line with how things are now: a new one when it got worse, taken back when it is no longer true.
     * Money merely held for an open question reminds of nothing, since most of it comes back.
     */
    private void recompute(ClientAgentSpend row, long limit) {
        long settled = row.getUsedMicros() - holds.open(row.getProjectId(), row.getClientUserId(), row.getMonth());
        boolean usedUp = settled >= limit;
        if (limit <= 0 || usedUp || row.getRefusedMicros() != null && row.getUsedMicros() + row.getRefusedMicros() <= limit) row.setRefusedMicros(null);
        int now = limit <= 0 ? 0 // the lawyer turned AI answers off: nothing to remind of
                : usedUp ? USED_UP : row.getRefusedMicros() != null ? SHORT : settled * 100 >= limit * REMIND_AT ? REMIND_AT : 0;
        if (now == row.getNoticeLevel()) return;
        Instant at = Instant.now();
        if (now > row.getNoticeLevel()) { row.setNoticeAt(at); row.setReadAt(null); }
        else row.setReadAt(at);
        row.setNoticeLevel(now);
    }

    /** Read each time: a change of the limit counts at once. */
    private long limit(Long agentId) { return agents.findById(agentId).map(a -> micros(limitCents(a))).orElse(0L); }

    /** Settles what a server that died or was cut off left open. At the start and every few minutes; several servers may do it at once. */
    @Scheduled(fixedDelay = 300_000)
    public void tidy() { tidy(Instant.now().minus(ABANDONED)); }

    void tidy(Instant before) {
        long after = 0;
        while (true) {
            List<ClientAgentHold> left = holds.openSince(before, after, PageRequest.of(0, 200));
            if (left.isEmpty()) return;
            for (ClientAgentHold h : left) {
                after = h.getId();
                try { tidy(h, before); }
                catch (RuntimeException e) { log.warn("client agent hold {} not tidied, next time again: {}", h.getId(), LogSafe.why(e)); }
            }
        }
    }

    private void tidy(ClientAgentHold h, Instant before) {
        tx.executeWithoutResult(s -> {
            ClientAgentSpend row = spends.lock(h.getProjectId(), h.getClientUserId(), h.getMonth()).orElse(null);
            Instant now = Instant.now();
            boolean back = holds.giveBack(h.getId(), before, now) == 1;
            if (!back && holds.countAtMost(h.getId(), before, now) == 0) return; // still running, or settled meanwhile
            log.info("client agent hold {} abandoned: {}", h.getId(), back ? "never sent, given back" : "outcome unknown, counted at the most");
            if (row == null) return;
            if (back) row.setUsedMicros(Math.max(0, row.getUsedMicros() - h.getMostMicros()));
            recompute(row, limit(h.getAgentId()));
        });
    }

    /** One model of a question: its price stays the one it was admitted with. */
    private static final class Part {
        final String model; final ClientAgentCost.Price price; final long most;
        Long holdId; boolean asked; TokenUsage usage;
        Part(String model, ClientAgentCost.Price price, long most) { this.model = model; this.price = price; this.most = most; }

        /** Empty = not known: the most it can have been. */
        OptionalLong cost(RuntimeException failure) {
            if (!asked) return OptionalLong.of(0);
            if (usage != null && usage.inputTokenCount() != null && usage.outputTokenCount() != null)
                return OptionalLong.of(price.micros(usage.inputTokenCount(), usage.outputTokenCount()));
            return failure != null && LlmErrorClassifier.isSurelyUncharged(failure) ? OptionalLong.of(0) : OptionalLong.empty();
        }
    }

    /** The account of one question. Not shared between threads. */
    public class Meter {
        private final Long agentId, projectId, clientUserId, payer;
        private final String month;
        private Part first, second;

        private Meter(Long agentId, Long projectId, Long clientUserId, Long payer, String month) {
            this.agentId = agentId; this.projectId = projectId; this.clientUserId = clientUserId; this.payer = payer; this.month = month;
        }

        /**
         * Sets the most this question can cost aside. False when the month's limit does not cover it: then nothing may be asked.
         * @param second the model asked when the first one cannot answer, null for none
         */
        boolean reserve(String model, int answerTokens, String second, int secondAnswerTokens, long promptTokens) {
            this.first = part(model, promptTokens, answerTokens);
            this.second = second == null ? null : part(second, promptTokens, secondAnswerTokens);
            try { return setAside(); }
            // The client's first two questions of a month at the same moment: the other one wrote the row, so it is there now.
            catch (org.springframework.dao.DataIntegrityViolationException e) { return setAside(); }
        }

        private Part part(String model, long promptTokens, int answerTokens) {
            ClientAgentCost.Price price = cost.price(payer, model);
            return new Part(model, price, price.micros(promptTokens, answerTokens));
        }

        private boolean setAside() {
            return Boolean.TRUE.equals(tx.execute(s -> {
                lockCase();
                ClientAgentSpend row = spends.lock(projectId, clientUserId, month).orElseGet(() -> {
                    ClientAgentSpend fresh = new ClientAgentSpend();
                    fresh.setProjectId(projectId); fresh.setClientUserId(clientUserId); fresh.setMonth(month); fresh.setCurrency(cost.currency());
                    return fresh;
                });
                long limit = limit(agentId), most = first.most + (second == null ? 0 : second.most);
                boolean covered = row.getUsedMicros() + most <= limit;
                if (covered) row.setUsedMicros(row.getUsedMicros() + most);
                else { row.setRefusedMicros(most); recompute(row, limit); }
                spends.saveAndFlush(row);
                if (covered) { hold(first); if (second != null) hold(second); }
                return covered;
            }));
        }

        /** Deleting the case takes the same lock: once that has begun nothing is written for it and no model is asked (dev-board#3020). */
        private void lockCase() { if (projects.lockForImWrite(projectId).isEmpty()) throw new IllegalStateException("the case was deleted"); }

        private void hold(Part p) {
            ClientAgentHold h = new ClientAgentHold();
            h.setProjectId(projectId); h.setClientUserId(clientUserId); h.setMonth(month); h.setAgentId(agentId);
            h.setModel(p.model); h.setInputPrice(p.price.input()); h.setOutputPrice(p.price.output()); h.setTiered(p.price.tiered());
            h.setMostMicros(p.most); h.setState(ClientAgentHold.HELD); h.setCreatedAt(Instant.now());
            p.holdId = holds.saveAndFlush(h).getId();
        }

        /** Right before {@code model} is asked: written down first, so that money possibly spent is never given back. Throws when it may not be asked any more. */
        void sending(String model) {
            Part p = of(model);
            if (tx.execute(s -> { lockCase(); return holds.sent(p.holdId, Instant.now()); }) != 1) throw new IllegalStateException("the money set aside for this question is gone");
            p.asked = true;
        }

        private Part of(String model) {
            if (model.equals(first.model)) return first;
            if (second != null && model.equals(second.model)) return second;
            throw new IllegalStateException("nothing set aside for " + model);
        }

        /** No model was asked after all. */
        void unsent() { settle(null, null, null); }

        /** The first model used tokens but said nothing; another one may be asked next. */
        void unanswered(String model, TokenUsage usage) { of(model).usage = usage; }

        /** @param firstFailure why the first model failed when another one answered, null if it did not fail */
        void answered(String model, TokenUsage usage, RuntimeException firstFailure) {
            Part p = of(model);
            if (usage != null) p.usage = usage;
            settle(p, null, firstFailure);
            try { tx.executeWithoutResult(s -> agents.balanceBack(agentId)); } // after the amounts: never both locks at once
            catch (RuntimeException e) { log.warn("client agent {} balance reminder not cleared: {}", agentId, LogSafe.why(e)); }
        }

        /** @param model the last one asked */
        void failed(String model, RuntimeException failure, RuntimeException firstFailure) { settle(of(model), failure, firstFailure); }

        private void settle(Part last, RuntimeException failure, RuntimeException firstFailure) {
            if (last != null) first.asked = last.asked = true;
            // With a second model on offer, a failure without a firstFailure is not the first one's: that one came back empty.
            OptionalLong firstCost = first.cost(second == null ? failure : firstFailure);
            OptionalLong secondCost = second == null ? OptionalLong.of(0) : second.cost(failure);
            try {
                tx.executeWithoutResult(s -> {
                    ClientAgentSpend row = spends.lock(projectId, clientUserId, month).orElse(null);
                    long change = settle(first, firstCost) + (second == null ? 0 : settle(second, secondCost));
                    if (row == null) return; // the case was deleted meanwhile
                    row.setUsedMicros(Math.max(0, row.getUsedMicros() + change));
                    recompute(row, limit(agentId));
                });
            } catch (RuntimeException e) { // the answer is paid for and stays; tidy() counts this question at the most
                log.warn("client agent {} question not settled: {}", agentId, LogSafe.why(e));
            }
        }

        /** By how much the month changes. Nothing when tidy() was faster. */
        private long settle(Part p, OptionalLong cost) {
            long micros = cost.orElse(p.most);
            return holds.settle(p.holdId, micros, cost.isEmpty(), Instant.now()) == 1 ? micros - p.most : 0;
        }
    }
}
