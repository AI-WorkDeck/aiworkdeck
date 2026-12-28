# eng-infra / 前端构建：uni-h5 补丁、语言包与业务插件包

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 发版链路（节选）

6.5.3. **`uni-h5` 补丁（`frontend/scripts/patch-uni-h5-scrollview.mjs` + frontend `package.json` 的 `postinstall`，dev-board#349）**：
   （同一脚本另守 `findUniTarget`：按钮点了就被移除时，外层 view 找 UNI- 元素找到 null 会抛 `tagName` 错，dev-board#2588。）
   uni-h5 的 scroll-view 在 `onMounted` 里排一个 `nextTick` 补写 scrollTop/scrollLeft，
   回调对元素 ref **没有空判**；组件在同一批 flush 里被卸载（`v-if` 分支翻转、路由离开）时
   `main.value` 已是 null，控制台常驻两条同根因的错误（`TypeError: Cannot set properties
   of null (setting 'scrollTop')` + 我们 main.js 全局兜底打出的「未处理的 Promise rejection」）。
   补丁给 `uni-h5.es.js`/`uni-h5.cjs.js` 各加三处真值判断（两条 `_scroll*Changed` 的直写 +
   动画分支 `scrollTo` 的入口），锚点在文件内必须唯一，**对不上就 exit 1 让安装失败**——
   升级 `@dcloudio/uni-h5` 后若报「结构已变」，先搜新版的 `_scrollTopChanged` 看是否已自带
   空判，是就删掉补丁与 postinstall 钩子。产物侧靠 `npm ci` 触发 postinstall（ci.yml 的
   frontend job 与 desktop-build.yml 的 Build frontend 步骤都会跑到）。
   回归护栏在 `tests/app-e2e/run.mjs` 结尾：**控制台异常信号整体不判死**（历史噪音多），
   但 `setting 'scrollTop'` 这一条单拎出来判死。

## 语言包按需加载（dev-board#2141）
- `src/i18n/index.js` 只把 zh-CN / en-US（回退链）打进主包；其余 18 种是 `vite.config.js` `manualChunks` 切出的 `locale-<code>` 单个 chunk，首次用到时加载。`main.js` 把首次 `mount` 挂在 `initialLocaleReady()`（最多等 4 s）上，首屏不闪回退语言；热切换等 chunk 到了再切，最后一次请求胜出，加载失败保持原语言。
- 地雷：业务代码**静态 import** 某个非 zh/en 语言文件会把它拉回主包（门户首屏变大）；需要别的语种请走 `ensureLocaleMessages(code)`。uni H5 的构建 target（chrome87/safari14）不支持顶层 await，别在 i18n 里用。Node 测试用 `globalThis.__AWD_LOCALE_GLOB__` / `__AWD_LOCALE_LAZY__` 注入。
- 体积（客户门户 0.94.0 → 本改动）：index chunk 11.1 MB → 1.44 MB（gzip 467 KB）。

## 随包业务插件构建（#1340/#1341，待发版）

frontend build:h5前置build:plugins，8个独立Uni/Vite包输出official-plugins/<id>/web，desktop extraResources只带对应manifest/web。后端通过AI_PLUGINS_BUNDLED_DIR读取只读来源，安装到可写plugins目录；OAuth回调由实际分配的后端端口注入AI_PLUGINS_OAUTH_REDIRECT_URI。纯服务端开发显式指定bundled-dir并先构建。团队服务器（deploy/web、docs/self-hosting.md）同样要设 AI_PLUGINS_BUNDLED_DIR 指向随版本的 official-plugins/，否则浏览器用户没有内置插件（含表格化审阅，dev-board#2506）；Web 版 nginx/demo/serve.mjs 全站 COEP，后端 /api/plugin-web/ 自带 CORP，反代不得剥掉。QA启动后端必须复制jar到隔离runtime后运行，不可直接运行随后会被Maven改写的target jar；同一target目录不可并行package与test。

业务插件包新鲜度（dev-board#2044）：`npm run build:plugins` 给每个包写 `frontend/business-plugin-stamps/<id>.json`（Vite 实际打进包的源文件与内联语言文件的 sha256、package-lock 依赖版本、产物哈希；不放在插件目录里，免得被打进插件 zip）。CI 的 `frontend/tests/plugins/business-bundle-freshness.test.mjs`（也可 `node frontend/scripts/check-business-plugin-bundles.mjs`）在源文件/语言文件/依赖变了而包没重建时失败：改了 frontend/src、plugin-app 或 locales 后要重建对应包、提交新 stamp，并提高插件版本才会推到已安装租户。构建在 node_modules 与 package-lock 不一致时直接报错（主仓 node_modules 曾停在 vue-i18n 11.4.17，打出的包与锁文件不符），请在本树 `npm ci`，不要软链别的 checkout。

### uni H5 动态插槽兼容（dev-board#1679）

锁定的 `@dcloudio/uni-h5-vue` 3.4.21 内置运行时使用三参数 `def(children, "_", type)`，根 `@vue/shared` 3.5 的 helper 则显式将第四参数默认设为 `false`。这会把原本可写的插槽标记变成只读，正式 Windows 验收捕获 `Object.assign` 插槽更新错误，随后工作台导航无法完成；尚未将具体触发组件归因到自绘菜单。保留现有依赖安全升级；`frontend/scripts/patch-uni-h5-slots.mjs` 在 postinstall 对普通 H5 的 ESM/CJS 精确补第四参数 `true`，恢复旧契约。补丁必须唯一匹配、幂等，依赖结构改变时拒绝继续，不能笼统替换所有 `def` 或回退整个 Vue 依赖树。

回归：`cd frontend && node --test tests/build/uni-h5-slots.test.mjs`，以及干净安装后的 H5 构建、Windows 正式安装客户端文件打开/自动保存/重开。未补运行时配新 shared 的失败对照必须保留；源代码单测不替代正式包回归。

## 模型校验与准备阶段取消（2026-10-21，dev-board#1386）（节选）

跨平台 shared 一致性（dev-board#2924）：uni CLI 的 `dist/hbx/alias.js` 会把带正斜杠的 `@vue/shared/dist/shared.esm-bundler.js` 别名指向 uni-cli-shared 自身依赖；原锁文件在那里是 3.4.21。`resolveBuiltIn(path.join(...))` 在 Mac/Linux 命中该别名，在 Windows 因反斜杠绕过它，落到根目录 3.5.44。只查看根 package.json 或不先初始化 CLI alias 的 require.resolve 会漏诊。frontend 顶层显式锁定 shared 3.5.44，按 @dcloudio 包作用域 override 运行时；Vue 3.4.21 的 core/dom/sfc/ssr 编译器保留私有 shared 3.4.21，避免 3.5 移除 makeMap(str, true) 小写语义导致键盘修饰符丢失。postinstall 的 patch-uni-compiler-shared.mjs 将 uni CJS alias 按调用方编译器版本隔离，含 lib/@vue 内置编译器，ESM 运行时入口仍为 3.5.44。回归覆盖 initModuleAlias 前后实际解析、resolveBuiltIn、模板 withKeys 与 Escape 不触发；继续应用 #1679 插槽补丁，升级须同步审查编译和运行时两类契约。

`scripts/vue-shared-gate.mjs` 在主 H5 和业务插件 `writeBundle` 后调用 `check-vue-shared.cjs`，从产物版权版本标记与 Acorn AST 核对四参数 def 的 writable 描述符和真实插槽调用第四参数 true，缺失/旧版/未知分块布局直接失败。桌面 `after-pack.js` 再检查实际复制进 Mac/Windows resources 的 H5；`build-patch-assets.js` 在写包和签名前检查输入 H5。独立入口：`node frontend/scripts/check-vue-shared.cjs <h5-dir>`；回归：`frontend/tests/build/vue-shared-parity.test.mjs`、原插槽运行时测试、桌面 after-pack/build-patch-assets 测试。Acorn 是 frontend 显式构建依赖，打包与上述测试须先 `npm ci` frontend。`.gitattributes` 统一文本 LF；已有原始证据和 vendor 模板保留原字节，跨平台 scope/hash 仍受绝对构建路径影响，不承诺所有前端文件逐字节相同。
