// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.*;
import jakarta.persistence.Column;
import jakarta.persistence.EntityManager;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.checkba.service.ProjectDeletionRetention.KEPT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 删案卷不许再漏表（dev-board#3020）。
 *
 * 往每一张带项目编号的表里各放一行，真的删一次项目，再看谁还在。新增一张带项目编号的表而没有在
 * {@link ProjectService} 里删掉它，这里就红；确实要留的，写进 {@link ProjectDeletionRetention#KEPT} 并说明理由。
 * 没有项目编号的子表认不出来，靠 {@link #rowsThatOnlyPointAtSomethingInTheCaseGoToo()} 逐张写明。
 */
@SpringBootTest(properties =
        "spring.datasource.url=jdbc:h2:mem:project-delete-coverage;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1")
@ActiveProfiles("desktop")
class ProjectDeleteCoverageTest {

    private static ProjectFileAccessService.LocalAiPlaces previousLocalAiPlaces;

    @BeforeAll
    static void rememberLocalAiPlaces() {
        previousLocalAiPlaces = (ProjectFileAccessService.LocalAiPlaces)
                ReflectionTestUtils.getField(ProjectFileAccessService.class, "localAiPlaces");
    }

    @AfterAll
    static void restoreLocalAiPlaces() {
        ProjectFileAccessService.setLocalAiPlaces(previousLocalAiPlaces);
    }

    @org.springframework.test.context.DynamicPropertySource
    static void ownStorage(org.springframework.test.context.DynamicPropertyRegistry registry) throws Exception {
        Path root = Files.createDirectories(Path.of("target")).toAbsolutePath();
        Path own = Files.createTempDirectory(root, "delete-coverage-");
        registry.add("storage.local.root-path", own::toString);
    }

    /** 合成的行会被每分钟的后台任务当真（例如 AssignmentEngine 去跑一条交办），这里不让它们插进来。 */
    @org.springframework.test.context.bean.override.mockito.MockitoBean(name = "taskScheduler") org.springframework.scheduling.TaskScheduler clock;

    @Autowired private ProjectService projectService;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactions;

    @Autowired private com.checkba.controller.AccountController accountController;
    @Autowired private com.checkba.service.team.TeamUsageRollupService teamUsage;
    @Autowired private com.checkba.service.ai.extraction.ExtractionCostService extractionCosts;

    private final AtomicLong numbers = new AtomicLong(700_000);

    /** The meeting plugin keeps its list of meetings in files, per user and case (dev-board#3032). */
    @Test
    void theMeetingListOfThePluginGoesWithTheCaseAndOnlyThat() throws Exception {
        Long deleted = project(), other = project();
        var users = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data/tencent-meeting/users");
        var gone = List.of(users.resolve("7/projects/" + deleted), users.resolve("8/projects/" + deleted));
        var kept = List.of(users.resolve("7/projects/" + other + "/state.json"), users.resolve("7/projects/" + deleted + "9/state.json"),
                users.resolve(deleted + "/projects/" + other + "/state.json"), users.resolve("7/state.json"));
        for (var dir : gone) {
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Files.writeString(dir.resolve("state.json"), "{}");
            java.nio.file.Files.writeString(dir.resolve(".state-1.json"), "{}"); // left by a write that was cut off
        }
        for (var file : kept) {
            java.nio.file.Files.createDirectories(file.getParent());
            java.nio.file.Files.writeString(file, "{}");
        }
        // A link is not followed: what it points at may belong to something else.
        var elsewhere = java.nio.file.Files.createTempDirectory("elsewhere");
        var outside = java.nio.file.Files.createDirectories(elsewhere.resolve(deleted.toString())).resolve("state.json");
        java.nio.file.Files.writeString(outside, "{}");
        var link = java.nio.file.Files.createDirectories(users.resolve("9")).resolve("projects");
        java.nio.file.Files.deleteIfExists(link);
        java.nio.file.Files.createSymbolicLink(link, elsewhere);

        projectService.deleteProject(deleted);

        for (var dir : gone) assertTrue(java.nio.file.Files.notExists(dir), dir.toString());
        for (var file : kept) assertTrue(java.nio.file.Files.exists(file), file.toString());
        assertTrue(java.nio.file.Files.exists(outside));
        java.nio.file.Files.delete(link);
    }

    @Test
    void everyTableWithAProjectNumberIsEmptiedOrHasAReasonToStay() throws Exception {
        Long deleted = project();
        Long other = project();
        Map<String, Class<?>> columns = new TreeMap<>();
        Set<String> texts = new TreeSet<>();
        for (var entity : em.getMetamodel().getEntities()) {
            for (var attribute : entity.getSingularAttributes()) {
                if (!attribute.getName().toLowerCase().matches(".*(project|case|matter)id")) continue;
                String column = entity.getName() + "." + attribute.getName();
                assertTrue(Set.of(Long.class, long.class, String.class).contains(attribute.getJavaType()), column + " 是没见过的编号类型 " + attribute.getJavaType());
                columns.put(column, entity.getJavaType());
                if (attribute.getJavaType() == String.class) texts.add(column);
            }
        }
        assertTrue(columns.size() > 60, "只找到这些: " + columns.keySet());
        for (var column : columns.entrySet()) {
            String field = column.getKey().substring(column.getKey().indexOf('.') + 1);
            row(column.getValue(), Map.of(field, number(column.getKey(), texts, deleted)));
            row(column.getValue(), Map.of(field, number(column.getKey(), texts, other)));
        }

        projectService.deleteProject(deleted);

        Set<String> left = new TreeSet<>();
        Set<String> takenFromTheOtherCase = new TreeSet<>();
        for (String column : columns.keySet()) {
            if (count(column, number(column, texts, deleted)) > 0) left.add(column);
            if (count(column, number(column, texts, other)) != 1) takenFromTheOtherCase.add(column);
        }
        assertEquals(Set.of(), takenFromTheOtherCase, "别的项目的行也被删了");
        Set<String> missed = new TreeSet<>(left);
        missed.removeAll(KEPT.keySet());
        assertEquals(Set.of(), missed, "删项目后这些表还有它的行。属于案卷内容就加进 ProjectService 的清单，要留就在 ProjectDeletionRetention 写明理由");
        Set<String> stale = new TreeSet<>(KEPT.keySet());
        stale.removeAll(left);
        assertEquals(Set.of(), stale, "KEPT 里这些已经会被删掉（或没有这个字段了），把它们去掉");
    }

    private static final String DIRECTORY = "(?:globalRoot\\(\\)|[sS]torageRoot)(?:\\)|\\s|\\.toAbsolutePath\\(\\)|\\.normalize\\(\\))*(?:\\.resolve\\(|,\\s*)\"([\\w.-]+)";
    private static final String STORAGE_KEY = "\\w*(?:[pP]ath|[kK]ey)\\s*=\\s*\"([\\w.-]+)/\"\\s*\\+|KEPT_ROOT\\s*=\\s*\"([\\w.-]+)\"";
    private static final String DATA = "dataDir\\(\\)\\.resolve\\(\"([\\w.-]+)|\"(plugin-data)";
    private static final String TABLE = "\\.table\\(\"(\\w+)\"|(?i:insert\\s+into)\\s+(\\w+)";

    /** 逐表核对看不见的地方：每一处都要有人想过删案卷时怎么办，登记在 {@link ProjectDeletionRetention#BY_HAND}。 */
    @Test
    void placesThatTheRowCheckCannotSeeAreRegisteredByHand() throws Exception {
        Set<String> found = new TreeSet<>();
        Set<String> mapped = new TreeSet<>(em.unwrap(org.hibernate.Session.class).getSessionFactory()
                .unwrap(org.hibernate.engine.spi.SessionFactoryImplementor.class).getMappingMetamodel().streamEntityDescriptors()
                .map(entity -> entity.getIdentifierTableName().toLowerCase()).toList());
        List<Path> sources = new ArrayList<>();
        for (Path tree : List.of(Path.of("src/main/java"), Path.of("../official-plugins"))) {
            try (var walk = Files.walk(tree)) {
                walk.filter(file -> file.toString().endsWith(".java") && !file.toString().contains("/src/test/")
                        && !file.endsWith("ProjectDeletionRetention.java")).forEach(sources::add);
            }
        }
        for (Path file : sources) {
            String source = Files.readString(file);
            names(source, DIRECTORY).forEach(name -> found.add("目录 " + name));
            // word/ 是 docx 包里的路径，不是磁盘目录
            names(source, STORAGE_KEY).stream().filter(name -> !name.equals("word")).forEach(name -> found.add("目录 " + name));
            names(source, DATA).forEach(name -> found.add("数据 " + name));
            names(source, TABLE).stream().filter(name -> !mapped.contains(name.toLowerCase())).forEach(name -> found.add("表 " + name));
        }
        for (var entity : em.getMetamodel().getEntities())
            for (var attribute : entity.getSingularAttributes())
                if (attribute.getName().toLowerCase().matches(".*(ownerkey|scopekey|repokey|projectkey|projectuid|casekey|matterkey)"))
                    found.add("列 " + entity.getName() + "." + attribute.getName());

        Set<String> missing = new TreeSet<>(found);
        missing.removeAll(ProjectDeletionRetention.BY_HAND.keySet());
        assertEquals(Set.of(), missing, "想清楚删案卷时这些怎么办，再写进 ProjectDeletionRetention.BY_HAND");
        Set<String> stale = new TreeSet<>(ProjectDeletionRetention.BY_HAND.keySet());
        stale.removeAll(found);
        assertEquals(Set.of(), stale, "BY_HAND 里这些已经没有了，去掉");
    }

    private static Set<String> names(String source, String pattern) {
        Set<String> names = new TreeSet<>();
        var matcher = java.util.regex.Pattern.compile(pattern).matcher(source);
        while (matcher.find()) names.add(matcher.group(1) != null ? matcher.group(1) : matcher.group(2));
        return names;
    }

    /** 这些表没有项目编号，只指向案卷里的另一行。 */
    @Test
    void rowsThatOnlyPointAtSomethingInTheCaseGoToo() throws Exception {
        Long deleted = project();
        Long other = project();
        Map<Object, String> gone = new LinkedHashMap<>();
        Map<Object, String> kept = new LinkedHashMap<>();
        contents(deleted, gone, kept);
        contents(other, kept, kept);
        // 改成对自己所有案件生效的规则与记忆，是本人的，不跟着案卷走。
        kept.put(row(HarnessEvolutionEntry.class, Map.of("projectId", deleted, "scope", "user")), "HarnessEvolutionEntry");
        kept.put(row(MemoryEntry.class, Map.of("projectId", deleted, "scope", "user")), "MemoryEntry");
        // 和案卷无关的群聊、私聊，以及没归到任何案卷的会议记录。
        chat(Map.of(), kept);
        kept.put(row(TencentMeetingRecord.class, Map.of()), "TencentMeetingRecord");

        projectService.deleteProject(deleted);

        List<String> left = new ArrayList<>();
        for (var e : gone.entrySet()) if (exists(e.getKey())) left.add(e.getValue());
        assertEquals(List.of(), left, "删项目后还在");
        List<String> lost = new ArrayList<>();
        for (var e : kept.entrySet()) if (!exists(e.getKey())) lost.add(e.getValue());
        assertEquals(List.of(), lost, "不该删的被删了");
    }

    /** 计费的五张表留下来核对花费，只留编号、时间、数量和金额；新加的文字列没写进这里就会红。 */
    private static final Map<Class<?>, Set<String>> TEXT_OF_COST_ROWS = Map.of(
            ClientAgentSpend.class, Set.of("month", "currency"),
            ClientAgentHold.class, Set.of("month", "model", "state"),
            ExtractionRun.class, Set.of("id", "pluginId", "tableRef", "status", "language", "modelId", "currency", "channel"),
            ExtractionRunUsage.class, Set.of("runId"),
            AssistantAssignmentRun.class, Set.of("idempotencyKey", "triggerType", "status", "failureCode", "conversationId", "agentRunId",
                    "replacedModel", "replacedModelId", "answeredModel", "standInCurrency", "stoppedReadingReason", "decision", "costState", "costCurrency"));

    @Test
    void costRowsStayWithoutAnyContent() throws Exception {
        Long deleted = project(), other = project();
        Map<Class<?>, Object> of = new LinkedHashMap<>(), untouched = new LinkedHashMap<>();
        Object run = null;
        for (var pid : List.of(deleted, other)) {
            Object its = costRow(ExtractionRun.class, Map.of("projectId", pid, "status", "done"));
            if (pid.equals(deleted)) run = its;
            for (Class<?> type : TEXT_OF_COST_ROWS.keySet())
                (pid.equals(deleted) ? of : untouched).put(type, type == ExtractionRun.class ? its
                        : costRow(type, type == ExtractionRunUsage.class ? Map.of("runId", id(its)) : Map.of("projectId", pid)));
        }

        projectService.deleteProject(deleted);

        for (var e : TEXT_OF_COST_ROWS.entrySet()) {
            assertEquals(e.getValue(), textsOf(of.get(e.getKey())), e.getKey().getSimpleName() + " 删案卷后还留着的文字列");
            assertTrue(textsOf(untouched.get(e.getKey())).size() >= e.getValue().size());
        }
        assertTrue(textsOf(untouched.get(ExtractionRun.class)).contains("tableInstructions"), "别的案卷的抽取说明被清掉了");
        ExtractionRun finished = em.find(ExtractionRun.class, id(run));
        assertEquals("done", finished.getStatus());
        assertEquals(((ExtractionRun) run).getCreatedAt().toLocalDate(), finished.getCreatedAt().toLocalDate());
    }

    /** 助理交办的运行：正文清掉，花了多少照旧；没跑完的就此结束，没结清的之后还能结清。 */
    @Test
    void whatAssistantRunsCostStaysWithoutTheirContent() throws Exception {
        Long deleted = project(), other = project();
        Map<String, Object> cost = Map.of("costState", "SETTLED", "costMicros", 1_234_567L, "costCurrency", "CNY", "status", "SUCCEEDED");
        Map<Long, Object> settled = new HashMap<>();
        for (Long pid : List.of(deleted, other)) {
            Map<String, Object> values = new HashMap<>(cost);
            values.putAll(Map.of("projectId", pid, "assignmentId", numbers.incrementAndGet(), "idempotencyKey", "file:合成答辩状.docx", "did", "读了合成答辩状"));
            settled.put(pid, row(AssistantAssignmentRun.class, values));
        }
        Long assignment = numbers.incrementAndGet();
        Object queued = row(AssistantAssignmentRun.class, Map.of("projectId", deleted, "assignmentId", assignment, "idempotencyKey", "a", "status", "QUEUED", "costState", "NONE"));
        Object running = row(AssistantAssignmentRun.class, Map.of("projectId", deleted, "assignmentId", assignment, "idempotencyKey", "b", "status", "RUNNING",
                "costState", "PENDING", "conversationId", "c-running", "agentRunId", "r-running"));
        LocalDateTime before = LocalDateTime.now().minusSeconds(5);

        projectService.deleteProject(deleted);

        for (Long pid : List.of(deleted, other)) {
            AssistantAssignmentRun after = em.find(AssistantAssignmentRun.class, id(settled.get(pid)));
            assertEquals("SUCCEEDED SETTLED 1234567 CNY", after.getStatus() + " " + after.getCostState() + " " + after.getCostMicros() + " " + after.getCostCurrency());
            assertEquals(pid.equals(other) ? "读了合成答辩状" : null, after.getDid());
            assertEquals(pid.equals(other) ? "file:合成答辩状.docx" : "deleted:" + after.getId(), after.getIdempotencyKey());
        }
        for (Object unfinished : List.of(queued, running)) {
            AssistantAssignmentRun after = em.find(AssistantAssignmentRun.class, id(unfinished));
            assertEquals("FAILED", after.getStatus());
            assertTrue(after.getFinishedAt().isAfter(before));
        }
        List<Long> stillToSettle = em.createQuery("select r.id from AssistantAssignmentRun r where r.projectId = :pid and r.costState = 'PENDING' "
                + "and r.finishedAt >= :since and r.conversationId = 'c-running' and r.agentRunId = 'r-running'", Long.class)
                .setParameter("pid", deleted).setParameter("since", before).getResultList();
        assertEquals(List.of(id(running)), stillToSettle);
    }

    /** 还在跑的抽取随案卷结束，不再占着这个人「同时最多两个」的名额。 */
    @Test
    void anUnfinishedExtractionOfADeletedCaseIsClosed() throws Exception {
        Long deleted = project(), other = project(), user = numbers.incrementAndGet();
        List<Object> open = new ArrayList<>();
        for (String status : List.of("queued", "reading", "awaiting_confirmation", "running"))
            open.add(row(ExtractionRun.class, Map.of("projectId", deleted, "userId", user, "status", status)));
        Object elsewhere = row(ExtractionRun.class, Map.of("projectId", other, "userId", user, "status", "running"));

        projectService.deleteProject(deleted);

        for (Object run : open) {
            ExtractionRun after = em.find(ExtractionRun.class, id(run));
            assertEquals("cancelled", after.getStatus());
            assertTrue(after.getFinishedAt() != null);
        }
        assertEquals("running", em.find(ExtractionRun.class, id(elsewhere)).getStatus());
        assertEquals(1, em.createQuery("select count(r) from ExtractionRun r where r.userId = :u and r.status in ('queued', 'reading', 'awaiting_confirmation', 'running')", Long.class)
                .setParameter("u", user).getSingleResult());
    }

    /** 花过的钱在三处汇总里照样算得出来：设置页的用量、团队日报、一次抽取的结算金额。 */
    @Test
    void whatTheCaseCostStillAddsUp() throws Exception {
        Long deleted = project(), user = numbers.incrementAndGet();
        Object run = row(ExtractionRun.class, Map.of("projectId", deleted, "userId", user, "status", "done"));
        for (int i = 0; i < 2; i++) {
            Object usage = row(TokenUsage.class, Map.of("projectId", deleted, "userId", user, "cost", new BigDecimal("0.25"), "costSource", "estimate", "createdAt", LocalDateTime.now()));
            row(ExtractionRunUsage.class, Map.of("runId", id(run), "tokenUsageId", id(usage)));
        }
        List<Object> before = sums(user, (String) id(run));
        assertTrue(before.toString().startsWith("[50.0000, 2, 0.5"), before.toString());

        projectService.deleteProject(deleted);

        assertEquals(before, sums(user, (String) id(run)));
    }

    @SuppressWarnings("unchecked")
    private List<Object> sums(Long user, String run) {
        Map<String, Object> page = org.springframework.test.util.ReflectionTestUtils.invokeMethod(accountController, "localUsage", user);
        Map<String, Object> day = teamUsage.rollupFor(LocalDate.now(), user);
        return List.of(extractionCosts.settledCents(run, new com.checkba.service.ai.extraction.ExtractionCostService.Rate("byok", "USD", 1.0), LocalDateTime.now()),
                page.get("records"), page.get("estimatedCostUsd"), page.get("totalTokens"), ((List<?>) page.get("recent")).size(), day.get("tokens"),
                // 案卷名随案卷删掉，日报里只剩编号和数
                ((List<?>) day.get("projects")).stream().map(p -> { var row = new TreeMap<>((Map<String, Object>) p); row.remove("label"); return row; }).toList());
    }

    /** 每个文字列都填上的一行。 */
    private Object costRow(Class<?> type, Map<String, Object> values) throws Exception {
        Map<String, Object> all = new LinkedHashMap<>();
        for (Field field : type.getDeclaredFields())
            if (field.getType() == String.class && !Modifier.isStatic(field.getModifiers())) all.put(field.getName(), synthetic(field, field.getAnnotation(Column.class)));
        all.putAll(values);
        return row(type, all);
    }

    private Set<String> textsOf(Object row) throws Exception {
        Object now = em.find(row.getClass(), id(row));
        Set<String> out = new TreeSet<>();
        if (now == null) return out;
        for (Field field : now.getClass().getDeclaredFields()) {
            if (field.getType() != String.class || Modifier.isStatic(field.getModifiers())) continue;
            field.setAccessible(true);
            if (field.get(now) != null) out.add(field.getName());
        }
        return out;
    }

    /** 发消息只锁会话行：正在提交的那一条，删案卷要等它提交完再一起删，不能留成没有会话的消息。 */
    @Test
    void aMessageBeingSentWhileTheCaseIsDeletedDoesNotStayBehind() throws Exception {
        Long pid = project();
        String conversation = chat(Map.of("projectId", pid), new LinkedHashMap<>());
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch deleting = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> send = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                em.createQuery("select c from ImConversation c where c.id = :id", ImConversation.class).setParameter("id", conversation)
                        .setLockMode(LockModeType.PESSIMISTIC_WRITE).getSingleResult();
                ImMessage message = new ImMessage();
                message.setUid(UUID.randomUUID().toString());
                message.setConversationId(conversation);
                message.setSenderId(1L);
                message.setClientMessageId("in-flight");
                message.setText("synthetic");
                message.setCreatedAt(Instant.now());
                em.persist(message);
                em.flush();
                written.countDown();
                try {
                    assertTrue(deleting.await(10, TimeUnit.SECONDS));
                    Thread.sleep(700);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }));
            assertTrue(written.await(10, TimeUnit.SECONDS));
            Future<?> delete = pool.submit(() -> {
                deleting.countDown();
                projectService.deleteProject(pid);
            });
            send.get(20, TimeUnit.SECONDS);
            delete.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0L, em.createQuery("select count(m) from ImMessage m where m.conversationId = :id", Long.class)
                .setParameter("id", conversation).getSingleResult());
    }

    /** @param money what the case cost: stays when the case goes */
    private void contents(Long pid, Map<Object, String> rows, Map<Object, String> money) throws Exception {
        Object file = row(ProjectFile.class, Map.of("projectId", pid));
        String conversation = "conversation-" + pid;
        Object message = row(ProjectAiMessage.class, Map.of("projectId", pid, "conversationId", conversation));
        Object tag = row(Tag.class, Map.of("projectId", pid));
        Object extraction = row(ExtractionRun.class, Map.of("projectId", pid));
        Object document = row(PluginDoc.class, Map.of("projectId", pid));
        Object assignment = row(AssistantAssignment.class, Map.of("projectId", pid));
        Object review = row(ProjectFileReview.class, Map.of("projectId", pid));
        Object space = row(MemoryDocumentSpace.class, Map.of("scope", "project", "ownerKey", String.valueOf(pid)));
        for (Object parent : List.of(file, message, tag, document, assignment, review, space))
            rows.put(parent, parent.getClass().getSimpleName());
        money.put(extraction, "ExtractionRun");
        add(money, ExtractionRunUsage.class, Map.of("runId", id(extraction)));
        add(rows, ProjectAiMessageAttachment.class, Map.of("messageId", id(message)));
        add(rows, AgentTodoList.class, Map.of("conversationId", conversation));
        add(rows, ConversationSummary.class, Map.of("conversationId", conversation));
        add(rows, FileTag.class, Map.of("fileId", id(file)));
        add(rows, FileTag.class, Map.of("tagId", id(tag)));
        add(rows, FileVariable.class, Map.of("fileId", id(file)));
        add(rows, ProjectFileTextCache.class, Map.of("fileId", id(file)));
        add(rows, ExtractionFile.class, Map.of("runId", id(extraction)));
        add(rows, ExtractionRunColumn.class, Map.of("runId", id(extraction)));
        add(rows, PluginDocEntry.class, Map.of("docId", id(document)));
        add(money, AssistantAssignmentRun.class, Map.of("projectId", pid, "assignmentId", id(assignment)));
        add(rows, AssistantAssignmentSeenFile.class, Map.of("assignmentId", id(assignment)));
        add(rows, ProjectFileReviewComment.class, Map.of("reviewId", id(review)));
        add(rows, MemoryDocument.class, Map.of("spaceId", id(space)));
        add(rows, MemoryEntry.class, Map.of("projectId", pid, "scope", "file"));
        add(rows, HarnessEvolutionEntry.class, Map.of("projectId", pid, "scope", "project"));
        add(rows, TencentMeetingRecord.class, Map.of("projectId", pid));
        chat(Map.of("projectId", pid), rows);
        chat(Map.of("agentProjectId", pid), rows);
    }

    /** 一个会话和它的五张子表：子表都只有会话编号（dev-board#3032）。附件正文就在 im_attachment 行里，没有另外的文件。 */
    private String chat(Map<String, Object> owner, Map<Object, String> rows) throws Exception {
        String id = UUID.randomUUID().toString();
        Map<String, Object> conversation = new HashMap<>(owner);
        conversation.put("id", id);
        add(rows, ImConversation.class, conversation);
        for (Class<?> child : List.of(ImMessage.class, ImMember.class, ImAttachment.class, ImAgentTurn.class, ImInvitation.class))
            add(rows, child, Map.of("conversationId", id));
        return id;
    }

    private void add(Map<Object, String> rows, Class<?> type, Map<String, Object> values) throws Exception {
        rows.put(row(type, values), type.getSimpleName());
    }

    private Long project() throws Exception {
        return (Long) id(row(Project.class, Map.of("name", "Synthetic case", "projectType", "GENERAL")));
    }

    /** 一行合成数据：给定的字段照给，其余只填必填的。 */
    private Object row(Class<?> type, Map<String, Object> values) throws Exception {
        var constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object row = constructor.newInstance();
        Set<String> unknown = new TreeSet<>(values.keySet());
        for (Class<?> level = type; level != Object.class; level = level.getSuperclass()) {
            for (Field field : level.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                if (values.containsKey(field.getName())) {
                    field.set(row, values.get(field.getName()));
                    unknown.remove(field.getName());
                    continue;
                }
                Column column = field.getAnnotation(Column.class);
                boolean ownId = field.isAnnotationPresent(Id.class) && !field.isAnnotationPresent(GeneratedValue.class);
                boolean required = ownId || column != null && (!column.nullable() || column.unique());
                if (required && field.get(row) == null) field.set(row, synthetic(field, column));
            }
        }
        assertEquals(Set.of(), unknown, type.getSimpleName() + " 没有这些字段");
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> em.persist(row));
        } catch (RuntimeException e) {
            throw new AssertionError("放不进一行合成数据，请让 synthetic() 认识它的必填字段: " + type.getSimpleName(), e);
        }
        return row;
    }

    private Object synthetic(Field field, Column column) {
        Class<?> type = field.getType();
        long number = numbers.incrementAndGet();
        if (type == String.class) {
            String text = "s" + number;
            int length = column == null ? 255 : column.length();
            return text.length() <= length ? text : text.substring(text.length() - length);
        }
        if (type == Long.class) return number;
        if (type == Integer.class) return 1;
        if (type == Double.class) return 1d;
        if (type == Boolean.class) return false;
        if (type == BigDecimal.class) return BigDecimal.ONE;
        if (type == LocalDateTime.class) return LocalDateTime.now();
        if (type == LocalDate.class) return LocalDate.now();
        if (type == Instant.class) return Instant.now();
        if (type == byte[].class) return new byte[]{1};
        if (type.isEnum()) return type.getEnumConstants()[0];
        throw new AssertionError("synthetic() 不认识 " + field);
    }

    private Object id(Object row) { return em.getEntityManagerFactory().getPersistenceUnitUtil().getIdentifier(row); }

    private boolean exists(Object row) {
        return Boolean.TRUE.equals(new TransactionTemplate(transactions).execute(status -> em.find(row.getClass(), id(row)) != null));
    }

    private static Object number(String column, Set<String> texts, Long projectId) {
        return texts.contains(column) ? projectId.toString() : projectId;
    }

    private long count(String column, Object projectId) {
        int dot = column.indexOf('.');
        return em.createQuery("select count(e) from " + column.substring(0, dot) + " e where e." + column.substring(dot + 1) + " = :pid", Long.class)
                .setParameter("pid", projectId).getSingleResult();
    }
}
