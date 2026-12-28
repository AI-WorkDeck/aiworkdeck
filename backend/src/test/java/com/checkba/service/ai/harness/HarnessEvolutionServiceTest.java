// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.harness;

import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryFileView;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.service.ai.skill.SkillDefinition;
import com.checkba.service.ai.skill.SkillProperties;
import com.checkba.service.ai.skill.SkillRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HarnessEvolutionServiceTest {

    @TempDir
    Path tempSkillsDir;

    private MemoryDocumentService memoryDocumentService;
    private SkillRegistry skillRegistry;
    private SkillProperties skillProperties;
    private HarnessEvolutionService evolutionService;

    @BeforeEach
    void setUp() {
        memoryDocumentService = mock(MemoryDocumentService.class);
        MemorySpaceView projectSpace = new MemorySpaceView(
                "project:10", "project", "当前项目记忆", true, true, true, null);
        MemorySpaceView userSpace = new MemorySpaceView(
                "user:7", "user", "个人记忆", true, true, true, null);

        when(memoryDocumentService.listSpaces(eq(7L), eq(10L))).thenReturn(List.of(projectSpace, userSpace));
        when(memoryDocumentService.write(eq(7L), anyString(), anyString(), anyString(), anyLong()))
                .thenAnswer(inv -> new MemoryFileView(
                        inv.getArgument(2),
                        "title",
                        inv.getArgument(3),
                        1L,
                        LocalDateTime.now(),
                        true));

        skillProperties = new SkillProperties();
        skillProperties.setDir(tempSkillsDir.toString());
        skillProperties.setBaseTools(List.of("extract_file_text", "list_files", "query_memory"));
        skillRegistry = new SkillRegistry(skillProperties, null, new PluginService(), null);
        org.springframework.test.util.ReflectionTestUtils.setField(skillRegistry, "localMode", true);
        skillRegistry.init();

        evolutionService = new HarnessEvolutionService(memoryDocumentService, skillRegistry, skillProperties);
        org.springframework.test.util.ReflectionTestUtils.setField(evolutionService, "localMode", true);
    }

    @Test
    void rollbackContrastSynthesizesEvolutionRecordAndWritesMemoryTopic() {
        evolutionService.recordRollbackSignal(
                "conv-evo-1",
                7L,
                10L,
                "审查这份股权转让协议",
                "以下是初步审查结论：无重大风险。");

        Optional<HarnessEvolutionService.PendingRollbackSignal> pending =
                evolutionService.consumePendingRollback("conv-evo-1");
        assertTrue(pending.isPresent());

        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-evo-1",
                        7L,
                        10L,
                        "审查这份股权转让协议，注意违约金条款必须结合补充协议二核对，不要直接下无风险结论",
                        pending.get(),
                        List.of(),
                        List.of());

        assertTrue(recordOpt.isPresent());
        HarnessEvolutionService.HarnessEvolutionRecord record = recordOpt.get();
        assertEquals(HarnessEvolutionService.SIGNAL_ROLLBACK_CORRECTION, record.signalType());
        assertEquals(HarnessEvolutionService.CATEGORY_DOMAIN, record.category());
        assertEquals("project", record.scope());
        assertEquals("project:10", record.memorySpaceId());
        assertTrue(record.memoryPath().startsWith("topics/harness-evo-"));
        verify(memoryDocumentService).write(
                eq(7L),
                eq("project:10"),
                eq(record.memoryPath()),
                anyString(),
                eq(0L));
    }

    /** 问题记录 10：点「重新生成」= 原问题原样重发，不是纠偏，不得写进记忆。 */
    @Test
    void regenerateWithSamePromptDoesNotSynthesizeRollbackRule() {
        evolutionService.recordRollbackSignal(
                "conv-regen", 7L, 10L, "审查这份股权转让协议", "以下是初步审查结论：无重大风险。");
        HarnessEvolutionService.PendingRollbackSignal pending =
                evolutionService.consumePendingRollback("conv-regen").orElseThrow();

        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-regen", 7L, 10L, "  审查这份  股权转让协议\n", pending, List.of(), List.of());

        assertTrue(recordOpt.isEmpty());
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    /** 问题记录 10：被回退的那一轮是出错轮，重发只是重试，不是纠偏。 */
    @Test
    void rollbackOfErrorTurnDoesNotSynthesizeRule() {
        evolutionService.recordRollbackSignal(
                "conv-err", 7L, 10L, "审查这份股权转让协议", "已读取文件。\n\n[生成出错，已中断]");

        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-err", 7L, 10L, "审查这份股权转让协议，重点看违约金",
                        evolutionService.consumePendingRollback("conv-err").orElse(null),
                        List.of(), List.of());

        assertTrue(recordOpt.isEmpty());
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    /** 问题记录 10：被回退的那一轮没有任何回答（空回答），同样跳过。 */
    @Test
    void rollbackOfEmptyAnswerDoesNotSynthesizeRule() {
        evolutionService.recordRollbackSignal("conv-empty", 7L, 10L, "审查这份股权转让协议", "  ");

        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-empty", 7L, 10L, "审查这份股权转让协议，重点看违约金",
                        evolutionService.consumePendingRollback("conv-empty").orElse(null),
                        List.of(), List.of());

        assertTrue(recordOpt.isEmpty());
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    /** 问题记录 10：从助手气泡回退时没有原问题可比，不再兜底合成「必须严格遵守」规则。 */
    @Test
    void rollbackWithoutOriginalPromptDoesNotSynthesizeRule() {
        evolutionService.recordRollbackSignal("conv-noprompt", 7L, 10L, "", "以下是初步审查结论：无重大风险。");

        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-noprompt", 7L, 10L, "审查这份股权转让协议",
                        evolutionService.consumePendingRollback("conv-noprompt").orElse(null),
                        List.of(), List.of());

        assertTrue(recordOpt.isEmpty());
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void switchScopeAndPromoteToSkillUpdatesRegistryAndDeletesOnRevert() {
        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-evo-2",
                        7L,
                        10L,
                        "起草保密协议",
                        null,
                        List.of("以后所有「保密协议」的管辖条款一律写北京仲裁委员会，不要写法院诉讼"),
                        List.of());

        assertTrue(recordOpt.isPresent());
        String id = recordOpt.get().id();

        HarnessEvolutionService.HarnessEvolutionRecord switched =
                evolutionService.switchScope(7L, id, "user");
        assertEquals("user", switched.scope());
        assertEquals("user:7", switched.memorySpaceId());

        HarnessEvolutionService.HarnessEvolutionRecord promoted =
                evolutionService.promoteToSkill(
                        7L,
                        id,
                        "保密协议北仲管辖规范",
                        List.of("保密协议", "NDA"),
                        null,
                        "slot_evidence_challenger");
        assertNotNull(promoted.promotedSkillId());
        assertEquals(HarnessEvolutionService.STATUS_PROMOTED_SKILL, promoted.status());

        Optional<SkillDefinition> registeredSkill = skillRegistry.getSkill(promoted.promotedSkillId());
        assertTrue(registeredSkill.isPresent());
        assertEquals(SkillDefinition.VerificationPolicy.SLOT_EVIDENCE_CHALLENGER,
                registeredSkill.get().getVerificationPolicy());

        HarnessEvolutionService.HarnessEvolutionRecord reverted = evolutionService.revertEvolution(7L, id);
        assertEquals(HarnessEvolutionService.STATUS_REVERTED, reverted.status());
        assertTrue(skillRegistry.getSkill(promoted.promotedSkillId()).isEmpty());
    }

    @Test
    void invariantToolAdaptationIsIgnoredAndNeverPollutesMemory() {
        HarnessDiagnosticService.HarnessAdaptation expandFiles = new HarnessDiagnosticService.HarnessAdaptation(
                "ha-expand-files",
                HarnessDiagnosticService.TIER_INVARIANT,
                HarnessDiagnosticService.ACTION_EXPAND_TOOL_CATEGORY,
                "list_files",
                "Harness 自愈：自动展开工具类目 [files]",
                "归因 [INVARIANT / 工具可见性]：当前步骤涉及尚未展开的专项工具类目（files）。",
                "[Harness 运行期自愈] 已为你动态展开工具类目 [files]。",
                List.of("files"),
                null,
                System.currentTimeMillis());

        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-ppt-1",
                        7L,
                        10L,
                        "帮我做一个解释这个案子进展的PPT",
                        null,
                        List.of(),
                        List.of(expandFiles));

        assertTrue(recordOpt.isEmpty(), "底层工具类目展开属于单轮内部自愈，绝不应沉淀为用户记忆或弹窗打扰用户");
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void anchorRecoveryIsIgnoredAndNeverPollutesMemory() {
        HarnessDiagnosticService.HarnessAdaptation anchorRecovery = new HarnessDiagnosticService.HarnessAdaptation(
                "ha-anchor-recovery",
                HarnessDiagnosticService.TIER_INVARIANT,
                HarnessDiagnosticService.ACTION_ANCHOR_PROBE_RECOVERY,
                "doc_replace_at_anchor",
                "Anchor probe recovery",
                "Stale document anchor",
                "Probe the current anchor before retrying",
                List.of(),
                null,
                System.currentTimeMillis());

        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-ppt-1",
                        7L,
                        10L,
                        "在合同第一条插入定义后，把违约金比例替换为 15%",
                        null,
                        List.of(),
                        List.of(anchorRecovery));

        assertTrue(recordOpt.isEmpty(), "Anchor recovery must remain within the turn and never persist as user memory");
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    /** dev-board#2816：自动学到的只留在当前案件，说了「以后所有」也一样，也不自己变成技能。 */
    @Test
    void whatIsLearnedStaysInTheMatterAndNeverBecomesASkillByItself() {
        for (String said : List.of(
                "以后所有「对外担保条款」审查规范一律先核验股东会决议证据，缺失必须标为待核实",
                "这位客户的信用繁体字",
                "排版用小四号")) {
            HarnessEvolutionService.HarnessEvolutionRecord steered = evolutionService.evaluateTurnEvolution(
                    "conv-steer", 7L, 10L, "审查担保条款", null, List.of(said), List.of()).orElseThrow();
            evolutionService.recordRollbackSignal("conv-back", 7L, 10L, "写一封信", "信写好了。");
            HarnessEvolutionService.HarnessEvolutionRecord resent = evolutionService.evaluateTurnEvolution(
                    "conv-back", 7L, 10L, said, evolutionService.consumePendingRollback("conv-back").orElseThrow(),
                    List.of(), List.of()).orElseThrow();
            for (HarnessEvolutionService.HarnessEvolutionRecord record : List.of(steered, resent)) {
                assertEquals("project", record.scope());
                assertEquals("project:10", record.memorySpaceId());
                assertEquals(HarnessEvolutionService.STATUS_APPLIED_MEMORY, record.status());
            }
        }
        verify(memoryDocumentService, never()).write(anyLong(), eq("user:7"), anyString(), anyString(), anyLong());
        assertTrue(skillRegistry.getSkills().stream().noneMatch(s -> s.getId().startsWith("user-evo-")));
    }

    @Test
    void aChatOutsideAMatterLearnsNothing() {
        com.checkba.repository.ProjectRepository projects = mock(com.checkba.repository.ProjectRepository.class);
        com.checkba.model.entity.Project scratch = new com.checkba.model.entity.Project();
        scratch.setProjectType(com.checkba.model.entity.Project.SCRATCH);
        when(projects.findById(10L)).thenReturn(Optional.of(scratch));
        evolutionService.setProjects(projects);
        assertTrue(evolutionService.evaluateTurnEvolution("c", 7L, 10L, "写一封信", null, List.of("用小四号"), List.of()).isEmpty());
        assertTrue(evolutionService.evaluateTurnEvolution("c", 7L, null, "写一封信", null, List.of("用小四号"), List.of()).isEmpty());
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    /** 换范围：新的地方存不进去，原来那条要还在。 */
    @Test
    void aRuleIsNotLostWhenItsNewPlaceCannotBeWritten() {
        String id = evolutionService.evaluateTurnEvolution("c", 7L, 10L, "写一封信", null, List.of("用小四号"), List.of()).orElseThrow().id();
        when(memoryDocumentService.listSpaces(eq(7L), eq(10L))).thenReturn(List.of(
                new MemorySpaceView("project:10", "project", "当前项目记忆", true, true, true, null)));
        assertThrows(IllegalArgumentException.class, () -> evolutionService.switchScope(7L, id, "user"));
        verify(memoryDocumentService, never()).delete(anyLong(), anyString(), anyString(), anyLong());
        assertEquals("project", evolutionService.getEvolution(id).orElseThrow().scope());
    }

    /** 旧版本在案件外学到、存在个人记忆的规则：点「改存本案」不能把它删掉（审查 F2）。 */
    @Test
    void switchingAnOldRuleLearnedOutsideAMatterToTheMatterDoesNotDeleteIt() {
        MemorySpaceView userSpace = new MemorySpaceView("user:7", "user", "个人记忆", true, true, true, null);
        when(memoryDocumentService.listSpaces(eq(7L), org.mockito.ArgumentMatchers.isNull())).thenReturn(List.of(userSpace));
        when(memoryDocumentService.read(eq(7L), eq("user:7"), eq("topics/harness-evo-old.md")))
                .thenReturn(new MemoryFileView("topics/harness-evo-old.md", "title", "# 用小四号", 3L, LocalDateTime.now(), true));
        HarnessEvolutionService.HarnessEvolutionRecord old = new HarnessEvolutionService.HarnessEvolutionRecord(
                "evo-old", "c-old", null, 7L, "ROLLBACK_CORRECTION", "DOMAIN", "user", "用小四号",
                "前", "后", "正文用小四号", "user:7", "topics/harness-evo-old.md", 3L,
                null, null, List.of(), null, null, "APPLIED_MEMORY", "2026-11-01T10:00:00", null);
        @SuppressWarnings("unchecked")
        java.util.Map<String, HarnessEvolutionService.HarnessEvolutionRecord> records =
                (java.util.Map<String, HarnessEvolutionService.HarnessEvolutionRecord>)
                        org.springframework.test.util.ReflectionTestUtils.getField(evolutionService, "evolutions");
        records.put(old.id(), old);

        RuntimeException refused = null;
        try {
            evolutionService.switchScope(7L, "evo-old", "project");
        } catch (IllegalArgumentException e) {
            refused = e;
        }

        verify(memoryDocumentService, never()).delete(anyLong(), anyString(), anyString(), anyLong());
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
        assertNotNull(refused, "the user is told it cannot be moved into a matter");
        HarnessEvolutionService.HarnessEvolutionRecord after = evolutionService.getEvolution("evo-old").orElseThrow();
        assertEquals("user", after.scope());
        assertEquals("user:7", after.memorySpaceId());
    }

    /** 本案存不进去时不改存个人记忆，也不出「已记入」的卡片。 */
    @Test
    void nothingIsLearnedWhenTheMatterCannotBeWritten() {
        when(memoryDocumentService.listSpaces(eq(7L), eq(10L))).thenReturn(List.of(
                new MemorySpaceView("project:10", "project", "当前项目记忆", true, false, true, null),
                new MemorySpaceView("user:7", "user", "个人记忆", true, true, true, null)));
        assertTrue(evolutionService.evaluateTurnEvolution("c", 7L, 10L, "写一封信", null, List.of("用小四号"), List.of()).isEmpty());
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
        assertTrue(evolutionService.listEvolutions(7L, 10L, "c").isEmpty());
    }

    private static HarnessDiagnosticService.HarnessAdaptation domainAdaptation(String action, String skillId, String prescription) {
        return new HarnessDiagnosticService.HarnessAdaptation(
                "ha-" + action, HarnessDiagnosticService.TIER_DOMAIN, action, "slide_move_page",
                "Harness 自愈", "归因 [DOMAIN]", prescription, List.of(), skillId, System.currentTimeMillis());
    }

    /** O11 评测实测：一句带「」的 PPT 指令链式生出 15 个只会互相指路的 user-evo 技能。 */
    @Test
    void mountingAnEvolvedSkillDoesNotBreedAnotherSkill() {
        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-evo-chain", 7L, 10L,
                        "把「风险提示」那页挪到第2页，再把它的标题改成「主要风险」",
                        null, List.of(),
                        List.of(domainAdaptation(HarnessDiagnosticService.ACTION_MOUNT_DOMAIN_SKILL, "user-evo-daaf5a22",
                                "[Harness Domain Mount] Activated domain skill \"风险提示 Workflow\" (user-evo-daaf5a22).")));

        assertTrue(recordOpt.isEmpty(), "挂载自进化技能本身不是新经验");
        verify(memoryDocumentService, never()).write(anyLong(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void selfHealingGuardrailStaysAMemoryRecordAndIsNeverAutoPromoted() {
        Optional<HarnessEvolutionService.HarnessEvolutionRecord> recordOpt =
                evolutionService.evaluateTurnEvolution(
                        "conv-evo-guardrail", 7L, 10L,
                        "以后所有项目都把「风险提示」那页挪到第2页",
                        null, List.of(),
                        List.of(domainAdaptation(HarnessDiagnosticService.ACTION_CLARIFY_WITH_USER, null,
                                "[Harness Domain Guardrail] Stop blind retries and never fabricate unsupported facts.")));

        assertTrue(recordOpt.isPresent(), "自愈记录照常留在记忆里供查阅");
        HarnessEvolutionService.HarnessEvolutionRecord record = recordOpt.get();
        assertTrue(record.promotedSkillId() == null, "Harness 固定处方不能自动注册成按触发词激活的技能");
        assertTrue(skillRegistry.getSkills().stream().noneMatch(s -> s.getId().startsWith("user-evo-")));
    }
}
