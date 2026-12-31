// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.config.AiModelProperties.Provider;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ModelPriceDisplayService;
import com.checkba.service.ai.ModelPriceDisplayService.ChargedRate;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.PlatformModelCatalog;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.extraction.ExtractionCostService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 首次引导（dev-board#2007）：把一个资料文件夹整理成知识库。AI 用假实现，按文件名回固定结果。
 */
class VaultOnboardingServiceTest {

    @TempDir
    Path tmp;

    private final Map<String, String> store = new HashMap<>();
    private VaultService vault;
    private String oldHome;
    private Path source;
    private FakeAi ai;
    private final java.util.Set<String> keptFromAi = new java.util.HashSet<>();
    private final VaultAiMarks marks = VaultAiMarksTest.nothing();

    /** 按文件名给出分析结果；organise 请求按 folders/related 回包。可设置失败。 */
    static class FakeAi implements VaultOnboardingService.Ai {
        final AtomicInteger calls = new AtomicInteger();
        final List<String> analysed = new ArrayList<>();
        final List<String> sent = new ArrayList<>();
        Runnable before = () -> { };
        String organiseReply;
        java.util.Set<String> failFor = new java.util.HashSet<>();
        int failAllAfter = Integer.MAX_VALUE;

        @Override
        public String complete(Long userId, String system, String user) {
            int n = calls.incrementAndGet();
            synchronized (sent) { sent.add(user); }
            before.run();
            if (n > failAllAfter) throw new IllegalStateException("额度不足");
            if (user.startsWith("ORGANISE") || system.contains("\"folders\"")) {
                return organiseReply;
            }
            String name = user.lines().findFirst().orElse("");
            for (String f : failFor) if (name.contains(f)) return "not json at all";
            synchronized (analysed) { analysed.add(name); }
            if (name.contains("股权转让")) {
                return "{\"title\":\"股权转让协议范本\",\"category\":\"合同范本\",\"summary\":\"有限公司股权转让的标准合同，含价款与交割条款。\","
                        + "\"points\":[\"价款分两期支付\",\"交割以工商变更为准\"],\"tags\":[\"股权\",\"合同范本\"]}";
            }
            if (name.contains("劳动仲裁")) {
                return "```json\n{\"title\":\"劳动仲裁办案指引\",\"category\":\"办案指引\",\"summary\":\"劳动争议仲裁的步骤与时限。\","
                        + "\"points\":[\"仲裁时效一年\"],\"tags\":[\"劳动争议\"]}\n```";
            }
            if (name.contains("竞业")) {
                return "{\"title\":\"竞业限制备忘录\",\"category\":\"办案指引\",\"summary\":\"竞业限制补偿与违约金的实务要点。\","
                        + "\"points\":[\"补偿不低于月工资 30%\"],\"tags\":[\"劳动争议\",\"竞业限制\"]}";
            }
            return "{\"title\":\"借款合同 [审查]\",\"category\":\"合同范本\",\"summary\":\"民间借贷合同。\","
                    + "\"points\":[\"利率上限\"],\"tags\":[\"借贷\"]}";
        }
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        ObjectProvider<AccountService> provider = mock(ObjectProvider.class);
        vault = new VaultService(settings, provider, mock(VaultEventService.class));

        source = Files.createDirectories(tmp.resolve("资料"));
        Files.writeString(source.resolve("股权转让协议（范本）.txt"), "股权转让协议\n甲方……乙方……", StandardCharsets.UTF_8);
        Files.createDirectories(source.resolve("劳动"));
        Files.writeString(source.resolve("劳动/劳动仲裁指引.md"), "# 劳动仲裁\n时效一年。", StandardCharsets.UTF_8);
        Files.writeString(source.resolve("劳动/竞业限制备忘录.txt"), "竞业限制补偿……", StandardCharsets.UTF_8);
        Files.writeString(source.resolve("借款合同.txt"), "借款合同 [[不是链接]] 正文", StandardCharsets.UTF_8);
        Files.writeString(source.resolve("报价单.xlsx"), "xx");
        Files.writeString(source.resolve(".DS_Store"), "x");
        Files.writeString(source.resolve("~$股权转让协议.docx"), "lock");
        when(marks.onDisk()).thenAnswer(i -> (java.util.function.Predicate<Path>) p -> keptFromAi.contains(p.getFileName().toString()));
        ai = new FakeAi();
        ai.organiseReply = "{\"folders\":[{\"name\":\"合同范本\",\"ids\":[1,5]},{\"name\":\"劳动争议\",\"ids\":[2,3]}],"
                + "\"related\":[[2,3],[1,5]]}";
    }

    @AfterEach
    void tearDown() {
        vault.shutdown();
        System.setProperty("user.home", oldHome);
    }

    private VaultOnboardingService service() {
        return new VaultOnboardingService(vault, VaultOnboardingServiceTest::readText, ai, marks,
                (files, chars) -> new VaultOnboardingService.Estimate("CNY", 0.12, "platform"), Runnable::run, 1);
    }

    private static String readText(Path p) throws Exception {
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    private Path root() throws Exception {
        return Path.of(vault.info(false).path());
    }

    private static Map<String, String> fingerprint(Path dir) throws Exception {
        Map<String, String> out = new TreeMap<>();
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.toList()) {
                String key = dir.relativize(p).toString();
                if (Files.isDirectory(p)) { out.put(key + "/", ""); continue; }
                out.put(key, HexFormat.of().formatHex(sha.digest(Files.readAllBytes(p))) + "@" + Files.getLastModifiedTime(p).toMillis());
            }
        }
        return out;
    }

    @Test
    void scanCountsSupportedFilesAndListsTheRestWithReasons() throws Exception {
        VaultOnboardingService.Scan scan = service().scan(1L, source.toString());
        assertEquals(4, scan.files().size());
        assertEquals(Map.of("text", 4), scan.kinds());
        assertEquals(1, scan.skipped().size(), scan.skipped().toString());
        assertEquals("报价单.xlsx", scan.skipped().get(0).path());
        assertEquals("unsupported", scan.skipped().get(0).reason());
        assertEquals(0.12, scan.estimate().amount());
        // 浏览不改任何东西
        assertFalse(Files.exists(tmp.resolve("home/.aiworkdeck/vault-onboarding/job.json")));
    }

    /** dev-board#2863: the user's own provider bills this, so no amount of ours is shown, whatever the desktop's stored channel is. */
    @Test
    void theEstimateOnTheUsersOwnAccountHasNoAmount() {
        var models = mock(com.checkba.service.ai.ChatModelFactory.class);
        when(models.resolveProvider()).thenReturn(com.checkba.config.AiModelProperties.Provider.AWD_CLOUD);
        when(models.usesOwnAccount()).thenReturn(true);
        assertEquals(new VaultOnboardingService.Estimate("USD", null, "own"),
                VaultOnboardingService.estimate(models, null, null, 12, 90_000));
    }

    // ---- dev-board#2837: the estimate prices the model really sent, or says the cost is unknown

    /** 10 files, 80,000 characters: 90,500 tokens in, 6,500 out. */
    private static VaultOnboardingService.Estimate estimate(Provider provider, boolean china, String modelId,
                                                            PlatformModelCatalog catalog, ChargedRate rate) {
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.resolveProvider()).thenReturn(provider);
        when(models.intlPlatform()).thenReturn(provider == Provider.AWD_CLOUD && !china);
        when(models.auxModelIdInEffect()).thenReturn(modelId);
        ModelPriceDisplayService display = mock(ModelPriceDisplayService.class);
        when(display.currentRate()).thenReturn(rate);
        ExtractionCostService costs = new ExtractionCostService(new TokenUsageService(null, models, null), null, null);
        when(catalog.international()).thenReturn(!china);
        costs.setCatalog(catalog);
        costs.setPriceDisplay(display);
        return VaultOnboardingService.estimate(models, display, costs, 10, 80_000);
    }

    private static final ChargedRate CHINA_RATE = new ChargedRate("CNY", 7.1, 1.2, "reported", "live", null);

    private static PlatformModelCatalog chinaCatalogue() {
        PlatformModelCatalog catalog = mock(PlatformModelCatalog.class);
        when(catalog.current()).thenReturn(new PlatformModelCatalog.Catalog("bailian", "CNY", "qwen3.8-max", 1.2, List.of(
                new PlatformModelCatalog.Model("qwen3.8-max", "Max", "Qwen", 1_000_000, 100, true, true, 12, 36, false, true))));
        return catalog;
    }

    @Test
    void chinaEstimatePricesTheModelReallySentInCnyWithoutTheExchangeRate() {
        // (90,500 x 12 + 6,500 x 36) / 1e6 x 1.2 = 1.584 CNY
        VaultOnboardingService.Estimate e = estimate(Provider.AWD_CLOUD, true, "qwen3.8-max", chinaCatalogue(), CHINA_RATE);
        assertEquals("CNY", e.currency());
        assertEquals("platform", e.channel());
        assertEquals(1.584, e.amount(), 1e-6);
    }

    @Test
    void chinaEstimateIsUnknownWhenTheCatalogueHasNoPriceOrCannotBeRead() {
        String flash = "qwen/qwen3.7-flash";
        assertNull(estimate(Provider.AWD_CLOUD, true, flash, chinaCatalogue(), CHINA_RATE).amount());
        PlatformModelCatalog unreadable = mock(PlatformModelCatalog.class);
        when(unreadable.current()).thenThrow(new IllegalStateException("unavailable"));
        assertNull(estimate(Provider.AWD_CLOUD, true, flash, unreadable, CHINA_RATE).amount());
    }

    @Test
    void unlistedModelIsUnknownOnTheOtherChannelsToo() {
        PlatformModelCatalog none = mock(PlatformModelCatalog.class);
        assertNull(estimate(Provider.OPENROUTER, false, "acme/unlisted", none, null).amount());
        assertNull(estimate(Provider.AWD_CLOUD, false, "acme/unlisted", none,
                new ChargedRate("USD", 1, 1.2, "reported", "live", null)).amount());
    }

    @Test
    void internationalOwnKeyAndLocalEstimatesAreUnchanged() {
        PlatformModelCatalog none = mock(PlatformModelCatalog.class);
        ChargedRate usd = new ChargedRate("USD", 1, 1.2, "reported", "live", null);
        // approved-host price 0.21 / 0.56, x margin
        assertEquals(new VaultOnboardingService.Estimate("USD", 0.027174, "platform"),
                rounded(estimate(Provider.AWD_CLOUD, false, "deepseek/deepseek-v4-flash", none, usd)));
        // no approved host: list price 0.03 / 0.13, x margin; without a rate the plain list price
        assertEquals(new VaultOnboardingService.Estimate("USD", 0.004272, "platform"),
                rounded(estimate(Provider.AWD_CLOUD, false, "qwen/qwen3.7-flash", none, usd)));
        assertEquals(new VaultOnboardingService.Estimate("USD", 0.00356, "platform"),
                rounded(estimate(Provider.AWD_CLOUD, false, "qwen/qwen3.7-flash", none, null)));
        assertEquals(new VaultOnboardingService.Estimate("USD", 0.00356, "byok"),
                rounded(estimate(Provider.OPENROUTER, false, "qwen/qwen3.7-flash", none, null)));
        assertEquals(new VaultOnboardingService.Estimate("USD", 0d, "local"),
                estimate(Provider.OLLAMA, false, "llama3", none, null));
    }

    private static VaultOnboardingService.Estimate rounded(VaultOnboardingService.Estimate e) {
        return new VaultOnboardingService.Estimate(e.currency(), Math.round(e.amount() * 1e9) / 1e9, e.channel());
    }

    @Test
    void scanReadsThePriceAsTheUserWhoWillSend() throws Exception {
        List<Long> payer = new ArrayList<>();
        VaultOnboardingService s = new VaultOnboardingService(vault, VaultOnboardingServiceTest::readText, ai, marks, (files, chars) -> {
            payer.add(PlatformAiUserScope.current());
            return new VaultOnboardingService.Estimate("CNY", null, "platform");
        }, Runnable::run, 1);
        assertNull(s.scan(72L, source.toString()).estimate().amount());
        assertEquals(List.of(72L), payer);
        assertNull(PlatformAiUserScope.current());
    }

    @Test
    void scanRejectsTheVaultItselfAndAFolderInsideIt() throws Exception {
        VaultOnboardingService s = service();
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class, () -> s.scan(1L, root().toString()));
        assertEquals("source_is_vault", e.code());
        Files.createDirectories(root().resolve("sub"));
        assertEquals("source_is_vault", assertThrows(VaultService.VaultException.class,
                () -> s.scan(1L, root().resolve("sub").toString())).code());
        assertEquals("forbidden_location", assertThrows(VaultService.VaultException.class,
                () -> s.scan(1L, tmp.resolve("home").toString())).code());
        assertEquals("not_directory", assertThrows(VaultService.VaultException.class,
                () -> s.scan(1L, source.resolve("借款合同.txt").toString())).code());
    }

    @Test
    void organisesFolderIntoTopicFoldersWithNotesLinksTagsAndAnIndex() throws Exception {
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        VaultOnboardingService.Status st = s.status();
        assertEquals("done", st.status(), String.valueOf(st));
        assertEquals(4, st.written());
        Path r = root();

        Path equity = r.resolve("合同范本/股权转让协议范本.md");
        assertTrue(Files.exists(equity), fingerprint(r).toString());
        String note = Files.readString(equity);
        assertTrue(note.startsWith("---\ntags:\n  - 股权\n  - 合同范本\nsource: \"股权转让协议（范本）.txt\"\nawd-review: pending\n---\n"), note);
        assertTrue(note.contains("# 股权转让协议范本"), note);
        assertTrue(note.contains("> 有限公司股权转让的标准合同"), note);
        assertTrue(note.contains("- 价款分两期支付"), note);
        assertTrue(note.contains("[[借款合同 审查]]"), note); // 标题里打断链接的 [ ] 被换掉
        assertTrue(note.contains("[[总目录]]"), note);
        assertTrue(note.contains("甲方……乙方……"), note); // 原文全文在笔记里，AI 检索能读到

        // 竞业与劳动仲裁互相链接（AI 给的 related），反向链接索引能查到
        assertTrue(Files.readString(r.resolve("劳动争议/劳动仲裁办案指引.md")).contains("[[竞业限制备忘录]]"));
        assertTrue(vault.backlinks("劳动争议/劳动仲裁办案指引.md").stream()
                .anyMatch(b -> b.source().equals("劳动争议/竞业限制备忘录.md")));

        String index = Files.readString(r.resolve("总目录.md"));
        assertTrue(index.contains("## 合同范本"), index);
        assertTrue(index.contains("## 劳动争议"), index);
        for (String t : List.of("股权转让协议范本", "借款合同 审查", "劳动仲裁办案指引", "竞业限制备忘录")) {
            assertTrue(index.contains("[[" + t + "]]"), t + " missing in " + index);
            assertNotNull(vault.resolve(t, ""), t);
        }
        assertEquals("总目录.md", st.indexPath());
        assertTrue(vault.tags().containsKey("劳动争议"));
        // 链接都能解析（没有未解析链接）
        assertTrue(vault.unresolved().isEmpty(), vault.unresolved().toString());
        assertEquals(2, st.folders().size());
        assertTrue(st.links() >= 2);
    }

    @Test
    void originalFilesAreNeverModified() throws Exception {
        Map<String, String> before = fingerprint(source);
        Thread.sleep(20);
        service().start(1L, source.toString());
        assertEquals("done", service().status().status());
        assertEquals(before, fingerprint(source));
    }

    @Test
    void unreadableAndFailedFilesAreListedWithReasons() throws Exception {
        Files.writeString(source.resolve("空白扫描件.txt"), "   \n");
        ai.failFor.add("借款合同");
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        VaultOnboardingService.Status st = s.status();
        assertEquals("done", st.status());
        assertEquals(3, st.written());
        Map<String, String> reasons = new HashMap<>();
        for (VaultOnboardingService.ItemView i : st.items()) if (i.reason() != null) reasons.put(i.name(), i.reason());
        assertEquals("no_text", reasons.get("空白扫描件.txt"));
        assertEquals("ai_failed", reasons.get("借款合同.txt"));
        assertEquals("unsupported", reasons.get("报价单.xlsx"));
        // 失败的不进目录，也没有指向它的悬空链接
        assertTrue(vault.unresolved().isEmpty(), vault.unresolved().toString());
    }

    @Test
    void pausedJobResumesAfterRestartWithoutRereadingFinishedFiles() throws Exception {
        ai.failAllAfter = 2; // 读完两份后 AI 不可用（例如额度用完）→ 连续失败自动暂停
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        VaultOnboardingService.Status st = s.status();
        assertEquals("paused", st.status(), String.valueOf(st));
        assertEquals("ai_unavailable", st.error());
        assertEquals(0, st.written());
        List<String> firstRound = List.copyOf(ai.analysed);
        assertEquals(2, firstRound.size());

        // 重启：新实例从磁盘读回进度
        ai.failAllAfter = Integer.MAX_VALUE;
        ai.analysed.clear();
        VaultOnboardingService again = service();
        assertEquals("paused", again.status().status());
        again.resume(1L);
        assertEquals("done", again.status().status());
        assertEquals(4, again.status().written());
        for (String name : firstRound) assertFalse(ai.analysed.contains(name), "re-read " + name);
        assertEquals(2, ai.analysed.size());
    }

    @Test
    void interruptedRunLoadsAsPausedAndWritingIsNotRepeated() throws Exception {
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        assertEquals(4, s.status().written());
        // 模拟写到一半退出：把状态改回 running/writing，第二篇以后标回未写
        Path job = tmp.resolve("home/.aiworkdeck/vault-onboarding/job.json");
        String json = Files.readString(job).replace("\"status\":\"done\"", "\"status\":\"running\"");
        Files.writeString(job, json);
        VaultOnboardingService again = service();
        assertEquals("paused", again.status().status());
        again.resume(1L);
        // 已写的笔记不重复写出「 1」副本
        try (Stream<Path> files = Files.walk(root())) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().matches(".* 1\\.md")));
        }
    }

    @Test
    void organiseFailureFallsBackToPerFileCategoriesAndSharedTagLinks() throws Exception {
        ai.organiseReply = "sorry";
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        assertEquals("done", s.status().status());
        Path r = root();
        assertTrue(Files.exists(r.resolve("办案指引/劳动仲裁办案指引.md")));
        assertTrue(Files.exists(r.resolve("合同范本/股权转让协议范本.md")));
        // 共享标签「劳动争议」→ 互相链接
        assertTrue(Files.readString(r.resolve("办案指引/竞业限制备忘录.md")).contains("[[劳动仲裁办案指引]]"));
    }

    @Test
    void existingNotesWithTheSameNameAreNotOverwritten() throws Exception {
        vault.create("我的笔记/股权转让协议范本.md", "我自己写的", false);
        vault.create("总目录.md", "旧目录", false);
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        assertEquals("我自己写的", Files.readString(root().resolve("我的笔记/股权转让协议范本.md")));
        assertEquals("旧目录", Files.readString(root().resolve("总目录.md")));
        VaultOnboardingService.Status st = s.status();
        assertEquals("总目录 1.md", st.indexPath());
        String index = Files.readString(root().resolve(st.indexPath()));
        assertTrue(index.contains("[[股权转让协议范本 1]]"), index);
        assertTrue(vault.unresolved().isEmpty(), vault.unresolved().toString());
    }

    @Test
    void dismissClearsTheFinishedJob() throws Exception {
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        s.dismiss();
        assertNull(s.status());
        assertNull(service().status());
    }

    private void select(String team) {
        vault.teamAnswered(vault.askTeam(), new TeamAnswer(team, team == null ? "" : "Acme"), true);
    }

    private VaultOnboardingService service(VaultOnboardingService.Ai with) {
        return new VaultOnboardingService(vault, VaultOnboardingServiceTest::readText, with, marks,
                (files, chars) -> new VaultOnboardingService.Estimate("CNY", 0.12, "platform"), Runnable::run, 1);
    }

    private static String code(org.junit.jupiter.api.function.Executable call) {
        return assertThrows(VaultService.VaultException.class, call).code();
    }

    /** dev-board#2669: papers picked for the personal knowledge base do not end up in a team joined while they are being sorted. */
    @Test
    void sortingStopsWhenAnotherKnowledgeBaseIsSelectedMeanwhile() throws Exception {
        Path personal = root();
        VaultOnboardingService s = service((user, system, text) -> {
            if (system.contains("\"folders\"")) select("team:t1");
            return ai.complete(user, system, text);
        });
        s.start(1L, source.toString(), s.scan(1L, source.toString()).destination().number());
        VaultOnboardingService.Status st = s.status();
        assertEquals("paused", st.status());
        assertEquals("vault_changed", st.error());
        assertTrue(st.destinationChanged());
        assertFalse(st.destination().team());
        assertEquals("Acme", st.current().name());
        assertEquals(List.of(), vault.tree(), "nothing in the team");
        assertEquals("vault_changed", code(() -> s.resume(1L)));
        assertEquals("vault_changed", code(() -> s.resume(1L, st.current().number() - 1)), "agreed to something else");
        select(null);
        s.resume(1L);
        assertEquals("done", s.status().status(), String.valueOf(s.status()));
        assertTrue(Files.exists(personal.resolve("合同范本/股权转让协议范本.md")));
    }

    @Test
    void theDestinationIsTheOneShownNotTheOneAfterTheAccountCheck() throws Exception {
        VaultOnboardingService s = service(new VaultOnboardingService.Ai() {
            @Override
            public String complete(Long userId, String system, String user) {
                return ai.complete(userId, system, user);
            }

            @Override
            public void preflight(Long userId) {
                select("team:t1");
            }
        });
        long shown = s.scan(1L, source.toString()).destination().number();
        assertEquals("vault_changed", code(() -> s.start(1L, source.toString(), shown)));
        assertNull(s.status(), "nothing started");
        assertEquals(0, ai.calls.get());
        assertEquals("vault_changed", code(() -> s.start(1L, source.toString(), shown)), "what was shown is no longer selected");
        assertEquals(List.of(), vault.tree());
    }

    /** Earlier versions did not record where the notes go. */
    @Test
    void aPausedJobOfAnEarlierVersionAsksBeforeItGoesOn() throws Exception {
        ai.failAllAfter = 2;
        service().start(1L, source.toString());
        Path file = tmp.resolve("home/.aiworkdeck/vault-onboarding/job.json");
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) new com.fasterxml.jackson.databind.ObjectMapper().readTree(file.toFile());
        json.remove(List.of("scope", "scopeName", "vaultPath"));
        Files.writeString(file, json.toString());
        ai.failAllAfter = Integer.MAX_VALUE;
        for (String team : new String[]{null, "team:t1"}) {
            select(team);
            VaultOnboardingService s = service();
            VaultOnboardingService.Status st = s.status();
            assertNull(st.destination());
            assertTrue(st.destinationChanged());
            assertEquals("vault_changed", code(() -> s.resume(1L)));
            assertEquals("paused", s.status().status(), "kept as it was");
            assertEquals(List.of(), vault.tree());
        }
        VaultOnboardingService s = service();
        s.resume(1L, s.status().current().number());
        assertEquals("done", s.status().status());
        assertEquals(4, s.status().written(), "the person chose the team");
        assertEquals("Acme", s.status().destination().name());
    }

    @Test
    void choosingAnotherDestinationWritesEverythingThere() throws Exception {
        java.util.concurrent.atomic.AtomicInteger read = new java.util.concurrent.atomic.AtomicInteger();
        VaultOnboardingService s = new VaultOnboardingService(vault, p -> {
            if (read.incrementAndGet() == 6) select("team:t1"); // 4 files read, then while the second note is written
            return readText(p);
        }, ai, marks, (files, chars) -> new VaultOnboardingService.Estimate("CNY", 0.12, "platform"), Runnable::run, 1);
        s.start(1L, source.toString());
        assertEquals(1, s.status().written());
        assertEquals("vault_changed", s.status().error());
        s.resume(1L, s.status().current().number());
        assertEquals("done", s.status().status());
        assertEquals(5, vault.tree().stream().filter(e -> !e.dir()).count(), "four notes and the index");
    }

    // ---- dev-board#2801: files the AI may not read

    private static final String PARTY = "青禾示例有限公司";

    @Test
    void r2probeTheAiGetsTheTextOfAnyFileInTheFolder() throws Exception {
        Files.writeString(source.resolve("r2.txt"), "R2-CLIENT-NAME 付款三百万");
        keptFromAi.add("r2.txt");
        service().start(1L, source.toString());
        assertTrue(ai.sent.stream().noneMatch(m -> m.contains("R2-CLIENT-NAME")), "marked original's text must not go to the model");

        // Unmarked: the same file is sent as usual
        service().dismiss();
        ai.sent.clear();
        keptFromAi.remove("r2.txt");
        service().start(1L, source.toString());
        assertTrue(ai.sent.stream().anyMatch(m -> m.contains("R2-CLIENT-NAME")), "unmarked file is read as usual");
    }

    @Test
    void aFileKeptFromTheAiIsNotSentWhileTheOthersInTheFolderAre() throws Exception {
        Files.writeString(source.resolve("原件.txt"), PARTY + " 付款三百万");
        keptFromAi.add("原件.txt");
        VaultOnboardingService s = service();
        assertEquals("ai_blocked", s.scan(1L, source.toString()).skipped().stream()
                .filter(i -> i.path().equals("原件.txt")).findFirst().orElseThrow().reason());
        s.start(1L, source.toString());
        assertEquals("done", s.status().status());
        assertEquals(4, s.status().written());
        assertTrue(ai.sent.stream().noneMatch(m -> m.contains(PARTY) || m.contains("原件")), ai.sent.toString());
        assertTrue(ai.sent.stream().anyMatch(m -> m.contains("甲方……乙方……")));
    }

    @Test
    void aFileMarkedAfterTheFolderWasListedIsNotReadAnyMore() throws Exception {
        Files.writeString(source.resolve("原件.txt"), PARTY + " 付款三百万");
        ai.before = () -> keptFromAi.add("原件.txt");
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        assertEquals("ai_blocked", reason(s, "原件.txt"));
        assertTrue(ai.sent.stream().noneMatch(m -> m.contains(PARTY)), ai.sent.toString());
    }

    @Test
    void aFileMarkedAfterItWasReadIsLeftOutOfThePlanAndOfTheVault() throws Exception {
        VaultOnboardingService s = service();
        ai.before = () -> { if (ai.calls.get() == 4) s.pause(); }; // all four are read, then paused before the plan
        s.start(1L, source.toString());
        assertEquals("paused", s.status().status(), String.valueOf(s.status()));
        ai.before = () -> { };
        ai.sent.clear();
        keptFromAi.add("股权转让协议（范本）.txt");
        VaultOnboardingService again = service();
        again.resume(1L);
        assertEquals("done", again.status().status(), String.valueOf(again.status()));
        assertTrue(ai.sent.stream().noneMatch(m -> m.contains("股权转让")), ai.sent.toString());
        assertEquals("ai_blocked", reason(again, "股权转让协议（范本）.txt"));
        assertFalse(Files.readString(root().resolve("总目录.md")).contains("股权转让"));
    }

    @Test
    void aFileMarkedWhileThePlanIsMadeIsNotWritten() throws Exception {
        ai.before = () -> { if (ai.calls.get() == 5) keptFromAi.add("股权转让协议（范本）.txt"); };
        VaultOnboardingService s = service();
        s.start(1L, source.toString());
        assertEquals("ai_blocked", reason(s, "股权转让协议（范本）.txt"));
        assertEquals(3, s.status().written());
    }

    @Test
    void notesAndTheIndexSayWhichProjectFilesTheyComeFrom() throws Exception {
        com.checkba.model.entity.ProjectFile file = new com.checkba.model.entity.ProjectFile();
        file.setId(7L); file.setProjectId(3L); file.setUid("u7"); file.setName("股权转让协议（范本）.txt");
        when(marks.fileAt(any())).thenAnswer(i -> i.<Path>getArgument(0).getFileName().toString().equals(file.getName()) ? file : null);
        service().start(1L, source.toString());
        Map<String, String> props = VaultReview.props(Files.readString(root().resolve("合同范本/股权转让协议范本.md")));
        assertEquals("7", props.get(VaultReview.SOURCE_FILE));
        assertEquals("3", props.get(VaultReview.SOURCE_PROJECT));
        assertEquals("u7", props.get(VaultReview.SOURCE_UID));
        assertNull(VaultReview.props(Files.readString(root().resolve("合同范本/借款合同 审查.md"))).get(VaultReview.SOURCE_UID));
        VaultAiMarks.Marks now = VaultAiMarksTest.keeping("u7").current();
        assertTrue(now.blocks(vault.read("合同范本/股权转让协议范本.md")));
        assertTrue(now.blocks(vault.read("总目录.md")), "it repeats the summary of every file");
        assertFalse(now.blocks(vault.read("合同范本/借款合同 审查.md")));
    }

    private static String reason(VaultOnboardingService s, String name) {
        return s.status().items().stream().filter(i -> name.equals(i.name())).findFirst().orElseThrow().reason();
    }

    @Test
    void websiteGatewayEmptyAnswerStopsAtOneCallWhileBadJsonAndDirectKeepTwo() throws Exception {
        Path singleDir = Files.createDirectory(tmp.resolve("single-doc"));
        Files.writeString(singleDir.resolve("独一份合同.txt"), "第一条 双方约定合同价款一百万元。");

        // 1) Website gateway + empty answer -> 1 call only, item marked failed/ai_failed
        var gwEmptyCalls = new java.util.concurrent.atomic.AtomicInteger();
        VaultOnboardingService sGwEmpty = service(new VaultOnboardingService.Ai() {
            @Override public String complete(Long u, String sys, String usr) { return ""; }
            @Override public Reply completeWithChannel(Long u, String sys, String usr) {
                gwEmptyCalls.incrementAndGet();
                return new Reply("   ", true);
            }
        });
        sGwEmpty.start(1L, singleDir.toString());
        assertEquals(1, gwEmptyCalls.get(), "website gateway empty answer must send 1 request only");
        assertEquals("ai_failed", reason(sGwEmpty, "独一份合同.txt"));
        sGwEmpty.dismiss();

        // 2) Website gateway + non-blank bad JSON -> keeps 2 attempts (per scope decision)
        var gwBadJsonCalls = new java.util.concurrent.atomic.AtomicInteger();
        VaultOnboardingService sGwBad = service(new VaultOnboardingService.Ai() {
            @Override public String complete(Long u, String sys, String usr) { return "not json"; }
            @Override public Reply completeWithChannel(Long u, String sys, String usr) {
                gwBadJsonCalls.incrementAndGet();
                return new Reply("not valid json", true);
            }
        });
        sGwBad.start(1L, singleDir.toString());
        assertEquals(2, gwBadJsonCalls.get(), "non-blank bad JSON keeps 2 attempts");
        assertEquals("ai_failed", reason(sGwBad, "独一份合同.txt"));
        sGwBad.dismiss();

        // 3) Direct channel (non-gateway) + empty answer -> keeps 2 attempts
        var directEmptyCalls = new java.util.concurrent.atomic.AtomicInteger();
        VaultOnboardingService sDirectEmpty = service(new VaultOnboardingService.Ai() {
            @Override public String complete(Long u, String sys, String usr) {
                directEmptyCalls.incrementAndGet();
                return "   ";
            }
        });
        sDirectEmpty.start(1L, singleDir.toString());
        assertEquals(2, directEmptyCalls.get(), "direct channel empty answer keeps 2 attempts");
        assertEquals("ai_failed", reason(sDirectEmpty, "独一份合同.txt"));
    }
}
