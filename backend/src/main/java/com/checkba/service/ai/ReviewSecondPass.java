// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/**
 * 合同审查的第二遍（dev-board#2826）：第一批批注写入之后，由系统把正文逐段交回给模型，每段都要交一次结果（没有就交空清单）。
 *
 * <p>批注能一次写完以后，模型会一口气写完就收工，盲评里漏掉「视为验收合格」这类藏在条款里的问题；
 * 只在技能指引里要求「再过一遍」，实测会被跳过。
 */
final class ReviewSecondPass {

    /** 一段约三四条合同条款，小到能逐条看。外文同样的内容字符数多得多，按汉字的长度切会碎成两三倍的段。 */
    static final int SEGMENT_CHARS = 3500;
    static final int SEGMENT_CHARS_LATIN = 9000;
    /** 更长的合同走技能里的长文档逐段审查，这里不再逐段重发。 */
    static final int MAX_CHARS = 40_000;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final List<String> segments;
    private int next = 0;
    private int resends = 0;
    private int wordsOnly = 0;

    /** 只标注的审查里先收着、还没写进文档的批注；全文看完、整张清单核对过才一次写入。 */
    final List<java.util.Map<String, Object>> held = new ArrayList<>();
    /** 已经写过一次：之后补发的直接写。 */
    boolean written = false;
    /** 程序按合同里的数字算出来的（{@link ReviewFigures}）；没有另起这次调用时为 null。 */
    java.util.concurrent.CompletableFuture<ReviewFigures> figures;
    /** 写入之后的账：按批注正文开头记，补发成功的从没写成里去掉。收尾照它写（{@link ReviewClosing}）。 */
    final java.util.Map<String, ReviewClosing.Written> wrote = new java.util.LinkedHashMap<>();
    final java.util.Map<String, ReviewClosing.Written> missing = new java.util.LinkedHashMap<>();
    final java.util.Map<String, ReviewClosing.Written> unsure = new java.util.LinkedHashMap<>();
    String fileName;
    boolean office;
    /** 已经告诉过模型：批注的情况由系统说，它只回答律师的其他要求。 */
    boolean closingLeftToSystem = false;
    /** 提前收尾时由编排器把收着的写进去；参数 = 要不要先核对。 */
    java.util.function.Consumer<Boolean> writer;

    private ReviewSecondPass(List<String> segments) {
        this.segments = segments;
    }

    /** @param page 从第几段（桌面）/ 第几个字符（Office）起读一页，返回读取工具的 JSON 回执 */
    static ReviewSecondPass of(IntFunction<String> page) {
        StringBuilder text = new StringBuilder();
        for (Integer from = 0; from != null && text.length() <= MAX_CHARS; ) {
            JsonNode r;
            try {
                r = JSON.readTree(page.apply(from));
            } catch (Exception e) {
                return new ReviewSecondPass(List.of());
            }
            if (r == null || !r.isObject()) return new ReviewSecondPass(List.of());
            text.append(r.path("text").asText(""));
            for (JsonNode p : r.path("paragraphs")) {
                tables(r, p.path("index").asInt(-1), text);
                String label = p.path("numbering").path("label").asText("");
                text.append(label.isEmpty() ? "" : label + " ").append(p.path("text").asText("")).append('\n');
            }
            if (!r.path("truncated").asBoolean()) tables(r, r.path("totalParagraphs").asInt(-2), text);
            int following = r.path("nextStart").asInt(r.path("nextStartParagraph").asInt(-1));
            from = r.path("truncated").asBoolean() && following > from ? Integer.valueOf(following) : null;
        }
        return new ReviewSecondPass(text.length() > MAX_CHARS ? List.of() : split(text.toString()));
    }

    /** 桌面编辑器的正文不含表格内容：在原位置写明有表格、用什么读，付款计划这类表才不会漏看。 */
    private static void tables(JsonNode page, int before, StringBuilder text) {
        for (JsonNode t : page.path("tables")) {
            if (t.path("beforeParagraph").asInt(-1) != before) continue;
            text.append(LangText.of("[此处有表格，内容没有列出，先用 ", "[A table stands here; its content is not shown. Read it first with "))
                    .append(t.path("more").asText("doc_table_read")).append(LangText.of(" 读全再判断；首行：", "; first row: "))
                    .append(t.path("firstRow").asText("").replaceAll("[\\r\\n]+", " ")).append("]\n");
        }
    }

    /** 还在逐段进行：各段都答「没有新问题」时，调用与回执一模一样，不是原地打转。 */
    boolean running() {
        return next > 0 && next <= segments.size();
    }

    /** 每一段都交过结果了。 */
    boolean done() {
        return next > segments.size();
    }

    /** 有收着的或已经写进文档的批注：从这时起，批注写了什么只由系统说。 */
    boolean active() {
        return available() && (written || !held.isEmpty());
    }

    /** @param level 轻重；补发的沿用原来那条的 */
    void note(java.util.Map<String, ReviewClosing.Written> outcome, java.util.Map<String, Object> item, Integer level) {
        String comment = String.valueOf(item.get("comment")), anchor = item.get("anchorText") == null ? "" : String.valueOf(item.get("anchorText"));
        String key = ReviewClosing.key(comment);
        ReviewClosing.Written before = missing.remove(key);
        // 补发时换了说法：挂同一处原文，或标题相同的，就是原来那条
        if (before == null && level == null) {
            before = missing.values().stream().filter(w -> !anchor.isBlank() && w.anchorText().equals(anchor) || ReviewClosing.sameTitle(w.comment(), comment)).findFirst().orElse(null);
            if (before != null) missing.remove(ReviewClosing.key(before.comment()));
        }
        if (unsure.containsKey(key) || wrote.containsKey(key)) before = unsure.getOrDefault(key, wrote.get(key));
        unsure.remove(key);
        if (outcome != wrote && wrote.containsKey(key)) return;
        outcome.put(key, new ReviewClosing.Written(anchor, comment, level != null ? level : before != null ? before.level() : 2));
    }

    /** 读不到正文或太长时没有第二遍，也就不收着。 */
    boolean available() {
        return !segments.isEmpty();
    }

    /** 正在等最后一段的结果：这次提交之后全文就看完了。 */
    boolean onLastPart() {
        return next == segments.size();
    }

    String contract() {
        return String.join("", segments);
    }

    static List<String> split(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        long han = text.codePoints().filter(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN).count();
        int limit = han * 5 > text.length() ? SEGMENT_CHARS : SEGMENT_CHARS_LATIN;
        for (String line : text.split("[\\r\\n]+")) {
            if (line.isBlank()) continue;
            if (current.length() > 0 && current.length() + line.length() > limit) {
                out.add(current.toString());
                current.setLength(0);
            }
            current.append(line.strip()).append('\n');
        }
        if (current.length() > 0) out.add(current.toString());
        return out;
    }

    /**
     * 等着这一段的批注，模型却只回了一段文字：空清单、直接写成文字的清单都当作这一段的结果，接着给下一段。
     * 说的是别的（多半以为已经写完了）只再给一次机会，免得它一直说、一直空转。
     *
     * @param items 文字里读得出的清单；读不出为 null
     */
    boolean goOnAfterText(List<java.util.Map<String, Object>> items) {
        if (!running() || written || onLastPart() && items == null) return false;
        if (items == null) return wordsOnly++ == 0;
        items.stream().filter(item -> item != null && item.get("comment") != null && !String.valueOf(item.get("comment")).isBlank()).forEach(held::add);
        return !onLastPart();
    }

    /**
     * 一次批注提交之后要对模型说的话；不用说时返回 null。
     *
     * @param failed 这次提交里还有没写成的：先让模型补发，不翻到下一段（同一段最多等一次）
     */
    String afterBatch(String tool, boolean failed) {
        if (next > segments.size() || segments.isEmpty()) return null;
        if (failed && resends++ == 0) return null;
        resends = 0;
        if (next == segments.size()) {
            next++;
            return LangText.of("[系统提醒] 第二遍已经过完全文，不要再读正文或重复提交批注，直接交付 <final>。",
                    "[System reminder] The second pass has covered the whole text. Do not read it again or submit comments again; deliver <final> now.");
        }
        String segment = segments.get(next++);
        return LangText.of("[系统提醒] 第二遍审查，第 " + next + "/" + segments.size() + " 段。前面交的批注不用再交。下面是合同正文的这一段，请逐条看，"
                        + "始终站在用户所代表的一方，每一条都问：① 是不是要我方先付钱、先履行或先承担风险；② 有没有「视为」「逾期即」这类不作声就算同意的约定；"
                        + "③ 期限、通知方式、起算点我方是否做得到；④ 押金、担保、尾款、保险是否在风险结束之前就没了；⑤ 对方拖延或违约有没有后果，我方的救济是否被排除、封顶或附了条件；"
                        + "⑥ 解除或到期之后，钱和东西怎么退；⑦ 这里的数字、比例、次数、日期、定义和引用的条款号，与全文其他条款是否一致。\n"
                        + "把还没有交过的问题用 " + tool + " 一次提交；这一段没有新问题就传 []。不要重复已经交过的，换个说法、换个位置再说也是重复。每条都要说得出我方会具体损失什么：条款本来对我方有利的、只是对方吃亏的、双方对等的通常约定、核对无误的，都不写。写之前对照原文，合同里没有的事实不写。这一段最多交 3 条，只留我方损失最大的；没有就是没有，不要凑数。提交后系统会给出下一段。\n\n",
                "[System reminder] Second pass, part " + next + " of " + segments.size() + ". Do not submit the earlier comments again. Below is this part of the contract. Go through it clause by clause, "
                        + "always on the side the user represents, and ask of every clause: (1) must our side pay, perform or bear the risk first; (2) is silence taken as consent (\"deemed\", \"failing which\"); "
                        + "(3) can our side keep the periods, forms of notice and starting dates; (4) do deposit, security, retention or insurance end before the risk does; (5) does delay or breach by the other side have a consequence, and are our remedies excluded, capped or made conditional; "
                        + "(6) how are money and goods returned after termination or expiry; (7) do the figures, rates, numbers of attempts, dates, definitions and clause references here agree with the rest of the contract.\n"
                        + "Submit the problems not yet submitted with one " + tool + " call; if this part has none, pass []. Do not repeat what you submitted; saying it in other words or at another place is a repeat. Every comment must say what our side would actually lose: write nothing about a clause that already favours us, that only hurts the other side, that is a usual term binding both sides equally, or where the check found no problem. Look at the text before you write; state no fact that is not in the contract. Submit at most 3 for this part, those that would cost our side most; no problem means [], do not pad. The next part follows after you submit.\n\n")
                + segment;
    }
}
