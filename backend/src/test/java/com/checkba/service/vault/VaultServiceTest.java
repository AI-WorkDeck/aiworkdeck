// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class VaultServiceTest {

    @TempDir
    Path tmp;

    private final Map<String, String> store = new HashMap<>();
    private VaultService service;
    private VaultEventService events;
    private AccountService account;
    private String oldHome;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        account = mock(AccountService.class);
        ObjectProvider<AccountService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(account);
        events = mock(VaultEventService.class);
        service = new VaultService(settings, provider, events);
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
        System.setProperty("user.home", oldHome);
    }

    private Path root() throws Exception {
        return Path.of(service.info(false).path());
    }

    @Test
    void defaultLocationFollowsUserHomeAndTeam() throws Exception {
        VaultService.Info personal = service.info(false);
        assertEquals(tmp.resolve("home/AI WorkDeck Vault/Personal").toRealPath().toString(), personal.path());

        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", 7, "name", "Acme/Legal")));
        VaultService.Info team = service.info(true);
        assertEquals("team:7", team.scope());
        assertTrue(team.path().endsWith("AI WorkDeck Vault/Acme Legal"), team.path());
        verify(events).reset();

        // 离线：沿用上次知道的团队
        when(account.fetchTeam()).thenThrow(new RuntimeException("offline"));
        assertEquals("team:7", service.info(true).scope());
    }

    @Test
    void adoptsExistingObsidianVaultWithoutTouchingConfig() throws Exception {
        Path existing = Files.createDirectories(tmp.resolve("MyObsidian"));
        Files.createDirectories(existing.resolve(".obsidian"));
        Files.writeString(existing.resolve(".obsidian/app.json"), "{}");
        Files.writeString(existing.resolve("Index.md"), "Start at [[Clients/Acme]] #home");
        Files.createDirectories(existing.resolve("Clients"));
        Files.writeString(existing.resolve("Clients/Acme.md"), "# Acme");

        VaultService.Info info = service.setLocation(existing.toString());
        assertTrue(info.custom());
        assertEquals(2, info.notes());
        List<String> paths = service.tree().stream().map(VaultService.Entry::path).toList();
        assertEquals(List.of("Clients", "Clients/Acme.md", "Index.md"), paths);
        assertEquals("Index.md", service.backlinks("Clients/Acme.md").get(0).source());
        assertEquals("{}", Files.readString(existing.resolve(".obsidian/app.json")));
        assertThrows(VaultPaths.InvalidPathException.class, () -> service.read(".obsidian/app.json"));
    }

    @Test
    void writeChecksExpectedContentRevision() throws Exception {
        Path r = root();
        service.create("Note.md", "v1", false);
        VaultService.NoteView v = service.read("Note.md");
        String rev = service.write("Note.md", "v2", v.revision());
        assertEquals("v2", Files.readString(r.resolve("Note.md")));
        // Obsidian 在同一秒内改了文件、mtime 不变（exFAT/SMB 2 秒精度）：按内容哈希仍能发现
        java.nio.file.attribute.FileTime t = Files.getLastModifiedTime(r.resolve("Note.md"));
        Files.writeString(r.resolve("Note.md"), "from obsidian");
        Files.setLastModifiedTime(r.resolve("Note.md"), t);
        VaultService.ConflictException c = assertThrows(VaultService.ConflictException.class,
                () -> service.write("Note.md", "v3", rev));
        assertEquals(VaultService.hash("from obsidian".getBytes()), c.currentRevision());
        assertEquals("from obsidian", Files.readString(r.resolve("Note.md")));
    }

    @Test
    void writeWithoutRevisionNeverOverwritesAnExistingFile() throws Exception {
        Path r = root();
        service.create("Acme.md", "original", false);
        assertThrows(VaultService.ConflictException.class, () -> service.write("Acme.md", "blind", null));
        // 大小写不敏感：acme.md 就是 Acme.md
        assertThrows(VaultService.ConflictException.class, () -> service.write("acme.md", "blind", null));
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class, () -> service.create("acme.md", "x", false));
        assertEquals("exists", e.code());
        assertEquals("original", Files.readString(r.resolve("Acme.md")));
        assertEquals(List.of("Acme.md"), service.tree().stream().map(VaultService.Entry::path).toList());
        // 不存在的文件：不带版本即新建；带版本说明它曾存在、已被别处删掉 → 冲突
        service.write("New.md", "fresh", null);
        assertThrows(VaultService.ConflictException.class, () -> service.write("Gone.md", "x", "abc"));
    }

    @Test
    void nonUtf8NotesAreReadOnlyAndNeverReencoded() throws Exception {
        Path r = root();
        byte[] gbk = "客户[[Acme]]备注".getBytes(java.nio.charset.Charset.forName("GBK"));
        Files.write(r.resolve("Legacy.md"), gbk);
        service.create("Acme.md", "", false);
        waitLinked("Acme.md", "Legacy.md");
        VaultService.NoteView v = service.read("Legacy.md");
        assertTrue(v.readOnly());
        assertEquals("not_utf8", v.readOnlyReason());
        assertEquals("客户[[Acme]]备注", v.content());
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class,
                () -> service.write("Legacy.md", "x", v.revision()));
        assertEquals("not_utf8", e.code());
        VaultService.RenameResult res = service.rename("Acme.md", "Acme Group.md", true);
        assertEquals(List.of("Legacy.md"), res.skipped());
        assertArrayEquals(gbk, Files.readAllBytes(r.resolve("Legacy.md")));
    }

    @Test
    void bomIsPreservedOnSaveAndRename() throws Exception {
        Path r = root();
        service.create("Acme.md", "", false);
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        Files.write(r.resolve("Ref.md"), concat(bom, "See [[Acme]]".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        waitLinked("Acme.md", "Ref.md");
        service.rename("Acme.md", "Acme Group.md", true);
        assertArrayEquals(concat(bom, "See [[Acme Group]]".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Files.readAllBytes(r.resolve("Ref.md")));
        VaultService.NoteView v = service.read("Ref.md");
        assertFalse(v.content().startsWith("\uFEFF"));
        service.write("Ref.md", "edited", v.revision());
        assertArrayEquals(concat(bom, "edited".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                Files.readAllBytes(r.resolve("Ref.md")));
    }

    @Test
    void dangerousLocationsAreRefusedAndNonEmptyNeedsConfirmation() throws Exception {
        Path home = Path.of(System.getProperty("user.home"));
        Files.createDirectories(home);
        for (String bad : new String[]{"/", home.toString(), home.getParent().toString(), home.resolve("Library").toString(),
                home.resolve("Library/Mobile Documents").toString(), home.resolve(".Trash").toString(), "/System/x", "/Library/x"}) {
            VaultService.VaultException e = assertThrows(VaultService.VaultException.class, () -> service.setLocation(bad, true), bad);
            assertEquals("forbidden_location", e.code(), bad);
        }
        Path existing = Files.createDirectories(tmp.resolve("Existing"));
        Files.writeString(existing.resolve("a.md"), "x");
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class,
                () -> service.setLocation(existing.toString(), false));
        assertEquals("confirm_non_empty", e.code());
        assertTrue(service.setLocation(existing.toString(), true).custom());
        assertTrue(VaultService.isSystemTrash(home.resolve(".trash")));
        assertFalse(VaultService.isSystemTrash(existing.resolve(".trash")));
    }

    @Test
    void nfdFileNamesAreIndexedAsNfc() throws Exception {
        Path r = root();
        String nfd = java.text.Normalizer.normalize("Café.md", java.text.Normalizer.Form.NFD);
        Files.writeString(r.resolve(nfd), "x");
        Files.writeString(r.resolve("Ref.md"), "[[Café]]");
        service.setLocation(r.toString(), true); // 重新打开 → 全量重建索引
        assertEquals("Café.md", service.resolve("Café", "Ref.md"));
        assertEquals(1, service.backlinks("Café.md").size());
    }

    @Test
    void crossingTheFileCapWhileRunningIsReported() throws Exception {
        Path r = root();
        service.setMaxFilesForTest(5);
        service.setLocation(r.toString(), true); // 以上限 5 重新打开（此时 0 个文件）
        assertFalse(service.info(false).truncated());
        for (int i = 0; i < 10; i++) Files.writeString(r.resolve("live" + i + ".md"), "x");
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline && !service.info(false).truncated()) Thread.sleep(100);
        assertTrue(service.info(false).truncated());
    }

    @Test
    void oversizedVaultIsReportedNotSilentlyTruncated() throws Exception {
        Path r = root();
        for (int i = 0; i < 5; i++) Files.writeString(r.resolve("n" + i + ".md"), "x");
        service.setMaxFilesForTest(3);
        service.setLocation(r.toString(), true);
        assertTrue(service.info(false).truncated());
    }

    /** 等外部写入的 source 经监听进入链接索引（反向链接里出现）。 */
    private void waitLinked(String target, String source) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            if (service.backlinks(target).stream().anyMatch(b -> b.source().equals(source))) return;
            Thread.sleep(100);
        }
        fail("not indexed: " + source);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    void writeHasTheSameSizeAndNameLimitsAsCreate() throws Exception {
        Path r = root();
        VaultService.NoteView v = service.read(service.create("Big.md", "small", false).path());
        String big = "x".repeat((int) VaultService.MAX_NOTE_BYTES + 1);
        // 超限的保存会让这篇再也打不开：拒绝，磁盘内容不变
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class,
                () -> service.write("Big.md", big, v.revision()));
        assertEquals("too_large", e.code());
        assertEquals("small", Files.readString(r.resolve("Big.md")));
        // 经 PUT 新建的笔记同样不能用打断 Obsidian 链接的名字
        e = assertThrows(VaultService.VaultException.class, () -> service.write("a#b.md", "x", null));
        assertEquals("invalid_name", e.code());
        assertFalse(Files.exists(r.resolve("a#b.md")));
    }

    @Test
    void caseSensitiveVolumeWritesTheNoteItWasAskedFor() throws Exception {
        Path r = root();
        Files.writeString(r.resolve("Note.md"), "");
        Files.writeString(r.resolve("note.md"), "");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.list(r).filter(p -> p.getFileName().toString().endsWith(".md")).count() == 2,
                "case-insensitive file system");
        service.tree();
        service.write("note.md", "mine", service.read("note.md").revision());
        assertEquals("mine", Files.readString(r.resolve("note.md")));
        assertEquals("", Files.readString(r.resolve("Note.md")));
    }

    @Test
    void folderCaseMismatchUsesTheRealFolderAndLeavesNoGhostEntry() throws Exception {
        Path r = root();
        Files.createDirectories(r.resolve("Notes"));
        Files.writeString(r.resolve("Notes/x.md"), "x");
        service.setLocation(r.toString(), true);
        // 点开悬空链接 [[notes/y]]：两种卷上都建进已有的 Notes/，索引里只记真名
        assertEquals("Notes/y.md", service.create("notes/y.md", "y", false).path());
        assertTrue(Files.isRegularFile(r.resolve("Notes/y.md")));
        try (var s = Files.list(r)) {
            assertEquals(List.of("Notes"), s.map(p -> p.getFileName().toString()).filter(n -> !n.startsWith(".")).toList());
        }
        // 经 PUT 新建、读取、改名目标同理
        service.write("NOTES/z.md", "z", null);
        assertEquals("Notes/z.md", service.read("notes/z.md").path());
        assertEquals("Notes/w.md", service.rename("Notes/z.md", "notes/w.md", true).path());
        assertEquals(List.of("Notes/w.md", "Notes/x.md", "Notes/y.md"),
                service.suggest("", 50).stream().map(VaultService.Suggestion::path).sorted().toList());
        // 删掉后不留幽灵条目：链接重新变成未解析
        service.delete("Notes/y.md");
        assertNull(service.resolve("notes/y", "Index.md"));
    }

    @Test
    void writeRefusesNonMarkdownAndCreateRefusesExisting() throws Exception {
        root();
        service.create("a.md", "", false);
        assertThrows(VaultService.VaultException.class, () -> service.write("a.png", "x", null));
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class, () -> service.create("a.md", "", false));
        assertEquals("exists", e.code());
        assertEquals("a 1.md", service.createUnique("", "a", "x").path());
    }

    @Test
    void renameUpdatesInboundLinksOnDisk() throws Exception {
        Path r = root();
        service.create("Old.md", "# Old", false);
        service.create("Ref.md", "See [[Old]] and [[Old#Sec|label]] and ![[Old]]", false);
        service.create("sub/Other.md", "Also [[old]]", false);

        VaultService.RenameResult res = service.rename("Old.md", "Archive/New.md", true);
        assertEquals(List.of("Ref.md", "sub/Other.md"), res.updated());
        assertEquals("See [[New]] and [[New#Sec|label]] and ![[New]]", Files.readString(r.resolve("Ref.md")));
        assertEquals("Also [[New]]", Files.readString(r.resolve("sub/Other.md")));
        assertEquals(4, service.backlinks("Archive/New.md").size()); // 每处提及一条：Ref 三处 + Other 一处
        assertTrue(service.unresolved().isEmpty());
    }

    @Test
    void renameWithoutLinkUpdateLeavesDanglingLinks() throws Exception {
        Path r = root();
        service.create("Old.md", "", false);
        service.create("Ref.md", "[[Old]]", false);
        service.rename("Old.md", "New.md", false);
        assertEquals("[[Old]]", Files.readString(r.resolve("Ref.md")));
        assertEquals(Map.of("Old", List.of("Ref.md")), service.unresolved());
    }

    @Test
    void renameFolderMovesChildrenAndRewritesLinks() throws Exception {
        Path r = root();
        service.create("a/x.md", "", false);
        service.create("b/x.md", "", false);
        service.create("Ref.md", "[[a/x]] [[b/x]]", false);
        service.rename("a", "c", true);
        assertEquals("[[c/x]] [[b/x]]", Files.readString(r.resolve("Ref.md")));
        assertTrue(Files.exists(r.resolve("c/x.md")));
    }

    @Test
    void deleteMovesToVaultTrash() throws Exception {
        Path r = root();
        service.create("Gone.md", "bye", false);
        assertEquals(".trash/Gone.md", service.delete("Gone.md"));
        service.create("Gone.md", "again", false);
        assertEquals(".trash/Gone 1.md", service.delete("Gone.md"));
        assertEquals("bye", Files.readString(r.resolve(".trash/Gone.md")));
        assertTrue(service.tree().isEmpty());
    }

    @Test
    void searchByNameContentAndTag() throws Exception {
        root();
        service.create("Lease review.md", "nothing", false);
        service.create("Memo.md", "The lease term is five years #contract/lease", false);
        List<VaultService.SearchHit> hits = service.search("lease", 10);
        assertEquals("Lease review.md", hits.get(0).path());
        assertTrue(hits.get(0).nameMatch());
        assertEquals("Memo.md", hits.get(1).path());
        assertTrue(hits.get(1).snippet().contains("lease term"));
        assertEquals("Memo.md", service.search("#contract", 10).get(0).path());
    }

    @Test
    void externalEditsAreIndexedAndAnnounced() throws Exception {
        Path r = root();
        service.create("Target.md", "", false);
        // 模拟 Obsidian 直接写盘：经监听事件进入索引，并推送 vault_changed
        Files.writeString(r.resolve("FromObsidian.md"), "Link to [[Target]]");
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline && service.backlinks("Target.md").isEmpty()) {
            Thread.sleep(100);
        }
        assertEquals("FromObsidian.md", service.backlinks("Target.md").get(0).source());
        // 索引在锁内更新、事件在锁外发出：等到事件真正发出再断言（Linux CI 上曾先看到反向链接、后到事件）
        verify(events, timeout(5_000).atLeastOnce()).changed(argThat(l -> l.contains("FromObsidian.md")));

        // .obsidian 里的改动不触发
        Files.createDirectories(r.resolve(".obsidian"));
        Files.writeString(r.resolve(".obsidian/workspace.json"), "{}");
        Thread.sleep(1500);
        verify(events, never()).changed(argThat(l -> l.stream().anyMatch(p -> p.startsWith(".obsidian"))));
    }

    @Test
    void rootTeamMemoryFolderCannotBeRenamedButNestedAndNotesInsideCan() throws Exception {
        Path r = root();
        service.create("AI Memory", null, true);
        service.create("AI Memory/Rule.md", "# Rule", false);
        service.create("Notes/AI Memory", null, true);

        VaultService.VaultException e1 = assertThrows(VaultService.VaultException.class,
                () -> service.rename("AI Memory", "Custom Rules", true));
        assertEquals("system_folder", e1.code());
        VaultService.VaultException e2 = assertThrows(VaultService.VaultException.class,
                () -> service.rename("ai memory", "Custom Rules", true));
        assertEquals("system_folder", e2.code());
        assertTrue(Files.isDirectory(r.resolve("AI Memory")));

        assertEquals("AI Memory/Renamed Rule.md",
                service.rename("AI Memory/Rule.md", "AI Memory/Renamed Rule.md", true).path());
        assertEquals("Notes/My Archive",
                service.rename("Notes/AI Memory", "Notes/My Archive", true).path());
    }
}
