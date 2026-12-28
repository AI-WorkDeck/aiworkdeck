// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.context;

import com.checkba.util.LogSafe;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import com.checkba.config.AiContextProperties;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.ProjectFileService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 文件上下文加载器（接入层与组装层共用的"读文件"专职服务）。
 *
 * 职责：
 * - 单文件文本提取（含 OCR 路径与临时文件生命周期管理）
 * - 文件夹递归遍历与内容收集（带深度/数量/大小上限）
 *
 * 历史背景：这些逻辑原分散在 AiChatController（collectFolderContent/OCR 临时文件）
 * 和 ContextAssemblerService（buildFolderContext/collectFilesRecursive）两处，
 * Phase 2 收拢至此，使控制器只做 HTTP 出入口、ContextAssembler 只做消息组装。
 */
@Service
public class FileContextLoader {

    private static final Logger log = LoggerFactory.getLogger(FileContextLoader.class);

    /** 文件夹递归的深度保护（chat 场景，行为沿用原控制器实现） */
    private static final int CHAT_FOLDER_MAX_DEPTH = 20;
    /** 文件夹递归的深度保护（Agent 上下文组装场景，行为沿用原实现） */
    private static final int ASSEMBLER_FOLDER_MAX_DEPTH = 5;
    /** 「读不出正文」提示里最多点名几个文件（其余用省略号，防大文件夹刷屏） */
    private static final int UNREADABLE_NAMES_SHOWN = 10;

    private final ProjectFileService projectFileService;
    private final FileContentExtractorService fileContentExtractorService;
    private final AiContextProperties contextProperties;
    private final com.checkba.storage.ProjectStorageResolver storageResolver;
    /**
     * 正文抽取路由（Tika + PDFBox + 按需 OCR）与落库缓存，与 read_document / extract_file_text
     * 是同一个 bean（dev-board#800）。文件夹路径走它的<b>不含 OCR</b> 的入口 {@code extract}。
     */
    private final com.checkba.service.file.ProjectFileTextExtractor textExtractor;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    public void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    public FileContextLoader(ProjectFileService projectFileService,
                             FileContentExtractorService fileContentExtractorService,
                             AiContextProperties contextProperties,
                             com.checkba.storage.ProjectStorageResolver storageResolver,
                             com.checkba.service.file.ProjectFileTextExtractor textExtractor) {
        this.projectFileService = projectFileService;
        this.fileContentExtractorService = fileContentExtractorService;
        this.contextProperties = contextProperties;
        this.storageResolver = storageResolver;
        this.textExtractor = textExtractor;
    }

    /**
     * 文件夹上下文里单个文件的正文抽取。
     *
     * <p>纯文本类（java/js/md/txt/csv…）直读；<b>其余（docx/xlsx/pptx/doc/pdf/图片）走
     * {@link com.checkba.service.file.ProjectFileTextExtractor#extract}</b>——与 {@code read_document} /
     * {@code extract_file_text} 同一条路由、共用同一份落库缓存（dev-board#800）。
     * 带文字层的 PDF 因此与「直接拖进对话」得到逐字相同的正文。
     *
     * <p>此前这里只有 {@code FileContentExtractorService.extractText} 一条路，而它的
     * 白名单不含 Office 格式，恒返回空串，于是「文件夹里的 Word/PDF」在上下文里
     * 一个字都没有——单文件路径在 17ca80d7 已修（走 read_document），文件夹路径漏了。
     *
     * <p><b>图片与扫描件仍不在此处做 OCR</b>（拍板过：文件夹扫描是批量路径，逐张 OCR
     * 既慢又按页扣 Credits，用户拖一个照片文件夹进来不该默默花掉一笔钱）。
     * 但从此<b>要说清楚原因</b>：{@code extract} 抛出的那句「请先做一次文字识别」原样进
     * unreadable 名单，而不是像以前那样只给一个光秃秃的文件名。
     * 缓存里已经有 OCR 结果时（用户此前在工作台或用工具识别过）照常命中，不花钱也读得到。
     *
     * @return 正文；读不出来时返回空串，{@code reason} 里带上可转述的原因
     */
    private String extractForFolder(ProjectFile f, java.io.File physicalFile, StringBuilder reason) {
        if (fileContentExtractorService.isTextFile(f.getName())) {
            return fileContentExtractorService.extractText(physicalFile);
        }
        try {
            return textExtractor.extract(f);
        } catch (java.io.IOException e) {
            // extract 的 IOException message 就是写给用户看的原因（NEEDS_OCR / 超大 / 抽取失败）
            if (StringUtils.hasText(e.getMessage())) {
                reason.append(e.getMessage());
            }
            log.info("Folder context: no text from fileId={}: {}", f.getId(), LogSafe.why(e));
            return "";
        } catch (Exception e) {
            log.warn("Folder context: failed to extract text from fileId={}: {}", f.getId(), e.getMessage());
            return "";
        }
    }

    /**
     * 读取单个项目文件并提取文本（自动选择 OCR 或标准提取）。
     * 内部通过临时文件桥接存储层（本地/OSS）与提取器，并保证临时文件被清理。
     *
     * @return 提取的文本；文件为空返回提示文本；失败返回带原因的提示文本
     */
    public String extractFileText(ProjectFile fileEntity) {
        if (fileEntity == null) {
            return "[文件内容为空或无法读取]";
        }
        if (SensitiveRecoveryKit.isRecoveryFile(fileEntity.getName())
                || SensitiveRecoveryKit.isRecoveryFile(fileEntity.getFilePath())) return SensitiveRecoveryKit.aiReadNotice();
        if (!com.checkba.service.ProjectFileAccessService.canAiRead(fileEntity)) return aiRefusal(fileEntity);
        Path tempPath = null;
        try {
            byte[] fileBytes = projectFileService.getFileBytes(fileEntity.getId());
            if (fileBytes == null || fileBytes.length == 0) {
                log.warn("File content is empty or not found via service: fileId={}", fileEntity.getId());
                return "[文件内容为空或无法读取]";
            }
            String tempName = "ocr_ctx_" + fileEntity.getId() + "_" + System.currentTimeMillis();
            String ext = fileEntity.getFileType() != null ? "." + fileEntity.getFileType() : ".tmp";
            tempPath = Files.createTempFile(tempName, ext);
            Files.write(tempPath, fileBytes);
            java.io.File physicalFile = tempPath.toFile();

            if (fileContentExtractorService.isOcrSupported(fileEntity.getName())) {
                log.info("-> Using OCR extraction for: fileId={}", fileEntity.getId());
                return fileContentExtractorService.extractTextWithOcr(physicalFile, fileEntity.getName());
            } else {
                log.info("-> Using standard extraction for: fileId={}", fileEntity.getId());
                return fileContentExtractorService.extractText(physicalFile);
            }
        } catch (Exception e) {
            log.warn("Failed to read context file content in backend", e);
            return "[读取文件失败: " + e.getMessage() + "]";
        } finally {
            deleteQuietly(tempPath);
        }
    }

    /**
     * 收集文件夹下的文件内容（chat 接口场景：仅正文拼接，最多 N 个文件）。
     * 行为沿用原 AiChatController.collectFolderContent。
     */
    public String collectFolderContent(Long projectId, Long folderId) {
        StringBuilder sb = new StringBuilder();
        int[] counter = {0};
        collectChatFilesRecursive(projectId, folderId, sb, 0, counter);
        return sb.toString();
    }

    private void collectChatFilesRecursive(Long projectId, Long parentId, StringBuilder sb, int depth, int[] counter) {
        int maxFiles = contextProperties.getFiles().getMaxFilesPerContext();
        if (depth > CHAT_FOLDER_MAX_DEPTH) return;
        if (counter[0] >= maxFiles) return;

        List<ProjectFile> children = projectFileService.getFilesByParent(projectId, parentId);

        for (ProjectFile file : children) {
            if (!Boolean.TRUE.equals(file.getIsFolder()) && (SensitiveRecoveryKit.isRecoveryFile(file.getName())
                    || SensitiveRecoveryKit.isRecoveryFile(file.getFilePath()))) continue;
            if (counter[0] >= maxFiles) break;

            if (Boolean.TRUE.equals(file.getIsFolder())) {
                collectChatFilesRecursive(projectId, file.getId(), sb, depth + 1, counter);
            } else if (!com.checkba.service.ProjectFileAccessService.canAiRead(file)) {
                sb.append("\n--- File ID: ").append(file.getId()).append(" ---\n").append(aiRefusal(file)).append("\n");
            } else {
                Path tempP = null;
                try {
                    byte[] fileBytes = projectFileService.getFileBytes(file.getId());
                    if (fileBytes != null && fileBytes.length > 0) {
                        // 保留真实扩展名：extractText 依据扩展名判断是否文本文件，
                        // 用死的 ".tmp" 会让文件夹内所有 .txt/.md/.docx 正文被判为非文本而丢弃。
                        String nm = file.getName();
                        String ext = (nm != null && nm.contains(".")) ? nm.substring(nm.lastIndexOf('.')) : ".txt";
                        tempP = Files.createTempFile("folder_scan_" + file.getId(), ext);
                        Files.write(tempP, fileBytes);
                        String extracted = fileContentExtractorService.extractText(tempP.toFile());

                        if (StringUtils.hasText(extracted)) {
                            sb.append("\n--- File: ").append(file.getName()).append(" ---\n");
                            sb.append(extracted).append("\n");
                            counter[0]++;
                        }
                    }
                } catch (Exception e) {
                    log.warn("Failed to read folder file content: fileId={}", file.getId(), e);
                } finally {
                    deleteQuietly(tempP);
                }
            }
        }
    }

    /**
     * 构建文件夹上下文（Agent 组装场景：目录结构 + 前 N 个文件的内容）。
     * 行为沿用原 ContextAssemblerService.buildFolderContext。
     *
     * @param currentTotalCount 已消耗的文件配额（跨多个 context item 共享上限）
     */
    /**
     * 一个文件夹读出来的上下文，以及它<b>实际消耗掉的配额</b>。
     *
     * @param text            注入 system prompt 的那段文字
     * @param filesRead       真正读出正文的文件数——调用方必须把它加进 totalFileCount
     * @param unreadableCount 扫到了但一个字都抽不出来的文件数（供降级提示用）
     */
    public record FolderContext(String text, int filesRead, int unreadableCount) {
    }

    /**
     * 与 {@link #buildFolderContext} 同一段逻辑，但把<b>实际读了几份</b>一并交回调用方。
     *
     * <p><b>为什么非有不可</b>（dev-board#801，审查 verify.missed 第一条）：调用方
     * {@code ContextAssemblerService} 拿到的只是一个字符串，于是它从来没有递增过
     * {@code totalFileCount}（源码里留着一段自认的注释「Better: Pass proper AtomicInteger」），
     * 而本方法每次都按 {@code maxFilesPerContext - currentTotalCount} 重算余额——
     * 结果是<b>拖 3 个文件夹 = 每个都拿到满额 10 份，一次注入最多 30 份正文</b>。
     * 这不是「少读了」而是「多读了」，直接把上下文预算与 token 成本吹上去。
     */
    public FolderContext buildFolderContextCounted(String folderIdStr, String projectIdStr, int currentTotalCount) {
        int[] counters = new int[2];
        String text = buildFolderContextInternal(folderIdStr, projectIdStr, currentTotalCount, counters);
        return new FolderContext(text, counters[0], counters[1]);
    }

    /** Agent preparation keeps folders lazy; the file tool supplies bounded, resumable pages. */
    public String buildFolderReference(String folderId) {
        return "[Path base: all listing paths are relative to the attached folder (ID: " + folderId
                + "), NOT the project root. Resolve its full project-relative path using doc_list_project_files(foldersOnly=true) "
                + "before path-based moves.]\n"
                + "[Folder contents have not been listed or read. Call extract_file_text with fileId="
                + folderId + ", offset=0, maxChars=12000. Follow nextOffset to enumerate remaining children; "
                + "recurse into child folder IDs and read each required file separately. A listing is not document content.]\n";
    }

    /** 老签名保留：只要文本、不关心配额的调用方（三个既有测试）一行不用改。 */
    public String buildFolderContext(String folderIdStr, String projectIdStr, int currentTotalCount) {
        return buildFolderContextInternal(folderIdStr, projectIdStr, currentTotalCount, new int[2]);
    }

    private String buildFolderContextInternal(String folderIdStr, String projectIdStr,
                                              int currentTotalCount, int[] counters) {
        StringBuilder sb = new StringBuilder();
        try {
            Long folderId = Long.parseLong(folderIdStr);
            Long projectId = Long.parseLong(projectIdStr);

            // 跨项目只读文件夹引用：文件夹实际属于其他项目且当前用户有读权限时，
            // 以文件夹归属的项目为准列出其子项（写类工具仍被 ToolFileGuard 拦在当前项目内）。
            java.util.function.Predicate<ProjectFile> readable = f -> true;
            ProjectFile folder = projectFileService.getFile(folderId);
            if (folder != null && folder.getProjectId() != null && !folder.getProjectId().equals(projectId)) {
                Long userId = ProjectContextHolder.getUserId();
                if (fileAccess != null
                        && ProjectContextHolder.mayReadProject(folder.getProjectId())
                        && fileAccess.canRead(folder, userId)) {
                    projectId = folder.getProjectId();
                    readable = fileAccess.readFilterForProject(projectId, userId);
                }
            }

            List<FolderEntry> allFiles = new ArrayList<>();
            boolean depthLimited = listFilesRecursive(projectId, folderId, allFiles, "", 0, readable);

            // 1. Directory Structure
            sb.append("### Directory Content:\n");
            sb.append("[Path base: all listing paths and file headings below are relative to the attached folder (ID: ")
              .append(folderId).append("), NOT the project root. Before path-based moves, resolve the folder ID to its full project-relative path ")
              .append("using doc_list_project_files(foldersOnly=true); prepend that path to these entries. ")
              .append("Do not infer the full path from the folder name alone.]\n");
            for (FolderEntry entry : allFiles) {
                ProjectFile f = entry.file();
                String type = Boolean.TRUE.equals(f.getIsFolder()) ? "[DIR]" : "[FILE]";
                sb.append("- ").append(type).append(" ").append(entry.relativePath())
                  .append(" (ID: ").append(f.getId()).append(")\n");
            }
            sb.append("\n");
            if (depthLimited) {
                sb.append("[System Note: Directory listing is incomplete: recursion depth limit ")
                  .append(ASSEMBLER_FOLDER_MAX_DEPTH)
                  .append(" reached; deeper folders were not traversed. Inspect relevant subfolders separately.]\n");
            }
            long listedFiles = allFiles.stream().filter(e -> !Boolean.TRUE.equals(e.file().getIsFolder())).count();

            // 2. File Contents (Limit total)
            int reads = 0;
            int maxReads = contextProperties.getFiles().getMaxFilesPerContext() - currentTotalCount;
            if (maxReads <= 0) {
                appendFolderCoverage(sb, listedFiles, 0, 0);
                return sb.toString();
            }

            sb.append("### Folder Document Contents (First ").append(maxReads).append(" files):\n");

            long maxFileSize = contextProperties.getFiles().getMaxFileSizeBytes();
            int maxChars = contextProperties.getFiles().getFolderFileMaxChars();
            // 读不出正文的文件要在上下文里留痕：静默跳过时模型看到的是
            // 「Folder Document Contents」标题下空空如也，只能当这些文件不存在或去猜内容。
            List<String> unreadable = new ArrayList<>();
            for (FolderEntry entry : allFiles) {
                if (reads >= maxReads) break;
                ProjectFile f = entry.file();
                if (Boolean.TRUE.equals(f.getIsFolder())) continue;
                if (!com.checkba.service.ProjectFileAccessService.canAiRead(f)) {
                    unreadable.add(withReason("ID: " + f.getId(), aiRefusal(f)));
                    continue;
                }

                try {
                    // 旧实现 new File(相对filePath) 按 CWD 解析，几乎必然 exists()==false 静默跳过；
                    // 改走 resolver 才真正读到文件（localRoot 感知）
                    java.io.File physicalFile = storageResolver.resolve(f.getFilePath()).toFile();
                    if (physicalFile.exists() && physicalFile.length() < maxFileSize) {
                        StringBuilder reason = new StringBuilder();
                        String text = extractForFolder(f, physicalFile, reason);
                        if (text != null && !text.isBlank()) {
                            if (text.length() > maxChars) text = text.substring(0, maxChars) + "...[Truncated]";

                            sb.append("\n#### File: ").append(entry.relativePath()).append("\n");
                            sb.append("```\n").append(text).append("\n```\n");
                            reads++;
                        } else {
                            unreadable.add(withReason(entry.relativePath(), reason.toString()));
                        }
                    } else {
                        unreadable.add(withReason(entry.relativePath(), physicalFile.exists()
                                ? "超过单文件大小上限" : "文件不在磁盘上"));
                    }
                } catch (Exception e) {
                    unreadable.add(withReason(entry.relativePath(), e.getMessage()));
                }
            }
            if (!unreadable.isEmpty()) {
                int shown = Math.min(unreadable.size(), UNREADABLE_NAMES_SHOWN);
                sb.append("\n[System Note: ").append(unreadable.size())
                  .append(" file(s) in this folder yielded no text, with the reason after each name: ")
                  .append(String.join("; ", unreadable.subList(0, shown)));
                if (unreadable.size() > shown) sb.append("; ...");
                sb.append(". Scanned images and scanned PDFs are NOT OCR'd during a folder scan — "
                        + "call extract_file_text on the one you actually need and it will be recognised then.]\n");
            }
            counters[0] = reads;
            counters[1] = unreadable.size();
            appendFolderCoverage(sb, listedFiles, reads, unreadable.size());

        } catch (Exception e) {
            sb.append("\n[Error reading folder: ").append(e.getMessage()).append("]\n");
        }
        return sb.toString();
    }

    /**
     * 「读不出来」的条目要带上原因。
     *
     * <p>只给文件名的话，模型与用户只能猜：是扫描件没识别、是太大、还是压根没读到？
     * 猜错的方向都很糟——模型会去编内容，或者告诉用户「这个文件是空的」。
     */
    private static String withReason(String name, String reason) {
        return StringUtils.hasText(reason) ? name + "（" + reason.trim() + "）" : name;
    }

    private static void appendFolderCoverage(StringBuilder sb, long listedFiles, int reads, int unreadable) {
        sb.append("\n[System Note: Of ").append(listedFiles).append(" listed file(s), text preloaded from ")
          .append(reads).append("; yielded no text: ").append(unreadable)
          .append("; not attempted due to the file-count budget: ").append(listedFiles - reads - unreadable)
          .append(". Listed files are not necessarily read; preloaded text may be truncated.]").append('\n');
    }

    private String aiRefusal(ProjectFile file) {
        String refusal = fileAccess == null ? null : fileAccess.aiRefusal(file);
        return refusal == null ? com.checkba.service.ProjectFileAccessService.aiBlockedNotice() : refusal;
    }

    private record FolderEntry(ProjectFile file, String relativePath) {}

    private boolean listFilesRecursive(Long projectId, Long parentId, List<FolderEntry> collector,
                                       String parentPath, int depth,
                                       java.util.function.Predicate<ProjectFile> readable) {
        if (depth > ASSEMBLER_FOLDER_MAX_DEPTH) return true;
        boolean depthLimited = false;
        List<ProjectFile> children = projectFileService.getFilesByParent(projectId, parentId);
        for (ProjectFile child : children) {
            if (!readable.test(child)) continue;
            if (!Boolean.TRUE.equals(child.getIsFolder()) && (SensitiveRecoveryKit.isRecoveryFile(child.getName())
                    || SensitiveRecoveryKit.isRecoveryFile(child.getFilePath()))) continue;
            String relativePath = parentPath + com.checkba.service.ai.tools.ToolFileGuard.listedName(child);
            collector.add(new FolderEntry(child, relativePath));
            if (Boolean.TRUE.equals(child.getIsFolder())) {
                depthLimited |= listFilesRecursive(projectId, child.getId(), collector, relativePath + "/", depth + 1, readable);
            }
        }
        return depthLimited;
    }

    private void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (Exception ignore) {
            }
        }
    }
}
