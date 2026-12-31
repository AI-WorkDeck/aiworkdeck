// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.keep;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.TokenUsageService;
import com.checkba.service.ai.memory.MatterNames;
import com.checkba.service.ai.memory.document.*;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** dev-board#2816 第四步：「AI 记住的」页。真 H2，不套外层事务。 */
@DataJpaTest(properties = {"spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "security.local-mode=true"})
@Import({MemoryDocumentService.class, MatterNames.class, KeepAskService.class, KeptLinesService.class, ClientCapabilityService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class KeptLinesServiceTest {

    private static final AtomicLong USERS = new AtomicLong(48160);
    private static final LocalDateTime SAID = LocalDateTime.of(2026, 11, 3, 10, 20);

    @Autowired private KeptLinesService lines;
    @Autowired private MemoryDocumentService pages;
    @Autowired private ProjectRepository projects;
    @Autowired private JdbcTemplate db;
    @MockBean private ProjectAiMessageService messages;
    @MockBean private ProjectMemberService members;
    @MockBean private AgentRunStateService runs;
    @MockBean private ChatModelFactory models;
    @MockBean private TokenUsageService usage;
    @MockBean private MemoryOrganizationGateway organizations;
    private final ChatLanguageModel model = mock(ChatLanguageModel.class);
    private Long user;
    private Project matter;

    @BeforeEach
    void aLawyerWithAMatter() {
        when(organizations.listSpaces(anyLong())).thenReturn(List.of());
        when(members.hasReadPermission(any(), any())).thenReturn(true);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        when(models.getAuxChatModel(any(Duration.class))).thenReturn(model);
        when(models.modelIdOf(model)).thenReturn("helper");
        user = USERS.incrementAndGet();
        matter = project("青砚文化诉前沟通（远帆印务）");
    }

    @Test
    void bothGroupsAreListedWithTheirDatesAndNothingElse() {
        keep("project", "kept/a1.md", "函末写明回复期限");
        keep("user", "kept/b1.md", "写函一律用“贵公司”");
        pages.write(user, space("user"), "长一点的笔记.md", "# 长一点的笔记\n正文", 0);

        KeptLinesService.Page page = lines.page(user, matter.getId());

        assertTrue(page.matter());
        assertEquals(List.of("project: 函末写明回复期限", "user: 写函一律用“贵公司”"), page.lines().stream().map(l -> l.space() + ": " + l.text()).toList());
        assertEquals(SAID, page.lines().get(0).date());
        KeptLinesService.Page noMatter = lines.page(user, null);
        assertFalse(noMatter.matter());
        assertEquals(1, noMatter.lines().size());
    }

    @Test
    void changingTheWordsIsWhatTheAssistantFollowsFromThenOn() {
        keep("project", "kept/a1.md", "函末写明回复期限");
        KeptLinesService.Changed changed = lines.edit(user, with(only(), " 函末写明\n三日内回复 ", null));
        assertFalse(changed.here());
        assertEquals("函末写明 三日内回复", changed.line().text());
        assertTrue(changed.line().date().isAfter(SAID));
        assertEquals("函末写明 三日内回复", pages.kept(user, matter.getId()).get(0).text());
        // 紧接着再改一次：带的是回来的那一版
        assertEquals("函末写明期限", lines.edit(user, with(changed.line(), "函末写明期限", null)).line().text());
    }

    @Test
    void aChangeMadeElsewhereIsNotOverwritten() {
        keep("project", "kept/a1.md", "函末写明回复期限");
        KeptLinesService.Line seen = only();
        lines.edit(user, with(seen, "函末写明三日内回复", null));
        assertStatus(409, () -> lines.edit(user, with(seen, "别的字", null)));
        assertStatus(409, () -> lines.delete(user, with(seen, null, null)));
        assertStatus(400, () -> lines.edit(user, with(only(), "  ", null)));
        assertStatus(400, () -> lines.edit(user, with(only(), "长".repeat(301), null)));
        assertStatus(401, () -> lines.page(null, matter.getId()));
        assertEquals("函末写明三日内回复", only().text());
    }

    /** 两个人的案件：个人笔记里加进本案的名称，不自动移走；问律师，同意了才移到本案，同事才看得到。 */
    @Test
    void aMatterNameWrittenIntoAPersonalLineStaysPersonalUntilTheLawyerAgrees() {
        Long colleague = aColleague();
        keep("user", "kept/b1.md", "函里不写“违约”");
        KeptLinesService.Changed changed = lines.edit(user, with(only(), "给青砚的函里不写“违约”", null));
        assertFalse(changed.here());
        assertTrue(changed.askMove(), "the lawyer is asked before it goes where the project can see it");
        assertEquals("user", changed.line().space());
        assertEquals("user", only().space());
        assertEquals("给青砚的函里不写“违约”", only().text());
        assertEquals(List.of(), lines.page(colleague, matter.getId()).lines(), "not agreed: the colleague does not see it");
        // 同意：移到本案
        KeptLinesService.Changed moved = lines.move(user, with(only(), null, "project"));
        assertEquals("project", moved.line().space());
        assertEquals("project", only().space());
        assertEquals(List.of("给青砚的函里不写“违约”"), lines.page(colleague, matter.getId()).lines().stream().map(KeptLinesService.Line::text).toList());
    }

    @Test
    void aNameOrAnAmountWrittenIntoAPersonalLineIsOnlyAskedAbout() {
        aColleague();
        keep("user", "kept/b1.md", "函里不写“违约”");
        looksLike("{\"text\":\"先发给赵一看，不写“违约”\",\"names\":[\"赵一\"],\"fact\":false}");
        assertTrue(lines.edit(user, with(only(), "先发给赵一看，不写“违约”", null)).askMove());
        assertEquals("user", only().space());
        lines.delete(user, with(only(), null, null));
        keep("user", "kept/b2.md", "函里写明预付款");
        assertTrue(lines.edit(user, with(only(), "函里写明预付款 86,000 元", null)).askMove());
        assertEquals("user", only().space());
        verify(model, times(1)).generate(any(ChatMessage.class));
    }

    /** 只有自己一个人的案件：不问，留在个人笔记，也不为了问去看一遍。 */
    @Test
    void inAMatterOfOneTheLineStaysPersonalWithoutAQuestion() {
        keep("user", "kept/b1.md", "函里不写“违约”");
        KeptLinesService.Changed changed = lines.edit(user, with(only(), "先发给赵一看，不写“违约”", null));
        assertFalse(changed.askMove());
        assertEquals("user", only().space());
        verify(models, never()).getAuxChatModel(any(Duration.class));
    }

    @Test
    void whatWasInTheLineBeforeDoesNotMoveIt() {
        aColleague();
        keep("user", "kept/b1.md", "超过 5 万元的发给赵一看");
        looksLike("{\"text\":\"超过 5 万元的先发给赵一看\",\"names\":[\"赵一\"],\"fact\":false}");
        assertFalse(lines.edit(user, with(only(), "超过 5 万元的先发给赵一看", null)).askMove());
        assertEquals("user", only().space());
    }

    /** 看不成说的是不是本案：照样改，留在个人笔记，不问。 */
    @Test
    void aChangeThatCannotBeLookedAtIsStillMadeAndStaysPersonal() {
        aColleague();
        keep("user", "kept/b1.md", "函里不写“违约”");
        when(model.generate(any(ChatMessage.class))).thenThrow(new IllegalStateException("no answer"));
        KeptLinesService.Changed changed = lines.edit(user, with(only(), "先发给赵一看", null));
        assertFalse(changed.askMove());
        assertEquals("先发给赵一看", only().text());
        assertEquals("user", only().space());
        // 没开案件：没有「本案」可比，照写
        KeptLinesService.Line l = only();
        KeptLinesService.Target noMatter = new KeptLinesService.Target(null, l.space(), l.path(), l.revision(), "函里不写“违约金”", null, null);
        assertEquals("函里不写“违约金”", lines.edit(user, noMatter).line().text());
    }

    /** 字已经存上了，之后查不了成员：不报「没改成」，不问，留在个人笔记。 */
    @Test
    void anEditThatWasSavedIsNotReportedAsFailedWhenTheMembersCannotBeRead() {
        keep("user", "kept/b1.md", "函里不写“违约”");
        when(members.getProjectMembers(matter.getId())).thenThrow(new IllegalStateException("members unavailable"));
        KeptLinesService.Changed changed = lines.edit(user, with(only(), "给青砚的函里不写“违约”", null));
        assertFalse(changed.askMove());
        assertEquals("给青砚的函里不写“违约”", only().text());
        assertEquals("user", only().space());
    }

    @Test
    void deletedAndTakenBack() {
        keep("user", "kept/b1.md", "写函一律用“贵公司”");
        KeptLinesService.Line line = only();
        long revision = lines.delete(user, with(line, null, null));
        assertEquals(List.of(), pages.kept(user, matter.getId()));
        KeptLinesService.Target undo = new KeptLinesService.Target(matter.getId(), "user", line.path(), revision, null, null, line.date());
        KeptLinesService.Line back = lines.restore(user, undo);
        assertEquals("写函一律用“贵公司”", back.text());
        assertEquals(SAID, back.date(), "taking it back does not make it new");
        assertStatus(409, () -> lines.restore(user, undo));
        // 只管这一页上的：别的笔记不能经这里找回来
        String space = space("user");
        pages.write(user, space, "笔记.md", "# 笔记\n", 0);
        pages.delete(user, space, "笔记.md", 1);
        assertStatus(409, () -> lines.restore(user, new KeptLinesService.Target(null, "user", "笔记.md", 2, null, null, null)));
    }

    @Test
    void movedToAllMattersAndBackWithItsDate() {
        keep("project", "kept/a1.md", "写函一律用“贵公司”");
        looksLike("{\"text\":\"写函一律用“贵公司”\",\"names\":[],\"fact\":false}");
        KeptLinesService.Changed moved = lines.move(user, with(only(), null, "user"));
        assertFalse(moved.here());
        assertEquals("user", only().space());
        assertEquals(SAID, only().date());
        assertEquals(moved.line(), only());
        lines.move(user, with(only(), null, "project"));
        assertEquals("project", only().space());
        assertEquals(SAID, only().date());
        verify(model, times(1)).generate(any(ChatMessage.class));
        verify(usage).recordUsage(eq(matter.getId()), eq(user), eq("helper"), any(TokenUsage.class), isNull());
    }

    @Test
    void whatIsAboutThisMatterStaysHere() {
        keep("project", "kept/a1.md", "给青砚的函不写“违约”");
        assertTrue(lines.move(user, with(only(), null, "user")).here());
        verify(models, never()).getAuxChatModel(any(Duration.class));
        lines.edit(user, with(only(), "先发给赵一看", null));
        looksLike("{\"text\":\"先发给赵一看\",\"names\":[\"赵一\"],\"fact\":false}");
        assertTrue(lines.move(user, with(only(), null, "user")).here());
        assertEquals("project", only().space());
    }

    @Test
    void whenItCannotBeLookedAtItStaysHere() {
        keep("project", "kept/a1.md", "先发给赵一看");
        when(model.generate(any(ChatMessage.class))).thenThrow(new IllegalStateException("no answer"));
        assertStatus(503, () -> lines.move(user, with(only(), null, "user")));
        reset(model);
        looksLike("");
        assertStatus(503, () -> lines.move(user, with(only(), null, "user")));
        assertEquals("project", only().space());
    }

    @Test
    void theSameLineIsNotThereTwiceAfterAMove() {
        keep("user", "kept/b1.md", "写函一律用“贵公司”。");
        keep("project", "kept/a1.md", "写函一律用「贵公司」");
        KeptLinesService.Line here = lines.page(user, matter.getId()).lines().get(0);
        looksLike("{\"text\":\"写函一律用「贵公司」\",\"names\":[],\"fact\":false}");
        assertEquals("kept/b1.md", lines.move(user, with(here, null, "user")).line().path());
        assertEquals("kept/b1.md", only().path());
    }

    @Test
    void aLineThatOnlyLooksTheSameIsNotLost() {
        keep("user", "kept/b1.md", "行距用 15 倍");
        keep("project", "kept/a1.md", "行距用 1.5 倍");
        KeptLinesService.Line here = lines.page(user, matter.getId()).lines().get(0);
        looksLike("{\"text\":\"行距用 1.5 倍\",\"names\":[],\"fact\":false}");
        assertEquals("kept/a1.md", lines.move(user, with(here, null, "user")).line().path());
        assertEquals(java.util.Set.of("行距用 15 倍", "行距用 1.5 倍"),
                lines.page(user, null).lines().stream().map(KeptLinesService.Line::text).collect(java.util.stream.Collectors.toSet()));
    }

    @Test
    void whenItCannotBeWrittenThereItIsStillHere() {
        keep("user", "kept/a1.md", "金额后面写上大写");
        keep("project", "kept/a1.md", "函末写明回复期限");
        KeptLinesService.Line here = lines.page(user, matter.getId()).lines().get(0);
        looksLike("{\"text\":\"函末写明回复期限\",\"names\":[],\"fact\":false}");
        assertStatus(409, () -> lines.move(user, with(here, null, "user")));
        assertEquals(here, lines.page(user, matter.getId()).lines().get(0));
    }

    @Test
    void aReaderOfTheMatterSeesButDoesNotChange() {
        keep("project", "kept/a1.md", "函末写明回复期限");
        when(members.hasWritePermission(any(), any())).thenReturn(false);
        assertFalse(only().writable());
        assertThrows(MemoryDocumentException.class, () -> lines.edit(user, with(only(), "别的字", null)));
        assertThrows(MemoryDocumentException.class, () -> lines.delete(user, with(only(), null, null)));
        assertEquals("函末写明回复期限", only().text());
    }

    @Test
    void someoneElsesLinesAreNotShown() {
        keep("user", "kept/b1.md", "写函一律用“贵公司”");
        KeptLinesService.Line mine = only();
        Long other = USERS.incrementAndGet();
        assertEquals(List.of(), lines.page(other, matter.getId()).lines());
        assertStatus(409, () -> lines.edit(other, with(mine, "别的字", null)));
    }

    private Long aColleague() {
        Long colleague = USERS.incrementAndGet();
        com.checkba.model.entity.ProjectMember member = new com.checkba.model.entity.ProjectMember();
        member.setProjectId(matter.getId());
        member.setUserId(colleague);
        member.setRole("PARTICIPANT");
        when(members.getProjectMembers(matter.getId())).thenReturn(List.of(member));
        return colleague;
    }

    private KeptLinesService.Target with(KeptLinesService.Line l, String text, String to) {
        return new KeptLinesService.Target(matter.getId(), l.space(), l.path(), l.revision(), text, to, null);
    }

    private KeptLinesService.Line only() {
        List<KeptLinesService.Line> all = lines.page(user, matter.getId()).lines();
        assertEquals(1, all.size());
        return all.get(0);
    }

    private String space(String scope) {
        return pages.localSpaces(user, matter.getId()).stream().filter(s -> s.scope().equals(scope)).findFirst().orElseThrow().id();
    }

    private void keep(String scope, String path, String text) {
        pages.write(user, space(scope), path, "# " + text + "\n", 0);
        db.update("update memory_document set updated_at = ? where space_id = ? and path = ?", SAID, space(scope), path);
    }

    private void looksLike(String item) {
        when(model.generate(any(ChatMessage.class))).thenReturn(Response.from(AiMessage.from("{\"items\":[" + item + "]}"), new TokenUsage(10, 5)));
    }

    private Project project(String name) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType("BLANK");
        p.setUserId(user);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        return projects.saveAndFlush(p);
    }

    private static void assertStatus(int status, org.junit.jupiter.api.function.Executable call) {
        RuntimeException e = assertThrows(RuntimeException.class, call);
        assertEquals(status, e instanceof MemoryDocumentException m ? m.status() : assertInstanceOf(ResponseStatusException.class, e).getStatusCode().value());
    }
}
