// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import {assertFixtureMasterText} from '../lowa-e2e/fixtures/presentation-text-contract.mjs'
function saved(){const parts={'ppt/slideMasters/slideMaster1.xml':['合成律所 master firm','自定义页脚 master footer']};for(let n=1;n<=11;n++)parts[`ppt/slideLayouts/slideLayout${n}.xml`]=n===1?['合成律所 layout firm','自定义页脚 layout footer','自定义提示 layout prompt']:[];return {parts}}
test('r17 preserves layout prompt through both saves; only exact master prompt loss stays pinned',()=>{
 for(const n of [1,2])assertFixtureMasterText(saved(),n,'r17')
 for(const mutate of [s=>s.parts['ppt/slideMasters/slideMaster1.xml'].push('自定义提示 master prompt'),s=>s.parts['ppt/slideLayouts/slideLayout1.xml'].pop(),s=>s.parts['ppt/slideMasters/slideMaster2.xml']=[],s=>s.parts['ppt/slideLayouts/slideLayout2.xml'].push('unexpected')]){const s=saved();mutate(s);assert.throws(()=>assertFixtureMasterText(s,2,'r17'))}
})
