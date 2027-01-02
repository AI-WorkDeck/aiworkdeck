// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.CloudConnection;
import com.checkba.repository.CloudConnectionRepository;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 官方案件库零配置直连（dev-board#439 第 2/3 环）。
 *
 * 形状照 MobileRelayClientService 的既有先例：本机 awdk_ 调 {base}/api/auth/awdk-login
 * 换 awdt_ 设备令牌，账户指纹变了才重桥。HTTP 走 httpPost seam 打桩，不联网。
 */
class OfficialCloudServiceTest {

    private static final long ME = 42L;
    private static final String OFFICIAL = "https://case.aiworkdeck.com";

    private AccountService accountService;
    private CloudConnectionRepository connectionRepository;
    private CloudSyncService cloudSyncService;
    private Map<Long, CloudConnection> rows;
    private long nextId;

    private String lastUrl;
    private String lastBody;
    private int httpCalls;
    private String canned;

    @Test void followsLiveSiteSwitchWithoutReusingMainlandConnectionInternationally() {
        var sites=mock(com.checkba.service.site.SiteProfileService.class);
        when(sites.baseUrl()).thenReturn("https://www.aiworkdeck.com");
        var service=new OfficialCloudService("", "https://www.aiworkdeck.com", accountService,
                connectionRepository, cloudSyncService, sites);
        CloudConnection mainland=new CloudConnection();mainland.setId(9L);mainland.setUserId(ME);
        mainland.setServerUrl(OFFICIAL);mainland.setAccountFingerprint("scope");rows.put(9L,mainland);
        when(accountService.accountFingerprintOrNull()).thenReturn("scope");
        doAnswer(i -> new AccountService.ConnectionSnapshot(
                sites.baseUrl(), null, "scope", 0)).when(accountService).connectionSnapshot();
        assertSame(mainland,service.connectOfficial(ME));
        when(sites.baseUrl()).thenReturn("https://workdeck.ai");
        // 国际案件库尚未部署：本站没有，绝不回落到大陆那条连接
        assertNull(service.officialBaseUrl());assertFalse(service.available());
        assertEquals(false,service.status(ME).get("connected"));
        doAnswer(i -> new AccountService.ConnectionSnapshot(
                sites.baseUrl(), "awdk_intl", "scope", 0)).when(accountService).connectionSnapshot();
        assertThrows(OfficialCloudService.NotProvided.class,()->service.connectOfficial(ME));
        verify(accountService,never()).currentKeyOrNull();
        when(sites.baseUrl()).thenReturn("https://www.aiworkdeck.com");
        assertSame(mainland,service.connectOfficial(ME));
    }

    @Test void explicitCloudEndpointRemainsAuthoritativeAcrossSiteSwitches() {
        var sites=mock(com.checkba.service.site.SiteProfileService.class);
        when(sites.baseUrl()).thenReturn("https://www.aiworkdeck.com");
        var service=new OfficialCloudService("https://private.example", "https://www.aiworkdeck.com",
                accountService, connectionRepository, cloudSyncService, sites);
        assertEquals("https://private.example",service.officialBaseUrl());
        when(sites.baseUrl()).thenReturn("https://workdeck.ai");
        assertEquals("https://private.example",service.officialBaseUrl());assertTrue(service.available());
    }

    @BeforeEach
    void setUp() {
        accountService = mock(AccountService.class);
        doAnswer(i -> new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", accountService.currentKeyOrNull(), accountService.accountFingerprintOrNull(), 0)).when(accountService).connectionSnapshot();
        when(accountService.isCurrentConnection(any())).thenReturn(true);
        cloudSyncService = mock(CloudSyncService.class);
        rows = new HashMap<>();
        nextId = 1L;
        connectionRepository = mock(CloudConnectionRepository.class);
        when(connectionRepository.save(any(CloudConnection.class))).thenAnswer(i -> {
            CloudConnection c = i.getArgument(0);
            if (c.getId() == null) c.setId(nextId++);
            rows.put(c.getId(), c);
            return c;
        });
        when(connectionRepository.findFirstByUserIdAndServerUrl(any(), any())).thenAnswer(i ->
                rows.values().stream()
                        .filter(c -> i.getArgument(0).equals(c.getUserId())
                                && i.getArgument(1).equals(c.getServerUrl()))
                        .findFirst());
        when(connectionRepository.findById(any())).thenAnswer(i -> java.util.Optional.ofNullable(rows.get((Long) i.getArgument(0))));
        lastUrl = null;
        lastBody = null;
        httpCalls = 0;
        canned = "{\"code\":0,\"data\":{\"token\":\"awdt_first\",\"userId\":9,"
                + "\"username\":\"awd_luzhiwei\",\"displayName\":\"陆知微\",\"tokenId\":31}}";
    }

    private OfficialCloudService service(String configured, String accountBaseUrl) {
        doAnswer(i -> new AccountService.ConnectionSnapshot(
                accountBaseUrl, accountService.currentKeyOrNull(), accountService.accountFingerprintOrNull(), 0)).when(accountService).connectionSnapshot();
        return new OfficialCloudService(configured, accountBaseUrl, accountService,
                connectionRepository, cloudSyncService) {
            @Override
            protected String httpPost(String url, String jsonBody) {
                lastUrl = url;
                lastBody = jsonBody;
                httpCalls++;
                return canned;
            }
        };
    }

    private OfficialCloudService mainland() {
        return service("", "https://www.aiworkdeck.com");
    }

    private void connectedAccount(String key, String fingerprint) {
        when(accountService.currentKeyOrNull()).thenReturn(key);
        when(accountService.accountFingerprintOrNull()).thenReturn(fingerprint);
    }

    @Test void queuedOldDisplayNameCannotOverwriteNewAccountConnection() {
        connectedAccount("awdk_new", "new");
        when(accountService.currentDisplayNameOrNull()).thenReturn("Current account");
        var service = mainland();
        var connection = service.connectOfficial(ME);
        String before = connection.getDisplayName();
        service.refreshDisplayName(ME, "Old account");
        assertEquals(1, httpCalls);
        assertEquals(before, connection.getDisplayName());
    }

    @Test void lateBridgeCannotPersistAfterAccountSwitch() {
        connectedAccount("awdk_old", "old");
        var service = mainland();
        when(accountService.isCurrentConnection(any())).thenReturn(false);
        assertThrows(VersionException.class, () -> service.connectOfficial(ME));
        assertEquals(1, httpCalls);
        assertTrue(rows.isEmpty());
    }

    // ---- 桥接 ---------------------------------------------------------

    @Test
    void connectOfficialBridgesWithTheLocalAccountKeyAndStoresTheDeviceToken() {
        connectedAccount("awdk_abc", "fp-1");

        CloudConnection conn = mainland().connectOfficial(ME);

        assertEquals(OFFICIAL + "/api/auth/awdk-login", lastUrl);
        assertTrue(lastBody.contains("awdk_abc"), "桥接必须把本机 Key 带上去: " + lastBody);
        assertEquals(OFFICIAL, conn.getServerUrl());
        assertEquals(ME, conn.getUserId());
        assertEquals("awd_luzhiwei", conn.getUsername());
        assertEquals("awdt_first", conn.getDeviceToken());
        assertEquals(31L, conn.getTokenId());
        assertEquals("fp-1", conn.getAccountFingerprint());
    }

    /** 幂等：每个本机用户对官方地址至多一条连接，重复点不再桥接、不再建行。 */
    @Test
    void secondConnectOfficialReusesTheSameRowWithoutBridgingAgain() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        CloudConnection first = svc.connectOfficial(ME);

        CloudConnection second = svc.connectOfficial(ME);

        assertEquals(first.getId(), second.getId());
        assertEquals(1, httpCalls, "指纹没变就不该再桥一次");
        assertEquals(1, rows.size(), "官方连接只该有一条");
    }

    /** 换了官网账户（指纹变了）：同一行就地重桥换令牌，不留下第二条连接。 */
    @Test
    void changingTheAccountRebridgesInPlaceInsteadOfLeavingTwoConnections() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        CloudConnection first = svc.connectOfficial(ME);

        canned = "{\"code\":0,\"data\":{\"token\":\"awdt_second\",\"userId\":10,"
                + "\"username\":\"awd_other\",\"displayName\":\"别人\",\"tokenId\":32}}";
        connectedAccount("awdk_xyz", "fp-2");
        CloudConnection second = svc.connectOfficial(ME);

        assertEquals(first.getId(), second.getId());
        assertEquals(2, httpCalls);
        assertEquals(1, rows.size());
        assertEquals("awdt_second", second.getDeviceToken());
        assertEquals("fp-2", second.getAccountFingerprint());
    }

    /**
     * 教程第 11 集（0.78.0 走查）：0.78 之前改名会换令牌，云端已撤掉旧的那枚；指纹没变，
     * 默认的 connectOfficial 只会把那枚死令牌原样还回来，「重新连接云端」点了等于没点。
     * 律师明确点的那一下必须真的重桥：同一行（已入库案卷还挂在它上面）、新令牌、旧令牌尽力撤掉，
     * 并把这条连接下已入库案卷的写门禁换到新令牌上。
     */
    @Test
    void explicitReconnectWithTheSameFingerprintIssuesANewTokenAndKeepsTheRowId() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        CloudConnection first = svc.connectOfficial(ME);
        canned = "{\"code\":0,\"data\":{\"token\":\"awdt_second\",\"userId\":9,"
                + "\"username\":\"awd_luzhiwei\",\"displayName\":\"陆知微\",\"tokenId\":32}}";

        CloudConnection again = svc.reconnectOfficial(ME);

        assertEquals(first.getId(), again.getId(), "就地重桥：已入库案卷绑在这一行上");
        assertEquals(1, rows.size());
        assertEquals(2, httpCalls, "明确重新连接必须真的再桥一次");
        assertEquals(OFFICIAL + "/api/auth/awdk-login", lastUrl);
        assertEquals("awdt_second", again.getDeviceToken());
        assertEquals(32L, again.getTokenId());
        assertEquals("fp-1", again.getAccountFingerprint());
        verify(cloudSyncService).revokeRemoteToken(OFFICIAL, 31L, "awdt_first");
        verify(cloudSyncService).refenceConnectionProjects(first.getId(), ME);

        // 默认入口照旧幂等：不再桥、不换令牌（IM/工作流等调用方每次都会走它）
        CloudConnection idle = svc.connectOfficial(ME);
        assertEquals(2, httpCalls);
        assertEquals("awdt_second", idle.getDeviceToken());
    }

    /**
     * 本机账户换了人（指纹变了）再点「重新连接云端」：连接照旧就地换成新账户的令牌，
     * 但上一个人放进案件库的案卷写门禁绝不能被换到新账户名下——门禁照拦（地雷 #58）。
     */
    @Test
    void explicitReconnectAfterTheAccountChangedNeverRefencesThePreviousPersonsCases() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        svc.connectOfficial(ME);
        canned = "{\"code\":0,\"data\":{\"token\":\"awdt_second\",\"userId\":10,"
                + "\"username\":\"awd_other\",\"displayName\":\"别人\",\"tokenId\":32}}";
        connectedAccount("awdk_xyz", "fp-2");

        CloudConnection conn = svc.reconnectOfficial(ME);

        assertEquals("awdt_second", conn.getDeviceToken());
        assertEquals("fp-2", conn.getAccountFingerprint());
        verify(cloudSyncService, never()).refenceConnectionProjects(anyLong(), any());
        verify(cloudSyncService, never()).revokeRemoteToken(any(), any(), any());
    }

    @Test
    void explicitReconnectWithoutAnyConnectionJustConnects() {
        connectedAccount("awdk_abc", "fp-1");

        CloudConnection conn = mainland().reconnectOfficial(ME);

        assertEquals("awdt_first", conn.getDeviceToken());
        assertEquals(1, rows.size());
        verify(cloudSyncService, never()).revokeRemoteToken(any(), any(), any());
        verify(cloudSyncService, never()).refenceConnectionProjects(anyLong(), any());
    }

    @Test
    void aRejectedExplicitReconnectLeavesTheConnectionUntouched() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        CloudConnection conn = svc.connectOfficial(ME);
        canned = "{\"code\":1,\"message\":\"限速\"}";

        assertThrows(VersionException.class, () -> svc.reconnectOfficial(ME));
        assertEquals("awdt_first", conn.getDeviceToken());
        verify(cloudSyncService, never()).revokeRemoteToken(any(), any(), any());
    }

    /**
     * 没连官网账户：给一句律师看得懂的业务错误，且不得含「登录」「未授权」「请先」
     * ——那三个词会被误读成掉线（licensing 地雷 1 的历史口径）。
     */
    @Test
    void withoutAnAccountKeyTheMessageIsBusinessLikeAndDoesNotLookLikeALogoutNotice() {
        connectedAccount(null, null);

        // 登录后置（dev-board#1046）：未连账户是 AccountException(NOT_CONNECTED, reason=team)，
        // 全局处理器回 4011，前端就地弹登录层；文案照旧原样给律师看
        com.checkba.service.account.AccountException ex = assertThrows(
                com.checkba.service.account.AccountException.class, () -> mainland().connectOfficial(ME));

        assertEquals(com.checkba.service.account.AccountException.Kind.NOT_CONNECTED, ex.getKind());
        assertEquals("team", ex.getReason());
        for (String forbidden : new String[]{"登录", "未授权", "请先"}) {
            assertFalse(ex.getMessage().contains(forbidden),
                    "文案不得含「" + forbidden + "」: " + ex.getMessage());
        }
        assertEquals(0, httpCalls);
    }

    /** 国际站没有官方案件库（dev-board#1659）：按站点判定，一次请求都不发，也绝不发给大陆。 */
    @Test
    void internationalSiteWithoutCaseServerNeverDials() {
        OfficialCloudService svc = service("", "https://www.workdeck.ai");

        connectedAccount("awdk_intl", "fp-intl");
        assertFalse(svc.available());
        assertNull(svc.officialBaseUrl());
        assertThrows(OfficialCloudService.NotProvided.class, () -> svc.connectOfficial(ME));
        assertThrows(OfficialCloudService.NotProvided.class, () -> svc.reconnectOfficial(ME));
        svc.refreshDisplayName(ME, "Current account");
        assertEquals(0, httpCalls);
        assertTrue(rows.isEmpty());
    }

    /** 未登录照旧回 4011（账户提示），不被「本站没有案件库」盖掉。 */
    @Test
    void internationalSiteSignedOutStillReportsAccountRequired() {
        OfficialCloudService svc = service("", "https://www.workdeck.ai");
        var ex = assertThrows(com.checkba.service.account.AccountException.class, () -> svc.connectOfficial(ME));
        assertEquals(com.checkba.service.account.AccountException.Kind.NOT_CONNECTED, ex.getKind());
        assertEquals(0, httpCalls);
    }

    @Test
    void statusReportsAvailabilityAndWhetherThisMachineIsAlreadyConnected() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();

        Map<String, Object> before = svc.status(ME);
        assertEquals(Boolean.TRUE, before.get("available"));
        assertEquals(Boolean.FALSE, before.get("connected"));
        assertEquals(OFFICIAL, before.get("serverUrl"));

        svc.connectOfficial(ME);

        Map<String, Object> after = svc.status(ME);
        assertEquals(Boolean.TRUE, after.get("connected"));
        assertEquals("awd_luzhiwei", after.get("username"));
    }

    /** status 绝不能把设备令牌带出去（同 CloudController.connectionListItem 的纪律）。 */
    @Test
    void statusNeverLeaksTheDeviceToken() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        svc.connectOfficial(ME);

        assertFalse(svc.status(ME).toString().contains("awdt_"), "status 里出现了设备令牌");
    }

    // ---- 一键放进案件库 -------------------------------------------------

    @Test
    void sharingWithoutAConnectionIdConnectsToTheOfficialLibraryFirst() {
        connectedAccount("awdk_abc", "fp-1");
        when(cloudSyncService.shareToCloud(anyLong(), anyLong(), any())).thenReturn(Map.of("remoteProjectId", 5L));

        mainland().shareProject(7L, ME, null);

        long connId = rows.keySet().iterator().next();
        verify(cloudSyncService).shareToCloud(7L, connId, ME);
        assertEquals(1, httpCalls);
    }

    /** 显式指定了案件库（自建/多库场景）就照它来，不去碰官方地址。 */
    @Test
    void sharingWithAnExplicitConnectionIdDoesNotTouchTheOfficialLibrary() {
        when(cloudSyncService.shareToCloud(anyLong(), anyLong(), any())).thenReturn(Map.of("remoteProjectId", 5L));

        mainland().shareProject(7L, ME, 88L);

        verify(cloudSyncService).shareToCloud(7L, 88L, ME);
        assertEquals(0, httpCalls);
        verify(accountService, never()).currentKeyOrNull();
    }

    /** 官方服务器拒绝桥接（Key 被吊销等）：业务错误照实说，别让它冒充"内部错误"。 */
    @Test
    void aRejectedBridgeIsReportedAsAUserFacingError() {
        connectedAccount("awdk_abc", "fp-1");
        canned = "{\"code\":1,\"message\":\"账户 Key 无效或已被撤销\"}";

        VersionException ex = assertThrows(VersionException.class, () -> mainland().connectOfficial(ME));

        assertTrue(ex.isUserFacing());
        assertTrue(ex.getMessage().contains("账户 Key 无效或已被撤销"), ex.getMessage());
        assertEquals(0, rows.size(), "桥接失败不该留下半条连接");
        verify(accountService).recheck(any());
    }

    /** 消息中心隔一会儿就来连一次：案件库说了要等多久，到点前不再去试；换了账户不受影响。 */
    @Test
    void waitsAsLongAsTheCaseLibraryAsks() {
        connectedAccount("awdk_old", "fp-1");
        canned = "{\"code\":1,\"message\":\"稍后再试\",\"kind\":\"locked\",\"retryAfterSeconds\":300}";
        var service = mainland();
        for (int i = 0; i < 3; i++) {
            assertTrue(assertThrows(VersionException.class, () -> service.connectOfficial(ME)).isUserFacing());
        }
        assertEquals(1, httpCalls);
        verify(accountService, never()).recheck(any());

        connectedAccount("awdk_new", "fp-2");
        canned = "{\"code\":0,\"data\":{\"token\":\"awdt_new\",\"userId\":9,\"tokenId\":31}}";
        assertEquals("awdt_new", service.connectOfficial(ME).getDeviceToken());
        assertEquals(2, httpCalls);
    }

    @Test
    void anExistingConnectionIsReusedWhenTheAccountIsNoLongerConnected() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        svc.connectOfficial(ME);

        // 账户断开后再点：既没有 Key 也没有指纹，不能拿旧行冒充"已连接"继续桥接
        connectedAccount(null, null);
        assertThrows(com.checkba.service.account.AccountException.class, () -> svc.connectOfficial(ME));
        assertEquals(1, httpCalls);
    }

    /** 连接按人隔离：别人的官方连接不能被当成"我已经连过了"（同 CloudConnection.userId 的既有纪律）。 */
    @Test
    void anotherUsersOfficialConnectionIsNotReused() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        svc.connectOfficial(ME);

        CloudConnection mine = svc.connectOfficial(99L);

        assertEquals(2, rows.size());
        assertEquals(99L, mine.getUserId());
    }

    @Test
    void statusForAUserWithoutAnyConnectionSaysNotConnected() {
        Map<String, Object> s = mainland().status(ME);
        assertEquals(Boolean.FALSE, s.get("connected"));
        assertNull(s.get("username"));
    }

    // ---- 展示名跟随官网（v0.38.2 走查：改了昵称，案件库参与人列表仍是打码手机号）----
    // 案件库只在桥接（awdk-login → resolveUser）时刷新展示名，而指纹不变时连接一直复用、
    // 从不重桥；本机的合并署名 conn.displayName 也停在旧值。

    private void renamedOnCase(String displayName) {
        canned = "{\"code\":0,\"data\":{\"token\":\"awdt_second\",\"userId\":9,"
                + "\"username\":\"awd_luzhiwei\",\"displayName\":\"" + displayName + "\",\"tokenId\":32}}";
    }

    @Test
    void aRenamedAccountRebridgesInPlaceAndRevokesTheOldToken() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        CloudConnection conn = svc.connectOfficial(ME);
        renamedOnCase("陆律师");

        when(accountService.currentDisplayNameOrNull()).thenReturn("陆律师");
        svc.refreshDisplayName(ME, "陆律师");

        assertEquals(2, httpCalls, "展示名变了要重桥一次，案件库那边才会刷新");
        assertEquals(1, rows.size(), "就地重桥，不留第二条连接");
        assertEquals("陆律师", conn.getDisplayName());
        // 问题 126：改名不换令牌——令牌参与已入库案卷的 awdCloudScope 指纹，换了就全卡在「请明确重新连接」。
        // 案件库那边的展示名靠这次桥接刷新，新换出的那枚令牌用不上，当场撤掉。
        assertEquals("awdt_first", conn.getDeviceToken());
        assertEquals(31L, conn.getTokenId());
        verify(cloudSyncService).revokeRemoteToken(OFFICIAL, 32L, "awdt_second");
        verify(cloudSyncService, never()).revokeRemoteToken(OFFICIAL, 31L, "awdt_second");
    }

    /**
     * 改名刷新与「重新连接云端」并发：refreshDisplayName 桥接期间，明确重连已把新令牌落库。
     * 真实 JPA 下查出来的是脱管副本，改名后整行 save 不能把已作废的旧令牌写回去。
     */
    @Test
    void aConcurrentReconnectTokenIsNotOverwrittenByTheRenameRefresh() {
        connectedAccount("awdk_abc", "fp-1");
        CloudConnection conn = mainland().connectOfficial(ME);
        java.util.function.Function<CloudConnection, CloudConnection> copy = c -> {
            CloudConnection d = new CloudConnection();
            org.springframework.beans.BeanUtils.copyProperties(c, d);
            return d;
        };
        doAnswer(i -> rows.values().stream().filter(c -> i.getArgument(0).equals(c.getUserId())).findFirst().map(copy))
                .when(connectionRepository).findFirstByUserIdAndServerUrl(any(), any());
        doAnswer(i -> java.util.Optional.ofNullable(rows.get((Long) i.getArgument(0))).map(copy))
                .when(connectionRepository).findById(any());
        OfficialCloudService svc = new OfficialCloudService("", "https://www.aiworkdeck.com", accountService,
                connectionRepository, cloudSyncService) {
            @Override
            protected String httpPost(String url, String jsonBody) {
                // 桥接在途时，另一个线程的明确重连已落库新令牌
                CloudConnection reconnected = copy.apply(rows.get(conn.getId()));
                reconnected.setDeviceToken("awdt_reconnected");
                reconnected.setTokenId(77L);
                rows.put(conn.getId(), reconnected);
                return "{\"code\":0,\"data\":{\"token\":\"awdt_second\",\"userId\":9,"
                        + "\"username\":\"awd_luzhiwei\",\"displayName\":\"陆律师\",\"tokenId\":32}}";
            }
        };
        when(accountService.currentDisplayNameOrNull()).thenReturn("陆律师");
        svc.refreshDisplayName(ME, "陆律师");

        CloudConnection after = rows.get(conn.getId());
        assertEquals("陆律师", after.getDisplayName());
        assertEquals("awdt_reconnected", after.getDeviceToken(), "改名刷新不能把重连换出的新令牌改回旧令牌");
        assertEquals(77L, after.getTokenId());
    }

    @Test
    void anUnchangedNameDoesNotRebridge() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        svc.connectOfficial(ME);

        when(accountService.currentDisplayNameOrNull()).thenReturn("陆知微");
        svc.refreshDisplayName(ME, "陆知微");

        assertEquals(1, httpCalls);
        verify(cloudSyncService, never()).revokeRemoteToken(any(), any(), any());
    }

    /** 旧案件库的桥接不刷新展示名：只许重桥一次，不能每次 status 都换一枚令牌。 */
    @Test
    void anOldCaseLibraryKeepingTheStaleNameDoesNotCauseARebridgeLoop() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        CloudConnection conn = svc.connectOfficial(ME);
        renamedOnCase("陆知微");

        when(accountService.currentDisplayNameOrNull()).thenReturn("陆律师");
        svc.refreshDisplayName(ME, "陆律师");
        when(accountService.currentDisplayNameOrNull()).thenReturn("陆律师");
        svc.refreshDisplayName(ME, "陆律师");

        assertEquals(2, httpCalls);
        assertEquals("陆律师", conn.getDisplayName(), "本机合并署名以官网为准");
    }

    @Test
    void withoutAnOfficialConnectionThereIsNothingToRefresh() {
        connectedAccount("awdk_abc", "fp-1");
        mainland().refreshDisplayName(ME, "陆律师");
        assertEquals(0, httpCalls);
    }

    @Test
    void aFailedRefreshIsSwallowedAndLeavesTheConnectionUntouched() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        CloudConnection conn = svc.connectOfficial(ME);
        canned = "{\"code\":1,\"message\":\"限速\"}";

        when(accountService.currentDisplayNameOrNull()).thenReturn("陆律师");
        assertDoesNotThrow(() -> svc.refreshDisplayName(ME, "陆律师"));
        assertEquals("awdt_first", conn.getDeviceToken());
        assertEquals("陆知微", conn.getDisplayName());
        verify(cloudSyncService, never()).revokeRemoteToken(any(), any(), any());
    }

    @Test
    void theIdentitySyncEventDrivesTheRefresh() {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        svc.connectOfficial(ME);
        renamedOnCase("陆律师");

        when(accountService.currentDisplayNameOrNull()).thenReturn("陆律师");
        svc.onDisplayNameSynced(
                new com.checkba.service.account.AccountIdentitySync.DisplayNameSynced(ME, "陆律师"));

        assertEquals(2, httpCalls);
    }

    /**
     * 问题 126 的起因（dev-board#1713）：改昵称 → refreshDisplayName 重桥 → 连接换了令牌，
     * 而已放进案件库的案卷 .git/config 里的 awdCloudScope 指纹含令牌，后台交稿/取回过写门禁时
     * 一律「请明确重新连接」，且已入库的案卷没有任何重新绑定的入口。
     */
    @Test
    void renamingKeepsAlreadySharedProjectsPassingTheCloudWriteFence(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        connectedAccount("awdk_abc", "fp-1");
        OfficialCloudService svc = mainland();
        CloudConnection conn = svc.connectOfficial(ME);
        String repo = OFFICIAL + "/git/12.git";
        var fence = new CloudGitEpochClient((uri, user, token) ->
                new CloudGitEpochClient.Reply(200, "{\"cloudAccess\":{\"epoch\":4}}"));
        var config = new org.eclipse.jgit.storage.file.FileBasedConfig(temp.resolve("config").toFile(), org.eclipse.jgit.util.FS.DETECTED);
        fence.bindConfig(config, repo, conn.getUsername(), conn.getDeviceToken());

        renamedOnCase("陆律师");
        when(accountService.currentDisplayNameOrNull()).thenReturn("陆律师");
        svc.refreshDisplayName(ME, "陆律师");

        CloudConnection after = rows.get(conn.getId());
        assertEquals("陆律师", after.getDisplayName());
        assertEquals("4", fence.verifyConfig(config, repo, after.getUsername(), after.getDeviceToken()).get("X-Cloud-Epoch"),
                "同一账户改个名，已入库案卷的后台同步不能被写门禁拦下");

        // 门禁本身不放松：真的换了账户（指纹变了）照旧重桥换令牌，旧绑定被拦住。
        connectedAccount("awdk_other", "fp-2");
        canned = "{\"code\":0,\"data\":{\"token\":\"awdt_other\",\"userId\":10,"
                + "\"username\":\"awd_other\",\"displayName\":\"别人\",\"tokenId\":40}}";
        CloudConnection switched = svc.connectOfficial(ME);
        assertEquals("awdt_other", switched.getDeviceToken());
        var blocked = assertThrows(VersionException.class,
                () -> fence.verifyConfig(config, repo, switched.getUsername(), switched.getDeviceToken()));
        assertEquals(VersionException.CLOUD_RECONNECT_REQUIRED, blocked.getKind());
    }

    /** C25 (lane C): two concurrent sign-in calls must leave one connection and revoke the extra token. */
    @Test void concurrentConnectsLeaveOneConnectionAndRevokeTheExtraToken() throws Exception {
        rows = new java.util.concurrent.ConcurrentHashMap<>();
        connectedAccount("awdk_key", "scope");
        var bothInBridge = new java.util.concurrent.CountDownLatch(2);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(i -> new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", "awdk_key", "scope", 0)).when(accountService).connectionSnapshot();
        var service = new OfficialCloudService("", "https://www.aiworkdeck.com", accountService, connectionRepository, cloudSyncService) {
            @Override protected String httpPost(String url, String jsonBody) {
                int n = calls.incrementAndGet();
                bothInBridge.countDown();
                try { bothInBridge.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return "{\"code\":0,\"data\":{\"token\":\"awdt_" + n + "\",\"userId\":9,\"username\":\"awd_u\",\"displayName\":\"律师\",\"tokenId\":" + (30 + n) + "}}";
            }
        };
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var a = pool.submit(() -> service.connectOfficial(ME));
        var b = pool.submit(() -> service.connectOfficial(ME));
        CloudConnection first = a.get(10, java.util.concurrent.TimeUnit.SECONDS), second = b.get(10, java.util.concurrent.TimeUnit.SECONDS);
        pool.shutdown();
        assertEquals(2, calls.get(), "both really raced into the bridge");
        assertEquals(1, rows.size(), "one connection, not two identical rows");
        assertEquals(first.getId(), second.getId());
        String kept = rows.values().iterator().next().getDeviceToken();
        String extra = "awdt_1".equals(kept) ? "awdt_2" : "awdt_1";
        verify(cloudSyncService).revokeRemoteToken(eq("https://case.aiworkdeck.com"), any(), eq(extra));
    }

    /** C25: duplicates left by older versions collapse at startup; rows with cases attached are never deleted. */
    @Test void duplicateConnectionsCollapseAtStartupKeepingTheOneWithCases() {
        var remotes = mock(com.checkba.repository.ProjectRemoteRepository.class);
        var service = mainland();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "projectRemotes", remotes);
        CloudConnection older = conn(33L, "awd_u"), linked = conn(34L, "awd_u"), otherAccount = conn(35L, "awd_other");
        when(connectionRepository.findAll()).thenReturn(new java.util.ArrayList<>(List.of(older, linked, otherAccount)));
        when(remotes.findByConnectionId(33L)).thenReturn(List.of());
        when(remotes.findByConnectionId(34L)).thenReturn(List.of(new com.checkba.model.entity.ProjectRemote()));
        when(remotes.findByConnectionId(35L)).thenReturn(List.of());
        service.collapseDuplicateConnections();
        verify(connectionRepository).delete(older);
        verify(connectionRepository, never()).delete(linked);
        verify(connectionRepository, never()).delete(otherAccount);
    }

    /** CEO 2026-11-26: a connection in use by a case is never removed, even when it duplicates another. */
    @Test void duplicatesThatAllHaveCasesAreAllKept() {
        var remotes = mock(com.checkba.repository.ProjectRemoteRepository.class);
        var service = mainland();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "projectRemotes", remotes);
        CloudConnection a = conn(40L, "awd_u"), b = conn(41L, "awd_u");
        when(connectionRepository.findAll()).thenReturn(new java.util.ArrayList<>(List.of(a, b)));
        when(remotes.findByConnectionId(anyLong())).thenReturn(List.of(new com.checkba.model.entity.ProjectRemote()));
        service.collapseDuplicateConnections();
        verify(connectionRepository, never()).delete(any(CloudConnection.class));
    }

    private CloudConnection conn(long id, String username) {
        CloudConnection c = new CloudConnection();
        c.setId(id); c.setUserId(ME); c.setServerUrl(OFFICIAL); c.setUsername(username);
        return c;
    }

    /** C45: the device label sent to the case library drops the mDNS 「.local」 suffix. */
    @org.junit.jupiter.api.Test
    void deviceLabelDropsTheLocalSuffix() {
        org.junit.jupiter.api.Assertions.assertEquals("Demo-MacBook-Pro", OfficialCloudService.deviceLabel("Demo-MacBook-Pro.local"));
        org.junit.jupiter.api.Assertions.assertEquals("Demo-PC", OfficialCloudService.deviceLabel(" Demo-PC "));
        org.junit.jupiter.api.Assertions.assertNull(OfficialCloudService.deviceLabel(".local"));
        org.junit.jupiter.api.Assertions.assertNull(OfficialCloudService.deviceLabel(null));
    }
}

