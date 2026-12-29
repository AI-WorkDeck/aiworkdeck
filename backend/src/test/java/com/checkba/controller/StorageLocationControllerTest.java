// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.service.storage.StorageLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 换文件存储位置不再需要任何权益（dev-board#2827）；会话与「仅单机版」两道闸保留。 */
class StorageLocationControllerTest {

    private final StorageLocationService service = mock(StorageLocationService.class);
    private StorageLocationController.MoveRequest request;

    @BeforeEach
    void setUp() {
        request = new StorageLocationController.MoveRequest();
        request.setPath("/somewhere/else");
        when(service.migrate("/somewhere/else")).thenReturn(Map.of("path", "/somewhere/else"));
    }

    private StorageLocationController controller(boolean localMode) {
        return new StorageLocationController(service, localMode);
    }

    @Test
    @DisplayName("没有任何权益也能换位置")
    void movesWithoutAnyEntitlement() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(1L);
            Map<String, Object> result = controller(true).move("s", request);
            assertEquals(0, result.get("code"));
            assertEquals(Map.of("path", "/somewhere/else"), result.get("data"));
        }
    }

    @Test
    @DisplayName("团队服务器上仍然不许改存储位置")
    void refusedOnATeamServer() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(1L);
            assertThrows(IllegalArgumentException.class, () -> controller(false).move("s", request));
            verify(service, never()).migrate(any());
        }
    }

    @Test
    @DisplayName("没有会话仍然不许改")
    void refusedWithoutASession() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(null);
            assertThrows(UnauthorizedException.class, () -> controller(true).move(null, request));
            verify(service, never()).migrate(any());
        }
    }
}
