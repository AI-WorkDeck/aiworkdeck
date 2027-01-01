// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const path = require('path')
const fs = require('fs')
const http = require('http')
const https = require('https')
const crypto = require('crypto')
const overlay = require('./overlay')
const { brand } = require('../brand')

/**
 * update-service.js — 应用内增量更新（设计文档 docs/INCREMENTAL_UPDATE_DESIGN.md §5-§7）。
 *
 * 职责：拉 manifest → Ed25519 验签 → 判定大/小版本 → 小版本逐组件下载到
 * staging（sha256 校验、按 urls 顺序降级）→ overlay.activate 原子激活 →
 * 通知渲染层"重启后生效"。大版本下载同一签名清单内的完整安装包，交给原生安装器。
 *
 * 安全不变式（§8）：
 *   - manifest 验签失败 / 组件 sha256 不符 → 丢弃整批，本次不更新；
 *   - 只接受高于当前生效版本的补丁（overlay.activate 再挡一道防降级）；
 *   - 绝不激活未验证内容。
 */

// 更新通道公钥（Ed25519）与 manifest 地址都来自品牌的 update（brand/README.md）。默认品牌的私钥在 CI secret
// UPDATE_SIGNING_KEY。品牌可以再带一把备用公钥（update.nextPublicKey），任一把验过即有效：换钥时先发带两把公钥的整包，
// 再让清单同时有 .sig 和 .sig2 两份签名。
// CHECKBA_UPDATE_MANIFEST_URL 供 e2e/排障显式覆盖（叠加自定义公钥需同时设
// CHECKBA_UPDATE_PUBKEY_FILE——仅本机环境变量可设，不扩大远程攻击面）。

const CHECK_DELAY_MS = 10 * 1000            // 启动后 10s 自动首查，尽早后台拉取更新包
const CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000 // 周期检查
// D40：清单网络失败（慢链路首查常超时，两个地址都可能失败）后几分钟内再查，最多两次，
// 否则要等 6 小时下一轮；验签/格式错误不重试（换个时间也不会变成真的）。
const MANIFEST_RETRY_DELAYS_MS = [3 * 60 * 1000, 10 * 60 * 1000]
// dev-board#2389: inside one check, a manifest that could not be fetched (connection reset, timeout, 5xx; not a
// rejected signature or a 4xx) is tried again after these pauses before the check counts as failed. From Beijing the
// GitHub manifest often resets the first connection or two; a manual "check now" should not fail on that.
const MANIFEST_FETCH_RETRY_DELAYS_MS = [2000, 6000]
const VERIFY_BLOCKED_AFTER = 3
const MAX_COMPONENT_BYTES = 512 * 1024 * 1024
const MAX_INSTALLER_BYTES = 4 * 1024 * 1024 * 1024
const FETCH_TIMEOUT_MS = 30000
// FETCH_TIMEOUT_MS is a socket idle timeout: a mirror trickling at 13 KB/s (cn, 0.94.0: ~10 h for the dmg)
// never trips it. A source that has another URL after it must deliver at least minBytesPerSec in every
// rateWindowMs, or it is dropped for the next one. The last URL has no floor, so a slow line still updates.
const FALLBACK_RATE = { minBytesPerSec: 64 * 1024, rateWindowMs: 30000 }

// 0.91.0：没选站（全新安装还没出现 site.json）之前不查更新——新装的本来就是最新版，
// 也不该让海外用户第一次启动就先连大陆域名；选了国际站的先从 GitHub Release 取 manifest，取不到再回落官网镜像。
function chosenSite(dataDir) {
  try {
    const file = require('path').join(dataDir || require('../awd-home').dataDir(), 'site.json')
    const site = JSON.parse(fs.readFileSync(file, 'utf8')).site
    return typeof site === 'string' && /^[a-z0-9][a-z0-9_-]{0,31}$/.test(site) ? site : null
  } catch (e) {
    return null
  }
}

// dev-board#2482：国际站在 GitHub 不可达时回落官网更新源，从这个时刻起生效（北京时间零点）。
// 隐私说明若需提前通知（如 30 天），把它改成新条款的生效日：此前的版本仍只连 GitHub，到点自动开启，无需再发版、也不新增任何远程开关。
const INTL_MAINLAND_FALLBACK_FROM = Date.parse('2026-12-19T00:00:00+08:00')

// The brand has a feed for this edition. A source run switched to clean by AWD_BUILD_PROFILE has none: the brand's feed
// serves the standard edition, which would bring the excluded parts back.
function hasFeed() {
  return brand.update.enabled && require('./build-profile').profileName() === brand.features.buildProfile
}

function manifestUrls(site, now = Date.now()) {
  if (process.env.CHECKBA_UPDATE_MANIFEST_URL) return [process.env.CHECKBA_UPDATE_MANIFEST_URL]
  if (!hasFeed()) return []
  // 国际站的顺序可以不同（默认品牌：GitHub 优先；大陆网络下 GitHub 常被重置连接，dev-board#2482，再回落官网镜像）。
  // 各处是同一份签名清单、同一把公钥验签，回落不改变信任边界。
  const { default: urls, intl = urls } = brand.update.manifestUrls
  if (site === 'intl') return now >= INTL_MAINLAND_FALLBACK_FROM ? intl : intl.slice(0, 1)
  return urls
}

function publicKeys() {
  // e2e 覆盖：设了就只认本机文件里的测试公钥；生产路径永远用品牌的公钥
  const f = process.env.CHECKBA_UPDATE_PUBKEY_FILE
  const pems = f ? [fs.readFileSync(f, 'utf8')] : [brand.keys.update, brand.keys.updateNext].filter(Boolean)
  return pems.map((pem) => crypto.createPublicKey(pem))
}

// .sig 用每把公钥验；不存在或都验不过，才取 .sig2 再验一遍。拿到过签名却没有一份验得过才算「验签失败」；
// 两份都不存在照缺签名处理（抛 404）；断网、超时、5xx 原样抛出，算网络问题，可以重试。
async function verifySignature(url, bytes) {
  const keys = publicKeys()
  let missing = null
  let found = false
  for (const ext of ['.sig', '.sig2']) {
    let s
    try { s = await fetchUrl(url + ext, { maxBytes: 4096 }) } catch (e) {
      if (!/^HTTP 404\b/.test(String(e && e.message))) throw e
      missing = missing || e
      continue
    }
    found = true
    const sig = Buffer.from(s.bytes.toString('utf8').trim(), 'base64')
    if (keys.some((key) => crypto.verify(null, bytes, key, sig))) return
  }
  throw found ? Object.assign(new Error(`manifest 验签失败: ${url}`), { manifestRejected: true }) : missing
}

// GET 一个 URL，跟随最多 5 次重定向（GitHub Release asset 会 302 到对象存储）。
// 可选边下边写文件 + sha256 边算，避免大文件驻留内存。
function fetchUrl(url, { toFile = null, maxBytes = MAX_COMPONENT_BYTES, timeoutMs = FETCH_TIMEOUT_MS, redirects = 0, onBytes = null, minBytesPerSec = 0, rateWindowMs = 0 } = {}) {
  return new Promise((resolve, reject) => {
    let u
    try { u = new URL(url) } catch (e) { return reject(new Error(`bad url: ${url}`)) }
    const mod = u.protocol === 'http:' ? http : https
    // 任何失败路径都得先关掉已经开出去的写入流：fetchFirst 失败后会用同一个
    // toFile 换下个镜像重试，不关就是每次回退、每个检查周期漏一个 fd。
    let out = null
    let slowRate = null
    const fail = (e) => {
      if (out) out.destroy()
      // Dropped by the rate floor: fetchFirst may come back to this source without one.
      if (slowRate !== null) Object.assign(e, { tooSlow: true, rate: slowRate })
      reject(e)
    }
    const req = mod.get(u, { timeout: timeoutMs }, (res) => {
      const sc = res.statusCode || 0
      if (sc >= 300 && sc < 400 && res.headers.location && redirects < 5) {
        res.resume()
        return resolve(fetchUrl(new URL(res.headers.location, url).toString(), { toFile, maxBytes, timeoutMs, redirects: redirects + 1, onBytes, minBytesPerSec, rateWindowMs }))
      }
      if (sc !== 200) {
        res.resume()
        return reject(new Error(`HTTP ${sc}: ${url}`))
      }
      const hash = crypto.createHash('sha256')
      let total = 0
      const chunks = []
      out = toFile ? fs.createWriteStream(toFile) : null
      if (out) out.on('error', (e) => { req.destroy(e); fail(e) })
      if (minBytesPerSec > 0 && rateWindowMs > 0) {
        let windowStart = 0
        const started = Date.now()
        const rate = setInterval(() => {
          if (total - windowStart < minBytesPerSec * rateWindowMs / 1000) {
            slowRate = total * 1000 / Math.max(1, Date.now() - started)
            req.destroy(new Error(`too slow (< ${minBytesPerSec} B/s): ${url}`))
          }
          windowStart = total
        }, rateWindowMs)
        res.on('close', () => clearInterval(rate))
      }
      res.on('data', (c) => {
        total += c.length
        if (total > maxBytes) {
          req.destroy(new Error(`响应超过大小上限 ${maxBytes}: ${url}`))
          return
        }
        hash.update(c)
        if (out) {
          if (!out.write(c)) { res.pause(); out.once('drain', () => res.resume()) }
        } else chunks.push(c)
        if (onBytes) onBytes(total)
      })
      res.on('end', () => {
        const done = () => resolve({ bytes: out ? null : Buffer.concat(chunks), sha256: hash.digest('hex'), size: total })
        if (out) out.end(done)
        else done()
      })
      res.on('error', fail)
    })
    req.on('timeout', () => req.destroy(new Error(`timeout: ${url}`)))
    req.on('error', fail)
  })
}

// 按 urls 顺序尝试（镜像优先、GitHub 兜底）。A source dropped for being too slow is not lost: if every
// later source fails too (GitHub is often unreachable from mainland China), the dropped ones are retried
// with no floor, fastest measured first, so a slow mirror still beats no update.
async function fetchFirst(urls, opts) {
  let lastErr = null
  const dropped = []
  for (const [i, url] of urls.entries()) {
    try {
      const r = await fetchUrl(url, i < urls.length - 1 ? { ...FALLBACK_RATE, ...opts } : opts)
      return { ...r, url }
    } catch (e) {
      lastErr = e
      if (e && e.tooSlow) dropped.push({ url, rate: e.rate })
    }
  }
  for (const { url } of dropped.sort((a, b) => b.rate - a.rate)) {
    try {
      const r = await fetchUrl(url, opts)
      return { ...r, url }
    } catch (e) {
      lastErr = e
    }
  }
  throw lastErr || new Error('no urls')
}

// 隔离实例（e2e / 演示 / 复测用独立数据目录）不做应用内更新（问题 90）：Squirrel/ShipIt 替换后
// 重启不带原进程的 env 与启动参数（--user-data-dir、CFFIXED_USER_HOME…），会以默认实例、
// 真实数据目录起来。补丁与整包都不检查、不下载，界面也就不会出现「重启更新」。
function updatesDisabledReason(env = process.env, argv = process.argv) {
  if (env && env.AWD_DISABLE_UPDATES === '1') return 'AWD_DISABLE_UPDATES'
  if (require('../awd-home').awdHome(env)) return 'AWD_HOME'
  if ((argv || []).some((a) => /^--user-data-dir(=|$)/.test(String(a)))) return 'user-data-dir'
  // 没有更新源的品牌或构建（例如没配自己更新源的洁净版，见 electron-builder.config.cjs）：一次请求都不发。
  if (!hasFeed() && !(env && env.CHECKBA_UPDATE_MANIFEST_URL)) return 'no-update-feed'
  return null
}

function createUpdateService(ctx, hooks = {}) {
  // ctx: { packaged, dataDir, appVersion, now? }（now 只给测试固定时钟用）
  // hooks: { onEvent(evt), extractTar(archive, destDir) => Promise, onLog }
  const state = {
    phase: hooks.initialError ? 'error' : 'idle', // idle | checking | downloading | preparing | ready | error
    checkedAt: null,
    effectiveVersion: overlay.effectiveVersion(ctx),
    appVersion: ctx.appVersion,
    available: null,       // { version } 补丁已就绪待重启
    majorAvailable: null,  // { major, page } 新大版本
    progress: null,        // { component, received, total }
    error: hooks.initialError || null,
    verifyBlocked: false   // db#2160: the manifest was rejected several checks in a row (Settings shows a calm note)
  }
  const disabledReason = updatesDisabledReason(ctx.env || process.env, ctx.argv || process.argv)
  if (disabledReason) state.disabled = true
  let timer = null
  let firstTimer = null
  let checking = null
  let telemetryUrl = null
  // db#2160: background checks whose manifest is rejected (signature/schema) stay quiet; after this many in a row,
  // Settings › Updates says calmly that updates could not be verified on this network
  let rejectedInARow = 0

  function logEvent(type, data) {
    const evt = { ts: new Date().toISOString(), type, ...data }
    try {
      const dir = path.join(ctx.dataDir, 'logs')
      fs.mkdirSync(dir, { recursive: true })
      fs.appendFileSync(path.join(dir, 'update.log'), JSON.stringify(evt) + '\n')
    } catch (e) { /* 日志失败不阻断更新 */ }
    // 失败遥测（P3）：manifest 声明 telemetryUrl 才发送，fire-and-forget，
    // 只报事件类型与版本号，不含任何用户数据
    if (telemetryUrl && (type === 'error' || type === 'reverted')) {
      try {
        const u = new URL(telemetryUrl)
        const mod = u.protocol === 'http:' ? http : https
        const req = mod.request(u, { method: 'POST', headers: { 'Content-Type': 'application/json' }, timeout: 3000 })
        req.on('error', () => {})
        req.on('timeout', () => req.destroy())
        req.end(JSON.stringify({ type, version: state.appVersion, effective: state.effectiveVersion, detail: data && data.message }))
      } catch (e) { /* ignore */ }
    }
  }

  function emit(type, data = {}) {
    const evt = { type, ...data, state: snapshot() }
    try { if (hooks.onEvent) hooks.onEvent(evt) } catch (e) { /* ignore */ }
  }

  function snapshot() {
    return { ...state, effectiveVersion: overlay.effectiveVersion(ctx) }
  }

  const fetchRetryDelays = Array.isArray(hooks.fetchRetryDelaysMs) ? hooks.fetchRetryDelaysMs : MANIFEST_FETCH_RETRY_DELAYS_MS
  // A failure worth another try in the same check: the network, not the content (db#2389).
  const transient = (e) => !(e && e.manifestRejected) && !/^HTTP 4\d\d\b/.test(String((e && e.message) || ''))

  // Every round tries the URLs in order (mirror first, then GitHub); the next round only after a pause, and only
  // while every failure so far was transient.
  async function fetchManifest() {
    let lastErr = null
    for (let round = 0; ; round++) {
      let retryable = true
      try { return await fetchManifestOnce() } catch (e) { lastErr = e; retryable = !!e.allTransient }
      if (!retryable || round >= fetchRetryDelays.length) break
      logEvent('manifest-retry', { round: round + 1, inMs: fetchRetryDelays[round], error: String((lastErr && lastErr.message) || lastErr) })
      await new Promise(r => setTimeout(r, fetchRetryDelays[round]))
    }
    throw lastErr
  }

  async function fetchManifestOnce() {
    const urls = manifestUrls(chosenSite(ctx.dataDir), ctx.now ? ctx.now() : Date.now())
    let lastErr = null
    let allTransient = urls.length > 0
    for (const url of urls) {
      try {
        const m = await fetchUrl(url, { maxBytes: 1024 * 1024 })
        await verifySignature(url, m.bytes)
        const parsed = JSON.parse(m.bytes.toString('utf8'))
        if (parsed.schema !== 1) throw Object.assign(new Error(`未知 manifest schema: ${parsed.schema}`), { manifestRejected: true })
        // 清单档位必须与本机一致（签名覆盖 profile 字段；缺省 = standard）：标准版清单即使被放到洁净版的地址上
        // 也装不进洁净版，反之亦然（A3 d）
        const want = require('./build-profile').profileName()
        if ((parsed.profile || 'standard') !== want) {
          throw Object.assign(new Error(`manifest profile ${parsed.profile || 'standard'} != ${want}: ${url}`), { manifestRejected: true })
        }
        // 另一个品牌的清单装不进来。默认品牌的清单不写 brand，别的品牌必须写自己的 id。
        if (parsed.brand ? parsed.brand !== brand.id : !brand.isDefault) {
          throw Object.assign(new Error(`manifest brand ${parsed.brand || '(none)'} != ${brand.id}: ${url}`), { manifestRejected: true })
        }
        return parsed
      } catch (e) {
        lastErr = e
        if (!transient(e)) allTransient = false
      }
    }
    throw Object.assign(lastErr || new Error('manifest 不可达'), { manifestFailed: true, allTransient })
  }

  // D40：清单网络失败后的短间隔重试（一次性定时器，不叠加；成功一次就清零）
  const retryDelays = Array.isArray(hooks.retryDelaysMs) ? hooks.retryDelaysMs : MANIFEST_RETRY_DELAYS_MS
  let retryTimer = null
  let retryCount = 0
  function scheduleManifestRetry() {
    if (retryTimer || retryCount >= retryDelays.length) return
    const delay = retryDelays[retryCount++]
    logEvent('retry-scheduled', { inMs: delay, attempt: retryCount })
    retryTimer = setTimeout(() => { retryTimer = null; check().catch(() => {}) }, delay)
    if (retryTimer.unref) retryTimer.unref()
  }

  async function downloadPatch(channel) {
    const target = channel.latest
    const staging = overlay.stagingDir(ctx)
    fs.rmSync(staging, { recursive: true, force: true })
    fs.mkdirSync(staging, { recursive: true })

    const staged = {}
    for (const comp of channel.components || []) {
      // 组件级去重：本机已生效（overlay 或内置基线）不低于清单版本则跳过
      if (overlay.compareVersions(comp.version, overlay.installedComponentVersion(ctx, comp.name)) <= 0) continue
      state.progress = { component: comp.name, version: target, received: 0, total: comp.size || 0 }
      emit('progress')
      const archive = path.join(staging, `${comp.name}.tar.gz`)
      let lastPatchProgressAt = 0
      const r = await fetchFirst(comp.urls || [], {
        toFile: archive,
        onBytes: (n) => {
          state.progress = { component: comp.name, version: target, received: n, total: comp.size || 0 }
          if (Date.now() - lastPatchProgressAt >= 250 || (comp.size && n >= comp.size)) {
            lastPatchProgressAt = Date.now()
            emit('progress')
          }
        }
      })
      if (r.sha256 !== String(comp.sha256 || '').toLowerCase()) {
        throw new Error(`${comp.name} sha256 校验失败（预期 ${comp.sha256}，实际 ${r.sha256}）`)
      }
      const destDir = path.join(staging, comp.name)
      fs.mkdirSync(destDir, { recursive: true })
      await hooks.extractTar(archive, destDir)
      fs.rmSync(archive, { force: true })
      staged[comp.name] = destDir
    }

    if (Object.keys(staged).length === 0) {
      // 清单更新但组件全部已就位（重复检查/上次已下）——直接推进指针
      overlay.activate(ctx, target, {})
    } else {
      overlay.activate(ctx, target, staged)
    }
    fs.rmSync(staging, { recursive: true, force: true })
    state.available = { version: target }
    state.phase = 'ready'
    state.progress = null
    logEvent('activated', { version: target })
    emit('ready', { version: target })
  }

  async function downloadInstaller(installer) {
    if (!overlay.parseVersion(installer.version) || !/^[a-f0-9]{64}$/i.test(installer.sha256 || '') ||
        !Number.isSafeInteger(installer.size) || installer.size <= 0 || installer.size > MAX_INSTALLER_BYTES) {
      throw new Error('完整安装包清单无效')
    }
    const dir = path.join(ctx.dataDir, 'updates', 'installer')
    fs.mkdirSync(dir, { recursive: true })
    const file = path.join(dir, (ctx.platform || process.platform) === 'darwin' ? 'update.dmg' : 'update.exe')
    state.phase = 'downloading'
    state.progress = { component: 'installer', version: installer.version, received: 0, total: installer.size }
    emit('downloading', { version: installer.version })
    let lastProgressAt = 0
    try {
      const r = await fetchFirst(installer.urls || [], { toFile: file, maxBytes: installer.size,
        onBytes: (received) => {
          state.progress = { component: 'installer', version: installer.version, received, total: installer.size }
          if (Date.now() - lastProgressAt >= 250 || received === installer.size) { lastProgressAt = Date.now(); emit('progress') }
        } })
      if (r.size !== installer.size || r.sha256 !== installer.sha256.toLowerCase()) throw new Error('完整安装包 sha256 校验失败')
      state.phase = 'preparing'
      state.progress = null
      emit('preparing', { version: installer.version })
      // 分阶段进度（问题 92）：挂载 / 打包 / 校验，界面据 progress.stage 提示当前在哪一步
      await hooks.prepareInstaller(file, installer.version, (stage) => {
        state.progress = { component: 'installer', version: installer.version, stage }
        emit('preparing', { version: installer.version, stage })
      })
      state.available = { version: installer.version, kind: 'installer' }
      state.majorAvailable = null
      state.progress = null
      state.phase = 'ready'
      logEvent('installer-ready', { version: installer.version })
      emit('ready', { version: installer.version })
    } catch (e) {
      fs.rmSync(file, { force: true })
      throw e
    }
  }

  // interactive: the user pressed Retry and expects an answer; background checks stay quiet when they cannot reach
  // the manifest (db#2160)
  async function check({ interactive = false } = {}) {
    if (disabledReason) return snapshot()
    // 没选站之前一次网络都不发（显式覆盖地址的 e2e 除外）
    if (!process.env.CHECKBA_UPDATE_MANIFEST_URL && !chosenSite(ctx.dataDir)) return snapshot()
    if (state.available) return snapshot() // 已准备的版本保持 ready，避免重复下载/原生准备
    if (checking) return checking
    checking = (async () => {
      state.phase = 'checking'
      state.error = null
      emit('checking')
      try {
        const manifest = await fetchManifest()
        retryCount = 0
        rejectedInARow = 0
        state.verifyBlocked = false
        telemetryUrl = manifest.telemetryUrl || null
        state.checkedAt = new Date().toISOString()
        const myMajor = overlay.majorOf(ctx.appVersion)
        const platform = ctx.platform || process.platform
        const key = platform === 'win32' ? 'win32' : `${platform}-${ctx.arch || process.arch}`
        // A brand may publish a release for one system only (make-update-feed.mjs --platforms): then it is not for this app
        const notForUs = (c) => !!(c && c.installers && !c.installers[key])

        // 大版本：manifest.latestMajor 比本机新 → 优先应用内自动下载完整安装包并静默准备自替换（§7）；
        // 仅当清单未提供对应平台安装包，或安装包下载/校验失败时，才退回官网手动下载提示（majorAvailable）。
        if (manifest.latestMajor && !notForUs((manifest.channels || {})[manifest.latestMajor]) && overlay.compareVersions(manifest.latestMajor + '.0', myMajor + '.0') > 0) {
          const majorChannel = manifest.channels && manifest.channels[manifest.latestMajor]
          const majorVersion = (majorChannel && majorChannel.latest) || manifest.latestMajor
          const fallbackMajorInfo = { major: majorVersion, page: manifest.majorDownloadPage || brand.update.majorDownloadPage }
          const installer = majorChannel && majorChannel.installers && majorChannel.installers[key]
          if (installer && hooks.prepareInstaller && overlay.compareVersions(installer.version, ctx.appVersion) > 0) {
            state.majorAvailable = null
            try {
              await downloadInstaller(installer)
              return snapshot()
            } catch (installerErr) {
              state.majorAvailable = fallbackMajorInfo
              throw installerErr
            }
          }
          state.majorAvailable = fallbackMajorInfo
          emit('major-available', state.majorAvailable)
        } else {
          state.majorAvailable = null
        }

        // 小版本：同大版本频道有更新 → 下载补丁
        const channel = manifest.channels && manifest.channels[myMajor]
        const effective = overlay.effectiveVersion(ctx)
        if (channel && !notForUs(channel) && overlay.compareVersions(channel.latest, effective) > 0) {
          state.phase = 'downloading'
          emit('downloading', { version: channel.latest })
          await downloadPatch(channel)
        } else if (state.phase !== 'ready') {
          state.phase = 'idle'
          emit(state.majorAvailable ? 'major-available' : 'up-to-date')
        }
        return snapshot()
      } catch (e) {
        state.error = String(e && e.message ? e.message : e)
        // db#2160: a background check that could not reach (or trust) the manifest found nothing to install. That is
        // not an incomplete update: right after a successful update, mainland users whose GitHub check failed saw
        // 「更新未完成」. Stay idle (the message is kept in state.error and update.log); downloads and preparation
        // that failed are real failures and still report phase 'error'.
        state.phase = e && e.manifestFailed && !interactive ? 'idle' : 'error'
        if (e && e.manifestRejected) rejectedInARow++
        state.verifyBlocked = rejectedInARow >= VERIFY_BLOCKED_AFTER
        state.progress = null
        logEvent('error', { message: state.error })
        emit('error', { message: state.error })
        if (e && e.manifestFailed && !e.manifestRejected) scheduleManifestRetry()
        return snapshot()
      } finally {
        checking = null
      }
    })()
    return checking
  }

  // db#2161: a full installer (~500 MB) left from an earlier run is never reused: downloadInstaller always fetches
  // afresh, macOS ShipIt installs from its own copy, and the Windows helper owns the file only while installing.json
  // names a live helper. So at startup, unless that helper is still running, the leftover is deleted.
  function removeStaleInstaller() {
    const dir = path.join(ctx.dataDir, 'updates', 'installer')
    try {
      const lock = path.join(dir, 'installing.json')
      if (fs.existsSync(lock)) {
        let pid = null
        try { pid = JSON.parse(fs.readFileSync(lock, 'utf8')).helperPid } catch (_) { /* unreadable lock: keep everything */ return }
        try { process.kill(pid, 0); return } catch (_) { /* helper gone: the install finished or failed */ }
      }
      for (const name of ['update.dmg', 'update.exe']) {
        const file = path.join(dir, name)
        if (!fs.existsSync(file)) continue
        const size = fs.statSync(file).size
        fs.rmSync(file, { force: true })
        logEvent('installer-removed', { file: name, bytes: size })
      }
    } catch (e) { logEvent('installer-cleanup-failed', { message: String(e && e.message ? e.message : e) }) }
  }

  function start() {
    removeStaleInstaller()
    if (disabledReason) { logEvent('disabled', { reason: disabledReason }); return }
    if (!ctx.packaged && !process.env.CHECKBA_UPDATE_MANIFEST_URL) return // dev 态默认不查
    firstTimer = setTimeout(() => { check().catch(() => {}) }, CHECK_DELAY_MS)
    if (firstTimer.unref) firstTimer.unref()
    timer = setInterval(() => { check().catch(() => {}) }, CHECK_INTERVAL_MS)
    if (timer.unref) timer.unref()
  }

  function stop() {
    if (firstTimer) clearTimeout(firstTimer)
    firstTimer = null
    if (timer) clearInterval(timer)
    timer = null
    if (retryTimer) clearTimeout(retryTimer)
    retryTimer = null
  }

  return { start, stop, check, getState: snapshot, logEvent }
}

module.exports = { createUpdateService, updatesDisabledReason, fetchUrl, FALLBACK_RATE, UPDATE_PUBKEY_PEM: brand.keys.update, chosenSite, manifestUrls, INTL_MAINLAND_FALLBACK_FROM }
