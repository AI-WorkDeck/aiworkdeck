# eng-infra / 系统文件关联与打开队列

从 `.claude/agents/eng-infra.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 系统文件关联与打开队列（dev-board#1212）

`desktop/main/open-paths.js` 接 macOS `open-file`、Windows 初次 argv 与 `second-instance`，主进程保留 FIFO 请求直到渲染层 ACK。`host.menu.openPathsReady()` 只在工作台 mounted 且标签恢复完成后调用；每条 `open-path` 的 `requestId` 在前端处理/显示错误后由 `ackOpenPath` 确认。hash 导航和重复 ready 不重投在途请求，真正 reload/crash/换窗重投未确认队首。窗口最小化不能注销仍存活的工作台保存出口。

mac 的 `build.mac.fileAssociations` 用 `rank: Alternate`；Windows 在 `build/win/file-associations.nsh` 仅写本应用 ProgID、OpenWithProgids 和 Capabilities。**不要改成 electron-builder 24 的顶层 fileAssociations**：该版本 NSIS 内置宏会写扩展名默认值。安装/升级只登记候选，默认打开程序由用户选择；卸载只移除本应用登记。关联名单须与真实文件预览类型一致。

Windows 实机门：`desktop/scripts/test-file-associations.ps1` 在一次性 Actions runner 上执行安装→改默认→重装→卸载，验证 17 类候选、已有默认与 UserChoice 保留。electron-builder 26 用 NSIS `GetDParameter` 读取 `/D=` 至命令行末尾，带空格路径也必须不加引号且 `/D=` 放最后；候选首装工具 `installed-electron-helper.mjs` 与 `test-file-associations.ps1` 遵守该规则。旧 0.75.7（electron-builder 24）升级基线仍用 StdUtils 重读 `/D`，`test-full-upgrade.ps1` 给旧包安装路径加引号，不可套用到新候选。其捆绑 NSIS 3.0.4.1 的 `DeleteRegKey /ifempty` 只检查子键，不检查命名值；**不得用它清理共享 OpenWithProgids 键**，只删本应用的值。该错误由真实重装门发现；模拟器须覆盖卸载后重装，不能把 `/ifempty` 当作无操作。

回归：`desktop/tests/open-paths.test.js`、`file-associations.test.js`。`frontend/tests/desktop-e2e/local-files.mjs` 用全新 home/profile/H2/storage/端口测试源码 Electron 的冷启动队列、同名异目录、原位保存、PDF/Word；先构建 H5/editor/backend 并准备本地 LOWA 资源，`JAVA_HOME=<JDK21> node frontend/tests/desktop-e2e/local-files.mjs`。它注入原生打开事件，不能替代正式安装包的 Finder/Windows 打开方式验收。
