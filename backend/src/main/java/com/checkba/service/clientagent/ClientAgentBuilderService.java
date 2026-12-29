// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.vault.VaultAiMarks;
import com.checkba.service.vault.VaultService;
import com.checkba.version.CloudSyncService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;

/**
 * Desktop half of the client Q&A agent (dev-board#1896, phase B1): the lawyer's draft, the vault folders to pick
 * from, the test chat (run here, on the lawyer's own account) and publishing a snapshot of the selected notes to the
 * case server, which hosts the agent for invited clients.
 */
@Service
public class ClientAgentBuilderService {

    static final String DRAFT_KEY = "clientAgent.draft.";

    private final VaultService vault;
    private final VaultAiMarks aiMarks;
    private final SystemSettingService settings;
    private final ProjectMemberService permissions;
    private final CloudSyncService cloud;
    private final ClientAgentRunner runner;
    private final ObjectMapper json = new ObjectMapper();

    public ClientAgentBuilderService(VaultService vault, VaultAiMarks aiMarks, SystemSettingService settings, ProjectMemberService permissions,
                                     CloudSyncService cloud, ClientAgentRunner runner) {
        this.vault = vault; this.aiMarks = aiMarks; this.settings = settings; this.permissions = permissions; this.cloud = cloud; this.runner = runner;
    }

    public record Snapshot(List<ClientAgentKnowledge.Doc> docs, int skipped, long chars) {}

    public void requireLawyer(Long projectId, Long userId) {
        if (projectId == null || userId == null || permissions.isClient(projectId, userId) || !permissions.hasWritePermission(projectId, userId))
            throw new ClientAgentService.Forbidden();
    }

    /** Folders of the current vault, with how many notes each holds (subfolders included). */
    public Map<String, Object> folders() throws IOException {
        VaultService.Info info = vault.info(false);
        Map<String, Integer> notes = new TreeMap<>();
        List<VaultService.Entry> tree = vault.tree();
        for (VaultService.Entry e : tree) if (e.dir()) notes.put(e.path(), 0);
        for (VaultService.Entry e : tree) {
            if (e.dir() || !isNote(e.path())) continue;
            for (String folder : notes.keySet()) if (e.path().startsWith(folder + "/")) notes.merge(folder, 1, Integer::sum);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        notes.forEach((path, count) -> rows.add(Map.of("path", path, "notes", count)));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("vaultPath", info.path());
        out.put("scope", info.scope());
        out.put("scopeName", info.scopeName());
        out.put("folders", rows);
        return out;
    }

    /** Markdown notes under the selected folders, in path order, within the publishing caps. */
    public Snapshot snapshot(ClientAgentDefinition def) throws IOException {
        List<String> folders = def.folders();
        List<ClientAgentKnowledge.Doc> out = new ArrayList<>();
        int skipped = 0;
        long chars = 0;
        if (folders.isEmpty()) return new Snapshot(out, 0, 0);
        VaultAiMarks.Marks marks = aiMarks.current();
        refuseLocalAiFolders(folders, marks);
        for (VaultService.Entry e : vault.tree()) {
            if (e.dir() || !isNote(e.path()) || folders.stream().noneMatch(f -> e.path().startsWith(f + "/"))) continue;
            VaultService.NoteView note;
            try { note = vault.read(e.path()); } catch (IOException | RuntimeException unreadable) { skipped++; continue; }
            if (marks.blocks(note)) { skipped++; continue; }
            String content = note.content() == null ? "" : note.content();
            if (out.size() >= ClientAgentKnowledge.MAX_DOCS || chars + content.length() > ClientAgentKnowledge.MAX_TOTAL_CHARS) { skipped++; continue; }
            out.add(new ClientAgentKnowledge.Doc(e.path(), content));
            chars += content.length();
        }
        return new Snapshot(out, skipped, chars);
    }

    /** The assistant always answers with a cloud AI, for the test question too (dev-board#3009). */
    private void refuseLocalAiFolders(List<String> folders, VaultAiMarks.Marks marks) throws IOException {
        if (marks.localOnly().isEmpty()) return;
        String closed = folders.stream().filter(marks.localOnly()::covers).findFirst().orElse(null);
        if (closed == null) closed = vault.tree().stream().map(VaultService.Entry::path)
                .filter(p -> folders.stream().anyMatch(f -> p.startsWith(f + "/")) && marks.localOnly().covers(p)).findFirst().orElse(null);
        if (closed != null) throw new IllegalArgumentException(LangText.of(
                "「" + closed + "」设为“只用本机 AI”，不能用于客户助手。请取消选择后再试。",
                "\"" + closed + "\" is set to local AI only, so a client assistant cannot use it. Leave it out and try again."));
    }

    public Map<String, Object> draft(Long projectId) {
        String raw = settings.get(DRAFT_KEY + projectId, "");
        if (raw == null || raw.isBlank()) return null;
        try { return ClientAgentDefinition.from(json.readValue(raw, new TypeReference<Map<String, Object>>() {})).toMap(); }
        catch (IOException e) { return null; }
    }

    public Map<String, Object> saveDraft(Long projectId, Map<String, Object> raw) throws IOException {
        ClientAgentDefinition def = ClientAgentDefinition.from(raw);
        settings.set(DRAFT_KEY + projectId, json.writeValueAsString(def.toMap()));
        return def.toMap();
    }

    /** One test question, answered here exactly as the case server would, billed to the lawyer's own account. */
    public Map<String, Object> test(Long userId, Map<String, Object> body) throws IOException {
        ClientAgentDefinition def = ClientAgentDefinition.from(asMap(body.get("definition")));
        String question = body.get("question") instanceof String s ? s.strip() : "";
        if (question.isEmpty()) throw new IllegalArgumentException(LangText.of("请输入问题", "Please type a question"));
        if (question.length() > ClientAgentService.MAX_QUESTION_CHARS)
            throw new IllegalArgumentException(LangText.of("问题不能超过 " + ClientAgentService.MAX_QUESTION_CHARS + " 字", "A question can't exceed " + ClientAgentService.MAX_QUESTION_CHARS + " characters"));
        List<ClientAgentPolicy.Turn> history = new ArrayList<>();
        if (body.get("history") instanceof List<?> list) for (Object o : list) {
            if (o instanceof Map<?, ?> m && m.get("question") instanceof String q && m.get("answer") instanceof String a) history.add(new ClientAgentPolicy.Turn(q, a));
        }
        Snapshot snap = snapshot(def);
        ClientAgentPolicy.Result r = runner.answer(userId, def, new ClientAgentKnowledge(snap.docs()),
                ClientAgentKnowledge.titles(snap.docs(), 60), history, question, "client-agent-test");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("outcome", r.outcome().name());
        out.put("answer", r.outcome() == ClientAgentPolicy.Outcome.ANSWERED ? r.answer() : ClientAgentPolicy.escalatedText(def));
        out.put("reason", r.reason() == null ? null : r.reason().name());
        out.put("detail", r.detail());
        out.put("sources", r.sources().stream().map(ClientAgentKnowledge::title).toList());
        out.put("docCount", snap.docs().size());
        return out;
    }

    /** Saves the draft and publishes it with a fresh snapshot of the selected notes. */
    public CloudSyncService.RawResponse publish(Long projectId, Map<String, Object> raw) throws IOException {
        ClientAgentDefinition def = ClientAgentDefinition.from(raw);
        if (def.folders().isEmpty()) throw new IllegalArgumentException(LangText.of("请先选择至少一个知识库文件夹", "Please select at least one vault folder first"));
        saveDraft(projectId, def.toMap());
        Snapshot snap = snapshot(def);
        if (snap.docs().isEmpty()) throw new IllegalArgumentException(LangText.of("所选文件夹里没有笔记", "The selected folders contain no notes"));
        List<Map<String, Object>> docs = snap.docs().stream().map(d -> Map.<String, Object>of("path", d.path(), "content", d.content())).toList();
        byte[] body = json.writeValueAsBytes(Map.of("definition", def.toMap(), "docs", docs));
        return cloud.proxyClientAgent(projectId, "PUT", "", body);
    }

    public boolean linked(Long projectId) { return cloud.hasRemoteBinding(projectId); }

    public CloudSyncService.RawResponse remote(Long projectId, String method, String suffix, Map<String, Object> body) throws IOException {
        return cloud.proxyClientAgent(projectId, method, suffix, body == null ? null : json.writeValueAsBytes(body));
    }

    static boolean isNote(String path) { return path != null && path.toLowerCase(Locale.ROOT).endsWith(".md"); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) { return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of(); }
}
