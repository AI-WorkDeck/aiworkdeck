# doc-editor / 引擎构建、版本与分发

从 `.claude/agents/doc-editor.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## Calc 标题与输入时钟候选（dev-board#1509 / #1511）

当前正式基线是 **24.2.8-zh-r17**（mac/linux，2 GB，含 PPT 母版/版式保存修复；r16/r16-1g 保留作回退，含 Emscripten #26582 补丁修 dev-board#2545 启动/打开文档偶发死锁；r14 留在架上作回退）与 **24.2.8-zh-r17-1g**（Windows 与网页 demo，1 GB），分平台规则见本段后半「r14」一句。r12 为 **24.2.8-zh-r12**（A1 dev-board#1939，0.95 起打包；= r11 + 引擎堆 1 GB→2 GB（TOTAL_MEMORY=2GB，不开内存增长）+ 导出 `_emscripten_get_sbrk_ptr`，worker `get_engine_heap` 由此 O(1) 读堆顶（method sbrk；r11 回退高水位扫描 method scan）；验证见 `tests/lowa-e2e/heap-above-1g.mjs` 与 heap-edit-cycles。**Windows（AWD 与 KW）和网页 demo 仍用 r11**：V8 在 Windows 上为固定共享 wasm 内存整块提交 commit（1 GB 约 1,050 MB/渲染进程，2 GB 约 2,080 MB），由 `desktop/scripts/fetch-lowa-assets.js` 的 `engineBaseFor()`（win32 把 -zh-r12/ 换成 -zh-r11/）与 `demo/tools/lowa-pin.sh` 同一规则选取，改引擎版本时两处一起看）。**r14（dev-board#2210，GM 定 2026-12-19）分平台**：mac/linux 用 2 GB 的 **24.2.8-zh-r14**，Windows（AWD 与 KW）和网页 demo 用同一棵树 1 GB 重链接的 **24.2.8-zh-r14-1g**（winpc 实测 2 GB 每个浏览器约多 1 GB private bytes，1 GB 版与 r11 持平）。`engineBaseFor()` 与 `lowa-pin.sh` 把 r12 换成 r11、r14 及以后换成同号 `-1g`（`desktop/tests/fetch-lowa-assets.test.js` 守着）。两种都在取件时经 `desktop/scripts/lowa-js-patches.js` 的 `stripEmbindLeakWarning` 打 soffice.js 补丁；格式刷竞争（dev-board#2196）由 #2394 修掉后，r11 与打补丁的 r14 交替 20 轮均 0 失败。heap-edit-cycles 的堆上限按所测引擎 soffice.js 自己的 INITIAL_MEMORY 判（1 GB 或 2 GB），不认环境变量。r11 为 **24.2.8-zh-r11**（E1，0.92 起打包；= r10 + zh-TW 界面语言包，构建分支 engine/e1-zh-tw，启动冒烟 40/40、lowa-e2e 610/0；r10 留在架上作回退）。r10 为 **24.2.8-zhcn-r10**（2026-11-13 发布，0.86 起打包；= r8 配方 + Emscripten #28186 代理死锁回移补丁 `desktop/lowa-build/patches/apply-emscripten-patches.py`，修启动偶发挂住；四个产物 SHA 与验证见 `desktop/lowa-build/RECIPE.md`；r8 留在架上作回退，切回只改 desktop-build.yml / model-matrix.yml 的 LOWA_BASE_URL）。任何重编引擎发布前必须跑启动冒烟 ≥40 次（不能只看 run.mjs）。下文历史段落的 r5/r6 描述不能当作当前未完成清单。

Calc 行列标题由原生 `ScHeaderControl` 绘制，字体在构造时缓存，CSS 与事后 UNO `ApplicationFont` 设置不能可靠替换。构建补丁将标题字体设为包内 Liberation Sans 9pt，经 VCL 设备DPI换算；在 Paint 中用独立 StyleSettings 副本映射产品深浅令牌，以现有 `AppBackground` 判主题，不修改正文格式或全局Qt调色板。高对比保留原生路径；这不等于滚动条/菜单等全部Qt chrome已深色化。`Color(sal_uInt32)` 在该基准可为 consteval，动态主题须写成 `dark ? Color(常量) : Color(常量)`。

Qt WASM 的鼠标/滚轮分支把 `emscripten_date_now()` 纪元毫秒 double 传给32位ulong，存在越界转换；候选改用Qt自带的无timestamp重载和应用QElapsedTimer。**原生源码并非字面传零**。`apply-qt-patches.py` 钉死qtbase SHA并在configure前执行。旧r6的真实同点慢击会误选整词；生产`zetaOfficeSelectionDrag`远点点击补偿仍保留。新旧对照入口：`test:lowa-mouse-clock`（`LOWA_MOUSE_CLOCK_DRAG=1`另验取消补偿的测试构建）及`test:lowa-calc-chrome`。补丁单测不能代替实际编译、像素与交互结果。

## 关键文件（节选）

**引擎构建与分发**
- `desktop/lowa-build/`：README.md（为什么自建 zh-CN）、RECIPE.md（精确配方+产物 sha256）、mega-build.sh（裸机全自动构建，PHASE_1..7）、autogen.input、patches/（两阶段 zh-CN 焙入 + ZZZ-aiworkdeck-locale-zh-CN.xcd 默认 ooLocale）。
- `desktop/scripts/fetch-lowa-assets.js` — 构建期下载 LOWA 运行时 + OFL CJK 字体到 `frontend/dist/zetaoffice/lowa/`，写 `.encodings.json`（brotli 侧车）；自动检查另设 `LOWA_ENGINE_COPY`，先从 GitHub 副本取并核对 `demo/lowa-engine.sha256.json`，不符再走 `LOWA_BASE_URL`（dev-board#2971，换版本先传副本，步骤见 `desktop/lowa-build/README.md`）；`LOWA_BASE_URL` 指自托管引擎（`https://www.aiworkdeck.com/lowa-engine/24.2.8-zhcn-r5/`，2026-09-11 起（v0.41.0）；r5 = r4 + 原生审阅补丁 0003（`AwdReviewGeometry`/`AwdReviewSidebarWidth`、外部审阅区命中测试越界修复），wasm.br 45.5MB、data.br 20.9MB，metadata 1935 文件与 r4 一致；r4 保留在架作回退。此前 r4：2026-08-07 起；r4 = r3 + Impress/Draw/Math 进包（--with-wasm-module=calc writer impress），wasm.br 42.5MB(+23%)、data.br 18.6MB；r3 保留在架作回退，desktop-build.yml 一行切换）。
- `desktop/scripts/lowa-selfhost.md` — 自托管流程文档。

## 修订视图三态与对应 .uno: 命令（dev-board#368）（节选）

- **`mega-build.sh` 自己写 autogen.input**，必须带 `--with-wasm-module=calc writer impress`（与 `autogen.input` 一致）：2026-09-11 第一版 r5 产物漏了这行，soffice.data 只有 1656 个文件（r4 为 1935），`simpress/sdraw/smath` 全缺，PPTX 编辑与 `slide_*` 原语会全挂。验收新引擎先比 metadata 文件数与 `simpress` 条目。

## r17 PPT build acceptance

`desktop/lowa-build/R17.md` records the reviewed patch order and remaining prompt/import limitations. `tests/lowa-e2e/ppt-r17.mjs` checks two actual saved packages per synthetic deck against reviewed structural expectations. `PRESERVATION_ENGINE=r17` selects the repaired template-text contract in `saved-text-preservation.mjs`; r17 is the default preservation profile. For rollback to the retained r16/r16-1g artifacts, revert the four workflow pins and fetch guidance together and set PRESERVATION_ENGINE=r16; the r16 demo hash entry remains. This switch must not merge before both variants are published and independent app review passes.
