// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.lawfirm;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.repository.lawfirm.*;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.collab.*;
import com.checkba.service.messagecenter.MessageCenterService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql=false)
@AutoConfigureTestDatabase(replace=AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties={"spring.datasource.url=jdbc:h2:mem:lawfirm-workflow;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver","spring.datasource.username=sa","spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect","spring.jpa.hibernate.ddl-auto=create-drop"})
@Import({LawFirmWorkflowService.class,LawFirmCloudClientService.class,LawFirmAuthority.class,LawFirmConflictEngine.class,MessageCenterService.class,LawFirmMessageAccessPolicy.class,ObjectMapper.class})
@Transactional(propagation=Propagation.NOT_SUPPORTED)
class LawFirmWorkflowTest {
    @Autowired LawFirmWorkflowService workflow;
    @Autowired LawFirmMessageAccessPolicy accessPolicy;
    @SpyBean MessageCenterService center;
    @SpyBean LawFirmWorkflowScopeRepository scopes;
    @Autowired LawFirmWorkflowRepository records;
    @Autowired LawFirmCommitteeAppointmentRepository appointments;
    @Autowired AccountBindingRepository bindings;
    @Autowired UserRepository users;
    @MockBean AccountDirectoryClient directory;
    @MockBean ProjectMemberService projectPermissions;
    @MockBean LawFirmCloudSwitches cloudSwitches;
    @MockBean com.checkba.service.audit.FirmAuditLog firmAudit;
    final Map<String,OrgMembership> membership=new ConcurrentHashMap<>();
    Long admin,applicant,lawyer,committee,outsider;
    String firm;
    @BeforeEach void setUp() {
        firm="firm-"+UUID.randomUUID();
        admin=user(true,firm);applicant=user(false,firm);lawyer=user(false,firm);committee=user(false,firm);outsider=user(true,"other-"+firm);
        when(directory.configured()).thenReturn(true);
        when(directory.lookupByAccountId(anyString(),anyString())).thenAnswer(call -> {
            String me=call.getArgument(0),candidate=call.getArgument(1);
            return new DirectoryReply(membership.containsKey(candidate),new DirectoryAccount(candidate,candidate,"合成律师 "+candidate,null),
                    membership.getOrDefault(me,OrgMembership.NONE),membership.getOrDefault(candidate,OrgMembership.NONE));
        });
    }
    Long user(boolean manager,String scope) {
        User user=new User();user.setUsername("lawfirm-test-"+UUID.randomUUID());user.setDisplayName("合成律师");user.setPassword("synthetic");user.setRole("USER");user.setSubscriptionType("FREE");user.setCreatedAt(LocalDateTime.now());user.setUpdatedAt(LocalDateTime.now());
        Long id=users.saveAndFlush(user).getId();AccountBinding b=new AccountBinding();b.setUserId(id);b.setExternalAccountId("account-"+id);b.setCreatedAt(LocalDateTime.now());bindings.saveAndFlush(b);
        membership.put(b.getExternalAccountId(),new OrgMembership("team-"+scope,scope,manager));return id;
    }
    Map<String,Object> call(Long user,String action,Map<String,Object> p){return workflow.execute(user,action,p);}
    Map<String,Object> appoint(){return call(admin,"workflowAppoint",Map.of("userId",committee));}
    void accept(){var a=appoint();call(committee,"workflowAppointmentDecision",Map.of("recordId",a.get("id"),"expectedVersion",a.get("version"),"decision","ACCEPTED"));}
    Map<String,Object> draft(){return new LinkedHashMap<>(Map.of("requestId",UUID.randomUUID().toString(),"title","合成新案","clientName","合成甲方","counterpartyName","合成乙方",
            "leadId",applicant,"committeeId",committee,"related",List.of(Map.of("userId",lawyer,"summary","仅向关联律师提供的合成摘要"))));}
    @SuppressWarnings("unchecked") List<Map<String,Object>> inbox(Long user){return (List<Map<String,Object>>)center.list(user,100,false).get("notifications");}
    @SuppressWarnings("unchecked") List<Map<String,Object>> clearances(Map<String,Object> record){return (List<Map<String,Object>>)record.get("clearances");}

    @Test void fourIdentitiesMustAcceptAndConfirmTheirOwnActionsAndReadingDoesNotApprove() {
        assertThrows(IllegalArgumentException.class,()->call(applicant,"workflowAppoint",Map.of("userId",committee)));
        var a=appoint();String aid=(String)a.get("id");
        assertEquals("PENDING",a.get("state"));assertEquals(1,inbox(committee).size());
        center.read(committee,(String)inbox(committee).get(0).get("id"),false);
        assertEquals("PENDING",appointments.findById(aid).orElseThrow().getState());
        assertThrows(IllegalArgumentException.class,()->call(admin,"workflowAppointmentDecision",Map.of("recordId",aid,"expectedVersion",a.get("version"),"decision","ACCEPTED")));
        assertThrows(IllegalArgumentException.class,()->call(applicant,"workflowSubmit",draft()));
        call(committee,"workflowAppointmentDecision",Map.of("recordId",aid,"expectedVersion",a.get("version"),"decision","ACCEPTED"));
        var record=call(applicant,"workflowSubmit",draft());String id=(String)record.get("id");
        assertEquals("PENDING_LAWYER_CLEARANCE",record.get("status"));assertEquals(1,inbox(lawyer).size());
        assertEquals("合成律师 account-"+lawyer,clearances(record).get(0).get("targetName"),"clearance rows carry the colleague name, so the panel never shows a raw account id");
        assertTrue(inbox(lawyer).get(0).get("title").toString().startsWith("待你确认"));
        assertThrows(IllegalArgumentException.class,()->call(admin,"workflowClearance",Map.of("recordId",id,"decision","APPROVED","comment","冒名")));
        assertThrows(IllegalStateException.class,()->call(committee,"workflowReview",Map.of("recordId",id,"decision","APPROVED","comment","过早")));
        var lawyerView=call(lawyer,"workflowDetail",Map.of("recordId",id));assertFalse(lawyerView.containsKey("clientName"));assertEquals(1,clearances(lawyerView).size());
        assertEquals(Map.of("title","合成新案","clientName","合成甲方","counterpartyName","合成乙方"),lawyerView.get("consultationContext"));
        assertFalse(record.containsKey("consultationContext"),"Only an actual consultation recipient receives the dedicated context");
        assertThrows(IllegalArgumentException.class,()->call(admin,"workflowDetail",Map.of("recordId",id)));
        var response=call(lawyer,"workflowClearance",Map.of("recordId",id,"decision","APPROVED_WITH_WALL","comment","合成核查条件"));
        assertEquals("PENDING_COMMITTEE_REVIEW",response.get("status"));
        assertTrue(inbox(lawyer).get(0).get("title").toString().startsWith("已确认"),"a finished item must not keep the pending title");
        assertEquals("done",inbox(lawyer).get(0).get("actionState"));
        var done=call(committee,"workflowReview",Map.of("recordId",id,"decision","APPROVED","comment","已人工核查条件"));assertEquals("APPROVED",done.get("status"));
        assertEquals("APPROVED",call(committee,"workflowReview",Map.of("recordId",id,"decision","APPROVED","comment","已人工核查条件")).get("status"));
        assertEquals(2,inbox(applicant).size());assertTrue(inbox(applicant).stream().allMatch(n->"done".equals(n.get("actionState"))));
    }

    @Test void crossFirmAndRevokedCommitteeCannotReadOrActAndNamesDoNotConferIdentity() {
        accept();var payload=draft();payload.put("leadId",outsider);
        assertThrows(IllegalArgumentException.class,()->call(applicant,"workflowSubmit",payload));
        var record=call(applicant,"workflowSubmit",draft());String id=(String)record.get("id");
        assertThrows(IllegalArgumentException.class,()->call(outsider,"workflowDetail",Map.of("recordId",id)));
        assertThrows(IllegalArgumentException.class,()->call(applicant,"workflowAppoint",Map.of("userId",outsider)));
        var forged=draft();forged.remove("leadId");forged.put("leadLawyerName","合成管理员");
        assertThrows(IllegalArgumentException.class,()->call(applicant,"workflowSubmit",forged));
        call(lawyer,"workflowClearance",Map.of("recordId",id,"decision","APPROVED","comment","确认"));
        call(admin,"workflowAppoint",Map.of("userId",committee,"decision","REVOKE"));
        assertThrows(IllegalArgumentException.class,()->call(committee,"workflowReview",Map.of("recordId",id,"decision","APPROVED","comment","撤权后操作")));
        assertTrue(inbox(committee).stream().noneMatch(n->"COMMITTEE_REVIEW".equals(n.get("kind"))));
        membership.put("account-"+lawyer,new OrgMembership("new-team","other-firm",false));
        assertTrue(inbox(lawyer).isEmpty());assertThrows(IllegalArgumentException.class,()->call(lawyer,"workflowDetail",Map.of("recordId",id)));
    }

    @Test void oldAppointmentLinkShowsRevokedRecordAndCannotAcceptIt() {
        var appointment=appoint();String id=(String)appointment.get("id");
        String oldNotice=(String)inbox(committee).get(0).get("id");
        call(admin,"workflowAppoint",Map.of("userId",committee,"decision","REVOKE"));
        assertEquals("REVOKED",appointments.findById(id).orElseThrow().getState());
        assertEquals("cancelled",inbox(committee).stream().filter(n->oldNotice.equals(n.get("id"))).findFirst().orElseThrow().get("actionState"));
        assertThrows(IllegalStateException.class,()->call(committee,"workflowAppointmentDecision",Map.of("recordId",id,"expectedVersion",appointment.get("version"),"decision","ACCEPTED")));
    }

    @Test void revokedCommitteeWorkRemainsInAdminQueueWithoutGrantingCaseContentAccess() {
        accept();var record=call(applicant,"workflowSubmit",draft());
        var overview=call(admin,"workflowOverview",Map.of());
        var appointment=rows(overview,"committee").stream().filter(a->"ACCEPTED".equals(a.get("state"))).findFirst().orElseThrow();
        assertEquals(1L,((Number)appointment.get("pendingCount")).longValue());
        call(admin,"workflowAppoint",Map.of("userId",committee,"decision","REVOKE"));
        assertEquals("REVOKED",appointments.findById((String)appointment.get("id")).orElseThrow().getState());
        var queue=rows(call(admin,"workflowOverview",Map.of()),"reassignmentQueue");
        assertEquals(1,queue.size());assertEquals(record.get("id"),queue.get(0).get("id"));
        assertFalse(queue.get(0).containsKey("clientName"));assertFalse(queue.get(0).containsKey("clearances"));
        assertThrows(IllegalArgumentException.class,()->call(admin,"workflowDetail",Map.of("recordId",record.get("id"))));
        assertTrue(rows(call(outsider,"workflowOverview",Map.of()),"reassignmentQueue").isEmpty());
        assertTrue(rows(call(applicant,"workflowOverview",Map.of()),"reassignmentQueue").isEmpty());
    }

    @Test void administratorCanReassignAnAlreadyStrandedWorkflowToAnAcceptedColleague() {
        accept();Long replacement=acceptedColleague();
        var record=call(applicant,"workflowSubmit",draft());String id=(String)record.get("id");
        record=call(lawyer,"workflowClearance",Map.of("recordId",id,"decision","APPROVED","comment","已核查"));
        call(admin,"workflowAppoint",Map.of("userId",committee,"decision","REVOKE"));
        call(admin,"workflowReassign",reassignment(replacement,record));
        assertEquals(replacement,records.findById(id).orElseThrow().getCommitteeId());
        assertEquals("PENDING_COMMITTEE_REVIEW",records.findById(id).orElseThrow().getStatus());
        assertThrows(IllegalArgumentException.class,()->call(committee,"workflowDetail",Map.of("recordId",id)));
        assertEquals(true,call(replacement,"workflowDetail",Map.of("recordId",id)).get("canReview"));
        assertEquals(1,inbox(replacement).stream().filter(n->"COMMITTEE_REVIEW".equals(n.get("kind"))).count());
        assertEquals("APPROVED",call(replacement,"workflowReview",Map.of("recordId",id,"decision","APPROVED","comment","改派后人工核查")).get("status"));
    }

    @Test void reassignmentRequiresAdminAndAnEligibleReviewerAndRejectsStaleVersions() {
        accept();Long replacement=acceptedColleague();
        var record=call(applicant,"workflowSubmit",draft());String id=(String)record.get("id");
        assertThrows(IllegalArgumentException.class,()->call(applicant,"workflowReassign",reassignment(replacement,record)));
        assertThrows(IllegalArgumentException.class,()->call(outsider,"workflowReassign",reassignment(replacement,record)));
        for(Long invalid:List.of(applicant,lawyer,outsider))
            assertThrows(IllegalArgumentException.class,()->call(admin,"workflowReassign",reassignment(invalid,record)));
        call(admin,"workflowAppoint",Map.of("userId",replacement,"decision","REVOKE"));
        assertThrows(IllegalArgumentException.class,()->call(admin,"workflowReassign",reassignment(replacement,record)));
        var invite=call(admin,"workflowAppoint",Map.of("userId",replacement));
        call(replacement,"workflowAppointmentDecision",Map.of("recordId",invite.get("id"),"expectedVersion",invite.get("version"),"decision","ACCEPTED"));
        call(admin,"workflowReassign",reassignment(replacement,record));
        var stale=assertThrows(IllegalStateException.class,()->call(admin,"workflowReassign",reassignment(committee,record)));
        assertTrue(stale.getMessage().contains("刷新"));
        assertEquals(replacement,records.findById(id).orElseThrow().getCommitteeId());
    }

    @Test void bulkReassignmentIsAtomicWhenOneSelectedWorkflowHasChanged() {
        accept();Long replacement=acceptedColleague();
        var first=call(applicant,"workflowSubmit",draft());var second=call(applicant,"workflowSubmit",draft());
        var selections=reassignment(replacement,first,second);
        call(lawyer,"workflowClearance",Map.of("recordId",second.get("id"),"decision","APPROVED","comment","先确认"));
        clearInvocations(firmAudit);
        assertThrows(IllegalStateException.class,()->call(admin,"workflowReassign",selections));
        verify(firmAudit,never()).record(any());
        assertEquals(committee,records.findById((String)first.get("id")).orElseThrow().getCommitteeId());
        var latest=call(applicant,"workflowDetail",Map.of("recordId",second.get("id")));
        call(admin,"workflowReassign",reassignment(replacement,first,latest));
        assertEquals(replacement,records.findById((String)first.get("id")).orElseThrow().getCommitteeId());
        assertEquals(replacement,records.findById((String)second.get("id")).orElseThrow().getCommitteeId());
    }

    @Test void applicantCanWithdrawAndResubmitWithoutErasingTheOriginalRecord() {
        accept();var payload=draft();var original=call(applicant,"workflowSubmit",payload);String id=(String)original.get("id");
        var withdrawal=Map.<String,Object>of("recordId",id,"expectedVersion",original.get("version"));
        assertThrows(IllegalArgumentException.class,()->call(admin,"workflowWithdraw",withdrawal));
        assertThrows(IllegalArgumentException.class,()->call(outsider,"workflowWithdraw",withdrawal));
        assertEquals("WITHDRAWN",call(applicant,"workflowWithdraw",withdrawal).get("status"));
        assertEquals("WITHDRAWN",records.findById(id).orElseThrow().getStatus());
        assertEquals("PENDING",clearances(call(applicant,"workflowDetail",Map.of("recordId",id))).get(0).get("decision"));
        assertTrue(inbox(lawyer).stream().filter(n->"CONFLICT_CLEARANCE".equals(n.get("kind"))).allMatch(n->"cancelled".equals(n.get("actionState"))));
        assertEquals(WorkflowText.get("changed"),assertThrows(IllegalStateException.class,()->call(lawyer,"workflowClearance",Map.of("recordId",id,"decision","APPROVED","comment","已撤回"))).getMessage());
        payload.put("requestId",UUID.randomUUID().toString());
        var replacement=call(applicant,"workflowSubmit",payload);
        assertNotEquals(id,replacement.get("id"));assertTrue(records.existsById(id));
        assertEquals(2,records.findByFirmIdOrderByCreatedAtDesc(firm).size());
    }

    @Test void concurrentReviewAndReassignmentHaveExactlyOneWinner() throws Exception {
        accept();Long replacement=acceptedColleague();var draft=draft();draft.put("related",List.of());
        var record=call(applicant,"workflowSubmit",draft);String id=(String)record.get("id");
        ExecutorService pool=Executors.newFixedThreadPool(2);CountDownLatch gate=new CountDownLatch(1);
        try {
            Callable<Object> review=()->{gate.await();try{return call(committee,"workflowReview",Map.of("recordId",id,"expectedVersion",record.get("version"),"decision","APPROVED","comment","本人终审"));}catch(RuntimeException e){return e;}};
            Callable<Object> reassign=()->{gate.await();try{return call(admin,"workflowReassign",reassignment(replacement,record));}catch(RuntimeException e){return e;}};
            var a=pool.submit(review);var b=pool.submit(reassign);gate.countDown();
            var results=List.of(a.get(30,TimeUnit.SECONDS),b.get(30,TimeUnit.SECONDS));
            assertEquals(1,results.stream().filter(Map.class::isInstance).count());
            var failure=(RuntimeException)results.stream().filter(RuntimeException.class::isInstance).findFirst().orElseThrow();
            assertTrue(failure.getMessage().contains("刷新"),"the losing action explains how to recover");
            var saved=records.findById(id).orElseThrow();
            assertTrue(("APPROVED".equals(saved.getStatus())&&committee.equals(saved.getCommitteeId()))
                    ||("PENDING_COMMITTEE_REVIEW".equals(saved.getStatus())&&replacement.equals(saved.getCommitteeId())));
        } finally {pool.shutdownNow();}
    }

    @Test void recoveryAuditCapturesActorTimeAndPreviousAndNextReviewerWithoutCaseContents() {
        accept();Long replacement=acceptedColleague();var record=call(applicant,"workflowSubmit",draft());
        clearInvocations(firmAudit);
        call(admin,"workflowReassign",reassignment(replacement,record));
        var current=call(applicant,"workflowDetail",Map.of("recordId",record.get("id")));
        call(applicant,"workflowWithdraw",Map.of("recordId",record.get("id"),"expectedVersion",current.get("version")));
        var events=org.mockito.ArgumentCaptor.forClass(com.checkba.service.audit.FirmAuditLog.Event.class);
        verify(firmAudit,times(2)).record(events.capture());
        var moved=events.getAllValues().get(0);var withdrawn=events.getAllValues().get(1);
        assertEquals("FIRM_WORKFLOW_REASSIGNED",auditField(moved,"action"));assertEquals(admin,auditField(moved,"actorUserId"));
        assertEquals(record.get("id"),auditField(moved,"targetId"));assertEquals(firm,auditField(moved,"explicitFirmId"));
        assertNotNull(auditField(moved,"occurredAt"));
        var detail=(Map<?,?>)auditField(moved,"detail");
        assertEquals(committee,detail.get("fromCommitteeId"));assertEquals(replacement,detail.get("toCommitteeId"));
        assertFalse(detail.toString().contains("合成甲方"));assertFalse(detail.toString().contains("摘要"));
        assertEquals("FIRM_WORKFLOW_WITHDRAWN",auditField(withdrawn,"action"));assertEquals(applicant,auditField(withdrawn,"actorUserId"));
        assertNotNull(auditField(withdrawn,"occurredAt"));
        var withdrawnDetail=(Map<?,?>)auditField(withdrawn,"detail");
        assertEquals(replacement,withdrawnDetail.get("fromCommitteeId"));assertEquals(true,withdrawnDetail.get("reviewWithdrawn"));
    }

    @Test void reassignmentBackToAnEarlierReviewerCreatesAnActionableNewNotice() {
        accept();Long replacement=acceptedColleague();var payload=draft();payload.put("related",List.of());
        var first=call(applicant,"workflowSubmit",payload);String id=(String)first.get("id");
        call(admin,"workflowReassign",reassignment(replacement,first));
        var second=call(applicant,"workflowDetail",Map.of("recordId",id));
        call(admin,"workflowReassign",reassignment(committee,second));
        var notices=inbox(committee).stream().filter(n->"COMMITTEE_REVIEW".equals(n.get("kind"))).toList();
        assertEquals(2,notices.size());assertEquals(1,notices.stream().filter(n->"pending".equals(n.get("actionState"))).count());
        assertEquals("APPROVED",call(committee,"workflowReview",Map.of("recordId",id,"decision","APPROVED","comment","重新核查")).get("status"));
        assertTrue(inbox(committee).stream().filter(n->"COMMITTEE_REVIEW".equals(n.get("kind"))).noneMatch(n->"pending".equals(n.get("actionState"))));
    }

    @Test void acceptedApplicantLeadAndConsultedLawyerStillCannotTakeOverFinalReview() {
        accept();Long lead=user(false,firm);
        for(Long id:List.of(applicant,lawyer,lead)) {
            var invitation=call(admin,"workflowAppoint",Map.of("userId",id));
            call(id,"workflowAppointmentDecision",Map.of("recordId",invitation.get("id"),"expectedVersion",invitation.get("version"),"decision","ACCEPTED"));
        }
        var payload=draft();payload.put("leadId",lead);var record=call(applicant,"workflowSubmit",payload);
        for(Long id:List.of(applicant,lawyer,lead))
            assertThrows(IllegalArgumentException.class,()->call(admin,"workflowReassign",reassignment(id,record)));
        assertEquals(committee,records.findById((String)record.get("id")).orElseThrow().getCommitteeId());
    }

    @Test void departedOriginalReviewerDoesNotPreventReassignmentAndFinalDecisionsCannotBeReassignedOrWithdrawn() {
        accept();Long replacement=acceptedColleague();var payload=draft();payload.put("related",List.of());
        var record=call(applicant,"workflowSubmit",payload);String id=(String)record.get("id");
        membership.put("account-"+committee,new OrgMembership("departed","other-firm",false));
        assertEquals(1,rows(call(admin,"workflowOverview",Map.of()),"reassignmentQueue").size());
        call(admin,"workflowReassign",reassignment(replacement,record));
        var finalRecord=call(replacement,"workflowReview",Map.of("recordId",id,"decision","APPROVED","comment","已核查"));
        Long another=acceptedColleague();
        assertThrows(IllegalStateException.class,()->call(admin,"workflowReassign",reassignment(another,finalRecord)));
        assertThrows(IllegalStateException.class,()->call(applicant,"workflowWithdraw",Map.of("recordId",id,"expectedVersion",finalRecord.get("version"))));
    }

    /** A withdrawn application never became a matter of the firm: like a rejected one, it is kept but not scanned. */
    @Test void swappingThePartiesAfterAWithdrawalDoesNotConflictWithTheWithdrawnApplication() {
        accept();var payload=draft();payload.put("leadId",lawyer);payload.put("related",List.of());
        var first=call(applicant,"workflowSubmit",payload);String id=(String)first.get("id");
        call(applicant,"workflowWithdraw",Map.of("recordId",id,"expectedVersion",first.get("version")));
        payload.put("requestId",UUID.randomUUID().toString());payload.put("clientName","合成乙方");payload.put("counterpartyName","合成甲方");
        var second=call(applicant,"workflowSubmit",payload);
        assertEquals("GREEN",second.get("risk"));assertEquals("PENDING_COMMITTEE_REVIEW",second.get("status"));
        assertTrue(clearances(second).isEmpty(),"the lead lawyer is not consulted about their own withdrawn draft");
        assertEquals("合成甲方",call(applicant,"workflowDetail",Map.of("recordId",id)).get("clientName"));
    }

    @Test void anUnrelatedNewCaseIsNotAffectedByAWithdrawnApplicationWhoseOpinionsAreKept() {
        accept();Long other=user(false,firm);var lead=call(admin,"workflowAppoint",Map.of("userId",lawyer));
        call(lawyer,"workflowAppointmentDecision",Map.of("recordId",lead.get("id"),"expectedVersion",lead.get("version"),"decision","ACCEPTED"));
        var payload=draft();payload.put("leadId",lawyer);
        payload.put("related",List.of(Map.of("userId",other,"summary","合成摘要")));
        String id=(String)call(applicant,"workflowSubmit",payload).get("id");
        var answered=call(other,"workflowClearance",Map.of("recordId",id,"decision","APPROVED","comment","已作出的意见"));
        call(applicant,"workflowWithdraw",Map.of("recordId",id,"expectedVersion",answered.get("version")));
        var unrelated=draft();unrelated.put("leadId",other);unrelated.put("related",List.of());unrelated.put("committeeId",lawyer);
        unrelated.put("clientName","无关第三方");unrelated.put("counterpartyName","合成甲方");
        var result=call(other,"workflowSubmit",unrelated);
        assertEquals("GREEN",result.get("risk"));assertEquals("PENDING_COMMITTEE_REVIEW",result.get("status"));
        assertEquals("已作出的意见",clearances(call(applicant,"workflowDetail",Map.of("recordId",id))).get(0).get("comment"));
    }

    @Test void reassignmentQueueOffersEligibleReviewersWithoutNamingTheParticipants() {
        accept();Long replacement=acceptedColleague();Long lead=user(false,firm);
        for(Long id:List.of(applicant,lawyer,lead)) {
            var invitation=call(admin,"workflowAppoint",Map.of("userId",id));
            call(id,"workflowAppointmentDecision",Map.of("recordId",invitation.get("id"),"expectedVersion",invitation.get("version"),"decision","ACCEPTED"));
        }
        call(admin,"workflowAppoint",Map.of("userId",user(false,firm))); // Invited, has not accepted.
        Long departed=acceptedColleague();membership.put("account-"+departed,new OrgMembership("departed","other-firm",false));
        var payload=draft();payload.put("leadId",lead);call(applicant,"workflowSubmit",payload);
        var row=rows(call(admin,"workflowOverview",Map.of()),"reassignmentQueue").get(0);
        assertEquals(Set.of("id","title","status","version","committeeId","committeeName","eligibleCommitteeIds"),row.keySet());
        assertEquals(List.of(replacement),row.get("eligibleCommitteeIds"));
    }

    @Test void onlyACurrentCommitteeMemberLearnsThatAReviewChanged() {
        accept();Long replacement=acceptedColleague();Long revoked=acceptedColleague();Long colleague=user(false,firm);
        call(admin,"workflowAppoint",Map.of("userId",revoked,"decision","REVOKE"));
        var payload=draft();payload.put("related",List.of());payload.put("leadId",lawyer);
        var record=call(applicant,"workflowSubmit",payload);
        call(admin,"workflowReassign",reassignment(replacement,record));
        var real=Map.<String,Object>of("recordId",record.get("id"),"decision","APPROVED","comment","合成意见");
        var missing=Map.<String,Object>of("recordId",UUID.randomUUID().toString(),"decision","APPROVED","comment","合成意见");
        assertTrue(assertThrows(LawFirmAuthority.AccessDenied.class,()->call(committee,"workflowReview",real)).getMessage().contains("刷新"));
        call(admin,"workflowAppoint",Map.of("userId",committee,"decision","REVOKE"));
        for(Long id:List.of(colleague,outsider,revoked,committee,admin,applicant,lawyer)) {
            var absent=assertThrows(LawFirmAuthority.AccessDenied.class,()->call(id,"workflowReview",missing));
            var denied=assertThrows(LawFirmAuthority.AccessDenied.class,()->call(id,"workflowReview",real));
            assertEquals(absent.getMessage(),denied.getMessage());assertFalse(denied.getMessage().contains("刷新"));
        }
    }

    @Test void aRepeatedFinalReviewIsRecognisedOnlyFromTheImmediatelyPrecedingVersion() {
        accept();var payload=draft();payload.put("related",List.of());
        var record=call(applicant,"workflowSubmit",payload);String id=(String)record.get("id");
        long seen=((Number)record.get("version")).longValue();
        var decision=new LinkedHashMap<String,Object>(Map.of("recordId",id,"decision","APPROVED","comment","已核查","expectedVersion","not-a-number"));
        assertChanged(decision);assertEquals("PENDING_COMMITTEE_REVIEW",records.findById(id).orElseThrow().getStatus());
        decision.put("expectedVersion",seen);assertEquals("APPROVED",call(committee,"workflowReview",decision).get("status"));
        assertEquals("APPROVED",call(committee,"workflowReview",decision).get("status"));
        for(Object wrong:Arrays.asList("not-a-number",null,-1,seen+1,99999)) {decision.put("expectedVersion",wrong);assertChanged(decision);}
        decision.put("expectedVersion",seen);decision.put("comment","另一份意见");assertChanged(decision);
        decision.remove("expectedVersion");decision.put("comment","已核查");
        assertEquals("APPROVED",call(committee,"workflowReview",decision).get("status"),"released plugins send no version");
    }
    private void assertChanged(Map<String,Object> decision) {
        assertEquals(WorkflowText.get("changed"),assertThrows(IllegalStateException.class,()->call(committee,"workflowReview",decision)).getMessage());
    }

    @Test void theApplicantSeesTheLeadLawyerByNameForResubmission() {
        accept();var payload=draft();payload.put("leadId",lawyer);payload.put("related",List.of());
        assertEquals("合成律师 account-"+lawyer,call(applicant,"workflowSubmit",payload).get("leadName"));
    }

    private Object auditField(Object event,String field) {return org.springframework.test.util.ReflectionTestUtils.getField(event,field);}

    @Test void consultedLawyersAnswerIndependentlyEvenWhenTheReviewerChangedMeanwhile() {
        accept();Long replacement=acceptedColleague();Long second=user(false,firm);var payload=draft();
        var related=new ArrayList<Object>((List<?>)payload.get("related"));
        var other=new LinkedHashMap<Object,Object>((Map<?,?>)related.get(0));other.put("userId",second);related.add(other);payload.put("related",related);
        var record=call(applicant,"workflowSubmit",payload);String id=(String)record.get("id");
        call(lawyer,"workflowClearance",Map.of("recordId",id,"expectedVersion",record.get("version"),"decision","APPROVED","comment","甲已核查"));
        call(admin,"workflowReassign",reassignment(replacement,call(applicant,"workflowDetail",Map.of("recordId",id))));
        assertEquals("PENDING_COMMITTEE_REVIEW",call(second,"workflowClearance",Map.of("recordId",id,"expectedVersion",record.get("version"),"decision","APPROVED","comment","乙已核查")).get("status"));
        assertEquals(1,inbox(replacement).stream().filter(n->"COMMITTEE_REVIEW".equals(n.get("kind"))).count());
        assertEquals(0,inbox(committee).stream().filter(n->"COMMITTEE_REVIEW".equals(n.get("kind"))).count());
    }

    @Test void finalReviewResentAfterALostReplySucceedsButAnOutdatedPageMustRefresh() {
        accept();Long replacement=acceptedColleague();var payload=draft();payload.put("related",List.of());
        var record=call(applicant,"workflowSubmit",payload);String id=(String)record.get("id");
        call(admin,"workflowReassign",reassignment(replacement,record));
        call(admin,"workflowReassign",reassignment(committee,call(applicant,"workflowDetail",Map.of("recordId",id))));
        var outdated=new LinkedHashMap<String,Object>(Map.of("recordId",id,"expectedVersion",record.get("version"),"decision","APPROVED","comment","已核查"));
        assertTrue(assertThrows(IllegalStateException.class,()->call(committee,"workflowReview",outdated)).getMessage().contains("刷新"));
        outdated.put("expectedVersion",call(committee,"workflowDetail",Map.of("recordId",id)).get("version"));
        assertEquals("APPROVED",call(committee,"workflowReview",outdated).get("status"));
        assertEquals("APPROVED",call(committee,"workflowReview",outdated).get("status"));
    }

    /** Released plugins send no expectedVersion: both orders of review and reassignment keep one clear outcome. */
    @Test void reviewWithoutAVersionIsSafeInEitherOrderWithReassignmentAndWithdrawal() {
        accept();Long replacement=acceptedColleague();var payload=draft();payload.put("related",List.of());
        var first=call(applicant,"workflowSubmit",payload);
        var decision=Map.<String,Object>of("recordId",first.get("id"),"decision","APPROVED","comment","已核查");
        call(admin,"workflowReassign",reassignment(replacement,first));
        assertTrue(assertThrows(IllegalArgumentException.class,()->call(committee,"workflowReview",decision)).getMessage().contains("刷新"));
        assertEquals("PENDING_COMMITTEE_REVIEW",records.findById((String)first.get("id")).orElseThrow().getStatus());
        payload.put("requestId",UUID.randomUUID().toString());var second=call(applicant,"workflowSubmit",payload);
        call(committee,"workflowReview",Map.of("recordId",second.get("id"),"decision","APPROVED","comment","已核查"));
        assertThrows(IllegalStateException.class,()->call(admin,"workflowReassign",reassignment(replacement,second)));
        assertEquals(committee,records.findById((String)second.get("id")).orElseThrow().getCommitteeId());
        payload.put("requestId",UUID.randomUUID().toString());var third=call(applicant,"workflowSubmit",payload);
        call(applicant,"workflowWithdraw",Map.of("recordId",third.get("id"),"expectedVersion",third.get("version")));
        assertTrue(assertThrows(IllegalStateException.class,()->call(committee,"workflowReview",Map.of("recordId",third.get("id"),"decision","APPROVED","comment","已核查"))).getMessage().contains("刷新"));
    }

    @Test void failedReassignmentNotificationRollsBackTheAssignmentAndKeepsOldNoticePending() {
        accept();Long replacement=acceptedColleague();var payload=draft();payload.put("related",List.of());
        var record=call(applicant,"workflowSubmit",payload);String id=(String)record.get("id");
        doThrow(new IllegalStateException("合成通知故障")).when(center).publishAuthorizedBusiness(eq("lawfirm"),anyString(),eq(admin),eq(List.of(replacement)),isNull(),anyString(),eq("COMMITTEE_REVIEW"),anyString(),anyString(),anyString(),anyMap());
        assertThrows(IllegalStateException.class,()->call(admin,"workflowReassign",reassignment(replacement,record)));
        assertEquals(committee,records.findById(id).orElseThrow().getCommitteeId());
        assertTrue(inbox(committee).stream().filter(n->"COMMITTEE_REVIEW".equals(n.get("kind"))).allMatch(n->"pending".equals(n.get("actionState"))));
    }

    private Long acceptedColleague() {
        Long id=user(false,firm);var invite=call(admin,"workflowAppoint",Map.of("userId",id));
        call(id,"workflowAppointmentDecision",Map.of("recordId",invite.get("id"),"expectedVersion",invite.get("version"),"decision","ACCEPTED"));return id;
    }
    @SafeVarargs private final Map<String,Object> reassignment(Long target,Map<String,Object>... records) {
        return Map.of("committeeId",target,"records",Arrays.stream(records).map(r->Map.of("recordId",r.get("id"),"expectedVersion",r.get("version"))).toList());
    }
    @SuppressWarnings("unchecked") private List<Map<String,Object>> rows(Map<String,Object> response,String key) {
        return (List<Map<String,Object>>)response.getOrDefault(key,List.of());
    }
    @Test void accessPolicyPropagatesDirectoryAndUnexpectedOutagesButDeniesActualRevocation() {
        String event="workflow/"+UUID.randomUUID()+"/committee";
        when(directory.configured()).thenReturn(false);
        assertThrows(DirectoryUnavailableException.class,()->accessPolicy.canAccess(committee,event));
        when(directory.configured()).thenReturn(true);
        membership.put("account-"+committee,OrgMembership.NONE);
        assertFalse(accessPolicy.canAccess(committee,event));
        doThrow(new DirectoryUnavailableException("合成目录故障")).when(directory).lookupByAccountId(anyString(),anyString());
        assertThrows(DirectoryUnavailableException.class,()->accessPolicy.canAccess(committee,event));
        doThrow(new IllegalStateException("合成未知服务故障")).when(directory).lookupByAccountId(anyString(),anyString());
        assertThrows(IllegalStateException.class,()->accessPolicy.canAccess(committee,event));
    }

    @Test void revokedAndReissuedAppointmentRejectsOldVersionWhileExactSuccessfulRetryIsIdempotent() {
        var original=appoint();String id=(String)original.get("id");
        var oldRequest=Map.<String,Object>of("recordId",id,"expectedVersion",original.get("version"),"decision","ACCEPTED");
        assertThrows(IllegalArgumentException.class,()->call(committee,"workflowAppointmentDecision",Map.of("recordId",id,"decision","ACCEPTED")));
        call(admin,"workflowAppoint",Map.of("userId",committee,"decision","REVOKE"));
        var reissued=appoint();assertEquals(id,reissued.get("id"));
        assertThrows(IllegalStateException.class,()->call(committee,"workflowAppointmentDecision",oldRequest));
        assertEquals("PENDING",appointments.findById(id).orElseThrow().getState());
        var currentRequest=Map.<String,Object>of("recordId",id,"expectedVersion",reissued.get("version"),"decision","ACCEPTED");
        var accepted=call(committee,"workflowAppointmentDecision",currentRequest);
        assertEquals("ACCEPTED",accepted.get("state"));
        assertEquals(accepted,call(committee,"workflowAppointmentDecision",currentRequest));
        assertThrows(IllegalStateException.class,()->call(committee,"workflowAppointmentDecision",oldRequest));
        assertEquals(1,inbox(admin).stream().filter(n->"COMMITTEE_RECEIPT".equals(n.get("kind"))).count());
    }

    @Test void failedMessagePublicationRollsBackWorkflowAndClearance() {
        accept();var payload=draft();String id=(String)payload.get("requestId");
        doThrow(new IllegalStateException("合成消息存储故障")).when(center).publishAuthorizedBusiness(eq("lawfirm"),anyString(),eq(applicant),anyList(),isNull(),anyString(),anyString(),anyString(),anyString(),anyString(),anyMap());
        assertThrows(IllegalStateException.class,()->call(applicant,"workflowSubmit",payload));
        assertFalse(records.existsById(id));assertTrue(inbox(lawyer).isEmpty());
    }

    @Test void duplicateConcurrentSubmitClearanceAndReviewDeliverOnlyOnce() throws Exception {
        accept();var p=draft();List<Map<String,Object>> submitted=parallel(()->call(applicant,"workflowSubmit",p));
        assertEquals(submitted.get(0).get("id"),submitted.get(1).get("id"));String id=(String)submitted.get(0).get("id");
        assertEquals(1,records.findByFirmIdOrderByCreatedAtDesc(firm).size());assertEquals(1,inbox(lawyer).size());
        parallel(()->call(lawyer,"workflowClearance",Map.of("recordId",id,"decision","APPROVED","comment","同一确认")));
        parallel(()->call(committee,"workflowReview",Map.of("recordId",id,"decision","APPROVED","comment","同一终审")));
        assertEquals("APPROVED",records.findById(id).orElseThrow().getStatus());assertEquals(2,inbox(applicant).size());
        p.put("title","变更后的另一个申请");assertThrows(IllegalArgumentException.class,()->call(applicant,"workflowSubmit",p));
    }
    @Test void automaticScanUsesOnlyExplicitSameFirmWorkflowAndPersonalSummaries() {
        accept();var first=draft();first.put("related",List.of());first.put("leadId",lawyer);
        first.put("title","仅原承办律师可见的合成旧案名称");
        call(lawyer,"workflowSubmit",first);
        var next=draft();next.put("related",List.of());next.put("clientName","合成乙方");next.put("counterpartyName","合成甲方");
        var result=call(applicant,"workflowSubmit",next);
        assertEquals("PENDING_LAWYER_CLEARANCE",result.get("status"));assertEquals(lawyer,clearances(result).get(0).get("targetId"));
        assertFalse(clearances(result).get(0).get("summary").toString().contains(first.get("title").toString()));
        assertFalse(clearances(result).get(0).get("summary").toString().contains("合成甲方"));
        var committeeView=call(committee,"workflowDetail",Map.of("recordId",result.get("id")));
        assertFalse(clearances(committeeView).get(0).get("summary").toString().contains(first.get("title").toString()));
        var personal=call(lawyer,"workflowDetail",Map.of("recordId",result.get("id")));
        assertEquals(Map.of("title","合成新案","clientName","合成乙方","counterpartyName","合成甲方"),personal.get("consultationContext"));
        assertTrue(clearances(personal).get(0).get("summary").toString().contains(first.get("title").toString()));
        assertTrue(clearances(personal).get(0).get("summary").toString().contains("命中主体"));
        var nextFirm=draft();nextFirm.put("leadId",outsider);
        assertThrows(IllegalArgumentException.class,()->call(applicant,"workflowSubmit",nextFirm));
    }
    @Test void firstScopeCreationAndDifferentApplicantsAndCommitteesSerializeConflictScanning() throws Exception {
        accept();var secondAppointment=call(admin,"workflowAppoint",Map.of("userId",admin));
        call(admin,"workflowAppointmentDecision",Map.of("recordId",secondAppointment.get("id"),"expectedVersion",secondAppointment.get("version"),"decision","ACCEPTED"));
        var first=draft();first.put("related",List.of());
        var second=draft();second.put("related",List.of());second.put("leadId",lawyer);second.put("committeeId",admin);second.put("clientName","合成乙方");second.put("counterpartyName","合成甲方");
        CountDownLatch firstLookups=new CountDownLatch(2);
        java.util.concurrent.atomic.AtomicInteger calls=new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation->{
            Object found=scopes.findById(firm).isPresent();
            if(calls.incrementAndGet()<=2){assertEquals(false,found);firstLookups.countDown();assertTrue(firstLookups.await(10,TimeUnit.SECONDS));}
            return found;
        }).when(scopes).existsById(firm);
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try {
            var a=pool.submit(()->call(applicant,"workflowSubmit",first));var b=pool.submit(()->call(lawyer,"workflowSubmit",second));
            var results=List.of(a.get(30,TimeUnit.SECONDS),b.get(30,TimeUnit.SECONDS));
            assertEquals(2,records.findByFirmIdOrderByCreatedAtDesc(firm).size());
            assertTrue(scopes.findById(firm).isPresent());
            assertEquals(1,results.stream().filter(r->"PENDING_LAWYER_CLEARANCE".equals(r.get("status"))).count());
        } finally {pool.shutdownNow();}
    }
    private List<Map<String,Object>> parallel(Callable<Map<String,Object>> task)throws Exception {
        ExecutorService pool=Executors.newFixedThreadPool(2);CountDownLatch gate=new CountDownLatch(1);
        try {Callable<Map<String,Object>> start=()->{gate.await();return task.call();};var a=pool.submit(start);var b=pool.submit(start);gate.countDown();return List.of(a.get(30,TimeUnit.SECONDS),b.get(30,TimeUnit.SECONDS));}
        finally{pool.shutdownNow();}
    }
}
