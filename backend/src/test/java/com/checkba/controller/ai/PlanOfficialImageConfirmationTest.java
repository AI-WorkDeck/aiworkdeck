// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.UserSessionService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.TodoListService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.own.OfficialImageConfirmation;
import com.checkba.service.ai.own.OfficialImagePermits;
import com.checkba.service.ai.own.OwnAiAccounts;
import com.checkba.service.ai.own.OwnAiProvider;
import com.checkba.service.ai.own.OwnAiRouting;
import com.checkba.service.ai.own.OwnAiSelection;
import com.checkba.service.ai.own.plan.PlanPrograms;
import com.checkba.service.ai.own.plan.PlanProvider;
import com.checkba.service.ai.subagent.SubAgentService;
import com.checkba.service.ai.tools.PptxMissingPagesService;
import com.checkba.service.ai.tools.PptxTools;
import com.checkba.service.ai.tools.ToolContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Verifies INTERFACE-PLANS.md §6 #6 (shared with INTERFACE.md §7):
 * both {@code chatgpt-plan} and {@code claude-plan} return {@code hasImageModel() == false},
 * prompt before whole-PPT / image-asset / retry-missing, call the Official AI channel 0 times
 * unless explicitly approved, reject replays/expiry/cancellation, and invalidate outstanding permits
 * whenever the plan signs out or switches accounts.
 */
class PlanOfficialImageConfirmationTest {

    private static final Long USER_ID = 77L;
    private static final Long PROJECT_ID = 200L;
    private static final String CONV_ID = "conv-plan-official-img";
    private static final String SESSION_ID = "sess-plan-official-img";

    private MutableClock clock;
    private Map<String, String> db;
    private OwnAiAccounts accounts;
    private PlanPrograms planPrograms;
    private OwnAiSelection selection;
    private OwnAiRouting routing;
    private OfficialImagePermits permits;

    private ChatModelFactory chatModelFactory;
    private PptxTools pptxToolsMock;
    private PptxMissingPagesService missingPagesMock;
    private ProjectMemberService memberService;
    private AiAgentController controller;

    private Object previousSessionService;
    private Object previousLocalIdentityService;

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        MutableClock(Instant init) { this.now = new AtomicReference<>(init); }
        void advance(Duration d) { now.updateAndGet(t -> t.plus(d)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now.get(); }
    }

    @BeforeEach
    void setUp() {
        LangText.reset();
        clock = new MutableClock(Instant.parse("2026-12-26T00:00:00Z"));
        db = new HashMap<>();
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(inv -> db.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        doAnswer(inv -> { db.put(inv.getArgument(0), inv.getArgument(1)); return null; }).when(settings).set(anyString(), anyString());

        accounts = new OwnAiAccounts();
        planPrograms = new PlanPrograms();
        installBothPlansReady();

        selection = new OwnAiSelection(accounts, settings, true, planPrograms, null);
        routing = new OwnAiRouting(accounts, selection, Map.of(), Duration.ofSeconds(10), planPrograms, null);
        permits = new OfficialImagePermits(clock, accounts, selection, planPrograms);

        chatModelFactory = mock(ChatModelFactory.class);
        pptxToolsMock = mock(PptxTools.class);
        missingPagesMock = mock(PptxMissingPagesService.class);
        memberService = mock(ProjectMemberService.class);
        ProjectAiMessageService messageService = mock(ProjectAiMessageService.class);
        ProjectFileAccessService fileAccess = mock(ProjectFileAccessService.class);

        when(memberService.hasWritePermission(PROJECT_ID, USER_ID)).thenReturn(true);
        when(fileAccess.isClient(PROJECT_ID, USER_ID)).thenReturn(false);
        when(messageService.canUseConversation(CONV_ID, USER_ID)).thenReturn(true);
        when(missingPagesMock.serviceProjectOf(PROJECT_ID, 888L)).thenReturn("svc-plan-888");

        previousSessionService = ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
        previousLocalIdentityService = ReflectionTestUtils.getField(AuthController.class, "staticLocalIdentityService");
        UserSessionService userSessionService = mock(UserSessionService.class);
        when(userSessionService.resolveUserId(SESSION_ID)).thenReturn(USER_ID);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", null);
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", userSessionService);

        controller = new AiAgentController(
                mock(SseEmitterService.class),
                mock(AgentOrchestrator.class),
                messageService,
                mock(BackgroundTaskService.class),
                pptxToolsMock,
                mock(TodoListService.class),
                mock(AgentRunStateService.class),
                memberService,
                mock(ClientCapabilityService.class),
                mock(SubAgentService.class),
                mock(AgentInboxService.class),
                chatModelFactory,
                fileAccess,
                mock(com.checkba.service.ai.ChatTurnGuard.class)
        );
        ReflectionTestUtils.setField(controller, "pptxMissingPagesService", missingPagesMock);
        ReflectionTestUtils.setField(controller, "taskExecutor", (Executor) Runnable::run);
        ReflectionTestUtils.setField(controller, "ownAiRouting", routing);
        ReflectionTestUtils.setField(controller, "officialImagePermits", permits);
    }

    @AfterEach
    void tearDown() {
        ToolContextHolder.clear();
        ProjectContextHolder.clear();
        OfficialImageConfirmation.withdrawReplay(CONV_ID);
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", previousSessionService);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", previousLocalIdentityService);
    }

    private void installBothPlansReady() {
        planPrograms.replaceAll(Map.of(
                PlanProvider.CHATGPT_PLAN, new PlanPrograms.ProgramInfo(
                        List.of("/opt/homebrew/bin/codex"), "/data/ai-plans/codex", "0.177.4", PlanPrograms.PlanState.OK),
                PlanProvider.CLAUDE_PLAN, new PlanPrograms.ProgramInfo(
                        List.of("/opt/homebrew/bin/claude"), "/data/ai-plans/claude", "2.1.355", PlanPrograms.PlanState.OK)
        ));
    }

    private AiAgentController.PptGenerationRequest deckReq(String topic, String permit) {
        AiAgentController.PptGenerationRequest r = new AiAgentController.PptGenerationRequest();
        r.setTopic(topic);
        r.setProjectId(PROJECT_ID);
        r.setParentId(0L);
        r.setFileName("plan-deck");
        r.setStyle("简约");
        r.setLanguage("zh");
        r.setConversationId(CONV_ID);
        r.setExportEditable(false);
        r.setOfficialPermit(permit);
        return r;
    }

    private AiAgentController.PptRetryRequest retryReq(Long fileId, String permit) {
        AiAgentController.PptRetryRequest r = new AiAgentController.PptRetryRequest();
        r.setConversationId(CONV_ID);
        r.setProjectId(PROJECT_ID);
        r.setFileId(fileId);
        r.setExportEditable(false);
        r.setLanguage("zh");
        r.setOfficialPermit(permit);
        return r;
    }

    @Test
    void bothSubscriptionPlansReportHasImageModelFalseAndPromptOnDeckAndImageTools() {
        assertFalse(OwnAiProvider.CHATGPT_PLAN.hasImageModel());
        assertFalse(OwnAiProvider.CLAUDE_PLAN.hasImageModel());
        assertFalse(OwnAiProvider.hasImageModel("chatgpt-plan"));
        assertFalse(OwnAiProvider.hasImageModel("claude-plan"));

        for (OwnAiProvider plan : List.of(OwnAiProvider.CHATGPT_PLAN, OwnAiProvider.CLAUDE_PLAN)) {
            selection.setActive(plan.id());
            assertTrue(OfficialImageConfirmation.isOwnAccountWithoutImage(routing), plan.id());
            assertTrue(OfficialImageConfirmation.requiresConfirmation(OfficialImageConfirmation.TOOL_PPTX_GENERATE, routing), plan.id());
            assertTrue(OfficialImageConfirmation.requiresConfirmation(OfficialImageConfirmation.TOOL_IMAGE_GENERATE, routing), plan.id());

            AskUserQuestion deckCard = OfficialImageConfirmation.question(
                    OfficialImageConfirmation.TOOL_PPTX_GENERATE, "{\"topic\":\"尽调报告\"}", plan.id(), "q-deck-" + plan.id());
            assertEquals(OfficialImageConfirmation.CONFIRM_KIND, deckCard.confirmKind());
            assertFalse(deckCard.allowOther());
            assertEquals(3, deckCard.options().size(), "Deck card must have 3 choices");

            AskUserQuestion imageCard = OfficialImageConfirmation.question(
                    OfficialImageConfirmation.TOOL_IMAGE_GENERATE, "{\"prompt\":\"架构图\"}", plan.id(), "q-img-" + plan.id());
            assertEquals(OfficialImageConfirmation.CONFIRM_KIND, imageCard.confirmKind());
            assertFalse(imageCard.allowOther());
            assertEquals(2, imageCard.options().size(), "Image card must have 2 choices (no slide-by-slide)");
        }
    }

    @Test
    void deckFlowOnBothPlansCallsOfficialZeroTimesWithoutConsentAndInvalidatesOnSignOutOrRelogin() {
        for (OwnAiProvider plan : List.of(OwnAiProvider.CHATGPT_PLAN, OwnAiProvider.CLAUDE_PLAN)) {
            installBothPlansReady();
            clearInvocations(chatModelFactory, pptxToolsMock);
            selection.setActive(plan.id());

            // 1. No consent (missing permit / closed dialog / cancelled) -> 409, 0 official calls
            ResponseEntity<?> noPermit = controller.performPptGeneration(deckReq("融资方案", null), SESSION_ID);
            assertEquals(409, noPermit.getStatusCode().value());
            assertEquals(OfficialImageConfirmation.REASON_OFFICIAL_PERMIT_INVALID, ((Map<?, ?>) noPermit.getBody()).get("reason"));
            verify(chatModelFactory, times(0)).ensurePaidAccess(any());
            verify(pptxToolsMock, times(0)).performPptGenerationWithProgress(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

            // 2. Expired permit (30 min timeout) -> 409, 0 official calls
            OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                    USER_ID, PROJECT_ID, CONV_ID, plan.id(), "融资方案", 0L, "plan-deck", "简约", "zh");
            String expiredPermit = permits.issue(scope);
            clock.advance(Duration.ofMinutes(31));
            ResponseEntity<?> expiredResp = controller.performPptGeneration(deckReq("融资方案", expiredPermit), SESSION_ID);
            assertEquals(409, expiredResp.getStatusCode().value());
            verify(chatModelFactory, times(0)).ensurePaidAccess(any());

            // 3. Plan signs out -> previously issued permit is invalidated immediately (0 official calls)
            String signedOutPermit = permits.issue(scope);
            PlanProvider pp = plan.toPlanProvider().orElseThrow();
            PlanProvider otherPp = (pp == PlanProvider.CHATGPT_PLAN) ? PlanProvider.CLAUDE_PLAN : PlanProvider.CHATGPT_PLAN;
            String otherPlanPermit = permits.issue(OfficialImagePermits.Scope.forDeck(
                    USER_ID, PROJECT_ID, CONV_ID, otherPp.id(), "另一份", 0L, "plan-deck", "简约", "zh"));

            PlanPrograms.ProgramInfo unchangedOther = planPrograms.find(otherPp).orElseThrow();
            planPrograms.replaceAll(Map.of(
                    pp, new PlanPrograms.ProgramInfo(List.of("/opt/homebrew/bin/cli"), "/data/h", "1.0.0", PlanPrograms.PlanState.SIGNED_OUT),
                    otherPp, unchangedOther
            ));
            ResponseEntity<?> afterSignOut = controller.performPptGeneration(deckReq("融资方案", signedOutPermit), SESSION_ID);
            assertEquals(409, afterSignOut.getStatusCode().value(), "Sign-out must invalidate prior permit for " + plan.id());
            verify(chatModelFactory, times(0)).ensurePaidAccess(any());
            // Other plan's permit must remain unaffected
            assertTrue(permits.consume(otherPlanPermit, OfficialImagePermits.Scope.forDeck(
                    USER_ID, PROJECT_ID, CONV_ID, otherPp.id(), "另一份", 0L, "plan-deck", "简约", "zh")));

            // 4. Plan switches account / re-logs in (restart:[provider]) -> prior permit invalidated (0 official calls)
            installBothPlansReady();
            String reloginPermit = permits.issue(scope);
            planPrograms.replaceAll(planPrograms.snapshot(), Set.of(pp));
            ResponseEntity<?> afterRelogin = controller.performPptGeneration(deckReq("融资方案", reloginPermit), SESSION_ID);
            assertEquals(409, afterRelogin.getStatusCode().value(), "Re-login/restart must invalidate prior permit for " + plan.id());
            verify(chatModelFactory, times(0)).ensurePaidAccess(any());

            // 5. Valid approval -> official called EXACTLY ONCE; replay calls 0 additional times; active stays on plan
            AtomicBoolean sawOfficialAuth = new AtomicBoolean(false);
            when(pptxToolsMock.performPptGenerationWithProgress(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                    .thenAnswer(inv -> {
                        sawOfficialAuth.set(OfficialImagePermits.isOfficialAuthorizedOnThread());
                        return "PPTX OK";
                    });
            String validPermit = permits.issue(scope);
            ResponseEntity<?> ok = controller.performPptGeneration(deckReq("融资方案", validPermit), SESSION_ID);
            assertEquals(200, ok.getStatusCode().value());
            assertTrue(sawOfficialAuth.get());
            assertEquals(plan.id(), db.get(OwnAiSelection.KEY_ACTIVE));
            verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
            verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());

            // Replay same permit -> 409, still only 1 call total
            ResponseEntity<?> replay = controller.performPptGeneration(deckReq("融资方案", validPermit), SESSION_ID);
            assertEquals(409, replay.getStatusCode().value());
            verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
            verify(pptxToolsMock, times(1)).performPptGenerationWithProgress(
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean());
        }
    }

    @Test
    void retryMissingPagesPromptsFirstCallsOfficialZeroTimesWithoutConsentAndOnceWithPermitOnBothPlans() {
        for (OwnAiProvider plan : List.of(OwnAiProvider.CHATGPT_PLAN, OwnAiProvider.CLAUDE_PLAN)) {
            installBothPlansReady();
            clearInvocations(chatModelFactory, missingPagesMock);
            selection.setActive(plan.id());

            // 1. First POST without permit -> 409 official_image_required + fresh permit + provider=plan.id(), 0 official calls
            ResponseEntity<?> first = controller.retryMissingPptPages(retryReq(888L, null), SESSION_ID);
            assertEquals(409, first.getStatusCode().value());
            Map<?, ?> body = (Map<?, ?>) first.getBody();
            assertEquals(OfficialImageConfirmation.REASON_OFFICIAL_IMAGE_REQUIRED, body.get("reason"));
            assertEquals(plan.id(), body.get("provider"));
            String issuedPermit = (String) body.get("officialPermit");
            assertNotNull(issuedPermit);
            assertFalse(issuedPermit.isBlank());
            verify(chatModelFactory, times(0)).ensurePaidAccess(any());
            verify(missingPagesMock, times(0)).retry(any(), any(), any(), any(), anyBoolean(), any());

            // 2. If plan restarts/re-logs in before user confirms -> issued permit is dead (0 official calls)
            PlanProvider pp = plan.toPlanProvider().orElseThrow();
            planPrograms.replaceAll(planPrograms.snapshot(), Set.of(pp));
            ResponseEntity<?> afterRestart = controller.retryMissingPptPages(retryReq(888L, issuedPermit), SESSION_ID);
            assertEquals(409, afterRestart.getStatusCode().value());
            assertEquals(OfficialImageConfirmation.REASON_OFFICIAL_PERMIT_INVALID, ((Map<?, ?>) afterRestart.getBody()).get("reason"));
            verify(chatModelFactory, times(0)).ensurePaidAccess(any());
            verify(missingPagesMock, times(0)).retry(any(), any(), any(), any(), anyBoolean(), any());

            // 3. Fresh first POST -> user confirms and re-POSTs with permit -> official called EXACTLY ONCE
            ResponseEntity<?> secondPrompt = controller.retryMissingPptPages(retryReq(888L, null), SESSION_ID);
            assertEquals(409, secondPrompt.getStatusCode().value());
            String validPermit = (String) ((Map<?, ?>) secondPrompt.getBody()).get("officialPermit");

            AtomicBoolean sawOfficialFlag = new AtomicBoolean(false);
            when(missingPagesMock.retry(eq(PROJECT_ID), eq(888L), eq(CONV_ID), eq(USER_ID), eq(false), eq("zh")))
                    .thenAnswer(inv -> {
                        sawOfficialFlag.set(OfficialImagePermits.isOfficialAuthorizedOnThread());
                        return "OK";
                    });

            ResponseEntity<?> ok = controller.retryMissingPptPages(retryReq(888L, validPermit), SESSION_ID);
            assertEquals(200, ok.getStatusCode().value());
            assertTrue(sawOfficialFlag.get());
            verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
            verify(missingPagesMock, times(1)).retry(eq(PROJECT_ID), eq(888L), eq(CONV_ID), eq(USER_ID), eq(false), eq("zh"));

            // 4. Replay same permit -> 409 official_permit_invalid, 0 additional official calls
            ResponseEntity<?> replay = controller.retryMissingPptPages(retryReq(888L, validPermit), SESSION_ID);
            assertEquals(409, replay.getStatusCode().value());
            assertEquals(OfficialImageConfirmation.REASON_OFFICIAL_PERMIT_INVALID, ((Map<?, ?>) replay.getBody()).get("reason"));
            verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);
            verify(missingPagesMock, times(1)).retry(any(), any(), any(), any(), anyBoolean(), any());
        }
    }

    @Test
    void planPermitInvalidationOrderingRecheckAndApiKeyIsolation() {
        when(pptxToolsMock.performPptGenerationWithProgress(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn("PPTX OK");

        for (OwnAiProvider plan : List.of(OwnAiProvider.CHATGPT_PLAN, OwnAiProvider.CLAUDE_PLAN)) {
            installBothPlansReady();
            clearInvocations(chatModelFactory, pptxToolsMock);
            selection.setActive(plan.id());
            PlanProvider pp = plan.toPlanProvider().orElseThrow();
            PlanProvider otherPp = (pp == PlanProvider.CHATGPT_PLAN) ? PlanProvider.CLAUDE_PLAN : PlanProvider.CHATGPT_PLAN;
            OfficialImagePermits.Scope scope = OfficialImagePermits.Scope.forDeck(
                    USER_ID, PROJECT_ID, CONV_ID, plan.id(), "并购尽调", 0L, "plan-deck", "简约", "zh");

            // 1. Re-login / switching user (restart:[pp]) invalidates BOTH permit (409) AND staged replay approval
            String reloginPermit = permits.issue(scope);
            OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.DECK, reloginPermit);
            planPrograms.replaceAll(planPrograms.snapshot(), Set.of(pp));
            assertNull(OfficialImageConfirmation.takeApprovedPermit(CONV_ID, OfficialImagePermits.Action.DECK),
                    "Unified invalidateProvider must withdraw staged replay for " + plan.id());
            ResponseEntity<?> afterRelogin = controller.performPptGeneration(deckReq("并购尽调", reloginPermit), SESSION_ID);
            assertEquals(409, afterRelogin.getStatusCode().value());
            assertEquals(OfficialImageConfirmation.REASON_OFFICIAL_PERMIT_INVALID, ((Map<?, ?>) afterRelogin.getBody()).get("reason"));
            verify(chatModelFactory, times(0)).ensurePaidAccess(any());

            // 2. Plan state change enforces revoke -> publish -> revoke ordering (old state observed first, new state second)
            List<PlanPrograms.PlanState> observedStates = new java.util.ArrayList<>();
            Runnable unregisterProbe = planPrograms.addProviderInvalidationListener(changed -> {
                if (changed == pp) {
                    observedStates.add(planPrograms.find(pp).map(PlanPrograms.ProgramInfo::state).orElse(null));
                }
            });
            try {
                // 2a. Recheck WITH state change (OK -> OUTDATED) revokes before/after publish and returns 409
                String outdatedPermit = permits.issue(scope);
                Map<PlanProvider, PlanPrograms.ProgramInfo> outdatedSnap = new java.util.EnumMap<>(planPrograms.snapshot());
                PlanPrograms.ProgramInfo prevInfo = outdatedSnap.get(pp);
                outdatedSnap.put(pp, new PlanPrograms.ProgramInfo(
                        prevInfo.command(), prevInfo.env(), prevInfo.batch(), prevInfo.home(),
                        "0.0.1", PlanPrograms.PlanState.OUTDATED));
                planPrograms.replaceAll(outdatedSnap, Set.of(), Set.of(pp));
                assertEquals(List.of(PlanPrograms.PlanState.OK, PlanPrograms.PlanState.OUTDATED), observedStates,
                        "Plan state change must run revoke -> publish -> revoke for " + plan.id());
                ResponseEntity<?> afterOutdated = controller.performPptGeneration(deckReq("并购尽调", outdatedPermit), SESSION_ID);
                assertEquals(409, afterOutdated.getStatusCode().value());
                verify(chatModelFactory, times(0)).ensurePaidAccess(any());

                // 2b. Removing/disabling the plan revokes before/after publish and returns 409
                installBothPlansReady();
                observedStates.clear();
                String removedPermit = permits.issue(scope);
                Map<PlanProvider, PlanPrograms.ProgramInfo> withoutPp = new java.util.EnumMap<>(planPrograms.snapshot());
                withoutPp.remove(pp);
                planPrograms.replaceAll(withoutPp);
                assertEquals(java.util.Arrays.asList(PlanPrograms.PlanState.OK, null), observedStates);
                ResponseEntity<?> afterRemoval = controller.performPptGeneration(deckReq("并购尽调", removedPermit), SESSION_ID);
                assertEquals(409, afterRemoval.getStatusCode().value());
                verify(chatModelFactory, times(0)).ensurePaidAccess(any());
            } finally {
                unregisterProbe.run();
            }

            // 3. Recheck that ONLY clears usage-limit record (unchanged ProgramInfo) MUST NOT invalidate active permit
            installBothPlansReady();
            planPrograms.recordUsageLimit(pp, null);
            String recheckKeepPermit = permits.issue(scope);
            planPrograms.replaceAll(planPrograms.snapshot(), Set.of(), Set.of(pp));
            assertFalse(planPrograms.usageLimitOf(pp).limited(), "Usage limit should be cleared by rechecked");
            ResponseEntity<?> afterRecheckKeep = controller.performPptGeneration(deckReq("并购尽调", recheckKeepPermit), SESSION_ID);
            assertEquals(200, afterRecheckKeep.getStatusCode().value(),
                    "Clearing usage limit via rechecked with unchanged plan state must preserve active permit");
            verify(chatModelFactory, times(1)).ensurePaidAccess(USER_ID);

            // 4. Saving, updating, or removing another API-key account MUST NOT invalidate active plan permit
            String apiKeyIsolatedPermit = permits.issue(scope);
            OfficialImageConfirmation.approveReplay(CONV_ID, OfficialImagePermits.Action.DECK, apiKeyIsolatedPermit);
            accounts.replaceAll(Map.of("deepseek", new OwnAiAccounts.Account("sk-ds-1", null)));
            accounts.replaceAll(Map.of(
                    "deepseek", new OwnAiAccounts.Account("sk-ds-2", null),
                    "openai", new OwnAiAccounts.Account("sk-oai-1", null)
            ));
            accounts.replaceAll(Map.of("deepseek", new OwnAiAccounts.Account("sk-ds-2", null)));
            assertEquals(apiKeyIsolatedPermit,
                    OfficialImageConfirmation.takeApprovedPermit(CONV_ID, OfficialImagePermits.Action.DECK),
                    "Saving/updating/removing API-key accounts must not withdraw plan staged replay");
            ResponseEntity<?> afterApiKeyEdits = controller.performPptGeneration(deckReq("并购尽调", apiKeyIsolatedPermit), SESSION_ID);
            assertEquals(200, afterApiKeyEdits.getStatusCode().value(),
                    "Saving another API-key account must not invalidate active plan permit for " + plan.id());
            verify(chatModelFactory, times(2)).ensurePaidAccess(USER_ID);

            // 5. Switching active account (plan -> deepseek -> plan) DOES revoke all old permits via OwnAiSelection
            String switchActivePermit = permits.issue(scope);
            selection.setActive("deepseek");
            selection.setActive(plan.id());
            ResponseEntity<?> afterActiveSwitch = controller.performPptGeneration(deckReq("并购尽调", switchActivePermit), SESSION_ID);
            assertEquals(409, afterActiveSwitch.getStatusCode().value(),
                    "Switching active account must revoke old permit even after switching back");
            verify(chatModelFactory, times(2)).ensurePaidAccess(USER_ID);
            assertNotNull(otherPp);
        }
    }
}
