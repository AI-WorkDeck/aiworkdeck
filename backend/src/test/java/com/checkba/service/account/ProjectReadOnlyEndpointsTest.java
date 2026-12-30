// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Nothing but reading and cleaning up goes on in a project without an owner (dev-board#2715). ProjectWriteGate stops
 * new rows whoever asks; a change or a removal depends on the endpoint asking for more than the right to read. This
 * lists every POST/PUT/PATCH/DELETE endpoint that asks only for that, each with the reason it is right. A new one
 * fails here until it asks for the right to change ({@code hasWritePermission}, {@code requireActiveOwner}) or is
 * added with its reason.
 */
class ProjectReadOnlyEndpointsTest {
    private static final String READS = "only reads, or answers without keeping anything";
    private static final String OWN = "keeps the caller's own record, not the project's";
    private static final String NEW_ROWS = "only adds rows, which ProjectWriteGate refuses";
    private static final String CLEANING = "cleaning up goes on; the right to remove is checked by role";
    private static final String SERVICE = "the service it calls asks for the right to change";

    private static final String REMOTE = "passed on to the matter library, which decides who may";

    private static final Map<String, String> READ_ONLY = new TreeMap<>(Map.ofEntries(
            Map.entry("ActivityLogController.logActivity", OWN),
            Map.entry("CloudController.check", READS),
            Map.entry("CloudController.claimOwnership", REMOTE),
            Map.entry("CloudController.answerHandover", REMOTE),
            Map.entry("DdController.uploadFile", SERVICE),
            Map.entry("DdController.addComment", SERVICE),
            Map.entry("DdController.submit", SERVICE),
            Map.entry("DdController.explain", SERVICE),
            Map.entry("DdController.appeal", SERVICE),
            Map.entry("LitigationVisualController.kickoff", READS),
            Map.entry("MeetingRecordingController.minutesPrompt", READS),
            Map.entry("PluginDocController.get", READS),
            Map.entry("ProjectFileController.updateAiAccess", SERVICE),
            // puts the label of the stored file into the PDF sent with the request and returns it; saves no file and no row
            Map.entry("ProjectFileController.labelExportedPdf", READS),
            Map.entry("ProjectFileController.delete", CLEANING),
            Map.entry("ProjectFileController.batchDelete", CLEANING),
            Map.entry("ProjectFileController.permDelete", CLEANING),
            Map.entry("SearchController.search", READS),
            Map.entry("TagController.createTag", NEW_ROWS),
            Map.entry("VaultController.importPreview", READS),
            Map.entry("VaultController.importFile", OWN),
            Map.entry("WebFavoriteController.createProjectFavorite", NEW_ROWS),
            Map.entry("AddinGitLinkController.create", OWN),
            Map.entry("ConversationIssuanceController.issue", OWN),
            Map.entry("InternalRefController.read", READS),
            Map.entry("TabularCollabController.addComment", NEW_ROWS),
            Map.entry("TabularCollabController.resolveComment", SERVICE),
            Map.entry("MatterArchiveController.exportArchive", READS),
            Map.entry("MatterArchiveController.verifyArchive", READS),
            Map.entry("CollabEventController.report", READS)
    ));

    private static final Pattern MAPPED = Pattern.compile("@(Post|Put|Delete|Patch)Mapping|RequestMethod\\.(POST|PUT|DELETE|PATCH)");
    private static final Pattern READ = Pattern.compile("\\b(requireMember|requireNonClientMember|hasReadPermission|requireProject|requireProjectAccess|requireRead\\w*|requireAccess|canRead)\\s*\\("
            + "|\\b(?:\\w*[gG]ate\\.require\\w*|handle)\\([^;{]*?,\\s*false\\b");
    private static final Pattern CHANGE = Pattern.compile("\\b(hasWritePermission|requireActiveOwner|hasActiveOwner|requireWrit\\w*|canWrite|requireManag\\w*|canManage\\w*|requireAdmin\\w*|hasAdminPermission|requireOwner\\w*)\\s*\\("
            + "|\\b(?:\\w*[gG]ate\\.require\\w*|handle)\\([^;{]*?,\\s*true\\b");
    private static final Pattern MEMBER = Pattern.compile("(?m)^    (?! )(?:(?:public|private|protected|static|final|synchronized)\\s+)*(?:<[^>]+>\\s+)?[\\w<>\\[\\],.? ]+?\\s+(\\w+)\\s*\\(");
    private static final Pattern OWN_CALL = Pattern.compile("(?<![.\\w])(\\w+)\\s*\\(");

    @Test
    void everyEndpointThatChangesAProjectAsksForMoreThanReading() throws IOException {
        Set<String> found = new TreeSet<>();
        int[] endpoints = {0};
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file);
                if (source.contains("@RestController") || source.contains("@Controller")) scan(file, source, found, endpoints);
            }
        }
        assertTrue(endpoints[0] > 500, "the scan no longer sees the endpoints: " + endpoints[0]);
        Set<String> unexplained = new TreeSet<>(found), stale = new TreeSet<>(READ_ONLY.keySet());
        unexplained.removeAll(READ_ONLY.keySet());
        stale.removeAll(found);
        assertEquals(Set.of(), unexplained, "asks only for the right to read; ask for the right to change, or add it with the reason");
        assertEquals(Set.of(), stale, "no longer asks only for the right to read; take it off the list");
    }

    /** The endpoint together with the methods of its own class that it uses, where the check often is. */
    private static void scan(Path file, String source, Set<String> found, int[] endpoints) {
        record Member(String name, String before, String body) {}
        List<Member> members = new ArrayList<>();
        Matcher m = MEMBER.matcher(source);
        while (m.find()) {
            int open = source.indexOf('{', closing(source, m.end() - 1, '(', ')'));
            int end = source.indexOf(';', closing(source, m.end() - 1, '(', ')'));
            if (open < 0 || end >= 0 && end < open) continue;
            members.add(new Member(m.group(1), source.substring(Math.max(0, source.lastIndexOf("\n\n", m.start())), m.start()),
                    source.substring(open, closing(source, open, '{', '}') + 1)));
        }
        Map<String, List<String>> bodies = new HashMap<>();
        members.forEach(x -> bodies.computeIfAbsent(x.name(), k -> new ArrayList<>()).add(x.body()));
        for (Member endpoint : members) {
            if (!MAPPED.matcher(endpoint.before()).find()) continue;
            endpoints[0]++;
            StringBuilder all = new StringBuilder(endpoint.body());
            Set<String> seen = new HashSet<>(Set.of(endpoint.name()));
            Deque<String> todo = new ArrayDeque<>(List.of(endpoint.body()));
            while (!todo.isEmpty()) {
                Matcher calls = OWN_CALL.matcher(todo.pop());
                while (calls.find()) {
                    if (!bodies.containsKey(calls.group(1)) || !seen.add(calls.group(1))) continue;
                    for (String body : bodies.get(calls.group(1))) { all.append(body); todo.add(body); }
                }
            }
            if (READ.matcher(all).find() && !CHANGE.matcher(all).find())
                found.add(file.getFileName().toString().replace(".java", "") + "." + endpoint.name());
        }
    }

    private static int closing(String s, int from, char open, char close) {
        int depth = 0;
        for (int i = from; i < s.length(); i++) {
            if (s.charAt(i) == open) depth++;
            else if (s.charAt(i) == close && --depth == 0) return i;
        }
        return s.length() - 1;
    }
}
