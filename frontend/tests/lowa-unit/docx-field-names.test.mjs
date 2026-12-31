// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { uncountedNames } from '../../src/utils/docxFieldNames.js'

test('the numberings Writer counts wrong', () => {
  const names = (...codes) => uncountedNames(codes.map(code => ` SEQ ${code} `))
  for (const code of ['图', '图 \\* ARABIC', '图 \\*ARABIC', '图 \\* Arabic \\* MERGEFORMAT', '图 \\r 5', '图 \\r5 \\* ROMAN', '图 \\n \\* alphabetic', '图 \\c']) assert.deepEqual(names(code, code), [], code)
  for (const code of ['图 \\s 1', '图 \\* ARABIC \\s 1', '图 \\* CHINESENUM3', '图 \\* Roman', '图 \\*ROMAN', '图 \\* MERGEFORMAT \\* ROMAN', '图 \\h', '图 \\r', '图 \\x']) assert.deepEqual(names('图 \\* ARABIC', code, '表'), ['图'], code)
  // A quoted name alone in the file: the engine makes every number 1.
  for (const code of ['"图" \\* ARABIC', '"图"', '"图 一" \\* ARABIC']) assert.deepEqual(names(code, code), [code.split('"')[1]], code)
  assert.deepEqual(names('图 _Ref1 \\* ARABIC', '图'), ['图', '图 _ref1'], 'a bookmark behind the name')
  assert.deepEqual(names('', '\\* ARABIC').concat(uncountedNames(['SEQ'])), [], 'without a name')
  for (const other of ['"Figure"', 'figure']) assert.deepEqual(names('Figure', other), ['figure'], other)
})
