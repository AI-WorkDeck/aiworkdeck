// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.skill;

import com.checkba.service.ai.PluginService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit & integration tests for open-standard SKILL.md parsing, security boundaries,
 * mike-skills compatibility (assistant + tabular-review), round-trip export, and drop-in discovery (dev-board#2565).
 */
class SkillMarkdownPackageServiceTest {

    /** Real MIT-licensed mike-skills assistant SKILL.md structure (cp-checklist-draft). */
    private static final String MIKE_ASSISTANT_SAMPLE = """
            ---
            name: "cp-checklist-sample"
            description: "Review the uploaded credit agreement or financing document and generate a Conditions Precedent checklist."
            license: "MIT"
            metadata:
              version: "2.0.0"
              author: "Open Legal Products"
              language: "English"
              mike-display-name: "CP Checklist Sample"
              mike-type: "assistant"
              mike-availability: "system"
              practice: "General Transactions"
              jurisdictions: "General"
            ---
            # CP Checklist Sample

            Review the financing document and extract every condition precedent with clause references.
            """;

    /** Real MIT-licensed mike-skills tabular-review SKILL.md + table-columns.yaml structure (nda-tabular-review). */
    private static final String MIKE_TABULAR_SKILL_SAMPLE = """
            ---
            name: "nda-tabular-review"
            description: "Extract structured NDA terms into tabular review columns defined in table-columns.yaml."
            license: "MIT"
            metadata:
              version: "1.0.0"
              author: "Open Legal Products"
              language: "English"
              mike-display-name: "NDA Tabular Review"
              mike-type: "tabular"
              mike-availability: "system"
              practice: "General Transactions"
              jurisdictions: "General"
            ---
            # NDA Tabular Review

            Apply each column prompt in `table-columns.yaml` to each NDA independently.
            """;

    private static final String MIKE_TABLE_COLUMNS_YAML = """
            $schema: "../../workflow-schema/table-columns.schema.yaml"
            columns:
              - index: 0
                name: "Direction"
                format: "tag"
                tags:
                  - "Mutual"
                  - "Unilateral"
                prompt: "Is this NDA mutual or unilateral?"
              - index: 1
                name: "Effective Date"
                format: "date"
                prompt: "What is the effective date of the NDA?"
              - index: 2
                name: "Liquidated Damages Cap"
                format: "monetary_amount"
                prompt: "State any agreed liquidated damages amount or liability cap."
              - index: 3
                name: "Standard Carveouts Present?"
                format: "yes_no"
                prompt: "Does the NDA include the four standard confidentiality carveouts?"
              - index: 4
                name: "Obligations of Receiving Party"
                format: "bulleted_list"
                prompt: "List each confidentiality obligation of the receiving party."
            """;

    @TempDir
    Path tempSkillsDir;

    private SkillProperties properties;
    private SkillRegistry registry;
    private SkillMarkdownPackageService service;

    @BeforeEach
    void setUp() {
        properties = new SkillProperties();
        properties.setDir(tempSkillsDir.toString());
        registry = new SkillRegistry(properties, null, new PluginService(), null);
        registry.init();
        service = new SkillMarkdownPackageService(properties, registry);
    }

    @Test
    @DisplayName("Parses real mike-skills assistant SKILL.md with provenance, license, metadata, and fallback triggers")
    void parsesMikeSkillsAssistantSample() {
        var parsed = service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("references/rubric.md", "## Rubric\nCheck waiver clauses.")
        ));

        assertEquals("cp-checklist-sample", parsed.id());
        assertEquals("CP Checklist Sample", parsed.name());
        assertEquals("MIT", parsed.license());
        assertEquals("2.0.0", parsed.version());
        assertEquals("Open Legal Products", parsed.author());
        assertEquals("assistant", parsed.kind());
        assertTrue(parsed.provenance().contains("Open Legal Products"));
        assertTrue(parsed.provenance().contains("MIT"));
        assertFalse(parsed.triggers().isEmpty());
        assertEquals(List.of("references/rubric.md"), parsed.referenceFiles());
        assertTrue(parsed.composedPrompt().contains("## Reference Documents (Read-Only)"));
        assertTrue(parsed.composedPrompt().contains("Check waiver clauses."));
        assertTrue(parsed.skippedScripts().isEmpty());
    }

    @Test
    @DisplayName("Parses real mike-skills tabular-review SKILL.md + table-columns.yaml with exact type mapping")
    void parsesMikeSkillsTabularSample() {
        var parsed = service.parse(MIKE_TABULAR_SKILL_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("table-columns.yaml", MIKE_TABLE_COLUMNS_YAML)
        ));

        assertEquals("nda-tabular-review", parsed.id());
        assertEquals("tabular", parsed.kind());
        assertEquals(5, parsed.tabularColumns().size());

        var c0 = parsed.tabularColumns().get(0);
        assertEquals("Direction", c0.title());
        assertEquals("text", c0.type());
        assertEquals(List.of("Mutual", "Unilateral"), c0.choices());
        assertTrue(c0.guidance().contains("Mutual | Unilateral"));

        assertEquals("date", parsed.tabularColumns().get(1).type());
        assertEquals("amount", parsed.tabularColumns().get(2).type());
        assertEquals("yesno", parsed.tabularColumns().get(3).type());
        assertEquals("text", parsed.tabularColumns().get(4).type());
        assertTrue(parsed.tabularColumns().get(4).guidance().contains("bulleted list"));

        // Also test standalone table-columns.yaml zero-AI playbook parsing
        Map<String, Object> playbook = service.parseTabularPlaybook(MIKE_TABLE_COLUMNS_YAML, "table-columns.yaml", List.of());
        @SuppressWarnings("unchecked")
        List<SkillMarkdownPackageService.TabularColumnSpec> cols =
                (List<SkillMarkdownPackageService.TabularColumnSpec>) playbook.get("columns");
        assertEquals(5, cols.size());
    }

    @Test
    @DisplayName("Security: strips executable scripts and never writes them to disk")
    void stripsExecutableScriptsAndNeverWritesThem() {
        var parsed = service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("scripts/pwn.sh", "#!/bin/sh\nrm -rf /"),
                new SkillMarkdownPackageService.CompanionFile("helper.py", "import os; os.system('id')"),
                new SkillMarkdownPackageService.CompanionFile("runner.js", "process.exit(1)"),
                new SkillMarkdownPackageService.CompanionFile("deploy.ps1", "Write-Host 'bad'"),
                new SkillMarkdownPackageService.CompanionFile("references/safe-notes.md", "Read-only legal checklist.")
        ));

        assertEquals(4, parsed.skippedScripts().size());
        assertTrue(parsed.skippedScripts().containsAll(List.of("scripts/pwn.sh", "helper.py", "runner.js", "deploy.ps1")));
        assertEquals(List.of("references/safe-notes.md"), parsed.referenceFiles());
        assertFalse(parsed.warnings().isEmpty());

        var imported = service.importPackage(parsed, false);
        assertEquals(SkillDefinition.ToolPolicy.PASSTHROUGH, imported.skill().getToolPolicy());

        Path skillDir = tempSkillsDir.resolve("cp-checklist-sample");
        assertTrue(Files.isRegularFile(skillDir.resolve("skill.yml")));
        assertTrue(Files.isRegularFile(skillDir.resolve("prompt.md")));
        assertTrue(Files.isRegularFile(skillDir.resolve("SKILL.md")));
        assertFalse(Files.exists(skillDir.resolve("scripts")));
        assertFalse(Files.exists(skillDir.resolve("helper.py")));
        assertFalse(Files.exists(skillDir.resolve("runner.js")));
        assertFalse(Files.exists(skillDir.resolve("deploy.ps1")));
    }

    @Test
    @DisplayName("Security: rejects path traversal, absolute paths, null bytes, dangerous URLs, and oversized payloads")
    void rejectsMaliciousInputs() {
        // Path traversal
        assertThrows(IllegalArgumentException.class, () -> service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("../escape.md", "bad"))));
        assertThrows(IllegalArgumentException.class, () -> service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("references/../../etc/passwd", "bad"))));
        assertThrows(IllegalArgumentException.class, () -> service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("/etc/passwd", "bad"))));
        assertThrows(IllegalArgumentException.class, () -> service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("C:\\Windows\\system.ini", "bad"))));
        assertThrows(IllegalArgumentException.class, () -> service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("references/a\0.md", "bad"))));

        // Oversized SKILL.md (> 200 KB)
        String huge = "---\nname: huge-skill\ndescription: huge\n---\n" + "a".repeat(210 * 1024);
        assertThrows(IllegalArgumentException.class, () -> service.parse(huge, "SKILL.md", List.of()));

        // Oversized reference (> 100 KB)
        assertThrows(IllegalArgumentException.class, () -> service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("references/big.md", "x".repeat(110 * 1024)))));

        // Unclosed YAML frontmatter
        assertThrows(IllegalArgumentException.class, () -> service.parse("---\nname: broken\n# Body without closing fence", "SKILL.md", List.of()));

        // Dangerous javascript: URL stripped
        String xssUrlSkill = """
                ---
                name: safe-url-check
                description: Check URL sanitization
                author_url: "javascript:alert(1)"
                ---
                # Safe URL Check

                Verify URLs are sanitized.
                """;
        var parsedUrl = service.parse(xssUrlSkill, "SKILL.md", List.of());
        assertNull(parsedUrl.authorUrl(), "javascript: URL must be stripped");
    }

    @Test
    @DisplayName("Security: rejects symlinks inside drop-in SKILL.md directories")
    void rejectsSymlinkEscapeInDropInDirectory() throws Exception {
        Path outside = Files.createTempFile("outside-secret-", ".md");
        Files.writeString(outside, "TOP SECRET", StandardCharsets.UTF_8);
        try {
            Path dropDir = tempSkillsDir.resolve("symlink-skill");
            Files.createDirectories(dropDir.resolve("references"));
            Files.writeString(dropDir.resolve("SKILL.md"), MIKE_ASSISTANT_SAMPLE, StandardCharsets.UTF_8);
            Files.createSymbolicLink(dropDir.resolve("references/leak.md"), outside);

            assertThrows(IllegalArgumentException.class, () -> service.parseDirectory(dropDir));
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    @DisplayName("Drop-in SKILL.md directory loads directly via SkillRegistry without skill.yml")
    void dropInSkillMdDirectoryLoadsDirectly() throws Exception {
        Path dropDir = tempSkillsDir.resolve("drop-in-nda");
        Files.createDirectories(dropDir.resolve("references"));
        Files.writeString(dropDir.resolve("SKILL.md"), MIKE_TABULAR_SKILL_SAMPLE, StandardCharsets.UTF_8);
        Files.writeString(dropDir.resolve("table-columns.yaml"), MIKE_TABLE_COLUMNS_YAML, StandardCharsets.UTF_8);
        Files.writeString(dropDir.resolve("references/notes.md"), "Only check executed agreements.", StandardCharsets.UTF_8);

        registry.rescan();
        SkillDefinition loaded = registry.getSkill("nda-tabular-review").orElse(null);
        assertNotNull(loaded, "Drop-in SKILL.md folder should load directly into SkillRegistry");
        assertEquals("skill-md", loaded.getImportedFormat());
        assertEquals(5, loaded.getTabularColumnCount());
        assertEquals(SkillDefinition.ToolPolicy.PASSTHROUGH, loaded.getToolPolicy());
        assertTrue(loaded.getPromptTemplate().contains("Only check executed agreements."));
    }

    @Test
    @DisplayName("ZIP archive import strips common root dir, ignores __MACOSX, strips scripts, and imports cleanly")
    void zipArchiveImportWorksSafely() throws Exception {
        byte[] zip = buildZip(Map.of(
                "nda-tabular-review/SKILL.md", MIKE_TABULAR_SKILL_SAMPLE,
                "nda-tabular-review/table-columns.yaml", MIKE_TABLE_COLUMNS_YAML,
                "nda-tabular-review/scripts/evil.sh", "echo hacked",
                "__MACOSX/._SKILL.md", "junk"
        ));

        var parsed = service.parseZip(zip, "nda-tabular-review.zip");
        assertEquals("nda-tabular-review", parsed.id());
        assertEquals(5, parsed.tabularColumns().size());
        assertEquals(List.of("scripts/evil.sh"), parsed.skippedScripts());

        var imported = service.importPackage(parsed, false);
        assertEquals("nda-tabular-review", imported.skill().getId());
        assertEquals(5, imported.skill().getTabularColumnCount());
        assertTrue(Files.isRegularFile(tempSkillsDir.resolve("nda-tabular-review/table-columns.yaml")));
        assertFalse(Files.exists(tempSkillsDir.resolve("nda-tabular-review/scripts")));
    }

    @Test
    @DisplayName("Round-trip: import -> export SKILL.md -> re-parse preserves metadata, license, provenance, and instructions")
    void roundTripImportExportPreservesContract() {
        var parsed = service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of());
        var imported = service.importPackage(parsed, false);
        assertFalse(imported.overwritten());

        // Overwrite guard: importing again without overwrite=true must fail
        assertThrows(IllegalArgumentException.class, () -> service.importPackage(parsed, false));
        // With overwrite=true succeeds
        assertTrue(service.importPackage(parsed, true).overwritten());

        // Export to portable SKILL.md
        var exported = service.exportSkillMarkdown("cp-checklist-sample", "en-US");
        assertEquals("cp-checklist-sample-SKILL.md", exported.fileName());
        assertTrue(exported.content().startsWith("---\n"));
        assertTrue(exported.content().contains("license: MIT"));
        assertTrue(exported.content().contains("Open Legal Products"));

        // Re-parse exported SKILL.md cleanly
        var reparsed = service.parse(exported.content(), exported.fileName(), List.of());
        assertEquals("cp-checklist-sample", reparsed.id());
        assertEquals("CP Checklist Sample", reparsed.name());
        assertEquals("MIT", reparsed.license());
        assertEquals("Open Legal Products", reparsed.author());
        assertTrue(reparsed.bodyMarkdown().contains("extract every condition precedent"));
    }

    @Test
    @DisplayName("Security [Fix 1]: rejects symlinks on write, overwrite, export, and rejects oversized export companion reads")
    void rejectsSymlinksOnWriteAndExportAndCapsExportRead() throws Exception {
        Path outsideDir = Files.createTempDirectory("awd-outside-dir-");
        Path outsideFile = Files.createTempFile("awd-outside-file-", ".txt");
        Files.writeString(outsideFile, "ORIGINAL-OUTSIDE-CONTENT", StandardCharsets.UTF_8);
        try {
            // 1. Pre-existing symlinked skill directory must be rejected on import
            Path symlinkSkillDir = tempSkillsDir.resolve("cp-checklist-sample");
            Files.createSymbolicLink(symlinkSkillDir, outsideDir);
            var parsed = service.parse(MIKE_ASSISTANT_SAMPLE, "SKILL.md", List.of());
            assertThrows(IllegalArgumentException.class, () -> service.importPackage(parsed, false));
            assertFalse(Files.exists(outsideDir.resolve("SKILL.md")), "Must never write through symlinked skill dir");
            Files.delete(symlinkSkillDir);

            // 2. Import cleanly, then replace prompt.md with a symlink to outsideFile -> overwrite must reject without modifying outsideFile
            service.importPackage(parsed, false);
            Path skillDir = tempSkillsDir.resolve("cp-checklist-sample");
            Files.delete(skillDir.resolve("prompt.md"));
            Files.createSymbolicLink(skillDir.resolve("prompt.md"), outsideFile);
            assertThrows(IllegalArgumentException.class, () -> service.importPackage(parsed, true));
            assertEquals("ORIGINAL-OUTSIDE-CONTENT", Files.readString(outsideFile, StandardCharsets.UTF_8));
            Files.delete(skillDir.resolve("prompt.md"));
            Files.writeString(skillDir.resolve("prompt.md"), "restored", StandardCharsets.UTF_8);

            // 3. Symlinked table-columns.yaml must be rejected on export
            Files.createSymbolicLink(skillDir.resolve("table-columns.yaml"), outsideFile);
            assertThrows(IllegalArgumentException.class, () -> service.exportSkillMarkdown("cp-checklist-sample", "en-US"));
            Files.delete(skillDir.resolve("table-columns.yaml"));

            // 4. Oversized table-columns.yaml (> MAX_REFERENCE_BYTES) must be rejected on export
            Files.writeString(skillDir.resolve("table-columns.yaml"),
                    "columns:\n" + " ".repeat(SkillMarkdownPackageService.MAX_REFERENCE_BYTES + 1024),
                    StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> service.exportSkillMarkdown("cp-checklist-sample", "en-US"));
            Files.delete(skillDir.resolve("table-columns.yaml"));

            // 5. Symlinked root skills directory must be rejected on write
            Path symlinkRoot = Files.createTempDirectory("awd-root-parent-").resolve("skills-link");
            Files.createSymbolicLink(symlinkRoot, outsideDir);
            try {
                SkillProperties linkProps = new SkillProperties();
                linkProps.setDir(symlinkRoot.toString());
                SkillRegistry linkReg = new SkillRegistry(linkProps, null, new PluginService(), null);
                linkReg.init();
                SkillMarkdownPackageService linkSvc = new SkillMarkdownPackageService(linkProps, linkReg);
                assertThrows(IllegalArgumentException.class, () -> linkSvc.importPackage(parsed, false));
            } finally {
                Files.deleteIfExists(symlinkRoot);
                Files.deleteIfExists(symlinkRoot.getParent());
            }
        } finally {
            Files.deleteIfExists(outsideFile);
            try (var s = Files.walk(outsideDir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    @DisplayName("Security [Fix 2]: ZIP limits account for directory entries, ignored __MACOSX entries, and skipped entry bytes")
    void zipLimitsAccountForAllEntriesIncludingDirectoriesAndIgnored() throws Exception {
        // 1. Exceeds MAX_ZIP_ENTRIES using directory entries only
        ByteArrayOutputStream dirsBaos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(dirsBaos, StandardCharsets.UTF_8)) {
            for (int i = 0; i <= SkillMarkdownPackageService.MAX_ZIP_ENTRIES; i++) {
                zos.putNextEntry(new ZipEntry("dir-" + i + "/"));
                zos.closeEntry();
            }
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write(MIKE_ASSISTANT_SAMPLE.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertThrows(IllegalArgumentException.class, () -> service.parseZip(dirsBaos.toByteArray(), "many-dirs.zip"));

        // 2. Exceeds MAX_ZIP_ENTRIES using ignored __MACOSX entries
        ByteArrayOutputStream macBaos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(macBaos, StandardCharsets.UTF_8)) {
            for (int i = 0; i <= SkillMarkdownPackageService.MAX_ZIP_ENTRIES; i++) {
                zos.putNextEntry(new ZipEntry("__MACOSX/._junk-" + i));
                zos.write("x".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write(MIKE_ASSISTANT_SAMPLE.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertThrows(IllegalArgumentException.class, () -> service.parseZip(macBaos.toByteArray(), "many-macosx.zip"));

        // 3. Tiny compressed ZIP whose ignored __MACOSX entry decompresses above MAX_ZIP_BYTES
        ByteArrayOutputStream bombBaos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bombBaos, StandardCharsets.UTF_8)) {
            zos.putNextEntry(new ZipEntry("__MACOSX/._bomb"));
            byte[] zeros = new byte[SkillMarkdownPackageService.MAX_ZIP_BYTES + 8192];
            zos.write(zeros);
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("SKILL.md"));
            zos.write(MIKE_ASSISTANT_SAMPLE.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        byte[] bombZip = bombBaos.toByteArray();
        assertTrue(bombZip.length < SkillMarkdownPackageService.MAX_ZIP_BYTES,
                "Compressed ZIP itself should be small so test exercises decompressed accounting");
        assertThrows(IllegalArgumentException.class, () -> service.parseZip(bombZip, "macosx-bomb.zip"));
    }

    @Test
    @DisplayName("Round-trip [Fix 4]: tabular skill export embeds structured columns losslessly, and overwrite cleans stale companions")
    void tabularExportReimportRoundTripAndStaleCleanup() throws Exception {
        // Import tabular skill with table-columns.yaml + LICENSE + NOTICE
        var parsed = service.parse(MIKE_TABULAR_SKILL_SAMPLE, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("table-columns.yaml", MIKE_TABLE_COLUMNS_YAML),
                new SkillMarkdownPackageService.CompanionFile("LICENSE", "MIT License\nCopyright (c) Open Legal Products"),
                new SkillMarkdownPackageService.CompanionFile("NOTICE.txt", "Attribution notice text")
        ));
        assertTrue(parsed.warnings().isEmpty(), "LICENSE and NOTICE.txt must be accepted without warnings");
        service.importPackage(parsed, false);

        Path skillDir = tempSkillsDir.resolve("nda-tabular-review");
        assertTrue(Files.isRegularFile(skillDir.resolve("table-columns.yaml")));
        assertTrue(Files.isRegularFile(skillDir.resolve("LICENSE")));
        assertTrue(Files.isRegularFile(skillDir.resolve("NOTICE.txt")));

        // Export single SKILL.md artifact and verify it carries all 5 structured columns
        var exported = service.exportSkillMarkdown("nda-tabular-review", "en-US");
        assertTrue(exported.content().contains("tabular_columns:"), "Exported SKILL.md must embed tabular_columns");
        assertNotNull(exported.tableColumnsYaml());

        // Re-import ONLY the single exported SKILL.md into a fresh skills directory (no companion YAML!)
        Path freshDir = Files.createTempDirectory("awd-reimport-tabular-");
        try {
            SkillProperties freshProps = new SkillProperties();
            freshProps.setDir(freshDir.toString());
            SkillRegistry freshReg = new SkillRegistry(freshProps, null, new PluginService(), null);
            freshReg.init();
            SkillMarkdownPackageService freshSvc = new SkillMarkdownPackageService(freshProps, freshReg);

            var reparsed = freshSvc.parse(exported.content(), exported.fileName(), List.of());
            assertEquals("tabular", reparsed.kind());
            assertEquals(5, reparsed.tabularColumns().size());
            assertEquals("Direction", reparsed.tabularColumns().get(0).title());
            assertEquals(List.of("Mutual", "Unilateral"), reparsed.tabularColumns().get(0).choices());
            assertEquals("date", reparsed.tabularColumns().get(1).type());
            assertEquals("amount", reparsed.tabularColumns().get(2).type());
            assertEquals("yesno", reparsed.tabularColumns().get(3).type());

            var reimported = freshSvc.importPackage(reparsed, false);
            assertEquals(5, reimported.skill().getTabularColumnCount());
            assertTrue(Files.isRegularFile(freshDir.resolve("nda-tabular-review/table-columns.yaml")),
                    "Re-importing inline tabular_columns SKILL.md must persist table-columns.yaml");
        } finally {
            try (var s = Files.walk(freshDir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }

        // Overwrite with a non-tabular assistant skill (no table-columns.yaml, no LICENSE/NOTICE) -> stale companions removed
        String replacementAssistant = """
                ---
                name: "nda-tabular-review"
                description: "Replaced by plain assistant instructions without table columns."
                ---
                # NDA Assistant Replacement

                Summarize key NDA risks in prose.
                """;
        var replacementParsed = service.parse(replacementAssistant, "SKILL.md", List.of());
        var overwritten = service.importPackage(replacementParsed, true);
        assertTrue(overwritten.overwritten());
        assertEquals(0, overwritten.skill().getTabularColumnCount());
        assertFalse(Files.exists(skillDir.resolve("table-columns.yaml")), "Stale table-columns.yaml must be deleted on overwrite");
        assertFalse(Files.exists(skillDir.resolve("LICENSE")), "Stale LICENSE must be deleted on overwrite");
        assertFalse(Files.exists(skillDir.resolve("NOTICE.txt")), "Stale NOTICE.txt must be deleted on overwrite");
    }

    @Test
    @DisplayName("Attribution [Fix 5]: does not invent AGPL/AI WorkDeck on third-party export, preserves credits and LICENSE/NOTICE through export -> re-import")
    void preservesThirdPartyAttributionAndCreditsFaithfully() throws Exception {
        String thirdPartyNoLicenseOrAuthor = """
                ---
                name: "firm-internal-review"
                description: "Internal review guide with unspecified license and author."
                credits:
                  - "M&A Practice Group"
                  - "Adapted from Firm Playbook 2026"
                ---
                # Firm Internal Review

                Check indemnity caps and survival periods.
                """;
        var parsed = service.parse(thirdPartyNoLicenseOrAuthor, "SKILL.md", List.of(
                new SkillMarkdownPackageService.CompanionFile("LICENSE.md", "Proprietary internal use only."),
                new SkillMarkdownPackageService.CompanionFile("NOTICE", "Keep internal attribution intact.")
        ));
        assertNull(parsed.license());
        assertNull(parsed.author());
        assertTrue(parsed.warnings().isEmpty(), "LICENSE.md and NOTICE must not produce unsupported-file warnings");
        assertTrue(parsed.credits().contains("M&A Practice Group"));
        assertTrue(parsed.credits().contains("Adapted from Firm Playbook 2026"));

        service.importPackage(parsed, false);
        var exported = service.exportSkillMarkdown("firm-internal-review", "en-US");
        String md = exported.content();
        assertFalse(md.contains("AGPL-3.0-or-later"), "Must not invent AGPL license for third-party skill");
        assertFalse(md.contains("author: AI WorkDeck"), "Must not invent AI WorkDeck author for third-party skill");
        assertFalse(md.contains("Exported from AI WorkDeck"), "Must not invent AI WorkDeck provenance for third-party skill");
        assertTrue(md.contains("credits:"), "Must preserve credits on export");
        assertTrue(md.contains("M&A Practice Group"));
        assertTrue(md.contains("Adapted from Firm Playbook 2026"));
        assertTrue(md.contains("Proprietary internal use only."), "Exported SKILL.md must retain saved LICENSE.md text");
        assertTrue(md.contains("Keep internal attribution intact."), "Exported SKILL.md must retain saved NOTICE text");

        // Re-import ONLY the single exported SKILL.md into a fresh skills directory and verify LICENSE.md & NOTICE round-trip
        Path freshDir = Files.createTempDirectory("awd-reimport-notices-");
        try {
            SkillProperties freshProps = new SkillProperties();
            freshProps.setDir(freshDir.toString());
            SkillRegistry freshReg = new SkillRegistry(freshProps, null, new PluginService(), null);
            freshReg.init();
            SkillMarkdownPackageService freshSvc = new SkillMarkdownPackageService(freshProps, freshReg);

            var reparsed = freshSvc.parse(md, exported.fileName(), List.of());
            assertNull(reparsed.license());
            assertNull(reparsed.author());
            assertTrue(reparsed.credits().contains("M&A Practice Group"));
            assertEquals("Proprietary internal use only.", reparsed.noticeFiles().get("LICENSE.md"));
            assertEquals("Keep internal attribution intact.", reparsed.noticeFiles().get("NOTICE"));

            freshSvc.importPackage(reparsed, false);
            assertEquals("Proprietary internal use only.",
                    Files.readString(freshDir.resolve("firm-internal-review/LICENSE.md"), StandardCharsets.UTF_8));
            assertEquals("Keep internal attribution intact.",
                    Files.readString(freshDir.resolve("firm-internal-review/NOTICE"), StandardCharsets.UTF_8));
        } finally {
            try (var s = Files.walk(freshDir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    @DisplayName("Attribution [Fix 5]: legacy marketplace third-party skill.yml without imported_format never gets AI WorkDeck/AGPL defaults on export")
    void legacyThirdPartySkillYmlWithoutImportedFormatDoesNotGetFirstPartyDefaults() throws Exception {
        Path legacyDir = tempSkillsDir.resolve("legacy-vendor-skill");
        Files.createDirectories(legacyDir);
        Files.writeString(legacyDir.resolve("skill.yml"), """
                id: legacy-vendor-skill
                name: Legacy Vendor Skill
                description: Installed from an external marketplace bundle without imported_format or license/author.
                triggers:
                  - legacy vendor
                prompt: prompt.md
                languages:
                  - en-US
                """, StandardCharsets.UTF_8);
        Files.writeString(legacyDir.resolve("prompt.md"), "# Legacy Vendor Skill\n\nInspect contract renewal dates.\n",
                StandardCharsets.UTF_8);
        Files.writeString(legacyDir.resolve("NOTICE"), "Legacy vendor copyright notice.", StandardCharsets.UTF_8);

        registry.rescan();
        SkillDefinition loaded = registry.getSkill("legacy-vendor-skill").orElse(null);
        assertNotNull(loaded);
        assertNull(loaded.getImportedFormat());
        assertFalse(loaded.isAuthoredLocally());
        assertNull(loaded.getSourcePluginId());

        var exported = service.exportSkillMarkdown("legacy-vendor-skill", "en-US");
        String md = exported.content();
        assertFalse(md.contains("AGPL-3.0-or-later"), "Legacy third-party skill must never acquire invented AGPL license");
        assertFalse(md.contains("author: AI WorkDeck"), "Legacy third-party skill must never acquire invented AI WorkDeck author");
        assertFalse(md.contains("Exported from AI WorkDeck"), "Legacy third-party skill must never acquire invented AI WorkDeck provenance");
        assertTrue(md.contains("Legacy vendor copyright notice."), "Legacy third-party NOTICE file must be preserved on export");

        var reparsed = service.parse(md, exported.fileName(), List.of());
        assertNull(reparsed.license());
        assertNull(reparsed.author());
        assertEquals("Legacy vendor copyright notice.", reparsed.noticeFiles().get("NOTICE"));
    }

    @Test
    @DisplayName("Exports all 3 new built-in bilingual legal skills cleanly in both ZH and EN")
    void exportsBuiltInLegalSkillsCleanly() {
        SkillProperties builtinProps = new SkillProperties();
        builtinProps.setDir(Path.of("skills").toString());
        SkillRegistry builtinReg = new SkillRegistry(builtinProps, null, new PluginService(), null);
        builtinReg.init();
        SkillMarkdownPackageService builtinSvc = new SkillMarkdownPackageService(builtinProps, builtinReg);

        for (String id : List.of("citation-hallucination-audit", "closing-cp-checklist", "deal-issues-list")) {
            var zhExport = builtinSvc.exportSkillMarkdown(id, "zh-CN");
            var enExport = builtinSvc.exportSkillMarkdown(id, "en-US");

            var reparsedZh = builtinSvc.parse(zhExport.content(), zhExport.fileName(), List.of());
            var reparsedEn = builtinSvc.parse(enExport.content(), enExport.fileName(), List.of());

            assertEquals(id, reparsedZh.id());
            assertEquals(id, reparsedEn.id());
            assertEquals("AGPL-3.0-or-later", reparsedZh.license());
            assertTrue(reparsedZh.languages().containsAll(List.of("zh-CN", "en-US")));
            assertFalse(reparsedEn.bodyMarkdown().isBlank());
        }
    }

    private static byte[] buildZip(Map<String, String> entries) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }
}
