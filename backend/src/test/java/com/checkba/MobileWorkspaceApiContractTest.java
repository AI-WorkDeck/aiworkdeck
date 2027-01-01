// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;
import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.report.*;
import com.checkba.controller.AuthController;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.*;
import java.time.Instant;
import java.util.*;
import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:mobile-workspace-api;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false","mobile.calendar.apns.enabled=false","storage.local.root-path=${java.io.tmpdir}/mobile-workspace-api-store"})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class MobileWorkspaceApiContractTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired com.checkba.repository.UserFeedbackRepository feedback;
    @Autowired com.checkba.repository.MobileProjectDirRepository directories;
    @Autowired com.checkba.service.feedback.FeedbackUploadService feedbackUpload;
    @Autowired com.checkba.service.optimizer.OptimizerProperties optimizer;
    @MockBean WebTools webTools;
    @MockBean CloudStorageQuotaService quota;
    @MockBean ChatModelFactory models;
    @SpyBean MobileBillingService billing;
    static OpenApiInteractionValidator validator;
    @BeforeAll static void spec() throws Exception {
        String spec=new String(MobileWorkspaceApiContractTest.class.getResourceAsStream("/openapi/mobile-v1.yaml").readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        validator=OpenApiInteractionValidator.createForInlineApiSpecification(spec).withLevelResolver(LevelResolver.create()
                .withLevel("validation.request",ValidationReport.Level.IGNORE)
                .withLevel("validation.request.path.missing",ValidationReport.Level.ERROR).build()).build();
    }
    @BeforeEach void setup() {
        doReturn("ALLOW").when(billing).contentCheck(any(),any());
        when(quota.subscriptionQuota(anyLong())).thenReturn(1000L);
        when(quota.canRead(anyLong())).thenReturn(true);
        when(quota.canReadBackups(anyLong())).thenReturn(true);
        when(quota.canWrite(anyLong())).thenReturn(true);
        when(quota.canUse(anyLong())).thenReturn(true);
        var model=mock(ChatLanguageModel.class);
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from("Synthetic response without external calls.")));
        when(model.generate(any(dev.langchain4j.data.message.ChatMessage[].class))).thenReturn(Response.from(AiMessage.from("Synthetic project summary.")));
        when(models.getPlatformChatModel(any(),any())).thenReturn(new ChatModelFactory.PlatformChatModel(model,"synthetic-model"));
        when(models.getPlatformAnswerModel(any(),anyInt(),any())).thenReturn(new ChatModelFactory.PlatformChatModel(model,"synthetic-model"));
    }
    String register() throws Exception {
        String name="workspace_"+UUID.randomUUID();
        var result=mvc.perform(post("/api/auth/register").contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username",name,"password","fixture12345","displayName","Synthetic user"))))
                .andExpect(status().isOk()).andReturn();
        String sid=json.readTree(result.getResponse().getContentAsString()).path("data").path("sessionId").asText();
        assertFalse(sid.isBlank());return sid;
    }
    ResultActions put(String path,String sid,Object body) throws Exception {
        return mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path).header("X-Session-Id",sid)
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(body))).andExpect(status().isOk()).andExpect(openApi().isValid(validator));
    }
    @Test void calendarConsentSnapshotIsolationAndRevocationUseRealAuthAndPersistence() throws Exception {
        String sid=register(),other=register(),device=UUID.randomUUID().toString();
        put("/api/mobile/projects",sid,Map.of("deviceId",device,"deviceName","Synthetic desktop","projects",List.of(Map.of("key","42","name","Fixture project"))));
        put("/api/mobile/calendar/settings",sid,Map.of("enabled",true,"consentVersion","2026-10-27"))
                .andExpect(jsonPath("$.data.enabled").value(true));
        var task=Map.of("projectKey","42","taskId","7","title","Synthetic hearing","dueDate","2026-11-02","dueTime","09:00","status","OPEN","remindBefore",60);
        put("/api/mobile/calendar/snapshots",sid,Map.of("deviceId",device,"timeZone","Asia/Shanghai","sourceUpdatedAt",Instant.now().toString(),"events",List.of(task)))
                .andExpect(jsonPath("$.data.accepted").value(true));
        mvc.perform(get("/api/mobile/calendar/events").header("X-Session-Id",sid)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.events[0].remindAt").value("2026-11-02T00:00:00Z"));
        mvc.perform(get("/api/mobile/calendar/events").header("X-Session-Id",other)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.events").isEmpty());
        put("/api/mobile/calendar/settings",sid,Map.of("enabled",false,"consentVersion","2026-10-27"));
        mvc.perform(get("/api/mobile/calendar/events").header("X-Session-Id",sid)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.events").isEmpty());
        mvc.perform(get("/api/mobile/calendar/push/status").header("X-Session-Id",sid)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.available").value(false));
    }
    @Test void assistantReturnsTypedStatusHistoryAndIdempotentChatWithoutProjectSelection() throws Exception {
        String sid=register(),request=UUID.randomUUID().toString(),device=UUID.randomUUID().toString();
        put("/api/mobile/backup-consent",sid,Map.of("enabled",true,"consentVersion","2026-10-11"));
        put("/api/mobile/assistant/settings",sid,Map.of("enabled",true,"consentVersion","2026-10-27"))
                .andExpect(jsonPath("$.data.enabled").value(true));
        put("/api/mobile/projects",sid,Map.of("deviceId",device,"deviceName","Synthetic desktop","projects",List.of(Map.of("key","42","name","Fixture project"))));
        put("/api/mobile/assistant/snapshots",sid,Map.of("deviceId",device,"projectKey","42","projectName","Fixture project",
                "sourceUpdatedAt",Instant.now().toString(),"context","Synthetic client and upcoming preparation task."))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.sources[0].readForSummary").value(true));
        var response=mvc.perform(post("/api/mobile/assistant/chat").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("requestId",request,"message","What should I prepare?"))))
                .andExpect(openApi().isValid(validator)).andExpect(jsonPath("$.data.status").value("completed")).andReturn();
        String conversation=json.readTree(response.getResponse().getContentAsString()).path("data").path("conversationId").asText();
        mvc.perform(get("/api/mobile/assistant/requests/"+request).header("X-Session-Id",sid)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.answer").value("Synthetic response without external calls."));
        mvc.perform(get("/api/mobile/assistant/conversations/"+conversation).header("X-Session-Id",sid)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.messages.length()").value(2));
        mvc.perform(get("/api/mobile/assistant/summaries").header("X-Session-Id",sid)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].sources[0].id").value("context"));
        put("/api/mobile/assistant/settings",sid,Map.of("enabled",false,"consentVersion","2026-10-27"));
        mvc.perform(get("/api/mobile/assistant/conversations/"+conversation).header("X-Session-Id",sid)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.code").value(1));
        assertNotNull(AuthController.getUserIdFromSession(sid));
    }
    /** The answer to the first sending was lost on the way back, so the desktop sends the same thing again. */
    @Test void directoryCalendarAndSummarySentTwiceAreKeptOnce() throws Exception {
        String sid=register(),device=UUID.randomUUID().toString();
        Long user=AuthController.getUserIdFromSession(sid);
        put("/api/mobile/backup-consent",sid,Map.of("enabled",true,"consentVersion","2026-10-11"));
        put("/api/mobile/assistant/settings",sid,Map.of("enabled",true,"consentVersion","2026-10-27"));
        put("/api/mobile/calendar/settings",sid,Map.of("enabled",true,"consentVersion","2026-10-27"));

        var projects=Map.of("deviceId",device,"deviceName","Synthetic desktop","projects",List.of(Map.of("key","42","name","Fixture project"),Map.of("key","43","name","Second project")));
        for(int i=0;i<2;i++) put("/api/mobile/projects",sid,projects).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.count").value(2));
        assertEquals(2,directories.findByUserIdAndDeviceId(user,device).size());

        Instant now=Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var newer=new HashMap<String,Object>(projects);newer.put("sourceUpdatedAt",now.toString());
        var older=Map.of("deviceId",device,"deviceName","Synthetic desktop","sourceUpdatedAt",now.minusSeconds(60).toString(),"projects",List.of(Map.of("key","42","name","Old name")));
        put("/api/mobile/projects",sid,newer).andExpect(jsonPath("$.count").value(2));
        put("/api/mobile/projects",sid,older).andExpect(jsonPath("$.code").value(1)).andExpect(jsonPath("$.reason").value("OLDER_SOURCE"))
                .andExpect(jsonPath("$.newestSourceAt").value(now.toEpochMilli()));
        assertEquals(Set.of("Fixture project","Second project"),directories.findByUserIdAndDeviceId(user,device).stream()
                .map(com.checkba.model.entity.MobileProjectDir::getName).collect(java.util.stream.Collectors.toSet()),"An older list arriving late changes nothing");
        // A clock that runs ahead is not used for ordering, so it cannot block the next list.
        var ahead=new HashMap<String,Object>(newer);ahead.put("sourceUpdatedAt",now.plusSeconds(86400).toString());
        put("/api/mobile/projects",sid,ahead);
        newer.put("sourceUpdatedAt",now.plusMillis(1).toString());newer.put("projects",List.of(Map.of("key","42","name","Fixture project")));
        put("/api/mobile/projects",sid,newer).andExpect(jsonPath("$.count").value(1));
        assertEquals(1,directories.findByUserIdAndDeviceId(user,device).size());
        var task=Map.of("projectKey","42","taskId","7","title","Synthetic hearing","dueDate","2026-11-02","dueTime","09:00","status","OPEN");
        var calendar=Map.of("deviceId",device,"timeZone","Asia/Shanghai","sourceUpdatedAt",now.toString(),"events",List.of(task));
        put("/api/mobile/calendar/snapshots",sid,calendar).andExpect(jsonPath("$.data.accepted").value(true));
        put("/api/mobile/calendar/snapshots",sid,calendar).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.accepted").value(false));
        // An older one arriving late changes nothing.
        put("/api/mobile/calendar/snapshots",sid,Map.of("deviceId",device,"timeZone","Asia/Shanghai","sourceUpdatedAt",now.minusSeconds(60).toString(),"events",List.of()))
                .andExpect(jsonPath("$.data.accepted").value(false));
        mvc.perform(get("/api/mobile/calendar/events").header("X-Session-Id",sid))
                .andExpect(jsonPath("$.data.events.length()").value(1)).andExpect(jsonPath("$.data.events[0].title").value("Synthetic hearing"));

        clearInvocations(models);
        var summary=Map.of("deviceId",device,"projectKey","42","projectName","Fixture project","sourceUpdatedAt",now.toString(),"context","Synthetic preparation task.");
        put("/api/mobile/assistant/snapshots",sid,summary).andExpect(jsonPath("$.code").value(0));
        int asked=mockingDetails(models).getInvocations().size();
        assertTrue(asked>0,"The first summary asks the model");
        put("/api/mobile/assistant/snapshots",sid,summary).andExpect(jsonPath("$.code").value(0));
        assertEquals(asked,mockingDetails(models).getInvocations().size(),"The same material is not summarized, or charged, again");
        put("/api/mobile/assistant/snapshots",sid,Map.of("deviceId",device,"projectKey","42","projectName","Fixture project","sourceUpdatedAt",now.minusSeconds(60).toString(),"context","Older."))
                .andExpect(jsonPath("$.code").value(1));
        assertEquals(asked,mockingDetails(models).getInvocations().size());
        mvc.perform(get("/api/mobile/assistant/summaries").header("X-Session-Id",sid)).andExpect(jsonPath("$.data.length()").value(1));
    }
    /** dev-board#3088：停用不看版本号；开启认新旧两版；日程只认自己那一版。 */
    @Test void assistantTakesBothNoticeVersionsAndTurningOffNeedsNone() throws Exception {
        String sid=register(),other=register();String path="/api/mobile/assistant/settings";
        for(String each:List.of(sid,other)) put("/api/mobile/backup-consent",each,Map.of("enabled",true,"consentVersion","2026-10-11"));
        put(path,sid,Map.of("enabled",true,"consentVersion","2026-10-27")).andExpect(jsonPath("$.data.consentEnabled").value(true))
                .andExpect(jsonPath("$.data.reconfirmRequired").value(true)).andExpect(jsonPath("$.data.consentVersion").value("2026-10-27"));
        put(path,other,Map.of("enabled",true,"consentVersion","2026-10-27"));
        put(path,sid,Map.of("enabled",true,"consentVersion","2026-12-29")).andExpect(jsonPath("$.data.consentEnabled").value(true))
                .andExpect(jsonPath("$.data.reconfirmRequired").value(false));
        put(path,sid,Map.of("enabled",true,"consentVersion","2026-10-27")).andExpect(jsonPath("$.data.reconfirmRequired").value(false));
        put(path,sid,Map.of("enabled",true,"consentVersion","2099-01-01")).andExpect(jsonPath("$.code").value(1));
        put(path,sid,Map.of("enabled",true)).andExpect(jsonPath("$.code").value(1));
        put(path,sid,Map.of("enabled",false)).andExpect(jsonPath("$.data.consentEnabled").value(false));
        put(path,sid,Map.of("enabled",true,"consentVersion","2026-12-29"));
        put(path,sid,Map.of("enabled",false,"consentVersion","2099-01-01")).andExpect(jsonPath("$.data.consentEnabled").value(false));
        mvc.perform(get("/api/mobile/assistant/status").header("X-Session-Id",other)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.consentEnabled").value(true)).andExpect(jsonPath("$.data.reconfirmRequired").value(true));
        put("/api/mobile/calendar/settings",sid,Map.of("enabled",true,"consentVersion","2026-12-29")).andExpect(jsonPath("$.code").value(1));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path).contentType(APPLICATION_JSON)
                .content("{\"enabled\":false}")).andExpect(jsonPath("$.code").value(4010)).andExpect(jsonPath("$.data").doesNotExist());
        mvc.perform(get("/api/mobile/assistant/status").header("X-Session-Id",other)).andExpect(jsonPath("$.data.consentEnabled").value(true));
    }
    /** 请求格式按接口文件逐条核对：停用时版本号可以不传、为 null 或任意值。 */
    @Test void assistantSettingsRequestsMatchTheApiFile() throws Exception {
        String spec=new String(getClass().getResourceAsStream("/openapi/mobile-v1.yaml").readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        var strict=OpenApiInteractionValidator.createForInlineApiSpecification(spec).build();
        for(String body:List.of("{\"enabled\":false}","{\"enabled\":false,\"consentVersion\":null}","{\"enabled\":false,\"consentVersion\":\"2099-01-01\"}",
                "{\"enabled\":true,\"consentVersion\":\"2026-10-27\"}","{\"enabled\":true,\"consentVersion\":\"2026-12-29\"}")) {
            var report=strict.validateRequest(com.atlassian.oai.validator.model.SimpleRequest.Builder.put("/api/mobile/assistant/settings")
                    .withHeader("X-Session-Id","synthetic").withContentType("application/json").withBody(body).build());
            assertFalse(report.hasErrors(),body+" "+report.getMessages());
        }
    }
    @Test void feedbackMineReturnsOnlyOwnPublishedReplyAndMatchesOpenApi() throws Exception {
        assertFalse(feedbackUpload.isConfigured(), "Synthetic feedback must never reach the production inbox");
        assertFalse(optimizer.isEnabled(), "Tests must never send maintainer notifications");
        String sid=register(),other=register(),conversation=UUID.randomUUID().toString();
        var payload=Map.of("kind","BUG","text","Synthetic AI report","page","mobile/personal/assistant",
                "clientContext",Map.of("type","ai-content-report","platform","android","conversationId",conversation));
        var created=mvc.perform(multipart("/api/feedback").param("payload",json.writeValueAsString(payload)).header("X-Session-Id",sid))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andReturn();
        long id=json.readTree(created.getResponse().getContentAsString()).path("data").path("id").asLong();
        feedbackUpload.flush();
        assertFalse(feedback.findById(id).orElseThrow().isUploaded());
        var row=feedback.findById(id).orElseThrow();row.setStatus(com.checkba.model.entity.UserFeedback.STATUS_RESOLVED);
        row.setReporterResponse("Synthetic published reply");row.setResponsePublishedAt(java.time.LocalDateTime.now());
        row.setResolvedAt(java.time.LocalDateTime.now());row.setResolvedBy("internal-admin");feedback.saveAndFlush(row);
        mvc.perform(get("/api/feedback/mine").header("X-Session-Id",sid)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.items[0].id").value(id))
                .andExpect(jsonPath("$.data.items[0].reporterResponse").value("Synthetic published reply"))
                .andExpect(jsonPath("$.data.items[0].resolvedBy").doesNotExist());
        mvc.perform(get("/api/feedback/mine").header("X-Session-Id",other)).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.items").isEmpty());
    }
    @Test void unauthorizedRoutesNeverExposeUserData() throws Exception {
        for(String path:List.of("/api/mobile/calendar/events","/api/mobile/calendar/settings","/api/mobile/calendar/push/status",
                "/api/mobile/assistant/status","/api/mobile/assistant/summaries","/api/mobile/assistant/requests/"+UUID.randomUUID()))
            mvc.perform(get(path)).andExpect(openApi().isValid(validator)).andExpect(jsonPath("$.code").value(4010));
        mvc.perform(get("/api/feedback/mine")).andExpect(status().isUnauthorized())
                .andExpect(openApi().isValid(validator)).andExpect(jsonPath("$.code").value(1));
    }
}
