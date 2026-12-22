// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.report.LevelResolver;
import com.atlassian.oai.validator.report.ValidationReport;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.mobile.DesktopAssignmentRelayHandler;
import com.checkba.service.mobile.DesktopStreamService;
import com.checkba.service.mobile.MobileAssignmentInboxService;
import com.checkba.service.mobile.MobileAssignmentRelayStore;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.TransferBillingClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * OpenAPI 契约测试（dev-board#2509 Slice 3）：校验 /api/mobile/assignments/inbox* 的离线态与
 * 在线完整载荷（LIST / DETAIL / DECIDE，含 outputFile / cost / trigger / failure / projects）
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
    @Autowired private ObjectMapper om;
    @Autowired private MobileDeviceStateRepository deviceStates;
    @Autowired private MobileProjectDirRepository projectDirs;
    @Autowired private DesktopStreamService stream;
    @Autowired private MobileAssignmentRelayStore relayStore;
    @Autowired private ProjectRepository projects;
    @Autowired private ProjectFileRepository files;
    @Autowired private AssistantAssignmentRepository assignments;
    @Autowired private AssistantAssignmentRunRepository runs;
    @Autowired private AssignmentService assignmentService;
    @Autowired private AssignmentCost assignmentCost;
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

    /** 等桌面回应的路由是异步的：第二次分发才有回包。 */
    private org.springframework.test.web.servlet.ResultActions perform(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        var started = mvc.perform(request);
        var result = started.andReturn();
        return result.getRequest().isAsyncStarted()
                ? mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(result)) : started;
    }

    @Test
    void mobileAssignmentInboxOfflineAndOnlinePayloadsMatchOpenApiContract() throws Exception {
        // 1. 未登录 → HTTP 200 + code 4010
        perform(get("/api/mobile/assignments/inbox"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(4010))
                .andExpect(openApi().isValid(validator));

        String sid = registerAndGetSession("mobile_inbox_" + System.nanoTime());

        // 2. 未连桌面端 → NO_DESKTOP，符合 OpenAPI 契约且 pendingCount 为 null
        perform(get("/api/mobile/assignments/inbox").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.desktopOnline").value(false))
                .andExpect(jsonPath("$.data.desktopStatus").value("NO_DESKTOP"))
                .andExpect(jsonPath("$.data.pendingCount").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(openApi().isValid(validator));

        // 3. 详情接口离线态 → 符合 OpenAPI 契约
        perform(get("/api/mobile/assignments/inbox/101").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.desktopOnline").value(false))
                .andExpect(jsonPath("$.data.desktopStatus").value("NO_DESKTOP"))
                .andExpect(openApi().isValid(validator));

        // 4. 离线提交决定 → 在线状态外壳、entry 为空，符合 OpenAPI 契约
        perform(post("/api/mobile/assignments/inbox/101/decision")
                        .header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("{\"decision\":\"ACCEPTED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.desktopStatus").value("NO_DESKTOP"))
                .andExpect(jsonPath("$.data.entry").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(openApi().isValid(validator));

        // 5. 写入桌面心跳记录，验证 OFFLINE 响应匹配 OpenAPI
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sid);
        String deviceId = "macbook-openapi-" + userId;
        MobileDeviceState state = new MobileDeviceState();
        state.setUserId(userId);
        state.setDeviceId(deviceId);
        state.setDeviceName("Test MacBook");
        state.setLastSeenAt(LocalDateTime.now().minusMinutes(10));
        deviceStates.save(state);

        perform(get("/api/mobile/assignments/inbox").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.desktopOnline").value(false))
                .andExpect(jsonPath("$.data.desktopStatus").value("OFFLINE"))
                .andExpect(jsonPath("$.data.deviceId").value(deviceId))
                .andExpect(openApi().isValid(validator));

        // 6. SF-3：在线完整载荷（LIST / DETAIL / DECIDE），用真实 H2 记录 + 本地 handler 走完回环校验全部组件 schema
        LocalDateTime now = LocalDateTime.now().withNano(0);
        Project project = new Project();
        project.setName("东湖股权并购案");
        project.setProjectType("BLANK");
        project.setListedCompanyName("东湖科技");
        project.setTargetCompanyName("西湖材料");
        project.setUserId(userId);
        project.setCreatedAt(now);
        project.setUpdatedAt(now);
        project = projects.saveAndFlush(project);

        ProjectFile draftFile = new ProjectFile();
        draftFile.setProjectId(project.getId());
        draftFile.setIsFolder(false);
        draftFile.setName("补充协议摘要与风险清单（草稿）.docx");
        draftFile.setFileType("docx");
        draftFile.setSortOrder(0);
        draftFile.setUserId(userId);
        draftFile.setIsDeleted(false);
        draftFile.setCreatedAt(now);
        draftFile.setUpdatedAt(now);
        draftFile = files.saveAndFlush(draftFile);

        AssistantAssignment assignment = new AssistantAssignment();
        assignment.setProjectId(project.getId());
        assignment.setUserId(userId);
        assignment.setTitle("新文件摘要与风险清单");
        assignment.setInstruction("新文件进入时先出摘要和风险清单");
        assignment.setTriggerType(AssistantAssignment.NEW_FILE);
        assignment.setState(AssistantAssignment.ACTIVE);
        assignment.setCapCents(500L);
        assignment.setCapCurrency("USD");
        assignment.setActivatedAt(now);
        assignment.setCreatedAt(now);
        assignment.setUpdatedAt(now);
        assignment = assignments.saveAndFlush(assignment);

        AssistantAssignmentRun okRun = new AssistantAssignmentRun();
        okRun.setAssignmentId(assignment.getId());
        okRun.setProjectId(project.getId());
        okRun.setUserId(userId);
        okRun.setIdempotencyKey("openapi-ok-" + System.nanoTime());
        okRun.setTriggerType(AssistantAssignment.NEW_FILE);
        okRun.setTriggerDetail("{\"files\":[{\"id\":55,\"name\":\"补充协议(2026版).pdf\"}]}");
        okRun.setStatus(AssistantAssignmentRun.SUCCEEDED);
        okRun.setDecision(AssistantAssignmentRun.PENDING);
        okRun.setTitle("补充协议摘要与风险清单");
        okRun.setDid("已通读对方发来的补充协议并整理 3 项付款风险。");
        okRun.setNeeds("请确认第 4 条违约金上限是否接受。");
        okRun.setRemarks("本次仅依据收到的 PDF 文本整理。");
        okRun.setOutputFileId(draftFile.getId());
        okRun.setCostState(AssistantAssignmentRun.COST_SETTLED);
        okRun.setCostMicros(40_000L);
        okRun.setCostCurrency("USD");
        okRun.setPausedAssignment(false);
        okRun.setQueuedAt(now.minusMinutes(2));
        okRun.setFinishedAt(now.minusMinutes(1));
        okRun = runs.saveAndFlush(okRun);

        AssistantAssignmentRun failedRun = new AssistantAssignmentRun();
        failedRun.setAssignmentId(assignment.getId());
        failedRun.setProjectId(project.getId());
        failedRun.setUserId(userId);
        failedRun.setIdempotencyKey("openapi-fail-" + System.nanoTime());
        failedRun.setTriggerType(AssistantAssignment.NEW_FILE);
        failedRun.setStatus(AssistantAssignmentRun.FAILED);
        failedRun.setDecision(AssistantAssignmentRun.PENDING);
        failedRun.setFailureCode("NO_BALANCE");
        failedRun.setPausedAssignment(true);
        failedRun.setCostState(AssistantAssignmentRun.COST_NONE);
        failedRun.setQueuedAt(now.minusMinutes(5));
        failedRun.setFinishedAt(now.minusMinutes(4));
        runs.saveAndFlush(failedRun);

        LocalIdentityService localId = mock(LocalIdentityService.class);
        when(localId.localUserId()).thenReturn(userId);
        MobileAssignmentInboxService localDelegate = new MobileAssignmentInboxService(
                true, assignmentService, runs, assignments, projects, assignmentCost,
                stream, relayStore, deviceStates, projectDirs, Clock.systemDefaultZone(), 5_000L);
        DesktopAssignmentRelayHandler desktopHandler = new DesktopAssignmentRelayHandler(localDelegate, localId);

        stream.connect(userId, deviceId);
        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService responder = Executors.newSingleThreadExecutor();
        Future<?> loop = responder.submit(() -> {
            while (running.get()) {
                List<Map<String, Object>> taken = relayStore.take(userId, deviceId);
                for (Map<String, Object> req : taken) {
                    String reqId = String.valueOf(req.get("id"));
                    relayStore.complete(userId, reqId, desktopHandler.handle(req));
                }
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });

        try {
            // 在线 LIST（覆盖 MobileAssignmentInboxData + ProjectSummary + SUCCEEDED/FAILED Entry + outputFile + cost + trigger + failure）
            perform(get("/api/mobile/assignments/inbox")
                            .param("status", "all")
                            .param("deviceId", deviceId)
                            .header("X-Session-Id", sid))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.desktopOnline").value(true))
                    .andExpect(jsonPath("$.data.desktopStatus").value("ONLINE"))
                    .andExpect(jsonPath("$.data.pendingCount").value(2))
                    .andExpect(jsonPath("$.data.projects[0].projectName").value("东湖股权并购案"))
                    .andExpect(jsonPath("$.data.entries.length()").value(2))
                    .andExpect(jsonPath("$.data.entries[0].outputFile.name").value("补充协议摘要与风险清单（草稿）.docx"))
                    .andExpect(jsonPath("$.data.entries[1].failure.code").value("NO_BALANCE"))
                    .andExpect(openApi().isValid(validator));

            // 在线 DETAIL（覆盖 MobileAssignmentEntryData）
            perform(get("/api/mobile/assignments/inbox/" + okRun.getId())
                            .param("deviceId", deviceId)
                            .header("X-Session-Id", sid))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.desktopOnline").value(true))
                    .andExpect(jsonPath("$.data.entry.id").value(okRun.getId()))
                    .andExpect(jsonPath("$.data.entry.cost.state").value("SETTLED"))
                    .andExpect(openApi().isValid(validator));

            // 在线 DECIDE（覆盖 MobileAssignmentDecisionData）
            perform(post("/api/mobile/assignments/inbox/" + okRun.getId() + "/decision")
                            .header("X-Session-Id", sid)
                            .contentType(APPLICATION_JSON)
                            .content(om.writeValueAsString(Map.of("decision", "ACCEPTED", "deviceId", deviceId))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.desktopOnline").value(true))
                    .andExpect(jsonPath("$.data.entry.decision").value("ACCEPTED"))
                    .andExpect(jsonPath("$.data.pendingCount").value(1))
                    .andExpect(openApi().isValid(validator));
        } finally {
            running.set(false);
            loop.cancel(true);
            responder.shutdownNow();
        }
    }

    private String registerAndGetSession(String username) throws Exception {
        MvcResult res = mvc.perform(post("/api/auth/register")
                        .contentType(APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"Pass1234!\",\"displayName\":\"Test Lawyer\"}")
                        .with(req -> { req.setRemoteAddr("192.0.2.88"); return req; }))
                .andExpect(status().isOk())
                .andReturn();
        String body = res.getResponse().getContentAsString();
        JsonNode root = om.readTree(body);
        String token = root.path("data").path("sessionId").asText("");
        if (token.isBlank()) token = root.path("data").path("token").asText("");
        org.junit.jupiter.api.Assertions.assertFalse(token.isEmpty(), "注册应返回 sessionId：" + body);
        return token;
    }
}
