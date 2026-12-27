// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.memory;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.MemoryEntryRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryOrganizationGateway;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.service.ai.tools.MemoryTools;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.store.embedding.EmbeddingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * 客户（账户角色 CLIENT，或在项目里是客户角色的成员）读不到、也写不进项目记忆。
 * 用真的 ProjectMemberService 判权限，不 mock。
 */
@DataJpaTest(properties = "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect")
@Import({MemoryDocumentService.class, MemoryManager.class, MatterNames.class, ProjectMemberService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ClientCannotReachProjectMemoryTest {

    private static final AtomicLong USERS = new AtomicLong(9160);

    @Autowired private MemoryManager manager;
    @Autowired private MemoryDocumentService pages;
    @Autowired private MatterNames names;
    @Autowired private ProjectMemberService members;
    @Autowired private ProjectRepository projects;
    @Autowired private UserRepository users;
    @Autowired private ProjectMemberRepository memberships;
    @Autowired private MemoryEntryRepository entries;
    @MockBean private MemoryOrganizationGateway organizations;
    @MockBean private com.checkba.service.UserClock clock;
    @MockBean private EmbeddingModel embeddings;
    @MockBean(name = "memoryEmbeddingStore") private EmbeddingStore<TextSegment> store;

    private Long lawyer;
    private Long clientAccount;   // 账户角色 CLIENT，成员行是 PARTICIPANT
    private Long clientMember;    // 普通账户，成员行角色 CLIENT
    private Project matter;
    private MemoryTools tools;
    private String projectSpace;
    private String pagePath;

    @BeforeEach
    void aMatterWithMemoryAndTwoClients() {
        when(organizations.listSpaces(anyLong())).thenReturn(List.of());
        when(clock.now()).thenReturn(java.time.ZonedDateTime.now());
        lawyer = user("USER");
        clientAccount = user("CLIENT");
        clientMember = user("USER");
        Project p = new Project();
        p.setName("蓝橙文化诉前沟通（远帆印务）");
        p.setProjectType("BLANK");
        p.setUserId(lawyer);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        matter = projects.saveAndFlush(p);
        member(clientAccount, "PARTICIPANT");
        member(clientMember, "CLIENT");

        tools = new MemoryTools(manager, mock(ProjectMemoryExtractor.class), mock(AgenticRetriever.class));
        org.springframework.test.util.ReflectionTestUtils.setField(tools, "memoryDocumentService", pages);
        tools.setMatterNames(names);
        tools.setProjectMembers(members);

        as(lawyer);
        String saved = tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        assertFalse(saved.startsWith("Error"), saved);
        MemorySpaceView space = projectSpaceOf(lawyer);
        assertTrue(space.available(), "律师应当看得到项目记忆");
        projectSpace = space.id();
        pagePath = pages.listFiles(lawyer, projectSpace).stream()
                .filter(f -> contains(lawyer, f.path(), "赵一"))
                .findFirst().orElseThrow().path();
    }

    @AfterEach
    void clear() {
        ProjectContextHolder.clear();
    }

    @Test
    void theRolesAreWhatTheTestAssumes() {
        assertTrue(members.isClient(matter.getId(), clientAccount));
        assertTrue(members.isClient(matter.getId(), clientMember));
        assertFalse(members.isClient(matter.getId(), lawyer));
    }

    @Test
    void aClientAccountCannotSaveProjectMemory() {
        cannotSave(clientAccount);
    }

    @Test
    void aClientMemberCannotSaveProjectMemory() {
        cannotSave(clientMember);
    }

    @Test
    void aClientAccountSeesNoProjectMemorySpace() {
        noProjectSpace(clientAccount);
    }

    @Test
    void aClientMemberSeesNoProjectMemorySpace() {
        noProjectSpace(clientMember);
    }

    @Test
    void aClientAccountCannotUseTheProjectSpaceEvenWithItsId() {
        refusedEverywhere(clientAccount);
    }

    @Test
    void aClientMemberCannotUseTheProjectSpaceEvenWithItsId() {
        refusedEverywhere(clientMember);
    }

    @Test
    void theAiContextIndexForAClientCarriesNoProjectMemory() {
        for (Long c : List.of(clientAccount, clientMember)) {
            String index = pages.contextIndexes(c, matter.getId(), 20_000);
            assertFalse(index != null && index.contains("赵一"), index);
            String matterOnly = pages.contextIndexes(c, matter.getId(), 20_000, true);
            assertFalse(matterOnly != null && matterOnly.contains("赵一"), matterOnly);
        }
    }

    @Test
    void theLawyerStillFindsProjectMemoryWithQueryMemory() {
        as(lawyer);
        String found = tools.query_memory("对接人", null, null, null, null, null);
        assertTrue(found.contains("赵一"), found);
    }

    @Test
    void queryMemoryGivesAClientNothingFromTheProject() {
        for (Long c : List.of(clientAccount, clientMember)) {
            for (String depth : new String[]{null, "hybrid", "deep"}) {
                as(c);
                String found = tools.query_memory("对接人", null, null, null, depth, null);
                assertTrue(found.startsWith("Error"), depth + ": " + found);
                assertFalse(found.contains("赵一"), depth + ": " + found);
            }
        }
    }

    @Test
    void aClientCannotChangeTheProjectInfo() {
        for (Long c : List.of(clientAccount, clientMember)) {
            as(c);
            String result = tools.update_project_info("projectName", "客户改的名字");
            assertTrue(result.startsWith("Error"), result);
            assertFalse(manager.getProjectMemory(matter.getId())
                    .map(m -> "客户改的名字".equals(m.getProjectName())).orElse(false), "客户改动了项目信息");
        }
    }

    // ---- helpers ----

    private void cannotSave(Long client) {
        long before = entries.count();
        as(client);
        String result = tools.save_memory("fact", "客户想加的", "改成钱二", false, "project", null);
        assertTrue(result.startsWith("Error"), result);
        assertEquals(before, entries.count(), "客户写入后库里条目数变了");
        as(lawyer);
        assertTrue(pages.listFiles(lawyer, projectSpace).stream()
                .noneMatch(f -> contains(lawyer, f.path(), "钱二")));
    }

    private void noProjectSpace(Long client) {
        MemorySpaceView view = projectSpaceOf(client);
        assertFalse(view.available());
        assertFalse(view.readable());
        assertFalse(view.writable());
        assertNull(view.id());
        assertEquals("project_forbidden", view.reason());
    }

    private void refusedEverywhere(Long client) {
        assertThrows(RuntimeException.class, () -> pages.listFiles(client, projectSpace));
        assertThrows(RuntimeException.class, () -> pages.read(client, projectSpace, pagePath));
        assertThrows(RuntimeException.class, () -> pages.download(client, projectSpace, pagePath));
        assertThrows(RuntimeException.class, () -> pages.search(client, projectSpace, "赵一", 10));
        assertThrows(RuntimeException.class, () -> pages.write(client, projectSpace, "topics/client.md", "# 客户写的\n钱二", 0));
        long revision = pages.read(lawyer, projectSpace, pagePath).revision();
        assertThrows(RuntimeException.class, () -> pages.delete(client, projectSpace, pagePath, revision));
        assertEquals(revision, pages.read(lawyer, projectSpace, pagePath).revision(), "客户删除后页面被改了");
        assertTrue(pages.listFiles(lawyer, projectSpace).stream().noneMatch(f -> "topics/client.md".equals(f.path())));
    }

    private boolean contains(Long who, String path, String text) {
        String content = pages.read(who, projectSpace == null ? projectSpaceOf(who).id() : projectSpace, path).content();
        return content != null && content.contains(text);
    }

    private MemorySpaceView projectSpaceOf(Long who) {
        return pages.listSpaces(who, matter.getId()).stream()
                .filter(s -> "project".equals(s.scope())).findFirst().orElseThrow();
    }

    private void as(Long who) {
        ProjectContextHolder.setUserId(who);
        ProjectContextHolder.setProjectId(String.valueOf(matter.getId()));
    }

    private Long user(String role) {
        long n = USERS.incrementAndGet();
        User u = new User();
        u.setUsername("client-memory-test-" + n);
        u.setDisplayName("测试用户" + n);
        u.setPassword("x");
        u.setRole(role);
        return users.saveAndFlush(u).getId();
    }

    private void member(Long userId, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(matter.getId());
        m.setUserId(userId);
        m.setRole(role);
        m.setJoinedAt(LocalDateTime.now());
        memberships.saveAndFlush(m);
    }
}
