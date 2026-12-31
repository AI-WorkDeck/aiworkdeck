// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.insight;

import com.checkba.model.entity.DocInsightEntity;
import com.checkba.model.entity.DocInsightFinding;
import com.checkba.model.entity.DocInsightRun;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.DocInsightEntityRepository;
import com.checkba.repository.DocInsightFindingRepository;
import com.checkba.repository.DocInsightRunRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.DocumentTextService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.QichachaService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.mcp.McpClientService;
import com.checkba.service.insight.DocInsightViews.EntityView;
import com.checkba.service.insight.DocInsightViews.InsightView;
import com.checkba.service.insight.DocInsightViews.StartResult;
import com.checkba.service.insight.InlineReviewViews.ParagraphInput;
import com.checkba.service.insight.InlineReviewViews.ReviewResult;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.ExternalProviderResolver;
import com.checkba.service.platform.ExternalServiceProvider;
import com.checkba.service.platform.GatewayException;
import com.checkba.service.platform.PlatformGatewayClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 文档解析管线的契约（dev-board#181/#182）：异步起跑与 RUNNING 中间态、单飞、
 * 企查查「REST 查不到 → MCP 模糊 → 拿全称重打」的降级链、法宝不可用不连坐、
 * 7 天缓存、一致性发现落库、鉴权与跨项目 IDOR。
 *
 * <p>全部依赖为 mock，不起 Spring 上下文。中间态断言用 {@link CountDownLatch} 卡住后台
 * （先落中间态再 submit 的服务，不卡住就是间歇红——#394 的教训）。
 */
class DocInsightServiceTest {

    static final long PID = 1L;
    static final long UID = 9L;
    static final long DOC = 10L;

    /** 正文里三处引文都是逐字的，claims 的 quote 能在这里 contains 到（fixable 的前置条件之一）。 */
    static final String TEXT = """
            本次交易由京微资易科技持有标的公司股权，依据《中华人民共和国公司法》第二十条，
            参见（2021）京01民终1234号判决。标的公司名下房产共 58 项。
            附表二：房产明细共 39 项。
            """;

    static final String MODEL_JSON = """
            {"companies":[{"name":"京微资易科技","quote":"本次交易由京微资易科技持有标的公司股权"}],
             "laws":[{"name":"《中华人民共和国公司法》","article":"第二十条","quote":"依据《中华人民共和国公司法》第二十条"}],
             "cases":[{"caseNo":"（2021）京01民终1234号","title":"","quote":"参见（2021）京01民终1234号判决"}],
             "claims":[{"subject":"标的公司","metric":"房产","value":58,"unit":"项","numberText":"58",
                        "quote":"标的公司名下房产共 58 项"},
                       {"subject":"标的公司","metric":"房产","value":39,"unit":"项","numberText":"39",
                        "quote":"附表二：房产明细共 39 项"}]}
            """;

    static final String QCC_FULL = """
            {"Name":"京微资易科技有限公司","CreditCode":"91330100799655058B","OperName":"张三",
             "RegistCapi":"1000万元","Status":"存续","Scope":"技术开发",
             "Partners":[{"StockName":"张三","StockPercent":"60%","ShouldCapi":"600万元"}]}
            """;

    DocInsightRunRepository runs = mock(DocInsightRunRepository.class);
    DocInsightEntityRepository entityRepo = mock(DocInsightEntityRepository.class);
    DocInsightFindingRepository findingRepo = mock(DocInsightFindingRepository.class);
    ProjectFileRepository files = mock(ProjectFileRepository.class);
    ProjectMemberService members = mock(ProjectMemberService.class);
    DocumentTextService docText = mock(DocumentTextService.class);
    ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
    TokenUsageService tokenUsageService = mock(TokenUsageService.class);
    QichachaService qichacha = mock(QichachaService.class);
    McpClientService mcp = mock(McpClientService.class);
    ExternalProviderResolver providerResolver = mock(ExternalProviderResolver.class);
    PlatformGatewayClient gateway = mock(PlatformGatewayClient.class);
    ChatLanguageModel model = mock(ChatLanguageModel.class);
    /** 真件而非 mock：这条分发本身就是被测契约（平台档走网关 / 自备 Key 直连）。 */
    PkulawChannel pkulaw = new PkulawChannel(mcp, providerResolver, gateway);

    final Map<Long, DocInsightRun> runStore = new ConcurrentHashMap<>();
    final Map<Long, DocInsightEntity> entityStore = new ConcurrentHashMap<>();
    final List<DocInsightFinding> findingStore = new ArrayList<>();
    final AtomicLong seq = new AtomicLong();

    InsightProperties props = new InsightProperties();
    DocInsightService svc;
    com.checkba.service.ProjectFileAccessService fileAccess = mock(com.checkba.service.ProjectFileAccessService.class);

    @BeforeEach
    void setUp() throws Exception {
        props.setChunkChars(100000);   // 一块跑完，断言不受切块影响
        props.setCaseServer("");       // 默认没有判决书检索通道

        // 默认自备 Key 档：既有用例里那一堆 mcp.callTool 的 stub 照旧生效
        when(providerResolver.resolve(ExternalServiceProvider.PKULAW))
                .thenReturn(ExternalServiceProvider.BYOK);

        when(members.hasReadPermission(PID, UID)).thenReturn(true);
        when(members.hasWritePermission(PID, UID)).thenReturn(true);
        when(files.findById(DOC)).thenReturn(Optional.of(doc()));
        when(docText.extractText(any())).thenReturn(TEXT);
        when(chatModelFactory.getSmallHelperModel()).thenReturn(model);
        when(chatModelFactory.getAuxChatModel(any(java.time.Duration.class))).thenReturn(model);
        when(chatModelFactory.auxModelIdInEffect()).thenReturn("qwen/qwen3.7-flash");
        when(chatModelFactory.smallHelperModelIdInEffect()).thenReturn("qwen/qwen3.7-flash"); // label shown before the run
        when(chatModelFactory.modelIdOf(model)).thenReturn("qwen/qwen3.7-flash");
        when(model.generate(anyList())).thenReturn(modelReply(MODEL_JSON));

        when(runs.save(any())).thenAnswer(inv -> {
            DocInsightRun r = inv.getArgument(0, DocInsightRun.class);
            if (r.getId() == null) r.setId(seq.incrementAndGet());
            runStore.put(r.getId(), r);
            return r;
        });
        when(runs.findById(anyLong())).thenAnswer(inv ->
                Optional.ofNullable(runStore.get(inv.getArgument(0, Long.class))));
        when(runs.findByProjectIdAndDocFileIdAndStatus(anyLong(), anyLong(), anyString())).thenAnswer(inv ->
                runStore.values().stream()
                        .filter(r -> r.getProjectId().equals(inv.getArgument(0, Long.class))
                                && r.getDocFileId().equals(inv.getArgument(1, Long.class))
                                && r.getStatus().equals(inv.getArgument(2, String.class)))
                        .toList());
        when(runs.findFirstByProjectIdAndDocFileIdOrderByStartedAtDescIdDesc(anyLong(), anyLong())).thenAnswer(inv ->
                runStore.values().stream()
                        .filter(r -> r.getProjectId().equals(inv.getArgument(0, Long.class))
                                && r.getDocFileId().equals(inv.getArgument(1, Long.class)))
                        .max(Comparator.comparing(DocInsightRun::getId)));

        when(entityRepo.save(any())).thenAnswer(inv -> {
            DocInsightEntity e = inv.getArgument(0, DocInsightEntity.class);
            if (e.getId() == null) e.setId(seq.incrementAndGet());
            entityStore.put(e.getId(), e);
            return e;
        });
        when(entityRepo.findById(anyLong())).thenAnswer(inv ->
                Optional.ofNullable(entityStore.get(inv.getArgument(0, Long.class))));
        when(entityRepo.findByRunIdOrderByIdAsc(anyLong())).thenAnswer(inv ->
                entityStore.values().stream()
                        .filter(e -> e.getRunId().equals(inv.getArgument(0, Long.class)))
                        .sorted(Comparator.comparing(DocInsightEntity::getId)).toList());
        when(entityRepo.findTop1ByProjectIdAndKindAndNormKeyAndRetrievalStatusAndFetchedAtAfterOrderByFetchedAtDesc(
                anyLong(), anyString(), anyString(), anyString(), any())).thenReturn(List.of());

        when(findingRepo.save(any())).thenAnswer(inv -> {
            DocInsightFinding f = inv.getArgument(0, DocInsightFinding.class);
            if (f.getId() == null) f.setId(seq.incrementAndGet());
            findingStore.add(f);
            return f;
        });
        when(findingRepo.findByRunIdOrderByIdAsc(anyLong())).thenAnswer(inv ->
                findingStore.stream().filter(f -> f.getRunId().equals(inv.getArgument(0, Long.class))).toList());

        svc = newService();
    }

    @Test
    void selectedTextLookupRequiresWriteBeforeAnyUpstreamCall() {
        when(members.hasWritePermission(PID, UID)).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> svc.lookupSelection(UID, PID, "COMPANY", "示例有限公司"));
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
        verify(entityRepo, never()).save(any());
    }

    @Test
    void selectedTextLookupDoesNotLearnOrCreateParseRunAndCarriesPlatformUser() throws Exception {
        when(qichacha.queryEciInfoJson("示例有限公司")).thenAnswer(inv -> {
            assertEquals(UID, com.checkba.service.ai.PlatformAiUserScope.current());
            return QCC_FULL;
        });
        EntityView result = svc.lookupSelection(UID, PID, "COMPANY", "示例有限公司");
        assertNull(result.id());
        assertEquals("OK", result.retrievalStatus());
        assertNotNull(result.detail());
        verify(runs, never()).save(any());
        verify(entityRepo, never()).save(any());
        verify(model, never()).generate(anyList());
    }

    @Test
    void selectedTextLookupRejectsUnsupportedKindsAndInvalidText() {
        for (String kind : List.of("PERSON", "ARTICLE", "WORD", "PHRASE", "UNKNOWN")) {
            assertThrows(IllegalArgumentException.class, () -> svc.lookupSelection(UID, PID, kind, "测试文字"));
        }
        for (String text : List.of("字", "字".repeat(161), "第一行\n第二行")) {
            assertThrows(IllegalArgumentException.class, () -> svc.lookupSelection(UID, PID, "COMPANY", text));
        }
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
    }

    @Test
    void paidParseIsRejectedBeforePersistingOrStartingWork() throws Exception {
        doThrow(new com.checkba.service.account.AccountException(
                com.checkba.service.account.AccountException.Kind.NOT_CONNECTED, "请登录"))
                .when(chatModelFactory).ensurePaidAccess(UID);
        assertThrows(com.checkba.service.account.AccountException.class, () -> svc.startParse(UID, PID, DOC));
        verify(runs, never()).save(any());
        verify(docText, never()).extractText(any());
        verify(model, never()).generate(anyList());
    }

    @Test
    void personalMcpLookupDoesNotRequirePlatformAccountAndScopesIdentity() {
        var personal = mock(com.checkba.service.ai.mcp.UserMcpConnectionService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "userMcp", personal);
        when(personal.hasOverride("qichacha")).thenAnswer(i -> {
            assertEquals(UID, PlatformAiUserScope.current()); return true;
        });
        when(providerResolver.resolve(ExternalServiceProvider.QICHACHA)).thenReturn(ExternalServiceProvider.PLATFORM);
        when(qichacha.queryEciInfoJson(anyString())).thenReturn("{\"Name\":\"测试有限公司\"}");
        EntityView result = svc.lookupSelection(UID, PID, "COMPANY", "测试有限公司");
        assertEquals(DocInsightEntity.RETRIEVAL_OK, result.retrievalStatus());
        verifyNoInteractions(gateway);
    }

    @Test
    void personalMcpMissingCandidateOrFailureNeverFallsBackToPaidWebSearch() {
        var personal = mock(com.checkba.service.ai.mcp.UserMcpConnectionService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "userMcp", personal);
        when(personal.hasOverride("qichacha")).thenReturn(true);
        when(providerResolver.resolve(ExternalServiceProvider.QICHACHA)).thenReturn(ExternalServiceProvider.PLATFORM);
        when(mcp.callTool(anyString(), anyString(), anyMap())).thenReturn("[]");
        PlatformAiUserScope.run(UID, () -> assertNull(svc.resolveFullNameViaMcp("测试")));
        when(mcp.callTool(anyString(), anyString(), anyMap())).thenThrow(new IllegalStateException("synthetic failure"));
        PlatformAiUserScope.run(UID, () -> assertNull(svc.resolveFullNameViaMcp("测试")));
        verifyNoInteractions(gateway);
    }

    @Test
    void explicitLookupRequiresAccountBeforeCheckingProviderCredentials() {
        when(providerResolver.resolve(ExternalServiceProvider.QICHACHA)).thenReturn(ExternalServiceProvider.PLATFORM);
        when(providerResolver.resolve(ExternalServiceProvider.PKULAW)).thenReturn(ExternalServiceProvider.PLATFORM);
        doThrow(new GatewayException(GatewayException.Kind.NOT_CONNECTED, "请登录"))
                .when(gateway).ensureConnected();
        for (String kind : List.of("COMPANY", "LAW", "CASE")) {
            GatewayException e = assertThrows(GatewayException.class,
                    () -> svc.lookupSelection(UID, PID, kind, "测试文字"));
            assertEquals(GatewayException.Kind.NOT_CONNECTED, e.getKind());
        }
        verify(gateway, never()).call(anyString(), anyString(), anyMap(), anyInt());
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
    }

    @Test
    void explicitLookupPreservesTopUpFailure() {
        when(providerResolver.resolve(ExternalServiceProvider.PKULAW)).thenReturn(ExternalServiceProvider.PLATFORM);
        when(gateway.call(anyString(), anyString(), anyMap(), anyInt()))
                .thenThrow(new GatewayException(GatewayException.Kind.NO_CREDITS, "请充值"));
        GatewayException e = assertThrows(GatewayException.class,
                () -> svc.lookupSelection(UID, PID, "LAW", "《中华人民共和国公司法》"));
        assertEquals(GatewayException.Kind.NO_CREDITS, e.getKind());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
    }

    /** 带 tokenUsage 的回包——不带的话记账那条断言永远是空的（真实通道一定会回 usage）。 */
    private static Response<AiMessage> modelReply(String text) {
        return Response.from(AiMessage.from(text), new dev.langchain4j.model.output.TokenUsage(120, 80));
    }

    private DocInsightService newService() {
        return new DocInsightService(runs, entityRepo, findingRepo, files, members, docText,
                chatModelFactory, tokenUsageService, qichacha, mcp, pkulaw, providerResolver, gateway, props,
                new ObjectMapper(), fileAccess);
    }

    private static ProjectFile doc() {
        ProjectFile f = new ProjectFile();
        f.setId(DOC);
        f.setProjectId(PID);
        f.setName("股权转让协议.docx");
        f.setIsFolder(false);
        f.setIsDeleted(false);
        return f;
    }

    /** 等到 run 走到某个终态；超时即失败（不要用 sleep 猜时间）。 */
    private DocInsightRun awaitStatus(Long runId, String status) throws Exception {
        for (int i = 0; i < 200; i++) {
            DocInsightRun r = runStore.get(runId);
            if (r != null && status.equals(r.getStatus())) return r;
            Thread.sleep(25);
        }
        DocInsightRun r = runStore.get(runId);
        return fail("run " + runId + " 没有走到 " + status + "，当前 "
                + (r == null ? "null" : r.getStatus() + " / " + r.getError()));
    }

    private DocInsightEntity entityOf(String kind) {
        return entityStore.values().stream().filter(e -> kind.equals(e.getKind())).findFirst()
                .orElseThrow(() -> new AssertionError("没有抽到 " + kind + " 实体"));
    }

    // ---------------------------------------------------------------- 解析到一半删案卷（dev-board#3032）

    /** 删案卷：案卷行和这个案卷的解析记录在同一刻没了。 */
    private void deleteCase(com.checkba.service.DeletedCases cases) {
        cases.delete(PID);
        runStore.clear();
        entityStore.clear();
        findingStore.clear();
    }

    private void awaitIdle() throws Exception {
        java.util.Set<?> inFlight = (java.util.Set<?>) org.springframework.test.util.ReflectionTestUtils.getField(svc, "inFlight");
        for (int i = 0; i < 200 && !inFlight.isEmpty(); i++) Thread.sleep(25);
        assertTrue(inFlight.isEmpty(), "解析还没停");
    }

    private void assertNothingLeft() {
        assertTrue(runStore.isEmpty(), "写回了解析记录");
        assertTrue(entityStore.isEmpty(), "写回了实体");
        assertTrue(findingStore.isEmpty(), "写回了发现");
    }

    @Test
    void aParseWhoseCaseIsDeletedAsksNothingMoreAndWritesNothing() throws Exception {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases();
        svc.setPresence(cases.presence);
        props.setChunkChars(50);
        props.setChunkOverlap(0);
        when(model.generate(anyList())).thenAnswer(inv -> {
            deleteCase(cases);
            return modelReply(MODEL_JSON);
        });

        svc.startParse(UID, PID, DOC);
        awaitIdle();

        verify(model, org.mockito.Mockito.times(1)).generate(anyList());
        verify(tokenUsageService).recordUsage(any(), any(), any(), any(), any());
        verifyNoInteractions(qichacha, mcp);
        assertNothingLeft();
    }

    @Test
    void lookupsStopWhenTheCaseIsDeletedMeanwhile() throws Exception {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases();
        svc.setPresence(cases.presence);
        // 正文里正则扫得到的法规排在前面，先查的是它；企业排在后面，不该再查
        when(mcp.callTool(anyString(), anyString(), anyMap())).thenAnswer(inv -> {
            deleteCase(cases);
            return "[]";
        });

        svc.startParse(UID, PID, DOC);
        awaitIdle();

        verify(mcp, org.mockito.Mockito.atLeastOnce()).callTool(anyString(), anyString(), anyMap());
        verifyNoInteractions(qichacha);
        assertNothingLeft();
    }

    @Test
    void aDeletedCaseCannotBeParsed() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases();
        svc.setPresence(cases.presence);
        cases.delete(PID);
        assertThrows(IllegalArgumentException.class, () -> svc.startParse(UID, PID, DOC));
        verify(model, never()).generate(anyList());
        assertNothingLeft();
        assertTrue(((java.util.Set<?>) org.springframework.test.util.ReflectionTestUtils.getField(svc, "inFlight")).isEmpty());
    }

    @Test
    void aFreshLookupIsNotWrittenIntoADeletedCase() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases();
        svc.setPresence(cases.presence);
        DocInsightEntity row = new DocInsightEntity();
        row.setId(77L);
        row.setRunId(1L);
        row.setProjectId(PID);
        row.setKind(DocInsightEntity.KIND_COMPANY);
        row.setName("京微资易科技有限公司");
        row.setNormKey("京微资易科技有限公司");
        entityStore.put(77L, row);
        when(qichacha.queryEciInfoJson(anyString())).thenAnswer(inv -> {
            deleteCase(cases);
            return QCC_FULL;
        });
        assertThrows(IllegalArgumentException.class, () -> svc.refreshEntity(UID, PID, 77L));
        assertNothingLeft();
    }

    @Test
    void aDeepReviewStopsAskingWhenTheCaseIsDeleted() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases();
        svc.setPresence(cases.presence);
        props.setChunkChars(50);
        props.setChunkOverlap(0);
        props.setDeepConcurrency(1);
        when(model.generate(anyList())).thenAnswer(inv -> {
            cases.delete(PID);
            return modelReply("{\"claims\":[],\"issues\":[]}");
        });
        ReviewResult result = svc.review(UID, PID, DOC, List.of(new ParagraphInput(0, "甲方应当按期付款。\n".repeat(400))), true, false);
        verify(model, org.mockito.Mockito.times(1)).generate(anyList());
        assertEquals(false, result.summary().get("deepComplete"));
    }

    // ---------------------------------------------------------------- 中间态与单飞

    @Test
    @DisplayName("两线程加32排队容量：拒绝可读且不留RUNNING/单飞占位，原任务照常完成")
    void saturatedParseQueueRejectsCleanlyAndRecovers() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        when(files.findById(anyLong())).thenAnswer(inv -> {
            ProjectFile file = doc();
            file.setId(inv.getArgument(0));
            return Optional.of(file);
        });
        when(docText.extractText(any())).thenAnswer(inv -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("test latch timed out");
            return "普通正文";
        });
        when(model.generate(anyList())).thenReturn(modelReply("{}"));
        List<StartResult> accepted = new ArrayList<>();
        try {
            accepted.add(svc.startParse(UID, PID, 100L));
            accepted.add(svc.startParse(UID, PID, 101L));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (long id = 102; id < 134; id++) accepted.add(svc.startParse(UID, PID, id));
            assertEquals("等待解析", runStore.get(accepted.get(2).runId()).getPhase());
            for (int retry = 0; retry < 2; retry++) {
                IllegalArgumentException busy = assertThrows(IllegalArgumentException.class,
                        () -> svc.startParse(UID, PID, 134L));
                assertTrue(busy.getMessage().contains("解析任务较多"));
                List<DocInsightRun> rejected = runStore.values().stream()
                        .filter(r -> r.getDocFileId().equals(134L)).toList();
                assertEquals(retry + 1, rejected.size(), "同文件重试应重新经过入队，不被残留单飞锁挡住");
                assertTrue(rejected.stream().allMatch(r -> DocInsightRun.STATUS_FAILED.equals(r.getStatus())
                        && r.getFinishedAt() != null && r.getError().contains("解析任务较多")));
            }
            assertTrue(accepted.stream().allMatch(a -> DocInsightRun.STATUS_RUNNING.equals(runStore.get(a.runId()).getStatus())));
            release.countDown();
            for (StartResult run : accepted) awaitStatus(run.runId(), DocInsightRun.STATUS_DONE);
            awaitStatus(svc.startParse(UID, PID, 134L).runId(), DocInsightRun.STATUS_DONE);
            verify(model, org.mockito.Mockito.times(35)).generate(anyList());
        } finally { release.countDown(); svc.shutdown(); }
    }

    @Test
    @DisplayName("startParse 先落 RUNNING 再异步跑；跑的过程中重复发起被拒")
    void 中间态与单飞() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(model.generate(anyList())).thenAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return modelReply(MODEL_JSON);
        });
        stubExternalsOk();

        StartResult started = svc.startParse(UID, PID, DOC);
        assertNotNull(started.runId());
        assertEquals(DocInsightRun.STATUS_RUNNING, started.status());

        assertTrue(entered.await(5, TimeUnit.SECONDS), "后台线程没有进到模型调用");
        DocInsightRun mid = runStore.get(started.runId());
        assertEquals(DocInsightRun.STATUS_RUNNING, mid.getStatus());
        assertNotNull(mid.getPhase(), "RUNNING 期间必须有可读进度短语");
        assertEquals("qwen/qwen3.7-flash", mid.getModel());

        IllegalStateException again = assertThrows(IllegalStateException.class,
                () -> svc.startParse(UID, PID, DOC));
        assertTrue(again.getMessage().contains("正在解析"), again.getMessage());

        release.countDown();
        DocInsightRun done = awaitStatus(started.runId(), DocInsightRun.STATUS_DONE);
        assertNull(done.getError());
        assertNotNull(done.getFinishedAt());
    }

    @Test
    @DisplayName("跑完一轮：三类实体各一个 + 一条数量矛盾；token 记账带模型 ID")
    void 完整跑通() throws Exception {
        stubExternalsOk();
        StartResult started = svc.startParse(UID, PID, DOC);
        DocInsightRun done = awaitStatus(started.runId(), DocInsightRun.STATUS_DONE);
        assertTrue(done.getPhase().contains("完成"), done.getPhase());

        assertEquals(3, entityStore.size(), "企业 / 法规 / 案例各一个（LLM 与正则抽到的同一个应当合并）");
        assertEquals("《中华人民共和国公司法》第二十条", entityOf(DocInsightEntity.KIND_LAW).getName());
        assertEquals("（2021）京01民终1234号", entityOf(DocInsightEntity.KIND_CASE).getName());

        assertEquals(1, findingStore.size());
        DocInsightFinding f = findingStore.get(0);
        assertEquals(DocInsightFinding.KIND_COUNT_MISMATCH, f.getKind());
        assertTrue(f.getDetailJson().contains("\"numberText\":\"58\""), f.getDetailJson());
        assertTrue(f.getDetailJson().contains("\"fixable\":true"), f.getDetailJson());

        verify(tokenUsageService).recordUsage(eq(PID), eq(UID), eq("qwen/qwen3.7-flash"), any(), eq(null));
    }

    // ---------------------------------------------------------------- 企查查降级链

    @Test
    @DisplayName("企查查：REST 按简称查不到 → MCP 模糊拿全称 → 用全称重打 REST 成功")
    void 企查查降级链() throws Exception {
        when(qichacha.queryEciInfoJson("京微资易科技"))
                .thenThrow(new RuntimeException("未查询到相关企业信息"));
        when(mcp.callTool(eq(DocInsightService.QICHACHA_MCP_SERVER), eq(DocInsightService.QICHACHA_MCP_TOOL), anyMap()))
                .thenReturn("{\"data\":[{\"企业名称\":\"京微资易科技有限公司\",\"统一社会信用代码\":\"91330100799655058B\"}]}");
        when(qichacha.queryEciInfoJson("京微资易科技有限公司")).thenReturn(QCC_FULL);
        stubPkulawUnavailable();

        StartResult started = svc.startParse(UID, PID, DOC);
        awaitStatus(started.runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity company = entityOf(DocInsightEntity.KIND_COMPANY);
        assertEquals(DocInsightEntity.RETRIEVAL_OK, company.getRetrievalStatus());
        assertEquals("qichacha+mcp", company.getRetrievalSource());
        assertTrue(company.getRetrievalJson().contains("91330100799655058B"), company.getRetrievalJson());
        assertTrue(company.getRetrievalJson().contains("股东"), "股东名单要一并存下来");
        verify(qichacha).queryEciInfoJson("京微资易科技有限公司");
    }

    @Test
    @DisplayName("企查查 MCP 也不可用时给可读原因，且不把它说成通道故障")
    void 企查查两条路都查不到() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenThrow(new RuntimeException("未查询到相关企业信息"));
        when(mcp.callTool(eq(DocInsightService.QICHACHA_MCP_SERVER), anyString(), anyMap()))
                .thenReturn("Error: Unknown MCP server: qichacha-company");
        stubPkulawUnavailable();

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        DocInsightEntity company = entityOf(DocInsightEntity.KIND_COMPANY);
        assertEquals(DocInsightEntity.RETRIEVAL_NOT_FOUND, company.getRetrievalStatus(),
                "查完了、上游说没有 ≠ 通道故障");
        assertTrue(company.getRetrievalNote().contains("未查询到该企业"), company.getRetrievalNote());
    }

    @Test
    @DisplayName("查无此企业时 note 只留人话，不拼上游原话「企业数据服务返回：【有效请求】…」（教程问题 110）")
    void 查无此企业不拼上游原话() throws Exception {
        String upstream = "企业数据服务返回：【有效请求】查询无结果";
        when(qichacha.queryEciInfoJson(anyString()))
                .thenThrow(new GatewayException(GatewayException.Kind.UPSTREAM_FAILED, upstream));
        when(mcp.callTool(eq(DocInsightService.QICHACHA_MCP_SERVER), anyString(), anyMap()))
                .thenReturn("Error: Unknown MCP server: qichacha-company");
        stubPkulawUnavailable();

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        DocInsightEntity company = entityOf(DocInsightEntity.KIND_COMPANY);
        assertEquals(DocInsightEntity.RETRIEVAL_NOT_FOUND, company.getRetrievalStatus());
        assertTrue(company.getRetrievalNote().contains("未查询到该企业"), company.getRetrievalNote());
        assertFalse(company.getRetrievalNote().contains("企业数据服务返回"), company.getRetrievalNote());
        assertFalse(company.getRetrievalNote().contains("【有效请求】"), company.getRetrievalNote());
    }

    @Test
    @DisplayName("全称重打仍查无结果：note 说「按全称仍未查询到」，不带上游原话（教程问题 110）")
    void 全称重打查无结果不拼上游原话() throws Exception {
        String upstream = "企业数据服务返回：【有效请求】查询无结果";
        when(qichacha.queryEciInfoJson("京微资易科技"))
                .thenThrow(new GatewayException(GatewayException.Kind.UPSTREAM_FAILED, upstream));
        when(mcp.callTool(eq(DocInsightService.QICHACHA_MCP_SERVER), eq(DocInsightService.QICHACHA_MCP_TOOL), anyMap()))
                .thenReturn("{\"data\":[{\"企业名称\":\"京微资易科技有限公司\",\"统一社会信用代码\":\"91330100799655058B\"}]}");
        when(qichacha.queryEciInfoJson("京微资易科技有限公司"))
                .thenThrow(new GatewayException(GatewayException.Kind.UPSTREAM_FAILED, upstream));
        stubPkulawUnavailable();

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        DocInsightEntity company = entityOf(DocInsightEntity.KIND_COMPANY);
        assertEquals(DocInsightEntity.RETRIEVAL_NOT_FOUND, company.getRetrievalStatus());
        assertTrue(company.getRetrievalNote().contains("京微资易科技有限公司"), company.getRetrievalNote());
        assertFalse(company.getRetrievalNote().contains("企业数据服务返回"), company.getRetrievalNote());
        assertFalse(company.getRetrievalNote().contains("【有效请求】"), company.getRetrievalNote());
    }

    @Test
    @DisplayName("网关失败是 UNAVAILABLE（不是查无此企业），并带结构化原因码 hint=NO_CREDITS")
    void 网关失败落不可用() throws Exception {
        when(qichacha.queryEciInfoJson(anyString()))
                .thenThrow(new GatewayException(GatewayException.Kind.NO_CREDITS, "账户 Credits 余额不足"));
        stubPkulawUnavailable();

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        DocInsightEntity company = entityOf(DocInsightEntity.KIND_COMPANY);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, company.getRetrievalStatus());
        assertEquals(DocInsightEntity.HINT_NO_CREDITS, company.getRetrievalHint());
        assertTrue(company.getRetrievalNote().contains("余额不足"), company.getRetrievalNote());
        verify(mcp, never()).callTool(eq(DocInsightService.QICHACHA_MCP_SERVER), anyString(), anyMap());
    }

    // ---------------------------------------------------------------- 法宝与案例

    @Test
    @DisplayName("法宝返回 Error: 前缀（点数耗尽是预期内）→ UNAVAILABLE，其余实体照常跑完")
    void 法宝不可用不连坐() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("get_article"), anyMap()))
                .thenReturn("Error: MCP call failed: 401 checking remaining points");

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity law = entityOf(DocInsightEntity.KIND_LAW);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, law.getRetrievalStatus());
        assertEquals(DocInsightService.PKULAW_SEMANTIC, law.getRetrievalSource());
        assertTrue(law.getRetrievalNote().contains("401"), law.getRetrievalNote());
        assertEquals(DocInsightEntity.RETRIEVAL_OK, entityOf(DocInsightEntity.KIND_COMPANY).getRetrievalStatus(),
                "一个通道挂了不该连坐另一类实体");
    }

    /** 上游 401 的原文：打包发出去的桌面端拿到的就是这一串（dev-board#688 D3 的截图）。 */
    static final String PKULAW_401 = "Error calling MCP server (401): "
            + "{\"code\":\"900902\",\"message\":\"Missing Credentials\","
            + "\"description\":\"Invalid Credentials. Make sure you have given the correct access token\"}";

    @Test
    @DisplayName("上游 401 Missing Credentials → 配置类失败：带 UNAUTHORIZED 原因码，正文里没有原始 JSON")
    void 法宝凭据被拒给原因码不给原始JSON() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("get_article"), anyMap()))
                .thenReturn(PKULAW_401);

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity law = entityOf(DocInsightEntity.KIND_LAW);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, law.getRetrievalStatus());
        assertEquals(DocInsightEntity.HINT_UNAUTHORIZED, law.getRetrievalHint(),
                "重试一百次也没用的配置状态：必须给结构化原因码，前端据它摆「去设置配置」按钮");
        String note = law.getRetrievalNote();
        assertTrue(note.contains("未配置"), note);
        assertFalse(note.contains("900902"), "上游的错误码不许打给用户：" + note);
        assertFalse(note.contains("Missing Credentials"), "上游原文不许打给用户：" + note);
        assertFalse(note.contains("{"), "原始 JSON 不许打给用户：" + note);
        assertFalse(note.contains("本次不可用"), "配置类失败不是等得来的等待：" + note);
        assertEquals(DocInsightEntity.HINT_UNAUTHORIZED, lawView().retrievalHint(), "原因码必须上到 REST 视图");
    }

    @Test
    @DisplayName("写作辅助卡片（选中文字 → 在线查询）走同一套判定：原因码上到视图，正文没有原始 JSON")
    void 写作辅助卡片凭据被拒复用同一套判定() {
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), anyString(), anyMap()))
                .thenReturn(PKULAW_401);

        EntityView view = svc.lookupSelection(UID, PID, "LAW", "《中华人民共和国公司法》第十五条");

        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, view.retrievalStatus());
        assertEquals(DocInsightEntity.HINT_UNAUTHORIZED, view.retrievalHint());
        assertTrue(view.retrievalNote().contains("未配置"), view.retrievalNote());
        assertFalse(view.retrievalNote().contains("900902"), view.retrievalNote());
        assertFalse(view.retrievalNote().contains("{"), view.retrievalNote());
    }

    @Test
    @DisplayName("非 401 的上游报错也不把 JSON 打给用户：正文只留人话 + 状态码，原文进日志")
    void 上游报错正文只留人话() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("get_article"), anyMap()))
                .thenReturn("Error calling MCP server (500): {\"error\":\"internal\",\"trace\":\"...\"}");

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity law = entityOf(DocInsightEntity.KIND_LAW);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, law.getRetrievalStatus());
        assertNull(law.getRetrievalHint(), "瞬时故障没有原因码，窗格照旧给「重试」");
        String note = law.getRetrievalNote();
        assertFalse(note.contains("{"), "原始 JSON 不许打给用户：" + note);
        assertFalse(note.contains("trace"), note);
        assertTrue(note.contains("500"), "状态码留着，用户报障时用得上：" + note);
    }

    @Test
    @DisplayName("案例通道未配置 → UNAVAILABLE 且写明原因；配上 server 名就自动接入")
    void 案例通道() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        stubPkulawUnavailable();

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        DocInsightEntity c = entityOf(DocInsightEntity.KIND_CASE);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, c.getRetrievalStatus());
        assertTrue(c.getRetrievalNote().contains("未配置"), c.getRetrievalNote());

        // 配上就走配置里的 server / tool，代码一行不改
        entityStore.clear();
        findingStore.clear();
        props.setCaseServer("some-judgment-mcp");
        props.setCaseTool("search_judgment");
        when(mcp.callTool(eq("some-judgment-mcp"), eq("search_judgment"), anyMap()))
                .thenReturn("{\"docs\":[{\"title\":\"判决书\"}]}");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        DocInsightEntity c2 = entityOf(DocInsightEntity.KIND_CASE);
        assertEquals(DocInsightEntity.RETRIEVAL_OK, c2.getRetrievalStatus());
        assertEquals("some-judgment-mcp", c2.getRetrievalSource());
    }

    // ---------------------------------------------------------------- 案号识别先导步

    static final String CASE_NO = "（2021）京01民终1234号";
    static final String CASE_TITLE = "甲与乙合同纠纷二审民事判决书";
    static final String ANHAO_HIT = """
            [{"text":"（2021）京01民终1234号","caseFlag":"（2021）京01民终1234号",
              "court":"北京市第一中级人民法院","title":"甲与乙合同纠纷二审民事判决书",
              "url":"https://www.pkulaw.com/pfnl/abc","gid":"abc"}]
            """;

    @Test
    @DisplayName("案号识别命中 → 改用判决书标题去打全文检索，识别结果一并存进 recognition")
    void 案号识别命中改用标题检索() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        stubPkulawUnavailable();
        stubCaseChannel();
        when(mcp.callTool(eq("pkulaw-case-number"), eq("anhao_recognition"), anyMap())).thenReturn(ANHAO_HIT);
        when(mcp.callTool(eq("pkulaw-case-semantic"), eq("search_case"), anyMap()))
                .thenReturn("{\"docs\":[{\"title\":\"甲与乙合同纠纷二审民事判决书\"}]}");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        // 裸案号语义搜命中率低，识别拿到标题就该改用标题
        verify(mcp).callTool(eq("pkulaw-case-semantic"), eq("search_case"), eq(Map.of("text", CASE_TITLE)));
        DocInsightEntity c = entityOf(DocInsightEntity.KIND_CASE);
        assertEquals(DocInsightEntity.RETRIEVAL_OK, c.getRetrievalStatus());
        assertTrue(c.getRetrievalJson().contains("recognition"), c.getRetrievalJson());
        assertTrue(c.getRetrievalJson().contains("北京市第一中级人民法院"), c.getRetrievalJson());
    }

    @Test
    @DisplayName("案号识别不可用 → 静默走原路（拿案号原文检索），不比没有这一步更差")
    void 案号识别失败走原路() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        stubPkulawUnavailable();
        stubCaseChannel();
        when(mcp.callTool(eq("pkulaw-case-number"), eq("anhao_recognition"), anyMap()))
                .thenReturn("Error: MCP call failed: 401 checking remaining points");
        when(mcp.callTool(eq("pkulaw-case-semantic"), eq("search_case"), anyMap()))
                .thenReturn("{\"docs\":[{\"title\":\"判决书\"}]}");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        verify(mcp).callTool(eq("pkulaw-case-semantic"), eq("search_case"), eq(Map.of("text", CASE_NO)));
        DocInsightEntity c = entityOf(DocInsightEntity.KIND_CASE);
        assertEquals(DocInsightEntity.RETRIEVAL_OK, c.getRetrievalStatus());
        assertFalse(c.getRetrievalJson().contains("recognition"), c.getRetrievalJson());
    }

    @Test
    @DisplayName("识别命中但全文检索没命中 → 仍记 OK（法院/标题/法宝链接已经是有用结果），note 写明只有这一半")
    void 识别命中而全文失败仍算命中() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        stubPkulawUnavailable();
        stubCaseChannel();
        when(mcp.callTool(eq("pkulaw-case-number"), eq("anhao_recognition"), anyMap())).thenReturn(ANHAO_HIT);
        when(mcp.callTool(eq("pkulaw-case-semantic"), eq("search_case"), anyMap()))
                .thenReturn("Error: MCP call failed: 401 checking remaining points");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity c = entityOf(DocInsightEntity.KIND_CASE);
        assertEquals(DocInsightEntity.RETRIEVAL_OK, c.getRetrievalStatus());
        assertEquals("pkulaw-case-number", c.getRetrievalSource());
        assertTrue(c.getRetrievalNote().contains("仅返回案号识别结果"), c.getRetrievalNote());
        assertTrue(c.getRetrievalJson().contains("https://www.pkulaw.com/pfnl/abc"), c.getRetrievalJson());
    }

    @Test
    @DisplayName("全文检索因余额不足失败、识别命中 → 记 OK 且原因码清掉（别对一条有结果的案例摆「去充值」）")
    void 识别命中后不留旧原因码() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(providerResolver.resolve(ExternalServiceProvider.PKULAW))
                .thenReturn(ExternalServiceProvider.PLATFORM);
        stubCaseChannel();
        stubGatewayRaw(ANHAO_HIT);
        when(gateway.call(eq("pkulaw"), eq("search_case"), anyMap(), anyInt()))
                .thenThrow(new GatewayException(GatewayException.Kind.NO_CREDITS, "账户 Credits 余额不足"));

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity c = entityOf(DocInsightEntity.KIND_CASE);
        assertEquals(DocInsightEntity.RETRIEVAL_OK, c.getRetrievalStatus());
        assertNull(c.getRetrievalHint(), "这一行最终是 OK，配置类引导不该挂在它上面");
    }

    // ---------------------------------------------------------------- 法条引用校验

    static final String CITATION_SERVER = "pkulaw-citation-validator";
    static final String AUTHORITATIVE = """
            {"title":"中华人民共和国公司法（2023 修订）","article_number":"20",
             "original_text":"公司股东应当遵守法律、行政法规和公司章程，依法行使股东权利。",
             "url":"https://www.pkulaw.com/chl/gsf20","implement_date":"2024-07-01"}
            """;
    /** 旧版条文，且它的原文正好就是文中这句引文的内容（引用条文第二十条对不上）。 */
    static final String OLD_VERSION_CANDIDATE = """
            {"title":"中华人民共和国公司法（2018 修正）","article_number":"16",
             "original_text":"本次交易由京微资易科技持有标的公司股权的，依照公司章程的规定…",
             "url":"https://www.pkulaw.com/chl/gsf2018"}
            """;
    /** 法宝按内容顺带返回的相邻条文：与引文内容不相干。 */
    static final String UNRELATED_NEIGHBOUR = """
            {"title":"中华人民共和国公司法（2023 修订）","article_number":"21",
             "original_text":"公司股东不得滥用股东权利损害公司或者其他股东的利益。",
             "url":"https://www.pkulaw.com/chl/gsf21"}
            """;

    @Test
    @DisplayName("条号查得到 → 权威原文回填进 LAW 实体的 authoritative，不产生发现")
    void 引用校验回填权威原文() throws Exception {
        stubExternalsOk();
        stubCitation("[" + AUTHORITATIVE + "]");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity law = entityOf(DocInsightEntity.KIND_LAW);
        assertTrue(law.getRetrievalJson() != null && law.getRetrievalJson().contains("authoritative"),
                String.valueOf(law.getRetrievalJson()));
        assertTrue(law.getRetrievalJson().contains("2024-07-01"), law.getRetrievalJson());
        assertTrue(citationFindings().isEmpty(), "查得到就不是发现");
    }

    @Test
    @DisplayName("条号在法宝检索不到（返回空数组）→ CITATION_NOT_FOUND，永不给一键修改")
    void 引用条号查不到() throws Exception {
        stubExternalsOk();
        stubCitation("[]");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        List<DocInsightFinding> found = citationFindings();
        assertEquals(1, found.size());
        DocInsightFinding f = found.get(0);
        assertEquals(DocInsightFinding.KIND_CITATION_NOT_FOUND, f.getKind());
        assertTrue(f.getTitle().contains("第二十条"), f.getTitle());
        assertTrue(f.getDetailJson().contains("\"citedArabic\":\"20\""), f.getDetailJson());
        assertTrue(f.getDetailJson().contains("\"fixable\":false"), f.getDetailJson());
        assertFalse(f.getDetailJson().contains("numberText"), "引用类发现绝不下发可替换的数字原文");
    }

    @Test
    @DisplayName("按内容定位到别的条号 → CITATION_MISMATCH，候选只提示人工核对（旧版重编号陷阱）")
    void 引用内容与条文不符() throws Exception {
        stubExternalsOk();
        stubCitation("[" + AUTHORITATIVE + "," + OLD_VERSION_CANDIDATE + "]");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        List<DocInsightFinding> found = citationFindings();
        assertEquals(1, found.size());
        DocInsightFinding f = found.get(0);
        assertEquals(DocInsightFinding.KIND_CITATION_MISMATCH, f.getKind());
        assertTrue(f.getDetailJson().contains("\"articleNumber\":\"16\""), f.getDetailJson());
        assertTrue(f.getDetailJson().contains("2018 修正"), f.getDetailJson());
        assertTrue(f.getDetailJson().contains("\"fixable\":false"), f.getDetailJson());
        assertFalse(f.getDetailJson().contains("numberText"), "条文重编号决定了机械改写条号必然出错");
        // 引用条目本身仍然回填成权威原文
        assertTrue(entityOf(DocInsightEntity.KIND_LAW).getRetrievalJson().contains("authoritative"));
    }

    @Test
    @DisplayName("内容定位只返回不相干的相邻条文 → 不报（相邻条文不等于引用有错）")
    void 相邻条文不是存疑() throws Exception {
        stubExternalsOk();
        stubCitation("[" + AUTHORITATIVE + "," + UNRELATED_NEIGHBOUR + "]");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        assertTrue(citationFindings().isEmpty(), citationFindings().toString());
    }

    /** P-2094（Q，RC 0.94.1 真实法宝）：三条正确引用全被标「存疑」、每条「2 处」、出处串到邻句。 */
    static final String P2094_TEXT = """
            P-2094 依据核验测试（QA 合成样本）
            本合同由甲方示例数据科技有限公司与乙方签订。
            依据《中华人民共和国民法典》第五百七十七条，当事人一方不履行合同义务的，应当承担违约责任。
            根据《民法典》第五百八十四条，损失赔偿额应当相当于因违约所造成的损失。
            另依《中华人民共和国公司法》第三条，公司是企业法人。
            """;
    static final Map<String, String> CIVIL_CODE = Map.of(
            "577", "当事人一方不履行合同义务或者履行合同义务不符合约定的，应当承担继续履行、采取补救措施或者赔偿损失等违约责任。",
            "578", "当事人一方明确表示或者以自己的行为表明不履行合同义务的，对方可以在履行期限届满前请求其承担违约责任。",
            "584", "当事人一方不履行合同义务或者履行合同义务不符合约定，造成对方损失的，损失赔偿额应当相当于因违约所造成的损失，"
                    + "包括合同履行后可以获得的利益；但是，不得超过违约一方订立合同时预见到或者应当预见到的因违约可能造成的损失。",
            "186", "因当事人一方的违约行为，损害对方人身权益、财产权益的，受损害方有权选择请求其承担违约责任或者侵权责任。",
            "3", "公司是企业法人，有独立的法人财产，享有法人财产权。",
            "585", "当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金，也可以约定因违约产生的损失赔偿额的计算方法。");

    @Test
    @DisplayName("P-2094：正确引用 + 法宝顺带的相邻条文 → 不报存疑；每条 1 处；出处是本句")
    void p2094正确引用不报存疑() throws Exception {
        when(docText.extractText(any())).thenReturn(P2094_TEXT);
        // 模型那条腿也摘同一处（短片段），与正则整句是同一处出现
        when(model.generate(anyList())).thenReturn(modelReply("""
                {"laws":[{"name":"《中华人民共和国民法典》","article":"第五百七十七条","quote":"依据《中华人民共和国民法典》第五百七十七条"},
                         {"name":"《民法典》","article":"第五百八十四条","quote":"损失赔偿额应当相当于因违约所造成的损失"}]}
                """));
        stubExternalsOk();
        props.setCitationServer(CITATION_SERVER);
        props.setCitationTool("adjust_provisions");
        when(mcp.callTool(eq(CITATION_SERVER), eq("adjust_provisions"), anyMap())).thenAnswer(inv -> {
            Map<?, ?> args = inv.getArgument(2);
            String no = String.valueOf(((Map<?, ?>) ((List<?>) args.get("userlaw")).get(0)).get("article_number"));
            String title = no.equals("3") ? "中华人民共和国公司法（2023 修订）" : "中华人民共和国民法典";
            StringBuilder reply = new StringBuilder("[").append(article(title, no));
            // 法宝按内容定位时总会顺带几条相邻条文（Q 看到的 578 / 186 / 577）
            for (String n : List.of("578", "186", "577")) if (!n.equals(no)) reply.append(',').append(article("中华人民共和国民法典", n));
            return reply.append(']').toString();
        });

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        assertTrue(citationFindings().isEmpty(), "三条引用都正确，不该有存疑：" + citationFindings());
        List<DocInsightEntity> laws = entityStore.values().stream()
                .filter(e -> DocInsightEntity.KIND_LAW.equals(e.getKind())).toList();
        assertEquals(3, laws.size(), laws.toString());
        for (DocInsightEntity law : laws) {
            com.fasterxml.jackson.databind.JsonNode ms = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(law.getMentionsJson());
            assertEquals(1, ms.size(), law.getName() + " 应当是 1 处：" + law.getMentionsJson());
            String quote = ms.get(0).get("quote").asText();
            assertEquals(1, quote.split("《", -1).length - 1, "出处不许串进邻句的引用：" + quote);
            assertTrue(P2094_TEXT.contains(quote), "出处必须逐字可定位：" + quote);
        }
    }

    @Test
    @DisplayName("P-2094 反例：584 的内容写成第五百八十五条 → 仍报存疑，候选是 584")
    void 条号写错仍报存疑() throws Exception {
        when(docText.extractText(any())).thenReturn("根据《民法典》第五百八十五条，损失赔偿额应当相当于因违约所造成的损失。\n");
        when(model.generate(anyList())).thenReturn(modelReply("{}"));
        stubExternalsOk();
        props.setCitationServer(CITATION_SERVER);
        props.setCitationTool("adjust_provisions");
        when(mcp.callTool(eq(CITATION_SERVER), eq("adjust_provisions"), anyMap())).thenReturn(
                "[" + article("中华人民共和国民法典", "585") + "," + article("中华人民共和国民法典", "584") + ","
                        + article("中华人民共和国民法典", "577") + "]");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        List<DocInsightFinding> found = citationFindings();
        assertEquals(1, found.size(), found.toString());
        assertEquals(DocInsightFinding.KIND_CITATION_MISMATCH, found.get(0).getKind());
        assertTrue(found.get(0).getDetailJson().contains("\"articleNumber\":\"584\""), found.get(0).getDetailJson());
        assertFalse(found.get(0).getDetailJson().contains("\"articleNumber\":\"577\""),
                "只列真正对得上的候选：" + found.get(0).getDetailJson());
    }

    private static String article(String title, String no) {
        return "{\"title\":\"" + title + "\",\"article_number\":\"" + no + "\",\"original_text\":\""
                + CIVIL_CODE.get(no) + "\",\"url\":\"https://www.pkulaw.com/x" + no + "\"}";
    }

    @Test
    @DisplayName("校验通道未配置 → 整步跳过（校验不可用 ≠ 引用有错）")
    void 引用校验未配置整步跳过() throws Exception {
        stubExternalsOk();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        verify(mcp, never()).callTool(eq(CITATION_SERVER), anyString(), anyMap());
        assertTrue(citationFindings().isEmpty());
    }

    @Test
    @DisplayName("校验通道自身报错 → 跳过该条，不产生发现")
    void 引用校验不可用不报发现() throws Exception {
        stubExternalsOk();
        stubCitation("Error: MCP call failed: 401 checking remaining points");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        assertTrue(citationFindings().isEmpty());
    }

    @Test
    @DisplayName("引用再多也最多校验 30 条，一份怪文档打不爆上游")
    void 引用校验上限() throws Exception {
        StringBuilder sb = new StringBuilder("引用清单：");
        for (int i = 1; i <= 35; i++) sb.append("《测试法》第").append(i).append("条；");
        when(docText.extractText(any())).thenReturn(sb.toString());
        when(model.generate(anyList())).thenReturn(modelReply("{}"));   // 只留正则那条腿
        stubExternalsOk();
        stubCitation("[" + AUTHORITATIVE + "]");

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        assertEquals(35, entityStore.size(), "35 条引用应当抽成 35 个 LAW 实体");
        verify(mcp, org.mockito.Mockito.times(30))
                .callTool(eq(CITATION_SERVER), eq("adjust_provisions"), anyMap());
    }

    // ---------------------------------------------------------------- 缓存

    @Test
    @DisplayName("7 天内同项目同实体的成功结果直接复用，不打上游")
    void 缓存复用() throws Exception {
        DocInsightEntity cached = new DocInsightEntity();
        cached.setRetrievalStatus(DocInsightEntity.RETRIEVAL_OK);
        cached.setRetrievalSource("qichacha");
        cached.setRetrievalJson("{\"basic\":{\"企业名称\":\"京微资易科技有限公司\"}}");
        cached.setFetchedAt(LocalDateTime.now().minusDays(1));
        when(entityRepo.findTop1ByProjectIdAndKindAndNormKeyAndRetrievalStatusAndFetchedAtAfterOrderByFetchedAtDesc(
                eq(PID), eq(DocInsightEntity.KIND_COMPANY), anyString(),
                eq(DocInsightEntity.RETRIEVAL_OK), any())).thenReturn(List.of(cached));
        stubPkulawUnavailable();

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity company = entityOf(DocInsightEntity.KIND_COMPANY);
        assertEquals(DocInsightEntity.RETRIEVAL_OK, company.getRetrievalStatus());
        assertEquals(cached.getRetrievalJson(), company.getRetrievalJson());
        verify(qichacha, never()).queryEciInfoJson(anyString());
    }

    @Test
    @DisplayName("单实体重新检索绕过缓存")
    void 重新检索绕过缓存() throws Exception {
        stubExternalsOk();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        DocInsightEntity company = entityOf(DocInsightEntity.KIND_COMPANY);

        // 摆一条「新鲜的缓存」在那儿：refresh 必须绕过它去打上游，否则「重新检索」按钮是假的
        DocInsightEntity stale = new DocInsightEntity();
        stale.setRetrievalStatus(DocInsightEntity.RETRIEVAL_OK);
        stale.setRetrievalSource("qichacha");
        stale.setRetrievalJson("{\"basic\":{\"企业名称\":\"缓存里的旧值\"}}");
        stale.setFetchedAt(LocalDateTime.now());
        when(entityRepo.findTop1ByProjectIdAndKindAndNormKeyAndRetrievalStatusAndFetchedAtAfterOrderByFetchedAtDesc(
                anyLong(), anyString(), anyString(), anyString(), any())).thenReturn(List.of(stale));

        EntityView v = svc.refreshEntity(UID, PID, company.getId());
        assertEquals(DocInsightEntity.RETRIEVAL_OK, v.retrievalStatus());
        assertNotNull(v.detail(), "单实体接口要带全量检索结果");
        assertFalse(v.detail().toString().contains("缓存里的旧值"), "refresh 必须绕过 7 天缓存");
        assertTrue(v.detail().toString().contains("91330100799655058B"));
    }

    // ---------------------------------------------------------------- 读取与瘦身

    @Test
    @DisplayName("列表不带检索详情，只给 hasDetail；findings 带完整 detail")
    void 列表瘦身而发现不瘦身() throws Exception {
        stubExternalsOk();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        InsightView view = svc.latest(UID, PID, DOC);
        assertEquals(DocInsightRun.STATUS_DONE, view.run().status());
        assertEquals(3, view.entities().size());
        EntityView company = view.entities().stream()
                .filter(e -> DocInsightEntity.KIND_COMPANY.equals(e.kind())).findFirst().orElseThrow();
        assertNull(company.detail(), "列表里不搬全文");
        assertTrue(company.hasDetail());
        assertFalse(company.mentions().isEmpty(), "出处要带上，前端靠它定位");

        assertEquals(1, view.findings().size());
        assertNotNull(view.findings().get(0).detail(), "一致性发现必须带完整 detail，否则一键修改没数据");
        assertTrue(view.findings().get(0).detail().path("claims").isArray());

        assertNotNull(svc.entityDetail(UID, PID, company.id()).detail());
    }

    @Test
    @DisplayName("没解析过时 run 为 null，不是报错")
    void 没解析过() {
        InsightView view = svc.latest(UID, PID, DOC);
        assertNull(view.run());
        assertTrue(view.entities().isEmpty());
    }

    // ---------------------------------------------------------------- 失败与鉴权

    @Test
    @DisplayName("读不出文字 → FAILED + 可读原因")
    void 读不出文字() throws Exception {
        when(docText.extractText(any())).thenReturn("   ");
        DocInsightRun r = awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_FAILED);
        assertTrue(r.getError().contains("读不出"), r.getError());
    }

    @Test
    @DisplayName("辅助模型未配置 → 整轮 FAILED，把「去设置里选一个」原样透出")
    void 辅助模型未配置() throws Exception {
        when(chatModelFactory.getSmallHelperModel())
                .thenThrow(new com.checkba.exception.FeatureNotConfiguredException("ai-aux-model", "辅助模型不在可用清单内"));
        DocInsightRun r = awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_FAILED);
        assertTrue(r.getError().contains("辅助模型"), r.getError());
    }

    @Test
    void extractionRechecksCreditsBeforeEveryChunkAndStopsAtEmptyBalance() throws Exception {
        props.setChunkChars(10000);
        props.setChunkOverlap(500);
        when(docText.extractText(any())).thenReturn("文".repeat(30000));
        when(model.generate(anyList())).thenReturn(modelReply("{}"));
        when(chatModelFactory.getSmallHelperModel()).thenReturn(model).thenThrow(
                new com.checkba.service.account.AccountException(
                        com.checkba.service.account.AccountException.Kind.CONFLICT, "请充值", "no_credits"));

        DocInsightRun run = awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_FAILED);

        assertTrue(run.getError().contains("请充值"), run.getError());
        verify(chatModelFactory, org.mockito.Mockito.times(2)).getSmallHelperModel();
        verify(model, org.mockito.Mockito.times(1)).generate(anyList());
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
    }

    @Test
    void extractionDoesNotSkipAccountFailureIntoAnotherPaidChunk() throws Exception {
        props.setChunkChars(10000);
        props.setChunkOverlap(500);
        when(docText.extractText(any())).thenReturn("文".repeat(30000));
        when(model.generate(anyList())).thenThrow(new com.checkba.service.account.AccountException(
                com.checkba.service.account.AccountException.Kind.NOT_CONNECTED, "请登录"));

        DocInsightRun run = awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_FAILED);

        assertTrue(run.getError().contains("请登录"), run.getError());
        verify(chatModelFactory, org.mockito.Mockito.times(1)).getSmallHelperModel();
        verify(model, org.mockito.Mockito.times(1)).generate(anyList());
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
    }

    @Test
    void aRawTabInsideAQuoteDoesNotLoseTheChunk() {
        // dev-board#2910: replayed from the blind test, a quote copied out of a table
        var parsed = DocInsightExtraction.parse(MODEL_JSON.replace("附表二：房产明细共 39 项", "房产明细\t39\t项"),
                new com.fasterxml.jackson.databind.ObjectMapper());
        assertTrue(parsed.valid());
        assertEquals(2, parsed.claims().size());
        assertEquals("房产明细\t39\t项", parsed.claims().get(1).quote());
    }

    @Test
    void otherRawControlCharactersStillInvalidateTheChunk() {
        var om = new com.fasterxml.jackson.databind.ObjectMapper();
        for (String control : List.of("\n", "\r", "\0")) {
            assertFalse(DocInsightExtraction.parse("{\"companies\":[{\"name\":\"甲公司" + control
                    + "乙公司\",\"quote\":\"甲\t公司\"}]}", om).valid());
        }
        assertTrue(DocInsightExtraction.parse("{\n\t\"companies\":\t[]\n}", om).valid(), "tabs between tokens");
    }

    @Test
    @DisplayName("单块模型输出坏掉只跳过这一块，不炸整轮")
    void 模型输出坏掉不炸整轮() throws Exception {
        when(model.generate(anyList())).thenReturn(modelReply("对不起，我不能这么做。"));
        stubPkulawUnavailable();
        DocInsightRun r = awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        assertNotNull(r);
        // 正则那条腿仍在：法规与案例照抽，但不能让用户以为完成了完整的 AI 核查。
        assertEquals(2, entityStore.size());
        assertTrue(r.getPhase().contains("1 个片段抽取失败"), r.getPhase());
    }

    @Test
    @DisplayName("三万字分四块，单块失败仍抽取尾部实体，并提示结论不完整")
    void longDocumentContinuesAfterFailedChunk() throws Exception {
        props.setChunkChars(10000);
        props.setChunkOverlap(500);
        String tail = "全文末尾有限公司";
        when(docText.extractText(any())).thenReturn("文".repeat(30000) + tail);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(model.generate(anyList())).thenAnswer(inv -> {
            int call = calls.incrementAndGet();
            if (call == 2) throw new IllegalStateException("upstream timeout");
            return modelReply(call == 4
                    ? "{\"companies\":[{\"name\":\"" + tail + "\",\"quote\":\"" + tail + "\"}]}"
                    : "{\"companies\":[]}");
        });
        DocInsightRun r = awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        assertEquals(4, calls.get());
        assertTrue(entityStore.values().stream().anyMatch(e -> tail.equals(e.getName())));
        assertTrue(r.getPhase().contains("1 个片段抽取失败"), r.getPhase());
        verify(tokenUsageService, org.mockito.Mockito.times(3)).recordUsage(eq(PID), eq(UID), anyString(), any(), any());
    }

    @Test
    @DisplayName("超出全文上限时明确显示仅解析前缀")
    void textLimitIsVisible() throws Exception {
        props.setMaxChars(30000);
        when(docText.extractText(any())).thenReturn("文".repeat(30001));
        when(model.generate(anyList())).thenReturn(modelReply("{}"));
        DocInsightRun r = awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        assertTrue(r.getPhase().contains("只解析了前 30000 字"), r.getPhase());
    }

    @Test
    void 解析要写权限而读结果只要读权限() {
        when(members.hasWritePermission(PID, UID)).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> svc.startParse(UID, PID, DOC));
        assertNotNull(svc.latest(UID, PID, DOC));

        when(members.hasReadPermission(PID, UID)).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> svc.latest(UID, PID, DOC));
        assertThrows(IllegalArgumentException.class, () -> svc.startParse(null, PID, DOC));
    }

    @Test
    @DisplayName("跨项目的 entityId 一律当作不存在")
    void 跨项目条目拒绝() throws Exception {
        stubExternalsOk();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);
        Long id = entityOf(DocInsightEntity.KIND_COMPANY).getId();

        when(members.hasReadPermission(2L, UID)).thenReturn(true);
        when(members.hasWritePermission(2L, UID)).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> svc.entityDetail(UID, 2L, id));
        assertThrows(IllegalArgumentException.class, () -> svc.refreshEntity(UID, 2L, id));
    }

    @Test
    void 文件夹与他项目文件不能解析() {
        ProjectFile folder = doc();
        folder.setId(11L);
        folder.setIsFolder(true);
        when(files.findById(11L)).thenReturn(Optional.of(folder));
        assertThrows(IllegalArgumentException.class, () -> svc.startParse(UID, PID, 11L));

        ProjectFile other = doc();
        other.setId(12L);
        other.setProjectId(2L);
        when(files.findById(12L)).thenReturn(Optional.of(other));
        assertThrows(IllegalArgumentException.class, () -> svc.startParse(UID, PID, 12L));
        assertThrows(IllegalArgumentException.class, () -> svc.startParse(UID, PID, null));
    }

    // ---------------------------------------------------------------- 辅助

    // ---------------------------------------------------------------- 平台网关（dev-board#395）

    /** 网关回包与 BYOK 档同形：JSON-RPC 正文放在 data.raw 里，由桌面端既有解析器解析。 */
    private void stubGatewayRaw(String raw) {
        try {
            com.fasterxml.jackson.databind.node.ObjectNode data = new ObjectMapper().createObjectNode();
            data.put("raw", raw);
            when(gateway.call(eq("pkulaw"), anyString(), anyMap(), anyInt()))
                    .thenReturn(new PlatformGatewayClient.Result(data, 1, 1, "call"));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("平台档：法规/案号识别/判决书/引用校验全部走网关，一次法宝 MCP 都不打")
    void 平台档法宝全部走网关() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(providerResolver.resolve(ExternalServiceProvider.PKULAW))
                .thenReturn(ExternalServiceProvider.PLATFORM);
        stubCaseChannel();
        props.setCitationServer(CITATION_SERVER);
        props.setCitationTool("adjust_provisions");
        stubGatewayRaw(ANHAO_HIT);

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        // op 就是法宝的工具名；端点写死在网关服务端
        verify(gateway).call(eq("pkulaw"), eq("get_article"), anyMap(), anyInt());
        verify(gateway).call(eq("pkulaw"), eq("anhao_recognition"), anyMap(), anyInt());
        verify(gateway).call(eq("pkulaw"), eq("search_case"), anyMap(), anyInt());
        verify(gateway).call(eq("pkulaw"), eq("adjust_provisions"), anyMap(), anyInt());
        // 打包态的桌面端没有法宝 token，直连 MCP 只会换回 401 Missing Credentials
        verify(mcp, never()).callTool(startsWith("pkulaw"), anyString(), anyMap());

        assertEquals(DocInsightEntity.RETRIEVAL_OK, entityOf(DocInsightEntity.KIND_LAW).getRetrievalStatus());
        assertEquals(DocInsightEntity.RETRIEVAL_OK, entityOf(DocInsightEntity.KIND_CASE).getRetrievalStatus());
    }

    @Test
    @DisplayName("平台档余额不足：UNAVAILABLE + hint=NO_CREDITS，原因保留，不当成查无此条文")
    void 平台档网关失败落不可用() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(providerResolver.resolve(ExternalServiceProvider.PKULAW))
                .thenReturn(ExternalServiceProvider.PLATFORM);
        when(gateway.call(eq("pkulaw"), anyString(), anyMap(), anyInt()))
                .thenThrow(new GatewayException(GatewayException.Kind.NO_CREDITS, "账户 Credits 余额不足"));

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity law = entityOf(DocInsightEntity.KIND_LAW);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, law.getRetrievalStatus());
        assertEquals(DocInsightEntity.HINT_NO_CREDITS, law.getRetrievalHint());
        assertTrue(law.getRetrievalNote().contains("余额不足"), law.getRetrievalNote());
        assertFalse(law.getRetrievalNote().contains("本次不可用"), law.getRetrievalNote());
        assertEquals(DocInsightEntity.HINT_NO_CREDITS, lawView().retrievalHint(), "原因码必须上到 REST 视图");
    }

    @Test
    @DisplayName("平台档未连接账户：配置类失败不说「本次不可用」（恒定状态，等不来）")
    void 未连接账户不说本次不可用() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(providerResolver.resolve(ExternalServiceProvider.PKULAW))
                .thenReturn(ExternalServiceProvider.PLATFORM);
        when(gateway.call(eq("pkulaw"), anyString(), anyMap(), anyInt()))
                .thenThrow(new GatewayException(GatewayException.Kind.NOT_CONNECTED, "尚未连接 AI WorkDeck 账户"));

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity law = entityOf(DocInsightEntity.KIND_LAW);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, law.getRetrievalStatus());
        assertFalse(law.getRetrievalNote().contains("本次不可用"), law.getRetrievalNote());
        assertEquals(DocInsightEntity.HINT_NOT_CONNECTED, lawView().retrievalHint());
    }

    @Test
    @DisplayName("本机没有该通道凭证：note 说「未配置」，不说「本次不可用」（那是等不来的等待）")
    void 未配置凭证不说本次不可用() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), anyString(), anyMap()))
                .thenReturn(com.checkba.service.ai.mcp.McpProvider.NO_CREDENTIAL_PREFIX
                        + DocInsightService.PKULAW_SEMANTIC);

        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity law = entityOf(DocInsightEntity.KIND_LAW);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, law.getRetrievalStatus());
        assertTrue(law.getRetrievalNote().contains("未配置"), law.getRetrievalNote());
        assertFalse(law.getRetrievalNote().contains("本次不可用"), law.getRetrievalNote());
        assertEquals(DocInsightEntity.HINT_NO_CREDENTIAL, lawView().retrievalHint());
    }

    @Test
    @DisplayName("上游明确回空 = NOT_FOUND，且按「跑完了」计进摘要（不是检索成功 0 个）")
    void 未命中算跑完的检索() throws Exception {
        when(qichacha.queryEciInfoJson(anyString()))
                .thenThrow(new RuntimeException("未查询到相关企业信息"));
        when(mcp.callTool(eq(DocInsightService.QICHACHA_MCP_SERVER), anyString(), anyMap()))
                .thenReturn("Error: Unknown MCP server: qichacha-company");
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), anyString(), anyMap())).thenReturn("[]");

        DocInsightRun done = awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        assertEquals(DocInsightEntity.RETRIEVAL_NOT_FOUND, entityOf(DocInsightEntity.KIND_LAW).getRetrievalStatus());
        assertEquals(DocInsightEntity.RETRIEVAL_NOT_FOUND,
                entityOf(DocInsightEntity.KIND_COMPANY).getRetrievalStatus());
        assertTrue(done.getPhase().contains("未命中 2 个"),
                "未命中必须单列，否则用户读到的是「一次都没查成」：" + done.getPhase());
        assertFalse(entityOf(DocInsightEntity.KIND_LAW).getRetrievalNote().contains("hi@aiworkdeck.com"),
                "查无此条文不该指向客服");
    }

    @Test
    @DisplayName("瞬时失败（上游故障）不带原因码：窗格照旧给「本次不可用」+ 重试")
    void 瞬时失败不带原因码() throws Exception {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        when(providerResolver.resolve(ExternalServiceProvider.PKULAW))
                .thenReturn(ExternalServiceProvider.PLATFORM);
        when(gateway.call(eq("pkulaw"), anyString(), anyMap(), anyInt()))
                .thenThrow(new GatewayException(GatewayException.Kind.UPSTREAM_FAILED, "上游供应商超时"));

        awaitStatus(newService().startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity law = entityOf(DocInsightEntity.KIND_LAW);
        assertEquals(DocInsightEntity.RETRIEVAL_UNAVAILABLE, law.getRetrievalStatus());
        assertNull(law.getRetrievalHint(), "瞬时故障重试是真出路，不许摆成配置引导");
        assertTrue(law.getRetrievalNote().contains("本次不可用"), law.getRetrievalNote());
        assertTrue(law.getRetrievalNote().contains("稍后重试"), law.getRetrievalNote());
    }

    // ---------------------------------------------------------------- 文档实体（DOC，dev-board#541）

    /** 五处书名号：四份指向项目文件（含一份只在文件夹上同名），一处是法规。 */
    static final String DOC_TEXT = """
            本次交易的租赁安排见《房屋租赁合同》，另见《北京房屋租赁合同》补充说明，
            表决程序见《股东会决议》，核查范围见《尽职调查清单》。
            法律依据为《中华人民共和国公司法》，另有《海外架构备忘录》一份。
            """;

    /**
     * 项目文件树：三份能对上的文件（相等 / 带序号前缀 / 带括号注记），外加一个<b>同名文件夹</b>
     * ——文件夹不算数，《海外架构备忘录》照样得落「项目里缺这份」。
     */
    private void stubDocProject() throws Exception {
        when(docText.extractText(any())).thenReturn(DOC_TEXT);
        when(model.generate(anyList())).thenReturn(modelReply("{}"));
        when(files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(PID)).thenReturn(List.of(
                projectFile(21L, "房屋租赁合同.docx", "/p/1/房屋租赁合同.docx", false),
                projectFile(22L, "04-股东会决议.docx", "/p/1/04-股东会决议.docx", false),
                projectFile(23L, "尽职调查清单（2021）.xlsx", "/p/1/尽职调查清单（2021）.xlsx", false),
                projectFile(24L, "海外架构备忘录", null, true)));
        stubPkulawUnavailable();
    }

    private static ProjectFile projectFile(Long id, String name, String path, boolean folder) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(PID);
        f.setName(name);
        f.setFilePath(path);
        f.setIsFolder(folder);
        f.setIsDeleted(false);
        return f;
    }

    private List<DocInsightEntity> docEntities() {
        return entityStore.values().stream()
                .filter(e -> DocInsightEntity.KIND_DOC.equals(e.getKind()))
                .sorted(Comparator.comparing(DocInsightEntity::getId)).toList();
    }

    private DocInsightEntity docEntity(String normKey) {
        return docEntities().stream().filter(e -> normKey.equals(e.getNormKey())).findFirst()
                .orElseThrow(() -> new AssertionError("没有 normKey=" + normKey + " 的 DOC 实体，实到 "
                        + docEntities().stream().map(DocInsightEntity::getNormKey).toList()));
    }

    @Test
    @DisplayName("书名号分流：法规体裁仍归 LAW，其余书名号才当 DOC 候选")
    void 书名号分流() throws Exception {
        stubDocProject();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        assertEquals("《中华人民共和国公司法》", entityOf(DocInsightEntity.KIND_LAW).getName());
        assertTrue(docEntities().stream().noneMatch(e -> e.getName().contains("公司法")),
                "同一个书名号只能落一类，《公司法》不许再被当成项目文件");
        assertTrue(docEntities().stream().anyMatch(e -> e.getName().contains("房屋租赁合同")),
                "《房屋租赁合同》要抽成 DOC 候选");
        assertEquals("海外架构备忘录", docEntity("海外架构备忘录").getName(),
                "展示名是文中的写法，不带书名号");
    }

    @Test
    @DisplayName("候选对上项目文件：相等 / 去序号前缀 / 去括号注记三种都命中，detail 带 fileId")
    void 文档命中项目文件() throws Exception {
        stubDocProject();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        for (long fileId : new long[]{21L, 22L, 23L}) {
            DocInsightEntity row = docEntity("file:" + fileId);
            assertEquals(DocInsightEntity.RETRIEVAL_OK, row.getRetrievalStatus(), "file:" + fileId);
            assertEquals("project-file", row.getRetrievalSource());
            assertNull(row.getRetrievalHint());
            assertTrue(row.getRetrievalJson().contains("\"fileId\":" + fileId), row.getRetrievalJson());
        }
        assertTrue(docEntity("file:22").getRetrievalJson().contains("04-股东会决议.docx"),
                "detail 要带真实文件名，窗格照它显示");

        EntityView view = svc.latest(UID, PID, DOC).entities().stream()
                .filter(e -> "file:21".equals(e.normKey())).findFirst().orElseThrow();
        assertTrue(view.hasDetail(), "命中的 DOC 行必须 hasDetail=true，前端才会去拿 fileId");
        assertNull(view.detail(), "列表照旧瘦身");
        assertNotNull(svc.entityDetail(UID, PID, view.id()).detail().get("fileId"));
    }

    @Test
    @DisplayName("项目里没有对应文件（同名文件夹不算）：落 NOT_FOUND，不带原因码也不提重试")
    void 文档未命中() throws Exception {
        stubDocProject();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        DocInsightEntity miss = docEntity("海外架构备忘录");
        assertEquals(DocInsightEntity.RETRIEVAL_NOT_FOUND, miss.getRetrievalStatus(),
                "文档提到但项目里缺这份，是文档的线索不是通道故障");
        assertTrue(miss.getRetrievalNote().contains("项目中未找到该文件"), miss.getRetrievalNote());
        assertNull(miss.getRetrievalHint());
        assertFalse(miss.getRetrievalNote().contains("重试"), miss.getRetrievalNote());
        assertNull(miss.getRetrievalJson());
    }

    @Test
    @DisplayName("多处提到同一份文件合并成一个实体，出处累加")
    void 同一文件多处提及合并() throws Exception {
        stubDocProject();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        assertEquals(4, docEntities().size(),
                "《房屋租赁合同》与《北京房屋租赁合同》指的是同一份文件，窗格里只该有一条：实到 "
                        + docEntities().stream().map(DocInsightEntity::getNormKey).toList());
        DocInsightEntity row = docEntity("file:21");
        assertTrue(row.getMentionsJson().contains("北京房屋租赁合同"), row.getMentionsJson());
        assertTrue(row.getMentionsJson().contains("本次交易的租赁安排见"), row.getMentionsJson());
    }

    @Test
    @DisplayName("重新检索对 DOC 是空操作：不打外部库，也不把已判好的状态覆盖成 UNAVAILABLE")
    void 重新检索不覆盖文档状态() throws Exception {
        stubDocProject();
        awaitStatus(svc.startParse(UID, PID, DOC).runId(), DocInsightRun.STATUS_DONE);

        EntityView hit = svc.refreshEntity(UID, PID, docEntity("file:21").getId());
        assertEquals(DocInsightEntity.RETRIEVAL_OK, hit.retrievalStatus());
        assertEquals(21, hit.detail().get("fileId").asLong());

        EntityView miss = svc.refreshEntity(UID, PID, docEntity("海外架构备忘录").getId());
        assertEquals(DocInsightEntity.RETRIEVAL_NOT_FOUND, miss.retrievalStatus(),
                "落到 default 分支会说成「未知实体类型 / 本次不可用」——那是给用户的假故障");
        assertTrue(miss.retrievalNote().contains("项目中未找到该文件"), miss.retrievalNote());
        verify(qichacha, never()).queryEciInfoJson(startsWith("海外"));
    }

    @Test
    @DisplayName("即时本地审校读取未保存段落且零模型零外部调用零持久化")
    void localReviewIsPureAndNonPersistent() {
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(7, "第一条 定义"),
                new ParagraphInput(8, "第三条 价款为____元")), false, true);

        assertEquals("body", result.scope());
        assertTrue(result.truncated());
        assertTrue(result.findings().stream().anyMatch(f -> "NUMBERING".equals(f.kind())));
        assertTrue(result.findings().stream().anyMatch(f -> "PLACEHOLDER".equals(f.kind())
                && f.paragraphIndex() == 8 && f.expectedParagraph().contains("____")));
        verify(chatModelFactory, never()).getAuxChatModel();
        verify(chatModelFactory, never()).getSmallHelperModel();
        verify(chatModelFactory, never()).ensurePaidAccess(any());
        verify(gateway, never()).ensureConnected();
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
        verify(runs, never()).save(any());
        verify(findingRepo, never()).save(any());
    }

    @Test
    void localReviewPreservesNativeNumberingAndOriginalAnchorWithoutPaidCalls() throws Exception {
        ParagraphInput paragraph = new ObjectMapper().readValue("""
                {"index":7,"text":"2. 工作计划","numbering":
                  {"available":true,"label":"2.","listId":"list-a","level":0,"hasLabel":true}}
                """, ParagraphInput.class);
        ReviewResult result = svc.review(UID, PID, DOC, List.of(paragraph), false, false);
        var finding = result.findings().stream().filter(f -> "NUMBERING".equals(f.kind())
                && f.message().contains("自动编号与手写编号重复")).findFirst().orElseThrow();
        assertEquals(7, finding.paragraphIndex());
        assertEquals("2. 工作计划", finding.expectedParagraph());
        assertEquals(finding.quote(), paragraph.text().substring(finding.start(), finding.end()));
        assertNull(finding.replacement());
        assertEquals(1, result.summary().get("numberingKnownParagraphs"));
        assertEquals(0, result.summary().get("numberingUnknownParagraphs"));
        ReviewResult legacy = svc.review(UID, PID, DOC, List.of(new ParagraphInput(0, "正文")), false, false);
        assertEquals(1, legacy.summary().get("numberingUnknownParagraphs"));
        verify(chatModelFactory, never()).getAuxChatModel(any(java.time.Duration.class));
        verify(chatModelFactory, never()).ensurePaidAccess(any());
        verify(gateway, never()).ensureConnected();
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
        verify(runs, never()).save(any());
        verify(findingRepo, never()).save(any());
    }

    @Test
    void deepReviewPreservesAccountErrorInsteadOfPartialResult() {
        when(chatModelFactory.getAuxChatModel(any(java.time.Duration.class))).thenThrow(
                new com.checkba.service.account.AccountException(
                        com.checkba.service.account.AccountException.Kind.CONFLICT, "请充值", "no_credits"));
        com.checkba.service.account.AccountException error = assertThrows(
                com.checkba.service.account.AccountException.class,
                () -> svc.review(UID, PID, DOC, List.of(new ParagraphInput(0, "测试审校文字")), true, false));
        assertEquals("no_credits", error.getReason());
        verify(model, never()).generate(anyList());
    }

    @Test
    @DisplayName("深入审校仅显式调用辅助模型并返回可定位的数量矛盾")
    void deepReviewExtractsClaimsWithoutRetrieval() {
        when(model.generate(anyList())).thenAnswer(inv -> {
            assertEquals(UID, PlatformAiUserScope.current(), "平台计费身份必须包住模型调用");
            return modelReply(MODEL_JSON.substring(0, MODEL_JSON.lastIndexOf('}')) + ",\"issues\":[]}");
        });
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, "标的公司名下房产共 58 项。"),
                new ParagraphInput(1, "附表二：房产明细共 39 项。")), true, false);

        assertTrue(result.deep());
        assertTrue(result.findings().stream().anyMatch(f -> "COUNT_MISMATCH".equals(f.kind())
                && f.paragraphIndex() == 0 && f.related().size() == 1));
        verify(chatModelFactory).getAuxChatModel(any(java.time.Duration.class));
        verify(tokenUsageService).recordUsage(eq(PID), eq(UID), anyString(), any(), eq(null));
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
        verify(runs, never()).save(any());
    }

    @Test
    @DisplayName("三万字深入审校单块超时：重试一次后仍失败则保留先前发现并标记不完整")
    void deepReviewPreservesFindingsAfterFailedChunk() {
        props.setDeepConcurrency(1);   // 本例验证逐块顺序下的重试/止损/预算契约；并发分发见 deepReviewOfALongContract*
        props.setChunkChars(10000);
        props.setChunkOverlap(500);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(model.generate(anyList())).thenAnswer(inv -> {
            int call = calls.incrementAndGet();
            // 第二块两次都超时（一次原调用 + 一次服务端重试），耗尽本轮重试上限
            if (call == 2 || call == 3) throw new IllegalStateException("upstream timeout");
            return modelReply(call == 1
                    ? MODEL_JSON.substring(0, MODEL_JSON.lastIndexOf('}')) + ",\"issues\":[]}"
                    : "{\"claims\":[],\"issues\":[]}");
        });
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, TEXT),
                new ParagraphInput(1, "文".repeat(15000)),
                new ParagraphInput(2, "文".repeat(15000))), true, false);
        assertEquals(3, calls.get(), "重试上限是一轮一次：不能对同一块无限重试，也不能继续后面的收费块");
        assertEquals(false, result.summary().get("deepComplete"));
        assertEquals("DEEP_TIMEOUT", result.summary().get("deepReason"));
        assertEquals(true, result.summary().get("deepRetried"));
        assertTrue(result.findings().stream().anyMatch(f -> "COUNT_MISMATCH".equals(f.kind())));
        verify(tokenUsageService, org.mockito.Mockito.times(1)).recordUsage(eq(PID), eq(UID), anyString(), any(), eq(null));
    }

    @Test
    @DisplayName("深入审校在105秒总预算耗尽后停止新调用，返回已完成块")
    void deepReviewStopsAtTotalDeadline() {
        props.setDeepConcurrency(1);   // 本例验证逐块顺序下的重试/止损/预算契约；并发分发见 deepReviewOfALongContract*
        props.setChunkChars(10000);
        var clock = new java.util.concurrent.atomic.AtomicLong();
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "nanoTime",
                (java.util.function.LongSupplier) clock::get);
        var budgets = new java.util.ArrayList<java.time.Duration>();
        when(chatModelFactory.getAuxChatModel(any(java.time.Duration.class))).thenAnswer(inv -> {
            budgets.add(inv.getArgument(0));
            return model;
        });
        when(model.generate(anyList())).thenAnswer(inv -> {
            clock.addAndGet(java.time.Duration.ofSeconds(60).toNanos());
            return modelReply("{\"claims\":[],\"issues\":[]}");
        });
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, "文".repeat(15000)), new ParagraphInput(1, "文".repeat(15000))), true, false);
        // 首块只拿 105-35=70 秒：还留着那一次重试时必须给它留出预算，否则一个挂死的调用
        // 会吃光整个 105 秒、什么都不返回（D4 现场）。重试用掉之后才允许用满剩余预算。
        assertEquals(List.of(java.time.Duration.ofSeconds(70), java.time.Duration.ofSeconds(45)), budgets);
        assertEquals(false, result.summary().get("deepComplete"));
        verify(model, org.mockito.Mockito.times(2)).generate(anyList());
    }

    // ---------- dev-board#1903：300 页合同 19 块，逐块顺序在预算里只跑得完前 5 块 ----------

    /** 按比例缩小深入审校的时间常量（总预算 3s / 重试预留 1s / 最短一次 150ms），用真实时间验证并发。 */
    private void scaleDeepBudget() {
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "deepBudget",
                new DocInsightService.DeepBudget(java.time.Duration.ofMillis(3000).toNanos(),
                        java.time.Duration.ofMillis(1000).toNanos(), java.time.Duration.ofMillis(150).toNanos()));
    }

    /** 19 块的长合同（每段 9500 字，块长 10000、重叠 500），每段带编号以便区分。 */
    private List<ParagraphInput> longContract() {
        props.setChunkChars(10000);
        props.setChunkOverlap(500);
        List<ParagraphInput> out = new ArrayList<>();
        for (int i = 0; i < 19; i++) out.add(new ParagraphInput(i, "第" + (i + 1) + "条" + "文".repeat(9490)));
        String text = out.stream().map(ParagraphInput::text).collect(java.util.stream.Collectors.joining("\n"));
        assertEquals(19, DocInsightExtraction.chunks(text, 10000, 500).size(), "前提：与真机日志同样是 19 块");
        return out;
    }

    @Test
    @DisplayName("300 页合同 19 块：在总预算内审完全部块，平台计费身份跟到每个工作线程")
    void deepReviewOfALongContractCoversEveryChunk() {
        scaleDeepBudget();
        List<ParagraphInput> inputs = longContract();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var inFlight = new java.util.concurrent.atomic.AtomicInteger();
        var maxInFlight = new java.util.concurrent.atomic.AtomicInteger();
        var wrongScope = new java.util.concurrent.atomic.AtomicInteger();
        when(model.generate(anyList())).thenAnswer(inv -> {
            if (!Long.valueOf(UID).equals(PlatformAiUserScope.current())) wrongScope.incrementAndGet();
            calls.incrementAndGet();
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try { Thread.sleep(300); } finally { inFlight.decrementAndGet(); }   // 每块 300ms：顺序跑要 5.7s，超出 3s 预算
            return modelReply("{\"claims\":[],\"issues\":[]}");
        });
        ReviewResult result = svc.review(UID, PID, DOC, inputs, true, false);

        assertEquals(true, result.summary().get("deepComplete"), "全部块都应在预算内审完：" + result.summary());
        assertEquals(19, calls.get());
        assertEquals(0, wrongScope.get(), "每个工作线程里都必须是发起用户的平台计费身份");
        assertTrue(maxInFlight.get() > 1 && maxInFlight.get() <= props.getDeepConcurrency(),
                "并发度应受 deep-concurrency 约束：实测同时在途 " + maxInFlight.get());
    }

    /** 记同时在途的模型调用数；每次调用睡 sleepMs。 */
    private java.util.concurrent.atomic.AtomicInteger stubConcurrentModel(long sleepMs,
            java.util.concurrent.atomic.AtomicInteger calls) {
        var inFlight = new java.util.concurrent.atomic.AtomicInteger();
        var maxInFlight = new java.util.concurrent.atomic.AtomicInteger();
        when(model.generate(anyList())).thenAnswer(inv -> {
            calls.incrementAndGet();
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try { Thread.sleep(sleepMs); } finally { inFlight.decrementAndGet(); }
            return modelReply("{\"claims\":[],\"issues\":[]}");
        });
        return maxInFlight;
    }

    @Test
    @DisplayName("辅助模型走本机 Ollama：逐块顺序，不并发（本机一次只跑一个请求，排队的会超时）")
    void deepReviewOnLocalOllamaRunsChunksOneAtATime() {
        // 本地模型按次慢得多：放宽到 6 秒预算，只看并发度
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "deepBudget",
                new DocInsightService.DeepBudget(java.time.Duration.ofMillis(6000).toNanos(),
                        java.time.Duration.ofMillis(1000).toNanos(), java.time.Duration.ofMillis(150).toNanos()));
        List<ParagraphInput> inputs = longContract();
        when(chatModelFactory.resolveTarget(anyString(), anyBoolean())).thenReturn(
                new com.checkba.service.ai.ChatModelFactory.ResolvedTarget(
                        com.checkba.config.AiModelProperties.Provider.OLLAMA, "qwen3:8b"));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var maxInFlight = stubConcurrentModel(100, calls);
        ReviewResult result = svc.review(UID, PID, DOC, inputs, true, false);
        assertEquals(1, maxInFlight.get(), "本机模型不许并发");
        assertEquals(19, calls.get());
        assertEquals(true, result.summary().get("deepComplete"), result.summary().toString());
    }

    @Test
    @DisplayName("全服务器共用的在途调用上限：单轮并发度再高也不超过它")
    void deepReviewRespectsTheServerWideCallCap() {
        scaleDeepBudget();
        props.setDeepMaxConcurrentCalls(3);
        List<ParagraphInput> inputs = longContract();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var maxInFlight = stubConcurrentModel(200, calls);
        ReviewResult result = svc.review(UID, PID, DOC, inputs, true, false);
        assertTrue(maxInFlight.get() <= 3, "全局上限 3，实测同时在途 " + maxInFlight.get());
        assertEquals(19, calls.get());
        assertEquals(true, result.summary().get("deepComplete"), result.summary().toString());
    }

    @Test
    @DisplayName("全局名额在预算内等不到：按预算耗尽报，不冒充完整")
    void deepReviewReportsBudgetWhenNoServerSlotFreesInTime() throws Exception {
        scaleDeepBudget();
        props.setDeepMaxConcurrentCalls(1);
        java.util.concurrent.Semaphore slots = (java.util.concurrent.Semaphore)
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(svc, "deepCallSlots");
        slots.acquire();   // 别的审校占着唯一的名额
        try {
            ReviewResult result = svc.review(UID, PID, DOC, longContract(), true, false);
            assertEquals(false, result.summary().get("deepComplete"));
            assertEquals("DEEP_BUDGET", result.summary().get("deepReason"));
            verify(model, never()).generate(anyList());
        } finally {
            slots.release();
        }
    }

    @Test
    @DisplayName("分发线程被中断：未审的块不能报完整")
    void deepReviewInterruptedIsNotComplete() throws Exception {
        scaleDeepBudget();
        List<ParagraphInput> inputs = longContract();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        stubConcurrentModel(400, calls);
        var holder = new java.util.concurrent.atomic.AtomicReference<ReviewResult>();
        Thread caller = new Thread(() -> holder.set(svc.review(UID, PID, DOC, inputs, true, false)));
        caller.start();
        Thread.sleep(600);   // 首块已过，分发进行中
        caller.interrupt();
        caller.join(10000);
        assertEquals(false, holder.get().summary().get("deepComplete"), holder.get().summary().toString());
    }

    @Test
    @DisplayName("首块单独先跑：首块不可重试的失败之后不再发出任何收费调用")
    void deepReviewOfALongContractProbesWithTheFirstChunk() {
        scaleDeepBudget();
        List<ParagraphInput> inputs = longContract();
        when(model.generate(anyList())).thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(402, "insufficient credits"));
        ReviewResult result = svc.review(UID, PID, DOC, inputs, true, false);
        assertEquals("DEEP_QUOTA", result.summary().get("deepReason"));
        verify(model, org.mockito.Mockito.times(1)).generate(anyList());
    }

    @Test
    @DisplayName("分发途中遇到不可重试的失败：不再开始新块，已在途的块照常收尾")
    void deepReviewOfALongContractStopsStartingChunksAfterTerminalFailure() {
        scaleDeepBudget();
        List<ParagraphInput> inputs = longContract();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(model.generate(anyList())).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 3) throw new dev.ai4j.openai4j.OpenAiHttpException(429, "rate limit exceeded");
            Thread.sleep(300);
            return modelReply("{\"claims\":[],\"issues\":[]}");
        });
        ReviewResult result = svc.review(UID, PID, DOC, inputs, true, false);
        assertEquals(false, result.summary().get("deepComplete"));
        assertEquals("DEEP_RATE_LIMITED", result.summary().get("deepReason"));
        assertTrue(calls.get() <= 1 + props.getDeepConcurrency(),
                "失败之后不该再开始新块（首块 + 第一波至多 " + (1 + props.getDeepConcurrency()) + " 次），实测 " + calls.get());
    }

    /**
     * PR#849 审查第 3 条：辅助模型不在可用清单（要去设置页换一个）曾被 for 循环里的
     * catch (Exception) 吞成 deepComplete=false——用户只看到「未完整完成」，看不到该去哪修。
     */
    @Test
    @DisplayName("辅助模型未配置：原样抛出去设置页的 4001，不降级成「部分完成」")
    void deepReviewSurfacesFeatureNotConfigured() {
        when(chatModelFactory.getAuxChatModel(any(java.time.Duration.class)))
                .thenThrow(new com.checkba.exception.FeatureNotConfiguredException(
                        "ai-aux-model", "辅助模型不在可用清单内"));
        var e = assertThrows(com.checkba.exception.FeatureNotConfiguredException.class,
                () -> svc.review(UID, PID, DOC, List.of(
                        new ParagraphInput(0, "标的公司名下房产共 58 项。"),
                        new ParagraphInput(1, "附表二：房产明细共 39 项。")), true, false));
        assertEquals("ai-aux-model", e.getFeature());
        assertTrue(e.getMessage().contains("辅助模型"), e.getMessage());
    }

    @Test
    @DisplayName("深入审校首块遇到不可重试的失败立即停，不重试也不继续提交其余收费请求")
    void deepReviewStopsAfterFirstTransportFailure() {
        props.setChunkChars(10000);
        when(model.generate(anyList())).thenThrow(new IllegalStateException("upstream unavailable"));
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, "文".repeat(15000)), new ParagraphInput(1, "文".repeat(15000))), true, false);
        assertEquals(false, result.summary().get("deepComplete"));
        verify(model, org.mockito.Mockito.times(1)).generate(anyList());
        verify(tokenUsageService, never()).recordUsage(any(), any(), any(), any(), any());
    }

    /**
     * D4（v0.44.1 真机）：首次点「深入审校（AI）」返回「未完整完成」且 AI 审校 0 条，
     * 第二次点同一份文档得到 4 条。首轮那次是一个瞬时传输失败（超时/5xx），旧实现遇到它
     * 直接 break——单块文档因此一条 claim 都没收到，用户看到的就是「0 条 + 可重试」，
     * 而重试这件事本该由服务端替他做一次。
     */
    @Test
    @DisplayName("深入审校首块瞬时超时自动重试一次，成功后按完整结果返回")
    void deepReviewRetriesOnceAfterTransientFailure() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        when(model.generate(anyList())).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) throw new java.net.SocketTimeoutException("timeout");
            return modelReply(MODEL_JSON.substring(0, MODEL_JSON.lastIndexOf('}')) + ",\"issues\":[]}");
        });
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, "标的公司名下房产共 58 项。"),
                new ParagraphInput(1, "附表二：房产明细共 39 项。")), true, false);

        assertEquals(2, calls.get(), "可重试类必须在服务端自动重试一次，不能把重试推给用户");
        assertEquals(true, result.summary().get("deepComplete"));
        assertNull(result.summary().get("deepReason"));
        assertTrue(result.findings().stream().anyMatch(f -> "COUNT_MISMATCH".equals(f.kind())),
                "重试成功后 AI 审校不该还是 0 条");
    }

    @Test
    @DisplayName("重试也失败时给出可读原因码，且一轮只重试一次")
    void deepReviewReportsTimeoutReasonAfterRetryFails() {
        when(model.generate(anyList())).thenAnswer(inv -> {
            throw new java.net.SocketTimeoutException("Read timed out");
        });
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, "标的公司名下房产共 58 项。")), true, false);

        assertEquals(false, result.summary().get("deepComplete"));
        assertEquals("DEEP_TIMEOUT", result.summary().get("deepReason"),
                "只说「未完整完成」等于不告诉用户原因——前端按这个码换本地化文案");
        assertEquals(true, result.summary().get("deepRetried"));
        verify(model, org.mockito.Mockito.times(2)).generate(anyList());
    }

    @Test
    @DisplayName("限流与额度不足不重试，原因码各自独立")
    void deepReviewDoesNotRetryTerminalUpstreamFailures() {
        when(model.generate(anyList()))
                .thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(429, "rate limit exceeded"));
        ReviewResult limited = svc.review(UID, PID, DOC,
                List.of(new ParagraphInput(0, "标的公司名下房产共 58 项。")), true, false);
        assertEquals("DEEP_RATE_LIMITED", limited.summary().get("deepReason"));
        assertEquals(false, limited.summary().get("deepRetried"));
        verify(model, org.mockito.Mockito.times(1)).generate(anyList());

        org.mockito.Mockito.reset(model);
        when(model.generate(anyList()))
                .thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(402, "insufficient credits"));
        ReviewResult broke = svc.review(UID, PID, DOC,
                List.of(new ParagraphInput(0, "标的公司名下房产共 58 项。")), true, false);
        assertEquals("DEEP_QUOTA", broke.summary().get("deepReason"));
        verify(model, org.mockito.Mockito.times(1)).generate(anyList());
    }

    @Test
    @DisplayName("模型输出不可解析也重试一次，仍不可解析则报可解析原因并继续其余块")
    void deepReviewRetriesUnparseableOutputThenReportsIt() {
        props.setChunkChars(10000);
        when(model.generate(anyList())).thenReturn(modelReply("这是一段说明，不是 JSON"));
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, "文".repeat(15000)), new ParagraphInput(1, "文".repeat(15000))), true, false);

        assertEquals(false, result.summary().get("deepComplete"));
        assertEquals("DEEP_UNPARSEABLE", result.summary().get("deepReason"));
        assertEquals(true, result.summary().get("deepRetried"));
        // 首块 2 次（一次重试）+ 其余 3 块各 1 次：无效输出是块级问题，不阻断后续块
        verify(model, org.mockito.Mockito.times(5)).generate(anyList());
    }

    @Test
    @DisplayName("预算耗尽时原因码是预算，不与传输失败混在一起")
    void deepReviewReportsBudgetReasonWhenExhausted() {
        props.setDeepConcurrency(1);   // 本例验证逐块顺序下的重试/止损/预算契约；并发分发见 deepReviewOfALongContract*
        props.setChunkChars(10000);
        var clock = new java.util.concurrent.atomic.AtomicLong();
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "nanoTime",
                (java.util.function.LongSupplier) clock::get);
        when(model.generate(anyList())).thenAnswer(inv -> {
            clock.addAndGet(java.time.Duration.ofSeconds(60).toNanos());
            return modelReply("{\"claims\":[],\"issues\":[]}");
        });
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, "文".repeat(15000)), new ParagraphInput(1, "文".repeat(15000))), true, false);
        assertEquals(false, result.summary().get("deepComplete"));
        assertEquals("DEEP_BUDGET", result.summary().get("deepReason"));
        assertEquals(false, result.summary().get("deepRetried"));
    }

    @Test
    @DisplayName("即时审校仍校验项目权限与文档归属")
    void reviewChecksAuthorizationAndDocumentOwnership() {
        when(members.hasReadPermission(PID, UID)).thenReturn(false);
        assertThrows(IllegalArgumentException.class,
                () -> svc.review(UID, PID, DOC, List.of(), false, false));
        verify(files, never()).findById(anyLong());
    }

    @Test
    @DisplayName("深入审校要求写权限，段落索引必须非负且唯一")
    void deepReviewRequiresWriteAndValidIndexes() {
        when(members.hasWritePermission(PID, UID)).thenReturn(false);
        assertThrows(IllegalArgumentException.class,
                () -> svc.review(UID, PID, DOC, List.of(), true, false));
        when(members.hasWritePermission(PID, UID)).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> svc.review(UID, PID, DOC,
                List.of(new ParagraphInput(0, "甲"), new ParagraphInput(0, "乙")), false, false));
        assertThrows(IllegalArgumentException.class, () -> svc.review(UID, PID, DOC,
                List.of(new ParagraphInput(-1, "甲")), false, false));
    }

    @Test
    @DisplayName("正文已截断时不把后半部缺失误报成交叉引用错误")
    void truncatedReviewSuppressesDanglingReferences() {
        ReviewResult result = svc.review(UID, PID, DOC,
                List.of(new ParagraphInput(0, "依照本协议第九十九条办理。")), false, true);
        assertFalse(result.findings().stream().anyMatch(f -> "DANGLING_REFERENCE".equals(f.kind())));
    }

    @Test
    @DisplayName("即时审校只用项目文件树提示正文提到但缺失的资料")
    void localReviewReportsMissingProjectDocument() {
        when(files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(PID)).thenReturn(List.of(doc()));
        ReviewResult result = svc.review(UID, PID, DOC,
                List.of(new ParagraphInput(3, "交易安排详见《房屋租赁合同》。")), false, false);
        assertTrue(result.findings().stream().anyMatch(f -> "DOCUMENT_NOT_FOUND".equals(f.kind())
                && f.paragraphIndex() == 3 && f.message().contains("房屋租赁合同")));
        verify(qichacha, never()).queryEciInfoJson(anyString());
        verify(mcp, never()).callTool(anyString(), anyString(), anyMap());
    }

    @Test
    void ruleLimitIsDisclosedAndDoesNotMarkExactLimitAsTruncated() {
        List<ParagraphInput> paragraphs = java.util.stream.IntStream.range(0, 41)
                .mapToObj(i -> new ParagraphInput(i, "价款为____元")).toList();
        ReviewResult result = svc.review(UID, PID, DOC, paragraphs, false, false);
        assertEquals(40, result.findings().size());
        assertTrue(result.truncated());
        assertFalse(svc.review(UID, PID, DOC, paragraphs.subList(0, 40), false, false).truncated());
    }

    @Test
    void missingParagraphDoesNotProduceAFalseNumberingGap() {
        ReviewResult result = svc.review(UID, PID, DOC, List.of(
                new ParagraphInput(0, "第一条 定义"),
                new ParagraphInput(2, "第三条 价款")), false, true);
        assertTrue(result.truncated());
        assertFalse(result.findings().stream().anyMatch(f -> "NUMBERING".equals(f.kind())));
    }

    /** 法规实体的 REST 视图（原因码是给前端的契约，只断言实体字段不够）。 */
    private EntityView lawView() {
        return svc.latest(UID, PID, DOC).entities().stream()
                .filter(e -> DocInsightEntity.KIND_LAW.equals(e.kind())).findFirst().orElseThrow();
    }

    private void stubExternalsOk() {
        when(qichacha.queryEciInfoJson(anyString())).thenReturn(QCC_FULL);
        stubPkulawUnavailable();
    }

    /** 判决书通道 + 案号识别先导步都配上（yml 的默认形态）。 */
    private void stubCaseChannel() {
        props.setCaseServer("pkulaw-case-semantic");
        props.setCaseTool("search_case");
        props.setCaseArg("text");
        props.setCaseNumberServer("pkulaw-case-number");
        props.setCaseNumberTool("anhao_recognition");
    }

    private void stubCitation(String reply) {
        props.setCitationServer(CITATION_SERVER);
        props.setCitationTool("adjust_provisions");
        when(mcp.callTool(eq(CITATION_SERVER), eq("adjust_provisions"), anyMap())).thenReturn(reply);
    }

    private List<DocInsightFinding> citationFindings() {
        return findingStore.stream().filter(f -> f.getKind().startsWith("CITATION_")).toList();
    }

    /** 法宝当前点数耗尽，真调必失败——测试里把这条当常态，正好覆盖降级路径。 */
    private void stubPkulawUnavailable() {
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), anyString(), anyMap()))
                .thenReturn("Error: MCP call failed: 401 checking remaining points");
        when(mcp.callTool(eq(DocInsightService.PKULAW_KEYWORD), anyString(), anyMap()))
                .thenReturn("Error: MCP call failed: 401 checking remaining points");
    }

    @Test void globalClientCannotReadStoredEntitiesOrStartDerivedAnalysis() throws Exception {
        var users = mock(com.checkba.repository.UserRepository.class);
        var customer = new com.checkba.model.entity.User(); customer.setRole("CLIENT");
        when(users.findById(UID)).thenReturn(Optional.of(customer));
        fileAccess = new com.checkba.service.ProjectFileAccessService(members, users, files);
        svc = newService();
        for (Runnable action : List.<Runnable>of(
                () -> svc.latest(UID, PID, DOC),
                () -> svc.entityDetail(UID, PID, 22L),
                () -> svc.refreshEntity(UID, PID, 22L),
                () -> svc.startParse(UID, PID, DOC))) {
            assertEquals(com.checkba.service.ProjectFileAccessService.UNAVAILABLE_MESSAGE,
                    assertThrows(IllegalArgumentException.class, action::run).getMessage());
        }
        verify(entityRepo, never()).findById(anyLong());
        verify(docText, never()).extractText(any());
    }

    @Test
    @DisplayName("法规拆名支持无书名号、带款项条号与单独条号（dev-board#1289）")
    void splitLawNameSupportsUnbracketedSubclauseAndBareArticle() {
        assertArrayEquals(new String[]{"中华人民共和国民法典", "第五百零九条"},
                DocInsightService.splitLawName("《中华人民共和国民法典》第五百零九条第一款"));
        assertArrayEquals(new String[]{"劳动合同法", "第五十条"},
                DocInsightService.splitLawName("劳动合同法第五十条"));
        assertArrayEquals(new String[]{"", "第五十条"},
                DocInsightService.splitLawName("第五十条"));
    }

    @Test
    @DisplayName("选中整句话查法条：句中的《法规》第X条要拆出来走 get_article，不能整句当法规名打 get_law_list 只回标题（dev-board#1713）")
    void lookupSentenceWithEmbeddedCitationQueriesArticleText() throws Exception {
        assertArrayEquals(new String[]{"民法典", "第五百七十七条"},
                DocInsightService.splitLawName("根据《民法典》第五百七十七条，当事人一方不履行合同义务的，应当承担违约责任。"));
        assertArrayEquals(new String[]{"民法典", "第五百七十七条"},
                DocInsightService.splitLawName("依据《民法典》第五百七十七条的规定"));
        assertArrayEquals(new String[]{"民法典", "第五百七十七条"},
                DocInsightService.splitLawName("《民法典》第五百七十七条规定，当事人一方不履行合同义务的，应当承担违约责任。"));

        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("get_article"), anyMap()))
                .thenReturn("{\"title\":\"中华人民共和国民法典\",\"timeliness\":\"现行有效\","
                        + "\"article\":\"第五百七十七条　当事人一方不履行合同义务或者履行合同义务不符合约定的，"
                        + "应当承担继续履行、采取补救措施或者赔偿损失等违约责任。\"}");

        EntityView result = svc.lookupSelection(UID, PID, "LAW",
                "根据《民法典》第五百七十七条，当事人一方不履行合同义务的，应当承担违约责任。");

        assertEquals("OK", result.retrievalStatus());
        assertTrue(result.detail().toString().contains("应当承担继续履行"), result.detail().toString());
        verify(mcp).callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("get_article"),
                eq(Map.of("title", "民法典", "number", "第五百七十七条")));
        verify(mcp, never()).callTool(eq(DocInsightService.PKULAW_KEYWORD), eq("get_law_list"), anyMap());
    }

    @Test
    @DisplayName("北大法宝 get_article 返回空壳对象时不误判为成功，自动回退 search_article（dev-board#1289）")
    void lookupLawFallsBackToSearchArticleWhenGetArticleReturnsEmptyShell() throws Exception {
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("get_article"), anyMap()))
                .thenReturn("{\"title\":null,\"timeliness\":null,\"issue_date\":null,\"implement_date\":null,\"url\":null,\"article\":\"\"}");
        when(mcp.callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("search_article"), anyMap()))
                .thenReturn("[{\"title\":\"中华人民共和国劳动合同法\",\"timeliness\":\"现行有效\","
                        + "\"article\":\"第五十条　用人单位应当在解除或者终止劳动合同时出具解除或者终止劳动合同的证明。\"}]");

        EntityView result = svc.lookupSelection(UID, PID, "LAW", "《中华人民共和国劳动合同法》第五十条");
        assertEquals("OK", result.retrievalStatus());
        assertNotNull(result.detail());
        assertTrue(result.detail().toString().contains("用人单位应当在解除或者终止劳动合同时"));
        verify(mcp).callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("get_article"), anyMap());
        verify(mcp).callTool(eq(DocInsightService.PKULAW_SEMANTIC), eq("search_article"), anyMap());
    }

    @Test
    @DisplayName("企业工商精准未命中但模糊命中近似全称时，返回命中详情并附带模糊匹配纠错提示（dev-board#1290）")
    void lookupCompanyFuzzyMatchesApproximateNameAndAddsWarningNote() throws Exception {
        String queried = "成都包晴天科技有限公司";
        String matched = "成都包晴天智能科技有限公司";
        String matchedJson = """
                {"Name":"成都包晴天智能科技有限公司","CreditCode":"91510100MA6EXAMPLE","OperName":"李四",
                 "RegistCapi":"500万元","Status":"存续","Scope":"人工智能应用软件开发"}
                """;
        when(qichacha.queryEciInfoJson(queried)).thenThrow(new RuntimeException("未查询到相关企业信息"));
        when(qichacha.queryEciInfoJson(matched)).thenReturn(matchedJson);
        when(mcp.callTool(eq(DocInsightService.QICHACHA_MCP_SERVER), anyString(), anyMap()))
                .thenReturn("[{\"Name\":\"成都包晴天智能科技有限公司\"},{\"Name\":\"成都其它科技有限公司\"}]");

        EntityView result = svc.lookupSelection(UID, PID, "COMPANY", queried);
        assertEquals("OK", result.retrievalStatus());
        assertNotNull(result.retrievalNote());
        assertTrue(result.retrievalNote().contains("模糊匹配提示"));
        assertTrue(result.retrievalNote().contains(queried));
        assertTrue(result.retrievalNote().contains(matched));
        assertTrue(result.detail().get("fuzzyMatched").asBoolean());
        assertEquals(queried, result.detail().get("queriedName").asText());
        assertEquals(matched, result.detail().get("matchedName").asText());
    }

    private static void assertArrayEquals(String[] expected, String[] actual) {
        org.junit.jupiter.api.Assertions.assertArrayEquals(expected, actual);
    }

    @Test
    @DisplayName("不给 AI 看的文件：解析和深入审校开始前就拒绝，不调模型；本地审校照常（dev-board#2801）")
    void aFileKeptFromTheAiIsRefusedBeforeAnyModelCall() {
        var kept = doc(); kept.setAiBlocked(true);
        when(files.findById(DOC)).thenReturn(Optional.of(kept));
        var body = List.of(new ParagraphInput(0, "正文"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> svc.startParse(UID, PID, DOC)).getMessage().contains("不给 AI 看"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> svc.review(UID, PID, DOC, body, true, false)).getMessage().contains("不给 AI 看"));
        verifyNoInteractions(model);
        assertNotNull(svc.review(UID, PID, DOC, body, false, false));
    }

    private interface FakeGatewayChatModel extends ChatLanguageModel, com.checkba.service.ai.WebsiteGatewayModel {}

    @Test
    @DisplayName("dev-board#3172 Item 3：深入审校走网站网关时 503 和空回答只发 1 次并可见报错；直连仍发 2 次")
    void websiteGatewayDeepReviewNeverRetriesWhileDirectKeepsTwoAttempts() {
        var body = List.of(new ParagraphInput(0, "第一条 甲方应当于十日内支付价款一百万元。"));

        // 1) Website gateway + 503 -> 1 call, deepComplete=false, deepReason=DEEP_UPSTREAM
        var gw503 = mock(FakeGatewayChatModel.class);
        when(gw503.generate(anyList())).thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"service_unavailable\"}"));
        when(chatModelFactory.getAuxChatModel(any(java.time.Duration.class))).thenReturn(gw503);
        var resGw503 = svc.review(UID, PID, DOC, body, true, false);
        verify(gw503, org.mockito.Mockito.times(1)).generate(anyList());
        assertEquals(Boolean.FALSE, resGw503.summary().get("deepComplete"));
        assertEquals(DocInsightService.DEEP_REASON_UPSTREAM, resGw503.summary().get("deepReason"));

        // 2) Website gateway + empty/unparseable -> 1 call, deepComplete=false, deepReason=DEEP_UNPARSEABLE
        var gwEmpty = mock(FakeGatewayChatModel.class);
        when(gwEmpty.generate(anyList())).thenReturn(Response.from(AiMessage.from("")));
        when(chatModelFactory.getAuxChatModel(any(java.time.Duration.class))).thenReturn(gwEmpty);
        var resGwEmpty = svc.review(UID, PID, DOC, body, true, false);
        verify(gwEmpty, org.mockito.Mockito.times(1)).generate(anyList());
        assertEquals(Boolean.FALSE, resGwEmpty.summary().get("deepComplete"));
        assertEquals(DocInsightService.DEEP_REASON_UNPARSEABLE, resGwEmpty.summary().get("deepReason"));

        // 3) Direct channel (non-gateway) + 503 -> still 2 calls
        var direct503 = mock(ChatLanguageModel.class);
        when(direct503.generate(anyList())).thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"service_unavailable\"}"));
        when(chatModelFactory.getAuxChatModel(any(java.time.Duration.class))).thenReturn(direct503);
        var resDirect503 = svc.review(UID, PID, DOC, body, true, false);
        verify(direct503, org.mockito.Mockito.times(2)).generate(anyList());
        assertEquals(Boolean.FALSE, resDirect503.summary().get("deepComplete"));
        assertEquals(Boolean.TRUE, resDirect503.summary().get("deepRetried"));

        // 4) Direct channel + empty -> still 2 calls
        var directEmpty = mock(ChatLanguageModel.class);
        when(directEmpty.generate(anyList())).thenReturn(Response.from(AiMessage.from("")));
        when(chatModelFactory.getAuxChatModel(any(java.time.Duration.class))).thenReturn(directEmpty);
        svc.review(UID, PID, DOC, body, true, false);
        verify(directEmpty, org.mockito.Mockito.times(2)).generate(anyList());
    }
}
