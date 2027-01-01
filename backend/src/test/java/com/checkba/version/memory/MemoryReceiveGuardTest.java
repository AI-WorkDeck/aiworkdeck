// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.memory;

import com.checkba.service.AppLanguageScope;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.AnyObjectId;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.ObjectStream;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.ReceiveCommand;
import org.eclipse.jgit.transport.ReceivePack;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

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

    // ---- large files: checked without loading them whole, and not turned away for their size ----

    private static final String LARGE = "x".repeat((int) (5L * 1024 * 1024));
    private static final String LARGE_TEXT = "---\nscope: project\n---\n" + LARGE + "\n";

    /**
     * The guard never asks for the whole bytes of a large note: it reads it through the stream, once. (Whether JGit itself inflates a loose
     * object into memory below its stream threshold is JGit's business and not checked here.)
     */
    @Test
    void aLargeProjectNoteIsTakenAndNeverLoadedWhole() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", note(OTHER, "project", LARGE));
        ObjectId tip = commit();
        ObjectId big;
        try (RevWalk rw = new RevWalk(repo)) {
            big = TreeWalk.forPath(repo, "project/" + OTHER + ".md", rw.parseCommit(tip).getTree()).getObjectId(0);
        }
        List<ObjectLoader> opened = new ArrayList<>();
        long[] streamed = {0};
        Repository watched = spy(repo);
        doAnswer(inv -> {
            ObjectReader reader = spy((ObjectReader) inv.callRealMethod());
            doAnswer(open -> {
                ObjectLoader loader = (ObjectLoader) open.callRealMethod();
                if (!big.equals(open.getArgument(0))) return loader;
                ObjectLoader spied = spy(loader);
                doAnswer(s -> {
                    ObjectStream real = (ObjectStream) s.callRealMethod();
                    return new ObjectStream.Filter(real.getType(), real.getSize(), new FilterInputStream(real) {
                        @Override
                        public int read() throws IOException {
                            int b = super.read();
                            if (b >= 0) streamed[0]++;
                            return b;
                        }

                        @Override
                        public int read(byte[] buf, int off, int len) throws IOException {
                            int n = super.read(buf, off, len);
                            if (n > 0) streamed[0] += n;
                            return n;
                        }
                    });
                }).when(spied).openStream();
                opened.add(spied);
                return spied;
            }).when(reader).open(any(AnyObjectId.class), anyInt());
            return reader;
        }).when(watched).newObjectReader();

        assertNull(MemoryReceiveGuard.privateChange(watched, tip, List.of(library)), "a large project note is taken");
        assertFalse(opened.isEmpty(), "the large note was looked at");
        for (ObjectLoader loader : opened) verify(loader, never()).getBytes();
        assertTrue(streamed[0] > LARGE.length() && streamed[0] < LARGE.length() + 1024, "read through the stream once: " + streamed[0]);
        taken(push(library, tip));
    }

    @Test
    void aLargeNoteThatSaysItBelongsToOneConversationIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", note(OTHER, "conversation", LARGE));
        turnedAway(push(library, commit()));
    }

    @Test
    void aLargeNoteWithTheIdOfAConversationNoteIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + NOTE + ".md", note(NOTE, "project", LARGE));
        turnedAway(push(library, commit()));
    }

    // ---- front matter is read as YAML, not matched as text ----

    private static String frontMatter(String yaml, String body) {
        return "---\n" + yaml + "\n---\n\n" + body + "\n";
    }

    @Test
    void aScopeWithACommentIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", frontMatter("uid: " + OTHER + "\nscope: conversation # only this conversation", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void aQuotedScopeIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", frontMatter("uid: " + OTHER + "\nscope: \"conversation\"", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void aFlowStyleFrontMatterIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", frontMatter("{uid: " + OTHER + ", scope: conversation}", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void theIdOfAConversationNoteWithACommentIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", frontMatter("uid: " + NOTE + " # was private\nscope: project", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void theIdOfAConversationNoteInFlowStyleIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", frontMatter("{scope: project, uid: '" + NOTE + "'}", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void frontMatterThatCannotBeReadIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", frontMatter("uid: " + OTHER + "\nscope: [conversation", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    @Test
    void aProjectNoteWithCommentsAndQuotesIsTaken() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", frontMatter("uid: '" + OTHER + "' # id\nscope: \"project\" # shared", "新的一条"));
        taken(push(library, commit()));
    }

    @Test
    void aByteOrderMarkBeforeFrontMatterThatSaysConversationIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", "\uFEFF" + frontMatter("uid: " + OTHER + "\nscope: conversation", PRIVATE_TEXT));
        turnedAway(push(library, commit()));
    }

    // ---- front matter longer than the start of a large note that is read ----

    /** Front matter longer than {@link MemoryReceiveGuard#FRONT_MATTER_BYTES}, for a project note. */
    private static String longFrontMatter(String body) {
        return frontMatter("uid: " + OTHER + "\nscope: project\nmetadata:\n  documentPath: "
                + "m".repeat(MemoryReceiveGuard.FRONT_MATTER_BYTES + 1024), body);
    }

    /** A note that is read whole is read whole: its long front matter is read to the end and it is taken. */
    @Test
    void longFrontMatterOfANoteReadWholeIsTaken() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", longFrontMatter("新的一条"));
        taken(push(library, commit()));
    }

    /**
     * A large note whose front matter does not end within the part that is read is turned away, because what it says
     * about itself cannot be read; and the log says so, naming the file and not what it holds, so a note that is
     * turned away on every sync can be found.
     */
    @Test
    void aLargeNoteWhoseFrontMatterRunsPastWhatIsReadIsTurnedAwayAndLogged() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + OTHER + ".md", longFrontMatter(LARGE));
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(MemoryReceiveGuard.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logged =
                new ch.qos.logback.core.read.ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        try {
            turnedAway(push(library, commit()));
        } finally {
            logger.detachAppender(logged);
        }
        List<String> warnings = logged.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("project/" + OTHER + ".md")), warnings.toString());
        assertTrue(warnings.stream().noneMatch(w -> w.contains("mmmm")), "the log does not hold what the note says");
    }

    /** A pushed path that carries bidi controls is logged without them, so it cannot reorder the log line. */
    @Test
    void theLoggedPathOfANoteTurnedAwayHoldsNoBidiControls() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/\u202Eevil\u2066" + OTHER + "\u2069\u200F.md", longFrontMatter(LARGE));
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(MemoryReceiveGuard.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logged =
                new ch.qos.logback.core.read.ListAppender<>();
        logged.start();
        logger.addAppender(logged);
        try {
            turnedAway(push(library, commit()));
        } finally {
            logger.detachAppender(logged);
        }
        List<String> warnings = logged.list.stream()
                .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
        assertTrue(warnings.stream().anyMatch(w -> w.contains("path=project/evil" + OTHER + ".md")), warnings.toString());
        assertTrue(warnings.stream().noneMatch(w -> w.matches("(?s).*[\u200E\u200F\u202A-\u202E\u2066-\u2069\u061C].*")),
                warnings.toString());
    }

    // ---- a conversation note taken out of the library is not brought back by a merge ----

    /** The library without the note, and the merge an old version makes of it and its own older state. */
    private ObjectId[] removedThenMergedByAnOldVersion(boolean bringBack) throws Exception {
        ObjectId first = libraryWithAConversationNote();
        remove("conversation/" + NOTE + ".md");
        ObjectId library = commit();
        git.checkout().setName(first.name()).call();
        write("project/" + OTHER + ".md", note(OTHER, "project", "新的一条"));
        commit();
        git.merge().include(library).setCommit(false).setFastForward(org.eclipse.jgit.api.MergeCommand.FastForwardMode.NO_FF).call();
        if (bringBack) write("conversation/" + NOTE + ".md", note(NOTE, "conversation", PRIVATE_TEXT));
        return new ObjectId[] {library, commit()};
    }

    @Test
    void aMergeThatBringsBackARemovedConversationNoteIsTurnedAway() throws Exception {
        ObjectId[] c = removedThenMergedByAnOldVersion(true);
        turnedAway(push(c[0], c[1]));
    }

    @Test
    void aMergeThatLeavesTheNoteRemovedIsTaken() throws Exception {
        ObjectId[] c = removedThenMergedByAnOldVersion(false);
        taken(push(c[0], c[1]));
    }

    @Test
    void goingBackToAVersionThatStillHadTheNoteIsTurnedAway() throws Exception {
        ObjectId first = libraryWithAConversationNote();
        remove("conversation/" + NOTE + ".md");
        ObjectId library = commit();
        turnedAway(push(library, first));
    }

    // ---- the topic list is checked whole ----

    private static final String PRIVATE_LINE = "- [底价](legacy/" + NOTE + ".md) — " + PRIVATE_TEXT;

    @Test
    void aPrivateLinkInALargeFileIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + INDEX + ".md", index(TOPIC_LINE, PRIVATE_LINE) + LARGE);
        turnedAway(push(library, commit()));
        write("project/" + INDEX + ".md", LARGE_TEXT + index(TOPIC_LINE, PRIVATE_LINE).substring(4));
        turnedAway(push(library, commit()));
    }

    /** An index that was large and named the note before the library was upgraded can still change elsewhere. */
    @Test
    void aPrivateLineALargeFileAlreadyHadIsLeftAlone() throws Exception {
        libraryWithAConversationNote();
        write("project/" + INDEX + ".md", index(TOPIC_LINE, PRIVATE_LINE) + LARGE);
        ObjectId library = commit();
        write("project/" + INDEX + ".md", index(PRIVATE_LINE, TOPIC_LINE) + LARGE + "改过了");
        taken(push(library, commit()));
    }

    @Test
    void aPrivateLinkInASecondTopicListIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + INDEX + ".md", index() + "\n<!-- memory-topics:start -->\n" + PRIVATE_LINE + "\n<!-- memory-topics:end -->\n");
        turnedAway(push(library, commit()));
    }

    @Test
    void aPrivateLinkInATopicListThatIsNotClosedIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + INDEX + ".md", index() + "\n<!-- memory-topics:start -->\n" + PRIVATE_LINE + "\n");
        turnedAway(push(library, commit()));
    }

    @Test
    void aPrivateLinkAfterAnotherOnTheSameLineIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + INDEX + ".md", index(TOPIC_LINE + " [底价](legacy/" + NOTE + ".md)"));
        turnedAway(push(library, commit()));
    }

    /** A marker is a marker wherever it stands, also where the address of a link would be. */
    @Test
    void aTopicListThatOpensInsideALinkIsStillLookedAt() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        for (String opening : List.of("[x](legacy/<!-- memory-topics:start -->.md)", "[x](legacy/a\n<!-- memory-topics:start -->.md)")) {
            write("project/" + INDEX + ".md", index() + opening + "\n" + PRIVATE_LINE + "\n<!-- memory-topics:end -->\n");
            turnedAway(push(library, commit()));
        }
    }

    @Test
    void whatAPersonWroteOutsideTheTopicListIsTaken() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        write("project/" + INDEX + ".md", index(TOPIC_LINE) + "\n" + PRIVATE_LINE + "\n" + LARGE);
        taken(push(library, commit()));
    }

    // ---- ids are the same whatever their case ----

    @Test
    void theIdOfAConversationNoteInCapitalsIsTurnedAway() throws Exception {
        ObjectId library = libraryWithAConversationNote();
        String capitals = NOTE.toUpperCase(java.util.Locale.ROOT);
        write("project/" + capitals + ".md", note(OTHER, "project", PRIVATE_TEXT + "（整理过）"));
        turnedAway(push(library, commit()));
        remove("project/" + capitals + ".md");
        write("project/" + OTHER + ".md", note(capitals, "project", PRIVATE_TEXT + "（整理过）"));
        turnedAway(push(library, commit()));
        remove("project/" + OTHER + ".md");
        write("project/" + INDEX + ".md", index(TOPIC_LINE, PRIVATE_LINE.replace(NOTE, capitals)));
        turnedAway(push(library, commit()));
    }

    @Test
    void anIdTheServerKnowsInCapitalsIsTheSameId() throws Exception {
        write("project/" + INDEX + ".md", index());
        ObjectId library = commit();
        write("project/" + NOTE + ".md", note(NOTE, "project", "新的一条"));
        assertNotNull(MemoryReceiveGuard.privateChange(repo, commit(), List.of(library),
                java.util.Set.of(NOTE.toUpperCase(java.util.Locale.ROOT))));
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
