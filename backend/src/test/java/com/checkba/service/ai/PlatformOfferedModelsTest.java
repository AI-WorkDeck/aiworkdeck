// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.account.AccountTransport;
import com.checkba.service.site.SiteProfileService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

class PlatformOfferedModelsTest {

    private static final String LIST = "{\"models\":[{\"id\":\"a/one\"},{\"id\":\"g/two\",\"note\":\"safety_retention\"}]}";

    @TempDir Path state;
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private volatile AccountTransport.Reply reply = new AccountTransport.Reply(200, LIST);
    private long now = 1_000_000;

    private PlatformOfferedModels create(String site) {
        PlatformOfferedModels m = new PlatformOfferedModels((method, url, key, body) -> {
            calls.add(method + " " + url + " " + key + " " + body);
            return reply;
        }, SiteProfileService.pinnedTo(site), state.toString());
        m.clock = () -> now;
        return m;
    }

    private static String note(PlatformOfferedModels m, String id) { return m.forCatalogue(List.of("g/two")).note(id); }

    @Test
    @DisplayName("按完整编号匹配，带提示键；请求不带密钥；五分钟内不重取")
    void readsTheListWithoutAKey() {
        PlatformOfferedModels m = create("https://www.workdeck.ai");
        assertFalse(m.lacks("x/other"), "no list yet: nothing is left out");
        assertEquals(List.of(), calls);
        m.refreshForMenu();
        m.refreshForMenu();
        assertEquals(List.of("GET https://www.workdeck.ai/api/ai/offered-models null null"), calls);
        assertFalse(m.lacks("a/one"));
        for (String id : List.of("x/other", "a/one:batch", "~a/one")) assertTrue(m.lacks(id), id);
        assertNull(note(m, "a/one"));
        assertNull(note(m, "x/other"));
        assertEquals("safety_retention", note(m, "g/two"));
        assertTrue(m.certainlyLacks("x/other"));
        now += 300_001;
        assertTrue(m.certainlyLacks("x/other"));
        assertEquals(2, calls.size());
    }

    @Test
    @DisplayName("取不到、空清单、坏数据：继续用上一次成功的，重启后也是；旧清单不算确定；换站不算数")
    void keepsTheLastList() {
        create("https://www.workdeck.ai").refreshForMenu();
        for (AccountTransport.Reply bad : List.of(new AccountTransport.Reply(AccountTransport.Reply.NETWORK_FAILURE, null),
                new AccountTransport.Reply(503, "{}"), new AccountTransport.Reply(200, "{\"models\":[]}"), new AccountTransport.Reply(200, "<html>"))) {
            reply = bad;
            PlatformOfferedModels restarted = create("https://www.workdeck.ai");
            assertTrue(restarted.lacks("x/other"));
            assertFalse(restarted.certainlyLacks("x/other"));
            assertTrue(restarted.lacks("x/other"));
            assertFalse(restarted.lacks("a/one"));
            assertEquals("safety_retention", note(restarted, "g/two"));
        }
        PlatformOfferedModels elsewhere = create("https://other.example");
        elsewhere.refreshForMenu();
        assertFalse(elsewhere.lacks("x/other"));
        assertNull(elsewhere.forCatalogue(List.of("g/two")));
    }

    @Test
    @DisplayName("从没取到过：什么都不拿掉，一分钟后才再试；存下的文件坏了也照样启动")
    void withoutAnyListNothingIsLeftOut() throws Exception {
        Files.writeString(state.resolve(PlatformOfferedModels.FILE), "broken");
        reply = new AccountTransport.Reply(404, "{}");
        PlatformOfferedModels m = create("https://www.workdeck.ai");
        m.refreshForMenu();
        m.refreshForMenu();
        assertFalse(m.lacks("x/other"));
        assertEquals(1, calls.size());
        now += 60_001;
        reply = new AccountTransport.Reply(200, LIST);
        m.refreshForMenu();
        assertTrue(m.lacks("x/other"));
    }

    @Test
    @DisplayName("有旧名单时取不到：一分钟内不再请求，期间照用旧名单")
    void aFailedReadIsNotRepeatedForAMinute() {
        create("https://www.workdeck.ai").refreshForMenu();
        reply = new AccountTransport.Reply(503, "{}");
        PlatformOfferedModels m = create("https://www.workdeck.ai");
        calls.clear();
        for (int i = 0; i < 20; i++) {
            assertFalse(m.certainlyLacks("x/other"));
            m.refreshForMenu();
            m.refreshSoon();
            now += 2_900;
        }
        assertEquals(1, calls.size());
        assertTrue(m.lacks("x/other"));
        now += 2_001;
        assertFalse(m.certainlyLacks("x/other"));
        assertEquals(2, calls.size());
    }

    @Test
    @DisplayName("官网不回话：对话不等，菜单只在没有清单时等到上限")
    void aSilentWebsiteHoldsNothingUp() {
        CountDownLatch never = new CountDownLatch(1);
        PlatformOfferedModels m = new PlatformOfferedModels((method, url, key, body) -> {
            calls.add(url);
            try { never.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return new AccountTransport.Reply(AccountTransport.Reply.NETWORK_FAILURE, null);
        }, SiteProfileService.pinnedTo("https://www.workdeck.ai"), state.toString());
        m.waitMs = 50;
        m.readLimitMs = 500;
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
            for (int i = 0; i < 100; i++) m.refreshSoon();
            m.refreshForMenu();
        });
        assertEquals(1, calls.size());
        assertFalse(m.lacks("x/other"));
    }
}
