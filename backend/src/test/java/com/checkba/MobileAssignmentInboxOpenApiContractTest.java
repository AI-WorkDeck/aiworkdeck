// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.report.LevelResolver;
import com.atlassian.oai.validator.report.ValidationReport;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.TransferBillingClient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.LocalDateTime;

import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * OpenAPI 契约测试（dev-board#2509 Slice 3）：校验 /api/mobile/assignments/inbox* 的真实响应
 * 严格符合 openapi/mobile-v1.yaml（additionalProperties: false 穷举白名单）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-assignment-openapi;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false",
        "storage.local.root-path=${java.io.tmpdir}/mobile-assignment-openapi-store"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class MobileAssignmentInboxOpenApiContractTest {

    private static OpenApiInteractionValidator validator;

    @Autowired private MockMvc mvc;
    @Autowired private MobileDeviceStateRepository deviceStates;
    @MockBean private WebTools webTools;
    @MockBean private MobileBillingClient billing;
    @MockBean private TransferBillingClient transferBilling;
    @MockBean private com.checkba.service.account.AwdkLoginService accountBridge;

    @BeforeAll
    static void initValidator() {
        validator = OpenApiInteractionValidator.createFor("/openapi/mobile-v1.yaml")
                .withLevelResolver(LevelResolver.create()
                        .withLevel("validation.request", ValidationReport.Level.IGNORE)
                        .build())
                .build();
    }

    @Test
    void mobileAssignmentInboxResponsesMatchOpenApiContract() throws Exception {
        // 未登录 → HTTP 200 + code 4010
        mvc.perform(get("/api/mobile/assignments/inbox"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(4010))
                .andExpect(openApi().isValid(validator));

        String sid = registerAndGetSession("mobile_inbox_" + System.nanoTime());

        // 未连桌面端 → NO_DESKTOP，符合 OpenAPI 契约且 pendingCount 为 null
        mvc.perform(get("/api/mobile/assignments/inbox").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.desktopOnline").value(false))
                .andExpect(jsonPath("$.data.desktopStatus").value("NO_DESKTOP"))
                .andExpect(jsonPath("$.data.pendingCount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(openApi().isValid(validator));

        // 详情接口离线态 → 符合 OpenAPI 契约
        mvc.perform(get("/api/mobile/assignments/inbox/101").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.desktopOnline").value(false))
                .andExpect(jsonPath("$.data.desktopStatus").value("NO_DESKTOP"))
                .andExpect(openApi().isValid(validator));

        // 离线提交决定 → code 1，符合 OpenAPI 契约
        mvc.perform(post("/api/mobile/assignments/inbox/101/decision")
                        .header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("{\"decision\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(openApi().isValid(validator));

        // 写入一条桌面心跳记录，验证 OFFLINE 响应也严格匹配 OpenAPI
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sid);
        MobileDeviceState state = new MobileDeviceState();
        state.setUserId(userId);
        state.setDeviceId("macbook-offline-test");
        state.setDeviceName("Test MacBook");
        state.setLastSeenAt(LocalDateTime.now().minusMinutes(10));
        deviceStates.save(state);

        mvc.perform(get("/api/mobile/assignments/inbox").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.desktopOnline").value(false))
                .andExpect(jsonPath("$.data.desktopStatus").value("OFFLINE"))
                .andExpect(jsonPath("$.data.deviceId").value("macbook-offline-test"))
                .andExpect(openApi().isValid(validator));
    }

    private String registerAndGetSession(String username) throws Exception {
        MvcResult res = mvc.perform(post("/api/auth/register")
                        .contentType(APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Pass1234!\",\"displayName\":\"Test Lawyer\"}")
                        .with(req -> { req.setRemoteAddr("192.0.2.88"); return req; }))
                .andExpect(status().isOk())
                .andReturn();
        String body = res.getResponse().getContentAsString();
        com.fasterxml.jackson.databind.JsonNode root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
        String token = root.path("data").path("sessionId").asText("");
        if (token.isBlank()) token = root.path("data").path("token").asText("");
        org.junit.jupiter.api.Assertions.assertFalse(token.isEmpty(), "注册应返回 sessionId：" + body);
        return token;
    }
}
