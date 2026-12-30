// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.*;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class ProjectCatalogServiceTest {
    ProjectRepository projects=mock(ProjectRepository.class);
    ProjectFileRepository files=mock(ProjectFileRepository.class);
    MobileProjectDirRepository dirs=mock(MobileProjectDirRepository.class);
    AddinProjectLinkRepository links=mock(AddinProjectLinkRepository.class);
    MobileProjectManifestRepository manifests=mock(MobileProjectManifestRepository.class);
    MobileRelayStoreService relay=mock(MobileRelayStoreService.class);
    StorageServiceFactory storage=mock(StorageServiceFactory.class);
    com.checkba.storage.StorageService bytes=mock(com.checkba.storage.StorageService.class);
    ProjectCatalogService service=new ProjectCatalogService(projects,files,dirs,links,manifests,relay,storage);
    @BeforeEach void storage(){when(storage.getStorageService()).thenReturn(bytes);}
    @Test void desktopLocationPreservesItsOwnUidAndOwnershipWhenMergedWithCloud() {
        var cloud=cloud(1L,"Formal");String desktopUid=UUID.randomUUID().toString();
        var row=desktop("desktop","7","Formal",desktopUid,1L);row.setProjectType("BLANK");row.setOwned(true);
        when(projects.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(cloud));
        when(dirs.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(row));
        var item=service.catalog(1L).get(0);
        assertEquals(cloud.getUid(),item.get("projectUid"));
        var location=(Map<?,?>)((List<?>)item.get("locations")).get(0);
        assertEquals(desktopUid,location.get("projectUid"));assertEquals("BLANK",location.get("projectType"));assertEquals(true,location.get("owned"));
    }
    @Test void standaloneFilesAreNotPublishedToTheAccountCatalog() {
        Project loose=cloud(8L,"Standalone files");loose.setProjectType(Project.LOOSE_FILES);
        Project assistantHome=cloud(9L,"Assistant workspace");assistantHome.setProjectType(Project.ASSISTANT);
        when(projects.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(loose,assistantHome));
        assertTrue(service.catalog(1L).isEmpty());
        verifyNoInteractions(files);
    }
    @Test void defaultWorkspaceIsTypedAndAccountPrivateWithoutNameMatching() {
        var scratch=cloud(21L,"Renamed workspace"); scratch.setProjectType(Project.SCRATCH);
        var ordinary=cloud(22L,"插件临时项目"); ordinary.setProjectType("BLANK");
        var projectService=mock(com.checkba.service.ProjectService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"projectService",projectService);
        when(projectService.getOrCreateScratchProject(1L)).thenReturn(scratch);
        when(projects.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(scratch,ordinary));
        var result=service.defaultProject(1L);
        assertEquals(scratch.getUid(),result.get("projectUid"));
        assertEquals(true,result.get("isDefault"));
        assertEquals(Project.SCRATCH,result.get("projectType"));
        assertEquals(false,service.catalog(1L).get(1).get("isDefault"));
        assertTrue(service.catalog(2L).isEmpty());
        assertThrows(IllegalArgumentException.class,()->service.fileList(2L,scratch.getUid()));
        verify(projectService).getOrCreateScratchProject(1L);
    }

    @Test void legacyDuplicateScratchRowsArePreservedButOnlyEarliestIsDefault() {
        Project first=cloud(1L,"scratch"), duplicate=cloud(2L,"scratch");
        first.setProjectType(Project.SCRATCH);duplicate.setProjectType(Project.SCRATCH);
        when(projects.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(duplicate,first));
        var catalog=service.catalog(1L);
        assertEquals(2,catalog.size());
        assertEquals(false,catalog.get(0).get("isDefault"));
        assertEquals(true,catalog.get(1).get("isDefault"));
    }

    Project cloud(long id,String name) { Project p=new Project();p.setId(id);p.setUserId(1L);p.setName(name);p.setUid(UUID.randomUUID().toString());return p; }
    MobileProjectDir desktop(String device,String key,String name,String uid,Long cloudId) {
        MobileProjectDir d=new MobileProjectDir();d.setUserId(1L);d.setDeviceId(device);d.setProjectKey(key);d.setName(name);d.setProjectUid(uid);d.setCloudProjectId(cloudId);return d;
    }
    @Test void sameNamesNeverMergeButStableIdentitiesDo() {
        String uid=UUID.randomUUID().toString();
        when(dirs.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(desktop("a","1","same",uid,null),desktop("b","1","same",uid,null),desktop("c","1","same",null,null)));
        var catalog=service.catalog(1L);assertEquals(2,catalog.size());
        assertEquals(2,((List<?>)catalog.get(0).get("locations")).size());
        assertEquals(service.catalog(1L),catalog,"legacy identities remain stable on repeated reads");
    }
    @Test void foreignCloudMappingCannotMergeOrRevealOtherAccounts() {
        Project owned=cloud(8L,"owned");
        when(projects.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(owned));
        when(dirs.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(desktop("a","1","same",null,99L)));
        var catalog=service.catalog(1L);assertEquals(2,catalog.size());
        assertNotEquals(owned.getUid(),catalog.get(0).get("projectUid"));
        assertThrows(IllegalArgumentException.class,()->service.fileList(2L,owned.getUid()));
    }
    @Test void verifiedCloudMappingAndPluginShadowBecomeLocationsNotDuplicateProjects() {
        Project owned=cloud(8L,"case"),shadow=cloud(9L,"shadow");
        when(projects.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(owned,shadow));
        when(dirs.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(desktop("a","1","case",null,8L)));
        AddinProjectLink link=new AddinProjectLink();link.setCloudProjectId(9L);link.setDeviceId("a");link.setProjectKey("1");
        when(links.findByUserId(1L)).thenReturn(List.of(link));
        var catalog=service.catalog(1L);assertEquals(1,catalog.size());assertEquals(owned.getUid(),catalog.get(0).get("projectUid"));
        assertEquals(3,((List<?>)catalog.get(0).get("locations")).size());
    }
    @Test void unavailableSubscriptionOnlyExcludesBackupsAndPreservesCloudAndDesktopMetadata() {
        MobileFileBackupRepository backups=mock(MobileFileBackupRepository.class);
        UserRepository users=mock(UserRepository.class);
        CloudStorageQuotaService quota=mock(CloudStorageQuotaService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"backups",backups);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"users",users);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"quota",quota);
        User user=new User();user.setFileCloudBackupEnabled(true);
        when(users.findById(1L)).thenReturn(Optional.of(user));
        when(quota.subscriptionQuota(1L)).thenThrow(new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE,"billing unavailable"));when(quota.canReadBackups(1L)).thenThrow(new MobileBillingFailureException(MobileBillingKind.UNAVAILABLE,"billing unavailable"));
        Project cloud=cloud(8L,"case");
        when(projects.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(cloud));
        when(dirs.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(desktop("a","1","case",null,8L)));
        ProjectFile file=new ProjectFile();file.setId(10L);file.setName("cloud.pdf");file.setUid(UUID.randomUUID().toString());
        when(files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(8L)).thenReturn(List.of(file));
        MobileProjectManifest snapshot=new MobileProjectManifest();
        snapshot.setPayloadJson("{\"files\":[{\"id\":\"2\",\"name\":\"desktop.pdf\",\"path\":\"desktop.pdf\",\"size\":42}],\"truncated\":false}");
        when(manifests.findByUserIdAndDeviceIdAndProjectKey(1L,"a","1")).thenReturn(Optional.of(snapshot));
        for(boolean online:List.of(false,true)) {
            when(relay.isDeviceOnline(1L,"a")).thenReturn(online);
            var result=service.fileList(1L,cloud.getUid());var entries=(List<Map<String,Object>>)result.get("files");
            assertEquals(2,entries.size());assertEquals("cloud",entries.get(0).get("source"));
            assertEquals("cloud.pdf",entries.get(0).get("name"));assertEquals("desktop",entries.get(1).get("source"));
            assertEquals("desktop.pdf",entries.get(1).get("name"));assertEquals(online,entries.get(1).get("online"));
            assertEquals(false,result.get("truncated"));
        }
        verifyNoInteractions(backups);
    }

    @Test void cloudAndCachedDesktopFilesMergeOnlyByUidAndKeepRoutes() {
        Project owned=cloud(8L,"case");String fileUid=UUID.randomUUID().toString();
        when(projects.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(owned));
        when(dirs.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(desktop("a","1","case",null,8L)));
        ProjectFile file=new ProjectFile();file.setId(10L);file.setName("contract.docx");file.setUid(fileUid);file.setFilePath("projects/8/contract.docx");file.setFileSize(1L);
        when(bytes.exists(file.getFilePath())).thenReturn(true);when(bytes.getSize(file.getFilePath())).thenReturn(1024L);
        when(files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(8L)).thenReturn(List.of(file));
        MobileProjectManifest manifest=new MobileProjectManifest();manifest.setPayloadJson("{\"files\":[{\"id\":\"2\",\"uid\":\""+fileUid+"\",\"name\":\"old.docx\"},{\"id\":\"10\",\"name\":\"another.docx\"}],\"truncated\":false}");
        when(manifests.findByUserIdAndDeviceIdAndProjectKey(1L,"a","1")).thenReturn(Optional.of(manifest));
        var result=service.fileList(1L,owned.getUid());var resultFiles=(List<Map<String,Object>>)result.get("files");
        assertEquals(2,resultFiles.size());assertEquals("cloud",resultFiles.get(0).get("source"));
        assertEquals(1024L,resultFiles.get(0).get("size"),"Downloads use real blob length despite stale metadata");
        assertEquals("a",resultFiles.get(1).get("deviceId"));assertEquals("1",resultFiles.get(1).get("projectKey"));
    }

    @Test void truncatedDesktopDirectoryMarksEveryDesktopLocationEvenWhenMergedCountShrinks() {
        // dev-board#2270: two truncated rows sharing a projectUid merge into 1 catalog project (<1000),
        // so clients cannot infer truncation by counting items; each desktop location must carry truncated=true.
        String sharedUid = UUID.randomUUID().toString();
        MobileProjectDir a1 = desktop("dev-trunc", "1", "Shared A", sharedUid, null);
        a1.setDirectoryTruncated(true);
        MobileProjectDir a2 = desktop("dev-trunc", "2", "Shared A copy", sharedUid, null);
        a2.setDirectoryTruncated(true);
        MobileProjectDir b1 = desktop("dev-full", "1", "Full B", UUID.randomUUID().toString(), null);
        when(dirs.findByUserIdOrderByUpdatedAtDesc(1L)).thenReturn(List.of(a1, a2, b1));

        var catalog = service.catalog(1L);
        assertEquals(2, catalog.size());
        var sharedLocs = (List<Map<String, Object>>) catalog.get(0).get("locations");
        assertEquals(2, sharedLocs.size());
        for (Map<String, Object> loc : sharedLocs) {
            assertEquals("dev-trunc", loc.get("deviceId"));
            assertEquals(Boolean.TRUE, loc.get("truncated"));
        }
        var fullLocs = (List<Map<String, Object>>) catalog.get(1).get("locations");
        assertEquals(1, fullLocs.size());
        assertFalse(fullLocs.get(0).containsKey("truncated"));
    }
}
