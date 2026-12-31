# sidebar-shell / 桌面重开恢复

从 `.claude/agents/sidebar-shell.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 桌面重开恢复入口（dev-board#1356）

`restartRecovery.js` 只在桌面冷启动且没有外部打开意图时自动接续一个安全检查点；先导航原项目，等待项目资料/标签快照，再打开原会话和文件。Office 文件必须由相同 fileId 的 LOWA 实例与 executor 报 ready，预览或加载失败不算就绪。其余待恢复任务保留提示条供选择，不轮流切换用户编辑器。用户导航、指针/键盘操作、账户变化和外部打开取消迟到恢复。

`App.vue` 的宿主退出回调先取消启动恢复，经 `desktopQuitGuard.js` 等后端安全暂停，再对所有已注册工作台执行 `flushDirtyEditors` 与标签快照。退出取消恢复原任务。有文档没存上时（dev-board#3139）点名是哪几份，由用户选「留在这里」或「不保存，离开」：选留下就取消退出，选离开只对这一次退出里点过名的编辑器有效，之后又冒出来的没存项再问一次；说不出名字的没存项（例如版本操作正忙）仍然拦住退出。编辑器由 `flushDirtyEditors` 的 `unsaved` 集合经 `registerQuitSave` 带出来，要给退出保存再登记一处编辑器，也得带上它才点得出名。本机服务停着（连不上）时不问「保存版本」，因为存不了，改动都在本机；服务没停、只是没有及时应答时仍取消退出。「重启更新」走同一条路。恢复条件已变时保留检查点并明确提示。成功 ACK 后保持输入遮罩直到主进程隐藏窗口，只有主进程确认取消才解除退出屏障。正常退出契约与安装边界见 ref/ai-chat/conversations-and-runs.md / eng-infra.md。回归为 desktop-quit(-app)、restart-recovery、restart-resume；合成行为测试不代替正式安装包与真实 LOWA 跨升级验收。
