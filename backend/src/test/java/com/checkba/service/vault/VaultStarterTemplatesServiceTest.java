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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 团队知识库内置公开合同模板库（dev-board#2563）：清单完整性、层级编号、版本一致、严格重试幂等与路径安全。 */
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
    void manifestAndBundledAssetsPassIntegrityHierarchyVersionAndProvenanceChecks() throws Exception {
        List<String> problems = starter.verifyAllBundledAssets();
        assertTrue(problems.isEmpty(), "Bundled asset problems: " + problems);

        VaultStarterTemplatesService.CatalogView cat = starter.catalog();
        assertEquals(1, cat.schemaVersion());
        assertEquals(24, cat.templates().size());

        Set<String> jurisdictions = cat.templates().stream()
                .map(VaultStarterTemplatesService.TemplateItem::jurisdiction).collect(Collectors.toSet());
        assertTrue(jurisdictions.containsAll(Set.of("intl", "cn")));

        Set<String> publishers = cat.publishers().stream()
                .map(VaultStarterTemplatesService.Publisher::id).collect(Collectors.toSet());
        assertTrue(publishers.containsAll(Set.of("common-paper", "bonterms", "general-legal", "prc-samr")));

        // Verify every bundled .docx template parses cleanly via Apache POI preview
        for (VaultStarterTemplatesService.TemplateItem item : cat.templates()) {
            assertNotNull(item.license());
            assertNotNull(item.sourceUrl());
            assertNotNull(item.upstreamCommit());
            assertFalse(item.upstreamCommit().isBlank());
            assertNotNull(item.titleKey());
            assertNotNull(item.summaryKey());
            VaultStarterTemplatesService.PreviewView preview = starter.preview(item.id());
            assertNotNull(preview.content());
            assertFalse(preview.content().isBlank(), "Empty preview for " + item.id());
        }

        // Common Paper Mutual NDA: Cover Page incorporated version == Standard Terms version == manifest version (1.0)
        VaultStarterTemplatesService.PreviewView nda = starter.preview("intl/common-paper/mutual-nda");
        assertEquals("1.0", nda.template().version());
        assertTrue(nda.content().contains("Standard Terms Version 1.0"), "cover must incorporate v1.0");
        assertFalse(nda.content().contains("Version 1.1"), "must not mix v1.0 cover with v1.1 terms");

        // Common Paper CSA: hierarchical clause numbering preserved & every Section X.Y cross-reference resolves
        VaultStarterTemplatesService.PreviewView csa = starter.preview("intl/common-paper/csa");
        assertTrue(csa.content().contains("1.1"), "CSA must contain clause 1.1");
        assertTrue(csa.content().contains("2.1"), "CSA must contain clause 2.1");
        Matcher m = Pattern.compile("Sections?\\s+(\\d+\\.\\d+)").matcher(csa.content());
        int refCount = 0;
        while (m.find()) {
            refCount++;
            String sec = m.group(1);
            assertTrue(csa.content().contains(sec + " "), "CSA cross-reference Section " + sec + " missing clause heading");
        }
        assertTrue(refCount >= 5, "expected multiple Section X.Y cross-references in CSA");

        // General Legal Employee Offer Letter preserves California Exempt Employees Only restriction
        VaultStarterTemplatesService.TemplateItem offer = cat.templates().stream()
                .filter(t -> "intl/general-legal/employee-offer-letter-ca-exempt".equals(t.id()))
                .findFirst().orElseThrow();
        assertTrue(offer.filename().contains("California Exempt Employees Only"));
        assertTrue(offer.title().contains("California Exempt Employees Only"));

        // Official SAMR GF-2025-2614 contains official GF identifier and full publication text
        VaultStarterTemplatesService.PreviewView samrLease = starter.preview("cn/prc-samr/urban-housing-lease-gf-2025-2614");
        assertEquals("LicenseRef-PRC-Official-Model", samrLease.template().license());
        assertTrue(samrLease.content().contains("2614"), "official SAMR lease must contain GF-2025-2614");
        assertTrue(samrLease.content().length() > 3000, "official SAMR lease must be full official document, not a stub");
    }

    @Test
    void importIsStrictlyIdempotentNeverOverwritesUserEditsAndShowsInVaultHome() throws Exception {
        String id = "intl/common-paper/mutual-nda";
        String zhId = "cn/prc-samr/urban-housing-lease-gf-2025-2614";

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

        // 3. User modifies their local template -> importing again NEVER overwrites; creates distinct copy (1)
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

        // 4. Repeating import AGAIN finds the pristine (1) copy and skips idempotently (no (2), (3) spam!)
        VaultStarterTemplatesService.ImportResponse fourth = starter.importTemplates(List.of(id), null);
        assertEquals(0, fourth.imported());
        assertEquals(0, fourth.copied());
        assertEquals(1, fourth.skipped());
        assertEquals("skipped", fourth.results().get(0).status());
        assertEquals(copyRes.path(), fourth.results().get(0).path());
    }

    @Test
    void rejectsPathTraversalUnknownIdsAndLockedFolders() throws Exception {
        VaultService.VaultException notFound = assertThrows(VaultService.VaultException.class,
                () -> starter.preview("../manifest.json"));
        assertEquals("not_found", notFound.code());

        assertThrows(VaultPaths.InvalidPathException.class,
                () -> starter.importTemplates(List.of("intl/common-paper/mutual-nda"), "../escape"));
        assertThrows(VaultPaths.InvalidPathException.class,
                () -> starter.importTemplates(List.of("intl/common-paper/mutual-nda"), ".obsidian/templates"));

        VaultStarterTemplatesService.ImportResponse mixed = starter.importTemplates(
                List.of("does/not/exist", "intl/general-legal/mutual-nda"), null);
        assertEquals(1, mixed.failed());
        assertEquals(1, mixed.imported());
        assertEquals("not_found", mixed.results().get(0).error());
        assertEquals("imported", mixed.results().get(1).status());

        vault.setLockGuard(rel -> rel.startsWith("Locked/") ? "Locked" : null);
        VaultStarterTemplatesService.ImportResponse locked = starter.importTemplates(
                List.of("intl/bonterms/mutual-nda-cover"), "Locked");
        assertEquals(1, locked.failed());
        assertEquals("folder_locked", locked.results().get(0).error());
    }
}
