// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.memory;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Text from the other side is written to the log as one short line that cannot reorder what is shown around it. */
class MemoryRemoteTextTest {

    private static final int CAP = MemoryRepoService.REMOTE_MESSAGE_CHARS;

    @Test
    void aLongTextIsCutToTheCapIncludingTheEllipsis() {
        String line = MemoryRepoService.oneLine("y".repeat(5000));
        assertEquals(CAP, line.length(), line);
        assertTrue(line.endsWith("…"), line);
    }

    @Test
    void aTextOfExactlyTheCapIsKeptWhole() {
        String text = "y".repeat(CAP);
        assertEquals(text, MemoryRepoService.oneLine(text));
    }

    @Test
    void aCutNeverSplitsASurrogatePair() {
        for (int lead = 0; lead < 4; lead++) {
            String line = MemoryRepoService.oneLine("a".repeat(lead) + "😀".repeat(CAP));
            assertTrue(line.length() <= CAP, "length " + line.length());
            assertTrue(line.endsWith("…"), line);
            String kept = line.substring(0, line.length() - 1);
            assertTrue(kept.codePoints().noneMatch(c -> c >= 0xD800 && c <= 0xDFFF), "lead " + lead);
        }
    }

    @Test
    void bidiControlsAreTakenOut() {
        String bidi = "\u200E\u200F\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069\u061C";
        String line = MemoryRepoService.oneLine("project/" + bidi + "note" + bidi + ".md");
        assertEquals("project/note.md", line);
    }

    /** A remote whose reason holds nothing readable adds no empty brackets. */
    @Test
    void aReasonWithNothingReadableAddsNoBrackets(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        MemoryRealm realm = MemoryRealm.project(1);
        com.checkba.version.BareHub.init(tmp.resolve("hub.git"));
        String url = GuardedHub.url(tmp.resolve("hub.git"), realm, (pack, commands) -> commands.forEach(cmd ->
                cmd.setResult(org.eclipse.jgit.transport.ReceiveCommand.Result.REJECTED_OTHER_REASON, "\u202E\u001B")));
        MemorySyncTestMachine m = new MemorySyncTestMachine(tmp.resolve("m"), url, realm);
        m.addEntry("project", "合同", "普通的一条").setUid(java.util.UUID.randomUUID().toString());
        m.syncNow();
        MemoryRepoService.PushOutcome out = m.repo.pushToRemote(realm.repoKey(), url, null, null);
        assertTrue(out.rejected(), out.message());
        assertTrue(!out.message().contains("()") && !out.message().contains("("), out.message());
    }
}
