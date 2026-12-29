// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.User;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.UserActivityLogService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 注销账号时删掉本人的活动记录；内容安全审计行留给 180 天清理任务，别人的行不动。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:activity-deletion;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@ActiveProfiles("desktop")
class AccountDeletionActivityLogTest {
    private static final List<String> TYPES = List.of("OPEN_FILE", "OPEN_URL", "ai_tool", "mobile_assistant_content");

    @Autowired AccountDeletionService deletion;
    @Autowired UserActivityLogService activityLogs;
    @Autowired UserActivityLogRepository logs;
    @Autowired UserRepository users;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    private Long accountWithRows(String name) {
        User user = new User();
        user.setUsername(name);
        user.setPassword("x");
        user.setDisplayName(name);
        user.setRole("USER");
        Long id = users.saveAndFlush(user).getId();
        for (String type : TYPES) activityLogs.logActivity(id, type, null, "a", 1L, "{\"produceId\":\"synthetic-" + id + "\"}", null);
        return id;
    }

    private List<String> typesOf(Long userId) {
        return logs.findTop500ByUserIdOrderByTimestampDesc(userId).stream().map(row -> row.getActionType()).sorted().toList();
    }

    @Test
    void removesTheAccountsOwnRowsExceptContentReviewOnes() {
        Long leaving = accountWithRows("leaving"), staying = accountWithRows("staying");

        deletion.deleteAccount(leaving);

        assertFalse(users.existsById(leaving));
        assertEquals(List.of("mobile_assistant_content"), typesOf(leaving));
        assertEquals("{\"produceId\":\"synthetic-" + leaving + "\"}", logs.findTop500ByUserIdOrderByTimestampDesc(leaving).get(0).getMetaInfo(),
                "the number of an answer still leads to its check record");
        assertEquals(TYPES, typesOf(staying));
    }
}
