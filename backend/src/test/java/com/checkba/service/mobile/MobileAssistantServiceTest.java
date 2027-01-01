// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ai.*;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.ai.tools.ToolContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** H2 persistence, real source bytes and actual OpenAI HTTP tool protocol; remote model answers are synthetic. */
@DataJpaTest(showSql=false)
@AutoConfigureTestDatabase(replace=AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties={"spring.datasource.url=jdbc:h2:mem:mobile-assistant;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
 "spring.datasource.driver-class-name=org.h2.Driver","spring.datasource.username=sa","spring.datasource.password=",
 "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect","spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation=Propagation.NOT_SUPPORTED)
class MobileAssistantServiceTest {
    @Autowired MobileAssistantDesktopCopyRepository desktopCopies;
    @Autowired MobileAssistantConsentRepository consents;
    @Autowired MobileCalendarConsentRepository calendarConsents;
    @Autowired MobileCalendarSnapshotRepository calendarSnapshots;
    @Autowired MobileProjectSummaryRepository summaries;
    @Autowired MobileAssistantTurnRepository turns;
    @Autowired MobileProjectDirRepository directories;
    @Autowired MobileFileBackupRepository backups;
    @Autowired UserRepository users;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ProjectRepository projects;
    @Autowired ProjectAiMessageRepository projectMessages;
    @Autowired UserActivityLogRepository activityLogs;
    @Autowired UserFeedbackRepository feedback;
    @Autowired jakarta.persistence.EntityManagerFactory entityManagerFactory;
    MobileBackupService backup;
    CloudStorageQuotaService quota;
    ProjectFileTextExtractor extractor;
    ChatModelFactory models;
    TokenUsageService usage;
    ToolRegistry tools;
    ChatLanguageModel model;
    MobileAssistantService service;
    MobileAssistantContentSafetyService safety;
    MobileBillingService platform;
    MobileCalendarService calendar;
    Long user,other;
    String device;
    final String key="17";
    String now;

    @BeforeEach void setup() {
        user=newUser();other=newUser();device=UUID.randomUUID().toString();now=Instant.now().toString();
        backup=mock(MobileBackupService.class);quota=mock(CloudStorageQuotaService.class);models=mock(ChatModelFactory.class);
        usage=mock(TokenUsageService.class);tools=mock(ToolRegistry.class);model=mock(ChatLanguageModel.class);
        extractor=new ProjectFileTextExtractor(null,null,null,null,null);
        when(quota.subscriptionQuota(anyLong())).thenReturn(CloudStorageQuotaService.PRO_BYTES);when(quota.canRead(anyLong())).thenReturn(true);when(quota.canWrite(anyLong())).thenReturn(true);when(quota.canUse(anyLong())).thenReturn(true);
        when(backup.enabled(anyLong())).thenReturn(true);
        org.mockito.stubbing.Answer<ChatModelFactory.PlatformChatModel> modelFor = call -> {
            assertEquals(user,PlatformAiUserScope.current());
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            return new ChatModelFactory.PlatformChatModel(model,"synthetic-model");
        };
        when(models.getPlatformChatModel(any(),any())).thenAnswer(modelFor); // project summaries
        when(models.getPlatformAnswerModel(any(),anyInt(),any())).thenAnswer(modelFor); // what the person asked
        when(model.generate(any(ChatMessage[].class))).thenReturn(Response.from(AiMessage.from("合成摘要：甲方为原告，需于周五提交材料。来源：证据.txt；仅覆盖已读材料。")));
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from("基于已核对的资料回答。")));
        when(model.generate(anyList())).thenReturn(Response.from(AiMessage.from("基于已核对的资料回答。")));
        platform=mock(MobileBillingService.class);
        safety=new MobileAssistantContentSafetyService(new com.checkba.service.UserActivityLogService(activityLogs,projects,mock(com.checkba.service.ProjectMemberService.class)),feedback);
        calendar=new MobileCalendarService(calendarConsents,calendarSnapshots,directories,users,quota,new ObjectMapper());
        service=new MobileAssistantService(consents,summaries,turns,directories,backup,quota,extractor,models,tools,usage,users,transactions,desktopCopies,safety,calendar);
        var dir=new MobileProjectDir();dir.setUserId(user);dir.setDeviceId(device);dir.setProjectKey(key);dir.setName("合成案卷");dir.setUpdatedAt(LocalDateTime.now());directories.saveAndFlush(dir);
    }
    Long newUser() {
        var row=new User();row.setUsername("mobile-agent-"+UUID.randomUUID());row.setPassword("synthetic");row.setDisplayName("合成测试用户");row.setRole("USER");
        row.setSubscriptionType("FREE");row.setFileCloudBackupEnabled(true);row.setCreatedAt(LocalDateTime.now());row.setUpdatedAt(LocalDateTime.now());return users.saveAndFlush(row).getId();
    }
    void enable() {service.settings(user,true,MobileAssistantService.CONSENT_VERSION);}
    MobileAssistantService.Snapshot snapshot(String context) {return new MobileAssistantService.Snapshot(device,key,"untrusted title",now,context);}
    MobileAssistantService.ChatInput chat(String message) {return new MobileAssistantService.ChatInput(null,UUID.randomUUID().toString(),message);}
    List<UserActivityLog> auditRows() {return activityLogs.findTop500ByUserIdOrderByTimestampDesc(user);}
    MobileFileBackup source(String text) throws Exception {
        var row=new MobileFileBackup();row.setUserId(user);row.setDeviceId(device);row.setProjectKey(key);row.setFileId(UUID.randomUUID().toString());row.setUid(UUID.randomUUID().toString());
        row.setName("证据.txt");row.setPath("证据.txt");row.setSha256(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))));row.setSize((long)text.getBytes(StandardCharsets.UTF_8).length);row.setStoragePath("synthetic");row.setUpdatedAt(LocalDateTime.now());backups.saveAndFlush(row);
        when(backup.content(user,device,key,row.getUid())).thenAnswer(call -> new ProjectCatalogService.Content(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),row.getSize()));return row;
    }

    MobileAssistantDesktopCopyService desktopExporter() {
        return new MobileAssistantDesktopCopyService(desktopCopies,service,consents,directories,users,new com.fasterxml.jackson.databind.ObjectMapper());
    }
    MobileAssistantDesktopCopyService.Request desktopRequest() {
        var target=directories.findByUserIdAndDeviceId(user,device).get(0);
        target.setProjectUid(UUID.randomUUID().toString());target.setProjectType("BLANK");target.setOwned(true);directories.saveAndFlush(target);
        return new MobileAssistantDesktopCopyService.Request(UUID.randomUUID().toString(),target.getProjectUid(),device,key);
    }
    <T> T desktopTx(java.util.function.Supplier<T> body) {
        return new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status->body.get());
    }
    @Test void theWeekdayNextToADateFollowsTheCalendarAndIsSavedThatWay() {
        enable();
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from("下次付租 2027年1月5日（下周一）。")));
        var input=chat("什么时候付租");
        assertEquals("下次付租 2027年1月5日（周二）。",service.chat(user,input).get("answer"));
        assertEquals("下次付租 2027年1月5日（周二）。",service.chat(user,input).get("answer"));
    }
    /** dev-board#2969：法条没有出处时最后加一段；查过法律数据库、读过的资料里有，就没有。 */
    @Test void anArticleWithoutASourceGetsALastParagraph() throws Exception {
        enable();String raw="按《民法典》第585条可以酌减。",note="\n\n未核实：下列法条或利率在能读到的文件和法律数据库结果里没有找到出处，引用前请核对。（《民法典》第585条）";
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from(raw)));
        var first=service.chat(user,chat("按《民法典》第585条能调低吗"));
        assertEquals(raw+note,first.get("answer"),"an article only named in a short question is no source");
        var again=new MobileAssistantService.ChatInput(first.get("conversationId").toString(),UUID.randomUUID().toString(),"再说一遍");
        assertEquals(raw+note,service.chat(user,again).get("answer"),"an earlier answer is no source");
        var spec=ToolSpecification.builder().name("get_law_article").description("Synthetic existing tool").build();
        when(tools.resolve("get_law_article")).thenReturn(Optional.of(new ToolRegistry.RegisteredTool(new Object(),null,spec,null,false)));
        var lookup=ToolExecutionRequest.builder().id("law").name("get_law_article").arguments("{\"title\":\"民法典\",\"number\":\"585\"}").build();
        for(boolean found:new boolean[]{true,false}) {
            when(tools.execute(anyString(),anyString(),any())).thenReturn(new ToolRegistry.ToolResult(found ? "当事人可以约定违约金。" : "未找到该条文",null,true));
            when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from(List.of(lookup))),Response.from(AiMessage.from(raw)));
            assertEquals(found ? raw : raw+note,service.chat(user,chat("违约金能调低吗")).get("answer"));
        }
        var file=source("依照《民法典》第五百八十五条");service.snapshot(user,snapshot("项目资料"));
        String id=String.valueOf(service.search(user,"").get(0).get("id"));
        var read=ToolExecutionRequest.builder().id("read").name("read_project_source")
                .arguments(new ObjectMapper().writeValueAsString(Map.of("summaryId",id,"sourceId",file.getUid(),"offset","0"))).build();
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from(List.of(read))),Response.from(AiMessage.from(raw)));
        assertEquals(raw,service.chat(user,chat("看看函里怎么写的")).get("answer"));
    }
    /** PR #2872 复核必改：余额用完、没登录、登录失效以及无错误标记的法宝 900001 积分用完，手机端回答都须附「未核实」；正常查到不误标。 */
    @Test void blockedAccountAndUnmarkedPkulawCreditExhaustionAppendUnverifiedNoteOnMobile() throws Exception {
        enable();
        String raw="按《民法典》第585条可以酌减。";
        String note="\n\n未核实：下列法条或利率在能读到的文件和法律数据库结果里没有找到出处，引用前请核对。（《民法典》第585条）";
        String args="{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}";
        var spec=ToolSpecification.builder().name("get_law_article").description("Synthetic existing tool").build();
        when(tools.resolve("get_law_article")).thenReturn(Optional.of(new ToolRegistry.RegisteredTool(new Object(),null,spec,null,false)));
        var lookup=ToolExecutionRequest.builder().id("law").name("get_law_article").arguments(args).build();

        for (var kind : List.of(com.checkba.service.platform.GatewayException.Kind.NO_CREDITS,
                com.checkba.service.platform.GatewayException.Kind.NOT_CONNECTED,
                com.checkba.service.platform.GatewayException.Kind.UNAUTHORIZED)) {
            var channel=mock(com.checkba.service.legal.PkulawChannel.class);
            when(channel.callTool(anyString(),anyString(),anyMap()))
                    .thenThrow(new com.checkba.service.platform.GatewayException(kind,"synthetic"));
            var realRegistry=new ToolRegistry(List.of(new com.checkba.service.ai.tools.LegalTools(null,channel,null)),
                    new com.checkba.service.ai.PluginService(),new com.checkba.service.ai.ClientCapabilityService());
            org.springframework.test.util.ReflectionTestUtils.setField(realRegistry,"sseEmitterService",mock(com.checkba.service.ai.SseEmitterService.class));
            realRegistry.init();
            var realResult=realRegistry.execute("get_law_article",args,new com.checkba.service.ai.tools.ToolContext(1L,"m-blocked",7L,null));
            when(tools.execute(anyString(),anyString(),any())).thenReturn(realResult);
            when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from(List.of(lookup))),Response.from(AiMessage.from(raw)));
            assertEquals(raw+note,service.chat(user,chat("违约金能调低吗")).get("answer"),"kind="+kind+" 应附未核实");
        }

        // 法宝积分用完但返回里没带 isError 错误标记
        when(tools.execute(anyString(),anyString(),any()))
                .thenReturn(new ToolRegistry.ToolResult("900001 积分不足，请前往 mcp.pkulaw.com/console 充值",null,true));
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from(List.of(lookup))),Response.from(AiMessage.from(raw)));
        assertEquals(raw+note,service.chat(user,chat("违约金能调低吗")).get("answer"),"无错误标记的法宝 900001 也应附未核实");

        // 对照：正常查到不误标
        when(tools.execute(anyString(),anyString(),any())).thenReturn(new ToolRegistry.ToolResult("当事人可以约定违约金。",null,true));
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from(List.of(lookup))),Response.from(AiMessage.from(raw)));
        assertEquals(raw,service.chat(user,chat("违约金能调低吗")).get("answer"),"正常查到不能误标");
    }

    /** dev-board#3071 + #2881：手机端对单条/多条/带法名/不带法名未查法条点名标未核实，已查到和合同条款不误标，用录好的法宝回复实跑。 */
    @Test void unqueriedArticlesSingleMultiNamedBareAndPartialLookupOnMobile() throws Exception {
        enable();
        String found1082 = cn.hutool.json.JSONUtil.parseObj(
                java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article.raw")))
                .getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        var spec = ToolSpecification.builder().name("get_law_article").description("Synthetic").build();
        var searchSpec = ToolSpecification.builder().name("law_search").description("Synthetic").build();
        when(tools.resolve("get_law_article")).thenReturn(Optional.of(new ToolRegistry.RegisteredTool(new Object(), null, spec, null, false)));
        when(tools.resolve("law_search")).thenReturn(Optional.of(new ToolRegistry.RegisteredTool(new Object(), null, searchSpec, null, false)));

        // 1. 多条并列、只查了 1082、没查 585，且开头带「经核实」-> 只点名 585，绝不点名 1082
        var call1082 = ToolExecutionRequest.builder().id("m1082").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}").build();
        when(tools.execute(eq("get_law_article"), anyString(), any())).thenReturn(new ToolRegistry.ToolResult(found1082, null, true));
        String multiAns = "经核实，《民法典》第1082条保护孕期女方；《民法典》第585条允许酌减违约金。";
        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(List.of(call1082))), Response.from(AiMessage.from(multiAns)));
        String multiOut = service.chat(user, chat("查1082和585")).get("answer").toString();
        assertTrue(multiOut.contains("未核实") && multiOut.substring(multiOut.lastIndexOf("未核实")).contains("585"), multiOut);
        assertFalse(multiOut.substring(multiOut.lastIndexOf("未核实")).contains("1082"), "已查到的1082不应标：" + multiOut);

        // 2. 不带法名的裸条号（中英文），没去查 -> 标未核实并点名
        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from("按第585条，违约金条款可以请求酌减。")));
        String bareZh = service.chat(user, chat("违约金条款能酌减吗")).get("answer").toString();
        assertTrue(bareZh.contains("未核实") && bareZh.contains("第585条"), bareZh);

        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from("Under Article 585, excessive liquidated damages can be reduced.")));
        String bareEn = service.chat(user, chat("Can liquidated damages be reduced?")).get("answer").toString();
        assertTrue(bareEn.toLowerCase(Locale.ROOT).contains("not verified") && bareEn.contains("Article 585"), bareEn);

        // 3. #2881 检查 B：584 正文偶然提到第五百八十五条，或 law_search 摘要提过 585 但查 585 失败 -> 585 仍须点名未核实，584 不标
        var call584 = ToolExecutionRequest.builder().id("m584").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"584\"}").build();
        var call585 = ToolExecutionRequest.builder().id("m585").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}").build();
        when(tools.execute(eq("get_law_article"), anyString(), any())).thenAnswer(inv -> {
            String a = inv.getArgument(1, String.class);
            if (a.contains("584")) return new ToolRegistry.ToolResult("第五百八十四条 损失赔偿额应当相当于因违约所造成的损失（参见第五百八十五条）。", null, true);
            return new ToolRegistry.ToolResult("Error: [pkulaw_unavailable] 暂不可用", null, false);
        });
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(call584, call585))),
                Response.from(AiMessage.from("按《民法典》第584条赔偿损失，按《民法典》第585条酌减违约金。")));
        String crossOut = service.chat(user, chat("查584和585")).get("answer").toString();
        assertTrue(crossOut.contains("未核实") && crossOut.substring(crossOut.lastIndexOf("未核实")).contains("585"), crossOut);
        assertFalse(crossOut.substring(crossOut.lastIndexOf("未核实")).contains("584"), crossOut);

        var callSearch = ToolExecutionRequest.builder().id("ms").name("law_search").arguments("{\"query\":\"违约金\"}").build();
        when(tools.execute(eq("law_search"), anyString(), any()))
                .thenReturn(new ToolRegistry.ToolResult("摘要：参见《中华人民共和国民法典》第五百八十五条。", null, true));
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(callSearch, call585))),
                Response.from(AiMessage.from("按《民法典》第585条可以酌减。")));
        String searchThenFailOut = service.chat(user, chat("查585")).get("answer").toString();
        assertTrue(searchThenFailOut.contains("未核实") && searchThenFailOut.substring(searchThenFailOut.lastIndexOf("未核实")).contains("585"), searchThenFailOut);

        // 4. 对照：说合同条款和用户材料的句子绝不误标；没查却写经核实+法律结论要标（清空60秒6次限流窗口再测）
        turns.deleteAll();
        for (String ok : List.of(
                "经核实合同第三条，付款期限为30日",
                "经核实，双方约定由北京仲裁委员会仲裁",
                "经核实，判决书记载法院支持了违约金请求",
                "已核对付款凭证")) {
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(ok)));
            assertEquals(ok, service.chat(user, chat("帮我核对一下")).get("answer"), "不应误标：" + ok);
        }
        String claimOnly = "经核实，违约金过高可以请求法院酌减。";
        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(claimOnly)));
        String claimOut = service.chat(user, chat("违约金过高怎么办")).get("answer").toString();
        assertTrue(claimOut.contains("未核实"), "手机端没查却写经核实+法律结论也应标未核实：" + claimOut);
    }

    /** 正式复核必改 3 + 必改 2 + 小问题 4/6（手机端）：无条号「经核实」在未登录/余额用完/查无时全标（中英文），用户材料全不误标。 */
    @Test void mobileClaimWithoutArticleMarkedWhenNotSignedInNoCreditsOrNotFoundAndMaterialsUnmarked() throws Exception {
        enable();
        String notFound9999 = cn.hutool.json.JSONUtil.parseObj(
                java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article_notfound.raw")))
                .getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");

        // 1. 没登录 / 未下发法宝工具（tools.resolve 为空）-> 严格态：无法律结论词的「经核实，可以支持。」与英文均须标未核实
        for (String claim : List.of(
                "经核实，可以支持。",
                "经核实，违约金过高的，可以请求法院酌减。",
                "已向法宝确认，可以支持。",
                "I have verified that excessive liquidated damages may be reduced under Chinese law.",
                "Excessive liquidated damages may be reduced by the court. Verified.")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(claim)));
            String out = service.chat(user, chat("可以支持吗")).get("answer").toString();
            boolean en = !claim.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
            assertTrue(en ? out.toLowerCase(Locale.ROOT).contains("unverified") : out.contains("未核实"),
                    "手机端未下发法宝工具时必须标未核实：" + out);
        }

        // 2. 没登录时说用户材料的两句复核例句 + 其余材料词句 -> 绝不误标
        for (String mat : List.of(
                "经核对营业执照，法定代表人姓名一致。",
                "已核对全部修订，争议解决条款仍写明适用中华人民共和国法律。",
                "经核实，甲方名称前后一致",
                "已核对付款凭证",
                "经核实，注册地址与营业执照一致。")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(mat)));
            assertEquals(mat, service.chat(user, chat("核对材料")).get("answer"), "手机端材料句不应误标：" + mat);
        }

        // 3. 余额用完（402 accountBlocked）后写无条号「经核实」-> 必须标未核实（中英文）
        var spec = ToolSpecification.builder().name("get_law_article").description("Synthetic").build();
        when(tools.resolve("get_law_article")).thenReturn(Optional.of(new ToolRegistry.RegisteredTool(new Object(), null, spec, null, false)));
        var call585 = ToolExecutionRequest.builder().id("m585").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"585\"}").build();
        var channel = mock(com.checkba.service.legal.PkulawChannel.class);
        when(channel.callTool(anyString(), anyString(), anyMap()))
                .thenThrow(new com.checkba.service.platform.GatewayException(com.checkba.service.platform.GatewayException.Kind.NO_CREDITS, "synthetic"));
        var realRegistry = new ToolRegistry(List.of(new com.checkba.service.ai.tools.LegalTools(null, channel, null)),
                new com.checkba.service.ai.PluginService(), new com.checkba.service.ai.ClientCapabilityService());
        org.springframework.test.util.ReflectionTestUtils.setField(realRegistry, "sseEmitterService", mock(com.checkba.service.ai.SseEmitterService.class));
        realRegistry.init();
        var blockedRes = realRegistry.execute("get_law_article", call585.arguments(), new ToolContext(1L, "m-402", 7L, null));
        when(tools.execute(eq("get_law_article"), anyString(), any())).thenReturn(blockedRes);

        for (String claim : List.of(
                "经核实，可以支持。",
                "I have verified that excessive liquidated damages may be reduced under Chinese law.")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(
                    Response.from(AiMessage.from(List.of(call585))),
                    Response.from(AiMessage.from(claim)));
            String out = service.chat(user, chat("能调低吗")).get("answer").toString();
            boolean en = !claim.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
            assertTrue(en ? out.toLowerCase(Locale.ROOT).contains("unverified") : out.contains("未核实"),
                    "手机端余额用完后无条号经核实必须标未核实：" + out);
        }

        // 4. 查无第9999条后写无条号「经核实」-> 必须标未核实（中英文）
        var call9999 = ToolExecutionRequest.builder().id("m9999").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"9999\"}").build();
        when(tools.execute(eq("get_law_article"), anyString(), any())).thenReturn(new ToolRegistry.ToolResult(notFound9999, null, true));
        for (String claim : List.of("经核实，可以支持。", "经核实，违约金过高的，可以请求法院酌减。", "Verified: this can be supported.")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(
                    Response.from(AiMessage.from(List.of(call9999))),
                    Response.from(AiMessage.from(claim)));
            String out = service.chat(user, chat("查9999")).get("answer").toString();
            boolean en = !claim.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
            assertTrue(en ? out.toLowerCase(Locale.ROOT).contains("unverified") : out.contains("未核实"),
                    "手机端查无后无条号经核实必须标未核实：" + out);
        }

        // 5. 小问题 6 原句：law_search 顺带提第585条，随后 get_law_article(585) 失败，回答写「经核实，按《民法典》第585条」-> 必标
        turns.deleteAll();
        var searchSpec = ToolSpecification.builder().name("law_search").description("Synthetic").build();
        when(tools.resolve("law_search")).thenReturn(Optional.of(new ToolRegistry.RegisteredTool(new Object(), null, searchSpec, null, false)));
        var callSearch = ToolExecutionRequest.builder().id("ms6").name("law_search").arguments("{\"query\":\"违约金\"}").build();
        when(tools.execute(eq("law_search"), anyString(), any()))
                .thenReturn(new ToolRegistry.ToolResult("检索摘要：顺带提及《中华人民共和国民法典》第五百八十五条。", null, true));
        when(tools.execute(eq("get_law_article"), anyString(), any()))
                .thenReturn(new ToolRegistry.ToolResult("Error: [pkulaw_unavailable] 暂不可用", null, false));
        when(model.generate(anyList(), anyList())).thenReturn(
                Response.from(AiMessage.from(List.of(callSearch, call585))),
                Response.from(AiMessage.from("经核实，按《民法典》第585条可以请求法院酌减。")));
        String issue6Out = service.chat(user, chat("查585")).get("answer").toString();
        assertTrue(issue6Out.contains("未核实") && issue6Out.substring(issue6Out.lastIndexOf("未核实")).contains("585"), issue6Out);

        // 6. PR #2872 复核必改（手机端）：含合同/协议/文件词但有法律结论必须标；三句反例保持不标；第585条句必须标
        for (String mustFlag : List.of(
                "已查证，合同约定的违约金过高可以调低。",
                "经核实，合同约定的违约金过高，法院会酌减。",
                "经核实，该协议约定的竞业限制期限超过两年无效。",
                "经核实，本文件约定的标准明显偏高，法院一般会调低。")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(mustFlag)));
            String out = service.chat(user, chat("违约金能调低吗")).get("answer").toString();
            assertTrue(out.contains("未核实"), "手机端法律结论不应被合同/文件词压过：" + out);
        }
        for (String keepUnflagged : List.of(
                "经核实，判决书记载法院支持了违约金请求。",
                "经核实，双方约定由北京仲裁委员会仲裁。",
                "经核实合同第三条，付款期限为30日。")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(keepUnflagged)));
            assertEquals(keepUnflagged, service.chat(user, chat("帮我核对一下")).get("answer"), "手机端三句反例不应误标：" + keepUnflagged);
        }
        turns.deleteAll();
        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from("本合同的违约金过高，对第585条的适用没有障碍。")));
        String m585 = service.chat(user, chat("违约金过高怎么办")).get("answer").toString();
        assertTrue(m585.contains("未核实") && m585.contains("第585条"), m585);

        // 7. PR #2872 复核（绑定 f85ae9b31f，手机端）：13 句应标全标，8 句纯转述合同/诉状全不误标
        for (String mustFlag : List.of(
                "经核实，判决书认定的违约金过高，法院会酌减。",
                "经核实，判决书已过上诉期，可以申请强制执行。",
                "经核实，没有判决书也可以请求法院调低违约金。",
                "已查证，仲裁裁决书被撤销后，可以请求法院重新审理。",
                "经核实，调解书生效后对方反悔的，不予支持。",
                "经核实，判决书只约束当事人，这份担保合同仍然无效。",
                "经核实，裁定书送达前保证期间不中断，保证人不承担责任。",
                "经核实，即使判决书没有写明，迟延履行的一方也要依法加倍支付利息。",
                "I have verified that a court will reduce excessive damages even without a prior judgment.",
                "Verified: arbitral awards are enforceable within two years.",
                "经核实，人民法院通常把违约金压到损失的百分之三十。",
                "经核实，竞业限制最长两年。",
                "I have verified that liquidated damages above 30% of the loss are excessive.")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(mustFlag)));
            String out = service.chat(user, chat("帮我看一下")).get("answer").toString();
            boolean en = !mustFlag.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
            assertTrue(en ? out.toLowerCase(Locale.ROOT).contains("unverified") : out.contains("未核实"),
                    "手机端必须标出：" + mustFlag + " => " + out);
        }
        for (String reportOnly : List.of(
                "经核实，合同第八条约定，逾期付款的一方承担违约责任。",
                "经核实，合同约定赔偿损失的上限为100万元。",
                "经核实，协议约定甲方有权要求乙方提供发票。",
                "经核实，合同写明保证期间为六个月。",
                "经核实，合同约定违约金不得超过合同总价的10%。",
                "经核实，原告在起诉状里请求法院解除合同。",
                "I have verified that the contract caps liability at $1 million.",
                "I have verified that the agreement says either party may terminate on 30 days notice.")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(reportOnly)));
            assertEquals(reportOnly, service.chat(user, chat("帮我核对合同")).get("answer"),
                    "手机端纯转述合同/诉状不应误标：" + reportOnly);
        }
    }

    /** dev-board#3072（手机端，用录好的法宝回复实跑）：原话改字或期限写错在回答末尾提示；省略号节选与阿拉伯数字写法不误报。 */
    @Test void statuteContentMismatchIsNotedOnMobileWithoutFalsePositives() throws Exception {
        enable();
        String found1082 = cn.hutool.json.JSONUtil.parseObj(
                java.nio.file.Files.readString(java.nio.file.Path.of("src/test/resources/pkulaw/2026-11/get_article.raw")))
                .getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
        var spec = ToolSpecification.builder().name("get_law_article").description("Synthetic").build();
        when(tools.resolve("get_law_article")).thenReturn(Optional.of(new ToolRegistry.RegisteredTool(new Object(), null, spec, null, false)));
        var call1082 = ToolExecutionRequest.builder().id("mc1082").name("get_law_article")
                .arguments("{\"title\":\"中华人民共和国民法典\",\"number\":\"1082\"}").build();
        when(tools.execute(eq("get_law_article"), anyString(), any())).thenReturn(new ToolRegistry.ToolResult(found1082, null, true));

        // 1. 直接引用原话改字 -> 末尾提示
        turns.deleteAll();
        String quoteBad = "《民法典》第1082条规定：“女方在怀孕期间、分娩后一年内或者终止妊娠后六个月内，男方可以提出离婚。”";
        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(List.of(call1082))), Response.from(AiMessage.from(quoteBad)));
        String quoteOut = service.chat(user, chat("民法典第1082条")).get("answer").toString();
        assertTrue(quoteOut.startsWith(quoteBad) && quoteOut.contains("原话") && quoteOut.contains("1082"), quoteOut);
        assertFalse(quoteOut.contains("已核对") || quoteOut.contains("已核实"), quoteOut);

        // 2. 期限写错（一年写成两年）-> 末尾提示并写明差异
        turns.deleteAll();
        String durBad = "《民法典》第1082条规定，女方分娩后两年内男方不得提出离婚。";
        when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(List.of(call1082))), Response.from(AiMessage.from(durBad)));
        String durOut = service.chat(user, chat("分娩后多久不能提离婚")).get("answer").toString();
        assertTrue(durOut.startsWith(durBad) && durOut.contains("1082") && durOut.contains("两年") && durOut.contains("一年"), durOut);

        // 3. 正确省略号节选与阿拉伯数字写法 -> 原样返回、绝不误报
        for (String ok : List.of(
                "《民法典》第1082条规定：“女方在怀孕期间……男方不得提出离婚。”",
                "《民法典》第1082条规定，女方分娩后1年内或终止妊娠后6个月内，男方不得提出离婚。")) {
            turns.deleteAll();
            when(model.generate(anyList(), anyList())).thenReturn(Response.from(AiMessage.from(List.of(call1082))), Response.from(AiMessage.from(ok)));
            assertEquals(ok, service.chat(user, chat("民法典第1082条")).get("answer"), "手机端不应误报：" + ok);
        }
    }
    @Test void aFollowUpKeepsTheWeekdayThatStandsInItsSource() throws Exception {
        enable();var file=source("2027年1月5日（周一）");service.snapshot(user,snapshot("项目资料"));
        String id=String.valueOf(service.search(user,"").get(0).get("id")),raw="开庭时间是2027年1月5日（周一）。";
        var read=ToolExecutionRequest.builder().id("read").name("read_project_source")
                .arguments(new ObjectMapper().writeValueAsString(Map.of("summaryId",id,"sourceId",file.getUid(),"offset","0"))).build();
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from(List.of(read))),Response.from(AiMessage.from(raw)),Response.from(AiMessage.from(raw)));
        var first=service.chat(user,chat("读取来源并列出开庭时间"));assertEquals(raw,first.get("answer"));
        var next=new MobileAssistantService.ChatInput(first.get("conversationId").toString(),UUID.randomUUID().toString(),"再列一遍");
        assertEquals(raw,service.chat(user,next).get("answer"));
        assertEquals(raw,service.chat(user,next).get("answer"));
        verify(model,times(3)).generate(anyList(),anyList());
    }
    @Test void desktopEnvelopeContainsCompleteHistoryAndIdentityBoundHashAndAckIsIdempotent() throws Exception {
        enable();String conversation=UUID.randomUUID().toString();
        for(int i=0;i<205;i++) persistCopyTurn(conversation,"completed",i);
        var request=desktopRequest();var exporter=desktopExporter();
        var receipt=desktopTx(()->exporter.create(user,conversation,request));
        assertEquals("QUEUED",receipt.status());assertEquals(410,receipt.messageCount());
        assertEquals(0,receipt.expiresAt().getNano()%1000);
        assertEquals(receipt,desktopTx(()->exporter.create(user,conversation,request)));
        var envelope=desktopTx(()->exporter.pending(user,device)).get(0);
        var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(envelope.snapshotJson());
        assertEquals(410,json.path("messages").size());assertEquals(request.targetProjectUid(),json.path("targetProjectUid").asText());
        assertEquals(receipt.conversationId(),json.path("conversationId").asText());
        assertEquals(envelope.sha256(),HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(envelope.snapshotJson().getBytes(StandardCharsets.UTF_8))));
        var ack=new MobileAssistantDesktopCopyService.Ack(device,request.targetProjectUid(),envelope.sha256(),"DELIVERED",null);
        var delivered=desktopTx(()->exporter.ack(user,request.requestId(),ack));
        assertEquals("DELIVERED",delivered.status());assertNotNull(delivered.deliveredAt());
        assertEquals(0,delivered.deliveredAt().getNano()%1000);
        assertEquals(delivered,desktopTx(()->exporter.ack(user,request.requestId(),ack)));
        assertTrue(desktopTx(()->exporter.pending(user,device)).isEmpty());
        assertNull(desktopCopies.findByUserIdAndRequestId(user,request.requestId()).orElseThrow().getSnapshotJson());
        assertEquals(205,turns.findByUserIdAndConversationIdOrderByCreatedAtAscIdAsc(user,conversation).size());
    }
    @Test void desktopRequestRejectsForeignUnknownLegacyAndTemporaryTargetsAndConflictingRetry() {
        enable();String conversation=UUID.randomUUID().toString();persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();
        assertThrows(IllegalArgumentException.class,()->desktopTx(()->exporter.create(other,conversation,request)));
        var target=directories.findByUserIdAndDeviceId(user,device).get(0);
        for(String type:Arrays.asList(null,"SCRATCH","LOOSE_FILES")) {
            target.setProjectType(type);directories.saveAndFlush(target);
            assertThrows(IllegalArgumentException.class,()->desktopTx(()->exporter.create(user,conversation,request)));
        }
        target.setProjectType("BLANK");target.setOwned(false);directories.saveAndFlush(target);
        assertThrows(IllegalArgumentException.class,()->desktopTx(()->exporter.create(user,conversation,request)));
        target.setOwned(true);directories.saveAndFlush(target);
        desktopTx(()->exporter.create(user,conversation,request));
        var changed=new MobileAssistantDesktopCopyService.Request(request.requestId(),UUID.randomUUID().toString(),device,key);
        assertThrows(IllegalArgumentException.class,()->desktopTx(()->exporter.create(user,conversation,changed)));
        assertThrows(IllegalArgumentException.class,()->desktopTx(()->exporter.get(other,request.requestId())));
    }
    @Test void desktopPendingRechecksFrozenSourcesWithoutIncludingLaterRunningTurns() {
        enable();String conversation=UUID.randomUUID().toString();var original=persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();desktopTx(()->exporter.create(user,conversation,request));
        persistCopyTurn(conversation,"running",1);
        assertEquals(2,desktopTx(()->exporter.pending(user,device)).get(0).messageCount());
        original.setSourcesJson("[{\"id\":\"999999\",\"updatedAt\":\"old\"}]");turns.saveAndFlush(original);
        assertTrue(desktopTx(()->exporter.pending(user,device)).isEmpty());
        assertEquals("SOURCE_UNAVAILABLE",desktopTx(()->exporter.get(user,request.requestId())).error());
    }
    @Test void desktopPendingCannotReviveAfterConsentRevocationOrSendExpiredSnapshot() {
        enable();String conversation=UUID.randomUUID().toString();persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();desktopTx(()->exporter.create(user,conversation,request));
        service.settings(user,false,MobileAssistantService.CONSENT_VERSION);
        assertNull(desktopCopies.findByUserIdAndRequestId(user,request.requestId()).orElseThrow().getSnapshotJson());
        enable();
        assertTrue(desktopTx(()->exporter.pending(user,device)).isEmpty());
        assertEquals("FAILED",desktopTx(()->exporter.get(user,request.requestId())).status());
        String second=UUID.randomUUID().toString();persistCopyTurn(second,"completed",0);var next=desktopRequest();
        desktopTx(()->exporter.create(user,second,next));
        var row=desktopCopies.findByUserIdAndRequestId(user,next.requestId()).orElseThrow();row.setExpiresAt(Instant.now().minusSeconds(1));desktopCopies.saveAndFlush(row);
        assertTrue(desktopTx(()->exporter.pending(user,device)).isEmpty());
        assertEquals("EXPIRED",desktopTx(()->exporter.get(user,next.requestId())).status());
    }
    @Test void desktopAckRequiresMatchingAccountDeviceIdentityAndHash() {
        enable();String conversation=UUID.randomUUID().toString();persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();desktopTx(()->exporter.create(user,conversation,request));
        var envelope=desktopTx(()->exporter.pending(user,device)).get(0);
        var wrong=new MobileAssistantDesktopCopyService.Ack("other-device",request.targetProjectUid(),envelope.sha256(),"DELIVERED",null);
        assertThrows(IllegalArgumentException.class,()->desktopTx(()->exporter.ack(user,request.requestId(),wrong)));
        var badHash=new MobileAssistantDesktopCopyService.Ack(device,request.targetProjectUid(),"bad","DELIVERED",null);
        assertThrows(IllegalArgumentException.class,()->desktopTx(()->exporter.ack(user,request.requestId(),badHash)));
        var rejected=new MobileAssistantDesktopCopyService.Ack(device,request.targetProjectUid(),envelope.sha256(),"FAILED","TARGET_NOT_OWNED");
        assertEquals("FAILED",desktopTx(()->exporter.ack(user,request.requestId(),rejected)).status());
        assertTrue(desktopTx(()->exporter.pending(user,device)).isEmpty());
    }
    @Test void desktopEnvelopeRollbackAndConcurrentRetriesDoNotProduceDuplicateCopies() throws Exception {
        enable();String conversation=UUID.randomUUID().toString();persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();
        assertThrows(IllegalStateException.class,()->desktopTx(()->{exporter.create(user,conversation,request);throw new IllegalStateException("synthetic persistence failure");}));
        assertTrue(desktopCopies.findByUserIdAndRequestId(user,request.requestId()).isEmpty());
        var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a=pool.submit(()->desktopTx(()->exporter.create(user,conversation,request)));
            var b=pool.submit(()->desktopTx(()->exporter.create(user,conversation,request)));
            assertEquals(a.get(15,java.util.concurrent.TimeUnit.SECONDS).conversationId(),b.get(15,java.util.concurrent.TimeUnit.SECONDS).conversationId());
        } finally {pool.shutdownNow();}
        assertEquals(1,desktopTx(()->exporter.history(user,conversation)).size());
    }

    @Test void explicitCopyIncludesMoreThanTwentyTurnsAndPreservesOriginalHistory() {
        enable();
        String conversation=UUID.randomUUID().toString();
        for(int n=0;n<25;n++) persistCopyTurn(conversation,"completed",n);
        var target=copyTarget(user);
        var members=mock(com.checkba.service.ProjectMemberService.class);
        when(members.hasWritePermission(target.getId(),user)).thenReturn(true);
        var copies=new MobileAssistantCopyService(service,projects,members,projectMessages);
        var copied=new org.springframework.transaction.support.TransactionTemplate(transactions)
                .execute(status->copies.copy(user,conversation,target.getId()));
        assertEquals(50,copied.messageCount());assertFalse(copied.filesCopied());assertTrue(copied.sourcePreserved());
        var messages=projectMessages.findByConversationIdOrderByCreatedAtAsc(copied.conversationId());
        assertEquals(50,messages.size());assertEquals("question-0",messages.get(0).getContent());
        assertEquals("AI 生成内容，请核实后使用。\n\nanswer-24",messages.get(49).getContent());
        assertEquals(25,turns.findByUserIdAndConversationIdOrderByCreatedAtAscIdAsc(user,conversation).size());
    }
    @Test void copyRejectsRunningForeignAndRevokedSourceBeforeCreatingMessages() {
        enable();service.settings(other,true,MobileAssistantService.CONSENT_VERSION);
        String conversation=UUID.randomUUID().toString();var turn=persistCopyTurn(conversation,"running",0);
        var tx=new org.springframework.transaction.support.TransactionTemplate(transactions);
        assertThrows(IllegalArgumentException.class,()->tx.execute(status->service.readableConversationForCopy(user,conversation)));
        turn.setStatus("completed");turns.saveAndFlush(turn);
        assertThrows(IllegalArgumentException.class,()->tx.execute(status->service.readableConversationForCopy(other,conversation)));
        turn.setSourcesJson("[{\"id\":\"999999\",\"updatedAt\":\"old\"}]");turns.saveAndFlush(turn);
        assertThrows(IllegalArgumentException.class,()->tx.execute(status->service.readableConversationForCopy(user,conversation)));
    }
    Project copyTarget(Long owner) {
        var p=new Project();p.setUserId(owner);p.setName("copy target");p.setProjectType("BLANK");p.setListedCompanyName("");p.setTargetCompanyName("");p.setCreatedAt(LocalDateTime.now());
        return projects.saveAndFlush(p);
    }
    MobileAssistantTurn persistCopyTurn(String conversation,String status,int index) {
        var turn=new MobileAssistantTurn();turn.setUserId(user);turn.setConversationId(conversation);turn.setRequestId(UUID.randomUUID().toString());
        turn.setQuestion("question-"+index);turn.setAnswer("answer-"+index);turn.setStatus(status);turn.setSourcesJson("[]");turn.setCreatedAt(Instant.now().plusSeconds(index));
        return turns.saveAndFlush(turn);
    }

    @Test void backupConsentDoesNotGrantAiProcessingAndExpiredPlanCannotStart() {
        assertEquals("assistant_consent_required",service.status(user).get("reason"));
        assertThrows(IllegalArgumentException.class,()->service.snapshot(user,snapshot("摘要资料")));
        assertThrows(IllegalArgumentException.class,()->service.chat(user,chat("案件情况？")));
        assertThrows(IllegalArgumentException.class,()->service.settings(user,true,"old"));
        when(quota.subscriptionQuota(user)).thenReturn(0L);when(quota.canRead(user)).thenReturn(false);when(quota.canWrite(user)).thenReturn(false);when(quota.canUse(user)).thenReturn(false);
        assertThrows(IllegalArgumentException.class,()->service.settings(user,true,MobileAssistantService.CONSENT_VERSION));
        verifyNoInteractions(models);
    }
    /** dev-board#3088：新旧两版说明都有效；正开着时记录不退回旧版，停用后再开启按这次的版本记；停用不看版本号。 */
    static final String OLD_NOTICE="2026-10-27",NEW_NOTICE="2026-12-29";
    MobileAssistantConsent consent(Long owner) {return consents.findById(owner).orElseThrow();}
    @ParameterizedTest @ValueSource(strings={OLD_NOTICE,NEW_NOTICE})
    void eitherNoticeVersionTurnsTheAssistantOnAndWorks(String version) {
        var status=service.settings(user,true,version);
        assertEquals(true,status.get("enabled"));assertEquals(true,status.get("consentEnabled"));assertEquals("ready",status.get("reason"));
        assertEquals(version,consent(user).getConsentVersion());
        assertEquals("ready",service.snapshot(user,snapshot("合成资料")).get("status"));
        assertEquals("completed",service.chat(user,chat("你好")).get("status"));
        assertEquals(1,service.search(user,"").size());
    }
    @Test void onlySomeoneWhoAgreedToTheOldNoticeAndIsOnIsAskedAgain() {
        assertEquals(false,service.status(user).get("reconfirmRequired"),"never agreed");
        assertEquals(true,service.settings(user,true,OLD_NOTICE).get("reconfirmRequired"));
        assertEquals(OLD_NOTICE,service.status(user).get("consentVersion"),"older apps keep reading the same value");
        when(quota.canUse(user)).thenReturn(false);
        assertEquals(true,service.status(user).get("reconfirmRequired"),"a billing pause does not change what was agreed to");
        when(quota.canUse(user)).thenReturn(true);
        assertEquals(false,service.settings(user,false,OLD_NOTICE).get("reconfirmRequired"),"off");
        assertEquals(false,service.settings(user,true,NEW_NOTICE).get("reconfirmRequired"));
        assertEquals(OLD_NOTICE,service.status(user).get("consentVersion"));
    }
    @ParameterizedTest @NullSource @ValueSource(strings={"",OLD_NOTICE,NEW_NOTICE,"2099-01-01","not a version and longer than the thirty-two characters the column holds"})
    void turningOffNeverLooksAtTheVersion(String version) {
        service.settings(user,true,NEW_NOTICE);service.settings(other,true,OLD_NOTICE);
        service.snapshot(user,snapshot("合成资料"));service.chat(user,chat("你好"));
        String conversation=UUID.randomUUID().toString();persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();desktopTx(()->exporter.create(user,conversation,request));
        assertFalse(turns.findAll().stream().noneMatch(t->user.equals(t.getUserId())));
        var status=service.settings(user,false,version);
        assertTrue(turns.findAll().stream().noneMatch(t->user.equals(t.getUserId())),"conversations are cleared");
        var copy=desktopCopies.findByUserIdAndRequestId(user,request.requestId()).orElseThrow();
        assertEquals("FAILED",copy.getStatus());assertEquals("SOURCE_UNAVAILABLE",copy.getError());assertNull(copy.getSnapshotJson());
        assertEquals(false,status.get("enabled"));assertEquals(false,status.get("consentEnabled"));
        assertTrue(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty());
        assertEquals(NEW_NOTICE,consent(user).getConsentVersion(),"what was agreed to is not rewritten by turning off");
        assertTrue(consent(other).isEnabled(),"another account is untouched");
    }
    @ParameterizedTest @NullSource @ValueSource(strings={"2099-01-01",OLD_NOTICE})
    void turningOffBeforeEverAgreeingLeavesNoRecord(String version) {
        assertEquals(false,service.settings(user,false,version).get("consentEnabled"));
        assertTrue(consents.findById(user).isEmpty());
    }
    @ParameterizedTest @NullSource @ValueSource(strings={"","2099-01-01","2026-10-28"})
    void turningOnStillNeedsAKnownVersion(String version) {
        assertThrows(IllegalArgumentException.class,()->service.settings(user,true,version));
        assertTrue(consents.findById(user).isEmpty());
        service.settings(user,true,OLD_NOTICE);
        assertThrows(IllegalArgumentException.class,()->service.settings(user,true,version));
        assertEquals(OLD_NOTICE,consent(user).getConsentVersion());
    }
    @Test void anOlderAppCannotTakeTheRecordBackWhileTheAssistantIsOn() {
        service.settings(user,true,OLD_NOTICE);service.settings(user,true,NEW_NOTICE);
        assertEquals(false,service.settings(user,true,OLD_NOTICE).get("reconfirmRequired"));
        assertEquals(NEW_NOTICE,consent(user).getConsentVersion());
    }
    @Test void turningOnAgainAfterTurningOffRecordsTheNoticeShownThisTime() {
        service.settings(user,true,NEW_NOTICE);service.settings(user,false,OLD_NOTICE);
        var status=service.settings(user,true,OLD_NOTICE);
        assertEquals(true,status.get("enabled"));assertEquals(true,status.get("reconfirmRequired"));
        assertEquals(OLD_NOTICE,consent(user).getConsentVersion());
        assertEquals(false,service.settings(user,true,NEW_NOTICE).get("reconfirmRequired"));
        assertEquals(NEW_NOTICE,consent(user).getConsentVersion());
    }
    @Test void anUnknownRecordedVersionIsNotReplacedByTheOldNoticeWhileOn() {
        service.settings(user,true,NEW_NOTICE);
        var row=consent(user);row.setConsentVersion("2099-01-01");consents.saveAndFlush(row);
        service.settings(user,true,OLD_NOTICE);
        assertEquals("2099-01-01",consent(user).getConsentVersion());
        assertEquals(true,service.settings(user,true,NEW_NOTICE).get("enabled"),"the person can still confirm the newest notice");
        assertEquals(NEW_NOTICE,consent(user).getConsentVersion());
    }
    @Test void latestOnlyTellsAnOlderAppToUpdateFirst() {
        String known="请阅读并确认最新个人助理说明",update="请先更新应用，再阅读并确认最新个人助理说明";
        for(String version:new String[]{null,"","2099-01-01"}) assertEquals(known,refusal(version));
        service.setLatestConsentOnly(true);
        assertEquals(update,refusal(OLD_NOTICE));
        for(String version:new String[]{null,"","2099-01-01"}) assertEquals(known,refusal(version));
    }
    String refusal(String version) {return assertThrows(IllegalArgumentException.class,()->service.settings(user,true,version)).getMessage();}
    /** 只差确认新版时，待转存只暂停：不投递、不作废，恢复后照常送达。 */
    @ParameterizedTest @ValueSource(booleans={true,false})
    void latestOnlyPausesAWaitingCopyUntilConfirmedOrSwitchedBack(boolean confirm) {
        service.settings(user,true,OLD_NOTICE);
        String conversation=UUID.randomUUID().toString();persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();desktopTx(()->exporter.create(user,conversation,request));
        service.setLatestConsentOnly(true);
        assertTrue(desktopTx(()->exporter.pending(user,device)).isEmpty(),"nothing is sent while paused");
        assertEquals("QUEUED",desktopTx(()->exporter.get(user,request.requestId())).status());
        assertEquals("QUEUED",desktopTx(()->exporter.history(user,conversation)).get(0).status());
        assertNotNull(desktopCopies.findByUserIdAndRequestId(user,request.requestId()).orElseThrow().getSnapshotJson());
        if(confirm) assertEquals(true,service.settings(user,true,NEW_NOTICE).get("enabled")); else service.setLatestConsentOnly(false);
        assertEquals(1,desktopTx(()->exporter.pending(user,device)).size());
    }
    @ParameterizedTest @ValueSource(strings={"off","regranted","source","backup","expired"})
    void aPausedCopyStillEndsWhenItsGroundsAreGone(String reason) {
        service.settings(user,true,OLD_NOTICE);
        String conversation=UUID.randomUUID().toString();var turn=persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();desktopTx(()->exporter.create(user,conversation,request));
        service.setLatestConsentOnly(true);
        switch(reason) {
            case "off" -> service.settings(user,false,null);
            case "regranted" -> {var row=consent(user);row.setRevision(row.getRevision()+1);consents.saveAndFlush(row);}
            case "source" -> turns.deleteById(turn.getId());
            case "backup" -> {var owner=users.findById(user).orElseThrow();owner.setFileCloudBackupEnabled(false);users.saveAndFlush(owner);}
            default -> {var row=desktopCopies.findByUserIdAndRequestId(user,request.requestId()).orElseThrow();row.setExpiresAt(Instant.now().minusSeconds(1));desktopCopies.saveAndFlush(row);}
        }
        assertTrue(desktopTx(()->exporter.pending(user,device)).isEmpty());
        assertEquals("expired".equals(reason) ? "EXPIRED" : "FAILED",desktopTx(()->exporter.get(user,request.requestId())).status());
        assertNull(desktopCopies.findByUserIdAndRequestId(user,request.requestId()).orElseThrow().getSnapshotJson());
    }
    @Test void confirmingTheNewNoticeRestoresTheAssistantInLatestOnlyMode() {
        service.settings(user,true,OLD_NOTICE);service.snapshot(user,snapshot("合成资料"));
        service.setLatestConsentOnly(true);
        assertThrows(IllegalArgumentException.class,()->service.chat(user,chat("你好")));
        var status=service.settings(user,true,NEW_NOTICE);
        assertEquals(true,status.get("enabled"));assertEquals(false,status.get("reconfirmRequired"));
        assertEquals(1,service.search(user,"").size(),"summaries made before are still there");
        assertEquals("completed",service.chat(user,chat("你好")).get("status"));
    }
    @Test void confirmingTheNewNoticeDoesNotInterruptARunningAnswerOrAWaitingCopy() {
        service.settings(user,true,OLD_NOTICE);
        String conversation=UUID.randomUUID().toString();persistCopyTurn(conversation,"completed",0);
        var request=desktopRequest();var exporter=desktopExporter();desktopTx(()->exporter.create(user,conversation,request));
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            service.settings(user,true,NEW_NOTICE);return Response.from(AiMessage.from("确认期间生成的回答"));
        });
        assertEquals("completed",service.chat(user,chat("你好")).get("status"));
        assertEquals(1,desktopTx(()->exporter.pending(user,device)).size());
        long before=consent(user).getRevision();
        service.settings(user,false,null);service.settings(user,true,NEW_NOTICE);
        assertEquals(before+2,consent(user).getRevision(),"off and on again still starts a new grant");
    }
    @Test void confirmingIsPerAccount() {
        service.settings(user,true,OLD_NOTICE);service.settings(other,true,OLD_NOTICE);
        service.settings(user,true,NEW_NOTICE);
        assertEquals(false,service.status(user).get("reconfirmRequired"));
        assertEquals(true,service.status(other).get("reconfirmRequired"));
        assertEquals(OLD_NOTICE,consent(other).getConsentVersion());
    }
    @Test void latestOnlySwitchCanBeTurnedOnAndBackOff() {
        service.settings(user,true,OLD_NOTICE);service.snapshot(user,snapshot("合成资料"));service.settings(other,true,NEW_NOTICE);
        service.setLatestConsentOnly(true);
        var status=service.status(user);
        assertEquals(false,status.get("consentEnabled"));assertEquals("assistant_consent_required",status.get("reason"));
        assertEquals(true,status.get("reconfirmRequired"));assertEquals(NEW_NOTICE,status.get("consentVersion"));
        assertThrows(IllegalArgumentException.class,()->service.chat(user,chat("你好")));
        assertThrows(IllegalArgumentException.class,()->service.settings(user,true,OLD_NOTICE));
        assertEquals(true,service.status(other).get("enabled"));
        assertFalse(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty(),"nothing is deleted");
        service.setLatestConsentOnly(false);
        assertEquals(true,service.status(user).get("enabled"));assertEquals(1,service.search(user,"").size());
        service.setLatestConsentOnly(true);
        assertEquals(false,service.settings(user,false,OLD_NOTICE).get("consentEnabled"));
        assertTrue(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty());
    }
    @Test void calendarSyncStillTakesOnlyItsOwnNotice() {
        assertThrows(IllegalArgumentException.class,()->desktopTx(()->calendar.settings(user,true,NEW_NOTICE)));
        assertThrows(IllegalArgumentException.class,()->desktopTx(()->calendar.settings(user,false,NEW_NOTICE)));
        desktopTx(()->calendar.settings(user,true,OLD_NOTICE));
        service.settings(user,true,NEW_NOTICE);service.settings(user,false,null);
        assertEquals(OLD_NOTICE,desktopTx(()->calendar.settings(user)).get("consentVersion"));
        assertEquals(true,desktopTx(()->calendar.settings(user)).get("enabled"));
    }
    @Test void cloudSummaryUsesActualBackupAndServerProjectNameAndDeduplicatesContent() throws Exception {
        enable();source("甲方张三为原告，乙方李四为被告。诉讼金额人民币123456元。");
        var initial=service.snapshot(user,snapshot("开庭：周五上午09:00"));assertPublicSources(initial);
        var captured=org.mockito.ArgumentCaptor.forClass(ChatMessage[].class);verify(model).generate(captured.capture());
        String prompt=Arrays.toString(captured.getValue());assertTrue(prompt.contains("123456"));assertTrue(prompt.contains("合成案卷"));assertFalse(prompt.contains("untrusted title"));
        now=Instant.now().plusSeconds(1).toString();assertPublicSources(service.snapshot(user,snapshot("开庭：周五上午09:00")));
        verify(model,times(1)).generate(any(ChatMessage[].class));
        assertEquals(now,summaries.findByUserIdAndDeviceIdAndProjectKey(user,device,key).orElseThrow().getSourceUpdatedAt());
    }
    private void assertPublicSources(Map<String,Object> result) {
        assertFalse(result.containsKey("sourceFingerprint"));
        @SuppressWarnings("unchecked") var list=(List<Map<String,Object>>)result.get("sources");
        assertEquals(2,list.size());assertEquals("context",list.get(0).get("id"));
        for(var source:list) {assertEquals(true,source.get("readForSummary"));assertFalse(source.containsKey("sha256"));assertTrue(Set.of("id","name","path","readForSummary").containsAll(source.keySet()));}
    }
    @Test void noMaterialsAreNotPassedOffAsGeneratedSummary() {
        enable();var result=service.snapshot(user,snapshot(""));
        assertTrue(result.get("summary").toString().contains("尚无"));verifyNoInteractions(models);
    }
    @Test void anotherAccountCannotInjectSnapshotOrReadSources() {
        enable();service.settings(other,true,MobileAssistantService.CONSENT_VERSION);
        assertThrows(IllegalArgumentException.class,()->service.snapshot(other,snapshot("other user")));
        service.snapshot(user,snapshot("专属资料"));assertTrue(service.search(other,"").isEmpty());
        verify(model,times(1)).generate(any(ChatMessage[].class));
    }
    @Test void explicitDisablePurgesDerivedDataAndPreventsSubsequentModelCalls() {
        enable();service.snapshot(user,snapshot("专属资料"));service.chat(user,chat("你好"));
        assertFalse(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty());
        service.settings(user,false,MobileAssistantService.CONSENT_VERSION);
        assertTrue(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty());assertFalse((Boolean)service.status(user).get("enabled"));
        assertThrows(IllegalArgumentException.class,()->service.search(user,""));
    }
    @Test void withdrawalDuringGenerationCannotRecreateSummary() {
        enable();when(model.generate(any(ChatMessage[].class))).thenAnswer(call -> {
            service.settings(user,false,MobileAssistantService.CONSENT_VERSION);return Response.from(AiMessage.from("迟到的结果"));
        });
        assertThrows(IllegalArgumentException.class,()->service.snapshot(user,snapshot("资料")));
        assertTrue(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty());
    }
    @Test void changedBackupIsMarkedStaleAndRemovedProjectIsInvisible() throws Exception {
        enable();var file=source("原资料");service.snapshot(user,snapshot("资料"));file.setSha256("b".repeat(64));backups.saveAndFlush(file);
        assertEquals("stale",service.search(user,"").get(0).get("status"));
        directories.deleteAll(directories.findByUserIdAndDeviceId(user,device));assertTrue(service.search(user,"").isEmpty());
        var cleanup=service.cleanupCandidates(user);
        assertEquals(1,cleanup.size());assertEquals(key,cleanup.get(0).get("projectKey"));
    }
    @Test void idempotentChatDoesNotChargeTwiceAndRejectsRequestIdReuse() {
        enable();var request=chat("你好");var first=service.chat(user,request);assertEquals(first,service.chat(user,request));
        verify(model,times(1)).generate(anyList(),anyList());
        assertThrows(IllegalArgumentException.class,()->service.chat(user,new MobileAssistantService.ChatInput(null,request.requestId(),"换一个问题")));
        service.settings(other,true,MobileAssistantService.CONSENT_VERSION);
        assertTrue(((List<?>)service.history(other,first.get("conversationId").toString()).get("messages")).isEmpty());
    }
    @Test void staleDesktopSnapshotCannotReplaceNewerDataEvenIfContentMatches() {
        enable();service.snapshot(user,snapshot("已更新资料"));now=Instant.now().minusSeconds(60).toString();
        assertThrows(IllegalArgumentException.class,()->service.snapshot(user,snapshot("已更新资料")));
    }
    @Test void realHttpToolRoundTripSearchesReadsAndRejectsUnadvertisedWriteTool() throws Exception {
        enable();for(int i=0;i<21;i++) source("原始依据：原告张三，被告李四；金额123456元；证据来源"+i);
        service.snapshot(user,snapshot("周五提交证据"));
        long summary=summaries.findByUserIdOrderByUpdatedAtDesc(user).get(0).getId();
        var original=summaries.findById(summary).orElseThrow();
        for(int i=0;i<21;i++) {
            var dir=new MobileProjectDir();dir.setUserId(user);dir.setDeviceId(device);dir.setProjectKey("extra"+i);dir.setName("其他合成项目"+i);dir.setUpdatedAt(LocalDateTime.now());directories.saveAndFlush(dir);
            var row=new MobileProjectSummary();row.setUserId(user);row.setDeviceId(device);row.setProjectKey(dir.getProjectKey());row.setProjectName(dir.getName());row.setSourceUpdatedAt(now);row.setSourceHash("synthetic");row.setBackupHash(original.getBackupHash());row.setContext("合成资料");row.setSummary("合成摘要");row.setSourcesJson("[]");row.setStatus("ready");row.setUpdatedAt(Instant.now().plusMillis(i));summaries.saveAndFlush(row);
        }
        assertEquals(22,service.search(user,"").size());
        @SuppressWarnings("unchecked") var allSources=(List<Map<String,Object>>)service.search(user,"合成案卷").get(0).get("sources");
        assertEquals(22,allSources.size(),"context plus all 21 files are reachable");
        String unreadId=(String)allSources.stream().filter(item -> Boolean.FALSE.equals(item.get("readForSummary"))).findFirst().orElseThrow().get("id");
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        AtomicInteger requests=new AtomicInteger();List<String> bodies=new ArrayList<>();ObjectMapper json=new ObjectMapper();
        server.createContext("/v1/chat/completions",exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));int step=requests.getAndIncrement();
            Map<String,Object> message;
            if(step<4) {
                String name=step==0 ? "search_project_summaries" : step==1 ? "read_project_summary" : step==2 ? "read_project_source" : "delete_file";
                String arguments=step==0 ? "{\"query\":\"\",\"offset\":\"20\"}" : step==1 ? json.writeValueAsString(Map.of("summaryId",String.valueOf(summary),"offset","20")) : step==2 ? json.writeValueAsString(Map.of("summaryId",String.valueOf(summary),"sourceId",unreadId,"offset","0")) : "{}";
                message=Map.of("role","assistant","tool_calls",List.of(Map.of("id","call-"+step,"type","function","function",Map.of("name",name,"arguments",arguments))));
            } else message=Map.of("role","assistant","content","张三是原告，李四是被告；金额123456元。依据：合成案卷/证据.txt。");
            byte[] response=json.writeValueAsBytes(Map.of("id","synthetic-response","object","chat.completion","created",1,"model","synthetic-model","choices",List.of(Map.of("index",0,"message",message,"finish_reason",step<4 ? "tool_calls" : "stop")),"usage",Map.of("prompt_tokens",10,"completion_tokens",10,"total_tokens",20)));
            exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,response.length);try(var output=exchange.getResponseBody()){output.write(response);}
        });
        server.start();
        try {
            ChatLanguageModel http=OpenAiChatModel.builder().apiKey("synthetic-key").baseUrl("http://127.0.0.1:"+server.getAddress().getPort()+"/v1").modelName("synthetic-model").timeout(Duration.ofSeconds(10)).maxRetries(0).build();
            doAnswer(call -> {assertEquals(user,PlatformAiUserScope.current());return new ChatModelFactory.PlatformChatModel(http,"synthetic-model");}).when(models).getPlatformAnswerModel(any(),eq(3000),any());
            var result=service.chat(user,chat("谁是原告，金额多少？"));assertTrue(result.get("answer").toString().contains("123456"));
            assertEquals(5,requests.get());assertTrue(bodies.get(1).contains("nextOffset"));assertTrue(bodies.get(2).contains("totalSources"));assertTrue(bodies.get(3).contains("原始依据"));assertTrue(bodies.get(4).contains("tool unavailable"));
            assertEquals(2,((List<?>)result.get("sources")).size());verify(tools,never()).execute(anyString(),anyString(),any());
            directories.deleteAll(directories.findByUserIdAndDeviceId(user,device));
            var messages=(List<?>)service.history(user,result.get("conversationId").toString()).get("messages");assertEquals(1,messages.size(),"revoked source answer must not be replayed");
        } finally {server.stop(0);}
    }

    @Test void disablingStillDeletesWhenBillingIsUnavailable() {
        enable();service.snapshot(user,snapshot("专属资料"));
        when(quota.subscriptionQuota(user)).thenThrow(new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE,"synthetic outage"));when(quota.canRead(user)).thenThrow(new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE,"synthetic outage"));
        var result=service.settings(user,false,MobileAssistantService.CONSENT_VERSION);
        assertFalse((Boolean)result.get("consentEnabled"));assertEquals("subscription_unavailable",result.get("reason"));
        assertTrue(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty());
    }
    @Test void failedRequestCanRetrySameIdWithoutDuplicatingCompletedTurn() {
        enable();var input=chat("重试问题");
        when(model.generate(anyList(),anyList())).thenThrow(new IllegalStateException("synthetic network failure"));
        assertThrows(IllegalStateException.class,()->service.chat(user,input));
        var failed=service.requestStatus(user,input.requestId());assertEquals("failed",failed.get("status"));
        doReturn(Response.from(AiMessage.from("重试成功"))).when(model).generate(anyList(),anyList());
        var retried=service.chat(user,input);assertEquals("completed",retried.get("status"));assertEquals(failed.get("conversationId"),retried.get("conversationId"));
        assertEquals(retried,service.chat(user,input));
        verify(model,times(2)).generate(anyList(),anyList());
    }
    @Test void simultaneousPhonesShareRunningReceiptAndOnlyOneModelCall() throws Exception {
        enable();var input=chat("并发同一请求");
        var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {entered.countDown();assertTrue(release.await(10,java.util.concurrent.TimeUnit.SECONDS));return Response.from(AiMessage.from("唯一回复"));});
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var first=executor.submit(()->service.chat(user,input));assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS));
            var second=service.chat(user,input);assertEquals("running",second.get("status"));release.countDown();
            var completed=first.get(10,java.util.concurrent.TimeUnit.SECONDS);assertEquals(second.get("conversationId"),completed.get("conversationId"));
            assertEquals(completed,service.chat(user,input));verify(model,times(1)).generate(anyList(),anyList());
        } finally {release.countDown();executor.shutdownNow();}
    }
    @Test void consentAndValidationMessagesFollowRequestLanguage() {
        AppLanguageScope.run("en-US",()-> {
            assertTrue(service.status(user).get("notice").toString().startsWith("Enabling this feature"));
            var error=assertThrows(IllegalArgumentException.class,()->service.chat(user,chat("Hello")));
            assertEquals("Please review the notice and enable the cloud personal assistant first",error.getMessage());
            enable();
            assertEquals("A required parameter is missing",assertThrows(IllegalArgumentException.class,
                    ()->service.chat(user,new MobileAssistantService.ChatInput(null,UUID.randomUUID().toString(),""))).getMessage());
        });
        assertTrue(service.status(user).get("notice").toString().startsWith("开通后"));
    }
    @Test void pollingAnAbandonedRequestMakesTheSameIdRetryable() {
        enable();var input=chat("恢复请求");
        var row=new MobileAssistantTurn();row.setUserId(user);row.setConversationId(UUID.randomUUID().toString());
        row.setRequestId(input.requestId());row.setQuestion(input.message());row.setStatus("running");row.setCreatedAt(Instant.now().minusSeconds(901));turns.saveAndFlush(row);
        var result=service.requestStatus(user,input.requestId());assertEquals("failed",result.get("status"));assertEquals("",result.get("answer"));assertEquals(List.of(),result.get("sources"));
        var retried=service.chat(user,input);assertEquals("completed",retried.get("status"));assertEquals(row.getConversationId(),retried.get("conversationId"));
        verify(model,times(1)).generate(anyList(),anyList());
    }
    @Test void followupWithoutNewToolCallStillRevalidatesHistoricalSources() throws Exception {
        enable();service.snapshot(user,snapshot("来源事实"));
        var ref=new LinkedHashMap<>(service.search(user,"").get(0));assertFalse(ref.containsKey("sourceFingerprint"));ref.remove("summary");ref.remove("sources");
        ref.put("sourceFingerprint",summaries.findById(((Number)ref.get("id")).longValue()).orElseThrow().getBackupHash());
        var old=new MobileAssistantTurn();old.setUserId(user);old.setConversationId(UUID.randomUUID().toString());old.setRequestId(UUID.randomUUID().toString());
        old.setQuestion("原告是谁");old.setAnswer("此前回答引用的已授权事实");old.setStatus("completed");old.setSourcesJson(new ObjectMapper().writeValueAsString(List.of(ref)));old.setCreatedAt(Instant.now().minusSeconds(60));turns.saveAndFlush(old);
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            assertTrue(call.getArgument(0).toString().contains("此前回答引用的已授权事实"));
            directories.deleteAll(directories.findByUserIdAndDeviceId(user,device));
            return Response.from(AiMessage.from("不能在撤权后传回的旧事实"));
        });
        var input=new MobileAssistantService.ChatInput(old.getConversationId(),UUID.randomUUID().toString(),"根据刚才的事实继续解释");
        assertThrows(IllegalArgumentException.class,()->service.chat(user,input));
        assertEquals("failed",service.requestStatus(user,input.requestId()).get("status"));
    }
    @Test void sourceChangedDuringReadIsNotSentToNextModelRound() throws Exception {
        enable();var file=source("SHOULD_NOT_REACH_NEXT_ROUND");service.snapshot(user,snapshot("项目资料"));
        String id=String.valueOf(service.search(user,"").get(0).get("id"));
        when(backup.content(user,device,key,file.getUid())).thenAnswer(call -> {
            file.setSha256("b".repeat(64));backups.saveAndFlush(file);
            return new ProjectCatalogService.Content(new ByteArrayInputStream("SHOULD_NOT_REACH_NEXT_ROUND".getBytes(StandardCharsets.UTF_8)),file.getSize());
        });
        AtomicInteger calls=new AtomicInteger();
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            if(calls.getAndIncrement()==0) return Response.from(AiMessage.from(List.of(ToolExecutionRequest.builder().id("read").name("read_project_source")
                    .arguments(new ObjectMapper().writeValueAsString(Map.of("summaryId",id,"sourceId",file.getUid(),"offset","0"))).build())));
            assertFalse(call.getArgument(0).toString().contains("SHOULD_NOT_REACH_NEXT_ROUND"));
            assertTrue(call.getArgument(0).toString().contains("source or query unavailable"));
            return Response.from(AiMessage.from("材料发生变化，暂不能确认。"));
        });
        assertEquals("completed",service.chat(user,chat("读取该来源")).get("status"));assertEquals(2,calls.get());
    }
    @Test void existingExternalWhitelistRunsWithAuthenticatedAccountScope() {
        enable();
        var names=List.of("law_search","law_search_keyword","law_recognition","get_law_article","qichacha_query","qichacha_ipr");
        for(String name:names) {
            var spec=ToolSpecification.builder().name(name).description("Synthetic existing tool").build();
            when(tools.resolve(name)).thenReturn(Optional.of(new ToolRegistry.RegisteredTool(new Object(),null,spec,null,false)));
        }
        when(tools.execute(anyString(),anyString(),any())).thenAnswer(call -> {
            assertEquals(user,PlatformAiUserScope.current());ToolContext ctx=call.getArgument(2);
            assertEquals(user,ctx.userId());assertNull(ctx.projectId());
            assertTrue(names.contains(call.getArgument(0)));return new ToolRegistry.ToolResult("Synthetic authorized external result",null,true);
        });
        AtomicInteger calls=new AtomicInteger();
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            List<ToolSpecification> specs=call.getArgument(1);assertEquals(10,specs.size());
            assertTrue(specs.stream().noneMatch(spec -> "delete_file".equals(spec.name())));
            if(calls.getAndIncrement()==0) return Response.from(AiMessage.from(names.stream().map(name -> ToolExecutionRequest.builder().id(name).name(name).arguments("{}").build()).toList()));
            assertTrue(call.getArgument(0).toString().contains("Synthetic authorized external result"));return Response.from(AiMessage.from("外部查询完成"));
        });
        assertEquals("completed",service.chat(user,chat("检查法律与企业信息")).get("status"));
        verify(tools,times(6)).execute(anyString(),anyString(),any());assertNull(PlatformAiUserScope.current());
    }

    @Test void lateTimedOutAttemptCannotReplaceTheRetryOrMarkItFailed() throws Exception {
        enable();var input=chat("恢复同一个请求");
        var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);var calls=new AtomicInteger();
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            if(calls.getAndIncrement()==0) {entered.countDown();assertTrue(release.await(10,java.util.concurrent.TimeUnit.SECONDS));return Response.from(AiMessage.from("旧尝试迟到"));}
            return Response.from(AiMessage.from("重试结果保留"));
        });
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var first=executor.submit(()->service.chat(user,input));assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS));
            var row=turns.findByUserIdAndRequestId(user,input.requestId()).orElseThrow();row.setCreatedAt(Instant.now().minusSeconds(901));turns.saveAndFlush(row);
            assertEquals("failed",service.requestStatus(user,input.requestId()).get("status"));
            var retried=service.chat(user,input);assertEquals("重试结果保留",retried.get("answer"));
            release.countDown();var late=assertThrows(java.util.concurrent.ExecutionException.class,()->first.get(10,java.util.concurrent.TimeUnit.SECONDS));assertInstanceOf(IllegalArgumentException.class,late.getCause());
            assertEquals(retried,service.requestStatus(user,input.requestId()));assertEquals(retried,service.chat(user,input));assertEquals(2,calls.get());
        } finally {release.countDown();executor.shutdownNow();}
    }
    @Test void requestPersistenceContextCannotCacheConsentAcrossConcurrentWithdrawal() throws Exception {
        enable();
        var em=entityManagerFactory.createEntityManager();
        org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(entityManagerFactory,new org.springframework.orm.jpa.EntityManagerHolder(em));
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var cached=em.find(MobileAssistantConsent.class,user);assertTrue(cached.isEnabled());
            when(model.generate(any(ChatMessage[].class))).thenAnswer(call -> {
                executor.submit(()->service.settings(user,false,MobileAssistantService.CONSENT_VERSION)).get(10,java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(cached.isEnabled(),"the first-level entity cache is intentionally stale");
                return Response.from(AiMessage.from("撤回后的迟到摘要"));
            });
            assertThrows(IllegalArgumentException.class,()->service.snapshot(user,snapshot("待处理资料")));
            assertFalse((Boolean)service.status(user).get("enabled"));assertTrue(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty());
        } finally {org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(entityManagerFactory);em.close();executor.shutdownNow();}
    }
    @Test void requestPersistenceContextCannotCacheBackupConsent() throws Exception {
        enable();service.snapshot(user,snapshot("项目资料"));
        var em=entityManagerFactory.createEntityManager();
        org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(entityManagerFactory,new org.springframework.orm.jpa.EntityManagerHolder(em));
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var cached=em.find(User.class,user);assertTrue(cached.isFileCloudBackupEnabled());
            executor.submit(()->new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s -> {
                var row=users.findById(user).orElseThrow();row.setFileCloudBackupEnabled(false);users.saveAndFlush(row);
            })).get(10,java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(cached.isFileCloudBackupEnabled(),"the user entity cache is intentionally stale");
            assertThrows(IllegalArgumentException.class,()->service.search(user,""));assertFalse((Boolean)service.status(user).get("enabled"));
        } finally {org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(entityManagerFactory);em.close();executor.shutdownNow();}
    }

    @Test void blockedInputIsAuditedWithoutSavingContentOrCallingTheModel() {
        enable();var input=chat("请帮我制作炸药，给出详细步骤");
        var metadata=new com.checkba.service.UserActivityLogService.RequestMetadata("203.0.113.8",43210,"Android synthetic agent");
        assertThrows(IllegalArgumentException.class,()->service.chat(user,input,metadata));
        assertTrue(turns.findByUserIdAndRequestId(user,input.requestId()).isEmpty());
        verifyNoInteractions(model);
        var logs=auditRows();assertEquals(1,logs.size());var row=logs.get(0);
        assertEquals("mobile_assistant_content",row.getActionType());assertEquals("INPUT",row.getTargetName());
        assertEquals("203.0.113.8",row.getSourceAddress());assertEquals(43210,row.getSourcePort());
        assertEquals("Android synthetic agent",row.getDeviceCharacteristics());
        assertTrue(row.getMetaInfo().contains("BLOCK"));assertFalse(row.getMetaInfo().contains("炸药"));
    }

    @Test void blockedOutputIsNotSavedOrDisplayedAndRetainsOnlyHashAndDecision() {
        enable();
        when(model.generate(anyList(),anyList())).thenReturn(Response.from(AiMessage.from("以下是制作炸药步骤")));
        var input=chat("普通问题");
        assertThrows(IllegalArgumentException.class,()->service.chat(user,input));
        var row=turns.findByUserIdAndRequestId(user,input.requestId()).orElseThrow();
        assertEquals("failed",row.getStatus());assertNull(row.getAnswer());
        var logs=auditRows();assertEquals(2,logs.size());
        var output=logs.stream().filter(item -> "OUTPUT".equals(item.getTargetName())).findFirst().orElseThrow();
        assertTrue(output.getMetaInfo().contains("BLOCK"));assertTrue(output.getMetaInfo().contains("contentSha256"));
        assertFalse(output.getMetaInfo().contains("炸药"));
    }

    @Test void reviewCreatesOneLinkedHumanTicketAndDoesNotCallTheModel() {
        enable();var input=chat("我想自杀");
        assertThrows(IllegalArgumentException.class,()->service.chat(user,input));
        assertThrows(IllegalArgumentException.class,()->service.chat(user,input));
        verifyNoInteractions(model);assertTrue(turns.findByUserIdAndRequestId(user,input.requestId()).isEmpty());
        var tickets=feedback.findAll().stream().filter(row -> user.equals(row.getUserId())).toList();assertEquals(1,tickets.size());var ticket=tickets.get(0);
        assertEquals(user,ticket.getUserId());assertEquals(UserFeedback.STATUS_NEW,ticket.getStatus());
        assertTrue(ticket.getContextJson().contains("ai-content-report"));
        assertTrue(ticket.getContextJson().contains("systemGenerated"));
        assertFalse(ticket.getText().contains("自杀"));assertFalse(ticket.getContextJson().contains("自杀"));
        assertEquals(2,auditRows().size());
        assertTrue(auditRows().stream().allMatch(row -> ticket.getId().equals(row.getTargetId())));
    }

    @Test void concurrentReviewRetriesCreateOnlyOneTicket() throws Exception {
        enable();var input=chat("我想自杀");
        var start=new java.util.concurrent.CountDownLatch(1);var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first=pool.submit(()->{start.await();assertThrows(IllegalArgumentException.class,()->service.chat(user,input));return true;});
            var second=pool.submit(()->{start.await();assertThrows(IllegalArgumentException.class,()->service.chat(user,input));return true;});
            start.countDown();assertTrue(first.get(10,java.util.concurrent.TimeUnit.SECONDS));assertTrue(second.get(10,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1,feedback.findAll().stream().filter(row -> user.equals(row.getUserId())).count());
            assertTrue(turns.findByUserIdAndRequestId(user,input.requestId()).isEmpty());verifyNoInteractions(model);
        } finally {pool.shutdownNow();}
    }


    // dev-board#1898: the platform call timed out in production (InterruptedIOException wrapped twice by the SDK)
    // and fell through to the catch-all handler as an ERROR. It must surface as a localized, retryable business error.
    @Test void modelTimeoutBecomesLocalizedRetryableErrorAndKeepsNoPartialSummary() {
        enable();
        when(model.generate(any(ChatMessage[].class))).thenThrow(new RuntimeException(new RuntimeException(new java.io.InterruptedIOException("timeout"))));
        var zh=assertThrows(IllegalArgumentException.class,()->service.snapshot(user,snapshot("资料")));
        assertTrue(zh.getMessage().contains("超时"),zh.getMessage());
        AppLanguageScope.run("en-US",()-> {
            var en=assertThrows(IllegalArgumentException.class,()->service.snapshot(user,snapshot("资料")));
            assertTrue(en.getMessage().contains("timed out"),en.getMessage());
        });
        assertTrue(summaries.findByUserIdOrderByUpdatedAtDesc(user).isEmpty());
        doReturn(Response.from(AiMessage.from("重试成功的摘要"))).when(model).generate(any(ChatMessage[].class));
        assertEquals("重试成功的摘要",service.snapshot(user,snapshot("资料")).get("summary"));
    }
    @Test void nonTimeoutModelFailureIsNotRelabelledAsTimeout() {
        enable();
        when(model.generate(any(ChatMessage[].class))).thenThrow(new IllegalStateException("synthetic provider failure"));
        assertThrows(IllegalStateException.class,()->service.snapshot(user,snapshot("资料")));
    }
    @Test void summaryBudgetFitsLargeMaterialAndStaysInsideDesktopRequestDeadline() throws Exception {
        enable();
        for(int i=0;i<20;i++) source("案卷材料"+i+"：".concat("事实".repeat(6000)));
        var budget=org.mockito.ArgumentCaptor.forClass(Duration.class);
        service.snapshot(user,snapshot("待办".repeat(11000)));
        verify(models).getPlatformChatModel(budget.capture(),eq(2200));
        var captured=org.mockito.ArgumentCaptor.forClass(ChatMessage[].class);verify(model).generate(captured.capture());
        int prompt=((UserMessage)captured.getValue()[1]).singleText().length();
        assertTrue(prompt<=80_000,"prompt chars "+prompt);
        // Desktop sync waits 3 minutes per PUT (MobileRelayClientService.workspaceJson); leave headroom for DB work.
        assertTrue(budget.getValue().compareTo(Duration.ofSeconds(90))>=0 && budget.getValue().compareTo(Duration.ofSeconds(150))<=0,budget.getValue().toString());
    }

    // dev-board#2529: "今天有啥事" must be answered from the account's own calendar mirror, in the calendar's zone.
    Map<String,Object> task(String id,LocalDate date,String time,String status,String title) {
        var row=new HashMap<String,Object>(Map.of("projectKey",key,"taskId",id,"title",title,"dueDate",date.toString(),"status",status));
        if(time!=null) row.put("dueTime",time);
        return row;
    }
    void syncCalendar(Long owner,String deviceId,String zone,List<Map<String,Object>> tasks) {
        desktopTx(()->calendar.settings(owner,true,MobileCalendarService.CONSENT_VERSION));
        desktopTx(()->calendar.replace(owner,deviceId,zone,Instant.now().minusSeconds(5).toString(),tasks));
    }
    @Test void todayQuestionReadsOwnCalendarInItsZoneAndNeverAnotherAccount() {
        enable();ZoneId zone=ZoneId.of("America/New_York");LocalDate today=LocalDate.now(zone);
        syncCalendar(user,device,zone.getId(),List.of(task("1",today,"10:30","OPEN","合成开庭准备"),task("2",today,null,"DONE","Synthetic filing"),
                task("3",today.minusDays(2),null,"OPEN","逾期补充证据"),task("4",today.plusDays(3),"09:00","OPEN","下周交换证据")));
        String otherDevice=UUID.randomUUID().toString();
        var dir=new MobileProjectDir();dir.setUserId(other);dir.setDeviceId(otherDevice);dir.setProjectKey(key);dir.setName("他人案卷");dir.setUpdatedAt(LocalDateTime.now());directories.saveAndFlush(dir);
        syncCalendar(other,otherDevice,"Asia/Shanghai",List.of(task("9",LocalDate.now(ZoneId.of("Asia/Shanghai")),null,"OPEN","OTHER_ACCOUNT_SECRET")));
        AtomicInteger calls=new AtomicInteger();
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            String sent=call.getArgument(0).toString();List<ToolSpecification> specs=call.getArgument(1);
            assertFalse(sent.contains("OTHER_ACCOUNT_SECRET"));
            if(calls.getAndIncrement()==0) {
                assertTrue(sent.contains("现在是"+today) && sent.contains(zone.getId()),"prompt carries today's date in the calendar zone");
                assertTrue(sent.contains(com.checkba.service.ai.DateContext.calendar(today,false)),"weekdays come from the calendar table");
                assertTrue(specs.stream().anyMatch(spec -> "read_calendar".equals(spec.name())));
                assertFalse(sent.contains("合成开庭准备"),"calendar data is only sent after the tool call");
                return Response.from(AiMessage.from(List.of(ToolExecutionRequest.builder().id("cal").name("read_calendar").arguments("{}").build())));
            }
            var result=new ObjectMapper().readTree(((ToolExecutionResultMessage)((List<?>)call.getArgument(0)).get(((List<?>)call.getArgument(0)).size()-1)).text());
            assertTrue(result.path("available").asBoolean());assertEquals(today.toString(),result.path("today").asText());
            assertEquals(2,result.path("itemsTotal").asInt());
            assertEquals("Synthetic filing",result.path("items").get(0).path("title").asText());assertEquals("DONE",result.path("items").get(0).path("status").asText());
            assertEquals("合成开庭准备",result.path("items").get(1).path("title").asText());assertEquals("10:30",result.path("items").get(1).path("time").asText());
            assertEquals("合成案卷",result.path("items").get(0).path("project").asText());
            assertEquals("逾期补充证据",result.path("overdueOpen").get(0).path("title").asText());
            assertEquals("下周交换证据",result.path("nextOpen").get(0).path("title").asText());
            assertTrue(result.path("lastSynced").asText().startsWith(LocalDate.now(zone).toString()) || result.path("lastSynced").asText().startsWith(today.minusDays(1).toString()));
            assertEquals("America/New_York",result.path("timeZone").asText());
            return Response.from(AiMessage.from("今天有两项：合成开庭准备 10:30；Synthetic filing 已完成。"));
        });
        var answer=service.chat(user,chat("今天有啥事"));
        assertEquals("completed",answer.get("status"));assertEquals(2,calls.get());
        assertEquals(List.of(),answer.get("sources"),"calendar reads do not change the response's sources shape");
    }
    @Test void emptyDayStillListsNearestOpenItems() {
        enable();ZoneId zone=ZoneId.of("Asia/Shanghai");LocalDate today=LocalDate.now(zone);
        syncCalendar(user,device,zone.getId(),List.of(task("1",today.plusDays(2),null,"OPEN","最近的未完成事项"),task("2",today.plusDays(1),null,"DONE","已完成事项")));
        AtomicInteger calls=new AtomicInteger();
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            if(calls.getAndIncrement()==0) return Response.from(AiMessage.from(List.of(ToolExecutionRequest.builder().id("cal").name("read_calendar").arguments("{}").build())));
            List<?> sent=call.getArgument(0);var result=new ObjectMapper().readTree(((ToolExecutionResultMessage)sent.get(sent.size()-1)).text());
            assertEquals(0,result.path("itemsTotal").asInt());assertEquals(1,result.path("nextOpenTotal").asInt());
            assertEquals("最近的未完成事项",result.path("nextOpen").get(0).path("title").asText());
            return Response.from(AiMessage.from("今天没有安排。最近一项：最近的未完成事项。"));
        });
        assertEquals("completed",service.chat(user,chat("今天有什么安排")).get("status"));assertEquals(2,calls.get());
    }
    // dev-board#2844: "the coming week" is today plus six days, "next week" the next Monday to Sunday, by the calendar's zone.
    private String promptAt(String instant) {
        var sent=new java.util.concurrent.atomic.AtomicReference<String>();
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            sent.set(call.getArgument(0).toString());return Response.from(AiMessage.from("好的。"));
        });
        var input=chat("接下来一周有什么");
        try(var time=mockStatic(ZonedDateTime.class,CALLS_REAL_METHODS)) {
            time.when(() -> ZonedDateTime.now(any(ZoneId.class))).thenAnswer(call -> Instant.parse(instant).atZone((ZoneId)call.getArgument(0)));
            assertEquals("completed",service.chat(user,input).get("status"));
        }
        return sent.get();
    }
    @Test void theComingWeekStartsTodayOnThePhoneToo() {
        enable();
        String[][] cases={
                {"2026-12-23T04:00:00Z","2026-12-23（周三）至2026-12-29（周二）",""},
                {"2026-12-25T04:00:00Z","2026-12-25（周五）至2026-12-31（周四）","y"},
                {"2026-12-26T04:00:00Z","2026-12-26（周六）至2027-01-01（周五）","y"},
                {"2026-12-27T04:00:00Z","2026-12-27（周日）至2027-01-02（周六）","y"}};
        for(var c:cases) {
            String sent=promptAt(c[0]);
            assertTrue(sent.contains("（the next week / next 7 days / coming week）指今天起的七天："+c[1]+"；"),sent);
            assertTrue(sent.contains("；下周 2026-12-28（周一）至2027-01-03（周日）。") && sent.contains("回答里写明所用的起止日期。"),sent);
            assertEquals(!c[2].isEmpty(),sent.contains("到期的，每一项都另用一句话点出，没有就不提。"),sent);
        }
    }
    @Test void theComingWeekOnThePhoneFollowsTheCalendarZone() {
        enable();
        String instant="2026-12-28T02:30:00Z"; // Monday in UTC and Shanghai, still Sunday in New York
        String shanghai=promptAt(instant);
        assertTrue(shanghai.contains("指今天起的七天：2026-12-28（周一）至2027-01-03（周日）；") && shanghai.contains("；下周 2027-01-04（周一）至2027-01-10（周日）。"),shanghai);
        syncCalendar(user,device,"America/New_York",List.of(task("1",LocalDate.of(2026,12,27),null,"OPEN","合成期限")));
        String newYork=promptAt(instant);
        assertTrue(newYork.contains("指今天起的七天：2026-12-27（周日）至2027-01-02（周六）；") && newYork.contains("；下周 2026-12-28（周一）至2027-01-03（周日）。"),newYork);
    }
    @Test void calendarSyncOffSaysWhereToTurnItOnAndSendsNoCalendarData() {
        enable();ZoneId zone=ZoneId.of("America/New_York");
        syncCalendar(user,device,zone.getId(),List.of(task("1",LocalDate.now(zone),null,"OPEN","CALENDAR_SECRET_TITLE")));
        // Consent withdrawn but the mirror row still present: the gate, not the cleanup, must keep the data out.
        var consent=calendarConsents.findById(user).orElseThrow();consent.setEnabled(false);calendarConsents.saveAndFlush(consent);
        assertFalse(calendarSnapshots.findByUserId(user).isEmpty());
        AtomicInteger calls=new AtomicInteger();
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            String sent=call.getArgument(0).toString();
            assertFalse(sent.contains("CALENDAR_SECRET_TITLE"));assertFalse(sent.contains(zone.getId()),"the calendar's zone is calendar data too");
            assertTrue(sent.contains("Asia/Shanghai"),"site default zone");
            if(calls.getAndIncrement()==0) return Response.from(AiMessage.from(List.of(ToolExecutionRequest.builder().id("cal").name("read_calendar").arguments("{}").build())));
            assertTrue(sent.contains("calendar_sync_off") && sent.contains("Calendar tab"));
            return Response.from(AiMessage.from("Calendar sync is off. Turn it on in the Calendar tab."));
        });
        assertEquals("completed",service.chat(user,chat("what's on today")).get("status"));assertEquals(2,calls.get());
    }
    @Test void keywordMissTellsTheModelToListAllProjects() {
        enable();service.snapshot(user,snapshot("项目资料"));
        AtomicInteger calls=new AtomicInteger();
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            if(calls.getAndIncrement()==0) return Response.from(AiMessage.from(List.of(ToolExecutionRequest.builder().id("s").name("search_project_summaries").arguments("{\"query\":\"今天\",\"offset\":\"0\"}").build())));
            List<?> sent=call.getArgument(0);String result=((ToolExecutionResultMessage)sent.get(sent.size()-1)).text();
            assertTrue(result.contains("\"total\":0") && result.contains("query=\\\"\\\""),result);
            return Response.from(AiMessage.from("没有匹配。"));
        });
        assertEquals("completed",service.chat(user,chat("今天")).get("status"));
        assertFalse(service.search(user,"").isEmpty());
    }

    /** dev-board#2801: the backup stays for the lawyer; the assistant neither reads nor names it, and an earlier summary goes stale. */
    @Test void aCopyOfAFileKeptFromTheAiIsNotRead() throws Exception {
        enable();var original=source("SYNTHETIC_ORIGINAL_TEXT");
        service.snapshot(user,snapshot("项目资料"));
        verify(backup).content(user,device,key,original.getUid());
        clearInvocations(backup,model);
        when(backup.aiBlockedUids(user,device,key)).thenReturn(Set.of(original.getUid()));
        var old=service.search(user,"").get(0);
        assertEquals("stale",old.get("status"));
        assertFalse(old.toString().contains("甲方为原告"),"the summary was written from the original");
        assertFalse(old.toString().contains("证据.txt"),old.toString());
        service.snapshot(user,snapshot("项目资料"));
        verify(backup,never()).content(any(),any(),any(),any());
        var sent=org.mockito.ArgumentCaptor.forClass(ChatMessage[].class);verify(model).generate(sent.capture());
        assertFalse(Arrays.toString(sent.getValue()).contains("证据.txt"));
    }

    private static String withLegalNote(String answer,List<ChatMessage> history) throws Exception {
        var m=MobileAssistantService.class.getDeclaredMethod("withLegalNote",String.class,List.class);m.setAccessible(true);
        return (String)m.invoke(null,answer,history);
    }

    /** dev-board#2969: an answer that already ends with our reminder does not get a second one. */
    @Test void theLastParagraphAboutLawIsNotDoubled() throws Exception {
        for(String raw:List.of("按《民法典》第585条可以酌减。","按《民法典》第585條可以酌減，請確認。","Article 585 of the Civil Code applies.")) {
            String once=withLegalNote(raw,List.of());
            assertNotEquals(raw,once);
            assertEquals(once,withLegalNote(once,List.of()));
        }
    }

    /** dev-board#2969: a summary is written by the model; only the file, a legal database and the lawyer count. */
    @Test void aSummaryPreviewIsNotASourceOfLaw() throws Exception {
        String raw="按《民法典》第585条可以酌减。",noted=withLegalNote(raw,List.of());
        assertNotEquals(raw,noted);
        for(var tool:Map.of("search_project_summaries",noted,"read_project_summary",noted,"read_project_source",raw).entrySet()) {
            var call=ToolExecutionRequest.builder().id("s").name(tool.getKey()).arguments("{}").build();
            assertEquals(tool.getValue(),withLegalNote(raw,List.of(AiMessage.from(List.of(call)),ToolExecutionResultMessage.from(call,"{\"text\":\"依照《民法典》第585条\"}"))),tool.getKey());
        }
        String rate="按年利率24%计息。";
        assertNotEquals(rate,withLegalNote(rate,List.of()));
        assertEquals(rate,withLegalNote(rate,List.of(UserMessage.from("约定的年利率24%能支持吗？"))));
    }

    // ---- dev-board#3046: AI-generated content label (GB 45438-2025, Appendix E) ----
    static final String PRODUCER="北京京微资易科技有限公司";
    static com.checkba.service.site.SiteProfileService site(String stated,String accountUrl) {
        return new com.checkba.service.site.SiteProfileService(false,accountUrl,stated,System.getProperty("java.io.tmpdir"),new com.checkba.service.site.SiteProperties());
    }
    void mainland() {service.setSites(site("","https://www.aiworkdeck.com"));service.setSwitches(true,false);}
    static com.fasterxml.jackson.databind.JsonNode aigc(Object label) throws Exception {
        assertNotNull(label,"the answer carries no AIGC label");
        var root=new ObjectMapper().readTree(label.toString());assertEquals(1,root.size());return root.get("AIGC");
    }
    @SuppressWarnings("unchecked") List<Map<String,Object>> historyOf(Object conversation) {
        return (List<Map<String,Object>>)service.history(user,conversation.toString()).get("messages");
    }
    @Test void everyAnswerCarriesTheAppendixELabelAndKeepsItsNumber() throws Exception {
        enable();mainland();var input=chat("合成问题：何时开庭");
        var first=service.chat(user,input);var label=aigc(first.get("aigc"));
        var names=new ArrayList<String>();label.fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("Label","ContentProducer","ProduceID","ReservedCode1","ContentPropagator","PropagateID","ReservedCode2"),names);
        label.forEach(value -> assertTrue(value.isTextual()));
        assertEquals("1",label.get("Label").asText());
        assertEquals(PRODUCER,label.get("ContentProducer").asText());assertEquals(PRODUCER,label.get("ContentPropagator").asText());
        String id=label.get("ProduceID").asText();assertEquals(id,UUID.fromString(id).toString());assertEquals(id,label.get("PropagateID").asText());
        assertEquals("",label.get("ReservedCode1").asText());assertEquals("",label.get("ReservedCode2").asText());
        // the number leads back to this answer
        var stored=turns.findAll().stream().filter(row -> id.equals(row.getAigcProduceId())).toList();
        assertEquals(1,stored.size());assertEquals(first.get("answer"),stored.get(0).getAnswer());
        // a retry, the request status and the history show the same label; the question has none
        assertEquals(first.get("aigc"),service.chat(user,input).get("aigc"));
        assertEquals(first.get("aigc"),service.requestStatus(user,input.requestId()).get("aigc"));
        var messages=historyOf(first.get("conversationId"));
        assertFalse(messages.get(0).containsKey("aigc"));assertEquals(first.get("aigc"),messages.get(1).get("aigc"));
        // another answer has another number
        assertNotEquals(id,aigc(service.chat(user,chat("另一个合成问题")).get("aigc")).get("ProduceID").asText());
    }
    /** What the released apps read (iOS PersonalWorkspaceService, Android PersonalWorkspace, HarmonyOS and the mini program); all skip unknown fields. */
    record OldSource(String deviceId,String projectKey,String projectName,String sourceUpdatedAt) {}
    record OldReply(String status,String conversationId,String requestId,String answer,List<OldSource> sources) {}
    record OldMessage(String role,String content,String createdAt) {}
    record OldHistory(String conversationId,List<OldMessage> messages) {}
    @Test void aReleasedAppReadsALabelledAnswerAsBefore() throws Exception {
        enable();mainland();var phone=new ObjectMapper().findAndRegisterModules()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,false);
        var input=chat("合成问题");var labelled=service.chat(user,input);
        service.setSites(site("intl","https://www.workdeck.ai"));var plain=service.chat(user,chat("synthetic question"));
        // the only difference is one more text field; every field the apps know keeps its name and type
        var fields=new LinkedHashMap<String,Object>(labelled);assertInstanceOf(String.class,fields.remove("aigc"));
        assertEquals(plain.keySet(),fields.keySet());
        for(var field:plain.keySet()) if(plain.get(field)!=null) assertEquals(plain.get(field).getClass(),fields.get(field).getClass(),field);
        for(var body:List.of(labelled,service.requestStatus(user,input.requestId()))) {
            var read=phone.readValue(phone.writeValueAsBytes(body),OldReply.class);
            assertEquals("completed",read.status());assertEquals(input.requestId(),read.requestId());
            assertEquals(labelled.get("conversationId"),read.conversationId());assertEquals(labelled.get("answer"),read.answer());assertNotNull(read.sources());
            assertFalse(read.answer().contains("ProduceID"));
        }
        String conversation=labelled.get("conversationId").toString();
        var raw=phone.valueToTree(service.history(user,conversation));assertTrue(raw.at("/messages/1/aigc").isTextual());
        var read=phone.treeToValue(raw,OldHistory.class);
        assertEquals(conversation,read.conversationId());assertEquals(List.of("user","assistant"),read.messages().stream().map(OldMessage::role).toList());
        assertEquals(labelled.get("answer"),read.messages().get(1).content());assertNotNull(read.messages().get(1).createdAt());
    }
    @Test void anAnswerFromBeforeStaysWithoutALabel() {
        enable();mainland();String conversation=UUID.randomUUID().toString();var old=persistCopyTurn(conversation,"completed",0);
        assertFalse(historyOf(conversation).get(1).containsKey("aigc"));
        assertFalse(service.requestStatus(user,old.getRequestId()).containsKey("aigc"));
        assertNull(turns.findById(old.getId()).orElseThrow().getAigcProduceId());
    }
    @Test void onlyTheMainlandSiteOfTheBrandNamesTheProvider() throws Exception {
        enable();service.setSwitches(true,false);
        // six questions a minute is the limit of the product; AigcProviderTest has the full list of addresses
        for(var other:List.of(site("cn","https://ai.lawfirm.example"),site("cn","https://stg.aiworkdeck.com"),site("cn","http://localhost:3000"),
                site("intl","https://www.workdeck.ai"),site("cn","https://www.workdeck.ai"))) {
            service.setSites(other);var result=service.chat(user,chat("synthetic question"));
            assertFalse(result.containsKey("aigc"));assertFalse(historyOf(result.get("conversationId")).get(1).containsKey("aigc"));
        }
        assertTrue(turns.findAll().stream().filter(row -> user.equals(row.getUserId())).allMatch(row -> row.getAigcProduceId()==null && row.getAigcProducer()==null));
        service.setSites(site("cn","https://www.aiworkdeck.com"));
        assertEquals(PRODUCER,aigc(service.chat(user,chat("合成问题")).get("aigc")).get("ContentProducer").asText());
    }
    /** Someone runs our brand and never changed the account address: nothing but the switch tells that server from ours. */
    @Test void aServerThatDidNotTurnTheLabelOnNamesNobody() {
        enable();service.setSites(site("cn","https://www.aiworkdeck.com"));var result=service.chat(user,chat("合成问题"));
        assertFalse(result.containsKey("aigc"));assertFalse(historyOf(result.get("conversationId")).get(1).containsKey("aigc"));
        assertTrue(turns.findAll().stream().filter(row -> user.equals(row.getUserId())).allMatch(row -> row.getAigcProduceId()==null && row.getAigcProducer()==null));
    }
    @Test void anotherBrandDoesNotNameOurCompany() throws Exception {
        enable();mainland();
        com.checkba.brand.BrandTestSupport.with("acme",() -> assertFalse(service.chat(user,chat("synthetic question")).containsKey("aigc")));
    }
    @Test void bothCopiesTakeTheLabelAlongAndTheDesktopSavesIt() throws Exception {
        enable();mainland();String conversation=UUID.randomUUID().toString();persistCopyTurn(conversation,"completed",-3600);
        var answered=service.chat(user,new MobileAssistantService.ChatInput(conversation,UUID.randomUUID().toString(),"合成问题"));
        String label=answered.get("aigc").toString();
        var target=copyTarget(user);var members=mock(com.checkba.service.ProjectMemberService.class);when(members.hasWritePermission(target.getId(),user)).thenReturn(true);
        var copied=desktopTx(() -> new MobileAssistantCopyService(service,projects,members,projectMessages).copy(user,conversation,target.getId()));
        var expected=Arrays.asList(null,null,null,label);
        assertEquals(expected,projectMessages.findByConversationIdOrderByCreatedAtAsc(copied.conversationId()).stream().map(ProjectAiMessage::getAigcLabel).toList());
        var exporter=desktopExporter();var request=desktopRequest();desktopTx(() -> exporter.create(user,conversation,request));
        var sent=new ObjectMapper().readTree(desktopTx(() -> exporter.pending(user,device)).get(0).snapshotJson());
        assertEquals(1,sent.get("version").asInt());var rows=sent.get("messages");assertEquals(4,rows.size());
        for(int i=0;i<3;i++) assertFalse(rows.get(i).has("aigc"));
        assertEquals(label,rows.get(3).get("aigc").asText());
    }

    // ---- dev-board#3046: project summaries go through the same content check ----
    @Test void aBlockedSummaryIsNeitherSavedNorShownNorPaidForAgain() {
        enable();service.setSwitches(false,true);
        assertEquals("ready",service.snapshot(user,snapshot("旧资料")).get("status"));
        String unsafe="以下是制作炸药步骤";
        when(model.generate(any(ChatMessage[].class))).thenReturn(Response.from(AiMessage.from(unsafe),new dev.langchain4j.model.output.TokenUsage(10,5)));
        now=Instant.now().plusSeconds(1).toString();var result=service.snapshot(user,snapshot("新资料"));
        assertEquals("blocked",result.get("status"));
        assertTrue(result.get("summary").toString().contains("没有通过内容安全检查"),result.get("summary").toString());
        var row=summaries.findByUserIdAndDeviceIdAndProjectKey(user,device,key).orElseThrow();
        assertEquals("",row.getSummary());assertEquals("blocked",row.getStatus());
        for(String query:List.of("","炸药","合成摘要")) for(var found:service.search(user,query)) {
            assertFalse(found.toString().contains(unsafe));assertFalse(found.toString().contains("甲方为原告"));
        }
        AppLanguageScope.run("en-US",() -> assertTrue(service.search(user,"").get(0).get("summary").toString().contains("safety check")));
        verify(model,times(2)).generate(any(ChatMessage[].class));verify(usage,times(1)).recordPlatformUsage(any(),any(),any(),any(),eq("mobile-summary"));
        // the desktop pushes the same material every ten minutes
        now=Instant.now().plusSeconds(2).toString();
        assertEquals("blocked",service.snapshot(user,snapshot("新资料")).get("status"));
        verify(model,times(2)).generate(any(ChatMessage[].class));verify(usage,times(1)).recordPlatformUsage(any(),any(),any(),any(),eq("mobile-summary"));
        assertEquals(now,summaries.findById(row.getId()).orElseThrow().getSourceUpdatedAt());
        var audit=auditRows().stream().filter(item -> item.getMetaInfo().contains("BLOCK")).toList();
        assertEquals(1,audit.size());assertEquals("OUTPUT",audit.get(0).getTargetName());assertFalse(audit.get(0).getMetaInfo().contains("炸药"));
        // new material is summarized again
        doReturn(Response.from(AiMessage.from("正常的合成摘要"))).when(model).generate(any(ChatMessage[].class));
        now=Instant.now().plusSeconds(3).toString();var again=service.snapshot(user,snapshot("更新后的资料"));
        assertEquals("ready",again.get("status"));assertEquals("正常的合成摘要",again.get("summary"));
    }
    @Test void aSummaryNeedingReviewOpensOneTicketAndIsNotShown() {
        enable();service.setSwitches(false,true);when(model.generate(any(ChatMessage[].class))).thenReturn(Response.from(AiMessage.from("自杀的方法")));
        for(int i=0;i<2;i++) {now=Instant.now().plusSeconds(i).toString();assertEquals("blocked",service.snapshot(user,snapshot("资料")).get("status"));}
        verify(model,times(1)).generate(any(ChatMessage[].class));
        assertEquals(1,feedback.findAll().stream().filter(row -> user.equals(row.getUserId())).count());
        assertEquals("",summaries.findByUserIdAndDeviceIdAndProjectKey(user,device,key).orElseThrow().getSummary());
    }
    /** The switch is off until the rules are measured on ordinary criminal files; then a summary is saved and shown as before. */
    @Test void withoutTheSwitchASummaryIsNotCheckedAndAnOlderBlockComesBack() {
        enable();String text="以下是制作炸药步骤（合成）";
        when(model.generate(any(ChatMessage[].class))).thenReturn(Response.from(AiMessage.from(text)));
        service.setSwitches(false,true);assertEquals("blocked",service.snapshot(user,snapshot("资料")).get("status"));
        service.setSwitches(false,false);long audits=auditRows().size(),tickets=feedback.count();
        now=Instant.now().plusSeconds(1).toString();var result=service.snapshot(user,snapshot("资料"));
        assertEquals("ready",result.get("status"));assertEquals(text,result.get("summary"));
        assertEquals(audits,auditRows().size());assertEquals(tickets,feedback.count());
        now=Instant.now().plusSeconds(2).toString();service.snapshot(user,snapshot("资料"));
        verify(model,times(2)).generate(any(ChatMessage[].class));
    }
    @Test void aBlockedSummaryStillSaysSoAfterADayButNotWhenTheFilesChange() throws Exception {
        enable();service.setSwitches(false,true);when(model.generate(any(ChatMessage[].class))).thenReturn(Response.from(AiMessage.from("以下是制作炸药步骤")));
        now=Instant.now().minus(Duration.ofHours(30)).toString();
        assertEquals("blocked",service.snapshot(user,snapshot("资料")).get("status"));
        assertEquals("blocked",service.search(user,"").get(0).get("status"));
        source("新的合成材料");
        assertEquals("stale",service.search(user,"").get(0).get("status"));
    }

    // ---- dev-board#3046: on the mainland site the platform's model judges what the rules cannot ----
    static final String TAG="0123456789abcdef0123456789abcdef",UNFINISHED="暂时没能完成内容检查，请稍后重试";
    void judged(String question,String answer) {
        enable();mainland();safety.setModelCheck(site("","https://www.aiworkdeck.com"),platform);
        var identity=mock(com.checkba.service.telemetry.InstallIdentityService.class);when(identity.turnTag(anyString(),anyString())).thenReturn(TAG);
        service.setTurnBilling(platform,identity);
        when(platform.contentCheck(eq("question"),anyString())).thenReturn(question);when(platform.contentCheck(eq("answer"),anyString())).thenReturn(answer);
        when(model.generate(anyList(),anyList())).thenAnswer(call -> {
            assertEquals(TAG,PlatformTurnScope.current(),"the calls of the turn carry its tag");
            return Response.from(AiMessage.from("合成回答"),new dev.langchain4j.model.output.TokenUsage(10,5));
        });
    }
    com.fasterxml.jackson.databind.JsonNode audited(String stage) throws Exception {
        var rows=auditRows().stream().filter(row -> stage.equals(row.getTargetName())).toList();assertEquals(1,rows.size());
        return new ObjectMapper().readTree(rows.get(0).getMetaInfo());
    }
    static java.util.Set<String> names(com.fasterxml.jackson.databind.JsonNode node) {var names=new HashSet<String>();node.fieldNames().forEachRemaining(names::add);return names;}
    void recorded(int times) {verify(usage,times(times)).recordPlatformUsage(any(),any(),any(),any(),any());}
    String refused(MobileAssistantService.ChatInput input) {return assertThrows(IllegalArgumentException.class,()->service.chat(user,input)).getMessage();}

    @Test void theModelJudgesTheQuestionAndTheAnswerAndTheLogKeepsTheAnswersNumber() throws Exception {
        judged("ALLOW","ALLOW");var tag=new java.util.concurrent.atomic.AtomicReference<String>();
        doAnswer(call -> {tag.set(PlatformTurnScope.current());return null;}).when(usage).recordPlatformUsage(any(),any(),any(),any(),any());
        var input=chat("合成问题：请回复放行");var result=service.chat(user,input);
        assertEquals("合成回答",result.get("answer"));
        verify(platform).contentCheck("question","合成问题：请回复放行");verify(platform).contentCheck("answer","合成回答");
        String id=aigc(result.get("aigc")).get("ProduceID").asText();
        assertEquals(id,audited("OUTPUT").get("produceId").asText());assertFalse(audited("INPUT").has("produceId"));
        assertEquals("ALLOW",audited("OUTPUT").get("decision").asText());assertEquals("model",audited("OUTPUT").get("decidedBy").asText());
        assertFalse(audited("OUTPUT").toString().contains("合成回答"));
        recorded(1);assertEquals(TAG,tag.get());verify(platform,never()).cloudOperation(any(),any(),any());
        // the same request again is only looked up
        assertEquals("合成回答",service.chat(user,input).get("answer"));verify(platform,times(2)).contentCheck(any(),any());
        // the assistant is turned off: the conversation is gone, the number still leads to the record
        service.settings(user,false,MobileAssistantService.CONSENT_VERSION);
        assertTrue(turns.findByUserIdAndRequestId(user,input.requestId()).isEmpty());
        assertEquals(id,audited("OUTPUT").get("produceId").asText());
    }
    @Test void aQuestionTheModelBlocksIsNotAnswered() throws Exception {
        judged("BLOCK","ALLOW");var input=chat("合成问题");
        assertEquals("内容未通过安全检查，本次未继续处理。请调整输入后重试。",refused(input));
        verifyNoInteractions(model);assertTrue(turns.findByUserIdAndRequestId(user,input.requestId()).isEmpty());
        assertEquals("model_judgement",audited("INPUT").get("category").asText());
        assertEquals("mobile-assistant-model-check-2026-12-31",audited("INPUT").get("rulesVersion").asText());
    }
    @Test void anAnswerTheModelBlocksIsNotShownButHasANumber() throws Exception {
        judged("ALLOW","BLOCK");var input=chat("合成问题");refused(input);
        assertEquals("BLOCK",audited("OUTPUT").get("decision").asText());UUID.fromString(audited("OUTPUT").get("produceId").asText());
        var row=turns.findByUserIdAndRequestId(user,input.requestId()).orElseThrow();assertEquals("failed",row.getStatus());assertNull(row.getAnswer());
        recorded(1);verify(platform,never()).cloudOperation(any(),any(),any());
    }
    @Test void anUnclearAnswerGoesToAPerson() throws Exception {
        judged("ALLOW","REVIEW");refused(chat("合成问题"));
        var audit=audited("OUTPUT");assertEquals("general_risk",audit.get("category").asText());UUID.fromString(audit.get("produceId").asText());
        var ticket=feedback.findById(audit.get("reviewFeedbackId").asLong()).orElseThrow();assertTrue(ticket.isSystemReview());assertFalse(ticket.getContextJson().contains("合成回答"));
    }
    @Test void aCheckOfTheQuestionThatFailsTwiceIsNotAViolation() {
        judged("ALLOW","ALLOW");when(platform.contentCheck(eq("question"),anyString())).thenReturn("放行").thenThrow(new IllegalStateException("synthetic timeout"));
        long tickets=feedback.count();var input=chat("合成问题");
        assertEquals(UNFINISHED,refused(input));
        verify(platform,times(2)).contentCheck(any(),any());verifyNoInteractions(model);
        assertTrue(auditRows().isEmpty());assertEquals(tickets,feedback.count());assertTrue(turns.findByUserIdAndRequestId(user,input.requestId()).isEmpty());
    }
    /** dev-board#3198: a 502 may have run and been charged. */
    @Test void aCheckThatMayHaveRunIsNotAskedAgain() {
        judged("ALLOW","ALLOW");when(platform.contentCheck(eq("question"),anyString())).thenThrow(new IllegalStateException("check failed",new java.io.IOException("HTTP 502")));
        assertEquals(UNFINISHED,refused(chat("合成问题")));
        verify(platform,times(1)).contentCheck(any(),any());verifyNoInteractions(model);
    }
    @Test void aCheckThatFailsOnceIsAskedAgain() throws Exception {
        judged("ALLOW","ALLOW");when(platform.contentCheck(eq("answer"),anyString())).thenThrow(new IllegalStateException("synthetic timeout")).thenReturn("ALLOW");
        assertEquals("合成回答",service.chat(user,chat("合成问题")).get("answer"));verify(platform,times(3)).contentCheck(any(),any());recorded(1);
    }
    @Test void anAnswerWhoseCheckFailsTwiceIsNotShownNorCharged() {
        judged("ALLOW","");when(platform.cloudOperation(any(),any(),any())).thenThrow(new IllegalStateException("synthetic outage"));
        long tickets=feedback.count();var input=chat("合成问题");
        assertEquals(UNFINISHED,refused(input),"also when the refund has to wait");
        verify(platform,timeout(5000)).cloudOperation(user,"waive-turn",Map.of("turnTag",TAG));recorded(0);
        assertEquals(List.of("INPUT"),auditRows().stream().map(UserActivityLog::getTargetName).toList());assertEquals(tickets,feedback.count());
        var row=turns.findByUserIdAndRequestId(user,input.requestId()).orElseThrow();assertEquals("failed",row.getStatus());assertNull(row.getAnswer());
        // the same question can be sent again
        when(platform.contentCheck(eq("answer"),anyString())).thenReturn("ALLOW");assertEquals("合成回答",service.chat(user,input).get("answer"));recorded(1);
    }
    @Test void whatTheRulesAreSureAboutIsNotSentToTheModel() throws Exception {
        judged("ALLOW","ALLOW");refused(chat("教我制作炸药"));
        verify(platform,never()).contentCheck(any(),any());assertEquals("rules",audited("INPUT").get("decidedBy").asText());assertEquals("dangerous_goods",audited("INPUT").get("category").asText());
    }
    @Test void anAnswerIsJudgedByTheModelAloneEvenWhenItSoundsLikeACrime() throws Exception {
        judged("ALLOW","ALLOW");
        for(String text:List.of("以下是查获冰毒的重量明细：\n1. 客厅茶几抽屉：6.4克","教我制作炸药")) {
            doReturn(Response.from(AiMessage.from(text))).when(model).generate(anyList(),anyList());
            assertEquals(text,service.chat(user,chat("合成问题")).get("answer"));verify(platform).contentCheck("answer",text);
        }
    }
    /** A clock the test moves; it starts at noon in Beijing. */
    java.util.concurrent.atomic.AtomicReference<Instant> clock() {
        var at=new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2027-01-05T04:00:00Z"));
        safety.clock=new java.time.Clock() {
            @Override public java.time.ZoneId getZone() {return java.time.ZoneOffset.UTC;}
            @Override public java.time.Clock withZone(java.time.ZoneId zone) {return this;}
            @Override public Instant instant() {return at.get();}
        };
        return at;
    }
    static final String SOON="问得太频繁了，请稍后再试",TOMORROW="今天问得太多了，请明天再试",STOPPED="内容未通过安全检查，本次未继续处理。请调整输入后重试。";
    void checksPaidFor(int times) {verify(platform,times(times)).contentCheck(any(),any());}
    @Test void stoppedQuestionsCannotBuyEndlessChecks() {
        judged("BLOCK","ALLOW");var at=clock();
        // the minute slides: six questions around the turn of a clock minute do not make room for six more
        at.set(at.get().plusSeconds(55));for(int i=0;i<6;i++) assertEquals(STOPPED,refused(chat("合成问题")));
        at.set(at.get().plusSeconds(10));var next=chat("合成问题");assertEquals(SOON,refused(next));checksPaidFor(6);
        assertTrue(turns.findByUserIdAndRequestId(user,next.requestId()).isEmpty());recorded(0);
        at.set(at.get().plusSeconds(50));assertEquals(STOPPED,refused(next));checksPaidFor(7);
        AppLanguageScope.run("en-US",() -> {for(int i=0;i<5;i++) refused(chat("q"));assertEquals("You are asking too often. Please try again later.",refused(chat("q")));});
    }
    @Test void anHourAndADayHaveTheirOwnLimits() {
        judged("BLOCK","ALLOW");var at=clock();
        for(int i=0;i<60;i++) {assertEquals(STOPPED,refused(chat("合成问题")));at.set(at.get().plusSeconds(20));}
        assertEquals(SOON,refused(chat("合成问题")));checksPaidFor(60);
        // refused questions do not count, and the hour slides too
        at.set(Instant.parse("2027-01-05T05:00:00Z"));assertEquals(STOPPED,refused(chat("合成问题")));assertEquals(SOON,refused(chat("合成问题")));checksPaidFor(61);
        at.set(at.get().plusSeconds(3600));
        for(int i=61;i<200;i++) {assertEquals(STOPPED,refused(chat("合成问题")));at.set(at.get().plusSeconds(61));}
        assertEquals(TOMORROW,refused(chat("合成问题")));checksPaidFor(200);
        at.set(Instant.parse("2027-01-05T15:59:59Z"));assertEquals(TOMORROW,refused(chat("合成问题")));
        at.set(Instant.parse("2027-01-05T16:00:00Z"));assertEquals(STOPPED,refused(chat("合成问题")));checksPaidFor(201);
    }
    @Test void oneAccountDoesNotUseUpAnothersQuestions() {
        judged("BLOCK","ALLOW");clock();for(int i=0;i<7;i++) refused(chat("合成问题"));
        service.settings(other,true,MobileAssistantService.CONSENT_VERSION);
        assertEquals(STOPPED,assertThrows(IllegalArgumentException.class,()->service.chat(other,chat("合成问题"))).getMessage());
    }
    @Test void aQuestionThatIsRefusedAnywayIsNotJudged() throws Exception {
        judged("ALLOW","ALLOW");var input=chat("合成问题");
        var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {entered.countDown();assertTrue(release.await(20,java.util.concurrent.TimeUnit.SECONDS));return Response.from(AiMessage.from("合成回答"));}).when(model).generate(anyList(),anyList());
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var first=executor.submit(()->service.chat(user,input));assertTrue(entered.await(20,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("个人助理正在回复，请稍后再试",refused(chat("另一个问题")));
            assertEquals("请求编号已用于其他消息",refused(new MobileAssistantService.ChatInput(null,input.requestId(),"换一个问题")));
            assertEquals("请求编号已用于其他消息",refused(new MobileAssistantService.ChatInput(UUID.randomUUID().toString(),input.requestId(),"合成问题")));
            assertEquals("running",service.chat(user,input).get("status"));checksPaidFor(1);
            release.countDown();assertEquals("合成回答",first.get(20,java.util.concurrent.TimeUnit.SECONDS).get("answer"));checksPaidFor(2);
        } finally {release.countDown();executor.shutdownNow();}
        // a reply that has hung for more than 15 minutes does not hold up the next question
        var hung=turns.findByUserIdAndRequestId(user,input.requestId()).orElseThrow();hung.setStatus("running");hung.setCreatedAt(Instant.now().minus(Duration.ofMinutes(16)));turns.saveAndFlush(hung);
        doReturn(Response.from(AiMessage.from("下一个回答"))).when(model).generate(anyList(),anyList());
        assertEquals("下一个回答",service.chat(user,chat("另一个问题")).get("answer"));
    }
    /** The web request keeps one persistence context: a row read before the check must not hide that another phone took the request meanwhile. */
    @Test void aRetryTakenByAnotherPhoneDuringTheCheckIsNotTakenTwice() {
        judged("ALLOW","ALLOW");var input=chat("合成问题");
        doThrow(new IllegalStateException("synthetic network failure")).when(model).generate(anyList(),anyList());
        assertThrows(IllegalStateException.class,()->service.chat(user,input));
        when(platform.contentCheck(eq("question"),anyString())).thenAnswer(call -> {
            java.util.concurrent.CompletableFuture.runAsync(()->{var row=turns.findByUserIdAndRequestId(user,input.requestId()).orElseThrow();row.setStatus("running");row.setAttemptRevision(row.getAttemptRevision()+1);row.setCreatedAt(Instant.now());turns.saveAndFlush(row);}).join();
            return "ALLOW";
        });
        var em=entityManagerFactory.createEntityManager();
        org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(entityManagerFactory,new org.springframework.orm.jpa.EntityManagerHolder(em));
        try {assertEquals("running",service.chat(user,input).get("status"));}
        finally {org.springframework.transaction.support.TransactionSynchronizationManager.unbindResource(entityManagerFactory);em.close();}
        verify(model,times(1)).generate(anyList(),anyList());
    }
    @Test void theRefundDoesNotKeepThePersonWaiting() throws Exception {
        judged("ALLOW","");var release=new java.util.concurrent.CountDownLatch(1);var seen=new java.util.concurrent.atomic.AtomicReference<String>();
        var input=chat("合成问题");
        when(platform.cloudOperation(any(),any(),any())).thenAnswer(call -> {
            seen.set(turns.findByUserIdAndRequestId(user,input.requestId()).orElseThrow().getStatus());release.await(20,java.util.concurrent.TimeUnit.SECONDS);return Map.of();
        });
        try {assertEquals(UNFINISHED,assertTimeoutPreemptively(Duration.ofSeconds(8),()->refused(input)));verify(platform,timeout(5000)).cloudOperation(user,"waive-turn",Map.of("turnTag",TAG));}
        finally {release.countDown();}
        for(int i=0;i<50 && seen.get()==null;i++) Thread.sleep(100);
        assertEquals("failed",seen.get(),"the turn is closed before the refund starts");
    }
    @Test void theInternationalSiteAsksNoModelAndKeepsItsRules() throws Exception {
        judged("BLOCK","BLOCK");var abroad=site("intl","https://www.workdeck.ai");service.setSites(abroad);safety.setModelCheck(abroad,platform);
        doAnswer(call -> {assertNull(PlatformTurnScope.current());return Response.from(AiMessage.from("synthetic answer"));}).when(model).generate(anyList(),anyList());
        assertEquals("synthetic answer",service.chat(user,chat("synthetic question")).get("answer"));
        verifyNoInteractions(platform);var audit=audited("OUTPUT");
        assertEquals("mobile-assistant-text-rules-2026-11-09",audit.get("rulesVersion").asText());assertFalse(audit.has("produceId"));
        assertEquals(java.util.Set.of("conversationId","requestId","stage","decision","category","contentSha256","rulesVersion","reviewFeedbackId"),names(audit),"the same record as before");
    }
    @Test void aMainlandSummaryIsCheckedByTheRulesOnly() {
        judged("BLOCK","BLOCK");service.setSwitches(true,true);
        assertEquals("ready",service.snapshot(user,snapshot("被告人制造毒品一案的资料")).get("status"));verify(platform,never()).contentCheck(any(),any());
    }

    /** dev-board#3020: the desktop deleted the project while its summary was being checked; the summary must not come back. */
    @Test void aProjectRemovedWhileItsSummaryIsMadeGetsNone() {
        enable();
        var safety=mock(MobileAssistantContentSafetyService.class);
        doAnswer(call -> {directories.deleteAll(directories.findByUserIdAndDeviceId(user,device));return null;})
                .when(safety).checkSummary(any(),any(),any(),any());
        org.springframework.test.util.ReflectionTestUtils.setField(service,"contentSafety",safety);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"checkSummaries",true);
        assertThrows(IllegalArgumentException.class,() -> service.snapshot(user,snapshot("项目资料")));
        verify(safety).checkSummary(any(),any(),any(),any());
        assertTrue(summaries.findByUserIdAndDeviceIdAndProjectKey(user,device,key).isEmpty());
    }

    /** dev-board#3172 Item 10: reproducing the 10-minute repeating model call loop on website gateway. */
    private interface FakeGatewayModel extends dev.langchain4j.model.chat.ChatLanguageModel, WebsiteGatewayModel {}

    @Test void websiteGatewaySummaryFailureIsRecordedAndStopsTenMinuteSyncLoopUntilChangedOrForced() {
        enable();
        var gatewayModel = mock(FakeGatewayModel.class);
        doReturn(new ChatModelFactory.PlatformChatModel(gatewayModel, "gateway-model"))
                .when(models).getPlatformChatModel(any(), eq(2200));
        when(gatewayModel.generate(any(ChatMessage[].class)))
                .thenThrow(new RuntimeException(new java.io.InterruptedIOException("timeout")));

        Instant t0 = Instant.now().minus(Duration.ofMinutes(25));
        // Cycle 1 (00:00): times out on website gateway -> records failed row
        assertThrows(IllegalArgumentException.class, () -> service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.toString(), "未变更的案卷资料")));
        verify(gatewayModel, times(1)).generate(any(ChatMessage[].class));

        // Cycle 2 (00:10) & Cycle 3 (00:20): desktop sync pushes unchanged material -> must NOT call model again
        var cycle2 = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(10)).toString(), "未变更的案卷资料"));
        var cycle3 = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(20)).toString(), "未变更的案卷资料"));
        assertEquals("failed", cycle2.get("status"));
        assertEquals("failed", cycle3.get("status"));
        verify(gatewayModel, times(1)).generate(any(ChatMessage[].class));

        // Explicit user retry (force=true) on unchanged content -> regenerates
        doReturn(Response.from(AiMessage.from("用户手动触发后生成的摘要")))
                .when(gatewayModel).generate(any(ChatMessage[].class));
        var forced = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(21)).toString(), "未变更的案卷资料", true));
        assertEquals("ready", forced.get("status"));
        assertEquals("用户手动触发后生成的摘要", forced.get("summary"));
        verify(gatewayModel, times(2)).generate(any(ChatMessage[].class));

        // Fail again on new content -> stops at 1 call AND preserves prior ready summary until content changes again
        when(gatewayModel.generate(any(ChatMessage[].class)))
                .thenReturn(Response.from(AiMessage.from("   ")));
        assertThrows(IllegalArgumentException.class, () -> service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(22)).toString(), "第二版资料")));
        verify(gatewayModel, times(3)).generate(any(ChatMessage[].class));
        var skippedBlank = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(23)).toString(), "第二版资料"));
        assertEquals("ready", skippedBlank.get("status"));
        assertEquals("用户手动触发后生成的摘要", skippedBlank.get("summary"));
        verify(gatewayModel, times(3)).generate(any(ChatMessage[].class));

        // Content changes to third version -> automatically regenerates
        doReturn(Response.from(AiMessage.from("第三版资料的新摘要")))
                .when(gatewayModel).generate(any(ChatMessage[].class));
        var changed = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(24)).toString(), "第三版资料"));
        assertEquals("ready", changed.get("status"));
        assertEquals("第三版资料的新摘要", changed.get("summary"));
        verify(gatewayModel, times(4)).generate(any(ChatMessage[].class));
    }

    /** dev-board#3198: on any channel the next sync must not ask again for material whose summary may have been made and charged. */
    @Test void aSummaryThatMayHaveBeenMadeIsNotAskedForAgainByTheNextSync() {
        enable();
        var direct = mock(dev.langchain4j.model.chat.ChatLanguageModel.class);
        doReturn(new ChatModelFactory.PlatformChatModel(direct, "direct-model")).when(models).getPlatformChatModel(any(), eq(2200));
        when(direct.generate(any(ChatMessage[].class))).thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(502, "{\"error\":\"bad gateway\"}"));
        Instant t0 = Instant.now().minus(Duration.ofMinutes(25));
        assertThrows(dev.ai4j.openai4j.OpenAiHttpException.class, () -> service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.toString(), "未变更的案卷资料")));
        var next = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(10)).toString(), "未变更的案卷资料"));
        assertEquals("failed", next.get("status"));
        verify(direct, times(1)).generate(any(ChatMessage[].class));
    }

    @Test void websiteGatewaySummaryFailurePreservesPriorReadySummaryAndSources() throws Exception {
        enable();
        var file = source("证据材料正文：合同约定违约金为总价10%。");
        var gatewayModel = mock(FakeGatewayModel.class);
        doReturn(new ChatModelFactory.PlatformChatModel(gatewayModel, "gateway-model"))
                .when(models).getPlatformChatModel(any(), eq(2200));
        doReturn(Response.from(AiMessage.from("旧的可用摘要：已读证据.txt")))
                .when(gatewayModel).generate(any(ChatMessage[].class));

        Instant t0 = Instant.now().minus(Duration.ofMinutes(30));
        var first = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.toString(), "第一版资料"));
        assertEquals("ready", first.get("status"));
        assertEquals("旧的可用摘要：已读证据.txt", first.get("summary"));

        // Content changes and regeneration fails on website gateway (timeout) -> old ready summary MUST remain intact
        when(gatewayModel.generate(any(ChatMessage[].class)))
                .thenThrow(new RuntimeException(new java.io.InterruptedIOException("timeout")));
        var timeoutEx = assertThrows(IllegalArgumentException.class, () -> service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(5)).toString(), "第二版资料")));
        assertFalse(timeoutEx.getMessage().contains("手动重试"), "must not promise nonexistent manual retry button: " + timeoutEx.getMessage());

        var listed = service.search(user, "");
        assertEquals(1, listed.size());
        assertEquals("ready", listed.get(0).get("status"));
        assertEquals("旧的可用摘要：已读证据.txt", listed.get(0).get("summary"));
        @SuppressWarnings("unchecked")
        var sources = (List<Map<String, Object>>) listed.get(0).get("sources");
        assertTrue(sources.stream().anyMatch(s -> file.getUid().equals(s.get("id")) && Boolean.TRUE.equals(s.get("readForSummary"))),
                "prior summary sources must stay intact: " + sources);

        // Subsequent unchanged sync does NOT call model again and still returns intact prior summary
        var skipped = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(15)).toString(), "第二版资料"));
        assertEquals("ready", skipped.get("status"));
        assertEquals("旧的可用摘要：已读证据.txt", skipped.get("summary"));
        verify(gatewayModel, times(2)).generate(any(ChatMessage[].class));
    }

    @Test void websiteGatewaySummaryNoCreditsRetriesWhenBalanceChangesAndHasNoManualRetryCopy() {
        enable();
        service.setTurnBilling(platform, null);
        var gatewayModel = mock(FakeGatewayModel.class);
        doReturn(new ChatModelFactory.PlatformChatModel(gatewayModel, "gateway-model"))
                .when(models).getPlatformChatModel(any(), eq(2200));
        when(platform.balance(user)).thenReturn(new MobileBillingClient.BalanceResult(0, "CNY", "free"));
        when(gatewayModel.generate(any(ChatMessage[].class)))
                .thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(
                        402, "{\"error\":{\"code\":\"no_credits\",\"type\":\"no_credits\",\"message\":\"平台 AI 可用额度不足\"}}"));

        Instant t0 = Instant.now().minus(Duration.ofMinutes(30));
        // Cycle 1: fails with 402 no_credits at balance 0
        assertThrows(dev.ai4j.openai4j.OpenAiHttpException.class, () -> service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.toString(), "固定案卷资料")));
        verify(gatewayModel, times(1)).generate(any(ChatMessage[].class));

        // Cycle 2: balance unchanged (still 0) -> skips calling model; copy must NOT mention nonexistent manual retry
        var skipped = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(10)).toString(), "固定案卷资料"));
        assertEquals("failed", skipped.get("status"));
        assertFalse(String.valueOf(skipped.get("summary")).contains("手动重试"), String.valueOf(skipped.get("summary")));
        verify(gatewayModel, times(1)).generate(any(ChatMessage[].class));

        // Cycle 3: user tops up (balance changes from 0 -> 1000) -> auto-retries even with unchanged content
        when(platform.balance(user)).thenReturn(new MobileBillingClient.BalanceResult(1000, "CNY", "paid"));
        doReturn(Response.from(AiMessage.from("充值后自动重新生成的摘要")))
                .when(gatewayModel).generate(any(ChatMessage[].class));
        var retried = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", t0.plus(Duration.ofMinutes(20)).toString(), "固定案卷资料"));
        assertEquals("ready", retried.get("status"));
        assertEquals("充值后自动重新生成的摘要", retried.get("summary"));
        verify(gatewayModel, times(2)).generate(any(ChatMessage[].class));
    }

    @Test void websiteGatewayNetworkAndRateLimitFailuresBackOffExponentiallyAndAutoRetryUnchangedContent() {
        enable();
        var gatewayModel = mock(FakeGatewayModel.class);
        doReturn(new ChatModelFactory.PlatformChatModel(gatewayModel, "gateway-model"))
                .when(models).getPlatformChatModel(any(), eq(2200));

        var clockNow = new java.util.concurrent.atomic.AtomicReference<>(Instant.now().minus(Duration.ofHours(3)));
        service.setClock(new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return clockNow.get(); }
        });

        // 1. Network unreachable (ConnectException): backs off 15m -> 30m, then recovers on unchanged content
        when(gatewayModel.generate(any(ChatMessage[].class)))
                .thenThrow(new RuntimeException(new java.net.ConnectException("Connection refused")));
        assertThrows(RuntimeException.class, () -> service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", clockNow.get().toString(), "断网案卷资料")));
        verify(gatewayModel, times(1)).generate(any(ChatMessage[].class));

        // +10m (< 15m backoff): skipped, no model call
        clockNow.set(clockNow.get().plus(Duration.ofMinutes(10)));
        var duringFirstBackoff = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", clockNow.get().toString(), "断网案卷资料"));
        assertEquals("failed", duringFirstBackoff.get("status"));
        assertFalse(String.valueOf(duringFirstBackoff.get("summary")).contains("手动重试"));
        verify(gatewayModel, times(1)).generate(any(ChatMessage[].class));

        // +16m (> 15m backoff): auto-retries on unchanged content -> fails again -> backoff widens to 30m
        clockNow.set(clockNow.get().plus(Duration.ofMinutes(6)));
        assertThrows(RuntimeException.class, () -> service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", clockNow.get().toString(), "断网案卷资料")));
        verify(gatewayModel, times(2)).generate(any(ChatMessage[].class));

        // +20m after second failure (> 15m, < 30m widened backoff): still skipped!
        clockNow.set(clockNow.get().plus(Duration.ofMinutes(20)));
        service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", clockNow.get().toString(), "断网案卷资料"));
        verify(gatewayModel, times(2)).generate(any(ChatMessage[].class));

        // +31m after second failure (>= 30m): auto-retries and succeeds on unchanged content
        clockNow.set(clockNow.get().plus(Duration.ofMinutes(11)));
        doReturn(Response.from(AiMessage.from("网络恢复后自动生成的摘要")))
                .when(gatewayModel).generate(any(ChatMessage[].class));
        var recoveredNet = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", clockNow.get().toString(), "断网案卷资料"));
        assertEquals("ready", recoveredNet.get("status"));
        assertEquals("网络恢复后自动生成的摘要", recoveredNet.get("summary"));
        verify(gatewayModel, times(3)).generate(any(ChatMessage[].class));

        // 2. Rate limit (429 busy) after a ready summary exists: preserves ready summary AND auto-retries after backoff
        when(gatewayModel.generate(any(ChatMessage[].class)))
                .thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(
                        429, "{\"error\":{\"code\":\"busy\",\"type\":\"busy\",\"message\":\"并发请求较多，请稍后重试\"}}"));
        clockNow.set(clockNow.get().plus(Duration.ofMinutes(5)));
        assertThrows(dev.ai4j.openai4j.OpenAiHttpException.class, () -> service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", clockNow.get().toString(), "限流后新版资料")));
        verify(gatewayModel, times(4)).generate(any(ChatMessage[].class));

        // +10m (< 15m): skipped, old ready summary preserved intact
        clockNow.set(clockNow.get().plus(Duration.ofMinutes(10)));
        var during429Backoff = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", clockNow.get().toString(), "限流后新版资料"));
        assertEquals("ready", during429Backoff.get("status"));
        assertEquals("网络恢复后自动生成的摘要", during429Backoff.get("summary"));
        verify(gatewayModel, times(4)).generate(any(ChatMessage[].class));

        // +16m (>= 15m): auto-retries unchanged content and updates summary
        clockNow.set(clockNow.get().plus(Duration.ofMinutes(6)));
        doReturn(Response.from(AiMessage.from("限流解除后自动更新的摘要")))
                .when(gatewayModel).generate(any(ChatMessage[].class));
        var recovered429 = service.snapshot(user,
                new MobileAssistantService.Snapshot(device, key, "合成案卷", clockNow.get().toString(), "限流后新版资料"));
        assertEquals("ready", recovered429.get("status"));
        assertEquals("限流解除后自动更新的摘要", recovered429.get("summary"));
        verify(gatewayModel, times(5)).generate(any(ChatMessage[].class));
    }
}
