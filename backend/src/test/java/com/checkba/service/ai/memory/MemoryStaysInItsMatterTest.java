// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.model.entity.MemoryDocument;
import com.checkba.model.entity.MemoryEntry;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectFileTextCache;
import com.checkba.model.entity.ProjectMemory;
import com.checkba.model.entity.ProjectProfileField;
import com.checkba.repository.MemoryDocumentRepository;
import com.checkba.repository.MemoryDocumentSpaceRepository;
import com.checkba.repository.MemoryEntryRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectFileTextCacheRepository;
import com.checkba.repository.ProjectMemoryRepository;
import com.checkba.repository.ProjectProfileFieldRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryFileView;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#2816：一个案件里的事留在那个案件；删掉或改掉的记忆不再使用。真 H2，不套外层事务。 */
@DataJpaTest(properties = "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect")
@Import({MemoryDocumentService.class, MemoryManager.class, MatterNames.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MemoryStaysInItsMatterTest {

    private static final AtomicLong USERS = new AtomicLong(8160);

    @Autowired private MemoryManager manager;
    @Autowired private MemoryDocumentService pages;
    @Autowired private MatterNames names;
    @Autowired private ProjectRepository projects;
    @Autowired private MemoryEntryRepository entries;
    @Autowired private MemoryDocumentRepository documents;
    @Autowired private MemoryDocumentSpaceRepository spaces;
    @Autowired private ProjectMemoryRepository cards;
    @Autowired private ProjectProfileFieldRepository profiles;
    @Autowired private ProjectFileRepository files;
    @Autowired private ProjectFileTextCacheRepository texts;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transactions;
    @MockBean private ProjectMemberService members;
    @MockBean private MemoryOrganizationGateway organizations;
    @MockBean private com.checkba.service.UserClock clock;
    @MockBean private EmbeddingModel embeddings;
    @MockBean(name = "memoryEmbeddingStore") private EmbeddingStore<TextSegment> store;

    private Long user;
    private Project matter;
    private MemoryTools tools;

    @BeforeEach
    void aLawyerWithOneMatter() {
        when(organizations.listSpaces(anyLong())).thenReturn(List.of());
        when(members.hasReadPermission(any(), any())).thenReturn(true);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        user = USERS.incrementAndGet();
        matter = project("蓝橙文化诉前沟通（远帆印务）", "BLANK");
        matter.setListedCompanyName("委托客户"); // 律所收案没填客户时的占位
        matter = projects.saveAndFlush(matter);
        tools = new MemoryTools(manager, mock(ProjectMemoryExtractor.class), mock(AgenticRetriever.class));
        org.springframework.test.util.ReflectionTestUtils.setField(tools, "memoryDocumentService", pages);
        tools.setMatterNames(names);
        in(matter);
    }

    @AfterEach
    void clear() {
        ProjectContextHolder.clear();
    }

    // ---- 删掉、改掉的不再使用 ----

    @Test
    void aDeletedMemoryLeavesTheCard() {
        tools.save_memory("decision", "付款方案", "分三期，首期 61,000 元", true, "project", null);
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        tools.save_memory("fact", "交货日期", "2026年12月24日", false, "project", null);
        tools.save_memory("reference", "定作人解除权", "《民法典》第七百八十七条", false, "project", null);
        tools.save_memory("fact", "交易金额", "215000元", false, "project", null);
        assertEquals(4, card().toCoreContext().lines().filter(l -> l.startsWith("  - ")).count(), card().toCoreContext());
        assertTrue(card().toCoreContext().contains("第七百八十七条") && card().toCoreContext().contains("交易金额: 215000"));

        for (String title : List.of("付款方案", "对接人", "交货日期", "定作人解除权", "交易金额")) delete(title);

        assertEquals("", card().toCoreContext());
        assertEquals("", cards.findByProjectId(matter.getId()).orElseThrow().toCoreContext(), "not only hidden: gone from the database");
    }

    @Test
    void aChangedMemoryLeavesTheCardAndTheOthersStay() {
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        tools.save_memory("fact", "办公地点", "三楼", false, "project", null);
        MemoryFileView page = page("对接人");
        pages.write(user, space("project").id(), page.path(), page.content().replace("赵一", "钱二"), page.revision());

        assertFalse(card().toCoreContext().contains("赵一"), card().toCoreContext());
        assertTrue(card().toCoreContext().contains("办公地点: 三楼"));
        assertFalse(cards.findByProjectId(matter.getId()).orElseThrow().toCoreContext().contains("赵一"));
    }

    @Test
    void savingAPageWithoutAChangeKeepsTheCard() {
        tools.save_memory("decision", "付款方案", "分三期，首期 61,000 元", true, "project", null);
        MemoryFileView page = page("付款方案");
        pages.write(user, space("project").id(), page.path(), page.content(), page.revision());
        assertTrue(card().toCoreContext().contains("61,000"));
    }

    @Test
    void theSameFactInAnotherMemoryStays() {
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        MemoryEntry again = MemoryEntry.builder().projectId(matter.getId()).userId(user).memoryType("fact")
                .memoryKey("对接人").memoryValue("赵一").scope("project").build();
        entries.save(again);
        delete("对接人");
        assertTrue(card().toCoreContext().contains("赵一"));
    }

    @Test
    void aDeletionFromAnotherComputerLeavesTheCard() {
        tools.save_memory("decision", "付款方案", "分三期，首期 61,000 元", true, "project", null);
        tools.save_memory("fact", "交易金额", "215000元", false, "project", null);
        for (String title : List.of("付款方案", "交易金额")) {
            pages.tombstoneSourceAndDeleteLegacy(documents.findBySpaceIdAndPath(space("project").id(), page(title).path()).orElseThrow().getSourceMemoryUid());
        }
        assertEquals("", cards.findByProjectId(matter.getId()).orElseThrow().toCoreContext());
    }

    /** 以前的版本删掉记忆时没有动核心信息卡：更新后第一次启动清掉，启动前读到的也已经滤掉。 */
    @Test
    void whatWasDeletedBeforeTheUpdateIsGoneAfterIt() {
        tools.save_memory("decision", "付款方案", "分三期，首期 61,000 元", true, "project", null);
        tools.save_memory("fact", "交易金额", "215000元", false, "project", null);
        tools.save_memory("reference", "解除", "《民法典》第七百八十七条", false, "project", null);
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        ProjectMemory before = cards.findByProjectId(matter.getId()).orElseThrow();
        for (String title : List.of("付款方案", "交易金额", "解除")) delete(title);
        ProjectMemory old = cards.findByProjectId(matter.getId()).orElseThrow();
        old.setCheckConclusions(before.getCheckConclusions());
        old.setKeyVariables(before.getKeyVariables());
        old.setLegalRefs(before.getLegalRefs());
        old.setTransactionAmount(before.getTransactionAmount());
        cards.save(old);
        assertFalse(card().toCoreContext().contains("61,000"), "filtered on reading, even before the cleanup ran");

        SystemSettingService settings = mock(SystemSettingService.class);
        CoreCardCleanup cleanup = cleanup(settings, documents);
        cleanup.run(null);

        ProjectMemory now = cards.findByProjectId(matter.getId()).orElseThrow();
        assertTrue(now.getCheckConclusions().isEmpty());
        assertTrue(now.getLegalRefs().isEmpty());
        assertNull(now.getTransactionAmount());
        assertEquals(Map.of("对接人", "赵一"), now.getKeyVariables());
        verify(settings).set(CoreCardCleanup.DONE, "true");

        when(settings.get(CoreCardCleanup.DONE, null)).thenReturn("true");
        MemoryDocumentRepository untouched = mock(MemoryDocumentRepository.class);
        cleanup(settings, untouched).run(null);
        verifyNoInteractions(untouched);
    }

    /** 同一名称存过两次，页面上只有后一份；删了页面，前一份也不能再用。 */
    @Test
    void deletingAPageAlsoRemovesTheEarlierVersionsOfThatName() {
        tools.save_memory("reference", "解除", "《民法典》第五百六十三条", false, "project", null);
        tools.save_memory("decision", "解除", "暂不解除", false, "project", null);
        assertTrue(card().toCoreContext().contains("第五百六十三条") && card().toCoreContext().contains("暂不解除"));
        delete("解除");
        assertEquals("", card().toCoreContext());
        assertTrue(manager.retrieveMemories(matter.getId(), "解除", null, 5).isEmpty());
    }

    @Test
    void earlierVersionsLeftByAnOlderAppAreRemovedAfterTheUpdateButNotWhileAPageIsThere() {
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        tools.save_memory("fact", "对接人", "钱二", false, "project", null);
        tools.save_memory("fact", "办公地点", "三楼", false, "project", null);
        tools.save_memory("fact", "办公地点", "五楼", false, "project", null);
        MemoryFileView page = page("对接人");
        MemoryDocument record = documents.findBySpaceIdAndPath(space("project").id(), page.path()).orElseThrow();
        entries.delete(entries.findFirstByUid(record.getSourceMemoryUid()).orElseThrow()); // 旧版本删页面时只做了这两步
        record.setDeleted(true);
        documents.save(record);
        assertEquals(1, manager.retrieveMemories(matter.getId(), "对接人", null, 5).size());
        cleanup(mock(SystemSettingService.class), documents).run(null);
        assertTrue(manager.retrieveMemories(matter.getId(), "对接人", null, 5).isEmpty());
        assertEquals(2, manager.retrieveMemories(matter.getId(), "办公地点", null, 5).size(), "its page is still there");
        assertTrue(card().toCoreContext().contains("办公地点: 五楼"));
    }

    /** 同名的对话记忆把项目记忆的页面盖住了：用户什么都没删，更新后第一次启动不能把那条项目记忆删掉（审查 F1）。 */
    @Test
    void aProjectMemoryHiddenByAConversationMemoryOfTheSameNameSurvivesTheCleanup() {
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        ProjectContextHolder.setConversationId("conv-2816-f1");
        tools.save_memory("fact", "对接人", "钱二", false, "conversation", null);
        assertTrue(card().toCoreContext().contains("对接人: 赵一"), card().toCoreContext());

        cleanup(mock(SystemSettingService.class), documents).run(null);

        assertTrue(entries.findAll().stream().anyMatch(e -> matter.getId().equals(e.getProjectId())
                && "对接人".equals(e.getMemoryKey()) && "赵一".equals(e.getMemoryValue())), "the project memory is still there");
        assertTrue(card().toCoreContext().contains("对接人: 赵一"), card().toCoreContext());
    }

    /** 另一台电脑删了页面，同步回来：同名的早先版本也不能再进卡片和检索（第二轮审查 C）。 */
    @Test
    void aDeletionSyncedFromAnotherComputerAlsoRemovesTheEarlierVersions() {
        tools.save_memory("reference", "解除", "《民法典》第五百六十三条", false, "project", null);
        tools.save_memory("decision", "解除", "暂不解除", false, "project", null);
        pages.tombstoneSourceAndDeleteLegacy(documents.findBySpaceIdAndPath(space("project").id(), page("解除").path()).orElseThrow().getSourceMemoryUid());
        assertTrue(manager.retrieveMemories(matter.getId(), "解除", null, 5).isEmpty());
        assertFalse(card().toCoreContext().contains("第五百六十三条"), card().toCoreContext());
    }

    /** 同样的情形，用户在记忆页删了唯一看得到的「对接人」：被它盖住、没有页面的那条项目记忆也不能再进卡片和检索（第二轮审查 A）。 */
    @Test
    void deletingTheOnlyVisiblePageAlsoStopsTheHiddenProjectMemoryOfTheSameName() {
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        ProjectContextHolder.setConversationId("conv-2816-f1b");
        tools.save_memory("fact", "对接人", "钱二", false, "conversation", null);
        assertEquals(1, documents.findBySpaceIdAndDeletedFalseOrderByPathAsc(space("project").id()).stream()
                .filter(d -> "对接人".equals(d.getTitle())).count(), "only one 对接人 page is visible");
        delete("对接人");
        // 只属于一次对话的笔记没有项目页面，也不是这次删除的对象：它留在那次对话里（dev-board#2668）
        assertTrue(entries.findAll().stream().noneMatch(e -> matter.getId().equals(e.getProjectId())
                && "对接人".equals(e.getMemoryKey()) && !"conversation".equals(e.getScope())), "nothing named 对接人 is left behind");
        assertFalse(card().toCoreContext().contains("赵一"), card().toCoreContext());
        assertTrue(manager.retrieveMemories(matter.getId(), "赵一", null, 5).isEmpty());
        assertTrue(manager.retrieveConversationMemories(matter.getId(), "conv-2816-f1b").stream()
                .anyMatch(e -> "钱二".equals(e.getMemoryValue())), "the note of that conversation is still there");
    }

    /** 律师自己写的同名主题页不是那条记忆的页面：删记忆页时，同名的早先版本照样删（第二轮审查 B）。 */
    @Test
    void aTopicPageOfTheSameNameDoesNotKeepEarlierVersionsAlive() {
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        tools.save_memory("fact", "对接人", "钱二", false, "project", null);
        pages.write(user, space("project").id(), "topics/contact.md", "# 对接人\n\n以合同首页为准", 0);
        MemoryDocument legacy = documents.findBySpaceIdAndDeletedFalseOrderByPathAsc(space("project").id()).stream()
                .filter(d -> "对接人".equals(d.getTitle()) && d.getPath().startsWith("legacy/")).findFirst().orElseThrow();
        pages.delete(user, space("project").id(), legacy.getPath(), legacy.getRevision());
        assertTrue(entries.findAll().stream().noneMatch(e -> matter.getId().equals(e.getProjectId())
                && ("赵一".equals(e.getMemoryValue()) || "钱二".equals(e.getMemoryValue()))), "both versions of the memory are gone");
        assertFalse(card().toCoreContext().contains("赵一") || card().toCoreContext().contains("钱二"), card().toCoreContext());
        assertTrue(pages.read(user, space("project").id(), "topics/contact.md").content().contains("合同首页"), "the lawyer's own page stays");
    }

    /** 对话抽取改卡时读整张卡：读时滤掉的行（来源可能还在保存中）不能被它写回时抹掉（审查 F3）。 */
    @Test
    void theExtractorDoesNotSaveTheFilteredCardOverTheWholeOne() {
        ProjectMemory stored = ProjectMemory.builder().projectId(matter.getId())
                .keyVariables(new java.util.LinkedHashMap<>(Map.of("对接人", "赵一"))).build();
        cards.save(stored);
        assertFalse(card().toCoreContext().contains("赵一"), "no source yet: hidden on reading");

        new ProjectMemoryExtractor(manager).extractAndUpdateProjectMemory(matter.getId(), List.of(
                dev.langchain4j.data.message.UserMessage.from("交货日期定于2026年12月24日。")));

        ProjectMemory now = cards.findByProjectId(matter.getId()).orElseThrow();
        assertEquals("赵一", now.getKeyVariables().get("对接人"), "the hidden line is still in the database");
        assertTrue(now.getKeyDates().containsValue("2026年12月24日"));
    }

    /** 两处同时保存同一版：只能有一处成功，另一处要看到冲突，不能悄悄盖掉。 */
    @Test
    void twoSavesOfTheSameVersionCannotOverwriteEachOther() throws Exception {
        tools.save_memory("fact", "对接人", "赵一", false, "project", null);
        MemoryFileView page = page("对接人");
        String id = space("project").id();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 25; round++) {
                long revision = pages.read(user, id, page.path()).revision();
                var gate = new java.util.concurrent.CyclicBarrier(2);
                var saves = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                for (String text : List.of("甲写的", "乙写的")) {
                    String body = "# 对接人\n\n" + text + round;
                    saves.add(pool.submit(() -> {
                        gate.await();
                        try {
                            pages.write(user, id, page.path(), body, revision);
                            return true;
                        } catch (RuntimeException conflict) {
                            return false;
                        }
                    }));
                }
                int saved = 0;
                for (var save : saves) if (save.get()) saved++;
                assertEquals(1, saved, "round " + round);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** 0.38.2 及以前由对话抽取写的几行没有来源可对，留着，不猜。 */
    @Test
    void linesThatNeverHadASourceStay() {
        cards.save(ProjectMemory.builder().projectId(matter.getId()).projectName("旧名").transactionAmount(new BigDecimal("100"))
                .keyDates(Map.of("日期1", "2026年1月5日")).legalRefs(List.of("《公司法》第十六条"))
                .parties(List.of(Map.of("role", "甲方", "name", "旧甲方"))).build());
        cleanup(mock(SystemSettingService.class), documents).run(null);
        String kept = card().toCoreContext();
        for (String line : List.of("旧名", "交易金额: 100", "2026年1月5日", "《公司法》第十六条", "旧甲方")) assertTrue(kept.contains(line), kept);
    }

    // ---- 程序自己学到的 ----

    @Test
    void whatTheProgramLearnedCanBeSeenChangedAndDeletedOnThePageOfTheMatter() {
        com.checkba.service.ai.harness.HarnessEvolutionService learner =
                new com.checkba.service.ai.harness.HarnessEvolutionService(pages, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(learner, "localMode", true);
        var learned = learner.evaluateTurnEvolution("c", user, matter.getId(), "写一封信", null,
                List.of("以后都用小四号，页边距两厘米"), List.of()).orElseThrow();
        Project other = project("青禾食品运输争议", "BLANK");
        String matterSpace = space("project").id();

        MemoryFileView page = pages.listFiles(user, matterSpace).stream().filter(f -> f.path().equals(learned.memoryPath())).findFirst().orElseThrow();
        assertTrue(page.writable());
        assertTrue(pages.read(user, matterSpace, page.path()).content().contains("页边距两厘米"));
        assertTrue(pages.contextIndexes(user, matter.getId(), 16_000).contains(page.path()));
        assertFalse(pages.contextIndexes(user, other.getId(), 16_000).contains(page.path()));

        MemoryFileView changed = pages.write(user, matterSpace, page.path(), "# 字号\n\n用小四号", page.revision());
        assertEquals("# 字号\n\n用小四号", pages.read(user, matterSpace, page.path()).content());
        assertTrue(pages.contextIndexes(user, matter.getId(), 16_000).contains("用小四号"));

        pages.delete(user, matterSpace, page.path(), changed.revision());
        assertTrue(pages.listFiles(user, matterSpace).stream().noneMatch(f -> f.path().equals(page.path())));
        assertFalse(pages.contextIndexes(user, matter.getId(), 16_000).contains("小四号"));
        assertTrue(manager.retrieveMemories(matter.getId(), "小四号", null, 5).isEmpty());
    }

    // ---- 带本案名称的不进个人记忆 ----

    @Test
    void aRuleNamingTheClientIsKeptInTheMatter() {
        for (String rule : List.of("蓝橙文化的函都要有编号行", "编号写「蓝橙函〔 〕号」", "给远帆印务有限公司的信用贵公司")) {
            String answer = tools.save_memory("preference", "函件写法", rule, false, "user", null);
            assertTrue(answer.contains("作用域: project") && answer.contains("只在本案有效") && answer.contains("没有存进个人记忆"), answer);
            assertTrue(answer.contains("存在本项目") && answer.contains("项目里除客户外的其他成员都能看到"), answer);
        }
        assertTrue(entries.findByUserIdAndScopeIn(user, List.of("user", "global")).stream().allMatch(MemoryManager::isIndexDocumentEntry));
        Project other = project("青禾食品运输争议", "BLANK");
        assertFalse(pages.contextIndexes(user, other.getId(), 16_000).contains("蓝橙"));
        assertTrue(pages.contextIndexes(user, matter.getId(), 16_000).contains("蓝橙"));
    }

    @Test
    void aHabitWithoutNamesStaysPersonal() {
        for (String rule : List.of("函件一律用「贵公司」", "金额后写大写，例如 5,000 元（大写：伍仟元整）", "合同审查先看违约责任", "法律意见书末尾写保留条款", "写给委托客户的信先说结论")) {
            String answer = tools.save_memory("preference", rule, rule, false, "user", null);
            assertTrue(answer.contains("作用域: user") && !answer.contains("本案"), answer);
        }
        ProjectContextHolder.setProjectId(null);
        assertTrue(tools.save_memory("preference", "称谓", "蓝橙文化的函用贵公司", false, "user", null).contains("作用域: user"),
                "outside a matter there is no matter to keep it in");
    }

    @Test
    void namesComeFromTheProfileAndFromFilesToo() {
        Project unnamed = project("新项目", "BLANK");
        ProjectProfileField client = new ProjectProfileField();
        client.setProjectId(unnamed.getId());
        client.setFieldKey("client");
        client.setFieldValue("山栀科技有限公司");
        client.setSource("user");
        client.setUid(java.util.UUID.randomUUID().toString());
        profiles.save(client);
        ProjectFile file = new ProjectFile();
        file.setProjectId(unnamed.getId());
        file.setName("概要.txt");
        file.setIsFolder(false);
        file.setSortOrder(0);
        file.setUserId(user);
        file.setFileType("txt");
        file.setIsDeleted(false);
        file = files.save(file);
        ProjectFileTextCache text = new ProjectFileTextCache();
        text.setFileId(file.getId());
        text.setSource(ProjectFileTextCache.SOURCE_TEXT);
        text.setTextContent("我方客户：某某。对方：雾港物流有限公司。");
        text.setTextChars(20);
        text.setFileMtime(1L);
        text.setFileSize(1L);
        text.setCreatedAt(java.time.LocalDateTime.now());
        texts.save(text);
        in(unnamed);
        assertTrue(tools.save_memory("preference", "用语", "山栀不让写违约", false, "user", null).contains("作用域: project"));
        assertTrue(tools.save_memory("preference", "用语2", "写给雾港的函语气客气", false, "global", null).contains("作用域: project"));
        assertTrue(tools.save_memory("preference", "案号", "引用时写（2026）京01民初123号", false, "user", null).contains("作用域: project"));
        assertTrue(tools.save_memory("preference", "引用", "引用司法解释写法释〔2020〕17号", false, "user", null).contains("作用域: user"));
    }

    @Test
    void aPageForPersonalMemoryIsRedirectedAndNothingIsOverwritten() {
        tools.memory_write("project", "topics/style.md", "# 本案原有的", 0);
        String answer = tools.memory_write("user", "topics/style.md", "# 写法\n\n蓝橙文化的函都要有编号行", 0);
        assertTrue(answer.contains("只在本案有效"), answer);
        assertTrue(answer.contains("存在本项目") && answer.contains("项目里除客户外的其他成员都能看到"), answer);
        assertEquals("# 本案原有的", pages.read(user, space("project").id(), "topics/style.md").content());
        assertTrue(pages.read(user, space("project").id(), "topics/style-2.md").content().contains("编号行"));
        assertTrue(pages.listFiles(user, space("user").id()).stream().noneMatch(f -> f.path().startsWith("topics/")));
    }

    /** 只读成员想存的个人偏好里有本案名称：要说清是因为它得存进本项目、而他在本项目只能读，不能说个人记忆写不了。 */
    @Test
    void aReadOnlyMemberIsToldWhyTheMatterRuleWasNotSaved() {
        when(members.hasWritePermission(any(), any())).thenReturn(false);
        tools.setProjectMembers(members);
        String saved = tools.save_memory("preference", "函件写法", "蓝橙文化的函都要有编号行", false, "user", null);
        String written = tools.memory_write("user", "topics/style.md", "# 写法\n\n蓝橙文化的函都要有编号行", 0);
        for (String answer : List.of(saved, written)) {
            assertTrue(answer.startsWith("Error") || answer.startsWith("错误"), answer);
            assertTrue(answer.contains("蓝橙文化") && answer.contains("存进本项目") && answer.contains("只能读"), answer);
            assertFalse(answer.contains("只有读取权限") || answer.contains("个人记忆写不了"), answer);
        }
        assertTrue(entries.findByUserIdAndScopeIn(user, List.of("user", "global")).stream().allMatch(MemoryManager::isIndexDocumentEntry));
        assertTrue(pages.listFiles(user, space("user").id()).stream().noneMatch(f -> f.path().startsWith("topics/")));
    }

    /** 用户以前学到的规则不动：里面本来就有名称的个人页照样能改别处，但不能再加进新的本案名称。 */
    @Test
    void personalPagesWrittenEarlierAreLeftAlone() {
        MemoryFileView page = pages.write(user, space("user").id(), "topics/old.md", "# 旧规则\n\n蓝橙的函写编号。用贵司", 0);
        assertTrue(tools.memory_edit("user", "topics/old.md", "用贵司", "用贵公司", page.revision()).startsWith("✓"));
        String whole = tools.memory_write("user", "topics/old.md", "# 旧规则\n\n蓝橙的函写编号。先说结论", page.revision() + 1);
        assertTrue(whole.startsWith("✓") && !whole.contains("本案"), whole);
        assertTrue(pages.read(user, space("user").id(), "topics/old.md").content().endsWith("先说结论"));
    }

    /**
     * AI 替律师改个人记忆、加进了本案的名称：不移到本项目（项目成员都能看到），留在个人记忆；
     * 回复里要先问律师，律师同意了才移。
     */
    @Test
    void anAiEditAddingAMatterNameStaysPersonalUntilTheUserAgrees() {
        Long colleague = USERS.incrementAndGet();
        MemoryFileView page = pages.write(user, space("user").id(), "topics/old.md", "# 旧规则\n\n函里写编号。用贵司", 0);
        String edited = tools.memory_edit("user", "topics/old.md", "用贵司", "给远帆用贵公司", page.revision());
        assertTrue(edited.startsWith("✓"), edited);
        assertTrue(edited.contains("远帆") && edited.contains("ask_user") && edited.contains("项目成员都能看到"), edited);
        assertEquals("# 旧规则\n\n函里写编号。给远帆用贵公司", pages.read(user, space("user").id(), "topics/old.md").content());
        String whole = tools.memory_write("user", "topics/old.md", "# 旧规则\n\n蓝橙文化的函写编号。给远帆用贵公司", page.revision() + 1);
        assertTrue(whole.startsWith("✓") && whole.contains("ask_user") && whole.contains("项目成员都能看到"), whole);
        assertTrue(whole.contains("topics/old.md"), whole);
        assertTrue(pages.read(user, space("user").id(), "topics/old.md").content().contains("蓝橙文化的函写编号"));
        assertTrue(pages.listFiles(user, space("project").id()).stream().noneMatch(f -> f.path().startsWith("topics/")),
                "nothing went into the project without the user's agreement");
        in(matter, colleague);
        assertTrue(pages.listFiles(colleague, space("project").id()).stream().noneMatch(f -> f.path().startsWith("topics/")));
        assertFalse(pages.contextIndexes(colleague, matter.getId(), 16_000).contains("远帆用贵公司"), "the colleague's AI does not see it");
    }

    /** 改已有的个人记忆却传 revision 0：按改原文件处理，撞版本就报错，不另存一份到本项目。 */
    @Test
    void rewritingAnExistingPersonalFileWithRevisionZeroDoesNotCopyItIntoTheProject() {
        Long colleague = USERS.incrementAndGet();
        pages.write(user, space("user").id(), "topics/style.md", "# 函件\n\n给客户的函用贵公司", 0);
        String answer = tools.memory_write("user", "topics/style.md", "# 函件\n\n给远帆的函用贵公司", 0);
        assertFalse(answer.startsWith("✓"), answer);
        assertFalse(answer.contains("本项目") || answer.contains("本案有效"), answer);
        assertEquals("# 函件\n\n给客户的函用贵公司", pages.read(user, space("user").id(), "topics/style.md").content());
        assertTrue(pages.listFiles(user, space("project").id()).stream().noneMatch(f -> f.path().startsWith("topics/")),
                "nothing went into the project");
        in(matter, colleague);
        assertFalse(pages.contextIndexes(colleague, matter.getId(), 16_000).contains("远帆的函"), "the colleague's AI does not see it");
    }

    /** dev-board#2669：再存一次已有的个人记忆、新内容提到本案：原位改个人记忆，不另存一份到本项目；要移先问。 */
    @Test
    void reSavingAPersonalPreferenceThatNowNamesTheMatterStaysPersonal() {
        Long colleague = USERS.incrementAndGet();
        String first = tools.save_memory("preference", "函件称谓", "函件一律用「贵公司」", false, "user", null);
        assertTrue(first.contains("作用域: user"), first);

        String again = tools.save_memory("preference", "函件称谓", "给远帆的函一律用「贵公司」", false, "user", null);
        assertTrue(again.startsWith("✓") && again.contains("作用域: user"), again);
        assertTrue(again.contains("远帆") && again.contains("ask_user") && again.contains("没有移到本项目"), again);
        assertFalse(again.contains("改存在本项目") || again.contains("只在本案有效"), again);

        assertEquals(List.of("给远帆的函一律用「贵公司」"), personal("函件称谓"), "updated in place, not a second personal entry");
        assertTrue(inProject("函件称谓").isEmpty(), "no project copy");
        assertTrue(pages.listFiles(user, space("project").id()).stream().noneMatch(f -> f.path().startsWith("topics/")),
                "nothing went into the project notes");
        in(matter, colleague);
        assertFalse(pages.contextIndexes(colleague, matter.getId(), 16_000).contains("远帆的函"), "the colleague's AI does not see it");
    }

    /** dev-board#2669：个人记忆里早就有这个名称，再存一次不算新加进本案的名称，不复制到本项目。 */
    @Test
    void aNameAlreadyInThePersonalPreferenceDoesNotCopyItIntoTheProject() {
        ProjectContextHolder.setProjectId(null);
        assertTrue(tools.save_memory("preference", "远帆称谓", "给远帆的函用贵公司", false, "user", null).contains("作用域: user"));
        in(matter);

        String again = tools.save_memory("preference", "远帆称谓", "给远帆的函用贵公司，落款写律所全称", false, "user", null);
        assertTrue(again.startsWith("✓") && again.contains("作用域: user"), again);
        assertFalse(again.contains("本项目") || again.contains("本案") || again.contains("ask_user"), again);

        assertEquals(List.of("给远帆的函用贵公司，落款写律所全称"), personal("远帆称谓"));
        assertTrue(inProject("远帆称谓").isEmpty(), "no project copy");
    }

    /** dev-board#2669 复核：个人记忆多过 50 条时，排在后面的旧条目也认得出，不另存到本项目。 */
    @Test
    void aPersonalNoteBehindFiftyOthersIsStillFound() {
        assertTrue(tools.save_memory("preference", "函件称谓", "函件一律用贵公司", false, "user", null).contains("作用域: user"));
        for (int i = 0; i < 50; i++) {
            assertTrue(tools.save_memory("preference", "习惯" + i, "第" + i + "条习惯", true, "user", null).contains("作用域: user"));
        }

        String again = tools.save_memory("preference", "函件称谓", "给远帆的函一律用贵公司", false, "user", null);
        assertTrue(again.startsWith("✓") && again.contains("作用域: user"), again);
        assertEquals(List.of("给远帆的函一律用贵公司"), personal("函件称谓"), "updated in place");
        assertTrue(inProject("函件称谓").isEmpty(), "no project copy");
    }

    /** dev-board#2669 复核：查不了已有的个人记忆时这一步失败，什么都不存，更不改存到本项目。 */
    @Test
    void aFailedPersonalLookupSavesNothing() {
        MemoryManager failing = mock(MemoryManager.class);
        when(failing.findPersonalEntry(any(), any())).thenThrow(new RuntimeException("transient DB error"));
        MemoryTools t = new MemoryTools(failing, mock(ProjectMemoryExtractor.class), mock(AgenticRetriever.class));
        t.setMatterNames(names);

        String answer = t.save_memory("preference", "函件称谓", "给远帆的函一律用贵公司", false, "user", null);
        assertTrue(answer.startsWith("Error"), answer);
        assertFalse(answer.contains("作用域") || answer.contains("本项目：") || answer.contains("transient"), answer);
        verify(failing, never()).saveMemory(any());
    }

    /** dev-board#2669 复核：查不了已有的个人记忆文件时 memory_write 报错，什么都不写，更不改存到本项目。 */
    @Test
    void aFailedPersonalFileLookupWritesNothing() {
        MemoryDocumentService docs = mock(MemoryDocumentService.class);
        when(docs.listSpaces(any(), any())).thenReturn(List.of(
                new MemorySpaceView("mine", "user", "个人", true, true, true, null),
                new MemorySpaceView("matter", "project", "项目", true, true, true, null)));
        when(docs.read(any(), eq("mine"), any())).thenThrow(new RuntimeException("transient DB error"));
        MemoryTools t = new MemoryTools(manager, mock(ProjectMemoryExtractor.class), mock(AgenticRetriever.class));
        org.springframework.test.util.ReflectionTestUtils.setField(t, "memoryDocumentService", docs);
        t.setMatterNames(names);

        String answer = t.memory_write("user", "topics/style.md", "# 函件\n\n给远帆的函用贵公司", 0);
        verify(docs, never()).write(any(), any(), any(), any(), anyLong());
        assertTrue(answer.startsWith("Error"), answer);
        assertFalse(answer.contains("本项目：") || answer.contains("transient"), answer);
    }

    /** dev-board#2669 复核：标题多了全角空格、全半角括号不同、大小写不同，还是同一条个人记忆。 */
    @Test
    void aTitleRetypedWithFullWidthSpacesBracketsOrCaseIsTheSameNote() {
        assertTrue(tools.save_memory("preference", "函件称谓（英文）", "英文函用 Dear Sirs", false, "user", null).contains("作用域: user"));
        assertTrue(tools.save_memory("preference", "Email Style", "keep emails short", false, "user", null).contains("作用域: user"));

        String a = tools.save_memory("preference", "\u3000函件称谓(英文)\u00A0", "给远帆的英文函用 Dear Sirs", false, "user", null);
        assertTrue(a.startsWith("✓") && a.contains("作用域: user"), a);
        String b = tools.save_memory("preference", "email style", "emails to 远帆 stay short", false, "user", null);
        assertTrue(b.startsWith("✓") && b.contains("作用域: user"), b);

        assertEquals(List.of("给远帆的英文函用 Dear Sirs"), personal("函件称谓（英文）"));
        assertEquals(List.of("emails to 远帆 stay short"), personal("Email Style"));
        assertTrue(entries.findByProjectIdAndMemoryKeyIn(matter.getId(),
                        List.of("\u3000函件称谓(英文)\u00A0", "email style", "函件称谓（英文）", "Email Style")).stream()
                .noneMatch(e -> !"user".equals(e.getScope()) && !"global".equals(e.getScope())), "no project copy");
    }

    @Test
    void titlesAreComparedOneWay() {
        assertEquals("函件称谓(英文)", MemoryManager.normalizeTitle("\u3000 函件称谓（英文）\u00A0\t"));
        assertEquals("email style", MemoryManager.normalizeTitle("ＥＭＡＩＬ Style"));
        assertEquals("", MemoryManager.normalizeTitle("\u3000\u00A0 "));
        assertEquals("", MemoryManager.normalizeTitle(null));
        assertEquals("a b", MemoryManager.normalizeTitle(" ".repeat(200_000) + "a b" + "\u3000".repeat(200_000)));
    }

    @Test
    void namesAreTakenApartSensibly() {
        assertTrue(of("Acme v. Globex Ltd").containsAll(List.of("Acme", "Globex")));
        assertTrue(of("Smith Acquisition").contains("Smith"));
        assertTrue(of("北京远山科技有限公司与上海明河贸易有限公司买卖合同纠纷").containsAll(List.of("远山", "明河")));
        assertTrue(of("张伟与王芳离婚纠纷").containsAll(List.of("张伟", "王芳")));
        for (String general : List.of("合同审查", "劳动争议", "法律意见书", "新建项目", "房屋租赁合同纠纷", "客户投诉处理", "股权转让项目", "银行贷款合同审查",
                "公司章程模板", "2026年度常年法律顾问", "Contract review", "Employee Handbook update", "Supply Agreement", "Master Services Agreement")) {
            assertEquals(java.util.Set.of(), of(general).stream().filter(n -> n.chars().anyMatch(Character::isLetter) && !n.matches("2026年?"))
                    .collect(java.util.stream.Collectors.toSet()), general);
        }
    }

    /** 平时只说「栖山」，项目里写的是「栖山酒店」或「栖山假日酒店」：也是本案的名称，不能进个人记忆。 */
    @Test
    void theShortWayToSayANameIsTheNameToo() {
        for (String matterName : List.of("栖山酒店设备争议（棠浦电器）", "栖山假日酒店设备争议（棠浦电器）", "北京栖山酒店合同纠纷")) {
            in(project(matterName, "BLANK"));
            String answer = tools.save_memory("preference", "函件写法", "栖山这家客户的函，标题下面要有一行“抄送：栖山法务部”", false, "user", null);
            assertTrue(answer.contains("作用域: project"), matterName + ": " + answer);
            assertTrue(tools.save_memory("preference", "金额", "金额前面都加上“人民币”", false, "user", null).contains("作用域: user"), matterName);
        }
        in(project("栖山酒店设备争议（棠浦电器）", "BLANK"));
        assertTrue(tools.save_memory("preference", "语气", "给棠浦的函语气客气", false, "user", null).contains("作用域: project"));
        in(project("北京市人民医院药品采购合同纠纷", "BLANK"));
        assertTrue(tools.save_memory("preference", "金额", "金额前面都加上“人民币”", false, "user", null).contains("作用域: user"));
        in(project("大写金额票据纠纷", "BLANK"));
        assertTrue(tools.save_memory("preference", "金额", "金额后面都要用括号写上大写", false, "user", null).contains("作用域: user"));
    }

    @Test
    void openingsAreTakenAfterThePlaceAndNeverFromCommonWords() {
        for (String name : List.of("北京栖山酒店", "栖山假日酒店", "浙江嘉兴栖山假日酒店", "义乌市栖山假日酒店有限公司", "嘉兴栖山")) {
            java.util.Set<String> out = of(name + "合同纠纷");
            MatterNames.addOpenings(out);
            assertTrue(out.contains("栖山"), name + " " + out);
        }
        java.util.Set<String> none = new java.util.LinkedHashSet<>();
        for (String name : List.of("北京市人民医院合同纠纷", "人民商场租赁合同", "关于双方往来款的争议", "上海第一百货", "华东师范大学采购", "跨境电商平台合规", "公司章程模板", "常年法律顾问")) none.addAll(of(name));
        MatterNames.addOpenings(none);
        for (String habit : List.of("金额前面都加上“人民币”", "我的函里称呼对方都写“贵方”", "函的标题写“关于什么什么的函”", "双方名称第一次出现写全称", "日期写成 2027 年 5 月 6 日", "上海的法院用当地的格式")) {
            assertTrue(none.stream().noneMatch(habit::contains), habit + " " + none);
        }
    }

    /** 两三个字的名称和人的姓名本来就短，不再往下截：截成两个字会碰上不相干的话。 */
    @Test
    void shortNamesAndPeopleAreNotCutFurther() {
        for (String name : List.of("栖山", "栖山阁", "高明远", "王安全")) {
            java.util.Set<String> out = of(name + "合同纠纷");
            MatterNames.addOpenings(out);
            assertEquals(java.util.Set.of(name), out, name);
        }
        java.util.Set<String> people = of("高明远与王方便离婚纠纷");
        MatterNames.addOpenings(people);
        assertTrue(people.containsAll(List.of("高明远", "王方便")), people.toString());
        for (String habit : List.of("把结论写得高明一点", "写得方便客户看")) assertTrue(people.stream().noneMatch(habit::contains), habit + " " + people);
        in(project("高明远与王方便离婚纠纷", "BLANK"));
        assertTrue(tools.save_memory("preference", "称呼", "给高明远的函写全名", false, "user", null).contains("作用域: project"));
        assertTrue(tools.save_memory("preference", "语气", "结论写得高明一点", false, "user", null).contains("作用域: user"));
    }

    /** 去掉行业词剩不下两个字的客户（「山东钢铁集团有限公司」「甲酒店有限公司」）：简称不够格，全称照样只属于本案。 */
    @Test
    void aClientWhoseNameIsMostlyIndustryWordsIsStillThisMatter() {
        for (String client : List.of("甲酒店有限公司", "山东钢铁集团有限公司", "中国农业银行股份有限公司", "中国旅游集团有限公司", "北京饭店", "北京大酒店", "鑫电器有限公司", "金百货有限公司",
                "X Corp.", "Q Company Limited", "栖山酒店有限公司", "Northwind Trading Ltd.")) {
            Project p = project("新项目", "BLANK");
            p.setListedCompanyName(client);
            in(projects.saveAndFlush(p));
            String answer = tools.save_memory("preference", "函件写法", "给" + client + "的函都要有编号行", false, "user", null);
            assertTrue(answer.contains("作用域: project"), client + ": " + answer);
            assertTrue(tools.save_memory("preference", "金额", "金额前面都加上“人民币”", false, "user", null).contains("作用域: user"), client);
        }
        in(project("山东钢铁集团有限公司与鑫电器买卖合同纠纷", "BLANK"));
        for (String rule : List.of("山东钢铁的函语气客气", "给鑫电器写信用贵公司")) {
            assertTrue(tools.save_memory("preference", "语气", rule, false, "user", null).contains("作用域: project"), rule);
        }
        // 公司全称后面的「与」是连接，不是对方名称的头一个字；「集团有限公司」是一整段
        assertTrue(of("蓝橙集团有限公司与星桥文化合同纠纷").containsAll(List.of("蓝橙集团有限公司", "蓝橙", "星桥文化", "星桥")), of("蓝橙集团有限公司与星桥文化合同纠纷").toString());
        assertTrue(of("蓝橙有限公司和星桥文化合同纠纷").contains("星桥"), of("蓝橙有限公司和星桥文化合同纠纷").toString());
        in(project("Northwind Trading Ltd.", "BLANK"));
        assertTrue(tools.save_memory("preference", "称呼", "给Northwind的函写全名", false, "user", null).contains("作用域: project"));
        java.util.Set<String> fromText = new java.util.LinkedHashSet<>();
        MatterNames.addFromText(fromText, "甲方为甲酒店有限公司");
        assertTrue(fromText.containsAll(List.of("甲酒店有限公司", "甲酒店")), fromText.toString());
    }

    /** 只留全称的名称不能带进泛称：行业话、没有名称的公司、截出来的半个词都不算本案的名称。 */
    @Test
    void keepingTheFullNameDoesNotLetGenericWordsIn() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String name : List.of("上海新能源有限公司", "新能源有限公司", "微电子有限公司", "北京大酒店有限公司", "鑫电器有限公司", "甲酒店有限公司", "中国旅游集团有限公司", "上海大公司")) MatterNames.addParty(out, name);
        for (String name : List.of("新能源汽车采购项目", "大酒店装修合同", "旧家具买卖合同纠纷", "两酒店租赁合同", "废钢铁买卖合同")) MatterNames.addMatterName(out, name);
        for (String name : List.of("电器有限公司", "投资有限公司", "有限责任公司", "北京有限公司", "上海公司", "某电器有限公司", "A Company")) {
            MatterNames.addMatterName(out, name);
            MatterNames.addParty(out, name);
        }
        for (String text : List.of("甲方为电器有限公司", "星桥系统工程有限公司", "向阳电子有限公司")) MatterNames.addFromText(out, text);
        MatterNames.addOpenings(out);
        assertTrue(out.containsAll(List.of("上海新能源有限公司", "新能源有限公司", "微电子有限公司", "北京大酒店有限公司", "鑫电器有限公司")), out.toString());
        for (String habit : List.of("新能源汽车的合同先看质保", "微电子行业的术语不翻译", "大酒店的合同先看消防", "旧家具写明成色", "电器有限公司写全称", "投资有限公司写全称",
                "有限责任公司的章程先看表决条款", "北京的法院用当地格式", "上海公司用沪字编号", "某电器有限公司这样的写法只用在范本里", "旅游合同先看退改", "A Company is written in full",
                "两酒店之间的合同分开写", "废钢铁写明等级", "系统工程的合同先看验收", "太阳电子签章放在末页", "上海大学的函用全称")) {
            assertTrue(out.stream().noneMatch(habit::contains), habit + " " + out);
        }
    }

    @Test
    void companyNamesInFilesAreReadBothWays() {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (String text : List.of("甲方为人和投资有限公司", "人和投资有限公司", "北京为民科技有限公司", "对方向雾港物流有限公司")) MatterNames.addFromText(out, text);
        assertTrue(out.containsAll(List.of("人和", "为民", "雾港")), out.toString());
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> MatterNames.addParty(new java.util.HashSet<>(), "文化传媒".repeat(60) + "店"));
        MatterNames.addParty(out, "星桥文化传媒有限公司");
        assertTrue(out.contains("星桥"));
        java.util.Set<String> none = new java.util.LinkedHashSet<>();
        for (String text : List.of("公司性质为有限责任公司", "甲方为一家有限责任公司", "依法设立的有限责任公司", "投资有限公司", "诚信集团")) MatterNames.addFromText(none, text);
        for (String habit : List.of("有限责任公司的章程先看表决条款", "一家公司一份函", "写诚信原则时引用原文", "投资条款单独成节")) {
            assertTrue(none.stream().noneMatch(habit::contains), habit + " " + none);
        }
    }

    /** 随手对话、独立文件不是案件：那里没有「本案」，用户要记的习惯照样是个人的。 */
    @Test
    void aQuickChatHasNoMatterToKeepItIn() {
        in(project("临时对话 蓝橙文化", "SCRATCH"));
        assertTrue(tools.save_memory("preference", "称谓", "蓝橙文化的函用贵公司", false, "user", null).contains("作用域: user"));
    }

    private static java.util.Set<String> of(String matterName) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        MatterNames.addMatterName(out, matterName);
        return out;
    }

    private Project project(String name, String type) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType(type);
        p.setUserId(user);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        return projects.saveAndFlush(p);
    }

    private void in(Project p) {
        in(p, user);
    }

    private void in(Project p, Long who) {
        ProjectContextHolder.setUserId(who);
        ProjectContextHolder.setProjectId(String.valueOf(p.getId()));
    }

    private List<String> personal(String key) {
        return entries.findByUserIdAndScopeIn(user, List.of("user")).stream()
                .filter(e -> !MemoryManager.isIndexDocumentEntry(e) && key.equals(e.getMemoryKey()))
                .map(MemoryEntry::getMemoryValue).toList();
    }

    private List<MemoryEntry> inProject(String key) {
        return entries.findByProjectIdAndMemoryKeyIn(matter.getId(), List.of(key)).stream()
                .filter(e -> !"user".equals(e.getScope()) && !"global".equals(e.getScope())).toList();
    }

    private CoreCardCleanup cleanup(SystemSettingService settings, MemoryDocumentRepository records) {
        return new CoreCardCleanup(settings, cards, spaces, records, manager, pages, transactions);
    }

    private ProjectMemory card() {
        return manager.getProjectMemory(matter.getId()).orElseThrow();
    }

    private MemorySpaceView space(String scope) {
        return pages.listSpaces(user, ProjectContextHolder.getProjectIdAsLong()).stream().filter(s -> scope.equals(s.scope())).findFirst().orElseThrow();
    }

    private MemoryFileView page(String title) {
        MemoryDocument found = documents.findBySpaceIdAndDeletedFalseOrderByPathAsc(space("project").id()).stream()
                .filter(d -> title.equals(d.getTitle())).findFirst().orElseThrow();
        return pages.read(user, space("project").id(), found.getPath());
    }

    private void delete(String title) {
        MemoryFileView page = page(title);
        pages.delete(user, space("project").id(), page.path(), page.revision());
    }
}
