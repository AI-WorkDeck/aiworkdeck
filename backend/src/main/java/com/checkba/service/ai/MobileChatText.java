// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.assignment.AssignmentPrompt;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
        if (onDesktop) s += "\n\n" + confirmOnDesktop();
        return s.replaceAll("\\n{3,}", "\n\n").strip();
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
