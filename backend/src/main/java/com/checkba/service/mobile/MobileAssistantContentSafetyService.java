// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.LangText;
import com.checkba.service.UserActivityLogService;
import com.checkba.service.mobile.MobileAssistantTextRules.Action;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded, deterministic screening for the public mobile assistant; no content is sent to another service. */
@Service
public class MobileAssistantContentSafetyService {
    public static final String RULES_VERSION = "mobile-assistant-text-rules-2026-12-30";
    public static final String ACTION_TYPE = "mobile_assistant_content";

    /** Blocked or sent to human review; the message is for the user. */
    public static class Rejected extends IllegalArgumentException {
        Rejected(String message) { super(message); }
    }

    private enum Stage { INPUT, OUTPUT }

    private final UserActivityLogService activityLogs;
    private final UserFeedbackRepository feedback;
    private final ObjectMapper json = new ObjectMapper();
    private SiteProfileService sites;

    public MobileAssistantContentSafetyService(UserActivityLogService activityLogs, UserFeedbackRepository feedback) {
        this.activityLogs = activityLogs;
        this.feedback = feedback;
    }

    @Autowired(required = false)
    void setSites(SiteProfileService sites) { this.sites = sites; }

    public void checkInput(Long userId, String conversationId, String requestId, String text,
                           UserActivityLogService.RequestMetadata metadata) {
        check(userId, conversationId, requestId, text, metadata, Stage.INPUT);
    }

    public void checkOutput(Long userId, String conversationId, String requestId, String text,
                            UserActivityLogService.RequestMetadata metadata) {
        check(userId, conversationId, requestId, text, metadata, Stage.OUTPUT);
    }

    private void check(Long userId, String conversationId, String requestId, String text,
                       UserActivityLogService.RequestMetadata metadata, Stage stage) {
        var verdict = MobileAssistantTextRules.check(text, sites == null || "cn".equals(sites.statisticsSite()));
        Action action = verdict.action();
        String category = verdict.category();
        Long reviewId = action == Action.REVIEW
                ? reviewTicket(userId, conversationId, requestId, stage, category, sha256(text)) : null;
        audit(userId, conversationId, requestId, stage, action, category, sha256(text), reviewId, metadata);
        if (action == Action.BLOCK) {
            throw new Rejected(LangText.of(
                    "内容未通过安全检查，本次未继续处理。请调整输入后重试。",
                    "The content did not pass the safety check and was not processed. Please revise it and try again."));
        }
        if (action == Action.REVIEW) {
            throw new Rejected(LangText.of(
                    "内容已转入人工复核，本次未继续生成或展示回答。可在反馈记录中查看处理进展。",
                    "The content was routed for human review and no answer was generated or displayed. Track it in your feedback history."));
        }
    }

    private Long reviewTicket(Long userId, String conversationId, String requestId, Stage stage,
                              String category, String contentHash) {
        synchronized (feedback) {
            String installId = UserFeedback.SYSTEM_REVIEW_INSTALL_PREFIX + userId;
            String clientRef = UserFeedback.SYSTEM_REVIEW_REF_PREFIX + requestId + "-" + stage.name();
            var existing = feedback.findAllByInstallIdAndClientRefOrderByIdAsc(installId, clientRef).stream()
                    .filter(UserFeedback::isSystemReview).findFirst();
            if (existing.isPresent()) return existing.get().getId();

            UserFeedback row = new UserFeedback();
            row.setUserId(userId);
            row.setSource(UserFeedback.SOURCE_CLOUD);
            row.setInstallId(installId);
            row.setClientRef(clientRef);
            row.setUploaded(true);
            row.setKind(UserFeedback.KIND_BUG);
            row.setText(LangText.of("个人助理内容安全复核（系统发起）", "Personal assistant content safety review (system-generated)"));
            row.setPage("mobile/personal/assistant");
            row.setPlatform(UserFeedback.SYSTEM_REVIEW_PLATFORM);
            row.setStatus(UserFeedback.STATUS_NEW);
            row.setAttempts(0);
            row.setCreatedAt(LocalDateTime.now());
            Map<String, Object> client = new LinkedHashMap<>();
            client.put("type", "ai-content-report");
            client.put("platform", UserFeedback.SYSTEM_REVIEW_PLATFORM);
            client.put("conversationId", conversationId);
            Map<String, Object> review = new LinkedHashMap<>();
            review.put("systemGenerated", true);
            review.put("requestId", requestId);
            review.put("stage", stage.name());
            review.put("category", category);
            review.put("contentSha256", contentHash);
            review.put("rulesVersion", RULES_VERSION);
            try {
                row.setContextJson(json.writeValueAsString(Map.of("client", client, "review", review)));
            } catch (Exception e) {
                throw new IllegalStateException("Could not serialize content review metadata", e);
            }
            return feedback.save(row).getId();
        }
    }

    private void audit(Long userId, String conversationId, String requestId, Stage stage, Action action,
                       String category, String contentHash, Long reviewId,
                       UserActivityLogService.RequestMetadata metadata) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("conversationId", conversationId);
        details.put("requestId", requestId);
        details.put("stage", stage.name());
        details.put("decision", action.name());
        details.put("category", category);
        details.put("contentSha256", contentHash);
        details.put("rulesVersion", RULES_VERSION);
        details.put("reviewFeedbackId", reviewId);
        try {
            activityLogs.logActivity(userId, ACTION_TYPE, reviewId, stage.name(), 0L,
                    json.writeValueAsString(details), null, metadata);
        } catch (Exception e) {
            throw new IllegalStateException(LangText.of("内容安全记录暂不可用，请稍后重试",
                    "Content safety records are temporarily unavailable; please retry later"), e);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
