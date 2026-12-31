// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.brand.BrandConfig;
import com.checkba.service.LangText;
import com.checkba.util.ZhHantConverter;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 一个字都没出就失败的那一轮落进历史的提示（dev-board#2320），20 语种。
 * 文案与前端当场显示的同一份（agentStream.*Notice / errors.*，frontend/tests/chat/saved-failure-notice.test.mjs 守着两边一致），
 * 不含协议标记与上游原文。
 */
public final class AiFailureNotices {

    private static final Map<String, Map<String, String>> TEXTS =
            BrandConfig.get().resolveAll(load("/i18n/ai-failure-notices.json", new TypeReference<>() { }));
    /** 0.94.4 及更早版本写进历史的账户类提示原文（中、英）与兜底前缀；只增不减，新提示靠标记。
     * 产品名的大小写改过一次，所以不分大小写比。 */
    private static final List<String> OLD = load("/i18n/ai-old-failure-notices.json", new TypeReference<List<String>>() { })
            .stream().map(t -> BrandConfig.get().resolve(t, "en-US").toLowerCase(Locale.ROOT))
            .flatMap(t -> Stream.of(t, ZhHantConverter.toTraditional(t))).distinct().toList();

    private AiFailureNotices() {
    }

    private static <T> T load(String resource, TypeReference<T> type) {
        try (var in = AiFailureNotices.class.getResourceAsStream(resource)) {
            if (in == null) throw new IllegalStateException("AI failure notices missing");
            return new ObjectMapper().readValue(in, type);
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** 与 userMessage.js 的 KEY_INVALID / TIMEOUT 同一判据：上游只给文本、没有分类时靠它。 */
    private static final Pattern KEY_INVALID = Pattern.compile(
            "(invalid|incorrect|bad)[ _-]?api[ _-]?key|api key[^.]{0,20}(invalid|rejected)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAINTENANCE = Pattern.compile("\"maintenance\"\\s*:\\s*\\{");
    private static final Pattern TIMEOUT = Pattern.compile("time(?:d)?[ -]?out|超时", Pattern.CASE_INSENSITIVE);

    /**
     * 这次失败该给哪一句（文案表的键）。当场显示与落库共用这一次判定：键经 {@link #tag} 随 error 载荷下发，
     * 前端照用（useAgentStream.js / userMessage.js），落库取 {@link #text}。
     *
     * @param kind 可为 null（拿不到分类的路径）
     */
    static String keyFor(LlmErrorClassifier.Kind kind, Throwable err) {
        return keyFor(kind, err, false);
    }

    /**
     * @param websiteGateway true when the failing request went through our website AI gateway (dev-board#3172)
     */
    static String keyFor(LlmErrorClassifier.Kind kind, Throwable err, boolean websiteGateway) {
        com.checkba.service.ai.own.OwnAiException own = LlmErrorClassifier.findOwnAi(err);
        if (own != null) {
            return switch (own.reason()) {
                case RATE_LIMITED -> "rateLimited";
                case BUSY -> "serverError";
                case UNREACHABLE -> "networkUnreachable";
                case CONTEXT -> "contextOverflow";
                case MODEL_UNAVAILABLE -> "modelUnavailable";
                // The texts for a bad key, an empty balance and a blocked region tell people to use the official AI, and
                // the quota key means "the official balance ran out" to assignments and the phone. None is true here.
                case NO_KEY, INVALID_KEY, NO_ACCESS, REGION, NO_BALANCE, NOT_READY, REFUSED, OTHER -> "unknown";
            };
        }
        // 没配模型（dev-board#2611）先认：重试不会好，不能落到「操作没有完成，请重试」
        for (Throwable t = err; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof ChatModelFactory.ModelNotConfiguredException) return MODEL_NOT_CONFIGURED;
            // The AI service answered with its maintenance body (dev-board#3198)
            if (t.getMessage() != null && MAINTENANCE.matcher(t.getMessage()).find()) return "maintenance";
            if (t instanceof com.checkba.service.account.AccountException a && com.checkba.service.ServerMaintenance.REASON.equals(a.getReason())) return "maintenance";
            if (t instanceof com.checkba.service.platform.GatewayException g && g.isMaintenance()) return "maintenance";
            if (t instanceof com.checkba.service.account.AccountException a
                    && com.checkba.service.account.AccountException.REASON_MAYBE_PROCESSED.equals(a.getReason())) return "maybeProcessed";
        }
        // 官网网关在请求可能已收下后断开或超时（dev-board#3172）：提醒用户可能已计费、自行决定是否重试。
        // 还没发出去就失败的（没网/DNS/连接被拒/握手失败/建连超时）仍落到 networkUnreachable。
        if (websiteGateway ? LlmErrorClassifier.isWebsiteGatewayUncertainFailure(err)
                : LlmErrorClassifier.isGatewayUncertainOutcome(err)) {
            return REQUEST_OUTCOME_UNCERTAIN;
        }
        LlmErrorClassifier.Kind k = kind != null ? kind : LlmErrorClassifier.classify(err);
        String raw = err == null || err.getMessage() == null ? "" : err.getMessage();
        return switch (k) {
            case REGION_BLOCKED -> "regionBlocked";
            case QUOTA_EXHAUSTED -> "quotaExhausted";
            case CONTEXT_OVERFLOW -> "contextOverflow";
            case DATA_POLICY_UNAVAILABLE -> "dataPolicyUnavailable";
            case EMPTY_ANSWER -> EMPTY_ANSWER;
            case NETWORK_UNREACHABLE -> "networkUnreachable";
            // 与 taggedErrorMessage 同口径：没挂标记的分类，异常链是传输形态就补网络标记，
            // 前端的 includes 链先认它——这里也先认，当场与落库才是同一句
            default -> LlmErrorClassifier.isNetworkUnreachable(err) ? "networkUnreachable"
                    : LlmErrorClassifier.isMaybeProcessed(err) ? "maybeProcessed"
                    : k == LlmErrorClassifier.Kind.RATE_LIMITED ? "rateLimited"
                    : k == LlmErrorClassifier.Kind.MODEL_UNAVAILABLE ? "modelUnavailable"
                    : KEY_INVALID.matcher(raw).find() ? "modelKeyInvalid"
                    : TIMEOUT.matcher(raw).find() ? "timeout"
                    : k == LlmErrorClassifier.Kind.TRANSIENT ? "serverError" : "unknown";
        };
    }

    /** error 载荷的尾巴：让前端当场显示的与落库的是同一句。 */
    static String tag(String key) {
        return " [AI_NOTICE:" + key + "]";
    }

    /**
     * 标记前缀（U+2063，不可见）。助手行的 displayContent 另有契约 D 的用法（PPT 结果那句人话，
     * 一行失败时与 content 相同），只有带这个前缀的才是失败提示标记：PPT 写的是 trim 过的首行，
     * 不会以它开头。不按措辞认，账户类提示的原文以后改了也照样认得。
     */
    private static final char MARK = '\u2063';

    /** 落库用：把 content 末尾的失败提示写成 displayContent 标记。 */
    public static String mark(String notice) {
        return notice == null || notice.isBlank() ? null : MARK + notice;
    }

    /**
     * 一条助手消息里模型该读到的部分：去掉末尾只给用户看的失败提示（dev-board#2320）。只有提示时返回空串。
     *
     * @param displayContent 这一行的 {@code ProjectAiMessage#displayContent}；只有 {@link #mark} 写的才算标记
     */
    public static String forModel(String content, String displayContent) {
        if (content == null) return "";
        String without = withoutNotice(content, displayContent);
        if (without != null) return without;
        return isOldNotice(content) ? "" : content;
    }

    /**
     * 去掉标记过的提示；提示后面跟着中断标记时（续写失败，审查 2317-r2 R2-1）只去提示、标记照留，
     * 与普通中断的回答一样可「继续」、模型也读到「已中断」。没有标记或对不上时返回 null。
     */
    static String withoutNotice(String content, String displayContent) {
        if (content == null || displayContent == null || displayContent.length() < 2 || displayContent.charAt(0) != MARK) {
            return null;
        }
        String notice = displayContent.substring(1);
        if (content.endsWith(notice)) return content.substring(0, content.length() - notice.length());
        for (String marker : AgentOrchestrator.INTERRUPTED_MARKERS) {
            String tail = "\n\n" + marker;
            if (content.endsWith(notice + tail)) {
                return content.substring(0, content.length() - notice.length() - tail.length()) + tail;
            }
        }
        return null;
    }

    /** 本字段上线前落库的失败提示没有标记，只能按当时的原文认（整条就是那一句）。 */
    private static boolean isOldNotice(String content) {
        String c = content.strip().toLowerCase(Locale.ROOT);
        return c.length() < 400 && OLD.stream().anyMatch(c::startsWith);
    }

    /** 这台服务器没有配置任何模型（dev-board#2611）。 */
    public static final String MODEL_NOT_CONFIGURED = "modelNotConfigured";

    /** 官网网关在请求可能已被上游收下后断开或超时（dev-board#3172）。 */
    public static final String REQUEST_OUTCOME_UNCERTAIN = "requestOutcomeUncertain";

    /** 用过「只用本机 AI」的知识库笔记的对话，不能换成云端模型继续（dev-board#3009）。 */
    static final String LOCAL_ONLY_CHAT = "localOnlyChat";

    /** 模型没有给出回答（dev-board#2894）；后一个用于本轮已经改过文件、日程等的情形。 */
    public static final String EMPTY_ANSWER = "emptyAnswer";
    public static final String EMPTY_ANSWER_AFTER_CHANGE = "emptyAnswerAfterChange";

    static boolean isEmptyAnswerKey(String key) {
        return EMPTY_ANSWER.equals(key) || EMPTY_ANSWER_AFTER_CHANGE.equals(key);
    }

    /** 额度类提示的键：用户的余额 / 配额用完，或余额不够这一次请求（dev-board#2509 的交办据此暂停）。 */
    public static final String QUOTA_EXHAUSTED = "quotaExhausted";
    public static final String BALANCE_TOO_LOW = "balanceTooLowForRequest";

    public static boolean isQuotaKey(String key) {
        return QUOTA_EXHAUSTED.equals(key) || BALANCE_TOO_LOW.equals(key);
    }

    /**
     * 落库的一句提示（displayContent 去掉标记后）是不是额度类：与文案表任一语种的原文逐字相同才算。
     * 平台通道的「账户余额已用完…」由编排器另写，不在表里，靠 {@link AgentOrchestrator#takeAssignmentFailureKey} 认。
     */
    public static boolean isQuotaNotice(String notice) {
        if (notice == null || notice.isBlank()) return false;
        String n = notice.strip();
        for (String key : List.of(QUOTA_EXHAUSTED, BALANCE_TOO_LOW)) {
            Map<String, String> texts = TEXTS.get(key);
            if (texts != null && Stream.concat(texts.values().stream(), com.checkba.service.account.TopUp.allLanguages(key).values().stream())
                    .anyMatch(t -> t != null && t.strip().equals(n))) return true;
        }
        return false;
    }

    /** 一轮没成时给人看的一句：落库的那句提示优先，没有就按键取，再没有就是通用的一句。 */
    public static String shown(String displayContent, String key) {
        if (displayContent != null && displayContent.length() > 1 && displayContent.charAt(0) == MARK) return displayContent.substring(1).strip();
        return text(key != null && TEXTS.containsKey(key) ? key : "unknown");
    }

    /** 这一句在各语种下的原文。 */
    static List<String> everyForm(String key) {
        return Stream.concat(TEXTS.get(key).values().stream(),
                com.checkba.service.account.TopUp.allLanguages(key).values().stream()).toList();
    }

    static String text(String key) {
        return com.checkba.service.account.TopUp.text(key, TEXTS.get(key));
    }
}
