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
            assertEquals("\n[衡川重工案: matterId=5]", MatterChoices.note(answer, List.of("旧的", "正文" + q.toMarkup())));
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
        assertEquals("\n[张三案：被告: matterId=7]", MatterChoices.note(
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
}
