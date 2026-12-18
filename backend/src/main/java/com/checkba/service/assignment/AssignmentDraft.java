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
        String i = instruction == null ? "" : instruction.strip();
        if (t.isEmpty()) throw bad("缺少 title：用一个短标题概括这件交办。", "Missing title: give the standing instruction a short title.");
        if (t.length() > MAX_TITLE) throw bad("title 不能超过 " + MAX_TITLE + " 个字。", "title must be at most " + MAX_TITLE + " characters.");
        if (i.isEmpty()) throw bad("缺少 instruction：写清每次要做的事。", "Missing instruction: say what to do each time.");
        if (i.length() > MAX_INSTRUCTION) throw bad("instruction 不能超过 " + MAX_INSTRUCTION + " 个字。",
                "instruction must be at most " + MAX_INSTRUCTION + " characters.");
        String type = upper(triggerType);
        if (AssistantAssignment.NEW_FILE.equals(type)) {
            return new AssignmentDraft(t, i, type, null, null, null);
        }
        if (!AssistantAssignment.SCHEDULE.equals(type)) {
            throw bad("triggerType 只能是 NEW_FILE（新文件进入项目时）或 SCHEDULE（每天或每周定时）。"
                            + "按日期临近触发暂不支持：如实告诉用户这个还做不了，不要改成别的触发方式。",
                    "triggerType must be NEW_FILE (a new file enters the project) or SCHEDULE (a daily or weekly time). "
                            + "Date-based triggers are not available yet: tell the user so, and do not substitute another trigger.");
        }
        String freq = upper(frequency);
        if (!AssistantAssignment.DAILY.equals(freq) && !AssistantAssignment.WEEKLY.equals(freq)) {
            throw bad("SCHEDULE 需要 frequency：DAILY（每天）或 WEEKLY（每周）。",
                    "SCHEDULE needs frequency: DAILY or WEEKLY.");
        }
        String time = normalizeTime(timeOfDay);
        if (time == null) {
            throw bad("timeOfDay 须为 24 小时制 HH:mm，例如 09:00。", "timeOfDay must be 24-hour HH:mm, for example 09:00.");
        }
        Integer day = null;
        if (AssistantAssignment.WEEKLY.equals(freq)) {
            if (dayOfWeek == null || dayOfWeek < 1 || dayOfWeek > 7) {
                throw bad("WEEKLY 需要 dayOfWeek：1–7，周一为 1。", "WEEKLY needs dayOfWeek from 1 to 7, Monday = 1.");
            }
            day = dayOfWeek;
        }
        return new AssignmentDraft(t, i, type, freq, day, time);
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
