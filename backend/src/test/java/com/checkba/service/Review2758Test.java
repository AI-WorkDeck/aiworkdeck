// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.storage.*;
import com.checkba.version.WorkSessionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class Review2758Test {
    @TempDir Path root;
    private ProjectFileContentService content;
    private ProjectFile file;
    private Path source;
    private ProjectFileRepository files;
    private ProjectMemberService members;
    private ProjectStorageResolver resolver;
    private StorageServiceFactory factory;
    private Path fixture(String folder, String name) throws Exception {
        return Path.of(getClass().getResource("/office-loss-2891/" + folder + "/" + name).toURI());
    }
    @BeforeEach void prepare() throws Exception {
        var project = new Project(); project.setId(7L); project.setProjectType("CASE"); project.setUserId(3L);
        var projects = mock(ProjectRepository.class); when(projects.findById(7L)).thenReturn(Optional.of(project));
        var properties = new StorageProperties(); properties.getLocal().setRootPath(root.toString());
        resolver = new ProjectStorageResolver(properties, projects);
        source = root.resolve("projects/7/contract.docx"); Files.createDirectories(source.getParent());
        file = new ProjectFile(); file.setId(11L); file.setProjectId(7L); file.setUid("file-uid");
        file.setFilePath("projects/7/contract.docx"); file.setFileType("docx"); file.setName("Contract.docx.bak");
        files = mock(ProjectFileRepository.class); when(files.findById(11L)).thenReturn(Optional.of(file));
        members = mock(ProjectMemberService.class); when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        factory = mock(StorageServiceFactory.class); when(factory.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        content = ContentServiceTestSupport.create(files, factory, members, mock(ProjectFileAccessService.class), resolver, mock(WorkSessionService.class));
    }
    private byte[] preparePair(String name) throws Exception {
        Files.copy(fixture("source", name), source);
        file.setFileSize(Files.size(source));
        return Files.readAllBytes(fixture("exported", name));
    }
    private ProjectFileContentService.UploadResult save(byte[] bytes, long sequence, Set<String> accepted) throws Exception {
        return content.upload(11, 7, 3L, new ByteArrayInputStream(bytes), bytes.length, null, true, null,
                new ProjectFileContentService.SaveOrder("open-one", sequence), accepted);
    }


    private void fill() throws Exception {
        Path dir = Files.createDirectories(root.resolve("retained-originals/7/full"));
        try (var f = new java.io.RandomAccessFile(dir.resolve("original.bin").toFile(), "rw")) { f.setLength(RetainedOriginalStore.DEFAULT_BUDGET); }
    }
    private void blocked(String label, byte[] bytes, long seq, byte[] original) throws Exception {
        for (int i = 0; i < 3; i++) {
            var e = assertThrows(ProjectFileContentService.ContentWriteException.class, () -> save(bytes, seq, Set.of()));
            System.out.println("REVIEW " + label + " try " + (i + 1) + ": status=" + e.status() + " reason=" + e.reason() + " message=" + e.getMessage()
                + " sourceUnchanged=" + java.util.Arrays.equals(original, Files.readAllBytes(source)));
        }
    }
    // RED: an ordinary contract can never be saved again once the shared 5 GiB is used.
    @Test void redFullStoreMustNotStopAnOrdinarySaveForever() throws Exception {
        byte[] out = preparePair("contract.docx"); fill();
        blocked("full", out, 1, Files.readAllBytes(source));
        var choice = assertThrows(ProjectFileContentService.OfficeLossException.class, () -> save(out, 1, Set.of()));
        assertFalse(choice.draft().retained());
        assertTrue(save(out, 2, consent(choice)).complete());
    }
    private Set<String> consent(ProjectFileContentService.OfficeLossException error) {
        return error.draft().findings().stream().map(v -> v.fingerprint()).collect(java.util.stream.Collectors.toSet());
    }
    @Test void redFullStoreMustNotStopPuttingTheOriginalBack() throws Exception {
        byte[] out = preparePair("contract.docx"), original = Files.readAllBytes(source);
        save(out, 1, Set.of()); fill();
        var state = content.originalState(11, 7, 3L);
        var choice = assertThrows(ProjectFileContentService.OfficeLossException.class, () -> content.restoreOriginal(11, 7, 3L, state.currentSha256()));
        assertArrayEquals(out, Files.readAllBytes(source));
        content.restoreOriginal(11, 7, 3L, state.currentSha256(), "file-uid", consent(choice));
        assertArrayEquals(original, Files.readAllBytes(source));
    }
    @Test void redDamagedOriginalMustNotStopEverySaveForever() throws Exception {
        byte[] out = preparePair("contract.docx");
        save(out, 1, Set.of());
        try (var paths = Files.walk(root.resolve("retained-originals"))) {
            for (Path p : paths.filter(x -> x.endsWith("original.bin")).toList()) Files.writeString(p, "damaged");
        }
        byte[] now = Files.readAllBytes(source);
        var choice = assertThrows(ProjectFileContentService.OfficeLossException.class, () -> content.upload(11, 7, 3L,
                new ByteArrayInputStream(out), out.length, null, true, null, new ProjectFileContentService.SaveOrder("reopen", 1), Set.of()));
        assertArrayEquals(now, Files.readAllBytes(source));
        assertTrue(choice.draft().findings().stream().anyMatch(f -> f.kind().equals("originalDamaged")));
        try (var paths = Files.walk(root.resolve("retained-originals/7"))) {
            Path evidence = paths.filter(x -> x.getFileName().toString().startsWith(".damaged-")).findFirst().orElseThrow();
            assertEquals("damaged", Files.readString(evidence.resolve("original.bin")));
        }
        assertTrue(content.upload(11, 7, 3L, new ByteArrayInputStream(out), out.length, null, true, null,
                new ProjectFileContentService.SaveOrder("reopen", 2), consent(choice)).complete());
        assertTrue(content.upload(11, 7, 3L, new ByteArrayInputStream(out), out.length, null, true, null,
                new ProjectFileContentService.SaveOrder("another-open", 1), Set.of()).complete());
    }
    @Test void noPermissionNeverOverwrites() throws Exception {
        byte[] out = preparePair("contract.docx");
        byte[] original = Files.readAllBytes(source);
        Path dir = Files.createDirectories(root.resolve("retained-originals"));
        try (var ignored = denyNewEntries(dir)) { blocked("no-permission", out, 1, original); }
        assertArrayEquals(original, Files.readAllBytes(source));
        assertTrue(save(out, 1, Set.of()).complete());
    }
    /** Makes the operating system refuse new files in dir until closed: POSIX mode bits, or a deny ACE on NTFS. */
    private static AutoCloseable denyNewEntries(Path dir) throws java.io.IOException {
        var posix = Files.getFileAttributeView(dir, PosixFileAttributeView.class);
        if (posix != null) {
            posix.setPermissions(PosixFilePermissions.fromString("r-x------"));
            return () -> posix.setPermissions(PosixFilePermissions.fromString("rwx------"));
        }
        var view = Files.getFileAttributeView(dir, AclFileAttributeView.class);
        var before = view.getAcl();
        var user = dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
        var acl = new java.util.ArrayList<>(before);
        // Deny entries go first. An elevated token may own the folder as Administrators, so deny both.
        for (var principal : new java.util.LinkedHashSet<>(java.util.List.of(user, view.getOwner())))
            acl.add(0, AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(principal)
                    .setPermissions(AclEntryPermission.ADD_FILE, AclEntryPermission.ADD_SUBDIRECTORY).build());
        view.setAcl(acl);
        return () -> view.setAcl(before);
    }
    @Test void crashedCopyLeavesPendingWhichCountsForeverButSaveWorks() throws Exception {
        byte[] out = preparePair("contract.docx"), original = Files.readAllBytes(source);
        Path pending = Files.createDirectories(root.resolve("retained-originals/7/.pending-dead"));
        Files.write(pending.resolve("original.bin"), java.util.Arrays.copyOf(original, 100));
        save(out, 1, Set.of());
        try (var in = RetainedOriginalStore.forProject(root, 7).open("file-uid")) { assertArrayEquals(original, in.readAllBytes()); }
        assertFalse(Files.exists(pending), "stale unpublished staging must be removed under the writer lock");
    }
    // A file the engine opens but POI cannot walk: a dangling internal relationship.
    @Test void redDanglingRelationshipMustLeaveAWayToSave() throws Exception {
        byte[] out = preparePair("contract.docx");
        rewrite(source, "word/_rels/document.xml.rels", x -> x.replace("</Relationships>",
            "<Relationship Id=\"rIdGone\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/gone.png\"/></Relationships>"));
        byte[] original = Files.readAllBytes(source);
        var e = assertThrows(ProjectFileContentService.OfficeLossException.class, () -> save(out, 1, Set.of()));
        System.out.println("REVIEW dangling: status=" + e.status() + " reason=" + e.reason() + " findings=" + e.draft().findings() + " unchanged=" + java.util.Arrays.equals(original, Files.readAllBytes(source)));
        Set<String> all = e.draft().findings().stream().map(v -> v.fingerprint()).collect(java.util.stream.Collectors.toSet());
        assertTrue(save(out, 2, all).complete());
    }
    static void rewrite(Path zip, String entry, java.util.function.UnaryOperator<String> edit) throws Exception {
        try (var fs = java.nio.file.FileSystems.newFileSystem(zip)) {
            Path p = fs.getPath(entry); String before = Files.readString(p), after = edit.apply(before);
            assertNotEquals(before, after); Files.writeString(p, after);
        }
    }
    // What the lawyer is asked when they do ordinary work on purpose.
    @Test void deliberateEditsAskAgain() throws Exception {
        byte[] out = preparePair("contract.docx");
        String ins = "<w:p><w:ins w:id=\"9%d\" w:author=\"A\" w:date=\"2026-01-01T00:00:00Z\"><w:r><w:t>new</w:t></w:r></w:ins></w:p>";
        for (int remaining : new int[]{5, 4, 2, 1, 0}) {
            Path base = Files.write(root.resolve("s.docx"), out), next = Files.write(root.resolve("n.docx"), out);
            rewrite(base, "word/document.xml", x -> x.replaceFirst("<w:body>", "<w:body>" + (ins.formatted(1)).repeat(6)));
            rewrite(next, "word/document.xml", x -> x.replaceFirst("<w:body>", "<w:body><!-- -->" + (ins.formatted(1)).repeat(remaining)));
            Files.copy(base, source, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try { save(Files.readAllBytes(next), 100 - remaining, Set.of()); System.out.println("REVIEW revisions left " + remaining + ": saved"); }
            catch (ProjectFileContentService.OfficeLossException e) { System.out.println("REVIEW accepted revisions, " + remaining + " of 6 left: ASK " + e.draft().findings()); }
        }
    }
    @Test void recoveryManagerListsCopiesAndDeletesOnlyAnAuthorizedCurrentEntry() throws Exception {
        byte[] out = preparePair("smartart-minimal.docx");
        when(files.findByProjectId(7L)).thenReturn(java.util.List.of(file));
        assertThrows(ProjectFileContentService.OfficeLossException.class, () -> save(out, 1, Set.of()));
        var entries = content.keptFiles(7, 3L);
        assertEquals(Set.of("original", "draft"), entries.stream().map(ProjectFileContentService.KeptFile::kind).collect(java.util.stream.Collectors.toSet()));
        var original = entries.stream().filter(e -> e.kind().equals("original")).findFirst().orElseThrow();
        byte[] before = Files.readAllBytes(source);
        when(members.hasWritePermission(7L, 3L)).thenReturn(false);
        assertEquals(403, assertThrows(ProjectFileContentService.ContentWriteException.class, () -> content.deleteKeptFile(7, 3L, original)).status());
        when(members.hasWritePermission(7L, 3L)).thenReturn(true);
        file.setUid("replacement");
        assertEquals(409, assertThrows(ProjectFileContentService.ContentWriteException.class, () -> content.deleteKeptFile(7, 3L, original)).status());
        file.setUid("file-uid");
        assertTrue(content.deleteKeptFile(7, 3L, original));
        assertArrayEquals(before, Files.readAllBytes(source));
        assertEquals(java.util.List.of("draft"), content.keptFiles(7, 3L).stream().map(ProjectFileContentService.KeptFile::kind).toList());
    }

    @Test void formatsOutsideThisOfficeChangeKeepTheirMasterSavePathWhenTheStoreIsFull() throws Exception {
        Files.writeString(source, "first"); fill();
        for (String type : java.util.List.of("txt", "md", "pdf", "svg", "doc", "odt")) {
            file.setFileType(type);
            byte[] edited = ("edited " + type).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(save(edited, java.util.List.of("txt", "md", "pdf", "svg", "doc", "odt").indexOf(type) + 1, Set.of()).complete());
            assertArrayEquals(edited, Files.readAllBytes(source));
        }
    }

}
