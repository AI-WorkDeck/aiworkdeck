// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.cloud;

import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.UserService;
import com.checkba.service.mobile.MobileRelayClientService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.VersionException;
import com.checkba.version.objects.LocalVersionObjectStore.ObjectRef;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * C12 desktop half against a real library: without backup consent the smallest files go up free while they fit,
 * the rest are declared local-only, and the push is accepted; a colleague's pull fetches the free ones and keeps
 * a placeholder for the local-only one instead of failing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "security.local-mode=false",
        "collab.objects.free-per-file-bytes=1000",
        "collab.objects.free-per-project-bytes=1500"})
@ActiveProfiles("desktop")
class LargeFileSharingDesktopTest {
    static Path root;
    private static final String DB_URL = "jdbc:h2:mem:c12-desktop-" + System.nanoTime()
            + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE";

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) throws Exception {
        root = Files.createTempDirectory("c12-desktop");
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
        registry.add("spring.datasource.url", () -> DB_URL);
    }

    @LocalServerPort int port;
    @Autowired ProjectRepoService library;
    @Autowired GitHttpController git;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired DeviceTokenService tokens;

    String token(long projectId) throws Exception {
        Files.createDirectories(root.resolve("projects/" + projectId));
        Files.writeString(root.resolve("projects/" + projectId + "/合同.txt"), "初稿");
        library.init(projectId, "Synthetic", "test@example.com");
        User user = new User();
        user.setUsername("c12d_" + projectId); user.setDisplayName("沈砚"); user.setPassword(UserService.encodePassword("x"));
        user = users.save(user);
        jdbc.update("insert into project (id, name, project_type, listed_company_name, target_company_name, user_id) values (?, ?, ?, ?, ?, ?)",
                projectId, "c12d-" + projectId, "BLANK", "", "", user.getId());
        return tokens.issue(user.getId(), "c12-desktop").plaintext();
    }

    static ProjectRepoService machine(Path dir) {
        var props = new StorageProperties(); props.getLocal().setRootPath(dir.toString());
        return spy(new ProjectRepoService(new ProjectStorageResolver(props, null)));
    }

    static void media(Path file, int bytes, int seed) throws Exception {
        byte[] b = new byte[bytes]; new java.util.Random(seed).nextBytes(b); Files.write(file, b);
    }

    ProjectObjectSyncService sync(ProjectRepoService repos, ProjectObjectPlanService desktopPlans) {
        return sync(repos, desktopPlans, false);
    }

    @SuppressWarnings("unchecked")
    ProjectObjectSyncService sync(ProjectRepoService repos, ProjectObjectPlanService desktopPlans, boolean backupOn) {
        MobileRelayClientService relay = mock(MobileRelayClientService.class);
        if (!backupOn) doThrow(VersionException.userFacing("backup off")).when(relay).requireVersionObjectCloudConsent();
        ObjectProvider<MobileRelayClientService> relayProvider = mock(ObjectProvider.class);
        when(relayProvider.getIfAvailable()).thenReturn(relay);
        var sync = new ProjectObjectSyncService(repos, relayProvider, new ObjectMapper());
        ObjectProvider<ProjectObjectPlanService> plans = mock(ObjectProvider.class);
        when(plans.getIfAvailable()).thenReturn(desktopPlans);
        ReflectionTestUtils.setField(sync, "objectPlans", plans);
        return sync;
    }

    @Test
    void smallestGoFreeTheRestStayLocalAndAColleaguesPullKeepsAPlaceholder(@TempDir Path machines) throws Exception {
        long remote = 12201L;
        String token = token(remote);
        String url = "http://localhost:" + port + "/git/" + remote + ".git";

        ProjectRepoService sender = machine(machines.resolve("sender"));
        doReturn(Map.of()).when(sender).cloudWriteHeaders(anyLong(), anyString(), any(), any());
        Files.createDirectories(sender.workTree(1));
        media(sender.workTree(1).resolve("a.mp4"), 300, 1);
        media(sender.workTree(1).resolve("b.mp4"), 900, 2);
        media(sender.workTree(1).resolve("庭审录像.mp4"), 1200, 3);
        sender.init(1, "Synthetic", "s@example.test");
        List<ObjectRef> objects = sender.objects().list(1).stream().sorted(Comparator.comparingLong(ObjectRef::size)).toList();
        ObjectRef small = objects.get(0), medium = objects.get(1), big = objects.get(2);

        ProjectObjectPlanService senderPlans = mock(ProjectObjectPlanService.class);
        sync(sender, senderPlans).upload(1, url, "u", token);

        library.objects().verify(remote, small); // free, uploaded
        library.objects().verify(remote, medium); // free, uploaded (300 + 900 <= 1500)
        assertThrows(java.io.IOException.class, () -> library.objects().verify(remote, big), "over the per-file allowance: not uploaded");
        for (ObjectRef o : objects) git.requireObjectOrDeclared(remote, o); // the push would be accepted
        verify(senderPlans).recordLocalOnly(eq(1L), eq(big), eq("庭审录像.mp4"), isNull(), eq(true));

        // A colleague pulls the same history.
        ProjectRepoService colleague = machine(machines.resolve("colleague"));
        Files.createDirectories(colleague.workTree(2));
        colleague.init(2, "Synthetic", "c@example.test");
        try (var repo = colleague.open(2); Git g = new Git(repo)) {
            g.fetch().setRemote(sender.gitDir(1).toUri().toString()).setRefSpecs(new RefSpec("+refs/heads/master:refs/remotes/origin/master")).call();
        }
        ProjectObjectPlanService colleaguePlans = mock(ProjectObjectPlanService.class);
        sync(colleague, colleaguePlans).download(2, url, "u", token, "refs/remotes/origin/master");
        colleague.objects().verify(2, small);
        colleague.objects().verify(2, medium);
        verify(colleaguePlans).recordLocalOnly(eq(2L), eq(big), eq("庭审录像.mp4"), eq("沈砚"), eq(false));
    }

    /**
     * C49 (CEO 11-30): on a library the firm runs itself (not an official AI WorkDeck host), large files are the
     * firm's own storage. With no AWD account and backup consent off, every object still uploads (no free split,
     * nothing declared local-only) and AWD consent is never asked.
     */
    @Test
    void aCustomLibraryTakesEveryObjectWithoutAwdConsent(@TempDir Path machines) throws Exception {
        long remote = 12249L;
        String token = token(remote);
        String url = "http://localhost:" + port + "/git/" + remote + ".git";

        ProjectRepoService sender = machine(machines.resolve("sender"));
        doReturn(Map.of()).when(sender).cloudWriteHeaders(anyLong(), anyString(), any(), any());
        Files.createDirectories(sender.workTree(1));
        media(sender.workTree(1).resolve("a.mp4"), 300, 1);
        media(sender.workTree(1).resolve("庭审录像.mp4"), 1200, 3);
        sender.init(1, "Synthetic", "s@example.test");
        List<ObjectRef> objects = sender.objects().list(1);

        ProjectObjectPlanService senderPlans = mock(ProjectObjectPlanService.class);
        ProjectObjectSyncService sync = sync(sender, senderPlans);
        sync.setOfficialCaseBaseUrl("https://case.aiworkdeck.com");
        sync.upload(1, url, "u", token);

        for (ObjectRef o : objects) library.objects().verify(remote, o); // all uploaded, the 1200-byte one too
        verify(senderPlans, never()).recordLocalOnly(anyLong(), any(), any(), any(), anyBoolean());
    }

    /**
     * C12 step 2 (lane C, case-b): the colleague already had the case; the new version adds a local-only recording.
     * 取回 fast-forwards the mainline, which used to smudge every pointer, failed on the absent local-only object
     * (「Version object is unavailable」) and left the worktree half-applied. It must land, with no file (and no
     * pointer stub or temp file) where the local-only recording is.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aColleaguesFastForwardLandsAndLeavesTheLocalOnlyRecordingOut(@TempDir Path machines) throws Exception {
        long remote = 12202L;
        String token = token(remote);
        String url = "http://localhost:" + port + "/git/" + remote + ".git";

        ProjectRepoService sender = machine(machines.resolve("sender"));
        doReturn(Map.of()).when(sender).cloudWriteHeaders(anyLong(), anyString(), any(), any());
        Files.createDirectories(sender.workTree(1));
        Files.writeString(sender.workTree(1).resolve("说明.txt"), "第一版");
        sender.init(1, "Synthetic", "s@example.test");

        // The colleague has the first version already.
        ProjectRepoService colleague = machine(machines.resolve("colleague"));
        Files.createDirectories(colleague.workTree(2));
        colleague.init(2, "Synthetic", "c@example.test");
        try (var repo = colleague.open(2); Git g = new Git(repo)) {
            g.fetch().setRemote(sender.gitDir(1).toUri().toString()).setRefSpecs(new RefSpec("+refs/heads/master:refs/remotes/origin/master")).call();
            g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("refs/remotes/origin/master").call();
        }

        // The sender adds a small and an over-allowance recording and edits the note.
        media(sender.workTree(1).resolve("a.mp4"), 300, 1);
        media(sender.workTree(1).resolve("庭审录像.mp4"), 1200, 3);
        Files.writeString(sender.workTree(1).resolve("说明.txt"), "第二版");
        sender.commitAll(1, "加录像", "session", null, "沈砚", "s@example.test");
        List<ObjectRef> objects = sender.objects().list(1).stream().sorted(Comparator.comparingLong(ObjectRef::size)).toList();
        ObjectRef small = objects.get(0), big = objects.get(1);
        sync(sender, mock(ProjectObjectPlanService.class)).upload(1, url, "u", token);

        ProjectObjectPlanService colleaguePlans = mock(ProjectObjectPlanService.class);
        when(colleaguePlans.hasLocalOnly(2L)).thenReturn(true);
        when(colleaguePlans.isDeclaredLocalOnly(2L, big)).thenReturn(true);
        ObjectProvider<ProjectObjectPlanService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(colleaguePlans);
        ReflectionTestUtils.setField(colleague, "objectPlans", provider);
        try (var repo = colleague.open(2); Git g = new Git(repo)) {
            g.fetch().setRemote(sender.gitDir(1).toUri().toString()).setRefSpecs(new RefSpec("+refs/heads/master:refs/remotes/origin/master")).call();
        }
        sync(colleague, colleaguePlans).download(2, url, "u", token, "refs/remotes/origin/master");

        colleague.fastForwardMainline(2, "refs/remotes/origin/master");

        Path work = colleague.workTree(2);
        assertEquals("第二版", Files.readString(work.resolve("说明.txt")));
        assertArrayEquals(Files.readAllBytes(sender.workTree(1).resolve("a.mp4")), Files.readAllBytes(work.resolve("a.mp4")));
        assertFalse(Files.exists(work.resolve("庭审录像.mp4")), "no pointer stub where the local-only recording is");
        try (var listing = Files.list(work)) {
            assertEquals(List.of(), listing.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".tmp")).toList(), "no temp files left");
        }
        assertEquals(List.of(), colleague.pendingChanges(2), "the pull leaves nothing to submit");
        colleague.objects().verify(2, small);
    }

    /**
     * C12 step 3 (lane C, case-b): the sharer turns file backup on and submits again. The recording that was kept
     * local must now go up, so colleagues get it; before, the library's 「local-only」 answer made every later
     * submit skip it for good. A colleague's local-only object this computer does not hold is still skipped.
     */
    @Test
    void afterBackupIsTurnedOnTheNextSubmitSharesTheLocalOnlyRecording(@TempDir Path machines) throws Exception {
        long remote = 12203L;
        String token = token(remote);
        String url = "http://localhost:" + port + "/git/" + remote + ".git";

        ProjectRepoService sender = machine(machines.resolve("sender"));
        doReturn(Map.of()).when(sender).cloudWriteHeaders(anyLong(), anyString(), any(), any());
        Files.createDirectories(sender.workTree(1));
        media(sender.workTree(1).resolve("庭审录像.mp4"), 1200, 3);
        sender.init(1, "Synthetic", "s@example.test");
        ObjectRef big = sender.objects().list(1).get(0);

        sync(sender, mock(ProjectObjectPlanService.class)).upload(1, url, "u", token);
        assertThrows(java.io.IOException.class, () -> library.objects().verify(remote, big), "backup off: kept local");

        sync(sender, mock(ProjectObjectPlanService.class), true).upload(1, url, "u", token);
        library.objects().verify(remote, big); // backup on: shared now
    }

    /** Stateful stand-in for the desktop's local-only table (record / forget / lookups). */
    static ProjectObjectPlanService localOnlyTable() {
        Map<String, com.checkba.model.entity.ProjectObjectLocalOnly> rows = new java.util.concurrent.ConcurrentHashMap<>();
        ProjectObjectPlanService plans = mock(ProjectObjectPlanService.class);
        doAnswer(i -> {
            ObjectRef o = i.getArgument(1);
            var row = new com.checkba.model.entity.ProjectObjectLocalOnly();
            row.setObjectSha(o.sha256()); row.setObjectSize(o.size()); row.setMine(i.getArgument(4));
            rows.put(o.sha256(), row); return null;
        }).when(plans).recordLocalOnly(anyLong(), any(), any(), any(), anyBoolean());
        doAnswer(i -> { ObjectRef o = i.getArgument(1); rows.remove(o.sha256()); return null; })
                .when(plans).forgetLocalOnly(anyLong(), any());
        when(plans.hasLocalOnly(anyLong())).thenAnswer(i -> !rows.isEmpty());
        when(plans.declaration(anyLong(), any())).thenAnswer(i -> {
            ObjectRef o = i.getArgument(1);
            return java.util.Optional.ofNullable(rows.get(o.sha256())).filter(r -> r.getObjectSize() == o.size());
        });
        when(plans.isDeclaredLocalOnly(anyLong(), any())).thenAnswer(i -> plans.declaration(0L, i.getArgument(1)).isPresent());
        return plans;
    }

    /**
     * C12 step 3, colleague side (lane C r2, data-loss path): the sharer turns backup on and the kept-local
     * recording reaches the library. The colleague's next 取回 must write it into the case folder; before, the
     * object only went into the cache, the placeholder was cleared, and the next autosave recorded 「删除」 of the
     * sharer's evidence. While the placeholder record stands, a missing file is never a deletion.
     */
    @Test
    @SuppressWarnings("unchecked")
    void whenTheKeptLocalRecordingArrivesTheColleaguesPullWritesItAndNothingIsRecordedAsDeleted(@TempDir Path machines) throws Exception {
        keptLocalRecordingArrives(machines, 12204L, false);
    }

    /**
     * Review of dev-board#2147 (lane B): the index is locked (an external git) when the recording arrives. The file is
     * written but its stat cannot be refreshed, so the placeholder record stays; the next pull finds the file already
     * there and must still refresh it, or the spurious 「修改」 sticks for good.
     */
    @Test
    void anArrivalWhoseIndexRefreshFailedIsHealedByTheNextPull(@TempDir Path machines) throws Exception {
        keptLocalRecordingArrives(machines, 12205L, true);
    }

    @SuppressWarnings("unchecked")
    private void keptLocalRecordingArrives(Path machines, long remote, boolean indexLockedOnce) throws Exception {
        String token = token(remote);
        String url = "http://localhost:" + port + "/git/" + remote + ".git";

        ProjectRepoService sender = machine(machines.resolve("sender"));
        doReturn(Map.of()).when(sender).cloudWriteHeaders(anyLong(), anyString(), any(), any());
        Files.createDirectories(sender.workTree(1));
        Files.writeString(sender.workTree(1).resolve("说明.txt"), "第一版");
        sender.init(1, "Synthetic", "s@example.test");
        ProjectRepoService colleague = machine(machines.resolve("colleague"));
        Files.createDirectories(colleague.workTree(2));
        colleague.init(2, "Synthetic", "c@example.test");
        try (var repo = colleague.open(2); Git g = new Git(repo)) {
            g.fetch().setRemote(sender.gitDir(1).toUri().toString()).setRefSpecs(new RefSpec("+refs/heads/master:refs/remotes/origin/master")).call();
            g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("refs/remotes/origin/master").call();
        }
        media(sender.workTree(1).resolve("庭审录像.mp4"), 1200, 3);
        sender.commitAll(1, "加录像", "session", null, "沈砚", "s@example.test");
        ObjectRef big = sender.objects().list(1).get(0);
        sync(sender, mock(ProjectObjectPlanService.class)).upload(1, url, "u", token); // backup off: kept local

        ProjectObjectPlanService table = localOnlyTable();
        ObjectProvider<ProjectObjectPlanService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(table);
        ReflectionTestUtils.setField(colleague, "objectPlans", provider);
        try (var repo = colleague.open(2); Git g = new Git(repo)) {
            g.fetch().setRemote(sender.gitDir(1).toUri().toString()).setRefSpecs(new RefSpec("+refs/heads/master:refs/remotes/origin/master")).call();
        }
        sync(colleague, table).download(2, url, "u", token, "refs/remotes/origin/master");
        colleague.fastForwardMainline(2, "refs/remotes/origin/master");
        Path recording = colleague.workTree(2).resolve("庭审录像.mp4");
        assertFalse(Files.exists(recording), "placeholder while it is only on the sharer's computer");

        // Guard: the bytes reached the cache but are not in the case folder yet: still never a deletion.
        try (var in = Files.newInputStream(sender.workTree(1).resolve("庭审录像.mp4"))) { colleague.objects().importObject(2, big, in); }
        assertEquals(List.of(), colleague.pendingChanges(2), "a placeholder's missing file is not a deletion");

        // On a real machine the recording arrives long after the pull, so its index entry is not racily smudged:
        // it still holds the pointer stub's size and time. Pin that state; left to timing, this passed only by luck.
        try (var repo = colleague.open(2)) {
            var index = repo.lockDirCache();
            try {
                int stub = (int) repo.open(index.getEntry("庭审录像.mp4").getObjectId()).getSize();
                var editor = index.editor();
                editor.add(new org.eclipse.jgit.dircache.DirCacheEditor.PathEdit("庭审录像.mp4") {
                    @Override public void apply(org.eclipse.jgit.dircache.DirCacheEntry e) {
                        e.setLength(stub); e.setLastModified(java.time.Instant.now().minusSeconds(60));
                    }
                });
                assertTrue(editor.commit());
            } finally { index.unlock(); }
        }

        // The sharer turns backup on and submits; the colleague pulls (no new version, only the object).
        sync(sender, mock(ProjectObjectPlanService.class), true).upload(1, url, "u", token);
        if (indexLockedOnce) {
            Path lock = colleague.gitDir(2).resolve("index.lock");
            Files.writeString(lock, "");
            try { sync(colleague, table).download(2, url, "u", token, "refs/heads/master"); }
            finally { Files.delete(lock); }
            assertTrue(Files.exists(recording), "the file is written even though the index was locked");
            assertTrue(table.isDeclaredLocalOnly(2L, big), "the record stays until the index is refreshed");
        }
        sync(colleague, table).download(2, url, "u", token, "refs/heads/master");
        assertArrayEquals(Files.readAllBytes(sender.workTree(1).resolve("庭审录像.mp4")), Files.readAllBytes(recording),
                "the recording is written into the case folder");
        assertFalse(table.isDeclaredLocalOnly(2L, big), "placeholder cleared only once the file is there");
        assertEquals(List.of(), colleague.pendingChanges(2), "nothing to submit, above all no deletion");
    }

    /** The guard above covers colleagues' placeholders only: the sharer deleting their own kept-local file is recorded. */
    @Test
    @SuppressWarnings("unchecked")
    void theSharerDeletingTheirOwnKeptLocalRecordingIsStillRecorded(@TempDir Path machines) throws Exception {
        ProjectRepoService sender = machine(machines.resolve("sender"));
        Files.createDirectories(sender.workTree(1));
        media(sender.workTree(1).resolve("庭审录像.mp4"), 1200, 3);
        sender.init(1, "Synthetic", "s@example.test");
        ObjectRef big = sender.objects().list(1).get(0);
        ProjectObjectPlanService table = localOnlyTable();
        table.recordLocalOnly(1L, big, "庭审录像.mp4", null, true); // mine
        ObjectProvider<ProjectObjectPlanService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(table);
        ReflectionTestUtils.setField(sender, "objectPlans", provider);

        Files.delete(sender.workTree(1).resolve("庭审录像.mp4"));
        assertEquals(List.of("庭审录像.mp4"), sender.pendingChanges(1).stream().map(c -> c.path()).toList());
    }
}
