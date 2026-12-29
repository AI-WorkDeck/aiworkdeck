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
public record ClientAgentPublishedCopy(String vault, String publishedAt, List<String> folders, Map<String, String> notes) {

    /** The case library answers with its clock's precision first and its database's later: the same moment, rounded. */
    private static final Duration ROUNDING = Duration.ofSeconds(1);

    /** {@code blocked}: published notes since kept from AI; {@code updates}: every other difference, a rename being one. */
    public record Changes(int updates, int blocked) {
        @JsonIgnore public boolean none() { return updates == 0 && blocked == 0; }
    }

    static ClientAgentPublishedCopy of(String vault, String publishedAt, List<String> folders, ClientAgentBuilderService.Snapshot snap) {
        return new ClientAgentPublishedCopy(vault, publishedAt, folders, fingerprints(snap));
    }

    /** False when someone published since, from another computer or another account. */
    boolean isVersion(String other) {
        try { return Duration.between(Instant.parse(publishedAt), Instant.parse(other)).abs().compareTo(ROUNDING) <= 0; }
        catch (RuntimeException unknown) { return false; }
    }

    /** Compared with what publishing now would send. A note that cannot be read right now counts as unchanged. */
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
        return new Changes(updates + added.size(), blocked);
    }

    private static Map<String, String> fingerprints(ClientAgentBuilderService.Snapshot snap) {
        Map<String, String> out = new LinkedHashMap<>();
        for (ClientAgentKnowledge.Doc d : snap.docs()) out.put(d.path(), fingerprint(d.content()));
        return out;
    }

    static String fingerprint(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)), 0, 16); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
