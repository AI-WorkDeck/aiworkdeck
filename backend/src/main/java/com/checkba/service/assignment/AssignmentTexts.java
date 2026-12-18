// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;

/** 交办给律师看的文案（按当前界面语言）。一句一个意思，不讲内部机制。 */
public final class AssignmentTexts {
    private AssignmentTexts() {}

    public static final String NO_BALANCE = "NO_BALANCE";
    public static final String NOT_SIGNED_IN = "NOT_SIGNED_IN";
    public static final String CAP = "CAP";
    public static final String NO_ACCESS = "NO_ACCESS";
    public static final String USER = "USER";
    public static final String INTERRUPTED = "INTERRUPTED";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String MODEL_ERROR = "MODEL_ERROR";
    public static final String NEEDS_INPUT = "NEEDS_INPUT";
    public static final String EMPTY = "EMPTY";
    public static final String SAVE_FAILED = "SAVE_FAILED";
    public static final String START_FAILED = "START_FAILED";

    private static final String[] DAYS_ZH = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};
    private static final String[] DAYS_EN = {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};

    public static String sourceName() {
        return LangText.of("交办", "Standing instructions");
    }

    /** 「AI Assistant Files」下存放交办产出的子文件夹名。 */
    public static String folderName() {
        return LangText.of("交办", "Standing instructions");
    }

    /** 产出文档的第一行。 */
    public static String documentNote() {
        return LangText.of("本文件由 AI 助手按交办生成，尚未经人审核。",
                "The AI Assistant produced this file under a standing instruction. It has not been reviewed.");
    }

    /** 回答里没有 entry 块时的「做了什么」。 */
    public static String didFallback() {
        return LangText.of("已按交办处理，结果存成了新文件。", "Done as instructed. The result is saved as a new file.");
    }

    /** 什么时候运行：「新文件进入本项目时」「每天 09:00」「每周三 09:00」。 */
    public static String when(String triggerType, String frequency, Integer dayOfWeek, String timeOfDay) {
        if (AssistantAssignment.NEW_FILE.equals(triggerType)) {
            return LangText.of("新文件进入本项目时", "When a new file enters this project");
        }
        if (AssistantAssignment.WEEKLY.equals(frequency) && dayOfWeek != null && dayOfWeek >= 1 && dayOfWeek <= 7) {
            return LangText.of("每" + DAYS_ZH[dayOfWeek - 1] + " " + timeOfDay,
                    "Every " + DAYS_EN[dayOfWeek - 1] + " at " + timeOfDay);
        }
        return LangText.of("每天 " + timeOfDay, "Every day at " + timeOfDay);
    }

    public static String when(AssistantAssignment a) {
        return when(a.getTriggerType(), a.getFrequency(), a.getDayOfWeek(), a.getTimeOfDay());
    }

    /** 失败回报的那句话。MODEL_ERROR / NEEDS_INPUT 带上运行时记下的原话。 */
    public static String failure(String code, String stored) {
        String detail = stored == null ? "" : stored.strip();
        if (code == null) code = MODEL_ERROR;
        return switch (code) {
            case NO_BALANCE -> LangText.of("余额不足，这次没有运行。充值后在交办列表里恢复。",
                    "Your balance is too low, so this did not run. Top up, then resume it in Standing instructions.");
            case NOT_SIGNED_IN -> LangText.of("需要登录账户，这次没有运行。登录后在交办列表里恢复。",
                    "You need to sign in, so this did not run. Sign in, then resume it in Standing instructions.");
            case CAP -> LangText.of("本月上限已到，这次没有运行。下月自动恢复，也可以调高上限。",
                    "This month's limit is reached, so this did not run. It resumes next month, or you can raise the limit.");
            case NO_ACCESS -> LangText.of("你已没有这个项目的权限，这次没有运行。",
                    "You no longer have access to this project, so this did not run.");
            case INTERRUPTED -> LangText.of("应用退出时这次运行被中断，没有自动重跑。",
                    "The app closed while this was running. It was not rerun automatically.");
            case TIMEOUT -> LangText.of("运行超过 15 分钟没有结束，已停止。",
                    "This ran for more than 15 minutes without finishing, so it was stopped.");
            case EMPTY -> LangText.of("AI 助手这次没有给出结果。", "The AI Assistant gave no result this time.");
            case SAVE_FAILED -> LangText.of("结果没能存成文件。", "The result could not be saved as a file.");
            case START_FAILED -> LangText.of("这次没能开始运行。下次触发时照常运行。",
                    "This could not start. It will run as usual next time.");
            case NEEDS_INPUT -> LangText.of("AI 助手需要你回答一个问题：", "The AI Assistant needs your answer: ")
                    + (detail.isEmpty() ? "" : detail);
            default -> detail.isEmpty()
                    ? LangText.of("AI 助手这次没能完成。", "The AI Assistant could not finish this time.")
                    : LangText.of("AI 助手这次没能完成：", "The AI Assistant could not finish this time: ") + detail;
        };
    }

    /** 这次失败是否让交办暂停了：拼在失败那句话后面。 */
    public static String pausedNote() {
        return LangText.of("交办已暂停。", "The standing instruction is paused.");
    }
}
