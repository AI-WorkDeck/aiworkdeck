// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.MobileAssistantTurn;
import com.checkba.model.entity.ProjectAiMessage;
import org.hibernate.SessionFactory;
import org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import java.sql.DriverManager;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

/**
 * dev-board#3046: a database from before the AIGC columns starts with the new version, keeps its rows and leaves them
 * without a number. H2 always; PostgreSQL too when AIGC_UPGRADE_PG_URL names an empty test database (user and password in the URL).
 */
class AigcColumnsUpgradeTest {
    @Test void h2() throws Exception { upgrade("jdbc:h2:mem:aigc-upgrade;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"); }

    @Test void postgres() throws Exception {
        String url = System.getenv("AIGC_UPGRADE_PG_URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null, "AIGC_UPGRADE_PG_URL is not set");
        upgrade(url);
    }

    private static void upgrade(String url) throws Exception {
        start(url, "create").close();
        try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
            // back to the tables of 0.100.0
            sql.execute("ALTER TABLE mobile_assistant_turn DROP COLUMN aigc_produce_id");
            sql.execute("ALTER TABLE mobile_assistant_turn DROP COLUMN aigc_producer");
            sql.execute("ALTER TABLE project_ai_message DROP COLUMN aigc_label");
            sql.execute("INSERT INTO mobile_assistant_turn (user_id,conversation_id,request_id,question,answer,status,attempt_revision,sources_json,created_at)"
                    + " VALUES (1,'c','r-old','synthetic question','old answer','completed',1,'[]',CURRENT_TIMESTAMP)");
            sql.execute("INSERT INTO project_ai_message (project_id,user_id,role,content,created_at) VALUES (1,1,'ASSISTANT','old copy',CURRENT_TIMESTAMP)");
        }
        for (int run = 0; run < 2; run++) try (var factory = start(url, "update"); var session = factory.openSession()) {
            var old = session.createQuery("from MobileAssistantTurn where requestId='r-old'", MobileAssistantTurn.class).getSingleResult();
            assertEquals("old answer", old.getAnswer());
            assertNull(old.getAigcProduceId());
            assertNull(old.getAigcProducer());
            assertNull(session.createQuery("from ProjectAiMessage where content='old copy'", ProjectAiMessage.class).getSingleResult().getAigcLabel());
        }
        try (var db = DriverManager.getConnection(url); var indexes = db.getMetaData().getIndexInfo(null, null, url.startsWith("jdbc:h2") ? "MOBILE_ASSISTANT_TURN" : "mobile_assistant_turn", false, false)) {
            boolean found = false;
            while (indexes.next()) found |= "aigc_produce_id".equalsIgnoreCase(indexes.getString("COLUMN_NAME"));
            assertTrue(found, "an answer is looked up by its number");
        }
        try (var factory = start(url, "update"); var session = factory.openSession()) {
            var tx = session.beginTransaction();
            var turn = new MobileAssistantTurn();
            turn.setUserId(1L); turn.setConversationId("c"); turn.setRequestId("r-new"); turn.setQuestion("q"); turn.setStatus("completed"); turn.setCreatedAt(Instant.now());
            turn.setAigcProduceId("0b0e7a4e-8a0c-4d53-9d0c-3f1f5f1c2a77"); turn.setAigcProducer("合成公司");
            session.persist(turn);
            tx.commit();
            session.clear();
            assertEquals("合成公司", session.createQuery("from MobileAssistantTurn where aigcProduceId='0b0e7a4e-8a0c-4d53-9d0c-3f1f5f1c2a77'", MobileAssistantTurn.class).getSingleResult().getAigcProducer());
        }
    }

    private static SessionFactory start(String url, String ddl) {
        return new Configuration().setProperty("hibernate.connection.url", url).setProperty("hibernate.hbm2ddl.auto", ddl)
                .setPhysicalNamingStrategy(new CamelCaseToUnderscoresNamingStrategy())
                .addAnnotatedClass(MobileAssistantTurn.class).addAnnotatedClass(ProjectAiMessage.class).buildSessionFactory();
    }
}
