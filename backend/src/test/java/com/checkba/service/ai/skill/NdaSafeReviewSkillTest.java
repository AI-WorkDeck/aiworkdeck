// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.skill;

import com.checkba.service.ai.PluginService;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨境保密协议与 SAFE 审查 skill（backend/skills/nda-safe-review/，bounty issue #1936）的守卫。
 *
 * <p>盯三件事：skill 注册得动且元数据双语齐全、触发词只认 NDA/SAFE 且赢过通用合同审查、
 * 两份合成 .docx fixture 真的埋了约定的五项缺陷（fixture 被生成脚本悄悄改坏时这里会红，
 * 而不是让 skill 对着一份「干净」文档空转）。
 */
class NdaSafeReviewSkillTest {

    /** 测试运行时 cwd 是 backend/，内置 skill 就在它下面的 skills/。 */
    private static final Path SKILLS_DIR = Path.of("skills");
    private static final Path FIXTURES_DIR = SKILLS_DIR.resolve("nda-safe-review").resolve("fixtures");

    private static SkillRegistry registry;

    @BeforeAll
    static void setUp() {
        SkillProperties props = new SkillProperties();
        props.setDir(SKILLS_DIR.toString());
        registry = new SkillRegistry(props, null, new PluginService(), null);
        registry.init();
    }

    @Test
    @DisplayName("skill 注册成功：双语元数据、restrict 策略、非内置工作流")
    void skillRegistersWithBilingualMetadata() {
        SkillDefinition skill = registry.getSkill("nda-safe-review")
                .orElseThrow(() -> new AssertionError("nda-safe-review 未注册"));

        assertEquals("nda-safe-review", skill.getId());
        assertEquals("合同审查起草", skill.getCategory());
        assertEquals(SkillDefinition.ToolPolicy.RESTRICT, skill.getToolPolicy());
        assertFalse(skill.isBuiltinWorkflow(),
                "只有 contract-review 等五个高频工作流才是 builtin_workflow（见 BuiltinSkillsTest 懒人模式用例）");

        // 英文版可用：跨境文件本身就是 EN/ZH，英文模式下不能被语言过滤藏起来
        assertTrue(skill.getLanguages().contains("zh-CN"));
        assertTrue(skill.getLanguages().contains("en-US"));
        assertFalse(skill.getNameEn() == null || skill.getNameEn().isBlank());
        assertFalse(skill.getTriggersEn().isEmpty(), "英文触发词缺失会让英文输入永远命不中");
        assertFalse(skill.getOutputEn() == null || skill.getOutputEn().isBlank());
        assertFalse(skill.getPromptTemplateEn() == null || skill.getPromptTemplateEn().isBlank(),
                "prompt.en.md 应被加载，英文模式注入时优先用它");
    }

    @Test
    @DisplayName("触发词只认 NDA/SAFE：中文与英文输入都命中本 skill，不命中通用合同审查")
    void triggersMatchOnlyThisSkill() {
        SkillRouter router = new SkillRouter(registry, new SkillProperties(),
                org.mockito.Mockito.mock(com.checkba.service.telemetry.TelemetryService.class), null);

        assertEquals("nda-safe-review",
                router.match("请做NDA审查").orElseThrow().getId(),
                "「NDA审查」只应命中本 skill（contract-review 没有 NDA 触发词）");
        assertEquals("nda-safe-review",
                router.match("请帮我审查这份SAFE").orElseThrow().getId(),
                "「审查这份SAFE」的最长命中词（审查这份SAFE）比 contract-review 的「审查这份」更长，应赢");

        // 英文模式：触发词走 triggers_en
        com.checkba.service.AppLanguageService en =
                org.mockito.Mockito.mock(com.checkba.service.AppLanguageService.class);
        org.mockito.Mockito.when(en.language()).thenReturn(com.checkba.service.AppLanguageService.EN_US);
        org.mockito.Mockito.when(en.isEnglish()).thenReturn(true);
        SkillProperties props = new SkillProperties();
        props.setDir(SKILLS_DIR.toString());
        SkillRegistry enRegistry = new SkillRegistry(props, null, new PluginService(), en);
        enRegistry.init();
        SkillRouter enRouter = new SkillRouter(enRegistry, props,
                org.mockito.Mockito.mock(com.checkba.service.telemetry.TelemetryService.class), en);
        assertEquals("nda-safe-review",
                enRouter.match("Please do a SAFE review").orElseThrow().getId(),
                "英文「SAFE review」只应命中本 skill");
    }

    @Test
    @DisplayName("prompt 双语覆盖五项清单；落改口径写清 doc_replace_at_anchor 与 MCP 侧 propose_revision")
    void promptsCoverAllFiveChecklistAreas() {
        SkillDefinition skill = registry.getSkill("nda-safe-review").orElseThrow();
        String zh = skill.getPromptTemplate();
        String en = skill.getPromptTemplateEn();

        for (String must : new String[]{"准据法与争议解决地", "Residuals", "MFN", "按比例认购",
                "知识产权与保密例外", "清算优先权"}) {
            assertTrue(zh.contains(must), "中文 prompt 缺清单项: " + must);
        }
        for (String must : new String[]{"Governing law vs venue", "Residual", "MFN", "pro-rata",
                "carve-out", "liquidation preference"}) {
            assertTrue(en.contains(must), "英文 prompt 缺清单项: " + must);
        }
        // 落改：站内会话走 doc_replace_at_anchor；MCP 侧走 propose_revision（不是本轮 @Tool，
        // 所以只能出现在 prompt 里，不能进 allowed_tools——见下一条断言）
        assertTrue(zh.contains("doc_replace_at_anchor"), "中文 prompt 应交代站内落改原语");
        assertTrue(zh.contains("propose_revision"), "中文 prompt 应交代 MCP 侧落改口径");
        assertTrue(en.contains("doc_replace_at_anchor"), "英文 prompt 应交代站内落改原语");
        assertTrue(en.contains("propose_revision"), "英文 prompt 应交代 MCP 侧落改口径");

        assertTrue(skill.getAllowedTools().contains("doc_replace_at_anchor"));
        assertFalse(skill.getAllowedTools().contains("propose_revision"),
                "propose_revision 是 MCP 服务端工具，不是本轮 @Tool——进白名单会让 "
                        + "BuiltinSkillsTest.allowedToolsAreRealToolNames 变红");
    }

    @Test
    @DisplayName("restrict 的 skill 必须带编辑面：doc_* 与 office_* 两族都要列（dev-board#818）")
    void restrictingSkillCarriesTheEditingSurface() {
        SkillDefinition skill = registry.getSkill("nda-safe-review").orElseThrow();
        for (String tool : new String[]{"doc_get_document_text", "doc_get_outline", "doc_find_text",
                "doc_insert_at_cursor", "doc_insert_under_heading", "doc_find_replace",
                "doc_replace_selection", "doc_undo"}) {
            assertTrue(skill.getAllowedTools().contains(tool), "allowed_tools 缺 " + tool);
        }
        for (String tool : new String[]{"office_get_text", "office_search",
                "office_insert_text", "office_replace_text"}) {
            assertTrue(skill.getAllowedTools().contains(tool), "allowed_tools 缺 " + tool);
        }
    }

    @Test
    @DisplayName("NDA fixture 埋了五处缺陷：Residuals 越权、IP 归属越权、1 年存续期、例外缺失、法域错配")
    void ndaFixtureContainsPlantedDefects() throws Exception {
        String text = readFixtureText("mutual-nda-synthetic.docx");

        assertTrue(text.contains("for any purpose, including to compete"),
                "§3 Residuals 越权措辞缺失");
        assertTrue(text.contains("whether or not using Confidential Information"),
                "§6 IP 归属越权措辞缺失");
        assertTrue(text.contains("one (1) year after"),
                "§5 一年存续期措辞缺失");
        assertTrue(text.contains("State of Delaware") && text.contains("State of California"),
                "§8/§9 法域错配（Delaware 准据法 + California 管辖）缺失");
        assertFalse(text.contains("independently developed"),
                "§2 不应出现独立开发例外——例外缺失本身就是缺陷，出现即 fixture 被改坏");
        assertFalse(text.contains("already public"),
                "§2 不应出现已公开例外——同上");
    }

    @Test
    @DisplayName("SAFE fixture 埋了五处缺陷：估值上限打架、MFN 无上限、2x 参与型优先权、按比例越权、法域错配")
    void safeFixtureContainsPlantedDefects() throws Exception {
        String text = readFixtureText("post-money-safe-synthetic.docx");

        assertTrue(text.contains("$8,000,000") && text.contains("$10,000,000"),
                "序文与 §1 的估值上限数字打架缺失");
        assertTrue(text.contains("without cap and without notice"),
                "§3 MFN 无上限措辞缺失");
        assertTrue(text.contains("2.0x participating liquidation preference"),
                "§4 2x 参与型清算优先权措辞缺失");
        assertTrue(text.contains("up to 50%")
                        && text.contains("regardless of the Investor's ownership percentage"),
                "§6 side letter 按比例越权措辞缺失");
        assertTrue(text.contains("State of Delaware") && text.contains("Singapore"),
                "§7/§8 法域错配（Delaware 准据法 + 新加坡 SIAC 仲裁）缺失");
    }

    private static String readFixtureText(String fileName) throws Exception {
        Path fixture = FIXTURES_DIR.resolve(fileName);
        assertTrue(Files.isRegularFile(fixture), "fixture 缺失: " + fixture);
        try (InputStream in = Files.newInputStream(fixture);
             XWPFDocument doc = new XWPFDocument(in)) {
            String text = doc.getParagraphs().stream()
                    .map(XWPFParagraph::getText)
                    .collect(Collectors.joining("\n"));
            assertFalse(text.isBlank(), "fixture 为空: " + fileName);
            return text;
        }
    }
}
