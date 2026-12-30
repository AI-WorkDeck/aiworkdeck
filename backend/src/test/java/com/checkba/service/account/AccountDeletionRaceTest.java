// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.CloudConnection;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.CloudConnectionRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.DeleteAccountResult;
import com.checkba.service.mobile.MobileBillingClient.SignInChange;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import com.checkba.version.CloudSyncService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 应用内注销与官网注销通知交错（dev-board#2701 复审第 4 轮 F4）：应用内注销正在去对方服务器撤云端令牌，
 * 官网的注销通知插进来先把这个人删光。哪条路先删到人，都不能改变「远端令牌没撤掉」这件事的结果：
 * 注销照样成功、没撤掉的服务器照样告诉用户、失败记录照样留在库里。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:account-deletion-race;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=60000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class AccountDeletionRaceTest {

    @Autowired AccountDeletionService deletion;
    @Autowired SignInChangeService changes;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @Autowired CloudConnectionRepository connections;
    @Autowired JdbcTemplate jdbc;
    @MockBean MobileBillingClient website;
    @MockBean CloudSyncService cloudSync;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @Test
    void aClosureNoticeThatWinsWhileRemoteTokensAreRevokedKeepsTheRevocationOutcome() throws Exception {
        User user = new User();
        user.setUsername("deleting-1");
        user.setPassword("x");
        user.setDisplayName("d1");
        user.setRole("USER");
        Long id = users.saveAndFlush(user).getId();
        String account = "acc-deleting-1";
        AccountBinding binding = new AccountBinding();
        binding.setExternalAccountId(account);
        binding.setUserId(id);
        binding.setCreatedAt(LocalDateTime.now());
        bindings.saveAndFlush(binding);
        String url = "https://case.example.test/tenant?x=1";
        CloudConnection connection = new CloudConnection();
        connection.setUserId(id);
        connection.setServerUrl(url);
        connection.setUsername("remote-user");
        connection.setDeviceToken("synthetic-device-token");
        connection.setTokenId(7L);
        connection.setCreatedAt(LocalDateTime.now());
        connections.saveAndFlush(connection);
        long failuresBefore = jdbc.queryForObject("select count(*) from cloud_token_revoke_failure", Long.class);

        when(website.deleteAccount(anyString())).thenReturn(new DeleteAccountResult(true, null, null));
        when(website.signInChanges(anyLong())).thenAnswer(i -> (long) i.getArgument(0) >= 1
                ? new SignInChanges(List.of(), 1)
                : new SignInChanges(List.of(new SignInChange(1, account, true, Instant.now(), List.of(), true)), 1));
        // 撤远端令牌那一刻，官网注销通知在另一个线程里跑完、把这个人删光；对方服务器拒绝作废
        AtomicReference<Throwable> noticeFailure = new AtomicReference<>();
        when(cloudSync.revokeRemoteTokenReporting(anyString(), any(), anyString())).thenAnswer(inv -> {
            Thread notice = new Thread(() -> {
                try {
                    changes.catchUp();
                } catch (Throwable t) {
                    noticeFailure.set(t);
                }
            }, "closure-notice");
            notice.start();
            notice.join(60_000);
            return CloudSyncService.RevokeOutcome.REJECTED;
        });

        AccountDeletionService.Result result = assertDoesNotThrow(() -> deletion.deleteAccount(id));

        assertNull(noticeFailure.get(), () -> String.valueOf(noticeFailure.get()));
        assertFalse(users.existsById(id), "the person is gone");
        assertEquals(List.of(CloudSyncService.serverIdentifier(url)), result.unrevokedServers(),
                "the user is told which server still accepts the old token");
        assertEquals(failuresBefore + 1, jdbc.queryForObject("select count(*) from cloud_token_revoke_failure", Long.class),
                "the failure record survives");
    }
}
