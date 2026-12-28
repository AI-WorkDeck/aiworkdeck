// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { ref } from 'vue'

/** 别处要记忆页打开哪一份：{ scope, path }；记忆页打开后清掉。 */
export const memoryToOpen = ref(null)
