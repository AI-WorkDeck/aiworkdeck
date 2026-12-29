// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;
import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.*;
import com.checkba.service.account.AccountService;
import com.checkba.service.task.ProjectTaskService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MobileWorkspaceSyncHttpTest {
    @TempDir Path home;
    HttpServer server;
    MobileRelayClientService client;
    AccountService account=mock(AccountService.class);
    {
        when(account.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", account.currentKeyOrNull(), account.accountFingerprintOrNull(), account.connectionVersion()));
        when(account.isCurrentConnection(any())).thenAnswer(i -> {
            AccountService.ConnectionSnapshot snapshot = i.getArgument(0);
            return java.util.Objects.equals(snapshot.key(), account.currentKeyOrNull())
                    && java.util.Objects.equals(snapshot.fingerprint(), account.accountFingerprintOrNull());
        });
    }
    ProjectRepository projects=mock(ProjectRepository.class);
    ProjectTaskService tasks=mock(ProjectTaskService.class);
    ProjectProfileService profiles=mock(ProjectProfileService.class);
    ObjectMapper json=new ObjectMapper();
    List<JsonNode> calendar=new CopyOnWriteArrayList<>(), summaries=new CopyOnWriteArrayList<>();
    volatile boolean enabled=true, subscribed=true, switchAccount=false;
    volatile boolean switchDuringDirectory=false, failFirstSummary=false, truncateDirectory=false, staleSummary=false;
    /** What the cloud holds, applied when a request is finished there, not when it arrives. */
    final Set<String> cloudProjects=java.util.concurrent.ConcurrentHashMap.newKeySet(), cloudSummaries=java.util.concurrent.ConcurrentHashMap.newKeySet();
    volatile java.util.concurrent.CountDownLatch holdDirectory, directoryArrived;
    final java.util.concurrent.CountDownLatch removed=new java.util.concurrent.CountDownLatch(1);
    @TempDir Path data;
    MobileDirectoryPurgeMarkers markers;
    List<String> directoryTokens=new CopyOnWriteArrayList<>(), requestPaths=new CopyOnWriteArrayList<>();
    @BeforeEach void setup() throws Exception {
        when(account.currentKeyOrNull()).thenReturn("awdk_fixture");
        when(account.accountFingerprintOrNull()).thenReturn("fixture-owner");
        var identity=mock(LocalIdentityService.class);when(identity.localUserId()).thenReturn(7L);
        var project=new Project();project.setId(42L);project.setName("Synthetic project");project.setUserId(7L);
        when(projects.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(project));
        when(projects.existsById(42L)).thenReturn(true);when(projects.existsById(43L)).thenReturn(true);
        when(tasks.listByProjectFor(any(),eq(42L),any(),any(),any())).thenReturn(List.of(Map.of("id",3L,"title","Review draft","dueDate",LocalDate.of(2026,11,2),
                "dueTime",LocalTime.of(9,30),"status","OPEN","remindBefore",60,"files",List.of(Map.of("fileId",4L,"fileName","Draft.docx")))));
        when(profiles.getProfileFor(any(),eq(42L))).thenReturn(List.of(Map.of("key","client","value","Synthetic client")));
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/api/mobile",ex->{
            String path=ex.getRequestURI().getPath();
            requestPaths.add(ex.getRequestMethod()+" "+path);
            String body=new String(ex.getRequestBody().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
            Object data=Map.of();
            if(path.equals("/api/mobile/projects") && !"PUT".equals(ex.getRequestMethod())) {
                if("GET".equals(ex.getRequestMethod())) {
                    byte[] rows=json.writeValueAsBytes(cloudProjects.stream().map(k -> Map.of("deviceId",k.split(" ")[0],"key",k.split(" ")[1],"name","Synthetic")).toList());
                    ex.sendResponseHeaders(200,rows.length);ex.getResponseBody().write(rows);ex.close();return;
                }
                cloudProjects.remove("fixture-device "+ex.getRequestURI().getQuery().replaceAll(".*projectKey=",""));removed.countDown();
            } else if(path.equals("/api/mobile/projects")) {
                var hold=holdDirectory;holdDirectory=null; // only the first list is held up
                if(hold!=null) {
                    directoryArrived.countDown();
                    try {hold.await(20,java.util.concurrent.TimeUnit.SECONDS);} catch(InterruptedException e) {Thread.currentThread().interrupt();}
                }
                cloudProjects.removeIf(k -> k.startsWith("fixture-device "));
                for(var p:json.readTree(body).path("projects")) cloudProjects.add("fixture-device "+p.path("key").asText());
                directoryTokens.add(ex.getRequestHeaders().getFirst("X-Session-Id"));
                if(switchDuringDirectory) when(account.accountFingerprintOrNull()).thenReturn("different-owner");
            } else if(path.endsWith("/settings") || path.endsWith("/status")) {
                data=Map.of("enabled",enabled,"subscriptionActive",subscribed,"backupEnabled",true);
                if(switchAccount) when(account.accountFingerprintOrNull()).thenReturn("different-owner");
            } else if(path.equals("/api/mobile/calendar/snapshots")) calendar.add(json.readTree(body));
            else if(path.equals("/api/mobile/assistant/snapshots") && "PUT".equals(ex.getRequestMethod())) summaries.add(json.readTree(body));
            else if(path.equals("/api/mobile/assistant/snapshots")) cloudSummaries.remove("fixture-device "+ex.getRequestURI().getQuery().replaceAll(".*projectKey=",""));
            else if(path.equals("/api/mobile/assistant/summaries") && !cloudSummaries.isEmpty())
                data=cloudSummaries.stream().map(k -> Map.of("deviceId",k.split(" ")[0],"projectKey",k.split(" ")[1])).toList();
            else if(path.equals("/api/mobile/assistant/summaries")) data=staleSummary
                    && "includeRemoved=true".equals(ex.getRequestURI().getQuery())
                    ? List.of(Map.of("deviceId","fixture-device","projectKey","99","summary","Deleted project")) : List.of();
            Map<String,Object> envelope=new LinkedHashMap<>(Map.of("code",0,"data",data));
            if(path.equals("/api/mobile/projects") && truncateDirectory) envelope.putAll(Map.of("truncated",true,"count",1,"totalCount",2));
            if(path.equals("/api/mobile/assistant/snapshots") && failFirstSummary && json.readTree(body).path("projectKey").asText().equals("42")) envelope.put("code",1);
            byte[] response=json.writeValueAsBytes(envelope);
            ex.getResponseHeaders().set("Content-Type","application/json");ex.sendResponseHeaders(200,response.length);
            ex.getResponseBody().write(response);ex.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {var t=new Thread(r);t.setDaemon(true);return t;}));
        server.start();
        Files.writeString(home.resolve("mobile-relay.json"), json.writeValueAsString(Map.of(
                "deviceId", "fixture-device", "token", "awdt_fixture", "accountFingerprint", "fixture-owner",
                "serverUrl", "http://127.0.0.1:" + server.getAddress().getPort())));
        client=new MobileRelayClientService(true,true,"http://127.0.0.1:"+server.getAddress().getPort(),"",home.toString(),
                account,identity,projects,mock(ProjectFileService.class),mock(StorageServiceFactory.class),mock(ProjectAiMessageService.class),mock(DesktopRefHandler.class));
        ReflectionTestUtils.setField(client,"mobileTasks",tasks);ReflectionTestUtils.setField(client,"mobileProfiles",profiles);
        var storage=mock(com.checkba.storage.ProjectStorageResolver.class);when(storage.globalRoot()).thenReturn(data);
        markers=new MobileDirectoryPurgeMarkers(storage);ReflectionTestUtils.setField(client,"directoryPurgeMarkers",markers);
    }
    @AfterEach void cleanup() {if(client!=null) client.shutdown();if(server!=null) server.stop(0);}
    @Test void realHttpPublishesCompleteTypedCalendarAndOnlyProjectFactsForSummary() {
        client.syncMobileCalendar();client.syncMobileAssistant();
        assertEquals(1,calendar.size());var event=calendar.get(0).path("events").get(0);
        assertEquals("42",event.path("projectKey").asText());assertEquals("3",event.path("taskId").asText());
        assertEquals("2026-11-02",event.path("dueDate").asText());assertEquals("09:30",event.path("dueTime").asText());
        assertEquals("4",event.path("files").get(0).path("fileId").asText());
        assertNotNull(ZoneId.of(calendar.get(0).path("timeZone").asText()));
        assertEquals(1,summaries.size());assertTrue(summaries.get(0).path("context").asText().contains("Synthetic client"));
        assertFalse(summaries.get(0).has("sources"));assertFalse(summaries.get(0).toString().contains("awdk_fixture"));
    }
    /** dev-board#2801: the cloud writes its summary from these facts, so names of files kept from the AI go first. */
    @Test void factsForTheSummaryDoNotNameFilesKeptFromTheAi() {
        var access=mock(ProjectFileAccessService.class);
        when(access.hideBlockedNames(eq(42L),contains("Synthetic client"))).thenReturn("masked facts");
        ReflectionTestUtils.setField(client,"mobileFileAccess",access);
        client.syncMobileAssistant();
        assertEquals("masked facts",summaries.get(0).path("context").asText());
    }
    @Test void absentConsentOrExpiredSubscriptionDoesNotEvenReadLocalProjectContent() {
        enabled=false;client.syncMobileCalendar();client.syncMobileAssistant();verifyNoInteractions(tasks,profiles);
        enabled=true;subscribed=false;client.syncMobileCalendar();client.syncMobileAssistant();verifyNoInteractions(tasks,profiles);
        assertTrue(calendar.isEmpty());assertTrue(summaries.isEmpty());
    }
    @Test void accountChangeBetweenStatusAndUploadCannotPublishOldContent() {
        switchAccount=true;client.syncMobileCalendar();assertTrue(calendar.isEmpty());verifyNoInteractions(tasks);
    }
    @Test void incompleteLocalReadNeverReplacesRemoteSnapshotWithAnEmptyList() {
        when(tasks.listByProjectFor(any(),eq(42L),any(),any(),any())).thenThrow(new IllegalStateException("read failed"));
        client.syncMobileCalendar();assertTrue(calendar.isEmpty());
    }
    @Test void accountSwitchDuringDirectoryCannotReadOrPublishOldAccountContent() {
        switchDuringDirectory=true;
        client.syncMobileCalendar();
        assertEquals(List.of("awdt_fixture"),directoryTokens);
        assertTrue(calendar.isEmpty());verifyNoInteractions(tasks,profiles);
    }
    @Test void oneRejectedSummaryDoesNotStarveLaterProjects() {
        addSecondProject();failFirstSummary=true;
        client.syncMobileAssistant();
        assertEquals(List.of("42","43"),summaries.stream().map(s -> s.path("projectKey").asText()).toList());
    }
    @Test void truncatedDirectoryPublishesOnlyAcceptedProjectsWithoutFailingTheWholeSnapshot() {
        addSecondProject();truncateDirectory=true;
        client.syncMobileCalendar();client.syncMobileAssistant();
        assertEquals(1,calendar.size());assertEquals(1,calendar.get(0).path("events").size());
        assertEquals(List.of("42"),summaries.stream().map(s -> s.path("projectKey").asText()).toList());
        verify(tasks,never()).listByProjectFor(any(),eq(43L),any(),any(),any());
    }
    @Test void emptyLocalInstanceCannotEraseAnotherInstancesCalendarOrSummaries() {
        when(projects.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of());
        client.syncMobileCalendar();client.syncMobileAssistant();
        assertTrue(calendar.isEmpty());assertTrue(summaries.isEmpty());assertTrue(directoryTokens.isEmpty());
        verifyNoInteractions(tasks,profiles);
    }
    @Test void summariesAreReadBeforeDirectoryReplacementSoDeletedProjectsAreCleaned() {
        staleSummary=true;
        client.syncMobileAssistant();
        int oldSummaries=requestPaths.indexOf("GET /api/mobile/assistant/summaries");
        int newDirectory=requestPaths.indexOf("PUT /api/mobile/projects");
        assertTrue(oldSummaries>=0 && newDirectory>oldSummaries,requestPaths.toString());
        assertTrue(requestPaths.contains("DELETE /api/mobile/assistant/snapshots"),requestPaths.toString());
    }
    @Test void calendarSnapshotCapsAtFiveThousandAndMarksTruncation() {
        List<Map<String,Object>> history=new ArrayList<>(java.util.Collections.nCopies(5000,
                Map.of("id",3L,"projectId",42L,"title","Overdue without reminder","dueDate",LocalDate.of(2020,1,1),"status","OPEN")));
        history.add(Map.of("id",9L,"projectId",42L,"title","Upcoming deadline","dueDate",LocalDate.of(2026,11,2),"status","OPEN","remindBefore",60));
        when(tasks.listByProjectFor(any(),eq(42L),any(),any(),any())).thenReturn(history);
        client.syncMobileCalendar();
        assertEquals(1,calendar.size());
        assertEquals(5000,calendar.get(0).path("events").size());
        assertTrue(calendar.get(0).path("truncated").asBoolean());
        assertEquals("9",calendar.get(0).path("events").get(0).path("taskId").asText(),"活动提醒必须优先于已完成历史");
        assertEquals("OPEN",calendar.get(0).path("events").get(0).path("status").asText());
    }
    private void addSecondProject() {
        var first=projects.findByUserIdOrderByCreatedAtDesc(7L).get(0);
        var second=new Project();second.setId(43L);second.setName("Second synthetic project");second.setUserId(7L);
        when(projects.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(first,second));
        when(tasks.listByProjectFor(any(),eq(43L),any(),any(),any())).thenReturn(List.of(Map.of("id",5L,"title","Second task","dueDate",LocalDate.of(2026,11,3),"status","OPEN")));
        when(profiles.getProfileFor(any(),eq(43L))).thenReturn(List.of());
    }
    private void deleteLocally(long id) throws Exception {
        when(projects.existsById(id)).thenReturn(false);
        var left=projects.findByUserIdOrderByCreatedAtDesc(7L).stream().filter(p -> p.getId()!=id).toList();
        when(projects.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(left);
        markers.mark(id);
    }
    /**
     * dev-board#3020: a list that still names the project is on its way when the project is deleted and another thread
     * sends the removal. The removal has to come after the list, or the list puts the project back.
     */
    private void deletedWhileTheDirectoryIsOnItsWay(Runnable push,Runnable other) throws Exception {
        directoryArrived=new java.util.concurrent.CountDownLatch(1);
        var hold=holdDirectory=new java.util.concurrent.CountDownLatch(1);
        var pushing=java.util.concurrent.CompletableFuture.runAsync(push);
        assertTrue(directoryArrived.await(10,java.util.concurrent.TimeUnit.SECONDS));
        deleteLocally(42L);
        var removing=java.util.concurrent.CompletableFuture.runAsync(other);
        // Were it not to wait its turn, all of it would be done by now and the old list would arrive last.
        try {removing.get(1500,java.util.concurrent.TimeUnit.MILLISECONDS);} catch(java.util.concurrent.TimeoutException waiting) {}
        hold.countDown();
        pushing.get(20,java.util.concurrent.TimeUnit.SECONDS);removing.get(20,java.util.concurrent.TimeUnit.SECONDS);
        assertFalse(cloudProjects.contains("fixture-device 42"),requestPaths.toString());
        assertTrue(cloudProjects.contains("fixture-device 43"),requestPaths.toString());
        assertTrue(markers.pending().isEmpty());
    }
    @Test void aProjectDeletedDuringTheDirectoryPushDoesNotComeBack() throws Exception {
        addSecondProject();deletedWhileTheDirectoryIsOnItsWay(client::pushDirectory,client::pushDirectory);
    }
    @Test void aProjectDeletedDuringTheAssistantSyncDoesNotComeBack() throws Exception {
        addSecondProject();deletedWhileTheDirectoryIsOnItsWay(client::syncMobileAssistant,client::pushDirectory);
        assertEquals(List.of("43"),summaries.stream().map(s -> s.path("projectKey").asText()).toList(),"no summary of the deleted project");
    }
    @Test void aProjectDeletedDuringTheCalendarSyncDoesNotComeBack() throws Exception {
        addSecondProject();deletedWhileTheDirectoryIsOnItsWay(client::syncMobileCalendar,client::pushDirectory);
    }
    @Test void aProjectDeletedDuringTheDirectoryPushDoesNotComeBackThroughTheAssistantSync() throws Exception {
        addSecondProject();deletedWhileTheDirectoryIsOnItsWay(client::pushDirectory,client::syncMobileAssistant);
        assertEquals(List.of("43"),summaries.stream().map(s -> s.path("projectKey").asText()).toList());
    }
    /** The list has been read when the project is deleted and removed by another thread: reading belongs in the same turn as sending. */
    @Test void aListReadBeforeTheDeletionIsNotSentAfterTheRemoval() throws Exception {
        addSecondProject();
        var both=projects.findByUserIdOrderByCreatedAtDesc(7L);
        var gone=new java.util.concurrent.atomic.AtomicBoolean();
        var other=new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Void>>();
        when(projects.existsById(42L)).thenAnswer(call -> !gone.get());
        when(projects.findByUserIdOrderByCreatedAtDesc(7L)).thenAnswer(call -> {
            if(!gone.compareAndSet(false,true)) return both.subList(1,2);
            markers.mark(42L);other.set(java.util.concurrent.CompletableFuture.runAsync(client::pushDirectory));
            removed.await(700,java.util.concurrent.TimeUnit.MILLISECONDS);
            return both;
        });
        client.syncMobileCalendar();other.get().get(20,java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(Set.of("fixture-device 43"),cloudProjects,requestPaths.toString());
    }
    /** The last project went, so nothing is ever pushed again; its summary goes, a computer's that shares this identity stays. */
    @Test void theSummaryOfTheLastDeletedProjectGoesAndSharedIdentitiesKeepTheirs() throws Exception {
        cloudProjects.addAll(List.of("fixture-device 42","fixture-device 77","other-device 9","other-device 5"));
        cloudSummaries.addAll(List.of("fixture-device 5","fixture-device 77","other-device 8"));
        deleteLocally(42L);
        client.syncMobileAssistant();
        assertEquals(Set.of("fixture-device 77","other-device 9","other-device 5"),cloudProjects);
        assertEquals(Set.of("fixture-device 77","other-device 8"),cloudSummaries);
        assertFalse(requestPaths.contains("PUT /api/mobile/projects"),requestPaths.toString());
        assertTrue(summaries.isEmpty());
    }
}
