// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.Project;
import com.checkba.service.LangText;
import com.checkba.service.assistant.AssistantPrompt;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 助理对话里模型用 {@code ask_user} 让律师选案件时，有的选项标签整个就是一个编号（「案件ID 5」，dev-board#2588 走查）：
 * 给律师看案件名，律师选了之后把编号告诉模型。只看整个标签，不改标签里的一段，也不碰问题与说明；系统自己的确认卡不走这里。
 */
final class MatterChoices {

    private static final Pattern ID_ONLY = Pattern.compile("(?:案件|案子|项目)?\\s*ID\\s*[:：#]?\\s*(\\d{1,18})"
            + "|(?:matter|case|project)\\s*(?:id)?\\s*[:：#]?\\s*(\\d{1,18})", Pattern.CASE_INSENSITIVE);
    private static final Pattern MATTER_OPTION = Pattern.compile("<option\\b[^>]*? matter=\"(\\d+)\"[^>]*>(.*?)</option>", Pattern.DOTALL);
    private static final Pattern ANSWER_ID = Pattern.compile("^\\s*<" + AskUserQuestion.ANSWER_TAG + "\\s+id=\"([^\"]+)\"");

    private MatterChoices() {
    }

    /** matters：这个助理负责、本人此刻能用的案件；真有只写编号的选项时才取。 */
    static AskUserQuestion named(AskUserQuestion q, Supplier<List<Project>> matters) {
        List<AskUserQuestion.Option> options = q.options();
        if (options.stream().noneMatch(o -> idIn(o.label()) != null)) return q;
        List<Project> covered = matters.get();
        List<String> names = new ArrayList<>();
        for (AskUserQuestion.Option o : options) {
            Long id = idIn(o.label());
            names.add(id == null ? null : covered.stream().filter(p -> id.equals(p.getId())).findFirst()
                    .map(p -> AssistantPrompt.oneLine(p.getName(), 200)).filter(n -> !n.isEmpty()).orElse(null));
        }
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            labels.add(names.get(i) != null ? names.get(i) : options.get(i).label());
        }
        // 同名的案件：名字后面接上模型给的说明；还分不开就都留原来的标签（看得见编号好过分不清）
        List<String> told = new ArrayList<>(labels);
        for (int i = 0; i < options.size(); i++) {
            String description = AssistantPrompt.oneLine(options.get(i).description(), 200);
            if (names.get(i) != null && count(labels, labels.get(i)) > 1 && !description.isBlank()) {
                told.set(i, labels.get(i) + LangText.of("：", ": ") + description);
            }
        }
        List<AskUserQuestion.Option> out = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) {
            AskUserQuestion.Option o = options.get(i);
            String name = names.get(i);
            boolean clash = false;
            for (int j = 0; name != null && j < options.size(); j++) {
                clash |= labels.get(j).equals(name) && count(told, told.get(j)) > 1;
            }
            out.add(name == null || clash ? o : new AskUserQuestion.Option(told.get(i), o.description(), idIn(o.label())));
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
                // 换过名字的标签都是一行、没有尖括号（oneLine），问题卡原样放进回答
                if (chosen.contains(option.group(2))) sb.append("\n[").append(option.group(2)).append(": matterId=").append(option.group(1)).append(']');
            }
            return sb.toString();
        }
        return "";
    }

    private static Long idIn(String label) {
        Matcher m = ID_ONLY.matcher(label.strip());
        return m.matches() ? Long.valueOf(m.group(1) != null ? m.group(1) : m.group(2)) : null;
    }

    private static long count(List<String> labels, String label) {
        return labels.stream().filter(label::equals).count();
    }
}
