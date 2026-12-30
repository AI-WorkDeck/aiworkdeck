// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;
import com.checkba.model.entity.*; import com.checkba.repository.*; import com.checkba.storage.*; import com.checkba.version.WorkSessionService;
import org.junit.jupiter.api.*; import org.junit.jupiter.api.io.TempDir;
import java.io.*; import java.nio.file.*; import java.util.*; import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*; import static org.mockito.ArgumentMatchers.*; import static org.mockito.Mockito.*;
/** RED on PR 2758, green on its base: ordinary files that saved before must still have a way to save. */
class Review2758FilesTest {
    @TempDir Path root; Path fixture(String folder, String name) throws Exception { return Path.of(getClass().getResource("/office-loss-2891/" + folder + "/" + name).toURI()); }
    void save(String label, String type, byte[] before, byte[] after) throws Exception {
        var project = new Project(); project.setId(7L); project.setProjectType("CASE"); project.setUserId(3L);
        var projects = mock(ProjectRepository.class); when(projects.findById(any())).thenReturn(Optional.of(project));
        var p = new StorageProperties(); p.getLocal().setRootPath(root.toString()); var resolver = new ProjectStorageResolver(p, projects);
        Path source = root.resolve("projects/7/c." + type); Files.createDirectories(source.getParent()); Files.write(source, before);
        var file = new ProjectFile(); file.setId(11L); file.setProjectId(7L); file.setUid("u"); file.setFilePath("projects/7/c." + type); file.setFileType(type); file.setName("c." + type);
        var files = mock(ProjectFileRepository.class); when(files.findById(11L)).thenReturn(Optional.of(file));
        var members = mock(ProjectMemberService.class); when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        var factory = mock(StorageServiceFactory.class); when(factory.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        var content = ContentServiceTestSupport.create(files, factory, members, mock(ProjectFileAccessService.class), resolver, mock(WorkSessionService.class));
        try {
            assertTrue(content.upload(11, 7, 3L, new ByteArrayInputStream(after), after.length, null, true, null,
                    new ProjectFileContentService.SaveOrder("a", 1)).complete());
        } catch (ProjectFileContentService.OfficeLossException choice) {
            assertArrayEquals(before, Files.readAllBytes(source), "source is protected until the user chooses");
            assertFalse(choice.draft().findings().isEmpty());
            var accepted = choice.draft().findings().stream().map(f -> f.fingerprint()).collect(java.util.stream.Collectors.toSet());
            assertTrue(content.upload(11, 7, 3L, new ByteArrayInputStream(after), after.length, null, true, null,
                    new ProjectFileContentService.SaveOrder("a", 2), accepted).complete());
        }
        assertArrayEquals(after, Files.readAllBytes(source));
        try (var kept = RetainedOriginalStore.forProject(root, 7).open("u")) { assertArrayEquals(before, kept.readAllBytes()); }
    }
    static byte[] encrypt(byte[] docx, String password) throws Exception {
        var info = new org.apache.poi.poifs.crypt.EncryptionInfo(org.apache.poi.poifs.crypt.EncryptionMode.agile); var e = info.getEncryptor(); e.confirmPassword(password);
        try (var fs = new org.apache.poi.poifs.filesystem.POIFSFileSystem()) { try (var out = e.getDataStream(fs)) { out.write(docx); } var b = new ByteArrayOutputStream(); fs.writeFilesystem(b); return b.toByteArray(); }
    }
    @Test void redPasswordProtectedContract() throws Exception { byte[] b = Files.readAllBytes(fixture("source", "contract.docx")); save("password-protected docx", "docx", encrypt(b, "x1"), encrypt(b, "x1")); }
    @Test void redGovernmentTemplate() throws Exception {
        // Small synthetic equivalent of GF-2025-2615: a compressible embedded font.
        Path source = root.resolve("font.docx"); Files.copy(fixture("source", "contract.docx"), source);
        try (var zip = FileSystems.newFileSystem(source)) {
            Path font = zip.getPath("word/fonts/test.odttf"); Files.createDirectories(font.getParent()); Files.write(font, new byte[32652]);
            Path types = zip.getPath("[Content_Types].xml"); Files.writeString(types, Files.readString(types).replace("</Types>", "<Default Extension=\"odttf\" ContentType=\"application/vnd.openxmlformats-officedocument.obfuscatedFont\"/></Types>"));
            Path rels = zip.getPath("word/_rels/document.xml.rels"); Files.writeString(rels, Files.readString(rels).replace("</Relationships>", "<Relationship Id=\"font-test\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/font\" Target=\"fonts/test.odttf\"/></Relationships>"));
        }
        save("GF-2025-2615 font equivalent", "docx", Files.readAllBytes(source), Files.readAllBytes(fixture("exported", "contract.docx")));
    }
    @Test void redLargeVideoInDeck() throws Exception {
        var b = new ByteArrayOutputStream(); byte[] v = new byte[70 << 20]; new Random(1).nextBytes(v);
        try (var in = new ZipInputStream(Files.newInputStream(fixture("source", "case-report.pptx"))); var z = new ZipOutputStream(b)) { z.setLevel(1); String slide = null;
            for (ZipEntry e; (e = in.getNextEntry()) != null;) { byte[] x = in.readAllBytes();
                if (e.getName().equals("[Content_Types].xml")) x = new String(x, "UTF-8").replaceFirst("(<Types[^>]*>)", "$1<Default Extension=\"mp4\" ContentType=\"video/mp4\"/>").getBytes("UTF-8");
                if (e.getName().equals("ppt/_rels/presentation.xml.rels")) x = new String(x, "UTF-8").replace("</Relationships>", "<Relationship Id=\"rIdVid\" Type=\"http://schemas.microsoft.com/office/2007/relationships/media\" Target=\"media/v.mp4\"/></Relationships>").getBytes("UTF-8");
                z.putNextEntry(new ZipEntry(e.getName())); z.write(x); z.closeEntry(); }
            z.putNextEntry(new ZipEntry("ppt/media/v.mp4")); z.write(v); z.closeEntry(); }
        save("deck with 70 MB video, unchanged", "pptx", b.toByteArray(), b.toByteArray()); }
    @Test void aPlainExportOfAnEncryptedSourceNamesThePasswordLoss() throws Exception {
        byte[] plain = Files.readAllBytes(fixture("source", "contract.docx"));
        Path source = Files.write(root.resolve("encrypted.docx"), encrypt(plain, "known-test-password"));
        Path exported = Files.write(root.resolve("plain.docx"), plain);
        var guard = new com.checkba.service.office.OfficeSaveGuard(new RetainedOriginalStore(root.resolve("kept"), 1_000_000));
        var context = new PendingOfficeDraftStore.Context(3, "password-file", "session");
        var choice = guard.check(source, exported, "docx", context, 1, Set.of(), true, java.util.Map.of());
        assertEquals("passwordRemoved", choice.findings().get(0).kind()); assertTrue(choice.retained());
        assertNull(guard.check(source, exported, "docx", context, 2, Set.of(choice.findings().get(0).fingerprint()), true, java.util.Map.of()));
    }

}
