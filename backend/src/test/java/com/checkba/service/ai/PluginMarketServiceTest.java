// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.entitlement.EntitlementService;
import com.checkba.service.market.MarketPurchaseGate;
import com.checkba.service.market.RegistryReply;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * PluginMarketService 测试：签名验证（与官网 lib/plugin-signing.ts 的 canonical
 * 形式必须逐字节一致）、哈希校验、路径逃逸防护、安装后默认禁用。
 */
class PluginMarketServiceTest {

    @TempDir
    Path pluginsDir;

    private KeyPair keyPair;
    private String publicKeyPem;
    private final Map<String, String> settingStore = new HashMap<>();
    private PluginService pluginService;
    /** 默认：未连接账户、无任何已购权益（免费项用例走这条，付费用例各自重建） */
    private MarketPurchaseGate gate;

    /**
     * @param accountKey 账户 Key；null = 未连接
     * @param ownedFeature 已购的 feature（skill:/plugin: 命名空间），null = 未购
     */
    private static MarketPurchaseGate gate(String accountKey, String ownedFeature) {
        AccountService account = mock(AccountService.class);
        when(account.currentKeyOrNull()).thenReturn(accountKey);
        when(account.isConnected()).thenReturn(accountKey != null);
        EntitlementService entitlements = mock(EntitlementService.class);
        when(entitlements.isEnabled(anyString()))
                .thenAnswer(inv -> ownedFeature != null && ownedFeature.equals(inv.getArgument(0)));
        return new MarketPurchaseGate(account, entitlements);
    }

    @BeforeEach
    void setUp() throws Exception {
        gate = gate(null, null);
        keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        publicKeyPem = "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(keyPair.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";

        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(inv ->
                settingStore.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> settingStore.put(inv.getArgument(0), inv.getArgument(1)))
                .when(settings).set(anyString(), anyString());
        pluginService = new PluginService(settings, pluginsDir.toString());
        pluginService.registryPublicKey = publicKeyPem;
    }

    /** 与官网 canonicalPayload() 相同的规则：顶层 files<id<publishedAt<version，files 内键排序 */
    private String canonical(String id, String version, String publishedAt, Map<String, String> files) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("files", new TreeMap<>(files));
        payload.put("id", id);
        payload.put("publishedAt", publishedAt);
        payload.put("version", version);
        return cn.hutool.json.JSONUtil.toJsonStr(payload);
    }

    private String sign(String canonical) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(keyPair.getPrivate());
        s.update(canonical.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(s.sign());
    }

    private PluginMarketService service(String pubKey) {
        return new PluginMarketService("http://registry.test/plugins", pubKey, pluginsDir.toString(),
                pluginService, gate);
    }

    @Test void unreachableRegistryShowsFriendlyMessageWithoutRawExceptionText() {
        var service = new PluginMarketService("http://127.0.0.1:1/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate);
        var e = assertThrows(IllegalStateException.class, service::listMarket);
        assertFalse(e.getMessage().contains("IOException"), e.getMessage());
        assertFalse(e.getMessage().contains("127.0.0.1"), e.getMessage());
        assertTrue(e.getMessage().contains("插件广场"), e.getMessage());
    }

    @Test void freshInstallWithoutASiteChoiceNeverContactsTheRegistry(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) {
        var account = mock(AccountService.class);
        var scopedGate = new MarketPurchaseGate(account, mock(EntitlementService.class));
        var fresh = new com.checkba.service.site.SiteProfileService(true, "https://www.aiworkdeck.com", "",
                home.toString(), new com.checkba.service.site.SiteProperties());
        org.springframework.test.util.ReflectionTestUtils.setField(scopedGate, "sites", fresh);
        var calls = new java.util.ArrayList<String>();
        var service = new PluginMarketService("https://www.aiworkdeck.com/api/registry/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, scopedGate) {
            @Override protected String httpGet(String url) { calls.add(url); return "[]"; }
        };
        assertEquals(java.util.List.of(), service.listMarket());
        assertThrows(IllegalStateException.class, service::fetchRevoked);
        assertEquals(java.util.List.of(), calls, "no registry request before a site is chosen");
    }

    @Test void lateRevocationResponseIsRejectedAfterSiteSwitch() {
        var account = mock(AccountService.class);
        var snapshot = new AccountService.ConnectionSnapshot("https://www.workdeck.ai", "test-key", "test", 2L);
        when(account.connectionSnapshot()).thenReturn(snapshot);
        when(account.isCurrentConnection(snapshot)).thenReturn(true);
        var scopedGate = new MarketPurchaseGate(account, mock(EntitlementService.class));
        var service = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, scopedGate) {
            @Override protected String httpGet(String url) {
                when(account.isCurrentConnection(snapshot)).thenReturn(false);
                return "[]";
            }
        };
        assertThrows(IllegalStateException.class, service::fetchRevoked);
    }

    /** dev-board #1933: the site lists private plugins only to allowlisted accounts, so the list and a private install carry the key. */
    @Test void privateListingSendsTheSiteAccountKeyOnListBundleAndFiles() throws Exception {
        byte[] manifestBytes = "{\"id\":\"bsh-desk\",\"name\":\"BSH\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", PluginMarketService.sha256Hex(manifestBytes));
        String sig = sign(canonical("bsh-desk", "1.0.0", "2026-12-04T00:00:00Z", files));
        var account = mock(AccountService.class);
        var snapshot = new AccountService.ConnectionSnapshot("https://www.workdeck.ai", "intl-key", "intl", 2L);
        when(account.connectionSnapshot()).thenReturn(snapshot);
        when(account.currentKeyOrNull()).thenReturn("intl-key");
        when(account.isCurrentConnection(snapshot)).thenReturn(true);
        var scopedGate = new MarketPurchaseGate(account, mock(EntitlementService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(scopedGate, "sites",
                com.checkba.service.site.SiteProfileService.pinnedTo("https://www.workdeck.ai"));
        java.util.List<String> bearers = new java.util.ArrayList<>();
        var service = new PluginMarketService("https://www.aiworkdeck.com/api/registry/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, scopedGate) {
            @Override protected RegistryReply httpGet(String url, String bearer) {
                bearers.add(String.valueOf(bearer));
                if (url.endsWith("/bundle")) return reply(200, bundleJson("bsh-desk", "1.0.0", "2026-12-04T00:00:00Z", files, sig));
                return reply(200, "[{\"id\":\"bsh-desk\",\"version\":\"1.0.0\",\"visibility\":\"private\"}]");
            }
            @Override protected RegistryReply httpGetBytes(String url, String bearer) {
                bearers.add(String.valueOf(bearer));
                return new RegistryReply(200, manifestBytes);
            }
        };
        assertEquals("private", service.listMarket().get(0).getVisibility());
        bearers.clear();
        assertEquals("bsh-desk", service.install("bsh-desk"));
        assertEquals(java.util.List.of("intl-key", "intl-key", "intl-key"), bearers, "listing before install, bundle, file");
    }

    @Test void listingNeverSendsTheAccountKeyToAnotherRegistry() {
        var account = mock(AccountService.class);
        var snapshot = new AccountService.ConnectionSnapshot("https://www.workdeck.ai", "intl-key", "intl", 2L);
        when(account.connectionSnapshot()).thenReturn(snapshot);
        when(account.isCurrentConnection(snapshot)).thenReturn(true);
        var other = new MarketPurchaseGate(account, mock(EntitlementService.class));
        java.util.List<String> urls = new java.util.ArrayList<>();
        var service = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, other) {
            @Override protected String httpGet(String url) { urls.add(url); return "[]"; }
            @Override protected RegistryReply httpGet(String url, String bearer) { throw new AssertionError("key sent to " + url); }
        };
        assertEquals(0, service.listMarket().size());
        assertEquals(java.util.List.of("http://registry.test/plugins"), urls);
    }

    @Test void switchedSiteDownloadsWithMatchingKeyAndRejectsLateBundle() {
        var account = mock(AccountService.class);
        var snapshot = new AccountService.ConnectionSnapshot("https://www.workdeck.ai", "intl-key", "intl", 2L);
        when(account.connectionSnapshot()).thenReturn(snapshot);
        when(account.currentKeyOrNull()).thenReturn("intl-key");
        when(account.isCurrentConnection(snapshot)).thenReturn(true);
        var scopedGate = new MarketPurchaseGate(account, mock(EntitlementService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(scopedGate, "sites",
                com.checkba.service.site.SiteProfileService.pinnedTo("https://www.workdeck.ai"));
        var service = new PluginMarketService("https://www.aiworkdeck.com/api/registry/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, scopedGate) {
            @Override protected RegistryReply httpGet(String url, String bearer) {
                assertTrue(url.startsWith("https://www.workdeck.ai/api/registry/plugins"));
                if (!url.endsWith("/bundle")) return new RegistryReply(200, "[{\"id\":\"demo\",\"priceCents\":100}]".getBytes(StandardCharsets.UTF_8));
                assertEquals("intl-key", bearer);
                when(account.isCurrentConnection(snapshot)).thenReturn(false);
                return new RegistryReply(200, "{}".getBytes(StandardCharsets.UTF_8));
            }
        };
        assertThrows(IllegalStateException.class, () -> service.install("demo"));
        verify(account, atLeast(3)).isCurrentConnection(snapshot);
        assertFalse(Files.exists(pluginsDir.resolve("demo")));
    }

    @Test
    void staleRegistryListingHidesOnlyRetiredPlugin() {
        PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return "[{\"id\":\"hr-template-pack\"},{\"id\":\"hello-plugin\"}]";
            }
        };
        var list = svc.listMarket();
        assertEquals(1, list.size());
        assertEquals("hello-plugin", list.get(0).getId());
    }

    @Test
    void zhTwListingPrefersRegistryZhHant() {
        PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return "[{\"id\":\"hello-plugin\",\"name\":\"剪贴板\",\"description\":\"收集剪贴内容\","
                        + "\"i18n\":{\"zh-hant\":{\"name\":\"剪貼簿（官方）\",\"description\":\"收集剪貼內容（官方）\"}}},"
                        + "{\"id\":\"other-plugin\",\"name\":\"其他\",\"description\":\"说明\"}]";
            }
        };
        var tw = com.checkba.service.AppLanguageScope.call("zh-TW", svc::listMarket);
        assertEquals("剪貼簿（官方）", tw.get(0).getName());
        assertEquals("收集剪貼內容（官方）", tw.get(0).getDescription());
        assertEquals("說明", tw.get(1).getDescription(), "no zh-hant entry: Simplified converted");
        var cn = com.checkba.service.AppLanguageScope.call("zh-CN", svc::listMarket);
        assertEquals("剪贴板", cn.get(0).getName());
    }

    @Test
    void englishListingUsesRegistryEnOnlyWhereTextIsStillChinese() {
        PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return "[{\"id\":\"due-diligence\",\"name\":\"尽调报告\",\"description\":\"尽调底稿入库整理\","
                        + "\"i18n\":{\"en\":{\"name\":\"Due Diligence Report\",\"description\":\"Files diligence workpapers\"}}},"
                        + "{\"id\":\"other-plugin\",\"name\":\"其他\",\"description\":\"说明\"},"
                        + "{\"id\":\"english-plugin\",\"name\":\"Event Lead Portal\",\"description\":\"QR leads\","
                        + "\"i18n\":{\"en\":{\"name\":\"Should not replace English\"}}}]";
            }
        };
        var en = com.checkba.service.AppLanguageScope.call("en-US", svc::listMarket);
        assertEquals("Due Diligence Report", en.get(0).getName());
        assertEquals("Files diligence workpapers", en.get(0).getDescription());
        assertEquals("其他", en.get(1).getName(), "no en entry: registry text kept");
        assertEquals("Event Lead Portal", en.get(2).getName(), "already English: i18n.en does not override");
        var de = com.checkba.service.AppLanguageScope.call("de-DE", svc::listMarket);
        assertEquals("Due Diligence Report", de.get(0).getName(), "any non-Chinese UI prefers English over Chinese");
        var cn = com.checkba.service.AppLanguageScope.call("zh-CN", svc::listMarket);
        assertEquals("尽调报告", cn.get(0).getName());
        // patrol 1204-0720: search covers both languages whatever the UI shows
        assertTrue(en.get(0).getSearchTerms().containsAll(java.util.List.of("尽调报告", "尽调底稿入库整理", "Due Diligence Report")));
        assertTrue(cn.get(0).getSearchTerms().contains("Files diligence workpapers"));
    }

    @Test
    void pluginOwnL10nWinsOverRegistryEnglishEvenWhenItContainsKanji() throws Exception {
        // dev-board#2177: a Japanese name such as 訴訟ビジュアライゼーション has Han characters; W40 took it for
        // untranslated Chinese and swapped in the registry English. Only text the plugin's l10n left unchanged swaps.
        java.nio.file.Path dir = pluginsDir.resolve("lit-plugin");
        java.nio.file.Files.createDirectories(dir.resolve("l10n"));
        java.nio.file.Files.writeString(dir.resolve("manifest.json"),
                "{\"id\":\"lit-plugin\",\"name\":\"诉讼可视化\",\"version\":\"1.0.0\",\"description\":\"生成诉讼图表\"}");
        java.nio.file.Files.writeString(dir.resolve("l10n/zh-CN.json"),
                "{\"plugin.name\":\"诉讼可视化\",\"plugin.description\":\"生成诉讼图表\"}");
        java.nio.file.Files.writeString(dir.resolve("l10n/ja-JP.json"),
                "{\"plugin.name\":\"訴訟ビジュアライゼーション\",\"plugin.description\":\"訴訟チャートを生成します。\"}");
        java.nio.file.Files.writeString(dir.resolve("l10n/ar-SA.json"),
                "{\"plugin.name\":\"التصور التقاضي\",\"plugin.description\":\"إنشاء مخططات التقاضي\"}");
        pluginService.rescan();
        PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return "[{\"id\":\"lit-plugin\",\"name\":\"诉讼可视化\",\"description\":\"生成诉讼图表\","
                        + "\"i18n\":{\"en\":{\"name\":\"Litigation Visualization\",\"description\":\"Build litigation charts\"}}}]";
            }
        };
        var ja = com.checkba.service.AppLanguageScope.call("ja-JP", svc::listMarket);
        assertEquals("訴訟ビジュアライゼーション", ja.get(0).getName());
        assertEquals("訴訟チャートを生成します。", ja.get(0).getDescription());
        var ar = com.checkba.service.AppLanguageScope.call("ar-SA", svc::listMarket);
        assertEquals("التصور التقاضي", ar.get(0).getName());
        var de = com.checkba.service.AppLanguageScope.call("de-DE", svc::listMarket);
        assertEquals("Litigation Visualization", de.get(0).getName(), "no de-DE table: English, never Chinese");
        assertEquals("Build litigation charts", de.get(0).getDescription());
        var cn = com.checkba.service.AppLanguageScope.call("zh-CN", svc::listMarket);
        assertEquals("诉讼可视化", cn.get(0).getName());
    }

    @Test
    void chineseListingUsesRegistryZhWhenIntlBaseIsEnglish() {
        PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return "[{\"id\":\"pitch-materials\",\"name\":\"Bids and Proposals\",\"description\":\"Draft bids\",\"contentLanguage\":\"zh\","
                        + "\"i18n\":{\"zh\":{\"name\":\"投标与提案\",\"description\":\"起草投标书\"}}},"
                        + "{\"id\":\"event-portal\",\"name\":\"Event Lead Portal\",\"description\":\"QR leads\"}]";
            }
        };
        var cn = com.checkba.service.AppLanguageScope.call("zh-CN", svc::listMarket);
        assertEquals("投标与提案", cn.get(0).getName());
        assertEquals("起草投标书", cn.get(0).getDescription());
        assertEquals("Event Lead Portal", cn.get(1).getName(), "no i18n.zh: base kept");
        var tw = com.checkba.service.AppLanguageScope.call("zh-TW", svc::listMarket);
        assertEquals("投標與提案", tw.get(0).getName(), "zh-TW converts the canonical Simplified");
        var en = com.checkba.service.AppLanguageScope.call("en-US", svc::listMarket);
        assertEquals("Bids and Proposals", en.get(0).getName());
        assertEquals("zh", en.get(0).getContentLanguage(), "plugin contentLanguage passes through for the In Chinese tag");
        assertFalse(en.get(0).isLocalized(), "unlocalized Chinese-only third-party plugin stays localized=false");
    }

    /** dev-board#2203 (R2): plugins with l10n for the active UI locale are marked localized and clear contentLanguage=zh. */
    @Test
    void localizedPluginClearsChineseOnlyTagInJapaneseAndArabicWhileThirdPartyChinesePluginKeepsIt() throws Exception {
        Path bundledDir = pluginsDir.resolve("bundled-l10n-test");
        Path lvL10n = bundledDir.resolve("litigation-visual/l10n");
        Files.createDirectories(lvL10n);
        Files.writeString(lvL10n.resolve("zh-CN.json"), "{\"name\":\"诉讼可视化\",\"desc\":\"生成诉讼图表\"}");
        Files.writeString(lvL10n.resolve("ja-JP.json"), "{\"name\":\"訴訟の可視化\",\"desc\":\"事件資料を選択\"}");
        Files.writeString(lvL10n.resolve("ar-SA.json"), "{\"name\":\"التصور القضائي\",\"desc\":\"إنشاء مخططات قضائية\"}");
        pluginService.bundledDir = bundledDir.toString();

        PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return "[{\"id\":\"litigation-visual\",\"name\":\"诉讼可视化\",\"description\":\"生成诉讼图表\",\"contentLanguage\":\"zh\"},"
                        + "{\"id\":\"third-party-cn\",\"name\":\"离婚协议助手\",\"description\":\"仅中文模板\",\"contentLanguage\":\"zh\"}]";
            }
        };

        var ja = com.checkba.service.AppLanguageScope.call("ja-JP", svc::listMarket);
        assertTrue(ja.get(0).isLocalized(), "bundled/l10n plugin is localized in ja-JP");
        assertNull(ja.get(0).getContentLanguage(), "localized plugin no longer carries contentLanguage=zh");
        assertEquals("訴訟の可視化", ja.get(0).getName());
        assertFalse(ja.get(1).isLocalized(), "pure-Chinese 3rd-party plugin is not localized in ja-JP");
        assertEquals("zh", ja.get(1).getContentLanguage());

        var ar = com.checkba.service.AppLanguageScope.call("ar-SA", svc::listMarket);
        assertTrue(ar.get(0).isLocalized(), "bundled/l10n plugin is localized in ar-SA");
        assertNull(ar.get(0).getContentLanguage());
        assertEquals("التصور القضائي", ar.get(0).getName());
        assertFalse(ar.get(1).isLocalized());
        assertEquals("zh", ar.get(1).getContentLanguage());

        // Plugin shipping only en-US l10n (no ja-JP table) is localized in en-US, NOT in ja-JP
        Path enOnlyL10n = bundledDir.resolve("en-only-plugin/l10n");
        Files.createDirectories(enOnlyL10n);
        Files.writeString(enOnlyL10n.resolve("zh-CN.json"), "{\"name\":\"仅英中插件\"}");
        Files.writeString(enOnlyL10n.resolve("en-US.json"), "{\"name\":\"English Only Plugin\"}");
        PluginMarketService enOnlySvc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return "[{\"id\":\"en-only-plugin\",\"name\":\"仅英中插件\",\"description\":\"仅英中\",\"contentLanguage\":\"zh\"}]";
            }
        };
        var enView = com.checkba.service.AppLanguageScope.call("en-US", enOnlySvc::listMarket).get(0);
        assertTrue(enView.isLocalized(), "plugin with en-US l10n is localized in en-US");
        assertNull(enView.getContentLanguage());
        var jaFallbackView = com.checkba.service.AppLanguageScope.call("ja-JP", enOnlySvc::listMarket).get(0);
        assertFalse(jaFallbackView.isLocalized(), "en-US fallback must not mark plugin as localized in ja-JP");
        assertEquals("zh", jaFallbackView.getContentLanguage());
    }

    @Test
    @DisplayName("W39：注册表 minHostVersion 高于本机时标 requiresHostVersion；达标、dev 态、未声明一律不标；远端同名字段不采信")
    void listMarketMarksVersionsThisAppIsTooOldFor() {
        PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return "[{\"id\":\"needs-new\",\"version\":\"0.2.0\",\"minHostVersion\":\"0.92.0\"},"
                        + "{\"id\":\"fits\",\"version\":\"0.1.0\",\"minHostVersion\":\"0.91.0\"},"
                        + "{\"id\":\"no-field\",\"version\":\"0.1.0\",\"requiresHostVersion\":\"9.9.9\"}]";
            }
        };
        svc.appVersion = "0.91.2";
        var list = svc.listMarket();
        assertEquals("0.92.0", list.get(0).getRequiresHostVersion());
        assertEquals(null, list.get(1).getRequiresHostVersion());
        assertEquals(null, list.get(2).getRequiresHostVersion(), "a registry-supplied requiresHostVersion is ignored");
        svc.appVersion = "dev";
        assertEquals(null, svc.listMarket().get(0).getRequiresHostVersion(), "dev builds are never blocked");
        assertEquals(null, PluginMarketService.hostTooOldFor("not-semver", "0.91.2"));
        assertEquals("0.92.0", PluginMarketService.hostTooOldFor("0.92.0", "0.91.9"));
        assertEquals(null, PluginMarketService.hostTooOldFor("0.92.0", "0.92.0"));
    }

    @Test
    void retiredPluginCannotBeDownloadedEvenWithAStaleRegistry() {
        assertTrue(assertThrows(IllegalStateException.class,
                () -> service(publicKeyPem).install("hr-template-pack")).getMessage().contains("下架"));
        assertFalse(Files.exists(pluginsDir.resolve("hr-template-pack")));
    }

    @Test
    @DisplayName("minHostVersion 安装闸（规范 v2.7 P0）：宿主达标放行、不达标抛异常、dev 态与无声明放行")
    void minHostVersionInstallGate() throws Exception {
        PluginMarketService svc = service("");
        java.nio.file.Path staging = pluginsDir.resolve("staging-test");
        java.nio.file.Files.createDirectories(staging);

        // 无 manifest：不拦（既有验签链路的职责）
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> svc.checkMinHostVersion(staging));

        java.nio.file.Files.writeString(staging.resolve("manifest.json"),
                "{\"id\":\"x\",\"minHostVersion\":\"0.29.0\"}");
        svc.appVersion = "0.28.0";
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> svc.checkMinHostVersion(staging));
        org.junit.jupiter.api.Assertions.assertTrue(e.getMessage().contains("0.29.0"));

        svc.appVersion = "0.29.0";
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> svc.checkMinHostVersion(staging));

        svc.appVersion = "dev";
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> svc.checkMinHostVersion(staging));

        java.nio.file.Files.writeString(staging.resolve("manifest.json"),
                "{\"id\":\"aifirm-partner\",\"minHostVersion\":\"0.88.2\"}");
        svc.appVersion = "0.88.1";
        svc.codeSourcePath = "/Users/example/.aiworkdeck/overlay/0.88/backend-app/0.88.2/app.jar";
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> svc.checkMinHostVersion(staging));
    }

    @Test
    @DisplayName("签名验证：正确签名通过，篡改任一字段即失败")
    void signatureVerification() throws Exception {
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", "aa11");
        files.put("tool.jar", "bb22");
        String sig = sign(canonical("demo", "1.0.0", "2026-07-27T00:00:00Z", files));

        PluginMarketService svc = service(publicKeyPem);
        assertTrue(svc.verifySignature("demo", "1.0.0", "2026-07-27T00:00:00Z", files, sig));

        assertFalse(svc.verifySignature("other", "1.0.0", "2026-07-27T00:00:00Z", files, sig), "改 id 应失败");
        assertFalse(svc.verifySignature("demo", "9.9.9", "2026-07-27T00:00:00Z", files, sig), "改版本应失败");
        assertFalse(svc.verifySignature("demo", "1.0.0", "2026-01-01T00:00:00Z", files, sig), "改时间应失败");

        Map<String, String> tampered = new TreeMap<>(files);
        tampered.put("tool.jar", "deadbeef");
        assertFalse(svc.verifySignature("demo", "1.0.0", "2026-07-27T00:00:00Z", tampered, sig), "改文件哈希应失败");
    }

    @Test
    @DisplayName("files 键的顺序不影响验签（两端都按字典序重建）")
    void fileOrderIndependent() throws Exception {
        Map<String, String> sorted = new TreeMap<>();
        sorted.put("a.jar", "1");
        sorted.put("manifest.json", "2");
        String sig = sign(canonical("demo", "1.0.0", "T", sorted));

        // 用插入顺序相反的 map 验签，结果应相同
        Map<String, String> reversed = new LinkedHashMap<>();
        reversed.put("manifest.json", "2");
        reversed.put("a.jar", "1");
        assertTrue(service(publicKeyPem).verifySignature("demo", "1.0.0", "T", new TreeMap<>(reversed), sig));
    }

    @Test
    @DisplayName("未配置公钥时拒绝安装")
    void refuseInstallWithoutPublicKey() {
        PluginMarketService svc = service("");
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> svc.install("demo"));
        assertTrue(e.getMessage().contains("公钥"));
    }

    @Test
    @DisplayName("非法插件 id 被拒绝")
    void rejectInvalidId() {
        PluginMarketService svc = service(publicKeyPem);
        assertThrows(IllegalArgumentException.class, () -> svc.install("../evil"));
        assertThrows(IllegalArgumentException.class, () -> svc.install("UPPER"));
        assertThrows(IllegalArgumentException.class, () -> svc.uninstall("a/b"));
    }

    @Test
    @DisplayName("清单里的路径逃逸被拒绝")
    void unsafePathsRejected() {
        assertFalse(PluginMarketService.isSafeRelPath("../evil.jar"));
        assertFalse(PluginMarketService.isSafeRelPath("/etc/passwd"));
        assertFalse(PluginMarketService.isSafeRelPath("a\\b.jar"));
        assertFalse(PluginMarketService.isSafeRelPath("C:/x.jar"));
        assertFalse(PluginMarketService.isSafeRelPath("a/../../b"));
        assertFalse(PluginMarketService.isSafeRelPath(".awd-market-receipt"));
        assertTrue(PluginMarketService.isSafeRelPath("manifest.json"));
        assertTrue(PluginMarketService.isSafeRelPath("lib/tool.jar"));
    }

    @Test
    @DisplayName("安装：验签与逐文件哈希校验通过后落盘，且插件默认禁用")
    void installHappyPath() throws Exception {
        String manifest = "{\"id\":\"demo\",\"name\":\"演示\",\"version\":\"1.0.0\",\"backendJars\":[\"tool.jar\"]}";
        byte[] manifestBytes = manifest.getBytes(StandardCharsets.UTF_8);
        byte[] jarBytes = new byte[]{0x50, 0x4B, 0x03, 0x04, 0x01};

        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", PluginMarketService.sha256Hex(manifestBytes));
        files.put("tool.jar", PluginMarketService.sha256Hex(jarBytes));
        String sig = sign(canonical("demo", "1.0.0", "2026-07-27T00:00:00Z", files));

        PluginMarketService svc = stubbed(publicKeyPem, files, sig, manifestBytes, jarBytes);
        assertEquals("demo", svc.install("demo"));

        assertTrue(Files.exists(pluginsDir.resolve("demo").resolve("manifest.json")));
        assertArrayEquals(jarBytes, Files.readAllBytes(pluginsDir.resolve("demo").resolve("tool.jar")));
        assertFalse(pluginService.isEnabled("demo"), "在线安装的插件必须默认禁用，等用户确认");
        assertTrue(pluginService.getPluginTools().isEmpty(), "禁用状态下不应加载 JAR 注册工具");
        assertEquals("market", pluginService.installationSource("demo"));
        assertTrue(Files.isRegularFile(pluginsDir.resolve("demo/.awd-market-receipt")));
        pluginService.rescan();
        assertEquals("market", pluginService.installationSource("demo"), "receipt survives a fresh scan");
        Files.write(pluginsDir.resolve("demo/tool.jar"), new byte[]{1, 2, 3});
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"), "modified payload is no longer signed");
    }

    @Test void copiedLocalPluginDoesNotInheritCatalogueProvenance() throws Exception {
        writeInstalledPlugin("1.0.0", false);
        assertEquals("local", pluginService.installationSource("demo"));
        Files.writeString(pluginsDir.resolve("demo/.awd-market-receipt"), "{\"id\":\"demo\",\"version\":\"1.0.0\",\"files\":{\"manifest.json\":\"forged\"},\"signature\":\"forged\"}");
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"));
    }

    @Test void signedReceiptRejectsChangedManifestExtraFilesAndDevMarkers() throws Exception {
        String manifest = "{\"id\":\"demo\",\"version\":\"1.0.0\"}";
        PluginMarketService svc = stubbedWithManifest(manifest);
        svc.install("demo");
        assertEquals("market", pluginService.installationSource("demo"));
        Path directory = pluginsDir.resolve("demo");
        Files.writeString(directory.resolve("manifest.json"), manifest + " ");
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"));
        Files.writeString(directory.resolve("manifest.json"), manifest);
        Files.writeString(directory.resolve("extra.js"), "unsigned payload");
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"));
        Files.delete(directory.resolve("extra.js"));
        Files.writeString(directory.resolve(".awd-dev"), "{}");
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"));
        Files.delete(directory.resolve(".awd-dev"));
        pluginService.rescan();
        assertEquals("market", pluginService.installationSource("demo"));
        Files.delete(directory.resolve(".awd-market-receipt"));
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"), "legacy installs without proof stay conservative");
    }

    @Test void signedReceiptRejectsSymlinksAndWrongKey() throws Exception {
        PluginMarketService svc = stubbedWithManifest("{\"id\":\"demo\",\"version\":\"1.0.0\"}");
        svc.install("demo");
        Path directory = pluginsDir.resolve("demo");
        Path original = directory.resolve("manifest.json");
        Path outside = pluginsDir.resolve("outside.json");
        Files.move(original, outside);
        Files.createSymbolicLink(original, outside);
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"));
        Files.delete(original);
        Files.move(outside, original);
        pluginService.registryPublicKey = "";
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"));
    }

    @Test
    @DisplayName("安装：文件内容与签名清单不符时中止且不落盘")
    void installAbortsOnHashMismatch() throws Exception {
        byte[] manifestBytes = "{\"id\":\"demo\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", PluginMarketService.sha256Hex(manifestBytes));
        String sig = sign(canonical("demo", "1.0.0", "2026-07-27T00:00:00Z", files));

        // 下载到的内容与清单声明的哈希不符（模拟传输中被替换）
        PluginMarketService svc = stubbed(publicKeyPem, files, sig,
                "tampered".getBytes(StandardCharsets.UTF_8), null);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> svc.install("demo"));
        assertTrue(e.getMessage().contains("校验失败"));
        assertFalse(Files.exists(pluginsDir.resolve("demo")), "校验失败不得留下半成品");
    }

    @Test
    @DisplayName("修复：兜底拷贝也失败时 target 一并清掉，不留半成品目录（要么装成，要么什么都不留）")
    void moveStagingToTargetCleansUpTargetWhenFallbackCopyFails() throws Exception {
        // 病灶复现三步：
        // 1) 先让原子 move 失败——target 预置成非空目录，POSIX rename 语义下移动一个目录
        //    到已存在的非空目录会失败（ENOTEMPTY），逼进兜底拷贝分支；
        // 2) 兜底拷贝也失败——target 下预置一个与 staging 内嵌套路径同名的「文件」占位，
        //    拷贝到该路径时因为要把文件当目录写入而抛异常；
        // 3) 断言异常确实抛出，且 target 整个目录被清干净，不留半成品。
        Path staging = Files.createTempDirectory("moveStagingToTargetTest-staging-");
        Files.writeString(staging.resolve("a.txt"), "A", StandardCharsets.UTF_8);
        Files.createDirectories(staging.resolve("sub"));
        Files.writeString(staging.resolve("sub").resolve("b.txt"), "B", StandardCharsets.UTF_8);

        java.io.File target = pluginsDir.resolve("demo").toFile();
        Files.createDirectories(target.toPath());
        Files.writeString(target.toPath().resolve("existing-junk.txt"), "占位，撑起非空目录", StandardCharsets.UTF_8);
        // 与 staging/sub 同名但是文件——拷贝 sub/b.txt 时会因为「同名节点已是文件」而失败
        Files.writeString(target.toPath().resolve("sub"), "我是文件不是目录", StandardCharsets.UTF_8);

        PluginMarketService svc = service(publicKeyPem);
        assertThrows(Exception.class, () -> svc.moveStagingToTarget(staging, target));

        assertFalse(Files.exists(target.toPath()),
                "兜底拷贝失败后 target 必须被清掉，不能留下拷贝到一半的半成品目录");
    }

    @Test
    @DisplayName("安装：签名无效时中止，不发起任何文件下载")
    void installAbortsOnBadSignature() throws Exception {
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", "00");
        String badSig = Base64.getEncoder().encodeToString(new byte[64]);

        boolean[] downloaded = {false};
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService, gate) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                return reply(200, url.endsWith("/plugins")
                        ? "[]"
                        : bundleJson("demo", "1.0.0", "2026-07-27T00:00:00Z", files, badSig));
            }
            @Override
            protected RegistryReply httpGetBytes(String url, String bearer) {
                downloaded[0] = true;
                return reply(200, "");
            }
        };
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> svc.install("demo"));
        assertTrue(e.getMessage().contains("签名验证失败"));
        assertFalse(downloaded[0], "验签失败必须在下载任何文件之前中止");
    }

    // ==== manifest.packs 联动（规范 v2.3 / NATIVE_PACK_DISTRIBUTION §11.4） ====

    /** 装一个 manifest 声明了 packs 的插件，返回打桩过的 service（pack 服务由调用方注入） */
    private PluginMarketService stubbedWithManifest(String manifest) throws Exception {
        byte[] manifestBytes = manifest.getBytes(StandardCharsets.UTF_8);
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", PluginMarketService.sha256Hex(manifestBytes));
        String sig = sign(canonical("demo", "1.0.0", "2026-07-27T00:00:00Z", files));
        return stubbed(publicKeyPem, files, sig, manifestBytes, null);
    }

    @Test
    @DisplayName("安装成功后按 manifest.packs 逐个异步安装依赖的资源包")
    void installQueuesDeclaredPacks() throws Exception {
        PluginMarketService svc = stubbedWithManifest(
                "{\"id\":\"demo\",\"name\":\"演示\",\"version\":\"1.0.0\","
                        + "\"packs\":[\"litviz-fonts\",\"demo-pack\"]}");
        com.checkba.service.pack.NativePackService packs =
                mock(com.checkba.service.pack.NativePackService.class);
        svc.setNativePackService(packs);

        assertEquals("demo", svc.install("demo"));

        verify(packs).installAsync("litviz-fonts");
        verify(packs).installAsync("demo-pack");
        verifyNoMoreInteractions(packs);
    }

    @Test
    @DisplayName("pack 排队失败不回滚插件——pack 有自己的状态机与重试面")
    void packInstallFailureDoesNotRollbackPlugin() throws Exception {
        PluginMarketService svc = stubbedWithManifest(
                "{\"id\":\"demo\",\"name\":\"演示\",\"version\":\"1.0.0\",\"packs\":[\"demo-pack\"]}");
        com.checkba.service.pack.NativePackService packs =
                mock(com.checkba.service.pack.NativePackService.class);
        doThrow(new IllegalStateException("注册表不可达")).when(packs).installAsync(anyString());
        svc.setNativePackService(packs);

        assertEquals("demo", svc.install("demo"), "pack 装不上不该让插件安装失败");
        assertTrue(Files.exists(pluginsDir.resolve("demo").resolve("manifest.json")));
    }

    @Test
    @DisplayName("未声明 packs 的插件不触碰 pack 服务")
    void installWithoutPacksDoesNotTouchPackService() throws Exception {
        PluginMarketService svc = stubbedWithManifest(
                "{\"id\":\"demo\",\"name\":\"演示\",\"version\":\"1.0.0\"}");
        com.checkba.service.pack.NativePackService packs =
                mock(com.checkba.service.pack.NativePackService.class);
        svc.setNativePackService(packs);

        assertEquals("demo", svc.install("demo"));
        verifyNoInteractions(packs);
    }

    @Test
    @DisplayName("未注入 pack 服务时安装链路照常工作（单机/单测形态）")
    void installWorksWithoutPackService() throws Exception {
        PluginMarketService svc = stubbedWithManifest(
                "{\"id\":\"demo\",\"name\":\"演示\",\"version\":\"1.0.0\",\"packs\":[\"demo-pack\"]}");

        assertEquals("demo", svc.install("demo"));
        assertTrue(Files.exists(pluginsDir.resolve("demo").resolve("manifest.json")));
    }

    @Test
    @DisplayName("封禁的插件不允许被重新启用")
    void revokedPluginCannotBeEnabled() throws Exception {
        Path dir = pluginsDir.resolve("bad");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("manifest.json"), "{\"id\":\"bad\",\"name\":\"坏插件\"}");
        pluginService.init();
        assertTrue(pluginService.isEnabled("bad"));

        pluginService.applyRevocations(Map.of("bad", "窃取凭据"));
        assertFalse(pluginService.isEnabled("bad"), "封禁应强制禁用");
        assertEquals("窃取凭据", pluginService.revokedReason("bad"));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> pluginService.setEnabled("bad", true));
        assertTrue(e.getMessage().contains("已被平台下架"));
    }

    @Test
    @DisplayName("语义化版本比较用于判断可更新")
    void semverCompare() {
        assertTrue(PluginMarketService.compareSemver("1.0.1", "1.0.0") > 0);
        assertTrue(PluginMarketService.compareSemver("1.2.0", "1.10.0") < 0);
        assertEquals(0, PluginMarketService.compareSemver("2.0.0", "2.0.0"));
        assertTrue(PluginMarketService.compareSemver("1.0.0", "1.0.0-rc.1") > 0);
        assertTrue(PluginMarketService.compareSemver("1.0.0-beta.10", "1.0.0-beta.2") > 0);
        assertTrue(PluginMarketService.compareSemver("1.0.0-beta", "1.0.0-1") > 0);
        assertTrue(PluginMarketService.compareSemver("1.0.0-beta.1", "1.0.0-beta") > 0);
        assertTrue(PluginMarketService.compareSemver("999999999999.0.0", "2.0.0") > 0);
        assertEquals(0, PluginMarketService.compareSemver("1.0.0+build.2", "1.0.0+build.1"));
        for (String invalid : new String[]{null, "dev", "1.0", "01.0.0", "1.0.0oops", "1.0.0-01"}) {
            assertEquals(0, PluginMarketService.compareSemver("1.0.0", invalid), "不能把未知版本当成 0：" + invalid);
            assertEquals(0, PluginMarketService.compareSemver(invalid, "1.0.0"));
        }
    }

    @Test
    void marketUsesLocalVersionAndDiscardsRemoteInstallationState() throws Exception {
        writeInstalledPlugin("0.9.0", true);
        PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                pluginsDir.toString(), pluginService, gate) {
            @Override protected String httpGet(String url) {
                return """
                        [{"id":"demo","version":"1.0.0","installedVersion":"99.0.0"},
                         {"id":"absent","version":"1.0.0","installed":true,"updatable":true,
                          "installedVersion":"0.1.0","purchased":true}]
                        """;
            }
        };
        var list = svc.listMarket();
        assertTrue(list.get(0).isInstalled());
        assertEquals("0.9.0", list.get(0).getInstalledVersion());
        assertTrue(list.get(0).isUpdatable());
        assertFalse(list.get(1).isInstalled());
        assertNull(list.get(1).getInstalledVersion());
        assertFalse(list.get(1).isUpdatable());
        assertFalse(list.get(1).isPurchased());
    }

    @Test
    void marketDoesNotOfferEqualOlderOrInvalidVersions() throws Exception {
        writeInstalledPlugin("1.0.0", true);
        for (String remote : new String[]{"1.0.0", "0.9.0", "1.0.0-rc.1", "1.0.0+build.2", "dev", "2.0oops"}) {
            PluginMarketService svc = new PluginMarketService("http://registry.test/plugins", publicKeyPem,
                    pluginsDir.toString(), pluginService, gate) {
                @Override protected String httpGet(String url) {
                    return "[{\"id\":\"demo\",\"version\":\"" + remote + "\",\"updatable\":true}]";
                }
            };
            assertFalse(svc.listMarket().get(0).isUpdatable(), remote);
        }
    }

    @Test
    void updateRestoresOldFilesAndEnabledStateWhenReplacementFails() throws Exception {
        writeInstalledPlugin("0.9.0", true);
        PluginMarketService svc = spy(stubbedWithManifest("{\"id\":\"demo\",\"version\":\"1.0.0\"}"));
        doAnswer(inv -> {
            File target = inv.getArgument(1);
            Files.createDirectories(target.toPath());
            Files.writeString(target.toPath().resolve("partial.txt"), "incomplete download");
            throw new IOException("simulated replacement failure");
        }).when(svc).moveStagingToTarget(any(Path.class), any(File.class));

        assertThrows(IllegalStateException.class, () -> svc.install("demo"));

        assertOldPluginRetained(true);
        assertFalse(Files.exists(pluginsDir.resolve("demo/partial.txt")));
        assertNoInstallationTempDirectories();
    }

    @Test
    void updateRestoresOldFilesAndDisabledStateWhenRescanFails() throws Exception {
        assertRescanFailureRestores(false);
    }

    @Test
    void updateRestoresOldFilesAndEnabledStateWhenRescanFails() throws Exception {
        assertRescanFailureRestores(true);
    }

    private void assertRescanFailureRestores(boolean enabled) throws Exception {
        writeInstalledPlugin("0.9.0", enabled);
        pluginService = spy(pluginService);
        doThrow(new IllegalStateException("simulated rescan failure")).doCallRealMethod()
                .when(pluginService).rescan();
        PluginMarketService svc = stubbedWithManifest("{\"id\":\"demo\",\"version\":\"1.0.0\"}");

        assertThrows(IllegalStateException.class, () -> svc.install("demo"));

        assertOldPluginRetained(enabled);
        assertNoInstallationTempDirectories();
    }

    @Test
    void updateRestoresOldPluginWhenDownloadedPluginCannotBeRegistered() throws Exception {
        writeInstalledPlugin("0.9.0", true);
        PluginMarketService svc = stubbedWithManifest("""
                {"id":"demo","version":"1.0.0","contributes":{"views":[
                  {"id":"panel","entry":"web/missing.html","placement":"sidebar","scope":"global"}
                ]}}
                """);

        assertThrows(IllegalStateException.class, () -> svc.install("demo"));

        assertOldPluginRetained(true);
        assertNoInstallationTempDirectories();
    }

    @Test
    void updateRejectsSignedManifestIdentityMismatchBeforeTouchingInstalledPlugin() throws Exception {
        writeInstalledPlugin("0.9.0", true);
        PluginMarketService svc = stubbedWithManifest("{\"id\":\"other\",\"version\":\"1.0.0\"}");

        assertThrows(IllegalStateException.class, () -> svc.install("demo"));

        assertOldPluginRetained(true);
        assertNull(pluginService.getPlugin("other"));
        assertNoInstallationTempDirectories();
    }

    @Test
    void successfulUpdateWaitsForConfirmationAndReplacesObsoleteFiles() throws Exception {
        writeInstalledPlugin("0.9.0", true);
        PluginMarketService svc = stubbedWithManifest("{\"id\":\"demo\",\"version\":\"1.0.0\"}");

        assertEquals("demo", svc.install("demo"));

        assertEquals("1.0.0", pluginService.getPlugin("demo").getVersion());
        assertFalse(pluginService.isEnabled("demo"), "新版必须由确认权限后的调用方显式恢复启用");
        assertFalse(Files.exists(pluginsDir.resolve("demo/old.txt")));
        assertNoInstallationTempDirectories();
    }

    private void writeInstalledPlugin(String version, boolean enabled) throws Exception {
        Files.createDirectories(pluginsDir.resolve("demo"));
        Files.writeString(pluginsDir.resolve("demo/manifest.json"),
                "{\"id\":\"demo\",\"version\":\"" + version + "\"}");
        Files.writeString(pluginsDir.resolve("demo/old.txt"), "previous version content");
        pluginService.rescan();
        pluginService.setEnabled("demo", enabled);
    }

    private void assertOldPluginRetained(boolean enabled) throws Exception {
        assertTrue(Files.readString(pluginsDir.resolve("demo/manifest.json")).contains("0.9.0"));
        assertEquals("previous version content", Files.readString(pluginsDir.resolve("demo/old.txt")));
        assertEquals("0.9.0", pluginService.getPlugin("demo").getVersion());
        assertEquals(enabled, pluginService.isEnabled("demo"));
    }

    private void assertNoInstallationTempDirectories() throws Exception {
        try (var paths = Files.list(pluginsDir)) {
            assertEquals(java.util.List.of("demo"), paths.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    private static String bundleJson(String id, String version, String publishedAt,
                                     Map<String, String> files, String sig) {
        cn.hutool.json.JSONObject o = new cn.hutool.json.JSONObject();
        o.set("id", id).set("version", version).set("publishedAt", publishedAt)
                .set("files", files).set("signature", sig);
        return o.toString();
    }

    // ==== 多公钥信任（密钥轮换，dev-board#2310） ====

    private static String pem(KeyPair kp) {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(kp.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
    }

    /** 由 signer 签名的 demo 插件，按 config 公钥配置安装；返回安装结果或抛出 */
    private String installSignedBy(KeyPair signer, String config) throws Exception {
        byte[] manifestBytes = "{\"id\":\"demo\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", PluginMarketService.sha256Hex(manifestBytes));
        KeyPair saved = keyPair;
        keyPair = signer;
        String sig;
        try {
            sig = sign(canonical("demo", "1.0.0", "2026-07-27T00:00:00Z", files));
        } finally {
            keyPair = saved;
        }
        return stubbed(config, files, sig, manifestBytes, null).install("demo");
    }

    private static void assertSignatureRejected(org.junit.jupiter.api.function.Executable install) {
        IllegalStateException e = assertThrows(IllegalStateException.class, install);
        assertTrue(e.getMessage().contains("签名验证失败") || e.getMessage().contains("Signature verification failed"),
                e.getMessage());
    }

    @Test
    @DisplayName("多公钥：A 签名 + 配置 [A] → 安装成功（单公钥行为不变）")
    void keyRingSingleKeyAccepts() throws Exception {
        assertEquals("demo", installSignedBy(keyPair, pem(keyPair)));
    }

    @Test
    @DisplayName("多公钥：B 签名 + 配置 [A,B] → 安装成功")
    void keyRingAcceptsSecondKey() throws Exception {
        KeyPair b = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertEquals("demo", installSignedBy(b, pem(keyPair) + pem(b)));
    }

    @Test
    @DisplayName("多公钥：A 签名 + 配置 [B,A] → 安装成功（顺序无关）")
    void keyRingAcceptsFirstKeyListedLast() throws Exception {
        KeyPair b = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertEquals("demo", installSignedBy(keyPair, pem(b) + "\n" + pem(keyPair)));
    }

    @Test
    @DisplayName("多公钥：B 签名 + 配置 [A] → 拒绝")
    void keyRingRejectsUntrustedKey() throws Exception {
        KeyPair b = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertSignatureRejected(() -> installSignedBy(b, pem(keyPair)));
        assertFalse(Files.exists(pluginsDir.resolve("demo")));
    }

    @Test
    @DisplayName("多公钥：内容被篡改 + 配置 [A,B] → 拒绝")
    void keyRingRejectsTamperedPayload() throws Exception {
        KeyPair b = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] manifestBytes = "{\"id\":\"demo\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> signedFiles = new TreeMap<>();
        signedFiles.put("manifest.json", "0".repeat(64));
        String sig = sign(canonical("demo", "1.0.0", "2026-07-27T00:00:00Z", signedFiles));
        Map<String, String> served = new TreeMap<>();
        served.put("manifest.json", PluginMarketService.sha256Hex(manifestBytes));
        PluginMarketService svc = stubbed(pem(keyPair) + pem(b), served, sig, manifestBytes, null);
        assertSignatureRejected(() -> svc.install("demo"));
        assertFalse(Files.exists(pluginsDir.resolve("demo")));
    }

    @Test
    @DisplayName("多公钥：一段无法解析的公钥块不影响其它块 → A 签名仍可安装")
    void keyRingIgnoresGarbageBlock() throws Exception {
        String garbage = "-----BEGIN PUBLIC KEY-----\nnot-a-real-key!!\n-----END PUBLIC KEY-----\n";
        assertEquals("demo", installSignedBy(keyPair, garbage + pem(keyPair)));
    }

    @Test
    @DisplayName("多公钥：配置为空白或全部无法解析 → 与未配置相同，拒绝安装")
    void keyRingBlankOrAllGarbageRefusesInstall() {
        String garbage = "-----BEGIN PUBLIC KEY-----\nnot-a-real-key!!\n-----END PUBLIC KEY-----\n";
        for (String config : new String[]{"", "  \n  ", garbage}) {
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> installSignedBy(keyPair, config));
            assertTrue(e.getMessage().contains("ai.plugins.registry-public-key"), e.getMessage());
            assertFalse(Files.exists(pluginsDir.resolve("demo")));
        }
    }

    @Test
    @DisplayName("多公钥：广场来源凭据（receipt）在任一受信公钥下验签即算广场来源")
    void keyRingReceiptProvenance() throws Exception {
        KeyPair b = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String garbage = "-----BEGIN PUBLIC KEY-----\nnot-a-real-key!!\n-----END PUBLIC KEY-----\n";
        // receipt 由 A 签名
        installSignedBy(keyPair, pem(keyPair));
        Map<String, String> expectations = new LinkedHashMap<>();
        expectations.put(pem(keyPair), "market");
        expectations.put(pem(b) + pem(keyPair), "market");
        expectations.put(garbage + pem(keyPair), "market");
        expectations.put(pem(b), "local");
        expectations.put("", "local");
        expectations.put("   ", "local");
        for (var entry : expectations.entrySet()) {
            pluginService.registryPublicKey = entry.getKey();
            pluginService.rescan();
            assertEquals(entry.getValue(), pluginService.installationSource("demo"), "A-signed receipt, config " + entry.getKey());
        }
        // receipt 由 B 签名
        Files.walk(pluginsDir.resolve("demo")).sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        installSignedBy(b, pem(keyPair) + pem(b));
        pluginService.registryPublicKey = pem(keyPair) + pem(b);
        pluginService.rescan();
        assertEquals("market", pluginService.installationSource("demo"));
        pluginService.registryPublicKey = pem(keyPair);
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"));
        // 内容被改：任一公钥都不再认
        Files.writeString(pluginsDir.resolve("demo/manifest.json"), "{\"id\":\"demo\",\"version\":\"1.0.0\"} ");
        pluginService.registryPublicKey = pem(keyPair) + pem(b);
        pluginService.rescan();
        assertEquals("local", pluginService.installationSource("demo"));
    }

    // ==== 生产公钥回归 ====

    /**
     * application.yml 里配置的生产公钥，与官网服务器 AWD_PLUGIN_SIGNING_KEY 成对。
     * 上面那些用例用临时密钥对验的是算法与 canonical 形式；这一条钉的是
     * "线上这把公钥确实能验开线上私钥签出来的名"——配错或轮换失误时直接红。
     */
    private static final String PROD_PUBLIC_KEY = """
            -----BEGIN PUBLIC KEY-----
            MCowBQYDK2VwAyEAjAbnyl44SiQF/CTyn59/uHAXCeRTEI0h0Bn5HEv7T4Y=
            -----END PUBLIC KEY-----
            """;

    /** 由配对私钥用 Node 的 crypto.sign 对下方载荷签出，固化在此做跨语言对拍 */
    private static final String PROD_SIGNATURE =
            "XXoQuS5ogi3F/uhnSZtB0gPgiWCAjFmgqAVRSgyr+0GONi825hoo+8d2fPzBl0OSOdqAF2mGzDJhLnOryg3SCg==";

    @Test
    @DisplayName("生产公钥能验开官网私钥签出的真实签名（跨语言对拍）")
    void productionKeyVerifiesRealSignature() throws Exception {
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", "a".repeat(64));
        files.put("tool.jar", "b".repeat(64));

        PluginMarketService svc = service(PROD_PUBLIC_KEY);
        assertTrue(
                svc.verifySignature("demo-plugin", "1.0.0", "2026-07-27T00:00:00.000Z", files, PROD_SIGNATURE),
                "application.yml 的公钥与官网签名私钥不配对——检查是否漏配或轮换未同步");

        // 同一把公钥必须拒绝被篡改的载荷，排除"恒真"式的假通过
        assertFalse(svc.verifySignature("evil-plugin", "1.0.0", "2026-07-27T00:00:00.000Z", files, PROD_SIGNATURE));
    }

    @Test
    @DisplayName("默认品牌确实配置了公钥，且就是与官网私钥成对的那把（防止合并时被清空）")
    void defaultBrandHasPublicKeyConfigured() throws Exception {
        String key = com.checkba.brand.BrandTestSupport.defaultBrandProperty("brand.keys.registry");
        assertTrue(key.contains(PROD_PUBLIC_KEY.strip()),
                "ai.plugins.registry-public-key 为空会让所有在线插件安装被拒绝");
    }

    /** 打桩 HTTP：注册表列表返回空数组（= 免费项），bundle 返回给定清单，file 按路径返回对应内容 */
    private PluginMarketService stubbed(String pubKey, Map<String, String> files, String sig,
                                        byte[] manifestBytes, byte[] jarBytes) {
        return new PluginMarketService("http://registry.test/plugins", pubKey, pluginsDir.toString(),
                pluginService, gate) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                return reply(200, url.endsWith("/plugins")
                        ? "[]"
                        : bundleJson("demo", "1.0.0", "2026-07-27T00:00:00Z", files, sig));
            }
            @Override
            protected RegistryReply httpGetBytes(String url, String bearer) {
                return new RegistryReply(200, url.contains("tool.jar") ? jarBytes : manifestBytes);
            }
        };
    }

    private static RegistryReply reply(int status, String body) {
        return new RegistryReply(status, body.getBytes(StandardCharsets.UTF_8));
    }

    // ==================== 付费项（PR-D） ====================

    /** 注册表列表：一个 ¥19.90 的付费插件 */
    private static String paidRegistryJson() {
        return """
                [{ "id": "demo", "name": "尽调助手", "version": "1.0.0",
                   "priceCents": 1990, "pricingModel": "once" }]""";
    }

    @Test
    @DisplayName("列表：官网旧格式没有 priceCents 时按免费处理（向后兼容，不能把免费项锁住）")
    void listTreatsMissingPriceAsFree() {
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService, gate) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                return reply(200, """
                        [{ "id": "legacy", "name": "老插件", "version": "1.0.0" }]""");
            }
        };
        PluginMarketService.MarketPluginView view = svc.listMarket().get(0);
        assertEquals(0, view.getPriceCents(), "缺字段 = 免费");
        assertEquals("once", view.getPricingModel(), "缺字段按一次性买断兜底");
        assertFalse(view.isPurchased());
    }

    @Test
    @DisplayName("列表：付费项已购时标 purchased（feature 命名空间 plugin:<id>）")
    void listMarksPurchased() {
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService,
                gate("awdk_live", "plugin:demo")) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                return reply(200, paidRegistryJson());
            }
        };
        PluginMarketService.MarketPluginView view = svc.listMarket().get(0);
        assertEquals(1990, view.getPriceCents());
        assertTrue(view.isPurchased());
        assertTrue(svc.accountConnected());
    }

    @Test
    @DisplayName("安装：付费项未连接账户时本地拦下并给出连接引导，不发 bundle 请求")
    void paidInstallWithoutAccountIsBlockedLocally() {
        java.util.List<String> urls = new java.util.ArrayList<>();
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService, gate) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                urls.add(url);
                return reply(200, paidRegistryJson());
            }
        };
        // 登录后置（dev-board#1046）：AccountException(NOT_CONNECTED, reason=market) → 4011，前端就地弹登录层
        com.checkba.service.account.AccountException e = assertThrows(
                com.checkba.service.account.AccountException.class, () -> svc.install("demo"));
        assertEquals("market", e.getReason());
        assertTrue(e.getMessage().contains("连接 AI WorkDeck 账户"), e.getMessage());
        assertTrue(e.getMessage().contains("¥19.90"), "价格要写进引导文案: " + e.getMessage());
        assertNotMistakenForLogout(e.getMessage());
        assertEquals(1, urls.size(), "只查了元数据，不该再打 bundle 端点");
    }

    /**
     * 付费闸门的文案不能撞上前端的掉线启发式：services/api.js 对 {@code code:1} 的消息做子串匹配，
     * 见到「登录」「未授权」「请先」就清本地会话，浏览器端还会跳登录页。这里是业务错误，不是掉线。
     */
    private static void assertNotMistakenForLogout(String message) {
        for (String needle : java.util.List.of("登录", "未授权", "请先")) {
            assertFalse(message.contains(needle),
                    "文案含「" + needle + "」会被前端当成掉线清会话: " + message);
        }
    }

    @Test
    @DisplayName("安装：官网 402 被翻成明确中文（含条目名与价格），不吞成通用失败")
    void paidInstallSurfaces402() {
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService,
                gate("awdk_live", null)) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                if (url.endsWith("/plugins")) return reply(200, paidRegistryJson());
                assertEquals("awdk_live", bearer, "付费项 bundle 请求必须带账户 Bearer");
                return reply(402, "{\"code\":\"payment_required\",\"priceCents\":1990,\"itemName\":\"尽调助手\"}");
            }
        };
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> svc.install("demo"));
        assertTrue(e.getMessage().contains("尽调助手"), e.getMessage());
        assertTrue(e.getMessage().contains("需购买后安装"), e.getMessage());
        assertTrue(e.getMessage().contains("¥19.90"), e.getMessage());
    }

    @Test
    @DisplayName("安装：免费项不带 Authorization（免费流程一字不变）")
    void freeInstallSendsNoBearer() throws Exception {
        byte[] manifestBytes = "{\"id\":\"demo\",\"name\":\"演示\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", PluginMarketService.sha256Hex(manifestBytes));
        String sig = sign(canonical("demo", "1.0.0", "2026-07-27T00:00:00Z", files));

        java.util.List<String> bearers = new java.util.ArrayList<>();
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService,
                gate("awdk_live", null)) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                if (url.endsWith("/plugins")) {
                    return reply(200, "[{\"id\":\"demo\",\"name\":\"演示\",\"priceCents\":0}]");
                }
                bearers.add(String.valueOf(bearer));
                return reply(200, bundleJson("demo", "1.0.0", "2026-07-27T00:00:00Z", files, sig));
            }
            @Override
            protected RegistryReply httpGetBytes(String url, String bearer) {
                bearers.add(String.valueOf(bearer));
                return new RegistryReply(200, manifestBytes);
            }
        };
        assertEquals("demo", svc.install("demo"));
        assertEquals(java.util.List.of("null", "null"), bearers, "已连接账户也不该给免费项带鉴权头");
    }

    @Test
    @DisplayName("安装：价格没查到但本机已连账户时 bundle 与 file 两个端点都带 Bearer")
    void unknownPriceStillSendsBearerWhenConnected() throws Exception {
        byte[] manifestBytes = "{\"id\":\"demo\",\"name\":\"演示\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8);
        Map<String, String> files = new TreeMap<>();
        files.put("manifest.json", PluginMarketService.sha256Hex(manifestBytes));
        String sig = sign(canonical("demo", "1.0.0", "2026-07-27T00:00:00Z", files));

        java.util.List<String> bearers = new java.util.ArrayList<>();
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService,
                gate("awdk_live", "plugin:demo")) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                // 列表端点直接失败 = 价格查不到；付费与否无从判断
                if (url.endsWith("/plugins")) throw new IllegalStateException("注册表不可达: stub");
                bearers.add(String.valueOf(bearer));
                return reply(200, bundleJson("demo", "1.0.0", "2026-07-27T00:00:00Z", files, sig));
            }
            @Override
            protected RegistryReply httpGetBytes(String url, String bearer) {
                bearers.add(String.valueOf(bearer));
                return new RegistryReply(200, manifestBytes);
            }
        };
        assertEquals("demo", svc.install("demo"));
        assertEquals(java.util.List.of("awdk_live", "awdk_live"), bearers,
                "价格未知时本机有 Key 就带上，免得已购用户被 402 反过来指控没付费");
    }

    @Test
    @DisplayName("安装：价格未知 + 未连账户吃到 402 时说「去连接账户」，不说「去购买」")
    void unknownPrice402WithoutAccountSuggestsConnecting() {
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService, gate) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                if (url.endsWith("/plugins")) throw new IllegalStateException("注册表不可达: stub");
                return reply(402, "{\"code\":\"payment_required\",\"priceCents\":1990,\"itemName\":\"尽调助手\"}");
            }
        };
        // 402 降级路径上的未连账户同样是 4011（且不能被「清单无法解析」那层 catch 吞掉）
        com.checkba.service.account.AccountException e = assertThrows(
                com.checkba.service.account.AccountException.class, () -> svc.install("demo"));
        assertEquals("market", e.getReason());
        assertTrue(e.getMessage().contains("连接 AI WorkDeck 账户"), e.getMessage());
        assertFalse(e.getMessage().contains("需购买后安装"),
                "本机没连账户，官网无从查购买记录：402 不等于用户没买过 —— " + e.getMessage());
        assertNotMistakenForLogout(e.getMessage());
    }

    @Test
    @DisplayName("列表：priceCents 畸形（负数 / 超上限的截断值）按未知处理，不展示假价格")
    void listNormalizesMalformedPrice() {
        PluginMarketService svc = new PluginMarketService(
                "http://registry.test/plugins", publicKeyPem, pluginsDir.toString(), pluginService, gate) {
            @Override
            protected RegistryReply httpGet(String url, String bearer) {
                // 1215752191 = 官网写了个超 int 范围的值、反序列化被截断的实测结果（¥12,157,521.91）
                return reply(200, """
                        [{ "id": "neg", "name": "负价", "priceCents": -100 },
                         { "id": "huge", "name": "溢出", "priceCents": 1215752191 }]""");
            }
        };
        var list = svc.listMarket();
        assertEquals(0, list.get(0).getPriceCents(), "负数按未知");
        assertEquals(0, list.get(1).getPriceCents(), "超上限只可能是畸形值，不能当真价展示");
    }

    // ==== 修复：50MB 单文件下载上限原来是在 resp.bodyBytes() 把整份响应吃进内存之后才判的，
    // 恶意/异常大响应能在被拒绝之前先把堆占满。readCapped 必须边读边计数，超限立即掐断。

    @Test
    @DisplayName("修复：readCapped 边读边计数，超过 50MB 立即掐断，不必先把整份响应吃进内存")
    void readCappedAbortsWithoutMaterializingOversizedResponse() {
        // 永不返回 -1、也不预先分配任何内存的 InputStream：只有真正「边读边判」的实现
        // 才能在有限时间内收敛——先读完整份再判长度的实现会一直读到 OOM/超时都不返回。
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                return 'x';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                java.util.Arrays.fill(b, off, off + len, (byte) 'x');
                return len;
            }
        };
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> PluginMarketService.readCapped(endless));
            assertTrue(e.getMessage().contains("50 MB"), e.getMessage());
        });
    }

    @Test
    @DisplayName("readCapped 对未超限的正常响应原样返回全部字节")
    void readCappedReturnsFullDataWhenUnderLimit() throws Exception {
        byte[] small = "hello world".getBytes(StandardCharsets.UTF_8);
        byte[] result = PluginMarketService.readCapped(new ByteArrayInputStream(small));
        assertArrayEquals(small, result);
    }
}
