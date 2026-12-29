// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.ClientAgent;
import com.checkba.model.entity.ClientAgentSpend;
import com.checkba.repository.ClientAgentRepository;
import com.checkba.repository.ClientAgentSpendRepository;
import com.checkba.service.ai.LlmErrorClassifier;
import dev.langchain4j.model.output.TokenUsage;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

/**
 * The monthly limit of what each client of a client assistant may cost the paying lawyer (dev-board#3010). The most a
 * question can cost is written down before the model is asked and corrected afterwards, so a crash in between counts
 * too much rather than nothing. Only lawyers ever see any of this.
 */
@Service
public class ClientAgentBudget {

    static final int DEFAULT_CNY_CENTS = 3000, DEFAULT_USD_CENTS = 500;
    static final int MAX_LIMIT_CENTS = 1_000_000;
    static final int REMIND_AT = 80, USED_UP = 100;

    private final ClientAgentSpendRepository spends;
    private final ClientAgentRepository agents;
    private final ClientAgentCost cost;
    private final TransactionTemplate tx;

    public ClientAgentBudget(ClientAgentSpendRepository spends, ClientAgentRepository agents, ClientAgentCost cost, PlatformTransactionManager transactions) {
        this.spends = spends; this.agents = agents; this.cost = cost;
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

    public Meter meter(ClientAgent agent, Long clientUserId) {
        return new Meter(agent.getId(), agent.getProjectId(), clientUserId, agent.getOwnerUserId(), cost.month(Instant.now()));
    }

    /** After the lawyer changed the limit: a reminder the new limit makes untrue is taken back, so it can come again. Joins the caller's transaction. */
    void limitChanged(ClientAgent agent) {
        long limit = micros(limitCents(agent));
        for (ClientAgentSpend s : spends.lockAll(agent.getProjectId(), month())) {
            int now = level(s.getUsedMicros(), limit);
            if (now < s.getNoticeLevel()) { s.setNoticeLevel(now); s.setReadAt(Instant.now()); }
        }
    }

    private static int level(long used, long limit) {
        if (limit <= 0) return 0; // the lawyer turned AI answers off: nothing to remind of
        return used >= limit ? USED_UP : used * 100 >= limit * REMIND_AT ? REMIND_AT : 0;
    }

    private static void remind(ClientAgentSpend row, int level) {
        if (level <= row.getNoticeLevel()) return;
        row.setNoticeLevel(level); row.setNoticeAt(Instant.now()); row.setReadAt(null);
    }

    /** The account of one question. Not shared between threads. */
    public class Meter {
        private final Long agentId, projectId, clientUserId, payer;
        private final String month;
        private String first;
        private long firstMost, secondMost, spent;
        private boolean firstCounted;

        private Meter(Long agentId, Long projectId, Long clientUserId, Long payer, String month) {
            this.agentId = agentId; this.projectId = projectId; this.clientUserId = clientUserId; this.payer = payer; this.month = month;
        }

        /**
         * Sets the most this question can cost aside. False when the month's limit does not cover it: then nothing may be asked.
         * @param second the model asked when the first one cannot answer, null for none
         */
        boolean reserve(String model, int answerTokens, String second, int secondAnswerTokens, long promptTokens) {
            first = model;
            firstMost = cost.price(payer, model).micros(promptTokens, answerTokens);
            secondMost = second == null ? 0 : cost.price(payer, second).micros(promptTokens, secondAnswerTokens);
            try { return setAside(); }
            // The client's first two questions of a month at the same moment: the other one wrote the row, so it is there now.
            catch (org.springframework.dao.DataIntegrityViolationException e) { return setAside(); }
        }

        private boolean setAside() {
            return Boolean.TRUE.equals(tx.execute(s -> {
                ClientAgentSpend row = spends.lock(projectId, clientUserId, month).orElseGet(() -> {
                    ClientAgentSpend fresh = new ClientAgentSpend();
                    fresh.setProjectId(projectId); fresh.setClientUserId(clientUserId); fresh.setMonth(month); fresh.setCurrency(cost.currency());
                    return fresh;
                });
                long limit = limit();
                boolean covered = row.getUsedMicros() + firstMost + secondMost <= limit;
                if (covered) row.setUsedMicros(row.getUsedMicros() + firstMost + secondMost);
                else if (limit > 0) remind(row, USED_UP);
                spends.saveAndFlush(row);
                return covered;
            }));
        }

        /** The first model used tokens but said nothing; another one may be asked next. */
        void unanswered(String model, TokenUsage usage) { spent += charge(model, usage, firstMost); firstCounted = true; }

        /** @param firstFailure why the first model failed when another one answered, null if it did not fail */
        void answered(String model, TokenUsage usage, RuntimeException firstFailure) {
            countFirst(model, firstFailure);
            if (usage != null || !model.equals(first) || !firstCounted) spent += charge(model, usage, model.equals(first) ? firstMost : secondMost);
            settle(true);
        }

        void failed(String model, RuntimeException failure, RuntimeException firstFailure) {
            countFirst(model, firstFailure);
            if (!LlmErrorClassifier.isSurelyUncharged(failure)) spent += model.equals(first) ? firstMost : secondMost;
            settle(false);
        }

        private void countFirst(String lastAsked, RuntimeException firstFailure) {
            if (lastAsked.equals(first) || firstCounted) return;
            if (firstFailure == null || !LlmErrorClassifier.isSurelyUncharged(firstFailure)) spent += firstMost;
        }

        /** No usage in the reply counts as the most it can have been. */
        private long charge(String model, TokenUsage usage, long most) {
            if (usage == null || usage.inputTokenCount() == null || usage.outputTokenCount() == null) return most;
            return cost.price(payer, model).micros(usage.inputTokenCount(), usage.outputTokenCount());
        }

        private void settle(boolean answered) {
            tx.executeWithoutResult(s -> {
                spends.lock(projectId, clientUserId, month).ifPresent(row -> {
                    row.setUsedMicros(Math.max(0, row.getUsedMicros() + spent - firstMost - secondMost));
                    remind(row, level(row.getUsedMicros(), limit()));
                    spends.save(row);
                });
                if (answered) agents.balanceBack(agentId);
            });
        }

        /** Read each time: a change of the limit counts at once. */
        private long limit() { return agents.findById(agentId).map(a -> micros(limitCents(a))).orElse(0L); }
    }
}
