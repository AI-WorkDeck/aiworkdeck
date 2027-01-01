// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TranscriptConsentServiceTest {
    final ProjectTranscriptConsentRepository rows = mock(ProjectTranscriptConsentRepository.class);
    final ProjectRepository projects = mock(ProjectRepository.class);
    final ProjectMemberService members = mock(ProjectMemberService.class);
    final ProjectFileAccessService access = mock(ProjectFileAccessService.class);
    final TransactionTemplate transactions = mock(TransactionTemplate.class);
    final Map<Long, ProjectTranscriptConsent> stored = new HashMap<>();
    final TranscriptConsentService.Scope scope = new TranscriptConsentService.Scope("tingwu", "notice-1", "source-1");
    TranscriptConsentService service;

    @BeforeEach void setup() {
        when(projects.lockForImWrite(10L)).thenReturn(Optional.of(new Project()));
        when(members.hasReadPermission(anyLong(), eq(20L))).thenReturn(true);
        when(members.hasWritePermission(10L, 20L)).thenReturn(true);
        when(rows.findByProjectId(anyLong())).thenAnswer(i -> Optional.ofNullable(stored.get(i.getArgument(0))));
        when(rows.saveAndFlush(any())).thenAnswer(i -> {
            ProjectTranscriptConsent row = i.getArgument(0); stored.put(row.getProjectId(), row); return row;
        });
        doAnswer(i -> { ((Consumer<TransactionStatus>) i.getArgument(0)).accept(mock(TransactionStatus.class)); return null; })
                .when(transactions).executeWithoutResult(any());
        service = new TranscriptConsentService(rows, projects, members, access, transactions);
    }

    @Test void defaultOffAndChoiceIsCaseProviderNoticeAndRuleBound() {
        assertFalse(service.hasConsent(20L, 10L, scope));
        assertFalse(new ProjectTranscriptConsent().isEnabled());
        service.rememberChoice(20L, 10L, scope);
        assertTrue(service.hasConsent(20L, 10L, scope));
        assertFalse(service.hasConsent(20L, 11L, scope));
        assertFalse(service.hasConsent(20L, 10L, new TranscriptConsentService.Scope("other", "notice-1", "source-1")));
        assertFalse(service.hasConsent(20L, 10L, new TranscriptConsentService.Scope("tingwu", "notice-2", "source-1")));
        assertFalse(service.hasConsent(20L, 10L, new TranscriptConsentService.Scope("tingwu", "notice-1", "source-2")));
        var grantedAt = stored.get(10L).getEnabledAt();
        service.rememberChoice(20L, 10L, scope);
        assertEquals(grantedAt, stored.get(10L).getEnabledAt());
        verify(rows, times(1)).saveAndFlush(any());
    }

    @Test void disableIsImmediateAndDoesNotEraseWhoMadeTheChoice() {
        service.rememberChoice(20L, 10L, scope); service.disable(20L, 10L);
        assertFalse(service.hasConsent(20L, 10L, scope));
        assertEquals(20L, stored.get(10L).getEnabledBy()); assertNotNull(stored.get(10L).getDisabledAt());
        service.disable(20L, 10L); verify(rows, times(2)).saveAndFlush(any());
    }

    @Test void revokedOrClientCannotEnableAndDeletedCaseDoesNotReappear() {
        when(access.isClient(10L, 20L)).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> service.rememberChoice(20L, 10L, scope));
        when(access.isClient(10L, 20L)).thenReturn(false);
        when(members.hasWritePermission(10L, 20L)).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> service.rememberChoice(20L, 10L, scope));
        when(members.hasWritePermission(10L, 20L)).thenReturn(true);
        when(projects.lockForImWrite(10L)).thenReturn(Optional.empty());
        assertThrows(IllegalArgumentException.class, () -> service.rememberChoice(20L, 10L, scope));
        assertTrue(stored.isEmpty());
    }
}
