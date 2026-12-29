// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.*;
import jakarta.persistence.Column;
import jakarta.persistence.EntityManager;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

import static com.checkba.service.ProjectDeletionRetention.KEPT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 删案卷不许再漏表（dev-board#3020）。
 *
 * 往每一张带项目编号的表里各放一行，真的删一次项目，再看谁还在。新增一张带项目编号的表而没有在
 * {@link ProjectService} 里删掉它，这里就红；确实要留的，写进 {@link ProjectDeletionRetention#KEPT} 并说明理由。
 * 没有项目编号的子表认不出来，靠 {@link #rowsThatOnlyPointAtSomethingInTheCaseGoToo()} 逐张写明。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-delete-coverage;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "storage.local.root-path=target/test-storage-delete-coverage"
})
@ActiveProfiles("desktop")
class ProjectDeleteCoverageTest {

    /** 由另一个 PR 加进清单（dev-board#484）。两个 PR 先后合并时都不红；那边合并后这一条可以去掉。 */
    private static final Set<String> HANDLED_ELSEWHERE = Set.of("MeetingRecording.projectId");

    @Autowired private ProjectService projectService;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactions;

    private final AtomicLong numbers = new AtomicLong(700_000);

    @Test
    void everyTableWithAProjectNumberIsEmptiedOrHasAReasonToStay() throws Exception {
        Long deleted = project();
        Long other = project();
        Map<String, Class<?>> columns = new TreeMap<>();
        for (var entity : em.getMetamodel().getEntities()) {
            for (var attribute : entity.getSingularAttributes()) {
                if (attribute.getName().toLowerCase().endsWith("projectid") && Set.of(Long.class, long.class).contains(attribute.getJavaType()))
                    columns.put(entity.getName() + "." + attribute.getName(), entity.getJavaType());
            }
        }
        assertTrue(columns.size() > 60, "只找到这些: " + columns.keySet());
        for (var column : columns.entrySet()) {
            String field = column.getKey().substring(column.getKey().indexOf('.') + 1);
            row(column.getValue(), Map.of(field, deleted));
            row(column.getValue(), Map.of(field, other));
        }

        projectService.deleteProject(deleted);

        Set<String> left = new TreeSet<>();
        Set<String> takenFromTheOtherCase = new TreeSet<>();
        for (String column : columns.keySet()) {
            if (count(column, deleted) > 0) left.add(column);
            if (count(column, other) != 1) takenFromTheOtherCase.add(column);
        }
        assertEquals(Set.of(), takenFromTheOtherCase, "别的项目的行也被删了");
        Set<String> missed = new TreeSet<>(left);
        missed.removeAll(KEPT.keySet());
        missed.removeAll(HANDLED_ELSEWHERE);
        assertEquals(Set.of(), missed, "删项目后这些表还有它的行。属于案卷内容就加进 ProjectService 的清单，要留就在 ProjectDeletionRetention 写明理由");
        Set<String> stale = new TreeSet<>(KEPT.keySet());
        stale.removeAll(left);
        assertEquals(Set.of(), stale, "KEPT 里这些已经会被删掉（或没有这个字段了），把它们去掉");
    }

    /** 这些表没有项目编号，只指向案卷里的另一行。 */
    @Test
    void rowsThatOnlyPointAtSomethingInTheCaseGoToo() throws Exception {
        Long deleted = project();
        Long other = project();
        Map<Object, String> gone = new LinkedHashMap<>();
        Map<Object, String> kept = new LinkedHashMap<>();
        contents(deleted, gone);
        contents(other, kept);
        // 改成对自己所有案件生效的规则与记忆，是本人的，不跟着案卷走。
        kept.put(row(HarnessEvolutionEntry.class, Map.of("projectId", deleted, "scope", "user")), "HarnessEvolutionEntry");
        kept.put(row(MemoryEntry.class, Map.of("projectId", deleted, "scope", "user")), "MemoryEntry");

        projectService.deleteProject(deleted);

        List<String> left = new ArrayList<>();
        for (var e : gone.entrySet()) if (exists(e.getKey())) left.add(e.getValue());
        assertEquals(List.of(), left, "删项目后还在");
        List<String> lost = new ArrayList<>();
        for (var e : kept.entrySet()) if (!exists(e.getKey())) lost.add(e.getValue());
        assertEquals(List.of(), lost, "不该删的被删了");
    }

    private void contents(Long pid, Map<Object, String> rows) throws Exception {
        Object file = row(ProjectFile.class, Map.of("projectId", pid));
        String conversation = "conversation-" + pid;
        Object message = row(ProjectAiMessage.class, Map.of("projectId", pid, "conversationId", conversation));
        Object tag = row(Tag.class, Map.of("projectId", pid));
        Object extraction = row(ExtractionRun.class, Map.of("projectId", pid));
        Object document = row(PluginDoc.class, Map.of("projectId", pid));
        Object assignment = row(AssistantAssignment.class, Map.of("projectId", pid));
        Object review = row(ProjectFileReview.class, Map.of("projectId", pid));
        Object space = row(MemoryDocumentSpace.class, Map.of("scope", "project", "ownerKey", String.valueOf(pid)));
        for (Object parent : List.of(file, message, tag, extraction, document, assignment, review, space))
            rows.put(parent, parent.getClass().getSimpleName());
        add(rows, ProjectAiMessageAttachment.class, Map.of("messageId", id(message)));
        add(rows, AgentTodoList.class, Map.of("conversationId", conversation));
        add(rows, ConversationSummary.class, Map.of("conversationId", conversation));
        add(rows, FileTag.class, Map.of("fileId", id(file)));
        add(rows, FileTag.class, Map.of("tagId", id(tag)));
        add(rows, FileVariable.class, Map.of("fileId", id(file)));
        add(rows, ProjectFileTextCache.class, Map.of("fileId", id(file)));
        add(rows, ExtractionFile.class, Map.of("runId", id(extraction)));
        add(rows, ExtractionRunColumn.class, Map.of("runId", id(extraction)));
        add(rows, ExtractionRunUsage.class, Map.of("runId", id(extraction)));
        add(rows, PluginDocEntry.class, Map.of("docId", id(document)));
        add(rows, AssistantAssignmentSeenFile.class, Map.of("assignmentId", id(assignment)));
        add(rows, ProjectFileReviewComment.class, Map.of("reviewId", id(review)));
        add(rows, MemoryDocument.class, Map.of("spaceId", id(space)));
        add(rows, MemoryEntry.class, Map.of("projectId", pid, "scope", "file"));
        add(rows, HarnessEvolutionEntry.class, Map.of("projectId", pid, "scope", "project"));
    }

    private void add(Map<Object, String> rows, Class<?> type, Map<String, Object> values) throws Exception {
        rows.put(row(type, values), type.getSimpleName());
    }

    private Long project() throws Exception {
        return (Long) id(row(Project.class, Map.of("name", "Synthetic case", "projectType", "GENERAL")));
    }

    /** 一行合成数据：给定的字段照给，其余只填必填的。 */
    private Object row(Class<?> type, Map<String, Object> values) throws Exception {
        var constructor = type.getDeclaredConstructor();
        constructor.setAccessible(true);
        Object row = constructor.newInstance();
        Set<String> unknown = new TreeSet<>(values.keySet());
        for (Class<?> level = type; level != Object.class; level = level.getSuperclass()) {
            for (Field field : level.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                if (values.containsKey(field.getName())) {
                    field.set(row, values.get(field.getName()));
                    unknown.remove(field.getName());
                    continue;
                }
                Column column = field.getAnnotation(Column.class);
                boolean ownId = field.isAnnotationPresent(Id.class) && !field.isAnnotationPresent(GeneratedValue.class);
                boolean required = ownId || column != null && (!column.nullable() || column.unique());
                if (required && field.get(row) == null) field.set(row, synthetic(field, column));
            }
        }
        assertEquals(Set.of(), unknown, type.getSimpleName() + " 没有这些字段");
        try {
            new TransactionTemplate(transactions).executeWithoutResult(status -> em.persist(row));
        } catch (RuntimeException e) {
            throw new AssertionError("放不进一行合成数据，请让 synthetic() 认识它的必填字段: " + type.getSimpleName(), e);
        }
        return row;
    }

    private Object synthetic(Field field, Column column) {
        Class<?> type = field.getType();
        long number = numbers.incrementAndGet();
        if (type == String.class) {
            String text = "s" + number;
            int length = column == null ? 255 : column.length();
            return text.length() <= length ? text : text.substring(text.length() - length);
        }
        if (type == Long.class) return number;
        if (type == Integer.class) return 1;
        if (type == Double.class) return 1d;
        if (type == Boolean.class) return false;
        if (type == BigDecimal.class) return BigDecimal.ONE;
        if (type == LocalDateTime.class) return LocalDateTime.now();
        if (type == LocalDate.class) return LocalDate.now();
        if (type == Instant.class) return Instant.now();
        if (type == byte[].class) return new byte[]{1};
        if (type.isEnum()) return type.getEnumConstants()[0];
        throw new AssertionError("synthetic() 不认识 " + field);
    }

    private Object id(Object row) { return em.getEntityManagerFactory().getPersistenceUnitUtil().getIdentifier(row); }

    private boolean exists(Object row) {
        return Boolean.TRUE.equals(new TransactionTemplate(transactions).execute(status -> em.find(row.getClass(), id(row)) != null));
    }

    private long count(String column, Long projectId) {
        int dot = column.indexOf('.');
        return em.createQuery("select count(e) from " + column.substring(0, dot) + " e where e." + column.substring(dot + 1) + " = :pid", Long.class)
                .setParameter("pid", projectId).getSingleResult();
    }
}
