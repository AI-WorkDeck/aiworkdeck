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
    void writeChecksExpectedRevision() throws Exception {
        Path r = root();
        service.create("Note.md", "v1", false);
        VaultService.NoteView v = service.read("Note.md");
        long rev = service.write("Note.md", "v2", v.revision());
        assertEquals("v2", Files.readString(r.resolve("Note.md")));

        // Obsidian 在此期间改了文件
        Files.writeString(r.resolve("Note.md"), "from obsidian");
        Files.setLastModifiedTime(r.resolve("Note.md"), java.nio.file.attribute.FileTime.fromMillis(rev + 5000));
        VaultService.ConflictException c = assertThrows(VaultService.ConflictException.class,
                () -> service.write("Note.md", "v3", rev));
        assertEquals(rev + 5000, c.currentRevision());
        assertEquals("from obsidian", Files.readString(r.resolve("Note.md")));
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
        verify(events, atLeastOnce()).changed(argThat(l -> l.contains("FromObsidian.md")));

        // .obsidian 里的改动不触发
        Files.createDirectories(r.resolve(".obsidian"));
        Files.writeString(r.resolve(".obsidian/workspace.json"), "{}");
        Thread.sleep(1500);
        verify(events, never()).changed(argThat(l -> l.stream().anyMatch(p -> p.startsWith(".obsidian"))));
    }
}
