// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.service.LangText;

/**
 * dev-board#3198: the same capture is still being organized by an earlier request. Nothing went wrong: the phone sends
 * the same capture again a little later. Its own reason, so that the phone does not have to read the wording.
 */
public class CaptureOrganizingException extends IllegalArgumentException {
    public static final String REASON = "CAPTURE_ORGANIZING";

    public CaptureOrganizingException() {
        super(LangText.of("这份采集正在整理，请稍后使用同一采集重试", "This capture is being organized; retry the same capture shortly"));
    }
}
