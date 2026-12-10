// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1203-1050：朗读导入 .md 文件时，# ** | 竖线和 [ ] 一起进了字幕与语音引擎。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { markdownToSpeechText } from '../../src/utils/markdownRenderer.js'

test('the patrol memo reads as words: no #, **, list markers, checkbox brackets or table pipes', () => {
  const src = '# 巡检备忘\n\n- 事项一：**提交答辩状**\n- [ ] 事项三：12月5日前提交答辩状\n\n| 项目 | 金额 |\n|---|---|\n| 律师费 | 58600 |\n| **合计** | **59800** |\n'
  assert.equal(markdownToSpeechText(src), '巡检备忘\n事项一：提交答辩状\n事项三：12月5日前提交答辩状\n项目 金额\n律师费 58600\n合计 59800')
})

test('links keep their text, inline code its content; empty input is empty', () => {
  assert.equal(markdownToSpeechText('见 [第七条](https://example.com) 与 `第8条`。'), '见 第七条 与 第8条。')
  assert.equal(markdownToSpeechText(''), '')
})

test('the workbench converts only Markdown files on import', () => {
  const page = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.match(page, /const text = \/\\\.\(md\|markdown\)\$\/i\.test\(file\.name \|\| ''\) \? markdownToSpeechText\(res\.data\) : res\.data/)
})
