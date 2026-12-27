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
 * Every class that takes the content of a stored file either looks at the "keep from the AI" mark or is listed
 * here with the reason it need not (dev-board#2801). A new reader fails this test until somebody decides which.
 *
 * <p>If the content can reach a model: call {@link ProjectFileAccessService#canAiRead}, or read through
 * {@link DocumentTextService} / {@code ProjectFileTextExtractor}, which refuse by default. The test sees the
 * class, not the line: a second read inside a class that already checks still needs the reviewer's eye.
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
            "DocumentMirrorWriter MobileCaptureMoveFiles MobileRelayClientService MobileTransferService ProjectCatalogService",
            "text comes from a service that refuses marked files; the direct read is for a hash",
            "DdMaterialService DocInsightService",
            "the user sends the file to people, or starts the transcription of a recording",
            "ImProjectFiles MeetingTranscriptionService",
            "chat attachments, not project files",
            "ImAgentService",
            "reads the phone's cloud copies, which do not carry the mark yet",
            "MobileAssistantService");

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
