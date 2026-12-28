# plugin-system / 「不给 AI 看」：插件与宿主服务

总契约见 `ref/ai-chat/ai-blocked-files.md`，这里只写本领域的部分。

## 「不给 AI 看」与插件（dev-board#2801）
契约见 `ref/ai-chat/ai-blocked-files.md`。插件的前端和后端都算 AI 一侧：清单里这份文件只显示「一份不给 AI 看的文件（编号）」，正文、字节、OCR、建链和编辑器命令都拒绝；`ui.openFile` 照常（那是律师在点）。例外是脱敏面板走的宿主服务 `sensitive`：律师面板认得原件；AI 发起时一律各类全遮、例外词不生效、预览不回正文。`sensitive.redact` 成功后宿主调 `actions.redacted`，由工作台问律师一次「原件还给不给 AI 看」，插件不参与、也收不到回答。
宿主服务的返回统一在 `HostServiceRegistry.invoke` 出口遮掉被标记文件的名字（按这次调用传入的项目算，它可能不是当前打开的那个），新服务不用自己遮名，正文仍要自己先判断。
