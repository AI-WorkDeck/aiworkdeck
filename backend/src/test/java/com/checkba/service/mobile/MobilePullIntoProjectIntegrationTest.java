// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.MobileTransferRequest;
import com.checkba.model.entity.Project;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.MobileTransferRequestRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.UserService;
import com.checkba.service.UserSessionService;
import com.checkba.service.ai.PluginRevocationService;
import com.checkba.service.ai.tools.WebTools;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The Office pane's pull: relay a file from the desktop, then save it into a cloud project. The subscription quota is
 * on, as in the cloud profile. Real controller, service, H2 and local blob store; the website's billing endpoints are
 * mocks, the desktop is played over its real HTTP endpoints. Synthetic accounts only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "security.local-mode=false",
        "storage.subscription-quota.enabled=true",
        "storage.postpaid.enabled=false",
        "mobile.relay.enabled=false",
        "mobile.relay.oss.enabled=false",
        "mobile.transfer.billing.base-url=http://127.0.0.1:1",
        "mobile.transfer.billing.secret=synthetic-test-only",
        "ai.account.base-url=http://127.0.0.1:1",
        "mobile.billing.base-url=http://127.0.0.1:1",
        "mobile.billing.secret=",
        "mobile.billing.recharge-enabled=false",
        "ai.packs.enabled=false",
        "ai.packs.auto-upgrade=false",
        "ai.plugins.registry-url=http://127.0.0.1:1/plugins",
        "ai.skills.registry-url=http://127.0.0.1:1/skills",
        "telemetry.enabled=false"
})
@ActiveProfiles("desktop")
@Import(MobileTransferLoopbackIntegrationTest.NoScheduledJobs.class)
class MobilePullIntoProjectIntegrationTest {
    private static final Path ROOT = temporaryRoot();
    private static final long GB = 1024L * 1024 * 1024;
    private static final byte[] CONTENT = "synthetic contract text".getBytes(StandardCharsets.UTF_8);

    @DynamicPropertySource
    static void isolatedStorage(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> "jdbc:h2:mem:pull-project-" + ROOT.getFileName()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1");
        properties.add("storage.local.root-path", () -> ROOT.resolve("storage").toString());
        properties.add("security.license.dir", () -> ROOT.resolve("license").toString());
        properties.add("ai.plugins.dir", () -> ROOT.resolve("plugins").toString());
        properties.add("ai.packs.dir", () -> ROOT.resolve("packs").toString());
        properties.add("ai.skills.dir", () -> ROOT.resolve("skills").toString());
        properties.add("ai.skills.builtin-dir", () -> ROOT.resolve("builtin-skills").toString());
        properties.add("ai.models.dir", () -> ROOT.resolve("models").toString());
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired AccountBindingRepository bindings;
    @Autowired ProjectRepository projects;
    @Autowired UserService users;
    @Autowired UserSessionService sessions;
    @Autowired ProjectFileService files;
    @Autowired MobileTransferRequestRepository transfers;
    @Autowired MobileTransferService transferService;
    @Autowired MobileRelayStoreService relayStore;
    @Autowired MobileBillingService mobileBillingService;
    @SpyBean MobileRelayBlobStore relayed;
    @SpyBean com.checkba.repository.UserRepository accountRows;
    @MockBean TransferBillingClient billing;
    @MockBean MobileBillingClient mobileBilling;
    @MockBean WebTools webTools;
    @MockBean EmbeddingModel embeddingModel;
    @MockBean PluginRevocationService pluginRevocation;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** One synthetic account: signed in to the cloud, with a cloud project and one online desktop. */
    private record Account(long id, String session, String externalId, Project project, String deviceId) {}

    /** The website's books for one test: a key charges once, a ledger entry is refunded once, as on the real website. */
    private static final class Website {
        long balance = 500;
        final java.util.List<String> entries = new java.util.ArrayList<>();
        private final Map<String, TransferBillingClient.ChargeResult> charged = new LinkedHashMap<>();
        private final java.util.Set<String> refunded = new java.util.HashSet<>();

        synchronized TransferBillingClient.ChargeResult charge(String key) {
            return charged.computeIfAbsent(key, k -> {
                balance -= 2;
                entries.add("charge");
                return new TransferBillingClient.ChargeResult(2, "ledger-" + k);
            });
        }

        synchronized void refund(String ledgerId) {
            assertTrue(charged.values().stream().anyMatch(c -> c.ledgerId().equals(ledgerId)), "refund of an unknown entry");
            if (!refunded.add(ledgerId)) return;
            balance += 2;
            entries.add("refund");
        }
    }

    private Website website;

    @BeforeEach
    void website() {
        transfers.deleteAll(); // the clean-up jobs look at every account's rows
        website = new Website();
        when(billing.quote(anyString(), anyLong())).thenReturn(new TransferBillingClient.QuoteResult(2, 500L));
        when(billing.charge(anyString(), anyLong(), anyString(), anyString())).thenAnswer(call -> website.charge(call.getArgument(2)));
        doAnswer(call -> { website.refund(call.getArgument(1)); return null; })
                .when(billing).refund(anyString(), anyString(), anyString());
    }

    @Test
    void freeAccountIsRefusedBeforeTheCharge() throws Exception {
        Account free = account(null);
        assertRefusedUncharged(free, "NO_CLOUD_SPACE");
    }

    @Test
    void expiredProIsRefusedBeforeTheCharge() throws Exception {
        Account expired = account(pro("2020-01-01T00:00:00Z", 3 * GB));
        assertRefusedUncharged(expired, "NO_CLOUD_SPACE");
    }

    @Test
    void fullProIsRefusedBeforeTheCharge() throws Exception {
        Account full = account(pro("2099-01-01T00:00:00Z", 10));
        assertRefusedUncharged(full, "QUOTA_FULL");
    }

    @Test
    void anUnknownFileSizeStillCannotSlipPastAnAccountWithoutSpace() throws Exception {
        Account free = account(null);
        Map<String, Object> body = pullBody(free, UUID.randomUUID().toString());
        body.put("fileSize", 0);
        assertEquals("NO_CLOUD_SPACE", json("POST", "/api/mobile/transfer/pull", free, body).path("reason").asText());
        verify(billing, never()).charge(anyString(), anyLong(), anyString(), anyString());
    }

    @Test
    void anAccountThatOnlyEverUsedTheDesktopIsToldItIsNotLinked() throws Exception {
        Account desktopOnly = account(null);
        bindings.delete(bindings.findByUserId(desktopOnly.id()).orElseThrow());
        assertTrue(quote(desktopOnly).path("message").asText().contains("not linked"));
        JsonNode refused = json("POST", "/api/mobile/transfer/pull", desktopOnly,
                pullBody(desktopOnly, UUID.randomUUID().toString()));
        assertEquals(1, refused.path("code").asInt());
        assertTrue(refused.path("message").asText().contains("not linked"), refused.toString());
        verify(billing, never()).charge(anyString(), anyLong(), anyString(), anyString());
        assertTrue(transfers.findByUserId(desktopOnly.id()).isEmpty());
    }

    @Test
    void anotherUsersProjectIsRefusedBeforeTheCharge() throws Exception {
        Account mine = account(pro("2099-01-01T00:00:00Z", 3 * GB));
        Account other = account(pro("2099-01-01T00:00:00Z", 3 * GB));
        Map<String, Object> body = pullBody(mine, UUID.randomUUID().toString());
        body.put("saveProjectId", other.project().getId());
        assertEquals(1, json("POST", "/api/mobile/transfer/pull", mine, body).path("code").asInt());
        verify(billing, never()).charge(anyString(), anyLong(), anyString(), anyString());
    }

    @Test
    void proWithSpaceIsChargedOnceAndTheFileLandsInTheProject() throws Exception {
        Account pro = account(pro("2099-01-01T00:00:00Z", 3 * GB));
        assertEquals(0, quote(pro).path("code").asInt());
        String requestId = UUID.randomUUID().toString();
        JsonNode created = json("POST", "/api/mobile/transfer/pull", pro, pullBody(pro, requestId));
        assertEquals(0, created.path("code").asInt(), created.toString());
        long id = created.path("id").asLong();
        assertEquals(0, upload(pro, id).path("code").asInt());
        JsonNode saved = json("POST", "/api/mobile/transfer/" + id + "/save-to-project", pro,
                Map.of("projectId", pro.project().getId()));
        assertEquals(0, saved.path("code").asInt(), saved.toString());
        assertArrayEquals(CONTENT, files.getFileBytes(saved.path("fileId").asLong()));
        verify(billing, times(1)).charge(pro.externalId(), CONTENT.length, "xfer-" + requestId, requestId);
        verify(billing, never()).refund(anyString(), anyString(), anyString());
    }

    /** The phone and the desktop take the bytes directly and keep nothing in the cloud: no plan needed. */
    @Test
    void aPullThatIsNotSavedInTheCloudStillWorksForAFreeAccount() throws Exception {
        Account free = account(null);
        Map<String, Object> body = pullBody(free, UUID.randomUUID().toString());
        body.remove("saveProjectId");
        long id = json("POST", "/api/mobile/transfer/pull", free, body).path("id").asLong();
        assertTrue(id > 0);
        assertEquals(0, upload(free, id).path("code").asInt());
        assertArrayEquals(CONTENT, send("GET", "/api/mobile/transfer/" + id + "/content", free, null, null).body());
    }

    // ---- the charge is already made when the save is refused: a pane that was open before the update, or space that ran out

    @Test
    void aSaveRefusedForLackOfSpaceIsRefundedAtOnceEvenFromAnOldPane() throws Exception {
        assertRefusedSaveIsRefunded(account(null), null, "NO_CLOUD_SPACE");
    }

    @Test
    void anExpiredPlanIsRefundedAtOnceEvenFromAnOldPane() throws Exception {
        assertRefusedSaveIsRefunded(account(pro("2020-01-01T00:00:00Z", 3 * GB)), null, "NO_CLOUD_SPACE");
    }

    @Test
    void spaceThatFillsUpBetweenTheCheckAndTheSaveIsRefundedAtOnce() throws Exception {
        assertRefusedSaveIsRefunded(account(pro("2099-01-01T00:00:00Z", 3 * GB)), pro("2099-01-01T00:00:00Z", 10), "QUOTA_FULL");
    }

    @Test
    void aFailedRefundIsRetriedLaterAndHappensOnce() throws Exception {
        Account free = account(null);
        long id = stagedByOldPane(free);
        doThrow(new TransferBillingClient.TransferBillingException(
                TransferBillingClient.TransferBillingException.Kind.UNAVAILABLE, "synthetic timeout"))
                .doNothing().when(billing).refund(anyString(), anyString(), anyString());
        assertStillProcessing(save(free, id));
        MobileTransferRequest closed = transfers.findById(id).orElseThrow();
        assertEquals("FAILED", closed.getStatus());
        assertNull(closed.getRefundedAt());
        transferService.cleanupExpired();
        assertNotNull(transfers.findById(id).orElseThrow().getRefundedAt());
        transferService.cleanupExpired();
        save(free, id);
        // the same website key both times: a first refund whose answer was lost is not paid twice
        verify(billing, times(2)).refund(free.externalId(), closed.getChargeLedgerId(), "xferrf-" + closed.getRequestId());
        verify(billing, times(2)).refund(anyString(), anyString(), anyString());
    }

    @Test
    void aRefundedPullCannotBeSavedForFreeButTheFileCanBePulledAgain() throws Exception {
        Account who = account(null);
        long id = stagedByOldPane(who);
        save(who, id);
        plan(who, pro("2099-01-01T00:00:00Z", 3 * GB));
        JsonNode again = save(who, id);
        assertEquals(1, again.path("code").asInt());
        assertTrue(again.path("message").asText().contains("Pull the file again"), again.toString());
        assertTrue(files.filesIncludingRecycled(who.project().getId()).isEmpty());
        assertEquals(1, mapper.readTree(send("GET", "/api/mobile/transfer/" + id + "/content", who, null, null).body()).path("code").asInt());

        long fresh = json("POST", "/api/mobile/transfer/pull", who, pullBody(who, UUID.randomUUID().toString())).path("id").asLong();
        assertNotEquals(id, fresh);
        upload(who, fresh);
        assertEquals(0, save(who, fresh).path("code").asInt());
        verify(billing, times(2)).charge(eq(who.externalId()), anyLong(), anyString(), anyString());
        verify(billing, times(1)).refund(anyString(), anyString(), anyString());
    }

    @Test
    void twoWindowsSavingTheSamePullGetOneFileAndNoRefund() throws Exception {
        // room for this file once: whoever checks after the first window's save finds the space full
        Account pro = account(pro("2099-01-01T00:00:00Z", CONTENT.length + 5));
        long id = stagedByOldPane(pro);
        JsonNode[] both = whileTheFirstWindowIsSaving(pro, id, () -> save(pro, id));
        assertEquals(0, both[0].path("code").asInt(), both[0].toString());
        assertEquals(both[0].path("fileId"), both[1].path("fileId"), both[1].toString());
        assertDeliveredOnceUnrefunded(pro, id);
    }

    @Test
    void spaceLostInTheMiddleOfASaveIsRefundedAndLeavesNothingBehind() throws Exception {
        Account pro = account(pro("2099-01-01T00:00:00Z", 3 * GB));
        long id = stagedByOldPane(pro);
        JsonNode[] both = whileTheFirstWindowIsSaving(pro, id, () -> {
            plan(pro, null);
            return save(pro, id);
        });
        assertEquals("NO_CLOUD_SPACE", both[0].path("reason").asText(), both[0].toString());
        assertEquals(1, both[1].path("code").asInt());
        assertEquals("FAILED", transfers.findById(id).orElseThrow().getStatus());
        verify(billing, times(1)).refund(anyString(), anyString(), anyString());
        assertTrue(files.filesIncludingRecycled(pro.project().getId()).isEmpty());
        Path folder = ROOT.resolve("storage").resolve("projects").resolve(String.valueOf(pro.project().getId()));
        if (Files.exists(folder)) {
            try (var left = Files.walk(folder)) {
                assertEquals(java.util.List.of(), left.filter(Files::isRegularFile).toList(), "no unregistered copy may stay");
            }
        }
    }

    @Test
    void aFailureReportedWhileAWindowIsSavingDoesNotRefundTheSavedFile() throws Exception {
        Account pro = account(pro("2099-01-01T00:00:00Z", 3 * GB));
        long id = stagedByOldPane(pro);
        JsonNode[] both = whileTheFirstWindowIsSaving(pro, id,
                () -> json("POST", "/api/mobile/transfer/" + id + "/fail", pro, Map.of("message", "x")));
        assertEquals(0, both[0].path("code").asInt(), both[0].toString());
        assertDeliveredOnceUnrefunded(pro, id);
    }

    @Test
    void twoWindowsRefusedAtTheSameTimeAreRefundedOnce() throws Exception {
        Account free = account(null);
        long id = stagedByOldPane(free);
        CompletableFuture<JsonNode> one = CompletableFuture.supplyAsync(() -> unchecked(() -> save(free, id)));
        CompletableFuture<JsonNode> two = CompletableFuture.supplyAsync(() -> unchecked(() -> save(free, id)));
        assertEquals(1, one.get(15, TimeUnit.SECONDS).path("code").asInt());
        assertEquals(1, two.get(15, TimeUnit.SECONDS).path("code").asInt());
        verify(billing, times(1)).refund(anyString(), anyString(), anyString());
        assertEquals("FAILED", transfers.findById(id).orElseThrow().getStatus());
    }

    // ---- a pane that was open before the update, request by request, checked against the balance and the entries

    @Test
    void oldPaneWithoutCloudSpaceEndsWithTheBalanceItStartedWith() throws Exception {
        assertOldPaneRefusedAtNoCost(account(null), "NO_CLOUD_SPACE");
    }

    @Test
    void oldPaneWithFullCloudSpaceEndsWithTheBalanceItStartedWith() throws Exception {
        assertOldPaneRefusedAtNoCost(account(pro("2099-01-01T00:00:00Z", 10)), "QUOTA_FULL");
    }

    /** Every request id is its own pull with its own charge; it is saved or, if left unsaved, refunded by the clean-up. */
    @Test
    void anOldPaneConfirmingTwiceGetsTwoPullsAndTheUnsavedOneIsRefunded() throws Exception {
        Account pro = account(pro("2099-01-01T00:00:00Z", 3 * GB));
        long saved = oldPaneConfirms(pro);
        long left = oldPaneConfirms(pro);
        assertNotEquals(saved, left);
        upload(pro, saved);
        upload(pro, left);
        assertEquals(0, oldPaneFinishes(pro, saved).path("code").asInt());
        assertEquals("DELIVERED", json("GET", "/api/mobile/transfer/" + saved, pro, null).path("transfer").path("status").asText());
        assertEquals("STAGED", json("GET", "/api/mobile/transfer/" + left, pro, null).path("transfer").path("status").asText());
        assertEquals(496, website.balance);
        for (long id : new long[] {saved, left}) {
            MobileTransferRequest row = transfers.findById(id).orElseThrow();
            row.setCreatedAt(LocalDateTime.now().minusDays(8)); // the clean-up goes by the day of the pull
            transfers.save(row);
        }
        transferService.cleanupExpired();
        transferService.cleanupExpired();
        assertEquals("EXPIRED", transfers.findById(left).orElseThrow().getStatus());
        assertEquals(498, website.balance);
        assertEquals(java.util.List.of("charge", "charge", "refund"), website.entries);
    }

    /** The phone and the desktop: each of two downloads of one file has its own copy, whatever the other does. */
    @Test
    void twoDirectDownloadsOfOneFileDoNotAffectEachOther() throws Exception {
        Account free = account(null);
        long one = stagedByOldPane(free);
        long two = stagedByOldPane(free);
        assertNotEquals(one, two);
        for (long id : new long[] {one, two}) {
            assertArrayEquals(CONTENT, send("GET", "/api/mobile/transfer/" + id + "/content", free, null, null).body());
            assertEquals(0, json("POST", "/api/mobile/transfer/" + id + "/ack", free, Map.of()).path("code").asInt());
            assertEquals("DELIVERED", json("GET", "/api/mobile/transfer/" + id, free, null).path("transfer").path("status").asText());
        }
    }

    // ---- the same request id again: a pane that got no answer sends the request once more

    @Test
    void theSameRequestIdIsOnePullEvenAfterTheFileWasSaved() throws Exception {
        Account pro = account(pro("2099-01-01T00:00:00Z", 2 * CONTENT.length + 5));
        String[] requestIds = {UUID.randomUUID().toString(), UUID.randomUUID().toString()};
        long[] ids = new long[2];
        for (int i = 0; i < 2; i++) ids[i] = json("POST", "/api/mobile/transfer/pull", pro, pullBody(pro, requestIds[i])).path("id").asLong();
        assertNotEquals(ids[0], ids[1]);
        for (int i = 0; i < 2; i++) {
            upload(pro, ids[i]);
            JsonNode saved = save(pro, ids[i]);
            assertEquals(0, saved.path("code").asInt(), saved.toString());
            // the space is used up by now: a pull already paid for is still recognised, not refused
            JsonNode again = json("POST", "/api/mobile/transfer/pull", pro, pullBody(pro, requestIds[i]));
            assertEquals(ids[i], again.path("id").asLong(), again.toString());
            assertEquals(saved.path("fileId"), save(pro, ids[i]).path("fileId"));
        }
        assertEquals(496, website.balance);
        assertEquals(java.util.List.of("charge", "charge"), website.entries);
    }

    /** The new pane says where it saves to; the old pane, the phone and the desktop do not. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theSameRequestIdArrivingTwiceAtOnceIsOnePullAndOneCharge(boolean saysWhere) throws Exception {
        Account pro = account(pro("2099-01-01T00:00:00Z", 3 * GB));
        CountDownLatch charging = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(call -> {
            charging.countDown();
            proceed.await(10, TimeUnit.SECONDS);
            return website.charge(call.getArgument(2));
        }).when(billing).charge(anyString(), anyLong(), anyString(), anyString());
        Map<String, Object> body = pullBody(pro, UUID.randomUUID().toString());
        if (!saysWhere) body.remove("saveProjectId");
        CompletableFuture<JsonNode> one = CompletableFuture.supplyAsync(() -> unchecked(() -> json("POST", "/api/mobile/transfer/pull", pro, body)));
        assertTrue(charging.await(10, TimeUnit.SECONDS));
        CompletableFuture<JsonNode> two = CompletableFuture.supplyAsync(() -> unchecked(() -> json("POST", "/api/mobile/transfer/pull", pro, body)));
        Thread.sleep(400);
        proceed.countDown();
        JsonNode first = one.get(15, TimeUnit.SECONDS);
        JsonNode second = two.get(15, TimeUnit.SECONDS);
        assertEquals(0, first.path("code").asInt(), first.toString());
        assertEquals(0, second.path("code").asInt(), second.toString());
        long id = first.path("id").asLong();
        assertEquals(id, second.path("id").asLong());
        assertEquals(1, transfers.findByUserId(pro.id()).size());
        upload(pro, id);
        assertEquals(0, save(pro, id).path("code").asInt());
        assertEquals(498, website.balance);
        assertEquals(java.util.List.of("charge"), website.entries);
        verify(billing, never()).refund(anyString(), anyString(), anyString());
    }

    // ---- one pull saved twice at once, refused both times

    @Test
    void theSecondRefusalWaitsForTheRefund() throws Exception {
        Account free = account(null);
        long id = stagedByOldPane(free);
        CountDownLatch refunding = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(call -> {
            refunding.countDown();
            proceed.await(10, TimeUnit.SECONDS);
            website.refund(call.getArgument(1));
            return null;
        }).when(billing).refund(anyString(), anyString(), anyString());
        CompletableFuture<JsonNode> first = CompletableFuture.supplyAsync(() -> unchecked(() -> save(free, id)));
        assertTrue(refunding.await(10, TimeUnit.SECONDS));
        CompletableFuture<Long> balanceAtSecondRefusal = CompletableFuture.supplyAsync(() -> unchecked(() -> {
            assertEquals(1, save(free, id).path("code").asInt());
            return website.balance;
        }));
        Thread.sleep(1000);
        assertFalse(balanceAtSecondRefusal.isDone(), "answered while the refund was still under way");
        // the wait holds no account lock: another request of this account goes through meanwhile
        assertEquals(1, json("POST", "/api/mobile/transfer/" + id + "/ack", free, Map.of()).path("code").asInt());
        assertFalse(balanceAtSecondRefusal.isDone());
        proceed.countDown();
        assertEquals(500, balanceAtSecondRefusal.get(15, TimeUnit.SECONDS));
        assertEquals("NO_CLOUD_SPACE", first.get(15, TimeUnit.SECONDS).path("reason").asText());
        assertEquals(java.util.List.of("charge", "refund"), website.entries);
    }

    @Test
    void whileTheRefundIsMissingASecondSaveSaysItIsBeingProcessed() throws Exception {
        Account free = account(null);
        long id = stagedByOldPane(free);
        doThrow(new TransferBillingClient.TransferBillingException(
                TransferBillingClient.TransferBillingException.Kind.UNAVAILABLE, "synthetic timeout"))
                .doAnswer(call -> { website.refund(call.getArgument(1)); return null; })
                .when(billing).refund(anyString(), anyString(), anyString());
        save(free, id);
        JsonNode second = save(free, id); // gives up waiting before this client's 15 seconds are over
        assertEquals(1, second.path("code").asInt());
        assertTrue(second.path("message").asText().contains("still being processed"), second.toString());
        assertEquals(498, website.balance);
        assertQuickRetryRefundsOnce(id);
        assertTrue(save(free, id).path("message").asText().contains("has ended"));
    }

    // ---- the refund does not go through at once

    @Test
    void aRefundCutOffByARestartIsMadeByTheNextQuickRetry() throws Exception {
        Account free = account(null);
        long id = stagedByOldPane(free);
        // an Error is caught nowhere on this path: like the process ending between closing the pull and refunding it
        doThrow(new StackOverflowError("synthetic")).doAnswer(call -> { website.refund(call.getArgument(1)); return null; })
                .when(billing).refund(anyString(), anyString(), anyString());
        send("POST", "/api/mobile/transfer/" + id + "/save-to-project", free, "application/json",
                mapper.writeValueAsBytes(Map.of("projectId", free.project().getId())));
        assertEquals("FAILED", transfers.findById(id).orElseThrow().getStatus());
        assertNull(transfers.findById(id).orElseThrow().getRefundedAt());
        assertEquals(498, website.balance);
        assertQuickRetryRefundsOnce(id);
    }

    @Test
    void aRefundTheWebsiteDidNotAnswerIsMadeByTheNextQuickRetry() throws Exception {
        Account free = account(null);
        long id = stagedByOldPane(free);
        doThrow(new TransferBillingClient.TransferBillingException(
                TransferBillingClient.TransferBillingException.Kind.UNAVAILABLE, "synthetic timeout"))
                .doAnswer(call -> { website.refund(call.getArgument(1)); return null; })
                .when(billing).refund(anyString(), anyString(), anyString());
        assertStillProcessing(save(free, id));
        assertEquals(498, website.balance);
        assertQuickRetryRefundsOnce(id);
    }

    // ---- the refused pull could not even be closed: the account lock was not to be had

    @Test
    void aRefusedPullThatCouldNotBeClosedIsClosedAndRefundedByTheNextQuickRetry() throws Exception {
        Account free = account(null);
        long id = refusedButNotClosed(free);
        String original = transfers.findById(id).orElseThrow().getStoragePath();
        assertEquals(498, website.balance);
        transferService.retryRecentRefunds();
        MobileTransferRequest closed = transfers.findById(id).orElseThrow();
        assertEquals("FAILED", closed.getStatus());
        assertNotNull(closed.getRefundedAt());
        assertFalse(relayed.exists(original), "the relayed original must go");
        assertEquals(500, website.balance);
        assertTrue(save(free, id).path("message").asText().contains("has ended"));
        transferService.retryRecentRefunds();
        MobileTransferRequest row = transfers.findById(id).orElseThrow();
        row.setCreatedAt(LocalDateTime.now().minusDays(8));
        transfers.save(row);
        transferService.cleanupExpired();
        assertEquals(500, website.balance);
        assertEquals(java.util.List.of("charge", "refund"), website.entries);
        verify(billing, times(1)).refund(anyString(), anyString(), anyString());
    }

    @Test
    void theQuickRetryLeavesAPullWaitingToBeSavedAlone() throws Exception {
        Account pro = account(pro("2099-01-01T00:00:00Z", 3 * GB));
        long id = stagedByOldPane(pro);
        lastTouched(id, LocalDateTime.now().minusHours(3));
        transferService.retryRecentRefunds();
        assertEquals("STAGED", transfers.findById(id).orElseThrow().getStatus());
        assertEquals(0, save(pro, id).path("code").asInt());
        assertDeliveredOnceUnrefunded(pro, id);
    }

    /** The harder case: it carries the mark of an earlier refusal, there is room now, and the retry runs mid-save. */
    @Test
    void theQuickRetryLeavesAPullBeingSavedAlone() throws Exception {
        Account pro = account(null);
        long id = refusedButNotClosed(pro);
        plan(pro, pro("2099-01-01T00:00:00Z", 3 * GB));
        JsonNode[] both = whileTheFirstWindowIsSaving(pro, id, () -> {
            transferService.retryRecentRefunds();
            return null;
        });
        assertEquals(0, both[0].path("code").asInt(), both[0].toString());
        assertDeliveredOnceUnrefunded(pro, id);
        assertEquals(498, website.balance);
    }

    @Test
    void theQuickRetryLeavesASavedPullAlone() throws Exception {
        Account pro = account(null);
        long id = refusedButNotClosed(pro);
        plan(pro, pro("2099-01-01T00:00:00Z", 3 * GB));
        assertEquals(0, save(pro, id).path("code").asInt());
        lastTouched(id, LocalDateTime.now().minusMinutes(2));
        transferService.retryRecentRefunds();
        assertDeliveredOnceUnrefunded(pro, id);
        assertEquals(498, website.balance);
    }

    /** A save refused for want of space while the account lock cannot be had for closing the pull. */
    private long refusedButNotClosed(Account who) throws Exception {
        long id = stagedByOldPane(who);
        doAnswer(call -> {
            if (java.util.Arrays.stream(Thread.currentThread().getStackTrace()).anyMatch(f -> f.getMethodName().equals("closeRefusedSave"))) {
                throw new org.springframework.dao.CannotAcquireLockException("synthetic lock timeout");
            }
            return accountRows.findById(who.id());
        }).when(accountRows).lockStorageOwner(who.id());
        JsonNode answer = save(who, id);
        reset(accountRows);
        assertStillProcessing(answer);
        assertEquals("STAGED", transfers.findById(id).orElseThrow().getStatus());
        return id;
    }

    private static void assertStillProcessing(JsonNode answer) {
        assertEquals(1, answer.path("code").asInt(), answer.toString());
        assertTrue(answer.path("message").asText().contains("still being processed"), answer.toString());
        assertTrue(answer.path("reason").asText("").isEmpty(), answer.toString());
    }

    private void assertQuickRetryRefundsOnce(long id) {
        transferService.retryRecentRefunds();
        assertEquals(498, website.balance, "just closed: the request itself may still be refunding");
        lastTouched(id, LocalDateTime.now().minusMinutes(2));
        transferService.retryRecentRefunds();
        assertEquals(500, website.balance);
        assertNotNull(transfers.findById(id).orElseThrow().getRefundedAt());
        transferService.retryRecentRefunds();
        lastTouched(id, LocalDateTime.now().minusDays(8));
        transferService.cleanupExpired();
        assertEquals(500, website.balance);
        assertEquals(java.util.List.of("charge", "refund"), website.entries);
        verify(billing, times(2)).refund(anyString(), anyString(), anyString());
    }

    private void lastTouched(long id, LocalDateTime at) {
        MobileTransferRequest row = transfers.findById(id).orElseThrow();
        row.setUpdatedAt(at);
        transfers.save(row);
    }

    private void assertOldPaneRefusedAtNoCost(Account who, String reason) throws Exception {
        long id = oldPaneConfirms(who);
        upload(who, id);
        JsonNode refused = oldPaneFinishes(who, id);
        assertEquals(1, refused.path("code").asInt(), refused.toString());
        assertEquals(reason, refused.path("reason").asText());
        assertEquals(500, website.balance, "refunded before the pane hears of the refusal");
        assertEquals(java.util.List.of("charge", "refund"), website.entries);
        lastTouched(id, LocalDateTime.now().minusDays(8));
        transferService.retryRecentRefunds();
        transferService.cleanupExpired();
        assertEquals(500, website.balance);
        verify(billing, times(1)).refund(anyString(), anyString(), anyString());
    }

    /** The old pane's quote and confirm: neither says where the file will be saved. */
    private long oldPaneConfirms(Account who) throws Exception {
        assertEquals(0, json("GET", "/api/mobile/transfer/quote?bytes=" + CONTENT.length, who, null).path("code").asInt());
        Map<String, Object> body = pullBody(who, UUID.randomUUID().toString());
        body.remove("saveProjectId");
        JsonNode created = json("POST", "/api/mobile/transfer/pull", who, body);
        assertEquals(0, created.path("code").asInt(), created.toString());
        return created.path("id").asLong();
    }

    /** The old pane's next poll, then its save. It goes on to the save only when the poll says STAGED. */
    private JsonNode oldPaneFinishes(Account who, long id) throws Exception {
        assertEquals("STAGED", json("GET", "/api/mobile/transfer/" + id, who, null).path("transfer").path("status").asText());
        return save(who, id);
    }

    private void assertRefusedSaveIsRefunded(Account who, Map<String, Object> planAtSave, String reason) throws Exception {
        long id = stagedByOldPane(who);
        String original = transfers.findById(id).orElseThrow().getStoragePath();
        if (planAtSave != null) plan(who, planAtSave);
        JsonNode refused = save(who, id);
        assertEquals(1, refused.path("code").asInt(), refused.toString());
        assertEquals(reason, refused.path("reason").asText());
        MobileTransferRequest closed = transfers.findById(id).orElseThrow();
        verify(billing, times(1)).refund(who.externalId(), closed.getChargeLedgerId(), "xferrf-" + closed.getRequestId());
        assertEquals("FAILED", closed.getStatus());
        assertNotNull(closed.getRefundedAt());
        assertNull(closed.getStoragePath());
        assertFalse(relayed.exists(original), "the relayed original must go");
        assertTrue(files.filesIncludingRecycled(who.project().getId()).isEmpty());
    }

    private void assertDeliveredOnceUnrefunded(Account who, long id) {
        MobileTransferRequest row = transfers.findById(id).orElseThrow();
        assertEquals("DELIVERED", row.getStatus());
        assertNull(row.getRefundedAt());
        verify(billing, never()).refund(anyString(), anyString(), anyString());
        assertEquals(1, files.filesIncludingRecycled(who.project().getId()).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).count());
    }

    /** Runs {@code other} while the first window's save has passed the space check and is about to copy the bytes. */
    private JsonNode[] whileTheFirstWindowIsSaving(Account who, long id, java.util.concurrent.Callable<JsonNode> other) throws Exception {
        CountDownLatch copying = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        doAnswer(call -> {
            copying.countDown();
            proceed.await(10, TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(relayed).open(anyString());
        CompletableFuture<JsonNode> first = CompletableFuture.supplyAsync(() -> unchecked(() -> save(who, id)));
        assertTrue(copying.await(10, TimeUnit.SECONDS));
        CompletableFuture<JsonNode> second = CompletableFuture.supplyAsync(() -> unchecked(other));
        Thread.sleep(400); // the second request is now either waiting for the first or, without a lock, already through
        proceed.countDown();
        return new JsonNode[] {first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)};
    }

    private static <T> T unchecked(java.util.concurrent.Callable<T> call) {
        try { return call.call(); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Charged and relayed the way a pane from before the update does it: nothing says where the file will be saved. */
    private long stagedByOldPane(Account who) throws Exception {
        Map<String, Object> body = pullBody(who, UUID.randomUUID().toString());
        body.remove("saveProjectId");
        long id = json("POST", "/api/mobile/transfer/pull", who, body).path("id").asLong();
        assertEquals(0, upload(who, id).path("code").asInt());
        return id;
    }

    private JsonNode save(Account who, long id) throws Exception {
        return json("POST", "/api/mobile/transfer/" + id + "/save-to-project", who, Map.of("projectId", who.project().getId()));
    }

    private void plan(Account who, Map<String, Object> subscription) {
        when(mobileBilling.balance(who.externalId())).thenReturn(new MobileBillingClient.BalanceResult(
                500L, "CNY", subscription == null ? "free" : "paid", subscription));
        mobileBillingService.invalidateBalance(who.id());
    }

    private void assertRefusedUncharged(Account who, String reason) throws Exception {
        assertEquals(reason, quote(who).path("reason").asText(), "the pane must learn it before offering the button");
        JsonNode refused = json("POST", "/api/mobile/transfer/pull", who, pullBody(who, UUID.randomUUID().toString()));
        assertEquals(1, refused.path("code").asInt(), refused.toString());
        assertEquals(reason, refused.path("reason").asText());
        verify(billing, never()).charge(anyString(), anyLong(), anyString(), anyString());
        assertTrue(transfers.findByUserId(who.id()).isEmpty(), "nothing may be relayed");
    }

    private JsonNode quote(Account who) throws Exception {
        return json("GET", "/api/mobile/transfer/quote?bytes=" + CONTENT.length + "&saveProjectId=" + who.project().getId(), who, null);
    }

    private static Map<String, Object> pro(String expiresAt, long bytes) {
        return Map.of("active", true, "expiresAt", expiresAt, "cloudStorageBytes", bytes);
    }

    private Account account(Map<String, Object> subscription) throws Exception {
        String suffix = UUID.randomUUID().toString();
        // registered through the services: the HTTP endpoint allows only ten new accounts an hour from one address
        long userId = users.register("pull-" + suffix, "synthetic-test-only", "Pull fixture").getId();
        String session = sessions.issue(userId);
        AccountBinding binding = new AccountBinding();
        binding.setUserId(userId);
        binding.setExternalAccountId("synthetic-" + suffix);
        binding.setCreatedAt(LocalDateTime.now());
        bindings.save(binding);
        Project project = new Project();
        project.setName("Synthetic matter");
        project.setProjectType("BLANK");
        project.setListedCompanyName("Synthetic matter");
        project.setTargetCompanyName("Synthetic matter");
        project.setUserId(userId);
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        project = projects.save(project);
        String deviceId = "desktop-" + suffix;
        Account ready = new Account(userId, session, "synthetic-" + suffix, project, deviceId);
        plan(ready, subscription);
        json("GET", "/api/mobile/transfer/commands?deviceId=" + deviceId, ready, null); // heartbeat
        relayStore.replaceDirectory(userId, deviceId, "Mac", List.of(new MobileRelayStoreService.DirEntry("7", "Synthetic matter")));
        return ready;
    }

    private Map<String, Object> pullBody(Account who, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deviceId", who.deviceId());
        body.put("projectKey", "7");
        body.put("remoteFileId", "42");
        body.put("fileName", "contract.docx");
        body.put("fileSize", CONTENT.length);
        body.put("requestId", requestId);
        body.put("saveProjectId", who.project().getId());
        return body;
    }

    private JsonNode upload(Account who, long id) throws Exception {
        String boundary = "awd-test";
        java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"f\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(CONTENT);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return mapper.readTree(send("POST", "/api/mobile/transfer/" + id + "/upload", who,
                "multipart/form-data; boundary=" + boundary, body.toByteArray()).body());
    }

    private JsonNode json(String method, String path, Account who, Map<String, ?> body) throws Exception {
        HttpResponse<byte[]> response = send(method, path, who, body == null ? null : "application/json",
                body == null ? null : mapper.writeValueAsBytes(body));
        assertEquals(200, response.statusCode(), () -> new String(response.body(), StandardCharsets.UTF_8));
        return mapper.readTree(response.body());
    }

    private HttpResponse<byte[]> send(String method, String path, Account who, String contentType, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(15)).header("X-App-Language", "en-US");
        if (who.session() != null) request.header("X-Session-Id", who.session());
        if (contentType != null) request.header("Content-Type", contentType);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static Path temporaryRoot() {
        try { return Files.createTempDirectory("awd-pull-project-"); }
        catch (IOException exception) { throw new java.io.UncheckedIOException(exception); }
    }
}
