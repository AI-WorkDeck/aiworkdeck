// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.DeviceToken;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.DeviceTokenRepository;
import com.checkba.repository.MobileCalendarDeliveryRepository;
import com.checkba.repository.MobileCalendarPushDeviceRepository;
import com.checkba.repository.PlatformAiKeyRepository;
import com.checkba.repository.SystemSettingRepository;
import com.checkba.repository.UserSessionRepository;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.UserService;
import com.checkba.service.ai.PlatformAiKeyService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.AccountKeyRef;
import com.checkba.service.mobile.MobileBillingClient.MobileBillingException;
import com.checkba.service.mobile.MobileBillingClient.SignInChange;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import com.checkba.service.mobile.MobileBillingKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 纯单测（不启 Spring 上下文）：验证云端/案件服务 {@link DeviceTokenService#resolve} 在认证时
 * 按需经 {@link SignInChangeService} 核对官网撤销状态，覆盖有指纹新令牌、无指纹老令牌、
 * 软撤销保全、不更新 lastUsedAt、新鲜度窗口缓存、并发合并与官网不可达 fail-open。
 */
class DeviceTokenRevocationResolveTest {

    private static final long OWNER = 7L;
    private static final long OTHER = 8L;

    private final Map<String, DeviceToken> tokensByHash = new ConcurrentHashMap<>();
    private final Map<String, AccountBinding> bindingsByExternal = new ConcurrentHashMap<>();
    private final Map<String, String> settingsMap = new ConcurrentHashMap<>();
    private final AtomicLong tokenSeq = new AtomicLong(1);
    private final AtomicLong bindingSeq = new AtomicLong(1);
    private final List<SignInChange> changes = new ArrayList<>();
    private final AtomicInteger websiteCalls = new AtomicInteger(0);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2027-01-02T10:00:00Z"));
    private volatile MobileBillingKind failKind = null;
    private volatile Runnable onWebsiteCall = () -> { };

    private DeviceTokenRepository tokenRepository;
    private DeviceTokenService tokens;
    private AwdkLoginService login;
    private SignInChangeService syncService;

    @BeforeEach
    void setUp() {
        AuthController.registerLocalIdentityService(new LocalIdentityService(null, null, null, null, false));
        tokensByHash.clear();
        bindingsByExternal.clear();
        settingsMap.clear();
        changes.clear();
        websiteCalls.set(0);
        failKind = null;
        onWebsiteCall = () -> { };
        now.set(Instant.parse("2027-01-02T10:00:00Z"));

        tokenRepository = mock(DeviceTokenRepository.class);
        when(tokenRepository.save(any(DeviceToken.class))).thenAnswer(inv -> {
            DeviceToken t = inv.getArgument(0);
            if (t.getId() == null) t.setId(tokenSeq.getAndIncrement());
            tokensByHash.put(t.getTokenHash(), t);
            return t;
        });
        when(tokenRepository.findByTokenHash(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(tokensByHash.get(inv.getArgument(0, String.class))));
        when(tokenRepository.findById(anyLong())).thenAnswer(inv -> {
            Long id = inv.getArgument(0, Long.class);
            return tokensByHash.values().stream().filter(t -> id.equals(t.getId())).findFirst();
        });
        when(tokenRepository.findByUserIdOrderByCreatedAtDesc(anyLong())).thenAnswer(inv -> {
            Long userId = inv.getArgument(0, Long.class);
            return tokensByHash.values().stream()
                    .filter(t -> userId.equals(t.getUserId()))
                    .sorted(Comparator.comparing(DeviceToken::getCreatedAt).reversed())
                    .toList();
        });

        AccountBindingRepository bindings = mock(AccountBindingRepository.class);
        when(bindings.findByExternalAccountId(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(bindingsByExternal.get(inv.getArgument(0, String.class))));
        when(bindings.findAll()).thenAnswer(inv -> new ArrayList<>(bindingsByExternal.values()));
        when(bindings.findByIdGreaterThan(anyLong())).thenAnswer(inv -> {
            long id = inv.getArgument(0, Long.class);
            return bindingsByExternal.values().stream().filter(b -> b.getId() > id).toList();
        });
        when(bindings.save(any(AccountBinding.class))).thenAnswer(inv -> {
            AccountBinding b = inv.getArgument(0);
            if (b.getId() == null) b.setId(bindingSeq.getAndIncrement());
            bindingsByExternal.put(b.getExternalAccountId(), b);
            return b;
        });
        bind("acc-owner", OWNER);
        bind("acc-other", OTHER);

        SystemSettingRepository settingRepo = mock(SystemSettingRepository.class);
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> settingsMap.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> {
            settingsMap.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(settings).set(anyString(), anyString());

        tokens = new DeviceTokenService(tokenRepository);

        UserService users = mock(UserService.class);
        when(users.getUserById(anyLong())).thenAnswer(inv -> {
            User u = new User();
            u.setId(inv.getArgument(0));
            return u;
        });
        when(users.refreshDisplayNameFromWebsite(any(), any())).thenAnswer(inv -> inv.getArgument(0));

        login = new AwdkLoginService(true, "https://www.aiworkdeck.com",
                (method, url, key, body) -> new AccountTransport.Reply(200, "{\"accountId\":\"acc-owner\"}"),
                bindings, users, tokens, mock(PlatformAiKeyService.class), new RelayClientSigner("", false));

        MobileBillingClient website = mock(MobileBillingClient.class);
        when(website.signInChanges(anyLong())).thenAnswer(inv -> {
            websiteCalls.incrementAndGet();
            onWebsiteCall.run();
            MobileBillingKind kind = failKind;
            if (kind != null) throw new MobileBillingException(kind, "unavailable");
            long after = inv.getArgument(0);
            long last = changes.stream().mapToLong(SignInChange::id).max().orElse(0);
            return new SignInChanges(changes.stream().filter(c -> c.id() > after).toList(), last);
        });

        PlatformTransactionManager tx = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }
            @Override public void commit(TransactionStatus status) { }
            @Override public void rollback(TransactionStatus status) { }
        };

        MobileCalendarPushDeviceRepository pushDevices = mock(MobileCalendarPushDeviceRepository.class);
        when(pushDevices.findByUserId(anyLong())).thenReturn(List.of());

        syncService = new SignInChangeService(
                website, settings, login, bindings, tokens,
                mock(UserSessionRepository.class), mock(PlatformAiKeyRepository.class),
                pushDevices, mock(MobileCalendarDeliveryRepository.class),
                mock(AccountDeletionService.class), tx);
        syncService.setClock(mutableClock());
    }

    @Test
    void activeSignOutRejectsOldDeviceTokenImmediatelyOnResolveWithoutTouchingLastUsedAt() {
        String signedOut = login.login("awdk_laptop", "MacBook").token();
        String otherDevice = login.login("awdk_phone", "iPhone").token();

        // 首次正常使用，写入一次 lastUsedAt
        assertNotNull(tokens.resolve(signedOut));
        DeviceToken row = tokenRow(signedOut);
        LocalDateTime lastUsedBeforeSignOut = row.getLastUsedAt();
        assertNotNull(lastUsedBeforeSignOut);

        // 模拟桌面端主动退出（官网 PR #431：revokeApiKeyByPlaintext 写入单键 sign_in_change）
        changes.add(new SignInChange(1, "acc-owner", false, now.get(), List.of(key("awdk_laptop", now.get()))));
        advanceSeconds(2); // 超过新鲜度窗口，不等待 15 秒定时 poll()

        assertNull(tokens.resolve(signedOut), "主动退出后旧设备令牌必须被立即拒认");
        assertNotNull(row.getRevokedAt(), "保全优先：撤销仅置位 revokedAt，不删行");
        assertEquals(lastUsedBeforeSignOut, row.getLastUsedAt(), "已撤销令牌绝不能再更新 lastUsedAt");
        verify(tokenRepository, never()).delete(any());
        assertTrue(tokens.listMine(OWNER).stream().noneMatch(t -> t.getId().equals(row.getId())),
                "有效设备列表不展示已撤销令牌");

        // 同账号另一台未退出设备不受影响
        assertNotNull(tokens.resolve(otherDevice), "未撤销令牌应正常通过");
    }

    @Test
    void automaticPasswordChangeRevocationRejectsOldTokensAndKeepsNewAndOtherUsers() {
        String oldDevice = login.login("awdk_old", "OldMac").token();
        String stranger = tokens.issue(OTHER, "OtherUser", "awdk_other").plaintext();
        assertNotNull(tokens.resolve(oldDevice));
        LocalDateTime beforeRevoke = tokenRow(oldDevice).getLastUsedAt();

        // 官网改密（自动撤销全账户旧 Key）
        changes.add(new SignInChange(1, "acc-owner", true, now.get(), List.of(key("awdk_old", now.get()))));
        String freshAfterChange = login.login("awdk_fresh", "NewMac").token();
        advanceSeconds(2);

        assertNull(tokens.resolve(oldDevice), "改密自动撤销后的旧令牌必须被拒认");
        assertEquals(beforeRevoke, tokenRow(oldDevice).getLastUsedAt(), "拒认后不更新 lastUsedAt");
        assertNotNull(tokenRow(oldDevice).getRevokedAt(), "保留撤销行备查");
        assertNotNull(tokens.resolve(freshAfterChange), "改密后新签发的令牌正常通过");
        assertNotNull(tokens.resolve(stranger), "其他用户的有效令牌不受误伤");
    }

    @Test
    void legacyFingerprintlessTokenIsRejectedOnSignOutAndPasswordChangeWithoutKickingOtherDevices() {
        Instant keyCreated = now.get().minusSeconds(86_400);
        // 无指纹老令牌（accountKeyHash == null）
        String matchingLegacy = legacyToken(OWNER, keyCreated.plusSeconds(3));
        String otherDeviceLegacy = legacyToken(OWNER, keyCreated.plusSeconds(600));
        assertNull(tokenRow(matchingLegacy).getAccountKeyHash());

        assertNotNull(tokens.resolve(matchingLegacy));
        LocalDateTime lastUsedBefore = tokenRow(matchingLegacy).getLastUsedAt();

        // 1) 单键主动退出/移除设备：按签发时间窗命中无指纹老令牌，不误伤另一台设备
        changes.add(new SignInChange(1, "acc-owner", false, now.get(), List.of(key("awdk_legacy_1", keyCreated))));
        advanceSeconds(2);

        assertNull(tokens.resolve(matchingLegacy), "单键撤销应覆盖时间窗内的无指纹老令牌");
        assertEquals(lastUsedBefore, tokenRow(matchingLegacy).getLastUsedAt(), "拒认不更新 lastUsedAt");
        assertNotNull(tokenRow(matchingLegacy).getRevokedAt(), "软撤销保留老令牌行");
        assertNotNull(tokens.resolve(otherDeviceLegacy), "另一台设备的无指纹老令牌不被误踢");

        // 2) 全账户改密：按 createdAt <= at 覆盖剩余无指纹老令牌
        LocalDateTime otherLastUsedBefore = tokenRow(otherDeviceLegacy).getLastUsedAt();
        changes.add(new SignInChange(2, "acc-owner", true, now.get(), List.of()));
        advanceSeconds(2);

        assertNull(tokens.resolve(otherDeviceLegacy), "改密应覆盖全部早于变更时间的无指纹老令牌");
        assertEquals(otherLastUsedBefore, tokenRow(otherDeviceLegacy).getLastUsedAt());
    }

    @Test
    void freshnessWindowCachesRepeatedResolvesAndConcurrentCallsCoalesce() throws Exception {
        String token = login.login("awdk_busy", "BusyMac").token();

        // 首次 resolve 触发一次同步
        assertNotNull(tokens.resolve(token));
        assertEquals(1, websiteCalls.get());

        // 窗口内（< 1s）连续解析不重复打官网
        assertNotNull(tokens.resolve(token));
        assertNotNull(tokens.resolve(token));
        assertEquals(1, websiteCalls.get(), "新鲜度窗口内应复用缓存，不重复请求官网");

        // 超过窗口后并发请求只合并为 1 次出站，且全部线程均拒认已撤销令牌
        advanceSeconds(2);
        changes.add(new SignInChange(1, "acc-owner", false, now.get(), List.of(key("awdk_busy", now.get()))));
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        onWebsiteCall = () -> {
            inFlight.countDown();
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        };

        CompletableFuture<DeviceTokenService.ResolvedToken> f1 = CompletableFuture.supplyAsync(() -> tokens.resolve(token));
        assertTrue(inFlight.await(5, TimeUnit.SECONDS));
        CompletableFuture<DeviceTokenService.ResolvedToken> f2 = CompletableFuture.supplyAsync(() -> tokens.resolve(token));
        Thread.sleep(50);
        release.countDown();

        assertNull(f1.get(5, TimeUnit.SECONDS));
        assertNull(f2.get(5, TimeUnit.SECONDS), "并发等待同步的线程也必须看到已撤销结果");
        assertEquals(2, websiteCalls.get(), "并发请求应合并为单次官网查询");
    }

    @Test
    void websiteOutageFailsOpenWithBackoffAndRecoversAfterBackoff() {
        String token = login.login("awdk_online", "OnlineMac").token();
        failKind = MobileBillingKind.UNAVAILABLE;

        assertNotNull(tokens.resolve(token), "官网短暂不可达时不误伤正常在线登录");
        assertEquals(1, websiteCalls.get());

        // 退避窗口内不再反复打挂掉的官网
        assertNotNull(tokens.resolve(token));
        assertEquals(1, websiteCalls.get(), "失败退避窗口内不阻塞后续请求");

        // 官网恢复且过退避窗口后，撤销立即生效
        failKind = null;
        changes.add(new SignInChange(1, "acc-owner", false, now.get(), List.of(key("awdk_online", now.get()))));
        advanceSeconds(6);

        assertNull(tokens.resolve(token), "官网恢复后应立即同步并拒认已撤销令牌");
        assertEquals(2, websiteCalls.get());
    }

    @Test
    void unknownOrAlreadyRevokedTokenDoesNotCallWebsite() {
        assertNull(tokens.resolve("awdt_unknown"));
        assertEquals(0, websiteCalls.get(), "未知令牌不触发官网查询");

        DeviceTokenService.IssuedToken issued = tokens.issue(OWNER, "Manual", "awdk_manual");
        tokens.revoke(OWNER, issued.id());
        assertNull(tokens.resolve(issued.plaintext()));
        assertEquals(0, websiteCalls.get(), "本地已软撤销的令牌直接拒认，不查官网");
    }

    private void bind(String accountId, Long userId) {
        AccountBinding b = new AccountBinding();
        b.setId(bindingSeq.getAndIncrement());
        b.setExternalAccountId(accountId);
        b.setUserId(userId);
        b.setCreatedAt(LocalDateTime.now());
        b.setLastLoginAt(LocalDateTime.now());
        bindingsByExternal.put(accountId, b);
    }

    private String legacyToken(Long userId, Instant createdAt) {
        DeviceTokenService.IssuedToken issued = tokens.issue(userId, "LegacyDevice");
        DeviceToken row = tokenRow(issued.plaintext());
        row.setCreatedAt(LocalDateTime.ofInstant(createdAt, ZoneId.systemDefault()));
        row.setAccountKeyHash(null);
        return issued.plaintext();
    }

    private DeviceToken tokenRow(String plaintext) {
        return tokensByHash.get(sha256(plaintext));
    }

    private void advanceSeconds(long seconds) {
        now.set(now.get().plusSeconds(seconds));
    }

    private Clock mutableClock() {
        return new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
    }

    private static AccountKeyRef key(String plaintext, Instant createdAt) {
        return new AccountKeyRef(sha256(plaintext), createdAt);
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
