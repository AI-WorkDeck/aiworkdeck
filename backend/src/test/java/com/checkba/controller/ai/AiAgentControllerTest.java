// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.TodoListService;
import com.checkba.service.ai.subagent.SubAgentService;
import com.checkba.service.ai.tools.PptxTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI Agent 控制器：任务级取消两个端点的鉴权/返回形状，以及 PPT 生成结果落库。
 *
 * 控制器是构造器注入，手工装配即可（与 E4IdorAuthTest 同款模式），
 * AuthController.getUserIdFromSession 是静态方法，用 mockStatic 打桩。
 */
@DisplayName("AI Agent 控制器：取消端点与 PPT 结果落库")
class AiAgentControllerTest {

    private ProjectAiMessageService messageService;
    private BackgroundTaskService backgroundTaskService;
    private SubAgentService subAgentService;
    private PptxTools pptxTools;
    private ProjectMemberService projectMemberService;
    private AgentOrchestrator agentOrchestrator;
    private com.checkba.service.ai.AgentInboxService inboxService;
    private AiAgentController controller;
    private com.checkba.service.ProjectFileAccessService fileAccess;
    private SseEmitterService sse;
    private com.checkba.service.ai.ChatModelFactory chatModelFactory;

    @BeforeEach
    void setUp() {
        messageService = mock(ProjectAiMessageService.class);
        backgroundTaskService = mock(BackgroundTaskService.class);
        subAgentService = mock(SubAgentService.class);
        pptxTools = mock(PptxTools.class);
        projectMemberService = mock(ProjectMemberService.class);
        agentOrchestrator = mock(AgentOrchestrator.class);
        inboxService = mock(com.checkba.service.ai.AgentInboxService.class);
        sse = mock(SseEmitterService.class);
        chatModelFactory = mock(com.checkba.service.ai.ChatModelFactory.class);
        fileAccess = mock(com.checkba.service.ProjectFileAccessService.class);
        controller = new AiAgentController(
                sse,
                agentOrchestrator,
                messageService,
                backgroundTaskService,
                pptxTools,
                mock(TodoListService.class),
                mock(AgentRunStateService.class),
                projectMemberService,
                mock(ClientCapabilityService.class),
                subAgentService,
                inboxService, chatModelFactory, fileAccess,
                new com.checkba.service.ai.ChatTurnGuard(projectMemberService, fileAccess, messageService, chatModelFactory, agentOrchestrator));
    }

    @Test
    @DisplayName("dev-board#2094：项目 A 的会话带着项目 B 发来，403 且不进收件箱；同项目续写照常")
    void conversationOfAnotherProjectIsRefusedBeforeTheInbox() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(43L); req.setConversationId("conv-a"); req.setMessage("hello");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(43L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-a", 7L)).thenReturn(true);
            when(messageService.isConversationOfAnotherProject("conv-a", 43L)).thenReturn(true);
            assertEquals(403, controller.startSession(req, "s", null).getStatusCode().value());
            org.mockito.Mockito.verifyNoInteractions(inboxService);
            org.mockito.Mockito.verifyNoInteractions(agentOrchestrator);

            when(messageService.isConversationOfAnotherProject("conv-a", 43L)).thenReturn(false);
            var item = new com.checkba.model.entity.AgentInboxItem(); item.setId("same-project");
            when(inboxService.submit(req, 7L)).thenReturn(item);
            assertEquals(200, controller.startSession(req, "s", null).getStatusCode().value());
            verify(inboxService).submit(req, 7L);
        }
    }

    @Test
    @DisplayName("dev-board#2650：缺跨境同意——不进收件箱；插件窗格另从 SSE 收到同一句话，其他客户端只看回包")
    void missingConsentReachesOldAddInPanesOverSse() {
        when(projectMemberService.hasReadPermission(43L, 7L)).thenReturn(true);
        when(messageService.canUseConversation("conv-c", 7L)).thenReturn(true);
        org.mockito.Mockito.doThrow(new com.checkba.service.account.AccountException(com.checkba.service.account.AccountException.Kind.CONFLICT,
                "需要你单独同意", com.checkba.service.ai.CrossBorderConsentService.REASON)).when(chatModelFactory).requireConsentForModel(7L, null);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            var req = new AiAgentController.AgentChatRequest();
            req.setProjectId(43L); req.setConversationId("conv-c"); req.setMessage("hello");
            org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.account.AccountException.class, () -> controller.startSession(req, "s", null));
            org.mockito.Mockito.verifyNoInteractions(sse);
            req.setClientCapability("office");
            org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.account.AccountException.class, () -> controller.startSession(req, "s", null));
        }
        verify(sse).send(eq("conv-c"), eq("error"), org.mockito.ArgumentMatchers.<String>argThat(json ->
                json.contains("需要你单独同意") && json.contains("cross_border_consent_required")));
        org.mockito.Mockito.verifyNoInteractions(inboxService);
    }

    @Test
    @DisplayName("dev-board#2588：负责人决定不收客户端的时区——对话请求及其嵌套对象没有时区字段，别加回来")
    void chatRequestHasNoTimeZoneField() throws Exception {
        for (Class<?> type : java.util.List.of(AiAgentController.AgentChatRequest.class, AiAgentController.ContextItem.class)) {
            for (var property : java.beans.Introspector.getBeanInfo(type).getPropertyDescriptors()) assertNotTimeZone(property.getName());
            for (var field : type.getDeclaredFields()) assertNotTimeZone(field.getName());
        }
        // 有人硬塞：未知字段被忽略，不落进收件箱的请求 JSON
        var mapper = org.springframework.http.converter.json.Jackson2ObjectMapperBuilder.json().build();
        var request = mapper.readValue("{\"message\":\"hi\",\"timeZone\":\"Asia/Tokyo\",\"tz\":\"Asia/Tokyo\"}", AiAgentController.AgentChatRequest.class);
        assertEquals("hi", request.getMessage());
        assertFalse(mapper.writeValueAsString(request).contains("Tokyo"));
    }

    private static void assertNotTimeZone(String name) {
        assertFalse(name.matches("(?i).*(time_?zone|utc_?offset).*|tz|zone(id)?"), name);
    }

    @Test
    @DisplayName("X39：只有会话最后一条中途断开的回答能续写，否则 409 且不进收件箱")
    void continueTurnIsRefusedUnlessTheLastAnswerWasCutOff() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L); req.setConversationId("conv-x"); req.setMessage("continue"); req.setContinueTurn(true);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-x", 7L)).thenReturn(true);
            when(agentOrchestrator.canContinue("conv-x")).thenReturn(false);
            assertEquals(409, controller.startSession(req, "s", null).getStatusCode().value());
            org.mockito.Mockito.verifyNoInteractions(inboxService);
            when(agentOrchestrator.canContinue("conv-x")).thenReturn(true);
            var item = new com.checkba.model.entity.AgentInboxItem(); item.setId("continue-item");
            when(inboxService.submit(req, 7L)).thenReturn(item);
            assertEquals(200, controller.startSession(req, "s", null).getStatusCode().value());
            verify(inboxService).submit(req, 7L);
        }
    }

    @Test
    @DisplayName("助理工作区（dev-board#2588）：落库的请求没有编辑器、没有当前文档；助理已删除就不收")
    void anAssistantChatIsStoredWithoutAnEditorOrOpenDocument() {
        var policy = mock(com.checkba.service.assistant.AssistantChatPolicy.class);
        when(policy.isAssistantWorkspace(42L)).thenReturn(true);
        controller.setAssistantChatPolicy(policy);
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L); req.setConversationId("conv-as"); req.setMessage("hi"); req.setClientCapability("lowa");
        var open = new AiAgentController.ContextItem(); open.setId("99"); req.setActiveContext(open);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-as", 7L)).thenReturn(true);
            when(policy.closedReason(42L, 7L)).thenReturn("gone");
            assertEquals(409, controller.startSession(req, "s", null).getStatusCode().value());
            org.mockito.Mockito.verifyNoInteractions(inboxService);
            when(policy.closedReason(42L, 7L)).thenReturn(null);
            var item = new com.checkba.model.entity.AgentInboxItem(); item.setId("as-item");
            when(inboxService.submit(req, 7L)).thenReturn(item);
            assertEquals(200, controller.startSession(req, "s", null).getStatusCode().value());
            assertEquals("none", req.getClientCapability());
            org.junit.jupiter.api.Assertions.assertNull(req.getActiveContext());
        }
    }

    @Test
    void dedicatedConversationRejectsGenericSendAndConnectBeforeReplacingStream() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L); req.setConversationId("litigation"); req.setMessage("answer");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("litigation", 7L)).thenReturn(true);
            when(messageService.conversationScopeOf("litigation")).thenReturn("litigation-visual");
            assertEquals(409, controller.startSession(req, "s", null).getStatusCode().value());
            assertEquals(409, controller.connect("litigation", "s", null, null,
                    new org.springframework.mock.web.MockHttpServletResponse()).getStatusCode().value());
            org.mockito.Mockito.verifyNoInteractions(sse, inboxService, agentOrchestrator, chatModelFactory);
            req.setConversationScope("litigation-visual");
            var item = new com.checkba.model.entity.AgentInboxItem(); item.setId("scoped-item");
            when(inboxService.submit(req, 7L)).thenReturn(item);
            assertEquals(200, controller.startSession(req, "s", null).getStatusCode().value());
            assertEquals(200, controller.connect("litigation", "s", null, null,
                    new org.springframework.mock.web.MockHttpServletResponse(), "litigation-visual").getStatusCode().value());
            verify(sse).createConnection("litigation", null, null);
            verify(inboxService).submit(req, 7L);
        }
    }

    @Test
    @DisplayName("网页来源的 chat 一律按 web 登记并写回请求体；web- 连接实例把会话钉在 WEB（W1）")
    void webOriginAndWebClientInstancePinTheConversationToWeb() {
        ClientCapabilityService capabilities = new ClientCapabilityService();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(capabilities, "setWebOrigins",
                "https://www.aiworkdeck.com,https://www.workdeck.ai");
        AiAgentController web = new AiAgentController(sse, agentOrchestrator, messageService, backgroundTaskService,
                pptxTools, mock(TodoListService.class), mock(AgentRunStateService.class), projectMemberService,
                capabilities, subAgentService, inboxService, chatModelFactory, fileAccess,
                new com.checkba.service.ai.ChatTurnGuard(projectMemberService, fileAccess, messageService, chatModelFactory, agentOrchestrator));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            for (String conv : new String[] {"conv-web-chat", "conv-desktop-chat", "conv-web-connect"}) {
                when(messageService.canUseConversation(conv, 7L)).thenReturn(true);
            }
            var item = new com.checkba.model.entity.AgentInboxItem(); item.setId("web-item");
            when(inboxService.submit(any(), eq(7L))).thenReturn(item);

            // 网页来源漏带 clientCapability：不回落到 LOWA
            var req = new AiAgentController.AgentChatRequest();
            req.setProjectId(42L); req.setConversationId("conv-web-chat"); req.setMessage("hi");
            assertEquals(200, web.startSession(req, "s", null, "https://www.aiworkdeck.com").getStatusCode().value());
            assertEquals("web", req.getClientCapability(), "inbox 落库的请求也要是 web，重启回放才不会回落");
            assertEquals(ClientCapabilityService.Capability.WEB, capabilities.capabilityOf("conv-web-chat"));
            assertFalse(capabilities.isToolVisible("version_commit", "conv-web-chat"));

            // 其它来源（Office 插件域名）照旧按声明登记
            var desk = new AiAgentController.AgentChatRequest();
            desk.setProjectId(42L); desk.setConversationId("conv-desktop-chat"); desk.setMessage("hi");
            assertEquals(200, web.startSession(desk, "s", null, "https://addin.aiworkdeck.com").getStatusCode().value());
            assertEquals(ClientCapabilityService.Capability.LOWA, capabilities.capabilityOf("conv-desktop-chat"));

            // SSE 连接：web- 实例 id 钉住会话，之后 chat 声明 lowa 也不放宽
            assertEquals(200, web.connect("conv-web-connect", "s", "web-7f3a", null,
                    new org.springframework.mock.web.MockHttpServletResponse(), null, null).getStatusCode().value());
            assertEquals(ClientCapabilityService.Capability.WEB, capabilities.capabilityOf("conv-web-connect"));
            var later = new AiAgentController.AgentChatRequest();
            later.setProjectId(42L); later.setConversationId("conv-web-connect"); later.setMessage("hi");
            later.setClientCapability("lowa");
            assertEquals(200, web.startSession(later, "s", null, null).getStatusCode().value());
            assertEquals(ClientCapabilityService.Capability.WEB, capabilities.capabilityOf("conv-web-connect"));
            assertEquals("web", later.getClientCapability());
        }
    }

    @Test
    void cacheMissRejectsBeforeInboxOrModelAndFullRetryIsAcceptedOnce() {
        var cache = new com.checkba.service.ai.InlineContentCache();
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "inlineContentCache", cache);
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setMessage("Review document");
        var context = new AiAgentController.ContextItem();
        context.setId("office-current-document");
        context.setInlineContentHash("missing");
        req.setActiveContext(context);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            var denied = controller.startSession(req, "s", null);
            assertEquals(409, denied.getStatusCode().value());
            var body = (java.util.Map<?, ?>) denied.getBody();
            assertEquals("INLINE_CONTENT_CACHE_MISS", body.get("code"));
            assertEquals(true, body.get("retryWithInlineContent"));
            org.mockito.Mockito.verifyNoInteractions(inboxService, agentOrchestrator, chatModelFactory);

            context.setInlineContent("合成正文");
            var item = new com.checkba.model.entity.AgentInboxItem();
            item.setId("retry-item");
            when(inboxService.submit(req, 7L)).thenReturn(item);
            assertEquals(200, controller.startSession(req, "s", null).getStatusCode().value());
            verify(inboxService).submit(req, 7L);
            verify(agentOrchestrator).acceptInboxSubmission("retry-item", false);
        }
    }

    @Test
    @DisplayName("dev-board#2537：空白文档的首条消息（空正文 + 空串哈希）不走缓存查找，不回 409")
    void emptyDocumentBodyIsAcceptedWithoutCacheLookup() {
        var cache = new com.checkba.service.ai.InlineContentCache();
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "inlineContentCache", cache);
        // SHA-256 of the empty string: what taskpanes before the fix sent alongside an empty body
        String emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-empty", 7L)).thenReturn(true);
            var item = new com.checkba.model.entity.AgentInboxItem();
            item.setId("empty-item");
            when(inboxService.submit(any(), eq(7L))).thenReturn(item);

            // (body, hash): explicit empty body with its hash; explicit empty body without a hash;
            // hash of the empty string with the body omitted
            String[][] shapes = {{"", emptyHash}, {"", null}, {null, emptyHash}};
            for (String[] shape : shapes) {
                var req = new AiAgentController.AgentChatRequest();
                req.setProjectId(42L);
                req.setConversationId("conv-empty");
                req.setMessage("Draft a demand letter");
                var context = new AiAgentController.ContextItem();
                context.setId("office-current-document");
                context.setInlineContent(shape[0]);
                context.setInlineContentHash(shape[1]);
                req.setActiveContext(context);
                var response = controller.startSession(req, "s", null);
                assertEquals(200, response.getStatusCode().value(),
                        "empty document must be a valid turn: body=" + shape[0] + " hash=" + shape[1]);
                // The inbox must not inherit a hash it would later try to resolve from the body store
                assertEquals(null, req.getActiveContext().getInlineContentHash());
            }
        }
    }

    @Test
    void pendingInboxSnapshotMissReturnsStructuredRetryInsteadOf500() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setMessage("Review document");
        req.setClientRequestId("stable-key");
        var item = new com.checkba.model.entity.AgentInboxItem();
        item.setId("pending-item");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            when(inboxService.submit(req, 7L)).thenReturn(item);
            when(agentOrchestrator.acceptInboxSubmission("pending-item", false))
                    .thenThrow(new com.checkba.service.ai.AgentInboxService.InlineContentUnavailable());
            var response = controller.startSession(req, "s", null);
            assertEquals(409, response.getStatusCode().value());
            assertEquals("INLINE_CONTENT_CACHE_MISS", ((java.util.Map<?, ?>) response.getBody()).get("code"));
            assertEquals(true, ((java.util.Map<?, ?>) response.getBody()).get("retryWithInlineContent"));
            verify(inboxService, never()).receipt(any(), any());
        }
    }

    @Test
    void cacheLookupRequiresOwnershipAndRestoresAllContextsBeforeInbox() throws Exception {
        var cache = new com.checkba.service.ai.InlineContentCache();
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "inlineContentCache", cache);
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setMessage("Review document");
        var active = new AiAgentController.ContextItem();
        active.setId("office-current-document");
        cache.put("conv-1", "合成正文");
        active.setInlineContentHash(cache.hashOf("conv-1"));
        var attachment = new AiAgentController.ContextItem();
        attachment.setId("doc-2");
        cache.put("conv-1", "attachment:doc-2", "合成附件");
        attachment.setInlineContentHash(java.util.HexFormat.of().formatHex(java.security.MessageDigest
                .getInstance("SHA-256").digest("合成附件".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        req.setActiveContext(active);
        req.setContextItems(java.util.List.of(attachment));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(false);
            assertEquals(403, controller.startSession(req, "s", null).getStatusCode().value());
            org.junit.jupiter.api.Assertions.assertNull(active.getInlineContent());
            org.junit.jupiter.api.Assertions.assertNull(attachment.getInlineContent());
            org.mockito.Mockito.verifyNoInteractions(inboxService);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            var item = new com.checkba.model.entity.AgentInboxItem();
            item.setId("hit-item");
            when(inboxService.submit(req, 7L)).thenAnswer(call -> {
                assertEquals("合成正文", req.getActiveContext().getInlineContent());
                assertEquals("合成附件", req.getContextItems().get(0).getInlineContent());
                return item;
            });
            assertEquals(200, controller.startSession(req, "s", null).getStatusCode().value());
            verify(inboxService).submit(req, 7L);
        }
    }

    @Test
    void revokedAccessBetweenSubmissionAndExecutionReturnsForbidden() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setMessage("Queued request");
        var item = new com.checkba.model.entity.AgentInboxItem();
        item.setId("inbox-revoked");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            when(inboxService.submit(req, 7L)).thenReturn(item);
            when(agentOrchestrator.acceptInboxSubmission("inbox-revoked", false))
                    .thenThrow(new SecurityException("无权访问该项目"));

            assertEquals(403, controller.startSession(req, "s", null).getStatusCode().value());
            verify(inboxService, never()).receipt(any(), any());
        }
    }

    /** Server profile: chat starts over the per-user limit are 429 before the inbox; local mode never is. */
    @Test
    void chatStartsOverThePerUserLimitAreRejectedBeforeTheInbox() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L); req.setConversationId("conv-1"); req.setMessage("hi");
        var item = new com.checkba.model.entity.AgentInboxItem(); item.setId("item-1");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            when(inboxService.submit(req, 7L)).thenReturn(item);

            org.springframework.test.util.ReflectionTestUtils.setField(controller, "rateLimiter",
                    new com.checkba.service.UserRateLimiter(false, 1, 300, 20, 120));
            assertEquals(200, controller.startSession(req, "s", null).getStatusCode().value());
            var limited = org.junit.jupiter.api.Assertions.assertThrows(
                    com.checkba.exception.RateLimitedException.class, () -> controller.startSession(req, "s", null));
            var resp = new com.checkba.config.GlobalExceptionHandler().handleRateLimited(limited);
            assertEquals(429, resp.getStatusCode().value());
            assertEquals(String.valueOf(limited.getRetryAfterSeconds()), resp.getHeaders().getFirst("Retry-After"));
            verify(inboxService, org.mockito.Mockito.times(1)).submit(req, 7L);

            org.springframework.test.util.ReflectionTestUtils.setField(controller, "rateLimiter",
                    new com.checkba.service.UserRateLimiter(true, 1, 300, 20, 120));
            for (int i = 0; i < 3; i++) assertEquals(200, controller.startSession(req, "s", null).getStatusCode().value());
        }
    }

    @Test
    void unpaidChatDoesNotEnterInboxOrStartWork() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setMessage("Paid request");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            org.mockito.Mockito.doThrow(com.checkba.service.account.AccountRequired.exception("platform_ai", "Sign in"))
                    .when(chatModelFactory).ensurePaidAccess(7L);
            org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.account.AccountException.class,
                    () -> controller.startSession(req, "s", null));
            // The look at a waiting image confirmation comes first; it reads only and starts nothing.
            org.mockito.Mockito.verify(agentOrchestrator).requireOfficialImageConsent("conv-1", 42L, 7L, "Paid request", req.getAgentMode());
            org.mockito.Mockito.verifyNoMoreInteractions(agentOrchestrator);
            org.mockito.Mockito.verifyNoInteractions(inboxService);
        }
    }

    /** dev-board#2226: what the user asks for by hand is not answered by an earlier failed start. */
    @Test
    void aMessageAndADeckEndTheWaitAfterAFailedStart() {
        var starter = mock(com.checkba.service.pack.LocalServiceStarter.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "starter", starter);
        var chat = new AiAgentController.AgentChatRequest();
        chat.setProjectId(42L); chat.setConversationId("conv"); chat.setMessage("try again");
        var deck = new AiAgentController.PptGenerationRequest();
        deck.setProjectId(42L); deck.setConversationId("conv"); deck.setTopic("Synthetic");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(projectMemberService.hasWritePermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv", 7L)).thenReturn(true);
            var item = new com.checkba.model.entity.AgentInboxItem(); item.setId("item");
            when(inboxService.submit(chat, 7L)).thenReturn(item);
            assertEquals(200, controller.startSession(chat, "s", null).getStatusCode().value());
            var order = org.mockito.Mockito.inOrder(starter, inboxService);
            order.verify(starter).userAsked("pptx-service", "mineru-service", "asr-service");
            order.verify(inboxService).submit(chat, 7L);
            assertEquals(200, controller.performPptGeneration(deck, "s").getStatusCode().value());
            verify(starter).userAsked("pptx-service", "mineru-service");
        }
    }

    @Test
    void pptAccountFailureAfterAcceptanceStillPromptsTheUser() {
        var req = new AiAgentController.PptGenerationRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-ppt");
        req.setTopic("Synthetic");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasWritePermission(42L, 7L)).thenReturn(true);
            org.mockito.Mockito.doThrow(new com.checkba.service.account.AccountException(
                    com.checkba.service.account.AccountException.Kind.CONFLICT, "请充值", "no_credits"))
                    .when(pptxTools).performPptGenerationWithProgress(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
            assertEquals(200, controller.performPptGeneration(req, "s").getStatusCode().value());
            verify(sse, timeout(2000)).send(eq("conv-ppt"), eq("account_action_required"),
                    org.mockito.ArgumentMatchers.argThat(payload -> payload.toString().contains("no_credits")));
        }
    }

    private AiAgentController.SubtaskCancelRequest subtaskReq(String conv, String subtaskId) {
        AiAgentController.SubtaskCancelRequest r = new AiAgentController.SubtaskCancelRequest();
        r.setConversationId(conv);
        r.setSubtaskId(subtaskId);
        return r;
    }

    private AiAgentController.TaskCancelRequest taskReq(String conv, String taskId) {
        AiAgentController.TaskCancelRequest r = new AiAgentController.TaskCancelRequest();
        r.setConversationId(conv);
        r.setTaskId(taskId);
        return r;
    }

    private com.checkba.service.ai.DocumentCheckpointService injectCheckpoints() {
        var checkpoints = mock(com.checkba.service.ai.DocumentCheckpointService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "documentCheckpointService", checkpoints);
        return checkpoints;
    }

    @Test
    @DisplayName("暂停：会话无权 403 且不碰编排器；打中/没打中都回 200 并如实带 paused")
    void pauseAuthAndShape() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(false);
            assertEquals(403, controller.pauseGeneration("conv-1", "s").getStatusCode().value());
            verify(agentOrchestrator, never()).requestPause(any());

            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            when(agentOrchestrator.requestPause("conv-1")).thenReturn(true);
            ResponseEntity<?> hit = controller.pauseGeneration("conv-1", "s");
            assertEquals(200, hit.getStatusCode().value());
            assertEquals(Boolean.TRUE, ((java.util.Map<?, ?>) hit.getBody()).get("paused"));

            when(agentOrchestrator.requestPause("conv-1")).thenReturn(false);
            ResponseEntity<?> miss = controller.pauseGeneration("conv-1", "s");
            assertEquals(200, miss.getStatusCode().value(), "没有活跃轮次不是错误");
            assertEquals(Boolean.FALSE, ((java.util.Map<?, ?>) miss.getBody()).get("paused"));
        }
    }

    @Test
    @DisplayName("撤销本次 AI 修改：无权 403 不碰快照；轮次在跑 409；没有快照 404；成功/部分失败如实回报")
    void undoAuthStatesAndShape() {
        var checkpoints = injectCheckpoints();
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(false);
            assertEquals(403, controller.undoRun("conv-1", "s").getStatusCode().value());
            assertEquals(403, controller.undoStatus("conv-1", "s").getStatusCode().value());
            verify(checkpoints, never()).restoreForUser(any(), any());
            verify(checkpoints, never()).describeCheckpoint(any(), any());

            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            when(agentOrchestrator.hasActiveRun("conv-1")).thenReturn(true);
            ResponseEntity<?> busy = controller.undoRun("conv-1", "s");
            assertEquals(409, busy.getStatusCode().value());
            assertEquals("RUN_ACTIVE", ((java.util.Map<?, ?>) busy.getBody()).get("code"));
            verify(checkpoints, never()).restoreForUser(any(), any());

            when(agentOrchestrator.hasActiveRun("conv-1")).thenReturn(false);
            when(checkpoints.restoreForUser(eq("conv-1"), any())).thenReturn(new com.checkba.service.ai.DocumentCheckpointService.UserRestoreResult(
                    com.checkba.service.ai.DocumentCheckpointService.UserRestoreStatus.NO_CHECKPOINT, null));
            ResponseEntity<?> none = controller.undoRun("conv-1", "s");
            assertEquals(404, none.getStatusCode().value());
            assertEquals("NO_CHECKPOINT", ((java.util.Map<?, ?>) none.getBody()).get("code"));

            when(checkpoints.restoreForUser(eq("conv-1"), any())).thenReturn(new com.checkba.service.ai.DocumentCheckpointService.UserRestoreResult(
                    com.checkba.service.ai.DocumentCheckpointService.UserRestoreStatus.DONE,
                    new com.checkba.service.ai.DocumentCheckpointService.RestoreOutcome(java.util.List.of("A.docx"), java.util.List.of(
                            new com.checkba.service.ai.DocumentCheckpointService.RestoreFailure(2L, "B.docx", "reload failed", false, true)),
                            java.util.List.of(1L))));
            ResponseEntity<?> partial = controller.undoRun("conv-1", "s");
            assertEquals(200, partial.getStatusCode().value());
            var body = (java.util.Map<?, ?>) partial.getBody();
            assertEquals("partial", body.get("status"));
            assertEquals(java.util.List.of("A.docx"), body.get("restored"));
            assertTrue(String.valueOf(body.get("failures")).contains("B.docx"), "失败的文件要点名：" + body);
            assertTrue(String.valueOf(body.get("failures")).contains("unchanged=true"), "文件没变要告诉前端：" + body);
            // dev-board#2604: the next turn is told its edits were undone
            // the partial restore restored A.docx only: the next turn hears about that file only
            verify(agentOrchestrator).noteUserUndo(org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.eq("conv-1"), org.mockito.ArgumentMatchers.eq(java.util.List.of(1L)));

            when(checkpoints.describeCheckpoint(eq("conv-1"), any())).thenReturn(java.util.List.of());
            assertEquals(Boolean.FALSE, ((java.util.Map<?, ?>) controller.undoStatus("conv-1", "s").getBody()).get("available"));
            when(checkpoints.describeCheckpoint(eq("conv-1"), any())).thenReturn(java.util.List.of(java.util.Map.of("fileId", 1L, "name", "A.docx")));
            var status = (java.util.Map<?, ?>) controller.undoStatus("conv-1", "s").getBody();
            assertEquals(Boolean.TRUE, status.get("available"));
            assertTrue(String.valueOf(status.get("files")).contains("A.docx"));
        }
    }

    @Test
    @DisplayName("子任务取消：会话无权 403 且不碰服务；已结束 404；成功 200 且文案只说正在停止")
    void subtaskCancelAuthAndShape() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);

            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(false);
            assertEquals(403, controller.cancelSubtask(subtaskReq("conv-1", "subtask-1"), "s").getStatusCode().value());
            verify(subAgentService, never()).cancel(any(), any());

            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            when(subAgentService.cancel("subtask-1", "conv-1")).thenReturn(false);
            assertEquals(404, controller.cancelSubtask(subtaskReq("conv-1", "subtask-1"), "s").getStatusCode().value());

            when(subAgentService.cancel("subtask-2", "conv-1")).thenReturn(true);
            ResponseEntity<?> ok = controller.cancelSubtask(subtaskReq("conv-1", "subtask-2"), "s");
            assertEquals(200, ok.getStatusCode().value());
            String body = String.valueOf(ok.getBody());
            assertTrue(body.contains("正在停止"), "只承诺正在停止（打不断在途 LLM 调用）：" + body);
            assertFalse(body.contains("已停止"), "不许谎报已停止：" + body);
        }
    }

    @Test
    @DisplayName("后台任务取消：同款鉴权与返回形状，会话归属校验下推给服务")
    void backgroundTaskCancelAuthAndShape() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);

            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(false);
            assertEquals(403, controller.cancelBackgroundTask(taskReq("conv-1", "t-1"), "s").getStatusCode().value());
            verify(backgroundTaskService, never()).cancelTask(any(), any());

            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);
            when(backgroundTaskService.cancelTask("t-1", "conv-1")).thenReturn(false);
            assertEquals(404, controller.cancelBackgroundTask(taskReq("conv-1", "t-1"), "s").getStatusCode().value());

            when(backgroundTaskService.cancelTask("t-2", "conv-1")).thenReturn(true);
            assertEquals(200, controller.cancelBackgroundTask(taskReq("conv-1", "t-2"), "s").getStatusCode().value());
        }
    }

    /**
     * 修既存缺陷：/ppt/generate 的 runAsync 原来把整段成功文本丢掉，
     * 文件生成了但历史里一个字都没有——主 Agent 下一轮不知道这个文件存在。
     * 落库用契约 D：content 给模型（带 fileId 等细节），displayContent 给用户一句人话。
     */
    @Test
    @DisplayName("PPT 生成成功后落一条 ASSISTANT 消息：content 带细节、displayContent 是人话")
    void pptSuccessPersistsAssistantMessage() {
        String toolOutput = "PPTX 生成成功！\n- 文件名: 尽调汇报.pptx\n- 页数: 12\n- 文件 ID: 88\n"
                + "**页面修改**: 可以使用以下工具进行修改：\n- pptx_edit_page: 用自然语言修改页面";
        when(pptxTools.performPptGenerationWithProgress(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyBoolean())).thenReturn(toolOutput);

        AiAgentController.PptGenerationRequest req = new AiAgentController.PptGenerationRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setFileName("尽调汇报.pptx");
        req.setTopic("某公司股权尽调汇报");

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasWritePermission(eq(42L), anyLong())).thenReturn(true);

            assertEquals(200, controller.performPptGeneration(req, "s").getStatusCode().value());

            ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
            ArgumentCaptor<String> display = ArgumentCaptor.forClass(String.class);
            // 生成跑在 runAsync 上，用 timeout 等它落库
            verify(messageService, timeout(5000)).saveMessage(eq("42"), eq(7L), eq("conv-1"),
                    eq("ASSISTANT"), content.capture(), display.capture());
            assertEquals(toolOutput, content.getValue(), "模型看的那份必须是原样全文（fileId 等细节在里面）");
            assertTrue(display.getValue().contains("尽调汇报.pptx"), "用户看的那份要点名文件：" + display.getValue());
            assertFalse(display.getValue().contains("pptx_edit_page"), "用户气泡里不该出现工具名：" + display.getValue());
        }
    }

    @Test
    @DisplayName("PPT 因重名换了名字：给用户看的那句写实际文件名")
    void pptSavedUnderAnotherNameTellsTheUser() {
        String note = "“尽调汇报.pptx”这个名字已被占用，这次存成了“尽调汇报 (1).pptx”，原来的文件没有改动。";
        when(pptxTools.performPptGenerationWithProgress(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyBoolean())).thenReturn("PPTX 生成成功！\n- 文件名: 尽调汇报 (1).pptx\n"
                + com.checkba.service.ai.tools.PptxTools.RENAMED_LINE + note + "\n- 其他");

        AiAgentController.PptGenerationRequest req = new AiAgentController.PptGenerationRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setFileName("尽调汇报.pptx");

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasWritePermission(eq(42L), anyLong())).thenReturn(true);

            controller.performPptGeneration(req, "s");

            ArgumentCaptor<String> display = ArgumentCaptor.forClass(String.class);
            verify(messageService, timeout(5000)).saveMessage(eq("42"), eq(7L), eq("conv-1"),
                    eq("ASSISTANT"), any(), display.capture());
            assertEquals("已生成 PPT。" + note + "可以直接打开，也可以让我继续修改。", display.getValue());
        }
    }

    @Test
    @DisplayName("PPT 没生成：马上推 ppt_generation_result（failed + 原因代码），不只落库")
    void pptFailureIsPushedToTheChatAtOnce() {
        when(pptxTools.performPptGenerationWithProgress(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyBoolean())).thenReturn("错误：PPTX 生成失败: Image generation failed (kind=model_unavailable)");
        AiAgentController.PptGenerationRequest req = new AiAgentController.PptGenerationRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setTopic("t");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasWritePermission(eq(42L), anyLong())).thenReturn(true);
            controller.performPptGeneration(req, "s");
            ArgumentCaptor<String> data = ArgumentCaptor.forClass(String.class);
            verify(sse, timeout(5000)).send(eq("conv-1"), eq("ppt_generation_result"), data.capture());
            var json = cn.hutool.json.JSONUtil.parseObj(data.getValue());
            assertEquals("failed", json.getStr("status"));
            assertEquals("IMAGE_MODEL_UNAVAILABLE", json.getStr("code"));
            assertTrue(json.isNull("fileId"), "no file for a failed run: " + data.getValue());
            assertEquals(42L, json.getLong("projectId"));
            assertFalse(json.getBool("retryOf"));
        }
    }

    @Test
    @DisplayName("部分生成：历史里那句是按界面语言写的缺页说明，不是给模型看的工具原文")
    void partialDeckHistoryLineIsTheLocalisedSentence() {
        String tool = "PPTX 部分生成：计划 5 页，其中 3 页没做出来（第 1、2、5 页），文件里实际 2 页。可以只重新生成缺的页，已有的页不重做。\n"
                + "- 计划页数: 5\n- 缺失页: 1,2,5\n- 文件名: 汇报.pptx\n- 页数: 2\n- 文件 ID: 88\n";
        when(pptxTools.performPptGenerationWithProgress(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyBoolean())).thenReturn(tool);
        AiAgentController.PptGenerationRequest req = new AiAgentController.PptGenerationRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-3");
        req.setTopic("t");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasWritePermission(eq(42L), anyLong())).thenReturn(true);
            controller.performPptGeneration(req, "s");
            ArgumentCaptor<String> display = ArgumentCaptor.forClass(String.class);
            verify(messageService, timeout(5000)).saveMessage(eq("42"), eq(7L), eq("conv-3"),
                    eq("ASSISTANT"), eq(tool), display.capture());
            assertEquals(com.checkba.service.ai.PptOutcome.partialDisplay(tool), display.getValue());
            ArgumentCaptor<String> data = ArgumentCaptor.forClass(String.class);
            verify(sse, timeout(5000)).send(eq("conv-3"), eq("ppt_generation_result"), data.capture());
            assertEquals("partial", cn.hutool.json.JSONUtil.parseObj(data.getValue()).getStr("status"));
        }
    }

    @Test
    @DisplayName("PPT 生成中途抛异常：也推 failed，界面不能停在「正在生成」")
    void pptCrashIsStillPushed() {
        when(pptxTools.performPptGenerationWithProgress(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyBoolean())).thenThrow(new IllegalStateException("boom"));
        AiAgentController.PptGenerationRequest req = new AiAgentController.PptGenerationRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-2");
        req.setTopic("t");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasWritePermission(eq(42L), anyLong())).thenReturn(true);
            controller.performPptGeneration(req, "s");
            ArgumentCaptor<String> data = ArgumentCaptor.forClass(String.class);
            verify(sse, timeout(5000)).send(eq("conv-2"), eq("ppt_generation_result"), data.capture());
            assertEquals("UNKNOWN", cn.hutool.json.JSONUtil.parseObj(data.getValue()).getStr("code"));
        }
    }

    @Test
    @DisplayName("PPT 生成失败也落库：显示文案取首行可读中文，细节仍留给模型")
    void pptFailurePersistsReadableFirstLine() {
        String toolOutput = "PPTX 生成失败: pptx-service 返回 500\n堆栈细节若干";
        when(pptxTools.performPptGenerationWithProgress(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyBoolean())).thenReturn(toolOutput);

        AiAgentController.PptGenerationRequest req = new AiAgentController.PptGenerationRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setTopic("某公司股权尽调汇报");

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasWritePermission(eq(42L), anyLong())).thenReturn(true);

            controller.performPptGeneration(req, "s");

            ArgumentCaptor<String> display = ArgumentCaptor.forClass(String.class);
            verify(messageService, timeout(5000)).saveMessage(eq("42"), eq(7L), eq("conv-1"),
                    eq("ASSISTANT"), eq(toolOutput), display.capture());
            assertEquals("PPTX 生成失败: pptx-service 返回 500", display.getValue());
        }
    }

    /**
     * 修既存缺陷：message="" 能过 POST /chat 落库，此后 ContextAssemblerService 每次回放历史
     * 都会在这条空内容消息上抛 langchain4j 的 IllegalArgumentException，该 conversationId
     * 永久报废、用户只能新建会话。入口必须在污染会话之前挡下空白 message。
     */
    @Test
    @DisplayName("空白 message 在入口被拒绝（400），不落任何库、不起任何轮次")
    void blankMessageRejectedBeforeOrchestration() {
        AiAgentController.AgentChatRequest req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setMessage("   "); // 纯空白，trim 后为空

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);

            ResponseEntity<?> resp = controller.startSession(req, "s", null);

            assertEquals(400, resp.getStatusCode().value());
            assertTrue(String.valueOf(resp.getBody()).contains("消息内容不能为空"), String.valueOf(resp.getBody()));
            verify(agentOrchestrator, never()).handleUserMessage(any(), any());
        }
    }

    @Test
    @DisplayName("null message 同样在入口被拒绝（400）")
    void nullMessageRejectedBeforeOrchestration() {
        AiAgentController.AgentChatRequest req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        // message 未设置，保持 null

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);

            ResponseEntity<?> resp = controller.startSession(req, "s", null);

            assertEquals(400, resp.getStatusCode().value());
            verify(agentOrchestrator, never()).handleUserMessage(any(), any());
        }
    }

    @Test
    @DisplayName("/chat 先持久化 inbox，再返回可区分 pending/applied 的 receipt")
    void chatReturnsDurableReceipt() {
        AiAgentController.AgentChatRequest req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L);
        req.setConversationId("conv-1");
        req.setMessage("继续核对");
        req.setClientRequestId("client-1");
        com.checkba.model.entity.AgentInboxItem item = new com.checkba.model.entity.AgentInboxItem();
        item.setId("message-1");
        item.setState("pending");
        item.setSubmissionMode("queue");
        when(inboxService.submit(req, 7L)).thenReturn(item);
        when(agentOrchestrator.acceptInboxSubmission("message-1", false)).thenReturn("run-1");
        when(inboxService.receipt(item, "run-1")).thenReturn(
                new com.checkba.service.ai.AgentInboxService.Receipt(
                        "accepted", "message-1", "run-1", "queue", "pending"));

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-1", 7L)).thenReturn(true);

            ResponseEntity<?> response = controller.startSession(req, "s", null);

            assertEquals(200, response.getStatusCode().value());
            com.checkba.service.ai.AgentInboxService.Receipt receipt =
                    (com.checkba.service.ai.AgentInboxService.Receipt) response.getBody();
            assertEquals("accepted", receipt.status());
            assertEquals("pending", receipt.state());
            verify(inboxService).submit(req, 7L);
            verify(agentOrchestrator).acceptInboxSubmission("message-1", false);
        }
    }
    @Test void clientCannotEnterProjectWideAiToolsEvenWithMembership() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L); req.setConversationId("client-conv"); req.setMessage("Read private files");
        when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
        when(fileAccess.isClient(42L, 7L)).thenReturn(true);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            var response = controller.startSession(req, "s", null);
            org.junit.jupiter.api.Assertions.assertEquals(403, response.getStatusCode().value());
            org.junit.jupiter.api.Assertions.assertTrue(response.getBody().toString()
                    .contains(com.checkba.service.ProjectFileAccessService.UNAVAILABLE_MESSAGE));
            org.mockito.Mockito.verifyNoInteractions(agentOrchestrator, inboxService, chatModelFactory);
        }
    }


    @Test
    @DisplayName("交办运行的 assignment 会话只由服务端签发：客户端点名它发消息 / 连流一律 400，不点名也接不上（409）")
    void assignmentScopeIsRefusedFromClients() {
        var req = new AiAgentController.AgentChatRequest();
        req.setProjectId(42L); req.setConversationId("conv-assignment"); req.setMessage("hi");
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            when(projectMemberService.hasReadPermission(42L, 7L)).thenReturn(true);
            when(messageService.canUseConversation("conv-assignment", 7L)).thenReturn(true);
            when(messageService.conversationScopeOf("conv-assignment")).thenReturn("assignment");
            req.setConversationScope("assignment");
            assertEquals(400, controller.startSession(req, "s", null).getStatusCode().value());
            assertEquals(400, controller.connect("conv-assignment", "s", null, null,
                    new org.springframework.mock.web.MockHttpServletResponse(), "assignment").getStatusCode().value());
            req.setConversationScope(null);
            assertEquals(409, controller.startSession(req, "s", null).getStatusCode().value());
            org.mockito.Mockito.verifyNoInteractions(sse, inboxService, agentOrchestrator);
        }
    }
}
