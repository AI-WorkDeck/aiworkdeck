// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { assertFixtureMasterText, presentationStories } from '../lowa-e2e/fixtures/presentation-text-contract.mjs'

function savedFixture() {
  const parts = {}
  for (let n = 1; n <= 11; n++) parts[`ppt/slideMasters/slideMaster${n}.xml`] = [
    '合成律所 master firm', '自定义页脚 master footer',
  ]
  for (let n = 1; n <= 11; n++) parts[`ppt/slideLayouts/slideLayout${n}.xml`] = ['Click to edit Master title style']
  parts['ppt/slideMasters/slideMaster1.xml'].push('合成律所 layout firm', '自定义页脚 layout footer')
  parts['ppt/slides/slide1.xml'] = ['重复短语', '目标三日']
  parts['ppt/notesSlides/notesSlide1.xml'] = ['保留备注']
  return { parts }
}

test('the exact known fixture result is accepted, but any additional loss or new text fails', () => {
  assertFixtureMasterText(savedFixture(), 2)
  for (const text of ['合成律所 master firm', '自定义页脚 master footer', '合成律所 layout firm', '自定义页脚 layout footer']) {
    const data = savedFixture()
    const p = data.parts['ppt/slideMasters/slideMaster1.xml']
    p.splice(p.indexOf(text), 1)
    assert.throws(() => assertFixtureMasterText(data, 2), { code: 'ERR_ASSERTION' }, text)
  }
  const data = savedFixture()
  data.parts['ppt/slideMasters/slideMaster1.xml'].push('unexpected authored text')
  assert.throws(() => assertFixtureMasterText(data, 2), { code: 'ERR_ASSERTION' })
})

test('fixing either pinned prompt loss requires removing or updating the fixture pin', () => {
  const one = savedFixture()
  one.parts['ppt/slideMasters/slideMaster1.xml'].push('自定义提示 layout prompt')
  assertFixtureMasterText(one, 1)
  one.parts['ppt/slideMasters/slideMaster1.xml'].push('自定义提示 master prompt')
  assert.throws(() => assertFixtureMasterText(one, 1), { code: 'ERR_ASSERTION' })
  const two = savedFixture()
  two.parts['ppt/slideMasters/slideMaster1.xml'].push('自定义提示 layout prompt')
  assert.throws(() => assertFixtureMasterText(two, 2), { code: 'ERR_ASSERTION' })
})

test('slide body and notes are outside the fixture allowance, even for a built-in prompt string', () => {
  const before = savedFixture(), after = savedFixture()
  after.parts['ppt/slides/slide1.xml'][0] = 'Click to edit Master title style'
  assert.notDeepEqual(presentationStories(after), presentationStories(before))
  after.parts['ppt/notesSlides/notesSlide1.xml'] = ['changed notes']
  assert.notDeepEqual(presentationStories(after), presentationStories(before))
})

test('moving text between parts or removing a part fails even with unchanged pooled counts', () => {
  const moved = savedFixture()
  moved.parts['ppt/slideMasters/slideMaster2.xml'].push(moved.parts['ppt/slideMasters/slideMaster1.xml'].pop())
  assert.throws(() => assertFixtureMasterText(moved, 2), { code: 'ERR_ASSERTION' })
  const missing = savedFixture()
  delete missing.parts['ppt/slideLayouts/slideLayout11.xml']
  assert.throws(() => assertFixtureMasterText(missing, 2), { code: 'ERR_ASSERTION' })
})
