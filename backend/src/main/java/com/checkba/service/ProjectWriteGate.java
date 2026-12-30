// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.config.DesktopMode;
import com.checkba.exception.ProjectDeletedException;
import com.checkba.model.entity.Project;
import com.checkba.service.ProjectOwnershipGuard.OwnerlessProjectException;
import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventSource;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PreInsertEvent;
import org.hibernate.event.spi.PreInsertEventListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 删案卷与同时进来的写入之间的闸（dev-board#3020）。
 *
 * <p>带 projectId 的表没有外键，删除扫过之后才提交的那一行会永远留下。所以每一笔新增了案卷内容的事务，
 * 在提交前到这里核对：案卷正在删或已删，整笔作罢；否则记为「正在提交」，删除等它提交完再动手，一起删掉。
 * 不加数据库锁，也不在闸里联网或写盘。
 *
 * <p>只管本进程、只看得见经 JPA 新增的行；看不见的由 {@link ProjectCleanupService} 之后几遍清扫兜底。
 * 按约定要保留的表（{@link ProjectDeletionRetention#KEPT}）删案卷时不拦：花费要在案卷删掉后照常结清，晚到的内容由清扫清空。
 *
 * <p>负责人已注销、还没有人接手的案卷（dev-board#2715）同样不收新行：新增时查一次，提交前再查一次；
 * 只有 {@link #WITHOUT_OWNER} 里的表例外，列进 KEPT 的也照拦。新加的表默认被拦。桌面端不拦。
 */
@Component
public class ProjectWriteGate implements PreInsertEventListener {
    private static final long WAIT_MILLIS = 10_000;

    /** 案卷没有负责人时仍收新行的表及理由（格式同 KEPT）。 */
    public static final Map<String, String> WITHOUT_OWNER = Map.ofEntries(
            Map.entry("ProjectAiMessage.projectId", "成员各自的 AI 对话，读案卷照常"),
            Map.entry("ConversationSummary.projectId", "同上，对话摘要"),
            Map.entry("AgentRunRecord.projectId", "同上，运行记录"),
            Map.entry("AgentInboxItem.projectId", "同上，运行中补充的话"),
            Map.entry("HarnessEvolutionEntry.projectId", "同上，运行评估"),
            Map.entry("ProjectMember.projectId", "管理成员，接手也要用"),
            Map.entry("ProjectInvitation.projectId", "管理成员，接手也要用"),
            Map.entry("HandDeletedFile.projectId", "清理文件时的登记"),
            Map.entry("WorkSession.projectId", "版本记录的工作段，清理文件也会开"),
            Map.entry("CollabEvent.projectId", "通知已发生的事"),
            Map.entry("DdNotification.projectId", "通知已发生的事"),
            Map.entry("MessageCenterNotice.projectId", "通知已发生的事"),
            Map.entry("TabularAuditEvent.projectId", "操作留痕"),
            Map.entry("ClientAgentEscalation.projectId", "客户仍可请律师处理，正在生成的回答转给律师"),
            Map.entry("TokenUsage.projectId", "已经发生的 AI 花费，漏记就对不上账"),
            Map.entry("ClientAgentSpend.projectId", "同上，客户当月的花费"),
            Map.entry("ClientAgentHold.projectId", "同上，花费的逐次依据"),
            Map.entry("LawFirmBill.projectId", "律所对已完成的工作照常出账"),
            Map.entry("LawFirmInvoice.projectId", "同上，发票申请"),
            Map.entry("LawFirmTimeEntry.projectId", "同上，工时"),
            Map.entry("LawFirmMatterIntake.projectId", "律所的立案登记，利益冲突检索要查"),
            Map.entry("FirmAuditEvent.projectId", "律所审计日志，谁接手、谁改了成员都要记"),
            Map.entry("UserActivityLog.projectId", "本人的工作时间记录"),
            Map.entry("UserFeedback.projectId", "本人提交的反馈"),
            Map.entry("WebFavorite.projectId", "本人的网页收藏"),
            Map.entry("DesktopAssistantCopyReceipt.projectId", "只有编号的回执，防止重复导入"),
            Map.entry("MobileCloudReceipt.projectId", "只有编号的回执，防止重复收件"),
            Map.entry("MobileCaptureRemoval.projectId", "崩溃恢复记录，防止误删文件"));

    private final Map<Long, Thread> deleting = new HashMap<>();
    private final Set<Long> deleted = new HashSet<>();
    private final Map<Long, Integer> committing = new HashMap<>();
    /** 实体名 → projectId 在字段里的位置。 */
    private final Map<String, Integer> guarded = new HashMap<>();
    private final Set<String> needsOwner = new HashSet<>();
    /** 案卷删掉后仍保留的（KEPT）：只查负责人，不参与删除的等待。 */
    private final Set<String> outlives = new HashSet<>();
    /** 每个会话在当前事务里已查过负责人的案卷，免得批量新增时逐行查。 */
    private final Map<EventSource, Set<Long>> checked = Collections.synchronizedMap(new WeakHashMap<>());
    @Autowired
    private EntityManagerFactory entityManagers;
    @Autowired
    private Environment environment;

    @PostConstruct
    void listen() {
        boolean desktop = DesktopMode.isDesktop(environment);
        SessionFactoryImplementor factory = entityManagers.unwrap(SessionFactoryImplementor.class);
        factory.getMappingMetamodel().forEachEntityDescriptor(entity -> {
            String[] fields = entity.getPropertyNames();
            for (int i = 0; i < fields.length; i++) {
                String name = entity.getMappedClass().getSimpleName() + "." + fields[i];
                if (fields[i].equals("projectId") && entity.getPropertyTypes()[i].getReturnedClass() == Long.class) {
                    guarded.put(entity.getEntityName(), i);
                    if (ProjectDeletionRetention.KEPT.containsKey(name)) outlives.add(entity.getEntityName());
                    if (!desktop && !WITHOUT_OWNER.containsKey(name)) needsOwner.add(entity.getEntityName());
                }
            }
        });
        factory.getServiceRegistry().getService(EventListenerRegistry.class).appendListeners(EventType.PRE_INSERT, this);
    }

    @Override
    public boolean onPreInsert(PreInsertEvent event) {
        String entity = event.getPersister().getEntityName();
        Integer field = guarded.get(entity);
        if (field == null || !(event.getState()[field] instanceof Long project)) return false;
        boolean outlivesProject = outlives.contains(entity);
        if (!outlivesProject) refuseIfGone(project);
        EventSource session = event.getSession();
        if (needsOwner.contains(entity)) requireOwner(session, project);
        if (outlivesProject) return false;
        session.getActionQueue().registerProcess(before -> {
            enter(project);
            session.getActionQueue().registerProcess((committed, after) -> leave(project));
        });
        return false;
    }

    private void requireOwner(EventSource session, Long project) {
        Set<Long> seen = checked.get(session);
        if (seen == null) {
            checked.put(session, seen = new HashSet<>());
            // 当场登记而不是等提交前：回滚也要清掉。
            session.getActionQueue().registerProcess((committed, after) -> checked.remove(session));
        }
        if (seen.contains(project)) return;
        refuseWithoutOwner(session, project);
        seen.add(project);
        session.getActionQueue().registerProcess(before -> refuseWithoutOwner(session, project));
    }

    /** 口径同 {@link com.checkba.repository.ProjectRepository#countWithoutOwner}：状态不是 ACTIVE，或负责人的账号已不在。走同一连接的原生查询：在 flush 途中不能再用会触发 flush 的 JPQL。案卷行不存在时不管。 */
    private static void refuseWithoutOwner(EventSource session, Long project) {
        boolean ownerless = session.doReturningWork(connection -> {
            try (var query = connection.prepareStatement("select p.owner_state, "
                    + "(select count(*) from app_users u where u.id = p.user_id) from project p where p.id = ?")) {
                query.setLong(1, project);
                try (var row = query.executeQuery()) {
                    if (!row.next()) return false;
                    String state = row.getString(1);
                    return state != null && !Project.OWNER_ACTIVE.equals(state) || row.getLong(2) == 0;
                }
            }
        });
        if (ownerless) throw new OwnerlessProjectException();
    }

    /** 在拿到案卷行锁之后、删任何东西之前调用。返回时没有别的写入还在提交，之后的都会被拒绝。 */
    synchronized void begin(long project) {
        deleting.put(project, Thread.currentThread());
        long deadline = System.currentTimeMillis() + WAIT_MILLIS;
        while (committing.containsKey(project)) {
            long left = deadline - System.currentTimeMillis();
            try {
                if (left > 0) {
                    wait(left);
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            deleting.remove(project);
            throw new IllegalStateException(LangText.of("还有内容正在保存，请稍后再删除", "Something is still being saved; please try deleting again shortly"));
        }
    }

    synchronized void end(long project, boolean gone) {
        if (gone) deleted.add(project);
        deleting.remove(project);
    }

    private synchronized void refuseIfGone(long project) {
        if (deleted.contains(project)) throw new ProjectDeletedException();
    }

    private synchronized void enter(long project) {
        Thread by = deleting.get(project);
        if (deleted.contains(project) || by != null && by != Thread.currentThread()) throw new ProjectDeletedException();
        committing.merge(project, 1, Integer::sum);
    }

    private synchronized void leave(long project) {
        committing.computeIfPresent(project, (id, n) -> n > 1 ? n - 1 : null);
        notifyAll();
    }
}
