// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.dto.SearchRequest;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.ai.context.*;
import com.checkba.service.ai.tools.*;
import com.checkba.storage.*;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.query.Query;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#2801: a file kept from the AI gives neither its text nor its name to a tool, a search or the project index. */
class AiBlockedRoutesTest {
    static final long MATTER = 10L, USER = 7L, ORIGINAL = 1L, COPY = 2L, OTHER = 3L;
    /** The party of a made-up contract; its name is also in the file name. */
    static final String PARTY = "青禾示例有限公司";

    @TempDir Path disk;
    final ProjectMemberService members = mock(ProjectMemberService.class);
    final UserRepository users = mock(UserRepository.class);
    final ProjectFileRepository repo = mock(ProjectFileRepository.class);
    final ProjectFileService files = mock(ProjectFileService.class);
    final ProjectFileAccessService access = new ProjectFileAccessService(members, users, repo);
    final ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
    final List<ProjectFile> rows = new ArrayList<>();
    DocumentTextService texts;
    FileTools tools;
    ProjectFile original;

    @BeforeEach void setUp() throws Exception {
        LangText.reset();
        when(members.hasReadPermission(MATTER, USER)).thenReturn(true);
        when(members.hasWritePermission(MATTER, USER)).thenReturn(true);
        com.checkba.model.entity.User lawyer = new com.checkba.model.entity.User();
        lawyer.setRole("LAWYER");
        when(users.findById(USER)).thenReturn(Optional.of(lawyer));
        when(resolver.projectRoot(anyLong())).thenAnswer(i -> disk.resolve("projects/" + i.getArgument(0)));
        when(resolver.resolve(anyString())).thenAnswer(i -> disk.resolve(i.getArgument(0, String.class)));
        when(repo.findByProjectId(MATTER)).thenReturn(rows);
        when(repo.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(MATTER)).thenAnswer(i -> live());
        when(repo.findAiBlockedCandidates(MATTER)).thenAnswer(i -> rows.stream()
                .filter(f -> Boolean.TRUE.equals(f.getAiBlocked()) || Boolean.TRUE.equals(f.getSensitiveMapping())).toList());
        when(repo.findById(any())).thenAnswer(i -> row(i.getArgument(0)));
        when(files.findFile(any())).thenAnswer(i -> row(i.getArgument(0)));
        when(files.getFile(any())).thenAnswer(i -> row(i.getArgument(0)).orElseThrow(() -> new IllegalArgumentException("missing")));

        original = file(ORIGINAL, PARTY + "合同.txt", "甲方：" + PARTY + "，合同价款一百万元");
        file(COPY, "合同-脱敏.txt", "甲方：甲公司，合同价款一百万元");
        file(OTHER, "备忘.txt", "合同价款待确认");
        original.setAiBlocked(true);
        original.setAiRedactedFileId(COPY);

        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        LocalFileStorageService storage = new LocalFileStorageService(resolver);
        when(factory.getStorageService()).thenReturn(storage);
        texts = new DocumentTextService(factory);
        tools = new FileTools(files, repo, mock(EditorBridgeService.class), 
                new FileContentExtractorService(mock(OcrService.class), new com.checkba.config.AiContextProperties()), resolver, texts, null, null, null);
        tools.setFileAccess(access);
        ProjectContextHolder.setProjectId(String.valueOf(MATTER));
        ProjectContextHolder.setUserId(USER);
    }

    @AfterEach void clear() { ProjectContextHolder.clear(); LangText.reset(); }

    private List<ProjectFile> live() { return rows.stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).collect(Collectors.toList()); }

    private Optional<ProjectFile> row(Long id) { return rows.stream().filter(f -> f.getId().equals(id)).findFirst(); }

    private ProjectFile file(long id, String name, String text) throws IOException {
        ProjectFile f = new ProjectFile();
        f.setId(id); f.setProjectId(MATTER); f.setUserId(USER); f.setIsFolder(false); f.setIsDeleted(false); f.setSortOrder(0);
        f.setName(name); f.setFileType("txt"); f.setFilePath("projects/" + MATTER + "/" + name);
        Path at = disk.resolve(f.getFilePath());
        Files.createDirectories(at.getParent());
        Files.writeString(at, text);
        rows.add(f);
        return f;
    }

    private void silent(String answer) {
        assertFalse(answer.contains(PARTY), answer);
        assertFalse(answer.contains("青禾"), answer);
    }

    @Test void everyToolThatNamesAFileIsStoppedBeforeItRuns() {
        ToolAccessPolicy policy = new ToolAccessPolicy(members, files, access, users, new AdminAccessService());
        int checked = 0;
        for (var tool : ToolAccessTable.ENTRIES.entrySet()) {
            for (var param : tool.getValue().params().entrySet()) {
                String how = param.getValue().name();
                if (!Set.of("FILE", "FILES", "READABLE_FILE").contains(how)) continue;
                String at = tool.getKey() + "." + param.getKey();
                Object value = "FILES".equals(how) ? "[" + OTHER + "," + ORIGINAL + "]" : ORIGINAL;
                String refused = policy.argumentRefusal(tool.getKey(), false, p -> p.equals(param.getKey()) ? value : null, USER);
                assertNotNull(refused, at);
                assertTrue(refused.contains("不给 AI 看") && refused.contains("合同-脱敏.txt") && refused.contains("fileId=" + COPY), at + ": " + refused);
                silent(refused);
                assertNull(policy.argumentRefusal(tool.getKey(), false,
                        p -> p.equals(param.getKey()) ? ("FILES".equals(how) ? "[" + COPY + "]" : (Object) COPY) : null, USER), at);
                checked++;
            }
        }
        assertTrue(checked > 25, "only " + checked + " parameters checked");
    }

    @Test void anOutsiderIsToldTheFileIsMissingNotThatItIsBlocked() {
        ProjectContextHolder.setProjectId("99");
        when(members.hasReadPermission(MATTER, USER)).thenReturn(false);
        String refused = ToolFileGuard.rejectIfCannotRead(original, access);
        assertFalse(refused.contains("不给 AI 看"), refused);
        silent(refused);
    }

    @Test void theDiskToolsNeitherReadNorNameIt() {
        String read = tools.read_file(original.getName());
        assertTrue(read.contains("不给 AI 看"), read);
        silent(read);
        assertTrue(tools.read_file("合同-脱敏.txt").contains("甲公司"));

        String listed = tools.list_files(MATTER, null);
        silent(listed);
        assertTrue(listed.contains("一份不给 AI 看的文件") && listed.contains("fileId=" + ORIGINAL), listed);

        String found = tools.search_project_files("*合同*", null);
        silent(found);
        assertTrue(found.contains("合同-脱敏.txt"), found);
    }

    @Test void theDiskToolsStayShutWhenTheFileIsInTheRecycleBin() {
        original.setIsDeleted(true);
        assertTrue(tools.read_file(original.getName()).startsWith("Error"));
        silent(tools.read_file(original.getName()));
        silent(tools.list_files(MATTER, null));
        silent(tools.search_project_files("*合同*", null));
    }

    @Test void aNewFileInTheOldPlaceIsReadable() throws IOException {
        original.setIsDeleted(true);
        file(4L, original.getName(), "新的一份");
        assertTrue(tools.read_file(original.getName()).contains("新的一份"));
    }

    @Test void theInternalFoldersAreNotReadable() throws IOException {
        for (String folder : List.of(".awd", ".git")) {
            Path at = disk.resolve("projects/" + MATTER + "/" + folder + "/tree.json");
            Files.createDirectories(at.getParent());
            Files.writeString(at, "{\"name\":\"" + original.getName() + "\"}");
            assertEquals("Error: File does not exist.", tools.read_file(folder + "/tree.json"));
        }
    }

    @Test void theAiDoesNotFindItByContentButTheLawyerStillDoes() {
        ContentSearchService search = new ContentSearchService(repo, mock(FileTagRepository.class), mock(TagRepository.class), texts, null, access);
        SearchRequest request = new SearchRequest();
        request.setQuery(PARTY);
        assertEquals(0, search.searchContent(MATTER, request, USER).getResults().size());
        var own = search.searchContent(MATTER, request, USER, true).getResults();
        assertEquals(1, own.size());
        assertEquals(ORIGINAL, own.get(0).getFileId());
    }

    @Test void extractionRefusesByDefaultAndNamesNothing() throws Exception {
        for (org.junit.jupiter.api.function.Executable read : List.<org.junit.jupiter.api.function.Executable>of(
                () -> texts.extractText(original), () -> texts.extractPlainText(original))) {
            String message = assertThrows(IOException.class, read).getMessage();
            assertTrue(message.contains("不给 AI 看"), message);
            silent(message);
        }
        assertTrue(texts.extractTextForUser(original).contains(PARTY));
        assertTrue(texts.extractPlainTextForUser(original).contains(PARTY));
        original.setAiBlocked(false);
        assertTrue(texts.extractText(original).contains(PARTY));
    }

    @Test void theProjectIndexDropsItAtOnceAndTakesItBackWhenTheLawyerUndoesIt() {
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(any(TextSegment.class))).thenReturn(Response.from(Embedding.from(new float[]{1, 0})));
        when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{1, 0})));
        ProjectRagService rag = new ProjectRagService(resolver, model);
        rag.setFileAccess(access);
        original.setAiBlocked(null);
        assertTrue(ask(rag).contains(PARTY));
        original.setAiBlocked(true); // the index that already holds the text is still in memory
        silent(ask(rag));
        rag.refreshProjectKnowledge(String.valueOf(MATTER));
        silent(ask(rag));
        assertTrue(ask(rag).contains("甲公司"));
        original.setAiBlocked(false);
        rag.refreshProjectKnowledge(String.valueOf(MATTER));
        assertTrue(ask(rag).contains(PARTY));
    }

    private FileContextLoader folderLoader() throws IOException {
        for (ProjectFile f : rows) when(files.getFileBytes(f.getId())).thenReturn(Files.readAllBytes(disk.resolve(f.getFilePath())));
        when(files.getFilesByParent(MATTER, 50L)).thenAnswer(i -> live());
        ProjectFile folder = new ProjectFile();
        folder.setId(50L); folder.setProjectId(MATTER); folder.setIsFolder(true); folder.setName("合同");
        doReturn(folder).when(files).getFile(50L);
        var loader = new FileContextLoader(files, new FileContentExtractorService(mock(OcrService.class), new com.checkba.config.AiContextProperties()),
                new com.checkba.config.AiContextProperties(), resolver, mock(com.checkba.service.file.ProjectFileTextExtractor.class));
        loader.setFileAccess(access);
        return loader;
    }

    @Test void aFolderGivenToTheAiCarriesTheOtherFilesOnly() throws Exception {
        FileContextLoader loader = folderLoader();
        for (String given : List.of(loader.buildFolderContext("50", String.valueOf(MATTER), 0), loader.collectFolderContent(MATTER, 50L),
                loader.extractFileText(original))) {
            silent(given);
            assertTrue(given.contains("不给 AI 看"), given);
        }
        assertTrue(loader.buildFolderContext("50", String.valueOf(MATTER), 0).contains("甲公司"));
        original.setAiBlocked(false);
        assertTrue(loader.buildFolderContext("50", String.valueOf(MATTER), 0).contains(PARTY));
        assertTrue(loader.collectFolderContent(MATTER, 50L).contains(PARTY));
    }

    private static com.checkba.controller.ai.AiAgentController.ContextItem item(ProjectFile f) {
        var item = new com.checkba.controller.ai.AiAgentController.ContextItem();
        item.setId(String.valueOf(f.getId())); item.setName(f.getName()); item.setFileType(f.getFileType());
        return item;
    }

    private String assembled(ContextAssemblerService assembler, com.checkba.controller.ai.AiAgentController.ContextItem open,
                             List<com.checkba.controller.ai.AiAgentController.ContextItem> attached, ContextTurnSink sink) {
        return assembler.assemble("conv-1", "run-1", "甲方是谁", attached, open, null, null, String.valueOf(MATTER),
                com.checkba.model.ai.AgentMode.AGENT, USER, null, sink).toString();
    }

    /** Switched off (dev-board#2801): a restored file is still refused, and the lawyer's notice says it is the restored one. */
    @Test void aRestoredFileIsNoticedAsRestoredWithTheFeatureOff() {
        original.setAiBlockRestored(true);
        boolean before = com.checkba.service.AiBlockedFeature.set(false);
        try {
            ProjectAiMessageService history = mock(ProjectAiMessageService.class);
            var memory = mock(com.checkba.service.ai.memory.MemoryManager.class);
            when(memory.getProjectMemory(anyLong())).thenReturn(Optional.empty());
            var skills = mock(com.checkba.service.ai.skill.SkillRouter.class);
            when(skills.match(anyString())).thenReturn(Optional.empty());
            var assembler = new ContextAssemblerService(mock(LegalTools.class), history, mock(FileContextLoader.class), new com.checkba.config.AiContextProperties(),
                    skills, new ClientCapabilityService(), new InlineContentCache(), memory, mock(ContextCompressor.class),
                    mock(AppLanguageService.class), mock(ChatModelFactory.class), files);
            assembler.setFileAccess(access);
            ContextTurnSink sink = mock(ContextTurnSink.class);
            String attached = assembled(assembler, null, List.of(item(original)), sink);
            silent(attached);
            assertTrue(attached.contains(ProjectFileAccessService.restoredNotice()), attached);
            verify(sink).notice(eq(ContextTurnSink.AI_BLOCKED_RESTORED), eq("1"), eq(original.getName()), any());
            verify(sink, never()).notice(eq(ContextTurnSink.AI_BLOCKED), any(), any(), any());
        } finally {
            com.checkba.service.AiBlockedFeature.set(before);
        }
    }

    @Test void neitherAnAttachmentNorTheOpenDocumentReachesTheModel() {
        LegalTools legal = mock(LegalTools.class);
        when(legal.read_document(any())).thenReturn("合同价款待确认");
        when(legal.read_document("1")).thenReturn("甲方：" + PARTY);
        ProjectAiMessageService history = mock(ProjectAiMessageService.class);
        var memory = mock(com.checkba.service.ai.memory.MemoryManager.class);
        when(memory.getProjectMemory(anyLong())).thenReturn(Optional.empty());
        var skills = mock(com.checkba.service.ai.skill.SkillRouter.class);
        when(skills.match(anyString())).thenReturn(Optional.empty());
        var assembler = new ContextAssemblerService(legal, history, mock(FileContextLoader.class), new com.checkba.config.AiContextProperties(),
                skills, new ClientCapabilityService(), new InlineContentCache(), memory, mock(ContextCompressor.class),
                mock(AppLanguageService.class), mock(ChatModelFactory.class), files);
        assembler.setFileAccess(access);
        ContextTurnSink sink = mock(ContextTurnSink.class);

        String attached = assembled(assembler, null, List.of(item(original), item(row(OTHER).orElseThrow())), sink);
        silent(attached);
        assertTrue(attached.contains("不给 AI 看") && attached.contains("合同-脱敏.txt"), attached);
        assertTrue(attached.contains("备忘.txt"), "the other attachment still goes through");
        // the lawyer sees which one, and can open the redacted copy
        verify(sink).notice(ContextTurnSink.AI_BLOCKED, "1", original.getName(), COPY + "/合同-脱敏.txt");

        var open = item(original);
        open.setInlineContent("甲方：" + PARTY); open.setSelectionText(PARTY); open.setCursorParagraphText(PARTY + "于本日签署");
        String withOpen = assembled(assembler, open, null, ContextTurnSink.NOOP);
        silent(withOpen);
        assertTrue(withOpen.contains("编辑器里开着一份文件") && withOpen.contains("合同-脱敏.txt"), withOpen);
        verify(legal, never()).read_document("1");

        original.setAiBlocked(false);
        assertTrue(assembled(assembler, open, null, ContextTurnSink.NOOP).contains(PARTY));
    }

    /** The conversation read the original before the mark: what it read is not sent again, and the lawyer is told once. */
    @Test void anOldConversationDoesNotSendTheOriginalAgain() {
        var before = java.time.LocalDateTime.now().minusHours(1);
        original.setAiBlockedAt(java.time.LocalDateTime.now().minusMinutes(30));
        java.util.function.BiFunction<String, String, String> ran = (call, result) ->
                "<process name=\"读取\"><tool_code>" + call + "</tool_code><tool_output status=\"SUCCESS\">" + result + "</tool_output></process>\n";
        String byId = ran.apply("read_document({\"fileId\":\"1\"})", "甲方：" + PARTY);
        String byOpenDocument = ran.apply("doc_get_text({})", "甲方：" + PARTY);
        String search = ran.apply("search_project({\"query\":\"甲方\"})", original.getName() + "：" + PARTY);
        String other = ran.apply("read_document({\"fileId\":\"3\"})", "合同价款待确认");
        ProjectAiMessageService history = mock(ProjectAiMessageService.class);
        var lines = new java.util.ArrayList<com.checkba.repository.ProjectAiMessageRepository.HistoryLine>();
        lines.add(line(1, "USER", "看看这份合同", before));
        lines.add(line(2, "ASSISTANT", byId + byOpenDocument + search + other + "看完了，甲方是一家做种苗的公司。", before));
        when(history.listHistoryForAssembly("conv-1")).thenReturn(lines);

        var memory = mock(com.checkba.service.ai.memory.MemoryManager.class);
        when(memory.getProjectMemory(anyLong())).thenReturn(Optional.empty());
        var skills = mock(com.checkba.service.ai.skill.SkillRouter.class);
        when(skills.match(anyString())).thenReturn(Optional.empty());
        ContextCompressor compressor = mock(ContextCompressor.class);
        var assembler = new ContextAssemblerService(mock(LegalTools.class), history, mock(FileContextLoader.class), new com.checkba.config.AiContextProperties(),
                skills, new ClientCapabilityService(), new InlineContentCache(), memory, compressor,
                mock(AppLanguageService.class), mock(ChatModelFactory.class), files);
        assembler.setFileAccess(access);
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isReadOnlyTool(anyString())).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(assembler, "toolRegistry", registry);

        ContextTurnSink sink = mock(ContextTurnSink.class);
        String sent = assembled(assembler, null, null, sink);
        silent(sent);
        assertEquals(3, sent.split("原件内容已移除", -1).length - 1, sent);
        assertTrue(sent.contains("合同价款待确认"), "a file the AI may still read is quoted as before");
        assertTrue(sent.contains("甲方是一家做种苗的公司"), "what the assistant itself wrote earlier is sent as it is");
        verify(sink).notice(ContextTurnSink.AI_BLOCKED_EARLIER, null, null, null);

        // the next turn: said already, and what was read after the mark is quoted even without a file id
        lines.add(line(3, "ASSISTANT", ran.apply("doc_get_text({})", "脱敏后的正文"), java.time.LocalDateTime.now()));
        ContextTurnSink next = mock(ContextTurnSink.class);
        sent = assembled(assembler, null, null, next);
        silent(sent);
        assertTrue(sent.contains("脱敏后的正文"), sent);
        verify(next, never()).notice(eq(ContextTurnSink.AI_BLOCKED_EARLIER), any(), any(), any());

        // a summary written before the mark may hold its words
        when(compressor.needsCompression(any(), any())).thenReturn(true);
        when(compressor.compress(any(), any(), any(), anyInt())).thenAnswer(call -> call.getArgument(0));
        assembled(assembler, null, null, ContextTurnSink.NOOP);
        verify(memory, never()).getConversationSummary(any());

        original.setAiBlocked(false);
        assertTrue(assembled(assembler, null, null, ContextTurnSink.NOOP).contains(PARTY));
        verify(memory).getConversationSummary("conv-1");
    }

    private static com.checkba.repository.ProjectAiMessageRepository.HistoryLine line(long id, String role, String content, java.time.LocalDateTime at) {
        return new com.checkba.repository.ProjectAiMessageRepository.HistoryLine(id, role, content, 0L, null, at);
    }

    @Test void noEditorCommandRunsOnTheOpenOriginal() throws Exception {
        SseEmitterService sse = mock(SseEmitterService.class);
        EditorBridgeService bridge = new EditorBridgeService(sse, new com.fasterxml.jackson.databind.ObjectMapper(),
                mock(com.checkba.service.telemetry.TelemetryService.class));
        bridge.setFileAccess(access);
        bridge.setCurrentConversationId("conv-1");
        try {
            ToolContextHolder.set(new ToolContext(MATTER, "conv-1", USER, null, null, null, "run-1", null, () -> false, null, ORIGINAL));
            for (String action : List.of("get_document_text", "get_selection", "get_cursor_context", "find_replace", "sheet_read_range", "slide_get_page", "export_pdf")) {
                String answer = bridge.executeEditorCommand(action, Map.of(), 1);
                assertTrue(answer.contains("不给 AI 看"), action + ": " + answer);
                silent(answer);
            }
            ToolContextHolder.set(new ToolContext(MATTER, "conv-1", USER, null, null, null, "run-1", null, () -> false, null, COPY));
            assertTrue(bridge.executeEditorCommand("doc_open_file_sync", Map.of("fileId", ORIGINAL), 1).contains("不给 AI 看"));
            verifyNoInteractions(sse);
            bridge.executeEditorCommand("get_document_text", Map.of(), 1);
            verify(sse).send(eq("conv-1"), eq("client_action"), any());
        } finally {
            ToolContextHolder.clear();
            bridge.setCurrentConversationId(null);
        }
    }

    public static class NamingTool implements AgentToolComponent {
        String answer;

        @dev.langchain4j.agent.tool.Tool("t")
        public String tag_file(@dev.langchain4j.agent.tool.P("n") String tagName) { return answer; }
    }

    @Test void whateverAToolPrintsTheNameIsTakenOut() {
        NamingTool tool = new NamingTool();
        ToolRegistry registry = new ToolRegistry(List.of(tool), new PluginService(), new ClientCapabilityService());
        registry.setProjectMembers(members);
        registry.setAccessPolicy(new ToolAccessPolicy(members, files, access, users, new AdminAccessService()));
        registry.init();
        ToolContext ctx = new ToolContext(MATTER, "conv-1", USER, "m");
        tool.answer = "已移动「" + original.getName() + "」和备忘.txt；路径 projects/10/" + original.getName();
        String out = registry.execute("tag_file", "{\"tagName\":\"x\"}", ctx).output();
        silent(out);
        assertTrue(out.contains("一份不给 AI 看的文件") && out.contains("备忘.txt"), out);

        original.setName("合同.txt"); // a common name inside a longer one
        tool.answer = "采购合同.txt、合同.txt";
        assertEquals("采购合同.txt、一份不给 AI 看的文件", registry.execute("tag_file", "{\"tagName\":\"x\"}", ctx).output());
        assertEquals(tool.answer, registry.execute("tag_file", "{\"tagName\":\"x\"}", ctx, "plugin-ui").output());
        original.setAiBlocked(false);
        assertEquals(tool.answer, registry.execute("tag_file", "{\"tagName\":\"x\"}", ctx).output());
    }

    /** A subtask has its own model and rounds, but the same door for its tools. */
    @Test void aSubtaskGetsTheSameAnswer() {
        NamingTool tool = new NamingTool();
        ToolRegistry registry = new ToolRegistry(List.of(tool), new PluginService(), new ClientCapabilityService());
        registry.setProjectMembers(members);
        registry.setAccessPolicy(new ToolAccessPolicy(members, files, access, users, new AdminAccessService()));
        registry.init();
        tool.answer = "已找到「" + original.getName() + "」";
        var model = mock(dev.langchain4j.model.chat.ChatLanguageModel.class);
        var seen = new java.util.ArrayList<String>();
        when(model.generate(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.<dev.langchain4j.agent.tool.ToolSpecification>anyList()))
                .thenAnswer(call -> {
                    List<dev.langchain4j.data.message.ChatMessage> sent = call.getArgument(0);
                    sent.stream().filter(m -> m instanceof dev.langchain4j.data.message.ToolExecutionResultMessage)
                            .forEach(m -> seen.add(((dev.langchain4j.data.message.ToolExecutionResultMessage) m).text()));
                    return dev.langchain4j.model.output.Response.from(seen.isEmpty()
                            ? dev.langchain4j.data.message.AiMessage.from(dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                                    .id("1").name("tag_file").arguments("{\"tagName\":\"x\"}").build())
                            : dev.langchain4j.data.message.AiMessage.from("完成"));
                });
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.getChatModel(any())).thenReturn(model);
        AuxModelResolver aux = mock(AuxModelResolver.class);
        when(aux.subAgentModelId(any())).thenReturn(AllowedModels.QWEN_3_7_FLASH.getModelId());
        var result = new com.checkba.service.ai.subagent.SubAgentService(registry, models, new XmlToolCallParser(registry),
                mock(SseEmitterService.class), new com.checkba.service.ai.subagent.SubAgentProperties(), aux, mock(TokenUsageService.class))
                .dispatch("找合同", "名字", List.of("tag_file"), new ToolContext(MATTER, "conv-1", USER, "m"));
        assertTrue(result.success(), result.error());
        assertEquals(List.of("已找到「一份不给 AI 看的文件」"), seen);
    }

    @Test void whatWasRememberedFromItIsNotHandedOut() {
        var entries = mock(MemoryEntryRepository.class);
        @SuppressWarnings("unchecked")
        dev.langchain4j.store.embedding.EmbeddingStore<TextSegment> store = mock(dev.langchain4j.store.embedding.EmbeddingStore.class);
        EmbeddingModel off = mock(EmbeddingModel.class);
        when(off.embed(anyString())).thenThrow(new RuntimeException("off"));
        var manager = new com.checkba.service.ai.memory.MemoryManager(entries, mock(ConversationSummaryRepository.class),
                mock(ProjectMemoryRepository.class), mock(UserMemoryRepository.class), store, off);
        manager.setFileAccess(access);
        var kept = memory(1L, "甲方是" + PARTY, ORIGINAL);
        var free = memory(2L, "合同价款待确认", OTHER);
        when(entries.searchByKeywordAndType(any(), any(), any(), any())).thenReturn(List.of(kept, free));
        when(entries.findTopImportantMemories(any(), any())).thenReturn(List.of(kept, free));
        when(entries.findByProjectIdAndSourceFileIdOrderByImportanceScoreDesc(MATTER, ORIGINAL)).thenReturn(List.of(kept));
        when(entries.findByProjectIdAndConversationIdOrderByCreatedAtDesc(MATTER, "conv-1")).thenReturn(List.of(kept, free));
        when(entries.findByProjectIdAndMemoryTypeOrderByImportanceScoreDesc(MATTER, "fact")).thenReturn(List.of(kept, free));
        Map<String, java.util.function.Supplier<List<com.checkba.model.entity.MemoryEntry>>> reads = Map.of(
                "retrieve", () -> manager.retrieveMemories(MATTER, "甲方", null, 5),
                "retrieve all", () -> manager.retrieveMemories(MATTER, "", null, 5),
                "semantic", () -> manager.semanticSearch(MATTER, "甲方", 5),
                "hybrid", () -> manager.hybridSearch(MATTER, "甲方", 5),
                "hybrid all", () -> manager.hybridSearch(MATTER, "", 5),
                "hybrid type", () -> manager.hybridSearch(MATTER, "", "fact", 5),
                "conversation", () -> manager.retrieveConversationMemories(MATTER, "conv-1"));
        reads.forEach((how, read) -> assertEquals(List.of(2L), read.get().stream().map(m -> m.getId()).toList(), how));
        assertTrue(manager.retrieveFileMemories(MATTER, ORIGINAL).isEmpty());
        original.setAiBlocked(false);
        reads.forEach((how, read) -> assertEquals(2, read.get().size(), how));
        assertEquals(1, manager.retrieveFileMemories(MATTER, ORIGINAL).size());

        // Fail closed when the file-access check service is not wired
        manager.setFileAccess(null);
        var general = memory(3L, "通用备注", null);
        when(entries.findTopImportantMemories(any(), any())).thenReturn(List.of(kept, general));
        assertEquals(List.of(3L), manager.retrieveMemories(MATTER, "", null, 5).stream().map(m -> m.getId()).toList());
        assertTrue(manager.retrieveFileMemories(MATTER, ORIGINAL).isEmpty());
    }

    private static com.checkba.model.entity.MemoryEntry memory(long id, String text, Long source) {
        var m = new com.checkba.model.entity.MemoryEntry();
        m.setId(id); m.setProjectId(MATTER); m.setMemoryKey("k" + id); m.setMemoryValue(text); m.setMemoryType("fact");
        m.setSourceFileId(source); m.setImportanceScore(0.5); m.setCreatedAt(java.time.LocalDateTime.now());
        return m;
    }

    @Test void theReviewTableGivesTheModelNoRowTakenFromIt() {
        var reader = spy(new com.checkba.service.tabular.TabularTableReaderService(null, null, null, null, null, repo));
        var column = new com.checkba.service.tabular.TabularTableSnapshot.ColumnDef("q", "甲方", "甲方是谁", "text", 0, "");
        Map<String, com.checkba.service.tabular.TabularTableSnapshot.EffectiveCell> cells = new LinkedHashMap<>();
        List<com.checkba.service.tabular.TabularTableSnapshot.RowEntry> table = new ArrayList<>();
        // The third row is a group that includes the blocked file
        for (ProjectFile f : List.of(original, row(COPY).orElseThrow(), row(OTHER).orElseThrow())) {
            table.add(new com.checkba.service.tabular.TabularTableSnapshot.RowEntry(f.getId(), f.getName(), f.getName(), "", 0, false,
                    "read", 100, "", "", f.getId() == OTHER ? List.of(OTHER, ORIGINAL) : List.of(f.getId()), "", 0L));
            cells.put(f.getId() + ":q", new com.checkba.service.tabular.TabularTableSnapshot.EffectiveCell(f.getId(), "q",
                    f.getId() == COPY ? "甲公司" : PARTY, "", "", "clause", "todo", false, false, false, false, false,
                    "none", "", List.of(), List.of(), "", ""));
        }
        var snap = new com.checkba.service.tabular.TabularTableSnapshot("tabular-review", MATTER, "tbl", "审阅表", 1L, "", List.of(column),
                table, cells, Map.of(), Map.of(), new com.checkba.service.tabular.TabularTableSnapshot.CoverageAudit(
                3, 3, 0, 0, 0, 0, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0,
                List.of(new com.checkba.service.tabular.TabularTableSnapshot.UnreadableFile(ORIGINAL, original.getName(), "", "", "failed", "", ""))));
        doReturn(snap).when(reader).loadSnapshot("tabular-review", MATTER, "tbl");
        var doc = new com.checkba.model.entity.PluginDoc();
        doc.setId("tbl");
        doReturn(doc).when(reader).resolveTable("tabular-review", MATTER, "tbl");
        List<String> sent = new ArrayList<>();
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.getAuxChatModel()).thenReturn(new dev.langchain4j.model.chat.ChatLanguageModel() {
            @Override public Response<dev.langchain4j.data.message.AiMessage> generate(List<dev.langchain4j.data.message.ChatMessage> messages) {
                sent.add(messages.toString());
                return Response.from(dev.langchain4j.data.message.AiMessage.from("甲方是甲公司"));
            }
        });
        var ask = new com.checkba.service.tabular.TabularAskService(reader, models, null);

        String answer = ask.ask("tabular-review", MATTER, USER, "tbl", "甲方是谁", null, "zh-CN").answer();
        assertTrue(answer.contains("有 2 行来自已设为不给 AI 看的文件"), answer);
        silent(sent.toString());
        assertTrue(sent.toString().contains("甲公司"));
        silent(ask.queryStructured("tabular-review", MATTER, "tbl", null).toString());

        original.setAiBlocked(false);
        assertFalse(ask.ask("tabular-review", MATTER, USER, "tbl", "甲方是谁", null, "zh-CN").answer().contains("不给 AI 看"));
        assertTrue(sent.toString().contains(PARTY));
        assertTrue(ask.queryStructured("tabular-review", MATTER, "tbl", null).toString().contains(PARTY));
    }

    @Test void theToolsThatScanAWholeMatterCheckForThemselves() throws Exception {
        var extractor = mock(com.checkba.service.file.ProjectFileTextExtractor.class);
        when(extractor.extractText(any())).thenAnswer(i -> i.getArgument(0) == original ? PARTY : "合同价款一百万元");

        var crossCheck = new CaseFileCrossCheckTools(repo, extractor, members);
        org.springframework.test.util.ReflectionTestUtils.setField(crossCheck, "fileAccess", access);
        String own = crossCheck.casefile_crosscheck(ORIGINAL);
        assertTrue(own.contains("不给 AI 看"), own);
        silent(own);
        String others = crossCheck.casefile_crosscheck(OTHER);
        silent(others);
        assertTrue(others.contains("不给 AI 看"), others);

        var litviz = mock(LitigationVisualService.class);
        var timeline = new LitigationTimelineTools(litviz, null, extractor, repo, files, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(timeline, "fileAccess", access);
        String started = timeline.litigation_timeline_start(MATTER, String.valueOf(ORIGINAL));
        assertTrue(started.contains("没有一份材料能读出文本") && started.contains("不给 AI 看"), started);
        silent(started);
        verify(extractor, never()).extractText(original);

        original.setFileType("zip");
        String verified = new WebVerifyTools(null, files, repo).web_verify_import("某主体", null, null, null, null, MATTER, USER);
        assertTrue(verified.contains("不给 AI 看"), verified);
        silent(verified);
        verify(files, never()).getFileBytes(ORIGINAL);

        StorageServiceFactory untouched = mock(StorageServiceFactory.class);
        String template = new TemplateTools(repo, untouched, null).docx_inspect_template("1", null);
        assertTrue(template.contains("不给 AI 看"), template);
        silent(template);
        verifyNoInteractions(untouched);
    }

    @Test void theListOfAnEarlierMessagesFilesDoesNotNameIt() {
        var messages = mock(ProjectAiMessageRepository.class);
        var attached = mock(ProjectAiMessageAttachmentRepository.class);
        var message = new com.checkba.model.entity.ProjectAiMessage();
        message.setRole("USER"); message.setUserId(USER); message.setProjectId(MATTER); message.setConversationId("conv-1");
        when(messages.findById(77L)).thenReturn(Optional.of(message));
        var row = new com.checkba.model.entity.ProjectAiMessageAttachment();
        row.setId(1L); row.setFileId("1"); row.setKind("file"); row.setName(original.getName());
        when(attached.findPageAfter(anyLong(), anyLong(), any())).thenReturn(List.of(row));
        AttachmentTools tool = new AttachmentTools(messages, attached, members);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "fileAccess", access);
        String listed = tool.list_attached_files(77L, 0L, USER, MATTER, "conv-1");
        silent(listed);
        assertTrue(listed.contains("不给 AI 看"), listed);
        original.setAiBlocked(false);
        assertTrue(tool.list_attached_files(77L, 0L, USER, MATTER, "conv-1").contains(PARTY));
    }

    private static String ask(ProjectRagService rag) {
        return rag.getRetrieverForProject(String.valueOf(MATTER)).retrieve(Query.from("甲方是谁")).stream()
                .map(c -> c.textSegment().text()).collect(Collectors.joining("\n"));
    }
}
