// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory.document;

import com.checkba.model.entity.MemoryEntry;
import com.checkba.model.entity.Project;
import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.repository.MemoryEntryRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectMemberService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@DataJpaTest(properties = {
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "memory.context.organization-timeout-ms=100"
})
@Import({MemoryDocumentService.class, com.checkba.service.ai.memory.ProjectFactAccess.class})
class MemoryDocumentServiceTest {

    @Autowired private MemoryDocumentService service;
    @Autowired private ProjectRepository projects;
    @Autowired private MemoryEntryRepository legacyEntries;
    @Autowired private MemoryDocumentRepository documents;
    @Autowired private com.checkba.repository.ProjectMemoryRepository projectMemories;
    @MockBean private ProjectMemberService projectMembers;
    @MockBean private MemoryOrganizationGateway organizations;
    @MockBean private com.checkba.service.mobile.CloudStorageQuotaService cloudQuota;
    @MockBean private com.checkba.repository.UserRepository cloudUsers;

    @BeforeEach
    void defaultOrganizationSpacesAreUnavailable() {
        when(organizations.listSpaces(anyLong())).thenReturn(List.of(
                MemorySpaceView.unavailable("team", "团队记忆", "尚未加入团队"),
                MemorySpaceView.unavailable("firm", "律所记忆", "尚未加入律所")));
    }

    private void enableCloud() {
        when(cloudQuota.isEnabled()).thenReturn(true);
        when(cloudQuota.postpaidEnabled()).thenReturn(true);when(cloudQuota.postpaidFor(anyLong())).thenReturn(true);
        when(cloudQuota.canRead(anyLong())).thenReturn(true);
    }

    /** dev-board#2801: the record behind every turn is visible to the lawyer and can be cleared by a writer only. */
    @Test
    void theProjectFactCardIsShownAndCleared() {
        Project project = project(81L, "青禾项目");
        projectMemories.saveAndFlush(com.checkba.model.entity.ProjectMemory.builder().projectId(project.getId())
                .targetCompany("青禾示例有限公司").build());
        when(projectMembers.hasReadPermission(project.getId(), 81L)).thenReturn(true);
        String id = space(service.listSpaces(81L, project.getId()), "project").id();

        assertTrue(service.projectFacts(81L, id).contains("青禾示例有限公司"));
        assertThrows(MemoryDocumentException.class, () -> service.clearProjectFacts(81L, id), "readers cannot clear");
        assertThrows(MemoryDocumentException.class, () -> service.projectFacts(83L, id));

        when(projectMembers.hasWritePermission(project.getId(), 81L)).thenReturn(true);
        service.clearProjectFacts(81L, id);
        assertEquals("", service.projectFacts(81L, id));
        assertTrue(projectMemories.findByProjectId(project.getId()).isEmpty());

        when(projectMembers.isClient(project.getId(), 81L)).thenReturn(true);
        assertThrows(MemoryDocumentException.class, () -> service.projectFacts(81L, id));
    }

    @Autowired private com.checkba.repository.ProjectAiMessageRepository messages;

    /**
     * A matter with two lawyers: each sees on the fact card only what came from their own conversations.
     * Facts from the other lawyer's conversations, and facts whose source cannot be found, are not returned.
     */
    @Test
    void aSharedMattersFactCardShowsEachLawyerOnlyFactsFromTheirOwnConversations() {
        Project project = project(91L, "共享示例项目");
        Long pid = project.getId();
        sharedWith(pid, 92L);
        conversation("conv-owner-a", pid, 91L);
        conversation("conv-member-b", pid, 92L);
        conversation("conv-b-elsewhere", pid + 1000, 92L);
        fact(pid, "conv-owner-a", "fact", "交易对价", "甲方私下报价八千万");
        fact(pid, "conv-owner-a", "conclusion", "核查结论", "甲的核查结论");
        fact(pid, "conv-member-b", "fact", "标的公司", "乙示例标的有限公司");
        fact(pid, "conv-member-b", "fact", "签约地点", "乙说的签约地点");
        fact(pid, "conv-b-elsewhere", "fact", "别处事实", "别的项目里的对话");
        fact(pid, null, "fact", "无对话", "没有来源对话的事实");
        projectMemories.saveAndFlush(com.checkba.model.entity.ProjectMemory.builder().projectId(pid)
                .targetCompany("乙示例标的有限公司")
                .keyVariables(new java.util.LinkedHashMap<>(java.util.Map.of(
                        "交易对价", "甲方私下报价八千万", "签约地点", "乙说的签约地点",
                        "别处事实", "别的项目里的对话", "无对话", "没有来源对话的事实", "旧事实", "查不到来源的旧事实")))
                .checkConclusions(new java.util.ArrayList<>(List.of(new java.util.LinkedHashMap<>(java.util.Map.of(
                        "topic", "核查结论", "conclusion", "甲的核查结论")))))
                .parties(new java.util.ArrayList<>(List.of(new java.util.LinkedHashMap<>(java.util.Map.of(
                        "role", "甲方", "name", "无来源的当事人")))))
                .legalRefs(new java.util.ArrayList<>(List.of("《示例法》第十条")))
                .build());
        String idB = space(service.listSpaces(92L, pid), "project").id();

        String seenByB = service.projectFacts(92L, idB);
        assertTrue(seenByB.contains("乙示例标的有限公司"), seenByB);
        assertTrue(seenByB.contains("乙说的签约地点"), seenByB);
        for (String hidden : List.of("甲方私下报价八千万", "甲的核查结论", "别的项目里的对话", "没有来源对话的事实",
                "查不到来源的旧事实", "无来源的当事人", "《示例法》第十条")) {
            assertFalse(seenByB.contains(hidden), "B must not see: " + hidden);
        }

        String seenByA = service.projectFacts(91L, idB);
        assertTrue(seenByA.contains("甲方私下报价八千万"), seenByA);
        assertTrue(seenByA.contains("甲的核查结论"), seenByA);
        for (String hidden : List.of("乙示例标的有限公司", "乙说的签约地点", "查不到来源的旧事实", "无来源的当事人")) {
            assertFalse(seenByA.contains(hidden), "A must not see: " + hidden);
        }

        // B clears: only what B could see goes; A's facts and the unsourced ones stay for A and the AI.
        when(projectMembers.hasWritePermission(pid, 92L)).thenReturn(true);
        service.clearProjectFacts(92L, idB);
        assertEquals("", service.projectFacts(92L, idB));
        String afterClear = service.projectFacts(91L, idB);
        assertTrue(afterClear.contains("甲方私下报价八千万"), afterClear);
        com.checkba.model.entity.ProjectMemory stored = projectMemories.findByProjectId(pid).orElseThrow();
        assertNull(stored.getTargetCompany());
        assertFalse(stored.getKeyVariables().containsKey("签约地点"));
        assertEquals("查不到来源的旧事实", stored.getKeyVariables().get("旧事实"));
        assertEquals(1, stored.getParties().size());
    }

    /** One lawyer on a matter: the card is shown in full, old facts with no known source included. */
    @Test
    void aMatterWithOneLawyerShowsTheWholeCard() {
        Project project = project(95L, "单人示例项目");
        Long pid = project.getId();
        when(projectMembers.hasReadPermission(pid, 95L)).thenReturn(true);
        when(projectMembers.getProjectMembers(pid)).thenReturn(List.of(member(pid, 95L)));
        projectMemories.saveAndFlush(com.checkba.model.entity.ProjectMemory.builder().projectId(pid)
                .keyVariables(new java.util.LinkedHashMap<>(java.util.Map.of("旧事实", "查不到来源的旧事实")))
                .parties(new java.util.ArrayList<>(List.of(new java.util.LinkedHashMap<>(java.util.Map.of(
                        "role", "甲方", "name", "无来源的当事人")))))
                .build());
        String id = space(service.listSpaces(95L, pid), "project").id();
        String seen = service.projectFacts(95L, id);
        assertTrue(seen.contains("查不到来源的旧事实"), seen);
        assertTrue(seen.contains("无来源的当事人"), seen);
    }

    private void sharedWith(Long projectId, Long memberId) {
        when(projectMembers.hasReadPermission(projectId, memberId)).thenReturn(true);
        when(projectMembers.hasReadPermission(eq(projectId), eq(projects.findById(projectId).orElseThrow().getUserId())))
                .thenReturn(true);
        when(projectMembers.getProjectMembers(projectId)).thenReturn(List.of(member(projectId, memberId)));
    }

    private static com.checkba.model.entity.ProjectMember member(Long projectId, Long userId) {
        com.checkba.model.entity.ProjectMember m = new com.checkba.model.entity.ProjectMember();
        m.setProjectId(projectId);
        m.setUserId(userId);
        return m;
    }

    private void conversation(String conversationId, Long projectId, Long userId) {
        com.checkba.model.entity.ProjectAiMessage m = new com.checkba.model.entity.ProjectAiMessage();
        m.setConversationId(conversationId);
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setRole("USER");
        m.setContent("示例对话");
        messages.saveAndFlush(m);
    }

    private void fact(Long projectId, String conversationId, String type, String key, String value) {
        legacyEntries.saveAndFlush(MemoryEntry.builder().projectId(projectId).conversationId(conversationId)
                .memoryType(type).memoryKey(key).memoryValue(value).scope(MemoryEntry.MemoryScope.PROJECT).build());
    }

    @Test
    void frozenOrUnfundedReadsCannotRecreateAnIndex() {
        String id=space(service.listSpaces(71L,null),"user").id();
        enableCloud();
        when(cloudQuota.canRead(71L)).thenReturn(false);
        assertThrows(MemoryDocumentException.class,()->service.read(71L,id,"remember.md"));
        assertTrue(documents.findBySpaceIdAndPath(id,"remember.md").isEmpty());
        when(cloudQuota.canRead(71L)).thenReturn(true);
        org.mockito.Mockito.doThrow(new IllegalArgumentException("epoch denied")).when(cloudQuota).requirePersistentCapacity(71L,0);
        assertThrows(IllegalArgumentException.class,()->service.listFiles(71L,id));
        assertTrue(documents.findBySpaceIdAndPath(id,"remember.md").isEmpty());
    }

    @Test
    void cloudPublicationMetersAndChecksActualUsageForTheSpaceOwner() {
        String id=space(service.listSpaces(72L,null),"user").id();
        enableCloud();
        service.write(72L,id,"facts.md","# Facts\nAccount-owned content",0);
        org.mockito.Mockito.verify(cloudQuota,org.mockito.Mockito.atLeastOnce()).requirePersistentCapacity(72L,0);
        org.mockito.Mockito.verify(cloudQuota,org.mockito.Mockito.atLeastOnce()).requireCurrentPersistentUsage(72L);
        assertEquals("# Facts\nAccount-owned content",service.read(72L,id,"facts.md").content());
    }

    @Test
    void sharedProjectUsesProjectEpochAndCapacityRatherThanTheMembersPersonalEpoch() {
        Project project=project(75L,"Shared cloud memory");
        project.setCloudOwnership("PERSONAL");project.setCloudBillingOwnerId(75L);projects.saveAndFlush(project);
        when(projectMembers.hasReadPermission(project.getId(),76L)).thenReturn(true);
        when(projectMembers.hasWritePermission(project.getId(),76L)).thenReturn(true);
        String id=space(service.listSpaces(76L,project.getId()),"project").id();
        enableCloud();
        var file=service.write(76L,id,"facts.md","# Shared facts",0);
        org.mockito.Mockito.verify(cloudQuota,org.mockito.Mockito.atLeastOnce()).requireProjectCapacity(project.getId(),0);
        org.mockito.Mockito.verify(cloudQuota,org.mockito.Mockito.atLeastOnce()).requireCurrentProjectUsage(project.getId());
        org.mockito.Mockito.verify(cloudQuota,org.mockito.Mockito.never()).requireCurrentPersistentUsage(75L);
        when(cloudUsers.lockStorageOwner(75L)).thenReturn(java.util.Optional.of(new com.checkba.model.entity.User()));
        when(cloudQuota.cloudAccess(75L)).thenReturn(java.util.Map.of("epoch",9,"frozen",false));
        var request=new org.springframework.mock.web.MockHttpServletRequest();request.addHeader("X-Cloud-Epoch","2");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            service.delete(76L,id,file.path(),file.revision());
            org.mockito.Mockito.verify(cloudQuota).requireProjectEpoch(project.getId());
            org.mockito.Mockito.verify(cloudQuota).storageChanging(75L);
            assertTrue(documents.findBySpaceIdAndPath(id,file.path()).orElseThrow().isDeleted());
        } finally {org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();}
    }

    @Test
    void legacyImportsCannotBypassCloudPublicationGuard() {
        MemoryEntry entry=new MemoryEntry();entry.setScope(MemoryEntry.MemoryScope.USER);entry.setUserId(73L);
        entry.setMemoryKey("legacy");entry.setMemoryValue("old content");
        enableCloud();
        org.mockito.Mockito.doThrow(new IllegalArgumentException("frozen")).when(cloudQuota).requirePersistentCapacity(73L,0);
        assertThrows(IllegalArgumentException.class,()->service.migrateLegacyEntry(entry));
        assertNull(entry.getUid(),"no legacy mutation before authorization");
    }

    @Test
    void overLimitDeletionCanReduceExistingContentButStaleEpochCannot() {
        String id=space(service.listSpaces(74L,null),"user").id();
        var file=service.write(74L,id,"facts.md","# Remove me",0);
        enableCloud();
        when(cloudUsers.lockStorageOwner(74L)).thenReturn(java.util.Optional.of(new com.checkba.model.entity.User()));
        when(cloudQuota.cloudAccess(74L)).thenReturn(java.util.Map.of("epoch",2,"frozen",false,"canWrite",false));
        var request=new org.springframework.mock.web.MockHttpServletRequest();request.addHeader("X-Cloud-Epoch","1");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            assertThrows(MemoryDocumentException.class,()->service.delete(74L,id,file.path(),file.revision()));
            request.removeHeader("X-Cloud-Epoch");request.addHeader("X-Cloud-Epoch","2");
            service.delete(74L,id,file.path(),file.revision());
            assertTrue(documents.findBySpaceIdAndPath(id,file.path()).orElseThrow().isDeleted());
            org.mockito.Mockito.verify(cloudQuota).storageChanging(74L);
            org.mockito.Mockito.verify(cloudQuota,org.mockito.Mockito.never()).requirePersistentCapacity(anyLong(),anyLong());
        } finally {org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();}
    }

    // Patrol 1205-0310: after a matter is renamed, Settings > Memory and the model's
    // memory heading must use the new name, not the one the space was created with.
    @Test
    void renamedMatterRenamesItsMemorySpace() {
        Project project = project(12L, "Patrol Matter 巡检");
        when(projectMembers.hasReadPermission(project.getId(), 12L)).thenReturn(true);
        when(projectMembers.hasWritePermission(project.getId(), 12L)).thenReturn(true);
        String spaceId = space(service.listSpaces(12L, project.getId()), "project").id();
        assertEquals("Patrol Matter 巡检", space(service.listSpaces(12L, project.getId()), "project").label());

        project.setName("Patrol Matter 巡检 R");
        projects.saveAndFlush(project);

        MemorySpaceView renamed = space(service.listSpaces(12L, project.getId()), "project");
        assertEquals(spaceId, renamed.id());
        assertEquals("Patrol Matter 巡检 R", renamed.label());
        String context = service.contextIndexes(12L, project.getId(), 4000);
        assertTrue(context.contains("## Patrol Matter 巡检 R [project]"), context);
        assertFalse(context.contains("## Patrol Matter 巡检 [project]"), context);
    }

    @Test
    void projectDocumentCannotAppearForAnotherProjectsUser() {
        Project a = project(11L, "A 项目");
        Project b = project(22L, "B 项目");
        when(projectMembers.hasReadPermission(a.getId(), 11L)).thenReturn(true);
        when(projectMembers.hasWritePermission(a.getId(), 11L)).thenReturn(true);
        when(projectMembers.hasReadPermission(a.getId(), 22L)).thenReturn(false);
        when(projectMembers.hasReadPermission(b.getId(), 22L)).thenReturn(true);
        when(projectMembers.hasWritePermission(b.getId(), 22L)).thenReturn(true);

        String aSpace = space(service.listSpaces(11L, a.getId()), "project").id();
        service.write(11L, aSpace, "facts.md", "# A 的事实\n\n只属于 A 项目。", 0);

        MemoryDocumentException denied = assertThrows(MemoryDocumentException.class,
                () -> service.listFiles(22L, aSpace));
        assertEquals(403, denied.status());
        assertTrue(service.listFiles(22L,
                space(service.listSpaces(22L, b.getId()), "project").id()).stream()
                .noneMatch(f -> f.content() != null && f.content().contains("只属于 A 项目")));
    }

    @Test
    void clientsCannotReadProjectMemoryEvenWithAdminWritePermission() {
        Project project = project(31L, "内部材料项目");
        when(projectMembers.hasReadPermission(project.getId(), 31L)).thenReturn(true);
        when(projectMembers.hasWritePermission(project.getId(), 31L)).thenReturn(true);
        String projectSpace = space(service.listSpaces(31L, project.getId()), "project").id();
        MemoryFileView secret = service.write(31L, projectSpace, "private-extract.md",
                "# 私有材料摘录\n\nPRIVATE-MEMORY-CANARY", 0);

        for (long clientId : List.of(32L, 33L)) {
            when(projectMembers.hasReadPermission(project.getId(), clientId)).thenReturn(true);
            // The second case models global CLIENT + project ADMIN/OWNER: the unified
            // isClient predicate must win even if another caller reports write permission.
            when(projectMembers.hasWritePermission(project.getId(), clientId)).thenReturn(clientId == 33L);
            when(projectMembers.isClient(project.getId(), clientId)).thenReturn(true);
            String personalSpace = space(service.listSpaces(clientId, null), "user").id();
            service.write(clientId, personalSpace, "client-preferences.md", "个人偏好", 0);
            MemorySpaceView hidden = space(service.listSpaces(clientId, project.getId()), "project");
            assertNull(hidden.id());
            assertEquals("项目记忆", hidden.label());
            assertFalse(hidden.readable());
            assertFalse(hidden.writable());
            assertFalse(hidden.available());
            // Personal memory stays available to tools that list all spaces in a project context.
            assertEquals(personalSpace, space(service.listSpaces(clientId, project.getId()), "user").id());
            String indexes = service.contextIndexes(clientId, project.getId(), 16_000);
            assertTrue(indexes.contains("client-preferences.md"));
            assertFalse(indexes.contains("private-extract.md"));
            assertFalse(indexes.contains("内部材料项目"));
            assertFalse(indexes.contains(projectSpace));
            assertFalse(indexes.contains("PRIVATE-MEMORY-CANARY"));
            assertProjectMemoryDenied(clientId, projectSpace, secret);
        }
        assertEquals("# 私有材料摘录\n\nPRIVATE-MEMORY-CANARY",
                service.read(31L, projectSpace, secret.path()).content());
    }

    @Test
    void projectMemoryReadAccessIsRecheckedAfterRemovalAndAllowsReadOnlyStaff() {
        Project project = project(41L, "权限撤销项目");
        when(projectMembers.hasReadPermission(project.getId(), 41L)).thenReturn(true);
        when(projectMembers.hasWritePermission(project.getId(), 41L)).thenReturn(true);
        String projectSpace = space(service.listSpaces(41L, project.getId()), "project").id();
        MemoryFileView secret = service.write(41L, projectSpace, "facts.md", "STAFF-CANARY", 0);
        long readerId = 42L;
        when(projectMembers.hasReadPermission(project.getId(), readerId)).thenReturn(true);
        when(projectMembers.hasWritePermission(project.getId(), readerId)).thenReturn(false);

        assertTrue(space(service.listSpaces(readerId, project.getId()), "project").readable());
        assertFalse(space(service.listSpaces(readerId, project.getId()), "project").writable());
        assertEquals(secret.content(), service.download(readerId, projectSpace, secret.path()));
        assertEquals(secret.path(), service.search(readerId, projectSpace, "STAFF-CANARY", 5).get(0).path());
        assertTrue(service.contextIndexes(readerId, project.getId(), 16_000).contains("facts.md"));
        assertDenied(() -> service.write(readerId, projectSpace, secret.path(), "cannot overwrite", secret.revision()));

        // A previously known space id is not a capability after membership is revoked.
        when(projectMembers.hasReadPermission(project.getId(), readerId)).thenReturn(false);
        assertDenied(() -> service.listSpaces(readerId, project.getId()));
        assertDenied(() -> service.contextIndexes(readerId, project.getId(), 16_000));
        assertProjectMemoryDenied(readerId, projectSpace, secret);
    }

    @Test
    void clientPersonalMemoryRemainsOwnerOnly() {
        long clientId = 51L;
        when(projectMembers.isClient(anyLong(), eq(clientId))).thenReturn(true);
        String ownSpace = space(service.listSpaces(clientId, null), "user").id();
        MemoryFileView note = service.write(clientId, ownSpace, "preferences.md", "PERSONAL-CANARY", 0);
        assertEquals(note.content(), service.download(clientId, ownSpace, note.path()));
        assertEquals(note.path(), service.search(clientId, ownSpace, "PERSONAL-CANARY", 5).get(0).path());
        assertTrue(service.contextIndexes(clientId, null, 16_000).contains("preferences.md"));
        assertAll(
                () -> assertDenied(() -> service.listFiles(52L, ownSpace)),
                () -> assertDenied(() -> service.read(52L, ownSpace, note.path())),
                () -> assertDenied(() -> service.download(52L, ownSpace, note.path())),
                () -> assertDenied(() -> service.search(52L, ownSpace, "PERSONAL-CANARY", 5)),
                () -> assertDenied(() -> service.write(52L, ownSpace, note.path(), "overwrite", note.revision())));
    }

    private void assertProjectMemoryDenied(Long userId, String spaceId, MemoryFileView secret) {
        assertAll(
                () -> assertDenied(() -> service.listFiles(userId, spaceId)),
                () -> assertDenied(() -> service.read(userId, spaceId, secret.path())),
                () -> assertDenied(() -> service.download(userId, spaceId, secret.path())),
                () -> assertDenied(() -> service.search(userId, spaceId, "CANARY", 5)),
                () -> assertDenied(() -> service.write(userId, spaceId, secret.path(), "overwrite", secret.revision())),
                () -> assertDenied(() -> service.delete(userId, spaceId, secret.path(), secret.revision())));
    }

    private static void assertDenied(org.junit.jupiter.api.function.Executable action) {
        assertEquals(403, assertThrows(MemoryDocumentException.class, action).status());
    }

    @Test
    void topicLinksResolveAndDeleteKeepsIndexValid() {
        Project project = project(7L, "尽调项目");
        when(projectMembers.hasReadPermission(project.getId(), 7L)).thenReturn(true);
        when(projectMembers.hasWritePermission(project.getId(), 7L)).thenReturn(true);
        String spaceId = space(service.listSpaces(7L, project.getId()), "project").id();

        MemoryFileView topic = service.write(7L, spaceId, "decisions.md",
                "# 决策\n\n采用分步交割。", 0);
        MemoryFileView index = service.read(7L, spaceId, "remember.md");
        assertTrue(index.content().contains("[决策](decisions.md)"));
        assertEquals("采用分步交割。", service.read(7L, spaceId, "decisions.md")
                .content().lines().skip(2).findFirst().orElseThrow());

        service.delete(7L, spaceId, topic.path(), topic.revision());
        MemoryFileView afterDelete = service.read(7L, spaceId, "remember.md");
        assertFalse(afterDelete.content().contains("(decisions.md)"));
        assertEquals(List.of("remember.md"), service.listFiles(7L, spaceId).stream()
                .map(MemoryFileView::path).toList());
    }

    @Test
    void indexEditPreservesManagedTopicLinksAndRejectsDanglingMarkdownLinks() {
        String userSpace = space(service.listSpaces(7L, null), "user").id();
        service.write(7L, userSpace, "facts.md", "# 事实\n\n有效内容", 0);
        MemoryFileView index = service.read(7L, userSpace, "remember.md");

        MemoryFileView edited = service.write(7L, userSpace, "remember.md",
                "# 我的记忆\n\n模型撰写的正文。\n", index.revision());
        assertTrue(edited.content().contains("模型撰写的正文。"));
        assertTrue(edited.content().contains("[事实](facts.md)"));

        MemoryDocumentException dangling = assertThrows(MemoryDocumentException.class,
                () -> service.write(7L, userSpace, "remember.md",
                        "# 我的记忆\n\n[不存在](missing.md)\n", edited.revision()));
        assertEquals(400, dangling.status());
    }

    @Test
    void editingTopicHeadingRefreshesManagedIndexLabel() {
        String userSpace = space(service.listSpaces(8L, null), "user").id();
        MemoryFileView topic = service.write(8L, userSpace, "deal.md", "# 收购\n\n旧标题", 0);

        service.write(8L, userSpace, "deal.md", "# 出售\n\n新标题", topic.revision());

        String index = service.read(8L, userSpace, "remember.md").content();
        assertTrue(index.contains("[出售](deal.md)"));
        assertFalse(index.contains("[收购](deal.md)"));
    }

    @Test
    void traversalAndNonMarkdownPathsAreRejected() {
        String userSpace = space(service.listSpaces(9L, null), "user").id();
        for (String path : List.of("../secret.md", "/tmp/secret.md", "a\\..\\secret.md", "notes.txt")) {
            MemoryDocumentException error = assertThrows(MemoryDocumentException.class,
                    () -> service.write(9L, userSpace, path, "x", 0));
            assertEquals(400, error.status(), path);
        }
        MemoryDocumentException oversized = assertThrows(MemoryDocumentException.class,
                () -> service.write(9L, userSpace, "large.md", "中".repeat(50_000), 0));
        assertEquals(400, oversized.status());
    }

    @Test
    void staleRevisionReturnsConflictWithoutOverwriting() {
        String userSpace = space(service.listSpaces(9L, null), "user").id();
        MemoryFileView created = service.write(9L, userSpace, "preferences.md", "第一版", 0);
        MemoryFileView updated = service.write(9L, userSpace, "preferences.md", "第二版", created.revision());

        MemoryDocumentException conflict = assertThrows(MemoryDocumentException.class,
                () -> service.write(9L, userSpace, "preferences.md", "陈旧覆盖", created.revision()));
        assertEquals(409, conflict.status());
        assertEquals(updated.revision(), service.read(9L, userSpace, "preferences.md").revision());
        assertEquals("第二版", service.read(9L, userSpace, "preferences.md").content());
    }

    @Test
    void deletedLegacyDocumentIsNotResurrectedByRepeatedMigration() {
        MemoryEntry legacy = MemoryEntry.builder()
                .userId(5L)
                .scope(MemoryEntry.MemoryScope.USER)
                .memoryType(MemoryEntry.MemoryType.PREFERENCE)
                .memoryKey("称谓")
                .memoryValue("使用陆律师")
                .build();
        legacy.setUid(UUID.randomUUID().toString());
        legacy = legacyEntries.saveAndFlush(legacy);

        MemoryFileView migrated = service.migrateLegacyEntry(legacy);
        assertEquals(MemoryEntry.MemoryScope.USER,
                legacyEntries.findFirstByUid(legacy.getUid()).orElseThrow().getScope());
        service.delete(5L, space(service.listSpaces(5L, null), "user").id(),
                migrated.path(), migrated.revision());
        assertNull(service.migrateLegacyEntry(legacy));
        assertTrue(documents.findBySourceMemoryUid(legacy.getUid()).orElseThrow().isDeleted());
    }

    @Test
    void sourceTombstoneDeletesLegacyRowAndDocumentTogether() {
        MemoryEntry legacy = MemoryEntry.builder()
                .userId(6L).scope(MemoryEntry.MemoryScope.USER)
                .memoryType(MemoryEntry.MemoryType.PREFERENCE)
                .memoryKey("称谓").memoryValue("使用陆律师").build();
        legacy.setUid(UUID.randomUUID().toString());
        legacy = legacyEntries.saveAndFlush(legacy);
        MemoryFileView migrated = service.migrateLegacyEntry(legacy);

        service.tombstoneSourceAndDeleteLegacy(legacy.getUid());

        assertTrue(legacyEntries.findFirstByUid(legacy.getUid()).isEmpty());
        assertTrue(documents.findBySourceMemoryUid(legacy.getUid()).orElseThrow().isDeleted());
        String index = service.read(6L, space(service.listSpaces(6L, null), "user").id(), "remember.md").content();
        assertFalse(index.contains("(" + migrated.path() + ")"));
    }

    @Test
    void supersededLegacyTopicUpdatesIndexWithoutDuplicateLinksAndPreservesCleanEntryValue() {
        Project project = project(18L, "并购项目");
        when(projectMembers.hasReadPermission(project.getId(), 18L)).thenReturn(true);
        when(projectMembers.hasWritePermission(project.getId(), 18L)).thenReturn(true);

        MemoryEntry first = MemoryEntry.builder()
                .projectId(project.getId()).userId(18L).scope(MemoryEntry.MemoryScope.PROJECT)
                .memoryType(MemoryEntry.MemoryType.DECISION)
                .memoryKey("交易对价").memoryValue("首期估值 5000 万元").build();
        first.setUid(UUID.randomUUID().toString());
        first = legacyEntries.saveAndFlush(first);
        MemoryFileView firstView = service.migrateLegacyEntry(first);

        MemoryEntry second = MemoryEntry.builder()
                .projectId(project.getId()).userId(18L).scope(MemoryEntry.MemoryScope.PROJECT)
                .memoryType(MemoryEntry.MemoryType.DECISION)
                .memoryKey("交易对价").memoryValue("经补充协议调整为 6000 万元").build();
        second.setUid(UUID.randomUUID().toString());
        second = legacyEntries.saveAndFlush(second);
        MemoryFileView secondView = service.migrateLegacyEntry(second);

        String projectSpaceId = space(service.listSpaces(18L, project.getId()), "project").id();
        String indexContent = service.read(18L, projectSpaceId, "remember.md").content();
        assertFalse(indexContent.contains("(" + firstView.path() + ")"),
                "旧版本 legacy 链接应从 remember.md 索引中退场: " + indexContent);
        assertTrue(indexContent.contains("[交易对价](" + secondView.path() + ") — 经补充协议调整为 6000 万元"),
                "新版本 legacy 链接及一句话摘要钩子应保留在 remember.md 索引中: " + indexContent);
        assertEquals("经补充协议调整为 6000 万元",
                legacyEntries.findFirstByUid(second.getUid()).orElseThrow().getMemoryValue(),
                "MemoryEntry.memoryValue 不应被 legacy frontmatter 污染");
    }

    @Test
    void indexRendersClaudeStyleOneLineSummaryHookWhileKeepingExpandedDetailInTopicFile() {
        String userSpace = space(service.listSpaces(19L, null), "user").id();
        String topicContent = """
                ---
                name: redline-granularity
                description: 仅对实质风险点下修订，纯措辞润色一律用批注提示，避免满屏红线
                type: preference
                ---

                # 修订颗粒度规范

                在对客户合同进行审阅时，仅对实质权利义务失衡或合规红线直接下修订。
                **Why:** 客户法务反馈满屏措辞级红线会掩盖核心商业条款争议。
                **How to apply:** 遇到表述不够凝练但无歧义的条款，保持原文不动，在重点争议处用批注建议。
                """;
        service.write(19L, userSpace, "topics/redline-granularity.md", topicContent, 0);

        String indexContent = service.read(19L, userSpace, "remember.md").content();
        assertTrue(indexContent.contains(
                "- [修订颗粒度规范](topics/redline-granularity.md) — 仅对实质风险点下修订，纯措辞润色一律用批注提示，避免满屏红线"),
                "remember.md 应渲染『[标题](路径) — 一句话高密度摘要』索引行: " + indexContent);
        assertFalse(indexContent.contains("客户法务反馈满屏措辞级红线"),
                "remember.md 总表只放一句话钩子，不应把 Why/How to apply 展开细节直接塞进总表: " + indexContent);

        String detailContent = service.read(19L, userSpace, "topics/redline-granularity.md").content();
        assertTrue(detailContent.contains("**Why:**") && detailContent.contains("**How to apply:**"),
                "细项文件应完整保留展开背景与适用规则");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void organizationCallsRunOutsideDatabaseTransactions() {
        when(organizations.listSpaces(3L)).thenAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return List.of(MemorySpaceView.unavailable("team", "团队记忆", "暂不可用"),
                    MemorySpaceView.unavailable("firm", "律所记忆", "暂不可用"));
        });

        service.listSpaces(3L, null);
        service.contextIndexes(3L, null, 16_000);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void contextOrganizationReadsHaveOneStrictTotalDeadline() {
        when(organizations.listSpaces(4L)).thenReturn(List.of(
                new MemorySpaceView("team:t-1", "team", "团队记忆", true, false, true, null),
                new MemorySpaceView("firm:f-1", "firm", "律所记忆", true, false, true, null)));
        when(organizations.handles(anyString())).thenAnswer(invocation ->
                ((String) invocation.getArgument(0)).contains(":"));
        when(organizations.read(eq(4L), anyString(), eq("remember.md"))).thenAnswer(invocation -> {
            Thread.sleep(2_000);
            return new MemoryFileView("remember.md", "共享", "# 共享", 1, null, false);
        });

        long started = System.nanoTime();
        String indexes = service.contextIndexes(4L, null, 16_000);
        long elapsedMillis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertTrue(indexes.contains("个人记忆"));
        assertTrue(elapsedMillis < 1_000, "organization timeout must be total, elapsed=" + elapsedMillis);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void contextTimeoutKeepsOrganizationIndexThatAlreadyCompleted() {
        when(organizations.listSpaces(5L)).thenReturn(List.of(
                new MemorySpaceView("team:t-1", "team", "团队记忆", true, false, true, null),
                new MemorySpaceView("firm:f-1", "firm", "律所记忆", true, false, true, null)));
        when(organizations.read(eq(5L), eq("team:t-1"), eq("remember.md")))
                .thenReturn(new MemoryFileView("remember.md", "团队", "# fast-team", 1, null, false));
        when(organizations.read(eq(5L), eq("firm:f-1"), eq("remember.md"))).thenAnswer(invocation -> {
            Thread.sleep(2_000);
            return new MemoryFileView("remember.md", "律所", "# slow-firm", 1, null, false);
        });

        String indexes = service.contextIndexes(5L, null, 16_000);

        assertTrue(indexes.contains("fast-team"));
        assertFalse(indexes.contains("slow-firm"));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void aStandingInstructionRunSeesOnlyItsOwnAndThisMattersIndex() {
        when(organizations.listSpaces(6L)).thenReturn(List.of(
                new MemorySpaceView("team:t-6", "team", "团队记忆", true, false, true, null),
                new MemorySpaceView("firm:f-6", "firm", "律所记忆", true, false, true, null)));
        when(organizations.read(eq(6L), eq("team:t-6"), eq("remember.md")))
                .thenReturn(new MemoryFileView("remember.md", "团队", "# team-only-rule", 1, null, false));
        when(organizations.read(eq(6L), eq("firm:f-6"), eq("remember.md")))
                .thenReturn(new MemoryFileView("remember.md", "律所", "# firm-only-rule", 1, null, false));

        String normal = service.contextIndexes(6L, null, 16_000);
        assertTrue(normal.contains("team-only-rule") && normal.contains("firm-only-rule"), normal);
        String matter = service.contextIndexes(6L, null, 16_000, true);
        assertFalse(matter.contains("team-only-rule"), matter);
        assertFalse(matter.contains("firm-only-rule"), matter);
        assertTrue(matter.contains("[user]"), "the user's own index is kept: " + matter);
    }

    @Test
    void noTeamStillReturnsVisibleUnavailableOrganizationSpaces() {
        List<MemorySpaceView> spaces = service.listSpaces(3L, null);
        assertEquals(List.of("user", "project", "team", "firm"),
                spaces.stream().map(MemorySpaceView::scope).toList());
        assertFalse(space(spaces, "team").available());
        assertFalse(space(spaces, "team").readable());
        assertNull(space(spaces, "team").id());
        assertEquals("尚未加入团队", space(spaces, "team").reason());
    }

    private Project project(Long ownerId, String name) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType("OTHER");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(ownerId);
        return projects.saveAndFlush(p);
    }

    private static MemorySpaceView space(List<MemorySpaceView> spaces, String scope) {
        return spaces.stream().filter(s -> scope.equals(s.scope())).findFirst().orElseThrow();
    }

    // dev-board#2139: a new remember.md is titled in the UI language at creation, not in the
    // (possibly Chinese) stored space label; an existing file is never rewritten.
    private String createdIndexUnder(String lang, long userId, boolean listSpacesUnderSameLanguage) {
        String[] id = new String[1];
        Runnable list = () -> id[0] = space(service.listSpaces(userId, null), "user").id();
        if (listSpacesUnderSameLanguage) com.checkba.service.AppLanguageScope.run(lang, list); else list.run();
        String[] content = new String[1];
        com.checkba.service.AppLanguageScope.run(lang, () -> content[0] = service.read(userId, id[0], "remember.md").content());
        return content[0];
    }

    @Test
    void newPersonalIndexHeadingFollowsTheUiLanguage() {
        assertTrue(createdIndexUnder("en-US", 2139L, true).startsWith("# Personal memory\n"));
        assertTrue(createdIndexUnder("ja-JP", 2140L, true).startsWith("# 個人メモリ\n"));
        assertTrue(createdIndexUnder("zh-TW", 2141L, true).startsWith("# 個人記憶\n"));
    }

    @Test
    void headingIgnoresAChineseSpaceLabelFrozenBeforeTheLanguageWasKnown() {
        // Space created with the default (Chinese) language, index first read under English.
        String content = createdIndexUnder("en-US", 2142L, false);
        assertTrue(content.startsWith("# Personal memory\n"), content);
        String id = space(service.listSpaces(2142L, null), "user").id();
        assertEquals("Personal memory", documents.findBySpaceIdAndPath(id, "remember.md").orElseThrow().getTitle());
    }

    @Test
    void chineseUiStillGetsTheChineseHeading() {
        assertTrue(createdIndexUnder("zh-CN", 2143L, true).startsWith("# 个人记忆\n"));
    }

    @Test
    void anExistingIndexIsNotRewrittenWhenTheLanguageChanges() {
        String before = createdIndexUnder("zh-CN", 2144L, true);
        String id = space(service.listSpaces(2144L, null), "user").id();
        String[] after = new String[1];
        com.checkba.service.AppLanguageScope.run("en-US", () -> after[0] = service.read(2144L, id, "remember.md").content());
        assertEquals(before, after[0]);
        assertTrue(after[0].startsWith("# 个人记忆\n"));
    }
}
