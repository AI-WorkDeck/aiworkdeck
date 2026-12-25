// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.MobileMediaInbox;
import com.checkba.repository.MobileMediaInboxRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** 按定时器的方式调用（Spring 代理、外层没有事务）：超过 30 天的行和文件都删，未到期的不动。 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({MobileRelayStoreService.class, MobileRelayScheduledCleanupTest.Beans.class})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-relay-scheduled-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class MobileRelayScheduledCleanupTest {

    @TempDir static Path root;

    @TestConfiguration
    static class Beans {
        @Bean MobileRelayBlobStore blobStore() { return new MobileRelayLocalBlobStore(root.toString()); }
        @Bean CloudStorageQuotaService quota() { return mock(CloudStorageQuotaService.class); }
    }

    @Autowired MobileRelayStoreService service;
    @Autowired MobileRelayBlobStore blobs;
    @Autowired MobileMediaInboxRepository inbox;

    private MobileMediaInbox save(String clientMediaId, int ageDays, boolean delivered) {
        MobileMediaInbox item = new MobileMediaInbox();
        item.setUserId(1L);
        item.setDeviceId("dev-a");
        item.setProjectKey("42");
        item.setClientMediaId(clientMediaId);
        item.setFileName("a.jpg");
        item.setMediaType("image");
        item.setFileSize(1L);
        item.setCreatedAt(LocalDateTime.now().minusDays(ageDays));
        if (delivered) item.setDeliveredAt(item.getCreatedAt()); // 接收确认时文件已删，只剩行
        else item.setStoragePath(blobs.put(1L, clientMediaId, new ByteArrayInputStream(new byte[]{1}), 1).locator());
        return inbox.saveAndFlush(item);
    }

    @Test
    void expiredRowsAndTheirFilesAreRemovedWithoutAnOuterTransaction() {
        MobileMediaInbox expired = save("0a1b2c3d-0000-4000-8000-000000000001", 31, false);
        save("0a1b2c3d-0000-4000-8000-000000000002", 31, true);
        MobileMediaInbox recent = save("0a1b2c3d-0000-4000-8000-000000000003", 29, false);

        service.cleanupExpired();

        assertEquals(List.of(recent.getId()), inbox.findAll().stream().map(MobileMediaInbox::getId).toList());
        assertFalse(Files.exists(Path.of(expired.getStoragePath())));
        assertTrue(Files.exists(Path.of(recent.getStoragePath())));
    }
}
