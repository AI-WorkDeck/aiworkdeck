// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.LangText;
import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.own.plan.PlanErrorException;
import com.checkba.service.ai.own.plan.PlanErrorReason;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ai4j.openai4j.OpenAiHttpException;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Objects;

/**
 * Failure raised when calling the user's own AI account.
 *
 * <p>Never embeds upstream response bodies, API keys, or raw exception messages in its message,
 * cause chain, or {@link #toString()}. User-facing wording goes through {@link LangText} and avoids
 * official-account login phrases.
 */
public final class OwnAiException extends RuntimeException {

    public static final String MARKER = "AI_OWN_ACCOUNT";
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Reason {
        NO_KEY("no_key"),
        NOT_READY("not_ready"),
        INVALID_KEY("invalid_key"),
        NO_ACCESS("no_access"),
        REGION("region"),
        NO_BALANCE("no_balance"),
        SIGNED_OUT("signed_out"),
        USAGE_LIMIT("usage_limit"),
        NOT_INSTALLED("not_installed"),
        OUTDATED("outdated"),
        BROKEN("broken"),
        RATE_LIMITED("rate_limited"),
        BUSY("busy"),
        UNREACHABLE("unreachable"),
        CONTEXT("context"),
        MODEL_UNAVAILABLE("model_unavailable"),
        REFUSED("refused"),
        OTHER("other");

        private final String code;

        Reason(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final OwnAiProvider provider;
    private final String providerId;
    private final Reason reason;
    private final Long resetAtEpochSeconds;
    private final String userMessage;

    public OwnAiException(OwnAiProvider provider, Reason reason) {
        this(provider, reason, null);
    }

    public OwnAiException(OwnAiProvider provider, Reason reason, Long resetAtEpochSeconds) {
        this(Objects.requireNonNull(provider, "provider"),
                provider.id(),
                Objects.requireNonNull(reason, "reason"),
                normalizeReset(reason, resetAtEpochSeconds),
                formatUserMessage(provider, reason));
    }

    private OwnAiException(OwnAiProvider provider, String providerId, Reason reason,
                           Long resetAtEpochSeconds, String userMessage) {
        super(buildTagged(providerId, reason, resetAtEpochSeconds, userMessage), null);
        this.provider = provider;
        this.providerId = providerId;
        this.reason = reason;
        this.resetAtEpochSeconds = resetAtEpochSeconds;
        this.userMessage = userMessage;
    }

    private static Long normalizeReset(Reason reason, Long resetAtEpochSeconds) {
        if (reason != Reason.USAGE_LIMIT || resetAtEpochSeconds == null || resetAtEpochSeconds <= 0L) {
            return null;
        }
        return resetAtEpochSeconds;
    }

    private static String buildTagged(String providerId, Reason reason, Long resetAtEpochSeconds, String userMessage) {
        String code = (reason == Reason.USAGE_LIMIT && resetAtEpochSeconds != null)
                ? reason.code() + "@" + resetAtEpochSeconds
                : reason.code();
        return MARKER + ":" + providerId + ":" + code + ": " + userMessage;
    }

    public static OwnAiException fromPlanError(PlanErrorException planErr) {
        Objects.requireNonNull(planErr, "planErr");
        OwnAiProvider provider = OwnAiProvider.fromPlanProvider(planErr.provider());
        Reason mapped = mapPlanReason(planErr.reason());
        return new OwnAiException(provider, mapped, planErr.resetAtEpochSeconds());
    }

    private static Reason mapPlanReason(PlanErrorReason reason) {
        return switch (reason) {
            case NOT_READY -> Reason.NOT_READY;
            case SIGNED_OUT -> Reason.SIGNED_OUT;
            case USAGE_LIMIT -> Reason.USAGE_LIMIT;
            case NOT_INSTALLED -> Reason.NOT_INSTALLED;
            case OUTDATED -> Reason.OUTDATED;
            case BROKEN -> Reason.BROKEN;
            case RATE_LIMITED -> Reason.RATE_LIMITED;
            case BUSY -> Reason.BUSY;
            case UNREACHABLE -> Reason.UNREACHABLE;
            case CONTEXT -> Reason.CONTEXT;
            case MODEL_UNAVAILABLE -> Reason.MODEL_UNAVAILABLE;
            case REFUSED -> Reason.REFUSED;
            case OTHER -> Reason.OTHER;
        };
    }

    /**
     * Raised when {@code ai.own.active} holds a non-blank provider ID that this version does not recognize
     * (e.g. after downgrading from a newer version). Uses the standard {@code AI_OWN_ACCOUNT:<id>:other} shape
     * so callers stop explicitly instead of falling back to official AI.
     */
    public static OwnAiException unknownAccount(String rawProvider) {
        String safeId = sanitizeProviderId(rawProvider);
        String msg = LangText.of(
                "当前选中的个人 AI 账户类型在此版本中不可用，可在设置中切换其他账户",
                "The selected personal AI account type is not supported in this version; switch accounts in settings");
        return new OwnAiException(null, safeId, Reason.OTHER, null, msg);
    }

    /**
     * {@link #translate(OwnAiProvider, Throwable)} for a service whose address is known. Settings show every custom
     * address on this computer as local Ollama, so when one cannot be reached the payload says {@code ollama} and
     * both front ends tell the user that the address must end with /v1.
     */
    static Throwable translate(OwnAiProvider provider, String baseUrl, Throwable error) {
        Throwable translated = translate(provider, error);
        if (provider != OwnAiProvider.CUSTOM || !OwnAiProvider.isLocalAddress(baseUrl)
                || !(translated instanceof OwnAiException own) || own.reason() != Reason.UNREACHABLE) return translated;
        return new OwnAiException(provider, "ollama", Reason.UNREACHABLE, null, LangText.of(
                "连不上本机 Ollama。请确认它已经打开，地址结尾要有 /v1，然后重试",
                "Could not reach local Ollama; make sure it is running and its address ends with /v1, then retry"));
    }

    private static String sanitizeProviderId(String raw) {
        if (raw == null) return "unknown";
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || trimmed.length() > 32) return "unknown";
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return "unknown";
        }
        return trimmed;
    }

    public OwnAiProvider provider() {
        return provider;
    }

    public String providerId() {
        return providerId;
    }

    public Reason reason() {
        return reason;
    }

    public String code() {
        return reason.code();
    }

    public Long resetAtEpochSeconds() {
        return resetAtEpochSeconds;
    }

    public String userMessage() {
        return userMessage;
    }

    /** Machine-readable stream error payload: {@code AI_OWN_ACCOUNT:<provider>:<reason>: <readable>}. */
    public String taggedMessage() {
        return getMessage();
    }

    @Override
    public String toString() {
        return getClass().getName() + ": " + getMessage();
    }

    /**
     * Maps an HTTP status code and optional upstream body to an {@link OwnAiException}.
     * The raw body is inspected only for classification and discarded immediately.
     */
    public static OwnAiException fromHttp(OwnAiProvider provider, int statusCode, String body) {
        return new OwnAiException(provider, classifyHttp(provider, statusCode, body));
    }

    /**
     * Maps an error JSON object delivered inside an HTTP 200 stream (e.g. {@code {"error":...}})
     * to an {@link OwnAiException}. The JSON text is discarded after classification.
     */
    public static OwnAiException fromStreamError(OwnAiProvider provider, JsonNode errorNode) {
        return new OwnAiException(provider, classifyErrorNode(provider, errorNode));
    }

    /**
     * Maps a raw stream payload string (e.g. HTTP 200 SSE payload containing an {@code error} object).
     */
    public static OwnAiException fromStreamErrorPayload(OwnAiProvider provider, String payload) {
        if (payload != null && !payload.isBlank()) {
            try {
                JsonNode root = JSON.readTree(payload);
                JsonNode err = root.has("error") ? root.get("error") : root;
                return fromStreamError(provider, err);
            } catch (IOException ignored) {
                // Fall through to text classification without keeping the payload
            }
        }
        return new OwnAiException(provider, classifyText(provider, 0, payload));
    }

    /**
     * Translates a transport or provider exception for an own-account call.
     * Cancellations ({@code IOException("Canceled")}) and {@link OpenRouterStreamingChatModel.EmptyResponseException}
     * are returned untouched so upstream cancellation and empty-response semantics stay intact.
     */
    public static Throwable translate(OwnAiProvider provider, Throwable error) {
        if (error == null) return new OwnAiException(provider, Reason.OTHER);
        if (error instanceof OwnAiException) return error;
        if (error instanceof PlanErrorException planErr) return fromPlanError(planErr);
        if (error instanceof OpenRouterStreamingChatModel.EmptyResponseException) return error;
        if (isCancellation(error)) return error;
        for (Throwable t = error; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof OwnAiException own) return own;
            if (t instanceof PlanErrorException planErr) return fromPlanError(planErr);
            if (t instanceof OpenRouterStreamingChatModel.EmptyResponseException empty) return empty;
            if (t instanceof OpenAiHttpException http) return fromHttp(provider, http.code(), http.getMessage());
            if (isCancellation(t)) return t;
            if (isTimeout(t)) return new OwnAiException(provider, Reason.BUSY);
            if (isUnreachable(t)) return new OwnAiException(provider, Reason.UNREACHABLE);
        }
        return new OwnAiException(provider, Reason.OTHER);
    }

    public static boolean isCancellation(Throwable error) {
        if (error instanceof IOException io) {
            String msg = io.getMessage();
            if (msg != null && "Canceled".equalsIgnoreCase(msg.trim())) return true;
        }
        return false;
    }

    private static boolean isTimeout(Throwable t) {
        if (t instanceof SocketTimeoutException) return true;
        if (t instanceof InterruptedIOException) {
            String msg = t.getMessage();
            if (msg == null) return true;
            String lower = msg.toLowerCase(Locale.ROOT);
            return lower.contains("timeout") || lower.contains("timed out");
        }
        return false;
    }

    private static boolean isUnreachable(Throwable t) {
        return t instanceof UnknownHostException
                || t instanceof ConnectException
                || t instanceof NoRouteToHostException
                || t instanceof SSLException
                || t instanceof SocketException
                || t instanceof IOException;
    }

    static Reason classifyErrorNode(JsonNode errorNode) {
        return classifyErrorNode(null, errorNode);
    }

    static Reason classifyErrorNode(OwnAiProvider provider, JsonNode errorNode) {
        if (errorNode == null || errorNode.isNull() || errorNode.isMissingNode()) {
            return Reason.OTHER;
        }
        int status = 0;
        JsonNode codeNode = errorNode.get("code");
        if (codeNode != null && codeNode.isIntegralNumber()) {
            status = codeNode.asInt();
        } else if (codeNode != null && codeNode.isTextual() && codeNode.asText().matches("\\d{3}")) {
            status = Integer.parseInt(codeNode.asText());
        }
        StringBuilder combined = new StringBuilder();
        appendField(combined, errorNode.get("type"));
        appendField(combined, errorNode.get("code"));
        appendField(combined, errorNode.get("message"));
        appendField(combined, errorNode.path("metadata").get("raw"));
        String text = combined.toString();
        if (status >= 400) {
            return classifyHttp(provider, status, text);
        }
        return classifyText(provider, status, text);
    }

    private static void appendField(StringBuilder sb, JsonNode node) {
        if (node != null && node.isTextual()) {
            if (!sb.isEmpty()) sb.append(' ');
            sb.append(node.asText());
        }
    }

    static Reason classifyHttp(int statusCode, String body) {
        return classifyHttp(null, statusCode, body);
    }

    static Reason classifyHttp(OwnAiProvider provider, int statusCode, String body) {
        if (statusCode == 401) return Reason.INVALID_KEY;
        if (statusCode == 402) return Reason.NO_BALANCE;
        if (statusCode == 408 || (statusCode >= 500 && statusCode <= 599)) return Reason.BUSY;
        String lower = extractNormalizedText(body);
        if (statusCode == 413) return Reason.CONTEXT;
        if (statusCode >= 400 && statusCode < 500 && looksLikeNoBalance(lower)) return Reason.NO_BALANCE;
        if (statusCode == 429) return Reason.RATE_LIMITED;
        if (statusCode == 404) {
            if (provider == OwnAiProvider.CUSTOM && !looksLikeModelUnavailable(lower)) {
                return Reason.UNREACHABLE;
            }
            return Reason.MODEL_UNAVAILABLE;
        }
        if (statusCode == 403) {
            return looksLikeRegion(lower) ? Reason.REGION : Reason.NO_ACCESS;
        }
        if (statusCode == 400 || statusCode == 422) {
            if (looksLikeContext(lower)) return Reason.CONTEXT;
            if (looksLikeModelUnavailable(lower)) return Reason.MODEL_UNAVAILABLE;
            if (looksLikeRegion(lower)) return Reason.REGION;
            if (looksLikeInvalidKey(lower)) return Reason.INVALID_KEY;
            if (looksLikeRefusal(lower)) return Reason.REFUSED;
            return Reason.OTHER;
        }
        if (statusCode == 200 || statusCode <= 0) {
            return classifyText(provider, statusCode, body);
        }
        return Reason.OTHER;
    }

    private static Reason classifyText(OwnAiProvider provider, int statusCode, String body) {
        if (body == null || body.isBlank()) return Reason.OTHER;
        // If body is JSON with an embedded numeric HTTP code, inspect it first.
        try {
            JsonNode root = JSON.readTree(body);
            JsonNode err = root.has("error") && root.get("error").isObject() ? root.get("error") : root;
            if (err.isObject()) {
                JsonNode codeNode = err.get("code");
                int embedded = codeNode != null && codeNode.isIntegralNumber() ? codeNode.asInt()
                        : codeNode != null && codeNode.isTextual() && codeNode.asText().matches("\\d{3}")
                        ? Integer.parseInt(codeNode.asText()) : 0;
                if (embedded >= 400) {
                    return classifyHttp(provider, embedded, body);
                }
            }
        } catch (IOException ignored) {
            // Plain text fallback below
        }
        String lower = extractNormalizedText(body);
        if (looksLikeInvalidKey(lower)) return Reason.INVALID_KEY;
        if (looksLikeNoBalance(lower)) return Reason.NO_BALANCE;
        if (looksLikeRegion(lower)) return Reason.REGION;
        if (looksLikeNoAccess(lower)) return Reason.NO_ACCESS;
        if (looksLikeRateLimited(lower)) return Reason.RATE_LIMITED;
        if (looksLikeContext(lower)) return Reason.CONTEXT;
        if (looksLikeModelUnavailable(lower)) return Reason.MODEL_UNAVAILABLE;
        if (looksLikeRefusal(lower)) return Reason.REFUSED;
        if (looksLikeBusy(lower)) return Reason.BUSY;
        return statusCode >= 500 ? Reason.BUSY : Reason.OTHER;
    }

    private static String extractNormalizedText(String body) {
        return body == null ? "" : body.toLowerCase(Locale.ROOT);
    }

    private static boolean looksLikeInvalidKey(String b) {
        return b.contains("authentication_error")
                || b.contains("invalid_api_key")
                || b.contains("incorrect api key")
                || b.contains("invalid api key")
                || b.contains("invalid x-api-key");
    }

    private static boolean looksLikeNoAccess(String b) {
        return b.contains("permission_error") || b.contains("permission_denied")
                || b.contains("access denied") || b.contains("not permitted");
    }

    private static boolean looksLikeNoBalance(String b) {
        return b.contains("insufficient_quota")
                || b.contains("insufficient quota")
                || b.contains("insufficient credits")
                || b.contains("insufficient balance")
                || b.contains("balance is insufficient")
                || b.contains("credit balance is too low")
                || b.contains("quota exceeded")
                || b.contains("quota exhausted")
                || b.contains("exceeded your current quota")
                || b.contains("out of credits")
                || b.contains("credits exhausted")
                || b.contains("billing_hard_limit")
                || b.contains("billing_error")
                || b.contains("余额不足");
    }

    private static boolean looksLikeRateLimited(String b) {
        return b.contains("rate_limit") || b.contains("rate limit") || b.contains("too many requests");
    }

    private static boolean looksLikeRegion(String b) {
        return b.contains("not available in your region")
                || b.contains("not available in your country")
                || b.contains("not available in your location")
                || b.contains("not supported in your country")
                || b.contains("not supported in your region")
                || b.contains("not supported in your location")
                || b.contains("unsupported_country_region_territory")
                || b.contains("country, region, or territory")
                || b.contains("unsupported region")
                || b.contains("unsupported country")
                || b.contains("unsupported location")
                || b.contains("region is not supported")
                || b.contains("country is not supported")
                || b.contains("location is not supported")
                || b.contains("geographic restriction")
                || b.contains("geographically restricted")
                || b.contains("geo-restricted")
                || b.contains("forbidden from this country")
                || (b.contains("request not allowed")
                        && (b.contains("country") || b.contains("region") || b.contains("location")));
    }

    private static boolean looksLikeContext(String b) {
        return b.contains("context_length_exceeded")
                || b.contains("maximum context length")
                || b.contains("context window")
                || b.contains("prompt is too long")
                || b.contains("input is too long")
                || b.contains("exceed context limit")
                || b.contains("too many tokens")
                || b.contains("request_too_large")
                || b.contains("maximum prompt length");
    }

    private static boolean looksLikeModelUnavailable(String b) {
        return b.contains("model_not_found")
                || b.contains("model not found")
                || b.contains("not_found_error")
                || b.contains("no endpoints found")
                || b.contains("is not a valid model")
                || b.contains("model_decommissioned")
                || b.contains("does not exist");
    }

    private static boolean looksLikeRefusal(String b) {
        return b.contains("content_policy")
                || b.contains("content_filter")
                || b.contains("safety")
                || b.contains("policy_violation")
                || b.contains("refusal")
                || b.contains("usage policy");
    }

    private static boolean looksLikeBusy(String b) {
        return b.contains("overloaded")
                || b.contains("server_error")
                || b.contains("internal_error")
                || b.contains("service_unavailable")
                || b.contains("temporarily unavailable")
                || b.contains("api_error");
    }

    private static String formatUserMessage(OwnAiProvider provider, Reason reason) {
        String name = provider.displayName();
        String cli = provider == OwnAiProvider.CHATGPT_PLAN ? "Codex" : "Claude Code";
        return switch (reason) {
            case NO_KEY -> LangText.of(
                    name + " 账户尚未保存密钥，可在设置中填写或切换其他账户",
                    name + " account has no saved API key; add one in settings or switch accounts");
            case NOT_READY -> LangText.of(
                    "个人 AI 账户正在准备中，稍后重试",
                    "Your AI account is still getting ready; retry shortly");
            case INVALID_KEY -> LangText.of(
                    name + " 密钥无效，可在设置中核对后重试",
                    name + " API key is invalid; check it in settings and retry");
            case NO_ACCESS -> LangText.of(
                    name + " 账户没有访问该模型或接口的权限，检查账户设置或切换其他账户",
                    name + " account lacks permission for this model or endpoint; check account settings or switch accounts");
            case REGION -> LangText.of(
                    name + " 不支持当前所在地区，更换网络环境或切换其他账户",
                    name + " is not available in this region; check your network or switch accounts");
            case NO_BALANCE -> LangText.of(
                    name + " 账户余额不足或配额已用完，充值后重试或切换其他账户",
                    name + " account has insufficient balance or quota; top up or switch accounts");
            case SIGNED_OUT -> LangText.of(
                    name + " 套餐凭证已失效，可在设置中重新连接或切换其他账户",
                    name + " plan session is no longer valid; reconnect in settings or switch accounts");
            case USAGE_LIMIT -> LangText.of(
                    name + " 套餐用量已用完，官方 AI 不会自动接手",
                    name + " plan usage limit reached; official AI will not take over automatically");
            case NOT_INSTALLED -> LangText.of(
                    "未找到 " + cli + " 程序，可在设置中查看安装说明",
                    cli + " was not found; check installation instructions in settings");
            case OUTDATED -> LangText.of(
                    cli + " 版本过低，需要在设置中更新后再使用",
                    cli + " version is outdated; update it before using this plan");
            case BROKEN -> LangText.of(
                    cli + " 无法正常启动，可在设置中重新检查环境",
                    cli + " failed to start; recheck the installation in settings");
            case RATE_LIMITED -> LangText.of(
                    name + " 触发请求频率限制，稍后重试或切换其他账户",
                    name + " rate limit reached; retry later or switch accounts");
            case BUSY -> LangText.of(
                    name + " 服务暂时繁忙或出现故障，稍后重试或切换其他账户",
                    name + " service is temporarily busy or unavailable; retry later or switch accounts");
            case UNREACHABLE -> LangText.of(
                    "无法连接到 " + name + " 服务，检查网络或服务地址后重试",
                    "Could not reach " + name + "; check your network or endpoint URL and retry");
            case CONTEXT -> LangText.of(
                    "本次对话内容超出 " + name + " 所选模型的上下文长度限制，缩短内容或更换模型",
                    "This conversation exceeds the context limit of the selected " + name + " model; shorten it or switch models");
            case MODEL_UNAVAILABLE -> LangText.of(
                    name + " 所选模型当前不可用或不存在，可在设置中更换模型",
                    "The selected " + name + " model is unavailable or not found; choose another model in settings");
            case REFUSED -> LangText.of(
                    name + " 拒绝回答该请求，可调整表述后重试或切换其他账户",
                    name + " refused to answer this request; rephrase and retry or switch accounts");
            case OTHER -> LangText.of(
                    name + " 请求未完成，稍后重试或切换其他账户",
                    name + " request failed; retry later or switch accounts");
        };
    }
}
