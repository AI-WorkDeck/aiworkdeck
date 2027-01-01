// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.site;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @TempDir
    Path home;

    @Test
    void startsWithEveryAddressOnThisComputer() {
        for (String profile : new String[]{"desktop", "cloud", "case"}) assertDoesNotThrow(() -> start(profile, all()));
    }

    @Test
    void everyAddressThatIsLeftOutStopsTheStartAndIsNamed() {
        ADDRESSES.forEach((variable, name) -> {
            Map<String, String> set = all();
            set.remove(variable);
            String message = refused(set);
            assertTrue(message.contains("漏了没设：" + name + "（" + variable + "）。"), message);
            assertFalse(message.contains("指到了外面"), message);
        });
    }

    @Test
    void everyAddressOutsideStopsTheStartAndIsNamed() {
        ADDRESSES.forEach((variable, name) -> {
            for (String outside : new String[]{"https://www.aiworkdeck.com/x", "https://127.0.0.1.example.test"}) {
                Map<String, String> set = all();
                set.put(variable, outside);
                String message = refused(set);
                assertTrue(message.contains("指到了外面：" + name + "（" + variable + "）。"), message);
            }
        });
    }

    @Test
    void nothingSetNamesAll() {
        String message = refused(new HashMap<>());
        ADDRESSES.forEach((variable, name) -> assertTrue(message.contains(name + "（" + variable + "）"), message));
    }

    @Test
    void aServiceThatIsSwitchedOffOrSetToNothingNeedsNoAddress() {
        Map<String, String> set = all();
        set.remove("MOBILE_RELAY_BASE_URL");
        set.put("MOBILE_RELAY_ENABLED", "false");
        set.remove("FEEDBACK_UPLOAD_URL");
        set.put("FEEDBACK_UPLOAD_ENABLED", "false");
        set.put("AI_PLUGINS_REGISTRY_URL", "");
        set.put("AI_PACKS_BASE_URLS", "");
        assertDoesNotThrow(() -> start("desktop", set));
    }

    /** An installed app never has the switch, and starts whatever is set. */
    @Test
    void withoutTheSwitchNothingIsChecked() throws Exception {
        assertEquals("https://www.workdeck.ai", SiteProbe.start(home, "desktop", "intl", Map.of()).addresses().get("account"));
        SiteProbe.start(home, "desktop", "cn", Map.of("AI_ACCOUNT_BASE_URL", LOCAL));
    }

    private static Map<String, String> all() {
        Map<String, String> out = new HashMap<>();
        ADDRESSES.keySet().forEach(variable -> out.put(variable, LOCAL));
        return out;
    }

    private String refused(Map<String, String> set) {
        return assertThrows(IllegalStateException.class, () -> start("desktop", set)).getMessage();
    }

    private void start(String profile, Map<String, String> set) throws Exception {
        Map<String, String> variables = new HashMap<>(set);
        variables.put("AWD_TEST_LOCAL_ONLY", "true");
        SiteProbe.start(home, profile, "", variables);
    }
}
