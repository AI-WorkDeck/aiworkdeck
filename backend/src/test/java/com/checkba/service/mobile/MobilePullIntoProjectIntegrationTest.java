// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.AccountBinding;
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
        when(mobileBilling.balance("synthetic-" + suffix)).thenReturn(new MobileBillingClient.BalanceResult(
                500L, "CNY", subscription == null ? "free" : "paid", subscription));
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
