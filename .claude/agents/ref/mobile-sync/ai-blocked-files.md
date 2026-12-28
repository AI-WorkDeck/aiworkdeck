# mobile-sync / 「不给 AI 看」：手机与云端备份

总契约见 `ref/ai-chat/ai-blocked-files.md`，这里只写本领域的部分。

## 「不给 AI 看」（dev-board#2801）
手机侧读桌面文件时，桌面按 `ProjectFileAccessService.canAiRead` 拒绝；云端备份清单带同一个标记，要等桌面下一次同步才生效，旧桌面版不带。
手机把文件移到另一个项目是「目标到达 + 来源移除」两步，标记由 `MobileCaptureMoveFiles.keepMark` 带过去；两步之间目标文件有一小段没有标记。
