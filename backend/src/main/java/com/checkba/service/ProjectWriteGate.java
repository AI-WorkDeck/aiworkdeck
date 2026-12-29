// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.exception.ProjectDeletedException;
import jakarta.annotation.PostConstruct;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.service.spi.EventListenerRegistry;
import org.hibernate.event.spi.EventSource;
import org.hibernate.event.spi.EventType;
import org.hibernate.event.spi.PreInsertEvent;
import org.hibernate.event.spi.PreInsertEventListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 删案卷与同时进来的写入之间的闸（dev-board#3020）。
 *
 * <p>带 projectId 的表没有外键，删除扫过之后才提交的那一行会永远留下。所以每一笔新增了案卷内容的事务，
 * 在提交前到这里核对：案卷正在删或已删，整笔作罢；否则记为「正在提交」，删除等它提交完再动手，一起删掉。
 * 不加数据库锁，也不在闸里联网或写盘。
 *
 * <p>只管本进程、只看得见经 JPA 新增的行；看不见的由 {@link ProjectCleanupService} 之后几遍清扫兜底。
 * 按约定要保留的表（{@link ProjectDeletionRetention#KEPT}）不拦。
 */
@Component
public class ProjectWriteGate implements PreInsertEventListener {
    private static final long WAIT_MILLIS = 10_000;

    private final Map<Long, Thread> deleting = new HashMap<>();
    private final Set<Long> deleted = new HashSet<>();
    private final Map<Long, Integer> committing = new HashMap<>();
    /** 实体名 → projectId 在字段里的位置。 */
    private final Map<String, Integer> guarded = new HashMap<>();
    @Autowired
    private EntityManagerFactory entityManagers;

    @PostConstruct
    void listen() {
        SessionFactoryImplementor factory = entityManagers.unwrap(SessionFactoryImplementor.class);
        factory.getMappingMetamodel().forEachEntityDescriptor(entity -> {
            String[] fields = entity.getPropertyNames();
            for (int i = 0; i < fields.length; i++) {
                String name = entity.getMappedClass().getSimpleName() + "." + fields[i];
                if (fields[i].equals("projectId") && entity.getPropertyTypes()[i].getReturnedClass() == Long.class
                        && !ProjectDeletionRetention.KEPT.containsKey(name)) guarded.put(entity.getEntityName(), i);
            }
        });
        factory.getServiceRegistry().getService(EventListenerRegistry.class).appendListeners(EventType.PRE_INSERT, this);
    }

    @Override
    public boolean onPreInsert(PreInsertEvent event) {
        Integer field = guarded.get(event.getPersister().getEntityName());
        if (field == null || !(event.getState()[field] instanceof Long project)) return false;
        refuseIfGone(project);
        EventSource session = event.getSession();
        session.getActionQueue().registerProcess(before -> {
            enter(project);
            session.getActionQueue().registerProcess((committed, after) -> leave(project));
        });
        return false;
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
