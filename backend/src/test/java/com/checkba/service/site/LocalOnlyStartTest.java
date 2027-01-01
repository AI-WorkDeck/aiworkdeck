// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import com.checkba.brand.BrandConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With the switch of the tests on, a backend that could reach a server outside this computer does not start. */
class LocalOnlyStartTest {

    private static final String LOCAL = "http://127.0.0.1:9";

    /** Environment variable and the name in the message. */
    private static final Map<String, String> ADDRESSES = Map.of(
            "AI_ACCOUNT_BASE_URL", "官网账户", "MOBILE_RELAY_BASE_URL", "手机同步", "CLOUD_COLLAB_BASE_URL", "案件库",
            "FEEDBACK_UPLOAD_URL", "反馈上传", "TELEMETRY_INGEST_URL", "使用统计", "AI_PLUGINS_REGISTRY_URL", "插件目录",
            "AI_SKILLS_REGISTRY_URL", "技能目录", "AI_PACKS_BASE_URLS", "安装包目录", "AI_PACKS_REVOKED_URL", "安装包撤销名单");

    private static final String[] PROFILES = {"desktop", "cloud", "case"};

    @TempDir
    Path home;

    @Test
    void startsWithEveryAddressOnThisComputer() {
        for (String profile : PROFILES) assertDoesNotThrow(() -> start(profile, all()));
    }

    @Test
    void everyAddressThatIsLeftOutStopsTheStartAndIsNamed() {
        for (String profile : PROFILES) ADDRESSES.forEach((variable, name) -> {
            for (String nothing : new String[]{null, "", " "}) {
                Map<String, String> set = all();
                if (nothing == null) set.remove(variable);
                else set.put(variable, nothing);
                String message = refused(profile, set);
                assertTrue(message.contains("漏了没设：" + name + "（" + variable + "）。"), profile + " " + message);
                assertFalse(message.contains("指到了外面"), profile + " " + message);
            }
        });
    }

    @Test
    void everyAddressOutsideStopsTheStartAndIsNamed() {
        for (String profile : PROFILES) ADDRESSES.forEach((variable, name) -> {
            for (String outside : new String[]{"https://www.aiworkdeck.com/x", "https://127.0.0.1.example.test",
                    LOCAL + ",https://www.aiworkdeck.com/x", "https://www.aiworkdeck.com/x," + LOCAL}) {
                Map<String, String> set = all();
                set.put(variable, outside);
                String message = refused(profile, set);
                assertTrue(message.contains("指到了外面：" + name + "（" + variable + "）。"), profile + " " + message);
            }
        });
    }

    @Test
    void nothingSetNamesAll() {
        String message = refused("desktop", new HashMap<>());
        ADDRESSES.forEach((variable, name) -> assertTrue(message.contains(name + "（" + variable + "）"), message));
    }

    @Test
    void onlyTheFeedbackNeedsNoAddressWhileItIsSwitchedOff() {
        Map<String, String> set = all();
        set.remove("FEEDBACK_UPLOAD_URL");
        set.put("FEEDBACK_UPLOAD_ENABLED", "false");
        assertDoesNotThrow(() -> start("desktop", set));
        set.remove("MOBILE_RELAY_BASE_URL");
        set.put("MOBILE_RELAY_ENABLED", "false"); // its connection check still contacts the server
        String message = refused("desktop", set);
        assertTrue(message.contains("漏了没设：手机同步（MOBILE_RELAY_BASE_URL）。"), message);
    }

    /** The usual address of one site stands for "the list of the user's site", so the program would read the official list of the other site. */
    @Test
    void aListOfWithdrawnPacksThatBecomesAnOfficialOneStopsTheStart() {
        Map<String, String> set = all();
        set.remove("AI_ACCOUNT_BASE_URL");
        set.put("AI_ACCOUNT_SITES_CN_BASE_URL", LOCAL);
        set.put("AI_ACCOUNT_SITES_INTL_REGISTRY_BASE_URL", LOCAL + "/registry");
        set.put("AI_PACKS_REVOKED_URL", LOCAL + "/registry/packs/revoked");
        String message = refused("desktop", set);
        assertTrue(message.contains("指到了外面：安装包撤销名单（AI_PACKS_REVOKED_URL）。"), message);
        set.put("AI_ACCOUNT_SITES_CN_REGISTRY_BASE_URL", LOCAL + "/cn");
        assertDoesNotThrow(() -> start("desktop", set));
    }

    /** The app starts on one site and the user goes to the other; a refusal leaves everything as it was. */
    @Test
    void theOtherSiteIsCheckedBeforeASwitch() throws Exception {
        Map<String, String> set = all();
        set.remove("AI_ACCOUNT_BASE_URL");
        set.put("AI_ACCOUNT_SITES_CN_BASE_URL", LOCAL);
        SiteProbe app = start("desktop", set);
        Map<String, String> before = app.addresses();
        String message = assertThrows(IllegalStateException.class, () -> app.switchTo("intl")).getMessage();
        assertTrue(message.contains("没有切换站点") && message.contains("官网账户（AI_ACCOUNT_BASE_URL）"), message);
        assertEquals(before, app.addresses());
        assertEquals(before, app.restart().addresses());

        set.put("AI_ACCOUNT_SITES_INTL_BASE_URL", "http://localhost:9");
        SiteProbe both = start("desktop", set);
        assertTrue(both.switchTo("intl"));
        assertEquals("http://localhost:9", both.addresses().get("account"));
    }

    /** An installed app never has the switch, and starts whatever is set. */
    @Test
    void withoutTheSwitchNothingIsChecked() throws Exception {
        assertEquals("https://www.workdeck.ai", SiteProbe.start(home, "desktop", "intl", Map.of()).addresses().get("account"));
        SiteProbe.start(home, "desktop", "cn", Map.of("AI_ACCOUNT_BASE_URL", LOCAL));
    }

    /** Every backend reads the list of withdrawn plugins by itself as it starts, so a test that sets no address must not get the real one. */
    @Test
    void aTestReadsTheWithdrawnPluginsFromThisComputerOnly() throws Exception {
        Map<String, String> test = Map.of("AWD_TEST_LOCAL_ONLY", "true", "AWD_TEST_LOCAL_ADDRESSES", "true");
        for (String profile : PROFILES) {
            for (String site : new String[]{"cn", "intl"}) {
                assertEquals(List.of(LOCAL + "/revoked"), SiteProbe.start(home, profile, site, test).readsOfTheWithdrawnPlugins(), profile + " " + site);
            }
        }
    }

    @Test
    void anInstalledAppReadsTheWithdrawnPluginsOfItsSite() throws Exception {
        assertEquals(List.of(), SiteProbe.start(home, "desktop", "", Map.of()).readsOfTheWithdrawnPlugins());
        for (String site : new String[]{"cn", "intl"}) {
            SiteProbe app = SiteProbe.start(home, "desktop", site, Map.of());
            assertEquals(List.of(BrandConfig.get().host(site, "registry") + "/plugins/revoked"), app.readsOfTheWithdrawnPlugins());
        }
    }

    private static Map<String, String> all() {
        Map<String, String> out = new HashMap<>();
        out.put("FEEDBACK_UPLOAD_ENABLED", "true"); // off on a server unless set
        ADDRESSES.keySet().forEach(variable -> out.put(variable, LOCAL));
        return out;
    }

    private String refused(String profile, Map<String, String> set) {
        return assertThrows(IllegalStateException.class, () -> start(profile, set)).getMessage();
    }

    private SiteProbe start(String profile, Map<String, String> set) throws Exception {
        Map<String, String> variables = new HashMap<>(set);
        variables.put("AWD_TEST_LOCAL_ONLY", "true");
        return SiteProbe.start(home, profile, "", variables);
    }

    /** On a Mac the proxy of the system is in the JVM from its first moment; here it is set by hand, as on any system. */
    @Test
    void noProxyFromTheStartOn() throws Exception {
        withAProxy(() -> {
            assertEquals(Proxy.Type.HTTP, route("https://www.aiworkdeck.com").type());
            start("desktop", all());
            for (String name : PROXY) assertNull(System.getProperty(name), name);
            for (String url : new String[]{"http://example.com", "https://www.aiworkdeck.com", "socket://example.com:443"}) assertEquals(Proxy.NO_PROXY, route(url), url);
        });
    }

    /** What the program does by itself on Windows: the selector follows the system, whatever the properties are. */
    @Test
    void noProxyOfWindowsEither() throws Exception {
        withAProxy(() -> {
            System.setProperty("java.net.useSystemProxies", "true");
            ProxySelector.setDefault(ProxySelector.of(new InetSocketAddress("127.0.0.1", 1)));
            start("desktop", all());
            assertEquals(Proxy.NO_PROXY, route("https://www.aiworkdeck.com"));
        });
    }

    /** Not even while the start is refused. */
    @Test
    void noProxyWhenTheStartIsRefused() throws Exception {
        withAProxy(() -> {
            refused("desktop", new HashMap<>());
            assertEquals(Proxy.NO_PROXY, route("https://www.aiworkdeck.com"));
        });
    }

    @Test
    void anInstalledAppKeepsTheProxyOfTheSystem() throws Exception {
        withAProxy(() -> {
            SiteProbe.start(home, "desktop", "intl", Map.of());
            for (String name : PROXY) assertEquals(name.endsWith("Host") ? "127.0.0.1" : "1", System.getProperty(name), name);
            assertEquals(Proxy.Type.HTTP, route("https://www.workdeck.ai").type());
        });
    }

    private static final String[] PROXY = {"http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort", "socksProxyHost", "socksProxyPort"};

    private static Proxy route(String url) {
        return ProxySelector.getDefault().select(URI.create(url)).get(0);
    }

    private static void withAProxy(Executable body) throws Exception {
        Map<String, String> before = new HashMap<>();
        for (String name : PROXY) before.put(name, System.getProperty(name));
        before.put("java.net.useSystemProxies", System.getProperty("java.net.useSystemProxies"));
        ProxySelector selector = ProxySelector.getDefault();
        try {
            for (String name : PROXY) System.setProperty(name, name.endsWith("Host") ? "127.0.0.1" : "1");
            body.execute();
        } catch (Exception | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new AssertionError(e);
        } finally {
            ProxySelector.setDefault(selector);
            before.forEach((name, value) -> {
                if (value == null) System.clearProperty(name);
                else System.setProperty(name, value);
            });
        }
    }
}
