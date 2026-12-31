// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.lawfirm;

import com.checkba.model.entity.User;
import com.checkba.model.entity.lawfirm.*;
import com.checkba.repository.lawfirm.*;
import com.checkba.service.LangText;
import com.checkba.service.messagecenter.MessageCenterService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** Cloud authority for explicitly submitted conflicts. No legacy table, local project or financial data access. */
@Service @RequiredArgsConstructor
public class LawFirmWorkflowService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    private final LawFirmAuthority authority;
    private final LawFirmCommitteeAppointmentRepository appointments;
    private final LawFirmWorkflowRepository workflows;
    private final LawFirmWorkflowClearanceRepository clearances;
    private final LawFirmWorkflowScopeRepository scopes;
    private final LawFirmConflictEngine engine;
    private final MessageCenterService notices;
    private final EntityManager entities;
    private final PlatformTransactionManager transactionManager;
    private final LawFirmCloudClientService cloudClients;
    public static final Set<String> ACTIONS=Set.of("workflowOverview","workflowLookup","workflowAppoint","workflowAppointmentDecision",
            "workflowSubmit","workflowDetail","workflowClearance","workflowReview","workflowReassign","workflowWithdraw");
    private static final Set<String> PENDING=Set.of("PENDING_LAWYER_CLEARANCE","PENDING_COMMITTEE_REVIEW");

    public Map<String,Object> execute(Long userId,String action,Map<String,Object> raw) {
        try { return executeChecked(userId,action,raw); }
        catch(LawFirmAuthority.AccessDenied denied) {
            // 跨所或无权的利冲操作：记「权限拒绝」（同人同资源 10 分钟一条）
            if(firmAudit!=null) firmAudit.recordDenied(userId,"conflict-workflow:"+action,"not_permitted");
            throw denied;
        }
    }

    private Map<String,Object> executeChecked(Long userId,String action,Map<String,Object> raw) {
        // One firm scope lock precedes user/record locks for every workflow mutation, including batch reassignment.
        boolean workflowMutation=Set.of("workflowSubmit","workflowClearance","workflowReview","workflowReassign","workflowWithdraw").contains(action);
        LawFirmAuthority.Member me=authority.current(userId);
        TransactionTemplate transaction=new TransactionTemplate(transactionManager);
        if(workflowMutation) {
            ensureScope(me.firmId());
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        }
        return transaction.execute(status->{
            if(workflowMutation) scopes.lockByFirmId(me.firmId()).orElseThrow(LawFirmAuthority::denied);
            return executeTransaction(me,action,raw);
        });
    }

    private Map<String,Object> executeTransaction(LawFirmAuthority.Member me,String action,Map<String,Object> raw) {
        Map<String,Object> p=raw==null?Map.of():raw;
        return switch(action) {
            case "workflowOverview" -> overview(me);
            case "workflowLookup" -> Map.of("member",authority.lookup(me.userId(),text(p,"identifier",254,true)));
            case "workflowAppoint" -> appoint(me,p);
            case "workflowAppointmentDecision" -> appointmentDecision(me,p);
            case "workflowSubmit" -> submit(me,p);
            case "workflowDetail" -> view(requireWorkflow(me,uuid(p,"recordId"),false),me);
            case "workflowClearance" -> decideClearance(me,p);
            case "workflowReview" -> review(me,p);
            case "workflowReassign" -> reassign(me,p);
            case "workflowWithdraw" -> withdraw(me,p);
            default -> throw new IllegalArgumentException(LangText.of("不支持的云端利冲操作", "Unsupported cloud conflict check action"));
        };
    }

    private void ensureScope(String firm) {
        TransactionTemplate create=new TransactionTemplate(transactionManager);
        create.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            create.executeWithoutResult(status->{
                if(!scopes.existsById(firm)) {var row=new LawFirmWorkflowScope();row.setFirmId(firm);scopes.saveAndFlush(row);}
            });
        } catch(org.springframework.dao.DataIntegrityViolationException concurrentCreate) {
            // The failed insert transaction has rolled back. Re-read in a clean transaction, never continue it.
            if(!Boolean.TRUE.equals(create.execute(status->scopes.existsById(firm)))) throw concurrentCreate;
        }
    }

    private Map<String,Object> overview(LawFirmAuthority.Member me) {
        var all=workflows.findByFirmIdOrderByCreatedAtDesc(me.firmId());
        List<Map<String,Object>> committee=new ArrayList<>();List<Long> accepted=new ArrayList<>();
        for (LawFirmCommitteeAppointment a:appointments.findByFirmId(me.firmId())) {
            if (!me.firmAdmin() && !Objects.equals(a.getUserId(),me.userId()) && !"ACCEPTED".equals(a.getState())) continue;
            try {
                var row=new LinkedHashMap<>(appointmentView(a,authority.requireMember(me.userId(),a.getUserId())));
                if(me.firmAdmin()) row.put("pendingCount",all.stream().filter(w->PENDING.contains(w.getStatus())&&Objects.equals(w.getCommitteeId(),a.getUserId())).count());
                committee.add(row);if("ACCEPTED".equals(a.getState())) accepted.add(a.getUserId());
            }
            catch (IllegalArgumentException revoked) { /* A departed member is no longer selectable. */ }
        }
        List<Map<String,Object>> records=new ArrayList<>();
        for(LawFirmWorkflow w:all) if (visible(w,me)) records.add(view(w,me));
        return Map.of("self",me,"committee",committee,"records",records,
                "capabilities",List.of("workflowReassign","workflowWithdraw"),
                "reassignmentQueue",me.firmAdmin()?all.stream().filter(w->PENDING.contains(w.getStatus())).map(w->assignmentView(w,me,accepted)).toList():List.of());
    }

    /** Administrators manage routing without acquiring access to the application's contents, participants or consultations. */
    private Map<String,Object> assignmentView(LawFirmWorkflow w,LawFirmAuthority.Member me,List<Long> accepted) {
        Set<Long> excluded=new HashSet<>(List.of(w.getApplicantId(),w.getLeadId(),w.getCommitteeId()));
        clearances.findByWorkflowId(w.getId()).forEach(c->excluded.add(c.getTargetId()));
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("id",w.getId());row.put("title",w.getTitle());row.put("status",w.getStatus());row.put("version",w.getVersion());
        row.put("committeeId",w.getCommitteeId());row.put("committeeName",displayName(me,w.getCommitteeId()));
        row.put("eligibleCommitteeIds",accepted.stream().filter(id->!excluded.contains(id)).toList());
        return row;
    }

    private Map<String,Object> reassign(LawFirmAuthority.Member me,Map<String,Object> p) {
        if(!me.firmAdmin()) throw LawFirmAuthority.denied();
        Long target=number(p,"committeeId");authority.requireMember(me.userId(),target);
        if(!(p.get("records") instanceof List<?> selected)||selected.isEmpty())
            throw new IllegalArgumentException(WorkflowText.get("selection"));
        Map<String,Long> versions=new TreeMap<>();List<Long> locks=new ArrayList<>(List.of(me.userId(),target));
        for(Object entry:selected) {
            if(!(entry instanceof Map<?,?> row)) throw new IllegalArgumentException(WorkflowText.get("selection"));
            String id=uuid(row,"recordId");
            if(versions.putIfAbsent(id,workflowVersion(row))!=null) throw new IllegalArgumentException(WorkflowText.get("selection"));
            var w=workflows.findById(id).orElseThrow(LawFirmAuthority::denied);
            if(!w.getFirmId().equals(me.firmId())) throw LawFirmAuthority.denied();
            locks.addAll(List.of(w.getApplicantId(),w.getLeadId(),w.getCommitteeId()));
            clearances.findByWorkflowId(id).forEach(c->locks.add(c.getTargetId()));
        }
        lockUsers(locks);entities.clear();requireAcceptedCommittee(me,target);
        List<LawFirmWorkflow> selectedWorkflows=new ArrayList<>();
        for(var entry:versions.entrySet()) {
            var w=workflows.lockById(entry.getKey()).orElseThrow(LawFirmAuthority::denied);
            if(!w.getFirmId().equals(me.firmId())) throw LawFirmAuthority.denied();
            var consulted=clearances.lockByWorkflowId(w.getId());
            if(w.getVersion()!=entry.getValue()||!PENDING.contains(w.getStatus())) throw workflowChanged();
            if(Objects.equals(target,w.getApplicantId())||Objects.equals(target,w.getLeadId())||Objects.equals(target,w.getCommitteeId())
                    ||consulted.stream().anyMatch(c->Objects.equals(c.getTargetId(),target)))
                throw new IllegalArgumentException(WorkflowText.get("ineligible"));
            selectedWorkflows.add(w);
        }
        for(var w:selectedWorkflows) {
            Long previous=w.getCommitteeId();
            notices.updateBusinessState("lawfirm",committeeNoticeKey(w),List.of(previous),"cancelled",WorkflowText.get("reassigned"));
            w.setCommitteeId(target);w.setCommitteeNoticeKey("workflow/"+w.getId()+"/committee/"+UUID.randomUUID());
            w.setUpdatedAt(Instant.now());workflows.saveAndFlush(w);
            if("PENDING_COMMITTEE_REVIEW".equals(w.getStatus())) notifyCommittee(w,me.userId());
            recordRecovery(me,w,"FIRM_WORKFLOW_REASSIGNED",previous,target);
        }
        return Map.of("reassigned",selectedWorkflows.size());
    }

    private Map<String,Object> withdraw(LawFirmAuthority.Member me,Map<String,Object> p) {
        var w=requireWorkflow(me,uuid(p,"recordId"),true);
        if(!Objects.equals(w.getApplicantId(),me.userId())) throw LawFirmAuthority.denied();
        if(w.getVersion()!=workflowVersion(p)||!PENDING.contains(w.getStatus())) throw workflowChanged();
        notices.updateBusinessState("lawfirm",committeeNoticeKey(w),List.of(w.getCommitteeId()),"cancelled",WorkflowText.get("withdrawn"));
        for(var c:clearances.findByWorkflowId(w.getId())) if("PENDING".equals(c.getDecision()))
            notices.updateBusinessState("lawfirm","workflow/"+w.getId()+"/clearance/"+c.getTargetId(),List.of(c.getTargetId()),"cancelled",WorkflowText.get("withdrawn"));
        w.setStatus("WITHDRAWN");w.setUpdatedAt(Instant.now());workflows.saveAndFlush(w);
        recordRecovery(me,w,"FIRM_WORKFLOW_WITHDRAWN",w.getCommitteeId(),null);
        return view(w,me);
    }

    private void recordRecovery(LawFirmAuthority.Member me,LawFirmWorkflow w,String action,Long from,Long to) {
        if(firmAudit!=null) firmAudit.record(com.checkba.service.audit.FirmAuditLog.event("MEMBERSHIP",action)
                .actor(me.userId()).firm(me.firmId()).at(w.getUpdatedAt()).target("CONFLICT_WORKFLOW",w.getId(),null)
                .detail("fromCommitteeId",from).detail("toCommitteeId",to).detail("fromReviewer",displayName(me,from))
                .detail("toReviewer",to==null?null:displayName(me,to)).detail("reviewWithdrawn",to==null));
    }

    private static long workflowVersion(Map<?,?> p) {
        try {long value=Long.parseLong(String.valueOf(p.get("expectedVersion")));if(value>=0)return value;}catch(NumberFormatException ignored){}
        throw workflowChanged();
    }
    private static IllegalStateException workflowChanged() { return new IllegalStateException(WorkflowText.get("changed")); }

    /** 律所审计日志（S20）：利冲委员指派与撤销是律所内的角色变更。 */
    private com.checkba.service.audit.FirmAuditLog firmAudit;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    void setFirmAudit(com.checkba.service.audit.FirmAuditLog firmAudit) { this.firmAudit=firmAudit; }

    private Map<String,Object> appoint(LawFirmAuthority.Member me,Map<String,Object> p) {
        if(!me.firmAdmin()) throw LawFirmAuthority.denied();
        Long target=number(p,"userId");
        var candidate=authority.requireMember(me.userId(),target);
        lockUsers(List.of(me.userId(),target)); // Same lock order as the notification adapter.
        var a=appointments.findByFirmIdAndUserId(me.firmId(),target).orElse(null);
        boolean revoke="REVOKE".equals(text(p,"decision",20,false));
        if(revoke && a==null) throw new IllegalArgumentException(LangText.of("委员指派不存在", "Committee appointment not found"));
        if(a!=null && ((!revoke && Set.of("PENDING","ACCEPTED").contains(a.getState())) || (revoke && "REVOKED".equals(a.getState()))))
            return appointmentView(a,candidate);
        if(revoke) notices.updateBusinessState("lawfirm","appointment/"+a.getId()+"/"+a.getVersion(),List.of(target),"cancelled");
        if(a==null) { a=new LawFirmCommitteeAppointment();a.setId(UUID.randomUUID().toString());a.setFirmId(me.firmId());a.setUserId(target); }
        a.setAppointedBy(me.userId());a.setState(revoke?"REVOKED":"PENDING");a.setUpdatedAt(Instant.now());
        appointments.saveAndFlush(a);
        if(firmAudit!=null) firmAudit.record(com.checkba.service.audit.FirmAuditLog.event("MEMBERSHIP",revoke?"FIRM_COMMITTEE_REVOKED":"FIRM_COMMITTEE_APPOINTED")
                .actor(me.userId()).targetUser(target));
        String event="appointment/"+a.getId()+"/"+a.getVersion();
        notify(me.userId(),List.of(target),event,"COMMITTEE_APPOINTMENT",revoke?LangText.of("利冲委员指派已撤销","Conflict committee appointment revoked"):LangText.of("请确认利冲委员指派","Please confirm conflict committee appointment"),
                revoke?LangText.of("你已不再具备该律所的利冲终审权限。","You no longer hold final conflict review authority for this law firm."):LangText.of("律所管理员邀请你担任利冲委员，请在律所管理中接受或拒绝。","The law firm administrator has invited you to serve on the conflict committee. Please accept or decline in Law Firm Management."),revoke?"CANCELLED":"PENDING",a.getId());
        return appointmentView(a,candidate);
    }

    private Map<String,Object> appointmentDecision(LawFirmAuthority.Member me,Map<String,Object> p) {
        var a=appointments.findById(uuid(p,"recordId")).orElseThrow(LawFirmAuthority::denied);
        if(!Objects.equals(a.getFirmId(),me.firmId()) || !Objects.equals(a.getUserId(),me.userId())) throw LawFirmAuthority.denied();
        lockUsers(List.of(me.userId(),a.getAppointedBy()));
        entities.clear();
        a=appointments.findByFirmIdAndUserId(me.firmId(),me.userId()).orElseThrow(LawFirmAuthority::denied);
        String decision=text(p,"decision",20,true);
        if(!Set.of("ACCEPTED","DECLINED").contains(decision)) throw new IllegalArgumentException(LangText.of("请选择接受或拒绝指派", "Please choose to accept or decline the appointment"));
        long expectedVersion=expectedVersion(p);
        // A successful decision advances exactly one version. Repeating that exact request remains idempotent.
        if(decision.equals(a.getState()) && expectedVersion==a.getVersion()-1) return appointmentView(a,me);
        if(expectedVersion!=a.getVersion()) throw new IllegalStateException(LangText.of("该委员指派版本已变更，请刷新后确认当前邀请", "This committee appointment version has changed; please refresh and confirm the current invitation"));
        if(!"PENDING".equals(a.getState())) throw new IllegalStateException(LangText.of("该委员指派已变更，请刷新", "This committee appointment has changed; please refresh"));
        String oldEvent="appointment/"+a.getId()+"/"+a.getVersion();
        a.setState(decision);a.setUpdatedAt(Instant.now());appointments.saveAndFlush(a);
        notices.updateBusinessState("lawfirm",oldEvent,List.of(me.userId()),"done");
        notify(me.userId(),List.of(a.getAppointedBy()),"appointment/"+a.getId()+"/decision/"+a.getVersion(),"COMMITTEE_RECEIPT",
                LangText.of("委员指派已有回复","Committee appointment response received"),me.name()+ ("ACCEPTED".equals(decision)?LangText.of("已接受利冲委员指派。"," accepted the conflict committee appointment."):LangText.of("已拒绝利冲委员指派。"," declined the conflict committee appointment.")),"COMPLETED",a.getId());
        return appointmentView(a,me);
    }

    private Map<String,Object> submit(LawFirmAuthority.Member me,Map<String,Object> p) {
        String id=uuid(p,"requestId");
        String title=text(p,"title",256,true),client=text(p,"clientName",256,true),counter=text(p,"counterpartyName",256,false);
        String practice=text(p,"practiceArea",64,false);
        Long lead=number(p,"leadId"),reviewer=number(p,"committeeId");
        authority.requireMember(me.userId(),lead); authority.requireMember(me.userId(),reviewer);
        if(Objects.equals(reviewer,me.userId()) || Objects.equals(reviewer,lead)) throw new IllegalArgumentException(LangText.of("申请人和主办律师不能终审自己的申请，请选择另一位委员", "The applicant and lead lawyer cannot review their own application; please select another committee member"));
        Map<Long,String> requested=new TreeMap<>();
        Map<Long,String> privateDetails=new HashMap<>();
        if(p.get("related") instanceof List<?> rows) {
            if(rows.size()>20) throw new IllegalArgumentException(LangText.of("一次最多向20位关联律师征询", "Up to 20 related lawyers can be consulted at once"));
            for(Object value:rows) {
                if(!(value instanceof Map<?,?> row)) throw new IllegalArgumentException(LangText.of("征询信息无效", "Invalid clearance consultation entry"));
                Long target=number(row,"userId");authority.requireMember(me.userId(),target);
                requested.put(target,text(row,"summary",2000,true));
            }
        }
        String hash=hash(List.of(title,client,counter,practice,lead,reviewer,requested));
        var old=workflows.findById(id).orElse(null);
        if(old!=null) {
            if(!Objects.equals(old.getApplicantId(),me.userId()) || !old.getFirmId().equals(me.firmId()) || !old.getRequestHash().equals(hash))
                throw new IllegalArgumentException(LangText.of("该发送编号已用于其他内容，请刷新后重试", "This request ID has already been used for different content; please refresh and try again"));
            return view(old,me);
        }
        // Conflict scan is restricted to new, explicitly submitted records in this exact firm.
        List<LawFirmWorkflow> previous=workflows.findByFirmIdOrderByCreatedAtDesc(me.firmId());
        var draft=projection(null,title,client,counter,practice,lead,me.userId());
        List<LawFirmMatterIntake> corpus=previous.stream().map(w -> projection(w,w.getTitle(),w.getClientName(),w.getCounterpartyName(),w.getPracticeArea(),w.getLeadId(),w.getApplicantId())).toList();
        // 律所开启了「客户管理」云端功能：一并检索全所客户与关联主体（含多层股权、实控人、配偶等关系）。
        // 命中只把关系链写进被征询律师本人的私密摘要，申请人看到的仍只是核查事项。
        if(cloudClients.enabledFor(me.firmId()) && p.get("clientPartyId") instanceof Number partyId) draft.setClientId(partyId.longValue());
        var check=cloudClients.enabledFor(me.firmId())
                ?engine.evaluateConflict(draft,corpus,List.of(),Map.of(),cloudClients.graphForFirm(me.firmId()))
                :engine.evaluateConflict(draft,corpus,List.of(),Map.of());
        for(var hit:check.getHits()) if(hit.getHandlerUserId()!=null) {
            Long target=hit.getHandlerUserId();authority.requireMember(me.userId(),target);
            String rule=Objects.toString(hit.getRuleTitle(),"");
            requested.merge(target,"系统发现该律师承办案件存在关联；核查事项："+rule,(a,b)->clip(a+"\n"+b,4000));
            String detail="本人关联案件："+Objects.toString(hit.getMatchedMatterTitle(),"")+"；命中主体："+Objects.toString(hit.getMatchedPartyName(),"")+"；核查事项："+rule
                    +(hit.getRelationPath()==null?"":"；关系链："+hit.getRelationPath());
            privateDetails.merge(target,clip(detail,4000),(a,b)->clip(a+"\n"+b,4000));
        }
        if(requested.size()>20) throw new IllegalArgumentException(LangText.of("关联律师超过20位，请先由律所管理员分批核查", "More than 20 related lawyers found; please have the firm administrator review in batches"));
        if(requested.containsKey(reviewer)) throw new IllegalArgumentException(LangText.of("所选委员同时是本次被征询律师，请改由未涉及本次征询的委员终审", "The selected committee member is also a consulted lawyer in this request; please choose a committee member not involved in this consultation"));
        List<Long> locks=new ArrayList<>(requested.keySet());locks.addAll(List.of(me.userId(),lead,reviewer));lockUsers(locks);
        old=workflows.findById(id).orElse(null);
        if(old!=null) {
            if(!Objects.equals(old.getApplicantId(),me.userId())||!old.getFirmId().equals(me.firmId())||!old.getRequestHash().equals(hash))throw new IllegalArgumentException(LangText.of("发送编号已用于其他内容", "Request ID has already been used for different content"));
            return view(old,me);
        }
        requireAcceptedCommittee(me,reviewer);
        LawFirmWorkflow w=new LawFirmWorkflow();w.setId(id);w.setFirmId(me.firmId());w.setApplicantId(me.userId());w.setLeadId(lead);w.setCommitteeId(reviewer);
        w.setTitle(title);w.setClientName(client);w.setCounterpartyName(counter);w.setPracticeArea(practice);w.setRequestHash(hash);
        w.setRisk(check.getRiskLevel());w.setStatus(requested.isEmpty()?"PENDING_COMMITTEE_REVIEW":"PENDING_LAWYER_CLEARANCE");w.setCreatedAt(Instant.now());w.setUpdatedAt(w.getCreatedAt());
        workflows.saveAndFlush(w);
        for(var entry:requested.entrySet()) {
            var c=new LawFirmWorkflowClearance();c.setId(UUID.randomUUID().toString());c.setWorkflowId(id);c.setTargetId(entry.getKey());c.setSummary(entry.getValue());c.setPrivateSummary(privateDetails.get(entry.getKey()));c.setDecision("PENDING");clearances.save(c);
            notify(me.userId(),List.of(c.getTargetId()),"workflow/"+id+"/clearance/"+c.getTargetId(),"CONFLICT_CLEARANCE",LangText.of("待你确认：","Pending your confirmation: ")+title,
                    "有一项关联案件利冲征询需要本人确认，请打开律所管理查看与你有关的摘要。","PENDING",id);
        }
        if(requested.isEmpty()) notifyCommittee(w,me.userId());
        return view(w,me);
    }

    /** Rejected and withdrawn applications stay on record but never became matters, so the scan skips both. */
    private LawFirmMatterIntake projection(LawFirmWorkflow w,String title,String client,String counter,String practice,Long lead,Long applicant) {
        return LawFirmMatterIntake.builder().title(title).clientName(client).counterpartyName(counter).practiceArea(practice)
                .leadLawyerUserId(lead).applicantUserId(applicant).status(w==null?"DRAFT":Set.of("REJECTED","WITHDRAWN").contains(w.getStatus())?"REJECTED_CONFLICT":"APPROVED_FILED").build();
    }

    private Map<String,Object> decideClearance(LawFirmAuthority.Member me,Map<String,Object> p) {
        LawFirmWorkflow w=requireWorkflow(me,uuid(p,"recordId"),true);
        String decision=text(p,"decision",24,true),comment=text(p,"comment",2000,true);
        if(!Set.of("APPROVED","APPROVED_WITH_WALL","REJECTED").contains(decision)) throw new IllegalArgumentException(LangText.of("征询决定无效", "Invalid clearance decision"));
        var all=clearances.findByWorkflowId(w.getId());
        var c=all.stream().filter(x->Objects.equals(x.getTargetId(),me.userId())).findFirst().orElseThrow(LawFirmAuthority::denied);
        if(!"PENDING".equals(c.getDecision())) {
            if(decision.equals(c.getDecision()) && Objects.equals(comment,c.getComment())) return view(w,me);
            throw new IllegalStateException(LangText.of("该征询已处理，请刷新查看", "This consultation has already been processed; please refresh"));
        }
        if("WITHDRAWN".equals(w.getStatus())) throw workflowChanged();
        if(!"PENDING_LAWYER_CLEARANCE".equals(w.getStatus())) throw new IllegalStateException(LangText.of("申请已结束或进入终审，不能继续放行", "This application has concluded or entered final review and cannot be cleared"));
        c.setDecision(decision);c.setComment(comment);c.setDecidedAt(Instant.now());clearances.saveAndFlush(c);
        notices.updateBusinessState("lawfirm","workflow/"+w.getId()+"/clearance/"+me.userId(),List.of(me.userId()),"done",LangText.of("已确认：","Confirmed: ")+w.getTitle());
        if("REJECTED".equals(decision)) {
            w.setStatus("REJECTED");
            for(var pending:all) if("PENDING".equals(pending.getDecision()))
                notices.updateBusinessState("lawfirm","workflow/"+w.getId()+"/clearance/"+pending.getTargetId(),List.of(pending.getTargetId()),"cancelled",LangText.of("已终止：","Closed: ")+w.getTitle());
        }
        else if(all.stream().allMatch(x->!"PENDING".equals(x.getDecision()))) {w.setStatus("PENDING_COMMITTEE_REVIEW");notifyCommittee(w,me.userId());}
        w.setUpdatedAt(Instant.now());workflows.saveAndFlush(w);
        notify(me.userId(),List.of(w.getApplicantId()),"workflow/"+w.getId()+"/receipt/"+me.userId(),"CLEARANCE_RECEIPT",LangText.of("关联律师已回复：","Related lawyer responded: ")+w.getTitle(),LangText.of("请在律所管理查看征询回复与当前状态。","Please check the consultation response and current status in Law Firm Management."),"COMPLETED",w.getId());
        return view(w,me);
    }

    private Map<String,Object> review(LawFirmAuthority.Member me,Map<String,Object> p) {
        var current=workflows.findById(uuid(p,"recordId")).orElseThrow(LawFirmAuthority::denied);
        if(!current.getFirmId().equals(me.firmId())) throw LawFirmAuthority.denied();
        // Only a current committee member may have lost this review to reassignment. Everyone else gets the same answer as for a missing record.
        if(!visible(current,me)) throw accepted(me.firmId(),me.userId())?LawFirmAuthority.denied(WorkflowText.get("changed")):LawFirmAuthority.denied();
        LawFirmWorkflow w=requireWorkflow(me,uuid(p,"recordId"),true);
        if(!Objects.equals(w.getCommitteeId(),me.userId()) || Objects.equals(w.getApplicantId(),me.userId()) || Objects.equals(w.getLeadId(),me.userId())) throw LawFirmAuthority.denied();
        requireAcceptedCommittee(me,me.userId());
        Long expected=p.containsKey("expectedVersion")?workflowVersion(p):null; // Released plugins send none.
        if("WITHDRAWN".equals(w.getStatus())) throw workflowChanged();
        String decision=text(p,"decision",20,true),comment=text(p,"comment",2000,true);
        if(!Set.of("APPROVED","REJECTED").contains(decision)) throw new IllegalArgumentException(LangText.of("终审决定无效", "Invalid final review decision"));
        if(Set.of("APPROVED","REJECTED").contains(w.getStatus())) {
            // The decision advanced exactly one version, so only that request may be a resend after a lost reply.
            if(decision.equals(w.getStatus()) && Objects.equals(comment,w.getDecisionComment()) && (expected==null || expected==w.getVersion()-1)) return view(w,me);
            if(expected!=null) throw workflowChanged();
            throw new IllegalStateException(LangText.of("该申请已终结，请刷新查看", "This application has already concluded; please refresh"));
        }
        if(expected!=null&&w.getVersion()!=expected) throw workflowChanged();
        if(!"PENDING_COMMITTEE_REVIEW".equals(w.getStatus())) throw new IllegalStateException(LangText.of("关联律师尚未全部放行", "Not all related lawyers have granted clearance yet"));
        w.setStatus(decision);w.setDecisionComment(comment);w.setUpdatedAt(Instant.now());workflows.saveAndFlush(w);
        notices.updateBusinessState("lawfirm",committeeNoticeKey(w),List.of(me.userId()),"done",LangText.of("已终审：","Reviewed: ")+w.getTitle());
        notify(me.userId(),new ArrayList<>(new LinkedHashSet<>(List.of(w.getApplicantId(),w.getLeadId()))),"workflow/"+w.getId()+"/review","COMMITTEE_RESULT",
                LangText.of("利冲终审已有结论：","Conflict final review completed: ")+w.getTitle(),"APPROVED".equals(decision)?LangText.of("指定委员已终审通过。该结果不代表已在本机创建项目。","The designated committee member has approved the review. This does not automatically create a local project."):LangText.of("指定委员已终审拒绝，请查看意见。","The designated committee member has rejected the review. Please check the comments."),"COMPLETED",w.getId());
        return view(w,me);
    }

    private void notifyCommittee(LawFirmWorkflow w,Long actor) {
        authority.requireMember(actor,w.getCommitteeId());
        notify(actor,List.of(w.getCommitteeId()),committeeNoticeKey(w),"COMMITTEE_REVIEW",LangText.of("待你终审：","Pending your final review: ")+w.getTitle(),LangText.of("关联律师征询已完成，请在律所管理核查并亲自作出决定。","Related lawyer consultations are complete. Please review and make your decision in Law Firm Management."),"PENDING",w.getId());
    }
    private String committeeNoticeKey(LawFirmWorkflow w) {return w.getCommitteeNoticeKey()==null?"workflow/"+w.getId()+"/committee":w.getCommitteeNoticeKey();}
    private void notify(Long actor,List<Long> recipients,String key,String kind,String title,String body,String state,String record) {
        for(Long recipient:recipients) authority.requireMember(actor,recipient);
        String notificationState="PENDING".equals(state)?"pending":"CANCELLED".equals(state)?"cancelled":"done";
        notices.publishAuthorizedBusiness("lawfirm",LangText.of("律所利冲","Law Firm Conflict Check"),actor,recipients,null,key,kind,clip(title,256),body,notificationState,
                Map.of("kind","plugin","pluginId","lawfirm-management","view","conflicts","recordId",record));
    }
    private void requireAcceptedCommittee(LawFirmAuthority.Member me,Long user) {
        authority.requireMember(me.userId(),user);
        if(!appointments.findByFirmIdAndUserId(me.firmId(),user).map(a->"ACCEPTED".equals(a.getState())).orElse(false))
            throw new IllegalArgumentException(LangText.of("该委员尚未接受指派或指派已撤销，请刷新选择", "This committee member has not accepted the appointment or it was revoked; please refresh and select again"));
    }
    private boolean accepted(String firm,Long user) { return appointments.findByFirmId(firm).stream().anyMatch(a->Objects.equals(a.getUserId(),user)&&"ACCEPTED".equals(a.getState())); }
    private LawFirmWorkflow requireWorkflow(LawFirmAuthority.Member me,String id,boolean lock) {
        if(lock) {
            var initial=workflows.findById(id).orElseThrow(LawFirmAuthority::denied);
            if(!initial.getFirmId().equals(me.firmId())||!visible(initial,me))throw LawFirmAuthority.denied();
            List<Long> ids=new ArrayList<>(List.of(me.userId(),initial.getApplicantId(),initial.getLeadId(),initial.getCommitteeId()));
            clearances.findByWorkflowId(id).forEach(c->ids.add(c.getTargetId()));lockUsers(ids);
            entities.clear(); // Reload workflow and clearance state after waiting for the common user locks.
        }
        var w=(lock?workflows.lockById(id):workflows.findById(id)).orElseThrow(LawFirmAuthority::denied);
        // Locking read first: these managed rows are what every later clearance query in this transaction resolves to.
        // A plain re-read here could be answered from the result H2 remembered before the wait for the locks above.
        if(lock) clearances.lockByWorkflowId(id);
        if(!w.getFirmId().equals(me.firmId()) || !visible(w,me)) throw LawFirmAuthority.denied();
        return w;
    }
    private boolean visible(LawFirmWorkflow w,LawFirmAuthority.Member me) {
        if(!w.getFirmId().equals(me.firmId())) return false;
        return Objects.equals(w.getApplicantId(),me.userId()) || Objects.equals(w.getLeadId(),me.userId())
                || (Objects.equals(w.getCommitteeId(),me.userId()) && accepted(me.firmId(),me.userId()))
                || clearances.findByWorkflowId(w.getId()).stream().anyMatch(c->Objects.equals(c.getTargetId(),me.userId()));
    }
    private Map<String,Object> view(LawFirmWorkflow w,LawFirmAuthority.Member me) {
        boolean full=Objects.equals(w.getApplicantId(),me.userId())||Objects.equals(w.getLeadId(),me.userId())
                ||(Objects.equals(w.getCommitteeId(),me.userId())&&accepted(me.firmId(),me.userId()));
        Map<String,Object> out=new LinkedHashMap<>();out.put("id",w.getId());out.put("title",w.getTitle());out.put("status",w.getStatus());out.put("risk",w.getRisk());out.put("version",w.getVersion());
        out.put("applicantId",w.getApplicantId());out.put("leadId",w.getLeadId());out.put("committeeId",w.getCommitteeId());
        if(full){out.put("clientName",w.getClientName());out.put("counterpartyName",w.getCounterpartyName());out.put("decisionComment",w.getDecisionComment());out.put("practiceArea",w.getPracticeArea());out.put("leadName",displayName(me,w.getLeadId()));}
        var relevantClearances=clearances.findByWorkflowId(w.getId());
        if(relevantClearances.stream().anyMatch(c->Objects.equals(c.getTargetId(),me.userId())))
            out.put("consultationContext",Map.of("title",w.getTitle(),"clientName",w.getClientName(),"counterpartyName",Objects.toString(w.getCounterpartyName(),"")));
        out.put("clearances",relevantClearances.stream().filter(c->full||Objects.equals(c.getTargetId(),me.userId())).map(c->{
            Map<String,Object> row=new LinkedHashMap<>();row.put("targetId",c.getTargetId());row.put("targetName",displayName(me,c.getTargetId()));
            row.put("summary",c.getSummary()+(Objects.equals(c.getTargetId(),me.userId())&&c.getPrivateSummary()!=null?"\n"+c.getPrivateSummary():""));
            row.put("decision",c.getDecision());row.put("comment",c.getComment());return row;
        }).toList());
        out.put("canReview",Objects.equals(w.getCommitteeId(),me.userId())&&accepted(me.firmId(),me.userId())&&"PENDING_COMMITTEE_REVIEW".equals(w.getStatus()));
        out.put("canWithdraw",Objects.equals(w.getApplicantId(),me.userId())&&PENDING.contains(w.getStatus()));
        return out;
    }
    /** Colleague name from the (request-cached) directory; null when it cannot be resolved, never an account id. */
    private String displayName(LawFirmAuthority.Member me,Long userId) {
        if(Objects.equals(me.userId(),userId)) return me.name();
        try { return authority.requireMember(me.userId(),userId).name(); } catch(RuntimeException unresolved) { return com.checkba.service.account.AccountNames.shown(accountNames,userId,null); }
    }
    private Map<String,Object> appointmentView(LawFirmCommitteeAppointment a,LawFirmAuthority.Member member) {
        return Map.of("id",a.getId(),"member",member,"state",a.getState(),"version",a.getVersion());
    }
    public boolean canAccess(Long userId,String eventKey) {
        try {
            var me=authority.current(userId);String[] parts=eventKey.split("/");
            if(parts.length<2)return false;
            if("appointment".equals(parts[0])) return appointments.findById(parts[1]).filter(a->a.getFirmId().equals(me.firmId())&&(Objects.equals(a.getUserId(),userId)||Objects.equals(a.getAppointedBy(),userId))).isPresent();
            return "workflow".equals(parts[0])&&workflows.findById(parts[1]).filter(w->visible(w,me)).isPresent();
        } catch(LawFirmAuthority.AccessDenied denied){return false;}
    }
    private void lockUsers(Collection<Long> ids) {for(Long id:new TreeSet<>(ids))if(entities.find(User.class,id,LockModeType.PESSIMISTIC_WRITE)==null)throw LawFirmAuthority.denied();}
    private static long expectedVersion(Map<String,Object> p) {try {long version=Long.parseLong(String.valueOf(p.get("expectedVersion")));if(version>=0)return version;}catch(NumberFormatException ignored){}throw new IllegalArgumentException(LangText.of("请刷新后确认当前委员邀请版本", "Please refresh and confirm the current committee invitation version"));}
    private static Long number(Map<?,?> p,String key) {Object v=p.get(key);try {long n=Long.parseLong(String.valueOf(v));if(n>0)return n;}catch(NumberFormatException ignored){}throw new IllegalArgumentException(LangText.of("请选择已核验的真实账户", "Please select a verified account"));}
    private static String uuid(Map<?,?> p,String key) {String v=text(p,key,36,true);try{return UUID.fromString(v).toString();}catch(IllegalArgumentException e){throw new IllegalArgumentException(LangText.of("记录编号无效", "Invalid record ID"));}}
    private static String text(Map<?,?> p,String key,int max,boolean required) {String v=p.get(key)==null?"":String.valueOf(p.get(key)).trim();if(v.length()>max||(required&&v.isBlank()))throw new IllegalArgumentException(LangText.of("请核对字段：", "Please check field: ")+key);return v;}
    private static String clip(String value,int n){return value.substring(0,Math.min(value.length(),n));}
    private static String hash(Object value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(value)));}catch(Exception e){throw new IllegalStateException(e);}}
}
