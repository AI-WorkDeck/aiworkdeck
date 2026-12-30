# version-control / 「不给 AI 看」：版本、退回与回收站

总契约见 `ref/ai-chat/ai-blocked-files.md`，这里只写本领域的部分。

## 「不给 AI 看」跟着版本走（dev-board#2801）
`.awd/tree.json` 只写 `aiBlocked: true`；应用清单时只补给从没设过（null）的行，律师明确改回（false）以记录为准。AI 读历史版本、比对和回收站都按这份文件现在的标记判；`VersionToolActionService.visible` 从返回的各版本清单收集旧文件名并按完整文件名遮蔽版本标题（不遮简称）。已知边界：访达里删掉后重新导入算新文件，没有标记。

退回版本走 `restoreToDatabase`（同步与采纳仍是 `applyToDatabase` / `unionApply`）：彻底删除带标记的文件时，`purgeRows` 把标记连同文件的 `uid` 存进 `remembered_ai_mark`；重建的行 `uid` 相同就接回标记并存盘（切稿、采纳、同步都适用），用过即删。退回版本同时从 `ref..HEAD` 历次清单按时间顺序归并标记（跨电脑/克隆无本机表时也能接上），并按路径兜底；该路径上在用的文件已被律师改回给 AI 看时不接。`indexTrackedFilesMissingFromTree` 的 `newRow` 同步查标记。退回结果返回 `aiBlockedCount` 供前端提示。`remembered_ai_mark.file_uid` 为空的行是本机文件夹对账自己的记录（另记 `fileSize`，用于按同扩展名同大小猜换位置改名与外部复制，0 字节除外），两边互不读。律师仍可在文件上改回。

版本操作带进来的文件在写盘之前就先对 AI 不可读，冲突等待裁决期间一直如此（`IncomingFiles`，dev-board#3044），规则见 `local-folders.md`「版本操作带进来的「不给 AI 看」」。
