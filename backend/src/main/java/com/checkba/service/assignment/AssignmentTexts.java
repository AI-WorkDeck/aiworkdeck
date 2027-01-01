// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.service.LangText;
import com.checkba.util.ZhHantConverter;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** 交办给律师看的文案（按当前界面语言）。一句一个意思，不讲内部机制。 */
public final class AssignmentTexts {
    private AssignmentTexts() {}

    public static final String NO_BALANCE = "NO_BALANCE";
    public static final String NOT_SIGNED_IN = "NOT_SIGNED_IN";
    public static final String CAP = "CAP";
    /** 本月花费算不出（币种折算不了、模型不在价目表），上限闸按算不出暂停（dev-board#2509 复审 4）。 */
    public static final String COST_UNKNOWN = "COST_UNKNOWN";
    public static final String NO_ACCESS = "NO_ACCESS";
    public static final String USER = "USER";
    public static final String INTERRUPTED = "INTERRUPTED";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String MODEL_ERROR = "MODEL_ERROR";
    public static final String NEEDS_INPUT = "NEEDS_INPUT";
    public static final String EMPTY = "EMPTY";
    public static final String SAVE_FAILED = "SAVE_FAILED";
    public static final String START_FAILED = "START_FAILED";
    /** 交办记下的模型已不在可选范围（dev-board#2509 走查）：暂停，恢复时改用当前默认模型。 */
    public static final String MODEL_GONE = "MODEL_GONE";
    /** 失败代码（不是暂停原因）：到了上限，其中有暂记的、还没确认费用的运行。暂停原因仍是 CAP。 */
    public static final String CAP_UNCONFIRMED = "CAP_UNCONFIRMED";
    /** 失败代码：一份文件读不到，引擎放弃了（拍摄走查）。失败记录里存的是文件名。不调模型、不计费。 */
    public static final String UNREADABLE = "UNREADABLE";
    /**
     * 暂停原因与失败代码：引擎处理这条交办时连续出错（复审 15 F15-2），已暂停。不调模型、不计费；
     * 给律师的话不带技术细节（细节在日志里）。
     */
    public static final String ERROR = "ERROR";
    /** 失败代码：本月上限在这次运行中途到了，运行已停（第二级花费闸）；暂停原因是 CAP。 */
    public static final String CAP_DURING_RUN = "CAP_DURING_RUN";
    /** 失败代码：这次运行用的轮数到了上限（{@code AgentOrchestrator.ASSIGNMENT_MAX_ROUNDS}），已停。不暂停。 */
    public static final String TOO_MANY_STEPS = "TOO_MANY_STEPS";
    /**
     * 暂停原因与失败代码（复审 17 跟进 G1/G2）：本月剩下的不够再跑一次——开跑前剩余不到单次下限（不开跑、不调模型），
     * 或运行中途第二级花费闸停下。不因「月花费回到上限以下」自动恢复：只有调高上限、律师亲手恢复或进入新的月份才解除。
     */
    public static final String CAP_LOW = "CAP_LOW";
    /** 失败代码（复审 18 R18-1）：读完文件后写稿那一轮没写出草稿（出错没完成，或完成了却没有正文）。不存文件、不暂停。 */
    public static final String DRAFT_NOT_WRITTEN = "DRAFT_NOT_WRITTEN";
    /** Slice 2 失败代码：修订建议生成失败或原文匹配校验未通过，未生成待审修订、未改原文件。 */
    public static final String REVISION_PROPOSAL_FAILED = "REVISION_PROPOSAL_FAILED";
    /** Slice 2 失败代码：目标文件不是 Word 文档（.docx / .doc），不支持生成待审修订建议。 */
    public static final String REVISION_UNSUPPORTED_FILE = "REVISION_UNSUPPORTED_FILE";
    /** 没读完的原因（回报 REST 字段 stoppedReadingReason）：单次花费上限。 */
    public static final String STOPPED_SPEND = "SPEND";
    /** 没读完的原因：步数（轮数兜底）到了上限。 */
    public static final String STOPPED_ROUNDS = "ROUNDS";
    /** 没读完的原因：逐份核查到了单次花费上限，有文件没核查。 */
    public static final String STOPPED_REVIEW = "REVIEW";

    private static final String[] DAYS_ZH = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};
    private static final String[] DAYS_EN = {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};
    private static final DateTimeFormatter EN_DATE = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH);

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

    /** 修订建议运行没有 entry 块时的「做了什么」。 */
    public static String didRevisionFallback(int editCount) {
        if (editCount <= 0) {
            return LangText.of("已按交办审阅文档，未发现需要修改的条款，原文件未改动。",
                    "Reviewed the document as instructed. No revisions were needed and the original file was not changed.");
        }
        return LangText.of("已生成 " + editCount + " 处待审修订建议，经你接受前原文件未改动。",
                editCount == 1
                        ? "Proposed 1 tracked-change revision. The original file is untouched until you accept."
                        : "Proposed " + editCount + " tracked-change revisions. The original file is untouched until you accept.");
    }

    /** 本地人类可读日期（不用 ISO yyyy-MM-dd）：2027 年 1 月 15 日 / Jan 15, 2027。 */
    public static String humanDate(LocalDate date) {
        if (date == null) return "";
        return LangText.of(
                date.getYear() + " 年 " + date.getMonthValue() + " 月 " + date.getDayOfMonth() + " 日",
                date.format(EN_DATE));
    }

    /** 什么时候运行：「新文件进入本项目时」「每天 09:00」「每周三 09:00」。 */
    public static String when(String triggerType, String frequency, Integer dayOfWeek, String timeOfDay) {
        return when(triggerType, frequency, dayOfWeek, timeOfDay, null, null, null);
    }

    /** 什么时候运行（支持 DATE_APPROACHING）：「2027 年 1 月 15 日举证期限前 3 天」「2027 年 1 月 15 日前 3 天」。 */
    public static String when(String triggerType, String frequency, Integer dayOfWeek, String timeOfDay,
                              LocalDate targetDate, Integer leadDays, String targetLabel) {
        if (AssistantAssignment.NEW_FILE.equals(triggerType)) {
            return LangText.of("新文件进入本项目时", "When a new file enters this project");
        }
        if (AssistantAssignment.DATE_APPROACHING.equals(triggerType)) {
            String dateStr = humanDate(targetDate);
            String label = targetLabel == null ? "" : targetLabel.strip();
            int days = leadDays == null ? 0 : Math.max(0, leadDays);
            if (days == 0) {
                String zh = label.isEmpty() ? dateStr + "当天" : dateStr + label + "当天";
                String en = label.isEmpty() ? "On " + dateStr : "On " + dateStr + " (" + label + ")";
                return LangText.of(zh, en);
            }
            String zh = label.isEmpty() ? dateStr + "前 " + days + " 天" : dateStr + label + "前 " + days + " 天";
            String enDays = days == 1 ? "1 day before " : days + " days before ";
            String en = label.isEmpty() ? enDays + dateStr : enDays + dateStr + " (" + label + ")";
            return LangText.of(zh, en);
        }
        if (AssistantAssignment.WEEKLY.equals(frequency) && dayOfWeek != null && dayOfWeek >= 1 && dayOfWeek <= 7) {
            return LangText.of("每" + DAYS_ZH[dayOfWeek - 1] + " " + timeOfDay,
                    "Every " + DAYS_EN[dayOfWeek - 1] + " at " + timeOfDay);
        }
        return LangText.of("每天 " + timeOfDay, "Every day at " + timeOfDay);
    }

    public static String when(AssistantAssignment a) {
        return when(a.getTriggerType(), a.getFrequency(), a.getDayOfWeek(), a.getTimeOfDay(),
                a.getTargetDate(), a.getLeadDays(), a.getTargetLabel());
    }

    /** 一次进来的新文件超过每次上限时，回报里补的那句（dev-board#2509 P1-2）：多出来的排在下一次运行。 */
    public static String waitingNote(int count) {
        return LangText.of("另有 " + count + " 份新文件排在下一次运行。",
                count + " more new files are queued for the next run.");
    }

    /** 成功的回报里补的那句：这一批里有几份文件读不到（各有一条「没能读取」的回报）。 */
    public static String unreadableNote(int count) {
        return LangText.of("另有 " + count + " 份文件没能读取，没有处理，各有一条单独的回报。",
                count == 1 ? "1 more file could not be read and was not processed; it has its own entry."
                        : count + " more files could not be read and were not processed; each has its own entry.");
    }

    /** 失败回报的那句话。MODEL_ERROR / NEEDS_INPUT 带上运行时记下的原话。 */
    public static String failure(String code, String stored) {
        String detail = stored == null ? "" : stored.strip();
        if (code == null) code = MODEL_ERROR;
        return switch (code) {
            case NO_BALANCE -> com.checkba.service.account.TopUp.text("assignmentNotRun", "账户余额已用完，这次没有运行。充值后在交办列表里恢复。",
                    "Your account balance has run out, so this did not run. Top up, then resume it from the standing instructions list.");
            case NOT_SIGNED_IN -> LangText.of("需要登录账户，这次没有运行。登录后在交办列表里恢复。",
                    "You need to sign in, so this did not run. Sign in, then resume it in Standing instructions.");
            case CAP -> LangText.of("本月上限已到，这次没有运行。下月自动恢复，也可以调高上限。",
                    "This month's limit is reached, so this did not run. It resumes next month, or you can raise the limit.");
            case CAP_UNCONFIRMED -> LangText.of("本月上限已到，其中含 " + (detail.isEmpty() ? "几" : detail)
                            + " 次未确认的运行，暂按估算计，这次没有运行。调高上限，或等费用确认后会自动恢复。",
                    "This month's limit is reached, including " + (detail.isEmpty() ? "some" : detail)
                            + " unconfirmed runs counted at an estimate, so this did not run. Raise the limit, or it resumes on its own once the costs are confirmed.");
            case COST_UNKNOWN -> LangText.of("本月已花多少暂时算不出，无法确认没超上限，这次没有运行。花费结清后会自动恢复。",
                    "This month's spending cannot be worked out yet, so it is not certain the limit is not reached. This did not run. It resumes on its own once the cost is settled.");
            case NO_ACCESS -> LangText.of("你已没有这个项目的权限，这次没有运行。",
                    "You no longer have access to this project, so this did not run.");
            case INTERRUPTED -> LangText.of("运行被中断（应用退出或重启），没有自动重跑。",
                    "This run was interrupted (the app closed or restarted). It was not rerun automatically.");
            // 「交办已暂停」由回报里单独那一行说（pausedAssignment），这里不重复
            case MODEL_GONE -> LangText.of("这件交办用的模型已不可用，这次没有完成。在交办列表里恢复后，会改用当前的默认模型。",
                    "The model this standing instruction used is no longer available, so this did not finish. "
                            + "Resume it in Standing instructions and it will use the current default model.");
            case TIMEOUT -> LangText.of("运行超过 15 分钟没有结束，已停止。",
                    "This ran for more than 15 minutes without finishing, so it was stopped.");
            case EMPTY -> LangText.of("AI 助手这次没有写出结果，没有存成文件。下次触发时照常运行。",
                    "The AI Assistant wrote no result this time, so nothing was saved. It will run as usual next time.");
            case DRAFT_NOT_WRITTEN -> LangText.of("AI 助手读了文件，但写稿那一步没有完成，结果没有存成文件。下次触发时照常运行。",
                    "The AI Assistant read the files but did not finish writing the draft, so nothing was saved. It will run as usual next time.");
            case CAP_LOW -> LangText.of("本月剩余额度不够再跑一次，已暂停。调高上限后恢复。",
                    "Too little of this month's limit is left for another run, so it is paused. Raise the limit to resume.");
            case SAVE_FAILED -> LangText.of("结果没能存成文件。", "The result could not be saved as a file.");
            case REVISION_UNSUPPORTED_FILE -> detail.isEmpty()
                    ? LangText.of("修订建议仅支持 Word 文档（.docx / .doc），本次文件未生成修订建议，原文件未改动。",
                            "Tracked-change proposals are only supported for Word documents (.docx / .doc). No proposal was created and the original file was not changed.")
                    : LangText.of("“" + detail + "”不是 Word 文档，暂不支持生成修订建议，原文件未改动。",
                            "\"" + detail + "\" is not a Word document, so no tracked-change proposal was created and the original file was not changed.");
            case REVISION_PROPOSAL_FAILED -> detail.isEmpty()
                    ? LangText.of("没能生成可精确匹配的修订建议，原文件未改动。",
                            "Could not build an exact tracked-change proposal this time. The original file was not changed.")
                    : LangText.of("没能生成修订建议（原文件未改动）：" + detail,
                            "Could not create a tracked-change proposal (original file untouched): " + detail);
            case UNREADABLE -> LangText.of("没能读取“" + detail + "”，这份文件没有处理。",
                    "Could not read \"" + detail + "\", so this file was not processed.");
            case CAP_DURING_RUN -> LangText.of("本月上限在这次运行中到了，运行已停止，结果没有存成文件。调高上限后，这次的文件会再读一次。",
                    "The monthly limit was reached during this run, so it was stopped and no result was saved. "
                            + "Raise the limit and this run's files will be read again.");
            case TOO_MANY_STEPS -> LangText.of("这次运行用的步骤太多，已停止，结果没有存成文件。下次触发时照常运行。",
                    "This run took too many steps, so it was stopped and no result was saved. It will run as usual next time.");
            case ERROR -> LangText.of("这条交办出了问题，已经暂停。可以在“交办”列表里恢复；如果再次暂停，请把这条回报反馈给我们。",
                    "Something went wrong with this standing instruction, so it has been paused. You can resume it from the list; "
                            + "if it pauses again, please send us this report.");
            case START_FAILED -> LangText.of("这次没能开始运行。下次触发时照常运行。",
                    "This could not start. It will run as usual next time.");
            case NEEDS_INPUT -> LangText.of("AI 助手需要你回答一个问题：", "The AI Assistant needs your answer: ")
                    + (detail.isEmpty() ? "" : detail);
            default -> detail.isEmpty()
                    ? LangText.of("AI 助手这次没能完成。", "The AI Assistant could not finish this time.")
                    : LangText.of("AI 助手这次没能完成：", "The AI Assistant could not finish this time: ") + detail;
        };
    }

    /**
     * 结果开头那一行：这次看了什么，由程序按读取记录写（dev-board#2509）。schedule 见 FileReadLedger.Reads；
     * names = 读到正文的文件名（已截到前几个），read = 读到的总份数（其中 partial 份只读了一部分），total = 本案文件总数（负数 = 数不出来）。
     */
    static String seen(Boolean schedule, java.util.Set<com.checkba.service.ai.FileReadLedger.DateRange> ranges, java.util.List<String> names, int read, int partial, int total) {
        java.util.List<String> zh = new java.util.ArrayList<>(), en = new java.util.ArrayList<>();
        if (Boolean.TRUE.equals(schedule)) {
            zh.add("日程和待办" + rangeZh(ranges));
            en.add("calendar and to-dos" + rangeEn(ranges));
        }
        if (read > 0) {
            String files = (total < 0 ? read : total) == 1 ? " file" : " files";
            // 名字没列全时，没列出来的里有没有只读了一部分的看不出来，另说份数
            boolean cut = read > names.size();
            zh.add((total < 0 ? read + " 份文件" : read < total ? total + " 份文件中的 " + read + " 份" : "全部 " + total + " 份文件")
                    + "（" + String.join("、", names) + (cut ? "等" + (partial > 0 ? "，其中 " + partial + " 份只读了一部分" : "") : "") + "）");
            en.add((total < 0 ? read + files : read < total ? read + " of " + total + files : "all " + total + files)
                    + " (" + String.join(", ", names) + (cut ? " and others" + (partial > 0 ? "; " + partial + " read only in part" : "") : "") + ")");
        }
        String zhLine = zh.isEmpty() ? "" : "已看：" + String.join("、", zh) + "。";
        String enLine = en.isEmpty() ? "" : "Read: " + String.join(", ", en) + ".";
        if (!Boolean.TRUE.equals(schedule)) {
            zhLine += "没有查看日程和待办" + (schedule == null ? "。" : "（读取出错）。");
            enLine += " Calendar and to-dos were not read" + (schedule == null ? "." : " (error).");
        }
        if (read == 0) {
            zhLine += total == 0 ? "本案没有文件。" : "没有读到任何文件。";
            enLine += total == 0 ? " This matter has no files." : " No files were read.";
        }
        return LangText.of(zhLine, enLine.strip());
    }

    /** 只查了一段日期时写明是哪段；有一次没限日期就等于全看了，不写；几次范围不同只说有多个。 */
    private static String rangeZh(java.util.Set<com.checkba.service.ai.FileReadLedger.DateRange> ranges) {
        if (everything(ranges)) return "";
        if (ranges.size() > 1) return "（多个日期范围）";
        var r = ranges.iterator().next();
        return r.to() == null ? "（" + r.from() + " 起）" : r.from() == null ? "（至 " + r.to() + "）" : "（" + r.from() + " 至 " + r.to() + "）";
    }

    private static String rangeEn(java.util.Set<com.checkba.service.ai.FileReadLedger.DateRange> ranges) {
        if (everything(ranges)) return "";
        if (ranges.size() > 1) return " (several date ranges)";
        var r = ranges.iterator().next();
        return r.to() == null ? " (from " + r.from() + ")" : r.from() == null ? " (up to " + r.to() + ")" : " (" + r.from() + " to " + r.to() + ")";
    }

    private static boolean everything(java.util.Set<com.checkba.service.ai.FileReadLedger.DateRange> ranges) {
        return ranges.isEmpty() || ranges.stream().anyMatch(r -> r.from() == null && r.to() == null);
    }

    /** 运行一律不读「AI 助手文件」文件夹；里面有文件时写明。文件夹名用界面上的显示名。 */
    static String assistantFolderNotRead() {
        return LangText.of("没有看“AI 助手文件”文件夹。", "The “AI Assistant Files” folder was not read.");
    }

    /** 没有读取记录（应用重启过）时的那一行。 */
    static String seenUnknown() {
        return LangText.of("这次没有留下读取记录，无法确认看了哪些内容，包括日程和待办。",
                "No record was kept of what this run read, so it is not certain what was checked, including the calendar and to-dos.");
    }

    /** 正文里说到发出、送达、提交、付款或期限起算的说法；写死的短表，宁可多加一句，英文按小写比。 */
    private static final java.util.List<String> DONE_PHRASES = java.util.List.of(
            "发出", "寄出", "送达", "签收", "已提交", "已立案", "已支付", "已付款", "已付清", "已于", "宽限期内", "起算",
            "was sent", "were sent", "has been sent", "have been sent", "was served", "has been served",
            "was filed", "has been filed", "was paid", "has been paid", "was delivered", "has been delivered",
            " sent on", " sent by", " served on", " delivered on", " filed on", " paid on", "signed for", "is running", "has started")
            .stream().flatMap(p -> java.util.stream.Stream.of(p, ZhHantConverter.toTraditional(p))).distinct().toList();   // 繁体正文认同一批词

    private static final String RECEIPT_ZH = "文中写到已发出、送达、提交或付款，或据此计算期限的，请先以回执或原件为准。";
    /** 直接写出：ZhHantConverter 会把「为准」转成「為准」。 */
    private static final String RECEIPT_TW = "文中寫到已發出、送達、提交或付款，或據此計算期限的，請先以回執或原件為準。";
    private static final String RECEIPT_EN =
            "Where this says something was sent, served, filed or paid, or counts a deadline from it, please check the receipt or original first.";

    /**
     * 正文说到已经发出、送达、提交或付款时接在文末的那一句；没说到、或文末已经是这一句（哪种语言都算）时为空串。
     * 不判断有没有凭证。用哪种语言看正文本身，不看界面语言。
     */
    static String receiptReminder(String body) {
        if (body == null) return "";
        String text = body.stripTrailing(), lower = text.toLowerCase(Locale.ROOT);
        if (text.endsWith(RECEIPT_ZH) || text.endsWith(RECEIPT_TW) || text.endsWith(RECEIPT_EN)
                || DONE_PHRASES.stream().noneMatch(lower::contains)) return "";
        return inTextLanguage(text, RECEIPT_ZH, RECEIPT_TW, RECEIPT_EN);
    }

    private static String inTextLanguage(String text, String inZh, String inTw, String inEn) {
        // 有假名或谚文的是日文、韩文，汉字再多也用英文
        if (text.chars().anyMatch(c -> c >= 0x3040 && c <= 0x30FF || c >= 0xAC00 && c <= 0xD7AF)) return inEn;
        // 汉字与拉丁字母比多少：英文正文里夹几个中文文件名仍算英文，很短的中文正文也算中文
        long zh = text.chars().filter(c -> c >= 0x4E00 && c <= 0x9FFF).count();
        long latin = text.chars().filter(c -> c < 128 && Character.isLetter(c)).count();
        if (zh * 4 <= latin) return inEn;
        // 繁体字多于简体字的正文用繁体
        long tw = text.chars().mapToObj(c -> String.valueOf((char) c)).filter(ZhHantConverter::looksTraditional).count();
        long cn = text.chars().mapToObj(c -> String.valueOf((char) c)).filter(s -> !ZhHantConverter.toTraditional(s).equals(s)).count();
        return tw > cn ? inTw : inZh;
    }

    /**
     * 结果里有文件里找不到的违约金、利息金额时给律师的那一句（dev-board#2810），句末点出最多三个金额。用哪种语言看 text。
     * 只进回报与对话，**绝不写进草稿文件或修订建议的改动**：那些律师可能直接发出去。
     */
    public static String lateChargeNotice(String text, java.util.List<String> named) {
        boolean more = named.size() > 3;
        java.util.List<String> shown = more ? named.subList(0, 3) : named;
        String zh = "（指：" + String.join("、", shown) + (more ? "等）" : "）");
        return inTextLanguage(text, "文中有的违约金或利息金额，在能读到的文件里没有找到，可能是 AI 算的，请核对后再用。" + zh,
                "文中有的違約金或利息金額，在能讀到的文件裡沒有找到，可能是 AI 算的，請核對後再用。" + zh,
                "Some penalty or interest amounts were not found in the files that could be read and may have been calculated by AI. Please check them before use."
                        + " (Amounts: " + String.join("; ", shown) + (more ? "; and others.)" : ".)"));
    }

    /** 同上，但文件没有查完或查的时候出了错（inMatter），或对话不在项目里：那时不能说「能读到的文件里没有找到」。 */
    public static String uncheckedLateChargeNotice(String text, java.util.List<String> named, boolean inMatter) {
        boolean more = named.size() > 3;
        java.util.List<String> shown = more ? named.subList(0, 3) : named;
        String zh = "（指：" + String.join("、", shown) + (more ? "等）" : "）");
        return inTextLanguage(text, "文中有的违约金或利息金额，没有在这次读到的内容里找到，可能是 AI 自己算的" + (inMatter ? "；项目里还有文件没有查完，请核对后再用。" : "，请核对后再用。") + zh,
                "文中有的違約金或利息金額，沒有在這次讀到的內容裡找到，可能是 AI 自己算的" + (inMatter ? "；專案裡還有文件沒有查完，請核對後再用。" : "，請核對後再用。") + zh,
                "Some penalty or interest amounts were not found in what was read this time and may have been calculated by AI."
                        + (inMatter ? " Some files in the project have not been checked yet. Please check the amounts before use." : " Please check them before use.")
                        + " (Amounts: " + String.join("; ", shown) + (more ? "; and others.)" : ".)"));
    }

    /**
     * 结果里有找不到出处的法条、利率时给律师的那一句（dev-board#2969），点出最多五处、总长有限（回报那一列只有 1000 字）。
     * inFiles：只出现在这一轮写入的文件里的。用哪种语言看 text；只进回报与对话，**绝不写进草稿文件或修订建议的改动**。
     */
    public static String legalSourceNotice(String text, java.util.List<String> named, java.util.List<String> inFiles) {
        String language = text == null || text.isBlank() ? String.join("", named) + String.join("", inFiles) : text;
        java.util.List<String> all = new java.util.ArrayList<>(named);
        inFiles.stream().filter(x -> !named.contains(x)).forEach(x -> all.add(x + inTextLanguage(language, "（写入的文件里）", "（寫入的文件裡）", " (in the written file)")));
        int shown = 0, length = 0;
        while (shown < all.size() && shown < 5 && (shown == 0 || length + all.get(shown).length() <= 240)) length += all.get(shown++).length();
        boolean more = shown < all.size();
        java.util.List<String> some = all.subList(0, shown);
        String zh = "（" + String.join("、", some) + (more ? "等）" : "）");
        return inTextLanguage(language, "未核实：下列法条或利率在能读到的文件和法律数据库结果里没有找到出处，引用前请核对。" + zh,
                "未核實：下列法條或利率在能讀到的文件和法律資料庫結果裡沒有找到出處，引用前請核對。" + zh,
                "Not verified: no source was found in the files that could be read or in legal database results for these provisions or rates. Please check them before use. ("
                        + String.join("; ", some) + (more ? "; and others)" : ")"));
    }

    /**
     * 法条出处没能核对完（案件文件没查完、出处记录满了或丢了、核对出错）时，代替上面那一句。不点条号：查到过的也可能没记下来，
     * 不能说成没核实。同样只进回报与对话，**绝不写进草稿文件或修订建议的改动**。
     */
    public static String legalCheckUnfinishedNotice(String text) {
        return inTextLanguage(text == null ? "" : text, "这次没能核对完法条出处，引用前请自行核实。",
                "這次沒能核對完法條出處，引用前請自行核實。",
                "The sources of the cited legal provisions could not be fully checked this time. Please verify them yourself before relying on them.");
    }

    /**
     * 这一轮按条号查过、到最后也没查成的条文（名字、条号），回答给了法律结论又没提到它时写在回答下方，最多五条（dev-board#3050）。
     * 只进对话，**绝不写进草稿文件或修订建议的改动**。
     */
    public static String neverRetrievedNotice(String text, java.util.List<java.util.Map.Entry<String, String>> articles) {
        java.util.List<String> zh = new java.util.ArrayList<>(), en = new java.util.ArrayList<>();
        for (var a : articles.subList(0, Math.min(5, articles.size()))) {
            String[] no = a.getValue().split("\\.", 2);
            boolean han = a.getKey().codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN);
            String law = han ? "《" + a.getKey() + "》" : a.getKey();
            zh.add((han ? law : law + " ") + "第" + no[0] + "条" + (no.length > 1 ? "之" + com.checkba.service.legal.cn.ChineseNumerals.toChinese(Integer.parseInt(no[1])) : ""));
            en.add("Article " + String.join("-", no) + " of " + (han ? "" : "the ") + law);
        }
        boolean more = articles.size() > 5;
        String named = String.join("、", zh) + (more ? "等" : "") + "。";
        return inTextLanguage(text, "这次没能查成下列法条，请自行核实后再引用：" + named,
                "這次沒能查成下列法條，請自行核實後再引用：" + ZhHantConverter.toTraditional(named),
                "These provisions could not be looked up this time. Please verify them yourself before relying on them: " + String.join("; ", en) + (more ? "; and others." : "."));
    }

    /** 上面几句和条文对不上那一句的开头（简、繁、英）。 */
    private static final java.util.regex.Pattern LEGAL_NOTICE = java.util.regex.Pattern.compile(
            "(?m)^(?:未核实：下列法条或利率|未核實：下列法條或利率|Not verified: no source was found|这次没能核对完法条出处|這次沒能核對完法條出處"
                    + "|The sources of the cited legal provisions|这次没能查成下列法条|這次沒能查成下列法條|These provisions could not be looked up this time|请核对条文内容：|請核對條文內容：|Please check the statute text:)");

    /** 回答下方那几行提醒里说法条的部分；金额的总在最前（AgentOrchestrator.sourceNotice），不带。没有就是空串。 */
    public static String legalPart(String note) {
        java.util.regex.Matcher m = LEGAL_NOTICE.matcher(note == null ? "" : note);
        return m.find() ? note.substring(m.start()).strip() : "";
    }

    /**
     * 本轮查到的条文原文与 AI 回答里的直接引用原话或数字/期限不一致时，给律师的提示（dev-board#3072）。
     * 用律师看得懂的话点明哪一条、哪里不一样；只进对话/回报，不改模型原文、不进草稿，也不写成「已核对」。
     */
    public static String lawContentMismatchNotice(String text, java.util.List<String> details) {
        if (details == null || details.isEmpty()) return "";
        String language = text == null || text.isBlank() ? String.join("", details) : text;
        int shown = 0, length = 0;
        while (shown < details.size() && shown < 5 && (shown == 0 || length + details.get(shown).length() <= 320)) {
            length += details.get(shown++).length();
        }
        boolean more = shown < details.size();
        java.util.List<String> some = details.subList(0, shown);
        String zh = "（" + String.join("；", some) + (more ? "等）" : "）");
        return inTextLanguage(language,
                "请核对条文内容：回答中以下内容与本轮查到的条文对不上，引用前请打开原文核对。" + zh,
                "請核對條文內容：回答中以下內容與本輪查到的條文對不上，引用前請打開原文核對。" + zh,
                "Please check the statute text: the following details in the answer do not match the provisions retrieved in this run; open the official text and check it before citing. ("
                        + String.join("; ", some) + (more ? "; and others)" : ")"));
    }

    /** 判断文本语言（供条文内容比对构造单条差异说明使用）。 */
    public static boolean isEnglishText(String text) {
        if (text == null || text.isBlank()) return LangText.isEnglish();
        return "en".equals(inTextLanguage(text, "zh", "tw", "en"));
    }

    /** 判断中文文本是否偏繁体（供条文内容比对构造单条差异说明使用）。 */
    public static boolean isTraditionalChineseText(String text) {
        if (text == null || text.isBlank()) return false;
        return "tw".equals(inTextLanguage(text, "zh", "tw", "en"));
    }

    /** 「未能读取：丁，本稿未包含其内容。」 */
    public static String couldNotRead(java.util.List<String> names, int total) {
        return LangText.of("未能读取：" + String.join("、", names) + moreZh(names.size(), total) + "，本稿未包含其内容。",
                "Could not read: " + String.join(", ", names) + moreEn(names.size(), total)
                        + (total == 1 ? "; this draft does not include it." : "; this draft does not include them."));
    }

    /** 回报里的一行：这次运行到了单次花费上限，没读完（第一级花费闸）。 */
    public static String stoppedReadingNote() {
        return LangText.of("这次运行到了单次花费上限，没有读完全部文件。",
                "This run reached its spending limit and did not read every file.");
    }

    /** 第一级花费闸拒绝读取时回给模型的话（这次运行的语言）。 */
    public static String readingClosed() {
        return LangText.of("本次运行已到单次花费上限，不能再读文件。你没有读完全部文件，不要说已经读完；请用已读到的内容完成。",
                "This run has reached its spending limit and cannot read more files. You have not read every file, so do not say you have; please finish with what you have already read.");
    }

    /** 写稿那一轮回来的不是正文时，重发前给模型的话（走查 guard3）：读取已结束，没有工具可用，现在就写。 */
    public static String writeDraftNow() {
        return LangText.of("读取已经结束，这一轮没有任何工具可用，也不要写工具调用。请现在就用已读到的内容写出文件正文；没读完的文件不要说已读。",
                "Reading is over. No tools are available in this round, so do not write any tool call. Write the document now from what you have read, and do not claim to have read the files you did not read.");
    }

    /** 只读了一部分的文件名：「乙（部分）」/ "B (part)"（复审 16 R16-3）。 */
    public static String partialName(String name) {
        return LangText.of(name + "（部分）", name + " (part)");
    }

    private static String moreZh(int shown, int total) {
        return total > shown ? "等 " + total + " 份" : "";
    }

    private static String moreEn(int shown, int total) {
        return total > shown ? " and " + (total - shown) + " more" : "";
    }

    /**
     * 失败回报的标题（dev-board#2509 G）：说什么没成，不用交办的名字（那样读起来像做完了）；交办名字仍在「来自」那一行。
     * 消息中心列表行、回报详情的标题和那条提示都用它。detail：UNREADABLE 时是文件名。
     */
    public static String failureHeading(String code, String detail) {
        String c = code == null ? "" : code;
        String d = detail == null ? "" : detail.replaceAll("[\\r\\n]+", " ").strip();
        return switch (c) {
            case UNREADABLE -> d.isEmpty() ? LangText.of("没能读取文件", "Could not read a file")
                    : LangText.of("没能读取：" + d, "Could not read: " + d);
            case INTERRUPTED -> LangText.of("运行被中断", "Run interrupted");
            case NO_BALANCE -> LangText.of("账户余额已用完", "Account balance has run out");
            case CAP, CAP_DURING_RUN -> LangText.of("本月上限已到", "Monthly limit reached");
            case TOO_MANY_STEPS -> LangText.of("步骤太多，已停止", "Too many steps; stopped");
            case EMPTY -> LangText.of("这次没有写出结果", "No result was written this time");
            case DRAFT_NOT_WRITTEN -> LangText.of("草稿没有写成", "The draft was not written");
            case CAP_LOW -> LangText.of("本月剩余额度不够再跑一次", "Too little left this month for a run");
            case CAP_UNCONFIRMED -> LangText.of("按估算已到本月上限", "Monthly limit reached on estimates");
            case MODEL_GONE -> LangText.of("所用模型已不可用", "The model is no longer available");
            case NOT_SIGNED_IN -> LangText.of("需要登录", "Sign-in needed");
            case NO_ACCESS -> LangText.of("没有这个项目的权限", "No access to this matter");
            case COST_UNKNOWN -> LangText.of("本月花费暂时算不出", "This month's spending is not known yet");
            case TIMEOUT -> LangText.of("运行超时，已停止", "Timed out and stopped");
            case SAVE_FAILED -> LangText.of("结果没能存成文件", "The result could not be saved");
            case REVISION_UNSUPPORTED_FILE -> LangText.of("文件格式不支持修订建议", "File format does not support revision proposals");
            case REVISION_PROPOSAL_FAILED -> LangText.of("没能生成修订建议", "Could not create revision proposal");
            case START_FAILED -> LangText.of("这次没能开始", "This could not start");
            case NEEDS_INPUT -> LangText.of("AI 助手需要你回答一个问题", "The AI Assistant needs your answer");
            case ERROR -> LangText.of("这条交办出了问题，已暂停", "Something went wrong; paused");
            default -> LangText.of("这次没有完成", "This did not finish");
        };
    }

    /** 这次失败是否让交办暂停了：拼在失败那句话后面。 */
    public static String pausedNote() {
        return LangText.of("交办已暂停。", "The standing instruction is paused.");
    }

    static String replacedModel(String model) {
        return LangText.of("这次改用了 " + model + "：你还没有同意使用可能离开中国内地的模型。",
                "This run used " + model + " instead: you have not agreed to models that may leave mainland China.");
    }
}
