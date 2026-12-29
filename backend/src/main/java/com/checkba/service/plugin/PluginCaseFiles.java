// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import java.io.IOException;
import java.nio.file.Path;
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
        return List.of();
    }
}
