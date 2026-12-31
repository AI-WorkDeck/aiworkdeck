// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.aliyun.oss.OSSClientBuilder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import java.util.stream.Stream;

/** dev-board#3176: off unless {@code mobile.backup-copy.enabled=true}; half a configuration stops the start instead of leaving files without a copy unnoticed. */
@Configuration
public class BackupCopyStorageConfig {
    @Bean
    @ConditionalOnProperty(name = "mobile.backup-copy.enabled", havingValue = "true")
    public BackupCopyStore backupCopyStore(
            @Value("${mobile.relay.oss.enabled:false}") boolean ossEnabled,
            @Value("${mobile.relay.oss.bucket:}") String originals,
            @Value("${mobile.relay.oss.access-key-id:}") String appKey,
            @Value("${mobile.backup-copy.endpoint:}") String endpoint,
            @Value("${mobile.backup-copy.bucket:}") String copies,
            @Value("${mobile.backup-copy.copy-key-id:}") String copyKey,
            @Value("${mobile.backup-copy.copy-key-secret:}") String copySecret,
            @Value("${mobile.backup-copy.clean-key-id:}") String cleanKey,
            @Value("${mobile.backup-copy.clean-key-secret:}") String cleanSecret) {
        if (!ossEnabled || Stream.of(endpoint, copies, copyKey, copySecret, cleanKey, cleanSecret).anyMatch(String::isBlank))
            throw new IllegalStateException("mobile.backup-copy.enabled=true needs MOBILE_RELAY_OSS_ENABLED=true and every MOBILE_BACKUP_COPY_* setting");
        if (copies.equals(originals)) throw new IllegalStateException("MOBILE_BACKUP_COPY_BUCKET must not be the bucket of the originals");
        if (Stream.of(appKey, copyKey, cleanKey).distinct().count() < 3)
            throw new IllegalStateException("the app, copying and removing copies need three different access keys");
        return new OssBackupCopyStore(new OSSClientBuilder().build(endpoint, copyKey, copySecret),
                new OSSClientBuilder().build(endpoint, cleanKey, cleanSecret), originals, copies);
    }
}
