// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.util.LogSafe;
import com.checkba.service.clientagent.ClientAgentKnowledge;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 团队知识库的 AI 检索（A3，dev-board#1998）：AI 每轮对话自动查一次团队知识库，把最相关的几段摘录连同出处
 * 放进上下文；{@code vault_search} / {@code vault_read} 两个工具也走这里。
 *
 * <p>只在桌面端（{@code security.local-mode}）工作：vault 是本机文件夹（local-first），服务器上没有。
 * 知识库文件夹还不存在时什么都不做，也不替用户建出来。
 *
 * <p>打分复用客户问答助手的关键词检索（{@link ClientAgentKnowledge}：拉丁词 + 汉字二元组，按稀有度加权），
 * 语料按 vault 文件树缓存，树一变（本机编辑、同步拉下、Obsidian 改动）就重建。自动注入另加一道门槛：
 * 去掉「什么 / 怎么 / 帮我」这类问句虚词后，笔记至少要命中两个词、且覆盖问题的一大部分，
 * 免得每个问题都捎带几篇只沾了一个「合同」的笔记。
 */
@Service
public class VaultKnowledgeService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VaultKnowledgeService.class);

    /** 语料上限：超出部分不参与检索（大 vault 仍可用 vault_search 的字面搜索找到）。 */
    static final int MAX_NOTES = 3000;
    static final long MAX_TOTAL_CHARS = 4_000_000;
    /** 每轮自动附上的笔记数与每篇摘录长度。 */
    static final int CONTEXT_NOTES = 3;
    static final int EXCERPT_CHARS = 1200;
    /** 每轮附上的笔记目录（标题 + 一句话摘要）上限：模型按语义挑笔记，关键词检索接不住的口语问题靠它。 */
    static final int CATALOG_CHARS = 2500;
    /** vault_read 返回的正文上限。 */
    public static final int READ_CHARS = 20_000;

    /** 问句里的虚词：去掉后再切词，否则「什么」「怎么」这类词会让无关笔记也算命中。 */
    private static final String[] FILLERS = {
            "为什么", "怎么办", "怎么样", "是什么", "有哪些", "什么", "怎么", "如何", "怎样", "是否", "能否", "可以", "一下",
            "帮我", "请问", "麻烦", "我们", "你们", "他们", "这个", "那个", "这份", "这封", "这些", "那些", "哪些", "需要",
            "注意", "应该", "告诉", "看看", "一份", "一封", "一个", "现在", "还有", "以及", "或者", "的话", "吗", "呢", "吧"
    };

    public record Excerpt(String path, String cite, String heading, String text) {}

    /**
     * What one question brings into a chat (dev-board#3009).
     *
     * @param usesLocalOnly the text holds notes that only an AI on this computer may read
     * @param withheld      such notes that bear on the question and were left out: for the lawyer, never for the model
     */
    public record Context(String text, boolean usesLocalOnly, int withheld) {}

    /** The catalog, {@code knowledge} and {@code notes} leave out folders for AI on this computer only; {@code localOnly} is just those. */
    private record Corpus(List<VaultService.Entry> tree, VaultAiMarks.Marks marks, ClientAgentKnowledge knowledge, int notes, String catalog,
                          ClientAgentKnowledge localOnly) {}

    private final VaultService vault;
    private final VaultAiMarks aiMarks;

    @Value("${security.local-mode:false}")
    private boolean localMode;

    private volatile Corpus corpus;

    public VaultKnowledgeService(VaultService vault, VaultAiMarks aiMarks) {
        this.vault = vault;
        this.aiMarks = aiMarks;
    }

    /** 当前知识库属于谁；一轮对话中途换了（离开了团队），之前取的段落就不能用。 */
    public String scope() {
        return vault.scope();
    }

    /** 本机有一个至少有一篇笔记的知识库（决定 vault 工具下不下发、提示里提不提知识库）。绝不抛异常。 */
    public boolean available() {
        return noteCount() > 0;
    }

    public int noteCount() {
        Corpus c = corpus();
        return c == null ? 0 : c.notes();
    }

    /** 自动检索：与问题明显相关的笔记（最多 {@link #CONTEXT_NOTES} 篇，每篇一段摘录）；不相关就是空表。 */
    public List<Excerpt> relevant(String question) {
        Corpus c = corpus();
        return c == null ? List.of() : relevant(c.knowledge(), question, CONTEXT_NOTES);
    }

    private List<Excerpt> relevant(ClientAgentKnowledge notes, String question, int limit) {
        if (question == null || question.isBlank()) return List.of();
        String cleaned = stripFillers(question);
        Set<String> q = new LinkedHashSet<>(ClientAgentKnowledge.terms(cleaned));
        if (q.size() < 2) return List.of();
        Map<String, Excerpt> best = new LinkedHashMap<>();
        for (ClientAgentKnowledge.Hit h : notes.search(cleaned)) {
            ClientAgentKnowledge.Chunk ch = h.chunk();
            if (best.containsKey(ch.path())) continue;
            String hay = (ch.path() + " " + ch.heading() + " " + ch.text()).toLowerCase(Locale.ROOT);
            int matched = 0;
            for (String t : q) if (hay.contains(t)) matched++;
            boolean enough = matched >= 4 || (matched >= 2 && matched * 5 >= q.size() * 2);
            if (!enough) continue;
            best.put(ch.path(), excerpt(ch));
            if (best.size() >= limit) break;
        }
        return List.copyOf(best.values());
    }

    /** Also notes only an AI on this computer may read; the caller has checked the model. */
    List<Excerpt> searchOnThisComputer(String query, int limit) {
        Corpus c = corpus();
        List<Excerpt> open = search(query, limit);
        if (c == null) return open;
        List<Excerpt> closed = new ArrayList<>(relevant(c.localOnly(), query, limit));
        for (Excerpt e : open) if (closed.size() < limit) closed.add(e);
        return closed;
    }

    /** vault_search：先列文件名 / 正文里字面出现查询词的笔记，再补关键词打分命中的；每篇一条。 */
    public List<Excerpt> search(String query, int limit) {
        Corpus c = corpus();
        if (c == null || query == null || query.isBlank()) return List.of();
        int max = Math.max(1, Math.min(limit, 20));
        Map<String, Excerpt> out = new LinkedHashMap<>();
        try {
            for (VaultService.SearchHit hit : vault.search(query.trim(), max * 2)) {
                if (!VaultLinkIndex.isNote(hit.path()) || out.containsKey(hit.path()) || c.marks().blocks(vault.read(hit.path()))) continue;
                out.put(hit.path(), new Excerpt(hit.path(), cite(hit.path()), "", hit.snippet() == null ? "" : hit.snippet()));
                if (out.size() >= max) return List.copyOf(out.values());
            }
        } catch (IOException | RuntimeException e) {
            log.debug("vault search failed: {}", LogSafe.why(e));
        }
        for (ClientAgentKnowledge.Hit h : c.knowledge().search(stripFillers(query))) {
            if (out.containsKey(h.chunk().path())) continue;
            out.put(h.chunk().path(), excerpt(h.chunk()));
            if (out.size() >= max) break;
        }
        return List.copyOf(out.values());
    }

    /**
     * 每轮注入的上下文段（空串 = 本机没有知识库或没有相关笔记以外的东西可说）。
     * 有相关笔记时附上摘录与引用规则；知识库有笔记但这一问没命中时，只用一句话提醒可以查。
     */
    public String contextBlock(String question, boolean english) {
        return context(question, english, () -> false).text();
    }

    /**
     * @param onThisComputer whether the model that answers runs on this computer; asked only when it matters. A note only
     *                       such a model may read comes in when it bears on the question, and is never in the catalog, so
     *                       that a chat which did not need one stays an ordinary chat.
     */
    public Context context(String question, boolean english, java.util.function.BooleanSupplier onThisComputer) {
        Corpus corpus = localMode ? corpus() : null;
        if (corpus == null) return new Context("", false, 0);
        List<Excerpt> localOnly = relevant(corpus.localOnly(), question, Integer.MAX_VALUE);
        if (localOnly.isEmpty()) return new Context(block(corpus, relevant(corpus.knowledge(), question, CONTEXT_NOTES), english), false, 0);
        if (!onThisComputer.getAsBoolean()) {
            return new Context(block(corpus, relevant(corpus.knowledge(), question, CONTEXT_NOTES), english), false, localOnly.size());
        }
        List<Excerpt> hits = new ArrayList<>(localOnly.subList(0, Math.min(CONTEXT_NOTES, localOnly.size())));
        hits.addAll(relevant(corpus.knowledge(), question, CONTEXT_NOTES));
        return new Context(block(corpus, hits, english), true, 0);
    }

    private static String block(Corpus corpus, List<Excerpt> hits, boolean english) {
        int notes = corpus.notes();
        if (notes == 0 && hits.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        if (english) {
            sb.append("\n\n# Team Vault (team knowledge base)\n");
            sb.append("The team keeps shared notes (templates, rules, case experience, AI Memory) in a local Markdown vault of ")
              .append(notes).append(" notes. When a question touches how this team works, its templates, rules or past matters, ")
              .append("consult it before answering, without waiting to be asked: use vault_search, then vault_read for the full note. ")
              .append("Team practice in these notes takes precedence over generic practice. ")
              .append("Whenever your answer uses a note, cite it where used as [[note]] (the cite form given below or by the tools) ")
              .append("and end with one line: \"Team Vault sources: [[note]], [[note]]\". Never cite a note you did not use. ")
              .append("Notes marked [pending] have not been confirmed by a team reviewer: prefer [checked] notes, and when you rely on a pending note say it is unreviewed.\n");
        } else {
            sb.append("\n\n# 团队知识库\n");
            sb.append("团队把共享的知识（范本、内部规范、办案经验、团队记忆）写在本机的团队知识库里，共 ")
              .append(notes).append(" 篇 Markdown 笔记。问题涉及本团队的做法、范本、规矩或过往案件经验时，")
              .append("不必等用户要求，先查团队知识库再回答：用 vault_search 检索，需要全文时用 vault_read。")
              .append("笔记里的团队做法优先于通用做法。")
              .append("回答用到了哪篇笔记，就在用到处以 [[笔记名]] 标注（写法见下方或工具结果里的引用写法），")
              .append("并在回答末尾单独一行写「参考团队知识库：[[笔记名]]、[[笔记名]]」。没用到的笔记不要标注。")
              .append("目录里标 [pending] 的笔记还没经团队核稿人确认：优先用标 [checked] 的；依据待核笔记时注明“待核”。\n");
        }
        sb.append(english
                ? "Notes in the vault (path, cite form, one-line summary). If one bears on the question, vault_read it before answering:\n"
                : "知识库笔记目录（路径、引用写法、一句话摘要）。只要有笔记与问题相关，先用 vault_read 读全文再回答：\n");
        sb.append(corpus.catalog());
        if (!hits.isEmpty()) {
            sb.append(english
                    ? "Excerpts picked automatically for this question (they may be irrelevant; ignore and do not mention them if so):\n"
                    : "以下是按本轮问题自动检索到的摘录（可能不相关；不相关就忽略，也不要提起）：\n");
            for (Excerpt e : hits) {
                sb.append("<vault_note path=\"").append(attr(e.path())).append("\" cite=\"").append(attr(e.cite())).append("\">");
                sb.append("<![CDATA[\n").append(e.text().replace("]]>", "]]&gt;")).append("\n]]></vault_note>\n");
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- 语料

    private Corpus corpus() {
        if (!localMode) return null;
        try {
            if (vault.rootIfPresent() == null) return null;
            long chosen = vault.selectionNumber();
            List<VaultService.Entry> tree = vault.tree();
            VaultAiMarks.Marks marks = aiMarks.current();
            Corpus c = corpus;
            if (c != null && c.tree() == tree && c.marks().equals(marks)) return c;
            synchronized (this) {
                c = corpus;
                if (c != null && c.tree() == tree && c.marks().equals(marks)) return c;
                c = build(tree, marks);
                if (!vault.isSelected(chosen)) return null; // 一半读自换掉的知识库：不用
                corpus = c;
                return c;
            }
        } catch (IOException | RuntimeException e) {
            log.debug("vault knowledge unavailable: {}", LogSafe.why(e));
            return null;
        }
    }

    private Corpus build(List<VaultService.Entry> tree, VaultAiMarks.Marks marks) {
        List<ClientAgentKnowledge.Doc> docs = new ArrayList<>();
        List<ClientAgentKnowledge.Doc> localOnly = new ArrayList<>();
        long localOnlyChars = 0;
        StringBuilder catalog = new StringBuilder();
        int listed = 0;
        long total = 0;
        int notes = 0;
        for (VaultService.Entry e : tree) {
            if (e.dir() || !VaultLinkIndex.isNote(e.path())) continue;
            if (marks.localOnly().covers(e.path())) {
                if (localOnly.size() >= MAX_NOTES || localOnlyChars + e.size() > MAX_TOTAL_CHARS * 3) continue;
                try {
                    VaultService.NoteView note = vault.read(e.path());
                    if (marks.blocks(note, true) || localOnlyChars + note.content().length() > MAX_TOTAL_CHARS) continue;
                    localOnlyChars += note.content().length();
                    localOnly.add(new ClientAgentKnowledge.Doc(e.path(), note.content()));
                } catch (IOException | RuntimeException ignored) {
                    // as below: not in the corpus
                }
                continue;
            }
            notes++;
            if (docs.size() >= MAX_NOTES || total + e.size() > MAX_TOTAL_CHARS * 3) continue;
            try {
                VaultService.NoteView note = vault.read(e.path());
                if (marks.blocks(note)) {
                    notes--; // a copy of a file kept from the AI: not even its title
                    continue;
                }
                String content = note.content();
                if (total + content.length() > MAX_TOTAL_CHARS) continue;
                total += content.length();
                docs.add(new ClientAgentKnowledge.Doc(e.path(), content));
                if (catalog.length() < CATALOG_CHARS) {
                    String title = VaultLinkIndex.baseName(e.path()).replaceFirst("(?i)\\.md$", "");
                    String hook = com.checkba.service.ai.memory.document.MemoryDocumentService.extractSummaryHook(title, content);
                    catalog.append("- ").append(e.path()).append(" ").append(cite(e.path()))
                           .append(VaultReview.isChecked(VaultReview.props(content)) ? " [checked]" : " [pending]");
                    if (!hook.isBlank()) catalog.append(" — ").append(hook);
                    catalog.append('\n');
                    listed++;
                }
            } catch (IOException | RuntimeException ignored) {
                // 刚被删掉、过大或读不了：这篇不进语料
            }
        }
        if (listed < notes) catalog.append("- …（另有 ").append(notes - listed).append(" 篇未列出，用 vault_search 检索）\n");
        return new Corpus(tree, marks, new ClientAgentKnowledge(docs), notes, catalog.toString(),
                new ClientAgentKnowledge(localOnly));
    }

    private Excerpt excerpt(ClientAgentKnowledge.Chunk ch) {
        String text = ch.text();
        if (text.length() > EXCERPT_CHARS) text = text.substring(0, EXCERPT_CHARS) + "…";
        return new Excerpt(ch.path(), cite(ch.path()), ch.heading(), text);
    }

    private String cite(String path) {
        String t;
        try {
            t = vault.linkText(path);
        } catch (RuntimeException e) {
            t = null;
        }
        if (t == null || t.isBlank()) t = VaultLinkIndex.isNote(path) ? path.substring(0, path.length() - 3) : path;
        return "[[" + t + "]]";
    }

    static String stripFillers(String question) {
        String s = question;
        for (String f : FILLERS) s = s.replace(f, " ");
        return s;
    }

    private static String attr(String s) {
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
    }

    /** 测试用：不经 Spring 打开本机模式。 */
    void setLocalModeForTest(boolean on) {
        this.localMode = on;
    }

    /** 测试用：去重后的问句词。 */
    static Set<String> questionTerms(String question) {
        return new HashSet<>(ClientAgentKnowledge.terms(stripFillers(question)));
    }
}
