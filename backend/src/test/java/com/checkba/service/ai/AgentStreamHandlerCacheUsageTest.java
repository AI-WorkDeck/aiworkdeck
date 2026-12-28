// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 缓存命中数从 onCacheUsage 落到 token_usage 记账调用上（只落库，不参与计费）。 */
class AgentStreamHandlerCacheUsageTest {

    @Test
    void cacheUsageReportedBeforeCompletionIsPassedToRecordUsage() {
        TokenUsageService service = mock(TokenUsageService.class);
        AgentStreamHandler handler = new AgentStreamHandler(mock(SseEmitterService.class), "conv",
                service, "1", 1L, "deepseek/deepseek-v4-flash", 0L);
        handler.setOnComplete(ignored -> {});
        handler.onNext("ok");
        handler.onCacheUsage(1000, 900, 0);
        handler.onComplete(Response.from(AiMessage.from("ok"), new TokenUsage(1000, 20)));
        verify(service).recordUsage(eq(1L), eq(1L), eq("deepseek/deepseek-v4-flash"), any(), eq("conv"),
                eq(900), eq(0), org.mockito.ArgumentMatchers.<java.math.BigDecimal>isNull());
    }

    @Test
    void absentCacheFieldsStayNull() {
        TokenUsageService service = mock(TokenUsageService.class);
        AgentStreamHandler handler = new AgentStreamHandler(mock(SseEmitterService.class), "conv",
                service, "1", 1L, "script", 0L);
        handler.setOnComplete(ignored -> {});
        handler.onNext("ok");
        handler.onComplete(Response.from(AiMessage.from("ok"), new TokenUsage(10, 2)));
        verify(service).recordUsage(eq(1L), eq(1L), eq("script"), any(), eq("conv"),
                org.mockito.ArgumentMatchers.<Integer>isNull(), org.mockito.ArgumentMatchers.<Integer>isNull(),
                org.mockito.ArgumentMatchers.<java.math.BigDecimal>isNull());
    }

    @Test
    void tokenUsageEventSaysWhetherThePlatformChannelPaidForIt() {
        // Q24: on the platform channel the lawyer pays in ¥, so the chat hides the token count
        for (boolean platform : new boolean[]{true, false}) {
            TokenUsageService service = mock(TokenUsageService.class);
            org.mockito.Mockito.when(service.isPlatformChannel()).thenReturn(platform);
            SseEmitterService sse = mock(SseEmitterService.class);
            AgentStreamHandler handler = new AgentStreamHandler(sse, "conv", service, "1", 1L, "m", 0L);
            handler.setOnComplete(ignored -> {});
            handler.onNext("ok");
            handler.onComplete(Response.from(AiMessage.from("ok"), new TokenUsage(10, 2)));
            org.mockito.ArgumentCaptor<Object> payload = org.mockito.ArgumentCaptor.forClass(Object.class);
            verify(sse, org.mockito.Mockito.atLeastOnce()).send(eq("conv"), eq("token_usage"), payload.capture());
            String json = String.valueOf(payload.getValue());
            org.junit.jupiter.api.Assertions.assertTrue(json.contains("\"platform\":" + platform), json);
        }
    }

    @Test
    void providerCostReportedBeforeCompletionIsPassedToRecordUsage() {
        TokenUsageService service = mock(TokenUsageService.class);
        AgentStreamHandler handler = new AgentStreamHandler(mock(SseEmitterService.class), "conv",
                service, "1", 1L, "deepseek/deepseek-v4-pro", 0L);
        handler.setOnComplete(ignored -> {});
        handler.onNext("ok");
        handler.onCacheUsage(12000, 9000, 0);
        handler.onProviderCost(new java.math.BigDecimal("0.0041235"));
        handler.onComplete(Response.from(AiMessage.from("ok"), new TokenUsage(12000, 300)));
        verify(service).recordUsage(eq(1L), eq(1L), eq("deepseek/deepseek-v4-pro"), any(), eq("conv"),
                eq(9000), eq(0), eq(new java.math.BigDecimal("0.0041235")));
    }

    @Test
    void theTurnIsInScopeWhenTheMainCallIsRecorded() {
        // dev-board#2632: onComplete runs on the HTTP client's thread, where no turn scope is set
        TokenUsageService service = mock(TokenUsageService.class);
        java.util.concurrent.atomic.AtomicReference<String> seen = new java.util.concurrent.atomic.AtomicReference<>();
        org.mockito.Mockito.doAnswer(inv -> { seen.set(PlatformTurnScope.current()); return null; }).when(service)
                .recordUsage(any(), any(), any(), any(), any(), any(), any(), any());
        AgentStreamHandler handler = new AgentStreamHandler(mock(SseEmitterService.class), "conv", service, "1", 1L, "m", 0L);
        handler.setTurnTag("0123456789abcdef0123456789abcdef");
        handler.setOnComplete(ignored -> {});
        handler.onNext("ok");
        handler.onComplete(Response.from(AiMessage.from("ok"), new TokenUsage(10, 2)));
        org.junit.jupiter.api.Assertions.assertEquals("0123456789abcdef0123456789abcdef", seen.get());
    }

    @Test
    void thePayerIsTheAccountAtTheTimeTheRequestWasSent() {
        var repository = mock(com.checkba.repository.TokenUsageRepository.class);
        var models = mock(ChatModelFactory.class);
        org.mockito.Mockito.when(models.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        var account = mock(com.checkba.service.account.AccountService.class);
        TokenUsageService service = new TokenUsageService(repository, models, mock(PlatformUsageAccountant.class));
        service.setAccountService(account);
        org.mockito.Mockito.when(account.billingAccountOrNull()).thenReturn("intl:a");
        AgentStreamHandler handler = new AgentStreamHandler(mock(SseEmitterService.class), "conv", service, "1", 1L, "m", 0L);
        handler.setTurnTag("0123456789abcdef0123456789abcdef");
        handler.setOnComplete(ignored -> {});
        org.mockito.Mockito.when(account.billingAccountOrNull()).thenReturn("intl:b");   // switched while it was running
        handler.onNext("ok");
        handler.onComplete(Response.from(AiMessage.from("ok"), new TokenUsage(10, 2)));
        verify(repository).save(org.mockito.ArgumentMatchers.argThat(u -> "intl:a".equals(u.getBilledTo())));
    }

    @Test
    void anEmptyAnswerIsRecordedOnceOnItsOwnModel() {
        // dev-board#2894: a stream that ends without an answer is billed like any other
        TokenUsageService service = mock(TokenUsageService.class);
        AgentStreamHandler handler = new AgentStreamHandler(mock(SseEmitterService.class), "conv",
                service, "1", 1L, "deepseek/deepseek-v4-pro", 0L);
        java.util.concurrent.atomic.AtomicInteger errors = new java.util.concurrent.atomic.AtomicInteger();
        handler.setOnComplete(ignored -> {});
        handler.setOnError(ignored -> errors.incrementAndGet());
        handler.onCacheUsage(12000, 9000, 0);
        handler.onProviderCost(new java.math.BigDecimal("0.0041235"));
        var empty = new OpenRouterStreamingChatModel.EmptyResponseException(new TokenUsage(12000, 300));
        handler.onError(empty);
        handler.onError(empty);
        handler.onComplete(Response.from(AiMessage.from("late"), new TokenUsage(12000, 300)));
        verify(service, org.mockito.Mockito.times(1)).recordUsage(eq(1L), eq(1L), eq("deepseek/deepseek-v4-pro"), any(),
                eq("conv"), eq(9000), eq(0), eq(new java.math.BigDecimal("0.0041235")));
        org.junit.jupiter.api.Assertions.assertEquals(1, errors.get());
    }
}
