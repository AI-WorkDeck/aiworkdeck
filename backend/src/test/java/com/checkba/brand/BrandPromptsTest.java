// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.brand;

import com.checkba.service.ai.ContextAssemblerService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.skill.SkillProperties;
import com.checkba.service.ai.skill.SkillRegistry;
import com.checkba.service.ai.tools.DocumentEditTools;
import com.checkba.service.ai.tools.PdfTools;
import com.checkba.service.ai.tools.ReferenceTools;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What the model is told is unchanged for the default brand: system prompts, prompt parts, the skills we ship and the
 * tools that name the product, each read by the code that really loads it. The expected fingerprints were recorded with
 * the same calls from the code before the brand folder; this test cannot write them. After a wanted change of a prompt,
 * put the new fingerprint from the failure message into the file.
 */
class BrandPromptsTest {

    private static final Path GOLDEN = Path.of("src/test/resources/brand/prompts.json");

    @Test
    void promptsOfTheDefaultBrandAreUnchanged() throws Exception {
        Map<?, ?> expected = new ObjectMapper().readValue(GOLDEN.toFile(), Map.class);
        assertEquals(expected, current());
    }

    private static Map<String, String> current() throws Exception {
        Map<String, String> out = new TreeMap<>();
        for (boolean english : new boolean[]{false, true}) {
            out.put("system prompt " + (english ? "en" : "zh"), print(ReflectionTestUtils.invokeMethod(ContextAssemblerService.class, "readBasePromptResource", english)));
        }
        ContextAssemblerService assembler = Mockito.mock(ContextAssemblerService.class, Mockito.CALLS_REAL_METHODS);
        for (File file : new File("src/main/resources/prompts").listFiles((d, n) -> n.startsWith("tools-"))) {
            out.put("part " + file.getName(), print(ReflectionTestUtils.invokeMethod(assembler, "readPromptResource", "prompts/" + file.getName())));
        }
        SkillProperties properties = new SkillProperties();
        properties.setDir("skills");
        SkillRegistry registry = new SkillRegistry(properties, null, new PluginService(), null);
        registry.rescan();
        registry.getSkills().forEach(skill -> out.put("skill " + skill.getId(), print(String.join("\n---\n",
                String.valueOf(skill.getName()), String.valueOf(skill.getNameEn()), String.valueOf(skill.getDescription()),
                String.valueOf(skill.getDescriptionEn()), String.valueOf(skill.getAuthor()), String.valueOf(skill.getAuthorUrl()),
                String.valueOf(skill.getPromptTemplate()), String.valueOf(skill.getPromptTemplateEn())))));
        for (Class<?> type : List.of(DocumentEditTools.class, PdfTools.class, ReferenceTools.class)) {
            StringBuilder all = new StringBuilder();
            Method[] methods = type.getDeclaredMethods();
            java.util.Arrays.sort(methods, java.util.Comparator.comparing(Method::getName).thenComparing(m -> java.util.Arrays.toString(m.getParameterTypes())));
            for (Method method : methods) {
                if (!method.isAnnotationPresent(Tool.class)) continue;
                ToolSpecification tool = ReflectionTestUtils.invokeMethod(ToolRegistry.class, "builtinSpecification", method);
                all.append(tool.name()).append(": ").append(tool.description()).append('\n');
            }
            out.put("tools " + type.getSimpleName(), print(all.toString()));
        }
        return out;
    }

    private static String print(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
