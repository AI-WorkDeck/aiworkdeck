// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.telemetry.InstallIdentityService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把云端收件箱里的处理结果拉回本机这一行反馈。
 *
 * <p>为什么要有这个：{@link FeedbackUploadService} 只管把本机反馈送到云端，没有回读——
 * 优化者或人工处理人在云端处理完，结果只写进云端收件箱那一行，本机这一行的 status 永远停在
 * NEW，用户提交完在自己的浮窗里看不到任何进展。这个服务定时把状态、既有出口及
 * 已发布给举报人的答复拉回来，写在本机同一行上；内部处置历史不会经此接口下发。
 *
 * <p>节奏与 {@link FeedbackUploadService} 的补传对齐（30 分钟一轮 + 启动后跑一次）。
 * 地址复用 {@code feedback.upload.url}（同一个云端）拼上 {@code /status}，落在
 * {@link com.checkba.controller.FeedbackIngestController#ingestStatus} 这个新增端点上——
 * 不新增一个容易配歪的地址项。
 *
 * <p>红线：只改当前反馈摘要、绝不删行或处置历史；拉不到（网络失败/云端还没处理这条）就静默保持原样，
 * 绝不影响用户提交这条主链路。
 */
@Slf4j
@Service
public class FeedbackResolutionSyncService {

    private static final long RETRY_INTERVAL_MS = 30 * 60 * 1000L;
    /** 一轮最多查这么多条待结果的行——与云端 /ingest/status 的 200 上限比是很宽裕的。 */
    private static final int BATCH = 50;

    private final UserFeedbackRepository feedbackRepository;
    private final InstallIdentityService identity;
    /** 跟上传同一个收件箱（随当前站点），每次现取，dev-board#1905。 */
    private final java.util.function.Supplier<String> ingestUrl;
    private final boolean enabled;
    private final Transport transport;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 可注入的传输层（测试替身用），与 {@link FeedbackUploadService.Transport} 同一种写法。 */
    public interface Transport {
        Response post(String url, String jsonBody) throws Exception;
    }

    /** HTTP 状态码 + 响应体：查回执要读 JSON 内容，不像上传那样只看状态码就够。 */
    public record Response(int status, String body) {
    }

    @Autowired
    public FeedbackResolutionSyncService(UserFeedbackRepository feedbackRepository,
                                         InstallIdentityService identity,
                                         @Value("${feedback.upload.enabled:true}") boolean enabled,
                                         @Value("${feedback.upload.url:}") String uploadUrl,
                                         org.springframework.beans.factory.ObjectProvider<com.checkba.service.site.SiteProfileService> sites) {
        this(feedbackRepository, identity, enabled, FeedbackUploadService.ingestUrlSource(uploadUrl, sites.getIfAvailable()), null);
    }

    /** 测试用：钉死一个上传地址。 */
    FeedbackResolutionSyncService(UserFeedbackRepository feedbackRepository,
                                  InstallIdentityService identity,
                                  boolean enabled,
                                  String uploadUrl,
                                  Transport transport) {
        this(feedbackRepository, identity, enabled, FeedbackUploadService.ingestUrlSource(uploadUrl, null), transport);
    }

    FeedbackResolutionSyncService(UserFeedbackRepository feedbackRepository,
                                  InstallIdentityService identity,
                                  boolean enabled,
                                  java.util.function.Supplier<String> ingestUrl,
                                  Transport transport) {
        this.feedbackRepository = feedbackRepository;
        this.identity = identity;
        this.enabled = enabled;
        this.ingestUrl = ingestUrl;
        this.transport = transport != null ? transport : defaultTransport();
    }

    private String statusUrl() {
        return deriveStatusUrl(ingestUrl.get());
    }

    /** {@code .../api/feedback/ingest} → {@code .../api/feedback/ingest/status}：同一个云端。 */
    private static String deriveStatusUrl(String uploadUrl) {
        String trimmed = uploadUrl == null ? "" : uploadUrl.trim();
        return trimmed.isEmpty() ? "" : trimmed + "/status";
    }

    private static Transport defaultTransport() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return (url, jsonBody) -> {
            HttpResponse<String> resp = client.send(
                    HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(30))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            return new Response(resp.statusCode(), resp.body());
        };
    }

    public boolean isConfigured() {
        return enabled && !statusUrl().isEmpty();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        if (!isConfigured()) return;
        Thread t = new Thread(this::sync, "feedback-resolution-sync-init");
        t.setDaemon(true);
        t.start();
    }

    /** 半小时一轮，节奏与 {@link FeedbackUploadService#scheduledFlush} 对齐。 */
    @Scheduled(fixedDelay = RETRY_INTERVAL_MS, initialDelay = RETRY_INTERVAL_MS)
    public void scheduledSync() {
        sync();
    }

    /** 全程静默失败：拉不到就留着原样，下一轮再试，绝不影响用户提交这条主链路。 */
    public void sync() {
        if (!isConfigured()) return;
        try {
            List<UserFeedback> pending = feedbackRepository.findByUploadedTrueAndSourceAndStatusInOrderByIdAsc(
                    UserFeedback.SOURCE_LOCAL,
                    List.of(UserFeedback.STATUS_NEW, UserFeedback.STATUS_FAILED, UserFeedback.STATUS_EMAILED),
                    PageRequest.of(0, BATCH));
            if (pending.isEmpty()) return;
            Map<String, JsonNode> byRef = fetch(pending);
            applyResolutions(pending, byRef);
        } catch (Exception e) {
            log.debug("反馈回执同步失败（静默，下轮再试）: {}", e.toString());
        }
    }

    private Map<String, JsonNode> fetch(List<UserFeedback> pending) throws Exception {
        List<String> clientRefs = new ArrayList<>();
        for (UserFeedback fb : pending) clientRefs.add(String.valueOf(fb.getId()));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("installId", identity.installId());
        payload.put("clientRefs", clientRefs);

        String statusUrl = statusUrl();
        if (statusUrl.isEmpty()) return Map.of();
        Response resp = transport.post(statusUrl, mapper.writeValueAsString(payload));
        if (resp.status() != 200) {
            log.debug("反馈回执查询非 200（{}），留待下轮", resp.status());
            return Map.of();
        }
        JsonNode root = mapper.readTree(resp.body());
        if (root.path("code").asInt(1) != 0) return Map.of();

        Map<String, JsonNode> byRef = new LinkedHashMap<>();
        for (JsonNode item : root.path("data").path("items")) {
            String ref = text(item, "clientRef");
            if (ref != null && !ref.isBlank()) byRef.put(ref, item);
        }
        return byRef;
    }

    private void applyResolutions(List<UserFeedback> pending, Map<String, JsonNode> byRef) {
        for (UserFeedback fb : pending) {
            JsonNode item = byRef.get(String.valueOf(fb.getId()));
            if (item == null) continue; // 云端还没处理这条（或这轮没查到）：原样留着，下轮再拉
            String status = text(item, "status");
            if (status == null || status.isBlank()) continue; // 拿不到有效状态就不动本地这行

            if (UserFeedback.STATUS_RESOLVED.equals(fb.getStatus())
                    && FeedbackAiReportService.isAiContentReport(fb)
                    && !UserFeedback.STATUS_RESOLVED.equals(status)) {
                continue;
            }
            fb.setStatus(status);
            fb.setTriageVerdict(text(item, "triageVerdict"));
            fb.setPrUrl(text(item, "prUrl"));
            if (item.has("resolvedAt")) fb.setResolvedAt(parseTime(text(item, "resolvedAt")));
            if (item.has("reporterResponse")) fb.setReporterResponse(text(item, "reporterResponse"));
            if (item.has("responsePublishedAt")) fb.setResponsePublishedAt(parseTime(text(item, "responsePublishedAt")));
            String handledAt = text(item, "handledAt");
            if (handledAt != null && !handledAt.isBlank()) fb.setHandledAt(parseTime(handledAt));
            feedbackRepository.save(fb);
        }
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static LocalDateTime parseTime(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDateTime.parse(value);
        } catch (Exception ignored) {
            return null;
        }
    }
}
