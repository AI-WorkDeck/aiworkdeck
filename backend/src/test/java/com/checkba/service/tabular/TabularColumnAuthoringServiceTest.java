// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.extraction.ExtractionRunService;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginHostFactory;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link TabularColumnAuthoringService} (dev-board#2574, P1-3):
 * Guided Column Builder (suggestColumns) and One-Click Improve Prompt (improvePrompt).
 */
class TabularColumnAuthoringServiceTest {

    ExtractionRunService extractionRunService;
    ChatModelFactory chatModelFactory;
    TokenUsageService tokenUsageService;
    PluginHostFactory hostFactory;
    ProjectFileRepository projectFiles;
    ChatLanguageModel model;
    TabularColumnAuthoringService service;

    @BeforeEach
    void setUp() {
        extractionRunService = mock(ExtractionRunService.class);
        chatModelFactory = mock(ChatModelFactory.class);
        tokenUsageService = mock(TokenUsageService.class);
        hostFactory = mock(PluginHostFactory.class);
        projectFiles = mock(ProjectFileRepository.class);
        model = mock(ChatLanguageModel.class);

        when(extractionRunService.aiStatus(10L)).thenReturn(Map.of("ready", true, "channel", "platform"));
        when(hostFactory.tryAcquireExtractionCall("tabular-review", 10L)).thenReturn(0L);
        when(chatModelFactory.getAuxChatModel(any(Duration.class))).thenReturn(model);
        when(chatModelFactory.modelIdOf(any())).thenReturn("gemini-2.5-flash");

        service = new TabularColumnAuthoringService(
                extractionRunService, chatModelFactory, tokenUsageService, hostFactory, projectFiles);
    }

    @Test
    @DisplayName("suggestColumns returns structured columns (choice/amount/date/manual/deps/outputLanguage), filters cross-project sample files, and drops cyclic deps")
    @SuppressWarnings("unchecked")
    void suggestColumnsStructuredAndSafe() {
        ProjectFile inProj = new ProjectFile();
        inProj.setId(101L);
        inProj.setProjectId(5L);
        inProj.setName("Master_Supply_Agreement.docx");

        ProjectFile otherProj = new ProjectFile();
        otherProj.setId(202L);
        otherProj.setProjectId(99L);
        otherProj.setName("Secret_Other_Client.docx");

        when(projectFiles.findAllById(List.of(101L, 202L))).thenReturn(List.of(inProj, otherProj));

        String json = """
                {
                  "tableInstructions": "买方视角审阅；关注金额超过 500 万元的交割风险。",
                  "columns": [
                    {
                      "id": "coc_consent",
                      "title": "控制权变更同意",
                      "prompt": "目标公司控制权变更时，合同要求对方书面同意、仅需通知还是无限制？",
                      "type": "choice",
                      "choices": ["需书面同意", "仅需通知", "无限制", "未约定"],
                      "outputLanguage": "zh-CN"
                    },
                    {
                      "id": "coc_consequence",
                      "title": "未获同意后果",
                      "prompt": "若未取得控制权变更同意，对方是否有权终止合同或索赔？",
                      "type": "text",
                      "dependsOn": ["coc_consent", "nonexistent_future_col"]
                    },
                    {
                      "id": "liability_cap",
                      "title": "赔偿上限",
                      "prompt": "提取累计违约赔偿上限金额。",
                      "type": "amount",
                      "amountFormat": "wan",
                      "outputLanguage": "en"
                    },
                    {
                      "id": "buyer_tier",
                      "title": "买方重要性评级",
                      "prompt": "",
                      "type": "manual"
                    }
                  ]
                }
                """;
        when(model.generate(anyList())).thenReturn(Response.from(AiMessage.from(json), new TokenUsage(100, 80)));

        Map<String, Object> res = service.suggestColumns("tabular-review", 5L, 10L, Map.of(
                "goal", "买方视角做跨境并购重大合同尽调，重点看交割风险与排他限制",
                "sampleFileIds", List.of("101", "202"),
                "language", "zh-CN"
        ));

        ArgumentCaptor<List<ChatMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(model).generate(captor.capture());
        String userPrompt = captor.getValue().get(1).toString();
        assertTrue(userPrompt.contains("Master_Supply_Agreement.docx"));
        assertFalse(userPrompt.contains("Secret_Other_Client.docx"), "Cross-project filename must never leak");

        assertEquals("买方视角审阅；关注金额超过 500 万元的交割风险。", res.get("tableInstructions"));
        List<Map<String, Object>> cols = (List<Map<String, Object>>) res.get("columns");
        assertEquals(4, cols.size());

        assertEquals("choice", cols.get(0).get("type"));
        assertEquals(List.of("需书面同意", "仅需通知", "无限制", "未约定"), cols.get(0).get("choices"));
        assertEquals("zh-CN", cols.get(0).get("outputLanguage"));

        assertEquals(List.of("coc_consent"), cols.get(1).get("dependsOnColumnIds"),
                "Only earlier valid dependency IDs should be kept");

        assertEquals("amount", cols.get(2).get("type"));
        assertEquals("wan", cols.get(2).get("amountFormat"));
        assertEquals("en-US", cols.get(2).get("outputLanguage"));

        assertEquals("manual", cols.get(3).get("type"));
        assertEquals("", cols.get(3).get("prompt"));
        verify(tokenUsageService).recordUsageReturningId(eq(5L), eq(10L), eq("gemini-2.5-flash"), any(), eq(null));
    }

    @Test
    @DisplayName("suggestColumns rejects empty goal and respects rate limit")
    void suggestColumnsValidationAndRateLimit() {
        PluginBridgeException empty = assertThrows(PluginBridgeException.class,
                () -> service.suggestColumns("tabular-review", 5L, 10L, Map.of("goal", "   ")));
        assertEquals("invalid_params", empty.code());

        when(hostFactory.tryAcquireExtractionCall("tabular-review", 10L)).thenReturn(500L);
        PluginBridgeException throttled = assertThrows(PluginBridgeException.class,
                () -> service.suggestColumns("tabular-review", 5L, 10L, Map.of("goal", "M&A review")));
        assertEquals("quota_exceeded", throttled.code());
    }

    @Test
    @DisplayName("improvePrompt rewrites rough phrase into precise legal instruction with table instructions context")
    @SuppressWarnings("unchecked")
    void improvePromptRewritesWithContext() {
        String json = """
                {
                  "prompt": "核查合同是否约定控制权变更条款（含实际控制人变更或股权转让视为转让），并说明是否需对方事先书面同意及通知期限。",
                  "guidance": "注意定义条款及转让限制条款中的视为转让表述。",
                  "suggestedChoices": ["需书面同意", "仅需通知", "无限制", "未约定"]
                }
                """;
        when(model.generate(anyList())).thenReturn(Response.from(AiMessage.from(json), new TokenUsage(60, 50)));

        Map<String, Object> res = service.improvePrompt("tabular-review", 5L, 10L, Map.of(
                "title", "控制权变更",
                "prompt", "控制权变更",
                "type", "choice",
                "tableInstructions", "买方视角，关注交割障碍",
                "language", "zh-CN"
        ));

        ArgumentCaptor<List<ChatMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(model).generate(captor.capture());
        String userPrompt = captor.getValue().get(1).toString();
        assertTrue(userPrompt.contains("买方视角，关注交割障碍"));
        assertTrue(userPrompt.contains("控制权变更"));

        assertTrue(String.valueOf(res.get("prompt")).contains("事先书面同意"));
        assertEquals("注意定义条款及转让限制条款中的视为转让表述。", res.get("guidance"));
        assertEquals(List.of("需书面同意", "仅需通知", "无限制", "未约定"), res.get("suggestedChoices"));
    }

    @Test
    @DisplayName("improvePrompt falls back cleanly to original draft when model returns invalid JSON and rejects blank input")
    void improvePromptFallbackAndValidation() {
        PluginBridgeException bad = assertThrows(PluginBridgeException.class,
                () -> service.improvePrompt("tabular-review", 5L, 10L, Map.of("prompt", " ", "title", "")));
        assertEquals("invalid_params", bad.code());

        when(model.generate(anyList())).thenReturn(Response.from(AiMessage.from("not json at all")));
        Map<String, Object> res = service.improvePrompt("tabular-review", 5L, 10L, Map.of(
                "title", "排他限制",
                "prompt", "排他条款",
                "type", "text"
        ));
        assertEquals("排他条款", res.get("prompt"));
        assertNull(res.get("suggestedChoices"));
    }

    @Test
    @DisplayName("a sample file set to be kept from the AI is not named in the prompt (dev-board#2801)")
    @SuppressWarnings("unchecked")
    void suggestColumnsLeavesOutFilesKeptFromTheAi() {
        ProjectFile kept = new ProjectFile();
        kept.setId(101L);
        kept.setProjectId(5L);
        kept.setName("青禾示例采购合同.docx");
        kept.setAiBlocked(true);
        ProjectFile copy = new ProjectFile();
        copy.setId(102L);
        copy.setProjectId(5L);
        copy.setName("合同（已脱敏）.docx");
        when(projectFiles.findAllById(List.of(101L, 102L))).thenReturn(List.of(kept, copy));
        when(model.generate(anyList())).thenReturn(Response.from(AiMessage.from(
                "{\"columns\":[{\"id\":\"term\",\"title\":\"期限\",\"prompt\":\"合同期限多长？\",\"type\":\"text\"}]}"), new TokenUsage(1, 1)));

        service.suggestColumns("tabular-review", 5L, 10L,
                Map.of("goal", "审阅合同期限", "sampleFileIds", List.of("101", "102"), "language", "zh-CN"));

        ArgumentCaptor<List<ChatMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(model).generate(captor.capture());
        assertFalse(captor.getValue().toString().contains("青禾"));
        assertTrue(captor.getValue().toString().contains("合同（已脱敏）.docx"));
    }
}
