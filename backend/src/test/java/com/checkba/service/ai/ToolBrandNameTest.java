// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.ai.tools.DocumentEditTools;
import com.checkba.service.ai.tools.PdfTools;
import com.checkba.service.ai.tools.ReferenceTools;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Tool descriptions are annotation constants with [[brand]]; the model gets the real name and the same parameters. */
class ToolBrandNameTest {

    @Test
    void descriptionsSentToTheModelNameTheProduct() {
        int named = 0;
        for (Class<?> type : List.of(DocumentEditTools.class, PdfTools.class, ReferenceTools.class)) {
            for (Method method : type.getDeclaredMethods()) {
                if (!method.isAnnotationPresent(Tool.class)) continue;
                ToolSpecification raw = ToolSpecifications.toolSpecificationFrom(method);
                ToolSpecification sent = ToolRegistry.offerable(ToolRegistry.builtinSpecification(method));
                assertFalse(sent.description().contains("[[brand"), sent.name());
                if (!raw.description().contains("[[brand]]")) continue;
                named++;
                assertEquals(raw.description().replace("[[brand]]", "AI WorkDeck"), sent.description());
                assertFalse(sent.parameters().properties().isEmpty(), sent.name());
            }
        }
        assertEquals(4, named);
    }
}
