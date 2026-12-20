// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * create_assignment 的参数。确认闸与工具本身用同一个 {@link #validate()}：参数不合法时确认闸不出卡，
 * 工具照常分发并把同一句错误交回模型，什么都不建。
 */
public record AssignmentDraft(String title, String instruction, String triggerType, String frequency,
                              Integer dayOfWeek, String timeOfDay,
                              LocalDate targetDate, Integer leadDays, String targetLabel,
                              Long sourceTaskId, String outputMode) {

    /** 兼容 Slice 1 六参构造（日期临近字段为空、默认新草稿产出）。 */
    public AssignmentDraft(String title, String instruction, String triggerType, String frequency,
                           Integer dayOfWeek, String timeOfDay) {
        this(title, instruction, triggerType, frequency, dayOfWeek, timeOfDay,
                null, null, null, null, AssistantAssignment.OUTPUT_NEW_DRAFT);
    }

    static final int MAX_TITLE = 40;
    static final int MAX_INSTRUCTION = 2000;
    static final int MAX_TARGET_LABEL = 40;
    public static final int MAX_LEAD_DAYS = 365;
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
        Integer day = parseStrictInt(args.get("dayOfWeek"), 1, 7);
        Integer lead = parseStrictInt(args.get("leadDays"), 0, MAX_LEAD_DAYS);
        Long taskId = parseStrictPositiveLong(args.get("sourceTaskId"));
        String rawDate = args.getStr("targetDate");
        LocalDate parsedDate = parseDate(rawDate);
        // 若传入了非空但无法解析的日期字符串，标记为哨兵 MIN 以便 validate 给出清晰报错
        if (rawDate != null && !rawDate.isBlank() && parsedDate == null) {
            parsedDate = LocalDate.MIN;
        }
        return new AssignmentDraft(args.getStr("title"), args.getStr("instruction"), args.getStr("triggerType"),
                args.getStr("frequency"), day, args.getStr("timeOfDay"),
                parsedDate, lead, args.getStr("targetLabel"), taskId, args.getStr("outputMode"));
    }

    private static Integer parseStrictInt(Object raw, int min, int max) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            if (v != Math.rint(v) || v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) return -1;
            int i = n.intValue();
            return (i >= min && i <= max) ? i : -1;
        }
        String s = String.valueOf(raw).strip();
        if (s.isEmpty()) return null;
        if (!s.matches("\\d{1,4}")) return -1;
        int i = Integer.parseInt(s);
        return (i >= min && i <= max) ? i : -1;
    }

    private static Long parseStrictPositiveLong(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            if (v != Math.rint(v) || v <= 0) return -1L;
            return n.longValue();
        }
        String s = String.valueOf(raw).strip();
        if (s.isEmpty()) return null;
        if (!s.matches("[1-9]\\d{0,17}")) return -1L;
        return Long.valueOf(s);
    }

    public static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.strip();
        if (!s.matches("\\d{4}-\\d{2}-\\d{2}")) return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 规范化后的草稿；不合法时抛 IllegalArgumentException，消息是模型能据此改参数的一句话。 */
    public AssignmentDraft validate() {
        String t = title == null ? "" : title.strip();
        String i = instruction == null ? "" : instruction.strip();
        if (t.isEmpty()) throw bad("交办还缺一个简短的名称。", "The standing instruction needs a short name.");
        if (t.length() > MAX_TITLE) throw bad("交办的名称太长了，请缩短到 " + MAX_TITLE + " 个字以内。", "The name of the standing instruction is too long; keep it under " + MAX_TITLE + " characters.");
        if (i.isEmpty()) throw bad("还没说清每次要做什么。", "It does not yet say what to do each time.");
        if (i.length() > MAX_INSTRUCTION) throw bad("每次要做的事写得太长了，请缩短到 " + MAX_INSTRUCTION + " 个字以内。",
                "What to do each time is too long; keep it under " + MAX_INSTRUCTION + " characters.");
        String mode = normalizeOutputMode(outputMode);
        String type = upper(triggerType);
        if (AssistantAssignment.NEW_FILE.equals(type)) {
            return new AssignmentDraft(t, i, type, null, null, null, null, null, null, null, mode);
        }
        if (AssistantAssignment.DATE_APPROACHING.equals(type)) {
            if (LocalDate.MIN.equals(targetDate)) {
                throw bad("目标日期格式不对，请提供有效的具体日期。", "The target date is not valid; please provide a valid date.");
            }
            if (sourceTaskId != null && sourceTaskId <= 0) {
                throw bad("对应的项目日程编号无效。", "The referenced matter date is invalid.");
            }
            if (targetDate == null && sourceTaskId == null) {
                throw bad("按日期临近的交办需要说定目标日期或对应的项目日程。",
                        "A date-approaching standing instruction needs a specific target date or an existing matter date.");
            }
            if (leadDays == null || leadDays < 0 || leadDays > MAX_LEAD_DAYS) {
                throw bad("请说清提前几天触发（0 到 365 天之间）。",
                        "Please specify how many days in advance to run (between 0 and 365 days).");
            }
            String time = (timeOfDay == null || timeOfDay.isBlank())
                    ? AssignmentSchedule.DEFAULT_DATE_TIME
                    : normalizeTime(timeOfDay);
            if (time == null) {
                throw bad("还需要一个具体时刻，例如上午 9 点（09:00）。", "It needs a time of day, for example 9 am (09:00).");
            }
            String label = targetLabel == null ? null : targetLabel.replaceAll("\\s+", " ").strip();
            if (label != null && label.isEmpty()) label = null;
            if (label != null && label.length() > MAX_TARGET_LABEL) {
                label = label.substring(0, MAX_TARGET_LABEL).strip();
            }
            return new AssignmentDraft(t, i, type, null, null, time, targetDate, leadDays, label, sourceTaskId, mode);
        }
        if (!AssistantAssignment.SCHEDULE.equals(type)) {
            // 工具错误是给模型转述的，写成律师能看懂的话（走查 W4），不出现参数名
            throw bad("交办支持三种时机：新文件进入本项目时、每天或每周的固定时间，或指定日期临近前若干天。",
                    "A standing instruction can run when a new file arrives in this project, at a fixed time every day or every week, "
                            + "or a set number of days before a target date.");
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
        return new AssignmentDraft(t, i, type, freq, day, time, null, null, null, null, mode);
    }

    private static String normalizeOutputMode(String raw) {
        if (raw == null || raw.isBlank()) return AssistantAssignment.OUTPUT_NEW_DRAFT;
        String m = upper(raw);
        if (AssistantAssignment.OUTPUT_NEW_DRAFT.equals(m) || AssistantAssignment.OUTPUT_PROPOSE_REVISION.equals(m)) {
            return m;
        }
        throw bad("交办的产出方式只能是存为新文件，或对现有文档提出修订建议。",
                "A standing instruction can either save a new draft file or propose tracked-change revisions to an existing document.");
    }

    public boolean isProposeRevision() {
        return AssistantAssignment.OUTPUT_PROPOSE_REVISION.equals(outputMode);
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
