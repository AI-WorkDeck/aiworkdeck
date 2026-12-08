// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.skill;

import com.checkba.service.telemetry.TelemetryService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * patrol 20261205-0350: the Local Usage Statistics matter list showed raw skill categories
 * (尽职调查) next to localised classifier values. Skill activations record one of the 11 values.
 */
class SkillMatterCategoryTelemetryTest {

    @SuppressWarnings("unchecked")
    private String recordedCategory(String skillCategory) throws Exception {
        TelemetryService telemetry = mock(TelemetryService.class);
        SkillRouter router = new SkillRouter(mock(SkillRegistry.class), new SkillProperties(), telemetry, null);
        SkillDefinition def = new SkillDefinition();
        def.setId("s1");
        def.setCategory(skillCategory);
        Method m = SkillRouter.class.getDeclaredMethod("recordActivation", String.class, List.class);
        m.setAccessible(true);
        m.invoke(router, "conv-1", new ArrayList<>(List.of(new SkillRouter.ActiveSkill(def, "S1", "auto"))));
        ArgumentCaptor<Map<String, Object>> attrs = ArgumentCaptor.forClass(Map.class);
        verify(telemetry).recordConv(eq("matter.classified"), eq("conv-1"), attrs.capture());
        return (String) attrs.getValue().get("category");
    }

    @Test
    void knownClassifierValuesPassThrough() throws Exception {
        assertEquals("争议解决", recordedCategory("争议解决"));
        assertEquals("并购交易", recordedCategory("M_AND_A"));
    }

    @Test
    void freeFormSkillCategoriesMapToOther() throws Exception {
        assertEquals("其他法律事务", recordedCategory("尽职调查"));
        assertEquals("其他法律事务", recordedCategory("通用"));
    }
}
