// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tmeet;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.TencentMeetingRecord;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TencentMeetingDeletionRepository;
import com.checkba.repository.TencentMeetingRecordRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectService;
import com.checkba.service.tmeet.dto.TmeetAuthStatus;
import com.checkba.service.tmeet.dto.TmeetMeetingItem;
import com.checkba.service.tmeet.dto.TmeetParagraph;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 随案卷删掉的腾讯会议不会在下次同步时自己回来（dev-board#3032）。真库、真删除，只有腾讯会议命令行是假的。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:tmeet-deletion;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "storage.local.root-path=target/test-storage-tmeet-deletion"
})
@ActiveProfiles("desktop")
class TencentMeetingDeletionTest {

    @MockBean private TmeetCliService cli;
    @Autowired private TencentMeetingService service;
    @Autowired private ProjectService projectService;
    @Autowired private ProjectRepository projects;
    @Autowired private UserRepository users;
    @Autowired private TencentMeetingRecordRepository records;
    @Autowired private TencentMeetingDeletionRepository deletions;

    private Long user;
    private String file;

    @BeforeEach
    void oneRecordedMeeting() {
        user = user();
        file = "file-" + UUID.randomUUID();
        TmeetAuthStatus auth = new TmeetAuthStatus();
        auth.setLoggedIn(true);
        when(cli.getAuthStatus()).thenReturn(auth);
        when(cli.listEndedMeetings(any(), any(), anyInt(), any())).thenReturn(List.of(TmeetMeetingItem.builder()
                .meetingId("meeting-" + file.substring(5, 13)).subject("Synthetic meeting").startTime(LocalDateTime.now())
                .records(List.of(TmeetMeetingItem.TmeetRecordFile.builder().recordFileId(file).build())).build()));
        when(cli.getTranscript(any(), eq(file))).thenReturn(transcript());
    }

    @Test
    void aMeetingDeletedWithItsCaseIsNotImportedAgain() {
        Long pid = project();
        assertEquals(1, service.syncMeetings(user, pid, false).getAddedCount());
        projectService.deleteProject(pid);
        assertTrue(mine().isEmpty());
        org.mockito.Mockito.clearInvocations(cli);

        // 定时同步、另一个案卷里的「立即同步」、强制刷新，都不算本人要它回来。
        for (var summary : List.of(service.syncMeetings(user, null, false), service.syncMeetings(user, project(), false),
                service.syncMeetings(user, null, true))) {
            assertEquals(0, summary.getAddedCount());
            assertEquals(1, summary.getDeletedCount());
        }
        assertTrue(mine().isEmpty());
        verify(cli, never()).getTranscript(any(), any());
    }

    @Test
    void theLawyerCanBringItBackOnPurpose() {
        Long pid = project();
        service.syncMeetings(user, pid, false);
        projectService.deleteProject(pid);
        Long next = project();

        assertEquals(1, service.syncMeetings(user, next, false, true).getAddedCount());

        assertEquals(next, mine().get(0).getProjectId());
        assertTrue(deletions.findByUserId(user).isEmpty());
        assertEquals(0, service.syncMeetings(user, null, false).getDeletedCount());
        // 再删一次，同样记得住。
        projectService.deleteProject(next);
        assertEquals(1, service.syncMeetings(user, null, false).getDeletedCount());
    }

    @Test
    void aMeetingInNoCaseAndAnotherPersonsImportAreNotAffected() {
        Long pid = project();
        service.syncMeetings(user, null, false);
        projectService.deleteProject(pid);
        assertEquals(1, mine().size());

        Long linked = project();
        service.linkProject(mine().get(0).getId(), linked, user);
        projectService.deleteProject(linked);
        Long colleague = user();
        assertEquals(1, service.syncMeetings(colleague, null, false).getAddedCount());
    }

    /** 导出过两次等原因留下重复行时，记号也只有一条，不会撞唯一约束。 */
    @Test
    void duplicateRowsAreRememberedOnce() {
        Long pid = project();
        service.syncMeetings(user, pid, false);
        TencentMeetingRecord twin = new TencentMeetingRecord();
        twin.setUserId(user);
        twin.setProjectId(pid);
        twin.setMeetingId("twin");
        twin.setRecordFileId(file);
        twin.setSubject("Synthetic meeting");
        records.save(twin);
        projectService.deleteProject(pid);
        assertTrue(mine().isEmpty());
        assertEquals(1, deletions.findByUserId(user).size());
    }

    /** 同一场会议归在两个案卷下：先删的已经留了记号，后删的不能因此删不掉。 */
    @Test
    void casesSharingARecordingCanBothBeDeleted() {
        Long first = project();
        Long second = project();
        service.syncMeetings(user, first, false);
        TencentMeetingRecord twin = new TencentMeetingRecord();
        twin.setUserId(user);
        twin.setProjectId(second);
        twin.setMeetingId("twin");
        twin.setRecordFileId(file);
        twin.setSubject("Synthetic meeting");
        records.save(twin);
        projectService.deleteProject(first);
        assertEquals(second, mine().get(0).getProjectId());
        projectService.deleteProject(second);
        assertTrue(mine().isEmpty());
        assertEquals(1, deletions.findByUserId(user).size());
    }

    /** 同步到一半案卷被删：后面的会议不再下载。 */
    @Test
    void theRestIsNotFetchedOnceTheCaseIsDeleted() {
        Long pid = project();
        String next = recordedNext();
        when(cli.getTranscript(any(), eq(file))).thenAnswer(call -> {
            projectService.deleteProject(pid);
            return transcript();
        });
        assertEquals(0, service.syncMeetings(user, pid, false).getAddedCount());
        assertTrue(mine().isEmpty());
        verify(cli).getTranscript(any(), eq(file));
        verify(cli, never()).getTranscript(any(), eq(next));
    }

    /** 刷新未归案卷的一场时，它被归进某案卷又随之删掉：不存回来，也不耽误后面的会议。 */
    @Test
    void aMeetingFiledAndDeletedDuringARefreshDoesNotStopTheOthers() {
        service.syncMeetings(user, null, false);
        String next = recordedNext();
        when(cli.getTranscript(any(), eq(file))).thenAnswer(call -> {
            Long pid = project();
            service.linkProject(mine().get(0).getId(), pid, user);
            projectService.deleteProject(pid);
            return transcript();
        });
        service.syncMeetings(user, null, true);
        assertEquals(List.of(next), mine().stream().map(TencentMeetingRecord::getRecordFileId).toList());
        assertEquals(1, deletions.findByUserId(user).size());
    }

    /** 逐字稿还在下载，案卷就被删了：下载完的那一份不写进去。 */
    @Test
    void aTranscriptThatArrivesAfterItsCaseIsDeletedIsDropped() {
        Long pid = project();
        when(cli.getTranscript(any(), eq(file))).thenAnswer(call -> {
            projectService.deleteProject(pid);
            return transcript();
        });
        assertEquals(0, service.syncMeetings(user, pid, false).getAddedCount());
        assertTrue(mine().isEmpty());
    }

    /** 强制刷新一份已有的逐字稿，中途它随案卷删掉了：不能把删掉的那一行又存回来。 */
    @Test
    void refreshingATranscriptDeletedMeanwhileDoesNotRestoreIt() {
        Long pid = project();
        service.syncMeetings(user, pid, false);
        when(cli.getTranscript(any(), eq(file))).thenAnswer(call -> {
            projectService.deleteProject(pid);
            return transcript();
        });
        assertEquals(0, service.syncMeetings(user, null, true).getAddedCount());
        assertTrue(mine().isEmpty());
        assertEquals(1, deletions.findByUserId(user).size());
    }

    @Test
    void aMeetingCannotBeLinkedToADeletedCase() {
        service.syncMeetings(user, null, false);
        Long pid = project();
        projectService.deleteProject(pid);
        Long record = mine().get(0).getId();
        assertThrows(IllegalArgumentException.class, () -> service.linkProject(record, pid, user));
    }

    /** 第二场录制，排在第一场之后。 */
    private String recordedNext() {
        String next = "file-" + UUID.randomUUID();
        when(cli.listRecordings(any(), any(), anyInt(), any())).thenReturn(List.of(TmeetMeetingItem.builder()
                .meetingId("meeting-next").subject("Next synthetic meeting").startTime(LocalDateTime.now())
                .records(List.of(TmeetMeetingItem.TmeetRecordFile.builder().recordFileId(next).build())).build()));
        return next;
    }

    private static List<TmeetParagraph> transcript() {
        return List.of(TmeetParagraph.builder().startTime("00:01").speakerName("Synthetic").text("Synthetic words").build());
    }

    private List<TencentMeetingRecord> mine() { return records.findByUserIdOrderByStartTimeDesc(user); }

    private Long user() {
        User u = new User();
        u.setUsername("tmeet-" + UUID.randomUUID());
        u.setPassword("synthetic-password");
        u.setDisplayName("Synthetic");
        u.setRole("USER");
        u.setSubscriptionType("FREE");
        u.setCreatedAt(LocalDateTime.now());
        u.setUpdatedAt(LocalDateTime.now());
        return users.saveAndFlush(u).getId();
    }

    private Long project() {
        Project p = new Project();
        p.setName("Synthetic case");
        p.setProjectType("GENERAL");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(user);
        return projects.saveAndFlush(p).getId();
    }
}
