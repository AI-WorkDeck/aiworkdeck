// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import com.checkba.util.LogSafe;
import org.slf4j.helpers.MessageFormatter;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 最近的后端日志，只留能随「报告问题」离开本机的部分。
 *
 * <p>写日志的地方有几百处直接带变量或异常说明，里面可能是文件名、正文、手机号，成文以后再用规则去筛挡不住。
 * 所以在日志成文之前就分开：本项目代码里写死的那句话照写，填进去的变量只留数字、编号、已知错误码这类形状认得出的，
 * 其余写成 {@code [N chars]}；异常只留类型、固定字段与调用栈。别的库常把整句话直接当消息传进来，只写长度。
 * 本机的日志文件不受影响。
 */
final class SafeLogTail extends AppenderBase<ILoggingEvent> {

    /** 反馈是给人和模型看的，整份日志既没用也涨库。 */
    static final int MAX_CHARS = 16 * 1024;
    /** 单条最多占一半，不能把前面的全挤掉。 */
    private static final int MAX_ENTRY = MAX_CHARS / 2;
    private static final int MAX_FRAMES = 12;
    private static final int MAX_CAUSES = 5;
    private static final String OURS = "com.checkba.";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private static final String TYPE = "(?:[a-z][a-z0-9_]*\\.)+[A-Z][\\w$]*(?:Exception|Error|Throwable|Failure)\\b";
    private static final String FIXED = "(?: \\(HTTP [1-5]\\d\\d\\)| \\(SQLState=[0-9A-Z]{5} code=-?\\d+\\))?";
    /** {@link LogSafe#why} 的写法，或异常 toString() 的开头：类型、固定字段、代码位置、逐层原因，到此为止，后面的说明不要。 */
    private static final Pattern WHY = Pattern.compile(TYPE + FIXED + "(?: at [A-Z]\\w*\\.java:\\d+)?(?: <- " + TYPE + FIXED + ")*");
    /** {@link LogSafe#upstream} 的写法；别处拼出来的文字也可能长这样，所以各字段再核对一遍，见 {@link #upstream}。 */
    private static final Pattern UPSTREAM = Pattern.compile("HTTP \\d{1,3} code=(.+?) type=(.+?)(?: limitSource=(.+?))? requestId=(\\S+) provider=(\\S+) body=(?:null|\\[\\d+ chars])");
    /** 错误码连写成一个词；带空格、点的可能是文件名。 */
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_]+");
    private static final Pattern LENGTH_ONLY = Pattern.compile("\\[\\d+ chars]");

    private final Deque<String> entries = new ArrayDeque<>();
    private int size;

    SafeLogTail() {
        setName("FEEDBACK_LOG_TAIL");
    }

    @Override
    protected void append(ILoggingEvent event) {
        // 调试级别只有用户自己打开才有，内容没有逐条看过
        if (!event.getLevel().isGreaterOrEqual(Level.INFO)) return;
        String entry = render(event);
        if (entry.length() > MAX_ENTRY) entry = entry.substring(0, MAX_ENTRY - 2) + "…\n";
        synchronized (entries) {
            entries.addLast(entry);
            size += entry.length();
            while (size > MAX_CHARS) size -= entries.removeFirst().length();
        }
    }

    String text() {
        synchronized (entries) {
            return String.join("", entries);
        }
    }

    private static String render(ILoggingEvent event) {
        String logger = event.getLoggerName();
        String message;
        if (logger.startsWith(OURS)) {
            Object[] args = event.getArgumentArray() == null ? new Object[0] : event.getArgumentArray().clone();
            for (int i = 0; i < args.length; i++) args[i] = argument(args[i]);
            message = MessageFormatter.arrayFormat(event.getMessage(), args, null).getMessage();
        } else {
            message = LogSafe.chars(event.getFormattedMessage());
        }
        StringBuilder out = new StringBuilder(TIME.format(Instant.ofEpochMilli(event.getTimeStamp())))
                .append(' ').append(event.getLevel()).append(' ').append(logger.substring(logger.lastIndexOf('.') + 1))
                .append(" : ").append(message).append('\n');
        IThrowableProxy proxy = event.getThrowableProxy();
        if (proxy instanceof ThrowableProxy p) stack(p.getThrowable(), out);
        // 兜底：万一写死的那句话里拼进了网址或令牌
        return LogSafe.withoutSecrets(out.toString());
    }

    private static void stack(Throwable thrown, StringBuilder out) {
        Throwable t = LogSafe.trace(thrown);
        for (int depth = 0; t != null && depth <= MAX_CAUSES; depth++) {
            out.append(depth == 0 ? "" : "Caused by: ").append(t.getMessage()).append('\n');
            StackTraceElement[] frames = t.getStackTrace();
            for (int i = 0; i < Math.min(frames.length, MAX_FRAMES); i++) out.append("\tat ").append(frames[i]).append('\n');
            t = t.getCause();
        }
    }

    private static Object argument(Object value) {
        if (value == null || value instanceof Boolean) return value;
        if (value instanceof Enum<?> e) return e.name();
        if (value instanceof Throwable t) return LogSafe.why(t);
        // 11 位起可能是手机号、证件号
        if (value instanceof Number n) return String.valueOf(n).replaceAll("\\D", "").length() > 10 ? LogSafe.chars(n) : n;
        if (!(value instanceof CharSequence)) return LogSafe.chars(value);
        String s = value.toString();
        if (LENGTH_ONLY.matcher(s).matches() || upstream(s) || !LogSafe.date(s).equals(LogSafe.chars(s))) return s;
        // 四位以上的纯数字文字可能是验证码、密码；编号都是数值类型，不走这里
        if (s.matches("\\d+")) return s.length() <= 3 ? s : LogSafe.chars(s);
        if (!LogSafe.id(s).equals(LogSafe.chars(s)) || CODE.matcher(s).matches() && s.equals(LogSafe.token(s))) return s;
        return exceptionText(s);
    }

    private static boolean upstream(String s) {
        Matcher m = UPSTREAM.matcher(s);
        return m.matches() && fixed(m.group(1), LogSafe::token) && fixed(m.group(2), LogSafe::token) && fixed(m.group(3), LogSafe::token)
                && fixed(m.group(4), LogSafe::requestId) && fixed(m.group(5), LogSafe::provider);
    }

    private static boolean fixed(String field, UnaryOperator<String> check) {
        return field == null || field.equals("-") || field.equals(check.apply(field));
    }

    private static String exceptionText(String s) {
        Matcher why = WHY.matcher(s);
        if (!why.lookingAt()) return LogSafe.chars(s);
        return why.end() == s.length() ? s : why.group() + " " + LogSafe.chars(s.substring(why.end()));
    }
}
