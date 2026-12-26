// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { ref } from 'vue'

/** 「查看」要「AI 记住的」页露出哪几条：[{ space, path }]；页面露出后清掉。 */
export const memoryToOpen = ref(null)
