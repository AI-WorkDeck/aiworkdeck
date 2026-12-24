// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ai4j.openai4j.OpenAiHttpException;
import org.springframework.web.client.RestClientResponseException;

import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 日志只记长度：正文、检索词、查询对象、文件名与路径、网址、工具参数一律用 {@link #chars}。
 * 异常说明里常带文件名或正文，处理这些内容的地方用 {@link #trace} / {@link #why}：只留类型、位置与固定字段。
 */
public final class LogSafe {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private LogSafe() {}

    public static String chars(Object value) {
        return value == null ? "null" : "[" + String.valueOf(value).length() + " chars]";
    }

    /**
     * 服务商报错只留固定字段：状态码、错误码、错误类型、请求编号、供应商。报错正文可能照抄用户的输入，自由文字（message 等）一律不写。
     *
     * @param requestId 响应头里的请求编号；正文里有就用正文的
     */
    public static String upstream(int status, String body, String requestId) {
        JsonNode root = null;
        try {
            root = body == null || body.isBlank() ? null : JSON.readTree(body);
        } catch (JsonProcessingException notJson) {
            // 不是 JSON 就只有状态码与长度
        }
        if (root == null) root = JSON.createObjectNode();
        JsonNode error = root.path("error").isObject() ? root.path("error") : root;
        String id = first(root.get("request_id"), first(error.get("request_id"), requestId));
        String provider = first(error.path("metadata").get("provider_name"), null);
        return "HTTP " + status + " code=" + token(first(error.get("code"), null)) + " type=" + token(first(error.get("type"), null))
                + " requestId=" + token(id) + " provider=" + token(provider == null ? null : provider.replace(' ', '-'))
                + " body=" + chars(body);
    }

    /** 错误码、请求编号这类短标识：格式符合才写。纯数字超过 5 位的不写，免得把电话、证件号当成错误码。 */
    public static String token(String value) {
        if (value == null) return "-";
        return TOKEN.matcher(value).matches() && !value.matches("[0-9-]{6,}") ? value : "格式不符";
    }

    private static String first(JsonNode node, String otherwise) {
        return node == null || node.isNull() || node.isMissingNode() ? otherwise : node.isValueNode() ? node.asText() : "{}";
    }

    /** 同一个异常的类型与调用栈，不带说明文字，只留排障用的固定字段（见 {@link #kind}）。 */
    public static Throwable trace(Throwable t) {
        return t == null ? null : copy(t, 0);
    }

    /** 一行写法：类型与固定字段、本项目代码里的位置、逐层原因。 */
    public static String why(Throwable t) {
        if (t == null) return "null";
        StringBuilder out = new StringBuilder(kind(t));
        for (StackTraceElement at : t.getStackTrace()) {
            if (at.getClassName().startsWith("com.checkba.")) {
                out.append(" at ").append(at.getFileName()).append(':').append(at.getLineNumber());
                break;
            }
        }
        Throwable cause = t.getCause();
        for (int depth = 0; cause != null && cause != t && depth < 5; depth++, cause = cause.getCause()) {
            out.append(" <- ").append(kind(cause));
        }
        return out.toString();
    }

    /** 操作系统与网络库的固定说法：异常说明里有哪句就写哪句，前后的文件名、地址不写。 */
    private static final List<String> SYSTEM_PHRASES = List.of("No space left on device", "Disk quota exceeded",
            "Permission denied", "Operation not permitted", "Read-only file system", "No such file or directory",
            "Too many open files", "Connection refused", "Connection reset", "Broken pipe", "Network is unreachable",
            "connect timed out", "Read timed out", "timed out", "timeout");

    /** 类型加固定字段：服务商报错、数据库的 SQLState、HTTP 状态、本项目异常自带的分类与代码、系统说法。 */
    private static String kind(Throwable t) {
        StringBuilder out = new StringBuilder(t.getClass().getName());
        if (t instanceof OpenAiHttpException h) return out + " (" + upstream(h.code(), h.getMessage(), null) + ")";
        if (t instanceof SQLException s) {
            return out + " (SQLState=" + token(s.getSQLState()) + " code=" + s.getErrorCode() + ")";
        }
        if (t instanceof RestClientResponseException r) return out + " (HTTP " + r.getStatusCode().value() + ")";
        if (t.getClass().getName().startsWith("com.checkba.")) {
            for (String field : List.of("Kind", "Code", "Status", "Feature")) {
                Object value = property(t, field);
                if (value != null) out.append(' ').append(field.toLowerCase(Locale.ROOT)).append('=').append(token(String.valueOf(value)));
            }
        }
        String message = t.getMessage() == null ? "" : t.getMessage();
        SYSTEM_PHRASES.stream().filter(message::contains).findFirst().ifPresent(p -> out.append(" (").append(p).append(')'));
        return out.toString();
    }

    /** 异常类上的 getX() 或 x()，没有就是 null。 */
    private static Object property(Throwable t, String name) {
        for (String method : List.of("get" + name, name.toLowerCase(Locale.ROOT))) {
            try {
                return t.getClass().getMethod(method).invoke(t);
            } catch (ReflectiveOperationException | RuntimeException absent) {
                // 换下一种写法
            }
        }
        return null;
    }

    private static Throwable copy(Throwable t, int depth) {
        Throwable cause = t.getCause() == null || t.getCause() == t || depth > 8 ? null : copy(t.getCause(), depth + 1);
        Throwable out = new Throwable(kind(t), cause);
        out.setStackTrace(t.getStackTrace());
        return out;
    }
}
