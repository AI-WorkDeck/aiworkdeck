// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.service.ai.EditorBridgeService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

/**
 * 编辑器操作结果接收控制器
 * 
 * 接收前端执行编辑器操作后的结果回调（双轨迁移：新路由 /editor-result，
 * 旧路由 /wps-result 保留别名供旧前端使用，一个发布周期后摘除）
 */
@RestController
@RequestMapping("/api/ai/agent")
@RequiredArgsConstructor
@Slf4j
public class EditorResultController {

    private final EditorBridgeService editorBridgeService;
    private final com.checkba.service.ai.DocumentCheckpointService checkpointService;
    private final com.checkba.service.ProjectAiMessageService messageService;

    @GetMapping("/checkpoint-restore-state")
    public org.springframework.http.ResponseEntity<?> checkpointRestoreState(
            @RequestParam String conversationId, @RequestParam Long fileId, @RequestParam String restoreId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sessionId);
        if (!messageService.canUseConversation(conversationId, userId)) {
            return org.springframework.http.ResponseEntity.status(403).build();
        }
        try {
            return org.springframework.http.ResponseEntity.ok(java.util.Map.of(
                    "mayWrite", checkpointService.restoreMayWrite(conversationId, fileId, restoreId)));
        } catch (IllegalArgumentException e) {
            return org.springframework.http.ResponseEntity.badRequest().build();
        }
    }

    /** 页面执行一条编辑器命令之前来认领；mayRun=false 就不执行（见 EditorBridgeService.claimEditorAction）。 */
    @PostMapping("/editor-claim")
    public org.springframework.http.ResponseEntity<?> claimEditorCommand(@RequestBody EditorClaim claim,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sessionId);
        if (!messageService.canUseConversation(claim.conversationId(), userId)) {
            return org.springframework.http.ResponseEntity.status(403).build();
        }
        return org.springframework.http.ResponseEntity.ok(java.util.Map.of(
                "mayRun", claim.claimToken() == null || claim.claimToken().isBlank()
                        ? editorBridgeService.claimEditorAction(claim.requestId(), claim.conversationId())
                        : editorBridgeService.claimEditorAction(claim.requestId(), claim.conversationId(), claim.claimToken())));
    }

    /** claimToken：页面为这一次认领生成的凭证，重试时不变；之后回报结果时带上它。 */
    public record EditorClaim(String requestId, String conversationId, String claimToken) {
        public EditorClaim(String requestId, String conversationId) { this(requestId, conversationId, null); }
    }

    /**
     * 接收编辑器操作结果
     * 
     * 前端执行完编辑器操作后，调用此接口返回结果
     */
    @PostMapping({"/editor-result", "/wps-result"})
    public EditorResultResponse receiveEditorResult(@RequestBody EditorResultPayload payload,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        // 归属校验：结果会以工具输出的身份进入模型上下文并驱动后续改文档动作，
        // 此前既不认人也不认会话，拿到 requestId 就能往别人的 Agent 循环里塞伪造内容
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sessionId);
        // 用「可用」而非「归属」：工具结果可能早于首条消息落库，严格归属会误杀；
        // 拦住「回传到别人的会话」这一点两者一致
        if (!messageService.canUseConversation(payload.getConversationId(), userId)) {
            log.warn("Rejected editor result: requestId={}, conversationId={}", payload.getRequestId(), payload.getConversationId());
            return new EditorResultResponse(false, com.checkba.service.LangText.of("无权回传该会话的结果", "You do not have permission to submit results for this conversation"));
        }

        log.info("Received editor result: requestId={}, success={}", payload.getRequestId(), payload.isSuccess());
        
        try {
            boolean accepted = editorBridgeService.completeEditorAction(
                    payload.getRequestId(),
                    payload.getConversationId(),
                    payload.isSuccess(),
                    payload.getData(),
                    payload.getError(),
                    payload.getClaimToken()
            );
            if (!accepted) {
                return new EditorResultResponse(false, com.checkba.service.LangText.of("无效的 requestId 或不属于该会话", "Invalid requestId or does not belong to this conversation"));
            }
            return new EditorResultResponse(true, "Result received");
            
        } catch (Exception e) {
            log.error("Failed to process editor result", e);
            return new EditorResultResponse(false, e.getMessage());
        }
    }

    /**
     * 编辑器结果请求体
     */
    @Data
    public static class EditorResultPayload {
        /**
         * 请求 ID（与 SSE 发送的 requestId 对应）
         */
        private String requestId;
        
        /**
         * 会话 ID
         */
        private String conversationId;

        /**
         * 认领时用的凭证；没有认领过的不带
         */
        private String claimToken;
        
        /**
         * 是否成功
         */
        private boolean success;
        
        /**
         * 结果数据（成功时）
         */
        private Object data;
        
        /**
         * 错误信息（失败时）
         */
        private String error;
    }

    /**
     * 编辑器结果响应
     */
    @Data
    public static class EditorResultResponse {
        private final boolean received;
        private final String message;
    }
}

