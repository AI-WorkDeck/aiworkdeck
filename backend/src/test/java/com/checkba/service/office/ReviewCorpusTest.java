// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.office;

import com.checkba.storage.PendingOfficeDraftStore;
import com.checkba.storage.RetainedOriginalStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ReviewCorpusTest {
    @TempDir Path temporary;
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="office.review.corpus", matches=".+")
    @Test void all101RealExportsKeepTheFiveKnownLossesWithoutOrdinaryOrIntentFalseAlarms() throws Exception {
        Path root = Path.of(System.getProperty("office.review.corpus"));
        var models = new com.fasterxml.jackson.databind.ObjectMapper().readTree(root.resolve("model.json").toFile());
        var expected = Set.of("edpb-2026-v1-en.docx", "w2388-cell_last-tracked.docx", "w2388-empty_before_table-tracked.docx",
                "w2388-sect_self_empty-tracked.docx", "w2388-table_between-tracked.docx");
        var asked = new TreeSet<String>(); int total = 0;
        var guard = new OfficeSaveGuard(new RetainedOriginalStore(temporary, 256L << 20));
        try (var files = Files.list(root.resolve("out"))) {
            for (Path exported : files.sorted().toList()) {
                String name = exported.getFileName().toString(); total++;
                Path source = root.resolve("corpus").resolve(name.replaceFirst("^.*__", ""));
                var evidence = models.get(name); assertNotNull(evidence, name);
                var intent = new HashMap<String,Integer>();
                for (String kind : List.of("comments", "revisions")) {
                    var before = evidence.path("before").path(kind); var after = evidence.path("after").path(kind);
                    if (before.isIntegralNumber() && after.isIntegralNumber() && before.asInt() > after.asInt())
                        intent.put(kind, before.asInt() - after.asInt());
                }
                var context = new PendingOfficeDraftStore.Context(3, name, "corpus");
                var choice = guard.check(source, exported, name.substring(name.lastIndexOf('.') + 1), context, 1, Set.of(), false, intent);
                if (choice != null) {
                    asked.add(name);
                    System.out.println("REVIEW ASK " + name + " " + choice.findings().stream().map(f -> f.kind() + "=" + f.count()).toList());
                    assertEquals(name.startsWith("edpb") ? "contentControls" : "revisions", choice.findings().get(0).kind(), name);
                }
            }
        }
        System.out.println("REVIEW TOTAL " + total + " asked " + asked.size());
        assertEquals(101, total); assertEquals(expected, asked);
    }
}
