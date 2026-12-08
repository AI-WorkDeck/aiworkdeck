// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 平台通道付费准入：未登录、无余额或无法确认余额时，不得发起外部支出。
 */
class PlatformCreditsGateTest {

    private AccountService accountService;
    private PlatformAiChannel channel;
    private PlatformCreditsGate gate;

    @BeforeEach
    void setUp() {
        accountService = mock(AccountService.class);
        channel = mock(PlatformAiChannel.class);
        when(channel.usesMachineKey(any())).thenReturn(true);
        when(accountService.accountFingerprintOrNull()).thenReturn("acct-a");
        gate = new PlatformCreditsGate(accountService, channel);
    }

    private void websiteReports(Object creditsCents) {
        Map<String, Object> quota = new HashMap<>();
        quota.put("creditsCents", creditsCents);
        when(accountService.fetchAiUsage()).thenReturn(quota);
    }

    @Test
    @DisplayName("余额为 0：拦住，且第一条消息就拦得住（首次判定不能是异步的）")
    void zeroCreditsBlocksFirstCall() {
        websiteReports(0);

        AccountException e = assertThrows(AccountException.class, () -> gate.ensureCredits(1L));

        assertEquals(AccountException.Kind.CONFLICT, e.getKind());
        assertEquals("no_credits", e.getReason());
        verify(accountService, times(1)).fetchAiUsage();
    }

    @Test
    @DisplayName("有余额：放行，且 60 秒内不再打官网（不给每条消息加一次往返）")
    void positiveCreditsPassAndAreCached() {
        websiteReports(1234);

        assertDoesNotThrow(() -> gate.ensureCredits(1L));
        assertDoesNotThrow(() -> gate.ensureCredits(1L));
        assertDoesNotThrow(() -> gate.ensureCredits(1L));

        verify(accountService, times(1)).fetchAiUsage();
    }

    @Test
    @DisplayName("官网不可达：阻止付费调用，保留网络错误")
    void unreachableWebsiteBlocks() {
        when(accountService.fetchAiUsage())
                .thenThrow(new AccountException(AccountException.Kind.NETWORK, "无法连接服务器"));

        assertThrows(AccountException.class, () -> gate.ensureCredits(1L));
    }

    @Test
    @DisplayName("缺余额字段：阻止付费调用，不误提示充值")
    void missingFieldBlocks() {
        websiteReports(null);

        assertThrows(AccountException.class, () -> gate.ensureCredits(1L));
    }

    @Test
    @DisplayName("零余额后查询失败也不能允许付费调用")
    void outageNeverPermitsSpending() {
        websiteReports(0);
        assertThrows(AccountException.class, () -> gate.ensureCredits(1L));

        gate.reset();
        when(accountService.fetchAiUsage())
                .thenThrow(new AccountException(AccountException.Kind.NETWORK, "无法连接服务器"));

        assertThrows(AccountException.class, () -> gate.ensureCredits(1L));
    }

    @Test
    @DisplayName("per-user 路径不归这道闸管：额度在官网签发 key 时已按人闸住，这里查也查不到")
    void perUserPathIsNotGatedHere() {
        when(channel.usesMachineKey(any())).thenReturn(false);
        websiteReports(0);

        assertDoesNotThrow(() -> gate.ensureCredits(1L));
        verify(accountService, never()).fetchAiUsage();
    }

    @Test
    @DisplayName("未连接账户先要求登录，不查询余额")
    void disconnectedAccountRequiresLogin() {
        when(accountService.accountFingerprintOrNull()).thenReturn(null);
        websiteReports(0);

        assertThrows(AccountException.class, () -> gate.ensureCredits(1L));
        verify(accountService, never()).fetchAiUsage();
    }

    @Test
    @DisplayName("换账号：上一个账户的判定结果立刻作废，按新账户重新查")
    void switchingAccountsRechecks() {
        websiteReports(9999);
        assertDoesNotThrow(() -> gate.ensureCredits(1L));

        when(accountService.accountFingerprintOrNull()).thenReturn("acct-b");
        websiteReports(0);

        assertThrows(AccountException.class, () -> gate.ensureCredits(1L));
        verify(accountService, times(2)).fetchAiUsage();
    }

    @Test
    void topUpIsEffectiveOnNextAttempt() {
        websiteReports(0);
        assertThrows(AccountException.class, () -> gate.ensureCredits(1L));
        websiteReports(100);
        assertDoesNotThrow(() -> gate.ensureCredits(1L));
        verify(accountService, times(2)).fetchAiUsage();
    }

    /**
     * Reversed by the lead's N1 decision (rc-0.94.0, "sends must not gate on ai-usage"): an expired
     * positive balance used to block until a synchronous re-check. Now the send goes, the re-check
     * runs in the background, and a zero it finds blocks the next send.
     */
    @Test
    void expiredPositiveBalanceSpendsWhileRefreshingInBackground() {
        websiteReports(100);
        PlatformCreditsGate g = clockedGate();
        g.ensureCredits(1L);
        now += 2 * 60_000L;
        websiteReports(0);
        assertDoesNotThrow(() -> g.ensureCredits(1L));
        background.get(0).run();
        assertThrows(AccountException.class, () -> g.ensureCredits(1L));
    }

    @Test
    @DisplayName("文案红线：不得含「登录」「未授权」「请先」，否则前端判成掉线清会话")
    void messageIsNotMistakenForLogout() {
        websiteReports(0);

        AccountException e = assertThrows(AccountException.class, () -> gate.ensureCredits(1L));

        assertFalse(e.getMessage().contains("登录"));
        assertFalse(e.getMessage().contains("未授权"));
        assertFalse(e.getMessage().contains("请先"));
    }

    // ---- QA N1 (rc-0.94.0): ~4 in 10 sends failed because each send after a minute re-checked the
    // balance synchronously against a sometimes-slow website. ----

    private long now = 1_000_000L;
    private final java.util.List<Runnable> background = new java.util.ArrayList<>();

    private PlatformCreditsGate clockedGate() {
        return new PlatformCreditsGate(accountService, channel, () -> now, background::add);
    }

    @Test
    @DisplayName("N1: a recently confirmed balance lets the send go at once; the re-check runs in the background")
    void staleButRecentBalanceDoesNotBlockTheSend() {
        websiteReports(1234);
        PlatformCreditsGate g = clockedGate();
        g.ensureCredits(1L);
        verify(accountService, times(1)).fetchAiUsage();

        now += 5 * 60_000L; // five minutes later: website now hangs
        when(accountService.fetchAiUsage()).thenThrow(new AccountException(AccountException.Kind.NETWORK, "timeout"));
        assertDoesNotThrow(() -> g.ensureCredits(1L));
        verify(accountService, times(1)).fetchAiUsage(); // nothing on the send path
        assertEquals(1, background.size());

        assertDoesNotThrow(() -> g.ensureCredits(1L)); // a refresh is already in flight: no second one
        assertEquals(1, background.size());
        background.get(0).run(); // fails quietly, keeps the confirmed balance
        assertDoesNotThrow(() -> g.ensureCredits(1L));
    }

    @Test
    @DisplayName("N1: the background re-check that finds zero blocks the next send")
    void backgroundRefreshFindingZeroBlocksNextSend() {
        websiteReports(1234);
        PlatformCreditsGate g = clockedGate();
        g.ensureCredits(1L);
        now += 2 * 60_000L;
        g.ensureCredits(1L);
        websiteReports(0);
        background.get(0).run();

        AccountException e = assertThrows(AccountException.class, () -> g.ensureCredits(1L));
        assertEquals("no_credits", e.getReason());
    }

    @Test
    @DisplayName("N1: even hours later a confirmed balance does not put the website on the send path")
    void hoursLaterTheSendStillDoesNotWait() {
        websiteReports(1234);
        PlatformCreditsGate g = clockedGate();
        g.ensureCredits(1L);
        now += 6 * 60 * 60_000L;
        when(accountService.fetchAiUsage()).thenThrow(new AccountException(AccountException.Kind.NETWORK, "timeout"));

        assertDoesNotThrow(() -> g.ensureCredits(1L));
        verify(accountService, times(1)).fetchAiUsage();
        assertEquals(1, background.size());
    }

    @Test
    @DisplayName("N1: a zero balance is re-checked before spending (top-up works at once), with one retry")
    void zeroBalanceIsRecheckedSynchronouslyWithOneRetry() {
        websiteReports(0);
        PlatformCreditsGate g = clockedGate();
        assertThrows(AccountException.class, () -> g.ensureCredits(1L));
        Map<String, Object> ok = new HashMap<>();
        ok.put("creditsCents", 500);
        when(accountService.fetchAiUsage())
                .thenThrow(new AccountException(AccountException.Kind.NETWORK, "timeout"))
                .thenReturn(ok);

        assertDoesNotThrow(() -> g.ensureCredits(1L));
        verify(accountService, times(3)).fetchAiUsage();
        assertTrue(background.isEmpty());
    }

    @Test
    @DisplayName("N1: the first send retries once on a network failure, and two failures still block")
    void firstSendRetriesOnceThenBlocks() {
        Map<String, Object> ok = new HashMap<>();
        ok.put("creditsCents", 500);
        when(accountService.fetchAiUsage())
                .thenThrow(new AccountException(AccountException.Kind.NETWORK, "timeout"))
                .thenReturn(ok);
        assertDoesNotThrow(() -> clockedGate().ensureCredits(1L));

        reset(accountService);
        when(accountService.accountFingerprintOrNull()).thenReturn("acct-a");
        when(accountService.fetchAiUsage()).thenThrow(new AccountException(AccountException.Kind.NETWORK, "timeout"));
        assertThrows(AccountException.class, () -> clockedGate().ensureCredits(1L));
        verify(accountService, times(2)).fetchAiUsage();
    }

    @Test
    @DisplayName("N1: a background result for a previous account is discarded")
    void backgroundRefreshForPreviousAccountIsDiscarded() {
        websiteReports(1234);
        PlatformCreditsGate g = clockedGate();
        g.ensureCredits(1L);
        now += 2 * 60_000L;
        g.ensureCredits(1L);
        when(accountService.accountFingerprintOrNull()).thenReturn("acct-b");
        websiteReports(0);
        background.get(0).run(); // must not record acct-b's balance as acct-a's or vice versa
        websiteReports(777);
        assertDoesNotThrow(() -> g.ensureCredits(1L)); // acct-b is checked fresh
        verify(accountService, times(3)).fetchAiUsage();
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path stateDir;

    private PlatformCreditsGate persistedGate() {
        return new PlatformCreditsGate(accountService, channel, () -> now, background::add,
                stateDir.resolve("platform-credits.json"));
    }

    @Test
    @DisplayName("N1 follow-up: after an app restart the first send uses the saved balance and checks in the background")
    void firstSendAfterRestartUsesSavedBalance() {
        websiteReports(1234);
        persistedGate().ensureCredits(1L); // previous app run confirms a balance
        verify(accountService, times(1)).fetchAiUsage();

        now += 3 * 60 * 60_000L; // restart hours later; website hangs
        when(accountService.fetchAiUsage()).thenThrow(new AccountException(AccountException.Kind.NETWORK, "timeout"));
        PlatformCreditsGate restarted = persistedGate();
        assertDoesNotThrow(() -> restarted.ensureCredits(1L));
        verify(accountService, times(1)).fetchAiUsage();
        assertEquals(1, background.size());
    }

    @Test
    @DisplayName("N1 follow-up: a saved balance of another account or a saved zero is not trusted")
    void savedBalanceOfAnotherAccountOrZeroIsNotTrusted() {
        websiteReports(1234);
        persistedGate().ensureCredits(1L);
        when(accountService.accountFingerprintOrNull()).thenReturn("acct-b");
        websiteReports(0);
        assertThrows(AccountException.class, () -> persistedGate().ensureCredits(1L)); // acct-b checked, zero saved
        assertThrows(AccountException.class, () -> persistedGate().ensureCredits(1L)); // saved zero → checked again
        verify(accountService, times(3)).fetchAiUsage();
    }

    @Test
    @DisplayName("N1 follow-up: an unreadable saved file is ignored (checked as unknown)")
    void unreadableSavedFileIsIgnored() throws Exception {
        java.nio.file.Files.writeString(stateDir.resolve("platform-credits.json"), "{not json");
        websiteReports(1234);
        assertDoesNotThrow(() -> persistedGate().ensureCredits(1L));
        verify(accountService, times(1)).fetchAiUsage();
    }
}
