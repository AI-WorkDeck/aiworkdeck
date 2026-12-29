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
import com.checkba.storage.ProjectStorageResolver;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
        for (String damaged : List.of("", "{", "{}", "[]", "{\"folders\":\"Matters\"}", "{\"folders\":[1]}", "{\"folders\":[\"\"]}")) {
            write(damaged);
            assertTrue(folders.state().unreadable(), damaged);
            assertTrue(closed("Public/Guide.md"), damaged);
            assertEquals("local_ai_list_unreadable", assertThrows(VaultService.VaultException.class, () -> folders.set("Public", false)).code());
        }
        assertFalse(folders.rewrite().unreadable());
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
    void aVaultNobodyOpenedHereIsToldByItsList() throws Exception {
        Path other = Files.createDirectories(tmp.resolve("other/Secret")).getParent();
        Files.writeString(other.resolve(VaultLocalAiFolders.FILE), "{\"folders\":[\"Secret\"]}");
        assertTrue(folders.covers(other.resolve("Secret/a.md")));
        assertFalse(folders.covers(other.resolve("b.md")));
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
