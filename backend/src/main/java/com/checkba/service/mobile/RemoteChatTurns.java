// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.config.AiModelProperties;
import com.checkba.controller.ai.AiAgentController.AgentChatRequest;
import com.checkba.model.entity.AgentInboxItem;
import com.checkba.model.entity.AgentRunRecord;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.AgentInboxItemRepository;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.account.AccountException;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ChatTurnGuard;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.ai.MobileChatText;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.checkba.service.mobile.RemoteAccessException.*;

/**
 * 手机、网页发来的消息在电脑上怎么收下（dev-board#1918）。远程消息只从 {@link #start} 进收件箱，不要另开入口。
 *
 * <p>分三步，由 {@link RemoteDeviceService#handle} 依次调用：{@link #prepare} 只查本机；{@link #checkAccount} 要联网，
 * 不能拿着锁；{@link #start} 重新拿锁，把 prepare 查过的全部再查一遍才收下。请求只由这里新建，线上的字段逐个抄，
 * 只读标记由 {@link RemoteTurnPolicy#prepare} 写。不等 AI 回答。日志不写内容。
 */
@Service
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
class RemoteChatTurns {

    static final String KEY_PREFIX = "remote-";

    /** 一条要收下的消息。questionId 为空 = 全新的消息。 */
    static final class Turn {
        private final Long userId;
        private final Long projectId;
        private final String requested;
        private final String questionId;
        private final String text;
        private final String key;
        private AgentChatRequest request;
        private AgentInboxItem earlier;
        private boolean accountChecked;

        /** requested 为空 = 新开一段对话。 */
        Turn(Long userId, Long projectId, String requested, String questionId, String text, String requestId) {
            this.userId = userId;
            this.projectId = projectId;
            this.requested = requested;
            this.questionId = questionId;
            this.text = text;
            this.key = KEY_PREFIX + requestId;
        }

        /** 同一编号以前收下过：不再查账户，直接回上次的结果。 */
        boolean resent() {
            return earlier != null;
        }
    }

    /** 这段对话停在等人的一步。onComputer = 只能在电脑上处理（确认、付款、审批）。 */
    record Waiting(String id, String text, List<String> options, boolean multiple, boolean onComputer, MobileChatText.Question question) {

        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("text", text);
            m.put("options", options);
            m.put("multiple", multiple);
            m.put("onComputer", onComputer);
            return m;
        }
    }

    private final RemoteTurnPolicy policy;
    private final ChatTurnGuard guard;
    private final ConversationIssuanceService issuance;
    private final ProjectAiMessageService messages;
    private final AgentInboxService inbox;
    private final AgentInboxItemRepository inboxRows;
    private final AgentOrchestrator orchestrator;
    private final AgentRunStateService runStates;
    private final AgentRunRecordRepository runRecords;
    private final ChatModelFactory models;

    // ---------------------------------------------------------------- 对话

    /**
     * 须是本人在这个项目里的普通对话；刚由 {@link #prepare} 签发、第一条还没落库的，按签发登记认。
     * 用过「只用本机 AI」笔记的对话不经远程（dev-board#3009），当作没有。
     */
    void requireConversation(Long userId, Long projectId, String conversation) {
        boolean mine = messages.isConversationOwnedBy(conversation, userId)
                || userId.equals(issuance.ownerOf(conversation)) && Objects.equals(projectId, issuance.projectOf(conversation));
        if (!mine || messages.isConversationOfAnotherProject(conversation, projectId) || messages.conversationScopeOf(conversation) != null
                || messages.localOnly(conversation)) {
            throw new RemoteAccessException(CONVERSATION_GONE);
        }
    }

    /** 此刻在等人的那一步，没有为 null。last 是最后一条消息；调用方先确认没有在跑。 */
    Waiting waiting(Long userId, Long projectId, String conversation, ProjectAiMessage last) {
        if (last == null || !"ASSISTANT".equals(last.getRole())) return null;
        String status = runStates.statusName(conversation);
        if (status == null) status = runRecords.findByConversationId(conversation).map(AgentRunRecord::getStatus).orElse(null);
        // 提问自己的编号是模型写的，会重复；用消息编号，旧提问的回答才不会落到新提问上
        String id = "q" + last.getId();
        if (AgentRunStateService.RunStatus.AWAITING_APPROVAL.name().equals(status)) {
            return new Waiting(id, MobileChatText.confirmOnDesktop(), List.of(), false, true, null);
        }
        if (!AgentRunStateService.RunStatus.AWAITING_INPUT.name().equals(status)) return null;
        MobileChatText.Question q = MobileChatText.question(last.getContent());
        if (q == null) return null;
        // 长得像确认卡的也算：宁可多请人到电脑上点一次
        boolean onComputer = q.confirm() || OfficialImageConfirmation.isDesktopOnlyConfirm(q.confirmKind())
                || inbox.awaitingTool(conversation, projectId, userId, q.id()) != null;
        return new Waiting(id, q.text(), onComputer ? List.of() : List.copyOf(q.options()), q.multiSelect(), onComputer, q);
    }

    // ---------------------------------------------------------------- 收消息

    /** 第一步：只查本机，不改任何东西（新对话只签发编号）。 */
    void prepare(Turn turn) {
        turn.earlier = earlier(turn);
        if (turn.earlier != null) return;
        AgentChatRequest request = new AgentChatRequest();
        request.setProjectId(turn.projectId);
        request.setConversationId(turn.requested != null ? turn.requested : issuance.issue(turn.userId, turn.projectId));
        request.setMessage(turn.text);
        request.setClientRequestId(turn.key);
        request.setSubmissionMode(AgentInboxService.QUEUE);
        // 本地 Ollama 没有带工具的流式接口，桌面上也只给「问答」
        request.setMode(models.resolveProvider() == AiModelProperties.Provider.OLLAMA || models.ownAccountAskOnly() ? "ASK" : "AGENT");
        request.setModel(model(turn.userId));
        request.setAppLanguage(LangText.localeCode());
        turn.request = policy.prepare(request);
        turn.request.setRemoteQuestionId(turn.questionId);
        check(turn);
    }

    /** 第二步：同意条款与付费。可能联网，不要拿着锁调用。远程不出同意和付款的界面，只请人到电脑上处理。 */
    void checkAccount(Turn turn) {
        try {
            guard.requireConsentAndPayment(turn.request, turn.userId);
        } catch (AccountException e) {
            throw new RemoteAccessException(e.getKind() == AccountException.Kind.NETWORK ? COMPUTER_NOT_READY : ACCOUNT_ON_COMPUTER);
        } catch (RuntimeException e) {
            log.warn("远程访问：核对账户失败 type={}", e.getClass().getSimpleName());
            throw new RemoteAccessException(COMPUTER_NOT_READY);
        }
        turn.accountChecked = true;
    }

    /** 第三步：收下并起跑，立即返回。只由 {@link RemoteDeviceService} 的 execute 调用。 */
    Map<String, Object> start(Turn turn, RelayDeadline deadline) {
        // 查账户的时候，同一编号的另一次可能已经收下了
        if (turn.earlier == null) turn.earlier = earlier(turn);
        if (turn.earlier != null) {
            String conversation = turn.earlier.getConversationId();
            synchronized (inbox.conversationLock(conversation)) {
                // 收下以后这段对话才用到「只用本机 AI」的笔记：不起跑，也不留着以后跑（已经跑过的不受影响）
                if (messages.localOnly(conversation)) {
                    inbox.discardUnstarted(turn.earlier.getId());
                    throw new RemoteAccessException(CONVERSATION_GONE);
                }
                // 上次存下了、还没起跑电脑就关了
                if (AgentInboxService.isPending(inbox.require(turn.earlier.getId())) && !orchestrator.hasActiveRun(conversation)) {
                    deadline.check();
                    begin(turn.earlier);
                }
            }
            return receipt(conversation);
        }
        if (!turn.accountChecked) throw new IllegalStateException("Account not checked");
        String conversation = turn.request.getConversationId();
        synchronized (inbox.conversationLock(conversation)) {
            check(turn);
            deadline.check();
            AgentInboxItem item = inbox.submit(turn.request, turn.userId);
            if (deadline.expired()) { // 刚存下就睡着了：作废并让出编号，手机重发时才不会跑两轮
                inbox.discardUnstarted(item.getId());
                throw MobileAssistantRelayException.expired();
            }
            begin(item);
        }
        return receipt(conversation);
    }

    /** 正在回答的停下来；没有在回答的回 false。 */
    Map<String, Object> stop(String conversation) {
        return Map.of("stopped", orchestrator.setCancelled(conversation));
    }

    /** 会变的都在这里查，prepare 和 start 各一次。 */
    private void check(Turn turn) {
        AgentChatRequest request = turn.request;
        String conversation = request.getConversationId();
        requireConversation(turn.userId, turn.projectId, conversation);
        if (orchestrator.hasActiveRun(conversation)) throw new RemoteAccessException(AI_BUSY);
        List<ProjectAiMessage> rows = messages.listByConversationIdPage(conversation, null, 1);
        Waiting waiting = waiting(turn.userId, turn.projectId, conversation, rows.isEmpty() ? null : rows.get(0));
        if (waiting != null && waiting.onComputer()) throw new RemoteAccessException(ANSWER_ON_COMPUTER);
        // 有提问在等而没说是回答它、或回答的不是现在这一个：手机看到的已经旧了
        if (!Objects.equals(turn.questionId, waiting == null ? null : waiting.id())) throw new RemoteAccessException(CONVERSATION_CHANGED);
        if (waiting != null) {
            request.setMessage(waiting.question().answer(turn.text));
            request.setDisplayText(turn.text);
        }
        ChatTurnGuard.Refusal refusal = guard.refusal(request, turn.userId);
        if (refusal != null) throw new RemoteAccessException(refusal.status() == 409 ? CONVERSATION_READ_ONLY : CONVERSATION_GONE);
    }

    /** 同一编号以前收下的那条；编号相同、内容不同的拒绝。 */
    private AgentInboxItem earlier(Turn turn) {
        AgentInboxItem row = inboxRows.findFirstByUserIdAndProjectIdAndClientRequestId(turn.userId, turn.projectId, turn.key).orElse(null);
        if (row == null) return null;
        String text = row.getDisplayText() != null ? row.getDisplayText() : row.getMessage();
        if (!turn.text.equals(text) || !Objects.equals(turn.questionId, inbox.requestMetadataOf(row).getRemoteQuestionId())
                || turn.requested != null && !turn.requested.equals(row.getConversationId())) {
            throw new RemoteAccessException(MESSAGE_ID_REUSED);
        }
        return row;
    }

    /** 交给编排器，立即返回。emitApplied：电脑上正开着这段对话的话，那边也看得到这一条。 */
    private void begin(AgentInboxItem item) {
        String run;
        try {
            run = orchestrator.acceptInboxSubmission(item.getId(), true);
        } catch (RuntimeException e) {
            log.warn("远程访问：消息没能起跑 type={}", e.getClass().getSimpleName());
            run = null;
        }
        if (run == null) { // null = 电脑上的程序正在重启
            inbox.discardUnstarted(item.getId());
            throw new RemoteAccessException(COMPUTER_NOT_READY);
        }
    }

    private static Map<String, Object> receipt(String conversation) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("conversationId", conversation);
        out.put("accepted", true);
        return out;
    }

    /** 本人在电脑上最近一次对话用的模型；从没发过时是智能模式。 */
    private String model(Long userId) {
        for (AgentInboxItem row : inboxRows.findRecentChatInput(userId, PageRequest.of(0, 1))) {
            try {
                String model = inbox.requestMetadataOf(row).getModel();
                if (model != null && !model.isBlank()) return model;
            } catch (IllegalStateException unreadable) {
                // 读不出就用智能模式
            }
        }
        return "auto";
    }
}
