// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.ClipboardItemRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ClipboardService;
import com.checkba.service.LicenseService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.AccountTransport;
import com.checkba.service.entitlement.EntitlementService;
import com.checkba.service.entitlement.FeatureCatalog;
import com.checkba.service.market.MarketPurchaseGate;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingFailureException;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.service.mobile.MobileBillingService;
import com.checkba.service.quota.StageQuotaService;
import com.checkba.service.site.SiteProfileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** What a brand sells comes from its pricing.json, per site; what is not there is not offered and not charged. */
class BrandPricingTest {

    private static final String PLAN = "\"plans\":[{\"skuId\":\"x\",\"amountCents\":100}]";

    /** Longer than new products may be. */
    private static final String OLD_PRODUCT = "old.product." + "x".repeat(70);

    @TempDir
    Path dir;

    /** Bodies of all requests to the website after connecting. */
    private final List<String> sent = new ArrayList<>();
    private String reply = "{\"success\":true,\"outTradeNo\":\"T1\"}";

    private AccountService account() {
        AccountTransport transport = mock(AccountTransport.class);
        when(transport.send(anyString(), anyString(), any(), any())).thenAnswer(inv -> {
            sent.add(inv.getArgument(1) + " " + inv.getArgument(3));
            return new AccountTransport.Reply(200, sent.size() == 1 ? "{\"accountId\":\"a\",\"username\":\"u\"}" : reply);
        });
        AccountService service = new AccountService(
                SiteProfileService.pinnedTo(BrandConfig.get().host("cn", "account")), dir.toString(), transport, null);
        service.connect("awdk_" + "a".repeat(43));
        sent.subList(1, sent.size()).clear();
        return service;
    }

    private EntitlementService entitlements(String site) {
        AccountService account = mock(AccountService.class);
        when(account.currentSite()).thenReturn(site);
        LicenseService license = mock(LicenseService.class);
        when(license.status()).thenReturn(Map.of("unlocked", false));
        return new EntitlementService(license, account, dir.toString());
    }

    private static void notSold(Executable code) {
        assertEquals("not_sold", assertThrows(AccountException.class, code).getReason());
    }

    private static void notSoldOnPhones(Executable code) {
        assertEquals(MobileBillingKind.DISABLED, assertThrows(MobileBillingFailureException.class, code).getKind());
    }

    @Test
    void aBrandWithoutPricesMakesNoOrder() throws Exception {
        BrandTestSupport.with("onesite", () -> {
            AccountService service = account();
            notSold(() -> service.createSubscriptionOrder("k"));
            notSold(() -> service.createRecharge(5000, "k"));
            notSold(() -> service.createPluginSubscriptionOrder("p", "x", 100, "k"));
            notSold(() -> service.purchaseSku("feature:clipboard.unlimited"));
            assertEquals(1, sent.size(), "nothing may reach the website: " + sent);

            reply = "{" + PLAN + ",\"subscribed\":true}";
            assertEquals(Map.of("plans", List.of(), "subscribed", true), service.fetchPluginSubscriptionPlans("p"));
        });
    }

    @Test
    void theOrderHasThePriceOfTheBrand() throws Exception {
        AccountService own = account();
        own.createSubscriptionOrder("k");
        assertTrue(sent.get(1).contains("\"amount\":990,"), sent.toString());
        BrandTestSupport.with("acme", () -> {
            sent.clear();
            account().createSubscriptionOrder("k");
            assertTrue(sent.get(1).contains("\"amount\":1200,"), sent.toString());
            assertTrue(sent.get(1).contains("pro_monthly_intro"), sent.toString());
        });
    }

    @Test
    void withoutAnIntroPriceTheFirstOrderIsTheNormalPlan() throws Exception {
        BrandTestSupport.withChange("acme", brand -> { }, folder -> Files.writeString(folder.resolve("pricing.json"),
                Files.readString(folder.resolve("pricing.json")).replaceFirst("\"intro\": 1200,", "")), () -> {
            account().createSubscriptionOrder("k");
            assertEquals(2, sent.size());
            assertTrue(sent.get(1).contains("\"amount\":8800,"), sent.toString());
            assertTrue(sent.get(1).contains("\"skuId\":\"pro_monthly\""), sent.toString());
        });
    }

    @Test
    void phonesGetNoPlanAndNoTopUpThatTheBrandDoesNotSell() throws Exception {
        MobileBillingClient billing = mock(MobileBillingClient.class);
        SiteProfileService site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        MobileBillingService service = new MobileBillingService(billing, mock(AccountBindingRepository.class),
                mock(UserRepository.class), site, true);
        BrandTestSupport.with("onesite", () -> {
            assertFalse(service.proQuote(1L).available());
            assertEquals(new MobileBillingClient.SubscriptionCapability(false, ""), service.appstoreSubscriptionCapability(1L));
            notSoldOnPhones(() -> service.createPro(1L, "pro_monthly", 14900L, "12345678"));
            notSoldOnPhones(() -> service.prepareAppstoreSubscription(1L));
            for (String channel : new String[]{null, "wxpay-app", "appstore", "googleplay", "wxvp"}) {
                notSoldOnPhones(() -> service.createRecharge(1L, 5000L, "12345678", channel, "credits", "code"));
            }
        });
        // acme sells credit in the App Store, not in Google Play; on intl only on its website
        BrandTestSupport.with("acme", () -> {
            notSoldOnPhones(() -> service.createRecharge(1L, 2000L, "12345678", "googleplay", "topup", null));
            when(site.currentSite()).thenReturn("intl");
            assertEquals(new MobileBillingClient.SubscriptionCapability(false, ""), service.appstoreSubscriptionCapability(1L));
            notSoldOnPhones(() -> service.createRecharge(1L, 700L, "12345678", "appstore", "topup", null));
        });
        verifyNoInteractions(billing);
    }

    @Test
    void emptyOrBrokenPricesSellNothing() throws Exception {
        for (String prices : List.of("{}", "{\"cn\":null}", "{\"cn\":{\"pro\":{},\"topUp\":{},\"marketplace\":null}}",
                "{\"cn\":{\"pro\":{\"monthly\":0,\"products\":{\"appstore\":\"p\"}},\"topUp\":{\"products\":{\"googleplay\":{}}}}}",
                "{\"cn\":{\"pro\":{\"monthly\":\"8800\"}}}")) {
            BrandTestSupport.withChange("acme", brand -> { }, folder -> Files.writeString(folder.resolve("pricing.json"), prices), () -> {
                BrandConfig brand = BrandConfig.get();
                assertFalse(brand.sells("cn", "pro"), prices);
                assertFalse(brand.sells("cn", "marketplace"), prices);
                assertFalse(brand.sellsCreditIn("googleplay", "cn"), prices);
                assertEquals("", brand.appStorePlan("cn"), prices);
            });
        }
    }

    @Test
    void newOrdersTakeTheProductIdsPricingJsonAllows() {
        MobileBillingClient billing = mock(MobileBillingClient.class);
        MobileBillingService service = new MobileBillingService(billing, mock(AccountBindingRepository.class),
                mock(UserRepository.class), SiteProfileService.pinnedTo("https://www.aiworkdeck.com"), true);
        for (String[] order : new String[][]{{"googleplay", "a".repeat(41), "5000"}, {"appstore", ".credits", "5000"},
                {"wxvp", "a".repeat(41), "5000"}, {"wxvp", "credits.cny.50", "5000"}, {"wxvp", "credits_cny_100", "10001"}}) {
            assertThrows(IllegalArgumentException.class, () -> service.createRecharge(1L, Long.valueOf(order[2]), "12345678",
                    order[0], order[1], "code"), String.join(" ", order));
        }
        verifyNoInteractions(billing);
    }

    @Test
    void aPaymentMadeBeforeThePriceListChangedIsStillConfirmed() throws Exception {
        var paid = new MobileBillingClient.RechargeStatus("paid", true, 5000);
        var plan = new MobileBillingClient.SubscriptionConfirmation("CONFIRMED", Map.of());
        MobileBillingClient billing = mock(MobileBillingClient.class);
        when(billing.queryRecharge("a", "T1")).thenReturn(paid);
        when(billing.confirmAppstore("a", "T1", "jws")).thenReturn(paid);
        when(billing.confirmGooglePlay("a", "T1", OLD_PRODUCT, "token")).thenReturn(paid);
        when(billing.confirmAppstoreSubscription("a", "jws")).thenReturn(plan);
        var binding = new com.checkba.model.entity.AccountBinding();
        binding.setExternalAccountId("a");
        AccountBindingRepository bindings = mock(AccountBindingRepository.class);
        when(bindings.findByUserId(1L)).thenReturn(java.util.Optional.of(binding));
        UserRepository users = mock(UserRepository.class);
        when(users.findById(1L)).thenReturn(java.util.Optional.of(new com.checkba.model.entity.User()));
        MobileBillingService service = new MobileBillingService(billing, bindings, users,
                SiteProfileService.pinnedTo("https://www.solodesk.example"), true);
        BrandTestSupport.with("onesite", () -> {
            assertTrue(service.queryRecharge(1L, "T1").paid());
            assertTrue(service.confirmAppstore(1L, "T1", "jws").paid());
            assertTrue(service.confirmGooglePlay(1L, "T1", OLD_PRODUCT, "token").paid());
            assertEquals("CONFIRMED", service.confirmAppstoreSubscription(1L, "jws").status());
            AccountService desktop = account();
            reply = "{\"order\":{\"status\":\"paid\"}}";
            assertEquals(Map.of("status", "paid"), desktop.queryRecharge("T1").get("order"));
        });
    }

    @Test
    void anUnlockWithoutAPriceMeansNoLimit() throws Exception {
        BrandTestSupport.with("onesite", () -> {
            EntitlementService free = entitlements("cn");
            assertTrue(free.isEnabled(FeatureCatalog.CLIPBOARD_UNLIMITED));
            assertTrue(free.isEnabled(FeatureCatalog.STAGE_UNLIMITED));
            assertFalse(free.isEnabled(FeatureCatalog.APP_UNLOCKED));
            assertFalse(free.isEnabled(FeatureCatalog.PLAN_PRO));
            assertEquals(List.of(FeatureCatalog.CLIPBOARD_UNLIMITED, FeatureCatalog.STAGE_UNLIMITED), names(free, "features"));
            assertEquals(List.of(FeatureCatalog.APP_UNLOCKED), names(free, "catalog"));
            assertEquals(false, stage(free).usage(1L).get("limited"));
            assertFalse(clipboard(free).list(1L, null, 200).limited());
        });
        // each of the two counts by itself, on each site
        BrandTestSupport.with("acme", () -> {
            assertFalse(entitlements("cn").isEnabled(FeatureCatalog.CLIPBOARD_UNLIMITED));
            assertTrue(entitlements("cn").isEnabled(FeatureCatalog.STAGE_UNLIMITED));
            assertTrue(entitlements("intl").isEnabled(FeatureCatalog.CLIPBOARD_UNLIMITED));
            assertFalse(entitlements("intl").isEnabled(FeatureCatalog.STAGE_UNLIMITED));
        });
    }

    @Test
    void ourOwnLimitsStay() {
        for (String site : List.of("cn", "intl")) {
            EntitlementService own = entitlements(site);
            assertEquals(List.of(), names(own, "features"));
            assertEquals(List.copyOf(FeatureCatalog.all()), names(own, "catalog"));
            assertEquals(true, stage(own).usage(1L).get("limited"));
            assertTrue(clipboard(own).list(1L, null, 200).limited());
        }
    }

    @Test
    void ourOwnProductDoesNotStartWithoutThePricesOfItsUnlocks() throws Exception {
        Path source = Path.of("../brand/aiworkdeck");
        Files.copy(source.resolve("brand.json"), dir.resolve("brand.json"));
        assertThrows(RuntimeException.class, () -> BrandConfig.load(dir, id -> false), "no file");
        Path prices = dir.resolve("pricing.json");
        Files.writeString(prices, "{");
        assertThrows(RuntimeException.class, () -> BrandConfig.load(dir, id -> false), "broken file");
        String all = Files.readString(source.resolve("pricing.json"));
        for (String unlock : List.of("clipboard.unlimited", "stage.unlimited")) {
            Files.writeString(prices, all.replaceFirst("\"" + unlock + "\"", "\"other\""));
            String message = assertThrows(IllegalStateException.class, () -> BrandConfig.load(dir, id -> false)).getMessage();
            assertTrue(message.contains(unlock), message);
        }
        Files.writeString(prices, all);
        assertTrue(BrandConfig.load(dir, id -> false).isLimited("cn", "stage.unlimited"));
        assertTrue(BrandConfig.get().isLimited("cn", "no such price"), "this build is our own product");
    }

    /** Our own folder without prices, with every note a build could have left: it never starts without its limits. */
    @Test
    void noNoteOfTheBuildLiftsOurOwnLimits() throws Exception {
        Files.copy(Path.of("../brand/aiworkdeck/brand.json"), dir.resolve("brand.json"));
        for (String note : new String[]{null, "", "otherBrand=", "otherBrand", "otherBrand=onesite", "ownProduct=false", "otherBrand=\\u00", "\0\1"}) {
            String other = BrandConfig.otherBrand(note == null ? null : new java.io.ByteArrayInputStream(note.getBytes()));
            Files.deleteIfExists(dir.resolve("pricing.json"));
            assertThrows(IllegalStateException.class, () -> BrandConfig.load(dir, id -> id.equals(other)), "note: " + note);
            // one single price missing is enough
            for (String site : List.of("cn", "intl")) {
                for (String unlock : List.of("clipboard.unlimited", "stage.unlimited")) {
                    var prices = (com.fasterxml.jackson.databind.node.ObjectNode) new com.fasterxml.jackson.databind.ObjectMapper()
                            .readTree(Path.of("../brand/aiworkdeck/pricing.json").toFile());
                    ((com.fasterxml.jackson.databind.node.ObjectNode) prices.get(site).get("unlocks")).remove(unlock);
                    Files.writeString(dir.resolve("pricing.json"), prices.toString());
                    String message = assertThrows(IllegalStateException.class,
                            () -> BrandConfig.load(dir, id -> id.equals(other)), "note: " + note).getMessage();
                    assertTrue(message.contains(site + ".unlocks[\"" + unlock), message);
                }
            }
        }
        assertNull(BrandConfig.otherBrand(new java.io.InputStream() {
            @Override public int read() throws java.io.IOException { throw new java.io.IOException("unreadable"); }
        }));
        // another brand is free only with the note for exactly this brand
        Path onesite = Path.of("../brand/fixtures/onesite");
        assertFalse(BrandConfig.load(onesite, id -> id.equals("onesite")).isLimited("cn", "stage.unlimited"));
        assertThrows(IllegalStateException.class, () -> BrandConfig.load(onesite, id -> id.equals("acme")));
    }

    @Test
    void paidItemsOfTheMarketplaceAreOnlyThereWhenTheBrandSellsThem() throws Exception {
        AccountService account = mock(AccountService.class);
        MarketPurchaseGate gate = new MarketPurchaseGate(account, mock(EntitlementService.class));
        assertTrue(gate.isListed(100, false));
        assertThrows(AccountException.class, () -> gate.bearerFor(100, "Item"));
        BrandTestSupport.with("onesite", () -> {
            assertTrue(gate.isListed(0, false));
            assertTrue(gate.isListed(100, true));
            assertFalse(gate.isListed(100, false));
            assertNull(gate.bearerFor(0, "Item"));
            assertThrows(IllegalStateException.class, () -> gate.bearerFor(100, "Item"));
            assertFalse(gate.paymentRequired("{}", "Item", 100).getMessage().contains("购买"));
        });
    }

    @SuppressWarnings("unchecked")
    private static List<Object> names(EntitlementService service, String list) {
        return ((List<Map<String, Object>>) service.snapshot().get(list)).stream().map(item -> item.get("feature")).toList();
    }

    private static StageQuotaService stage(EntitlementService entitlements) {
        return new StageQuotaService(mock(ProjectFileRepository.class), entitlements, true);
    }

    private static ClipboardService clipboard(EntitlementService entitlements) {
        return new ClipboardService(mock(ClipboardItemRepository.class),
                mock(com.checkba.storage.StorageServiceFactory.class), entitlements, true);
    }
}
