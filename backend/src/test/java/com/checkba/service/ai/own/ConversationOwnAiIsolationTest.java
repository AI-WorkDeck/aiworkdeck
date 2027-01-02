// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.controller.OwnAiController;
import com.checkba.model.entity.ConversationAiAccount;
import com.checkba.model.entity.User;
import com.checkba.repository.ConversationAiAccountRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.own.plan.PlanErrorReason;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies per-conversation own-AI account binding, cross-conversation / cross-matter isolation,
 * persistence, and #3216 M1 fail-closed enforcement (0.100.0 items 735 + 920).
 */
class ConversationOwnAiIsolationTest {

    private Map<String, String> settingsMap;
    private Map<String, ConversationAiAccount> dbMap;
    private OwnAiAccounts accounts;
    private PlanPrograms planPrograms;
    private OwnAiSelection selection;
    private OwnAiRouting routing;
    private ConversationAiAccountService service;

    @BeforeEach
    void setUp() {
        settingsMap = new ConcurrentHashMap<>();
        dbMap = new ConcurrentHashMap<>();

        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(inv ->
                settingsMap.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        org.mockito.Mockito.doAnswer(inv -> {
            settingsMap.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(settings).set(anyString(), anyString());

        ConversationAiAccountRepository repo = mock(ConversationAiAccountRepository.class);
        when(repo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(dbMap.get(inv.getArgument(0))));
        when(repo.save(any(ConversationAiAccount.class))).thenAnswer(inv -> {
            ConversationAiAccount entity = inv.getArgument(0);
            dbMap.put(entity.getConversationId(), entity);
            return entity;
        });
        org.mockito.Mockito.doAnswer(inv -> {
            dbMap.remove(inv.getArgument(0));
            return null;
        }).when(repo).deleteById(anyString());

        accounts = new OwnAiAccounts();
        accounts.replaceAll(Map.of(
                "deepseek", new OwnAiAccounts.Account("sk-deepseek-test", ""),
                "claude", new OwnAiAccounts.Account("sk-ant-test", "")
        ));

        planPrograms = mock(PlanPrograms.class);
        when(planPrograms.received()).thenReturn(true);
        when(planPrograms.unusableReason(PlanProvider.CLAUDE_PLAN)).thenReturn(Optional.empty());
        when(planPrograms.unusableReason(PlanProvider.CHATGPT_PLAN)).thenReturn(Optional.of(PlanErrorReason.SIGNED_OUT));
        when(planPrograms.usageLimitOf(any())).thenReturn(PlanPrograms.UsageLimitStatus.NONE);

        selection = new OwnAiSelection(accounts, settings, true, planPrograms, null);
        routing = new OwnAiRouting(accounts, selection, Map.of(), Duration.ofSeconds(30), planPrograms, null);
        service = new ConversationAiAccountService(repo, selection);
    }

    @Test
    void switchingConversationADoesNotAffectConversationBOrGlobalDefault() {
        // Global default is Official AI (empty)
        assertFalse(routing.active());

        // Bind Conversation A (Matter 1) to DeepSeek, Conversation B (Matter 1) to Official,
        // Conversation C (Matter 2) to Claude
        var viewA = service.setForConversation("conv-matter1-a", 1L, "deepseek");
        var viewB = service.setForConversation("conv-matter1-b", 1L, null);
        var viewC = service.setForConversation("conv-matter2-c", 1L, "claude");

        assertTrue(viewA.bound());
        assertEquals("deepseek", viewA.effectiveProvider());
        assertTrue(viewB.bound());
        assertNull(viewB.effectiveProvider());
        assertTrue(viewC.bound());
        assertEquals("claude", viewC.effectiveProvider());

        // Global default stays Official AI
        assertEquals("", selection.globalRawActive());
        assertFalse(routing.active());

        // Changing global default to Claude does not override explicitly bound Conversation A or B
        selection.setActive("claude");
        assertEquals("claude", selection.globalRawActive());

        OwnAiConversationScope.run(service.resolveBinding("conv-matter1-a"), () -> {
            assertTrue(routing.active());
            assertEquals("deepseek", routing.activeProviderId());
        });
        OwnAiConversationScope.run(service.resolveBinding("conv-matter1-b"), () -> {
            assertFalse(routing.active());
            assertEquals("", routing.activeProviderId());
        });
        // Unbound Conversation D inherits global default (claude)
        assertNull(service.resolveBinding("conv-unbound-d"));
        assertEquals("claude", routing.activeProviderId());
    }

    @Test
    void concurrentConversationsAcrossMattersStayStrictlyIsolatedAcrossThreads() throws Exception {
        service.setForConversation("conv-a", 1L, "deepseek");
        service.setForConversation("conv-b", 1L, null);
        service.setForConversation("conv-c", 1L, "claude");

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<String> fa = pool.submit(() -> OwnAiConversationScope.call(
                    service.resolveBinding("conv-a"),
                    () -> PlatformAiUserScope.call(1L, () -> {
                        try {
                            return PlatformAiUserScope.wrap(() -> routing.activeProviderId()).call();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    })));
            Future<String> fb = pool.submit(() -> OwnAiConversationScope.call(
                    service.resolveBinding("conv-b"),
                    () -> PlatformAiUserScope.call(1L, () -> {
                        try {
                            return PlatformAiUserScope.wrap(() -> routing.activeProviderId()).call();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    })));
            Future<String> fc = pool.submit(() -> OwnAiConversationScope.call(
                    service.resolveBinding("conv-c"),
                    () -> PlatformAiUserScope.call(1L, () -> {
                        try {
                            return PlatformAiUserScope.wrap(() -> routing.activeProviderId()).call();
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    })));

            assertEquals("deepseek", fa.get());
            assertEquals("", fb.get());
            assertEquals("claude", fc.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void failClosedWhenBoundAccountIsSignedOutOrKeyRemovedNeverFallsBackToOfficial() {
        // Bind conv-plan to claude-plan while healthy
        service.setForConversation("conv-plan", 1L, "claude-plan");
        // Bind conv-key to deepseek while healthy
        service.setForConversation("conv-key", 1L, "deepseek");
        // Bind conv-official to official
        service.setForConversation("conv-official", 1L, null);

        // Simulate M1 suspension / sign-out on claude-plan and key removal on deepseek
        when(planPrograms.unusableReason(PlanProvider.CLAUDE_PLAN)).thenReturn(Optional.of(PlanErrorReason.SIGNED_OUT));
        accounts.replaceAll(Map.of("claude", new OwnAiAccounts.Account("sk-ant-test", "")));

        // 1. Metadata view reports problem and does NOT silently switch to official
        var planView = service.getForConversation("conv-plan");
        assertEquals("claude-plan", planView.effectiveProvider());
        assertEquals(OwnAiSelection.REASON_SIGNED_OUT, planView.problem());

        var keyView = service.getForConversation("conv-key");
        assertEquals("deepseek", keyView.effectiveProvider());
        assertEquals(OwnAiSelection.REASON_NO_KEY, keyView.problem());

        // 2. Routing for conv-key fails closed with OwnAiException(NO_KEY), never falls back to official
        OwnAiConversationScope.run(service.resolveBinding("conv-key"), () -> {
            assertTrue(routing.active());
            OwnAiException ex = assertThrows(OwnAiException.class, () -> routing.streaming(null));
            assertEquals(OwnAiException.Reason.NO_KEY, ex.reason());
        });

        // 3. Routing for conv-plan fails closed with OwnAiException(NOT_READY/SIGNED_OUT), never falls back to official
        OwnAiConversationScope.run(service.resolveBinding("conv-plan"), () -> {
            assertTrue(routing.active());
            OwnAiException ex = assertThrows(OwnAiException.class, () -> routing.streaming(null));
            assertTrue(ex.reason() == OwnAiException.Reason.NOT_READY || ex.reason() == OwnAiException.Reason.SIGNED_OUT);
        });

        // 4. Attempting to bind a new conversation to a signed-out plan is rejected immediately
        OwnAiSelection.SelectionException selEx = assertThrows(OwnAiSelection.SelectionException.class,
                () -> service.setForConversation("conv-new", 1L, "chatgpt-plan"));
        assertEquals(OwnAiSelection.REASON_SIGNED_OUT, selEx.reason());

        // 5. Meanwhile conv-official stays unaffected
        OwnAiConversationScope.run(service.resolveBinding("conv-official"), () -> {
            assertFalse(routing.active());
        });
    }

    @Test
    void firstTurnRequestProviderPersistsAndSurvivesReload() {
        var binding = service.resolveOrBindForTurn("conv-fresh-1", 1L, "deepseek");
        assertNotNull(binding);
        assertEquals("deepseek", binding.providerId());

        // Persisted in DB and restored on reload
        var reloaded = service.getForConversation("conv-fresh-1");
        assertTrue(reloaded.bound());
        assertEquals("deepseek", reloaded.effectiveProvider());
        assertFalse(reloaded.inherited());

        // Fork preserves binding; delete removes it
        service.copyOnFork("conv-fresh-1", "conv-fork-1", 1L);
        assertEquals("deepseek", service.getForConversation("conv-fork-1").effectiveProvider());

        service.deleteForConversation("conv-fresh-1");
        assertFalse(service.getForConversation("conv-fresh-1").bound());
    }

    @Test
    void controllerEndpointsEnforceAuthAndPerConversationValidation() throws Exception {
        User admin = new User();
        admin.setId(1L);
        UserRepository userRepo = mock(UserRepository.class);
        when(userRepo.findById(1L)).thenReturn(Optional.of(admin));
        AdminAccessService adminAccess = mock(AdminAccessService.class);
        when(adminAccess.isAdmin(admin)).thenReturn(true);
        ProjectAiMessageService msgService = mock(ProjectAiMessageService.class);
        when(msgService.canUseConversation("conv-own", 1L)).thenReturn(true);
        when(msgService.canUseConversation("conv-other", 1L)).thenReturn(false);

        var ctor = OwnAiController.class.getDeclaredConstructor(
                OwnAiSelection.class, UserRepository.class, AdminAccessService.class, java.util.function.Function.class);
        ctor.setAccessible(true);
        OwnAiController controller = ctor.newInstance(selection, userRepo, adminAccess,
                (java.util.function.Function<String, Long>) s -> "sess-1".equals(s) ? 1L : null);
        var setter = OwnAiController.class.getDeclaredMethod(
                "setConversationAccountServicesForTest", ConversationAiAccountService.class, ProjectAiMessageService.class);
        setter.setAccessible(true);
        setter.invoke(controller, service, msgService);

        // Unauthorized conversation -> 403
        assertEquals(403, controller.conversationAccount("conv-other", "sess-1").getStatusCode().value());
        assertEquals(403, controller.setConversationAccount("conv-other", "sess-1", Map.of("provider", "deepseek")).getStatusCode().value());

        // Blank string provider -> 400 (must be explicit null for Official AI)
        assertEquals(400, controller.setConversationAccount("conv-own", "sess-1", Map.of("provider", "")).getStatusCode().value());

        // Valid switch to deepseek -> 200
        ResponseEntity<Map<String, Object>> putRes = controller.setConversationAccount("conv-own", "sess-1", Map.of("provider", "deepseek"));
        assertEquals(200, putRes.getStatusCode().value());

        // Switch to signed-out chatgpt-plan -> 400 signed_out
        ResponseEntity<Map<String, Object>> badPlan = controller.setConversationAccount("conv-own", "sess-1", Map.of("provider", "chatgpt-plan"));
        assertEquals(400, badPlan.getStatusCode().value());
        assertEquals(OwnAiSelection.REASON_SIGNED_OUT, badPlan.getBody().get("reason"));

        // Explicit null switches to Official AI -> 200
        java.util.Map<String, Object> officialBody = new java.util.HashMap<>();
        officialBody.put("provider", null);
        ResponseEntity<Map<String, Object>> officialRes = controller.setConversationAccount("conv-own", "sess-1", officialBody);
        assertEquals(200, officialRes.getStatusCode().value());
        var view = (ConversationAiAccountService.ConversationAccountView) officialRes.getBody().get("data");
        assertTrue(view.bound());
        assertNull(view.effectiveProvider());
    }
}
