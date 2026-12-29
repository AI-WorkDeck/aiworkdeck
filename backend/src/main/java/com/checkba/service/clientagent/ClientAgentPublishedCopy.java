// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * What this computer last published for one assistant (dev-board#3010): paths and fingerprints only, no note text.
 * {@code library} is the address of the case library it was published to, null when it was not recorded.
 * {@code agentId} is the assistant's own number in that case library, 0 when it was not told.
 * Kept on this computer, to tell the lawyer that the notes have moved on while clients still see the old copy.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ClientAgentPublishedCopy(String vault, String library, long agentId, long version, List<String> folders, Map<String, String> notes, Set<String> unreadable) {

    public ClientAgentPublishedCopy { if (unreadable == null) unreadable = Set.of(); }

    /**
     * {@code blocked}: published notes since kept from AI, or from cloud AI only (dev-board#3009); {@code updates}: every other difference, a rename being one;
     * {@code unreadable}: notes that cannot be read right now, so nobody can tell whether they changed.
     */
    public record Changes(int updates, int blocked, int unreadable) {
        /** Certain: the notes are as published. */
        @JsonIgnore public boolean none() { return !found() && unreadable == 0; }
        @JsonIgnore public boolean found() { return updates > 0 || blocked > 0; }
    }

    static ClientAgentPublishedCopy of(String vault, String library, long agentId, long version, List<String> folders, ClientAgentBuilderService.Snapshot snap) {
        return new ClientAgentPublishedCopy(vault, library, agentId, version, folders, fingerprints(snap), snap.unreadable());
    }

    /** Every case library numbers its assistants from 1, so the numbers mean something only within the same one. */
    boolean isIn(String otherLibrary) { return library != null && library.equals(otherLibrary); }

    /**
     * False when someone published since, from another computer or another account. An assistant deleted and published anew
     * starts at version 1 again but has another number. A number that is missing on either side proves nothing.
     */
    boolean isVersion(long otherAgentId, long otherVersion) {
        return agentId > 0 && version > 0 && agentId == otherAgentId && version == otherVersion;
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
