// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.skill;

import com.checkba.service.LangText;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Open-standard {@code SKILL.md} (Agent Skills / mike-skills compatible) parser, safe declarative importer,
 * Tabular Review Playbook column extractor, and portable exporter (dev-board#2565).
 *
 * <p><b>Security boundary (non-negotiable):</b>
 * <ul>
 *   <li>Imported {@code SKILL.md} bundles are strictly declarative prompt/workflow instructions (YAML frontmatter +
 *       Markdown body + optional read-only {@code references/*.md} / {@code table-columns.yaml}).</li>
 *   <li>Executable scripts ({@code *.sh}, {@code *.py}, {@code *.js}, {@code *.ps1}, {@code scripts/*}, binaries, etc.)
 *       are <b>NEVER</b> executed and <b>NEVER</b> written to disk; they are stripped and explicitly reported in
 *       {@code skippedScripts}.</li>
 *   <li>YAML is parsed strictly via SnakeYAML {@link SafeConstructor} with alias &amp; nesting caps.</li>
 *   <li>All companion paths are sanitized against traversal ({@code ..}), absolute paths, Windows drive prefixes,
 *       null bytes, and symlink escapes; file-size and entry-count caps are enforced.</li>
 *   <li>Imported third-party skills always default to {@link SkillDefinition.ToolPolicy#PASSTHROUGH} so they cannot
 *       break editing surfaces or grant unlisted host capabilities.</li>
 * </ul>
 */
@Service
@Slf4j
public class SkillMarkdownPackageService {

    public static final String IMPORTED_FORMAT_SKILL_MD = "skill-md";
    public static final int MAX_SKILL_MD_BYTES = 200 * 1024;
    public static final int MAX_REFERENCE_BYTES = 100 * 1024;
    public static final int MAX_TOTAL_BYTES = 512 * 1024;
    public static final int MAX_COMPANION_FILES = 20;
    public static final int MAX_ZIP_BYTES = 1024 * 1024;
    public static final int MAX_ZIP_ENTRIES = 64;
    public static final int MAX_TABULAR_COLUMNS = 50;
    public static final int MAX_PROMPT_CHARS = 80_000;

    static final Pattern VALID_SKILL_ID = Pattern.compile("^[a-z0-9][a-z0-9-]{1,49}$");
    private static final Pattern SAFE_TOOL_NAME = Pattern.compile("^[a-z][a-z0-9_]{1,63}$");
    private static final Pattern SAFE_URL = Pattern.compile("^https?://\\S+$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:");
    private static final Pattern NON_SLUG = Pattern.compile("[^a-z0-9]+");
    private static final Pattern FRONTMATTER_DELIM = Pattern.compile("^---[ \\t]*$");
    private static final Pattern FRONTMATTER_END = Pattern.compile("^(?:---|\\.\\.\\.)[ \\t]*$");

    private static final Set<String> EXECUTABLE_EXTENSIONS = Set.of(
            "sh", "bash", "zsh", "csh", "fish", "ksh",
            "py", "pyc", "pyo", "pyw",
            "js", "mjs", "cjs", "ts", "mts", "cts", "jsx", "tsx",
            "rb", "pl", "pm", "php", "lua", "go", "rs", "c", "cc", "cpp", "h", "hpp",
            "java", "kt", "kts", "swift", "groovy", "scala",
            "bat", "cmd", "ps1", "psm1", "psd1", "vbs", "wsf", "hta",
            "exe", "dll", "so", "dylib", "jar", "war", "ear", "class",
            "app", "dmg", "pkg", "msi", "bin", "com", "scr", "wasm", "elf"
    );

    private static final Set<String> EXECUTABLE_DIRS = Set.of("scripts", "script", "bin", "libexec", "hooks");

    private static final List<String> PACKAGE_NOTICE_FILES = List.of(
            "LICENSE", "LICENSE.md", "LICENSE.txt",
            "NOTICE", "NOTICE.md", "NOTICE.txt"
    );

    /**
     * Explicit allowlist of first-party skills bundled by the product itself.
     * Export defaults (the product / AGPL-3.0-or-later) are granted ONLY to skills
     * with positive first-party provenance — never to legacy or unknown third-party skills.
     */
    private static final Set<String> FIRST_PARTY_BUILTIN_SKILL_IDS = Set.of(
            "citation-hallucination-audit",
            "closing-cp-checklist",
            "contract-review",
            "cross-border-nda-safe-review",
            "deal-issues-list",
            "desensitize",
            "evidence-linked-report",
            "file-organization",
            "legal-news-review",
            "legal-opinion-review",
            "listing-pathway",
            "litigation-visual",
            "meeting-recorder",
            "plugin-dev",
            "presentation-design",
            "shareholder-meeting-verification",
            "tencent-meeting",
            "text-to-speech"
    );

    private final SkillProperties properties;
    private final SkillRegistry skillRegistry;

    public SkillMarkdownPackageService(SkillProperties properties, SkillRegistry skillRegistry) {
        this.properties = properties;
        this.skillRegistry = skillRegistry;
    }

    /** Companion file input for multi-file folder/zip imports. */
    public record CompanionFile(String path, String content) {}

    /** Tabular Review Playbook column extracted from {@code table-columns.yaml} or frontmatter. */
    public record TabularColumnSpec(
            int index,
            String title,
            String prompt,
            String type,
            String sourceFormat,
            List<String> choices,
            String guidance
    ) {}

    /** Parsed declarative {@code SKILL.md} package (preview or ready for persistence). */
    public record ParsedSkillPackage(
            String id,
            String name,
            String nameEn,
            String description,
            String descriptionEn,
            String version,
            String author,
            String authorUrl,
            String license,
            String compatibility,
            String kind,
            String category,
            String provenance,
            List<String> languages,
            List<String> tags,
            List<String> triggers,
            List<String> triggersEn,
            List<String> allowedTools,
            List<String> credits,
            String output,
            String outputEn,
            String bodyMarkdown,
            String composedPrompt,
            String composedPromptEn,
            String rawSkillMarkdown,
            String rawTableColumnsYaml,
            List<String> referenceFiles,
            Map<String, String> noticeFiles,
            List<TabularColumnSpec> tabularColumns,
            List<String> skippedScripts,
            List<String> warnings
    ) {}

    /** Import result returned by REST API and callers. */
    public record ImportResult(
            SkillDefinition skill,
            ParsedSkillPackage parsed,
            boolean overwritten
    ) {}

    /** Exported portable {@code SKILL.md} payload. */
    public record ExportResult(
            String skillId,
            String fileName,
            String content,
            String tableColumnsYaml
    ) {}

    // ==================== Parsing ====================

    /**
     * Parse a {@code SKILL.md} text plus optional companion files ({@code references/*.md}, {@code table-columns.yaml})
     * without writing anything to disk.
     */
    public ParsedSkillPackage parse(String skillMarkdown, String fileNameHint, List<CompanionFile> companions) {
        if (skillMarkdown == null || skillMarkdown.isBlank()) {
            throw new IllegalArgumentException(LangText.of(
                    "SKILL.md 内容不能为空",
                    "SKILL.md content cannot be empty"));
        }
        String normalizedMd = stripBomAndNormalizeNewlines(skillMarkdown);
        int mdBytes = normalizedMd.getBytes(StandardCharsets.UTF_8).length;
        if (mdBytes > MAX_SKILL_MD_BYTES) {
            throw new IllegalArgumentException(LangText.of(
                    "SKILL.md 文件过大（上限 " + (MAX_SKILL_MD_BYTES / 1024) + " KB）",
                    "SKILL.md exceeds the maximum size of " + (MAX_SKILL_MD_BYTES / 1024) + " KB"));
        }

        FrontmatterSplit split = splitFrontmatter(normalizedMd);
        Map<String, Object> fm = split.frontmatter();
        Map<String, Object> meta = asMap(fm.get("metadata"));

        String body = split.body().trim();
        if (body.isEmpty()) {
            throw new IllegalArgumentException(LangText.of(
                    "SKILL.md 缺少正文指令内容",
                    "SKILL.md must include Markdown instruction content"));
        }

        List<String> skippedScripts = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, String> safeReferences = new LinkedHashMap<>();
        Map<String, String> safeNoticeFiles = new LinkedHashMap<>();
        String tableColumnsYaml = null;
        int totalBytes = mdBytes;
        int companionCount = 0;

        if (companions != null) {
            List<CompanionFile> sorted = new ArrayList<>(companions);
            sorted.sort(Comparator.comparing(c -> c == null || c.path() == null ? "" : c.path()));
            for (CompanionFile cf : sorted) {
                if (cf == null || cf.path() == null || cf.path().isBlank()) continue;
                String relPath = sanitizeRelativePath(cf.path());
                if (isExecutablePath(relPath)) {
                    skippedScripts.add(relPath);
                    continue;
                }
                if (relPath.equalsIgnoreCase("SKILL.md")) {
                    continue;
                }
                companionCount++;
                if (companionCount > MAX_COMPANION_FILES) {
                    throw new IllegalArgumentException(LangText.of(
                            "附带文件数量超过上限（最多 " + MAX_COMPANION_FILES + " 个）",
                            "Too many companion files (maximum " + MAX_COMPANION_FILES + ")"));
                }
                String content = cf.content() == null ? "" : stripBomAndNormalizeNewlines(cf.content());
                int bytes = content.getBytes(StandardCharsets.UTF_8).length;
                if (bytes > MAX_REFERENCE_BYTES) {
                    throw new IllegalArgumentException(LangText.of(
                            "附带文件过大：" + relPath + "（单文件上限 " + (MAX_REFERENCE_BYTES / 1024) + " KB）",
                            "Companion file too large: " + relPath + " (limit " + (MAX_REFERENCE_BYTES / 1024) + " KB)"));
                }
                totalBytes += bytes;
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw new IllegalArgumentException(LangText.of(
                            "Skill 包总大小超过上限（" + (MAX_TOTAL_BYTES / 1024) + " KB）",
                            "Total skill package size exceeds limit (" + (MAX_TOTAL_BYTES / 1024) + " KB)"));
                }

                String lower = relPath.toLowerCase(Locale.ROOT);
                String noticeFileName = canonicalNoticeFileName(relPath);
                if (lower.equals("table-columns.yaml") || lower.equals("table-columns.yml")) {
                    tableColumnsYaml = content;
                } else if (noticeFileName != null) {
                    if (!content.isBlank()) {
                        safeNoticeFiles.put(noticeFileName, content);
                    }
                } else if ((lower.startsWith("references/") || lower.startsWith("checklists/"))
                        && (lower.endsWith(".md") || lower.endsWith(".txt"))) {
                    if (!content.isBlank()) {
                        safeReferences.put(relPath, content.trim());
                    }
                } else if (lower.endsWith(".md") && !lower.contains("/")) {
                    // Optional sibling markdown doc (e.g. RUBRIC.md) treated as read-only reference
                    if (!content.isBlank() && !lower.equals("readme.md")) {
                        safeReferences.put(relPath, content.trim());
                    }
                } else {
                    warnings.add(LangText.of(
                            "已忽略非文本/不支持的附带文件：" + relPath,
                            "Ignored unsupported companion file: " + relPath));
                }
            }
        }

        // Also restore embedded notices from exported SKILL.md frontmatter (companion files take precedence)
        if (fm.get("notices") instanceof Map<?, ?> embeddedNotices) {
            for (Map.Entry<?, ?> ne : embeddedNotices.entrySet()) {
                if (ne.getKey() == null || ne.getValue() == null) continue;
                String noticeName = canonicalNoticeFileName(String.valueOf(ne.getKey()).trim());
                if (noticeName == null || safeNoticeFiles.containsKey(noticeName)) continue;
                String noticeText = stripBomAndNormalizeNewlines(String.valueOf(ne.getValue()));
                if (noticeText.isBlank()) continue;
                int bytes = noticeText.getBytes(StandardCharsets.UTF_8).length;
                if (bytes > MAX_REFERENCE_BYTES) {
                    throw new IllegalArgumentException(LangText.of(
                            "内嵌声明文件过大：" + noticeName + "（单文件上限 " + (MAX_REFERENCE_BYTES / 1024) + " KB）",
                            "Embedded notice too large: " + noticeName + " (limit " + (MAX_REFERENCE_BYTES / 1024) + " KB)"));
                }
                totalBytes += bytes;
                if (totalBytes > MAX_TOTAL_BYTES) {
                    throw new IllegalArgumentException(LangText.of(
                            "Skill 包总大小超过上限（" + (MAX_TOTAL_BYTES / 1024) + " KB）",
                            "Total skill package size exceeds limit (" + (MAX_TOTAL_BYTES / 1024) + " KB)"));
                }
                safeNoticeFiles.put(noticeName, noticeText);
            }
        }

        // Resolve identifiers & display names
        String rawName = firstNonBlank(asString(fm.get("name")), asString(meta.get("name")));
        String displayName = firstNonBlank(
                asString(fm.get("display_name")),
                asString(fm.get("title")),
                asString(meta.get("aiworkdeck-display-name")),
                asString(meta.get("mike-display-name")),
                extractFirstHeading(body),
                rawName,
                stripExtension(fileNameHint)
        );
        String nameEn = firstNonBlank(
                asString(fm.get("name_en")),
                asString(meta.get("aiworkdeck-display-name-en")),
                asString(meta.get("mike-display-name")),
                isMostlyAscii(displayName) ? displayName : null
        );
        String id = resolveSkillId(rawName, displayName, fileNameHint);

        if (displayName == null || displayName.isBlank()) {
            displayName = id;
        }
        if (displayName.length() > 120) {
            displayName = displayName.substring(0, 120).trim();
        }

        String description = firstNonBlank(
                asString(fm.get("description")),
                asString(meta.get("description")),
                firstParagraph(body),
                displayName
        );
        if (description.length() > 500) {
            description = description.substring(0, 500).trim();
        }
        String descriptionEn = firstNonBlank(
                asString(fm.get("description_en")),
                asString(meta.get("description_en")),
                isMostlyAscii(description) ? description : null
        );

        String license = firstNonBlank(asString(fm.get("license")), asString(meta.get("license")));
        String version = firstNonBlank(asString(fm.get("version")), asString(meta.get("version")), "1.0.0");
        String author = firstNonBlank(asString(fm.get("author")), asString(meta.get("author")));
        String authorUrl = sanitizeUrl(firstNonBlank(
                asString(fm.get("author_url")),
                asString(fm.get("homepage")),
                asString(meta.get("author_url")),
                asString(meta.get("homepage"))
        ));
        String compatibility = firstNonBlank(asString(fm.get("compatibility")), asString(meta.get("compatibility")));
        String kind = firstNonBlank(
                asString(fm.get("kind")),
                asString(meta.get("mike-type")),
                tableColumnsYaml != null ? "tabular" : "assistant"
        ).toLowerCase(Locale.ROOT);
        String category = firstNonBlank(
                asString(fm.get("category")),
                asString(meta.get("aiworkdeck-category")),
                asString(meta.get("practice"))
        );

        List<String> tags = parseStringList(fm.get("tags"));
        if (tags.isEmpty()) tags = parseStringList(meta.get("tags"));
        if (tags.isEmpty()) tags = parseStringList(fm.get("keywords"));

        List<String> languages = resolveLanguages(fm.get("languages"), meta.get("language"));
        List<String> triggers = parseStringList(fm.get("triggers"));
        if (triggers.isEmpty()) triggers = parseStringList(meta.get("aiworkdeck-triggers"));
        List<String> triggersEn = parseStringList(fm.get("triggers_en"));
        if (triggersEn.isEmpty()) triggersEn = parseStringList(meta.get("aiworkdeck-triggers-en"));

        if (triggers.isEmpty() && triggersEn.isEmpty()) {
            triggers = deriveDefaultTriggers(id, displayName, tags);
        } else if (triggers.isEmpty()) {
            triggers = new ArrayList<>(triggersEn);
        }

        List<String> allowedTools = parseAllowedTools(fm.get("allowed-tools"), fm.get("allowed_tools"));

        String output = firstNonBlank(asString(fm.get("output")), asString(meta.get("output")));
        String outputEn = firstNonBlank(asString(fm.get("output_en")), asString(meta.get("output_en")));

        // Provenance & credits preservation
        String explicitProvenance = formatProvenance(fm.get("provenance"), meta);
        String provenance = buildProvenanceSummary(explicitProvenance, author, license, meta);
        List<String> credits = new ArrayList<>(parseStringList(fm.get("credits")));
        if (provenance != null && !provenance.isBlank() && credits.stream().noneMatch(c -> c.equals(provenance))) {
            credits.add(provenance);
        }

        // Tabular columns (from sibling table-columns.yaml or frontmatter)
        List<TabularColumnSpec> tabularColumns = new ArrayList<>();
        if (tableColumnsYaml != null && !tableColumnsYaml.isBlank()) {
            tabularColumns.addAll(parseTableColumnsYaml(tableColumnsYaml));
        } else if (fm.get("tabular_columns") != null || fm.get("columns") != null) {
            Object rawCols = fm.get("tabular_columns") != null ? fm.get("tabular_columns") : fm.get("columns");
            tabularColumns.addAll(parseTableColumnsObject(rawCols));
        }
        if (!tabularColumns.isEmpty() && !"tabular".equals(kind)) {
            kind = "tabular";
        }

        // Compose safe runtime prompt (body + read-only references)
        StringBuilder composed = new StringBuilder(body);
        if (!safeReferences.isEmpty()) {
            composed.append("\n\n---\n\n## Reference Documents (Read-Only)\n");
            for (Map.Entry<String, String> entry : safeReferences.entrySet()) {
                composed.append("\n### ").append(entry.getKey()).append("\n\n")
                        .append(entry.getValue()).append("\n");
            }
        }
        if (!tabularColumns.isEmpty() && !body.contains("## Tabular Review Columns")) {
            composed.append("\n\n---\n\n## Tabular Review Columns\n\n");
            for (TabularColumnSpec col : tabularColumns) {
                composed.append("- **").append(col.title()).append("** (").append(col.type()).append("): ")
                        .append(col.prompt()).append("\n");
            }
        }
        String composedPrompt = composed.toString();
        if (composedPrompt.length() > MAX_PROMPT_CHARS) {
            throw new IllegalArgumentException(LangText.of(
                    "合并参考文档后的 Skill 正文超过上限（" + MAX_PROMPT_CHARS + " 字）",
                    "Combined skill instructions and references exceed the limit (" + MAX_PROMPT_CHARS + " characters)"));
        }

        if (!skippedScripts.isEmpty()) {
            warnings.add(LangText.of(
                    "已跳过 " + skippedScripts.size() + " 个脚本或可执行文件（仅支持纯文本指令）：" + String.join(", ", skippedScripts),
                    "Skipped " + skippedScripts.size() + " executable/script file(s) (declarative instructions only): "
                            + String.join(", ", skippedScripts)));
        }

        String composedPromptEn = isMostlyAscii(composedPrompt) ? composedPrompt : null;

        return new ParsedSkillPackage(
                id,
                displayName,
                nameEn,
                description,
                descriptionEn,
                version,
                author,
                authorUrl,
                license,
                compatibility,
                kind,
                category,
                provenance,
                languages,
                tags,
                triggers,
                triggersEn,
                allowedTools,
                credits,
                output,
                outputEn,
                body,
                composedPrompt,
                composedPromptEn,
                normalizedMd,
                tableColumnsYaml,
                new ArrayList<>(safeReferences.keySet()),
                Collections.unmodifiableMap(new LinkedHashMap<>(safeNoticeFiles)),
                tabularColumns,
                skippedScripts,
                warnings
        );
    }

    /**
     * Parse a zipped {@code SKILL.md} bundle (e.g. a downloaded skill folder archive).
     * Enforces zip-bomb size/entry caps, rejects path traversal, and strips executable scripts.
     */
    public ParsedSkillPackage parseZip(byte[] zipBytes, String fileNameHint) {
        if (zipBytes == null || zipBytes.length == 0) {
            throw new IllegalArgumentException(LangText.of("压缩包不能为空", "ZIP archive cannot be empty"));
        }
        if (zipBytes.length > MAX_ZIP_BYTES) {
            throw new IllegalArgumentException(LangText.of(
                    "压缩包过大（上限 " + (MAX_ZIP_BYTES / 1024) + " KB）",
                    "ZIP archive exceeds maximum size (" + (MAX_ZIP_BYTES / 1024) + " KB)"));
        }

        Map<String, byte[]> rawEntries = new LinkedHashMap<>();
        int entryCount = 0;
        long totalUncompressed = 0L;

        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            byte[] buf = new byte[4096];
            while ((entry = zis.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw new IllegalArgumentException(LangText.of(
                            "压缩包内文件过多（最多 " + MAX_ZIP_ENTRIES + " 个）",
                            "ZIP archive has too many entries (maximum " + MAX_ZIP_ENTRIES + ")"));
                }
                boolean isDir = entry.isDirectory();
                String rawName = entry.getName();
                String clean = null;
                boolean ignored = isDir;
                if (isDir) {
                    String trimmedDir = rawName == null ? "" : rawName.trim().replace('\\', '/');
                    if (!trimmedDir.isEmpty() && !"./".equals(trimmedDir) && !".".equals(trimmedDir)) {
                        sanitizeRelativePath(rawName);
                    }
                } else {
                    clean = sanitizeRelativePath(rawName);
                    // Ignore macOS archive metadata files while still accounting for their bytes below
                    ignored = clean.startsWith("__MACOSX/")
                            || clean.endsWith("/.DS_Store")
                            || clean.equals(".DS_Store");
                }
                ByteArrayOutputStream baos = ignored ? null : new ByteArrayOutputStream();
                int n;
                while ((n = zis.read(buf)) > 0) {
                    totalUncompressed += n;
                    if (totalUncompressed > MAX_ZIP_BYTES) {
                        throw new IllegalArgumentException(LangText.of(
                                "压缩包解压后超过大小上限（" + (MAX_ZIP_BYTES / 1024) + " KB）",
                                "Decompressed ZIP exceeds maximum size (" + (MAX_ZIP_BYTES / 1024) + " KB)"));
                    }
                    if (baos != null) {
                        baos.write(buf, 0, n);
                    }
                }
                if (baos != null) {
                    rawEntries.put(clean, baos.toByteArray());
                }
                zis.closeEntry();
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException(LangText.of("无法读取压缩包：", "Failed to read ZIP archive: ") + e.getMessage(), e);
        }

        // Strip common single top-level directory prefix (e.g. "my-skill/SKILL.md" -> "SKILL.md")
        Map<String, byte[]> normalized = stripCommonRootDir(rawEntries);

        String skillMdKey = null;
        for (String key : normalized.keySet()) {
            if (key.equalsIgnoreCase("SKILL.md")) {
                skillMdKey = key;
                break;
            }
        }
        if (skillMdKey == null) {
            throw new IllegalArgumentException(LangText.of(
                    "压缩包根目录未找到 SKILL.md 文件",
                    "No SKILL.md found at the root of the ZIP archive"));
        }

        String skillMdText = new String(normalized.get(skillMdKey), StandardCharsets.UTF_8);
        List<CompanionFile> companions = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : normalized.entrySet()) {
            if (e.getKey().equals(skillMdKey)) continue;
            String text = isExecutablePath(e.getKey()) ? "" : new String(e.getValue(), StandardCharsets.UTF_8);
            companions.add(new CompanionFile(e.getKey(), text));
        }
        return parse(skillMdText, fileNameHint, companions);
    }

    /**
     * Safely parse a directory containing {@code SKILL.md} (used for drop-in {@code skills/<id>/SKILL.md} discovery).
     * Rejects symlinks escaping the directory and ignores executable scripts.
     */
    public ParsedSkillPackage parseDirectory(Path dir) throws IOException {
        if (dir == null || Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Not a safe regular directory: " + dir);
        }
        Path realRoot = dir.toRealPath();
        String skillMd = readBoundedRegularFile(realRoot, "SKILL.md", MAX_SKILL_MD_BYTES);
        if (skillMd == null) {
            throw new IllegalArgumentException("Missing regular SKILL.md in " + dir);
        }

        List<CompanionFile> companions = new ArrayList<>();
        try (var stream = Files.walk(realRoot, 3)) {
            List<Path> entries = stream
                    .filter(p -> !p.equals(realRoot))
                    .sorted()
                    .toList();
            for (Path p : entries) {
                if (Files.isSymbolicLink(p)) {
                    throw new IllegalArgumentException("Symbolic links are not allowed in SKILL.md directories: " + p.getFileName());
                }
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    if (!p.toRealPath().startsWith(realRoot)) {
                        throw new IllegalArgumentException("Directory escapes skill directory: " + p.getFileName());
                    }
                    continue;
                }
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path real = p.toRealPath();
                if (!real.startsWith(realRoot)) {
                    throw new IllegalArgumentException("Path escapes skill directory: " + p.getFileName());
                }
                String rel = realRoot.relativize(p).toString().replace('\\', '/');
                if (rel.equalsIgnoreCase("SKILL.md")) continue;
                if (isExecutablePath(rel)) {
                    companions.add(new CompanionFile(rel, ""));
                    continue;
                }
                String lower = rel.toLowerCase(Locale.ROOT);
                if (lower.equals("table-columns.yaml") || lower.equals("table-columns.yml")
                        || canonicalNoticeFileName(rel) != null
                        || ((lower.startsWith("references/") || lower.startsWith("checklists/"))
                        && (lower.endsWith(".md") || lower.endsWith(".txt")))) {
                    companions.add(new CompanionFile(rel, readBoundedPath(real, rel, MAX_REFERENCE_BYTES)));
                }
            }
        }
        return parse(skillMd, dir.getFileName() != null ? dir.getFileName().toString() : null, companions);
    }

    /**
     * Parse standalone {@code table-columns.yaml} or {@code SKILL.md} (with optional companion {@code table-columns.yaml})
     * into the product Tabular Review column specifications — zero AI calls, deterministic, instant.
     */
    public Map<String, Object> parseTabularPlaybook(String content, String fileName, List<CompanionFile> companions) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException(LangText.of("文件内容不能为空", "File content cannot be empty"));
        }
        String lowerName = fileName == null ? "" : fileName.trim().toLowerCase(Locale.ROOT);
        if (lowerName.endsWith(".yaml") || lowerName.endsWith(".yml") || looksLikeTableColumnsYaml(content)) {
            List<TabularColumnSpec> cols = parseTableColumnsYaml(content);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("name", stripExtension(fileName) != null ? stripExtension(fileName) : "Tabular Playbook");
            out.put("description", "");
            out.put("columns", cols);
            out.put("skippedScripts", List.of());
            out.put("warnings", List.of());
            return out;
        }
        ParsedSkillPackage parsed = parse(content, fileName, companions);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", parsed.id());
        out.put("name", parsed.name());
        out.put("description", parsed.description());
        out.put("author", parsed.author());
        out.put("license", parsed.license());
        out.put("provenance", parsed.provenance());
        out.put("columns", parsed.tabularColumns());
        out.put("skippedScripts", parsed.skippedScripts());
        out.put("warnings", parsed.warnings());
        return out;
    }

    /** Convert a parsed {@code SKILL.md} package to a runtime {@link SkillDefinition}. */
    public SkillDefinition toSkillDefinition(ParsedSkillPackage pkg) {
        SkillDefinition skill = new SkillDefinition();
        skill.setId(pkg.id());
        skill.setName(pkg.name());
        skill.setNameEn(pkg.nameEn());
        skill.setDescription(pkg.description());
        skill.setDescriptionEn(pkg.descriptionEn());
        skill.setTriggers(new ArrayList<>(pkg.triggers()));
        skill.setTriggersEn(new ArrayList<>(pkg.triggersEn()));
        skill.setPromptFile("prompt.md");
        skill.setPromptTemplate(pkg.composedPrompt());
        skill.setPromptTemplateEn(pkg.composedPromptEn());
        skill.setAllowedTools(new ArrayList<>(pkg.allowedTools()));
        // Security invariant: imported third-party SKILL.md never restricts or elevates tools.
        skill.setToolPolicy(SkillDefinition.ToolPolicy.PASSTHROUGH);
        skill.setOutput(pkg.output());
        skill.setOutputEn(pkg.outputEn());
        skill.setCategory(pkg.category());
        skill.setAuthor(pkg.author());
        skill.setAuthorUrl(pkg.authorUrl());
        skill.setVersion(pkg.version());
        skill.setLicense(pkg.license());
        skill.setCredits(new ArrayList<>(pkg.credits()));
        skill.setLanguages(new ArrayList<>(pkg.languages()));
        skill.setImportedFormat(IMPORTED_FORMAT_SKILL_MD);
        skill.setProvenance(pkg.provenance());
        skill.setTabularColumnCount(pkg.tabularColumns().size());
        skill.setCreatedAt(Instant.now().toString());
        return skill;
    }

    // ==================== Persistence (Import) ====================

    /**
     * Persist a parsed {@code SKILL.md} package into {@code {ai.skills.dir}/{id}/} and rescan {@link SkillRegistry}.
     * Never writes executable scripts; never overwrites built-in workflows or plugin skills.
     */
    public synchronized ImportResult importPackage(ParsedSkillPackage parsed, boolean overwrite) {
        String id = parsed.id();
        if (!VALID_SKILL_ID.matcher(id).matches()) {
            throw new IllegalArgumentException(LangText.of(
                    "Skill 标识不合规：" + id,
                    "Invalid skill id: " + id));
        }

        SkillDefinition existing = skillRegistry.getSkill(id).orElse(null);
        boolean overwritten = false;
        if (existing != null) {
            if (existing.isBuiltinWorkflow() || existing.getSourcePluginId() != null) {
                throw new IllegalArgumentException(LangText.of(
                        "标识「" + id + "」为系统内置或插件自带技能，不允许覆盖",
                        "Cannot overwrite built-in or plugin skill \"" + id + "\""));
            }
            if (!IMPORTED_FORMAT_SKILL_MD.equals(existing.getImportedFormat()) && !existing.isAuthoredLocally()) {
                throw new IllegalArgumentException(LangText.of(
                        "标识「" + id + "」已被已有技能占用，请修改 SKILL.md 的 name 后重试",
                        "The skill id \"" + id + "\" is already in use; rename it in SKILL.md frontmatter"));
            }
            if (!overwrite) {
                throw new IllegalArgumentException(LangText.of(
                        "已存在同标识导入技能「" + id + "」，请勾选覆盖后再导入",
                        "An imported skill with id \"" + id + "\" already exists; enable overwrite to replace it"));
            }
            overwritten = true;
        } else if (skillRegistry.isTakenOnDisk(id)) {
            // 目录在、但没有列出来（服务器上隐藏的，或 skill.yml 坏了的）：不能悄悄覆盖
            throw new IllegalArgumentException(LangText.of(
                    "标识「" + id + "」对应的目录已存在，请修改 SKILL.md 的 name 后重试",
                    "A folder for the skill id \"" + id + "\" already exists; rename it in SKILL.md frontmatter"));
        }

        Map<String, Object> yml = new LinkedHashMap<>();
        yml.put("id", id);
        yml.put("name", parsed.name());
        if (parsed.nameEn() != null && !parsed.nameEn().isBlank()) yml.put("name_en", parsed.nameEn());
        yml.put("description", parsed.description());
        if (parsed.descriptionEn() != null && !parsed.descriptionEn().isBlank()) yml.put("description_en", parsed.descriptionEn());
        yml.put("triggers", parsed.triggers());
        if (!parsed.triggersEn().isEmpty()) yml.put("triggers_en", parsed.triggersEn());
        yml.put("prompt", "prompt.md");
        yml.put("tool_policy", "passthrough");
        if (!parsed.allowedTools().isEmpty()) yml.put("allowed_tools", parsed.allowedTools());
        if (parsed.output() != null && !parsed.output().isBlank()) yml.put("output", parsed.output());
        if (parsed.outputEn() != null && !parsed.outputEn().isBlank()) yml.put("output_en", parsed.outputEn());
        if (parsed.category() != null && !parsed.category().isBlank()) yml.put("category", parsed.category());
        if (parsed.author() != null && !parsed.author().isBlank()) yml.put("author", parsed.author());
        if (parsed.authorUrl() != null && !parsed.authorUrl().isBlank()) yml.put("author_url", parsed.authorUrl());
        if (parsed.version() != null && !parsed.version().isBlank()) yml.put("version", parsed.version());
        if (parsed.license() != null && !parsed.license().isBlank()) yml.put("license", parsed.license());
        if (!parsed.credits().isEmpty()) yml.put("credits", parsed.credits());
        yml.put("languages", parsed.languages());
        yml.put("imported_format", IMPORTED_FORMAT_SKILL_MD);
        if (parsed.provenance() != null && !parsed.provenance().isBlank()) yml.put("provenance", parsed.provenance());
        if (!parsed.tabularColumns().isEmpty()) yml.put("tabular_column_count", parsed.tabularColumns().size());
        yml.put("created_at", Instant.now().toString());

        try {
            Path realRoot = resolveSafeRootDir(true);
            Path realSkillDir = resolveSafeSkillDir(realRoot, id, true);

            writeRegularFileSafely(realSkillDir, "skill.yml", dumpYaml(yml));
            writeRegularFileSafely(realSkillDir, "prompt.md", parsed.composedPrompt());
            writeRegularFileSafely(realSkillDir, "SKILL.md", parsed.rawSkillMarkdown());

            if (!parsed.tabularColumns().isEmpty()) {
                String tcYaml = notBlank(parsed.rawTableColumnsYaml())
                        ? parsed.rawTableColumnsYaml()
                        : renderTableColumnsYaml(parsed.tabularColumns());
                writeRegularFileSafely(realSkillDir, "table-columns.yaml", tcYaml);
            } else {
                deleteRegularFileIfPresentSafely(realSkillDir, "table-columns.yaml");
            }

            // Persist package-owned LICENSE/NOTICE companions and clean up stale ones on overwrite
            Map<String, String> noticeFiles = parsed.noticeFiles() == null ? Map.of() : parsed.noticeFiles();
            for (String noticeName : PACKAGE_NOTICE_FILES) {
                if (!noticeFiles.containsKey(noticeName)) {
                    deleteRegularFileIfPresentSafely(realSkillDir, noticeName);
                }
            }
            for (Map.Entry<String, String> ne : noticeFiles.entrySet()) {
                writeRegularFileSafely(realSkillDir, ne.getKey(), ne.getValue());
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalStateException(LangText.of("保存导入的 Skill 文件失败：", "Failed to save imported skill files: ")
                    + e.getMessage(), e);
        }

        skillRegistry.rescan();
        SkillDefinition registered = skillRegistry.getSkill(id).orElse(null);
        if (registered == null) {
            throw new IllegalStateException(LangText.of(
                    "Skill 已写入但未能加载，请检查 SKILL.md 格式",
                    "Skill was written but failed to load; please check SKILL.md syntax"));
        }
        log.info("Imported SKILL.md '{}' (version={}, references={}, tabularCols={}, skippedScripts={})",
                id, parsed.version(), parsed.referenceFiles().size(), parsed.tabularColumns().size(),
                parsed.skippedScripts().size());
        return new ImportResult(registered, parsed, overwritten);
    }

    // ==================== Export ====================

    /**
     * Export any registered the product skill into a portable, open-standard {@code SKILL.md} document.
     */
    public ExportResult exportSkillMarkdown(String skillId, String preferredLang) {
        if (skillId == null || skillId.isBlank()) {
            throw new IllegalArgumentException(LangText.of("请指定要导出的 Skill 标识", "Skill id is required"));
        }
        SkillDefinition skill = skillRegistry.getSkill(skillId.trim())
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("Skill 不存在：", "Skill not found: ") + skillId));

        boolean preferEn = preferredLang != null && preferredLang.toLowerCase(Locale.ROOT).startsWith("en");
        boolean isFirstPartyBuiltin = isPositiveFirstPartyBuiltin(skill);

        String displayName = preferEn && notBlank(skill.getNameEn()) ? skill.getNameEn() : firstNonBlank(skill.getName(), skill.getId());
        String description = preferEn && notBlank(skill.getDescriptionEn()) ? skill.getDescriptionEn()
                : firstNonBlank(skill.getDescription(), displayName);
        String body = preferEn && notBlank(skill.getPromptTemplateEn()) ? skill.getPromptTemplateEn() : skill.getPromptTemplate();
        String output = preferEn && notBlank(skill.getOutputEn()) ? skill.getOutputEn() : skill.getOutput();

        String tableColumnsYaml = null;
        Map<String, String> exportedNotices = new LinkedHashMap<>();
        try {
            Path realRoot = resolveSafeRootDir(false);
            if (realRoot != null && VALID_SKILL_ID.matcher(skill.getId()).matches()) {
                Path realSkillDir = resolveSafeSkillDir(realRoot, skill.getId(), false);
                if (realSkillDir != null) {
                    tableColumnsYaml = readBoundedRegularFile(realSkillDir, "table-columns.yaml", MAX_REFERENCE_BYTES);
                    int noticeBytes = 0;
                    for (String noticeName : PACKAGE_NOTICE_FILES) {
                        String text = readBoundedRegularFile(realSkillDir, noticeName, MAX_REFERENCE_BYTES);
                        if (text != null && !text.isBlank()) {
                            noticeBytes += text.getBytes(StandardCharsets.UTF_8).length;
                            if (noticeBytes > MAX_REFERENCE_BYTES) {
                                throw new IllegalArgumentException(LangText.of(
                                        "许可证/声明附带文件总大小超过导出上限",
                                        "Total LICENSE/NOTICE companion size exceeds export limit"));
                            }
                            exportedNotices.put(noticeName, text);
                        }
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalStateException(LangText.of("读取 Skill 附带文件失败：", "Failed to read skill companion files: ")
                    + e.getMessage(), e);
        }

        List<TabularColumnSpec> exportedColumns = notBlank(tableColumnsYaml)
                ? parseTableColumnsYaml(tableColumnsYaml)
                : List.of();

        Map<String, Object> frontmatter = new LinkedHashMap<>();
        frontmatter.put("name", skill.getId());
        frontmatter.put("description", description);
        String resolvedLicense = notBlank(skill.getLicense())
                ? skill.getLicense().trim()
                : (isFirstPartyBuiltin ? "AGPL-3.0-or-later" : null);
        if (notBlank(resolvedLicense)) {
            frontmatter.put("license", resolvedLicense);
        }
        frontmatter.put("compatibility", com.checkba.brand.BrandConfig.get().name() + " & Agent Skills SKILL.md v1");
        if (!exportedColumns.isEmpty()) {
            frontmatter.put("kind", "tabular");
        }

        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("version", firstNonBlank(skill.getVersion(), "1.0.0"));
        String resolvedAuthor = notBlank(skill.getAuthor())
                ? skill.getAuthor().trim()
                : (isFirstPartyBuiltin ? com.checkba.brand.BrandConfig.get().name() : null);
        if (notBlank(resolvedAuthor)) {
            metadata.put("author", resolvedAuthor);
        }
        metadata.put("language", skill.getLanguages() == null || skill.getLanguages().isEmpty()
                ? "zh-CN" : String.join(", ", skill.getLanguages()));
        metadata.put("aiworkdeck-display-name", firstNonBlank(skill.getName(), skill.getId()));
        if (notBlank(skill.getNameEn())) {
            metadata.put("aiworkdeck-display-name-en", skill.getNameEn());
        }
        if (notBlank(skill.getDescriptionEn())) {
            metadata.put("description_en", skill.getDescriptionEn());
        }
        if (notBlank(skill.getCategory())) {
            metadata.put("aiworkdeck-category", skill.getCategory());
        }
        if (skill.getTriggers() != null && !skill.getTriggers().isEmpty()) {
            metadata.put("aiworkdeck-triggers", String.join(", ", skill.getTriggers()));
        }
        if (skill.getTriggersEn() != null && !skill.getTriggersEn().isEmpty()) {
            metadata.put("aiworkdeck-triggers-en", String.join(", ", skill.getTriggersEn()));
        }
        if (notBlank(skill.getAuthorUrl())) {
            metadata.put("homepage", skill.getAuthorUrl());
        }
        String resolvedProvenance = notBlank(skill.getProvenance())
                ? skill.getProvenance().trim()
                : (isFirstPartyBuiltin ? "Exported from " + com.checkba.brand.BrandConfig.get().name() : null);
        if (notBlank(resolvedProvenance)) {
            metadata.put("provenance", resolvedProvenance);
        }
        frontmatter.put("metadata", metadata);

        if (skill.getCredits() != null && !skill.getCredits().isEmpty()) {
            List<String> cleanCredits = skill.getCredits().stream()
                    .filter(SkillMarkdownPackageService::notBlank)
                    .map(String::trim)
                    .distinct()
                    .toList();
            if (!cleanCredits.isEmpty()) {
                frontmatter.put("credits", cleanCredits);
            }
        }

        if (skill.getAllowedTools() != null && !skill.getAllowedTools().isEmpty()) {
            frontmatter.put("allowed-tools", String.join(" ", skill.getAllowedTools()));
        }

        if (!exportedColumns.isEmpty()) {
            frontmatter.put("tabular_columns", toFrontmatterTabularColumns(exportedColumns));
        }

        if (!exportedNotices.isEmpty()) {
            frontmatter.put("notices", exportedNotices);
        }

        StringBuilder md = new StringBuilder();
        md.append("---\n");
        md.append(dumpPlainYaml(frontmatter));
        md.append("---\n\n");
        if (body != null && !body.isBlank()) {
            md.append(body.trim()).append("\n");
        } else {
            md.append("# ").append(displayName).append("\n\n").append(description).append("\n");
        }
        if (notBlank(output) && (body == null || !body.contains(output.trim()))) {
            md.append("\n## ").append(preferEn ? "Output Conventions" : "输出约定").append("\n\n")
                    .append(output.trim()).append("\n");
        }

        return new ExportResult(skill.getId(), skill.getId() + "-SKILL.md", md.toString(), tableColumnsYaml);
    }

    // ==================== Tabular Columns Parsing ====================

    /** Parse {@code mike-skills} {@code table-columns.yaml} into the product Tabular Review columns. */
    public List<TabularColumnSpec> parseTableColumnsYaml(String yamlText) {
        if (yamlText == null || yamlText.isBlank()) {
            return List.of();
        }
        if (yamlText.getBytes(StandardCharsets.UTF_8).length > MAX_REFERENCE_BYTES) {
            throw new IllegalArgumentException(LangText.of(
                    "table-columns.yaml 超过大小上限",
                    "table-columns.yaml exceeds size limit"));
        }
        Object parsed;
        try {
            parsed = safeYaml().load(stripBomAndNormalizeNewlines(yamlText));
        } catch (Exception e) {
            throw new IllegalArgumentException(LangText.of(
                    "table-columns.yaml YAML 解析失败：",
                    "Failed to parse table-columns.yaml: ") + e.getMessage(), e);
        }
        if (parsed instanceof Map<?, ?> map) {
            return parseTableColumnsObject(map.get("columns"));
        }
        if (parsed instanceof List<?> list) {
            return parseTableColumnsObject(list);
        }
        throw new IllegalArgumentException(LangText.of(
                "table-columns.yaml 缺少 columns 列表",
                "table-columns.yaml must contain a columns list"));
    }

    private List<TabularColumnSpec> parseTableColumnsObject(Object rawCols) {
        if (!(rawCols instanceof List<?> list)) {
            return List.of();
        }
        List<TabularColumnSpec> out = new ArrayList<>();
        int idx = 0;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            if (out.size() >= MAX_TABULAR_COLUMNS) break;
            String title = firstNonBlank(asString(m.get("name")), asString(m.get("title")));
            String prompt = asString(m.get("prompt"));
            if (!notBlank(title) || !notBlank(prompt)) continue;

            String sourceFormat = firstNonBlank(asString(m.get("format")), asString(m.get("type")), "text")
                    .toLowerCase(Locale.ROOT);
            String awdType = mapTabularType(sourceFormat);
            List<String> tags = parseStringList(m.get("tags"));
            if (tags.isEmpty()) tags = parseStringList(m.get("choices"));
            String guidance = asString(m.get("guidance"));

            String cleanPrompt = prompt.trim();
            StringBuilder guidanceBuf = new StringBuilder(guidance == null ? "" : guidance.trim());
            if (cleanPrompt.length() > 500) {
                if (!guidanceBuf.isEmpty()) guidanceBuf.append("\n");
                guidanceBuf.append(cleanPrompt.substring(500).trim());
                cleanPrompt = cleanPrompt.substring(0, 500).trim();
            }
            if ("tag".equals(sourceFormat) && !tags.isEmpty()) {
                String tagHint = "Allowed tags: " + String.join(" | ", tags);
                if (!guidanceBuf.toString().contains(tagHint)) {
                    if (!guidanceBuf.isEmpty()) guidanceBuf.append("\n");
                    guidanceBuf.append(tagHint);
                }
            } else if ("bulleted_list".equals(sourceFormat)) {
                String bulletHint = "Format as a concise bulleted list.";
                if (!guidanceBuf.toString().contains(bulletHint)) {
                    if (!guidanceBuf.isEmpty()) guidanceBuf.append("\n");
                    guidanceBuf.append(bulletHint);
                }
            } else if ("percentage".equals(sourceFormat)) {
                String pctHint = "Extract exact percentage value.";
                if (!guidanceBuf.toString().contains(pctHint)) {
                    if (!guidanceBuf.isEmpty()) guidanceBuf.append("\n");
                    guidanceBuf.append(pctHint);
                }
            }

            String finalTitle = title.trim().length() > 200 ? title.trim().substring(0, 200) : title.trim();
            String finalGuidance = guidanceBuf.length() > 1000 ? guidanceBuf.substring(0, 1000) : guidanceBuf.toString();
            int colIndex = parseIntOr(m.get("index"), idx);
            out.add(new TabularColumnSpec(colIndex, finalTitle, cleanPrompt, awdType, sourceFormat, tags, finalGuidance));
            idx++;
        }
        out.sort(Comparator.comparingInt(TabularColumnSpec::index));
        return out;
    }

    static String mapTabularType(String format) {
        if (format == null) return "text";
        return switch (format.trim().toLowerCase(Locale.ROOT)) {
            case "yes_no", "yesno", "boolean", "bool" -> "yesno";
            case "date", "datetime" -> "date";
            case "monetary_amount", "currency", "amount", "percentage", "number", "numeric" -> "amount";
            case "quote", "citation", "excerpt" -> "quote";
            default -> "text";
        };
    }

    private static List<Map<String, Object>> toFrontmatterTabularColumns(List<TabularColumnSpec> cols) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (TabularColumnSpec col : cols) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", col.index());
            m.put("name", col.title());
            m.put("format", notBlank(col.sourceFormat()) ? col.sourceFormat() : "text");
            if (col.choices() != null && !col.choices().isEmpty()) {
                m.put("tags", new ArrayList<>(col.choices()));
            }
            m.put("prompt", col.prompt());
            String cleanGuidance = stripAutoFormatGuidance(col);
            if (notBlank(cleanGuidance)) {
                m.put("guidance", cleanGuidance);
            }
            out.add(m);
        }
        return out;
    }

    private static String stripAutoFormatGuidance(TabularColumnSpec col) {
        if (!notBlank(col.guidance())) return null;
        String fmt = col.sourceFormat() == null ? "" : col.sourceFormat().trim().toLowerCase(Locale.ROOT);
        String tagHint = ("tag".equals(fmt) && col.choices() != null && !col.choices().isEmpty())
                ? "Allowed tags: " + String.join(" | ", col.choices())
                : null;
        List<String> kept = new ArrayList<>();
        for (String line : col.guidance().split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (tagHint != null && trimmed.equals(tagHint)) continue;
            if ("bulleted_list".equals(fmt) && trimmed.equals("Format as a concise bulleted list.")) continue;
            if ("percentage".equals(fmt) && trimmed.equals("Extract exact percentage value.")) continue;
            kept.add(trimmed);
        }
        return kept.isEmpty() ? null : String.join("\n", kept);
    }

    private static String renderTableColumnsYaml(List<TabularColumnSpec> cols) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("columns", toFrontmatterTabularColumns(cols));
        return dumpPlainYaml(root);
    }

    // ==================== Safe Filesystem Containment ====================

    private Path resolveSafeRootDir(boolean createIfMissing) throws IOException {
        Path rawRoot = Path.of(properties.getDir()).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(rawRoot)) {
            throw new IllegalArgumentException(LangText.of(
                    "Skill 根目录不能是符号链接",
                    "Skill root directory cannot be a symbolic link"));
        }
        if (!Files.exists(rawRoot, LinkOption.NOFOLLOW_LINKS)) {
            if (!createIfMissing) {
                return null;
            }
            Files.createDirectories(rawRoot);
        }
        if (Files.isSymbolicLink(rawRoot) || !Files.isDirectory(rawRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(LangText.of(
                    "Skill 根目录不是安全的常规目录",
                    "Skill root directory is not a safe regular directory"));
        }
        return rawRoot.toRealPath();
    }

    private Path resolveSafeSkillDir(Path realRoot, String id, boolean createIfMissing) throws IOException {
        if (id == null || !VALID_SKILL_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Invalid skill directory id: " + id);
        }
        Path candidate = realRoot.resolve(id).normalize();
        if (!candidate.startsWith(realRoot) || !realRoot.equals(candidate.getParent())) {
            throw new IllegalArgumentException("Invalid skill directory for id: " + id);
        }
        if (Files.isSymbolicLink(candidate)) {
            throw new IllegalArgumentException(LangText.of(
                    "拒绝操作符号链接目录：" + id,
                    "Refusing to access symbolic link skill directory: " + id));
        }
        if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            if (!createIfMissing) {
                return null;
            }
            Files.createDirectory(candidate);
        } else if (!Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(LangText.of(
                    "Skill 路径不是目录：" + id,
                    "Skill path is not a directory: " + id));
        }
        Path realDir = candidate.toRealPath();
        if (!realDir.startsWith(realRoot) || !realRoot.equals(realDir.getParent())) {
            throw new IllegalArgumentException(LangText.of(
                    "Skill 目录越界：" + id,
                    "Skill directory escapes skills root: " + id));
        }
        return realDir;
    }

    private static Path resolveSingleSafeChild(Path realDir, String fileName) {
        if (fileName == null || fileName.isBlank()
                || fileName.contains("/") || fileName.contains("\\")
                || fileName.contains("..") || fileName.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid file name: " + fileName);
        }
        Path target = realDir.resolve(fileName).normalize();
        if (!target.startsWith(realDir) || !realDir.equals(target.getParent())) {
            throw new IllegalArgumentException("File escapes skill directory: " + fileName);
        }
        return target;
    }

    private static void writeRegularFileSafely(Path realSkillDir, String fileName, String content) throws IOException {
        Path target = resolveSingleSafeChild(realSkillDir, fileName);
        if (Files.isSymbolicLink(target)) {
            throw new IllegalArgumentException(LangText.of(
                    "拒绝写入符号链接文件：" + fileName,
                    "Refusing to write to symbolic link: " + fileName));
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(LangText.of(
                        "拒绝覆盖非常规文件：" + fileName,
                        "Refusing to overwrite non-regular file: " + fileName));
            }
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realSkillDir) || !realSkillDir.equals(realTarget.getParent())) {
                throw new IllegalArgumentException("Target file escapes skill directory: " + fileName);
            }
        }
        byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
        try (OutputStream out = Files.newOutputStream(
                target,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            out.write(bytes);
        }
        if (Files.isSymbolicLink(target) || !realSkillDir.equals(target.toRealPath().getParent())) {
            throw new IllegalArgumentException("Written file failed containment check: " + fileName);
        }
    }

    private static void deleteRegularFileIfPresentSafely(Path realSkillDir, String fileName) throws IOException {
        Path target = resolveSingleSafeChild(realSkillDir, fileName);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(target)) {
            throw new IllegalArgumentException(LangText.of(
                    "拒绝删除符号链接文件：" + fileName,
                    "Refusing to delete symbolic link: " + fileName));
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(LangText.of(
                    "拒绝删除非常规文件：" + fileName,
                    "Refusing to delete non-regular file: " + fileName));
        }
        Path realTarget = target.toRealPath();
        if (!realTarget.startsWith(realSkillDir) || !realSkillDir.equals(realTarget.getParent())) {
            throw new IllegalArgumentException("File to delete escapes skill directory: " + fileName);
        }
        Files.delete(target);
    }

    private static String readBoundedRegularFile(Path realSkillDir, String fileName, int maxBytes) throws IOException {
        Path target = resolveSingleSafeChild(realSkillDir, fileName);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (Files.isSymbolicLink(target)) {
            throw new IllegalArgumentException(LangText.of(
                    "拒绝读取符号链接文件：" + fileName,
                    "Refusing to read symbolic link: " + fileName));
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException(LangText.of(
                    "拒绝读取非常规文件：" + fileName,
                    "Refusing to read non-regular file: " + fileName));
        }
        Path realTarget = target.toRealPath();
        if (!realTarget.startsWith(realSkillDir) || !realSkillDir.equals(realTarget.getParent())) {
            throw new IllegalArgumentException("File escapes skill directory: " + fileName);
        }
        return readBoundedPath(target, fileName, maxBytes);
    }

    private static String readBoundedPath(Path path, String displayName, int maxBytes) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IllegalArgumentException(LangText.of(
                            "文件超过读取上限：" + displayName + "（上限 " + (maxBytes / 1024) + " KB）",
                            "File exceeds maximum read size: " + displayName + " (limit " + (maxBytes / 1024) + " KB)"));
                }
                baos.write(buf, 0, n);
            }
        }
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static boolean isPositiveFirstPartyBuiltin(SkillDefinition skill) {
        if (skill == null
                || IMPORTED_FORMAT_SKILL_MD.equals(skill.getImportedFormat())
                || skill.isAuthoredLocally()
                || skill.getSourcePluginId() != null) {
            return false;
        }
        return FIRST_PARTY_BUILTIN_SKILL_IDS.contains(skill.getId());
    }

    private static String canonicalNoticeFileName(String relPath) {
        if (relPath == null || relPath.contains("/")) return null;
        for (String allowed : PACKAGE_NOTICE_FILES) {
            if (allowed.equalsIgnoreCase(relPath)) {
                return allowed;
            }
        }
        return null;
    }

    // ==================== Security & Helpers ====================

    /** Reject traversal, absolute paths, drive letters, null bytes, and empty segments. */
    static String sanitizeRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException(LangText.of("文件路径不能为空", "File path cannot be empty"));
        }
        if (rawPath.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(LangText.of("文件路径包含非法空字符", "File path contains illegal null byte"));
        }
        String norm = rawPath.trim().replace('\\', '/');
        if (norm.startsWith("/") || DRIVE_PREFIX.matcher(norm).find()) {
            throw new IllegalArgumentException(LangText.of(
                    "拒绝绝对路径：" + rawPath,
                    "Absolute paths are not allowed: " + rawPath));
        }
        String[] segments = norm.split("/");
        List<String> clean = new ArrayList<>();
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                throw new IllegalArgumentException(LangText.of(
                        "拒绝包含路径穿越（..）的文件：" + rawPath,
                        "Path traversal (..) is not allowed: " + rawPath));
            }
            clean.add(seg);
        }
        if (clean.isEmpty()) {
            throw new IllegalArgumentException(LangText.of("无效文件路径：" + rawPath, "Invalid file path: " + rawPath));
        }
        return String.join("/", clean);
    }

    static boolean isExecutablePath(String relPath) {
        if (relPath == null || relPath.isBlank()) return false;
        String lower = relPath.toLowerCase(Locale.ROOT);
        String[] parts = lower.split("/");
        for (int i = 0; i < parts.length - 1; i++) {
            if (EXECUTABLE_DIRS.contains(parts[i])) {
                return true;
            }
        }
        String fileName = parts[parts.length - 1];
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) {
            String ext = fileName.substring(dot + 1);
            if (EXECUTABLE_EXTENSIONS.contains(ext)) {
                return true;
            }
        }
        return fileName.equals("makefile") || fileName.equals("dockerfile");
    }

    private record FrontmatterSplit(Map<String, Object> frontmatter, String body) {}

    private FrontmatterSplit splitFrontmatter(String markdown) {
        String[] lines = markdown.split("\n", -1);
        int start = 0;
        while (start < lines.length && lines[start].isBlank()) {
            start++;
        }
        if (start >= lines.length || !FRONTMATTER_DELIM.matcher(lines[start]).matches()) {
            return new FrontmatterSplit(Map.of(), markdown);
        }
        int end = -1;
        for (int i = start + 1; i < lines.length; i++) {
            if (FRONTMATTER_END.matcher(lines[i]).matches()) {
                end = i;
                break;
            }
        }
        if (end < 0) {
            throw new IllegalArgumentException(LangText.of(
                    "SKILL.md YAML Frontmatter 未正确闭合（缺少结束 ---）",
                    "SKILL.md YAML frontmatter is not closed (missing closing ---)"));
        }
        StringBuilder yamlBuf = new StringBuilder();
        for (int i = start + 1; i < end; i++) {
            yamlBuf.append(lines[i]).append('\n');
        }
        Map<String, Object> fm = Map.of();
        if (!yamlBuf.toString().isBlank()) {
            try {
                Object loaded = safeYaml().load(yamlBuf.toString());
                if (loaded != null && !(loaded instanceof Map)) {
                    throw new IllegalArgumentException(LangText.of(
                            "SKILL.md Frontmatter 必须是 YAML 键值对",
                            "SKILL.md frontmatter must be a YAML mapping"));
                }
                fm = asMap(loaded);
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException(LangText.of(
                        "SKILL.md YAML Frontmatter 解析失败：",
                        "Failed to parse SKILL.md YAML frontmatter: ") + e.getMessage(), e);
            }
        }
        StringBuilder bodyBuf = new StringBuilder();
        for (int i = end + 1; i < lines.length; i++) {
            bodyBuf.append(lines[i]);
            if (i + 1 < lines.length) bodyBuf.append('\n');
        }
        return new FrontmatterSplit(fm, bodyBuf.toString());
    }

    private static Yaml safeYaml() {
        LoaderOptions opts = new LoaderOptions();
        opts.setAllowDuplicateKeys(false);
        opts.setMaxAliasesForCollections(20);
        opts.setNestingDepthLimit(10);
        opts.setCodePointLimit(MAX_SKILL_MD_BYTES);
        return new Yaml(new SafeConstructor(opts));
    }

    private static String dumpYaml(Map<String, Object> map) {
        String header = "# " + LangText.branded("由 [[brand]] 从开放标准 SKILL.md 导入（纯文本指令，无脚本执行）",
                "Imported by [[brand]] from open-standard SKILL.md (declarative instructions only)") + "\n";
        return header + dumpPlainYaml(map);
    }

    private static String dumpPlainYaml(Map<String, Object> map) {
        DumperOptions opts = new DumperOptions();
        opts.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        opts.setAllowUnicode(true);
        opts.setWidth(Integer.MAX_VALUE);
        return new Yaml(opts).dump(map);
    }

    private static Map<String, byte[]> stripCommonRootDir(Map<String, byte[]> entries) {
        if (entries.isEmpty()) return entries;
        if (entries.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("SKILL.md"))) {
            return entries;
        }
        String firstPrefix = null;
        for (String key : entries.keySet()) {
            int slash = key.indexOf('/');
            if (slash <= 0) return entries;
            String prefix = key.substring(0, slash + 1);
            if (firstPrefix == null) firstPrefix = prefix;
            else if (!firstPrefix.equals(prefix)) return entries;
        }
        if (firstPrefix == null) return entries;
        Map<String, byte[]> stripped = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            String next = e.getKey().substring(firstPrefix.length());
            if (!next.isBlank()) stripped.put(next, e.getValue());
        }
        return stripped;
    }

    static String resolveSkillId(String rawName, String displayName, String fileNameHint) {
        for (String candidate : new String[]{rawName, displayName, stripExtension(fileNameHint)}) {
            if (candidate == null || candidate.isBlank()) continue;
            String slug = slugify(candidate);
            if (VALID_SKILL_ID.matcher(slug).matches()) {
                return slug;
            }
        }
        // Fallback for pure non-ASCII names: deterministic short slug
        String base = firstNonBlank(rawName, displayName, "imported-skill");
        String hex = Integer.toHexString(base.hashCode());
        return "skill-" + hex;
    }

    static String slugify(String raw) {
        String s = raw.toLowerCase(Locale.ROOT).trim();
        s = NON_SLUG.matcher(s).replaceAll("-");
        s = trimHyphens(s);
        if (s.length() > 50) {
            s = trimHyphens(s.substring(0, 50));
        }
        return s;
    }

    private static String trimHyphens(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && s.charAt(start) == '-') {
            start++;
        }
        while (end > start && s.charAt(end - 1) == '-') {
            end--;
        }
        return s.substring(start, end);
    }

    private static List<String> resolveLanguages(Object rawLanguages, Object metaLanguage) {
        List<String> out = new ArrayList<>();
        for (String raw : parseStringList(rawLanguages)) {
            addMappedLanguages(out, raw);
        }
        if (out.isEmpty() && metaLanguage != null) {
            addMappedLanguages(out, String.valueOf(metaLanguage));
        }
        if (out.isEmpty()) {
            // Imported SKILL.md without an explicit language tag works in both Chinese and English modes.
            out.add("zh-CN");
            out.add("en-US");
        }
        return out;
    }

    private static void addMappedLanguages(List<String> out, String raw) {
        if (raw == null || raw.isBlank()) return;
        for (String part : raw.split("[,;/|]+")) {
            String p = part.trim().toLowerCase(Locale.ROOT);
            if (p.isEmpty()) continue;
            if (p.contains("bilingual") || p.contains("双语") || p.equals("all") || p.equals("*")) {
                addUnique(out, "zh-CN");
                addUnique(out, "en-US");
            } else if (p.startsWith("zh") || p.contains("chinese") || p.contains("中文")) {
                addUnique(out, "zh-CN");
            } else if (p.startsWith("en") || p.contains("english") || p.contains("英文")) {
                addUnique(out, "en-US");
            } else {
                // Other languages (e.g. Finnish, German, French) run under the product's non-Chinese en-US lane.
                addUnique(out, "en-US");
            }
        }
    }

    private static List<String> deriveDefaultTriggers(String id, String displayName, List<String> tags) {
        Set<String> set = new LinkedHashSet<>();
        if (notBlank(displayName) && displayName.length() <= 40) {
            set.add(displayName.trim());
        }
        String spaced = id.replace('-', ' ');
        if (spaced.length() >= 3 && spaced.length() <= 40) {
            set.add(spaced);
        }
        if (id.length() <= 40) {
            set.add(id);
        }
        for (String tag : tags) {
            if (set.size() >= 10) break;
            if (tag.length() >= 2 && tag.length() <= 40) set.add(tag);
        }
        return new ArrayList<>(set);
    }

    private static List<String> parseAllowedTools(Object hyphenated, Object underscored) {
        Object raw = hyphenated != null ? hyphenated : underscored;
        if (raw == null) return List.of();
        List<String> candidates = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) candidates.add(String.valueOf(item).trim());
            }
        } else {
            for (String token : String.valueOf(raw).split("[\\s,]+")) {
                if (!token.isBlank()) candidates.add(token.trim());
            }
        }
        List<String> clean = new ArrayList<>();
        for (String c : candidates) {
            if (SAFE_TOOL_NAME.matcher(c).matches() && !clean.contains(c)) {
                clean.add(c);
            }
        }
        return clean;
    }

    private static String formatProvenance(Object rawProv, Map<String, Object> meta) {
        if (rawProv instanceof Map<?, ?> pm) {
            List<String> parts = new ArrayList<>();
            for (String key : List.of("source", "repository", "author", "license", "url")) {
                String v = asString(pm.get(key));
                if (notBlank(v)) parts.add(v);
            }
            return String.join(" · ", parts);
        }
        String s = asString(rawProv);
        if (notBlank(s)) return s;
        return asString(meta.get("provenance"));
    }

    private static String buildProvenanceSummary(String explicit, String author, String license, Map<String, Object> meta) {
        if (notBlank(explicit)) return explicit;
        List<String> parts = new ArrayList<>();
        parts.add("SKILL.md");
        if (notBlank(author)) parts.add(author);
        if (notBlank(license)) parts.add(license);
        String jurisdictions = asString(meta.get("jurisdictions"));
        if (notBlank(jurisdictions)) parts.add(jurisdictions);
        return String.join(" · ", parts);
    }

    private static boolean looksLikeTableColumnsYaml(String text) {
        String trimmed = stripBomAndNormalizeNewlines(text).trim();
        return !trimmed.startsWith("---") && (trimmed.contains("\ncolumns:") || trimmed.startsWith("columns:") || trimmed.contains("table-columns.schema"));
    }

    private static String extractFirstHeading(String markdown) {
        for (String line : markdown.split("\n")) {
            String t = line.trim();
            if (t.startsWith("# ")) {
                return t.substring(2).trim();
            }
        }
        return null;
    }

    private static String firstParagraph(String markdown) {
        for (String block : markdown.split("\n\\s*\n")) {
            String t = block.trim();
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("```") || t.startsWith("|")) continue;
            return t.replaceAll("\\s+", " ");
        }
        return null;
    }

    private static String stripExtension(String name) {
        if (name == null || name.isBlank()) return null;
        String base = name.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        int dot = base.lastIndexOf('.');
        String stripped = dot > 0 ? base.substring(0, dot) : base;
        if (stripped.equalsIgnoreCase("SKILL") || stripped.equalsIgnoreCase("table-columns")) return null;
        return stripped;
    }

    private static String sanitizeUrl(String url) {
        if (!notBlank(url)) return null;
        String t = url.trim();
        return SAFE_URL.matcher(t).matches() ? t : null;
    }

    private static String stripBomAndNormalizeNewlines(String s) {
        if (s == null) return "";
        String out = s.startsWith("\uFEFF") ? s.substring(1) : s;
        return out.replace("\r\n", "\n").replace("\r", "\n");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() != null) out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return Map.of();
    }

    private static List<String> parseStringList(Object raw) {
        if (raw == null) return List.of();
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty() && !out.contains(s)) out.add(s);
                }
            }
        } else {
            for (String part : String.valueOf(raw).split("[,，;；]+")) {
                String s = part.trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        }
        return out;
    }

    private static String asString(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static int parseIntOr(Object v, int fallback) {
        if (v instanceof Number n) return n.intValue();
        if (v == null) return fallback;
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (notBlank(v)) return v.trim();
        }
        return null;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static void addUnique(List<String> list, String v) {
        if (!list.contains(v)) list.add(v);
    }

    private static boolean isMostlyAscii(String s) {
        if (!notBlank(s)) return false;
        int ascii = 0, nonAscii = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) continue;
            if (c < 128) ascii++;
            else nonAscii++;
        }
        return ascii > 0 && ascii >= nonAscii * 3;
    }
}
