<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# 本目录第三方来源说明 / Third-party provenance

仓库根 `LICENSE` 是 AGPL-3.0。本目录里**不是**全部按 AGPL 发布，这份文件逐个交代。

## `zeta.js` — allotropia/zetajs 上游原文（MIT）

| 项 | 值 |
|---|---|
| 上游仓库 | https://github.com/allotropia/zetajs |
| 上游路径 | `source/zeta.js` |
| 许可 | MIT（文件头 `SPDX-License-Identifier: MIT` 即上游原样，**不要改**） |
| 引入时间 | 2026-06-22，PR #44（commit `ff7bfabd`，LibreOffice 迁移 Phase 0） |
| 对应上游版本 | **版本待补**。引入时未记录上游 tag/commit，文件头也没有版本标记。 |

对应引擎世代的线索（引擎与 zeta.js 必须同代，见 `desktop/lowa-build/RECIPE.md`）：

- LibreOffice core 分支 `distro/allotropia/zeta-24-2`（rev `dced3bc71`）
- emscripten fork `allotropia/emscripten` 分支 `fixed-3.1.65`
- qt5 `allotropia/qt5` 分支 `5.15.2+wasm`

也就是说这份 `zeta.js` 属于 zetaoffice / LibreOffice 24.2 那一代。日后如需精确回溯，
按上述 core 分支的时间点去 `allotropia/zetajs` 找同期提交。

### 我们对 `zeta.js` 的本地改动

上游原文之外有五处改动，仍在 MIT 之下：

- 2026-08-01，PR #230（commit `c7402cb4`）：`translateTypeDescriptionAndDelete` 补
  `TypeClass.TYPEDEF` 分支，解析 typedef（如 `com.sun.star.util.Color = long`）到被引用类型，
  对齐更新的上游实现。不打这个补丁，任何带 typedef 成员的 struct
  （`BorderLine2.Color` -> `TableBorder2`）双向编组都会报 "bad type description"。
  共 11 行，见该 commit 的 diff。
- 2026-11-12，office-tier1 O8b：`translateFromEmbind` / `translateToEmbind` 的 SEQUENCE 分支对
  `sequence<byte>` 走快路径，逐字节直接拷贝，不再每个字节递归做一次类型分派（字节在两个方向本来就原样透传，
  结果等价）。每次导出（自动保存）和打开都过这里：导出 5 MB 演示文稿 ~1.0 s → ~0.33 s，14 MB 演示文稿
  ~2.6 s → ~0.72 s。代码处有 `Local change` 注释。
- 2026-11-14，R-086（引擎 OOM）：`proxy()` 注册 FinalizationRegistry 时带上注销令牌，并在 `zetajs` 上加
  `release(prox)`（立即释放代理持有的原生对象，返回是否真的释放）与 `liveProxies()`（活代理计数，测试用）。
  上游只靠 V8 GC 触发 FinalizationRegistry 释放，而 office worker 的 JS 堆小到几乎不触发 GC，长文档每次重建
  段落索引造的上千个代理全部堆在固定 1 GB 的引擎堆里。调用方必须拥有该代理；释放后再用会抛错。
  代码处有 `Local change` 注释。
- 2026-12-31，dev-board#3159：`proxy()` 按接口名记住成员表（`readInterface` / `interfaces`）。上游每造一个代理都用类型反射
  把它的几十个接口重读一遍，文档模型约 1.6 ms、一个域或一处修订约 0.3～0.5 ms（记住之后 0.2 ms 与 0.1 ms，安装包所用引擎实测）；打开、保存时成百地造。接口类型在引擎运行期间
  不会变，读一次即可。成员、顺序、可写性与逐次反射一致，由 `tests/lowa-e2e/proxy-members.mjs` 守。代码处有 `Local change` 注释。
- 2027-01-01：`keepStack` 包住 `invokeMethod` / `invokeGetter` / `invokeSetter`。引擎里抛出的 UNO 异常到了 JS，中间的 wasm
  帧没走收尾，栈指针停在抛出的地方；每次至少 368 字节收不回，引擎线程的栈只有 128 KB，漏完引擎就中止。现在出错时把栈指针放回
  这次调用进来时的位置，再照旧抛出。用引擎 `soffice.js` 自带的 `stackSave` / `stackRestore`。由
  `tests/lowa-e2e/engine-stack-kept.mjs` 守。代码处有 `Local change` 注释。

**不要给 `zeta.js` 加我们自己的版权头，也不要把它挪出本目录**：它是上游原文（加一处对齐上游的修复、一处字节序列快路径、代理显式释放、接口成员表缓存和出错时还原栈指针），
且引导器按相对路径取它——`frontend/src/composables/zetaOfficeBoot.js` 的默认值
`zetaJsUrl = './zeta.js'`，`frontend/src/zetaoffice/editor-main.js` 也只在 URL 参数缺席时回落到它。
本目录是 publicDir，文件原样进产物，路径就是运行期路径，挪走等于加载失败。

## `office_thread.js` — 我们自研（AGPL-3.0-or-later AND MIT）

早期骨架（worker 装载、消息分发、少量示例式片段）来自 allotropia/zetajs 的
`simple-examples` + `web-office` 示例（MIT）；此后长到 6800 余行，主体是本项目自研的
UNO 原语实现，以 AGPL-3.0-or-later 发布。双段声明见该文件头。

## `house-default.js` / `house-default.json` — 我们自研

律所标准格式（HOUSE profile）。唯一出处是
`backend/src/main/resources/style-profiles/house-default.json`，由
`frontend/scripts/sync-house-profile.mjs` 复制过来（勿手改），随仓库按 AGPL-3.0 发布。

## 构建产物

本目录是 `vite.zetaoffice.config.js` 的 publicDir（root = `frontend/src/zetaoffice`），
目录内文件会原样拷进 `dist/zetaoffice/`，本文件也随之发布，这正是我们想要的：
分发出去的编辑器产物旁边就带着上游溯源说明。
