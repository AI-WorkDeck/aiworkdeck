// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.Project;
import com.checkba.service.LangText;
import com.checkba.service.assistant.AssistantPrompt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 助理对话里模型用 {@code ask_user} 让律师选案件时，有的选项标签或说明整个就是一个编号（「案件ID 5」，dev-board#2588 走查）：
 * 给律师看案件名，律师选了之后把编号告诉模型。只认整段就是编号的，不改别的文字里的一段，也不碰问题；系统自己的确认卡不走这里。
 */
final class MatterChoices {

    private static final Pattern ID_ONLY = Pattern.compile("(?:案件|案子|项目)?\\s*ID\\s*[:：#]?\\s*(\\d{1,18})"
            + "|(?:matter|case|project)\\s*(?:id)?\\s*[:：#]?\\s*(\\d{1,18})", Pattern.CASE_INSENSITIVE);
    private static final Pattern MATTER_OPTION = Pattern.compile("<option\\b[^>]*? matter=\"(\\d+)\"[^>]*>(.*?)</option>", Pattern.DOTALL);
    private static final Pattern ANSWER_ID = Pattern.compile("^\\s*<" + AskUserQuestion.ANSWER_TAG + "\\s+id=\"([^\"]+)\"");

    private MatterChoices() {
    }

    /** matters：这个助理负责、本人此刻能用的案件；真有只写编号的标签或说明时才取。 */
    static AskUserQuestion named(AskUserQuestion q, Supplier<List<Project>> matters) {
        List<AskUserQuestion.Option> options = q.options();
        if (options.stream().noneMatch(o -> idIn(o.label()) != null || idIn(o.description()) != null)) return q;
        Map<Long, String> covered = new HashMap<>();
        matters.get().forEach(p -> covered.put(p.getId(), AssistantPrompt.oneLine(p.getName(), 200)));
        covered.values().removeIf(String::isEmpty);
        List<String> names = new ArrayList<>(), labels = new ArrayList<>(), descriptions = new ArrayList<>();
        for (AskUserQuestion.Option o : options) {
            String name = covered.get(idIn(o.label())), described = covered.get(idIn(o.description()));
            names.add(name == null ? null : cut(name, AskUserQuestion.MAX_LABEL_CHARS));
            labels.add(name == null ? o.label() : names.get(names.size() - 1));
            // 说明整个就是编号：标签已经是这个案件的名字就去掉，否则换成案件名
            descriptions.add(described == null ? o.description() : described.equals(name == null ? o.label().strip() : name) ? "" : described);
        }
        // 同名的案件：名字后面接上模型给的说明；还分不开就都留原来的标签（看得见编号好过分不清）
        List<String> told = new ArrayList<>(labels);
        for (int i = 0; i < options.size(); i++) {
            String description = AssistantPrompt.oneLine(descriptions.get(i), 200);
            if (names.get(i) == null || count(labels, labels.get(i)) < 2 || description.isEmpty()) continue;
            String full = labels.get(i) + LangText.of("：", ": ") + description;
            // 太长时先截名字，说明才是分得开的那一段
            told.set(i, full.length() <= AskUserQuestion.MAX_LABEL_CHARS ? full
                    : cut(cut(labels.get(i), AskUserQuestion.MAX_LABEL_CHARS / 2) + LangText.of("：", ": ") + description, AskUserQuestion.MAX_LABEL_CHARS));
        }
        List<AskUserQuestion.Option> out = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            AskUserQuestion.Option o = options.get(i);
            String name = names.get(i);
            boolean clash = false;
            for (int j = 0; name != null && j < options.size(); j++) {
                clash |= labels.get(j).equals(name) && count(told, told.get(j)) > 1;
            }
            Long id = name != null ? idIn(o.label()) : covered.containsKey(idIn(o.description())) ? idIn(o.description()) : null;
            out.add(id == null || clash ? o : new AskUserQuestion.Option(told.get(i), descriptions.get(i), id));
        }
        return q.withOptions(List.copyOf(out));
    }

    /** 律师选了换过名字的选项：给模型的那条消息后面补一句编号；没有为空串。history：助手消息原文，旧的在前。 */
    static String note(String answer, List<String> history) {
        Matcher id = ANSWER_ID.matcher(answer == null ? "" : answer);
        if (!id.find()) return "";
        List<String> chosen = answer.lines().filter(l -> l.startsWith("- ")).map(l -> l.substring(2).strip()).toList();
        for (int i = history.size() - 1; i >= 0; i--) {
            int at = history.get(i).lastIndexOf("<question kind=\"" + AskUserQuestion.MARKUP_KIND + "\" id=\"" + id.group(1) + "\"");
            if (at < 0) continue;
            StringBuilder sb = new StringBuilder();
            Matcher option = MATTER_OPTION.matcher(history.get(i).substring(at));
            while (option.find()) {
                // 与问题卡拼回答时同一个写法（askUserAnswer.mjs、MobileChatText）
                String label = option.group(2).replace('<', '＜').replace('>', '＞').strip();
                if (chosen.contains(label)) sb.append("\n[matterId=").append(option.group(1)).append('：').append(label.replaceAll("[\\[\\]\\s]+", " ").strip()).append(']');
            }
            return sb.toString();
        }
        return "";
    }

    private static Long idIn(String text) {
        Matcher m = ID_ONLY.matcher(text == null ? "" : text.strip());
        return m.matches() ? Long.valueOf(m.group(1) != null ? m.group(1) : m.group(2)) : null;
    }

    private static String cut(String s, int max) {
        if (s.length() <= max) return s;
        int end = Character.isHighSurrogate(s.charAt(max - 2)) ? max - 2 : max - 1;
        return s.substring(0, end).strip() + "…";
    }

    private static long count(List<String> labels, String label) {
        return labels.stream().filter(label::equals).count();
    }
}
