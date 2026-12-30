// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.meeting;

import java.io.File;
import java.time.Duration;

/**
 * 会议音频的 OSS 中转抽象：听悟只收公网 URL，所以音频先上私有 bucket、
 * 签一个限时 URL 交给听悟，转写完成即删。测试用桩的接缝。
 */
public interface MeetingOssClient {

    /** 上传文件并返回签名 URL（听悟要求 URL 有效期 >= 3 小时）。 */
    String uploadAndSign(MeetingAsrSettings settings, String objectKey, File file, Duration urlTtl) throws Exception;

    /** Deletes a transit object and checks that it is gone; fails otherwise. */
    void deleteAndCheck(MeetingAsrSettings settings, String objectKey);

    /** 删除中转对象。失败只记日志——删除是清理动作，不能影响转写结果。 */
    void deleteQuietly(MeetingAsrSettings settings, String objectKey);

    /** 删除已不属于任何案卷的中转对象：没删成要让调用方知道，由它记着再试。对象本来就不在算成功。 */
    void delete(MeetingAsrSettings settings, java.util.List<String> objectKeys) throws Exception;
}
