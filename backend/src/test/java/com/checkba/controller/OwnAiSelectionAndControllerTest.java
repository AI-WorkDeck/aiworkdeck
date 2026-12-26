// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiProvider;
import com.checkba.service.ai.own.OwnAiSelection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OwnAiSelectionAndControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET_KEY = "sk-SUPER-SECRET-NEVER-IN-DB-OR-RESP";

    private OwnAiAccounts accounts;
    private Map<String, String> db;
    private SystemSettingService settings;
    private OwnAiSelection selection;
    private UserRepository userRepository;
    private AdminAccessService adminAccessService;
    private OwnAiController controller;
    private String adminSession;

    @BeforeEach
    void setUp() {
        accounts = new OwnAiAccounts();
        db = new HashMap<>();
        settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> {
            db.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(settings).set(anyString(), anyString());

        selection = new OwnAiSelection(accounts, settings, true);
        userRepository = mock(UserRepository.class);
        adminAccessService = mock(AdminAccessService.class);
        adminSession = "test-admin-session";
        controller = new OwnAiController(selection, userRepository, adminAccessService,
                sid -> adminSession.equals(sid) ? 991L : null);

        User admin = new User();
        admin.setId(991L);
        admin.setRole("ADMIN");
        when(userRepository.findById(991L)).thenReturn(Optional.of(admin));
        when(adminAccessService.isAdmin(admin)).thenReturn(true);
    }

    @Test
    void nonAdminIsRejectedWith403() {
        assertEquals(403, controller.status(null).getStatusCode().value());
        assertEquals(403, controller.status("invalid-session").getStatusCode().value());
        assertEquals(403, controller.setActive(null, new OwnAiController.ActiveRequest("deepseek")).getStatusCode().value());
        assertEquals(403, controller.setModels(null, "deepseek", new OwnAiController.ModelsRequest("deepseek-v4-pro", null)).getStatusCode().value());
    }

    @Test
    void everyPutReasonIsReturnedAccurately() throws Exception {
        // 1. not_ready before desktop hand-over
        ResponseEntity<Map<String, Object>> notReady = controller.setActive(
                adminSession, new OwnAiController.ActiveRequest("deepseek"));
        assertEquals(400, notReady.getStatusCode().value());
        assertEquals(1, notReady.getBody().get("code"));
        assertEquals(OwnAiSelection.REASON_NOT_READY, notReady.getBody().get("reason"));

        // GET reports ready: false and all 7 providers (5 API-key + 2 subscription plans)
        ResponseEntity<Map<String, Object>> initial = controller.status(adminSession);
        assertEquals(200, initial.getStatusCode().value());
        OwnAiSelection.Snapshot snap0 = (OwnAiSelection.Snapshot) initial.getBody().get("data");
        assertNull(snap0.active());
        assertFalse(snap0.ready());
        assertEquals(7, snap0.accounts().size());

        // Hand over accounts (with secret key for deepseek and local keyless custom)
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account(SECRET_KEY, null),
                "custom", new OwnAiAccounts.Account("", "http://127.0.0.1:11434/v1")
        ));

        // 2. unknown_provider
        assertEquals(OwnAiSelection.REASON_UNKNOWN_PROVIDER,
                controller.setActive(adminSession, new OwnAiController.ActiveRequest("gemini")).getBody().get("reason"));
        assertEquals(OwnAiSelection.REASON_UNKNOWN_PROVIDER,
                controller.setModels(adminSession, "gemini", new OwnAiController.ModelsRequest("m", null)).getBody().get("reason"));

        // 3. no_key (claude has no saved account)
        assertEquals(OwnAiSelection.REASON_NO_KEY,
                controller.setActive(adminSession, new OwnAiController.ActiveRequest("claude")).getBody().get("reason"));

        // 4. invalid_model
        assertEquals(OwnAiSelection.REASON_INVALID_MODEL,
                controller.setModels(adminSession, "deepseek", new OwnAiController.ModelsRequest("nonexistent-model", null)).getBody().get("reason"));
        assertEquals(OwnAiSelection.REASON_INVALID_MODEL,
                controller.setModels(adminSession, "claude", new OwnAiController.ModelsRequest("claude-opus-5-6", "bad-aux")).getBody().get("reason"));

        // 5. model_required (custom has no model yet, or empty model submitted)
        assertEquals(OwnAiSelection.REASON_MODEL_REQUIRED,
                controller.setActive(adminSession, new OwnAiController.ActiveRequest("custom")).getBody().get("reason"));
        assertEquals(OwnAiSelection.REASON_MODEL_REQUIRED,
                controller.setModels(adminSession, "custom", new OwnAiController.ModelsRequest("  ", null)).getBody().get("reason"));

        // Custom: set models first, then activate -> askOnly=true (local address) and auxModel defaults to model
        ResponseEntity<Map<String, Object>> customModels = controller.setModels(
                adminSession, "custom", new OwnAiController.ModelsRequest("qwen3:8b", ""));
        assertEquals(200, customModels.getStatusCode().value());
        ResponseEntity<Map<String, Object>> customActive = controller.setActive(
                adminSession, new OwnAiController.ActiveRequest("custom"));
        assertEquals(200, customActive.getStatusCode().value());
        OwnAiSelection.Snapshot customSnap = (OwnAiSelection.Snapshot) customActive.getBody().get("data");
        assertEquals("custom", customSnap.active());
        assertTrue(customSnap.ready());
        assertTrue(customSnap.accounts().get("custom").askOnly());
        assertEquals("qwen3:8b", customSnap.accounts().get("custom").model());
        assertEquals("qwen3:8b", customSnap.accounts().get("custom").auxModel());

        // Switch to deepseek
        ResponseEntity<Map<String, Object>> dsActive = controller.setActive(
                adminSession, new OwnAiController.ActiveRequest("deepseek"));
        assertEquals(200, dsActive.getStatusCode().value());
        String serialized = JSON.writeValueAsString(dsActive.getBody());
        assertFalse(serialized.contains(SECRET_KEY), "Response must never contain any API key");

        // Verify DB only contains ai.own.* keys and ZERO secret keys
        for (Map.Entry<String, String> entry : db.entrySet()) {
            assertTrue(entry.getKey().startsWith("ai.own."), "Unexpected DB key: " + entry.getKey());
            assertFalse(entry.getValue().contains(SECRET_KEY), "DB must never store any API key");
        }

        // Removing key keeps active unchanged (does NOT silently fall back to official)
        accounts.replaceAll(Map.of());
        assertEquals(Optional.of(OwnAiProvider.DEEPSEEK), selection.activeProvider());

        // Switching back to official (provider=null) always succeeds
        ResponseEntity<Map<String, Object>> backToOfficial = controller.setActive(
                adminSession, new OwnAiController.ActiveRequest(null));
        assertEquals(200, backToOfficial.getStatusCode().value());
        assertNull(((OwnAiSelection.Snapshot) backToOfficial.getBody().get("data")).active());
        assertTrue(selection.activeProvider().isEmpty());
    }

    @Test
    void serverModeNeverActivatesOwnAccount() {
        db.put(OwnAiSelection.KEY_ACTIVE, "deepseek");
        OwnAiSelection serverModeSelection = new OwnAiSelection(accounts, settings, false);
        assertTrue(serverModeSelection.activeProvider().isEmpty());
    }

    @Test
    void mf7_getStatusReportsUnknownActiveAndProblemInsteadOfOfficial() throws Exception {
        db.put(OwnAiSelection.KEY_ACTIVE, "future-plan");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        MvcResult result = mvc.perform(get("/api/ai/own-account")
                        .header("X-Session-Id", adminSession))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = JSON.readTree(result.getResponse().getContentAsString()).path("data");
        assertEquals("future-plan", data.path("active").asText());
        assertEquals(OwnAiSelection.REASON_UNKNOWN_PROVIDER, data.path("activeProblem").asText());
    }

    @Test
    void opt4_putActiveRejectsMissingBodyOrMissingProviderKey() throws Exception {
        accounts.replaceAll(Map.of("deepseek", new OwnAiAccounts.Account(SECRET_KEY, null)));
        selection.setActive("deepseek");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        MvcResult emptyBody = mvc.perform(put("/api/ai/own-account/active")
                        .header("X-Session-Id", adminSession)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertEquals(OwnAiSelection.REASON_UNKNOWN_PROVIDER,
                JSON.readTree(emptyBody.getResponse().getContentAsString()).path("reason").asText());
        assertEquals(Optional.of(OwnAiProvider.DEEPSEEK), selection.activeProvider());

        MvcResult missingKey = mvc.perform(put("/api/ai/own-account/active")
                        .header("X-Session-Id", adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertEquals(OwnAiSelection.REASON_UNKNOWN_PROVIDER,
                JSON.readTree(missingKey.getResponse().getContentAsString()).path("reason").asText());
        assertEquals(Optional.of(OwnAiProvider.DEEPSEEK), selection.activeProvider());

        // A blank id is a mistake, not "Official AI": it must not change who pays.
        for (String blank : new String[]{"", "  "}) {
            mvc.perform(put("/api/ai/own-account/active")
                            .header("X-Session-Id", adminSession)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"provider\":\"" + blank + "\"}"))
                    .andExpect(status().isBadRequest());
            assertEquals(Optional.of(OwnAiProvider.DEEPSEEK), selection.activeProvider());
        }

        mvc.perform(put("/api/ai/own-account/active")
                        .header("X-Session-Id", adminSession)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"provider\":null}"))
                .andExpect(status().isOk());
        assertTrue(selection.activeProvider().isEmpty());
    }
}
