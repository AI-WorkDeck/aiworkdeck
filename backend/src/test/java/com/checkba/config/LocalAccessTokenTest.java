// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import static org.junit.jupiter.api.Assertions.*;

class LocalAccessTokenTest {
    static final String TOKEN = "synthetic-launch-credential";
    static MockHttpServletRequest request(String method, String path, String token) {
        var r = new MockHttpServletRequest(method, path);
        r.setRemoteAddr("127.0.0.1"); r.setLocalPort(15269); r.setServerPort(15269);
        r.setServerName("127.0.0.1"); r.addHeader("Host", "127.0.0.1:15269");
        if (token != null) r.addHeader(LocalModeAccessFilter.TOKEN_HEADER, token);
        return r;
    }
    static void assertAdmission(LocalModeAccessFilter filter, MockHttpServletRequest request, boolean allowed) throws Exception {
        var response = new MockHttpServletResponse(); boolean[] reached = { false };
        filter.doFilter(request, response, (q, r) -> { reached[0] = true; r.getWriter().write("synthetic-canary"); });
        assertEquals(allowed ? 200 : 403, response.getStatus()); assertEquals(allowed, reached[0]);
        assertEquals(allowed, response.getContentAsString().contains("synthetic-canary"));
    }
    LocalModeAccessFilter filter() { return new LocalModeAccessFilter(true, "", false, TOKEN); }

    @Test void admissionErrorsUseTheLocaleCatalogBeforeMvcStarts() throws Exception {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var texts = mapper.readTree(getClass().getResourceAsStream("/i18n/local-access.json")).get("localAccessDenied");
        assertEquals(com.checkba.util.AppLocale.values().length, texts.size());
        for (var locale : com.checkba.util.AppLocale.values()) {
            var request = request("GET", "/api/projects/my", null);
            request.addHeader("X-App-Language", locale.code());
            var response = new MockHttpServletResponse();
            filter().doFilter(request, response, (q, r) -> fail("Unauthenticated request passed"));
            var body = mapper.readTree(response.getContentAsString());
            assertEquals("LOCAL_CREDENTIAL_REQUIRED", body.get("reason").asText());
            assertEquals("localAccessDenied", body.get("messageKey").asText());
            assertEquals(com.checkba.brand.BrandConfig.get().resolve(texts.get(locale.code()).asText(), locale.code()), body.get("message").asText());
            assertFalse(body.get("message").asText().isBlank());
        }
    }

    @Test void everyReadAndMutationRequiresTheLaunchCredential() throws Exception {
        for (String method : new String[]{"GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "TRACE"}) {
            for (String value : new String[]{null, "incorrect", TOKEN}) {
                assertAdmission(filter(), request(method, "/api/projects/1", value), TOKEN.equals(value));
            }
        }
    }
    @Test void unconfiguredLocalBackendFailsClosedAndServerModeIsUnchanged() throws Exception {
        assertAdmission(new LocalModeAccessFilter(true, "", false), request("GET", "/api/projects/my", null), false);
        var request = request("POST", "/api/projects", null); request.setRemoteAddr("203.0.113.1");
        request.addHeader("Origin", "https://evil.example"); request.addHeader("Forwarded", "for=203.0.113.1");
        assertAdmission(new LocalModeAccessFilter(false, "", false), request, true);
    }
    @Test void browserWritesReadsAndDnsRebindingAreRejectedEvenWithTheRightCredential() throws Exception {
        for (String method : new String[]{"GET", "POST", "OPTIONS"}) {
            var r = request(method, "/api/projects", TOKEN); r.addHeader("Origin", "https://evil.example");
            assertAdmission(filter(), r, false);
            r = request(method, "/api/projects", TOKEN); r.removeHeader("Host"); r.addHeader("Host", "evil.example:15269");
            assertAdmission(filter(), r, false);
        }
        var r = request("POST", "/api/projects", TOKEN); r.addHeader("Origin", "http://127.0.0.1:8181");
        assertAdmission(filter(), r, false);
        r = request("POST", "/api/projects", null); r.addHeader("Origin", "null");
        assertAdmission(filter(), r, false);
        r = request("POST", "/api/projects", TOKEN); r.addHeader("Origin", "null");
        assertAdmission(filter(), r, true);
    }
    @Test void oauthExceptionsAreExactGetRoutesOnly() throws Exception {
        for (String path : new String[]{"/api/mcp/oauth/callback", "/api/plugins/oauth/callback"}) {
            var r = request("GET", path, null); r.addHeader("Origin", "https://provider.example");
            assertAdmission(filter(), r, true); // Controller still validates one-use state.
            assertAdmission(filter(), request("POST", path, null), false);
            assertAdmission(filter(), request("GET", path + "/extra", null), false);
        }
    }
    @Test void officeWpsDeviceAndGitCredentialsMustActuallyResolve() throws Exception {
        var filter = filter(); filter.setDeviceVerifier(value -> value.equals("awdt_synthetic"));
        for (String token : new String[]{"awdt_invalid", "awdt_synthetic", "session-not-device"}) {
            var r = request("POST", "/api/files/1/upload", null); r.addHeader("X-Session-Id", token);
            r.addHeader("Origin", "https://addin.aiworkdeck.com");
            assertAdmission(filter, r, token.equals("awdt_synthetic"));
            r = request("POST", "/git/1.git/git-receive-pack", null);
            r.addHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(("user:" + token).getBytes(StandardCharsets.UTF_8)));
            assertAdmission(filter, r, token.equals("awdt_synthetic"));
        }
        var r = request("POST", "/api/auth/device-token/issue-local", null);
        assertAdmission(filter, r, false);
        filter.setDeviceVerifier(value -> false); // revoked
        r = request("GET", "/api/projects/my", null); r.addHeader("X-Session-Id", "awdt_synthetic");
        assertAdmission(filter, r, false);
    }
    @Test void mcpCredentialIsRestrictedToItsExactPostEndpoint() throws Exception {
        var filter = filter(); filter.setMcpVerifier(value -> value.equals("awdm_synthetic"));
        for (String path : new String[]{"/mcp", "/api/mcp-server/enable", "/api/projects/my"}) {
            var r = request("POST", path, null); r.addHeader("Authorization", "Bearer awdm_synthetic");
            assertAdmission(filter, r, path.equals("/mcp"));
        }
        var r = request("POST", "/mcp", null); r.addHeader("Authorization", "Bearer awdm_wrong");
        assertAdmission(filter, r, false);
    }
    @Test void planCredentialOpensOnlyThePlanToolEndpoint() throws Exception {
        String plan = com.checkba.service.ai.own.plan.PlanMcpEndpoint.PATH;
        var filter = filter(); filter.setMcpVerifier(value -> value.equals("awdm_synthetic"));
        filter.setPlanVerifier(value -> value.equals("plan_synthetic"));
        // GET 和 DELETE 也放行，由端点自己回 405；拦在门口官方程序会当成登录失效。
        for (String method : new String[]{"POST", "GET", "DELETE"}) {
            var r = request(method, plan, null); r.addHeader("Authorization", "Bearer plan_synthetic");
            assertAdmission(filter, r, true);
        }
        for (String path : new String[]{"/mcp", "/api/projects/my", plan + "/", plan + "/other"}) {
            var r = request("POST", path, null); r.addHeader("Authorization", "Bearer plan_synthetic");
            assertAdmission(filter, r, false);
        }
        for (String value : new String[]{"Bearer plan_wrong", "Bearer awdm_synthetic", "Bearer ", "plan_synthetic"}) {
            var r = request("POST", plan, null); r.addHeader("Authorization", value);
            assertAdmission(filter, r, false);
        }
        for (String origin : new String[]{"null", "https://evil.example"}) {
            var r = request("POST", plan, null); r.addHeader("Authorization", "Bearer plan_synthetic"); r.addHeader("Origin", origin);
            assertAdmission(filter, r, false);
        }
        assertAdmission(filter, request("POST", plan, null), false);
    }
    @Test void realDeviceResolverRejectsRevokedForeignProfileAndWrongCredentials() throws Exception {
        var repository = org.mockito.Mockito.mock(com.checkba.repository.DeviceTokenRepository.class);
        var records = new java.util.HashMap<String, com.checkba.model.entity.DeviceToken>();
        org.mockito.Mockito.when(repository.save(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            com.checkba.model.entity.DeviceToken record = call.getArgument(0);
            record.setId(1L); records.put(record.getTokenHash(), record); return record;
        });
        org.mockito.Mockito.when(repository.findByTokenHash(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(call -> java.util.Optional.ofNullable(records.get(call.getArgument(0))));
        org.mockito.Mockito.when(repository.findById(1L)).thenAnswer(call -> records.values().stream().findFirst());
        org.mockito.Mockito.when(repository.touchLastUsedIfActive(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> {
                    Long id = call.getArgument(0);
                    java.time.LocalDateTime ts = call.getArgument(1);
                    return records.values().stream()
                            .filter(t -> id.equals(t.getId()) && t.getRevokedAt() == null)
                            .findFirst()
                            .map(t -> { t.setLastUsedAt(ts); return 1; })
                            .orElse(0);
                });
        org.mockito.Mockito.doAnswer(call -> { records.clear(); return null; }).when(repository).delete(org.mockito.ArgumentMatchers.any());
        var service = new com.checkba.service.DeviceTokenService(repository);
        var issued = service.issue(42L, "Synthetic Office");
        var own = filter(); own.setDeviceTokens(service);
        var foreign = filter(); foreign.setDeviceTokens(new com.checkba.service.DeviceTokenService(
                org.mockito.Mockito.mock(com.checkba.repository.DeviceTokenRepository.class)));
        for (boolean git : new boolean[]{false, true}) {
            var r = request(git ? "POST" : "GET", git ? "/git/1.git/git-receive-pack" : "/api/projects/my", null);
            if (git) r.addHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(("user:" + issued.plaintext()).getBytes(StandardCharsets.UTF_8)));
            else r.addHeader("X-Session-Id", issued.plaintext());
            assertAdmission(own, r, true);
            assertAdmission(foreign, r, false);
        }
        assertEquals(42L, service.resolveUserId(issued.plaintext()));
        for (String path : new String[]{"/api/mcp-server/enable", "/api/auth/device-token/issue-local", "/api/projects/open-local", "/api/admin/config", "/api/local-core/projects/1/files/1/content", "/api/remote-access", "/api/remote-access/keep-awake", "/api/remote-access/pending/p1"}) {
            var r = request("POST", path, null); r.addHeader("X-Session-Id", issued.plaintext());
            assertAdmission(own, r, false);
        }
        service.revoke(7L, issued.id()); // A different application user cannot revoke the owner's token.
        assertNotNull(service.resolveUserId(issued.plaintext()));
        service.revoke(42L, issued.id());
        var r = request("GET", "/api/projects/my", null); r.addHeader("X-Session-Id", issued.plaintext());
        assertAdmission(own, r, false);
        com.checkba.controller.AuthController.registerDeviceTokenService(null);
    }

    @Test void realMcpVerifierRejectsForeignRotatedAndDisabledCredentials() throws Exception {
        var stored = new java.util.HashMap<String, String>();
        var settings = org.mockito.Mockito.mock(com.checkba.service.SystemSettingService.class);
        org.mockito.Mockito.when(settings.get(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(call -> stored.getOrDefault(call.getArgument(0), call.getArgument(1)));
        org.mockito.Mockito.doAnswer(call -> { stored.put(call.getArgument(0), call.getArgument(1)); return null; })
                .when(settings).set(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString());
        var service = new com.checkba.service.mcpserver.LocalMcpServerSettings(settings);
        var own = filter(); own.setMcpTokens(service);
        String token = service.enableAndIssueToken();
        var r = request("POST", "/mcp", null); r.addHeader("Authorization", "Bearer " + token);
        assertAdmission(own, r, true);
        assertAdmission(filter(), r, false); // Independent profile has no matching enabled digest.
        service.enableAndIssueToken(); assertAdmission(own, r, false);
        token = service.enableAndIssueToken();
        r = request("POST", "/mcp", null); r.addHeader("Authorization", "Bearer " + token);
        service.disable(); assertAdmission(own, r, false);
    }

    @Test void preflightNeverReachesAController() throws Exception {
        var r = request("OPTIONS", "/api/projects", null); r.addHeader("Origin", "https://addin.aiworkdeck.com");
        var response = new MockHttpServletResponse();
        filter().doFilter(r, response, (req, res) -> new CorsConfig.CorsPreflightFilter(java.util.Set.of(), false, true)
                .doFilter(req, res, (ignoredRequest, ignoredResponse) -> fail("Preflight must not run application handlers")));
        assertEquals(200, response.getStatus());
    }

}
