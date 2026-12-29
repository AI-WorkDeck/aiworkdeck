// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 插件按案卷存在本机的材料，随案卷一起删（dev-board#3020、#3032）。
 *
 * <p>路径由插件自己定，两边要一起改：数据保护评估是 {@code plugin-data/dpia-workbench/u<用户>/p<案卷>}
 * （{@code DpiaWorkbenchTools.run}）；腾讯会议的会议清单是 {@code plugin-data/tencent-meeting/users/<用户>/projects/<案卷>}
 * （{@code TencentMeetingTools.statePath}）。
 */
public final class PluginCaseFiles {
    private PluginCaseFiles() { }

    /**
     * 每个用户在这个案卷下的那一层。从数据目录往下，任何一层是软链接都不进去；
     * 案卷那一层自己是链接时由调用方只删链接。
     */
    public static List<Path> of(Path dataDir, long projectId) throws IOException {
        List<Path> found = assessments(dataDir, projectId);
        Path plugins = dataDir.resolve("plugin-data"), meetings = plugins.resolve("tencent-meeting");
        if (!isRealDirectory(plugins)) return found;
        if (isRealDirectory(meetings)) for (Path user : directories(meetings.resolve("users"))) {
            Path cases = user.resolve("projects");
            if (isRealDirectory(cases)) add(found, cases.resolve(Long.toString(projectId)));
        }
        return found;
    }

    /** 其中的评估材料；删除确认框单独说明这一样。 */
    public static List<Path> assessments(Path dataDir, long projectId) throws IOException {
        List<Path> found = new ArrayList<>();
        Path plugins = dataDir.resolve("plugin-data");
        if (!isRealDirectory(plugins)) return found;
        for (Path user : directories(plugins.resolve("dpia-workbench"))) {
            if (user.getFileName().toString().matches("u[1-9]\\d*")) add(found, user.resolve("p" + projectId));
        }
        return found;
    }

    private static void add(List<Path> found, Path mine) {
        if (Files.exists(mine, LinkOption.NOFOLLOW_LINKS)) found.add(mine);
    }

    private static List<Path> directories(Path parent) throws IOException {
        List<Path> all = new ArrayList<>();
        if (!isRealDirectory(parent)) return all;
        try (DirectoryStream<Path> children = Files.newDirectoryStream(parent)) {
            for (Path child : children) if (isRealDirectory(child)) all.add(child);
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        return all;
    }

    private static boolean isRealDirectory(Path path) { return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS); }
}
