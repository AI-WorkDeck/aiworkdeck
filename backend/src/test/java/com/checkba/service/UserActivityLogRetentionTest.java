// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.UserActivityLog;
import com.checkba.repository.UserActivityLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 定时任务调用 purgeOld 时外层没有事务；DataJpaTest 默认自带事务，这里关掉，按实际调用方式跑。
 * 子类把同样的用例改跑在桌面本机库的 H2 参数（UserActivityLogRetentionDesktopTest）
 * 和真 PostgreSQL（task/UserActivityLogRetentionPostgresTest）上。
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({UserActivityLogService.class, ProjectMemberService.class})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:activity-log-retention-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
public class UserActivityLogRetentionTest {

    @Autowired UserActivityLogService service;
    @Autowired UserActivityLogRepository repository;
    @Autowired PlatformTransactionManager transactions;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private Long save(String actionType, int ageDays) {
        UserActivityLog row = new UserActivityLog();
        row.setUserId(7L);
        row.setActionType(actionType);
        row = repository.saveAndFlush(row);
        row.setTimestamp(LocalDateTime.now().minusDays(ageDays)); // 新建时由 @CreationTimestamp 填，只能随后改
        return repository.saveAndFlush(row).getId();
    }

    @Test
    protected void scheduledPurgeRemovesExpiredRowsOfEveryKindAndKeepsTheRest() {
        repository.deleteAll();
        List<String> types = List.of("OPEN_FILE", "OPEN_URL", "ai_tool");
        for (String type : types) save(type, 181);
        List<Long> kept = new java.util.ArrayList<>(types.stream().map(type -> save(type, 179)).toList());
        kept.add(save("mobile_assistant_content", 181)); // 另有期限，见 SafetyRecordRetentionTest

        service.purgeOld();

        assertEquals(kept, repository.findAll().stream().map(UserActivityLog::getId).sorted().toList());
    }

    /** 老库里可能有类型为空的行：按一般类型到期删除。 */
    @Test
    protected void rowsWithoutATypeExpireLikeTheRest() {
        repository.deleteAll();
        jdbc.execute("alter table user_activity_log alter column action_type drop not null");
        Long expired = save("OPEN_FILE", 181), kept = save("OPEN_FILE", 179);
        jdbc.update("update user_activity_log set action_type = null");

        service.purgeOld();

        assertEquals(List.of(kept), jdbc.queryForList("select id from user_activity_log", Long.class), "expired: " + expired);
        jdbc.update("delete from user_activity_log");
    }

    @Test
    protected void closingAnAccountRemovesItsOwnRowsExceptContentReviewOnes() {
        repository.deleteAll();
        save("OPEN_FILE", 1);
        Long review = save("mobile_assistant_content", 1);
        UserActivityLog other = new UserActivityLog();
        other.setUserId(8L);
        other.setActionType("OPEN_FILE");
        Long others = repository.saveAndFlush(other).getId();

        new TransactionTemplate(transactions).executeWithoutResult(status -> service.deleteForClosedAccount(7L));

        assertEquals(List.of(review, others), repository.findAll().stream().map(UserActivityLog::getId).sorted().toList());
    }
}
