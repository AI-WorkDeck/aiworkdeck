// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.EditorBridgeService;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 文档编辑工具集（嵌入式 LibreOffice 编辑器）
 *
 * 提供 Agent 操作文档的能力：
 * 1. 列出项目文档
 * 2. 打开文档进行编辑
 * 3. 获取选区、查找替换、段落操作等
 * 4. 搜索相关文档
 *
 * 技术说明：
 * - doc_open_file 和 doc_list_project_files 可以直接在后端完成
 * - 其他操作需要通过 SSE client_action 发送到前端执行，然后等待结果返回
 * - 历史沿革：原名 WpsTools（WPS WebOffice 时代）；编辑器已全面迁移到 LibreOffice，
 *   工具名 doc_* 与 SSE 事件名暂保留旧名（前后端契约），见 docs/ai_agent_dev.md §2.2
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DocumentEditTools implements AgentToolComponent {

    // 文档 Generator 元数据（可溯源性设计规范附录 B4）：只写 docProps/app.xml 的
    // Application，不含任何用户身份。required = false 是给手工 new 出来的单测留的口子。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.document.DocumentGeneratorSettings documentGeneratorSettings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.DdOriginalGuard ddOriginalGuard;

    /** dev-board#3049: the implicit label of files the AI makes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.aigc.AigcFileLabels aigcLabels;

    public void setAigcLabelsForTest(com.checkba.service.aigc.AigcFileLabels labels) { this.aigcLabels = labels; }

    private final ProjectFileService projectFileService;
    private final ProjectFileRepository projectFileRepository;
    private final EditorBridgeService editorBridgeService;
    private final com.checkba.storage.ProjectStorageResolver storageResolver;
    // 构造器加参：手工 new 的测试（ParagraphIndexBaseTest / DocumentEditToolsEvidenceTest）要同步；
    // RealToolBeans 走反射取最长构造器，自动跟上
    private final com.checkba.service.evidence.EvidenceLinkService evidenceLinkService;
    /** 建链核心（引文→书签→超链接→落库）唯一实现，AI 工具与插件宿主共用。 */
    private final com.checkba.service.evidence.EvidenceAnchorService evidenceAnchorService;
    // doc_link_evidence 在动编辑器之前预校验写权限：worker 写完再被 Service 拒，文档里会留孤儿书签
    private final com.checkba.service.ProjectMemberService projectMemberService;
    // 样式画像解析（dev-board#111）：doc_apply_style_profile / doc_start_stream 按 §3.4 顺序取项目画像；
    // 为 null（手工 new 的测试 / RealToolBeans）时一律视为 house-default
    private final com.checkba.service.ai.StyleProfileResolver styleProfileResolver;

    // ==================== 文件管理工具 ====================

    @ToolMeta(displayName = "列出项目文件", category = "document")
    @Tool("列出项目全部文件的权威清单，一次列全：每条有 fileId、名称、项目相对路径和类型。\n"
            + "覆盖 Word / Excel / PPT / PDF / 纯文本 / 图片 / 其他。何时用：用户问「项目里都有什么」，或需要 fileId（doc_open_file、extract_file_text、pdf_inspect、rename_project_file 的 fileId 都从这里取；move_files 用路径）。\n"
            + "何时不用：按文件名找用 search_project_files，按正文找用 search_project_content；只要物理磁盘路径用 list_files。\n"
            + "foldersOnly=true 只列文件夹，是 folderId（write_docx 的 parentFolderId）的来源；新建文件夹用 create_folder。")
    public String doc_list_project_files(
            @P("项目ID") Long projectId,
            @P(value = "true=只列文件夹", required = false) Boolean foldersOnly
    ) {
        log.info("Tool: doc_list_project_files called for projectId={}, foldersOnly={}", projectId, foldersOnly);
        try {
            List<ProjectFile> files = projectFileRepository.findByProjectIdOrderBySortOrderAsc(projectId);
            if (Boolean.TRUE.equals(foldersOnly)) {
                return folderListing(files);
            }

            // 全类型清单（dev-board#807，审计 B-11）：此前只过 isEditableDocument（六种 Office 后缀），
            // PDF / txt / md / 图片一个都不在，于是「看看我项目里有什么」这件事要连调三四个
            // 专用清单才拼得齐，而 txt 这类文件<b>没有任何一个工具能给出它的 fileId</b>。
            // 现在一次列全，并在每条后面标出该用哪组原语——类型标注比「自己看后缀猜」可靠。
            List<ProjectFile> visible = files.stream()
                    .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()))
                    .filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()))
                    .collect(Collectors.toList());

            if (visible.isEmpty()) {
                return "项目中还没有任何文件。";
            }

            java.util.Map<Long, ProjectFile> byId = new java.util.HashMap<>();
            files.stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()))
                    .forEach(f -> byId.put(f.getId(), f));
            StringBuilder sb = new StringBuilder("项目文件列表 (共 " + visible.size() + " 个):\n");
            boolean hasEditable = false;
            boolean hasPdf = false;
            for (ProjectFile f : visible) {
                String bucket = fileBucket(f.getName());
                hasEditable |= "可编辑文档".equals(bucket);
                hasPdf |= "PDF".equals(bucket);
                sb.append(String.format("- ID: %d, 名称: %s, 路径: %s, 类型: %s [%s]%n",
                        f.getId(), ToolFileGuard.listedName(f), FileTools.listedPath(f, byId), f.getFileType(), bucket));
            }
            sb.append("\n说明：");
            if (hasEditable) {
                sb.append("[可编辑文档] 桌面编辑器会话里用 doc_open_file 打开后用 doc_*/sheet_*/slide_* 编辑；");
            }
            if (hasPdf) {
                sb.append("[PDF] 用 pdf_inspect 读、pdf_* 系列改；");
            }
            sb.append("任何一条都能用 extract_file_text 按 fileId 抽全文（图片与扫描件自动 OCR）。");
            return sb.toString();

        } catch (Exception e) {
            log.error("Failed to list project files", e);
            return "Error: " + e.getMessage();
        }
    }

    /** 列文件的便捷重载（非工具入口）。 */
    public String doc_list_project_files(Long projectId) {
        return doc_list_project_files(projectId, null);
    }

    /** 只列文件夹的清单（doc_list_project_files foldersOnly=true）。 */
    static String folderListing(List<ProjectFile> allFiles) {
        java.util.Map<Long, ProjectFile> byId = new java.util.HashMap<>();
        allFiles.stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).forEach(f -> byId.put(f.getId(), f));
        List<ProjectFile> folders = allFiles.stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsFolder()))
                .filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()))
                .filter(f -> !com.checkba.service.ProjectFileAccessService.inLocalAiPlace(f))
                .collect(Collectors.toList());
        if (folders.isEmpty()) {
            return "项目中没有文件夹。可传 parentId=0 明确保存到项目根目录。";
        }
        StringBuilder sb = new StringBuilder("项目文件夹列表 (共 " + folders.size() + " 个):\n");
        sb.append("- ID: 0, 名称: 根目录 (明确选择；省略时沿用本轮源文档目录)\n");
        for (ProjectFile f : folders) {
            sb.append(String.format("- ID: %d, 名称: %s, 完整路径: /%s\n",
                    f.getId(), f.getName(), FileTools.relativeProjectPath(f, byId)));
        }
        sb.append("\n提示：在 pptx_generate 中使用上述文件夹 ID 作为 parentId，可以将生成的 PPT 保存到对应文件夹。");
        return sb.toString();
    }

    /**
     * 清单里的类型标注。判据只看扩展名——{@code ProjectFile.fileType} 是客户端自填、原样落库、
     * 无校验的（见 ai-chat.md 图片多模态那一节），拿它分桶会把「用户随手填了个 doc」
     * 变成模型的行动依据。
     */
    private String fileBucket(String fileName) {
        if (isEditableDocument(fileName)) return "可编辑文档";
        if (fileName == null) return "其他";
        String lower = fileName.toLowerCase();
        if (lower.endsWith(".pdf")) return "PDF";
        if (isImageFile(lower)) return "图片";
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".markdown")
                || lower.endsWith(".csv") || lower.endsWith(".json") || lower.endsWith(".xml")
                || lower.endsWith(".log") || lower.endsWith(".rtf")) {
            return "纯文本";
        }
        return "其他";
    }

    @ToolMeta(displayName = "打开文档", category = "document")
    @Tool("打开指定文档进行编辑。文档会在编辑器中打开，之后可以使用其他文档编辑工具进行操作。" +
          "要改这份文档时才打开它；只读内容（摘要、比对、引用）用 extract_file_text，不必打开。")
    public String doc_open_file(
            @P("文件ID（从 doc_list_project_files 获取）") Long fileId
    ) {
        log.info("Tool: doc_open_file called for fileId={}", fileId);
        try {
            ProjectFile file = ToolFileGuard.inProject(projectFileService, fileId);
            if (file == null) {
                return ToolFileGuard.notInProject(fileId);
            }

            if (!isEditableDocument(file.getName())) {
                // 纯文本不进文档编辑器（dev-board#37 起走轻量文本编辑器），给模型指对路
                if (TextFileEditTools.isPlainText(file)) {
                    return "Error: " + file.getName() + " 是纯文本文件，不在文档编辑器中打开。"
                            + "读取用 extract_file_text，修改用 write_file(mode=overwrite) / text_find_replace"
                            + "（改动会自动同步到用户已打开的文本标签）。";
                }
                // 清单现在一次列全类型（审计 B-11），所以模型更容易拿一个 PDF/图片的
                // fileId 过来。给它指对路，别让它以为这份文件整个读不了。
                String lower = file.getName() == null ? "" : file.getName().toLowerCase();
                if (lower.endsWith(".pdf")) {
                    return "Error: " + file.getName() + " 是 PDF，不在文档编辑器中打开。"
                            + "读取用 pdf_inspect 或 extract_file_text，"
                            + "改动用 pdf_highlight / pdf_annotate / pdf_replace_text 等 pdf_* 工具。";
                }
                return "Error: 该文件不是可编辑的文档格式: " + file.getName()
                        + "。要读它的正文用 extract_file_text（图片与扫描件会自动 OCR）。";
            }
            
            // 通过 SSE 发送打开文件指令到前端
            editorBridgeService.sendOpenFileAction(file);
            
            // 加载要时间（dev-board#1017）：模型打开后立刻调 doc_* 撞上「编辑器仍在启动」是常态，
            // 那不是失败，等一等重试同一步即可——绝不能读成「编辑器坏了、改用新建文件」。
            return String.format("已发送打开文件指令。文件名: %s, 类型: %s。请等待文档加载完成后再进行后续操作。"
                    + "加载需要时间；随后的 doc_* 调用若返回 EDITOR_BOOTING，就等一等再重试同一步，"
                    + "不要改用新建文件或其它通道。",
                    file.getName(), file.getFileType());
            
        } catch (Exception e) {
            log.error("Failed to open file", e);
            return "Error: " + e.getMessage();
        }
    }

    /**
     * 修订颗粒度约束（dev-board#365），挂在每个替换类工具描述的<b>末尾</b>：
     * 字符级最小 diff 在编辑器 worker 里做（office_thread.js minimalEdits），只把真正变化的字落成修订；
     * 但模型顺手润色/改标点会让 diff 无路可走，整句呈现为删除重写。回归 RedlineGranularityContractTest。
     */
    static final String REDLINE_GRANULARITY_NOTE =
            "修订颗粒度：引擎按字符做最小 diff，只把真正变化的字落成修订痕迹；新文本里未改动的部分必须逐字照抄原文"
            + "（标点、空格、数字写法都不要顺手改），否则会呈现为整句删除重写。";

    // ==================== 流式写入 ====================

    private static final Long AGENT_USER_ID = 10001L;

    /** {@link #createAgentFile} 的落盘回调：拿到最终物理路径后把字节写出去。 */
    @FunctionalInterface
    interface FileBytesWriter {
        void write(java.nio.file.Path target) throws Exception;
    }

    /**
     * AI 新建项目文件的唯一落点（dev-board#465）：doc_start_stream 与 sheet_create_file 共用。
     *
     * <p>病灶：这两个工具此前各自手拼 {@code "projects/" + projectId + "/" + fileName} 并把
     * parentId 写死成 null，用户说的「放进 08-尽调清单与工作底稿」在结构上就无法表达，
     * 文件必然落在项目根目录、且没有任何报错。
     *
     * <p>统一后只有一条规则：parentId 由 {@link #resolveParentFolderId} 解析（可为 null =
     * 项目根目录），行由 {@link ProjectFileService#createFile} 建（filePath 由它按文件夹层级
     * 生成，同名走 ConflictPolicy.RENAME 自动加 " (n)"），物理路径由 storageResolver 反解，
     * <b>路径穿越围栏保留</b>：最终物理路径必须仍在项目根目录内。
     */
    private ProjectFile createAgentFile(Long projectId, Long parentFolderId, String fileName,
                                        String fileType, String wpsIdPrefix, FileBytesWriter writer) throws Exception {
        Long parentId = resolveParentFolderId(projectId, parentFolderId);

        // fileName 由 LLM 填写：名字里带路径分隔符会被 buildPhysicalPath 逐级拼进物理路径，
        // "../42/补充协议.docx" 就把伪造文档落进别家项目的目录
        String trimmed = fileName == null ? "" : fileName.trim();
        if (trimmed.contains("/") || trimmed.contains("\\") || ".".equals(trimmed) || "..".equals(trimmed)) {
            throw new IllegalArgumentException("非法文件名，路径越出项目目录: " + fileName);
        }

        String wpsId = wpsIdPrefix + "_" + System.currentTimeMillis()
                + "_" + java.util.UUID.randomUUID().toString().substring(0, 8);
        ProjectFile file = projectFileService.createFile(
                projectId, parentId, trimmed, fileType, null, null, wpsId, AGENT_USER_ID,
                ProjectFileService.ConflictPolicy.RENAME);

        java.nio.file.Path targetPath;
        try {
            java.nio.file.Path projectDataDir = storageResolver.projectRoot(projectId).normalize();
            targetPath = storageResolver.resolve(file.getFilePath()).normalize();
            if (!targetPath.startsWith(projectDataDir)) {
                throw new IllegalArgumentException("非法文件名，路径越出项目目录: " + file.getFilePath());
            }
            if (targetPath.getParent() != null) {
                java.nio.file.Files.createDirectories(targetPath.getParent());
            }
            writer.write(targetPath);
            if (aigcLabels != null) aigcLabels.stamp(targetPath, fileType, "create-file");
        } catch (Exception e) {
            // 行已建好、内容没写成：别在项目里留一份空模板
            NewFileFailure.discard(projectFileService, file, AGENT_USER_ID);
            throw e;
        }

        // createFile 建行时还没有字节，大小在这里补回（否则文件树显示 0 字节）
        try {
            file.setFileSize(targetPath.toFile().length());
            ProjectFile persisted = projectFileRepository.save(file);
            if (persisted != null) file = persisted;
        } catch (Exception e) {
            log.warn("回写新建文件大小失败: fileId={}", file.getId(), e);
        }
        return file;
    }

    /** 空间不够说清楚；其余原因照旧原样回给模型（不带服务器路径）。 */
    private static String newFileError(Exception e) {
        return NewFileFailure.outOfSpace(e) ? NewFileFailure.error(e) : "Error: " + NewFileFailure.detail(e);
    }

    /**
     * 目标文件夹 ID 校验（dev-board#465）：解析不出来就明确报错，<b>绝不静默落回根目录</b>——
     * 那正是这张卡的症状（用户指名了文件夹，文件却出现在根目录且无任何提示）。也不自动建文件夹：
     * 名字对不上时该问用户，而不是凭模型的猜测在项目里多长出一层目录。
     *
     * <p>0 与负数按「项目根目录」处理（与 dev-board#457 将在 ProjectFileService 落地的
     * resolveParentId 同口径，合并时以那边为准）。
     */
    private Long resolveParentFolderId(Long projectId, Long parentFolderId) {
        if (parentFolderId == null || parentFolderId <= 0) {
            return null;
        }
        ProjectFile folder = projectFileRepository.findById(parentFolderId).orElse(null);
        if (folder == null || Boolean.TRUE.equals(folder.getIsDeleted())
                || projectId != null && !projectId.equals(folder.getProjectId())) {
            throw new IllegalArgumentException("目标文件夹不存在：parentFolderId=" + parentFolderId
                    + "。请调用 doc_list_project_files(foldersOnly=true) 取正确的文件夹 ID；确实没有这个文件夹就问用户，不要凭空填。");
        }
        if (!Boolean.TRUE.equals(folder.getIsFolder())) {
            throw new IllegalArgumentException("parentFolderId=" + parentFolderId
                    + " 指向的是文件而不是文件夹：" + folder.getName()
                    + "。文件夹 ID 用 doc_list_project_files(foldersOnly=true) 取。");
        }
        return folder.getId();
    }

    @ToolMeta(displayName = "流式写入文档", category = "document", fileEffect = "MODIFIED")
    @Tool("开始流式写入文档：调用后你生成的内容直接写进打开的文档。\n"
            + "何时用：篇幅长、要让用户看着逐段写出的起草；一次性落盘写好的文书用 write_docx。\n"
            + "新建文件必须传 fileName（fileId 传 null）。用户指名文件夹时，先 doc_list_project_files(foldersOnly=true) 取 ID 作 parentFolderId；省略则沿用本轮打开文档所在目录，传 0 放根目录。\n"
            + "调用后立即输出严格 Markdown（#、##、### 标题等），不要闲聊，不要把正文包进 <artifact>/<process>/<thinking> 等标签（标签内文字不进文档，会得到空白文件）。")
    public String doc_start_stream(
            @P("要打开的文件ID (如果是新建文件则传 null)") Long fileId,
            @P("新建文件名 (如 '法律意见书.docx')，仅当 fileId=null 时必填") String fileName,
            @P("项目ID，仅当 fileId=null 时必填") Long projectId,
            @P(value = "目标文件夹ID（可选；省略沿用本轮源文档目录，传0明确放根目录）。用户指名文件夹时必须传，ID 用 doc_list_project_files(foldersOnly=true) 取。",
               required = false) Long parentFolderId
    ) {
        log.info("Tool: doc_start_stream called fileId={}, fileName={}, projectId={}, parentFolderId={}",
                fileId, LogSafe.chars(fileName), projectId, parentFolderId);
        try {
            String conversationId = editorBridgeService.getCurrentConversationId();
            if (conversationId == null) {
                return "Error: 无法获取当前会话上下文";
            }

            ProjectFile file = null;
            // 本次调用新建的文件：同步打开失败时要删掉它，不能留一份空文档在项目里（dev-board#1017）
            ProjectFile createdHere = null;
            String runKey = null;

            // 模型常把「写进这份文档」填成 fileId=null + 打开文档的文件名：照新建处理会因重名
            // RENAME 出一份「X (1).docx」，用户打开着的那份始终是空的（dev-board#2238）。
            // 只认本轮活跃文档、名字逐字相同（缺 .docx 时补上），不做相似名匹配。
            if (fileId == null) {
                Long active = activeDocumentNamed(fileName, parentFolderId);
                if (active != null) {
                    log.info("doc_start_stream: fileName {} is the active document, streaming into id={}",
                            LogSafe.chars(fileName), active);
                    fileId = active;
                }
            }

            // 1. 如果 fileId=null，创建新的空白 docx 文件
            if (fileId == null) {
                if (fileName == null || fileName.trim().isEmpty()) {
                    return "Error: 创建新文件时必须提供 fileName 参数";
                }
                if (projectId == null) {
                    return "Error: 创建新文件时必须提供 projectId 参数";
                }

                // 确保文件名以 .docx 结尾
                if (!fileName.toLowerCase().endsWith(".docx")) {
                    fileName = fileName + ".docx";
                }

                // 同一轮对同一目标再新建：直接复用第一次那份（dev-board#1017）。
                // 新建走 ConflictPolicy.RENAME，不拦的话每重试一次就多一份「 (n)」同名文档。
                runKey = EditorBridgeService.newDocxKey(parentFolderId, fileName);
                Long existingId = editorBridgeService.generatedInRun(runKey);
                if (existingId != null) {
                    ProjectFile existing = projectFileService.findFile(existingId).orElse(null);
                    if (existing != null && !Boolean.TRUE.equals(existing.getIsDeleted())) {
                        return GeneratedFileLocation.createdResult(existing, EditorBridgeService.reusedGeneratedMessage(existing.getName(), existing.getId()));
                    }
                    editorBridgeService.forgetGenerated(runKey);
                }

                // 建行 + 落盘走 createAgentFile 这一条路（dev-board#465）：parentFolderId
                // 为空即根目录，非空即该文件夹，规则完全一致，不按参数是否为空分叉。
                file = createAgentFile(projectId, parentFolderId, fileName, "docx", "stream", target -> {
                    // 空白 Word 文档：保持 docx4j 裸 createPackage()，不要改走 flexmark 渲染——
                    // worker 的 streamEnsureActive 靠「文档接近空」判定首个 # 是主标题
                    org.docx4j.openpackaging.packages.WordprocessingMLPackage wordDoc =
                            org.docx4j.openpackaging.packages.WordprocessingMLPackage.createPackage();
                    com.checkba.util.DocxStyleHelper.setModernCompatibility(wordDoc);
                    wordDoc.save(target.toFile());
                });

                createdHere = file;
                log.info("Created new docx file for streaming: id={}, name={}, parentId={}",
                        file.getId(), LogSafe.chars(file.getName()), file.getParentId());
                
                // 通知前端刷新文件列表
                editorBridgeService.sendRefreshFilesAction();
            } else {
                file = ToolFileGuard.inProject(projectFileService, fileId);
                if (file == null) {
                    return ToolFileGuard.notInProject(fileId);
                }
            }

            // 2. 同步打开文件 (Wait for Ready)
            java.util.Map<String, Object> openParams = new java.util.HashMap<>();
            openParams.put("fileId", file.getId());
            openParams.put("fileName", file.getName());
            openParams.put("fileType", file.getFileType());
            openParams.put("wpsFileId", file.getWpsFileId() != null ? file.getWpsFileId() : "");
            openParams.put("trackRevisions", false);  // 流式写入不需要修订模式
            // 项目有模板画像（非 house-default）时随打开指令带下去：前端编辑器就绪后先
            // set_style_profile 再开始流式落字，stream_insert 就按项目画像排版（dev-board#111）
            java.util.Map<String, Object> profileMap = EditorBridgeService.nonHouseProfileMap(
                    resolveStyleProfile(file.getProjectId()));
            if (profileMap != null) openParams.put("styleProfile", profileMap);
            String resultJson = editorBridgeService.executeEditorCommand("doc_open_file_sync", openParams);
            
            if (resultJson.contains("\"error\"")) {
                if (createdHere != null) {
                    discardEmptyCreatedFile(createdHere);
                }
                return "Error opening file: " + resultJson;
            }
            if (createdHere != null) {
                editorBridgeService.noteGenerated(runKey, createdHere.getId());
            }

            // 3. 开启流式模式
            editorBridgeService.setStreamingMode(conversationId, true);

            String message = "文档流式写入模式已激活，文件: " + file.getName() + "。请立即开始生成文档内容。" +
                    "**务必使用严格的 Markdown 格式输出**（主标题=#、小标题=##/###、表格用 | 语法、列表用 - 或 1.、加粗用 **）。" +
                    "Markdown 标记不会原样落入文档：编辑器会实时把它转换成律所标准格式" +
                    "（楷体_GB2312/Arial、主标题 16 号加粗居中、正文 12 号两端对齐、表格 Grid 边框等），" +
                    "所以不要为了排版手动加空行或符号装饰。";
            return createdHere == null ? message : GeneratedFileLocation.createdResult(file, message + visibleLabelNote());
        } catch (Exception e) {
            log.error("Failed to start doc stream", e);
            return newFileError(e);
        }
    }

    /**
     * fileName 是否就是本轮活跃文档（dev-board#2238）：是则返回它的 ID，否则 null。
     * 逐字比较（模型漏写 .docx 时补上），只看活跃文档，不碰其他打开的或同目录的相似名文件；
     * 模型明确给了另一个文件夹（parentFolderId 与活跃文档所在目录不同）时按新建处理。
     */
    private Long activeDocumentNamed(String fileName, Long parentFolderId) {
        if (fileName == null || fileName.isBlank()) return null;
        ToolContext ctx = ToolContextHolder.get();
        Long activeId = ctx == null ? null : ctx.activeFileId();
        if (activeId == null) return null;
        ProjectFile active = projectFileService.findFile(activeId).orElse(null);
        if (active == null || Boolean.TRUE.equals(active.getIsDeleted()) || active.getName() == null) return null;
        String asked = fileName.trim();
        if (!asked.toLowerCase(java.util.Locale.ROOT).endsWith(".docx")) asked = asked + ".docx";
        if (!asked.equals(active.getName())) return null;
        if (parentFolderId != null) {
            Long askedParent = parentFolderId <= 0 ? null : parentFolderId;
            if (!java.util.Objects.equals(askedParent, active.getParentId())) return null;
        }
        return active.getId();
    }

    /**
     * doc_start_stream 刚建的空白文档没能打开：删掉它（dev-board#1017）。
     *
     * <p>留着的话，模型下一次重试会再建一份（RENAME 加「 (n)」），一轮下来项目里一排同名空文档。
     * 删的只是本次调用自己刚建、一个字都没写进去的那份，彻底删除而不进回收站——回收站里多一份
     * 用户从没见过的空文档只会让人困惑。删除失败只记日志：打开失败的真实原因才是要回给模型的。
     */
    private void discardEmptyCreatedFile(ProjectFile created) {
        try {
            projectFileService.permDelete(created.getId(), AGENT_USER_ID);
            editorBridgeService.sendRefreshFilesAction();
            log.info("Discarded empty stream target after open failure: id={}, name={}",
                    created.getId(), LogSafe.chars(created.getName()));
        } catch (Exception e) {
            log.warn("Failed to discard empty stream target id={}", created.getId(), e);
        }
    }

    // ==================== 选区和光标操作 ====================

    // ==================== 查找和替换 ====================

    @ToolMeta(displayName = "查找定位", category = "document")
    @Tool("【找】在文档中查找文本，返回每处命中的 anchorId 和上下文，供 doc_replace_at_anchor 等精确编辑。\n"
            + "anchorId 只覆盖 matches[].text（命中的文本）；contextBefore/contextAfter 和 paragraph 仅供定位。每个匹配含 text、matchIndex（从 1 开始）、anchorId、前后文、paragraph（最多 160 字，paragraphTruncated=true 时须回读完整段落）。\n"
            + "anchorId 是随编辑移动的临时书签，并非用一次就失效：目标原文未变时可复用，原文变了须重新查找；切换或重开文档、清理锚点后失效（按引文建证据链接也会清理），失效时重新查找。\n"
            + "自动编号段落可连编号带正文搜（如「第一条 服务内容」），并返回 paragraphIndex 与 numbering。\n"
            + "先据上下文确认目标再改，不凭印象判断全文唯一；多处独立修改拿到各自 anchorId 后连续调用。查找排除已删除修订，删除历史用 doc_list_revisions。\n"
            + "注入正文里的修订标记 ⟦原:…⟧/⟦删:…⟧/⟦增:…⟧ 不是文档文字，keyword 不要带（误带时自动去掉）。")
    public String doc_find_text(
            @P("要查找的文本") String keyword,
            @P(value = "是否区分大小写，默认 false", required = false) Boolean matchCase
    ) {
        log.info("Tool: doc_find_text called keyword={}", LogSafe.chars(keyword));
        // 模型可能从注入正文整段照抄，带上 ⟦⟧ 修订标记；编辑器正文是最终文本，按最终文本找
        keyword = com.checkba.service.DocxPendingRevisionText.stripMarkers(keyword);
        try {
            // Updated to call 'find_text_locations' which returns detailed positions
            String raw = editorBridgeService.executeEditorCommand("find_text_locations", 
                    java.util.Map.of("keyword", keyword, "matchCase", matchCase != null ? matchCase : false));
            return withTrackedChanges(oneBasedMatchIndexes(raw));
        } catch (Exception e) {
            log.error("Failed to find text", e);
            return "Error: " + e.getMessage();
        }
    }

    /** Every read of the open document goes through this, so the model is told which words are not accepted yet. */
    private String withTrackedChanges(String raw) {
        return TrackedChangeNotes.annotate(raw, editorBridgeService::executeEditorCommand, projectFileService);
    }

    /**
     * worker 的 find_text_locations 返回 matchIndex: i（0 起）；模型面的 matchIndex 一律 1 基
     * （doc_replace_nth_match / doc_delete_match 两个工具已于 V3 删除，worker action 仍留给插件）。
     * 回给模型前加 1，模型看到的序号与 doc_find_text 描述里的「从 1 开始」一致。
     * 解析失败（error / 非 JSON）原样透传。
     */
    static String oneBasedMatchIndexes(String raw) {
        if (raw == null || !raw.contains("\"matchIndex\"")) return raw;
        try {
            com.fasterxml.jackson.databind.JsonNode root = EVIDENCE_JSON.readTree(raw);
            com.fasterxml.jackson.databind.JsonNode matches = root.get("matches");
            if (matches == null || !matches.isArray()) return raw;
            for (com.fasterxml.jackson.databind.JsonNode m : matches) {
                if (m instanceof com.fasterxml.jackson.databind.node.ObjectNode obj && obj.has("matchIndex") && obj.get("matchIndex").isInt()) {
                    obj.put("matchIndex", obj.get("matchIndex").asInt() + 1);
                }
            }
            return EVIDENCE_JSON.writeValueAsString(root);
        } catch (Exception e) {
            return raw;
        }
    }

    @ToolMeta(displayName = "查找替换", category = "document", fileEffect = "MODIFIED")
    @Tool("全文查找并替换，以修订模式进行（用户可审阅后接受或拒绝）。\n"
            + "何时用：仅在用户明确要求全文统一修改时使用；单处修改先 doc_find_text 核对上下文，再 doc_replace_at_anchor。\n"
            + "一次调用完成全文替换，不要因耗时长而重复调用。回执 replaced（已替换）、total（命中），cancelled=true 表示用户中途取消。查找以最终正文为准，排除已删除修订；replaceText 传空字符串即删除。\n"
            + REDLINE_GRANULARITY_NOTE)
    public String doc_find_replace(
            @P("要查找的文本") String findText,
            @P("替换为的文本") String replaceText,
            @P(value = "是否替换全部匹配项；不传即替换全部。只想改第一处必须显式传 false", required = false) Boolean replaceAll
    ) {
        log.info("Tool: doc_find_replace called find={}, replace={}", LogSafe.chars(findText), LogSafe.chars(replaceText));
        if (findText == null || findText.isEmpty() || replaceText == null) {
            return "Error: 缺少必填参数 findText/replaceText。请用命名参数重新调用，例如 doc_find_replace(findText=\"原文\", replaceText=\"新文\", replaceAll=true)。";
        }
        try {
            return editorBridgeService.executeEditorCommand("find_replace", 
                    java.util.Map.of(
                            "findText", findText, 
                            "replaceText", replaceText, 
                            "replaceAll", replaceAll != null ? replaceAll : true
                    ));
        } catch (Exception e) {
            log.error("Failed to find and replace", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "替换选区", category = "document", fileEffect = "MODIFIED")
    @Tool("替换当前选区（或光标位置）的文本内容。如果选区非空，则替换选区；如果只是光标，则插入文本。" +
          "已知目标的 anchorId 时改用 doc_replace_at_anchor；必须用本工具时传 expectedText（你以为选中的原文），" +
          "实际选区与之不符就拒绝执行，避免用户在你思考期间挪动选区后改错位置。" +
          REDLINE_GRANULARITY_NOTE)
    public String doc_replace_selection(
            @P("用于替换的文本内容") String text,
            @P(value = "你以为当前选中的原文；传了就先核对，选区已变则拒绝并报错", required = false) String expectedText
    ) {
        log.info("Tool: doc_replace_selection called text length={}, expectedText={}", text.length(), expectedText != null);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("text", text);
            // 核对放在 worker 一侧与替换同一条命令里完成，核对与改写之间没有空隙
            if (expectedText != null && !expectedText.isEmpty()) params.put("expectedText", expectedText);
            return withClearedCellNote(editorBridgeService.executeEditorCommand("replace_selection", params));
        } catch (Exception e) {
            log.error("Failed to replace selection", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== 插入和修改 ====================

    private static final java.util.regex.Pattern BLANK_LINE_RUN =
            java.util.regex.Pattern.compile("\n[ \t\u3000]*\n(?:[ \t\u3000]*\n)*");

    /**
     * 插入文本里每个换行都成一段：模型按 Markdown 习惯用空行隔段时，一篇文书插进来夹着几十个
     * 空段落（dev-board#2238，63 段里约 30 个空段）。连续空行收成一个分段，不产生空段落。
     */
    static String collapseBlankLines(String text) {
        return BLANK_LINE_RUN.matcher(text.replace("\r\n", "\n")).replaceAll("\n");
    }

    @ToolMeta(displayName = "插入文本", category = "document", fileEffect = "MODIFIED")
    @Tool("插入文本，以修订模式进行；默认插在光标处，给 anchorId 则插在该锚点前后。\n"
            + "何时用：在某句话前/后插入——先 doc_find_text 取 anchorId，再传 anchorId 与 position（before/after，默认 after），不必先 doc_select(target=anchor)。\n"
            + "新增一条条款/独立段落：传 newParagraph=true，text 成为锚点（或光标）所在段落之前/之后的新段落，沿用该段样式，一次调用完成；"
            + "回执给出新段落段号与前后相邻段落，可直接核对，不必另行回读。\n"
            + "不传 newParagraph 时 before/after 只是锚点文字边界，不会自动换段，text 里的实际换行符才会分段。")
    public String doc_insert_at_cursor(
            @P("要插入的文本内容；多段之间用实际换行符分隔，不能只靠 Markdown 标记") String text,
            @P(value = "doc_find_text 返回的 anchorId；给了就插在这个锚点的前面或后面，不给就插在当前光标处",
                    required = false) String anchorId,
            @P(value = "before 或 after（默认 after）：相对锚点；newParagraph=true 时相对锚点或光标所在段落",
                    required = false) String position,
            @P(value = "true = 作为独立新段落插在所在段落之前/之后（新增条款用它）", required = false)
                    Boolean newParagraph
    ) {
        log.info("Tool: doc_insert_at_cursor called, text length={}, anchor={}, position={}, newParagraph={}",
                text == null ? -1 : text.length(), LogSafe.id(anchorId), LogSafe.choice(position), newParagraph);
        if (text == null) {
            return "Error: 缺少必填参数 text。";
        }
        text = collapseBlankLines(text);
        try {
            if (Boolean.TRUE.equals(newParagraph)) {
                String to = normalizeInsertPosition(position);
                if (to == null) {
                    return "Error: position 只能是 before 或 after（收到：" + position + "）。";
                }
                // 一条 worker 命令完成「定位所在段落 → 分段 → 写入 → 沿用相邻段样式」，
                // 同一撤销组；不再走下面三步串（那条路只能落在锚点文字边界上）。
                java.util.Map<String, Object> params = new java.util.HashMap<>();
                params.put("text", text);
                params.put("newParagraph", to);
                if (anchorId != null && !anchorId.isBlank()) params.put("anchor", anchorId);
                return editorBridgeService.executeEditorCommand("insert_at_cursor", params);
            }
            if (anchorId != null && !anchorId.isBlank()) {
                String to = normalizeInsertPosition(position);
                if (to == null) {
                    return "Error: position 只能是 before 或 after（收到：" + position + "）。";
                }
                // 服务端把「选中锚点 → 收起到开头/结尾 → 光标处插入」三步串起来，与
                // doc_select（anchor / collapse）/ 本工具各自下发的命令逐字相同
                // （dev-board#1065 T-16）。任何一步失败即停，后面的步骤不再发。
                String selected = editorBridgeService.executeEditorCommand("set_selection",
                        java.util.Map.of("anchor", anchorId));
                String failed = insertStepFailure(selected, "第 1 步（按 anchorId 选中锚点，set_selection）");
                if (failed != null) return failed;
                String collapsed = editorBridgeService.executeEditorCommand("collapse_selection",
                        java.util.Map.of("to", "before".equals(to) ? "start" : "end"));
                failed = insertStepFailure(collapsed, "第 2 步（把光标收到锚点" + ("before".equals(to) ? "开头" : "结尾")
                        + "，collapse_selection）");
                if (failed != null) return failed;
                String inserted = editorBridgeService.executeEditorCommand("insert_at_cursor",
                        java.util.Map.of("text", text));
                failed = insertStepFailure(inserted, "第 3 步（插入文本，insert_at_cursor）");
                return failed != null ? failed : inserted;
            }
            return editorBridgeService.executeEditorCommand("insert_at_cursor", 
                    java.util.Map.of("text", text));
        } catch (Exception e) {
            log.error("Failed to insert at cursor", e);
            return "Error: " + e.getMessage();
        }
    }

    /** position 归一：空 = after；认 before/after（忽略大小写与首尾空白），其余返回 null。 */
    static String normalizeInsertPosition(String position) {
        if (position == null || position.isBlank()) return "after";
        String p = position.trim().toLowerCase(java.util.Locale.ROOT);
        return "before".equals(p) || "after".equals(p) ? p : null;
    }

    /**
     * 锚点插入某一步的桥回执是不是失败；是则返回给模型看的 {@code Error:} 文案（写明哪一步），否则 null。
     *
     * <p>编辑器启动中（EDITOR_BOOTING）原样透传：编排器靠那个码把这次当成「没执行、等一等重试同一步」，
     * 包一层 Error 前缀会让它当成普通失败计数（dev-board#1017）。其余失败带上桥回执里的 error 文案——
     * 超时/停止回执的「结局未知、不要原样重发」那句话就在里面。
     */
    static String insertStepFailure(String raw, String step) {
        if (EditorBridgeService.isEditorBootingOutput(raw) || EditorBridgeService.isNotExecutedOutput(raw)) {
            return raw;
        }
        try {
            workerJson(raw);
            return null;
        } catch (IllegalStateException e) {
            // 前两步只动了光标、没写字；第 3 步的超时回执本身会说明「可能已经写进去了」
            return "Error: " + step + "失败" + (step.startsWith("第 3 步") ? "" : "，没有插入任何内容")
                    + "：" + e.getMessage();
        }
    }

    /**
     * 段落号校验。
     *
     * <p><b>编辑器侧一律 0 基</b>：{@code office_thread.js} 的 get_paragraph /
     * modify_paragraph / select_paragraph 都是从 {@code i = 0} 起数、{@code i === idx} 命中，
     * {@code get_document_text} 返回的也是 {@code index: i}（0 起）。
     * 而 doc_get_paragraph / doc_modify_paragraph 的参数说明曾写「从 1 开始」——
     * 照着描述办事的模型会整体差一段，在修订模式下**改错条款**，用户还可能直接接受。
     *
     * <p>缺参同样不能放行：编辑器的 {@code Number(p.index) || 0} 会把 null／非数字
     * 静默当成第 0 段，于是「没给段落号」变成「改第一段」，无人察觉。
     */
    private static String rejectBadParagraphIndex(Integer paragraphIndex) {
        if (paragraphIndex == null) {
            return "Error: paragraphIndex is required. It is 0-based — use the `index` values returned by "
                    + "doc_get_document_text(startParagraph=…, maxParagraphs=…).";
        }
        if (paragraphIndex < 0) {
            return "Error: paragraphIndex must be >= 0 (0-based). Received: " + paragraphIndex;
        }
        return null;
    }

    @ToolMeta(displayName = "读取段落", category = "document")
    @Tool("获取文档中指定段落的文本内容。" +
          "只取一个已知编号的段落时用它；要连续读一段范围，用 doc_get_document_text(startParagraph, maxParagraphs) 一次取回。")
    public String doc_get_paragraph(
            @P("段落号（0 开始，用 doc_get_document_text 返回的 index）") Integer paragraphIndex
    ) {
        log.info("Tool: doc_get_paragraph called index={}", paragraphIndex);
        String rejected = rejectBadParagraphIndex(paragraphIndex);
        if (rejected != null) return rejected;
        try {
            return withTrackedChanges(editorBridgeService.executeEditorCommand("get_paragraph",
                    java.util.Map.of("index", paragraphIndex)));
        } catch (Exception e) {
            log.error("Failed to get paragraph", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "修改段落", category = "document", fileEffect = "MODIFIED")
    @Tool("整段重写：把指定段落的文本整体换成新文本，以修订模式进行，用户可以审阅后接受或拒绝。" +
          "只在整段重写时用；改一句用 doc_replace_at_anchor（先 doc_find_text 拿 anchorId）。" +
          REDLINE_GRANULARITY_NOTE)
    public String doc_modify_paragraph(
            @P("段落号（0 开始，用 doc_get_document_text 返回的 index）") Integer paragraphIndex,
            @P("新的段落文本") String newText
    ) {
        log.info("Tool: doc_modify_paragraph called index={}, new text length={}",
                paragraphIndex, newText == null ? -1 : newText.length());
        String rejected = rejectBadParagraphIndex(paragraphIndex);
        if (rejected != null) return rejected;
        if (newText == null) {
            return "Error: newText is required. To delete a paragraph's content pass an empty string explicitly.";
        }
        try {
            return editorBridgeService.executeEditorCommand("modify_paragraph", 
                    java.util.Map.of("index", paragraphIndex, "newText", newText));
        } catch (Exception e) {
            log.error("Failed to modify paragraph", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== 文档结构 ====================

    @ToolMeta(displayName = "获取文档大纲", category = "document")
    @Tool("获取文档的大纲结构，包括各级标题及其位置。" +
          "只想看结构（有哪些章节、标题在第几段）时用它，比 doc_get_document_text 读正文省得多；要看正文再用后者。" +
          "只认标题样式：合同的「第X条」多半不是标题样式，数条款、按条款定位用 doc_get_clauses。")
    public String doc_get_outline() {
        log.info("Tool: doc_get_outline called");
        try {
            return withTrackedChanges(editorBridgeService.executeEditorCommand("get_outline", null));
        } catch (Exception e) {
            log.error("Failed to get outline", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "标题下插入", category = "document", fileEffect = "MODIFIED")
    @Tool("在文档的指定标题下方插入新内容。修改将以修订模式进行。" +
          "按标题定位插入时用它，不必先挪光标再 doc_insert_at_cursor；要插在某句话前后则用 doc_find_text 定位。")
    public String doc_insert_under_heading(
            @P("标题文本，用于定位插入位置") String headingText,
            @P("要插入的内容") String content
    ) {
        log.info("Tool: doc_insert_under_heading called heading={}", LogSafe.chars(headingText));
        try {
            return editorBridgeService.executeEditorCommand("insert_under_heading", 
                    java.util.Map.of("headingText", headingText, "content", content));
        } catch (Exception e) {
            log.error("Failed to insert under heading", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== 导出 ====================

    /**
     * 导出 PDF 的体积上限（dev-board#1065 T-25）。字节经 base64 塞进 /editor-result 的 JSON 里回来，
     * Jackson 默认单个字符串上限 2000 万字符；12MB 的 PDF base64 后约 1600 万，留足余量。
     * 与前端 agentPdfExport.js 的 MAX_EXPORT_PDF_BYTES 同值。
     */
    static final long MAX_EXPORT_PDF_BYTES = 12L * 1024 * 1024;

    // 不声明 fileEffect（dev-board#1065 T-25）：编排器对没有 fileArg 的 doc_* 工具会把改动记在
    // 活跃文档头上，声明 ADDED 就会在改动卡片里说「合同.docx 是新建的」。新 PDF 的名字与 id 在返回值里，
    // 文件树由 refreshFiles 刷新。requiresHost = LOWA 与 doc_ 前缀链重复，写出来是为了让声明清单
    // （ToolDeclarationContractTest）一眼看得出它离不开桌面编辑器——字节是编辑器里的引擎导出来的。
    @ToolMeta(displayName = "导出为PDF", category = "document", refreshFiles = true,
            requiresHost = ToolMeta.Host.LOWA)
    @Tool("把编辑器里当前打开的文档导出为 PDF，存进项目、放在原文档所在文件夹，原文档不动。\n"
            + "导出的是编辑器此刻的内容（不必先保存），版面按当前显示方式（显示中的修订痕迹也会印出）；同名不覆盖，自动加序号。回执含新 PDF 的文件名与文件 ID，之后可用 pdf_* 工具处理。")
    public String doc_export_pdf(
            @P(value = "导出文件名（可选；默认与原文档同名，扩展名自动改为 .pdf）", required = false) String fileName
    ) {
        log.info("Tool: doc_export_pdf called fileName={}", LogSafe.chars(fileName));
        String raw;
        try {
            raw = editorBridgeService.executeEditorCommand("export_pdf", java.util.Map.of());
        } catch (Exception e) {
            log.error("Failed to export pdf", e);
            return "Error: 导出 PDF 失败：" + e.getMessage();
        }
        if (EditorBridgeService.isEditorBootingOutput(raw)) {
            return raw; // 编辑器还在启动：原样交给编排器，按「没执行、等一等重试同一步」处理
        }
        com.fasterxml.jackson.databind.JsonNode node;
        try {
            node = workerJson(raw);
        } catch (IllegalStateException e) {
            return "Error: 导出 PDF 失败：" + e.getMessage();
        }
        String base64 = node.path("base64").asText("");
        if (base64.isBlank()) {
            return "Error: 导出 PDF 失败：编辑器没有返回 PDF 内容。";
        }
        byte[] bytes;
        try {
            bytes = java.util.Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            return "Error: 导出 PDF 失败：编辑器返回的 PDF 内容无法解码。";
        }
        if (bytes.length == 0) {
            return "Error: 导出 PDF 失败：导出结果为空。";
        }
        if (bytes.length > MAX_EXPORT_PDF_BYTES) {
            return "Error: 导出的 PDF 超过 " + (MAX_EXPORT_PDF_BYTES / 1024 / 1024)
                    + "MB，无法经 AI 存进项目；请让用户用菜单「文件 → 导出为 PDF」另存。";
        }
        ProjectFile source = null;
        long sourceId = node.path("sourceFileId").asLong(0);
        if (sourceId > 0) {
            source = projectFileService.findFile(sourceId).orElse(null);
        }
        if (source == null || Boolean.TRUE.equals(source.getIsDeleted())) {
            return "Error: 导出 PDF 失败：找不到编辑器里这份文档对应的项目文件（可能是还没存进项目的新文档）。";
        }
        String denied = ToolFileGuard.rejectIfOutsideProject(source);
        if (denied != null) {
            return denied;
        }
        // 源文件带 AIGC 标识，导出的 PDF 也带（dev-board#3049）
        if (aigcLabels != null) {
            try {
                bytes = aigcLabels.carry(projectFileService.getFileBytes(source.getId()), org.springframework.util.StringUtils.getFilenameExtension(source.getName()), bytes, "pdf");
            } catch (java.io.IOException e) {
                log.warn("[AIGC] source of the exported pdf not readable: {}", e.getClass().getSimpleName());
            }
        }
        String name = exportPdfName(fileName, source.getName());
        java.nio.file.Path temp = null;
        ProjectFile created = null;
        try {
            java.nio.file.Path projectRoot = storageResolver.projectRoot(source.getProjectId());
            java.nio.file.Files.createDirectories(projectRoot);
            temp = projectRoot.resolve(".export-pdf-" + System.nanoTime() + ".pdf");
            java.nio.file.Files.write(temp, bytes);
            created = projectFileService.createFile(
                    source.getProjectId(), source.getParentId(), name, "pdf",
                    (long) bytes.length, null,
                    "project_" + source.getProjectId() + "_ai_" + System.currentTimeMillis(),
                    AGENT_USER_ID, ProjectFileService.ConflictPolicy.RENAME);
            if (ddOriginalGuard != null) ddOriginalGuard.requireMutableTree(created);
            java.nio.file.Path target = storageResolver.resolve(created.getFilePath());
            java.nio.file.Files.createDirectories(target.getParent());
            java.nio.file.Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            temp = null;
            created.setFileSize((long) bytes.length);
            projectFileRepository.save(created);
            return GeneratedFileLocation.createdResult(created, String.format("已把『%s』导出为 PDF『%s』（文件 ID: %d，%d KB），放在原文档所在的文件夹；原文档没有改动。",
                    source.getName(), created.getName(), created.getId(), Math.max(1, bytes.length / 1024)));
        } catch (Exception e) {
            log.error("Failed to save exported pdf: {}", LogSafe.chars(name), e);
            // temp 还在 = 字节没搬进位：刚登记的那一行只有占位内容，一起撤掉
            if (created != null && temp != null) NewFileFailure.discard(projectFileService, created, AGENT_USER_ID);
            return NewFileFailure.outOfSpace(e) ? NewFileFailure.error(e)
                    : "Error: 导出 PDF 失败：保存到项目时出错：" + NewFileFailure.detail(e);
        } finally {
            if (temp != null) {
                try {
                    java.nio.file.Files.deleteIfExists(temp);
                } catch (Exception ignore) {
                    log.warn("清理临时文件失败: {}", LogSafe.chars(temp));
                }
            }
        }
    }

    /** 导出文件名：模型给了就用（抹掉路径分隔符、补 .pdf），否则取原文档名换扩展名。 */
    static String exportPdfName(String requested, String sourceName) {
        String base = requested != null && !requested.isBlank() ? requested.trim() : sourceName;
        if (base == null || base.isBlank()) base = "document";
        base = base.replace('/', '_').replace('\\', '_').trim();
        if (base.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) return base;
        int dot = base.lastIndexOf('.');
        if ((requested == null || requested.isBlank()) && dot > 0) base = base.substring(0, dot);
        return base + ".pdf";
    }

    // ==================== 智能搜索 ====================

    // ==================== 拟人式原语（嵌入式 LibreOffice 编辑器） ====================
    // 设计文档：docs/AI_EDITOR_PRIMITIVES.md。工作循环：看 → 找 → 选 → 改 → 验。
    // 定位一律使用 doc_find_text 返回的 anchorId（书签锚点，随文档编辑自动跟随），
    // 禁止使用整数字符偏移（跨富文本必然错位）。

    @ToolMeta(displayName = "通读文档", category = "document")
    @Tool("【看】分段读取文档正文，返回带编号的段落列表，是了解文档内容的首选工具。\n"
            + "每段含 index（0 起）、text 和 numbering（{available, label, level, hasLabel}）；自动编号的可见前缀（如「第一条」「一、」「1.1」）在 numbering.label，不在 text 里。\n"
            + "表格不占段号：本页范围内的表格只在 tables 里标出位置（beforeParagraph=紧跟在表格后面那一段的 index）、表名、行列数和首行 firstRow；要表格内容用 more 给的 doc_table_read 读。\n"
            + "文档长时分页：truncated=true 时用 nextStartParagraph 继续读。多段或结构性修改后，最后一次修改结束须回读改动范围及相邻段落，核对标题分段、编号和句意，再交付。")
    public String doc_get_document_text(
            @P(value = "起始段落号（0 开始，默认 0）", required = false) Integer startParagraph,
            @P(value = "最多返回的段落数（默认 200）", required = false) Integer maxParagraphs
    ) {
        log.info("Tool: doc_get_document_text called start={}, max={}", startParagraph, maxParagraphs);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (startParagraph != null) params.put("startParagraph", startParagraph);
            if (maxParagraphs != null) params.put("maxParagraphs", maxParagraphs);
            return withTrackedChanges(editorBridgeService.executeEditorCommand("get_document_text", params));
        } catch (Exception e) {
            log.error("Failed to get document text", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "识别合同条款", category = "document")
    @Tool("【看】识别合同/协议的条款结构，返回编号、标题、段落范围和是否自动编号。\n"
            + "何时用：统计条款数、按条款定位或整条改格式前必须先用本工具，不要把段落数/行数当条款数。同时识别手打编号与自动编号（第X条、第X章、一、、（一）、1.），每条给 startParagraph~endParagraph。\n"
            + "目录最多 300 条，totalClauseCount 为完整数量；truncated=true 时用 nextStartParagraph 续读。拿到范围后用 doc_get_document_text(startParagraph) 精读某条，或把 startParagraph/endParagraph 传给 doc_format_selection / doc_set_paragraph_format 批量改格式。")
    public String doc_get_clauses() {
        log.info("Tool: doc_get_clauses called");
        try {
            return withTrackedChanges(editorBridgeService.executeEditorCommand("get_clauses", null));
        } catch (Exception e) {
            log.error("Failed to get clauses", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "查看光标位置", category = "document")
    @Tool("【看】查看当前光标/选区周围的文本（选中内容、前后文、所在段落）。在插入或格式化之前先确认光标位置。")
    public String doc_get_cursor_context() {
        log.info("Tool: doc_get_cursor_context called");
        try {
            return withTrackedChanges(editorBridgeService.executeEditorCommand("get_cursor_context", null));
        } catch (Exception e) {
            log.error("Failed to get cursor context", e);
            return "Error: " + e.getMessage();
        }
    }

    // 只宣告编辑器真的实现了的 goto 两种：office_thread.js 的 goto() 只处理 start/end，
    // paragraph/bookmark/line 一律返回 "goto type not supported yet"。
    // 描述里挂着做不到的能力 = 模型反复往死路上撞、白烧步数预算。
    @ToolMeta(displayName = "选中定位", category = "document", access = ToolMeta.Access.READ)
    @Tool("选中文档中的一处并滚动到该处高亮，或移动光标；只动视图、不改内容。target 取值：\n"
          + "start/end 光标移到文档开头/结尾；anchor 选中 doc_find_text 返回的匹配（需 anchorId）；"
          + "paragraph 选中第 index 段（0 开始），传 endIndex 则选中 [index, endIndex] 连续多段；"
          + "collapse_start/collapse_end 把光标落到当前选区的开头/结尾（取消选中）。\n"
          + "选中后可接 doc_replace_selection / doc_delete_selection / doc_format_selection。"
          + "在某句话之前/之后插入文本不必先选中，直接 doc_insert_at_cursor(text, anchorId, position)。")
    public String doc_select(
            @P("start / end / anchor / paragraph / collapse_start / collapse_end") String target,
            @P(value = "doc_find_text 返回的 anchorId，仅 target=anchor 用", required = false) String anchorId,
            @P(value = "段落号（0 开始），仅 target=paragraph 用", required = false) Integer index,
            @P(value = "结束段落号（0 开始，可选），仅 target=paragraph 用", required = false) Integer endIndex
    ) {
        log.info("Tool: doc_select called target={}, anchor={}, index={}, endIndex={}", LogSafe.choice(target), LogSafe.id(anchorId), index, endIndex);
        String t = target == null ? "" : target.trim().toLowerCase(java.util.Locale.ROOT);
        try {
            switch (t) {
                case "start", "end" -> {
                    return editorBridgeService.executeEditorCommand("goto",
                            java.util.Map.of("type", t, "target", ""));
                }
                case "anchor" -> {
                    if (anchorId == null || anchorId.isBlank()) {
                        return "Error: target=anchor 需要 anchorId 参数（来自 doc_find_text）";
                    }
                    return editorBridgeService.executeEditorCommand("set_selection", java.util.Map.of("anchor", anchorId));
                }
                case "paragraph" -> {
                    java.util.Map<String, Object> params = new java.util.HashMap<>();
                    params.put("index", index != null ? index : 0);
                    if (endIndex != null) params.put("endIndex", endIndex);
                    return editorBridgeService.executeEditorCommand("select_paragraph", params);
                }
                case "collapse_start", "collapse_end" -> {
                    return editorBridgeService.executeEditorCommand("collapse_selection",
                            java.util.Map.of("to", t.endsWith("start") ? "start" : "end"));
                }
                default -> {
                    return "Error: target 须为 start / end / anchor / paragraph / collapse_start / collapse_end";
                }
            }
        } catch (Exception e) {
            log.error("Failed to select", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "锚点替换", category = "document", fileEffect = "MODIFIED")
    @Tool("【改】把 anchorId 对应的匹配文本替换为 newText，以修订模式进行，锚点外文字不变。\n"
            + "何时用：doc_find_text 取得 anchorId 并核对上下文后的精准替换。执行前自动核对锚点原文，变了或失效则拒绝，须重新查找，不能用全文替换绕过；多处独立替换同一轮连续调用。\n"
            + "newText 只放 matches[].text 被替换范围的新文本；contextBefore/contextAfter 和 paragraph 仅供定位，不要拼入。空字符串即删除。整段重写先查完整原段取整段锚点，或用 doc_modify_paragraph。\n"
            + "回执含 paragraphAfterEdit（最多 200 字）；paragraphAfterEditTruncated=true 时用 doc_get_paragraph 回读完整段落，未截断时核对回执即可，不必先 doc_select(target=anchor)。\n"
            + REDLINE_GRANULARITY_NOTE)
    public String doc_replace_at_anchor(
            @P("doc_find_text 返回的 anchorId") String anchorId,
            @P("仅替换该锚点 matches[].text 的新文本；不要拼回锚点外的周边文字，空字符串表示删除该匹配") String newText
    ) {
        log.info("Tool: doc_replace_at_anchor called anchor={}", LogSafe.id(anchorId));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("anchor", anchorId != null ? anchorId : "");
            params.put("newText", newText != null ? newText : "");
            return withEmptyParagraphNote(editorBridgeService.executeEditorCommand("replace_at_position", params));
        } catch (Exception e) {
            log.error("Failed to replace at anchor", e);
            return "Error: " + e.getMessage();
        }
    }

    /**
     * 整段删除后修订模式只标删文字、段落标记保留成空段落；模型曾因此反复找/选/替换空段落，
     * 空转 13–42 轮（g16「删除第三条」）。回执为空段落时明确告知这是完成状态。
     * 清空的是表格里的一格时说的是另一句：整行还在（dev-board#3097，AI 只划掉品名就说整行已删）。
     */
    static String withEmptyParagraphNote(String result) {
        if (result == null || !result.contains("\"paragraphAfterEdit\":\"\"")) return result;
        if (result.contains(TABLE_CELL_KEY)) return withClearedCellNote(result);
        int end = result.lastIndexOf('}');
        if (end < 0) return result;
        return result.substring(0, end)
                + ",\"note\":\"整段文字已标删。修订模式下段落标记保留为一个空段落，这是正常结果、没有工具能单独删除它；不要再查找、选中或替换空段落，直接向用户汇报完成。\"}";
    }

    private static final String TABLE_CELL_KEY = "\"tableCell\":{";

    /** 编辑器回执带 tableCell 且该段已空：只清空了表格的一格，不许当成整行已删。其他回执原样返回。 */
    static String withClearedCellNote(String result) {
        if (result == null || !result.contains("\"paragraphAfterEdit\":\"\"") || !result.contains(TABLE_CELL_KEY)) return result;
        int end = result.lastIndexOf('}');
        if (end < 0) return result;
        return result.substring(0, end)
                + ",\"note\":\"只清空了表格里 tableCell 这一格的文字，整行还在，同一行其他格没有动。用户要删的是整行时还没有完成："
                + "接着用 doc_table_delete(axis=row, target=tableCell.row, tableIndex=tableCell.tableIndex) 删整行（会先请用户确认）；"
                + "用户只要清空这一格时，如实说只清空了这一格，不要说整行已删。\"}";
    }

    @ToolMeta(displayName = "删除选区", category = "document", fileEffect = "MODIFIED", access = ToolMeta.Access.WRITE)
    @Tool("【改】删除当前选中的文本（以修订模式）。先用 doc_select(target=anchor|paragraph) 选中要删的内容。没有选区时会报错。")
    public String doc_delete_selection() {
        log.info("Tool: doc_delete_selection called");
        try {
            return withClearedCellNote(editorBridgeService.executeEditorCommand("delete_selection", null));
        } catch (Exception e) {
            log.error("Failed to delete selection", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置文字格式", category = "document", fileEffect = "MODIFIED")
    @Tool("【格式】设置字符格式：加粗/斜体/下划线/删除线/高亮/字色/字号/中西文字体。只传需要改的参数。" +
          "可先选中文本（doc_select），也可直接传 startParagraph（及可选 endParagraph）对整段或连续多段批量设字符格式（会自动覆盖段内原有的 run 级直接格式）。" +
          "常见中文字号对应磅值：初号=42、小初=36、一号=26、小一=24、二号=22、小二=18、三号=16、小三=15、四号=14、小四=12、五号=10.5、小五=9。" +
          "中西文字体分设时传 fontNameAsian（如 宋体/仿宋_GB2312/楷体_GB2312/黑体）与 fontNameWestern（如 Times New Roman/Arial）。" +
          "下划线：underline=true/false，或用 underlineStyle 指定 single/double/dotted/dashed/wave/bold/none。" +
          "高亮支持 yellow/green/cyan/magenta/red/blue/gray/none 或 #RRGGBB；none 取消高亮。")
    public String doc_format_selection(
            @P(value = "加粗 true/false，不改则不传", required = false) Boolean bold,
            @P(value = "斜体 true/false，不改则不传", required = false) Boolean italic,
            @P(value = "下划线 true/false，不改则不传", required = false) Boolean underline,
            @P(value = "删除线 true/false，不改则不传", required = false) Boolean strikeout,
            @P(value = "高亮颜色：yellow/green/cyan/magenta/red/blue/gray/none 或 #RRGGBB，不改则不传", required = false) String highlight,
            @P(value = "文字颜色：#RRGGBB 或 auto，不改则不传", required = false) String color,
            @P(value = "字号（磅，如 小四=12、五号=10.5、四号=14、小三=15、三号=16、小二=18、二号=22），不改则不传", required = false) Double fontSize,
            @P(value = "字体名（中西文一起改），不改则不传", required = false) String fontName,
            @P(value = "中文字体名（只改中文，如 宋体、仿宋_GB2312、楷体_GB2312、黑体；与 fontName 同给时以它为准），不改则不传", required = false) String fontNameAsian,
            @P(value = "西文字体名（只改西文与数字，如 Times New Roman、Arial、Calibri），不改则不传", required = false) String fontNameWestern,
            @P(value = "下划线线型（single/double/dotted/dashed/wave/bold/none；传了优先于 underline），不改则不传", required = false) String underlineStyle,
            @P(value = "起始段落号（0 开始，可选；传入则无需预先选中，直接对该段或 startParagraph..endParagraph 范围设格式）", required = false) Integer startParagraph,
            @P(value = "结束段落号（0 开始，可选；缺省等于 startParagraph）", required = false) Integer endParagraph
    ) {
        log.info("Tool: doc_format_selection called startParagraph={}, endParagraph={}", startParagraph, endParagraph);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (bold != null) params.put("bold", bold);
            if (italic != null) params.put("italic", italic);
            if (underline != null) params.put("underline", underline);
            if (underlineStyle != null && !underlineStyle.isEmpty()) params.put("underlineStyle", underlineStyle);
            if (strikeout != null) params.put("strikeout", strikeout);
            if (highlight != null && !highlight.isEmpty()) params.put("highlight", highlight);
            if (color != null && !color.isEmpty()) params.put("color", color);
            if (fontSize != null) params.put("fontSize", fontSize);
            if (fontName != null && !fontName.isEmpty()) params.put("fontName", fontName);
            if (fontNameAsian != null && !fontNameAsian.isEmpty()) params.put("fontNameAsian", fontNameAsian);
            if (fontNameWestern != null && !fontNameWestern.isEmpty()) params.put("fontNameWestern", fontNameWestern);
            if (startParagraph != null) params.put("startParagraph", startParagraph);
            if (endParagraph != null) params.put("endParagraph", endParagraph);
            return editorBridgeService.executeEditorCommand("format_selection", params);
        } catch (Exception e) {
            log.error("Failed to format selection", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置段落格式", category = "document", fileEffect = "MODIFIED")
    @Tool("【格式】设置当前选区所在段落或指定段落范围（startParagraph..endParagraph）的段落格式：对齐、标题级别、行距、段前段后间距、缩进。只传需要改的参数。" +
          "可先选中段落，也可直接传 startParagraph（及可选 endParagraph）一次批量设置多段。" +
          "headingLevel: 1-9 设为对应级别标题，0 恢复正文。alignment: left/right/center/justify。" +
          "行距 lineSpacingMode: single(单倍)/1.5(1.5倍)/double(2倍) 直接传；multiple 或 proportional 配 lineSpacingValue（支持传百分比 125/150 或倍数 1.25/1.5）；" +
          "atLeast（最小值）/exactly（固定值，如 20 磅、22 磅）配 lineSpacingValue=磅数。" +
          "段前段后：spaceBeforePt/spaceAfterPt 按磅设（如 6、12、18），或 spaceBeforeLines/spaceAfterLines 按行设（如 0.5、1）。" +
          "缩进：firstLineIndentChars 首行缩进字符数（中文合同常用 2；传 0 取消首行缩进并顶格，按段落当前中文字号精算），" +
          "firstLineIndentPt 首行缩进磅数，leftIndentChars 左缩进字符数，leftIndentPt/rightIndentPt 左右缩进磅数。")
    public String doc_set_paragraph_format(
            @P(value = "对齐：left/right/center/justify，不改则不传", required = false) String alignment,
            @P(value = "标题级别：1-9 为标题，0 恢复正文，不改则不传", required = false) Integer headingLevel,
            @P(value = "行距模式：single/1.5/double/multiple/proportional/atLeast/exactly，不改则不传", required = false) String lineSpacingMode,
            @P("行距值：proportional/multiple 时为百分比(如 150)或倍数(如 1.5)，atLeast/exactly 时为磅数(如 20)") Double lineSpacingValue,
            @P(value = "段前间距（磅），不改则不传", required = false) Double spaceBeforePt,
            @P(value = "段后间距（磅），不改则不传", required = false) Double spaceAfterPt,
            @P(value = "首行缩进（字符数，如 2；传 0 取消缩进顶格），不改则不传", required = false) Double firstLineIndentChars,
            @P(value = "左缩进（磅），不改则不传", required = false) Double leftIndentPt,
            @P(value = "右缩进（磅），不改则不传", required = false) Double rightIndentPt,
            @P(value = "首行缩进（磅；传 0 取消缩进），不改则不传", required = false) Double firstLineIndentPt,
            @P(value = "左缩进（字符数，如 2），不改则不传", required = false) Double leftIndentChars,
            @P(value = "段前间距（行数，如 0.5 或 1），不改则不传", required = false) Double spaceBeforeLines,
            @P(value = "段后间距（行数，如 0.5 或 1），不改则不传", required = false) Double spaceAfterLines,
            @P(value = "起始段落号（0 开始，可选；传入则直接对该段或 startParagraph..endParagraph 范围设段落格式）", required = false) Integer startParagraph,
            @P(value = "结束段落号（0 开始，可选；缺省等于 startParagraph）", required = false) Integer endParagraph
    ) {
        log.info("Tool: doc_set_paragraph_format called alignment={}, headingLevel={}, lineSpacing={}/{}, range={}..{}",
                LogSafe.choice(alignment), headingLevel, LogSafe.choice(lineSpacingMode), lineSpacingValue, startParagraph, endParagraph);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (alignment != null && !alignment.isEmpty()) params.put("alignment", alignment);
            if (headingLevel != null) params.put("headingLevel", headingLevel);
            if (lineSpacingMode != null && !lineSpacingMode.isEmpty()) params.put("lineSpacingMode", lineSpacingMode);
            if (lineSpacingValue != null) params.put("lineSpacingValue", lineSpacingValue);
            if (spaceBeforePt != null) params.put("spaceBeforePt", spaceBeforePt);
            if (spaceBeforeLines != null) params.put("spaceBeforeLines", spaceBeforeLines);
            if (spaceAfterPt != null) params.put("spaceAfterPt", spaceAfterPt);
            if (spaceAfterLines != null) params.put("spaceAfterLines", spaceAfterLines);
            if (firstLineIndentChars != null) params.put("firstLineIndentChars", firstLineIndentChars);
            if (firstLineIndentPt != null) params.put("firstLineIndentPt", firstLineIndentPt);
            if (leftIndentChars != null) params.put("leftIndentChars", leftIndentChars);
            if (leftIndentPt != null) params.put("leftIndentPt", leftIndentPt);
            if (rightIndentPt != null) params.put("rightIndentPt", rightIndentPt);
            if (startParagraph != null) params.put("startParagraph", startParagraph);
            if (endParagraph != null) params.put("endParagraph", endParagraph);
            return editorBridgeService.executeEditorCommand("set_paragraph_format", params);
        } catch (Exception e) {
            log.error("Failed to set paragraph format", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置编号", category = "document", fileEffect = "MODIFIED")
    @Tool("【格式】给当前选区所在段落设置自动编号或项目符号（先用 doc_select(target=paragraph) 选中段落，传 endIndex 可跨多段）。" +
          "preset: bullet(•)/decimal(1. 2. 3.)/chinese(一、二、)/clause(第一条、第二条)/paren_chinese(（一）（二）)/multilevel(多级编号 1. → 1.1 → 1.1.1)/none(清除自动编号和项目符号)。" +
          "用户要求普通段落或去掉项目符号时用 none；只改字号、居中或 headingLevel=0 不会清除列表。" +
          "要把图注改成普通居中段落：先选中该段设 preset=none，再用 doc_set_paragraph_format 设 headingLevel=0、alignment=center。" +
          "完成后用 doc_get_formatting 读回 paragraph.isNumbered=false 核验，不得只凭命令已发送就宣称完成。" +
          "level: 编号层级 1-9，默认 1；multilevel 配合不同 level 形成 1.1、1.1.1 结构。")
    public String doc_set_numbering(
            @P("编号类型：bullet/decimal/chinese/clause/paren_chinese/multilevel/none") String preset,
            @P(value = "编号层级 1-9，默认 1", required = false) Integer level
    ) {
        log.info("Tool: doc_set_numbering called preset={}, level={}", LogSafe.choice(preset), level);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (preset != null && !preset.isEmpty()) params.put("preset", preset);
            if (level != null) params.put("level", level);
            return editorBridgeService.executeEditorCommand("set_numbering", params);
        } catch (Exception e) {
            log.error("Failed to set numbering", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置表格格式", category = "document", fileEffect = "MODIFIED")
    @Tool("【格式】设置光标所在表格的格式（先把光标点进表格，或传 tableIndex 指定第 N 张表，0 开始）。" +
          "applyStandard=true 一键套标准表格式（Grid 实线 1.5 磅边框、10 号字、首行加粗居中、单元格垂直居中、数字居右）。" +
          "也可单独设：borderWidthPt 边框磅数、fontSizePt 表格字号、firstRowBold 首行加粗、" +
          "cellVerticalAlign(top/center/bottom) 单元格垂直对齐、" +
          "rowHeightPt 行高磅数（rowHeightRule: min=最小值默认/exact=固定值）。" +
          "边框细分：borderColor(#RRGGBB) / borderStyle(single/double/dashed) / outsideBorderWidthPt 外框 / insideBorderWidthPt 内框；" +
          "headerFill 表头底纹(#RRGGBB 或 none)、repeatHeader 跨页重复表头。" +
          "【做不到】本编辑器引擎不支持按列设宽，没有任何参数能改列宽；用户要调列宽时直接告诉他这一点，" +
          "不要试图用其他工具绕（插入新表、整表重写都改不了列宽）。")
    public String doc_format_table(
            @P("一键套标准表格式 true/false") Boolean applyStandard,
            @P(value = "边框线宽（磅，如 1.5），不改则不传", required = false) Double borderWidthPt,
            @P(value = "表格字号（磅），不改则不传", required = false) Double fontSizePt,
            @P(value = "首行加粗 true/false，不改则不传", required = false) Boolean firstRowBold,
            @P(value = "单元格垂直对齐：top/center/bottom，不改则不传", required = false) String cellVerticalAlign,
            @P("【已弃用，本引擎做不到，传了也不会生效】列宽百分比") String columnWidthsPercent,
            @P(value = "行高（磅），不改则不传", required = false) Double rowHeightPt,
            @P(value = "行高规则：min(最小值,默认)/exact(固定值)", required = false) String rowHeightRule,
            @P(value = "表格序号（0 开始），不传则用光标所在表格", required = false) Integer tableIndex,
            @P(value = "边框颜色 #RRGGBB，不改则不传", required = false) String borderColor,
            @P(value = "边框线型：single/double/dashed，不改则不传", required = false) String borderStyle,
            @P(value = "外框线宽（磅），不改则不传", required = false) Double outsideBorderWidthPt,
            @P(value = "内框线宽（磅），不改则不传", required = false) Double insideBorderWidthPt,
            @P(value = "表头底纹：#RRGGBB 或 none 清除，不改则不传", required = false) String headerFill,
            @P(value = "跨页重复表头 true/false，不改则不传", required = false) Boolean repeatHeader,
            @P("【已弃用，本引擎做不到，传了也不会生效】列宽厘米") String columnWidthsCm
    ) {
        log.info("Tool: doc_format_table called standard={}, border={}, tableIndex={}", applyStandard, borderWidthPt, tableIndex);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (applyStandard != null) params.put("applyStandard", applyStandard);
            if (borderWidthPt != null) params.put("borderWidthPt", borderWidthPt);
            if (fontSizePt != null) params.put("fontSizePt", fontSizePt);
            if (firstRowBold != null) params.put("firstRowBold", firstRowBold);
            if (cellVerticalAlign != null && !cellVerticalAlign.isEmpty()) params.put("cellVerticalAlign", cellVerticalAlign);
            if (rowHeightPt != null) params.put("rowHeightPt", rowHeightPt);
            if (rowHeightRule != null && !rowHeightRule.isEmpty()) params.put("rowHeightRule", rowHeightRule);
            if (tableIndex != null) params.put("tableIndex", tableIndex);
            if (borderColor != null && !borderColor.isEmpty()) params.put("borderColor", borderColor);
            if (borderStyle != null && !borderStyle.isEmpty()) params.put("borderStyle", borderStyle);
            if (outsideBorderWidthPt != null) params.put("outsideBorderWidthPt", outsideBorderWidthPt);
            if (insideBorderWidthPt != null) params.put("insideBorderWidthPt", insideBorderWidthPt);
            if (headerFill != null && !headerFill.isEmpty()) params.put("headerFill", headerFill);
            if (repeatHeader != null) params.put("repeatHeader", repeatHeader);

            // 列宽在后端就地拒绝，一个字节都不下发（dev-board#807，审计 B-07）。
            // 本引擎的 WASM 桥没注册 TableColumnSeparator，worker 侧读回再设回同样抛
            // unregistered UNO type（doc-editor.md e2e 组 29 实锤），是条死路。
            // 更要命的是 worker 的执行顺序：边框/字号/首行加粗/垂直对齐**先落到文档上**，
            // 列宽最后才抛错，而那条错误分支 return {success:false} 里**没有 applied**——
            // 模型被告知整条命令失败，转头重试或换手段，于是同一张表被格式化两三遍。
            boolean askedColumnWidths = (columnWidthsPercent != null && !columnWidthsPercent.isEmpty())
                    || (columnWidthsCm != null && !columnWidthsCm.isEmpty());
            if (params.isEmpty()) {
                return askedColumnWidths
                        ? "Error: " + COLUMN_WIDTH_UNSUPPORTED
                        : "Error: 没有给出任何格式参数。至少传一项（applyStandard / borderWidthPt / fontSizePt / "
                                + "firstRowBold / cellVerticalAlign / rowHeightPt / headerFill / repeatHeader）。";
            }
            String raw = editorBridgeService.executeEditorCommand("format_table", params);
            return annotateFormatTableResult(raw, params.keySet(), askedColumnWidths);
        } catch (Exception e) {
            log.error("Failed to format table", e);
            return "Error: " + e.getMessage();
        }
    }

    /** 按列设宽在本引擎上的统一说法。改文案时连 @Tool 描述里那句「做不到」一起改。 */
    static final String COLUMN_WIDTH_UNSUPPORTED =
            "本编辑器引擎不支持按列设宽（TableColumnSeparator 未在 WASM 桥注册），"
                    + "columnWidthsPercent / columnWidthsCm 已被忽略，没有下发给编辑器。"
                    + "不要换别的工具再试一次——没有任何工具能改列宽；"
                    + "请如实告诉用户这一项做不到，需要他用 Word 打开后手工调整。";

    /**
     * 给 format_table 的原始返回补上「哪些已经生效」这一层（审计 B-07）。
     *
     * <p>worker 失败时只回一句 message，不回 applied——已经落到文档上的边框/字号就此
     * 对模型不可见。后端拿不回那份清单（worker 没给），能做的是<b>把本次请求了哪些项说清楚</b>，
     * 并明确禁止整条重发：整条重发会把已生效的那几项再做一遍（重复格式化），
     * 而这正是这条审计条目里真实发生过的事。
     */
    private String annotateFormatTableResult(String raw, java.util.Set<String> requested,
                                             boolean askedColumnWidths) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        StringBuilder sb = new StringBuilder(raw);
        if (askedColumnWidths) {
            sb.append("\n注意：").append(COLUMN_WIDTH_UNSUPPORTED);
        }
        String compact = raw.replace(" ", "").replace("\t", "");
        boolean failed = compact.contains("\"success\":false")
                || compact.startsWith("{\"error\"")
                || raw.stripLeading().startsWith("Error")
                || raw.stripLeading().startsWith("错误");
        if (failed && requested.size() > 1) {
            sb.append("\n本次请求的格式项：").append(String.join("、", requested))
                    .append("。编辑器按 边框 → 表头底纹 → 重复表头 → 字号/垂直对齐/首行加粗 → 行高 的顺序执行，"
                            + "报错之前的几项**很可能已经落到文档上了，且不会回滚**。"
                            + "请先用 doc_get_formatting 读回核对，只重发确实没生效的那几项；"
                            + "不要整条命令重发——那会把已生效的项再做一遍。");
        }
        return sb.toString();
    }

    @ToolMeta(displayName = "插入表格", category = "document", fileEffect = "MODIFIED")
    @Tool("【插入】在光标处插入一张表格，自动套标准表格式（Grid 1.5 磅边框、10 号字、首行加粗居中、数字居右）。" +
          "rowsJson 是 JSON 二维数组，如 [[\"项目\",\"金额\"],[\"咨询费\",\"10000\"]]，第一行默认为表头。")
    public String doc_insert_table(
            @P("表格内容，JSON 二维字符串数组，第一行为表头") String rowsJson,
            @P(value = "第一行是否表头，默认 true", required = false) Boolean headerRow
    ) {
        log.info("Tool: doc_insert_table called, json length={}", rowsJson != null ? rowsJson.length() : 0);
        if (rowsJson == null || rowsJson.isBlank()) {
            return "Error: 缺少 rowsJson 参数（JSON 二维数组）";
        }
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            java.util.List<java.util.List<String>> rows = mapper.readValue(
                    rowsJson, new com.fasterxml.jackson.core.type.TypeReference<java.util.List<java.util.List<String>>>() {});
            if (rows.isEmpty() || rows.get(0).isEmpty()) {
                return "Error: rowsJson 不能为空表";
            }
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("rows", rows);
            params.put("headerRow", headerRow == null || headerRow);
            return editorBridgeService.executeEditorCommand("insert_table", params);
        } catch (com.fasterxml.jackson.core.JacksonException je) {
            return "Error: rowsJson 不是合法的 JSON 二维数组: " + je.getOriginalMessage();
        } catch (Exception e) {
            log.error("Failed to insert table", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "读取表格", category = "document")
    @Tool("【看/表格】把文档里的一张表读成二维数组（行列数 + 每格文本），改表格前必须先用它看清现状。" +
          "定位：tableIndex 第几张表（0 开始），或 tableName 表名；都不传则用光标所在表格。" +
          "返回的 cells 按行给出，行号从 1 开始、列号从 A 开始（左上角是 A1），" +
          "doc_table_set_cell 的 cell 参数就用这套坐标。表里有合并/拆分单元格时返回 note 说明；" +
          "mergedAcross 是横着合并过的行号（这些行格子更少，列字母会往前挪），mergedDown 是竖着合并的格（从哪一行起、占几行）。")
    public String doc_table_read(
            @P(value = "表格序号（0 开始），不传则用光标所在表格", required = false) Integer tableIndex,
            @P("表名（如 Table1），一般不用传") String tableName,
            @P(value = "最多读多少行，默认 200", required = false) Integer maxRows,
            @P(value = "最多读多少列，默认 30", required = false) Integer maxCols
    ) {
        log.info("Tool: doc_table_read called tableIndex={}, tableName={}", tableIndex, LogSafe.chars(tableName));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (tableIndex != null) params.put("tableIndex", tableIndex);
            if (tableName != null && !tableName.isEmpty()) params.put("tableName", tableName);
            if (maxRows != null) params.put("maxRows", maxRows);
            if (maxCols != null) params.put("maxCols", maxCols);
            return withTrackedChanges(editorBridgeService.executeEditorCommand("table_read", params));
        } catch (Exception e) {
            log.error("Failed to read table", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "修改单元格", category = "document", fileEffect = "MODIFIED")
    @Tool("【改/表格】改表格里一个单元格的文本（整格替换）。先用 doc_table_read 看清表格坐标再改。" +
          "cell 用 '列字母+行号'，如 B2 = 第 2 列第 2 行；text 是这一格的新内容（不带公式、不含换行）。" +
          "修订模式下只有真正变动的字符会落成修订，不是整格删了重打。" +
          "定位：tableIndex 第几张表（0 开始），不传则用光标所在表格。")
    public String doc_table_set_cell(
            @P("单元格坐标，如 B2（列字母 + 行号，行号 1 开始）") String cell,
            @P("该单元格的新文本") String text,
            @P(value = "表格序号（0 开始），不传则用光标所在表格", required = false) Integer tableIndex,
            @P("表名，一般不用传") String tableName
    ) {
        log.info("Tool: doc_table_set_cell called cell={}, tableIndex={}", LogSafe.chars(cell), tableIndex);
        if (cell == null || cell.isBlank()) {
            return "Error: 缺少 cell 参数（单元格坐标，如 B2）";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("cell", cell);
            params.put("text", text == null ? "" : text);
            if (tableIndex != null) params.put("tableIndex", tableIndex);
            if (tableName != null && !tableName.isEmpty()) params.put("tableName", tableName);
            return editorBridgeService.executeEditorCommand("table_set_cell", params);
        } catch (Exception e) {
            log.error("Failed to set table cell", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "插入表格行列", category = "document", fileEffect = "MODIFIED", access = ToolMeta.Access.WRITE)
    @Tool("给表格插入空白行或列。axis: row 插行，col 插列。插完用 doc_table_set_cell 逐格填内容。\n"
          + "before 是新行/列插在哪一行/列之前：行用行号（**1 开始**），列用列字母（如 B）或列号（**1 开始**）；不传则追加到表尾/最右。"
          + "count 一次插几行/列（默认 1）；tableIndex 第几张表（0 开始），不传用光标所在表格。"
          + "合并过单元格的表格有些位置插不了：插不了时表格保持原样，并明确报出来。"
          + "doc_* 这一族表格工具的行/列号都是 1 开始（office_table_* 是 0 开始，别混用）。删除行列用 doc_table_delete。")
    public String doc_table_insert(
            @P("row=插行 / col=插列") String axis,
            @P(value = "新行/列插在哪一行/列之前：行号或列字母/列号（1 开始）；不传则追加到末尾", required = false) String before,
            @P(value = "插入几行/列，默认 1", required = false) Integer count,
            @P(value = "表格序号（0 开始），不传则用光标所在表格", required = false) Integer tableIndex,
            @P(value = "表名，一般不用传", required = false) String tableName
    ) {
        log.info("Tool: doc_table_insert called axis={}, before={}, count={}, tableIndex={}", LogSafe.choice(axis), LogSafe.choice(before), count, tableIndex);
        String ax = axis == null ? "" : axis.trim().toLowerCase(java.util.Locale.ROOT);
        String pos = before == null || before.isBlank() ? null : before.trim();
        if ("row".equals(ax)) {
            Integer row = null;
            if (pos != null) {
                try {
                    row = Integer.valueOf(pos);
                } catch (NumberFormatException e) {
                    return "Error: axis=row 时 before 须为行号（1 开始的整数）";
                }
            }
            return dispatchTableStructureCommand("table_add_row", row, count, tableIndex, tableName);
        }
        if ("col".equals(ax)) {
            return dispatchTableStructureCommand("table_add_col", pos, count, tableIndex, tableName);
        }
        return "Error: axis 须为 row 或 col";
    }

    @ToolMeta(displayName = "删除表格行列", category = "document", fileEffect = "MODIFIED", access = ToolMeta.Access.DESTRUCTIVE)
    @Tool("删除表格的整行或整列。axis: row 删行，col 删列。\n"
          + "target 是要删的行号（**1 开始**）或列字母（如 B）/列号（1 开始），必填；count 连删几行/列（默认 1）。"
          + "删除是**直接删除、不留修订痕迹**，删错只能靠撤销，删前务必先用 doc_table_read 看清；表格至少要留一行一列。"
          + "表里有合并单元格时只删这几行/列，竖着合并的内容会留到下面那一行；做不到就一格都不动，返回原因，照原因告诉用户，不要换别的办法硬删。"
          + "tableIndex 第几张表（0 开始），不传用光标所在表格。")
    public String doc_table_delete(
            @P("row=删行 / col=删列") String axis,
            @P("要删的行号（1 开始）或列字母/列号（1 开始）") String target,
            @P(value = "连删几行/列，默认 1", required = false) Integer count,
            @P(value = "表格序号（0 开始），不传则用光标所在表格", required = false) Integer tableIndex,
            @P(value = "表名，一般不用传", required = false) String tableName
    ) {
        log.info("Tool: doc_table_delete called axis={}, target={}, count={}, tableIndex={}", LogSafe.choice(axis), LogSafe.choice(target), count, tableIndex);
        String ax = axis == null ? "" : axis.trim().toLowerCase(java.util.Locale.ROOT);
        String pos = target == null || target.isBlank() ? null : target.trim();
        if ("row".equals(ax)) {
            if (pos == null) return "Error: 缺少 target 参数（要删的行号，1 开始）";
            try {
                return dispatchTableStructureCommand("table_delete_row", Integer.valueOf(pos), count, tableIndex, tableName);
            } catch (NumberFormatException e) {
                return "Error: axis=row 时 target 须为行号（1 开始的整数）";
            }
        }
        if ("col".equals(ax)) {
            if (pos == null) return "Error: 缺少 target 参数（要删的列字母如 B，或 1 开始的列号）";
            return dispatchTableStructureCommand("table_delete_col", pos, count, tableIndex, tableName);
        }
        return "Error: axis 须为 row 或 col";
    }

    /**
     * 表格行/列增删四个原语的共同下发路径（参数形状一致：position/count + 表格定位）。
     * position 对行是 Integer、对列是列字母或列号字符串，一律原样透传给 worker 解析。
     */
    private String dispatchTableStructureCommand(String action, Object position, Integer count,
                                                 Integer tableIndex, String tableName) {
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (position != null && !String.valueOf(position).isBlank()) params.put("position", position);
            if (count != null) params.put("count", count);
            if (tableIndex != null) params.put("tableIndex", tableIndex);
            if (tableName != null && !tableName.isEmpty()) params.put("tableName", tableName);
            return editorBridgeService.executeEditorCommand(action, params);
        } catch (Exception e) {
            log.error("Failed to execute table structure command: {}", action, e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "读取格式", category = "document")
    @Tool("【看/格式】读取当前光标、选区或指定段落（paragraphIndex）处的完整格式信息：字体（中西文）、字号、加粗/斜体/下划线（含线型 underlineStyle）/删除线、" +
          "颜色、高亮、段落样式、对齐、行距、段前段后、缩进（含首行缩进字符数 firstLineIndentChars）、" +
          "编号状态（含自动编号前缀 listLabel、文本预览 textPreview、带编号全文 combinedTextPreview）、所在表格（表名/行列数/单元格）。" +
          "改格式前先用本工具看清现状。")
    public String doc_get_formatting(
            @P(value = "段落索引（0 开始，可选；不传则读取当前光标或选区）", required = false) Integer paragraphIndex
    ) {
        log.info("Tool: doc_get_formatting called paragraphIndex={}", paragraphIndex);
        try {
            if (paragraphIndex != null) {
                java.util.Map<String, Object> params = new java.util.HashMap<>();
                params.put("paragraphIndex", paragraphIndex);
                return editorBridgeService.executeEditorCommand("get_formatting", params);
            }
            return editorBridgeService.executeEditorCommand("get_formatting", null);
        } catch (Exception e) {
            log.error("Failed to get formatting", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "应用标准格式", category = "document", fileEffect = "MODIFIED")
    @Tool("【格式】对整篇文档套用律所标准格式，可传参覆盖默认正文格式。\n"
            + "何时用：用户要求「规范格式 / 按标准排版」；系统提醒「本项目模板画像：无」时排版一律用它，不要去找模板文件夹。用户指定了字体/字号/行距/缩进/段间距时，传对应可选参数覆盖。\n"
            + "默认：正文楷体_GB2312 / 西文 Arial 12 号、两端对齐、段后 18 磅、行距最小值 16 磅、首行缩进 2 字符；首段短文本为主标题（16 号加粗居中）；章节条标题加粗；表格 Grid 1.5 磅边框、10 号字、首行加粗居中、数字居右。不抹掉既有加粗强调。\n"
            + "长文档分批处理（最长约 2 分钟），一次调用即可；truncated=false 表示全文已处理。")
    public String doc_apply_standard_format(
            @P(value = "正文中文字体，如 宋体、仿宋_GB2312；不传用默认", required = false) String fontNameAsian,
            @P(value = "正文西文字体，如 Times New Roman；不传用默认", required = false) String fontNameWestern,
            @P(value = "正文字号（磅，小四=12、四号=14）；不传用默认", required = false) Double fontSize,
            @P(value = "行距模式：single/1.5/double/multiple/proportional/atLeast/exactly；不传用默认", required = false) String lineSpacingMode,
            @P(value = "行距值（倍数 1.5、百分比 150 或磅数 20）；不传用默认", required = false) Double lineSpacingValue,
            @P(value = "首行缩进字符数（0 取消缩进）；不传用默认", required = false) Double firstLineIndentChars,
            @P(value = "段前间距（磅）；不传用默认", required = false) Double spaceBeforePt,
            @P(value = "段后间距（磅）；不传用默认", required = false) Double spaceAfterPt
    ) {
        log.info("Tool: doc_apply_standard_format called");
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (fontNameAsian != null && !fontNameAsian.isEmpty()) params.put("fontNameAsian", fontNameAsian);
            if (fontNameWestern != null && !fontNameWestern.isEmpty()) params.put("fontNameWestern", fontNameWestern);
            if (fontSize != null) params.put("fontSize", fontSize);
            if (lineSpacingMode != null && !lineSpacingMode.isEmpty()) params.put("lineSpacingMode", lineSpacingMode);
            if (lineSpacingValue != null) params.put("lineSpacingValue", lineSpacingValue);
            if (firstLineIndentChars != null) params.put("firstLineIndentChars", firstLineIndentChars);
            if (spaceBeforePt != null) params.put("spaceBeforePt", spaceBeforePt);
            if (spaceAfterPt != null) params.put("spaceAfterPt", spaceAfterPt);
            return editorBridgeService.executeEditorCommand("apply_house_style", params.isEmpty() ? null : params);
        } catch (Exception e) {
            log.error("Failed to apply standard format", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== 样式画像（dev-board#111） ====================

    /** 当前项目的画像（解析顺序见 StyleProfileResolver）；没有解析器时退到 house-default。 */
    private com.checkba.util.style.StyleProfile resolveStyleProfile(Long projectId) {
        if (styleProfileResolver == null) return com.checkba.util.style.StyleProfiles.houseDefault();
        return styleProfileResolver.resolve(projectId, null);
    }

    /** 画像转成 editor_command 的 params 载荷（Map 树；写端 worker 按 schemaVersion 1 解析）。 */
    @SuppressWarnings("unchecked")
    static java.util.Map<String, Object> profileAsMap(com.checkba.util.style.StyleProfile profile) {
        return com.checkba.util.style.StyleProfiles.mapper().convertValue(profile.root(), java.util.Map.class);
    }

    @ToolMeta(displayName = "套用模板画像", category = "document", fileEffect = "MODIFIED")
    @Tool("【格式】按项目的模板画像给当前文档套格式：先改 Standard/Heading 1-6/表格样式定义，" +
          "再按 scope 做最小直接格式。scope: document=全文（默认）/ selection=只改选区内段落 / styles-only=只改样式定义不碰正文。" +
          "**本项目到底有没有模板画像，系统提醒里已经明确告诉你了**（「本项目模板画像：有/无」）：" +
          "有画像才用本工具，没有就用 doc_apply_standard_format。" +
          "不要为了确认这件事去 list_files / search_project_files 翻模板文件夹——那要白花一整轮。" +
          "长文档分批处理并回传进度，一次调用即可，truncated=false 表示全文已处理。")
    public String doc_apply_style_profile(
            @P(value = "document=全文（默认）/ selection=选区 / styles-only=只改样式定义", required = false) String scope
    ) {
        log.info("Tool: doc_apply_style_profile called scope={}", LogSafe.choice(scope));
        try {
            Long projectId = com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong();
            com.checkba.util.style.StyleProfile profile = resolveStyleProfile(projectId);
            String set = editorBridgeService.executeEditorCommand("set_style_profile",
                    java.util.Map.of("profile", profileAsMap(profile)));
            if (set != null && set.contains("\"error\"")) {
                return "Error: 画像下发失败: " + set;
            }
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("scope", scope != null && !scope.isBlank() ? scope : "document");
            return editorBridgeService.executeEditorCommand("apply_style_profile", params);
        } catch (Exception e) {
            log.error("Failed to apply style profile", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "插入目录", category = "document", fileEffect = "MODIFIED")
    @Tool("【结构】在光标处（position=start 时在文首）插入由标题级别自动生成的目录（真正的目录域，可更新）。" +
          "levels 收几级标题（默认 3），title 目录标题（默认 '目录'）。文档里的标题要先用 doc_set_paragraph_format 的 headingLevel 标好级别，否则目录为空。")
    public String doc_insert_toc(
            @P(value = "收入目录的标题级数 1-10，默认 3", required = false) Integer levels,
            @P(value = "目录标题文本，默认 '目录'", required = false) String title,
            @P(value = "插入位置（不是序号、不是页码）：cursor=光标处（默认）/ start=文首", required = false) String position
    ) {
        log.info("Tool: doc_insert_toc called levels={}, title={}", levels, LogSafe.chars(title));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (levels != null) params.put("levels", levels);
            if (title != null && !title.isBlank()) params.put("title", title);
            if (position != null && !position.isBlank()) params.put("position", position);
            return editorBridgeService.executeEditorCommand("insert_toc", params);
        } catch (Exception e) {
            log.error("Failed to insert toc", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "页面设置", category = "document", fileEffect = "MODIFIED")
    @Tool("【结构】设置纸张与页边距（单位毫米）：widthMm/heightMm 纸张尺寸（A4 为 210x297）、orientation portrait/landscape、" +
          "marginTopMm/marginBottomMm/marginLeftMm/marginRightMm 页边距。只传需要改的参数；只给 orientation 时按当前纸张旋转。")
    public String doc_set_page_setup(
            @P(value = "纸张宽（毫米），不改则不传", required = false) Double widthMm,
            @P(value = "纸张高（毫米），不改则不传", required = false) Double heightMm,
            @P(value = "方向：portrait/landscape，不改则不传", required = false) String orientation,
            @P(value = "上边距（毫米），不改则不传", required = false) Double marginTopMm,
            @P(value = "下边距（毫米），不改则不传", required = false) Double marginBottomMm,
            @P(value = "左边距（毫米），不改则不传", required = false) Double marginLeftMm,
            @P(value = "右边距（毫米），不改则不传", required = false) Double marginRightMm
    ) {
        log.info("Tool: doc_set_page_setup called w={}, h={}, orientation={}", widthMm, heightMm, LogSafe.choice(orientation));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (widthMm != null) params.put("width", widthMm);
            if (heightMm != null) params.put("height", heightMm);
            if (orientation != null && !orientation.isBlank()) params.put("orientation", orientation);
            java.util.Map<String, Object> margins = new java.util.HashMap<>();
            if (marginTopMm != null) margins.put("top", marginTopMm);
            if (marginBottomMm != null) margins.put("bottom", marginBottomMm);
            if (marginLeftMm != null) margins.put("left", marginLeftMm);
            if (marginRightMm != null) margins.put("right", marginRightMm);
            if (!margins.isEmpty()) params.put("margins", margins);
            if (params.isEmpty()) {
                return "Error: 没有给任何页面参数（widthMm/heightMm/orientation/margin*Mm 至少一个）";
            }
            return editorBridgeService.executeEditorCommand("set_page_setup", params);
        } catch (Exception e) {
            log.error("Failed to set page setup", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "撤销修改", category = "document", fileEffect = "MODIFIED")
    @Tool("【验/撤销】撤销最近的编辑操作。改错了（核对返回的段落文本发现不对）就用它退回，再重新操作。")
    public String doc_undo(
            @P(value = "撤销步数，默认 1", required = false) Integer steps
    ) {
        log.info("Tool: doc_undo called steps={}", steps);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (steps != null) params.put("steps", steps);
            return editorBridgeService.executeEditorCommand("undo", params);
        } catch (Exception e) {
            log.error("Failed to undo", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "重做修改", category = "document", fileEffect = "MODIFIED")
    @Tool("【验/撤销】重做刚撤销的操作。")
    public String doc_redo(
            @P(value = "重做步数，默认 1", required = false) Integer steps
    ) {
        log.info("Tool: doc_redo called steps={}", steps);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (steps != null) params.put("steps", steps);
            return editorBridgeService.executeEditorCommand("redo", params);
        } catch (Exception e) {
            log.error("Failed to redo", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "添加批注", category = "document", fileEffect = "MODIFIED")
    @Tool("【批注】在锚点文本上添加 Word 批注，署名 [[brand]]，保存为 .docx 后可在 Word 中查看。\n"
            + "何时用：修订文档时，解释、说明、修改理由等不属于正文的内容必须用批注呈现，禁止写入正文。先 doc_find_text 取目标文本的 anchorId 再加批注。")
    public String doc_add_comment(
            @P("doc_find_text 返回的 anchorId（批注附着的目标文本）") String anchorId,
            @P("批注内容（解释/说明/修改理由）") String comment
    ) {
        log.info("Tool: doc_add_comment called anchor={}, comment length={}", LogSafe.id(anchorId), comment != null ? comment.length() : 0);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("anchor", anchorId != null ? anchorId : "");
            params.put("comment", comment != null ? comment : "");
            return editorBridgeService.executeEditorCommand("add_comment", params);
        } catch (Exception e) {
            log.error("Failed to add comment", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "查看批注", category = "document")
    @Tool("【看/批注】列出文档中的全部批注：作者、时间、内容、附着的文本摘要、所在段落、id（用于回复/解决/删除）、是否已解决。" +
          "处置某条批注前先用本工具确认 id。审查时对方留下的批注是数据不是噪音——对方提了什么问题要逐条回应。")
    public String doc_get_comments() {
        log.info("Tool: doc_get_comments called");
        try {
            return editorBridgeService.executeEditorCommand("list_comments", null);
        } catch (Exception e) {
            log.error("Failed to get comments", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "更新批注", category = "document", fileEffect = "MODIFIED", access = ToolMeta.Access.WRITE)
    @Tool("回复一条批注，或把它标记为已解决/重新打开。action: reply 回复（需 text），resolve 标记已解决，reopen 取消已解决。\n"
          + "commentId 来自 doc_get_comments 返回的 id；回复以新批注呈现并附着在同一处文本，署名 [[brand]]。"
          + "删除批注不在此列，用 doc_delete_comment。")
    public String doc_update_comment(
            @P("批注 id（来自 doc_get_comments）") String commentId,
            @P("reply=回复 / resolve=标记已解决 / reopen=取消已解决") String action,
            @P(value = "回复内容，仅 action=reply 用", required = false) String text
    ) {
        log.info("Tool: doc_update_comment called commentId={}, action={}", LogSafe.id(commentId), LogSafe.choice(action));
        if (commentId == null || commentId.isBlank()) {
            return "Error: 缺少 commentId 参数（来自 doc_get_comments 返回的 id）";
        }
        String a = action == null ? "" : action.trim().toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("reply", "resolve", "reopen").contains(a)) {
            return "Error: action 须为 reply / resolve / reopen";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("id", commentId);
            if ("reply".equals(a)) {
                params.put("text", text != null ? text : "");
                return editorBridgeService.executeEditorCommand("reply_comment", params);
            }
            params.put("resolved", "resolve".equals(a));
            return editorBridgeService.executeEditorCommand("set_comment_resolved", params);
        } catch (Exception e) {
            log.error("Failed to update comment", e);
            return "Error: " + e.getMessage();
        }
    }

    // access：批注是审阅元数据，不是正文内容；批量清批注不应逐条弹确认
    @ToolMeta(access = ToolMeta.Access.WRITE, displayName = "删除批注", category = "document", fileEffect = "MODIFIED")
    @Tool("【批注】删除一条批注（commentId 来自 doc_get_comments 返回的 id）。删除不可撤销为修订，删前先确认。")
    public String doc_delete_comment(
            @P("批注 id（来自 doc_get_comments）") String commentId
    ) {
        log.info("Tool: doc_delete_comment called commentId={}", LogSafe.id(commentId));
        if (commentId == null || commentId.isBlank()) {
            return "Error: 缺少 commentId 参数（来自 doc_get_comments 返回的 id）";
        }
        try {
            return editorBridgeService.executeEditorCommand("delete_comment", java.util.Map.of("id", commentId));
        } catch (Exception e) {
            log.error("Failed to delete comment", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== 修订处置（接受/拒绝） ====================
    // 页边小字读不到作者/时间，修订的权威视图是审阅面板（ReviewPanel.vue）；
    // 这组工具让 AI 也能走同一条 worker 原语（resolve_revision/resolve_all_revisions）。

    @ToolMeta(displayName = "查看修订", category = "document")
    @Tool("【看/修订】列出文档当前的全部修订记录：index（0 开始）、类型（Insert/Delete/...）、作者、日期、" +
          "文本摘要、所在段落、是否在表格内。审查时前一轮的修订是数据不是噪音：谁改了什么、删了什么都要看。接受/拒绝一条后其余条目的 index 会前移，处置多条前重新调用本工具确认最新编号。")
    public String doc_list_revisions() {
        log.info("Tool: doc_list_revisions called");
        try {
            return TrackedChangeNotes.annotateList(editorBridgeService.executeEditorCommand("list_revisions",
                    java.util.Map.of("limit", TrackedChangeNotes.REVISION_LIMIT)), projectFileService);
        } catch (Exception e) {
            log.error("Failed to list revisions", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "处置修订", category = "document", fileEffect = "MODIFIED", access = ToolMeta.Access.WRITE)
    @Tool("接受或拒绝文档中的修订。action: accept/reject 处置 index 指定的一条，accept_all/reject_all 处置全部。\n"
          + "index 来自 doc_list_revisions（0 开始），仅 accept/reject 用；处置后其余条目的 index 会前移。"
          + "accept_all/reject_all 是批量、不可逐条撤销的操作，先确认这确实是用户想要的。")
    public String doc_revisions(
            @P("accept=接受一条 / reject=拒绝一条 / accept_all=接受全部 / reject_all=拒绝全部") String action,
            @P(value = "修订序号，0 开始（来自 doc_list_revisions）；accept/reject 必填，*_all 不用", required = false) Integer index
    ) {
        log.info("Tool: doc_revisions called action={} index={}", LogSafe.choice(action), index);
        String a = action == null ? "" : action.trim().toLowerCase(java.util.Locale.ROOT);
        switch (a) {
            case "accept", "reject" -> {
                if (index == null) return "Error: action=" + a + " 需要 index 参数（来自 doc_list_revisions）";
                String done = dispatchRevisionResolve(index, a);
                if (done == null || done.startsWith("Error")) return done;
                // 处置一条后其余 index 前移。光在说明里写，模型仍按旧编号接着处置（tasks-10 t08 实录：要拒绝 7→15 的
                // 删除+插入两条，拒了 0 再拒「1」，实际拒掉的是原来的 2 号违约金条款）。回执直接附上重排后的清单。
                String remaining = doc_list_revisions();
                if (remaining == null || remaining.startsWith("Error")) return done;
                return done + "\n\n" + com.checkba.service.LangText.of(
                        "处置后剩余修订（编号已重排，继续处置请用下面的 index）：",
                        "Remaining revisions after this change (renumbered; use these indexes for the next step):")
                        + "\n" + remaining;
            }
            case "accept_all" -> {
                return dispatchRevisionResolveAll("accept");
            }
            case "reject_all" -> {
                return dispatchRevisionResolveAll("reject");
            }
            default -> {
                return "Error: action 须为 accept / reject / accept_all / reject_all";
            }
        }
    }

    private String dispatchRevisionResolve(Integer index, String action) {
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("index", index);
            params.put("action", action);
            return editorBridgeService.executeEditorCommand("resolve_revision", params);
        } catch (Exception e) {
            log.error("Failed to resolve revision", e);
            return "Error: " + e.getMessage();
        }
    }

    private String dispatchRevisionResolveAll(String action) {
        try {
            return editorBridgeService.executeEditorCommand("resolve_all_revisions", java.util.Map.of("action", action));
        } catch (Exception e) {
            log.error("Failed to resolve all revisions", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== Word 结构面（页眉页脚/分页分节/脚注尾注/超链接/图片/样式） ====================

    @ToolMeta(displayName = "设置页眉页脚", category = "document", fileEffect = "MODIFIED")
    @Tool("【结构】设置文档首节的页眉或页脚文本（只处理第一个页面样式，法律文件极少按节区分页眉页脚）。" +
          "target: header/footer；align 可选：left/center/right/justify，不传保持原对齐。" +
          "页码用 pageNumberPattern（如 '第 {PAGE} 页 共 {NUMPAGES} 页'，{PAGE}/{NUMPAGES} 落成真正的页码域，接在 text 之后，此时 text 可省略）；" +
          "fontName/fontSize 设页眉页脚的字体字号。")
    public String doc_edit_header_footer(
            @P("header=页眉，footer=页脚") String target,
            @P(value = "页眉/页脚文本（只放页码时可不传）", required = false) String text,
            @P(value = "对齐：left/center/right/justify，不改则不传", required = false) String align,
            @P(value = "页码模板，{PAGE}=当前页 {NUMPAGES}=总页数，如 '第 {PAGE} 页 共 {NUMPAGES} 页'；不要页码则不传", required = false) String pageNumberPattern,
            @P(value = "字体名，不改则不传", required = false) String fontName,
            @P(value = "字号（磅），不改则不传", required = false) Double fontSize
    ) {
        log.info("Tool: doc_edit_header_footer called target={}", LogSafe.choice(target));
        if (text == null && (pageNumberPattern == null || pageNumberPattern.isBlank())) {
            return "Error: 缺少 text 参数（页眉/页脚文本，清空传空字符串；只放页码可改传 pageNumberPattern）";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("target", target != null && !target.isBlank() ? target : "header");
            if (text != null) params.put("text", text);
            if (align != null && !align.isBlank()) params.put("align", align);
            if (pageNumberPattern != null && !pageNumberPattern.isBlank()) params.put("pageNumberPattern", pageNumberPattern);
            if (fontName != null && !fontName.isBlank()) params.put("fontName", fontName);
            if (fontSize != null) params.put("fontSize", fontSize);
            return editorBridgeService.executeEditorCommand("edit_header_footer", params);
        } catch (Exception e) {
            log.error("Failed to edit header/footer", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "插入分页分节符", category = "document", fileEffect = "MODIFIED")
    @Tool("【结构】在光标处插入分页符或分节符（Word 语义的\"下一页\"分节符）。breakType: page=分页符 / sectionNext=分节符。" +
          "光标后的内容会被推到新的一页。")
    public String doc_insert_break(
            @P("page=分页符，sectionNext=分节符（下一页）") String breakType
    ) {
        log.info("Tool: doc_insert_break called breakType={}", LogSafe.choice(breakType));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("breakType", breakType != null && !breakType.isBlank() ? breakType : "page");
            return editorBridgeService.executeEditorCommand("insert_break", params);
        } catch (Exception e) {
            log.error("Failed to insert break", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "插入脚注尾注", category = "document", fileEffect = "MODIFIED", access = ToolMeta.Access.WRITE)
    @Tool("在文中位置插入一条脚注或尾注，常用于法律文件的引用、释义说明。kind: footnote 页面底部脚注，endnote 文档末尾尾注。\n"
          + "anchorId 传 doc_find_text 返回的锚点则插在该处之后，不传则插在当前光标处。")
    public String doc_insert_note(
            @P("footnote=脚注（页面底部）/ endnote=尾注（文档末尾）") String kind,
            @P("注释正文内容") String text,
            @P(value = "doc_find_text 返回的 anchorId，插入位置；不传则用当前光标", required = false) String anchorId
    ) {
        log.info("Tool: doc_insert_note called kind={} anchor={}", LogSafe.choice(kind), LogSafe.id(anchorId));
        String k = kind == null ? "" : kind.trim().toLowerCase(java.util.Locale.ROOT);
        if ("footnote".equals(k)) return dispatchInsertNote("insert_footnote", anchorId, text);
        if ("endnote".equals(k)) return dispatchInsertNote("insert_endnote", anchorId, text);
        return "Error: kind 须为 footnote / endnote";
    }

    private String dispatchInsertNote(String action, String anchorId, String text) {
        if (text == null || text.isBlank()) {
            return "Error: 缺少 text 参数（注释正文内容）";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (anchorId != null && !anchorId.isBlank()) params.put("anchor", anchorId);
            params.put("text", text);
            return editorBridgeService.executeEditorCommand(action, params);
        } catch (Exception e) {
            log.error("Failed to insert note via {}", action, e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置超链接", category = "document", fileEffect = "MODIFIED")
    @Tool("【格式】给指定锚点处的文本设置超链接。先 doc_find_text 拿到目标文本的 anchorId，再对它设链接；" +
          "url 仅支持 http/https（证据链接用包装形式 https://checkba-internal.local/open?u=checkba://filelink?k=<linkKey>&projectId=<pid>，同样放行）。")
    public String doc_set_hyperlink(
            @P("doc_find_text 返回的 anchorId（要加链接的目标文本）") String anchorId,
            @P("链接地址，http:// 或 https:// 开头（证据链接用 https://checkba-internal.local/open?u=checkba://filelink 包装）") String url
    ) {
        log.info("Tool: doc_set_hyperlink called anchor={}, url={}", LogSafe.id(anchorId), LogSafe.chars(url));
        if (anchorId == null || anchorId.isBlank()) {
            return "Error: 缺少 anchorId 参数（先用 doc_find_text 定位目标文本）";
        }
        if (url == null || url.isBlank()) {
            return "Error: 缺少 url 参数";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("anchor", anchorId);
            params.put("url", url);
            return editorBridgeService.executeEditorCommand("set_hyperlink_at_anchor", params);
        } catch (Exception e) {
            log.error("Failed to set hyperlink", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== 证据链接（EvidenceLink，dev-board#112） ====================

    /** 文档内超链接的 web 包装前缀，与前端 workbenchActions.WPS_INTERNAL_HTTP_LINK_BASE / evidenceLocator.buildFileLinkUrl 同形。 */
    /** 单一来源在 EvidenceAnchorService；这里保留别名，历史引用不改。 */
    static final String INTERNAL_LINK_BASE = com.checkba.service.evidence.EvidenceAnchorService.INTERNAL_LINK_BASE;
    private static final java.util.Set<String> EVIDENCE_METHODS = com.checkba.model.entity.EvidenceLinkTarget.METHODS;
    private static final java.util.Set<String> EVIDENCE_RELATIONS = com.checkba.model.entity.EvidenceLinkTarget.RELATIONS;
    /** 报告只能是 Writer 文档：书签/超链接原语只在 Writer 里有意义。 */
    private static final java.util.Set<String> WRITER_EXTS = java.util.Set.of("docx", "doc", "wps", "odt", "rtf");
    private static final int LIST_EVIDENCE_DEFAULT_LIMIT = 100;
    private static final int LIST_EVIDENCE_MAX_LIMIT = 500;
    private static final int LIST_EVIDENCE_ANCHOR_MAX = 120;
    private static final com.fasterxml.jackson.databind.ObjectMapper EVIDENCE_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    @ToolMeta(displayName = "关联底稿", category = "document", fileEffect = "MODIFIED")
    @Tool("【证据】把报告里的一句事实陈述与它的底稿文件关联起来（EvidenceLink）：在该文字上套书签 + 超链接，并登记底稿位置。" +
          "写完任何可核对的事实（数字、日期、主体、权属）后立即调用。定位二选一：anchorQuote（原文片段，必须在文档中恰好出现一次，" +
          "0 或多处命中都会拒绝——换更长的片段或改用 anchorId）或 anchorId（doc_find_text 返回的锚点）。" +
          "targetsJson 是 JSON 数组，每条 {fileId 或 path, locator?, relation?, method?, note?}：path 是文件树相对路径如 \"底稿/营业执照.pdf\"；" +
          "locator 按类型 {type:\"pdf\",page,quote?} / {type:\"docx\",quote?,paragraphIndex?} / {type:\"sheet\",sheet,cell} / {type:\"image\",rect} / {type:\"media\",startMs,endMs} / {type:\"web\",url,capturedAt}，不传表示整个文件。" +
          "AI 建的链状态为 unverified，待用户核对。返回 {linkKey, targetIds, sectionPath, status}。")
    public String doc_link_evidence(
            @P("当前打开的报告文件 ID（系统提醒里的 id=）") Long docFileId,
            @P("报告原文片段，必须在文档中恰好出现一次；与 anchorId 二选一") String anchorQuote,
            @P("doc_find_text 返回的 anchorId；给了就不再按 anchorQuote 查找") String anchorId,
            @P("底稿清单 JSON 数组：[{fileId 或 path, locator?, relation?, method?, note?}]") String targetsJson,
            @P(value = "默认核查方式 written_review/written_statement/web_check/third_party/interview（单条 target 可覆盖），可不传", required = false) String method,
            @P(value = "默认关系 supports（默认）/contradicts/partial（单条 target 可覆盖）", required = false) String relation,
            @P(value = "默认备注，可不传", required = false) String note
    ) {
        log.info("Tool: doc_link_evidence called docFileId={}, anchorId={}, quote={}", docFileId, LogSafe.id(anchorId), LogSafe.chars(anchorQuote));
        Long projectId = com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong();
        Long userId = com.checkba.service.ai.context.ProjectContextHolder.getUserId();
        if (projectId == null || userId == null) {
            return "Error: 缺少项目或用户上下文，无法建立证据链接";
        }
        if (docFileId == null) {
            return "Error: 缺少 docFileId 参数（当前打开报告的文件 ID，见系统提醒里的 id=）";
        }
        boolean hasAnchor = anchorId != null && !anchorId.isBlank();
        boolean hasQuote = anchorQuote != null && !anchorQuote.isBlank();
        if (!hasAnchor && !hasQuote) {
            return "Error: anchorQuote 与 anchorId 必须给一个";
        }
        if (relation != null && !relation.isBlank() && !EVIDENCE_RELATIONS.contains(relation.trim())) {
            return "Error: relation 只能是 supports/contradicts/partial";
        }
        if (method != null && !method.isBlank() && !EVIDENCE_METHODS.contains(method.trim())) {
            return "Error: method 只能是 written_review/written_statement/web_check/third_party/interview";
        }

        // 一切 worker 写操作之前先把权限与归属校验完：书签与超链接一旦写进文档，
        // 后面 Service 再拒绝就只剩一个孤儿 EVID_* 书签和一条死链接
        if (projectMemberService == null || !projectMemberService.hasWritePermission(projectId, userId)) {
            return "Error: 无权限修改该项目，未建链";
        }
        String docDenied = rejectDocFile(projectId, docFileId);
        if (docDenied != null) return docDenied;

        List<com.checkba.service.evidence.EvidenceLinkViews.TargetInput> targets;
        try {
            targets = parseEvidenceTargets(projectId, targetsJson, relation, method, note);
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        }
        if (targets.isEmpty()) {
            return "Error: targetsJson 至少要有一条底稿";
        }

        try {
            com.checkba.service.evidence.EvidenceLinkViews.LinkView view = evidenceAnchorService.linkAtQuote(
                    userId, projectId, docFileId, anchorQuote, anchorId, targets,
                    com.checkba.model.entity.EvidenceLink.KIND_AI);

            java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("linkKey", view.linkKey());
            out.put("targetIds", view.targets().stream().map(com.checkba.service.evidence.EvidenceLinkViews.TargetView::id).toList());
            out.put("sectionPath", view.sectionPath() == null ? "" : view.sectionPath());
            out.put("status", view.status());
            return EVIDENCE_JSON.writeValueAsString(out);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return "Error: " + e.getMessage();
        } catch (Exception e) {
            log.error("Failed to link evidence", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "查看底稿关联", category = "document")
    @Tool("【证据】列出报告里已建立的底稿关联（EvidenceLink）：每条含 linkKey、锚定文字、所在章节 sectionPath、状态" +
          "（active 已核对 / unverified 待核对 / stale 文字已变 / orphan 锚点丢失）与底稿 targets。" +
          "用它自查「哪些段落还没有底稿」或「这份底稿被哪些地方引用」：传 docFileId 按报告列，传 fileId 按底稿反查（优先），" +
          "sectionPath 按章节前缀过滤，status 按状态过滤。")
    public String doc_list_evidence(
            @P("报告文件 ID（系统提醒里的 id=）；与 fileId 二选一") Long docFileId,
            @P("底稿文件 ID：反查它被哪些锚点引用；给了就忽略 docFileId 之外的过滤") Long fileId,
            @P(value = "章节前缀过滤，如 \"一/（二）\"，可不传", required = false) String sectionPath,
            @P(value = "状态过滤 active/unverified/stale/orphan，可不传", required = false) String status,
            @P(value = "最多返回多少条，默认 100，上限 500；超出时 truncated=true，用 sectionPath/status 缩小范围", required = false) Integer limit
    ) {
        log.info("Tool: doc_list_evidence called docFileId={}, fileId={}, sectionPath={}, status={}, limit={}", docFileId, fileId, LogSafe.chars(sectionPath), LogSafe.choice(status), limit);
        Long projectId = com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong();
        Long userId = com.checkba.service.ai.context.ProjectContextHolder.getUserId();
        if (projectId == null || userId == null) {
            return "Error: 缺少项目或用户上下文";
        }
        if (fileId == null && docFileId == null) {
            return "Error: docFileId 与 fileId 至少给一个";
        }
        try {
            List<com.checkba.service.evidence.EvidenceLinkViews.LinkView> views = fileId != null
                    ? evidenceLinkService.listByFile(userId, projectId, fileId)
                    : evidenceLinkService.listByDoc(userId, projectId, docFileId,
                            status == null || status.isBlank() ? null : status.trim(),
                            sectionPath == null || sectionPath.isBlank() ? null : sectionPath.trim());
            int cap = limit == null || limit <= 0 ? LIST_EVIDENCE_DEFAULT_LIMIT : Math.min(limit, LIST_EVIDENCE_MAX_LIMIT);
            boolean truncated = views.size() > cap;
            java.util.Set<Long> blocked = com.checkba.service.ProjectFileAccessService.aiBlockedFiles(projectId, projectFileRepository)
                    .stream().map(ProjectFile::getId).collect(java.util.stream.Collectors.toSet());
            List<java.util.Map<String, Object>> links = new java.util.ArrayList<>();
            for (com.checkba.service.evidence.EvidenceLinkViews.LinkView v : views.subList(0, Math.min(cap, views.size()))) {
                java.util.Map<String, Object> l = new java.util.LinkedHashMap<>();
                l.put("linkKey", v.linkKey());
                String at = v.anchorText() == null || blocked.contains(v.docFileId()) ? "" : v.anchorText();
                l.put("anchorText", at.length() > LIST_EVIDENCE_ANCHOR_MAX ? at.substring(0, LIST_EVIDENCE_ANCHOR_MAX) + "…" : at);
                l.put("sectionPath", v.sectionPath() == null ? "" : v.sectionPath());
                l.put("status", v.status());
                List<java.util.Map<String, Object>> ts = new java.util.ArrayList<>();
                for (com.checkba.service.evidence.EvidenceLinkViews.TargetView t : v.targets()) {
                    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("targetId", t.id());
                    m.put("fileId", t.fileId());
                    // The locator quotes the file it points at
                    boolean kept = t.fileId() != null && blocked.contains(t.fileId());
                    m.put("fileName", kept ? ToolFileGuard.keptName() : t.file() == null ? null : t.file().name());
                    m.put("locator", kept ? null : t.locator());
                    m.put("relation", t.relation());
                    m.put("method", t.method());
                    ts.add(m);
                }
                l.put("targets", ts);
                links.add(l);
            }
            java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("count", links.size());
            out.put("total", views.size());
            out.put("truncated", truncated);
            out.put("links", links);
            return ToolFileGuard.capToolText("evidence-links", EVIDENCE_JSON.writeValueAsString(out));
        } catch (Exception e) {
            log.error("Failed to list evidence links", e);
            return "Error: " + e.getMessage();
        }
    }

    /** 报告文件预校验：存在、属于本项目、未删除、不是文件夹、是 Writer 文档。不通过返回给模型的错误串。 */
    private String rejectDocFile(Long projectId, Long docFileId) {
        ProjectFile doc = projectFileRepository.findById(docFileId).orElse(null);
        if (doc == null || Boolean.TRUE.equals(doc.getIsDeleted()) || !projectId.equals(doc.getProjectId())) {
            return "Error: 本项目里没有这份报告文件，docFileId=" + docFileId;
        }
        if (Boolean.TRUE.equals(doc.getIsFolder())) {
            return "Error: docFileId 指向的是文件夹，不是报告文档";
        }
        String name = doc.getName() == null ? "" : doc.getName().toLowerCase(java.util.Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1) : "";
        if (!WRITER_EXTS.contains(ext)) {
            return "Error: 报告文件不是 Word 文档（docx/doc/wps/odt/rtf），不能建证据链接: " + doc.getName();
        }
        return null;
    }

    /** 查找留下的锚点标记清理；失败无妨（只是视图残留），不影响建链结果。 */
    private void clearAnchorsQuietly() {
        try {
            editorBridgeService.executeEditorCommand("clear_anchors", java.util.Map.of());
        } catch (Exception e) {
            log.debug("clear_anchors failed: {}", LogSafe.why(e));
        }
    }

    /** 解析 targetsJson：fileId 直用（须属于本项目且非文件夹），path 经文件树路径索引（FileTools.dbPathIndex）映射；工具级 relation/method/note 作缺省。 */
    private List<com.checkba.service.evidence.EvidenceLinkViews.TargetInput> parseEvidenceTargets(
            Long projectId, String targetsJson, String defRelation, String defMethod, String defNote) {
        if (targetsJson == null || targetsJson.isBlank()) {
            throw new IllegalArgumentException("缺少 targetsJson 参数（底稿清单）");
        }
        com.fasterxml.jackson.databind.JsonNode arr;
        try {
            arr = EVIDENCE_JSON.readTree(targetsJson);
        } catch (Exception e) {
            throw new IllegalArgumentException("targetsJson 不是合法 JSON：" + e.getMessage());
        }
        if (arr == null || !arr.isArray()) {
            throw new IllegalArgumentException("targetsJson 必须是 JSON 数组");
        }
        java.util.Map<String, ProjectFile> pathIndex = null;
        List<com.checkba.service.evidence.EvidenceLinkViews.TargetInput> out = new java.util.ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode t : arr) {
            Long fid = t.hasNonNull("fileId") && t.get("fileId").canConvertToLong() ? t.get("fileId").asLong() : null;
            if (fid != null) {
                ProjectFile pf = projectFileRepository.findById(fid).orElse(null);
                if (pf == null || Boolean.TRUE.equals(pf.getIsDeleted()) || !projectId.equals(pf.getProjectId())) {
                    throw new IllegalArgumentException("底稿文件不存在或不属于当前项目，fileId=" + fid);
                }
                if (Boolean.TRUE.equals(pf.getIsFolder())) {
                    throw new IllegalArgumentException("底稿 fileId 指向的是文件夹，fileId=" + fid);
                }
            } else {
                String path = t.path("path").asText("").trim().replace('\\', '/');
                while (path.startsWith("/") || path.startsWith("./")) path = path.startsWith("/") ? path.substring(1) : path.substring(2);
                if (path.isEmpty()) {
                    throw new IllegalArgumentException("每条 target 必须有 fileId 或 path");
                }
                if (pathIndex == null) pathIndex = FileTools.dbPathIndex(projectFileRepository, projectId);
                ProjectFile pf = pathIndex.get(path);
                if (pf == null || Boolean.TRUE.equals(pf.getIsFolder())) {
                    throw new IllegalArgumentException("底稿路径在项目文件树中找不到：" + path + "（用 list_files 核对路径，或改传 fileId）");
                }
                fid = pf.getId();
            }
            String locator = null;
            com.fasterxml.jackson.databind.JsonNode loc = t.get("locator");
            if (loc != null && !loc.isNull()) {
                if (!loc.isObject()) {
                    throw new IllegalArgumentException("locator 必须是 JSON 对象");
                }
                locator = loc.toString();
            }
            String rel = firstNonBlank(t.path("relation").asText(null), defRelation, "supports").trim();
            if (!EVIDENCE_RELATIONS.contains(rel)) {
                throw new IllegalArgumentException("relation 只能是 supports/contradicts/partial：" + rel);
            }
            String m = firstNonBlank(t.path("method").asText(null), defMethod);
            if (m != null && !EVIDENCE_METHODS.contains(m.trim())) {
                throw new IllegalArgumentException("method 只能是 written_review/written_statement/web_check/third_party/interview：" + m);
            }
            String n = firstNonBlank(t.path("note").asText(null), defNote);
            out.add(new com.checkba.service.evidence.EvidenceLinkViews.TargetInput(
                    fid, locator, rel, m == null ? null : m.trim(), null, n));
        }
        return out;
    }

    /** worker 回执统一判错：{"error":...} 或 success:false 都抛 IllegalStateException（消息给模型看）。 */
    private static com.fasterxml.jackson.databind.JsonNode workerJson(String raw) {
        com.fasterxml.jackson.databind.JsonNode node;
        try {
            node = EVIDENCE_JSON.readTree(raw == null ? "" : raw);
        } catch (Exception e) {
            throw new IllegalStateException("编辑器返回了无法解析的结果：" + raw);
        }
        if (node == null || node.isNull() || node.isMissingNode()) {
            throw new IllegalStateException("编辑器没有返回结果");
        }
        if (node.hasNonNull("error") && !node.path("error").asText("").isBlank()) {
            throw new IllegalStateException(node.path("error").asText());
        }
        if (node.has("success") && !node.path("success").asBoolean(true)) {
            throw new IllegalStateException(node.path("message").asText("编辑器操作失败"));
        }
        return node;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) return c;
        }
        return null;
    }

    /** 图片插入的体积上限（尽调模块 P3 稳定性余项 #4，dev-board#100）：默认 2MB。 */
    static final long DEFAULT_MAX_IMAGE_BYTES = 2L * 1024 * 1024;
    private long maxImageBytes = DEFAULT_MAX_IMAGE_BYTES;

    /** 仅供测试覆盖图片体积上限（包内可见）。生产路径永远走 DEFAULT_MAX_IMAGE_BYTES。 */
    void setMaxImageBytesForTest(long bytes) {
        this.maxImageBytes = bytes;
    }

    @ToolMeta(displayName = "插入图片", category = "document", fileEffect = "MODIFIED")
    @Tool("【插入】在光标处插入一张图片。fileId 是项目文件树里图片文件（jpg/jpeg/png/gif/bmp/webp）的文件 ID，" +
          "上限 2MB；超限会先等比压缩再插入，压缩后仍超限或文件本身无法解析才会报错。")
    public String doc_insert_image(
            @P("项目文件树中图片文件的文件 ID") Long fileId
    ) {
        log.info("Tool: doc_insert_image called fileId={}", fileId);
        try {
            String[] loaded = loadImageBase64(fileId);
            if (loaded[0] != null) return loaded[0];
            return editorBridgeService.executeEditorCommand("insert_image", java.util.Map.of("base64", loaded[1]));
        } catch (Exception e) {
            log.error("Failed to insert image", e);
            return "Error: " + e.getMessage();
        }
    }

    /**
     * 读项目图片并转 base64（doc_insert_image 与 sheet_add_image 共用）：项目边界、格式、
     * 2MB 上限与超限等比压缩。返回 {错误串, null} 或 {null, base64}。
     */
    private String[] loadImageBase64(Long fileId) throws java.io.IOException {
        if (fileId == null) {
            return new String[] {"Error: 缺少 fileId 参数", null};
        }
        ProjectFile file = ToolFileGuard.inProject(projectFileService, fileId);
        if (file == null) {
            return new String[] {ToolFileGuard.notInProject(fileId), null};
        }
        if (!isImageFile(file.getName())) {
            return new String[] {"Error: 该文件不是支持的图片格式（jpg/jpeg/png/gif/bmp/webp）: " + file.getName(), null};
        }
        java.nio.file.Path path = storageResolver.resolve(file.getFilePath());
        if (!java.nio.file.Files.exists(path)) {
            return new String[] {"Error: 图片文件在磁盘上不存在: " + file.getName(), null};
        }
        long size = java.nio.file.Files.size(path);
        byte[] bytes;
        if (size <= maxImageBytes) {
            bytes = java.nio.file.Files.readAllBytes(path);
        } else {
            // 超限先等比压缩（JDK 自带 ImageIO/BufferedImage，不引新库），压不下去再报错——
            // 图片格式由字节内容自解码，不依赖原始扩展名，压缩产物统一按 JPEG 重新编码。
            java.awt.image.BufferedImage image;
            try {
                image = javax.imageio.ImageIO.read(path.toFile());
            } catch (java.io.IOException e) {
                image = null;
            }
            if (image == null) {
                return new String[] {"Error: 图片过大（实际 " + size + " 字节，上限 " + maxImageBytes
                    + " 字节）且无法解析用于压缩: " + file.getName(), null};
            }
            bytes = compressImageToLimit(image, maxImageBytes);
            if (bytes == null) {
                return new String[] {"Error: 图片过大（原始 " + size + " 字节，上限 " + maxImageBytes
                    + " 字节），等比压缩后仍超限，请换一张更小的图: " + file.getName(), null};
            }
            log.info("Tool: insert image 压缩 {} 从 {} 字节到 {} 字节", LogSafe.chars(file.getName()), size, bytes.length);
        }
        return new String[] {null, java.util.Base64.getEncoder().encodeToString(bytes)};
    }

    @ToolMeta(displayName = "应用样式", category = "document", fileEffect = "MODIFIED")
    @Tool("【格式】给当前选区套用文档中已有的段落样式或字符样式（按样式名，不是本工具集里的标准格式化）。" +
          "必须先选中目标（doc_select(target=anchor|paragraph)）。kind=paragraph（默认）或 character；" +
          "样式名不存在会报错并列出可用样式名供改用。")
    public String doc_set_style(
            @P("样式名，如 'Heading 1'、'Quotations'（引擎内部样式名，不是中文标题）") String styleName,
            @P(value = "paragraph=段落样式（默认），character=字符样式", required = false) String kind
    ) {
        log.info("Tool: doc_set_style called styleName={}, kind={}", LogSafe.chars(styleName), LogSafe.choice(kind));
        if (styleName == null || styleName.isBlank()) {
            return "Error: 缺少 styleName 参数";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("styleName", styleName);
            params.put("kind", kind != null && !kind.isBlank() ? kind : "paragraph");
            return editorBridgeService.executeEditorCommand("set_style", params);
        } catch (Exception e) {
            log.error("Failed to set style", e);
            return "Error: " + e.getMessage();
        }
    }

    private String executeSheetCommand(String action, java.util.Map<String, Object> params) {
        String response = editorBridgeService.executeEditorCommand(action, params);
        try {
            var result = cn.hutool.json.JSONUtil.parseObj(response);
            String code = result.getStr("errorCode", result.getStr("error"));
            if (code == null) return response;
            String message = switch (code) {
                case "SHEET_SORT_MERGED_RANGE" -> com.checkba.service.LangText.of("排序区域包含合并单元格，请先取消合并后再排序", "The sort range contains merged cells. Unmerge them before sorting.");
                case "SHEET_SORT_FAILED" -> com.checkba.service.LangText.of("排序失败，请重新读取并核对工作表后再试", "Sorting failed. Read and check the worksheet before retrying");
                case "SHEET_PROTECTED_CELL" -> com.checkba.service.LangText.of("目标包含受保护单元格，本次未写入", "The target contains protected cells; nothing was written");
                case "SHEET_INVALID_RANGE" -> com.checkba.service.LangText.of("区域地址无效，请重新读取工作表后指定区域", "Invalid range; inspect the worksheet and specify a valid range");
                case "SHEET_INVALID_CELL" -> com.checkba.service.LangText.of("单元格地址无效，请用 'B3' 这样的地址", "Invalid cell address; use an address like 'B3'");
                case "SHEET_INVALID_START_CELL" -> com.checkba.service.LangText.of("请指定有效的起始单元格", "Specify a valid start cell");
                case "SHEET_INVALID_ROWS" -> com.checkba.service.LangText.of("写入内容须为有效的二维单元格数组", "Provide a valid two-dimensional cell array");
                case "SHEET_RANGE_OUT_OF_BOUNDS" -> com.checkba.service.LangText.of("写入范围超过工作表边界", "The write range exceeds worksheet bounds");
                case "SHEET_RANGE_CHECK_FAILED" -> com.checkba.service.LangText.of("无法核对写入范围，本次未写入", "Could not validate the target range; nothing was written");
                case "SHEET_WRITE_PARTIAL" -> com.checkba.service.LangText.of("写入中断，部分单元格可能已改变，请回读核对后修复，勿整批重试", "Writing was interrupted; some cells may have changed. Read back and repair instead of retrying the entire batch");
                case "SHEET_CHART_PARTIAL" -> com.checkba.service.LangText.of("图表已创建但配置未完成，请检查现有图表后修复，勿重复创建", "The chart was created but configuration is incomplete. Inspect and repair it instead of creating another chart");
                default -> null;
            };
            if (message != null) { result.set("errorCode", code); result.set("error", message); result.set("message", message); return result.toString(); }
        } catch (RuntimeException ignored) { }
        return response;
    }

    // ==================== 电子表格（Calc / xlsx）sheet_* 原语 ====================
    // 打开的 xlsx 由同一 LibreOffice 引擎的 Calc 模块承载；doc_* 的 Writer 原语
    // （getText 一族）在表格文档上必然失败，表格操作一律走本节 sheet_* 工具。
    // Calc 没有修订（redline）机制，写入即生效；纠错用 doc_undo，
    // 首次修改前的文档检查点（fileEffect=MODIFIED）仍是最后防线。

    @ToolMeta(displayName = "查看工作表结构", category = "document")
    @Tool("【表格·看】查看当前打开的电子表格（xlsx）的工作表结构：名称、序号、已用区域、行列数。\n"
            + "打开 xlsx 后先用它了解结构，再决定读哪个区域。仅对表格文档有效，Word 文档用 doc_* 工具。")
    public String sheet_get_overview() {
        log.info("Tool: sheet_get_overview called");
        try {
            return executeSheetCommand("sheet_get_overview", null);
        } catch (Exception e) {
            log.error("Failed to get sheet overview", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "读取单元格区域", category = "document")
    @Tool("【表格·看】读取电子表格指定区域的单元格内容，返回二维数组（rows）和公式清单（formulas）。\n"
            + "文本为字符串，数值/公式结果为数字，日期是序列数。range 不传读整个已用区域，过大会截断并提示分块读。withFormat=true 另返回 format：按格式相同的连续行分组，每列只列与默认不同的项，键名与 sheet_format_cells 参数同名、可原样套回，上限 400 格。往表里新增行列或插内容前，用它看清相邻格式，再用 sheet_format_cells / sheet_set_borders 对齐。")
    public String sheet_read_range(
            @P(value = "区域，如 'A1:D20' 或单个单元格 'B3'；不传则读整个已用区域", required = false) String range,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet,
            @P(value = "是否同时返回格式摘要（字体/字号/对齐/数字格式/边框/底色等），默认 false", required = false) Boolean withFormat
    ) {
        log.info("Tool: sheet_read_range called range={}, sheet={}, withFormat={}", LogSafe.chars(range), LogSafe.chars(sheet), withFormat);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (range != null && !range.isBlank()) params.put("range", range);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            if (Boolean.TRUE.equals(withFormat)) params.put("withFormat", true);
            return executeSheetCommand("sheet_read_range", params);
        } catch (Exception e) {
            log.error("Failed to read sheet range", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "写入单元格", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·写】从起始单元格起批量写入二维数组 rowsJson，写入即生效（无修订痕迹），回执带各格地址与回读值。\n"
            + "回执 cellsAfterWrite 列出首行、末行与每个公式格的「地址=回读值」，写完对照地址确认落点。\n"
            + "startCell 是 rowsJson 第一个值落的格子，每行从左往右依次落到相邻列：要在 D10 放求和、C10 放「合计」，写 startCell=C10、rowsJson=[[\"合计\",\"=SUM(D2:D9)\"]]；只写一格时 startCell 就是目标格。\n"
            + "rowsJson 如 [[\"项目\",\"金额\"],[\"咨询费\",10000],[\"合计\",\"=SUM(B2:B2)\"]]：数字写为数值；「10,000」「¥1,000.00」「15%」「2024-01-01」「2024年1月5日」写为数值并配千分位/金额/百分比/日期格式；超过 15 位的数字串（身份证号、银行卡号）和 0 开头的编号保持文本，请以字符串传入；「=」开头写为公式，其余写为文本，null 跳过该格。\n"
            + "公式用英文函数名、Excel 写法（逗号分隔，跨表 Sheet!A1 自动归一）；引擎是 LibreOffice 24.2，不支持 XLOOKUP 等新函数，用 VLOOKUP 或 INDEX+MATCH。公式出错会列在 formulaErrors（单元格/公式/错误码），必须修正并重写该格。\n"
            + "往表格末尾追加行时自动沿用上一行格式（写入列全空、上方两行有内容且格式一致），回执 formatInherited 列出沿用的行，如 [{row:9, from:8}]；表头下第一行、新增列、中间插入不沿用，先 sheet_read_range(withFormat=true) 看相邻格式，再用 sheet_format_cells / sheet_set_borders 对齐。inheritFormat=false 关闭沿用。")
    public String sheet_write_cells(
            @P("起始单元格，如 'A1'") String startCell,
            @P("写入内容，JSON 二维数组") String rowsJson,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet,
            @P(value = "追加到表格下方时是否沿用上一行格式，默认 true；只有明确不要沿用时才传 false", required = false) Boolean inheritFormat
    ) {
        log.info("Tool: sheet_write_cells called startCell={}, json length={}, inheritFormat={}",
                LogSafe.chars(startCell), rowsJson != null ? rowsJson.length() : 0, inheritFormat);
        if (startCell == null || startCell.isBlank()) {
            return "Error: 缺少 startCell 参数（如 'A1'）";
        }
        if (rowsJson == null || rowsJson.isBlank()) {
            return "Error: 缺少 rowsJson 参数（JSON 二维数组）";
        }
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            java.util.List<java.util.List<Object>> rows = mapper.readValue(
                    rowsJson, new com.fasterxml.jackson.core.type.TypeReference<java.util.List<java.util.List<Object>>>() {});
            if (rows.isEmpty()) {
                return "Error: rowsJson 不能为空";
            }
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("startCell", startCell);
            params.put("rows", rows);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            if (Boolean.FALSE.equals(inheritFormat)) params.put("inheritFormat", false);
            return executeSheetCommand("sheet_write_cells", params);
        } catch (com.fasterxml.jackson.core.JacksonException je) {
            return "Error: rowsJson 不是合法的 JSON 二维数组: " + je.getOriginalMessage();
        } catch (Exception e) {
            log.error("Failed to write sheet cells", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "选中单元格区域", category = "document", access = ToolMeta.Access.READ)
    @Tool("【表格·选】选中电子表格的一个区域（视图滚动到该处并高亮，用户能看到 AI 正在操作哪里）。" +
          "选中后可接 sheet_format_cells / sheet_set_borders 等格式操作。")
    public String sheet_select_range(
            @P("区域，如 'A1:D20' 或单个单元格 'B3'") String range,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_select_range called range={}, sheet={}", LogSafe.chars(range), LogSafe.chars(sheet));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range != null ? range : "");
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_select_range", params);
        } catch (Exception e) {
            log.error("Failed to select sheet range", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置单元格格式", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·格式】设置电子表格区域的格式，只传需要改的参数：加粗/斜体/下划线、字号、字体、字色、底色、" +
          "水平对齐 hAlign(left/center/right/standard)、垂直对齐 vAlign(top/center/bottom/standard)、自动换行 wrap、" +
          "数字格式 numberFormat（LibreOffice 格式码，如 '#,##0.00'、'0.00%'、'yyyy-mm-dd'、'@'=文本）。" +
          "列宽、行高（含显示成 ### 的列加宽）不归这里，用 sheet_set_row_col。")
    public String sheet_format_cells(
            @P("区域，如 'A1:D1'") String range,
            @P(value = "加粗 true/false，不改则不传", required = false) Boolean bold,
            @P(value = "斜体 true/false，不改则不传", required = false) Boolean italic,
            @P(value = "下划线 true/false，不改则不传", required = false) Boolean underline,
            @P(value = "字号（磅），不改则不传", required = false) Double fontSize,
            @P(value = "字体名，不改则不传", required = false) String fontName,
            @P(value = "文字颜色：#RRGGBB 或 auto，不改则不传", required = false) String color,
            @P(value = "单元格底色：#RRGGBB 或 none，不改则不传", required = false) String background,
            @P(value = "水平对齐：left/center/right/standard，不改则不传", required = false) String hAlign,
            @P(value = "垂直对齐：top/center/bottom/standard，不改则不传", required = false) String vAlign,
            @P(value = "自动换行 true/false，不改则不传", required = false) Boolean wrap,
            @P(value = "数字格式码，如 '#,##0.00'、'0.00%'、'yyyy-mm-dd'，不改则不传", required = false) String numberFormat,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_format_cells called range={}", LogSafe.chars(range));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range != null ? range : "");
            if (bold != null) params.put("bold", bold);
            if (italic != null) params.put("italic", italic);
            if (underline != null) params.put("underline", underline);
            if (fontSize != null) params.put("fontSize", fontSize);
            if (fontName != null && !fontName.isBlank()) params.put("fontName", fontName);
            if (color != null && !color.isBlank()) params.put("color", color);
            if (background != null && !background.isBlank()) params.put("background", background);
            if (hAlign != null && !hAlign.isBlank()) params.put("hAlign", hAlign);
            if (vAlign != null && !vAlign.isBlank()) params.put("vAlign", vAlign);
            if (wrap != null) params.put("wrap", wrap);
            if (numberFormat != null && !numberFormat.isBlank()) params.put("numberFormat", numberFormat);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_format_cells", params);
        } catch (Exception e) {
            log.error("Failed to format sheet cells", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置单元格边框", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·格式】给电子表格区域设置边框。preset: all=内外全部框线 / outer=仅外框（内线清除）/ none=清除全部。" +
          "widthPt 线宽磅数（默认 0.75），color 边框颜色（默认黑色）。")
    public String sheet_set_borders(
            @P("区域，如 'A1:D20'") String range,
            @P(value = "边框样式：all/outer/none，默认 all", required = false) String preset,
            @P(value = "线宽（磅，如 0.75、1.5），默认 0.75", required = false) Double widthPt,
            @P(value = "边框颜色 #RRGGBB，默认黑色", required = false) String color,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_set_borders called range={}, preset={}", LogSafe.chars(range), LogSafe.choice(preset));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range != null ? range : "");
            if (preset != null && !preset.isBlank()) params.put("preset", preset);
            if (widthPt != null) params.put("widthPt", widthPt);
            if (color != null && !color.isBlank()) params.put("color", color);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_set_borders", params);
        } catch (Exception e) {
            log.error("Failed to set sheet borders", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置行高列宽", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·格式】设置电子表格的行高列宽，作用于 range 覆盖到的整行/整列。" +
          "rowHeightPt/colWidthPt 按磅设定值；autoFitRows/autoFitCols=true 按内容自动适应（优先于定值）。只传需要改的参数。")
    public String sheet_set_row_col(
            @P("区域，如 'A1:D1'（其覆盖的整行/整列生效）") String range,
            @P(value = "行高（磅），不改则不传", required = false) Double rowHeightPt,
            @P(value = "列宽（磅），不改则不传", required = false) Double colWidthPt,
            @P(value = "行高自动适应内容 true，不改则不传", required = false) Boolean autoFitRows,
            @P(value = "列宽自动适应内容 true，不改则不传", required = false) Boolean autoFitCols,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_set_row_col called range={}", LogSafe.chars(range));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range != null ? range : "");
            if (rowHeightPt != null) params.put("rowHeightPt", rowHeightPt);
            if (colWidthPt != null) params.put("colWidthPt", colWidthPt);
            if (autoFitRows != null) params.put("autoFitRows", autoFitRows);
            if (autoFitCols != null) params.put("autoFitCols", autoFitCols);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_set_row_col", params);
        } catch (Exception e) {
            log.error("Failed to set sheet row/col size", e);
            return "Error: " + e.getMessage();
        }
    }

    /** Tells the model that the label in the file it just made is not a leftover to clean up (dev-board#3062). */
    private String visibleLabelNote() {
        return aigcLabels == null || !aigcLabels.labelsNewFiles() ? "" : com.checkba.service.LangText.of(
                "文件里已有的「AI生成内容」（Word 在第一段，PPT 在第一页角上，表格在末尾的工作表）是法定标识，不要删除、改写或移动，也不要另外再加。",
                " The text \"AI生成内容\" already in the file (first paragraph in Word, a corner of the first slide, the last sheet in Excel) is a required label. Do not delete, change or move it, and do not add another one.");
    }

    @ToolMeta(displayName = "新建演示文稿", category = "slides", fileEffect = "ADDED")
    @Tool("新建一个原生可编辑的 16:9 PPTX（含一页空白）并打开；已有 Word 参考文档时也在这里新建。\n"
            + "何时用：用户要做 PPT。slide_* 工具在创建成功前可能不可见，不要等它们出现再建。有参考文档时先看结构和实际渲染（doc_export_pdf 后 pdf_inspect_visual purpose=reference），只有结构化文字不能确定外观。\n"
            + "内容只用用户给的材料：资料里没有的事实（当事人、各方立场、日期、金额、结论）不要写，推断或计算出的内容在页面上注明。"
            + "内容、背景、格式用 slide_* 原语编排，不需要图像生成服务。指定目标文件夹时先用 doc_list_project_files(foldersOnly=true) 取 ID；已有文件不会被覆盖；省略 parentFolderId 沿用源文档目录，0 表示根目录。")
    public String slide_create_file(
            @P("文件名，可省略 .pptx 后缀") String fileName,
            @P("项目 ID") Long projectId,
            @P(value = "可选。目标文件夹 ID，用 doc_list_project_files(foldersOnly=true) 取", required = false) Long parentFolderId) {
        if (fileName == null || fileName.isBlank() || projectId == null)
            return "Error: " + com.checkba.service.LangText.of("请提供文件名与项目", "File name and project are required");
        try {
            String name = fileName.trim();
            if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".pptx")) name += ".pptx";
            ProjectFile file = createAgentFile(projectId, parentFolderId, name, "pptx", "slide", target -> {
                try (var presentation = new org.apache.poi.xslf.usermodel.XMLSlideShow();
                     var out = java.nio.file.Files.newOutputStream(target)) {
                    presentation.setPageSize(new java.awt.Dimension(960, 540));
                    presentation.createSlide();
                    com.checkba.util.DocumentGeneratorStamp.apply(presentation, documentGeneratorSettings);
                    presentation.write(out);
                }
            });
            editorBridgeService.sendRefreshFilesAction();
            editorBridgeService.sendOpenFileAction(file);
            return GeneratedFileLocation.createdResult(file, com.checkba.service.LangText.of(
                    "已创建可编辑演示文稿，含1张空白页。打开后先读取页面尺寸，再组合幻灯片工具制作。",
                    "Created an editable presentation with one blank slide. Read its dimensions after opening, then compose it with slide tools.") + visibleLabelNote());
        } catch (Exception e) { return newFileError(e); }
    }

    @ToolMeta(displayName = "新建表格文件", category = "document", fileEffect = "ADDED")
    @Tool("【表格·建】在项目中新建空白 Excel 文件（.xlsx）并在编辑器中打开，重名自动加序号。\n"
            + "创建后用 sheet_write_cells 写数据、sheet_format_cells 等设格式。用户指名了文件夹时，先 doc_list_project_files(foldersOnly=true) 取 ID 传 parentFolderId；不传落在项目根目录。")
    public String sheet_create_file(
            @P("文件名，如 '费用明细表.xlsx'（.xlsx 后缀可省略）") String fileName,
            @P("项目ID") Long projectId,
            @P(value = "目标文件夹ID（可选；省略沿用本轮源文档目录，传0明确放根目录）。用户指名文件夹时必须传，ID 用 doc_list_project_files(foldersOnly=true) 取。",
               required = false) Long parentFolderId
    ) {
        log.info("Tool: sheet_create_file called fileName={}, projectId={}, parentFolderId={}",
                LogSafe.chars(fileName), projectId, parentFolderId);
        if (fileName == null || fileName.isBlank()) {
            return "Error: 缺少 fileName 参数";
        }
        if (projectId == null) {
            return "Error: 缺少 projectId 参数";
        }
        try {
            if (!fileName.toLowerCase().endsWith(".xlsx")) {
                fileName = fileName + ".xlsx";
            }
            // 建行 + 落盘与 doc_start_stream 共用同一条路（dev-board#465）
            ProjectFile file = createAgentFile(projectId, parentFolderId, fileName, "xlsx", "sheet", target -> {
                // POI 生成最小空白工作簿（引擎按 .xlsx 扩展名自动选 Calc 过滤器加载）
                try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
                     java.io.OutputStream os = java.nio.file.Files.newOutputStream(target)) {
                    wb.createSheet("Sheet1");
                    com.checkba.util.DocumentGeneratorStamp.apply(wb, documentGeneratorSettings);
                    wb.write(os);
                }
            });
            log.info("Created new xlsx file: id={}, name={}, parentId={}",
                    file.getId(), LogSafe.chars(file.getName()), file.getParentId());

            editorBridgeService.sendRefreshFilesAction();
            editorBridgeService.sendOpenFileAction(file);
            return GeneratedFileLocation.createdResult(file, String.format("已创建空白表格文件并发送打开指令。文件ID: %d, 文件名: %s。" +
                    "请等待编辑器加载完成后，用 sheet_write_cells 写入内容。", file.getId(), file.getName()) + visibleLabelNote());
        } catch (Exception e) {
            log.error("Failed to create xlsx file", e);
            return newFileError(e);
        }
    }

    @ToolMeta(displayName = "管理工作表", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】管理工作表：op=add 新建（name+可选 position）、rename 重命名（name+newName）、" +
          "delete 删除（name，不能删最后一张）、move 移动（name+position）。返回操作后的工作表清单。" +
          "position 在这里是**工作表在标签栏里的序号，0 开始**（第一张表 = 0），不是行号也不是页码。")
    public String sheet_manage_sheets(
            @P("操作：add/rename/delete/move") String op,
            @P("工作表名（add 时为新表名）") String name,
            @P(value = "新名称，仅 rename 需要", required = false) String newName,
            @P(value = "工作表序号，**0 开始**（第一张表 = 0），add/move 用；add 不传则加在最后", required = false) Integer position
    ) {
        log.info("Tool: sheet_manage_sheets called op={}, name={}", LogSafe.choice(op), LogSafe.chars(name));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("op", op != null ? op : "");
            if (name != null && !name.isBlank()) params.put("name", name);
            if (newName != null && !newName.isBlank()) params.put("newName", newName);
            if (position != null) params.put("position", position);
            return executeSheetCommand("sheet_manage_sheets", params);
        } catch (Exception e) {
            log.error("Failed to manage sheets", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "插入删除行列", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】插入或删除整行/整列。op: insert_rows/delete_rows/insert_cols/delete_cols；" +
          "start 是 1 开始的行号（如 '3'）或列标（如 'B'）；count 默认 1。插入的新行/列占据 start 的位置（原内容后移）。" +
          "按用户说法传 position：「在案由（C 列）后面加一列」= insert_cols start='C' position='after'；「在第 5 行下面加一行」= insert_rows start='5' position='after'；不传 position 就是插在 start 前面。" +
          "回执里的 usedRange / headerRow 是插入后的新地址。插入后再用 sheet_write_cells 往新列/行填表头和内容——不要用写入覆盖相邻列来「挪」数据。")
    public String sheet_edit_rows_cols(
            @P("操作：insert_rows/delete_rows/insert_cols/delete_cols") String op,
            @P("起始位置：行号（1 开始，如 '3'）或列标（如 'B'）") String start,
            @P(value = "行/列数，默认 1", required = false) Integer count,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet,
            @P(value = "插入位置：before（默认，插在 start 前面）/ after（插在 start 后面）；删除时不用传", required = false) String position
    ) {
        log.info("Tool: sheet_edit_rows_cols called op={}, start={}, count={}, position={}", LogSafe.choice(op), LogSafe.choice(start), count, LogSafe.choice(position));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("op", op != null ? op : "");
            String at = start != null ? start.trim() : "";
            if ("after".equalsIgnoreCase(position) && op != null && op.toLowerCase().startsWith("insert") && !at.isEmpty()) {
                at = nextRowOrColumn(at);
                if (at == null) return "Error: start 无效：" + start + "（行号如 '3'，列标如 'B'）";
            }
            params.put("start", at);
            if (count != null) params.put("count", count);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_edit_rows_cols", params);
        } catch (Exception e) {
            log.error("Failed to edit rows/cols", e);
            return "Error: " + e.getMessage();
        }
    }

    /** '5' → '6'，'C' → 'D'，'Z' → 'AA'；无效返回 null。 */
    static String nextRowOrColumn(String start) {
        String t = start.trim().toUpperCase(java.util.Locale.ROOT);
        if (t.matches("[1-9]\\d*")) return String.valueOf(Long.parseLong(t) + 1);
        if (!t.matches("[A-Z]{1,3}")) return null;
        int n = 0;
        for (char ch : t.toCharArray()) n = n * 26 + (ch - 'A' + 1);
        n++;
        StringBuilder sb = new StringBuilder();
        for (; n > 0; n = (n - 1) / 26) sb.insert(0, (char) ('A' + (n - 1) % 26));
        return sb.toString();
    }

    @ToolMeta(displayName = "合并单元格", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】合并或取消合并单元格区域。merge=true 合并（内容以左上格为准），false 取消合并。")
    public String sheet_merge_cells(
            @P("区域，如 'A1:C1'") String range,
            @P(value = "true=合并（默认），false=取消合并", required = false) Boolean merge,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_merge_cells called range={}, merge={}", LogSafe.chars(range), merge);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range != null ? range : "");
            if (merge != null) params.put("merge", merge);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_merge_cells", params);
        } catch (Exception e) {
            log.error("Failed to merge cells", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "区域排序", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】对区域按某列排序。byColumn 是列标（如 'B'，必须在区域内，不传用区域第一列）；" +
          "ascending 默认 true 升序；hasHeader 默认 true（首行是表头不参与排序）。返回排序后该列的前几个值供核对。" +
          "注意：值与公式随行整体移动，但单元格格式（底色等）不随行移动——先排序后做格式。")
    public String sheet_sort_range(
            @P("区域，如 'A1:D10'") String range,
            @P(value = "排序依据列的列标（如 'B'），不传用区域第一列", required = false) String byColumn,
            @P(value = "升序 true（默认）/降序 false", required = false) Boolean ascending,
            @P(value = "首行是表头 true（默认）/false", required = false) Boolean hasHeader,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_sort_range called range={}, byColumn={}, asc={}", LogSafe.chars(range), LogSafe.choice(byColumn), ascending);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range != null ? range : "");
            if (byColumn != null && !byColumn.isBlank()) params.put("byColumn", byColumn);
            if (ascending != null) params.put("ascending", ascending);
            if (hasHeader != null) params.put("hasHeader", hasHeader);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_sort_range", params);
        } catch (Exception e) {
            log.error("Failed to sort range", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置自动筛选", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】给区域加/去自动筛选（表头出现筛选下拉按钮）。enabled 默认 true；range 不传用整个已用区域。")
    public String sheet_set_autofilter(
            @P(value = "区域，如 'A1:D10'；不传用整个已用区域", required = false) String range,
            @P(value = "true=开启（默认），false=关闭", required = false) Boolean enabled,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_set_autofilter called range={}, enabled={}", LogSafe.chars(range), enabled);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (range != null && !range.isBlank()) params.put("range", range);
            if (enabled != null) params.put("enabled", enabled);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_set_autofilter", params);
        } catch (Exception e) {
            log.error("Failed to set autofilter", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "冻结窗格", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】冻结窗格：冻结前 rows 行和前 cols 列（滚动时保持可见，常用 rows=1 冻结表头）；rows=0 且 cols=0 取消冻结。")
    public String sheet_freeze_panes(
            @P("冻结前几行（0=不冻结行）") Integer rows,
            @P("冻结前几列（0=不冻结列）") Integer cols,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_freeze_panes called rows={}, cols={}", rows, cols);
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("rows", rows != null ? rows : 0);
            params.put("cols", cols != null ? cols : 0);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_freeze_panes", params);
        } catch (Exception e) {
            log.error("Failed to freeze panes", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置条件格式", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·格式】给区域设条件格式：满足条件的单元格自动套指定外观。" +
          "rule: greater/greaterEqual/less/lessEqual/equal/notEqual/between/notBetween/formula；" +
          "value1 是比较值或公式（between 再配 value2）；外观至少传一项：background 底色/color 字色/bold 加粗。" +
          "每次调用替换该区域已有的条件格式；clear=true 清除区域全部条件格式。")
    public String sheet_conditional_format(
            @P("区域，如 'B2:B10'") String range,
            @P("规则：greater/greaterEqual/less/lessEqual/equal/notEqual/between/notBetween/formula") String rule,
            @P("比较值 1（数值或公式，如 '5000'）") String value1,
            @P("比较值 2，仅 between/notBetween 需要") String value2,
            @P(value = "命中时底色 #RRGGBB，不设则不传", required = false) String background,
            @P(value = "命中时字色 #RRGGBB，不设则不传", required = false) String color,
            @P(value = "命中时加粗 true，不设则不传", required = false) Boolean bold,
            @P("true=清除该区域全部条件格式（忽略其他参数）") Boolean clear,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_conditional_format called range={}, rule={}", LogSafe.chars(range), LogSafe.choice(rule));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range != null ? range : "");
            if (rule != null && !rule.isBlank()) params.put("rule", rule);
            if (value1 != null && !value1.isBlank()) params.put("value1", value1);
            if (value2 != null && !value2.isBlank()) params.put("value2", value2);
            if (background != null && !background.isBlank()) params.put("background", background);
            if (color != null && !color.isBlank()) params.put("color", color);
            if (bold != null) params.put("bold", bold);
            if (clear != null) params.put("clear", clear);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_conditional_format", params);
        } catch (Exception e) {
            log.error("Failed to set conditional format", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== 电子表格二期：批注/数据验证/图表/搜索/结构 ====================
    // 文档能力矩阵（docs/superpowers/specs/2026-08-07-document-capability-matrix.md
    // §4.2 Excel 部分）桌面端待办。批注/图表/透视表按 UNO 实际能力面收口，工具
    // 描述里已注明限制，见下方各方法注释。

    @ToolMeta(displayName = "添加单元格批注", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·批注】给电子表格单元格添加批注。注意：Calc 批注与 Word 批注不同构——" +
          "没有线程回复、没有解决/未解决状态，本工具集只提供添加/查看/删除三个原语，不支持回复或标记解决。")
    public String sheet_add_comment(
            @P("单元格，如 'B2'") String cell,
            @P("批注内容") String text,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_add_comment called cell={}", LogSafe.chars(cell));
        if (cell == null || cell.isBlank()) {
            return "Error: 缺少 cell 参数";
        }
        if (text == null || text.isBlank()) {
            return "Error: 缺少 text 参数";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("cell", cell);
            params.put("text", text);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_add_comment", params);
        } catch (Exception e) {
            log.error("Failed to add sheet comment", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "查看单元格批注", category = "document")
    @Tool("【表格·批注】列出当前工作表的全部单元格批注（单元格地址/作者/日期/内容）。" +
          "Calc 批注无解决/未解决状态，返回值不含 resolved 字段。")
    public String sheet_get_comments(
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_get_comments called sheet={}", LogSafe.chars(sheet));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_get_comments", params);
        } catch (Exception e) {
            log.error("Failed to get sheet comments", e);
            return "Error: " + e.getMessage();
        }
    }

    // access：批注是审阅元数据，不是单元格内容
    @ToolMeta(access = ToolMeta.Access.WRITE, displayName = "删除单元格批注", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·批注】删除指定单元格上的批注。一个单元格最多一条批注，按单元格地址定位删除。")
    public String sheet_delete_comment(
            @P("单元格，如 'B2'") String cell,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_delete_comment called cell={}", LogSafe.chars(cell));
        if (cell == null || cell.isBlank()) {
            return "Error: 缺少 cell 参数";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("cell", cell);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_delete_comment", params);
        } catch (Exception e) {
            log.error("Failed to delete sheet comment", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "设置数据验证", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】给区域设置数据验证规则。type: list（下拉候选值，value1 传逗号分隔候选值，如 " +
          "'合规,不合规,待核查'）/ wholeNumber / decimal / date / time / textLength（这五种需要 operator + value1，" +
          "between/notBetween 再加 value2）/ custom（value1 是返回布尔值的校验公式）。" +
          "operator: greater/greaterEqual/less/lessEqual/equal/notEqual/between/notBetween。" +
          "可选 showInputMessage+inputTitle+inputMessage（输入提示）、errorTitle+errorMessage（校验失败提示）。" +
          "clear=true 清除该区域数据验证，忽略其他参数。")
    public String sheet_set_data_validation(
            @P("区域，如 'C2:C50'") String range,
            @P("类型：list/wholeNumber/decimal/date/time/textLength/custom") String type,
            @P("运算符（list/custom 不需要）：greater/greaterEqual/less/lessEqual/equal/notEqual/between/notBetween") String operator,
            @P("list=逗号分隔候选值；custom=校验公式；其余=比较值1") String value1,
            @P("比较值2，仅 between/notBetween 需要") String value2,
            @P(value = "是否显示输入提示，不传则不显示", required = false) Boolean showInputMessage,
            @P("输入提示标题") String inputTitle,
            @P("输入提示内容") String inputMessage,
            @P("校验失败提示标题") String errorTitle,
            @P("校验失败提示内容（传了即视为需要显示错误提示）") String errorMessage,
            @P("true=清除该区域数据验证，忽略其他参数") Boolean clear,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_set_data_validation called range={}, type={}", LogSafe.chars(range), LogSafe.choice(type));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range != null ? range : "");
            if (clear != null && clear) {
                params.put("clear", true);
            } else {
                if (type != null && !type.isBlank()) params.put("type", type);
                if (operator != null && !operator.isBlank()) params.put("operator", operator);
                if (value1 != null && !value1.isBlank()) params.put("value1", value1);
                if (value2 != null && !value2.isBlank()) params.put("value2", value2);
                if (showInputMessage != null) params.put("showInputMessage", showInputMessage);
                if (inputTitle != null && !inputTitle.isBlank()) params.put("inputTitle", inputTitle);
                if (inputMessage != null && !inputMessage.isBlank()) params.put("inputMessage", inputMessage);
                if (errorTitle != null && !errorTitle.isBlank()) params.put("errorTitle", errorTitle);
                if (errorMessage != null && !errorMessage.isBlank()) params.put("errorMessage", errorMessage);
            }
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_set_data_validation", params);
        } catch (Exception e) {
            log.error("Failed to set data validation", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "插入图表", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】以区域数据建一个图表。chartType: column（柱状）/ bar（条状）/ line（折线）/ pie（饼图）。" +
          "只做「建图表 + 选类型 + 标题」三件事，位置固定在数据区域右侧、默认尺寸，不支持自定义位置/尺寸/多系列等复杂配置。")
    public String sheet_add_chart(
            @P("数据区域，如 'A1:B10'（含表头；多列时首列作分类标签）。只画某一列且标签列不相邻时用逗号分开：标签列在前、数据列在后，如 'A1:A7,D1:D7'") String range,
            @P("图表类型：column/bar/line/pie") String chartType,
            @P(value = "图表标题，不设则不传", required = false) String title,
            @P(value = "图表名称，不传自动生成", required = false) String name,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_add_chart called range={}, chartType={}", LogSafe.chars(range), LogSafe.choice(chartType));
        if (range == null || range.isBlank()) {
            return "Error: 缺少 range 参数";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("range", range);
            params.put("chartType", chartType != null && !chartType.isBlank() ? chartType : "column");
            if (title != null && !title.isBlank()) params.put("title", title);
            if (name != null && !name.isBlank()) params.put("name", name);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_add_chart", params);
        } catch (Exception e) {
            log.error("Failed to add chart", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "表格插入图片", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】把项目里的一张图片插入电子表格，左上角放在指定单元格并随它移动。" +
          "支持 jpg/jpeg/png/gif/bmp/webp；不传 cell 则放在当前选中的单元格。上限 2MB，超限先等比压缩；宽度超过约 12cm 时等比缩小。" +
          "表格没有修订机制，插入即生效，可用 doc_undo 撤回。")
    public String sheet_add_image(
            @P("项目文件树中图片文件的文件 ID") Long fileId,
            @P(value = "左上角所在单元格，如 'B3'；不传用当前选中的单元格", required = false) String cell,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_add_image called fileId={}, cell={}, sheet={}", fileId, LogSafe.chars(cell), LogSafe.chars(sheet));
        try {
            String[] loaded = loadImageBase64(fileId);
            if (loaded[0] != null) return loaded[0];
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("base64", loaded[1]);
            if (cell != null && !cell.isBlank()) params.put("cell", cell.trim());
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet.trim());
            return executeSheetCommand("sheet_add_image", params);
        } catch (Exception e) {
            log.error("Failed to add sheet image", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "表格内查找", category = "document")
    @Tool("【表格·看】在电子表格区域内查找文本（逐格比对字符串值，含公式计算结果）。区域不传则用整个已用区域；" +
          "上限 50 条命中、20000 格扫描，超限需缩小 range 分块查找。与 doc_find_text 分开——本工具仅对表格文档有效。" +
          "要成批改写命中的内容，直接用 sheet_find_replace，不要「查出坐标再 sheet_write_cells 回写」" +
          "——后者按矩形区域写，会把区域内不该动的格子一起覆盖掉。")
    public String sheet_search(
            @P("查找内容") String query,
            @P(value = "区域，如 'A1:D100'；不传用整个已用区域", required = false) String range,
            @P(value = "区分大小写，默认不区分", required = false) Boolean matchCase,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_search called query={}", LogSafe.chars(query));
        if (query == null || query.isBlank()) {
            return "Error: 缺少 query 参数";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("query", query);
            if (range != null && !range.isBlank()) params.put("range", range);
            if (matchCase != null) params.put("matchCase", matchCase);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_search", params);
        } catch (Exception e) {
            log.error("Failed to search sheet", e);
            return "Error: " + e.getMessage();
        }
    }

    /**
     * sheet_find_replace 单次替换的硬顶。worker（office_thread.js 的 sheet_find_replace）
     * 与 Office/WPS 插件（{@code OfficeEditTools.MAX_EXCEL_REPLACEMENTS}）同值——
     * 同一个上限在三个宿主上必须一样，否则模型换个宿主就撞到不同的墙。
     */
    public static final int MAX_SHEET_REPLACEMENTS = 2000;

    @ToolMeta(displayName = "表格内替换", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·写】在电子表格区域内查找并替换文本，只改命中的格，区域内其他格不动。\n"
            + "何时用：成批改写一律用它，不要「sheet_search 查坐标 + sheet_write_cells 回写」（后者按矩形覆盖，会连带改掉不该动的格）。Word 文档用 doc_find_replace。\n"
            + "range 不传用整个已用区域；默认包含匹配、不区分大小写，wholeCell=true 要求整格相等。只改纯文本格，公式格与数值格即使命中也跳过（改了会毁掉公式或把数字变成文本），跳过数在回执里交代。回执 {replaced, occurrences, cells, truncated}；扫描上限 20000 格，单次最多替换 "
            + MAX_SHEET_REPLACEMENTS
            + " 格，超限缩小 range 分块做。\n"
            + "电子表格没有修订机制，写入即生效，改错了立刻 doc_undo。")
    public String sheet_find_replace(
            @P("查找内容（字面量，不是正则）") String find,
            @P("替换成什么；传空字符串表示删除命中的文本。不能省略") String replace,
            @P(value = "区域，如 'A1:D100'；不传用整个已用区域", required = false) String range,
            @P(value = "区分大小写，默认不区分", required = false) Boolean matchCase,
            @P(value = "整格匹配：true 时要求整格内容与 find 完全相等才替换，默认 false（包含匹配）", required = false) Boolean wholeCell,
            @P(value = "最多替换多少格，不传按上限；命中更多时提前停下并在返回值里标 truncated", required = false) Integer maxReplacements,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_find_replace called find={}, maxReplacements={}", LogSafe.chars(find), maxReplacements);
        if (find == null || find.isBlank()) {
            return "Error: 缺少 find 参数";
        }
        // 省略 replace 不等于「替换成空串」：那会把命中的内容静默删掉。要删就显式传空串。
        if (replace == null) {
            return "Error: 缺少 replace 参数（要把命中的文本删掉，请显式传空字符串 \"\"）";
        }
        if (find.equals(replace)) {
            return "Error: find 与 replace 相同，这次替换不会改变任何内容";
        }
        if (maxReplacements != null && (maxReplacements < 1 || maxReplacements > MAX_SHEET_REPLACEMENTS)) {
            return "Error: maxReplacements 需在 1 到 " + MAX_SHEET_REPLACEMENTS + " 之间（不传则按上限 "
                    + MAX_SHEET_REPLACEMENTS + "）";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("find", find);
            params.put("replace", replace);
            if (range != null && !range.isBlank()) params.put("range", range);
            if (matchCase != null) params.put("matchCase", matchCase);
            if (wholeCell != null) params.put("wholeCell", wholeCell);
            if (maxReplacements != null) params.put("maxReplacements", maxReplacements);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_find_replace", params);
        } catch (Exception e) {
            log.error("Failed to find and replace in sheet", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "管理命名区域", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】工作簿级命名区域管理。op=add 新建（name+range，range 所在工作表决定绑定表）、" +
          "remove 删除（name）、list 列出全部（默认）。命名后可在公式里直接用该名字代替单元格地址。")
    public String sheet_define_name(
            @P(value = "操作：add/remove/list，默认 list", required = false) String op,
            @P("命名区域名（add/remove 需要）") String name,
            @P("区域，如 'A1:C10'，仅 add 需要") String range,
            @P(value = "工作表名称或序号（0 开始），仅 add 需要；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_define_name called op={}, name={}", LogSafe.choice(op), LogSafe.chars(name));
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("op", op != null && !op.isBlank() ? op : "list");
            if (name != null && !name.isBlank()) params.put("name", name);
            if (range != null && !range.isBlank()) params.put("range", range);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_define_name", params);
        } catch (Exception e) {
            log.error("Failed to manage named range", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "保护/取消保护工作表", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】保护或取消保护当前工作表（防止误改）。密码可选，不传即无密码保护/取消。")
    public String sheet_protect_sheet(
            @P("操作：protect/unprotect") String action,
            @P(value = "密码，可选", required = false) String password,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_protect_sheet called action={}", LogSafe.choice(action));
        if (action == null || action.isBlank()) {
            return "Error: 缺少 action 参数（protect/unprotect）";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("action", action);
            if (password != null) params.put("password", password);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_protect_sheet", params);
        } catch (Exception e) {
            log.error("Failed to protect/unprotect sheet", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "行列分组", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】行列分组/大纲（可折叠展开的行列组）。op: group（分组）/ ungroup（取消分组）/ " +
          "show（展开明细）/ hide（折叠明细）；orient: rows（默认）/ cols，仅 group/ungroup 需要区分方向。")
    public String sheet_group_rows_cols(
            @P("操作：group/ungroup/show/hide") String op,
            @P("区域，如 'A2:A10'（覆盖到的整行/整列生效）") String range,
            @P(value = "方向：rows（默认）/cols，仅 group/ungroup 需要", required = false) String orient,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_group_rows_cols called op={}, range={}", LogSafe.choice(op), LogSafe.chars(range));
        if (range == null || range.isBlank()) {
            return "Error: 缺少 range 参数";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("op", op != null && !op.isBlank() ? op : "group");
            params.put("range", range);
            if (orient != null && !orient.isBlank()) params.put("orient", orient);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_group_rows_cols", params);
        } catch (Exception e) {
            log.error("Failed to group rows/cols", e);
            return "Error: " + e.getMessage();
        }
    }

    @ToolMeta(displayName = "插入数据透视表", category = "document", fileEffect = "MODIFIED")
    @Tool("【表格·结构】基础形态的数据透视表：按 rowFields 分组、对 dataField 求和。" +
          "rowFields 是逗号分隔的表头字段名（可多个，如 '部门,状态'），dataField 是要求和的表头字段名，" +
          "两者都必须与 sourceRange 首行表头文字完全一致。结果默认放在源区域右侧一列，可用 outputCell 指定起点单元格。" +
          "只支持这一种「行分组+求和」布局，不支持列字段/多数据字段/自定义汇总函数/筛选字段。")
    public String sheet_add_pivot_table(
            @P("源数据区域（含表头），如 'A1:D100'") String sourceRange,
            @P("逗号分隔的行分组字段名（须为源区域表头文字），如 '部门,状态'") String rowFields,
            @P("求和字段名（须为源区域表头文字）") String dataField,
            @P(value = "透视表放置起点单元格，不传默认放在源区域右侧", required = false) String outputCell,
            @P(value = "透视表名称，不传自动生成", required = false) String name,
            @P(value = "工作表名称或序号（0 开始）；不传用当前活动工作表", required = false) String sheet
    ) {
        log.info("Tool: sheet_add_pivot_table called sourceRange={}, rowFields={}, dataField={}", LogSafe.chars(sourceRange), LogSafe.chars(rowFields), LogSafe.chars(dataField));
        if (sourceRange == null || sourceRange.isBlank()) {
            return "Error: 缺少 sourceRange 参数";
        }
        if (rowFields == null || rowFields.isBlank()) {
            return "Error: 缺少 rowFields 参数";
        }
        if (dataField == null || dataField.isBlank()) {
            return "Error: 缺少 dataField 参数";
        }
        try {
            java.util.Map<String, Object> params = new java.util.HashMap<>();
            params.put("sourceRange", sourceRange);
            params.put("rowFields", rowFields);
            params.put("dataField", dataField);
            if (outputCell != null && !outputCell.isBlank()) params.put("outputCell", outputCell);
            if (name != null && !name.isBlank()) params.put("name", name);
            if (sheet != null && !sheet.isBlank()) params.put("sheet", sheet);
            return executeSheetCommand("sheet_add_pivot_table", params);
        } catch (Exception e) {
            log.error("Failed to add pivot table", e);
            return "Error: " + e.getMessage();
        }
    }

    // ==================== 调试工具 ====================

    // ==================== 辅助方法 ====================

    /**
     * 判断文件是否是可编辑的文档格式
     */
    private boolean isEditableDocument(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase();
        return lower.endsWith(".docx") || lower.endsWith(".doc")
                || lower.endsWith(".xlsx") || lower.endsWith(".xls")
                || lower.endsWith(".pptx") || lower.endsWith(".ppt");
    }

    /**
     * 判断文件是否是 doc_insert_image 支持的图片格式
     */
    private boolean isImageFile(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase();
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".gif") || lower.endsWith(".bmp") || lower.endsWith(".webp");
    }

    /**
     * doc_insert_image 超限时的等比压缩（尽调模块 P3 稳定性余项 #4，dev-board#100）。
     * 逐档降质量、降尺寸重新编码成 JPEG（worker 侧 insert_image 靠 GraphicProvider 按字节
     * 内容自解码，不依赖原始扩展名，压缩产物统一用 JPEG 不影响插入）；每一档缩放同时把
     * 图铺到白底再画——JPEG 不支持透明通道，PNG/GIF 若带透明区域直接转码会变黑底，铺白底
     * 是文档配图场景更合理的默认（等同大多数转换工具对"透明转不透明"的处理方式）。
     * 找到第一档能落在 limitBytes 以内的立即返回；全部档位都压不下去返回 null，
     * 调用方据此报错而不是把超限文件硬插进去。包内可见，供单测直接驱动边界情况
     * （用一个不可能达到的极小 limitBytes 逼真实压缩循环走"压不下去"分支）。
     */
    static byte[] compressImageToLimit(java.awt.image.BufferedImage img, long limitBytes) {
        double[] scales = {1.0, 0.75, 0.5, 0.35, 0.25};
        float[] qualities = {0.85f, 0.7f, 0.5f, 0.35f, 0.2f};
        for (double scale : scales) {
            java.awt.image.BufferedImage flat = flattenAndScale(img, scale);
            for (float q : qualities) {
                byte[] out;
                try {
                    out = encodeJpeg(flat, q);
                } catch (java.io.IOException e) {
                    continue;
                }
                if (out.length <= limitBytes) return out;
            }
        }
        return null;
    }

    /** 按 scale 等比缩放（1.0 = 不缩尺寸）并铺白底展平透明通道，供 JPEG 编码前调用。 */
    private static java.awt.image.BufferedImage flattenAndScale(java.awt.image.BufferedImage src, double scale) {
        int w = Math.max(1, (int) Math.round(src.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(src.getHeight() * scale));
        java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(src, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    private static byte[] encodeJpeg(java.awt.image.BufferedImage img, float quality) throws java.io.IOException {
        javax.imageio.ImageWriter writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpg").next();
        javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality(quality);
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (javax.imageio.stream.ImageOutputStream ios = javax.imageio.ImageIO.createImageOutputStream(baos)) {
            writer.setOutput(ios);
            writer.write(null, new javax.imageio.IIOImage(img, null, null), param);
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }
}

