// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.assignment.AssignmentModels;
import com.checkba.service.telemetry.TelemetryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 交办卡与交办行写的名字就是实际会运行的模型（dev-board#2817）：真的 ChatModelFactory 与模型目录，只有 HTTP 回包是假的。 */
class AssignmentModelNameTest {
    private static final String CN = "https://www.aiworkdeck.com/api/account/ai/v1", FIRM = "https://www.workdeck.ai/api/account/ai/v1";
    private static final String CLAUDE = "anthropic/claude-sonnet-5.5", KIMI = "moonshotai/kimi-k3", V4 = "deepseek/deepseek-v4-pro";
    final AtomicInteger calls = new AtomicInteger();
    private final AtomicLong now = new AtomicLong(1_000_000);
    boolean domestic;
    /** 国际站的团队账户：站点是国际站，密钥走百炼网关，目录是团队自己的。 */
    boolean firm;
    /** 非空时百炼网关回这份原文（读不全的目录）。 */
    String gatewayBody;
    /** 非空时每次读目录、回包拿到之后跑一下（读的途中换账户、下一次的目录变了）。 */
    Runnable onFetch;
    /** 没登录：取不到密钥。 */
    boolean signedOut;
    String provider;
    /** 模型目录读不到（没登录、离线）。 */
    boolean offline;
    final java.util.Map<String, String> stored = new java.util.HashMap<>();
    final SystemSettingService settings = mock(SystemSettingService.class);
    PlatformAiChannel channel;
    PlatformModelCatalog catalog;
    ChatModelFactory models;

    static String body(boolean domestic, String... ids) {
        StringJoiner rows = new StringJoiner(",");
        for (String id : ids) {
            rows.add("{\"id\":\"" + id + "\",\"name\":\"CAT " + id + "\"," + (domestic
                    ? "\"supportsTools\":true,\"inputPricePerMillion\":1,\"outputPricePerMillion\":2}"
                    : "\"architecture\":{\"input_modalities\":[\"text\"],\"output_modalities\":[\"text\"]},"
                    + "\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000001\",\"completion\":\"0.000002\"}}"));
        }
        return "{\"" + (domestic ? "models" : "data") + "\":[" + rows + "]}";
    }

    private PlatformAiKeyService.Resolved connection() {
        if (signedOut) throw new com.checkba.service.account.AccountException(com.checkba.service.account.AccountException.Kind.NOT_CONNECTED, "signed out");
        if (domestic) return new PlatformAiKeyService.Resolved("awdai_a", "a", null, "bailian", CN, "qwen3.8-flash");
        if (firm) return new PlatformAiKeyService.Resolved("awdai_f", "f", null, "bailian", FIRM, "qwen3.8-flash");
        return new PlatformAiKeyService.Resolved("sk-or-x", "x", null);
    }

    private String gatewayReply(String url) {
        if (gatewayBody != null) return gatewayBody;
        return url.startsWith(CN) ? body(true, "qwen3.8-flash", "qwen3.8-max") : body(true, "qwen3.8-flash", "qwen/qwen3.7-flash");
    }

    @BeforeEach
    void setUp() {
        channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenAnswer(i -> connection());
        when(channel.keyFingerprint()).thenAnswer(i -> signedOut ? "none" : connection().fingerprint());
        when(channel.isBailian()).thenAnswer(i -> domestic);
        when(channel.availableFor(any())).thenReturn(true);
        catalog = new PlatformModelCatalog(channel, (method, url, key, sent) -> {
            calls.incrementAndGet();
            if (offline) return new AccountTransport.Reply(503, "");
            AccountTransport.Reply reply = new AccountTransport.Reply(200, url.startsWith(CN) || url.startsWith(FIRM) ? gatewayReply(url) : body(false, V4, KIMI, CLAUDE, "qwen/qwen3.8-max-0902", "qwen/qwen3.7-flash", "bytedance-seed/seed-2.0-lite"));
            if (onFetch != null) onFetch.run();
            return reply;
        }, "https://openrouter.ai/api/v1");
        catalog.clock = now::incrementAndGet;
        catalog.retryDelayMs = 1;
        when(settings.get(anyString(), any())).thenAnswer(i -> "ai.activeProvider".equals(i.getArgument(0)) && provider != null
                ? provider : stored.getOrDefault((String) i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> stored.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        AiModelProperties props = new AiModelProperties();
        props.getOllama().setModelName("local-llama");
        models = new ChatModelFactory(props, settings, channel, mock(PlatformCreditsGate.class), mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, "qwen/qwen3.7-flash"), mock(TelemetryService.class));
        ReflectionTestUtils.setField(models, "platformModelCatalog", catalog);
        ReflectionTestUtils.setField(models, "localMode", true);
        AiRegionPolicy hongKong = AiRegionFixtures.observed("HK");
        catalog.setRegionPolicyForTest(hongKong);
        models.setAiRegionPolicyForTest(hongKong);
    }

    void clockForward(long ms) { now.addAndGet(ms); }

    @Test
    @DisplayName("选了本地模型：卡上写本地模型，不写云端的（智能与手选都一样）")
    void aCardMadeOnTheLocalModelNamesTheLocalModel() {
        provider = "OLLAMA";
        for (String picked : new String[] {"auto", KIMI, null}) {
            assertEquals(new AskUserQuestion.CardModel("local-llama", "local-llama"), AssignmentModels.forCard(picked, models), picked);
        }
    }

    @Test
    @DisplayName("云端建的交办，后来切到本地模型：行上写本地模型")
    void aRowNamesTheLocalModelAfterSwitchingToIt() {
        catalog.current();
        assertEquals("CAT " + KIMI, AssignmentModels.nameOf(KIMI, models));
        provider = "OLLAMA";
        assertEquals("local-llama", AssignmentModels.nameOf(KIMI, models));
    }

    @Test
    @DisplayName("重启后目录还没读到：会被换掉的只显示编号，不显示不会运行的名字；读到后显示实际运行的")
    void beforeTheCatalogueIsReadAReplacedModelShowsItsIdOnly() {
        assertEquals(CLAUDE, AssignmentModels.nameOf(CLAUDE, models));
        assertEquals("Kimi K3", AssignmentModels.nameOf(KIMI, models), "a model that is not replaced keeps its name");
        assertEquals(0, calls.get(), "no request for a name");
        assertEquals(V4, models.resolveEffectiveModelId(CLAUDE));
        assertEquals("CAT " + V4, AssignmentModels.nameOf(CLAUDE, models));
    }

    @Test
    @DisplayName("国际站的团队账户：名字来自团队自己的目录；团队没有的写它自己的名字，不写默认模型的，也不留空")
    void aFirmAccountOnTheInternationalSiteReadsItsOwnCatalogue() {
        catalog.current();   // 同一台机器先前用的是国际站平台通道
        firm = true;
        now.addAndGet(10);
        catalog.current();
        assertEquals("CAT qwen/qwen3.7-flash", catalog.knownName("qwen/qwen3.7-flash"));
        assertEquals("CAT qwen/qwen3.7-flash", AssignmentModels.nameOf("qwen/qwen3.7-flash", models));
        assertEquals("Kimi K3", AssignmentModels.nameOf(KIMI, models), "not in the firm's list: it will pause, its own name stays");
        assertEquals(AllowedModels.fromId(CLAUDE).getDisplayName(), AssignmentModels.nameOf(CLAUDE, models), "not replaced on this gateway");
        assertEquals("vendor/gone", AssignmentModels.nameOf("vendor/gone", models));
        firm = false;
        assertEquals("CAT " + V4, AssignmentModels.nameOf(CLAUDE, models), "back on the platform channel it is replaced");
    }

    @Test
    @DisplayName("交办运行改路由时，编号与名字出自同一份目录：再读一次目录里已经没有它，也不会取到空")
    void theIdAndTheNameOfARunComeFromOneCatalogue() {
        domestic = true;
        gatewayBody = body(true, "qwen3.8-flash", KIMI);
        onFetch = () -> gatewayBody = body(true, "qwen3.8-flash");
        catalog.clock = () -> now.addAndGet(61_000);   // 每次读都已过期
        var picked = new SmartModelRouter.RouteDecision(KIMI, KIMI, "", null, null, false);
        var route = models.adaptPlatformRoute(picked, false, true);
        assertEquals(KIMI + " CAT " + KIMI, route.effectiveModelId() + " " + route.effectiveModelName());
        assertEquals(1, calls.get());
    }

    @Test
    @DisplayName("换了站点：名字跟着当前通道的目录，不看哪份过期最晚")
    void theNameFollowsTheCurrentChannel() {
        catalog.current();
        domestic = true;
        now.addAndGet(10);
        String max = AssignmentModels.forCard("auto", models).id();
        assertEquals("CAT qwen3.8-max", AssignmentModels.nameOf(max, models));
        assertEquals("Kimi K3", AssignmentModels.nameOf(KIMI, models), "it will pause here, so its own name stays; never the default model's");
        domestic = false;
        assertEquals("CAT " + KIMI, AssignmentModels.nameOf(KIMI, models));
    }
}
