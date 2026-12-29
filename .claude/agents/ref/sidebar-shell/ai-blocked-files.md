# sidebar-shell / 「不给 AI 看」：文件树

总契约见 `ref/ai-chat/ai-blocked-files.md`，这里只写本领域的部分。

## 文件树的「不给 AI 看」（dev-board#2801）
右键「不给 AI 看 / 改回给 AI 看」（显示条件同客户权限那项），文件名旁有标记；流程在 `utils/aiAccess.js`，脱敏后的那一问共用它。打开着的标签也带 `aiBlocked`（`tabSnapshot.js` 的 `FRESH_FILE_FIELDS`，随文件树刷新），编辑器命令据它拦。`awd:open-settings {nav:'memory', service:'project'}` 直接停在本项目的记忆。
