// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.util.LogSafe;
import com.checkba.controller.AuthController;
import com.checkba.plugin.api.HostQuotaException;
import com.checkba.service.LangText;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.service.plugin.PluginProjectGate;
import com.checkba.service.tabular.TabularAskService;
import com.checkba.service.tabular.TabularBatchEditService;
import com.checkba.service.tabular.TabularDdReportService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 表格审阅 AI 追问、自然语言批量操表与一键 Word 尽调报告 REST（dev-board#2557）。
 * 只有宿主 PluginPane 经 {@code tabular.*} 桥调用，pluginId 与 projectId 由宿主注入路径，
 * 全部走统一的会话认证 → 插件权限声明校验 → 项目读写权限校验 → 配额检查。
 */
@RestController
@Slf4j
public class TabularReviewController {

    private static final String BASE = "/api/plugins/{pluginId}/projects/{projectId}/tabular/{tableId}";

    private final TabularAskService askService;
    private final TabularBatchEditService batchService;
    private final TabularDdReportService reportService;
    private final PluginProjectGate gate;
    private final PluginHostFactory hostFactory;

    public TabularReviewController(TabularAskService askService,
                                   TabularBatchEditService batchService,
                                   TabularDdReportService reportService,
                                   PluginProjectGate gate,
                                   PluginHostFactory hostFactory) {
        this.askService = askService;
        this.batchService = batchService;
        this.reportService = reportService;
        this.gate = gate;
        this.hostFactory = hostFactory;
    }

    @PostMapping(BASE + "/ask")
    public ResponseEntity<Map<String, Object>> ask(@PathVariable String pluginId,
                                                   @PathVariable Long projectId,
                                                   @PathVariable String tableId,
                                                   @RequestBody(required = false) Map<String, Object> body,
                                                   @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, false, true, new String[]{"file_read", "ai"}, userId -> {
            String question = str(b.get("question"));
            String language = str(b.get("language"));
            List<Long> fileIds = longList(b.get("fileIds"));
            return askService.ask(pluginId, projectId, userId, tableId, question, fileIds, language).toMap();
        });
    }

    @PostMapping(BASE + "/batch/preview")
    public ResponseEntity<Map<String, Object>> batchPreview(@PathVariable String pluginId,
                                                            @PathVariable Long projectId,
                                                            @PathVariable String tableId,
                                                            @RequestBody(required = false) Map<String, Object> body,
                                                            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, false, true, new String[]{"file_read", "ai"}, userId -> {
            String instruction = str(b.get("instruction"));
            String operation = str(b.get("operation"));
            String targetColId = str(b.get("colId"));
            boolean overrideLocked = Boolean.TRUE.equals(b.get("overrideLocked"));
            String language = str(b.get("language"));
            int startOffset = Math.max(0, intVal(b.get("startOffset"), 0));
            int maxRowsToInspect = Math.max(0, intVal(b.get("maxRowsToInspect"), 0));
            return batchService.previewNaturalLanguage(
                    pluginId, projectId, userId, tableId, instruction, operation, targetColId, overrideLocked, language,
                    startOffset, maxRowsToInspect).toMap();
        });
    }

    @PostMapping(BASE + "/batch/apply")
    public ResponseEntity<Map<String, Object>> batchApply(@PathVariable String pluginId,
                                                          @PathVariable Long projectId,
                                                          @PathVariable String tableId,
                                                          @RequestBody(required = false) Map<String, Object> body,
                                                          @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, true, false, new String[]{"file_write", "ai"}, userId -> {
            String previewId = str(b.get("previewId"));
            if (previewId.isEmpty()) {
                throw PluginBridgeException.invalid(LangText.of("缺少 previewId", "previewId is required"));
            }
            boolean overrideLocked = Boolean.TRUE.equals(b.get("overrideLocked"));
            return batchService.apply(pluginId, projectId, userId, tableId, previewId, overrideLocked).toMap();
        });
    }

    @PostMapping(BASE + "/batch/undo")
    public ResponseEntity<Map<String, Object>> batchUndo(@PathVariable String pluginId,
                                                         @PathVariable Long projectId,
                                                         @PathVariable String tableId,
                                                         @RequestBody(required = false) Map<String, Object> body,
                                                         @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, true, false, new String[]{"file_write"}, userId -> {
            String batchId = str(b.get("batchId"));
            if (batchId.isEmpty()) {
                throw PluginBridgeException.invalid(LangText.of("缺少 batchId", "batchId is required"));
            }
            return batchService.undo(pluginId, projectId, userId, tableId, batchId).toMap();
        });
    }

    @PostMapping(BASE + "/dd-report")
    public ResponseEntity<Map<String, Object>> ddReport(@PathVariable String pluginId,
                                                        @PathVariable Long projectId,
                                                        @PathVariable String tableId,
                                                        @RequestBody(required = false) Map<String, Object> body,
                                                        @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        boolean includeAiSummary = b.get("includeAiSummary") == null || Boolean.TRUE.equals(b.get("includeAiSummary"));
        String[] perms = includeAiSummary
                ? new String[]{"file_read", "file_write", "ai"}
                : new String[]{"file_read", "file_write"};
        return handle(sessionId, pluginId, projectId, true, includeAiSummary, perms, userId -> {
            String scope = str(b.get("scope"));
            String language = str(b.get("language"));
            String folderPath = str(b.get("folderPath"));
            String fileName = str(b.get("fileName"));
            List<Long> fileIds = longList(b.get("fileIds"));
            String clientPosture = str(b.get("clientPosture"));
            String transactionContext = str(b.get("transactionContext"));
            String materiality = str(b.get("materiality"));
            String cutoffDate = str(b.get("cutoffDate"));
            TabularDdReportService.ReportOptions opts = new TabularDdReportService.ReportOptions(
                    scope, language, fileIds, folderPath, fileName, includeAiSummary,
                    clientPosture, transactionContext, materiality, cutoffDate);
            return reportService.generateAndSave(pluginId, projectId, userId, tableId, opts).toMap();
        });
    }

    private interface Action {
        Map<String, Object> run(Long userId);
    }

    private ResponseEntity<Map<String, Object>> handle(String sessionId, String pluginId, Long projectId,
                                                       boolean write, boolean usesAi, String[] permissions, Action action) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return PluginDocController.unauthorized();
        try {
            gate.require(pluginId, projectId, userId, write, permissions);
            hostFactory.acquireDocQuota(pluginId, userId);
            if (usesAi) {
                hostFactory.acquireAiQuota(pluginId);
            }
            return PluginDocController.ok(action.run(userId));
        } catch (HostQuotaException e) {
            return PluginDocController.error("quota_exceeded", e.getMessage());
        } catch (PluginBridgeException e) {
            return PluginDocController.error(e.code(), e.getMessage());
        } catch (com.checkba.service.account.AccountException e) {
            // 缺同意、余额不足、未连接：重试没有用，原话告诉用户
            return PluginDocController.error("ai_unavailable", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("TabularReviewController error: plugin={} project={} usesAi={} err={}",
                    pluginId, projectId, usesAi, LogSafe.why(e));
            String code = usesAi ? "ai_unavailable" : "invoke_failed";
            String msg = usesAi
                    ? LangText.of("AI 调用失败，请稍后重试", "AI invocation failed, please retry shortly")
                    : LangText.of("审阅表操作失败，请稍后重试", "Tabular operation failed, please retry shortly");
            return PluginDocController.error(code, msg);
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static int intVal(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        if (o == null) return fallback;
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static List<Long> longList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        List<Long> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Number n) {
                out.add(n.longValue());
            } else if (o != null) {
                try {
                    out.add(Long.parseLong(String.valueOf(o).trim()));
                } catch (NumberFormatException ignored) {
                    // skip non-numeric id
                }
            }
        }
        return out;
    }
}
