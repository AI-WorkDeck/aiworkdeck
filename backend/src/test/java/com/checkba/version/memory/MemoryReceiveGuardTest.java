// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import com.checkba.service.AppLanguageScope;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.transport.ReceivePack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What the shared memory repository of a matter turns away. The library already holds what earlier versions pushed;
 * each test makes the new commits of one push and asks the receive check about them.
 */
class MemoryReceiveGuardTest {

    private static final String NOTE = "0b1e3c52-6a8e-4f0e-9d7a-2f1c5e8b9a01";
    private static final String OTHER = "4c7d2a19-3e5b-4a6c-8f9d-1b2e3c4d5e6f";
    private static final String INDEX = "9e8d7c6b-5a4f-4e3d-8c2b-1a0f9e8d7c6b";
    private static final String TOPIC = "1f2e3d4c-5b6a-4978-8a9b-0c1d2e3f4a5b";
    private static final MemoryRealm REALM = new MemoryRealm(MemoryRealm.Kind.PROJECT, 7L);

    @TempDir Path dir;
    private Git git;
    private Repository repo;
    private String found;

    @BeforeEach
    void setUp() throws Exception {
        git = Git.init().setDirectory(dir.toFile()).setInitialBranch("master").call();
        repo = git.getRepository();
    }

    @AfterEach
    void tearDown() {
        git.close();
    }

    private static String note(String uid, String scope, String body) {
        return "---\nuid: " + uid + "\nscope: " + scope + "\nmemoryType: fact\n---\n\n" + body + "\n";
    }

    private static String index(String... lines) {
        return "---\nuid: " + INDEX + "\nscope: project\n---\n\n# 项目\n\n<!-- memory-topics:start -->\n"
                + String.join("\n", lines) + (lines.length == 0 ? "" : "\n") + "<!-- memory-topics:end -->\n";
    }

    private static final String PRIVATE_TEXT = "客户的底价是九千万";
    private static final String TOPIC_LINE = "- [合同](legacy/" + TOPIC + ".md) — 普通的一条";

    private void write(String path, String text) throws Exception {
        Path file = dir.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
        git.add().addFilepattern(path).call();
    }

    private void remove(String path) throws Exception {
        git.rm().addFilepattern(path).call();
    }

    private ObjectId commit() throws Exception {
        return git.commit().setMessage("记忆更新").setAuthor("t", "t@example.invalid")
                .setCommitter("t", "t@example.invalid").call().getId();
    }

    /** What an earlier version left on the library: a project topic, the index and a note of one conversation. */
    private ObjectId libraryWithAConversationNote() throws Exception {
        write("project/" + TOPIC + ".md", note(TOPIC, "project", "普通的一条"));
        write("project/" + INDEX + ".md", index(TOPIC_LINE));
        write("conversation/" + NOTE + ".md", note(NOTE, "conversation", PRIVATE_TEXT));
        return commit();
    }

    /** The library's master goes back to {@code library}; the commits after it are the push. */
    private ReceiveCommand push(ObjectId library, ObjectId tip) throws Exception {
        RefUpdate back = repo.updateRef("refs/heads/master");
        back.setNewObjectId(library);
        back.setForceUpdate(true);
        back.forceUpdate();
        // the check itself, outside the hook: an error here fails the test instead of passing as a rejection
        found = MemoryReceiveGuard.privateChange(repo, tip, List.of(library));
        ReceiveCommand cmd = new ReceiveCommand(library, tip, "refs/heads/master");
        MemoryReceiveGuard.preReceive(REALM).onPreReceive(new ReceivePack(repo), List.of(cmd));
        return cmd;
    }

    private void turnedAway(ReceiveCommand cmd) {
        assertNotNull(found, "the check names a file");
        assertEquals(ReceiveCommand.Result.REJECTED_OTHER_REASON, cmd.getResult(), "turned away");
    }

    private void taken(ReceiveCommand cmd) {
        assertNull(found, "the check names no file");
        assertEquals(ReceiveCommand.Result.NOT_ATTEMPTED, cmd.getResult(), "left for the receive to take");
    }

    // ---- ordinary pushes still go through ----

    @Test
    void anOrdinaryChangeAndTheOldStateAreTaken() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + TOPIC + ".md", note(TOPIC, "project", "普通的一条，改过了"));
        write("project/" + OTHER + ".md", note(OTHER, "project", "新的一条"));
        write("project/" + INDEX + ".md", index(TOPIC_LINE, "- [新](legacy/" + OTHER + ".md) — 新的一条"));
        taken(push(library, commit()));
    }

    // ---- B1: a conversation note moved out of conversation/ ----

    @Test
    void aNoteRenamedOutKeepingItsFrontMatterIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        remove("conversation/" + NOTE + ".md");
        write("project/" + NOTE + ".md", note(NOTE, "conversation", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void aNoteRenamedOutAsAProjectNoteIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        remove("conversation/" + NOTE + ".md");
        write("project/" + NOTE + ".md", note(NOTE, "project", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void aNoteCopiedUnderAnotherNameIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", note(NOTE, "conversation", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void aNoteUnderAnotherNameThatKeepsItsIdIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", note(NOTE, "project", PRIVATE_TEXT + "（整理过）"));
        turnedAway(push(library, commit()));
    }

    @Test
    void aNewNoteThatSaysItBelongsToOneConversationIsTurnedAway() throws Exception {
        write("project/" + INDEX + ".md", index());
        ObjectId library = commit();
        write("project/" + OTHER + ".md", note(OTHER, "conversation", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void aNoteMovedOutAcrossTwoCommitsIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        remove("conversation/" + NOTE + ".md");
        commit();
        write("project/" + NOTE + ".md", note(NOTE, "project", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    // ---- B2: the index names a conversation note ----

    @Test
    void anIndexLineForANoteNoLongerInTheTreeIsTurnedAway() throws Exception {
        libraryWithAConversationNote();
        remove("conversation/" + NOTE + ".md");
        ObjectId library = commit();
        write("project/" + INDEX + ".md", index(TOPIC_LINE, "- [底价](legacy/" + NOTE + ".md) — " + PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void anIndexLinkStraightToConversationIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + INDEX + ".md", index(TOPIC_LINE, "- [底价](conversation/" + NOTE + ".md) — " + PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void anIndexLinkToAnyConversationFileIsTurnedAway() throws Exception {
        write("project/" + INDEX + ".md", index(TOPIC_LINE));
        ObjectId library = commit();
        write("project/" + INDEX + ".md", index(TOPIC_LINE, "- [底价](conversation/" + OTHER + ".md) — " + PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    // ---- S5: size ----

    @Test
    void aFileTooLargeToCheckIsTurnedAwayUnread() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", note(OTHER, "project", "x".repeat((int) (5L * 1024 * 1024))));
        turnedAway(push(library, commit()));
    }

    // ---- S4: the reason is in the language of the app ----

    @Test
    void theReasonIsInTheLanguageOfTheApp() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("conversation/" + NOTE + ".md", note(NOTE, "conversation", PRIVATE_TEXT + "，改过了"));
        ObjectId tip = commit();
        ReceiveCommand zh = AppLanguageScope.call("zh-CN", () -> pushQuietly(library, tip));
        turnedAway(zh);
        assertTrue(zh.getMessage().contains("对话"), zh.getMessage());
        ReceiveCommand en = AppLanguageScope.call("en-US", () -> pushQuietly(library, tip));
        turnedAway(en);
        assertTrue(en.getMessage().contains("conversation"), en.getMessage());
    }

    private ReceiveCommand pushQuietly(ObjectId library, ObjectId tip) {
        try {
            return push(library, tip);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
