// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.model.entity.MemoryDocument;
import com.checkba.model.entity.MemoryEntry;
import com.checkba.model.entity.Project;
import com.checkba.repository.ConversationSummaryRepository;
import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.repository.MemoryEntryRepository;
import com.checkba.repository.ProjectMemoryRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserMemoryRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryFileView;
import com.checkba.service.ai.memory.document.MemoryOrganizationGateway;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.service.ai.tools.MemoryTools;
import com.checkba.service.ai.context.ProjectContextHolder;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two lawyers in one project. A note saved for one conversation stays there; one saved for the project is for both. */
@DataJpaTest(properties = "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect")
@Import(MemoryDocumentService.class)
class ConversationNotesStayThereTest {

    private static final long ALICE = 1L, BOB = 2L;
    private static final String WORD = "底价";

    @Autowired private MemoryDocumentService documents;
    @Autowired private MemoryDocumentRepository documentRows;
    @Autowired private MemoryEntryRepository entries;
    @Autowired private org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager jpa;
    @Autowired private ProjectRepository projects;
    @MockBean private ProjectMemberService members;
    @MockBean private MemoryOrganizationGateway organizations;
    @MockBean private com.checkba.service.mobile.CloudStorageQuotaService cloudQuota;
    @MockBean private com.checkba.repository.UserRepository users;

    private MemoryManager manager;
    private MemoryTools tools;
    private Long project;

    @BeforeEach
    void setUp() {
        Project p = new Project();
        p.setName("项目");
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(ALICE);
        project = projects.saveAndFlush(p).getId();
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.hasWritePermission(anyLong(), anyLong())).thenReturn(true);
        when(organizations.listSpaces(anyLong())).thenReturn(List.of());
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f, 0.2f, 0.3f})));
        manager = new MemoryManager(entries, mock(ConversationSummaryRepository.class), mock(ProjectMemoryRepository.class),
                mock(UserMemoryRepository.class), new InMemoryEmbeddingStore<TextSegment>(), model);
        ReflectionTestUtils.setField(manager, "memoryDocumentService", documents);
        tools = new MemoryTools(manager, mock(ProjectMemoryExtractor.class), mock(AgenticRetriever.class));
        ReflectionTestUtils.setField(tools, "memoryDocumentService", documents);
    }

    @AfterEach
    void clear() {
        ProjectContextHolder.clear();
    }

    private void in(long user, String conversation) {
        ProjectContextHolder.setProjectId(String.valueOf(project));
        ProjectContextHolder.setUserId(user);
        ProjectContextHolder.setConversationId(conversation);
    }

    /** Everything Bob, his AI and the memory page get to see of the project. */
    private String seenByBob() {
        in(BOB, "bob-1");
        StringBuilder all = new StringBuilder();
        for (String depth : new String[]{"quick", "hybrid"}) all.append(tools.query_memory(WORD, null, null, null, depth, null));
        all.append(tools.query_memory(WORD, null, "conversation", null, null, null)).append(tools.memory_list("project"))
                .append(tools.memory_search("project", WORD)).append(tools.memory_read("project", "remember.md"))
                .append(documents.contextIndexes(BOB, project, 16_000));
        manager.hybridSearch(project, null, "fact", 20).forEach(m -> all.append(m.getMemoryValue()));
        documents.search(BOB, documents.listSpaces(BOB, project).stream().filter(s -> "project".equals(s.scope())).findFirst().orElseThrow().id(), "项目", 20)
                .forEach(f -> all.append(f.content()));
        manager.hybridSearch(project, null, 20).forEach(m -> all.append(m.getMemoryValue()));
        manager.getProtectedMemories(project).forEach(m -> all.append(m.getMemoryValue()));
        MemorySpaceView space = documents.listSpaces(BOB, project).stream().filter(s -> "project".equals(s.scope())).findFirst().orElseThrow();
        for (MemoryFileView file : documents.listFiles(BOB, space.id())) {
            all.append(file.title()).append(documents.read(BOB, space.id(), file.path()).content());
        }
        return all.toString();
    }

    @Test
    void aNoteForOneConversationIsFoundThereAndNowhereElse() {
        in(ALICE, "alice-1");
        assertTrue(tools.save_memory("fact", WORD, "客户的底价是八千万", true, "conversation", null).startsWith("✓"));

        for (String depth : new String[]{"quick", "hybrid"}) {
            assertTrue(tools.query_memory(WORD, null, null, null, depth, null).contains("八千万"), "same conversation, " + depth);
        }
        assertTrue(tools.query_memory("other", null, "conversation", null, null, null).contains("八千万"));
        assertFalse(seenByBob().contains("八千万"), seenByBob());
        in(ALICE, "alice-2");
        assertFalse(tools.query_memory(WORD, null, null, null, "hybrid", null).contains("八千万"), "not even in another one of her own");
    }

    @Test
    void theSameNoteInTwoConversationsIsKeptForEach() {
        for (String conversation : new String[]{"alice-1", "alice-2", "alice-2"}) {
            in(ALICE, conversation);
            tools.save_memory("fact", WORD, "客户的底价是八千万", false, "conversation", null);
        }
        assertEquals(2, entries.count());
        in(ALICE, "alice-1");
        assertTrue(tools.query_memory(WORD, null, null, null, null, null).contains("八千万"));
    }

    @Test
    void aNoteForTheProjectIsForBoth() {
        in(ALICE, "alice-1");
        tools.save_memory("fact", WORD, "客户的底价是八千万", true, "project", null);
        String bob = seenByBob();
        assertTrue(bob.contains("八千万"));
        assertTrue(documents.contextIndexes(BOB, project, 16_000).contains(WORD), "index");
    }

    /** Earlier versions copied the note into the memory of the project and named it in the index. */
    @Test
    void copiesOfEarlierVersionsAreNotShown() {
        in(ALICE, "alice-1");
        tools.save_memory("fact", "合同", "普通的一条", false, "project", null);
        MemoryEntry note = entries.saveAndFlush(MemoryEntry.builder().projectId(project).userId(ALICE).conversationId("alice-1")
                .memoryType("fact").memoryKey(WORD).memoryValue("客户的底价是八千万").scope("project").importanceScore(0.7).build());
        String path = documents.migrateLegacyEntry(note).path();
        assertTrue(seenByBob().contains("八千万"), "the old state is set up");
        note = entries.findFirstByUid(note.getUid()).orElseThrow();
        note.setScope("conversation");
        entries.saveAndFlush(note);

        String bob = seenByBob();
        assertFalse(bob.contains("八千万"), bob);
        assertFalse(bob.contains("[" + WORD + "]"), "index: " + bob);
        assertTrue(bob.contains("普通的一条"), "other notes stay");
        assertFalse(tools.memory_search("project", WORD).contains(".md"), "the saved index does not match either");
        MemorySpaceView space = documents.listSpaces(BOB, project).stream().filter(s -> "project".equals(s.scope())).findFirst().orElseThrow();
        assertThrows(RuntimeException.class, () -> documents.read(BOB, space.id(), path));
        MemoryDocument kept = documentRows.findBySpaceIdAndPath(space.id(), path).orElseThrow();
        assertFalse(kept.isDeleted(), "nothing is deleted");
        in(ALICE, "alice-1");
        assertTrue(tools.query_memory(WORD, null, null, null, null, null).contains("八千万"), "Alice still finds it in her conversation");
    }

    /** The state an earlier version left: the note has a page in the project, a line in its index, and both have rows. */
    private MemoryEntry leftByAnEarlierVersion() {
        in(ALICE, "alice-1");
        tools.save_memory("fact", "合同", "普通的一条", false, "project", null);
        MemoryEntry note = entries.saveAndFlush(MemoryEntry.builder().projectId(project).userId(ALICE).conversationId("alice-1")
                .memoryType("fact").memoryKey(WORD).memoryValue("客户的底价是八千万").scope("project").importanceScore(0.7).build());
        documents.migrateLegacyEntry(note);
        note = entries.findFirstByUid(note.getUid()).orElseThrow();
        note.setScope("conversation");
        return entries.saveAndFlush(note);
    }

    private MemorySpaceView projectSpace() {
        return documents.listSpaces(BOB, project).stream().filter(s -> "project".equals(s.scope())).findFirst().orElseThrow();
    }

    private boolean storedIndexNamesTheNote() {
        MemoryDocument index = documentRows.findBySpaceIdAndPath(projectSpace().id(), "remember.md").orElseThrow();
        MemoryEntry row = entries.findFirstByUid(index.getSourceMemoryUid()).orElseThrow();
        assertEquals(index.getContent().contains("八千万"), row.getMemoryValue().contains("八千万"), "document and row agree");
        return index.getContent().contains("八千万");
    }

    @Test
    void savingTheIndexNeitherReturnsNorStoresTheNote() {
        leftByAnEarlierVersion();
        assertTrue(storedIndexNamesTheNote(), "the old state is set up");
        MemoryFileView index = documents.read(BOB, projectSpace().id(), "remember.md");
        String mine = "我写的一段。\n\n" + index.content() + "\n项目更新：下周签约。\n";
        for (int i = 0; i < 2; i++) {
            MemoryFileView saved = documents.write(BOB, projectSpace().id(), "remember.md", mine, index.revision());
            assertFalse(saved.content().contains(WORD) || saved.content().contains("八千万"), saved.content());
            assertTrue(saved.content().contains("我写的一段。") && saved.content().contains("项目更新：下周签约。"), "text of a person stays");
            assertTrue(saved.content().contains("[合同]"), "other notes stay in the index");
            assertFalse(storedIndexNamesTheNote());
            index = saved;
        }
    }

    @Test
    void anyOtherWriteCleansTheStoredIndexToo() {
        leftByAnEarlierVersion();
        in(BOB, "bob-1");
        tools.save_memory("fact", "管辖", "上海仲裁", false, "project", null);
        assertFalse(storedIndexNamesTheNote());
    }

    /** The newest text of the index wins in the sync, so leaving out a hidden link alone must not make old text new. */
    @Test
    void leavingOutAHiddenLinkGivesTheIndexNoNewTime() {
        leftByAnEarlierVersion();
        MemorySpaceView space = projectSpace();
        MemoryDocument index = documentRows.findBySpaceIdAndPath(space.id(), "remember.md").orElseThrow();
        long revision = index.getRevision();
        var time = index.getUpdatedAt();
        MemoryFileView topic = documents.listFiles(BOB, space.id()).stream().filter(f -> "合同".equals(f.title())).findFirst().orElseThrow();
        String text = documents.read(BOB, space.id(), topic.path()).content();
        documents.write(BOB, space.id(), topic.path(), text + "\n\n后面补充的一段。\n", topic.revision());
        index = documentRows.findBySpaceIdAndPath(space.id(), "remember.md").orElseThrow();
        assertEquals(revision, index.getRevision());
        assertEquals(time, index.getUpdatedAt());
        assertFalse(documents.read(BOB, space.id(), "remember.md").content().contains("八千万"), "readers do not see it");
    }

    /** A note that expires leaves with its page; the page does not turn into a note for the whole project. */
    @Test
    void anExpiredNoteDoesNotComeBackForEveryone() {
        MemoryEntry note = leftByAnEarlierVersion();
        note.setExpiresAt(LocalDateTime.now().minusDays(1));
        note.setIsProtected(false);
        entries.saveAndFlush(note);
        assertFalse(seenByBob().contains("八千万"), "hidden while it lasts");

        // nothing in the application schedules this clean-up; the test calls it directly, in a fresh persistence context
        jpa.flush();
        jpa.clear();
        manager.cleanupExpiredMemories();
        jpa.flush();
        jpa.clear();
        assertTrue(entries.findFirstByUid(note.getUid()).isEmpty(), "the note itself is gone");
        String bob = seenByBob();
        assertFalse(bob.contains("八千万"), bob);
        assertFalse(storedIndexNamesTheNote(), "nor does the index name it");
    }

    /**
     * The clean-up picks expired notes first and removes them after. A note that is protected, renewed or shared with
     * the project in between stays, page and all.
     */
    private void staysWhenChangedAfterThePick(java.util.function.Consumer<MemoryEntry> change) {
        MemoryEntry note = leftByAnEarlierVersion();
        note.setExpiresAt(LocalDateTime.now().minusDays(1));
        note.setIsProtected(false);
        entries.saveAndFlush(note);
        java.util.Set<String> picked = entries.findExpiredConversationUids(LocalDateTime.now());
        assertTrue(picked.contains(note.getUid()), "picked");

        // another save lands before the clean-up gets to it
        MemoryEntry changed = entries.findFirstByUid(note.getUid()).orElseThrow();
        change.accept(changed);
        entries.saveAndFlush(changed);
        jpa.flush();
        jpa.clear();
        documents.retireConversationNotes(picked);
        jpa.flush();
        jpa.clear();

        assertTrue(entries.findFirstByUid(note.getUid()).isPresent(), "the note stays");
        assertFalse(documentRows.findBySourceMemoryUid(note.getUid()).orElseThrow().isDeleted(), "its page stays");
    }

    @Test
    void aNoteProtectedAfterTheCleanUpPickedItStays() {
        staysWhenChangedAfterThePick(n -> n.setIsProtected(true));
    }

    @Test
    void aNoteRenewedAfterTheCleanUpPickedItStays() {
        staysWhenChangedAfterThePick(n -> n.setExpiresAt(LocalDateTime.now().plusDays(30)));
    }

    @Test
    void aNoteSharedWithTheProjectAfterTheCleanUpPickedItStays() {
        staysWhenChangedAfterThePick(n -> n.setScope("project"));
    }

    /** Whoever cannot read the page of a note cannot overwrite it or throw it away either. */
    @Test
    void theHiddenPageCannotBeWrittenOrDeletedByAColleague() {
        MemoryEntry note = leftByAnEarlierVersion();
        MemorySpaceView space = projectSpace();
        MemoryDocument page = documentRows.findBySourceMemoryUid(note.getUid()).orElseThrow();
        String path = page.getPath();
        long revision = page.getRevision();

        assertThrows(RuntimeException.class, () -> documents.write(BOB, space.id(), path, "Bob 改的", revision));
        assertThrows(RuntimeException.class, () -> documents.delete(BOB, space.id(), path, revision));
        assertEquals("客户的底价是八千万", entries.findFirstByUid(note.getUid()).orElseThrow().getMemoryValue());
        MemoryDocument kept = documentRows.findBySourceMemoryUid(note.getUid()).orElseThrow();
        assertFalse(kept.isDeleted(), "nothing is deleted");
        assertFalse(kept.getContent().contains("Bob 改的"), kept.getContent());
        in(ALICE, "alice-1");
        assertTrue(tools.query_memory(WORD, null, null, null, null, null).contains("八千万"), "Alice still finds it in her conversation");
    }

    /** Embeddings are the same for every text here, so only meaning can match a query without a common word. */
    @Test
    void whoWorksAloneFindsTheNoteInTheSameConversationAsBefore() {
        in(ALICE, "alice-1");
        tools.save_memory("fact", WORD, "客户的底价是八千万", false, "conversation", null);
        entries.flush();
        assertTrue(tools.query_memory("最低能接受多少", null, null, null, "hybrid", null).contains("八千万"), "by meaning");
        assertEquals(1, manager.retrieveMemories(project, WORD, null, 5, "alice-1").size(), "automatic lookup of a turn");
        assertEquals(1, manager.hybridSearch(project, null, 5, "alice-1").size());
        for (String other : new String[]{"alice-2", null}) {
            assertEquals(List.of(), manager.retrieveMemories(project, WORD, null, 5, other), "conversation " + other);
            assertEquals(List.of(), manager.hybridSearch(project, "最低能接受多少", 5, other), "conversation " + other);
        }
        // another start of the app: nothing in memory, the same database
        MemoryManager restarted = new MemoryManager(entries, mock(ConversationSummaryRepository.class), mock(ProjectMemoryRepository.class),
                mock(UserMemoryRepository.class), new InMemoryEmbeddingStore<TextSegment>(), mock(EmbeddingModel.class));
        assertEquals(1, restarted.retrieveMemories(project, WORD, null, 5, "alice-1").size());
        assertEquals(1, restarted.retrieveConversationMemories(project, "alice-1").size());
    }
}
