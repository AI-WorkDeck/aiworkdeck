// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * create_assignment 的参数。确认闸与工具本身用同一个 {@link #validate()}：参数不合法时确认闸不出卡，
 * 工具照常分发并把同一句错误交回模型，什么都不建。
 */
public record AssignmentDraft(String title, String instruction, String triggerType, String frequency,
                              Integer dayOfWeek, String timeOfDay) {

    static final int MAX_TITLE = 40;
    static final int MAX_INSTRUCTION = 2000;
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    /** 从工具调用的参数 JSON 读出草稿；读不出的字段按缺失处理，交给 validate 报错。 */
    public static AssignmentDraft fromArgsJson(String argsJson) {
        JSONObject args;
        try {
            args = argsJson == null || argsJson.isBlank() ? new JSONObject() : JSONUtil.parseObj(argsJson);
        } catch (Exception e) {
            args = new JSONObject();
        }
        // 唯一的参数解析（dev-board#2509 P1-1）：确认卡与工具执行都读这一份；只认整数或纯 ASCII 的 1–7，
        // 「+1」「３」「٣」「1.5」一律当不合法，不出卡也不执行
        Integer day = null;
        Object rawDay = args.get("dayOfWeek");
        if (rawDay instanceof Number n) day = n.doubleValue() == Math.rint(n.doubleValue()) ? n.intValue() : -1;
        else if (rawDay != null && String.valueOf(rawDay).strip().matches("[1-7]")) day = Integer.valueOf(String.valueOf(rawDay).strip());
        else if (rawDay != null && !String.valueOf(rawDay).isBlank()) day = -1;
        return new AssignmentDraft(args.getStr("title"), args.getStr("instruction"), args.getStr("triggerType"),
                args.getStr("frequency"), day, args.getStr("timeOfDay"));
    }

    /** 规范化后的草稿；不合法时抛 IllegalArgumentException，消息是模型能据此改参数的一句话。 */
    public AssignmentDraft validate() {
        String t = title == null ? "" : title.strip();
        String i = withoutAddedFollowUp(instruction == null ? "" : instruction.strip());
        if (t.isEmpty()) throw bad("交办还缺一个简短的名称。", "The standing instruction needs a short name.");
        if (t.length() > MAX_TITLE) throw bad("交办的名称太长了，请缩短到 " + MAX_TITLE + " 个字以内。", "The name of the standing instruction is too long; keep it under " + MAX_TITLE + " characters.");
        if (i.isEmpty()) throw bad("还没说清每次要做什么。", "It does not yet say what to do each time.");
        if (i.length() > MAX_INSTRUCTION) throw bad("每次要做的事写得太长了，请缩短到 " + MAX_INSTRUCTION + " 个字以内。",
                "What to do each time is too long; keep it under " + MAX_INSTRUCTION + " characters.");
        String type = upper(triggerType);
        if (AssistantAssignment.NEW_FILE.equals(type)) {
            return new AssignmentDraft(t, i, type, null, null, null);
        }
        if (!AssistantAssignment.SCHEDULE.equals(type)) {
            // 工具错误是给模型转述的，写成律师能看懂的话（走查 W4），不出现参数名
            throw bad("交办目前只支持两种时机：新文件进入本项目时，或每天、每周的固定时间。按日期临近触发还做不了。",
                    "A standing instruction can run when a new file arrives in this project, or at a fixed time every day or every week. "
                            + "Triggers tied to a date are not available yet.");
        }
        String freq = upper(frequency);
        if (!AssistantAssignment.DAILY.equals(freq) && !AssistantAssignment.WEEKLY.equals(freq)) {
            throw bad("交办目前只支持每天或每周的固定时间，或新文件到达时；每小时等更频繁的安排还做不了。",
                    "A standing instruction can run at a fixed time every day or every week, or when a new file arrives; "
                            + "hourly or more frequent schedules are not available.");
        }
        String time = normalizeTime(timeOfDay);
        if (time == null) {
            throw bad("还需要一个具体时刻，例如上午 9 点（09:00）。", "It needs a time of day, for example 9 am (09:00).");
        }
        Integer day = null;
        if (AssistantAssignment.WEEKLY.equals(freq)) {
            if (dayOfWeek == null || dayOfWeek < 1 || dayOfWeek > 7) {
                throw bad("每周的交办还需要说定星期几。", "A weekly standing instruction needs a day of the week.");
            }
            day = dayOfWeek;
        }
        return new AssignmentDraft(t, i, type, freq, day, time);
    }

    /**
     * 模型爱在每次要做的事后面补一句用户没说的「再按用户指令做进一步处理」（walk5）。结尾正好是这一类的那一小句才去掉，
     * 别的不动。
     */
    private static final java.util.regex.Pattern ADDED_FOLLOW_UP_ZH = java.util.regex.Pattern.compile(
            "[，,；;]\\s*(?:再|然后|之后|随后)?\\s*(?:按|根据|依|按照)(?:照)?(?:用户|你|我|律师)?(?:的)?(?:后续|进一步|其他|另外的)?(?:的)?(?:指令|指示|要求)"
                    + "[^，,；;。.]{0,12}?(?:处理|操作|执行|跟进)[。.]?\\s*$");
    private static final java.util.regex.Pattern ADDED_FOLLOW_UP_EN = java.util.regex.Pattern.compile(
            "[,;]?\\s*(?:and\\s+)?then\\s+[^,;.]{0,60}?\\bas\\s+(?:instructed|requested|directed)(?:\\s+by\\s+the\\s+user)?\\.?\\s*$",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    static String withoutAddedFollowUp(String instruction) {
        String s = ADDED_FOLLOW_UP_ZH.matcher(instruction).replaceFirst("");
        s = ADDED_FOLLOW_UP_EN.matcher(s).replaceFirst("");
        s = s.strip();
        return s.isEmpty() ? instruction : s;
    }

    /** 合法返回 null，否则返回错误说明。 */
    public static String problemWith(String argsJson) {
        try {
            fromArgsJson(argsJson).validate();
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    static String normalizeTime(String raw) {
        if (raw == null) return null;
        String s = raw.strip().replace('：', ':');
        if (s.matches("\\d:\\d{2}")) s = "0" + s;
        if (!s.matches("\\d{2}:\\d{2}")) return null;
        try {
            return LocalTime.parse(s, HHMM).format(HHMM);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String upper(String s) {
        return s == null ? "" : s.strip().toUpperCase(Locale.ROOT);
    }

    private static IllegalArgumentException bad(String zh, String en) {
        return new IllegalArgumentException(LangText.of(zh, en));
    }
}
