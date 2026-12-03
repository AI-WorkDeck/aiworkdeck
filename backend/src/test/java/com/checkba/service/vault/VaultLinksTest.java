// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class VaultLinksTest {

    @Test
    void parsesAllObsidianLinkForms() {
        String text = "See [[Note]], [[Other Note|shown]], [[Deep/Path#Heading]] and ![[image.png]].\n"
                + "Also [[Both#Sec|alias]] and [[#local heading]].";
        List<VaultLinks.WikiLink> links = VaultLinks.parseLinks(text);
        assertEquals(5, links.size());
        assertEquals("Note", links.get(0).target());
        assertEquals("Other Note", links.get(1).target());
        assertEquals("shown", links.get(1).alias());
        assertEquals("Deep/Path", links.get(2).target());
        assertEquals("Heading", links.get(2).heading());
        assertTrue(links.get(3).embed());
        assertEquals("image.png", links.get(3).target());
        assertEquals("Both", links.get(4).target());
        assertEquals("Sec", links.get(4).heading());
        assertEquals("alias", links.get(4).alias());
        assertEquals("[[Note]]", text.substring(links.get(0).start(), links.get(0).end()));
    }

    @Test
    void ignoresLinksInCodeAndFrontMatter() {
        String text = "---\nrelated: \"[[FromYaml]]\"\n---\n"
                + "Real [[A]] and `[[InlineCode]]` and ``x [[Double]] y``\n"
                + "```\n[[Fenced]]\n```\n"
                + "~~~md\n[[Tilde]]\n~~~\n"
                + "after [[B]]";
        List<String> targets = VaultLinks.parseLinks(text).stream().map(VaultLinks.WikiLink::target).toList();
        // front-matter 属性里的链接算（Obsidian 1.4+），代码里的不算
        assertEquals(List.of("FromYaml", "A", "B"), targets);
    }

    @Test
    void indentedCodeBlocksAreNotLinksButListContinuationsAre() {
        String text = "Para\n\n    [[InIndentedCode]]\n\tand [[TabCode]]\n\nText [[Real]]\n"
                + "- item\n    continued [[InList]]\n";
        List<String> targets = VaultLinks.parseLinks(text).stream().map(VaultLinks.WikiLink::target).toList();
        assertEquals(List.of("Real", "InList"), targets);
    }

    @Test
    void indentedLineFollowsCommonMark() {
        // ATX 标题之后（无空行）的缩进行是代码块；段落之后的缩进行是段落延续（不是代码）
        assertEquals(List.of(), VaultLinks.parseLinks("# Title\n    [[CodeAfterHeading]]\n").stream().map(VaultLinks.WikiLink::target).toList());
        assertEquals(List.of("Continuation"), VaultLinks.parseLinks("Some paragraph\n    [[Continuation]]\n").stream().map(VaultLinks.WikiLink::target).toList());
        assertEquals(List.of(), VaultLinks.parseLinks("***\n    [[AfterRule]]\n").stream().map(VaultLinks.WikiLink::target).toList());
        assertEquals(List.of(), VaultLinks.parseLinks("    [[AtStart]]\n").stream().map(VaultLinks.WikiLink::target).toList());
    }

    @Test
    void escapedPipeAliasInTablesKeepsItsEscape() {
        String text = "| Client | Note |\n|---|---|\n| [[Acme\\|Acme Ltd]] | x |";
        VaultLinks.WikiLink l = VaultLinks.parseLinks(text).get(0);
        assertEquals("Acme", l.target());
        assertEquals("Acme Ltd", l.alias());
        assertEquals("| Client | Note |\n|---|---|\n| [[Acme Group\\|Acme Ltd]] | x |",
                VaultLinks.rewrite(text, List.of(l), List.of("Acme Group")));
    }

    @Test
    void unclosedFenceHidesRestOfFile() {
        assertTrue(VaultLinks.parseLinks("```\n[[Hidden]]\n").isEmpty());
    }

    @Test
    void parsesTagsFromBodyAndFrontMatter() {
        String text = "---\ntags: [Contract, \"#due-diligence\"]\n---\n"
                + "Body #Litigation/appeal and #2026 and a#notatag and (#paren) `#code`\n"
                + "# Heading is not a tag\n#中文标签";
        assertEquals(List.of("contract", "due-diligence", "litigation/appeal", "paren", "中文标签"),
                VaultLinks.parseTags(text));
    }

    @Test
    void parsesYamlListTags() {
        String text = "---\ntitle: x\ntags:\n  - one\n  - two\nother: y\n---\nbody";
        assertEquals(List.of("one", "two"), VaultLinks.parseTags(text));
    }

    @Test
    void rewriteKeepsHeadingAliasAndEmbed() {
        String text = "x ![[Old#H|a]] y [[Keep]]";
        List<VaultLinks.WikiLink> links = VaultLinks.parseLinks(text);
        java.util.ArrayList<String> targets = new java.util.ArrayList<>();
        targets.add("New");
        targets.add(null);
        assertEquals("x ![[New#H|a]] y [[Keep]]", VaultLinks.rewrite(text, links, targets));
    }

    // ---- 解析 ----

    private static VaultLinkIndex index(String... paths) {
        VaultLinkIndex idx = new VaultLinkIndex();
        for (String p : paths) idx.put(p, "");
        return idx;
    }

    @Test
    void resolvesByNameCaseInsensitively() {
        VaultLinkIndex idx = index("Clients/Acme.md", "img/logo.PNG", "Readme.md");
        assertEquals("Clients/Acme.md", idx.resolve("acme", "Readme.md"));
        assertEquals("Clients/Acme.md", idx.resolve("Acme.md", "Readme.md"));
        assertEquals("img/logo.PNG", idx.resolve("logo.png", "Readme.md"));
        assertNull(idx.resolve("Missing", "Readme.md"));
    }

    @Test
    void ambiguousNamePrefersRootPathThenSameFolderThenShallowest() {
        VaultLinkIndex idx = index("Note.md", "a/Note.md", "a/b/Note.md", "c/d/Note.md");
        assertEquals("Note.md", idx.resolve("Note", "c/d/Other.md"));
        VaultLinkIndex idx2 = index("a/Note.md", "a/b/Note.md", "c/d/Note.md");
        assertEquals("c/d/Note.md", idx2.resolve("Note", "c/d/Other.md"));
        assertEquals("a/Note.md", idx2.resolve("Note", "x/Other.md"));
    }

    @Test
    void pathTargetsMatchBySuffix() {
        VaultLinkIndex idx = index("a/b/Note.md", "c/b/Note.md");
        assertEquals("c/b/Note.md", idx.resolve("c/b/Note", "x.md"));
        assertEquals("a/b/Note.md", idx.resolve("A/B/note", "x.md"));
        assertNull(idx.resolve("z/Note", "x.md"));
    }

    @Test
    void linkTextIsShortestUniqueForm() {
        VaultLinkIndex idx = index("a/Note.md", "b/Note.md", "c/Unique.md", "img/pic.png");
        assertEquals("a/Note", idx.linkText("a/Note.md"));
        assertEquals("Unique", idx.linkText("c/Unique.md"));
        assertEquals("pic.png", idx.linkText("img/pic.png"));
    }

    @Test
    void backlinksAndUnresolved() {
        VaultLinkIndex idx = new VaultLinkIndex();
        Map<String, String> files = Map.of(
                "A.md", "Links to [[B]]\nand [[Ghost]]",
                "B.md", "Back to [[a]]",
                "sub/C.md", "first line\n![[B#Top]] again");
        files.forEach(idx::put);
        List<VaultLinkIndex.Backlink> bl = idx.backlinks("B.md", files::get);
        assertEquals(2, bl.size());
        assertEquals("A.md", bl.get(0).source());
        assertEquals(1, bl.get(0).line());
        assertEquals("sub/C.md", bl.get(1).source());
        assertEquals(2, bl.get(1).line());
        assertEquals("![[B#Top]] again", bl.get(1).context());
        assertEquals(Map.of("Ghost", List.of("A.md")), idx.unresolved());

        // 新建 Ghost.md 后，旧的悬空链接立即可解析
        idx.put("Ghost.md", "");
        assertTrue(idx.unresolved().isEmpty());
    }

    // ---- 重命名改写 ----

    @Test
    void renameRewritesInboundLinksKeepingDecorations() {
        VaultLinkIndex before = new VaultLinkIndex();
        before.put("Old.md", "");
        before.put("Other.md", "");
        String src = "See [[Old]], [[old#Sec|label]], ![[Old]] and [[Other]]. `[[Old]]` stays.";
        before.put("Src.md", src);
        Map<String, String> moves = Map.of("Old.md", "folder/New Name.md");
        assertEquals(List.of("Src.md"), before.notesLinkingTo(moves));
        VaultLinkIndex after = before.withMoves(moves);
        assertEquals("See [[New Name]], [[New Name#Sec|label]], ![[New Name]] and [[Other]]. `[[Old]]` stays.",
                VaultLinkIndex.rewriteForMoves(src, "Src.md", before, after, moves));
    }

    @Test
    void renameIntoAmbiguousNameUsesFullPath() {
        VaultLinkIndex before = index("x/Draft.md", "y/Memo.md");
        Map<String, String> moves = Map.of("x/Draft.md", "x/Memo.md");
        VaultLinkIndex after = before.withMoves(moves);
        assertEquals("[[x/Memo]]", VaultLinkIndex.rewriteForMoves("[[Draft]]", "z.md", before, after, moves));
    }

    @Test
    void renameRewritesFrontMatterPropertiesTablesButNotIndentedCode() {
        VaultLinkIndex before = new VaultLinkIndex();
        before.put("Acme.md", "");
        String src = "---\nclient: \"[[Acme]]\"\nrelated:\n  - \"[[Acme]]\"\n---\n"
                + "| a | [[Acme\\|Acme Ltd]] |\n\n    [[Acme]] in code\n";
        before.put("Src.md", src);
        Map<String, String> moves = Map.of("Acme.md", "Acme Group.md");
        String out = VaultLinkIndex.rewriteForMoves(src, "Src.md", before, before.withMoves(moves), moves);
        assertEquals("---\nclient: \"[[Acme Group]]\"\nrelated:\n  - \"[[Acme Group]]\"\n---\n"
                + "| a | [[Acme Group\\|Acme Ltd]] |\n\n    [[Acme]] in code\n", out);
    }

    @Test
    void renameWithoutInboundLinksLeavesTextUntouched() {
        VaultLinkIndex before = index("A.md", "B.md");
        Map<String, String> moves = Map.of("A.md", "A2.md");
        String text = "[[B]] only";
        assertSame(text, VaultLinkIndex.rewriteForMoves(text, "z.md", before, before.withMoves(moves), moves));
    }

    @Test
    void suggestPrefersNamePrefix() {
        VaultLinkIndex idx = index("Contracts/Lease.md", "Release notes.md", "img/lease.png");
        assertEquals(List.of("Contracts/Lease.md", "img/lease.png", "Release notes.md"), idx.suggest("lea", 10));
    }

    @Test
    void folderRemovalIsProportionalToTheFolderNotTheVault() {
        VaultLinkIndex idx = new VaultLinkIndex();
        for (int i = 0; i < 50_000; i++) idx.put("big/f" + i + ".png", null);
        for (int i = 0; i < 2_000; i++) idx.put("small" + i + "/x.png", null);
        long t0 = System.nanoTime();
        for (int i = 0; i < 2_000; i++) idx.removeUnder("small" + i);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(50_000, idx.size());
        assertTrue(ms < 1_000, "2000 folder removals in a 52k-file vault took " + ms + " ms");
    }
}
