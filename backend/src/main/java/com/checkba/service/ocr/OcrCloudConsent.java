// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ocr;

import com.checkba.service.LangText;
import com.checkba.service.SystemSettingService;
import org.springframework.stereotype.Component;

/**
 * Cloud OCR consent for AI file-reading paths (dev-board#1901).
 *
 * <p>The Explorer OCR ({@link FileOcrService}) and pdf_to_word honour the per-user「扫描件识别」preference
 * ({@link OcrRoutingService}); AI tools that read files (extract_file_text, read_file, casefile_crosscheck,
 * chat context files, evidence checks, plugin OCR) used to call cloud OCR unconditionally, uploading page
 * images and spending Credits even when the user had chosen「每次询问」. Those paths read many files in one
 * go (cross-check: up to 40) and cannot show a per-file dialog, so only an explicit {@code cloud} preference
 * lets them upload; {@code ask} and {@code local} skip with a note the model relays to the user.
 *
 * <p>No user in scope means no consent can be read: fail closed.
 */
@Component
public class OcrCloudConsent {
    private final SystemSettingService settings;

    public OcrCloudConsent(SystemSettingService settings) {
        this.settings = settings;
    }

    /** @return null when cloud OCR may run for this user; otherwise a note to return instead of the text */
    public String blockedReason(Long user, String fileName) {
        String choice = user == null || user <= 0 ? "ask" : OcrRoutingService.choice(settings, user);
        if ("cloud".equals(choice)) return null;
        String name = fileName == null ? "" : fileName;
        if ("local".equals(choice)) {
            return LangText.of(
                    "「" + name + "」是图片或扫描件，需要文字识别才能读取；用户的“设置 → AI 功能设置 → 扫描件识别”为“准备本地引擎”，"
                            + "AI 读取不会改用云端识别，本次未识别、未上传、未计费。请告诉用户：可在资源管理器中右键该文件选择“识别文字（OCR）”"
                            + "保存识别结果后再让 AI 读取，或把该设置改为“允许云端识别并计费”。不要自行改用其它方式识别。",
                    "\"" + name + "\" is an image or scan and needs OCR to be read. The user's Settings → AI → Scanned Document "
                            + "Recognition is set to \"Prepare local engine\", so AI reads do not fall back to cloud OCR; nothing was "
                            + "recognized, uploaded or billed. Tell the user they can right-click the file in the Explorer and choose "
                            + "\"Recognize text (OCR)\" to save the recognized text first, or change the setting to \"Allow cloud recognition and billing\". "
                            + "Do not try another way to recognize it.");
        }
        return LangText.of(
                "「" + name + "」是图片或扫描件，需要云端文字识别（会上传页面图片并按页计费）；用户的“设置 → AI 功能设置 → 扫描件识别”"
                        + "为“每次询问”，AI 读取不会在未经确认时上传，本次未识别、未上传、未计费。请告诉用户：可在资源管理器中右键该文件选择"
                        + "“识别文字（OCR）”（会先请其确认）保存识别结果后再让 AI 读取，或把该设置改为“允许云端识别并计费”。不要自行改用其它方式识别。",
                "\"" + name + "\" is an image or scan and needs cloud OCR (page images are uploaded and billed per page). The user's "
                        + "Settings → AI → Scanned Document Recognition is set to \"Ask every time\", so AI reads never upload without "
                        + "confirmation; nothing was recognized, uploaded or billed. Tell the user they can right-click the file in the "
                        + "Explorer and choose \"Recognize text (OCR)\" (which asks for confirmation) to save the recognized text first, or change the "
                        + "setting to \"Allow cloud recognition and billing\". Do not try another way to recognize it.");
    }
}
