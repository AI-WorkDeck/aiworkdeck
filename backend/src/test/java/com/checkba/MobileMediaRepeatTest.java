// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.model.entity.MobileMediaMove;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.*;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.WorkSessionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * A phone that lost the answer sends the same capture, or the same move request, again (dev-board#3198). Whatever
 * the first request already did must count once: one record, one file, one version, its size once, one AI charge.
 * Real HTTP layer, services, database and storage; only the AI model is a stand-in.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-media-repeat;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class MobileMediaRepeatTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired MobileMediaInboxRepository inbox;
    @Autowired MobileCloudReceiptRepository cloudReceipts;
    @Autowired MobileMediaMoveRepository moves;
    @Autowired MobileCaptureOrganizationRepository organized;
    @Autowired ProjectFileRepository files;
    @Autowired TokenUsageRepository charges;
    @Autowired CloudStorageQuotaService quota;
    @Autowired ProjectRepoService repo;
    @Autowired WorkSessionService work;
    @Autowired PlatformTransactionManager transactions;
    @SpyBean ChatModelFactory models;
    @SpyBean com.checkba.service.mobile.MobileBillingService billing;
    @MockBean WebTools webTools;

    /** A new folder each run: project ids start over with the database, and a repository left by an earlier run is refused. */
    private static final Path STORE = Path.of("target", "mobile-media-repeat-" + UUID.randomUUID()).toAbsolutePath();

    @DynamicPropertySource
    static void store(DynamicPropertyRegistry registry) { registry.add("storage.local.root-path", STORE::toString); }

    private static final AtomicInteger ADDRESSES = new AtomicInteger();
    private final AtomicInteger asked = new AtomicInteger();
    private final ExecutorService phones = Executors.newFixedThreadPool(2);
    private volatile CountDownLatch modelReached = new CountDownLatch(0), modelMayAnswer = new CountDownLatch(0);
    private String session;
    private Long user;
    private byte[] photo;

    @BeforeEach
    void account() throws Exception {
        String name = "repeat_" + System.nanoTime();
        JsonNode registered = json(post("/api/auth/register").contentType(APPLICATION_JSON).content(om.writeValueAsString(
                Map.of("username", name, "password", "pw123456", "displayName", name))).with(fromItsOwnAddress()));
        session = registered.path("data").path("sessionId").asText();
        user = json(get("/api/auth/me")).path("data").path("id").asLong();
        assertTrue(user > 0);
        assertEquals(0, json(put("/api/mobile/projects").contentType(APPLICATION_JSON).content("""
                {"deviceId":"dev-a","deviceName":"Mac","projects":[{"key":"42","name":"synthetic"}]}""")).path("code").asInt(-1));
        var image = new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB);
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        photo = out.toByteArray();

        doReturn(new com.checkba.service.mobile.MobileBillingClient.BalanceResult(0, "CNY", "paid",
                Map.of("active", true, "expiresAt", java.time.Instant.now().plusSeconds(3600).toString(),
                        "cloudStorageBytes", CloudStorageQuotaService.PRO_BYTES))).when(billing).balance(user);
        ChatLanguageModel model = mock(ChatLanguageModel.class);
        when(model.generate(anyList())).thenAnswer(call -> {
            asked.incrementAndGet();
            modelReached.countDown();
            assertTrue(modelMayAnswer.await(10, TimeUnit.SECONDS));
            return Response.from(AiMessage.from("{\"type\":\"field_photo\",\"description\":\"仓库门口\",\"tags\":[\"仓库\"],\"needsReview\":false}"),
                    new TokenUsage(10, 20));
        });
        doReturn(new ChatModelFactory.PlatformChatModel(model, "test/vision")).when(models)
                .getPlatformAuxChatModel(any(), any(), anyBoolean());
    }

    @AfterEach
    void stop() { phones.shutdownNow(); }

    // ---- requests

    private JsonNode json(MockHttpServletRequestBuilder request) throws Exception {
        if (session != null) request.header("X-Session-Id", session);
        return om.readTree(mvc.perform(request).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** Sign-ups are limited per address, and every case here signs up its own account. */
    private static RequestPostProcessor fromItsOwnAddress() {
        String address = "10.9.0." + ADDRESSES.incrementAndGet();
        return request -> { request.setRemoteAddr(address); return request; };
    }

    private String cloudProject() throws Exception {
        String id = json(post("/api/projects").contentType(APPLICATION_JSON)
                .content("{\"projectType\":\"BLANK\",\"name\":\"matter " + UUID.randomUUID() + "\"}")).path("id").asText();
        assertFalse(id.isBlank());
        return id;
    }

    private JsonNode upload(String device, String project, String id, boolean organize) throws Exception {
        return upload(device, project, id, organize, new MockMultipartFile("file", "photo.png", "image/png", photo));
    }

    private JsonNode upload(String device, String project, String id, boolean organize, MockMultipartFile file) throws Exception {
        return json(multipart("/api/mobile/media").file(file).param("deviceId", device).param("projectKey", project)
                .param("clientMediaId", id).param("fileName", "photo.png").param("mediaType", "image")
                .param("capturedAt", "2026-12-20T09:20:11").param("organize", String.valueOf(organize)));
    }

    /** The first request has reached the server and is storing the bytes; it goes on once released. */
    private MockMultipartFile held(CountDownLatch storing, CountDownLatch release) {
        return new MockMultipartFile("file", "photo.png", "image/png", photo) {
            @Override public InputStream getInputStream() {
                return new FilterInputStream(new ByteArrayInputStream(photo)) {
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        storing.countDown();
                        try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IOException(e); }
                        return super.read(b, off, len);
                    }
                };
            }
        };
    }

    private String target(String device) throws Exception { return "cloud".equals(device) ? cloudProject() : "42"; }

    // ---- what is there afterwards

    private List<ProjectFile> filesIn(String project) {
        return files.findByProjectId(Long.valueOf(project)).stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
    }

    private long blobs(String name) throws IOException {
        AtomicInteger found = new AtomicInteger();
        Files.walkFileTree(STORE, new SimpleFileVisitor<>() {
            // Version repositories are written in the background; their temporary files come and go.
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return dir.getFileName().toString().endsWith(".git") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (file.toString().contains(name)) found.incrementAndGet();
                return FileVisitResult.CONTINUE;
            }
        });
        return found.get();
    }

    private int versions(String project) {
        long id = Long.parseLong(project);
        work.commitNow(id, user, "phone", "capture");
        return repo.log(id, "HEAD", 50).size();
    }

    private void assertKeptOnce(String device, String project, String id) throws Exception {
        assertEquals(1, blobs(id), "one stored file");
        if ("cloud".equals(device)) {
            assertTrue(cloudReceipts.findByUserIdAndClientMediaId(user, id).isPresent());
            assertEquals(1, filesIn(project).size());
            assertEquals(photo.length, quota.usedBytes(user), "its size counts once");
        } else {
            assertEquals(1, inbox.findByUserId(user).size());
            assertEquals(1, json(get("/api/mobile/inbox").param("deviceId", device)).size());
            assertEquals(photo.length, json(get("/api/mobile/media/usage")).path("usedBytes").asLong(), "its size counts once");
            assertEquals(photo.length, quota.usedBytes(user, true), "once as well for storage charged by use");
        }
    }

    // ---- 1. twice, one after the other

    @ParameterizedTest
    @ValueSource(strings = {"dev-a", "cloud"})
    void sentTwiceIsKeptOnce(String device) throws Exception {
        String project = target(device), id = UUID.randomUUID().toString();
        JsonNode first = upload(device, project, id, false);
        assertEquals(0, first.path("code").asInt(-1), first.toString());
        int versions = "cloud".equals(device) ? versions(project) : 0;

        JsonNode again = upload(device, project, id, false);
        assertEquals(first, again);
        assertKeptOnce(device, project, id);
        if ("cloud".equals(device)) assertEquals(versions, versions(project), "no second version");
        assertEquals(0, asked.get());
    }

    @Test
    void sentAgainAfterTheComputerCollectedItDoesNotArriveTwice() throws Exception {
        String id = UUID.randomUUID().toString();
        JsonNode first = upload("dev-a", "42", id, false);
        assertEquals(0, json(post("/api/mobile/inbox/" + first.path("id").asLong() + "/ack")).path("code").asInt(-1));
        JsonNode again = upload("dev-a", "42", id, false);
        assertEquals(first.path("id"), again.path("id"));
        assertTrue(again.path("delivered").asBoolean());
        assertEquals(0, json(get("/api/mobile/inbox").param("deviceId", "dev-a")).size());
        assertEquals(0, json(get("/api/mobile/media/usage")).path("usedBytes").asLong(-1));
        assertEquals(0, blobs(id));
    }

    // ---- 2. with AI organization

    @ParameterizedTest
    @ValueSource(strings = {"dev-a", "cloud"})
    void organizedTwiceIsChargedOnce(String device) throws Exception {
        String project = target(device), id = UUID.randomUUID().toString();
        JsonNode first = upload(device, project, id, true);
        assertEquals("ready", first.path("organization").path("state").asText(), first.toString());
        assertEquals(first, upload(device, project, id, true));
        assertEquals(1, asked.get());
        assertEquals(1, charges.findByUserId(user).size());
        assertKeptOnce(device, project, id);
    }

    // ---- 3. the second arrives while the first is still being handled

    @ParameterizedTest
    @ValueSource(strings = {"dev-a", "cloud"})
    void theSecondArrivingWhileTheFirstIsStoringIsKeptOnce(String device) throws Exception {
        String project = target(device), id = UUID.randomUUID().toString();
        CountDownLatch storing = new CountDownLatch(1), release = new CountDownLatch(1);
        var first = phones.submit(() -> upload(device, project, id, false, held(storing, release)));
        assertTrue(storing.await(10, TimeUnit.SECONDS));
        var second = phones.submit(() -> upload(device, project, id, false));
        Thread.sleep(400);
        assertFalse(second.isDone(), "the second request waits for the first");
        release.countDown();
        assertEquals(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        assertEquals(0, first.get().path("code").asInt(-1), first.get().toString());
        assertKeptOnce(device, project, id);
    }

    @ParameterizedTest
    @ValueSource(strings = {"dev-a", "cloud"})
    void bothAtTheSameMomentAreKeptOnce(String device) throws Exception {
        for (int round = 0; round < 5; round++) {
            session = null;
            account();
            String project = target(device), id = UUID.randomUUID().toString();
            CyclicBarrier together = new CyclicBarrier(2);
            Callable<JsonNode> send = () -> { together.await(10, TimeUnit.SECONDS); return upload(device, project, id, false); };
            var one = phones.submit(send);
            var two = phones.submit(send);
            assertEquals(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS));
            assertEquals(0, one.get().path("code").asInt(-1), one.get().toString());
            assertKeptOnce(device, project, id);
        }
    }

    /** The second one is told to come back; it neither asks the model nor stores anything, and the next try gets the result. */
    @ParameterizedTest
    @ValueSource(strings = {"dev-a", "cloud"})
    void theSecondArrivingWhileTheFirstIsOrganizedIsChargedOnce(String device) throws Exception {
        String project = target(device), id = UUID.randomUUID().toString();
        modelReached = new CountDownLatch(1);
        modelMayAnswer = new CountDownLatch(1);
        var first = phones.submit(() -> upload(device, project, id, true));
        assertTrue(modelReached.await(10, TimeUnit.SECONDS));
        JsonNode second = upload(device, project, id, true);
        assertEquals(1, second.path("code").asInt(), second.toString());
        assertEquals("CAPTURE_ORGANIZING", second.path("reason").asText(), second.toString());
        assertEquals("这份采集正在整理，请稍后使用同一采集重试", second.path("message").asText());
        modelMayAnswer.countDown();
        JsonNode done = first.get(20, TimeUnit.SECONDS);
        assertEquals("ready", done.path("organization").path("state").asText(), done.toString());
        assertEquals(done, upload(device, project, id, true));
        assertEquals(1, asked.get());
        assertEquals(1, charges.findByUserId(user).size());
        assertKeptOnce(device, project, id);
    }

    /** Any other refusal of an upload keeps the shape without a reason. */
    @Test
    void otherRefusalsDoNotSayThatItIsBeingOrganized() throws Exception {
        String id = UUID.randomUUID().toString();
        upload("dev-a", "42", id, true);
        JsonNode refused = upload("dev-a", "42", id, true, new MockMultipartFile("file", "photo.png", "image/png", new byte[]{1, 2, 3}));
        assertEquals(1, refused.path("code").asInt(), refused.toString());
        assertFalse(refused.has("reason"), refused.toString());
    }

    /** As if the first request had started so long ago that it no longer counts as running. */
    private void startedLongAgo(String id) {
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
            var row = organized.findByUserIdAndClientMediaId(user, id).orElseThrow();
            assertEquals("processing", row.getState());
            row.setStartedAt(row.getStartedAt().minusSeconds(121));
            organized.saveAndFlush(row);
        });
    }

    /** The first is still waiting for the model after 120 seconds: the second is kept under its own name, without a second question. */
    @ParameterizedTest
    @ValueSource(strings = {"dev-a", "cloud"})
    void theSecondArrivingAfterTwoMinutesIsNotAskedOrChargedAgain(String device) throws Exception {
        String project = target(device), id = UUID.randomUUID().toString();
        modelReached = new CountDownLatch(1);
        modelMayAnswer = new CountDownLatch(1);
        var first = phones.submit(() -> upload(device, project, id, true));
        assertTrue(modelReached.await(10, TimeUnit.SECONDS));
        startedLongAgo(id);

        JsonNode second = upload(device, project, id, true);
        assertEquals("failed", second.path("organization").path("state").asText(), second.toString());
        assertFalse(first.isDone(), "the first is still running");
        assertKeptOnce(device, project, id);
        int versions = "cloud".equals(device) ? versions(project) : 0;

        modelMayAnswer.countDown();
        assertEquals(second, first.get(20, TimeUnit.SECONDS), "the late first changes nothing and answers the same");
        assertEquals(second, upload(device, project, id, true));
        assertEquals(1, asked.get());
        assertEquals(1, charges.findByUserId(user).size());
        assertEquals(1, organized.findAll().stream().filter(row -> id.equals(row.getClientMediaId())).count());
        assertKeptOnce(device, project, id);
        if ("cloud".equals(device)) assertEquals(versions, versions(project), "no second version");
    }

    /** The first really broke off (the process ended while the model was working): the capture can still be sent. */
    @ParameterizedTest
    @ValueSource(strings = {"dev-a", "cloud"})
    void afterTheFirstBrokeOffTheCaptureCanStillBeSent(String device) throws Exception {
        String project = target(device), id = UUID.randomUUID().toString();
        modelReached = new CountDownLatch(1);
        modelMayAnswer = new CountDownLatch(1);
        var first = phones.submit(() -> upload(device, project, id, true));
        assertTrue(modelReached.await(10, TimeUnit.SECONDS));
        // What a dead process leaves: the reserved record and nothing else
        var left = organized.findByUserIdAndClientMediaId(user, id).orElseThrow();
        assertEquals("processing", left.getState());
        assertEquals("CAPTURE_ORGANIZING", upload(device, project, id, true).path("reason").asText());
        startedLongAgo(id);
        JsonNode sentAgain = upload(device, project, id, true);
        assertTrue(sentAgain.path("code").asInt(0) == 0, sentAgain.toString());
        assertEquals("photo.png", sentAgain.path("organization").path("fileName").asText(), sentAgain.toString());
        assertKeptOnce(device, project, id);
        assertEquals(1, asked.get());
        assertEquals(0, charges.findByUserId(user).size(), "nothing was answered, nothing is charged");
        modelMayAnswer.countDown();
        first.get(20, TimeUnit.SECONDS);
    }

    // ---- 4. moves

    private String move(String request, String source, String target, String project) throws Exception {
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(photo));
        return om.writeValueAsString(Map.of("requestId", request, "sourceClientMediaId", source, "targetClientMediaId", target,
                "sourceDeviceId", "dev-a", "sourceProjectKey", "42", "targetDeviceId", "cloud", "targetProjectKey", project,
                "sha256", sha, "fileSize", photo.length));
    }

    private JsonNode register(String body) throws Exception {
        return json(post("/api/mobile/media/moves").contentType(APPLICATION_JSON).content(body));
    }

    private JsonNode retry(String request) throws Exception {
        return json(post("/api/mobile/media/moves/" + request + "/retry"));
    }

    private MobileMediaMove onlyMove() {
        return new TransactionTemplate(transactions).execute(ignored -> {
            var all = moves.findByUserId(user);
            assertEquals(1, all.size());
            return all.get(0);
        });
    }

    private void status(String status) {
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
            var move = moves.findByUserId(user).get(0);
            move.setStatus(status);
            moves.saveAndFlush(move);
        });
    }

    @Test
    void aMoveRegisteredTwiceIsOneMoveAndItsTargetIsStoredOnce() throws Exception {
        String project = cloudProject(), source = UUID.randomUUID().toString(), target = UUID.randomUUID().toString();
        assertEquals(0, upload("dev-a", "42", source, false).path("code").asInt(-1));
        String body = move(UUID.randomUUID().toString(), source, target, project);
        JsonNode first = register(body);
        assertEquals("WAITING_TARGET", first.path("data").path("status").asText(), first.toString());
        String command = onlyMove().getCommandId();
        assertEquals(first, register(body));
        assertEquals(command, onlyMove().getCommandId(), "nothing starts over");

        JsonNode stored = upload("cloud", project, target, false);
        assertEquals(0, stored.path("code").asInt(-1), stored.toString());
        assertEquals(stored, upload("cloud", project, target, false));
        assertEquals(1, filesIn(project).size());
        assertEquals(1, blobs(target));
    }

    @Test
    void aMoveRegisteredTwiceAtTheSameMomentIsOneMove() throws Exception {
        String project = cloudProject(), source = UUID.randomUUID().toString();
        assertEquals(0, upload("dev-a", "42", source, false).path("code").asInt(-1));
        String body = move(UUID.randomUUID().toString(), source, UUID.randomUUID().toString(), project);
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<JsonNode> send = () -> { together.await(10, TimeUnit.SECONDS); return register(body); };
        var one = phones.submit(send);
        var two = phones.submit(send);
        assertEquals(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS));
        assertEquals(0, one.get().path("code").asInt(-1), one.get().toString());
        onlyMove();
    }

    @Test
    void retryDoesNothingUnlessTheMoveFailedAndThenOnlyOnce() throws Exception {
        String project = cloudProject(), source = UUID.randomUUID().toString(), request = UUID.randomUUID().toString();
        upload("dev-a", "42", source, false);
        JsonNode registered = register(move(request, source, UUID.randomUUID().toString(), project));
        for (String running : List.of("WAITING_TARGET", "WAITING_SOURCE", "DONE")) {
            status(running);
            String command = onlyMove().getCommandId();
            assertEquals(running, retry(request).path("data").path("status").asText());
            assertEquals(running, retry(request).path("data").path("status").asText());
            assertEquals(command, onlyMove().getCommandId(), running);
        }
        status("FAILED");
        String failed = onlyMove().getCommandId();
        assertEquals(registered, retry(request));
        String restarted = onlyMove().getCommandId();
        assertNotEquals(failed, restarted);
        assertEquals(registered, retry(request));
        assertEquals(restarted, onlyMove().getCommandId(), "the second retry changes nothing");
    }
}
