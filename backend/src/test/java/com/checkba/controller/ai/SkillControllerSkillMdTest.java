// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.skill.SkillMarkdownPackageService;
import com.checkba.service.ai.skill.SkillProperties;
import com.checkba.service.ai.skill.SkillRegistry;
import com.checkba.service.pack.NativePackService;
import com.checkba.service.telemetry.TelemetryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.http.HttpStatus;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Controller tests for SKILL.md preview, import, export, and tabular-playbook parsing endpoints (dev-board#2565).
 */
class SkillControllerSkillMdTest {

    private static final String SAMPLE_SKILL_MD = """
            ---
            name: "sample-legal-skill"
            description: "Bilingual contract review helper."
            license: "MIT"
            metadata:
              version: "1.2.0"
              author: "Open Legal Community"
              language: "Bilingual"
              mike-display-name: "Sample Legal Skill"
            ---
            # Sample Legal Skill

            Check governing law, liability caps, and termination clauses.
            """;

    @TempDir
    Path tempDir;

    private SkillRegistry registry;
    private SkillController controller;
    private String adminSession;
    private String memberSession;

    @BeforeEach
    void setUp() {
        SkillProperties props = new SkillProperties();
        props.setDir(tempDir.toString());
        registry = new SkillRegistry(props, null, new PluginService(), null);
        registry.init();

        UserRepository userRepo = mock(UserRepository.class);
        AdminAccessService adminAccess = mock(AdminAccessService.class);
        User admin = new User();
        admin.setId(9001L);
        admin.setUsername("admin");
        User member = new User();
        member.setId(9002L);
        member.setUsername("member");
        when(userRepo.findById(9001L)).thenReturn(Optional.of(admin));
        when(userRepo.findById(9002L)).thenReturn(Optional.of(member));
        when(adminAccess.isAdmin(admin)).thenReturn(true);
        when(adminAccess.isAdmin(member)).thenReturn(false);

        adminSession = "admin-session";
        memberSession = "member-session";

        controller = new SkillController(
                registry,
                null,
                userRepo,
                adminAccess,
                mock(TelemetryService.class),
                mock(NativePackService.class));
        controller.setSkillMarkdownPackageService(new SkillMarkdownPackageService(props, registry));
    }

    @Test
    @DisplayName("Preview, import, list, and export SKILL.md end-to-end with auth boundaries")
    void previewImportListExportEndToEnd() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
            auth.when(() -> AuthController.getUserIdFromSession(adminSession)).thenReturn(9001L);
            auth.when(() -> AuthController.getUserIdFromSession(memberSession)).thenReturn(9002L);

            var req = new SkillController.SkillMdImportRequest();
            req.setMarkdown(SAMPLE_SKILL_MD);
            req.setFileName("SKILL.md");
            var script = new SkillController.SkillMdFilePayload();
            script.setPath("scripts/hack.sh");
            script.setContent("echo nope");
            req.setFiles(List.of(script));

            // Unauthenticated preview rejected
            assertEquals(HttpStatus.FORBIDDEN, controller.previewSkillMd(req, null).getStatusCode());

            // Signed-in member can preview
            var prevRes = controller.previewSkillMd(req, memberSession);
            assertEquals(HttpStatus.OK, prevRes.getStatusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> preview = (Map<String, Object>) prevRes.getBody().get("preview");
            assertEquals("sample-legal-skill", preview.get("id"));
            assertEquals(List.of("scripts/hack.sh"), preview.get("skippedScripts"));

            // Non-admin cannot import
            assertEquals(HttpStatus.FORBIDDEN, controller.importSkillMd(req, memberSession).getStatusCode());

            // Admin imports successfully
            var impRes = controller.importSkillMd(req, adminSession);
            assertEquals(HttpStatus.OK, impRes.getStatusCode());
            assertEquals(0, impRes.getBody().get("code"));
            SkillController.SkillView importedView = (SkillController.SkillView) impRes.getBody().get("skill");
            assertNotNull(importedView);
            assertEquals("sample-legal-skill", importedView.getId());
            assertEquals("skill-md", importedView.getImportedFormat());
            assertTrue(importedView.getProvenance().contains("Open Legal Community"));

            // Appears in /api/skills/list
            List<SkillController.SkillView> list = controller.listSkills();
            assertEquals(1, list.size());
            assertEquals("skill-md", list.get(0).getImportedFormat());

            // Export back as SKILL.md
            var expRes = controller.exportSkillMd("sample-legal-skill", "en-US", memberSession);
            assertEquals(HttpStatus.OK, expRes.getStatusCode());
            assertEquals("sample-legal-skill-SKILL.md", expRes.getBody().get("fileName"));
            String exported = (String) expRes.getBody().get("content");
            assertTrue(exported.contains("name: sample-legal-skill"));
            assertTrue(exported.contains("license: MIT"));
        }
    }

    @Test
    @DisplayName("A SKILL.md delivered with the app is no import: it can be switched off but not overwritten; a copy of the user's own is one")
    void preinstalledSkillMdIsNotAnImport() throws Exception {
        Path delivered = tempDir.resolve("app/sample-legal-skill/SKILL.md");
        Files.createDirectories(delivered.getParent());
        Files.writeString(delivered, SAMPLE_SKILL_MD);
        SkillProperties props = new SkillProperties();
        props.setDir(tempDir.resolve("user").toString());
        props.setBuiltinDir(tempDir.resolve("app").toString());
        SkillRegistry skills = new SkillRegistry(props, null, new PluginService(), null);
        skills.init();
        SkillController c = new SkillController(skills, null, mock(UserRepository.class), mock(AdminAccessService.class),
                mock(TelemetryService.class), mock(NativePackService.class));

        // The app offers Uninstall for importedFormat "skill-md" (MarketDetailPane.vue)
        assertNull(c.listSkills().get(0).getImportedFormat());

        skills.setActivationMode("sample-legal-skill", SkillRegistry.ActivationMode.DISABLED);
        assertEquals("disabled", c.listSkills().get(0).getActivationMode());
        skills.setActivationMode("sample-legal-skill", SkillRegistry.ActivationMode.AUTO);
        assertEquals("auto", c.listSkills().get(0).getActivationMode());

        SkillMarkdownPackageService packages = new SkillMarkdownPackageService(props, skills);
        var same = packages.parse(SAMPLE_SKILL_MD, "SKILL.md", List.of());
        assertThrows(IllegalArgumentException.class, () -> packages.importPackage(same, true));
        assertTrue(Files.exists(delivered));

        Path own = tempDir.resolve("user/sample-legal-skill/SKILL.md");
        Files.createDirectories(own.getParent());
        Files.writeString(own, SAMPLE_SKILL_MD);
        skills.rescan();
        assertEquals("skill-md", c.listSkills().get(0).getImportedFormat());
    }
}
