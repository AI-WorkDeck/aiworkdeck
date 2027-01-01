// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.ExtractionCell;
import com.checkba.model.entity.ExtractionRun;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.ExtractionCellRepository;
import com.checkba.repository.ExtractionFileRepository;
import com.checkba.repository.ExtractionRunColumnRepository;
import com.checkba.repository.ExtractionRunRepository;
import com.checkba.repository.ExtractionRunUsageRepository;
import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.PluginDocRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginDocService;
import com.checkba.service.plugin.PluginHostFactory;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 服务端抽取运行（dev-board#2506），真建表 + 按脚本作答的假模型：每个窗口都读（不提前停）、后面的补充协议优先、
 * 只有读全了才算「未约定」、核验不过的答案保留并标出、停止/中断/继续、问题改了与文件改了的过期标记、
 * 每表一个运行与每人上限、记账 id 与结算汇总、超过门槛等宿主确认。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:extraction-run-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ExtractionRunServiceTest {

    static final String PLUGIN = "tabular-review";
    static final long PROJECT = 5L;
    static final long USER = 1L;

    @Autowired ExtractionRunRepository runs;
    @Autowired ExtractionFileRepository runFiles;
    @Autowired ExtractionCellRepository cells;
    @Autowired ExtractionRunUsageRepository usages;
    @Autowired ExtractionRunColumnRepository runColumns;
    @Autowired PluginDocRepository docs;
    @Autowired PluginDocEntryRepository entries;
    @Autowired UserRepository users;
    @Autowired TokenUsageRepository tokenUsages;
    @Autowired PlatformTransactionManager tx;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired com.checkba.repository.ProjectRepository projects;
    @Autowired jakarta.persistence.EntityManager em;

    final Map<Long, ProjectFile> files = new HashMap<>();
    final Map<Long, String> texts = new ConcurrentHashMap<>();
    final Map<Long, String> stamps = new ConcurrentHashMap<>();
    /** 不做云端识别的入口对这些文件抛的异常（加密、损坏）。 */
    final Map<Long, java.io.IOException> noOcrFailures = new ConcurrentHashMap<>();
    final AtomicLong usageIds = new AtomicLong();
    Script model;
    ExtractionRunService service;
    PluginDocService docService;
    TokenUsageService tokenUsageService;
    ExtractionCostService cost;
    ProjectFileRepository fileRepo;
    DocumentReadService reader;
    ChatModelFactory factory;
    PluginHostFactory hosts;
    /** 每次抽取正文前调用（参数是文件 id），测试用来卡住某一次读取。 */
    volatile java.util.function.Consumer<Long> readHook;

    private final java.util.concurrent.atomic.AtomicInteger ocrEntryReads = new java.util.concurrent.atomic.AtomicInteger();
    /** extract.estimate 的读取次数，按文件 id。 */
    private final Map<Long, Integer> noOcrReads = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        cells.deleteAll();
        runFiles.deleteAll();
        usages.deleteAll();
        runColumns.deleteAll();
        runs.deleteAll();
        entries.deleteAll();
        docs.deleteAll();
        tokenUsages.deleteAll();
        ProjectFileRepository repo = Mockito.mock(ProjectFileRepository.class);
        fileRepo = repo;
        when(repo.findAllById(any())).thenAnswer(inv -> {
            List<ProjectFile> out = new ArrayList<>();
            for (Object id : (Iterable<?>) inv.getArgument(0)) if (files.containsKey((Long) id)) out.add(files.get((Long) id));
            return out;
        });
        when(repo.findById(anyLong())).thenAnswer(inv -> java.util.Optional.ofNullable(files.get((Long) inv.getArgument(0))));
        ProjectFileTextExtractor extractor = Mockito.mock(ProjectFileTextExtractor.class);
        ocrEntryReads.set(0);
        noOcrReads.clear();
        when(extractor.extractTextWithoutOcr(any())).thenAnswer(inv -> {
            // 不做云端识别的入口：extract.estimate 只该走这里
            ProjectFile f = inv.getArgument(0);
            noOcrReads.merge(f.getId(), 1, Integer::sum);
            java.util.function.Consumer<Long> hook = readHook;
            if (hook != null) hook.accept(f.getId());
            java.io.IOException failure = noOcrFailures.get(f.getId());
            if (failure != null) throw failure;
            String t = texts.get(f.getId());
            if (t == null) throw new java.io.IOException("broken zip");
            return t;
        });
        when(extractor.extractText(any())).thenAnswer(inv -> {
            ocrEntryReads.incrementAndGet();
            ProjectFile f = inv.getArgument(0);
            java.util.function.Consumer<Long> hook = readHook;
            if (hook != null) hook.accept(f.getId());
            String t = texts.get(f.getId());
            if (t == null) throw new java.io.IOException("broken zip");
            return t;
        });
        reader = new DocumentReadService(extractor) {
            @Override
            public String stamp(ProjectFile file) {
                return stamps.get(file.getId());
            }
        };
        model = new Script();
        factory = Mockito.mock(ChatModelFactory.class);
        when(factory.getAuxChatModel(any(Duration.class))).thenReturn(model);
        when(factory.auxModelIdInEffect()).thenReturn("test/model");
        when(factory.modelIdOf(any())).thenReturn("test/model");
        when(factory.resolveProvider()).thenReturn(AiModelProperties.Provider.OPENROUTER);
        when(factory.platformContextBudget(any(), anyInt(), anyDouble())).thenAnswer(inv -> inv.getArgument(1));
        tokenUsageService = Mockito.mock(TokenUsageService.class);
        when(tokenUsageService.recordUsageReturningId(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            TokenUsage u = new TokenUsage();
            u.setProjectId(PROJECT);
            u.setUserId(USER);
            u.setModel("test/model");
            u.setPromptTokens(100);
            u.setCompletionTokens(20);
            u.setTotalTokens(120);
            u.setCost(new BigDecimal("0.001"));
            u.setCostSource("estimate");
            u.setCreatedAt(LocalDateTime.now());
            usageIds.incrementAndGet();
            return tokenUsages.save(u).getId();
        });
        hosts = Mockito.mock(PluginHostFactory.class);
        when(hosts.tryAcquireExtractionCall(anyString(), any())).thenReturn(0L);
        docService = new PluginDocService(docs, entries, users, tx);
        cost = new ExtractionCostService(tokenUsageService, tokenUsages, usages);
        service = newService(runs, cells, cost);
        docService.setDeletionListener(service);
    }

    private ExtractionRunService newService(ExtractionRunRepository runRepo, ExtractionCellRepository cellRepo,
                                            ExtractionCostService costService) {
        ExtractionRunService s = new ExtractionRunService(runRepo, runFiles, cellRepo, usages, runColumns, fileRepo, reader, factory,
                tokenUsageService, hosts, docService, costService, 2);
        s.windowTokens = 2_000;
        s.backoffMs = 1;
        return s;
    }

    @AfterEach
    void tearDown() {
        readHook = null;
        CountDownLatch g = model.gate;
        if (g != null) g.countDown();
        service.shutdown();
    }

    // ------------------------------------------------------------------ fixtures

    private ProjectFile file(long id, String name, String text) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setName(name);
        f.setProjectId(PROJECT);
        f.setIsFolder(false);
        f.setIsDeleted(false);
        f.setFileType(name.substring(name.lastIndexOf('.') + 1));
        files.put(id, f);
        if (text != null) texts.put(id, text);
        stamps.put(id, "1:" + id);
        return f;
    }

    private String table() {
        return (String) docService.create(PLUGIN, PROJECT, USER, "审阅表", "tabular-review.table").get("id");
    }

    private static Map<String, Object> col(String id, String type, String prompt) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", id);
        m.put("title", prompt);
        m.put("prompt", prompt);
        m.put("type", type);
        return m;
    }

    private Map<String, Object> body(String table, List<Long> fileIds, List<Map<String, Object>> cols) {
        Map<String, Object> b = new HashMap<>();
        b.put("tableId", table);
        b.put("files", fileIds.stream().map(String::valueOf).toList());
        b.put("columns", cols);
        b.put("language", "zh-CN");
        return b;
    }

    private String start(String table, List<Long> fileIds, List<Map<String, Object>> cols) {
        Map<String, Object> r = service.start(PLUGIN, PROJECT, USER, body(table, fileIds, cols));
        return (String) r.get("runId");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> awaitFinished(String runId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            Map<String, Object> run = (Map<String, Object>) service.status(PLUGIN, PROJECT, runId).get("run");
            String st = (String) run.get("status");
            if (!ExtractionRunService.ACTIVE.contains(st) || ExtractionRun.AWAITING_CONFIRMATION.equals(st)) return run;
            Thread.sleep(20);
        }
        throw new AssertionError("run did not finish: " + service.status(PLUGIN, PROJECT, runId));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> cellsOf(String table) {
        Map<String, Map<String, Object>> out = new HashMap<>();
        for (Map<String, Object> c : (List<Map<String, Object>>) service.results(PLUGIN, PROJECT, table, 0L, null).get("cells")) {
            out.put(c.get("fileId") + ":" + c.get("columnId"), c);
        }
        return out;
    }

    /** 中文长文：每段一句，标号递增，足够切出多个窗口。 */
    private static String filler(int paragraphs, String tag) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= paragraphs; i++) {
            sb.append("第").append(i).append("条 ").append(tag).append("的一般约定，双方应当诚实守信地履行本合同第").append(i)
                    .append("项义务，并按约定的时间和方式交付相关材料。\n");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("核对文件范围后还原调用方的可读范围（dev-board#2588）")
    void theCallersReadableProjectsSurviveTheScopeCheck() {
        java.util.function.LongPredicate readable = id -> id == PROJECT;
        com.checkba.service.ai.context.ProjectContextHolder.setReadableProjects(readable);
        try {
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "projectFilesInScope", PROJECT, USER, List.of());
            org.junit.jupiter.api.Assertions.assertSame(readable, com.checkba.service.ai.context.ProjectContextHolder.getReadableProjects());
        } finally {
            com.checkba.service.ai.context.ProjectContextHolder.clear();
        }
    }

    @Test
    @DisplayName("长合同每个窗口都问到（不提前停、没有段数上限）：末尾的控制权变更条款被找到")
    @SuppressWarnings("unchecked")
    void everyWindowIsRead() throws Exception {
        String clause = "若乙方的实际控制人发生变更，甲方有权书面通知解除本合同。";
        file(1, "长合同.docx", filler(400, "供货") + clause + "\n");
        model.rule = req -> req.answer("coc", req.text.contains(clause), "{\"bool\":true}", clause, "控制权变化时甲方可解除");
        String table = table();
        String runId = start(table, List.of(1L), List.of(col("coc", "yesno", "控制权变更时对方能否解除合同？")));
        Map<String, Object> run = awaitFinished(runId);
        assertEquals("done", run.get("status"));
        int windows = (int) runFiles.findByRunIdOrderByIdAsc(runId).get(0).getWindowsTotal();
        assertTrue(windows >= 5, "expected several windows, got " + windows);
        assertEquals(windows, model.windowsSeen.stream().filter(w -> w.startsWith("长合同.docx#")).distinct().count());
        Map<String, Object> cell = cellsOf(table).get("1:coc");
        assertEquals("clause", cell.get("basis"));
        assertEquals(true, cell.get("verified"));
        Map<String, Object> value = (Map<String, Object>) cell.get("value");
        assertEquals(true, value.get("bool"));
        assertEquals("是", value.get("text"));
        List<Map<String, Object>> quotes = (List<Map<String, Object>>) cell.get("quotes");
        assertEquals(clause, quotes.get(0).get("text"));
        Map<String, Object> loc = (Map<String, Object>) quotes.get(0).get("locator");
        assertEquals("docx", loc.get("type"));
        assertEquals(1, loc.get("occurrence"));
        assertEquals(windows, quotes.get(0).get("window"));
        // 记账：每次调用一条 token_usage，挂到运行上；BYOK 估算已结算
        assertEquals(usageIds.get(), usages.findByRunId(runId).size());
        Map<String, Object> cost = (Map<String, Object>) run.get("cost");
        assertEquals(true, cost.get("settled"));
        assertEquals(usageIds.get() * 0.1, ((Number) cost.get("settledCents")).doubleValue(), 1e-6);
        assertEquals("byok", cost.get("channel"));
    }

    @Test
    @DisplayName("补充协议在后面改了期限：合并时后文优先，标 amended；原条款与补充条款都可引")
    @SuppressWarnings("unchecked")
    void laterAmendmentWins() throws Exception {
        String original = "本合同有效期为一年，自双方签字之日起计算。";
        String amended = "补充协议第一条：双方同意将本合同有效期变更为三年。";
        file(2, "租赁合同.docx", original + "\n" + filler(300, "租赁") + "补充协议\n" + amended + "\n");
        model.rule = req -> {
            if (req.text.contains(amended)) return req.answer("term", true, "{\"text\":\"三年\"}", amended, "补充协议改为三年");
            return req.answer("term", req.text.contains(original), "{\"text\":\"一年\"}", original, "正文约定一年");
        };
        String table = table();
        String runId = start(table, List.of(2L), List.of(col("term", "text", "合同期限是多久？")));
        assertEquals("done", awaitFinished(runId).get("status"));
        Map<String, Object> cell = cellsOf(table).get("2:term");
        assertEquals("三年", ((Map<String, Object>) cell.get("value")).get("text"));
        assertEquals("amended", ((Map<String, Object>) cell.get("conflict")).get("kind"));
        assertEquals(1, model.reconcileCalls.get());
        List<Map<String, Object>> quotes = (List<Map<String, Object>>) cell.get("quotes");
        assertTrue(quotes.stream().anyMatch(q -> amended.equals(q.get("text"))));
        // film #13：struck「原条款」不能是答案引文本身（以前 conflict.quotes 就是 quotes 的拷贝）
        List<Map<String, Object>> old = (List<Map<String, Object>>) ((Map<String, Object>) cell.get("conflict")).get("quotes");
        assertTrue(old.stream().noneMatch(q -> amended.equals(q.get("text"))), "superseded quote duplicates the amendment: " + old);
    }

    @Test
    @DisplayName("film #5：运行读文件时在发起人的作用域里（扫描件识别按发起人的设置）；没调用 AI 的重读不把表的花费合计清零")
    @SuppressWarnings("unchecked")
    void readsAsPayerAndKeepsTableCost() throws Exception {
        List<Long> seen = Collections.synchronizedList(new ArrayList<>());
        readHook = id -> seen.add(com.checkba.service.ai.PlatformAiUserScope.current());
        file(41, "合同.docx", "本合同适用新加坡法律。\n");
        file(42, "扫描件.pdf", null);
        model.rule = req -> req.answer("law", true, "{\"text\":\"新加坡法律\"}", "本合同适用新加坡法律。", "第一条");
        String table = table();
        Map<String, Object> first = awaitFinished(start(table, List.of(41L, 42L), List.of(col("law", "text", "适用法律？"))));
        assertFalse(seen.isEmpty());
        assertTrue(seen.stream().allMatch(u -> u != null && u == USER), "reads must run as the payer: " + seen);
        double firstCost = ((Number) ((Map<String, Object>) first.get("cost")).get("settledCents")).doubleValue();
        assertTrue(firstCost > 0);
        // 只重读那份打不开的：没有调用 AI，这次运行花费 0，表的合计仍是上一次的
        Map<String, Object> again = awaitFinished(start(table, List.of(42L), List.of(col("law", "text", "适用法律？"))));
        assertEquals(0, ((Number) ((Map<String, Object>) again.get("counts")).get("calls")).intValue());
        Map<String, Object> total = (Map<String, Object>) again.get("tableCost");
        assertNotNull(total, "extract.status must report the table total");
        assertEquals(firstCost, ((Number) total.get("cents")).doubleValue(), 1e-6);
        assertEquals(2, total.get("runs"));
    }

    @Test
    @DisplayName("film #20：模型给了 found:true 和标题值，理由却说「按未约定处理」：格子是 silent，没有标题值")
    @SuppressWarnings("unchecked")
    void notStatedConclusionIsSilent() throws Exception {
        String line = "本证书有效期至2027年12月31日。";
        file(40, "质量管理体系认证证书.pdf", "质量管理体系认证证书\n" + line + "\n");
        model.rule = req -> req.answer("term", true, "{\"text\":\"有效期至2027年12月31日\"}", line,
                "这是认证证书的有效期，不是合同期限，故按未约定处理");
        String table = table();
        String runId = start(table, List.of(40L), List.of(col("term", "text", "合同期限")));
        assertEquals("done", awaitFinished(runId).get("status"));
        Map<String, Object> cell = cellsOf(table).get("40:term");
        assertEquals("silent", cell.get("basis"));
        assertNull(((Map<String, Object>) cell.get("value")).get("text"));
    }

    @Test
    @DisplayName("没有条款：读全了是 silent（不写任何默认法律）；没读全是 not_read；核验不过的答案保留但标 verified=false")
    @SuppressWarnings("unchecked")
    void silentOnlyWhenFullyRead() throws Exception {
        file(3, "短合同.docx", filler(20, "采购"));
        file(4, "超长合同.docx", filler(200, "采购"));
        file(5, "编引文.docx", filler(10, "销售"));
        service.maxFileChars = 3_000;
        model.rule = req -> {
            if (req.file.equals("编引文.docx")) {
                return req.answer("law", true, "{\"text\":\"中华人民共和国法律\"}", "本合同适用中华人民共和国法律。", "按惯例");
            }
            return req.answer("law", false, "{}", null, null);
        };
        String table = table();
        String runId = start(table, List.of(3L, 4L, 5L), List.of(col("law", "text", "适用法律是什么？")));
        Map<String, Object> run = awaitFinished(runId);
        assertEquals("partial", run.get("status"), "a partially read file makes the run partial");
        Map<String, Map<String, Object>> c = cellsOf(table);
        assertEquals("silent", c.get("3:law").get("basis"));
        assertNull(((Map<String, Object>) c.get("3:law").get("value")).get("text"));
        assertEquals("not_read", c.get("4:law").get("basis"));
        assertEquals("too_large", ((Map<String, Object>) c.get("4:law").get("failure")).get("class"));
        Map<String, Object> made = c.get("5:law");
        assertEquals("clause", made.get("basis"));
        assertEquals(false, made.get("verified"));
        assertEquals("中华人民共和国法律", ((Map<String, Object>) made.get("value")).get("text"));
        Map<String, Object> f4 = ((List<Map<String, Object>>) service.status(PLUGIN, PROJECT, runId).get("files")).stream()
                .filter(f -> "4".equals(f.get("fileId"))).findFirst().orElseThrow();
        assertEquals(false, f4.get("fullyRead"));
        assertEquals(3_000L, ((Number) f4.get("charsRead")).longValue());
    }

    @Test
    @DisplayName("打不开的文件：格子 not_read + 失败分类，不当作「未约定」")
    @SuppressWarnings("unchecked")
    void unreadableFile() throws Exception {
        file(6, "损坏.docx", null);
        file(7, "正常.docx", "本合同适用新加坡法律。\n");
        model.rule = req -> req.answer("law", req.text.contains("新加坡"), "{\"text\":\"新加坡法律\"}", "本合同适用新加坡法律。", "第一条");
        String table = table();
        String runId = start(table, List.of(6L, 7L), List.of(col("law", "text", "适用法律？")));
        assertEquals("partial", awaitFinished(runId).get("status"));
        Map<String, Object> bad = cellsOf(table).get("6:law");
        assertEquals("not_read", bad.get("basis"));
        assertEquals("corrupt", ((Map<String, Object>) bad.get("failure")).get("class"));
        assertEquals("clause", cellsOf(table).get("7:law").get("basis"));
    }

    @Test
    @DisplayName("每张表同时只有一个运行（第二次拿到同一个 runId）；停止后没完成的格子记未读；继续把剩下的跑完")
    @SuppressWarnings("unchecked")
    void oneRunPerTableCancelResume() throws Exception {
        for (long i = 10; i < 16; i++) file(i, "合同" + i + ".docx", "第一条 本合同适用香港法律。\n");
        model.gate = new CountDownLatch(1);
        model.rule = req -> req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        String table = table();
        List<Long> ids = List.of(10L, 11L, 12L, 13L, 14L, 15L);
        List<Map<String, Object>> cols = List.of(col("law", "text", "适用法律？"));
        String runId = start(table, ids, cols);
        Map<String, Object> again = service.start(PLUGIN, PROJECT, USER, body(table, ids, cols));
        assertEquals(runId, again.get("runId"));
        assertEquals(true, again.get("inProgress"));
        Thread.sleep(200);
        service.cancel(PLUGIN, PROJECT, runId);
        model.gate.countDown();
        Map<String, Object> run = (Map<String, Object>) service.status(PLUGIN, PROJECT, runId).get("run");
        assertEquals("cancelled", run.get("status"));
        Map<String, Map<String, Object>> c = cellsOf(table);
        long notRead = c.values().stream().filter(x -> "not_read".equals(x.get("basis"))).count();
        assertTrue(notRead >= 3, "unfinished cells become not_read, got " + c);
        assertTrue(c.values().stream().allMatch(x -> "done".equals(x.get("status"))));

        Thread.sleep(300); // 在途调用收尾
        service.resume(PLUGIN, PROJECT, USER, runId);
        assertEquals("done", awaitFinished(runId).get("status"));
        assertTrue(cellsOf(table).values().stream().allMatch(x -> "clause".equals(x.get("basis"))));
    }

    @Test
    @DisplayName("后端重启：进行中的运行记 interrupted（不是 failed），不自动继续；继续后跑完")
    void interruptedAfterRestart() throws Exception {
        file(20, "a.docx", "本合同适用英国法律。\n");
        String table = table();
        ExtractionRun r = new ExtractionRun();
        r.setId("01INTERRUPTEDRUN000000000A");
        r.setPluginId(PLUGIN);
        r.setProjectId(PROJECT);
        r.setTableRef(table);
        r.setUserId(USER);
        r.setLanguage("zh-CN");
        r.setStatus(ExtractionRun.RUNNING);
        r.setFilesTotal(1);
        r.setCellsTotal(1);
        r.setCreatedAt(LocalDateTime.now());
        r.setColumnsJson("law");
        runs.save(r);
        com.checkba.model.entity.ExtractionRunColumn rc = new com.checkba.model.entity.ExtractionRunColumn();
        rc.setRunId(r.getId());
        rc.setColumnId("law");
        rc.setPosition(0);
        rc.setSpecJson("{\"id\":\"law\",\"title\":\"适用法律\",\"prompt\":\"适用法律？\",\"type\":\"text\",\"choices\":[],\"guidance\":\"\"}");
        runColumns.save(rc);
        com.checkba.model.entity.ExtractionFile ef = new com.checkba.model.entity.ExtractionFile();
        ef.setRunId(r.getId());
        ef.setFileId(20L);
        ef.setColumnIds("law");
        ef.setStatus("running");
        runFiles.save(ef);
        service.recoverInterrupted();
        assertEquals(ExtractionRun.INTERRUPTED, runs.findById(r.getId()).orElseThrow().getStatus());
        model.rule = req -> req.answer("law", true, "{\"text\":\"英国法律\"}", "本合同适用英国法律。", "第一条");
        assertEquals(0, model.calls.get(), "an interrupted run must not continue by itself");
        service.resume(PLUGIN, PROJECT, USER, r.getId());
        assertEquals("done", awaitFinished(r.getId()).get("status"));
        assertEquals("clause", cellsOf(table).get("20:law").get("basis"));
        assertEquals("test/model", runs.findById(r.getId()).orElseThrow().getModelId(), "a resumed run names the model it now sends to");
    }

    @Test
    @DisplayName("改了问题只重跑一部分：不在范围里的旧答案标 stale_prompt 但不清空；文件改了标 stale_file")
    @SuppressWarnings("unchecked")
    void staleMarks() throws Exception {
        file(30, "a.docx", "本合同适用法国法律。\n");
        file(31, "b.docx", "本合同适用德国法律。\n");
        model.rule = req -> {
            String q = req.text.contains("法国") ? "本合同适用法国法律。" : "本合同适用德国法律。";
            return req.answer("law", true, "{\"text\":\"" + q.substring(5, 7) + "法律\"}", q, "第一条");
        };
        String table = table();
        awaitFinished(start(table, List.of(30L, 31L), List.of(col("law", "text", "适用法律？"))));
        String hash1 = (String) cellsOf(table).get("31:law").get("promptHash");
        // 只对 30 号用新问法重跑
        awaitFinished(start(table, List.of(30L), List.of(col("law", "text", "合同约定适用哪国法律？"))));
        Map<String, Map<String, Object>> c = cellsOf(table);
        assertEquals("stale_prompt", c.get("31:law").get("status"));
        assertEquals("德国法律", ((Map<String, Object>) c.get("31:law").get("value")).get("text"));
        assertEquals(hash1, c.get("31:law").get("promptHash"));
        assertFalse(hash1.equals(c.get("30:law").get("promptHash")));
        assertEquals("done", c.get("30:law").get("status"));
        stamps.put(30L, "2:changed");
        assertEquals("stale_file", cellsOf(table).get("30:law").get("status"));
    }

    @Test
    @DisplayName("skip 里的格子不问、不收费；每人同时最多 2 个运行")
    void skipAndPerUserLimit() throws Exception {
        file(40, "a.docx", "本合同适用日本法律。争议提交东京地方法院。\n");
        model.rule = req -> {
            StringBuilder sb = new StringBuilder("{\"answers\":[");
            boolean first = true;
            for (String id : req.ids) {
                if (!first) sb.append(',');
                first = false;
                sb.append(Script.one(id, true, "{\"text\":\"日本法律\"}", "本合同适用日本法律。", "第一条"));
            }
            return sb.append("]}").toString();
        };
        String table = table();
        Map<String, Object> b = body(table, List.of(40L), List.of(col("law", "text", "适用法律？"), col("forum", "text", "争议解决？")));
        b.put("skip", List.of(List.of("40", "forum")));
        String runId = (String) service.start(PLUGIN, PROJECT, USER, b).get("runId");
        awaitFinished(runId);
        assertTrue(model.questionsAsked.stream().noneMatch(q -> q.contains("forum")));
        assertNull(cellsOf(table).get("40:forum"));

        model.gate = new CountDownLatch(1);
        String t1 = table(), t2 = table(), t3 = table();
        start(t1, List.of(40L), List.of(col("law", "text", "适用法律？")));
        start(t2, List.of(40L), List.of(col("law", "text", "适用法律？")));
        PluginBridgeException e = assertThrows(PluginBridgeException.class,
                () -> start(t3, List.of(40L), List.of(col("law", "text", "适用法律？"))));
        assertEquals("quota_exceeded", e.code());
        model.gate.countDown();
    }

    @Test
    @DisplayName("预估调用超过门槛：等宿主确认，确认前不调模型；确认后跑完")
    @SuppressWarnings("unchecked")
    void confirmationThreshold() throws Exception {
        file(50, "a.docx", filler(300, "代工"));
        service.confirmThreshold = 2;
        model.rule = req -> req.answer("x", false, "{}", null, null);
        String table = table();
        String runId = start(table, List.of(50L), List.of(col("x", "yesno", "有没有排他条款？")));
        Map<String, Object> run = awaitFinished(runId);
        assertEquals("awaiting_confirmation", run.get("status"));
        assertEquals(true, run.get("needsConfirmation"));
        assertTrue(((Number) ((Map<String, Object>) run.get("estimate")).get("calls")).intValue() > 2);
        assertEquals(0, model.calls.get());
        assertEquals("permission_denied", assertThrows(PluginBridgeException.class,
                () -> service.confirm(PLUGIN, PROJECT, 99L, runId)).code());
        service.confirm(PLUGIN, PROJECT, USER, runId);
        assertEquals("done", awaitFinished(runId).get("status"));
        assertEquals("silent", cellsOf(table).get("50:x").get("basis"));
    }

    @Test
    @DisplayName("film round 2 #5 extract.estimate：开跑前给出与开跑后相同的预估，不建运行、不调模型、不走云端识别；闸门同 start")
    @SuppressWarnings("unchecked")
    void estimateBeforeStart() throws Exception {
        file(70, "a.docx", filler(300, "采购"));
        file(71, "b.docx", "第一条 本合同有效期三年。");
        file(72, "坏.docx", null);
        model.rule = req -> req.answer("x", false, "{}", null, null);
        String table = table();
        List<Map<String, Object>> cols = List.of(col("x", "text", "合同期限"), col("y", "text", "适用法律"));
        Map<String, Object> b = body(table, List.of(70L, 71L, 72L), cols);
        b.remove("files");
        b.put("fileIds", List.of(70L, 71L, 72L));
        b.remove("tableId"); // 第一次运行前可以没有表
        Map<String, Object> est = service.estimate(PLUGIN, PROJECT, USER, b);
        assertTrue(runs.findAll().isEmpty(), "estimate creates no run");
        assertEquals(0, model.calls.get());
        assertEquals(0, ocrEntryReads.get(), "estimate never takes the OCR-capable read path");
        assertEquals(true, est.get("approximate"));
        assertEquals(1, est.get("unread"));
        assertEquals("USD", est.get("currency"));
        assertTrue(((Number) est.get("calls")).longValue() > 2, "long file needs several windows: " + est);
        assertEquals(false, est.get("needsConfirmation"));

        String runId = start(table, List.of(70L, 71L, 72L), cols);
        Map<String, Object> run = awaitFinished(runId);
        Map<String, Object> runEst = (Map<String, Object>) run.get("estimate");
        assertEquals(((Number) runEst.get("calls")).longValue(), ((Number) est.get("calls")).longValue());
        assertEquals(String.valueOf(runEst.get("cents")), String.valueOf(est.get("cents")));

        service.confirmThreshold = 2;
        assertEquals(true, service.estimate(PLUGIN, PROJECT, USER, b).get("needsConfirmation"));
        // 闸门：文件不在本项目、表不属于本插件
        file(73, "x.docx", "正文").setProjectId(99L);
        Map<String, Object> bad = new HashMap<>(b);
        bad.put("fileIds", List.of(70L, 73L));
        assertEquals("invalid_params", assertThrows(PluginBridgeException.class, () -> service.estimate(PLUGIN, PROJECT, USER, bad)).code());
        Map<String, Object> other = new HashMap<>(b);
        other.put("tableId", table);
        assertEquals("not_found", assertThrows(PluginBridgeException.class, () -> service.estimate("other-plugin", PROJECT, USER, other)).code());
    }

    @Test
    @DisplayName("dev-board#2837：实际模型的 id 与价格按付费人的身份取（多租户平台目录按身份读），运行与 token_usage 都记它；价未知时 cents 为 null")
    @SuppressWarnings("unchecked")
    void modelIdAndPriceAreReadAsThePayer() throws Exception {
        when(factory.auxModelIdInEffect()).thenAnswer(inv ->
                Long.valueOf(USER).equals(com.checkba.service.ai.PlatformAiUserScope.current()) ? "qwen3.8-max" : "no-identity");
        // the id belongs to the model object: it says who the model was built for
        java.util.concurrent.atomic.AtomicReference<Long> builtFor = new java.util.concurrent.atomic.AtomicReference<>();
        when(factory.getAuxChatModel(any(Duration.class))).thenAnswer(inv -> {
            builtFor.set(com.checkba.service.ai.PlatformAiUserScope.current());
            return model;
        });
        when(factory.modelIdOf(model)).thenAnswer(inv -> Long.valueOf(USER).equals(builtFor.get()) ? "qwen3.8-max" : "no-identity");
        List<String> priced = java.util.Collections.synchronizedList(new ArrayList<>());
        service.shutdown();
        service = newService(runs, cells, new ExtractionCostService(tokenUsageService, tokenUsages, usages) {
            @Override
            public BigDecimal estimateCents(String modelId, long in, long out, int typical, Rate rate) {
                priced.add(modelId + "@" + com.checkba.service.ai.PlatformAiUserScope.current());
                return null;
            }
        });
        file(90, "a.docx", "第一条 本合同有效期三年。");
        model.rule = req -> req.answer("x", false, "{}", null, null);
        String table = table();
        List<Map<String, Object>> cols = List.of(col("x", "text", "合同期限"));
        Map<String, Object> b = new HashMap<>();
        b.put("fileIds", List.of(90L));
        b.put("columns", cols);
        Map<String, Object> est = service.estimate(PLUGIN, PROJECT, USER, b);
        assertTrue(est.containsKey("cents"));
        assertEquals(null, est.get("cents"));

        String runId = start(table, List.of(90L), cols);
        Map<String, Object> run = awaitFinished(runId);
        assertEquals(null, ((Map<String, Object>) run.get("estimate")).get("cents"));
        assertEquals(java.util.Set.of("qwen3.8-max@" + USER), java.util.Set.copyOf(priced));
        assertEquals("qwen3.8-max", runs.findById(runId).orElseThrow().getModelId());
        Mockito.verify(tokenUsageService, Mockito.atLeastOnce())
                .recordUsageReturningId(any(), any(), Mockito.eq("qwen3.8-max"), any(), any());
        Mockito.verify(tokenUsageService, Mockito.never())
                .recordUsageReturningId(any(), any(), Mockito.eq("no-identity"), any(), any());
    }

    @Test
    @DisplayName("PR #2416 复核 #4：预估打不开的加密文件按文件指纹记住，再估不重读；文件变了再读")
    void estimateRemembersUnreadableFilesByStamp() {
        file(80, "加密.docx", null);
        noOcrFailures.put(80L, new java.io.IOException("EncryptedDocumentException: password required"));
        file(81, "好.docx", "第一条 本合同有效期三年。");
        Map<String, Object> b = new HashMap<>();
        b.put("fileIds", List.of(80L, 81L));
        b.put("columns", List.of(col("x", "text", "合同期限")));
        assertEquals(1, service.estimate(PLUGIN, PROJECT, USER, b).get("unread"));
        assertEquals(1, service.estimate(PLUGIN, PROJECT, USER, b).get("unread"));
        assertEquals(1, noOcrReads.get(80L), "an encrypted file is parsed once per stamp");
        assertEquals(1, noOcrReads.get(81L));
        stamps.put(80L, "2:80");
        noOcrFailures.remove(80L);
        texts.put(80L, "修好了");
        assertEquals(0, service.estimate(PLUGIN, PROJECT, USER, b).get("unread"));
        assertEquals(2, noOcrReads.get(80L));
    }

    @Test
    @DisplayName("PR #2416 第二轮复核 #4：只记住永久读不了的；扫描件识别过（识别文字进了抽取器缓存、指纹不变）下一次预估算可读，损坏的每次重试")
    void estimateRetriesScansAndCorruptFiles() {
        file(86, "扫描件.pdf", null); // 不识别的入口抛一句话的 IOException：没有文字层
        file(87, "损坏.docx", null);
        noOcrFailures.put(87L, new java.io.IOException("zip", new java.util.zip.ZipException("invalid END header")));
        Map<String, Object> b = new HashMap<>();
        b.put("fileIds", List.of(86L, 87L));
        b.put("columns", List.of(col("x", "text", "合同期限")));
        assertEquals(2, service.estimate(PLUGIN, PROJECT, USER, b).get("unread"));
        // 用户打开扫描件识别了：抽取器缓存里有了识别文字，不识别的入口直接读到；文件指纹不变
        texts.put(86L, "第一条 本合同有效期三年。");
        assertEquals(1, service.estimate(PLUGIN, PROJECT, USER, b).get("unread"), "a scan recognised after an estimate is readable next time");
        assertEquals(2, noOcrReads.get(86L));
        assertEquals(2, noOcrReads.get(87L), "a corrupt file is retried, as a run retries it");
        noOcrFailures.remove(87L);
        texts.put(87L, "第一条 本合同适用中国法律。");
        assertEquals(0, service.estimate(PLUGIN, PROJECT, USER, b).get("unread"));
    }

    @Test
    @DisplayName("PR #2416 复核 #4：同一插件同一用户同时只有一次预估在算，第二次回 quota_exceeded；别的用户不受影响，算完再估照常")
    void oneEstimateInFlightPerPluginAndUser() throws Exception {
        file(82, "a.docx", "第一条 本合同有效期三年。");
        file(83, "b.docx", "第一条 本合同适用中国法律。");
        CountDownLatch inRead = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        readHook = id -> {
            if (id == 82L) {
                inRead.countDown();
                try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        };
        Map<String, Object> slow = new HashMap<>();
        slow.put("fileIds", List.of(82L));
        slow.put("columns", List.of(col("x", "text", "合同期限")));
        Map<String, Object> fast = new HashMap<>(slow);
        fast.put("fileIds", List.of(83L));
        java.util.concurrent.CompletableFuture<Map<String, Object>> first =
                java.util.concurrent.CompletableFuture.supplyAsync(() -> service.estimate(PLUGIN, PROJECT, USER, slow));
        assertTrue(inRead.await(10, TimeUnit.SECONDS));
        try {
            assertEquals("quota_exceeded", assertThrows(PluginBridgeException.class, () -> service.estimate(PLUGIN, PROJECT, USER, fast)).code());
            assertEquals(0, service.estimate(PLUGIN, PROJECT, USER + 1, fast).get("unread"), "another user is not blocked");
        } finally {
            release.countDown();
        }
        assertEquals(0, first.get(10, TimeUnit.SECONDS).get("unread"));
        readHook = null;
        assertEquals(0, service.estimate(PLUGIN, PROJECT, USER, fast).get("unread"), "free again once the first finished");
        // 出错的预估也要放开
        Map<String, Object> bad = new HashMap<>(fast);
        bad.put("fileIds", List.of(9999L));
        assertThrows(PluginBridgeException.class, () -> service.estimate(PLUGIN, PROJECT, USER, bad));
        assertEquals(0, service.estimate(PLUGIN, PROJECT, USER, fast).get("unread"));
    }

    @Test
    @DisplayName("文件 id 必须属于本项目、没删、不是文件夹；表必须属于本插件本项目")
    void scopeChecks() {
        file(60, "a.docx", "正文");
        ProjectFile other = file(61, "b.docx", "正文");
        other.setProjectId(99L);
        ProjectFile folder = file(62, "目录", null);
        folder.setIsFolder(true);
        ProjectFile gone = file(63, "c.docx", "正文");
        gone.setIsDeleted(true);
        String table = table();
        List<Map<String, Object>> cols = List.of(col("x", "text", "问题"));
        for (long bad : List.of(61L, 62L, 63L, 64L)) {
            assertEquals("invalid_params", assertThrows(PluginBridgeException.class,
                    () -> start(table, List.of(60L, bad), cols)).code());
        }
        assertEquals("not_found", assertThrows(PluginBridgeException.class,
                () -> service.start("other-plugin", PROJECT, USER, body(table, List.of(60L), cols))).code());
        Map<String, Object> b = body(table, List.of(60L), cols);
        b.put("language", "xx-XX");
        assertEquals("invalid_params", assertThrows(PluginBridgeException.class, () -> service.start(PLUGIN, PROJECT, USER, b)).code());
        assertTrue(runs.findAll().isEmpty());
    }

    @Test
    @DisplayName("passage：从核验用的同一份正文里取引文前后文；删表连同结果一起删，运行只留下花费")
    @SuppressWarnings("unchecked")
    void passageAndCascade() throws Exception {
        String clause = "第九条 本合同适用新加坡法律。";
        file(70, "a.docx", "前面的条款内容。\n" + clause + "\n后面的条款内容。");
        model.rule = req -> req.answer("law", true, "{\"text\":\"新加坡法律\"}", "本合同适用新加坡法律。", "第九条");
        String table = table();
        String runId = start(table, List.of(70L), List.of(col("law", "text", "适用法律？")));
        awaitFinished(runId);
        Map<String, Object> p = service.passage(PLUGIN, PROJECT, Map.of("tableId", table, "fileId", "70",
                "quote", "本合同适用新加坡法律。", "before", 8, "after", 4));
        assertEquals("本合同适用新加坡法律。", p.get("match"));
        assertTrue(((String) p.get("before")).endsWith("第九条 "));
        assertEquals("\n后面的", p.get("after"));
        docService.delete(PLUGIN, PROJECT, table);
        assertEquals(0, cells.count());
        assertEquals(0, runFiles.count());
        assertEquals(0, runColumns.count());
        ExtractionRun left = runs.findById(runId).orElseThrow();
        assertEquals("done null null null", left.getStatus() + " " + left.getTableInstructions() + " " + left.getColumnsJson() + " " + left.getScopeJson());
        assertEquals(1, usages.findByRunId(runId).size());
    }

    @Test
    @DisplayName("结算：平台对账只给部分行写了 cost 时显示结算中；运行结束 30 分钟后按已对上的合计")
    void settlementWithReconcileGaps() {
        List<Long> ids = new ArrayList<>();
        for (BigDecimal c : new BigDecimal[]{new BigDecimal("0.002"), null, new BigDecimal("0.003")}) {
            TokenUsage u = new TokenUsage();
            u.setProjectId(PROJECT);
            u.setUserId(USER);
            u.setModel("m");
            u.setPromptTokens(1);
            u.setCompletionTokens(1);
            u.setTotalTokens(2);
            u.setCost(c);
            u.setCostSource("platform");
            u.setCreatedAt(LocalDateTime.now());
            ids.add(tokenUsages.save(u).getId());
        }
        for (Long id : ids) {
            com.checkba.model.entity.ExtractionRunUsage link = new com.checkba.model.entity.ExtractionRunUsage();
            link.setRunId("RUNX");
            link.setTokenUsageId(id);
            usages.save(link);
        }
        ExtractionCostService.Rate rate = new ExtractionCostService.Rate("platform", "CNY", 7.0);
        assertNull(cost.settledCents("RUNX", rate, LocalDateTime.now()));
        assertNull(cost.settledCents("RUNX", rate, null));
        assertEquals(0, new BigDecimal("3.5").compareTo(cost.settledCents("RUNX", rate, LocalDateTime.now().minusMinutes(31))));
    }

    // ------------------------------------------------------------------ review fixes (PR #2405)

    private ExtractionCell storedCell(String table, long fileId, String columnId, long seq, String stamp) {
        ExtractionCell c = new ExtractionCell();
        c.setPluginId(PLUGIN);
        c.setProjectId(PROJECT);
        c.setTableRef(table);
        c.setFileId(fileId);
        c.setColumnId(columnId);
        c.setSeq(seq);
        c.setStatus(ExtractionCell.DONE);
        c.setBasis("silent");
        c.setValueJson("{\"type\":\"text\"}");
        c.setQuotesJson("[]");
        c.setFileStamp(stamp);
        c.setUpdatedAt(LocalDateTime.now());
        return cells.save(c);
    }

    @Test
    @DisplayName("启动失败（取不到模型）不留下卡住的 queued 运行：同一张表随后能正常开跑")
    void failedStartLeavesNoStuckRun() throws Exception {
        file(90, "a.docx", "本合同适用香港法律。\n");
        String table = table();
        List<Map<String, Object>> cols = List.of(col("law", "text", "适用法律？"));
        Mockito.doThrow(new IllegalStateException("/Users/someone/.awd/keys: no key")).when(factory).getAuxChatModel(any(Duration.class));
        PluginBridgeException e = assertThrows(PluginBridgeException.class, () -> start(table, List.of(90L), cols));
        assertEquals("ai_unavailable", e.code());
        assertTrue(runs.findAll().stream().noneMatch(ExtractionRun::isActive), "no run may stay active after a failed start");
        assertFalse(e.getMessage().contains("/Users/"), "provider/local detail must not reach the plugin: " + e.getMessage());
        Mockito.doReturn(model).when(factory).getAuxChatModel(any(Duration.class));
        model.rule = req -> req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        Map<String, Object> r = service.start(PLUGIN, PROJECT, USER, body(table, List.of(90L), cols));
        assertNull(r.get("inProgress"));
        assertEquals("done", awaitFinished((String) r.get("runId")).get("status"));
    }

    @Test
    @DisplayName("增量轮询：两次查询之间落库的格子不会因 maxSeq 跳过")
    @SuppressWarnings("unchecked")
    void deltaPollingDoesNotSkipCellsCommittedMidRead() {
        file(91, "a.docx", "正文");
        file(92, "b.docx", "正文");
        String table = table();
        storedCell(table, 91, "a", 1, "1:91");
        storedCell(table, 91, "b", 2, "1:91");
        ExtractionCellRepository hooked = Mockito.mock(ExtractionCellRepository.class, org.mockito.AdditionalAnswers.delegatesTo(cells));
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean(true);
        Mockito.doAnswer(inv -> {
            List<ExtractionCell> page = cells.since(inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                    (long) inv.getArgument(3), inv.getArgument(4));
            // 另一个线程恰好在这时写下一格
            if (once.getAndSet(false)) storedCell(table, 92, "late", 3, "1:92");
            return page;
        }).when(hooked).since(anyString(), anyLong(), anyString(), anyLong(), any());
        ExtractionRunService svc = newService(runs, hooked, cost);
        try {
            java.util.Set<String> seen = new java.util.HashSet<>();
            Map<String, Object> r1 = svc.results(PLUGIN, PROJECT, table, 0L, null);
            for (Map<String, Object> c : (List<Map<String, Object>>) r1.get("cells")) seen.add(c.get("fileId") + ":" + c.get("columnId"));
            long since = ((Number) r1.get("maxSeq")).longValue();
            Map<String, Object> r2 = svc.results(PLUGIN, PROJECT, table, since, null);
            for (Map<String, Object> c : (List<Map<String, Object>>) r2.get("cells")) seen.add(c.get("fileId") + ":" + c.get("columnId"));
            assertTrue(seen.contains("92:late"), "the cell written between the two queries was skipped: " + seen + " r1=" + r1 + " r2=" + r2);
        } finally {
            svc.shutdown();
        }
    }

    @Test
    @DisplayName("分页拉全量：第二页起也标 stale_file")
    @SuppressWarnings("unchecked")
    void staleFileOnEveryPage() {
        file(93, "a.docx", "正文");
        String table = table();
        storedCell(table, 93, "a", 1, "1:93");
        storedCell(table, 93, "b", 2, "1:93");
        stamps.put(93L, "2:changed");
        Map<String, Object> p1 = service.results(PLUGIN, PROJECT, table, 0L, 1);
        assertEquals("stale_file", ((List<Map<String, Object>>) p1.get("cells")).get(0).get("status"));
        Map<String, Object> p2 = service.results(PLUGIN, PROJECT, table, ((Number) p1.get("next")).longValue(), 1);
        assertEquals("stale_file", ((List<Map<String, Object>>) p2.get("cells")).get(0).get("status"));
    }

    @Test
    @DisplayName("模型总答非 JSON（每窗口问两次）：实际调用不超过确认过的预估的 1.2 倍，超了就停下")
    @SuppressWarnings("unchecked")
    void runtimeBudgetCapsSpend() throws Exception {
        file(100, "a.docx", filler(300, "代工"));
        service.confirmThreshold = 2;
        model.rule = req -> "我看了这一段，没有找到相关的约定。";
        String table = table();
        String runId = start(table, List.of(100L), List.of(col("x", "yesno", "有没有排他条款？")));
        Map<String, Object> run = awaitFinished(runId);
        assertEquals("awaiting_confirmation", run.get("status"));
        int estimate = ((Number) ((Map<String, Object>) run.get("estimate")).get("calls")).intValue();
        service.confirm(PLUGIN, PROJECT, USER, runId);
        run = awaitFinished(runId);
        int budget = (int) Math.ceil(estimate * 1.2);
        assertTrue(model.calls.get() <= budget, "spent " + model.calls.get() + " calls on an estimate of " + estimate);
        assertTrue(List.of("partial", "failed").contains(run.get("status")), String.valueOf(run));
        assertNotNull(run.get("error"));
        assertEquals("not_read", cellsOf(table).get("100:x").get("basis"));
    }

    @Test
    @DisplayName("运行中插件被封禁或停用：不再发新的模型调用，运行停下")
    void revokedPluginStopsRun() throws Exception {
        for (long i = 110; i < 116; i++) file(i, "合同" + i + ".docx", "第一条 本合同适用香港法律。\n");
        com.checkba.service.ai.PluginService plugins = Mockito.mock(com.checkba.service.ai.PluginService.class);
        java.util.concurrent.atomic.AtomicBoolean revoked = new java.util.concurrent.atomic.AtomicBoolean();
        when(plugins.isEnabled(PLUGIN)).thenReturn(true);
        when(plugins.revokedReason(PLUGIN)).thenAnswer(inv -> revoked.get() ? "malicious" : null);
        service.setPluginService(plugins);
        model.rule = req -> {
            revoked.set(true);
            return req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        };
        String table = table();
        String runId = start(table, List.of(110L, 111L, 112L, 113L, 114L, 115L), List.of(col("law", "text", "适用法律？")));
        Map<String, Object> run = awaitFinished(runId);
        assertTrue(model.calls.get() <= 2, "calls after revoke: " + model.calls.get());
        assertTrue(List.of("partial", "failed").contains(run.get("status")), String.valueOf(run));
        assertNotNull(run.get("error"));
    }

    @Test
    @DisplayName("停止与跑完赛跑：停止读到的是旧的进行中状态，也不能把已完成的运行改成 cancelled")
    void cancelRacingFinishKeepsDone() throws Exception {
        file(95, "a.docx", "本合同适用香港法律。\n");
        model.gate = new CountDownLatch(1);
        model.rule = req -> req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        ExtractionRunRepository hooked = Mockito.mock(ExtractionRunRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runs));
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        Mockito.doAnswer(inv -> {
            java.util.Optional<ExtractionRun> r = runs.findById(inv.getArgument(0));
            if (armed.getAndSet(false)) {
                // 停止请求刚读到运行（还在进行），这时运行跑完了
                model.gate.countDown();
                long deadline = System.currentTimeMillis() + 10_000;
                while (runs.findById(inv.getArgument(0)).orElseThrow().isActive() && System.currentTimeMillis() < deadline) Thread.sleep(10);
                Thread.sleep(200);
            }
            return r;
        }).when(hooked).findById(anyString());
        ExtractionRunService svc = newService(hooked, cells, cost);
        try {
            String table = table();
            String runId = (String) svc.start(PLUGIN, PROJECT, USER, body(table, List.of(95L), List.of(col("law", "text", "适用法律？")))).get("runId");
            Thread.sleep(200);
            armed.set(true);
            try {
                svc.cancel(PLUGIN, PROJECT, runId);
            } catch (PluginBridgeException e) {
                assertEquals("invalid_state", e.code());
            }
            assertEquals("done", runs.findById(runId).orElseThrow().getStatus());
            assertEquals("clause", cellsOf(table).get("95:law").get("basis"));
        } finally {
            svc.shutdown();
        }
    }

    private ExtractionRun finishedRun(String id, String table, String currency, BigDecimal estimate, BigDecimal settled) {
        ExtractionRun r = new ExtractionRun();
        r.setId(id);
        r.setPluginId(PLUGIN);
        r.setProjectId(PROJECT);
        r.setTableRef(table);
        r.setUserId(USER);
        r.setLanguage("zh-CN");
        r.setStatus(ExtractionRun.DONE);
        r.setFilesTotal(1);
        r.setCellsTotal(1);
        r.setCreatedAt(LocalDateTime.now().minusHours(2));
        r.setFinishedAt(LocalDateTime.now().minusHours(1));
        r.setChannel("byok");
        r.setCurrency(currency);
        r.setEstimateCents(estimate);
        r.setSettledCents(settled);
        r.setColumnsJson("law");
        return runs.save(r);
    }

    @Test
    @DisplayName("review-2409 #5：表的花费合计报出别的币种的运行数；旧运行的结算额满 30 分钟落库，之后轮询不再重算；OCR 另计")
    @SuppressWarnings("unchecked")
    void tableCostReportsOtherCurrencyAndPersistsSettled() {
        String table = table();
        finishedRun("01TABLECOSTOLDUSD00000000A", table, "USD", new BigDecimal("5"), null);
        finishedRun("01TABLECOSTOLDCNY00000000B", table, "CNY", new BigDecimal("7"), null);
        ExtractionRun current = finishedRun("01TABLECOSTCURRENT0000000C", table, "USD", new BigDecimal("3"), new BigDecimal("2"));
        Map<String, Object> run = (Map<String, Object>) service.status(PLUGIN, PROJECT, current.getId()).get("run");
        Map<String, Object> total = (Map<String, Object>) run.get("tableCost");
        assertNotNull(runs.findById("01TABLECOSTOLDUSD00000000A").orElseThrow().getSettledCents(),
                "the old run's settled amount is persisted once it is past SETTLE_AFTER");
        assertEquals(2, total.get("runs"));
        assertEquals(1, total.get("excludedRuns"), "the CNY run is left out of the sum and must be reported: " + total);
        assertEquals(2.0, ((Number) total.get("cents")).doubleValue(), 1e-6, "old USD run had no AI calls: settled 0");
        assertEquals(true, total.get("settled"));
        assertNull(runs.findById("01TABLECOSTOLDCNY00000000B").orElseThrow().getSettledCents());
        assertEquals("billed_separately", total.get("ocr"));
        assertEquals("billed_separately", ((Map<String, Object>) run.get("cost")).get("ocr"));
    }

    /** A finished run that made paid calls: its usage row has no cost yet. */
    private ExtractionRun paidRun(String id, String table, BigDecimal estimate) {
        ExtractionRun r = finishedRun(id, table, "USD", estimate, null);
        r.setCalls(3);
        TokenUsage u = new TokenUsage();
        u.setProjectId(PROJECT);
        u.setUserId(USER);
        u.setModel("m");
        u.setPromptTokens(1);
        u.setCompletionTokens(1);
        u.setTotalTokens(2);
        u.setCostSource("platform");
        u.setCreatedAt(LocalDateTime.now());
        com.checkba.model.entity.ExtractionRunUsage link = new com.checkba.model.entity.ExtractionRunUsage();
        link.setRunId(id);
        link.setTokenUsageId(tokenUsages.save(u).getId());
        usages.save(link);
        return runs.save(r);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> tableCostOf(ExtractionRun current) {
        return (Map<String, Object>) ((Map<String, Object>) service.status(PLUGIN, PROJECT, current.getId()).get("run")).get("tableCost");
    }

    @Test
    @DisplayName("dev-board#2837：有过付费调用、结算与预估都未知的运行不当 0——合计为 null 并报出几次；没有调用的运行仍是 0")
    void tableCostIsUnknownWhenAPaidRunHasNoAmount() {
        String old = table();
        paidRun("01UNKNOWNOLDRUN0000000000A", old, null);
        ExtractionRun known = finishedRun("01UNKNOWNOLDCURRENT000000B", old, "USD", null, new BigDecimal("2"));
        Map<String, Object> total = tableCostOf(known);
        assertTrue(total.containsKey("cents"));
        assertNull(total.get("cents"), "an unknown earlier run is not 0: " + total);
        assertEquals(1, total.get("unknownRuns"));
        assertEquals(2, total.get("runs"));

        String now = table();
        finishedRun("01UNKNOWNNOWOLD0000000000C", now, "USD", null, new BigDecimal("2"));
        total = tableCostOf(paidRun("01UNKNOWNNOWCURRENT000000D", now, null));
        assertNull(total.get("cents"), "the current run is unknown: " + total);
        assertEquals(1, total.get("unknownRuns"));

        String estimated = table();
        total = tableCostOf(paidRun("01UNKNOWNESTIMATED0000000E", estimated, new BigDecimal("5")));
        assertEquals(5.0, ((Number) total.get("cents")).doubleValue(), 1e-6);
        assertEquals(0, total.get("unknownRuns"));

        String noCalls = table();
        total = tableCostOf(finishedRun("01UNKNOWNNOCALLS000000000F", noCalls, "USD", null, null));
        assertEquals(0.0, ((Number) total.get("cents")).doubleValue(), 1e-6);
        assertEquals(0, total.get("unknownRuns"));
    }

    @Test
    @DisplayName("dev-board#2863：走自己 AI 账户的运行不进合计、不算未知，个数在 ownRuns；合计只有官方的")
    void ownAccountRunsAreLeftOutOfTheTableCost() {
        String table = table();
        ExtractionRun mine = paidRun("01OWNACCOUNTRUN0000000000A", table, null);
        mine.setChannel("own");
        runs.save(mine);
        ExtractionRun official = finishedRun("01OWNACCOUNTPLATFORM00000B", table, "USD", null, new BigDecimal("2"));
        Map<String, Object> total = tableCostOf(official);
        assertEquals(2.0, ((Number) total.get("cents")).doubleValue(), 1e-6);
        assertEquals(List.of(1, 0, 1), List.of(total.get("runs"), total.get("unknownRuns"), total.get("ownRuns")));

        String onlyMine = table();
        ExtractionRun current = paidRun("01OWNACCOUNTONLY000000000C", onlyMine, null);
        current.setChannel("own");
        total = tableCostOf(runs.save(current));
        assertEquals(List.of(0, 0, 1), List.of(total.get("runs"), total.get("unknownRuns"), total.get("ownRuns")));
    }

    @Test
    @DisplayName("dev-board#2863：等确认时重启、又从自己的账户换成官方 AI：第一次确认只重新报价，不调模型；再确认才跑")
    @SuppressWarnings("unchecked")
    void aChangedPayerIsConfirmedAgain() throws Exception {
        file(51, "a.docx", filler(300, "代工"));
        service.confirmThreshold = 2;
        model.rule = req -> req.answer("x", false, "{}", null, null);
        com.checkba.service.ai.own.OwnAiRouting own = Mockito.mock(com.checkba.service.ai.own.OwnAiRouting.class);
        when(own.active()).thenReturn(true);
        cost.setOwnAi(own);
        String table = table();
        String runId = start(table, List.of(51L), List.of(col("x", "yesno", "有没有排他条款？")));
        Map<String, Object> asked = awaitFinished(runId);
        assertEquals("awaiting_confirmation", asked.get("status"));
        assertEquals("own", ((Map<String, Object>) asked.get("cost")).get("channel"));
        assertNull(((Map<String, Object>) asked.get("estimate")).get("cents"));

        service.shutdown();
        service = newService(runs, cells, cost);
        service.confirmThreshold = 2;
        when(own.active()).thenReturn(false);
        service.confirm(PLUGIN, PROJECT, USER, runId);
        Map<String, Object> again = awaitFinished(runId);
        assertEquals("awaiting_confirmation", again.get("status"), "the first yes was for another payer");
        assertEquals("byok", ((Map<String, Object>) again.get("cost")).get("channel"));
        assertEquals(0, model.calls.get());
        service.confirm(PLUGIN, PROJECT, USER, runId);
        assertEquals("done", awaitFinished(runId).get("status"));
        assertTrue(model.calls.get() > 0);
    }

    @Test
    @DisplayName("查看状态时写结算额不能把刚「继续」的运行写回终态（否则同表能再开第二个运行）")
    void statusDoesNotOverwriteResumedRun() throws Exception {
        file(96, "a.docx", "本合同适用英国法律。\n");
        String table = table();
        ExtractionRun r = new ExtractionRun();
        r.setId("01CANCELLEDRUN0000000000A");
        r.setPluginId(PLUGIN);
        r.setProjectId(PROJECT);
        r.setTableRef(table);
        r.setUserId(USER);
        r.setLanguage("zh-CN");
        r.setStatus(ExtractionRun.CANCELLED);
        r.setFilesTotal(1);
        r.setCellsTotal(1);
        r.setCreatedAt(LocalDateTime.now().minusHours(2));
        r.setFinishedAt(LocalDateTime.now().minusHours(1));
        r.setChannel("byok");
        r.setCurrency("USD");
        r.setColumnsJson("law");
        runs.save(r);
        com.checkba.model.entity.ExtractionRunColumn rc = new com.checkba.model.entity.ExtractionRunColumn();
        rc.setRunId(r.getId());
        rc.setColumnId("law");
        rc.setPosition(0);
        rc.setSpecJson("{\"id\":\"law\",\"title\":\"适用法律\",\"prompt\":\"适用法律？\",\"type\":\"text\",\"choices\":[],\"guidance\":\"\"}");
        runColumns.save(rc);
        com.checkba.model.entity.ExtractionFile ef = new com.checkba.model.entity.ExtractionFile();
        ef.setRunId(r.getId());
        ef.setFileId(96L);
        ef.setColumnIds("law");
        ef.setStatus("cancelled");
        ef.setFailureClass("cancelled");
        runFiles.save(ef);
        CountDownLatch release = new CountDownLatch(1);
        readHook = id -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        java.util.concurrent.atomic.AtomicReference<ExtractionRunService> ref = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean(true);
        ExtractionCostService racing = new ExtractionCostService(tokenUsageService, tokenUsages, usages) {
            @Override
            public BigDecimal settledCents(String runId, Rate rate, LocalDateTime finishedAt) {
                // 读状态与写结算额之间，付费人点了「继续」
                if (armed.getAndSet(false)) ref.get().resume(PLUGIN, PROJECT, USER, runId);
                return BigDecimal.ONE;
            }
        };
        ExtractionRunService svc = newService(runs, cells, racing);
        ref.set(svc);
        try {
            svc.status(PLUGIN, PROJECT, r.getId());
            assertTrue(runs.findById(r.getId()).orElseThrow().isActive(), "the resumed run was written back to a finished state");
        } finally {
            release.countDown();
            svc.shutdown();
        }
    }

    @Test
    @DisplayName("停止后立即继续：旧的在途线程醒来不能改写继续后的格子")
    void staleThreadAfterCancelResumeDoesNotTouchCells() throws Exception {
        file(97, "a.docx", "第一条 本合同适用香港法律。\n");
        stamps.remove(97L);
        service.keepTextChars = 0;
        model.rule = req -> req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        readHook = id -> {
            if (reads.incrementAndGet() == 2) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        String table = table();
        String runId = start(table, List.of(97L), List.of(col("law", "text", "适用法律？")));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        service.cancel(PLUGIN, PROJECT, runId);
        service.resume(PLUGIN, PROJECT, USER, runId);
        assertEquals("done", awaitFinished(runId).get("status"));
        assertEquals("done", cellsOf(table).get("97:law").get("status"));
        release.countDown();
        Thread.sleep(500);
        Map<String, Object> cell = cellsOf(table).get("97:law");
        assertEquals("done", cell.get("status"), "a stale thread rewrote the resumed run's cell: " + cell);
        assertEquals("clause", cell.get("basis"));
    }

    @Test
    @DisplayName("dev-board#2556 扩容上限与大批量抽样估算：支持 50 列与 >300 份抽样预估")
    void scaleLimitsAndSampledEstimate() {
        assertTrue(ExtractionRunService.MAX_FILES >= 2_500);
        assertTrue(ExtractionColumn.MAX_COLUMNS >= 50);
        assertTrue(ExtractionRunService.MAX_CELLS >= 100_000);
        assertTrue(PluginDocService.MAX_ENTRIES_PER_DOC >= 100_000);

        List<Map<String, Object>> fiftyCols = new ArrayList<>();
        for (int i = 1; i <= 50; i++) fiftyCols.add(col("c" + i, "text", "问题 " + i));
        assertEquals(50, ExtractionColumn.parseAll(fiftyCols).size());

        List<Long> ids = new ArrayList<>();
        for (long i = 1; i <= 350; i++) {
            file(i, "doc-" + i + ".docx", "本合同适用中华人民共和国法律，有效期三年。");
            ids.add(i);
        }
        Map<String, Object> est = service.estimate(PLUGIN, PROJECT, USER, Map.of(
                "fileIds", ids,
                "columns", List.of(col("law", "text", "适用法律？")),
                "language", "zh-CN"));
        assertEquals(Boolean.TRUE, est.get("sampled"));
        assertEquals(ExtractionRunService.ESTIMATE_SAMPLE_SIZE, est.get("sampleSize"));
        assertEquals(350L, ((Number) est.get("calls")).longValue());
        assertTrue(noOcrReads.size() <= ExtractionRunService.ESTIMATE_SAMPLE_SIZE,
                "sampled estimate must not read all 350 files synchronously");
    }

    @Test
    @DisplayName("dev-board#2556 条件依赖列：循环依赖被拒、拓扑波次执行传上下文、依赖为未约定自动跳过")
    void conditionalDependentColumns() throws Exception {
        // 循环依赖拒绝
        Map<String, Object> cycA = new HashMap<>(col("a", "text", "问A"));
        cycA.put("dependsOnColumnIds", List.of("b"));
        Map<String, Object> cycB = new HashMap<>(col("b", "text", "问B"));
        cycB.put("dependsOnColumnIds", List.of("a"));
        PluginBridgeException cycEx = assertThrows(PluginBridgeException.class,
                () -> ExtractionColumn.parseAll(List.of(cycA, cycB)));
        assertEquals("invalid_params", cycEx.code());

        // 正常文件：适用中国法 -> 下游列拿到上游上下文并作答；无适用法律文件：下游自动跳过且不花模型调用
        file(201L, "cn.docx", "第九条 本合同适用中华人民共和国法律。第十条 任何争议提交上海国际经济贸易仲裁委员会仲裁。");
        file(202L, "silent.docx", "第一条 买卖双方就设备交付事宜达成如下协议，货款于验收后支付。");

        List<String> promptsSeen = Collections.synchronizedList(new ArrayList<>());
        model.rule = req -> {
            promptsSeen.add(req.rawUser);
            if (req.ids.contains("law")) {
                if (req.text.contains("适用中华人民共和国法律")) {
                    return req.answer("law", true, "{\"text\":\"中国法律\"}", "本合同适用中华人民共和国法律", "第九条明确适用中国法");
                }
                return req.answer("law", false, "{}", null, "未约定");
            }
            if (req.ids.contains("cn_arb")) {
                assertTrue(req.rawUser.contains("<<<PRIOR_ANSWERS"), "dependent wave must receive prior answers block");
                assertTrue(req.rawUser.contains("中国法律"), "dependent wave must include governing law value");
                return req.answer("cn_arb", true, "{\"text\":\"上海贸仲\"}", "任何争议提交上海国际经济贸易仲裁委员会仲裁", "符合中国法仲裁条款");
            }
            return "{\"answers\":[]}";
        };

        Map<String, Object> cLaw = col("law", "text", "适用法律？");
        Map<String, Object> cArb = new HashMap<>(col("cn_arb", "text", "按准据法核查争议解决机制"));
        cArb.put("dependsOnColumnIds", List.of("law"));
        String table = table();
        String runId = start(table, List.of(201L, 202L), List.of(cLaw, cArb));
        assertEquals("done", awaitFinished(runId).get("status"));

        Map<String, Map<String, Object>> all = cellsOf(table);
        assertEquals("clause", all.get("201:law").get("basis"));
        assertEquals("clause", all.get("201:cn_arb").get("basis"));
        assertEquals("silent", all.get("202:law").get("basis"));
        assertEquals("not_read", all.get("202:cn_arb").get("basis"));
        @SuppressWarnings("unchecked")
        Map<String, Object> skipFail = (Map<String, Object>) all.get("202:cn_arb").get("failure");
        assertNotNull(skipFail);
        assertEquals("dependency_skipped", skipFail.get("class"));
        assertEquals("law", skipFail.get("dependencyColumnId"));
        assertEquals("silent", skipFail.get("dependencyStatus"));
        // 201 跑两波（2 次调用），202 只跑第 1 波（1 次调用，第 2 波被跳过）= 共 3 次
        assertEquals(3, model.calls.get());
    }

    @Test
    void latePlaybookRuleIsAppliedAndEditingContentInvalidatesExistingCells() throws Exception {
        String critical = "第42条 禁止向竞争对手转让合同。";
        String playbook = "第一条 审查指引\n" + "一般背景说明。\n".repeat(4500) + critical;
        assertTrue(playbook.indexOf(critical) > 35000);
        file(330L, "long-playbook.docx", playbook);
        file(331L, "contract.docx", "经书面通知，乙方可以向竞争对手转让合同。");
        List<String> prompts = Collections.synchronizedList(new ArrayList<>());
        model.rule = req -> {
            prompts.add(req.rawUser);
            return req.answer("assignment", true, "{\"text\":\"偏离标准：允许向竞争对手转让\"}",
                    "乙方可以向竞争对手转让合同", "违反第42条禁止转让标准");
        };
        Map<String, Object> column = new HashMap<>(col("assignment", "text", "转让是否符合标准？"));
        column.put("playbookFileId", 330L);
        String table = table();
        String run = start(table, List.of(331L), List.of(column));
        assertEquals("done", awaitFinished(run).get("status"));
        assertFalse(prompts.isEmpty());
        assertTrue(prompts.stream().allMatch(p -> p.contains(critical)));
        Map<String, Object> cell = cellsOf(table).get("331:assignment");
        assertEquals("done", cell.get("status"));
        assertNotNull(cell.get("playbookContentHash"));
        assertNotNull(cell.get("promptFingerprint"));
        assertTrue(String.valueOf(cell.get("value")).contains("偏离标准"));
        assertTrue(String.valueOf(cell.get("looked")).contains("sectionsRead"));
        String originalHash = (String) cell.get("playbookContentHash");
        texts.put(330L, playbook.replace("禁止", "允许"));
        assertNotEquals(originalHash, reader.contentHash(files.get(330L)));
        assertEquals("stale_playbook", cellsOf(table).get("331:assignment").get("status"));
        assertTrue(runColumns.findByRunIdOrderByPositionAsc(run).get(0).getSpecJson().contains(originalHash));
        ExtractionRun interrupted = runs.findById(run).orElseThrow();
        interrupted.setStatus(ExtractionRun.INTERRUPTED);
        runs.save(interrupted);
        assertThrows(PluginBridgeException.class, () -> service.resume(PLUGIN, PROJECT, USER, run),
                "Resuming must not mix answers from different versions of a reference standard");
    }

    @Test
    @DisplayName("dev-board#2556 单列挂参考标准（Playbook）：正文注入 <<<PLAYBOOK>>> 块，不可读标准立即拒绝")
    void perColumnPlaybookReference() throws Exception {
        file(301L, "playbook.docx", "公司标准审核指引：付款期限不得超过 30 日，逾期违约金不得低于日万分之五。");
        file(302L, "vendor.docx", "第四条 买方应在收到发票后 60 日内支付货款，逾期按日万分之二支付违约金。");

        List<String> promptsSeen = Collections.synchronizedList(new ArrayList<>());
        model.rule = req -> {
            promptsSeen.add(req.rawUser);
            return req.answer("pay", true, "{\"text\":\"偏离标准：60日付款、日万分之二违约金\"}",
                    "买方应在收到发票后 60 日内支付货款，逾期按日万分之二支付违约金", "超过标准30日上限且违约金低于日万分之五");
        };

        Map<String, Object> cPay = new HashMap<>(col("pay", "text", "付款期限与违约金是否符合公司标准？"));
        cPay.put("playbookFileId", 301L);
        String table = table();
        String runId = start(table, List.of(302L), List.of(cPay));
        assertEquals("done", awaitFinished(runId).get("status"));
        assertEquals(1, promptsSeen.size());
        assertTrue(promptsSeen.get(0).contains("<<<PLAYBOOK pay "));
        assertTrue(promptsSeen.get(0).contains("付款期限不得超过 30 日"));
        Map<String, Object> cell = cellsOf(table).get("302:pay");
        assertEquals("clause", cell.get("basis"));
        assertEquals(Boolean.TRUE, cell.get("verified"));

        // 不可读或不存在的 playbook 立即失败，不建运行
        Map<String, Object> badCol = new HashMap<>(col("pay2", "text", "检查"));
        badCol.put("playbookFileId", 99999L);
        PluginBridgeException ex = assertThrows(PluginBridgeException.class, () -> service.start(PLUGIN, PROJECT, USER,
                Map.of("tableId", table, "files", List.of(302L), "columns", List.of(badCol), "language", "zh-CN")));
        assertEquals("invalid_params", ex.code());
    }

    @Test
    @DisplayName("dev-board#2556 文件组（多文件行）：按时间顺序联合审阅，引文精确归属到具体成员文件")
    @SuppressWarnings("unchecked")
    void fileGroupMultiFileRowAttribution() throws Exception {
        file(401L, "01-主合同.docx", "第三条 合同期限为两年，自 2024 年 1 月 1 日起至 2025 年 12 月 31 日止。");
        file(402L, "02-补充协议一.docx", "第一条 双方同意将主合同第三条约定的合同期限延长至 2027 年 12 月 31 日。");

        List<String> promptsSeen = Collections.synchronizedList(new ArrayList<>());
        model.rule = req -> {
            promptsSeen.add(req.rawUser);
            return "{\"answers\":[{\"id\":\"term\",\"found\":true,\"value\":{\"text\":\"延长至 2027-12-31（原为两年）\"},"
                    + "\"quotes\":[\"双方同意将主合同第三条约定的合同期限延长至 2027 年 12 月 31 日\"],"
                    + "\"amends\":true,\"original\":[\"合同期限为两年，自 2024 年 1 月 1 日起至 2025 年 12 月 31 日止\"],"
                    + "\"reason\":\"补充协议一延长了主合同期限\"}]}";
        };

        String table = table();
        Map<String, Object> startRes = service.start(PLUGIN, PROJECT, USER, Map.of(
                "tableId", table,
                "files", List.of(401L),
                "fileGroups", Map.of("401", List.of(401L, 402L)),
                "columns", List.of(col("term", "text", "合同期限？")),
                "language", "zh-CN"));
        String runId = (String) startRes.get("runId");
        assertEquals("done", awaitFinished(runId).get("status"));
        assertTrue(promptsSeen.get(0).contains("[FILE 1/2: 01-主合同.docx]"));
        assertTrue(promptsSeen.get(0).contains("[FILE 2/2: 02-补充协议一.docx]"));

        Map<String, Object> cell = cellsOf(table).get("401:term");
        assertEquals("clause", cell.get("basis"));
        List<Map<String, Object>> quotes = (List<Map<String, Object>>) cell.get("quotes");
        assertEquals(1, quotes.size());
        assertEquals("402", quotes.get(0).get("fileId"));
        assertEquals("02-补充协议一.docx", quotes.get(0).get("fileName"));
        Map<String, Object> loc = (Map<String, Object>) quotes.get(0).get("locator");
        assertEquals("402", loc.get("fileId"));
        assertEquals("02-补充协议一.docx", loc.get("fileName"));

        Map<String, Object> conflict = (Map<String, Object>) cell.get("conflict");
        assertNotNull(conflict);
        assertEquals("amended", conflict.get("kind"));
        List<Map<String, Object>> origQuotes = (List<Map<String, Object>>) conflict.get("quotes");
        assertEquals(1, origQuotes.size());
        assertEquals("401", origQuotes.get(0).get("fileId"));
        assertEquals("01-主合同.docx", origQuotes.get(0).get("fileName"));
    }

    @Test
    @DisplayName("dev-board#2556 DRL 导入生列（extract.parseDrl）：支持项目文件与文本上传，去重清洗类型")
    @SuppressWarnings("unchecked")
    void parseDrlFromFileAndText() {
        file(501L, "并购尽调清单.docx", "1. 提供所有重大合同的控制权变更条款；2. 核查知识产权排他许可及违约金上限。");
        model.drlReply = "{\"columns\":["
                + "{\"title\":\"控制权变更\",\"prompt\":\"合同是否包含控制权变更终止或同意条款？\",\"type\":\"yesno\",\"guidance\":\"含股权结构变化视为转让\"},"
                + "{\"title\":\"控制权变更\",\"prompt\":\"重复项应去重\",\"type\":\"text\"},"
                + "{\"title\":\"违约金上限\",\"prompt\":\"合同约定的违约金或赔偿上限金额是多少？\",\"type\":\"amount\"}"
                + "]}";

        Map<String, Object> res = service.parseDrl(PLUGIN, PROJECT, USER, Map.of(
                "fileId", 501L, "language", "zh-CN", "maxColumns", 20));
        assertEquals("并购尽调清单.docx", res.get("sourceName"));
        List<Map<String, Object>> cols = (List<Map<String, Object>>) res.get("columns");
        assertEquals(2, cols.size());
        assertEquals("控制权变更", cols.get(0).get("title"));
        assertEquals("yesno", cols.get(0).get("type"));
        assertEquals("违约金上限", cols.get(1).get("title"));
        assertEquals("amount", cols.get(1).get("type"));

        Map<String, Object> textRes = service.parseDrl(PLUGIN, PROJECT, USER, Map.of(
                "fileName", "checklist.txt", "text", "Check governing law and term.", "language", "en-US"));
        assertEquals("checklist.txt", textRes.get("sourceName"));
        assertEquals(2, ((List<?>) textRes.get("columns")).size());
    }

    @Test
    @DisplayName("PR #2447 复核回归：文件组成员损坏不标 silent、跨文件省略号引文拒绝、组指纹不误标 stale_file、Playbook 不污染全文缓存、抽样仅抽待处理行、resume 保留依赖覆盖")
    @SuppressWarnings("unchecked")
    void reviewRound1Regressions() throws Exception {
        // 1) 文件组成员损坏：未命中列不得标 silent，运行不得标 done；完好成员变更才标 stale_file，不变更时为 done
        file(601L, "main.docx", "第一条 双方建立合作关系。");
        ProjectFile badMember = new ProjectFile();
        badMember.setId(602L);
        badMember.setProjectId(PROJECT);
        badMember.setName("broken.docx");
        badMember.setFileType("docx");
        badMember.setIsFolder(false);
        badMember.setIsDeleted(false);
        files.put(602L, badMember);
        stamps.put(601L, "s601");
        stamps.put(602L, "s602");

        model.rule = req -> req.answer("law", false, "{}", null, "未约定");
        String table = table();
        String runId = (String) service.start(PLUGIN, PROJECT, USER, Map.of(
                "tableId", table,
                "files", List.of(601L),
                "fileGroups", Map.of("601", List.of(601L, 602L)),
                "columns", List.of(col("law", "text", "适用法律？")),
                "language", "zh-CN")).get("runId");
        assertEquals("partial", awaitFinished(runId).get("status"));
        Map<String, Object> cell = cellsOf(table).get("601:law");
        assertEquals("not_read", cell.get("basis"), "broken group member must never yield silent");
        assertEquals("done", cell.get("status"), "unchanged file group must not immediately show stale_file");

        // 改动成员 602 的指纹 -> 立即触发 stale_file
        stamps.put(602L, "s602-v2");
        assertEquals("stale_file", cellsOf(table).get("601:law").get("status"));

        // 2) 跨文件省略号拼接引文：QuoteVerifier 必须拒绝跨成员匹配
        DocumentReadService.RunText t1 = new DocumentReadService.RunText("甲方承担主要履约义务。", null, 11, true, null, null);
        DocumentReadService.RunText t2 = new DocumentReadService.RunText("乙方按月支付服务费用。", null, 11, true, null, null);
        String composite = "[FILE 1/2: a.docx]\n" + t1.text() + "\n\n[FILE 2/2: b.docx]\n" + t2.text();
        int s1 = composite.indexOf(t1.text());
        int s2 = composite.indexOf(t2.text());
        QuoteVerifier groupVerifier = new QuoteVerifier(composite, List.of(
                new QuoteVerifier.FileSpan(1L, "a.docx", "docx", s1, s1 + t1.text().length(), t1),
                new QuoteVerifier.FileSpan(2L, "b.docx", "docx", s2, s2 + t2.text().length(), t2)));
        assertNull(groupVerifier.verify("甲方承担主要履约义务…乙方按月支付服务费用"), "cross-member ellipsis quote must be rejected");
        assertNotNull(groupVerifier.verify("乙方按月支付服务费用"));
        assertEquals(2L, groupVerifier.verify("乙方按月支付服务费用").fileId());

        // 3) 超过 MAX_PLAYBOOK_CHARS 的文件作为 Playbook 后不污染通用全文缓存，尾部条款照常可读
        String longDoc = "标准头。" + "甲".repeat(ExtractionRunService.MAX_PLAYBOOK_CHARS + 500) + "尾部约定：适用新加坡法律。";
        file(603L, "long-pb.docx", longDoc);
        file(604L, "target.docx", "本合同付款期 30 天。");
        model.rule = req -> {
            if (req.ids.contains("pb_col")) return req.answer("pb_col", true, "{\"text\":\"合规\"}", "本合同付款期 30 天", "符合标准");
            if (req.text.contains("适用新加坡法律")) return req.answer("tail_law", true, "{\"text\":\"新加坡法\"}", "适用新加坡法律", "尾部条款");
            return req.answer("tail_law", false, "{}", null, "未找到");
        };
        Map<String, Object> pbCol = new HashMap<>(col("pb_col", "text", "是否符合标准？"));
        pbCol.put("playbookFileId", 603L);
        String tPb = table();
        String rPb = start(tPb, List.of(604L), List.of(pbCol));
        assertEquals("done", awaitFinished(rPb).get("status"));
        // 随后以同一文件 603 作为待审文件：必须读到尾部条款
        String tTail = table();
        String rTail = start(tTail, List.of(603L), List.of(col("tail_law", "text", "适用法律？")));
        assertEquals("done", awaitFinished(rTail).get("status"));
        assertEquals("clause", cellsOf(tTail).get("603:tail_law").get("basis"));

        // 4) 抽样预估只从非 skip 的待处理行抽样
        List<Long> all350 = new ArrayList<>();
        List<List<Object>> skipFirst60 = new ArrayList<>();
        for (long i = 700; i < 1050; i++) {
            file(i, "s-" + i + ".docx", "有效合同正文。");
            all350.add(i);
        }
        // 把均匀步长可能抽到的前 200 份全部 skip，仍必须对剩余 150 份准确估算（非 0）
        for (int idx = 0; idx < 200; idx++) skipFirst60.add(List.of(all350.get(idx), "c_est"));
        Map<String, Object> est = service.estimate(PLUGIN, PROJECT, USER, Map.of(
                "fileIds", all350,
                "columns", List.of(col("c_est", "text", "问题")),
                "skip", skipFirst60,
                "language", "zh-CN"));
        assertEquals(150L, ((Number) est.get("calls")).longValue());
        assertNull(est.get("sampled"), "150 active rows should be estimated exactly without sampling");

        // 5) 依赖值覆盖在 cancel + resume 后保留
        file(605L, "resume-dep.docx", "第十条 争议由香港国际仲裁中心仲裁。");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        model.gate = gate;
        model.rule = req -> {
            assertTrue(req.rawUser.contains("香港法"), "resumed run must keep persisted lawyer dependency override");
            return req.answer("arb_dep", true, "{\"text\":\"HKIAC\"}", "争议由香港国际仲裁中心仲裁", "香港仲裁");
        };
        readHook = id -> { if (id == 605L) started.countDown(); };
        Map<String, Object> depCol = new HashMap<>(col("arb_dep", "text", "按准据法看仲裁"));
        depCol.put("dependsOnColumnIds", List.of("law_ext"));
        String tRes = table();
        String rRes = (String) service.start(PLUGIN, PROJECT, USER, Map.of(
                "tableId", tRes,
                "files", List.of(605L),
                "columns", List.of(depCol),
                "dependencyValues", Map.of("605", Map.of("law_ext", Map.of("basis", "clause", "text", "香港法"))),
                "language", "zh-CN")).get("runId");
        assertTrue(started.await(5, TimeUnit.SECONDS));
        service.cancel(PLUGIN, PROJECT, rRes);
        model.gate = null;
        gate.countDown();
        readHook = null;
        service.resume(PLUGIN, PROJECT, USER, rRes);
        assertEquals("done", awaitFinished(rRes).get("status"));
        assertEquals("clause", cellsOf(tRes).get("605:arb_dep").get("basis"));
    }

    @Test
    @DisplayName("服务端锁定格子保护与 AI 抽取/重跑审计钩子（dev-board#2558）")
    void lockedCellsAreSkippedAndAiAuditEventsRecorded() throws Exception {
        file(98, "lock.docx", "第一条 本合同适用中国法律，违约金为人民币十万元。\n");
        String table = table();
        java.util.Set<String> lockedKeys = new java.util.HashSet<>(List.of("98:law"));
        List<com.checkba.service.tabular.TabularAuditHook.ExtractedCellEvent> recorded = Collections.synchronizedList(new ArrayList<>());
        service.setTabularAuditHook(new com.checkba.service.tabular.TabularAuditHook() {
            @Override
            public java.util.Set<String> lockedCellKeys(String pluginId, Long projectId, String tableRef, java.util.Collection<Long> fileIds) {
                return lockedKeys;
            }

            @Override
            public void onCellsExtracted(ExtractionRun run, Long fileId, List<ExtractedCellEvent> events) {
                recorded.addAll(events);
            }
        });
        model.rule = req -> "{\"answers\":["
                + Script.one("law", true, "{\"text\":\"中国法律\"}", "本合同适用中国法律", "第一条") + ","
                + Script.one("penalty", true, "{\"text\":\"人民币十万元\"}", "违约金为人民币十万元", "第一条") + "]}";

        String run1 = start(table, List.of(98L), List.of(
                col("law", "text", "适用法律？"),
                col("penalty", "text", "违约金？")));
        assertEquals("done", awaitFinished(run1).get("status"));
        assertFalse(model.questionsAsked.contains("law"), "locked column must not be sent to model");
        assertTrue(model.questionsAsked.contains("penalty"), "unlocked column must be extracted");
        assertFalse(cellsOf(table).containsKey("98:law"), "locked cell must not be written");
        assertEquals("done", cellsOf(table).get("98:penalty").get("status"));
        assertEquals(1, recorded.size());
        assertEquals("penalty", recorded.get(0).columnId());
        assertFalse(recorded.get(0).rerun());

        // Rerun unlocked penalty column -> should record rerun=true
        String run2 = start(table, List.of(98L), List.of(col("penalty", "text", "违约金？")));
        assertEquals("done", awaitFinished(run2).get("status"));
        assertEquals(2, recorded.size());
        assertTrue(recorded.get(1).rerun());

        // Cancel a run, lock 'penalty' BEFORE resume() -> resume() must NOT overwrite 'penalty'
        model.rule = req -> "{\"answers\":["
                + Script.one("penalty", true, "{\"text\":\"人民币九百万元\"}", "违约金为人民币十万元", "第一条") + ","
                + Script.one("term", true, "{\"text\":\"一年\"}", "第一条 本合同适用中国法律", "第一条") + "]}";
        CountDownLatch gateIn = new CountDownLatch(1);
        CountDownLatch gateOut = new CountDownLatch(1);
        readHook = id -> {
            gateIn.countDown();
            try { gateOut.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        };
        String run3 = start(table, List.of(98L), List.of(
                col("penalty", "text", "违约金？"),
                col("term", "text", "期限？")));
        assertTrue(gateIn.await(5, TimeUnit.SECONDS));
        service.cancel(PLUGIN, PROJECT, run3);
        readHook = null;
        gateOut.countDown();
        assertEquals("cancelled", awaitFinished(run3).get("status"));

        // Lawyer locks penalty before resuming
        lockedKeys.add("98:penalty");
        model.questionsAsked.clear();
        service.resume(PLUGIN, PROJECT, USER, run3);
        assertEquals("done", awaitFinished(run3).get("status"));
        assertFalse(model.questionsAsked.contains("penalty"), "Resumed run must re-check locks and skip newly locked cell");
        assertTrue(model.questionsAsked.contains("term"), "Resumed run must still extract unlocked column");
        Map<String, Object> penaltyAfterResume = cellsOf(table).get("98:penalty");
        assertEquals("人民币十万元", ((Map<?, ?>) penaltyAfterResume.get("value")).get("text"),
                "Locked cell answer must not be overwritten on resume");
    }

    @Test
    @DisplayName("升级来的库里列 id 字段是 VARCHAR(2048)：启动修复改成 TEXT 后，超长列 id 清单的运行与继续都能落库（dev-board#2908）")
    void longColumnIdListsSaveOnAnUpgradedSchema() throws Exception {
        // 0.96.0 建的库：两列都是 length = 2048；之后实体改成 TEXT，ddl-auto: update 不改已有列的类型
        try (java.sql.Connection c = dataSource.getConnection(); java.sql.Statement st = c.createStatement()) {
            st.execute("ALTER TABLE extraction_run ALTER COLUMN columns_json SET DATA TYPE VARCHAR(2048)");
            st.execute("ALTER TABLE extraction_file ALTER COLUMN column_ids SET DATA TYPE VARCHAR(2048)");
        }
        ExtractionColumnTypeRepair repair = new ExtractionColumnTypeRepair(dataSource);
        List<String> widened = repair.repair();

        // 50 列 × 64 位 id：逗号连起来 3249 字，超过 2048
        List<Map<String, Object>> cols = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < ExtractionColumn.MAX_COLUMNS; i++) {
            String id = String.format("c%02d", i) + "x".repeat(61);
            ids.add(id);
            cols.add(col(id, "text", "问题 " + i + "？"));
        }
        String join = String.join(",", ids);
        assertEquals(3249, join.length());

        file(97, "long.docx", "第一条 本合同适用中国法律。\n");
        String table = table();
        java.util.Set<String> lockedKeys = new java.util.HashSet<>();
        service.setTabularAuditHook(new com.checkba.service.tabular.TabularAuditHook() {
            @Override
            public java.util.Set<String> lockedCellKeys(String pluginId, Long projectId, String tableRef, java.util.Collection<Long> fileIds) {
                return lockedKeys;
            }

            @Override
            public void onCellsExtracted(ExtractionRun run, Long fileId, List<ExtractedCellEvent> events) {
            }
        });
        CountDownLatch gateIn = new CountDownLatch(1);
        CountDownLatch gateOut = new CountDownLatch(1);
        readHook = id -> {
            gateIn.countDown();
            try { gateOut.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        };
        // ExtractionRunService.start 先存运行行（columns_json），再存文件行（column_ids）
        String runId = start(table, List.of(97L), cols);
        assertEquals(join, runs.findById(runId).orElseThrow().getColumnsJson());
        assertEquals(join, runFiles.findByRunIdOrderByIdAsc(runId).get(0).getColumnIds());
        assertTrue(gateIn.await(5, TimeUnit.SECONDS));
        service.cancel(PLUGIN, PROJECT, runId);
        readHook = null;
        gateOut.countDown();
        assertEquals("cancelled", awaitFinished(runId).get("status"));

        // 继续时锁住一列：文件行的 column_ids 改写成剩下 49 列（3184 字）
        lockedKeys.add("97:" + ids.get(0));
        service.resume(PLUGIN, PROJECT, USER, runId);
        // 假模型对 49 列都不作答，结局是 partial 还是 done 与本题无关；要的是继续时那次落库不报错
        assertNotEquals("failed", awaitFinished(runId).get("status"));
        String rest = String.join(",", ids.subList(1, ids.size()));
        assertEquals(3184, rest.length());
        assertEquals(rest, runFiles.findByRunIdOrderByIdAsc(runId).get(0).getColumnIds());

        assertEquals(List.of("extraction_run.columns_json", "extraction_file.column_ids"), widened);
        assertEquals(List.of(), repair.repair(), "already TEXT: the second pass changes nothing");
    }

    // ------------------------------------------------------------------ 删案卷（dev-board#3020）

    private long realCase() {
        service.setPresence(new com.checkba.service.ProjectPresence(projects, tx));
        com.checkba.model.entity.Project p = new com.checkba.model.entity.Project();
        p.setName("合成案卷");
        p.setProjectType("TEST");
        p.setListedCompanyName("合成公司");
        p.setTargetCompanyName("合成标的");
        p.setUserId(USER);
        return projects.saveAndFlush(p).getId();
    }

    /** 删案卷对 extraction_run 做的事：锁案卷行、清内容并结束、删案卷行，同一事务。 */
    private void deleteCase(long project) {
        new org.springframework.transaction.support.TransactionTemplate(tx).executeWithoutResult(s -> {
            projects.lockForImWrite(project).orElseThrow();
            em.createQuery(com.checkba.service.ProjectService.CLOSE_EXTRACTION_RUNS).setParameter("pid", project)
                    .setParameter("now", LocalDateTime.now()).executeUpdate();
            projects.deleteById(project);
        });
    }

    private Map<String, Object> bodyIn(long project, long fileId) {
        return bodyIn(project, fileId, filler(400, "供货"));
    }

    private Map<String, Object> bodyIn(long project, long fileId, String text) {
        file(fileId, "合成合同.docx", text).setProjectId(project);
        String table = (String) docService.create(PLUGIN, project, USER, "审阅表", "tabular-review.table").get("id");
        Map<String, Object> b = body(table, List.of(fileId), List.of(col("law", "text", "适用法律？")));
        b.put("tableInstructions", "合成的整表说明");
        return b;
    }

    private void assertClosedWithoutContent(String runId) {
        ExtractionRun r = runs.findById(runId).orElseThrow();
        assertEquals(ExtractionRun.CANCELLED, r.getStatus());
        assertNotNull(r.getFinishedAt());
        assertEquals("null null null null", r.getTableInstructions() + " " + r.getColumnsJson() + " " + r.getScopeJson() + " " + r.getError());
        assertEquals(0, runs.countByUserIdAndStatusIn(USER, ExtractionRunService.ACTIVE), "占着名额");
    }

    @Test
    @DisplayName("抽取跑到一半案卷被删：迟到的结果不把清空的内容写回来，也不再问模型；已经花的那一次照记")
    void aRunWhoseCaseIsDeletedMeanwhileStaysClosed() throws Exception {
        long project = realCase();
        model.gate = new CountDownLatch(1);
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 301L)).get("runId");
        long deadline = System.currentTimeMillis() + 10_000;
        while (model.calls.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        int asked = model.calls.get();
        assertTrue(asked > 0);
        assertNotNull(runs.findById(runId).orElseThrow().getTableInstructions());

        deleteCase(project);
        assertClosedWithoutContent(runId);
        Thread.sleep(600); // 过了合并落库的间隔，下一次计数会真的写
        model.gate.countDown();
        Map<?, ?> live = (Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "live");
        while (!live.isEmpty() && System.currentTimeMillis() < deadline + 10_000) Thread.sleep(20);
        assertTrue(live.isEmpty(), "运行还留在内存里");
        Thread.sleep(300);

        assertClosedWithoutContent(runId);
        assertTrue(model.calls.get() <= asked + ExtractionRunService.PER_RUN_CALLS, "案卷没了还在接着问：" + model.calls.get());
        assertTrue(usages.findAll().stream().filter(u -> runId.equals(u.getRunId())).count() >= asked, "已经花的没有记下");
    }

    @Test
    @DisplayName("案卷已删：新的抽取开不了，也不留下一行")
    void aRunCannotStartInADeletedCase() {
        long project = realCase();
        Map<String, Object> body = bodyIn(project, 302L);
        deleteCase(project);
        assertThrows(PluginBridgeException.class, () -> service.start(PLUGIN, project, USER, body));
        assertEquals(0, runs.count());
        assertEquals(0, model.calls.get());
    }

    @Test
    @DisplayName("点停止时案卷刚好被删：不把清空的内容写回来")
    void stoppingARunWhoseCaseIsDeletedWritesNothingBack() throws Exception {
        long project = realCase();
        model.gate = new CountDownLatch(1);
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 303L)).get("runId");
        // 等到模型那一次已经在途：再早一点，后台自己就会发现案卷没了先停下
        long deadline = System.currentTimeMillis() + 10_000;
        while (model.calls.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertTrue(model.calls.get() > 0);
        deleteCase(project);
        service.cancel(PLUGIN, project, runId);
        assertClosedWithoutContent(runId);
    }

    /** 等到后台把这次运行从内存里移走。 */
    private boolean leftMemory() throws InterruptedException {
        Map<?, ?> live = (Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "live");
        long deadline = System.currentTimeMillis() + 10_000;
        while (!live.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5);
        return live.isEmpty();
    }

    @Test
    @DisplayName("点停止时案卷已被删、后台另一次调用先发现并停下了运行：不报「状态不对」，也不写回内容")
    void stoppingARunTheBackgroundAlreadyStoppedForADeletedCaseIsNotAnError() throws Exception {
        long project = realCase();
        CountDownLatch deleted = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger asking = new java.util.concurrent.atomic.AtomicInteger();
        service.setPresence(new com.checkba.service.ProjectPresence(projects, tx) {
            @Override
            public boolean exists(Long projectId) {
                // 第一次调用放行（卡在模型里），其余的等案卷删掉再核对
                if (Thread.currentThread().getName().startsWith("extraction-call") && asking.getAndIncrement() > 0) {
                    try {
                        deleted.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.exists(projectId);
            }
        });
        model.gate = new CountDownLatch(1);
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 304L)).get("runId");
        long deadline = System.currentTimeMillis() + 10_000;
        while ((model.calls.get() == 0 || asking.get() < 2) && System.currentTimeMillis() < deadline) Thread.sleep(10);
        assertEquals(1, model.calls.get());
        deleteCase(project);
        deleted.countDown();
        assertTrue(leftMemory(), "后台没有停下");

        service.cancel(PLUGIN, project, runId);
        assertClosedWithoutContent(runId);
    }

    @Test
    @DisplayName("点停止时运行刚好跑完、案卷也刚好被删：不报「状态不对」，也不写回内容")
    void stoppingARunThatIsFinishingInADeletedCaseIsNotAnError() throws Exception {
        long project = realCase();
        CountDownLatch finishing = new CountDownLatch(1);
        service.setPresence(new com.checkba.service.ProjectPresence(projects, tx) {
            @Override
            public <T> T write(Long projectId, T gone, java.util.function.Supplier<T> body) {
                Map<?, ?> live = (Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "live");
                Object ctx = live.values().stream().findFirst().orElse(null);
                if (ctx != null && !((ExtractionRun) org.springframework.test.util.ReflectionTestUtils.getField(ctx, "run")).isActive()) {
                    // 内存里已经跑完、还没落库：等「停止」把它从内存里拿走再接着写
                    finishing.countDown();
                    try {
                        leftMemory();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.write(projectId, gone, body);
            }
        });
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 305L)).get("runId");
        assertTrue(finishing.await(20, TimeUnit.SECONDS), "没有跑到收尾");
        deleteCase(project);

        service.cancel(PLUGIN, project, runId);
        assertClosedWithoutContent(runId);
    }

    @Test
    @DisplayName("重启收尾读到运行之后案卷才被删：不把清空的内容写回来")
    void recoveryDoesNotBringBackTheContentOfADeletedCase() {
        long project = realCase();
        ExtractionRun r = activeRunNotInMemory(project);
        ExtractionRunRepository hooked = Mockito.mock(ExtractionRunRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runs));
        Mockito.doAnswer(inv -> {
            List<ExtractionRun> read = runs.findByStatusIn(inv.getArgument(0));
            deleteCase(project);
            return read;
        }).when(hooked).findByStatusIn(any());
        ExtractionRunService restarted = newService(hooked, cells, cost);
        restarted.setPresence(new com.checkba.service.ProjectPresence(projects, tx));
        try {
            restarted.recoverInterrupted();
        } finally {
            restarted.shutdown();
        }
        assertClosedWithoutContent(r.getId());
    }

    // ------------------------------------------------------------------ 只删一张审阅表（dev-board#3020）

    @Test
    @DisplayName("删一张审阅表：花了多少照样算得出，内容清空；没跑完的结束，不占名额；运行编号查不到也继续不了；别的表不动")
    void deletingATableKeepsWhatItCost() throws Exception {
        file(310, "a.docx", "本合同适用香港法律。\n");
        String table = table(), other = table();
        String gone = start(table, List.of(310L), List.of(col("law", "text", "适用法律？")));
        awaitFinished(gone);
        String stays = start(other, List.of(310L), List.of(col("law", "text", "适用法律？")));
        awaitFinished(stays);
        ExtractionRun open = activeRunNotInMemory(PROJECT);
        open.setTableRef(table);
        runs.save(open);
        ExtractionCostService.Rate rate = new ExtractionCostService.Rate("byok", "USD", 1.0);
        LocalDateTime later = LocalDateTime.now().plusHours(2);
        Object before = cost.settledCents(gone, rate, later);
        assertNotNull(before);

        docService.delete(PLUGIN, PROJECT, table);

        assertEquals(before, cost.settledCents(gone, rate, later));
        assertClosedWithoutContent(open.getId());
        for (String id : List.of(gone, open.getId())) {
            assertEquals("not_found", assertThrows(PluginBridgeException.class, () -> service.status(PLUGIN, PROJECT, id)).code());
            assertEquals("not_found", assertThrows(PluginBridgeException.class, () -> service.resume(PLUGIN, PROJECT, USER, id)).code());
        }
        assertNotNull(runs.findById(stays).orElseThrow().getColumnsJson());
        assertEquals(1, cells.count());
        assertEquals(stays, ((Map<?, ?>) service.status(PLUGIN, PROJECT, stays).get("run")).get("id"));
    }

    @Test
    @DisplayName("抽取跑到一半删掉审阅表：迟到的结果不写回内容和格子，已经花的那一次照记")
    void aRunWhoseTableIsDeletedMeanwhileStaysClosed() throws Exception {
        long project = realCase();
        model.gate = new CountDownLatch(1);
        Map<String, Object> body = bodyIn(project, 311L);
        String runId = (String) service.start(PLUGIN, project, USER, body).get("runId");
        long deadline = System.currentTimeMillis() + 10_000;
        while (model.calls.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        int asked = model.calls.get();
        assertTrue(asked > 0);

        docService.delete(PLUGIN, project, (String) body.get("tableId"));
        assertClosedWithoutContent(runId);
        Thread.sleep(600); // 过了合并落库的间隔，下一次计数会真的写
        model.gate.countDown();
        while (usages.findByRunId(runId).size() < asked && System.currentTimeMillis() < deadline + 10_000) Thread.sleep(20);
        Thread.sleep(300);

        assertClosedWithoutContent(runId);
        assertEquals(0, cells.count());
        assertTrue(usages.findByRunId(runId).size() >= asked, "已经花的没有记下");
    }

    @Test
    @DisplayName("停止时刚读到运行，审阅表就被删：不把清空的内容写回来")
    void stoppingARunWhoseTableIsDeletedWritesNothingBack() {
        long project = realCase();
        ExtractionRun r = activeRunNotInMemory(project);
        ExtractionRunRepository hooked = Mockito.mock(ExtractionRunRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runs));
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        Mockito.doAnswer(inv -> {
            java.util.Optional<ExtractionRun> read = runs.findById(inv.getArgument(0));
            if (reads.incrementAndGet() == 2) docService.delete(PLUGIN, project, r.getTableRef());
            return read;
        }).when(hooked).findById(anyString());
        ExtractionRunService other = newService(hooked, cells, cost);
        other.setPresence(new com.checkba.service.ProjectPresence(projects, tx));
        try {
            other.cancel(PLUGIN, project, r.getId());
        } finally {
            other.shutdown();
        }
        assertEquals(2, reads.get());
        assertClosedWithoutContent(r.getId());
    }

    @Test
    @DisplayName("开始抽取的检查之后审阅表才被删：开不了，也不留下一行")
    void aRunCannotStartOnATableDeletedMeanwhile() {
        long project = realCase();
        Map<String, Object> body = bodyIn(project, 312L);
        ExtractionRunRepository hooked = Mockito.mock(ExtractionRunRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runs));
        Mockito.doAnswer(inv -> {
            docService.delete(PLUGIN, project, (String) body.get("tableId"));
            return 0L;
        }).when(hooked).countByUserIdAndStatusIn(any(), any());
        ExtractionRunService other = newService(hooked, cells, cost);
        other.setPresence(new com.checkba.service.ProjectPresence(projects, tx));
        try {
            PluginBridgeException refused = assertThrows(PluginBridgeException.class, () -> other.start(PLUGIN, project, USER, body));
            assertEquals("not_found", refused.code());
            assertTrue(refused.getMessage().contains("文档"), "案卷还在，不能说项目不存在: " + refused.getMessage());
        } finally {
            other.shutdown();
        }
        assertEquals(0, runs.count());
        assertEquals(0, model.calls.get());
    }

    @Test
    @DisplayName("删审阅表先等正在写这个案卷的那一次写完")
    void deletingATableWaitsForWhoeverIsWritingToTheCase() throws Exception {
        long project = realCase();
        String table = (String) docService.create(PLUGIN, project, USER, "审阅表", "tabular-review.table").get("id");
        var presence = new com.checkba.service.ProjectPresence(projects, tx);
        CountDownLatch writing = new CountDownLatch(1), written = new CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var writer = pool.submit(() -> presence.write(project, null, () -> {
                writing.countDown();
                try { return written.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { throw new IllegalStateException(e); }
            }));
            assertTrue(writing.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var deletion = pool.submit(() -> docService.delete(PLUGIN, project, table));
            assertThrows(java.util.concurrent.TimeoutException.class, () -> deletion.get(400, java.util.concurrent.TimeUnit.MILLISECONDS));
            written.countDown();
            writer.get(5, java.util.concurrent.TimeUnit.SECONDS);
            deletion.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            written.countDown();
            pool.shutdownNow();
        }
    }

    /** 库里还在进行、内存里没有的一次运行（上一次启动留下的）。 */
    private ExtractionRun activeRunNotInMemory(long project) {
        ExtractionRun r = new ExtractionRun();
        r.setId("01DELETEDCASERUN0000000000");
        r.setPluginId(PLUGIN);
        r.setProjectId(project);
        r.setTableRef((String) docService.create(PLUGIN, project, USER, "审阅表", "tabular-review.table").get("id"));
        r.setUserId(USER);
        r.setLanguage("zh-CN");
        r.setStatus(ExtractionRun.RUNNING);
        r.setTableInstructions("合成的整表说明");
        r.setColumnsJson("law");
        r.setError("合成的报错");
        r.setCreatedAt(LocalDateTime.now());
        return runs.save(r);
    }

    @Test
    @DisplayName("停一个不在内存里的运行，刚读到它案卷就被删：不把清空的内容写回来")
    void stoppingARunNotInMemoryWritesNothingBackToADeletedCase() {
        long project = realCase();
        ExtractionRun r = activeRunNotInMemory(project);
        ExtractionRunRepository hooked = Mockito.mock(ExtractionRunRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runs));
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        Mockito.doAnswer(inv -> {
            java.util.Optional<ExtractionRun> read = runs.findById(inv.getArgument(0));
            if (reads.incrementAndGet() == 2) deleteCase(project);
            return read;
        }).when(hooked).findById(anyString());
        ExtractionRunService other = newService(hooked, cells, cost);
        other.setPresence(new com.checkba.service.ProjectPresence(projects, tx));
        try {
            other.cancel(PLUGIN, project, r.getId());
        } finally {
            other.shutdown();
        }
        assertEquals(2, reads.get());
        assertClosedWithoutContent(r.getId());
    }

    @Test
    @DisplayName("以前删掉的案卷留下的进行中运行：重启时结束，不再占着名额")
    void recoveryEndsARunWhoseCaseWentLongAgo() {
        long project = realCase();
        ExtractionRun r = activeRunNotInMemory(project);
        projects.deleteById(project);

        service.recoverInterrupted();

        assertEquals(ExtractionRun.INTERRUPTED, runs.findById(r.getId()).orElseThrow().getStatus());
        assertEquals(0, runs.countByUserIdAndStatusIn(USER, ExtractionRunService.ACTIVE), "占着名额");
    }

    @Test
    @DisplayName("没能开始的运行，案卷也刚被删：不把清空的内容写回来")
    void aFailedStartWritesNothingBackToADeletedCase() {
        long project = realCase();
        Map<String, Object> body = bodyIn(project, 304L);
        ExtractionCellRepository hooked = Mockito.mock(ExtractionCellRepository.class, org.mockito.AdditionalAnswers.delegatesTo(cells));
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean(true);
        Mockito.doAnswer(inv -> {
            if (once.getAndSet(false)) {
                // 这次写库拿着案卷行，删除要等它回滚完才进得来；在同一个事务里删会被一起回滚掉
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCompletion(int status) {
                                java.util.concurrent.CompletableFuture.runAsync(() -> deleteCase(project)).join();
                            }
                        });
                throw new IllegalStateException("合成的写库失败");
            }
            return cells.saveAll(inv.<List<ExtractionCell>>getArgument(0));
        }).when(hooked).saveAll(any());
        ExtractionRunService other = newService(runs, hooked, cost);
        other.setPresence(new com.checkba.service.ProjectPresence(projects, tx));
        try {
            assertThrows(IllegalStateException.class, () -> other.start(PLUGIN, project, USER, body));
        } finally {
            other.shutdown();
        }
        assertClosedWithoutContent(runs.findAll().get(0).getId());
    }

    @Test
    @DisplayName("最后一步才发现案卷已删：不发「抽取完成」的通知")
    void aRunOfADeletedCaseIsNotAnnounced() throws Exception {
        long project = realCase();
        com.checkba.service.tabular.TabularAuditHook hook = Mockito.mock(com.checkba.service.tabular.TabularAuditHook.class);
        service.setTabularAuditHook(hook);
        model.rule = req -> {
            deleteCase(project);
            return req.answer("law", false, "null", "", "");
        };
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 305L, "本合同适用香港法律。\n")).get("runId");
        Map<?, ?> live = (Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "live");
        long deadline = System.currentTimeMillis() + 10_000;
        while (!live.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertTrue(live.isEmpty(), "运行还留在内存里");
        Thread.sleep(200);
        assertEquals(1, model.calls.get());
        Mockito.verify(hook, Mockito.never()).onRunCompleted(any());
        assertClosedWithoutContent(runId);
    }

    @Test
    @DisplayName("顺带的计数没写成：已经答完的那次调用不重问，结果照样写出")
    void aCountThatCouldNotBeSavedDoesNotAskTheModelAgain() throws Exception {
        file(306, "a.docx", "本合同适用香港法律。\n");
        ExtractionRunRepository hooked = Mockito.mock(ExtractionRunRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runs));
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
        Mockito.doAnswer(inv -> {
            if (armed.getAndSet(false)) {
                refused.incrementAndGet();
                throw new IllegalStateException("合成的写库失败");
            }
            return runs.save(inv.<ExtractionRun>getArgument(0));
        }).when(hooked).save(any(ExtractionRun.class));
        model.rule = req -> {
            try {
                Thread.sleep(ExtractionRunService.FLUSH_MS + 100); // 过了合并落库的间隔，下一次计数会真的写
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            armed.set(true);
            return req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        };
        service.shutdown();
        service = newService(hooked, cells, cost);
        String table = table();
        String runId = start(table, List.of(306L), List.of(col("law", "text", "适用法律？")));
        assertEquals("done", awaitFinished(runId).get("status"));
        assertEquals(1, refused.get());
        assertEquals(1, model.calls.get());
        assertEquals("clause", cellsOf(table).get("306:law").get("basis"));
    }

    /** 真删案卷时对抽取做的全部事：另外还删掉格子、文件行与列。 */
    private void deleteCaseWithItsTables(long project) {
        new org.springframework.transaction.support.TransactionTemplate(tx).executeWithoutResult(s -> {
            projects.lockForImWrite(project).orElseThrow();
            em.flush();
            for (String rows : List.of("ExtractionFile", "ExtractionRunColumn")) {
                em.createQuery("delete from " + rows + " e where e.runId in (select r.id from ExtractionRun r where r.projectId = :pid)")
                        .setParameter("pid", project).executeUpdate();
            }
            em.createQuery("delete from ExtractionCell c where c.projectId = :pid").setParameter("pid", project).executeUpdate();
            em.createQuery(com.checkba.service.ProjectService.CLOSE_EXTRACTION_RUNS).setParameter("pid", project)
                    .setParameter("now", LocalDateTime.now()).executeUpdate();
            projects.deleteById(project);
        });
    }

    private void assertNoContentLeft() {
        assertEquals("cells 0, files 0, columns 0",
                "cells " + cells.count() + ", files " + runFiles.count() + ", columns " + runColumns.count());
    }

    private Map<?, ?> live() {
        return (Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "live");
    }

    private void awaitNothingLive() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!live().isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertTrue(live().isEmpty(), "运行还留在内存里");
        Thread.sleep(200);
    }

    /** 长合同开跑，等到能同时发的都已在途；返回已经问了几次。 */
    private int askedAndWaiting(long project, long fileId) throws InterruptedException {
        model.gate = new CountDownLatch(1);
        service.start(PLUGIN, project, USER, bodyIn(project, fileId, filler(1200, "供货")));
        long deadline = System.currentTimeMillis() + 10_000;
        while (model.calls.get() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10);
        Thread.sleep(200);
        assertTrue(model.calls.get() > 0);
        return model.calls.get();
    }

    @Test
    @DisplayName("案卷删除后收到通知：内存里的运行立刻停下，别的案卷照常；不再问模型，不留内容（dev-board#3032）")
    void deletingTheCaseStopsItsRunAndNoOther() throws Exception {
        long project = realCase();
        long other = realCase();
        int asked = askedAndWaiting(project, 311L);
        deleteCaseWithItsTables(project);

        service.onProjectDeleted(new com.checkba.service.ProjectService.ProjectDeletedEvent(other));
        assertEquals(1, live().size(), "删的是别的案卷");
        service.onProjectDeleted(new com.checkba.service.ProjectService.ProjectDeletedEvent(project));
        assertTrue(live().isEmpty(), "运行还留在内存里");

        model.gate.countDown();
        Thread.sleep(500);
        assertEquals(asked, model.calls.get());
        assertNoContentLeft();
    }

    @Test
    @DisplayName("案卷被删而没有通知（云端清理）：在途的答完就停，不再问模型，不留内容（dev-board#3032）")
    void aRunAsksNothingMoreOnceItsCaseIsGone() throws Exception {
        long project = realCase();
        int asked = askedAndWaiting(project, 312L);
        deleteCaseWithItsTables(project);
        model.gate.countDown();
        awaitNothingLive();
        assertEquals(asked, model.calls.get());
        assertNoContentLeft();
    }

    @Test
    @DisplayName("最后一次回答时案卷被删：答案不写成格子，也不记审阅动态（dev-board#3032）")
    void theLastAnswerIsNotWrittenIntoADeletedCase() throws Exception {
        long project = realCase();
        com.checkba.service.tabular.TabularAuditHook hook = Mockito.mock(com.checkba.service.tabular.TabularAuditHook.class);
        service.setTabularAuditHook(hook);
        model.rule = req -> {
            deleteCaseWithItsTables(project);
            return req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        };
        service.start(PLUGIN, project, USER, bodyIn(project, 313L, "本合同适用香港法律。\n"));
        awaitNothingLive();
        assertEquals(1, model.calls.get());
        assertNoContentLeft();
        Mockito.verify(hook, Mockito.never()).onCellsExtracted(any(), any(), any());
    }

    @Test
    @DisplayName("写格子的同时删案卷：删除等这次写完再一起删，不留内容（dev-board#3032）")
    void cellsBeingWrittenGoWithTheCase() throws Exception {
        long project = realCase();
        ExtractionCellRepository hooked = Mockito.mock(ExtractionCellRepository.class, org.mockito.AdditionalAnswers.delegatesTo(cells));
        java.util.concurrent.atomic.AtomicBoolean answered = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Thread> deletion = new java.util.concurrent.atomic.AtomicReference<>();
        Mockito.doAnswer(inv -> {
            if (answered.getAndSet(false)) {
                Thread t = new Thread(() -> deleteCaseWithItsTables(project));
                deletion.set(t);
                t.start();
                t.join(300); // 没有锁就在这里删完了；有锁就等着这次写完
            }
            return cells.saveAll(inv.<List<ExtractionCell>>getArgument(0));
        }).when(hooked).saveAll(any());
        model.rule = req -> {
            answered.set(true);
            return req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        };
        service.shutdown();
        service = newService(runs, hooked, cost);
        service.setPresence(new com.checkba.service.ProjectPresence(projects, tx));
        service.start(PLUGIN, project, USER, bodyIn(project, 314L, "本合同适用香港法律。\n"));
        awaitNothingLive();
        assertNotNull(deletion.get());
        deletion.get().join(5_000);
        assertFalse(projects.existsById(project), "案卷没删成");
        assertNoContentLeft();
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"run", "columns", "files"})
    @DisplayName("开跑写到一半案卷被删：开不了，不留内容，也不问模型（dev-board#3032）")
    void aRunWhoseCaseIsDeletedWhileItStartsLeavesNothing(String after) {
        long project = realCase();
        Map<String, Object> body = bodyIn(project, 315L);
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean(true);
        Runnable delete = () -> {
            if (once.getAndSet(false)) deleteCaseWithItsTables(project);
        };
        ExtractionRunRepository runRepo = Mockito.mock(ExtractionRunRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runs));
        ExtractionRunColumnRepository columnRepo = Mockito.mock(ExtractionRunColumnRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runColumns));
        ExtractionFileRepository fileRows = Mockito.mock(ExtractionFileRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runFiles));
        if (after.equals("run")) {
            Mockito.doAnswer(inv -> {
                ExtractionRun saved = runs.saveAndFlush(inv.<ExtractionRun>getArgument(0));
                delete.run();
                return saved;
            }).when(runRepo).save(any(ExtractionRun.class));
        } else if (after.equals("columns")) {
            Mockito.doAnswer(inv -> {
                Object saved = runColumns.saveAllAndFlush(inv.<List<com.checkba.model.entity.ExtractionRunColumn>>getArgument(0));
                delete.run();
                return saved;
            }).when(columnRepo).saveAll(any());
        } else {
            Mockito.doAnswer(inv -> {
                Object saved = runFiles.saveAllAndFlush(inv.<List<com.checkba.model.entity.ExtractionFile>>getArgument(0));
                delete.run();
                return saved;
            }).when(fileRows).saveAll(any());
        }
        ExtractionRunService other = new ExtractionRunService(runRepo, fileRows, cells, usages, columnRepo, fileRepo, reader, factory,
                tokenUsageService, hosts, docService, cost, 2);
        other.setPresence(new com.checkba.service.ProjectPresence(projects, tx));
        try {
            assertEquals("not_found", assertThrows(PluginBridgeException.class, () -> other.start(PLUGIN, project, USER, body)).code());
        } finally {
            other.shutdown();
        }
        assertNoContentLeft();
        assertEquals(0, model.calls.get());
        assertClosedWithoutContent(runs.findAll().get(0).getId());
    }

    @Test
    @DisplayName("点了继续、格子还没标上时案卷被删：不把格子写回来，不问模型（dev-board#3032）")
    void aRunWhoseCaseIsDeletedWhileItResumesLeavesNothing() throws Exception {
        long project = realCase();
        service.confirmThreshold = 1;
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 317L)).get("runId");
        long deadline = System.currentTimeMillis() + 10_000;
        while (!ExtractionRun.AWAITING_CONFIRMATION.equals(runs.findById(runId).orElseThrow().getStatus())
                && System.currentTimeMillis() < deadline) Thread.sleep(20);
        service.cancel(PLUGIN, project, runId);
        com.checkba.service.tabular.TabularAuditHook hook = Mockito.mock(com.checkba.service.tabular.TabularAuditHook.class);
        when(hook.lockedCellKeys(any(), Mockito.anyLong(), any(), any())).thenAnswer(inv -> {
            deleteCaseWithItsTables(project);
            return java.util.Set.of();
        });
        service.setTabularAuditHook(hook);
        assertEquals("not_found", assertThrows(PluginBridgeException.class, () -> service.resume(PLUGIN, project, USER, runId)).code());
        Mockito.verify(hook).lockedCellKeys(any(), Mockito.anyLong(), any(), any());
        assertTrue(live().isEmpty());
        assertNoContentLeft();
        assertEquals(0, model.calls.get());
    }

    @Test
    @DisplayName("等确认时案卷被删：确认不了也继续不了，不问模型（dev-board#3032）")
    void aRunOfADeletedCaseCannotBeConfirmedOrResumed() throws Exception {
        long project = realCase();
        service.confirmThreshold = 1;
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 316L)).get("runId");
        long deadline = System.currentTimeMillis() + 10_000;
        while (!ExtractionRun.AWAITING_CONFIRMATION.equals(runs.findById(runId).orElseThrow().getStatus())
                && System.currentTimeMillis() < deadline) Thread.sleep(20);
        deleteCaseWithItsTables(project);
        assertEquals("not_found", assertThrows(PluginBridgeException.class, () -> service.confirm(PLUGIN, project, USER, runId)).code());
        assertEquals("not_found", assertThrows(PluginBridgeException.class, () -> service.resume(PLUGIN, project, USER, runId)).code());
        Thread.sleep(200);
        assertEquals(0, model.calls.get());
        assertNoContentLeft();
    }

    /** 没锁案卷行、或锁住之后没核对审阅表还在（dev-board#3020）就写进库的调用。服务自己不开事务，只有锁住案卷行的那段在事务里。 */
    private final List<String> unlocked = Collections.synchronizedList(new ArrayList<>());
    private final ThreadLocal<Boolean> tableChecked = ThreadLocal.withInitial(() -> false);

    private boolean caseLockedAndTableChecked() {
        return org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive() && tableChecked.get();
    }

    /** 记下这个事务里核对过审阅表；事务一结束就不算数。 */
    private PluginDocService watchedDocs() {
        PluginDocService docs = Mockito.mock(PluginDocService.class, org.mockito.AdditionalAnswers.delegatesTo(docService));
        Mockito.doAnswer(inv -> {
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                tableChecked.set(true);
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override public void afterCompletion(int status) { tableChecked.remove(); }
                        });
            }
            return docService.exists(inv.getArgument(0));
        }).when(docs).exists(any());
        return docs;
    }

    private <R> R watched(Class<R> type, R real) {
        org.mockito.stubbing.Answer<Object> pass = org.mockito.AdditionalAnswers.delegatesTo(real);
        return Mockito.mock(type, inv -> {
            if (java.util.Set.of("save", "saveAll", "saveAndFlush", "saveAllAndFlush").contains(inv.getMethod().getName())
                    && !caseLockedAndTableChecked()) {
                unlocked.add(type.getSimpleName() + " " + java.util.Arrays.stream(new Throwable().getStackTrace())
                        .filter(f -> f.getClassName().startsWith(ExtractionRunService.class.getName()))
                        .map(f -> f.getMethodName() + ":" + f.getLineNumber()).findFirst().orElse("?"));
            }
            return pass.answer(inv);
        });
    }

    private void useRepositories(ExtractionRunRepository runRepo, ExtractionFileRepository fileRows, ExtractionCellRepository cellRepo) {
        service.shutdown();
        service = new ExtractionRunService(runRepo, fileRows, cellRepo, usages, watched(ExtractionRunColumnRepository.class, runColumns),
                fileRepo, reader, factory, tokenUsageService, hosts, watchedDocs(), cost, 2);
        service.windowTokens = 2_000;
        service.backoffMs = 1;
    }

    private long watchedCase() {
        useRepositories(watched(ExtractionRunRepository.class, runs), watched(ExtractionFileRepository.class, runFiles),
                watched(ExtractionCellRepository.class, cells));
        return realCase();
    }

    private void assertAllWrittenUnderTheCaseLock(String runId, String status) {
        assertEquals(status, runs.findById(runId).orElseThrow().getStatus());
        assertEquals(List.of(), unlocked);
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.CsvSource({"answered, done", "unreadable, partial", "out of balance, partial"})
    @DisplayName("跑完、文件读不出、余额用完：每一次写库都锁着案卷行（dev-board#3032）")
    void everyWriteOfARunHoldsTheCase(String how, String status) throws Exception {
        long project = watchedCase();
        model.rule = req -> {
            if (how.equals("out of balance")) throw new IllegalStateException("insufficient balance");
            return req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        };
        Map<String, Object> body = bodyIn(project, 321L, "本合同适用香港法律。\n");
        if (how.equals("unreadable")) texts.remove(321L);
        if (how.equals("out of balance")) {
            // 停下时总有几份还没轮到：它们的格子和文件行也要一起收尾
            List<String> many = new ArrayList<>(List.of("321"));
            for (long id = 3211L; id < 3219L; id++) {
                file(id, "合成" + id + ".docx", "本合同适用香港法律。\n").setProjectId(project);
                many.add(String.valueOf(id));
            }
            body.put("files", many);
        }
        List<Boolean> noted = Collections.synchronizedList(new ArrayList<>());
        com.checkba.service.tabular.TabularAuditHook hook = Mockito.mock(com.checkba.service.tabular.TabularAuditHook.class);
        Mockito.doAnswer(inv -> noted.add(caseLockedAndTableChecked()))
                .when(hook).onCellsExtracted(any(), any(), any());
        service.setTabularAuditHook(hook);
        String runId = (String) service.start(PLUGIN, project, USER, body).get("runId");
        awaitNothingLive();
        assertAllWrittenUnderTheCaseLock(runId, status);
        if (how.equals("answered")) assertEquals(List.of(true), noted, "审阅动态也要锁着案卷行、核对过审阅表再记");
        if (how.equals("out of balance")) {
            ExtractionRun run = runs.findById(runId).orElseThrow();
            assertTrue(run.getFilesTotal() == 9 && run.getFilesDone() < 9, "没有剩下没读的，这条就没测到收尾");
        }
    }

    @Test
    @DisplayName("停下正在跑的：每一次写库都锁着案卷行（dev-board#3032）")
    void stoppingALiveRunHoldsTheCase() throws Exception {
        long project = watchedCase();
        askedAndWaiting(project, 322L);
        String runId = runs.findAll().get(0).getId();
        service.cancel(PLUGIN, project, runId);
        assertAllWrittenUnderTheCaseLock(runId, ExtractionRun.CANCELLED);
        assertEquals(com.checkba.model.entity.ExtractionFile.CANCELLED, runFiles.findByRunIdOrderByIdAsc(runId).get(0).getStatus());
        assertEquals("not_read", cells.findAll().get(0).getBasis());
    }

    /** 上一次启动留下的运行，带一份没读完的文件和一个没答的格子。 */
    private String leftOverRun(long project) {
        ExtractionRun r = activeRunNotInMemory(project);
        com.checkba.model.entity.ExtractionFile row = new com.checkba.model.entity.ExtractionFile();
        row.setRunId(r.getId());
        row.setFileId(323L);
        row.setStatus(com.checkba.model.entity.ExtractionFile.RUNNING);
        row.setColumnIds("law");
        runFiles.save(row);
        ExtractionCell cell = new ExtractionCell();
        cell.setPluginId(PLUGIN);
        cell.setProjectId(project);
        cell.setTableRef(r.getTableRef());
        cell.setFileId(323L);
        cell.setColumnId("law");
        cell.setRunId(r.getId());
        cell.setStatus(ExtractionCell.PENDING);
        cell.setSeq(1L);
        cell.setUpdatedAt(LocalDateTime.now());
        cells.save(cell);
        return r.getId();
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cancelled", "interrupted"})
    @DisplayName("停下不在内存里的、重启收尾：每一次写库都锁着案卷行（dev-board#3032）")
    void endingARunLeftFromBeforeHoldsTheCase(String status) {
        long project = watchedCase();
        String runId = leftOverRun(project);
        if (status.equals(ExtractionRun.CANCELLED)) service.cancel(PLUGIN, project, runId);
        else service.recoverInterrupted();
        assertAllWrittenUnderTheCaseLock(runId, status);
        assertEquals(com.checkba.model.entity.ExtractionFile.CANCELLED, runFiles.findByRunIdOrderByIdAsc(runId).get(0).getStatus());
        assertEquals("not_read", cells.findAll().get(0).getBasis());
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"file deleted", "all locked", "one file locked"})
    @DisplayName("继续时文件已删、列已锁：每一次写库都锁着案卷行（dev-board#3032）")
    void resumingHoldsTheCase(String how) throws Exception {
        long project = watchedCase();
        service.confirmThreshold = 1;
        Map<String, Object> body = bodyIn(project, 324L);
        file(325L, "合成合同二.docx", filler(400, "供货")).setProjectId(project);
        body.put("files", List.of("324", "325"));
        String runId = (String) service.start(PLUGIN, project, USER, body).get("runId");
        long deadline = System.currentTimeMillis() + 10_000;
        while (!ExtractionRun.AWAITING_CONFIRMATION.equals(runs.findById(runId).orElseThrow().getStatus())
                && System.currentTimeMillis() < deadline) Thread.sleep(20);
        service.cancel(PLUGIN, project, runId);
        unlocked.clear();
        if (how.equals("file deleted")) files.get(324L).setIsDeleted(true);
        else {
            com.checkba.service.tabular.TabularAuditHook hook = Mockito.mock(com.checkba.service.tabular.TabularAuditHook.class);
            when(hook.lockedCellKeys(any(), Mockito.anyLong(), any(), any()))
                    .thenReturn(how.equals("all locked") ? java.util.Set.of("324:law", "325:law") : java.util.Set.of("324:law"));
            service.setTabularAuditHook(hook);
        }
        if (how.equals("all locked")) {
            assertEquals("invalid_state", assertThrows(PluginBridgeException.class,
                    () -> service.resume(PLUGIN, project, USER, runId)).code());
        } else {
            service.resume(PLUGIN, project, USER, runId);
            deadline = System.currentTimeMillis() + 10_000;
            while (!ExtractionRun.AWAITING_CONFIRMATION.equals(runs.findById(runId).orElseThrow().getStatus())
                    && System.currentTimeMillis() < deadline) Thread.sleep(20);
        }
        assertEquals(List.of(), unlocked);
        assertEquals(how.equals("file deleted") ? com.checkba.model.entity.ExtractionFile.FAILED : com.checkba.model.entity.ExtractionFile.DONE,
                runFiles.findByRunIdOrderByIdAsc(runId).get(0).getStatus());
    }

    @Test
    @DisplayName("没能开始的运行收尾：每一次写库都锁着案卷行（dev-board#3032）")
    void aFailedStartHoldsTheCase() {
        ExtractionCellRepository broken = watched(ExtractionCellRepository.class, cells);
        java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
        ExtractionCellRepository once = Mockito.mock(ExtractionCellRepository.class, org.mockito.AdditionalAnswers.delegatesTo(broken));
        Mockito.doAnswer(inv -> {
            Object saved = broken.saveAll(inv.<List<ExtractionCell>>getArgument(0));
            if (first.getAndSet(false)) throw new IllegalStateException("合成的写库失败");
            return saved;
        }).when(once).saveAll(any());
        useRepositories(watched(ExtractionRunRepository.class, runs), watched(ExtractionFileRepository.class, runFiles), once);
        long project = realCase();
        Map<String, Object> body = bodyIn(project, 326L);
        assertThrows(IllegalStateException.class, () -> service.start(PLUGIN, project, USER, body));
        assertAllWrittenUnderTheCaseLock(runs.findAll().get(0).getId(), ExtractionRun.FAILED);
    }

    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"answer", "end"})
    @DisplayName("答案或最终状态刚写完案卷就被删：文件行不会再写回来（dev-board#3032）")
    void theFileRowDoesNotOutliveTheCase(String after) throws Exception {
        java.util.concurrent.atomic.AtomicBoolean armed = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicLong project = new java.util.concurrent.atomic.AtomicLong();
        Runnable deleteRightAfter = () -> {
            if (!armed.getAndSet(false)) return;
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            java.util.concurrent.CompletableFuture.runAsync(() -> deleteCaseWithItsTables(project.get())).join();
                        }
                    });
        };
        ExtractionRunRepository runRepo = Mockito.mock(ExtractionRunRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runs));
        ExtractionCellRepository cellRepo = Mockito.mock(ExtractionCellRepository.class, org.mockito.AdditionalAnswers.delegatesTo(cells));
        if (after.equals("answer")) {
            Mockito.doAnswer(inv -> {
                List<ExtractionCell> rows = inv.getArgument(0);
                if (rows.stream().anyMatch(c -> c.getBasis() != null)) deleteRightAfter.run();
                return cells.saveAll(rows);
            }).when(cellRepo).saveAll(any());
        } else {
            Mockito.doAnswer(inv -> {
                ExtractionRun r = inv.getArgument(0);
                if (ExtractionRun.DONE.equals(r.getStatus())) deleteRightAfter.run();
                return runs.save(r);
            }).when(runRepo).save(any(ExtractionRun.class));
        }
        useRepositories(runRepo, runFiles, cellRepo);
        project.set(realCase());
        model.rule = req -> req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        service.start(PLUGIN, project.get(), USER, bodyIn(project.get(), 327L, "本合同适用香港法律。\n"));
        awaitNothingLive();
        assertFalse(armed.get(), "没有走到要测的那一步");
        assertFalse(projects.existsById(project.get()), "案卷没删成");
        assertNoContentLeft();
    }

    @Test
    @DisplayName("文件行没写成：同一次的答案一起退回，不留一半（dev-board#3032）")
    void theAnswerIsNotKeptWithoutItsFileRow() throws Exception {
        ExtractionFileRepository fileRows = Mockito.mock(ExtractionFileRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runFiles));
        java.util.concurrent.atomic.AtomicReference<String> basisLeft = new java.util.concurrent.atomic.AtomicReference<>("没有走到要测的那一步");
        Mockito.doAnswer(inv -> {
            com.checkba.model.entity.ExtractionFile row = inv.getArgument(0);
            if (com.checkba.model.entity.ExtractionFile.DONE.equals(row.getStatus())) {
                if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
                    org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                            new org.springframework.transaction.support.TransactionSynchronization() {
                                @Override
                                public void afterCompletion(int status) {
                                    basisLeft.set(java.util.concurrent.CompletableFuture.supplyAsync(() -> cells.findAll().get(0).getBasis()).join());
                                }
                            });
                } else {
                    basisLeft.set(cells.findAll().get(0).getBasis());
                }
                throw new IllegalStateException("合成的写库失败");
            }
            return runFiles.save(row);
        }).when(fileRows).save(any(com.checkba.model.entity.ExtractionFile.class));
        useRepositories(runs, fileRows, cells);
        long project = realCase();
        model.rule = req -> req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 328L, "本合同适用香港法律。\n")).get("runId");
        awaitNothingLive();
        assertNull(basisLeft.get(), "答案留下了，文件行没有");
        // 之后照常记成没读到，可以重试
        assertEquals(com.checkba.model.entity.ExtractionFile.FAILED, runFiles.findByRunIdOrderByIdAsc(runId).get(0).getStatus());
        assertEquals("not_read", cells.findAll().get(0).getBasis());
    }

    @Test
    @DisplayName("答案和失败都没写成：不算答完，点继续会重新读这份（dev-board#3032）")
    void aFileThatCouldNotBeWrittenAtAllIsReadAgainOnResume() throws Exception {
        java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
        ExtractionFileRepository fileRows = Mockito.mock(ExtractionFileRepository.class, org.mockito.AdditionalAnswers.delegatesTo(runFiles));
        Mockito.doAnswer(inv -> {
            com.checkba.model.entity.ExtractionFile row = inv.getArgument(0);
            if (com.checkba.model.entity.ExtractionFile.DONE.equals(row.getStatus()) && refused.compareAndSet(0, 1)) {
                throw new IllegalStateException("合成的写库失败");
            }
            return runFiles.save(row);
        }).when(fileRows).save(any(com.checkba.model.entity.ExtractionFile.class));
        ExtractionCellRepository cellRows = Mockito.mock(ExtractionCellRepository.class, org.mockito.AdditionalAnswers.delegatesTo(cells));
        Mockito.doAnswer(inv -> {
            if (refused.compareAndSet(1, 2)) throw new IllegalStateException("合成的写库失败");
            return cells.saveAll(inv.<Iterable<ExtractionCell>>getArgument(0));
        }).when(cellRows).saveAll(any());
        useRepositories(runs, fileRows, cellRows);
        long project = realCase();
        model.rule = req -> req.answer("law", true, "{\"text\":\"香港法律\"}", "本合同适用香港法律。", "第一条");
        String runId = (String) service.start(PLUGIN, project, USER, bodyIn(project, 329L, "本合同适用香港法律。\n")).get("runId");
        awaitNothingLive();
        assertEquals(2, refused.get(), "没有走到要测的那一步");
        assertEquals(1, model.calls.get());
        assertEquals(ExtractionRun.PARTIAL, runs.findById(runId).orElseThrow().getStatus());
        assertEquals("not_read", cells.findAll().get(0).getBasis(), "格子不能一直停在进行中");
        service.resume(PLUGIN, project, USER, runId);
        awaitNothingLive();
        assertEquals(2, model.calls.get());
        assertEquals("clause", cells.findAll().get(0).getBasis());
        assertEquals(ExtractionRun.DONE, runs.findById(runId).orElseThrow().getStatus());
    }

    // ------------------------------------------------------------------ scripted model

    /** 按窗口正文作答的假模型；合并请求时取窗口号最大的候选（后文优先）并标 amended。 */
    static final class Script implements ChatLanguageModel {
        volatile Function<Req, String> rule = req -> "{\"answers\":[]}";
        volatile String drlReply = "{\"columns\":[]}";
        volatile CountDownLatch gate;
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger reconcileCalls = new java.util.concurrent.atomic.AtomicInteger();
        final List<String> windowsSeen = Collections.synchronizedList(new ArrayList<>());
        final List<String> questionsAsked = Collections.synchronizedList(new ArrayList<>());

        static final Pattern DOC = Pattern.compile("Document: \"([^\"]+)\" \\(window (\\d+)/(\\d+)");
        static final Pattern IDS = Pattern.compile("^- id: (\\S+) \\|", Pattern.MULTILINE);

        @Override
        public Response<AiMessage> generate(List<ChatMessage> messages) {
            calls.incrementAndGet();
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            String sys = ((SystemMessage) messages.get(0)).text();
            String user = ((UserMessage) messages.get(1)).singleText();
            String out;
            if (sys.startsWith("You convert a legal Due Diligence Request List")) {
                out = drlReply;
            } else if (sys.startsWith("Several windows")) {
                reconcileCalls.incrementAndGet();
                out = reconcile(user);
            } else {
                Matcher m = DOC.matcher(user);
                if (!m.find()) throw new IllegalStateException("no window label");
                Req req = new Req();
                req.file = m.group(1);
                req.rawUser = user;
                windowsSeen.add(req.file + "#" + m.group(2) + "/" + m.group(3));
                int s = user.indexOf("<<<DOC ", m.end());
                s = user.indexOf(">>>\n", s >= 0 ? s : m.end()) + 4;
                int e = user.lastIndexOf("\n<<<END ");
                req.text = user.substring(s, e);
                Matcher ids = IDS.matcher(user);
                while (ids.find()) {
                    req.ids.add(ids.group(1));
                    questionsAsked.add(ids.group(1));
                }
                out = rule.apply(req);
            }
            return Response.from(AiMessage.from(out), new dev.langchain4j.model.output.TokenUsage(100, 20));
        }

        private static String reconcile(String user) {
            StringBuilder sb = new StringBuilder("{\"answers\":[");
            boolean first = true;
            for (String block : user.split("\nQuestion ")) {
                Matcher id = Pattern.compile("id: (\\S+) \\|").matcher(block);
                if (!id.find()) continue;
                int best = -1;
                String bestQ = null;
                Matcher cand = Pattern.compile("Candidate \\d+ from window (\\d+)/\\d+[^\\n]*value=(\\{[^\\n]*?\\})(?: |\\n)[\\s\\S]*?\\[(q\\d+)\\]").matcher(block);
                String bestValue = "{}";
                while (cand.find()) {
                    int w = Integer.parseInt(cand.group(1));
                    if (w > best) {
                        best = w;
                        bestQ = cand.group(3);
                        bestValue = cand.group(2);
                    }
                }
                if (!first) sb.append(',');
                first = false;
                sb.append("{\"id\":\"").append(id.group(1)).append("\",\"found\":true,\"value\":").append(bestValue)
                        .append(",\"quoteIds\":[\"").append(bestQ).append("\"],\"reason\":\"后文的补充协议改了正文\",")
                        .append("\"conflict\":{\"kind\":\"amended\",\"note\":\"补充协议改了正文\"}}");
            }
            return sb.append("]}").toString();
        }

        static String one(String id, boolean found, String value, String quote, String reason) {
            return "{\"id\":\"" + id + "\",\"found\":" + found + ",\"value\":" + value + ",\"quotes\":"
                    + (quote == null ? "[]" : "[\"" + quote + "\"]") + ",\"reason\":\"" + (reason == null ? "" : reason) + "\"}";
        }
    }

    static final class Req {
        String file;
        String text;
        String rawUser;
        final List<String> ids = new ArrayList<>();

        String answer(String id, boolean found, String value, String quote, String reason) {
            return "{\"answers\":[" + Script.one(id, found, value, found ? quote : null, reason) + "]}";
        }
    }

    @Test
    @DisplayName("读完、等确认时设为不给 AI 看：正文不再送模型，引文上下文也不给；文件组里不出现它的名字（dev-board#2801）")
    void aFileMarkedAfterItWasReadIsNotSent() throws Exception {
        String text = "第九条 本合同适用新加坡法律。";
        ProjectFile original = file(90, "青禾示例有限公司合同.docx", text);
        file(91, "另一份.docx", text);
        file(92, "第三份.docx", text);
        model.rule = req -> req.answer("law", true, "{\"text\":\"新加坡法律\"}", "本合同适用新加坡法律。", "第九条");
        String table = table();
        service.confirmThreshold = 2;
        String runId = start(table, List.of(90L, 91L, 92L), List.of(col("law", "text", "适用法律？")));
        assertEquals("awaiting_confirmation", awaitFinished(runId).get("status"));

        ProjectFile marked = new ProjectFile();
        org.springframework.beans.BeanUtils.copyProperties(original, marked);
        marked.setAiBlocked(true);
        files.put(90L, marked);
        service.confirm(PLUGIN, PROJECT, USER, runId);
        awaitFinished(runId);

        assertTrue(model.windowsSeen.stream().anyMatch(w -> w.startsWith("另一份.docx#")), model.windowsSeen.toString());
        assertTrue(model.windowsSeen.stream().noneMatch(w -> w.contains("青禾")), model.windowsSeen.toString());
        assertThrows(PluginBridgeException.class, () -> service.passage(PLUGIN, PROJECT,
                Map.of("tableId", table, "fileId", "90", "quote", "本合同适用新加坡法律。")));
    }

    private static final class GatewayCountingModel implements ChatLanguageModel, com.checkba.service.ai.WebsiteGatewayModel {
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        final Function<List<ChatMessage>, Response<AiMessage>> handler;
        GatewayCountingModel(Function<List<ChatMessage>, Response<AiMessage>> handler) { this.handler = handler; }
        @Override public Response<AiMessage> generate(List<ChatMessage> messages) {
            calls.incrementAndGet();
            return handler.apply(messages);
        }
    }

    @Test
    @DisplayName("dev-board#3172 Item 2：审阅表走网站网关时 503 与空回答只发 1 次、格标失败；非空坏 JSON 留 2 次；直连仍重试 3 次/2 次")
    void websiteGatewayStopsOnErrorOrBlankWhileDirectKeepsRetriesAndBadJsonKeepsTwo() throws Exception {
        file(95, "单文件.docx", "第一条 违约金为合同总价的百分之十。");
        service.backoffMs = 1;

        // 1) Website gateway + 503 -> 1 call only, cell visibly marked not_read
        var gw503 = new GatewayCountingModel(msgs -> {
            throw new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"service_unavailable\"}");
        });
        when(factory.getAuxChatModel(any(Duration.class))).thenReturn(gw503);
        String tbl503 = table();
        String run503 = start(tbl503, List.of(95L), List.of(col("penalty", "text", "违约金？")));
        awaitFinished(run503);
        assertEquals(1, gw503.calls.get(), "website gateway 503 must send only 1 request");
        ExtractionCell cell503 = cells.findByPluginIdAndProjectIdAndTableRefAndRunId(PLUGIN, PROJECT, tbl503, run503).get(0);
        assertEquals("not_read", cell503.getBasis());
        assertNotNull(cell503.getFailureJson());
        assertTrue(cell503.getFailureJson().contains("model_error"), cell503.getFailureJson());

        // 2) Website gateway + blank answer -> 1 call only
        var gwBlank = new GatewayCountingModel(msgs -> Response.from(AiMessage.from("   ")));
        when(factory.getAuxChatModel(any(Duration.class))).thenReturn(gwBlank);
        String runBlank = start(table(), List.of(95L), List.of(col("penalty", "text", "违约金？")));
        awaitFinished(runBlank);
        assertEquals(1, gwBlank.calls.get(), "website gateway blank answer must send only 1 request");

        // 3) Website gateway + non-blank malformed JSON -> keeps 2 attempts (per scope decision)
        var gwBadJson = new GatewayCountingModel(msgs -> Response.from(AiMessage.from("not json at all")));
        when(factory.getAuxChatModel(any(Duration.class))).thenReturn(gwBadJson);
        String runBadJson = start(table(), List.of(95L), List.of(col("penalty", "text", "违约金？")));
        awaitFinished(runBadJson);
        assertEquals(2, gwBadJson.calls.get(), "non-blank malformed JSON keeps 2 attempts");

        // 4) Direct channel (non-gateway) + 503 -> still 3 calls (1 + 2 retries); blank -> still 2 calls
        var direct503Calls = new java.util.concurrent.atomic.AtomicInteger();
        ChatLanguageModel direct503 = msgs -> {
            direct503Calls.incrementAndGet();
            throw new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"service_unavailable\"}");
        };
        when(factory.getAuxChatModel(any(Duration.class))).thenReturn(direct503);
        String runDirect503 = start(table(), List.of(95L), List.of(col("penalty", "text", "违约金？")));
        awaitFinished(runDirect503);
        assertEquals(3, direct503Calls.get(), "direct channel 503 keeps all 3 attempts");

        var directBlankCalls = new java.util.concurrent.atomic.AtomicInteger();
        ChatLanguageModel directBlank = msgs -> {
            directBlankCalls.incrementAndGet();
            return Response.from(AiMessage.from("   "));
        };
        when(factory.getAuxChatModel(any(Duration.class))).thenReturn(directBlank);
        String runDirectBlank = start(table(), List.of(95L), List.of(col("penalty", "text", "违约金？")));
        awaitFinished(runDirectBlank);
        assertEquals(2, directBlankCalls.get(), "direct channel blank answer keeps 2 attempts");
    }
}
