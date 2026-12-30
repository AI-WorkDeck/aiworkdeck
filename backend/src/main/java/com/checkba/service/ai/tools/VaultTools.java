// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.vault.VaultAiMarks;
import com.checkba.service.vault.VaultKnowledgeService;
import com.checkba.service.vault.VaultService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 团队知识库（vault）的只读工具（A3，dev-board#1998）：检索与读全文。每轮的自动检索由
 * {@code ContextAssemblerService} 经 {@link VaultKnowledgeService#contextBlock} 注入；这两个工具补「没附上 / 不够」的情况。
 *
 * <p>本机没有知识库（或一篇笔记都没有、或不是桌面端）时整组不下发（{@link #isAvailable()}）。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class VaultTools implements AgentToolComponent {

    private final VaultKnowledgeService knowledge;
    private final VaultService vault;
    private final VaultAiMarks aiMarks;

    @Override
    public boolean isAvailable() {
        try {
            return knowledge.available();
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Tool("在团队知识库（团队共同维护的 Markdown 笔记：范本、内部规范、办案经验、团队记忆）里检索，返回笔记路径、引用写法和片段。\n"
            + "何时用：问题涉及本团队的做法、范本、规矩或过往案件经验时，先查再答，不必等用户要求；每轮已自动附上的摘录不够或没有时用本工具。"
            + "需要全文用 vault_read。回答用到的笔记按返回的引用写法以 [[笔记名]] 标注。")
    @ToolMeta(displayName = "搜索团队知识库", category = "memory", access = ToolMeta.Access.READ)
    public String vault_search(@P("关键词或问题，如「律师函 落款」「保全担保」") String query) {
        if (query == null || query.isBlank()) return "错误：query 不能为空。";
        try {
            List<VaultKnowledgeService.Excerpt> hits = knowledge.search(query, 8);
            if (hits.isEmpty()) return "团队知识库里没有找到相关笔记。可以换个说法再搜一次；仍没有就按通用做法回答，并说明知识库里没有相关记录。";
            StringBuilder sb = new StringBuilder("找到 ").append(hits.size()).append(" 篇相关笔记：\n");
            for (VaultKnowledgeService.Excerpt e : hits) {
                sb.append("- ").append(e.path()).append(" | 引用写法 ").append(e.cite());
                if (e.text() != null && !e.text().isBlank()) {
                    String snip = e.text().replaceAll("\\s+", " ").trim();
                    if (snip.length() > 240) snip = snip.substring(0, 240) + "…";
                    sb.append("\n  ").append(snip);
                }
                sb.append('\n');
            }
            return sb.toString();
        } catch (RuntimeException e) {
            log.warn("vault_search failed: {}", LogSafe.why(e));
            return "错误：检索团队知识库失败：" + e.getMessage();
        }
    }

    @Tool("读取团队知识库里一篇笔记的全文。path 用 vault_search 或自动摘录给出的路径，也可以直接写笔记名（如「律师函审核与落款规范」）。"
            + "回答用到它时以返回的引用写法 [[笔记名]] 标注。")
    @ToolMeta(displayName = "读取团队知识库笔记", category = "memory", access = ToolMeta.Access.READ)
    public String vault_read(@P("笔记路径（如 范本/律师函模板.md）或笔记名") String path) {
        if (path == null || path.isBlank()) return "错误：path 不能为空。";
        try {
            if (!knowledge.available()) return "错误：本机没有团队知识库。";
            String rel = path.trim();
            while (rel.startsWith("/")) rel = rel.substring(1);
            if (rel.startsWith("[[") && rel.endsWith("]]")) rel = rel.substring(2, rel.length() - 2);
            String resolved = vault.resolve(rel, null);
            if (resolved == null) return "错误：团队知识库里没有「" + path.trim() + "」这篇笔记。先用 vault_search 找到准确路径。";
            VaultService.NoteView note = vault.read(resolved);
            VaultAiMarks.Marks marks = aiMarks.current();
            if (marks.blocks(note)) return marks.localOnly().covers(note.path()) ? ProjectFileAccessService.localAiPlaceNotice() : ProjectFileAccessService.aiBlockedNotice();
            String content = note.content();
            boolean cut = content.length() > VaultKnowledgeService.READ_CHARS;
            if (cut) content = content.substring(0, VaultKnowledgeService.READ_CHARS);
            return "path=" + note.path() + " 引用写法 [[" + vault.linkText(note.path()) + "]]\n\n" + content
                    + (cut ? "\n\n[正文较长，只返回了前 " + VaultKnowledgeService.READ_CHARS + " 字]" : "");
        } catch (VaultService.VaultException e) {
            return "错误：读取团队知识库笔记失败（" + e.code() + "）。";
        } catch (Exception e) {
            log.warn("vault_read failed: {}", LogSafe.why(e));
            return "错误：读取团队知识库笔记失败：" + e.getMessage();
        }
    }
}
