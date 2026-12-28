# office-addin / 会话按宿主与文档绑定

从 `.claude/agents/office-addin.md` 拆出的参考文件，文中「上文 / 下文」可能指向同目录的其他文件，按主文件的索引或用 `grep -rn` 找。

## 已知地雷（节选）

- **会话 ID 存储键按宿主分作用域**：`awd_addin_conv_{host}_{projectId}`（`settings.loadConversationId/saveConversationId`
  收第三个参数 hostTag，`chatSession.hostScope()` 提供）。
  **hostScope() 取不到宿主时用 'unknown'，绝不能回落 'word'**——回落就是把三个宿主并回一个会话。
- **再按文档分一层**（2026-09-20，dev-board#717）：`awd_addin_conv_{host}_{projectId}_{docKey}`，
  第四个参数由 `chatSession.docScope()` 给（= `hostBridge.documentIdentity().key`，有路径用路径、否则
  `宿主:文档名#本窗格实例`；缓存一份，换文档时整体换，读写必须是同一个键）。
  **为什么非分不可**：只分到宿主时，同一个项目里同时开着的两份 Word 拿到同一个 conversationId，
  而跨文档读写是按 conversationId 往 SSE 推命令的——两个窗格在通道上分不开，抢到 emitter 的那个
  会替另一个执行 `read_for_reference`，把自己的正文当成对方文档的内容交给模型，沿途无人报错。
  后端 `OpenDocSource.requireAddressable` 现在会拒绝这种目标（既不列也不下发），根子在这个键。
  docKey 取不到（普通浏览器调试）时退回宿主级键。
- **对话按文档绑定**（2026-09-21，dev-board#767）。三条规矩，缺一条就是维护者报的那个病
  （Windows Word 里新建空白 Document1，一开窗格就挂着上一篇新闻摘要的对话）：
  1. **旧键一律不认领**。`settings.loadConversationId` 只认这份文档自己那个键，此前两级
     「首次以文档键打开时继承按项目+宿主／只按项目分的旧键」的升级迁移已**整个删掉**——
     那正是把别的文档的对话按在本文档上的那一步。旧会话一条没丢，在历史面板里可手动翻回去。
  2. **未保存的文档不落盘**。`hostBridge.documentIdentity()` 回 `{key, saved}` 三态，
     `chatSession.docPersist()` 据此决定存不存：`saved:false`（新建、没存过盘）一律不存，
     于是每次打开都是新对话。**key 为空（判不出宿主，普通浏览器调试）时仍然落盘**，
     退回宿主级键与改造前一致——别把这一档并进「不落盘」，那会让调试态与产品态行为分叉。
     注意这与 revisionLog 的绑定是两回事：修订记录用同一个 key，但它只要求本次窗格会话内稳定。
  3. **文档是会话身份的一部分**。`activateSession` 的 sessionKey 里带 docScope
     （`sessionIdentityKey`），所以「换文档」走的就是「换项目」那条久经考验的路
     （关连接、清消息、按新键恢复或新签发、预连、#715 的 403 自愈）。触发器是
     `chatSession.syncActiveDocument()`，App.vue 在**窗格重新拿到焦点**与**每轮心跳**时各调一次
     （WPS 的停靠窗格切文档时未必收得到 focus，只挂 focus 会让状态永远停在上一份文档）；
     文档没变是空操作。**流式进行中不切**（`refreshDocScope` 守住缓存）：SSE 通道绑在当前会话上，
     半途换键等于把正在跑的轮次拆掉。**取不到身份（key 为空）时当成没变**，绝不拿空值顶掉活会话。
  另有一条例外：**未保存的文档首次存盘不算换文档**（`!before.saved && after.saved`），
  会话原地改挂到新键上、`sessionKey` 跟着更新，不重建——否则用户按一次 Ctrl+S，
  正在进行的对话就被清屏重拉。存过盘的 A 另存为 B 不走这条，按维护者定的规矩当新文档处理。
