// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.service.assignment.AssignmentModelUpgrade;
import dev.langchain4j.data.message.AiMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/** 0.98.0 的库升级后，没有一条交办因为模型编号被新暂停（dev-board#2817）。真的库、模型目录与编排器。 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:assignment-model-upgrade-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AssignmentModelUpgradeTest {
    private static final String OLD = "deepseek/deepseek-v4-pro";

    @Autowired
    AssistantAssignmentRepository assignments;
    private final AssignmentModelNameTest site = new AssignmentModelNameTest();

    @BeforeEach
    void setUp() {
        site.setUp();
        site.domestic = true;
        add("old id", OLD, AssistantAssignment.ACTIVE, null);
        add("offered", "qwen3.8-flash", AssistantAssignment.ACTIVE, null);
        add("auto", "auto", AssistantAssignment.ACTIVE, null);
        add("empty", null, AssistantAssignment.ACTIVE, null);
        add("paused", "moonshotai/kimi-k3", AssistantAssignment.PAUSED, "USER");
    }

    @AfterEach
    void tearDown() {
        assignments.deleteAll();
    }

    private void add(String title, String model, String state, String pausedReason) {
        AssistantAssignment a = new AssistantAssignment();
        a.setProjectId(7L);
        a.setUserId(3L);
        a.setTitle(title);
        a.setInstruction("出摘要");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        a.setState(state);
        a.setPausedReason(pausedReason);
        a.setModelId(model);
        a.setCreatedAt(LocalDateTime.of(2026, 12, 20, 9, 0));
        a.setActivatedAt(a.getCreatedAt());
        a.setCapCents(500L);
        a.setCapCurrency("CNY");
        a.setUpdatedAt(a.getCreatedAt());
        assignments.save(a);
    }

    /** 标题 → 模型 / 状态 / 暂停原因 / 版本。 */
    private Map<String, String> rows() {
        Map<String, String> out = new TreeMap<>();
        for (AssistantAssignment a : assignments.findAll()) {
            out.put(a.getTitle(), a.getModelId() + " " + a.getState() + " " + a.getPausedReason() + " v" + a.getVersion());
        }
        return out;
    }

    /** 应用启动一次并开着二十来分钟：新的实例，同一个库、同一份设置。 */
    private AssignmentModelUpgrade start() {
        AssignmentModelUpgrade upgrade = fresh();
        minutes(upgrade);
        return upgrade;
    }

    private AssignmentModelUpgrade fresh() {
        return new AssignmentModelUpgrade(assignments, site.settings, site.models);
    }

    private static void minutes(AssignmentModelUpgrade upgrade) {
        for (int i = 0; i < 18; i++) upgrade.run();   // 清空一轮、等 16 轮、记下一轮
    }

    /** 带着这个编号跑一次；返回实际用的模型，暂停时是 [] 且记「模型已不可用」。 */
    private List<String> runOnce(String model) {
        AssignmentCardModelTest app = new AssignmentCardModelTest();
        app.setUp();
        app.site = site.models;
        app.turn("assign-run-once", AssignmentCardModelTest.RUN_PROMPT, model, "ASK", AiMessage.from("草稿"));
        assertEquals(app.modelsUsed.isEmpty() ? AgentOrchestrator.ASSIGNMENT_MODEL_GONE : null, app.orchestrator.takeAssignmentFailureKey("assign-run-once"), model);
        return app.modelsUsed;
    }

    /** 运行前的检查放行之后 change，再改路由；返回失败键与实际用的模型。 */
    private String runWithChange(String model, Runnable change) {
        AssignmentCardModelTest app = new AssignmentCardModelTest();
        app.setUp();
        app.site = site.models;
        app.afterGuard = change;
        app.turn("assign-run-change", AssignmentCardModelTest.RUN_PROMPT, model, "ASK", AiMessage.from("草稿"));
        return app.orchestrator.takeAssignmentFailureKey("assign-run-change") + " " + app.modelsUsed;
    }

    /** 这次运行失败、下次再试：不暂停，没有请求任何模型。 */
    private static final String PASSING_FAILURE = "account []";

    private String model(String title) {
        return assignments.findAll().stream().filter(a -> title.equals(a.getTitle())).findFirst().orElseThrow().getModelId();
    }

    private boolean recorded() {
        return site.stored.containsKey(AssignmentModelUpgrade.DONE_KEY);
    }

    /** 每件在用的交办真的走一遍编排器：都请求到了模型、没有「模型已不可用」。返回标题 → 实际用的模型。 */
    private Map<String, String> runActive() {
        AssignmentCardModelTest app = new AssignmentCardModelTest();
        app.setUp();
        app.site = site.models;
        Map<String, String> ran = new TreeMap<>();
        for (AssistantAssignment a : assignments.findAll()) {
            if (!AssistantAssignment.ACTIVE.equals(a.getState())) continue;
            app.modelsUsed.clear();
            String conversation = "assign-run-" + a.getId();
            app.turn(conversation, AssignmentCardModelTest.RUN_PROMPT, a.getModelId(), "ASK", AiMessage.from("草稿"));
            assertNull(app.orchestrator.takeAssignmentFailureKey(conversation), a.getTitle());
            ran.put(a.getTitle(), String.join(",", app.modelsUsed.stream().distinct().map(String::valueOf).toList()));
        }
        return ran;
    }

    @Test
    @DisplayName("国内站首次启动：不提供的编号清空，其余一律不动；在用的都能运行，那条跑的仍是默认模型（提示超过 1200 字也不升档）；第二次启动没有变化")
    void theFirstStartOnTheDomesticSiteChangesOnlyWhatIsNotOffered() {
        Map<String, String> before = rows();
        assertEquals("qwen3.8-flash", runActive().get("old id"), "0.98.0 runs it on the site's default model");
        start();
        Map<String, String> after = rows();
        // 模型为空：交办行写「默认模型」（assignment-ui.test.mjs）
        assertTrue(after.get("old id").startsWith("null ACTIVE null"), after.toString());
        assertTrue(after.get("paused").startsWith("null PAUSED USER"), after.toString());
        for (String same : List.of("offered", "auto", "empty")) assertEquals(before.get(same), after.get(same));
        assertTrue(recorded());
        assertEquals(Map.of("old id", "qwen3.8-flash", "offered", "qwen3.8-flash", "auto", "qwen3.8-max", "empty", "qwen3.8-flash"), runActive());

        start();
        assertEquals(after, rows(), "the second start changes nothing");
        // 之后换站来的编号不再改：按新规则暂停
        add("moved later", OLD, AssistantAssignment.ACTIVE, null);
        start();
        assertTrue(rows().get("moved later").startsWith(OLD + " ACTIVE"), rows().toString());
    }

    @Test
    @DisplayName("读不到目录：不改、不记，旧交办这期间也不被拦；读到后同一次启动里补做")
    void nothingHappensUntilTheCatalogueCanBeRead() {
        Map<String, String> before = rows();
        site.offline = true;
        AssignmentModelUpgrade upgrade = start();
        assertEquals(before, rows());
        assertFalse(recorded());
        site.offline = false;
        assertEquals("qwen3.8-flash", runActive().get("old id"), "until then it runs on the default model, as in 0.98.0");
        minutes(upgrade);
        assertTrue(rows().get("old id").startsWith("null ACTIVE"), rows().toString());
        assertTrue(recorded());
    }

    @Test
    @DisplayName("国际站：本站提供的一条都不改，不读目录；以后换到国内站也不补改")
    void theInternationalSiteIsLeftAlone() {
        site.domestic = false;
        Map<String, String> before = rows();
        start();
        assertEquals(before, rows());
        assertEquals(0, site.calls.get(), "no catalogue request");
        assertTrue(recorded());
        site.domestic = true;
        start();
        assertEquals(before, rows());
    }

    @Test
    @DisplayName("国际站因地区不提供的闭源模型：0.98.0 起就换默认模型运行，不暂停；升级后一样")
    void aRegionDeniedModelOnTheInternationalSiteStillRunsOnTheDefault() {
        site.domestic = false;
        assignments.deleteAll();
        add("claude", "anthropic/claude-sonnet-5.5", AssistantAssignment.ACTIVE, null);
        assertEquals(Map.of("claude", OLD), runActive());
        start();
        assertEquals(Map.of("claude", OLD), runActive());
    }

    @ParameterizedTest
    @ValueSource(strings = {"qwen/qwen3.8-max", "qwen/qwen3.8-max-0902", "qwen/qwen3.7-flash", "bytedance-seed/seed-2.0-lite"})
    @DisplayName("国际站撤下的型号：首次启动清空一次，改用默认模型；第二次启动没有变化；之后新建的写着它就暂停，不发请求")
    void aModelRemovedFromTheInternationalSiteIsClearedOnceAndLaterPaused(String removed) {
        site.domestic = false;
        add("removed", removed, AssistantAssignment.ACTIVE, null);
        add("removed, paused", removed, AssistantAssignment.PAUSED, "USER");
        Map<String, String> before = rows();
        start();
        Map<String, String> after = rows();
        // 模型为空：交办行写「默认模型」（assignment-ui.test.mjs）
        assertTrue(after.get("removed").startsWith("null ACTIVE null"), after.toString());
        assertTrue(after.get("removed, paused").startsWith("null PAUSED USER"), after.toString());
        for (String same : List.of("old id", "offered", "auto", "empty", "paused")) assertEquals(before.get(same), after.get(same));
        assertTrue(recorded());

        start();
        assertEquals(after, rows(), "the second start changes nothing");
        assignments.deleteAll();
        add("removed", null, AssistantAssignment.ACTIVE, null);
        assertEquals(Map.of("removed", OLD), runActive(), "the international default");

        AssignmentCardModelTest app = new AssignmentCardModelTest();
        app.setUp();
        app.site = site.models;
        app.turn("assign-run-new", AssignmentCardModelTest.RUN_PROMPT, removed, "ASK", AiMessage.from("草稿"));
        assertEquals(List.of(), app.modelsUsed, "nothing is sent");
        assertEquals(AgentOrchestrator.ASSIGNMENT_MODEL_GONE, app.orchestrator.takeAssignmentFailureKey("assign-run-new"));
    }

    @Test
    @DisplayName("首次启动时正用本地模型：不改、不记；切回平台后补做，不会直接暂停")
    void nothingIsRecordedWhileALocalModelIsInUse() {
        site.domestic = false;
        add("removed", "qwen/qwen3.7-flash", AssistantAssignment.ACTIVE, null);
        site.provider = "OLLAMA";
        Map<String, String> before = rows();
        AssignmentModelUpgrade upgrade = start();
        assertEquals(before, rows());
        assertFalse(recorded());
        site.provider = null;
        minutes(upgrade);
        assertTrue(rows().get("removed").startsWith("null ACTIVE"), rows().toString());
        assertTrue(recorded());
    }

    private static final String REMOVED = "qwen/qwen3.7-flash";

    @Test
    @DisplayName("国际站平台通道：先清空，后记「做完」；清空前就带着旧编号开跑的那次用默认模型，记下之后才暂停")
    void theRemovedModelIsClearedBeforeTheMarkIsWritten() {
        site.domestic = false;
        add("removed", REMOVED, AssistantAssignment.ACTIVE, null);
        AssignmentModelUpgrade upgrade = fresh();
        upgrade.run();
        assertNull(model("removed"));
        assertFalse(recorded(), "a run that took the old id just before the clearing must not meet the mark");
        assertEquals(List.of(OLD), runOnce(REMOVED));
        for (int round = 1; round <= 16; round++) {
            upgrade.run();
            assertFalse(recorded(), "round " + round + ": a run may wait in the queue for up to 15 minutes");
        }
        assertEquals(List.of(OLD), runOnce(REMOVED), "handed over before the clearing, reaches the guard now");
        upgrade.run();
        assertTrue(recorded());
        assertEquals(List.of(), runOnce(REMOVED));
    }

    @Test
    @DisplayName("等的期间又来一条要清的：清掉它，重新等满")
    void everyClearingStartsTheWaitAgain() {
        site.domestic = false;
        add("removed", REMOVED, AssistantAssignment.ACTIVE, null);
        AssignmentModelUpgrade upgrade = fresh();
        for (int i = 0; i < 10; i++) upgrade.run();
        add("late", REMOVED, AssistantAssignment.ACTIVE, null);
        for (int i = 0; i < 8; i++) upgrade.run();
        assertNull(model("late"));
        for (int i = 0; i < 16; i++) upgrade.run();
        assertFalse(recorded());
        upgrade.run();
        assertTrue(recorded());
    }

    @Test
    @DisplayName("升级改动还没做完就到点：撤下的型号这一次用默认模型跑一遍，不暂停，存的不动")
    void aRunBeforeTheClearingUsesTheDefaultModel() {
        site.domestic = false;
        for (String removed : List.of(REMOVED, "qwen/qwen3.8-max")) assertEquals(List.of(OLD), runOnce(removed));
        assertEquals(List.of("moonshotai/kimi-k3"), runOnce("moonshotai/kimi-k3"), "an offered one keeps its model");
        site.firm = true;
        assertEquals(List.of("qwen3.8-flash"), runOnce("vendor/gone"), "through a gateway too");
        assertFalse(recorded());
    }

    @Test
    @DisplayName("国际站的团队账户（百炼网关）：按团队自己的目录。有的不清空、不暂停；没有的升级时清空，之后暂停，不悄悄用默认模型")
    void aFirmAccountOnTheInternationalSiteIsJudgedByItsOwnCatalogue() {
        site.domestic = false;
        site.firm = true;
        add("firm has it", REMOVED, AssistantAssignment.ACTIVE, null);
        add("firm lacks it", "moonshotai/kimi-k3", AssistantAssignment.ACTIVE, null);
        start();
        assertEquals(REMOVED, model("firm has it"));
        assertNull(model("firm lacks it"));
        assertTrue(recorded());
        assertEquals(List.of(REMOVED), runOnce(REMOVED));
        assertEquals(List.of(), runOnce("moonshotai/kimi-k3"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"OLLAMA", "OPENROUTER"})
    @DisplayName("本地模型、自备 Key：从不算「不提供」，由判断自己查")
    void aLocalModelOrOwnKeyNeverCountsAsNotOffered(String provider) {
        org.springframework.test.util.ReflectionTestUtils.setField(site.models, "localMode", "OLLAMA".equals(provider));
        site.stored.put(AssignmentModelUpgrade.DONE_KEY, "done");
        site.provider = provider;
        for (boolean firm : new boolean[] {false, true}) {
            site.domestic = false;
            site.firm = firm;
            for (String id : List.of(REMOVED, "vendor/gone")) {
                assertFalse(site.models.assignmentModelNotOffered(id), id);
                assertFalse(site.models.requireAssignmentModel(id), id);
            }
        }
        assertEquals(0, site.calls.get());
    }

    @Test
    @DisplayName("没登录：不知道账户走哪条通道，不改、不记")
    void nothingIsClearedWhileSignedOut() {
        site.domestic = false;
        add("removed", REMOVED, AssistantAssignment.ACTIVE, null);
        Map<String, String> before = rows();
        site.signedOut = true;
        AssignmentModelUpgrade upgrade = start();
        assertEquals(before, rows());
        assertFalse(recorded());
        site.signedOut = false;
        site.firm = true;   // 登录的是团队账户，团队有这个型号
        minutes(upgrade);
        assertEquals(REMOVED, model("removed"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"id\":\"qwen3.8-max\",\"supportsTools\":true}",
            "{\"name\":\"no id\"}",
            "\"?\""})
    @DisplayName("目录有读不出的行：说不准的不清空、不记、也不暂停；读全后补做")
    void anIncompleteCatalogueClearsNothing(String badRow) {
        String good = "{\"id\":\"qwen3.8-flash\",\"supportsTools\":true,\"inputPricePerMillion\":1,\"outputPricePerMillion\":2}";
        add("max", "qwen3.8-max", AssistantAssignment.ACTIVE, null);
        Map<String, String> before = rows();
        site.gatewayBody = "{\"models\":[" + good + "," + badRow + "]}";
        AssignmentModelUpgrade upgrade = start();
        assertEquals(before, rows());
        assertFalse(recorded());
        var e = assertThrows(com.checkba.service.account.AccountException.class, () -> site.models.requireAssignmentModel("qwen3.8-max"));
        assertNotEquals(PlatformModelCatalog.MODEL_UNAVAILABLE_REASON, e.getReason(), "a passing failure, not a pause");
        site.gatewayBody = null;
        site.clockForward(61_000);
        minutes(upgrade);
        assertEquals("qwen3.8-max", model("max"));
        assertNull(model("old id"));
        assertTrue(recorded());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"id\":\"qwen3.8-max\",\"supportsTools\":true}", "{\"name\":\"no id\"}"})
    @DisplayName("读不出的是别的型号那一行：整份目录都不足以说「没有」。不清空、不记，运行只是这次失败；目录里有的照常运行")
    void aBadRowOfAnotherModelMakesTheWholeListDoubtful(String badRow) {
        String good = "{\"id\":\"qwen3.8-flash\",\"supportsTools\":true,\"inputPricePerMillion\":1,\"outputPricePerMillion\":2}";
        site.gatewayBody = "{\"models\":[" + good + "," + badRow + "]}";
        Map<String, String> before = rows();
        start();
        assertEquals(before, rows());
        assertFalse(recorded());
        for (boolean marked : new boolean[] {false, true}) {
            if (marked) site.stored.put(AssignmentModelUpgrade.DONE_KEY, "done");
            assertEquals(PASSING_FAILURE, runWithChange(OLD, () -> { }));
            assertEquals(List.of("qwen3.8-flash"), runOnce("qwen3.8-flash"));
        }
    }

    @Test
    @DisplayName("指定的型号旧目录里都有：目录是旧的就不记；刷新成功后才记")
    void allNamedModelsPresentInAStaleListIsNotEnoughForTheMark() {
        assignments.deleteAll();
        add("offered", "qwen3.8-flash", AssistantAssignment.ACTIVE, null);
        site.catalog.current();
        site.clockForward(61_000);
        site.offline = true;
        AssignmentModelUpgrade upgrade = start();
        assertFalse(recorded());
        site.offline = false;
        site.clockForward(31_000);
        upgrade.run();
        assertTrue(recorded());
        assertEquals("qwen3.8-flash", model("offered"));
    }

    @Test
    @DisplayName("没有交办指定型号、网关读不到：不记；读到后才记")
    void nothingNamedStillWaitsForTheGateway() {
        assignments.deleteAll();
        add("empty", null, AssistantAssignment.ACTIVE, null);
        site.offline = true;
        AssignmentModelUpgrade upgrade = start();
        assertFalse(recorded());
        site.offline = false;
        upgrade.run();
        assertTrue(recorded());
    }

    @Test
    @DisplayName("读甲账户目录的途中换成了乙账户：甲的目录不能说乙没有，不清空、不记、不暂停")
    void anAccountSwitchedDuringTheFetchClearsNothing() {
        add("only the second has it", REMOVED, AssistantAssignment.ACTIVE, null);
        Map<String, String> before = rows();
        Runnable switchAccount = () -> { site.domestic = false; site.firm = true; };
        // 查完目录可靠、列出型号时它正好过期，于是逐个判断时重读，途中换了账户
        AssistantAssignmentRepository slow = org.mockito.Mockito.mock(AssistantAssignmentRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(assignments));
        org.mockito.Mockito.doAnswer(i -> {
            site.clockForward(61_000);
            site.onFetch = switchAccount;
            return List.of(REMOVED);
        }).when(slow).namedModels();
        new AssignmentModelUpgrade(slow, site.settings, site.models).run();
        assertTrue(site.firm, "the account did change");
        assertEquals(before, rows());
        assertFalse(recorded());

        site.stored.put(AssignmentModelUpgrade.DONE_KEY, "done");
        site.onFetch = null;
        site.domestic = true;
        site.firm = false;
        site.clockForward(61_000);
        site.onFetch = switchAccount;
        assertEquals(PASSING_FAILURE, runWithChange(REMOVED, () -> { }));
        assertEquals(List.of(REMOVED), runOnce(REMOVED), "the next run asks the second account's gateway");
    }

    @ParameterizedTest
    @ValueSource(strings = {"moonshotai/kimi-k3", "vendor/firm-model"})
    @DisplayName("检查放行之后目录变了、没有它了：只是这次失败，不请求模型、不悄悄用默认；下一次才暂停。没指定型号的照常运行")
    void aListThatChangesAfterTheGuardNeverSwitchesTheModel(String named) {
        site.stored.put(AssignmentModelUpgrade.DONE_KEY, "done");
        Runnable removed = () -> {
            site.gatewayBody = AssignmentModelNameTest.body(true, "qwen3.8-flash");
            site.clockForward(61_000);
        };
        site.gatewayBody = AssignmentModelNameTest.body(true, "qwen3.8-flash", named);
        assertEquals("null [" + named + "]", runWithChange(named, () -> { }));
        assertEquals(PASSING_FAILURE, runWithChange(named, removed));
        assertEquals(AgentOrchestrator.ASSIGNMENT_MODEL_GONE + " []", runWithChange(named, () -> { }), "the next run meets the guard");
        for (String unnamed : new String[] {null, "", "auto"}) {
            site.gatewayBody = AssignmentModelNameTest.body(true, "qwen3.8-flash", named);
            site.clockForward(61_000);
            assertEquals("null [qwen3.8-flash]", runWithChange(unnamed, removed), String.valueOf(unnamed));
        }
    }

    @Test
    @DisplayName("刷新失败沿用的旧目录：没有的也不清空、不记、不暂停；刷新成功后补做")
    void aStaleCatalogueClearsNothing() {
        site.catalog.current();
        site.clockForward(61_000);
        site.offline = true;
        Map<String, String> before = rows();
        AssignmentModelUpgrade upgrade = start();
        assertEquals(before, rows());
        assertFalse(recorded());
        var e = assertThrows(com.checkba.service.account.AccountException.class, () -> site.models.requireAssignmentModel(OLD));
        assertNotEquals(PlatformModelCatalog.MODEL_UNAVAILABLE_REASON, e.getReason());
        assertFalse(site.models.requireAssignmentModel("qwen3.8-max"), "an old list is enough to say yes");
        site.offline = false;
        site.clockForward(31_000);
        minutes(upgrade);
        assertNull(model("old id"));
        assertTrue(recorded());
    }

    @Test
    @DisplayName("清空后、记下前退出：下次启动再查一遍，已清空的与还提供的都不变，然后记下")
    void aSecondPassAfterACrashIsHarmless() {
        fresh().run();
        Map<String, String> cleared = rows();
        assertNull(model("old id"));
        assertFalse(recorded());
        add("picked since", "qwen3.8-max", AssistantAssignment.ACTIVE, null);
        cleared.put("picked since", "qwen3.8-max ACTIVE null v0");
        start();
        assertEquals(cleared, rows());
        assertTrue(recorded());
    }
}
