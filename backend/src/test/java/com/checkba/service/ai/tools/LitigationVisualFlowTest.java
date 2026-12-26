// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.ai.LitigationVisualService;
import com.checkba.service.ai.context.ProjectContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 出图流程的确定性守卫。
 *
 * <p>守的是真机上出过的三件事（AGENT 模式，面板拼的 kickoff prompt）：
 * <ol>
 *   <li>模型把语义地图 write_file 存进项目、之后 read_file 读回来报"文件不存在"；</li>
 *   <li>同一轮里 litigation_checkpoint 被连调三次；</li>
 *   <li>用户确认后只更新了地图、忘了调 litigation_render（另一轮又连渲染两次）。</li>
 * </ol>
 *
 * <p>根因是 skill 按轮生效：用户那句"确认"里没有触发词，SkillRouter 当轮不再注入
 * 诉讼可视化的 prompt，指引恰好在最关键的一步消失。修法是把"下一步做什么"写进
 * <b>工具返回文本</b>——工具结果留在对话历史里，不随 skill 失活而消失。
 * 这些字符串因此是契约，不是文案，所以在这里钉住。
 */
class LitigationVisualFlowTest {

    private static LitigationVisualTools tools;
    private static LitigationVisualService svc;

    private static final String MAP = """
            {"layout":"numbered_point_timeline","title_text":"测试时间轴",
             "events":[{"label":"甲乙签订借款合同"},{"label":"乙未按期还款"}]}
            """;

    @BeforeAll
    static void setUp() {
        svc = new LitigationVisualService();
        ReflectionTestUtils.setField(svc, "configuredDir", "");
        ReflectionTestUtils.setField(svc, "configuredPython", "");
        ReflectionTestUtils.setField(svc, "configuredGraphvizDir", "");
        // 只测 checkpoint 那一段：它除了 litviz 不碰任何协作方，其余依赖留空即可。
        tools = new LitigationVisualTools(svc, null, null, null, null, null);
    }

    @AfterEach
    void clearContext() {
        ProjectContextHolder.clear();
    }

    private static void requireRuntime() {
        assumeTrue(svc.unavailableReason() == null, "跳过：" + svc.unavailableReason());
    }

    @Test
    @DisplayName("三问后面挂着确定性的下一步：内联传参、不许 write_file/read_file、确认后必须 render")
    void checkpointCarriesNextSteps() {
        requireRuntime();
        ProjectContextHolder.setConversationId("conv-flow-1");

        String out = tools.litigation_checkpoint(MAP, null);

        assertFalse(out.startsWith("错误"), out);
        assertTrue(out.contains("不要发给用户"), "指引块必须明确标注不转述——否则模型会把它原样发出去");
        assertTrue(out.contains("write_file") && out.contains("read_file"),
                "必须明确禁止把语义地图落成项目文件（真机上就是这么走岔的）");
        assertTrue(out.contains("litigation_render"), "确认后要调哪个工具必须写死在这里");
    }

    @Test
    @DisplayName("同一轮重复调 checkpoint 不重新生成问题，并明说停下等回复")
    void checkpointIsIdempotentWithinATurn() {
        requireRuntime();
        ProjectContextHolder.setConversationId("conv-flow-2");

        String first = tools.litigation_checkpoint(MAP, null);
        String second = tools.litigation_checkpoint(MAP, null);
        String third = tools.litigation_checkpoint(MAP, null);

        String questions = first.substring(0, first.indexOf("──────────"));
        assertTrue(second.startsWith(questions), "重复调用必须返回同一份三问，不是新问一遍");
        assertTrue(second.contains("重复调用第 2 次"), second);
        assertTrue(third.contains("重复调用第 3 次"), third);
        assertTrue(second.contains("停止调用 litigation_checkpoint"), second);
    }

    @Test
    @DisplayName("换一份地图就是新的一轮确认，不会被上一轮的幂等挡住")
    void differentMapStartsANewCheckpoint() {
        requireRuntime();
        ProjectContextHolder.setConversationId("conv-flow-3");

        tools.litigation_checkpoint(MAP, null);
        String other = tools.litigation_checkpoint(
                MAP.replace("乙未按期还款", "乙于2023年5月左右部分还款"), null);

        assertFalse(other.contains("重复调用"), "地图变了就是重新问，不能当成重复调用短路掉");
    }

    @Test
    @DisplayName("产物身份标记必须唯一——撞号会让「打开 .drawio」取到同一张图的 .svg")
    void artifactMarkersAreUnique() {
        // 一次出图的四五个文件在同一个循环里登记，只用毫秒时间戳是撞得上的；
        // 后端下载按 wpsFileId 查不到唯一记录时取 findFirst()，撞号即取错文件。
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 500; i++) {
            assertTrue(seen.add(LitigationVisualTools.newMarker(
                    LitigationVisualTools.MARKER_ARTIFACT, 7L)), "第 " + i + " 个标记撞号了");
        }
        assertTrue(seen.iterator().next().startsWith(LitigationVisualTools.MARKER_ARTIFACT));
    }

    @Test
    @DisplayName("语义地图写坏时给人话，不是 Python traceback")
    void malformedMapGetsAHumanMessage() {
        String out = tools.litigation_checkpoint("{ not json", null);
        assertTrue(out.startsWith("语义地图不是合法 JSON"), out);
    }

    @Test
    @DisplayName("拿不到 conversationId 时退回无状态，不抛异常")
    void worksWithoutConversationId() {
        requireRuntime();
        String out = tools.litigation_checkpoint(MAP, null);
        assertFalse(out.startsWith("错误"), out);
        assertTrue(out.contains("litigation_render"));
    }

    @Test
    @DisplayName("三问本身仍由脚本生成，包装层一个字不改")
    void questionsComeFromTheEngineVerbatim() throws Exception {
        requireRuntime();
        ProjectContextHolder.setConversationId("conv-flow-4");

        java.nio.file.Path tmp = Files.createTempFile("litviz-flow-", ".json");
        Files.writeString(tmp, MAP, StandardCharsets.UTF_8);
        try {
            LitigationVisualService.Result r = svc.checkpoint(tmp, null);
            assumeTrue(r.ok(), "引擎不可用");
            String engine = r.raw().getStr("questions", "");
            // 唯一的改写：第④问的「不回 =」换成本产品真正的默认格式（dev-board#2122），其余一字不改
            assertTrue(tools.litigation_checkpoint(MAP, null)
                            .startsWith(LitigationVisualTools.withDeliveredDefaultFormats(engine)),
                    "三问必须是脚本原样返回的那一份（只改默认格式那一句）");
            assertEquals(engine.length() - "1,3（SVG + PPTX）".length() + "1,2,5（SVG + PNG + drawio）".length(),
                    LitigationVisualTools.withDeliveredDefaultFormats(engine).length(), "只改那一句，不动别处");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    @DisplayName("产出统一收进根目录下的「诉讼可视化」父文件夹：没有就建、任一语言的同名都复用、明确指定子文件夹照旧（dev-board#1713）")
    void outputsGoIntoSharedLitigationFolder() {
        com.checkba.service.ProjectFileService files = org.mockito.Mockito.mock(com.checkba.service.ProjectFileService.class);
        com.checkba.repository.ProjectFileRepository repo =
                org.mockito.Mockito.mock(com.checkba.repository.ProjectFileRepository.class);
        LitigationVisualTools t = new LitigationVisualTools(svc, null, files, repo, null, null);
        org.mockito.Mockito.when(files.resolveParentId(7L, null)).thenReturn(null);
        org.mockito.Mockito.when(files.resolveParentId(7L, 0L)).thenReturn(null);
        org.mockito.Mockito.when(files.resolveParentId(7L, 55L)).thenReturn(55L);

        // 没有：按当前语言建一个（测试环境未注册语言服务 → 中文）
        com.checkba.model.entity.ProjectFile created = new com.checkba.model.entity.ProjectFile();
        created.setId(300L);
        org.mockito.Mockito.when(files.createFolder(org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("诉讼可视化"),
                org.mockito.ArgumentMatchers.anyLong())).thenReturn(created);
        org.mockito.Mockito.when(repo.findByProjectIdAndParentIdOrderBySortOrderAsc(7L, null)).thenReturn(java.util.List.of());
        org.junit.jupiter.api.Assertions.assertEquals(300L, t.outputParentId(7L, null));
        org.junit.jupiter.api.Assertions.assertEquals(300L, t.outputParentId(7L, 0L), "根目录写成 0 也算根");

        // 已有（哪怕是切换语言前建的英文名）：复用，不再建第二个
        com.checkba.model.entity.ProjectFile material = new com.checkba.model.entity.ProjectFile();
        material.setId(1L);
        material.setName("合同.docx");
        material.setIsFolder(false);
        com.checkba.model.entity.ProjectFile existing = new com.checkba.model.entity.ProjectFile();
        existing.setId(400L);
        existing.setName("Litigation Visualization");
        existing.setIsFolder(true);
        org.mockito.Mockito.when(repo.findByProjectIdAndParentIdOrderBySortOrderAsc(7L, null))
                .thenReturn(java.util.List.of(material, existing));
        org.junit.jupiter.api.Assertions.assertEquals(400L, t.outputParentId(7L, null));
        org.mockito.Mockito.verify(files, org.mockito.Mockito.times(2)).createFolder(
                org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong());

        // 明确指定的子文件夹照旧尊重
        org.junit.jupiter.api.Assertions.assertEquals(55L, t.outputParentId(7L, 55L));
        org.junit.jupiter.api.Assertions.assertEquals(20, LitigationVisualTools.OUTPUT_ROOT_NAMES.size(), "20 个语种齐全");
    }

    private static com.checkba.model.entity.ProjectFile pf(long id, String name, boolean folder) {
        com.checkba.model.entity.ProjectFile f = new com.checkba.model.entity.ProjectFile();
        f.setId(id);
        f.setName(name);
        f.setIsFolder(folder);
        return f;
    }

    @Test
    @DisplayName("同名图重出一版：旧文件夹里已有同名产物时另起「名称 (2)」「(3)」，不覆盖律师改过的旧图，也不再整次「产物未能写入项目」（KW r5b Windows 实测）")
    void reRenderWithTheSameNameGoesToANewFolder() {
        com.checkba.service.ProjectFileService files = org.mockito.Mockito.mock(com.checkba.service.ProjectFileService.class);
        com.checkba.repository.ProjectFileRepository repo =
                org.mockito.Mockito.mock(com.checkba.repository.ProjectFileRepository.class);
        LitigationVisualTools t = new LitigationVisualTools(svc, null, files, repo, null, null);
        org.mockito.Mockito.when(files.resolveParentId(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(a -> a.getArgument(1));
        // 「流程图」已存在且装着上一版；「流程图 (2)」也已存在且装着上一版；「流程图 (3)」是新的
        org.mockito.Mockito.when(files.createFolder(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq(300L),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(a -> {
                    String name = a.getArgument(2);
                    if (name.equals("流程图") || name.equals("流程图 (2)")) throw new IllegalArgumentException("该文件夹已存在同名文件夹");
                    return pf(503L, name, true);
                });
        org.mockito.Mockito.when(repo.findByProjectIdAndParentIdOrderBySortOrderAsc(7L, 300L))
                .thenReturn(java.util.List.of(pf(501L, "流程图", true), pf(502L, "流程图 (2)", true)));
        org.mockito.Mockito.when(repo.findByProjectIdAndParentIdOrderBySortOrderAsc(7L, 501L))
                .thenReturn(java.util.List.of(pf(1L, "流程图.svg", false), pf(2L, "流程图.drawio", false)));
        org.mockito.Mockito.when(repo.findByProjectIdAndParentIdOrderBySortOrderAsc(7L, 502L))
                .thenReturn(java.util.List.of(pf(3L, "流程图.png", false)));

        com.checkba.model.entity.ProjectFile out = t.diagramFolder(7L, 300L, "流程图",
                java.util.List.of("流程图.svg", "流程图.drawio", "流程图.png", "流程图.map.json"));
        org.junit.jupiter.api.Assertions.assertEquals("流程图 (3)", out.getName());

        // 旧文件夹里没有同名产物（比如上一版只剩一个律师自己的备注文件）：照旧复用
        org.mockito.Mockito.when(repo.findByProjectIdAndParentIdOrderBySortOrderAsc(7L, 501L))
                .thenReturn(java.util.List.of(pf(4L, "律师备注.docx", false)));
        com.checkba.model.entity.ProjectFile reused = t.diagramFolder(7L, 300L, "流程图",
                java.util.List.of("流程图.svg", "流程图.drawio"));
        org.junit.jupiter.api.Assertions.assertEquals(501L, reused.getId());
    }

    @Test
    @DisplayName("文件夹或里面的产物名字只被旧内容占着（回收站里的，或磁盘上没登记的）：整套换到「名称 (2)」")
    void aFolderOrArtifactHeldByOldContentIsNotReused() {
        com.checkba.service.ProjectFileService files = org.mockito.Mockito.mock(com.checkba.service.ProjectFileService.class);
        com.checkba.repository.ProjectFileRepository repo =
                org.mockito.Mockito.mock(com.checkba.repository.ProjectFileRepository.class);
        LitigationVisualTools t = new LitigationVisualTools(svc, null, files, repo, null, null);
        org.mockito.Mockito.when(files.resolveParentId(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(a -> a.getArgument(1));
        org.mockito.Mockito.when(files.createFolder(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq(300L),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(a -> pf("流程图".equals(a.getArgument(2)) ? 501L : 502L, a.getArgument(2), true));
        java.util.List<String> names = java.util.List.of("流程图.svg", "流程图.drawio");

        // 产物在回收站里：文件夹仍在用，里面的旧图不能被这一版写掉
        org.mockito.Mockito.when(files.isNameTaken(7L, 501L, "流程图.svg")).thenReturn(true);
        org.junit.jupiter.api.Assertions.assertEquals("流程图 (2)", t.diagramFolder(7L, 300L, "流程图", names).getName());

        // 整个文件夹在回收站里
        org.mockito.Mockito.when(files.isNameTaken(7L, 501L, "流程图.svg")).thenReturn(false);
        org.mockito.Mockito.when(files.isNameTaken(7L, 300L, "流程图")).thenReturn(true);
        org.junit.jupiter.api.Assertions.assertEquals("流程图 (2)", t.diagramFolder(7L, 300L, "流程图", names).getName());
    }

    @Test
    @DisplayName("格式问的「不回 =」等于不传 formats 时真正交付的格式（dev-board#2122）")
    void statedDefaultFormatsAreWhatIsDelivered() {
        requireRuntime();
        ProjectContextHolder.setConversationId("conv-flow-formats");

        String out = tools.litigation_checkpoint(MAP, null);
        // 卡上的编号顺序就是上游 FORMAT_MENU：对着真脚本的输出核，上游改了菜单这里会红
        java.util.regex.Matcher menu = java.util.regex.Pattern
                .compile("(?m)^\\s+([1-9])\\u3000(\\S+)\\u3000").matcher(out.substring(out.indexOf("④")));
        List<String> menuKeys = new java.util.ArrayList<>();
        while (menu.find()) menuKeys.add(menu.group(2).toLowerCase(java.util.Locale.ROOT));
        assertEquals(LitigationVisualTools.FORMAT_MENU_KEYS, menuKeys, out);

        java.util.regex.Matcher stated = java.util.regex.Pattern.compile("不回 = ([0-9,]+)（[^）]*）[^\\n]*全部").matcher(out);
        assertTrue(stated.find(), out);
        List<String> statedKeys = new java.util.ArrayList<>();
        for (String n : stated.group(1).split(",")) statedKeys.add(menuKeys.get(Integer.parseInt(n) - 1));
        assertEquals(List.of(LitigationVisualTools.DEFAULT_FORMATS.split(",")), statedKeys, out);
        assertTrue(out.contains("不回 = 1,2,5（SVG + PNG + drawio）"), out);
        assertFalse(out.contains("SVG + PPTX"), out);
    }
}
