// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ai.DocumentCheckpointService;
import com.checkba.service.ai.EditorBridgeService;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CheckpointRestoreStateControllerTest {
    @Test
    void writeStateRequiresConversationAccessAndRejectsIdentityMismatch() {
        var checkpoints = mock(DocumentCheckpointService.class);
        var messages = mock(ProjectAiMessageService.class);
        var controller = new EditorResultController(mock(EditorBridgeService.class), checkpoints, messages);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(7L);
            assertEquals(403, controller.checkpointRestoreState("conv", 1L, "restore", "session").getStatusCode().value());
            verifyNoInteractions(checkpoints);
            when(messages.canUseConversation("conv", 7L)).thenReturn(true);
            when(checkpoints.restoreMayWrite("conv", 1L, "restore")).thenReturn(true);
            assertEquals(Map.of("mayWrite", true), controller.checkpointRestoreState("conv", 1L, "restore", "session").getBody());
            when(checkpoints.restoreMayWrite("conv", 1L, "restore")).thenReturn(false);
            assertEquals(Map.of("mayWrite", false), controller.checkpointRestoreState("conv", 1L, "restore", "session").getBody());
            when(checkpoints.restoreMayWrite("conv", 2L, "restore")).thenThrow(new IllegalArgumentException("mismatch"));
            assertEquals(400, controller.checkpointRestoreState("conv", 2L, "restore", "session").getStatusCode().value());
        }
    }

    @Test
    void claimingAnEditorCommandRequiresConversationAccess() {
        var bridge = mock(EditorBridgeService.class);
        var messages = mock(ProjectAiMessageService.class);
        var controller = new EditorResultController(bridge, mock(DocumentCheckpointService.class), messages);
        var claim = new EditorResultController.EditorClaim("request", "conv");
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(7L);
            assertEquals(403, controller.claimEditorCommand(claim, "session").getStatusCode().value());
            verifyNoInteractions(bridge);
            when(messages.canUseConversation("conv", 7L)).thenReturn(true);
            when(bridge.claimEditorAction("request", "conv")).thenReturn(true, false);
            assertEquals(Map.of("mayRun", true), controller.claimEditorCommand(claim, "session").getBody());
            assertEquals(Map.of("mayRun", false), controller.claimEditorCommand(claim, "session").getBody());
        }
    }

    @Test
    void theClaimTokenReachesTheBridgeWithTheClaimAndWithTheResult() {
        var bridge = mock(EditorBridgeService.class);
        var messages = mock(ProjectAiMessageService.class);
        var controller = new EditorResultController(bridge, mock(DocumentCheckpointService.class), messages);
        when(messages.canUseConversation("conv", 7L)).thenReturn(true);
        when(bridge.claimEditorAction("request", "conv", "page-1")).thenReturn(true);
        var result = new EditorResultController.EditorResultPayload();
        result.setConversationId("conv");
        result.setRequestId("request");
        result.setError("没写");
        result.setClaimToken("page-1");
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("session")).thenReturn(7L);
            assertEquals(Map.of("mayRun", true), controller.claimEditorCommand(
                    new EditorResultController.EditorClaim("request", "conv", "page-1"), "session").getBody());
            controller.receiveEditorResult(result, "session");
        }
        org.mockito.Mockito.verify(bridge).completeEditorAction("request", "conv", false, null, "没写", "page-1");
    }
}
