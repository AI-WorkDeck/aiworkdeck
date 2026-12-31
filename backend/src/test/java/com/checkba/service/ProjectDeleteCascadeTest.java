// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.ChatSuggestion;
import com.checkba.model.entity.ClientAgent;
import com.checkba.model.entity.ClientAgentDoc;
import com.checkba.model.entity.ClientAgentEscalation;
import com.checkba.model.entity.ClientAgentHold;
import com.checkba.model.entity.ClientAgentMessage;
import com.checkba.model.entity.ClientAgentSpend;
import com.checkba.model.entity.EvidenceLink;
import com.checkba.model.entity.EvidenceLinkTarget;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectInvitation;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.ProjectMemory;
import com.checkba.model.entity.ProjectProfileField;
import com.checkba.model.entity.ProjectRemote;
import com.checkba.model.entity.ProjectTask;
import com.checkba.model.entity.ProjectTaskFile;
import com.checkba.model.entity.ProjectVariable;
import com.checkba.repository.ChatSuggestionRepository;
import com.checkba.repository.EvidenceLinkRepository;
import com.checkba.repository.EvidenceLinkTargetRepository;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectMemoryRepository;
import com.checkba.repository.ProjectProfileFieldRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.ProjectTaskFileRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.repository.ProjectVariableRepository;
import com.checkba.model.entity.MemoryRemote;
import com.checkba.model.entity.CompletionEntry;
import com.checkba.repository.CompletionEntryRepository;
import com.checkba.repository.MemoryRemoteRepository;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.WorkSession;
import com.checkba.version.WorkSessionRepository;
import com.checkba.version.memory.MemoryRealm;
import com.checkba.version.memory.MemoryRepoService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 删项目必须连带清掉项目级的库行与磁盘目录。
 *
 * 这些表全是裸 Long 的 projectId（没有 JPA 关联），ddl-auto=update 也不会生成外键，
 * 数据库层没有 ON DELETE CASCADE——级联全靠 ProjectService.deleteProject 手写，
 * 所以只能在这一层守。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-delete-cascade;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "storage.local.root-path=target/test-storage-delete-cascade"
})
@ActiveProfiles("desktop")
class ProjectDeleteCascadeTest {

    @Autowired private ProjectService projectService;
    @Autowired private ProjectCleanupService cleanups;
    @Autowired private com.checkba.repository.ProjectCleanupRepository cleanupRecords;
    @Autowired private SystemSettingService systemSettings;
    @Autowired private com.checkba.service.mobile.MobileDirectoryPurgeMarkers directoryPurgeMarkers;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectMemberRepository memberRepository;
    @Autowired private ProjectFileRepository fileRepository;
    @Autowired private ProjectVariableRepository variableRepository;
    @Autowired private ProjectProfileFieldRepository profileFieldRepository;
    @Autowired private ProjectMemoryRepository memoryRepository;
    @Autowired private ProjectInvitationRepository invitationRepository;
    @Autowired private ProjectRemoteRepository remoteRepository;
    @Autowired private ProjectTaskRepository taskRepository;
    @Autowired private ProjectTaskFileRepository taskFileRepository;
    @Autowired private ProjectAiMessageRepository aiMessageRepository;
    @Autowired private ChatSuggestionRepository chatSuggestionRepository;
    @Autowired private EvidenceLinkRepository evidenceLinkRepository;
    @Autowired private EvidenceLinkTargetRepository evidenceLinkTargetRepository;
    @Autowired private ProjectStorageResolver storageResolver;
    @Autowired private ProjectRepoService projectRepoService;
    @Autowired private WorkSessionRepository workSessionRepository;
    @Autowired private MemoryRemoteRepository memoryRemoteRepository;
    @Autowired private MemoryRepoService memoryRepoService;
    @Autowired private CompletionEntryRepository completionEntryRepository;
    @Autowired private com.checkba.repository.ContractReviewStandardRepository reviewStandards;
    @Autowired private com.checkba.repository.ContractReviewRunRepository reviewRuns;
    @Autowired private com.checkba.repository.AddinGitRepoLinkRepository gitRepoLinks;
    @Autowired private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired private com.checkba.service.addin.GitRepoLinkStore gitRepoLinkStore;
    @Autowired private com.checkba.repository.UserRepository users;
    @Autowired private com.checkba.repository.AccountBindingRepository bindings;

    @Autowired private com.checkba.repository.MeetingRecordingRepository meetings;
    @Autowired private com.checkba.repository.ProjectTranscriptVocabularyRepository transcriptVocabularies;
    @Autowired private com.checkba.repository.ProjectTranscriptConsentRepository transcriptConsents;
    @Autowired private com.checkba.repository.MeetingTranscriptAttemptRepository transcriptAttempts;

    @Autowired private com.checkba.repository.HandDeletedFileRepository handDeletedFiles;

    /** The whole case's cloud backup goes by its own purge marker; these notes about single files are of no further use. */
    @Test void projectDeleteForgetsWhichFilesWereDeletedByHand() throws IOException {
        Long project = seedProject(), other = seedProject();
        for (Long id : new Long[]{project, other}) {
            var row = new com.checkba.model.entity.HandDeletedFile();
            row.setProjectId(id); row.setFileUid("uid-" + id); row.setDeletedAt(java.time.LocalDateTime.now());
            handDeletedFiles.saveAndFlush(row);
        }
        projectService.deleteProject(project);
        assertTrue(handDeletedFiles.findByProjectId(project).isEmpty());
        org.junit.jupiter.api.Assertions.assertEquals(1, handDeletedFiles.findByProjectId(other).size());
    }

    @Test void projectDeleteIncludesVocabularyAndConsentInTheSameTransaction() throws IOException {
        Long project = seedProject();
        var vocabulary = new com.checkba.model.entity.ProjectTranscriptVocabulary(); vocabulary.setProjectId(project);
        transcriptVocabularies.saveAndFlush(vocabulary);
        var consent = new com.checkba.model.entity.ProjectTranscriptConsent(); consent.setProjectId(project);
        transcriptConsents.saveAndFlush(consent);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () ->
                new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                    projectService.deleteProject(project);
                    throw new IllegalStateException("synthetic deletion failure");
                }));
        assertTrue(transcriptVocabularies.findByProjectId(project).isPresent());
        assertTrue(transcriptConsents.findByProjectId(project).isPresent());
        projectService.deleteProject(project);
        assertTrue(transcriptVocabularies.findByProjectId(project).isEmpty());
        assertTrue(transcriptConsents.findByProjectId(project).isEmpty());
    }

    @Test void failedProjectDeleteRestoresOriginalAndRecording() throws IOException {
        Long project = seedProject();
        var m = new com.checkba.model.entity.MeetingRecording();
        m.setProjectId(project); m.setTitle("Synthetic rollback"); m.setCreatedBy(9000L);
        m.setStatus("TRANSCRIBING"); m.setGatewayTaskId("synthetic-rollback");
        var saved = meetings.saveAndFlush(m);
        meetings.publishTranscript(saved, "[]", null, true);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () ->
                new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    projectService.deleteProject(project);
                    throw new IllegalStateException("synthetic deletion failure");
                }));
        assertTrue(projectRepository.existsById(project));
        assertTrue(meetings.existsById(saved.getId()));
        org.junit.jupiter.api.Assertions.assertEquals(1, meetings.readOriginals(saved.getId()).size());
    }

    @Test void projectDeleteRemovesOriginalsAndRejectsLateTranscription() throws IOException {
        Long project = seedProject();
        var m = new com.checkba.model.entity.MeetingRecording();
        m.setProjectId(project); m.setTitle("Synthetic original"); m.setCreatedBy(9000L);
        m.setStatus("TRANSCRIBING"); m.setGatewayTaskId("synthetic-task");
        m = meetings.saveAndFlush(m);
        m = meetings.beginAttempt(m, com.checkba.model.entity.MeetingTranscriptAttempt.start(m, "PLATFORM", null));
        meetings.publishTranscript(m, "[]", null, true);
        assertFalse(meetings.readOriginals(m.getId()).isEmpty());
        assertFalse(transcriptAttempts.findByMeetingIdOrderById(m.getId()).isEmpty());
        projectService.deleteProject(project);
        assertTrue(transcriptAttempts.findByMeetingIdOrderById(m.getId()).isEmpty());
        assertFalse(meetings.existsById(m.getId()));
        assertTrue(meetings.readOriginals(m.getId()).isEmpty());
        meetings.publishTranscript(m, "[]", null, true);
        meetings.saveExisting(m);
        assertFalse(meetings.existsById(m.getId()));
        assertTrue(meetings.readOriginals(m.getId()).isEmpty());
    }

    @Test
    void deleteProject_removesReviewRulesAndQuotedContractSnapshots() throws IOException {
        Long projectId = seedProject();
        var standard = new com.checkba.model.entity.ContractReviewStandard();
        standard.setProjectId(projectId);
        standard.setName("Synthetic review policy");
        standard.setRulesJson("[]");
        reviewStandards.saveAndFlush(standard);
        var run = new com.checkba.model.entity.ContractReviewRun();
        run.setProjectId(projectId);
        run.setDocFileId(seededDocFileId);
        run.setStandardJson("{}");
        run.setResultsJson("[{\"quote\":\"synthetic confidential clause\"}]");
        run.setStatus("PARTIAL");
        run.setDocumentHash("a".repeat(64));
        reviewRuns.saveAndFlush(run);

        projectService.deleteProject(projectId);

        assertFalse(reviewStandards.existsById(standard.getId()));
        assertFalse(reviewRuns.existsById(run.getId()));
    }

    /** dev-board#484: a transcript copied into another case stays kept from the AI when its recording goes with this one. */
    @Test
    void deleteProject_leavesTranscriptsInOtherCasesAsTheirRecordingWas() throws IOException {
        Long projectId = seedProject(), other = seedProject();
        ProjectFile kept = caseFile(projectId, "不给看.m4a"), open = caseFile(projectId, "可以看.m4a");
        fileRepository.updateAiBlock(kept.getId(), true, LocalDateTime.now(), null, null, false);
        ProjectFile first = caseFile(other, "甲.docx"), second = caseFile(other, "乙.docx");
        fileRepository.updateTranscriptSources(first.getId(), null, String.valueOf(kept.getId()));
        fileRepository.updateTranscriptSources(second.getId(), null, String.valueOf(open.getId()));

        projectService.deleteProject(projectId);

        assertTrue(fileRepository.findById(kept.getId()).isEmpty());
        assertEquals(Boolean.TRUE, fileRepository.findById(first.getId()).orElseThrow().getAiBlocked());
        assertNull(fileRepository.findById(second.getId()).orElseThrow().getAiBlocked());
        projectService.deleteProject(other);
    }

    private ProjectFile caseFile(Long projectId, String name) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(projectId); f.setUserId(9000L); f.setName(name); f.setIsFolder(false); f.setIsDeleted(false);
        f.setSortOrder(0); f.setCreatedAt(LocalDateTime.now()); f.setUpdatedAt(LocalDateTime.now());
        return fileRepository.saveAndFlush(f);
    }

    /** What this computer keeps about a client assistant goes with the case, and only with that case (dev-board#3010). */
    @Test
    void deleteProject_removesWhatIsKeptAboutItsClientAssistant() throws IOException {
        Long projectId = seedProject();
        Long other = projectId * 10 + 1;   // starts with the same digits
        var mine = com.checkba.service.clientagent.ClientAgentBuilderService.settingKeys(projectId);
        var others = com.checkba.service.clientagent.ClientAgentBuilderService.settingKeys(other);
        assertEquals(3, mine.size());
        for (String key : mine) systemSettings.set(key, "{}");
        for (String key : others) systemSettings.set(key, "{}");

        projectService.deleteProject(projectId);

        for (String key : mine) assertNull(systemSettings.get(key, null), key);
        for (String key : others) { assertEquals("{}", systemSettings.get(key, null), key); systemSettings.remove(key); }
    }

    private com.checkba.model.entity.AddinGitRepoLink link(long user, long project) {
        var link = new com.checkba.model.entity.AddinGitRepoLink();
        link.setUserId(user);
        link.setCloudProjectId(project);
        link.setProvider("github");
        link.setOwner("synthetic");
        link.setRepo("repo");
        link.setBranch("main");
        link.setTokenEnc("synthetic-ciphertext");
        return gitRepoLinks.saveAndFlush(link);
    }

    /** The linked GitHub / Gitee repositories hold each member's access token. */
    @Test
    void deleteProject_removesTheGitLinksOfEveryMemberAndOnlyOfThisProject() throws IOException {
        Long projectId = seedProject();
        var mine = link(9001, projectId);
        var colleague = link(9002, projectId);
        var elsewhere = link(9001, projectId + 100_000);

        projectService.deleteProject(projectId);

        assertFalse(gitRepoLinks.existsById(mine.getId()));
        assertFalse(gitRepoLinks.existsById(colleague.getId()));
        assertTrue(gitRepoLinks.existsById(elsewhere.getId()));
        gitRepoLinks.deleteById(elsewhere.getId());
    }

    /** Checking the repository takes seconds; the project or the account can be gone when the answer is back. */
    @Test
    void aLinkThatArrivesAfterTheDeletionIsNotStored() throws IOException {
        Long projectId = seedProject();
        Long userId = users.findAll().get(0).getId();
        var link = new com.checkba.model.entity.AddinGitRepoLink();
        link.setUserId(userId);
        link.setCloudProjectId(projectId);
        link.setProvider("github");
        link.setOwner("synthetic");
        link.setRepo("late");
        link.setBranch("main");
        link.setTokenEnc("synthetic-ciphertext");
        var stored = gitRepoLinkStore.save(link);
        assertTrue(gitRepoLinks.existsById(stored.getId()));

        projectService.deleteProject(projectId);

        org.junit.jupiter.api.Assertions.assertEquals(0, gitRepoLinks.recordResult(stored.getId(), java.time.LocalDateTime.now(), null));
        link.setId(null);
        org.junit.jupiter.api.Assertions.assertNull(gitRepoLinkStore.save(link));
        Long other = seedProject();
        link.setCloudProjectId(other);
        link.setUserId(987_654_321L);
        org.junit.jupiter.api.Assertions.assertNull(gitRepoLinkStore.save(link), "account gone");
        link.setUserId(userId);
        var binding = new com.checkba.model.entity.AccountBinding();
        binding.setExternalAccountId("closed-on-website");
        binding.setUserId(userId);
        binding.setCreatedAt(java.time.LocalDateTime.now());
        binding.setClosedAt(java.time.Instant.now());
        bindings.saveAndFlush(binding);
        try {
            org.junit.jupiter.api.Assertions.assertNull(gitRepoLinkStore.save(link), "account closed on the website, its user row is still there");
        } finally {
            bindings.delete(binding);
        }
        org.junit.jupiter.api.Assertions.assertNotNull(gitRepoLinkStore.save(link));
        gitRepoLinkStore.deleteWithProject(other);
        assertFalse(projectRepository.existsById(other));
        assertTrue(gitRepoLinks.findByUserIdAndCloudProjectId(userId, other).isEmpty());
        assertTrue(gitRepoLinks.findByUserIdAndCloudProjectId(userId, projectId).isEmpty());
        assertTrue(gitRepoLinks.findByUserIdAndCloudProjectId(987_654_321L, other).isEmpty());
    }

    @Test
    void closingAnAccountRemovesItsGitLinksInEveryProjectAndNobodyElses() {
        var first = link(9101, 800_001);
        var second = link(9101, 800_002);
        var colleague = link(9102, 800_001);

        Long removed = new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                .execute(status -> gitRepoLinks.deleteByUserId(9101L));

        org.junit.jupiter.api.Assertions.assertEquals(2L, removed);
        assertFalse(gitRepoLinks.existsById(first.getId()));
        assertFalse(gitRepoLinks.existsById(second.getId()));
        assertTrue(gitRepoLinks.existsById(colleague.getId()));
        gitRepoLinks.deleteById(colleague.getId());
    }

    /** dev-board#2189: a desktop delete leaves a durable marker so the cloud directory drops the project too. */
    @Test
    void deleteProject_marksTheProjectForRemovalFromTheCloudDirectory() throws IOException {
        Long projectId = seedProject();
        assertFalse(directoryPurgeMarkers.pending().contains(projectId));
        projectService.deleteProject(projectId);
        assertTrue(directoryPurgeMarkers.pending().contains(projectId));
        directoryPurgeMarkers.clear(projectId);
    }

    /** 插件文档快照顶替前留下的旧内容在项目文件夹之外，删项目时一起清；别的项目的不动。 */
    @Test
    void deleteProject_removesTheKeptPreviousDocuments() throws IOException {
        Long projectId = seedProject();
        Path kept = storageResolver.globalRoot().resolve("mirror-previous");
        Path own = kept.resolve(projectId.toString()).resolve("a.docx");
        Path other = kept.resolve(projectId + "0").resolve("a.docx");
        for (Path file : java.util.List.of(own, other)) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, "旧内容");
        }
        projectService.deleteProject(projectId);
        assertFalse(Files.exists(own.getParent()));
        assertTrue(Files.exists(other));
    }

    @Test
    void deleteProject_clearsEveryProjectScopedTableAndOnDiskDirectory() throws IOException {
        Long projectId = seedProject();
        clientAgentCosts(projectId); // dev-board#3010
        clientAgentCosts(projectId + 100_000L);
        clientAgent(projectId);
        clientAgent(projectId + 100_000L);

        Path projectDir = storageResolver.projectRoot(projectId);
        Path gitDir = projectRepoService.gitDir(projectId);
        Files.createDirectories(projectDir.resolve("客户上传"));
        Files.writeString(projectDir.resolve("客户上传").resolve("尽调材料.txt"), "机密");
        Files.createDirectories(gitDir.resolve("objects"));
        projectRepoService.objects().put(projectId, new java.io.ByteArrayInputStream("synthetic media".getBytes()));

        projectService.deleteProject(projectId);
        assertFalse(Files.exists(projectRepoService.objects().projectRoot(projectId)));

        assertFalse(projectRepository.existsById(projectId), "project 行应被删除");
        assertTrue(memberRepository.findByProjectId(projectId).isEmpty(), "project_member 残留孤儿行");
        assertTrue(fileRepository.findByProjectId(projectId).isEmpty(), "project_file 残留孤儿行");
        assertTrue(variableRepository.findByProjectId(projectId).isEmpty(), "project_variables 残留孤儿行");
        assertTrue(profileFieldRepository.findByProjectId(projectId).isEmpty(), "project_profile_field 残留孤儿行");
        assertTrue(memoryRepository.findByProjectId(projectId).isEmpty(), "project_memory 残留孤儿行");
        assertTrue(invitationRepository.findByProjectIdAndType(projectId, "CLIENT").isEmpty(), "project_invitation 残留孤儿行");
        assertTrue(remoteRepository.findByProjectId(projectId).isEmpty(), "project_remote 残留孤儿行");
        assertTrue(taskRepository.findAll().stream().noneMatch(t -> projectId.equals(t.getProjectId())), "project_task 残留孤儿行");
        assertTrue(taskFileRepository.findAll().stream().noneMatch(f -> seededTaskId.equals(f.getTaskId())), "project_task_file 残留孤儿行（没有 project_id，要按 task id 级联）");
        assertTrue(aiMessageRepository.findByProjectIdOrderByCreatedAtAsc(projectId).isEmpty(), "project_ai_message 残留孤儿行");
        assertTrue(evidenceLinkRepository.findByProjectIdAndDocFileIdOrderByIdAsc(projectId, seededDocFileId).isEmpty(), "evidence_link 残留孤儿行");
        assertTrue(evidenceLinkTargetRepository.findByFileId(seededEvidenceFileId).isEmpty(), "evidence_link_target 残留孤儿行（没有 project_id，要按 link id 级联）");

        // What it cost stays for checking the spending (ProjectDeletionRetention); the rows hold numbers, times and amounts only.
        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(projectId, projectId + 100_000L), clientAgentSpends.findAll().stream().map(ClientAgentSpend::getProjectId).collect(java.util.stream.Collectors.toSet()), "client_agent_spend");
        org.junit.jupiter.api.Assertions.assertEquals(java.util.Set.of(projectId, projectId + 100_000L), clientAgentHolds.findAll().stream().map(ClientAgentHold::getProjectId).collect(java.util.stream.Collectors.toSet()), "client_agent_hold");
        // dev-board#3020: the assistant itself, of this case only although the client is the same.
        org.junit.jupiter.api.Assertions.assertEquals(List.of(projectId + 100_000L), clientAgents.findAll().stream().map(ClientAgent::getProjectId).toList(), "client_agent");
        org.junit.jupiter.api.Assertions.assertEquals(List.of(clientAgents.findAll().get(0).getId()), clientAgentDocs.findAll().stream().map(ClientAgentDoc::getAgentId).toList(), "client_agent_doc");
        org.junit.jupiter.api.Assertions.assertEquals(List.of(projectId + 100_000L), clientAgentMessages.findAll().stream().map(ClientAgentMessage::getProjectId).toList(), "client_agent_message");
        org.junit.jupiter.api.Assertions.assertEquals(List.of(projectId + 100_000L), clientAgentEscalations.findAll().stream().map(ClientAgentEscalation::getProjectId).toList(), "client_agent_escalation");

        assertFalse(Files.exists(projectDir), "项目目录仍留在磁盘上: " + projectDir);
        assertFalse(Files.exists(gitDir), "版本记录仓库仍留在磁盘上: " + gitDir);
    }

    /**
     * 版本管理留下的东西同样要跟着项目一起走：work_session 库行、记忆仓库的两个磁盘
     * 目录（裸库 + 物化工作树）、memory_remote 绑定行。
     *
     * <p>三样都不在既有清理范围里：work_session 没进 PROJECT_SCOPED_ENTITIES（本机实测
     * 315 行里 272 行是已删项目的孤儿），记忆仓库路径不在 projectRoot/gitDir 之下，
     * memory_remote 按 repoKey 建索引、没有 projectId 列，{@code delete from E where
     * e.projectId = :pid} 那套批量语句根本吃不到它。
     */
    @Test
    void deleteProject_clearsVersionControlRowsAndMemoryRepositories() throws IOException {
        Long projectId = seedProject();

        WorkSession session = new WorkSession();
        session.setProjectId(projectId);
        session.setBranchName("work/1001");
        session.setStartedAt(LocalDateTime.now());
        session.setStatus(WorkSession.Status.MERGED);
        session.setUserId(9000L);
        session.setSessionType(WorkSession.SessionType.WORK);
        workSessionRepository.save(session);

        String repoKey = MemoryRealm.project(projectId).repoKey();
        Path memoryGitDir = memoryRepoService.gitDir(repoKey);
        Path memoryWorkTree = memoryRepoService.workTree(repoKey);
        Files.createDirectories(memoryGitDir.resolve("objects"));
        Files.createDirectories(memoryWorkTree.resolve("project"));
        Files.writeString(memoryWorkTree.resolve("project").resolve("m1.md"), "记住这件事");

        MemoryRemote remote = new MemoryRemote();
        remote.setRepoKey(repoKey);
        remote.setUrl("https://example.invalid/git/" + repoKey + ".git");
        remote.setUsername("lzw");
        remote.setSecret("awdt_xxx");
        remote.setPendingUpload(false);
        remote.setCreatedAt(LocalDateTime.now());
        memoryRemoteRepository.save(remote);

        projectService.deleteProject(projectId);

        assertTrue(workSessionRepository.findByProjectIdOrderByStartedAtDesc(projectId).isEmpty(),
                "work_session 残留孤儿行");
        assertTrue(memoryRemoteRepository.findByRepoKey(repoKey).isEmpty(),
                "memory_remote 残留孤儿行（按 repoKey 建索引，projectId 批量删语句吃不到）");
        assertFalse(Files.exists(memoryGitDir), "记忆仓库仍留在磁盘上: " + memoryGitDir);
        assertFalse(Files.exists(memoryWorkTree), "记忆仓库工作树仍留在磁盘上: " + memoryWorkTree);
    }

    /** localRoot 非空的 IDE 化项目，目录是用户自己的文件夹，只能解绑不能删。 */
    @Test
    void deleteProject_keepsUserOwnedLocalRootDirectory() throws IOException {
        Path userFolder = Path.of("target", "test-local-root-delete-cascade").toAbsolutePath();
        Files.createDirectories(userFolder);
        Files.writeString(userFolder.resolve("用户自己的文件.txt"), "别删我");

        Project project = new Project();
        project.setName("本地文件夹项目");
        project.setProjectType("BLANK");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setUserId(9001L);
        project.setLocalRoot(userFolder.toString());
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        Long projectId = projectRepository.save(project).getId();

        projectService.deleteProject(projectId);

        assertFalse(projectRepository.existsById(projectId));
        assertTrue(Files.exists(userFolder.resolve("用户自己的文件.txt")), "用户自己的文件夹被误删");
    }

    @Test
    void objectDeletionFailureIsRetriedAndNeverFollowsExternalLink() throws IOException {
        Long projectId = seedProject();
        Path objectRoot = projectRepoService.objects().projectRoot(projectId);
        Path outside = Files.createTempDirectory("awd-delete-protected-");
        Files.writeString(outside.resolve("keep.txt"), "do not delete");
        Files.createDirectories(objectRoot.getParent());
        try {
            try { Files.createSymbolicLink(objectRoot, outside); }
            catch (UnsupportedOperationException | IOException e) {
                org.junit.jupiter.api.Assumptions.assumeTrue(false, "Symbolic links unavailable");
            }
            projectService.deleteProject(projectId);

            assertFalse(projectRepository.existsById(projectId));
            assertTrue(cleanupRecords.existsById(projectId), "没删成的要记着再删");
            assertTrue(Files.exists(objectRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertEquals("do not delete", Files.readString(outside.resolve("keep.txt")));

            Files.delete(objectRoot);
            Files.createDirectories(objectRoot);
            Files.writeString(objectRoot.resolve("left"), "left over");
            cleanups.sweep();
            assertFalse(Files.exists(objectRoot), "修好之后下一次清扫要删掉它");
            assertEquals("do not delete", Files.readString(outside.resolve("keep.txt")));
        } finally {
            ProjectCleanupService.deleteTree(objectRoot);
            Files.deleteIfExists(outside.resolve("keep.txt"));
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void deleteProject_clearsOnlyItsCompletionScope() {
        Long projectId = seedProject();
        Long otherProjectId = seedProject();
        saveCompletion("p:" + projectId, "待删除项目词条");
        saveCompletion("p:" + otherProjectId, "其他项目词条");
        saveCompletion("u:9000", "个人词条");

        projectService.deleteProject(projectId);

        assertTrue(completionEntryRepository.findByScopeKeyOrderByLastUsedAtDescIdDesc("p:" + projectId).isEmpty());
        assertFalse(completionEntryRepository.findByScopeKeyOrderByLastUsedAtDescIdDesc("p:" + otherProjectId).isEmpty());
        assertFalse(completionEntryRepository.findByScopeKeyOrderByLastUsedAtDescIdDesc("u:9000").isEmpty());
    }

    @Test
    void deleteProject_clearsItsChatSuggestionsAndPreservesOtherProjects() {
        Long projectId = seedProject();
        Long otherProjectId = seedProject();
        String suggestionId = saveSuggestion(projectId);
        String otherSuggestionId = saveSuggestion(otherProjectId);
        String markId = saveWithdrawalMark(projectId);
        String otherMarkId = saveWithdrawalMark(otherProjectId);

        projectService.deleteProject(projectId);

        assertFalse(chatSuggestionRepository.existsById(suggestionId), "已删项目的建议与修改反馈不应残留");
        assertTrue(aiMessageRepository.findByProjectIdOrderByCreatedAtAsc(projectId).isEmpty());
        assertTrue(chatSuggestionRepository.existsById(otherSuggestionId), "其他项目的建议不应被删除");
        assertFalse(chatSuggestionRepository.existsById(markId), "已删项目的撤回标记不应残留");
        assertTrue(chatSuggestionRepository.existsById(otherMarkId), "其他项目的撤回标记不应被删除");
        assertFalse(aiMessageRepository.findByProjectIdOrderByCreatedAtAsc(otherProjectId).isEmpty());
    }

    /** 撤回标记按案件记（dev-board#2793）：conversation_id 是 project-<id>，不是任何一条会话的 id。 */
    private String saveWithdrawalMark(Long projectId) {
        ChatSuggestion mark = new ChatSuggestion();
        mark.setId(UUID.randomUUID().toString());
        mark.setUserId(9000L);
        mark.setConversationId("project-" + projectId);
        mark.setSourceMessageId(1L);
        mark.setOutcome("withdrawn");
        mark.setCreatedAt(LocalDateTime.now());
        return chatSuggestionRepository.save(mark).getId();
    }

    private String saveSuggestion(Long projectId) {
        ProjectAiMessage message = aiMessageRepository.findByProjectIdOrderByCreatedAtAsc(projectId).get(0);
        message.setConversationId("delete-cascade-" + projectId);
        aiMessageRepository.save(message);
        ChatSuggestion suggestion = new ChatSuggestion();
        suggestion.setId(UUID.randomUUID().toString());
        suggestion.setUserId(message.getUserId());
        suggestion.setConversationId(message.getConversationId());
        suggestion.setSourceMessageId(message.getId());
        suggestion.setText("继续整理本项目材料");
        suggestion.setOutcome("edited");
        suggestion.setCorrection("先整理本项目合同材料");
        suggestion.setCreatedAt(LocalDateTime.now());
        return chatSuggestionRepository.save(suggestion).getId();
    }

    private void saveCompletion(String scopeKey, String text) {
        CompletionEntry entry = new CompletionEntry();
        entry.setScopeKey(scopeKey);
        entry.setText(text);
        entry.setKind("PHRASE");
        entry.setUses(1L);
        entry.setLastUsedAt(LocalDateTime.now());
        completionEntryRepository.save(entry);
    }

    private Long seededDocFileId;
    private Long seededEvidenceFileId;
    private Long seededTaskId;

    @Autowired private com.checkba.repository.ClientAgentSpendRepository clientAgentSpends;
    @Autowired private com.checkba.repository.ClientAgentHoldRepository clientAgentHolds;

    @Autowired private com.checkba.repository.ClientAgentRepository clientAgents;
    @Autowired private com.checkba.repository.ClientAgentDocRepository clientAgentDocs;
    @Autowired private com.checkba.repository.ClientAgentMessageRepository clientAgentMessages;
    @Autowired private com.checkba.repository.ClientAgentEscalationRepository clientAgentEscalations;

    private void clientAgent(Long projectId) {
        java.time.Instant now = java.time.Instant.now();
        ClientAgent agent = new ClientAgent();
        agent.setProjectId(projectId); agent.setOwnerUserId(9000L); agent.setDefinitionJson("{}"); agent.setStatus("ACTIVE"); agent.setVersion(1);
        agent.setPublishedAt(now); agent.setUpdatedAt(now);
        agent = clientAgents.save(agent);
        ClientAgentDoc doc = new ClientAgentDoc();
        doc.setAgentId(agent.getId()); doc.setPath("须知/a.md"); doc.setContent("合成笔记");
        clientAgentDocs.save(doc);
        ClientAgentMessage question = new ClientAgentMessage();
        question.setAgentId(agent.getId()); question.setProjectId(projectId); question.setClientUserId(9001L); question.setRole("CLIENT");
        question.setText("合成问题"); question.setStatus("done"); question.setCreatedAt(now);
        question = clientAgentMessages.save(question);
        ClientAgentEscalation todo = new ClientAgentEscalation();
        todo.setAgentId(agent.getId()); todo.setProjectId(projectId); todo.setClientUserId(9001L); todo.setQuestionMessageId(question.getId());
        todo.setQuestion("合成问题"); todo.setReason("OUT_OF_SCOPE"); todo.setStatus("OPEN"); todo.setCreatedAt(now);
        clientAgentEscalations.save(todo);
    }

    private void clientAgentCosts(Long projectId) {
        ClientAgentSpend spend = new ClientAgentSpend();
        spend.setProjectId(projectId); spend.setClientUserId(9001L); spend.setMonth("2026-12"); spend.setCurrency("CNY"); spend.setUsedMicros(5);
        clientAgentSpends.save(spend);
        ClientAgentHold hold = new ClientAgentHold();
        hold.setProjectId(projectId); hold.setClientUserId(9001L); hold.setMonth("2026-12"); hold.setAgentId(1L); hold.setModel("synthetic");
        hold.setInputPrice(1); hold.setOutputPrice(1); hold.setMostMicros(5); hold.setState(ClientAgentHold.HELD); hold.setCreatedAt(java.time.Instant.now());
        clientAgentHolds.save(hold);
    }

    private Long seedProject() {
        Project project = new Project();
        project.setName("待删项目");
        project.setProjectType("BLANK");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setUserId(9000L);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        Long projectId = projectRepository.save(project).getId();

        ProjectMember member = new ProjectMember();
        member.setProjectId(projectId);
        member.setUserId(9000L);
        member.setRole("ADMIN");
        memberRepository.save(member);

        ProjectFile file = new ProjectFile();
        file.setProjectId(projectId);
        file.setIsFolder(false);
        file.setName("尽调材料.txt");
        file.setSortOrder(0);
        file.setUserId(9000L);
        file.setIsDeleted(false);
        file.setFilePath("projects/" + projectId + "/客户上传/尽调材料.txt");
        seededEvidenceFileId = fileRepository.save(file).getId();
        seededDocFileId = seededEvidenceFileId + 100_000L; // 报告文档 id 只是裸 Long，不必真有行

        EvidenceLink link = new EvidenceLink();
        link.setProjectId(projectId);
        link.setDocFileId(seededDocFileId);
        link.setLinkKey("EVID_DELETECASCADE0000000000001");
        link.setAnchorText("收购人成立于 2020 年");
        link.setCreatedAt(LocalDateTime.now());
        link.setUpdatedAt(LocalDateTime.now());
        Long linkId = evidenceLinkRepository.save(link).getId();

        EvidenceLinkTarget target = new EvidenceLinkTarget();
        target.setLinkId(linkId);
        target.setFileId(seededEvidenceFileId);
        target.setCreatedAt(LocalDateTime.now());
        evidenceLinkTargetRepository.save(target);

        ProjectVariable variable = new ProjectVariable();
        variable.setProjectId(projectId);
        variable.setName("公司名");
        variable.setValue("某某有限公司");
        variable.setType("TEXT");
        variableRepository.save(variable);

        ProjectProfileField field = new ProjectProfileField();
        field.setProjectId(projectId);
        field.setFieldKey("client");
        field.setFieldValue("某某");
        field.setSource("user");
        field.setUid(UUID.randomUUID().toString());
        profileFieldRepository.save(field);

        ProjectMemory memory = new ProjectMemory();
        memory.setProjectId(projectId);
        memory.setProjectName("待删项目");
        memoryRepository.save(memory);

        ProjectInvitation invitation = new ProjectInvitation();
        invitation.setProjectId(projectId);
        invitation.setAccessCode("CODE" + projectId);
        invitation.setType("CLIENT");
        invitation.setRelatedUserId(9002L);
        invitationRepository.save(invitation);

        ProjectRemote remote = new ProjectRemote();
        remote.setProjectId(projectId);
        remote.setConnectionId(1L);
        remote.setPendingUpload(false);
        remote.setCreatedAt(LocalDateTime.now());
        remoteRepository.save(remote);

        ProjectTask task = new ProjectTask();
        task.setUid(UUID.randomUUID().toString());
        task.setProjectId(projectId);
        task.setTitle("开庭");
        task.setDueDate(LocalDate.now());
        task.setStatus("OPEN");
        task.setSource("user");
        task.setUserId(9000L);
        taskRepository.save(task);
        seededTaskId = task.getId();
        taskFileRepository.save(new ProjectTaskFile(task.getId(), seededDocFileId));

        ProjectAiMessage message = new ProjectAiMessage();
        message.setProjectId(projectId);
        message.setUserId(9000L);
        message.setRole("USER");
        message.setContent("你好");
        message.setCreatedAt(LocalDateTime.now());
        aiMessageRepository.save(message);

        return projectId;
    }
}
