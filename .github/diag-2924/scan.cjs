// Scan built h5 assets for the bundled @vue/shared def signature and slot flag call
const fs = require('fs'), path = require('path')
const dir = process.argv[2]
const out = []
for (const f of fs.readdirSync(dir)) {
  if (!f.endsWith('.js')) continue
  const s = fs.readFileSync(path.join(dir, f), 'utf8')
  const slot = s.match(/[\w$]+\([\w$]+,"_",[\w$]+(,!0)?\)/g)
  const def = s.match(/configurable:!0,enumerable:!1,writable:[\w$!0-9]+,value:[\w$]+/g) || s.match(/configurable:!0,enumerable:!1,value:[\w$]+/g)
  if (slot || (def && /"_"/.test(s))) out.push({ f, slot: slot && slot.slice(0, 5), def: def && def.slice(0, 3) })
}
console.log(JSON.stringify(out, null, 1))
