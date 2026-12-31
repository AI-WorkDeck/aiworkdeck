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
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 日志只记长度：正文、检索词、查询对象、文件名与路径、网址、工具参数一律用 {@link #chars}。
 * 异常说明里常带文件名或正文，处理这些内容的地方用 {@link #trace} / {@link #why}：只留类型、位置与固定字段。
 */
public final class LogSafe {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String MISMATCH = "格式不符";

    /** 错误码与错误类型由这些词拼成（下划线、连字符、点、空格、大小写交界处断开），有一个词不在表里就整个不写。 */
    private static final Set<String> ERROR_WORDS = words("a access account action afford agent ai aliyun already api app apps args argument arguments arrearage "
            + "assistant auth authentication authorization authorized bad balance bandwidth base billing blocked body bridge bucket budget busy "
            + "cancelled canceled capacity cert certificate changed client closed cloud code concurrency concurrent config configuration "
            + "configured confirm conflict connect connection consent content context credential credentials credits data database daily "
            + "data deadline delete directory denied deploy deployment deprecated desktop digest disabled dns does down duplicate empty endpoint "
            + "engine enough entity error exceed exceeded exception exist exists expired external fail failed failure feature field file fair filter "
            + "folder forbidden found format free frequency function gateway gone group header http id image import in inactive input inspection instance "
            + "insufficient internal interrupted invalid is job key large length library license limit limited limitation limits location locked login long "
            + "market match max maximum meeting member message messages method min minute missing model moderation month monthly name "
            + "network no non not note object ocr offline ok on open openai openrouter operation organization out output overdue overload overloaded "
            + "page param parameter parameters params parse password path payload payment pending per permission permissions "
            + "plan platform plugin policy postpaid prepaid processing progress project prompt provider proxy qps queue quota rate read reason rpm tpm runtime "
            + "record recording refused region rejected remote request requests required resolution resource response retry revoked role route run "
            + "runtime safety save schema scope security server service session setup signature signed size sms space speech state status "
            + "stdio storage stream subscription such suspended system task team temporarily tenant text throttled throttling throughput "
            + "time timeout token tokens too tool traffic transfer transport tts type unauthorized unavailable uncertain unknown "
            + "unpaid unprocessable illegal isp isv mobile business amount number phone template sign signname wx skewed active violation algo available channel foreign repository connected unpurchased allocated allocation burst decommissioned purchase unresolved unsupported unverified upload upstream url usage user validation value variable version "
            + "wait workspace write wrong zone");
    private static final Pattern WORD_BREAK = Pattern.compile("[_.\\- ]+|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");

    /** 请求编号：UUID、16 到 64 位小写十六进制，或已知前缀加编号；前缀后面四个字母以上的一节都要带数字，词语与姓名过不了。 */
    private static final Pattern REQUEST_ID = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
            + "|(?=[0-9]*[a-f])[0-9a-f]{16,64}(?:-[A-Z]{3})?"
            + "|(?:req|request|gen|chatcmpl|cmpl|msg|resp|trace|as)(?=[A-Za-z_-]*[0-9])(?:[_-](?![A-Za-z]{4,}(?:[_-]|$))[A-Za-z0-9]{1,40}){1,6}");

    private static final Set<String> PROVIDERS = words("ai21 aionlabs akashml alibaba alibabacloud amazonbedrock ambient anthropic arceeai "
            + "atlascloud avian azure baidu bailian baseten blackforestlabs byteplus cerebras chutes cirrascale clarifai cloudflare cohere crusoe "
            + "dashscope deepinfra deepseek dekallm featherless fireworks friendli gmicloud google googleaistudio googlevertex groq hyperbolic "
            + "inception inceptron inferencenet infermatic inflection ionet ionstream kimi kluster lambda liquid mancer mancer2 mara "
            + "meta minimax mistral modelrun modular moonshot moonshotai morph ncompass nebius nebiustokenfactory nextbit nineteen novita novitaai nvidia ollama openai openinference "
            + "openrouter parasail perplexity phala recraft relace sambanova seed siliconflow sourceful stealth stepfun streamlake switchpoint targon "
            + "tencent together togetherai ubicloud upstage venice volcengine wafer wandb xai xiaomi zai zhipu unknown");

    /** 工具参数的固定取值（动作、范围、对齐方式、期限种类……），取自各工具的参数说明；新增取值忘了加进来，日志只会少写一个词。 */
    private static final Set<String> CHOICES = words("accept accept_all active activate add after all anchor appeal_judgment appeal_ruling apply "
            + "area atleast auto bar before between board both bottom bullet cell center character chinese clause clear clearall col collapse_end "
            + "collapse_start column combined conclusion contents conversation create cursor custom date day deadline decimal decision "
            + "deep default defense delete delete_cols delete_rows docket document docx done double doughnut ellipse end endnote equal evidence "
            + "exactly export_pdf extract fact false firm firstpage fixed footer footnote formats formula freeze_at freeze_cols freeze_rows gaps global greater "
            + "greaterequal group header hearing heading1 heading2 heading3 heading4 hide house hybrid icp income insert insert_cols insert_rows "
            + "inside intl_patent ipr_pledge issue justify keyword landscape lecture left legal less lessequal letter limitation line list "
            + "listedcompany meeting merge month move multilevel multiple none normal notbetween notequal online open orphan other outer "
            + "outside overwrite page paragraph paren_chinese party patent per_record pie plan portrait preference print project projectname projecttype proportional "
            + "protect quick read rectangle red_flags reference refine reject reject_all remove rename reopen reply resolve retrial right "
            + "rotate row save scatter sectionnext selection semantic set_height set_text set_width sheet show single software_copyright "
            + "split stale standard start stock_basic targetcompany team text time todo top top10_holders total trademark "
            + "transactionamount transactionstructure triangle true unfreeze ungroup unmerge unprotect unverified user verify whole wholenumber workbook "
            + "work_copyright workday xlsx year a3 a4 a5 b4 b5 litigation.diagram textlength");

    private static final Pattern ID = Pattern.compile("(?:__ai_anchor_|p|shape|comment|c|s)?[_-]?\\d{1,6}|\\{?[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}}?");
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}|\\d{1,2}:\\d{2}");

    private LogSafe() {}

    private static Set<String> words(String list) {
        return Set.copyOf(List.of(list.split(" +")));
    }

    public static String chars(Object value) {
        return value == null ? "null" : "[" + String.valueOf(value).length() + " chars]";
    }

    /** 只有几种取值的参数：在已知取值里才写，否则只记长度。模型可以往任何参数里填任何字，未经核对的不能照写。 */
    public static String choice(Object value) {
        if (value instanceof Number || value instanceof Boolean) return String.valueOf(value);
        return value instanceof String v && (CHOICES.contains(v.trim().toLowerCase(Locale.ROOT)) || v.matches("\\d{1,6}")) ? v.trim() : chars(value);
    }

    /** 锚点号、批注号、形状号：形如编号才写，否则只记长度。 */
    public static String id(Object value) {
        return value != null && ID.matcher(String.valueOf(value)).matches() ? String.valueOf(value) : chars(value);
    }

    /** 程序自己的安装路径：用户目录换成 ~（目录名常是本人姓名），其余照写。案件文件的路径不要用它，用 {@link #chars}。 */
    public static String home(Object path) {
        return path == null ? "null" : String.valueOf(path).replace(System.getProperty("user.home"), "~");
    }

    private static final String REMOVED = "[removed]";
    /** 问号后面跟着「名=值」的整段查询串：预签名地址的签名、有效期、密钥编号，以及没有编码的文件名与检索词，都在里面。 */
    private static final Pattern QUERY = Pattern.compile("\\?[^\\s\"<>=]{1,200}=[^\\s\"<>]*");
    /** 本产品各类令牌、OpenAI 系与 GitHub 密钥、阿里云 AccessKeyId、JWT、Bearer/Basic 头：看样子就认得出。 */
    private static final Pattern CREDENTIAL = Pattern.compile("(?<![A-Za-z0-9])(?:awd[a-z]{0,4}_[\\w-]{6,}|sk-[\\w-]{12,}|gh[a-z]_\\w{12,}|github_pat_\\w{12,}"
            + "|LTAI\\w{8,}|STS\\.\\w{8,}|eyJ[\\w-]{8,}(?:\\.[\\w-]+){1,4}|(?i:Bearer|Basic)\\h+[\\w.~+/=-]{8,})");
    /** 名字与值之间：冒号、等号前后可有空白，名字可带引号（含转义过的）。 */
    private static final String SEPARATOR = "\\\\{0,4}[\"']?\\h*+[=:：]\\h*+";
    /** 已经只剩长度、或已经去掉的。 */
    private static final String NOT_DONE = "(?!\\[removed]|\\[\\d{1,9} chars])";
    /** 这两种请求头的值里有空格、分号与引号，一直去到行尾。 */
    private static final Pattern SECRET_HEADER = Pattern.compile("(?i)(?<![\\w-])([\\w-]{0,40}(?:authorization|cookie)" + SEPARATOR + ")" + NOT_DONE + "[^\\r\\n]+");
    /** 名字以这些词结尾的字段（查询参数、请求头、JSON 键）；token、sessionId 后面的纯数字是用量与编号，留着。带引号的值去到收尾引号。 */
    private static final Pattern NAMED_SECRET = Pattern.compile("(?i)(?<![\\w-])([\\w-]{0,40}(?:(?:token|session[_-]?id)(?!" + SEPARATOR + "\\d{1,9}(?![\\w~+/=-]|\\.\\w))"
            + "|signature|secret|password|passwd|credential|ticket|api[_-]?key|access[_-]?key(?:[_-]?id)?|secret[_-]?key)" + SEPARATOR + ")" + NOT_DONE
            + "(?:(\")[^\"\\\\\\r\\n]*+(?:\\\\.[^\"\\\\\\r\\n]*+){0,200}+|(')[^'\\r\\n]*+|(\\\\{1,4}[\"'])[^\"'\\r\\n]*+|[^\\s\"'&,;<>}\\]\\\\]+)");

    /** 整段日志要离开本机时用：去掉网址的查询串与各类令牌、密钥，其余照写。平时写日志不靠它兜底，仍用上面几个方法。 */
    public static String withoutSecrets(String text) {
        String out = QUERY.matcher(text).replaceAll("?" + REMOVED);
        out = SECRET_HEADER.matcher(out).replaceAll("$1" + REMOVED);
        out = CREDENTIAL.matcher(out).replaceAll(REMOVED);
        return NAMED_SECRET.matcher(out).replaceAll("$1$2$3$4" + REMOVED);
    }

    /** yyyy-MM-dd 或 HH:mm 才写，否则只记长度。 */
    public static String date(String value) {
        return value != null && DATE.matcher(value).matches() ? value : chars(value);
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
        String id = first(root.get("request_id"), first(error.get("request_id"), first(root.get("RequestId"), requestId)));
        String provider = first(error.path("metadata").get("provider_name"), null);
        String limitSource = first(error.path("metadata").get("limit_source"), null);
        return "HTTP " + status + " code=" + token(first(error.get("code"), first(error.get("Code"), first(error.get("error"), null)))) + " type=" + token(first(error.get("type"), null))
                + (limitSource == null ? "" : " limitSource=" + token(limitSource)) + " requestId=" + requestId(id) + " provider=" + provider(provider)
                + " body=" + chars(body);
    }

    /** 错误码、错误类型：1 到 6 位纯数字，或全由 {@link #ERROR_WORDS} 拼成；其余（姓名、整句话、证件号、密钥）写「格式不符」。 */
    public static String token(String value) {
        if (value == null) return "-";
        if (value.matches("\\d{1,6}")) return value;
        if (value.length() > 64) return MISMATCH;
        for (String word : WORD_BREAK.split(value)) {
            if (!ERROR_WORDS.contains(word.toLowerCase(Locale.ROOT)) && !word.matches("\\d{1,3}")) return MISMATCH;
        }
        return value.matches(".*[A-Za-z].*") ? value : MISMATCH;
    }

    /** 请求编号：形状像编号才写；连续 11 位以上数字（电话、证件号）不写。 */
    public static String requestId(String value) {
        if (value == null) return "-";
        return REQUEST_ID.matcher(value).matches() && (value.length() == 36 || !value.matches(".*\\d{11}.*")) ? value : MISMATCH;
    }

    /** 供应商名：在已知名单里才写。 */
    public static String provider(String value) {
        if (value == null) return "-";
        return PROVIDERS.contains(value.toLowerCase(Locale.ROOT).replaceAll("[ ._/-]", "")) ? value.replace(' ', '-') : "未知供应商";
    }

    private static String first(JsonNode node, String otherwise) {
        return node == null || node.isNull() || node.isMissingNode() ? otherwise : node.isValueNode() ? node.asText() : "{}";
    }

    /** 同一个异常的类型与调用栈，不带说明文字，只留排障用的固定字段（见 {@link #kind}）。 */
    public static Throwable trace(Throwable t) {
        return t == null || t instanceof Traced ? t : copy(t, 0);
    }

    /** {@link #trace} 的结果：说明里只有类型与固定字段，再处理一次不会丢掉原来的类型。 */
    private static final class Traced extends Throwable {
        Traced(String kind, Throwable cause) {
            super(kind, cause);
        }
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
            "connect timed out", "Read timed out", "timed out", "timeout",
            "unexpected end of stream", "Canceled", "There is not enough space on the disk", "being used by another process",
            "磁盘空间不足", "另一个程序正在使用此文件");

    /** 说明里的 HTTP 状态（Ollama 写成 status code: 404）与浏览器网络错误码。 */
    private static final Pattern FIXED_CODE = Pattern.compile("\\bHTTP [1-5]\\d\\d\\b|\\bstatus code: [1-5]\\d\\d\\b|\\bnet::ERR_[A-Z_]{3,40}\\b");

    /** 类型加固定字段：服务商报错、数据库的 SQLState、HTTP 状态、本项目异常自带的分类与代码、系统说法。 */
    private static String kind(Throwable t) {
        if (t instanceof Traced) return t.getMessage();
        StringBuilder out = new StringBuilder(t.getClass().getName());
        if (t instanceof OpenAiHttpException h) return out + " (" + upstream(h.code(), h.getMessage(), null) + ")";
        if (t instanceof SQLException s) {
            String state = s.getSQLState();
            return out + " (SQLState=" + (state == null ? "-" : state.matches("[0-9A-Z]{5}") ? state : MISMATCH) + " code=" + s.getErrorCode() + ")";
        }
        if (t instanceof RestClientResponseException r) return out + " (HTTP " + r.getStatusCode().value() + ")";
        if (t.getClass().getName().startsWith("com.checkba.")) {
            for (String field : List.of("Kind", "Code", "Status", "Feature")) {
                Object value = property(t, field);
                if (value != null) out.append(' ').append(field.toLowerCase(Locale.ROOT)).append('=').append(value instanceof Enum<?> e ? e.name() : token(String.valueOf(value)));
            }
        }
        String message = t.getMessage() == null ? "" : t.getMessage();
        SYSTEM_PHRASES.stream().filter(message::contains).findFirst().ifPresent(p -> out.append(" (").append(p).append(')'));
        Matcher fixed = FIXED_CODE.matcher(message);
        if (fixed.find()) out.append(" (").append(fixed.group()).append(')');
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
        Throwable out = new Traced(kind(t), cause);
        out.setStackTrace(t.getStackTrace());
        return out;
    }
}
