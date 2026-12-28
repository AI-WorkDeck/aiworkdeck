// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#2967 rule 4: a lawyer revoking an access code directly ends access at once for everyone who came in with
 * it. Service level only ({@link ProjectMemberService#revokeAccessCode}); no HTTP route calls it yet.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:client-access-code-revoke-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Import({ProjectMemberService.class, ClientInvitationService.class, UserSessionService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ClientAccessCodeRevokeTest {

    @Autowired ClientInvitationService codes;
    @Autowired ProjectMemberService members;
    @Autowired UserSessionService sessions;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository memberRows;
    @Autowired ProjectInvitationRepository invitationRows;
    @MockBean LocalIdentityService localIdentity;

    Long lawyer, colleague, reader;
    long projectId;

    @BeforeEach
    void setup() {
        lawyer = user("合成律师", "USER");
        colleague = user("合成同事", "USER");
        reader = user("合成只读同事", "USER");
        projectId = project("合成项目");
        addMember(projectId, colleague, "PARTICIPANT");
        addMember(projectId, reader, "READ_ONLY");
    }

    @Test
    @DisplayName("规则4：直接作废通用码，用这个码进来的客户全部退出、不再是成员；律师、同事与其他码的客户不受影响")
    void revokingASharedCodeSignsOutEveryoneWhoCameInWithIt() {
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户乙");
        String[] viaShared = {signIn(shared.code(), null), signIn(shared.code(), "合成甲"), signIn(shared.code(), "合成丙")};
        Long[] sharedUsers = new Long[viaShared.length];
        for (int i = 0; i < viaShared.length; i++) sharedUsers[i] = sessions.resolveUserId(viaShared[i]);
        String namedSession = signIn(named.code(), null);
        String lawyerSession = sessions.issue(lawyer);
        String colleagueSession = sessions.issue(colleague);
        long codeId = invitationRows.findByAccessCode(shared.code()).orElseThrow().getId();

        int removed = members.revokeAccessCode(projectId, codeId, lawyer);

        assertEquals(3, removed);
        for (int i = 0; i < viaShared.length; i++) {
            assertNull(sessions.resolveUserId(viaShared[i]), "every session that came in with the code ends");
            assertFalse(members.hasReadPermission(projectId, sharedUsers[i]), "and they are no longer members");
            assertTrue(users.findById(sharedUsers[i]).isPresent(), "their user records stay");
        }
        assertThrows(IllegalArgumentException.class, () -> codes.validateCode(shared.code()));
        assertTrue(invitationRows.findById(codeId).isPresent(), "the code record stays (revoked, not deleted)");

        assertEquals(named.clientUserId(), sessions.resolveUserId(namedSession), "a client on another code carries on");
        assertTrue(members.hasReadPermission(projectId, named.clientUserId()));
        assertEquals(lawyer, sessions.resolveUserId(lawyerSession));
        assertEquals(colleague, sessions.resolveUserId(colleagueSession));
        assertTrue(members.hasWritePermission(projectId, colleague));
    }

    @Test
    @DisplayName("规则4：直接作废具名码，这位客户马上退出")
    void revokingANamedCodeSignsTheClientOut() {
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        String session = signIn(named.code(), null);
        long codeId = invitationRows.findByAccessCode(named.code()).orElseThrow().getId();

        assertEquals(1, members.revokeAccessCode(projectId, codeId, colleague));

        assertNull(sessions.resolveUserId(session));
        assertFalse(members.hasReadPermission(projectId, named.clientUserId()));
        assertThrows(IllegalArgumentException.class, () -> codes.validateCode(named.code()));
    }

    @Test
    @DisplayName("只读成员、客户与别的项目的码：不能作废，什么都不变")
    void onlyWritersOfTheSameProjectMayRevoke() {
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        String session = signIn(named.code(), null);
        long codeId = invitationRows.findByAccessCode(named.code()).orElseThrow().getId();
        long otherProject = project("另一合成项目");

        assertThrows(IllegalArgumentException.class, () -> members.revokeAccessCode(projectId, codeId, reader));
        assertThrows(IllegalArgumentException.class, () -> members.revokeAccessCode(projectId, codeId, named.clientUserId()));
        assertThrows(IllegalArgumentException.class, () -> members.revokeAccessCode(otherProject, codeId, lawyer));

        assertEquals(named.clientUserId(), sessions.resolveUserId(session));
        assertEquals(projectId, codes.validateCode(named.code()).getProjectId());
    }

    @Test
    @DisplayName("对照：用户名恰好像访问码身份的普通账户（同事）不受作废影响，成员与会话都保留")
    void anOrdinaryAccountWhoseUsernameLooksLikeACodeIdentityIsNotTouched() {
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        long codeId = invitationRows.findByAccessCode(shared.code()).orElseThrow().getId();
        Long staff = user("合成同事丁", "USER", ClientInvitationService.usernamePrefixOf(codeId) + "staff");
        addMember(projectId, staff, "PARTICIPANT");
        String staffSession = sessions.issue(staff);

        members.revokeAccessCode(projectId, codeId, lawyer);

        assertEquals("PARTICIPANT", memberRows.findByProjectIdAndUserId(projectId, staff).map(ProjectMember::getRole).orElse(null),
                "the colleague keeps their membership");
        assertEquals(staff, sessions.resolveUserId(staffSession), "and their sign-in");
    }

    @Test
    @DisplayName("对照：移出具名客户时，用户名像这个码的普通账户（同事）不被一并移出")
    void removingANamedClientLeavesAnOrdinaryLookalikeAccountAlone() {
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        long codeId = invitationRows.findByAccessCode(named.code()).orElseThrow().getId();
        Long staff = user("合成同事戊", "USER", ClientInvitationService.usernamePrefixOf(codeId) + "staff");
        addMember(projectId, staff, "PARTICIPANT");
        String staffSession = sessions.issue(staff);

        members.removeMember(projectId, named.clientUserId(), lawyer);

        assertEquals("PARTICIPANT", memberRows.findByProjectIdAndUserId(projectId, staff).map(ProjectMember::getRole).orElse(null));
        assertEquals(staff, sessions.resolveUserId(staffSession));
    }

    @Test
    @DisplayName("规则4：直接作废时，早先已不在成员里、但会话还在的码身份，会话也结束")
    void revokingACodeEndsSessionsOfItsIdentitiesThatAreNoLongerMembers() {
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        long codeId = invitationRows.findByAccessCode(shared.code()).orElseThrow().getId();
        // An identity created through this code earlier, whose membership is already gone but whose session is not.
        Long earlier = user("合成早先客户", "CLIENT", ClientInvitationService.usernamePrefixOf(codeId) + "0123456789abcdef");
        String earlierSession = sessions.issue(earlier);

        members.revokeAccessCode(projectId, codeId, lawyer);

        assertNull(sessions.resolveUserId(earlierSession), "the session ends");
        assertTrue(users.findById(earlier).isPresent(), "the user record stays");
    }

    /** What AuthController.clientLogin does past its rate limiter. */
    String signIn(String code, String displayName) {
        return codes.signIn(codes.validateCode(code), displayName).sessionId();
    }

    Long user(String name, String role) {
        return user(name, role, "code-revoke-test-" + UUID.randomUUID());
    }

    Long user(String name, String role, String username) {
        User u = new User(); u.setUsername(username); u.setPassword("not-a-credential");
        u.setDisplayName(name); u.setRole(role); u.setSubscriptionType("FREE");
        u.setCreatedAt(LocalDateTime.now()); u.setUpdatedAt(LocalDateTime.now());
        return users.saveAndFlush(u).getId();
    }

    long project(String name) {
        Project p = new Project(); p.setName(name); p.setProjectType("TEST"); p.setListedCompanyName("合成公司");
        p.setTargetCompanyName("合成标的"); p.setUserId(lawyer);
        return projects.saveAndFlush(p).getId();
    }

    void addMember(long project, Long user, String role) {
        ProjectMember m = new ProjectMember(); m.setProjectId(project); m.setUserId(user); m.setRole(role);
        memberRows.saveAndFlush(m);
    }
}
