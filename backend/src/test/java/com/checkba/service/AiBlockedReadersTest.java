// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A reminder for the common case (dev-board#2801): a source file whose text calls one of the read methods in
 * {@link #READS} must also mention the "keep from the AI" mark, or be listed here with the reason it need not.
 *
 * <p>It compares words, not behaviour. It does not notice a read through any other method or plain file access,
 * a second read in a class that already mentions the mark, a check that is there but not on the path that reads,
 * or code that gives away only a file name. Those need a reviewer, and {@code AiBlockedFileAcceptanceTest}.
 *
 * <p>If the content can reach a model: call {@link ProjectFileAccessService#canAiRead}, or read through
 * {@link DocumentTextService} / {@code ProjectFileTextExtractor}, which refuse by default.
 */
class AiBlockedReadersTest {

    private static final Pattern READS = Pattern.compile("getFileBytes\\(|\\.load\\(|[rR]esolver\\.resolve\\(|extractBytes\\("
            + "|readBlobAtCommit\\(|torage\\.resolve\\(|extract(?:Plain)?TextForUser\\(");
    private static final Pattern CHECKS = Pattern.compile("canAiRead|aiRefusal|aiBlocked|keptFromAi|[tT]oolFileGuard");

    private static final Map<String, String> EXEMPT = Map.of(
            "not a project file: settings, skills, fonts, providers, addresses, uploads handed over as they are",
            "ExternalServiceAvailability LegalInfoProtector MemoryFileCodec OcrService PdfEditService Pdfbox3TikaPdfParser "
                    + "PkulawChannel PlatformServiceController ProjectStoreQuarantine QichachaService RepoIdentityGuard RepoState "
                    + "SkillMarkdownPackageService SkillRegistry SsrfGuard TabularShareService TushareService VaultSyncService WebTools",
            "loads only what the feature wrote itself, or the page layout without the text",
            "AiDocxExportService DocxProfileReader ImageAssetTools LitigationVisualPanelService LitigationVisualTools StyleProfileResolver",
            "runs in a sandbox that is given files by checked callers",
            "PythonTools",
            "the lawyer's own viewing, storing, versions and exports; nothing goes to a model",
            "ClipboardService DdCloudMigrationService DdOriginalGuard DdService DocumentCheckpointService LocalFileStorageService "
                    + "LocalProjectService MatterArchiveExportService MemoryRepoService MemorySyncService MergeAnalysisService "
                    + "ProjectFileCleanCopyService ProjectFileContentService ProjectFilePdfLocateController ProjectFilePdfService "
                    + "ProjectRepoService ScratchTransferService UserController VersionController WebFavoriteService",
            "moves bytes between the user's own devices and storage",
            "DocumentMirrorWriter MobileCaptureMoveFiles MobileTransferService ProjectCatalogService",
            "text comes from a service that refuses marked files; the direct read is for a hash",
            "DdMaterialService",
            "the user sends the file to people, or starts the transcription of a recording",
            "ImProjectFiles MeetingTranscriptionService",
            "chat attachments, not project files",
            "ImAgentService");

    @Test void everyReaderChecksTheMarkOrSaysWhyNot() throws Exception {
        Set<String> unchecked = new TreeSet<>();
        try (var sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(p -> p.toString().endsWith(".java")).toList()) {
                String code = Files.readString(source);
                if (READS.matcher(code).find() && !CHECKS.matcher(code).find())
                    unchecked.add(source.getFileName().toString().replace(".java", ""));
            }
        }
        List<String> listed = EXEMPT.values().stream().flatMap(names -> List.of(names.split(" ")).stream()).toList();
        assertEquals(listed.stream().sorted().collect(Collectors.joining("\n")), String.join("\n", unchecked),
                "left: exempt with a reason; right: reads files without looking at the mark");
    }
}
