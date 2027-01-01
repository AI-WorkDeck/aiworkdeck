// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.controller.AuthController;
import com.checkba.controller.ai.AiAgentController.AgentChatRequest;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * 项目对话收下一条消息之前的检查（dev-board#1918），各入口共用。
 *
 * <p>先 {@link #refusal}，再 {@link #requireConsentAndPayment}，都过了才能 {@code AgentInboxService.submit}：
 * 收件箱自己不查这些。第二步可能联网，不要拿着锁调用。
 *
 * <p>这里没有查、由入口负责的：
 * <ul>
 * <li>登录与限频；userId 必须是已登录用户。</li>
 * <li>「接着写」（{@code continueTurn}）能不能接；不支持的入口要保证请求里没有。</li>
 * <li>助理是不是已经删除（助理工作区里的对话）。</li>
 * <li>随请求带来的内联正文：大小、哈希、缓存失效。</li>
 * <li>没有消息、也没有登记过的对话编号会放行：不该由客户端自造编号的入口要自己核对归属。</li>
 * </ul>
 * 手机、网页远程发来的消息只有一个入口：{@code service.mobile.RemoteChatTurns}；谁能直接收消息由
 * {@code InboxSubmitCallersTest} 守着。
 */
@Service
@RequiredArgsConstructor
public class ChatTurnGuard {

    /** 拒绝：HTTP 状态码 + 给用户看的话。 */
    public record Refusal(int status, String message) {}

    private final ProjectMemberService projectMemberService;
    private final ProjectFileAccessService fileAccess;
    private final ProjectAiMessageService messageService;
    private final ChatModelFactory chatModelFactory;
    private final AgentOrchestrator agentOrchestrator;

    /** @return null = 可以继续 */
    public Refusal refusal(AgentChatRequest request, Long userId) {
        if (request.getProjectId() == null || !projectMemberService.hasReadPermission(request.getProjectId(), userId)) {
            return new Refusal(403, LangText.of("无权访问该项目", "You do not have access to this project"));
        }
        // The full workbench includes project-wide disk and Python tools. Customers use the
        // DD/IM file access paths; a file-level grant does not grant this staff tool workspace.
        if (fileAccess.isClient(request.getProjectId(), userId)) {
            return new Refusal(403, ProjectFileAccessService.UNAVAILABLE_MESSAGE);
        }
        if (!messageService.canUseConversation(request.getConversationId(), userId)) {
            return new Refusal(403, LangText.of("无权操作该会话", "You do not have permission for this conversation"));
        }
        AuthController.personAsks(userId);
        // 会话只在它所属的项目里续写（dev-board#2094）：项目读权限 + 会话作者两道闸都过了，
        // 也不能把项目 A 的会话带到项目 B 里接着跑
        if (messageService.isConversationOfAnotherProject(request.getConversationId(), request.getProjectId())) {
            return new Refusal(403, LangText.of("该对话属于另一个项目，请在原项目中继续",
                    "This conversation belongs to another project; continue it there"));
        }
        String scope;
        try {
            scope = ConversationIssuanceService.normalizeScope(request.getConversationScope());
        } catch (IllegalArgumentException e) {
            return new Refusal(400, e.getMessage());
        }
        if (!Objects.equals(scope, messageService.conversationScopeOf(request.getConversationId()))) {
            return new Refusal(409, LangText.of("请在诉讼可视化中继续此对话",
                    "Continue this conversation in Litigation Visualization"));
        }
        // 插件镜像会话只读（dev-board#298）：镜像那头（插件端）还在续写同一条时间线，
        // 桌面端直接续写会双头交错。前端已把输入区换成「另起分支继续」，这里是防旁路的
        // 服务端护栏——续聊必须走 fork（POST /api/ai/conversation/{id}/fork）。
        if (messageService.isMirroredConversation(request.getConversationId())) {
            return new Refusal(409, LangText.of("插件同步的会话为只读，请「另起分支」后继续",
                    "Plugin-synced conversations are read-only; fork it to continue"));
        }
        // message 为空/纯空白必须在入口拒绝：一旦落库，ContextAssemblerService 回放历史时
        // langchain4j 的 UserMessage.from(text) 会对空白文本抛异常——存量脏数据已经在
        // ContextAssemblerService 里加了容错，但新请求应该在这里就被挡下，不该先污染会话。
        if (request.getMessage() == null || request.getMessage().isBlank()) {
            return new Refusal(400, LangText.of("消息内容不能为空", "Message cannot be empty"));
        }
        return null;
    }

    /** 同意条款与付费检查；不通过时抛 {@link com.checkba.service.account.AccountException}。 */
    public void requireConsentAndPayment(AgentChatRequest request, Long userId) {
        chatModelFactory.requireConsentForModel(userId, request.getModel());
        // 用着自己的账户、点了「用官方 AI 这一次」：同意要在收下这条消息之前问，同意后原样重发就能接上
        agentOrchestrator.requireOfficialImageConsent(request.getConversationId(), request.getProjectId(), userId,
                request.getMessage(), request.getAgentMode());
        chatModelFactory.ensurePaidAccess(userId);
    }
}
