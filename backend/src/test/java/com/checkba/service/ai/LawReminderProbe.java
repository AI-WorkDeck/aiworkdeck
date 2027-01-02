// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.springframework.test.util.ReflectionTestUtils;

/**
 * 测试用：问「这个回答收尾时会不会被要求补标未核实」，不消耗本轮那一次提醒。
 * {@link LawSourceDownPolicy#finalAnswerReminder} 每轮只提醒一次，同一个账本连问几句时先把那一次还回去。
 */
public final class LawReminderProbe {
    private LawReminderProbe() {}

    public static String remind(LawSourceDownPolicy policy, String answer) {
        ReflectionTestUtils.setField(policy, "finalReminded", false);
        ReflectionTestUtils.setField(policy, "pendingCorrection", false);
        return policy.finalAnswerReminder(answer);
    }
}
