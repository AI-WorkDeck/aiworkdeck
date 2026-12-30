// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.config.AiModelProperties;
import com.checkba.controller.AuthController;
import com.checkba.controller.ai.CrossBorderConsentController;
import com.checkba.model.entity.UserCrossBorderConsent;
import com.checkba.repository.UserCrossBorderConsentRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountException;
import com.checkba.service.account.AccountService;
import com.checkba.service.site.SiteProfileService;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 官方云后端：每个用户自己给、自己撤的跨境单独同意（dev-board#2650）。用户 7、8 都用自己的平台密钥。 */
class CloudUserConsentTest {

    private static final List<ChatMessage> HI = List.of(UserMessage.from("hi"));

    private final Map<String, String> settingsRows = new HashMap<>(Map.of("ai.activeProvider", "AWD_CLOUD"));
    private final Map<Long, UserCrossBorderConsent> rows = new HashMap<>();
    private final AtomicInteger sent = new AtomicInteger();
    private SiteProfileService site;
    private PlatformAiChannel channel;
    private CrossBorderConsentService consent;
    private ChatModelFactory factory;
    private HttpServer server;
    private String base;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> { sent.incrementAndGet(); ex.sendResponseHeaders(500, -1); ex.close(); });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/account/ai/v1";

        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any()))
                .thenAnswer(inv -> settingsRows.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { settingsRows.putAll(inv.getArgument(0)); return null; }).when(settings).setMany(any());
        channel = mock(PlatformAiChannel.class);
        when(channel.usesUserKey(any())).thenReturn(true);
        when(channel.connection()).thenAnswer(inv -> new PlatformAiKeyService.Resolved(
                "awdai_synthetic" + PlatformAiUserScope.current(), "fp" + PlatformAiUserScope.current(), null, "bailian", base, "qwen3.8-max"));
        when(channel.baseUrl(anyString())).thenReturn(base);
        site = mock(SiteProfileService.class);
        when(site.currentSite()).thenReturn("cn");
        UserCrossBorderConsentRepository repo = mock(UserCrossBorderConsentRepository.class);
        when(repo.findById(any())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.<Long>getArgument(0))));
        when(repo.insert(any(), any(), any(), any())).thenAnswer(inv -> {
            UserCrossBorderConsent row = new UserCrossBorderConsent();
            row.setUserId(inv.getArgument(0)); row.setSite(inv.getArgument(1)); row.setNoticeVersion(inv.getArgument(2)); row.setConsentAt(inv.getArgument(3));
            rows.put(row.getUserId(), row);
            return 1;
        });
        when(repo.validSince(any(), any(), any())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.<Long>getArgument(0)))
                .filter(r -> r.getWithdrawnAt() == null && r.getSite().equals(inv.getArgument(1)) && r.getNoticeVersion().equals(inv.getArgument(2)))
                .map(UserCrossBorderConsent::getConsentAt));
        when(repo.renew(any(), any(), any(), any())).thenAnswer(inv -> {
            UserCrossBorderConsent row = rows.get(inv.<Long>getArgument(0));
            if (row == null || row.getWithdrawnAt() == null && row.getSite().equals(inv.getArgument(1)) && row.getNoticeVersion().equals(inv.getArgument(2))) return 0;
            row.setSite(inv.getArgument(1)); row.setNoticeVersion(inv.getArgument(2)); row.setConsentAt(inv.getArgument(3)); row.setWithdrawnAt(null);
            return 1;
        });
        when(repo.withdraw(any(), any(), any())).thenAnswer(inv -> {
            UserCrossBorderConsent row = rows.get(inv.<Long>getArgument(0));
            if (row == null || row.getWithdrawnAt() != null || !row.getSite().equals(inv.getArgument(1))) return 0;
            row.setWithdrawnAt(inv.getArgument(2));
            return 1;
        });
        when(repo.insertNo(any(), any(), any(), any())).thenAnswer(inv -> {
            UserCrossBorderConsent row = new UserCrossBorderConsent();
            row.setUserId(inv.getArgument(0)); row.setSite(inv.getArgument(1)); row.setNoticeVersion(inv.getArgument(2)); row.setWithdrawnAt(inv.getArgument(3));
            rows.put(row.getUserId(), row);
            return 1;
        });
        when(repo.saidNo(any(), any())).thenAnswer(inv -> {
            UserCrossBorderConsent row = rows.get(inv.<Long>getArgument(0));
            return row != null && row.getWithdrawnAt() != null && row.getSite().equals(inv.getArgument(1));
        });
        AccountService account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenReturn("server-account");
        consent = new CrossBorderConsentService(settings, account, site);
        consent.setUserConsents(repo);
        CrossBorderConsentRecordService records = mock(CrossBorderConsentRecordService.class);
        when(records.prepare(any())).thenReturn(true);
        consent.setConsentRecords(records);
        consent.setTransactionManager(mock(org.springframework.transaction.PlatformTransactionManager.class));
        factory = new ChatModelFactory(new AiModelProperties(), settings, channel,
                mock(PlatformCreditsGate.class), mock(PlatformUsageAccountant.class),
                new AuxModelResolver(settings, AllowedModels.QWEN_3_7_FLASH.getModelId()),
                new com.checkba.service.telemetry.TelemetryService(
                        mock(com.checkba.repository.TelemetryEventRepository.class),
                        new com.checkba.service.telemetry.InstallIdentityService(System.getProperty("java.io.tmpdir")), "test"));
        ReflectionTestUtils.setField(factory, "crossBorderConsent", consent);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    /** 插件对话的一轮：每一步都带计费标记。 */
    private static <T> T inTurn(long user, java.util.function.Supplier<T> body) {
        return PlatformAiUserScope.call(user, () -> PlatformTurnScope.call("turn-" + user, body));
    }

    private static void refused(org.junit.jupiter.api.function.Executable call) {
        AccountException e = assertThrows(AccountException.class, call);
        assertEquals(CrossBorderConsentService.REASON, e.getReason());
        for (String marker : new String[] {"登录", "未授权", "请先"}) assertFalse(e.getMessage().contains(marker));
        assertTrue(e.getMessage().length() <= 200, "the task pane hides longer texts");
    }

    @Test
    @DisplayName("没有同意：对话、后台、显式平台调用、听写都拒绝，密钥没取，一个字没发")
    void nothingIsSentBeforeTheConsent() {
        refused(() -> factory.requireConsentForModel(7L, null));
        assertTrue(factory.blockedWithoutConsent(7L));
        refused(() -> inTurn(7L, () -> factory.getStreamingChatModel("qwen3.8-max")));
        refused(() -> inTurn(7L, () -> factory.getChatModel("qwen3.8-max")));
        refused(() -> inTurn(7L, () -> factory.getPlatformChatModel(Duration.ofSeconds(3), 10)));
        VoiceDictationService dictation = new VoiceDictationService(channel, mock(PlatformCreditsGate.class), base, "m");
        VoiceDictationServiceTest.sendable(dictation);
        dictation.setCrossBorderConsent(consent);
        String audio = java.util.Base64.getEncoder().encodeToString(new byte[2048]);
        refused(() -> dictation.transcribe(7L, 5L, audio, "wav", 1000));
        verify(channel, never()).connection();
        verify(channel, never()).resolveFor(any());
        assertEquals(0, sent.get());
    }

    @Test
    @DisplayName("一个人的同意不算别人的，服务器自己账户的那份也不算；时间与告知版本记下来")
    void eachUserHasTheirOwn() {
        settingsRows.put(CrossBorderConsentService.KEY_AT, "2026-11-01T10:00:00Z");
        settingsRows.put(CrossBorderConsentService.KEY_VERSION, CrossBorderConsentService.NOTICE_VERSION);
        settingsRows.put(CrossBorderConsentService.KEY_ACCOUNT, "server-account");
        settingsRows.put(CrossBorderConsentService.KEY_SITE, "cn");
        refused(() -> factory.requireConsentForModel(7L, null));

        Instant before = Instant.now();
        consent.recordForUser(7L);
        factory.requireConsentForModel(7L, null);
        assertFalse(factory.crossBorderConsentRequired(7L));
        assertTrue(factory.crossBorderConsentRequired(8L));
        refused(() -> factory.requireConsentForModel(8L, null));
        UserCrossBorderConsent row = rows.get(7L);
        assertEquals(CrossBorderConsentService.NOTICE_VERSION, row.getNoticeVersion());
        assertEquals("cn", row.getSite());
        assertFalse(row.getConsentAt().isBefore(before));

        Instant first = row.getConsentAt();
        consent.recordForUser(7L);
        assertEquals(first, rows.get(7L).getConsentAt(), "a second click keeps the first date");
    }

    @Test
    @DisplayName("告知换了版本、或是另一个站点给的：重新征求")
    void otherVersionOrSiteDoesNotCount() {
        consent.recordForUser(7L);
        rows.get(7L).setNoticeVersion("2026-01-01");
        refused(() -> factory.requireConsentForModel(7L, null));
        consent.recordForUser(7L);
        rows.get(7L).setSite("other");
        refused(() -> factory.requireConsentForModel(7L, null));
    }

    @Test
    @DisplayName("撤回当场生效：手里已有的流式与非流式模型在别的线程上也发不出下一次；再同意立即可用")
    void withdrawalStopsRunningWork() throws Exception {
        consent.recordForUser(7L);
        consent.recordForUser(8L);
        var streaming = inTurn(7L, () -> factory.getStreamingChatModel("qwen3.8-max"));
        var background = inTurn(7L, () -> factory.getChatModel("qwen3.8-max"));
        var other = inTurn(8L, () -> factory.getChatModel("qwen3.8-max"));
        consent.withdrawForUser(7L);
        assertNotNull(rows.get(7L).getWithdrawnAt());
        assertEquals("", consent.userConsentAtForDisplay(7L));

        refused(() -> background.generate(HI));
        AtomicReference<Throwable> error = new AtomicReference<>();
        AgentOrchestrator.startGeneration(streaming, HI, null, new StreamingResponseHandler<AiMessage>() {
            @Override public void onNext(String token) { }
            @Override public void onError(Throwable e) { error.set(e); }
        });
        assertEquals(CrossBorderConsentService.REASON, ((AccountException) error.get()).getReason());
        assertEquals(0, sent.get(), "nothing left the server after the withdrawal");

        assertThrows(RuntimeException.class, () -> other.generate(HI));   // the synthetic server answers 500
        assertTrue(sent.get() > 0, "the other user is not affected");
        int soFar = sent.get();
        consent.recordForUser(7L);
        assertThrows(RuntimeException.class, () -> background.generate(HI));
        assertTrue(sent.get() > soFar, "giving it again works at once");
    }

    @Test
    @DisplayName("手机采集、会话助理这类没有征求入口的调用：默认照旧；开关打开后一样拦，写错的开关值不许启动")
    void surfacesWithoutAPlaceToAgreeWaitForTheSwitch() {
        java.util.function.Supplier<Object> assistant = () -> factory.getPlatformChatModel(Duration.ofSeconds(3), 10);
        refused(() -> PlatformAiUserScope.call(7L, assistant));   // 入口没明写就要同意，不靠缺了什么来推断
        java.util.function.Supplier<Object> exempt = () -> ConsentExemption.call(assistant);
        assertNotNull(PlatformAiUserScope.call(7L, exempt));
        refused(() -> PlatformAiUserScope.call(7L, assistant));
        consent.setUserCheck("all");
        refused(() -> PlatformAiUserScope.call(7L, exempt));
        consent.recordForUser(7L);
        assertNotNull(PlatformAiUserScope.call(7L, assistant));
        consent.setUserCheck("off");
        factory.requireConsentForModel(8L, null);
        assertNotNull(inTurn(8L, assistant));
        assertThrows(IllegalArgumentException.class, () -> consent.setUserCheck("aks"));
    }

    @Test
    @DisplayName("说了「不」当场对所有功能生效：还没有征求入口的那些也停，开关关着也一样；改口同意立即恢复")
    void aNoCountsEverywhereAtOnce() {
        java.util.function.Supplier<Object> exempt = () -> ConsentExemption.call(() -> factory.getPlatformChatModel(Duration.ofSeconds(3), 10));
        for (String mode : new String[] {"asking", "off", "all"}) {
            consent.setUserCheck(mode);
            rows.clear();
            if (!"all".equals(mode)) assertNotNull(PlatformAiUserScope.call(7L, exempt), "never asked");
            consent.withdrawForUser(7L);
            assertNull(rows.get(7L).getConsentAt(), "no consent is invented for someone who only said no");
            refused(() -> PlatformAiUserScope.call(7L, exempt));
            if (!"all".equals(mode)) assertNotNull(PlatformAiUserScope.call(8L, exempt), "others are not affected");
            consent.recordForUser(7L);
            assertNotNull(PlatformAiUserScope.call(7L, exempt));
            assertNotNull(rows.get(7L).getConsentAt());
            consent.withdrawForUser(7L);
            refused(() -> PlatformAiUserScope.call(7L, exempt));
        }
    }

    @Test
    @DisplayName("云端功能要不要出问题：没回答过就问，与总开关无关；说过不就停着；同意后照常")
    void cloudFunctionsAskWhateverTheSwitchSays() {
        consent.setUserCheck("off");
        assertEquals("ask", factory.cloudConsentState(7L));
        consent.withdrawForUser(7L);
        assertEquals("blocked", factory.cloudConsentState(7L));
        consent.recordForUser(7L);
        assertEquals("ok", factory.cloudConsentState(7L));
    }

    @Test
    @DisplayName("国际站不征求：不拦、不记")
    void internationalSiteIsUnchanged() {
        when(site.currentSite()).thenReturn("intl");
        when(site.crossBorderConsentWaived("intl")).thenReturn(true);
        factory.requireConsentForModel(7L, null);
        assertFalse(factory.crossBorderConsentRequired(7L));
        consent.recordForUser(7L);
        assertTrue(rows.isEmpty());
    }

    @Test
    @DisplayName("端点只动自己那份，不碰服务器账户的记录")
    void endpointTouchesOnlyTheCallersRecord() {
        var guard = mock(com.checkba.service.account.MachineAccountGuard.class);
        doThrow(new IllegalArgumentException("administrator only")).when(guard).requireServerSettingScope(any());
        var controller = new CrossBorderConsentController(factory, consent, channel, guard);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            Map<?, ?> before = (Map<?, ?>) controller.status("s").getBody();
            assertEquals(true, before.get("required"));
            assertEquals(true, before.get("applies"));
            assertEquals(false, before.get("shared"));
            Map<?, ?> after = (Map<?, ?>) controller.accept("s").getBody();
            assertEquals(false, after.get("required"));
            assertNotEquals("", after.get("consentAt"));
            assertFalse(settingsRows.containsKey(CrossBorderConsentService.KEY_AT));
            assertEquals(true, ((Map<?, ?>) controller.withdraw("s").getBody()).get("required"), "your own consent is yours to withdraw");
            auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
            assertEquals(401, controller.status(null).getStatusCode().value());
        }
    }
}
