// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PptxServiceClient 两个修复对着**真 HTTP 桩**跑（不 mock 传输层）：
 *
 * <p>1. waitForTask/waitForTaskWithProgress 的 FAILED 分支此前返回 null，把 pptx-service
 * 回传的 error_message 丢在日志里，调用方只能硬编码 "Description generation failed" 之类
 * 的通用文案——"api key 无效""配额用尽""模型 id 写错"在用户眼里全长一个样，无从自救。
 *
 * <p>2. downloadPptx 只校验 HTTP 200 就当成功，字节长度、content-type、PPTX 魔数一概不查，
 * 空 body 也会被无条件写盘并报告"生成成功"。
 */
class PptxServiceClientTest {

    private HttpServer server;
    private String baseUrl;
    private PptxServiceClient client;

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp() throws java.io.IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        client = new PptxServiceClient();
        client.setTimeoutSeconds(10);
    }

    private void startServer() {
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        client.setBaseUrl(baseUrl);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static String readBody(InputStream in) throws java.io.IOException {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
        ex.close();
    }

    private static void respondBytes(com.sun.net.httpserver.HttpExchange ex, int status, byte[] bytes) throws java.io.IOException {
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
        ex.close();
    }

    @Test
    void projectCreationPersistsRequestedStyleAndQualityRequirements() {
        server.createContext("/api/projects", ex -> {
            var body = cn.hutool.json.JSONUtil.parseObj(readBody(ex.getRequestBody()));
            assertEquals("Synthetic outline", body.getStr("idea_prompt"));
            String style = body.getStr("template_style");
            assertTrue(style.startsWith("Reference: navy background, 32pt title, 18pt body"));
            assertTrue(style.length() > 100, "Quality requirements must accompany the requested style");
            respond(ex, 201, "{\"data\":{\"project_id\":\"styled\"}}");
        });
        startServer();
        assertEquals("styled", client.createProject("Synthetic outline",
                "Reference: navy background, 32pt title, 18pt body"));
    }

    @Test
    void projectCreationAlwaysProvidesStyleForRuntimeImageGeneration() {
        server.createContext("/api/projects", ex -> {
            var body = cn.hutool.json.JSONUtil.parseObj(readBody(ex.getRequestBody()));
            assertFalse(body.getStr("template_style", "").isBlank(),
                    "Python runtime rejects image generation without a template or stored style");
            respond(ex, 201, "{\"data\":{\"project_id\":\"default-style\"}}");
        });
        startServer();
        assertEquals("default-style", client.createProject("Synthetic outline"));
        assertEquals("default-style", client.createProject("Synthetic outline", "  "));
    }

    @Test
    void localOcrUsesDedicatedEndpoint() {
        server.createContext("/api/pdf/ocr-markdown-local", ex -> {
            String body = readBody(ex.getRequestBody());
            assertTrue(body.contains("synthetic.pdf"));
            respond(ex, 200, "{\"data\":{\"markdown\":\"Synthetic recognized text\"}}");
        });
        startServer();
        assertEquals("Synthetic recognized text", client.ocrPdfToMarkdown("synthetic.pdf"));
    }

    @Test
    void legacyRuntime404StopsWithoutCallingUnsafeLegacyOcr() {
        var legacyRequests = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/api/pdf/ocr-markdown-local", ex -> respond(ex, 404, "not found"));
        server.createContext("/api/pdf/ocr-markdown", ex -> {
            legacyRequests.incrementAndGet();
            respond(ex, 200, "{\"data\":{\"markdown\":\"legacy cloud result\"}}");
        });
        startServer();
        var failure = assertThrows(PptxServiceClient.LocalOcrUnsupportedException.class,
                () -> client.ocrPdfToMarkdown("synthetic.pdf"));
        assertTrue(failure.getMessage().contains("更新"), failure.getMessage());
        assertEquals(0, legacyRequests.get(), "Never use the old runtime endpoint after 404");
    }

    // ==== 修复 5：FAILED 分支的 error_message 一路带到调用方 ====

    /** 走完 create/outline/descriptions 三步，让第 4 步（等待描述生成任务）返回 FAILED。 */
    private void stubUpToDescriptionsThenFail(String errorMessage) {
        server.createContext("/api/projects/proj-1/tasks/task-desc-1", ex -> {
            readBody(ex.getRequestBody());
            respond(ex, 200, "{\"data\":{\"status\":\"FAILED\",\"error_message\":\"" + errorMessage + "\"}}");
        });
        server.createContext("/api/projects/proj-1/generate/descriptions", ex -> {
            readBody(ex.getRequestBody());
            respond(ex, 202, "{\"data\":{\"task_id\":\"task-desc-1\"}}");
        });
        server.createContext("/api/projects/proj-1/generate/outline", ex -> {
            readBody(ex.getRequestBody());
            respond(ex, 200, "{\"data\":{\"pages\":[]}}");
        });
        server.createContext("/api/projects", ex -> {
            readBody(ex.getRequestBody());
            respond(ex, 201, "{\"data\":{\"project_id\":\"proj-1\"}}");
        });
    }

    @Test
    @DisplayName("修复：generatePptxSync 在描述生成任务 FAILED 时，最终结果的 error 里带着真实 error_message")
    void generatePptxSyncPropagatesRealErrorMessage() {
        stubUpToDescriptionsThenFail("invalid api key");
        startServer();

        PptxServiceClient.PptxGenerationResult result =
                client.generatePptxSync("尽调汇报", "zh", null, null, null, false);

        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("invalid api key"),
                "真实失败原因必须出现在最终结果里，而不是被一句通用文案盖掉：" + result.getError());
    }

    @Test
    @DisplayName("修复：generatePptxWithProgress（真实调用点）同样传递 error_message，不只是同步版本")
    void generatePptxWithProgressPropagatesRealErrorMessage() {
        stubUpToDescriptionsThenFail("配额已用尽");
        startServer();

        PptxServiceClient.PptxGenerationResult result = client.generatePptxWithProgress(
                "尽调汇报", "zh", null, null, null, false, (progress, stage, message) -> { });

        assertFalse(result.isSuccess());
        assertTrue(result.getError().contains("配额已用尽"),
                "真实失败原因必须出现在最终结果里：" + result.getError());
    }

    @Test
    void bothGenerationPipelinesPersistTheActualRequestedStyle() {
        stubUpToDescriptionsThenFail("stop after style verification");
        server.removeContext("/api/projects");
        var receivedStyles = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.createContext("/api/projects", ex -> {
            var body = cn.hutool.json.JSONUtil.parseObj(readBody(ex.getRequestBody()));
            receivedStyles.add(body.getStr("template_style", ""));
            respond(ex, 201, "{\"data\":{\"project_id\":\"proj-1\"}}");
        });
        startServer();
        client.generatePptxSync("Synthetic", "en", "Reference style A", null, null, false);
        client.generatePptxWithProgress("Synthetic", "en", "Reference style B", null, null,
                false, (progress, stage, message) -> { });
        assertEquals(2, receivedStyles.size());
        assertTrue(receivedStyles.get(0).startsWith("Reference style A"));
        assertTrue(receivedStyles.get(1).startsWith("Reference style B"));
    }

    // ==== 修复 6：downloadPptx 校验非空 + PPTX 魔数 ====

    @Test
    @DisplayName("修复：下载 URL 返回 200 + 空 body，downloadPptx 必须失败，不能写出 0 字节文件")
    void downloadPptxRejectsEmptyBody() throws Exception {
        server.createContext("/download/empty.pptx", ex -> respondBytes(ex, 200, new byte[0]));
        startServer();

        Path target = tmp.resolve("out.pptx");
        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> client.downloadPptx("/download/empty.pptx", target.toString()));
        assertTrue(ex.getMessage().contains("empty"), ex.getMessage());
        assertFalse(Files.exists(target), "校验失败不应留下 0 字节文件");
    }

    @Test
    @DisplayName("修复：下载 URL 返回 200 + 一段 JSON（不是 PPTX），downloadPptx 必须失败")
    void downloadPptxRejectsNonPptxBody() throws Exception {
        server.createContext("/download/error.pptx", ex ->
                respond(ex, 200, "{\"error\":\"upstream image model unavailable\"}"));
        startServer();

        Path target = tmp.resolve("out.pptx");
        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> client.downloadPptx("/download/error.pptx", target.toString()));
        assertTrue(ex.getMessage().contains("not a valid PPTX"), ex.getMessage());
        assertFalse(Files.exists(target), "校验失败不应把 JSON 错误信息当 PPTX 写盘");
    }

    @Test
    @DisplayName("对照组：真实 PPTX 字节（含魔数）应正常下载落盘，字节内容不失真")
    void downloadPptxAcceptsValidPptxBytes() throws Exception {
        byte[] fakePptx = new byte[]{0x50, 0x4B, 0x03, 0x04, 0x01, 0x02, 0x03};
        server.createContext("/download/real.pptx", ex -> respondBytes(ex, 200, fakePptx));
        startServer();

        Path target = tmp.resolve("out.pptx");
        String saved = client.downloadPptx("/download/real.pptx", target.toString());

        assertEquals(target.toString(), saved);
        assertTrue(Files.exists(target));
        assertEquals(fakePptx.length, Files.size(target));
    }

    // ==== 修复：缺 download_url 被拼成误导性 404 ====

    @Test
    @DisplayName("修复：download_url 缺失时报「missing download_url」，不是拼出 baseUrl+\"null\" 再报 404")
    void downloadPptxRejectsMissingDownloadUrlBeforeRequesting() throws Exception {
        startServer(); // 不为任何路径注册 handler：一旦真的发出 HTTP 请求就会连接被拒/404

        Path target = tmp.resolve("out.pptx");
        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> client.downloadPptx(null, target.toString()));

        assertTrue(ex.getMessage().contains("download_url"),
                "错误信息应点名缺的是 download_url，而不是一句笼统的 HTTP 404: " + ex.getMessage());
        assertFalse(Files.exists(target));
    }

    @Test
    @DisplayName("修复：download_url 为空字符串同样在发请求前拒绝")
    void downloadPptxRejectsBlankDownloadUrl() {
        startServer();

        Path target = tmp.resolve("out.pptx");
        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> client.downloadPptx("   ", target.toString()));
        assertTrue(ex.getMessage().contains("download_url"), ex.getMessage());
    }

    // ==== 修复：10 分钟轮询里一次瞬时网络错误不该掀翻整条多阶段生成 ====

    @Test
    @DisplayName("修复：单次瞬时轮询失败（一次 503）不该让 waitForTask 直接放弃，应该重试并最终成功")
    void waitForTaskToleratesTransientPollFailure() throws Exception {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/api/projects/proj-1/tasks/task-1", ex -> {
            if (calls.getAndIncrement() == 0) {
                // 模拟一次瞬时故障：网关/连接抖动，底层任务在 pptx-service 那边其实还在正常跑
                respond(ex, 503, "upstream unavailable");
            } else {
                respond(ex, 200, "{\"data\":{\"status\":\"COMPLETED\",\"progress\":{\"completed\":1,\"total\":1}}}");
            }
        });
        startServer();

        cn.hutool.json.JSONObject result = client.waitForTask("proj-1", "task-1");

        assertNotNull(result, "重试后应该正常拿到最终状态，不能因为中间一次失败就整体放弃");
        assertEquals("COMPLETED", result.getStr("status"));
        assertTrue(calls.get() >= 2, "应该在第一次失败后重试过至少一次");
    }

    @Test
    void modelConfigForwardsProviderRoutingOnlyWhenSet() {
        PptxServiceClient.ModelConfig config = PptxServiceClient.ModelConfig.builder()
                .provider("openai").apiKey("k").apiBase("https://openrouter.ai/api/v1").textModel("anthropic/claude-sonnet-5.5").build();
        assertFalse(config.toJson().containsKey("text_provider_routing"), "不适用时请求体与今天一致");
        config.setTextProviderRouting("{\"zdr\":true}");
        assertEquals(Boolean.TRUE, config.toJson().getJSONObject("text_provider_routing").getBool("zdr"));
        assertFalse(config.toJson().containsKey("image_provider_routing"));
        assertFalse(config.toJson().containsKey("image_openrouter"));
        config.setImageOpenRouter(true);
        assertEquals(true, config.toJson().getBool("image_openrouter"));
    }

    @Test
    void capabilityProbeReadsProviderRoutingFromHealth() {
        java.util.concurrent.atomic.AtomicReference<String> health =
                new java.util.concurrent.atomic.AtomicReference<>("{\"status\":\"ok\"}");
        server.createContext("/health", ex -> respond(ex, 200, health.get()));
        startServer();
        assertFalse(client.supportsProviderRouting(), "旧组件没有 capabilities");
        health.set("{\"status\":\"ok\",\"capabilities\":{\"provider_routing\":true}}");
        assertTrue(client.supportsProviderRouting());
    }

    /** dev-board#2266: a component that cannot be asked is "unknown", never "too old". */
    @Test
    void capabilityProbeSaysUnknownWhenTheServiceCannotBeAsked() {
        server.createContext("/health", ex -> respond(ex, 503, "starting"));
        startServer();
        assertNull(client.providerRoutingSupport(), "503 = not ready, not old");
        assertFalse(client.supportsProviderRouting());
        server.stop(0);
        assertNull(client.providerRoutingSupport(), "unreachable = unknown");
    }

    /** dev-board#2266: while a task is being polled the client reports work in progress (the desktop defers a restart). */
    @Test
    void reportsInUseWhileATaskIsPolled() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/api/projects/proj-1/tasks/task-9", ex -> {
            try { release.await(10, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            respond(ex, 200, "{\"success\":true,\"data\":{\"status\":\"COMPLETED\",\"progress\":{\"total\":1,\"completed\":1}}}");
        });
        startServer();
        assertFalse(client.inUse());
        var waiting = java.util.concurrent.CompletableFuture.supplyAsync(() -> client.waitForTask("proj-1", "task-9"));
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(client::inUse);
        release.countDown();
        waiting.get(15, java.util.concurrent.TimeUnit.SECONDS);
        assertFalse(client.inUse(), "back to idle when the call returns");
    }

    /** Regenerating a partial deck draws only the pages without a picture, then saves the whole deck again. */
    @Test
    void missingPageRetryDrawsOnlyTheMissingPagesAndCountsSlidesFromTheFile() throws Exception {
        java.util.List<String> requested = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.atomic.AtomicBoolean drawn = new java.util.concurrent.atomic.AtomicBoolean();
        server.createContext("/api/projects/P", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/api/projects/P")) {
                String missing = drawn.get() ? "\"/files/P/pages/x.png\"" : "null";
                respond(ex, 200, "{\"data\":{\"pages\":["
                        + "{\"page_id\":\"a\",\"order_index\":0,\"generated_image_url\":" + missing + "},"
                        + "{\"page_id\":\"b\",\"order_index\":1,\"generated_image_url\":\"/files/P/pages/b.png\"},"
                        + "{\"page_id\":\"c\",\"order_index\":2,\"generated_image_url\":" + missing + "}]}}");
            } else if (path.endsWith("/generate/images")) {
                var body = cn.hutool.json.JSONUtil.parseObj(readBody(ex.getRequestBody()));
                requested.addAll(body.getJSONArray("page_ids").toList(String.class));
                drawn.set(true);
                respond(ex, 202, "{\"data\":{\"task_id\":\"T\"}}");
            } else if (path.endsWith("/tasks/T")) {
                respond(ex, 200, "{\"data\":{\"status\":\"COMPLETED\",\"progress\":{\"total\":2,\"completed\":2,\"failed\":0}}}");
            } else if (path.endsWith("/export/pptx")) {
                respond(ex, 200, "{\"data\":{\"download_url\":\"/files/P/exports/deck.pptx\"}}");
            } else {
                respond(ex, 404, "{}");
            }
        });
        server.createContext("/files/P/exports/deck.pptx", ex -> respondBytes(ex, 200, threeSlideDeck()));
        startServer();
        Path out = tmp.resolve("deck.pptx");
        var result = client.regenerateMissingPages("P", "en", out.toString(), null, false, null);
        assertTrue(result.isSuccess(), result.getError());
        assertEquals(java.util.List.of("a", "c"), requested, "the page that already has a picture is not drawn again");
        assertEquals(java.util.List.of(), result.getMissingPages());
        assertEquals(3, result.getPagesCount(), "slide count read from the saved file");
        assertEquals(3, result.getPlannedPages());
    }

    private static byte[] threeSlideDeck() throws java.io.IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (String name : java.util.List.of("[Content_Types].xml", "ppt/slides/slide1.xml", "ppt/slides/slide2.xml",
                    "ppt/slides/slide3.xml")) {
                zip.putNextEntry(new java.util.zip.ZipEntry(name));
                zip.write("<x/>".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** A retry whose pictures fail again stays failed and keeps the reason. */
    @Test
    void missingPageRetryThatFailsAgainReportsTheReason() {
        server.createContext("/api/projects/P", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/api/projects/P")) {
                respond(ex, 200, "{\"data\":{\"pages\":[{\"page_id\":\"a\",\"order_index\":0,\"generated_image_url\":null}]}}");
            } else if (path.endsWith("/generate/images")) {
                respond(ex, 202, "{\"data\":{\"task_id\":\"T\"}}");
            } else if (path.endsWith("/tasks/T")) {
                respond(ex, 200, "{\"data\":{\"status\":\"COMPLETED\",\"progress\":{\"total\":1,\"completed\":0,"
                        + "\"failed\":1,\"failure_kinds\":{\"busy\":1}}}}");
            } else {
                respond(ex, 500, "{}");
            }
        });
        startServer();
        var result = client.regenerateMissingPages("P", "en", tmp.resolve("d.pptx").toString(), null, false, null);
        assertFalse(result.isSuccess());
        assertEquals("busy", result.getFailureKind());
        assertEquals("IMAGES_BUSY", com.checkba.service.ai.PptOutcome.payload("错误：PPTX 生成失败: " + result.getError(), "x").get("code"));
        assertEquals(java.util.List.of(1), result.getMissingPages());
    }

    /** dev-board#2226: the component is started before the first request, and its failure reaches the caller as a sentence. */
    @Test
    void asksTheDesktopToStartTheServicesARequestNeeds() throws Exception {
        try (var desktop = new com.checkba.testsupport.FakeDesktopServices()) {
            server.createContext("/api/pdf/ocr-markdown-local", ex -> respond(ex, 200, "{\"data\":{\"markdown\":\"text\"}}"));
            startServer();
            client.setStarter(desktop.starter());
            assertEquals("text", client.ocrPdfToMarkdown("/synthetic.pdf"));
            assertEquals(java.util.List.of("mineru-service", "pptx-service"), desktop.asked);

            desktop.failsToStart("mineru-service", "MinerU could not start.");
            assertEquals("MinerU could not start.", assertThrows(IllegalStateException.class,
                    () -> client.ocrPdfToMarkdown("/synthetic.pdf")).getMessage());

            desktop.failsToStart("pptx-service", "PPT could not start.");
            assertFalse(client.isHealthy());
            assertEquals("PPT could not start.", client.startFailure());
        }
    }

    /** dev-board#2226: MinerU only improves the editable export; the export runs without it. */
    @Test
    void editableExportStartsWithoutMineru() throws Exception {
        try (var desktop = new com.checkba.testsupport.FakeDesktopServices()) {
            server.createContext("/api/projects/P/export/editable-pptx", ex -> respond(ex, 202, "{\"data\":{\"task_id\":\"T\"}}"));
            startServer();
            client.setStarter(desktop.starter());
            desktop.failsToStart("mineru-service", "MinerU could not start.");
            assertEquals("T", client.startExportEditable("P", "deck.pptx", null));
        }
    }

    /** dev-board#2226: a background task counts as work even while nobody polls it, until the service says it ended. */
    @Test
    void aStartedBackgroundTaskIsInUseUntilItEnds() {
        var state = new java.util.concurrent.atomic.AtomicReference<>("PROCESSING");
        server.createContext("/api/projects/P/export/editable-pptx", ex -> respond(ex, 202, "{\"data\":{\"task_id\":\"T\"}}"));
        server.createContext("/api/projects/P/tasks/T", ex -> respond(ex, 200, "{\"data\":{\"status\":\"" + state.get() + "\"}}"));
        startServer();
        client.startExportEditable("P", "deck.pptx", null);
        assertTrue(client.inUse());
        state.set("COMPLETED");
        assertFalse(client.inUse());
    }

    private final java.util.concurrent.atomic.AtomicLong nowMs = new java.util.concurrent.atomic.AtomicLong(1_000_000);

    /** Starts a background task whose status request is answered by {@code status}, and freezes the client's clock. */
    private void startBackgroundTask(com.sun.net.httpserver.HttpHandler status) {
        server.createContext("/api/projects/P/export/editable-pptx", ex -> respond(ex, 202, "{\"data\":{\"task_id\":\"T\"}}"));
        server.createContext("/api/projects/P/tasks/T", status);
        startServer();
        client.clock = nowMs::get;
        client.startExportEditable("P", "deck.pptx", null);
    }

    private boolean inUseAfterMinutes(long minutes) {
        nowMs.addAndGet(minutes * 60_000);
        return client.inUse();
    }

    @Test
    void aQueuedBackgroundTaskIsInUse() {
        startBackgroundTask(ex -> respond(ex, 200, "{\"data\":{\"status\":\"PENDING\"}}"));
        for (int i = 0; i < 9; i++) assertTrue(inUseAfterMinutes(10));
    }

    /** Hours are fine as long as pages keep coming. */
    @Test
    void aBackgroundTaskStaysInUseForAsLongAsItMakesProgress() {
        var page = new java.util.concurrent.atomic.AtomicInteger();
        startBackgroundTask(ex -> respond(ex, 200,
                "{\"data\":{\"status\":\"PROCESSING\",\"progress\":{\"completed\":" + page.get() / 6 + "}}}"));
        for (int i = 0; i < 36; i++) {
            page.incrementAndGet();
            assertTrue(inUseAfterMinutes(10), "after " + (i + 1) * 10 + " minutes");
        }
    }

    @Test
    void anUnclearAnswerKeepsTheBackgroundTask() {
        var answer = new java.util.concurrent.atomic.AtomicReference<>("busy");
        startBackgroundTask(ex -> {
            switch (answer.get()) {
                case "busy" -> respond(ex, 500, "{}");
                case "unknown" -> respond(ex, 404, "{}");
                case "garbled" -> respond(ex, 200, "<html>");
                case "dropped" -> ex.close();
                default -> respond(ex, 200, "{\"data\":{\"status\":\"" + answer.get() + "\"}}");
            }
        });
        for (String unclear : java.util.List.of("busy", "unknown", "garbled", "dropped")) {
            answer.set(unclear);
            assertTrue(inUseAfterMinutes(10), unclear);
            answer.set("PROCESSING");
            assertTrue(inUseAfterMinutes(10), "recovered after " + unclear);
        }
        answer.set("FAILED");
        assertFalse(inUseAfterMinutes(10));
    }

    @Test
    void aServiceThatNeverAnswersIsLetGoAfterHalfAnHour() {
        startBackgroundTask(ex -> respond(ex, 500, "{}"));
        assertTrue(inUseAfterMinutes(10));
        assertTrue(inUseAfterMinutes(10));
        assertFalse(inUseAfterMinutes(10));
    }

    @Test
    void aTaskThatStopsMovingIsLetGoAfterThreeHours() {
        startBackgroundTask(ex -> respond(ex, 200, "{\"data\":{\"status\":\"PROCESSING\"}}"));
        assertTrue(inUseAfterMinutes(10), "the first answer is news");
        for (int i = 0; i < 17; i++) assertTrue(inUseAfterMinutes(10));
        assertFalse(inUseAfterMinutes(10));
    }

    /** A night asleep is one question late, not eight hours without an answer. */
    @Test
    void aSleepingComputerDoesNotUseUpTheLimits() {
        startBackgroundTask(ex -> respond(ex, 500, "{}"));
        assertTrue(inUseAfterMinutes(8 * 60));
    }
}
