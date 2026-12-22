// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.service.LangText;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import org.springframework.stereotype.Component;

import java.util.List;

/** 助理自有工作区里正在跑的对话（dev-board#2588）。 */
@Component
public class AssistantChats {
    /** 停止会掐断模型请求；正在执行的那个工具要跑完，所以等得到、但不无限等。 */
    static final long STOP_WAIT_MS = 15_000;

    private final AgentOrchestrator orchestrator;
    private final AgentInboxService inbox;

    public AssistantChats(AgentOrchestrator orchestrator, AgentInboxService inbox) {
        this.orchestrator = orchestrator;
        this.inbox = inbox;
    }

    /** 停掉这个工作区里在跑的每一轮（排着队的也不再起跑），等到都收尾了才返回；停不下来就报错，什么都不删。 */
    public void stop(Long homeProjectId) {
        stop(homeProjectId, STOP_WAIT_MS);
    }

    void stop(Long homeProjectId, long waitMs) {
        long deadline = System.nanoTime() + waitMs * 1_000_000;
        for (List<String> running; !(running = orchestrator.activeConversationIds(homeProjectId)).isEmpty(); ) {
            running.forEach(this::cancel);
            if (System.nanoTime() >= deadline) throw busy();
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw busy();
            }
        }
    }

    /** 停掉这个工作区里此刻在跑的每一轮，不等它们收尾。 */
    public void cancelAll(Long homeProjectId) {
        orchestrator.activeConversationIds(homeProjectId).forEach(this::cancel);
    }

    private void cancel(String conversation) {
        synchronized (inbox.conversationLock(conversation)) {
            for (var item : inbox.snapshot(conversation).items()) {
                if (AgentInboxService.PENDING.equals(item.state())) inbox.delete(conversation, item.id(), item.revision());
            }
            if (!orchestrator.isCancelled(conversation)) orchestrator.setCancelled(conversation);
        }
    }

    private static AssistantException busy() {
        return new AssistantException(409, LangText.of("它还在回答，没有停下来。请稍后再删除。",
                "It is still answering and could not be stopped. Try deleting it again in a moment."));
    }
}
