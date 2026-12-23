// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { withoutCalendarNotes } from '../../src/utils/calendarNotes.js'

const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')

test('日历注去掉后是模型写的原文', () => {
  assert.equal(withoutCalendarNotes('12月24日（周三）（若指2026年，这一天是周四）开庭；2026年12月24日（周三）（按日历，2026年12月24日是周四）。'),
    '12月24日（周三）开庭；2026年12月24日（周三）。')
  assert.equal(withoutCalendarNotes('December 24 (Wed) (if this means 2026, that day is a Thursday), December 24, 2026 (Wed) (calendar: Thursday, December 24, 2026).'),
    'December 24 (Wed), December 24, 2026 (Wed).')
  assert.equal(withoutCalendarNotes('按日历排期（周四）'), '按日历排期（周四）')
})

test('与后端 WeekdayCheck.NOTE 同一个形状', () => {
  const java = read('../../../backend/src/main/java/com/checkba/service/ai/WeekdayCheck.java')
  const source = /Pattern NOTE = Pattern\.compile\(([\s\S]*?)\);\n/.exec(java)[1]
  const pattern = [...source.matchAll(/"((?:[^"\\]|\\.)*)"/g)].map((m) => m[1]).join('').replace(/\\\\/g, '\\')
  assert.equal(pattern, /const NOTE = \/(.*)\/g/.exec(read('../../src/utils/calendarNotes.js'))[1])
})

test('复制、插入文档、替换选区、导出 Word、存入知识库都用去掉注的正文', () => {
  const bubble = read('../../src/components/AgentMessage/RootBubble.vue')
  assert.match(bubble, /function sendAction\(type\) \{\n\s*emit\('message-action', \{ type, msg: \{ content: withoutCalendarNotes\(/)
  assert.match(bubble, /const copyableText = computed\(.*withoutCalendarNotes\(legalReadableText\(props\.bubble\.content/)
  assert.match(bubble, /copyToClipboard\(copyableText\.value\)/)
})
