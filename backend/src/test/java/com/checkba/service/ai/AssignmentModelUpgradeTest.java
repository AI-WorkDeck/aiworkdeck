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

    /** 应用启动一次：新的实例，同一个库、同一份设置。 */
    private AssignmentModelUpgrade start() {
        AssignmentModelUpgrade upgrade = new AssignmentModelUpgrade(assignments, site.settings, site.models);
        upgrade.run();
        return upgrade;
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
        upgrade.run();
        assertTrue(rows().get("old id").startsWith("null ACTIVE"), rows().toString());
        assertTrue(recorded());
    }

    @Test
    @DisplayName("国际站：本站提供的一条都不改，不读目录；以后换到国内站也不补改")
    void theInternationalSiteIsLeftAlone() {
        site.domestic = false;
        site.removeTheThreeModels();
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
        site.removeTheThreeModels();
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
        site.removeTheThreeModels();
        add("removed", "qwen/qwen3.7-flash", AssistantAssignment.ACTIVE, null);
        site.provider = "OLLAMA";
        Map<String, String> before = rows();
        AssignmentModelUpgrade upgrade = start();
        assertEquals(before, rows());
        assertFalse(recorded());
        site.provider = null;
        upgrade.run();
        assertTrue(rows().get("removed").startsWith("null ACTIVE"), rows().toString());
        assertTrue(recorded());
    }
}
