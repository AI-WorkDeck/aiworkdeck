// Diagnostic for dev-board#2924: which @vue/shared does uni resolve?
const fs = require('fs'), path = require('path')
const root = process.cwd()
const ver = p => { try { return JSON.parse(fs.readFileSync(path.join(p, 'package.json'))).version } catch { return null } }
console.log('node', process.version, process.platform, 'cwd', root, 'realpath', fs.realpathSync(root))
console.log('root @vue/shared', ver(path.join(root, 'node_modules/@vue/shared')))
console.log('uni-h5-vue nested', ver(path.join(root, 'node_modules/@dcloudio/uni-h5-vue/node_modules/@vue/shared')))
console.log('uni-h5 nested', ver(path.join(root, 'node_modules/@dcloudio/uni-h5/node_modules/@vue/shared')))
process.env.UNI_PLATFORM = 'h5'
process.env.UNI_INPUT_DIR = path.join(root, 'src')
const shared = require(require.resolve('@dcloudio/uni-cli-shared', { paths: [path.join(root, 'node_modules/@dcloudio/vite-plugin-uni')] }))
const paths = shared.getBuiltInPaths()
console.log('getBuiltInPaths', JSON.stringify(paths, null, 1))
const r = shared.resolveBuiltIn(path.join('@vue/shared', 'dist/shared.esm-bundler.js'))
console.log('resolveBuiltIn(@vue/shared)', r)
console.log('resolveBuiltIn(@vue/shared posix)', shared.resolveBuiltIn('@vue/shared/dist/shared.esm-bundler.js'))
for (let i = 0; i < paths.length; i++) {
  try { console.log(' single path', i, require.resolve('@vue/shared/dist/shared.esm-bundler.js', { paths: [paths[i]] })) } catch (e) { console.log(' single path', i, 'ERR') }
}
const runtime = fs.readFileSync(path.join(root, 'node_modules/@dcloudio/uni-h5-vue/dist/vue.runtime.esm.js'), 'utf8')
console.log('runtime slot patched', runtime.includes('def(children, "_", type, true);'))
