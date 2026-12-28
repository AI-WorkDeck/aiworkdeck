// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.TokenUsageService;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;

/**
 * One answer of the client Q&A agent (dev-board#1896). The model call is billed to {@code billedUserId} through the
 * platform channel: on the desktop that is the lawyer testing; on the case server it is the lawyer who published the
 * agent (their per-user platform key, the same path as the project group assistant). Model and account failures are
 * thrown to the caller.
 */
@Service
public class ClientAgentRunner {

    static final int HISTORY_TURNS = 4;
    static final int HISTORY_CHARS = 800;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final ChatModelFactory models;
    private final TokenUsageService usage;

    public ClientAgentRunner(ChatModelFactory models, TokenUsageService usage) {
        this.models = models;
        this.usage = usage;
    }

    public ClientAgentPolicy.Result answer(Long billedUserId, ClientAgentDefinition def, ClientAgentKnowledge knowledge,
                                           List<String> outline, List<ClientAgentPolicy.Turn> history, String question,
                                           String usageTag) {
        ClientAgentPolicy.Result pre = ClientAgentPolicy.precheck(def, question);
        if (pre != null) return pre;
        List<ClientAgentKnowledge.Hit> hits = knowledge.search(question);
        List<ChatMessage> messages = messages(ClientAgentPolicy.systemPrompt(def, outline, hits), history, question);
        String raw = PlatformAiUserScope.call(billedUserId, () -> {
            var platform = com.checkba.service.ai.ConsentExemption.call(() -> models.getPlatformAnswerModel(Duration.ofSeconds(60), 1500,
                    (model, spent) -> usage.recordPlatformUsage(null, billedUserId, model, spent, usageTag)));
            var response = platform.model().generate(messages);
            if (response.tokenUsage() != null) usage.recordPlatformUsage(null, billedUserId, platform.modelId(), response.tokenUsage(), usageTag);
            return response.content() == null ? "" : Objects.toString(response.content().text(), "");
        });
        return ClientAgentPolicy.parse(raw, hits);
    }

    static List<ChatMessage> messages(String system, List<ClientAgentPolicy.Turn> history, String question) {
        List<ChatMessage> out = new ArrayList<>();
        out.add(SystemMessage.from(system));
        List<ClientAgentPolicy.Turn> recent = history == null ? List.of()
                : history.subList(Math.max(0, history.size() - HISTORY_TURNS), history.size());
        for (ClientAgentPolicy.Turn t : recent) {
            if (t.question() == null || t.question().isBlank() || t.answer() == null || t.answer().isBlank()) continue;
            out.add(UserMessage.from(ClientAgentPolicy.clip(t.question(), HISTORY_CHARS)));
            // Earlier answers in the same JSON shape the model must reply in, so it keeps to it.
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("status", "answer"); json.put("answer", ClientAgentPolicy.clip(t.answer(), HISTORY_CHARS));
            try { out.add(AiMessage.from(JSON.writeValueAsString(json))); }
            catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
        }
        out.add(UserMessage.from(question));
        return out;
    }
}
