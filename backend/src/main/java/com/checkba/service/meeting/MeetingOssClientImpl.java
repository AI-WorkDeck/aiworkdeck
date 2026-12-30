// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.meeting;

import com.aliyun.oss.ClientBuilderConfiguration;
import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.File;
import java.net.URL;
import java.time.Duration;
import java.util.Date;

/** 阿里云 OSS SDK 实现。客户端按调用创建、用完关闭——转写是低频操作，不值得池化。 */
@Slf4j
@Component
public class MeetingOssClientImpl implements MeetingOssClient {

    @Override
    public String uploadAndSign(MeetingAsrSettings settings, String objectKey, File file, Duration urlTtl)
            throws Exception {
        OSS oss = new OSSClientBuilder().build(
                settings.ossEndpoint(), settings.accessKeyId(), settings.accessKeySecret());
        try {
            oss.putObject(settings.ossBucket(), objectKey, file);
            Date expiration = new Date(System.currentTimeMillis() + urlTtl.toMillis());
            URL url = oss.generatePresignedUrl(settings.ossBucket(), objectKey, expiration);
            return url.toString();
        } finally {
            oss.shutdown();
        }
    }

    @Override
    public void deleteAndCheck(MeetingAsrSettings settings, String objectKey) {
        OSS oss = new OSSClientBuilder().build(settings.ossEndpoint(), settings.accessKeyId(), settings.accessKeySecret());
        try {
            oss.deleteObject(settings.ossBucket(), objectKey);
            if (oss.doesObjectExist(settings.ossBucket(), objectKey)) throw new IllegalStateException("still there after deleting");
        } finally {
            oss.shutdown();
        }
    }

    @Override
    public void deleteQuietly(MeetingAsrSettings settings, String objectKey) {
        try {
            OSS oss = new OSSClientBuilder().build(
                    settings.ossEndpoint(), settings.accessKeyId(), settings.accessKeySecret());
            try {
                oss.deleteObject(settings.ossBucket(), objectKey);
            } finally {
                oss.shutdown();
            }
        } catch (Exception e) {
            log.warn("删除 OSS 中转音频失败（不影响转写结果）: {}", e.toString());
        }
    }

    @Override
    public void delete(MeetingAsrSettings settings, java.util.List<String> objectKeys) {
        // 每分钟的清扫排队用这里：连不上要尽快回来，不能照 SDK 默认的次数和时长等
        ClientBuilderConfiguration quick = new ClientBuilderConfiguration();
        quick.setConnectionTimeout(10_000);
        quick.setSocketTimeout(10_000);
        quick.setMaxErrorRetry(1);
        OSS oss = new OSSClientBuilder().build(
                settings.ossEndpoint(), settings.accessKeyId(), settings.accessKeySecret(), quick);
        try {
            for (String key : objectKeys) oss.deleteObject(settings.ossBucket(), key);
        } finally {
            oss.shutdown();
        }
    }
}
