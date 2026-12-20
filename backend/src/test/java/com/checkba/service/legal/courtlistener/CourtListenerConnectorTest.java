// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.legal.courtlistener;

import com.checkba.controller.AuthController;
import com.checkba.controller.ai.CourtListenerController;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.tools.CourtListenerTools;
import com.checkba.service.plugin.PluginCredentialStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CourtListenerConnectorTest {
    @TempDir Path dir;
    final ObjectMapper json = new ObjectMapper();
    final List<String> calls = new CopyOnWriteArrayList<>();
    final List<String> bodies = new CopyOnWriteArrayList<>();
    final Map<String, String> stored = new HashMap<>();
    HttpServer server;
    CourtListenerClient client;
    CourtListenerConnectorService service;
    AccountService account;
    volatile int responseStatus = 200;
    volatile String response = "{\"count\":1,\"results\":[]}";
    volatile long delay;
    static final String TOKEN = "synthetic-token-2564";
    static final String CLUSTER = """
            {"id":42,"case_name":"Acme Corp. v. Beacon Labs","court":"Synthetic Circuit",
            "date_filed":"2025-01-02","absolute_url":"/opinion/42/acme/",
            "citations":[{"volume":999,"reporter":"F.3d","page":"123"}],"sub_opinions":[73]}
            """;

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            calls.add(exchange.getRequestURI().toString());
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            assertEquals("Token " + TOKEN, exchange.getRequestHeaders().getFirst("Authorization"));
            try { if (delay > 0) Thread.sleep(delay); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            String payload = response;
            if (exchange.getRequestURI().getPath().endsWith("/opinions/73/")) payload = json.writeValueAsString(Map.of("id", 73, "plain_text", "Synthetic opinion. ".repeat(1000)));
            if (exchange.getRequestURI().getPath().endsWith("/dockets/81/")) payload = "{\"court_id\":\"ca9\"}";
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("Retry-After", "60");
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(responseStatus, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        client = new CourtListenerClient("http://127.0.0.1:" + server.getAddress().getPort(), 0);
        var settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> stored.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> { stored.put(i.getArgument(0), i.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());
        account = mock(AccountService.class);
        when(account.accountFingerprintOrNull()).thenReturn("synthetic-account");
        service = new CourtListenerConnectorService(settings, new PluginCredentialStore(settings, dir.resolve("key").toString()), account, client);
    }
    @AfterEach void stop() { server.stop(0); }
    String scope() { return (String) service.status(8L).get("scopeToken"); }
    void save(boolean enabled) { service.save(8L, new CourtListenerConnectorService.Update(TOKEN, enabled, false), scope()); }

    @Test void verifiesMatchesAmbiguityAbsenceAndRejectsInvalidResponses() throws Exception {
        response = "[{\"citation\":\"999 F.3d 123\",\"status\":200,\"normalized_citations\":[\"999 F.3d 123\"],\"clusters\":[" + CLUSTER + "]}]";
        var result = json.valueToTree(client.verifyCitations(TOKEN, "999 F.3d 123"));
        assertEquals("verified", result.at("/results/0/status").asText());
        assertEquals("Acme Corp. v. Beacon Labs", result.at("/results/0/caseName").asText());
        assertEquals("https://www.courtlistener.com/opinion/42/acme/", result.at("/results/0/url").asText());
        assertTrue(bodies.get(0).contains("text=999"));
        response = "[{\"citation\":\"999 F.3d 123\",\"status\":300,\"clusters\":[" + CLUSTER + "," + CLUSTER + "]}]";
        assertEquals("ambiguous", json.valueToTree(client.verifyCitations(TOKEN, "999 F.3d 123")).at("/results/0/status").asText());
        response = "[]";
        assertEquals("not_found", json.valueToTree(client.verifyCitations(TOKEN, "999 F.3d 123")).at("/results/0/status").asText());
        response = "[{\"citation\":\"999 F.3d 123\",\"status\":404,\"clusters\":[]}]";
        assertEquals("not_found", json.valueToTree(client.verifyCitations(TOKEN, "999 F.3d 123")).at("/results/0/status").asText());
        response = "{}";
        assertEquals("upstream_error", assertThrows(CourtListenerException.class, () -> client.verifyCitations(TOKEN, "999 F.3d 123")).code());
        response = "[{\"status\":429}]";
        assertEquals("rate_limited", assertThrows(CourtListenerException.class, () -> client.verifyCitations(TOKEN, "999 F.3d 123")).code());
    }

    @Test void followsDocketIdsForCourtMetadataWithoutFollowingExternalLinks() {
        String cluster = CLUSTER.replace("\"court\":\"Synthetic Circuit\"", "\"docket\":\"https://www.courtlistener.com/api/rest/v4/dockets/81/\"");
        response = "[{\"citation\":\"999 F.3d 123\",\"status\":200,\"clusters\":[" + cluster + "]}]";
        var result = json.valueToTree(client.verifyCitations(TOKEN, "999 F.3d 123"));
        assertEquals("ca9", result.at("/results/0/court").asText());
        assertEquals(2, calls.size());
        assertTrue(calls.get(1).startsWith("/api/rest/v4/dockets/81/"));
    }

    @Test void boundsSearchAndOpinionAndKeepsOfficialSourceLinks() throws Exception {
        String row = "{\"caseName\":\"Acme Corp. v. Beacon Labs\",\"citation\":[\"999 F.3d 123\"],\"absolute_url\":\"/opinion/42/acme/\",\"opinions\":[{\"id\":73,\"snippet\":\"<em>Synthetic</em> excerpt\"}]}";
        response = "{\"count\":30,\"results\":[" + String.join(",", Collections.nCopies(15, row)) + "]}";
        var result = json.valueToTree(client.searchCases(TOKEN, "contract", "ca9", "2025-01-01", null, 99));
        assertEquals(10, result.path("returnedCount").asInt());
        assertEquals("Synthetic excerpt", result.at("/results/0/snippet").asText());
        assertTrue(calls.get(0).contains("page_size=10"));
        response = CLUSTER;
        var opinion = client.getOpinion(TOKEN, 42L, null, 100);
        assertEquals(100, opinion.get("returnedChars"));
        assertEquals(true, opinion.get("truncated"));
        assertEquals(12000, client.getOpinion(TOKEN, 42L, null, Integer.MAX_VALUE).get("returnedChars"));
        assertEquals("", CourtListenerClient.normalizeCourtListenerUrl("https://example.org/opinion/42/"));
        assertThrows(CourtListenerException.class, () -> CourtListenerClient.validateBaseUrl("https://example.org", false));
    }

    @Test void transportErrorsStaySanitizedAndTimeoutIsBounded() {
        for (int status : List.of(401, 403, 429, 503, 302)) {
            responseStatus = status; response = TOKEN;
            var error = assertThrows(CourtListenerException.class, () -> client.testToken(TOKEN));
            assertFalse(error.toString().contains(TOKEN));
            assertEquals(status == 503 || status == 302 ? 502 : status, error.status());
        }
        responseStatus = 200; delay = 300;
        var quick = new CourtListenerClient("http://127.0.0.1:" + server.getAddress().getPort(), 0, Duration.ofMillis(50));
        assertEquals(504, assertThrows(CourtListenerException.class, () -> quick.testToken(TOKEN)).status());
    }

    @Test void disabledAndUnconfiguredHaveNoToolsOrNetworkEvenForDirectCalls() {
        var tools = new CourtListenerTools(service);
        var registry = new ToolRegistry(List.of(tools), new PluginService(), new ClientCapabilityService());
        registry.init();
        PlatformAiUserScope.run(8L, () -> {
            assertEquals(false, service.status(8L).get("enabled"));
            assertTrue(registry.getAllSpecifications().isEmpty());
            tools.courtlistener_verify_citation("999 F.3d 123");
            assertThrows(CourtListenerException.class, () -> service.testConnection(8L, scope()));
            save(false);
            assertTrue(registry.getAllSpecifications().isEmpty());
            tools.courtlistener_search_cases("contract", null, null, null, null);
            tools.courtlistener_get_opinion(42L, null, null);
            assertThrows(CourtListenerException.class, () -> service.testConnection(8L, scope()));
            assertTrue(calls.isEmpty());
            service.setEnabled(8L, true, scope());
            assertEquals(3, registry.getAllSpecifications().size());
            response = "[]";
            assertTrue(tools.courtlistener_verify_citation("999 F.3d 123").contains("not_found"));
            assertEquals(1, calls.size());
            service.setEnabled(8L, false, scope());
            assertTrue(registry.getAllSpecifications().isEmpty());
            tools.courtlistener_verify_citation("999 F.3d 123");
            assertEquals(1, calls.size());
        });
    }

    @Test void storesEncryptedTokenAndSeparatesOwnersAndClear() {
        save(true);
        assertFalse(stored.values().stream().anyMatch(v -> v.contains(TOKEN)));
        assertFalse(service.status(8L).toString().contains(TOKEN));
        assertFalse(new CourtListenerConnectorService.Update(TOKEN, true, false).toString().contains(TOKEN));
        PlatformAiUserScope.run(8L, () -> assertEquals(TOKEN, service.resolveActiveTokenForCurrentUser()));
        assertFalse(service.isAvailableForUser(9L));
        String oldScope = scope();
        when(account.accountFingerprintOrNull()).thenReturn("another-account");
        assertFalse(service.isAvailableForUser(8L));
        assertThrows(CourtListenerException.class, () -> service.save(8L, new CourtListenerConnectorService.Update(TOKEN, true, false), oldScope));
        when(account.accountFingerprintOrNull()).thenReturn("synthetic-account");
        service.clearToken(8L, oldScope);
        assertFalse(service.isAvailableForUser(8L));
        assertEquals(false, service.status(8L).get("configured"));
        assertTrue(stored.entrySet().stream().filter(e -> e.getKey().startsWith("plugin.credentials.")).allMatch(e -> e.getValue().isEmpty()));
    }

    @Test void restRoutesRequireAuthenticationAndScopeAndNeverEchoToken() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new CourtListenerController(service)).build();
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
            auth.when(() -> AuthController.getUserIdFromSession("fixture")).thenReturn(8L);
            mvc.perform(get("/api/connectors/courtlistener")).andExpect(status().isUnauthorized());
            var saved = mvc.perform(put("/api/connectors/courtlistener").header("X-Session-Id", "fixture")
                    .header("X-MCP-Scope", scope()).contentType("application/json")
                    .content(json.writeValueAsString(Map.of("token", TOKEN, "enabled", true))))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.configured").value(true)).andReturn().getResponse().getContentAsString();
            assertFalse(saved.contains(TOKEN));
            mvc.perform(post("/api/connectors/courtlistener/test").header("X-Session-Id", "fixture").header("X-MCP-Scope", scope()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.tested").value(true));
            responseStatus = 401;
            mvc.perform(post("/api/connectors/courtlistener/test").header("X-Session-Id", "fixture").header("X-MCP-Scope", scope()))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.errorCode").value("unauthorized"));
        }
    }
}
