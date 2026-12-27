// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import com.checkba.service.LangText;
import com.checkba.service.ai.memory.document.MemoryDocumentException;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryFileView;
import com.checkba.service.ai.memory.document.MemoryOrganizationGateway;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.service.ai.memory.document.RemoteMemoryOrganizationGateway;
import com.checkba.service.vault.VaultAiMarks;
import com.checkba.service.vault.VaultService;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 团队记忆 = 团队 vault 的 {@code AI Memory/} 文件夹（官网 docs/vault-sync.md §9：两边是同一份）。
 *
 * <p>团队 vault 已在本机完成首次同步时，记忆工具（memory_list/read/search/write/edit/delete）直接读写本机
 * {@code <vault>/AI Memory/}，改动由同步推上去——离线也能用、与 Obsidian 里看到的是同一批文件。
 * 其余情况（律所记忆、团队 vault 未同步、个人 vault）照旧走官网记忆接口。
 *
 * <p>revision：本地文件内容哈希的前 60 位（记忆接口的 long 版本号只要求「变了就不同」）。
 */
@Primary
@Component
public class VaultMemoryGateway implements MemoryOrganizationGateway {

    static final String FOLDER = "AI Memory/";
    private static final Pattern HEADING = Pattern.compile("(?m)^#\\s+(.+?)\\s*$");

    private final RemoteMemoryOrganizationGateway remote;
    private final VaultSyncService sync;
    private final VaultService vault;
    private final VaultAiMarks aiMarks;

    public VaultMemoryGateway(RemoteMemoryOrganizationGateway remote, VaultSyncService sync, VaultService vault, VaultAiMarks aiMarks) {
        this.remote = remote;
        this.sync = sync;
        this.vault = vault;
        this.aiMarks = aiMarks;
    }

    private boolean local(String spaceId) {
        VaultSyncService.LocalVault lv = sync.localVault();
        return lv != null && lv.vaultId().equals(spaceId);
    }

    @Override
    public List<MemorySpaceView> listSpaces(Long userId) {
        List<MemorySpaceView> spaces = new ArrayList<>(remote.listSpaces(userId));
        VaultSyncService.LocalVault lv = sync.localVault();
        if (lv == null) return spaces;
        boolean writable = sync.lockedFolderForMe(FOLDER + "x.md") == null;
        for (int i = 0; i < spaces.size(); i++) {
            MemorySpaceView s = spaces.get(i);
            if ("team".equals(s.scope()) && (lv.vaultId().equals(s.id()) || !s.available())) {
                // 官网暂时连不上也照样可用：数据就在本机的同步文件夹里
                spaces.set(i, new MemorySpaceView(lv.vaultId(), "team", s.label(), true, writable, true, null));
                return spaces;
            }
        }
        return spaces;
    }

    @Override
    public List<MemoryFileView> listFiles(Long userId, String spaceId) {
        if (!local(spaceId)) return remote.listFiles(userId, spaceId);
        List<MemoryFileView> out = new ArrayList<>();
        for (String p : notes()) {
            MemoryFileView f = view(p, false);
            if (f != null) out.add(f);
        }
        return out;
    }

    @Override
    public List<MemoryFileView> search(Long userId, String spaceId, String query, int limit) {
        if (!local(spaceId)) return remote.search(userId, spaceId, query, limit);
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<MemoryFileView> out = new ArrayList<>();
        for (String p : notes()) {
            MemoryFileView f = view(p, true);
            if (f == null) continue;
            if (q.isEmpty() || f.path().toLowerCase(Locale.ROOT).contains(q)
                    || (f.content() != null && f.content().toLowerCase(Locale.ROOT).contains(q))) {
                out.add(f);
                if (out.size() >= Math.max(1, limit)) break;
            }
        }
        return out;
    }

    @Override
    public MemoryFileView read(Long userId, String spaceId, String path) {
        if (!local(spaceId)) return remote.read(userId, spaceId, path);
        if (MemoryDocumentService.INDEX_PATH.equals(memoryPath(path))) return index();
        MemoryFileView f = view(memoryPath(path), true);
        if (f == null) throw new MemoryDocumentException(404, LangText.of("记忆文档不存在", "Memory document not found"));
        return f;
    }

    @Override
    public MemoryFileView write(Long userId, String spaceId, String path, String content, long expectedRevision) {
        if (!local(spaceId)) return remote.write(userId, spaceId, path, content, expectedRevision);
        String rel = FOLDER + memoryPath(path);
        try {
            VaultService.NoteView current = readOrNull(rel);
            long currentRev = current == null ? 0 : shortRevision(current.revision());
            if (currentRev != expectedRevision) {
                throw new MemoryDocumentException(409, LangText.of("记忆已被修改，请重新读取后再写", "Memory changed; read it again before writing"));
            }
            vault.write(rel, content == null ? "" : content, current == null ? null : current.revision());
        } catch (VaultService.VaultException e) {
            throw translate(e);
        } catch (IOException e) {
            throw new MemoryDocumentException(500, e.getMessage());
        }
        return view(memoryPath(path), true);
    }

    @Override
    public void delete(Long userId, String spaceId, String path, long expectedRevision) {
        if (!local(spaceId)) {
            remote.delete(userId, spaceId, path, expectedRevision);
            return;
        }
        String rel = FOLDER + memoryPath(path);
        try {
            VaultService.NoteView current = readOrNull(rel);
            if (current == null) throw new MemoryDocumentException(404, LangText.of("记忆文档不存在", "Memory document not found"));
            if (shortRevision(current.revision()) != expectedRevision) {
                throw new MemoryDocumentException(409, LangText.of("记忆已被修改，请重新读取后再删", "Memory changed; read it again before deleting"));
            }
            vault.delete(rel);
        } catch (VaultService.VaultException e) {
            throw translate(e);
        } catch (IOException e) {
            throw new MemoryDocumentException(500, e.getMessage());
        }
    }

    @Override
    public String download(Long userId, String spaceId, String path) {
        if (!local(spaceId)) return remote.download(userId, spaceId, path);
        return read(userId, spaceId, path).content();
    }

    /**
     * 团队记忆总表（dev-board#1996）：每轮注入上下文的就是它。按 {@code AI Memory/} 里现有的笔记现算
     * （标题 + 一句话摘要），所以任一成员写进去、同步到本机的规矩，下一轮对话就自动出现在每位成员的 AI 上下文里。
     * 文件夹里已有 remember.md 时保留其正文；revision 跟随那个文件（没有时为 0，写入即新建）。
     */
    private MemoryFileView index() {
        MemoryFileView existing = view(MemoryDocumentService.INDEX_PATH, true);
        List<MemoryFileView> topics = new ArrayList<>();
        for (String p : notes()) {
            if (MemoryDocumentService.INDEX_PATH.equals(p)) continue;
            MemoryFileView f = view(p, true);
            if (f != null) topics.add(f);
        }
        String label = LangText.of("团队记忆", "Team Memory");
        String note = LangText.of(
                "> 团队记忆存放在团队知识库的 AI Memory/ 文件夹，全组共享，对本团队每位成员都适用。按其中的规矩办事时，在回答里以 [[笔记名]] 注明出处。\n\n",
                "> Team memory lives in the AI Memory/ folder of the Team Vault and applies to every member of this team. When you follow one of these rules, cite it as [[note]] in your answer.\n\n");
        String content = MemoryDocumentService.indexFor(label, existing == null ? null : existing.content(), topics);
        if (existing == null && !topics.isEmpty()) content = content.replaceFirst("\n\n", "\n\n" + java.util.regex.Matcher.quoteReplacement(note));
        return new MemoryFileView(MemoryDocumentService.INDEX_PATH, label, content,
                existing == null ? 0 : existing.revision(), existing == null ? LocalDateTime.now() : existing.updatedAt(),
                existing == null || existing.writable());
    }

    // ---------------------------------------------------------------- 小工具

    private List<String> notes() {
        try {
            List<String> out = new ArrayList<>();
            for (VaultService.Entry e : vault.tree()) {
                if (!e.dir() && e.path().startsWith(FOLDER) && e.path().toLowerCase(Locale.ROOT).endsWith(".md")) {
                    out.add(e.path().substring(FOLDER.length()));
                }
            }
            return out;
        } catch (IOException e) {
            throw new MemoryDocumentException(500, e.getMessage());
        }
    }

    private MemoryFileView view(String memoryPath, boolean withContent) {
        String rel = FOLDER + memoryPath;
        VaultService.NoteView n;
        try {
            n = readOrNull(rel);
        } catch (IOException e) {
            return null;
        }
        if (n == null || aiMarks.current().blocks(n)) return null; // memory is what the AI reads; the note itself stays in the vault
        Matcher m = HEADING.matcher(n.content());
        String title = m.find() ? m.group(1) : memoryPath.replaceAll("\\.md$", "");
        LocalDateTime updated = LocalDateTime.ofInstant(Instant.now(), ZoneId.systemDefault());
        try {
            updated = LocalDateTime.ofInstant(java.nio.file.Files.getLastModifiedTime(vault.root().resolve(rel)).toInstant(), ZoneId.systemDefault());
        } catch (IOException | RuntimeException ignored) {
            // 取不到修改时间就用现在
        }
        boolean writable = !n.readOnly();
        return new MemoryFileView(memoryPath, title, withContent ? n.content() : null, shortRevision(n.revision()), updated, writable);
    }

    private VaultService.NoteView readOrNull(String rel) throws IOException {
        try {
            return vault.read(rel);
        } catch (VaultService.VaultException e) {
            if ("not_found".equals(e.code())) return null;
            throw e;
        }
    }

    private static String memoryPath(String path) {
        String p = path == null ? "" : path.trim().replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        if (p.isEmpty() || !p.toLowerCase(Locale.ROOT).endsWith(".md")) {
            throw new MemoryDocumentException(400, LangText.of("记忆路径不合法", "Invalid memory path"));
        }
        return p;
    }

    static long shortRevision(String hash) {
        return hash == null ? 0 : Long.parseLong(hash.substring(0, 15), 16);
    }

    private static MemoryDocumentException translate(VaultService.VaultException e) {
        return switch (e.code()) {
            case "folder_locked" -> new MemoryDocumentException(403, LangText.of("团队记忆已被管理员锁定", "Team memory is locked by an admin"));
            case "conflict" -> new MemoryDocumentException(409, LangText.of("记忆已被修改，请重新读取后再写", "Memory changed; read it again before writing"));
            case "not_found" -> new MemoryDocumentException(404, LangText.of("记忆文档不存在", "Memory document not found"));
            default -> new MemoryDocumentException(400, LangText.of("记忆路径或内容不合法", "Invalid memory path or content"));
        };
    }
}
