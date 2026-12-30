// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.MeetingRecording;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import java.util.Map;

/** Reconstruct bfc1df2f2 schema: existing entities, without the tables and columns added since.
 * seed synthetic data, close the database, then let the new JPA application upgrade it. */
final class MeetingOriginalOldSchema {
    private static final java.util.Set<String> NEW_TABLES = java.util.Set.of(
            "com.checkba.model.entity.MeetingTranscriptOriginal",
            "com.checkba.model.entity.MeetingTranscriptAttempt",
            "com.checkba.model.entity.ProjectTranscriptVocabulary",
            "com.checkba.model.entity.ProjectTranscriptConsent");
    static void create(String url, String driver, String dialect, String user) throws Exception {
        var registry = new StandardServiceRegistryBuilder().applySettings(Map.of(
                "hibernate.connection.url", url, "hibernate.connection.driver_class", driver,
                "hibernate.connection.username", user, "hibernate.connection.password", "",
                "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy",
                "hibernate.dialect", dialect, "hibernate.hbm2ddl.auto", "create")).build();
        var sources = new MetadataSources(registry);
        var scan = new org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new org.springframework.core.type.filter.AnnotationTypeFilter(jakarta.persistence.Entity.class));
        int entityCount = 0;
        for (var bean : scan.findCandidateComponents("com.checkba")) {
            if (NEW_TABLES.contains(bean.getBeanClassName())) continue;
            try { sources.addAnnotatedClass(Class.forName(bean.getBeanClassName())); entityCount++; }
            catch (ClassNotFoundException e) { throw new IllegalStateException(e); }
        }
        if (entityCount < 20) throw new AssertionError("Expected the full old application entity set");
        try (var factory = sources.buildMetadata().buildSessionFactory();
             var session = factory.openSession()) {
            var tx = session.beginTransaction();
            var p = new Project(); p.setName("Legacy synthetic"); p.setProjectType("LITIGATION");
            p.setListedCompanyName("Synthetic A"); p.setTargetCompanyName("Synthetic B"); p.setUserId(1L);
            session.persist(p);
            var m = new MeetingRecording(); m.setProjectId(p.getId()); m.setCreatedBy(1L);
            m.setTitle("Legacy fixture"); m.setStatus("TRANSCRIBED");
            m.setTranscriptJson("[{\"speaker\":\"1\",\"start\":0,\"end\":1000,\"text\":\"致衡八十二万二千\"}]");
            session.persist(m); tx.commit();
        } finally { StandardServiceRegistryBuilder.destroy(registry); }
        try (var connection = java.sql.DriverManager.getConnection(url, user, ""); var sql = connection.createStatement()) {
            for (String column : java.util.List.of("row_version", "attempt_id", "transcript_attempt_id", "audio_kept_from_ai"))
                sql.execute("alter table meeting_recording drop column " + column);
            for (String column : java.util.List.of("transcript_sources", "transcript_recordings"))
                sql.execute("alter table project_file drop column " + column);
        }
    }
}
