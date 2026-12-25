// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.site.SiteProfileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 桌面端把同意与撤回送去官网留痕（dev-board#2650）：不丢、不重、不记到别人名下、不说成是刚同意的。 */
class CrossBorderConsentRecordSenderTest {

    private final Map<String, String> stored = new java.util.concurrent.ConcurrentHashMap<>();
    private final List<Map<String, Object>> sent = new ArrayList<>();
    private final List<String> sentTo = new ArrayList<>();
    private AccountService account;
    private SiteProfileService site;
    private SystemSettingService settings;
    private CrossBorderConsentService consent;
    private String connected = "acct-a";
    private int status = 200;

    @BeforeEach
    void setUp() {
        settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> stored.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> { stored.putAll(i.getArgument(0)); return null; }).when(settings).setMany(anyMap());
        doAnswer(i -> { stored.put(i.getArgument(0), i.getArgument(1)); return null; }).when(settings).set(anyString(), any());
        doAnswer(i -> { stored.remove(i.<String>getArgument(0)); return null; }).when(settings).remove(anyString());
        when(settings.getByPrefix(anyString())).thenAnswer(i -> {
            Map<String, String> found = new HashMap<>();
            stored.forEach((k, v) -> { if (k.startsWith(i.getArgument(0))) found.put(k, v); });
            return found;
        });
        when(settings.getMany(anyMap())).thenAnswer(i -> {
            Map<String, String> found = new HashMap<>(i.<Map<String, String>>getArgument(0));
            found.replaceAll((k, v) -> stored.getOrDefault(k, v));
            return found;
        });
        account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenAnswer(i -> connected);
        when(account.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot("https://site.test", connected == null ? null : "key-" + connected, "f", 1));
        when(account.isCurrentConnection(any())).thenReturn(true);
        when(account.sendConsentRecord(any(), anyMap())).thenAnswer(i -> {
            sent.add(new LinkedHashMap<>(i.<Map<String, Object>>getArgument(1)));
            sentTo.add(i.<AccountService.ConnectionSnapshot>getArgument(0).key());
            return status;
        });
        site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        consent = new CrossBorderConsentService(settings, account, site);
        consent.setLocalMode(true);
    }

    /** 每次都新建：等于重启过，不受停顿影响。 */
    private void send() {
        new CrossBorderConsentRecordSender(consent, account, settings, true).send();
    }

    /** 登录弹层、设置页「粘 Key」：走保存设置那条路。 */
    private void tickAtSignIn() {
        Map<String, String> updates = new LinkedHashMap<>();
        updates.put(CrossBorderConsentService.KEY_AT, Instant.now().toString());
        updates.put(CrossBorderConsentService.KEY_VERSION, CrossBorderConsentService.NOTICE_VERSION);
        consent.stampIdentity(updates);
        stored.putAll(updates);
    }

    private List<Object> answers() {
        return sent.stream().map(m -> (Object) (m.get("answer") + " " + m.get("kind"))).toList();
    }

    @Test
    @DisplayName("同意、撤回、再同意：各送一条，时间与本机一致，只有五项内容；送过的不再送")
    void everyAnswerIsSentOnce() {
        consent.record();
        String at = stored.get(CrossBorderConsentService.KEY_AT);
        send();
        assertEquals(Set.of("id", "answer", "answeredAt", "noticeVersion", "kind"), sent.get(0).keySet());
        assertEquals(at, sent.get(0).get("answeredAt"));
        assertTrue(at.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"), at);
        assertTrue(consent.hasConsent());
        consent.withdraw();
        consent.withdraw();
        assertFalse(consent.hasConsent());
        consent.record();
        send();
        send();
        assertEquals(List.of("yes live", "no live", "yes live"), answers());
        assertEquals(3, sent.stream().map(m -> m.get("id")).distinct().count());
        assertEquals(CrossBorderConsentService.NOTICE_VERSION, sent.get(1).get("noticeVersion"));
    }

    @Test
    @DisplayName("连着点得再快，同一毫秒里的几次回答也按点的先后送")
    void answersWithinOneMillisecondKeepTheirOrder() {
        for (int round = 0; round < 200; round++) {
            stored.clear();
            consent.record();
            consent.withdraw();
            consent.record();
            consent.withdraw();
            assertEquals(List.of("yes", "no", "yes", "no"), consent.outbox().values().stream().map(a -> a.answer()).toList());
        }
    }

    @Test
    @DisplayName("断网或官网出错：留在本机，之后重发同一条，时间不变，注明是重发；停一会儿再试")
    void keptAndSentAgainLater() {
        consent.record();
        CrossBorderConsentRecordSender sender = new CrossBorderConsentRecordSender(consent, account, settings, true);
        for (int failure : new int[]{-1, 500, 404, 401, 429}) {
            status = failure;
            int before = sent.size();
            send();
            assertEquals(before + 1, sent.size());
        }
        status = -1;
        sender.send();
        int tries = sent.size();
        sender.send();
        assertEquals(tries, sent.size(), "no second try right away");
        status = 200;
        send();
        Map<String, Object> first = sent.get(0), last = sent.get(sent.size() - 1);
        assertEquals("live", first.get("kind"));
        assertEquals("retry", last.get("kind"));
        for (String same : List.of("id", "answer", "answeredAt", "noticeVersion")) assertEquals(first.get(same), last.get(same));
        send();
        assertEquals(tries + 1, sent.size());
        assertTrue(consent.hasConsent(), "never depends on the website");
    }

    @Test
    @DisplayName("官网明确不收（内容不对、编号冲突）：不再重发，也不挡住后面的")
    void refusedForGood() {
        consent.record();
        consent.withdraw();
        status = 400;
        send();
        assertEquals(2, sent.size());
        send();
        assertEquals(2, sent.size());
    }

    @Test
    @DisplayName("升级前在本机同意过：补记一次，注明是补记，用当时的时间与版本；之后撤回照常另记")
    void earlierConsentIsAddedOnce() {
        stored.put(CrossBorderConsentService.KEY_AT, "2026-11-03T04:05:06.123456789Z");
        stored.put(CrossBorderConsentService.KEY_VERSION, "2026-10-29");
        stored.put(CrossBorderConsentService.KEY_ACCOUNT, "acct-a");
        stored.put(CrossBorderConsentService.KEY_SITE, "cn");
        status = 500;
        send();
        status = 200;
        send();
        send();
        assertEquals(List.of("yes backfill", "yes backfill"), answers());
        assertEquals("2026-11-03T04:05:06.123Z", sent.get(1).get("answeredAt"));
        assertEquals("2026-11-03T04:05:06.123456789Z", stored.get(CrossBorderConsentService.KEY_AT), "the local record stays as it is");
        consent.withdraw();
        send();
        assertEquals("no live", answers().get(2));
    }

    @Test
    @DisplayName("升级后还没补记就撤回或重新同意：先补记原来那次，不丢")
    void earlierConsentIsNotLostToAChange() {
        stored.put(CrossBorderConsentService.KEY_AT, "2026-11-03T04:05:06Z");
        stored.put(CrossBorderConsentService.KEY_VERSION, "2026-08-08");
        consent.withdraw();
        send();
        assertEquals(List.of("yes backfill", "no live"), answers());
        assertEquals(List.of("2026-08-08", "2026-08-08"), sent.stream().map(m -> m.get("noticeVersion")).toList());
    }

    @Test
    @DisplayName("老盘没有 accountId：先按 Key 指纹记，之后补到 accountId，照样送到；换了 Key 的别人不送")
    void theOwnerStaysTheSameWhenTheAccountIdArrivesLater() {
        stored.put(CrossBorderConsentService.KEY_AT, "2026-11-03T04:05:06Z");
        stored.put(CrossBorderConsentService.KEY_VERSION, "2026-10-29");
        connected = null;
        when(account.accountFingerprintOrNull()).thenReturn("f1");
        consent.queueEarlier();
        assertEquals("fp:f1", consent.outbox().values().iterator().next().account());
        connected = "acct-b";
        when(account.accountFingerprintOrNull()).thenReturn("f2");
        send();
        assertTrue(sent.isEmpty());
        connected = "acct-a";
        when(account.accountFingerprintOrNull()).thenReturn("f1");
        send();
        assertEquals(List.of("yes backfill"), answers());
    }

    @Test
    @DisplayName("升级前的同意属于另一个账户：等那个账户再连上才补记，期间别人同意也不会把它盖掉")
    void earlierConsentOfAnotherAccountWaitsForIt() {
        stored.put(CrossBorderConsentService.KEY_AT, "2026-11-03T04:05:06Z");
        stored.put(CrossBorderConsentService.KEY_VERSION, "2026-10-29");
        stored.put(CrossBorderConsentService.KEY_ACCOUNT, "acct-a");
        stored.put(CrossBorderConsentService.KEY_SITE, "cn");
        connected = "acct-b";
        consent.record();
        send();
        assertEquals(List.of("yes live"), answers());
        connected = "acct-a";
        send();
        assertEquals(List.of("yes live", "yes backfill"), answers());
        assertEquals(List.of("key-acct-b", "key-acct-a"), sentTo);
    }

    @Test
    @DisplayName("送出任务与撤回同时跑：升级前的同意只补一条")
    void earlierConsentIsAddedOnceEvenAtTheSameMoment() throws Exception {
        for (int round = 0; round < 50; round++) {
            stored.clear();
            stored.put(CrossBorderConsentService.KEY_AT, "2026-11-03T04:05:06Z");
            stored.put(CrossBorderConsentService.KEY_VERSION, "2026-10-29");
            var start = new java.util.concurrent.CyclicBarrier(2);
            var other = new Thread(() -> { try { start.await(); consent.queueEarlier(); } catch (Exception e) { throw new IllegalStateException(e); } });
            other.start();
            start.await();
            consent.withdraw();
            other.join();
            assertEquals(1, consent.outbox().values().stream().filter(a -> a.kind().equals("backfill")).count());
            assertEquals(2, consent.outbox().size());
        }
    }

    @Test
    @DisplayName("官网不认这把 Key：不拿它反复试，重新登录后再送")
    void aRefusedKeyIsNotTriedAgain() {
        consent.record();
        CrossBorderConsentRecordSender sender = new CrossBorderConsentRecordSender(consent, account, settings, true);
        status = 401;
        sender.send();
        ReflectionTestUtils.setField(sender, "notBefore", Instant.MIN);
        sender.send();
        assertEquals(1, sent.size());
        when(account.connectionSnapshot()).thenReturn(new AccountService.ConnectionSnapshot("https://site.test", "new-key", "f", 2));
        status = 200;
        sender.send();
        assertEquals(List.of("yes live", "yes retry"), answers());
    }

    @Test
    @DisplayName("登录弹层里勾的：连上谁就是谁的，换成 B 时不会记到 A 名下")
    void tickAtSignInBelongsToTheAccountThatConnects() {
        tickAtSignIn();
        send();
        assertTrue(sent.isEmpty(), "waits for the account");
        connected = "acct-b";
        consent.bindPendingToCurrentAccount();
        send();
        assertEquals(List.of("yes live"), answers());
        assertEquals(List.of("key-acct-b"), sentTo);
    }

    @Test
    @DisplayName("没连账户就勾了、一直没连上：不算任何人的，到时丢掉")
    void tickWithoutAnAccountIsDropped() {
        connected = null;
        tickAtSignIn();
        stored.replaceAll((k, v) -> k.startsWith(CrossBorderConsentService.KEY_OUTBOX) ? v.replaceAll("\"answeredAt\":\"[^\"]+\"", "\"answeredAt\":\"2026-12-01T00:00:00.000Z\"") : v);
        send();
        assertEquals(1, consent.outbox().size(), "nothing happens while signed out");
        connected = "acct-b";
        send();
        assertTrue(sent.isEmpty());
        assertTrue(consent.outbox().isEmpty());
    }

    @Test
    @DisplayName("换了账户或站点：不送给别人，等原来那个再连上；对话里点的同意不跟着换人走")
    void neverSentToAnotherAccountOrSite() {
        consent.record();
        connected = "acct-b";
        consent.bindPendingToCurrentAccount();
        assertFalse(consent.hasConsent());
        send();
        assertTrue(sent.isEmpty());
        connected = "acct-a";
        when(site.currentSite()).thenReturn("intl");
        send();
        assertTrue(sent.isEmpty());
        when(site.currentSite()).thenReturn("cn");
        send();
        assertEquals(List.of("key-acct-a"), sentTo);
    }

    @Test
    @DisplayName("国际站、服务器：不留也不送")
    void onlyTheChinaDesktopKeepsRecords() {
        when(site.currentSite()).thenReturn("intl");
        consent.record();
        consent.withdraw();
        when(site.currentSite()).thenReturn("cn");
        consent.setLocalMode(false);
        consent.record();
        assertTrue(consent.outbox().isEmpty());
        assertNull(stored.get(CrossBorderConsentService.KEY_EARLIER_DONE));
        new CrossBorderConsentRecordSender(consent, account, settings, false).send();
        assertTrue(sent.isEmpty());
        ReflectionTestUtils.invokeMethod(consent, "queueEarlier");
        assertTrue(consent.outbox().isEmpty());
    }
}
