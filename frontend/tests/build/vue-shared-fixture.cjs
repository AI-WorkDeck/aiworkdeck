// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const fs = require('node:fs')
const path = require('node:path')
// Minimal synthetic bundle; actual uni slot updates are tested in uni-h5-slots.test.mjs.
const code = `/** @vue/shared v3.5.44 */
const mark=(object,key,value,writable=false)=>{Object.defineProperty(object,key,{configurable:true,enumerable:false,writable,value})};
/** @dcloudio/uni-h5-vue v3.4.21 */
function initSlots(children,type){mark(children,"_",type,true)}
`
function writeFrontend(dir, source = code) {
  fs.mkdirSync(path.join(dir, 'assets'), { recursive: true })
  fs.writeFileSync(path.join(dir, 'index.html'), '<script type="module" src="./assets/index.js"></script>')
  fs.writeFileSync(path.join(dir, 'assets/index.js'), source)
}
module.exports = { code, writeFrontend }
