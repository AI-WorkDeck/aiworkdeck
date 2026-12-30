// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.config.AiModelProperties;
import com.checkba.model.ai.TaskInfo;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.pack.NativePackService;
import com.checkba.service.pack.OptionalComponents;
import com.checkba.storage.StorageServiceFactory;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * PPTX 工具集
 * 
 * 提供 Agent 操作 PPT 的完整能力：
 * 1. 一键生成 PPTX（支持指定存放路径）
 * 2. 检查服务状态
 * 
 * 技术说明：
 * - 生成功能调用 banana-slides Python 微服务（Docker 容器）
 * - 生成的 PPTX 文件保存到指定目录并注册到数据库
 * - 用户可以通过文档编辑器打开和编辑生成的 PPT
 * - 支持进度流式推送到前端
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class PptxTools implements AgentToolComponent {

    /** PPT calls for a listed model sent through an old pptx component without the provider filter (#2274 option c). */
    static final java.util.concurrent.atomic.AtomicLong UNFILTERED_PPT_SENDS = new java.util.concurrent.atomic.AtomicLong();

    private final PptxServiceClient pptxServiceClient;
    private final ProjectFileService projectFileService;
    private final ProjectFileRepository projectFileRepository;
    private final EditorBridgeService editorBridgeService;
    private final StorageServiceFactory storageServiceFactory;
    private final AiModelProperties aiModelProperties;
    private final BackgroundTaskService backgroundTaskService;
    // AI PPT 的模型与密钥必须与 AI 对话同口径（供应商/默认模型/DB 密钥），不能只读 yml
    private final ChatModelFactory chatModelFactory;
    private final PlatformAiChannel platformAiChannel;

    private final com.checkba.storage.ProjectStorageResolver storageResolver;
    /**
     * 企业洁净版没有 pptx-service：这些工具整组不下发给模型（少浪费几轮试错，dev-board#1941）。
     * 仍然登记——经 XML 兜底路径调到时，拿到的是 {@link OptionalComponents#notIncludedText} 那句话。
     */
    @Override
    public boolean isAvailable() {
        return !OptionalComponents.byService("pptx-service").excluded();
    }

    // pptx-service 从 0.38.0 起不随安装包分发，改由 pptx-runtime 这个可选组件按需下载
    private final NativePackService packService;

    private static final Long AGENT_USER_ID = 10001L;

    /** 生成的文件在来源元数据里记着 PPT 服务的项目号，归属据此核。 */
    static final String SERVICE_PROJECT_META = "pptxServiceProjectId";

    /** 生成结果里「换了名字」那一行的行首；/ppt/generate 据此把这句话也写给用户看。 */
    public static final String RENAMED_LINE = "- 重名处理: ";

    /** 本次运行里建过的 PPT 服务项目 → 在哪个项目里建的（只出了大纲、还没有文件的只在这里）。 */
    private final java.util.Map<String, Long> serviceProjects = new java.util.concurrent.ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Value("${security.local-mode:false}")
    private boolean localMode;

    /** dev-board#3049: the implicit label of files the AI makes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.aigc.AigcFileLabels aigcLabels;

    public void setAigcLabelsForTest(com.checkba.service.aigc.AigcFileLabels labels) { this.aigcLabels = labels; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.OwnAiRouting ownAiRouting;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.OfficialImagePermits officialImagePermits;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    private String currentConversationIdForOfficialPermit() {
        ToolContext ctx = ToolContextHolder.get();
        if (ctx != null && ctx.conversationId() != null && !ctx.conversationId().isBlank()) {
            return ctx.conversationId();
        }
        return editorBridgeService.getCurrentConversationId();
    }

    private String activeOwnProviderId() {
        return ownAiRouting == null ? "" : ownAiRouting.activeProviderId();
    }

    /** 生成时的输出语言（zh/en/ja）：只补缺的页时照它出图，不退回中文。 */
    static final String LANGUAGE_META = "pptxLanguage";

    private void rememberServiceProject(String serviceProjectId, Long projectId, com.checkba.model.entity.ProjectFile file) {
        rememberServiceProject(serviceProjectId, projectId, file, null);
    }

    private void rememberServiceProject(String serviceProjectId, Long projectId, com.checkba.model.entity.ProjectFile file,
                                        String language) {
        if (serviceProjectId == null || serviceProjectId.isBlank() || projectId == null) return;
        serviceProjects.put(serviceProjectId, projectId);
        if (file == null) return;
        cn.hutool.json.JSONObject meta = file.getMetaJson() == null || file.getMetaJson().isBlank()
                ? new cn.hutool.json.JSONObject() : cn.hutool.json.JSONUtil.parseObj(file.getMetaJson());
        meta.set(SERVICE_PROJECT_META, serviceProjectId);
        if (language != null && !language.isBlank()) meta.set(LANGUAGE_META, language.trim());
        file.setMetaJson(meta.toString());
        projectFileRepository.save(file);
    }

    /**
     * 这个 PPT 服务项目是不是在当前项目里生成的；服务器上没有记录的算不是。
     * 单人桌面版只有本人，没有记录的也视为本人的。
     */
    private boolean ownsServiceProject(String serviceProjectId) {
        String id = serviceProjectId == null ? "" : serviceProjectId.trim();
        if (!id.matches("[A-Za-z0-9_-]{1,64}")) return false;
        ToolContext ctx = ToolContextHolder.get();
        Long projectId = ctx == null ? null : ctx.projectId();
        Long owner = serviceProjects.get(id);
        if (owner != null) return owner.equals(projectId);
        return localMode || projectId != null
                && projectFileRepository.existsByProjectIdAndMetaJsonContaining(projectId, "\"" + SERVICE_PROJECT_META + "\":\"" + id + "\"");
    }

    private static String serviceProjectNotFound(String serviceProjectId) {
        return "Error: " + com.checkba.service.LangText.of("当前项目里没有这份 PPT 的生成记录：" + serviceProjectId + "。请重新生成后再试。",
                "There is no record of this presentation in the current project: " + serviceProjectId + ". Generate it again first.");
    }

    // ==================== 文件管理工具 ====================

    // ==================== 服务检查工具 ====================

    /** 企业洁净版（dev-board#1941）不含 pptx-service：返回「本版本不含」的说明；其它版本返回 null。 */
    static String notIncludedInThisEdition() {
        if (!OptionalComponents.byService("pptx-service").excluded()) return null;
        return OptionalComponents.notIncludedText(
                "PPT 生成、配图素材生成与 PDF 版式转换", "PPT generation, image-asset generation and PDF layout conversion");
    }

    /**
     * 服务打不通时分两种情况处置：
     * - runtime pack 没装（0.38.0 起新装机器的常态）→ 发 component_required 引导下载，
     *   返回给模型的文本明说「已请用户确认下载」，模型不该再喊「稍后重试」；
     * - pack 装了只是进程没起 → 维持原状（重试是有意义的）。
     *
     * @return 已发提示则返回给模型的说明文本；不该发提示时返回 null
     */
    String promptComponentIfMissing(String trigger) {
        OptionalComponents.Entry e = OptionalComponents.byService("pptx-service");
        // 企业洁净版没有这个组件：没有可下载的包，不弹下载卡片，直接说明「本版本不含」（dev-board#1941）
        String notIncluded = notIncludedInThisEdition();
        if (notIncluded != null) return notIncluded;
        if (packService.isReady(e.packId())) return null;
        long sizeMb = packService.knownSizes(e.packId()).downloadBytes() / (1024 * 1024);
        editorBridgeService.sendComponentRequiredAction(
                e.packId(), e.service(), e.modelId(), sizeMb, e.featureKeys(), trigger);
        // 文案里刻意不出现「稍后重试」四个字（含在「不要说稍后重试」这类否定句里也不行）：
        // 模型抄工具返回文本是常态，出现即会被原样转述给用户，而组件没装时等下去毫无意义。
        return "本机的「PPT 生成与 PDF 转 Word」还没安装，已请用户确认下载（界面上已经弹出提示）。"
                + "用户确认后组件会自动装好并重新执行这一步，你现在不需要重复调用本工具，"
                + "也不要让用户等一会儿再试一次。这只影响 PPT 生成与 PDF 版式级转换，不影响读文件。";
    }

    /**
     * 可编辑导出额外依赖 mineru-runtime：版面分析（文字/表格的 bbox）由 pptx-service 转发给
     * 本机 MinerU 引擎做，pack 没装就必然失败。与 pptx 那份同一套处置：发 component_required
     * 引导下载，文案里不出现「稍后重试」。
     *
     * @return 已发提示则返回给模型的说明文本；不该发提示时返回 null
     */
    private String promptMineruIfMissing(String trigger) {
        OptionalComponents.Entry e = OptionalComponents.byService("mineru-service");
        if (packService.isReady(e.packId())) return null;
        long sizeMb = packService.knownSizes(e.packId()).downloadBytes() / (1024 * 1024);
        editorBridgeService.sendComponentRequiredAction(
                e.packId(), e.service(), e.modelId(), sizeMb, e.featureKeys(), trigger);
        return "本机的「扫描件 OCR 引擎（MinerU）」还没安装，可编辑导出要靠它做版面分析（认出文字块与表格），"
                + "已请用户确认下载（界面上已经弹出提示，含模型）。用户确认后组件会自动装好并重新执行这一步，"
                + "你现在不需要重复调用本工具，也不要让用户等一会儿再试一次。"
                + "在此之前只能导出纯图片版 PPT。";
    }

    /** dev-board#2226: the desktop tried to start the component and could not; its sentence tells the user what to do. */
    private static String startFailed(String sentence) {
        return "错误：" + sentence + "（这只影响 PPT 生成，不影响读文件与 OCR）";
    }

    // 管线前置步骤跟随收尾工具声明 LOWA（dev-board#1065 T-10）：这条管线的交付物是
    // pptx_generate 生成的演示文稿，而收尾那一步声明了 requiresHost = LOWA；大纲、改大纲、
    // 取页面、导出可编辑版这几步（后三个要的 serviceProjectId 只能来自 pptx_generate）
    // 在 Office / none 会话里可见的话，模型会陪用户走完几轮确认，走到最后一步才发现出不了稿。
    @ToolMeta(displayName = "检查PPT服务", category = "pptx", requiresHost = ToolMeta.Host.LOWA)
    @Tool("检查 PPTX 生成服务是否可用。在生成 PPT 之前应先调用此工具确认服务状态。")
    public String pptx_check_service() {
        log.info("Tool: pptx_check_service called");
        try {
            if (pptxServiceClient.isHealthy()) {
                return "PPTX 生成服务运行正常，可以开始生成 PPT。";
            }
            String prompt = promptComponentIfMissing("pptx_check_service");
            if (prompt != null) return prompt;
            String failure = pptxServiceClient.startFailure();
            if (failure != null) return startFailed(failure);
            return "PPTX 生成服务当前不可用（本机的 PPT 服务组件没有就绪）。请稍后重试；这只影响 PPT 生成，不影响读文件与 OCR。";
        } catch (Exception e) {
            log.error("Failed to check PPTX service", LogSafe.trace(e));
            return "错误：检查服务状态失败: " + e.getMessage() + "。这只影响 PPT 生成，不影响读文件与 OCR。";
        }
    }

    // 发完 sendPptConfigAction 就返回「等待用户操作...」，而那个配置界面只存在于桌面前端：
    // 插件会话里模型会停在这里等一个永远不会来的确认，整轮空转（审计 A9 最严重的一条）。
    @ToolMeta(displayName = "生成PPT演示文稿", category = "pptx", fileEffect = "ADDED", fileArg = "fileName",
              requiresHost = ToolMeta.Host.LOWA)
    @Tool("根据主题一键生成 PPTX 演示文稿。AI 将自动生成大纲、内容描述和幻灯片图片，最终输出可编辑的 PPTX 文件。"
            + "省略parentId则沿用本轮开始时打开文档所在目录，没有有效文档才用根目录；传0明确放根目录，指定其他位置时查询文件夹。"
            + "**生成之后要改内容或格式，一律用 doc_open_file 打开它，再用 slide_* 那套原语编辑**"
            + "（slide_get_overview 看结构、slide_set_shape_text 改文字、slide_format_text 改格式，页码都是 1 起）；"
            + "不要为了改几个字重新生成一遍。本工具只新建：同名时另存为带序号的新文件，已有文件不变；"
            + "用户要覆盖或更新已有的 PPT 时，同样打开它用 slide_* 改。")
    public String pptx_generate(
            @P("PPT 主题或详细描述，如：'AI 在法律行业的应用' 或 '公司年度总结报告，包含业绩、成就和未来规划'。"
                    + "根据用户的文件做时，把要用的内容原样写进来，并写明「只用这些材料，资料里没有的事实（当事人、立场、日期、金额、结论）不要写，"
                    + "推断的内容在页面上标明推断」；不要自己补充资料里没有的事实。"
                    + " Use only the provided material; mark anything inferred.") String topic,
            @P("项目 ID，生成的 PPTX 将关联到此项目") Long projectId,
            @P(value = "父文件夹 ID（可选；省略沿用本轮源文档目录，传0明确放根目录）。可以调用 doc_list_project_files(foldersOnly=true) 获取可用的文件夹 ID。", required = false) Long parentId,
            @P(value = "自定义文件名（可选，不含扩展名）。不指定则自动生成。", required = false) String fileName,
            @P(value = "PPT 风格描述（可选），如：'科技风'、'商务简约'、'学术正式'。留空则使用默认风格。", required = false) String style,
            @P(value = "输出语言：zh（中文，默认）、en（英文）、ja（日语）", required = false) String language
    ) {
        // 模型 ID 由 ToolRegistry 通过线程上下文透传（不暴露给 LLM 参数）
        return pptx_generate(topic, projectId, parentId, fileName, style, language, ToolContextHolder.currentModelId());
    }
    
    /**
     * 带 modelId 参数的 pptx_generate 内部版本
     * 用于从 AgentOrchestrator 调用时传递用户选择的模型
     */
    public String pptx_generate(String topic, Long projectId, Long parentId, 
                                String fileName, String style, String language, String modelId) {
        
        log.info("Tool: pptx_generate called (UI Interceptor), topic={}", LogSafe.chars(topic));

        String officialPermit = null;
        if (com.checkba.service.ai.own.OfficialImageConfirmation.isOwnAccountWithoutImage(ownAiRouting)) {
            officialPermit = com.checkba.service.ai.own.OfficialImageConfirmation.takeApprovedPermit(
                    currentConversationIdForOfficialPermit(),
                    com.checkba.service.ai.own.OfficialImagePermits.Action.DECK);
            if (officialPermit == null || officialPermit.isBlank()) {
                return "Error: " + com.checkba.service.ai.own.OfficialImageConfirmation.nonInteractiveRefusal(
                        activeOwnProviderId());
            }
        }

        // 组件没装就不要先弹生成配置弹窗：用户填完一堆选项才发现没引擎是最糟的顺序
        String prompt = promptComponentIfMissing("pptx_generate");
        if (prompt != null) return prompt;

        // 构造参数 Map
        java.util.Map<String, Object> params = new java.util.HashMap<>();
        params.put("topic", topic);
        params.put("projectId", projectId);
        params.put("parentId", parentId);
        params.put("fileName", fileName);
        params.put("style", style);
        params.put("language", language);
        params.put("modelId", modelId);
        
        // 发送 SSE 唤起 UI（官方生图许可仅经此事件传递，不进日志）
        editorBridgeService.sendPptConfigAction(params, officialPermit);
        
        return "已唤起 PPT 生成配置界面，请在界面上选择生成选项（可编辑版/纯图片版）并确认。等待用户操作...";
    }
    
    /** "Edition" value in the result: editable or picture deck (dev-board#2886). */
    static String editionLabel(com.checkba.service.ai.PptxServiceClient.PptxGenerationResult r) {
        return r.isEditable()
                ? com.checkba.service.LangText.of("可编辑版（文字/表格可直接修改）", "editable (text and tables can be edited)")
                : com.checkba.service.LangText.of("纯图片版", "picture deck (each slide is an image)");
    }

    /**
     * The paragraph about the edition (dev-board#2886). A picture deck the user chose is described plainly; only a
     * requested editable export that fell back says it failed, with the reason.
     */
    static String editionNote(com.checkba.service.ai.PptxServiceClient.PptxGenerationResult r) {
        if (r.isEditable()) {
            return com.checkba.service.LangText.of(
                    "**可编辑版本已生成**: 文件中的文字和表格可以直接在文档编辑器或 PowerPoint 中编辑。\n\n",
                    "**Editable deck generated**: the text and tables can be edited directly in the document editor or PowerPoint.\n\n");
        }
        if (!r.isEditableRequested()) {
            return com.checkba.service.LangText.of(
                    "**纯图片版**: 按所选生成了图片版，每页是一张图片，文字不能直接修改。"
                            + "如需可编辑版本，可以用 pptx_export_editable 导出，传入上面的 PPTX服务项目ID。\n\n",
                    "**Picture deck**: generated as chosen; each slide is an image, so the text cannot be edited directly. "
                            + "For an editable version, use pptx_export_editable with the PPTX service project ID above.\n\n");
        }
        return com.checkba.service.LangText.of(
                "**可编辑导出没有成功**: 这次存的是纯图片版（每页是一张图片）。原因：" + editableFailureReason(r) + "。"
                        + "可以稍后用 pptx_export_editable 重试，传入上面的 PPTX服务项目ID。\n\n",
                "**The editable export did not succeed**: this file is the picture deck (each slide is an image). Reason: "
                        + editableFailureReason(r) + ". You can retry later with pptx_export_editable and the PPTX service project ID above.\n\n");
    }

    private static String editableFailureReason(com.checkba.service.ai.PptxServiceClient.PptxGenerationResult r) {
        String detail = r.getEditableFailureDetail();
        String kind = r.getEditableFailureKind();
        if ("task_failed".equals(kind)) {
            return detail != null
                    ? com.checkba.service.LangText.of("导出任务报错（" + detail + "）", "the export task reported an error (" + detail + ")")
                    : com.checkba.service.LangText.of("导出任务失败或超时", "the export task failed or timed out");
        }
        if ("no_progress".equals(kind) || "no_download".equals(kind)) {
            return com.checkba.service.LangText.of("导出任务没有返回文件", "the export task returned no file");
        }
        if ("error".equals(kind)) {
            return com.checkba.service.LangText.of("导出服务出错", "the export service reported an error");
        }
        return com.checkba.service.LangText.of("原因未知", "unknown");
    }

    /**
     * 执行实际的 PPT 生成任务 (由 Controller 调用)
     * 
     * @param exportEditable 是否生成可编辑版本
     */
    public String performPptGenerationWithProgress(String topic, Long projectId, Long parentId, 
                                               String fileName, String style, String language, 
                                               String modelId, String conversationId, Long userId,
                                               boolean exportEditable) {
        return pptx_generate_internal(topic, projectId, parentId, fileName, style, language, 
                                       modelId, conversationId, userId, exportEditable);
    }
    
    /**
     * 带进度报告的 pptx_generate 版本
     * 用于从 AgentOrchestrator 调用时传递 conversationId 和 userId 以启用实时进度推送
     * 
     * @param conversationId SSE 连接的会话 ID，用于推送进度事件
     * @param userId 用户 ID，用于任务归属
     */
    // Old method removed or replaced above

    

    /**
     * pptx_generate 内部实现
     */
    private String pptx_generate_internal(String topic, Long projectId, Long parentId, 
                                          String fileName, String style, String language, 
                                          String modelId, String conversationId, Long userId,
                                          boolean exportEditable) {
        log.info("Info: pptx_generate_internal start, topic={}, editable={}", LogSafe.chars(topic), exportEditable);

        // 提到外层 try 之外声明：下面两条异常路径（DB 注册失败的内层 catch、方法级的外层 catch）
        // 都要在失败时把这个任务标成 failTask，否则 registerTask 登记的这条 RUNNING 永远留在
        // BackgroundTaskService 的三张表里——hasActiveTasks 恒为 true，前端进度卡永远转下去。
        String taskId = null;
        Path temp = null;
        // 直接调 /api/agent/ppt/generate 也会走到这里：洁净版说「本版本不含」，不说「稍后重试」
        String notIncluded = notIncludedInThisEdition();
        if (notIncluded != null) return notIncluded;
        try {
            // 检查服务
            if (!pptxServiceClient.isHealthy()) {
                String failure = pptxServiceClient.startFailure();
                if (failure != null) return startFailed(failure);
                return "错误：PPTX 生成服务当前不可用（本机的 PPT 服务组件没有就绪）。请稍后重试；这只影响 PPT 生成，不影响读文件与 OCR。";
            }
            
            // 验证父文件夹存在（如果指定）
            String folderPath = "";
            if (parentId != null) {
                try {
                    // 按传入的 projectId 核对，不读线程上的项目上下文：确认后的生成在后台线程上跑，那里没有
                    parentId = projectFileService.resolveParentId(projectId, parentId);
                    folderPath = getFileFolderPath(parentId, 
                            projectFileRepository.findByProjectIdOrderBySortOrderAsc(projectId));
                } catch (IllegalArgumentException notAFolderHere) {
                    return "错误：指定的父文件夹不存在或不是文件夹，ID=" + parentId;
                } catch (Exception e) {
                    return "错误：无法验证父文件夹，ID=" + parentId + ", " + e.getMessage();
                }
            }
            
            // 生成前先预检云端空间：无空间或已满时立即拒绝，避免耗费几分钟生成后才在登记阶段失败（dev-board#2706）
            try {
                projectFileService.requireCloudSpaceForNewFile(projectId);
            } catch (Exception e) {
                if (NewFileFailure.outOfSpace(e)) {
                    return NewFileFailure.writingError(e);
                }
                throw e;
            }

            // 确定文件名
            String finalFileName;
            if (StringUtils.hasText(fileName)) {
                // 移除可能的扩展名，确保以 .pptx 结尾
                finalFileName = fileName.replaceAll("\\.[pP][pP][tT][xX]?$", "") + ".pptx";
            } else {
                finalFileName = "presentation_" + System.currentTimeMillis() + ".pptx";
            }
            
            // 先写进同目录的临时文件，生成成功后再定名字（~$ 开头：文件夹监听、版本记录、检索与列目录都忽略）
            String requestedName = finalFileName.trim();
            Path folder = storageResolver.resolve(
                    projectFileService.availablePlace(projectId, parentId, requestedName).filePath()).getParent();
            Files.createDirectories(folder);
            temp = folder.resolve("~$awd-pptx-" + UUID.randomUUID() + ".tmp");

            // 构建模型配置（使用用户选择的模型）
            PptxServiceClient.ModelConfig modelConfig = buildModelConfig(modelId);
            
            // 调用服务生成
            log.info("Starting PPTX generation to: {}, using model: {}, exportEditable: {}", LogSafe.chars(temp), modelId, exportEditable);
            PptxServiceClient.PptxGenerationResult result;
            
            // 如果有 conversationId，使用带进度回调的版本（taskId 已提到外层 try 之外声明）
            if (conversationId != null && userId != null) {
                // 注册后台任务
                taskId = backgroundTaskService.registerTask(
                        conversationId, userId, TaskInfo.TaskType.PPTX_GENERATE, 
                        15 * 60  // 预估 15 分钟
                );
                
                final String finalTaskId = taskId;
                result = pptxServiceClient.generatePptxWithProgress(
                        topic,
                        language != null ? language : "zh",
                        style,
                        temp.toString(),
                        modelConfig,
                        exportEditable, // Use passed parameter
                        (progress, stage, message) -> {
                            // 通过 BackgroundTaskService 发送进度更新
                            backgroundTaskService.updateProgress(finalTaskId, progress, message, stage);
                        }
                );
            } else {
                // 无进度回调的同步版本
                result = pptxServiceClient.generatePptxSync(
                        topic,
                        language != null ? language : "zh",
                        style,
                        temp.toString(),
                        modelConfig,
                        exportEditable // Use passed parameter
                );
            }
            
            if (!result.isSuccess()) {
                if (taskId != null) {
                    backgroundTaskService.failTask(taskId, NewFileFailure.withoutPaths(result.getError()));
                }
                return "错误：PPTX 生成失败: " + NewFileFailure.withoutPaths(result.getError());
            }
            
            // 占位落盘与数据库登记放在同一事务里，消除 publish 看不到活跃事务占位或别人看不到它占位的并发窗口（dev-board#2706）
            long fileSize;
            try {
                if (aigcLabels != null) aigcLabels.stamp(temp, "pptx", "pptx-generate", userId, conversationId);
                fileSize = Files.size(temp);
            } catch (Exception e) {
                log.warn("Generated PPTX could not be measured in project {}", projectId, LogSafe.trace(e));
                String reason = com.checkba.service.LangText.of("PPT 已生成，但没能存进项目文件夹，已有的文件没有改动。请换一个文件名重新生成。",
                        "The presentation was generated but could not be saved to the project folder. Existing files were not changed. Generate it again with another file name.");
                if (taskId != null) backgroundTaskService.failTask(taskId, reason);
                return com.checkba.service.LangText.of("错误：", "Error: ") + reason;
            }

            ProjectFileService.NewFilePlace[] placedOut = new ProjectFileService.NewFilePlace[1];
            ProjectFile registered = null;
            try {
                ProjectFile pf = registered = publishAndRegister(temp, projectId, parentId, requestedName, fileSize, placedOut);
                String savedName = StringUtils.hasText(pf.getName()) ? pf.getName()
                        : (placedOut[0] != null ? placedOut[0].name() : requestedName);
                finalFileName = savedName;

                rememberServiceProject(result.getProjectId(), projectId, pf, language != null ? language : "zh");
                log.info("PPTX registered to database: id={}, name={}, parentId={}", 
                        pf.getId(), LogSafe.chars(savedName), parentId);
                
                String locationInfo = folderPath.isEmpty()
                        ? com.checkba.service.LangText.of("项目根目录", "project root") : folderPath;
                
                StringBuilder successMsg = new StringBuilder();
                // 有页没出图时不报成功：说清缺哪几页（页数是文件里实际的幻灯片数）
                successMsg.append(com.checkba.service.ai.PptOutcome.partialHeader(result));
                successMsg.append(String.format(
                        (!result.isPartial() ? "PPTX 生成成功！\n" : "") +
                        "- 文件名: %s\n" +
                        "- 页数: %d\n" +
                        "- 文件 ID: %d\n" +
                        "%s%s\n" +
                        "%s%s\n" +
                        "%s%s\n",
                        savedName, result.getPagesCount(), pf.getId(),
                        com.checkba.service.LangText.of("- 存放位置: ", "- Location: "), locationInfo,
                        com.checkba.service.LangText.of("- PPTX服务项目ID: ", "- PPTX service project ID: "), result.getProjectId(),
                        com.checkba.service.LangText.of("- 版本类型: ", "- Edition: "), editionLabel(result)
                ));
                
                if (!savedName.equals(requestedName)) {
                    successMsg.append(RENAMED_LINE).append(com.checkba.service.LangText.of(
                            "“" + requestedName + "”这个名字已被占用（项目里、回收站里或项目文件夹里已有同名文件），这次存成了“"
                                    + savedName + "”，原来的文件没有改动。",
                            "The name “" + requestedName + "” is already in use (in the project, its recycle bin or the folder on disk), so this one was saved as “"
                                    + savedName + "”. The existing file was not changed.")).append("\n");
                }

                // 添加警告信息（如有）
                if (result.getWarnings() != null && !result.getWarnings().isEmpty()) {
                    successMsg.append(com.checkba.service.LangText.of("\n**注意**:\n", "\n**Note**:\n"));
                    for (String w : result.getWarnings()) {
                         successMsg.append("- ").append(w).append("\n");
                    }
                }
                
                // 通知本次请求的会话刷新文件列表：这里在后台线程上，不能从线程取会话
                editorBridgeService.sendClientAction("refresh_files", conversationId, null);
                
                successMsg.append(com.checkba.service.LangText.of("\n文件已显示在项目文件树中。\n\n",
                        "\nThe file is now in the project file tree.\n\n"));
                successMsg.append(editionNote(result));
                successMsg.append(com.checkba.service.LangText.of(
                        "**页面修改**: 可以使用以下工具进行修改：\n"
                                + "- pptx_get_project_pages: 查看所有页面\n"
                                + "- pptx_outline(action=refine): 修改大纲结构（增删页面）\n"
                                + "- 在编辑器中打开生成的文件后，用 slide_get_page 查看、slide_* 工具修改文本与格式（可编辑版适用）",
                        "**Editing pages**: use these tools:\n"
                                + "- pptx_get_project_pages: list all pages\n"
                                + "- pptx_outline(action=refine): change the outline (add or remove pages)\n"
                                + "- after opening the file in the editor, slide_get_page to view and slide_* tools to change text and formatting (editable edition only)"));
                
                // 标记后台任务完成
                if (taskId != null) {
                    backgroundTaskService.completeTask(taskId, result.getProjectId());
                }
                
                return successMsg.toString();
                
            } catch (PublishPlaceException pe) {
                // 异常文字里有服务器路径，不回给用户
                log.warn("Generated PPTX could not be placed in project {}", projectId, LogSafe.trace(pe.getCause()));
                String reason = !folderStillThere(projectId, parentId)
                        ? com.checkba.service.LangText.of("PPT 已生成，但目标文件夹已不在项目里，没有存进项目。请换一个文件夹重新生成。",
                                "The presentation was generated, but the target folder is no longer in the project, so it was not saved. Generate it again in another folder.")
                        : com.checkba.service.LangText.of("PPT 已生成，但没能存进项目文件夹，已有的文件没有改动。请换一个文件名重新生成。",
                                "The presentation was generated but could not be saved to the project folder. Existing files were not changed. Generate it again with another file name.");
                if (taskId != null) backgroundTaskService.failTask(taskId, reason);
                return com.checkba.service.LangText.of("错误：", "Error: ") + reason;
            } catch (Exception e) {
                // 登记已经成功、收尾（写入元数据、通知前端等）才出错：文件是好的，如实说明，绝不能删。
                // 首行与「- 」各行是 PptOutcome 认结果用的格式，不能换成别的写法，否则界面会报失败
                if (registered != null) {
                    log.error("PPTX saved, but finishing up failed", LogSafe.trace(e));
                    if (taskId != null) {
                        try { backgroundTaskService.completeTask(taskId, result.getProjectId()); }
                        catch (Exception ignore) { log.warn("completeTask failed after PPTX registration", LogSafe.trace(ignore)); }
                    }
                    String savedName = StringUtils.hasText(registered.getName()) ? registered.getName()
                            : (placedOut[0] != null ? placedOut[0].name() : finalFileName);
                    StringBuilder fallback = new StringBuilder();
                    fallback.append(com.checkba.service.ai.PptOutcome.partialHeader(result))
                            .append(result.isPartial() ? "" : "PPTX 生成成功！\n")
                            .append("- 文件名: ").append(savedName).append("\n")
                            .append("- 页数: ").append(result.getPagesCount()).append("\n")
                            .append("- 文件 ID: ").append(registered.getId()).append("\n")
                            .append(com.checkba.service.LangText.of("- PPTX服务项目ID: ", "- PPTX service project ID: "))
                            .append(result.getProjectId()).append("\n");
                    if (!savedName.equals(requestedName)) {
                        fallback.append(RENAMED_LINE).append(com.checkba.service.LangText.of(
                                "“" + requestedName + "”这个名字已被占用（项目里、回收站里或项目文件夹里已有同名文件），这次存成了“"
                                        + savedName + "”，原来的文件没有改动。",
                                "The name “" + requestedName + "” is already in use (in the project, its recycle bin or the folder on disk), so this one was saved as “"
                                        + savedName + "”. The existing file was not changed.")).append("\n");
                    }
                    fallback.append("界面可能没有自动更新，刷新文件列表就能看到；不要重新生成。");
                    return fallback.toString();
                }
                // 文件已生成但注册失败：任务对用户而言并未真正完成（文件不在项目文件树里可用），
                // 之前这里直接 return，taskId 那条 RUNNING 记录永远留在 BackgroundTaskService 里。
                log.warn("PPTX file created but DB registration failed", LogSafe.trace(e));
                String failedName = placedOut[0] != null ? placedOut[0].name() : finalFileName;
                if (NewFileFailure.outOfSpace(e)) {
                    String msg = NewFileFailure.writingError(e);
                    if (taskId != null) backgroundTaskService.failTask(taskId, msg);
                    return msg;
                }
                if (taskId != null) {
                    backgroundTaskService.failTask(taskId, "PPTX 已生成但注册到数据库失败: " + NewFileFailure.detail(e));
                }
                return String.format(
                        "错误：PPTX 已生成但注册到数据库失败。\n" +
                        "- 文件名: %s\n" +
                        "- 页数: %d\n" +
                        "- 错误: %s",
                        failedName, result.getPagesCount(), NewFileFailure.detail(e)
                );
            }

        } catch (com.checkba.service.account.AccountException e) {
            if (taskId != null) backgroundTaskService.failTask(taskId, e.getMessage());
            throw e;
        } catch (com.checkba.exception.FeatureNotConfiguredException e) {
            // 没配好 / 组件过旧：开头带上 feature，界面据此说清该去哪儿处理（PptOutcome）
            if (taskId != null) backgroundTaskService.failTask(taskId, e.getMessage());
            return com.checkba.service.ai.PptOutcome.notStarted(e.getFeature(), e.getMessage());
        } catch (Exception e) {
            // 同上：这条外层 catch 覆盖服务不可用/网络失败等更早期的异常，taskId 若已注册
            // 同样必须标失败，否则这条 RUNNING 记录永远回收不了（本条是 dev-board#74 的触发场景：
            // AI 调 pptx_generate、pptx-service 网络失败）。
            log.error("PPTX generation failed", LogSafe.trace(e));
            if (taskId != null) {
                backgroundTaskService.failTask(taskId, NewFileFailure.detail(e));
            }
            return "错误：PPTX 生成过程中出错: " + NewFileFailure.detail(e);
        } finally {
            try {
                if (temp != null) Files.deleteIfExists(temp);
            } catch (java.io.IOException e) {
                log.warn("Could not remove a temporary PPTX of project {}", projectId, LogSafe.trace(e));
            }
        }
    }

    /** 目标文件夹现在还能不能放文件，与生成入口、availablePlace 同一个判断。 */
    private boolean folderStillThere(Long projectId, Long parentId) {
        try {
            projectFileService.resolveParentId(projectId, parentId);
            return true;
        } catch (IllegalArgumentException gone) {
            return false;
        }
    }

    private static final class PublishPlaceException extends RuntimeException {
        PublishPlaceException(Throwable cause) { super(cause); }
    }

    /**
     * 把占位落盘（publish）和数据库登记放进同一事务里：事务内 availablePlace 会真正占住 pathClaims，
     * 直到提交或回滚清理完才释放，消除并发看不到占位的窗口（dev-board#2706）。
     * 回滚清理前先核对文件内容（用户已替换的不删），并以独立新事务查登记，且在外层事务释放连接后兜底再清一次，
     * 避免数据库提交断线时在磁盘留下未登记文件。
     */
    private ProjectFile publishAndRegister(Path temp, Long projectId, Long parentId, String requestedName,
                                           long fileSize, ProjectFileService.NewFilePlace[] placedOut) throws java.io.IOException {
        String wpsId = "pptx_" + System.currentTimeMillis() + "_" + java.util.UUID.randomUUID().toString().substring(0, 8);
        byte[] expectedSha256 = sha256(temp);
        ProjectFileService.NewFilePlace[] placed = (placedOut != null && placedOut.length > 0)
                ? placedOut : new ProjectFileService.NewFilePlace[1];
        Path[] localPathOut = new Path[1];
        java.util.concurrent.atomic.AtomicBoolean cleaned = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.function.Supplier<ProjectFile> work = () -> {
            // 官方云在事务内先拿所有者写锁（不重复查余额），桌面/自托管在同一事务内占住 pathClaims（dev-board#2706）
            projectFileService.lockProjectForNewFile(projectId);
            ProjectFileService.NewFilePlace place;
            try {
                place = publish(temp, projectId, parentId, requestedName);
            } catch (Exception e) {
                throw new PublishPlaceException(e);
            }
            placed[0] = place;
            Path localPath = storageResolver.resolve(place.filePath());
            localPathOut[0] = localPath;
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override public int getOrder() { return LOWEST_PRECEDENCE - 1; }
                            @Override public void afterCompletion(int status) {
                                if (status != STATUS_COMMITTED) {
                                    if (removeUnregistered(projectId, parentId, place.name(), localPath, fileSize, expectedSha256)) {
                                        cleaned.set(true);
                                    }
                                }
                            }
                        });
            }
            try {
                return projectFileService.createOrUpdateFile(
                        projectId, parentId, place.name(), "pptx",
                        fileSize, place.filePath(), wpsId, AGENT_USER_ID);
            } catch (RuntimeException e) {
                if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                    if (removeUnregistered(projectId, parentId, place.name(), localPath, fileSize, expectedSha256)) {
                        cleaned.set(true);
                    }
                }
                throw e;
            }
        };
        if (transactionManager != null) {
            try {
                return new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> work.get());
            } catch (RuntimeException e) {
                // 外层事务已结束且原连接已释放：若 afterCompletion 中因断线等原因没清掉，再清一次
                if (placed[0] != null && localPathOut[0] != null && !cleaned.get()) {
                    removeUnregistered(projectId, parentId, placed[0].name(), localPathOut[0], fileSize, expectedSha256);
                }
                throw e;
            }
        }
        return work.get();
    }

    /** 把生成好的文件放到一个空着的名字上：先建空文件占住名字（已存在就重新取名），再原子换成正文。 */
    private ProjectFileService.NewFilePlace publish(Path temp, Long projectId, Long parentId, String name) throws java.io.IOException {
        for (int attempt = 1; ; attempt++) {
            ProjectFileService.NewFilePlace place = projectFileService.availablePlace(projectId, parentId, name);
            Path target = storageResolver.resolve(place.filePath());
            Files.createDirectories(target.getParent());
            try {
                Files.createFile(target);
            } catch (java.nio.file.FileAlreadyExistsException taken) {
                if (attempt == 20) throw taken;
                continue;
            }
            try {
                Files.move(temp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                return place;
            } catch (java.io.IOException | RuntimeException e) {
                Files.deleteIfExists(target);
                throw e;
            }
        }
    }

    /**
     * 新文件要落进的那个文件夹里的临时文件（~$ 开头，文件夹监听、版本记录、检索都忽略）。必须和目标同一个文件夹：
     * 定名时是原子改名，跨盘（系统临时目录在 C:、项目在 D: 或外接盘）做不了。
     */
    Path tempNextTo(Long projectId, Long parentId, String name) throws java.io.IOException {
        Path folder = storageResolver.resolve(projectFileService.availablePlace(projectId, parentId, name).filePath()).getParent();
        Files.createDirectories(folder);
        return folder.resolve("~$awd-pptx-" + UUID.randomUUID() + ".tmp");
    }

    /** 补好的那份沿用原文件的 AIGC 标识；原文件没有（旧版本生成的）就按新生成的文件算（dev-board#3049）。 */
    void labelRegeneratedDeck(com.checkba.model.entity.ProjectFile original, Path temp, Long userId, String conversationId) {
        if (aigcLabels == null) return;
        aigcLabels.carry(storageResolver.resolve(original.getFilePath()), "pptx", temp, "pptx");
        aigcLabels.stamp(temp, "pptx", "pptx-complete", userId, conversationId);
    }

    /**
     * 补好缺页的整份演示文稿存成一个新文件（同一文件夹、不占用已有名字），原文件不动：
     * 原文件生成后可能被用户或 AI 改过，编辑器里也可能有没保存的修改，整份覆盖会把这些改动冲掉。
     */
    com.checkba.model.entity.ProjectFile saveRegeneratedDeck(Path temp, Long projectId, Long parentId, String name,
                                                              String serviceProjectId, String language) throws java.io.IOException {
        long size = Files.size(temp);
        ProjectFile pf;
        try {
            pf = publishAndRegister(temp, projectId, parentId, name, size, null);
        } catch (PublishPlaceException pe) {
            if (pe.getCause() instanceof java.io.IOException io) throw io;
            if (pe.getCause() instanceof RuntimeException re) throw re;
            throw new java.io.IOException(pe.getCause());
        }
        // 登记已经成功：元数据记失败只记日志，绝不把成功说成失败或删文件（dev-board#2706）
        try {
            rememberServiceProject(serviceProjectId, projectId, pf, language);
        } catch (Exception e) {
            log.warn("Completed PPTX saved (id={}), but could not record PPTX service project metadata", pf.getId(), LogSafe.trace(e));
        }
        return pf;
    }

    /**
     * 没登记成的新文件删掉：先比对内容（用户已换过文件则不动），再用独立新事务查库（避开已断开的原连接），
     * 项目里已有这个名字的登记（含回收站）或查不了时留着。返回 true 表示本次已明确处理（删除、保留或本就不存在）。
     */
    private boolean removeUnregistered(Long projectId, Long parentId, String name, Path file,
                                       long expectedSize, byte[] expectedSha256) {
        try {
            if (!Files.exists(file)) return true;
            if (expectedSha256 != null && !matchesWrittenFile(file, expectedSize, expectedSha256)) return true;
            boolean registered = isRegisteredInFreshTx(projectId, parentId, name);
            if (registered) return true;
            if (expectedSha256 != null && !matchesWrittenFile(file, expectedSize, expectedSha256)) return true;
            Files.deleteIfExists(file);
            return true;
        } catch (Exception e) {
            log.warn("Could not remove the unregistered PPTX of project {}", projectId, LogSafe.trace(e));
            return false;
        }
    }

    private boolean isRegisteredInFreshTx(Long projectId, Long parentId, String name) {
        if (transactionManager != null) {
            var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            tx.setReadOnly(true);
            return Boolean.TRUE.equals(tx.execute(status ->
                    projectFileRepository.existsByProjectIdAndParentIdAndNameIncludingDeleted(projectId, parentId, name)));
        }
        return projectFileRepository.existsByProjectIdAndParentIdAndNameIncludingDeleted(projectId, parentId, name);
    }

    private static boolean matchesWrittenFile(Path file, long expectedSize, byte[] expectedSha256) throws java.io.IOException {
        if (!Files.exists(file) || Files.size(file) != expectedSize) return false;
        return java.util.Arrays.equals(sha256(file), expectedSha256);
    }

    private static byte[] sha256(Path file) throws java.io.IOException {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) md.update(buf, 0, n);
                }
            }
            return md.digest();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    @ToolMeta(displayName = "PPT大纲", category = "pptx", requiresHost = ToolMeta.Host.LOWA, access = ToolMeta.Access.WRITE)
    @Tool("生成或修改 PPT 大纲（不生成完整 PPT），让用户先审阅大纲结构，确认后再用 pptx_generate 生成。action: create 按主题生成大纲，refine 按自然语言要求修改已有大纲。\n"
          + "create 需 topic，返回服务项目 ID；refine 需 serviceProjectId（create 返回的）与 userRequirement，可增删页面、合并页面、调整顺序。")
    public String pptx_outline(
            @P("create=生成大纲 / refine=修改大纲") String action,
            @P(value = "PPT 主题或详细描述，仅 action=create 用", required = false) String topic,
            @P(value = "输出语言：zh（中文，默认）、en（英文）、ja（日语）", required = false) String language,
            @P(value = "PPTX 服务中的项目 ID（create 返回的），仅 action=refine 用", required = false) String serviceProjectId,
            @P(value = "用户的修改要求，如：'增加一页关于市场分析的内容'、'把第3页和第4页合并'、'删除结论页'，仅 action=refine 用", required = false) String userRequirement
    ) {
        String notIncluded = notIncludedInThisEdition();
        if (notIncluded != null) return notIncluded;
        if (com.checkba.service.ai.own.OfficialImageConfirmation.isOwnAccountWithoutImage(ownAiRouting)) {
            return "Error: " + com.checkba.service.ai.own.OfficialImageConfirmation.outlineOrEditableRefusal(
                    activeOwnProviderId());
        }
        String a = action == null ? "" : action.trim().toLowerCase(java.util.Locale.ROOT);
        if ("create".equals(a)) {
            if (topic == null || topic.isBlank()) return "Error: action=create 需要 topic 参数（PPT 主题）";
            // 模型 ID 由 ToolRegistry 通过线程上下文透传
            return pptx_generate_outline(topic, language, ToolContextHolder.currentModelId());
        }
        if ("refine".equals(a)) {
            if (serviceProjectId == null || serviceProjectId.isBlank() || userRequirement == null || userRequirement.isBlank()) {
                return "Error: action=refine 需要 serviceProjectId（action=create 返回的服务项目 ID）与 userRequirement";
            }
            if (!ownsServiceProject(serviceProjectId)) return serviceProjectNotFound(serviceProjectId);
            return refineOutline(serviceProjectId, userRequirement, language);
        }
        return "Error: action 须为 create 或 refine";
    }

    /**
     * 带 modelId 参数的 pptx_generate_outline 内部版本
     */
    public String pptx_generate_outline(String topic, String language, String modelId) {
        log.info("Tool: pptx_generate_outline called, topic={}, modelId={}", 
                LogSafe.chars(topic), LogSafe.chars(modelId));
        
        try {
            // 检查服务
            if (!pptxServiceClient.isHealthy()) {
                String failure = pptxServiceClient.startFailure();
                if (failure != null) return startFailed(failure);
                return "错误：PPTX 生成服务当前不可用（本机的 PPT 服务组件没有就绪）。请稍后重试。";
            }
            
            // 创建项目
            String serviceProjectId = pptxServiceClient.createProject(topic);
            ToolContext ctx = ToolContextHolder.get();
            rememberServiceProject(serviceProjectId, ctx == null ? null : ctx.projectId(), null);
            
            // 构建模型配置（使用用户选择的模型）
            PptxServiceClient.ModelConfig modelConfig = buildModelConfig(modelId);
            
            // 生成大纲（传递模型配置）
            cn.hutool.json.JSONArray pages = pptxServiceClient.generateOutline(
                    serviceProjectId, 
                    language != null ? language : "zh",
                    modelConfig
            );
            
            // 格式化输出
            StringBuilder sb = new StringBuilder();
            sb.append("PPTX 大纲生成成功！共 ").append(pages.size()).append(" 页：\n\n");
            sb.append("服务项目 ID: ").append(serviceProjectId).append("\n\n");
            
            for (int i = 0; i < pages.size(); i++) {
                cn.hutool.json.JSONObject page = pages.getJSONObject(i);
                cn.hutool.json.JSONObject outlineContent = page.getJSONObject("outline_content");
                
                if (outlineContent != null) {
                    String title = outlineContent.getStr("title", "未命名");
                    sb.append("第 ").append(i + 1).append(" 页: ").append(title).append("\n");
                    
                    cn.hutool.json.JSONArray points = outlineContent.getJSONArray("points");
                    if (points != null) {
                        for (int j = 0; j < points.size(); j++) {
                            sb.append("  - ").append(points.getStr(j)).append("\n");
                        }
                    }
                    sb.append("\n");
                }
            }
            
            sb.append("如需继续生成完整 PPT，请使用 pptx_generate 工具。");
            
            return sb.toString();
            
        } catch (com.checkba.service.account.AccountException e) {
            throw e;
        } catch (Exception e) {
            log.error("PPTX outline generation failed", LogSafe.trace(e));
            return "错误：大纲生成失败: " + e.getMessage();
        }
    }

    // ==================== 存量 PPTX 格式识别与操作（/api/pptx/*） ====================
    // 注：曾有 pptx_smart_modify（编辑器桥 ppt_* 命令分支 + /edit-pptx-slide AI 改图分支），
    // 两条路径均已失效（前端明确拒绝 ppt_*、服务端点不存在），随本组工具上线一并下线。
    // 纯图像页的 AI 改图能力本期不恢复。

    @ToolMeta(displayName = "读取PPT格式", category = "pptx")
    @Tool("读取 PPTX 文件的结构化内容与格式全览（直接读文件，无需在编辑器中打开）。" +
          "返回每页每个形状（shape）的段落/run 文本及其格式：字体、中文字体、字号、粗体/斜体/下划线/删除线、" +
          "高亮、颜色、对齐、行距、段距、项目符号，以及表格的行列与单元格内容。" +
          "所有定位索引（slide/shape/paragraph/run/row/col）从 0 开始。" +
          "本工具只做只读检查，适合没有在编辑器里打开的文件；" +
          "已在编辑器中打开的 PPTX 请用 slide_get_page 查看、用 slide_* 工具修改。")
    public String pptx_inspect_format(
            @P("文件 ID（从 doc_list_project_files 获取）") Long fileId,
            @P(value = "页码（从 0 开始，可选）。指定后只返回该页（推荐，输出更精简）；传 null 返回全部页", required = false) Integer slideIndex
    ) {
        log.info("Tool: pptx_inspect_format called, fileId={}, slideIndex={}", fileId, slideIndex);
        String notIncluded = notIncludedInThisEdition();
        if (notIncluded != null) return notIncluded;
        try {
            ProjectFile file = ToolFileGuard.inProject(projectFileService, fileId);
            if (file == null) {
                return ToolFileGuard.notInProject(fileId);
            }
            if (!isPptxFile(file.getName())) {
                return "Error: 该文件不是 PPTX 格式: " + file.getName();
            }
            Path localPath = storageResolver.resolve(file.getFilePath());
            if (!Files.exists(localPath)) {
                return "Error: 文件不存在于本地磁盘: " + localPath;
            }
            cn.hutool.json.JSONObject data = pptxServiceClient.inspectPptx(localPath.toString());

            if (slideIndex != null) {
                int slideCount = data.getInt("slide_count", 0);
                if (slideIndex < 0 || slideIndex >= slideCount) {
                    return String.format("Error: 页码越界 slideIndex=%d（共 %d 页，从 0 开始）", slideIndex, slideCount);
                }
                cn.hutool.json.JSONArray slides = data.getJSONArray("slides");
                cn.hutool.json.JSONObject filtered = new cn.hutool.json.JSONObject();
                filtered.set("slide_count", slideCount);
                filtered.set("page_size_pt", data.get("page_size_pt"));
                filtered.set("format_semantics", data.get("format_semantics"));
                filtered.set("slides", new cn.hutool.json.JSONArray().set(slides.getJSONObject(slideIndex)));
                return filtered.toString();
            }
            return data.toString();

        } catch (Exception e) {
            log.error("Failed to inspect PPTX format", LogSafe.trace(e));
            return "错误：读取 PPT 格式失败: " + e.getMessage();
        }
    }

    // ==================== PPTX 编辑工具 ====================

    @ToolMeta(requiresHost = ToolMeta.Host.LOWA)
    @Tool("获取项目中的所有页面信息。返回每个页面的 ID、标题、状态和缩略图 URL。")
    public String pptx_get_project_pages(
            @P("PPTX 服务中的项目 ID") String serviceProjectId
    ) {
        log.info("Tool: pptx_get_project_pages called, projectId={}", LogSafe.id(serviceProjectId));
        String notIncluded = notIncludedInThisEdition();
        if (notIncluded != null) return notIncluded;
        if (!ownsServiceProject(serviceProjectId)) return serviceProjectNotFound(serviceProjectId);
        
        try {
            cn.hutool.json.JSONObject projectInfo = pptxServiceClient.getProjectWithPages(serviceProjectId);
            cn.hutool.json.JSONArray pages = projectInfo.getJSONArray("pages");
            
            if (pages == null || pages.isEmpty()) {
                return "项目中没有页面。请先使用 pptx_generate 生成 PPT。";
            }
            
            StringBuilder sb = new StringBuilder("项目页面列表 (共 " + pages.size() + " 页):\n\n");
            
            for (int i = 0; i < pages.size(); i++) {
                cn.hutool.json.JSONObject page = pages.getJSONObject(i);
                String pageId = page.getStr("id");
                String title = "未命名";
                cn.hutool.json.JSONObject outlineContent = page.getJSONObject("outline_content");
                if (outlineContent != null) {
                    title = outlineContent.getStr("title", "未命名");
                }
                String status = page.getStr("status", "UNKNOWN");
                String imagePath = page.getStr("generated_image_path");
                
                sb.append(String.format("第 %d 页:\n", i + 1));
                sb.append(String.format("  - ID: %s\n", pageId));
                sb.append(String.format("  - 标题: %s\n", title));
                sb.append(String.format("  - 状态: %s\n", status));
                sb.append(String.format("  - 有图片: %s\n\n", imagePath != null ? "是" : "否"));
            }
            
            sb.append("要修改页面，请在编辑器中打开生成的 PPTX 后用 slide_* 工具修改，或用 pptx_outline(action=refine) 调整大纲。");
            return sb.toString();
            
        } catch (Exception e) {
            log.error("Failed to get project pages", LogSafe.trace(e));
            return "错误：获取项目页面失败: " + e.getMessage();
        }
    }

    private String refineOutline(
            String serviceProjectId,
            String userRequirement,
            String language
    ) {
        log.info("Tool: pptx_outline(refine) called, projectId={}, requirement={}", 
                LogSafe.id(serviceProjectId), LogSafe.chars(userRequirement));
        
        try {
            cn.hutool.json.JSONObject result = pptxServiceClient.refineOutline(
                    serviceProjectId, 
                    userRequirement, 
                    language != null ? language : "zh",
                    buildModelConfig(ToolContextHolder.currentModelId())
            );
            
            cn.hutool.json.JSONArray pages = result.getJSONArray("pages");
            
            StringBuilder sb = new StringBuilder("大纲修改成功！\n\n");
            sb.append("新的大纲结构 (共 ").append(pages.size()).append(" 页):\n");
            
            for (int i = 0; i < pages.size(); i++) {
                cn.hutool.json.JSONObject page = pages.getJSONObject(i);
                cn.hutool.json.JSONObject outlineContent = page.getJSONObject("outline_content");
                String title = outlineContent != null ? outlineContent.getStr("title", "未命名") : "未命名";
                sb.append(String.format("%d. %s\n", i + 1, title));
            }
            
            sb.append("\n修改后需要重新生成描述和图片。可以使用以下工具：\n");
            sb.append("- pptx_regenerate_descriptions: 重新生成页面描述\n");
            sb.append("- pptx_regenerate_images: 重新生成页面图片\n");
            
            return sb.toString();
            
        } catch (Exception e) {
            log.error("Failed to refine outline", LogSafe.trace(e));
            return "错误：大纲修改失败: " + e.getMessage();
        }
    }

    @ToolMeta(requiresHost = ToolMeta.Host.LOWA)
    @Tool("导出可编辑的 PPTX 文件。与普通导出（整页图片）不同，此功能会对每页做版面分析，"
          + "把标题与正文还原成可编辑文本框，表格与图片按原位置作为独立元素放回（纯本机识别时表格通常仍是图块）。"
          + "需要本机两个组件都已就绪：「PPT 生成与 PDF 转 Word」负责导出，「扫描件 OCR 引擎（MinerU）」负责版面分析——"
          + "全程在本机跑，内容不出这台电脑，不需要任何云端账号或 token；组件缺失时本工具会引导用户下载。"
          + "导出结果保存到当前项目根目录（同名不覆盖，自动加序号）。"
          + "这是 beta 功能：版面复杂的页面可能提取不全，导出后提示用户核对。")
    public String pptx_export_editable(
            @P("PPTX 服务中的项目 ID") String serviceProjectId,
            @P(value = "导出文件名（不含扩展名，可选）", required = false) String filename,
            @P(value = "使用的 AI 模型 ID（可选，用于生成干净背景图）", required = false) String modelId
    ) {
        log.info("Tool: pptx_export_editable called, projectId={}, filename={}, modelId={}", 
                LogSafe.id(serviceProjectId), LogSafe.chars(filename), LogSafe.chars(modelId));

        if (com.checkba.service.ai.own.OfficialImageConfirmation.isOwnAccountWithoutImage(ownAiRouting)) {
            return "Error: " + com.checkba.service.ai.own.OfficialImageConfirmation.outlineOrEditableRefusal(
                    activeOwnProviderId());
        }

        // 两个组件缺任一都走不通：先 pptx（导出的宿主服务），再 mineru（版面分析）。
        // 缺组件时不要先去调服务再报错——那条路以前就是「静默降级纯图片」的来源。
        String prompt = promptComponentIfMissing("pptx_export_editable");
        if (prompt != null) return prompt;
        prompt = promptMineruIfMissing("pptx_export_editable");
        if (prompt != null) return prompt;
        if (!ownsServiceProject(serviceProjectId)) return serviceProjectNotFound(serviceProjectId);

        try {
            ToolContext preCtx = ToolContextHolder.get();
            if (preCtx != null && preCtx.projectId() != null) {
                try {
                    projectFileService.requireCloudSpaceForNewFile(preCtx.projectId());
                } catch (Exception e) {
                    if (NewFileFailure.outOfSpace(e)) {
                        return NewFileFailure.error(e);
                    }
                    throw e;
                }
            }

            // 构建模型配置（用于生成干净背景图）
            PptxServiceClient.ModelConfig modelConfig = buildModelConfig(modelId);
            log.info("Using model config for editable export: imageModel={}", modelConfig.getImageModel());
            
            // 创建导出任务（传递模型配置）
            String taskId = pptxServiceClient.startExportEditable(serviceProjectId, filename, modelConfig);
            
            // 等待任务完成
            cn.hutool.json.JSONObject taskResult = pptxServiceClient.waitForTask(serviceProjectId, taskId);
            
            if (taskResult == null) {
                return "错误：可编辑 PPTX 导出失败：任务超时或执行出错";
            }
            
            // 产物在 pptx-service 的存储里（download_url 是服务内相对地址，用户与模型都用不上），
            // 取回来落进当前项目根目录并登记，返回项目内相对路径
            cn.hutool.json.JSONObject progress = taskResult.getJSONObject("progress");
            String serviceUrl = progress != null ? progress.getStr("download_url") : null;
            String exportedFilename = progress != null ? progress.getStr("filename") : null;
            String saved = saveEditableExportToProject(serviceUrl, exportedFilename, filename);
            if (saved.startsWith("错误：")) {
                // 用户拿不到这份文件，必须判失败（ToolResult 只认「错误」/ Error 前缀）
                return "错误：可编辑 PPTX 已生成，但未能存入项目：" + saved.substring("错误：".length());
            }
            return String.format("可编辑 PPTX 导出成功！\n" +
                    "- 已保存到项目：%s\n\n" +
                    "这个 PPTX 文件中的文字和表格都可以直接编辑。",
                    saved);
            
        } catch (com.checkba.service.account.AccountException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to export editable PPTX", LogSafe.trace(e));
            return "错误：可编辑 PPTX 导出失败: " + NewFileFailure.detail(e);
        }
    }

    // ==================== 辅助方法 ====================

    /**
     * 把 pptx-service 里的可编辑导出产物取回当前项目根目录并登记到文件树。
     * 同名不覆盖（用户已有的文件不许被导出静默顶掉），自动改名 "name (n).pptx"。
     *
     * @return 成功时是项目内相对路径（即文件名，落在项目根目录）；失败时以「错误：」开头
     */
    String saveEditableExportToProject(String serviceUrl, String exportedFilename, String requestedName) {
        ToolContext ctx = ToolContextHolder.get();
        Long projectId = ctx != null ? ctx.projectId() : null;
        if (projectId == null) {
            return "错误：当前对话没有关联项目。";
        }
        if (!StringUtils.hasText(serviceUrl)) {
            return "错误：PPT 服务没有返回产物位置。";
        }
        String base = StringUtils.hasText(exportedFilename) ? exportedFilename
                : (StringUtils.hasText(requestedName) ? requestedName : "presentation_editable");
        base = Paths.get(base).getFileName().toString().replaceAll("\\.[pP][pP][tT][xX]?$", "");
        String targetName = base + ".pptx";
        Path temp = null;
        try {
            Path projectDir = storageResolver.projectRoot(projectId);
            Files.createDirectories(projectDir);
            temp = projectDir.resolve(".pptx-export-" + UUID.randomUUID() + ".pptx");
            pptxServiceClient.downloadPptx(serviceUrl, temp.toString());
            if (aigcLabels != null) aigcLabels.stamp(temp, "pptx", "pptx-export");
            long fileSize = Files.size(temp);
            ProjectFileService.NewFilePlace[] placedOut = new ProjectFileService.NewFilePlace[1];
            ProjectFile pf = publishAndRegister(temp, projectId, null, targetName, fileSize, placedOut);
            String savedName = (pf != null && StringUtils.hasText(pf.getName())) ? pf.getName()
                    : (placedOut[0] != null ? placedOut[0].name() : targetName);
            try { editorBridgeService.sendRefreshFilesAction(); }
            catch (Exception e) { log.warn("PPTX saved, but the file list could not be refreshed", LogSafe.trace(e)); }
            return savedName;
        } catch (PublishPlaceException pe) {
            Throwable cause = pe.getCause() != null ? pe.getCause() : pe;
            log.warn("Failed to place editable PPTX into project {}", projectId, LogSafe.trace(cause));
            return "错误：" + NewFileFailure.detail(cause);
        } catch (Exception e) {
            log.warn("Failed to save editable PPTX into project {}", projectId, LogSafe.trace(e));
            return "错误：" + NewFileFailure.detail(e);
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); }
                catch (Exception e) { log.warn("Could not remove temporary editable PPTX of project {}", projectId, LogSafe.trace(e)); }
            }
        }
    }

    /**
     * 判断文件是否是 PPTX 格式
     */
    private boolean isPptxFile(String fileName) {
        if (fileName == null) return false;
        String lower = fileName.toLowerCase();
        return lower.endsWith(".pptx") || lower.endsWith(".ppt");
    }

    /**
     * 获取文件所在文件夹的路径
     */
    private String getFileFolderPath(Long parentId, List<ProjectFile> allFiles) {
        if (parentId == null) {
            return "";
        }
        
        StringBuilder pathBuilder = new StringBuilder();
        Long currentParentId = parentId;
        int depth = 0;
        
        while (currentParentId != null && depth < 20) {
            final Long searchId = currentParentId;
            ProjectFile parent = allFiles.stream()
                    .filter(f -> f.getId().equals(searchId))
                    .findFirst()
                    .orElse(null);
            
            if (parent == null) break;
            
            if (pathBuilder.length() > 0) {
                pathBuilder.insert(0, "/");
            }
            pathBuilder.insert(0, parent.getName());
            currentParentId = parent.getParentId();
            depth++;
        }
        
        return pathBuilder.toString();
    }

    /**
     * 构建文件的物理存储路径
     * 格式: projects/{projectId}/{logical_path}/{fileName}
     */
    String buildPhysicalPath(Long projectId, Long parentId, String fileName) {
        List<ProjectFile> allFiles = projectFileRepository.findByProjectIdOrderBySortOrderAsc(projectId);
        String logicalPath = getFileFolderPath(parentId, allFiles);
        
        if (StringUtils.hasText(logicalPath)) {
            return String.format("projects/%d/%s/%s", projectId, logicalPath, fileName);
        } else {
            return String.format("projects/%d/%s", projectId, fileName);
        }
    }

    /**
     * 构建下发给 pptx-service 的模型配置（供应商 / 密钥 / 文本模型 / 图像模型）。
     *
     * <p>口径与 AI 对话完全一致，都由 {@link ChatModelFactory} 解析：供应商读
     * {@code ai.activeProvider}，密钥读 DB 的 {@code external.openrouter.*}（空白视为未配置、
     * 回退 yml），默认模型走 {@code resolveDefaultModel()}。此前这里只读 yml 的 OpenRouter key，
     * 用户在设置页/向导里填的 key 一律用不上，且 AWD_CLOUD 平台通道完全没有分支——
     * 加上 pptx-service 侧 model_config 消费端被 re-vendor 删掉，AI PPT 三层同时断。
     *
     * @param modelId 本轮会话选定的模型 ID（由 ToolContextHolder 透传，可为空）
     * @return ModelConfig 模型配置对象
     * @throws com.checkba.exception.FeatureNotConfiguredException 当前供应商跑不了 AI PPT（本地 Ollama / 缺 key）
     * @throws com.checkba.service.account.AccountException 平台通道密钥不可用（原样抛，不回退 BYOK key）
     */
    PptxServiceClient.ModelConfig buildModelConfig(String modelId) {
        AiModelProperties.OpenRouter orConfig = aiModelProperties.getOpenRouter();
        AiModelProperties.Provider provider = chatModelFactory.resolveProvider();

        if (provider == AiModelProperties.Provider.AWD_CLOUD) {
            // 做图的同意排在最前：不同意时平台那边不查余额、不记试用、不取做图用的密钥（dev-board#2863）
            chatModelFactory.requireImageConsent(com.checkba.service.ai.PlatformAiUserScope.current());
        }

        // 文本模型与对话使用相同的供应商目录和旧模型迁移规则。
        String textModel = chatModelFactory.resolveEffectiveModelId(modelId);
        String imageModel = PptxServiceClient.IMAGE_MODEL;

        String apiKey;
        String apiBase;
        if (provider == AiModelProperties.Provider.AWD_CLOUD) {
            // 平台通道：密钥由官网按账户 provision。取不到时原样抛业务异常——静默回退用户自己的
            // BYOK key 等于拿用户的钱去跑，还会掩盖「额度未就绪」这类需要去官网处理的状态。
            chatModelFactory.ensurePaidAccess(com.checkba.service.ai.PlatformAiUserScope.current());
            if (platformAiChannel.isBailian()) {
                imageModel = com.checkba.service.ai.ChatModelFactory.DOMESTIC_IMAGE_MODEL;
            } else {
                // 国际站：闭源图像模型被 Workspace 拒、旧默认模型没有零留存端点（2026-12-25），按 platform.intl 配置
                imageModel = chatModelFactory.intlPptImageModel();
            }
            apiKey = platformAiChannel.apiKey();
            textModel = chatModelFactory.modelForOtherProcess(textModel);
            // Q24：pptx-service 在外部进程里直连网关，请求带不上本轮计费标记；页脚据此注明「不含演示文稿生成」
            com.checkba.service.ai.PlatformTurnScope.markUntaggedSpend();
            // 平台凭据只发送到官方通道地址，不使用用户 BYOK 的自定义地址。
            apiBase = platformAiChannel.baseUrl(orConfig.getBaseUrl());
        } else if (provider == AiModelProperties.Provider.OWN_ACCOUNT) {
            // The user's own account; using official AI once instead was asked and allowed before this thread was
            // marked official, and then the branch above runs.
            String own = ownAiRouting.activeProviderId();
            if (!com.checkba.service.ai.own.OwnAiProvider.hasImageModel(own)) {
                throw new com.checkba.exception.FeatureNotConfiguredException("ai-ppt",
                        com.checkba.service.ai.own.OfficialImageConfirmation.nonInteractiveRefusal(own));
            }
            var connection = ownAiRouting.connection();
            apiKey = connection.apiKey();
            apiBase = connection.baseUrl();
        } else if (provider == AiModelProperties.Provider.OPENROUTER) {
            // 走工厂的解析入口，不在这里复制一份「读 DB、空白回退 yml」——
            // 密钥解析有两处口径是本仓反复踩过的坑（改了一处、另一处继续读旧键）
            apiKey = chatModelFactory.resolveOpenRouterApiKey();
            apiBase = chatModelFactory.resolveOpenRouterBaseUrl();
            if (!StringUtils.hasText(apiKey)) {
                throw new com.checkba.exception.FeatureNotConfiguredException("ai-ppt",
                        "AI PPT 需要 OpenRouter 的 API Key，到设置页的 AI 供应商里填好后即可生成");
            }
        } else {
            // OLLAMA 是离线/实验档：本地模型没有 OpenAI 兼容的图像生成接口，PPT 的图片阶段跑不了
            throw new com.checkba.exception.FeatureNotConfiguredException("ai-ppt",
                    "当前 AI 供应商是本地 Ollama（离线实验档），AI PPT 需要云端模型；"
                            + com.checkba.service.LangText.zh("到设置页切换为「[[brand]] 云端」或 OpenRouter 后可重试"));
        }

        log.info("Building PPT model config: provider={}, textModel={} (requested={}), imageModel={}",
                provider, textModel, modelId, imageModel);

        PptxServiceClient.ModelConfig config = PptxServiceClient.ModelConfig.builder()
                .provider("openai")  // pptx-service 侧的 SDK 格式：OpenRouter 与平台通道都是 OpenAI 兼容
                .apiKey(apiKey)
                .apiBase(apiBase)
                .textModel(textModel)
                .imageModel(imageModel)
                .build();
        // 零留存 / 优先供应商（#2274 评审 M1）：pptx-service 自己调 OpenRouter，名单内模型的 provider 对象随配置下发
        boolean bailian = provider == AiModelProperties.Provider.AWD_CLOUD && platformAiChannel.isBailian();
        config.setNoRedirects(provider == AiModelProperties.Provider.OWN_ACCOUNT);
        // The relay's address depends on the brand, so the component is told instead of comparing hosts itself
        config.setImageOpenRouter(ChatModelFactory.isOpenRouterEndpoint(apiBase));
        // 用户自己的账户不加：按用户与对方的约定处理
        if (provider != AiModelProperties.Provider.OWN_ACCOUNT) {
            config.setTextProviderRouting(chatModelFactory.privacyProviderJson(textModel, apiKey, apiBase, bailian));
            config.setImageProviderRouting(chatModelFactory.privacyProviderJson(imageModel, apiKey, apiBase, bailian));
        }
        // dev-board#2266：只有「要求零留存」的模型（zdr-models，且确实要带 provider 对象）才必须由组件转发；
        // 只是「优先某家供应商」的模型（如 kimi-k3 优先 Wafer）在旧组件上照常发送，丢掉的只是优先级。
        boolean zdrRequired = (config.getTextProviderRouting() != null && chatModelFactory.isZdrForced(textModel))
                || (config.getImageProviderRouting() != null && chatModelFactory.isZdrForced(imageModel));
        if (PptxServiceClient.isImageOnlyModel(imageModel)) {
            // 只出图的模型（国际站 mai-image）：旧组件按「文字+图片」请求，OpenRouter 一律 404，每页都会失败
            Boolean modalities = pptxServiceClient.imageModalitiesSupport();
            if (modalities == null) {
                throw new com.checkba.exception.FeatureNotConfiguredException("ai-ppt-component",
                        com.checkba.service.pack.PackText.get("pptComponentNotResponding"));
            }
            if (!modalities) {
                log.warn("PPT call refused: installed pptx component predates image_modalities; imageModel={}", imageModel);
                throw new com.checkba.exception.FeatureNotConfiguredException("ai-ppt-component",
                        com.checkba.service.pack.PackText.get("pptComponentOutdated"));
            }
        }
        if (zdrRequired) {
            Boolean supported = pptxServiceClient.providerRoutingSupport();
            if (supported == null) {
                // 组件没启动好 / 忙到超时 / 连不上：不是「版本过旧」，不发送，请稍后重试
                throw new com.checkba.exception.FeatureNotConfiguredException("ai-ppt-component",
                        com.checkba.service.pack.PackText.get("pptComponentNotResponding"));
            }
            if (!supported) {
                // 旧版 PPT 组件不认 provider 对象：不发送，请用户到「设置 › 组件管理」更新。只记次数（模型 + 时间，无内容）。
                log.warn("PPT call refused: installed pptx component predates provider_routing;"
                        + " textModel={} imageModel={} count={}", textModel, imageModel,
                        UNFILTERED_PPT_SENDS.incrementAndGet());
                throw new com.checkba.exception.FeatureNotConfiguredException("ai-ppt-component",
                        com.checkba.service.pack.PackText.get("pptComponentOutdated"));
            }
        }
        return config;
    }

    /**
     * 生成新的编辑器文件 ID（沿用 wpsFileId 字段名）
     * 当文件被修改后，需要更新 wpsFileId 以强制编辑器重新下载文件内容
     * 编辑器通过 fileId 识别和缓存文档，更新 fileId 可以绕过缓存
     * 
     * @param projectId 项目 ID
     * @return 新的 wpsFileId
     */
    private String generateNewWpsFileId(Long projectId) {
        String rand = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return String.format("project_%d_doc_%d_%s", projectId, System.currentTimeMillis(), rand);
    }
}

