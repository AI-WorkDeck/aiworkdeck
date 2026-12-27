// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.TokenUsageRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TokenUsageServicePlatformTest {
    @Test void explicitPlatformUsageKeepsActualModelAndRequesterWithoutConsultingGlobalProvider() {
        var repository=mock(TokenUsageRepository.class);
        var models=mock(ChatModelFactory.class);
        var accountant=mock(PlatformUsageAccountant.class);
        when(repository.save(any())).thenAnswer(call -> {TokenUsage row=call.getArgument(0);row.setId(123L);return row;});
        var service=new TokenUsageService(repository,models,accountant);
        service.recordPlatformUsage(null,72L,"actual-platform-model",new dev.langchain4j.model.output.TokenUsage(10,2),"im-conversation");
        var capture=ArgumentCaptor.forClass(TokenUsage.class);verify(repository).save(capture.capture());
        TokenUsage row=capture.getValue();assertEquals(72L,row.getUserId());assertEquals("actual-platform-model",row.getModel());
        assertEquals("im-conversation",row.getConversationId());assertEquals("platform",row.getCostSource());assertNull(row.getCost());
        assertEquals(12,row.getTotalTokens());verify(accountant).reconcileAsync(123L,72L);
        verifyNoInteractions(models);
    }

    @Test void recordUsagePersistsCacheReadAndWriteTokens() {
        var repository=mock(TokenUsageRepository.class);
        var models=mock(ChatModelFactory.class);
        var service=new TokenUsageService(repository,models,mock(PlatformUsageAccountant.class));
        service.recordUsage(1L,2L,"deepseek/deepseek-v4-flash",new dev.langchain4j.model.output.TokenUsage(1000,20),"c",900,5);
        service.recordUsage(1L,2L,"deepseek/deepseek-v4-flash",new dev.langchain4j.model.output.TokenUsage(10,2),"c");
        var capture=ArgumentCaptor.forClass(TokenUsage.class);verify(repository,times(2)).save(capture.capture());
        assertEquals(900,capture.getAllValues().get(0).getCachedTokens());assertEquals(5,capture.getAllValues().get(0).getCacheWriteTokens());
        assertEquals(1000,capture.getAllValues().get(0).getPromptTokens());
        assertNull(capture.getAllValues().get(1).getCachedTokens());assertNull(capture.getAllValues().get(1).getCacheWriteTokens());
    }

    @Test void platformRowsKeepTheProviderCostBesideTheTokensAndOtherRowsDoNot() {
        // dev-board#2512: an amount next to the token counts; the reconciled cost and its source are unchanged
        var repository=mock(TokenUsageRepository.class);
        var models=mock(ChatModelFactory.class);
        when(models.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        var service=new TokenUsageService(repository,models,mock(PlatformUsageAccountant.class));
        service.recordUsage(1L,2L,"deepseek/deepseek-v4-pro",new dev.langchain4j.model.output.TokenUsage(12000,300),"c",9000,0,
                new java.math.BigDecimal("0.0041235"));
        when(models.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.OPENROUTER);
        service.recordUsage(1L,2L,"deepseek/deepseek-v4-pro",new dev.langchain4j.model.output.TokenUsage(12000,300),"c",9000,0,
                new java.math.BigDecimal("0.0041235"));
        var capture=ArgumentCaptor.forClass(TokenUsage.class);verify(repository,times(2)).save(capture.capture());
        TokenUsage platform=capture.getAllValues().get(0), own=capture.getAllValues().get(1);
        assertEquals(new java.math.BigDecimal("0.0041235"),platform.getProviderCost());
        assertNull(platform.getCost(),"the reconciled cost stays empty until reconciliation");
        assertEquals("platform",platform.getCostSource());
        assertNull(own.getProviderCost(),"only platform rows carry it");
    }

    @Test void platformRowsKeepTheTurnTheyBelongTo() {
        // dev-board#2632: the website prices turns, so a row must know its turn
        // counts no other test uses: recording finds a finished call by its token counts, across the whole process (dev-board#2896)
        var repository=mock(TokenUsageRepository.class);
        var models=mock(ChatModelFactory.class);
        when(models.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        var service=new TokenUsageService(repository,models,mock(PlatformUsageAccountant.class));
        var account=mock(com.checkba.service.account.AccountService.class);
        when(account.billingAccountOrNull()).thenReturn("intl:a1");
        service.setAccountService(account);
        String tag="2632000000000000000000000000aaaa";
        PlatformTurnScope.run(tag,()->service.recordUsage(1L,2L,"m",new dev.langchain4j.model.output.TokenUsage(26320,32),"c"));
        service.recordUsage(1L,2L,"m",new dev.langchain4j.model.output.TokenUsage(26320,32),"c");
        PlatformTurnScope.run(tag,PlatformTurnScope::markUntaggedSpend);
        PlatformTurnScope.run(tag,()->service.recordPlatformUsage(1L,2L,"m",new dev.langchain4j.model.output.TokenUsage(26320,32),"c"));
        var capture=ArgumentCaptor.forClass(TokenUsage.class);verify(repository,times(3)).save(capture.capture());
        assertEquals(tag,capture.getAllValues().get(0).getTurnTag());
        assertNull(capture.getAllValues().get(1).getTurnTag());
        assertEquals(tag,capture.getAllValues().get(2).getTurnTag());
        assertEquals("intl:a1",capture.getAllValues().get(0).getBilledTo());
        assertNull(capture.getAllValues().get(0).getPresentationSpend());
        assertTrue(capture.getAllValues().get(2).getPresentationSpend());
    }
}
