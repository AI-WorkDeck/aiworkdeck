<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<template>
  <view class="drawio-editor">
    <view v-if="phase === 'loading'" class="drawio-status">
      <text class="drawio-status-text">{{ $t('editor.drawio.opening') }}</text>
    </view>

    <!-- 这次构建没烙 draw.io 资源，或者资源在但那个 origin 探不通。说清楚比挂一个
         永远转圈的 iframe、或者让浏览器的 404 页占满整个编辑区诚实。
         桌面态且探明是"资源包没装"（packId 有值）时给一条能当场解决的路——
         v0.21.0 起 draw.io 摘出安装包改走 native pack，见 litigation-visual.md。 -->
    <view v-else-if="phase === 'unavailable'" class="drawio-status">
      <text class="drawio-status-text">{{ $t('editor.drawio.unavailable') }}</text>
      <text class="drawio-status-hint">
        {{ showInstallAction ? $t('editor.drawio.installHint') : $t('editor.drawio.openHint', { name: (file && file.name) || '' }) }}
      </text>
      <view class="drawio-actions">
        <view
          v-if="showInstallAction"
          class="drawio-btn primary"
          :class="{ disabled: installButtonDisabled }"
          role="button"
          @tap="installPack"
        >{{ installButtonText }}</view>
        <view class="drawio-btn" role="button" @tap="openLocal">{{ canReveal ? $t(revealInFolderKey) : $t('editor.drawio.openFile') }}</view>
        <view class="drawio-btn" role="button" @tap="boot">{{ $t('editor.drawio.retry') }}</view>
      </view>
    </view>

    <view v-else-if="phase === 'error'" class="drawio-status">
      <text class="drawio-status-text">{{ errorText }}</text>
      <view class="drawio-btn" role="button" @tap="boot">{{ $t('editor.drawio.retry') }}</view>
    </view>

    <template v-else>
      <view class="drawio-bar">
        <text class="drawio-name">{{ file && file.name }}</text>
        <text class="drawio-dirty" v-if="dirty">{{ $t('editor.drawio.unsaved') }}</text>
        <text class="drawio-saved" v-else-if="savedTip">{{ savedTip }}</text>
      </view>
      <!-- iframe 不加 sandbox：draw.io 要同源读自己的资源，sandbox 会把它按跨源
           处理，图形面板与本地存储全废。它加载的是随包的本地文件、且带 stealth=1
           禁止外发，风险面本来就是封闭的。 -->
      <iframe
        ref="frame"
        :src="editorUrl"
        class="drawio-frame"
        frameborder="0"
      ></iframe>
    </template>
  </view>
</template>

<script>
import { errorText } from '@/utils/errorToast.js'
// 内嵌 draw.io 编辑器。
//
// 「诉讼可视化」一张图落四个文件：.svg（母版）/.png（插进文书用）/.drawio（可继续
// 编辑）/.map.json（语义地图）。本组件负责 .drawio 那一份——没有它，"可编辑版"
// 只是个必须装别的软件才能打开的死文件。
//
// 协议：draw.io 的 embed + proto=json（postMessage）。
//   iframe -> init            编辑器就绪，此时才能喂内容
//   host   -> load{xml, autosave:1}  载入图形；autosave:1 让 draw.io 每次改动回报 autosave{xml}
//   iframe -> autosave{xml}   画布当前内容（只是回报，不落盘；dev-board#992）
//   iframe -> save{xml}       用户点了保存
//   host   -> export{svg}     要一份 SVG（客户端渲染，离线可用）
//   iframe -> export{data}    data: URI 形式的 SVG
//   iframe -> exit            用户点了退出
//
// 落盘由后端一次做完三份（.drawio / .svg / .png），见
// LitigationVisualPanelService.saveDrawio。**PNG 不用 draw.io 自己导的位图**——
// 随包中文字体的注册与字体栈兜底都在服务端 Batik 那条路上，绕过它标题在干净的
// Windows 上会变成方块（记在案的地雷）。
import { getFileBytesUrl, saveDrawioDiagram, packStatus, packInstall } from '@/services/api.js'
import { getFileLocalPath } from '@/services/api.js'
import { getAuthHeaders } from '@/utils/auth.js'
import { host, isDesktopHost } from '@/services/host.js'
import { revealInFolderKey, revealFailedKey } from '@/utils/windowChrome.js'
import { createSerialQueue } from '@/utils/asyncSerialize.js'

// 判脏基线的 export 请求标识（与 exportSvg 的数字序号区分开）
const BASELINE_REQUEST = 'awd-drawio-baseline'

export default {
  name: 'DrawioEditor',
  props: {
    file: { type: Object, default: null },
    projectId: { type: [String, Number], default: null }
  },
  emits: ['saved'],
  data() {
    return {
      phase: 'loading',       // loading | ready | unavailable | error
      editorUrl: '',
      errorText: '',
      xml: '',
      dirty: false,
      restylePending: false,
      savedTip: '',
      pendingExport: null,    // 保存链路里等 SVG 的那个 {id, resolve}
      exportSeq: 0,           // 导出请求序号：回包按 requestId 对号，超时后迟到的旧回包不串给下一次
      changeSeq: 0,           // 改动计数：保存期间又有改动就不清 dirty
      // 画布当前 xml（draw.io 的 autosave 回报，dev-board#992）。draw.io 的 embed 协议没有 change 事件，
      // 只有 load 带 autosave:1 时才回报改动；以前 autosave:0 + 监听 change，dirty 永远是 false，
      // 切标签 / 跨窗格移动 / 关闭 / 离开工作台时没点「保存」的改动全部静默丢失。
      liveXml: '',
      // draw.io 自己序列化的基线（load 之后要一份 export{format:xml}；保存成功后换成存下的那份）。
      // 判脏只拿 autosave 的 xml 跟它比——跟磁盘原文比永远不相等（诉讼可视化写出的文件与 draw.io 的
      // 序列化格式不同），一打开就会被判脏。null = 基线还没回来，按脏处理（宁可多存一次）。
      baselineXml: null,
      // 版本退回 / 重载时递增：排在队列里、还没开始的旧画布保存一律作废，不许覆盖退回后的文件。
      saveGeneration: 0,
      saving: false,
      // 桌面态资源包引导安装：packId 只在 getEditor() 明确回答"资源不在场"时才有值，
      // 见 boot() 里的判定。与 LitigationVisualPanel.vue 的 native pack 状态条同一套
      // 契约（packStatus/packInstall + 轮询），docs/NATIVE_PACK_DISTRIBUTION.md §5/§7.1。
      packId: null,
      packState: null,        // packStatus() 结果 {state, bytesDownloaded, bytesTotal, error}
      packInstalling: false,
      packTimer: null,
      // 并发闸：把 save 事件串行化，堵住 exportSvg() 单槽 pendingExport 被并发调用
      // 互相覆盖、其中一次保存永久挂起的竞态（见 persist() 处注释）。
      _persistQueue: createSerialQueue()
    }
  },
  computed: {
    revealInFolderKey() {
      return revealInFolderKey()
    },
    canReveal() {
      return !!(host.fs && host.fs.showItemInFolder)
    },
    showInstallAction() {
      return this.phase === 'unavailable' && !!this.packId && isDesktopHost()
    },
    installButtonDisabled() {
      const s = this.packState
      return this.packInstalling || !!(s && (s.state === 'downloading' || s.state === 'installing' || s.state === 'verifying'))
    },
    installButtonText() {
      const s = this.packState
      if (!s || s.state === 'not_installed') return this.$t('editor.drawio.installPack')
      if (s.state === 'failed') return this.$t('editor.drawio.installPackRetry')
      const total = s.bytesTotal || 0
      if (total > 0) {
        return this.$t('editor.drawio.installPackProgress', {
          downloaded: ((s.bytesDownloaded || 0) / (1024 * 1024)).toFixed(1),
          total: (total / (1024 * 1024)).toFixed(1)
        })
      }
      return this.$t('editor.drawio.installPackDownloading')
    }
  },
  mounted() {
    window.addEventListener('message', this.onMessage)
    uni.$on('awd:litviz-restyling', this.onRestyling)
    uni.$on('awd:litviz-restyled', this.onRestyled)
    this.boot()
  },
  beforeUnmount() {
    // 组件只为活动标签挂载，切走标签即卸载（关闭 / 移动 / 离开工作台已先 flushSave）。仍脏就把画布当前
    // xml 直接写回 .drawio：iframe 正在拆，导不出 SVG，后端收到空 svg 只写 .drawio、不动 .svg/.png，
    // 那两份等下次在编辑器里保存时再刷新——母版晚一步，改动不丢。
    // 与其他保存走同一条队列：前面一次保存还在飞时不并发写同一个文件。失败要让用户知道。
    if (this.dirty && this.liveXml && this.file && this.file.id != null && !this.restylePending) {
      const xml = this.liveXml, projectId = this.projectId, file = this.file, generation = this.saveGeneration
      this._persistQueue(async () => {
        if (generation !== this.saveGeneration) return
        try {
          await saveDrawioDiagram(projectId, file.id, { xml, svg: '' })
        } catch (e) {
          console.warn('[DrawioEditor] unmount save failed:', e)
          uni.showToast({ title: errorText(e, this.$t('editor.drawio.unmountSaveFailed', { name: file.name || '' }), { fixed: true }), icon: 'none', duration: 4000 })
        }
      })
    }
    window.removeEventListener('message', this.onMessage)
    uni.$off('awd:litviz-restyling', this.onRestyling)
    uni.$off('awd:litviz-restyled', this.onRestyled)
    this.stopPackPoll()
  },
  watch: {
    'file.id'() {
      this.dirty = false
      this.liveXml = ''
      this.baselineXml = null
      this.savedTip = ''
      this.boot()
    }
  },
  methods: {
    // draw.io 默认开「页面视图」：画布只把一张纸（按图里的 pageWidth，通常 A4/Letter）
    // 画成白底网格，纸外全灰——编辑区再宽，能画的也只有左边那一张纸宽
    // （dev-board BUG-22：iframe 本身已铺满主区域，窄的是 draw.io 内部的页面）。
    // 诉讼图按内容定尺寸、不是排版到纸上的，关掉页面视图让网格铺满整个编辑区。
    // 用 URL 参数 pv=0 而不是 invokeAction('pageView')：后者是开关切换，状态不确定。
    // 网页与桌面两个宿主的 URL 各自拼（host.js / drawio-server.js），统一在这里补。
    withEditorParams(url) {
      if (!url) return url
      // 宿主给的是 lang=zh。打包只带 zh 与英文词条（fetch-drawio-assets.js），中文界面用 zh，其余一律英文（巡检 1203-1230）
      const lang = String(this.$i18n?.locale || '').startsWith('zh') ? 'zh' : 'en'
      url = url.replace(/([?&]lang=)[^&]*/, `$1${lang}`)
      if (/[?&]pv=/.test(url)) return url
      return url + (url.includes('?') ? '&' : '?') + 'pv=0'
    },

    matchesDiagram(event) {
      return this.file && String(event.projectId) === String(this.projectId)
        && String(event.folderId) === String(this.file.parentId)
    },
    onRestyling(event) {
      if (!this.matchesDiagram(event)) return
      this.restylePending = true
      // Pause new saves; finish all accepted saves before the server replaces the files.
      event.pendingSaves.push(this._persistQueue(() => {}))
    },
    async onRestyled(event) {
      if (event.kind !== 'restyle' || !this.matchesDiagram(event)) return
      try {
        if (!event.failed) {
          this.dirty = false
          this.savedTip = ''
          await this.boot()
        }
      } finally {
        this.restylePending = false
      }
    },
    async boot() {
      this.phase = 'loading'
      this.errorText = ''
      this.packId = null
      this.stopPackPoll()
      try {
        const api = host.drawio
        if (!api || typeof api.getEditor !== 'function') {
          this.phase = 'unavailable'
          return
        }
        const info = await api.getEditor()
        if (!info || !info.available || !info.url) {
          // packId 只有 main.js 的 checkba:drawio-editor 明确判过资源不在场才带（见
          // desktop/main/main.js），标志着"装个 pack 就能解决"而不是别的什么坏了
          this.packId = (info && info.packId) || null
          this.phase = 'unavailable'
          if (this.packId && isDesktopHost()) this.refreshPackStatus()
          return
        }
        // 先探一下这个 URL 真的能取到再挂 iframe。宿主只回答了"资源目录里有
        // index.html"，回答不了"这个 origin 现在真的在服务它"：端口被别的进程占住、
        // 资产被前端构建清掉、Web 部署没放 dist/drawio，任何一种都会让 iframe 直接
        // 渲染一张裸 404 页占满整个编辑区——用户看到的是浏览器的错误页，
        // 而不是"这里没有编辑器"。探不通就走 unavailable 那条诚实的路。
        if (!(await this.probeEditor(info.url))) {
          this.phase = 'unavailable'
          return
        }
        this.xml = await this.loadXml()
        this.editorUrl = this.withEditorParams(info.url)
        this.phase = 'ready'
      } catch (e) {
        this.errorText = (e && e.message) || this.$t('editor.drawio.openFailed')
        this.phase = 'error'
      }
    },

    // 编辑器 URL 可达性探测。三点都是必要的：
    // - 探 iframe 真正要加载的那个 URL，不是别的路径；
    // - 用 GET 而不是 HEAD：静态服务未必实现 HEAD；
    // - 认一眼内容。Web 部署常见的 SPA 兜底（try_files … /index.html）会对任何
    //   不存在的路径回 200 + 本应用的首页，只看状态码会把"没部署 draw.io"判成可用，
    //   于是 iframe 里套一个自己。draw.io 的 index.html 必有 geEditor 这个容器 id。
    async probeEditor(url) {
      try {
        const res = await fetch(url, { method: 'GET', cache: 'no-store' })
        if (!res || !res.ok) return false
        const body = await res.text()
        return body.includes('geEditor')
      } catch (e) {
        return false
      }
    },

    // 下载用的文件标识。**优先数字主键**：wpsFileId 只是"这个文件是谁造的"的自由
    // 字段，同一次出图的几个产物历史上共享过同一个前缀+毫秒时间戳，而后端在按数字
    // 查不到时会退回 findByWpsFileId(...).findFirst()——撞号时"打开 .drawio"会
    // 取到同一张图的 .svg。数字 id 没有这个歧义。
    fileRef() {
      const f = this.file
      if (!f) return null
      return f.id != null ? f.id : null // wpsFileId 不再是 URL 键（dev-board#1035）
    },

    // 直接取原始字节读成文本。**不能走 /api/files/{id}/text** —— 那条路会过
    // Tika 抽取，对 .drawio 这种未知扩展名可能把 XML 揉成纯文本，喂回编辑器就是
    // 一张空白图。
    async loadXml() {
      const id = this.fileRef()
      if (!id) throw new Error(this.$t('editor.drawio.fileMissing'))
      const res = await fetch(getFileBytesUrl(id), { headers: getAuthHeaders() || {}, cache: 'no-store' })
      if (!res.ok) throw new Error(this.$t('editor.drawio.readFailed', { status: res.status }))
      const text = await res.text()
      if (!text || !text.trim()) throw new Error(this.$t('editor.drawio.fileEmpty'))
      return text
    },

    post(msg) {
      const fr = this.$refs.frame
      if (fr && fr.contentWindow) fr.contentWindow.postMessage(JSON.stringify(msg), '*')
    },

    onMessage(e) {
      const fr = this.$refs.frame
      // 只认自己这个 iframe 发来的消息：页面上还挂着别的 iframe（浏览器面板、
      // LOWA 编辑器），不认来源的话会互相串。
      if (!fr || e.source !== fr.contentWindow) return
      let msg
      try { msg = JSON.parse(e.data) } catch (err) { return }
      if (!msg || !msg.event) return

      if (msg.event === 'init') {
        // fit：载入后按编辑区宽度缩放一次（maxFitScale 1＝只缩不放，小图保持 100%），
        // 宽时间轴一打开就能看全，不用先手动点「适应」
        this.liveXml = this.xml
        this.baselineXml = null
        this.post({
          action: 'load', autosave: 1, xml: this.xml, title: (this.file && this.file.name) || '',
          fit: 1, border: 16, maxFitScale: 1
        })
        return
      }
      if (msg.event === 'load') {
        // 要一份 draw.io 自己序列化的当前图做判脏基线（load 回包里的 xml 是我们喂进去的原文，不能用）
        this.post({ action: 'export', format: 'xml', requestId: BASELINE_REQUEST })
        return
      }
      if (msg.event === 'autosave') {
        if (typeof msg.xml !== 'string' || !msg.xml) return
        this.liveXml = msg.xml
        this.changeSeq++
        this.dirty = this.baselineXml == null || msg.xml !== this.baselineXml
        if (this.dirty) this.savedTip = ''
        return
      }
      if (msg.event === 'save') {
        this.persist(msg.xml)
        return
      }
      if (msg.event === 'export' && msg.format === 'xml' && msg.message && msg.message.requestId === BASELINE_REQUEST) {
        if (typeof msg.xml === 'string' && msg.xml) {
          this.baselineXml = msg.xml
          // 基线回来之前已经有 autosave：此时才能判断是真改了还是没变
          if (this.dirty && this.liveXml === msg.xml) this.dirty = false
        }
        return
      }
      if (msg.event === 'export') {
        const reqId = msg.message && msg.message.requestId
        // 带 requestId 的回包只认当前这次请求；没带的（旧构建不回显）沿用老行为
        if (this.pendingExport && (reqId == null || reqId === this.pendingExport.id)) {
          this.pendingExport.resolve(msg.data || '', msg.xml || '')
          this.pendingExport = null
        }
        return
      }
    },

    // 向编辑器要一份当前图的 SVG（连同导出时的 xml 快照）。拿不到就返回空——保存不该因为
    // 导出这一步失败而整个失败，后端收到空 svg 会只写 .drawio、不动 .svg/.png。
    // 不传 xml：draw.io 收到带 xml 的 export 会先 setFileData() 重载整张图，
    // 缩放跳回「适应页面」、撤销历史清空——律师点完保存画布就变了（KW r5b Windows 实测）。
    exportSvg() {
      return new Promise((resolve) => {
        const id = ++this.exportSeq
        const timer = setTimeout(() => {
          if (this.pendingExport && this.pendingExport.id === id) {
            this.pendingExport = null
            resolve({ data: '', xml: '' })
          }
        }, 8000)
        this.pendingExport = {
          id,
          resolve: (data, xml) => {
            clearTimeout(timer)
            resolve({ data, xml })
          }
        }
        this.post({ action: 'export', format: 'svg', requestId: id })
      })
    },

    // 并发闸：exportSvg() 的 pendingExport 是单槽 resolver，两次 persist 同时在飞
    // （比如用户在 draw.io 里快速触发两次保存）会互相覆盖——第二次覆盖第一次的
    // resolver，draw.io 对第一次请求的回包到达时只喂得到"当前槽"（第二次的
    // resolver），第一次真正的回包随后到达时槽已是 null，被直接丢弃；第一次
    // exportSvg() 的 await 因此永久挂起，那次 persist 静默烂尾（不写盘、不报错、
    // 不改保存提示）。用队列把 save 事件串行化，保证同一时刻只有一次 exportSvg
    // 在飞，单槽也就天然安全。
    persist(xml) {
      if (this.restylePending) return Promise.resolve()
      const generation = this.saveGeneration
      return this._persistQueue(() => generation === this.saveGeneration ? this.persistNow(xml) : undefined)
    },
    // 版本退回 / 开稿 / 采纳等改写了磁盘上的 .drawio 之后调用（dev-board#992 复核 1）：以后端为准，
    // 丢弃画布上的未保存改动——否则切走标签时卸载兜底会把退回前的画布写回去，把退回静默冲掉。
    // 排队未开始的旧保存作废；正在飞的那一次等它结束再从磁盘重读。
    async reloadFromBackend() {
      this.saveGeneration++
      this.dirty = false
      this.liveXml = ''
      try { await this._persistQueue(() => {}) } catch (e) {}
      this.dirty = false
      this.liveXml = ''
      this.baselineXml = null
      this.savedTip = ''
      await this.boot()
      return this.phase === 'ready'
    },
    // 工作台在关闭标签 / 跨窗格移动 / 离开工作台前调用（dev-board#992，同 PlainTextEditor.flushSave 的契约）：
    // 有未保存改动就趁 iframe 还活着做一次完整保存（.drawio + .svg + .png）。返回是否已干净。
    async flushSave() {
      if (this.restylePending) return !this.dirty
      if (this.dirty && this.liveXml) await this.persist(this.liveXml)
      return !this.dirty && !this.saving
    },
    async persistNow(eventXml) {
      if (!eventXml) return
      this.savedTip = this.$t('editor.drawio.saving')
      const changeSeq = this.changeSeq
      this.saving = true
      try {
        // .drawio 与 .svg 取自同一次导出的快照；导出失败时退回 save 事件带来的 xml
        const exported = await this.exportSvg()
        const svg = this.decodeSvg(exported.data)
        const xml = (exported.data && exported.xml) || eventXml
        const res = await saveDrawioDiagram(this.projectId, this.file.id, { xml, svg })
        this.xml = xml
        this.baselineXml = xml
        // 同步告诉 draw.io 已存盘，否则它仍认为有未保存修改，「已保存」之后还会警告修改将丢失
        if (this.changeSeq === changeSeq) {
          this.dirty = false
          this.post({ action: 'status', modified: false })
        }
        this.savedTip = this.$t('editor.drawio.saved')
        // 同一张图的 .svg / .png 被一起改了，已打开的标签要重拉。
        // 图廊刷新缩略图；当前画布已经是保存的内容，不重新加载。
        uni.$emit('awd:litviz-restyled', {
          projectId: this.projectId,
          folderId: this.file.parentId,
          kind: 'save',
          svgFileId: res && res.svgFileId
        })
        this.$emit('saved', res)
      } catch (e) {
        this.savedTip = ''
        uni.showToast({ title: errorText(e, this.$t('editor.drawio.saveFailed')), icon: 'none' })
      } finally {
        this.saving = false
      }
    },

    // draw.io 的 export 给的是 data:image/svg+xml;base64,… 。base64 解出来是
    // UTF-8 字节，atob 只到 latin1，中文标签必须再解一层，否则存进去是乱码。
    decodeSvg(dataUri) {
      if (!dataUri) return ''
      const comma = dataUri.indexOf(',')
      if (comma < 0) return ''
      const payload = dataUri.slice(comma + 1)
      if (!/;base64/i.test(dataUri.slice(0, comma))) return decodeURIComponent(payload)
      try {
        const bin = atob(payload)
        const bytes = new Uint8Array(bin.length)
        for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i)
        return new TextDecoder('utf-8').decode(bytes)
      } catch (e) {
        return ''
      }
    },

    // 编辑器起不来时的出口：桌面壳在访达/资源管理器中定位磁盘上的原文件，
    // 交给本机 draw.io 打开；纯浏览器没有 shell 能力，退回浏览器打开字节流
    async openLocal() {
      const id = this.fileRef()
      if (!id) return
      if (this.canReveal) {
        try {
          const r = await getFileLocalPath(id)
          if (!(r && r.data && r.data.exists && r.data.path)) {
            uni.showToast({ title: this.$t('workbench.fileNotOnDisk'), icon: 'none' })
            return
          }
          await host.fs.showItemInFolder(r.data.path)
        } catch (e) {
          uni.showToast({ title: errorText(e, this.$t(revealFailedKey())), icon: 'none' })
        }
        return
      }
      window.open(getFileBytesUrl(id), '_blank')
    },

    // ---- 图形编辑器组件（native pack）引导安装 ----
    async refreshPackStatus() {
      if (!this.packId) return
      try {
        const res = await packStatus(this.packId)
        this.packState = (res && res.status) || null
      } catch (e) {
        // 拉不到状态：旧后端没有这个端点——按「不可知」处理，用户仍可点「在访达中显示」兜底
        this.packState = null
        this.stopPackPoll()
        return
      }
      const state = this.packState && this.packState.state
      if (state === 'ready') {
        this.stopPackPoll()
        this.boot() // 装好了，自动重新挂编辑器，不用用户再点一次
        return
      }
      if (state === 'failed') {
        this.stopPackPoll()
        return
      }
      if (state && !this.packTimer) this.startPackPoll()
    },
    startPackPoll() {
      this.stopPackPoll()
      this.packTimer = setInterval(() => { this.refreshPackStatus() }, 1000)
    },
    stopPackPoll() {
      if (this.packTimer) { clearInterval(this.packTimer); this.packTimer = null }
    },
    async installPack() {
      if (!this.packId || this.installButtonDisabled) return
      this.packInstalling = true
      try {
        await packInstall(this.packId)
        await this.refreshPackStatus()
      } catch (e) {
        uni.showToast({ title: errorText(e, this.$t('editor.drawio.installPackFailed')), icon: 'none' })
      } finally {
        this.packInstalling = false
      }
    }
  }
}
</script>

<style scoped>
.drawio-editor {
  width: 100%;
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--awd-surface);
}

.drawio-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--awd-border);
  flex-shrink: 0;
}
.drawio-name { font-size: 12px; color: var(--awd-text); }
.drawio-dirty { font-size: 11px; color: var(--awd-warning-text); }
.drawio-saved { font-size: 11px; color: var(--awd-accent-text); }

.drawio-frame {
  flex: 1;
  width: 100%;
  border: none;
  min-height: 0;
}

.drawio-status {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 40px;
}
.drawio-status-text { font-size: 13px; color: var(--awd-text); }
.drawio-status-hint { font-size: 12px; color: var(--awd-text-3); text-align: center; line-height: 1.6; }
.drawio-actions { display: flex; gap: 8px; }
.drawio-btn {
  padding: 6px 16px;
  font-size: 12px;
  border-radius: 5px;
  border: 1px solid var(--awd-border);
  color: var(--awd-text);
  background: var(--awd-surface);
  cursor: pointer;
  user-select: none;
}
.drawio-btn:hover { border-color: var(--awd-info); background: var(--awd-bg); }
.drawio-btn.primary {
  border-color: var(--awd-info);
  background: var(--awd-info);
  color: var(--awd-text-on-accent);
}
.drawio-btn.primary:hover { border-color: var(--awd-info); background: var(--awd-info); }
.drawio-btn.disabled { opacity: .6; pointer-events: none; }
</style>
