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
        when(files.getFile(50L)).thenReturn(folder);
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

    @Test void neitherAnAttachmentNorTheOpenDocumentReachesTheModel() {
        LegalTools legal = mock(LegalTools.class);
        when(legal.read_document(any())).thenReturn("甲方：" + PARTY);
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
        verify(sink).notice(ContextTurnSink.AI_BLOCKED, "1", original.getName(), null); // the lawyer sees which one

        var open = item(original);
        open.setInlineContent("甲方：" + PARTY); open.setSelectionText(PARTY); open.setCursorParagraphText(PARTY + "于本日签署");
        String withOpen = assembled(assembler, open, null, ContextTurnSink.NOOP);
        silent(withOpen);
        assertTrue(withOpen.contains("编辑器里开着一份文件") && withOpen.contains("合同-脱敏.txt"), withOpen);
        verify(legal, never()).read_document("1");

        original.setAiBlocked(false);
        assertTrue(assembled(assembler, open, null, ContextTurnSink.NOOP).contains(PARTY));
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

    private static String ask(ProjectRagService rag) {
        return rag.getRetrieverForProject(String.valueOf(MATTER)).retrieve(Query.from("甲方是谁")).stream()
                .map(c -> c.textSegment().text()).collect(Collectors.joining("\n"));
    }
}
