// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.dd;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.DdService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.mockito.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

class DdAiQueueTest {
    @Mock DdAiJobRepository jobs;
    @Mock DdSubmissionRepository submissions;
    @Mock DdItemRepository items;
    @Mock DdService dd;
    @Spy ObjectMapper json = new ObjectMapper();
    @InjectMocks DdAiService service;
    AutoCloseable mocks;
    @BeforeEach void setup() { mocks = MockitoAnnotations.openMocks(this); when(jobs.save(any())).thenAnswer(i -> i.getArgument(0)); }
    @AfterEach void close() throws Exception { service.close(); mocks.close(); }
    @Test void uncertainStartReusesEvenFinishedReceiptAndRejectsChangedInput() {
        var input = Map.of("requestId", 7L);
        var first = service.enqueue(1L, 9L, "REPORT", null, null, input, "retry-key");
        first.setInputJson(null); first.setStatus("SUCCEEDED");
        when(jobs.findByProjectIdAndUserIdAndKindAndIdempotencyKey(1L, 9L, "REPORT", "retry-key")).thenReturn(Optional.of(first));
        assertSame(first, service.enqueue(1L, 9L, "REPORT", null, null, input, "retry-key"));
        assertThrows(DdProcessingException.class, () -> service.enqueue(1L, 9L, "REPORT", null, null, Map.of("requestId", 8L), "retry-key"));
        verify(jobs, times(1)).save(any());
    }
    @Test void referenceImageIsNotQueuedWhereItIsNotOffered() {
        var models = mock(com.checkba.service.ai.ChatModelFactory.class);
        var gateway = new DdAiGateway(models, mock(com.checkba.service.ai.TokenUsageService.class), json);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "ai", gateway);
        DdItem item = new DdItem(); item.setDdRequestId(1L); item.setTitle("t"); when(items.findById(2L)).thenReturn(Optional.of(item));
        DdRequest request = new DdRequest(); request.setStatus("DRAFT"); when(dd.getRequest(1L)).thenReturn(request); when(dd.getProjectIdByItemId(2L)).thenReturn(1L);
        assertThrows(DdProcessingException.class, () -> service.example(2L, 9L));
        verify(jobs, never()).save(any());
        when(models.referenceImagesAvailable()).thenReturn(true);
        assertEquals("EXAMPLE", service.example(2L, 9L).getKind());
    }
    @Test void archivedAndSupersededSubmissionsCannotStartPaidWork() {
        DdSubmission submission = new DdSubmission(); submission.setId(3L); submission.setItemId(2L); submission.setRequestId(1L); submission.setAiConsent(true);
        when(submissions.findById(3L)).thenReturn(Optional.of(submission));
        DdRequest request = new DdRequest(); request.setId(1L); request.setStatus("ARCHIVED"); request.setAiReviewEnabled(true); when(dd.getRequest(1L)).thenReturn(request);
        assertThrows(DdProcessingException.class, () -> service.reviewSubmission(3L));
        request.setStatus("PUBLISHED"); DdItem item = new DdItem(); item.setCurrentSubmissionId(4L); when(items.findById(2L)).thenReturn(Optional.of(item));
        assertThrows(DdProcessingException.class, () -> service.reviewSubmission(3L));
        verify(jobs, never()).save(any()); verify(submissions, never()).updateAssessment(any(), any(), any());
    }

    @Test void theExamplePictureCarriesTheAigcRecord(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception { // dev-board#3049
        var projects = mock(ProjectRepository.class); var projectFiles = mock(com.checkba.service.ProjectFileService.class);
        var members = mock(com.checkba.service.ProjectMemberService.class); var requests = mock(DdRequestRepository.class);
        var files = mock(ProjectFileRepository.class); var gateway = mock(DdAiGateway.class);
        var factory = mock(com.checkba.storage.StorageServiceFactory.class); var storage = mock(com.checkba.storage.StorageService.class);
        var tx = new org.springframework.transaction.support.TransactionTemplate(new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object t, org.springframework.transaction.TransactionDefinition d) {}
            @Override protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus s) {}
            @Override protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus s) {}
        });
        var real = new DdAiService(jobs, submissions, items, requests, files, projects, projectFiles, members, dd, null, gateway, json, factory, tx, null);
        try {
            real.setAigcLabelsForTest(com.checkba.service.aigc.AigcTestLabels.mainland(home, true));
            when(gateway.example(1L, 9L, "营业执照", "")).thenReturn(com.checkba.service.aigc.AigcTestLabels.sample("png"));
            when(jobs.progress(any(), any())).thenReturn(1);
            when(items.findRequestIdById(3L)).thenReturn(Optional.of(2L));
            DdRequest request = new DdRequest(); request.setStatus("DRAFT"); when(requests.findByIdForUpdate(2L)).thenReturn(Optional.of(request));
            DdItem item = new DdItem(); item.setTitle("营业执照"); when(items.findByIdForUpdate(3L)).thenReturn(Optional.of(item));
            when(projects.lockForImWrite(1L)).thenReturn(Optional.of(new Project())); when(members.hasWritePermission(1L, 9L)).thenReturn(true);
            ProjectFile file = new ProjectFile(); file.setId(5L); file.setFilePath("p/x.png");
            when(projectFiles.createFile(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(file);
            when(factory.getStorageService()).thenReturn(storage);
            var saved = new java.util.concurrent.atomic.AtomicReference<byte[]>();
            when(storage.save(any(), any())).thenAnswer(i -> { saved.set(i.getArgument(1, java.io.InputStream.class).readAllBytes()); return "p/x.png"; });
            DdAiJob job = new DdAiJob(); job.setId("j1"); job.setProjectId(1L); job.setUserId(9L); job.setItemId(3L); job.setKind("EXAMPLE");
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(real, "generateExample", job, json.valueToTree(Map.of("title", "营业执照", "description", "")));
            assertEquals(9L, com.checkba.service.aigc.AigcTestLabels.entryOf(saved.get(), "png", home, "dd-example-j1").userId());
        } finally { real.close(); }
    }
}
