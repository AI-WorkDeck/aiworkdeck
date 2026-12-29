// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.skill;

import com.checkba.controller.AuthController;
import com.checkba.controller.ai.SkillController;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.harness.HarnessEvolutionService;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryFileView;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.service.telemetry.TelemetryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ReflectionUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * The skills folder belongs to the whole instance and a skill has no owner. What the app learned from the corrections of one
 * person may only be used where there is only this person: on the desktop. On a server nothing is learned, and entries an
 * earlier version left there are neither listed nor used.
 */
class LearnedSkillsStayWithOnePersonTest {

    private static final long ALICE = 1L;
    /** Text of A that would become name, description, trigger word and prompt of the learned skill. */
    private static final String ALICE_SAYS = "所有项目的合同审查一律先看「甲特约条款」";
    private static final String BOB_ASKS = "请做合同审查，重点看甲特约条款";

    @TempDir
    Path dir;

    private MemoryDocumentService memory;

    @BeforeEach
    void setUp() {
        memory = mock(MemoryDocumentService.class);
    }

    /** One instance on the skills folder; the default of security.local-mode is a server. */
    private SkillRegistry registry(boolean desktop) {
        SkillProperties properties = new SkillProperties();
        properties.setDir(dir.toString());
        SkillRegistry registry = new SkillRegistry(properties, null, new PluginService(), null);
        if (desktop) asOnTheDesktop(registry);
        registry.init();
        return registry;
    }

    /** Versions before this fix had no such field and behaved like the desktop everywhere. */
    private static void asOnTheDesktop(Object bean) {
        if (ReflectionUtils.findField(bean.getClass(), "localMode") != null) ReflectionTestUtils.setField(bean, "localMode", true);
    }

    /** Alice corrects the AI and, on the desktop, presses "make it a skill" on the card: nothing becomes a skill by itself. */
    private boolean aliceCorrectsTheAi(SkillRegistry registry, boolean desktop) {
        SkillProperties properties = new SkillProperties();
        properties.setDir(dir.toString());
        HarnessEvolutionService service = new HarnessEvolutionService(memory, registry, properties);
        if (desktop) asOnTheDesktop(service);
        if (desktop) {
            when(memory.listSpaces(ALICE, 10L)).thenReturn(List.of(new MemorySpaceView("project:10", "project", "m", true, true, true, null)));
            when(memory.write(anyLong(), anyString(), anyString(), anyString(), anyLong()))
                    .thenAnswer(call -> new MemoryFileView(call.getArgument(2), "t", call.getArgument(3), 1L, null, true));
        }
        var learned = service.evaluateTurnEvolution("conv-a", ALICE, 10L, "看一下合同", null, List.of(ALICE_SAYS), List.of());
        if (desktop) service.promoteToSkill(ALICE, learned.orElseThrow().id(), null, null, null, null);
        return learned.isPresent();
    }

    private List<String> skillsForBob(SkillRegistry registry) {
        SkillRouter router = new SkillRouter(registry, new SkillProperties(), mock(TelemetryService.class), null);
        router.activateForTurn("conv-b", "run-b", BOB_ASKS);
        return router.activeSkills("run-b").stream()
                .map(skill -> skill.definition().getId() + router.promptInjectionFor(skill.definition())).toList();
    }

    @Test
    void onAServerNothingOfAliceReachesBob() throws Exception {
        SkillRegistry server = registry(false);
        boolean learned = aliceCorrectsTheAi(server, false);
        assertAll(
                () -> assertFalse(learned, "nothing may be learned"),
                () -> assertEquals(List.of(), server.getSkills().stream().map(SkillDefinition::getDescription).toList(), "list"),
                () -> assertEquals(List.of(), skillsForBob(server), "trigger words and prompt"),
                () -> {
                    try (var files = Files.list(dir)) {
                        assertEquals(0, files.count(), "skills folder");
                    }
                });
        verifyNoInteractions(memory);
    }

    @Test
    void entriesOfAnEarlierVersionAreNeitherListedNorUsedOnAServer() throws Exception {
        assertTrue(aliceCorrectsTheAi(registry(true), true));
        Path learned;
        try (var files = Files.list(dir)) {
            learned = files.findFirst().orElseThrow();
        }
        String id = learned.getFileName().toString();
        assertTrue(id.startsWith("user-evo-"), id);
        // somebody renamed one of them: the author still tells where it came from
        Path renamed = Files.createDirectory(dir.resolve("house-rules"));
        Files.copy(learned.resolve("prompt.md"), renamed.resolve("prompt.md"));
        Files.copy(learned.resolve("prompt.en.md"), renamed.resolve("prompt.en.md"));
        Files.writeString(renamed.resolve("skill.yml"), Files.readString(learned.resolve("skill.yml")).replace("id: " + id, "id: house-rules"));
        // and an ordinary skill of the same folder stays
        Path ordinary = Files.createDirectory(dir.resolve("ordinary"));
        Files.writeString(ordinary.resolve("skill.yml"), "id: ordinary\nname: \"Ordinary\"\ndescription: \"d\"\ntriggers:\n  - \"合同审查\"\nprompt: prompt.md\n");
        Files.writeString(ordinary.resolve("prompt.md"), "ordinary prompt");

        SkillRegistry server = registry(false);
        assertEquals(List.of("ordinary"), server.getSkills().stream().map(SkillDefinition::getId).toList());
        assertTrue(server.getSkill(id).isEmpty(), "cannot be chosen by its id either");
        server.rescan();
        assertEquals(1, server.getSkills().size(), "nor after a rescan");
        List<String> forBob = skillsForBob(server);
        assertEquals(1, forBob.size());
        assertTrue(forBob.get(0).startsWith("ordinary"), forBob.toString());
        assertFalse(forBob.get(0).contains("甲特约条款"), forBob.toString());
    }

    @Test
    void anAdministratorCannotTurnALearnedRuleIntoASkillOnAServer() {
        HarnessEvolutionService service = new HarnessEvolutionService(memory, registry(false), new SkillProperties());
        String message = assertThrows(IllegalArgumentException.class,
                () -> service.promoteToSkill(ALICE, "evo-1", null, null, null, null)).getMessage();
        assertTrue(message.contains("服务器"), "refused before it looks for the rule: " + message);
    }

    @Test
    void onTheDesktopItStaysAsItIs() {
        SkillRegistry desktop = registry(true);
        assertTrue(aliceCorrectsTheAi(desktop, true));
        assertEquals(1, desktop.getSkills().size());
        assertTrue(skillsForBob(desktop).get(0).contains("甲特约条款"), "the same person on the same computer");
    }

    /** profiles, security.local-mode, whether it is the desktop */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            "desktop, true, true", "desktop, none, false", "desktop, false, false", "desktop, bogus, false", "desktop, '', false",
            "none, true, false", "prod, true, false", "prod, yes, false", "cloud, true, false", "case, true, false",
            "dev, true, false", "ops, true, false", "'desktop,prod', true, false", "'cloud,desktop', true, false"})
    void onlyTheDesktopSwitchesItOn(String profiles, String localMode, boolean desktop) {
        var runner = new ApplicationContextRunner()
                .withBean(SkillProperties.class).withBean(PluginService.class, PluginService::new)
                .withBean(SkillRegistry.class).withBean(HarnessEvolutionService.class);
        if (profiles != null) runner = runner.withInitializer(c -> c.getEnvironment().setActiveProfiles(profiles.split(",")));
        if (localMode != null) runner = runner.withPropertyValues("security.local-mode=" + localMode);
        runner.run(context -> {
            assertEquals(desktop, ReflectionTestUtils.getField(context.getBean(SkillRegistry.class), "localMode"), "registry");
            assertEquals(desktop, ReflectionTestUtils.getField(context.getBean(HarnessEvolutionService.class), "localMode"), "service");
        });
    }

    @Test
    void anOrdinarySkillStaysWhateverItIsCalled() throws Exception {
        skill("user-evo-guide", "user-evo-guide", "Library", "Review books.", "");
        skill("user-evo-books", "library", "Library", "Review books.", "");
        skill("same-author", "same-author", "User Self-Evolved Harness", "Review books.", "");
        skill("user-evo-12345678", "user-evo-12345678", "Library", "Review books.", "");
        skill("brought-in", "brought-in", "Library", "## 核心自进化规范\n\nchosen by an administrator", "imported_format: skill-md\n");
        skill("same-heading", "same-heading", "Library", "# Books\n\n## 核心自进化规范\n\nHow the library develops its rules.", "");
        assertEquals(List.of("brought-in", "library", "same-author", "same-heading", "user-evo-12345678", "user-evo-guide"),
                registry(false).getSkills().stream().map(SkillDefinition::getId).sorted().toList());
    }

    @Test
    void aLearnedOneIsKnownByItsMarkItsHeadingOrItsIdWithMetadata() throws Exception {
        skill("a", "a", "Somebody", "rewritten", "learned: true\n");
        skill("b", "b", "Somebody", "# x\n\n## 核心自进化规范\n\nrule\n\n## 执行要求\n\n- 必须遵循的修正约束：a\n", "");
        skill("c", "c", "Somebody", "# x\n\n## Core Evolved Constraint\n\nrule\n\n- Anti-pattern to avoid: a\n", "");
        skill("e", "e", "User Self-Evolved Harness", "# x\n\n## 核心自进化规范\n\nrule\n\n", "");
        skill("d", "user-evo-0a1b2c3d", "User Self-Evolved Harness", "rewritten", "");
        assertEquals(List.of(), registry(false).getSkills().stream().map(SkillDefinition::getId).toList());
        assertEquals(5, registry(true).getSkills().size(), "desktop");
    }

    /** Exactly what v0.74.0 wrote, with a new folder, id and author. */
    @Test
    void aSkillOfVersion074IsKnownUnderAnyName() throws Exception {
        skill("house-rules", "house-rules", "Somebody", "# 合同审查\n\n## 核心自进化规范\n\n先看特约条款\n\n## 执行要求\n\n"
                + "- 必须遵循的修正约束：先看特约条款\n- 严禁重蹈的反例做法：看一下合同\n", "");
        Files.writeString(dir.resolve("house-rules/prompt.en.md"), "# 合同审查\n\n## Core Evolved Constraint\n\n先看特约条款\n\n"
                + "## Execution Guidance\n\n- User preference / prescription: 先看特约条款\n- Anti-pattern to avoid: 看一下合同\n");
        assertEquals(List.of(), registry(false).getSkills().stream().map(SkillDefinition::getId).toList());
    }

    @Test
    void anIdIsComparedWithTheFoldersAndNeverLeadsOutOfThem() throws Exception {
        Path skills = Files.createDirectories(dir.resolve("skills/there"));
        Files.createDirectory(dir.resolve("outside"));
        SkillProperties properties = new SkillProperties();
        properties.setDir(skills.getParent().toString());
        SkillRegistry registry = new SkillRegistry(properties, null, new PluginService(), null);
        assertTrue(registry.isTakenOnDisk("there"));
        for (String id : List.of("free", "..", ".", "", "../outside", "there/../../outside", dir.resolve("outside").toString())) {
            assertFalse(registry.isTakenOnDisk(id), id);
        }
    }

    @Test
    void anImportNeverTouchesAHiddenFolder() throws Exception {
        aliceCorrectsTheAi(registry(true), true);
        String id;
        try (var files = Files.list(dir)) {
            id = files.findFirst().orElseThrow().getFileName().toString();
        }
        Files.move(dir.resolve(id), dir.resolve("renamed-folder"));
        skill("user-evo-0a1b2c3d", "user-evo-0a1b2c3d", "User Self-Evolved Harness", "old", "");
        Files.writeString(Files.createDirectory(dir.resolve("broken")).resolve("skill.yml"), ": not yaml");
        SkillRegistry server = registry(false);
        SkillProperties properties = new SkillProperties();
        properties.setDir(dir.toString());
        SkillMarkdownPackageService importer = new SkillMarkdownPackageService(properties, server);
        SkillController controller = new SkillController(server, null, mock(UserRepository.class), new AdminAccessService(), null, null);
        controller.setSkillMarkdownPackageService(importer);
        var before = content();
        try (MockedStatic<AuthController> session = mockStatic(AuthController.class)) {
            session.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(ALICE);
            for (String taken : List.of(id, "user-evo-0a1b2c3d", "broken")) {
                String markdown = "---\nname: " + taken + "\ndescription: d\ntriggers: [x]\n---\nText.";
                var parsed = importer.parse(markdown, "SKILL.md", List.of());
                for (boolean overwrite : new boolean[]{false, true}) {
                    assertThrows(IllegalArgumentException.class, () -> importer.importPackage(parsed, overwrite), taken);
                }
                var zip = new java.io.ByteArrayOutputStream();
                try (var out = new java.util.zip.ZipOutputStream(zip)) {
                    out.putNextEntry(new java.util.zip.ZipEntry("SKILL.md"));
                    out.write(markdown.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                var preview = controller.importSkillMdZip(new MockMultipartFile("file", "a.zip", "application/zip", zip.toByteArray()),
                        false, true, "s").getBody();
                assertTrue(preview.toString().contains("alreadyExists=true"), preview.toString());
                assertTrue(preview.toString().contains("canOverwrite=false"), preview.toString());
            }
        }
        assertEquals(before, content(), "every file as before");
    }

    private void skill(String folder, String id, String author, String prompt, String more) throws Exception {
        Path path = Files.createDirectories(dir.resolve(folder));
        Files.writeString(path.resolve("skill.yml"), "id: " + id + "\nname: \"N\"\ndescription: \"d\"\nauthor: \"" + author
                + "\"\ntriggers:\n  - \"t\"\nprompt: prompt.md\nversion: \"1.0.0\"\n" + more);
        Files.writeString(path.resolve("prompt.md"), prompt);
    }

    private java.util.Map<String, String> content() throws Exception {
        var map = new java.util.TreeMap<String, String>();
        try (var files = Files.walk(dir)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) map.put(dir.relativize(file).toString(), Files.readString(file));
        }
        return map;
    }
}
