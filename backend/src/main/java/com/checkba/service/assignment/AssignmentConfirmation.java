// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.ProjectTask;
import com.checkba.service.LangText;
import com.checkba.service.ai.AskUserQuestion;

import java.time.LocalDate;
import java.util.function.Function;

/**
 * create_assignment 的确认卡（dev-board#2509）。走现有确认闸：编排器在分发前拦下，出这张卡，
 * 律师点「确认」后按原参数执行一次（{@code DestructiveConfirmation.isApproval} 认这个标签）。
 */
public final class AssignmentConfirmation {
    private AssignmentConfirmation() {}

    public static final String TOOL = "create_assignment";
    public static final String CONFIRM_ZH = "确认";
    public static final String CONFIRM_ZH_HANT = "確認";
    public static final String CONFIRM_EN = "Confirm";
    static final String CANCEL_ZH = "取消";
    static final String CANCEL_EN = "Cancel";
    static final int MAX_INSTRUCTION_SHOWN = 120;

    /**
     * 律师在确认卡上点了「确认」、正在按原参数重放的那一次调用（dev-board#2509 P1-1）。
     * 编排器重放前放进来、分发完收回；工具只认这里的参数 JSON——没经过确认卡的调用什么也建不了，
     * 执行用的参数与卡上显示的是同一份、同一个解析器读的。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> APPROVED =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static void approve(String conversationId, String argsJson) {
        if (conversationId != null && argsJson != null) APPROVED.put(conversationId, argsJson);
    }

    public static void withdraw(String conversationId) {
        if (conversationId != null) APPROVED.remove(conversationId);
    }

    /** 取走这条会话刚确认的参数；没有（没过卡）返回 null。 */
    public static String takeApproved(String conversationId) {
        return conversationId == null ? null : APPROVED.remove(conversationId);
    }

    /** 单选回答里，这几个标签算「确认」。 */
    public static boolean isConfirmLabel(String label) {
        return CONFIRM_ZH.equals(label) || CONFIRM_ZH_HANT.equals(label) || CONFIRM_EN.equals(label);
    }

    /**
     * 确认卡弹出前的完整参数与日期校验（Slice 2 SF-5）：校验草稿合法性，并对 DATE_APPROACHING 校验
     * 关联日程是否解析出有效目标日期且目标日期不早于今天。通过返回 null，不通过返回给模型看的纯语言说明。
     */
    public static String refusalProblem(String argsJson, Function<Long, ProjectTask> taskLookup, LocalDate today) {
        String base = AssignmentDraft.problemWith(argsJson);
        if (base != null) return base;
        AssignmentDraft d = AssignmentDraft.fromArgsJson(argsJson);
        if (!AssistantAssignment.DATE_APPROACHING.equals(d.triggerType())) return null;
        LocalDate resolved = resolveTargetDate(d, taskLookup);
        if (resolved == null) {
            return LangText.of(
                    "没有找到对应的项目日程，或该日程尚未设置日期，请先用 task_list 核实日期或直接指定目标日期。",
                    "Could not find that project task or it has no due date. Check task_list or specify a target date.");
        }
        LocalDate refToday = today == null ? LocalDate.now() : today;
        if (resolved.isBefore(refToday)) {
            return LangText.of(
                    "目标日期不能早于今天。",
                    "The target date cannot be in the past.");
        }
        return null;
    }

    private static LocalDate resolveTargetDate(AssignmentDraft d, Function<Long, ProjectTask> taskLookup) {
        LocalDate targetDate = d.targetDate();
        if (AssistantAssignment.DATE_APPROACHING.equals(d.triggerType()) && d.sourceTaskId() != null && taskLookup != null) {
            ProjectTask task = taskLookup.apply(d.sourceTaskId());
            if (task != null && task.getDueDate() != null) targetDate = task.getDueDate();
        }
        return targetDate;
    }

    /** 参数必须先过 {@link AssignmentDraft#validate()}；不合法的调用不出卡。 */
    public static AskUserQuestion question(String argsJson, String id, String capLabel) {
        return question(argsJson, id, capLabel, null, LocalDate.now());
    }

    /** 同 {@link #question(String, String, String)}；关联项目日程时可传入查找函数以在确认卡上展示准确日期与名称。 */
    public static AskUserQuestion question(String argsJson, String id, String capLabel,
                                           Function<Long, ProjectTask> taskLookup) {
        return question(argsJson, id, capLabel, taskLookup, LocalDate.now());
    }

    /** 同 {@link #question(String, String, String, Function)}，可注入参考日期以稳定校验与测试。 */
    public static AskUserQuestion question(String argsJson, String id, String capLabel,
                                           Function<Long, ProjectTask> taskLookup, LocalDate today) {
        return question(argsJson, id, capLabel, taskLookup, today, null, null);
    }

    /** 同上，另加两行：交给哪个助理、哪个案件（dev-board#2588）；名字为空的那行不写。 */
    public static AskUserQuestion question(String argsJson, String id, String capLabel,
                                           Function<Long, ProjectTask> taskLookup, LocalDate today,
                                           String assistantName, String matterName) {
        AssignmentDraft d = AssignmentDraft.fromArgsJson(argsJson).validate();
        LocalDate targetDate = d.targetDate();
        String targetLabel = d.targetLabel();
        if (AssistantAssignment.DATE_APPROACHING.equals(d.triggerType()) && d.sourceTaskId() != null && taskLookup != null) {
            ProjectTask task = taskLookup.apply(d.sourceTaskId());
            if (task != null) {
                if (task.getDueDate() != null) targetDate = task.getDueDate();
                if ((targetLabel == null || targetLabel.isBlank()) && task.getTitle() != null && !task.getTitle().isBlank()) {
                    targetLabel = task.getTitle().strip();
                }
            }
        }
        if (AssistantAssignment.DATE_APPROACHING.equals(d.triggerType())) {
            if (targetDate == null) {
                throw new IllegalArgumentException(LangText.of(
                        "没有找到对应的项目日程，或该日程尚未设置日期，请先用 task_list 核实日期或直接指定目标日期。",
                        "Could not find that project task or it has no due date. Check task_list or specify a target date."));
            }
            LocalDate refToday = today == null ? LocalDate.now() : today;
            if (targetDate.isBefore(refToday)) {
                throw new IllegalArgumentException(LangText.of(
                        "目标日期不能早于今天。",
                        "The target date cannot be in the past."));
            }
        }
        // Round-9 P1 #5b: NEW_FILE 监听进入本项目的全部新文件（不按发送方过滤），在确认卡上如实写明边界而非静默扩大范围
        String when = AssistantAssignment.NEW_FILE.equals(d.triggerType())
                ? LangText.of("项目有新文件进入时（不区分来源）", "When any new file enters this project, regardless of sender")
                : AssignmentTexts.when(d.triggerType(), d.frequency(), d.dayOfWeek(), d.timeOfDay(),
                        targetDate, d.leadDays(), targetLabel);
        String what = shorten(d.instruction());
        String safetyZh = d.isProposeRevision()
                ? "以待审修订建议呈现，经你接受前不改原文件。"
                : "结果存成新文件，不改原文件。";
        String safetyEn = d.isProposeRevision()
                ? "Proposed as pending tracked changes; your files are not changed until you accept."
                : "Results are saved as new files; your files are not changed.";
        // 三行短句，统一标点并以不换行空格紧锁金额，避免在 $5.00 前孤立断行（dev-board#2509 Round-4 Bug #8）
        String who = line("交给：", "Assistant: ", assistantName) + line("案件：", "Matter: ", matterName);
        String q = LangText.of(
                when + "：" + what + "。\n" + who + safetyZh + "\n每月上限\u00A0" + capLabel + "，可在交办里修改。",
                "Standing instruction (" + lowerFirst(when) + "): " + what + ".\n"
                        + who + safetyEn + "\n"
                        + "Monthly cap\u00A0" + capLabel + ", editable in Standing Instructions.");
        JSONArray options = new JSONArray();
        options.add(new JSONObject().set("label", LangText.of(CONFIRM_ZH, CONFIRM_EN)).set("description", ""));
        options.add(new JSONObject().set("label", LangText.of(CANCEL_ZH, CANCEL_EN)).set("description", ""));
        // 卡片标题上限 16 字（AskUserQuestion.MAX_HEADER_CHARS），英文放不下「Standing instruction」，正文首句补上
        return AskUserQuestion.of(q, options.toString(), false, LangText.of("交办", "Instruction"), id)
                .withoutOther()
                .withConfirmKind("assignment");
    }

    /** "$5.00" / "¥30.00"。 */
    public static String capLabel(long cents, String currency) {
        String amount = String.format(java.util.Locale.ROOT, "%d.%02d", cents / 100, Math.abs(cents % 100));
        return "CNY".equals(currency) ? "¥" + amount : "$" + amount;
    }

    private static String line(String zh, String en, String name) {
        String one = name == null ? "" : name.replaceAll("\\s+", " ").strip();
        if (one.isEmpty()) return "";
        return LangText.of(zh, en) + (one.length() <= MAX_INSTRUCTION_SHOWN ? one : one.substring(0, MAX_INSTRUCTION_SHOWN) + "…") + "\n";
    }

    private static String lowerFirst(String s) {
        return s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static String shorten(String instruction) {
        String s = instruction.replaceAll("\\s+", " ").strip();
        s = s.replaceAll("[。．.！!；;，,、：:\\s]+$", "");
        return s.length() <= MAX_INSTRUCTION_SHOWN ? s : s.substring(0, MAX_INSTRUCTION_SHOWN) + "…";
    }
}
