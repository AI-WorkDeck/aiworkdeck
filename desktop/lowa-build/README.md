# 自建 zh-CN LibreOffice WASM (LOWA) 引擎 / Self-built Chinese LOWA engine

> Issue #66。**已两次全程验证**（2026-06-26 阿里云杭州、2026-07-02 阿里云新加坡）：
> 真机中文 UI ✅、tooltip 中文 ✅。本目录是**实战验证过的构建系统**，不再是脚手架。
>
> Proven twice end-to-end. Native Chinese UI incl. Qt tooltips, verified in real Chrome.

## 为什么要自建 / Why

上游 `cdn.zetaoffice.net` 的 LOWA 是 `--with-lang=en-US` 单语编译，UI 语言**编译期烧死、
运行期任何注入都无效**（三方实测证伪，详见项目记忆 `lowa-build-and-localization`）。
且 stock emscripten 3.1.65 构建出的 soffice.js 不导出 `FS/callMain/specialHTMLTargets`
（gbuild 里被 QT6 门控），与我们的引导器不兼容——必须用 allotropia fork + 本目录补丁。

## 一条龙构建 / One-shot build

```bash
# 全新 Ubuntu 22.04 VM（≥32 核、≥64GB RAM、~40GB 盘；国际直连，境内到 GitHub 极慢）
scp mega-build.sh patches/apply-source-patches.py patches/apply-qt-patches.py patches/apply-emscripten-patches.py patches/fs-image-patch.py \
    patches/ZZZ-aiworkdeck-locale-zh-CN.xcd root@<vm>:/root/
scp -r patches/ppt-2899 root@<vm>:/root/
ssh root@<vm> 'nohup bash /root/mega-build.sh > /root/mega.log 2>&1 &'
# 轮询：grep -E "PHASE_._DONE|MEGA_" /root/mega.log
# 实测 32C/123G 新加坡 VM：裸机 → 产物全程 40 分钟，零人工干预
# 产物：/root/out/soffice.{js,wasm,data} + soffice.data.js.metadata（+ .gz 便于传输）
```

`mega-build.sh` 编码了全部踩坑成果（阶段标记 `PHASE_1..7_DONE` / `MEGA_FAILED` 便于监控）：

1. apt 依赖 + gcc-12（LO 需 ≥12，Ubuntu 22.04 默认 11）+ **假 `systemd-detect-virt` 绕过
   root 构建检查**（LO 的检查只认容器，KVM 虚机会被拒）
2. **GitHub 镜像**：`git.libreoffice.org`/`gerrit` 在部分云区域不可达 → 全局
   `url.insteadOf` 重定向到 `github.com/LibreOffice/`（core + translations 子模块都吃到）
3. **fork emscripten 安装**（最容易错的一步）：emsdk 装 stock 3.1.65 取 llvm/binaryen/node
   → clone `allotropia/emscripten` `fixed-3.1.65` → 拷 stock 的 node_modules → 版本文件对齐
   `3.1.65` → 手建 `out/*.stamp`（future-dated）绕 bootstrap → 符号链接为 emsdk 活动前端
   → **必须 `export EM_CONFIG=<emsdk>/.emscripten`**（emsdk_env.sh 不导出它，emcc 会找不到
   LLVM_ROOT）→ `emcc --clear-cache` + hello-world 自检
4. qt5（allotropia `5.15.2+wasm`，qtbase）后台编译，与 translations 子模块/源码补丁并行
5. autogen（`--with-lang=en-US zh-CN`，见 `autogen.input`）+ 全量 `make -j`
6. **两阶段 zh-CN 焙入**：先全量 build（instdir 生成 zh-CN 资源但 fs_image 只打包 en-US
   硬编码清单）→ 打 `fs-image-patch.py` + 拷 ZZZ 进 instdir → 删 fs_image 产物重跑 make
   （`$(wildcard)` 解析期求值，instdir 必须已存在，所以必须两阶段）
7. 产物校验（FS 导出、metadata 含 zh_CN .mo×25 + ZZZ）+ sha256 + gzip

## 源码补丁 / Patches（`patches/`，apply-source-patches.py 幂等应用）

| 补丁 | 作用 |
|---|---|
| `EMSCRIPTEN_INTEL_GCC.mk` | **无条件**导出 `FS/callMain/specialHTMLTargets`（上游 QT6 门控，QT5 构建缺失 → 引导器崩） |
| `vcl/qt5/QtInstance.cxx` | **tooltip 中文修复**：`AfterAppInit()` 里 `QFontDatabase::addApplicationFont()` 注册运行期注入的 CJK 字体（`/instdir/share/fonts/truetype/AAA-CJK.ttc`），把其 family 追加为 QApplication + `QTipLabel` 字体回退。Qt 原生 QToolTip 绕过 VCL/fontconfig，不打此补丁 tooltip 中文全是方框 |
| `sw/source/core/text/frmpaint.cxx` | **表格内删除线边距锚点修复**：`ShowChangesInMargin` 通过 `FindTabFrame()` 锚定到外层表格左边界，避免表格单元格内删除修订文字盖在相邻单元格上 |
| `desktop/source/lib/init.cxx` 等（`#1371`） | **WASM/LOK 稳定性与无弹窗 UNO 接口**（源自 ElyOffice `0.1.8` Tier A 补丁集，详见 [`ELYOFFICE_PATCH_AUDIT.md`](ELYOFFICE_PATCH_AUDIT.md) 与 `upstream/elyoffice/`）：JSDialog 激活时将 `unoCommand` 路由回文档 Frame、跳过已销毁 weld 控件、空字体列表回退保护，以及 `.uno:PageSize` / `ChapterNumberingDialog` / `FootnoteDialog` / `LineNumberingDialog` / `WordCountDialog` / `OutlineBullet` 的直接参数与 JSON 状态接口 |
| `CustomTarget_emscripten_fs_image.mk` / `fs-image-patch.py` | 把 zh-CN（25 .mo + 4 registry xcd + ZZZ）打进 `soffice.data`，并支持剥离 WASM 下无 Python 运行时的 `Lightproof.py` 语法检查器及非 `zh`/`en` 拼写词典以精简镜像体积 |
| `ZZZ-aiworkdeck-locale-zh-CN.xcd` | 设默认 `ooLocale=zh-CN`（语言包只注册不设默认） |

完整增量记录见 `RECIPE.md`（含产物 sha256、工具链精确版本、每个坑的因果），ElyOffice 51 个上游补丁的逐项审计见 [`ELYOFFICE_PATCH_AUDIT.md`](ELYOFFICE_PATCH_AUDIT.md)。

## 原生审阅区 / Native review gutter (#587)

`upstream/0003-native-review-geometry-and-gutter.patch` 对应
`apply-source-patches.py` 中的 Writer 审阅补丁，基于 core
`dced3bc711d18407a2cc2400eb46e8261b663d95`。前端不再通过逐点反查文本来计算位置。
Writer 提供页面与锚点；卡片直接使用同一套文档坐标和滚动区域。

The Writer patch exposes existing layout geometry. Review cards share the native
page gutter and scroll coordinates; they do not reverse-hit-test text positions.

| 属性 / Property | 契约 / Contract |
|---|---|
| `AwdReviewGeometry` | 只读 JSON，`version: 1`、`unit: "twip"`；物理页码、纸张边界、侧边审阅区宽度及修订/批注锚点。最多各 500 条，不计算未使用的整段选区矩形。不可定位的条目明确返回 `available: false`。 |
| `AwdReviewSidebarWidth` | 当前视图的审阅区宽度，单位为 100% 缩放下的 96-DPI 像素。正值（钳位到 180–10000）由 Writer 预留页面侧边区域并隐藏原生批注窗口；0 恢复原生批注。改宽度会重排但锁定可视区，不滚动文档。不是文档内容或持久配置。 |

批注以 `Name` 匹配；新建批注名称为空时使用 UNO `ParaId`（原生 PostIt ID 的十六进制值）
与几何数据中的数字 `id` 匹配，不以枚举次序猜测。插入修订继续在正文中标记，删除与格式
修订按选择显示在侧边。没有上述接口的旧引擎保留原生批注和正文修订显示，不预留空白列。

Comments match by name, or by the native PostIt ID exposed as `ParaId` when an
unsaved comment has no name. Older engines retain their native review display.

外部审阅区开启时，即使文档没有批注 `HasNotes()` 也为真，但原生侧栏的点击命中、
滚动箭头与滚动条（`IsHit`、`ScrollbarHit`、`ShowScrollbar` 等）一律直接返回，
按页号访问 `mPages` 的函数都先查边界：无批注文档里 `mPages` 不随新增页面同步，
否则回车新建一页后点击该页会越界读取。

With the external gutter on, native sidebar hit-testing and scrolling return
early, and every page-indexed `mPages` access is bounds-checked.

变更后需同时运行 `frontend/tests/lowa-e2e/word-review.mjs`（DPR 1 和 2）、
`reject-once.mjs`、`revision-snapshot.mjs`、`comment-snapshot.mjs` 和
`review-performance.mjs`；旧引擎兼容性单独用 `review-compatibility.mjs` 验证。
源码补丁能应用、模拟坐标测试通过，都不能代替重编引擎后的实际运行验证。

Run the native review, one-click rejection, snapshot and performance tests against
the rebuilt engine. Patch application and mocked geometry tests are insufficient
evidence of native runtime correctness.

## 消费产物 / Consume

### 换引擎版本的顺序 / Order of steps for a new engine version

自动检查先从本仓 GitHub Releases 上的副本取引擎（`LOWA_ENGINE_COPY`），取不到或哈希不符再走官网地址；
从 GitHub 的运行机取官网要 5–24 分钟，常把 30 分钟限时的 Quickstart 拖到超时（dev-board#2971）。所以**改版本指针之前先传新副本**。
漏了这步检查仍能跑，只是退回慢路。

1. `bash deploy/publish-lowa-engine.sh publish / verify`，发到官网两台机；2 GB 与 `-1g` 两套都要。
2. 两套各建一个 prerelease，标签为 `lowa-engine-<版本>`，文件从官网公开地址取回后原样上传（`.wasm` / `.data` 是 brotli 字节，不要解压）：

   ```bash
   V=24.2.8-zh-rNN        # 再用 24.2.8-zh-rNN-1g 做一遍
   mkdir "engine-$V" && cd "engine-$V"
   for f in soffice.js soffice.wasm soffice.data soffice.data.js.metadata; do
     curl -fO "https://www.aiworkdeck.com/lowa-engine/$V/$f"
   done
   gh release create "lowa-engine-$V" soffice.* -R AI-WorkDeck/aiworkdeck --prerelease --latest=false \
     --target <已在 master 上、含该引擎补丁且没有 v* 标签的提交> \
     --title "Document editor engine files $V (for automated checks and development)" --notes-file <说明>
   ```

   说明照抄上一版 `lowa-engine-*` 的写法：英文，写明是引擎副本而不是安装包、每个文件的 SHA-256、许可证与源码位置。
   `--prerelease --latest=false` 不能省：桌面更新和官网下载页读「最新版本」，预发布不会进去。已发布的副本不覆盖，内容变了就换版本号。
   这两个参数管不到 GitHub 自动生成的更新说明：它可能把引擎预发布当成上一个版本，漏掉大半 PR。所以 `desktop-build.yml` 发布时
   用 `desktop/scripts/previous-release-tag.js` 明确指定上一个正式产品版本，找不到就停下；不要去掉这一步。
3. 把两套的哈希写进 `demo/lowa-engine.sha256.json`，记的是取件后落盘的文件（`soffice.js` 打过补丁，与上传的原件不同）：

   ```bash
   LOWA_BASE_URL="https://www.aiworkdeck.com/lowa-engine/$V/" node desktop/scripts/fetch-lowa-assets.js
   (cd frontend/dist/zetaoffice/lowa && shasum -a 256 soffice.* .encodings.json)
   ```

4. 改 `desktop-build.yml`、`ci.yml`（两处：`lowa-roundtrip` 与 `lowa-long-replace`）、`lowa-bench.yml`、`model-matrix.yml` 的 `LOWA_BASE_URL`。副本地址由脚本按版本号拼出，不用改；
   清单漏了哪一套，`desktop/tests/fetch-lowa-engine-copy.test.js` 会红。

`v*` 标签的发版构建、手动触发的 clean 包和 `brand-desktop.yml` 不用副本，只走 `LOWA_BASE_URL`。

### Calc 标题与 Qt 输入时钟候选（#1509 / #1511）

本轮范围与近期未并入项见 [重烧复核](REBUILD-2026-10-26.md)。
`mega-build.sh` 现钉死 core、Qt5、emscripten fork 和 emsdk 源码提交；
新增的 `patches/apply-qt-patches.py` 须与其他构建脚本一起上传到 `/root/`。
它在 Qt 子模块初始化后、configure 前修正鼠标及滚轮的计时来源，并让窗口命中尊重输入透明标记。
已有 Qt 安装目录会拒绝继续，避免静默链接旧库；使用干净构建目录。

表头补丁只修改 Calc 的 `ScHeaderControl`：包内 Liberation Sans 9pt、
与产品令牌一致的局部深浅配色。没有改动正文/单元格格式或全局 Qt 调色板。
正式 wrapper 的旧引擎点击补偿仍保留。

#1515 补充修复在 WASM 的真实 tooltip frame 上保留输入透明语义，配合 Qt 命中补丁，
让尺寸提示框显示时不截走拖动。不能统一跳过 `Qt::ToolTip` 类型：LO 的交互式下拉框也用此类型。

构建后使用 `LOWA_ENGINE_DIR` 指向候选产物，运行
`npm run test:lowa-calc-chrome` 与 `npm run test:lowa-mouse-clock`；
`LOWA_MOUSE_CLOCK_DRAG=1` 另跑生产补偿及测试专用取消补偿的拖移/撤销。
默认检查产品裸画布下真实行列拖动、反向缩小、撤销、双击与重开；
`CALC_HEADER_NATIVE_CHROME=1` 才额外打开原生菜单/工具栏用于对照。
仅在样式诊断时用 `CALC_HEADER_RESIZE=0` 明确跳过，结果中会记录 SKIP。
首个 r7 候选仍复现顶部提示框截获输入，补充候选必须在相同裸画布路径通过；
不得仅隐藏提示框或改变布局避开失败。
`node frontend/tests/lowa-e2e/native-font-popup.mjs` 另用真实鼠标选择原生字体下拉项、检查单元格格式与撤销，
防止误伤同属 `ToolTip` 类型的交互窗口。该测试用 UITest 读取原生控件几何，不调用其动作 API；
UITest 可能关闭控件双缓冲，因此这项只作输入回归，不用来证明标题像素或渲染性能。
两项样式/慢击断言须先在旧 r6 失败再在新引擎通过。具体产物与实际验收
结果写入 `RECIPE.md`；没有真实结果的候选不能替换默认引擎地址。

```bash
# PR #68 的 LOWA_BASE_URL 机制（file:// 或 https://）：
cd frontend && npm run build:zetaoffice   # 注意会清空 dist/zetaoffice/lowa
cd ../desktop && LOWA_BASE_URL=file:///path/to/out/ node scripts/fetch-lowa-assets.js
# 验证（真 Chrome，headless 不渲染 canvas）：COOP/COEP 服务 dist/zetaoffice，
# 开 editor.html?verify=1&lowa=<同源>/lowa/ → 菜单/对话框中文 + 悬浮按钮 tooltip 中文
```

长期方案：产物传 OSS/静态服务器，CI 以 `LOWA_BASE_URL=https://...` 焙进安装包。

## 工具链版本（务必对齐，改版本≈重新踩坑）

| 组件 | 源 | 版本 |
|---|---|---|
| LibreOffice core | github.com/LibreOffice/core（镜像） | `distro/allotropia/zeta-24-2` |
| emscripten | github.com/allotropia/emscripten | `fixed-3.1.65`（**fork，非 stock**） |
| qt5 | github.com/allotropia/qt5 | `5.15.2+wasm` |
| gcc（宿主） | Ubuntu 22.04 apt | gcc-12 |
