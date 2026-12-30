// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.controller.AuthController;
import com.checkba.controller.ProjectMemberController;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectInvitation;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mockStatic;

/**
 * dev-board#2967: client access revocation takes effect immediately.
 *
 * <p>Runs the real services on an in-memory database. {@link #signIn} does what
 * {@code AuthController.clientLogin} does after its rate limiter: validate the code, then sign in with it. Project access is {@code hasReadPermission}; a live session is {@code resolveUserId != null}.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:client-access-revocation-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Import({ProjectMemberService.class, ClientInvitationService.class, UserSessionService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ClientAccessRevocationTest {

    @Autowired ClientInvitationService codes;
    @Autowired ProjectMemberService members;
    @Autowired UserSessionService sessions;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository memberRows;
    @Autowired ProjectInvitationRepository invitationRows;
    @MockBean LocalIdentityService localIdentity;

    Long lawyer, colleague;
    long projectId;

    @BeforeEach
    void setup() {
        lawyer = user("合成律师", "USER");
        colleague = user("合成同事", "USER");
        projectId = project("合成项目");
        addMember(projectId, colleague, "PARTICIPANT");
    }

    // ---------------------------------------------------------------- rule 1

    @Test
    @DisplayName("规则1：作废过的通用码不能恢复，再发生成新码；被移出的人与旧会话拿不回权限")
    void revokedSharedCodeIsNeverRevived() {
        ClientInvitationService.Issued first = codes.issueClientCode(projectId, lawyer, null);
        Long shared = first.clientUserId();
        String oldSession = signIn(first.code(), null).session();

        members.removeMember(projectId, shared, lawyer);
        ClientInvitationService.Issued again = codes.issueClientCode(projectId, lawyer, null);

        assertNotEquals(first.code(), again.code(), "issuing again must give a new code");
        assertThrows(IllegalArgumentException.class, () -> codes.validateCode(first.code()), "the old code stays revoked");
        assertFalse(members.hasReadPermission(projectId, shared), "the removed identity is not added back");
        Long viaOldSession = sessions.resolveUserId(oldSession);
        assertTrue(viaOldSession == null || !members.hasReadPermission(projectId, viaOldSession),
                "the old session gives no access to the project");
        assertNotEquals(shared, again.clientUserId(), "the new code signs in as a new identity");
        assertTrue(members.hasReadPermission(projectId, signIn(again.code(), null).userId()), "the new code works");
    }

    // ---------------------------------------------------------------- rule 2

    @Test
    @DisplayName("规则2：具名码换名字登录仍是原来那个客户，不多建成员")
    void namedCodeAlwaysLandsOnTheSameClient() {
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        long before = memberRows.findByProjectId(projectId).size();

        SignedIn other = signIn(named.code(), "另一个称呼");

        assertEquals(named.clientUserId(), other.userId(), "a different name still lands on the named client");
        assertEquals(before, memberRows.findByProjectId(projectId).size(), "no extra member is created");
    }

    @Test
    @DisplayName("规则2：移出具名客户时，以前用同一个码多建出来的成员一并移出，码作废")
    void removingANamedClientRemovesExtrasCreatedThroughTheCode() {
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        ProjectInvitation code = invitationRows.findByAccessCode(named.code()).orElseThrow();
        // An extra member as earlier builds created it through this code.
        Long extra = user("合成多建成员", "CLIENT", "client_inv" + code.getId() + "_0123456789abcdef");
        addMember(projectId, extra, "CLIENT");
        String extraSession = sessions.issue(extra);

        members.removeMember(projectId, named.clientUserId(), lawyer);

        assertFalse(members.hasReadPermission(projectId, extra), "the extra member is removed with the named client");
        assertNull(sessions.resolveUserId(extraSession), "the extra member's session ends");
        assertThrows(IllegalArgumentException.class, () -> codes.validateCode(named.code()), "the code is revoked");
        assertTrue(users.findById(extra).isPresent(), "removal keeps the user record");
        assertTrue(invitationRows.findById(code.getId()).isPresent(), "removal keeps the code record (revoked, not deleted)");
    }

    // ---------------------------------------------------------------- rule 3

    @Test
    @DisplayName("规则3：通用码移出一个人只移出这个人并作废码，其他已登录的客户照常")
    void removingOneSharedCodeHolderRevokesTheCodeButOthersCarryOn() {
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        SignedIn first = signIn(shared.code(), "合成甲");
        SignedIn second = signIn(shared.code(), "合成乙");
        SignedIn anonymous = signIn(shared.code(), null);

        members.removeMember(projectId, first.userId(), lawyer);

        assertFalse(members.hasReadPermission(projectId, first.userId()));
        assertThrows(IllegalArgumentException.class, () -> codes.validateCode(shared.code()), "the shared code is revoked");
        assertThrows(IllegalArgumentException.class, () -> signIn(shared.code(), "合成甲换个名字"),
                "the removed person cannot come back under another name");
        for (SignedIn other : new SignedIn[]{second, anonymous}) {
            assertTrue(members.hasReadPermission(projectId, other.userId()), "other clients keep the project");
            assertEquals(other.userId(), sessions.resolveUserId(other.session()), "other clients stay signed in");
        }
    }

    @Test
    @DisplayName("规则3：移出通用码客户的接口回执告诉律师这个码已作废；具名客户不带这一项")
    void removeResponseTellsTheLawyerTheSharedCodeWasRevoked() {
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        SignedIn holder = signIn(shared.code(), "合成甲");
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        ProjectMemberController controller = new ProjectMemberController(members, codes, null);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(lawyer);

            Map<String, Object> sharedRemoved = controller.removeMember(projectId, holder.userId(), "s");
            assertEquals(0, sharedRemoved.get("code"), String.valueOf(sharedRemoved));
            assertTrue(sharedRemoved.get("data") instanceof Map<?, ?> data && Boolean.TRUE.equals(data.get("sharedCodeRevoked")),
                    "the response says the shared code was revoked: " + sharedRemoved);

            Map<String, Object> namedRemoved = controller.removeMember(projectId, named.clientUserId(), "s");
            assertEquals(0, namedRemoved.get("code"), String.valueOf(namedRemoved));
            assertFalse(namedRemoved.get("data") instanceof Map<?, ?> data && Boolean.TRUE.equals(data.get("sharedCodeRevoked")),
                    String.valueOf(namedRemoved));
        }
    }

    @Test
    @DisplayName("规则3：通用码移出一个人后，只有这个人被告知访问已收回；留下的人（含共用身份）仍是通用码的提示")
    void onlyTheRemovedSharedCodeHolderIsToldTheirAccessWasTakenBack() {
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        SignedIn template = signIn(shared.code(), null);
        SignedIn removed = signIn(shared.code(), "合成甲");
        SignedIn kept = signIn(shared.code(), "合成乙");

        members.removeMember(projectId, removed.userId(), lawyer);

        assertEquals(ClientInvitationService.InactiveCodeReason.ACCESS_REVOKED, reasonFor(removed));
        assertEquals(ClientInvitationService.InactiveCodeReason.SHARED_CODE, reasonFor(template));
        assertEquals(ClientInvitationService.InactiveCodeReason.SHARED_CODE, reasonFor(kept));
        assertEquals(template.userId(), sessions.resolveUserId(template.session()));
    }

    // ---------------------------------------------------------------- rule 4 (removal)

    @Test
    @DisplayName("规则4：移出客户，他的会话马上失效")
    void removingAClientEndsTheirSessionsAtOnce() {
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        SignedIn client = signIn(named.code(), null);
        assertEquals(client.userId(), sessions.resolveUserId(client.session()));

        members.removeMember(projectId, client.userId(), lawyer);

        assertNull(sessions.resolveUserId(client.session()), "the removed client's session ends at once");
    }

    @Test
    @DisplayName("规则4：移出通用码的共用身份，凭这个身份登录的会话全部失效")
    void removingTheSharedIdentitySignsOutEveryoneOnIt() {
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        SignedIn a = signIn(shared.code(), null);
        SignedIn b = signIn(shared.code(), null);
        SignedIn namedExtra = signIn(shared.code(), "合成甲");

        members.removeMember(projectId, shared.clientUserId(), lawyer);

        assertNull(sessions.resolveUserId(a.session()));
        assertNull(sessions.resolveUserId(b.session()));
        assertEquals(namedExtra.userId(), sessions.resolveUserId(namedExtra.session()), "a separately named holder carries on");
        assertTrue(members.hasReadPermission(projectId, namedExtra.userId()));
    }

    // ---------------------------------------------------------------- controls

    @Test
    @DisplayName("对照：没被移出的客户照常能看")
    void aClientWhoWasNotRemovedStillSeesTheProject() {
        ClientInvitationService.Issued removed = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        ClientInvitationService.Issued kept = codes.issueClientCode(projectId, lawyer, "合成客户乙");
        SignedIn keptClient = signIn(kept.code(), null);

        members.removeMember(projectId, removed.clientUserId(), lawyer);

        assertTrue(members.hasReadPermission(projectId, keptClient.userId()));
        assertEquals(keptClient.userId(), sessions.resolveUserId(keptClient.session()));
        assertEquals(projectId, codes.validateCode(kept.code()).getProjectId());
        assertTrue(codes.activeInvitationFor(users.findById(keptClient.userId()).orElseThrow()).isPresent());
    }

    @Test
    @DisplayName("对照：律师和其他成员不受影响（含以客户角色加入的普通账户）")
    void lawyerAndOtherMembersAreUnaffected() {
        String lawyerSession = sessions.issue(lawyer);
        String colleagueSession = sessions.issue(colleague);
        Long accountClient = user("合成账户客户", "USER");
        addMember(projectId, accountClient, "CLIENT");
        String accountClientSession = sessions.issue(accountClient);
        ClientInvitationService.Issued named = codes.issueClientCode(projectId, lawyer, "合成客户甲");
        ClientInvitationService.Issued shared = codes.issueClientCode(projectId, lawyer, null);
        signIn(shared.code(), "合成甲");

        members.removeMember(projectId, named.clientUserId(), lawyer);
        members.removeMember(projectId, shared.clientUserId(), lawyer);
        members.removeMember(projectId, accountClient, lawyer);

        assertEquals(lawyer, sessions.resolveUserId(lawyerSession));
        assertEquals(colleague, sessions.resolveUserId(colleagueSession));
        assertEquals(accountClient, sessions.resolveUserId(accountClientSession),
                "an ordinary account removed from one project keeps its sign-in elsewhere");
        assertTrue(members.hasReadPermission(projectId, lawyer));
        assertTrue(members.hasWritePermission(projectId, colleague));
        assertEquals("PARTICIPANT", memberRows.findByProjectIdAndUserId(projectId, colleague).orElseThrow().getRole());
    }

    // ---------------------------------------------------------------- helpers

    record SignedIn(Long userId, String session) {}

    ClientInvitationService.InactiveCodeReason reasonFor(SignedIn who) {
        return codes.inactiveCodeReason(users.findById(who.userId()).orElseThrow());
    }

    /** What AuthController.clientLogin does past its rate limiter. */
    SignedIn signIn(String code, String displayName) {
        ClientInvitationService.SignedIn signedIn = codes.signIn(codes.validateCode(code), displayName);
        return new SignedIn(signedIn.user().getId(), signedIn.sessionId());
    }

    Long user(String name, String role) {
        return user(name, role, "revocation-test-" + UUID.randomUUID());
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
