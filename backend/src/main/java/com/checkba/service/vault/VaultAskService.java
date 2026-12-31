// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.LangText;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.LocalModelCheck;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.TokenUsageService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 知识库首页的「问知识库」（dev-board#2472，知识库方案 A 流程一）。
 *
 * <p>知识库不大时（≤ {@link #READ_ALL_NOTES} 篇且总字数 ≤ {@link #READ_ALL_CHARS}）整库全文交给模型，
 * 回答第一行可以如实写「查了全部 N 篇」；更大时按关键词检索取最相关的 {@link #TOP_NOTES} 篇全文，
 * 第一行改写「在 N 篇里检索，读了其中 K 篇」——覆盖范围按实际读到的写，不夸大（同 dev-board#2467）。
 * 第一行与依据列表由这里按模型回报的「用到的笔记」现算，不让模型自己数。
 */
@Service
public class VaultAskService {

    static final int READ_ALL_NOTES = 40;
    static final int READ_ALL_CHARS = 120_000;
    static final int TOP_NOTES = 8;
    static final int NOTE_CHARS = 12_000;

    public interface Ai {
        String complete(Long userId, String system, String user) throws Exception;

        /** Whether the model that would answer runs on this computer. */
        default boolean onThisComputer() {
            return false;
        }

        /** The same, but only by a model on this computer: fails when that is no longer so. */
        default String completeOnThisComputer(Long userId, String system, String user) throws Exception {
            throw new LocalModelCheck.NotLocalException();
        }

        /**
         * Either of the above, but asks {@code stillChosen} last thing before the request leaves and sends nothing when the
         * knowledge base the prompt was read from is no longer the chosen one (the website may say "you left" meanwhile).
         */
        default String complete(Long userId, String system, String user, boolean onlyHere, BooleanSupplier stillChosen) throws Exception {
            if (!stillChosen.getAsBoolean()) throw new Changed();
            return onlyHere ? completeOnThisComputer(userId, system, user) : complete(userId, system, user);
        }
    }

    /** The knowledge base changed before the request left; nothing was sent. */
    static final class Changed extends RuntimeException {
        Changed() {
            super(null, null, false, false);
        }
    }

    public record Source(String path, String title, boolean checked, String checkedByName, String checkedAt,
                         String savedByName, String quote) {}

    /** @param withheld notes only an AI on this computer may read, left out because this one does not run here (dev-board#3009) */
    public record Answer(int total, int read, boolean readAll, List<Source> sources, String answer, String missing, int withheld) {}

    private final VaultService vault;
    private final VaultKnowledgeService knowledge;
    private final VaultReviewService review;
    private final VaultAiMarks aiMarks;
    private final Ai ai;
    private final ObjectMapper json = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Autowired
    public VaultAskService(VaultService vault, VaultKnowledgeService knowledge, VaultReviewService review,
                           VaultAiMarks aiMarks, ChatModelFactory models, TokenUsageService usage, LocalModelCheck local) {
        this(vault, knowledge, review, aiMarks, new Ai() {
            @Override
            public String complete(Long userId, String system, String user) throws Exception {
                return run(userId, system, user, false);
            }

            @Override
            public boolean onThisComputer() {
                return local.isLocal(models.resolveMainModel());
            }

            @Override
            public String completeOnThisComputer(Long userId, String system, String user) throws Exception {
                return run(userId, system, user, true);
            }

            @Override
            public String complete(Long userId, String system, String user, boolean onlyHere, BooleanSupplier stillChosen) throws Exception {
                return run(userId, system, user, onlyHere, stillChosen);
            }

            private String run(Long userId, String system, String user, boolean onlyHere) throws Exception {
                return run(userId, system, user, onlyHere, () -> true);
            }

            private String run(Long userId, String system, String user, boolean onlyHere, BooleanSupplier stillChosen) throws Exception {
                models.ensurePaidAccess(userId);
                return PlatformAiUserScope.call(userId, () -> {
                    String modelId = models.resolveMainModel();
                    Duration timeout = Duration.ofSeconds(120);
                    var model = onlyHere ? local.require(modelId, () -> models.getChatModel(modelId, timeout)) : models.getChatModel(modelId, timeout);
                    if (!stillChosen.getAsBoolean()) throw new Changed(); // 准备请求时知识库换了：一个字也不发
                    var response = model.generate(List.of(SystemMessage.from(system), UserMessage.from(user)));
                    if (response.tokenUsage() != null) usage.recordUsage(null, userId, modelId, response.tokenUsage(), "vault-ask");
                    return response.content() == null ? "" : String.valueOf(response.content().text());
                });
            }
        });
    }

    VaultAskService(VaultService vault, VaultKnowledgeService knowledge, VaultReviewService review, VaultAiMarks aiMarks, Ai ai) {
        this.vault = vault;
        this.knowledge = knowledge;
        this.review = review;
        this.aiMarks = aiMarks;
        this.ai = ai;
    }

    public Answer ask(Long userId, String question0) throws Exception {
        String question = question0 == null ? "" : question0.trim();
        if (question.isEmpty()) throw new VaultService.VaultException("invalid_request", "empty question");
        if (question.length() > 2000) question = question.substring(0, 2000);
        vault.refreshTeamInBackground();
        for (int tried = 1; ; tried++) {
            try {
                Answer answer = askOnce(userId, question);
                if (answer != null) return answer;
            } catch (Changed e) {
                // 发出之前知识库换了：在现在的知识库里重新选
            }
            if (tried >= VaultService.SELECTION_TRIES) throw VaultService.changed(); // 一直在换：不再重读
        }
    }

    /** One try; null when the knowledge base changed while the notes were picked. */
    private Answer askOnce(Long userId, String question) throws Exception {
        long chosen = vault.selectionNumber();
        VaultReviewService.Team team = review.lastKnownTeam();
        List<String> all = new ArrayList<>();
        long chars = 0;
        for (VaultService.Entry e : vault.tree()) {
            if (e.dir() || !VaultLinkIndex.isNote(e.path())) continue;
            all.add(e.path());
            chars += e.size();
        }
        int total = all.size();
        if (total == 0) return new Answer(0, 0, true, List.of(), "", "", 0);
        VaultAiMarks.Marks marks = aiMarks.current();
        int localOnly = (int) all.stream().filter(marks.localOnly()::covers).count();
        boolean here = localOnly > 0 && ai.onThisComputer();
        boolean readAll = total <= READ_ALL_NOTES && chars <= READ_ALL_CHARS * 3L;
        List<String> toRead = new ArrayList<>();
        if (readAll) {
            toRead.addAll(all);
        } else {
            for (VaultKnowledgeService.Excerpt ex : here ? knowledge.searchOnThisComputer(question, TOP_NOTES)
                    : knowledge.search(question, TOP_NOTES)) toRead.add(ex.path());
        }
        boolean usesLocalOnly = false;
        Map<String, VaultReviewService.NoteMeta> metas = new LinkedHashMap<>();
        StringBuilder notes = new StringBuilder();
        long used = 0;
        for (String path : toRead) {
            String content;
            try {
                VaultService.NoteView note = vault.read(path);
                if (marks.blocks(note, here)) continue; // counted in the total, so the answer says one was not read
                content = note.content();
            } catch (IOException | RuntimeException e) {
                continue;
            }
            VaultReviewService.NoteMeta meta = review.meta(path, content, team);
            String body = stripFrontMatter(content);
            if (body.length() > NOTE_CHARS) body = body.substring(0, NOTE_CHARS) + "…";
            if (readAll && used + body.length() > READ_ALL_CHARS) {
                readAll = false;
                break;
            }
            used += body.length();
            usesLocalOnly |= marks.localOnly().covers(path);
            metas.put(path, meta);
            notes.append("<note path=\"").append(attr(path)).append("\" status=\"")
                 .append(meta.checked() ? "checked" : "pending").append("\" category=\"").append(meta.category())
                 .append("\"><![CDATA[\n").append(body.replace("]]>", "]]&gt;")).append("\n]]></note>\n");
        }
        if (!vault.isSelected(chosen)) return null; // 选笔记时知识库换了：重新选，不混着用
        boolean english = LangText.isEnglish();
        String user = "<question>" + question + "</question>\n<notes>\n" + notes + "</notes>";
        String raw = ai.complete(userId, system(english), user, usesLocalOnly, () -> vault.isSelected(chosen));
        JsonNode node = parse(raw);
        String answer = node == null ? raw.trim() : node.path("answer").asText("").trim();
        String missing = node == null ? "" : node.path("missing").asText("").trim();
        List<Source> sources = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (node != null) {
            for (JsonNode u : node.path("used")) {
                String path = u.path("path").asText(u.isTextual() ? u.asText() : "");
                VaultReviewService.NoteMeta m = metas.get(path);
                if (m == null || !seen.add(path)) continue;
                sources.add(new Source(path, m.title(), m.checked(), m.checkedByName(), m.checkedAt(), m.savedByName(),
                        u.path("where").asText("")));
            }
        }
        return new Answer(total, metas.size(), readAll && metas.size() == total, sources, answer, missing, here ? 0 : localOnly);
    }

    /**
     * 存入时的一段 AI 摘要（2–4 句：是什么文件、我方立场、关键条款）。AI 不可用或出错时回 null，
     * 照样存入，只是不带摘要——不能因为摘要失败把存入挡住。
     *
     * @param folder where the note will lie: for a folder only AI on this computer may read, no other AI writes the summary
     */
    public String summary(Long userId, String markdown, String folder) {
        if (markdown == null || markdown.isBlank()) return null;
        boolean onlyHere = aiMarks.current().localOnly().covers(folder);
        if (onlyHere && !ai.onThisComputer()) return null;
        String text = stripFrontMatter(markdown);
        if (text.length() > NOTE_CHARS) text = text.substring(0, NOTE_CHARS);
        boolean english = LangText.isEnglish();
        String system = english
                ? "Summarise this legal document for a law firm's knowledge base in 2-4 plain sentences: what it is, "
                  + "which side it favours, and the key clauses a lawyer would reuse. No headings, no lists, no Markdown."
                : "为律所知识库用 2–4 句话概括这份法律文件：是什么文件、偏向哪一方、律师会复用的关键条款。不要标题、不要列表、不要 Markdown。";
        try {
            String s = onlyHere ? ai.completeOnThisComputer(userId, system, text) : ai.complete(userId, system, text);
            s = s == null ? "" : s.trim();
            return s.isEmpty() ? null : (s.length() > 600 ? s.substring(0, 600) + "…" : s);
        } catch (Exception e) {
            return null;
        }
    }

    static String system(boolean english) {
        if (english) {
            return "You answer a lawyer's question using only the team knowledge base notes given in <notes>. "
                    + "Each note has status checked (confirmed by a team reviewer) or pending (not yet reviewed). Prefer checked notes; "
                    + "when you rely on a pending note, say so in the sentence. "
                    + "Answer the question directly. Where the team's position depends on which side we represent "
                    + "(e.g. disclosing vs receiving party) or on the contract type, give each side separately and never mix positions from different contract types. "
                    + "Never invent figures, ratios or rules that are not in the notes. If the notes do not cover the question or part of it, say what is missing. "
                    + "Reply with JSON only: {\"answer\": \"plain-text answer, short paragraphs\", "
                    + "\"used\": [{\"path\": \"exact note path\", \"where\": \"clause or heading used, max 20 chars\"}], "
                    + "\"missing\": \"one sentence on what the knowledge base does not contain for this question, or empty\"}. "
                    + "List in used only notes you actually relied on.";
        }
        return "你只根据 <notes> 里给出的团队知识库笔记回答律师的问题。每篇笔记的 status 为 checked（团队核稿人确认过）或 pending（还没核过）。"
                + "优先用 checked 的；用到 pending 的笔记时，在那句话里注明“待核”。"
                + "直接回答问题。团队立场因我方代表哪一方（例如披露方、接收方）或合同类型不同而不同时，分开逐一说明，不同合同类型的口径不要混在一起。"
                + "笔记里没有的数字、比例、规则一律不编。笔记没有覆盖的问题或其中一部分，要说明缺什么。"
                + "只回 JSON：{\"answer\": \"纯文本回答，分短段\", \"used\": [{\"path\": \"笔记的准确路径\", \"where\": \"用到的条款号或小标题，20 字以内\"}], "
                + "\"missing\": \"一句话说明知识库里没有这个问题需要的什么；都覆盖了就留空\"}。used 只列你真正依据的笔记。";
    }

    private JsonNode parse(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        try {
            JsonNode n = json.readTree(s.substring(a, b + 1));
            return n != null && n.has("answer") ? n : null;
        } catch (Exception e) {
            return null;
        }
    }

    static String stripFrontMatter(String text) {
        int len = VaultLinks.frontMatterLength(text);
        return len > 0 ? text.substring(len) : text;
    }

    private static String attr(String s) {
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;");
    }
}
