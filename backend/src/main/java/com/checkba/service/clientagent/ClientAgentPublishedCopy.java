// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * What this computer last published for one assistant (dev-board#3010): paths and fingerprints only, no note text.
 * Kept on this computer, to tell the lawyer that the notes have moved on while clients still see the old copy.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ClientAgentPublishedCopy(String vault, long version, String publishedAt, List<String> folders, Map<String, String> notes, Set<String> unreadable) {

    public ClientAgentPublishedCopy { if (unreadable == null) unreadable = Set.of(); }

    /** The case library answers with its clock's precision first and its database's later: the same moment, rounded. */
    private static final Duration ROUNDING = Duration.ofSeconds(1);

    /**
     * {@code blocked}: published notes since kept from AI; {@code updates}: every other difference, a rename being one;
     * {@code unreadable}: notes that cannot be read right now, so nobody can tell whether they changed.
     */
    public record Changes(int updates, int blocked, int unreadable) {
        /** Certain: the notes are as published. */
        @JsonIgnore public boolean none() { return !found() && unreadable == 0; }
        @JsonIgnore public boolean found() { return updates > 0 || blocked > 0; }
    }

    static ClientAgentPublishedCopy of(String vault, long version, String publishedAt, List<String> folders, ClientAgentBuilderService.Snapshot snap) {
        return new ClientAgentPublishedCopy(vault, version, publishedAt, folders, fingerprints(snap), snap.unreadable());
    }

    /**
     * False when someone published since, from another computer or another account. The version number tells; the time only
     * rules out an assistant deleted and published anew elsewhere, whose numbers start at 1 again.
     */
    boolean isVersion(long otherVersion, String other) {
        if (version <= 0 || version != otherVersion) return false;
        try { return Duration.between(Instant.parse(publishedAt), Instant.parse(other)).abs().compareTo(ROUNDING) <= 0; }
        catch (RuntimeException unknown) { return false; }
    }

    /** Compared with what publishing now would send. Notes already unreadable then are nothing new. */
    Changes changes(ClientAgentBuilderService.Snapshot now) {
        Map<String, String> current = fingerprints(now);
        Set<String> blockedTexts = new HashSet<>(now.blocked().values());
        List<String> gone = new ArrayList<>();
        int updates = 0, blocked = 0;
        for (Map.Entry<String, String> note : notes.entrySet()) {
            String path = note.getKey(), text = current.remove(path);
            if (now.blocked().containsKey(path) || (text == null && blockedTexts.contains(note.getValue()))) blocked++;
            else if (text == null) { if (!now.unreadable().contains(path)) gone.add(note.getValue()); }
            else if (!text.equals(note.getValue())) updates++;
        }
        // What is left in current was not published under that path: a renamed or moved note, or a new one.
        List<String> added = new ArrayList<>(current.values());
        for (String text : gone) { added.remove(text); updates++; }
        int unknown = (int) now.unreadable().stream().filter(p -> notes.containsKey(p) || !unreadable.contains(p)).count();
        return new Changes(updates + added.size(), blocked, unknown);
    }

    private static Map<String, String> fingerprints(ClientAgentBuilderService.Snapshot snap) {
        Map<String, String> out = new LinkedHashMap<>();
        for (ClientAgentKnowledge.Doc d : snap.docs()) out.put(d.path(), fingerprint(d.content()));
        return out;
    }

    /** Line endings do not count: syncing between Windows and macOS may rewrite them. */
    static String fingerprint(String raw) {
        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)), 0, 16); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
