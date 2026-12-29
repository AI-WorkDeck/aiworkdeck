// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.MeetingRecording;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import java.util.Map;

/** Both mapped classes are unchanged from bfc1df2f2 (before PR A). Create the actual old tables,
 * seed synthetic data, close the database, then let the new JPA application upgrade it. */
final class MeetingOriginalOldSchema {
    static void create(String url, String driver, String dialect, String user) {
        var registry = new StandardServiceRegistryBuilder().applySettings(Map.of(
                "hibernate.connection.url", url, "hibernate.connection.driver_class", driver,
                "hibernate.connection.username", user, "hibernate.connection.password", "",
                "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy",
                "hibernate.dialect", dialect, "hibernate.hbm2ddl.auto", "create")).build();
        try (var factory = new MetadataSources(registry).addAnnotatedClass(Project.class)
                .addAnnotatedClass(MeetingRecording.class).buildMetadata().buildSessionFactory();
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
    }
}
