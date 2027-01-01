// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.config.PlatformIntlProperties;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.assignment.AssignmentModels;
import com.checkba.service.telemetry.TelemetryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * International site: Claude Opus answers what a person asks where the region allows Claude; everywhere else, and for all
 * background work, nothing changes (dev-board#2989). Real factory, catalogue and region rule; only the HTTP reply is invented.
 */
class IntlMainModelTest {
    private static final String OPUS = "anthropic/claude-opus-5.5", V4 = "deepseek/deepseek-v4-pro",
            KIMI = "moonshotai/kimi-k3", FLASH = "deepseek/deepseek-v4-flash";

    private final Map<String, String> stored = new HashMap<>();
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final PlatformAiChannel channel = mock(PlatformAiChannel.class);
    private boolean gateway;
    /** The website gateway of an international firm account; null = the China site's. */
    private String firmList;
    private List<String> listed = List.of(OPUS, V4, KIMI, FLASH);
    private PlatformModelCatalog catalog;
    private ChatModelFactory models;

    private String reply() {
        return "{\"data\":[" + listed.stream().map(id -> "{\"id\":\"" + id + "\",\"architecture\":{\"input_modalities\":["
                + (id.startsWith("deepseek/") ? "\"text\"" : "\"text\",\"image\"") + "],\"output_modalities\":[\"text\"]},"
                + "\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000001\",\"completion\":\"0.000002\"}}")
                .collect(Collectors.joining(",")) + "]}";
    }

    @BeforeEach
    void setUp() {
        when(channel.connection()).thenAnswer(i -> gateway
                ? new PlatformAiKeyService.Resolved("awdai_a", "a", null, "bailian", "https://cn.example/v1", "qwen3.8-flash")
                : new PlatformAiKeyService.Resolved("sk-or-x", "x", null));
        when(channel.keyFingerprint()).thenAnswer(i -> gateway ? "a" : "x");
        when(channel.apiKey()).thenAnswer(i -> channel.connection().apiKey());
        when(channel.isBailian()).thenAnswer(i -> gateway && firmList == null); // the site, not the key
        when(channel.availableFor(any())).thenReturn(true);
        when(settings.get(anyString(), any())).thenAnswer(i -> stored.getOrDefault((String) i.getArgument(0), i.getArgument(1)));
        stored.put("ai.activeProvider", "AWD_CLOUD");
        catalog = new PlatformModelCatalog(channel, (method, url, key, body) -> new AccountTransport.Reply(200, gateway && firmList != null ? firmList : gateway
                ? "{\"models\":[{\"id\":\"qwen3.8-flash\",\"supportsTools\":true,\"inputPricePerMillion\":1,\"outputPricePerMillion\":2}]}"
                : reply()), "https://openrouter.ai/api/v1");
        catalog.retryDelayMs = 0;
        models = new ChatModelFactory(new AiModelProperties(), settings, channel, mock(PlatformCreditsGate.class),
                mock(PlatformUsageAccountant.class), new AuxModelResolver(settings, "qwen/qwen3.7-flash"), mock(TelemetryService.class));
        models.setPlatformIntlPropertiesForTest(PlatformIntlProperties.defaults());
        var routing = new com.checkba.config.AiProviderRoutingProperties();
        routing.setZdrModels(List.of(FLASH));
        routing.setZdrHelperModel(FLASH);
        models.setProviderRoutingForTest(routing, 0);
        ReflectionTestUtils.setField(models, "platformModelCatalog", catalog);
        ReflectionTestUtils.setField(models, "localMode", true);
        region(AiRegionFixtures.observed("US", "anthropic"));
    }

    private void region(AiRegionPolicy policy) {
        catalog.setRegionPolicyForTest(policy);
        models.setAiRegionPolicyForTest(policy);
    }

    /** The router's own proposal, as the orchestrator hands it over. */
    private String auto(SmartModelRouter.Tier tier, boolean image) {
        String proposed = tier == SmartModelRouter.Tier.DEEP || image ? KIMI : V4;
        return models.adaptPlatformRoute(new SmartModelRouter.RouteDecision("auto", proposed, proposed, tier, "medium", true), image)
                .effectiveModelId();
    }

    private SmartModelRouter.RouteDecision pick(String id) {
        return models.adaptPlatformRoute(new SmartModelRouter.RouteDecision(id, id, id, SmartModelRouter.Tier.BALANCED, "medium", false), false);
    }

    @Test
    @DisplayName("地区允许：智能（普通、难题、带图）、没点名、知识库、交办卡都是 Opus，显示的默认就是它")
    void anAllowedRegionGetsOpusForEveryAnswer() {
        for (var tier : SmartModelRouter.Tier.values()) assertEquals(OPUS, auto(tier, false), tier.name());
        assertEquals(OPUS, auto(SmartModelRouter.Tier.BALANCED, true));
        for (String none : Arrays.asList(null, "", "default")) assertEquals(OPUS, pick(none).effectiveModelId(), "[" + none + "]");
        assertEquals(OPUS, models.resolveMainModel());
        assertEquals(OPUS, AssignmentModels.forCard(null, models).id());
        assertEquals(OPUS, AssignmentModels.forCard("auto", models).id());
    }

    @ParameterizedTest(name = "{0}")
    @NullSource
    @ValueSource(strings = {"CN", "HK", "MO", "RU"})
    @DisplayName("地区不允许或不知道：照旧（V4 Pro，难题和带图 Kimi K3），显示的默认就是实际运行的，不报错")
    void aBlockedOrUnknownRegionKeepsTheOldDefault(String country) {
        region(AiRegionFixtures.observed(country, "anthropic"));
        assertOldDefault();
    }

    @Test
    @DisplayName("没有地区结论、Claude 开关没开、服务器端：同样照旧")
    void noVerdictSwitchOffAndServersKeepTheOldDefault() {
        region(AiRegionPolicy.withDefaults());
        assertOldDefault();
        region(AiRegionFixtures.observed("US"));
        assertOldDefault();
        AiRegionPolicy server = AiRegionPolicy.withDefaults();
        server.setLocalModeForTest(false);
        server.record(8L, AiRegionFixtures.aiRegion("US", "anthropic"));
        region(server);
        ReflectionTestUtils.setField(models, "localMode", false);
        assertOldDefault();
    }

    @Test
    @DisplayName("我们自己的国际服务器（dev-board#2990）：这个人的地区允许就是 Opus（团队账户也一样），到了大陆马上回到旧默认，闭源模型点名也不给")
    void ourServerFollowsTheCountryOfThePerson() {
        boolean[] abroad = {true};
        ServerAiRegion person = mock(ServerAiRegion.class);
        when(person.verdict(any(), any())).thenAnswer(i -> abroad[0] ? AiRegionPolicy.Verdict.ALLOWED : AiRegionPolicy.Verdict.REGION);
        AiRegionPolicy server = AiRegionPolicy.withDefaults();
        server.setLocalModeForTest(false);
        server.setServerRegionForTest(person);
        region(server);
        ReflectionTestUtils.setField(models, "localMode", false);
        assertEquals(OPUS, models.resolveMainModel());
        assertEquals(OPUS, auto(SmartModelRouter.Tier.BALANCED, false));
        firm(OPUS);
        assertEquals(OPUS, models.resolveMainModel(), "firm account");
        abroad[0] = false;
        assertEquals(V4, models.resolveMainModel(), "firm account");
        assertEquals(V4, models.regionReplacement(OPUS, false), "firm account that names Opus itself");
        gateway = false;
        assertOldDefault();
        assertEquals(V4, models.regionReplacement(OPUS, false));
    }

    @Test
    @DisplayName("our server: a list read before the person's region was confirmed does not hide Opus afterwards (dev-board#2998)")
    void theListFollowsTheConfirmation() {
        AiRegionPolicy.Verdict[] verdict = {AiRegionPolicy.Verdict.SWITCH_OFF};
        ServerAiRegion person = mock(ServerAiRegion.class);
        when(person.verdict(any(), any())).thenAnswer(i -> verdict[0]);
        AiRegionPolicy server = AiRegionPolicy.withDefaults();
        server.setLocalModeForTest(false);
        server.setServerRegionForTest(person);
        region(server);
        ReflectionTestUtils.setField(models, "localMode", false);
        assertFalse(catalog.contains(OPUS));
        assertEquals(V4, models.resolveMainModel());
        verdict[0] = AiRegionPolicy.Verdict.ALLOWED;
        assertTrue(catalog.contains(OPUS));
        assertEquals(OPUS, models.resolveMainModel());
        verdict[0] = AiRegionPolicy.Verdict.REGION;
        assertFalse(catalog.contains(OPUS));
    }

    /** The website's list; "" = the website is down. */
    private String offeredList;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path state;

    private PlatformOfferedModels offer(String... ids) {
        offeredList = Arrays.stream(ids).map(id -> "{\"id\":\"" + id + "\"}").collect(Collectors.joining(",", "{\"models\":[", "]}"));
        PlatformOfferedModels offered = new PlatformOfferedModels((method, url, key, body) -> new AccountTransport.Reply(200, offeredList),
                com.checkba.service.site.SiteProfileService.pinnedTo("https://www.workdeck.ai"), state.toString());
        catalog.setOfferedModelsForTest(offered);
        models.setOfferedModelsForTest(offered);
        models.offeredForMenu();
        // With a list on disk the menu does not wait for the new one; this does, and is true only once it was read.
        assertTrue(offered.certainlyLacks("on/no-list"), "the new list was read");
        return offered;
    }

    private String failover(String current, String... tried) { return models.platformFailover(List.of(), current, Set.of(tried), false); }

    @Test
    @DisplayName("名单里没有主答模型（dev-board#2286）：菜单默认、没点名、智能都不是它，用名单里的默认")
    void aMainModelOffTheListIsNotUsed() {
        offer(FLASH, V4, KIMI);
        assertOldDefault();
        assertFalse(models.isAvailableModel(OPUS));
        assertEquals(V4, pick(OPUS).effectiveModelId());
        assertTrue(models.pickReplaced(OPUS));
        for (String id : Arrays.asList(null, "", "default", "auto", V4)) assertFalse(models.pickReplaced(id), "[" + id + "]");
        region(AiRegionFixtures.observed("HK", "anthropic"));
        assertFalse(models.pickReplaced(OPUS), "the region rule hides it: silent as before");
    }

    @Test
    @DisplayName("名单里没有默认、备用、深度模型：菜单默认、智能、带图、换备用都按名单顺序顺延，不走去掉的")
    void missingDefaultsGiveWayToTheNextOnTheList() {
        listed = List.of(V4, KIMI, FLASH, "z/no-tools", "g/first", "g/second");
        offer("g/first", FLASH, "g/second");   // the website's order counts, not the catalogue's
        assertEquals("g/first", models.resolveMainModel());
        assertEquals("g/first", models.intlDefaultModel());
        assertEquals("g/first", catalog.known().defaultModel());
        assertEquals("g/first", pick(null).effectiveModelId());
        assertEquals("g/first", pick(V4).effectiveModelId());
        for (var tier : SmartModelRouter.Tier.values()) assertEquals("g/first", auto(tier, false), tier.name());
        assertEquals("g/first", auto(SmartModelRouter.Tier.BALANCED, true));
        stored.put("ai.defaultModel", KIMI);
        assertEquals("g/first", models.resolveMainModel(), "a stored default that left the list");
        assertEquals("g/first", models.resolveDefaultModel());

        assertEquals(FLASH, failover("g/first"));
        assertEquals("g/first", failover(FLASH));
        assertNull(failover("g/first", "g/first", FLASH), "still two backups at most");

        offer(FLASH, KIMI);   // only our default is missing: the backup we chose comes before the list's order
        assertEquals(KIMI, catalog.current().defaultModel());
        assertEquals(KIMI, failover(FLASH));
    }

    @Test
    @DisplayName("名单与地区目录没有交集：用上一次能用的名单，重启后也是；不清空、不放开、不停交办；名单恢复后跟着恢复")
    void aListThatFitsNothingKeepsTheLastUsableOne() {
        long[] now = {1_000_000};
        PlatformOfferedModels offered = offer(FLASH);
        offered.clock = () -> now[0];
        assertEquals(FLASH, models.resolveMainModel());
        offeredList = "{\"models\":[{\"id\":\"nobody/unknown\"}]}";
        now[0] = System.currentTimeMillis() + 400_000;
        assertFalse(models.assignmentModelNotOffered(KIMI), "read again, and it fits nothing");
        for (int restart = 0; restart < 2; restart++) {
            var menu = models.offeredForMenu();
            assertFalse(menu.lacks(FLASH));
            for (String id : List.of(OPUS, V4, KIMI)) assertTrue(menu.lacks(id) && models.notOffered(id), id);
            assertFalse(models.notOffered(FLASH));
            assertEquals(FLASH, models.resolveMainModel());
            assertEquals(FLASH, auto(SmartModelRouter.Tier.DEEP, false));
            assertFalse(models.assignmentModelNotOffered(KIMI));
            offer("nobody/unknown");   // a new process with the same folder
        }
        offered = offer(KIMI);
        assertEquals(KIMI, models.resolveMainModel());
        assertTrue(models.assignmentModelNotOffered(V4));
    }

    @Test
    @DisplayName("名单与目录没有交集，也没有上一次能用的：只给内置的几个；目录里连内置的都没有，就给第一个能用工具的")
    void aListThatNeverFitLeavesTheBuiltInModels() {
        listed = List.of("x/other", OPUS, V4, KIMI, FLASH);
        offer("nobody/unknown");
        var menu = models.offeredForMenu();
        assertEquals(List.of(OPUS, V4, KIMI), listed.stream().filter(id -> !menu.lacks(id)).toList());
        assertTrue(models.notOffered("x/other"));
        assertEquals(OPUS, models.resolveMainModel());
        assertEquals(KIMI, failover(OPUS));
        assertFalse(models.assignmentModelNotOffered("x/other"));

        region(AiRegionFixtures.observed("HK", "anthropic"));   // another list of the same account: nothing built in is on it
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-y", "y", null));
        listed = List.of("x/other", "x/more");
        assertFalse(models.notOffered("x/other"));
        assertTrue(models.notOffered("x/more"));
        assertEquals("x/other", models.resolveMainModel());
    }

    private void assertOldDefault() {
        assertEquals(V4, auto(SmartModelRouter.Tier.BALANCED, false));
        assertEquals(KIMI, auto(SmartModelRouter.Tier.DEEP, false));
        assertEquals(KIMI, auto(SmartModelRouter.Tier.BALANCED, true));
        assertEquals(V4, pick(null).effectiveModelId());
        assertEquals(V4, models.resolveMainModel());
        assertEquals(V4, AssignmentModels.forCard(null, models).id());
        assertEquals(KIMI, AssignmentModels.forCard("auto", models).id());
    }

    @Test
    @DisplayName("目录是在允许的地区读的，之后人到了不允许的地区：旧目录里还有 Opus，也不用它")
    void aListReadBeforeTheMoveDoesNotKeepOpus() {
        var before = catalog.current();
        assertNotNull(catalog.mainModel(before));
        catalog.setRegionPolicyForTest(AiRegionFixtures.observed("HK", "anthropic"));
        assertNull(catalog.mainModel(before));
    }

    @Test
    @DisplayName("自己选的模型不动")
    void aPickIsKept() {
        for (String id : List.of(V4, KIMI, FLASH)) assertEquals(id, pick(id).effectiveModelId());
        assertEquals(KIMI, AssignmentModels.forCard(KIMI, models).id());
    }

    @Test
    @DisplayName("桌面：用户存过的默认照用；存的那个已不提供就用 Opus")
    void aDefaultStoredOnTheDesktopIsKept() {
        stored.put("ai.defaultModel", KIMI);
        assertEquals(KIMI, models.resolveMainModel());
        assertEquals(KIMI, pick(null).effectiveModelId());
        assertEquals(OPUS, auto(SmartModelRouter.Tier.BALANCED, false), "Auto does not follow the stored default");
        stored.put("ai.defaultModel", "qwen/qwen3.7-flash");
        assertEquals(OPUS, models.resolveMainModel());
    }

    @Test
    @DisplayName("服务器：很早以前存的全站默认压不过 Opus，管理员之后改过的才算")
    void anOldServerWideDefaultDoesNotBeatOpusUnlessChosenSince() {
        ReflectionTestUtils.setField(models, "localMode", false);
        stored.put("ai.defaultModel", FLASH);
        assertEquals(OPUS, models.resolveMainModel());
        stored.put(ChatModelFactory.KEY_DEFAULT_MODEL_CHOSEN, KIMI);
        assertEquals(OPUS, models.resolveMainModel(), "the marker names another model");
        stored.put(ChatModelFactory.KEY_DEFAULT_MODEL_CHOSEN, FLASH);
        assertEquals(FLASH, models.resolveMainModel());
    }

    @Test
    @DisplayName("真实的服务器（没有地区结论）存着旧默认 Flash：显示和运行的都是 V4 Pro，管理员之后改选的才照用")
    void aRealServerWithAnOldStoredDefaultShowsAndRunsTheSameModel() {
        AiRegionPolicy server = AiRegionPolicy.withDefaults();
        server.setLocalModeForTest(false);
        region(server);
        ReflectionTestUtils.setField(models, "localMode", false);
        stored.put("ai.defaultModel", FLASH);
        assertEquals(V4, models.resolveMainModel());
        assertEquals(V4, pick(null).effectiveModelId());
        stored.put(ChatModelFactory.KEY_DEFAULT_MODEL_CHOSEN, FLASH);
        assertEquals(FLASH, models.resolveMainModel());
        assertEquals(FLASH, pick(null).effectiveModelId());
    }

    @Test
    @DisplayName("轮次中途地区变成不允许：给出旧默认，带图给能看图的；地区没变、开源模型、国内网关都不换")
    void aRegionLostDuringATurnNamesTheOldDefault() {
        assertNull(models.regionReplacement(OPUS, false));
        for (String country : Arrays.asList("CN", "HK", "MO", null)) {
            region(AiRegionFixtures.observed(country, "anthropic"));
            assertEquals(V4, models.regionReplacement(OPUS, false), String.valueOf(country));
            assertEquals(KIMI, models.regionReplacement(OPUS, true), "pictures need a model that reads them");
            assertNull(models.regionReplacement(V4, false));
        }
        gateway = true;
        assertNull(models.regionReplacement(OPUS, false));
    }

    @Test
    @DisplayName("地区变成不允许、对话带图、又没有别的能看图的模型：明说不行，不把图发给看不了图的旧默认")
    void aRegionLostWithPicturesAndNoOtherReaderIsAnError() {
        listed = List.of(OPUS, V4, FLASH);
        region(AiRegionFixtures.observed("CN", "anthropic"));
        assertThrows(ChatModelFactory.RegionNotAllowedException.class, () -> models.regionReplacement(OPUS, true));
        assertEquals(V4, models.regionReplacement(OPUS, false));
    }

    @Test
    @DisplayName("标题、摘要、分类和子任务的省钱模型不变")
    void backgroundWorkStaysOnTheCheapModel() {
        assertEquals(FLASH, models.helperModelId(OPUS));
        assertNotEquals(OPUS, models.auxModelIdInEffect());
        assertNotEquals(OPUS, models.resolveDefaultModel(), "callers that name no purpose keep the old default");
    }

    @Test
    @DisplayName("Opus 失败或空回：换到现有的备用模型，不再回到 Opus")
    void opusFallsBackToTheExistingChain() {
        String next = catalog.failover(List.of(), OPUS, Set.of(OPUS), false);
        assertEquals(KIMI, next);
        assertEquals(V4, catalog.failover(List.of(), next, Set.of(OPUS, KIMI), false));
        assertEquals(KIMI, catalog.failover(List.of(), OPUS, Set.of(OPUS), true), "with pictures");
    }

    @Test
    @DisplayName("Opus 不在目录里、关掉、国内站网关：都照旧")
    void withoutOpusInTheListOrOnTheGatewayNothingChanges() {
        gateway = true;
        assertEquals("qwen3.8-flash", models.resolveMainModel());
        gateway = false;
        PlatformIntlProperties off = PlatformIntlProperties.defaults();
        off.setMainModel("");
        catalog.setIntlPropertiesForTest(off);
        assertEquals(V4, models.resolveMainModel());
    }

    /** What the website sends a firm account: the old default, and the main model only where it saw a region that allows it. */
    private void firm(String mainModel) {
        gateway = true;
        firmList = "{\"currency\":\"USD\",\"defaultModel\":\"" + V4 + "\"," + (mainModel == null ? "" : "\"mainModel\":\"" + mainModel + "\",")
                + "\"models\":[" + listed.stream().map(id -> "{\"id\":\"" + id + "\",\"supportsTools\":true,\"supportsVision\":" + !id.startsWith("deepseek/")
                + ",\"inputPricePerMillion\":1,\"outputPricePerMillion\":2}").collect(Collectors.joining(",")) + "]}";
    }

    @Test
    @DisplayName("国际站团队账户（官网网关）：官网给出 mainModel、本机地区也允许才用 Opus；后台工作与备用链照旧")
    void aFirmAccountUsesTheModelTheWebsiteNames() {
        firm(OPUS);
        assertEquals(OPUS, models.resolveMainModel());
        for (var tier : SmartModelRouter.Tier.values()) assertEquals(OPUS, auto(tier, false), tier.name());
        assertEquals(OPUS, pick("default").effectiveModelId());
        assertEquals(KIMI, pick(KIMI).effectiveModelId(), "a choice stays");
        assertEquals(FLASH, models.resolveDefaultModel(), "callers that name no purpose keep the shipped default");
        assertEquals(KIMI, catalog.failover(List.of("qwen/none"), OPUS, Set.of(OPUS), false));
    }

    @Test
    @DisplayName("团队账户：本机地区不允许、未知、服务器端，或官网没给 mainModel：都是旧默认")
    void aFirmAccountWithoutAnAllowedRegionKeepsTheOldDefault() {
        firm(OPUS);
        for (String country : Arrays.asList("CN", "HK", "MO", null)) {
            region(AiRegionFixtures.observed(country, "anthropic"));
            assertEquals(V4, models.resolveMainModel(), String.valueOf(country));
            assertEquals(V4, auto(SmartModelRouter.Tier.BALANCED, false), String.valueOf(country));
        }
        // our own server: the website saw the server's country, not the person's
        AiRegionPolicy server = AiRegionPolicy.withDefaults();
        server.setLocalModeForTest(false);
        server.record(8L, AiRegionFixtures.aiRegion("SG", "anthropic"));
        region(server);
        ReflectionTestUtils.setField(models, "localMode", false);
        assertEquals(V4, models.resolveMainModel());
        assertEquals(KIMI, auto(SmartModelRouter.Tier.DEEP, false));
    }

    @Test
    @DisplayName("a server tells the gateway the countries behind each call: model list and closed-weight models only, never OpenRouter (dev-board#2998)")
    void theGatewayIsToldTheCountries() {
        String[] countries = {"US"};
        ServerAiRegion person = mock(ServerAiRegion.class);
        when(person.verdict(any(), any())).thenAnswer(i -> "US".equals(countries[0]) ? AiRegionPolicy.Verdict.ALLOWED : AiRegionPolicy.Verdict.REGION);
        when(person.statementForCall()).thenAnswer(i -> countries[0]);
        AiRegionPolicy server = AiRegionPolicy.withDefaults();
        server.setLocalModeForTest(false);
        server.setServerRegionForTest(person);
        firm(OPUS);
        List<String> lists = new java.util.ArrayList<>();
        catalog = new PlatformModelCatalog(channel, new AccountTransport() {
            @Override public Reply send(String method, String url, String key, String body) {
                lists.add(null);
                return new Reply(200, gateway ? firmList : reply());
            }
            @Override public Reply send(String method, String url, String key, String body, Map<String, String> headers) {
                lists.add(headers.get("X-AWD-Person-Country"));
                return new Reply(200, firmList);
            }
        }, "https://openrouter.ai/api/v1");
        catalog.retryDelayMs = 0;
        ReflectionTestUtils.setField(models, "platformModelCatalog", catalog);
        ReflectionTestUtils.setField(models, "localMode", false);
        region(server);
        catalog.current();
        catalog.current();
        assertEquals(List.of("US"), lists, "one list for each statement");
        assertEquals(Map.of("X-AWD-Person-Country", "US"), headers("awdai_a", OPUS));
        assertEquals(Map.of(), headers("awdai_a", V4));
        assertEquals(Map.of(), headers("sk-or-x", OPUS));
        assertEquals(V4, models.modelForOtherProcess(OPUS), "the other process cannot name anybody, so it never gets one");
        assertEquals("", ReflectionTestUtils.invokeMethod(models, "askerKey", OPUS));
        assertEquals(":asker=9", PlatformAiUserScope.callAskedBy(9L, () -> ReflectionTestUtils.<String>invokeMethod(models, "askerKey", OPUS)));

        countries[0] = "unknown";
        catalog.current();
        assertEquals(List.of("US", "unknown"), lists);
        assertEquals(Map.of("X-AWD-Person-Country", "unknown"), headers("awdai_a", OPUS));
        assertEquals(V4, models.modelForOtherProcess(OPUS));
        assertEquals(KIMI, models.modelForOtherProcess(KIMI));

        gateway = false;
        assertEquals(OPUS, models.modelForOtherProcess(OPUS), "OpenRouter keys follow their own rule");
        catalog.current();
        assertNull(lists.get(2), "OpenRouter is told nothing");
        gateway = true;
        region(AiRegionFixtures.observed("US", "anthropic"));
        assertEquals(Map.of(), headers("awdai_a", OPUS), "a desktop speaks for itself");
        assertEquals(OPUS, models.modelForOtherProcess(OPUS));
    }

    private Map<String, String> headers(String key, String model) {
        return ReflectionTestUtils.invokeMethod(models, "platformHeaders", key, model);
    }

    @Test
    @DisplayName("团队账户、官网没给 mainModel：旧默认")
    void aFirmAccountOnAnOlderWebsite() {
        firm(null);
        assertEquals(V4, models.resolveMainModel());
        assertEquals(V4, pick("default").effectiveModelId(), "the name shown is the model that answers");
        assertEquals(V4, auto(SmartModelRouter.Tier.BALANCED, false));
    }

    @Test
    @DisplayName("目录里没有 Opus：照旧")
    void opusMissingFromTheList() {
        listed = List.of(V4, KIMI, FLASH);
        assertEquals(V4, models.resolveMainModel());
        assertEquals(V4, auto(SmartModelRouter.Tier.BALANCED, false));
    }

    @Test
    @DisplayName("显示的价钱等于请求的价格上限，只发给两家不留存的主机")
    void theShownPriceIsThePriceAskedFor() {
        var cap = new OpenRouterStandardPrices((method, url, key, body) -> { throw new AssertionError("no request"); },
                "https://openrouter.ai/api/v1", PlatformIntlProperties.defaults()).of(OPUS);
        var shown = IntlPlatformPrices.tier(OPUS, 0);
        assertEquals(cap.prompt(), shown.inputPricePerM());
        assertEquals(cap.completion(), shown.outputPricePerM());
        var row = catalog.current().models().stream().filter(m -> m.id().equals(OPUS)).findFirst().orElseThrow();
        assertEquals(4.0, row.inputPricePerMillion());
        assertEquals(20.0, row.outputPricePerMillion());
        assertEquals(List.of("Amazon Bedrock", "Google"), PlatformIntlProperties.defaults().getOnlyProviders().get(OPUS));
    }
}
