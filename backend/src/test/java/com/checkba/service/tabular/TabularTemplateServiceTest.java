// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TabularTemplateRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.plugin.PluginBridgeException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Integration tests for {@link TabularTemplateService} (dev-board#2574, P2-2):
 * saving, updating, scoping (project vs team), tenant isolation, and deleting reusable table templates.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:tabular-template-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class TabularTemplateServiceTest {

    @Autowired TabularTemplateRepository templateRepo;
    @Autowired ProjectRepository projectRepo;
    @Autowired ProjectMemberRepository memberRepo;
    @Autowired ProjectInvitationRepository invitationRepo;
    @Autowired UserRepository userRepo;

    TabularTemplateService service;

    User owner;
    User teammate;
    User outsider;
    Project projectA;
    Project projectB;
    Project outsiderProject;

    @BeforeEach
    void setUp() {
        templateRepo.deleteAll();
        memberRepo.deleteAll();
        projectRepo.deleteAll();
        userRepo.deleteAll();

        owner = saveUser("owner1", "Partner Zhang");
        teammate = saveUser("lawyerB", "Lawyer Li");
        outsider = saveUser("outsider1", "External User");

        projectA = saveProject("Deal A", owner.getId());
        projectB = saveProject("Deal B", teammate.getId());
        outsiderProject = saveProject("Unrelated Deal", outsider.getId());

        addMember(projectA.getId(), teammate.getId(), "PARTICIPANT");
        addMember(projectB.getId(), owner.getId(), "PARTICIPANT");

        ProjectMemberService memberService = new ProjectMemberService(memberRepo, userRepo, projectRepo, invitationRepo);
        service = new TabularTemplateService(templateRepo, projectRepo, memberRepo, memberService, userRepo);
    }

    @Test
    @DisplayName("Save team template preserves full column specs + tableInstructions, strips project-local playbookFileId, and shares with teammate across projects but not outsiders")
    @SuppressWarnings("unchecked")
    void saveAndScopeIsolation() {
        List<Map<String, Object>> cols = List.of(
                Map.of("id", "tier", "title", "重要性评级", "prompt", "", "type", "manual"),
                Map.of("id", "coc", "title", "控制权变更", "prompt", "是否需要书面同意？", "type", "choice",
                        "choices", List.of("需书面同意", "仅需通知", "无限制"),
                        "dependsOnColumnIds", List.of("tier"),
                        "outputLanguage", "en-US",
                        "playbookFileId", "888"),
                Map.of("id", "cap", "title", "赔偿上限", "prompt", "违约责任上限金额", "type", "amount",
                        "amountFormat", "wan"),
                Map.of("id", "expiry", "title", "到期日", "prompt", "合同到期日", "type", "date",
                        "dateFormat", "zh")
        );

        Map<String, Object> savedTeam = service.saveTemplate("tabular-review", projectA.getId(), owner.getId(), Map.of(
                "name", "跨境并购买方模板",
                "description", "适用于重大商事合同尽调",
                "scope", "team",
                "tableInstructions", "买方视角，重要性阈值人民币 500 万元",
                "columns", cols
        ));
        Map<String, Object> teamTpl = (Map<String, Object>) savedTeam.get("template");
        String teamTplId = String.valueOf(teamTpl.get("id"));
        assertEquals("team", teamTpl.get("scope"));
        assertEquals("买方视角，重要性阈值人民币 500 万元", teamTpl.get("tableInstructions"));
        assertEquals(4, teamTpl.get("columnCount"));
        List<Map<String, Object>> savedCols = (List<Map<String, Object>>) teamTpl.get("columns");
        assertEquals("manual", savedCols.get(0).get("type"));
        assertEquals(List.of("需书面同意", "仅需通知", "无限制"), savedCols.get(1).get("choices"));
        assertEquals("en-US", savedCols.get(1).get("outputLanguage"));
        assertEquals(List.of("tier"), savedCols.get(1).get("dependsOnColumnIds"));
        assertNull(savedCols.get(1).get("playbookFileId"), "Project-local playbookFileId must be stripped from team templates");
        assertEquals("wan", savedCols.get(2).get("amountFormat"));
        assertEquals("zh", savedCols.get(3).get("dateFormat"));

        // Also save a project-only template in Project A
        Map<String, Object> savedProj = service.saveTemplate("tabular-review", projectA.getId(), owner.getId(), Map.of(
                "name", "仅项目A模板",
                "scope", "project",
                "columns", List.of(Map.of("id", "c1", "title", "专项条款", "prompt", "核查专项条款", "type", "text", "playbookFileId", "888"))
        ));
        Map<String, Object> projTpl = (Map<String, Object>) savedProj.get("template");
        List<Map<String, Object>> projCols = (List<Map<String, Object>>) projTpl.get("columns");
        assertEquals("888", projCols.get(0).get("playbookFileId"), "Project-scoped template keeps project-local playbookFileId");

        // Teammate in Project B sees Deal A's team template, but NOT Deal A's project-only template
        List<Map<String, Object>> teammateInB = (List<Map<String, Object>>) service.listTemplates("tabular-review", projectB.getId(), teammate.getId()).get("templates");
        assertEquals(1, teammateInB.size());
        assertEquals(teamTplId, teammateInB.get(0).get("id"));
        assertEquals(false, teammateInB.get(0).get("canManage"));

        // Outsider in unrelated project sees zero templates
        List<Map<String, Object>> outsiderList = (List<Map<String, Object>>) service.listTemplates("tabular-review", outsiderProject.getId(), outsider.getId()).get("templates");
        assertTrue(outsiderList.isEmpty(), "Outsider must never see another team's templates");

        // Teammate (non-creator, non-admin of projectA) cannot delete owner's template
        PluginBridgeException denied = assertThrows(PluginBridgeException.class,
                () -> service.deleteTemplate("tabular-review", projectB.getId(), teammate.getId(), teamTplId));
        assertEquals("permission_denied", denied.code());

        // Owner deletes template cleanly
        Map<String, Object> del = service.deleteTemplate("tabular-review", projectA.getId(), owner.getId(), teamTplId);
        assertEquals(true, del.get("deleted"));
        assertFalse(templateRepo.existsById(teamTplId));
    }

    @Test
    @DisplayName("Revoked or CLIENT-demoted template creator loses list, update, and delete access to originating project templates")
    @SuppressWarnings("unchecked")
    void revokedOrClientCreatorLosesAccess() {
        Map<String, Object> created = service.saveTemplate("tabular-review", projectA.getId(), teammate.getId(), Map.of(
                "name", "经办律师模板",
                "scope", "team",
                "columns", List.of(Map.of("id", "c1", "title", "违约责任", "prompt", "违约金条款", "type", "text"))
        ));
        String tplId = String.valueOf(((Map<String, Object>) created.get("template")).get("id"));

        // While active PARTICIPANT of projectA, teammate can see and manage it from projectB
        List<Map<String, Object>> beforeList = (List<Map<String, Object>>) service
                .listTemplates("tabular-review", projectB.getId(), teammate.getId()).get("templates");
        assertEquals(1, beforeList.size());
        assertEquals(true, beforeList.get(0).get("canManage"));

        // Demote teammate in projectA to CLIENT -> must lose list, update, and delete access
        ProjectMember pm = memberRepo.findByProjectIdAndUserId(projectA.getId(), teammate.getId()).orElseThrow();
        pm.setRole("CLIENT");
        memberRepo.save(pm);

        List<Map<String, Object>> afterDemoteList = (List<Map<String, Object>>) service
                .listTemplates("tabular-review", projectB.getId(), teammate.getId()).get("templates");
        assertTrue(afterDemoteList.isEmpty(), "Demoted CLIENT creator must not list originating project templates");
        assertEquals("permission_denied", assertThrows(PluginBridgeException.class, () -> service.saveTemplate(
                "tabular-review", projectB.getId(), teammate.getId(), Map.of(
                        "id", tplId, "name", "篡改模板", "scope", "team",
                        "columns", List.of(Map.of("id", "c1", "title", "违约责任", "prompt", "改", "type", "text"))
                ))).code());
        assertEquals("permission_denied", assertThrows(PluginBridgeException.class,
                () -> service.deleteTemplate("tabular-review", projectB.getId(), teammate.getId(), tplId)).code());

        // Remove teammate completely from projectA -> still denied
        memberRepo.delete(pm);
        List<Map<String, Object>> afterRemoveList = (List<Map<String, Object>>) service
                .listTemplates("tabular-review", projectB.getId(), teammate.getId()).get("templates");
        assertTrue(afterRemoveList.isEmpty(), "Removed creator must not list originating project templates");
        assertEquals("permission_denied", assertThrows(PluginBridgeException.class,
                () -> service.deleteTemplate("tabular-review", projectB.getId(), teammate.getId(), tplId)).code());
    }

    private User saveUser(String username, String displayName) {
        User u = new User();
        u.setUsername(username);
        u.setPassword("secret");
        u.setDisplayName(displayName);
        u.setRole("USER");
        return userRepo.save(u);
    }

    private Project saveProject(String name, Long ownerId) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType("MA");
        p.setListedCompanyName("Buyer Co");
        p.setTargetCompanyName("Target Co");
        p.setUserId(ownerId);
        return projectRepo.save(p);
    }

    private void addMember(Long projectId, Long userId, String role) {
        ProjectMember pm = new ProjectMember();
        pm.setProjectId(projectId);
        pm.setUserId(userId);
        pm.setRole(role);
        memberRepo.save(pm);
    }
}
