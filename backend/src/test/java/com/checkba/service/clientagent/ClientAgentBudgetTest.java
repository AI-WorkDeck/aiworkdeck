// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ClientInvitationService;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;

import static com.checkba.service.ai.AnswerHost.MAIN;
import static com.checkba.service.ai.AnswerHost.SECOND;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The monthly limit per client (dev-board#3010), with the real runner and model factory: a local host stands in for the model
 * and counts what it was really asked. International site: US dollars and the prices of IntlPlatformPrices; the
 * platform's margin is not known here, so the highest one counts.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:client-agent-budget-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Import({ClientAgentService.class, com.checkba.service.ProjectMemberService.class, ClientInvitationService.class,
        ClientAgentBudget.class, ClientAgentCost.class, ClientAgentRunner.class, ClientAgentBudgetTest.Host.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ClientAgentBudgetTest {
    @TestConfiguration
    static class Host {
        @Bean(destroyMethod = "close") AnswerHost answerHost() throws Exception { return new AnswerHost(); }
        @Bean ChatModelFactory models(AnswerHost h) { return h.models; }
        @Bean PlatformModelCatalog catalog(AnswerHost h) { return h.catalog; }
    }

    /** What the answers of the host come to: 10 tokens in and 2 out, at twice $4/$20 and twice $0.21/$0.56 per million, rounded up. */
    static final long MAIN_COST = 160, SECOND_COST = 7;
    static final long LIMIT = 5_000_000; // the default US$5 in millionths

    @Autowired ClientAgentService service;
    @Autowired ClientAgentBudget budget;
    @Autowired AnswerHost host;
    @Autowired ClientInvitationService codes;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ClientAgentRepository agents;
    @Autowired ClientAgentSpendRepository spends;
    @Autowired ClientAgentHoldRepository holds;
    @Autowired ClientAgentCost cost;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired ClientAgentDocRepository docs;
    @Autowired ClientAgentMessageRepository messages;
    @Autowired ClientAgentEscalationRepository escalations;
    @Autowired jakarta.persistence.EntityManager entityManager;
    @MockBean TokenUsageService usage;
    @MockBean AccountService account;
    @MockBean LocalIdentityService localIdentity;

    Long lawyer, client;
    long projectId;

    @BeforeEach
    void setup() {
        when(account.domesticAiPlatform()).thenReturn(false);
        ReflectionTestUtils.setField(service, "executor", (Executor) Runnable::run);
        host.reset();
        holds.deleteAll(); spends.deleteAll();
        lawyer = user("合成律师");
        projectId = project();
        publish();
        client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
    }

    void publish() {
        service.publish(projectId, lawyer, Map.of("definition", Map.of("name", "合成助手", "lawyerName", "合成律师", "folders", List.of("须知")),
                "docs", List.of(Map.of("path", "须知/试用期.md", "content", "# 试用期\n最长六个月"))));
    }

    Long user(String name) {
        User u = new User(); u.setUsername("budget-test-" + UUID.randomUUID()); u.setPassword("not-a-credential");
        u.setDisplayName(name); u.setRole("USER"); u.setSubscriptionType("FREE");
        u.setCreatedAt(LocalDateTime.now()); u.setUpdatedAt(LocalDateTime.now());
        return users.saveAndFlush(u).getId();
    }

    long project() {
        Project p = new Project(); p.setName("合成案卷"); p.setProjectType("TEST"); p.setListedCompanyName("合成公司");
        p.setTargetCompanyName("合成标的"); p.setUserId(lawyer);
        return projects.saveAndFlush(p).getId();
    }

    ClientAgentSpend row(Long who) {
        return spends.findByProjectIdAndMonthOrderByIdAsc(projectId, budget.month()).stream().filter(s -> who.equals(s.getClientUserId())).findFirst().orElse(null);
    }

    void used(Long who, long micros) {
        ClientAgentSpend s = row(who);
        if (s == null) { s = new ClientAgentSpend(); s.setProjectId(projectId); s.setClientUserId(who); s.setMonth(budget.month()); s.setCurrency("USD"); }
        s.setUsedMicros(micros); s.setNoticeLevel(0); s.setReadAt(null); s.setRefusedMicros(null);
        spends.saveAndFlush(s);
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> ask(Long who) {
        service.ask(who, "试用期最长多久？", null);
        List<Map<String, Object>> all = (List<Map<String, Object>>) service.clientMessages(who, null).get("messages");
        return all.get(all.size() - 1);
    }

    List<String> kinds() { return service.notices(lawyer).stream().map(n -> (String) n.get("kind")).toList(); }
    Object newestReason() { return service.escalations(projectId, lawyer).stream().max(Comparator.comparing(e -> ((Number) e.get("id")).longValue())).orElseThrow().get("reasonCode"); }

    @Test
    void anAnswerCountsWhatItUsedAndNothingStaysHeld() {
        assertEquals("ANSWERED", ask(client).get("outcome"));
        assertEquals(List.of(MAIN), host.asked);
        assertEquals(MAIN_COST, row(client).getUsedMicros());
        ask(client);
        assertEquals(2 * MAIN_COST, row(client).getUsedMicros());
        assertEquals(List.of(), kinds());
    }

    @Test
    void theReminderComesAtEightyPercentAndNotBefore() {
        used(client, LIMIT * 80 / 100 - MAIN_COST - 1);
        ask(client);
        assertEquals(List.of(), kinds(), "one millionth short of 80%");
        used(client, LIMIT * 80 / 100 - MAIN_COST);
        ask(client);
        assertEquals(List.of("LIMIT_NEAR"), kinds());
        Map<String, Object> n = service.notices(lawyer).get(0);
        assertEquals("合成客户", n.get("clientName"));
        assertEquals(400L, n.get("usedCents"));
        assertEquals(500, n.get("monthlyCents"));

        service.markNoticeRead(projectId, lawyer, (String) n.get("key"));
        ask(client);
        assertNotNull(service.notices(lawyer).get(0).get("readAt"), "the next answer does not bring the same reminder back");
        assertThrows(ClientAgentService.Forbidden.class, () -> service.notices(client));
    }

    @Test
    void whenTooLittleIsLeftTheModelIsNotAskedAtAll() {
        used(client, LIMIT - 100);
        Map<String, Object> answer = ask(client);
        assertEquals(List.of(), host.asked);
        assertEquals("ESCALATED", answer.get("outcome"));
        assertEquals("BUDGET", newestReason());
        assertEquals(List.of("LIMIT_SHORT"), kinds());
        assertTrue((long) service.notices(lawyer).get(0).get("questionCents") > 0);
        assertEquals(LIMIT - 100, row(client).getUsedMicros(), "nothing asked, nothing counted");

        Long other = codes.issueClientCode(projectId, lawyer, "另一客户", false).clientUserId();
        assertEquals("ANSWERED", ask(other).get("outcome"), "one client's limit does not touch another");
    }

    /** What reaches the client, word for word: neither amounts nor the reason why nobody answered. */
    @Test
    void theClientSeesNoTraceOfTheLimit() throws Exception {
        Long other = codes.issueClientCode(projectId, lawyer, "另一客户", false).clientUserId();
        used(client, LIMIT);
        host.does.put(MAIN, 402);
        ObjectMapper json = new ObjectMapper();
        for (Long who : List.of(client, other)) {
            String seen = json.writeValueAsString(service.ask(who, "试用期最长多久？", null));
            var rows = service.clientMessages(who, null);
            seen += json.writeValueAsString(rows) + json.writeValueAsString(service.portal(who));
            assertTrue(seen.contains("\"UNAVAILABLE\""), "the reason a client always got");
            for (String word : List.of("BUDGET", "NO_CREDITS", "imit", "cents", "Cents", "currency", "USD", "spen", "alance", "余额", "上限", "费用"))
                assertFalse(seen.contains(word), word + " in " + seen);
        }
        assertEquals(Set.of("BUDGET", "NO_CREDITS"), new HashSet<>(service.escalations(projectId, lawyer).stream().map(e -> e.get("reasonCode")).toList()));
        assertEquals(List.of("UNAVAILABLE", "UNAVAILABLE"), service.escalations(projectId, lawyer).stream().map(e -> e.get("reason")).toList(), "words an older desktop has");
        assertThrows(ClientAgentService.Forbidden.class, () -> service.setLimit(projectId, client, 100_000));
    }

    @Test
    void aSecondModelIsCountedTooAndTheFirstOnlyWhenItMayHaveCostSomething() {
        host.does.put(MAIN, "");
        assertEquals("ANSWERED", ask(client).get("outcome"));
        assertEquals(List.of(MAIN, SECOND), host.asked);
        assertEquals(MAIN_COST + SECOND_COST, row(client).getUsedMicros(), "it said nothing but used tokens");

        for (int refused : new int[]{503, 429}) {
            host.does.put(MAIN, refused); used(client, 0);
            ask(client);
            assertEquals(SECOND_COST, row(client).getUsedMicros(), "" + refused);
        }
        host.does.put(MAIN, 502); used(client, 0); host.asked.clear();
        assertEquals("ESCALATED", ask(client).get("outcome"), "it may have been answered: the lawyer gets the question (dev-board#3198)");
        assertEquals(List.of(MAIN), host.asked, "no second model after a 502");
        assertTrue(row(client).getUsedMicros() > 2 * 5596 * 20, "a broken gateway may have answered: the most it can have been");

        host.does.clear(); host.tokens = null; used(client, 0);
        ask(client);
        assertTrue(row(client).getUsedMicros() > 2 * 5596 * 20, "no usage reported: the most it can have been");
    }

    @Test
    void aNewMonthStartsAtZeroAndAHigherLimitCountsAtOnce() {
        used(client, LIMIT);
        assertEquals("ESCALATED", ask(client).get("outcome"));
        assertEquals(List.of("LIMIT_REACHED"), kinds());
        service.setLimit(projectId, lawyer, 1000);
        assertEquals(List.of(), kinds(), "no longer true with the new limit");
        assertEquals("ANSWERED", ask(client).get("outcome"));

        ClientAgentSpend old = row(client);
        old.setUsedMicros(2 * LIMIT); old.setMonth("2020-01"); spends.saveAndFlush(old);
        assertEquals("ANSWERED", ask(client).get("outcome"));
        assertEquals(MAIN_COST, row(client).getUsedMicros());
    }

    @Test
    void publishingAgainOrDeletingDoesNotResetTheMonth() {
        used(client, LIMIT);
        service.setLimit(projectId, lawyer, 400);
        publish();
        assertEquals(400, agents.findByProjectId(projectId).orElseThrow().getClientMonthlyLimitCents(), "publishing again keeps the lawyer's limit");
        assertEquals("ESCALATED", ask(client).get("outcome"));
        service.delete(projectId, lawyer);
        publish();
        assertEquals("ESCALATED", ask(client).get("outcome"));
        assertEquals(List.of(), host.asked);
    }

    @Test
    void zeroSendsEverythingToTheLawyerWithoutReminders() {
        service.setLimit(projectId, lawyer, 0);
        assertEquals("ESCALATED", ask(client).get("outcome"));
        assertEquals(List.of(), host.asked);
        assertEquals(List.of(), kinds());
        for (Object bad : Arrays.asList(null, -1, "500", 12.5, 1_000_001, 5_000_000_000L))
            assertThrows(IllegalArgumentException.class, () -> service.setLimit(projectId, lawyer, bad), String.valueOf(bad));
    }

    @Test
    void questionsAtTheSameMomentCannotTogetherPassTheLimit() throws Exception {
        ClientAgent agent = agents.findByProjectId(projectId).orElseThrow();
        // Room for one question of 24 cents, not for two. In turn: nobody has asked this month, so all of them also
        // create the row; and the row is there already, so only the lock keeps them apart.
        agent.setClientMonthlyLimitCents(40); agents.saveAndFlush(agent);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 10; round++) {
                holds.deleteAll(); spends.deleteAll();
                if (round % 2 == 1) used(client, 0);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Boolean>> all = new ArrayList<>();
                for (int i = 0; i < 4; i++) all.add(pool.submit(() -> {
                    go.await();
                    return PlatformAiUserScope.call(lawyer, () -> budget.meter(agent, client).reserve(MAIN, 5600, null, 0, 2000));
                }));
                go.countDown();
                int covered = 0;
                for (Future<Boolean> f : all) if (f.get(20, TimeUnit.SECONDS)) covered++;
                assertEquals(1, covered, () -> spends.findAll().toString());
            }
        } finally { pool.shutdownNow(); }
    }

    @Test
    void aLowBalanceIsSaidOnceAndGoesAwayWithTheNextAnswer() {
        host.does.put(MAIN, 402);
        assertEquals("ESCALATED", ask(client).get("outcome"));
        assertEquals("NO_CREDITS", newestReason());
        assertEquals(List.of("NO_CREDITS"), kinds());
        assertNotNull(service.get(projectId, lawyer).get("noBalanceAt"));
        assertEquals(0, row(client).getUsedMicros(), "a refused request costs nothing");
        service.markNoticeRead(projectId, lawyer, "balance");
        ask(client);
        assertNotNull(service.notices(lawyer).get(0).get("readAt"), "still the same shortage");

        host.does.clear();
        ask(client);
        assertEquals(List.of(), kinds());
        assertNull(service.get(projectId, lawyer).get("noBalanceAt"));

        host.does.put(MAIN, 500); host.does.put(SECOND, 500);
        ask(client);
        assertEquals("UNAVAILABLE", newestReason());
        assertEquals(List.of(), kinds(), "any other failure is not about the balance");
    }

    @Test
    void anAssistantFromBeforeTheLimitFollowsTheDefaultAndItsLawyerIsToldOnce() {
        ClientAgent old = agents.findByProjectId(projectId).orElseThrow();
        old.setClientMonthlyLimitCents(null); agents.saveAndFlush(old);
        service.announceDefaultLimit();
        assertEquals(List.of("DEFAULT_LIMIT"), kinds());
        assertEquals(500, service.notices(lawyer).get(0).get("monthlyCents"));
        Instant said = agents.findByProjectId(projectId).orElseThrow().getLimitNoticeAt();
        service.markNoticeRead(projectId, lawyer, "default");
        service.announceDefaultLimit(); // the next start of the server
        ClientAgent now = agents.findByProjectId(projectId).orElseThrow();
        assertEquals(said, now.getLimitNoticeAt());
        assertNotNull(now.getLimitNoticeReadAt());
        used(client, LIMIT);
        assertEquals("ESCALATED", ask(client).get("outcome"), "the default holds without the lawyer doing anything");

        now.setLimitNoticeReadAt(Instant.now().minus(java.time.Duration.ofDays(31))); agents.saveAndFlush(now);
        assertFalse(kinds().contains("DEFAULT_LIMIT"));
    }

    @Test
    void aNewAssistantHasTheDefaultWithoutAnUpgradeNote() {
        service.announceDefaultLimit();
        assertEquals(List.of(), kinds());
        @SuppressWarnings("unchecked") Map<String, Object> limit = (Map<String, Object>) service.get(projectId, lawyer).get("limit");
        assertEquals("USD", limit.get("currency"));
        assertEquals(500, limit.get("monthlyCents"));
        assertEquals(1L, limit.get("clients"));
        assertEquals(List.of(), limit.get("spent"));
        long empty = project();
        assertEquals(Map.of("exists", false, "limit", Map.of("currency", "USD", "monthlyCents", 500)), service.get(empty, lawyer));
        assertThrows(IllegalArgumentException.class, () -> service.setLimit(empty, lawyer, 100));
    }

    // ---- what is set aside for a question, and what happens to it when the server is gone ----

    static final long MOST = 240_000; // of the main model for 2000 tokens in and 5600 out

    ClientAgent agent() { return agents.findByProjectId(projectId).orElseThrow(); }
    ClientAgentBudget.Meter admitted(String second) {
        ClientAgentBudget.Meter m = budget.meter(agent(), client);
        assertTrue(reserve(m, second));
        return m;
    }
    boolean reserve(ClientAgentBudget.Meter m, String second) { return PlatformAiUserScope.call(lawyer, () -> m.reserve(MAIN, 5600, second, 1500, 2000)); }
    /** model=state/counted, "~" when only the most is known. */
    List<String> held() {
        return holds.findAll().stream().sorted(Comparator.comparing(ClientAgentHold::getId))
                .map(h -> (MAIN.equals(h.getModel()) ? "main" : "second") + "=" + h.getState() + (h.getCountedMicros() == null ? "" : "/" + h.getCountedMicros()) + (h.isEstimated() ? "~" : "")).toList();
    }
    static Instant later() { return Instant.now().plusSeconds(60); }
    @SuppressWarnings("unchecked") Map<String, Object> spent() {
        return ((List<Map<String, Object>>) ((Map<String, Object>) service.get(projectId, lawyer).get("limit")).get("spent")).get(0);
    }

    @Test
    void eachModelIsWrittenDownAsSentBeforeItIsAsked() {
        List<String> seen = new CopyOnWriteArrayList<>();
        host.onAsk = model -> seen.add(String.join(" ", held()));
        host.does.put(MAIN, 503);
        assertEquals("ANSWERED", ask(client).get("outcome"));
        assertEquals(List.of("main=SENT second=HELD", "main=SENT second=SENT"), seen, "already committed when the request arrives");
        assertEquals(List.of("main=SETTLED/0", "second=SETTLED/" + SECOND_COST), held());

        holds.deleteAll(); used(client, 0); host.reset();
        ask(client);
        assertEquals(List.of("main=SETTLED/" + MAIN_COST, "second=SETTLED/0"), held(), "the second one was never asked: only its part comes back");
    }

    @Test
    void afterACrashWhatWasNeverSentComesBackAndWhatWasSentCountsAtTheMost() {
        ClientAgentBudget.Meter lost = admitted(SECOND);
        long both = row(client).getUsedMicros();
        assertTrue(both > MOST);
        lost.sending(MAIN);
        ClientAgentBudget restarted = new ClientAgentBudget(spends, holds, agents, projects, cost, transactions);
        restarted.tidy();
        assertEquals(both, row(client).getUsedMicros(), "a question that may still be running is left alone");
        assertEquals(List.of("main=SENT", "second=HELD"), held());
        assertEquals(ClientAgentBudget.cents(both), spent().get("heldCents"));

        restarted.tidy(later());
        assertEquals(MOST, row(client).getUsedMicros());
        assertEquals(List.of("main=SETTLED/" + MOST + "~", "second=SETTLED/0"), held());
        assertEquals(24L, spent().get("cents"));
        assertEquals(24L, spent().get("heldCents"), "still said to be counted for now");
        restarted.tidy(later());
        lost.answered(MAIN, new dev.langchain4j.model.output.TokenUsage(10, 2), null);
        assertEquals(MOST, row(client).getUsedMicros(), "neither a second round nor a late answer changes it again");
        assertThrows(IllegalStateException.class, () -> lost.sending(SECOND), "given back: it may not be asked any more");

        ClientAgentBudget.Meter unsent = admitted(SECOND);
        restarted.tidy(later());
        assertEquals(MOST, row(client).getUsedMicros());
        assertThrows(IllegalStateException.class, () -> unsent.sending(MAIN));
    }

    @Test
    void severalServersTidyingAtOnceGiveBackOnlyOnce() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 5; round++) {
                holds.deleteAll(); used(client, 1000);
                for (int i = 0; i < 6; i++) { ClientAgentBudget.Meter m = admitted(SECOND); if (i % 2 == 0) m.sending(MAIN); }
                CountDownLatch go = new CountDownLatch(1);
                List<Future<?>> all = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    ClientAgentBudget server = new ClientAgentBudget(spends, holds, agents, projects, cost, transactions);
                    all.add(pool.submit(() -> { go.await(); server.tidy(later()); return null; }));
                }
                go.countDown();
                for (Future<?> f : all) f.get(30, TimeUnit.SECONDS);
                assertEquals(1000 + 3 * MOST, row(client).getUsedMicros());
                assertTrue(holds.findAll().stream().allMatch(h -> "SETTLED".equals(h.getState())));
            }
        } finally { pool.shutdownNow(); }
    }

    @Test
    void whenItCannotBeWrittenDownAsSentTheModelIsNotAsked() {
        ClientAgentBudget.Meter m = admitted(null);
        holds.deleteAll();
        assertThrows(IllegalStateException.class, () -> m.sending(MAIN));
        assertEquals(List.of(), host.asked);
    }

    @Test
    void aReminderFollowsWhatIsTrueNow() {
        service.setLimit(projectId, lawyer, 40);
        ClientAgentBudget.Meter running = admitted(null);
        running.sending(MAIN);
        assertEquals(List.of(), kinds(), "money merely held reminds of nothing");
        service.setLimit(projectId, lawyer, 25);
        assertEquals(List.of(), kinds(), "nor does it when the limit is lowered to about as much as is held");
        service.setLimit(projectId, lawyer, 40);
        assertFalse(reserve(budget.meter(agent(), client), null));
        assertEquals(List.of("LIMIT_SHORT"), kinds());
        running.answered(MAIN, new dev.langchain4j.model.output.TokenUsage(10, 2), null);
        assertEquals(List.of(), kinds(), "the difference came back, so the question would fit now");
        assertTrue(reserve(budget.meter(agent(), client), null));

        holds.deleteAll(); used(client, 0); service.setLimit(projectId, lawyer, 1);
        assertFalse(reserve(budget.meter(agent(), client), null));
        assertTrue(PlatformAiUserScope.call(lawyer, () -> budget.meter(agent(), client).reserve(MAIN, 100, null, 0, 100)), "a shorter question still fits");
        assertEquals(List.of("LIMIT_SHORT"), kinds());

        holds.deleteAll(); used(client, 20_000); service.setLimit(projectId, lawyer, 2);
        assertEquals(List.of("LIMIT_REACHED"), kinds(), "a lower limit that is used up already is said at once");
        service.setLimit(projectId, lawyer, 100);
        assertEquals(List.of(), kinds());
    }

    @Test
    void thePriceOfAQuestionIsTheOneItWasAdmittedWith() {
        ClientAgentCost changing = org.mockito.Mockito.spy(cost);
        ClientAgentBudget own = new ClientAgentBudget(spends, holds, agents, projects, changing, transactions);
        ClientAgentBudget.Meter m = own.meter(agent(), client);
        assertTrue(reserve(m, null));
        org.mockito.Mockito.doThrow(new AssertionError("asked for the price again")).when(changing).price(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        m.sending(MAIN);
        m.answered(MAIN, new dev.langchain4j.model.output.TokenUsage(10, 2), null);
        assertEquals(MAIN_COST, row(client).getUsedMicros());
    }

    /** The limit change waits for the amounts without holding the assistant, or whoever has the amounts could never get to the assistant. */
    @Test
    void aLimitChangeWaitingForTheAmountsDoesNotHoldTheAssistant() throws Exception {
        used(client, 0);
        Long id = agent().getId();
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> change = inOneTransaction(() -> {
                budget.lockMonth(projectId);
                Future<?> waiting = pool.submit(() -> service.setLimit(projectId, lawyer, 700));
                Thread.sleep(400);
                assertFalse(waiting.isDone(), "it needs the amounts");
                agents.noBalance(id, Instant.now());
                return waiting;
            });
            change.get(30, TimeUnit.SECONDS);
            assertEquals(700, agent().getClientMonthlyLimitCents());
            assertNotNull(agent().getNoBalanceAt());
        } finally { pool.shutdownNow(); }
    }

    /** The amounts are committed before the assistant is touched, so somebody holding the assistant cannot hold them up. */
    @Test
    void aSettlementDoesNotWaitForTheAssistant() throws Exception {
        Long id = agent().getId();
        ClientAgentBudget.Meter m = admitted(null);
        m.sending(MAIN);
        inOneTransaction(() -> agents.noBalance(id, Instant.now()));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> answered = inOneTransaction(() -> {
                agents.balanceBack(id);
                Future<?> settling = pool.submit(() -> m.answered(MAIN, new dev.langchain4j.model.output.TokenUsage(10, 2), null));
                Thread.sleep(400);
                assertEquals(MAIN_COST, pool.submit(() -> row(client).getUsedMicros()).get(30, TimeUnit.SECONDS), "settled while the assistant is locked");
                return settling;
            });
            answered.get(30, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
    }

    /** A limit change that read the assistant before the balance reminder was cleared must not write the reminder back. */
    @Test
    void aLimitChangeDoesNotBringBackAClearedBalanceReminder() throws Exception {
        Long id = agent().getId();
        inOneTransaction(() -> agents.noBalance(id, Instant.now()));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> change = inOneTransaction(() -> {
                assertEquals(1, agents.balanceBack(id));
                Future<?> waiting = pool.submit(() -> service.setLimit(projectId, lawyer, 800));
                Thread.sleep(400);
                assertFalse(waiting.isDone(), "it needs the assistant");
                return waiting;
            });
            change.get(30, TimeUnit.SECONDS);
            assertEquals(800, agent().getClientMonthlyLimitCents());
            assertNull(agent().getNoBalanceAt());
        } finally { pool.shutdownNow(); }
    }

    private <T> T inOneTransaction(Callable<T> work) {
        return new org.springframework.transaction.support.TransactionTemplate(transactions).execute(s -> {
            try { return work.call(); } catch (Exception e) { throw new IllegalStateException(e); }
        });
    }

    /** Both take the month before the assistant; the other way round PostgreSQL ends one of them as a deadlock. */
    @Test
    void changingTheLimitWhileQuestionsSettleNeitherBlocksNorLosesMoney() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            int rounds = 40, asking = 4;
            for (int round = 0; round < rounds; round++) {
                new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s -> agents.noBalance(agent().getId(), Instant.now()));
                List<ClientAgentBudget.Meter> open = new ArrayList<>();
                for (int i = 0; i < asking; i++) { ClientAgentBudget.Meter m = admitted(null); m.sending(MAIN); open.add(m); }
                CountDownLatch go = new CountDownLatch(1);
                List<Future<?>> all = new ArrayList<>();
                for (ClientAgentBudget.Meter m : open) all.add(pool.submit(() -> { go.await(); m.answered(MAIN, new dev.langchain4j.model.output.TokenUsage(10, 2), null); return null; }));
                int limit = 500 + round;
                all.add(pool.submit(() -> { go.await(); return service.setLimit(projectId, lawyer, limit); }));
                go.countDown();
                for (Future<?> f : all) f.get(30, TimeUnit.SECONDS);
                assertEquals((round + 1L) * asking * MAIN_COST, row(client).getUsedMicros(), "round " + round);
                assertEquals(limit, agent().getClientMonthlyLimitCents());
                assertNull(agent().getNoBalanceAt());
            }
        } finally { pool.shutdownNow(); }
    }

    // ---- deleting the case (dev-board#3020) ----

    /** The real deletion, with stand-ins for everything that is not in the database; {@code late} runs shortly before the project row goes. */
    void deleteCase(long id, Runnable late) { deleteCase(id, () -> { }, late); }

    /** @param early once the case is held, before any row is gone; late: after the last one */
    void deleteCase(long id, Runnable early, Runnable late) {
        var sessions = mock(com.checkba.version.WorkSessionService.class);
        doAnswer(call -> { call.<Runnable>getArgument(1).run(); return null; }).when(sessions).runProjectDeletion(anyLong(), any());
        var paths = mock(com.checkba.storage.ProjectStorageResolver.class);
        when(paths.hasLocalRoot(anyLong())).thenAnswer(call -> { early.run(); return true; });
        when(paths.globalRoot()).thenReturn(java.nio.file.Path.of("target", "no-such-folder"));
        when(paths.projectRoot(anyLong())).thenReturn(java.nio.file.Path.of("target", "no-such-folder", "own"));
        var completions = mock(CompletionEntryRepository.class);
        doAnswer(call -> { late.run(); return null; }).when(completions).deleteByScopeKey(any());
        var deletion = new com.checkba.service.ProjectService(projects, mock(ProjectMemberRepository.class), users,
                mock(ProjectFileRepository.class), mock(ProjectProfileFieldRepository.class),
                mock(com.checkba.service.TushareService.class), mock(com.checkba.service.ProjectVariableService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class), paths,
                mock(com.checkba.version.ProjectRepoService.class), mock(com.checkba.version.memory.MemoryRepoService.class),
                mock(MemoryRemoteRepository.class), completions, mock(org.springframework.context.ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(deletion, "workSessions", sessions);
        ReflectionTestUtils.setField(deletion, "entityManager", entityManager);
        ReflectionTestUtils.setField(deletion, "cleanups", mock(com.checkba.service.ProjectCleanupService.class));
        inOneTransaction(() -> { deletion.deleteProject(id); return null; });
    }

    /** Rows of the case: assistant, notes, messages, to-dos. */
    List<Long> rowsOf(long project, Long agent) {
        return List.of(agents.findByProjectId(project).stream().count(), docs.findAll().stream().filter(d -> agent.equals(d.getAgentId())).count(),
                messages.findAll().stream().filter(m -> m.getProjectId() == project).count(), escalations.findAll().stream().filter(e -> e.getProjectId() == project).count());
    }
    static final List<Long> NOTHING = List.of(0L, 0L, 0L, 0L);

    /** Each month of the case, counted or set aside: what is left of it when the case is gone. */
    long counted(long project) { return spends.findAll().stream().filter(x -> x.getProjectId() == project).mapToLong(ClientAgentSpend::getUsedMicros).sum(); }

    /** Nothing is set aside any more, and the months hold exactly what the questions were counted with. */
    void assertSettled(long project) {
        List<ClientAgentHold> of = holds.findAll().stream().filter(h -> h.getProjectId() == project).toList();
        assertFalse(of.isEmpty());
        assertEquals(List.of(), of.stream().filter(h -> !"SETTLED".equals(h.getState())).toList());
        assertEquals(of.stream().mapToLong(ClientAgentHold::getCountedMicros).sum(), counted(project));
    }

    @Test
    void whatADeletedCaseCostStaysAndWhatWasSetAsideForItIsSettled() {
        ask(client);
        assertEquals(MAIN_COST, counted(projectId));
        ClientAgentBudget.Meter unsent = admitted(SECOND), lost = admitted(null), late = admitted(null);
        lost.sending(MAIN); late.sending(MAIN);
        long gone = projectId, open = counted(gone);

        deleteCase(gone, () -> { });
        assertEquals(open, counted(gone), "the deletion itself changes no amount");
        late.answered(MAIN, new dev.langchain4j.model.output.TokenUsage(10, 2), null);
        budget.tidy();
        assertEquals(open - MOST + MAIN_COST, counted(gone), "what may still be running is left alone");
        budget.tidy(later());
        assertSettled(gone);
        assertEquals(MOST + 2 * MAIN_COST, counted(gone), "never sent: back; lost: at the most; answered late: what it was");
        assertThrows(IllegalStateException.class, () -> unsent.sending(MAIN));

        // the reminders and the limit of the lawyer's other cases go on as before
        projectId = project(); publish();
        client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId();
        ask(client);
        assertEquals(MAIN_COST, counted(projectId));
        assertEquals(1L, spent().get("cents"));
        assertEquals(List.of(), kinds());
        used(client, LIMIT);
        assertEquals("ESCALATED", ask(client).get("outcome"));
        assertEquals(MOST + 2 * MAIN_COST, counted(gone));
    }

    /** A reminder about the month of a case that is gone is not shown and stops nothing. */
    @Test
    void aReminderOfADeletedCaseIsNotShown() {
        used(client, LIMIT);
        ask(client);
        assertFalse(kinds().isEmpty());
        deleteCase(projectId, () -> { });
        budget.tidy(later());
        assertEquals(List.of(), kinds());
        assertEquals(LIMIT, counted(projectId));
    }

    String refusal(org.junit.jupiter.api.function.Executable call) { return assertThrows(ClientAgentService.ClientDenied.class, call).reason(); }

    @Test
    void aCaseDeletedWhileAQuestionIsAnsweredTakesEverythingWithItAndNoOtherModelIsAsked() {
        ask(client);
        Long id = agent().getId();
        host.reset();
        host.does.put(MAIN, 503); // the second model would be next
        host.onAsk = model -> deleteCase(projectId, () -> { });
        service.ask(client, "试用期最长多久？", null);
        assertEquals(List.of(MAIN), host.asked);
        assertEquals(NOTHING, rowsOf(projectId, id));
        assertEquals(MAIN_COST, counted(projectId), "the first question stays counted, the failed one cost nothing");
        assertSettled(projectId);

        assertEquals("CASE_CLOSED", refusal(() -> service.portal(client)));
        assertEquals("CASE_CLOSED", refusal(() -> service.clientMessages(client, null)));
        assertEquals("CASE_CLOSED", refusal(() -> service.ask(client, "试用期最长多久？", null)));
        assertThrows(ClientAgentService.Forbidden.class, () -> service.get(projectId, lawyer));
        assertThrows(ClientAgentService.Forbidden.class, this::publish);
    }

    @Test
    void aDeletionThatFailsHalfwayKeepsEverythingAndTheAssistantGoesOn() {
        ask(client);
        host.does.put(MAIN, 402); ask(client); host.does.clear(); // a to-do as well
        Long id = agent().getId();
        List<Long> before = rowsOf(projectId, id);
        assertFalse(before.contains(0L), before.toString());
        assertThrows(IllegalStateException.class, () -> deleteCase(projectId, () -> {
            assertEquals(NOTHING, rowsOf(projectId, id));
            throw new IllegalStateException("synthetic failure");
        }));
        assertEquals(before, rowsOf(projectId, id));
        assertEquals("ANSWERED", ask(client).get("outcome"));
    }

    @Test
    void anotherCaseKeepsItsAssistant() {
        long first = projectId;
        ask(client);
        Long firstAgent = agent().getId();
        projectId = project(); publish();
        Long there = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId(); // the same name
        ask(there);
        List<Long> before = rowsOf(projectId, agent().getId());
        deleteCase(first, () -> { });
        assertEquals(NOTHING, rowsOf(first, firstAgent));
        assertEquals(MAIN_COST, counted(first));
        assertEquals(before, rowsOf(projectId, agent().getId()));
        assertEquals("ANSWERED", ask(there).get("outcome"));
    }

    /** From the moment the deletion has begun, whatever would write to the case or ask a model waits for how it ends. */
    @Test
    void whileTheDeletionRunsEverythingWaitsAndThenWritesNothing() throws Exception {
        ask(client);
        Long id = agent().getId(), answer = messages.findAll().stream().filter(m -> client.equals(m.getClientUserId()) && "AI".equals(m.getRole())).findFirst().orElseThrow().getId();
        service.requestLawyer(client, answer);
        Long todo = escalations.findAll().stream().filter(e -> e.getProjectId() == projectId).findFirst().orElseThrow().getId();
        ClientAgentBudget.Meter admitted = admitted(null), fresh = budget.meter(agent(), client);
        host.reset();
        Map<String, Callable<?>> writers = new LinkedHashMap<>();
        writers.put("ask", () -> service.ask(client, "试用期最长多久？", null));
        writers.put("request", () -> service.requestLawyer(client, answer));
        writers.put("resolve", () -> service.resolve(projectId, lawyer, todo, "周三面谈"));
        writers.put("publish", () -> { publish(); return null; });
        writers.put("limit", () -> service.setLimit(projectId, lawyer, 700));
        writers.put("pause", () -> service.setStatus(projectId, lawyer, "PAUSED"));
        writers.put("delete", () -> { service.delete(projectId, lawyer); return null; });
        writers.put("reserve", () -> reserve(fresh, null));
        writers.put("send", () -> { admitted.sending(MAIN); return null; });
        ExecutorService pool = Executors.newCachedThreadPool();
        Map<String, Future<?>> waiting = new LinkedHashMap<>();
        try {
            deleteCase(projectId, () -> {
                writers.forEach((name, work) -> waiting.put(name, pool.submit(work)));
                try { Thread.sleep(800); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                waiting.forEach((name, f) -> assertFalse(f.isDone(), name));
            });
            Map<String, String> ended = new LinkedHashMap<>();
            for (var e : waiting.entrySet()) {
                try { e.getValue().get(30, TimeUnit.SECONDS); ended.put(e.getKey(), "done"); }
                catch (ExecutionException x) { ended.put(e.getKey(), x.getCause().getClass().getSimpleName()); }
            }
            assertEquals("{ask=ClientDenied, request=ClientDenied, resolve=Forbidden, publish=Forbidden, limit=Forbidden, pause=Forbidden, "
                    + "delete=done, reserve=IllegalStateException, send=IllegalStateException}", ended.toString());
        } finally { pool.shutdownNow(); }
        assertEquals(NOTHING, rowsOf(projectId, id));
        assertEquals(List.of(), host.asked);
        budget.tidy(later());
        assertSettled(projectId);
        assertEquals(MAIN_COST, counted(projectId));
    }

    /** The deletion lands after the waiting answer was read and before its question is: nothing to answer, and no failure. */
    @Test
    void anAnswerWhoseCaseIsDeletedAsItStartsIsDroppedQuietly() {
        ask(client);
        Long id = agent().getId();
        host.reset();
        var deletion = new java.util.concurrent.atomic.AtomicBoolean();
        ClientAgentRepository slow = mock(ClientAgentRepository.class, call -> {
            // another request deletes it: its own thread, its own transaction
            if (call.getMethod().getName().equals("findById") && deletion.compareAndSet(false, true))
                java.util.concurrent.CompletableFuture.runAsync(() -> deleteCase(projectId, () -> { })).get(20, java.util.concurrent.TimeUnit.SECONDS);
            return org.mockito.AdditionalAnswers.delegatesTo(agents).answer(call);
        });
        ReflectionTestUtils.setField(service, "agents", slow);
        try { service.ask(client, "试用期最长多久？", null); }
        finally { ReflectionTestUtils.setField(service, "agents", agents); }
        assertTrue(deletion.get());
        assertEquals(List.of(), host.asked);
        assertEquals(NOTHING, rowsOf(projectId, id));
        assertSettled(projectId);
        assertEquals(MAIN_COST, counted(projectId));
    }

    /** The money is still set aside and the deletion has only just begun: the model is not asked any more. */
    @Test
    void aModelIsNotAskedOnceTheDeletionHasBegun() throws Exception {
        ask(client);
        ClientAgentBudget.Meter admitted = admitted(null);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            List<Future<?>> sending = new ArrayList<>();
            deleteCase(projectId, () -> {
                if (!sending.isEmpty()) return;
                sending.add(pool.submit(() -> admitted.sending(MAIN)));
                try { Thread.sleep(500); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                assertFalse(sending.get(0).isDone());
            }, () -> { });
            assertEquals(1, sending.size());
            var refused = assertThrows(ExecutionException.class, () -> sending.get(0).get(30, TimeUnit.SECONDS));
            assertEquals(IllegalStateException.class, refused.getCause().getClass());
        } finally { pool.shutdownNow(); }
    }

    /** Any order of the two ends without a deadlock and leaves nothing behind. */
    @Test
    void deletingACaseInUseNeitherBlocksNorLeavesRows() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            for (int round = 0; round < 25; round++) {
                if (round > 0) { projectId = project(); publish(); client = codes.issueClientCode(projectId, lawyer, "合成客户", false).clientUserId(); }
                Long id = agent().getId(), second = codes.issueClientCode(projectId, lawyer, "另一客户", false).clientUserId();
                ask(client);
                ClientAgentBudget.Meter open = admitted(null);
                open.sending(MAIN);
                int pause = round * 2;
                List<Callable<?>> work = List.of(() -> service.ask(client, "试用期最长多久？", null), () -> service.ask(second, "试用期最长多久？", null),
                        () -> service.setLimit(projectId, lawyer, 700), () -> { publish(); return null; }, () -> { budget.tidy(later()); return null; },
                        () -> { open.answered(MAIN, new dev.langchain4j.model.output.TokenUsage(10, 2), null); return null; },
                        () -> { service.delete(projectId, lawyer); return null; },
                        () -> { Thread.sleep(pause); deleteCase(projectId, () -> { }); return "deleted"; });
                CountDownLatch go = new CountDownLatch(1);
                List<Future<?>> all = new ArrayList<>();
                for (Callable<?> w : work) all.add(pool.submit(() -> { go.await(); return w.call(); }));
                go.countDown();
                for (Future<?> f : all) {
                    try { f.get(30, TimeUnit.SECONDS); }
                    catch (ExecutionException e) {
                        Throwable why = e.getCause(); // refused is fine, a deadlock or a lost update is not
                        if (!(why instanceof ClientAgentService.ClientDenied || why instanceof ClientAgentService.Forbidden || why instanceof IllegalArgumentException)) throw e;
                    }
                }
                assertEquals("deleted", all.get(all.size() - 1).get());
                assertEquals(NOTHING, rowsOf(projectId, id), "round " + round);
                budget.tidy(later());
                assertSettled(projectId);
                assertTrue(counted(projectId) >= 2 * MAIN_COST, "round " + round);
            }
        } finally { pool.shutdownNow(); }
    }

    @Test
    void theNotesOfADeletedAssistantLeaveTheMemory() {
        ask(client);
        Map<?, ?> cache = (Map<?, ?>) ReflectionTestUtils.getField(service, "cache");
        String key = agent().getId() + ":" + agent().getVersion();
        service.forgetDeleted();
        assertTrue(cache.containsKey(key));
        deleteCase(projectId, () -> { });
        service.forgetDeleted();
        assertFalse(cache.containsKey(key));
    }

    /** Publishes a note that says {@code mark}. */
    Map<String, Object> publishNote(String mark) {
        return service.publish(projectId, lawyer, Map.of("definition", Map.of("name", "合成助手", "lawyerName", "合成律师", "folders", List.of("须知")),
                "docs", List.of(Map.of("path", "须知/试用期.md", "content", "# 试用期\n最长多久：" + mark))));
    }

    /** Number and version are how a computer recognises what it published: two computers must never get the same (dev-board#3010). */
    @Test
    void publishingAtTheSameMomentGivesEveryComputerItsOwnVersion() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 10; round++) {
                if (round % 5 == 0) service.delete(projectId, lawyer); // the first publication of all, too
                int before = round % 5 * 4;
                CountDownLatch go = new CountDownLatch(1);
                Map<String, Future<Map<String, Object>>> all = new LinkedHashMap<>();
                for (int i = 0; i < 4; i++) {
                    String mark = "note-" + round + "-" + i;
                    all.put(mark, pool.submit(() -> { go.await(); return publishNote(mark); }));
                }
                go.countDown();
                Map<Object, String> byVersion = new TreeMap<>();
                Set<Object> numbers = new HashSet<>();
                for (var e : all.entrySet()) {
                    Map<String, Object> seen = e.getValue().get(30, TimeUnit.SECONDS);
                    byVersion.put(seen.get("version"), e.getKey()); numbers.add(seen.get("agentId"));
                }
                assertEquals(Set.of(before + 1, before + 2, before + 3, before + 4), byVersion.keySet());
                assertEquals(Set.of(agent().getId()), numbers);
                assertEquals(List.of("# 试用期\n最长多久：" + byVersion.get(before + 4)),
                        docs.findByAgentIdOrderByPathAsc(agent().getId()).stream().map(ClientAgentDoc::getContent).toList(), "the notes of the newest version, once");
            }
        } finally { pool.shutdownNow(); }
    }

    /** The notes are kept in memory per number and version: a question between two publications must not keep the older ones alive. */
    @Test
    void afterTwoPublicationsAtOnceTheClientIsAnsweredFromTheLastOne() throws Exception {
        int before = agent().getVersion();
        // Each publication stops after its version is written and before its notes are.
        BlockingQueue<CountDownLatch> stopped = new LinkedBlockingQueue<>();
        ReflectionTestUtils.setField(service, "docs", java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ClientAgentDocRepository.class}, (proxy, method, args) -> {
                    if (method.getName().equals("deleteByAgentId")) {
                        CountDownLatch go = new CountDownLatch(1);
                        stopped.add(go);
                        if (!go.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("never released");
                    }
                    try { return method.invoke(docs, args); }
                    catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                }));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> one = pool.submit(() -> publishNote("first-note"));
            CountDownLatch first = stopped.poll(20, TimeUnit.SECONDS);
            Future<Map<String, Object>> two = pool.submit(() -> publishNote("second-note"));
            Thread.sleep(500); // the second is under way and waits for the first
            assertFalse(two.isDone());
            first.countDown();
            assertEquals(before + 1, one.get(20, TimeUnit.SECONDS).get("version"));
            CountDownLatch second = stopped.poll(20, TimeUnit.SECONDS);
            ReflectionTestUtils.invokeMethod(service, "load", agent()); // what an answer reads at this moment
            second.countDown();
            Object version = two.get(20, TimeUnit.SECONDS).get("version");
            assertEquals("ANSWERED", ask(client).get("outcome"));
            assertTrue(host.lastRequest.contains("second-note"), host.lastRequest);
            assertFalse(host.lastRequest.contains("first-note"), host.lastRequest);
            assertEquals(before + 2, version);
        } finally {
            pool.shutdownNow();
            ReflectionTestUtils.setField(service, "docs", docs);
        }
    }

    /** With a model that answers normally: whatever the client's page asks for, the assistant's number is not in it. */
    @Test
    void theClientNeverGetsTheNumberOfTheAssistant() throws Exception {
        long number = 987_654_321L + System.nanoTime() % 1_000_000; // unlike any other number in the replies
        service.delete(projectId, lawyer);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s ->
                entityManager.createNativeQuery("alter table client_agent alter column id restart with " + number).executeUpdate());
        publish();
        assertEquals(number, service.get(projectId, lawyer).get("agentId"), "the lawyer's computer does get it");

        Map<String, Object> asked = service.ask(client, "试用期最长多久？", null);
        Map<String, Object> rows = service.clientMessages(client, null);
        Map<?, ?> answer = (Map<?, ?>) ((List<?>) rows.get("messages")).get(((List<?>) rows.get("messages")).size() - 1);
        assertEquals("ANSWERED", answer.get("outcome"));
        assertEquals(List.of(MAIN), host.asked);
        Long id = ((Number) answer.get("id")).longValue();
        String seen = new ObjectMapper().writeValueAsString(List.of(asked, rows, service.clientMessagesById(client, List.of(id)),
                service.portal(client), service.requestLawyer(client, id)));
        assertTrue(seen.contains("最长六个月"), seen);
        for (String word : List.of("agentId", "version", String.valueOf(number))) assertFalse(seen.contains(word), word + " in " + seen);
        assertThrows(ClientAgentService.Forbidden.class, () -> service.get(projectId, client));
    }

    @Test
    void theDefaultIsAnnouncedToMoreAssistantsThanOneBatchHolds() {
        List<ClientAgent> many = new ArrayList<>();
        for (int i = 0; i < 2 * ClientAgentService.ANNOUNCE_AT_ONCE + 1; i++) {
            ClientAgent a = new ClientAgent();
            org.springframework.beans.BeanUtils.copyProperties(agent(), a, "id", "clientMonthlyLimitCents", "limitNoticeAt");
            a.setProjectId(-1000L - i);
            many.add(a);
        }
        try {
            many = agents.saveAllAndFlush(many);
            service.announceDefaultLimit();
            assertTrue(agents.findAllById(many.stream().map(ClientAgent::getId).toList()).stream().allMatch(a -> a.getLimitNoticeAt() != null));
            assertNull(agent().getLimitNoticeAt(), "it has a limit of its own already");
        } finally { agents.deleteAll(many); }
    }

    @Test
    void gateway409AndNginx405CountTowardBudgetWhileOther409StaysUncharged() {
        String unfinished409 = "{\"error\":\"service_unavailable\",\"message\":\"The server did not finish responding. Your request may already have been processed. Please check the result before trying again.\"}";
        host.does.put(MAIN, new AnswerHost.RawReply(409, "application/json", unfinished409));
        used(client, 0);
        assertEquals("ESCALATED", ask(client).get("outcome"));
        assertEquals(List.of(MAIN), host.asked, "409 never retries or switches models");
        assertTrue(row(client).getUsedMicros() > 0, "gateway 409 service_unavailable may have been charged and must count toward monthly budget");

        host.asked.clear();
        String nginx405 = "<html><head><title>405 Not Allowed</title></head><body><center><h1>405 Not Allowed</h1></center><hr><center>nginx</center></body></html>";
        host.does.put(MAIN, new AnswerHost.RawReply(405, "text/html", nginx405));
        used(client, 0);
        assertEquals("ESCALATED", ask(client).get("outcome"));
        assertEquals(List.of(MAIN), host.asked);
        assertTrue(row(client).getUsedMicros() > 0, "legacy nginx 405 on POST may have been processed and must count toward monthly budget");

        host.asked.clear();
        host.does.put(MAIN, new AnswerHost.RawReply(409, "application/json", "{\"error\":\"conflict\",\"message\":\"Resource conflict\"}"));
        used(client, 0);
        assertEquals("ESCALATED", ask(client).get("outcome"));
        assertEquals(List.of(MAIN), host.asked);
        assertEquals(0, row(client).getUsedMicros(), "other provider 409 stays uncharged");

        // dev-board#3172 Item 12: real website nested payloads (lib/platform-ai/proxy.ts:29-39) and nginx flat
        // unfinished.json (deploy/nginx/unfinished.json) may have been charged and MUST count the FIRST model's hold
        // (> 2 * 5596 * 20, strictly larger than SECOND_COST so a fallback answer cannot mask an uncharged bug).
        for (AnswerHost.RawReply uncertain503 : List.of(
                new AnswerHost.RawReply(503, "application/json",
                        "{\"error\":{\"code\":\"usage_pending\",\"type\":\"usage_pending\",\"message\":\"本次用量待核对，可到账户页查看\"}}"),
                new AnswerHost.RawReply(503, "application/json",
                        "{\"error\":\"usage_pending\",\"message\":\"Usage verification is pending.\"}"),
                new AnswerHost.RawReply(503, "application/json", unfinished409))) {
            host.asked.clear();
            host.does.put(MAIN, uncertain503);
            used(client, 0);
            ask(client);
            assertTrue(row(client).getUsedMicros() > 2 * 5596 * 20,
                    "uncertain 503 must count first model's hold (not only SECOND_COST): " + uncertain503);
        }

        for (AnswerHost.RawReply uncertain409 : List.of(
                new AnswerHost.RawReply(409, "application/json",
                        "{\"error\":{\"code\":\"request_already_submitted\",\"type\":\"request_already_submitted\",\"message\":\"该请求已受理，请勿重复提交\"}}"),
                new AnswerHost.RawReply(409, "application/json",
                        "{\"error\":{\"code\":\"request_id_conflict\",\"type\":\"request_id_conflict\",\"message\":\"请求编号已用于其他内容\"}}"))) {
            host.asked.clear();
            host.does.put(MAIN, uncertain409);
            used(client, 0);
            assertEquals("ESCALATED", ask(client).get("outcome"));
            assertEquals(List.of(MAIN), host.asked);
            assertTrue(row(client).getUsedMicros() > 2 * 5596 * 20,
                    "uncertain website 409 must count toward budget: " + uncertain409);
        }

        // Fresh client to stay under per-client ask rate limit when verifying uncharged 503 cases
        Long secondClient = codes.issueClientCode(projectId, lawyer, "合成客户二", false).clientUserId();
        for (AnswerHost.RawReply uncharged503 : List.of(
                new AnswerHost.RawReply(503, "application/json",
                        "{\"error\":\"service_unavailable\",\"message\":\"The service is updating, please try again in a moment.\"}"),
                new AnswerHost.RawReply(503, "application/json",
                        "{\"error\":{\"code\":\"not_configured\",\"type\":\"not_configured\",\"message\":\"平台 AI 尚未配置完成\"}}"),
                new AnswerHost.RawReply(503, "application/json",
                        "{\"error\":{\"code\":\"reconciliation_required\",\"type\":\"reconciliation_required\",\"message\":\"平台 AI 用量正在核对，暂时无法接受新请求\"}}"))) {
            host.asked.clear();
            host.does.put(MAIN, uncharged503);
            used(secondClient, 0);
            ask(secondClient);
            assertEquals(SECOND_COST, row(secondClient).getUsedMicros(), "uncharged 503 must not count first model: " + uncharged503);
        }
    }
}
