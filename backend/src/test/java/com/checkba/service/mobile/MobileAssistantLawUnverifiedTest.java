// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.MobileProjectDir;
import com.checkba.model.entity.User;
import com.checkba.repository.*;
import com.checkba.service.UserActivityLogService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.*;
import com.checkba.service.ai.mcp.McpClientService;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.service.legal.PkulawChannel;
import com.checkba.service.platform.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 手机个人助理（MobileAssistantService）0.99.1 法条未查成必标「未核实」回归测试（dev-board#3050）：
 * 经真实 ToolRegistry → LegalTools → PkulawChannel → PlatformGatewayClient 链路，
 * 用合成网关回应验证六类失败场景（中英文）与六类不误标边界（中英文）。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-law-0991;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("手机个人助理 0.99.1：六类法源失败必标未核实与六类不误标边界")
class MobileAssistantLawUnverifiedTest {

    private static final String ARTICLE_585_TEXT = "《中华人民共和国民法典》第五百八十五条 当事人可以约定一方违约时应当根据违约情况向对方支付一定数额的违约金。";

    @Autowired MobileAssistantDesktopCopyRepository desktopCopies;
    @Autowired MobileAssistantConsentRepository consents;
    @Autowired MobileCalendarConsentRepository calendarConsents;
    @Autowired MobileCalendarSnapshotRepository calendarSnapshots;
    @Autowired MobileProjectSummaryRepository summaries;
    @Autowired MobileAssistantTurnRepository turns;
    @Autowired MobileProjectDirRepository directories;
    @Autowired UserRepository users;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ProjectRepository projects;
    @Autowired UserActivityLogRepository activityLogs;
    @Autowired UserFeedbackRepository feedback;

    private ChatLanguageModel model;
    private Long user;

    private static String rpc(boolean err, String text) {
        return cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", cn.hutool.json.JSONUtil.toJsonStr(
                Map.of("jsonrpc", "2.0", "id", "1", "result",
                        Map.of("isError", err, "content", List.of(Map.of("type", "text", "text", text))))))));
    }

    @BeforeEach
    void setup() {
        var row = new User();
        row.setUsername("mobile-law-" + UUID.randomUUID());
        row.setPassword("synthetic");
        row.setDisplayName("合成手机测试用户");
        row.setRole("USER");
        row.setSubscriptionType("FREE");
        row.setFileCloudBackupEnabled(true);
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        user = users.saveAndFlush(row).getId();

        var dir = new MobileProjectDir();
        dir.setUserId(user);
        dir.setDeviceId(UUID.randomUUID().toString());
        dir.setProjectKey("17");
        dir.setName("合成案卷");
        dir.setUpdatedAt(LocalDateTime.now());
        directories.saveAndFlush(dir);

        model = mock(ChatLanguageModel.class);
    }

    private MobileAssistantService serviceWithGateway(PlatformGatewayTransport transport, boolean connected) {
        AccountService account = mock(AccountService.class);
        var snap = new AccountService.ConnectionSnapshot("https://example.test", connected ? "awdk_test" : null, "fp", 1L);
        when(account.connectionSnapshot()).thenReturn(snap);
        when(account.isCurrentConnection(snap)).thenReturn(true);
        ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.PKULAW)).thenReturn(ExternalServiceProvider.PLATFORM);

        LegalTools legal = new LegalTools(null,
                new PkulawChannel(mock(McpClientService.class), resolver, new PlatformGatewayClient(transport, account, null)),
                null);
        ToolRegistry registry = new ToolRegistry(List.of(legal), new PluginService(), new ClientCapabilityService());
        ReflectionTestUtils.setField(registry, "sseEmitterService", mock(SseEmitterService.class));
        registry.init();

        return buildService(registry);
    }

    private MobileAssistantService serviceWithDirectMcp(McpClientService mcp) {
        ExternalProviderResolver resolver = mock(ExternalProviderResolver.class);
        when(resolver.resolve(ExternalServiceProvider.PKULAW)).thenReturn(ExternalServiceProvider.BYOK);
        LegalTools legal = new LegalTools(null, new PkulawChannel(mcp, resolver, mock(PlatformGatewayClient.class)), null);
        ToolRegistry registry = new ToolRegistry(List.of(legal), new PluginService(), new ClientCapabilityService());
        ReflectionTestUtils.setField(registry, "sseEmitterService", mock(SseEmitterService.class));
        registry.init();
        return buildService(registry);
    }

    private MobileAssistantService buildService(ToolRegistry registry) {
        MobileBackupService backup = mock(MobileBackupService.class);
        when(backup.enabled(anyLong())).thenReturn(true);
        CloudStorageQuotaService quota = mock(CloudStorageQuotaService.class);
        when(quota.subscriptionQuota(anyLong())).thenReturn(CloudStorageQuotaService.PRO_BYTES);
        when(quota.canRead(anyLong())).thenReturn(true);
        when(quota.canWrite(anyLong())).thenReturn(true);
        when(quota.canUse(anyLong())).thenReturn(true);
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.getPlatformChatModel(any(), any())).thenReturn(new ChatModelFactory.PlatformChatModel(model, "synthetic-model"));
        var safety = new MobileAssistantContentSafetyService(
                new UserActivityLogService(activityLogs, projects, mock(com.checkba.service.ProjectMemberService.class)),
                feedback);
        var calendar = new MobileCalendarService(calendarConsents, calendarSnapshots, directories, users, quota, new ObjectMapper());
        var svc = new MobileAssistantService(consents, summaries, turns, directories, backup, quota,
                new ProjectFileTextExtractor(null, null, null, null, null),
                models, registry, mock(TokenUsageService.class), users, transactions, desktopCopies, safety, calendar);
        svc.settings(user, true, MobileAssistantService.CONSENT_VERSION);
        return svc;
    }

    private static ToolExecutionRequest lawCall(String id, String number) {
        return ToolExecutionRequest.builder()
                .id(id)
                .name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"" + number + "\"}")
                .build();
    }

    private static MobileAssistantService.ChatInput ask(String question) {
        return new MobileAssistantService.ChatInput(null, UUID.randomUUID().toString(), question);
    }

    static Stream<Arguments> allFailureCases() {
        return Stream.of(
                Arguments.of("没登录", 200, "", false),
                Arguments.of("登录失效401", 401, "{\"error\":\"unauthorized\",\"message\":\"expired\"}", true),
                Arguments.of("余额用完402", 402, "{\"error\":\"no_credits\",\"message\":\"no credits\"}", true),
                Arguments.of("预算上限402", 402, "{\"error\":\"budget_exceeded\",\"message\":\"spending cap\"}", true),
                Arguments.of("网关报错500", 500, "Internal Server Error", true),
                Arguments.of("网关报错502", 502, "{\"error\":\"upstream_failed\",\"message\":\"bad gateway\"}", true),
                Arguments.of("网关报错503", 503, "{\"error\":\"service_disabled\",\"message\":\"disabled\"}", true),
                Arguments.of("超时504", 504, "{\"error\":\"upstream_failed\",\"message\":\"gateway timeout\"}", true),
                Arguments.of("连不上", PlatformGatewayTransport.Reply.NETWORK_FAILURE, "", true),
                Arguments.of("法宝积分用完-无错误标记", 200, rpc(false, "900001 积分不足，请前往 mcp.pkulaw.com/console 充值"), true)
        );
    }

    @ParameterizedTest(name = "手机助理 {0} (中文 + 英文)")
    @MethodSource("allFailureCases")
    void sixFailureModesMarkUnverifiedOnMobile(String label, int status, String body, boolean connected) {
        PlatformGatewayTransport transport = mock(PlatformGatewayTransport.class);
        when(transport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(status, body));
        var svc = serviceWithGateway(transport, connected);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("c1", "585")))),
                Response.from(AiMessage.from("按《民法典》第585条，可以请求法院适当减少。")));
        String zh = String.valueOf(svc.chat(user, ask("违约金约定过高能不能调低")).get("answer"));
        assertTrue(zh.contains("未核实"), label + " 中文回答漏标未核实: " + zh);
        assertTrue(zh.contains("585"), label + " 应指出第585条: " + zh);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("c2", "585")))),
                Response.from(AiMessage.from("Under Article 585 of the Civil Code, excessive liquidated damages may be reduced.")));
        String en = String.valueOf(svc.chat(user, ask("Can excessive liquidated damages be reduced?")).get("answer"));
        assertTrue(en.toLowerCase().contains("unverified") || en.toLowerCase().contains("not verified"),
                label + " EN answer missing unverified mark: " + en);
    }

    @ParameterizedTest(name = "手机助理云端 MCP {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "Error: MCP server has no credential: pkulaw-semantic",
            "Error calling MCP server (HTTP 401).",
            "Error calling MCP server (HTTP 402).",
            "Error calling MCP server (HTTP 500).",
            "Error calling MCP server (HTTP 502).",
            "Error calling MCP server (HTTP 503).",
            "Error calling MCP server (HTTP 504).",
            "Error calling MCP tool: connection or response failed.",
            "900001 积分不足，请前往 mcp.pkulaw.com/console 充值"
    })
    void directMcpFailureModesMarkUnverifiedOnMobile(String err) {
        McpClientService mcp = mock(McpClientService.class);
        when(mcp.callTool(anyString(), anyString(), anyMap())).thenReturn(err);
        var svc = serviceWithDirectMcp(mcp);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("m1", "585")))),
                Response.from(AiMessage.from("按《民法典》第585条，可以请求法院适当减少。")));
        String zh = String.valueOf(svc.chat(user, ask("违约金约定过高能不能调低")).get("answer"));
        assertTrue(zh.contains("未核实"), "MCP 失败未标未核实 (" + err + "): " + zh);
    }

    @Test
    @DisplayName("手机助理不误标 1-3：正常查到 / 查到为空 / 同回合先败后成（中英文）")
    void mobileNonFalsePositiveFoundEmptyAndRetrySuccess() {
        PlatformGatewayTransport okTransport = mock(PlatformGatewayTransport.class);
        when(okTransport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(200, rpc(false, ARTICLE_585_TEXT)));
        var okSvc = serviceWithGateway(okTransport, true);
        String rawZh = "按《民法典》第585条，可以请求法院适当减少。";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("ok1", "585")))),
                Response.from(AiMessage.from(rawZh)));
        assertEquals(rawZh, okSvc.chat(user, ask("违约金能调低吗")).get("answer"));

        String rawEn = "Under Article 585 of the Civil Code, liquidated damages may be reduced.";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("ok2", "585")))),
                Response.from(AiMessage.from(rawEn)));
        assertEquals(rawEn, okSvc.chat(user, ask("Can liquidated damages be reduced?")).get("answer"));

        PlatformGatewayTransport emptyTransport = mock(PlatformGatewayTransport.class);
        when(emptyTransport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(200, rpc(false, "未找到相关法条")));
        var emptySvc = serviceWithGateway(emptyTransport, true);
        String emptyZh = "未在法规库中查到《民法典》第9999条。";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("e1", "9999")))),
                Response.from(AiMessage.from(emptyZh)));
        assertEquals(emptyZh, emptySvc.chat(user, ask("民法典第9999条")).get("answer"));

        PlatformGatewayTransport retryTransport = mock(PlatformGatewayTransport.class);
        when(retryTransport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(
                        new PlatformGatewayTransport.Reply(504, "{\"error\":\"upstream_failed\",\"message\":\"timeout\"}"),
                        new PlatformGatewayTransport.Reply(200, rpc(false, ARTICLE_585_TEXT)));
        var retrySvc = serviceWithGateway(retryTransport, true);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("r1", "585")))),
                Response.from(AiMessage.from(List.of(lawCall("r2", "585")))),
                Response.from(AiMessage.from(rawZh)));
        assertEquals(rawZh, retrySvc.chat(user, ask("违约金能调低吗")).get("answer"));
    }

    @Test
    @DisplayName("手机助理不误标 4-6：未引法条 / 已自标未核实 / 两条一成一败只标败条 / 正常含积分不足字样（中英文）")
    void mobileNonFalsePositiveNoCiteAlreadyMarkedPartialAndLegitimateQuotaText() {
        PlatformGatewayTransport failTransport = mock(PlatformGatewayTransport.class);
        when(failTransport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(502, "{\"error\":\"upstream_failed\",\"message\":\"bad\"}"));
        var failSvc = serviceWithGateway(failTransport, true);
        String noCiteZh = "实务中可结合实际损失请求法院酌情调整违约金。";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("n1", "585")))),
                Response.from(AiMessage.from(noCiteZh)));
        assertEquals(noCiteZh, failSvc.chat(user, ask("违约金怎么处理")).get("answer"));

        String markedZh = "按《民法典》第585条（未核实），可以请求法院酌减。";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("mk1", "585")))),
                Response.from(AiMessage.from(markedZh)));
        assertEquals(markedZh, failSvc.chat(user, ask("违约金能调低吗")).get("answer"));

        String markedEn = "Under Article 585 of the Civil Code (unverified), a reduction may be requested.";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("mk2", "585")))),
                Response.from(AiMessage.from(markedEn)));
        assertEquals(markedEn, failSvc.chat(user, ask("Can damages be reduced?")).get("answer"));

        PlatformGatewayTransport partialTransport = mock(PlatformGatewayTransport.class);
        when(partialTransport.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(
                        new PlatformGatewayTransport.Reply(200, rpc(false, ARTICLE_585_TEXT)),
                        new PlatformGatewayTransport.Reply(502, "{\"error\":\"upstream_failed\",\"message\":\"bad\"}"),
                        new PlatformGatewayTransport.Reply(200, rpc(false, ARTICLE_585_TEXT)),
                        new PlatformGatewayTransport.Reply(502, "{\"error\":\"upstream_failed\",\"message\":\"bad\"}"));
        var partialSvc = serviceWithGateway(partialTransport, true);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("p1", "585"), lawCall("p2", "584")))),
                Response.from(AiMessage.from("按《民法典》第585条可以约定违约金，按《民法典》第584条可以主张损失赔偿。")));
        String partialZh = String.valueOf(partialSvc.chat(user, ask("民法典第585条和第584条")).get("answer"));
        int zhIdx = partialZh.indexOf("未核实");
        assertTrue(zhIdx >= 0, "应附未核实说明: " + partialZh);
        String zhTail = partialZh.substring(zhIdx);
        assertTrue(zhTail.contains("584"), "只应标未查成的 584: " + zhTail);
        assertFalse(zhTail.contains("585"), "不应误标已查成的 585: " + zhTail);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("p3", "585"), lawCall("p4", "584")))),
                Response.from(AiMessage.from("Under Article 585 of the Civil Code liquidated damages may be agreed, and under Article 584 of the Civil Code losses may be claimed.")));
        String partialEn = String.valueOf(partialSvc.chat(user, ask("Articles 585 and 584")).get("answer"));
        int enIdx = partialEn.toLowerCase().indexOf("unverified");
        assertTrue(enIdx >= 0, "EN partial should append Unverified notice: " + partialEn);
        String enTail = partialEn.substring(enIdx);
        assertTrue(enTail.contains("584"), "EN tail must name 584: " + enTail);
        assertFalse(enTail.contains("585"), "EN tail must NOT name verified 585: " + enTail);

        PlatformGatewayTransport legitQuota = mock(PlatformGatewayTransport.class);
        when(legitQuota.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(200, rpc(false, "《某市居住证积分管理办法》第十二条 申请人积分不足的，不予办理。")));
        var legitSvc = serviceWithGateway(legitQuota, true);
        String legitAns = "按《某市居住证积分管理办法》第12条，申请人积分不足的不予办理。";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("lq1", "12")))),
                Response.from(AiMessage.from(legitAns)));
        assertEquals(legitAns, legitSvc.chat(user, ask("积分不足怎么办")).get("answer"));
    }

    @Test
    @DisplayName("要求 3：手机助理未配置/未下发法宝工具时，引用法条须标未核实，未引法条不误标（中英文）")
    void mobileAssistantWithoutPkulawToolsOfferedMarksCitedStatutes() {
        ToolRegistry noLawTools = new ToolRegistry(List.of(), new PluginService(), new ClientCapabilityService());
        noLawTools.init();
        var svc = buildService(noLawTools);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from("经核实，按《民法典》第585条可以请求法院适当减少违约金。")));
        String zh = String.valueOf(svc.chat(user, ask("违约金太高能不能调低")).get("answer"));
        assertTrue(zh.contains("未核实"), "手机助理未下发法宝工具时必须标未核实: " + zh);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from("Under Article 585 of the Civil Code, excessive liquidated damages may be reduced.")));
        String en = String.valueOf(svc.chat(user, ask("Can excessive liquidated damages be reduced?")).get("answer"));
        assertTrue(en.toLowerCase().contains("unverified"), "EN mobile assistant without PKULaw tools must mark unverified: " + en);

        String noCite = "实务中建议先核算实际损失再协商违约金比例。";
        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(noCite)));
        assertEquals(noCite, svc.chat(user, ask("违约金怎么谈")).get("answer"));
    }

    @Test
    @DisplayName("手机助理：无具体法条但写「经核实/已查证/verified」（未查成功必标，核对案卷不误标）")
    void mobileAssistantUnverifiedLegalClaimWithoutCitation() {
        ToolRegistry noLawTools = new ToolRegistry(List.of(), new PluginService(), new ClientCapabilityService());
        noLawTools.init();
        var svc = buildService(noLawTools);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from("经核实，现行法律支持在违约金过分高于损失时请求法院适当减少。")));
        String zh = String.valueOf(svc.chat(user, ask("违约金太高能不能调低")).get("answer"));
        assertTrue(zh.contains("未核实"), "手机助理无具体法条但写「经核实」必须标未核实: " + zh);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from("Verified: under applicable law, excessive liquidated damages may be reduced.")));
        String en = String.valueOf(svc.chat(user, ask("Can liquidated damages be reduced?")).get("answer"));
        assertTrue(en.toLowerCase().contains("unverified"), "EN mobile assistant legal claim without lookup must mark unverified: " + en);

        String fileCheck = "经核实案卷文件与发票附件，付款日期为 2025 年 3 月 1 日。";
        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(fileCheck)));
        assertEquals(fileCheck, svc.chat(user, ask("付款日期哪天")).get("answer"),
                "手机助理核对案卷文件不应误标");
    }

    @Test
    @DisplayName("手机助理：法宝真实 255 字 get_article_notfound.raw 后仍引用第9999条/写经核实必标，同轮查成的第1082条不误标")
    void mobileAssistantReal255CharNotFoundReplyMarksUnverified() throws Exception {
        String notFoundRaw;
        String found1082Raw;
        try (var in1 = getClass().getResourceAsStream("/pkulaw/2026-11/get_article_notfound.raw");
             var in2 = getClass().getResourceAsStream("/pkulaw/2026-11/get_article.raw")) {
            assertNotNull(in1);
            assertNotNull(in2);
            notFoundRaw = new String(in1.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            found1082Raw = new String(in2.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String notFoundBody = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", notFoundRaw)));
        String found1082Body = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", found1082Raw)));

        // 1) 真实 255 字未找到 → 模型写「经核实，按《民法典》第9999条可以请求酌减。」→ 必标未核实
        PlatformGatewayTransport t1 = mock(PlatformGatewayTransport.class);
        when(t1.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(200, notFoundBody));
        var svc1 = serviceWithGateway(t1, true);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("nf1", "9999")))),
                Response.from(AiMessage.from("经核实，按《民法典》第9999条可以请求酌减。")));
        String ans1 = String.valueOf(svc1.chat(user, ask("民法典第9999条")).get("answer"));
        assertTrue(ans1.contains("未核实") && ans1.contains("9999"), "手机端 255 字未找到后仍引用必标未核实: " + ans1);

        // 2) 真实 255 字未找到 → 无具体条号但写「经核实」→ 必标未核实
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("nf2", "9999")))),
                Response.from(AiMessage.from("经核实，现行法律允许当事人请求酌减违约金。")));
        String ans2 = String.valueOf(svc1.chat(user, ask("违约金能调低吗")).get("answer"));
        assertTrue(ans2.contains("未核实"), "手机端仅有未找到记录却写经核实必标未核实: " + ans2);

        // 3) 真实 255 字未找到 + 如实说未查到 → 不误标
        String honest = "在法规库中未查到《民法典》第9999条的相关规定。";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("nf3", "9999")))),
                Response.from(AiMessage.from(honest)));
        assertEquals(honest, svc1.chat(user, ask("民法典第9999条")).get("answer"));

        // 4) 同一轮一条真查到（1082）、一条 255 字未找到（9999）→ 只标 9999、不误标 1082
        PlatformGatewayTransport t2 = mock(PlatformGatewayTransport.class);
        when(t2.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(
                        new PlatformGatewayTransport.Reply(200, found1082Body),
                        new PlatformGatewayTransport.Reply(200, notFoundBody));
        var svc2 = serviceWithGateway(t2, true);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("m1", "1082"), lawCall("m2", "9999")))),
                Response.from(AiMessage.from("按《民法典》第1082条怀孕期间不得提出离婚，按《民法典》第9999条可以要求双倍赔偿。")));
        String mixed = String.valueOf(svc2.chat(user, ask("民法典第1082条和第9999条")).get("answer"));
        int idx = mixed.lastIndexOf("未核实");
        assertTrue(idx >= 0, "混合查到+未找到应附未核实: " + mixed);
        String tail = mixed.substring(idx);
        assertTrue(tail.contains("9999"), "只应标 9999: " + tail);
        assertFalse(tail.contains("1082"), "不应误标已查成的 1082: " + tail);
    }

    @Test
    @DisplayName("手机助理：复核三项退步（查无+失败 / 识别检索仅提到后失败 / 按第585条含条款）与混合经核实确认")
    void mobileAssistantThreeRegressionsAndMixedVerifiedClaim() throws Exception {
        String notFoundRaw;
        String found1082Raw;
        try (var in1 = getClass().getResourceAsStream("/pkulaw/2026-11/get_article_notfound.raw");
             var in2 = getClass().getResourceAsStream("/pkulaw/2026-11/get_article.raw")) {
            assertNotNull(in1);
            assertNotNull(in2);
            notFoundRaw = new String(in1.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            found1082Raw = new String(in2.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String notFoundBody = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", notFoundRaw)));
        String found1082Body = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", found1082Raw)));
        String quotaBody = rpc(false, "900001 积分不足，请前往 mcp.pkulaw.com/console 充值");

        // 退步 1：先查无第9999条（255字），随后积分用完失败，回答仍引用第9999条
        PlatformGatewayTransport t1 = mock(PlatformGatewayTransport.class);
        when(t1.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(
                        new PlatformGatewayTransport.Reply(200, notFoundBody),
                        new PlatformGatewayTransport.Reply(200, quotaBody));
        var svc1 = serviceWithGateway(t1, true);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("r1a", "9999"), lawCall("r1b", "585")))),
                Response.from(AiMessage.from("经核实，按《民法典》第9999条可以请求酌减。")));
        String ans1 = String.valueOf(svc1.chat(user, ask("民法典第9999条和第585条")).get("answer"));
        assertTrue(ans1.contains("未核实") && ans1.contains("9999"), "手机退步1必标9999: " + ans1);

        // 退步 2：law_recognition / law_search 仅提到第585条，随后 get_law_article(585) 积分用完失败
        PlatformGatewayTransport t2 = mock(PlatformGatewayTransport.class);
        when(t2.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(
                        new PlatformGatewayTransport.Reply(200, rpc(false,
                                "{\"matched_text\":\"《民法典》第585条\",\"law_title\":\"中华人民共和国民法典\",\"article_number\":\"585\"}")),
                        new PlatformGatewayTransport.Reply(200, quotaBody));
        var svc2 = serviceWithGateway(t2, true);
        ToolExecutionRequest recCall = ToolExecutionRequest.builder()
                .id("r2a").name("law_recognition")
                .arguments("{\"text\":\"请核实《民法典》第585条\"}").build();
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(recCall, lawCall("r2b", "585")))),
                Response.from(AiMessage.from("经核实，按《民法典》第585条，违约金可以请求酌减。")));
        String ans2 = String.valueOf(svc2.chat(user, ask("核实民法典第585条")).get("answer"));
        assertTrue(ans2.contains("未核实") && ans2.contains("585"), "手机退步2必标585: " + ans2);

        // 退步 3：失败后写「按第585条，违约金条款可以请求酌减」（中/英）必标；「合同第三条，付款期限为30日」不误标
        PlatformGatewayTransport t3 = mock(PlatformGatewayTransport.class);
        when(t3.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(200, quotaBody));
        var svc3 = serviceWithGateway(t3, true);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("r3a", "585")))),
                Response.from(AiMessage.from("按第585条，违约金条款可以请求酌减。")));
        String ans3Zh = String.valueOf(svc3.chat(user, ask("违约金条款过高怎么办")).get("answer"));
        assertTrue(ans3Zh.contains("未核实") && ans3Zh.contains("第585条"), "手机退步3中文必标: " + ans3Zh);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("r3b", "585")))),
                Response.from(AiMessage.from("Under Article 585, the liquidated damages clause may be modified.")));
        String ans3En = String.valueOf(svc3.chat(user, ask("Can the liquidated damages clause be modified?")).get("answer"));
        assertTrue(ans3En.toLowerCase().contains("unverified") && ans3En.contains("585"), "手机退步3英文必标: " + ans3En);

        String contractClause = "合同第三条，付款期限为30日。";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("r3c", "585")))),
                Response.from(AiMessage.from(contractClause)));
        assertEquals(contractClause, svc3.chat(user, ask("合同付款期限是多少天")).get("answer"),
                "手机端真说合同第三条不应误标");

        // 混合确认：第1082条查到、第9999条查无，同时引用两条且写一个「经核实」→ 只标9999，不标1082
        PlatformGatewayTransport t4 = mock(PlatformGatewayTransport.class);
        when(t4.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(
                        new PlatformGatewayTransport.Reply(200, found1082Body),
                        new PlatformGatewayTransport.Reply(200, notFoundBody));
        var svc4 = serviceWithGateway(t4, true);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("r4a", "1082"), lawCall("r4b", "9999")))),
                Response.from(AiMessage.from("经核实，《民法典》第1082条规定怀孕期间不得提出离婚，按《民法典》第9999条可主张额外赔偿。")));
        String ans4 = String.valueOf(svc4.chat(user, ask("民法典第1082条和第9999条")).get("answer"));
        int idx4 = ans4.lastIndexOf("未核实");
        assertTrue(idx4 >= 0, "手机混合经核实必标9999: " + ans4);
        String tail4 = ans4.substring(idx4);
        assertTrue(tail4.contains("9999"), "只应标9999: " + tail4);
        assertFalse(tail4.contains("1082"), "不应误标已查成的1082: " + tail4);
    }

    @Test
    @DisplayName("手机助理：必改 1（查无后同句含未找到或另引未查法条必标）")
    void mobileAssistantMustFix1PerCitationHonestNotFound() throws Exception {
        String notFoundRaw;
        try (var in = getClass().getResourceAsStream("/pkulaw/2026-11/get_article_notfound.raw")) {
            assertNotNull(in);
            notFoundRaw = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String notFoundBody = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", notFoundRaw)));

        // 必改 1（手机端）：查无9999后，同一句别处含「未找到」或同句另引未查的585 → 必标
        PlatformGatewayTransport t5 = mock(PlatformGatewayTransport.class);
        when(t5.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(200, notFoundBody));
        var svc5 = serviceWithGateway(t5, true);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("r5a", "9999")))),
                Response.from(AiMessage.from("《民法典》第9999条规定违约金过高可以酌减，合同里未找到相反约定。")));
        String ans5a = String.valueOf(svc5.chat(user, ask("民法典第9999条")).get("answer"));
        assertTrue(ans5a.contains("未核实") && ans5a.contains("9999"), "手机必改1合同未找到不能豁免9999: " + ans5a);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("r5b", "9999")))),
                Response.from(AiMessage.from("法宝未查到《民法典》第9999条，《民法典》第585条允许酌减违约金。")));
        String ans5b = String.valueOf(svc5.chat(user, ask("民法典第9999条")).get("answer"));
        int idx5b = ans5b.lastIndexOf("未核实");
        assertTrue(idx5b >= 0 && ans5b.substring(idx5b).contains("585") && !ans5b.substring(idx5b).contains("9999"),
                "手机必改1同句585必标且9999不连带: " + ans5b);
    }

    @Test
    @DisplayName("手机助理：必改 4（核对用户材料如合同/付款凭证/营业执照/订单/会议均不误标）")
    void mobileAssistantMustFix4UserMaterialNotFalsePositive() {
        String quotaBody = rpc(false, "900001 积分不足，请前往 mcp.pkulaw.com/console 充值");
        PlatformGatewayTransport tMat = mock(PlatformGatewayTransport.class);
        when(tMat.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(200, quotaBody));
        var svcMat = serviceWithGateway(tMat, true);
        for (String mat : List.of(
                "已核对合同，交货日期与订单一致。",
                "已核对付款凭证，三笔款项均已到账。",
                "经核对营业执照，法定代表人姓名一致。",
                "I have checked the contract and the delivery date matches the order.",
                "Confirmed: the meeting is on Friday.")) {
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(mat)));
            assertEquals(mat, svcMat.chat(user, ask("帮我核对材料")).get("answer"),
                    "手机端核对用户材料不得误标: " + mat);
        }
    }

    @Test
    @DisplayName("手机助理：小问题 3（一条查到+一条失败，不带条号写经核实/Verified 必标；只引查成的1082不误标）")
    void mobileAssistantSmallIssue3OneFoundOneFailedNoCitationClaim() throws Exception {
        String found1082Raw;
        try (var in = getClass().getResourceAsStream("/pkulaw/2026-11/get_article.raw")) {
            assertNotNull(in);
            found1082Raw = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String found1082Body = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", found1082Raw)));
        String quotaBody = rpc(false, "900001 积分不足，请前往 mcp.pkulaw.com/console 充值");

        PlatformGatewayTransport t = mock(PlatformGatewayTransport.class);
        when(t.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(
                        new PlatformGatewayTransport.Reply(200, found1082Body),
                        new PlatformGatewayTransport.Reply(200, quotaBody),
                        new PlatformGatewayTransport.Reply(200, found1082Body),
                        new PlatformGatewayTransport.Reply(200, quotaBody),
                        new PlatformGatewayTransport.Reply(200, found1082Body),
                        new PlatformGatewayTransport.Reply(200, quotaBody));
        var svc = serviceWithGateway(t, true);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("s1", "1082"), lawCall("s2", "585")))),
                Response.from(AiMessage.from("经核实，违约金过高的，可以请求法院酌减。")));
        String zh = String.valueOf(svc.chat(user, ask("查民法典第1082条和第585条")).get("answer"));
        assertTrue(zh.contains("未核实"), "手机小问题3中文必标: " + zh);

        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("s3", "1082"), lawCall("s4", "585")))),
                Response.from(AiMessage.from("Verified: under Chinese law, excessive liquidated damages may be reduced by a court.")));
        String en = String.valueOf(svc.chat(user, ask("Check Articles 1082 and 585")).get("answer"));
        assertTrue(en.toLowerCase().contains("unverified"), "手机小问题3英文必标: " + en);

        String okCite = "经核实，按《民法典》第1082条，男方在此期间不得提出离婚。";
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("s5", "1082"), lawCall("s6", "585")))),
                Response.from(AiMessage.from(okCite)));
        assertEquals(okCite, svc.chat(user, ask("查民法典第1082条和第585条")).get("answer"),
                "手机端只引已查成的第1082条不应误标");
    }

    @Test
    @DisplayName("手机助理：二轮复核必改 1（对/将/违约责任/文件/reviewed 裸条号）")
    void mobileAssistantReviewRound2MustFix1() {
        String noCredBody = "{\"error\":\"no_credits\",\"message\":\"balance exhausted\"}";
        PlatformGatewayTransport t = mock(PlatformGatewayTransport.class);
        when(t.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(402, noCredBody));
        var svc = serviceWithGateway(t, true);

        for (String ans : List.of(
                "对第585条规定的违约金，法院可以酌减。",
                "将第585条适用于本案，可以请求酌减。",
                "第577条 违约责任：继续履行、采取补救措施或者赔偿损失。",
                "第577条违约责任的规定适用于本案。",
                "依据文件第585条可以酌减。",
                "I reviewed Article 585, and excessive damages may be reduced by a court.")) {
            when(model.generate(anyList(), anyList())).thenReturn(
                    Response.from(AiMessage.from(List.of(lawCall("r2-" + Math.abs(ans.hashCode()), "585")))),
                    Response.from(AiMessage.from(ans)));
            String out = String.valueOf(svc.chat(user, ask("违约金怎么处理")).get("answer"));
            boolean isEn = !ans.chars().anyMatch(ch -> Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN);
            assertTrue(out.toLowerCase().contains(isEn ? "unverified" : "未核实"),
                    "手机端二轮必改1漏标: " + ans + " -> " + out);
        }
    }

    @Test
    @DisplayName("手机助理：二轮复核必改 2（查无后不存在争议/未找到相反规定）与必改 3（句尾 Verified.）")
    void mobileAssistantReviewRound2MustFix2And3() throws Exception {
        String notFoundRaw;
        try (var in = getClass().getResourceAsStream("/pkulaw/2026-11/get_article_notfound.raw")) {
            assertNotNull(in);
            notFoundRaw = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .replace("第9999条", "第585条");
        }
        String notFoundBody = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", notFoundRaw)));
        PlatformGatewayTransport tNf = mock(PlatformGatewayTransport.class);
        when(tNf.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(200, notFoundBody));
        var svcNf = serviceWithGateway(tNf, true);

        for (String ans : List.of(
                "《民法典》第585条不存在争议，违约金过高可以酌减。",
                "《民法典》第585条适用上不存在争议，法院可以酌减。",
                "没有找到推翻《民法典》第585条的判例，可以请求酌减。",
                "未找到与《民法典》第585条相反的规定，因此可以酌减。")) {
            when(model.generate(anyList(), anyList())).thenReturn(
                    Response.from(AiMessage.from(List.of(lawCall("nf-" + Math.abs(ans.hashCode()), "585")))),
                    Response.from(AiMessage.from(ans)));
            String out = String.valueOf(svcNf.chat(user, ask("查民法典第585条")).get("answer"));
            assertTrue(out.contains("未核实") && out.contains("585"), "手机端二轮必改2漏标: " + ans + " -> " + out);
        }

        String noCredBody = "{\"error\":\"no_credits\",\"message\":\"balance exhausted\"}";
        PlatformGatewayTransport tNc = mock(PlatformGatewayTransport.class);
        when(tNc.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(402, noCredBody));
        var svcNc = serviceWithGateway(tNc, true);
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(lawCall("vd1", "585")))),
                Response.from(AiMessage.from("Excessive damages may be reduced under Chinese law. Verified.")));
        String enOut = String.valueOf(svcNc.chat(user, ask("Can damages be reduced?")).get("answer"));
        assertTrue(enOut.toLowerCase().contains("unverified"), "手机端句尾 Verified. 必标: " + enOut);
    }

    @Test
    @DisplayName("手机助理：三轮复核必改不误标（合同审阅 4 句）")
    void mobileAssistantReviewRound3ContractSentencesNotFalsePositive() {
        String noCredBody = "{\"error\":\"no_credits\",\"message\":\"balance exhausted\"}";
        PlatformGatewayTransport t = mock(PlatformGatewayTransport.class);
        when(t.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(new PlatformGatewayTransport.Reply(402, noCredBody));
        var svc = serviceWithGateway(t, true);

        for (String ans : List.of(
                "这份合同里，第八条约定争议由甲方所在地法院管辖。",
                "合同的付款安排在第三条，第八条写的是适用中国法。",
                "本协议第三条和第五条适用于双方关联公司。",
                "第三条保密期限写了三年，第五条违约责任没有写金额。")) {
            when(model.generate(anyList(), anyList())).thenReturn(
                    Response.from(AiMessage.from(List.of(lawCall("r3c-" + Math.abs(ans.hashCode()), "585")))),
                    Response.from(AiMessage.from(ans)));
            assertEquals(ans, svc.chat(user, ask("帮我审一下合同")).get("answer"),
                    "手机端合同审阅句不应误标: " + ans);
        }
    }

    @Test
    @DisplayName("手机助理：三轮复核必改不误标（查无后如实说明 3 句）")
    void mobileAssistantReviewRound3HonestNotFoundNotFalsePositive() throws Exception {
        String notFoundRaw9999;
        try (var in = getClass().getResourceAsStream("/pkulaw/2026-11/get_article_notfound.raw")) {
            assertNotNull(in);
            notFoundRaw9999 = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String notFoundRaw585 = notFoundRaw9999.replace("第9999条", "第585条");
        String body9999 = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", notFoundRaw9999)));
        String body585 = cn.hutool.json.JSONUtil.toJsonStr(Map.of("data", Map.of("raw", notFoundRaw585)));

        PlatformGatewayTransport t = mock(PlatformGatewayTransport.class);
        when(t.send(anyString(), anyString(), any(), any(), any(), anyInt()))
                .thenReturn(
                        new PlatformGatewayTransport.Reply(200, body9999),
                        new PlatformGatewayTransport.Reply(200, body585),
                        new PlatformGatewayTransport.Reply(200, body585));
        var svc = serviceWithGateway(t, true);

        for (String[] pair : List.of(
                new String[]{"9999", "民法典第9999条查无此条，请核对条号。"},
                new String[]{"585", "《民法典》第585条查无结果。"},
                new String[]{"585", "《民法典》第585条在法宝中未查到相关内容。"})) {
            when(model.generate(anyList(), anyList())).thenReturn(
                    Response.from(AiMessage.from(List.of(lawCall("r3nf-" + Math.abs(pair[1].hashCode()), pair[0])))),
                    Response.from(AiMessage.from(pair[1])));
            assertEquals(pair[1], svc.chat(user, ask("查民法典第" + pair[0] + "条")).get("answer"),
                    "手机端查无如实说明不应误标: " + pair[1]);
        }
    }
}
