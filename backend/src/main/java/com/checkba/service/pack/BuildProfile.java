// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.pack;

import java.util.Set;

/**
 * 构建档位（Clean Enterprise Build，dev-board#1941）。
 *
 * <p>{@code AWD_BUILD_PROFILE=clean}（环境变量，或系统属性 {@code awd.build.profile}）把第三方 AGPL/GPL
 * 的 Python 侧车从这一版里拿掉：不提供下载、不启动、对应功能给出「本版本不含」的明确提示，而不是
 * 报错或弹下载卡片。桌面壳按安装包里的 {@code awdBuildProfile} 标记注入这个变量。
 *
 * <p>被拿掉的服务清单必须与 {@code legal/licence-policy.json} 的 {@code profiles.clean.excludeServices}
 * 一致，{@code BuildProfileTest} 守着这一点；许可闸（scripts/licence-gate）按同一份清单判定。
 */
public final class BuildProfile {

    public static final String ENV = "AWD_BUILD_PROFILE";
    public static final String PROPERTY = "awd.build.profile";

    /** clean 档位不含的服务：pptx-service（AGPL-3.0，含 PyMuPDF）、kokoro-service（GPL-3.0 的 phonemizer/espeak-ng）。 */
    static final Set<String> CLEAN_EXCLUDED_SERVICES = Set.of("pptx-service", "kokoro-service");
    /** clean 档位不含的原生资源包：litigation-visual（内含 AGPL-3.0-only 的 litviz 引擎，dev-board#1941）。 */
    public static final Set<String> CLEAN_EXCLUDED_PACKS = Set.of("litigation-visual");
    /** clean 档位不含的插件：诉讼可视化与 DPIA 工作台（均带 AGPL-3.0-only 第三方代码）。与 licence-policy.json 的 excludePlugins 一致。 */
    public static final Set<String> CLEAN_EXCLUDED_PLUGINS = Set.of("litigation-visual", "dpia-workbench");

    public static String name() {
        String v = System.getProperty(PROPERTY);
        if (v == null || v.isBlank()) v = System.getenv(ENV);
        return v == null || v.isBlank() ? "standard" : v.trim().toLowerCase();
    }

    public static boolean isClean() {
        return "clean".equals(name());
    }

    /** 这个侧车服务是否被当前档位拿掉。 */
    public static boolean excludes(String service) {
        return isClean() && CLEAN_EXCLUDED_SERVICES.contains(service);
    }

    /** 这个原生资源包是否被当前档位拿掉：不下载、不安装、不升级。 */
    public static boolean excludesPack(String packId) {
        return isClean() && CLEAN_EXCLUDED_PACKS.contains(packId);
    }

    /** 这个插件是否被当前档位拿掉：不随包安装，广场显示「本版本不含」且不能安装。 */
    public static boolean excludesPlugin(String pluginId) {
        return isClean() && CLEAN_EXCLUDED_PLUGINS.contains(pluginId);
    }

    private BuildProfile() {}
}
