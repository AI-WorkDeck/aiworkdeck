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
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Desktop half of the client Q&A agent (dev-board#1896, phase B1): the lawyer's draft, the vault folders to pick
 * from, the test chat (run here, on the lawyer's own account) and publishing a snapshot of the selected notes to the
 * case server, which hosts the agent for invited clients.
 */
@Service
public class ClientAgentBuilderService {

    static final String DRAFT_KEY = "clientAgent.draft.";
    static final String PUBLISHED_KEY = "clientAgent.published.";
    static final String REMINDER_KEY = "clientAgent.updateReminder.";

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ClientAgentBuilderService.class);

    private final VaultService vault;
    private final VaultAiMarks aiMarks;
    private final SystemSettingService settings;
    private final ProjectMemberService permissions;
    private final CloudSyncService cloud;
    private final ClientAgentRunner runner;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<Long, Compared> compared = new ConcurrentHashMap<>();

    public ClientAgentBuilderService(VaultService vault, VaultAiMarks aiMarks, SystemSettingService settings, ProjectMemberService permissions,
                                     CloudSyncService cloud, ClientAgentRunner runner) {
        this.vault = vault; this.aiMarks = aiMarks; this.settings = settings; this.permissions = permissions; this.cloud = cloud; this.runner = runner;
    }

    /** {@code blocked}: notes kept from AI, path to fingerprint; {@code unreadable}: paths that could not be read just now. */
    public record Snapshot(List<ClientAgentKnowledge.Doc> docs, int skipped, long chars, Map<String, String> blocked, Set<String> unreadable) {}

    /** The last comparison, reused while the published copy, the AI marks and the files on disk are the same. */
    private record Compared(List<Object> of, ClientAgentPublishedCopy.Changes changes) {}

    /** When the lawyer was first told, and about how many published notes that are now kept from AI. */
    public record Reminder(String since, int blocked, String readAt) {}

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
        Map<String, String> blocked = new HashMap<>();
        Set<String> unreadable = new HashSet<>();
        if (folders.isEmpty()) return new Snapshot(out, 0, 0, blocked, unreadable);
        VaultAiMarks.Marks marks = aiMarks.current();
        for (VaultService.Entry e : notesIn(folders)) {
            VaultService.NoteView note;
            try { note = vault.read(e.path()); } catch (IOException | RuntimeException ex) { skipped++; unreadable.add(e.path()); continue; }
            String content = note.content() == null ? "" : note.content();
            if (marks.blocks(note)) { skipped++; blocked.put(e.path(), ClientAgentPublishedCopy.fingerprint(content)); continue; }
            if (out.size() >= ClientAgentKnowledge.MAX_DOCS || chars + content.length() > ClientAgentKnowledge.MAX_TOTAL_CHARS) { skipped++; continue; }
            out.add(new ClientAgentKnowledge.Doc(e.path(), content));
            chars += content.length();
        }
        return new Snapshot(out, skipped, chars, blocked, unreadable);
    }

    private List<VaultService.Entry> notesIn(List<String> folders) throws IOException {
        return vault.tree().stream().filter(e -> !e.dir() && isNote(e.path()) && folders.stream().anyMatch(f -> e.path().startsWith(f + "/"))).toList();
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
        CloudSyncService.RawResponse r = cloud.proxyClientAgent(projectId, "PUT", "", body);
        if (r.status() == 200) rememberPublished(projectId, def, snap, r);
        return r;
    }

    public CloudSyncService.RawResponse delete(Long projectId) {
        CloudSyncService.RawResponse r = cloud.proxyClientAgent(projectId, "DELETE", "", null);
        if (r.status() == 200) forgetPublished(projectId);
        return r;
    }

    // ------------------------------------------------------- updates since publishing (dev-board#3010)

    /** Published already: whatever goes wrong here only costs the reminder, never the lawyer's publishing. */
    private void rememberPublished(Long projectId, ClientAgentDefinition def, Snapshot snap, CloudSyncService.RawResponse r) {
        try {
            forgetPublished(projectId);
            String at = Objects.toString(asMap(json.readValue(r.body(), new TypeReference<Map<String, Object>>() {}).get("data")).get("publishedAt"), "");
            Path root = vault.rootIfPresent();
            if (at.isEmpty() || root == null) return;
            settings.set(PUBLISHED_KEY + projectId, json.writeValueAsString(ClientAgentPublishedCopy.of(root.toString(), at, def.folders(), snap)));
        } catch (IOException | RuntimeException e) { log.warn("client agent: published copy of project {} not remembered: {}", projectId, e.toString()); }
    }

    private void forgetPublished(Long projectId) {
        settings.remove(PUBLISHED_KEY + projectId);
        settings.remove(REMINDER_KEY + projectId);
        compared.remove(projectId);
    }

    /**
     * What changed in the notes since {@code publishedAt}, the version clients see now; null when this computer cannot
     * tell: it did not publish that version, or another vault is open.
     */
    public ClientAgentPublishedCopy.Changes changesSince(Long projectId, String publishedAt) throws IOException {
        ClientAgentPublishedCopy copy = published(projectId);
        return copy == null || !copy.isVersion(publishedAt) ? null : changes(projectId, copy);
    }

    /** Same, for the version this computer published last; the caller still has to ask whether clients see that one. */
    public ClientAgentPublishedCopy.Changes changesSinceMyVersion(Long projectId) throws IOException {
        ClientAgentPublishedCopy copy = published(projectId);
        return copy == null ? null : changes(projectId, copy);
    }

    private ClientAgentPublishedCopy published(Long projectId) {
        return stored(PUBLISHED_KEY + projectId, ClientAgentPublishedCopy.class);
    }

    private ClientAgentPublishedCopy.Changes changes(Long projectId, ClientAgentPublishedCopy copy) throws IOException {
        Path root = vault.rootIfPresent();
        if (root == null || !root.toString().equals(copy.vault())) return null;
        List<Object> of = List.of(copy, aiMarks.current(), notesIn(copy.folders()));
        Compared last = compared.get(projectId);
        if (last != null && last.of().equals(of)) return last.changes();
        Snapshot now = snapshot(ClientAgentDefinition.from(Map.of("folders", copy.folders())));
        ClientAgentPublishedCopy.Changes changes = copy.changes(now);
        if (now.unreadable().isEmpty()) compared.put(projectId, new Compared(of, changes));
        return changes;
    }

    /** One reminder per assistant; it turns unread again only when more published notes are now kept from AI. */
    public synchronized Reminder remind(Long projectId, ClientAgentPublishedCopy.Changes changes) throws IOException {
        Reminder before = stored(REMINDER_KEY + projectId, Reminder.class);
        if (before != null && before.blocked() == changes.blocked()) return before;
        Reminder now = before == null || changes.blocked() > before.blocked()
                ? new Reminder(Instant.now().toString(), changes.blocked(), null)
                : new Reminder(before.since(), changes.blocked(), before.readAt());
        settings.set(REMINDER_KEY + projectId, json.writeValueAsString(now));
        return now;
    }

    public synchronized void reminderRead(Long projectId) throws IOException {
        Reminder r = stored(REMINDER_KEY + projectId, Reminder.class);
        if (r != null && r.readAt() == null) settings.set(REMINDER_KEY + projectId, json.writeValueAsString(new Reminder(r.since(), r.blocked(), Instant.now().toString())));
    }

    /** The notes are as published again. */
    public synchronized void reminderOver(Long projectId) {
        if (stored(REMINDER_KEY + projectId, Reminder.class) != null) settings.remove(REMINDER_KEY + projectId);
    }

    private <T> T stored(String key, Class<T> type) {
        String raw = settings.get(key, "");
        if (raw == null || raw.isBlank()) return null;
        try { return json.readValue(raw, type); } catch (IOException e) { return null; }
    }

    public boolean linked(Long projectId) { return cloud.hasRemoteBinding(projectId); }

    public CloudSyncService.RawResponse remote(Long projectId, String method, String suffix, Map<String, Object> body) throws IOException {
        return cloud.proxyClientAgent(projectId, method, suffix, body == null ? null : json.writeValueAsBytes(body));
    }

    static boolean isNote(String path) { return path != null && path.toLowerCase(Locale.ROOT).endsWith(".md"); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) { return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of(); }
}
