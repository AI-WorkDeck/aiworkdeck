// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.service.sensitive.SensitiveRecoveryKit;
import com.checkba.service.LangText;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileService;
import com.vladsch.flexmark.docx.converter.DocxRenderer;
import com.vladsch.flexmark.parser.Parser;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * File Tools for the Agent.
 * Includes:
 * 1. Search Files (Global or Scoped)
 * 2. Read Files
 * 3. Write Files (Text) - Registers to DB for the editor
 * 4. Write Docx (MD -> DOCX) - Registers to DB for the editor
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class FileTools implements AgentToolComponent {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(FileTools.class);

    private final ProjectFileService projectFileService;
    private final ProjectFileRepository projectFileRepository;
    private final com.checkba.service.ai.EditorBridgeService editorBridgeService;
    private final com.checkba.service.ai.context.FileContentExtractorService fileContentExtractorService;
    private final com.checkba.storage.ProjectStorageResolver storageResolver;
    private final com.checkba.service.DocumentTextService documentTextService;
    private final com.checkba.service.ai.AiDocxExportService aiDocxExportService;
    private final com.checkba.service.ai.StyleProfileResolver styleProfileResolver;
    /** extract_file_text 的抽取路由（OCR 判定、文字层、扫描件补 OCR），与参考材料读取共用（dev-board#718）。 */
    private final com.checkba.service.file.ProjectFileTextExtractor textExtractor;
    private static final Long AGENT_USER_ID = 10001L;

    /**
     * 跨项目只读（dev-board#1479）。字段注入 + required=false：既有测试手工 new 本类，
     * 不能进构造器；null 时 extract_file_text / search_across_projects 维持项目内围栏口径。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectService projectService;

    /** write_file(mode=overwrite) 的执行体（tool-system-v2 V4：text_write_file 并入）。字段注入同上，手工 new 的测试可不给。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TextFileEditTools textFileEditTools;

    public void setTextFileEditTools(TextFileEditTools textFileEditTools) {
        this.textFileEditTools = textFileEditTools;
    }

    public void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    public void setProjectService(com.checkba.service.ProjectService projectService) {
        this.projectService = projectService;
    }

    /**
     * 路径类工具的唯一围栏基准：当前会话所属项目的物理目录。
     *
     * 不能用服务端安装根（user.dir）：所有租户的 data/projects/{id} 与 skills/、plugins/
     * 扫描目录都并排在它下面——前者意味着跨租户读写他人卷宗，后者写进去的文本会在下次
     * 扫描后进入所有用户的 SYSTEM 提示词，是持久化的跨租户污染。
     * projectId 取自 ToolRegistry 强制注入的服务端上下文，LLM 伪造不了；
     * 没有项目上下文时一律拒绝（fail closed），口径与 ToolFileGuard 一致。
     */
    private Path currentProjectRoot() {
        Long projectId = com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong();
        if (projectId == null) {
            throw new SecurityException("Access denied: no project context for this request.");
        }
        return storageResolver.projectRoot(projectId).normalize();
    }

    /** 项目内按名称查找的便捷重载（非工具入口；ToolRegistry 只登记带 {@code @Tool} 的那个）。 */
    public String search_project_files(String fileNamePattern, String dirPath) {
        return search_project_files(fileNamePattern, dirPath, null);
    }

    @ToolMeta(displayName = "搜索项目文件", category = "file")
    @Tool("按文件名模式（glob）或名称片段查找项目文件，最多 50 条，返回项目相对路径。\n"
            + "已登记的条目带 (fileId=N)，可直接给 extract_file_text、rename_project_file、move_files、copy_files 用；dirPath 可限定子目录。\n"
            + "scope=all 跨你有权限的全部项目按名称片段查找（只读，返回 projectId、fileId；此时 dirPath 不用）。\n"
            + "何时不用：找哪个文件「提到」某句话用 search_project_content；要带 ID 的完整清单用 doc_list_project_files。")
    public String search_project_files(
            @P("文件名模式，如 '*起诉状*'、'合同*'、'*.pdf'；纯片段如 '证据' 也能匹配") String fileNamePattern,
            @P(value = "可选。相对项目根的子目录，默认项目根", required = false) String dirPath,
            @P(value = "project（缺省）/ all", required = false) String scope
    ) {
        log.info("Tool: search_project_files called pattern='{}', dir='{}', scope='{}'", LogSafe.chars(fileNamePattern), LogSafe.chars(dirPath), LogSafe.choice(scope));
        if (fileNamePattern == null || fileNamePattern.isBlank()) {
            return "Error: fileNamePattern is required.";
        }
        if ("all".equalsIgnoreCase(scope == null ? "" : scope.trim())) {
            return searchAcrossProjects(fileNamePattern.replace("*", "").replace("?", "").trim());
        }
        List<String> matches = new ArrayList<>();
        final java.util.function.Predicate<Path> trashed =
                trashedPathFilter(com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong());
        
        Path root = currentProjectRoot();
        Path startDir = root;
        if (StringUtils.hasText(dirPath)) {
            startDir = root.resolve(dirPath).normalize();
            if (!startDir.startsWith(root)) {
                return "Error: Access denied. Path escapes project directory.";
            }
            if (!Files.exists(startDir)) return "Error: Directory not found: " + dirPath;
        }

        final Path searchStart = startDir;
        final String glob = "glob:**" + (fileNamePattern.startsWith("*") ? "" : "/") + fileNamePattern;
        final PathMatcher matcher = FileSystems.getDefault().getPathMatcher(glob);

        try {
            Files.walkFileTree(startDir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String pathStr = file.toAbsolutePath().toString();
                    if (pathStr.contains("/.git/") || pathStr.contains("/target/") || pathStr.contains("/node_modules/")) {
                        return FileVisitResult.CONTINUE;
                    }

                    if (matcher.matches(file) || file.getFileName().toString().contains(fileNamePattern.replace("*", ""))) {
                         // Return relative path for readability
                         if (!trashed.test(file)) matches.add(root.relativize(file).toString());
                    }
                    if (matches.size() >= 50) return FileVisitResult.TERMINATE; 
                    return FileVisitResult.CONTINUE;
                }
                
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    String name = dir.getFileName().toString();
                    if (name.startsWith(".") || name.equals("target") || name.equals("node_modules")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    // dev-board#2084: 项目根下的 AI 助手文件夹不进检索；显式把 dirPath 指进去时照常搜。
                    if (!dir.equals(searchStart) && root.equals(dir.getParent())
                            && com.checkba.service.AiAssistantFiles.FOLDER_NAME.equals(name)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                // 单个条目读不了就跳过，不许掀翻整次搜索。SimpleFileVisitor 的默认实现是
                // **把异常重新抛出**，于是一个没权限的目录、一条断掉的符号链接、或者遍历途中
                // 被删掉的文件，就能让整次搜索抛 IOException——已经找到的匹配全部丢弃，
                // 模型只拿到一句 "Error searching files"，然后认定这些文件不存在。
                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.debug("search_project_files: 跳过读不了的条目 {}: {}", LogSafe.chars(file), LogSafe.chars(exc.toString()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    if (exc != null) {
                        log.debug("search_project_files: 目录 {} 未能完整遍历: {}", LogSafe.chars(dir), LogSafe.chars(exc.toString()));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            
            if (matches.isEmpty()) return "No files found matching '" + fileNamePattern + "' in " + (dirPath != null ? dirPath : "root");
            // 附上 DB fileId：让搜索结果可直接喂给 rename_project_file / copy_files
            var index = dbPathIndex(com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong());
            return matches.stream()
                    .map(m -> {
                        ProjectFile pf = index.get(m.replace('\\', '/'));
                        return pf != null ? m + " (fileId=" + pf.getId() + ")" : m;
                    })
                    .collect(java.util.stream.Collectors.joining("\n"));
            
        } catch (IOException e) {
            log.error("Error searching files", e);
            return "Error searching files: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "读取文件", category = "file")
    @Tool("Read a file's text BY PATH (absolute, or relative to the project root). "
            + "Use this only when you have a path and no database id — e.g. an entry list_files reported as "
            + "'unregistered', or a file you just wrote with write_file. "
            + "**When you have a fileId (from doc_list_project_files), use extract_file_text instead**: "
            + "same extraction and same truncation, but it also accepts a FOLDER id and lists its children. "
            + "Images and scanned PDFs are OCR'd in the cloud when the user's scan-recognition setting allows it; otherwise a Warning says why (relay it). "
            + "Max 10MB; very long text is truncated.")
    public String read_file(
            @P("文件路径：项目根目录下的相对路径（如 '卷宗/证据清单.txt'），或本项目目录内的绝对路径") String filePath) {
        log.info("Tool: read_file called for {}", LogSafe.chars(filePath));
        try {
            Path path = resolvePath(filePath);
            if (!Files.exists(path) || isTrashedPath(path)) return "Error: File does not exist.";
            if (Files.isDirectory(path)) return "Error: Path is a directory.";
            if (SensitiveRecoveryKit.isRecoveryFile(path.getFileName().toString())) return SensitiveRecoveryKit.aiReadNotice();
            if (Files.size(path) > 10 * 1024 * 1024) return "Error: File too large (>10MB).";
            
            // Use unified extractor：图片/PDF 走 OCR，纯文本直读，其余（docx/xlsx/pptx 等
            // Office 格式）走 Tika——第三条以前不存在，Office 文件恒返回空串，
            // 而空串会被 ToolExecutionResultMessage 的 ensureNotBlank 抛出来掀翻整轮
            File file = path.toFile();
            // 音频（dev-board#814）：Tika 对 mp3 抽回来的是 ID3 标签里的标题/艺术家/专辑，
            // 非空，于是会被当成「文件正文」原样喂给模型。按路径查不到转写稿，所以这里
            // 只说事实并指向查得到的那个入口（extract_file_text + fileId）。
            if (com.checkba.service.meeting.MeetingRecordingService.isTranscribableMediaName(file.getName())) {
                return "Warning: " + com.checkba.service.file.ProjectFileTextExtractor
                        .audioNoticeByPath(file.getName());
            }
            String content;
            if (fileContentExtractorService.isOcrSupported(file.getName())) {
                content = fileContentExtractorService.extractTextWithOcr(file);
            } else if (fileContentExtractorService.isTextFile(file.getName())) {
                content = fileContentExtractorService.extractText(file);
            } else {
                try (java.io.InputStream is = Files.newInputStream(path)) {
                    content = documentTextService.parse(is);
                }
            }
            if (!StringUtils.hasText(content)) {
                return "Warning: no text extracted from '" + file.getName() + "' — the file may be empty, "
                        + "or an image whose OCR recognised nothing; try extract_file_text with its database file ID.";
            }
            // 同 extract_file_text 的上限（单一来源见 ToolFileGuard）：超长单条工具结果
            // 会把整轮顶进上下文超限，而且落在 compactor 尾区剪不掉
            return ToolFileGuard.capToolText(file.getName(), content);
        } catch (Exception e) {
            return "Error reading file: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "列出文件", category = "file")
    @Tool("PHYSICAL DISK view of one directory under data/projects/{projectId}/: entries in on-disk layout, "
            + "one level at a time (pass subPath to descend). Registered entries DO carry their database id "
            + "— each line ends with (fileId=N) or (folderId=N), usable with doc_open_file, extract_file_text, "
            + "rename_project_file and create_folder; entries not yet in the database are "
            + "marked 'unregistered' (not in the file tree; readable by path with read_file). "
            + "Prefer doc_list_project_files for a whole-project inventory (it lists every file of every type "
            + "with its id in one call); use this one when the on-disk folder structure itself is what matters.")
    public String list_files(
            @P("Project ID - files will be listed from data/projects/{projectId}/") Long projectId,
            @P(value = "Optional: Subdirectory path within the project folder. Use '.' or empty for project root.", required = false) String subPath
    ) {
        log.info("Tool: list_files called for projectId={}, subPath={}", projectId, LogSafe.chars(subPath));
        try {
            // 限制在项目数据目录内（localRoot 感知）
            Path projectDataDir = storageResolver.projectRoot(projectId);
            if (!Files.exists(projectDataDir)) {
                return "Error: Project data directory not found: " + projectDataDir;
            }
            
            Path dir = projectDataDir;
            if (StringUtils.hasText(subPath) && !".".equals(subPath)) {
                dir = projectDataDir.resolve(subPath);
                // 安全检查：确保解析后的路径仍在项目目录内
                if (!dir.normalize().startsWith(projectDataDir.normalize())) {
                    return "Error: Access denied. Path escapes project directory.";
                }
            }
            
            if (!Files.exists(dir)) return "Error: Directory not found: " + subPath;
            if (!Files.isDirectory(dir)) return "Error: Path is not a directory: " + subPath;

            String displayPath = subPath == null || subPath.isEmpty() || ".".equals(subPath) ?
                    "project " + projectId + " root" : subPath;
            StringBuilder sb = new StringBuilder("Contents of " + displayPath + ":\n");

            // 物理条目 join DB 记录：所有文件类型（含 txt 等非文档）都直接拿到 fileId，
            // 供 rename_project_file 使用，不必再绕 doc/pdf 专用列表
            var index = dbPathIndex(projectId);
            final java.util.function.Predicate<Path> trashed = trashedPathFilter(projectId);
            String prefix = projectDataDir.relativize(dir.normalize()).toString().replace('\\', '/');

            // Stream and sort: Directories first, then files
            try (var stream = Files.list(dir)) {
                stream.filter(p -> !p.getFileName().toString().startsWith(".")) // ignore hidden, incl. .awd/
                        .filter(p -> !trashed.test(p)) // 回收站里的条目磁盘上还在，但对 Agent 不可见
                        .sorted((p1, p2) -> {
                    boolean d1 = Files.isDirectory(p1);
                    boolean d2 = Files.isDirectory(p2);
                    if (d1 && !d2) return -1;
                    if (!d1 && d2) return 1;
                    return p1.getFileName().compareTo(p2.getFileName());
                }).forEach(path -> {
                    String type = Files.isDirectory(path) ? "[DIR] " : "[FILE]";
                    String name = path.getFileName().toString();
                    ProjectFile pf = index.get(prefix.isEmpty() ? name : prefix + "/" + name);
                    String idNote = pf == null
                            ? " (unregistered: not in the file tree; read it by path with read_file)"
                            : (Files.isDirectory(path) ? " (folderId=" : " (fileId=") + pf.getId() + ")";
                    sb.append(type).append(" ").append(name).append(idNote).append("\n");
                });
            }

            sb.append("\nNote: fileId/folderId work with rename_project_file, copy_files and create_folder; move_files accepts paths directly.");
            return sb.toString();

        } catch (IOException e) {
            log.error("Failed to list files", e);
            return "Error listing files: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "提取文档全文", category = "file")
    @Tool("按数据库 fileId 读取项目文件的纯文本：Word/Excel/PowerPoint、PDF、纯文本、图片，以及已转写的音视频。\n"
            + "何时用：已有 fileId 要看内容；不知道哪个文件含某句话先 search_project_content；没有 fileId 的按路径用 read_file。\n"
            + "每次最多 "
            + ToolFileGuard.MAX_TOOL_TEXT_CHARS
            + " 字符：回执说「还有 N 字符未读」（nextStart=N）时用 offset=N 续读，不要从头重读。文件夹 ID 返回直接子项的分页清单（id、名称、类型），不含正文：offset 是子项序号，按 nextOffset 翻页，再逐个读需要的文件。\n"
            + "图片和扫描 PDF 按用户的扫描件识别设置走云端 OCR（未允许时回 Warning 说明）；失败或未识别时回执写明真实原因（如积分不足），原样转告用户，不要自行推测。\n"
            + "Word 待处理修订按接受后的文本显示并内联标记：15⟦原:7⟧ 表示 7 改为 15，⟦删:X⟧ 删除 X，⟦增:X⟧ 新增 X；标记不是正文，修订尚未接受。")
    public String extract_file_text(
            @P("项目文件 ID（来自 doc_list_project_files 或材料清单）；也可以是文件夹 ID，返回其子项清单") Long fileId,
            @P(value = "可选。起始位置（0 起）：长文件用 nextStart，文件夹用 nextOffset（子项序号）", required = false) Integer offset,
            @P(value = "可选。本次最多返回字符数，默认与上限均为 " + ToolFileGuard.MAX_TOOL_TEXT_CHARS + "；文件夹分页默认 12000，下限 1024", required = false) Integer maxChars
    ) {
        log.info("Tool: extract_file_text called for fileId={}, offset={}, maxChars={}", fileId, offset, maxChars);
        if (fileId == null) {
            return "Error: fileId is required.";
        }
        Optional<ProjectFile> fileOpt = projectFileRepository.findById(fileId);
        if (fileOpt.isEmpty()) {
            return ToolFileGuard.notFound(fileId);
        }
        ProjectFile pf = fileOpt.get();
        String denied = ToolFileGuard.rejectIfCannotRead(pf, fileAccess);
        if (denied != null) return denied;
        if ("folder".equalsIgnoreCase(pf.getFileType()) || Boolean.TRUE.equals(pf.getIsFolder())) {
            // 直接把文件夹内容答出来，而不是只说一句"这是个文件夹"。
            //
            // 原先返回的死错误让模型无路可走：用户在诉讼可视化里把一个卷宗文件夹当
            // 材料范围交进来，模型调到这里就卡住了，表现就是"给它文件夹它不认识"。
            // 指向别的工具也不成立——doc_list_project_files 只收 projectId、且只列
            // 「可编辑文档」，PDF 和图片全漏，答不了"这个文件夹里有什么"。
            // 模型问的是"这东西的内容"，回"这是文件夹，里面是这些"才是真答案，
            // 还省掉一轮往返。
            return describeFolder(pf, offset, maxChars);
        }
        // 读的结果由抽取本身给出（复审 16 R16-1）：不看回执文字——各语言的报错开头不一样
        com.checkba.service.ai.FileReadLedger.Outcome[] outcome = {com.checkba.service.ai.FileReadLedger.Outcome.FAILED};
        String out = extractFileOrExplain(pf, fileId, offset, maxChars, outcome);
        // 交办运行记下这份读到没有、读没读到文末（dev-board#2509：引擎据此写「依据文件」）；普通对话不记
        ToolContext ctx = ToolContextHolder.get();
        if (ctx != null && outcome[0] != null) com.checkba.service.ai.FileReadLedger.record(ctx.conversationId(), pf.getId(), outcome[0]);
        return out;
    }

    /** 这一次从 start 读、每次最多 limit 字，读没读到文末。 */
    static boolean reachesEnd(int total, Integer offset, Integer maxChars) {
        int start = offset == null || offset < 0 ? 0 : offset;
        int limit = maxChars == null || maxChars <= 0 ? ToolFileGuard.MAX_TOOL_TEXT_CHARS : Math.min(maxChars, ToolFileGuard.MAX_TOOL_TEXT_CHARS);
        return (long) start + limit >= total;
    }

    /** outcome[0]：读到全文 READ / 只读到一部分 PARTIAL / 没读到 FAILED（默认）；null = 这次不算一次读取（偏移已过文末）。 */
    private String extractFileOrExplain(ProjectFile pf, Long fileId, Integer offset, Integer maxChars,
                                        com.checkba.service.ai.FileReadLedger.Outcome[] outcome) {
        try {
            String name = pf.getName();
            boolean ocrSupported = textExtractor.isOcrSupported(name);
            // 图片没有文字层可抽，直接 OCR；PDF 先抽文字层，抽不出（扫描件）才 OCR——路由在抽取器里。
            // OCR 失败一律 Error: 开头并把底层原因原样带出（Credits 不足、OCR 未开放、上游报错），
            // 模型才能转述真实原因，而不是转头去调 run_python 自己跑 OCR（dev-board#396）。
            String text;
            try {
                text = textExtractor.extractText(pf);
            } catch (com.checkba.service.file.ProjectFileTextExtractor
                    .AudioNotTranscribedException e) {
                // 音频要先转写（dev-board#814）：已转写的抽取器直接给转写稿，
                // 没转写的这里回一句可行动的下一步，而不是一句指向 OCR 的误导。
                return "Warning: " + e.getMessage();
            } catch (com.checkba.service.file.ProjectFileTextExtractor.OcrConsentRequiredException e) {
                return "Warning: " + e.getMessage();
            } catch (com.checkba.service.file.ProjectFileTextExtractor.OcrFailedException e) {
                return "Error: " + e.getMessage();
            }
            if (!StringUtils.hasText(text)) {
                return ocrSupported
                        ? "Warning: cloud OCR ran on '" + name + "' but recognised no text — the image may be "
                                + "blank, or too blurred to read. Tell the user what you tried."
                        : "Warning: no text extracted from '" + name + "'. The file may be empty, or its format "
                                + "carries no extractable text (OCR only covers images and PDF).";
            }
            // 分页与截断同一条口径（ToolFileGuard.pageToolText）：从头读且一次读得完时原样返回，
            // 保留原有的「[文件 X]」抬头（模型据此知道正文属于哪个文件）
            String paged = ToolFileGuard.pageToolText(pf.getName(), pf.getId(), text, offset, maxChars);
            int start = offset == null || offset < 0 ? 0 : offset;
            if (start >= text.length()) outcome[0] = null;   // 已经读到过文末，这次什么都没读
            else outcome[0] = reachesEnd(text.length(), offset, maxChars)
                    ? com.checkba.service.ai.FileReadLedger.Outcome.READ : com.checkba.service.ai.FileReadLedger.Outcome.PARTIAL;
            return paged == text ? "[文件 " + pf.getName() + "]\n" + text : paged;
        } catch (Exception e) {
            log.warn("extract_file_text failed for fileId={}", fileId, e);
            // D32: a corrupt / non-Office / password-protected file must not hand the model a raw parser
            // exception ("TIKA-198: Illegal IOException from ...PackageParser") - it repeated that text to
            // the lawyer and kept trying other tools (16 rounds). Say plainly what happened and that retrying
            // with another tool will not help.
            String unreadable = unreadableFileMessage(e);
            return unreadable != null ? unreadable : "Error extracting text: " + e.getMessage();
        }
    }

    /** Parser failures that no other tool can get past; null for anything else (I/O, storage, permissions). */
    static String unreadableFileMessage(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.apache.tika.exception.EncryptedDocumentException
                    || (t.getMessage() != null && t.getMessage().contains("EncryptedDocument"))) {
                return AttachmentMessages.error("fileEncrypted");
            }
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof org.apache.tika.exception.TikaException || t instanceof java.util.zip.ZipException
                    || (t.getMessage() != null && t.getMessage().startsWith("TIKA-"))) {
                return AttachmentMessages.error("fileUnreadable");
            }
        }
        return null;
    }

    /** 从头读的便捷重载（非工具入口；ToolRegistry 只登记带 {@code @Tool} 的那个）。 */
    public String extract_file_text(Long fileId) {
        return extract_file_text(fileId, null, null);
    }

    private String searchAcrossProjects(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return "Error: keyword is required.";
        }
        Long userId = com.checkba.service.ai.context.ProjectContextHolder.getUserId();
        if (userId == null) {
            return "Error: no user context for cross-project search.";
        }
        if (projectService == null || projectFileRepository == null || fileAccess == null) {
            return "Error: cross-project search service unavailable.";
        }
        String kwLower = keyword.toLowerCase();
        StringBuilder sb = new StringBuilder();
        int found = 0;
        for (com.checkba.model.entity.Project p : projectService.getUserProjects(userId)) {
            if (found >= 50) break;
            if (!com.checkba.service.ai.context.ProjectContextHolder.mayReadProject(p.getId())) continue;
            java.util.Set<Long> aiAssistant =
                    com.checkba.service.AiAssistantFiles.subtreeIds(p.getId(), projectFileRepository);
            var readable = fileAccess.readFilterForProject(p.getId(), userId);
            for (ProjectFile f : projectFileRepository
                    .findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(p.getId())) {
                if (found >= 50) break;
                if (Boolean.TRUE.equals(f.getIsFolder()) || aiAssistant.contains(f.getId()) || !readable.test(f)) continue;
                if (f.getName() == null || !f.getName().toLowerCase().contains(kwLower)) continue;
                String relativePath = f.getFilePath() != null ? f.getFilePath() : f.getName();
                sb.append("- [项目: ").append(p.getName()).append(" (projectId=").append(p.getId())
                        .append(")] ").append(relativePath)
                        .append(" (fileId=").append(f.getId())
                        .append(", type=").append(f.getFileType()).append(")\n");
                found++;
            }
        }
        if (found == 0) {
            return "No files matching '" + keyword + "' found across your projects.";
        }
        return sb.toString();
    }

    /**
     * 文件夹的「内容」= 它下面有什么。列直接子项，子文件夹标出来，让模型能自己往下走。
     *
     * <p>只列一层：卷宗嵌套通常不深，而递归展开一个大文件夹会把上下文吃光。
     * 子文件夹带着 id 返回，模型想深入就再调一次。
     */
    private String describeFolder(ProjectFile folder, Integer offset, Integer maxChars) {
        if (Boolean.TRUE.equals(folder.getIsDeleted())) {
            return "Error: " + AttachmentMessages.text("folderDeleted");
        }
        if (Thread.currentThread().isInterrupted()) return folderReadInterrupted();
        // 别的项目的文件夹：子项逐个按同一套规则过滤（能读文件夹不等于能读里面每一份）
        java.util.function.Predicate<ProjectFile> readable =
                folder.getProjectId().equals(com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong())
                        ? child -> true
                        : fileAccess.readFilterForProject(folder.getProjectId(),
                                com.checkba.service.ai.context.ProjectContextHolder.getUserId());
        List<ProjectFile> children = projectFileRepository
                .findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(
                        folder.getProjectId(), folder.getId()).stream()
                .filter(readable)
                .filter(child -> folder.getProjectId().equals(child.getProjectId()))
                .filter(child -> !Boolean.TRUE.equals(child.getIsDeleted()))
                .filter(child -> !SensitiveRecoveryKit.isRecoveryFile(child.getName())
                        && !SensitiveRecoveryKit.isRecoveryFile(child.getFilePath()))
                // sortOrder is not unique. The ID tie-breaker makes subsequent offset pages stable.
                .sorted(java.util.Comparator.comparing(ProjectFile::getSortOrder,
                                java.util.Comparator.nullsFirst(Integer::compareTo))
                        .thenComparing(ProjectFile::getId))
                .toList();
        int start = offset == null ? 0 : Math.max(0, offset);
        int budget = maxChars == null || maxChars <= 0 ? 12_000
                : Math.max(1024, Math.min(maxChars, ToolFileGuard.MAX_TOOL_TEXT_CHARS));
        if (children.isEmpty() && start == 0) {
            return "[" + AttachmentMessages.text("folder") + " " + folderLabel(folder.getName(), 160)
                    + " (id=" + folder.getId() + ")] "
                    + AttachmentMessages.text("folderEmpty");
        }
        if (start >= children.size()) {
            return "Error: " + AttachmentMessages.text("folderOffsetInvalid");
        }
        StringBuilder sb = new StringBuilder("[" + AttachmentMessages.text("folder") + " ")
                .append(folderLabel(folder.getName(), 160)).append(" (id=").append(folder.getId())
                .append(")] total=").append(children.size()).append(", offset=").append(start).append('\n')
                .append(AttachmentMessages.text("folderInstructions"));
        int next = start;
        // Reserve enough space for the continuation call, even with 19-digit database IDs.
        int entriesEnd = budget - 240;
        while (next < children.size() && next - start < 200) {
            if (Thread.currentThread().isInterrupted()) return folderReadInterrupted();
            ProjectFile child = children.get(next);
            boolean isDir = "folder".equalsIgnoreCase(child.getFileType()) || Boolean.TRUE.equals(child.getIsFolder());
            String line = "- " + (isDir ? "[" + AttachmentMessages.text("folder") + "] " : "")
                    + "id=" + child.getId() + ", " + AttachmentMessages.text("folderName")
                    + folderLabel(child.getName(), 160)
                    + (isDir || child.getFileType() == null ? "" : ", "
                    + AttachmentMessages.text("folderType") + folderLabel(child.getFileType(), 32)) + "\n";
            if (sb.length() + line.length() > entriesEnd && next > start) break;
            sb.append(line);
            next++;
        }
        sb.append("[returned=").append(next - start).append(", total=").append(children.size());
        if (next < children.size()) {
            sb.append(", nextOffset=").append(next).append("]\n")
                    .append(AttachmentMessages.text("folderContinue"))
                    .append("extract_file_text(fileId=").append(folder.getId())
                    .append(", offset=").append(next).append(", maxChars=").append(budget).append(")\n");
        } else {
            sb.append("] ").append(AttachmentMessages.text("folderEnd"));
        }
        return sb.toString();
    }

    private static String folderReadInterrupted() {
        return "Error: " + AttachmentMessages.text("folderCancelled");
    }

    /** Keep a single display line bounded; the full file remains addressable by its ID. */
    private static String folderLabel(String value, int maxChars) {
        String label = value == null ? "" : value.replace('\n', ' ').replace('\r', ' ');
        if (label.length() <= maxChars) return label;
        int end = maxChars - 1;
        if (Character.isHighSurrogate(label.charAt(end - 1))) end--;
        return label.substring(0, end) + "…";
    }

    @ToolMeta(displayName = "写入文件", category = "file", fileEffect = "ADDED", fileArg = "fileName", refreshFiles = true)
    @Tool("在项目里写入或覆盖一个纯文本/代码文件，并登记进文件树，用户可在编辑器中打开。\n"
            + "适用 txt / md / csv / json 等，返回 db_id。mode=create（缺省）新建，需 fileName（只写文件名，不带路径）；同一文件夹里的同名文件会被覆盖。"
            + "不传 parentFolderId 则沿用本轮开始时打开文档所在的文件夹（没有则项目根），传 0 放项目根，"
            + "或传 doc_list_project_files(foldersOnly=true) / create_folder 得到的文件夹 ID（与 write_docx 的 parentFolderId 同义）。\n"
            + "mode=overwrite 整篇覆盖项目里已有的纯文本/代码文件（需 fileId 与完整新内容；写入即生效并进入版本记录）。\n"
            + "Word 文档用 write_docx，不要用本工具。")
    public String write_file(
            @P(value = "新建时的文件名，不带文件夹路径（如 'notes.txt'）；mode=overwrite 时不用", required = false) String fileName,
            @P("文件完整内容") String content,
            @P("项目 ID（落库登记必需）") Long projectId,
            @P(value = "目标文件夹 ID（可选；不传沿用初始活跃文档所在文件夹，0 表示根目录）。文件夹 ID 来自 "
                    + "doc_list_project_files(foldersOnly=true) 或 create_folder。", required = false) Long parentFolderId,
            @P(value = "create=新建（缺省） / overwrite=整篇覆盖已有文本文件", required = false) String mode,
            @P(value = "要覆盖的项目文件 ID，仅 mode=overwrite 用", required = false) Long fileId
    ) {
        log.info("Tool: write_file called for {} (folder={}, mode={}, fileId={})", LogSafe.chars(fileName), parentFolderId, LogSafe.choice(mode), fileId);
        if (mode != null && "overwrite".equalsIgnoreCase(mode.trim())) {
            if (fileId == null) {
                return "Error: mode=overwrite 需要 fileId（要覆盖的项目文件 ID，来自 doc_list_project_files）。";
            }
            if (textFileEditTools == null) {
                return "Error: text overwrite service unavailable.";
            }
            return textFileEditTools.overwriteText(fileId, content);
        }
        if (mode != null && !mode.isBlank() && !"create".equalsIgnoreCase(mode.trim())) {
            return "Error: mode 须为 create 或 overwrite。";
        }
        if (fileName == null || fileName.isBlank()) {
            return "Error: fileName is required.";
        }
        String officeTarget = officeTargetRefusal(fileName);
        if (officeTarget != null) return officeTarget;
        // 名字里带目录：以前是写到磁盘上、不登记，再请模型去调 scan_files 补登记——而 scan_files
        // 只扫项目根目录，那一步根本补不上（dev-board#1065，审计 T-07）。现在子文件夹一律走
        // parentFolderId，名字里的路径直接拒绝，不留一份文件树里看不见的孤儿文件。
        if (fileName.contains("/") || fileName.contains("\\")) {
            return "Error: fileName must be a bare file name, not a path. To write into a subfolder pass "
                    + "parentFolderId (folder IDs come from doc_list_project_files(foldersOnly=true), or create_folder for a new one).";
        }
        if (parentFolderId != null) {
            return writeFileIntoFolder(fileName, content, projectId, parentFolderId);
        }
        try {
             Path path = resolvePath(fileName);
             if (!Files.exists(path.getParent())) {
                 Files.createDirectories(path.getParent());
             }

             Files.writeString(path, content == null ? "" : content,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

             // 落库。此前这里只有一段「Register in DB so Agent "owns" it」的注释，
             // 底下一行代码都没有——而工具描述与参数说明都白纸黑字写着会注册。
             // 后果：文件躺在项目目录里但没有 project_file 行，文件树看不见、编辑器打不开、
             // 后续工具也拿不到 fileId，模型却已经向用户报告「文件已创建」。
             // 注册方式与 write_docx 完全一致（createOrUpdateFile 幂等：同名已存在就更新）。
             if (projectId == null) {
                 return "File written to " + path.toAbsolutePath()
                         + " but NOT registered in the project (no projectId): it will not appear in the file tree.";
             }
             try {
                 ProjectFile pf = projectFileService.createOrUpdateFile(
                         projectId, null, fileName, getFileType(fileName), Files.size(path),
                         "projects/" + projectId + "/" + fileName, null, AGENT_USER_ID);
                 editorBridgeService.sendRefreshFilesAction();
                 return GeneratedFileLocation.createdResult(pf, null);
             } catch (Exception e) {
                 log.warn("write_file DB register failed for {}", LogSafe.chars(fileName), e);
                 // 补救路径不再指 scan_files（它已不下发，dev-board#1065）：同名再写一次，
                 // createOrUpdateFile 幂等，会把这一行补登记上
                 return "File written to " + path.toAbsolutePath()
                         + " but DB registration failed (it will not appear in the file tree): "
                         + e.getMessage() + " - call write_file again with the same name to retry the registration.";
             }
        } catch (Exception e) {
            return "Error writing file: " + e.getMessage();
        }
    }

    /** 新建文本文件的便捷重载（非工具入口）。 */
    public String write_file(String fileName, String content, Long projectId, Long parentFolderId) {
        return write_file(fileName, content, projectId, parentFolderId, null, null);
    }

    /**
     * write_file 的子文件夹分支（dev-board#1065，审计 T-07）：与 write_docx 的 parentFolderId 同口径——
     * 文件夹必须属于当前项目；行由 {@link ProjectFileService#createOrUpdateFile} 建（物理路径服务端
     * 按文件夹生成、同名即更新），字节由 {@link ProjectFileService#overwriteTextContent} 落盘
     *（回写大小、发版本信号）。
     */
    private String writeFileIntoFolder(String fileName, String content, Long projectId, Long parentFolderId) {
        if (projectId == null) {
            return "Error: no project context; cannot write into folder " + parentFolderId + ".";
        }
        ProjectFile folder = projectFileService.findFile(parentFolderId).orElse(null);
        if (folder == null || ToolFileGuard.rejectIfOutsideProject(folder) != null) {
            return "Error: target folder " + parentFolderId
                    + " does not exist (folder IDs come from doc_list_project_files(foldersOnly=true)).";
        }
        if (!Boolean.TRUE.equals(folder.getIsFolder()) && !"folder".equalsIgnoreCase(folder.getFileType())) {
            return "Error: parentFolderId " + parentFolderId + " is a file ('" + folder.getName()
                    + "'), not a folder (folder IDs come from doc_list_project_files(foldersOnly=true)).";
        }
        String text = content == null ? "" : content;
        try {
            ProjectFile pf = projectFileService.createOrUpdateFile(projectId, parentFolderId, fileName.trim(),
                    getFileType(fileName), (long) text.getBytes(StandardCharsets.UTF_8).length,
                    null, null, AGENT_USER_ID);
            ProjectFile written = projectFileService.overwriteTextContent(projectId, pf.getId(), text, AGENT_USER_ID);
            editorBridgeService.sendRefreshFilesAction();
            return GeneratedFileLocation.createdResult(written != null ? written : pf, null);
        } catch (Exception e) {
            log.warn("write_file into folder {} failed for {}", parentFolderId, LogSafe.chars(fileName), e);
            return "Error writing file into folder " + parentFolderId + ": " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "生成Word文档", category = "file", fileEffect = "ADDED", fileArg = "fileName", refreshFiles = true)
    @Tool("用 Markdown 新建一个 .docx 文件（只用于新文件）。\n"
            + "何时用：一次性落盘写好的文书，或 Office 加载项 / 纯聊天会话；桌面编辑器里要让用户看着逐步写出长稿用 doc_start_stream。\n"
            + "长文分段写：第一次只写开头几节，之后同名再调并带 append=true 逐段续写，别把整篇塞进一次参数。\n"
            + "何时不用：修改已有文档——用 doc_open_file 打开后编辑，不要另建「修订版」副本。")
    public String write_docx(
            @P("新文件名，如 '报告.docx'") String fileName,
            @P("Markdown 内容") String markdownContent,
            @P("项目ID") Long projectId,
            @P(value = "目标文件夹 ID（可选；省略沿用本轮打开文档所在目录，传 0 放根目录）", required = false) Long parentFolderId,
            @P(value = "样式画像 JSON（可选；不填取项目 _模板/画像.json，没有则用律所标准格式）", required = false) String styleProfileJson,
            @P(value = "true = 接在本轮已用 write_docx 写过的同名文件末尾续写", required = false) Boolean append
    ) {
        // 同一轮对同一目标再写一次（dev-board#1017 的登记簿）：不新建第二份——带文件夹的路径走
        // ConflictPolicy.RENAME，每试一次多一份「 (n)」同名文档。但也不能原样返回第一份装成功
        //（tasks-10 t04：第二次写的是补全后的表格，文件没变，模型却告诉用户「已覆盖更新」）：
        // 内容不同就重写本轮那一份，相同就明说未改动。
        String runKey = (fileName == null || fileName.isBlank()) ? null
                : com.checkba.service.ai.EditorBridgeService.newDocxKey(parentFolderId, fileName);
        if (runKey != null) {
            var earlier = editorBridgeService.generatedEntry(runKey);
            if (earlier != null) {
                ProjectFile existing = projectFileService.findFile(earlier.fileId()).orElse(null);
                if (existing != null && !Boolean.TRUE.equals(existing.getIsDeleted())) {
                    return rewriteGeneratedDocx(runKey, earlier, existing, markdownContent, projectId,
                            styleProfileJson, Boolean.TRUE.equals(append));
                }
                editorBridgeService.forgetGenerated(runKey);
            }
        }
        if (Boolean.TRUE.equals(append)) {
            return LangText.of(
                    "Error: append=true 只能续写本轮已用 write_docx 写过的同名文件，本轮还没有「" + fileName
                            + "」，这次没有写入。请先不带 append 调用 write_docx 写第一段新建它，再带 append=true 续写后面的部分。",
                    "Error: append=true only continues a file this run already wrote with write_docx, and there is no \""
                            + fileName + "\" yet, so nothing was written. Call write_docx without append to create it "
                            + "with the first part, then continue with append=true.");
        }
        String out = writeDocxDispatch(fileName, markdownContent, projectId, parentFolderId, styleProfileJson);
        Long createdId = successDbId(out);
        if (runKey != null && createdId != null) {
            editorBridgeService.noteGeneratedDocx(runKey, createdId,
                    markdownContent == null ? "" : markdownContent, styleProfileJson);
        }
        return out;
    }

    /**
     * 本轮已生成过同一目标时的第二次 write_docx：按整篇 Markdown 重渲染并覆盖本轮那一份（append 时接在末尾），
     * 内容没变就带 {@code 未改动：} 前缀如实回报。绝不在没写的时候回成功。
     */
    private String rewriteGeneratedDocx(String runKey, com.checkba.service.ai.EditorBridgeService.Generated earlier,
                                        ProjectFile existing, String markdownContent, Long projectId,
                                        String styleProfileJson, boolean append) {
        String name = existing.getName();
        Long id = existing.getId();
        if (earlier.markdown() == null) {
            // doc_start_stream 建的那份开在编辑器里：拿 Markdown 整篇重写会和编辑器里的内容互相覆盖
            return LangText.of(
                    "Error: 本轮已用流式写入新建了『" + name + "』（文件 ID: " + id + "），它开在编辑器里，"
                            + "write_docx 不会覆盖它，这次没有写入。要改内容请对这份文档用 doc_* 编辑工具。",
                    "Error: \"" + name + "\" (file ID: " + id + ") was created by streaming in this run and is open "
                            + "in the editor; write_docx will not overwrite it, so nothing was written. "
                            + "Edit it with the doc_* tools.");
        }
        String chunk = markdownContent == null ? "" : markdownContent;
        String previous = earlier.markdown();
        boolean unchanged = append
                ? chunk.isBlank() || previous.endsWith(chunk)
                : chunk.equals(previous);
        if (unchanged) {
            return com.checkba.service.ai.ToolRegistry.ToolResult.UNCHANGED_PREFIX + LangText.of(
                    (append ? "这一段已经在『" + name + "』末尾了" : "『" + name + "』的内容与本轮上一次写入相同")
                            + "（文件 ID: " + id + "），文件没有改动。",
                    (append ? "This part is already at the end of \"" + name + "\""
                            : "\"" + name + "\" already has exactly this content from earlier in this run")
                            + " (file ID: " + id + "); the file was not changed.");
        }
        String next = append ? previous + "\n\n" + chunk : chunk;
        String profileJson = styleProfileJson != null ? styleProfileJson : earlier.styleProfileJson();
        ProjectFile written;
        try {
            written = aiDocxExportService.overwriteMarkdownDocx(projectId, id, AGENT_USER_ID, next,
                    resolveProfile(projectId, profileJson));
        } catch (Exception e) {
            log.warn("write_docx rewrite of run-generated file {} failed", id, e);
            return LangText.of(
                    "Error: 重写本轮生成的『" + name + "』（文件 ID: " + id + "）失败，文件保持上一次的内容：" + e.getMessage(),
                    "Error: rewriting \"" + name + "\" (file ID: " + id + ") from this run failed; the file keeps its "
                            + "previous content: " + e.getMessage());
        }
        editorBridgeService.noteGeneratedDocx(runKey, id, next, profileJson);
        editorBridgeService.sendRefreshFilesAction();
        return GeneratedFileLocation.createdResult(written != null ? written : existing, append
                ? LangText.of("已把这一段追加到本轮生成的『" + name + "』末尾（文件 ID: " + id + "，现共 "
                        + next.length() + " 字），没有另建副本。",
                "Appended this part to the end of \"" + name + "\" from this run (file ID: " + id + ", now "
                        + next.length() + " characters); no copy was created.")
                : LangText.of("已用新内容覆盖本轮早先生成的『" + name + "』（文件 ID: " + id
                        + "），没有另建副本；改动已进入版本记录。",
                "Overwrote \"" + name + "\" generated earlier in this run (file ID: " + id
                        + ") with the new content; no copy was created, and the change is in the version history."));
    }

    /** Parse the structured success receipt; names are never an identity. */
    static Long successDbId(String out) {
        return GeneratedFileLocation.createdId(out);
    }

    /** 新建文档名里带这些词 = 模型想另建「修订版」副本，一律拒绝（generate_documents_batch 预检同口径）。 */
    static final String REVISION_LIKE_NAME = ".*(revise|revision|update|modify|change|修改|修订|更新|变动).*";

    /** 纯文本类目标名（dev-board#2108）：用户要 .md，write_docx 却补成「X.md.docx」。 */
    private static final java.util.regex.Pattern PLAIN_TEXT_TARGET = java.util.regex.Pattern.compile(
            "(?i)\\.(md|markdown|txt|csv|json|html?|xml|ya?ml)$");

    private static final java.util.regex.Pattern OFFICE_TARGET = java.util.regex.Pattern.compile(
            "(?i)\\.(?:(docx?|docm|dotx?|wps|odt)|(xlsx?|xlsm|xltx?|et|ods)|(pptx?|pptm|ppsx?|potx?|dps|odp)|(pdf))$");

    /** 纯文本写入工具的目标是 Word / Excel / PPT / PDF 时拒绝并指出该用的工具（纯文本写不成这些格式）；否则 null。 */
    static String officeTargetRefusal(String fileName) {
        var type = OFFICE_TARGET.matcher(fileName == null ? "" : fileName.strip());
        if (!type.find()) return null;
        String name = fileName.strip();
        String zh = "Error: 这个工具只写纯文本，“" + name + "”不是纯文本格式，这次没有写入，已有的文件没有改动。";
        String en = "Error: this tool only writes plain text, and \"" + name
                + "\" is not a plain-text format. Nothing was written and existing files were not changed. ";
        if (type.group(1) != null) return LangText.of(
                zh + "新建 Word 文档用 write_docx；改已有的先用 doc_open_file 打开，再用 doc_* 工具。",
                en + "Create a Word document with write_docx; to change an existing one, open it with doc_open_file and use the doc_* tools.");
        if (type.group(2) != null) return LangText.of(
                zh + "新建表格用 sheet_create_file；改已有的先用 doc_open_file 打开，再用 sheet_* 工具。",
                en + "Create a spreadsheet with sheet_create_file; to change an existing one, open it with doc_open_file and use the sheet_* tools.");
        if (type.group(3) != null) return LangText.of(
                zh + "新建演示文稿用 slide_create_file；改已有的先用 doc_open_file 打开，再用 slide_* 工具。",
                en + "Create a presentation with slide_create_file; to change an existing one, open it with doc_open_file and use the slide_* tools.");
        return LangText.of(
                zh + "PDF 用 pdf_* 工具；要生成 PDF，先写成 Word 再用 doc_export_pdf 导出。",
                en + "Use the pdf_* tools for a PDF; to produce one, write a Word document and export it with doc_export_pdf.");
    }

    /** 目标名是纯文本扩展名时拒绝并指向 write_file（同名、同内容）；否则 null。 */
    static String plainTextTargetRefusal(String fileName) {
        if (fileName == null || !PLAIN_TEXT_TARGET.matcher(fileName.strip()).find()) return null;
        String name = fileName.strip();
        return LangText.of(
                "Error: write_docx 只生成 Word 文档（.docx），「" + name + "」不是 Word 文件名，这次没有写入。"
                        + "要的是这个格式的文件就改用 write_file(fileName=\"" + name + "\", content=同样的内容)；"
                        + "要的是 Word 文档就把文件名改成 .docx 再调 write_docx。",
                "Error: write_docx only creates Word documents (.docx), and \"" + name + "\" is not a Word file name, "
                        + "so nothing was written. For a file in that format, call write_file(fileName=\"" + name
                        + "\", content=the same content); for a Word document, use a .docx name with write_docx.");
    }

    /** 与 write_docx 同一条建文件路径（文件夹 / 根目录、文件名闸、路径围栏、登记）；generate_documents_batch 也走它。 */
    String writeDocxDispatch(String fileName, String markdownContent, Long projectId,
                                     Long parentFolderId, String styleProfileJson) {
        String plainTarget = plainTextTargetRefusal(fileName);
        if (plainTarget != null) return plainTarget;
        if (parentFolderId != null) {
            // 指定目标文件夹时走 AiDocxExportService（正确的路径构建 + StorageService 落盘 + RAG 刷新）
            log.info("Tool: write_docx (folder={}) called for {}", parentFolderId, LogSafe.chars(fileName));
            if (fileName == null || fileName.isBlank()) return "Error: fileName is required.";
            if (!fileName.endsWith(".docx")) fileName += ".docx";
            if (fileName.matches(REVISION_LIKE_NAME)) {
                return "Error: Creation of files with 'revise/update/modify' in the name is FORBIDDEN. Use doc_open_file to edit the original instead.";
            }
            // 画像解析放在文件名校验之后：被拒的调用不该白读项目画像/系统配置
            com.checkba.util.style.StyleProfile profile = resolveProfile(projectId, styleProfileJson);
            try {
                ProjectFile pf = aiDocxExportService.exportMarkdownToDocx(
                        projectId, parentFolderId, AGENT_USER_ID, fileName, markdownContent, profile);
                editorBridgeService.sendRefreshFilesAction();
                return GeneratedFileLocation.createdResult(pf, null);
            } catch (Exception e) {
                log.error("write_docx to folder failed", e);
                return "Error creating DOCX in folder " + parentFolderId + ": " + e.getMessage();
            }
        }
        return writeDocxAtRoot(fileName, markdownContent, projectId, styleProfileJson);
    }

    private com.checkba.util.style.StyleProfile resolveProfile(Long projectId, String styleProfileJson) {
        return styleProfileResolver == null
                ? com.checkba.util.style.StyleProfiles.houseDefault()
                : styleProfileResolver.resolve(projectId, styleProfileJson);
    }

    private String writeDocxAtRoot(String fileName, String markdownContent, Long projectId, String styleProfileJson) {
        log.info("Tool: write_docx called for {}", LogSafe.chars(fileName));
        if (fileName == null || fileName.isBlank()) {
            return "Error: fileName is required.";
        }
        if (!fileName.endsWith(".docx")) fileName += ".docx";

        // Block suspicious filenames that suggest revision
        if (fileName.matches(REVISION_LIKE_NAME)) {
            return "Error: Creation of files with 'revise/update/modify' in the name is FORBIDDEN. You MUST use 'doc_open_file' to open the original file and use editing tools (doc_find_replace, doc_modify_paragraph, etc.) to apply changes. DO NOT create a new file.";
        }
        com.checkba.util.style.StyleProfile profile = resolveProfile(projectId, styleProfileJson);

        try {
            Path projectDataDir = storageResolver.projectRoot(projectId).normalize();
            if (!Files.exists(projectDataDir)) Files.createDirectories(projectDataDir);
            Path targetPath = projectDataDir.resolve(fileName).normalize();
            // fileName 由 LLM 自由填写，"../42/协议.docx" 会把伪造文书落进别的租户目录
            if (!targetPath.startsWith(projectDataDir)) {
                return "Error: Access denied. Path escapes project directory.";
            }

            if (Files.exists(targetPath)) {
                return "Error: File '" + fileName + "' already exists. Please use 'doc_open_file' and editing tools to modify the existing document instead of overwriting it.";
            }
            
            com.vladsch.flexmark.util.data.MutableDataSet options =
                    com.checkba.service.ai.AiDocxExportService.markdownOptions();
            Parser parser = Parser.builder(options).build();
            // XML 1.0 不允许的控制字符原样进 document.xml 会让整份 docx 打不开（dev-board#1018）
            com.vladsch.flexmark.util.ast.Document document = parser.parse(
                    com.checkba.service.ai.AiDocxExportService.markPageBreaks(
                            com.checkba.service.ai.AiDocxExportService.stripXmlInvalidChars(
                                    markdownContent == null ? "" : markdownContent)));
            com.checkba.service.ai.DocxImagePolicy.apply(document);

            // Flexmark docx-converter usage pattern:
            File file = targetPath.toFile();
            DocxRenderer renderer = DocxRenderer.builder(options).build();

            // Create Package -> Add missing styles -> Render -> Save
            org.docx4j.openpackaging.packages.WordprocessingMLPackage wordDoc = org.docx4j.openpackaging.packages.WordprocessingMLPackage.createPackage();
            com.checkba.util.DocxStyleHelper.addMissingStyles(wordDoc);
            renderer.render(document, wordDoc);
            // 样式画像：显式 styleProfileJson / 项目画像 / 系统默认 / house-default（律所标准格式）
            com.checkba.util.DocxStyleHelper.applyProfile(wordDoc, profile);
            com.checkba.service.ai.AiDocxExportService.applyPageBreaks(wordDoc);
            wordDoc.save(file);
            
            // Register with AGENT_USER_ID
            String wpsId = "gen_" + System.currentTimeMillis();
            String storageRelativePath = "projects/" + projectId + "/" + fileName;
            
            try {
                ProjectFile pf = projectFileService.createOrUpdateFile(
                        projectId, null, fileName, "docx", file.length(), 
                        storageRelativePath, wpsId, AGENT_USER_ID
                );
                
                // 通知前端刷新文件列表
                editorBridgeService.sendRefreshFilesAction();
                
                return GeneratedFileLocation.createdResult(pf, null);
            } catch (Exception e) {
                return "File created at " + targetPath + " but DB register failed (Ownership lost): " + e.getMessage();
            }

        } catch (Exception e) {
            log.error("Failed to write docx", e);
            return "Error creating DOCX: " + e.getMessage();
        }
    }

    /** 一次 move_files 最多移动多少份（与 office_replace_batch 的 MAX_BATCH_EDITS 同值同口径） */
    private static final int MAX_BATCH_MOVES = 50;

    /**
     * 批量清单的解析器。刻意用类级静态实例而不是构造注入：FileTools 已有 8 个协作者、
     * 被多处直接 new，为一处 readValue 再加一个构造参数会把改动扩散到一堆无关文件。
     * ObjectMapper 的读路径是线程安全的。
     */
    private static final com.fasterxml.jackson.databind.ObjectMapper BATCH_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** 一条已通过前置校验的移动。 */
    private record PlannedMove(String src, String dest) {}

    /** 一次成功移动的结果：DB 记录 + 移动后的项目内相对路径。 */
    private record MoveOutcome(ProjectFile file, String path) {}

    @ToolMeta(displayName = "移动文件", category = "file", refreshFiles = true, access = ToolMeta.Access.WRITE)
    @Tool("移动项目文件/文件夹（一次调用，可批量）；单个文件按路径移动或改名也用它，传一项数组即可。\n"
            + "何时用：整理文件夹、归档、把多个文件分类必须一次调完，不要逐个调 move_files / create_folder（会耗尽本轮步数）。\n"
            + "只有一个参数 movesJson（JSON 数组字符串，每项 sourcePath+destPath，路径相对项目根），多个目标文件夹也在同一个数组里，"
            + "例：[{\"sourcePath\":\"起诉状.docx\",\"destPath\":\"01 诉讼文书/起诉状.docx\"},{\"sourcePath\":\"证据1.docx\",\"destPath\":\"02 证据/证据1.docx\"}]。每批最多 "
            + MAX_BATCH_MOVES
            + " 项。目标文件夹不存在自动创建；destPath 是已有文件夹则保留原名，否则最后一段即新名。\n"
            + "回执 moved: N 加逐项清单；只重试 FAILED 项，不要整批重发。")
    public String move_files(
            @P("移动清单，JSON 数组 [{\"sourcePath\":\"...\",\"destPath\":\"...\"}]") String movesJson
    ) {
        // dev-board#466：文件树的变更原语全是单项的，而步数预算按 LLM 轮数计
        // （AgentOrchestrator.MAX_LOOP_DEPTH=30）。弱模型一轮只发一个调用时，
        // 「14 份文件归进 8 个文件夹」光变更就要十几二十轮，撞上限暂停。
        // 修法照抄 #419 的 office_replace_batch：一个真正的批量原语 + 末位强制指引。
        log.info("Tool: move_files called");
        Long projectId = com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong();
        if (projectId == null) {
            return "Error: no project context for this request.";
        }
        if (!StringUtils.hasText(movesJson)) {
            return "Error: movesJson 不能为空。正确写法：movesJson=" + MoveFilesArgs.EXAMPLE;
        }
        List<MoveFilesArgs.Move> raw;
        try {
            raw = MoveFilesArgs.parse(movesJson);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        if (raw == null || raw.isEmpty()) {
            return "Error: movesJson 至少要有一条移动";
        }
        if (raw.size() > MAX_BATCH_MOVES) {
            return "Error: 一批最多 " + MAX_BATCH_MOVES + " 份，本次给了 " + raw.size() + " 份，请拆成多批分次提交";
        }

        // 形状校验全部前置：任何一条不合法就整批不动手，不留半成品文件树。
        // （目标文件夹存不存在不在这里判——缺的会在执行时自动补建，且批内先建的对后面可见。）
        List<PlannedMove> plan = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < raw.size(); i++) {
            int index = i + 1;
            String srcRaw = raw.get(i).sourcePath();
            String destRaw = raw.get(i).destPath();
            if (!StringUtils.hasText(srcRaw)) {
                return "Error: 第 " + index + " 条的 sourcePath 为空";
            }
            if (!StringUtils.hasText(destRaw)) {
                return "Error: 第 " + index + " 条的 destPath 为空";
            }
            String src = normalizeRelPath(srcRaw);
            String dest = normalizeRelPath(destRaw);
            if (src == null || dest == null) {
                return "Error: 第 " + index + " 条越界。Access denied: 路径必须留在项目目录内（不能含 '..'）："
                        + srcRaw + " -> " + destRaw;
            }
            if (!seen.add(src)) {
                return "Error: 第 " + index + " 条的 sourcePath 在本批里重复：" + src
                        + "（同一份文件一批只能移动一次；连着搬两次请分两批）";
            }
            plan.add(new PlannedMove(src, dest));
        }

        // 索引一次建、每成功一项后重建：批内新建的文件夹、改过的路径对后续条目可见，
        // 拿旧索引接着走会把后面的条目解析到过时的位置上（不报错、静默搬错）。
        java.util.Map<String, ProjectFile> index = dbPathIndex(projectId);
        List<String> ok = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (PlannedMove m : plan) {
            try {
                MoveOutcome outcome = moveOnePath(projectId, index, m.src(), m.dest());
                ok.add(m.src() + " -> " + outcome.path() + " (fileId=" + outcome.file().getId() + ")");
                index = dbPathIndex(projectId);
            } catch (Exception e) {
                // 单条失败不掀翻整批：物理文件已经搬走的那些回滚不了，
                // 逐条如实回报远好过让模型整批重发（成功的会被搬第二遍）
                log.warn("move_files entry failed {} -> {}", LogSafe.chars(m.src()), LogSafe.chars(m.dest()), e);
                failed.add(m.src() + " -> " + m.dest() + " : " + e.getMessage());
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("moved: ").append(ok.size()).append("; failed: ").append(failed.size()).append('\n');
        for (String line : ok) {
            report.append("- ").append(line).append('\n');
        }
        if (!failed.isEmpty()) {
            report.append("FAILED (retry only these, do NOT resend the whole batch):\n");
            for (String line : failed) {
                report.append("- ").append(line).append('\n');
            }
        }
        return report.toString().trim();
    }

    /** 一次 move_to_trash 最多多少项（与 move_files 同值同口径）。 */
    private static final int MAX_BATCH_TRASH = 50;

    /** 回执末尾那句给模型转述的恢复指引（中英同句，模型按会话语言转述）。 */
    static final String TRASH_RECOVERY_HINT =
            "已移入回收站，可在资源管理器的回收站中恢复。 / Moved to the recycle bin; restore it from the recycle bin in the file explorer.";

    // access：移入回收站虽可恢复，但会影响文件夹内全部内容，需用户确认
    @ToolMeta(access = ToolMeta.Access.DESTRUCTIVE, displayName = "移入回收站", category = "file", refreshFiles = true)
    @Tool("把项目文件/文件夹移入项目回收站（可恢复，不是永久删除），等同用户在文件管理器按 Delete；文件夹连同内部内容一起进入。\n"
            + "何时用：用户要求删除文件，或清理你自己生成的临时文件（不要另建「待删除」文件夹）。只删用户要求删除的或你自己产出的临时文件。\n"
            + "targetsJson 是数组，元素为项目相对路径或数字 fileId，如 [\"草稿/临时摘录.txt\", 1234]，每次最多 "
            + MAX_BATCH_TRASH
            + " 项。回执 trashed: N 加逐项清单；只重试 FAILED 项。")
    public String move_to_trash(
            @P("要移入回收站的项目，JSON 数组，元素为项目相对路径或数字 fileId：[\"a.txt\", 123]") String targetsJson
    ) {
        // dev-board#1044（D25）：AI 此前没有任何删除途径（delete_file 永久停用），被要求「清掉中间产物」
        // 时只能建一个「待删除」文件夹把东西挪进去。这里给一个可恢复的原语：走 ProjectFileService.delete
        // ——与资源管理器右键「删除」同一条路（软删 isDeleted=true，不碰磁盘），用户随时能从回收站还原。
        // 永久删除（permDelete）刻意不给 AI。
        log.info("Tool: move_to_trash called");
        Long projectId = com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong();
        if (projectId == null) {
            return "Error: no project context for this request.";
        }
        if (!StringUtils.hasText(targetsJson)) {
            return "Error: targetsJson 不能为空，示例：[\"草稿/临时摘录.txt\", 1234]";
        }
        List<Object> raw;
        try {
            raw = BATCH_MAPPER.readValue(targetsJson,
                    new com.fasterxml.jackson.core.type.TypeReference<List<Object>>() {});
        } catch (Exception e) {
            return "Error: targetsJson 不是合法的 JSON 数组，示例：[\"草稿/临时摘录.txt\", 1234]";
        }
        if (raw == null || raw.isEmpty()) {
            return "Error: targetsJson 至少要有一项";
        }
        if (raw.size() > MAX_BATCH_TRASH) {
            return "Error: 一次最多 " + MAX_BATCH_TRASH + " 项，本次给了 " + raw.size() + " 项，请拆成多批分次提交";
        }

        // 形状校验全部前置：任何一项不合法就整批不动手。
        List<Object> plan = new ArrayList<>();
        java.util.Set<Object> seen = new java.util.HashSet<>();
        for (int i = 0; i < raw.size(); i++) {
            int index = i + 1;
            Object item = raw.get(i);
            Object target;
            if (item instanceof Number n) {
                if (n.doubleValue() != n.longValue() || n.longValue() <= 0) {
                    return "Error: 第 " + index + " 项不是合法的 fileId：" + item;
                }
                target = n.longValue();
            } else if (item instanceof String s && StringUtils.hasText(s)) {
                String path = normalizeRelPath(s);
                if (path == null) {
                    return "Error: 第 " + index + " 项越界。Access denied: 路径必须留在项目目录内（不能含 '..'）：" + s;
                }
                target = path;
            } else {
                return "Error: 第 " + index + " 项要么是项目内相对路径（字符串），要么是数字 fileId";
            }
            if (!seen.add(target)) {
                return "Error: 第 " + index + " 项在本批里重复：" + target;
            }
            plan.add(target);
        }

        java.util.Map<String, ProjectFile> index = dbPathIndex(projectId);
        List<String> ok = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (Object target : plan) {
            try {
                ProjectFile file;
                if (target instanceof Long id) {
                    file = projectFileRepository.findById(id).orElse(null);
                    // 跨项目的 id 与不存在的 id 同一句话：不给越权探测留出分辨余地
                    if (file == null || !java.util.Objects.equals(file.getProjectId(), projectId)) {
                        throw new IllegalArgumentException("fileId " + id + " is not a file of this project.");
                    }
                } else {
                    file = index.get((String) target);
                    if (file == null) {
                        throw new IllegalArgumentException("'" + target + "' is not in the project file tree "
                                + "(check the path with list_files or search_project_files).");
                    }
                }
                String label = target instanceof Long ? file.getName() + " (fileId=" + file.getId() + ")"
                        : target + " (fileId=" + file.getId() + ")";
                if (Boolean.TRUE.equals(file.getIsDeleted())) {
                    // 本批里先移入的父文件夹已经把它带进去了，或者它早就在回收站：目标已达成，不算失败
                    ok.add(label + " - already in the recycle bin");
                    continue;
                }
                if (ProjectFileService.isRootStagingFolder(file)) {
                    throw new IllegalArgumentException("the file staging area folder itself cannot be trashed; "
                            + "trash the files inside it instead.");
                }
                projectFileService.delete(projectId, file.getId(), toolUserId());
                ok.add(label + (Boolean.TRUE.equals(file.getIsFolder()) ? " - folder, with everything inside" : ""));
                index = dbPathIndex(projectId);
            } catch (Exception e) {
                log.warn("move_to_trash entry failed {}", LogSafe.chars(target), e);
                failed.add(target + " : " + e.getMessage());
            }
        }

        StringBuilder report = new StringBuilder();
        report.append("trashed: ").append(ok.size()).append("; failed: ").append(failed.size()).append('\n');
        for (String line : ok) {
            report.append("- ").append(line).append('\n');
        }
        if (!failed.isEmpty()) {
            report.append("FAILED (retry only these):\n");
            for (String line : failed) {
                report.append("- ").append(line).append('\n');
            }
        }
        if (!ok.isEmpty()) {
            report.append(TRASH_RECOVERY_HINT);
        }
        return report.toString().trim();
    }

    /**
     * 单条路径移动的实现，曾由已删除的 move_file 与 {@link #move_files} 共用——
     * 两个入口对同一件事的行为与拒绝理由不能有出入。
     *
     * @param index 调用方持有的路径索引（批量时每成功一项后重建）
     * @return 移动后的 DB 记录与项目内相对路径
     * @throws IllegalArgumentException 可行动的拒绝，message 直接给模型看
     */
    private MoveOutcome moveOnePath(Long projectId, java.util.Map<String, ProjectFile> index,
                                    String src, String dest) {
        ProjectFile source = index.get(src);
        if (source == null) {
            throw new IllegalArgumentException("'" + src + "' is not registered in the project file tree "
                    + "(check the path with list_files or search_project_files; a file that exists only on disk "
                    + "has to be added to the file tree by the user first).");
        }

        // destPath 指向已有文件夹 → 移入该文件夹并保留原名
        String parentDir;
        String newName;
        ProjectFile destEntry = index.get(dest);
        if (destEntry != null && Boolean.TRUE.equals(destEntry.getIsFolder())) {
            parentDir = dest;
            newName = source.getName();
        } else {
            int slash = dest.lastIndexOf('/');
            parentDir = slash < 0 ? null : dest.substring(0, slash);
            newName = slash < 0 ? dest : dest.substring(slash + 1);
        }

        Long targetFolderId = null;
        if (parentDir != null) {
            ProjectFile folder = index.get(parentDir);
            if (folder == null) {
                // 逐段补建缺失的目标文件夹（某段已存在但是文件时 ensureFolderPath 抛 IllegalArgumentException）
                targetFolderId = projectFileService.ensureFolderPath(projectId, toolUserId(),
                        java.util.Arrays.asList(parentDir.split("/"))).getId();
            } else if (!Boolean.TRUE.equals(folder.getIsFolder())) {
                throw new IllegalArgumentException("'" + parentDir + "' exists but is a file, not a folder.");
            } else {
                targetFolderId = folder.getId();
            }
        }

        ProjectFile moved = projectFileService.move(projectId, source.getId(), targetFolderId, null, toolUserId());
        if (!newName.equals(moved.getName())) {
            moved = projectFileService.rename(projectId, moved.getId(), newName, toolUserId());
        }
        return new MoveOutcome(moved, parentDir == null ? moved.getName() : parentDir + "/" + moved.getName());
    }

    // ==================== 文件树管理原语（DB 感知：文件树/物理文件同步更新） ====================
    // 治理"整理文件夹/重命名/移动"类诉求：此前没有任何 DB 感知的目录管理工具，
    // 模型只能用物理 move_file 把文件树搞脱节。三个原语直通 ProjectFileService，
    // 与前端文件树右键菜单同一条代码路径（同名校验/环检测/物理文件搬迁全部继承）。

    /** 工具执行线程的真实用户；拿不到时退回 Agent 专户（与 write_docx 的口径一致）。 */
    private Long toolUserId() {
        Long uid = com.checkba.service.ai.context.ProjectContextHolder.getUserId();
        return uid != null ? uid : AGENT_USER_ID;
    }

    @ToolMeta(displayName = "新建文件夹", category = "file", refreshFiles = true)
    @Tool("在项目文件树中直接新建文件夹，返回 folderId。\n"
            + "不必先列文件夹；同名已存在时不报错，回执给出已有 folderId（幂等）。\n"
            + "parentFolderId 指定父文件夹（ID 取自 doc_list_project_files）以嵌套，省略则建在项目根目录。")
    public String create_folder(
            @P("文件夹名称") String folderName,
            @P("项目 ID") Long projectId,
            @P(value = "父文件夹 ID（可选；省略建在项目根）", required = false) Long parentFolderId
    ) {
        log.info("Tool: create_folder '{}' parent={} project={}", LogSafe.chars(folderName), parentFolderId, projectId);
        try {
            ProjectFile folder = projectFileService.createFolder(projectId, parentFolderId, folderName, toolUserId());
            return "Successfully created folder '" + folder.getName() + "' (folderId=" + folder.getId() + ").";
        } catch (Exception e) {
            // 幂等：同名文件夹已在，直接把它的 folderId 交回去，模型不必为此先列文件夹或重试
            try {
                Long parent = projectFileService.resolveParentId(projectId, parentFolderId);
                java.util.Optional<ProjectFile> existing = projectFileRepository
                        .findByProjectIdAndParentIdAndNameAndIsDeletedFalse(projectId, parent, folderName == null ? null : folderName.trim());
                if (existing.isPresent() && Boolean.TRUE.equals(existing.get().getIsFolder())) {
                    return "Folder '" + existing.get().getName() + "' already exists (folderId=" + existing.get().getId()
                            + "); nothing to create.";
                }
            } catch (Exception ignored) {
                // 查不到就按原错误回
            }
            return "Error creating folder: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "重命名文件", category = "file", refreshFiles = true)
    @Tool("Rename a project file or folder (file tree and storage stay in sync). " +
            "Get the fileId from doc_list_project_files. For files, the original extension is preserved automatically.")
    public String rename_project_file(
            @P("File or folder ID") Long fileId,
            @P("New name") String newName
    ) {
        log.info("Tool: rename_project_file {} -> '{}'", fileId, LogSafe.chars(newName));
        // 编号必须属于当前项目、调用人必须能写；不满足时与「没有这个文件」回同一句
        Long projectId = com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong();
        Long userId = com.checkba.service.ai.context.ProjectContextHolder.getUserId();
        if (fileId == null || ToolFileGuard.inProject(projectFileService, fileId) == null
                || !projectFileService.canWrite(projectId, userId)) {
            return ToolFileGuard.notInProject(fileId);
        }
        try {
            ProjectFile renamed = projectFileService.rename(projectId, fileId, newName, userId);
            return "Successfully renamed to '" + renamed.getName() + "' (fileId=" + renamed.getId() + ").";
        } catch (Exception e) {
            return "Error renaming: " + e.getMessage();
        }
    }

    /** 一次 copy_files 最多复制多少项（与 move_files / move_to_trash 同值同口径）。 */
    private static final int MAX_BATCH_COPIES = 50;

    @ToolMeta(displayName = "复制文件", category = "file", refreshFiles = true)
    @Tool("Copy project files/folders (a folder is copied together with everything inside it) into a target folder, "
            + "the same action as Copy/Paste in the file explorer. The originals are left untouched. "
            + "fileIds is a JSON array of ids, e.g. [123, 456] (a comma-separated list also works), at most "
            + MAX_BATCH_COPIES + " per call; ids come from doc_list_project_files, search_project_files or list_files. "
            + "targetFolderId comes from doc_list_project_files(foldersOnly=true) or create_folder; omit it for the project root. "
            + "A copy placed in the same folder as its original is named '【副本】<name>'; a name clash in the "
            + "target folder gets a numbered suffix - nothing is ever overwritten. "
            + "Use it to keep a pristine version before a risky edit, or to assemble a bundle of materials in one folder.")
    public String copy_files(
            @P("Ids to copy, JSON array: [123, 456]") String fileIds,
            @P(value = "Target folder ID (optional; omit for the project root)", required = false) Long targetFolderId
    ) {
        // dev-board#1065（审计 T-25）：界面上早就能复制（ProjectFileService.batchCopy，资源管理器右键
        // 「复制 / 粘贴」），AI 却没有对位工具，「先留一份原稿再改」只能靠 write_docx 重写一遍。
        // 这里直通同一条服务路径：同名处理、文件夹递归、物理文件复制、版本信号全部继承。
        log.info("Tool: copy_files {} -> folder {}", LogSafe.chars(fileIds), targetFolderId);
        Long projectId = com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong();
        if (projectId == null) {
            return "Error: no project context for this request.";
        }
        List<Long> ids;
        try {
            ids = parseIdList(fileIds);
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        }
        if (ids.isEmpty()) {
            return "Error: fileIds 至少要有一项，示例：[123, 456]";
        }
        if (ids.size() > MAX_BATCH_COPIES) {
            return "Error: 一次最多复制 " + MAX_BATCH_COPIES + " 项，本次给了 " + ids.size() + " 项，请拆成多批分次提交";
        }
        // 归属校验前置：batchCopy 自己也拒跨项目，但它的报错会带出别人项目的文件 id 是否存在——
        // 这里与 move_to_trash 同口径，「不存在」与「不属于本项目」回同一句话
        for (Long id : ids) {
            ProjectFile f = projectFileService.findFile(id).orElse(null);
            if (f == null || Boolean.TRUE.equals(f.getIsDeleted())
                    || !java.util.Objects.equals(f.getProjectId(), projectId)) {
                return "Error: fileId " + id + " is not a file of this project; nothing was copied.";
            }
        }
        com.checkba.model.dto.ProjectFileBatchRequest request = new com.checkba.model.dto.ProjectFileBatchRequest();
        request.setFileIds(ids);
        request.setTargetParentId(targetFolderId);
        try {
            List<ProjectFile> created = projectFileService.batchCopy(projectId, request, toolUserId());
            StringBuilder sb = new StringBuilder("copied: ").append(created.size()).append('\n');
            for (ProjectFile c : created) {
                boolean folder = Boolean.TRUE.equals(c.getIsFolder());
                sb.append("- ").append(folder ? "[文件夹] " : "").append(c.getName())
                        .append(folder ? " (folderId=" : " (fileId=").append(c.getId()).append(")\n");
            }
            sb.append("目标位置：").append(targetFolderId == null ? "项目根目录" : "文件夹 " + targetFolderId)
                    .append("。原文件保持不变。");
            return sb.toString();
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        } catch (Exception e) {
            log.warn("copy_files failed ids={} target={}", ids, targetFolderId, e);
            return "Error copying files: " + e.getMessage();
        }
    }

    /** 「[1, 2]」或「1,2」都认；非正整数一律拒绝整批（形状校验全部前置，任何一项不合法就不动手）。 */
    static List<Long> parseIdList(String raw) {
        if (!StringUtils.hasText(raw)) {
            throw new IllegalArgumentException("fileIds 不能为空，示例：[123, 456]");
        }
        String body = raw.trim();
        if (body.startsWith("[")) {
            if (!body.endsWith("]")) {
                throw new IllegalArgumentException("fileIds 不是合法的 JSON 数组，示例：[123, 456]");
            }
            body = body.substring(1, body.length() - 1);
        }
        List<Long> ids = new ArrayList<>();
        for (String piece : body.split("[,，\\s]+")) {
            String t = piece.trim().replace("\"", "");
            if (t.isEmpty()) continue;
            long id;
            try {
                id = Long.parseLong(t);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("fileIds 里的「" + t + "」不是数字 id，示例：[123, 456]");
            }
            if (id <= 0) {
                throw new IllegalArgumentException("fileIds 里的 " + id + " 不是合法的 id");
            }
            if (!ids.contains(id)) ids.add(id);
        }
        return ids;
    }

    // --- Helpers ---

    /**
     * 归一化项目内相对路径："./a/b" -> "a/b"；含 ".." 或越界返回 null（fail closed）。
     */
    private String normalizeRelPath(String path) {
        String p = path.replace('\\', '/').trim();
        while (p.startsWith("./")) p = p.substring(2);
        if (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.isEmpty() || p.equals(".")) return null;
        for (String seg : p.split("/")) {
            if (seg.isEmpty() || seg.equals("..")) return null;
        }
        return p;
    }

    /**
     * 项目文件树的相对路径索引："a/b/c.txt" -> ProjectFile（不含已删除，含文件夹）。
     * 供路径类工具把物理路径映射回 DB 记录，让所有文件类型都能拿到 fileId。
     */
    private java.util.Map<String, ProjectFile> dbPathIndex(Long projectId) {
        return dbPathIndex(projectFileRepository, projectId);
    }

    /** 同上，供同包其他工具（DocumentEditTools.doc_link_evidence 的 path → fileId）复用。 */
    static java.util.Map<String, ProjectFile> dbPathIndex(ProjectFileRepository projectFileRepository, Long projectId) {
        List<ProjectFile> all = projectFileRepository.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId);
        java.util.Map<Long, ProjectFile> byId = new java.util.HashMap<>();
        for (ProjectFile f : all) byId.put(f.getId(), f);
        java.util.Map<String, ProjectFile> index = new java.util.HashMap<>();
        for (ProjectFile f : all) {
            index.put(relativeProjectPath(f, byId), f);
        }
        return index;
    }

    /** 只沿项目内存活目录拼相对路径；异常父链停在已知部分，不按全局 ID 追查或读取物理路径。 */
    static String relativeProjectPath(ProjectFile file, java.util.Map<Long, ProjectFile> byId) {
        StringBuilder path = new StringBuilder(file.getName());
        java.util.Set<Long> visited = new java.util.HashSet<>();
        visited.add(file.getId());
        ProjectFile current = file;
        int depth = 0;
        while (current.getParentId() != null && depth++ < 64) {
            ProjectFile parent = byId.get(current.getParentId());
            if (parent == null || !visited.add(parent.getId())
                    || !Boolean.TRUE.equals(parent.getIsFolder()) || Boolean.TRUE.equals(parent.getIsDeleted())
                    || !java.util.Objects.equals(file.getProjectId(), parent.getProjectId())) break;
            path.insert(0, parent.getName() + "/");
            current = parent;
        }
        return path.toString();
    }

    /**
     * 磁盘路径是否指向回收站里的条目（软删不碰磁盘）：路径等于某条已软删行的相对路径或落在其下，
     * 且该路径没有存活行占用（同名新文件覆盖了位置则放行）。无项目上下文时不拦。
     */
    private boolean isTrashedPath(Path path) {
        return trashedPathFilter(com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong()).test(path);
    }

    /** 一次读库、可对多个路径复用的回收站判定（遍历目录时不要逐个文件重读库）。 */
    private java.util.function.Predicate<Path> trashedPathFilter(Long projectId) {
        if (projectId == null || projectFileRepository == null) return p -> false;
        Path root = storageResolver.projectRoot(projectId).normalize();
        List<ProjectFile> rows = projectFileRepository.findByProjectId(projectId);
        java.util.Map<Long, ProjectFile> byId = new java.util.HashMap<>();
        for (ProjectFile f : rows) byId.put(f.getId(), f);
        java.util.Set<String> live = new java.util.HashSet<>();
        java.util.Set<String> trashed = new java.util.HashSet<>();
        for (ProjectFile f : rows) {
            (Boolean.TRUE.equals(f.getIsDeleted()) ? trashed : live).add(fullRelativePath(f, byId));
        }
        if (trashed.isEmpty()) return p -> false;
        return path -> {
            Path abs = path.toAbsolutePath().normalize();
            if (!abs.startsWith(root) || abs.equals(root)) return false;
            String rel = root.relativize(abs).toString().replace('\\', '/');
            if (live.contains(rel)) return false;
            for (String t : trashed) {
                if (rel.equals(t) || rel.startsWith(t + "/")) return true;
            }
            return false;
        };
    }

    /** 与 relativeProjectPath 同口径，但穿过已软删的父目录（回收站整棵子树都要算出路径）。 */
    private static String fullRelativePath(ProjectFile file, java.util.Map<Long, ProjectFile> byId) {
        StringBuilder path = new StringBuilder(file.getName());
        java.util.Set<Long> visited = new java.util.HashSet<>();
        visited.add(file.getId());
        ProjectFile current = file;
        while (current.getParentId() != null) {
            ProjectFile parent = byId.get(current.getParentId());
            if (parent == null || !visited.add(parent.getId()) || !Boolean.TRUE.equals(parent.getIsFolder())) break;
            path.insert(0, parent.getName() + "/");
            current = parent;
        }
        return path.toString();
    }

    private Path resolvePath(String fileName) {
        Path root = currentProjectRoot();
        Path resolved = Paths.get(fileName).isAbsolute()
                ? Paths.get(fileName).normalize()
                : root.resolve(fileName).normalize();
        // 安全围栏：AI 完全可控该路径，normalize 后必须仍在本项目目录内，
        // 否则 read/write/move_file 可用绝对路径或 "../" 读写别的租户的卷宗、
        // 或写进 skills/、plugins/ 扫描目录污染所有人的系统提示词。
        // 与同类 list_files 已有的 startsWith 校验保持一致。
        if (!resolved.startsWith(root)) {
            throw new SecurityException("Access denied: path escapes project directory: " + fileName);
        }
        return resolved;
    }
    
    private String getFileType(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return (dot > 0) ? fileName.substring(dot + 1) : "txt";
    }
}
