// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.controller.AuthController;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.ai.PluginRevocationService;
import com.checkba.service.telemetry.TelemetryService;
import com.checkba.version.WorkSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2891: the default desktop package (local core off) must persist input recovery over real HTTP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:local-input-recovery;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=true"
})
@ActiveProfiles("desktop")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LocalInputRecoveryHttpTest {
    private static final Path SANDBOX = temporaryDirectory();

    @DynamicPropertySource
    static void isolateStorage(DynamicPropertyRegistry properties) {
        properties.add("storage.local.root-path", () -> SANDBOX.resolve("storage").toString());
        properties.add("security.license.dir", () -> SANDBOX.resolve("license").toString());
    }

    private static Path temporaryDirectory() {
        try { return Files.createTempDirectory("awd-input-recovery-http-").toRealPath(); }
        catch (IOException e) { throw new IllegalStateException(e); }
    }

    @MockBean private WebTools webTools;
    @MockBean private WorkSessionService workSessions;
    @MockBean private TelemetryService telemetry;
    @MockBean private PluginRevocationService revocations;
    @MockBean(name = "memoryEmbeddingStore") private EmbeddingStore<TextSegment> memoryStore;
    @MockBean(name = "projectDocEmbeddingStore") private EmbeddingStore<TextSegment> projectStore;

    @Autowired private LocalIdentityService identity;
    @Autowired private LocalProjectService projects;
    @Autowired private ProjectFileRepository files;
    @Autowired private ObjectMapper json;
    @LocalServerPort private int port;

    @AfterAll
    static void clearOwnAuthRegistration() {
        AuthController.registerLocalIdentityService(null);
        AuthController.registerUserSessionService(null);
        AuthController.registerDeviceTokenService(null);
        ReflectionTestUtils.setField(AuthController.class, "staticUserService", null);
    }

    @Test
    void writesAndReadsBackWithTheLaunchTokenOnly() throws Exception {
        Path root = Files.createDirectory(SANDBOX.resolve("folder"));
        Path document = Files.writeString(root.resolve("sheet.txt"), "synthetic local file");
        long actor = identity.localUserId();
        long projectId = projects.openLocalFolder(root.toString(), false, "synthetic", null, actor).project().getId();
        var file = files.findAll().stream().filter(f -> f.getProjectId() == projectId && "sheet.txt".equals(f.getName()))
                .findFirst().orElseThrow();
        URI uri = URI.create("http://127.0.0.1:" + port + "/api/local-core/projects/" + projectId
                + "/files/" + file.getId() + "/content/input-recovery");
        String body = json.writeValueAsString(Map.of("action", "write", "input", Map.of(
                "sessionId", UUID.randomUUID().toString(), "entryId", UUID.randomUUID().toString(), "revision", 1,
                "text", "第四格未提交", "fileName", "sheet.txt", "cell", "A4", "at", "2026-12-28T17:00:00Z")));
        var client = HttpClient.newHttpClient();
        var base = HttpRequest.newBuilder(uri).header("X-AWD-Content-Protocol", "1")
                .header("X-AWD-Actor-Id", Long.toString(actor)).header("X-AWD-File-Uid", file.getUid())
                .header("Content-Type", "application/json");

        var anonymous = client.send(base.copy().GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, anonymous.statusCode(), anonymous.body());
        base.header("X-AWD-Local-Token", "synthetic-test-launch");
        var written = client.send(base.copy().POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, written.statusCode(), written.body());
        var read = client.send(base.copy().GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, read.statusCode(), read.body());
        assertEquals("第四格未提交", json.readTree(read.body()).path("data").get(0).path("text").asText());
        assertEquals("synthetic local file", Files.readString(document));
        assertTrue(Files.isDirectory(SANDBOX.resolve("storage/retained-originals/" + projectId + "/input-recovery")));
    }
}
