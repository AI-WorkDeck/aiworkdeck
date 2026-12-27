// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.site.SiteProfileService;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 每个模型在哪里处理由官网的名单说了算（dev-board#2650）：确认留在内地的不需要同意；其余没有同意就不用，
 * 没有人在场时换成留在内地的，一个都没有才拒绝。目录走真实解析，桌面本机形态。
 */
class ModelProcessingPlaceTest {

    private static final List<ChatMessage> HI = List.of(UserMessage.from("hi"));

    private final Map<String, String> stored = new HashMap<>(Map.of("ai.activeProvider", "AWD_CLOUD"));
    private final AtomicInteger sent = new AtomicInteger();
    private String mainland = "";
    private String helpers = "";
    private long now = 1_000_000;
    private HttpServer server;
    private CrossBorderConsentService consent;
    private ChatModelFactory factory;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> { sent.incrementAndGet(); ex.sendResponseHeaders(500, -1); ex.close(); });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/account/ai/v1";
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> stored.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { stored.putAll(inv.getArgument(0)); return null; }).when(settings).setMany(any());
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.isBailian()).thenReturn(true);
        when(channel.usesMachineKey(any())).thenReturn(true);
        when(channel.usesMachineKey(7L)).thenReturn(false);   // 7：云端用户，从没被问过
        when(channel.usesUserKey(7L)).thenReturn(true);
        when(channel.availableFor(any())).thenReturn(true);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("awdai_synthetic", "fp", null, "bailian", base, "stay-max"));
        when(channel.baseUrl(anyString())).thenReturn(base);
        AccountTransport transport = mock(AccountTransport.class);
        when(transport.send(any(), any(), any(), any())).thenAnswer(inv -> new AccountTransport.Reply(200, """
                {"defaultModel":"stay-max","currency":"CNY","marginMultiplier":1,"models":[%s,%s,%s]%s%s}""".formatted(
                model("stay-max", true), model("stay-text", false), model("leave-pro", true), mainland, helpers)));
        PlatformModelCatalog catalog = new PlatformModelCatalog(channel, transport, "https://openrouter.ai/api/v1");
        catalog.clock = () -> now;
        SiteProfileService site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        AccountService account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenReturn("acct-1");
        consent = new CrossBorderConsentService(settings, account, site);
        factory = new ChatModelFactory(new AiModelProperties(), settings, channel,
                mock(PlatformCreditsGate.class), mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                new com.checkba.service.telemetry.TelemetryService(
                        mock(com.checkba.repository.TelemetryEventRepository.class),
                        new com.checkba.service.telemetry.InstallIdentityService(System.getProperty("java.io.tmpdir")), "test"));
        ReflectionTestUtils.setField(factory, "crossBorderConsent", consent);
        ReflectionTestUtils.setField(factory, "platformModelCatalog", catalog);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static String model(String id, boolean vision) {
        return """
                {"id":"%s","name":"Name %s","contextLength":100000,"maxOutputTokens":8000,"supportsTools":true,"supportsVision":%s,"inputPricePerMillion":1,"outputPricePerMillion":2}"""
                .formatted(id, id, vision);
    }

    /** 官网改了名单；目录缓存一分钟后重取。 */
    private void listed(String... ids) {
        mainland = ids.length == 0 ? "" : ",\"mainlandModels\":[\"" + String.join("\",\"", ids) + "\"]";
        now += 61_000;
    }

    private static void refused(org.junit.jupiter.api.function.Executable call) {
        assertEquals(CrossBorderConsentService.REASON, assertThrows(AccountException.class, call).getReason());
    }

    @Test
    @DisplayName("官网还没给名单：和现在一样，没有同意一个都不能用")
    void withoutAListEverythingNeedsTheConsent() {
        refused(() -> factory.requireConsentForModel(1L, "stay-max"));
        refused(() -> factory.getChatModel("stay-max"));
        refused(() -> factory.ensurePaidAccess(1L));
        assertTrue(factory.crossBorderConsentRequired(1L));
        assertTrue(factory.blockedWithoutConsent(1L));
        assertNull(factory.unattendedReplacement(1L, "leave-pro"));
        consent.record();
        assertNotNull(factory.getChatModel("leave-pro"));
    }

    @Test
    @DisplayName("云端还问不了人的功能照常运行，但只用留在内地的模型")
    void cloudWorkThatCannotAskStaysInTheMainland() {
        listed("stay-max", "stay-text");
        assertEquals("stay-max", ConsentExemption.call(() -> factory.unattendedReplacement(7L, "leave-pro")).id());
        assertNull(ConsentExemption.call(() -> factory.unattendedReplacement(7L, "stay-text")));
    }

    @Test
    @DisplayName("留在内地的不问；当面选可能离开的要问；自动选择只用留在内地的")
    void onlyModelsThatMayLeaveAsk() {
        listed("stay-max", "stay-text");
        assertFalse(factory.crossBorderConsentRequired(1L));
        factory.requireConsentForModel(1L, null);
        factory.requireConsentForModel(1L, "stay-text");
        factory.requireConsentForModel(1L, "auto");
        refused(() -> factory.requireConsentForModel(1L, "leave-pro"));
        factory.ensurePaidAccess(1L);
        consent.record();
        factory.requireConsentForModel(1L, "leave-pro");
        var auto = factory.adaptPlatformRoute(new SmartModelRouter.RouteDecision("auto", "leave-pro", "x", SmartModelRouter.Tier.DEEP, "high", true), true);
        assertEquals("stay-max", auto.effectiveModelId());
        var chosen = factory.adaptPlatformRoute(new SmartModelRouter.RouteDecision("leave-pro", "leave-pro", "x", null, null, false), false);
        assertEquals("leave-pro", chosen.effectiveModelId());
    }

    @Test
    @DisplayName("没有人在场：换成留在内地、能力相当的模型并报出名字；能读图的换能读图的")
    void unattendedWorkSwitchesAndSaysSo() {
        listed("stay-text", "stay-max");
        assertEquals("stay-max", factory.resolveEffectiveModelId("leave-pro"));
        assertEquals("Name stay-max", factory.unattendedReplacement(1L, "leave-pro").name());
        assertNull(factory.unattendedReplacement(1L, "stay-text"));
        listed("stay-text");
        assertEquals("stay-text", factory.resolveEffectiveModelId("leave-pro"));
        consent.record();
        assertEquals("leave-pro", factory.resolveEffectiveModelId("leave-pro"));
        assertNull(factory.unattendedReplacement(1L, "leave-pro"));
    }

    @Test
    @DisplayName("名单上已经没有的型号：没有同意也不换，留给交办的「模型已不可用」暂停")
    void aWithdrawnModelIsLeftToThePauseOfTheStandingTask() {
        listed("stay-text");   // the default (stay-max) may leave, so a replacement would be named
        assertNull(factory.unattendedReplacement(1L, AllowedModels.QWEN_3_7_FLASH.getModelId()));
        assertNull(factory.unattendedReplacement(1L, "gone-pro"));
        assertEquals("Name stay-text", factory.unattendedReplacement(1L, null).name());
    }

    @Test
    @DisplayName("阿里云改口：官网把模型移出名单后，手里已有的模型也发不出下一次；撤回只影响可能离开的")
    void aCorrectionReachesModelsAlreadyInUse() {
        listed("stay-max", "stay-text");
        var held = factory.getChatModel("stay-max");
        assertThrows(RuntimeException.class, () -> held.generate(HI));   // the synthetic server answers 500
        int before = sent.get();
        assertTrue(before > 0);
        listed("stay-text");
        refused(() -> held.generate(HI));
        assertEquals(before, sent.get());

        listed("stay-max");
        consent.record();
        var leaving = factory.getChatModel("leave-pro");
        consent.withdraw();
        refused(() -> leaving.generate(HI));
        assertThrows(RuntimeException.class, () -> held.generate(HI));
        assertTrue(sent.get() > before, "a mainland model goes on after the withdrawal");
    }

    @Test
    @DisplayName("采集整理、自动写作审读点名用的模型不在菜单里：官网另列就能用，菜单与默认不变；旧官网没有这一项时照旧报未配置")
    void helperModelsAreUsedByNameOnly() {
        listed("stay-max", "stay-text", "qwen3.8-flash", "qwen3.8-max", "qwen3.8-omni-flash");
        ReflectionTestUtils.setField(factory, "localMode", true);
        var timeout = java.time.Duration.ofSeconds(5);
        java.util.function.Supplier<String> capture = () -> PlatformAiUserScope.call(1L, () -> factory.getPlatformAuxChatModel(timeout, 100, true).modelId());
        assertThrows(com.checkba.exception.FeatureNotConfiguredException.class, capture::get);
        assertThrows(AccountException.class, () -> factory.getAutomaticWritingReviewModel(timeout, 1));

        helpers = ",\"helperModels\":[" + model("qwen3.8-flash", true) + "," + model("qwen3.8-max", true) + "]";
        now += 61_000;
        assertEquals("qwen3.8-flash", capture.get());
        assertEquals("qwen3.8-flash", factory.getAutomaticWritingReviewModel(timeout, 1).modelName());
        assertFalse(factory.isAvailableModel("qwen3.8-flash"), "not a choice in the menu");
        assertEquals(List.of("stay-max", "stay-text", "leave-pro"), factory.platformCatalog().models().stream().map(PlatformModelCatalog.Model::id).toList());
        assertFalse(factory.crossBorderConsentRequired(1L));

        listed("stay-max", "stay-text", "qwen3.8-max");   // the supplier takes its word back: no consent, so not this model
        assertNotEquals("qwen3.8-flash", capture.get());
        refused(() -> factory.getAutomaticWritingReviewModel(timeout, 1));
    }

    @Test
    @DisplayName("做图用的模型换不了：不在名单里就要同意")
    void fixedModelsCannotBeSwitched() {
        listed("stay-max");
        refused(() -> factory.requireConsentForFixedModel("qwen-image-3.0"));
        listed("stay-max", "qwen-image-3.0");
        factory.requireConsentForFixedModel("qwen-image-3.0");
    }

    @Test
    @DisplayName("出错换模型：正在用内地模型时，有同意也只换到内地的；一个都没有就不换")
    void failoverStaysInTheMainland() {
        listed("stay-max", "stay-text");
        consent.record();
        var chain = java.util.List.of("leave-pro", "stay-text");
        assertEquals("stay-text", factory.platformFailover(chain, "stay-max", java.util.Set.of("stay-max"), false));
        assertNull(factory.platformFailover(chain, "stay-max", java.util.Set.of("stay-max"), true));
        listed();
        assertEquals("leave-pro", factory.platformFailover(chain, "stay-max", java.util.Set.of("stay-max"), false));
    }

    @Test
    @DisplayName("自动选择带图：没有能读图的内地模型时请用户自己选，不悄悄用别的")
    void picturesAreNotSentToAModelThatCannotReadThem() {
        listed("stay-text");
        var route = new SmartModelRouter.RouteDecision("auto", "leave-pro", "x", SmartModelRouter.Tier.DEEP, "high", true);
        assertNull(assertThrows(AccountException.class, () -> factory.adaptPlatformRoute(route, true)).getReason());
        assertEquals("stay-text", factory.adaptPlatformRoute(route, false).effectiveModelId());
    }
}
