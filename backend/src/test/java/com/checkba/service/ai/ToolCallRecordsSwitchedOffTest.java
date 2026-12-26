// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import org.springframework.test.context.TestPropertySource;

import java.util.List;

/** 开关关掉的服务器：工具调用一行不写，内容安全检查记录照常。 */
@TestPropertySource(properties = "tool-call-records.enabled=false")
class ToolCallRecordsSwitchedOffTest extends ToolCallRecordsSwitchTest {
    @Override
    protected List<String> expected() { return List.of("mobile_assistant_content"); }
}
