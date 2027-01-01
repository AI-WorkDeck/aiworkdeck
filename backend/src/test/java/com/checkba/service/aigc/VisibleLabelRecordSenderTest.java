// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** What the desktop app tells the site about the visible label, and what it never does (dev-board#3062). */
class VisibleLabelRecordSenderTest {

    @TempDir Path dir;
    private final Map<String, String> stored = new java.util.concurrent.ConcurrentHashMap<>();
    private final List<Map<String, Object>> sent = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    private SystemSettingService settings;
    private AccountService account;
    private VisibleLabelService service;
    private String connected = "acct-a", terms = "v1";
    private int status = 200;

    @BeforeEach
    void setUp() {
        settings = VisibleLabelServiceTest.settings(stored);
        account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenAnswer(i -> connected);
        when(account.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot("https://site.test", connected == null ? null : "key-" + connected, "f", 1));
        when(account.isCurrentConnection(any())).thenReturn(true);
        when(account.visibleLabelTerms(any())).thenAnswer(i -> terms);
        when(account.sendVisibleLabelRecord(any(), anyMap())).thenAnswer(i -> {
            sent.add(new LinkedHashMap<>(i.<Map<String, Object>>getArgument(1)));
            keys.add(i.<AccountService.ConnectionSnapshot>getArgument(0).key());
            return status;
        });
        service = on(AigcTestLabels.mainland(dir, true));
    }

    private VisibleLabelService on(AigcFileLabels labels) {
        return new VisibleLabelService(labels, settings, account, mock(TokenUsageRepository.class));
    }

    /** A new one each time: as after a restart, without the pause. */
    private void send() { new VisibleLabelRecordSender(service, account, settings).run(); }

    private List<Object> answers() { return sent.stream().map(m -> m.get("answer")).toList(); }

    @Test
    @DisplayName("先取条款版本；申请和撤回按先后各送一次，只有四项")
    void requestsGoOnceWithFourFields() {
        send();
        assertEquals("v1", service.termsVersion());
        assertTrue(sent.isEmpty());
        service.answer(true, "v1");
        service.answer(false, "v1");
        send();
        send();
        assertEquals(List.of("off", "on"), answers());
        for (var body : sent) assertEquals(Set.of("id", "answer", "answeredAt", "termsVersion"), body.keySet());
        assertTrue(service.outbox().isEmpty());
        verify(account, times(1)).visibleLabelTerms(any());
    }

    @Test
    @DisplayName("断网、官网还没有这个接口：留着下次送，编号和时间不变；官网不收的丢掉")
    void undeliveredAnswersStay() {
        service.rememberTerms("v1");
        service.answer(true, "v1");
        for (int s : new int[]{0, 404, 429, 500, 401}) { status = s; send(); }
        assertEquals(1, service.outbox().size());
        assertEquals(1, sent.stream().map(m -> m.get("id") + " " + m.get("answeredAt")).distinct().count());
        doThrow(new IllegalStateException("offline")).when(account).sendVisibleLabelRecord(any(), anyMap());
        send();
        assertEquals(1, service.outbox().size());
        doReturn(400).when(account).sendVisibleLabelRecord(any(), anyMap());
        send();
        assertTrue(service.outbox().isEmpty());
    }

    /** The site knows a record by its id and answers 200 to one it already has (dev-board#3198). */
    @Test
    @DisplayName("官网收下了、回答是 502：再送的是同一编号同一内容，官网只有一条，先后不变")
    void aRecordWhoseAnswerWasLostIsSentAgainAsTheSameRecord() {
        Map<Object, Map<String, Object>> site = new LinkedHashMap<>();
        doAnswer(i -> {
            Map<String, Object> body = new LinkedHashMap<>(i.<Map<String, Object>>getArgument(1));
            sent.add(body);
            Map<String, Object> had = site.putIfAbsent(body.get("id"), body);
            if (had != null && !had.equals(body)) return 409;
            return sent.size() == 1 ? 502 : 200;
        }).when(account).sendVisibleLabelRecord(any(), anyMap());
        service.rememberTerms("v1");
        service.answer(true, "v1");
        service.answer(false, "v1");
        send();
        assertEquals(2, service.outbox().size());
        send();
        assertEquals(List.of("off", "off", "on"), answers());
        assertEquals(sent.get(0), sent.get(1));
        assertEquals(List.of("off", "on"), site.values().stream().map(m -> m.get("answer")).toList());
        assertTrue(service.outbox().isEmpty());
    }

    @Test
    @DisplayName("送不出去时先停十分钟，不反复敲官网；被拒的 Key 不再试")
    void aFailurePauses() {
        service.rememberTerms("v1");
        service.answer(true, "v1");
        status = 401;
        var sender = new VisibleLabelRecordSender(service, account, settings);
        sender.run();
        sender.run();
        org.springframework.test.util.ReflectionTestUtils.setField(sender, "notBefore", java.time.Instant.MIN);
        sender.run();
        assertEquals(1, sent.size());
    }

    @Test
    @DisplayName("换了账户不拿别人的 Key 送，换回来再送")
    void anAnswerGoesOnlyWithItsOwnKey() {
        service.rememberTerms("v1");
        service.answer(true, "v1");
        connected = "acct-b";
        send();
        connected = null;
        send();
        assertTrue(sent.isEmpty());
        connected = "acct-a";
        send();
        assertEquals(List.of("key-acct-a"), keys);
    }

    @Test
    @DisplayName("取不到条款版本就用上次的；官网说没有就是没有")
    void theTermsVersionComesFromTheSite() {
        stored.put(VisibleLabelService.KEY_TERMS, "{\"version\":\"v1\",\"at\":\"2026-01-01T00:00:00Z\"}");
        terms = null;
        send();
        assertEquals("v1", service.termsVersion());
        terms = "";
        send();
        assertEquals("", service.termsVersion());
    }

    @Test
    @DisplayName("国际版、服务器和自建站一次都不连")
    void otherEditionsNeverConnect() {
        for (AigcFileLabels other : List.of(AigcTestLabels.international(dir),
                AigcTestLabels.of(false, "https://www.aiworkdeck.com", "cn", dir, true),
                AigcTestLabels.of(true, "https://self-hosted.example", "cn", dir, true))) {
            new VisibleLabelRecordSender(on(other), account, settings).run();
        }
        verifyNoInteractions(account);
    }
}
