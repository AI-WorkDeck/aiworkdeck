// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.*;
import com.checkba.service.ai.*;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Installing a plugin from a chat asks for the same people as the page does: administrators; on the desktop, its user. */
class PluginDevToolsAccessTest {

    static final long PROJECT = 1L, FOLDER = 10L, LAWYER = 7L, ADMIN = 8L;

    @TempDir Path plugins;

    final PluginService pluginService = mock(PluginService.class);
    final ProjectFileService fileService = mock(ProjectFileService.class);
    final ProjectMemberService members = mock(ProjectMemberService.class);
    final AdminAccessService admins = new AdminAccessService();
    ToolRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        ProjectFile folder = node(FOLDER, null, "demo-plugin", true);
        ProjectFile web = node(11L, FOLDER, "web", true);
        when(files.findById(FOLDER)).thenReturn(Optional.of(folder));
        when(files.findByProjectIdAndParentIdOrderBySortOrderAsc(PROJECT, FOLDER))
                .thenReturn(List.of(node(12L, FOLDER, "manifest.json", false), web));
        when(files.findByProjectIdAndParentIdOrderBySortOrderAsc(PROJECT, 11L))
                .thenReturn(List.of(node(13L, 11L, "index.html", false)));
        StorageService storage = mock(StorageService.class);
        when(storage.load("manifest.json")).thenReturn(new ByteArrayResource(("{\"id\":\"demo-plugin\",\"name\":\"Demo\",\"version\":\"0.1.0\","
                + "\"permissions\":[\"file_read\"],\"frontendEntry\":\"web/index.html\",\"tools\":[],\"backendJars\":[]}").getBytes(StandardCharsets.UTF_8)));
        when(storage.load("index.html")).thenReturn(new ByteArrayResource("<html></html>".getBytes(StandardCharsets.UTF_8)));
        when(storage.save(anyString(), any())).thenAnswer(i -> i.getArgument(0));
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(storage);
        when(fileService.createFolder(any(), any(), anyString(), any())).thenReturn(folder);
        when(fileService.createFile(any(), any(), anyString(), any(), any(), any(), any(), any())).thenAnswer(i -> node(20L, FOLDER, i.getArgument(2), false));
        PluginDevService service = new PluginDevService(files, fileService, factory, pluginService, plugins.toString());

        UserRepository users = mock(UserRepository.class);
        when(users.findById(LAWYER)).thenReturn(Optional.of(user("lawyer")));
        when(users.findById(ADMIN)).thenReturn(Optional.of(user("admin")));
        when(members.hasReadPermission(any(), any())).thenReturn(true);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        PluginDevTools tools = new PluginDevTools(service, users, admins, members);
        registry = new ToolRegistry(List.of(tools), new PluginService(), new ClientCapabilityService());
        registry.setProjectMembers(members);
        registry.init();
    }

    private static User user(String name) {
        User u = new User();
        u.setUsername(name);
        return u;
    }

    private static ProjectFile node(Long id, Long parent, String name, boolean folder) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(PROJECT);
        f.setParentId(parent);
        f.setName(name);
        f.setIsFolder(folder);
        f.setIsDeleted(false);
        f.setFilePath(name);
        return f;
    }

    private String install(Long user) {
        return registry.execute("plugin_dev_install", "{\"folderId\":" + FOLDER + "}", new ToolContext(PROJECT, "c", user, "m")).output();
    }

    private String scaffold(Long user) {
        return registry.execute("plugin_dev_scaffold", "{\"pluginId\":\"other-plugin\",\"displayName\":\"Other\"}", new ToolContext(PROJECT, "c", user, "m")).output();
    }

    private void assertNothingHappened() throws Exception {
        try (Stream<Path> all = Files.list(plugins)) { assertEquals(List.of(), all.toList()); }
        verify(pluginService, never()).rescan();
        verify(pluginService, never()).setEnabled(anyString(), anyBoolean());
        verify(fileService, never()).createFolder(any(), any(), anyString(), any());
    }

    @Test
    void aTeamServerAsksForAnAdministrator() throws Exception {
        for (String out : List.of(install(LAWYER), scaffold(LAWYER), install(99L))) {
            assertTrue(out.startsWith("Error"), out);
            assertTrue(out.contains("管理员"), out);
        }
        assertNothingHappened();
    }

    @Test
    void anAdministratorWithoutWriteAccessToTheProjectIsRefusedAsOnThePage() throws Exception {
        when(members.hasWritePermission(PROJECT, ADMIN)).thenReturn(false);
        for (String out : List.of(install(ADMIN), scaffold(ADMIN))) assertTrue(out.startsWith("Error"), out);
        assertNothingHappened();
    }

    @Test
    void anAdministratorInstalls() { assertInstalls(ADMIN); }

    /** The desktop runs with security.admin.allow-all-users=true: its one user installs the plugins they write. */
    @Test
    void theDesktopUserInstalls() throws Exception {
        assertTrue(Files.readString(Path.of("src/main/resources/application-desktop.yml")).contains("allow-all-users: true"));
        ReflectionTestUtils.setField(admins, "allowAllUsers", true);
        assertInstalls(LAWYER);
    }

    private void assertInstalls(Long user) {
        String scaffolded = scaffold(user);
        assertFalse(scaffolded.startsWith("Error"), scaffolded);
        String out = install(user);
        assertFalse(out.startsWith("Error"), out);
        assertTrue(Files.isRegularFile(plugins.resolve("demo-plugin/web/index.html")));
        verify(pluginService).setEnabled("demo-plugin", true);
    }
}
