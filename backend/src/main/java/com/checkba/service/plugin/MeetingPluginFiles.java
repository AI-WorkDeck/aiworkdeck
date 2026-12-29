// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.plugin;

import com.checkba.util.LogSafe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * 腾讯会议插件存在本机的会议列表（dev-board#3032）：数据目录下 {@code plugin-data/tencent-meeting/users/<用户>/projects/<案卷>/}，
 * 路径由插件的 {@code TencentMeetingTools.statePath} 定，两边要一起改。
 */
public final class MeetingPluginFiles {

    static final String PLUGIN_ID = "tencent-meeting";
    private static final Logger log = LoggerFactory.getLogger(MeetingPluginFiles.class);

    private MeetingPluginFiles() {}

    /** 删掉每个用户在这个案卷下的那一层，别的不动，不跟随符号链接；失败只记日志。 */
    public static void deleteProject(long projectId) {
        Path users = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data").resolve(PLUGIN_ID).resolve("users");
        if (!Files.isDirectory(users)) return;
        try (DirectoryStream<Path> each = Files.newDirectoryStream(users)) {
            for (Path user : each) {
                Path projects = user.resolve("projects");
                if (!Files.isDirectory(user, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(projects, LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    FileSystemUtils.deleteRecursively(projects.resolve(Long.toString(projectId)));
                } catch (IOException e) {
                    log.warn("删除会议插件的本机列表失败: project={} ({})", projectId, LogSafe.why(e));
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException e) {
            log.warn("删除会议插件的本机列表失败: project={} ({})", projectId, LogSafe.why(e));
        }
    }
}
