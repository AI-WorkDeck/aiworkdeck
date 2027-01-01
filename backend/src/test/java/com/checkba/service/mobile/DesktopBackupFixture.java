// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.account.AccountService;
import com.checkba.storage.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.*;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#3025: a desktop as released up to 0.99.0 against the real cloud controllers, H2 and on-disk blobs over
 * loopback HTTP. All people, projects and files are made up; billing is a mock.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Here and not below: a subclass on PostgreSQL puts its own in its place.
        "spring.datasource.url=jdbc:h2:mem:desktop-backup;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "server.address=127.0.0.1", "security.local-mode=false", "security.admin.allow-all-users=false",
        "security.awdk-login-enabled=true", "security.platform-key-secret=synthetic-test-value",
        "mobile.relay.enabled=false", "mobile.relay.oss.enabled=false",
        "ai.account.base-url=http://127.0.0.1:1", "mobile.billing.base-url=http://127.0.0.1:1", "mobile.billing.secret=",
        "ai.packs.enabled=false", "ai.packs.auto-upgrade=false", "ai.plugins.registry-url=http://127.0.0.1:1/plugins",
        "ai.skills.registry-url=http://127.0.0.1:1/skills", "telemetry.enabled=false"
})
@ActiveProfiles("desktop")
@Import(MobileTransferLoopbackIntegrationTest.NoScheduledJobs.class)
abstract class DesktopBackupFixture {
    static final Path ROOT = root();

    @DynamicPropertySource
    static void isolated(DynamicPropertyRegistry properties) {
        for (String key : List.of("storage.local.root-path", "security.license.dir", "ai.plugins.dir", "ai.packs.dir",
                "ai.skills.dir", "ai.skills.builtin-dir", "ai.models.dir"))
            properties.add(key, () -> ROOT.resolve(key).toString());
    }

    @LocalServerPort int port;
    @Autowired ObjectMapper mapper;
    @Autowired UserService accounts;
    @Autowired UserRepository users;
    @Autowired UserSessionService sessions;
    @Autowired AccountBindingRepository bindings;
    @Autowired DeviceTokenService tokens;
    @Autowired MobileBackupService service;
    @Autowired CloudStorageQuotaService quota;
    @Autowired MobileFileBackupRepository backups;
    @Autowired MobileDeviceStateRepository deviceStates;
    @MockBean MobileBillingClient website;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<Desktop> desktops = new ArrayList<>();

    @BeforeEach void subscribed() {
        when(website.balance(anyString())).thenReturn(new MobileBillingClient.BalanceResult(0L, "CNY", "paid",
                Map.of("active", true, "expiresAt", "2030-01-01T00:00:00Z", "cloudStorageBytes", 3L << 30)));
        when(website.deleteAccount(anyString())).thenReturn(new MobileBillingClient.DeleteAccountResult(true, null, null));
    }

    @AfterEach void stop() { desktops.forEach(d -> d.worker.shutdown()); }

    /** One computer with one project whose files are all backed up. */
    final class Desktop {
        final long userId;
        final String session, device = "desktop-" + UUID.randomUUID();
        final Project project = new Project();
        final List<ProjectFile> tree = new ArrayList<>();
        final StorageService disk = mock(StorageService.class);
        final MobileRelayClientService worker;
        final Path home = ROOT.resolve(device);

        Desktop(int files) throws Exception {
            String name = "synthetic-" + UUID.randomUUID();
            userId = accounts.register(name, "synthetic-only", "Fixture").getId();
            session = sessions.issue(userId);
            AccountBinding binding = new AccountBinding();
            binding.setUserId(userId); binding.setExternalAccountId(name); binding.setCreatedAt(LocalDateTime.now());
            bindings.save(binding);
            project.setId(42L); project.setUid(UUID.randomUUID().toString()); project.setUserId(userId); project.setName("Synthetic");
            Files.createDirectories(home);
            mapper.writeValue(home.resolve("mobile-relay.json").toFile(), Map.of("deviceId", device,
                    "token", tokens.issue(userId, "Synthetic desktop").plaintext(), "accountFingerprint", "fixture", "serverUrl", url()));
            var projects = mock(ProjectRepository.class);
            when(projects.findByUserIdOrderByCreatedAtDesc(userId)).thenReturn(List.of(project));
            when(projects.findById(42L)).thenReturn(Optional.of(project));
            var fileService = mock(ProjectFileService.class);
            when(fileService.getFileTree(42L)).thenAnswer(i -> List.copyOf(tree));
            var factory = mock(StorageServiceFactory.class);
            when(factory.getStorageService()).thenReturn(disk);
            when(disk.exists(anyString())).thenAnswer(i -> Files.exists(home.resolve((String) i.getArgument(0))));
            when(disk.load(anyString())).thenAnswer(i -> new FileSystemResource(home.resolve((String) i.getArgument(0))));
            var account = mock(AccountService.class);
            when(account.currentKeyOrNull()).thenReturn("awdk_synthetic_unused");
            when(account.accountFingerprintOrNull()).thenReturn("fixture");
            when(account.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot(
                    "https://www.aiworkdeck.com", "awdk_synthetic_unused", "fixture", account.connectionVersion()));
            when(account.isCurrentConnection(any())).thenReturn(true);
            var identity = mock(LocalIdentityService.class);
            when(identity.localUserId()).thenReturn(userId);
            worker = new MobileRelayClientService(true, true, url(), url(), home.toString(), account, identity, projects,
                    fileService, factory, mock(ProjectAiMessageService.class), mock(DesktopRefHandler.class));
            var catalog = mock(ProjectCatalogService.class);
            when(catalog.ensureProjectUid(any())).thenReturn(project.getUid());
            when(catalog.ensureFileUid(any())).thenAnswer(i -> ((ProjectFile) i.getArgument(0)).getUid());
            ReflectionTestUtils.setField(worker, "projectCatalog", catalog);
            desktops.add(this);
            for (int i = 1; i <= files; i++) add(i, UUID.randomUUID().toString(), "exhibit-" + i + ".pdf", "synthetic " + i);
            consent(true);
            worker.syncFileBackups();
            assertEquals(files, backups.findByUserId(userId).size());
        }

        ProjectFile add(long id, String uid, String name, String content) throws Exception {
            ProjectFile file = new ProjectFile();
            file.setId(id); file.setUid(uid); file.setProjectId(42L); file.setName(name); file.setFilePath(name); file.setIsFolder(false);
            Files.writeString(home.resolve(name), content);
            file.setFileSize(Files.size(home.resolve(name)));
            tree.add(file);
            return file;
        }

        void consent(boolean enabled) throws Exception {
            json("PUT", "/api/mobile/backup-consent", session, Map.of("enabled", enabled, "consentVersion", MobileBackupService.CONSENT_VERSION));
        }

        /** The local index forgets files it cannot find on disk, as after copying half a project to a new computer. */
        void lose(int count) { tree.subList(0, count).clear(); }

        /** A minute on both sides: the desktop's backup run, then the cloud cleaner. */
        void minutes(int n) throws Exception { for (int i = 0; i < n; i++) { worker.syncFileBackups(); deleteWhatIsMissing(); service.cleanDeleted(); } }

        /** The end of every backup run up to 0.99.0: whatever the local index does not have is deleted from the cloud. */
        private void deleteWhatIsMissing() throws Exception {
            for (JsonNode copy : json("GET", "/api/mobile/backup/files?deviceId=" + device, session, null).path("files"))
                if (tree.stream().noneMatch(file -> copy.path("id").asText().equals(file.getId().toString())))
                    json("DELETE", "/api/mobile/backup/files?deviceId=" + device + "&projectKey=42&fileId=" + copy.path("id").asText(), session, null);
        }

        List<MobileFileBackup> rows() { return backups.findByUserId(userId); }

        /** File name to content as the phone gets it while this computer is off. */
        Map<String, String> onPhone() throws Exception {
            var state = deviceStates.findByUserIdAndDeviceId(userId, device).orElseThrow();
            state.setLastSeenAt(LocalDateTime.now().minusHours(1)); deviceStates.save(state);
            Map<String, String> out = new TreeMap<>();
            for (JsonNode file : json("GET", "/api/mobile/catalog/" + project.getUid() + "/files", session, null).path("files")) {
                if (!"backup".equals(file.path("source").asText())) continue;
                var body = send("GET", "/api/mobile/preview/catalog/" + project.getUid() + "/files/" + file.path("uid").asText() + "/content", session, null);
                assertEquals("application/octet-stream", body.headers().firstValue("Content-Type").orElse(""));
                assertNull(out.put(file.path("name").asText(), body.body()), "listed twice");
            }
            return out;
        }
    }

    static boolean bytesExist(MobileFileBackup row) { return Files.exists(Path.of(row.getStoragePath())); }

    static long bytes(List<ProjectFile> files) { return files.stream().mapToLong(ProjectFile::getFileSize).sum(); }

    JsonNode json(String method, String path, String session, Object body) throws Exception {
        var response = send(method, path, session, body);
        assertEquals(200, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }

    HttpResponse<String> send(String method, String path, String session, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url() + path)).timeout(Duration.ofSeconds(15))
                .header("X-Session-Id", session).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    String url() { return "http://127.0.0.1:" + port; }

    private static Path root() {
        try { return Files.createTempDirectory("awd-deleted-backup-"); }
        catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }
}
