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
        spends.deleteAll();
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
        s.setUsedMicros(micros); s.setNoticeLevel(0); s.setReadAt(null);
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
        assertEquals(List.of("LIMIT_REACHED"), kinds());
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
        host.does.put(MAIN, 502); used(client, 0);
        assertEquals("ANSWERED", ask(client).get("outcome"));
        assertTrue(row(client).getUsedMicros() > 2 * 5596 * 20, "a broken gateway may have answered: the most it can have been");

        host.does.clear(); host.tokens = null; used(client, 0);
        ask(client);
        assertTrue(row(client).getUsedMicros() > 2 * 5596 * 20, "no usage reported: the most it can have been");
    }

    @Test
    void aNewMonthStartsAtZeroAndAHigherLimitCountsAtOnce() {
        used(client, LIMIT);
        assertEquals("ESCALATED", ask(client).get("outcome"));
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
                spends.deleteAll();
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
}
