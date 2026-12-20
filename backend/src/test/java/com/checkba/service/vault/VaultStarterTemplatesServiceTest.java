// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.SystemSettingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 团队知识库内置公开合同模板库（dev-board#2563）：清单完整性、校验和、预览、幂等导入、不覆盖与路径安全。 */
class VaultStarterTemplatesServiceTest {

    @TempDir
    Path tmp;

    private final Map<String, String> store = new HashMap<>();
    private VaultService vault;
    private VaultReviewService review;
    private VaultStarterTemplatesService starter;
    private String oldHome;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        oldHome = System.getProperty("user.home");
        System.setProperty("user.home", tmp.resolve("home").toString());
        SystemSettingService settings = mock(SystemSettingService.class);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> store.getOrDefault(i.getArgument(0), i.getArgument(1)));
        doAnswer(i -> store.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        vault = new VaultService(settings, mock(ObjectProvider.class), mock(VaultEventService.class));
        review = new VaultReviewService(vault, mock(ObjectProvider.class));
        starter = new VaultStarterTemplatesService(vault, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        vault.shutdown();
        System.setProperty("user.home", oldHome);
    }

    @Test
    void manifestAndBundledAssetsPassIntegrityAndPoiParsing() throws Exception {
        List<String> problems = starter.verifyAllBundledAssets();
        assertTrue(problems.isEmpty(), "Bundled asset problems: " + problems);

        VaultStarterTemplatesService.CatalogView cat = starter.catalog();
        assertEquals(1, cat.schemaVersion());
        assertTrue(cat.templates().size() >= 20, "expected >= 20 curated templates");

        Set<String> jurisdictions = cat.templates().stream()
                .map(VaultStarterTemplatesService.TemplateItem::jurisdiction).collect(Collectors.toSet());
        assertTrue(jurisdictions.contains("intl"));
        assertTrue(jurisdictions.contains("cn"));

        Set<String> publishers = cat.publishers().stream()
                .map(VaultStarterTemplatesService.Publisher::id).collect(Collectors.toSet());
        assertTrue(publishers.containsAll(Set.of("common-paper", "bonterms", "general-legal", "prc-public")));

        // Verify every bundled .docx template parses cleanly via Apache POI preview
        for (VaultStarterTemplatesService.TemplateItem item : cat.templates()) {
            assertNotNull(item.license());
            assertNotNull(item.sourceUrl());
            VaultStarterTemplatesService.PreviewView preview = starter.preview(item.id());
            assertNotNull(preview.content());
            assertFalse(preview.content().isBlank(), "Empty preview for " + item.id());
        }
    }

    @Test
    void importIsIdempotentNeverOverwritesUserEditsAndShowsInVaultHome() throws Exception {
        String id = "intl/common-paper/mutual-nda";
        String zhId = "cn/prc-public/mutual-nda";

        // 1. First import creates local .docx files inside Vault Templates folder
        VaultStarterTemplatesService.ImportResponse first = starter.importTemplates(List.of(id, zhId), null);
        assertEquals(2, first.imported());
        assertEquals(0, first.skipped());
        assertEquals(0, first.copied());
        assertEquals(0, first.failed());

        VaultStarterTemplatesService.ImportItemResult r1 = first.results().get(0);
        assertEquals("imported", r1.status());
        assertNotNull(r1.path());
        assertTrue(Files.isRegularFile(Path.of(r1.absPath())));
        byte[] originalBytes = Files.readAllBytes(Path.of(r1.absPath()));
        assertTrue(originalBytes.length > 1000);

        // Catalog now reports both as already imported
        VaultStarterTemplatesService.CatalogView cat = starter.catalog();
        assertEquals(r1.path(), cat.importedPaths().get(id));

        // VaultHome immediately lists imported .docx templates under category "template"
        VaultReviewService.Home home = review.home();
        assertEquals(2, home.total());
        assertTrue(home.notes().stream().allMatch(n -> "template".equals(n.category()) && "docx".equals(n.format())));

        // 2. Second import of identical file is idempotently skipped (no duplicate, no rewrite)
        VaultStarterTemplatesService.ImportResponse second = starter.importTemplates(List.of(id), null);
        assertEquals(0, second.imported());
        assertEquals(1, second.skipped());
        assertEquals("skipped", second.results().get(0).status());
        assertEquals(r1.path(), second.results().get(0).path());

        // 3. User modifies their local template -> importing again NEVER overwrites; creates distinct copy
        byte[] userEdited = "USER CUSTOMIZED CONTRACT CONTENT".getBytes(StandardCharsets.UTF_8);
        Files.write(Path.of(r1.absPath()), userEdited);

        VaultStarterTemplatesService.ImportResponse third = starter.importTemplates(List.of(id), null);
        assertEquals(0, third.imported());
        assertEquals(0, third.skipped());
        assertEquals(1, third.copied());
        VaultStarterTemplatesService.ImportItemResult copyRes = third.results().get(0);
        assertEquals("copied", copyRes.status());
        assertNotEquals(r1.path(), copyRes.path());
        assertTrue(copyRes.path().contains("(1).docx"), "expected distinct copy suffix: " + copyRes.path());

        // User's customized original file is completely untouched
        assertArrayEquals(userEdited, Files.readAllBytes(Path.of(r1.absPath())));
        assertArrayEquals(originalBytes, Files.readAllBytes(Path.of(copyRes.absPath())));
    }

    @Test
    void rejectsPathTraversalUnknownIdsAndLockedFolders() throws Exception {
        // Traversal in preview id
        VaultService.VaultException notFound = assertThrows(VaultService.VaultException.class,
                () -> starter.preview("../manifest.json"));
        assertEquals("not_found", notFound.code());

        // Traversal in targetFolder
        assertThrows(VaultPaths.InvalidPathException.class,
                () -> starter.importTemplates(List.of("intl/common-paper/mutual-nda"), "../escape"));
        assertThrows(VaultPaths.InvalidPathException.class,
                () -> starter.importTemplates(List.of("intl/common-paper/mutual-nda"), ".obsidian/templates"));

        // Unknown template id in batch fails cleanly without aborting valid items
        VaultStarterTemplatesService.ImportResponse mixed = starter.importTemplates(
                List.of("does/not/exist", "intl/general-legal/mutual-nda"), null);
        assertEquals(1, mixed.failed());
        assertEquals(1, mixed.imported());
        assertEquals("not_found", mixed.results().get(0).error());
        assertEquals("imported", mixed.results().get(1).status());

        // Locked folder returns folder_locked cleanly
        vault.setLockGuard(rel -> rel.startsWith("Locked/") ? "Locked" : null);
        VaultStarterTemplatesService.ImportResponse locked = starter.importTemplates(
                List.of("intl/bonterms/mutual-nda-cover"), "Locked");
        assertEquals(1, locked.failed());
        assertEquals("folder_locked", locked.results().get(0).error());
    }
}
