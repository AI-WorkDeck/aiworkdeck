// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import com.checkba.service.LangText;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 团队知识库内置公开合同模板库（dev-board#2563）：
 * <ul>
 *   <li>全部模板文件及 {@code manifest.json} 打包在后端类路径 {@code vault-starter-templates/} 下，100% 离线可用，零外联请求；</li>
 *   <li>按发布方与法域分组（国际：Common Paper / Bonterms / General Legal；中国：公开示范文本），完整保留许可与出处；</li>
 *   <li>导入到本机 Vault 的 {@code Templates} / {@code 范本} 目录，写入前校验 SHA-256，幂等且绝不覆盖已有用户模板。</li>
 * </ul>
 */
@Service
public class VaultStarterTemplatesService {

    static final String RESOURCE_ROOT = "vault-starter-templates/";
    static final String MANIFEST_RESOURCE = RESOURCE_ROOT + "manifest.json";
    private static final int MAX_IMPORT_BATCH = 50;
    private static final int MAX_PREVIEW_CHARS = 16_000;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Publisher(String id, String name, String nameKey, String roleKey, String jurisdiction,
                            String language, String license, String licenseLabelKey, String licenseUrl,
                            String sourceUrl, String noticeKey) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TemplateItem(String id, String path, String filename, String title, String titleKey,
                               String summary, String summaryKey, String publisherId, String publisher,
                               String authority, String authorityKey, String jurisdiction, String language,
                               String category, String format, String version, String license,
                               String licenseLabelKey, String licenseUrl, String sourceUrl,
                               String upstreamCommit, long size, String sha256) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Manifest(int schemaVersion, String generatedAt, List<Publisher> publishers,
                           List<TemplateItem> templates) {}

    public record CatalogView(int schemaVersion, String generatedAt, List<Publisher> publishers,
                              List<TemplateItem> templates, Map<String, String> importedPaths) {}

    public record PreviewView(TemplateItem template, Publisher publisher, String content, boolean truncated) {}

    public record ImportItemResult(String id, String filename, String path, String absPath,
                                   String status, String error) {}

    public record ImportResponse(List<ImportItemResult> results, int imported, int skipped,
                                 int copied, int failed) {}

    private final VaultService vault;
    private final ObjectMapper mapper;
    private volatile LoadedCatalog cached;

    private record LoadedCatalog(Manifest manifest, Map<String, Publisher> publishersById,
                                 Map<String, TemplateItem> templatesById) {}

    public VaultStarterTemplatesService(VaultService vault, ObjectMapper mapper) {
        this.vault = vault;
        this.mapper = mapper;
    }

    /** 列出内置模板目录，并标注哪些文件名当前已在用户本机 Vault 中存在（便于刷新后仍显示已导入状态）。 */
    public CatalogView catalog() throws IOException {
        LoadedCatalog cat = loadCatalog();
        Map<String, String> existing = detectExistingImports(cat.manifest().templates());
        return new CatalogView(cat.manifest().schemaVersion(), cat.manifest().generatedAt(),
                cat.manifest().publishers(), cat.manifest().templates(), existing);
    }

    /** 只读预览单个模板内容（按 manifest id 查找，禁止传入任意路径；读取前复核 SHA-256）。 */
    public PreviewView preview(String templateId) throws IOException {
        LoadedCatalog cat = loadCatalog();
        TemplateItem item = requireTemplate(cat, templateId);
        Publisher pub = cat.publishersById().get(item.publisherId());
        byte[] bytes = readVerifiedBytes(item);
        String text;
        if ("docx".equalsIgnoreCase(item.format())) {
            text = VaultDocumentConverter.docxToMarkdown(bytes);
        } else {
            text = new String(bytes, StandardCharsets.UTF_8);
        }
        boolean truncated = text.length() > MAX_PREVIEW_CHARS;
        if (truncated) {
            text = text.substring(0, MAX_PREVIEW_CHARS).trim() + "\n\n…";
        }
        return new PreviewView(item, pub, text, truncated);
    }

    /**
     * 批量或单份导入内置模板到用户本机 Vault 的 Templates / 范本 目录。
     * <ul>
     *   <li>仅允许导入 manifest 中登记的模板 ID，禁止任意路径穿越；</li>
     *   <li>逐份校验 SHA-256 后写入；</li>
     *   <li>单份失败（例如文件夹被管理员锁定）不阻断其余条目，每项回传明确状态。</li>
     * </ul>
     */
    public ImportResponse importTemplates(List<String> templateIds, String targetFolder) throws IOException {
        if (templateIds == null || templateIds.isEmpty()) {
            throw new VaultService.VaultException("invalid_request",
                    LangText.of("请先选择要导入的模板", "Select at least one template to import"));
        }
        if (templateIds.size() > MAX_IMPORT_BATCH) {
            throw new VaultService.VaultException("invalid_request",
                    LangText.of("单次最多导入 50 份模板", "You can import up to 50 templates at once"));
        }
        LoadedCatalog cat = loadCatalog();
        String customDir = normalizeOptionalFolder(targetFolder);
        String defaultRoot = customDir == null ? resolveTemplatesRootFolder() : null;

        List<ImportItemResult> results = new ArrayList<>();
        int imported = 0;
        int skipped = 0;
        int copied = 0;
        int failed = 0;

        for (String rawId : templateIds) {
            String id = rawId == null ? "" : rawId.trim();
            TemplateItem item = cat.templatesById().get(id);
            if (item == null) {
                failed++;
                results.add(new ImportItemResult(id, "", null, null, "failed", "not_found"));
                continue;
            }
            try {
                byte[] bytes = readVerifiedBytes(item);
                String folder = customDir != null ? customDir : defaultFolderFor(defaultRoot, item);
                VaultService.ImportedFile f = vault.importFileIdempotent(folder, item.filename(), bytes, false);
                switch (f.status()) {
                    case "imported" -> imported++;
                    case "skipped" -> skipped++;
                    case "copied" -> copied++;
                    default -> imported++;
                }
                results.add(new ImportItemResult(item.id(), item.filename(), f.path(), f.absPath(), f.status(), null));
            } catch (VaultService.VaultException e) {
                failed++;
                results.add(new ImportItemResult(item.id(), item.filename(), null, null, "failed", e.code()));
            } catch (VaultPaths.InvalidPathException e) {
                failed++;
                results.add(new ImportItemResult(item.id(), item.filename(), null, null, "failed", "invalid_path"));
            } catch (Exception e) {
                failed++;
                results.add(new ImportItemResult(item.id(), item.filename(), null, null, "failed", "io_error"));
            }
        }
        return new ImportResponse(results, imported, skipped, copied, failed);
    }

    /** 校验所有已登记资源均存在于类路径且字节大小与 SHA-256 严格一致（供单元测试和启动诊断调用）。 */
    public List<String> verifyAllBundledAssets() throws IOException {
        LoadedCatalog cat = loadCatalog();
        List<String> problems = new ArrayList<>();
        if (cat.manifest().templates().isEmpty()) {
            problems.add("manifest has no templates");
            return problems;
        }
        for (TemplateItem item : cat.manifest().templates()) {
            if (item.path() == null || item.path().contains("..") || item.path().startsWith("/") || item.path().contains("\\")) {
                problems.add("unsafe path: " + item.id());
                continue;
            }
            ClassPathResource res = new ClassPathResource(RESOURCE_ROOT + item.path());
            if (!res.exists()) {
                problems.add("missing resource: " + item.path());
                continue;
            }
            byte[] bytes;
            try (InputStream in = res.getInputStream()) {
                bytes = in.readAllBytes();
            }
            if (bytes.length != item.size()) {
                problems.add("size mismatch for " + item.id() + ": expected " + item.size() + ", actual " + bytes.length);
            }
            String actualSha = sha256(bytes);
            if (!actualSha.equalsIgnoreCase(item.sha256())) {
                problems.add("sha256 mismatch for " + item.id() + ": expected " + item.sha256() + ", actual " + actualSha);
            }
        }
        return problems;
    }

    private LoadedCatalog loadCatalog() throws IOException {
        LoadedCatalog c = cached;
        if (c != null) return c;
        ClassPathResource res = new ClassPathResource(MANIFEST_RESOURCE);
        if (!res.exists()) {
            throw new IOException("Starter templates manifest not found on classpath: " + MANIFEST_RESOURCE);
        }
        Manifest m;
        try (InputStream in = res.getInputStream()) {
            m = mapper.readValue(in, Manifest.class);
        }
        List<Publisher> pubs = m.publishers() == null ? List.of() : List.copyOf(m.publishers());
        List<TemplateItem> items = m.templates() == null ? List.of() : List.copyOf(m.templates());
        Map<String, Publisher> pubMap = new LinkedHashMap<>();
        for (Publisher p : pubs) pubMap.put(p.id(), p);
        Map<String, TemplateItem> itemMap = new LinkedHashMap<>();
        for (TemplateItem t : items) itemMap.put(t.id(), t);
        Manifest immutable = new Manifest(m.schemaVersion(), m.generatedAt(), pubs, items);
        LoadedCatalog loaded = new LoadedCatalog(immutable, Map.copyOf(pubMap), Map.copyOf(itemMap));
        cached = loaded;
        return loaded;
    }

    private TemplateItem requireTemplate(LoadedCatalog cat, String templateId) {
        String id = templateId == null ? "" : templateId.trim();
        TemplateItem item = cat.templatesById().get(id);
        if (item == null) {
            throw new VaultService.VaultException("not_found",
                    LangText.of("找不到该内置模板", "Starter template not found"));
        }
        return item;
    }

    private byte[] readVerifiedBytes(TemplateItem item) throws IOException {
        String rel = item.path();
        if (rel == null || rel.isBlank() || rel.contains("..") || rel.startsWith("/") || rel.contains("\\")) {
            throw new VaultPaths.InvalidPathException("unsafe bundled template path");
        }
        ClassPathResource res = new ClassPathResource(RESOURCE_ROOT + rel);
        if (!res.exists()) {
            throw new VaultService.VaultException("not_found",
                    LangText.of("内置模板文件缺失", "Bundled template file is missing"));
        }
        byte[] bytes;
        try (InputStream in = res.getInputStream()) {
            bytes = in.readAllBytes();
        }
        String actualSha = sha256(bytes);
        if (item.sha256() == null || !item.sha256().equalsIgnoreCase(actualSha)) {
            throw new VaultService.VaultException("io_error",
                    LangText.of("内置模板校验失败", "Starter template checksum verification failed"));
        }
        return bytes;
    }

    private String resolveTemplatesRootFolder() throws IOException {
        String existing = vault.findExistingTopFolder("Templates", "范本", "模板");
        if (existing != null) return existing;
        return VaultReview.folderFor(VaultReview.TEMPLATE, LangText.isEnglish());
    }

    private String defaultFolderFor(String rootFolder, TemplateItem item) {
        String sub = switch (item.publisherId() == null ? "" : item.publisherId()) {
            case "common-paper" -> "Common Paper";
            case "bonterms" -> "Bonterms";
            case "general-legal" -> "General Legal";
            case "prc-samr" -> LangText.isEnglish() ? "SAMR Official Model Contracts" : "市场监管总局示范文本";
            default -> VaultPaths.folderName(item.publisher(), "Starter Templates");
        };
        return rootFolder + "/" + sub;
    }

    private String normalizeOptionalFolder(String raw) throws IOException {
        if (raw == null || raw.isBlank()) return null;
        String clean = VaultPaths.nfc(raw.trim()).replaceAll("^/+|/+$", "");
        if (clean.isEmpty()) return null;
        // 复用 VaultPaths 校验每一段，阻断 .. / 隐藏目录 / 非法字符
        VaultPaths.resolve(vault.root(), clean, false);
        return clean;
    }

    private Map<String, String> detectExistingImports(List<TemplateItem> templates) {
        Map<String, String> found = new LinkedHashMap<>();
        try {
            if (vault.rootIfPresent() == null) return found;
            List<VaultService.Entry> entries = vault.tree();
            Map<String, String> byLowerName = new LinkedHashMap<>();
            for (VaultService.Entry e : entries) {
                if (e.dir()) continue;
                String lower = e.name().toLowerCase(Locale.ROOT);
                byLowerName.putIfAbsent(lower, e.path());
            }
            for (TemplateItem t : templates) {
                String matched = byLowerName.get(t.filename().toLowerCase(Locale.ROOT));
                if (matched != null) found.put(t.id(), matched);
            }
        } catch (Exception ignored) {
            // 仅作状态回显，不阻断目录浏览
        }
        return found;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
