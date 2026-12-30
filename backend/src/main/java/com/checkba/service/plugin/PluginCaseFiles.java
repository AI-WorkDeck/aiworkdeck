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
 * 插件按案卷存在本机的材料，随案卷一起删（dev-board#3020）。
 *
 * <p>路径由插件自己定：数据保护评估是 {@code plugin-data/dpia-workbench/u<用户>/p<案卷>}
 * （{@code DpiaWorkbenchTools.run}），两边要一起改。
 */
public final class PluginCaseFiles {
    private PluginCaseFiles() { }

    /** 每个用户在这个案卷下的那一层。 */
    public static List<Path> of(Path dataDir, long projectId) throws IOException {
        List<Path> found = new ArrayList<>();
        Path plugins = dataDir.resolve("plugin-data"), users = plugins.resolve("dpia-workbench");
        // 从数据目录往下，任何一层是软链接都不进去；案卷那一层自己是链接时由调用方只删链接。
        if (!isRealDirectory(plugins) || !isRealDirectory(users)) return found;
        try (DirectoryStream<Path> all = Files.newDirectoryStream(users)) {
            for (Path user : all) {
                Path mine = user.resolve("p" + projectId);
                if (user.getFileName().toString().matches("u[1-9]\\d*") && isRealDirectory(user)
                        && Files.exists(mine, LinkOption.NOFOLLOW_LINKS)) found.add(mine);
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        return found;
    }

    private static boolean isRealDirectory(Path path) { return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS); }
}
