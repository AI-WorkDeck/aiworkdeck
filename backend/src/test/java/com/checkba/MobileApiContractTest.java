// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.report.LevelResolver;
import com.atlassian.oai.validator.report.ValidationReport;
import com.checkba.model.entity.AccountBinding;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.service.mobile.MobileRelayStoreService;
import com.checkba.service.mobile.TransferBillingClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.List;

import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;

/**
 * API 契约测试：手机端调用的各端点，真实响应必须合 src/main/resources/openapi/mobile-v1.yaml。
 * 只校验响应（请求级别 IGNORE，multipart 请求校验在该库里不稳）。
 * 环境配方同 MobileRelayEndpointIntegrationTest。移动仓 contract/api/ 钉的是这份 YAML 的副本。
 * <p>校验器（swagger-request-validator）默认 additionalProperties: false：mobile-v1.yaml 是响应字段的
 * 穷举白名单，服务端新增任何响应字段都必须先写进那份 YAML，否则本测试红。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-api-contract;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false",
        "storage.local.root-path=${java.io.tmpdir}/mobile-api-contract-store",
        // 充值总开关生产默认是关（复审 N1，等 dev-board#434 才允许开）；这里显式打开，
        // 否则 /recharge 与 /recharge/status 的成功响应形状就没有任何地方对着 YAML 校验了。
        // 关着时的响应是 Envelope(code:1,kind:DISABLED)，形状与下面已经校过的 UNAVAILABLE 一模一样，
        // 开关本身的行为由 MobileBillingRechargeDisabledTest 守。
        "mobile.billing.recharge-enabled=true"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class MobileApiContractTest {

    private static OpenApiInteractionValidator validator;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper om;
    @Autowired private AccountBindingRepository accountBindingRepository;
    @MockBean private WebTools webTools;
    // 统一账户余额/充值（dev-board#425）的上游是官网内部记账口，契约测试只关心响应形状，
    // 用桩给出三个成功形状即可，不打网络
    @MockBean private MobileBillingClient billing;
    @MockBean private TransferBillingClient transferBilling;
    @Autowired private MobileRelayStoreService relayStore;
    @Autowired private com.checkba.service.mobile.MobileBackupService backupService;
    @Autowired private com.checkba.service.mobile.MobileBillingService mobileBillingService;
    @Autowired private com.checkba.repository.MobileFileBackupRepository backupRepository;

    @MockBean private com.checkba.service.account.AwdkLoginService accountBridge;

    @Autowired private com.checkba.service.mobile.MobileMediaMoveService mediaMoves;
    @Autowired private com.checkba.repository.MobileMediaMoveRepository mediaMoveRepository;
    @Autowired private com.checkba.repository.MobileMediaInboxRepository mediaInboxRepository;
    @MockBean private com.checkba.service.mobile.MobileCaptureOrganizationEngine captureEngine;
    @Autowired private com.checkba.service.mobile.MobileCaptureOrganizationService captureOrganization;
    @Autowired private com.checkba.repository.MobileCaptureOrganizationRepository organizationRecords;
    @Autowired private com.checkba.repository.ProjectFileRepository projectFiles;
    @Autowired private com.checkba.service.FileTagService fileTags;

    @Test
    void cloudAiConsentIsPerUserAndANoCountsAtOnce() throws Exception {
        String url="/api/mobile/ai-consent", sid=register("consent_"+System.nanoTime()), other=register("consent_other_"+System.nanoTime());
        mvc.perform(get(url)).andExpect(jsonPath("$.code").value(4010)).andExpect(openApi().isValid(validator));
        mvc.perform(get(url).header("X-Session-Id",sid)).andExpect(jsonPath("$.data.answer").value("")).andExpect(openApi().isValid(validator));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url).header("X-Session-Id",sid))
                .andExpect(jsonPath("$.data.answer").value("yes")).andExpect(jsonPath("$.data.state").value("ok")).andExpect(openApi().isValid(validator));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(url).header("X-Session-Id",sid))
                .andExpect(jsonPath("$.data.answer").value("no")).andExpect(openApi().isValid(validator));
        mvc.perform(get(url).header("X-Session-Id",other)).andExpect(jsonPath("$.data.answer").value("")).andExpect(openApi().isValid(validator));
    }

    @Test
    void captureOrganizationIsOptInOwnedAndStableAcrossRetriesAndStatus() throws Exception {
        String sid=register("organize_"+System.nanoTime());
        Long user=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        String id=java.util.UUID.randomUUID().toString();
        byte[] bytes="unaltered source image".getBytes(StandardCharsets.UTF_8);
        relayStore.replaceDirectory(user,"organize-device","Device",List.of(new MobileRelayStoreService.DirEntry("42","Fixture")));
        var disabled=multipart("/api/mobile/media").file(new MockMultipartFile("file","original.jpg","image/jpeg",bytes))
                .param("deviceId","organize-device").param("projectKey","42").param("clientMediaId",java.util.UUID.randomUUID().toString())
                .param("fileName","original.jpg").param("mediaType","image").header("X-Session-Id",sid);
        mvc.perform(disabled).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.organization").doesNotExist()).andExpect(openApi().isValid(validator));
        org.mockito.Mockito.verifyNoInteractions(captureEngine);
        when(captureEngine.analyze(eq(user),any(),eq("original.jpg"),eq("image"),any())).thenReturn(
                new com.checkba.service.mobile.MobileCaptureOrganizationEngine.Result("ready","营业执照_AB123_示例公司.jpg",List.of("营业执照"),Map.of("identifier","AB123","identifierKind","registration_number")));
        var enabled=multipart("/api/mobile/media").file(new MockMultipartFile("file","original.jpg","image/jpeg",bytes))
                .param("deviceId","organize-device").param("projectKey","42").param("clientMediaId",id)
                .param("fileName","original.jpg").param("mediaType","image").param("organize","true").header("X-Session-Id",sid);
        var reply=mvc.perform(enabled).andExpect(jsonPath("$.organization.state").value("ready"))
                .andExpect(jsonPath("$.organization.originalName").value("original.jpg"))
                .andExpect(jsonPath("$.organization.tags[0]").value("营业执照")).andExpect(openApi().isValid(validator)).andReturn();
        long inboxId=om.readTree(reply.getResponse().getContentAsString()).path("id").asLong();
        mvc.perform(enabled).andExpect(jsonPath("$.id").value(inboxId)).andExpect(openApi().isValid(validator));
        org.mockito.Mockito.verify(captureEngine,org.mockito.Mockito.times(1)).analyze(eq(user),any(),eq("original.jpg"),eq("image"),any());
        mvc.perform(get("/api/mobile/inbox").param("deviceId","organize-device").header("X-Session-Id",sid))
                .andExpect(openApi().isValid(validator)).andExpect(jsonPath("$[1].organization.state").value("ready"));
        mvc.perform(get("/api/mobile/inbox/"+inboxId+"/content").header("X-Session-Id",sid)).andExpect(content().bytes(bytes));
        mvc.perform(get("/api/mobile/media/status").param("clientMediaIds",id).header("X-Session-Id",sid))
                .andExpect(jsonPath("$[0].organization.archiveName").value("营业执照_AB123_示例公司-"+id.substring(0,8)+".jpg"))
                .andExpect(openApi().isValid(validator));
        String other=register("organize_other_"+System.nanoTime());
        mvc.perform(multipart("/api/mobile/media").file(new MockMultipartFile("file","original.jpg","image/jpeg",bytes))
                .param("deviceId","organize-device").param("projectKey","42").param("clientMediaId",java.util.UUID.randomUUID().toString())
                .param("fileName","original.jpg").param("mediaType","image").param("organize","true").header("X-Session-Id",other))
                .andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
        org.mockito.Mockito.verify(captureEngine,org.mockito.Mockito.times(1)).analyze(any(),any(),any(),any(),any());
    }

    @Test
    void zeroRetentionCaptureFailureTellsThePhoneWhyOnUploadInboxAndStatus() throws Exception {
        // dev-board#2377: the refusal text used to be swallowed (bare "failed"); the phone now gets it as notice
        String sid=register("organize_zdr_"+System.nanoTime());
        Long user=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        String id=java.util.UUID.randomUUID().toString();
        relayStore.replaceDirectory(user,"zdr-device","Device",List.of(new MobileRelayStoreService.DirEntry("42","Fixture")));
        when(captureEngine.analyze(eq(user),any(),eq("photo.jpg"),eq("image"),any())).thenReturn(
                new com.checkba.service.mobile.MobileCaptureOrganizationEngine.Result("failed","photo.jpg",List.of(),Map.of(),
                        com.checkba.service.mobile.MobileCaptureOrganizationEngine.REASON_ZERO_RETENTION_VISION));
        String notice=com.checkba.service.ai.ChatModelFactory.captureNoVisionNotice();
        mvc.perform(multipart("/api/mobile/media").file(new MockMultipartFile("file","photo.jpg","image/jpeg",new byte[]{9,8,7}))
                .param("deviceId","zdr-device").param("projectKey","42").param("clientMediaId",id)
                .param("fileName","photo.jpg").param("mediaType","image").param("organize","true").header("X-Session-Id",sid))
                .andExpect(jsonPath("$.organization.state").value("failed"))
                .andExpect(jsonPath("$.organization.fileName").value("photo.jpg"))
                .andExpect(jsonPath("$.organization.notice").value(notice)).andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/mobile/inbox").param("deviceId","zdr-device").header("X-Session-Id",sid))
                .andExpect(openApi().isValid(validator)).andExpect(jsonPath("$[?(@.organization)].organization.notice").value(notice));
        mvc.perform(get("/api/mobile/media/status").param("clientMediaIds",id).header("X-Session-Id",sid))
                .andExpect(jsonPath("$[0].organization.notice").value(notice)).andExpect(openApi().isValid(validator));
        // an ordinary failure stays without a notice
        String id2=java.util.UUID.randomUUID().toString();
        when(captureEngine.analyze(eq(user),any(),eq("other.jpg"),eq("image"),any())).thenReturn(
                new com.checkba.service.mobile.MobileCaptureOrganizationEngine.Result("failed","other.jpg",List.of(),Map.of()));
        mvc.perform(multipart("/api/mobile/media").file(new MockMultipartFile("file","other.jpg","image/jpeg",new byte[]{1,1,1}))
                .param("deviceId","zdr-device").param("projectKey","42").param("clientMediaId",id2)
                .param("fileName","other.jpg").param("mediaType","image").param("organize","true").header("X-Session-Id",sid))
                .andExpect(jsonPath("$.organization.state").value("failed"))
                .andExpect(jsonPath("$.organization.notice").doesNotExist()).andExpect(openApi().isValid(validator));
    }

    @Test
    void captureOrganizationConcurrentAndInterruptedAttemptsNeverBuyAnotherCall() throws Exception {
        String sid=register("organize_race_"+System.nanoTime());Long user=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        relayStore.replaceDirectory(user,"device","Device",List.of(new MobileRelayStoreService.DirEntry("42","Fixture")));
        String id=java.util.UUID.randomUUID().toString();
        var file=new MockMultipartFile("file","source.m4a","audio/mp4",new byte[]{1,2,3});
        var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        when(captureEngine.analyze(eq(user),any(),any(),any(),any())).thenAnswer(call->{
            entered.countDown();release.await(5,java.util.concurrent.TimeUnit.SECONDS);
            return new com.checkba.service.mobile.MobileCaptureOrganizationEngine.Result("failed","source.m4a",List.of(),Map.of());
        });
        var first=java.util.concurrent.CompletableFuture.supplyAsync(()->captureOrganization.prepare(user,"device","42",id,"source.m4a","audio",null,file,true));
        try {
            assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->captureOrganization.prepare(user,"device","42",id,"source.m4a","audio",null,file,false));
        } finally { release.countDown(); }
        org.junit.jupiter.api.Assertions.assertEquals("failed",first.get(5,java.util.concurrent.TimeUnit.SECONDS).get("state"));
        org.junit.jupiter.api.Assertions.assertEquals("failed",captureOrganization.prepare(user,"device","42",id,"source.m4a","audio",null,file,true).get("state"));
        var renamedRetry=captureOrganization.prepare(user,"device","42",id,"现场录音.m4a","audio",null,file,true);
        org.junit.jupiter.api.Assertions.assertEquals("source.m4a",renamedRetry.get("originalName"),"语言切换不是采集身份变化，保留首次原名");
        org.mockito.Mockito.verify(captureEngine,org.mockito.Mockito.times(1)).analyze(any(),any(),any(),any(),any());
        String interrupted=java.util.UUID.randomUUID().toString();
        var row=new com.checkba.model.entity.MobileCaptureOrganization();row.setUserId(user);row.setClientMediaId(interrupted);
        row.setDeviceId("device");row.setProjectKey("42");row.setOriginalName("source.m4a");row.setFileName("source.m4a");row.setMediaType("audio");row.setFileSize(3);
        row.setState("processing");row.setRuleVersion("2026-10-30");row.setStartedAt(LocalDateTime.now().minusMinutes(5));organizationRecords.saveAndFlush(row);
        org.junit.jupiter.api.Assertions.assertEquals("failed",captureOrganization.prepare(user,"device","42",interrupted,"source.m4a","audio",null,file,true).get("state"));
        org.mockito.Mockito.verify(captureEngine,org.mockito.Mockito.times(1)).analyze(any(),any(),any(),any(),any());
        // Legacy plugin mirroring does not acquire a decision row or impose new UUID/name/size rules.
        org.junit.jupiter.api.Assertions.assertNull(captureOrganization.prepare(user,"device","42","legacy-document-id","draft.docx","document",null,file,true));
    }

    @Test
    void organizedCloudAudioKeepsBytesAndAttachesExistingTagsAndOriginalName() throws Exception {
        String sid=register("organize_cloud_"+System.nanoTime());Long user=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        AccountBinding binding=new AccountBinding();binding.setUserId(user);binding.setExternalAccountId("organize-cloud-"+user);binding.setCreatedAt(LocalDateTime.now());accountBindingRepository.save(binding);
        when(billing.balance(anyString())).thenReturn(new MobileBillingClient.BalanceResult(0L,"CNY","paid",
                Map.of("active",true,"expiresAt","2030-01-01T00:00:00Z","cloudStorageBytes",3L*1024*1024*1024)));
        var project=mvc.perform(post("/api/projects").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                .content("{\"projectType\":\"BLANK\",\"name\":\"Organized cloud fixture\"}")).andReturn();
        long projectId=om.readTree(project.getResponse().getContentAsString()).path("id").asLong();
        String id=java.util.UUID.randomUUID().toString();byte[] bytes="original unmodified recording".getBytes(StandardCharsets.UTF_8);
        when(captureEngine.analyze(eq(user),any(),any(),eq("audio"),any())).thenReturn(new com.checkba.service.mobile.MobileCaptureOrganizationEngine.Result(
                "ready","设备交接_2026-10-30.m4a",List.of("录音","设备交接"),Map.of("coverage","audio_prefix_30s")));
        var upload=multipart("/api/mobile/media").file(new MockMultipartFile("file","recording.m4a","audio/mp4",bytes))
                .param("deviceId","cloud").param("projectKey",String.valueOf(projectId)).param("clientMediaId",id)
                .param("fileName","recording.m4a").param("mediaType","audio").param("organize","true").header("X-Session-Id",sid);
        var response=mvc.perform(upload).andExpect(jsonPath("$.organization.state").value("ready")).andExpect(openApi().isValid(validator)).andReturn();
        var body=om.readTree(response.getResponse().getContentAsString(StandardCharsets.UTF_8));long fileId=body.path("fileId").asLong();
        var archived=projectFiles.findById(fileId).orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals(archived.getName(),body.path("organization").path("archiveName").asText());
        org.junit.jupiter.api.Assertions.assertEquals("recording.m4a",om.readTree(archived.getMetaJson()).path("captureOrganization").path("originalName").asText());
        org.junit.jupiter.api.Assertions.assertEquals(2,fileTags.getTagsByFileId(fileId).size());
        mvc.perform(upload).andExpect(jsonPath("$.fileId").value(fileId));
        org.junit.jupiter.api.Assertions.assertEquals(2,fileTags.getTagsByFileId(fileId).size());
        mvc.perform(get("/api/mobile/catalog/"+body.path("projectUid").asText()+"/files/"+body.path("fileUid").asText()+"/content")
                .header("X-Session-Id",sid)).andExpect(content().bytes(bytes));
        org.mockito.Mockito.verify(captureEngine,org.mockito.Mockito.times(1)).analyze(any(),any(),any(),any(),any());
    }

    @Test
    void movingOrganizedCaptureCopiesFrozenMetadataWithoutAnotherPaidRequest() throws Exception {
        String sid=register("organize_move_"+System.nanoTime());Long user=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        relayStore.replaceDirectory(user,"source","Source",List.of(new MobileRelayStoreService.DirEntry("41","Source")));
        relayStore.replaceDirectory(user,"target","Target",List.of(new MobileRelayStoreService.DirEntry("42","Target")));
        byte[] bytes="organized move bytes".getBytes(StandardCharsets.UTF_8);
        String source=java.util.UUID.randomUUID().toString(),target=java.util.UUID.randomUUID().toString();
        var file=new MockMultipartFile("file","source.jpg","image/jpeg",bytes);
        when(captureEngine.analyze(eq(user),any(),any(),any(),any())).thenReturn(new com.checkba.service.mobile.MobileCaptureOrganizationEngine.Result(
                "ready","现场照片_设备.jpg",List.of("现场照片"),Map.of("coverage","image")));
        var organized=captureOrganization.prepare(user,"source","41",source,"source.jpg","image",null,file,true);
        relayStore.storeMedia(user,"source","41",source,String.valueOf(organized.get("fileName")),"image",LocalDateTime.now(),bytes.length,new java.io.ByteArrayInputStream(bytes));
        String sha=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        mediaMoves.register(user,new com.checkba.service.mobile.MobileMediaMoveService.Request(java.util.UUID.randomUUID().toString(),
                source,target,"source","41","target","42",sha,bytes.length));
        var upload=multipart("/api/mobile/media").file(file).param("deviceId","target").param("projectKey","42").param("clientMediaId",target)
                .param("fileName","Site photo.jpg").param("mediaType","image").param("organize","false").header("X-Session-Id",sid);
        mvc.perform(upload).andExpect(jsonPath("$.organization.state").value("ready"))
                .andExpect(jsonPath("$.organization.originalName").value("source.jpg"))
                .andExpect(jsonPath("$.organization.tags[0]").value("现场照片"))
                .andExpect(jsonPath("$.organization.archiveName").value("现场照片_设备-"+target.substring(0,8)+".jpg"))
                .andExpect(openApi().isValid(validator));
        mvc.perform(upload).andExpect(jsonPath("$.organization.state").value("ready"));
        org.mockito.Mockito.verify(captureEngine,org.mockito.Mockito.times(1)).analyze(any(),any(),any(),any(),any());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->captureOrganization.prepare(user,"target","42",target,
                "Site photo.jpg","image",null,new MockMultipartFile("file","source.jpg","image/jpeg",new byte[bytes.length]),false));
    }

    @Test
    void archiveMovesRequireVerifiedTargetThenOriginalAckAndFenceRetries() throws Exception {
        String sid=register("move_contract_"+System.nanoTime());
        Long user=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        mvc.perform(get("/api/auth/me").header("X-Session-Id",sid)).andExpect(jsonPath("$.data.id").value(user)).andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/auth/me")).andExpect(jsonPath("$.code").value(4010)).andExpect(openApi().isValid(validator));
        String source=java.util.UUID.randomUUID().toString(), target=java.util.UUID.randomUUID().toString(), id=java.util.UUID.randomUUID().toString();
        byte[] bytes="move capture bytes".getBytes(StandardCharsets.UTF_8);
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        relayStore.replaceDirectory(user,"source-device","Source",List.of(new MobileRelayStoreService.DirEntry("1","Source")));
        relayStore.replaceDirectory(user,"target-device","Target",List.of(new MobileRelayStoreService.DirEntry("2","Target")));
        var original=relayStore.storeMedia(user,"source-device","1",source,"capture.jpg","image",LocalDateTime.now(),bytes.length,new java.io.ByteArrayInputStream(bytes));
        var request=new com.checkba.service.mobile.MobileMediaMoveService.Request(id,source,target,"source-device","1","target-device","2",hash,bytes.length);
        String endpoint="/api/mobile/media/moves";
        mvc.perform(post(endpoint).header("X-Session-Id",sid).contentType(APPLICATION_JSON).content(om.writeValueAsString(request)))
                .andExpect(jsonPath("$.data.status").value("WAITING_TARGET")).andExpect(openApi().isValid(validator));
        mvc.perform(post(endpoint).header("X-Session-Id",sid).contentType(APPLICATION_JSON).content(om.writeValueAsString(request)))
                .andExpect(jsonPath("$.data.requestId").value(id)).andExpect(openApi().isValid(validator));
        var hijacked=new com.checkba.service.mobile.MobileMediaMoveService.Request(id,source,java.util.UUID.randomUUID().toString(),"source-device","1","target-device","2",hash,bytes.length);
        mvc.perform(post(endpoint).header("X-Session-Id",sid).contentType(APPLICATION_JSON).content(om.writeValueAsString(hijacked)))
                .andExpect(jsonPath("$.code").value(1)).andExpect(jsonPath("$.kind").doesNotExist()).andExpect(openApi().isValid(validator));
        mvc.perform(get(endpoint+"/"+id).header("X-Session-Id",sid)).andExpect(jsonPath("$.data.status").value("WAITING_TARGET")).andExpect(openApi().isValid(validator));
        mvc.perform(get(endpoint+"/commands").header("X-Session-Id",sid).param("deviceId","source-device"))
                .andExpect(jsonPath("$.commands").isEmpty()).andExpect(openApi().isValid(validator));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->relayStore.storeMedia(user,"other-device","2",target,"capture.jpg","image",LocalDateTime.now(),bytes.length,new java.io.ByteArrayInputStream(bytes)));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,()->relayStore.storeMedia(user,"target-device","2",target,"capture.jpg","image",LocalDateTime.now(),bytes.length,new java.io.ByteArrayInputStream(new byte[bytes.length])));
        assertTrue(mediaInboxRepository.findByUserIdAndClientMediaId(user,target).isEmpty());
        assertFalse(java.nio.file.Files.exists(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"),"mobile-api-contract-store","mobile-relay",user.toString(),target)),
                "Hash rejection must remove unaccounted staging bytes");
        var uploaded=relayStore.storeMedia(user,"target-device","2",target,"capture.jpg","image",LocalDateTime.now(),bytes.length,new java.io.ByteArrayInputStream(bytes));
        relayStore.ack(user,uploaded.getId());
        mvc.perform(get(endpoint+"/commands").header("X-Session-Id",sid).param("deviceId","target-device"))
                .andExpect(jsonPath("$.commands[0].action").value("VERIFY_TARGET")).andExpect(openApi().isValid(validator));
        var verify=mediaMoves.commands(user,"target-device").get(0);
        String fileUid=java.util.UUID.randomUUID().toString();
        var verified=new com.checkba.service.mobile.MobileMediaMoveService.Result(verify.commandId(),"target-device","VERIFY_TARGET",true,hash,8L,fileUid,null);
        mvc.perform(post(endpoint+"/"+id+"/result").header("X-Session-Id",sid).contentType(APPLICATION_JSON).content(om.writeValueAsString(verified)))
                .andExpect(jsonPath("$.data.status").value("WAITING_SOURCE")).andExpect(openApi().isValid(validator));
        var chained=new com.checkba.service.mobile.MobileMediaMoveService.Request(java.util.UUID.randomUUID().toString(),target,
                java.util.UUID.randomUUID().toString(),"target-device","2","source-device","1",hash,bytes.length);
        org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.mobile.MobileMediaMoveService.NotRegistered.class,()->mediaMoves.register(user,chained),
                "An in-flight destination cannot become another move's source");
        assertTrue(mediaMoves.commands(user,"source-device").isEmpty(),"Pending original must land and ACK before removal");
        relayStore.ack(user,original.getId());
        var remove=mediaMoves.commands(user,"source-device").get(0);
        var failed=new com.checkba.service.mobile.MobileMediaMoveService.Result(remove.commandId(),"source-device","REMOVE_SOURCE",false,null,null,null,"disk unavailable");
        mediaMoves.result(user,id,failed);
        mvc.perform(post(endpoint+"/"+id+"/retry").header("X-Session-Id",sid)).andExpect(jsonPath("$.data.status").value("WAITING_TARGET")).andExpect(openApi().isValid(validator));
        org.junit.jupiter.api.Assertions.assertEquals("WAITING_TARGET",mediaMoves.result(user,id,verified).status(),"Old verification nonce cannot authorize removal after retry");
        verify=mediaMoves.commands(user,"target-device").get(0);
        mediaMoves.result(user,id,new com.checkba.service.mobile.MobileMediaMoveService.Result(verify.commandId(),"target-device","VERIFY_TARGET",true,hash,8L,fileUid,null));
        remove=mediaMoves.commands(user,"source-device").get(0);
        var removed=new com.checkba.service.mobile.MobileMediaMoveService.Result(remove.commandId(),"source-device","REMOVE_SOURCE",true,hash,9L,java.util.UUID.randomUUID().toString(),null);
        mediaMoves.result(user,id,removed);
        org.junit.jupiter.api.Assertions.assertEquals("DONE",mediaMoves.result(user,id,failed).status(),"Late failure cannot regress DONE");
        org.junit.jupiter.api.Assertions.assertEquals("DONE",mediaMoves.retry(user,id).status());
        org.junit.jupiter.api.Assertions.assertEquals("WAITING_TARGET",mediaMoves.register(user,chained).status(),"A completed move's target can be moved again");
        String stranger=register("move_other_"+System.nanoTime());
        mvc.perform(get(endpoint+"/"+id).header("X-Session-Id",stranger)).andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
        // Durable ACK identity prevents resurrecting a moved capture after inbox TTL cleanup.
        mediaInboxRepository.deleteById(uploaded.getId());
        var replay=relayStore.storeMedia(user,"target-device","2",target,"capture.jpg","image",LocalDateTime.now(),bytes.length,new java.io.ByteArrayInputStream(bytes));
        org.junit.jupiter.api.Assertions.assertEquals(uploaded.getId(),replay.getId());assertTrue(mediaInboxRepository.findByUserIdAndClientMediaId(user,target).isEmpty());
        mvc.perform(get("/api/mobile/media/status").header("X-Session-Id",sid).param("clientMediaIds",target))
                .andExpect(jsonPath("$[0].delivered").value(true)).andExpect(jsonPath("$[0].waitingSeconds").value(0)).andExpect(openApi().isValid(validator));
    }

    @Test
    void moveRegistrationSerializesSourcesAndRejectsUnknownOrAmbiguousLegacyReceipts() throws Exception {
        String sid=register("move_registration_"+System.nanoTime());Long user=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        relayStore.replaceDirectory(user,"target","Target",List.of(new MobileRelayStoreService.DirEntry("2","Target")));
        String source=java.util.UUID.randomUUID().toString(); byte[] bytes={1,2,3};
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        java.util.function.Supplier<com.checkba.service.mobile.MobileMediaMoveService.Request> request=()->new com.checkba.service.mobile.MobileMediaMoveService.Request(
                java.util.UUID.randomUUID().toString(),source,java.util.UUID.randomUUID().toString(),"source","1","target","2",hash,3);
        mvc.perform(post("/api/mobile/media/moves").header("X-Session-Id",sid).contentType(APPLICATION_JSON).content(om.writeValueAsString(request.get())))
                .andExpect(jsonPath("$.kind").value("MOVE_NOT_REGISTERED")).andExpect(openApi().isValid(validator));
        LocalDateTime captured=LocalDateTime.of(2026,10,29,12,0);
        var original=relayStore.storeMedia(user,"source","1",source,"same.jpg","image",captured,3,new java.io.ByteArrayInputStream(bytes));
        java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch start=new java.util.concurrent.CountDownLatch(1);
        try {
            java.util.concurrent.Callable<Boolean> attempt=()->{start.await();try{mediaMoves.register(user,request.get());return true;}
                catch(com.checkba.service.mobile.MobileMediaMoveService.NotRegistered rejected){return false;}};
            var first=pool.submit(attempt);var second=pool.submit(attempt);start.countDown();
            org.junit.jupiter.api.Assertions.assertNotEquals(first.get(10,java.util.concurrent.TimeUnit.SECONDS),second.get(10,java.util.concurrent.TimeUnit.SECONDS));
        } finally {pool.shutdownNow();}
        var move=mediaMoveRepository.findByUserIdAndSourceClientMediaId(user,source).orElseThrow();
        move.setStatus("WAITING_SOURCE");move.setCommandExpiresAt(0L);mediaMoveRepository.saveAndFlush(move);
        org.junit.jupiter.api.Assertions.assertEquals("WAITING_TARGET",mediaMoves.get(user,move.getRequestId()).status());
        // Two complete UUIDs with the same historical eight-character marker are not one identity.
        String freshSource=java.util.UUID.randomUUID().toString();
        relayStore.storeMedia(user,"source","1",freshSource,"another.jpg","image",captured,3,new java.io.ByteArrayInputStream(bytes));
        var reusedTarget=new com.checkba.service.mobile.MobileMediaMoveService.Request(java.util.UUID.randomUUID().toString(),freshSource,move.getTargetClientMediaId(),"source","1","target","2",hash,3);
        org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.mobile.MobileMediaMoveService.NotRegistered.class,()->mediaMoves.register(user,reusedTarget));
        var caseAlias=new com.checkba.service.mobile.MobileMediaMoveService.Request(java.util.UUID.randomUUID().toString(),freshSource,freshSource.toUpperCase(java.util.Locale.ROOT),"source","1","target","2",hash,3);
        org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.mobile.MobileMediaMoveService.NotRegistered.class,()->mediaMoves.register(user,caseAlias),"UUID case changes do not create a new transfer identity");
        String collision=source.substring(0,8)+"-0000-4000-8000-000000000001";
        relayStore.storeMedia(user,"source","1",collision,"same.jpg","image",captured,3,new java.io.ByteArrayInputStream(bytes));
        var ambiguous=new com.checkba.service.mobile.MobileMediaMoveService.Request(java.util.UUID.randomUUID().toString(),collision,java.util.UUID.randomUUID().toString(),"source","1","target","2",hash,3);
        org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.mobile.MobileMediaMoveService.NotRegistered.class,()->mediaMoves.register(user,ambiguous));
        var sameProject=new com.checkba.service.mobile.MobileMediaMoveService.Request(java.util.UUID.randomUUID().toString(),collision,java.util.UUID.randomUUID().toString(),"source","1","source","1",hash,3);
        org.junit.jupiter.api.Assertions.assertThrows(com.checkba.service.mobile.MobileMediaMoveService.NotRegistered.class,()->mediaMoves.register(user,sameProject));
    }

    @Autowired private com.checkba.repository.ProjectFileRepository moveFiles;
    @Autowired private com.checkba.repository.MobileCaptureRemovalRepository moveRemovals;
    @Autowired private com.checkba.storage.StorageServiceFactory moveStorage;

    @Test
    void cloudArchiveMovePersistsRemovalTombstoneAndRemovesActualOriginal() throws Exception {
        String sid=register("cloud_move_"+System.nanoTime());Long user=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        AccountBinding binding=new AccountBinding();binding.setUserId(user);binding.setExternalAccountId("move-account-"+user);
        binding.setCreatedAt(LocalDateTime.now());accountBindingRepository.save(binding);
        when(billing.balance(anyString())).thenReturn(new MobileBillingClient.BalanceResult(0L,"CNY","paid",
                Map.of("active",true,"expiresAt","2030-01-01T00:00:00Z","cloudStorageBytes",3L*1024*1024*1024)));
        long[] projectIds=new long[2];
        for(int i=0;i<2;i++) {
            var response=mvc.perform(post("/api/projects").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                    .content("{\"projectType\":\"BLANK\",\"name\":\"Move fixture "+i+"\"}")).andReturn();
            projectIds[i]=om.readTree(response.getResponse().getContentAsString()).path("id").asLong();assertTrue(projectIds[i]>0);
        }
        byte[] bytes="a cloud original".getBytes(StandardCharsets.UTF_8);
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        String source=java.util.UUID.randomUUID().toString(),target=java.util.UUID.randomUUID().toString(),id=java.util.UUID.randomUUID().toString();
        var sourceUpload=mvc.perform(multipart("/api/mobile/media").file(new MockMultipartFile("file","photo.jpg","image/jpeg",bytes))
                .param("deviceId","cloud").param("projectKey",Long.toString(projectIds[0])).param("clientMediaId",source)
                .param("fileName","photo.jpg").param("mediaType","image").header("X-Session-Id",sid))
                .andExpect(jsonPath("$.delivered").value(true)).andReturn();
        long sourceFileId=om.readTree(sourceUpload.getResponse().getContentAsString()).path("fileId").asLong();
        String originalPath=moveFiles.findById(sourceFileId).orElseThrow().getFilePath();
        mediaMoves.register(user,new com.checkba.service.mobile.MobileMediaMoveService.Request(id,source,target,"cloud",Long.toString(projectIds[0]),"cloud",Long.toString(projectIds[1]),hash,bytes.length));
        org.junit.jupiter.api.Assertions.assertEquals("WAITING_TARGET",mediaMoves.get(user,id).status());
        assertTrue(moveStorage.getStorageService().exists(originalPath));
        var targetUpload=mvc.perform(multipart("/api/mobile/media").file(new MockMultipartFile("file","photo.jpg","image/jpeg",bytes))
                .param("deviceId","cloud").param("projectKey",Long.toString(projectIds[1])).param("clientMediaId",target)
                .param("fileName","photo.jpg").param("mediaType","image").header("X-Session-Id",sid))
                .andExpect(jsonPath("$.delivered").value(true)).andReturn();
        long targetFileId=om.readTree(targetUpload.getResponse().getContentAsString()).path("fileId").asLong();
        var command=mediaMoves.commands(user,"cloud").get(0);
        var wrongId=new com.checkba.service.mobile.MobileMediaMoveService.Result(command.commandId(),"cloud","VERIFY_TARGET",true,hash,targetFileId+1000,command.fileUid(),null);
        var wrongUid=new com.checkba.service.mobile.MobileMediaMoveService.Result(command.commandId(),"cloud","VERIFY_TARGET",true,hash,targetFileId,java.util.UUID.randomUUID().toString(),null);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->mediaMoves.result(user,id,wrongId));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->mediaMoves.result(user,id,wrongUid));
        assertTrue(moveStorage.getStorageService().exists(originalPath));
        org.junit.jupiter.api.Assertions.assertEquals("DONE",mediaMoves.get(user,id).status());
        assertFalse(moveStorage.getStorageService().exists(originalPath));assertTrue(moveFiles.findById(sourceFileId).isEmpty());
        String targetPath=moveFiles.findById(targetFileId).orElseThrow().getFilePath();
        try(var in=moveStorage.getStorageService().load(targetPath).getInputStream()) {org.junit.jupiter.api.Assertions.assertArrayEquals(bytes,in.readAllBytes());}
        var tombstone=moveRemovals.findByAccountScopeAndRequestId("cloud:"+user,id).orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals("DONE",tombstone.getState());assertFalse(moveStorage.getStorageService().exists(tombstone.getQuarantinePath()));
        moveStorage.getStorageService().save(originalPath,new java.io.ByteArrayInputStream("replacement".getBytes(StandardCharsets.UTF_8)));
        org.junit.jupiter.api.Assertions.assertEquals("DONE",mediaMoves.get(user,id).status());
        assertTrue(moveStorage.getStorageService().exists(originalPath),"A repeated completed request must not delete later same-path bytes");
    }

    @Test
    void passwordBridgeAndRestrictedChallengeMatchSpec() throws Exception {
        String sid = register("password_bridge_" + System.nanoTime());
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sid);
        when(accountBridge.loginWithPassword("13800138000", "password-fixture", "127.0.0.1"))
                .thenReturn(new com.checkba.service.account.AwdkLoginService.BridgeSession(
                        "awdt_contract_fixture", userId, "fixture", "Fixture", 1L));
        mvc.perform(post("/api/auth/account-login").contentType(APPLICATION_JSON)
                        .content("{\"account\":\"13800138000\",\"password\":\"password-fixture\"}"))
                .andExpect(status().isOk()).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.sessionId").value("awdt_contract_fixture"))
                .andExpect(jsonPath("$.data.user.id").value(userId));
        when(accountBridge.loginWithPhone("13800138000", "123456", "127.0.0.1"))
                .thenThrow(new com.checkba.service.account.PasswordSetupRequired(Map.of(
                        "passwordSetupRequired", true, "setupToken", "restricted-contract-fixture",
                        "account", "13800138000", "expiresAt", 123456789L)));
        mvc.perform(post("/api/auth/account-login").contentType(APPLICATION_JSON)
                        .content("{\"phone\":\"13800138000\",\"code\":\"123456\"}"))
                .andExpect(status().isOk()).andExpect(openApi().isValid(validator))
                .andExpect(jsonPath("$.data.passwordSetupRequired").value(true))
                .andExpect(jsonPath("$.data.token").doesNotExist());
    }

    @BeforeAll
    static void loadSpec() throws Exception {
        String spec = new String(
                MobileApiContractTest.class.getResourceAsStream("/openapi/mobile-v1.yaml").readAllBytes(),
                StandardCharsets.UTF_8);
        validator = OpenApiInteractionValidator.createForInlineApiSpecification(spec)
                .withLevelResolver(LevelResolver.create()
                        .withLevel("validation.request", ValidationReport.Level.IGNORE)
                        // 唯一不放过的请求级判定：**YAML 里根本没有这条路径**。
                        // 它被一起 IGNORE 掉时，校验器找不到 operation 就连响应也不校了——
                        // 于是「给新端点加了契约用例」会绿得毫无意义（实测：把
                        // /recharge/confirm 从 YAML 里改个名，本类照样全绿）。
                        .withLevel("validation.request.path.missing", ValidationReport.Level.ERROR)
                        .build())
                .build();
    }

    private static final java.util.concurrent.atomic.AtomicInteger registrationIp=new java.util.concurrent.atomic.AtomicInteger(1);

    private String register(String username) throws Exception {
        String body = om.writeValueAsString(Map.of(
                "username", username, "password", "pw123456", "displayName", username));
        // Each fixture represents an independent client; API contract volume must not trip signup throttling.
        MvcResult r = mvc.perform(post("/api/auth/register").contentType(APPLICATION_JSON).content(body)
                .with(request->{request.setRemoteAddr("192.0.2."+registrationIp.getAndIncrement());return request;}))
                .andExpect(status().isOk()).andReturn();
        JsonNode json = om.readTree(r.getResponse().getContentAsString());
        String sid = json.path("data").path("sessionId").asText();
        assertFalse(sid.isEmpty(), "注册应返回 sessionId：" + r.getResponse().getContentAsString());
        return sid;
    }

    @Test
    void unifiedCatalogAndCloudCaptureMatchSpecAndPreserveBytes() throws Exception {
        String sid = register("catalog_" + System.nanoTime());
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sid);
        AccountBinding binding = new AccountBinding(); binding.setUserId(userId);
        binding.setExternalAccountId("catalog-account-" + userId); binding.setCreatedAt(LocalDateTime.now());
        accountBindingRepository.save(binding);
        when(billing.balance(anyString())).thenReturn(new MobileBillingClient.BalanceResult(0L, "CNY", "paid",
                Map.of("active", true, "expiresAt", "2030-01-01T00:00:00Z", "cloudStorageBytes", 3L*1024*1024*1024)));
        MvcResult created = mvc.perform(post("/api/projects").header("X-Session-Id", sid).contentType(APPLICATION_JSON)
                .content("{\"projectType\":\"BLANK\",\"name\":\"Catalogue fixture\"}"))
                .andExpect(status().isOk()).andReturn();
        long projectId = om.readTree(created.getResponse().getContentAsString()).path("id").asLong();
        assertTrue(projectId > 0, created.getResponse().getContentAsString());
        MvcResult catalog = mvc.perform(get("/api/mobile/catalog").header("X-Session-Id", sid))
                .andExpect(status().isOk()).andExpect(openApi().isValid(validator)).andReturn();
        String uid = om.readTree(catalog.getResponse().getContentAsString()).get(0).path("projectUid").asText();
        byte[] bytes = "original audio bytes".getBytes(StandardCharsets.UTF_8);
        String clientId = java.util.UUID.randomUUID().toString();
        var upload = multipart("/api/mobile/media").file(new MockMultipartFile("file", "memo.m4a", "audio/mp4", bytes))
                .param("deviceId", "cloud").param("projectKey", Long.toString(projectId))
                .param("clientMediaId", clientId).param("fileName", "memo.m4a").param("mediaType", "audio").header("X-Session-Id", sid);
        MvcResult receipt = mvc.perform(upload).andExpect(status().isOk()).andExpect(jsonPath("$.delivered").value(true))
                .andExpect(openApi().isValid(validator)).andReturn();
        String fileUid = om.readTree(receipt.getResponse().getContentAsString()).path("fileUid").asText();
        mvc.perform(upload).andExpect(jsonPath("$.fileUid").value(fileUid)).andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/mobile/catalog/" + uid + "/files").header("X-Session-Id", sid))
                .andExpect(jsonPath("$.count").value(3)).andExpect(jsonPath("$.files[0].source").value("cloud"))
                .andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/mobile/catalog/" + uid + "/files/" + fileUid + "/content").header("X-Session-Id", sid))
                .andExpect(content().contentType("application/octet-stream")).andExpect(content().bytes(bytes))
                .andExpect(header().longValue("Content-Length", bytes.length)).andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/mobile/media/status").param("clientMediaIds", clientId).header("X-Session-Id", sid))
                .andExpect(jsonPath("$[0].delivered").value(true)).andExpect(jsonPath("$[0].fileUid").value(fileUid))
                .andExpect(jsonPath("$[0].projectUid").value(uid)).andExpect(openApi().isValid(validator));
        String other = register("catalog_other_" + System.nanoTime());
        mvc.perform(get("/api/mobile/catalog/" + uid + "/files/" + fileUid + "/content").header("X-Session-Id", other))
                .andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
    }

    @Test
    void desktopCatalogLocationCarriesTruncatedSignalAndMatchesSpec() throws Exception {
        // dev-board#2270 (Option A): >1000 entries on one device are truncated to 1000 rows.
        // Even when two rows share a projectUid so the merged catalog has <1000 projects,
        // every desktop location from that device carries truncated:true and matches mobile-v1.yaml.
        String sid = register("catalog_trunc_" + System.nanoTime());
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sid);
        String sharedUid = java.util.UUID.randomUUID().toString();
        List<MobileRelayStoreService.DirEntry> entries = new java.util.ArrayList<>(1005);
        entries.add(new MobileRelayStoreService.DirEntry("0", "Shared 0", sharedUid, null));
        entries.add(new MobileRelayStoreService.DirEntry("1", "Shared 1", sharedUid, null));
        for (int i = 2; i < 1005; i++) {
            entries.add(new MobileRelayStoreService.DirEntry(String.valueOf(i), "Project " + i));
        }
        MobileRelayStoreService.DirectoryReplaceResult replaced =
                relayStore.replaceDirectory(userId, "trunc-dev", "Work Mac", entries);
        assertTrue(replaced.truncated());

        MvcResult truncatedCatalog = mvc.perform(get("/api/mobile/catalog").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(openApi().isValid(validator))
                .andReturn();
        JsonNode arr = om.readTree(truncatedCatalog.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertTrue(arr.isArray());
        assertTrue(arr.size() < 1000, "Merged catalog has 999 entries (<1000) because 2 share a projectUid, actual=" + arr.size());
        int desktopLocationsChecked = 0;
        for (JsonNode project : arr) {
            for (JsonNode loc : project.path("locations")) {
                if ("desktop".equals(loc.path("kind").asText()) && "trunc-dev".equals(loc.path("deviceId").asText())) {
                    assertTrue(loc.path("truncated").asBoolean(false),
                            "Truncated desktop location must carry truncated:true: " + loc);
                    desktopLocationsChecked++;
                }
            }
        }
        org.junit.jupiter.api.Assertions.assertEquals(1000, desktopLocationsChecked);

        // Once the device pushes a non-truncated directory (<=1000), truncated disappears and contract stays valid.
        relayStore.replaceDirectory(userId, "trunc-dev", "Work Mac", List.of(
                new MobileRelayStoreService.DirEntry("10", "Small Project")));
        MvcResult fullCatalog = mvc.perform(get("/api/mobile/catalog").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(openApi().isValid(validator))
                .andReturn();
        JsonNode fullArr = om.readTree(fullCatalog.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertFalse(fullArr.get(0).path("locations").get(0).has("truncated"));
    }

    @Test
    void backupConsentPreviewAndFolderContractPreserveBytesAndDenyByDefault() throws Exception {
        String sid=register("backup_"+System.nanoTime());
        Long userId=com.checkba.controller.AuthController.getUserIdFromSession(sid);
        AccountBinding binding=new AccountBinding();binding.setUserId(userId);binding.setExternalAccountId("backup-"+userId);
        binding.setCreatedAt(LocalDateTime.now());accountBindingRepository.save(binding);
        when(billing.balance(anyString())).thenReturn(new MobileBillingClient.BalanceResult(0L,"CNY","paid",
                Map.of("active",true,"expiresAt","2030-01-01T00:00:00Z","cloudStorageBytes",3L*1024*1024*1024)));
        mvc.perform(get("/api/mobile/backup-consent").header("X-Session-Id",sid))
                .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.decided").value(false))
                .andExpect(openApi().isValid(validator));
        String uid=java.util.UUID.randomUUID().toString(), fileUid=java.util.UUID.randomUUID().toString();
        mvc.perform(put("/api/mobile/projects").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                .content(om.writeValueAsString(Map.of("deviceId","backup-device","projects",List.of(Map.of("key","42","name","Backup fixture","projectUid",uid))))))
                .andExpect(jsonPath("$.code").value(0));
        byte[] bytes="persistent sample".getBytes(StandardCharsets.UTF_8);
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        var upload=multipart("/api/mobile/backup/files").file(new MockMultipartFile("file","sample.pdf","application/pdf",bytes))
                .param("deviceId","backup-device").param("projectKey","42").param("fileId","2").param("uid",fileUid)
                .param("name","sample.pdf").param("path","folder/sample.pdf").param("parentId","1").param("sha256",hash)
                .header("X-Session-Id",sid).with(request -> {request.setMethod("PUT");return request;});
        mvc.perform(upload).andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
        mvc.perform(put("/api/mobile/backup-consent").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                .content("{\"enabled\":true,\"consentVersion\":\"old\"}"))
                .andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
        mvc.perform(put("/api/mobile/backup-consent").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                .content("{\"enabled\":true,\"consentVersion\":\"2026-10-11\"}"))
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.decided").value(true)).andExpect(openApi().isValid(validator));
        mvc.perform(upload).andExpect(jsonPath("$.sha256").value(hash)).andExpect(jsonPath("$.source").value("backup"))
                .andExpect(openApi().isValid(validator));
        var corrupt=multipart("/api/mobile/backup/files").file(new MockMultipartFile("file","corrupt.pdf","application/pdf",bytes))
                .param("deviceId","backup-device").param("projectKey","42").param("fileId","bad").param("uid",java.util.UUID.randomUUID().toString())
                .param("name","corrupt.pdf").param("path","corrupt.pdf").param("sha256","0".repeat(64))
                .header("X-Session-Id",sid).with(request -> {request.setMethod("PUT");return request;});
        mvc.perform(corrupt).andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
        org.junit.jupiter.api.Assertions.assertEquals(1,backupRepository.findByUserId(userId).size(),"Invalid bytes leave no live or orphan backup");
        var entries=List.of(Map.of("id","1","name","folder","path","folder","isFolder",true,"size",0),
                Map.of("id","2","uid",fileUid,"name","sample.pdf","path","folder/sample.pdf","parentId","1","isFolder",false,"size",bytes.length),
                Map.of("id","3","name","unsupported.zip","path","unsupported.zip","isFolder",false,"size",2));
        mvc.perform(put("/api/mobile/backup/manifest").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                .content(om.writeValueAsString(Map.of("deviceId","backup-device","projectKey","42","files",entries,"totalCount",3))))
                .andExpect(jsonPath("$.code").value(0)).andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/mobile/catalog/"+uid+"/files").header("X-Session-Id",sid))
                .andExpect(jsonPath("$.files[0].isFolder").value(true)).andExpect(jsonPath("$.files[1].parentId").value("1"))
                .andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/mobile/backup/files").param("deviceId","backup-device").header("X-Session-Id",sid))
                .andExpect(jsonPath("$.files[0].sha256").value(hash)).andExpect(jsonPath("$.files[0].backedUpAt").isNumber()).andExpect(openApi().isValid(validator));
        mvc.perform(post("/api/mobile/preview/pull").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                .content(om.writeValueAsString(Map.of("deviceId","backup-device","projectKey","42","remoteFileId","3","requestId",java.util.UUID.randomUUID().toString()))))
                .andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
        String contentPath="/api/mobile/preview/catalog/"+uid+"/files/"+fileUid+"/content";
        mvc.perform(get(contentPath).header("X-Session-Id",sid)).andExpect(content().bytes(bytes))
                .andExpect(header().longValue("Content-Length",bytes.length)).andExpect(openApi().isValid(validator));
        when(billing.balance(anyString())).thenReturn(new MobileBillingClient.BalanceResult(0L,"CNY","free",Map.of()));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(mobileBillingService,"invalidateBalance",userId);
        // dev-board#2265: without a plan the stored copy still opens; a changed file is refused with the cloud space notice.
        mvc.perform(get("/api/mobile/backup-consent").header("X-Session-Id",sid)).andExpect(jsonPath("$.subscriptionActive").value(false))
                .andExpect(jsonPath("$.cloudAccess.canRead").value(true)).andExpect(jsonPath("$.cloudAccess.canWrite").value(false)).andExpect(openApi().isValid(validator));
        // A desktop released before this reply shows the wrong notice for any cloudAccess: it keeps its old reply.
        mvc.perform(get("/api/mobile/backup-consent").header("X-Session-Id",sid).header("User-Agent","Java-http-client/21.0.5"))
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.cloudAccess").doesNotExist()).andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/mobile/backup-consent").param("backupRead","1").header("X-Session-Id",sid).header("User-Agent","Java-http-client/21.0.5"))
                .andExpect(jsonPath("$.cloudAccess.canRead").value(true)).andExpect(openApi().isValid(validator));
        mvc.perform(get(contentPath).header("X-Session-Id",sid)).andExpect(content().bytes(bytes)).andExpect(openApi().isValid(validator));
        byte[] edited="%PDF-edited".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        mvc.perform(multipart("/api/mobile/backup/files").file(new MockMultipartFile("file","sample.pdf","application/pdf",edited))
                .param("deviceId","backup-device").param("projectKey","42").param("fileId","2").param("uid",fileUid)
                .param("name","sample.pdf").param("path","folder/sample.pdf").param("sha256",java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(edited)))
                .header("X-Session-Id",sid).with(request -> {request.setMethod("PUT");return request;}))
                .andExpect(jsonPath("$.code").value(1)).andExpect(jsonPath("$.reason").value("NO_CLOUD_SPACE"))
                .andExpect(jsonPath("$.message").value(com.checkba.service.mobile.CloudBillingText.get("storageLimit"))).andExpect(openApi().isValid(validator));
        mvc.perform(get(contentPath).header("X-Session-Id",sid)).andExpect(content().bytes(bytes));
        mvc.perform(put("/api/mobile/backup-consent").header("X-Session-Id",sid).contentType(APPLICATION_JSON)
                .content("{\"enabled\":false,\"consentVersion\":\"2026-10-11\"}"))
                .andExpect(jsonPath("$.enabled").value(false)).andExpect(jsonPath("$.cleanupPending").value(true)).andExpect(openApi().isValid(validator));
        backupService.cleanDeleted();
        assertTrue(backupRepository.findByUserId(userId).isEmpty());
        mvc.perform(get(contentPath).header("X-Session-Id",sid)).andExpect(jsonPath("$.code").value(1));
    }

    @Test
    void handsetEndpointsMatchSpec() throws Exception {
        String sid = register("contract_" + System.nanoTime());
        String mediaId = "0a1b2c3d-2222-4333-8444-555566667777";

        // 未登录信封也在契约里
        mvc.perform(get("/api/mobile/projects"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(4010))
                .andExpect(openApi().isValid(validator));

        // 桌面推目录，让 GET /projects 有内容
        mvc.perform(put("/api/mobile/projects").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"deviceId":"dev-c","deviceName":"Mac","projects":[{"key":"1","name":"契约项目"}]}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        mvc.perform(get("/api/mobile/projects").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key").value("1"))
                .andExpect(openApi().isValid(validator));

        MockMultipartFile file = new MockMultipartFile(
                "file", "现场影像-20260902-170000-0a1b.jpg", "application/octet-stream", "JPEG".getBytes());
        mvc.perform(multipart("/api/mobile/media").file(file)
                        .param("deviceId", "dev-c").param("projectKey", "1")
                        .param("clientMediaId", mediaId)
                        .param("fileName", "现场影像-20260902-170000-0a1b.jpg")
                        .param("mediaType", "image")
                        .param("capturedAt", "2026-09-02T17:00:00Z")
                        .header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(openApi().isValid(validator));

        mvc.perform(get("/api/mobile/media/status").param("clientMediaIds", mediaId)
                        .header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].clientMediaId").value(mediaId))
                .andExpect(openApi().isValid(validator));

        mvc.perform(get("/api/mobile/media/usage").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.quotaBytes").isNumber())
                .andExpect(openApi().isValid(validator));
    }

    @Test
    void transferEndpointsMatchSpec() throws Exception {
        String sid = register("contract_transfer_" + System.nanoTime());
        Long userId = om.readTree(mvc.perform(get("/api/auth/me").header("X-Session-Id", sid))
                .andReturn().getResponse().getContentAsString()).path("data").path("id").asLong();
        relayStore.touchDevice(userId, "dev-transfer");
        relayStore.replaceDirectory(userId, "dev-transfer", "Mac", java.util.List.of(new com.checkba.service.mobile.MobileRelayStoreService.DirEntry("42", "Synthetic")));
        AccountBinding binding = new AccountBinding();
        binding.setUserId(userId);
        binding.setExternalAccountId("acct-transfer-" + userId);
        binding.setCreatedAt(LocalDateTime.now());
        accountBindingRepository.save(binding);
        when(transferBilling.quote(anyString(), anyLong()))
                .thenReturn(new TransferBillingClient.QuoteResult(1, 0.0437, 500L));
        when(transferBilling.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(1, "contract-ledger"));

        mvc.perform(get("/api/mobile/transfer/quote").param("bytes", "4"))
                .andExpect(jsonPath("$.code").value(4010)).andExpect(openApi().isValid(validator));
        mvc.perform(get("/api/mobile/transfer/quote").param("bytes", "4").header("X-Session-Id", sid))
                .andExpect(jsonPath("$.credits").value(1)).andExpect(jsonPath("$.exactCents").value(0.0437)).andExpect(openApi().isValid(validator));
        // 官网报价没带币种：用同一账户余额回答里的；问不到或不认识就不返回，不猜（dev-board#2827）
        when(billing.currency("acct-transfer-" + userId)).thenReturn("USD");
        mvc.perform(get("/api/mobile/transfer/quote").param("bytes", "4").header("X-Session-Id", sid))
                .andExpect(jsonPath("$.currency").value("USD")).andExpect(openApi().isValid(validator));
        for (String none : new String[]{null, "EUR"}) {
            when(billing.currency(anyString())).thenReturn(none);
            mvc.perform(get("/api/mobile/transfer/quote").param("bytes", "4").header("X-Session-Id", sid))
                    .andExpect(jsonPath("$.credits").value(1)).andExpect(jsonPath("$.currency").doesNotExist());
        }
        when(billing.currency(anyString())).thenThrow(new MobileBillingClient.MobileBillingException(
                com.checkba.service.mobile.MobileBillingKind.UNAVAILABLE, "x", "x"));
        mvc.perform(get("/api/mobile/transfer/quote").param("bytes", "4").header("X-Session-Id", sid))
                .andExpect(jsonPath("$.credits").value(1)).andExpect(jsonPath("$.currency").doesNotExist());
        // 旧官网不给精确价：字段整个不出现
        when(transferBilling.quote(anyString(), anyLong())).thenReturn(new TransferBillingClient.QuoteResult(1, 500L));
        mvc.perform(get("/api/mobile/transfer/quote").param("bytes", "4").header("X-Session-Id", sid))
                .andExpect(jsonPath("$.credits").value(1)).andExpect(jsonPath("$.exactCents").doesNotExist()).andExpect(openApi().isValid(validator));
        String listBody = om.writeValueAsString(Map.of("deviceId", "dev-transfer", "projectKey", "42",
                "requestId", java.util.UUID.randomUUID().toString()));
        MvcResult listed = mvc.perform(post("/api/mobile/transfer/list").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON).content(listBody))
                .andExpect(jsonPath("$.code").value(0)).andExpect(openApi().isValid(validator)).andReturn();
        long listId = om.readTree(listed.getResponse().getContentAsString()).path("id").asLong();
        mvc.perform(get("/api/mobile/transfer/" + listId).header("X-Session-Id", sid))
                .andExpect(jsonPath("$.transfer.status").value("PENDING"))
                .andExpect(openApi().isValid(validator));
        mvc.perform(post("/api/mobile/transfer/" + listId + "/files").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON).content("""
                                {"files":[{"id":"7","name":"memo.txt","path":"合同/memo.txt","size":4}],"totalCount":2001}"""))
                .andExpect(jsonPath("$.code").value(0));
        mvc.perform(get("/api/mobile/transfer/" + listId).header("X-Session-Id", sid))
                .andExpect(jsonPath("$.transfer.status").value("DONE"))
                .andExpect(jsonPath("$.transfer.count").value(1))
                .andExpect(jsonPath("$.transfer.totalCount").value(2001))
                .andExpect(jsonPath("$.transfer.truncated").value(true))
                .andExpect(openApi().isValid(validator));

        for (boolean cancel : new boolean[]{false, true}) {
            String pullBody = om.writeValueAsString(Map.of("deviceId", "dev-transfer", "projectKey", "42",
                    "remoteFileId", "7", "fileName", "memo.txt", "fileSize", 4,
                    "requestId", java.util.UUID.randomUUID().toString()));
            MvcResult pulled = mvc.perform(post("/api/mobile/transfer/pull").header("X-Session-Id", sid)
                            .contentType(APPLICATION_JSON).content(pullBody))
                    .andExpect(jsonPath("$.credits").value(1)).andExpect(openApi().isValid(validator)).andReturn();
            long id = om.readTree(pulled.getResponse().getContentAsString()).path("id").asLong();
            if (cancel) {
                mvc.perform(post("/api/mobile/transfer/" + id + "/cancel").header("X-Session-Id", sid))
                        .andExpect(jsonPath("$.code").value(0)).andExpect(openApi().isValid(validator));
                mvc.perform(get("/api/mobile/transfer/" + id).header("X-Session-Id", sid))
                        .andExpect(jsonPath("$.transfer.status").value("FAILED"))
                        .andExpect(openApi().isValid(validator));
                continue;
            }
            byte[] bytes = "MEMO".getBytes(StandardCharsets.UTF_8);
            mvc.perform(multipart("/api/mobile/transfer/" + id + "/upload")
                            .file(new MockMultipartFile("file", "memo.txt", "application/octet-stream", bytes))
                            .header("X-Session-Id", sid)).andExpect(jsonPath("$.code").value(0));
            mvc.perform(get("/api/mobile/transfer/" + id).header("X-Session-Id", sid))
                    .andExpect(jsonPath("$.transfer.status").value("STAGED"))
                    .andExpect(jsonPath("$.transfer.fileSize").value(4)).andExpect(openApi().isValid(validator));
            mvc.perform(get("/api/mobile/transfer/" + id + "/content").header("X-Session-Id", sid))
                    .andExpect(status().isOk()).andExpect(content().contentType("application/octet-stream"))
                    .andExpect(header().string("Content-Length", "4")).andExpect(content().bytes(bytes))
                    .andExpect(openApi().isValid(validator));
            mvc.perform(post("/api/mobile/transfer/" + id + "/cancel").header("X-Session-Id", sid))
                    .andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
            mvc.perform(post("/api/mobile/transfer/" + id + "/ack").header("X-Session-Id", sid))
                    .andExpect(jsonPath("$.code").value(0)).andExpect(openApi().isValid(validator));
            mvc.perform(get("/api/mobile/transfer/" + id).header("X-Session-Id", sid))
                    .andExpect(jsonPath("$.transfer.status").value("DELIVERED"))
                    .andExpect(openApi().isValid(validator));
            mvc.perform(get("/api/mobile/transfer/" + id + "/content").header("X-Session-Id", sid))
                    .andExpect(jsonPath("$.code").value(1)).andExpect(openApi().isValid(validator));
        }
    }

    @Test
    void billingEndpointsMatchSpec() throws Exception {
        String sid = register("contract_billing_" + System.nanoTime());
        Long userId = om.readTree(mvc.perform(get("/api/auth/me").header("X-Session-Id", sid))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // 未登录信封（这一组也走 4010）
        mvc.perform(get("/api/mobile/billing/balance"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(4010))
                .andExpect(openApi().isValid(validator));

        // 已桥接用户：直接放一行绑定，绕开 resolve（resolve 的红线在 MobileBillingServiceTest 里护）
        AccountBinding binding = new AccountBinding();
        binding.setUserId(userId);
        binding.setExternalAccountId("acct-contract-" + userId);
        binding.setCreatedAt(LocalDateTime.now());
        accountBindingRepository.save(binding);

        // 包晴天律师（billingLine=bqt）走最满的分支：bqtMember 每个键都必须先写进 YAML 的 BqtMember
        Map<String, Object> bqtMember = new java.util.LinkedHashMap<>();
        bqtMember.put("points", "98.92"); bqtMember.put("cents", 3297L); bqtMember.put("outstandingCents", 0L);
        bqtMember.put("failedCount", 0); bqtMember.put("centsPerPoint", 100.0 / 3); bqtMember.put("levelCode", "GROWTH");
        bqtMember.put("status", "ACTIVE"); bqtMember.put("aiWorkbench", true); bqtMember.put("expireAt", "2026-11-29T08:33:20.000Z");
        bqtMember.put("fetchedAt", "2026-11-06T07:03:25.655Z"); bqtMember.put("rechargeAllowed", false);
        when(billing.balance(anyString()))
                .thenReturn(new MobileBillingClient.BalanceResult(12345L, "CNY", "paid", Map.of(),
                        Map.of("billingLine", "bqt", "bqtMember", bqtMember)));
        when(billing.createRecharge(anyString(), anyLong(), anyString(), isNull(), isNull(), isNull()))
                .thenReturn(new MobileBillingClient.RechargeOrder(
                        "qrcode", "OT-contract-1", 5000L, "weixin://wxpay/bizpayurl?pr=x", null, null,
                        null, null, null, null));
        // 小程序虚拟支付（dev-board#427）：present=virtual 时多出 signData/paySig/signature 三个键，
        // 它们必须先写进 YAML——校验器默认 additionalProperties:false，漏一个这里就红
        when(billing.createRecharge(anyString(), anyLong(), anyString(),
                eq("wxvp"), anyString(), anyString()))
                .thenReturn(new MobileBillingClient.RechargeOrder(
                        "virtual", "OT-contract-vp", 1000L, null, null, null,
                        "{\"offerId\":\"1450637533\",\"buyQuantity\":1}", "a1b2c3", "d4e5f6", null));
        // iOS 内购（dev-board#426）：present=native 多出 appAccountToken 一个键，同样必须先进 YAML
        when(billing.createRecharge(anyString(), anyLong(), anyString(),
                eq("appstore"), anyString(), isNull()))
                .thenReturn(new MobileBillingClient.RechargeOrder(
                        "native", "OT-contract-ios", 5000L, null, null, null,
                        null, null, null, "3f2504e0-4f89-11d3-9a0c-0305e82c3301"));
        // 安卓微信支付 APP 支付（dev-board#428）：present=app 多出七个 PayReq 键，同样必须先进 YAML
        when(billing.createRecharge(anyString(), anyLong(), anyString(),
                eq("wxpay-app"), isNull(), isNull()))
                .thenReturn(new MobileBillingClient.RechargeOrder(
                        "app", "OT-contract-app", 5000L, null, null, null, null, null, null, null,
                        Map.of("appId", "wx0123456789abcdef", "partnerId", "1900000001",
                                "prepayId", "wx1234567890", "packageValue", "Sign=WXPay",
                                "nonceStr", "abc123", "timeStamp", "1760000000", "sign", "c2ln")));
        when(billing.queryRecharge(anyString(), anyString()))
                .thenReturn(new MobileBillingClient.RechargeStatus("pending", false, 5000L));
        when(billing.confirmAppstore(anyString(), any(), eq("jws.contract.ok")))
                .thenReturn(new MobileBillingClient.RechargeStatus("paid", true, 5000L));

        mvc.perform(get("/api/mobile/billing/balance").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceCents").value(12345))
                .andExpect(openApi().isValid(validator));

        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":5000,"idempotencyKey":"idem-contract-0001"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outTradeNo").value("OT-contract-1"))
                .andExpect(openApi().isValid(validator));

        mvc.perform(get("/api/mobile/billing/recharge/status")
                        .param("outTradeNo", "OT-contract-1").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("pending"))
                .andExpect(openApi().isValid(validator));

        // present=virtual 的成功形状（dev-board#427）：三个签名串出现在响应里，
        // 扫码那三兄弟一个都不出现（不适用的字段不进响应，与 present=qrcode 时正好相反）
        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":1000,"idempotencyKey":"idem-contract-vp01",\
                                "channel":"wxvp","productId":"credits_cny_10","wxCode":"0a1b2c3d4e"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.present").value("virtual"))
                .andExpect(jsonPath("$.outTradeNo").value("OT-contract-vp"))
                .andExpect(jsonPath("$.signData").exists())
                .andExpect(jsonPath("$.paySig").value("a1b2c3"))
                .andExpect(jsonPath("$.signature").value("d4e5f6"))
                .andExpect(jsonPath("$.codeUrl").doesNotExist())
                .andExpect(openApi().isValid(validator));

        // present=native 的成功形状（dev-board#426）：只多出 appAccountToken，
        // 扫码/虚拟支付那几个字段一个都不出现
        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":5000,"idempotencyKey":"idem-contract-ios01",\
                                "channel":"appstore","productId":"credits.cny.50"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.present").value("native"))
                .andExpect(jsonPath("$.outTradeNo").value("OT-contract-ios"))
                .andExpect(jsonPath("$.appAccountToken").value("3f2504e0-4f89-11d3-9a0c-0305e82c3301"))
                .andExpect(jsonPath("$.codeUrl").doesNotExist())
                .andExpect(jsonPath("$.signData").doesNotExist())
                .andExpect(openApi().isValid(validator));

        // present=app 的成功形状（dev-board#428）：七个 PayReq 字段平铺，别的通道字段不出现
        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":5000,"idempotencyKey":"idem-contract-app01","channel":"wxpay-app"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.present").value("app"))
                .andExpect(jsonPath("$.outTradeNo").value("OT-contract-app"))
                .andExpect(jsonPath("$.appId").value("wx0123456789abcdef"))
                .andExpect(jsonPath("$.partnerId").value("1900000001"))
                .andExpect(jsonPath("$.prepayId").value("wx1234567890"))
                .andExpect(jsonPath("$.packageValue").value("Sign=WXPay"))
                .andExpect(jsonPath("$.nonceStr").value("abc123"))
                .andExpect(jsonPath("$.timeStamp").value("1760000000"))
                .andExpect(jsonPath("$.sign").value("c2ln"))
                .andExpect(jsonPath("$.codeUrl").doesNotExist())
                .andExpect(jsonPath("$.appAccountToken").doesNotExist())
                .andExpect(openApi().isValid(validator));

        // 内购确认端点：成功回 RechargeStatus 形状（与 /recharge/status 逐字段同形）
        mvc.perform(post("/api/mobile/billing/recharge/confirm").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"outTradeNo":"OT-contract-ios","signedTransaction":"jws.contract.ok"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("paid"))
                .andExpect(jsonPath("$.paid").value(true))
                .andExpect(jsonPath("$.amountCents").value(5000))
                .andExpect(openApi().isValid(validator));

        // outTradeNo 可缺省（App 被杀后重放未完成交易）：同一个成功形状
        mvc.perform(post("/api/mobile/billing/recharge/confirm").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"signedTransaction":"jws.contract.ok"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paid").value(true))
                .andExpect(openApi().isValid(validator));

        // 确认失败的两个判别位：验签失败/交易已用过 → REJECTED，查无此单 → NOT_FOUND
        doThrow(new MobileBillingClient.MobileBillingException(
                MobileBillingKind.REJECTED, "该交易已使用", "transaction_reused"))
                .when(billing).confirmAppstore(anyString(), any(), eq("jws.contract.reused"));
        mvc.perform(post("/api/mobile/billing/recharge/confirm").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"outTradeNo":"OT-contract-ios","signedTransaction":"jws.contract.reused"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").value("REJECTED"))
                .andExpect(jsonPath("$.message").value("该交易已使用"))
                .andExpect(openApi().isValid(validator));

        doThrow(new MobileBillingClient.MobileBillingException(
                MobileBillingKind.NOT_FOUND, "未找到对应的统一账户", "order_not_found"))
                .when(billing).confirmAppstore(anyString(), any(), eq("jws.contract.missing"));
        mvc.perform(post("/api/mobile/billing/recharge/confirm").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"outTradeNo":"OT-contract-gone","signedTransaction":"jws.contract.missing"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").value("NOT_FOUND"))
                .andExpect(openApi().isValid(validator));

        // 缺 signedTransaction → 通用 code 1 信封（无 kind）
        mvc.perform(post("/api/mobile/billing/recharge/confirm").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").doesNotExist())
                .andExpect(openApi().isValid(validator));

        // 未登录也走 4010 信封
        mvc.perform(post("/api/mobile/billing/recharge/confirm")
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"signedTransaction":"jws.contract.ok"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(4010))
                .andExpect(openApi().isValid(validator));

        // Google Play 下单（channel=googleplay）与确认端点（/recharge/confirm-googleplay）
        when(billing.createRecharge(anyString(), eq(1000L), eq("idem-contract-gp01"),
                eq("googleplay"), eq("credits.usd.10"), isNull()))
                .thenReturn(new MobileBillingClient.RechargeOrder("native", "OT-contract-gp", 1000L,
                        null, null, null, null, null, null, "00000000-0000-4000-8000-000000000001"));
        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":1000,"idempotencyKey":"idem-contract-gp01",\
                                "channel":"googleplay","productId":"credits.usd.10"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outTradeNo").value("OT-contract-gp"))
                .andExpect(jsonPath("$.present").value("native"))
                .andExpect(openApi().isValid(validator));

        when(billing.confirmGooglePlay(anyString(), any(), eq("credits.usd.10"), eq("tok.contract.ok")))
                .thenReturn(new MobileBillingClient.RechargeStatus("paid", true, 7200L));
        mvc.perform(post("/api/mobile/billing/recharge/confirm-googleplay").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"outTradeNo":"OT-contract-gp","productId":"credits.usd.10",\
                                "purchaseToken":"tok.contract.ok"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("paid"))
                .andExpect(jsonPath("$.paid").value(true))
                .andExpect(jsonPath("$.amountCents").value(7200))
                .andExpect(openApi().isValid(validator));

        mvc.perform(post("/api/mobile/billing/recharge/confirm-googleplay").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"productId":"credits.usd.10","purchaseToken":"tok.contract.ok"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paid").value(true))
                .andExpect(openApi().isValid(validator));

        mvc.perform(post("/api/mobile/billing/recharge/confirm-googleplay").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON).content("{\"productId\":\"credits.usd.10\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").doesNotExist())
                .andExpect(openApi().isValid(validator));

        // 新请求字段的校验也走通用信封：不认识的通道 → code 1（无 kind，通用 handler）
        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":1000,"idempotencyKey":"idem-contract-vp02",\
                                "channel":"alipay","productId":"credits_cny_10","wxCode":"0a1b2c3d4e"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").doesNotExist())
                .andExpect(openApi().isValid(validator));

        // channel=wxvp 但缺 productId / wxCode → 同样 code 1，绝不当成默认通道悄悄下单
        for (String bad : new String[]{
                "{\"amountCents\":1000,\"idempotencyKey\":\"idem-contract-vp03\",\"channel\":\"wxvp\"}",
                "{\"amountCents\":1000,\"idempotencyKey\":\"idem-contract-vp04\",\"channel\":\"wxvp\","
                        + "\"productId\":\"credits_cny_10\"}"}) {
            mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                            .contentType(APPLICATION_JSON).content(bad))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(1))
                    .andExpect(openApi().isValid(validator));
        }

        // 业务错误也在契约里：缺 idempotencyKey → 200 + Envelope(code 1)
        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":5000}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(openApi().isValid(validator));

        // 机器可读判别位（dev-board#425 复审 C2）：四端按 kind 分支，不许猜 message 措辞
        doThrow(new MobileBillingClient.MobileBillingException(
                MobileBillingKind.UNAVAILABLE, "账户服务暂不可用，请稍后再试"))
                .when(billing).createRecharge(anyString(), anyLong(), eq("idem-contract-down1"),
                        any(), any(), any());
        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":5000,"idempotencyKey":"idem-contract-down1"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").value("UNAVAILABLE"))
                .andExpect(openApi().isValid(validator));

        // 已付单的 409 要连 outTradeNo 一起进信封（复审 C4）：App 被杀后靠它转去查单
        doThrow(new MobileBillingClient.MobileBillingException(
                MobileBillingKind.ALREADY_PAID, "这笔充值已经支付成功，请查看订单状态",
                "order_already_paid", "RECHARGE20260904X"))
                .when(billing).createRecharge(anyString(), anyLong(), eq("idem-contract-paid1"),
                        any(), any(), any());
        mvc.perform(post("/api/mobile/billing/recharge").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"amountCents":5000,"idempotencyKey":"idem-contract-paid1"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").value("ALREADY_PAID"))
                .andExpect(jsonPath("$.outTradeNo").value("RECHARGE20260904X"))
                .andExpect(openApi().isValid(validator));
    }

    @Test
    void wxpayProEndpointsMatchSpec() throws Exception {
        String sid = register("contract_wxpay_pro_" + System.nanoTime());
        Long userId = com.checkba.controller.AuthController.getUserIdFromSession(sid);
        AccountBinding binding = new AccountBinding();
        binding.setUserId(userId);
        binding.setExternalAccountId("acct-contract-pro-" + userId);
        binding.setCreatedAt(LocalDateTime.now());
        accountBindingRepository.save(binding);
        String account = binding.getExternalAccountId();

        mvc.perform(get("/api/mobile/billing/subscription/wxpay/quote"))
                .andExpect(jsonPath("$.code").value(4010)).andExpect(openApi().isValid(validator));

        when(billing.proQuote(account)).thenReturn(new MobileBillingClient.ProQuote(
                true, null, "pro_monthly_intro", 9900L, 14900L, true, 3, 30));
        mvc.perform(get("/api/mobile/billing/subscription/wxpay/quote").header("X-Session-Id", sid))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.skuId").value("pro_monthly_intro"))
                .andExpect(jsonPath("$.amountCents").value(9900))
                .andExpect(jsonPath("$.standardAmountCents").value(14900))
                .andExpect(jsonPath("$.introRemainingMonths").value(3))
                .andExpect(jsonPath("$.days").value(30))
                .andExpect(jsonPath("$.reason").doesNotExist())
                .andExpect(openApi().isValid(validator));

        when(billing.proQuote(account)).thenReturn(
                MobileBillingClient.ProQuote.unavailable("appstore_subscription_active"));
        mvc.perform(get("/api/mobile/billing/subscription/wxpay/quote").header("X-Session-Id", sid))
                .andExpect(jsonPath("$.available").value(false))
                .andExpect(jsonPath("$.reason").value("appstore_subscription_active"))
                .andExpect(jsonPath("$.skuId").doesNotExist())
                .andExpect(openApi().isValid(validator));

        when(billing.createPro(account, "pro_monthly_intro", 9900L, "idem-contract-pro1"))
                .thenReturn(new MobileBillingClient.RechargeOrder(
                        "app", "OT-contract-pro", 9900L, null, null, null, null, null, null, null,
                        Map.of("appId", "wx0123456789abcdef", "partnerId", "1900000001",
                                "prepayId", "wx1234567890", "packageValue", "Sign=WXPay",
                                "nonceStr", "abc123", "timeStamp", "1760000000", "sign", "c2ln")));
        mvc.perform(post("/api/mobile/billing/subscription/wxpay/order").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"skuId":"pro_monthly_intro","amountCents":9900,"idempotencyKey":"idem-contract-pro1"}"""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.present").value("app"))
                .andExpect(jsonPath("$.outTradeNo").value("OT-contract-pro"))
                .andExpect(jsonPath("$.skuId").value("pro_monthly_intro"))
                .andExpect(jsonPath("$.prepayId").value("wx1234567890"))
                .andExpect(jsonPath("$.packageValue").value("Sign=WXPay"))
                .andExpect(openApi().isValid(validator));

        doThrow(new MobileBillingClient.MobileBillingException(MobileBillingKind.REJECTED,
                "价格已更新，请重新打开订阅页", "product_mismatch"))
                .when(billing).createPro(account, "pro_monthly", 14900L, "idem-contract-pro2");
        mvc.perform(post("/api/mobile/billing/subscription/wxpay/order").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"skuId":"pro_monthly","amountCents":14900,"idempotencyKey":"idem-contract-pro2"}"""))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").value("REJECTED"))
                .andExpect(openApi().isValid(validator));

        doThrow(new MobileBillingClient.MobileBillingException(MobileBillingKind.ALREADY_PAID,
                "paid", "order_already_paid", "OT-contract-pro-paid"))
                .when(billing).createPro(account, "pro_monthly", 14900L, "idem-contract-pro3");
        mvc.perform(post("/api/mobile/billing/subscription/wxpay/order").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"skuId":"pro_monthly","amountCents":14900,"idempotencyKey":"idem-contract-pro3"}"""))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").value("ALREADY_PAID"))
                .andExpect(jsonPath("$.outTradeNo").value("OT-contract-pro-paid"))
                .andExpect(openApi().isValid(validator));

        // Validation failure: unknown sku → generic code 1
        mvc.perform(post("/api/mobile/billing/subscription/wxpay/order").header("X-Session-Id", sid)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"skuId":"pro_yearly","amountCents":14900,"idempotencyKey":"idem-contract-pro4"}"""))
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(openApi().isValid(validator));
    }

    @Test
    void wxPhoneLoginEnvelopesMatchSpec() throws Exception {
        // 成功：与 sms-login/verify 逐字同形（sessionId + isNewUser + user），data 受 LoginData 约束。
        // 号码用一个本测试专属的段，避免与别的用例抢同一行 users
        when(billing.wxPhone("wx-code-ok")).thenReturn("13800000123");
        mvc.perform(post("/api/auth/wx-phone-login").contentType(APPLICATION_JSON)
                        .content("{\"code\":\"wx-code-ok\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.sessionId").isNotEmpty())
                .andExpect(jsonPath("$.data.isNewUser").value(true))
                .andExpect(openApi().isValid(validator));

        // 未开通（本机 mobile.billing.* 没配 / 官网没配小程序 AppSecret）：code 1、无 kind，
        // message 指路短信登录。客户端不按 kind 分支，所以这里也不许多出一个 kind 字段。
        when(billing.wxPhone("wx-code-off")).thenThrow(new MobileBillingClient.MobileBillingException(
                MobileBillingKind.DISABLED, "本服务器未开通微信一键登录，请用短信验证码登录"));
        mvc.perform(post("/api/auth/wx-phone-login").contentType(APPLICATION_JSON)
                        .content("{\"code\":\"wx-code-off\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").doesNotExist())
                .andExpect(jsonPath("$.data").doesNotExist())
                .andExpect(jsonPath("$.message").value("本服务器未开通微信一键登录，请用短信验证码登录"))
                .andExpect(openApi().isValid(validator));

        // 官网 401 invalid_wx_code：同一个 code 1 信封，只是换一句话
        when(billing.wxPhone("wx-code-expired")).thenThrow(new MobileBillingClient.MobileBillingException(
                MobileBillingKind.REJECTED, "微信授权已过期，请重试", "invalid_wx_code"));
        mvc.perform(post("/api/auth/wx-phone-login").contentType(APPLICATION_JSON)
                        .content("{\"code\":\"wx-code-expired\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.kind").doesNotExist())
                .andExpect(jsonPath("$.message").value("微信授权已过期，请重试"))
                .andExpect(openApi().isValid(validator));
    }

    @Test
    void smsLoginEnvelopesMatchSpec() throws Exception {
        // 不真发短信：非法号码走 code 1 分支，信封形状仍受契约约束
        mvc.perform(post("/api/auth/sms-login/send-code").contentType(APPLICATION_JSON)
                        .content("{\"phone\":\"123\"}"))
                .andExpect(status().isOk())
                .andExpect(openApi().isValid(validator));

        mvc.perform(post("/api/auth/sms-login/verify").contentType(APPLICATION_JSON)
                        .content("{\"phone\":\"13800000000\",\"code\":\"000000\"}"))
                .andExpect(status().isOk())
                .andExpect(openApi().isValid(validator));
    }
}
