// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 确认生成 PPT 时选的文件夹：经真实的 HTTP 入口与产品的后台线程池，只有 PPT 服务和模型配置是假的。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ppt-folder;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class PptGenerationFolderTest {

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper om;
    @Autowired private ProjectFileService files;
    @Autowired private ProjectFileRepository fileRepository;
    @Autowired private ProjectAiMessageRepository messages;
    @MockBean private PptxServiceClient pptx;
    @SpyBean private ChatModelFactory models;
    @MockBean private WebTools webTools;
    @SpyBean private SseEmitterService sse;
    @Autowired private EditorBridgeService bridge;

    private String session;
    private Long project;
    private volatile Thread generatedOn;
    private volatile String conversationLeftOnThread;
    private String conversation;

    @BeforeEach
    void setUp() throws Exception {
        doReturn(AiModelProperties.Provider.OPENROUTER).when(models).resolveProvider();
        doReturn("sk-test").when(models).resolveOpenRouterApiKey();
        when(pptx.isHealthy()).thenReturn(true);
        when(pptx.providerRoutingSupport()).thenReturn(true);
        when(pptx.generatePptxWithProgress(anyString(), anyString(), any(), anyString(), any(), anyBoolean(), any()))
                .thenAnswer(call -> {
                    generatedOn = Thread.currentThread();
                    if (conversationLeftOnThread != null) bridge.setCurrentConversationId(conversationLeftOnThread);
                    else bridge.clearCurrentConversationId();
                    Files.write(Path.of(call.getArgument(3, String.class)), new byte[] {'P', 'K', 3, 4});
                    var result = new PptxServiceClient.PptxGenerationResult();
                    result.setSuccess(true);
                    result.setProjectId("svc-1");
                    result.setPagesCount(3);
                    return result;
                });
        String name = "u" + System.nanoTime();
        session = send("/api/auth/register", Map.of("username", name, "password", "pw123456", "displayName", name))
                .path("data").path("sessionId").asText();
        project = newProject();
    }

    private JsonNode send(String path, Object body) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(om.writeValueAsString(body));
        if (session != null) request.header("X-Session-Id", session);
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(200, response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
        return om.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private Long newProject() throws Exception {
        long id = send("/api/projects", Map.of("projectType", "BLANK", "name", "p" + System.nanoTime())).path("id").asLong();
        assertTrue(id > 0);
        return id;
    }

    private ProjectFile folder(Long projectId, Long parentId, String name) {
        return files.createFolder(projectId, parentId, name, 1L);
    }

    /** 确认生成并等到结果落进对话，返回那条结果。 */
    private String generate(Long parentId, String fileName) throws Exception {
        conversation = "conv-" + System.nanoTime();
        Map<String, Object> body = new HashMap<>(Map.of("topic", "年度总结", "projectId", project,
                "fileName", fileName, "language", "zh", "conversationId", conversation));
        body.put("parentId", parentId);
        send("/api/agent/ppt/generate", body);
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < deadline) {
            List<ProjectAiMessage> saved = messages.findByConversationIdOrderByCreatedAtAsc(conversation);
            if (!saved.isEmpty()) return saved.get(0).getContent();
            Thread.sleep(50);
        }
        throw new AssertionError("生成结果没有落进对话");
    }

    private ProjectFile generated(String name) {
        return fileRepository.findByProjectIdOrderBySortOrderAsc(project).stream()
                .filter(f -> name.equals(f.getName())).findFirst().orElse(null);
    }

    @Test
    @DisplayName("放进子文件夹：文件落在那个文件夹里并登记")
    void intoASubfolder() throws Exception {
        ProjectFile outer = folder(project, null, "材料");
        ProjectFile inner = folder(project, outer.getId(), "汇报");

        String outcome = generate(inner.getId(), "总结");

        assertTrue(outcome.startsWith("PPTX 生成成功"), outcome);
        assertNotNull(generatedOn);
        assertNotSame(Thread.currentThread(), generatedOn);
        ProjectFile saved = generated("总结.pptx");
        assertNotNull(saved);
        assertEquals(inner.getId(), saved.getParentId());
        assertEquals("projects/" + project + "/材料/汇报/总结.pptx", saved.getFilePath());
        assertTrue(Files.exists(root.resolve(saved.getFilePath())));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = 0)
    @DisplayName("不指定文件夹或传 0：放在项目根目录")
    void intoTheProjectRoot(Long parentId) throws Exception {
        String outcome = generate(parentId, "总结");

        assertTrue(outcome.startsWith("PPTX 生成成功"), outcome);
        ProjectFile saved = generated("总结.pptx");
        assertNotNull(saved);
        assertNull(saved.getParentId());
        assertTrue(Files.exists(root.resolve("projects/" + project + "/总结.pptx")));
    }

    @Test
    @DisplayName("别的项目的文件夹（哪怕是本人的）、已删除的文件夹、文件、不存在的编号：都拒绝，不生成")
    void otherTargetsAreRefused() throws Exception {
        ProjectFile elsewhere = folder(newProject(), null, "别处");
        ProjectFile deleted = folder(project, null, "已删除");
        deleted.setIsDeleted(true);
        fileRepository.save(deleted);
        ProjectFile file = files.createOrUpdateFile(project, null, "a.txt", "txt", 1L,
                "projects/" + project + "/a.txt", "wps-" + System.nanoTime(), 1L);

        for (Long target : List.of(elsewhere.getId(), deleted.getId(), file.getId(), 987654321L)) {
            assertEquals("错误：指定的父文件夹不存在或不是文件夹，ID=" + target, generate(target, "不该有"));
        }

        assertNull(generated("不该有.pptx"));
        verify(pptx, never()).generatePptxWithProgress(any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "conv-left-by-another-task")
    @DisplayName("生成后通知本次请求的会话刷新文件列表，不受线程上留着的会话影响")
    void refreshGoesToTheRequestingConversation(String leftOnThread) throws Exception {
        conversationLeftOnThread = leftOnThread;

        String outcome = generate(null, "总结");

        assertTrue(outcome.startsWith("PPTX 生成成功"), outcome);
        verify(sse).send(eq(conversation), eq("client_action"), contains("refresh_files"));
        verify(sse, never()).send(eq("conv-left-by-another-task"), any(), any());
    }
}
