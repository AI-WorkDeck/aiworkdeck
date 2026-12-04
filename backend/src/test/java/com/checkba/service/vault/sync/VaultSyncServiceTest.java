// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.memory.document.MemoryDocumentException;
import com.checkba.service.ai.memory.document.MemoryFileView;
import com.checkba.service.ai.memory.document.RemoteMemoryOrganizationGateway;
import com.checkba.service.vault.VaultEventService;
import com.checkba.service.vault.VaultService;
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

/** VaultService（真实磁盘）+ VaultSyncService + 内存服务器：状态、暂停、锁定只读、团队记忆落在 AI Memory/。 */
class VaultSyncServiceTest {

    @TempDir
    Path tmp;

    private final Map<String, String> store = new HashMap<>();
    private final FakeVaultServer server = new FakeVaultServer();
    private VaultService vault;
    private VaultSyncService sync;
    private String oldHome;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        store.put("vault.scope", FakeVaultServer.VAULT + "\nAcme Legal");
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        ObjectProvider<AccountService> accounts = mock(ObjectProvider.class);
        VaultEventService events = new VaultEventService();
        vault = new VaultService(settings, accounts, events);
        sync = new VaultSyncService(vault, events, accounts, false);
        vault.setLockGuard(sync::lockedFolderForMe);
    }

    @AfterEach
    void tearDown() {
        sync.shutdown();
        vault.shutdown();
        System.setProperty("user.home", oldHome);
    }

    @Test
    void syncsTheTeamVaultAndReportsStatus() throws Exception {
        FakeVaultServer.Client other = server.client("other", false);
        other.putFile(FakeVaultServer.VAULT, "From team.md", "hello\n", 0, "k1");
        sync.setApiForTest(server.client("me", false));
        vault.create("Mine.md", "mine\n", false);

        VaultSyncService.Status s = sync.syncNow();
        assertEquals("idle", s.state());
        assertEquals(FakeVaultServer.VAULT, s.vaultId());
        assertEquals("member", s.role());
        assertEquals("hello\n", Files.readString(vault.root().resolve("From team.md")));
        assertEquals("mine\n", server.content("Mine.md"));
        assertTrue(vault.root().toString().endsWith("AI WorkDeck Vault/Acme Legal"));
    }

    @Test
    void pausedSyncDoesNothingUntilResumedAndOfflineIsReported() throws Exception {
        FakeVaultServer.Client me = server.client("me", false);
        sync.setApiForTest(me);
        sync.setPaused(true);
        vault.create("Draft.md", "x", false);
        sync.runOnce(false);
        assertTrue(server.livePaths().isEmpty());
        assertEquals("paused", sync.status().state());
        sync.setPaused(false);
        me.offline = true;
        assertEquals("offline", sync.syncNow().state());
        me.offline = false;
        sync.syncNow();
        assertEquals(List.of("Draft.md"), server.livePaths());
    }

    @Test
    void serverWithoutVaultSyncIsQuietlyUnavailableNotAnError() throws Exception {
        FakeVaultServer.Client me = server.client("me", false);
        me.notDeployed = true;
        sync.setApiForTest(me);
        vault.create("Draft.md", "x", false);
        assertEquals("unavailable", sync.syncNow().state());
        // 退避期内定时/改动触发不再请求服务器
        me.notDeployed = false;
        sync.runOnce(false);
        assertEquals("unavailable", sync.status().state());
        assertTrue(server.livePaths().isEmpty());
        // 本机知识库照常读写，团队记忆仍走原来的官网接口（本地 vault 未完成首次同步）
        assertNull(sync.localVault());
        vault.write("Draft.md", "y", vault.read("Draft.md").revision());
        // 手动「立即同步」或退避到期后，站点部署了就恢复正常同步
        assertEquals("idle", sync.syncNow().state());
        assertEquals(List.of("Draft.md"), server.livePaths());
    }

    @Test
    void lockedFolderIsReadOnlyInTheLocalVault() throws Exception {
        FakeVaultServer.Client admin = server.client("admin", true);
        admin.putFile(FakeVaultServer.VAULT, "Clients/Acme.md", "v1\n", 0, "k1");
        admin.lock(FakeVaultServer.VAULT, "Clients");
        sync.setApiForTest(server.client("me", false));
        sync.syncNow();

        VaultService.NoteView n = vault.read("Clients/Acme.md");
        assertTrue(n.readOnly());
        assertEquals("folder_locked", n.readOnlyReason());
        VaultService.VaultException e = assertThrows(VaultService.VaultException.class,
                () -> vault.write("Clients/Acme.md", "edit", n.revision()));
        assertEquals("folder_locked", e.code());
        assertEquals(1, sync.status().locks().size());
    }

    @Test
    void teamMemoryReadsAndWritesTheVaultAiMemoryFolder() throws Exception {
        FakeVaultServer.Client other = server.client("other", false);
        other.putFile(FakeVaultServer.VAULT, "AI Memory/preferences.md", "# Preferences\nUse formal Chinese.\n", 0, "k1");
        sync.setApiForTest(server.client("me", false));
        sync.syncNow();

        RemoteMemoryOrganizationGateway remote = mock(RemoteMemoryOrganizationGateway.class);
        VaultMemoryGateway memory = new VaultMemoryGateway(remote, sync, vault);
        List<MemoryFileView> files = memory.listFiles(1L, FakeVaultServer.VAULT);
        assertEquals(1, files.size());
        assertEquals("preferences.md", files.get(0).path());
        assertEquals("Preferences", files.get(0).title());

        MemoryFileView f = memory.read(1L, FakeVaultServer.VAULT, "preferences.md");
        memory.write(1L, FakeVaultServer.VAULT, "preferences.md", f.content() + "Cite statutes.\n", f.revision());
        MemoryDocumentException stale = assertThrows(MemoryDocumentException.class,
                () -> memory.write(1L, FakeVaultServer.VAULT, "preferences.md", "x", f.revision()));
        assertEquals(409, stale.status());
        memory.write(1L, FakeVaultServer.VAULT, "clients/acme.md", "# Acme\n", 0);
        sync.syncNow();
        assertEquals("# Preferences\nUse formal Chinese.\nCite statutes.\n", server.content("AI Memory/preferences.md"));
        assertEquals("# Acme\n", server.content("AI Memory/clients/acme.md"));
        verifyNoInteractions(remote); // 本地已同步时不走官网记忆接口

        // 律所记忆等其他空间仍走官网
        memory.listFiles(1L, "firm:f1");
        verify(remote).listFiles(1L, "firm:f1");
    }

    @Test
    void signOutStopsSyncImmediatelyAndKeepsLocalFiles() throws Exception {
        FakeVaultServer.Client me = server.client("me", false);
        sync.setApiForTest(me);
        vault.create("Kept.md", "keep me\n", false);
        sync.syncNow();
        sync.signedOutForTest = true;
        assertEquals("signed_out", sync.status().state());
        vault.create("After.md", "x", false);
        assertEquals("signed_out", sync.syncNow().state());
        assertEquals(List.of("Kept.md"), server.livePaths());
        assertEquals("keep me\n", Files.readString(vault.root().resolve("Kept.md")));
        sync.signedOutForTest = false;
        sync.syncNow();
        assertEquals(List.of("After.md", "Kept.md"), server.livePaths());
    }

    /** 本机所有团队 vault 的合并基底文件（团队笔记的明文副本）。 */
    private List<Path> mergeBases() throws Exception {
        Path home = tmp.resolve("home/.aiworkdeck/vault-sync");
        if (!Files.isDirectory(home)) return List.of();
        try (var s = Files.walk(home)) {
            return s.filter(Files::isRegularFile).filter(p -> p.getParent().getFileName().toString().equals("bases")).toList();
        }
    }

    @Test
    void signOutDeletesThePlaintextMergeBases() throws Exception {
        sync.setApiForTest(server.client("me", false));
        vault.create("Client memo.md", "privileged text\n", false);
        sync.syncNow();
        assertFalse(mergeBases().isEmpty(), "a synced note leaves a merge base");
        // 断开账户（AccountSwitchCleanup.afterDisconnect 调这里）：当场删掉
        sync.clearMergeBases();
        assertEquals(List.of(), mergeBases());
        // 登录过期等不经断开账户的退出：下一轮发现未登录同样删掉
        vault.create("Second memo.md", "more privileged text\n", false);
        sync.syncNow();
        assertFalse(mergeBases().isEmpty());
        sync.signedOutForTest = true;
        sync.syncNow();
        assertEquals(List.of(), mergeBases());
        // 本地笔记不动
        assertEquals("privileged text\n", Files.readString(vault.root().resolve("Client memo.md")));
    }

    @Test
    void switchingAccountsDropsTheOldAccountsMergeBases() throws Exception {
        Path dir = tmp.resolve("state");
        VaultSyncState st = VaultSyncState.load(dir, FakeVaultServer.VAULT, "/v", "account-a");
        st.putBase("a".repeat(64), "account A's note");
        st.save();
        assertEquals("account A's note", VaultSyncState.load(dir, FakeVaultServer.VAULT, "/v", "account-a").base("a".repeat(64)));
        assertNull(VaultSyncState.load(dir, FakeVaultServer.VAULT, "/v", "account-b").base("a".repeat(64)));
    }

    @Test
    void personalVaultIsNeverSynced() throws Exception {
        store.put("vault.scope", "personal\n");
        sync.setApiForTest(server.client("me", false));
        vault.create("Private.md", "x", false);
        assertEquals("off", sync.syncNow().state());
        assertTrue(server.livePaths().isEmpty());
    }
}
