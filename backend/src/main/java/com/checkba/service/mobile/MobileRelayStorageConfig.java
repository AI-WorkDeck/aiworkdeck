// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.aliyun.oss.OSSClientBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 中转 blob 存储的装配（dev-board#236）。本仓不用 @ConditionalOnProperty，
 * 按配置在工厂方法里二选一。
 *
 * <p>开关与凭证全走环境变量（MOBILE_RELAY_OSS_*，注入点 /opt/aiworkdeck/cloud/env）：
 * 云后端配齐即走 OSS；desktop/团队服务器不配，维持本地盘，行为与迁移前逐字一致。
 * enabled=true 但配置不全是部署事故，宁可启动即炸也不静默回落本地盘——
 * 回落意味着「以为在 OSS 上其实还在 ECS」，正是这次迁移要消灭的状态。
 */
@Configuration
@Slf4j
public class MobileRelayStorageConfig {

    @Bean
    public MobileRelayBlobStore mobileRelayBlobStore(
            @Value("${mobile.relay.oss.enabled:false}") boolean ossEnabled,
            @Value("${mobile.relay.oss.endpoint:}") String endpoint,
            @Value("${mobile.relay.oss.bucket:}") String bucket,
            @Value("${mobile.relay.oss.access-key-id:}") String accessKeyId,
            @Value("${mobile.relay.oss.access-key-secret:}") String accessKeySecret,
            @Value("${mobile.relay.oss.key-prefix:mobile-relay/}") String keyPrefix,
            @Value("${mobile.relay.oss.direct.enabled:false}") boolean directEnabled,
            @Value("${mobile.relay.oss.direct.host:}") String directHost,
            @Value("${mobile.relay.oss.direct.region:}") String directRegion,
            @Value("${mobile.relay.oss.direct.min-bytes:131072}") long directMinBytes,
            @Value("${storage.local.root-path:data}") String storageRoot) {
        if (directEnabled && (!ossEnabled || directRegion.isBlank()
                || !com.checkba.brand.BrandConfig.get().allFileDownloadHosts().contains(directHost))) {
            // 不在品牌清单里的域名，桌面端一律不连：开了等于白开，还多一次往返
            throw new IllegalStateException("mobile.relay.oss.direct.enabled=true 但配置不完整——需要 MOBILE_RELAY_OSS_ENABLED=true、"
                    + "MOBILE_RELAY_OSS_DIRECT_REGION，且 MOBILE_RELAY_OSS_DIRECT_HOST 必须写在品牌的 sites.<id>.hosts.fileDownloads 里");
        }
        if (directEnabled && !directRegion.matches("(?!oss-)[a-z0-9-]+")) {
            // 填错了启动时看不出来，要到每次下载被拒（403）才知道
            throw new IllegalStateException("MOBILE_RELAY_OSS_DIRECT_REGION 填写有误：只写地域本身，例如 cn-beijing，"
                    + "不要带 oss- 前缀、空白或其他字符");
        }
        if (!ossEnabled) {
            return new MobileRelayLocalBlobStore(storageRoot);
        }
        if (endpoint.isBlank() || bucket.isBlank() || accessKeyId.isBlank() || accessKeySecret.isBlank()) {
            throw new IllegalStateException(
                    "mobile.relay.oss.enabled=true 但 endpoint/bucket/AK 不完整——"
                    + "检查 MOBILE_RELAY_OSS_ENDPOINT / MOBILE_RELAY_OSS_BUCKET / "
                    + "MOBILE_RELAY_OSS_AK_ID / MOBILE_RELAY_OSS_AK_SECRET");
        }
        log.info("影像中转 blob 走 OSS: bucket={}, endpoint={}", bucket, endpoint);
        return new MobileRelayOssBlobStore(
                new OSSClientBuilder().build(endpoint, accessKeyId, accessKeySecret), bucket, keyPrefix,
                directEnabled ? new MobileRelayDirectSigner(directHost, directRegion, bucket, accessKeyId, accessKeySecret) : null,
                directMinBytes);
    }
}
