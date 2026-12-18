// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.config.AiRegionProperties;
import com.checkba.model.ai.AgentMode;
import com.checkba.service.account.AccountTransport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Closed-weight model region rule (item 302). */
class AiRegionPolicyTest {

    private static final AiRegionPolicy.Verdict OK = AiRegionPolicy.Verdict.ALLOWED;
    private static final AiRegionPolicy.Verdict OFF = AiRegionPolicy.Verdict.SWITCH_OFF;
    private static final AiRegionPolicy.Verdict REGION = AiRegionPolicy.Verdict.REGION;

    // ---------------- table ----------------

    @Test
    @DisplayName("family detection: three closed-weight families incl. ~ aliases; open-weight ids untouched")
    void families() {
        assertEquals(AiRegionPolicy.Family.ANTHROPIC, AiRegionPolicy.familyOf("anthropic/claude-sonnet-5.5"));
        assertEquals(AiRegionPolicy.Family.ANTHROPIC, AiRegionPolicy.familyOf("~anthropic/claude-sonnet-latest"));
        assertEquals(AiRegionPolicy.Family.OPENAI, AiRegionPolicy.familyOf("~openai/gpt-latest"));
        assertEquals(AiRegionPolicy.Family.GOOGLE, AiRegionPolicy.familyOf(" Google/Gemini-3.6-Flash "));
        assertNull(AiRegionPolicy.familyOf("~moonshotai/kimi-latest"));
        assertNull(AiRegionPolicy.familyOf("deepseek/deepseek-v4-pro"));
        assertNull(AiRegionPolicy.familyOf(null));
    }

    @Test
    @DisplayName("shipped lists never contain CN, HK or MO")
    void neverListed() {
        AiRegionProperties.defaultCountries().forEach((f, list) -> {
            for (String c : AiRegionPolicy.NEVER_COUNTRIES) assertFalse(list.contains(c), f + " " + c);
            assertFalse(list.contains("UA"), f + " UA (partial support) must be left out");
            assertTrue(list.contains("US") && list.contains("SG") && list.contains("JP"), f);
        });
    }

    @Test
    @DisplayName("platform: switch off (today) denies every closed-weight model, even for a supported country; no region notice")
    void switchOffDenies() {
        AiRegionPolicy p = AiRegionFixtures.observed("US");
        assertEquals(OFF, p.platform("anthropic/claude-sonnet-5.5"));
        assertEquals(OFF, p.platform("~openai/gpt-latest"));
        assertEquals(OK, p.platform("deepseek/deepseek-v4-pro"));
        assertEquals(OFF, AiRegionPolicy.withDefaults().platform("google/gemini-3.6-flash"), "nothing observed");
    }

    @Test
    @DisplayName("platform: switch on + supported country allows only that family (~ alias included)")
    void switchOnAllows() {
        AiRegionPolicy p = AiRegionFixtures.observed("SG", "anthropic");
        assertEquals(OK, p.platform("anthropic/claude-sonnet-5.5"));
        assertEquals(OK, p.platform("~anthropic/claude-sonnet-latest"));
        assertEquals(OFF, p.platform("openai/gpt-5.6-terra"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CN", "HK", "MO", "RU"})
    @DisplayName("platform: switch on but denied country → REGION; a forged server verdict for CN/HK/MO is still denied")
    void deniedCountries(String country) {
        AiRegionPolicy p = AiRegionPolicy.withDefaults();
        Map<String, Object> region = new java.util.HashMap<>(AiRegionFixtures.aiRegion(country, "anthropic", "openai", "google"));
        region.put("closedWeight", Map.of("anthropic", true, "openai", true, "google", true)); // even if the site said yes
        p.record(null, region);
        for (String id : List.of("anthropic/claude-sonnet-5.5", "openai/gpt-5.6-terra", "google/gemini-3.6-flash")) {
            assertEquals(REGION, p.platform(id), country + " " + id);
            assertEquals(REGION, p.byok(id), country + " " + id);
        }
    }

    @Test
    @DisplayName("unknown / missing country denies; a response without aiRegion clears an earlier verdict")
    void unknownDenies() {
        AiRegionPolicy p = AiRegionFixtures.observed(null, "anthropic");
        assertEquals(REGION, p.platform("anthropic/claude-sonnet-5.5"));
        assertEquals(REGION, p.byok("anthropic/claude-sonnet-5.5"));
        AiRegionPolicy q = AiRegionFixtures.observed("US", "anthropic");
        assertEquals(OK, q.platform("anthropic/claude-sonnet-5.5"));
        q.record(null, null); // older website: no aiRegion in the key response
        assertEquals(OFF, q.platform("anthropic/claude-sonnet-5.5"));
        assertEquals(REGION, q.byok("anthropic/claude-sonnet-5.5"));
    }

    @Test
    @DisplayName("verdict older than 24 h is unknown (deny) and triggers a refresh")
    void staleAfter24h() {
        AiRegionPolicy p = AiRegionFixtures.observed("US", "anthropic");
        Instant now = Instant.now();
        AtomicInteger refreshes = new AtomicInteger();
        p.setStaleRefresher(refreshes::incrementAndGet);
        p.clock = () -> now.plus(Duration.ofHours(23));
        assertEquals(OK, p.platform("anthropic/claude-sonnet-5.5"));
        p.clock = () -> now.plus(Duration.ofHours(25));
        assertEquals(OFF, p.platform("anthropic/claude-sonnet-5.5"));
        assertEquals(REGION, p.byok("anthropic/claude-sonnet-5.5"));
        assertEquals(1, refreshes.get());
    }

    @Test
    @DisplayName("BYOK: country list only (no account switch); no observed country → deny")
    void byok() {
        assertEquals(OK, AiRegionFixtures.observed("US").byok("anthropic/claude-sonnet-5.5"));
        assertEquals(OK, AiRegionFixtures.observed("VE").byok("google/gemini-3.6-flash"));
        assertEquals(REGION, AiRegionFixtures.observed("VE").byok("anthropic/claude-sonnet-5.5"));
        assertEquals(REGION, AiRegionPolicy.withDefaults().byok("anthropic/claude-sonnet-5.5"));
        assertEquals(OK, AiRegionPolicy.withDefaults().byok("deepseek/deepseek-v4-flash"));
    }

    @Test
    @DisplayName("client signals only narrow: a mainland verdict on this machine denies an otherwise allowed model")
    void clientNarrowsOnly() {
        AiRegionPolicy p = AiRegionFixtures.observed("US", "anthropic");
        NetworkRegionService n = mock(NetworkRegionService.class);
        p.setNetworkRegionServiceForTest(n);
        when(n.effectiveRegion()).thenReturn(AllowedModels.Region.GLOBAL);
        assertEquals(REGION, p.platform("anthropic/claude-sonnet-5.5"));
        assertEquals(REGION, p.byok("anthropic/claude-sonnet-5.5"));
        when(n.effectiveRegion()).thenReturn(AllowedModels.Region.INTERNATIONAL);
        assertEquals(OK, p.platform("anthropic/claude-sonnet-5.5"));
        // an international client signal never widens a denied country
        AiRegionPolicy hk = AiRegionFixtures.observed("HK", "anthropic");
        hk.setNetworkRegionServiceForTest(n);
        assertEquals(REGION, hk.platform("anthropic/claude-sonnet-5.5"));
    }

    // ---------------- enforcement points ----------------

    private static final String FULL = "{\"data\":[" + String.join(",",
            row("anthropic/claude-sonnet-5.5"), row("~anthropic/claude-sonnet-latest"), row("openai/gpt-5.6-terra"),
            row("deepseek/deepseek-v4-pro"), row("moonshotai/kimi-k3"), row("x-ai/grok-4.3")) + "]}";

    private static String row(String id) {
        return "{\"id\":\"" + id + "\",\"architecture\":{\"input_modalities\":[\"text\",\"image\"],\"output_modalities\":[\"text\"]},"
                + "\"supported_parameters\":[\"tools\"],\"pricing\":{\"prompt\":\"0.000002\",\"completion\":\"0.00001\"}}";
    }

    private static PlatformModelCatalog catalog(AiRegionPolicy policy) {
        PlatformAiChannel channel = mock(PlatformAiChannel.class);
        when(channel.connection()).thenReturn(new PlatformAiKeyService.Resolved("sk-or-a", "fp-a", null));
        AccountTransport transport = (m, u, k, b) -> new AccountTransport.Reply(200, FULL);
        PlatformModelCatalog c = new PlatformModelCatalog(channel, transport, "https://openrouter.ai/api/v1");
        c.retryDelayMs = 0;
        c.setRegionPolicyForTest(policy);
        return c;
    }

    private static List<String> ids(PlatformModelCatalog.Catalog c) {
        return c.models().stream().map(PlatformModelCatalog.Model::id).toList();
    }

    @Test
    @DisplayName("catalogue: switch off = 0.95.1 (no closed-weight, no notice); switch on + US shows the family; HK hides it with a notice")
    void catalogue() {
        PlatformModelCatalog.Catalog off = catalog(AiRegionFixtures.observed("US")).current();
        assertEquals(List.of("deepseek/deepseek-v4-pro", "moonshotai/kimi-k3", "x-ai/grok-4.3"), ids(off));
        assertEquals(0, off.regionHidden());
        assertEquals("deepseek/deepseek-v4-pro", off.defaultModel());

        PlatformModelCatalog.Catalog us = catalog(AiRegionFixtures.observed("US", "anthropic")).current();
        assertTrue(ids(us).containsAll(List.of("anthropic/claude-sonnet-5.5", "~anthropic/claude-sonnet-latest")));
        assertFalse(ids(us).contains("openai/gpt-5.6-terra"));
        assertEquals(0, us.regionHidden());

        PlatformModelCatalog.Catalog hk = catalog(AiRegionFixtures.observed("HK", "anthropic")).current();
        assertTrue(ids(hk).stream().noneMatch(AiRegionPolicy::isClosedWeight));
        assertEquals(2, hk.regionHidden());
        assertTrue(ids(hk).contains("deepseek/deepseek-v4-pro"), "HK users keep open-weight models on intl");
    }

    @Test
    @DisplayName("catalogue: a saved pick of a denied model falls back to the default silently")
    void savedPickFallsBack() {
        assertEquals("deepseek/deepseek-v4-pro",
                catalog(AiRegionFixtures.observed("HK", "anthropic")).resolve("anthropic/claude-sonnet-5.5"));
        assertEquals("anthropic/claude-sonnet-5.5",
                catalog(AiRegionFixtures.observed("US", "anthropic")).resolve("anthropic/claude-sonnet-5.5"));
    }

    @Test
    @DisplayName("Auto (BYOK): a denied country never gets a closed-weight pick")
    void autoPicksOnlyAllowed() {
        SmartModelRouter router = new SmartModelRouter();
        router.setRegionPolicyForTest(AiRegionFixtures.observed("HK"));
        for (String msg : List.of("对比这两份协议的违约责任条款差异", "你好")) {
            for (AgentMode mode : AgentMode.values()) {
                SmartModelRouter.RouteDecision d = router.route("auto", msg, mode, List.of(), null, List.of(),
                        AllowedModels.Region.INTERNATIONAL);
                assertFalse(AiRegionPolicy.isClosedWeight(d.effectiveModelId()), msg + " " + mode + " " + d.effectiveModelId());
            }
        }
        router.setRegionPolicyForTest(AiRegionFixtures.observed("US"));
        assertTrue(AiRegionPolicy.isClosedWeight(router.route("auto", "对比这两份协议的违约责任条款差异", AgentMode.PLAN,
                List.of(), null, List.of(), AllowedModels.Region.INTERNATIONAL).effectiveModelId()));
    }
}
