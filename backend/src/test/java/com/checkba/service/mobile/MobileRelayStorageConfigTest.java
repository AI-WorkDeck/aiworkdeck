// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.brand.BrandTestSupport;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#2939：直连默认关；开了而配置不全就拒绝启动。 */
class MobileRelayStorageConfigTest {
    @TempDir Path root;

    private MobileRelayBlobStore store(boolean oss, boolean direct, String host, String region) {
        return new MobileRelayStorageConfig().mobileRelayBlobStore(oss, "oss.example.com", "bucket", "synthetic-id", "synthetic-secret",
                "mobile-relay/", direct, host, region, 131072, root.toString());
    }

    @Test void directDownloadNeedsOssARegionAndAHostListedInTheBrand() throws Exception {
        String host = "files-dl.acmedesk.example";
        BrandTestSupport.withChange("acme", brand -> ((ObjectNode) brand.at("/sites/cn/hosts")).putArray("fileDownloads").add(host), () -> {
            assertThrows(IllegalStateException.class, () -> store(false, true, host, "cn-beijing"));
            assertThrows(IllegalStateException.class, () -> store(true, true, host, ""));
            assertThrows(IllegalStateException.class, () -> store(true, true, "other.acmedesk.example", "cn-beijing"));
            assertThrows(IllegalStateException.class, () -> store(true, true, "", "cn-beijing"));
            for (String region : List.of("oss-cn-beijing", " cn-beijing", "cn-beijing ", "cn beijing", "cn-beijing\t")) {
                var e = assertThrows(IllegalStateException.class, () -> store(true, true, host, region), region);
                assertTrue(e.getMessage().contains("MOBILE_RELAY_OSS_DIRECT_REGION") && e.getMessage().contains("cn-beijing"), e.getMessage());
            }
            var store = assertInstanceOf(MobileRelayOssBlobStore.class, store(true, true, host, "cn-beijing"));
            store.close();
        });
        assertThrows(IllegalStateException.class, () -> store(true, true, host, "cn-beijing"), "默认品牌的清单是空的");
    }

    @Test void offByDefaultNothingIsSigned() {
        var oss = assertInstanceOf(MobileRelayOssBlobStore.class, store(true, false, "", ""));
        assertTrue(oss.signDownload(1L, "mobile-backup/1/x", 1L << 25).isEmpty());
        oss.close();
        assertTrue(store(false, false, "", "").signDownload(1L, "x", 1L << 25).isEmpty());
    }
}
