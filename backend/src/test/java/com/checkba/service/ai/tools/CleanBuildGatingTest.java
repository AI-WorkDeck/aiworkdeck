// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.ai.EditorBridgeService;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.AiDocxExportService;
import com.checkba.service.ai.PdfEditService;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.ocr.OcrRoutingService;
import com.checkba.service.pack.BuildProfile;
import com.checkba.service.pack.NativePackService;
import com.checkba.service.pack.OptionalComponents;
import com.checkba.service.pack.PackProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Clean Enterprise Build (dev-board#1941): with {@code AWD_BUILD_PROFILE=clean} the third-party AGPL/GPL
 * sidecars (pptx-service, kokoro-service) are not offered, not downloadable and not started, and the
 * features that lived in them say "not included in this edition" instead of prompting a download or
 * failing with a connection error.
 */
class CleanBuildGatingTest {

    @BeforeEach
    void cleanProfile() {
        System.setProperty(BuildProfile.PROPERTY, "clean");
        com.checkba.service.ai.context.ProjectContextHolder.setProjectId("3");
    }

    @AfterEach
    void standardProfile() {
        System.clearProperty(BuildProfile.PROPERTY);
        com.checkba.service.ai.context.ProjectContextHolder.clear();
    }

    @Test
    @DisplayName("the clean profile excludes exactly what legal/licence-policy.json says the licence gate leaves out")
    void excludedServicesMatchTheLicencePolicy() throws Exception {
        JsonNode policy = new ObjectMapper().readTree(Files.readString(Path.of("..", "legal", "licence-policy.json")));
        Set<String> inPolicy = new HashSet<>();
        policy.at("/profiles/clean/excludeServices").forEach(n -> inPolicy.add(n.asText()));
        Set<String> inCode = new HashSet<>();
        for (OptionalComponents.Entry e : OptionalComponents.ALL) if (BuildProfile.excludes(e.service())) inCode.add(e.service());
        assertEquals(inPolicy, inCode);
        assertFalse(inCode.isEmpty());
    }

    @Test
    @DisplayName("#1941 (a): the excluded packs and plugins are exactly the ones legal/licence-policy.json lists")
    void excludedPacksAndPluginsMatchTheLicencePolicy() throws Exception {
        JsonNode policy = new ObjectMapper().readTree(Files.readString(Path.of("..", "legal", "licence-policy.json")));
        Set<String> packs = new HashSet<>(), plugins = new HashSet<>();
        policy.at("/profiles/clean/excludePacks").forEach(n -> packs.add(n.asText()));
        policy.at("/profiles/clean/excludePlugins").forEach(n -> plugins.add(n.asText()));
        assertEquals(packs, BuildProfile.CLEAN_EXCLUDED_PACKS);
        assertEquals(plugins, BuildProfile.CLEAN_EXCLUDED_PLUGINS);
    }

    @Test
    @DisplayName("#1941 (a): clean leaves out litigation visualization and the DPIA plugin; standard keeps them")
    void litigationVisualAndDpiaAreNotIncluded(@org.junit.jupiter.api.io.TempDir Path bundled) throws Exception {
        assertTrue(OptionalComponents.isExcludedPack("litigation-visual"));
        assertFalse(org.mockito.Mockito.mock(LitigationVisualTools.class, org.mockito.Mockito.CALLS_REAL_METHODS).isAvailable());
        assertFalse(org.mockito.Mockito.mock(LitigationTimelineTools.class, org.mockito.Mockito.CALLS_REAL_METHODS).isAvailable());
        for (String id : List.of("search", "litigation-visual")) {
            Files.createDirectories(bundled.resolve(id));
            Files.writeString(bundled.resolve(id).resolve("manifest.json"), "{\"id\":\"" + id + "\",\"version\":\"1.0.0\"}");
        }
        var installer = new com.checkba.service.ai.PluginBundledInstaller(
                org.mockito.Mockito.mock(com.checkba.service.SystemSettingService.class), bundled.toString(), bundled.resolve("out").toString());
        assertEquals(List.of("search"), installer.available().stream().map(m -> m.get("id")).toList());
        var market = org.mockito.Mockito.mock(com.checkba.service.ai.PluginMarketService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        for (String id : List.of("litigation-visual", "dpia-workbench")) {
            var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> market.install(id));
            assertTrue(e.getMessage().contains("Clean Enterprise Build") || e.getMessage().contains("企业洁净版"), e.getMessage());
        }

        System.clearProperty(BuildProfile.PROPERTY);
        if (System.getenv(BuildProfile.ENV) != null) return;
        assertFalse(OptionalComponents.isExcludedPack("litigation-visual"));
        assertTrue(org.mockito.Mockito.mock(LitigationVisualTools.class, org.mockito.Mockito.CALLS_REAL_METHODS).isAvailable());
        assertEquals(List.of("litigation-visual", "search"), installer.available().stream().map(m -> m.get("id")).toList());
    }

    @Test
    @DisplayName("standard profile by default; the switch reads the system property and is case-insensitive")
    void profileSwitch() {
        assertTrue(BuildProfile.isClean());
        System.setProperty(BuildProfile.PROPERTY, " CLEAN ");
        assertTrue(BuildProfile.isClean());
        System.clearProperty(BuildProfile.PROPERTY);
        if (System.getenv(BuildProfile.ENV) == null) {
            assertEquals("standard", BuildProfile.name());
            assertFalse(OptionalComponents.byService("pptx-service").excluded());
            assertEquals(4, OptionalComponents.available().size());
        }
    }

    @Test
    @DisplayName("component registry keeps mineru and asr, drops pptx and kokoro")
    void registryAndEndpointViews() {
        assertEquals(List.of("mineru-runtime", "asr-runtime"),
                OptionalComponents.available().stream().map(OptionalComponents.Entry::packId).toList());
        assertEquals(List.of("pptx-runtime", "kokoro-runtime"),
                OptionalComponents.excludedInThisBuild().stream().map(OptionalComponents.Entry::packId).toList());
        assertTrue(OptionalComponents.isExcludedPack("pptx-runtime"));
        assertFalse(OptionalComponents.isExcludedPack("mineru-runtime"));
    }

    @Test
    @DisplayName("no install, auto-install route or upgrade of an excluded pack")
    void excludedPacksCannotBeInstalled() {
        NativePackService svc = new NativePackService(new PackProperties(), "", "0.92.0");
        var e1 = assertThrows(IllegalStateException.class, () -> svc.install("pptx-runtime"));
        assertTrue(e1.getMessage().contains("not included") || e1.getMessage().contains("不包含"), e1.getMessage());
        assertThrows(IllegalStateException.class, () -> svc.installAsync("kokoro-runtime"));
        assertTrue(svc.upgradeIfNewer("pptx-runtime").isEmpty());
        assertTrue(svc.startUpgrade("kokoro-runtime").isEmpty());
        // an included pack is not refused by this guard (it fails later for other reasons, here: distribution disabled or no network)
        var other = assertThrows(RuntimeException.class, () -> svc.install("mineru-runtime"));
        assertFalse(other.getMessage() != null && other.getMessage().contains("not included in this edition"), other.getMessage());
    }

    private static PptxTools pptxTools(PptxServiceClient client, EditorBridgeService bridge, NativePackService packs) {
        return new PptxTools(client, null, null, bridge, null, null, null, null, null, null, packs);
    }

    @Test
    @DisplayName("pptx_check_service says 'not included in this edition': no download prompt, no 'retry later'")
    void pptxToolsExplainInsteadOfPrompting() {
        PptxServiceClient client = mock(PptxServiceClient.class);
        NativePackService packs = mock(NativePackService.class);
        EditorBridgeService bridge = mock(EditorBridgeService.class);

        String out = pptxTools(client, bridge, packs).pptx_check_service();

        verify(bridge, never()).sendComponentRequiredAction(anyString(), anyString(), any(), anyLong(), anyList(), anyString());
        verify(packs, never()).knownSizes(anyString());
        assertTrue(out.contains("不包含在本版本"), out);
        assertTrue(out.contains("不要重试"), out);
        assertFalse(out.contains("稍后重试") || out.contains("确认下载"), out);
    }

    @Test
    @DisplayName("pptx_generate and pptx_export_editable stop at the same notice and never call the service")
    void pptxGenerateStopsEarly() {
        PptxServiceClient client = mock(PptxServiceClient.class);
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        PptxTools tools = pptxTools(client, bridge, mock(NativePackService.class));

        String exported = tools.pptx_export_editable("proj-1", "报告", null);

        assertTrue(exported.contains("不包含在本版本"), exported);
        verify(bridge, never()).sendComponentRequiredAction(anyString(), anyString(), any(), anyLong(), anyList(), anyString());
        verify(client, never()).startExportEditable(anyString(), any(), any());
        verify(client, never()).createProject(anyString());
    }

    private static ProjectFile pdfFile(Path onDisk) {
        ProjectFile f = new ProjectFile();
        f.setId(7L);
        f.setProjectId(3L);
        f.setName("scan.pdf");
        f.setFilePath(onDisk.toString());
        return f;
    }

    private record PdfFixture(PdfTools tools, EditorBridgeService bridge, AiDocxExportService docx,
                              OcrRoutingService routing, PptxServiceClient client, NativePackService packs,
                              com.checkba.service.pack.ModelPresence models) {}

    private static PdfFixture pdfFixture(Path tmp, boolean scanned) throws Exception {
        Path onDisk = Files.writeString(tmp.resolve("a.pdf"), "%PDF-1.7");
        PdfEditService pdf = mock(PdfEditService.class);
        when(pdf.extractMarkdown(onDisk)).thenReturn(new PdfEditService.ExtractedText(scanned ? "" : "# 正文", scanned));
        ProjectFileService files = mock(ProjectFileService.class);
        when(files.getFile(7L)).thenReturn(pdfFile(onDisk));
        com.checkba.storage.ProjectStorageResolver storage = mock(com.checkba.storage.ProjectStorageResolver.class);
        when(storage.resolve(onDisk.toString())).thenReturn(onDisk);
        when(storage.projectRoot(3L)).thenReturn(tmp);
        PptxServiceClient client = mock(PptxServiceClient.class);
        AiDocxExportService docxExport = mock(AiDocxExportService.class);
        ProjectFile docx = new ProjectFile();
        docx.setId(9L);
        docx.setName("a.docx");
        when(docxExport.exportMarkdownToDocx(eq(3L), isNull(), anyLong(), anyString(), eq("# 正文"))).thenReturn(docx);
        OcrRoutingService routing = mock(OcrRoutingService.class);
        when(routing.route(any(), any())).thenReturn(OcrRoutingService.Route.LOCAL);
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        NativePackService packs = mock(NativePackService.class);
        com.checkba.service.pack.ModelPresence models = mock(com.checkba.service.pack.ModelPresence.class);
        PdfTools tools = new PdfTools(pdf, files, null, bridge, docxExport, client, storage, packs,
                models, routing, mock(com.checkba.service.ocr.PdfCloudOcrService.class));
        return new PdfFixture(tools, bridge, docxExport, routing, client, packs, models);
    }

    @Test
    @DisplayName("text PDF to Word: layout conversion is not included; structural conversion is offered, with consent")
    void pdfToWordTextPdf(@TempDir Path tmp) throws Exception {
        PdfFixture f = pdfFixture(tmp, false);

        String out = f.tools().pdf_to_word(7L, null, null);

        verify(f.client(), never()).convertPdfToDocx(anyString(), anyString());
        verify(f.bridge(), never()).sendComponentRequiredAction(anyString(), anyString(), any(), anyLong(), anyList(), anyString());
        verify(f.docx(), never()).exportMarkdownToDocx(any(), any(), any(), any(), any());
        assertTrue(out.contains("allowStructuralFallback=true"), out);
        assertTrue(out.contains("不包含在本版本"), out);
        assertFalse(out.startsWith("Error") || out.contains("转换失败"), "not a fault in clean: " + out);

        String consented = f.tools().pdf_to_word(7L, null, true);

        verify(f.docx()).exportMarkdownToDocx(eq(3L), isNull(), anyLong(), eq("scan.docx"), eq("# 正文"));
        assertTrue(consented.contains("结构级转换"), consented);
    }

    @Test
    @DisplayName("scanned PDF: local OCR runs against mineru alone (no pptx-runtime needed) and produces the Word file")
    void pdfToWordScannedUsesMineruDirectly(@TempDir Path tmp) throws Exception {
        PdfFixture f = pdfFixture(tmp, true);
        when(f.packs().isReady("mineru-runtime")).thenReturn(true);
        when(f.packs().isReady("pptx-runtime")).thenReturn(false);
        when(f.models().installed("mineru-models")).thenReturn(true);
        when(f.client().isLocalOcrHealthy()).thenReturn(true);
        when(f.client().ocrPdfToMarkdown(anyString())).thenReturn("# 正文");
        when(f.routing().cloudChosenForTask(any(), any())).thenReturn(false);

        String out = f.tools().pdf_to_word(7L, null, null);

        verify(f.client()).ocrPdfToMarkdown(anyString());
        verify(f.bridge(), never()).sendComponentRequiredAction(anyString(), anyString(), any(), anyLong(), anyList(), anyString());
        verify(f.docx()).exportMarkdownToDocx(eq(3L), isNull(), anyLong(), eq("scan.docx"), eq("# 正文"));
        assertTrue(out.contains("本地 MinerU"), out);
    }

    @Test
    @DisplayName("scanned PDF, mineru not installed: the mineru download prompt appears, never a pptx one")
    void pdfToWordScannedPromptsOnlyForMineru(@TempDir Path tmp) throws Exception {
        PdfFixture f = pdfFixture(tmp, true);
        when(f.packs().isReady("mineru-runtime")).thenReturn(false);
        when(f.packs().knownSizes("mineru-runtime")).thenReturn(new NativePackService.Sizes(1_048_576_000L, 0L));

        f.tools().pdf_to_word(7L, null, null);

        verify(f.bridge()).sendComponentRequiredAction(eq("mineru-runtime"), eq("mineru-service"), eq("mineru-models"),
                anyLong(), anyList(), eq("pdf_to_word"));
        verify(f.bridge(), never()).sendComponentRequiredAction(eq("pptx-runtime"), anyString(), any(), anyLong(), anyList(), anyString());
    }

    @Test
    @DisplayName("clean: pptx_* and image-asset tools are not offered to the model but stay registered; standard offers them")
    void pptxToolsAreHiddenFromTheModel() {
        PptxTools pptx = pptxTools(mock(PptxServiceClient.class), mock(EditorBridgeService.class), mock(NativePackService.class));
        ImageAssetTools images = mock(ImageAssetTools.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        assertFalse(pptx.isAvailable());
        assertFalse(images.isAvailable());
        var registry = new com.checkba.service.ai.ToolRegistry(List.<AgentToolComponent>of(pptx),
                new com.checkba.service.ai.PluginService(), new com.checkba.service.ai.ClientCapabilityService());
        registry.init();
        List<String> offered = registry.getAllSpecifications().stream().map(dev.langchain4j.agent.tool.ToolSpecification::name).toList();
        assertTrue(offered.stream().noneMatch(n -> n.startsWith("pptx_")), offered.toString());
        assertTrue(registry.resolve("pptx_generate").isPresent(), "still registered: an XML fallback call gets the 'not included' text");

        System.clearProperty(BuildProfile.PROPERTY);
        if (System.getenv(BuildProfile.ENV) != null) return;
        assertTrue(pptx.isAvailable());
        assertTrue(images.isAvailable());
        var standard = new com.checkba.service.ai.ToolRegistry(List.<AgentToolComponent>of(pptx),
                new com.checkba.service.ai.PluginService(), new com.checkba.service.ai.ClientCapabilityService());
        standard.init();
        assertTrue(standard.getAllSpecifications().stream().anyMatch(t -> t.name().equals("pptx_generate")));
    }
}
