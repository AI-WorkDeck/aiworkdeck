// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** 两名成员（各自一个本地文件夹 + 同步状态）对同一个内存服务器同步。 */
class VaultSyncEngineTest {

    @TempDir
    Path tmp;

    private final FakeVaultServer server = new FakeVaultServer();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T07:30:00Z"), ZoneId.of("UTC"));

    final class Member {
        final Path root;
        final FakeVaultServer.Client api;
        final VaultSyncEngine engine;

        Member(String name, boolean admin) throws IOException {
            this(name, admin, CLOCK);
        }

        Member(String name, boolean admin, Clock clock) throws IOException {
            root = Files.createDirectories(tmp.resolve(name)).toRealPath();
            api = server.client(name, admin);
            VaultSyncState state = VaultSyncState.load(tmp.resolve("state-" + name), FakeVaultServer.VAULT, root.toString(), name);
            engine = new VaultSyncEngine(api, FakeVaultServer.VAULT, root, state, admin, clock);
        }

        void write(String p, String text) throws IOException {
            Path f = root.resolve(p);
            Files.createDirectories(f.getParent());
            Files.writeString(f, text);
            // 让 mtime 一定变化（同一毫秒内连写时 stat 缓存会认为没变）
            Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + (long) (Math.random() * 100000)));
        }

        String read(String p) throws IOException {
            Path f = root.resolve(p);
            return Files.exists(f) ? Files.readString(f) : null;
        }

        VaultSyncEngine.Report sync() throws IOException {
            return engine.sync();
        }

        List<String> files() throws IOException {
            try (Stream<Path> s = Files.walk(root)) {
                return s.filter(Files::isRegularFile).map(p -> root.relativize(p).toString())
                        .filter(p -> !p.startsWith(".")).sorted().toList();
            }
        }
    }

    /** 可拨的时钟：验证失败文件的退避重试。 */
    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-01T07:30:00Z");

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void oneFileThatFailsToDownloadDoesNotHoldUpTheRound() throws Exception {
        Member b = new Member("b", false);
        b.write("Good.md", "good\n");
        b.write("Bad.md", "bad\n");
        b.write("Later.md", "later\n");
        b.sync();

        MutableClock clock = new MutableClock();
        Member a = new Member("a", false, clock);
        a.write("Mine.md", "mine\n");
        a.api.rawFailure = r -> r.path().equals("Bad.md") ? new VaultSyncApi.ApiException(500, "blob_missing", null, null) : null;
        // 首次同步：Bad.md 拉不下来，其余照常拉、本地新笔记照常推，失败如实报出
        VaultSyncEngine.Report r = a.sync();
        assertFalse(r.offline());
        assertEquals(List.of("Good.md", "Later.md", "Mine.md"), a.files());
        assertEquals("mine\n", server.content("Mine.md"));
        assertEquals(List.of(new VaultSyncEngine.Problem("Bad.md", "download_failed")), r.problems());

        // 之后的增量拉取同理：只有这个文件的请求失败（单个 5xx 记为离线）也不挡后面的文件
        b.write("Bad2.md", "bad2\n");
        b.write("Good2.md", "good2\n");
        b.sync();
        a.api.rawFailure = x -> x.path().equals("Bad2.md") ? new VaultSyncApi.OfflineException("502 on this blob") : null;
        r = a.sync();
        assertFalse(r.offline());
        assertEquals("good2\n", a.read("Good2.md"));
        assertNull(a.read("Bad2.md"));
        assertEquals(List.of("Bad.md", "Bad2.md"), r.problems().stream().map(VaultSyncEngine.Problem::path).sorted().toList());

        // 退避期内不重试，但失败一直显示
        a.api.rawCalls.clear();
        r = a.sync();
        assertFalse(a.api.rawCalls.contains("Bad.md"));
        assertEquals(2, r.problems().size());

        // 到点重试，恢复后补齐、问题清空
        a.api.rawFailure = null;
        clock.now = clock.now.plusSeconds(3600);
        r = a.sync();
        assertEquals("bad\n", a.read("Bad.md"));
        assertEquals("bad2\n", a.read("Bad2.md"));
        assertEquals(List.of(), r.problems());
        assertTrue(a.engine.state().data().retry.isEmpty());
    }

    @Test
    void reallyOfflineStillStopsTheRound() throws Exception {
        Member b = new Member("b", false);
        b.write("One.md", "1\n");
        b.write("Two.md", "2\n");
        b.sync();
        Member a = new Member("a", false);
        a.sync();
        b.write("One.md", "1b\n");
        b.write("Two.md", "2b\n");
        b.sync();
        a.api.rawFailure = x -> new VaultSyncApi.OfflineException("offline");
        assertTrue(a.sync().offline());
        a.api.rawFailure = null;
        a.sync();
        assertEquals("1b\n", a.read("One.md"));
        assertEquals("2b\n", a.read("Two.md"));
    }

    @Test
    void anEditSavedWhileItsPreviousVersionUploadsIsStillPushed() throws Exception {
        Member a = new Member("a", false);
        a.write("Memo.md", "v1\n");
        a.sync();
        a.write("Memo.md", "v2\n");
        a.api.duringNextPut = () -> {
            try {
                a.write("Memo.md", "v3 saved during upload\n");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };
        a.sync();
        assertEquals("v2\n", server.content("Memo.md"));
        a.sync();
        assertEquals("v3 saved during upload\n", server.content("Memo.md"));
    }

    @Test
    void aCaseOnlyRenameByAnotherMemberRenamesTheLocalFileWithoutConflictCopies() throws Exception {
        Member a = new Member("a", false);
        a.write("note.md", "text\n");
        a.sync();
        Member b = new Member("b", false);
        b.sync();
        Path tmpName = a.root.resolve("tmp-rename");
        Files.move(a.root.resolve("note.md"), tmpName);
        Files.move(tmpName, a.root.resolve("Note.md"));
        a.sync();
        assertEquals(List.of("Note.md"), server.livePaths());
        VaultSyncEngine.Report r = b.sync();
        assertTrue(r.conflictCopies().isEmpty(), r.conflictCopies().toString());
        assertEquals(List.of("Note.md"), b.files());
        b.sync();
        assertEquals(List.of("Note.md"), server.livePaths());
    }

    @Test
    void firstSyncOfExistingFoldersLosesNothing() throws Exception {
        Member a = new Member("a", false);
        a.write("Shared.md", "remote version\n");
        a.write("OnlyA.md", "a\n");
        a.sync();

        Member b = new Member("b", false);
        b.write("Shared.md", "local version\n"); // 同名不同内容
        b.write("OnlyB.md", "b\n");
        VaultSyncEngine.Report r = b.sync();

        assertEquals("remote version\n", b.read("Shared.md"));
        assertEquals(1, r.conflictCopies().size());
        assertEquals("local version\n", b.read(r.conflictCopies().get(0)));
        assertTrue(r.conflictCopies().get(0).startsWith("Shared (conflict copy 2026-12-01 0730)"));
        assertEquals("a\n", b.read("OnlyA.md"));
        assertEquals("b\n", server.content("OnlyB.md"));
        assertEquals("local version\n", server.content(r.conflictCopies().get(0))); // 冲突副本也上了服务器
        a.sync();
        assertEquals(a.files(), b.files());
    }

    @Test
    void offlineEditsOnBothSidesMergeLineByLine() throws Exception {
        Member a = new Member("a", false);
        Member b = new Member("b", false);
        a.write("Memo.md", "line1\nline2\nline3\n");
        a.sync();
        b.sync();

        a.api.offline = true;
        b.api.offline = true;
        a.write("Memo.md", "line1 by A\nline2\nline3\n");
        b.write("Memo.md", "line1\nline2\nline3 by B\n");
        assertTrue(a.sync().offline());
        assertTrue(b.sync().offline());

        a.api.offline = false;
        b.api.offline = false;
        a.sync();
        VaultSyncEngine.Report rb = b.sync();
        a.sync();
        assertTrue(rb.conflictCopies().isEmpty());
        assertEquals("line1 by A\nline2\nline3 by B\n", a.read("Memo.md"));
        assertEquals(a.read("Memo.md"), b.read("Memo.md"));
        assertEquals(a.read("Memo.md"), server.content("Memo.md"));
    }

    @Test
    void sameLineConflictKeepsBothVersions() throws Exception {
        Member a = new Member("a", false);
        Member b = new Member("b", false);
        a.write("Memo.md", "term: 7 days\n");
        a.sync();
        b.sync();
        a.write("Memo.md", "term: 15 days\n");
        b.write("Memo.md", "term: 30 days\n");
        a.sync();
        VaultSyncEngine.Report rb = b.sync();
        a.sync();

        assertEquals("term: 15 days\n", b.read("Memo.md"));
        assertEquals(1, rb.conflictCopies().size());
        String copy = rb.conflictCopies().get(0);
        assertEquals("term: 30 days\n", b.read(copy));
        assertEquals("term: 30 days\n", a.read(copy)); // 另一位成员也拿到了冲突副本
        assertEquals(a.files(), b.files());
    }

    @Test
    void lockedFolderIsReadOnlyForMembers() throws Exception {
        Member admin = new Member("admin", true);
        Member m = new Member("m", false);
        admin.write("Clients/Acme.md", "v1\n");
        admin.sync();
        admin.api.lock(FakeVaultServer.VAULT, "Clients");
        m.sync();

        m.write("Clients/Acme.md", "member edit\n");
        VaultSyncEngine.Report r = m.sync();
        assertEquals("v1\n", server.content("Clients/Acme.md"));
        assertTrue(r.problems().stream().anyMatch(p -> p.path().equals("Clients/Acme.md") && p.reason().equals("folder_locked")));
        assertTrue(m.engine.lockedForMe("Clients/Acme.md"));

        Files.delete(m.root.resolve("Clients/Acme.md"));
        m.sync();
        assertEquals("v1\n", m.read("Clients/Acme.md")); // 删掉的锁定文件被取回
        assertEquals("v1\n", server.content("Clients/Acme.md"));

        admin.write("Clients/Acme.md", "admin edit\n");
        assertTrue(admin.sync().problems().isEmpty()); // 管理员不受锁限制
        assertEquals("admin edit\n", server.content("Clients/Acme.md"));
    }

    @Test
    void historyAndRevert() throws Exception {
        Member a = new Member("a", false);
        Member b = new Member("b", false);
        a.write("Memo.md", "first\n");
        a.sync();
        a.write("Memo.md", "second\n");
        a.sync();
        b.sync();
        VaultSyncApi.HistoryPage h = b.engine.history("Memo.md", null, 50);
        assertEquals(2, h.revisions().size());
        long first = h.revisions().get(1).id();
        b.engine.revert("Memo.md", first);
        a.sync();
        assertEquals("first\n", b.read("Memo.md"));
        assertEquals("first\n", a.read("Memo.md"));
        assertEquals(Long.valueOf(first), b.engine.history("Memo.md", null, 50).revisions().get(0).revertOf());
    }

    @Test
    void renameWhileTheOtherEdits() throws Exception {
        Member a = new Member("a", false);
        Member b = new Member("b", false);
        a.write("Draft.md", "para1\npara2\n");
        a.sync();
        b.sync();

        // A 在 Finder/Obsidian 里改名（内容不变）；同时 B 改内容
        Files.move(a.root.resolve("Draft.md"), a.root.resolve("Final.md"));
        b.write("Draft.md", "para1\npara2 edited by B\n");
        b.sync();
        a.sync();
        b.sync();

        assertNull(a.read("Draft.md"));
        assertEquals("para1\npara2 edited by B\n", a.read("Final.md"));
        assertEquals("para1\npara2 edited by B\n", b.read("Final.md"));
        assertNull(b.read("Draft.md"));
        assertEquals(List.of("Final.md"), server.livePaths());
    }

    @Test
    void deleteVersusEditKeepsTheEdit() throws Exception {
        Member a = new Member("a", false);
        Member b = new Member("b", false);
        a.write("Note.md", "v1\n");
        a.sync();
        b.sync();
        Files.delete(a.root.resolve("Note.md"));
        b.write("Note.md", "v2 by B\n");
        b.sync();
        a.sync(); // A 的删除基于旧版本 → 409，保留 B 的新版本
        assertEquals("v2 by B\n", a.read("Note.md"));
        assertEquals("v2 by B\n", server.content("Note.md"));

        // 反过来：服务器上删了，而本地改过 → 本地版本保留并重新上传
        Files.delete(b.root.resolve("Note.md"));
        b.sync();
        assertNull(server.content("Note.md"));
        a.write("Note.md", "v3 by A offline\n");
        a.sync();
        assertEquals("v3 by A offline\n", a.read("Note.md"));
        assertEquals("v3 by A offline\n", server.content("Note.md"));
    }

    @Test
    void binaryConflictKeepsACopy() throws Exception {
        Member a = new Member("a", false);
        Member b = new Member("b", false);
        Files.write(a.root.resolve("scan.png"), new byte[]{1, 2, 3});
        a.sync();
        b.sync();
        Files.write(a.root.resolve("scan.png"), new byte[]{1, 2, 3, 4});
        Files.write(b.root.resolve("scan.png"), new byte[]{9, 9});
        a.sync();
        VaultSyncEngine.Report rb = b.sync();
        assertArrayEquals(new byte[]{1, 2, 3, 4}, Files.readAllBytes(b.root.resolve("scan.png")));
        assertEquals(1, rb.conflictCopies().size());
        assertArrayEquals(new byte[]{9, 9}, Files.readAllBytes(b.root.resolve(rb.conflictCopies().get(0))));
    }

    @Test
    void lostReplyIsRetriedWithTheSameIdempotencyKey() throws Exception {
        Member a = new Member("a", false);
        a.write("Note.md", "v1\n");
        a.api.loseNextReply = true; // 服务器写成功，回包丢了
        assertTrue(a.sync().offline());
        int revisions = server.revisionCount();
        a.sync();
        assertEquals(revisions, server.revisionCount(), "retry must replay, not create a second revision");
        assertEquals(List.of("Note.md"), server.livePaths());
        assertFalse(a.engine.state().data().idempotency.containsKey("put:Note.md:0:" + VaultSyncEngine.sha256("v1\n".getBytes(StandardCharsets.UTF_8))));
    }

    /** dev-board#3198: the website answers 409 to the same attachment sent again, so the next round has to look first. */
    @Test
    void anAttachmentWhoseAnswerWasLostIsNotSentAgainAndLeavesNoConflictCopy() throws Exception {
        Member a = new Member("a", false);
        Path scan = a.root.resolve("scan.png");
        for (byte[] content : List.of(new byte[]{1, 2, 3}, new byte[]{1, 2, 3, 4})) { // new, then changed
            Files.write(scan, content);
            Files.setLastModifiedTime(scan, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + content.length * 10_000L));
            a.api.loseNextReply = true;
            assertTrue(a.sync().offline());
            int revisions = server.revisionCount();
            boolean[] sentAgain = {false};
            a.api.duringNextPut = () -> sentAgain[0] = true;
            VaultSyncEngine.Report next = a.sync();
            assertFalse(next.offline());
            assertFalse(sentAgain[0], "the pull recognises the stored copy");
            a.api.duringNextPut = null;
            assertEquals(List.of(), next.conflictCopies());
            assertEquals(List.of("scan.png"), a.files());
            assertEquals(revisions, server.revisionCount());
            assertArrayEquals(content, Files.readAllBytes(scan));
        }
    }

    @Test
    void invalidNamesAndOversizedFilesAreReportedNotPushed() throws Exception {
        Member a = new Member("a", false);
        a.write("Bad: name.md", "x");
        a.write("con.md", "x");
        Files.write(a.root.resolve("huge.md"), new byte[(int) VaultSyncEngine.MAX_TEXT_BYTES + 1]);
        VaultSyncEngine.Report r = a.sync();
        assertTrue(server.livePaths().isEmpty());
        assertEquals(3, r.problems().size());
        assertTrue(r.problems().stream().anyMatch(p -> p.reason().equals("file_too_large")));
    }

    @Test
    void thousandFileVaultSyncsAndSecondPassIsANoOp() throws Exception {
        Member a = new Member("a", false);
        for (int i = 0; i < 1000; i++) {
            Path f = a.root.resolve("folder" + (i % 20) + "/note" + i + ".md");
            Files.createDirectories(f.getParent());
            Files.writeString(f, "note " + i + "\n");
        }
        long t0 = System.nanoTime();
        VaultSyncEngine.Report r1 = a.sync();
        assertEquals(1000, r1.pushed());
        Member b = new Member("b", false);
        VaultSyncEngine.Report rb = b.sync();
        assertEquals(1000, b.files().size());
        assertEquals(a.files(), b.files());
        int writesBefore = server.writes;
        assertEquals(0, a.sync().pushed());
        assertEquals(0, b.sync().pushed());
        assertEquals(writesBefore, server.writes);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 30_000, "1000-file round trip took " + ms + " ms");
        assertTrue(rb.problems().isEmpty());
    }

    @Test
    void localRenameAfterSyncIsPushedAsRenameKeepingHistory() throws Exception {
        Member a = new Member("a", false);
        a.write("Old.md", "same\n");
        a.sync();
        Files.move(a.root.resolve("Old.md"), a.root.resolve("New.md"));
        a.sync();
        assertEquals(List.of("New.md"), server.livePaths());
        VaultSyncApi.HistoryPage h = a.engine.history("New.md", null, 10);
        assertEquals("rename", h.revisions().get(0).op());
        assertEquals(2, h.revisions().size());
    }
}
