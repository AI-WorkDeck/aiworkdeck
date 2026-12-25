// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.config.GlobalExceptionHandler;
import com.checkba.config.ReviewAccountGate;
import com.checkba.model.entity.User;
import com.checkba.service.AdminAccessService;
import com.checkba.service.AuthAbuseGuard;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 清零审核账号固定码当天错误次数的接口：只有系统管理员可调。 */
class ReviewAccountAttemptResetTest {

    private Object previousTokens;
    private Object previousUsers;
    private AuthController controller;
    private ReviewAccountGate gate;

    @BeforeEach
    void setUp() {
        previousTokens = ReflectionTestUtils.getField(AuthController.class, "staticDeviceTokenService");
        previousUsers = ReflectionTestUtils.getField(AuthController.class, "staticUserService");
        DeviceTokenService tokens = mock(DeviceTokenService.class);
        when(tokens.resolveUserId("awdt_admin")).thenReturn(1L);
        when(tokens.resolveUserId("awdt_user")).thenReturn(2L);
        when(tokens.resolveUserId("awdt_unknown")).thenReturn(null);
        AuthController.registerDeviceTokenService(tokens);
        UserService users = mock(UserService.class);
        when(users.getUserById(1L)).thenReturn(user("admin"));
        when(users.getUserById(2L)).thenReturn(user("alice"));
        gate = new ReviewAccountGate("review@example.test", "246813", 1);
        controller = new AuthController(users, null, new AdminAccessService(), null, new AuthAbuseGuard(false, "open"),
                null, null, null, null, null, false, null, null, null);
        ReflectionTestUtils.setField(controller, "reviewAccountGate", gate);
        gate.accepts("review@example.test", "000000");
    }

    @AfterEach
    void restore() {
        ReflectionTestUtils.setField(AuthController.class, "staticDeviceTokenService", previousTokens);
        ReflectionTestUtils.setField(AuthController.class, "staticUserService", previousUsers);
    }

    private static User user(String name) {
        User u = new User();
        u.setUsername(name);
        return u;
    }

    @Test
    @DisplayName("无会话与普通用户都不能清零")
    void refusesEveryoneButTheAdministrator() {
        assertEquals(GlobalExceptionHandler.CODE_UNAUTHENTICATED, controller.resetReviewAccountAttempts("awdt_unknown").get("code"));
        assertEquals(1, controller.resetReviewAccountAttempts("awdt_user").get("code"));
        assertFalse(gate.accepts("review@example.test", "246813"));
    }

    @Test
    @DisplayName("管理员清零后固定码恢复可用")
    void administratorResets() {
        assertEquals(0, controller.resetReviewAccountAttempts("awdt_admin").get("code"));
        assertTrue(gate.accepts("review@example.test", "246813"));
    }
}
