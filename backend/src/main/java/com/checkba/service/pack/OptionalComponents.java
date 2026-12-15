// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.pack;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 四个「可选组件」的唯一注册表（设计 §3.1 / §4.1）。
 *
 * <p>它同时是三处的判据：首次登录面板与组件管理页的卡片（{@code /api/packs/optional-components}）、
 * {@link PackAutoInstaller} 的跳过名单（这四个包<b>绝不</b>自动补下，用户要求提示后再下）、
 * 以及工具侧 {@code component_required} 的 payload。写成三份必然漂移。
 *
 * <p>modelBytes 是给面板显示「含模型约多大」的估计值，与 desktop/main/services/model-manager.js
 * 的 sizeHint 同源（3 GB / 300 MB / 1.5 GB）；运行时体积不写死，从 manifest 读。
 */
public final class OptionalComponents {

    /** 一个可选组件：pack、它带起来的服务、配套模型（可空）与解锁的功能文案键。 */
    /**
     * {@code minVersion}: the oldest pack version this backend still works with safely (dev-board#2266). An installed
     * pack below it is reported as out of date and the user is asked to update it. {@code null} = no minimum.
     */
    public record Entry(String packId, String service, String modelId, long modelBytes, List<String> featureKeys,
                        String minVersion) {
        public Entry(String packId, String service, String modelId, long modelBytes, List<String> featureKeys) {
            this(packId, service, modelId, modelBytes, featureKeys, null);
        }

        /** 当前构建档位不含这个组件（clean 档位拿掉 pptx-service / kokoro-service）。 */
        public boolean excluded() {
            return BuildProfile.excludes(service);
        }
    }

    public static final List<Entry> ALL = List.of(
            // 1.0.9 is the first pptx-runtime whose service forwards the zero-retention provider object
            // (/health capabilities.provider_routing, #2274); older ones send AI PPT calls unfiltered.
            new Entry("pptx-runtime", "pptx-service", null, 0L,
                    List.of("pptxGenerate", "pptxFormat", "pdfToWordLayout", "scannedOcrEntry"), "1.0.9"),
            new Entry("mineru-runtime", "mineru-service", "mineru-models", 3L * 1024 * 1024 * 1024,
                    List.of("scannedPdfToWord", "ocrParse", "pptxEditableExport")),
            new Entry("kokoro-runtime", "kokoro-service", "kokoro-models", 300L * 1024 * 1024,
                    List.of("ttsPanel")),
            new Entry("asr-runtime", "asr-service", "asr-models", 1536L * 1024 * 1024,
                    List.of("localTranscription")));

    public static final Set<String> PACK_IDS =
            Set.copyOf(new LinkedHashSet<>(ALL.stream().map(Entry::packId).toList()));

    /** 当前档位提供的组件（面板与组件管理页只列这些）。 */
    public static List<Entry> available() {
        return ALL.stream().filter(e -> !e.excluded()).toList();
    }

    /** 当前档位拿掉的组件。 */
    public static List<Entry> excludedInThisBuild() {
        return ALL.stream().filter(Entry::excluded).toList();
    }

    /** 这个 pack 属于当前档位拿掉的组件：不下载、不安装、不升级。 */
    public static boolean isExcludedPack(String packId) {
        Entry e = byPackId(packId);
        return (e != null && e.excluded()) || BuildProfile.excludesPack(packId);
    }

    /** 给 AI 的统一说明：本版本不含该功能，没有可下载的组件，也不要换别的方式硬做。 */
    public static String notIncludedText(String zhFeature, String enFeature) {
        return com.checkba.service.LangText.of(
                "「" + zhFeature + "」不包含在本版本（企业洁净版）中，本机没有这个组件，也没有可下载的安装包。"
                        + "请如实告诉用户这一功能在本版本不可用；不要重试，也不要换别的方式硬做。其余功能不受影响。",
                "\"" + enFeature + "\" is not included in this edition (the Clean Enterprise Build), so this component is not "
                        + "installed and there is nothing to download. Tell the user plainly that this feature is not available "
                        + "in this edition; do not retry and do not work around it another way. Everything else is unaffected.");
    }

    public static boolean isOptionalRuntime(String packId) {
        return packId != null && PACK_IDS.contains(packId);
    }

    public static Entry byPackId(String packId) {
        return ALL.stream().filter(e -> e.packId().equals(packId)).findFirst().orElse(null);
    }

    /** 按服务名反查（工具侧只知道自己打不通哪个服务）。 */
    public static Entry byService(String service) {
        return ALL.stream().filter(e -> e.service().equals(service)).findFirst().orElse(null);
    }

    private OptionalComponents() {}
}
