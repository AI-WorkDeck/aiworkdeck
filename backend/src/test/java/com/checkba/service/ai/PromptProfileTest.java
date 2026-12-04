// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Clean Enterprise Build: the prompts never mention the hidden pptx / image-asset tools (dev-board#1941). */
class PromptProfileTest {

    private static final Path PROMPTS = Path.of("src/main/resources/prompts");
    private static final List<String> HIDDEN = List.of("pptx_", "image_generate_asset", "image_get_generation");

    private static List<Path> fragments() throws Exception {
        try (Stream<Path> s = Files.list(PROMPTS)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".md")).sorted().toList();
        }
    }

    @Test
    @DisplayName("clean: no tool-prompt or system-prompt fragment names a hidden tool, and no tag leaks")
    void cleanTextNamesNoHiddenTool() throws Exception {
        int checked = 0;
        for (Path p : fragments()) {
            if (p.getFileName().toString().equals("README.md")) continue;
            String out = PromptProfile.apply(Files.readString(p), true);
            for (String name : HIDDEN) assertFalse(out.contains(name), p.getFileName() + " still names " + name);
            assertFalse(out.matches("(?s).*<!--/?(std|clean)-->.*"), p.getFileName() + " leaks a tag");
            checked++;
        }
        assertTrue(checked >= 12);
    }

    @Test
    @DisplayName("standard: tags vanish and the text is exactly the fragment without them (nothing else changes)")
    void standardTextIsUnchanged() throws Exception {
        boolean sawPptx = false;
        for (Path p : fragments()) {
            String raw = Files.readString(p);
            String out = PromptProfile.apply(raw, false);
            assertFalse(out.contains("<!--std-->") || out.contains("<!--clean-->") || out.contains("<!--/"), p.getFileName().toString());
            assertEquals(raw.replace("<!--std-->", "").replace("<!--/std-->", "")
                    .replaceAll("(?s)<!--clean-->.*?<!--/clean-->", ""), out);
            sawPptx |= out.contains("pptx_generate") || out.contains("pptx_inspect_format");
        }
        assertTrue(sawPptx, "the standard build still teaches the pptx tools");
    }

    @Test
    @DisplayName("clean: the replacement sentences keep the guidance that does not depend on the tools")
    void cleanKeepsTheRest() throws Exception {
        String zh = PromptProfile.apply(Files.readString(PROMPTS.resolve("tools-lowa.md")), true);
        assertTrue(zh.contains("slide_get_page"));
        assertTrue(zh.contains("已有文稿局部编辑不重新生成覆盖"));
        String en = PromptProfile.apply(Files.readString(PROMPTS.resolve("tools-lowa.en.md")), true);
        assertTrue(en.contains("Never regenerate a deck for a local edit."));
        assertTrue(en.contains("slide_create_file"));
    }

    @Test
    @DisplayName("text without tags passes through untouched")
    void plainTextPassesThrough() {
        assertEquals("plain `pptx_x` text", PromptProfile.apply("plain `pptx_x` text", true));
    }
}
