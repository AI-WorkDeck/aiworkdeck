// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 只标注的合同审查结束时给律师的那段话，由程序按<b>文档里真有的批注</b>写（dev-board#2826）。
 *
 * <p>核对会删掉一部分批注，也有挂不上去的。让模型自己汇报，它照着写批注时的印象说，删掉的也会报成写了；
 * 在回执里提醒它「不要再提」不够可靠。
 */
final class ReviewClosing {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 点名的条数；其余的说一句见文档。 */
    private static final int LISTED = 8;
    /** 比对时只看开头这么多字：编辑器存回来的批注，换行和空白会变。 */
    private static final int COMPARED = 60;
    private static final Pattern TITLE = Pattern.compile("^\\s*【([^】]{1,60})】\\s*(.*)$", Pattern.DOTALL);
    private static final Pattern CLAUSE = Pattern.compile(
            "^\\s*(第\\s*[一二三四五六七八九十百零〇\\d]+\\s*条|附件\\s*[一二三四五六七八九十\\d]*|(?i:schedule|annex|appendix|exhibit|clause|section|article)\\s+[\\dA-Z][\\d.]*|\\d{1,2}(?:\\.\\d{1,2})+|\\d{1,2}(?=[.、]\\s*\\D))");

    /** 交给编辑器写过的一条。 */
    record Written(String anchorText, String comment, int level) {
    }

    /**
     * 一份合同的结果。
     *
     * @param found   文档里读回来确有的（读不回来时，以写入回执为准）
     * @param missing 没有写进去的
     * @param unsure  写入时文档窗口没有回应，或者回执说写了、文档里却没读到的
     */
    record Result(String fileName, String contract, List<Written> found, List<Written> missing, List<Written> unsure) {
    }

    private ReviewClosing() {
    }

    /** 批注清单的读回结果里的正文；读不了返回 null。 */
    static List<String> contents(String listed) {
        try {
            JsonNode comments = JSON.readTree(listed).path("comments");
            if (!comments.isArray()) return null;
            List<String> out = new ArrayList<>();
            comments.forEach(c -> out.add(ReviewFigures.squeeze(c.path("content").asText(""))));
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** @param inDocument 从文档读回来的批注；null = 没读成，以写入回执为准 */
    static Result result(ReviewSecondPass pass, List<String> inDocument) {
        List<Written> found = new ArrayList<>(), missing = new ArrayList<>(), unsure = new ArrayList<>();
        for (Written w : pass.wrote.values()) (inDocument == null || isIn(inDocument, w.comment()) ? found : unsure).add(w);
        for (Written w : pass.unsure.values()) (inDocument == null ? unsure : isIn(inDocument, w.comment()) ? found : missing).add(w);
        for (Written w : pass.missing.values()) (inDocument != null && isIn(inDocument, w.comment()) ? found : missing).add(w);
        return new Result(pass.fileName, pass.contract(), found, missing, unsure);
    }

    static boolean isIn(List<String> contents, String comment) {
        String key = key(comment);
        return !key.isEmpty() && contents.stream().anyMatch(c -> c.contains(key));
    }

    static String key(String comment) {
        String s = ReviewFigures.squeeze(comment);
        return s.length() > COMPARED ? s.substring(0, COMPARED) : s;
    }

    static boolean sameTitle(String a, String b) {
        Matcher x = TITLE.matcher(a), y = TITLE.matcher(b);
        return x.matches() && y.matches() && x.group(1).equals(y.group(1));
    }

    /**
     * @param textUntouched 这一轮确实只写了批注，没有改过正文
     * @param more          律师另外要求的事，模型的回答；没有传空串
     */
    static String compose(List<Result> results, boolean textUntouched, String more) {
        int all = results.stream().mapToInt(r -> r.found().size()).sum();
        boolean chinese = chinese(results);
        return "<final>\n" + body(results, all, chinese, textUntouched) + (more.isBlank() ? "" : "\n\n" + more.strip()) + "\n</final>";
    }

    /** 批注用什么语言写的，收尾就用什么语言；一条都没有时按界面语言。 */
    private static boolean chinese(List<Result> results) {
        StringBuilder said = new StringBuilder();
        for (Result r : results) {
            for (List<Written> list : List.of(r.found(), r.missing(), r.unsure())) list.forEach(w -> said.append(w.comment()));
        }
        int[] count = ReplyLanguageCheck.count(said.toString());
        return count[0] + count[1] == 0 ? !LangText.isEnglish() : count[0] * 3 > count[1];
    }

    private static String say(boolean chinese, String zh, String en) {
        if (!chinese) return en;
        return LangText.isEnglish() ? zh : LangText.of(zh, en);
    }

    private static String body(List<Result> results, int all, boolean zh, boolean textUntouched) {
        StringBuilder out = new StringBuilder();
        String untouched = textUntouched ? say(zh, "，正文没有改动", "; the text itself was not changed") : "";
        out.append(all == 0 ? say(zh, "审完了，文档里没有新写入的批注" + untouched + "。", "The review is finished. No new comment is in the document" + untouched + ".")
                : say(zh, "审完了，写了 " + all + " 条批注" + untouched + "。", "The review is finished: " + all + (all == 1 ? " comment is" : " comments are") + " in the document" + untouched + "."));
        for (Result r : results) {
            if (results.size() > 1 && r.fileName() != null) out.append("\n\n**").append(clean(r.fileName())).append("**");
            List<Written> main = r.found().stream().sorted(java.util.Comparator.comparingInt((Written w) -> -w.level())).limit(LISTED).toList();
            int rest = r.found().size() - main.size();
            if (!main.isEmpty()) {
                out.append("\n\n").append(rest > 0 ? say(zh, "最要紧的 " + main.size() + " 条：", "The " + main.size() + " most important ones:")
                        : say(zh, "分别是：", "They are:")).append('\n');
                int n = 0;
                for (Written w : main) out.append('\n').append(++n).append(". ").append(line(w, r.contract(), zh));
                if (rest > 0) out.append("\n\n").append(say(zh, "其余 " + rest + " 条见文档里的批注。", "The other " + rest + (rest == 1 ? " is" : " are") + " in the comments of the document."));
            }
            section(out, r.missing(), r.contract(), zh, "下面 " + r.missing().size() + " 条没能写进文档，请自己看一下对应条款：",
                    r.missing().size() == 1 ? "This one could not be written into the document; please look at the clause yourself:" : "These " + r.missing().size() + " could not be written into the document; please look at the clauses yourself:");
            section(out, r.unsure(), r.contract(), zh, "没能确认下面的批注写进了文档，请在文档里看一下：",
                    "I could not confirm that these are in the document; please check there:");
        }
        if (all > 0 && textUntouched) out.append("\n\n").append(say(zh, "需要我直接改正文，说一声「按批注修改」就行。", "If you want me to change the text, just say \"make the changes from the comments\"."));
        return out.toString();
    }

    private static void section(StringBuilder out, List<Written> items, String contract, boolean zh, String headZh, String headEn) {
        if (items.isEmpty()) return;
        out.append("\n\n").append(say(zh, headZh, headEn)).append('\n');
        for (Written w : items) out.append("\n- ").append(line(w, contract, zh));
    }

    /** 条款号｜标题：第一句。 */
    private static String line(Written w, String contract, boolean zh) {
        String comment = w.comment().strip(), title = "";
        Matcher m = TITLE.matcher(comment);
        if (m.matches()) {
            title = m.group(1).substring(m.group(1).lastIndexOf('·') + 1).strip();
            comment = m.group(2).strip();
        }
        comment = comment.replaceAll("\\s+", " ");
        Matcher end = Pattern.compile(zh ? "[。；]" : "[.;](?=\\s+[A-Z])").matcher(comment);
        String sentence = end.find() ? comment.substring(0, end.start()) : comment.replaceAll("[。.]$", "");
        int most = zh ? 90 : 220;
        if (sentence.length() > most) {
            int cut = zh ? Math.max(sentence.lastIndexOf('，', most), sentence.lastIndexOf('、', most)) : sentence.lastIndexOf(' ', most);
            sentence = sentence.substring(0, cut > most / 2 ? cut : most) + "…";
        }
        String clause = clauseOf(w.anchorText(), contract);
        String head = clause + (clause.isEmpty() || title.isEmpty() ? "" : zh ? "｜" : ", ") + title;
        return (head.isEmpty() ? "" : "**" + clean(head) + "**" + (zh ? "：" : ": ")) + clean(sentence) + (sentence.endsWith("…") ? "" : zh ? "。" : ".");
    }

    /** 原文所在的条款号：从那一行往前找最近一个；找不到、原文不唯一时留空，不猜。 */
    static String clauseOf(String anchorText, String contract) {
        String piece = anchorText.strip().split("[\\r\\n]+")[0].strip();
        int at = piece.isEmpty() ? -1 : contract.indexOf(piece);
        if (at < 0 || contract.indexOf(piece, at + 1) >= 0) return "";
        int lineEnd = contract.indexOf('\n', at);
        for (int end = lineEnd < 0 ? contract.length() : lineEnd; end > 0; ) {
            int start = contract.lastIndexOf('\n', end - 1) + 1;
            Matcher m = CLAUSE.matcher(contract.substring(start, end));
            if (m.find()) {
                String label = m.group(1).replaceAll("\\s+", " ").strip();
                return label.matches("\\d[\\d.]*") && chineseText(contract) ? "第" + label + "条" : label;
            }
            end = start - 1;
        }
        return "";
    }

    private static boolean chineseText(String s) {
        int[] count = ReplyLanguageCheck.count(s);
        return count[0] > count[1];
    }

    /** 批注里的尖括号、星号不能变成标签或排版。 */
    private static String clean(String s) {
        return s.replace('<', '‹').replace('>', '›').replace("*", "");
    }
}
