// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.model.entity.CloudConnection;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.mobile.MobileRelayClientService;
import com.checkba.version.OfficialCloudService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 一次回答记到两台服务器；「不」在没连上时也当场算数（dev-board#2650）。 */
class CloudAiConsentServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> stored = new HashMap<>();
    private final List<String> calls = new ArrayList<>();
    private String cloud = "", files = "", cloudAt = "2026-12-01T00:00:00Z", filesAt = "2026-12-01T00:00:00Z";
    private boolean required = true, caseDown, cloudDown;
    private String switchTo;
    private AccountService account;
    private final CloudConnection connection = new CloudConnection();
    private CloudAiConsentService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> stored.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> stored.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        account = mock(AccountService.class);
        when(account.accountFingerprintOrNull()).thenReturn("fp-a");
        MobileRelayClientService relay = mock(MobileRelayClientService.class);
        when(relay.aiConsent(anyString(), any())).thenAnswer(i -> {
            if (cloudDown) throw new IllegalStateException("offline");
            if (switchTo != null) connectAs(switchTo);
            cloud = next("cloud", i.getArgument(0), cloud); return view(cloud, cloudAt); });
        OfficialCloudService official = mock(OfficialCloudService.class);
        connection.setServerUrl("https://case.example");
        connection.setDeviceToken("awdt_synthetic");
        connection.setAccountFingerprint("fp-a");
        when(official.connectOfficial(any())).thenReturn(connection);
        service = new CloudAiConsentService(relay, official, account, settings, mapper);
        service.transport = request -> {
            if (caseDown) throw new IllegalStateException("offline");
            files = next("case", request.method(), files);
            HttpResponse<String> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn(view(files, filesAt).toString());
            return response;
        };
    }

    private String next(String server, String method, String now) {
        calls.add(server + " " + method);
        return "POST".equals(method) ? "yes" : "DELETE".equals(method) ? "no" : now;
    }

    private JsonNode view(String answer, String at) {
        return mapper.createObjectNode().put("applies", true).put("answer", answer).put("answeredAt", answer.isEmpty() ? "" : at).put("cloud", !required || "yes".equals(answer) ? "ok" : "no".equals(answer) ? "blocked" : "ask");
    }

    @Test
    @DisplayName("没有回答过才问；一次回答两边都记；模型留在内地就不问")
    void oneAnswerForBothServers() {
        assertEquals(new CloudAiConsentService.Status("ask", ""), service.status(1L));
        assertEquals(new CloudAiConsentService.Status("ok", "yes"), service.answer(1L, true));
        assertEquals("yes", cloud);
        assertEquals("yes", files);
        assertEquals(new CloudAiConsentService.Status("blocked", "no"), service.answer(1L, false));
        assertEquals("no", files);
        cloud = files = "";
        required = false;
        assertEquals("ok", service.status(1L).state());
    }

    @Test
    void withoutAnAccountThereIsNothingToAsk() {
        when(account.accountFingerprintOrNull()).thenReturn(null);
        assertEquals(new CloudAiConsentService.Status("ok", ""), service.status(1L));
        assertThrows(IllegalStateException.class, () -> service.answer(1L, true));
    }

    @Test
    @DisplayName("只在一边答过（比如在插件里同意过）：另一边还要问；有一边说过不就按不算")
    void differentAnswers() {
        cloud = "yes";
        assertEquals(new CloudAiConsentService.Status("ask", ""), service.status(1L));
        files = "no";
        assertEquals(new CloudAiConsentService.Status("blocked", "no"), service.status(1L));
    }

    @Test
    @DisplayName("说「不」时案件库没连上：报告没记上，本机从此按「不」，下次自动补发；换了账户不替别人发")
    void aNoSurvivesAnOutage() {
        caseDown = true;
        assertThrows(IllegalStateException.class, () -> service.answer(1L, false));
        assertEquals(new CloudAiConsentService.Status("blocked", "no"), service.status(1L));
        connectAs("fp-b");
        caseDown = false;
        cloud = "";
        calls.clear();
        assertEquals("ask", service.status(1L).state());
        assertEquals(List.of("cloud GET", "case GET"), calls);
        assertEquals("yes", service.answer(1L, true).answer());   // the next person's yes does not erase the refusal
        connectAs("fp-a");
        assertEquals("no", service.status(1L).answer());
        assertEquals("no", files);
        assertEquals("", stored.get(CloudAiConsentService.KEY_PENDING_NO + "fp-a"));
    }

    @Test
    @DisplayName("同意没有两边都记上：不算同意")
    void anUnfinishedYesDoesNotCount() {
        caseDown = true;
        assertThrows(IllegalStateException.class, () -> service.answer(1L, true));
        caseDown = false;
        assertEquals(new CloudAiConsentService.Status("ask", ""), service.status(1L));
    }

    @Test
    @DisplayName("只是查：一台连不上就用另一台的；两台都连不上才报错")
    void oneServerIsEnoughToAsk() {
        caseDown = true;
        assertEquals("ask", service.status(1L).state());
    }

    @Test
    @DisplayName("手机上说的「不」转给案件库；更晚的同意不被旧的「不」盖掉；「同意」从不代转")
    void onlyALaterNoIsPassedOn() {
        cloud = "no";
        assertEquals("blocked", service.status(1L).state());
        assertEquals("no", files);
        cloud = "yes"; files = "no"; cloudAt = "2026-12-02T00:00:00Z";
        assertEquals("blocked", service.status(1L).state());
        assertEquals("yes", cloud, "the consent given in Word later stays");
        filesAt = "2026-12-03T00:00:00Z";
        service.status(1L);
        assertEquals("no", cloud);
        cloud = "yes"; files = "";
        assertEquals("ask", service.status(1L).state());
        assertEquals("", files);
    }

    private void connectAs(String fingerprint) {
        when(account.accountFingerprintOrNull()).thenReturn(fingerprint);
        connection.setAccountFingerprint(fingerprint);
    }

    @Test
    @DisplayName("回答到一半换了账户：不记到另一个人名下，也不拿两个人的回答拼")
    void anAnswerNeverReachesAnotherAccount() {
        switchTo = "fp-b";
        assertThrows(IllegalStateException.class, () -> service.answer(1L, true));
        assertEquals("", files);
        connectAs("fp-a");
        assertThrows(IllegalStateException.class, () -> service.status(1L));
    }

    @Test
    @DisplayName("看到了更新的「不」却转不过去：按「不」，并记下来，两台都连不上时也还是「不」")
    void aRefusalSeenButNotDeliveredStillBlocks() {
        cloud = "no"; cloudAt = "2026-12-05T00:00:00Z"; files = "yes";
        var deliver = service.transport;
        service.transport = request -> {
            if (!"GET".equals(request.method())) throw new IllegalStateException("offline");
            return deliver.apply(request);
        };
        assertEquals("blocked", service.status(1L).state());
        cloudDown = true; caseDown = true;
        assertEquals("blocked", service.status(1L).state());
    }

    @Test
    @DisplayName("补发「不」时换了账户：不写到后一个人名下，也不拿它回答后一个人")
    void aPendingRefusalIsNotCarriedToTheNextAccount() {
        caseDown = true;
        assertThrows(IllegalStateException.class, () -> service.answer(1L, false));
        caseDown = false;
        switchTo = "fp-b";
        files = "";
        assertThrows(IllegalStateException.class, () -> service.status(1L));
        assertEquals("", files);
        assertNull(stored.get(CloudAiConsentService.KEY_PENDING_NO + "fp-b"));
        assertEquals("1", stored.get(CloudAiConsentService.KEY_PENDING_NO + "fp-a"));
    }
}
