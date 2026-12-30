// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import com.checkba.service.ai.memory.document.RemoteMemoryOrganizationGateway;
import com.checkba.service.vault.VaultEventService;
import com.checkba.service.vault.VaultKnowledgeService;
import com.checkba.service.vault.VaultService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** The synced folder of a team stays on the computer of somebody who left; the AI no longer uses it (dev-board#2669). */
class LeftTeamMemoryTest {

    private static final MemorySpaceView NO_TEAM = MemorySpaceView.unavailable("team", "Team", "no_team");

    private static final Map<String, Object> NOT_IN_A_TEAM = new HashMap<>();
    static {
        NOT_IN_A_TEAM.put("team", null);
        NOT_IN_A_TEAM.put("invites", List.of());
    }

    @TempDir
    Path tmp;

    private final Map<String, String> store = new HashMap<>();
    private final FakeVaultServer server = new FakeVaultServer();
    private final RemoteMemoryOrganizationGateway website = mock(RemoteMemoryOrganizationGateway.class);
    private final AccountService account = mock(AccountService.class);
    private ObjectProvider<AccountService> accounts;
    private VaultSyncApi api;
    private VaultService vault;
    private VaultSyncService sync;
    private VaultMemoryGateway memory;
    private VaultKnowledgeService knowledge;
    private Path teamFolder;
    private String oldHome;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void aMemberWithASyncedTeamFolder() throws Exception {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        store.put("vault.scope", FakeVaultServer.VAULT + "\nAcme Legal");
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        accounts = mock(ObjectProvider.class);
        when(accounts.getIfAvailable()).thenReturn(account);
        when(account.fetchTeam()).thenThrow(new RuntimeException("offline"));
        VaultEventService events = new VaultEventService();
        vault = new VaultService(settings, accounts, events);
        sync = new VaultSyncService(vault, events, accounts, false);
        server.client("other", false).putFile(FakeVaultServer.VAULT, "AI Memory/落款规范.md", "# 落款规范\n\n律师函落款写律所全称。\n", 0, "k1");
        api = spy(server.client("me", false));
        sync.setApiForTest(api);
        assertEquals("idle", sync.syncNow().state());
        teamFolder = vault.root();
        memory = new VaultMemoryGateway(website, sync, vault, com.checkba.service.vault.VaultAiMarksTest.nothing());
        knowledge = new VaultKnowledgeService(vault, com.checkba.service.vault.VaultAiMarksTest.nothing());
        ReflectionTestUtils.setField(knowledge, "localMode", true);
        assertTrue(theAiUsesTheTeam(MemorySpaceView.unavailable("team", "Team", "shared_unavailable")), "offline: as before");
    }

    @AfterEach
    void tearDown() {
        sync.shutdown();
        vault.shutdown();
        System.setProperty("user.home", oldHome);
    }

    /** What one turn of a conversation takes from the team when the website answers like this. */
    private boolean theAiUsesTheTeam(MemorySpaceView answer) {
        when(website.listSpaces(1L)).thenReturn(List.of(answer));
        MemorySpaceView team = memory.listSpaces(1L).get(0);
        boolean index = team.available() && FakeVaultServer.VAULT.equals(team.id())
                && memory.read(1L, team.id(), "remember.md").content().contains("落款规范");
        boolean notes = knowledge.contextBlock("律师函落款怎么写", false).contains("律所全称");
        assertEquals(index, notes, "memory and notes come from the same folder");
        return index;
    }

    private void theFilesStay() throws Exception {
        assertTrue(Files.readString(teamFolder.resolve("AI Memory/落款规范.md")).contains("律所全称"));
        assertEquals(teamFolder.toString(), vault.info(false).leftPath(), "the knowledge base can say so");
    }

    @Test
    void whoLeftTheTeamNoLongerHasItsMemoryInTheNextTurn() throws Exception {
        assertNull(vault.info(false).leftPath());
        assertFalse(theAiUsesTheTeam(NO_TEAM));
        assertNull(sync.localVault());
        verify(website, never()).read(1L, FakeVaultServer.VAULT, "remember.md");
        theFilesStay();
        assertEquals("personal", vault.scope());
        // the website is away again: still not back
        assertFalse(theAiUsesTheTeam(MemorySpaceView.unavailable("team", "Team", "shared_unavailable")));
    }

    @Test
    void whoIsInAnotherTeamNowNoLongerHasTheMemoryOfTheOldOne() throws Exception {
        assertFalse(theAiUsesTheTeam(new MemorySpaceView("team:t2", "team", "Beta", true, true, true, null)));
        assertEquals("team:t2", vault.scope());
        theFilesStay();
    }

    @Test
    void nothingChangesWhenTheWebsiteCannotBeReachedOrTheAccountIsStillInTheTeam() throws Exception {
        for (String reason : List.of("shared_unavailable", "not_connected", "offline")) {
            assertTrue(theAiUsesTheTeam(MemorySpaceView.unavailable("team", "Team", reason)), reason);
        }
        assertTrue(theAiUsesTheTeam(new MemorySpaceView(FakeVaultServer.VAULT, "team", "Acme Legal", true, true, true, null)));
        assertNull(vault.info(false).leftPath());
    }

    @Test
    void itIsCheckedWhileTheAppRunsAlsoWhenSyncIsPaused() throws Exception {
        sync.setPaused(true);
        sync.runOnce(false);
        assertEquals(FakeVaultServer.VAULT, vault.scope(), "offline: as before");
        reset(account);
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t1", "name", "Acme Legal")));
        sync.runOnce(false);
        sync.runOnce(false);
        verify(account, times(1)).fetchTeam(); // not at every round
        assertEquals(FakeVaultServer.VAULT, vault.scope());

        reset(account);
        when(account.fetchTeam()).thenReturn(NOT_IN_A_TEAM);
        ReflectionTestUtils.setField(vault, "answeredAt", System.currentTimeMillis() - 24 * 60 * 60 * 1000L);
        sync.runOnce(false);
        assertEquals("personal", vault.scope());
        theFilesStay();
    }

    @Test
    void whenTheServerRefusesTheSyncTheTeamIsLookedUpAtOnce() throws Exception {
        ReflectionTestUtils.setField(vault, "answeredAt", System.currentTimeMillis());
        doThrow(new VaultSyncApi.ApiException(403, "forbidden", null, null)).when(api).vaults();
        sync.syncNow();
        assertEquals(FakeVaultServer.VAULT, vault.scope(), "the lookup itself is offline: as before");
        reset(account);
        when(account.fetchTeam()).thenReturn(NOT_IN_A_TEAM);
        sync.syncNow();
        assertEquals("personal", vault.scope());
        theFilesStay();
    }

    @Test
    void whoComesBackHasTheMemoryAgain() throws Exception {
        assertFalse(theAiUsesTheTeam(NO_TEAM));
        reset(account);
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "team:t1".substring(5), "name", "Acme Legal")));
        assertNull(vault.info(true).leftPath());
        sync.syncNow();
        assertTrue(theAiUsesTheTeam(new MemorySpaceView(FakeVaultServer.VAULT, "team", "Acme Legal", true, true, true, null)));
    }

    @Test
    void thePersonalKnowledgeBaseIsNotTouched() {
        store.put("vault.scope", "personal\n");
        ReflectionTestUtils.setField(vault, "scopeKey", null);
        vault.teamAnswered(vault.askTeam(), new com.checkba.service.vault.TeamAnswer(FakeVaultServer.VAULT, "Acme Legal"), false);
        assertEquals("personal", vault.scope());
    }

    /** Only a complete answer counts. Whoever is still in the team must not lose anything to a broken one. */
    @Test
    void anIncompleteAnswerChangesNothingAndDoesNotCountAsChecked() throws Exception {
        List<Map<String, Object>> broken = new java.util.ArrayList<>(List.of(Map.of(), Map.of("code", 500, "message", "error"),
                Map.of("invites", List.of()), Map.of("team", true, "invites", List.of()), Map.of("team", Map.of("name", "Acme Legal")),
                Map.of("team", Map.of("id", "", "name", "x")), Map.of("team", Map.of("id", " ")), Map.of("team", Map.of("id", Map.of())),
                Map.of("team", Map.of("id", "../x", "name", "x")), Map.of("team", Map.of("id", "t1")), Map.of("team", Map.of("id", "t2", "name", " "))));
        Map<String, Object> nullOnly = new HashMap<>();
        nullOnly.put("team", null);
        broken.add(nullOnly);
        broken.add(null);
        reset(account);
        for (Map<String, Object> body : broken) {
            when(account.fetchTeam()).thenReturn(body);
            ReflectionTestUtils.setField(vault, "answeredAt", 0L);
            sync.runOnce(false);
            assertEquals(FakeVaultServer.VAULT, vault.scope(), String.valueOf(body));
            assertEquals(0L, ReflectionTestUtils.getField(vault, "answeredAt"), "asked again soon: " + body);
            vault.info(true);
            assertEquals(FakeVaultServer.VAULT, vault.scope(), String.valueOf(body));
        }
        for (List<MemorySpaceView> spaces : List.of(List.<MemorySpaceView>of(), List.of(NO_TEAM, NO_TEAM),
                List.of(MemorySpaceView.unavailable("firm", "Firm", "no_firm")),
                List.of(new MemorySpaceView("", "team", "Acme Legal", true, true, true, null)),
                List.of(new MemorySpaceView(null, "team", "Acme Legal", true, true, true, null)),
                List.of(new MemorySpaceView("team:t2", "team", null, true, true, true, null)),
                List.of(new MemorySpaceView("firm:f1", "team", "Acme Legal", true, true, true, null)),
                List.of(new MemorySpaceView("team:t2", "team", "Acme Legal", false, false, false, "no_team")),
                List.of(MemorySpaceView.unavailable("team", "Team", null)))) {
            when(website.listSpaces(1L)).thenReturn(spaces);
            assertTrue(memory.listSpaces(1L).stream().anyMatch(s -> s.available() && FakeVaultServer.VAULT.equals(s.id())), spaces.toString());
            assertEquals(FakeVaultServer.VAULT, vault.scope(), spaces.toString());
        }
    }

    @Test
    void anOlderAnswerNeverOverrulesANewerOne() throws Exception {
        // a check has asked, the answer is still on its way, and a turn hears meanwhile that the account left
        reset(account);
        when(account.fetchTeam()).thenAnswer(call -> {
            assertFalse(theAiUsesTheTeam(NO_TEAM));
            return Map.of("team", Map.of("id", "t1", "name", "Acme Legal"));
        });
        vault.refreshScope();
        assertEquals("personal", vault.scope());

        // the other way round: an old "no team" after a newer "still in the team"
        reset(account);
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t1", "name", "Acme Legal")));
        vault.info(true);
        when(website.listSpaces(1L)).thenAnswer(call -> {
            vault.refreshScope();
            return List.of(NO_TEAM);
        });
        List<MemorySpaceView> turn = memory.listSpaces(1L);
        assertEquals(FakeVaultServer.VAULT, vault.scope());
        // but this turn heard "no team": the folder left on the computer does not stand in for it
        assertTrue(turn.stream().noneMatch(s -> s.available() && FakeVaultServer.VAULT.equals(s.id())), turn.toString());
    }

    @Test
    void theFirstAnswerDoesNotWaitForTheWebsite() throws Exception {
        var asking = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        reset(account);
        when(account.fetchTeam()).thenAnswer(call -> {
            asking.countDown();
            release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            return NOT_IN_A_TEAM;
        });
        VaultSyncService started = new VaultSyncService(vault, new VaultEventService(), accounts, false); // the app was just started
        started.setApiForTest(server.client("me", false));
        Thread check = new Thread(() -> started.runOnce(false));
        try {
            check.start();
            assertTrue(asking.await(10, java.util.concurrent.TimeUnit.SECONDS));
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> assertNotNull(started.localVault()));
        } finally {
            release.countDown();
            check.join(10_000);
            started.shutdown();
        }
        assertEquals("personal", vault.scope());
    }

    /** The new team has the same name, so its folder would have had the same name too. */
    @Test
    void anotherTeamWithTheSameNameGetsItsOwnFolder() throws Exception {
        assertFalse(theAiUsesTheTeam(new MemorySpaceView("team:t2", "team", "Acme Legal", true, true, true, null)));
        Path second = vault.root();
        assertNotEquals(teamFolder, second);
        assertTrue(second.getFileName().toString().matches("Acme Legal [0-9a-f]{6}"), second.toString());
        assertEquals(List.of(), vault.tree());
        assertEquals(List.of(), vault.search("律所", 10));
        theFilesStay();
        // the same folder again after a start of the app, and the first team still has its own
        ReflectionTestUtils.invokeMethod(vault, "closeRoot");
        assertEquals(second, vault.root());
        reset(account);
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t1", "name", "Acme Legal")));
        assertEquals(teamFolder.toString(), vault.info(true).path());
    }

    /** Earlier versions did not note whose folder it is; the record of the sync tells. */
    @Test
    void aFolderSyncedByAnEarlierVersionIsNotHandedOver() throws Exception {
        store.keySet().removeIf(key -> key.startsWith("vault.folderOwner."));
        store.put("vault.scope", "personal\n");
        ReflectionTestUtils.invokeMethod(vault, "closeRoot");
        ReflectionTestUtils.setField(vault, "scopeKey", null);
        reset(account);
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t2", "name", "Acme Legal")));
        assertNotEquals(teamFolder.toString(), vault.info(true).path());
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t1", "name", "Acme Legal")));
        assertEquals(teamFolder.toString(), vault.info(true).path());
    }

    @Test
    void anOlderAnswerIsDroppedAlsoWhenTheKnowledgeBaseIsPersonalAlready() throws Exception {
        assertFalse(theAiUsesTheTeam(NO_TEAM));
        reset(account);
        when(account.fetchTeam()).thenAnswer(call -> {
            memory.listSpaces(1L); // a newer "no team" while this one is on its way
            return Map.of("team", Map.of("id", "t1", "name", "Acme Legal"));
        });
        assertEquals("personal", vault.info(true).scope());
        assertFalse(theAiUsesTheTeam(NO_TEAM));
    }

    @Test
    void anAnswerWithoutTheNameKeepsTheFolder() throws Exception {
        reset(account);
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t1")));
        vault.info(true);
        ReflectionTestUtils.invokeMethod(vault, "closeRoot");
        ReflectionTestUtils.setField(vault, "scopeKey", null);
        assertEquals(teamFolder, vault.root());
    }

    /** As the website's answer comes over the wire: "no team" counts only when it clearly says that there is none. */
    @Test
    void aRowThatDoesNotSayWhetherItIsAvailableChangesNothing() throws Exception {
        var connection = new AccountService.ConnectionSnapshot("https://example.invalid", "key", "me", 1L);
        when(account.connectionSnapshot()).thenReturn(connection);
        when(account.isCurrentConnection(connection)).thenReturn(true);
        String[] available = {"", ",\"available\":\"bad\"", ",\"available\":null", ",\"available\":false"};
        for (String field : available) {
            var wire = new RemoteMemoryOrganizationGateway(account, null, null, (method, url, headers, body) ->
                    new com.checkba.service.ai.memory.document.MemoryHttpTransport.Reply(200,
                            "{\"code\":200,\"data\":[{\"id\":null,\"scope\":\"team\",\"reason\":\"no_team\"" + field + "}]}"),
                    new com.fasterxml.jackson.databind.ObjectMapper(), true, "", "");
            new VaultMemoryGateway(wire, sync, vault, com.checkba.service.vault.VaultAiMarksTest.nothing()).listSpaces(1L);
            assertEquals(field.endsWith("false") ? "personal" : FakeVaultServer.VAULT, vault.scope(), field);
        }
    }

    /** The sync waits for the server; a turn neither waits for it, nor does leaving the team in this turn. */
    @Test
    void nobodyWaitsWhileTheSyncWaitsForTheServer() throws Exception {
        var events = new VaultEventService();
        ReflectionTestUtils.setField(vault, "events", events);
        VaultSyncService desktop = new VaultSyncService(vault, events, accounts, true);
        var asking = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        VaultSyncApi slow = spy(server.client("me", false));
        doAnswer(call -> {
            asking.countDown();
            release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(slow).vaults();
        desktop.setApiForTest(slow);
        Thread round = new Thread(() -> desktop.runOnce(false));
        try {
            round.start();
            assertTrue(asking.await(10, java.util.concurrent.TimeUnit.SECONDS));
            var turn = new VaultMemoryGateway(website, desktop, vault, com.checkba.service.vault.VaultAiMarksTest.nothing());
            when(website.listSpaces(1L)).thenReturn(List.of(NO_TEAM));
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> assertFalse(turn.listSpaces(1L).get(0).available()));
            assertEquals("personal", vault.scope());
        } finally {
            release.countDown();
            round.join(10_000);
            desktop.shutdown();
        }
    }

    /** A sync takes the team and its folder as one value; leaving at any moment never pairs the team with another folder. */
    @Test
    void leavingWhileASyncIsBeingPreparedMixesNothing() throws Exception {
        for (boolean before : new boolean[]{true, false}) {
            vault.info(false);
            Path personal = Files.createDirectories(teamFolder.resolveSibling("Personal"));
            Files.writeString(personal.resolve("Journal.md"), "private");
            Files.writeString(teamFolder.resolve("Mine.md"), "written just before leaving " + before);
            VaultSyncState state = ((VaultSyncEngine) ReflectionTestUtils.getField(sync, "engine")).state();
            String base = state.files().get("AI Memory/落款规范.md").hash();
            List<String> remote = server.livePaths();
            VaultService real = vault;
            VaultService leaving = mock(VaultService.class, call -> { // the real one, with a departure right before or after the choice
                boolean choice = "teamSelection".equals(call.getMethod().getName());
                if (choice && before) real.teamAnswered(real.askTeam(), new com.checkba.service.vault.TeamAnswer(null, ""), false);
                Object answer = call.getMethod().invoke(real, call.getArguments());
                if (choice && !before) real.teamAnswered(real.askTeam(), new com.checkba.service.vault.TeamAnswer(null, ""), false);
                return answer;
            });
            ReflectionTestUtils.setField(sync, "vault", leaving);
            sync.syncNow();
            assertEquals("personal", vault.scope());
            assertEquals(remote, server.livePaths(), "nothing sent, " + before);
            assertEquals(List.of("Journal.md"), names(personal), "nothing written, " + before);
            assertNotNull(state.base(base), "the state of the old team is as before, " + before);
            ReflectionTestUtils.setField(sync, "vault", vault);
            comeBack();
            Files.delete(teamFolder.resolve("Mine.md"));
            sync.syncNow();
        }
    }

    @Test
    void leavingDuringASyncStopsItBeforeTheNextFile() throws Exception {
        for (int i = 0; i < 4; i++) Files.writeString(teamFolder.resolve("Note " + i + ".md"), "text " + i);
        Path personal = Files.createDirectories(teamFolder.resolveSibling("Personal"));
        Files.writeString(personal.resolve("Journal.md"), "private");
        doAnswer(call -> {
            vault.teamAnswered(vault.askTeam(), new com.checkba.service.vault.TeamAnswer(null, ""), false);
            return call.callRealMethod();
        }).when(api).putFile(anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong(), anyString());
        sync.syncNow();
        assertEquals("personal", vault.scope());
        verify(api, times(1)).putFile(anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong(), anyString());
        assertFalse(server.livePaths().contains("Journal.md"));
        assertEquals(List.of("Journal.md"), names(personal));
        // what was sent is on record, so coming back sends the rest once and makes no copies
        doCallRealMethod().when(api).putFile(anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong(), anyString());
        comeBack();
        sync.syncNow();
        assertEquals(5, server.livePaths().size(), server.livePaths().toString());
        assertEquals(List.of(), sync.status().conflicts());
    }

    @Test
    void theMemoryToolsDoNotTouchAnotherKnowledgeBase() throws Exception {
        VaultService.Selection chosen = sync.localVault().selection();
        Path personal = Files.createDirectories(teamFolder.resolveSibling("Personal/AI Memory"));
        Files.writeString(personal.resolve("落款规范.md"), "# private");
        VaultSyncService stale = mock(VaultSyncService.class); // asked just before the account left
        when(stale.localVault()).thenReturn(new VaultSyncService.LocalVault(chosen));
        VaultMemoryGateway tools = new VaultMemoryGateway(website, stale, vault, com.checkba.service.vault.VaultAiMarksTest.nothing());
        assertFalse(theAiUsesTheTeam(NO_TEAM));
        for (org.junit.jupiter.api.function.Executable call : List.<org.junit.jupiter.api.function.Executable>of(
                () -> tools.read(1L, FakeVaultServer.VAULT, "落款规范.md"), () -> tools.listFiles(1L, FakeVaultServer.VAULT),
                () -> tools.search(1L, FakeVaultServer.VAULT, "private", 5), () -> tools.download(1L, FakeVaultServer.VAULT, "落款规范.md"),
                () -> tools.write(1L, FakeVaultServer.VAULT, "new.md", "x", 0), () -> tools.delete(1L, FakeVaultServer.VAULT, "落款规范.md", 1))) {
            assertEquals(409, assertThrows(com.checkba.service.ai.memory.document.MemoryDocumentException.class, call).status());
        }
        assertEquals(List.of("落款规范.md"), names(personal));
    }

    private void comeBack() throws Exception {
        reset(account);
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t1", "name", "Acme Legal")));
        assertEquals(teamFolder.toString(), vault.info(true).path());
        sync.syncNow();
    }

    private static List<String> names(Path folder) throws Exception {
        try (var files = Files.list(folder)) {
            return files.map(f -> f.getFileName().toString()).filter(n -> !n.startsWith(".")).sorted().toList();
        }
    }

    /** History, folder lock, restore and pause wait for the sync before them. By then another team may be selected. */
    @Test
    void whatWaitedInTheQueueIsNotDoneToAnotherTeam() throws Exception {
        var asking = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {
            asking.countDown();
            release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(api).vaults();
        var pool = java.util.concurrent.Executors.newCachedThreadPool();
        try {
            pool.submit(sync::syncNow);
            assertTrue(asking.await(10, java.util.concurrent.TimeUnit.SECONDS));
            List<java.util.concurrent.Callable<?>> calls = List.of(() -> sync.history("AI Memory/落款规范.md", null, 10),
                    () -> sync.lockFolder("AI Memory", true), () -> sync.revert("AI Memory/落款规范.md", 1), () -> sync.setPaused(true));
            var waiting = calls.stream().map(pool::submit).toList();
            var round = (java.util.concurrent.locks.ReentrantLock) ReflectionTestUtils.getField(sync, "round");
            for (int i = 0; i < 500 && round.getQueueLength() < 4; i++) Thread.sleep(10);
            assertEquals(4, round.getQueueLength());
            vault.teamAnswered(vault.askTeam(), new com.checkba.service.vault.TeamAnswer("team:t2", "Beta"), false);
            release.countDown();
            for (var call : waiting) {
                Throwable refused = assertThrows(java.util.concurrent.ExecutionException.class, () -> call.get(10, java.util.concurrent.TimeUnit.SECONDS)).getCause();
                assertEquals("vault_changed", ((VaultSyncApi.ApiException) refused).code());
            }
        } finally {
            release.countDown();
            pool.shutdown();
        }
        verify(api, never()).history(anyString(), anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt());
        verify(api, never()).lock(anyString(), anyString());
        verify(api, never()).revert(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyLong(), anyString());
        assertFalse(sync.status().paused());
    }

    /** Another person signs in on the same computer: that is not leaving a team, and the line about the files is not for them. */
    @Test
    void theLineIsOnlyForThePersonWhoLeft() throws Exception {
        reset(account);
        when(account.currentAccountIdOrNull()).thenReturn("anna");
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t1", "name", "Acme Legal")));
        assertNull(vault.info(true).leftPath());
        when(account.currentAccountIdOrNull()).thenReturn("lin");
        when(account.fetchTeam()).thenReturn(Map.of("team", Map.of("id", "t2", "name", "Beta")));
        assertNull(vault.info(true).leftPath(), "Lin never was in the first team");
        when(account.fetchTeam()).thenReturn(NOT_IN_A_TEAM);
        assertTrue(vault.info(true).leftPath().endsWith("Beta"), "but Lin left this one");
        when(account.currentAccountIdOrNull()).thenReturn("anna");
        assertNull(vault.info(true).leftPath());
    }
}
