// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.vault.VaultAiMarks;
import com.checkba.service.vault.VaultService;
import com.checkba.util.LogSafe;
import com.checkba.version.CloudSyncService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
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
    Clock clock = Clock.systemUTC();

    public ClientAgentBuilderService(VaultService vault, VaultAiMarks aiMarks, SystemSettingService settings, ProjectMemberService permissions,
                                     CloudSyncService cloud, ClientAgentRunner runner) {
        this.vault = vault; this.aiMarks = aiMarks; this.settings = settings; this.permissions = permissions; this.cloud = cloud; this.runner = runner;
    }

    /** {@code blocked}: notes kept from AI, path to fingerprint; {@code unreadable}: paths that could not be read just now. */
    public record Snapshot(List<ClientAgentKnowledge.Doc> docs, int skipped, long chars, Map<String, String> blocked, Set<String> unreadable) {}

    /**
     * The last comparison. {@code tree} is compared by identity: the vault hands out a new list after every file event,
     * while size and time can stay the same when the text did not.
     */
    private record Compared(ClientAgentPublishedCopy copy, VaultAiMarks.Marks marks, List<VaultService.Entry> tree, Instant at,
                            ClientAgentPublishedCopy.Changes changes) {}

    /** A file replaced with its old timestamp raises no file event, nor does anything when watching is unavailable: look again after this. */
    static final Duration COMPARE_AGAIN = Duration.ofMinutes(10);

    /** When the lawyer was first told, and what was found then or since. */
    public record Reminder(String since, int updates, int blocked, String readAt) {}

    public void requireLawyer(Long projectId, Long userId) {
        if (projectId == null || userId == null || permissions.isClient(projectId, userId) || !permissions.hasWritePermission(projectId, userId))
            throw new ClientAgentService.Forbidden();
    }

    /** Folders of the current vault, with how many notes each holds (subfolders included). Excludes AI Memory (dev-board#2000). */
    public Map<String, Object> folders() throws IOException {
        VaultService.Info info = vault.info(false);
        Map<String, Integer> notes = new TreeMap<>();
        List<VaultService.Entry> tree = vault.tree();
        for (VaultService.Entry e : tree) {
            if (e.dir() && !ClientAgentDefinition.isInternalMemoryPath(e.path())) notes.put(e.path(), 0);
        }
        for (VaultService.Entry e : tree) {
            if (e.dir() || !isNote(e.path()) || ClientAgentDefinition.isInternalMemoryPath(e.path())) continue;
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

    /**
     * What publishing or testing with {@code def} would send. Any rule that refuses to publish or test belongs here and not
     * in {@link #collect}: notes already published still have to be compared (dev-board#3010).
     */
    public Snapshot snapshot(ClientAgentDefinition def) throws IOException {
        refuseLocalAiFolders(def.folders());
        return collect(def);
    }

    /** Markdown notes under the selected folders, in path order, within the publishing caps. Never reads AI Memory (dev-board#2000). */
    private Snapshot collect(ClientAgentDefinition def) throws IOException {
        List<String> folders = def.folders().stream().filter(f -> !ClientAgentDefinition.isInternalMemoryPath(f)).toList();
        List<ClientAgentKnowledge.Doc> out = new ArrayList<>();
        int skipped = 0;
        long chars = 0;
        Map<String, String> blocked = new HashMap<>();
        Set<String> unreadable = new HashSet<>();
        if (folders.isEmpty()) return new Snapshot(out, 0, 0, blocked, unreadable);
        VaultAiMarks.Marks marks = aiMarks.current();
        long chosen = vault.selectionNumber();
        for (VaultService.Entry e : notesIn(folders)) {
            VaultService.NoteView note;
            try { note = vault.read(e.path()); } catch (IOException | RuntimeException ex) { skipped++; unreadable.add(e.path()); continue; }
            String content = note.content() == null ? "" : note.content();
            if (marks.blocks(note)) { skipped++; blocked.put(e.path(), ClientAgentPublishedCopy.fingerprint(content)); continue; }
            if (out.size() >= ClientAgentKnowledge.MAX_DOCS || chars + content.length() > ClientAgentKnowledge.MAX_TOTAL_CHARS) { skipped++; continue; }
            out.add(new ClientAgentKnowledge.Doc(e.path(), content));
            chars += content.length();
        }
        if (!vault.isSelected(chosen)) throw new IllegalArgumentException(LangText.of("知识库刚换了，请重试", "The knowledge base has just changed; please try again"));
        return new Snapshot(out, skipped, chars, blocked, unreadable);
    }

    private List<VaultService.Entry> notesIn(List<String> folders) throws IOException {
        return vault.tree().stream().filter(e -> !e.dir() && isNote(e.path())
                && !ClientAgentDefinition.isInternalMemoryPath(e.path())
                && folders.stream().anyMatch(f -> e.path().startsWith(f + "/"))).toList();
    }

    /** The assistant always answers with a cloud AI, for the test question too (dev-board#3009). */
    private void refuseLocalAiFolders(List<String> folders) throws IOException {
        VaultAiMarks.Marks marks = aiMarks.current();
        if (marks.localOnly().isEmpty()) return;
        if (marks.localOnly().all()) throw new IllegalArgumentException(LangText.of(
                "知识库的“只用本机 AI”名单读不出，或有文件夹等你确认，现在不能试答或发布。请先到知识库页处理。",
                "The list of folders for local AI only cannot be read, or a folder is waiting for you to confirm, so testing and publishing are not possible now. Please sort this out in the vault first."));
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
        String library = cloud.libraryAddress(projectId);   // before sending: a case moved meanwhile is then unknown, not mistaken
        CloudSyncService.RawResponse r = cloud.proxyClientAgent(projectId, "PUT", "", body);
        if (r.status() == 200) rememberPublished(projectId, library, def, snap, r);
        return r;
    }

    public CloudSyncService.RawResponse delete(Long projectId) {
        CloudSyncService.RawResponse r = cloud.proxyClientAgent(projectId, "DELETE", "", null);
        if (r.status() == 200) forgetPublished(projectId);
        return r;
    }

    // ------------------------------------------------------- updates since publishing (dev-board#3010)

    /** Published already: whatever goes wrong here only costs the reminder, never the lawyer's publishing. */
    private void rememberPublished(Long projectId, String library, ClientAgentDefinition def, Snapshot snap, CloudSyncService.RawResponse r) {
        try {
            forgetPublished(projectId);
            Map<String, Object> agent = asMap(json.readValue(r.body(), new TypeReference<Map<String, Object>>() {}).get("data"));
            Path root = vault.rootIfPresent();
            if (!(agent.get("agentId") instanceof Number agentId) || !(agent.get("version") instanceof Number version) || root == null) return;
            settings.set(PUBLISHED_KEY + projectId, json.writeValueAsString(ClientAgentPublishedCopy.of(root.toString(), library, agentId.longValue(), version.longValue(), def.folders(), snap)));
        } catch (IOException | RuntimeException e) { log.warn("client agent: published copy of project {} not remembered: {}", projectId, LogSafe.why(e)); }
    }

    private void forgetPublished(Long projectId) {
        settings.remove(PUBLISHED_KEY + projectId);
        settings.remove(REMINDER_KEY + projectId);
        compared.remove(projectId);
    }

    /** What this computer keeps for one case; ProjectService deletes it together with the case. */
    public static List<String> settingKeys(Long projectId) {
        return List.of(DRAFT_KEY + projectId, PUBLISHED_KEY + projectId, REMINDER_KEY + projectId);
    }

    @EventListener
    public void onProjectDeleted(ProjectService.ProjectDeletedEvent event) { compared.remove(event.projectId()); }

    /**
     * What changed in the notes since the version clients see now; null when this computer cannot tell: it did not publish
     * that version, another vault is open, or the case is in another case library now.
     */
    public ClientAgentPublishedCopy.Changes changesSince(Long projectId, long agentId, long version) throws IOException {
        return isMyVersion(projectId, agentId, version) ? changesSinceMyVersion(projectId) : null;
    }

    public boolean isMyVersion(Long projectId, long agentId, long version) {
        ClientAgentPublishedCopy copy = published(projectId);
        return copy != null && copy.isVersion(agentId, version);
    }

    /** Same, for the version this computer published last; the caller still has to ask whether clients see that one. */
    public ClientAgentPublishedCopy.Changes changesSinceMyVersion(Long projectId) throws IOException {
        ClientAgentPublishedCopy copy = published(projectId);
        return copy == null ? null : changes(projectId, copy);
    }

    /** Null as well when it went to another case library than the one the case is in now, or when nobody recorded which. */
    private ClientAgentPublishedCopy published(Long projectId) {
        ClientAgentPublishedCopy copy = stored(PUBLISHED_KEY + projectId, ClientAgentPublishedCopy.class);
        return copy != null && copy.isIn(cloud.libraryAddress(projectId)) ? copy : null;
    }

    private ClientAgentPublishedCopy.Changes changes(Long projectId, ClientAgentPublishedCopy copy) throws IOException {
        Path root = vault.rootIfPresent();
        if (root == null || !root.toString().equals(copy.vault())) return null;
        List<VaultService.Entry> tree = vault.tree();
        VaultAiMarks.Marks marks = aiMarks.current();
        Instant at = clock.instant();
        Compared last = compared.get(projectId);
        if (last != null && last.tree() == tree && last.copy().equals(copy) && last.marks().equals(marks)
                && at.isBefore(last.at().plus(COMPARE_AGAIN))) return last.changes();
        ClientAgentPublishedCopy.Changes changes = copy.changes(collect(ClientAgentDefinition.from(Map.of("folders", copy.folders()))));
        if (changes.unreadable() == 0) { compared.put(projectId, new Compared(copy, marks, tree, at, changes)); return changes; }
        // What was found before may be in the notes that cannot be read now: it stands until they can be.
        Reminder told = stored(REMINDER_KEY + projectId, Reminder.class);
        return told == null ? changes : new ClientAgentPublishedCopy.Changes(Math.max(told.updates(), changes.updates()),
                Math.max(told.blocked(), changes.blocked()), changes.unreadable());
    }

    /** One reminder per assistant, null when nothing certain was found; it turns unread again only when more published notes are now kept from AI. */
    public synchronized Reminder remind(Long projectId, ClientAgentPublishedCopy.Changes changes) throws IOException {
        Reminder before = stored(REMINDER_KEY + projectId, Reminder.class);
        if (!changes.found() || (before != null && before.blocked() == changes.blocked() && before.updates() == changes.updates())) return before;
        Reminder now = before == null || changes.blocked() > before.blocked()
                ? new Reminder(Instant.now().toString(), changes.updates(), changes.blocked(), null)
                : new Reminder(before.since(), changes.updates(), changes.blocked(), before.readAt());
        settings.set(REMINDER_KEY + projectId, json.writeValueAsString(now));
        return now;
    }

    public synchronized void reminderRead(Long projectId) throws IOException {
        Reminder r = stored(REMINDER_KEY + projectId, Reminder.class);
        if (r != null && r.readAt() == null) settings.set(REMINDER_KEY + projectId, json.writeValueAsString(new Reminder(r.since(), r.updates(), r.blocked(), Instant.now().toString())));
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
