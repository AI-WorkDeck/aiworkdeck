// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import fs from 'node:fs'

export async function unusualCase() {
  return { id: 'unusual-content', bytes: fs.readFileSync(new URL('./fixtures/docx-save/unusual-content.docx', import.meta.url)), ops: [['edit', { at: 1, cut: 0, text: 'X' }], ['save']] }
}
