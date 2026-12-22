// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.account.AccountService;
import com.checkba.service.assignment.AssignmentPrompt;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 落库的对话内容在手机上显示成什么（dev-board#2588）：只留写给人看的正文，工具过程、思考、标题、计划正文、
 * 交办回报块与协议标签都不出现；模型的提问单独取出来。
 */
public final class MobileChatText {
    private MobileChatText() {}

    private static final Pattern BLOCKS = Pattern.compile("(?is)<(title|step|artifact|root_bubble|tool|bubble_type)\\b[^>]*>.*?</\\1>");
    /** 写到一半就断了的过程块：没有收尾标签，从开头到末尾都不是正文。 */
    private static final Pattern OPEN_BLOCK = Pattern.compile(
            "(?is)<(process|tool_output|tool_code|thinking|reasoning|think)\\b[^>]*>.*\\z");
    private static final Pattern REPORT = Pattern.compile("(?is)<(entry|revisions)-([0-9a-f]{8}-[0-9a-f]{12})>.*?(?:</\\1-\\2>|\\z)");
    private static final Pattern LOOSE_TAG = Pattern.compile("(?i)</?(?:(?:entry|body|revisions)-[0-9a-f]{8}-[0-9a-f]{12}|"
            + String.join("|", AgentTagProtocol.TAGS) + "|reasoning|think)(?:\\s[^>]*)?>");
    private static final Pattern ESCAPED_TAG = Pattern.compile(
            "&lt;(/?(?:" + String.join("|", AgentTagProtocol.TAGS) + ")(?:\\s+[^>]*)?>)");
    private static final Pattern QUESTION = Pattern.compile("(?is)<question\\b([^>]*)>(.*?)(?:</question>|\\z)");
    private static final Pattern QUESTION_START = Pattern.compile("(?i)<question\\b");
    private static final Pattern OPTION = Pattern.compile("(?is)<option\\b([^>]*)>(.*?)</option>");
    private static final Pattern ATTRIBUTE = Pattern.compile("(\\w+)=\"([^\"]*)\"");
    private static final Pattern ANSWERED = Pattern.compile("(?m)^-\\s*(.+?)\\s*$");

    /** 一句指着电脑界面位置的系统说明：落库的各种写法（写入处的同一份常量），与手机上换成的话（中、英）。 */
    private record DesktopNotice(List<String> forms, String zh, String en) {
        static DesktopNotice of(String[] stored, String zh, String en) {
            return new DesktopNotice(AgentOrchestrator.everyLocaleForm(stored[0], stored[1]).stream().map(String::strip).toList(), zh, en);
        }
    }

    private static final DesktopNotice SIGNED_OUT = new DesktopNotice(
            Stream.of(PlatformAiChannel.NOT_CONNECTED_MESSAGE, AccountService.NOT_CONNECTED_MESSAGE).flatMap(m -> m.values().stream()).toList(),
            "电脑上的账户已退出登录。", "The account on your computer is signed out.");
    private static final List<DesktopNotice> DESKTOP_NOTICES = List.of(SIGNED_OUT,
            DesktopNotice.of(new String[]{AgentRunRecoveryService.INTERRUPT_NOTICE_ZH, AgentRunRecoveryService.INTERRUPT_NOTICE_EN},
                    "这次回答被打断了，请在电脑上继续，或重新问一遍。", "This answer was interrupted. Continue on your computer, or ask again."),
            DesktopNotice.of(AgentOrchestrator.PAUSED_BY_USER,
                    "已在电脑上暂停。发一句「继续」可以接着做。", "Paused on your computer. Send “continue” to pick it up again."),
            DesktopNotice.of(AgentOrchestrator.PAUSED_NO_PROGRESS,
                    "试了几次都没有进展，先停下了。请补充信息，或换个说法再问。", "Several tries made no progress, so this stopped. Add details, or ask another way."),
            DesktopNotice.of(AgentOrchestrator.PAUSED_STEP_TOO_LONG,
                    "这一步内容太长，没有做完，先停下了。发一句「继续」可以接着做。", "This step was too long to finish, so it stopped. Send “continue” to pick it up again."),
            DesktopNotice.of(AgentOrchestrator.PAUSED_ANSWER_TOO_LONG,
                    "回答太长，先写到这里。发一句「继续」可以接着写。", "The answer is long and stops here for now. Send “continue” for the rest."),
            new DesktopNotice(AiFailureNotices.everyForm("internalError"),
                    "这次回答被电脑上的内部错误打断了，已完成的部分都保存了。请再发一次消息。",
                    "An internal error on your computer interrupted this answer. The work already done is saved. Please send your message again."),
            new DesktopNotice(AiFailureNotices.everyForm("modelUnavailable"),
                    "电脑上选的模型暂时不可用。请稍后重试，或在电脑上换一个模型。",
                    "The model selected on your computer is unavailable right now. Try again later, or pick another model there."));

    /** 单独给手机的一句提示（失败原因、拒绝理由）：指着电脑界面位置的换成与位置无关的说法，其余原样。 */
    public static String notice(String message) {
        if (message == null) return null;
        String m = message.strip();
        for (DesktopNotice n : DESKTOP_NOTICES) if (n.forms().contains(m)) return LangText.of(n.zh(), n.en());
        return message;
    }

    /** 这句提示说的是电脑上没登录账户。 */
    public static boolean signedOut(String message) {
        return message != null && SIGNED_OUT.forms().contains(message.strip());
    }

    /**
     * 一次提问。id 为空 = 模型直接写的 {@code <question>}（没有编号，答案就是选项原文）；
     * confirm = 确认闸的卡（只能点选项，第一个是执行、第二个是取消）；confirmKind 同 {@link AskUserQuestion#confirmKind()}。
     */
    public record Question(String id, String text, List<String> options, boolean multiSelect, boolean confirm, String confirmKind) {

        /** 点一个选项就能答的，手机上出问题卡；多选、没有选项的写进消息里，律师直接打字回答。 */
        public boolean choosable() {
            return !options.isEmpty() && !multiSelect;
        }

        /** 点了某个选项之后发给模型的消息，与桌面问题卡（{@code askUserAnswer.mjs}）同一个格式。 */
        public String answer(String option) {
            if (id.isEmpty()) return option;
            return "<" + AskUserQuestion.ANSWER_TAG + " id=\"" + id.replaceAll("[^A-Za-z0-9_-]", "") + "\">\nQuestion: " + line(text)
                    + "\nSelected:\n- " + line(option) + "\n</" + AskUserQuestion.ANSWER_TAG + ">";
        }

        private static String line(String s) {
            return s.replace('<', '＜').replace('>', '＞').replaceAll("\\s*\\n\\s*", " ").strip();
        }
    }

    /**
     * 这条回答里的提问；没有为 null。有几个时取最后一个，与桌面（{@code useAgentStream.js}）相同：编排器的确认卡总在末尾，
     * 从最后一个开头标签读起，前面没写完的标签也盖不住它。
     * 标签是模型也写得出来的文字：{@code confirm} / {@code confirmKind} 只说长得像，是不是真的确认卡要问
     * {@link AgentInboxService#awaitingTool}。
     */
    public static Question question(String stored) {
        String s = withoutBlocks(stored);
        int last = -1;
        for (Matcher start = QUESTION_START.matcher(s); start.find(); ) last = start.start();
        Matcher m = QUESTION.matcher(s);
        if (last < 0 || !m.find(last)) return null;
        String attributes = m.group(1);
        String body = m.group(2);
        List<String> options = new ArrayList<>();
        StringBuilder text = new StringBuilder(body.replaceAll("(?is)<option\\b.*\\z", "").strip());
        boolean confirm = "false".equals(attribute(attributes, "other"));
        Matcher o = OPTION.matcher(body);
        while (o.find()) {
            String label = unescape(o.group(2)).strip();
            if (label.isEmpty()) continue;
            options.add(label);
            String description = attribute(o.group(1), "description");
            if (!confirm && !description.isEmpty()) {
                text.append("\n- ").append(label).append(LangText.of("：", ": ")).append(description);
            }
        }
        return new Question(attribute(attributes, "id"), unescape(text.toString()).strip(), options,
                "true".equals(attribute(attributes, "multi")), confirm, attribute(attributes, "confirm"));
    }

    /**
     * 助手的一条消息。questionOnCard：里面的提问正以问题卡显示，正文里不再重复。
     * 停在只能在电脑上处理的一步时，末尾是一句「请在电脑上确认」。
     */
    public static String assistant(String stored, String displayContent, boolean questionOnCard) {
        // 另有给人看的一句时用它；失败提示也记在这一列（带不可见标记），那段已经在正文末尾了
        if (displayContent != null && !displayContent.isBlank() && displayContent.charAt(0) != '\u2063') return displayContent.strip();
        // 中断标记另作字段给手机（stopped / failure），不留在正文里
        for (List<String> markers : List.of(AgentOrchestrator.CANCEL_MARKERS, AgentOrchestrator.INTERRUPTED_MARKERS)) {
            String clean = withoutTail(stored, markers);
            if (clean != null) stored = clean;
        }
        // 先从原文末尾取下来：前面若有没写完的过程块，会把后面的说明一起当成过程去掉
        String desktopNotice = null;
        for (DesktopNotice n : DESKTOP_NOTICES) {
            String body = stored == null ? "" : stored.stripTrailing();
            // 失败提示直接接在过程后面落库，不一定另起一行
            String form = n.forms().stream().filter(body::endsWith).findFirst().orElse(null);
            if (form == null) continue;
            stored = body.substring(0, body.length() - form.length());
            desktopNotice = LangText.of(n.zh(), n.en());
            break;
        }
        String s = withoutBlocks(stored).replace("\u2063", "");
        boolean onDesktop = false;
        for (String[] notice : AgentOrchestrator.COMPONENT_NOTICES) {
            for (String form : AgentOrchestrator.everyLocaleForm(notice[0], notice[1])) {
                if (!s.stripTrailing().endsWith(form.strip())) continue;
                s = s.stripTrailing();
                s = s.substring(0, s.length() - form.strip().length());
                onDesktop = true;
            }
        }
        Question q = question(stored);
        s = QUESTION.matcher(s).replaceAll("\n");
        s = unescape(LOOSE_TAG.matcher(s).replaceAll("")).strip();
        if (q != null && !questionOnCard) {
            s += "\n\n" + q.text();
            // 有说明的选项已经写在问题里了
            if (!q.choosable()) for (String option : q.options()) if (!q.text().contains("\n- " + option)) s += "\n- " + option;
        }
        if (desktopNotice != null) s += "\n\n" + desktopNotice;
        if (onDesktop) s += "\n\n" + confirmOnDesktop();
        return s.replaceAll("\\n{3,}", "\n\n").strip();
    }

    /** 律师点了停止：落库的正文末尾有取消标记（{@link #assistant} 给手机的正文里没有）。 */
    public static boolean stopped(String stored) {
        return withoutTail(stored, AgentOrchestrator.CANCEL_MARKERS) != null;
    }

    /** 写到一半出错断掉的：末尾有出错标记。 */
    public static boolean cutByError(String stored) {
        return withoutTail(stored, AgentOrchestrator.INTERRUPTED_MARKERS) != null;
    }

    /** 去掉末尾的标记；没有返回 null。落库时标记独占一段，跟在一句话后面的是回答自己写的字，不算。 */
    private static String withoutTail(String stored, List<String> markers) {
        if (stored == null) return null;
        String s = stored.stripTrailing();
        for (String marker : markers) {
            if (s.equals(marker) || s.endsWith("\n" + marker)) return s.substring(0, s.length() - marker.length()).stripTrailing();
        }
        return null;
    }

    /** 律师的一条消息；在问题卡上点的选项只显示选了什么。 */
    public static String user(String content, String displayContent) {
        if (displayContent != null && !displayContent.isBlank()) return displayContent.strip();
        if (content == null) return "";
        if (!AskUserQuestion.isAnswerMessage(content)) return content.strip();
        Matcher m = ANSWERED.matcher(content);
        List<String> selected = new ArrayList<>();
        while (m.find()) selected.add(m.group(1));
        return String.join(LangText.of("；", "; "), selected);
    }

    public static String confirmOnDesktop() {
        return LangText.of("这一步请在电脑上确认。", "Please confirm this step on your computer.");
    }

    private static String withoutBlocks(String stored) {
        String s = BLOCKS.matcher(AssignmentPrompt.visibleAnswer(stored)).replaceAll("");
        s = OPEN_BLOCK.matcher(s).replaceAll("");
        return REPORT.matcher(s).replaceAll("");
    }

    private static String unescape(String s) {
        return ESCAPED_TAG.matcher(s).replaceAll("<$1");
    }

    private static String attribute(String attributes, String name) {
        Matcher m = ATTRIBUTE.matcher(attributes);
        while (m.find()) {
            if (name.equals(m.group(1))) {
                return m.group(2).replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").strip();
            }
        }
        return "";
    }
}
