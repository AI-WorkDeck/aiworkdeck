// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.transport.ReceivePack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** A conversation note the repository never held, known only to the server's database. */
class MemoryReceiveGuardRecordedTest {

    private static final String NOTE = "6a5b4c3d-2e1f-4a0b-9c8d-7e6f5a4b3c2d";
    private static final String INDEX = "9e8d7c6b-5a4f-4e3d-8c2b-1a0f9e8d7c6b";

    @TempDir Path dir;

    private static String index(String line) {
        return "---\nuid: " + INDEX + "\nscope: project\n---\n\n# 项目\n\n<!-- memory-topics:start -->\n"
                + line + "<!-- memory-topics:end -->\n";
    }

    private ObjectId commit(Git git, String text) throws Exception {
        Path file = dir.resolve("project/" + INDEX + ".md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        git.add().addFilepattern("project/" + INDEX + ".md").call();
        return git.commit().setMessage("记忆更新").setAuthor("t", "t@example.invalid")
                .setCommitter("t", "t@example.invalid").call().getId();
    }

    @Test
    void anIndexLineForANoteTheDatabaseKeepsPrivateIsTurnedAway() throws Exception {
        try (Git git = Git.init().setDirectory(dir.toFile()).setInitialBranch("master").call()) {
            ObjectId library = commit(git, index(""));
            ObjectId tip = commit(git, index("- [底价](legacy/" + NOTE + ".md) — 客户的底价是九千万\n"));
            var back = git.getRepository().updateRef("refs/heads/master");
            back.setNewObjectId(library);
            back.setForceUpdate(true);
            back.forceUpdate();

            assertNull(MemoryReceiveGuard.privateChange(git.getRepository(), tip, List.of(library)),
                    "without the database the id means nothing");
            assertNotNull(MemoryReceiveGuard.privateChange(git.getRepository(), tip, List.of(library), Set.of(NOTE)));

            ReceiveCommand cmd = new ReceiveCommand(library, tip, "refs/heads/master");
            MemoryReceiveGuard.preReceive(new MemoryRealm(MemoryRealm.Kind.PROJECT, 7L), () -> Set.of(NOTE))
                    .onPreReceive(new ReceivePack(git.getRepository()), List.of(cmd));
            assertEquals(ReceiveCommand.Result.REJECTED_OTHER_REASON, cmd.getResult());
        }
    }
}
