// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import com.checkba.service.pack.LocalServiceStarter;
import com.checkba.service.pack.OptionalComponents;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.service.LangText;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * PPTX 服务客户端
 * 
 * 封装对 banana-slides Python 微服务的 HTTP 调用。
 * banana-slides 服务运行在 Docker 容器中，提供 AI 驱动的 PPTX 生成能力。
 * 
 * 核心 API:
 * - POST /api/projects - 创建项目
 * - POST /api/projects/{id}/generate/outline - 生成大纲
 * - POST /api/projects/{id}/generate/descriptions - 生成描述
 * - POST /api/projects/{id}/generate/images - 生成幻灯片图片
 * - GET /api/projects/{id}/export/pptx - 导出 PPTX
 */
@Service
public class PptxServiceClient {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PptxServiceClient.class);

    @Value("${external.pptx-service.base-url:http://localhost:5001}")
    private String baseUrl;

    @Value("${external.pptx-service.timeout:120}")
    private int timeoutSeconds;

    /** 供测试把 baseUrl 指向本地 stub HTTP server（生产环境走上面的 @Value 注入）。 */
    void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    /** 供测试设置超时（默认构造不经 Spring @Value 注入时 timeoutSeconds 恒为 0）。 */
    void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    private static final int POLL_INTERVAL_MS = 2000; // 轮询间隔 2 秒
    private static final int MAX_POLL_ATTEMPTS = 300;  // 最大轮询次数 (10 分钟)

    /**
     * AI PPT 的图像生成模型（OpenRouter 上的 Nano Banana Pro），幻灯片图与可编辑导出的
     * 干净背景图都用它。
     *
     * <p>刻意<b>不</b>进 {@code AllowedModels}：图像模型按张计费，没有 prompt/completion
     * 单价，塞进白名单会破坏「每个模型都有输入/输出单价、可按输入长度分档」这个前提。
     * 代价是这部分花费目前不进 token_usage 记账，见 pptx-service/UPGRADE_CHECKBA.md。
     */
    public static final String IMAGE_MODEL = "google/gemini-3-pro-image-preview";

    /**
     * Progress callback interface for reporting generation progress.
     * Called at each stage of PPTX generation to report progress and status.
     */
    @FunctionalInterface
    public interface ProgressCallback {
        /**
         * Called when progress is made during PPTX generation.
         * 
         * @param progress Progress percentage (0-100)
         * @param stage Current stage identifier (e.g., "creating_project", "generating_outline")
         * @param message Human-readable progress message
         */
        void onProgress(int progress, String stage, String message);
    }

    // 企业洁净版没有 pptx-service：本地扫描件 OCR 由后端直接调 mineru-service（dev-board#1941）
    @Value("${external.mineru-service.base-url:}")
    private String mineruBaseUrl = "";

    /**
     * dev-board#2266: calls that keep pptx-service working (a deck generation, a task being polled, an export or
     * conversion). The desktop does not restart the service onto an upgraded component while this is above zero.
     */
    private final java.util.concurrent.atomic.AtomicInteger inUse = new java.util.concurrent.atomic.AtomicInteger();

    /** dev-board#2226: starts pptx-service / mineru-service on first use; a no-op outside the desktop app. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LocalServiceStarter starter = LocalServiceStarter.NONE;

    void setStarter(LocalServiceStarter starter) { this.starter = starter; }

    /**
     * Generations and exports that pptx-service runs in the background after it answered the start request:
     * task id -> what is known about it. A record goes away when the service says COMPLETED or FAILED. An unclear
     * answer (timeout, refused connection, HTTP error, unreadable body) keeps it: a busy service answers late, and
     * a stop would lose the work. When the process really is gone the record costs nothing, there is nothing left
     * to stop, and pptx-service marks the interrupted task FAILED on its next start.
     */
    private static final class BackgroundTask {
        final String projectId;
        volatile String lastAnswer;
        BackgroundTask(String projectId) { this.projectId = projectId; }
    }

    private final Map<String, BackgroundTask> backgroundTasks = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The two ways a hung service is let go, so that it does not stay in memory until the app quits. Neither is a
     * limit on how long a task may take: any readable answer resets the first, any change in any task the second.
     */
    static final long NO_ANSWER_LIMIT_MS = 30 * 60 * 1000L;
    static final long NO_PROGRESS_LIMIT_MS = 3 * 60 * 60 * 1000L;
    /** The desktop asks about every ten minutes. A longer gap is a sleeping computer and must not count in full. */
    private static final long MAX_STEP_MS = 15 * 60 * 1000L;

    /** Replaced in tests. */
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    private long lastAsked;
    private long noAnswerMs;
    private long noProgressMs;

    /**
     * A call is running, or a background task nobody is polling at the moment has not finished. The desktop
     * neither restarts nor stops the service while this is true. It asks with a 3 s limit, hence the short timeout.
     */
    public synchronized boolean inUse() {
        long now = clock.getAsLong();
        long step = Math.max(0, Math.min(now - lastAsked, MAX_STEP_MS));
        lastAsked = now;
        if (inUse.get() > 0 || backgroundTasks.isEmpty()) {
            noAnswerMs = 0;
            noProgressMs = 0;
            return inUse.get() > 0;
        }
        List<String> asked = List.copyOf(backgroundTasks.keySet());
        boolean answered = false;
        boolean changed = false;
        for (String taskId : asked) {
            BackgroundTask task = backgroundTasks.get(taskId);
            JSONObject status;
            try {
                status = backgroundTaskStatus(taskId, task);
            } catch (Exception e) {
                break; // the service does not answer; asking about the other tasks would only add their timeouts
            }
            if (status == null) continue;
            answered = true;
            if (isTaskOver(status)) {
                backgroundTasks.remove(taskId);
                changed = true;
            } else if (!status.toString().equals(task.lastAnswer)) {
                task.lastAnswer = status.toString();
                changed = true;
            }
        }
        noAnswerMs = answered ? 0 : noAnswerMs + step;
        noProgressMs = changed ? 0 : noProgressMs + step;
        if (noAnswerMs >= NO_ANSWER_LIMIT_MS || noProgressMs >= NO_PROGRESS_LIMIT_MS) {
            log.warn("pptx-service looks hung ({} min without an answer, {} min without progress); no longer waiting for {}",
                    noAnswerMs / 60_000, noProgressMs / 60_000, asked);
            asked.forEach(backgroundTasks::remove);
        }
        return !backgroundTasks.isEmpty();
    }

    /** The task as the service reports it; null when the answer says nothing usable about it. */
    private JSONObject backgroundTaskStatus(String taskId, BackgroundTask task) {
        try (HttpResponse resp = HttpRequest.get(baseUrl + "/api/projects/" + task.projectId + "/tasks/" + taskId)
                .timeout(1500).execute()) {
            JSONObject status = resp.getStatus() == 200 ? JSONUtil.parseObj(resp.body()).getJSONObject("data") : null;
            return status == null || status.getStr("status") == null ? null : status;
        }
    }

    private static boolean isTaskOver(JSONObject status) {
        String state = status.getStr("status");
        return "COMPLETED".equals(state) || "FAILED".equals(state);
    }

    private String started(String projectId, String taskId) {
        if (taskId != null) {
            synchronized (this) {
                if (backgroundTasks.isEmpty()) { // the time before the first task counts for neither limit
                    lastAsked = clock.getAsLong();
                    noAnswerMs = 0;
                    noProgressMs = 0;
                }
                backgroundTasks.put(taskId, new BackgroundTask(projectId));
            }
        }
        return taskId;
    }

    /**
     * The address of a running pptx-service; {@code alsoNeeded} lists services the request needs behind it.
     *
     * @throws IllegalStateException with a sentence for the user when one of them could not start
     */
    private String service(String... alsoNeeded) {
        String[] names = java.util.Arrays.copyOf(alsoNeeded, alsoNeeded.length + 1);
        names[alsoNeeded.length] = "pptx-service";
        String failure = starter.ensure(names);
        if (failure != null) throw new IllegalStateException(failure);
        return baseUrl;
    }

    /** Why the service is not healthy, as a sentence for the user; null when the desktop has no reason on record. */
    public String startFailure() {
        return starter.ensure(OptionalComponents.byService("pptx-service").excluded() ? "mineru-service" : "pptx-service");
    }

    public void setMineruBaseUrl(String url) { this.mineruBaseUrl = url; }

    private com.checkba.service.ocr.MineruOcrClient mineruOcr() {
        String failure = starter.ensure("mineru-service");
        if (failure != null) throw new IllegalStateException(failure);
        return new com.checkba.service.ocr.MineruOcrClient(mineruBaseUrl, 600);
    }

    /**
     * The service that answers local scanned-PDF OCR is up: pptx-service in the standard build,
     * mineru-service itself in the clean build.
     */
    public boolean isLocalOcrHealthy() {
        if (OptionalComponents.byService("pptx-service").excluded()) {
            try {
                return mineruOcr().isHealthy();
            } catch (IllegalStateException e) {
                return false; // could not start; startFailure() has the sentence
            }
        }
        return isHealthy();
    }

    /**
     * 健康检查
     */
    public boolean isHealthy() {
        // 企业洁净版不含 pptx-service：不去探测端口（开发态默认 5001），一律视为不可用
        if (OptionalComponents.byService("pptx-service").excluded()) return false;
        try {
            HttpResponse resp = HttpRequest.get(service() + "/health")
                    .timeout(5000)
                    .execute();
            return resp.getStatus() == 200;
        } catch (Exception e) {
            log.warn("PPTX service health check failed: {}", LogSafe.why(e));
            return false;
        }
    }

    /**
     * The installed pptx-service forwards the OpenRouter provider object (zero data retention), shown by
     * /health capabilities.provider_routing (#2274). Components installed before 0.94.4 lack it and send
     * PPT text/image calls without the filter; the proper update path is dev-board#2266.
     */
    public boolean supportsProviderRouting() {
        return Boolean.TRUE.equals(providerRoutingSupport());
    }

    /**
     * dev-board#2266: {@code TRUE} / {@code FALSE} = the running component does / does not report provider_routing;
     * {@code null} = it could not be asked (not started yet, busy past the timeout, unreachable). Callers must not
     * read {@code null} as "too old".
     */
    public Boolean providerRoutingSupport() {
        return capability("provider_routing");
    }

    /**
     * The running component asks image-only models (microsoft/mai-image-*) for image output alone. Older packs ask
     * for ["text", "image"], which OpenRouter refuses for those models (404), so every slide would fail. Same
     * three states as {@link #providerRoutingSupport()}.
     */
    public Boolean imageModalitiesSupport() {
        return capability("image_modalities");
    }

    /** Image models that only produce images (no text part); see {@link #imageModalitiesSupport()}. */
    public static boolean isImageOnlyModel(String model) {
        return model != null && model.startsWith("microsoft/mai-image");
    }

    private Boolean capability(String name) {
        if (OptionalComponents.byService("pptx-service").excluded()) return Boolean.FALSE;
        try (HttpResponse resp = HttpRequest.get(service() + "/health").timeout(5000).execute()) {
            if (resp.getStatus() != 200) return null;
            JSONObject caps = JSONUtil.parseObj(resp.body()).getJSONObject("capabilities");
            return caps != null && caps.getBool(name, false);
        } catch (Exception e) {
            log.warn("PPTX service capability check failed: {}", LogSafe.why(e));
            return null;
        }
    }

    /**
     * 创建 PPTX 项目
     * 
     * @param topic PPT 主题/想法
     * @return 项目 ID
     */
    public String createProject(String topic) {
        return createProject(topic, null);
    }

    public String createProject(String topic, String templateStyle) {
        log.info("Creating PPTX project with topic: {}", LogSafe.chars(topic));
        
        JSONObject body = new JSONObject();
        body.set("creation_type", "idea");
        body.set("idea_prompt", topic);
        body.set("template_style", presentationStyle(templateStyle));
        
        HttpResponse resp = HttpRequest.post(service() + "/api/projects")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(timeoutSeconds * 1000)
                .execute();
        
        if (resp.getStatus() != 201 && resp.getStatus() != 200) {
            throw new RuntimeException("Failed to create project: " + resp.body());
        }
        
        JSONObject result = JSONUtil.parseObj(resp.body());
        String projectId = result.getJSONObject("data").getStr("project_id");
        log.info("PPTX project created: {}", projectId);
        return projectId;
    }

    private static String presentationStyle(String requestedStyle) {
        String quality = LangText.of(
                "保证清晰的标题层级、对齐网格、可读字号和充分的文字背景对比；用有意义的分组、对照表和图表组织信息。"
                        + "同一论点及其证据尽量放在同页，不为凑页数拆散相关内容，不用装饰填补空洞。",
                "Use clear title hierarchy, aligned grids, readable type and strong text/background contrast. "
                        + "Organize information into meaningful groups, comparisons and charts. Keep a claim and its evidence "
                        + "together; do not split related content to inflate page counts or use decoration to conceal empty content.");
        if (requestedStyle != null && !requestedStyle.isBlank()) {
            return requestedStyle.trim() + "\n\n" + quality;
        }
        return LangText.of(
                "商务演示风格：深蓝主色、浅蓝灰背景、青色强调色，保持全稿配色一致。",
                "Business presentation: navy primary color, pale blue-gray backgrounds and teal accents, consistent throughout.")
                + "\n\n" + quality;
    }

    /**
     * 生成大纲
     * 
     * @param projectId 项目 ID
     * @param language 输出语言 (zh/en/ja/auto)
     * @param modelConfig 模型配置（可选）
     * @return 生成的页面列表
     */
    public JSONArray generateOutline(String projectId, String language, ModelConfig modelConfig) {
        inUse.incrementAndGet(); try {
        log.info("Generating outline for project: {}", projectId);
        
        JSONObject body = new JSONObject();
        body.set("language", language != null ? language : "zh");
        
        // 添加模型配置（如果提供）
        if (modelConfig != null) {
            body.set("model_config", modelConfig.toJson());
        }
        
        HttpResponse resp = HttpRequest.post(service() + "/api/projects/" + projectId + "/generate/outline")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(timeoutSeconds * 1000)
                .execute();
        
        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to generate outline: " + resp.body());
        }
        
        JSONObject result = JSONUtil.parseObj(resp.body());
        JSONArray pages = result.getJSONObject("data").getJSONArray("pages");
        log.info("Outline generated: {} pages", pages.size());
        return pages;
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 生成描述（异步，需要轮询）
     * 
     * @param projectId 项目 ID
     * @param language 输出语言
     * @param modelConfig 模型配置（可选）
     * @return 任务 ID
     */
    public String startGenerateDescriptions(String projectId, String language, ModelConfig modelConfig) {
        log.info("Starting description generation for project: {}", projectId);
        
        JSONObject body = new JSONObject();
        body.set("language", language != null ? language : "zh");
        body.set("max_workers", 5);
        
        // 添加模型配置（如果提供）
        if (modelConfig != null) {
            body.set("model_config", modelConfig.toJson());
        }
        
        HttpResponse resp = HttpRequest.post(service() + "/api/projects/" + projectId + "/generate/descriptions")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(timeoutSeconds * 1000)
                .execute();
        
        if (resp.getStatus() != 202 && resp.getStatus() != 200) {
            throw new RuntimeException("Failed to start description generation: " + resp.body());
        }
        
        JSONObject result = JSONUtil.parseObj(resp.body());
        String taskId = result.getJSONObject("data").getStr("task_id");
        log.info("Description generation started, task_id: {}", taskId);
        return started(projectId, taskId);
    }

    /**
     * 生成图片（异步，需要轮询）
     * 
     * @param projectId 项目 ID
     * @param language 输出语言
     * @param templateStyle 风格描述（可选）
     * @param modelConfig 模型配置（可选）
     * @return 任务 ID
     */
    public String startGenerateImages(String projectId, String language, String templateStyle, ModelConfig modelConfig) {
        return startGenerateImages(projectId, language, modelConfig, null);
    }

    /** Draws slide pictures; {@code pageIds} limits it to those pages (null = all). */
    public String startGenerateImages(String projectId, String language, ModelConfig modelConfig, List<String> pageIds) {
        log.info("Starting image generation for project: {}", projectId);
        
        JSONObject body = new JSONObject();
        body.set("language", language != null ? language : "zh");
        body.set("max_workers", 8);
        body.set("use_template", true);
        if (pageIds != null && !pageIds.isEmpty()) body.set("page_ids", pageIds);
        
        // 添加模型配置（如果提供）
        if (modelConfig != null) {
            body.set("model_config", modelConfig.toJson());
        }
        
        HttpResponse resp = HttpRequest.post(service() + "/api/projects/" + projectId + "/generate/images")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(timeoutSeconds * 1000)
                .execute();
        
        if (resp.getStatus() != 202 && resp.getStatus() != 200) {
            throw new RuntimeException("Failed to start image generation: " + resp.body());
        }
        
        JSONObject result = JSONUtil.parseObj(resp.body());
        String taskId = result.getJSONObject("data").getStr("task_id");
        log.info("Image generation started, task_id: {}", taskId);
        return started(projectId, taskId);
    }

    public String startAsset(String projectId, String prompt, String ratio, ModelConfig config) {
        JSONObject body = new JSONObject();
        body.set("prompt", prompt); body.set("aspect_ratio", ratio); body.set("model_config", config.toJson());
        try (HttpResponse response = HttpRequest.post(service() + "/api/projects/" + projectId + "/materials/generate")
                .header("Content-Type", "application/json").body(body.toString()).timeout(30000).execute()) {
            if (response.getStatus() != 202) throw new IllegalStateException("Material request was not accepted");
            String id = JSONUtil.parseObj(response.body()).getJSONObject("data").getStr("task_id");
            if (id == null || id.isBlank()) throw new IllegalStateException("Missing material task ID");
            return started(projectId, id);
        }
    }

    public byte[] readAsset(String serviceProjectId, String relativeUrl) {
        inUse.incrementAndGet(); try {
        // Only fetch the task's own local service image; never arbitrary upstream URLs.
        if (relativeUrl == null || !relativeUrl.startsWith("/files/" + serviceProjectId + "/materials/")
                || relativeUrl.contains("..") || relativeUrl.contains("?") || relativeUrl.contains("%"))
            throw new IllegalArgumentException("Invalid material URL");
        try (HttpResponse response = HttpRequest.get(service() + relativeUrl).setFollowRedirects(false).timeout(30000).executeAsync()) {
            if (response.getStatus() != 200) throw new IllegalStateException("Material download failed");
            byte[] data;
            try (var stream = response.bodyStream()) { data = stream.readNBytes(12 * 1024 * 1024 + 1); }
            catch (java.io.IOException e) { throw new IllegalStateException("Material read failed"); }
            if (data.length == 0 || data.length > 12 * 1024 * 1024) throw new IllegalStateException("Invalid material size");
            return data;
        }
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 查询任务状态
     * 
     * @param projectId 项目 ID
     * @param taskId 任务 ID
     * @return 任务状态对象
     */
    public JSONObject getTaskStatus(String projectId, String taskId) {
        HttpResponse resp = HttpRequest.get(service() + "/api/projects/" + projectId + "/tasks/" + taskId)
                .timeout(10000)
                .execute();
        
        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to get task status: " + resp.body());
        }
        
        JSONObject status = JSONUtil.parseObj(resp.body()).getJSONObject("data");
        if (isTaskOver(status)) backgroundTasks.remove(taskId);
        return status;
    }

    /** waitForTask* 系列的 status 是否为 FAILED（区别于「无结构化信息」的 null）。 */
    private static boolean isTaskFailed(JSONObject status) {
        return status != null && "FAILED".equals(status.getStr("status"));
    }

    /**
     * 从一次 waitForTask* 的返回中提取可读的失败原因。status 为 null（轮询被中断/超时/
     * COMPLETED 但零成功项）时没有结构化信息可给，返回 null；FAILED 时取 error_message，
     * 缺失或空白同样返回 null——调用方据此决定要不要在拼出的错误文案里附上详情。
     */
    private static String taskFailureDetail(JSONObject status) {
        if (status == null) return null;
        String error = status.getStr("error_message");
        return (error != null && !error.isBlank()) ? error : null;
    }

    /**
     * 等待任务完成
     *
     * @param projectId 项目 ID
     * @param taskId 任务 ID
     * @return 任务最终状态对象 (JSON)；成功或 FAILED（带 error_message，供调用方读出真实失败
     *         原因）都会返回该对象；轮询被中断/超时/COMPLETED 但零成功项这类无结构化信息可给的
     *         情形仍返回 null，调用方需用 {@link #isTaskFailed(JSONObject)} 判定失败态。
     */
    public JSONObject waitForTask(String projectId, String taskId) {
        inUse.incrementAndGet(); try {
        log.info("Waiting for task {} to complete...", taskId);
        
        for (int i = 0; i < MAX_POLL_ATTEMPTS; i++) {
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            
            JSONObject status;
            try {
                status = getTaskStatus(projectId, taskId);
            } catch (Exception e) {
                // 单次瞬时网络错误（连接被断/一次 502/503）不该直接掀翻整条正在跑的多阶段生成——
                // 底层任务在 pptx-service 那边可能还在正常继续，只是这一次轮询请求本身失败了。
                // 跳过这一轮，POLL_INTERVAL_MS 后再试；连续失败到耗尽 MAX_POLL_ATTEMPTS
                // 会走既有的超时兜底（return null），不会无限重试（审计条目）。
                log.warn("Task {} status poll failed transiently (attempt {}/{}), will retry: {}",
                        taskId, i + 1, MAX_POLL_ATTEMPTS, LogSafe.why(e));
                continue;
            }
            String taskStatus = status.getStr("status");

            if ("COMPLETED".equals(taskStatus)) {
                // 额外验证：检查是否有实际完成的项目
                JSONObject progress = status.getJSONObject("progress");
                if (progress != null) {
                    int completed = progress.getInt("completed", 0);
                    int total = progress.getInt("total", 0);
                    
                    if (completed == 0 && total > 0) {
                        // 任务状态是完成，但没有任何成功项目，视为失败
                        log.error("Task {} marked as COMPLETED but no items succeeded (0/{})", taskId, total);
                        return null;
                    }
                    
                    log.info("Task {} completed successfully: {}/{}", taskId, completed, total);
                } else {
                    log.info("Task {} completed successfully", taskId);
                }
                return status;
            } else if ("FAILED".equals(taskStatus)) {
                String error = status.getStr("error_message");
                log.error("Task {} failed: {}", taskId, LogSafe.chars(error));
                // 此前这里返回 null，error_message 只进日志——调用方拿到 null 就只能硬编码
                // "Description generation failed" / "Image generation failed" 这类通用文案，
                // "api key 无效" "配额用尽" "模型 id 写错" 在用户眼里全长一个样，无从自救。
                // 返回 status（带着 error_message）而不是 null，让调用方能把真实原因拼进去。
                return status;
            }

            // 打印进度
            JSONObject progress = status.getJSONObject("progress");
            if (progress != null) {
                log.debug("Task {} progress: {}/{}", taskId, 
                        progress.getInt("completed", 0), 
                        progress.getInt("total", 0));
            }
        }
        
        log.error("Task {} timed out after {} attempts", taskId, MAX_POLL_ATTEMPTS);
        return null;
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 导出 PPTX
     * 
     * @param projectId 项目 ID
     * @param filename 文件名
     * @return 下载 URL
     */
    public String exportPptx(String projectId, String filename) {
        inUse.incrementAndGet(); try {
        log.info("Exporting PPTX for project: {}", projectId);
        
        String url = service() + "/api/projects/" + projectId + "/export/pptx";
        if (filename != null && !filename.isEmpty()) {
            url += "?filename=" + filename;
        }
        
        HttpResponse resp = HttpRequest.get(url)
                .timeout(timeoutSeconds * 1000)
                .execute();
        
        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to export PPTX: " + resp.body());
        }
        
        JSONObject result = JSONUtil.parseObj(resp.body());
        String downloadUrl = result.getJSONObject("data").getStr("download_url");
        log.info("PPTX exported, download URL: {}", LogSafe.chars(downloadUrl));
        return downloadUrl;
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 下载 PPTX 文件到本地
     * 
     * @param downloadUrl 下载路径（相对路径）
     * @param localPath 本地保存路径
     * @return 保存的文件路径
     */
    public String downloadPptx(String downloadUrl, String localPath) {
        inUse.incrementAndGet(); try {
        if (downloadUrl == null || downloadUrl.isBlank()) {
            // 调用方从任务状态的 progress 对象里读 download_url——那个对象存在（不会走
            // null-progress 兜底分支）但恰好没带这个字段时，此前会直接拼出
            // baseUrl + "null" 去请求，真正发生的是 404，报出来的是
            // "Failed to download PPTX: HTTP 404"，看着像路由/网络问题，
            // 实际是响应压根没给 download_url（审计条目）。在真正发请求之前单独识别出来。
            throw new RuntimeException("Failed to download PPTX: task response is missing download_url "
                    + "(the export/conversion task may not have finished writing its result yet)");
        }
        log.info("Downloading PPTX from {} to {}", LogSafe.chars(downloadUrl), LogSafe.chars(localPath));

        String fullUrl = service() + downloadUrl;
        
        HttpResponse resp = HttpRequest.get(fullUrl)
                .timeout(timeoutSeconds * 1000)
                .execute();
        
        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to download PPTX: HTTP " + resp.getStatus());
        }

        byte[] bytes = resp.bodyBytes();
        // 只校验 HTTP 200 远远不够：pptx-service 偶发返回空 body 或一段 JSON 错误信息，
        // 此前这里无条件写盘、无条件返回成功路径——上游据此 setSuccess(true)，PptxTools
        // 把可能是 0 字节甚至根本不是 PPTX 的文件注册进项目文件库，回给用户"PPTX 生成成功！"，
        // 全链路没有一处会发现文件是空的。PPTX 是 ZIP 容器，魔数恒为 PK\x03\x04，一并校验。
        if (bytes == null || bytes.length == 0) {
            throw new RuntimeException("Failed to download PPTX: empty response body");
        }
        if (!isPptxMagic(bytes)) {
            throw new RuntimeException("Failed to download PPTX: response is not a valid PPTX file (bad magic number)");
        }

        try {
            Path path = Paths.get(localPath);
            Files.createDirectories(path.getParent());

            try (FileOutputStream fos = new FileOutputStream(localPath)) {
                fos.write(bytes);
            }

            log.info("PPTX downloaded to: {}", LogSafe.chars(localPath));
            return localPath;
        } catch (Exception e) {
            throw new RuntimeException("Failed to save PPTX: " + e.getMessage(), e);
        }
        } finally { inUse.decrementAndGet(); }
    }

    /** PPTX（Office Open XML）本质是 ZIP 容器，前 4 字节魔数恒为 PK\x03\x04。 */
    private static boolean isPptxMagic(byte[] bytes) {
        return bytes.length >= 4
                && bytes[0] == 0x50 // 'P'
                && bytes[1] == 0x4B // 'K'
                && bytes[2] == 0x03
                && bytes[3] == 0x04;
    }

    /**
     * 一键生成 PPTX（同步版本）- 默认导出可编辑版本
     * 
     * 这是一个便捷方法，封装了完整的生成流程：
     * 1. 创建项目
     * 2. 生成大纲
     * 3. 生成描述（等待完成）
     * 4. 生成图片（等待完成）
     * 5. 导出 PPTX（可编辑版本）
     * 6. 下载到本地
     * 
     * @param topic PPT 主题
     * @param language 输出语言
     * @param templateStyle 风格描述（可选）
     * @param localSavePath 本地保存路径
     * @param modelConfig 模型配置（可选，用于传递用户选择的模型）
     * @return 生成结果
     */
    public PptxGenerationResult generatePptxSync(String topic, String language, 
                                                  String templateStyle, String localSavePath,
                                                  ModelConfig modelConfig) {
        // 默认导出可编辑版本
        return generatePptxSync(topic, language, templateStyle, localSavePath, modelConfig, true);
    }
    
    /**
     * 一键生成 PPTX（同步版本）- 可选择导出类型
     * 
     * 这是一个便捷方法，封装了完整的生成流程：
     * 1. 创建项目
     * 2. 生成大纲
     * 3. 生成描述（等待完成）
     * 4. 生成图片（等待完成）
     * 5. 导出 PPTX（根据 exportEditable 参数选择可编辑或纯图片版本）
     * 6. 下载到本地
     * 
     * @param topic PPT 主题
     * @param language 输出语言
     * @param templateStyle 风格描述（可选）
     * @param localSavePath 本地保存路径
     * @param modelConfig 模型配置（可选，用于传递用户选择的模型）
     * @param exportEditable 是否导出可编辑版本（true=可编辑，false=纯图片）
     * @return 生成结果
     */
    public PptxGenerationResult generatePptxSync(String topic, String language, 
                                                  String templateStyle, String localSavePath,
                                                  ModelConfig modelConfig, boolean exportEditable) {
        inUse.incrementAndGet(); try {
        log.info("Starting synchronous PPTX generation: {}, exportEditable={}", 
                LogSafe.chars(topic), exportEditable);
        if (modelConfig != null) {
            log.info("Using model config: provider={}, textModel={}, imageModel={}", 
                    modelConfig.getProvider(), modelConfig.getTextModel(), modelConfig.getImageModel());
        }
        
        PptxGenerationResult result = new PptxGenerationResult();
        
        try {
            // 1. 创建项目
            String projectId = createProject(topic, templateStyle);
            result.setProjectId(projectId);
            
            // 2. 生成大纲（传递模型配置）
            JSONArray pages = generateOutline(projectId, language, modelConfig);
            result.setPagesCount(pages.size());
            
            // 3. 生成描述（传递模型配置）
            String descTaskId = startGenerateDescriptions(projectId, language, modelConfig);
            JSONObject descTaskResult = waitForTask(projectId, descTaskId);
            if (descTaskResult == null || isTaskFailed(descTaskResult)) {
                result.setSuccess(false);
                String detail = taskFailureDetail(descTaskResult);
                result.setError(detail != null ? "Description generation failed: " + detail : "Description generation failed");
                return result;
            }

            // 4. 生成图片（传递模型配置）
            String imgTaskId = startGenerateImages(projectId, language, templateStyle, modelConfig);
            JSONObject imgTaskResult = waitForTask(projectId, imgTaskId);
            if (imgTaskResult == null || isTaskFailed(imgTaskResult)) {
                result.setSuccess(false);
                String detail = taskFailureDetail(imgTaskResult);
                result.setError(detail != null ? "Image generation failed: " + detail : "Image generation failed");
                return result;
            }
            
            // 提取警告信息
            if (imgTaskResult.containsKey("progress")) {
                JSONObject progress = imgTaskResult.getJSONObject("progress");
                if (progress.containsKey("warnings")) {
                    JSONArray warningsJson = progress.getJSONArray("warnings");
                    if (warningsJson != null && !warningsJson.isEmpty()) {
                        result.setWarnings(warningsJson.toList(String.class));
                    }
                }
            }
            
            // 5. 导出 PPTX（根据参数选择可编辑或纯图片版本）
            String filename = "presentation_" + projectId + ".pptx";
            String downloadUrl;
            
            if (exportEditable) {
                result.setEditableRequested(true);
                // 导出可编辑版本（使用 MinerU 解析）
                // 传递模型配置用于生成干净背景图
                log.info("Exporting editable PPTX for project: {}", projectId);
                try {
                    String editableTaskId = startExportEditable(projectId, filename, modelConfig);
                    JSONObject editableTaskResult = waitForTask(projectId, editableTaskId);

                    if (editableTaskResult != null && !isTaskFailed(editableTaskResult)) {
                        JSONObject editableProgress = editableTaskResult.getJSONObject("progress");
                        if (editableProgress != null) {
                            downloadUrl = editableProgress.getStr("download_url");
                            String exportedFilename = editableProgress.getStr("filename");
                            if (exportedFilename != null) {
                                filename = exportedFilename;
                            }
                            result.setEditable(true);
                            log.info("Editable PPTX export completed: {}", LogSafe.chars(downloadUrl));
                        } else {
                            // 可编辑导出失败，回退到纯图片版本
                            log.warn("Editable export task completed but no progress info, falling back to image-only export");
                            downloadUrl = exportPptx(projectId, filename);
                            result.setEditable(false);
                            result.editableFellBack("no_progress", null);
                        }
                    } else {
                        // 可编辑导出失败，回退到纯图片版本（这是软失败，不设 result.setError——
                        // 整体仍按纯图片版本成功收尾；detail 非空时把真实原因写进日志，方便排查
                        // 为什么好端端的可编辑版本又回退了，而不是让用户和支持一起去猜）
                        String detail = taskFailureDetail(editableTaskResult);
                        log.warn("Editable export failed{}, falling back to image-only export",
                                LogSafe.chars(detail != null ? ": " + detail : ""));
                        downloadUrl = exportPptx(projectId, filename);
                        result.setEditable(false);
                        result.editableFellBack("task_failed", detail);
                    }
                } catch (Exception e) {
                    // 可编辑导出异常，回退到纯图片版本
                    log.warn("Editable export exception: {}, falling back to image-only export", LogSafe.why(e));
                    downloadUrl = exportPptx(projectId, filename);
                    result.setEditable(false);
                    result.editableFellBack("error", null);
                }
            } else {
                // 导出纯图片版本
                downloadUrl = exportPptx(projectId, filename);
                result.setEditable(false);
            }
            
            result.setDownloadUrl(downloadUrl);
            
            // 6. 下载到本地
            if (localSavePath != null && !localSavePath.isEmpty()) {
                String savedPath = downloadPptx(downloadUrl, localSavePath);
                result.setLocalPath(savedPath);
            }
            
            result.setSuccess(true);
            log.info("PPTX generation completed successfully: {}, editable={}", LogSafe.chars(result.getLocalPath()), result.isEditable());
            
        } catch (Exception e) {
            log.error("PPTX generation failed", LogSafe.trace(e));
            result.setSuccess(false);
            result.setError(e.getMessage());
        }
        
        return result;
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 一键生成 PPTX（带进度回调）
     * 
     * 在生成过程中会调用进度回调函数报告每个阶段的进度：
     * - 2%: 创建项目
     * - 10%: 生成大纲
     * - 25%: 生成描述 (10% 起步，根据任务进度递增到 25%)
     * - 70%: 生成图片 (25% 起步，根据任务进度递增到 70%)
     * - 95%: 导出 PPTX
     * - 100%: 完成
     * 
     * @param topic PPT 主题
     * @param language 输出语言
     * @param templateStyle 风格描述（可选）
     * @param localSavePath 本地保存路径
     * @param modelConfig 模型配置（可选）
     * @param exportEditable 是否导出可编辑版本
     * @param progressCallback 进度回调函数（可选）
     * @return 生成结果
     */
    public PptxGenerationResult generatePptxWithProgress(String topic, String language, 
                                                          String templateStyle, String localSavePath,
                                                          ModelConfig modelConfig, boolean exportEditable,
                                                          ProgressCallback progressCallback) {
        inUse.incrementAndGet(); try {
        log.info("Starting PPTX generation with progress: {}, exportEditable={}", 
                LogSafe.chars(topic), exportEditable);
        if (modelConfig != null) {
            log.info("Using model config: provider={}, textModel={}, imageModel={}", 
                    modelConfig.getProvider(), modelConfig.getTextModel(), modelConfig.getImageModel());
        }
        
        PptxGenerationResult result = new PptxGenerationResult();
        
        // Helper to report progress safely
        java.util.function.BiConsumer<Integer, String[]> reportProgress = (progress, stageMsg) -> {
            if (progressCallback != null) {
                try {
                    progressCallback.onProgress(progress, stageMsg[0], stageMsg[1]);
                } catch (Exception e) {
                    log.warn("Progress callback failed: {}", LogSafe.why(e));
                }
            }
        };
        
        try {
            // 1. 创建项目 (2%)
            reportProgress.accept(2, new String[]{"creating_project",
                    LangText.of("正在创建 PPT 项目...", "Creating the PPT project...")});
            String projectId = createProject(topic, templateStyle);
            result.setProjectId(projectId);
            
            // 2. 生成大纲 (10%)
            reportProgress.accept(5, new String[]{"generating_outline",
                    LangText.of("正在生成演示文稿大纲...", "Generating the presentation outline...")});
            JSONArray pages = generateOutline(projectId, language, modelConfig);
            result.setPagesCount(pages.size());
            reportProgress.accept(10, new String[]{"generating_outline",
                    LangText.of("大纲生成完成，共 " + pages.size() + " 页",
                            "Outline generated: " + pages.size() + " pages")});
            
            // 3. 生成描述 (10% -> 25%)
            reportProgress.accept(12, new String[]{"generating_descriptions",
                    LangText.of("正在生成页面内容描述...", "Generating page content descriptions...")});
            String descTaskId = startGenerateDescriptions(projectId, language, modelConfig);
            JSONObject descTaskResult = waitForTaskWithProgress(projectId, descTaskId, 10, 25, 
                    "generating_descriptions",
                    LangText.of("正在生成页面描述", "Generating page descriptions"), progressCallback);
            if (descTaskResult == null || isTaskFailed(descTaskResult)) {
                result.setSuccess(false);
                String detail = taskFailureDetail(descTaskResult);
                result.setError(detail != null ? "Description generation failed: " + detail : "Description generation failed");
                return result;
            }
            reportProgress.accept(25, new String[]{"generating_descriptions",
                    LangText.of("页面描述生成完成", "Page descriptions generated")});

            // 4. 生成图片 (25% -> 70%)
            reportProgress.accept(27, new String[]{"generating_images",
                    LangText.of("正在生成幻灯片图片...", "Generating slide images...")});
            String imgTaskId = startGenerateImages(projectId, language, templateStyle, modelConfig);
            JSONObject imgTaskResult = waitForTaskWithProgress(projectId, imgTaskId, 25, 70,
                    "generating_images",
                    LangText.of("正在生成幻灯片图片", "Generating slide images"), progressCallback, true);
            if (imgTaskResult == null || isTaskFailed(imgTaskResult) || noneSucceeded(imgTaskResult)) {
                result.setSuccess(false);
                result.setFailureKind(mainFailureKind(imgTaskResult));
                String detail = taskFailureDetail(imgTaskResult);
                result.setError(imageFailure(result.getFailureKind(), detail));
                return result;
            }
            result.setPlannedPages(pages.size());
            result.setMissingPages(missingPagesQuietly(projectId));
            
            // 提取警告信息
            if (imgTaskResult.containsKey("progress")) {
                JSONObject progress = imgTaskResult.getJSONObject("progress");
                if (progress.containsKey("warnings")) {
                    JSONArray warningsJson = progress.getJSONArray("warnings");
                    if (warningsJson != null && !warningsJson.isEmpty()) {
                        result.setWarnings(warningsJson.toList(String.class));
                    }
                }
            }
            reportProgress.accept(70, new String[]{"generating_images",
                    LangText.of("幻灯片图片生成完成", "Slide images generated")});
            
            // 5. 导出 PPTX (70% -> 95%)
            reportProgress.accept(72, new String[]{"exporting_pptx",
                    LangText.of("正在导出 PPTX 文件...", "Exporting the PPTX file...")});
            String filename = "presentation_" + projectId + ".pptx";
            String downloadUrl;
            
            if (exportEditable) {
                result.setEditableRequested(true);
                reportProgress.accept(75, new String[]{"exporting_pptx",
                        LangText.of("正在生成可编辑版本...", "Generating the editable version...")});
                try {
                    String editableTaskId = startExportEditable(projectId, filename, modelConfig);
                    JSONObject editableTaskResult = waitForTaskWithProgress(projectId, editableTaskId, 75, 95, 
                            "exporting_pptx",
                            LangText.of("正在导出可编辑版本", "Exporting the editable version"), progressCallback);
                    
                    if (editableTaskResult != null && !isTaskFailed(editableTaskResult)) {
                        JSONObject editableProgress = editableTaskResult.getJSONObject("progress");
                        if (editableProgress != null) {
                            downloadUrl = editableProgress.getStr("download_url");
                            String exportedFilename = editableProgress.getStr("filename");
                            if (exportedFilename != null) {
                                filename = exportedFilename;
                            }
                            result.setEditable(true);
                        } else {
                            log.warn("Editable export completed but no progress info, falling back");
                            downloadUrl = exportPptx(projectId, filename);
                            result.setEditable(false);
                            result.editableFellBack("no_progress", null);
                        }
                    } else {
                        String detail = taskFailureDetail(editableTaskResult);
                        log.warn("Editable export failed{}, falling back to image-only export",
                                LogSafe.chars(detail != null ? ": " + detail : ""));
                        downloadUrl = exportPptx(projectId, filename);
                        result.setEditable(false);
                        result.editableFellBack("task_failed", detail);
                    }
                } catch (Exception e) {
                    log.warn("Editable export exception: {}, falling back", LogSafe.why(e));
                    downloadUrl = exportPptx(projectId, filename);
                    result.setEditable(false);
                    result.editableFellBack("error", null);
                }
            } else {
                downloadUrl = exportPptx(projectId, filename);
                result.setEditable(false);
            }
            
            result.setDownloadUrl(downloadUrl);
            reportProgress.accept(95, new String[]{"exporting_pptx",
                    LangText.of("PPTX 导出完成", "PPTX export completed")});
            
            // 6. 下载到本地 (95% -> 100%)
            if (localSavePath != null && !localSavePath.isEmpty()) {
                reportProgress.accept(97, new String[]{"downloading",
                        LangText.of("正在保存文件到本地...", "Saving the file locally...")});
                String savedPath = downloadPptx(downloadUrl, localSavePath);
                result.setLocalPath(savedPath);
                // 页数以文件里实际的幻灯片为准：没出图的页不会进文件，计划页数会多报
                int slides = countSlides(Paths.get(savedPath));
                if (slides >= 0) result.setPagesCount(slides);
                // 页面清单没读到时，用计划页数对照文件里的页数：少了就不报成功
                if (slides >= 0 && result.getMissingPages().isEmpty() && result.getPlannedPages() > slides) {
                    result.setMissingUnknown(result.getPlannedPages() - slides);
                }
            }
            
            result.setSuccess(true);
            reportProgress.accept(100, new String[]{"completed",
                    LangText.of("PPTX 生成完成！", "PPTX generation completed.")});
            log.info("PPTX generation with progress completed: {}, editable={}", LogSafe.chars(result.getLocalPath()), result.isEditable());
            
        } catch (Exception e) {
            log.error("PPTX generation failed", LogSafe.trace(e));
            result.setSuccess(false);
            result.setError(e.getMessage());
        }
        
        return result;
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 等待任务完成并报告进度
     * 
     * @param projectId 项目 ID
     * @param taskId 任务 ID
     * @param startProgress 起始进度百分比
     * @param endProgress 结束进度百分比
     * @param stage 阶段标识
     * @param baseMessage 基础消息
     * @param progressCallback 进度回调（可选）
     * @return 任务最终状态；成功或 FAILED（带 error_message）都返回该对象，
     *         语义同 {@link #waitForTask(String, String)}
     */
    private JSONObject waitForTaskWithProgress(String projectId, String taskId,
                                                int startProgress, int endProgress,
                                                String stage, String baseMessage,
                                                ProgressCallback progressCallback) {
        return waitForTaskWithProgress(projectId, taskId, startProgress, endProgress, stage, baseMessage,
                progressCallback, false);
    }

    /** {@code keepEmpty}: return the status of a COMPLETED task with no successful item too (callers check it). */
    private JSONObject waitForTaskWithProgress(String projectId, String taskId,
                                                int startProgress, int endProgress,
                                                String stage, String baseMessage,
                                                ProgressCallback progressCallback, boolean keepEmpty) {
        log.info("Waiting for task {} with progress reporting ({} -> {})", taskId, startProgress, endProgress);
        
        for (int i = 0; i < MAX_POLL_ATTEMPTS; i++) {
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            
            JSONObject status;
            try {
                status = getTaskStatus(projectId, taskId);
            } catch (Exception e) {
                // 同 waitForTask：单次瞬时网络错误不该掀翻整条多阶段生成，跳过这一轮再试。
                log.warn("Task {} status poll failed transiently (attempt {}/{}), will retry: {}",
                        taskId, i + 1, MAX_POLL_ATTEMPTS, LogSafe.why(e));
                continue;
            }
            String taskStatus = status.getStr("status");

            // 计算并报告进度
            JSONObject taskProgress = status.getJSONObject("progress");
            if (taskProgress != null && progressCallback != null) {
                int completed = taskProgress.getInt("completed", 0);
                int total = taskProgress.getInt("total", 1);
                
                // 计算在 startProgress 到 endProgress 范围内的进度
                double taskPercent = total > 0 ? (double) completed / total : 0;
                int currentProgress = startProgress + (int) ((endProgress - startProgress) * taskPercent);
                
                String message = String.format("%s (%d/%d)", baseMessage, completed, total);
                try {
                    progressCallback.onProgress(currentProgress, stage, message);
                } catch (Exception e) {
                    log.warn("Progress callback failed: {}", LogSafe.why(e));
                }
            }
            
            if ("COMPLETED".equals(taskStatus)) {
                if (taskProgress != null) {
                    int completed = taskProgress.getInt("completed", 0);
                    int total = taskProgress.getInt("total", 0);
                    
                    if (completed == 0 && total > 0) {
                        log.error("Task {} marked as COMPLETED but no items succeeded (0/{})", taskId, total);
                        return keepEmpty ? status : null;
                    }
                    log.info("Task {} completed successfully: {}/{}", taskId, completed, total);
                }
                return status;
            } else if ("FAILED".equals(taskStatus)) {
                String error = status.getStr("error_message");
                log.error("Task {} failed: {}", taskId, LogSafe.chars(error));
                // 同 waitForTask：返回 status 而不是 null，让调用方能读到 error_message
                return status;
            }
        }
        
        log.error("Task {} timed out after {} attempts", taskId, MAX_POLL_ATTEMPTS);
        return null;
    }

    /**
     * 获取项目详情（包含页面列表）
     * 
     * @param projectId 项目 ID
     * @return 项目信息（包含 pages 数组）
     */
    public JSONObject getProjectWithPages(String projectId) {
        log.info("Getting project with pages: {}", projectId);
        
        HttpResponse resp = HttpRequest.get(service() + "/api/projects/" + projectId)
                .timeout(timeoutSeconds * 1000)
                .execute();
        
        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to get project: " + resp.body());
        }
        
        JSONObject result = JSONUtil.parseObj(resp.body());
        return result.getJSONObject("data");
    }

    /**
     * 检查存量 PPTX 的结构化格式全览
     *
     * 调用 checkba 自有端点 POST /api/pptx/inspect（本地同机部署，直接传文件路径，
     * 契约见 pptx-service/UPGRADE_CHECKBA.md）。
     *
     * @param pptxFilePath 本地 PPTX 文件路径
     * @return data 对象：{slide_count, slides:[{slide_index, shapes:[...]}]}，索引一律 0 起
     */
    public JSONObject inspectPptx(String pptxFilePath) {
        inUse.incrementAndGet(); try {
        log.info("Inspecting PPTX format: {}", LogSafe.chars(pptxFilePath));

        JSONObject body = new JSONObject();
        body.set("pptx_path", pptxFilePath);

        HttpResponse resp = HttpRequest.post(service() + "/api/pptx/inspect")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(timeoutSeconds * 1000)
                .execute();

        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to inspect PPTX: " + resp.body());
        }

        return JSONUtil.parseObj(resp.body()).getJSONObject("data");
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 修改大纲（每次显式携带模型配置，确保切换账户后立即使用新账户）
     *
     * @param projectId 项目 ID
     * @param userRequirement 用户修改要求
     * @param language 输出语言
     * @param modelConfig 当前账户的模型配置（非 null 时随请求下发）
     * @return 修改后的页面列表
     */
    public JSONObject refineOutline(String projectId, String userRequirement, String language, ModelConfig modelConfig) {
        inUse.incrementAndGet(); try {
        log.info("Refining outline: projectId={}, requirement={}, hasModelConfig={}",
                projectId, LogSafe.chars(userRequirement), modelConfig != null);

        JSONObject body = new JSONObject();
        body.set("user_requirement", userRequirement);
        body.set("language", language != null ? language : "zh");
        if (modelConfig != null) {
            body.set("model_config", modelConfig.toJson());
            log.info("Using model config for refineOutline: provider={}, textModel={}",
                    modelConfig.getProvider(), modelConfig.getTextModel());
        }

        HttpResponse resp = HttpRequest.post(service() + "/api/projects/" + projectId + "/refine/outline")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(timeoutSeconds * 1000)
                .execute();

        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to refine outline: " + resp.body());
        }

        JSONObject result = JSONUtil.parseObj(resp.body());
        return result.getJSONObject("data");
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 启动可编辑 PPTX 导出任务（无模型配置，使用默认配置）
     * 
     * @param projectId 项目 ID
     * @param filename 文件名（可选）
     * @return 任务 ID
     * @deprecated 推荐使用 {@link #startExportEditable(String, String, ModelConfig)} 传递模型配置
     */
    @Deprecated
    public String startExportEditable(String projectId, String filename) {
        return startExportEditable(projectId, filename, null);
    }
    
    /**
     * 启动可编辑 PPTX 导出任务
     * 
     * 可编辑导出需要调用 AI 生成干净背景图（移除文字），因此需要传递支持图片生成的模型配置。
     * 
     * @param projectId 项目 ID
     * @param filename 文件名（可选）
     * @param modelConfig 模型配置（用于生成干净背景图），如果为 null 则使用 pptx-service 默认配置
     * @return 任务 ID
     */
    public String startExportEditable(String projectId, String filename, ModelConfig modelConfig) {
        log.info("Starting editable PPTX export: projectId={}, filename={}, hasModelConfig={}", 
                projectId, LogSafe.chars(filename), modelConfig != null);
        
        JSONObject body = new JSONObject();
        if (filename != null && !filename.isEmpty()) {
            body.set("filename", filename);
        }
        
        // 添加模型配置（用于生成干净背景图）
        if (modelConfig != null) {
            body.set("model_config", modelConfig.toJson());
            log.info("Using model config for editable export: provider={}, imageModel={}", 
                    modelConfig.getProvider(), modelConfig.getImageModel());
        }
        
        // MinerU finds the text regions; without it the export falls back to picture slides, so a failed start is no error.
        starter.ensure("mineru-service");
        HttpResponse resp = HttpRequest.post(service() + "/api/projects/" + projectId + "/export/editable-pptx")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(timeoutSeconds * 1000)
                .execute();
        
        if (resp.getStatus() != 200 && resp.getStatus() != 202) {
            throw new RuntimeException("Failed to start editable export: " + resp.body());
        }
        
        JSONObject result = JSONUtil.parseObj(resp.body());
        String taskId = result.getJSONObject("data").getStr("task_id");
        log.info("Editable export started, task_id: {}", taskId);
        return started(projectId, taskId);
    }

    /** "Image generation failed[ (kind=busy)][: detail]" — PptOutcome reads the kind. */
    public static String imageFailure(String kind, String detail) {
        return "Image generation failed" + (kind != null ? " (kind=" + kind + ")" : "") + (detail != null ? ": " + detail : "");
    }

    /** A COMPLETED task whose items all failed (0 of n). */
    static boolean noneSucceeded(JSONObject status) {
        JSONObject progress = status == null ? null : status.getJSONObject("progress");
        return progress != null && progress.getInt("total", 0) > 0 && progress.getInt("completed", 0) == 0;
    }

    /** The most frequent content-free reason in progress.failure_kinds (packs from this release on), else null. */
    static String mainFailureKind(JSONObject status) {
        JSONObject progress = status == null ? null : status.getJSONObject("progress");
        JSONObject kinds = progress == null ? null : progress.getJSONObject("failure_kinds");
        if (kinds == null || kinds.isEmpty()) return null;
        String best = null;
        int most = 0;
        for (String key : kinds.keySet()) {
            int n = kinds.getInt(key, 0);
            if (n > most) { most = n; best = key; }
        }
        return best;
    }

    /** Outline positions (1-based, in order) whose page has no picture, from the project's page list. */
    static List<Integer> missingPages(JSONObject project) {
        List<Integer> missing = new java.util.ArrayList<>();
        JSONArray pages = project == null ? null : project.getJSONArray("pages");
        if (pages == null) return missing;
        List<JSONObject> sorted = new java.util.ArrayList<>();
        for (int i = 0; i < pages.size(); i++) sorted.add(pages.getJSONObject(i));
        sorted.sort(java.util.Comparator.comparingInt(p -> p.getInt("order_index", 0)));
        for (int i = 0; i < sorted.size(); i++) {
            String url = sorted.get(i).getStr("generated_image_url");
            if (url == null || url.isBlank()) missing.add(i + 1);
        }
        return missing;
    }

    /** Page ids (outline order) whose page has no picture. */
    static List<String> missingPageIds(JSONObject project) {
        List<String> ids = new java.util.ArrayList<>();
        JSONArray pages = project == null ? null : project.getJSONArray("pages");
        if (pages == null) return ids;
        List<JSONObject> sorted = new java.util.ArrayList<>();
        for (int i = 0; i < pages.size(); i++) sorted.add(pages.getJSONObject(i));
        sorted.sort(java.util.Comparator.comparingInt(p -> p.getInt("order_index", 0)));
        for (JSONObject page : sorted) {
            String url = page.getStr("generated_image_url");
            if (url == null || url.isBlank()) ids.add(page.getStr("page_id"));
        }
        return ids;
    }

    private List<Integer> missingPagesQuietly(String projectId) {
        try {
            return missingPages(getProjectWithPages(projectId));
        } catch (Exception e) {
            log.warn("Could not list missing slides: {}", LogSafe.why(e));
            return List.of();
        }
    }

    /** Slides in a saved .pptx (ppt/slides/slideN.xml entries); -1 when the file cannot be read. */
    public static int countSlides(Path pptx) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(pptx.toFile())) {
            java.util.regex.Pattern slide = java.util.regex.Pattern.compile("ppt/slides/slide\\d+\\.xml");
            return (int) zip.stream().filter(e -> slide.matcher(e.getName()).matches()).count();
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Draws the pictures of the pages that have none, then exports the whole deck again. Only the missing pages get a
     * new slide picture; an editable export runs over every page again (its clean-background step calls the image model).
     */
    public PptxGenerationResult regenerateMissingPages(String projectId, String language, String localSavePath,
                                                       ModelConfig modelConfig, boolean exportEditable,
                                                       ProgressCallback progressCallback) {
        inUse.incrementAndGet(); try {
        PptxGenerationResult result = new PptxGenerationResult();
        result.setProjectId(projectId);
        try {
            JSONObject project = getProjectWithPages(projectId);
            JSONArray all = project.getJSONArray("pages");
            List<String> pageIds = missingPageIds(project);
            result.setPlannedPages(all == null ? 0 : all.size());
            if (!pageIds.isEmpty()) {
                String taskId = startGenerateImages(projectId, language, modelConfig, pageIds);
                JSONObject status = waitForTaskWithProgress(projectId, taskId, 5, 80, "generating_images",
                        LangText.of("正在补画缺的页", "Drawing the missing slides"), progressCallback, true);
                if (status == null || isTaskFailed(status) || noneSucceeded(status)) {
                    result.setSuccess(false);
                    result.setFailureKind(mainFailureKind(status));
                    result.setMissingPages(missingPagesQuietly(projectId));
                    result.setError(imageFailure(result.getFailureKind(), taskFailureDetail(status)));
                    return result;
                }
            }
            result.setMissingPages(missingPagesQuietly(projectId));
            String filename = "presentation_" + projectId + ".pptx";
            String downloadUrl = null;
            if (exportEditable) {
                result.setEditableRequested(true);
                try {
                    String editableTaskId = startExportEditable(projectId, filename, modelConfig);
                    JSONObject editable = waitForTaskWithProgress(projectId, editableTaskId, 80, 95, "exporting_pptx",
                            LangText.of("正在导出可编辑版本", "Exporting the editable version"), progressCallback);
                    JSONObject progress = editable == null || isTaskFailed(editable) ? null : editable.getJSONObject("progress");
                    if (progress != null && progress.getStr("download_url") != null) {
                        downloadUrl = progress.getStr("download_url");
                        result.setEditable(true);
                    } else {
                        result.editableFellBack(editable == null || isTaskFailed(editable) ? "task_failed" : "no_download",
                                taskFailureDetail(editable));
                    }
                } catch (Exception e) {
                    log.warn("Editable export after missing-page retry failed, using the picture deck: {}", LogSafe.why(e));
                    result.editableFellBack("error", null);
                }
            }
            if (downloadUrl == null) downloadUrl = exportPptx(projectId, filename);
            String saved = downloadPptx(downloadUrl, localSavePath);
            result.setLocalPath(saved);
            result.setPagesCount(Math.max(0, countSlides(Paths.get(saved))));
            result.setSuccess(true);
        } catch (Exception e) {
            log.error("Missing-page retry failed", LogSafe.trace(e));
            result.setSuccess(false);
            result.setError(e.getMessage());
        }
        return result;
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * PPTX 生成结果
     */
    public static class PptxGenerationResult {
        private boolean success;
        private String projectId;
        private int pagesCount;
        private String downloadUrl;
        private String localPath;
        private String error;
        private List<String> warnings;
        /** 是否为可编辑版本（true=文字/表格可编辑，false=纯图片版本） */
        private boolean editable;
        /** Pages in the outline (0 = not known); {@link #pagesCount} is the slides actually in the file. */
        private int plannedPages;
        /** 1-based outline positions whose picture is missing (not in the file). */
        private List<Integer> missingPages = List.of();
        /** Main content-free reason when no picture was made: busy / model_unavailable / account / other / null. */
        private String failureKind;

        public boolean isSuccess() { return success; }
        public void setSuccess(boolean success) { this.success = success; }
        public String getProjectId() { return projectId; }
        public void setProjectId(String projectId) { this.projectId = projectId; }
        public int getPagesCount() { return pagesCount; }
        public void setPagesCount(int pagesCount) { this.pagesCount = pagesCount; }
        public String getDownloadUrl() { return downloadUrl; }
        public void setDownloadUrl(String downloadUrl) { this.downloadUrl = downloadUrl; }
        public String getLocalPath() { return localPath; }
        public void setLocalPath(String localPath) { this.localPath = localPath; }
        public String getError() { return error; }
        public void setError(String error) { this.error = error; }
        public List<String> getWarnings() { return warnings; }
        public void setWarnings(List<String> warnings) { this.warnings = warnings; }
        public boolean isEditable() { return editable; }
        public void setEditable(boolean editable) { this.editable = editable; }
        public int getPlannedPages() { return plannedPages; }
        public void setPlannedPages(int plannedPages) { this.plannedPages = plannedPages; }
        public List<Integer> getMissingPages() { return missingPages; }
        public void setMissingPages(List<Integer> missingPages) {
            this.missingPages = missingPages == null ? List.of() : List.copyOf(missingPages);
        }
        /** Slides missing from the file when the page list could not be read (planned minus slides in the file). */
        private int missingUnknown;
        public int getMissingUnknown() { return missingUnknown; }
        public void setMissingUnknown(int missingUnknown) { this.missingUnknown = missingUnknown; }
        /** Some pages are not in the file (listed or only counted). */
        public boolean isPartial() { return !missingPages.isEmpty() || missingUnknown > 0; }
        public String getFailureKind() { return failureKind; }
        public void setFailureKind(String failureKind) { this.failureKind = failureKind; }
        /** The user asked for the editable deck (false = the picture deck was chosen). */
        private boolean editableRequested;
        /** Why the requested editable export fell back to pictures: no_progress / task_failed / error / no_download. */
        private String editableFailureKind;
        /** Error text the export task reported (may be null); never an exception message (those can hold server paths). */
        private String editableFailureDetail;
        public boolean isEditableRequested() { return editableRequested; }
        public void setEditableRequested(boolean editableRequested) { this.editableRequested = editableRequested; }
        public String getEditableFailureKind() { return editableFailureKind; }
        public String getEditableFailureDetail() { return editableFailureDetail; }
        /** Records why the editable export fell back to the picture deck. */
        public void editableFellBack(String kind, String detail) {
            this.editableFailureKind = kind;
            this.editableFailureDetail = detail == null || detail.isBlank() ? null
                    : (detail.length() > 200 ? detail.substring(0, 200) + "…" : detail.strip());
        }
    }

    /**
     * 版式级 PDF→Word 转换（checkba 自有端点 POST /api/pdf/to-docx，pdf2docx 实现）
     *
     * 段落/表格/图片/分栏尽量保留原排版。仅适用于有文本层的未加密 PDF；
     * 扫描件请走 {@link #ocrPdfToMarkdown(String)}。
     *
     * @param pdfFilePath 本地 PDF 路径
     * @param outputDocxPath 输出 docx 路径（服务直接写盘）
     * @return data 对象：{output_path, pages}
     */
    public JSONObject convertPdfToDocx(String pdfFilePath, String outputDocxPath) {
        inUse.incrementAndGet(); try {
        log.info("Converting PDF to docx (layout-level): {} -> {}", LogSafe.chars(pdfFilePath), LogSafe.chars(outputDocxPath));

        JSONObject body = new JSONObject();
        body.set("pdf_path", pdfFilePath);
        body.set("output_path", outputDocxPath);

        HttpResponse resp = HttpRequest.post(service() + "/api/pdf/to-docx")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(timeoutSeconds * 3 * 1000)
                .execute();

        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to convert PDF to docx: " + resp.body());
        }

        return JSONUtil.parseObj(resp.body()).getJSONObject("data");
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * 扫描件 OCR：MinerU 解析出 markdown（自有端点 POST /api/pdf/ocr-markdown-local）。
     * 服务侧只使用本地 mineru-service；失败不转云端，也不生成云端图片描述。
     * 解析可能耗时较长（本地 CPU pipeline）。
     *
     * @param pdfFilePath 本地 PDF 路径
     * @return markdown 文本
     */
    public String ocrPdfToMarkdown(String pdfFilePath) {
        inUse.incrementAndGet(); try {
        if (OptionalComponents.byService("pptx-service").excluded()) {
            return mineruOcr().ocrPdf(pdfFilePath, false).getStr("markdown");
        }
        log.info("OCR PDF via MinerU: {}", LogSafe.chars(pdfFilePath));

        JSONObject body = new JSONObject();
        body.set("pdf_path", pdfFilePath);

        // 旧资源包的同名 OCR 接口可能隐式转云；新端点不存在时必须停止，不能回落旧接口。
        HttpResponse resp = HttpRequest.post(service("mineru-service") + "/api/pdf/ocr-markdown-local")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(600 * 1000) // 本地 CPU OCR 大文件可达数分钟
                .execute();

        if (resp.getStatus() == 404) {
            throw new LocalOcrUnsupportedException();
        }
        if (resp.getStatus() != 200) {
            throw new RuntimeException("Failed to OCR PDF: " + resp.body());
        }

        return JSONUtil.parseObj(resp.body()).getJSONObject("data").getStr("markdown");
        } finally { inUse.decrementAndGet(); }
    }

    /**
     * Same local-only endpoint as {@link #ocrPdfToMarkdown}; with {@code layout} it also asks for
     * per-page lines with boxes and the images the markdown references (pptx-runtime ≥ 1.0.6). Older
     * packs ignore the flag and return only {@code markdown}; callers detect that by the missing
     * {@code pages} key. Never falls back to the legacy endpoint.
     *
     * @return the response {@code data} object
     */
    public JSONObject ocrPdfLocal(String pdfFilePath, boolean layout) {
        inUse.incrementAndGet(); try {
        if (OptionalComponents.byService("pptx-service").excluded()) return mineruOcr().ocrPdf(pdfFilePath, layout);
        JSONObject body = new JSONObject();
        body.set("pdf_path", pdfFilePath);
        if (layout) body.set("layout", true);
        HttpResponse resp = HttpRequest.post(service("mineru-service") + "/api/pdf/ocr-markdown-local")
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(600 * 1000)
                .execute();
        if (resp.getStatus() == 404) throw new LocalOcrUnsupportedException();
        if (resp.getStatus() != 200) throw new RuntimeException("Failed to OCR PDF: " + resp.body());
        return JSONUtil.parseObj(resp.body()).getJSONObject("data");
        } finally { inUse.decrementAndGet(); }
    }

    public static final class LocalOcrUnsupportedException extends RuntimeException {
        public LocalOcrUnsupportedException() {
            super(LangText.of(
                    "当前组件版本不支持可靠的本地 OCR，请在组件管理中更新「PPT 生成与 PDF 转 Word」组件。"
                            + "更新前此功能暂不可用；未调用旧 OCR 接口，也未转用云端。",
                    "This component version does not support reliable local OCR. Update the PPT generation and "
                            + "PDF to Word component in Components. This feature is unavailable until then; "
                            + "neither the legacy OCR endpoint nor cloud OCR was used."));
        }
    }

    // 注：曾有 getPageScreenshot / editStandaloneImage / editPptxSlide 三个方法，调用的
    // /api/files/screenshot、/api/projects/edit-standalone-image、/api/projects/edit-pptx-slide
    // 在 0.4.0 re-vendor 后服务侧已不存在（2026-08-01 实测），已随对应死路径工具一并下线。

    /**
     * 模型配置
     * 用于传递给 PPTX 服务的 AI 模型设置
     */
    public static class ModelConfig {
        /**
         * pptx-service 侧的 SDK 格式标识："openai"（OpenAI 兼容，OpenRouter 与平台通道都走它）
         * 或 "gemini"。注意这不是 ai.activeProvider——供应商口径在 PptxTools 里解析完再落到这里。
         */
        private String provider;
        /** API 密钥 */
        private String apiKey;
        /** API 基础 URL (如 https://openrouter.ai/api/v1) */
        private String apiBase;
        /** 文本生成模型名称 */
        private String textModel;
        /** 图片生成模型名称（默认 {@link PptxServiceClient#IMAGE_MODEL}） */
        private String imageModel;
        /** 文本 / 图片请求要带的 OpenRouter provider 对象（JSON 文本，零留存等）；null = 不带（#2274） */
        private String textProviderRouting;
        private String imageProviderRouting;
        private boolean imageOpenRouter;
        /** The user's own account: the key and the material go to the registered address only, never where it redirects. */
        private boolean noRedirects;

        public ModelConfig() {}

        public ModelConfig(String provider, String apiKey, String apiBase, String textModel, String imageModel) {
            this.provider = provider;
            this.apiKey = apiKey;
            this.apiBase = apiBase;
            this.textModel = textModel;
            this.imageModel = imageModel;
        }

        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getApiBase() { return apiBase; }
        public void setApiBase(String apiBase) { this.apiBase = apiBase; }
        public String getTextModel() { return textModel; }
        public void setTextModel(String textModel) { this.textModel = textModel; }
        public String getImageModel() { return imageModel; }
        public void setImageModel(String imageModel) { this.imageModel = imageModel; }
        public String getTextProviderRouting() { return textProviderRouting; }
        public void setTextProviderRouting(String textProviderRouting) { this.textProviderRouting = textProviderRouting; }
        /** The image endpoint is OpenRouter or our relay in front of it: its image options and replies have their own form. */
        public void setImageOpenRouter(boolean imageOpenRouter) { this.imageOpenRouter = imageOpenRouter; }
        public String getImageProviderRouting() { return imageProviderRouting; }
        public void setImageProviderRouting(String imageProviderRouting) { this.imageProviderRouting = imageProviderRouting; }

        public boolean isNoRedirects() { return noRedirects; }
        public void setNoRedirects(boolean noRedirects) { this.noRedirects = noRedirects; }

        public static ModelConfigBuilder builder() {
            return new ModelConfigBuilder();
        }

        public static class ModelConfigBuilder {
            private String provider;
            private String apiKey;
            private String apiBase;
            private String textModel;
            private String imageModel;

            public ModelConfigBuilder provider(String provider) { this.provider = provider; return this; }
            public ModelConfigBuilder apiKey(String apiKey) { this.apiKey = apiKey; return this; }
            public ModelConfigBuilder apiBase(String apiBase) { this.apiBase = apiBase; return this; }
            public ModelConfigBuilder textModel(String textModel) { this.textModel = textModel; return this; }
            public ModelConfigBuilder imageModel(String imageModel) { this.imageModel = imageModel; return this; }
            public ModelConfig build() {
                return new ModelConfig(provider, apiKey, apiBase, textModel, imageModel);
            }
        }

        /**
         * 转换为 JSON 对象
         */
        public JSONObject toJson() {
            JSONObject json = new JSONObject();
            json.set("provider", provider != null ? provider : "openai");
            json.set("api_key", apiKey);
            json.set("api_base", apiBase);
            json.set("text_model", textModel);
            // 默认使用 Nano Banana Pro 进行图片生成
            json.set("image_model", imageModel != null ? imageModel : IMAGE_MODEL);
            if (textProviderRouting != null) json.set("text_provider_routing", JSONUtil.parseObj(textProviderRouting));
            if (imageOpenRouter) json.set("image_openrouter", true);
            if (imageProviderRouting != null) json.set("image_provider_routing", JSONUtil.parseObj(imageProviderRouting));
            if (noRedirects) json.set("no_redirects", true);
            return json;
        }
    }
}

