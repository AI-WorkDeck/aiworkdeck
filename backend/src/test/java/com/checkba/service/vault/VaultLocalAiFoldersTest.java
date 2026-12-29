// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import java.util.Optional;
import org.springframework.test.util.ReflectionTestUtils;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.feedback.FeedbackContextCollector;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.util.CapturedLogs;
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
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Folders only AI on this computer may read (dev-board#3009): whatever happens to the list, it never opens a folder by itself. */
class VaultLocalAiFoldersTest {

    @TempDir
    Path tmp;

    private final Map<String, String> store = new HashMap<>();
    private final ProjectStorageResolver storage = mock(ProjectStorageResolver.class);
    private SystemSettingService settings;
    private VaultService vault;
    private VaultLocalAiFolders folders;
    private String oldHome;
    private Path root;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), any())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        ObjectProvider<AccountService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mock(AccountService.class));
        vault = new VaultService(settings, provider, mock(VaultEventService.class));
        root = Path.of(vault.info(false).path());
        vault.create("Matters/Acme", null, true);
        vault.create("Public", null, true);
        vault.create("Matters/Acme/Retainer.md", "fee", false);
        vault.create("Public/Guide.md", "open", false);
        restart();
    }

    @AfterEach
    void tearDown() {
        folders.disconnect();
        vault.shutdown();
        System.setProperty("user.home", oldHome);
    }

    /** What the next start of the program, or the next look after the short cache, sees. */
    private void restart() {
        if (folders != null) folders.disconnect();
        folders = new VaultLocalAiFolders(vault, settings, storage, true);
        folders.connect();
    }

    private Path list() {
        return root.resolve(VaultLocalAiFolders.FILE);
    }

    private void write(String json) throws Exception {
        Files.writeString(list(), json);
        restart();
    }

    private boolean closed(String rel) {
        return folders.covers(root.resolve(rel));
    }

    @Test
    void aFolderCoversItsSubfoldersAndNothingElse() throws Exception {
        assertFalse(closed("Matters/Acme/Retainer.md"));
        folders.set("Matters", true);
        assertTrue(closed("Matters/Acme/Retainer.md"));
        assertTrue(closed("matters/ACME/Retainer.md"), "the disk ignores letter case");
        assertFalse(closed("Public/Guide.md"));
        assertFalse(closed("Matters 2/x.md"));
        assertTrue(closed(VaultLocalAiFolders.FILE), "the list names the folders");
        assertTrue(closed(VaultService.TRASH + "/Retainer.md"), "deleted notes may come from there");
        restart();
        assertTrue(closed("Matters/Acme/Retainer.md"));
        folders.set("Matters", false);
        assertFalse(closed("Matters/Acme/Retainer.md"));
        assertEquals("not_found", assertThrows(VaultService.VaultException.class, () -> folders.set("Nowhere", true)).code());
    }

    @Test
    void aDamagedListClosesTheWholeVaultUntilItIsWrittenAnew() throws Exception {
        folders.set("Matters", true);
        for (String damaged : List.of("", "{", "{}", "[]", "{\"folders\":\"Matters\"}", "{\"folders\":[1]}", "{\"folders\":[\"\"]}",
                "{\"folders\":[\"../Matters\"]}", "{\"folders\":[]} x", "{\"folders\":[],\"folders\":[]}", "{\"version\":2,\"folders\":[]}",
                "{\"revision\":-1,\"folders\":[]}", "{\"revision\":\"9\",\"folders\":[]}", "{\"folders\":[],\"released\":\"Matters\"}", "{\"folders\":[],\"gone\":[3]}")) {
            write(damaged);
            assertTrue(folders.state().unreadable(), damaged);
            assertTrue(closed("Public/Guide.md"), damaged);
            assertEquals("local_ai_list_unreadable", assertThrows(VaultService.VaultException.class, () -> folders.set("Public", false)).code());
        }
        assertFalse(folders.rewrite(true).unreadable());
        assertEquals(List.of("Matters"), folders.state().folders(), "from what this computer remembers");
        assertTrue(closed("Matters/Acme/Retainer.md"));
        assertFalse(closed("Public/Guide.md"));
    }

    @Test
    void aLostOrShorterListKeepsTheFolderClosedUntilConfirmed() throws Exception {
        vault.create("Second", null, true);
        folders.set("Matters", true);
        folders.set("Second", true);
        write("{\"folders\":[\"Second\"]}");
        assertEquals(List.of("Matters"), folders.state().unlisted());
        assertTrue(closed("Matters/Acme/Retainer.md"));

        Files.delete(list());
        restart();
        assertEquals(2, folders.state().unlisted().size());
        assertTrue(closed("Matters/Acme/Retainer.md"));
        assertTrue(closed("Second/x.md"));

        folders.set("Matters", true);   // keep
        folders.set("Second", false);   // confirmed: cloud AI may read it
        assertEquals(List.of("Matters"), folders.state().folders());
        assertTrue(folders.state().unlisted().isEmpty());
        assertFalse(closed("Second/x.md"));
    }

    @Test
    void aListedFolderThatVanishesClosesTheWholeVault() throws Exception {
        folders.set("Matters", true);
        Files.move(root.resolve("Matters"), root.resolve("Renamed outside"));
        restart();
        assertEquals(List.of("Matters"), folders.state().missing());
        assertTrue(closed("Renamed outside/Acme/Retainer.md"));
        assertTrue(closed("Public/Guide.md"));
        folders.set("Matters", false);
        assertFalse(closed("Public/Guide.md"));
    }

    private void lose(String folder) throws Exception {
        try (var all = Files.walk(root.resolve(folder))) {
            for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }

    /** What a colleague's computer makes of the list it is sent: its own memory, the same files. */
    private Map<String, String> colleague() {
        return new HashMap<>(store);
    }

    private void on(Map<String, String> computer) {
        store.keySet().removeIf(k -> k.equals(VaultLocalAiFolders.SEEN_KEY));
        String seen = computer.get(VaultLocalAiFolders.SEEN_KEY);
        if (seen != null) store.put(VaultLocalAiFolders.SEEN_KEY, seen);
        restart();
    }

    @Test
    void offTheListAndOffTheDiskItStaysClosedUntilTheLawyerSaysItIsGone() throws Exception {
        folders.set("Matters", true);
        String full = Files.readString(list());
        // Renamed in the file manager, and an older list from sync no longer names it
        Files.move(root.resolve("Matters"), root.resolve("Renamed outside"));
        write("{\"folders\":[]}");
        for (int look = 0; look < 3; look++) {
            assertEquals(List.of("Matters"), folders.state().missing());
            assertTrue(folders.state().unlisted().isEmpty());
            assertTrue(closed("Renamed outside/Acme/Retainer.md"));
            assertTrue(folders.current().covers("Renamed outside/Acme/Retainer.md"));
            if (look == 0) Files.delete(list()); // the list is lost as well
            restart();
        }
        Files.writeString(list(), full); // and comes back
        restart();
        assertTrue(closed("Renamed outside/Acme/Retainer.md"));

        folders.set("Matters", false);
        assertFalse(closed("Renamed outside/Acme/Retainer.md"));
        restart();
        assertFalse(closed("Renamed outside/Acme/Retainer.md"));
        assertTrue(folders.state().missing().isEmpty());

        vault.create("Matters", null, true); // it turns up after all
        restart();
        assertEquals(List.of("Matters"), folders.state().unlisted());
        assertTrue(closed("Matters/x.md"));
        assertFalse(closed("Public/Guide.md"));
    }

    @Test
    void theShortCacheDoesNotForgetEither() throws Exception {
        folders.set("Matters", true);
        assertTrue(closed("Matters/Acme/Retainer.md"));
        lose("Matters");
        Files.delete(list());
        Thread.sleep(2_100);
        assertTrue(closed("Public/Guide.md"), "same run of the program, next look");
        assertEquals(List.of("Matters"), folders.state().missing());
    }

    @Test
    void whatTheLawyerDidReachesTheOtherComputersWithTheList() throws Exception {
        folders.set("Matters/Acme", true);
        folders.set("Public", true);
        var other = colleague();
        vault.rename("Matters", "Cases", true);
        folders.set("Public", false);
        var mine = colleague();

        on(other); // moved and lifted on another computer: nothing to confirm here
        assertEquals(List.of("Cases/Acme"), folders.state().folders());
        assertTrue(folders.state().missing().isEmpty() && folders.state().unlisted().isEmpty(), folders.state().toString());
        assertTrue(closed("Cases/Acme/Retainer.md"));
        assertFalse(closed("Public/Guide.md"));

        on(other); // the list arrives before the files: the old place is still closed
        vault.create("Matters/Acme", null, true);
        restart();
        assertTrue(closed("Matters/Acme/Retainer.md"));

        on(mine);
        folders.set("Public", true);
        folders.set("Public", false);
        String lifted = Files.readString(list());
        folders.set("Public", true);
        write(lifted); // an older list comes back: what it lifted then no longer counts
        assertEquals(List.of("Public"), folders.state().unlisted().stream().filter("Public"::equals).toList());
        assertTrue(closed("Public/Guide.md"));
    }

    @Test
    void aDeletedFolderThatComesBackIsAskedAbout() throws Exception {
        folders.set("Matters", true);
        vault.delete("Matters");
        restart();
        assertFalse(closed("Public/Guide.md"));
        store.remove(VaultLocalAiFolders.SEEN_KEY); // even on a computer that never saw it
        vault.create("Matters/Acme", null, true);
        restart();
        assertEquals(List.of("Matters"), folders.state().unlisted());
        assertTrue(closed("Matters/Acme/x.md"));
    }

    @Test
    void aMissingFolderIsNotTakenAlongWhenItsParentIsMoved() throws Exception {
        folders.set("Matters/Acme", true);
        Files.move(root.resolve("Matters/Acme"), root.resolve("Matters/Elsewhere"));
        restart();
        vault.rename("Matters", "Cases", true);
        restart();
        assertEquals(List.of("Matters/Acme"), folders.state().missing());
        assertTrue(closed("Cases/Elsewhere/Retainer.md"));
    }

    @Test
    void aDamagedMemoryIsNotAnEmptyOne() throws Exception {
        for (String damaged : List.of(" ", "x", "[]", "{\"a\":1}", "{\"/v\":{\"folders\":{}}}", "{\"/v\":{\"revision\":1,\"folders\":{\"M\":true}}}",
                "{\"/v\":{\"revision\":1,\"folders\":{\"M\":\"MAYBE\"}}}", "{} {}")) {
            store.put(VaultLocalAiFolders.SEEN_KEY, damaged);
            restart();
            assertTrue(folders.state().unreadable(), damaged);
            assertFalse(folders.state().listDamaged(), damaged);
            assertTrue(closed("Public/Guide.md"), damaged);
            assertTrue(folders.current().all(), damaged);
            assertTrue(folders.concerns(1L) && folders.overlaps(1L), damaged);
        }
        assertFalse(folders.rewrite(false).unreadable(), "this computer's own memory: no administrator needed");
        assertFalse(closed("Public/Guide.md"));
        Files.writeString(list(), "x");
        restart();
        assertEquals("forbidden", assertThrows(VaultService.VaultException.class, () -> folders.rewrite(false)).code());
    }

    @Test
    void aCheckThatFailsCountsAsClosed() throws Exception {
        ProjectFile row = folder(1L, null, "a.md");
        row.setFilePath("projects/5/a.md");
        when(storage.projectRoot(5L)).thenReturn(Files.createDirectories(tmp.resolve("case")));
        when(storage.resolve("projects/5/a.md")).thenReturn(tmp.resolve("case/a.md"));
        assertFalse(folders.covers(row) || folders.concerns(5L) || folders.overlaps(5L));

        when(storage.resolve("projects/5/a.md")).thenThrow(new IllegalStateException("synthetic"));
        assertTrue(folders.covers(row));
        when(storage.hasLocalRootForVersionLock(5L)).thenThrow(new IllegalStateException("database away"));
        assertTrue(folders.covers(row) && folders.concerns(5L) && folders.overlaps(5L));

        // A row without any place on this computer is not a failed check, unless something is listed
        doThrow(new com.checkba.storage.StorageException("no such project")).when(storage).hasLocalRootForVersionLock(5L);
        assertFalse(folders.covers(row) || folders.concerns(5L) || folders.overlaps(5L));
        folders.set("Matters", true);
        assertTrue(folders.covers(row) && folders.concerns(5L) && folders.overlaps(5L));
        folders.set("Matters", false);

        // The settings cannot be read or written
        when(settings.get(eq(VaultLocalAiFolders.SEEN_KEY), any())).thenThrow(new IllegalStateException("database away"));
        restart();
        assertTrue(closed("Public/Guide.md") && folders.current().all() && folders.state().unreadable());
    }

    /** dev-board#3009: the phone is told apart "it lies there" and "could not tell"; everybody else goes on treating both as closed. */
    @Test
    void whoAsksCanTellAClosedPlaceFromAFailedLookUp() throws Exception {
        when(storage.projectRoot(1L)).thenReturn(root.resolve("Matters"));
        when(storage.projectRoot(2L)).thenReturn(Files.createDirectories(tmp.resolve("case")));
        assertFalse(folders.overlapsOrThrow(1L));
        folders.set("Matters/Acme", true);
        assertTrue(folders.overlapsOrThrow(1L));
        assertFalse(folders.overlapsOrThrow(2L));

        when(storage.hasLocalRootForVersionLock(2L)).thenThrow(new IllegalStateException("database away"));
        cannotTell(2L);
        doThrow(new com.checkba.storage.StorageException("no such project")).when(storage).hasLocalRootForVersionLock(3L);
        cannotTell(3L);
        assertTrue(folders.overlapsOrThrow(1L));

        String good = Files.readString(list());
        write("{");
        cannotTell(1L);
        write(good);
        assertTrue(folders.overlapsOrThrow(1L));
        when(settings.get(eq(VaultLocalAiFolders.SEEN_KEY), any())).thenThrow(new IllegalStateException("database away"));
        restart();
        cannotTell(1L);
    }

    private void cannotTell(Long project) {
        assertThrows(RuntimeException.class, () -> folders.overlapsOrThrow(project));
        assertTrue(folders.overlaps(project));
    }

    @Test
    void aVaultThatCannotBeLookedAtIsClosed() throws Exception {
        VaultService broken = mock(VaultService.class);
        when(broken.rootIfPresent()).thenThrow(new java.io.IOException("disk away"));
        var other = new VaultLocalAiFolders(broken, settings, storage, true);
        assertTrue(other.current().all());
        assertTrue(other.state().unreadable());
        reset(broken);
        when(broken.rootIfPresent()).thenReturn(null);
        assertTrue(other.current().isEmpty(), "no vault at all is an answer");
    }

    @Test
    void failingToRememberDoesNotOpenAnything() throws Exception {
        write("{\"folders\":[\"Matters\"]}");
        doThrow(new IllegalStateException("database away")).when(settings).set(anyString(), anyString());
        assertTrue(closed("Matters/Acme/Retainer.md"));
        assertFalse(closed("Public/Guide.md"));
    }

    @Test
    void renamingAndMovingInTheProgramCarryTheSettingAlong() throws Exception {
        folders.set("Matters/Acme", true);
        vault.rename("Matters", "Cases", true);
        restart();
        assertEquals(List.of("Cases/Acme"), folders.state().folders());
        assertTrue(folders.state().missing().isEmpty() && folders.state().unlisted().isEmpty());
        assertTrue(closed("Cases/Acme/Retainer.md"));
        assertFalse(closed("Cases/other.md"));

        vault.rename("Cases/Acme", "Cases/ACME", true);
        restart();
        assertTrue(closed("Cases/ACME/Retainer.md"));

        vault.delete("Cases");
        restart();
        assertTrue(folders.state().folders().isEmpty() && folders.state().missing().isEmpty());
        assertFalse(closed("Public/Guide.md"));
        assertTrue(closed(VaultService.TRASH + "/x"), "what was deleted stays closed");
    }

    @Test
    void theTeamMemoryCannotBeClosedNorAClosedFolderMovedIntoIt() throws Exception {
        vault.create("AI Memory/Style", null, true);
        for (String memory : List.of("AI Memory", "ai memory/Style")) {
            assertEquals("local_ai_memory_folder", assertThrows(VaultService.VaultException.class, () -> folders.set(memory, true)).code());
        }
        folders.set("Matters/Acme", true);
        assertEquals("local_ai_memory_folder",
                assertThrows(VaultService.VaultException.class, () -> vault.rename("Matters/Acme", "AI Memory/Acme", true)).code());
        assertTrue(Files.exists(root.resolve("Matters/Acme/Retainer.md")), "nothing has moved");
        assertTrue(closed("Matters/Acme/Retainer.md"));
    }

    @Test
    void aSecondListLeftBySyncCountsToo() throws Exception {
        Files.writeString(list(), "{\"folders\":[\"Public\"]}");
        Files.writeString(root.resolve("awd-local-ai-folders (conflict).json"), "{\"folders\":[\"Matters\"]}");
        restart();
        assertTrue(closed("Public/Guide.md"));
        assertTrue(closed("Matters/Acme/Retainer.md"));
    }

    @Test
    void aSymbolicLinkFromOutsideIsStillInTheFolder() throws Exception {
        folders.set("Matters", true);
        Path elsewhere = Files.createDirectories(tmp.resolve("elsewhere"));
        Path link = Files.createSymbolicLink(elsewhere.resolve("link"), root.resolve("Matters"));
        assertTrue(folders.covers(link.resolve("Acme/Retainer.md")));
        assertFalse(folders.covers(Files.writeString(elsewhere.resolve("own.md"), "x")));
        Files.createSymbolicLink(root.resolve("Matters/out"), elsewhere);
        assertTrue(folders.covers(root.resolve("Matters/out/own.md")), "reached through the folder");
    }

    @Test
    void aPathWithDotsOrToAnotherPlaceOpensNoOtherFileAndLetsNothingThrough() throws Exception {
        folders.set("Matters/Acme", true);
        Files.createSymbolicLink(root.resolve("Public/side"), root.resolve("Matters/Acme"));
        for (String way : List.of("Public/../Matters/Acme/Retainer.md", "Matters/Acme/../Acme/Retainer.md",
                "../" + root.getFileName() + "/Matters/Acme/Retainer.md", "Public/side/Retainer.md", "Public/side/../Acme/Retainer.md")) {
            assertTrue(folders.covers(Path.of(root + "/" + way)), way);
        }

        // Other files cannot be read at all: trying to would count as a failed check, so as closed
        Path elsewhere = Files.createDirectories(tmp.resolve("elsewhere"));
        for (Path other : List.of(root.resolve("Public/Guide.md"), Files.writeString(elsewhere.resolve("own.md"), "x"),
                Files.writeString(elsewhere.resolve("folders.json"), "{\"folders\":[\"own.md\"]}"))) {
            Files.setPosixFilePermissions(other, Set.of());
        }
        restart();
        for (Path open : List.of(Path.of(root + "/Matters/Acme/../../Public/Guide.md"), elsewhere.resolve("own.md"),
                Path.of(root + "/" + root.relativize(elsewhere) + "/own.md"))) {
            assertFalse(folders.covers(open), open.toString());
        }

        String before = Files.readString(list());
        for (String out : List.of("../elsewhere", "Matters/../../elsewhere", root.relativize(elsewhere).toString(), elsewhere.toString())) {
            assertThrows(VaultService.VaultException.class, () -> folders.set(out, true), out);
        }
        assertEquals(before, Files.readString(list()));

        // A link in the list's place is not followed, though what it points to would be a list that closes nothing
        Path empty = Files.writeString(tmp.resolve("empty.json"), "{\"folders\":[]}");
        Files.createSymbolicLink(elsewhere.resolve(VaultLocalAiFolders.FILE), empty);
        restart();
        assertTrue(folders.covers(elsewhere.resolve("own.md")));
        Files.delete(list());
        Files.createSymbolicLink(list(), empty);
        restart();
        assertTrue(folders.state().unreadable() && closed("Public/Guide.md") && closed("Matters/Acme/Retainer.md"));

        Files.delete(list());
        write("{\"folders\":[\"../elsewhere\"]}");
        assertTrue(folders.state().unreadable() && closed("Public/Guide.md"), "a list that names a place outside is damaged");
    }

    @Test
    void aVaultNobodyOpenedHereIsToldByItsList() throws Exception {
        Path other = Files.createDirectories(tmp.resolve("other/Secret")).getParent();
        Files.writeString(other.resolve(VaultLocalAiFolders.FILE), "{\"folders\":[\"Secret\"]}");
        assertTrue(folders.covers(other.resolve("Secret/a.md")));
        assertFalse(folders.covers(other.resolve("b.md")));
    }

    /** Only a stand-in, a conflict copy or another spelling lies there: nobody can tell from the main name that a list is near. */
    @Test
    void aVaultNobodyOpenedHereIsToldByAnyFormOfItsList() throws Exception {
        String list = "{\"folders\":[\"Secret\"]}";
        Map<String, String> alone = new java.util.LinkedHashMap<>();
        alone.put(".awd-local-ai-folders.json.icloud", "bplist00");
        alone.put(".awd-local-ai-folders (conflict).json.icloud", "bplist00");
        alone.put("awd-local-ai-folders (conflict).json", list);
        alone.put("awd-local-ai-folders.sync-conflict-20261229-101010-ABCDEFG.json", list);
        alone.put("AWD-Local-AI-Folders.JSON", list);
        int n = 0;
        for (Map.Entry<String, String> file : alone.entrySet()) {
            Path other = Files.createDirectories(tmp.resolve("form" + n++ + "/Secret/deep")).getParent().getParent();
            Files.writeString(other.resolve(file.getKey()), file.getValue());
            assertTrue(folders.covers(other.resolve("Secret/a.md")), file.getKey());
            assertTrue(folders.covers(other.resolve("Secret/deep/a.md")), file.getKey());
            assertEquals(file.getKey().endsWith(".icloud"), folders.covers(other.resolve("b.md")), "a stand-in says nothing, so all is closed: " + file.getKey());
        }
        Path plain = Files.createDirectories(tmp.resolve("plain"));
        Files.writeString(plain.resolve("local-ai-folders.json"), list);
        Files.writeString(plain.resolve(".icloud"), "");
        assertFalse(folders.covers(plain.resolve("Secret/a.md")), "nothing like the list there");
    }

    @Test
    void aStandInForAConflictCopyClosesTheOpenVault() throws Exception {
        folders.set("Matters", true);
        assertFalse(closed("Public/Guide.md"));
        Files.writeString(root.resolve(".awd-local-ai-folders (conflict).json.icloud"), "bplist00");
        restart();
        assertTrue(folders.state().unreadable() && closed("Public/Guide.md"));
    }

    @Test
    void aLinkInsideAVaultNobodyOpenedHereDoesNotLeadPastItsList() throws Exception {
        Path other = Files.createDirectories(tmp.resolve("other/Secret")).getParent();
        Files.writeString(other.resolve(VaultLocalAiFolders.FILE), "{\"folders\":[\"Secret\"]}");
        Path elsewhere = Files.createDirectories(tmp.resolve("elsewhere"));
        Files.writeString(elsewhere.resolve("own.md"), "x");
        Files.createSymbolicLink(other.resolve("Secret/out"), elsewhere);
        assertTrue(folders.covers(other.resolve("Secret/out/own.md")));
    }

    @Test
    void aListFarTooLongIsNotReadAndClosesTheVault() throws Exception {
        write("{\"folders\":[\"Matters\"]}" + " ".repeat(VaultLocalAiFolders.LIST_MAX_BYTES));
        assertTrue(folders.state().unreadable() && closed("Public/Guide.md"));
        write("{\"folders\":[\"Matters\"]}" + " ".repeat(VaultLocalAiFolders.LIST_MAX_BYTES - 25));
        assertTrue(!folders.state().unreadable() && closed("Matters/Acme/Retainer.md") && !closed("Public/Guide.md"), "just short enough");
    }

    /** Where letter case does not count, the other spelling is the file just written. */
    @Test
    void writingTheListAnewKeepsItWhenItWasSpelledOtherwise() throws Exception {
        Files.writeString(root.resolve("AWD-Local-AI-Folders.json"), "{\"folders\":[\"Matters\"]}");
        restart();
        folders.set("Public", true);
        try (var all = Files.list(root)) {
            assertEquals(1, all.filter(f -> f.getFileName().toString().toLowerCase().startsWith("awd-local-ai")).count());
        }
        store.clear(); // another computer, which knows only the list
        restart();
        assertTrue(closed("Matters/Acme/Retainer.md") && closed("Public/Guide.md"));
    }

    /** A problem report carries the end of the backend log. */
    @Test
    void aProblemReportAfterFailedLookUpsNamesNoFolder() throws Exception {
        Path vault = Files.createDirectories(tmp.resolve(CapturedLogs.ENGLISH));
        Path log = tmp.resolve("backend.log");
        try (var logs = new CapturedLogs("com.checkba")) {
            assertTrue(folders.covers(vault.resolve(CapturedLogs.MARK.repeat(40) + ".md")), "too long a name cannot be looked up");
            write("{\"folders\":[" + CapturedLogs.ENGLISH + "]}"); // the parser quotes the word it does not know
            assertTrue(folders.state().unreadable());
            // The whole log, then without call stacks so both lines are within the end that is sent.
            Files.writeString(log, logs.assertClean("treated as closed", "cannot be read").replaceAll("(?m)^\\s+(at |\\.\\.\\. ).*\\R?", ""));
        }
        String sent = new FeedbackContextCollector("test", log.toString()).backendLogTail();
        assertTrue(sent.contains("treated as closed") && sent.contains("cannot be read"), sent);
        assertFalse(sent.contains(CapturedLogs.MARK) || sent.contains(CapturedLogs.ENGLISH), sent);
    }

    @Test
    void projectsKnowWhetherSuchAFolderLiesInThem() throws Exception {
        when(storage.projectRoot(1L)).thenReturn(root.resolve("Matters"));
        when(storage.projectRoot(2L)).thenReturn(Files.createDirectories(tmp.resolve("case")));
        when(storage.projectRoot(3L)).thenReturn(root.getParent());
        assertFalse(folders.overlaps(1L) || folders.overlaps(2L) || folders.overlaps(3L));
        folders.set("Matters/Acme", true);
        assertTrue(folders.overlaps(1L));
        assertFalse(folders.overlaps(2L));
        assertTrue(folders.overlaps(3L));
        folders.set("Matters/Acme", false);
        restart();
        assertTrue(folders.overlaps(1L), "the history still holds what was closed");
    }

    @Test
    void onAServerThereIsNothingToCloseAndNoPlaceIsRegistered() {
        folders.disconnect();
        var server = new VaultLocalAiFolders(vault, settings, storage, false);
        server.connect();
        assertTrue(server.current().isEmpty());
        assertFalse(ProjectFileAccessService.hasLocalAiPlace(1L));
    }

    @Test
    void aFolderRowIsPlacedByItsParents() throws Exception {
        folders.set("Matters/Acme", true);
        when(storage.projectRoot(5L)).thenReturn(root);
        ProjectFileRepository rows = mock(ProjectFileRepository.class);
        ReflectionTestUtils.setField(folders, "files", rows);
        ProjectFile matters = folder(1L, null, "Matters"), acme = folder(2L, 1L, "Acme"), open = folder(3L, null, "Public");
        when(rows.findById(1L)).thenReturn(Optional.of(matters));
        assertTrue(folders.covers(acme));
        assertFalse(folders.covers(matters));
        assertFalse(folders.covers(open));
        assertThrows(IllegalArgumentException.class, () -> ProjectFileAccessService.requireNotLocalAiPlace(acme));
        assertDoesNotThrow(() -> ProjectFileAccessService.requireNotLocalAiPlace(open));
    }

    private static ProjectFile folder(Long id, Long parent, String name) {
        ProjectFile row = new ProjectFile();
        row.setId(id);
        row.setProjectId(5L);
        row.setParentId(parent);
        row.setName(name);
        row.setIsFolder(true);
        return row;
    }
}
