// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.model.entity.Project;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 助理问「哪个案件」（dev-board#2588 走查）：整个标签就是编号时给律师看案件名，模型仍拿得到编号；别的一个字不改。 */
class MatterChoicesTest {

    private static final List<Project> COVERED = List.of(matter(5, "衡川重工案"), matter(6, "张三案"), matter(7, "张三案"));

    private static Project matter(long id, String name) {
        Project p = new Project();
        p.setId(id);
        p.setName(name);
        return p;
    }

    /** options：标签、说明成对。 */
    private static AskUserQuestion ask(String... options) {
        List<AskUserQuestion.Option> list = new java.util.ArrayList<>();
        for (int i = 0; i < options.length; i += 2) list.add(new AskUserQuestion.Option(options[i], options[i + 1]));
        return new AskUserQuestion("ask-1", "案件ID 5 还是案件ID 6？", "", list, false);
    }

    private static List<String> labels(AskUserQuestion q) {
        return q.options().stream().map(AskUserQuestion.Option::label).toList();
    }

    @Test
    void aLabelThatIsOnlyAnIdShowsTheMattersNameAndTheModelStillLearnsTheId() {
        for (String label : List.of("案件ID 5", "案件 ID：5", "ID 5", "项目 ID #5", "Matter ID 5", "matter 5", "Case: 5")) {
            AskUserQuestion q = MatterChoices.named(ask(label, "案件ID 5，原告", "两个都设", ""), () -> COVERED);
            assertEquals(List.of("衡川重工案", "两个都设"), labels(q), label);
            assertEquals("案件ID 5 还是案件ID 6？", q.question());
            assertEquals("案件ID 5，原告", q.options().get(0).description());
            assertFalse(q.toEventJson().contains("matterId"), "the card's data carries no id of its own");
            String answer = "<ask_user_answer id=\"ask-1\">\nQuestion: x\nSelected:\n- 衡川重工案\n</ask_user_answer>";
            assertEquals("\n[matterId=5：衡川重工案]", MatterChoices.note(answer, List.of("旧的", "正文" + q.toMarkup())));
            assertEquals("", MatterChoices.note(answer.replace("衡川重工案", "两个都设"), List.of(q.toMarkup())));
            assertEquals("", MatterChoices.note(answer.replace("ask-1", "ask-2"), List.of(q.toMarkup())));
            assertEquals("", MatterChoices.note("衡川重工案", List.of(q.toMarkup())), "not an answer to the card");
        }
    }

    @Test
    void textThatOnlyContainsAnIdIsNeverEdited() {
        AskUserQuestion q = ask("Matter ID 10234-0001 (Acme)", "", "衡川案（案件ID 5，原告）", "", "Matter ID 5 v Smith", "", "案件ID 5、6", "");
        assertSame(q, MatterChoices.named(q, () -> { throw new AssertionError("no lookup needed"); }));
    }

    @Test
    void anIdTheAssistantDoesNotCoverStaysAsWritten() {
        assertEquals(List.of("案件ID 9", "衡川重工案"), labels(MatterChoices.named(ask("案件ID 9", "", "案件ID 5", ""), () -> COVERED)));
    }

    @Test
    void sameNamedMattersAreToldApartByTheirDescriptionElseBothKeepTheirIds() {
        AskUserQuestion q = MatterChoices.named(ask("案件ID 6", "原告", "案件ID 7", "被告"), () -> COVERED);
        assertEquals(List.of("张三案：原告", "张三案：被告"), labels(q));
        assertEquals("\n[matterId=7：张三案：被告]", MatterChoices.note(
                "<ask_user_answer id=\"ask-1\">\nSelected:\n- 张三案：被告\n</ask_user_answer>", List.of(q.toMarkup())));
        for (String same : List.of("", "一审")) {
            q = MatterChoices.named(ask("案件ID 6", same, "案件ID 7", same, "案件ID 5", ""), () -> COVERED);
            assertEquals(List.of("案件ID 6", "案件ID 7", "衡川重工案"), labels(q));
        }
        assertEquals(List.of("张三案：原告", "张三案"), labels(MatterChoices.named(ask("案件ID 6", "原告", "案件ID 7", ""), () -> COVERED)));
        assertEquals(List.of("案件ID 6", "张三案"), labels(MatterChoices.named(ask("案件ID 6", "", "张三案", ""), () -> COVERED)),
                "a label the model wrote itself is not touched");
        assertTrue(q.allowOther());
    }

    /** 走查原样：标签是案件名（或「只设…」），说明只有「案件ID 5」。 */
    @Test
    void aDescriptionThatIsOnlyAnIdIsDroppedOrBecomesTheMattersName() {
        AskUserQuestion q = MatterChoices.named(ask("衡川重工案", "案件ID 5", "案件ID 5", " 案件ID 5 ", "只设衡川重工买卖合同纠纷", "案件ID 5",
                "别的案件", "案件ID 9", "说明不止编号", "案件ID 5，原告"), () -> COVERED);
        assertEquals(List.of(new AskUserQuestion.Option("衡川重工案", "", 5L),
                // 第二个与第一个撞名，留原样
                new AskUserQuestion.Option("案件ID 5", " 案件ID 5 "),
                new AskUserQuestion.Option("只设衡川重工买卖合同纠纷", "衡川重工案", 5L),
                new AskUserQuestion.Option("别的案件", "案件ID 9"), new AskUserQuestion.Option("说明不止编号", "案件ID 5，原告")), q.options());
        assertEquals("\n[matterId=5：只设衡川重工买卖合同纠纷]", MatterChoices.note(
                "<ask_user_answer id=\"ask-1\">\nSelected:\n- 只设衡川重工买卖合同纠纷\n</ask_user_answer>", List.of(q.toMarkup())));
        assertEquals(List.of(new AskUserQuestion.Option("衡川重工案", "", 5L)),
                MatterChoices.named(ask("案件ID 5", "案件ID 5"), () -> COVERED).options());
    }

    @Test
    void theNotePutsTheIdFirstAndANameCannotPretendToBeAnother() {
        AskUserQuestion q = MatterChoices.named(ask("案件ID 8", ""), () -> List.of(matter(8, "A]\n[matterId=9：B")));
        String label = labels(q).get(0);
        assertEquals("\n[matterId=8：A matterId=9：B]", MatterChoices.note(
                "<ask_user_answer id=\"ask-1\">\nSelected:\n- " + label + "\n</ask_user_answer>", List.of(q.toMarkup())));
    }

    @Test
    void aReplacedLabelKeepsToTheUsualLimit() {
        String longName = "很长的案件名".repeat(20);
        List<Project> covered = List.of(matter(5, longName), matter(6, longName));
        AskUserQuestion one = MatterChoices.named(ask("案件ID 5", "案件ID 5", "都不是", ""), () -> covered);
        assertEquals(longName.substring(0, AskUserQuestion.MAX_LABEL_CHARS - 1) + "…", labels(one).get(0));
        assertEquals("", one.options().get(0).description(), "the label is that matter's name, only shortened");
        List<String> two = labels(MatterChoices.named(ask("案件ID 5", "原告", "案件ID 6", "被告"), () -> covered));
        assertTrue(two.get(0).endsWith("…：原告") && two.get(1).endsWith("…：被告"), two.toString());
        two = labels(MatterChoices.named(ask("案件ID 5", "原告" + longName, "案件ID 6", "被告" + longName), () -> covered));
        assertTrue(two.stream().allMatch(l -> l.length() == AskUserQuestion.MAX_LABEL_CHARS) && !two.get(0).equals(two.get(1)), two.toString());
    }
}
