// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.controller.AuthController;
import com.checkba.controller.ai.AiAgentController.AgentChatRequest;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountRequired;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 每一条拒绝各一个测试，状态码与中英文案逐字钉住（dev-board#1918）。 */
@DisplayName("项目对话收消息前的检查")
class ChatTurnGuardTest {

    private static final long PROJECT = 42L;
    private static final long USER = 7L;
    private static final String CONV = "conv-1";

    private ProjectMemberService members;
    private ProjectFileAccessService fileAccess;
    private ProjectAiMessageService messages;
    private ChatModelFactory models;
    private AgentOrchestrator orchestrator;
    private ChatTurnGuard guard;
    private AgentChatRequest request;

    @BeforeEach
    void allowedByDefault() {
        members = mock(ProjectMemberService.class);
        fileAccess = mock(ProjectFileAccessService.class);
        messages = mock(ProjectAiMessageService.class);
        models = mock(ChatModelFactory.class);
        orchestrator = mock(AgentOrchestrator.class);
        guard = new ChatTurnGuard(members, fileAccess, messages, models, orchestrator);
        when(members.hasReadPermission(PROJECT, USER)).thenReturn(true);
        when(messages.canUseConversation(CONV, USER)).thenReturn(true);
        request = new AgentChatRequest();
        request.setProjectId(PROJECT);
        request.setConversationId(CONV);
        request.setMessage("hello");
        request.setModel("some/model");
    }

    private void assertRefused(int status, String zh, String en) {
        AppLanguageScope.run("zh-CN", () ->
                assertEquals(new ChatTurnGuard.Refusal(status, zh), guard.refusal(request, USER)));
        AppLanguageScope.run("en-US", () ->
                assertEquals(new ChatTurnGuard.Refusal(status, en), guard.refusal(request, USER)));
        verifyNoInteractions(models, orchestrator);
    }

    @Test
    void allowedTurnPasses() {
        assertNull(guard.refusal(request, USER));
        guard.requireConsentAndPayment(request, USER);
    }

    @Test
    void missingProject() {
        request.setProjectId(null);
        assertRefused(403, "无权访问该项目", "You do not have access to this project");
    }

    @Test
    void noReadPermission() {
        when(members.hasReadPermission(PROJECT, USER)).thenReturn(false);
        assertRefused(403, "无权访问该项目", "You do not have access to this project");
    }

    @Test
    void clientMember() {
        when(fileAccess.isClient(PROJECT, USER)).thenReturn(true);
        assertRefused(403, ProjectFileAccessService.UNAVAILABLE_MESSAGE, ProjectFileAccessService.UNAVAILABLE_MESSAGE);
    }

    @Test
    void someoneElsesConversation() {
        when(messages.canUseConversation(CONV, USER)).thenReturn(false);
        assertRefused(403, "无权操作该会话", "You do not have permission for this conversation");
    }

    @Test
    void conversationOfAnotherProject() {
        when(messages.isConversationOfAnotherProject(CONV, PROJECT)).thenReturn(true);
        assertRefused(403, "该对话属于另一个项目，请在原项目中继续",
                "This conversation belongs to another project; continue it there");
    }

    @Test
    void unknownScope() {
        request.setConversationScope("assignment");
        assertRefused(400, "不支持的会话类型", "Unsupported conversation scope");
    }

    @Test
    void litigationVisualConversation() {
        when(messages.conversationScopeOf(CONV)).thenReturn("litigation-visual");
        assertRefused(409, "请在诉讼可视化中继续此对话", "Continue this conversation in Litigation Visualization");
        request.setConversationScope("litigation-visual");
        assertNull(guard.refusal(request, USER));
    }

    @Test
    void mirroredConversation() {
        when(messages.isMirroredConversation(CONV)).thenReturn(true);
        assertRefused(409, "插件同步的会话为只读，请「另起分支」后继续",
                "Plugin-synced conversations are read-only; fork it to continue");
    }

    @Test
    void emptyMessage() {
        for (String message : new String[]{null, "", " \n\t"}) {
            request.setMessage(message);
            assertRefused(400, "消息内容不能为空", "Message cannot be empty");
        }
    }

    @Test
    void missingConsentStopsBeforePayment() {
        var refused = new AccountException(AccountException.Kind.CONFLICT, "consent", CrossBorderConsentService.REASON);
        doThrow(refused).when(models).requireConsentForModel(USER, "some/model");
        assertSame(refused, assertThrows(AccountException.class, () -> guard.requireConsentAndPayment(request, USER)));
        verify(models, never()).ensurePaidAccess(any());
        verifyNoInteractions(orchestrator);
    }

    @Test
    void missingOfficialImageConsentStopsBeforePayment() {
        var refused = new AccountException(AccountException.Kind.CONFLICT, "image consent", CrossBorderConsentService.REASON);
        doThrow(refused).when(orchestrator)
                .requireOfficialImageConsent(CONV, PROJECT, USER, "hello", request.getAgentMode());
        assertSame(refused, assertThrows(AccountException.class, () -> guard.requireConsentAndPayment(request, USER)));
        verify(models, never()).ensurePaidAccess(any());
    }

    @Test
    void unpaid() {
        var refused = AccountRequired.exception("platform_ai", "Sign in");
        doThrow(refused).when(models).ensurePaidAccess(USER);
        assertSame(refused, assertThrows(AccountException.class, () -> guard.requireConsentAndPayment(request, USER)));
        InOrder order = inOrder(models, orchestrator);
        order.verify(models).requireConsentForModel(USER, "some/model");
        order.verify(orchestrator).requireOfficialImageConsent(CONV, PROJECT, USER, "hello", request.getAgentMode());
        order.verify(models).ensurePaidAccess(USER);
    }

    @Test
    @DisplayName("dev-board#2990：只有能用这个会话的人才算「本人在问 AI」")
    void personAsksOnlyAfterTheConversationIsTheirs() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            when(messages.canUseConversation(CONV, USER)).thenReturn(false);
            guard.refusal(request, USER);
            auth.verify(() -> AuthController.personAsks(USER), never());
            when(messages.canUseConversation(CONV, USER)).thenReturn(true);
            guard.refusal(request, USER);
            auth.verify(() -> AuthController.personAsks(USER));
        }
    }
}
