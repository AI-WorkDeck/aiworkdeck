// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.entity.ProjectFile;
import com.checkba.service.*;
import com.checkba.storage.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SensitiveControllerTest {
    @TempDir Path dir;
    private final ProjectFileService files = mock(ProjectFileService.class);
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private final StorageServiceFactory storage = mock(StorageServiceFactory.class);
    private final StorageService local = mock(StorageService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final ProjectFileAccessService fileAccess = mock(ProjectFileAccessService.class);
    private MockMvc mvc() { return MockMvcBuilders.standaloneSetup(new SensitiveController(new SensitiveService(), storage, files, members, fileAccess)).build(); }
    private void file() throws Exception {
        Path path = dir.resolve("input.txt"); Files.writeString(path, "甲方：北京星河科技有限公司。电话13800001111");
        var source = new ProjectFile(); source.setId(1L); source.setProjectId(2L); source.setFilePath("projects/2/input.txt");
        when(files.getFile(1L)).thenReturn(source);
        when(storage.getStorageService()).thenReturn(local);
        when(local.load(anyString())).thenAnswer(call -> new FileSystemResource(dir.resolve(Path.of((String) call.getArgument(0)).getFileName())));
        when(local.exists(anyString())).thenAnswer(call -> Files.exists(dir.resolve(Path.of((String) call.getArgument(0)).getFileName())));
        // dev-board#2801: restored output is created already marked as not for the AI
        when(files.createAiBlockedFile(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            ProjectFile made = files.createFile(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3),
                    call.getArgument(4), call.getArgument(5), call.getArgument(6), call.getArgument(7));
            made.setAiBlocked(true);
            return made;
        });
    }

    @Test void previousCustomWordsPayloadRemainsSupported() throws Exception {
        var request = json.readValue("{\"fileId\":1,\"customWords\":[\"张三\"]}", SensitiveController.Request.class);
        assertEquals(List.of("张三"), request.options().customTerms());
        assertEquals("MASK", request.options().mode());
    }

    @Test void allOperationsRequireAuthenticationBeforeStorageAccess() throws Exception {
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
            for (String action : List.of("preview", "desensitize", "restore", "recovery")) {
                mvc().perform(post("/api/sensitive/" + action).contentType("application/json").content("{\"fileId\":1}"))
                        .andExpect(status().isUnauthorized());
            }
            verifyNoInteractions(files, storage);
        }
    }

    @Test void viewerCanPreviewButCannotCreateRedactedOrRestoredFiles() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            String body = "{\"fileId\":1,\"strategies\":[\"PHONE\",\"COMPANY\"],\"mode\":\"TOKEN\"}";
            mvc().perform(post("/api/sensitive/preview").header("X-Session-Id", "s").contentType("application/json").content(body))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.counts.COMPANY").value(1)).andExpect(jsonPath("$.counts.PHONE").value(1));
            for (String action : List.of("desensitize", "restore")) {
                mvc().perform(post("/api/sensitive/" + action).header("X-Session-Id", "s").contentType("application/json").content(body))
                        .andExpect(status().isForbidden());
            }
            try (var list = Files.list(dir)) { assertEquals(1, list.count()); }
        }
    }

    @Test void responseContainsOnlyEncryptedKitAndRegisteredRedactedFile() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        when(files.createFile(eq(2L), nullable(Long.class), anyString(), anyString(), anyLong(), anyString(), anyString(), eq(9L)))
                .thenAnswer(call -> { var f = new ProjectFile(); f.setId("txt".equals(call.getArgument(3)) ? 3L : 4L); f.setProjectId(2L); f.setName(call.getArgument(2)); f.setFilePath(call.getArgument(5)); return f; });
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            String body = json.writeValueAsString(Map.of("fileId", 1, "strategies", List.of("COMPANY", "PHONE"), "mode", "TOKEN", "password", "test-password-2026"));
            String output = mvc().perform(post("/api/sensitive/desensitize").header("X-Session-Id", "s").contentType("application/json").content(body))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.file.id").value(3)).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(output.contains("13800001111")); assertFalse(output.contains("星河")); assertFalse(output.contains("test-password"));
            assertTrue(json.readTree(output).get("recoveryKit").asText().startsWith("AWD-RECOVERY-1:"));
        }
    }

    @Test void projectRecoveryPersistsAndReloadsWithShortPassword() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        List<ProjectFile> registered = new ArrayList<>();
        when(files.createFile(eq(2L), nullable(Long.class), anyString(), anyString(), anyLong(), anyString(), anyString(), eq(9L)))
                .thenAnswer(call -> {
                    var f = new ProjectFile(); f.setId(10L + registered.size()); f.setProjectId(2L);
                    f.setName(call.getArgument(2)); f.setFileType(call.getArgument(3)); f.setFilePath(call.getArgument(5));
                    registered.add(f); when(files.getFile(f.getId())).thenReturn(f);
                    when(files.findFile(f.getId())).thenReturn(Optional.of(f));
                    when(local.load(f.getFilePath())).thenReturn(new FileSystemResource(dir.resolve(f.getName())));
                    return f;
                });
        when(files.getFilesByParent(2L, null)).thenAnswer(call -> registered);
        doAnswer(call -> { ((ProjectFile) call.getArgument(0)).setSensitiveRecoveryFileId(((ProjectFile) call.getArgument(1)).getId()); return null; })
                .when(files).linkSensitiveRecovery(any(), any());
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            String body = json.writeValueAsString(Map.of("fileId", 1, "strategies", List.of("PHONE"), "mode", "TOKEN", "password", "1"));
            String output = mvc().perform(post("/api/sensitive/desensitize").header("X-Session-Id", "s").contentType("application/json").content(body))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            // dev-board#1897: the project mapping is registered first, then the per-file kit and the copy.
            assertEquals(3, registered.size());
            var mapping = registered.get(0); var kit = registered.get(1); var redacted = registered.get(2);
            assertTrue(Files.readString(dir.resolve(mapping.getName())).startsWith("AWD-MAPPING-1:"));
            assertFalse(Files.readString(dir.resolve(mapping.getName())).contains("13800001111"));
            assertEquals(redacted.getFilePath() + ".awd-recovery", kit.getFilePath());
            String encrypted = Files.readString(dir.resolve(kit.getName()));
            assertEquals(json.readTree(output).get("recoveryKit").asText(), encrypted);
            assertFalse(encrypted.contains("13800001111"));
            verify(files).linkSensitiveRecovery(redacted, kit);
            assertFalse(json.writeValueAsString(redacted).contains("sensitiveRecoveryFileId"));
            for (Long id : List.of(redacted.getId(), kit.getId())) {
                mvc().perform(post("/api/sensitive/recovery").header("X-Session-Id", "s").contentType("application/json")
                        .content(json.writeValueAsString(Map.of("fileId", id))))
                        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                        .andExpect(jsonPath("$.recoveryKit").value(encrypted));
            }
            // Simulate reopening under independently changed names/locations; no path match remains.
            Path renamed = dir.resolve("renamed.txt"); Files.move(dir.resolve(redacted.getName()), renamed);
            redacted.setName("renamed.txt"); redacted.setFilePath("projects/2/moved/renamed.txt");
            redacted.setParentId(44L);
            kit.setName("retained.awd-recovery");
            when(local.load(redacted.getFilePath())).thenReturn(new FileSystemResource(renamed));
            String restored = mvc().perform(post("/api/sensitive/restore").header("X-Session-Id", "s").contentType("application/json")
                    .content(json.writeValueAsString(Map.of("fileId", redacted.getId(), "password", "1"))))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(Files.readString(dir.resolve("input.txt")), Files.readString(dir.resolve(json.readTree(restored).get("file").get("name").asText())));
        }
    }

    /** Switched off (dev-board#2801), a restored file is still created with its mark, as with the switch on. */
    @Test void restoreWithTheSwitchOffStillMarksTheRestoredFile() throws Exception {
        boolean before = AiBlockedFeature.set(false);
        try {
            projectRecoveryPersistsAndReloadsWithShortPassword();
        } finally {
            AiBlockedFeature.set(before);
        }
        verify(files).createAiBlockedFile(eq(2L), any(), anyString(), anyString(), anyLong(), anyString(), anyString(), eq(9L));
    }

    @Test void absentProjectRecoveryDoesNotPickUnrelatedMaterial() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true);
        var kit = new ProjectFile(); kit.setId(3L); kit.setProjectId(2L); kit.setFilePath("projects/2/other.txt.awd-recovery");
        when(files.getFilesByParent(2L, null)).thenReturn(List.of(kit));
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            mvc().perform(post("/api/sensitive/recovery").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.recoveryKit").value(""));
            verify(local, never()).load(kit.getFilePath());
        }
    }

    @Test void failedDocumentRegistrationPurgesOnlyTheNewRecoveryMaterial() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        var kit = new ProjectFile(); kit.setId(3L);
        when(files.createFile(eq(2L), isNull(), anyString(), eq("awd-recovery"), anyLong(), anyString(), anyString(), eq(9L))).thenReturn(kit);
        when(files.createFile(eq(2L), isNull(), anyString(), eq("txt"), anyLong(), anyString(), anyString(), eq(9L))).thenThrow(new RuntimeException("registration failed"));
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            mvc().perform(post("/api/sensitive/desensitize").header("X-Session-Id", "s").contentType("application/json")
                    .content(json.writeValueAsString(Map.of("fileId", 1, "strategies", List.of("PHONE"), "mode", "TOKEN", "password", "1"))))
                    .andExpect(status().isInternalServerError());
            verify(files).permDelete(3L, 9L);
            verify(files, never()).delete(anyLong(), anyLong());
            // The project mapping is saved before outputs are registered and deliberately survives a failed
            // registration: a code once handed out must never be handed out again (dev-board#1897).
            try (var paths = Files.list(dir)) { assertEquals(Set.of("input.txt", "脱敏映射表（勿删）.awd-recovery"), paths.map(path -> path.getFileName().toString()).collect(java.util.stream.Collectors.toSet())); }
        }
    }

    /**
     * dev-board#1897 end to end through the controller: an earlier per-file kit is folded into a new
     * project mapping, the list is password-gated, a planted look-alike file is ignored, the next round
     * reuses the old code, a counterparty copy without its own kit restores from the mapping, the
     * password can be changed with the old one, and a reset starts a new mapping.
     */
    @Test void projectMappingImportsOldKitsReusesCodesAndRestoresCounterpartyCopies() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        when(fileAccess.canRead(any(), eq(9L))).thenReturn(true);
        String oldToken = "[[电话1_0123456789ab]]";
        Files.writeString(dir.resolve("old.awd-recovery"), com.checkba.service.sensitive.SensitiveRecoveryKit.encrypt(Map.of(oldToken, "13800001111"), "pw"));
        var oldKit = new ProjectFile(); oldKit.setId(50L); oldKit.setProjectId(2L); oldKit.setName("old.awd-recovery"); oldKit.setFileType("awd-recovery"); oldKit.setFilePath("projects/2/old.awd-recovery");
        // CEO review #1880 item 7: content alone never makes a mapping; only the server-set flag does.
        Files.writeString(dir.resolve("planted.awd-recovery"), "AWD-MAPPING-1:AAAA");
        var planted = new ProjectFile(); planted.setId(51L); planted.setProjectId(2L); planted.setName("planted.awd-recovery"); planted.setFileType("awd-recovery"); planted.setFilePath("projects/2/planted.awd-recovery");
        List<ProjectFile> tree = new ArrayList<>(List.of(files.getFile(1L), oldKit, planted));
        doAnswer(call -> { ((ProjectFile) call.getArgument(0)).setSensitiveMapping((Boolean) call.getArgument(1) ? true : null); return null; })
                .when(files).markSensitiveMapping(any(), anyBoolean());
        files.getFile(1L).setName("input.txt");
        when(files.getFileTree(2L)).thenAnswer(call -> List.copyOf(tree));
        when(files.createFile(eq(2L), nullable(Long.class), anyString(), anyString(), anyLong(), anyString(), anyString(), eq(9L)))
                .thenAnswer(call -> {
                    var f = new ProjectFile(); f.setId(100L + tree.size()); f.setProjectId(2L);
                    f.setName(call.getArgument(2)); f.setFileType(call.getArgument(3)); f.setFilePath(call.getArgument(5));
                    tree.add(f); when(files.getFile(f.getId())).thenReturn(f); when(files.findFile(f.getId())).thenReturn(Optional.of(f));
                    return f;
                });
        when(files.overwriteTextContent(eq(2L), anyLong(), anyString(), eq(9L))).thenAnswer(call -> {
            var f = tree.stream().filter(x -> x.getId().equals(call.getArgument(1))).findFirst().orElseThrow();
            Files.writeString(dir.resolve(f.getName()), (String) call.getArgument(2));
            return f;
        });
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            auth.when(() -> AuthController.getUserIdFromSession("viewer")).thenReturn(8L);
            when(members.hasReadPermission(2L, 8L)).thenReturn(true);
            mvc().perform(post("/api/sensitive/mapping").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.exists").value(false));
            mvc().perform(post("/api/sensitive/mapping/save").header("X-Session-Id", "viewer").contentType("application/json").content("{\"fileId\":1,\"password\":\"pw\"}"))
                    .andExpect(status().isForbidden());
            mvc().perform(post("/api/sensitive/mapping/save").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1,\"password\":\"pw\"}"))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.importedKits").value(1)).andExpect(jsonPath("$.entries[0].token").value(oldToken));
            ProjectFile mappingFile = tree.get(tree.size() - 1);
            assertEquals("脱敏映射表（勿删）.awd-recovery", mappingFile.getName());
            String sealed = Files.readString(dir.resolve(mappingFile.getName()));
            assertTrue(sealed.startsWith("AWD-MAPPING-1:")); assertFalse(sealed.contains("13800001111"));
            mvc().perform(post("/api/sensitive/mapping").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.exists").value(true)).andExpect(jsonPath("$.entries").doesNotExist());
            mvc().perform(post("/api/sensitive/mapping").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1,\"password\":\"bad\"}"))
                    .andExpect(status().isBadRequest());
            assertEquals(Boolean.TRUE, mappingFile.getSensitiveMapping());
            mvc().perform(post("/api/sensitive/mapping/save").header("X-Session-Id", "s").contentType("application/json")
                    .content("{\"fileId\":1,\"password\":\"pw\",\"merge\":[{\"keep\":\"" + oldToken.replace("\"", "") + "\",\"absorb\":[\"[[x1_0123456789ac]]\"]}]}"))
                    .andExpect(status().isBadRequest()); // unknown token
            String add = json.writeValueAsString(Map.of("fileId", 1, "password", "pw", "add", List.of("星河")));
            mvc().perform(post("/api/sensitive/mapping/save").header("X-Session-Id", "s").contentType("application/json").content(add))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(2));

            // MASK / preview (and the AI tool, which has no password): terms are applied only with the mapping
            // password; without it the response says so (CEO re-review #1880).
            Files.writeString(dir.resolve("input.txt"), "星河的电话13800001111");
            mvc().perform(post("/api/sensitive/preview").header("X-Session-Id", "s").contentType("application/json")
                            .content("{\"fileId\":1,\"strategies\":[\"PHONE\"],\"mode\":\"MASK\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.mappingTermsNotApplied").value(true))
                    .andExpect(jsonPath("$.text").value(org.hamcrest.Matchers.containsString("星河")));
            mvc().perform(post("/api/sensitive/preview").header("X-Session-Id", "s").contentType("application/json")
                            .content("{\"fileId\":1,\"strategies\":[\"PHONE\"],\"mode\":\"MASK\",\"password\":\"pw\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.mappingTermsNotApplied").doesNotExist())
                    .andExpect(jsonPath("$.text").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("星河"))));

            // Next round: the old phone code is reused, the manual term is applied without being typed again.
            Files.writeString(dir.resolve("input.txt"), "星河的电话13800001111");
            String body = json.writeValueAsString(Map.of("fileId", 1, "strategies", List.of("PHONE"), "mode", "TOKEN", "password", "pw"));
            mvc().perform(post("/api/sensitive/desensitize").header("X-Session-Id", "s").contentType("application/json").content(body)).andExpect(status().isOk());
            ProjectFile redacted = tree.get(tree.size() - 1);
            String masked = Files.readString(dir.resolve(redacted.getName()));
            assertTrue(masked.contains(oldToken), masked);
            assertFalse(masked.contains("星河") || masked.contains("13800001111"), masked);
            assertEquals(1, tree.stream().filter(f -> f.getName().startsWith("脱敏映射表")).count(), "no second mapping");

            // The counterparty's copy: a new file with no kit of its own.
            Files.writeString(dir.resolve("returned.txt"), "对方：" + masked);
            var returned = new ProjectFile(); returned.setId(77L); returned.setProjectId(2L); returned.setName("returned.txt"); returned.setFilePath("projects/2/returned.txt");
            when(files.getFile(77L)).thenReturn(returned); tree.add(returned);
            mvc().perform(post("/api/sensitive/recovery").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":77}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.recoveryKit").value("")).andExpect(jsonPath("$.projectMapping").value(true));
            mvc().perform(post("/api/sensitive/restore").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":77,\"password\":\"pw\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.unresolved.length()").value(0));
            assertEquals("对方：星河的电话13800001111", Files.readString(dir.resolve(tree.get(tree.size() - 1).getName())));

            // Password change needs the current password; afterwards only the new one opens the list.
            mvc().perform(post("/api/sensitive/mapping/save").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1,\"password\":\"bad\",\"newPassword\":\"pw2\"}"))
                    .andExpect(status().isBadRequest());
            mvc().perform(post("/api/sensitive/mapping/save").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1,\"password\":\"pw\",\"newPassword\":\"pw2\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.passwordChanged").value(true));
            mvc().perform(post("/api/sensitive/mapping").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1,\"password\":\"pw\"}"))
                    .andExpect(status().isBadRequest());
            mvc().perform(post("/api/sensitive/mapping").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1,\"password\":\"pw2\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.entries.length()").value(2));
            // Lost password: a writer can stop using the mapping without it; the next round starts a new one.
            mvc().perform(post("/api/sensitive/mapping/save").header("X-Session-Id", "viewer").contentType("application/json").content("{\"fileId\":1,\"reset\":true}"))
                    .andExpect(status().isForbidden());
            mvc().perform(post("/api/sensitive/mapping/save").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1,\"reset\":true}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.exists").value(false));
            assertNull(mappingFile.getSensitiveMapping());
            mvc().perform(post("/api/sensitive/mapping").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(jsonPath("$.exists").value(false));
        }
    }

    @Test void matchedRecoveryRequiresItsOwnReadPermission() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true);
        var kit = new ProjectFile(); kit.setId(3L); kit.setProjectId(2L); kit.setFilePath("projects/2/input.txt.awd-recovery");
        when(files.getFilesByParent(2L, null)).thenReturn(List.of(kit));
        doThrow(new ProjectFileAccessService.FileAccessDeniedException()).when(fileAccess).requireRead(kit, 9L);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            mvc().perform(post("/api/sensitive/recovery").header("X-Session-Id", "s").contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(status().isForbidden());
            verify(local, never()).load(kit.getFilePath());
        }
    }

    @Test void globalClientCannotPreviewPrivateTextEvenWithProjectReadPermission() throws Exception {
        var source = new ProjectFile(); source.setId(1L); source.setProjectId(2L); source.setUserId(4L);
        when(files.getFile(1L)).thenReturn(source);
        when(members.hasReadPermission(2L, 9L)).thenReturn(true);
        var users = mock(com.checkba.repository.UserRepository.class);
        var customer = new com.checkba.model.entity.User(); customer.setRole("CLIENT");
        when(users.findById(9L)).thenReturn(Optional.of(customer));
        var gate = new ProjectFileAccessService(members, users, mock(com.checkba.repository.ProjectFileRepository.class));
        MockMvc guarded = MockMvcBuilders.standaloneSetup(new SensitiveController(new SensitiveService(), storage, files, members, gate)).build();
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            guarded.perform(post("/api/sensitive/preview").header("X-Session-Id", "s")
                    .contentType("application/json").content("{\"fileId\":1}"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value(ProjectFileAccessService.UNAVAILABLE_MESSAGE));
            verifyNoInteractions(storage);
        }
    }

    @Test void restoreWithoutAssociatedMaterialFailsWithoutGuessing() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            mvc().perform(post("/api/sensitive/restore").header("X-Session-Id", "s").contentType("application/json")
                    .content("{\"fileId\":1,\"password\":\"1\"}"))
                    .andExpect(status().isBadRequest());
            verify(files, never()).createFile(any(), any(), any(), any(), any(), any(), any(), any());
        }
    }

    @Test void automaticRestoreChecksAssociatedMaterialProjectAndPermission() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        var source = files.getFile(1L); source.setSensitiveRecoveryFileId(3L);
        var kit = new ProjectFile(); kit.setId(3L); kit.setProjectId(8L); kit.setName("private.awd-recovery"); kit.setFilePath("projects/8/private.awd-recovery");
        when(files.findFile(3L)).thenReturn(Optional.of(kit));
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            for (String action : List.of("recovery", "restore")) {
                mvc().perform(post("/api/sensitive/" + action).header("X-Session-Id", "s").contentType("application/json")
                        .content("{\"fileId\":1,\"password\":\"1\"}"))
                        .andExpect(status().isForbidden());
            }
            kit.setProjectId(2L);
            doThrow(new ProjectFileAccessService.FileAccessDeniedException()).when(fileAccess).requireRead(kit, 9L);
            mvc().perform(post("/api/sensitive/restore").header("X-Session-Id", "s").contentType("application/json")
                    .content("{\"fileId\":1,\"password\":\"1\"}"))
                    .andExpect(status().isForbidden());
            verify(local, never()).load(kit.getFilePath());
        }
    }

    @Test void missingLinkedMaterialDoesNotFallBackToUnrelatedSibling() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        files.getFile(1L).setSensitiveRecoveryFileId(99L);
        when(files.findFile(99L)).thenReturn(Optional.empty());
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            mvc().perform(post("/api/sensitive/restore").header("X-Session-Id", "s").contentType("application/json")
                    .content("{\"fileId\":1,\"password\":\"1\"}"))
                    .andExpect(status().isBadRequest());
            verify(files, never()).getFilesByParent(any(), any());
        }
    }

    @Test void externalSourcePublishesBothFilesIntoManagedStorageAndRestoresWithoutClientKit() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        var source = files.getFile(1L); source.setExternalPath(dir.resolve("input.txt").toString());
        source.setFilePath("projects/2/loose/input.txt");
        Path managed = Files.createDirectory(dir.resolve("managed"));
        when(local.exists(anyString())).thenAnswer(call -> Files.exists(managed.resolve(Path.of((String) call.getArgument(0)).getFileName())));
        when(local.load(anyString())).thenAnswer(call -> {
            String key = call.getArgument(0);
            return new FileSystemResource(key.equals(source.getFilePath()) ? dir.resolve("input.txt") : managed.resolve(Path.of(key).getFileName()));
        });
        when(local.save(anyString(), any())).thenAnswer(call -> {
            String key = call.getArgument(0);
            Files.copy((java.io.InputStream) call.getArgument(1), managed.resolve(Path.of(key).getFileName()), StandardCopyOption.REPLACE_EXISTING);
            return key;
        });
        List<ProjectFile> registered = new ArrayList<>();
        when(files.createFile(eq(2L), isNull(), anyString(), anyString(), anyLong(), anyString(), anyString(), eq(9L)))
                .thenAnswer(call -> {
                    var f = new ProjectFile(); f.setId(10L + registered.size()); f.setProjectId(2L);
                    f.setName(call.getArgument(2)); f.setFileType(call.getArgument(3)); f.setFilePath(call.getArgument(5));
                    assertFalse(f.getFilePath().contains("/loose/"));
                    if (!Files.exists(managed.resolve(f.getName()))) Files.writeString(managed.resolve(f.getName()), "template");
                    registered.add(f); when(files.getFile(f.getId())).thenReturn(f);
                    when(files.findFile(f.getId())).thenReturn(Optional.of(f)); return f;
                });
        doAnswer(call -> { ((ProjectFile) call.getArgument(0)).setSensitiveRecoveryFileId(((ProjectFile) call.getArgument(1)).getId()); return null; })
                .when(files).linkSensitiveRecovery(any(), any());
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            mvc().perform(post("/api/sensitive/desensitize").header("X-Session-Id", "s").contentType("application/json")
                    .content(json.writeValueAsString(Map.of("fileId", 1, "strategies", List.of("PHONE"), "mode", "TOKEN", "password", "1"))))
                    .andExpect(status().isOk());
            var kit = registered.get(1); var document = registered.get(2);
            assertTrue(Files.readString(managed.resolve(registered.get(0).getName())).startsWith("AWD-MAPPING-1:"));
            String encrypted = Files.readString(managed.resolve(kit.getName()));
            assertTrue(encrypted.startsWith("AWD-RECOVERY-1:"));
            assertFalse(Files.readString(managed.resolve(document.getName())).contains("13800001111"));
            try (var list = Files.list(dir)) { assertEquals(Set.of("managed", "input.txt"), list.map(p -> p.getFileName().toString()).collect(java.util.stream.Collectors.toSet())); }
            mvc().perform(post("/api/sensitive/restore").header("X-Session-Id", "s").contentType("application/json")
                    .content(json.writeValueAsString(Map.of("fileId", document.getId(), "password", "wrong"))))
                    .andExpect(status().isBadRequest());
            assertEquals(3, registered.size());
            for (var body : List.of(Map.of("fileId", document.getId(), "password", "1"),
                    Map.of("fileId", document.getId(), "password", "1", "recoveryKit", encrypted))) {
                mvc().perform(post("/api/sensitive/restore").header("X-Session-Id", "s").contentType("application/json")
                        .content(json.writeValueAsString(body))).andExpect(status().isOk());
                assertEquals(Files.readString(dir.resolve("input.txt")), Files.readString(managed.resolve(registered.get(registered.size() - 1).getName())));
            }
        }
    }

    @Test void missingAssociatedBytesAreReportedAsUnavailableAfterPermissionCheck() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        files.getFile(1L).setSensitiveRecoveryFileId(3L);
        var kit = new ProjectFile(); kit.setId(3L); kit.setProjectId(2L); kit.setName("missing.awd-recovery"); kit.setFilePath("projects/2/missing.awd-recovery");
        when(files.findFile(3L)).thenReturn(Optional.of(kit));
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            mvc().perform(post("/api/sensitive/restore").header("X-Session-Id", "s").contentType("application/json")
                    .content("{\"fileId\":1,\"password\":\"1\"}"))
                    .andExpect(status().isBadRequest());
            mvc().perform(post("/api/sensitive/recovery").header("X-Session-Id", "s").contentType("application/json")
                    .content("{\"fileId\":1}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.recoveryKit").value("")).andExpect(jsonPath("$.name").value(""));
            verify(fileAccess, times(2)).requireRead(kit, 9L);
            verify(local, never()).load(kit.getFilePath());
        }
    }

    @Test void cleanupContinuesWhenRegisteredMaterialCannotBePurged() throws Exception {
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        var kit = new ProjectFile(); kit.setId(3L);
        when(files.createFile(eq(2L), isNull(), anyString(), eq("awd-recovery"), anyLong(), anyString(), anyString(), eq(9L))).thenReturn(kit);
        var failure = new RuntimeException("registration failed");
        when(files.createFile(eq(2L), isNull(), anyString(), eq("txt"), anyLong(), anyString(), anyString(), eq(9L))).thenThrow(failure);
        doThrow(new RuntimeException("purge failed")).when(files).permDelete(3L, 9L);
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            mvc().perform(post("/api/sensitive/desensitize").header("X-Session-Id", "s").contentType("application/json")
                    .content(json.writeValueAsString(Map.of("fileId", 1, "strategies", List.of("PHONE"), "mode", "TOKEN", "password", "1"))))
                    .andExpect(status().isInternalServerError());
            assertEquals(1, failure.getSuppressed().length);
            // The project mapping is saved before outputs are registered and deliberately survives a failed
            // registration: a code once handed out must never be handed out again (dev-board#1897).
            try (var paths = Files.list(dir)) { assertEquals(Set.of("input.txt", "脱敏映射表（勿删）.awd-recovery"), paths.map(path -> path.getFileName().toString()).collect(java.util.stream.Collectors.toSet())); }
        }
    }


    @Test void redactedCopyIsNamedAfterTheRedactedSourceAndNumberedOnConflict() throws Exception {
        // dev-board#1713 #98
        file(); when(members.hasReadPermission(2L, 9L)).thenReturn(true); when(members.hasWritePermission(2L, 9L)).thenReturn(true);
        files.getFile(1L).setName("北京星河科技有限公司起诉状.txt");
        when(files.createFile(eq(2L), nullable(Long.class), anyString(), anyString(), anyLong(), anyString(), anyString(), eq(9L)))
                .thenAnswer(call -> { var f = new ProjectFile(); f.setId(3L); f.setProjectId(2L); f.setName(call.getArgument(2)); f.setFilePath(call.getArgument(5)); return f; });
        when(files.isNameTaken(eq(2L), nullable(Long.class), anyString())).thenAnswer(call -> !((String) call.getArgument(2)).contains(" (2)"));
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
            String body = json.writeValueAsString(Map.of("fileId", 1, "strategies", List.of("COMPANY"), "mode", "MASK"));
            String output = mvc().perform(post("/api/sensitive/desensitize").header("X-Session-Id", "s").contentType("application/json").content(body))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            String name = json.readTree(output).get("file").get("name").asText();
            assertTrue(name.endsWith("起诉状（已脱敏） (2).txt"), name);
            assertFalse(name.contains("星河"), name);
            assertTrue(Files.exists(dir.resolve(name)));
            try (var list = Files.list(dir)) { assertEquals(2, list.count()); }
        }
    }
}
