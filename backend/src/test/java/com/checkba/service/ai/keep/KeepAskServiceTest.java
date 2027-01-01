// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.keep;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.memory.MatterNames;
import com.checkba.service.ai.memory.document.MemoryDocumentService;
import com.checkba.service.ai.memory.document.MemoryOrganizationGateway;
import com.checkba.service.ai.memory.document.MemorySpaceView;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#2816 第二步：先问，点了才存。真 H2，不套外层事务。 */
@DataJpaTest(properties = {"spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "security.local-mode=true"})
@Import({MemoryDocumentService.class, MatterNames.class, KeepAskService.class, ClientCapabilityService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class KeepAskServiceTest {

    private static final AtomicLong USERS = new AtomicLong(28160);

    @Autowired private KeepAskService service;
    @SpyBean private MemoryDocumentService pages;
    @Autowired private ProjectRepository projects;
    @Autowired private ClientCapabilityService clients;
    @MockBean private ProjectAiMessageService messages;
    @MockBean private ProjectMemberService members;
    @MockBean private AgentRunStateService runs;
    @MockBean private ChatModelFactory models;
    @MockBean private TokenUsageService usage;
    @MockBean private MemoryOrganizationGateway organizations;

    private final ChatLanguageModel model = mock(ChatLanguageModel.class);
    private Long user;
    private Project matter;
    private Project other;

    @BeforeEach
    void aLawyerWithTwoMatters() {
        when(organizations.listSpaces(anyLong())).thenReturn(List.of());
        when(members.hasReadPermission(any(), any())).thenReturn(true);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        user = USERS.incrementAndGet();
        matter = project("青砚文化诉前沟通（远帆印务）", "BLANK");
        other = project("白石餐饮租赁合同审阅", "BLANK");
        when(messages.canUseConversation("c", user)).thenReturn(true);
        history(message("ASSISTANT", "好的。"));
        when(runs.turnModel("c")).thenReturn("ran");
        when(models.suggestionModelId(null, "ran")).thenReturn("ran");
        when(models.modelIdOf(model)).thenReturn("ran");
        when(models.getChatModel(eq("ran"), any(Duration.class), anyInt())).thenReturn(model);
    }

    // ---- 问 ----

    @Test
    void theQuestionIsAskedOnceAndNothingIsStored() {
        splits("{\"text\":\"写函一律用“贵公司”。\",\"names\":[],\"fact\":false}", "{\"text\":\"给青砚的函不写“违约”\",\"names\":[],\"fact\":false}", "{\"text\":\"首期款为 61,000 元\",\"names\":[],\"fact\":false}", "{\"text\":\"先发给赵一看\",\"names\":[\"赵一\"],\"fact\":false}");
        said("以后写函都用贵公司");

        KeepAskService.Question q = service.question(user, "c");

        assertEquals(List.of("写函一律用“贵公司”", "给青砚的函不写“违约”", "首期款为 61,000 元", "先发给赵一看"), q.lines().stream().map(KeepAskService.Line::text).toList());
        assertEquals(List.of(false, true, true, true), q.lines().stream().map(KeepAskService.Line::here).toList());
        assertFalse(q.allMatters() || q.none());
        assertFalse(q.direct());
        assertEquals(0, stored(), "nothing is stored before the lawyer says yes");
        assertNull(service.question(user, "c"), "one question for one turn");
        verify(models, times(1)).getChatModel(any(), any(), any());
    }

    @Test
    void anExampleInALineDoesNotTieItToTheMatter() {
        splits("{\"text\":\"金额后面用括号写上大写，例如：10,000 元（壹万元整）\",\"names\":[\"10,000 元\"],\"fact\":false}");
        said("以后金额都写上大写");
        assertFalse(service.question(user, "c").lines().get(0).here());
    }

    /** “像…这样”也是例子；抬头里的〔〕不是文号，带「号」的才是。 */
    @Test
    void howADateLooksOrAFixedHeadingIsNotAboutThisMatter() {
        splits("{\"text\":\"日期里年、月、日前后都留空格，像 2027 年 5 月 6 日这样\",\"names\":[],\"fact\":false}", "{\"text\":\"第一行都先写“〔内部核对稿〕”\",\"names\":[],\"fact\":false}",
                "{\"text\":\"标题下面写“编号：法函〔 〕号”\",\"names\":[],\"fact\":false}", "{\"text\":\"写成〔2026〕12号\",\"names\":[],\"fact\":false}");
        said("以后都这样");
        assertEquals(List.of(false, false, true, true), service.question(user, "c").lines().stream().map(KeepAskService.Line::here).toList());
    }

    /** 模型把一句话切成两半：接回去再问。 */
    @Test
    void aSentenceCutInTwoIsPutTogether() {
        splits("{\"text\":\"金额后面写上大写\",\"names\":[],\"fact\":false}", "{\"text\":\"例如 5,000 元（伍仟元整）\",\"names\":[\"5,000 元\"],\"fact\":false}",
                "{\"text\":\"青砚不用“违约”\",\"names\":[\"青砚\"],\"fact\":false}", "{\"text\":\"都写“未按约定”\",\"names\":[],\"fact\":false}", "{\"text\":\"都用五号字\",\"names\":[],\"fact\":false}");
        said("以后金额后面写上大写，例如 5,000 元（伍仟元整）。青砚不用“违约”，都写“未按约定”。正文短一点。都用五号字。");
        KeepAskService.Question q = service.question(user, "c");
        assertEquals(List.of("金额后面写上大写，例如 5,000 元（伍仟元整）", "青砚不用“违约”，都写“未按约定”", "都用五号字"), q.lines().stream().map(KeepAskService.Line::text).toList());
        assertEquals(List.of(false, true, false), q.lines().stream().map(KeepAskService.Line::here).toList());
    }

    @Test
    void aNewMessageEndsTheQuestion() {
        said("以后写函都用贵公司");
        service.turnStarted("c");
        assertNull(service.question(user, "c"));
        verifyNoInteractions(models);
    }

    @Test
    void whatIsAlreadyKeptIsNotAskedAgain() {
        service.save(user, "c", lines("写函一律用“贵公司”"), false);
        splits("{\"text\":\"写函一律用「贵公司」。\",\"names\":[],\"fact\":false}");
        said("以后写函都用贵公司");
        assertNull(service.question(user, "c"));
    }

    /** 「1.5 倍」记过，「15 倍」照样要问。 */
    @Test
    void aDifferentNumberIsADifferentRule() {
        service.save(user, "c", lines("违约金按 1.5 倍算"), false);
        splits("{\"text\":\"违约金按 15 倍算\",\"names\":[],\"fact\":false}");
        said("以后违约金都按 15 倍算");
        assertEquals("违约金按 15 倍算", service.question(user, "c").lines().get(0).text());
    }

    /** 与前端 bareLine 同一份样本（keep-ask.test.mjs 也读它）：两边认的「同一条」必须一样。 */
    @Test
    void theSameLineIsTheSameHereAndOnTheScreen() throws Exception {
        var all = new com.fasterxml.jackson.databind.ObjectMapper().readTree(getClass().getResourceAsStream("/keep-ask-bare-lines.json"));
        for (var pair : all.path("same")) assertEquals(KeepAskService.bare(pair.get(0).asText()), KeepAskService.bare(pair.get(1).asText()), pair.toString());
        for (var pair : all.path("different")) org.junit.jupiter.api.Assertions.assertNotEquals(KeepAskService.bare(pair.get(0).asText()), KeepAskService.bare(pair.get(1).asText()), pair.toString());
    }

    /** 没有一条拆得出来、或没拆成：什么都没存，也要说一声，回答里可能说了「记下了」。 */
    @Test
    void whenThereIsNothingToKeepTheLawyerIsTold() {
        for (String answer : List.of("{\"items\":[]}", "{\"items\":[{", "")) {
            when(model.generate(any(ChatMessage[].class))).thenReturn(Response.from(AiMessage.from(answer)));
            said("以后都照我改的来");
            assertTrue(service.question(user, "c").none(), answer);
        }
        when(model.generate(any(ChatMessage[].class))).thenThrow(new RuntimeException("timeout"));
        said("以后写函都用贵公司");
        assertTrue(service.question(user, "c").none());
        assertEquals(0, stored());
    }

    /** 小模型偶尔漏掉整句：律师明说了以后照办，就再问一次。 */
    @Test
    void anEmptyAnswerIsAskedOnceMore() {
        answers("{\"items\":[]}", "{\"items\":[{\"text\":\"写函一律用“贵公司”\",\"names\":[],\"fact\":false}]}");
        said("以后写函都用贵公司");
        assertEquals(List.of("写函一律用“贵公司”"), service.question(user, "c").lines().stream().map(KeepAskService.Line::text).toList());
        verify(model, times(2)).generate(any(ChatMessage[].class));
        verify(usage, times(2)).recordUsage(eq(matter.getId()), eq(user), eq("ran"), any(), eq("c"));
        assertEquals(0, stored());
    }

    /** 第二次还是空的（也包括律师这句其实不是规矩）、第二次出错：照样告诉他没有记下，不问第三次，什么都不存。 */
    @Test
    void afterTheSecondTryTheLawyerIsTold() {
        for (String text : List.of("以后写函都用贵公司", "以后都照我改的来")) {
            clearInvocations(model, usage);
            answers("{\"items\":[]}", "{\"items\":[]}");
            said(text);
            assertTrue(service.question(user, "c").none(), text);
            verify(model, times(2)).generate(any(ChatMessage[].class));
            verify(usage, times(2)).recordUsage(any(), any(), any(), any(), any());
        }
        clearInvocations(model);
        when(model.generate(any(ChatMessage[].class))).thenReturn(answer("{\"items\":[]}")).thenThrow(new RuntimeException("timeout"));
        said("以后写函都用贵公司");
        assertTrue(service.question(user, "c").none());
        verify(model, times(2)).generate(any(ChatMessage[].class));
        assertEquals(0, stored());
    }

    /** 第一次问超时或出错时也再问一次；第二次成了就照常问，第二次还超时就停在两次并告诉律师没记下。 */
    @Test
    void aTimeoutIsTriedOnceMoreAndNeverAThirdTime() {
        when(model.generate(any(ChatMessage[].class)))
                .thenThrow(new RuntimeException("timeout"))
                .thenReturn(answer("{\"items\":[{\"text\":\"写函一律用“贵公司”\",\"names\":[],\"fact\":false}]}"));
        said("以后写函都用贵公司");
        assertEquals(List.of("写函一律用“贵公司”"), service.question(user, "c").lines().stream().map(KeepAskService.Line::text).toList());
        verify(model, times(2)).generate(any(ChatMessage[].class));
        assertEquals(0, stored());

        clearInvocations(model);
        when(model.generate(any(ChatMessage[].class))).thenThrow(new RuntimeException("timeout"));
        said("以后写函都用贵公司");
        assertTrue(service.question(user, "c").none());
        verify(model, times(2)).generate(any(ChatMessage[].class));
        assertEquals(0, stored());
    }

    /** 指着眼前案件的说法（中英文）：就算没认出名称也默认只用在本案，律师可以改；单独出现的「对方」不算。 */
    @Test
    void phrasesPointingToThisMatterDefaultToThisMatterWhileStandaloneCounterpartyDoesNot() {
        for (String line : List.of(
                "这家客户的函，标题下面要有一行“抄送：法务部”",
                "这个客户不想提“诉讼”",
                "该公司的函不写感叹号",
                "这个案子以后都用英文回复",
                "这个项目的文件先列风险",
                "本案不提违约",
                "这件事，对方的对接人换成秦舸了",
                "对方已经同意分期付款",
                "对方的对接人换成沈渔了",
                "This client wants short emails",
                "In this matter, avoid the word breach",
                "This company prefers formal tone",
                "For this project, always cc legal",
                "The counterparty already agreed to pay in instalments",
                "The other side's contact is now Ms Lin")) {
            splits("{\"text\":\"" + line.replace("\"", "\\\"") + "\",\"names\":[],\"fact\":false}");
            said("以后所有案件都这样");
            KeepAskService.Question q = service.question(user, "c");
            assertFalse(q.direct(), line);
            assertEquals(1, q.lines().size(), line);
            assertTrue(q.lines().get(0).here(), line);
            assertFalse(q.lines().get(0).fixed(), line);
        }
        for (String general : List.of(
                "以后我的函里称呼对方都写“贵方”，不写“贵司”“贵公司”",
                "以后我写的函里不用“您”，对方就写“贵公司”",
                "写给对方的函语气客气一点",
                "对方名称第一次出现写全称",
                "From now on, use \"the Company\" instead of \"you\".",
                "In letters to the counterparty, keep it brief.")) {
            splits("{\"text\":\"" + general.replace("\"", "\\\"") + "\",\"names\":[],\"fact\":false}");
            said("以后都这样");
            KeepAskService.Question q = service.question(user, "c");
            assertEquals(1, q.lines().size(), general);
            assertFalse(q.lines().get(0).here(), general);
            assertFalse(q.lines().get(0).fixed(), general);
        }
    }

    /** 栖山酒店场景：小模型漏标 names 和 fact 时，简称与「这家客户」仍各自守住，选「所有案件」也不会串进另一个案件。 */
    @Test
    void qishanShortNameAndDeicticPhraseStayOutOfTheOtherMatter() {
        Project qishan = project("栖山酒店设备争议（棠浦电器）", "BLANK");
        Project yunxiu = project("云岫书店装修争议（苇泽装饰）", "BLANK");
        ProjectAiMessage msg = new ProjectAiMessage();
        msg.setRole("ASSISTANT");
        msg.setContent("好的。");
        msg.setProjectId(qishan.getId());
        when(messages.canUseConversation("c-qishan", user)).thenReturn(true);
        when(messages.listByConversationIdPage(eq("c-qishan"), isNull(), anyInt())).thenReturn(List.of(msg));
        when(runs.turnModel("c-qishan")).thenReturn("ran");

        splits(
                "{\"text\":\"给栖山的函，标题下面要有一行“抄送：栖山法务部”\",\"names\":[],\"fact\":false}",
                "{\"text\":\"这家客户不想提“诉讼”，都写成“通过法律途径解决”\",\"names\":[],\"fact\":false}",
                "{\"text\":\"以后我写的函里不用“您”，对方就写“贵公司”\",\"names\":[],\"fact\":false}");
        service.turnEnded("c-qishan", user, qishan.getId(), null, List.of("以后都这样"));
        KeepAskService.Question q = service.question(user, "c-qishan");
        assertEquals(List.of(true, true, false), q.lines().stream().map(KeepAskService.Line::here).toList());
        assertEquals(List.of(true, false, false), q.lines().stream().map(KeepAskService.Line::fixed).toList());

        List<KeepAskService.Choice> choices = q.lines().stream().map(l -> new KeepAskService.Choice(l.text(), l.here(), false)).toList();
        service.save(user, "c-qishan", choices, true);

        List<String> inOther = here(yunxiu);
        assertEquals(List.of("以后我写的函里不用“您”，对方就写“贵公司”"), inOther);
        assertTrue(inOther.stream().noneMatch(s -> s.contains("栖山") || s.contains("这家客户")), inOther.toString());
    }

    /** 标成本案的，律师能改；带着本案名称、金额的改不了，存的时候也守着。 */
    @Test
    void theLawyerCanWidenALineThatOnlyLookedLikeThisMatter() {
        splits("{\"text\":\"我的函里写金额，前面都加上“人民币”\",\"names\":[],\"fact\":true}", "{\"text\":\"给青砚的函不写“违约”\",\"names\":[],\"fact\":false}");
        said("以后所有案件都这样");
        List<KeepAskService.Line> asked = service.question(user, "c").lines();
        assertEquals(List.of(true, true), asked.stream().map(KeepAskService.Line::here).toList());
        assertEquals(List.of(false, true), asked.stream().map(KeepAskService.Line::fixed).toList());
        service.save(user, "c", lines("我的函里写金额，前面都加上“人民币”", "给青砚的函不写“违约”"), true);
        assertEquals(List.of("我的函里写金额，前面都加上“人民币”"), here(other));
    }

    @Test
    void aFactOfThisMatterStaysHereEvenWithoutAName() {
        splits("{\"text\":\"对方已经同意分期付款\",\"names\":[],\"fact\":true}");
        said("记住，对方已经同意分期付款");
        assertTrue(service.question(user, "c").lines().get(0).here());
    }

    /** 贴回来的稿只是材料：拿去拆的只有律师自己说的话。 */
    @Test
    void aPastedDraftIsNotReadForHabits() {
        splits("{\"text\":\"写函一律用“贵公司”\",\"names\":[],\"fact\":false}");
        said("以后写函都用“贵公司”：\n<我改的稿>\n钱桉经理：请于三日内付款。\n</我改的稿>");
        assertNotNull(service.question(user, "c"));
        assertTrue(sent().contains("以后写函都用“贵公司”"));
        assertFalse(sent().contains("钱桉"), sent());
    }

    // ---- 所有案件 ----

    @Test
    void theLawyerWhoSaidAllMattersIsNotAsked() {
        splits("{\"text\":\"写函一律用“贵公司”\",\"names\":[],\"fact\":false}");
        said("以后所有案件写函都用贵公司");
        KeepAskService.Question q = service.question(user, "c");
        assertTrue(q.direct() && q.allMatters());
        assertEquals(0, stored(), "the app saves it at once, but only while the lawyer is still there");

        List<KeepAskService.Saved> saved = service.save(user, "c", lines("写函一律用“贵公司”"), true).saved();
        assertEquals(List.of("写函一律用“贵公司”"), here(other));
        service.undo(user, "c", saved);
        assertEquals(List.of(), here(other));
        service.undo(user, "c", saved); // a second try after a half-finished one ends well
    }

    @Test
    void keptHereIsNotKeptForAllMatters() {
        service.save(user, "c", lines("写函一律用“贵公司”"), false);
        splits("{\"text\":\"写函一律用“贵公司”\",\"names\":[],\"fact\":false}");
        said("以后所有案件写函都用贵公司");
        service.turnStarted("c");
        said("以后所有案件写函都用贵公司");
        assertTrue(service.question(user, "c").direct());
        service.save(user, "c", lines("写函一律用“贵公司”"), true);
        assertEquals(List.of("写函一律用“贵公司”"), here(matter), "given to the model once");
        assertEquals(1, here(other).size());
    }

    @Test
    void allMattersWithSomethingOfThisMatterIsAsked() {
        splits("{\"text\":\"写函一律用“贵公司”\",\"names\":[],\"fact\":false}", "{\"text\":\"给青砚的函不写“违约”\",\"names\":[],\"fact\":false}");
        said("以后所有案件写函都用贵公司，给青砚的函不写违约");
        KeepAskService.Question q = service.question(user, "c");
        assertEquals(2, q.lines().size());
        assertTrue(q.allMatters());
        assertEquals(0, stored());
    }

    // ---- 存 ----

    @Test
    void thisMatterMeansThisMatter() {
        service.save(user, "c", lines("写函一律用“贵公司”"), false);
        assertEquals(List.of("写函一律用“贵公司”"), here(matter));
        assertEquals(List.of(), here(other));
    }

    /** 改过的字算数，本案的名称按改过的字重新查。 */
    @Test
    void theChangedTextCountsAndIsCheckedAgain() {
        List<KeepAskService.Saved> saved = service.save(user, "c", lines("金额写上大写", "写给远帆印务的函用“贵公司”", " 日期写成\n2026年3月5日 "), true).saved();
        assertEquals(List.of("user", "project", "project"), saved.stream().map(KeepAskService.Saved::space).toList());
        assertEquals(List.of("金额写上大写"), here(other));
        assertEquals(3, here(matter).size());
        assertTrue(here(matter).contains("日期写成 2026年3月5日"));
    }

    /** 换成了谁，程序不认得，模型认得：问的时候写明只用在本案的，存的时候也只在本案。 */
    @Test
    void whatWasShownAsThisMatterOnlyStaysThere() {
        splits("{\"text\":\"收件人写沈渔\",\"names\":[\"沈渔\"],\"fact\":false}");
        said("以后收件人都写沈渔");
        assertTrue(service.question(user, "c").lines().get(0).here());
        service.save(user, "c", List.of(new KeepAskService.Choice("收件人写沈渔经理", true, true)), true);
        assertEquals(List.of("收件人写沈渔经理"), here(matter));
        assertEquals(List.of(), here(other));
    }

    /** 律师改了字、又选了所有案件：再请模型看一眼；它认出本案的人，或看不成，就只留在本案。 */
    @Test
    void aChangedLineIsReadAgainBeforeItGoesToAllMatters() {
        List<KeepAskService.Choice> changed = List.of(new KeepAskService.Choice("写给胡敏的函用“贵方”", false, true), new KeepAskService.Choice("函里金额写上大写", false, true));
        splits("{\"text\":\"写给胡敏的函用“贵方”\",\"names\":[\"胡敏\"],\"fact\":false}", "{\"text\":\"函里金额写上大写\",\"names\":[],\"fact\":false}");
        service.save(user, "c", changed, true);
        assertEquals(List.of("函里金额写上大写"), here(other));

        when(model.generate(any(ChatMessage[].class))).thenThrow(new RuntimeException("timeout"));
        service.turnStarted("c");
        service.save(user, "c", List.of(new KeepAskService.Choice("写给胡敏的函要短", false, true)), true);
        assertFalse(here(other).contains("写给胡敏的函要短"));
        assertTrue(here(matter).contains("写给胡敏的函要短"));
    }

    /** 没等到回音又点一次：不存两遍，两次回的是同一批；这次去掉的、改了范围的以这次为准。 */
    @Test
    void theSecondClickStoresNothingTwice() {
        List<KeepAskService.Saved> first = service.save(user, "c", lines("第一条", "第二条"), false).saved();
        assertEquals(first, service.save(user, "c", lines("第一条", "第二条"), false).saved());
        assertEquals(2, here(matter).size());

        assertEquals(List.of(first.get(1)), service.save(user, "c", lines("第二条"), false).saved());
        assertEquals(List.of("第二条"), here(matter));

        service.undo(user, "c", service.save(user, "c", lines("第二条"), true).saved());
        assertEquals(0, stored(), "it was moved to all matters, not copied");
        service.save(user, "c", lines("第二条"), false);
        assertEquals(1, stored(), "after undo it can be saved again");
    }

    /** 两次同时到：后一次等前一次存完。 */
    @Test
    void twoClicksAtOnceStoreItOnce() {
        var both = java.util.stream.IntStream.range(0, 2).mapToObj(i -> java.util.concurrent.CompletableFuture
                .supplyAsync(() -> service.save(user, "c", lines("第一条"), false).saved())).toList();
        assertEquals(both.get(0).join(), both.get(1).join());
        assertEquals(1, here(matter).size());
    }

    /** 核对一次认不出、一次认出，也还是第一次存的那一条。 */
    @Test
    void theSecondClickDoesNotCheckAgain() {
        List<KeepAskService.Choice> changed = List.of(new KeepAskService.Choice("函里金额写上大写", false, true));
        when(model.generate(any(ChatMessage[].class))).thenThrow(new RuntimeException("timeout"));
        List<KeepAskService.Saved> first = service.save(user, "c", changed, true).saved();
        assertEquals(first, service.save(user, "c", changed, true).saved());
        verify(model, times(1)).generate(any(ChatMessage[].class));
        assertEquals(1, here(matter).size());
    }

    /** 下一问是另一件事：上一问存下的留着。 */
    @Test
    void theNextQuestionLeavesTheLastOneAlone() {
        service.save(user, "c", lines("第一条"), false);
        service.turnStarted("c");
        service.save(user, "c", lines("第二条"), false);
        assertEquals(2, here(matter).size());
    }

    @Test
    void allOrNothing() {
        doAnswer(call -> {
            if (call.getArgument(3).toString().contains("第二条")) throw new IllegalStateException("disk full");
            return call.callRealMethod();
        }).when(pages).write(any(), any(), any(), any(), anyLong());
        assertThrows(IllegalStateException.class, () -> service.save(user, "c", lines("第一条", "第二条"), false));
        assertEquals(List.of(), here(matter));
    }

    @Test
    void undoTakesBackOnlyWhatWasSavedHere() {
        String space = pages.listSpaces(user, matter.getId()).stream().filter(s -> "project".equals(s.scope())).map(MemorySpaceView::id).findFirst().orElseThrow();
        var own = pages.write(user, space, "notes.md", "# 自己写的\n", 0);
        service.undo(user, "c", List.of(new KeepAskService.Saved("project", own.path(), own.revision())));
        assertEquals("# 自己写的", pages.read(user, space, "notes.md").content().strip());
    }

    /** 记忆页上改了、删了，下一轮就照改过的。 */
    @Test
    void whatIsChangedOnTheMemoryPageCounts() {
        KeepAskService.Saved saved = service.save(user, "c", lines("写函一律用“贵公司”"), false).saved().get(0);
        String space = pages.listSpaces(user, matter.getId()).stream().filter(s -> "project".equals(s.scope())).map(MemorySpaceView::id).findFirst().orElseThrow();
        var changed = pages.write(user, space, saved.path(), "# 写函一律用“贵方”\n", saved.revision());
        assertEquals(List.of("写函一律用“贵方”"), here(matter));
        assertFalse(pages.contextIndexes(user, matter.getId(), 9000).contains(MemoryDocumentService.KEPT), "given in full elsewhere, not in the index");
        pages.delete(user, space, changed.path(), changed.revision());
        assertEquals(List.of(), here(matter));
    }

    // ---- 谁、在哪里 ----

    @Test
    void someoneElseGetsNothing() {
        assertThrows(ResponseStatusException.class, () -> service.save(null, "c", lines("一条"), false));
        assertThrows(ResponseStatusException.class, () -> service.save(user + 5000, "c", lines("一条"), false));
        assertThrows(ResponseStatusException.class, () -> service.save(user, "c", lines(" "), false));
        when(members.hasWritePermission(any(), any())).thenReturn(false);
        assertThrows(ResponseStatusException.class, () -> service.save(user, "c", lines("一条"), false));
        assertEquals(0, stored());
    }

    @Test
    void onlyInAMatterAndOnlyInTheDesktopApp() {
        assertTrue(service.asksIn(matter.getId(), "c"));
        assertFalse(service.asksIn(null, "c"));
        assertFalse(service.asksIn(project("临时对话", "SCRATCH").getId(), "c"));
        clients.record("word", "office", "word");
        assertFalse(service.asksIn(matter.getId(), "word"));
        clients.markWebClient("web");
        assertFalse(service.asksIn(matter.getId(), "web"));
    }

    private static List<KeepAskService.Choice> lines(String... texts) {
        return java.util.Arrays.stream(texts).map(t -> new KeepAskService.Choice(t, false, false)).toList();
    }

    private void said(String text) {
        service.turnEnded("c", user, matter.getId(), null, List.of(text));
    }

    private void splits(String... items) {
        when(model.generate(any(ChatMessage[].class))).thenReturn(Response.from(AiMessage.from("```json\n{\"items\":[" + String.join(",", items) + "]}\n```")));
    }

    private void answers(String first, String second) {
        when(model.generate(any(ChatMessage[].class))).thenReturn(answer(first), answer(second));
    }

    private static Response<AiMessage> answer(String text) {
        return Response.from(AiMessage.from(text), new dev.langchain4j.model.output.TokenUsage(10, 5));
    }

    private String sent() {
        return mockingDetails(model).getInvocations().stream().flatMap(i -> java.util.Arrays.stream(i.getArguments())).map(String::valueOf).reduce("", String::concat);
    }

    private List<String> here(Project p) {
        return pages.kept(user, p.getId()).stream().map(MemoryDocumentService.Kept::text).toList();
    }

    private long stored() {
        return here(matter).size() + here(other).size();
    }

    private void history(ProjectAiMessage... all) {
        when(messages.listByConversationIdPage(eq("c"), isNull(), anyInt()))
                .thenAnswer(i -> List.of(all).subList(Math.max(0, all.length - i.<Integer>getArgument(2)), all.length));
    }

    private ProjectAiMessage message(String role, String text) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setRole(role);
        m.setContent(text);
        m.setProjectId(matter.getId());
        return m;
    }

    private Project project(String name, String type) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType(type);
        p.setUserId(user);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        return projects.saveAndFlush(p);
    }

    private interface FakeGatewayChatModel extends dev.langchain4j.model.chat.ChatLanguageModel, com.checkba.service.ai.WebsiteGatewayModel {}

    @Test
    void websiteGatewaySplitNeverRetriesOnErrorOrEmptyWhileDirectKeepsTwoAttempts() {
        // 1) Website gateway + 503 -> 1 call only, returns none=true
        var gw503 = mock(FakeGatewayChatModel.class);
        when(gw503.generate(any(ChatMessage[].class)))
                .thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"service_unavailable\"}"));
        when(models.getChatModel(any(), any(), any())).thenReturn(gw503);
        said("以后写函一律用贵公司");
        KeepAskService.Question qGw503 = service.question(user, "c");
        assertTrue(qGw503.none());
        verify(gw503, times(1)).generate(any(ChatMessage[].class));

        // 2) Website gateway + empty items -> 1 call only, returns none=true
        var gwEmpty = mock(FakeGatewayChatModel.class);
        when(gwEmpty.generate(any(ChatMessage[].class))).thenReturn(answer("{\"items\":[]}"));
        when(models.getChatModel(any(), any(), any())).thenReturn(gwEmpty);
        said("以后写函一律用贵公司");
        KeepAskService.Question qGwEmpty = service.question(user, "c");
        assertTrue(qGwEmpty.none());
        verify(gwEmpty, times(1)).generate(any(ChatMessage[].class));

        // 3) Direct channel (non-gateway) + 503 -> still 2 calls
        var direct503 = mock(dev.langchain4j.model.chat.ChatLanguageModel.class);
        when(direct503.generate(any(ChatMessage[].class)))
                .thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"service_unavailable\"}"));
        when(models.getChatModel(any(), any(), any())).thenReturn(direct503);
        said("以后写函一律用贵公司");
        KeepAskService.Question qDirect503 = service.question(user, "c");
        assertTrue(qDirect503.none());
        verify(direct503, times(2)).generate(any(ChatMessage[].class));

        // 4) Direct channel + empty items -> still 2 calls
        var directEmpty = mock(dev.langchain4j.model.chat.ChatLanguageModel.class);
        when(directEmpty.generate(any(ChatMessage[].class))).thenReturn(answer("{\"items\":[]}"));
        when(models.getChatModel(any(), any(), any())).thenReturn(directEmpty);
        said("以后写函一律用贵公司");
        KeepAskService.Question qDirectEmpty = service.question(user, "c");
        assertTrue(qDirectEmpty.none());
        verify(directEmpty, times(2)).generate(any(ChatMessage[].class));

        // 5) Direct channel + 502 -> may have been answered and charged: 1 call only (dev-board#3198)
        var direct502 = mock(dev.langchain4j.model.chat.ChatLanguageModel.class);
        when(direct502.generate(any(ChatMessage[].class))).thenThrow(new dev.ai4j.openai4j.OpenAiHttpException(502, "{\"error\":\"bad gateway\"}"));
        when(models.getChatModel(any(), any(), any())).thenReturn(direct502);
        said("以后写函一律用贵公司");
        assertTrue(service.question(user, "c").none());
        verify(direct502, times(1)).generate(any(ChatMessage[].class));
    }
}
