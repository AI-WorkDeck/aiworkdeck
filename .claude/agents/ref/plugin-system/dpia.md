# plugin-system / DPIA 工作台

从 `.claude/agents/plugin-system.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 现有插件清单（节选）

**DPIA 工作台（dev-board#1347）**：`official-plugins/dpia-workbench/` 为可选独立 JAR+Web+skill 插件，保留上游 AGPL-3.0-only 来源和报告门槛；`runtime/adapter.mjs` 把 DSH 会话换成 `PluginHost.sessions()`（plugin-api 1.3.0）。宿主 `PluginAgentSessionService` / `PluginAgentSession` 持久化插件+用户+项目绑定，提交走原生 inbox。Web `chat.open` 验证当前项目历史，`ui.openUrl` 只许 HTTPS。AI 只可调用绑定本案/冻结任务的 task，不能代点 UI 人工确认。Node/Python/LibreOffice 由设置与系统路径提供；导出保存到项目。最低宿主 0.65.0，当前源码交付不代表已签名上架或客户端已升级。验证：插件 `build.sh`、`tests/adapter.test.mjs`、上游 Node/Python 测试、宿主 `PluginAgentSession*Test`、`frontend/tests/plugin-sdk/dpia-navigation.test.mjs`；真实渲染使用临时合成 DOCX，模型替身不能称模型联调。详见 `docs/PLUGIN_SPEC.md` §18 及插件 README。

**Windows DPIA 运行环境（dev-board#1394）**：适配器子进程与 Java 环境检测入口都明确设置 `PYTHONUTF8=1`、`PYTHONIOENCODING=utf-8`，前者控制上游默认文件读写、后者控制管道协议；不能只在 CI 设编码来掩盖产品问题。Windows LibreOffice 优先命令行 `soffice.com`，再兼容 `.exe`，显式配置仍受尊重。Windows Server 普通账户实测已发现 `.exe --version` 持续超时、`.com` 正常返回，完整新包回归以验收报告为准。
