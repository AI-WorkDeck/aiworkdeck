// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.LangText;
import com.checkba.service.UserActivityLogService;
import com.checkba.service.mobile.MobileAssistantTextRules.Action;
import com.checkba.service.mobile.MobileAssistantTextRules.Verdict;
import com.checkba.service.site.SiteProfileService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Screening for the public mobile assistant. The international site uses fixed text rules only. The mainland site
 * (dev-board#3046) blocks the few questions the rules are sure about and has a model of the platform judge the other
 * questions and every answer; no content goes to any other supplier. The platform pays for that call, not the user.
 */
@Service
@Slf4j
public class MobileAssistantContentSafetyService {
    private static final String RULES_VERSION = "mobile-assistant-text-rules-2026-11-09";
    private static final String MAINLAND_RULES_VERSION = "mobile-assistant-model-check-2026-12-31";
    /** 模型只回放行、拦截、复核，不说是哪一类。 */
    private static final String MODEL_CATEGORY = "model_judgement";
    private static final int PER_MINUTE = 6, PER_HOUR = 60, PER_DAY = 200;
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");
    public static final String ACTION_TYPE = "mobile_assistant_content";

    /** Blocked or sent to human review; the message is for the user. */
    public static class Rejected extends IllegalArgumentException {
        Rejected(String message) { super(message); }
    }

    /** The check itself could not be finished; nothing was decided about the content. */
    public static class Unfinished extends IllegalArgumentException {
        Unfinished() { super(LangText.of("暂时没能完成内容检查，请稍后重试", "The content check could not be completed. Please try again later.")); }
    }

    private record Decision(Verdict verdict, String by) {}
    private enum Stage { INPUT, OUTPUT }

    private final UserActivityLogService activityLogs;
    private final UserFeedbackRepository feedback;
    private final ObjectMapper json = new ObjectMapper();
    private SiteProfileService sites;
    private MobileBillingService platform;
    /** Questions sent to the model: the times within the last hour, and how many today. */
    private static final class Asked { final ArrayDeque<Long> times = new ArrayDeque<>(); int today; }
    private final Map<Long, Asked> asked = new HashMap<>();
    private LocalDate askedDay;
    Clock clock = Clock.systemUTC();

    public MobileAssistantContentSafetyService(UserActivityLogService activityLogs, UserFeedbackRepository feedback) {
        this.activityLogs = activityLogs;
        this.feedback = feedback;
    }

    @Autowired(required = false)
    void setModelCheck(SiteProfileService sites, MobileBillingService platform) { this.sites = sites; this.platform = platform; }

    /** Only the mainland site, whose phone assistant always answers through the official cloud channel. */
    boolean usesModel() { return sites != null && "cn".equals(sites.statisticsSite()); }

    /** A summary blocked under one version is looked at again under the next. */
    String rulesVersion() { return usesModel() ? MAINLAND_RULES_VERSION : RULES_VERSION; }

    public void checkInput(Long userId, String conversationId, String requestId, String text,
                           UserActivityLogService.RequestMetadata metadata) {
        check(userId, conversationId, requestId, text, metadata, Stage.INPUT, null, true);
    }

    /** produceId: the content number the answer is shown with, so that it can still be found after the answer itself is gone. */
    public void checkOutput(Long userId, String conversationId, String requestId, String text, String produceId,
                            UserActivityLogService.RequestMetadata metadata) {
        check(userId, conversationId, requestId, text, metadata, Stage.OUTPUT, produceId, true);
    }

    /** A project summary: text rules only, on every site. */
    void checkSummary(Long userId, String conversationId, String requestId, String text) {
        check(userId, conversationId, requestId, text, null, Stage.OUTPUT, null, false);
    }

    private void check(Long userId, String conversationId, String requestId, String text,
                       UserActivityLogService.RequestMetadata metadata, Stage stage, String produceId, boolean askModel) {
        Decision decision = decide(userId, stage, text, askModel);
        Verdict verdict = decision.verdict();
        Action action = verdict.action();
        String category = verdict.category();
        Long reviewId = action == Action.REVIEW
                ? reviewTicket(userId, conversationId, requestId, stage, category, sha256(text)) : null;
        audit(userId, conversationId, requestId, stage, action, category, sha256(text), reviewId, metadata, produceId, decision.by());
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

    private Decision decide(Long userId, Stage stage, String text, boolean askModel) {
        if (!usesModel()) return new Decision(MobileAssistantTextRules.check(text), "rules");
        // An answer always goes to the model: headings such as "以下是查获冰毒的重量明细" are everyday case work.
        String certain = stage == Stage.OUTPUT && askModel ? null : MobileAssistantTextRules.certain(text);
        if (certain != null) return new Decision(new Verdict(Action.BLOCK, certain), "rules");
        if (!askModel) return new Decision(new Verdict(Action.ALLOW, "none"), "rules");
        if (stage == Stage.INPUT) limit(userId);
        return new Decision(switch (judge(stage, text)) {
            case ALLOW -> new Verdict(Action.ALLOW, "none");
            case BLOCK -> new Verdict(Action.BLOCK, MODEL_CATEGORY);
            case REVIEW -> new Verdict(Action.REVIEW, MobileAssistantTextRules.REVIEW_CATEGORY);
        }, "model");
    }

    /** Asked at most twice, once after a 502. Anything but the three words counts as a failure. */
    private Action judge(Stage stage, String text) {
        for (int attempt = 1; ; attempt++) {
            try {
                return Action.valueOf(platform.contentCheck(stage == Stage.INPUT ? "question" : "answer", text));
            } catch (RuntimeException failed) {
                log.warn("个人助理内容检查没有完成（第 {} 次，{}）：{}", attempt, stage, failed.getClass().getSimpleName());
                // 502: the check may have run and been charged, so it is not sent again (dev-board#3198)
                if (attempt == 2 || com.checkba.service.ai.LlmErrorClassifier.isMaybeProcessed(failed)) throw new Unfinished();
            }
        }
    }

    /**
     * The platform pays for these calls, and a stopped question leaves no turn that the limit in chat() could count.
     * A minute and an hour slide; a day is a Beijing calendar day. Kept in memory, so a restart starts again from zero.
     */
    private synchronized void limit(Long userId) {
        long now = clock.millis(), hourAgo = now - 3_600_000;
        LocalDate day = LocalDate.ofInstant(clock.instant(), BEIJING);
        if (!day.equals(askedDay)) {
            asked.values().removeIf(a -> { a.today = 0; return a.times.isEmpty() || a.times.peekLast() <= hourAgo; });
            askedDay = day;
        }
        Asked mine = asked.computeIfAbsent(userId, id -> new Asked());
        while (!mine.times.isEmpty() && mine.times.peekFirst() <= hourAgo) mine.times.removeFirst();
        if (mine.today >= PER_DAY) throw new IllegalArgumentException(LangText.of(
                "今天问得太多了，请明天再试", "You have asked too many questions today. Please try again tomorrow."));
        if (mine.times.size() >= PER_HOUR || mine.times.stream().filter(t -> t > now - 60_000).count() >= PER_MINUTE)
            throw new IllegalArgumentException(LangText.of(
                    "问得太频繁了，请稍后再试", "You are asking too often. Please try again later."));
        mine.times.addLast(now);
        mine.today++;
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
            review.put("rulesVersion", rulesVersion());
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
                       UserActivityLogService.RequestMetadata metadata, String produceId, String by) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("conversationId", conversationId);
        details.put("requestId", requestId);
        details.put("stage", stage.name());
        details.put("decision", action.name());
        details.put("category", category);
        details.put("contentSha256", contentHash);
        details.put("rulesVersion", rulesVersion());
        if (usesModel()) details.put("decidedBy", by);
        if (produceId != null) details.put("produceId", produceId);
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
