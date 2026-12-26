# plugin-system / 八项业务插件的迁移契约

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 八项业务插件迁移行为契约（2026-10-23，dev-board#1448）

八项为搜索、语音、脱敏、诉讼可视化、日程、收藏夹、剪贴板、解析依据。迁移前后对照和实际验证边界见 `docs/dev-notes/verification/2026-10-23-plugin-parity-1448.md`。宿主活动标签ID通过 `pluginBusinessActions.activeFileId` 供脱敏使用，不等同只允许LOWA的 `getPluginActiveEditor`；归属继续由业务服务查当前项目。依据打开文件走 `insightOpenDoc → openInsightDocFile` 保留右窗行为，项目审查标准不依赖活动文档，坐标只接受编辑器已换算的宿主坐标。

`awd:litviz-restyled` 成功信号按项目转 `files.changed`；顶部 `awd:meeting-recording-stopped` 转权限为speech的空 `speech.stopped`，iframe再唤醒原面板列表监听。绘图换风格等待保存也要纳入try/catch，取消时向原项目发结束信号释放保存屏障。脱敏原API为300000ms，适配器和SDK上限一致，SDK默认仍60000ms。录音停止可等待用户确认付费转写，超出单次RPC时继续查询真实状态；宿主按项目和meetingId保存原停止结果（包括失败时null），不能再次stop或把旧结果当新结果。

日程读取完整目录元数据，不能用SDK对外扁平文件投影；更新时可保留已验证原事项中的软删关联，新关联仍查可见文件。插件TaskDialog在窄iframe中滚动/换行，遮罩低于Uni确认框；动态引用图标必须构建期导入，不能请求后端根/static。随附UI修复必须同步构建并提高插件版本，`PluginBundledInstaller` 仅升级更高版本且带 `.awd-bundled` 的安装，不覆盖独立市场安装或用户卸载记录。
