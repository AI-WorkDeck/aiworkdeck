// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** POST /api/agent/chat with a scripted model, then GET and POST /api/agent/undo, over HTTP against the whole application. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:undo-scope;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class UndoScopeTest {
    private static final String NAME = "elsewhere-note.md";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectFileRepository files;
    @Autowired StorageServiceFactory storage;
    @MockBean ChatModelFactory models;
    @MockBean WebTools webTools;
    @SpyBean EditorBridgeService editor;

    @org.junit.jupiter.api.io.TempDir static java.nio.file.Path root;

    @org.springframework.test.context.DynamicPropertySource
    static void ownStorage(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    record Person(Long id, String session) {}

    /** Registered once: sign-up is limited per address. */
    static Person other, me;
    static Long theirs, mine;
    Long note;

    @BeforeEach void setUp() throws Exception {
        if (me == null) {
            other = register("other"); me = register("me");
            theirs = project(other); mine = project(me);
        }
        role(null);
        ProjectFile f = new ProjectFile();
        f.setProjectId(theirs); f.setIsFolder(false); f.setName(NAME); f.setFileType("md"); f.setSortOrder(0); f.setUserId(other.id());
        f.setUid(UUID.randomUUID().toString()); f.setCreatedAt(LocalDateTime.now()); f.setUpdatedAt(f.getCreatedAt());
        f.setFilePath("projects/" + theirs + "/" + NAME); f.setIsDeleted(false); f.setClientVisible(false);
        note = files.save(f).getId();
        write("old text");
        doReturn(true).when(editor).isEditorConnected(anyString());
        doReturn("{\"success\":true}").when(editor).executeEditorCommand(eq("doc_checkpoint_restore"), any());
    }

    private Person register(String name) throws Exception {
        String body = om.writeValueAsString(Map.of("username", name + System.nanoTime(), "password", "pw123456", "displayName", name));
        String session = om.readTree(mvc.perform(post("/api/auth/register").contentType(APPLICATION_JSON).content(body)).andReturn()
                .getResponse().getContentAsString()).path("data").path("sessionId").asText();
        return new Person(AuthController.getUserIdFromSession(session), session);
    }

    private Long project(Person p) throws Exception {
        return om.readTree(mvc.perform(post("/api/projects").header("X-Session-Id", p.session()).contentType(APPLICATION_JSON)
                .content("{\"projectType\":\"BLANK\",\"name\":\"p\"}")).andReturn().getResponse().getContentAsString()).path("id").asLong();
    }

    private void write(String text) throws Exception {
        storage.getStorageService().save("projects/" + theirs + "/" + NAME, new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    private String read() throws Exception {
        try (var in = storage.getStorageService().load("projects/" + theirs + "/" + NAME).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private void role(String role) {
        members.findByProjectIdAndUserId(theirs, me.id()).ifPresent(members::delete);
        members.flush();
        if (role == null) return;
        ProjectMember m = new ProjectMember();
        m.setProjectId(theirs); m.setUserId(me.id()); m.setRole(role);
        members.saveAndFlush(m);
    }

    /** One turn in a conversation of my own project in which the model edits the file by its number. */
    private String turn(boolean asOpenDocument) throws Exception {
        return turn(mine, asOpenDocument, ToolExecutionRequest.builder().id("t1").name(asOpenDocument ? "doc_insert_break" : "text_find_replace")
                .arguments(asOpenDocument ? "{\"breakType\":\"page\"}" : "{\"fileId\":" + note + ",\"find\":\"old\",\"replace\":\"new\",\"replaceAll\":true}").build());
    }

    private String turn(Long project, boolean asOpenDocument, ToolExecutionRequest tool) throws Exception {
        String conversation = om.readTree(mvc.perform(post("/api/agent/conversations").header("X-Session-Id", me.session())
                .contentType(APPLICATION_JSON).content("{\"projectId\":" + project + "}")).andReturn().getResponse().getContentAsString()).path("conversationId").asText();
        AiMessage call = AiMessage.from(List.of(tool));
        Iterator<AiMessage> script = List.of(call, AiMessage.from("<final>done</final>")).iterator();
        when(models.getStreamingChatModel(any())).thenReturn(new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                handler.onComplete(Response.from(script.hasNext() ? script.next() : AiMessage.from("<final>done</final>")));
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        });
        doReturn("{\"success\":true}").when(editor).executeEditorCommand(argThat(c -> !"doc_checkpoint_restore".equals(c)), any());
        // the server also asks with a time limit of its own; nobody answers here, so it would wait that long
        doReturn("{\"success\":true}").when(editor).executeEditorCommand(argThat(c -> !"doc_checkpoint_restore".equals(c)), any(), anyInt());
        Map<String, Object> request = new HashMap<>(Map.of("projectId", project, "conversationId", conversation, "message", "edit it",
                "model", "test/model", "agentMode", "AGENT", "clientRequestId", UUID.randomUUID().toString()));
        if (asOpenDocument) request.put("activeContext", Map.of("id", String.valueOf(note), "fileType", "docx"));
        var sent = mvc.perform(post("/api/agent/chat").header("X-Session-Id", me.session()).contentType(APPLICATION_JSON)
                .content(om.writeValueAsString(request))).andReturn().getResponse();
        assertEquals(200, sent.getStatus(), sent.getContentAsString());
        for (int i = 0; i < 600; i++) {
            Thread.sleep(100);
            if (!script.hasNext() && !undoIsRefusedAsRunning(conversation)) return conversation;
        }
        return fail("the turn did not finish");
    }

    private boolean undoIsRefusedAsRunning(String conversation) {
        return orchestrator.hasActiveRun(conversation);
    }

    @Autowired com.checkba.service.ai.AgentOrchestrator orchestrator;

    private JsonNode undoList(String conversation) throws Exception {
        return om.readTree(mvc.perform(get("/api/agent/undo/" + conversation).header("X-Session-Id", me.session())).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String undo(String conversation) throws Exception {
        return mvc.perform(post("/api/agent/undo/" + conversation).header("X-Session-Id", me.session())).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private void nothingComesBack(String who, boolean asOpenDocument) throws Exception {
        write("old text");
        String conversation = turn(asOpenDocument);
        JsonNode list = undoList(conversation);
        write("changed since by its owner");
        String answer = undo(conversation);
        assertAll(who + (asOpenDocument ? " (open document)" : " (file number)"),
                () -> assertFalse(list.toString().contains(NAME), "undo list: " + list),
                () -> assertFalse(answer.contains(NAME) || answer.contains("fileId"), "undo answer: " + answer),
                () -> assertEquals("changed since by its owner", read(), "the file is written back"));
    }

    @Test void noRole() throws Exception { nothingComesBack("no role", false); }

    @Test void noRoleOpenDocument() throws Exception { nothingComesBack("no role", true); }

    @Test void client() throws Exception { role("CLIENT"); nothingComesBack("client", false); nothingComesBack("client", true); }

    @Test void readOnlyMember() throws Exception { role("READ_ONLY"); nothingComesBack("read-only", false); nothingComesBack("read-only", true); }

    /** Works on the project during the turn, then leaves, becomes a client or a read-only member: list and undo ask again. */
    @Test void aSnapshotFromBeforeTheRoleChanged() throws Exception {
        for (String later : new String[]{null, "CLIENT", "READ_ONLY"}) {
            role("PARTICIPANT");
            write("old text");
            String conversation = turn(true);
            assertTrue(undoList(conversation).toString().contains(NAME), "a lawyer of that project sees it");
            role(later);
            JsonNode list = undoList(conversation);
            write("changed since by its owner");
            String answer = undo(conversation);
            assertFalse(list.toString().contains(NAME), later + list);
            assertFalse(answer.contains(NAME) || answer.contains("fileId"), later + answer);
            assertEquals("changed since by its owner", read(), String.valueOf(later));
        }
    }

    /** Access ends while the editor is still answering the first step of the undo: nothing is written, nothing is named. */
    @Test void theRoleChangesDuringTheUndo() throws Exception {
        role("PARTICIPANT");
        String conversation = turn(true);
        write("changed since by its owner");
        doAnswer(i -> { role("CLIENT"); return "{\"success\":true}"; }).when(editor)
                .executeEditorCommand(eq("doc_checkpoint_restore"), argThat(m -> "prepare".equals(m.get("phase"))));
        String answer = undo(conversation);
        assertFalse(answer.contains(NAME) || answer.contains("\"fileId\""), answer);
        assertEquals("changed since by its owner", read());
    }

    /** The same, and the editor then reports an error. */
    @Test void theRoleChangesAndTheEditorFails() throws Exception {
        role("PARTICIPANT");
        String conversation = turn(true);
        doAnswer(i -> { role(null); return "{\"success\":false,\"error\":\"no\"}"; }).when(editor)
                .executeEditorCommand(eq("doc_checkpoint_restore"), argThat(m -> "prepare".equals(m.get("phase"))));
        String answer = undo(conversation);
        assertFalse(answer.contains(NAME) || answer.contains("\"fileId\""), answer);
    }

    /** A lawyer with several projects: the open document belongs to another of their projects, and undo works. */
    @Test void aLawyerWithSeveralProjectsCanUndo() throws Exception {
        role("PARTICIPANT");
        String conversation = turn(true);
        JsonNode list = undoList(conversation);
        assertTrue(list.path("available").asBoolean() && list.toString().contains(NAME), list.toString());
        write("what the AI wrote");
        String answer = undo(conversation);
        assertTrue(answer.contains(NAME), answer);
        assertEquals("old text", read());
    }

    /** write_file(mode=overwrite) replaces the whole file; undoing the turn brings the old bytes back (dev-board#3122). */
    @Test void overwritingAFileCanBeUndone() throws Exception {
        role("PARTICIPANT");
        write("old text\r\n第一版\n");
        String conversation = turn(theirs, false, ToolExecutionRequest.builder().id("t1").name("write_file")
                .arguments("{\"mode\":\"overwrite\",\"fileId\":" + note + ",\"content\":\"rewritten\"}").build());
        assertEquals("rewritten", read());
        JsonNode list = undoList(conversation);
        assertTrue(list.path("available").asBoolean() && list.toString().contains(NAME), list.toString());
        String answer = undo(conversation);
        assertTrue(answer.contains(NAME), answer);
        assertEquals("old text\r\n第一版\n", read());
    }
}
