// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.PluginDocRepository;
import com.checkba.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 插件文档库（dev-board#2506）真建表（H2 MODE=PostgreSQL）：版本与冲突、全写或全不写、配额、分页、
 * 中文 16,000 字单值（MySQL TEXT 64 KB 以内）、删文档级联通知抽取服务。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:plugin-doc-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PluginDocServiceTest {

    @Autowired
    PluginDocRepository docs;
    @Autowired
    PluginDocEntryRepository entries;
    @Autowired
    UserRepository users;
    @Autowired
    PlatformTransactionManager tx;

    PluginDocService service;
    final List<String> deleted = new ArrayList<>();

    @BeforeEach
    void setUp() {
        entries.deleteAll();
        docs.deleteAll();
        service = new PluginDocService(docs, entries, users, tx);
        service.setDeletionListener((plugin, project, table) -> deleted.add(plugin + "/" + project + "/" + table));
    }

    private String newDoc() {
        return (String) service.create("tabular-review", 5L, 1L, "审阅表", "tabular-review.table").get("id");
    }

    @Test
    @DisplayName("写入后版本 +1；ifVersions 对不上整批不写，回冲突（谁改的、现在的值）")
    @SuppressWarnings("unchecked")
    void versionsAndConflicts() {
        String id = newDoc();
        Map<String, Object> set = new LinkedHashMap<>();
        set.put("col:a", Map.of("title", "控制权变更"));
        set.put("rv:1:a", Map.of("state", "confirmed"));
        Map<String, Object> r = service.patch("tabular-review", 5L, 1L, id, set, null, Map.of("col:a", 0));
        assertEquals(2L, ((Number) r.get("version")).longValue());
        assertNull(r.get("conflicts"));

        // 另一位成员拿着旧版本改同一格，同时还想改另一格：一条都不写
        Map<String, Object> set2 = new LinkedHashMap<>();
        set2.put("rv:1:a", Map.of("state", "edited", "value", "否"));
        set2.put("rv:2:a", Map.of("state", "confirmed"));
        Map<String, Object> c = service.patch("tabular-review", 5L, 2L, id, set2, null, Map.of("rv:1:a", 0));
        List<Map<String, Object>> conflicts = (List<Map<String, Object>>) c.get("conflicts");
        assertEquals(1, conflicts.size());
        assertEquals("rv:1:a", conflicts.get(0).get("key"));
        assertEquals(1L, ((Number) conflicts.get(0).get("version")).longValue());
        assertEquals("confirmed", ((Map<String, Object>) conflicts.get(0).get("value")).get("state"));
        Map<String, Object> got = service.get("tabular-review", 5L, id, null, List.of("rv:1:a", "rv:2:a"), null, null);
        List<Map<String, Object>> es = (List<Map<String, Object>>) got.get("entries");
        assertEquals(1, es.size(), "rv:2:a must not be written when another key conflicts");
        assertEquals(2, ((Number) ((Map<String, Object>) got.get("doc")).get("entryCount")).intValue());

        // 不同格子不冲突；删除条目
        Map<String, Object> r3 = service.patch("tabular-review", 5L, 2L, id, Map.of("rv:2:a", Map.of("state", "confirmed")),
                List.of("col:a"), Map.of("rv:1:a", 1));
        assertEquals(3L, ((Number) r3.get("version")).longValue());
        Map<String, Object> after = service.get("tabular-review", 5L, id, null, null, null, null);
        assertEquals(2, ((List<?>) after.get("entries")).size());
    }

    @Test
    @DisplayName("配额：键格式、单值 16,000 字、每次 500 条、每项目 50 份")
    void quotas() {
        String id = newDoc();
        PluginBridgeException badKey = assertThrows(PluginBridgeException.class,
                () -> service.patch("tabular-review", 5L, 1L, id, Map.of("bad key/..", 1), null, null));
        assertEquals("invalid_params", badKey.code());
        PluginBridgeException big = assertThrows(PluginBridgeException.class,
                () -> service.patch("tabular-review", 5L, 1L, id, Map.of("k", "字".repeat(16_001)), null, null));
        assertEquals("quota_exceeded", big.code());
        Map<String, Object> many = new HashMap<>();
        for (int i = 0; i < 501; i++) many.put("k" + i, i);
        assertEquals("quota_exceeded", assertThrows(PluginBridgeException.class,
                () -> service.patch("tabular-review", 5L, 1L, id, many, null, null)).code());
        for (int i = 1; i < PluginDocService.MAX_DOCS_PER_PROJECT; i++) newDoc();
        assertEquals("quota_exceeded", assertThrows(PluginBridgeException.class, this::newDoc).code());
        // 别的项目不受影响
        service.create("tabular-review", 6L, 1L, "t", "tabular-review.table");
    }

    @Test
    @DisplayName("中文单值接近上限照样写回读出（MySQL TEXT 64 KB 以内）")
    @SuppressWarnings("unchecked")
    void largeCjkValueRoundTrips() {
        String id = newDoc();
        String text = "合".repeat(15_990);
        service.patch("tabular-review", 5L, 1L, id, Map.of("big", text), null, null);
        Map<String, Object> got = service.get("tabular-review", 5L, id, null, List.of("big"), null, null);
        assertEquals(text, ((List<Map<String, Object>>) got.get("entries")).get(0).get("value"));
    }

    @Test
    @DisplayName("按前缀分页：limit 条一页，next 是下一页的 after")
    @SuppressWarnings("unchecked")
    void paging() {
        String id = newDoc();
        Map<String, Object> set = new HashMap<>();
        for (int i = 0; i < 25; i++) set.put(String.format("row:%03d", i), i);
        set.put("meta", Map.of("schema", 1));
        service.patch("tabular-review", 5L, 1L, id, set, null, null);
        Map<String, Object> p1 = service.get("tabular-review", 5L, id, "row:", null, null, 10);
        assertEquals(10, ((List<?>) p1.get("entries")).size());
        assertEquals("row:009", p1.get("next"));
        Map<String, Object> p3 = service.get("tabular-review", 5L, id, "row:", null, "row:019", 10);
        assertEquals(5, ((List<?>) p3.get("entries")).size());
        assertNull(p3.get("next"));
        assertEquals("row:020", ((List<Map<String, Object>>) p3.get("entries")).get(0).get("key"));
    }

    @Test
    @DisplayName("文档只在 (插件, 项目) 内可见；删文档通知抽取服务一并删运行与结果")
    void scopeAndCascade() {
        String id = newDoc();
        assertEquals("not_found", assertThrows(PluginBridgeException.class,
                () -> service.get("other-plugin", 5L, id, null, null, null, null)).code());
        assertEquals("not_found", assertThrows(PluginBridgeException.class,
                () -> service.get("tabular-review", 6L, id, null, null, null, null)).code());
        service.patch("tabular-review", 5L, 1L, id, Map.of("a", 1), null, null);
        service.rename("tabular-review", 5L, 1L, id, "审阅表（旧版迁移）");
        assertEquals("审阅表（旧版迁移）", service.list("tabular-review", 5L, null).get(0).get("name"));
        service.delete("tabular-review", 5L, id);
        assertEquals(List.of("tabular-review/5/" + id), deleted);
        assertTrue(service.list("tabular-review", 5L, null).isEmpty());
        assertEquals(0, entries.count());
    }

    @Test
    @DisplayName("a deleted case takes no new, changed or renamed document (dev-board#3032)")
    void aDeletedCaseTakesNoDocument() {
        var cases = new com.checkba.service.DeletedCases(tx);
        service.setPresence(cases.presence);
        String id = newDoc();
        cases.delete(5L);

        assertThrows(PluginBridgeException.class, this::newDoc);
        assertThrows(PluginBridgeException.class, () -> service.patch("tabular-review", 5L, 1L, id, Map.of("k", "v"), null, null));
        assertThrows(PluginBridgeException.class, () -> service.rename("tabular-review", 5L, 1L, id, "new name"));

        assertEquals(1, docs.count());
        assertEquals(0, entries.count());
        assertEquals("审阅表", docs.findById(id).orElseThrow().getName());
    }
}
