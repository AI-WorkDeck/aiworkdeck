// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.aigc;

import com.checkba.brand.BrandTestSupport;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.checkba.service.aigc.AigcTestLabels.*;
import static org.junit.jupiter.api.Assertions.*;

class AigcFileLabelsTest {

    private static final String CN = "https://www.aiworkdeck.com";
    private static final String CONVERSATION = "conv-secret-77";

    @TempDir Path dir;

    @AfterEach void clear() { ToolContextHolder.clear(); }

    @ParameterizedTest
    @ValueSource(strings = {"docx", "pptx", "xlsx", "pdf", "png"})
    void aNewFileGetsARecordAndItsNumberLeadsBackToTheGeneration(String ext) throws Exception {
        byte[] marked = mainland(dir, true).stamp(sample(ext), ext, "create-file", 7L, CONVERSATION);

        var entry = entryOf(marked, ext, dir, "create-file");
        assertEquals(7L, entry.userId());
        assertEquals(CONVERSATION, entry.conversationId());

        // What the file says: the seven fields of the standard, the company and the number. Nothing of the matter or the user.
        var json = new ObjectMapper().readTree(record(marked, ext));
        List<String> names = new ArrayList<>();
        json.fieldNames().forEachRemaining(names::add);
        assertEquals(List.of("Label", "ContentProducer", "ProduceID", "ReservedCode1", "ContentPropagator", "PropagateID", "ReservedCode2"), names);
        assertEquals(COMPANY, json.path("ContentPropagator").asText());
        assertEquals(entry.id(), json.path("PropagateID").asText());
        assertEquals("", json.path("ReservedCode1").asText() + json.path("ReservedCode2").asText());
        assertFalse(record(marked, ext).contains(CONVERSATION) || record(marked, ext).contains("create-file"));
    }

    @Test
    void inAToolCallTheConversationComesFromTheCall() {
        ToolContextHolder.set(new ToolContext(1L, CONVERSATION, 7L, null, null, null, null, null, null, null, null, null, null));
        assertEquals(CONVERSATION, entryOf(mainland(dir, true).stamp(sample("docx"), "docx", "write-docx"), "docx", dir, "write-docx").conversationId());
    }

    @Test
    void nobodyElseMarksAnything() throws Exception {
        byte[] plain = sample("docx");
        List<AigcFileLabels> others = List.of(
                international(dir),
                mainland(dir, false),                                              // own key or a model on this computer
                of(false, CN, "cn", dir, true),                                    // a server
                of(true, "https://ai.lawfirm.example", "cn", dir, true),           // self-hosted
                of(true, CN, "", dir, true));                                      // no site chosen yet
        for (int i = 0; i < others.size(); i++) assertUntouched(others.get(i), plain, "case " + i);
        BrandTestSupport.with("acme", () -> assertUntouched(mainland(dir, true), plain, "another brand"));
        assertFalse(Files.exists(dir.resolve("aigc-labels")), "and nothing is written down");
    }

    private void assertUntouched(AigcFileLabels labels, byte[] plain, String which) throws Exception {
        assertSame(plain, labels.stamp(plain, "docx", "create-file", 7L, CONVERSATION), which);
        labels.reserve("image-1", "image-asset");
        assertSame(plain, labels.stampReserved("image-1", plain, "docx"), which);
        Path file = Files.write(dir.resolve("same.docx"), plain);
        labels.stamp(file, "docx", "create-file", 7L, CONVERSATION);
        assertArrayEquals(plain, Files.readAllBytes(file), which);
    }

    @Test
    void theInternationalAppLeavesARecordInAFileAlone() {
        byte[] marked = marked("docx", "old");
        byte[] pdf = sample("pdf");
        assertFalse(international(dir).enabled());
        assertSame(pdf, international(dir).carry(marked, "docx", pdf, "pdf"));
        assertSame(marked, international(dir).stamp(marked, "docx", "create-file", 7L, null));
    }

    @Test
    void aFileOnDiskIsReplacedInOneStepAndNothingIsLeftBehind() throws Exception {
        Path folder = Files.createDirectory(dir.resolve("matter"));
        Path file = Files.write(folder.resolve("a.pptx"), sample("pptx"));
        mainland(dir, true).stamp(file, "pptx", "pptx-generate", 7L, CONVERSATION);
        entryOf(Files.readAllBytes(file), "pptx", dir, "pptx-generate");
        try (var list = Files.list(folder)) { assertEquals(List.of(file), list.toList()); }
    }

    @Test
    void whatIsMadeFromAMarkedFileKeepsItsNumberWhateverModelIsInUse() throws Exception {
        for (boolean platform : new boolean[]{true, false}) {
            AigcFileLabels labels = mainland(dir, platform);
            assertEquals("old", numberIn(labels.carry(marked("docx", "old"), "docx", sample("pdf"), "pdf"), "pdf"));
            Path png = Files.write(dir.resolve("new.png"), sample("png"));
            labels.carry(Files.write(dir.resolve("old.png"), marked("png", "old")), "png", png, "png");
            assertEquals("old", numberIn(Files.readAllBytes(png), "png"));
            assertEquals("old", numberIn(labels.rewrite(marked("docx", "old"), sample("docx"), "docx", "write-docx"), "docx"));
        }
        byte[] pdf = sample("pdf");
        assertSame(pdf, mainland(dir, true).carry(sample("docx"), "docx", pdf, "pdf"), "a file of the user's own has none to pass on");
        assertFalse(Files.exists(dir.resolve("aigc-labels")), "no new number was given out");
    }

    @Test
    void aRecordOfAnotherKindIsNotCopied() {
        byte[] foreign = AigcFileMark.write(sample("docx"), "docx", "whatever someone wrote here");
        byte[] pdf = sample("pdf");
        assertSame(pdf, mainland(dir, true).carry(foreign, "docx", pdf, "pdf"));
    }

    @Test
    void aReservedImageIsTheSameEveryTime() {
        AigcFileLabels labels = mainland(dir, true);
        byte[] plain = sample("png");
        assertSame(plain, labels.stampReserved("task-1", plain, "png"), "not reserved: made with the user's own key");
        labels.reserve("task-1", "image-asset");
        byte[] marked = labels.stampReserved("task-1", plain, "png");
        assertEquals("task-1", entryOf(marked, "png", dir, "image-asset").id());
        assertArrayEquals(marked, mainland(dir, false).stampReserved("task-1", plain, "png"), "fetched later, after a change of model");
    }

    @Test
    void aFileIsDeliveredWhateverGoesWrong() throws Exception {
        byte[] broken = "not a file".getBytes(StandardCharsets.UTF_8);
        for (String ext : new String[]{"docx", "pptx", "xlsx", "pdf", "png", "md", "svg"}) {
            assertSame(broken, mainland(dir, true).stamp(broken, ext, "create-file", 7L, null));
        }
        assertFalse(Files.exists(dir.resolve("aigc-labels")), "no line for a file without a record");
        assertDoesNotThrow(() -> mainland(dir, true).stamp(dir.resolve("missing.docx"), "docx", "create-file", 7L, null));

        Files.writeString(dir.resolve("aigc-labels"), "a file where the folder should be");
        numberIn(mainland(dir, true).stamp(sample("docx"), "docx", "create-file", 7L, null), "docx");
    }
}
