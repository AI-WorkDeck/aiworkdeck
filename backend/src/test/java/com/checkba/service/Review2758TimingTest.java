// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;
import com.checkba.model.entity.*; import com.checkba.repository.*; import com.checkba.storage.*; import com.checkba.version.WorkSessionService;
import org.junit.jupiter.api.*; import org.junit.jupiter.api.io.TempDir;
import java.io.*; import java.nio.file.*; import java.util.*; import java.util.zip.*;
import static org.mockito.ArgumentMatchers.*; import static org.mockito.Mockito.*;
class Review2758TimingTest {
    @TempDir Path root;
    static byte[] big(int mb) throws Exception {
        var b = new ByteArrayOutputStream(); var r = new Random(5); int parts = Math.max(1, mb / 10);
        try (var z = new ZipOutputStream(b)) { z.setLevel(1);
            var ct = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Default Extension=\"jpeg\" ContentType=\"image/jpeg\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>";
            var rel = new StringBuilder(); for (int i = 0; i < parts; i++) rel.append("<Relationship Id=\"p" + i + "\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/i" + i + ".jpeg\"/>");
            String head = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">";
            var es = new LinkedHashMap<String, byte[]>(); es.put("[Content_Types].xml", ct.getBytes());
            es.put("_rels/.rels", (head + "<Relationship Id=\"r1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>").getBytes());
            es.put("word/_rels/document.xml.rels", (head + rel + "</Relationships>").getBytes());
            es.put("word/document.xml", "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>Clause</w:t></w:r></w:p></w:body></w:document>".getBytes());
            for (int i = 0; i < parts; i++) { byte[] x = new byte[mb * 1048576 / parts]; r.nextBytes(x); es.put("word/media/i" + i + ".jpeg", x); }
            for (var e : es.entrySet()) { z.putNextEntry(new ZipEntry(e.getKey())); z.write(e.getValue()); z.closeEntry(); } }
        return b.toByteArray();
    }
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="office.review.timing", matches="true")
    @Test void timing() throws Exception {
        for (int mb : new int[]{200}) { byte[] bytes = big(mb); var first = new ArrayList<Long>(); var next = new ArrayList<Long>();
            for (int n = 0; n < 6; n++) { Path r = Files.createDirectories(root.resolve(mb + "-" + n));
                var project = new Project(); project.setId(7L); project.setProjectType("CASE"); project.setUserId(3L);
                var projects = mock(ProjectRepository.class); when(projects.findById(any())).thenReturn(Optional.of(project));
                var p = new StorageProperties(); p.getLocal().setRootPath(r.toString()); var resolver = new ProjectStorageResolver(p, projects);
                Path source = r.resolve("projects/7/c.docx"); Files.createDirectories(source.getParent()); Files.write(source, bytes);
                var file = new ProjectFile(); file.setId(11L); file.setProjectId(7L); file.setUid("u"); file.setFilePath("projects/7/c.docx"); file.setFileType("docx"); file.setName("c.docx"); file.setExternalPath(source.toString());
                var files = mock(ProjectFileRepository.class); when(files.findById(11L)).thenReturn(Optional.of(file));
                var members = mock(ProjectMemberService.class); when(members.hasWritePermission(7L, 3L)).thenReturn(true);
                var factory = mock(StorageServiceFactory.class); when(factory.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
                var content = ContentServiceTestSupport.create(files, factory, members, mock(ProjectFileAccessService.class), resolver, mock(WorkSessionService.class));
                for (int s = 1; s <= 3; s++) { long t = System.nanoTime();
                    content.upload(11, 7, 3L, new ByteArrayInputStream(bytes), bytes.length, null, true, null, new ProjectFileContentService.SaveOrder("a", s));
                    long ms = (System.nanoTime() - t) / 1_000_000; if (n > 0) (s == 1 ? first : next).add(ms); }
                try (var w = Files.walk(r)) { for (Path x : w.sorted(Comparator.reverseOrder()).toList()) Files.delete(x); }
            }
            Collections.sort(first); Collections.sort(next);
            System.out.println("REVIEW " + mb + " MB (" + bytes.length + " bytes) first median=" + first.get(first.size() / 2) + "ms " + first + " later median=" + next.get(next.size() / 2) + "ms " + next);
        }
    }
}
