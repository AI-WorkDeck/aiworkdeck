// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.util.LogSafe;
import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.ExtractionCell;
import com.checkba.model.entity.ExtractionFile;
import com.checkba.model.entity.ExtractionRun;
import com.checkba.model.entity.ExtractionRunColumn;
import com.checkba.model.entity.ExtractionRunUsage;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ExtractionCellRepository;
import com.checkba.repository.ExtractionFileRepository;
import com.checkba.repository.ExtractionRunColumnRepository;
import com.checkba.repository.ExtractionRunRepository;
import com.checkba.repository.ExtractionRunUsageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PlatformAiUserScope;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.ToolFileGuard;
import com.checkba.service.evidence.Ulid;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginDocService;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.util.AppLocale;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 服务端抽取运行（dev-board#2506，桥 extract.*）：表格化审阅把「读全文、问模型、核引文、合并」全部放到宿主做。
 *
 * <p>为什么在宿主：插件 0.1.2 在面板里切段，只送前 8 段（约 11 万字），长合同末尾的条款永远读不到却显示「未提及」；
 * 一列答过就不再问后面的段落，补充协议改过的条款被漏掉。这里每个窗口都送（2,000,000 字以内没有窗口上限、不提前停），
 * 同一文件多处候选再合并一次（后面的补充协议、修订、附件优先；大小写金额不一致、条款矛盾只报告不裁断）。
 *
 * <p>生命周期：queued → reading（每份读一次，带文字层的 PDF 按页）→ 预估 → 超过 {@value #CONFIRM_THRESHOLD_CALLS} 次调用时
 * awaiting_confirmation（宿主自己弹确认，插件绕不过）→ running → done / partial / cancelled / failed；
 * 后端重启时进行中的记 interrupted，只有用户点「继续」（resume）才接着跑，不会自己花钱。
 *
 * <p>并发：全宿主一个文件线程池（ai.extraction.parallel-files，桌面 4）；每次运行同时最多 3 份文件、4 个模型调用；
 * 每人同时最多 2 个进行中的运行；每张表同一时刻只有一个运行（第二个人发起时拿到 run_in_progress，挂到同一个上）。
 * 每次调用在发起人的 PlatformAiUserScope 里做、记账，token_usage 的 id 挂到运行上用来汇总实扣金额。
 */
@Service
@Slf4j
public class ExtractionRunService implements PluginDocService.TableDeletionListener {

    public static final int MAX_FILES = 2_500;
    public static final int MAX_CELLS = 100_000;
    public static final int MAX_FILE_CHARS = 2_000_000;
    public static final int MAX_GROUP_FILES = 20;
    public static final int MAX_PLAYBOOK_CHARS = 30_000;
    public static final int MAX_DRL_CHARS = 60_000;
    public static final int MAX_DRL_UPLOAD_BYTES = 10 * 1024 * 1024;
    static final int ESTIMATE_EXACT_THRESHOLD = 300;
    static final int ESTIMATE_SAMPLE_SIZE = 60;
    static final int SAVE_BATCH_SIZE = 1_000;
    public static final int CONFIRM_THRESHOLD_CALLS = 300;
    static final int COLUMNS_PER_CALL = 10;
    static final int OVERLAP_CHARS = 1_500;
    static final int DEFAULT_WINDOW_TOKENS = 24_000;
    static final double CONTEXT_SHARE = 0.35;
    static final int PER_RUN_FILES = 3;
    static final int PER_RUN_CALLS = 4;
    static final int PER_USER_ACTIVE = 2;
    static final int MAX_RESULTS_LIMIT = 1_000;
    static final long FLUSH_MS = 500;
    static final Duration CALL_TIMEOUT = Duration.ofSeconds(120);
    /** 读完的正文在内存里留到跑完（免得重读）；一次运行合计超过这个量就不留，跑到时再读。 */
    static final long KEEP_TEXT_CHARS = 60_000_000L;
    static final Set<String> ACTIVE = Set.of(ExtractionRun.QUEUED, ExtractionRun.READING,
            ExtractionRun.AWAITING_CONFIRMATION, ExtractionRun.RUNNING);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final java.util.regex.Pattern FATAL_CODE = java.util.regex.Pattern.compile("\\b(401|402|4011)\\b");

    private final ExtractionRunRepository runs;
    private final ExtractionFileRepository runFiles;
    private final ExtractionCellRepository cells;
    private final ExtractionRunUsageRepository usages;
    private final ExtractionRunColumnRepository runColumns;
    private final ProjectFileRepository projectFiles;
    private final DocumentReadService reader;
    private final ChatModelFactory chatModelFactory;
    private final TokenUsageService tokenUsageService;
    private final PluginHostFactory hostFactory;
    private final PluginDocService docService;
    private final ExtractionCostService costService;
    private PlatformAiChannel platformAiChannel;
    private com.checkba.service.account.AccountService accountService;
    private com.checkba.service.ProjectFileAccessService fileAccess;
    private com.checkba.service.ai.PluginService pluginService;
    private com.checkba.service.tabular.TabularAuditHook tabularAuditHook;

    @Autowired(required = false)
    public void setTabularAuditHook(com.checkba.service.tabular.TabularAuditHook tabularAuditHook) {
        this.tabularAuditHook = tabularAuditHook;
    }

    private com.checkba.service.ProjectPresence presence;

    @Autowired(required = false)
    public void setPresence(com.checkba.service.ProjectPresence presence) {
        this.presence = presence;
    }

    // 测试里调小
    int windowTokens = DEFAULT_WINDOW_TOKENS;
    long backoffMs = 2_000;
    int confirmThreshold = CONFIRM_THRESHOLD_CALLS;
    int maxFileChars = MAX_FILE_CHARS;
    long keepTextChars = KEEP_TEXT_CHARS;

    private final ExecutorService filePool;
    private final ExecutorService callPool;
    private final Map<String, RunCtx> live = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> seqs = new ConcurrentHashMap<>();
    private final Object startLock = new Object();
    private final TextCache textCache = new TextCache(40_000_000L);
    /**
     * 预估打不开的加密文件，按「文件 id@指纹」记住，再估不重新解析（PR #2416 复核 #4）。只记这一类：扫描件识别后识别文字进抽取器缓存、
     * 指纹不变，下一次预估要读得到；损坏的运行会重试，预估也每次重读；格式不支持、超过 50MB、音视频的判断本来就不解析文件
     * （音视频转写后还会变成可读）。见第二轮复核 #4。
     */
    private final Map<String, Boolean> estimateUnread = java.util.Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
            return size() > 4096;
        }
    });
    /** 正在算的预估（插件|用户）：同时只算一次，重复的回 quota_exceeded，不在请求线程里叠着解析几百份文件。 */
    private final Set<String> estimating = ConcurrentHashMap.newKeySet();
    /** 全宿主所有进行中的运行留在内存里的正文字数合计（上限 keepTextChars）。 */
    private final AtomicLong keptChars = new AtomicLong();

    public ExtractionRunService(ExtractionRunRepository runs, ExtractionFileRepository runFiles, ExtractionCellRepository cells,
                                ExtractionRunUsageRepository usages, ExtractionRunColumnRepository runColumns,
                                ProjectFileRepository projectFiles, DocumentReadService reader,
                                ChatModelFactory chatModelFactory, TokenUsageService tokenUsageService,
                                PluginHostFactory hostFactory, PluginDocService docService, ExtractionCostService costService,
                                @Value("${ai.extraction.parallel-files:4}") int parallelFiles) {
        this.runs = runs;
        this.runFiles = runFiles;
        this.cells = cells;
        this.usages = usages;
        this.runColumns = runColumns;
        this.projectFiles = projectFiles;
        this.reader = reader;
        this.chatModelFactory = chatModelFactory;
        this.tokenUsageService = tokenUsageService;
        this.hostFactory = hostFactory;
        this.docService = docService;
        this.costService = costService;
        this.filePool = Executors.newFixedThreadPool(Math.max(1, parallelFiles), daemon("extraction-file"));
        this.callPool = Executors.newCachedThreadPool(daemon("extraction-call"));
    }

    @Autowired(required = false)
    public void setPlatformAiChannel(PlatformAiChannel platformAiChannel) {
        this.platformAiChannel = platformAiChannel;
    }

    @Autowired(required = false)
    public void setAccountService(com.checkba.service.account.AccountService accountService) {
        this.accountService = accountService;
    }

    @Autowired(required = false)
    public void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    @Autowired(required = false)
    public void setPluginService(com.checkba.service.ai.PluginService pluginService) {
        this.pluginService = pluginService;
    }

    @PreDestroy
    void shutdown() {
        filePool.shutdownNow();
        callPool.shutdownNow();
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + "-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    // ================================================================== state held while a run is live

    /** 一份文件（或一个多文件组）在本次运行里的工作。 */
    static final class FileWork {
        ExtractionFile row;
        ProjectFile file;
        /** 成员文件（单文件为 [file]；文件组按主合同→补充协议顺序排列）。 */
        List<ProjectFile> groupFiles = List.of();
        List<ExtractionColumn> cols;
        volatile DocumentReadService.RunText text;
        /** 文件组各成员在拼接正文中的区间，用于把引文精确归属到具体文件与页码。 */
        volatile List<QuoteVerifier.FileSpan> groupSpans;
        /** 文件组里未能读取的成员原因（若非空则整组不可标为 silent / done）。 */
        volatile String groupFailedClass;
        volatile String groupFailedDetail;
        /** text 计入全宿主留存额度的字数（0 = 没计入）。 */
        long kept;
        /** 这一轮（开跑或继续）要处理的文件。 */
        boolean todo = true;

        boolean isGroup() {
            return groupFiles != null && groupFiles.size() > 1;
        }
    }

    /** 进行中的一次运行。counters 改动与落库都在 synchronized(this) 里。 */
    final class RunCtx {
        final ExtractionRun run;
        final List<ExtractionColumn> cols;
        final Map<String, ExtractionColumn> colById = new LinkedHashMap<>();
        final Map<String, ExtractionPrompts.PlaybookRef> playbooksByCol = new HashMap<>();
        /** 可选的律师修订依赖值覆盖：fileId -> colId -> {basis, text, reason}。 */
        final Map<Long, Map<String, Map<String, String>>> dependencyValues = new HashMap<>();
        final Map<Long, FileWork> files = new LinkedHashMap<>();
        final Semaphore calls = new Semaphore(PER_RUN_CALLS);
        final Deque<FileWork> queue = new ArrayDeque<>();
        int inFlight;
        int pendingPhase;
        volatile boolean cancelled;
        volatile String fatal;
        ChatLanguageModel model;
        /** 本次运行使用的模型是否走网站 AI 网关（dev-board#3172）：发送前绑定，出错不重查账户。 */
        boolean websiteGateway;
        long lastFlush;
        ExtractionCostService.Rate rate;
        /** 这一轮（开跑或确认后）最多发出的模型调用数，见 beginRunning。 */
        volatile int budget = Integer.MAX_VALUE;
        final AtomicInteger callsReserved = new AtomicInteger();

        RunCtx(ExtractionRun run, List<ExtractionColumn> cols) {
            this.run = run;
            this.cols = cols;
            for (ExtractionColumn c : cols) this.colById.put(c.id(), c);
        }

        String key() {
            return run.getPluginId() + "|" + run.getProjectId() + "|" + run.getTableRef();
        }
    }

    // ================================================================== start

    /** 预估调用数与 token：开跑前（extract.estimate）与读完文件后（afterReading）同一套算法。 */
    static final class Estimate {
        long calls, windows, tokensIn, tokensOut;
        int typicalPrompt;

        void add(int columns, int windowsTotal, long charsRead, String text) {
            add(columns, windowsTotal, charsRead, text, 0, 0);
        }

        void add(int columns, int windowsTotal, long charsRead, String text, int explicitBatches, long extraPromptCharsPerBatch) {
            int groups = explicitBatches > 0 ? explicitBatches : (columns + COLUMNS_PER_CALL - 1) / COLUMNS_PER_CALL;
            int w = Math.max(1, windowsTotal);
            windows += w;
            calls += (long) w * groups + (w > 1 ? 1 : 0);
            double cpt = text != null ? Windowing.charsPerToken(text) : 2.0;
            long docTokens = (long) (charsRead / cpt) + (long) w * OVERLAP_CHARS / 2;
            long extraTokens = extraPromptCharsPerBatch > 0 ? (long) (extraPromptCharsPerBatch / 2.0) : 0L;
            int promptTokens = ExtractionCostService.PROMPT_OVERHEAD_TOKENS
                    + ExtractionCostService.PER_COLUMN_PROMPT_TOKENS * Math.min(COLUMNS_PER_CALL, columns)
                    + (int) Math.min(Integer.MAX_VALUE / 4, extraTokens);
            tokensIn += docTokens * groups + (long) w * groups * promptTokens;
            tokensOut += (long) w * columns * ExtractionCostService.PER_COLUMN_OUTPUT_TOKENS;
            typicalPrompt = Math.max(typicalPrompt, (int) Math.min(Integer.MAX_VALUE, docTokens / w + promptTokens));
        }

        void addLayers(List<List<ExtractionColumn>> layers, int windowsTotal, long charsRead, String text,
                       Map<String, ExtractionPrompts.PlaybookRef> playbooks) {
            if (layers.isEmpty()) return;
            for (List<ExtractionColumn> layer : layers) {
                if (layer.isEmpty()) continue;
                List<List<ExtractionColumn>> batches = batchColumnsWithPlaybookBudget(layer, playbooks);
                long maxPbChars = 0;
                for (List<ExtractionColumn> batch : batches) {
                    maxPbChars = Math.max(maxPbChars, uniquePlaybookChars(batch, playbooks));
                }
                add(layer.size(), windowsTotal, charsRead, text, batches.size(), maxPbChars);
            }
        }
    }

    /** 按列数上限（COLUMNS_PER_CALL）与单批去重参考标准字数上限（MAX_PLAYBOOK_CHARS）切批。 */
    static List<List<ExtractionColumn>> batchColumnsWithPlaybookBudget(List<ExtractionColumn> cols,
                                                                       Map<String, ExtractionPrompts.PlaybookRef> playbooks) {
        if (cols.isEmpty()) return List.of();
        if (playbooks == null || playbooks.isEmpty()) {
            List<List<ExtractionColumn>> out = new ArrayList<>();
            for (int i = 0; i < cols.size(); i += COLUMNS_PER_CALL) {
                out.add(cols.subList(i, Math.min(cols.size(), i + COLUMNS_PER_CALL)));
            }
            return out;
        }
        List<List<ExtractionColumn>> out = new ArrayList<>();
        List<ExtractionColumn> cur = new ArrayList<>();
        Set<Long> curPbIds = new HashSet<>();
        long curPbChars = 0;
        for (ExtractionColumn c : cols) {
            ExtractionPrompts.PlaybookRef pb = playbooks.get(c.id());
            long addChars = (pb != null && pb.text() != null && !curPbIds.contains(pb.fileId())) ? pb.text().length() : 0;
            boolean overflowCount = cur.size() >= COLUMNS_PER_CALL;
            boolean overflowPb = !cur.isEmpty() && addChars > 0 && (curPbChars + addChars > MAX_PLAYBOOK_CHARS);
            if (overflowCount || overflowPb) {
                out.add(List.copyOf(cur));
                cur.clear();
                curPbIds.clear();
                curPbChars = 0;
                addChars = (pb != null && pb.text() != null) ? pb.text().length() : 0;
            }
            cur.add(c);
            if (pb != null && pb.text() != null && curPbIds.add(pb.fileId())) curPbChars += pb.text().length();
        }
        if (!cur.isEmpty()) out.add(List.copyOf(cur));
        return out;
    }

    static long uniquePlaybookChars(List<ExtractionColumn> cols, Map<String, ExtractionPrompts.PlaybookRef> playbooks) {
        if (playbooks == null || playbooks.isEmpty()) return 0;
        Set<Long> seen = new HashSet<>();
        long sum = 0;
        for (ExtractionColumn c : cols) {
            ExtractionPrompts.PlaybookRef pb = playbooks.get(c.id());
            if (pb != null && pb.text() != null && seen.add(pb.fileId())) sum += pb.text().length();
        }
        return sum;
    }

    /**
     * extract.estimate（film round 2 #5）：开跑前的预估，参数与校验同 extract.start（tableId 可省），只读、不建运行、不调模型。
     * 读文件只取文字层，<b>从不做云端识别</b>（识别要计费）；扫描件和读不了的文件不计入，个数在 {@code unread}。
     * 读到的正文进同一份缓存，随后的 extract.start 直接用。超过 {@value #ESTIMATE_EXACT_THRESHOLD} 份时分层抽样估算。
     */
    public Map<String, Object> estimate(String pluginId, Long projectId, Long userId, Map<String, Object> body) {
        String key = pluginId + "|" + userId;
        if (!estimating.add(key)) {
            throw PluginBridgeException.quota(LangText.of("上一次预估还在计算，请稍候再试", "An estimate is still being calculated; try again shortly"));
        }
        try {
            return estimateOnce(pluginId, projectId, userId, body);
        } finally {
            estimating.remove(key);
        }
    }

    private Map<String, Object> estimateOnce(String pluginId, Long projectId, Long userId, Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String tableRef = b.get("tableId") instanceof String s ? s : null;
        if (tableRef != null) docService.require(pluginId, projectId, tableRef);
        String tableInstructions = ExtractionColumn.normalizeTableInstructions(b.get("tableInstructions"));
        List<ExtractionColumn> allCols = ExtractionColumn.parseAll(b.get("columns"), tableInstructions);
        List<ExtractionColumn> cols = allCols.stream().filter(c -> !c.isManual()).toList();
        if (cols.isEmpty()) {
            ExtractionCostService.Rate rate = costService.rate();
            Map<String, Object> zero = new LinkedHashMap<>();
            zero.put("calls", 0L);
            zero.put("windows", 0L);
            zero.put("cents", 0.0);
            zero.put("currency", rate.currency());
            zero.put("channel", rate.channel());
            zero.put("approximate", true);
            zero.put("needsConfirmation", false);
            zero.put("unread", 0);
            zero.put("ocr", "billed_separately");
            return zero;
        }
        List<Long> fileIds = fileIds(b.get("fileIds") != null ? b.get("fileIds") : b.get("files"));
        Map<Long, List<Long>> groups = parseFileGroups(b.get("fileGroups"), fileIds);
        Map<Long, Set<String>> skip = skip(b.get("skip"));
        int cellsTotal = 0;
        for (Long f : fileIds) {
            for (ExtractionColumn c : cols) if (!skip.getOrDefault(f, Set.of()).contains(c.id())) cellsTotal++;
        }
        if (cellsTotal > MAX_CELLS) {
            throw PluginBridgeException.quota(LangText.of("一次最多 " + MAX_CELLS + " 格，请分批", "At most " + MAX_CELLS + " cells per run; run in batches"));
        }
        List<Long> allMemberIds = collectAllMemberIds(fileIds, groups);
        if (allMemberIds.size() > MAX_FILES) {
            throw PluginBridgeException.quota(LangText.of("一次最多 " + MAX_FILES + " 份文件，请分批", "At most " + MAX_FILES + " files per run"));
        }
        Map<Long, ProjectFile> byId = projectFilesInScope(projectId, userId, allMemberIds);
        Map<String, ExtractionPrompts.PlaybookRef> estPlaybooks = loadPlaybooksForEstimate(projectId, userId, cols);
        long maxPbChars = maxPlaybookCharsAcrossCols(cols, estPlaybooks);
        String modelId = modelIdFor(userId);
        ExtractionCostService.Rate rate = costService.rate();
        Estimate est = new Estimate();
        int unread = 0;
        // 先筛出实际有待处理列的行再判断是否抽样，避免抽中的全在 skip 里导致估算出 0 次调用
        List<Long> activeFileIds = new ArrayList<>();
        for (Long fid : fileIds) {
            for (ExtractionColumn c : cols) {
                if (!skip.getOrDefault(fid, Set.of()).contains(c.id())) {
                    activeFileIds.add(fid);
                    break;
                }
            }
        }
        boolean sampled = activeFileIds.size() > ESTIMATE_EXACT_THRESHOLD;
        List<Long> inspect = sampled ? sampleEvenly(activeFileIds, ESTIMATE_SAMPLE_SIZE) : activeFileIds;
        int inspected = 0;
        for (Long fid : inspect) {
            List<ExtractionColumn> todoCols = new ArrayList<>();
            for (ExtractionColumn c : cols) if (!skip.getOrDefault(fid, Set.of()).contains(c.id())) todoCols.add(c);
            if (todoCols.isEmpty()) continue;
            inspected++;
            List<Long> members = groups.getOrDefault(fid, List.of(fid));
            DocumentReadService.RunText t = readForEstimateRow(members, byId);
            if (t == null || t.failed()) {
                unread++;
                continue;
            }
            List<List<ExtractionColumn>> layers = ExtractionColumn.topologicalLayers(todoCols);
            est.addLayers(layers, windows(modelId, t.text(), maxPbChars).size(), t.text().length(), t.text(), estPlaybooks);
        }
        if (sampled && inspected > 0) {
            double scale = (double) activeFileIds.size() / inspected;
            est.calls = Math.round(est.calls * scale);
            est.windows = Math.round(est.windows * scale);
            est.tokensIn = Math.round(est.tokensIn * scale);
            est.tokensOut = Math.round(est.tokensOut * scale);
            unread = (int) Math.round(unread * scale);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("calls", est.calls);
        out.put("windows", est.windows);
        out.put("cents", cents(PlatformAiUserScope.call(userId, () ->
                costService.estimateCents(modelId, est.tokensIn, est.tokensOut, est.typicalPrompt, rate))));
        out.put("currency", rate.currency());
        out.put("channel", rate.channel());
        out.put("approximate", true);
        out.put("needsConfirmation", est.calls > confirmThreshold);
        out.put("unread", unread);
        out.put("ocr", "billed_separately");
        if (sampled) {
            out.put("sampled", true);
            out.put("sampleSize", inspected);
        }
        return out;
    }

    private DocumentReadService.RunText readForEstimateRow(List<Long> members, Map<Long, ProjectFile> byId) {
        if (members.size() == 1) {
            Long fid = members.get(0);
            ProjectFile pf = byId.get(fid);
            String stamp = reader.stamp(pf);
            String unreadKey = stamp == null ? null : fid + "@" + stamp;
            if (unreadKey != null && estimateUnread.containsKey(unreadKey)) return null;
            DocumentReadService.RunText t = cached(pf, stamp);
            if (t == null) {
                t = reader.readForEstimate(pf, maxFileChars);
                if (!t.failed()) textCache.put(fid, stamp, t);
            }
            if (t.failed() && unreadKey != null && DocumentReadService.ENCRYPTED.equals(t.failureClass())) {
                estimateUnread.put(unreadKey, Boolean.TRUE);
            }
            return t;
        }
        StringBuilder sb = new StringBuilder();
        long charsTotal = 0;
        int ok = 0;
        for (Long mid : members) {
            DocumentReadService.RunText mt = readForEstimateRow(List.of(mid), byId);
            if (mt == null || mt.failed()) continue;
            ok++;
            charsTotal += mt.charsTotal();
            if (sb.length() < maxFileChars) {
                int remain = maxFileChars - sb.length();
                sb.append(mt.text(), 0, Math.min(mt.text().length(), remain)).append('\n');
            }
        }
        if (ok == 0) return null;
        return new DocumentReadService.RunText(sb.toString(), null, charsTotal, charsTotal <= maxFileChars, null, null);
    }

    private static List<Long> sampleEvenly(List<Long> list, int k) {
        if (list.size() <= k) return list;
        List<Long> out = new ArrayList<>(k);
        double step = (double) list.size() / k;
        for (int i = 0; i < k; i++) out.add(list.get(Math.min(list.size() - 1, (int) Math.floor(i * step))));
        return out;
    }

    /** extract.start：校验、建运行、开始读。同一张表已有进行中的运行时回 {runId, inProgress:true}。 */
    public Map<String, Object> start(String pluginId, Long projectId, Long userId, Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String tableRef = b.get("tableId") instanceof String s ? s : null;
        docService.require(pluginId, projectId, tableRef);
        String language = b.get("language") instanceof String s ? AppLocale.normalize(s) : null;
        if (language == null || !AppLocale.isSupported(language)) {
            throw PluginBridgeException.invalid(LangText.of("language 必须是支持的界面语言之一", "language must be one of the supported UI languages"));
        }
        String tableInstructions = ExtractionColumn.normalizeTableInstructions(b.get("tableInstructions"));
        List<ExtractionColumn> parsedCols = ExtractionColumn.parseAll(b.get("columns"), tableInstructions);
        List<ExtractionColumn> cols = parsedCols.stream().filter(c -> !c.isManual()).toList();
        if (cols.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of("人工输入列不需要 AI 抽取", "Manual input columns do not require AI extraction"));
        }
        List<Long> fileIds = fileIds(b.get("files"));
        Map<Long, List<Long>> groups = parseFileGroups(b.get("fileGroups"), fileIds);
        Map<Long, Set<String>> skip = skip(b.get("skip"));
        Map<Long, Map<String, Map<String, String>>> depOverrides = parseDependencyValues(b.get("dependencyValues"));
        if (tabularAuditHook != null) {
            Set<String> locked = tabularAuditHook.lockedCellKeys(pluginId, projectId, tableRef, fileIds);
            for (String key : locked) {
                int colon = key.indexOf(':');
                if (colon <= 0) continue;
                try {
                    Long fid = Long.parseLong(key.substring(0, colon));
                    skip.computeIfAbsent(fid, k -> new HashSet<>()).add(key.substring(colon + 1));
                } catch (NumberFormatException ignored) {
                    // ignore malformed lock key
                }
            }
        }
        int cellsTotal = 0;
        for (Long f : fileIds) {
            for (ExtractionColumn c : cols) if (!skip.getOrDefault(f, Set.of()).contains(c.id())) cellsTotal++;
        }
        if (cellsTotal > MAX_CELLS) {
            throw PluginBridgeException.quota(LangText.of("一次最多 " + MAX_CELLS + " 格，请分批", "At most " + MAX_CELLS + " cells per run; run in batches"));
        }
        List<Long> allMemberIds = collectAllMemberIds(fileIds, groups);
        if (allMemberIds.size() > MAX_FILES) {
            throw PluginBridgeException.quota(LangText.of("一次最多 " + MAX_FILES + " 份文件，请分批", "At most " + MAX_FILES + " files per run"));
        }
        Map<Long, ProjectFile> byId = projectFilesInScope(projectId, userId, allMemberIds);
        Map<String, ExtractionPrompts.PlaybookRef> playbooksByCol = loadPlaybooks(projectId, userId, cols, language);

        synchronized (startLock) {
            for (ExtractionRun r : runs.findByPluginIdAndProjectIdAndTableRef(pluginId, projectId, tableRef)) {
                if (r.isActive()) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("runId", r.getId());
                    out.put("inProgress", true);
                    return out;
                }
            }
            if (runs.countByUserIdAndStatusIn(userId, ACTIVE) >= PER_USER_ACTIVE) {
                throw PluginBridgeException.quota(LangText.of("每人同时最多 " + PER_USER_ACTIVE + " 个进行中的抽取，请等当前的完成",
                        "At most " + PER_USER_ACTIVE + " extraction runs per person at a time; wait for one to finish"));
            }
            Map<String, Object> ai = aiStatus(userId);
            if (!Boolean.TRUE.equals(ai.get("ready"))) {
                throw new PluginBridgeException("ai_unavailable", "sign_in".equals(ai.get("reason"))
                        ? LangText.branded("请先登录 [[brand]] 账户", "Sign in to your [[brand]] account first")
                        : "no_balance".equals(ai.get("reason"))
                        ? LangText.of("账户余额不足", "Your account balance is used up")
                        : LangText.of("AI 暂不可用", "AI is not available right now"));
            }
            // 模型在任何落库之前取：取不到（BYOK 没配 key、地区策略拒绝等）时不能留下一个 queued 的运行占着这张表
            ChatLanguageModel model = modelFor(userId);
            LocalDateTime now = LocalDateTime.now();
            ExtractionRun run = new ExtractionRun();
            run.setId(Ulid.next());
            run.setPluginId(pluginId);
            run.setProjectId(projectId);
            run.setTableRef(tableRef);
            run.setUserId(userId);
            run.setLanguage(language);
            if (!tableInstructions.isEmpty()) run.setTableInstructions(tableInstructions);
            run.setStatus(ExtractionRun.QUEUED);
            run.setColumnsJson(String.join(",", cols.stream().map(ExtractionColumn::id).toList()));
            int skipped = fileIds.size() * cols.size() - cellsTotal;
            run.setScopeJson(AnswerReconciler.write(Map.of("files", fileIds.size(), "columns", cols.size(), "skipped", skipped)));
            run.setFilesTotal(fileIds.size());
            run.setCellsTotal(cellsTotal);
            run.setCreatedAt(now);
            run.setUpdatedAt(now);
            run.setModelId(chatModelFactory.modelIdOf(model));
            ExtractionCostService.Rate rate = costService.rate();
            run.setChannel(rate.channel());
            run.setCurrency(rate.currency());
            if (!saveUnlessDeleted(run)) throw gone(run);
            RunCtx ctx = new RunCtx(run, cols);
            ctx.rate = rate;
            ctx.model = model;
            ctx.websiteGateway = ChatModelFactory.isWebsiteGateway(model);
            ctx.playbooksByCol.putAll(playbooksByCol);
            ctx.dependencyValues.putAll(depOverrides);
            try {
                List<ExtractionRunColumn> colRows = new ArrayList<>();
                for (int i = 0; i < cols.size(); i++) {
                    ExtractionRunColumn rc = new ExtractionRunColumn();
                    rc.setRunId(run.getId());
                    rc.setColumnId(cols.get(i).id());
                    rc.setPosition(i);
                    Map<String, Object> spec = cols.get(i).toMap();
                    ExtractionPrompts.PlaybookRef pb = playbooksByCol.get(cols.get(i).id());
                    if (pb != null) {
                        spec.put("playbookContentHash", pb.playbookContentHash());
                        spec.put("promptFingerprint", PlaybookChunkService.hash(cols.get(i).promptHash() + ":" + pb.playbookContentHash()));
                    }
                    rc.setSpecJson(AnswerReconciler.write(spec));
                    colRows.add(rc);
                }
                if (whileTableExists(run, () -> runColumns.saveAll(colRows)) == null) throw gone(run);
                List<ExtractionFile> rows = new ArrayList<>();
                for (Long fid : fileIds) {
                    ExtractionFile row = new ExtractionFile();
                    row.setRunId(run.getId());
                    row.setFileId(fid);
                    ProjectFile pf = byId.get(fid);
                    row.setPath(cap(pf.getName(), 500));
                    List<String> todo = new ArrayList<>();
                    for (ExtractionColumn c : cols) if (!skip.getOrDefault(fid, Set.of()).contains(c.id())) todo.add(c.id());
                    row.setColumnIds(String.join(",", todo));
                    List<Long> members = groups.get(fid);
                    if (members != null && members.size() > 1) {
                        row.setGroupFileIds(String.join(",", members.stream().map(String::valueOf).toList()));
                    }
                    Map<String, Map<String, String>> rowDeps = depOverrides.get(fid);
                    if (rowDeps != null && !rowDeps.isEmpty()) {
                        row.setDependencyValuesJson(capJson(rowDeps, 16_000));
                    }
                    row.setUpdatedAt(now);
                    rows.add(row);
                }
                List<ExtractionFile> savedRows = whileTableExists(run, () -> saveInBatches(runFiles, rows, 500));
                if (savedRows == null) throw gone(run);
                for (ExtractionFile row : savedRows) {
                    List<Long> members = groups.getOrDefault(row.getFileId(), List.of(row.getFileId()));
                    List<ProjectFile> memberFiles = members.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
                    ctx.files.put(row.getFileId(), work(ctx, row, byId.get(row.getFileId()), memberFiles));
                }
                if (whileTableExists(ctx.run, () -> markPending(ctx)) == null) throw gone(ctx.run);
                live.put(run.getId(), ctx);
                beginReading(ctx);
            } catch (RuntimeException e) {
                abandonStart(ctx, e);
                throw e;
            }
            return Map.of("runId", run.getId());
        }
    }

    private static <T> List<T> saveInBatches(org.springframework.data.jpa.repository.JpaRepository<T, ?> repo,
                                             List<T> items, int batchSize) {
        if (items.size() <= batchSize) return repo.saveAll(items);
        List<T> out = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i += batchSize) {
            out.addAll(repo.saveAll(items.subList(i, Math.min(items.size(), i + batchSize))));
        }
        return out;
    }

    /** 建了运行之后开跑失败：记 failed，格子退回，免得这张表一直显示「进行中」、也不占发起人的名额。 */
    private void abandonStart(RunCtx ctx, RuntimeException cause) {
        log.warn("extraction run {} could not start: {}", ctx.run.getId(), LogSafe.why(cause));
        live.remove(ctx.run.getId());
        synchronized (ctx) {
            ctx.cancelled = true;
            ctx.queue.clear();
            releaseTexts(ctx);
            try {
                ExtractionRun run = ctx.run;
                run.setStatus(ExtractionRun.FAILED);
                run.setError(text(ctx, "抽取没能开始，请重试", "The run could not start; please try again"));
                run.setFinishedAt(LocalDateTime.now());
                run.setUpdatedAt(LocalDateTime.now());
                whileTableExists(run, () -> {
                    revertUnfinished(run, "model_error", null);
                    return runs.save(run);
                });
            } catch (Exception e) {
                log.warn("extraction run {}: could not record the failed start: {}", ctx.run.getId(), LogSafe.why(e));
            }
        }
    }

    private FileWork work(RunCtx ctx, ExtractionFile row, ProjectFile pf, List<ProjectFile> groupFiles) {
        FileWork fw = new FileWork();
        fw.row = row;
        fw.file = pf;
        fw.groupFiles = groupFiles == null || groupFiles.isEmpty() ? List.of(pf) : List.copyOf(groupFiles);
        Set<String> ids = new HashSet<>(List.of(row.getColumnIds() == null || row.getColumnIds().isEmpty()
                ? new String[0] : row.getColumnIds().split(",")));
        fw.cols = ctx.cols.stream().filter(c -> ids.contains(c.id())).toList();
        return fw;
    }

    /** 解析 fileGroups: { "<primaryFileId>": [fileId1, fileId2, ...] }，校验成员数量与归属。 */
    private static Map<Long, List<Long>> parseFileGroups(Object raw, List<Long> primaryIds) {
        Map<Long, List<Long>> out = new LinkedHashMap<>();
        if (raw == null) return out;
        if (!(raw instanceof Map<?, ?> map)) {
            throw PluginBridgeException.invalid(LangText.of("fileGroups 必须是对象", "fileGroups must be an object"));
        }
        Set<Long> primaries = new HashSet<>(primaryIds);
        for (Map.Entry<?, ?> e : map.entrySet()) {
            Long primary = fileId(e.getKey());
            if (!primaries.contains(primary)) continue;
            if (!(e.getValue() instanceof List<?> members) || members.isEmpty()) {
                throw PluginBridgeException.invalid(LangText.of("文件组成员列表不能为空", "File group member list cannot be empty"));
            }
            if (members.size() > MAX_GROUP_FILES) {
                throw PluginBridgeException.quota(LangText.of("单个文件组最多包含 " + MAX_GROUP_FILES + " 份文件",
                        "A file group can contain at most " + MAX_GROUP_FILES + " files"));
            }
            LinkedHashSet<Long> ordered = new LinkedHashSet<>();
            for (Object m : members) ordered.add(fileId(m));
            if (!ordered.contains(primary)) {
                LinkedHashSet<Long> withPrimary = new LinkedHashSet<>();
                withPrimary.add(primary);
                withPrimary.addAll(ordered);
                ordered = withPrimary;
            }
            if (ordered.size() > MAX_GROUP_FILES) {
                throw PluginBridgeException.quota(LangText.of("单个文件组最多包含 " + MAX_GROUP_FILES + " 份文件",
                        "A file group can contain at most " + MAX_GROUP_FILES + " files"));
            }
            if (ordered.size() > 1) out.put(primary, List.copyOf(ordered));
        }
        return out;
    }

    private static List<Long> collectAllMemberIds(List<Long> primaryIds, Map<Long, List<Long>> groups) {
        LinkedHashSet<Long> all = new LinkedHashSet<>(primaryIds);
        for (List<Long> members : groups.values()) all.addAll(members);
        return new ArrayList<>(all);
    }

    /** 解析可选的律师修订依赖值：dependencyValues: { "<fileId>": { "<colId>": { basis?, text?, reason? } } }。 */
    private static Map<Long, Map<String, Map<String, String>>> parseDependencyValues(Object raw) {
        Map<Long, Map<String, Map<String, String>>> out = new HashMap<>();
        if (raw == null) return out;
        if (!(raw instanceof Map<?, ?> byFile)) {
            throw PluginBridgeException.invalid(LangText.of("dependencyValues 必须是对象", "dependencyValues must be an object"));
        }
        for (Map.Entry<?, ?> fe : byFile.entrySet()) {
            Long fid = fileId(fe.getKey());
            if (!(fe.getValue() instanceof Map<?, ?> byCol)) continue;
            Map<String, Map<String, String>> colMap = new HashMap<>();
            for (Map.Entry<?, ?> ce : byCol.entrySet()) {
                if (!(ce.getKey() instanceof String colId) || !(ce.getValue() instanceof Map<?, ?> val)) continue;
                Map<String, String> entry = new HashMap<>();
                if (val.get("basis") instanceof String b) entry.put("basis", cap(b, 32));
                if (val.get("text") instanceof String t) entry.put("text", cap(t, 400));
                if (val.get("reason") instanceof String r) entry.put("reason", cap(r, 400));
                if (val.get("title") instanceof String ti && !ti.isBlank()) entry.put("title", cap(ti.trim(), 200));
                colMap.put(colId, entry);
            }
            if (!colMap.isEmpty()) {
                if (AnswerReconciler.write(colMap).length() > 16_000) {
                    throw PluginBridgeException.quota(LangText.of("单行依赖覆盖值超过 16,000 字符上限",
                            "Dependency value overrides for a single row exceed the 16,000-character limit"));
                }
                out.put(fid, colMap);
            }
        }
        return out;
    }

    /** 加载本次运行涉及的参考标准（Playbook）文件，做项目可读性校验与正文读取。不将截断后的短正文写进通用全文缓存。 */
    private Map<String, ExtractionPrompts.PlaybookRef> loadPlaybooks(Long projectId, Long userId,
                                                                      List<ExtractionColumn> cols, String language) {
        LinkedHashSet<Long> pbIds = new LinkedHashSet<>();
        for (ExtractionColumn c : cols) if (c.playbookFileId() != null) pbIds.add(c.playbookFileId());
        if (pbIds.isEmpty()) return Map.of();
        Map<Long, ProjectFile> pbFiles = projectFilesInScope(projectId, userId, new ArrayList<>(pbIds));
        Map<Long, ExtractionPrompts.PlaybookRef> byFileId = new HashMap<>();
        for (Long pid : pbIds) {
            ProjectFile pf = pbFiles.get(pid);
            String beforeHash = reader.contentHash(pf);
            DocumentReadService.RunText t = PlatformAiUserScope.call(userId, () -> reader.readPlaybook(pf, true, language));
            if (t.failed() || !t.fullyRead()) {
                throw PluginBridgeException.invalid(IngestionText.get("playbookIncomplete") + ": " + cap(pf.getName(), 80));
            }
            String hash = reader.contentHash(pf);
            if (hash == null || !hash.equals(beforeHash)) throw PluginBridgeException.invalid(IngestionText.get("playbookUnverified"));
            byFileId.put(pid, selectPlaybook(pf, t.text(), hash, cols));
        }
        Map<String, ExtractionPrompts.PlaybookRef> out = new HashMap<>();
        for (ExtractionColumn c : cols) {
            if (c.playbookFileId() != null) out.put(c.id(), byFileId.get(c.playbookFileId()));
        }
        return out;
    }

    /** 预估阶段加载参考标准（不做云端识别，不写截断正文到通用缓存）。 */
    private Map<String, ExtractionPrompts.PlaybookRef> loadPlaybooksForEstimate(Long projectId, Long userId,
                                                                                List<ExtractionColumn> cols) {
        LinkedHashSet<Long> pbIds = new LinkedHashSet<>();
        for (ExtractionColumn c : cols) if (c.playbookFileId() != null) pbIds.add(c.playbookFileId());
        if (pbIds.isEmpty()) return Map.of();
        Map<Long, ProjectFile> pbFiles = projectFilesInScope(projectId, userId, new ArrayList<>(pbIds));
        Map<Long, ExtractionPrompts.PlaybookRef> byFileId = new HashMap<>();
        for (Long pid : pbIds) {
            ProjectFile pf = pbFiles.get(pid);
            DocumentReadService.RunText t = reader.readPlaybook(pf, false, null);
            if (t != null && !t.failed() && t.fullyRead()) {
                String hash = reader.contentHash(pf);
                if (hash != null) byFileId.put(pid, selectPlaybook(pf, t.text(), hash, cols));
            }
        }
        Map<String, ExtractionPrompts.PlaybookRef> out = new HashMap<>();
        for (ExtractionColumn c : cols) {
            if (c.playbookFileId() != null && byFileId.containsKey(c.playbookFileId())) {
                out.put(c.id(), byFileId.get(c.playbookFileId()));
            }
        }
        return out;
    }

    private static ExtractionPrompts.PlaybookRef selectPlaybook(ProjectFile file, String text, String hash, List<ExtractionColumn> cols) {
        String query = cols.stream().filter(c -> file.getId().equals(c.playbookFileId()))
                .map(c -> c.title() + " " + c.prompt() + " " + c.guidance()).collect(java.util.stream.Collectors.joining(" "));
        PlaybookChunkService.Selection selected = PlaybookChunkService.select(text, query, MAX_PLAYBOOK_CHARS);
        return new ExtractionPrompts.PlaybookRef(file.getId(), file.getName(), selected.text(), hash, selected);
    }

    private static long maxPlaybookCharsAcrossCols(List<ExtractionColumn> cols,
                                                   Map<String, ExtractionPrompts.PlaybookRef> playbooks) {
        if (playbooks == null || playbooks.isEmpty()) return 0;
        long max = 0;
        for (List<ExtractionColumn> batch : batchColumnsWithPlaybookBudget(cols, playbooks)) {
            max = Math.max(max, uniquePlaybookChars(batch, playbooks));
        }
        return max;
    }

    /** 还没建模型时的预估用：{@link #modelFor} 会发给哪个模型，平台目录按身份读，要在同一个身份里取（dev-board#2837）。记账用 modelIdOf。 */
    private String modelIdFor(Long userId) {
        return PlatformAiUserScope.call(userId, chatModelFactory::auxModelIdInEffect);
    }

    private ChatLanguageModel modelFor(Long userId) {
        // 模型在发起请求的线程上取（dev-board#2280：工作线程上取到的会是默认模型）
        try {
            return PlatformAiUserScope.call(userId, () -> chatModelFactory.getAuxChatModel(CALL_TIMEOUT));
        } catch (Exception e) {
            // 原文可能带本机路径或服务商原话，只记日志
            log.warn("extraction: no model for user {}: {}", userId, LogSafe.why(e));
            throw new PluginBridgeException("ai_unavailable", LangText.of("AI 暂不可用", "AI is not available right now"));
        }
    }

    private static List<Long> fileIds(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw PluginBridgeException.invalid(LangText.of("files 不能为空", "files is required"));
        }
        if (list.size() > MAX_FILES) {
            throw PluginBridgeException.quota(LangText.of("一次最多 " + MAX_FILES + " 份文件，请分批", "At most " + MAX_FILES + " files per run"));
        }
        Set<Long> out = new LinkedHashSet<>();
        for (Object o : list) out.add(fileId(o));
        return new ArrayList<>(out);
    }

    static Long fileId(Object o) {
        if (o instanceof Number n && n.longValue() > 0 && n.doubleValue() == n.longValue()) return n.longValue();
        if (o instanceof String s && s.matches("\\d{1,18}")) return Long.valueOf(s);
        throw PluginBridgeException.invalid(LangText.of("文件 id 无效：", "Invalid file id: ") + cap(String.valueOf(o), 40));
    }

    private static Map<Long, Set<String>> skip(Object raw) {
        Map<Long, Set<String>> out = new HashMap<>();
        if (raw == null) return out;
        if (!(raw instanceof List<?> list) || list.size() > MAX_CELLS) {
            throw PluginBridgeException.invalid(LangText.of("skip 必须是 [文件 id, 列 id] 的数组", "skip must be an array of [fileId, columnId]"));
        }
        for (Object o : list) {
            if (!(o instanceof List<?> pair) || pair.size() != 2 || !(pair.get(1) instanceof String col)) {
                throw PluginBridgeException.invalid(LangText.of("skip 必须是 [文件 id, 列 id] 的数组", "skip must be an array of [fileId, columnId]"));
            }
            out.computeIfAbsent(fileId(pair.get(0)), k -> new HashSet<>()).add(col);
        }
        return out;
    }

    /** 每个 fileId 必须是本项目的、没删的、不是文件夹，且过读取闸。 */
    private Map<Long, ProjectFile> projectFilesInScope(Long projectId, Long userId, List<Long> ids) {
        Map<Long, ProjectFile> byId = new HashMap<>();
        for (ProjectFile f : projectFiles.findAllById(ids)) byId.put(f.getId(), f);
        String prevProject = ProjectContextHolder.getProjectId();
        Long prevUser = ProjectContextHolder.getUserId();
        java.util.function.LongPredicate prevReadable = ProjectContextHolder.getReadableProjects();
        ProjectContextHolder.setProjectId(String.valueOf(projectId));
        ProjectContextHolder.setUserId(userId);
        try {
            for (Long id : ids) {
                ProjectFile f = byId.get(id);
                if (f == null || !projectId.equals(f.getProjectId()) || Boolean.TRUE.equals(f.getIsDeleted())
                        || Boolean.TRUE.equals(f.getIsFolder()) || "folder".equalsIgnoreCase(f.getFileType())
                        || ToolFileGuard.rejectIfCannotRead(f, fileAccess) != null) {
                    throw PluginBridgeException.invalid(LangText.of("不是本项目里可读的文件：", "Not a readable file in this project: ") + id);
                }
            }
        } finally {
            ProjectContextHolder.clear();
            if (prevProject != null) ProjectContextHolder.setProjectId(prevProject);
            if (prevUser != null) ProjectContextHolder.setUserId(prevUser);
            ProjectContextHolder.setReadableProjects(prevReadable);
        }
        return byId;
    }

    /**
     * 开跑时：范围内的格子标 pending（旧答案保留，界面灰显）；同一列别的格子（不在范围或锁定跳过）
     * 问题改了的标 stale_prompt。
     */
    private List<ExtractionCell> markPending(RunCtx ctx) {
        ExtractionRun run = ctx.run;
        Map<String, ExtractionColumn> colById = new HashMap<>();
        for (ExtractionColumn c : ctx.cols) colById.put(c.id(), c);
        Map<String, ExtractionCell> existing = new HashMap<>();
        List<ExtractionCell> all = cells.findByPluginIdAndProjectIdAndTableRef(run.getPluginId(), run.getProjectId(), run.getTableRef());
        for (ExtractionCell c : all) existing.put(c.getFileId() + "|" + c.getColumnId(), c);
        List<ExtractionCell> save = new ArrayList<>();
        Set<String> inScope = new HashSet<>();
        LocalDateTime now = LocalDateTime.now();
        for (FileWork fw : ctx.files.values()) {
            for (ExtractionColumn c : fw.cols) {
                String k = fw.row.getFileId() + "|" + c.id();
                inScope.add(k);
                ExtractionCell cell = existing.get(k);
                if (cell == null) {
                    cell = new ExtractionCell();
                    cell.setPluginId(run.getPluginId());
                    cell.setProjectId(run.getProjectId());
                    cell.setTableRef(run.getTableRef());
                    cell.setFileId(fw.row.getFileId());
                    cell.setColumnId(c.id());
                }
                cell.setStatus(ExtractionCell.PENDING);
                cell.setRunId(run.getId());
                cell.setSeq(nextSeq(ctx.key()));
                cell.setUpdatedAt(now);
                save.add(cell);
            }
        }
        for (ExtractionCell cell : all) {
            ExtractionColumn c = colById.get(cell.getColumnId());
            if (c == null || inScope.contains(cell.getFileId() + "|" + cell.getColumnId())) continue;
            ExtractionPrompts.PlaybookRef pb = ctx.playbooksByCol.get(c.id());
            if (pb != null && !java.util.Objects.equals(pb.playbookContentHash(), cell.getPlaybookContentHash())
                    && ExtractionCell.DONE.equals(cell.getStatus())) {
                cell.setStatus("stale_playbook");
                cell.setSeq(nextSeq(ctx.key()));
                cell.setUpdatedAt(now);
                save.add(cell);
                continue;
            }
            if (cell.getPromptHash() != null && !cell.getPromptHash().equals(c.promptHash())
                    && ExtractionCell.DONE.equals(cell.getStatus())) {
                cell.setStatus(ExtractionCell.STALE_PROMPT);
                cell.setSeq(nextSeq(ctx.key()));
                cell.setUpdatedAt(now);
                save.add(cell);
            }
        }
        return saveInBatches(cells, save, SAVE_BATCH_SIZE);
    }

    private long nextSeq(String key) {
        return seqs.computeIfAbsent(key, k -> {
            String[] p = k.split("\\|", 3);
            return new AtomicLong(cells.maxSeq(p[0], Long.valueOf(p[1]), p[2]));
        }).incrementAndGet();
    }

    // ================================================================== reading

    private void beginReading(RunCtx ctx) {
        synchronized (ctx) {
            ctx.run.setStatus(ExtractionRun.READING);
            ctx.queue.clear();
            for (FileWork fw : ctx.files.values()) {
                if (fw.todo && needsWork(fw) && fw.text == null) ctx.queue.add(fw);
            }
            ctx.pendingPhase = ctx.queue.size();
            flush(ctx, true);
            if (ctx.pendingPhase == 0) {
                afterReading(ctx);
                return;
            }
            pump(ctx, true);
        }
    }

    private boolean needsWork(FileWork fw) {
        return !ExtractionFile.DONE.equals(fw.row.getStatus()) && !fw.cols.isEmpty()
                && !(ExtractionFile.FAILED.equals(fw.row.getStatus()) && !retryable(fw.row.getFailureClass()));
    }

    static boolean retryable(String failureClass) {
        return "model_error".equals(failureClass) || "timeout".equals(failureClass) || "cancelled".equals(failureClass)
                || failureClass == null;
    }

    /** 在 synchronized(ctx) 里调：把排队的文件补进线程池，每次运行同时最多 PER_RUN_FILES 份。 */
    private void pump(RunCtx ctx, boolean reading) {
        while (ctx.inFlight < PER_RUN_FILES && !ctx.queue.isEmpty() && !ctx.cancelled) {
            FileWork fw = ctx.queue.poll();
            ctx.inFlight++;
            filePool.submit(() -> {
                try {
                    if (reading) readFile(ctx, fw);
                    else processFile(ctx, fw);
                } catch (Throwable t) {
                    log.warn("extraction run {} file {} failed: {}", ctx.run.getId(), fw.row.getFileId(), LogSafe.why(t));
                    failFile(ctx, fw, "model_error", text(ctx, "处理这份文件时出错，可以重试", "Something went wrong with this file; you can retry"));
                } finally {
                    synchronized (ctx) {
                        ctx.inFlight--;
                        ctx.pendingPhase--;
                        if (!ctx.cancelled) {
                            if (ctx.pendingPhase <= 0) {
                                if (reading) afterReading(ctx);
                                else finish(ctx);
                            } else {
                                pump(ctx, reading);
                            }
                        }
                    }
                }
            });
        }
    }

    private void readFile(RunCtx ctx, FileWork fw) {
        if (ctx.cancelled) return;
        synchronized (ctx) {
            fw.row.setStatus(ExtractionFile.READING);
        }
        ReadRowOutcome outcome = readRowText(ctx, fw);
        synchronized (ctx) {
            if (ctx.cancelled) return;
            fw.row.setFileStamp(outcome.stamp());
            fw.groupFailedClass = outcome.failedClass();
            fw.groupFailedDetail = outcome.failedDetail();
            applyRead(ctx, fw, outcome.text(), outcome.spans());
            flush(ctx, false);
        }
    }

    private record ReadRowOutcome(DocumentReadService.RunText text, String stamp, List<QuoteVerifier.FileSpan> spans,
                                  String failedClass, String failedDetail) {}

    /** 读取单份文件或整个多文件组（按成员顺序拼接正文并记录各文件区间）。任一成员读不了则整组标为未读全。 */
    private ReadRowOutcome readRowText(RunCtx ctx, FileWork fw) {
        if (!fw.isGroup()) {
            DocumentReadService.RunText t = readAsPayer(ctx, fw.file);
            return new ReadRowOutcome(t, reader.stamp(fw.file), null, null, null);
        }
        StringBuilder sb = new StringBuilder();
        List<QuoteVerifier.FileSpan> spans = new ArrayList<>();
        StringBuilder stamps = new StringBuilder();
        long charsTotal = 0;
        boolean allFullyRead = true;
        DocumentReadService.RunText firstFailure = null;
        String firstFailedName = null;
        int failedCount = 0;
        int idx = 0;
        int n = fw.groupFiles.size();
        for (ProjectFile member : fw.groupFiles) {
            idx++;
            if (Boolean.TRUE.equals(member.getIsDeleted())) {
                allFullyRead = false;
                failedCount++;
                if (firstFailure == null) {
                    firstFailure = new DocumentReadService.RunText(null, null, 0, false, "no_permission",
                            text(ctx, "文件已删除", "the file was deleted"));
                    firstFailedName = member.getName();
                }
                continue;
            }
            String st = reader.stamp(member);
            if (stamps.length() > 0) stamps.append(',');
            stamps.append(member.getId()).append('@').append(st == null ? "" : st);
            DocumentReadService.RunText mt = st == null ? null : cached(member, st);
            if (mt == null) {
                mt = readAsPayer(ctx, member);
                if (!mt.failed() && st != null) textCache.put(member.getId(), st, mt);
            }
            if (mt.failed()) {
                allFullyRead = false;
                failedCount++;
                if (firstFailure == null) {
                    firstFailure = mt;
                    firstFailedName = member.getName();
                }
                continue;
            }
            charsTotal += mt.charsTotal();
            if (!mt.fullyRead()) allFullyRead = false;
            String header = (sb.length() > 0 ? "\n\n" : "") + "[FILE " + idx + "/" + n + ": " + ExtractionPrompts.oneLine(member.getName(), 200) + "]\n";
            if (sb.length() + header.length() >= maxFileChars) {
                allFullyRead = false;
                continue;
            }
            sb.append(header);
            int start = sb.length();
            int remain = maxFileChars - start;
            String chunk = mt.text().length() <= remain ? mt.text() : mt.text().substring(0, remain);
            if (chunk.length() < mt.text().length()) allFullyRead = false;
            sb.append(chunk);
            int end = sb.length();
            String locType = DocumentReadService.isPdf(member) ? "pdf" : "docx";
            spans.add(new QuoteVerifier.FileSpan(member.getId(), member.getName(), locType, start, end, mt));
        }
        String groupStamp = compactStamp(stamps.toString());
        if (spans.isEmpty()) {
            DocumentReadService.RunText fail = firstFailure != null ? firstFailure
                    : new DocumentReadService.RunText(null, null, 0, false, DocumentReadService.EMPTY,
                    text(ctx, "文件组里没有可读的文件", "No readable files in this group"));
            return new ReadRowOutcome(fail, groupStamp, null, fail.failureClass(), fail.reason());
        }
        String failedCls = null;
        String failedDet = null;
        if (failedCount > 0 && firstFailure != null) {
            failedCls = firstFailure.failureClass();
            failedDet = text(ctx,
                    "文件组中有 " + failedCount + " 份文件无法读取（如 " + cap(firstFailedName, 60) + "），这一格没有读全",
                    failedCount + " file(s) in this group could not be read (e.g. " + cap(firstFailedName, 60) + "); this cell was not fully read");
        }
        return new ReadRowOutcome(new DocumentReadService.RunText(sb.toString(), null, charsTotal, allFullyRead, null, null),
                groupStamp, spans, failedCls, failedDet);
    }

    public static String compactStamp(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        if (raw.length() <= 64) return raw;
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("g:");
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return raw.substring(0, 64);
        }
    }

    /**
     * 在发起人的作用域里读：扫描件是否云端识别按发起人自己的「扫描件识别」设置（决定 6）。运行线程上原本没有用户，
     * 识别同意按「每次询问」处理，设置里允许了也从不识别（film #5）。
     */
    private DocumentReadService.RunText readAsPayer(RunCtx ctx, ProjectFile file) {
        return PlatformAiUserScope.call(ctx.run.getUserId(), () -> reader.readForRun(file, maxFileChars, ctx.run.getLanguage()));
    }

    /** 在 synchronized(ctx) 里：记下读取结果与覆盖事实。文件组的成员正文一并计入全宿主留存额度。 */
    private void applyRead(RunCtx ctx, FileWork fw, DocumentReadService.RunText t, List<QuoteVerifier.FileSpan> spans) {
        ExtractionFile row = fw.row;
        row.setUpdatedAt(LocalDateTime.now());
        if (t.failed()) {
            row.setStatus(ExtractionFile.FAILED);
            row.setFailureClass(t.failureClass());
            row.setFailureDetail(cap(t.reason(), 200));
            row.setFullyRead(false);
            releaseText(fw);
            fw.text = t;
            return;
        }
        row.setStatus(ExtractionFile.READ);
        row.setFailureClass(null);
        row.setFailureDetail(null);
        row.setCharsTotal(t.charsTotal());
        row.setCharsRead(t.text().length());
        row.setFullyRead(t.fullyRead());
        row.setPageCount(t.pageCount());
        row.setWindowsTotal(windows(ctx, t.text()).size());
        // 留存额度按全宿主算（含文件组成员 RunText）：超了就不留，跑到时从缓存取或重读
        releaseText(fw);
        long len = t.text().length();
        if (spans != null) {
            for (QuoteVerifier.FileSpan sp : spans) {
                if (sp.runText() != null && sp.runText().text() != null) len += sp.runText().text().length();
            }
        }
        if (keptChars.addAndGet(len) <= keepTextChars) {
            fw.text = t;
            fw.groupSpans = spans;
            fw.kept = len;
        } else {
            keptChars.addAndGet(-len);
            fw.text = null;
            fw.groupSpans = null;
        }
        if (!fw.isGroup()) textCache.put(fw.row.getFileId(), fw.row.getFileStamp(), t);
    }

    /** 全部读完：算预估；超过门槛等宿主确认，否则开跑。在 synchronized(ctx) 里调。 */
    private void afterReading(RunCtx ctx) {
        ExtractionRun run = ctx.run;
        int filesRead = 0, filesPartial = 0, filesFailed = 0;
        Estimate est = new Estimate();
        for (FileWork fw : ctx.files.values()) {
            ExtractionFile row = fw.row;
            if (ExtractionFile.FAILED.equals(row.getStatus())) {
                filesFailed++;
                continue;
            }
            if (row.getCharsRead() > 0 || ExtractionFile.READ.equals(row.getStatus()) || ExtractionFile.DONE.equals(row.getStatus())) filesRead++;
            if (!row.isFullyRead() && row.getCharsTotal() > 0) filesPartial++;
            if (!fw.todo || !needsWork(fw)) continue;
            est.addLayers(ExtractionColumn.topologicalLayers(fw.cols), row.getWindowsTotal(), row.getCharsRead(),
                    fw.text == null ? null : fw.text.text(), ctx.playbooksByCol);
        }
        long calls = est.calls;
        run.setFilesRead(filesRead);
        run.setFilesPartial(filesPartial);
        run.setFilesFailed(filesFailed);
        run.setEstimateCalls((int) Math.min(Integer.MAX_VALUE, calls));
        run.setEstimateWindows((int) Math.min(Integer.MAX_VALUE, est.windows));
        run.setEstimateCents(PlatformAiUserScope.call(run.getUserId(), () ->
                costService.estimateCents(run.getModelId(), est.tokensIn, est.tokensOut, est.typicalPrompt, ctx.rate)));
        if (calls > confirmThreshold && run.getConfirmedAt() == null) {
            run.setStatus(ExtractionRun.AWAITING_CONFIRMATION);
            // 等确认可能等很久：读好的正文不占着内存（确认后从缓存取或重读）
            releaseTexts(ctx);
            flush(ctx, true);
            return;
        }
        beginRunning(ctx);
    }

    private void beginRunning(RunCtx ctx) {
        ctx.run.setStatus(ExtractionRun.RUNNING);
        // 实际调用的硬上限：预估（确认框里给的数）的 1.2 倍，不低于免确认门槛。JSON 不合格重问、合并重问、
        // 重试都算在里面；到了就停下（partial），剩下的由付费人「继续」时重新预估、超过门槛再确认。
        ctx.budget = Math.max(confirmThreshold, (int) Math.min(Integer.MAX_VALUE, (long) Math.ceil(ctx.run.getEstimateCalls() * 1.2)));
        ctx.callsReserved.set(0);
        ctx.queue.clear();
        for (FileWork fw : ctx.files.values()) {
            if (!fw.todo || ExtractionFile.DONE.equals(fw.row.getStatus())) continue;
            ctx.queue.add(fw);
        }
        ctx.pendingPhase = ctx.queue.size();
        flush(ctx, true);
        if (ctx.pendingPhase == 0) {
            finish(ctx);
            return;
        }
        pump(ctx, false);
    }

    // ================================================================== processing one file

    private List<ExtractionPrompts.Window> windows(RunCtx ctx, String text) {
        long pbChars = maxPlaybookCharsAcrossCols(ctx.cols, ctx.playbooksByCol);
        return windows(ctx.run.getModelId(), text, pbChars);
    }

    private List<ExtractionPrompts.Window> windows(String modelId, String text) {
        return windows(modelId, text, 0);
    }

    private List<ExtractionPrompts.Window> windows(String modelId, String text, long extraPromptChars) {
        int tokens = windowTokens;
        try {
            tokens = chatModelFactory.platformContextBudget(modelId, windowTokens, CONTEXT_SHARE);
        } catch (Exception ignored) {
            // 目录取不到上下文容量：按默认窗口
        }
        double cpt = Windowing.charsPerToken(text);
        int rawChars = (int) Math.max(2_000, tokens * cpt);
        if (extraPromptChars > 0) {
            // 给参考标准正文预留预算，避免较小上下文窗口下因附加 playbook 超限
            int reserve = (int) Math.min(rawChars - 2_000L, Math.max(0L, extraPromptChars / 2));
            rawChars = Math.max(2_000, rawChars - reserve);
        }
        return Windowing.split(text, rawChars, Math.min(OVERLAP_CHARS, rawChars / 4));
    }

    /** The cache key is time and size, which the mark does not change. */
    private DocumentReadService.RunText cached(ProjectFile file, String stamp) {
        return ProjectFileAccessService.canAiRead(file) ? textCache.get(file.getId(), stamp) : null;
    }

    /** A run can wait for confirmation or be paused after it read the text; a file marked meanwhile is read again, and refused. */
    private boolean markedSinceRead(FileWork fw) {
        boolean marked = false;
        for (ProjectFile f : fw.isGroup() ? fw.groupFiles : List.of(fw.file)) {
            if (projectFiles.findById(f.getId()).filter(now -> !ProjectFileAccessService.canAiRead(now)).isEmpty()) continue;
            f.setAiBlocked(true);
            marked = true;
        }
        return marked;
    }

    private void processFile(RunCtx ctx, FileWork fw) throws Exception {
        if (ctx.cancelled || ctx.fatal != null) return;
        if (fw.cols.isEmpty()) {
            synchronized (ctx) {
                fw.row.setStatus(ExtractionFile.DONE);
                ctx.run.setFilesDone(ctx.run.getFilesDone() + 1);
                flush(ctx, false);
            }
            return;
        }
        DocumentReadService.RunText t = fw.text;
        List<QuoteVerifier.FileSpan> localSpans = fw.groupSpans;
        if (markedSinceRead(fw)) {
            t = null;
            localSpans = null;
        }
        if (t == null || (fw.isGroup() && localSpans == null)) {
            if (!fw.isGroup()) t = cached(fw.file, fw.row.getFileStamp());
            if (t == null || (fw.isGroup() && localSpans == null)) {
                ReadRowOutcome outcome = readRowText(ctx, fw);
                t = outcome.text();
                localSpans = outcome.spans();
                synchronized (ctx) {
                    if (ctx.cancelled) return;
                    fw.row.setFileStamp(outcome.stamp());
                    fw.groupFailedClass = outcome.failedClass();
                    fw.groupFailedDetail = outcome.failedDetail();
                    applyRead(ctx, fw, t, localSpans);
                }
            }
        }
        synchronized (ctx) {
            // 停下之后醒来的旧线程不再落库：「继续」可能已经用同一个 runId 接手了这些格子
            if (ctx.cancelled) return;
            fw.row.setStatus(t.failed() ? ExtractionFile.FAILED : ExtractionFile.RUNNING);
            if (!setCellStatus(ctx, fw, ExtractionCell.RUNNING)) return;
        }
        if (t.failed()) {
            writeFailure(ctx, fw, t.failureClass(), t.reason(), false);
            return;
        }
        String text = t.text();
        QuoteVerifier verifier = fw.isGroup() && localSpans != null
                ? new QuoteVerifier(text, localSpans)
                : new QuoteVerifier(text, t);
        List<ExtractionPrompts.Window> wins = windows(ctx, text);
        String name = fw.file.getName();
        long total = t.charsTotal();
        List<String> groupNames = fw.isGroup() ? fw.groupFiles.stream()
                .map(f -> ProjectFileAccessService.canAiRead(f) ? f.getName() : ProjectFileAccessService.aiBlockedName()).toList() : List.of();
        String locType = DocumentReadService.isPdf(fw.file) ? "pdf" : "docx";

        // 条件依赖列：若存在依赖列，先加载该行已有单元格（及律师修改覆盖），再按拓扑波次逐波运行
        boolean hasDeps = fw.cols.stream().anyMatch(c -> !c.dependsOn().isEmpty());
        Map<String, Map<String, Object>> resolvedDeps = hasDeps ? loadPriorDepCells(ctx, fw) : new HashMap<>();
        List<List<ExtractionColumn>> layers = ExtractionColumn.topologicalLayers(fw.cols);

        Map<String, Map<String, Object>> cellsOut = new LinkedHashMap<>();
        Set<String> allIncomplete = new HashSet<>();
        boolean[] windowOk = new boolean[wins.size()];
        java.util.Arrays.fill(windowOk, true);

        for (List<ExtractionColumn> layer : layers) {
            if (ctx.cancelled || ctx.fatal != null) return;
            List<ExtractionColumn> runnable = new ArrayList<>();
            Map<String, String> depContext = new LinkedHashMap<>();
            for (ExtractionColumn c : layer) {
                if (c.dependsOn().isEmpty()) {
                    runnable.add(c);
                    continue;
                }
                DepCheck check = checkDependencies(ctx, c, resolvedDeps);
                if (!check.satisfied()) {
                    Map<String, Object> failure = new LinkedHashMap<>();
                    failure.put("class", "dependency_skipped");
                    failure.put("detail", check.detail());
                    failure.put("retryable", false);
                    failure.put("dependencyColumnId", check.missingColId());
                    failure.put("dependencyStatus", check.missingStatus());
                    Map<String, Object> cellM = cellMap(new AnswerReconciler.Cell("not_read", false,
                            Map.of("type", c.type()), null, List.of(), null, null, failure));
                    cellsOut.put(c.id(), cellM);
                    resolvedDeps.put(c.id(), cellM);
                    continue;
                }
                depContext.putAll(check.context());
                runnable.add(c);
            }
            if (runnable.isEmpty()) continue;

            List<List<ExtractionColumn>> groups = batchColumnsWithPlaybookBudget(runnable, ctx.playbooksByCol);
            Map<String, List<AnswerReconciler.Candidate>> byCol = new LinkedHashMap<>();
            Map<String, AnswerReconciler.Quote> related = new HashMap<>();
            Set<String> incomplete = new HashSet<>();
            List<Future<AnswerReconciler.WindowResult>> futures = new ArrayList<>();
            List<List<ExtractionColumn>> futureCols = new ArrayList<>();
            // 同一份文件同时最多 PER_RUN_CALLS 个任务占着线程（长文件 × 多列一次全提交会开出上百个线程，都卡在每次运行的并发闸上）
            Semaphore slots = new Semaphore(PER_RUN_CALLS);
            for (ExtractionPrompts.Window w : wins) {
                for (List<ExtractionColumn> g : groups) {
                    slots.acquire();
                    Map<String, ExtractionPrompts.PlaybookRef> batchPlaybooks = playbooksForBatch(ctx, g);
                    futures.add(callPool.submit(() -> {
                        try {
                            return windowCall(ctx, name, w, total, g, verifier, depContext, batchPlaybooks, groupNames);
                        } finally {
                            slots.release();
                        }
                    }));
                    futureCols.add(g);
                }
            }
            for (int i = 0; i < futures.size(); i++) {
                AnswerReconciler.WindowResult r;
                try {
                    r = futures.get(i).get();
                } catch (Exception e) {
                    r = null;
                }
                if (r == null) {
                    windowOk[i / groups.size()] = false;
                    for (ExtractionColumn c : futureCols.get(i)) incomplete.add(c.id());
                    continue;
                }
                for (ExtractionColumn c : futureCols.get(i)) {
                    // 模型漏答这一列：这个窗口对这一列算没读到
                    if (!r.answered().contains(c.id())) incomplete.add(c.id());
                }
                for (AnswerReconciler.Candidate cand : r.candidates().values()) {
                    byCol.computeIfAbsent(cand.columnId(), k -> new ArrayList<>()).add(cand);
                }
                r.related().forEach(related::putIfAbsent);
            }
            if (ctx.cancelled) return;
            for (List<AnswerReconciler.Candidate> list : byCol.values()) {
                list.sort((a, b) -> Integer.compare(a.window(), b.window()));
                // 有核验通过的就不用没核验的（编出来的「适用中国法律」通常就没有能核验的引文）
                if (list.stream().anyMatch(AnswerReconciler.Candidate::verified)) list.removeIf(c -> !c.verified());
            }
            Map<String, AnswerReconciler.Candidate> finals = reconcile(ctx, fw, runnable, wins, byCol);
            for (ExtractionColumn c : runnable) {
                Map<String, Object> looked = new LinkedHashMap<>();
                looked.put("windows", (incomplete.contains(c.id()) ? countAnswered(c.id(), futures, futureCols) : wins.size()) + "/" + wins.size());
                looked.put("chars", text.length() + "/" + total);
                ExtractionPrompts.PlaybookRef pb = ctx.playbooksByCol.get(c.id());
                if (pb != null && pb.coverage() != null) {
                    var coverage = pb.coverage();
                    looked.put("playbook", Map.of("fileId", pb.fileId(), "playbookContentHash", pb.playbookContentHash(),
                            "charsRead", coverage.charsRead(), "charsTotal", coverage.charsTotal(),
                            "sectionsRead", coverage.sectionsRead(), "sectionsTotal", coverage.sectionsTotal()));
                }
                AnswerReconciler.Candidate cand = finals.get(c.id());
                AnswerReconciler.Cell cell;
                if (cand != null) {
                    cell = AnswerReconciler.clauseCell(cand, locType, looked,
                            text(ctx, "引文没有直接写明这个答案，请核对", "The quote does not state this answer directly; please check"));
                } else if (t.fullyRead() && !incomplete.contains(c.id())) {
                    AnswerReconciler.Quote rel = related.get(c.id());
                    if (rel != null) looked.put("related", AnswerReconciler.quoteMap(rel, locType));
                    cell = new AnswerReconciler.Cell("silent", false, Map.of("type", c.type()), null, List.of(), looked, null, null);
                } else {
                    Map<String, Object> failure = new LinkedHashMap<>();
                    if (incomplete.contains(c.id())) {
                        failure.put("class", "model_error");
                        failure.put("detail", text(ctx, "部分段落 AI 没有答复，这一格没有读全", "AI did not answer for some parts; this cell was not fully read"));
                        failure.put("retryable", true);
                    } else if (fw.groupFailedClass != null) {
                        failure.put("class", fw.groupFailedClass);
                        failure.put("detail", fw.groupFailedDetail != null ? fw.groupFailedDetail
                                : text(ctx, "文件组中有部分文件无法读取，这一格没有读全", "Some files in this group could not be read; this cell was not fully read"));
                        failure.put("retryable", retryable(fw.groupFailedClass));
                    } else {
                        failure.put("class", "too_large");
                        failure.put("detail", text(ctx, "文件超过 " + maxFileChars + " 字，只读了前面的部分",
                                "The file is longer than " + maxFileChars + " characters; only the first part was read"));
                        failure.put("retryable", false);
                    }
                    cell = new AnswerReconciler.Cell("not_read", false, Map.of("type", c.type()), null, List.of(), looked, null, failure);
                }
                Map<String, Object> cm = cellMap(cell);
                cellsOut.put(c.id(), cm);
                resolvedDeps.put(c.id(), cm);
            }
            allIncomplete.addAll(incomplete);
        }
        int windowsDone = 0;
        for (boolean ok : windowOk) if (ok) windowsDone++;
        synchronized (ctx) {
            if (ctx.cancelled) return;
            fw.row.setWindowsTotal(wins.size());
            fw.row.setWindowsDone(windowsDone);
            boolean failedSome = !allIncomplete.isEmpty();
            if (!writeCells(ctx, fw, cellsOut, ExtractionFile.DONE, failedSome ? "model_error" : fw.row.getFailureClass(),
                    failedSome ? text(ctx, "部分段落 AI 没有答复", "AI did not answer for some parts") : fw.row.getFailureDetail())) return;
            ctx.run.setFilesDone(ctx.run.getFilesDone() + 1);
            if (failedSome) ctx.run.setFilesFailed(ctx.run.getFilesFailed() + 1);
            releaseText(fw);
            fw.text = null;
            fw.groupSpans = null;
            flush(ctx, false);
        }
    }

    private record DepCheck(boolean satisfied, Map<String, String> context, String missingColId, String missingStatus, String detail) {}

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> loadPriorDepCells(RunCtx ctx, FileWork fw) {
        Long fileId = fw.row.getFileId();
        String curStamp = fw.row.getFileStamp();
        Map<String, Map<String, Object>> out = new HashMap<>();
        List<ExtractionCell> stored = cells.findByPluginIdAndProjectIdAndTableRefAndFileIdIn(
                ctx.run.getPluginId(), ctx.run.getProjectId(), ctx.run.getTableRef(), List.of(fileId));
        for (ExtractionCell ec : stored) {
            if (ec.getBasis() == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            boolean stale = ExtractionCell.STALE_PROMPT.equals(ec.getStatus()) || "stale_playbook".equals(ec.getStatus())
                    || (curStamp != null && ec.getFileStamp() != null && !curStamp.equals(ec.getFileStamp()));
            if (!stale && ec.getPlaybookFileId() != null) {
                ProjectFile pb = projectFiles.findById(ec.getPlaybookFileId()).orElse(null);
                stale = pb == null || Boolean.TRUE.equals(pb.getIsDeleted()) || !ctx.run.getProjectId().equals(pb.getProjectId())
                        || !java.util.Objects.equals(ec.getPlaybookContentHash(), reader.contentHash(pb));
            }
            if (stale) {
                m.put("basis", "stale");
            } else {
                m.put("basis", ec.getBasis());
                Object val = parse(ec.getValueJson());
                if (val instanceof Map<?, ?> vm) m.put("value", vm);
            }
            out.put(ec.getColumnId(), m);
        }
        Map<String, Map<String, String>> overrides = ctx.dependencyValues.get(fileId);
        if (overrides != null) {
            for (Map.Entry<String, Map<String, String>> e : overrides.entrySet()) {
                Map<String, String> ov = e.getValue();
                Map<String, Object> m = new LinkedHashMap<>();
                String basis = ov.getOrDefault("basis", "clause");
                m.put("basis", basis);
                Map<String, Object> val = new LinkedHashMap<>();
                if (ov.get("text") != null) val.put("text", ov.get("text"));
                if (ov.get("reason") != null) val.put("reason", ov.get("reason"));
                m.put("value", val);
                if (ov.get("title") != null && !ov.get("title").isBlank()) m.put("title", ov.get("title"));
                out.put(e.getKey(), m);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private DepCheck checkDependencies(RunCtx ctx, ExtractionColumn col, Map<String, Map<String, Object>> resolved) {
        Map<String, String> context = new LinkedHashMap<>();
        for (String depId : col.dependsOn()) {
            ExtractionColumn depCol = ctx.colById.get(depId);
            Map<String, Object> cell = resolved.get(depId);
            String depTitle = depCol != null && !depCol.title().isEmpty() ? depCol.title()
                    : (cell != null && cell.get("title") instanceof String ts && !ts.isBlank() ? ts : depId);
            if (cell == null) {
                return new DepCheck(false, Map.of(), depId, "missing",
                        text(ctx, "已跳过：依赖列「" + depTitle + "」尚未运行", "Skipped: dependency column \"" + depTitle + "\" has not been run"));
            }
            String basis = String.valueOf(cell.get("basis"));
            if ("stale".equals(basis)) {
                return new DepCheck(false, Map.of(), depId, "stale",
                        text(ctx, "已跳过：依赖列「" + depTitle + "」的结果已过时，请先重跑依赖列",
                                "Skipped: dependency column \"" + depTitle + "\" is out of date; rerun it first"));
            }
            if ("silent".equals(basis)) {
                return new DepCheck(false, Map.of(), depId, "silent",
                        text(ctx, "已跳过：依赖列「" + depTitle + "」未约定", "Skipped: dependency column \"" + depTitle + "\" is not stated"));
            }
            if (!"clause".equals(basis)) {
                return new DepCheck(false, Map.of(), depId, "failed",
                        text(ctx, "已跳过：依赖列「" + depTitle + "」未读成", "Skipped: dependency column \"" + depTitle + "\" was not read"));
            }
            Map<String, Object> val = cell.get("value") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            String ansText = val.get("text") != null ? String.valueOf(val.get("text"))
                    : val.get("date") != null ? String.valueOf(val.get("date"))
                    : val.get("bool") != null ? String.valueOf(val.get("bool")) : "";
            String reason = val.get("reason") != null ? String.valueOf(val.get("reason")) : "";
            String summary = ansText.isEmpty() ? reason : (reason.isEmpty() ? ansText : ansText + " — " + reason);
            context.put(depTitle + " (" + depId + ")", summary);
        }
        return new DepCheck(true, context, null, null, null);
    }

    private Map<String, ExtractionPrompts.PlaybookRef> playbooksForBatch(RunCtx ctx, List<ExtractionColumn> batch) {
        if (ctx.playbooksByCol.isEmpty()) return Map.of();
        Map<String, ExtractionPrompts.PlaybookRef> out = new LinkedHashMap<>();
        for (ExtractionColumn c : batch) {
            ExtractionPrompts.PlaybookRef pb = ctx.playbooksByCol.get(c.id());
            if (pb != null) out.put(c.id(), pb);
        }
        return out;
    }

    private static int countAnswered(String colId, List<Future<AnswerReconciler.WindowResult>> futures,
                                     List<List<ExtractionColumn>> futureCols) {
        int n = 0;
        for (int i = 0; i < futures.size(); i++) {
            boolean has = futureCols.get(i).stream().anyMatch(c -> c.id().equals(colId));
            if (!has) continue;
            try {
                AnswerReconciler.WindowResult r = futures.get(i).get();
                if (r != null && r.answered().contains(colId)) n++;
            } catch (Exception ignored) {
                // 没答
            }
        }
        return n;
    }

    /** 一个窗口一组列：调用模型，JSON 不合格重问一次；失败返回 null。 */
    private AnswerReconciler.WindowResult windowCall(RunCtx ctx, String name, ExtractionPrompts.Window w, long total,
                                                    List<ExtractionColumn> cols, QuoteVerifier verifier,
                                                    Map<String, String> depContext,
                                                    Map<String, ExtractionPrompts.PlaybookRef> playbooks,
                                                    List<String> groupNames) {
        String language = ctx.run.getLanguage();
        for (int attempt = 0; attempt < 2; attempt++) {
            if (ctx.cancelled || ctx.fatal != null) return null;
            String tag = Long.toHexString(ThreadLocalRandom.current().nextLong() | Long.MIN_VALUE);
            List<ChatMessage> msgs = List.of(SystemMessage.from(ExtractionPrompts.windowSystem(language)),
                    UserMessage.from(ExtractionPrompts.windowUser(cols, name, w, total, tag, depContext, playbooks, groupNames,
                            ctx.run.getTableInstructions())));
            String raw = callModel(ctx, msgs);
            if (raw == null) return null;
            if (ctx.websiteGateway && raw.isBlank()) return null;
            AnswerReconciler.WindowResult r = AnswerReconciler.parseWindow(raw, cols, w.index(), verifier, language, w.start(), w.end());
            if (r != null) return r;
            log.info("extraction run {}: window {}/{} answer was not valid JSON (attempt {})", ctx.run.getId(), w.index(), w.count(), attempt + 1);
        }
        return null;
    }

    /** 多处候选：值一致的直接合并，不一致的整份文件一次合并调用（每次最多 10 列）。 */
    private Map<String, AnswerReconciler.Candidate> reconcile(RunCtx ctx, FileWork fw, List<ExtractionColumn> targetCols,
                                                              List<ExtractionPrompts.Window> wins,
                                                              Map<String, List<AnswerReconciler.Candidate>> byCol) {
        Map<String, AnswerReconciler.Candidate> out = new HashMap<>();
        List<ExtractionColumn> need = new ArrayList<>();
        for (ExtractionColumn c : targetCols) {
            List<AnswerReconciler.Candidate> list = byCol.get(c.id());
            if (list == null || list.isEmpty()) continue;
            if (list.size() == 1) out.put(c.id(), list.get(0));
            else if (AnswerReconciler.agree(list)) out.put(c.id(), AnswerReconciler.mergeAgreeing(list));
            else need.add(c);
        }
        if (need.isEmpty()) return out;
        Map<Integer, List<String>> headings = new HashMap<>();
        for (ExtractionPrompts.Window w : wins) headings.put(w.index(), w.headings());
        String language = ctx.run.getLanguage();
        for (int i = 0; i < need.size(); i += COLUMNS_PER_CALL) {
            List<ExtractionColumn> group = need.subList(i, Math.min(need.size(), i + COLUMNS_PER_CALL));
            Map<String, List<AnswerReconciler.Candidate>> sub = new LinkedHashMap<>();
            for (ExtractionColumn c : group) sub.put(c.id(), byCol.get(c.id()));
            Map<String, AnswerReconciler.Candidate> got = new HashMap<>();
            for (int attempt = 0; attempt < 2 && got.isEmpty() && !ctx.cancelled && ctx.fatal == null; attempt++) {
                Map<String, AnswerReconciler.Quote> ids = new LinkedHashMap<>();
                String tag = Long.toHexString(ThreadLocalRandom.current().nextLong() | Long.MIN_VALUE);
                String tableInst = ctx.run.getTableInstructions();
                String instPrefix = (tableInst != null && !tableInst.isBlank())
                        ? "Table-wide review instructions:\n<<<TABLE_INSTRUCTIONS " + tag + ">>>\n"
                        + tableInst.trim() + "\n<<<END TABLE_INSTRUCTIONS " + tag + ">>>\n\n"
                        : "";
                String user = instPrefix + "Document: \"" + ExtractionPrompts.oneLine(fw.file.getName(), 200) + "\" ("
                        + wins.size() + " windows)\n\n<<<CANDIDATES " + tag + ">>>\n"
                        + AnswerReconciler.reconcileUser(group, sub, headings, wins.size(), ids) + "<<<END " + tag + ">>>\n";
                String raw = callModel(ctx, List.of(SystemMessage.from(ExtractionPrompts.reconcileSystem(language)), UserMessage.from(user)));
                if (raw == null) break;
                if (ctx.websiteGateway && raw.isBlank()) break;
                got = AnswerReconciler.parseReconcile(raw, group, ids, sub, language);
            }
            for (ExtractionColumn c : group) {
                if (got.containsKey(c.id())) {
                    AnswerReconciler.Candidate r = got.get(c.id());
                    if (r != null) out.put(c.id(), r);
                } else {
                    // 合并没有给出结论：取最后一处（后文优先），并如实标出多处说法不一
                    List<AnswerReconciler.Candidate> list = sub.get(c.id());
                    AnswerReconciler.Candidate last = list.get(list.size() - 1);
                    List<AnswerReconciler.Quote> quotes = new ArrayList<>();
                    for (AnswerReconciler.Candidate cand : list) for (AnswerReconciler.Quote q : cand.quotes()) {
                        if (quotes.size() < AnswerReconciler.MAX_QUOTES) quotes.add(q);
                    }
                    Map<String, Object> conflict = new LinkedHashMap<>();
                    conflict.put("kind", "inconsistent");
                    conflict.put("note", text(ctx, "文件里有多处说法不一致，请核对", "The document says different things in different places; please check"));
                    out.put(c.id(), new AnswerReconciler.Candidate(c.id(), last.window(), last.value(), quotes, last.verified(),
                            last.reason(), last.detail(), false, conflict, List.of(), last.doubtful()));
                }
            }
        }
        return out;
    }

    // ================================================================== model calls

    /** 一次模型调用：等频控名额 → 每次运行最多 4 个在途 → 发起人的平台作用域里调用并记账；可重试的失败重试 2 次。 */
    private String callModel(RunCtx ctx, List<ChatMessage> msgs) {
        ExtractionRun run = ctx.run;
        for (int attempt = 0; ; attempt++) {
            if (ctx.cancelled || ctx.fatal != null) return null;
            try {
                waitQuota(ctx);
                ctx.calls.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            boolean reserved = false;
            try {
                // 插件在运行中被停用或封禁：不再替它花钱（闸只在请求时查过一次）
                if (!pluginActive(run.getPluginId())) {
                    ctx.fatal = text(ctx, "插件已被停用或封禁，抽取已停下", "The plugin was disabled or revoked; the run stopped");
                    log.warn("extraction run {} stopped: plugin {} is disabled or revoked", run.getId(), run.getPluginId());
                    return null;
                }
                if (presence != null && !presence.exists(run.getProjectId())) {
                    // 案卷已删：不再替它花钱（dev-board#3032）
                    synchronized (ctx) {
                        stop(ctx);
                    }
                    return null;
                }
                if (ctx.callsReserved.incrementAndGet() > ctx.budget) {
                    ctx.callsReserved.decrementAndGet();
                    ctx.fatal = text(ctx, "AI 调用次数超过了预估，抽取已停下；点「继续」可接着读剩下的",
                            "The run used more AI calls than estimated and stopped; resume it to read the rest");
                    log.warn("extraction run {} stopped at its call budget of {}", run.getId(), ctx.budget);
                    return null;
                }
                reserved = true;
                Response<AiMessage> r = PlatformAiUserScope.call(run.getUserId(), () -> ctx.model.generate(msgs));
                recordUsage(ctx, r);
                return r == null || r.content() == null ? null : r.content().text();
            } catch (Exception e) {
                // 没有得到回答的调用不算进上限
                if (reserved) ctx.callsReserved.decrementAndGet();
                String msg = String.valueOf(e.getMessage());
                // 502：这一次可能已经处理并计费，不自动再问（dev-board#3198）
                boolean unsure = com.checkba.service.ai.LlmErrorClassifier.isMaybeProcessed(e);
                synchronized (ctx) {
                    if (msg.contains("429") || msg.toLowerCase(java.util.Locale.ROOT).contains("rate limit"))
                        run.setRateLimitErrors((run.getRateLimitErrors() == null ? 0 : run.getRateLimitErrors()) + 1);
                    if (!fatal(msg) && !ctx.websiteGateway && !unsure && attempt < 2)
                        run.setModelRetries((run.getModelRetries() == null ? 0 : run.getModelRetries()) + 1);
                }
                if (fatal(msg)) {
                    // 服务商原话可能带账户、路径等细节：插件只看到固定的一句，原文记日志
                    ctx.fatal = text(ctx, "AI 账户不可用（未登录、余额不足或密钥被拒），抽取已停下",
                            "The AI account is unavailable (signed out, out of balance or key rejected); the run stopped");
                    log.warn("extraction run {} stopped: {}", run.getId(), LogSafe.why(e));
                    return null;
                }
                if (ctx.websiteGateway || unsure || attempt >= 2) {
                    log.warn("extraction run {} model call failed{}: {}", run.getId(),
                            ctx.websiteGateway ? " (website gateway, no auto-retry)" : unsure ? " (may have been handled, no auto-retry)" : " after retries", LogSafe.why(e));
                    return null;
                }
            } finally {
                ctx.calls.release();
            }
            try {
                Thread.sleep(backoffMs * (attempt == 0 ? 1 : 3));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** 余额不足、未登录、密钥被拒：再试也不会好，整次运行停下来。 */
    static boolean fatal(String msg) {
        String m = msg == null ? "" : msg.toLowerCase();
        return m.contains("insufficient") || FATAL_CODE.matcher(m).find()
                || m.contains("余额不足") || com.checkba.service.account.TopUp.isUsedUp(m) || m.contains("not connected") || m.contains("未连接");
    }

    private boolean pluginActive(String pluginId) {
        return pluginService == null || (pluginService.isEnabled(pluginId) && pluginService.revokedReason(pluginId) == null);
    }

    private void waitQuota(RunCtx ctx) throws InterruptedException {
        while (!ctx.cancelled) {
            long wait = hostFactory.tryAcquireExtractionCall(ctx.run.getPluginId(), ctx.run.getUserId());
            if (wait <= 0) return;
            Thread.sleep(Math.min(wait, 2_000));
        }
    }

    private void recordUsage(RunCtx ctx, Response<AiMessage> r) {
        dev.langchain4j.model.output.TokenUsage u = r == null ? null : r.tokenUsage();
        Long id = null;
        try {
            if (u != null) {
                id = tokenUsageService.recordUsageReturningId(ctx.run.getProjectId(), ctx.run.getUserId(), ctx.run.getModelId(), u, null);
            }
        } catch (Exception e) {
            log.warn("extraction run {} usage record failed: {}", ctx.run.getId(), LogSafe.why(e));
        }
        if (id != null) {
            ExtractionRunUsage link = new ExtractionRunUsage();
            link.setRunId(ctx.run.getId());
            link.setTokenUsageId(id);
            try {
                usages.save(link);
            } catch (Exception e) {
                log.warn("extraction run {} usage link failed: {}", ctx.run.getId(), LogSafe.why(e));
            }
        }
        synchronized (ctx) {
            ctx.run.setCalls(ctx.run.getCalls() + 1);
            if (u != null) {
                ctx.run.setTokensIn(ctx.run.getTokensIn() + (u.inputTokenCount() == null ? 0 : u.inputTokenCount()));
                ctx.run.setTokensOut(ctx.run.getTokensOut() + (u.outputTokenCount() == null ? 0 : u.outputTokenCount()));
            }
            flush(ctx, false);
        }
    }

    // ================================================================== writing results

    private Map<String, Object> cellMap(AnswerReconciler.Cell c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("basis", c.basis());
        m.put("verified", c.verified());
        m.put("value", c.value());
        if (c.detail() != null) m.put("detail", c.detail());
        m.put("quotes", c.quotes());
        if (c.looked() != null) m.put("looked", c.looked());
        if (c.conflict() != null) m.put("conflict", c.conflict());
        if (c.failure() != null) m.put("failure", c.failure());
        return m;
    }

    private record Written(List<com.checkba.service.tabular.TabularAuditHook.ExtractedCellEvent> events, ExtractionFile row) {}

    /**
     * 在 synchronized(ctx) 里：一份文件的格子（upsert，seq++）和这份文件的结果一起写库，要么都成要么都不成。
     * 案卷或审阅表已删就停下这次运行，什么都不写，返回 false。
     */
    private boolean writeCells(RunCtx ctx, FileWork fw, Map<String, Map<String, Object>> out,
                               String status, String failureClass, String failureDetail) {
        ExtractionRun run = ctx.run;
        ExtractionFile row = fw.row;
        String oldStatus = row.getStatus(), oldClass = row.getFailureClass(), oldDetail = row.getFailureDetail();
        Written written = null;
        try {
            written = whileTableExists(run, () -> {
                var found = saveCells(ctx, fw, out);
                row.setStatus(status);
                row.setFailureClass(failureClass);
                row.setFailureDetail(cap(failureDetail, 200));
                row.setUpdatedAt(LocalDateTime.now());
                return new Written(found, runFiles.save(row));
            });
        } finally {
            if (written == null) {
                // 没写进去：内存里也不能算这份已经答完
                row.setStatus(oldStatus);
                row.setFailureClass(oldClass);
                row.setFailureDetail(oldDetail);
            }
        }
        if (written == null) {
            stop(ctx);
            return false;
        }
        fw.row = written.row();
        var events = written.events();
        if (!events.isEmpty()) {
            // 单独一个事务：审阅动态没记成，不能连累已经写好的格子
            whileTableExists(run, () -> {
                tabularAuditHook.onCellsExtracted(run, fw.row.getFileId(), events);
                return true;
            });
        }
        run.setCellsDone(Math.min(run.getCellsTotal(), run.getCellsDone() + out.size()));
        return true;
    }

    /** 写格子，返回要记的审阅动态。 */
    @SuppressWarnings("unchecked")
    private List<com.checkba.service.tabular.TabularAuditHook.ExtractedCellEvent> saveCells(RunCtx ctx, FileWork fw,
                                                                                         Map<String, Map<String, Object>> out) {
        ExtractionRun run = ctx.run;
        Map<String, ExtractionCell> existing = new HashMap<>();
        for (ExtractionCell c : cells.findByPluginIdAndProjectIdAndTableRefAndFileIdIn(run.getPluginId(), run.getProjectId(),
                run.getTableRef(), List.of(fw.row.getFileId()))) existing.put(c.getColumnId(), c);
        Set<String> lockedKeys = tabularAuditHook == null ? Set.of()
                : tabularAuditHook.lockedCellKeys(run.getPluginId(), run.getProjectId(), run.getTableRef(), List.of(fw.row.getFileId()));
        Map<String, ExtractionColumn> colById = new HashMap<>();
        for (ExtractionColumn c : ctx.cols) colById.put(c.id(), c);
        List<ExtractionCell> save = new ArrayList<>();
        List<com.checkba.service.tabular.TabularAuditHook.ExtractedCellEvent> auditEvents =
                tabularAuditHook != null ? new ArrayList<>(out.size()) : null;
        LocalDateTime now = LocalDateTime.now();
        for (Map.Entry<String, Map<String, Object>> e : out.entrySet()) {
            // Re-check explicit cell lock right before writing so mid-flight locks are never overwritten
            if (lockedKeys.contains(fw.row.getFileId() + ":" + e.getKey())) {
                continue;
            }
            ExtractionCell cell = existing.get(e.getKey());
            boolean hadAnswer = cell != null && cell.getBasis() != null && !"not_read".equals(cell.getBasis());
            String oldSummary = hadAnswer ? summarizeCellValue(cell.getBasis(), cell.getValueJson(), cell.getDetail()) : null;
            if (cell == null) {
                cell = new ExtractionCell();
                cell.setPluginId(run.getPluginId());
                cell.setProjectId(run.getProjectId());
                cell.setTableRef(run.getTableRef());
                cell.setFileId(fw.row.getFileId());
                cell.setColumnId(e.getKey());
            }
            Map<String, Object> m = e.getValue();
            cell.setRunId(run.getId());
            cell.setStatus(ExtractionCell.DONE);
            cell.setBasis((String) m.get("basis"));
            cell.setVerified(Boolean.TRUE.equals(m.get("verified")));
            cell.setValueJson(capJson(m.get("value"), 4_000));
            cell.setQuotesJson(capJson(m.get("quotes"), 12_000));
            cell.setDetail(cap((String) m.get("detail"), 1_200));
            cell.setLookedJson(m.get("looked") == null ? null : capJson(m.get("looked"), 4_000));
            cell.setConflictJson(m.get("conflict") == null ? null : capJson(m.get("conflict"), 12_000));
            cell.setFailureJson(m.get("failure") == null ? null : capJson(m.get("failure"), 600));
            ExtractionColumn col = colById.get(e.getKey());
            cell.setPromptHash(col == null ? null : col.promptHash());
            ExtractionPrompts.PlaybookRef pb = ctx.playbooksByCol.get(e.getKey());
            cell.setPlaybookFileId(pb == null ? null : pb.fileId());
            cell.setPlaybookContentHash(pb == null ? null : pb.playbookContentHash());
            cell.setFileStamp(fw.row.getFileStamp());
            cell.setSeq(nextSeq(ctx.key()));
            cell.setUpdatedAt(now);
            save.add(cell);
            if (auditEvents != null && cell.getBasis() != null && !"not_read".equals(cell.getBasis())) {
                String newSummary = summarizeCellValue(cell.getBasis(), capJson(m.get("value"), Integer.MAX_VALUE), (String) m.get("detail"));
                auditEvents.add(new com.checkba.service.tabular.TabularAuditHook.ExtractedCellEvent(
                        e.getKey(), hadAnswer, oldSummary, newSummary, cell.getBasis(), fw.row.getFileStamp()));
            }
        }
        cells.saveAll(save);
        return auditEvents == null ? List.of() : auditEvents;
    }

    private static String summarizeCellValue(String basis, String valueJson, String detail) {
        if ("silent".equals(basis)) return "not_stated";
        if (valueJson != null && !valueJson.isBlank()) {
            try {
                com.fasterxml.jackson.databind.JsonNode node = JSON.readTree(valueJson);
                if (node != null && node.isObject()) {
                    if (node.hasNonNull("text") && !node.get("text").asText().isBlank()) return node.get("text").asText();
                    if (node.hasNonNull("date") && !node.get("date").asText().isBlank()) return node.get("date").asText();
                    if (node.has("bool") && !node.get("bool").isNull()) return node.get("bool").asBoolean() ? "yes" : "no";
                    if (node.has("amount") && node.get("amount").isObject()) {
                        String cur = node.get("amount").path("currency").asText("");
                        String val = node.get("amount").path("value").asText("");
                        return cur.isEmpty() ? val : cur + " " + val;
                    }
                }
            } catch (Exception ignored) {
                // fallback below
            }
        }
        return detail == null ? "" : detail;
    }

    private void writeFailure(RunCtx ctx, FileWork fw, String cls, String detail, boolean retryable) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (ExtractionColumn c : fw.cols) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("class", cls);
            failure.put("detail", cap(detail, 200));
            failure.put("retryable", retryable);
            out.put(c.id(), cellMap(new AnswerReconciler.Cell("not_read", false, Map.of("type", c.type()), null, List.of(),
                    null, null, failure)));
        }
        synchronized (ctx) {
            if (ctx.cancelled || !writeCells(ctx, fw, out, ExtractionFile.FAILED, cls, detail)) return;
            ctx.run.setFilesDone(ctx.run.getFilesDone() + 1);
            flush(ctx, false);
        }
    }

    private void failFile(RunCtx ctx, FileWork fw, String cls, String detail) {
        try {
            if (!ctx.cancelled) writeFailure(ctx, fw, cls, detail, true);
        } catch (Exception e) {
            log.warn("extraction run {}: could not record a failed file: {}", ctx.run.getId(), LogSafe.why(e));
        }
    }

    /** 在 synchronized(ctx) 里。案卷或审阅表已删就停下这次运行，返回 false。 */
    private boolean setCellStatus(RunCtx ctx, FileWork fw, String status) {
        ExtractionRun run = ctx.run;
        Set<String> ids = new HashSet<>();
        for (ExtractionColumn c : fw.cols) ids.add(c.id());
        List<ExtractionCell> saved = whileTableExists(run, () -> {
            List<ExtractionCell> save = new ArrayList<>();
            for (ExtractionCell c : cells.findByPluginIdAndProjectIdAndTableRefAndFileIdIn(run.getPluginId(), run.getProjectId(),
                    run.getTableRef(), List.of(fw.row.getFileId()))) {
                if (!ids.contains(c.getColumnId()) || !run.getId().equals(c.getRunId())) continue;
                c.setStatus(status);
                c.setSeq(nextSeq(ctx.key()));
                save.add(c);
            }
            return saveInBatches(cells, save, SAVE_BATCH_SIZE);
        });
        if (saved == null) stop(ctx);
        return saved != null;
    }

    /** 跑完：都读全读到了是 done，有失败或只读了一部分的是 partial；整次被停下（余额等）且一份没完成是 failed。 */
    private void finish(RunCtx ctx) {
        ExtractionRun run = ctx.run;
        if (ctx.cancelled) return;
        int failed = 0, partial = 0;
        String unfinished = ctx.fatal;
        for (FileWork fw : ctx.files.values()) {
            // 答案和失败都没写进库的那一份：也算没读成，可以点继续
            boolean unwritten = ctx.fatal == null && !ExtractionFile.DONE.equals(fw.row.getStatus()) && !ExtractionFile.FAILED.equals(fw.row.getStatus());
            if (unwritten) unfinished = text(ctx, "处理这份文件时出错，可以重试", "Something went wrong with this file; you can retry");
            if (unwritten || ExtractionFile.FAILED.equals(fw.row.getStatus()) || fw.row.getFailureClass() != null) failed++;
            if (!fw.row.isFullyRead() && fw.row.getCharsTotal() > 0) partial++;
        }
        run.setFilesFailed(failed);
        run.setFilesPartial(partial);
        if (ctx.fatal != null) {
            run.setError(cap(ctx.fatal, 500));
            run.setStatus(run.getFilesDone() == 0 ? ExtractionRun.FAILED : ExtractionRun.PARTIAL);
        } else {
            run.setStatus(failed == 0 && partial == 0 ? ExtractionRun.DONE : ExtractionRun.PARTIAL);
        }
        run.setFinishedAt(LocalDateTime.now());
        releaseTexts(ctx);
        String why = unfinished;
        if (why != null) flush(ctx, true, () -> revertUnfinished(run, "model_error", why));
        else flush(ctx, true);
        live.remove(run.getId());
        if (tabularAuditHook != null && !ctx.cancelled) {
            try { tabularAuditHook.onRunCompleted(run); }
            catch (RuntimeException e) { log.warn("Run {} finished but its notification could not be saved", run.getId(), LogSafe.trace(e)); }
        }
    }

    /** 在 synchronized(ctx) 里：归还 fw 计入全宿主留存额度的正文（含文件组成员引用）。 */
    private void releaseText(FileWork fw) {
        if (fw.kept > 0) {
            keptChars.addAndGet(-fw.kept);
            fw.kept = 0;
        }
        fw.text = null;
        fw.groupSpans = null;
    }

    private void releaseTexts(RunCtx ctx) {
        for (FileWork fw : ctx.files.values()) releaseText(fw);
    }

    /** 在 synchronized(ctx) 里：最多每 500 ms 落一次计数（PluginJobService 的做法）。 */
    private void flush(RunCtx ctx, boolean force) {
        flush(ctx, force, () -> { });
    }

    /** force 时各文件的状态和 {@code also} 与运行同一个事务。 */
    private void flush(RunCtx ctx, boolean force, Runnable also) {
        long now = System.currentTimeMillis();
        // 停下之后在途线程的收尾不再落库：停止时已写了最终状态，「继续」可能已经接手了这次运行
        if (!force && ctx.cancelled) return;
        if (!force && now - ctx.lastFlush < FLUSH_MS) return;
        ctx.lastFlush = now;
        ctx.run.setUpdatedAt(LocalDateTime.now());
        try {
            if (whileTableExists(ctx.run, () -> {
                also.run();
                if (force) for (FileWork fw : ctx.files.values()) fw.row = runFiles.save(fw.row);
                return runs.save(ctx.run);
            }) == null) {
                // 案卷或审阅表已删，删除时这一行已经结束并清空：停下，什么都不写回去
                stop(ctx);
                return;
            }
        } catch (RuntimeException e) {
            // 顺带的计数没写成就等下一次；抛出去会让已经答完的那次调用被当成失败重问，多花一次钱
            if (force) throw e;
            log.warn("extraction run {}: progress not saved: {}", ctx.run.getId(), LogSafe.why(e));
        }
    }

    /** 在 synchronized(ctx) 里：只在内存里停下这次运行，不碰数据库。 */
    private void stop(RunCtx ctx) {
        ctx.cancelled = true;
        ctx.queue.clear();
        releaseTexts(ctx);
        live.remove(ctx.run.getId());
    }

    /** 锁住案卷行再写；案卷或这张审阅表已删就不写，返回 null（dev-board#3032、#3020）。删表也先锁案卷行，所以两边不会交错。 */
    private <T> T whileTableExists(ExtractionRun run, java.util.function.Supplier<T> body) {
        java.util.function.Supplier<T> write = () -> docService.exists(run.getTableRef()) ? body.get() : null;
        return presence == null ? write.get() : presence.write(run.getProjectId(), null, write);
    }

    /** 没写成时告诉调用方是案卷没了还是审阅表没了。 */
    private PluginBridgeException gone(ExtractionRun run) {
        requireCase(run.getProjectId());
        docService.require(run.getPluginId(), run.getProjectId(), run.getTableRef());
        return caseGone();
    }

    private static PluginBridgeException caseGone() {
        return PluginBridgeException.notFound(LangText.of("项目不存在", "Project not found"));
    }

    private void requireCase(Long projectId) {
        if (presence != null && !presence.exists(projectId)) throw caseGone();
    }

    /** 锁住案卷行再存；案卷或审阅表已删就不存，返回 false（dev-board#3020：那一行留着核对花费，内容已清空）。 */
    private boolean saveUnlessDeleted(ExtractionRun run) {
        return whileTableExists(run, () -> runs.save(run)) != null;
    }

    // ================================================================== confirm / cancel / resume

    private ExtractionRun requireRun(String pluginId, Long projectId, String runId) {
        ExtractionRun r = runId == null || !runId.matches("[0-9A-Za-z]{1,32}") ? null : runs.findById(runId).orElse(null);
        if (r == null || !r.getPluginId().equals(pluginId) || !r.getProjectId().equals(projectId)) {
            throw PluginBridgeException.notFound(LangText.of("抽取运行不存在", "Extraction run not found"));
        }
        docService.require(pluginId, projectId, r.getTableRef());   // 审阅表删掉后，留下的那一行只用来核对花费
        return r;
    }

    /** 宿主弹过确认之后：付费人本人确认才开跑。 */
    public void confirm(String pluginId, Long projectId, Long userId, String runId) {
        ExtractionRun r = requireRun(pluginId, projectId, runId);
        if (!r.getUserId().equals(userId)) {
            throw PluginBridgeException.denied(LangText.of("只有发起这次抽取的人能确认费用", "Only the person who started this run can confirm its cost"));
        }
        synchronized (startLock) {
            requireCase(projectId);
            RunCtx ctx = live.get(runId);
            if (ctx == null) {
                r = runs.findById(runId).orElse(r);
                if (!ExtractionRun.AWAITING_CONFIRMATION.equals(r.getStatus())) throw invalidState();
                boolean payerChanged = ownChanged(r, costService.rate());
                ctx = rebuild(r, userId);
                if (payerChanged) {
                    // 确认的是另一家收费时的说法：按现在的账户重新预估，再请他确认一次
                    live.put(runId, ctx);
                    beginReading(ctx);
                    return;
                }
            }
            synchronized (ctx) {
                if (!ExtractionRun.AWAITING_CONFIRMATION.equals(ctx.run.getStatus())) throw invalidState();
                ctx.run.setConfirmedAt(LocalDateTime.now());
                live.put(runId, ctx);
                beginRunning(ctx);
            }
        }
    }

    /** 停下：不再发新的调用，已完成的文件保留；没完成的格子有旧答案的保留旧答案，没有的记「未读（已停止）」。 */
    public void cancel(String pluginId, Long projectId, String runId) {
        requireRun(pluginId, projectId, runId);
        // 与确认、继续同在 startLock 里；不在内存里的运行重新读一遍状态（先前读到的可能已经跑完）
        synchronized (startLock) {
            RunCtx ctx = live.remove(runId);
            if (ctx != null) {
                cancelLive(ctx);
                return;
            }
            ExtractionRun r = runs.findById(runId).orElse(null);
            if (r == null || !r.isActive()) {
                refuseCancel(projectId);
                return;
            }
            r.setStatus(ExtractionRun.CANCELLED);
            r.setFinishedAt(LocalDateTime.now());
            whileTableExists(r, () -> {
                markFilesStopped(r, "cancelled");
                revertUnfinished(r, "cancelled", null);
                return runs.save(r);
            });
        }
    }

    /** 已经结束的运行不能再停。案卷刚被删时例外：删除已经结束并清空了这一行，要停的事已经办完，不报错（dev-board#3032）。 */
    private void refuseCancel(Long projectId) {
        if (presence == null || presence.exists(projectId)) throw invalidState();
    }

    private void cancelLive(RunCtx ctx) {
        synchronized (ctx) {
            // 跑完与停止同时发生、跑完先拿到锁：保持跑完的结果
            if (!ctx.run.isActive()) {
                refuseCancel(ctx.run.getProjectId());
                return;
            }
            ctx.cancelled = true;
            releaseTexts(ctx);
            ctx.queue.clear();
            for (FileWork fw : ctx.files.values()) {
                if (!ExtractionFile.DONE.equals(fw.row.getStatus()) && !ExtractionFile.FAILED.equals(fw.row.getStatus())) {
                    fw.row.setStatus(ExtractionFile.CANCELLED);
                    fw.row.setFailureClass("cancelled");
                }
            }
            ctx.run.setStatus(ExtractionRun.CANCELLED);
            ctx.run.setFinishedAt(LocalDateTime.now());
            flush(ctx, true, () -> revertUnfinished(ctx.run, "cancelled", null));
        }
    }

    /** 继续：中断、停下或部分失败（AI 出错）的运行，把没完成的文件重新排队。付费人本人才能继续。 */
    public void resume(String pluginId, Long projectId, Long userId, String runId) {
        ExtractionRun r = requireRun(pluginId, projectId, runId);
        requireCase(projectId);
        if (!r.getUserId().equals(userId)) {
            throw PluginBridgeException.denied(LangText.of("只有发起这次抽取的人能继续（费用记在发起人名下）",
                    "Only the person who started this run can resume it (it is billed to them)"));
        }
        if (!ExtractionRun.INTERRUPTED.equals(r.getStatus()) && !ExtractionRun.CANCELLED.equals(r.getStatus())
                && !ExtractionRun.PARTIAL.equals(r.getStatus()) && !ExtractionRun.FAILED.equals(r.getStatus())) {
            throw invalidState();
        }
        synchronized (startLock) {
            for (ExtractionRun other : runs.findByPluginIdAndProjectIdAndTableRef(pluginId, projectId, r.getTableRef())) {
                if (other.isActive() && !other.getId().equals(runId)) {
                    throw new PluginBridgeException("run_in_progress", LangText.of("这张表有另一个抽取正在进行", "Another run is in progress for this table"));
                }
            }
            if (runs.countByUserIdAndStatusIn(userId, ACTIVE) >= PER_USER_ACTIVE) {
                throw PluginBridgeException.quota(LangText.of("每人同时最多 " + PER_USER_ACTIVE + " 个进行中的抽取",
                        "At most " + PER_USER_ACTIVE + " extraction runs per person at a time"));
            }
            RunCtx ctx = rebuild(r, userId);
            Set<String> lockedKeys = tabularAuditHook == null ? Set.of()
                    : tabularAuditHook.lockedCellKeys(pluginId, projectId, r.getTableRef(), ctx.files.keySet());
            List<FileWork> redo = new ArrayList<>();
            List<ExtractionFile> allLocked = new ArrayList<>();
            for (FileWork fw : ctx.files.values()) {
                ExtractionFile row = fw.row;
                boolean again = !ExtractionFile.DONE.equals(row.getStatus())
                        && !(ExtractionFile.FAILED.equals(row.getStatus()) && !retryable(row.getFailureClass()));
                boolean modelError = ExtractionFile.DONE.equals(row.getStatus()) && "model_error".equals(row.getFailureClass());
                if (again || modelError) {
                    if (!lockedKeys.isEmpty() && fw.cols != null) {
                        List<ExtractionColumn> unlockedCols = new ArrayList<>();
                        for (ExtractionColumn c : fw.cols) {
                            if (!lockedKeys.contains(row.getFileId() + ":" + c.id())) {
                                unlockedCols.add(c);
                            }
                        }
                        if (unlockedCols.size() != fw.cols.size()) {
                            fw.cols = unlockedCols;
                            row.setColumnIds(String.join(",", unlockedCols.stream().map(ExtractionColumn::id).toList()));
                            if (unlockedCols.isEmpty()) {
                                row.setStatus(ExtractionFile.DONE);
                                row.setFailureClass(null);
                                row.setFailureDetail(null);
                                allLocked.add(row);
                                continue;
                            }
                        }
                    }
                    row.setStatus(ExtractionFile.QUEUED);
                    row.setFailureClass(null);
                    row.setFailureDetail(null);
                    if (modelError) ctx.run.setFilesDone(Math.max(0, ctx.run.getFilesDone() - 1));
                    redo.add(fw);
                }
            }
            if (redo.isEmpty()) {
                if (whileTableExists(ctx.run, () -> runFiles.saveAll(allLocked)) == null) throw gone(ctx.run);
                throw invalidState();
            }
            for (FileWork fw : ctx.files.values()) fw.todo = redo.contains(fw);
            ctx.run.setStatus(ExtractionRun.QUEUED);
            ctx.run.setFinishedAt(null);
            ctx.run.setError(null);
            ctx.run.setConfirmedAt(null);
            // 再跑的只是剩下的：把它们的格子重新标 pending
            Map<Long, FileWork> keep = new LinkedHashMap<>(ctx.files);
            ctx.files.clear();
            for (FileWork fw : redo) ctx.files.put(fw.row.getFileId(), fw);
            if (whileTableExists(ctx.run, () -> {
                runFiles.saveAll(allLocked);
                return markPending(ctx);
            }) == null) throw gone(ctx.run);
            ctx.files.clear();
            ctx.files.putAll(keep);
            live.put(runId, ctx);
            beginReading(ctx);
        }
    }

    private static boolean ownChanged(ExtractionRun r, ExtractionCostService.Rate now) {
        return ExtractionCostService.OWN.equals(r.getChannel()) != ExtractionCostService.isOwn(now);
    }

    private RunCtx rebuild(ExtractionRun r, Long userId) {
        List<ExtractionColumn> cols = new ArrayList<>();
        Map<String, String> savedPlaybookHashes = new HashMap<>();
        for (ExtractionRunColumn rc : runColumns.findByRunIdOrderByPositionAsc(r.getId())) {
            try {
                Map<String, Object> spec = JSON.readValue(rc.getSpecJson(), new TypeReference<Map<String, Object>>() {});
                ExtractionColumn c = ExtractionColumn.parse(spec, r.getTableInstructions());
                // 规格是归一后的值：用发起时按插件原值算的 promptHash
                if (spec.get("promptHash") instanceof String h && h.matches("[0-9a-f]{32}")) c = c.withPromptHash(h);
                if (spec.get("playbookContentHash") instanceof String hash) savedPlaybookHashes.put(c.id(), hash);
                cols.add(c);
            } catch (Exception e) {
                throw invalidState();
            }
        }
        RunCtx ctx = new RunCtx(r, cols);
        ctx.rate = costService.rate();
        // 自己的 AI 账户与官方 AI 之间换过：换到官方就不能再说「费用由你的账户收」，还没发出调用的也按现在的说（dev-board#2863）
        if (ownChanged(r, ctx.rate) && (r.getCalls() == 0 || ExtractionCostService.OWN.equals(r.getChannel()))) {
            r.setChannel(ctx.rate.channel());
            r.setCurrency(ctx.rate.currency());
            r.setEstimateCents(null);
            r.setSettledCents(null);
        }
        ctx.model = modelFor(userId);
        ctx.websiteGateway = ChatModelFactory.isWebsiteGateway(ctx.model);
        r.setModelId(chatModelFactory.modelIdOf(ctx.model));
        ctx.playbooksByCol.putAll(loadPlaybooks(r.getProjectId(), userId, cols, r.getLanguage()));
        for (var entry : savedPlaybookHashes.entrySet()) {
            var current = ctx.playbooksByCol.get(entry.getKey());
            if (current == null || !entry.getValue().equals(current.playbookContentHash()))
                throw PluginBridgeException.invalid(IngestionText.get("playbookUnverified"));
        }
        List<ExtractionFile> rows = runFiles.findByRunIdOrderByIdAsc(r.getId());
        LinkedHashSet<Long> neededIds = new LinkedHashSet<>();
        for (ExtractionFile row : rows) {
            neededIds.add(row.getFileId());
            if (row.getGroupFileIds() != null && !row.getGroupFileIds().isBlank()) {
                for (String s : row.getGroupFileIds().split(",")) {
                    String trimmed = s.trim();
                    if (trimmed.matches("\\d{1,18}")) neededIds.add(Long.valueOf(trimmed));
                }
            }
        }
        Map<Long, ProjectFile> byId = new HashMap<>();
        for (ProjectFile f : projectFiles.findAllById(neededIds)) byId.put(f.getId(), f);
        for (ExtractionFile row : rows) {
            ProjectFile pf = byId.get(row.getFileId());
            if (pf == null || Boolean.TRUE.equals(pf.getIsDeleted())) {
                // 文件在中途被删了：这份记为未读
                row.setStatus(ExtractionFile.FAILED);
                row.setFailureClass("no_permission");
                row.setFailureDetail(cap(LangText.of("文件已删除", "the file was deleted"), 200));
                if (whileTableExists(r, () -> runFiles.save(row)) == null) throw gone(r);
                continue;
            }
            List<ProjectFile> members = new ArrayList<>();
            if (row.getGroupFileIds() != null && !row.getGroupFileIds().isBlank()) {
                for (String s : row.getGroupFileIds().split(",")) {
                    String trimmed = s.trim();
                    if (!trimmed.matches("\\d{1,18}")) continue;
                    Long mid = Long.valueOf(trimmed);
                    ProjectFile mf = byId.get(mid);
                    if (mf != null && !Boolean.TRUE.equals(mf.getIsDeleted())) {
                        members.add(mf);
                    } else {
                        // 保留已删除成员占位，防止恢复时悄悄退化为单文件并误判 silent / done
                        ProjectFile deleted = new ProjectFile();
                        deleted.setId(mid);
                        deleted.setName(mf != null && mf.getName() != null ? mf.getName() : ("file-" + mid));
                        deleted.setIsDeleted(true);
                        members.add(deleted);
                    }
                }
            }
            if (members.isEmpty()) members.add(pf);
            if (row.getDependencyValuesJson() != null && !row.getDependencyValuesJson().isBlank()) {
                try {
                    Map<String, Map<String, String>> restored = JSON.readValue(row.getDependencyValuesJson(),
                            new TypeReference<Map<String, Map<String, String>>>() {});
                    if (restored != null && !restored.isEmpty()) ctx.dependencyValues.put(row.getFileId(), restored);
                } catch (Exception ignored) {
                    // 忽略损坏的旧覆盖记录
                }
            }
            ctx.files.put(row.getFileId(), work(ctx, row, pf, members));
        }
        return ctx;
    }

    private static PluginBridgeException invalidState() {
        return new PluginBridgeException("invalid_state", LangText.of("这次抽取当前的状态不能这样操作", "The run is not in a state that allows this"));
    }

    private void markFilesStopped(ExtractionRun r, String cls) {
        List<ExtractionFile> rows = runFiles.findByRunIdOrderByIdAsc(r.getId());
        for (ExtractionFile row : rows) {
            if (!ExtractionFile.DONE.equals(row.getStatus()) && !ExtractionFile.FAILED.equals(row.getStatus())) {
                row.setStatus(ExtractionFile.CANCELLED);
                row.setFailureClass(cls);
            }
        }
        runFiles.saveAll(rows);
    }

    /** 这次运行还没写出结果的格子：有旧答案的恢复成旧答案，没有的记 not_read。 */
    private void revertUnfinished(ExtractionRun run, String cls, String detail) {
        List<ExtractionCell> list = cells.findByPluginIdAndProjectIdAndTableRefAndRunId(run.getPluginId(), run.getProjectId(),
                run.getTableRef(), run.getId());
        String key = run.getPluginId() + "|" + run.getProjectId() + "|" + run.getTableRef();
        List<ExtractionCell> save = new ArrayList<>();
        for (ExtractionCell c : list) {
            if (!ExtractionCell.PENDING.equals(c.getStatus()) && !ExtractionCell.RUNNING.equals(c.getStatus())) continue;
            if (c.getBasis() == null) {
                c.setBasis("not_read");
                c.setVerified(false);
                c.setQuotesJson("[]");
                Map<String, Object> failure = new LinkedHashMap<>();
                failure.put("class", cls);
                failure.put("detail", cap(detail != null ? detail : LangText.of("抽取在读到这里之前停止了", "the run stopped before this cell was read"), 200));
                failure.put("retryable", true);
                c.setFailureJson(capJson(failure, 600));
            }
            c.setStatus(ExtractionCell.DONE);
            c.setSeq(nextSeq(key));
            c.setUpdatedAt(LocalDateTime.now());
            save.add(c);
        }
        saveInBatches(cells, save, SAVE_BATCH_SIZE);
    }

    /** 后端重启：进行中的运行记为 interrupted（不是 failed），不自动继续。等确认的保持原样。 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverInterrupted() {
        try {
            for (ExtractionRun r : runs.findByStatusIn(List.of(ExtractionRun.QUEUED, ExtractionRun.READING, ExtractionRun.RUNNING))) {
                if (live.containsKey(r.getId())) continue;
                r.setStatus(ExtractionRun.INTERRUPTED);
                r.setUpdatedAt(LocalDateTime.now());
                if (whileTableExists(r, () -> {
                    markFilesStopped(r, "cancelled");
                    revertUnfinished(r, "cancelled", LangText.of("应用重启，抽取中断", "the app restarted and the run was interrupted"));
                    return runs.save(r);
                }) == null) {
                    // 案卷或审阅表不在了：没有人再写这一行，重读一遍只改状态。这之前删的案卷留下的行也在这里结束，不占名额
                    ExtractionRun left = runs.findById(r.getId()).orElse(null);
                    if (left == null || !left.isActive()) continue;
                    left.setStatus(ExtractionRun.INTERRUPTED);
                    left.setUpdatedAt(LocalDateTime.now());
                    runs.save(left);
                }
                log.info("extraction run {} marked interrupted after a restart", r.getId());
            }
        } catch (Exception e) {
            log.warn("extraction runs: interrupted-run recovery failed: {}", LogSafe.why(e));
        }
    }

    /** 案卷删除已提交：停下它在内存里的运行。这时没有事务，不碰数据库；云端清理不发这个事件，靠写库前的核对停下。 */
    @EventListener
    public void onProjectDeleted(com.checkba.service.ProjectService.ProjectDeletedEvent event) {
        for (RunCtx ctx : live.values()) {
            if (ctx.run.getProjectId() != event.projectId()) continue;
            ctx.cancelled = true;
            synchronized (ctx) {
                stop(ctx);
            }
        }
    }

    @Override
    public void onTableDeleted(String pluginId, Long projectId, String tableRef) {
        // 先停内存里的，再锁案卷行：后台是先进 ctx 再锁案卷行，反过来会互相等
        for (ExtractionRun r : runs.findByPluginIdAndProjectIdAndTableRef(pluginId, projectId, tableRef)) {
            RunCtx ctx = live.remove(r.getId());
            if (ctx != null) {
                ctx.cancelled = true;
                synchronized (ctx) {
                    ctx.queue.clear();
                    releaseTexts(ctx);
                }
            }
        }
        if (presence != null) presence.lock(projectId);
        List<String> ids = runs.findByPluginIdAndProjectIdAndTableRef(pluginId, projectId, tableRef).stream().map(ExtractionRun::getId).toList();
        cells.deleteTable(pluginId, projectId, tableRef);
        if (!ids.isEmpty()) {
            runFiles.deleteByRunIdIn(ids);
            runColumns.deleteByRunIdIn(ids);
            // 花了多少要留着核对：运行行清掉内容、用量对应不删，口径同删案卷（ProjectDeletionRetention）
            runs.closeWithoutContent(ids, LocalDateTime.now());
        }
        seqs.remove(pluginId + "|" + projectId + "|" + tableRef);
    }

    // ================================================================== reads for the plugin

    public Map<String, Object> status(String pluginId, Long projectId, String runId) {
        return view(requireRun(pluginId, projectId, runId));
    }

    /** extract.status({tableId})：进行中的那个，没有就最近一次；都没有回 run:null。 */
    public Map<String, Object> activeRun(String pluginId, Long projectId, String tableRef) {
        docService.require(pluginId, projectId, tableRef);
        List<ExtractionRun> list = runs.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(pluginId, projectId, tableRef);
        ExtractionRun pick = list.stream().filter(ExtractionRun::isActive).findFirst().orElse(list.isEmpty() ? null : list.get(0));
        if (pick == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("run", null);
            out.put("files", List.of());
            return out;
        }
        return view(pick);
    }

    private Map<String, Object> view(ExtractionRun stored) {
        RunCtx ctx = live.get(stored.getId());
        ExtractionRun r = stored;
        List<ExtractionFile> rows;
        if (ctx != null) {
            synchronized (ctx) {
                r = copy(ctx.run);
                rows = new ArrayList<>();
                for (FileWork fw : ctx.files.values()) rows.add(fw.row);
                rows = rows.stream().map(ExtractionRunService::copy).toList();
            }
        } else {
            rows = runFiles.findByRunIdOrderByIdAsc(r.getId());
        }
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("id", r.getId());
        run.put("tableId", r.getTableRef());
        run.put("status", r.getStatus());
        run.put("phase", phase(r.getStatus()));
        run.put("language", r.getLanguage());
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("filesTotal", r.getFilesTotal());
        counts.put("filesRead", r.getFilesRead());
        counts.put("filesPartial", r.getFilesPartial());
        counts.put("filesFailed", r.getFilesFailed());
        counts.put("filesDone", r.getFilesDone());
        counts.put("cellsTotal", r.getCellsTotal());
        counts.put("cellsDone", r.getCellsDone());
        counts.put("calls", r.getCalls());
        counts.put("tokensIn", r.getTokensIn());
        counts.put("tokensOut", r.getTokensOut());
        counts.put("modelRetries", r.getModelRetries() == null ? 0 : r.getModelRetries());
        counts.put("rateLimitErrors", r.getRateLimitErrors() == null ? 0 : r.getRateLimitErrors());
        run.put("counts", counts);
        ExtractionCostService.Rate rate = new ExtractionCostService.Rate(r.getChannel(), r.getCurrency() == null ? "USD" : r.getCurrency(), 1.0);
        Map<String, Object> estimate = new LinkedHashMap<>();
        estimate.put("calls", r.getEstimateCalls());
        estimate.put("windows", r.getEstimateWindows());
        estimate.put("cents", cents(r.getEstimateCents()));
        estimate.put("currency", rate.currency());
        run.put("estimate", estimate);
        BigDecimal settled = null;
        if (!r.isActive()) {
            settled = r.getSettledCents();
            if (settled == null) {
                try {
                    ExtractionCostService.Rate current = costService.rate();
                    // 运行之后换过通道或钱包币种：现在的折算系数不适用于这次运行标的币种，先显示估算
                    if (java.util.Objects.equals(current.currency(), r.getCurrency()) && java.util.Objects.equals(current.channel(), r.getChannel())) {
                        settled = costService.settledCents(r.getId(), current, r.getFinishedAt());
                    }
                    // 停止后在途的调用还可能晚些记账：结束满 SETTLE_AFTER 才落库；只改这一列，且只在运行仍是读到的那个终态时
                    // （整实体保存会把刚「继续」的运行写回终态）
                    if (settled != null && ctx == null && r.getFinishedAt() != null
                            && r.getFinishedAt().plus(ExtractionCostService.SETTLE_AFTER).isBefore(LocalDateTime.now())) {
                        runs.saveSettledCents(r.getId(), settled, r.getStatus(), r.getFinishedAt());
                    }
                } catch (Exception ignored) {
                    // 对账前拿不到：显示估算
                }
            }
        }
        Map<String, Object> cost = new LinkedHashMap<>();
        cost.put("estimateCents", cents(r.getEstimateCents()));
        cost.put("settledCents", cents(settled));
        cost.put("settled", settled != null);
        cost.put("channel", r.getChannel());
        cost.put("currency", rate.currency());
        // 扫描件的云端识别按页另行计费（发起人的 OCR 设置与通道），不在预估、确认门槛、调用上限和这里的金额里
        cost.put("ocr", OCR_BILLED_SEPARATELY);
        run.put("cost", cost);
        run.put("tableCost", tableCost(r, settled, rate.currency()));
        run.put("needsConfirmation", ExtractionRun.AWAITING_CONFIRMATION.equals(r.getStatus()));
        int remaining = 0;
        List<Map<String, Object>> files = new ArrayList<>();
        for (ExtractionFile f : rows) {
            if (!ExtractionFile.DONE.equals(f.getStatus()) && !ExtractionFile.FAILED.equals(f.getStatus())) remaining++;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("fileId", String.valueOf(f.getFileId()));
            m.put("status", f.getStatus());
            m.put("charsRead", f.getCharsRead());
            m.put("charsTotal", f.getCharsTotal());
            m.put("windows", f.getWindowsDone() + "/" + f.getWindowsTotal());
            m.put("windowsDone", f.getWindowsDone());
            m.put("windowsTotal", f.getWindowsTotal());
            m.put("fullyRead", f.isFullyRead());
            if (f.getPageCount() != null) m.put("pages", f.getPageCount());
            m.put("failureClass", f.getFailureClass());
            if (f.getFailureDetail() != null) m.put("failureDetail", f.getFailureDetail());
            m.put("retryable", f.getFailureClass() != null && retryable(f.getFailureClass()));
            files.add(m);
        }
        run.put("remainingFiles", remaining);
        run.put("createdAt", PluginDocServiceIso.iso(r.getCreatedAt()));
        run.put("confirmedAt", PluginDocServiceIso.iso(r.getConfirmedAt()));
        run.put("finishedAt", PluginDocServiceIso.iso(r.getFinishedAt()));
        run.put("error", r.getError());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run", run);
        out.put("files", files);
        return out;
    }

    /**
     * 这张表所有运行合计花了多少（同一币种；每次运行按已结算金额，没结算的按预估）。只重读了一份扫描件这类
     * 没有调用 AI 的运行花费是 0，界面用这个合计就不会把表的花费显示成 0（film #5 / #11）。
     * 有过调用、结算与预估却都未知的运行不当 0：计入 unknownRuns，cents 为 null（dev-board#2837）。
     * 走用户自己 AI 账户的运行不计入 runs 与合计，个数在 ownRuns。
     */
    private Map<String, Object> tableCost(ExtractionRun current, BigDecimal currentSettled, String currency) {
        BigDecimal sum = BigDecimal.ZERO;
        boolean allSettled = true;
        int counted = 0;
        int excluded = 0;
        int unknown = 0;
        int own = 0;
        ExtractionCostService.Rate now = null;
        for (ExtractionRun r : runs.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(current.getPluginId(),
                current.getProjectId(), current.getTableRef())) {
            boolean isCurrent = r.getId().equals(current.getId());
            if (ExtractionCostService.OWN.equals((isCurrent ? current : r).getChannel())) {
                // 走用户自己的 AI 账户：费用不由我们收，不进合计，也不算「不知道」（dev-board#2863）
                own++;
                continue;
            }
            String cur = r.getCurrency() == null ? "USD" : r.getCurrency();
            if (!cur.equals(currency)) {
                // 别的币种不能相加：不计入合计，但报出来，界面不能把合计说成整张表的花费
                excluded++;
                continue;
            }
            BigDecimal settled = isCurrent ? currentSettled : r.getSettledCents();
            if (!isCurrent && settled == null && !r.isActive()) {
                // 同 view：通道与币种没变才按现在的系数汇总已对账的调用；结束满 SETTLE_AFTER 才落库（只写这一列、只在仍是那个终态时），
                // 落了库以后每次轮询不再重算
                try {
                    if (now == null) now = costService.rate();
                    if (java.util.Objects.equals(now.currency(), r.getCurrency()) && java.util.Objects.equals(now.channel(), r.getChannel())) {
                        settled = costService.settledCents(r.getId(), now, r.getFinishedAt());
                    }
                    if (settled != null && !live.containsKey(r.getId()) && r.getFinishedAt() != null
                            && r.getFinishedAt().plus(ExtractionCostService.SETTLE_AFTER).isBefore(LocalDateTime.now())) {
                        runs.saveSettledCents(r.getId(), settled, r.getStatus(), r.getFinishedAt());
                    }
                } catch (Exception ignored) {
                    // 拿不到：用预估
                }
            }
            BigDecimal est = isCurrent ? current.getEstimateCents() : r.getEstimateCents();
            if (settled != null) sum = sum.add(settled);
            else {
                allSettled = false;
                if (est != null) sum = sum.add(est);
                else if ((isCurrent ? current : r).getCalls() > 0) unknown++;
            }
            counted++;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cents", unknown > 0 ? null : cents(sum));
        m.put("unknownRuns", unknown);
        m.put("ownRuns", own);
        m.put("settled", allSettled);
        m.put("currency", currency);
        m.put("runs", counted);
        m.put("excludedRuns", excluded);
        m.put("ocr", OCR_BILLED_SEPARATELY);
        return m;
    }

    /** run.cost.ocr / run.tableCost.ocr：云端识别另行计费，不含在金额里。 */
    static final String OCR_BILLED_SEPARATELY = "billed_separately";

    private static Object cents(BigDecimal v) {
        return v == null ? null : v.setScale(2, java.math.RoundingMode.HALF_UP).doubleValue();
    }

    static String phase(String status) {
        return switch (status) {
            case ExtractionRun.QUEUED, ExtractionRun.READING -> "reading";
            case ExtractionRun.AWAITING_CONFIRMATION -> "confirming";
            case ExtractionRun.RUNNING -> "extracting";
            default -> "finished";
        };
    }

    private static ExtractionRun copy(ExtractionRun r) {
        ExtractionRun c = new ExtractionRun();
        org.springframework.beans.BeanUtils.copyProperties(r, c);
        return c;
    }

    private static ExtractionFile copy(ExtractionFile r) {
        ExtractionFile c = new ExtractionFile();
        org.springframework.beans.BeanUtils.copyProperties(r, c);
        return c;
    }

    /** extract.results：按 seq 增量拉格子；全量拉（sinceSeq=0）时顺带按文件指纹标出 stale_file。 */
    public Map<String, Object> results(String pluginId, Long projectId, String tableRef, Long sinceSeq, Integer limit) {
        docService.require(pluginId, projectId, tableRef);
        int lim = limit == null ? MAX_RESULTS_LIMIT : limit;
        if (lim < 1 || lim > MAX_RESULTS_LIMIT) {
            throw PluginBridgeException.invalid(LangText.of("limit 应为 1–" + MAX_RESULTS_LIMIT, "limit must be 1-" + MAX_RESULTS_LIMIT));
        }
        long since = sinceSeq == null ? 0 : Math.max(0, sinceSeq);
        // 先取 maxSeq 再取这一页、只要 seq ≤ maxSeq 的：两次查询之间落库的格子留给下一次（sinceSeq=maxSeq）轮询，不会被跳过
        long maxSeq = cells.maxSeq(pluginId, projectId, tableRef);
        List<ExtractionCell> page = new ArrayList<>(cells.since(pluginId, projectId, tableRef, since, PageRequest.of(0, lim + 1)));
        page.removeIf(c -> c.getSeq() > maxSeq);
        boolean more = page.size() > lim;
        if (more) page = page.subList(0, lim);
        // 每一页都按文件戳标 stale_file（分页拉全量时第二页起也要有）；文件组按相同成员集合计算组指纹
        Map<String, List<Long>> groupMembersByRunFile = new HashMap<>();
        Set<String> runIdsForGroups = new HashSet<>();
        Set<Long> fileIds = new HashSet<>();
        for (ExtractionCell c : page) {
            if (c.getFileStamp() == null) continue;
            fileIds.add(c.getFileId());
            if (c.getRunId() != null) runIdsForGroups.add(c.getRunId());
        }
        if (!runIdsForGroups.isEmpty()) {
            for (ExtractionFile ef : runFiles.findByRunIdIn(runIdsForGroups)) {
                if (ef.getGroupFileIds() == null || ef.getGroupFileIds().isBlank()) continue;
                List<Long> members = new ArrayList<>();
                for (String s : ef.getGroupFileIds().split(",")) {
                    String trimmed = s.trim();
                    if (trimmed.matches("\\d{1,18}")) {
                        Long mid = Long.valueOf(trimmed);
                        members.add(mid);
                        fileIds.add(mid);
                    }
                }
                if (members.size() > 1) groupMembersByRunFile.put(ef.getRunId() + "|" + ef.getFileId(), members);
            }
        }
        Map<Long, String> stamps = new HashMap<>();
        for (ProjectFile f : projectFiles.findAllById(fileIds)) {
            String s = reader.stamp(f);
            if (s != null) stamps.put(f.getId(), s);
        }
        Map<Long, String> playbookHashes = PlaybookVersions.load(page, projectFiles, reader);
        List<Map<String, Object>> out = new ArrayList<>();
        for (ExtractionCell c : page) {
            String curStamp;
            List<Long> members = c.getRunId() == null ? null : groupMembersByRunFile.get(c.getRunId() + "|" + c.getFileId());
            if (members != null && members.size() > 1) {
                StringBuilder sb = new StringBuilder();
                for (Long mid : members) {
                    if (sb.length() > 0) sb.append(',');
                    String ms = stamps.get(mid);
                    sb.append(mid).append('@').append(ms == null ? "" : ms);
                }
                curStamp = compactStamp(sb.toString());
            } else {
                curStamp = stamps.get(c.getFileId());
            }
            Map<String, Object> view = cellView(c, curStamp);
            if (ExtractionCell.DONE.equals(c.getStatus()) && PlaybookVersions.stale(c, playbookHashes)) {
                view.put("status", "stale_playbook");
            }
            out.add(view);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("cells", out);
        res.put("maxSeq", maxSeq);
        if (more) res.put("next", page.get(page.size() - 1).getSeq());
        return res;
    }

    private Map<String, Object> cellView(ExtractionCell c, String currentStamp) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fileId", String.valueOf(c.getFileId()));
        m.put("columnId", c.getColumnId());
        m.put("seq", c.getSeq());
        String status = c.getStatus();
        if (ExtractionCell.DONE.equals(status) && currentStamp != null && c.getFileStamp() != null && !currentStamp.equals(c.getFileStamp())) {
            status = "stale_file";
        }
        m.put("status", status);
        m.put("basis", c.getBasis());
        m.put("verified", c.isVerified());
        m.put("value", parse(c.getValueJson()));
        if (c.getDetail() != null) m.put("detail", c.getDetail());
        Object quotes = parse(c.getQuotesJson());
        m.put("quotes", quotes == null ? List.of() : quotes);
        if (c.getLookedJson() != null) m.put("looked", parse(c.getLookedJson()));
        if (c.getConflictJson() != null) m.put("conflict", parse(c.getConflictJson()));
        if (c.getFailureJson() != null) m.put("failure", parse(c.getFailureJson()));
        m.put("promptHash", c.getPromptHash());
        if (c.getPlaybookContentHash() != null) {
            m.put("playbookContentHash", c.getPlaybookContentHash());
            m.put("promptFingerprint", PlaybookChunkService.hash(c.getPromptHash() + ":" + c.getPlaybookContentHash()));
        }
        m.put("runId", c.getRunId());
        m.put("updatedAt", PluginDocServiceIso.iso(c.getUpdatedAt()));
        return m;
    }

    /**
     * extract.passage：引文前后的原文（各 ≤400 字），取自运行核验时用的同一份正文。
     */
    public Map<String, Object> passage(String pluginId, Long projectId, Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        docService.require(pluginId, projectId, b.get("tableId") instanceof String s ? s : null);
        Long fileId = fileId(b.get("fileId"));
        String quote = b.get("quote") instanceof String s ? s : null;
        if (quote == null || quote.isBlank() || quote.length() > 500) {
            throw PluginBridgeException.invalid(LangText.of("quote 应为 1–500 字", "quote must be 1-500 characters"));
        }
        int occurrence = intParam(b.get("occurrence"), 1, 1, 10_000, "occurrence");
        int before = intParam(b.get("before"), 200, 0, 400, "before");
        int after = intParam(b.get("after"), 200, 0, 400, "after");
        ProjectFile pf = projectFiles.findById(fileId).orElse(null);
        if (pf == null || !projectId.equals(pf.getProjectId()) || Boolean.TRUE.equals(pf.getIsDeleted()) || Boolean.TRUE.equals(pf.getIsFolder())) {
            throw PluginBridgeException.notFound(LangText.of("文件不存在", "File not found"));
        }
        String stamp = reader.stamp(pf);
        if (!ProjectFileAccessService.canAiRead(pf)) throw PluginBridgeException.notFound(ProjectFileAccessService.aiBlockedNotice());
        DocumentReadService.RunText t = textCache.get(fileId, stamp);
        if (t == null) {
            t = reader.readForRun(pf, maxFileChars);
            if (!t.failed()) textCache.put(fileId, stamp, t);
        }
        if (t.failed()) throw PluginBridgeException.notFound(LangText.of("读不出这份文件的正文", "This file has no readable text"));
        String[] p = new QuoteVerifier(t.text(), t).passage(quote, occurrence, before, after);
        if (p == null) throw PluginBridgeException.notFound(LangText.of("原文里没有找到这段引文", "The quote was not found in the document"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("before", p[0]);
        out.put("match", p[1]);
        out.put("after", p[2]);
        if (p[3] != null) out.put("page", Integer.valueOf(p[3]));
        return out;
    }

    private static int intParam(Object raw, int dflt, int min, int max, String name) {
        if (raw == null) return dflt;
        if (!(raw instanceof Number n) || n.doubleValue() != n.intValue() || n.intValue() < min || n.intValue() > max) {
            throw PluginBridgeException.invalid(name + LangText.of(" 应为 " + min + "–" + max + " 的整数", " must be an integer " + min + "-" + max));
        }
        return n.intValue();
    }

    // ================================================================== DRL column generation

    /**
     * extract.parseDrl（dev-board#2556）：从项目文件或上传的尽调清单（.docx/.xlsx/.pdf/.txt/.md）
     * 用 AI 抽取建议审阅列（title, prompt, type, guidance），不修改表，交律师勾选调整后加入。
     */
    public Map<String, Object> parseDrl(String pluginId, Long projectId, Long userId, Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String rawLang = b.get("language") instanceof String s && !s.isBlank() ? AppLocale.normalize(s) : "zh-CN";
        final String language = AppLocale.isSupported(rawLang) ? rawLang : "zh-CN";
        int maxCols = intParam(b.get("maxColumns"), 30, 1, ExtractionColumn.MAX_COLUMNS, "maxColumns");

        String sourceName;
        String drlText;
        boolean truncated = false;
        if (b.get("fileId") != null && !"".equals(b.get("fileId"))) {
            Long fid = fileId(b.get("fileId"));
            Map<Long, ProjectFile> scoped = projectFilesInScope(projectId, userId, List.of(fid));
            ProjectFile pf = scoped.get(fid);
            sourceName = pf.getName();
            DocumentReadService.RunText t = PlatformAiUserScope.call(userId, () -> reader.readForRun(pf, MAX_DRL_CHARS, language));
            if (t.failed()) {
                throw PluginBridgeException.invalid(LangText.of("无法读取尽调清单文件：", "Could not read DRL file: ")
                        + cap(t.reason(), 160));
            }
            drlText = t.text();
            truncated = !t.fullyRead();
        } else if (b.get("contentBase64") instanceof String b64 && !b64.isBlank()) {
            sourceName = b.get("fileName") instanceof String fn && !fn.isBlank() ? cap(fn.trim(), 200) : "drl.txt";
            byte[] decoded;
            try {
                decoded = java.util.Base64.getDecoder().decode(b64.trim());
            } catch (IllegalArgumentException e) {
                throw PluginBridgeException.invalid(LangText.of("上传文件内容格式无效", "Invalid uploaded file encoding"));
            }
            if (decoded.length == 0 || decoded.length > MAX_DRL_UPLOAD_BYTES) {
                throw PluginBridgeException.quota(LangText.of("尽调清单文件大小须在 1 字节至 10 MB 之间",
                        "DRL file size must be between 1 byte and 10 MB"));
            }
            DocumentReadService.RunText t = reader.readUploadedBytes(sourceName, decoded, MAX_DRL_CHARS);
            if (t.failed()) {
                throw PluginBridgeException.invalid(LangText.of("无法解析上传的尽调清单：", "Could not parse uploaded DRL: ")
                        + cap(t.reason(), 160));
            }
            drlText = t.text();
            truncated = !t.fullyRead();
        } else if (b.get("text") instanceof String rawText && !rawText.isBlank()) {
            sourceName = b.get("fileName") instanceof String fn && !fn.isBlank() ? cap(fn.trim(), 200) : "drl.txt";
            truncated = rawText.length() > MAX_DRL_CHARS;
            drlText = truncated ? rawText.substring(0, MAX_DRL_CHARS) : rawText;
        } else {
            throw PluginBridgeException.invalid(LangText.of("请提供尽调清单文件或正文", "Provide a DRL fileId, uploaded file, or text"));
        }

        Map<String, Object> ai = aiStatus(userId);
        if (!Boolean.TRUE.equals(ai.get("ready"))) {
            throw new PluginBridgeException("ai_unavailable", "sign_in".equals(ai.get("reason"))
                    ? LangText.branded("请先登录 [[brand]] 账户", "Sign in to your [[brand]] account first")
                    : "no_balance".equals(ai.get("reason"))
                    ? LangText.of("账户余额不足", "Your account balance is used up")
                    : LangText.of("AI 暂不可用", "AI is not available right now"));
        }
        long wait = hostFactory.tryAcquireExtractionCall(pluginId, userId);
        if (wait > 0) {
            throw PluginBridgeException.quota(LangText.of("AI 调用过于频繁，请稍候再试", "Too many AI calls; try again shortly"));
        }
        ChatLanguageModel model = modelFor(userId);
        String tag = Long.toHexString(ThreadLocalRandom.current().nextLong() | Long.MIN_VALUE);
        List<ChatMessage> msgs = List.of(
                SystemMessage.from(ExtractionPrompts.drlSystem(language, maxCols)),
                UserMessage.from(ExtractionPrompts.drlUser(sourceName, drlText, tag)));
        Response<AiMessage> r;
        try {
            r = PlatformAiUserScope.call(userId, () -> model.generate(msgs));
        } catch (Exception e) {
            log.warn("parseDrl model call failed: {}", LogSafe.why(e));
            throw new PluginBridgeException("ai_unavailable", LangText.of("AI 解析尽调清单失败，请重试", "AI failed to parse the DRL; please try again"));
        }
        try {
            if (r != null && r.tokenUsage() != null) {
                tokenUsageService.recordUsageReturningId(projectId, userId, chatModelFactory.modelIdOf(model), r.tokenUsage(), null);
            }
        } catch (Exception e) {
            log.warn("parseDrl usage record failed: {}", LogSafe.why(e));
        }
        String raw = r == null || r.content() == null ? null : r.content().text();
        List<Map<String, Object>> suggested = parseDrlColumns(raw, maxCols);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", suggested);
        out.put("sourceName", sourceName);
        out.put("truncated", truncated);
        return out;
    }

    private static final Set<String> DRL_TYPES = Set.of("text", "yesno", "date", "amount", "quote");

    static List<Map<String, Object>> parseDrlColumns(String raw, int maxCols) {
        com.fasterxml.jackson.databind.JsonNode root = AnswerReconciler.parseObject(raw);
        if (root == null || !root.path("columns").isArray()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seenTitles = new HashSet<>();
        for (com.fasterxml.jackson.databind.JsonNode node : root.path("columns")) {
            if (out.size() >= maxCols) break;
            if (!node.isObject()) continue;
            String title = cap(node.path("title").asText("").replaceAll("[\\p{Cntrl}]+", " ").trim(), ExtractionColumn.MAX_TITLE);
            String prompt = cap(node.path("prompt").asText("").replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ").trim(), ExtractionColumn.MAX_PROMPT);
            if (title.isEmpty() && prompt.isEmpty()) continue;
            if (title.isEmpty()) title = cap(prompt, 40);
            if (prompt.isEmpty()) prompt = title;
            String normTitle = title.toLowerCase(java.util.Locale.ROOT);
            if (!seenTitles.add(normTitle)) continue;
            String type = node.path("type").asText("text").trim().toLowerCase(java.util.Locale.ROOT);
            if (!DRL_TYPES.contains(type)) type = "text";
            String guidance = cap(node.path("guidance").asText("").replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", " ").trim(), ExtractionColumn.MAX_GUIDANCE);
            Map<String, Object> col = new LinkedHashMap<>();
            col.put("title", title);
            col.put("prompt", prompt);
            col.put("type", type);
            if (!guidance.isEmpty()) col.put("guidance", guidance);
            out.add(col);
        }
        return out;
    }

    // ================================================================== ai.status

    /** ai.status：{ready, reason?: sign_in | no_balance | unavailable, channel: platform | byok | own}。不花钱，不弹窗。 */
    public Map<String, Object> aiStatus(Long userId) {
        Map<String, Object> out = new LinkedHashMap<>();
        AiModelProperties.Provider provider;
        try {
            provider = chatModelFactory.resolveProvider();
        } catch (Exception e) {
            out.put("ready", false);
            out.put("reason", "unavailable");
            out.put("channel", "byok");
            return out;
        }
        if (provider == AiModelProperties.Provider.AWD_CLOUD) {
            out.put("channel", "platform");
            if (platformAiChannel != null && !platformAiChannel.availableFor(userId)) {
                out.put("ready", false);
                out.put("reason", "sign_in");
                return out;
            }
            if (balanceUsedUp()) {
                out.put("ready", false);
                out.put("reason", "no_balance");
                // The panel then names the operator instead of asking for a top-up
                if (!com.checkba.service.account.TopUp.offered()) out.put("topUp", false);
                return out;
            }
            out.put("ready", true);
            return out;
        }
        out.put("channel", provider == AiModelProperties.Provider.OWN_ACCOUNT ? ExtractionCostService.OWN : "byok");
        out.put("ready", true);
        return out;
    }

    /** 本机连的账户余额确定为 0（取不到、或有别的计费通道时不下这个结论）。 */
    private boolean balanceUsedUp() {
        try {
            if (accountService == null || !accountService.isConnected()) return false;
            Map<String, Object> snap = accountService.balanceSnapshot();
            if (snap == null || snap.containsKey("bqtQingtian") || snap.containsKey("circleFirm") || snap.get("subscription") != null) return false;
            return snap.get("balanceCents") instanceof Number n && n.doubleValue() <= 0;
        } catch (Exception e) {
            return false;
        }
    }

    // ================================================================== helpers

    private String text(RunCtx ctx, String zh, String en) {
        String lang = ctx.run.getLanguage();
        return lang != null && lang.startsWith("zh") ? zh : en;
    }

    static String cap(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String capJson(Object o, int max) {
        String s = AnswerReconciler.write(o);
        if (s.length() <= max) return s;
        log.warn("extraction cell field over {} chars; stored truncated marker", max);
        return o instanceof Collection<?> ? "[]" : "{}";
    }

    private static Object parse(String json) {
        if (json == null) return null;
        try {
            return JSON.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** 最近读过的正文（passage 与重跑时免得重读），按字符总量淘汰。 */
    static final class TextCache {
        private final long maxChars;
        private final LinkedHashMap<String, DocumentReadService.RunText> map = new LinkedHashMap<>(16, 0.75f, true);
        private long chars;

        TextCache(long maxChars) {
            this.maxChars = maxChars;
        }

        synchronized DocumentReadService.RunText get(Long fileId, String stamp) {
            return stamp == null ? null : map.get(fileId + "@" + stamp);
        }

        synchronized void put(Long fileId, String stamp, DocumentReadService.RunText t) {
            if (stamp == null || t == null || t.failed()) return;
            String k = fileId + "@" + stamp;
            DocumentReadService.RunText old = map.put(k, t);
            if (old != null) chars -= old.text().length();
            chars += t.text().length();
            var it = map.entrySet().iterator();
            while (chars > maxChars && it.hasNext()) {
                var e = it.next();
                if (e.getKey().equals(k)) continue;
                chars -= e.getValue().text().length();
                it.remove();
            }
        }
    }

    /** 时间格式与文档库一致（ISO 瞬时）。 */
    static final class PluginDocServiceIso {
        static String iso(LocalDateTime t) {
            return t == null ? null : t.atZone(java.time.ZoneId.systemDefault()).toInstant().toString();
        }
    }

}
