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
    @Autowired MobileBillingService mobileBillingService;
    @SpyBean MobileRelayBlobStore relayed;
    @MockBean TransferBillingClient billing;
    @MockBean MobileBillingClient mobileBilling;
    @MockBean WebTools webTools;
    @MockBean EmbeddingModel embeddingModel;
    @MockBean PluginRevocationService pluginRevocation;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** One synthetic account: signed in to the cloud, with a cloud project and one online desktop. */
    private record Account(long id, String session, String externalId, Project project, String deviceId) {}

    @BeforeEach
    void website() {
        when(billing.quote(anyString(), anyLong())).thenReturn(new TransferBillingClient.QuoteResult(2, 500L));
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenAnswer(call -> new TransferBillingClient.ChargeResult(2, "ledger-" + call.getArgument(3)));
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
        assertEquals("NO_CLOUD_SPACE", save(free, id).path("reason").asText(), "the user is told why, not that the refund failed");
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
