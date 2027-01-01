// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 统一的 API 封装层
// 说明：
// - 所有网络请求都应通过这里发起，组件内禁止直接写 URL。
// - 后端基础地址通过环境变量配置，便于本地 / Sealos / 阿里云等环境切换。

// 导入认证工具
import { getAuthHeaders, getSessionId, clearSession } from '@/utils/auth.js'
import { host, isDesktopHost } from '@/services/host.js'
import { t } from '@/i18n'
import { requireCloudConsent } from '@/services/cloudAiConsent.js'
import { accountRequiredError, isCreditsRequired, isAccountRequired } from '@/utils/requireAccountCore.js'
import { createCloudConnectivity } from '@/utils/cloudConnectivity.js'
import { withTransferProgress } from '@/utils/transferProgress.js'
import { noticeLocalOnly } from '@/utils/localOnlyNotice.js'
import { isPackageIconPath } from '@/config/pluginIcons.js'
import { subscribeProjectFileChanges } from '@/utils/projectFileChanges.js'

import { checkRemoteMaintenance, noteAnswer, noteResponse, noteXhr } from '@/services/maintenance.js'
import { createCloudEpochGate, needsCloudEpoch } from '../../../shared/cloud-epoch.mjs'

const cloudEpochGate = createCloudEpochGate((origin, header) => new Promise((resolve, reject) => {
  const url = origin + '/api/mobile/billing/cloud-state'
  uni.request({ url, method: 'GET', header,
    success(res) {
      const down = noteAnswer(url, res.statusCode, res.data, res.header)
      if (down) { reject(down); return }
      if (res.statusCode === 404) { resolve(null); return }
      if (res.statusCode !== 200 || (res.data?.code != null && res.data.code !== 0)) { reject(new Error(t('common.networkError'))); return }
      resolve(res.data?.data || res.data)
    }, fail() { reject(new Error(t('common.networkError'))) },
  })
}))

export async function getCloudWriteHeaders(url, method = 'POST', auth = getAuthHeaders()) {
  const session = getSessionId()
  const generation = getCloudAccountGeneration()
  const base = getApiBaseUrl()
  let epoch
  try { epoch = await cloudEpochGate.headers(url, method, auth) }
  catch (e) { throw e?.maintenance ? e : new Error(t('common.cloudAccessRefresh')) }
  if (session !== getSessionId() || generation !== getCloudAccountGeneration() || base !== getApiBaseUrl()) throw new Error(t('common.cloudAccessRefresh'))
  return { ...auth, ...epoch }
}

// Desktop account changes do not replace the local session. Invalidate only on
// successful identity mutations, never on account-status polling.
let cloudAccountGeneration = 0
export function getCloudAccountGeneration() {
  return cloudAccountGeneration
}
function cloudAccountChanged(result) {
  cloudEpochGate.clear()
  cloudAccountGeneration++
  return result
}
// Only in-memory identity scoping; never persist or log the session value.
const observeCloudConnectivity = createCloudConnectivity(() =>
  JSON.stringify([getApiBaseUrl(), getSessionId(), getCloudAccountGeneration()]), () => checkRemoteMaintenance())

/**
 * 功能未配置时的统一引导（#18 T7）。
 * 调用方在 catch 到 err.featureNotConfigured 时调用，弹出"去设置"引导而非通用报错。
 * @param {Error} err request() reject 出的错误，带 featureNotConfigured / feature / message
 */
export function promptFeatureNotConfigured(err) {
  const message = (err && err.message) || t('common.featureNotConfigured');
  uni.showModal({
    title: t('common.featureNotConfiguredTitle'),
    content: message,
    confirmText: t('common.goToSettings'),
    cancelText: t('common.later'),
    success: (r) => {
      if (r.confirm) {
        uni.navigateTo({ url: '/pages/admin/admin' });
      }
    },
  });
}

// 默认后端地址：
// - 本地 H5 开发（localhost/127.0.0.1）：自动指向后端 9696
// - 其他环境：可通过 VITE_API_BASE_URL 覆盖；否则使用默认网关地址
// 注意：用户当前环境后端就挂在 checkbahttps 域名下
// 默认后端地址：
// - 本地 H5 开发（localhost/127.0.0.1）：自动指向后端 9696
// - 其他环境：必须通过 VITE_API_BASE_URL 配置
// 注意：生产环境请确保 .env.production 中配置了 VITE_API_BASE_URL
const DEFAULT_API_BASE_URL = '';

// 本地开发环境后端地址
const LOCAL_API_BASE_URL = 'http://localhost:9696';

/**
 * 检测是否为本地开发环境
 * - 检查 window.location.hostname（H5 开发）
 * - 检查 Electron 环境
 * - 检查 Vite 开发模式
 */
function isLocalDevelopment() {
  // 检查浏览器 URL（最可靠的方式）
  try {
    if (typeof window !== 'undefined' && window.location && window.location.hostname) {
      const host = window.location.hostname;
      // localhost 或 127.0.0.1 或局域网 IP
      if (host === 'localhost' || host === '127.0.0.1' || host.startsWith('192.168.') || host.startsWith('10.')) {
        console.log('[API] 检测到本地开发环境 (hostname: ' + host + ')');
        return true;
      }
    }
  } catch (e) {
    console.warn('[API] 检测 hostname 失败:', e);
  }

  // 检查 Vite 开发模式
  try {
    // eslint-disable-next-line no-undef
    if (typeof import.meta !== 'undefined' && import.meta.env) {
      // DEV 可能是布尔值或字符串
      const isDev = import.meta.env.DEV === true || import.meta.env.DEV === 'true' || import.meta.env.MODE === 'development';
      if (isDev) {
        console.log('[API] 检测到 Vite 开发模式');
        return true;
      }
    }
  } catch (e) {
    console.warn('[API] 检测 Vite DEV 环境失败:', e);
  }

  // 检查 Electron 环境（file:// 协议通常表示本地开发）
  try {
    if (typeof window !== 'undefined' && window.location && window.location.protocol === 'file:') {
      console.log('[API] 检测到 file:// 协议（Electron 本地开发）');
      return true;
    }
  } catch (e) {
    // ignore
  }

  console.log('[API] 非本地开发环境，使用远程 API');
  return false;
}

// 缓存 API 基础 URL，避免每次请求都重新计算
let cachedApiBaseUrl = null;

export function getApiBaseUrl() {
  // 如果已经缓存了，直接返回
  if (cachedApiBaseUrl) {
    return cachedApiBaseUrl;
  }

  // 桌面壳注入的后端地址最优先：端口是主进程启动时实际分配的
  // （打包态默认 5269，冲突自动降 5369/5169），不能再靠写死的常量猜
  try {
    const injected = host.apiBaseUrl;
    if (injected) {
      cachedApiBaseUrl = injected;
      console.log('[API] 使用桌面壳注入的 API 地址:', cachedApiBaseUrl);
      return cachedApiBaseUrl;
    }
  } catch (e) {
    // ignore
  }

  // 优先使用环境变量配置
  try {
    // eslint-disable-next-line no-undef
    if (typeof import.meta !== 'undefined' && import.meta.env && import.meta.env.VITE_API_BASE_URL) {
      // eslint-disable-next-line no-undef
      const configuredBase = import.meta.env.VITE_API_BASE_URL;
      if (configuredBase === 'same-origin' && typeof window !== 'undefined' && window.location && window.location.origin) {
        cachedApiBaseUrl = window.location.origin;
      } else {
        cachedApiBaseUrl = configuredBase;
      }
      console.log('[API] 使用环境变量配置的 API 地址:', cachedApiBaseUrl);
      return cachedApiBaseUrl;
    }
  } catch (e) {
    // 如果 import.meta 不可用，忽略错误
  }

  // 直接检查 window.location.hostname（不通过 isLocalDevelopment 函数，确保能正确执行）
  try {
    const hostname = window?.location?.hostname;
    console.log('[API] 当前 hostname:', hostname);
    if (hostname === 'localhost' || hostname === '127.0.0.1') {
      cachedApiBaseUrl = LOCAL_API_BASE_URL;
      console.log('[API] 检测到本地环境，使用本地后端:', cachedApiBaseUrl);
      return cachedApiBaseUrl;
    }
  } catch (e) {
    console.warn('[API] 检测 hostname 失败:', e);
  }

  // 本地开发环境：使用本地后端（避免跨域问题）
  if (isLocalDevelopment()) {
    cachedApiBaseUrl = LOCAL_API_BASE_URL;
    console.log('[API] 检测到本地开发环境，使用本地后端:', cachedApiBaseUrl);
    return cachedApiBaseUrl;
  }

  if (import.meta.env.PROD && !DEFAULT_API_BASE_URL) {
    console.warn('[API] 警告：生产环境未配置 VITE_API_BASE_URL，后续请求可能会失败');
  }

  cachedApiBaseUrl = DEFAULT_API_BASE_URL;
  console.log('[API] 使用默认远程 API 地址:', cachedApiBaseUrl);
  return cachedApiBaseUrl;
}

// 当前是否已经停在登录页。4010 的兜底动作是 reLaunch 登录页，而 reLaunch 会重挂
// 登录页 → onLoad 再打一轮请求；只要那一轮里还有需要会话的接口，就又是一次 4010，
// 「跳登录页」本身成了产生 4010 的原因，浏览器端表现为整页无限刷新。
// 已经在登录页时清掉会话就够了，不必再跳一次。
function isOnLoginPage() {
  try {
    const pages = typeof getCurrentPages === 'function' ? getCurrentPages() : [];
    const current = pages.length ? pages[pages.length - 1] : null;
    const route = (current && (current.route || (current.$page && current.$page.route))) || '';
    return route.indexOf('pages/login/login') !== -1;
  } catch (e) {
    return false;
  }
}

// options.signal（AbortSignal，可选）：取消时断开底层 uni.request 并以 AbortError 拒绝。
// 调用方主动取消不是网络故障，不打「网络请求失败」那一大串诊断日志（v0.49.0 BUG-12：
// 搜索面板每次新查询都要取消上一次在途请求，否则连续输入会在后端叠成一长队）。
async function request(options) {
  const { signal, accountAuthAttempt, sessionRecoveryAttempt, ...uniOptions } = options;
  const accountGeneration = getCloudAccountGeneration();
  const abortError = () => {
    const e = new Error('aborted');
    e.name = 'AbortError';
    e.aborted = true;
    return e;
  };
  if (signal && signal.aborted) {
    return Promise.reject(abortError());
  }
  const baseUrl = getApiBaseUrl();
  const url = options.url.startsWith('http')
    ? options.url
    : `${baseUrl.replace(/\/$/, '')}/${options.url.replace(/^\//, '')}`;

  // 打印请求信息（用于调试）
  console.log('发起请求:', {
    method: options.method || 'GET',
    url: url,
    baseUrl: baseUrl,
    originalUrl: options.url,
    data: options.logBody === false ? '[document content omitted]' : options.data
  })

  // 获取认证头
  let authHeaders = {}
  try {
    authHeaders = getAuthHeaders()
  } catch (e) {
    console.warn('获取认证头失败:', e)
    // 如果获取失败，使用默认 headers
    authHeaders = options.header || {}
  }

  // 合并请求头（确保自定义 header 优先级更高）
  let headers = { ...authHeaders, ...(options.header || {}) }
  if (needsCloudEpoch(url, options.method || 'GET', headers)) {
    headers = await getCloudWriteHeaders(url, options.method || 'GET', headers)
  }
  if (signal?.aborted) throw abortError()

  return new Promise((resolve, reject) => {
    const task = uni.request({
      ...uniOptions,
      url,
      // uni.request expects query params in 'data' for GET requests
      data: (options.method === 'GET' && options.params) ? { ...options.data, ...options.params } : options.data,
      header: headers,
      async success(res) {
        const status = res.statusCode || 0;

        // 204 No Content 是「没有」的正常回答（如计划审阅 GET review 无记录），静默回 null
        if (status === 204) {
          resolve(null);
          return;
        }

        // 以 arraybuffer 接收却实际返回 JSON 时（如 TTS 未配置 → {code:4001}），
        // 按 content-type 解码为对象，让下面的统一 {code} 逻辑能识别（#18 T5/T7）。
        if (options.responseType === 'arraybuffer' && res.data && typeof res.data.byteLength === 'number') {
          const h = res.header || {};
          const ct = h['content-type'] || h['Content-Type'] || '';
          if (ct.indexOf('application/json') !== -1) {
            try {
              res.data = JSON.parse(new TextDecoder('utf-8').decode(new Uint8Array(res.data)));
            } catch (e) {
              console.warn('arraybuffer JSON 解码失败:', e);
            }
          }
        }

        // Server maintenance comes first: it is neither an expired sign-in nor an ordinary error.
        // Also a request the server may have carried out before it broke off (502).
        const down = noteAnswer(url, status, res.data, res.header, options.method);
        if (down) { reject(down); return; }

        // A stale browser/device session must not poison the independent desktop account.
        const sessionRejected = res.data?.code === 4010 || (status === 401 && !accountAuthAttempt);
        if (sessionRejected && isDesktopHost() && accountGeneration === getCloudAccountGeneration()) {
          const sentSession = headers['X-Session-Id'];
          const sameSession = () => (sentSession || '') === (getSessionId() || '');
          const localRequest = ['127.0.0.1', 'localhost', '[::1]'].includes(new URL(url).hostname)
            && url.startsWith(`${baseUrl.replace(/\/$/, '')}/api/`);
          if (localRequest && sentSession && sameSession()
              && !options.header?.['X-Session-Id'] && !sessionRecoveryAttempt && !headers['X-Cloud-Epoch']) {
            clearSession({ expired: true });
            // Authentication was rejected before the operation ran. Retry once without the stale header.
            request({ ...options, sessionRecoveryAttempt: true }).then(resolve, reject);
            return;
          }
          if (localRequest && sameSession() && options.accountPrompt !== false) {
            try {
              const accountUi = await import('@/utils/requireAccount.js');
              if (accountGeneration === getCloudAccountGeneration() && sameSession()) {
                const retry = await accountUi.handleWorkspaceSessionFailure();
                if (retry && accountGeneration === getCloudAccountGeneration() && sameSession()) {
                  request({ ...options, sessionRecoveryAttempt: true }).then(resolve, reject);
                  return;
                }
              }
            } catch (e) { console.warn('[api] Session recovery notification failed:', e); }
          }
        }
        // Only the backend's confirmed account state can invalidate the cloud identity.
        // Provider-key errors and incorrect credentials entered in a login form are separate.
        if (res.data?.data?.authExpired === true && !accountAuthAttempt && isDesktopHost()
            && accountGeneration === getCloudAccountGeneration()) {
          try {
            const accountUi = await import('@/utils/requireAccount.js');
            if (accountGeneration === getCloudAccountGeneration()) {
              accountUi.handleAccountExpired({ prompt: options.accountPrompt !== false });
            }
          } catch (e) { console.warn('[api] Account expiry notification failed:', e); }
        }

        // 首先检查HTTP状态码，如果不是200则直接拒绝（网络级别错误）
        if (status !== 200) {
          const message =
            (res.data && (res.data.message || res.data.error)) ||
            t('common.requestFailedWithStatus', { status });
          console.error('HTTP 状态码错误:', {
            statusCode: status,
            message: message,
            data: options.logBody === false ? '[document content omitted]' : res.data,
            header: res.header
          })
          const httpError = new Error(message);
          httpError.status = status;
          httpError.data = res.data;
          reject(httpError);
          return;
        }

        // 统一处理后端返回的 { code: 0, data: ... } 或 { code: 1, message: ... } 格式
        if (res.data && typeof res.data.code !== 'undefined') {
          if (res.data.code === 0 || res.data.code === 200) {
            // 成功：既有接口用 code=0，AI Markdown memory 契约用 code=200
            resolve(res.data);
          } else if (res.data.code === 4005) {
            // 密码已对但还差短信验证码（登录二次验证）：reject 时带 smsRequired 标记，
            // 登录页据此切到验证码输入步骤。这不是错误态，不能落进通用报错。
            const err = new Error(res.data.message || t('common.smsVerificationRequired'));
            err.smsRequired = true;
            err.data = res.data.data || {};
            reject(err);
          } else if (res.data.code === 4011 || (!accountAuthAttempt && isAccountRequired(res.data))) {
            // 需要账户（登录后置，dev-board#1046；后端 AccountRequired）：这台电脑还没登录
            // 产品账户，而这项功能要账户（平台 AI、平台服务、广场付费项、官方案件库、
            // 会议云端转写、听写）。**这不是会话失效**——不清会话、不跳页；真正失效由前面的分支同步账户状态。
            // 就地弹登录层，关掉之后一律 reject（err.accountRequired=true；登录成功时
            // err.loggedIn=true，isAccountLoginRetry(err) 为真，调用方自行决定要不要重试）。
            // 刻意不 resolve：刚才那次请求没有执行，resolve 出一个「成功」形状，不认识它的调用方
            // 会弹「安装成功」这类假成功（理由详见 requireAccountCore.js 的 accountRequiredError）。
            // 后台轮询这类不该打扰用户的请求传 accountPrompt:false，直接 reject 不弹层。
            const backend = res.data
            const failAccountRequired = (loggedIn) => {
              const err = accountRequiredError(backend, loggedIn, t('account.loginDialog.retryAfterLogin'))
              if (!err.message) err.message = t('common.serviceErrorRetryLater')
              reject(err)
            }
            if (options.accountPrompt === false || accountGeneration !== getCloudAccountGeneration()) {
              if (!accountAuthAttempt && options.url !== '/api/account/status' && isAccountRequired(backend) && backend.code !== 4011
                  && isDesktopHost() && accountGeneration === getCloudAccountGeneration()) {
                void getAccountStatus({ accountPrompt: false }).catch(() => {})
              }
              failAccountRequired(false)
            } else {
              // 动态引入：requireAccount.js 依赖本文件（读账户状态），静态互引会在模块初始化时成环
              import('@/utils/requireAccount.js')
                .then((m) => accountGeneration === getCloudAccountGeneration() ? m.requireAccountFor4011(backend) : false)
                .catch((e) => {
                  console.warn('[api] 登录弹层不可用:', e)
                  return false
                })
                .then((ok) => failAccountRequired(!!ok))
            }
          } else if (res.data.code === 4001) {
            // 功能未配置（#18 T7）：reject 时带 featureNotConfigured 标记，
            // 由调用方决定如何引导（弹"去设置" / 降级为只读），避免在拦截器
            // 层强弹全局弹窗导致打开文档时反复打扰。
            const msg = res.data.message || t('common.featureNotConfigured');
            console.warn('功能未配置:', { feature: res.data.feature, message: msg });
            const err = new Error(msg);
            err.featureNotConfigured = true;
            err.feature = res.data.feature || '';
            reject(err);
          } else {
            // 业务失败：code=1 或其他非0值。包晴天积分通道的拒绝（reason=bqt_*）按界面语言换成
            // 「去包晴天 App 处理」的提示，后端文案只有中英两种。码表与词条名同 utils/bqtBilling.js；
            // 这里内联是因为 request() 被多处测试按源码注入依赖求值，不再引新模块
            const bqtReason = /^bqt_(?:member_invalid|ai_closed|insufficient_points|outstanding_debt|unavailable|model_not_allowed|recharge_via_bqt)$/.test(res.data.reason || '')
              ? res.data.reason : ''
            const errorMessage = (bqtReason && t('agentStream.' + bqtReason.replace(/_([a-z])/g, (_, c) => c.toUpperCase())))
              || res.data.message || t('common.serviceErrorRetryLater')
            // Path, code and message as plain text first: harnesses that capture console text (CI app-e2e)
            // otherwise only see "[object Object]". The query string is left out so no token reaches the logs.
            console.error('业务错误:', String(options.url || '').split('?')[0], res.data.code, errorMessage, {
              code: res.data.code,
              message: errorMessage,
              data: options.logBody === false ? undefined : res.data.data,
              fullResponse: options.logBody === false ? undefined : res.data
            })

            // 特殊处理：未登录错误（PR4-0：后端统一回 code=4010，只认 code 不再做
            // 「登录/未授权/请先」中文子串匹配——子串会误伤含「请先」的业务文案，
            // 且后端文案英文化后整条判定失效）
            if (res.data.code === 4010 && !isDesktopHost()
                && accountGeneration === getCloudAccountGeneration()) {
              clearSession({ expired: true });
              if (isOnLoginPage()) {
                // 已经在登录页：会话清掉即可，再 reLaunch 一次只会重挂本页并重跑
                // onLoad 的请求，构成自激循环（见 isOnLoginPage 上方注释）
                console.warn('未登录，且已在登录页，跳过跳转');
              } else {
                console.warn('检测到未登录状态，准备跳转到登录页');
                uni.reLaunch({
                  url: '/pages/login/login',
                  success: () => {
                    console.log('已跳转到登录页');
                    uni.showToast({
                      title: t('common.loginExpired'),
                      icon: 'none',
                      duration: 2000
                    });
                  },
                  fail: (err) => {
                    console.error('跳转到登录页失败:', err);
                  }
                });
              }
            }

            // 把 code 附在 err 上：调用方（如 project-list.vue）判 err.code === 4010，
            // 不再对 err.message 做中文子串匹配
            const bizErr = new Error(errorMessage);
            bizErr.code = res.data.code;
            // 拒绝时附带的内容（如 PROFILE_CHANGED 带回这一项现在的值）
            if (res.data.data != null) bizErr.data = res.data.data;
            // 机器可读的拒绝原因（insufficient_credits / cross_border_consent_required 等）：
            // 双语 message 子串判不住，调用方认 reason。
            if (res.data.reason) {
              bizErr.reason = res.data.reason;
            }
            // 平台服务网关的失败分类。**必须原样带上来**：三类故障（未开放 / 上游挂了 /
            // 我们挂了）在用户眼里长得一模一样，下一步却完全不同，而 canUseOwnKey 决定
            // 要不要摆「改用自己的 Key」这个逃生门。丢在这一层等于后端白分了类。
            if (res.data.gatewayKind) {
              bizErr.gatewayKind = res.data.gatewayKind;
              bizErr.canUseOwnKey = res.data.canUseOwnKey !== false;
            }
            if (res.data.kind) bizErr.kind = res.data.kind;
            // dev-board#2204: FOREIGN_REPOSITORY names the folder; the UI words come from the locale, the path from here
            if (res.data.repoPath) bizErr.repoPath = res.data.repoPath;
            // 对话以外的功能撞上同意闸（听写、解析……）：工作台就地弹同意框，不让用户自己去设置里找
            if (bizErr.reason === 'cross_border_consent_required' && options.accountPrompt !== false && options.consentPrompt !== false) {
              uni.$emit?.('awd:consent-required')
            }
            if (isCreditsRequired(bizErr) && options.accountPrompt !== false) {
              // The rejected operation never ran. Opening the wallet must not turn it into success.
              import('@/utils/requireAccount.js')
                .then((m) => m.requireRecharge({ auto: true }))
                .catch((e) => console.warn('[api] 充值弹层不可用:', e))
            }
            reject(bizErr);
          }
        } else {
          // 如果没有 code 字段，直接返回数据（兼容旧接口）
          resolve(res.data);
        }
      },
      fail(err) {
        if (signal && signal.aborted) {
          reject(abortError());
          return;
        }
        // 完整打印网络请求失败的错误信息
        console.error('网络请求失败:', options.logBody === false ? ((err && err.errMsg) || '[request error omitted]') : err)
        console.error('错误详情:', {
          errMsg: err.errMsg,
          statusCode: err.statusCode,
          data: options.logBody === false ? '[document content omitted]' : err.data,
          header: err.header,
          cookies: err.cookies,
          requestUrl: url,
          requestMethod: options.method || 'GET',
          baseUrl: baseUrl,
          originalUrl: options.url
        })
        // 根据 errMsg 提供更准确的诊断信息
        const isEn = typeof isEnglish === 'function' && isEnglish()
        let diagnosticMessage = isEn ? 'Network request failed. Please check:' : '网络请求失败，请检查：'
        if (err.errMsg && err.errMsg.includes('request:fail')) {
          diagnosticMessage += isEn
            ? '\n1. Whether the backend service is running (check port 9696)'
              + '\n2. Whether the backend service started cleanly (check backend/app.log)'
              + '\n3. Whether the network connection is healthy'
              + `\n4. Configured API URL: ${baseUrl}`
              + '\n5. If using a tunnel, verify that the tunnel is active'
            : '\n1. 后端服务是否正在运行（检查端口 9696）'
              + '\n2. 后端服务是否启动成功（检查后端日志 backend/app.log）'
              + '\n3. 网络连接是否正常'
              + `\n4. 当前配置的 API 地址: ${baseUrl}`
              + '\n5. 如果使用内网穿透，请确认隧道是否正常运行'
        } else {
          diagnosticMessage += isEn
            ? '\n1. Network connectivity'
              + '\n2. Backend service status'
              + `\n3. Configured API URL: ${baseUrl}`
            : '\n1. 网络连接问题'
              + '\n2. 后端服务异常'
              + `\n3. 当前配置的 API 地址: ${baseUrl}`
        }
        console.error('诊断信息:', diagnosticMessage)
        reject(err);
      },
    });
    if (signal) {
      signal.addEventListener('abort', () => {
        try { if (task && typeof task.abort === 'function') task.abort(); } catch (e) { /* ignore */ }
        reject(abortError());
      }, { once: true });
    }
  });
}

// 查询公司基础信息（企查查等外部服务由后端统一封装）
// payload 建议结构：
// {
//   projectType: 'MAJOR_ASSET_RESTRUCTURING',
//   role: 'LISTED' | 'TARGET',
//   name: '公司名称'
// }
//
// 信封已收成标准的 `{code, data|message}`（2026-08-17）：网关失败经
// `GlobalExceptionHandler.handleGateway` 带上 `gatewayKind`（未开放 / 上游挂 / 我们挂 /
// 余额不足）与 `canUseOwnKey`，调用方可以据此给不同文案与不同的下一步。
// 旧写法是 `catch(RuntimeException)` → HTTP 500 + `{error, message}`，这两样信息全丢，
// 三类故障在企业数据这条路上长得一模一样。**别再按中文子串把分类猜回来**——
// api.js 早年那套「登录/未授权/请先」子串判定就是这么误伤业务文案的，PR4-0 已经拆掉。
// 「改用自己的 Key」这个逃生门仍然**不依赖**错误分类：系统管理「平台服务」面板每一行
// 都常驻一个折叠入口，并支持深链 `?nav=platform&service=qichacha` 就地展开那一项。
//
// 注：**这条今天没有 UI 调用方**（只在这里导出）。企业数据实际走的是 AI 工具那条路
// （EnterpriseDataTools 的 qichacha_query）。留着是因为它是那条路的孪生实现，
// 删掉以后要接回来更麻烦；改它时别指望在页面里看到效果。
export function fetchCompanyBasicInfo(payload) {
  return request({
    url: '/api/external/company/basic',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// ===================== AI 助手相关 API ==============}


// 注：aiChat（POST /api/ai/chat）已随 v1 同步对话通道一并移除。
// 对话走 SSE：见 /api/agent/connect + /api/agent/chat。

export function requestChatSuggestion(conversationId, modelId, runId = null) {
  // Q24：带上刚结束那一轮的 runId，建议的费用算进这一轮
  return request({ url: '/api/ai/suggestions', method: 'POST', data: { conversationId, modelId, ...(runId ? { runId } : {}) }, timeout: 20000, logBody: false, accountPrompt: false });
}

/** 「以后都这样」：刚答完的一轮要问律师哪几条（dev-board#2816）；没有要问的回 {}。 */
export function requestKeepAsk(conversationId) {
  return request({ url: `/api/ai/keep/${encodeURIComponent(conversationId)}`, method: 'POST', timeout: 65000, logBody: false, accountPrompt: false });
}

export function saveKeepAsk(conversationId, data) {
  return request({ url: `/api/ai/keep/${encodeURIComponent(conversationId)}/save`, method: 'POST', data, timeout: 40000, logBody: false });
}

export function undoKeepAsk(conversationId, saved) {
  return request({ url: `/api/ai/keep/${encodeURIComponent(conversationId)}/undo`, method: 'POST', data: { saved }, logBody: false });
}

/** 「AI 记住的」页：本案与所有案件两组；没有这个接口（网页版）时是 404。 */
export function getKeptLines(projectId) {
  return request({ url: '/api/ai/kept', method: 'GET', data: projectId ? { projectId } : {}, logBody: false });
}

/** action：edit / move / delete / restore */
export function changeKeptLine(action, data) {
  return request({ url: `/api/ai/kept/${action}`, method: 'POST', data, timeout: 40000, logBody: false });
}

/** The lawyer rejected, undid or rolled back AI changes: the local service voids the matter's earlier suggestions. No model call.
 * scope: { conversationId } or, when no conversation is open, { projectId }. */
export function withdrawChatSuggestions(scope) {
  return request({ url: '/api/ai/suggestions/withdrawn', method: 'POST', data: scope, logBody: false, accountPrompt: false });
}

export function recordChatSuggestionFeedback(id, feedback) {
  return request({ url: `/api/ai/suggestions/${encodeURIComponent(id)}/feedback`, method: 'POST', data: feedback, logBody: false, accountPrompt: false });
}

export function getAiHistory(params, { signal } = {}) {
  return request({
    signal,
    url: '/api/ai/history',
    method: 'GET',
    params: params
  });
}

export const issueAgentConversation = (projectId, conversationScope, conversationId) => request({
  url: '/api/agent/conversations', method: 'POST', data: { projectId, conversationScope, conversationId },
})

export function getAiConversations(projectId) {
  return request({
    url: '/api/ai/conversations',
    method: 'GET',
    params: { projectId }
  });
}

// 历史列表「按标题或内容过滤」的内容部分：返回问句或回答含 q 的会话 id（patrol 20261202-0450）
export function searchAiConversations(projectId, q) {
  return request({
    url: '/api/ai/conversations/search',
    method: 'GET',
    params: { projectId, q }
  });
}

/**
 * 获取对话元数据：文件变动和Token使用量
 * @param {string} conversationId 对话ID
 */
export function getConversationMetadata(conversationId) {
  return request({
    url: `/api/ai/conversation/${conversationId}/metadata`,
    method: 'GET'
  });
}

/**
 * 重命名会话（dev-board#796）。写会话首条消息的 conversationTitle，
 * 与 LLM 自动起名同一存储位；后端校验 1-60 字。
 */
export function renameAiConversation(conversationId, title) {
  return request({
    url: `/api/ai/conversation/${conversationId}/title`,
    method: 'POST',
    data: { title }
  });
}

/**
 * 置顶 / 取消置顶会话（dev-board#796）。只影响列表排序。
 */
export function pinAiConversation(conversationId, pinned) {
  return request({
    url: `/api/ai/conversation/${conversationId}/pin`,
    method: 'POST',
    data: { pinned: !!pinned }
  });
}

/**
 * 删除整条会话（dev-board#796）。后端只删消息本体——文件产物、检查点、
 * token 用量记录都不随删；进行中的会话后端回 409（先停再删）。
 */
export function deleteAiConversation(conversationId) {
  return request({
    url: `/api/ai/conversation/${conversationId}`,
    method: 'DELETE'
  });
}

/**
 * 把一条会话复制成一条新的可写本地会话。后端返回 {code:0, data:{conversationId}}，
 * 这里剥掉信封直接给 {conversationId}。
 *
 * 两种用法：
 * - 不给 until（dev-board#298）：整条复制。插件镜像会话（sourceChannel 非空、只读）
 *   的「另起分支继续」走这条。
 * - 给 until（dev-board#779 K18「从此分叉」）：只复制到那条消息为止（含该条），
 *   原会话一个字都不动。定位键与回退同一套——历史回灌的气泡有主键（untilMessageId），
 *   本次会话内刚发出的只有 untilClientRequestId（主键要等编排器落库才生成）。
 *
 * @param {string} conversationId 源会话
 * @param {{messageId?: string|null, clientRequestId?: string|null}} [until] 分叉点定位键
 */
export function forkAiConversation(conversationId, until) {
  const data = {};
  if (until && until.messageId) data.untilMessageId = String(until.messageId);
  if (until && until.clientRequestId) data.untilClientRequestId = String(until.clientRequestId);
  return request({
    url: `/api/ai/conversation/${conversationId}/fork`,
    method: 'POST',
    data,
    header: { 'Content-Type': 'application/json' }
  }).then(unwrapEnvelope);
}

function pptErrorMeta(err) {
  if (err && err.data && typeof err.data === 'object') {
    if (!err.reason && err.data.reason) err.reason = err.data.reason;
    if (!err.officialPermit && err.data.officialPermit) err.officialPermit = err.data.officialPermit;
    if (!err.provider && err.data.provider) err.provider = err.data.provider;
  }
  throw err;
}

/**
 * 执行 PPT 生成
 * payload: { topic, projectId, parentId, fileName, style, language, modelId, conversationId, exportEditable, officialPermit? }
 */
export function performPptGeneration(payload) {
  return request({
    url: '/api/agent/ppt/generate',
    method: 'POST',
    data: payload,
    // With a one-time permit the chat asks for the consent itself and then sends the same request again.
    consentPrompt: !(payload && payload.officialPermit),
    // Always suppress request & response body logs so officialPermit can never appear in console logs.
    logBody: false,
    header: {
      'Content-Type': 'application/json',
    },
  }).catch(pptErrorMeta);
}

/**
 * 只重新生成一份 PPT 里缺的页（上一次只做出一部分）。后台异步跑，进度走同一套后台任务事件，
 * 结果是一条新的 ppt_generation_result（retryOf=true）。4xx 时 reject 的 message 是后端给的原因。
 * payload: { conversationId, projectId, fileId, exportEditable, officialPermit? }
 */
export function retryMissingPptPages(payload) {
  return request({
    url: '/api/agent/ppt/retry-missing',
    method: 'POST',
    data: payload,
    consentPrompt: !(payload && payload.officialPermit),
    // Always suppress request & response body logs: even the first 409 response carries an issued officialPermit.
    logBody: false,
    header: {
      'Content-Type': 'application/json',
    },
  }).then((res) => {
    // 回 200 但体里是 {status:'error'} 也算没开始
    if (res && res.status === 'error') {
      const err = new Error(res.message || '');
      if (res.reason) err.reason = res.reason;
      throw err;
    }
    return res;
  }, pptErrorMeta);
}

/**
 * 停止一个正在跑的后台任务（PPT 生成等长任务）。
 *
 * 后端 `POST /api/agent/tasks/cancel`，请求体 { conversationId, taskId }；
 * 归属校验按 conversationId（与 GET /api/agent/tasks/active 同口径），
 * 任务已经结束时返回 404「该任务已经结束，无需停止」。
 *
 * **调用方文案只许说「正在停止」**：取消只改任务簿记并广播 background_task_complete，
 * 已经交给 pptx-service 的活儿会继续跑完（cancel(true) 打不断在途的 HTTP 调用）。
 */
export function cancelBackgroundTask(conversationId, taskId) {
  return request({
    url: '/api/agent/tasks/cancel',
    method: 'POST',
    data: { conversationId, taskId },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// ===================== 插件后台任务（插件规范 v2.4 §11 Jobs） ==============}

// 与上面的 Agent 后台任务是两套簿记：这套按项目归属、id 是 ULID、由 PluginJobService 驱动，
// 进度经 SSE client_action `plugin_job_progress` 推送；这三个封装给列表/详情/取消用。
export function listPluginJobs(projectId) {
  return request({
    url: `/api/plugin-jobs?projectId=${encodeURIComponent(projectId)}`,
    method: 'GET',
  });
}

export function getPluginJob(jobId) {
  return request({
    url: `/api/plugin-jobs/${encodeURIComponent(jobId)}`,
    method: 'GET',
  });
}

// 取消只翻标记 + 中断任务线程；任务体要在 checkCancelled 处配合才会真正停下，文案只许说「正在停止」
export function cancelPluginJob(jobId) {
  return request({
    url: `/api/plugin-jobs/${encodeURIComponent(jobId)}/cancel`,
    method: 'POST',
  });
}

// 获取 AI 公共配置（如默认供应商）
export function getAiConfig() {
  return request({
    url: '/api/ai/config',
    method: 'GET'
  });
}

// 用户自己的 AI 账户（dev-board#2863，INTERFACE.md §2）。
// 仅桌面本地模式存在；服务端返回 404 时由调用方隐藏整块。密钥绝不经过这些 HTTP 接口。
// 后端拒绝时回 HTTP 400 + { reason }（INTERFACE.md §2）；页面按 reason 说明原因。
function ownAiReason(err) {
  if (err && !err.reason && err.data && err.data.reason) err.reason = err.data.reason;
  throw err;
}

export function getOwnAiAccount() {
  return request({
    url: '/api/ai/own-account',
    method: 'GET',
    accountPrompt: false,
  }).then(unwrapEnvelope, ownAiReason);
}

export function setOwnAiActive(provider) {
  return request({
    url: '/api/ai/own-account/active',
    method: 'PUT',
    data: { provider: provider || null },
    header: { 'Content-Type': 'application/json' },
    accountPrompt: false,
  }).then(unwrapEnvelope, ownAiReason);
}

export function saveOwnAiModels(provider, { model, auxModel } = {}) {
  return request({
    url: `/api/ai/own-account/${encodeURIComponent(provider)}/models`,
    method: 'PUT',
    data: { model: model || '', auxModel: auxModel || '' },
    header: { 'Content-Type': 'application/json' },
    accountPrompt: false,
  }).then(unwrapEnvelope, ownAiReason);
}

/**
 * 获取当前区域可用的模型目录。
 *
 * 前端**不许再硬编码模型清单**：历史上有三份互不同步的副本（后端 AllowedModels、
 * ChatInterface.vue 的数组、project-overview.vue 的死代码），后果是「后端加了模型
 * 用户看不到、前端写的 id 被工厂静默回落成默认模型」。唯一事实来源是后端白名单。
 *
 * 响应：{ networkRegion, networkRegionMode, networkRegionBasis, defaultModel,
 *        models: [{ id, name, vendor, region, contextLength, vision,
 *                   inputPricePerM, outputPricePerM, tiered }] }
 * models 只含当前网络区域实测可用的模型（境内拿不到国际档，OpenRouter 会返 403 region）。
 *
 * vision（boolean）= 该模型能否直接读图。不支持时后端自动把图片降级成 OCR 转写文本，
 * 前端不需要拦截，但必须在选模型的那一刻就把降级说清楚。**缺字段要当「未知」处理**：
 * 旧后端与拉取失败都会让它是 undefined，当成 false 会对所有模型误报「不支持读图」。
 */
export function fetchAiModels({ accountPrompt = true } = {}) {
  return request({
    url: '/api/ai/models',
    method: 'GET',
    accountPrompt
  });
}

/**
 * 本机 Ollama 连通性与模型探测（供应商向导的本地档没有密钥可校验，只能靠探测）。
 *
 * 刻意不收 baseUrl 参数：地址由后端从自己的配置里读。放开等于把后端做成
 * 可以被前端指使的内网探测跳板（云后端与桌面后端共用同一套代码）。
 *
 * 响应恒为 200（SERVICE_DOWN 也是一种正常结论，不是 HTTP 错误）：
 * { status: 'READY' | 'MODEL_MISSING' | 'SERVICE_DOWN', baseUrl, targetModel,
 *   installedModels: string[], message, nextStep, command }
 * command 由后端原样给出（就绪时为 null），前端不要自己拼 `ollama pull`——
 * 目标模型是后端按「入参 > DB > yml」解析的，前端拼的容易和它不一致。
 *
 * @param {string} [model] 可选：探测指定模型（向导里用户还没保存设置就想先试）
 */
export function probeOllama(model) {
  return request({
    url: '/api/ai/ollama/probe',
    method: 'GET',
    data: model ? { model } : {}
  });
}

/**
 * 本机转写（asr-service）就绪探测。与 Ollama 那条同一个范式，理由也相同：
 * 「录音不出本机」这一档没有密钥可校验，只能探。
 *
 * 响应恒为 200：
 * { status: 'READY' | 'MODEL_MISSING' | 'SERVICE_DOWN', baseUrl, model,
 *   diarization: boolean, message, nextStep }
 *
 * **MODEL_MISSING 与 SERVICE_DOWN 必须分开渲染**：前者要下一个 GB 级模型，
 * 后者是重启应用，合并成一句「不可用」等于让律师在录完两小时之后才发现自己没有出路。
 * diarization 从接口读、不在前端写死：本地档没有说话人分离是要写给用户看的取舍。
 */
export function probeLocalAsr() {
  return request({
    url: '/api/asr/local/probe',
    method: 'GET'
  });
}

// 获取插件列表
export function getPlugins() {
  return request({
    url: '/api/plugins/list',
    method: 'GET'
  });
}

// 启用 / 禁用插件（仅管理员）
export function setPluginEnabled(pluginId, enabled) {
  return request({
    url: `/api/plugins/${encodeURIComponent(pluginId)}/${enabled ? 'enable' : 'disable'}`,
    method: 'POST'
  });
}

// 批准插件当前的工具定义（权限升级的工具批准前对 Agent 不可用；仅管理员）。
// token 取自 /api/plugins/list 的 toolApprovalToken；查看期间插件又变了会被拒绝（409）。
export function approvePluginToolChanges(pluginId, token) {
  return request({
    url: `/api/plugins/${encodeURIComponent(pluginId)}/tool-approval`,
    method: 'POST',
    data: { token },
    header: { 'Content-Type': 'application/json' },
  });
}

// 在线插件广场：拉取官网注册表列表（仅含已审核签名的插件）
export function getPluginMarket({ accountPrompt = true } = {}) {
  return request({
    url: '/api/plugins/market/list',
    method: 'GET',
    accountPrompt,
  });
}

// 安装 / 更新在线插件（仅管理员）。后端会验签 + 逐文件校验哈希，装后默认停用。
export function installMarketPlugin(pluginId) {
  return request({
    url: '/api/plugins/market/install',
    method: 'POST',
    data: { id: pluginId },
    header: { 'Content-Type': 'application/json' },
  });
}

// 卸载在线安装的插件（仅管理员）
export function uninstallMarketPlugin(pluginId) {
  return request({
    url: '/api/plugins/market/uninstall',
    method: 'POST',
    data: { id: pluginId },
    header: { 'Content-Type': 'application/json' },
  });
}

// Web 面板直调本插件的 JAR 工具（规范 v2.5）：登录会话 + 项目写权限 + 工具须为该插件声明；
// 返回 { code, output }，output 是工具的原始字符串输出（通常是 JSON 或 "Error: ..."）
export function invokePluginTool(pluginId, toolName, projectId, args) {
  return request({
    url: `/api/plugins/${pluginId}/tools/${toolName}`,
    method: 'POST',
    data: { projectId, args: args || {} },
    header: { 'Content-Type': 'application/json' },
  });
}

// Web 插件桥 ai.request 的服务端落点（规范 v2.7 P2）：插件经平台 Credits 通道调辅助模型。
// 返回 { code, text, modelId } 或 { code:1, errorCode, message }
export function pluginAiComplete(pluginId, projectId, payload) {
  return request({
    url: `/api/plugins/${pluginId}/ai/complete`,
    method: 'POST',
    data: Object.assign({ projectId }, payload || {}),
    header: { 'Content-Type': 'application/json' },
  });
}

// ==== 声明式贡献点（规范 v2.9 P4）====

// 已启用插件贡献的文书模板清单 -> { code, templates: [{pluginId, id, name, genre, description, fileExt}] }
export function getContributedTemplates() {
  return request({ url: '/api/plugins/contributed/templates', method: 'GET' });
}

// 从贡献模板创建项目文件（登录 + 项目写权限）-> { code, fileId, name }
export function createFileFromContributedTemplate(pluginId, templateId, projectId, parentId, name) {
  return request({
    url: '/api/plugins/contributed/templates/create',
    method: 'POST',
    data: { pluginId, templateId, projectId, parentId, name },
    header: { 'Content-Type': 'application/json' },
  });
}

// 插件设置：声明 + 当前值（secret 只回显尾 4 位）-> { code, settings: [...] }
export function getPluginSettings(pluginId, projectId = null) {
  return request({ url: `/api/plugins/${pluginId}/settings`, method: 'GET', data: projectId == null ? {} : { projectId }, logBody: false });
}

// Fixed platform routes; plugins never supply an arbitrary URL or host session header.
export function pluginPlatformRequest(pluginId, action, params = {}, signal) {
  const base = `/api/plugins/${encodeURIComponent(pluginId)}`
  const connection = `${base}/connections/${encodeURIComponent(params.connectionId || params.id || '')}`
  const routes = {
    'connections.list': ['GET', `${base}/connections`, {}],
    'connections.connect': ['POST', `${connection}/connect`, { token: params.token }],
    'connections.authorize': ['POST', `${connection}/authorize`, {}],
    'connections.disconnect': ['POST', `${connection}/disconnect`, {}],
    'connections.request': ['POST', `${connection}/request`, { operation: params.operation, params: params.params, projectId: params.projectId }],
    'billing.status': ['GET', `${base}/billing`, params.connectionId == null ? {} : { connectionId: params.connectionId }],
    'billing.checkout': ['GET', `${base}/billing/checkout`, params.connectionId == null ? {} : { connectionId: params.connectionId }],
    'mcp.servers': ['GET', `${base}/mcp/servers`, { projectId: params.projectId }],
    'mcp.call': ['POST', `${base}/mcp/call`, { serverId: params.serverId, name: params.name, arguments: params.arguments, projectId: params.projectId }]
  }
  const route = routes[action]
  if (!route) return Promise.reject(new Error('Unknown plugin platform action'))
  return request({ method: route[0], url: route[1], data: route[2], signal, logBody: false, timeout: 60000, accountPrompt: false })
}

export const getBundledPlugins = () => request({ url: '/api/plugins/bundled', method: 'GET' })
export const installBundledPlugin = id => request({ url: `/api/plugins/bundled/${encodeURIComponent(id)}/install`, method: 'POST' })

export function getPluginBillingPlans(pluginId) {
  return request({
    url: `/api/plugins/${encodeURIComponent(pluginId)}/billing/plans`,
    method: 'GET',
    logBody: false,
    accountPrompt: false,
  }).then(unwrapEnvelope);
}

export function createPluginSubscriptionOrder(pluginId, data) {
  return request({
    url: `/api/plugins/${encodeURIComponent(pluginId)}/billing/subscribe`,
    method: 'POST',
    data,
    logBody: false,
    header: { 'Content-Type': 'application/json' },
    accountPrompt: false,
  }).then(unwrapEnvelope);
}

export function getPluginBillingOrderStatus(pluginId, outTradeNo) {
  return request({
    url: `/api/plugins/${encodeURIComponent(pluginId)}/billing/order-status`,
    method: 'GET',
    data: { outTradeNo },
    logBody: false,
    accountPrompt: false,
  }).then(unwrapEnvelope);
}

// 保存已声明设置：installation 仅管理员，user/project 按身份与项目权限校验。
export function savePluginSettings(pluginId, values, projectId = null) {
  return request({
    url: `/api/plugins/${pluginId}/settings${projectId == null ? '' : '?projectId=' + encodeURIComponent(projectId)}`,
    method: 'POST',
    data: values,
    logBody: false,
    header: { 'Content-Type': 'application/json' },
  });
}

// 插件贡献的样式画像清单 -> { code, profiles: [{pluginId, id, name, selected}] }
export function getContributedStyleProfiles() {
  return request({ url: '/api/plugins/contributed/style-profiles', method: 'GET' });
}

// 选定/清除全局默认画像（仅管理员）；ref 形如 "<pluginId>:<profileId>"，空 = 清除
export function selectContributedStyleProfile(ref) {
  return request({
    url: '/api/plugins/contributed/style-profiles/select',
    method: 'POST',
    data: { ref: ref || '' },
    header: { 'Content-Type': 'application/json' },
  });
}

// 插件贡献的外观皮肤清单 -> { code, selected, themes: [{pluginId, id, name, description, selected, lightTokens, darkTokens, fonts, effects, previewSwatches}] }
export function getContributedThemes() {
  return request({ url: '/api/plugins/contributed/themes', method: 'GET' });
}

// 选定/清除全局外观皮肤；ref 形如 "<pluginId>:<themeId>"，空或 "default" = 恢复默认内置皮肤
export function selectContributedTheme(ref) {
  return request({
    url: '/api/plugins/contributed/themes/select',
    method: 'POST',
    data: { ref: ref || '' },
    header: { 'Content-Type': 'application/json' },
  });
}

// 重新扫描 plugins/ 目录（仅管理员）
export function rescanPlugins() {
  return request({
    url: '/api/plugins/rescan',
    method: 'POST'
  });
}

// 插件开发：在项目「插件开发/<id>/」目录下创建骨架（manifest.json + web/index.html + web/awd-plugin-sdk.js）
export function pluginDevScaffold(projectId, id, name) {
  return request({
    url: '/api/plugins/dev/scaffold',
    method: 'POST',
    data: { projectId, id, name },
    header: { 'Content-Type': 'application/json' },
  });
}

// 插件开发：列出该项目「插件开发」目录下的插件项目及本机安装状态
export function pluginDevStatus(projectId) {
  return request({
    url: '/api/plugins/dev/status',
    method: 'GET',
    params: { projectId },
  });
}

// 插件开发：把某个插件项目装进本机 plugins/ 并热重扫，装完即启用
export function pluginDevInstall(projectId, folderId) {
  return request({
    url: '/api/plugins/dev/install',
    method: 'POST',
    data: { projectId, folderId },
    header: { 'Content-Type': 'application/json' },
  });
}

// 插件开发：卸载本机安装（仅限 dev 来源），不动项目里的源码文件夹
export function pluginDevUninstall(id) {
  return request({
    url: '/api/plugins/dev/uninstall',
    method: 'POST',
    data: { id },
    header: { 'Content-Type': 'application/json' },
  });
}

// ==================== 能力槽与能力包（设计稿 2026-09-07-capability-slots-self-upgrade-design） =============}

// 一个「能力槽」= 一项可替换的能力（首期只有诉讼可视化出图引擎）。以下六个接口一律 admin。

// 槽列表 + 候选实现 + 当前选择 + 开发者模式开关状态
export function getCapabilities() {
  return request({
    url: '/api/capabilities',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 切换某个槽的实现；ref 用候选里的原文（builtin / pack:<id> / plugin:<插件id>:<实现id>）
export function selectCapability(slot, ref) {
  return request({
    url: `/api/capabilities/${encodeURIComponent(slot)}/select`,
    method: 'POST',
    data: { ref },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 回到上一次选择（再点一次又切回来）
export function rollbackCapability(slot) {
  return request({
    url: `/api/capabilities/${encodeURIComponent(slot)}/rollback`,
    method: 'POST',
    data: {},
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 只拉取与校验，返回安装计划（不落盘）。真正安装要再调 applyCapabilityPlan
export function planCapabilityInstall(url) {
  return request({
    url: '/api/capabilities/plan',
    method: 'POST',
    data: { url },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 按 planId 落盘并安装
export function applyCapabilityPlan(planId) {
  return request({
    url: '/api/capabilities/apply',
    method: 'POST',
    data: { planId },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 开发者模式：打开后才允许安装未签名的 process 型能力包（默认关）
export function setCapabilityDevMode(enabled) {
  return request({
    url: '/api/capabilities/dev-mode',
    method: 'PUT',
    data: { enabled },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 获取 Skill 列表（规范见 docs/SKILL_SPEC.md）
export function getSkills() {
  return request({
    url: '/api/skills/list',
    method: 'GET'
  });
}

// 获取内置常驻工作流（懒人模式，dev-board#1438）的多版本与当前项目选中态
export function getBuiltinWorkflows(projectId) {
  const query = projectId ? `?projectId=${encodeURIComponent(String(projectId))}` : '';
  return request({
    url: `/api/skills/builtin-workflows${query}`,
    method: 'GET'
  });
}

// 新建或编辑内置常驻工作流的自定义版本（系统默认版只读兜底）
export function saveBuiltinWorkflowVersion(skillId, payload) {
  return request({
    url: `/api/skills/builtin-workflows/${encodeURIComponent(skillId)}/versions`,
    method: 'POST',
    data: payload || {},
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 切换当前项目或全局默认选用的内置常驻工作流版本
export function selectBuiltinWorkflowVersion(skillId, payload) {
  return request({
    url: `/api/skills/builtin-workflows/${encodeURIComponent(skillId)}/select`,
    method: 'POST',
    data: payload || {},
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 删除内置常驻工作流的自定义版本
export function deleteBuiltinWorkflowVersion(skillId, versionId, projectId) {
  const query = projectId ? `?projectId=${encodeURIComponent(String(projectId))}` : '';
  return request({
    url: `/api/skills/builtin-workflows/${encodeURIComponent(skillId)}/versions/${encodeURIComponent(versionId)}/delete${query}`,
    method: 'POST',
    data: projectId ? { projectId: String(projectId) } : {},
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 启用 / 禁用 Skill（仅管理员）
export function setSkillEnabled(skillId, enabled) {
  return request({
    url: `/api/skills/${encodeURIComponent(skillId)}/${enabled ? 'enable' : 'disable'}`,
    method: 'POST'
  });
}

// 设置 Skill 生效方式（仅管理员）：mode = 'auto' | 'manual' | 'disabled'
export function setSkillActivation(skillId, mode) {
  return request({
    url: `/api/skills/${encodeURIComponent(skillId)}/activation`,
    method: 'POST',
    data: { mode },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 重新扫描 skills/ 目录（仅管理员）
export function rescanSkills() {
  return request({
    url: '/api/skills/rescan',
    method: 'POST'
  });
}

// 在线 Skill 广场：拉取官网注册表列表（登录即可查看）
export function getSkillMarket() {
  return request({
    url: '/api/skills/market/list',
    method: 'GET'
  });
}

// 安装 / 重装在线 Skill（仅管理员，重装即更新）
export function installMarketSkill(skillId) {
  return request({
    url: '/api/skills/market/install',
    method: 'POST',
    data: { id: skillId },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 把本机创建（一句话写 Skill）的 Skill 发布到官网 Marketplace（仅管理员；需已连接账户）。
// 返回原始信封：失败时 code=1 + message，reason 为官网机器码（id_taken…）或 not_connected。
export function publishSkill(skillId) {
  return request({
    url: `/api/skills/${encodeURIComponent(skillId)}/publish`,
    method: 'POST',
    data: {},
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 卸载在线安装的 Skill（仅管理员）
export function uninstallMarketSkill(skillId) {
  return request({
    url: '/api/skills/market/uninstall',
    method: 'POST',
    data: { id: skillId },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 预览开放标准 SKILL.md 导入（仅解析声明式元数据与安全提示，不落盘、不执行脚本）
export function previewSkillMdImport(payload) {
  return request({
    url: '/api/skills/import/skill-md/preview',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 安全导入开放标准 SKILL.md（仅管理员）
export function importSkillMd(payload) {
  return request({
    url: '/api/skills/import/skill-md',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 导入或预览 .zip 压缩包形式的 SKILL.md 文件夹
export async function importSkillMdZip(file, options = {}) {
  const form = new FormData();
  form.append('file', file);
  form.append('overwrite', options.overwrite ? 'true' : 'false');
  form.append('previewOnly', options.previewOnly ? 'true' : 'false');
  const headers = {};
  const sessionId = getSessionId();
  if (sessionId) headers['X-Session-Id'] = sessionId;
  const resp = await fetch(`${getApiBaseUrl()}/api/skills/import/skill-md/zip`, {
    method: 'POST',
    headers,
    body: form,
  });
  const down = await noteResponse(resp.url, resp, 'POST');
  if (down) throw down;
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok || (data && data.code !== undefined && data.code !== 0)) {
    const err = new Error((data && data.message) || t('common.serviceErrorRetryLater'));
    err.statusCode = resp.status;
    err.code = data && data.code;
    throw err;
  }
  return data;
}

// 导出任意已安装 Skill 为开放标准 SKILL.md
export function exportSkillMd(skillId, lang) {
  const query = `?id=${encodeURIComponent(skillId)}${lang ? `&lang=${encodeURIComponent(lang)}` : ''}`;
  return request({
    url: `/api/skills/export/skill-md${query}`,
    method: 'GET',
  });
}

// 零 AI 成本解析 table-columns.yaml / SKILL.md 为表格审阅 Playbook 列定义
export function parseTabularSkillPlaybook(payload) {
  return request({
    url: '/api/skills/import/tabular-skill',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 原生资源包（native pack）：重资源功能的运行时下载安装，规范见 docs/NATIVE_PACK_DISTRIBUTION.md §4.3

// 四个可选组件的一次性快照（后端 PackController.optionalComponents）。
// 这条端点**不发网络请求**（体积取内存/落盘快照，0 = 未知），首次登录面板可以放心在
// 登录后立刻调它；要精确体积再按需打 packInfo。
export function checkExternalDependencies() {
  return request({ url: "/api/external-dependencies", method: "GET", timeout: 25000 });
}

export function optionalComponents() {
  return request({
    url: '/api/packs/optional-components',
    method: 'GET'
  });
}

// 查询安装状态（登录即可）：{state, installedVersion, bytesDownloaded, bytesTotal, error}
export function packStatus(packId) {
  return request({
    url: `/api/packs/${encodeURIComponent(packId)}/status`,
    method: 'GET'
  });
}

// 查询最新版本与总体积（登录即可）：{latestVersion, totalSize}，装前的大小提示用
export function packInfo(packId) {
  return request({
    url: `/api/packs/${encodeURIComponent(packId)}/info`,
    method: 'GET'
  });
}

// 安装（仅管理员）：后端异步启动下载，已在装则幂等返回当前进度，前端轮询 packStatus 展示
export function packInstall(packId) {
  return request({
    url: `/api/packs/${encodeURIComponent(packId)}/install`,
    method: 'POST'
  });
}

// 追新（仅管理员）：后端同步查一次 registry，有新版才开始异步下载
// 返回 {upgrading: bool, latestVersion}；upgrading=true 时前端照安装那样轮询 packStatus
export function packUpgrade(packId) {
  return request({
    url: `/api/packs/${encodeURIComponent(packId)}/upgrade`,
    method: 'POST'
  });
}

// 卸载（仅管理员）：删除本机已下载的资源包目录
export function packUninstall(packId) {
  return request({
    url: `/api/packs/${encodeURIComponent(packId)}/uninstall`,
    method: 'POST'
  });
}

/**
 * 将一段 AI 文本（markdown）导出为 Word 文档并落地到项目文件树中（后端生成 docx）
 * payload: { projectId, parentId, fileName, markdown | content }
 */
export function exportAiDocx(payload) {
  return request({
    url: '/api/ai/export-docx',
    method: 'POST',
    data: {
      projectId: String(payload.projectId),
      parentId: payload.parentId,
      fileName: payload.fileName,
      markdown: payload.markdown || payload.content,
      conversationId: payload.conversationId
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

/**
 * 回退对话历史到指定消息并编辑重发（edit-and-resend）。
 *
 * 语义：目标消息**连同其后**的全部记录一起删（前端把目标正文回填输入框让用户改了重发，
 * 留着它库里会出现两条连着的 USER 行）。后端 truncateHistory 与本注释同源，改一处要改两处。
 * 删之前后端会先把原路径整条存成一条「… · 回退前存档」的会话，所以这不是不可恢复的操作。
 *
 * @param conversationId 对话ID
 * @param locator 定位键 { messageId, clientRequestId }，至少给一个：
 *   messageId 是 project_ai_message 主键（从 GET /api/ai/history 回灌的气泡才有），
 *   clientRequestId 是本次会话内发出时生成的幂等键（live 气泡靠它，主键那时还不存在）。
 * @returns {Promise<{status, archivedConversationId}>}
 */
export function rollbackConversation(conversationId, locator = {}) {
  return request({
    url: '/api/agent/history/rollback',
    method: 'POST',
    data: {
      conversationId,
      messageId: locator.messageId == null ? null : String(locator.messageId),
      clientRequestId: locator.clientRequestId || null
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// ===================== 后台管理相关 API ==============}


// 获取后台配置（外部服务 + AI 配置）
export function getAdminConfig() {
  return request({
    url: '/api/admin/config',
    method: 'GET',
  });
}

// 保存后台配置
export function saveAdminConfig(payload) {
  return request({
    url: '/api/admin/config',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 获取用户列表（仅管理员）
export function getAdminUsers() {
  return request({
    url: '/api/admin/users',
    method: 'GET',
  });
}

// 记录《服务条款》《隐私政策》的同意版本（登录页勾选后调用，只记录不设闸）
export function acceptLegalAgreement(version) {
  return request({
    url: '/api/license/agreement',
    method: 'POST',
    data: { version },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 首启初始化（原 getWizardStatus / submitWizard）已由后端 DataInitializer 接管（登录后置，
// dev-board#1046）：单机版启动期把 ai.activeProvider 默认成官方通道并收口向导标记，前端不再提交。
// 后端 /api/admin/wizard 端点保留（团队服务器首启、桌面壳用 GET 验明后端 build 指纹）。

// 创建项目接口
// payload: 项目创建请求数据
export function createProject(payload) {
  return request({
    url: '/api/projects',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// IDE 化本地文件夹项目：打开/新建本地文件夹作为项目
// payload: { localRoot, createFolder, name, openFileName, allowNested }
// Before opening nested folders, data may request requiresNestedConfirmation with overlappingProjectNames.
// 返回 { code: 0, data: { projectId, name, reused, openFileId, importedCount, truncated, truncatedCount } }
export function openLocalProject(payload) {
  return request({
    url: '/api/projects/open-local',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 单文件仅登记明确选择的文件，不扫描父目录；保存仍写回原文件。
export function openLocalFile(payload) {
  return request({
    url: '/api/projects/open-local-file',
    method: 'POST',
    data: payload,
    header: { 'Content-Type': 'application/json' },
  });
}

// 项目物理根目录（「在 Finder 中显示」）
export function getProjectLocalPath(projectId) {
  return request({
    url: `/api/projects/${projectId}/local-path`,
    method: 'GET',
  });
}

// 文件物理路径（「在 Finder 中显示」）
export function getFileLocalPath(fileId) {
  return request({
    url: `/api/files/${fileId}/local-path`,
    method: 'GET',
  });
}

// ===================== 授权（解锁门）相关 API ==============}


// 查询本机授权状态：{ unlocked, mode: 'none'|'trial'|'account', plan,
//                    accountConnected, edition: 'paid'|'trial'|'none' }
// 界面上一律读 edition：mode 只是授权票据，先用试用码解锁、后连账户的用户 mode 永远是 trial。
// 旧后端没有 edition/accountConnected 两字段，调用方要各自兜底。
export function getLicenseStatus({ timeout } = {}) {
  return request({
    url: '/api/license/status',
    method: 'GET',
    ...(timeout ? { timeout } : {}),
  });
}

// 激活：试用码（离线验签）或账户 Key（在线校验）
// 成功 200 { unlocked: true, mode }；失败 400 { message }（request 层已转成 reject）
export function activateLicense(code) {
  return request({
    url: '/api/license/activate',
    accountAuthAttempt: true,
    method: 'POST',
    data: { code },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(cloudAccountChanged);
}

// 当前站点与可选站点（双主站）。
// 返回 { current, pinned, multiSite, sites: [{ id, displayName, baseUrl, accountPageUrl }] }
// 平台 AI 跨境单独同意的就地征求（对话里的同意卡、启动时的征求框）。
// GET → { required, consentAt, shared（整台机器共用的那份，不是自己那份）, site: 'cn'|'intl', noticeVersion }；POST 记同意，DELETE 撤回，都当场生效。
export function getCrossBorderConsent() {
  return request({ url: '/api/ai/cross-border-consent', method: 'GET' })
}

// 改完广播当前状态：设置页可能同时开着（在对话的同意卡里点了同意）
async function changeCrossBorderConsent(method) {
  const res = await request({ url: '/api/ai/cross-border-consent', method })
  uni.$emit?.('awd:consent-changed', (res && (res.data || res).consentAt) || '', !!(res && (res.data || res).shared))
  return res
}

export function acceptCrossBorderConsent() {
  return changeCrossBorderConsent('POST')
}

export function withdrawCrossBorderConsent() {
  return changeCrossBorderConsent('DELETE')
}

/** 复制、导出回答时的可见标识「AI生成内容」（dev-board#3062）：这个对话要不要加、要不要先问。不带对话号 = 设置页。 */
export function getVisibleLabel(conversationId) {
  const query = conversationId ? `?conversationId=${encodeURIComponent(conversationId)}` : ''
  return request({ url: `/api/ai/visible-label${query}`, method: 'GET', timeout: 5000, accountPrompt: false })
}

/** off = 申请不加；termsVersion 是用户看到的那一版条款 */
export function setVisibleLabelOff(off, termsVersion) {
  return request({ url: '/api/ai/visible-label', method: 'PUT', data: { off, termsVersion } })
}

/** 只记在这台电脑上：什么时候复制过、带没带标识，不含文字 */
export function recordAnswerCopied(conversationId, labelled) {
  return request({ url: '/api/ai/visible-label/copied', method: 'POST', data: { conversationId, labelled }, accountPrompt: false })
}

/** AI 直接生成的文件（dev-board#3062）：要不要问，以及刚才那批里还带标识的文件 */
export function getLabelledFiles(projectId) {
  return request({ url: `/api/ai/visible-label/made?projectId=${encodeURIComponent(projectId)}`, method: 'GET', accountPrompt: false })
}

export function removeVisibleLabel(projectId, fileIds) {
  return request({ url: '/api/ai/visible-label/made/remove', method: 'POST', data: { projectId, fileIds } })
}

export function getSiteStatus() {
  return request({
    url: '/api/site',
    method: 'GET',
  });
}

// 切换站点。**破坏性动作**：会清掉旧站的账户连接、权益缓存、平台 AI 密钥，
// 以及 account 模式的授权票据（试用码票据保留）。调用方必须先做二次确认。
// 成功 200 { site, changed, licenseCleared, accountCleared, restartRecommended }；
// 失败 400 { message }（request 层已转成 reject）
export function selectSite(site) {
  return request({
    url: '/api/site/select',
    method: 'POST',
    data: { site },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(cloudAccountChanged);
}

// 解除授权：回到未解锁状态
export function deactivateLicense() {
  return request({
    url: '/api/license/deactivate',
    method: 'POST',
  }).then(cloudAccountChanged);
}

// ===================== 插件访问令牌（awdt_ 设备令牌）相关 API ==============}

//
// 供 Microsoft Office 插件等外部客户端连接本机后端。桌面端单机免登、本机用户没有口令，
// 走不了 /api/auth/device-token 那条账号口令路，改用 issue-local 拿当前本机会话换令牌
// （该端点仅在 local-mode 存在，团队服务器仍只有账号口令一条路）。

// 签发：{ code: 0, data: { tokenId, token, userId, username, displayName } }
// token 明文只在这一次返回，之后无从再取。
export function issueLocalDeviceToken(name) {
  return request({
    url: '/api/auth/device-token/issue-local',
    method: 'POST',
    data: { name: name || '' },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 列表：{ code: 0, data: { tokens: [{ id, name, createdAt, lastUsedAt }] } }
export function listDeviceTokens() {
  return request({
    url: '/api/auth/device-tokens',
    method: 'GET',
  });
}

// 撤销：撤销后持该令牌的客户端立即失去访问权
export function revokeDeviceToken(id) {
  return request({
    url: `/api/auth/device-token/${id}/revoke`,
    method: 'POST',
  });
}

// ===================== 本机工作区（免登身份）相关 API ==============}

//
// 单机免登下所有请求都解析为「本机用户」。老安装的库里往往不止一个账号
// （admin 是系统播的空壳，真实数据在用户自己注册的账号名下），后端不再靠猜，
// 多个账号都有数据时返回 needsSelection，由 launch 页分流到选择页。
// 与解锁门同批，返回裸 JSON。

// { localMode, needsSelection, userId, username, displayName }
export function getLocalIdentityStatus() {
  return request({
    url: '/api/local-identity/status',
    method: 'GET',
  });
}

// { localMode, needsSelection, currentUserId, candidates: [{ userId, username, displayName, projectCount, fileCount }] }
// 候选按数据量降序；待选定时 currentUserId 为 null（临时落点不算「已选中」）。
export function getLocalIdentityCandidates() {
  return request({
    url: '/api/local-identity/candidates',
    method: 'GET',
  });
}

// 选定本机工作区。成功 200 { userId }；非法 userId 走 400 { message }（request 层转 reject）
export function selectLocalIdentity(userId) {
  return request({
    url: '/api/local-identity/select',
    method: 'POST',
    data: { userId },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// ===================== 账户与用量（商业化 PR-B）相关 API ==============}

//
// 桌面后端把官网账户接口收敛成本机端点，前端一律只跟本机后端说话
// （awdk_ Key 与 Bearer 鉴权都留在后端，不进渲染进程）。
//
// 信封说明：这批端点与解锁门同批，按 LicenseController 惯例返回裸 JSON；
// 但本仓另有 { code, data } 信封惯例，这里统一剥一层，两种形状都能用。
function unwrapEnvelope(res) {
  if (res && typeof res === 'object' && 'code' in res && 'data' in res) return res.data;
  return res;
}

// 账户连接状态：{ connected, username, displayName, connectedAt, lastSyncAt, keyMasked, platformAiAvailable }
// 未连接时只有 { connected: false, platformAiAvailable: false }。
// 档案刷新会复核官网凭据（服务端缓存60秒）；已明确失效时回 authExpired:true。
// 不含余额与套餐，余额在 getAccountUsage() 的 platform 段。
export function getAccountStatus({ accountPrompt = true } = {}) {
  return request({
    url: '/api/account/status',
    method: 'GET',
    accountPrompt,
  }).then(unwrapEnvelope);
}

// 连接账户：粘贴官网账户页生成的 awdk_ Key
export function connectAccount(key) {
  return request({
    url: '/api/account/connect',
    accountPrompt: false, // Authentication failures belong in this form, not another login dialog.
    accountAuthAttempt: true,
    method: 'POST',
    data: { key },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope).then(cloudAccountChanged);
}

// 账户登录：给手机号发验证码（本机后端转发官网）。
// 与 connectAccount 的关系：两条路殊途同归，都是让本机持有一枚 awdk_ Key。
// connectAccount 收用户手工粘贴的 Key（团队服务器与私有部署仍要用），
// 这条与 loginAccount 让用户直接用手机号登录，Key 由官网签发、本机保存，用户看不到它。
export function sendAccountLoginCode(identifier, captchaToken, isPhone = true) {
  return request({
    url: '/api/account/login/send-code',
    accountPrompt: false, // Authentication failures belong in this form, not another login dialog.
    accountAuthAttempt: true,
    method: 'POST',
    // captchaToken 必须一路传到官网：官网启用人机验证后不带就是 403，
    // 而它无法区分「桌面端转发」与「攻击者直接 POST」，所以不存在「桌面端豁免」这条路。
    // 字段名按站点分：cn 是 phone，intl 是 email，本机后端据此选转发目标。
    data: isPhone
      ? { phone: identifier, captchaToken: captchaToken || '' }
      : { email: identifier, captchaToken: captchaToken || '' },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// 官网人机验证的公开配置（只有公开参数，没有密钥）。未启用时 provider 为空，
// 调用方据此跳过控件直接发码——与官网此刻确实不校验是同一个判断。
export function getAccountCaptchaChallenge(payload) {
  return request({ url: '/api/account/captcha-challenge', method: 'POST', accountPrompt: false, accountAuthAttempt: true, data: payload }).then(unwrapEnvelope);
}

export function getAccountCaptchaConfig() {
  return request({ url: '/api/account/captcha-config', method: 'GET' }).then(unwrapEnvelope);
}

// Daily sign-in: { account, password }. First-time { phone|email, code } returns only
// a passwordSetupRequired challenge. Only a completed password sign-in connects the account.
export function loginAccount(payload) {
  return request({
    url: '/api/account/login',
    accountPrompt: false, // Authentication failures belong in this form, not another login dialog.
    accountAuthAttempt: true,
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope).then(cloudAccountChanged);
}

// Password lifecycle calls never imply a connected account.
export function accountPasswordOperation(operation, payload) {
  if (!['setup', 'reset/send-code', 'reset'].includes(operation)) throw new Error('Unknown password operation')
  return request({ url: `/api/account/password/${operation}`, accountPrompt: false, accountAuthAttempt: true,
    method: 'POST', data: payload, header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope)
}

// 包晴天律师扫码登录：创建扫码会话 & 轮询扫码状态（dev-board#1665）
export function createBqtScanSession() {
  return request({
    url: '/api/account/bqt-scan/create',
    accountPrompt: false,
    accountAuthAttempt: true,
    method: 'POST',
    data: {},
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

export function pollBqtScanStatus(qrid, pollToken) {
  return request({
    url: `/api/account/bqt-scan/status?qrid=${encodeURIComponent(qrid || '')}`,
    header: { 'X-Bqt-Poll-Token': pollToken || '' },
    accountPrompt: false,
    accountAuthAttempt: true,
    method: 'GET',
  }).then(unwrapEnvelope).then(cloudAccountChanged);
}

// 兑换储值码或绑定 Circle 联盟所邀请码（dev-board#1665）
export function redeemAccountCode(code) {
  return request({
    url: '/api/account/redeem',
    method: 'POST',
    data: { code },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 断开账户连接：清除本机保存的账户 Key
export function disconnectAccount() {
  return request({
    url: '/api/account/disconnect',
    method: 'POST',
  }).then(unwrapEnvelope).then(cloudAccountChanged);
}

// ---------- 账户资料：展示名与头像（Spec §5，dev-board#564–#567） ----------
//
// 官网是展示名与头像的**唯一权威源**。本机后端把官网那三个写端点收敛成下面四个
// 本机端点（Key 与 Bearer 都留在后端），前端一律只跟本机后端说话。
// 只在 local-mode 且已连接账户时可用——两条判定见 utils/identityProfile.js
// 的 resolveProfileSource；自建服务器仍走 uploadAvatar() 那条本机上传。

// { accountId, displayName, avatarUrl|null, displayNameIsDefault }
// 刻意**不回 username**：用户名按 uid 处理，任何界面不再当名字显示。
// 未连接账户时后端回 code:1（request 层转 reject），调用方按「不可编辑」降级即可。
export function getAccountProfile() {
  return request({
    url: '/api/account/profile',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 改展示名 → 官网 PATCH /api/account/profile。
// 本机这一层用 PUT 而不是 PATCH：uni.request 没有 PATCH（团队接口先例）。
export function updateAccountProfile(displayName) {
  return request({
    url: '/api/account/profile',
    method: 'PUT',
    data: { displayName },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// 传头像 → 官网 POST /api/account/avatar。multipart 字段名 file，与 uploadAvatar() 同形。
export function uploadAccountAvatar(filePath) {
  const baseUrl = getApiBaseUrl()
  const url = `${baseUrl}/api/account/avatar`
  const sessionId = getSessionId()

  return new Promise((resolve, reject) => {
    uni.uploadFile({
      url: url,
      filePath: filePath,
      name: 'file',
      header: {
        'X-Session-Id': sessionId
      },
      success: (uploadFileRes) => {
        if (uploadFileRes.statusCode === 200) {
          try {
            const data = JSON.parse(uploadFileRes.data)
            if (data.code === 0) {
              resolve(unwrapEnvelope(data))
            } else {
              reject(new Error(data.message || t('common.uploadFailed')))
            }
          } catch (e) {
            reject(new Error(t('common.parseResponseFailed')))
          }
        } else {
          reject(noteAnswer(url, uploadFileRes.statusCode, uploadFileRes.data, undefined, 'POST') || new Error('HTTP Error ' + uploadFileRes.statusCode))
        }
      },
      fail: (err) => {
        reject(err)
      }
    })
  })
}

// 删头像 → 官网 DELETE /api/account/avatar
export function deleteAccountAvatar() {
  return request({
    url: '/api/account/avatar',
    method: 'DELETE',
  }).then(unwrapEnvelope);
}

// 用量：两套口径分开返回（Spec §3），前端不做合并。
// {
//   local:    { records, promptTokens, completionTokens, totalTokens,
//               platformTotals: [{ currency, chargedMicros, estimatedMicros }], platformWithoutAmount, chargesOnTheWay,
//               estimatedCostUsd,
//               recent: 一行一轮 [{ model, createdAt, totalTokens, costSource, cost（仅自带 Key）,
//                         state: charged|estimate|settling|unavailable, micros, nonWalletMicros, currency, paidBy, partial }] },
//   platform: { connected, available, message?,
//               balanceCents, plan, allocations: [...],
//               quotaAvailable, quotaMessage?, hasAiQuota, limitUsd, usageUsd, remainingUsd }
// }
// platform.available=false 表示官网不可达（本地统计仍然有效）；
// quotaAvailable=false 表示额度实时口径拿不到——此时不要把 0 当成真实剩余额度。
export function getAccountUsage() {
  return request({
    url: '/api/account/usage',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// ===================== 余额 / 会员 / 充值（dev-board#183/#184/#187）==============}


// 顶栏余额的轻端点（后端带 TTL 缓存，可随 onShow 高频调）：
// { connected, balanceCents, plan, membership: { level, key, nameZh, nameEn } | null }
// 未连接 { connected: false }；已连接但官网不可达 { connected: true, available: false }。
export function getAccountBalance(opts = {}) {
  return request({
    // fresh：跳过后端 60 秒缓存（AI 轮次刚扣过费、钱包刚打开）
    url: '/api/account/balance' + (opts && opts.fresh ? '?fresh=1' : ''),
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 会员等级/成长值全量（官网透传，不缓存）：
// { growthPoints, topupCents, spendCents,
//   tier: { key, level, nameZh, nameEn, bonusPermille },
//   nextTier: { ..., threshold, remainingPoints } | null,
//   tiers: [7 档全表，含 threshold/bonusPermille] }
export function getAccountMembership() {
  return request({
    url: '/api/account/membership',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 发起充值：amountCents 单位「分」。响应
// { success, present: 'qrcode' | 'redirect', outTradeNo, codeUrl?, qrCode?, redirectUrl?, amount }
// 微信站二维码 / Stripe 站跳转，两种形状由 RechargeDialog 分叉。
export function createAccountRecharge(amountCents) {
  return request({
    url: '/api/account/recharge',
    method: 'POST',
    data: { amountCents },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// 发起个人 Pro 订阅开通（仅国内站微信扫码；首次前 3 个月走体验价 pro_monthly_intro ¥9.90，
// 第 4 个周期起自动回落 ¥149.00，不自动扣款）。响应形状同 createAccountRecharge，
// 多出 skuId（pro_monthly_intro | pro_monthly）。
export function createAccountSubscriptionOrder() {
  return request({
    url: '/api/account/subscription/create',
    method: 'POST',
    data: {},
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// 查询充值订单状态（轮询用）。已支付形如 { success: true, order: { ..., status: 'paid' } }，
// 未付 order.status 为 pending 等，字段以官网为准。
export function getRechargeStatus(outTradeNo) {
  return request({
    url: '/api/account/recharge/status?outTradeNo=' + encodeURIComponent(outTradeNo || ''),
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 功能权益：{ features: [...已拥有...], catalog: [...目录全集含 enabled...],
//            accountConnected, syncedAt, stale }
// features 只含已拥有项——「出现在 features 里 = 已拥有」，catalog 才是带 enabled 的全集。
// 由 useEntitlement composable 统一消费，业务代码不要直接调这个。
// refresh=true 让后端先同步一次官网再出快照（连接账户后 / 官网购买后回来时用），
// 默认走后端本地缓存，避免每个页面打开都打一次官网。
export function getEntitlements(refresh = false) {
  return request({
    url: refresh ? '/api/entitlements?refresh=true' : '/api/entitlements',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// ===================== 平台服务（外部服务的档位）==============}


// 八项外部服务各自走哪一档：
// { services: [{ service, provider, hasLocal, hasByokCredentials }],
//   platformAvailable, accountConnected, budget }
//
// provider ∈ platform | byok | local，是**后端解析后的生效值**，不是设置里存的原始值
// （非 local-mode 下即使库里写着 platform 也回 byok，闸在 ExternalProviderResolver 一处）。
// 界面展示当前档位一律读它，不要自己按凭证是否为空去猜。
//
// platformAvailable=false 表示这台机器不是个人桌面版（团队服务器 / 云端实例），
// 平台档在界面上必须不可选并给出说明（设计决策 D5）。
//
// **这条不发任何出站请求**，所以官网挂着的时候它照样秒回——而那正是用户最需要进这一页
// 把档位切成自备 Key 的时候。开放状态/余额/用量在 getPlatformServiceRemote()，单独取。
export function getPlatformServices() {
  return request({
    url: '/api/platform-services',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 面板的远端那一半：{ pricingAvailable, enabled: {service: bool}, balanceCents,
// pendingHoldCents, usage }。慢、可能取不到，所以**页面渲染完之后再取**，
// 到了才填、没到就是「—」。失败时后端也回 code=0 + 一个「什么都不知道」的载荷。
export function getPlatformServiceRemote() {
  return request({
    url: '/api/platform-services/remote',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 官网现在的价格：{ services: [{ service, op, unit, cents }], offers: { contractReviewCents, ... } }。
// 取不到时两项都是空的，界面就不显示价格（算法见 utils/prices.js）。
export function getPlatformPrices() {
  return request({
    url: '/api/platform-services/prices',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 首次花余额之前要不要先说价：{ site, payer, ask: [服务], services: [{ service, op, unit, cents }] }。
// ask 空 = 直接用；在 ask 里却没有价格 = 查不到，不许调用。always = 点过「继续」的也给价格。
export function getPriceNotice(services, always = false) {
  return request({
    url: `/api/platform-services/price-notice?services=${services.map(encodeURIComponent).join(',')}&always=${always}`,
    method: 'GET',
  }).then(unwrapEnvelope);
}

// payer 的用户看过价格点了「继续」。{ agreed: false } = 已经换了账户或网站，要再问一次。
export function agreeToPrices(payer, services) {
  return request({
    url: '/api/platform-services/price-notice',
    method: 'POST',
    data: { payer, services },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// 切档。provider ∈ platform | byok | local；取值非法或该形态不允许时后端回 code=1 +
// 可读 message（**不会**回 4010，那会被判成掉线并清会话）。
export function setPlatformServiceProvider(service, provider) {
  return request({
    url: `/api/platform-services/${encodeURIComponent(service)}/provider`,
    method: 'POST',
    data: { provider },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// 花费闸门的两个阈值（分）：单次任务上限、余额低于多少时提醒。0 = 不启用。
// 与档位同属机器级设置，同一道 MachineAccountGuard 把关，所以走同一个控制器——
// 放进 AdminConfigController 会撞上它有意跳过 null 字段的行为，而「0 = 关闭」
// 正是最容易被那条规则吃掉的形状。
export function savePlatformBudget(taskLimitCents, lowBalanceCents) {
  return request({
    url: '/api/platform-services/budget',
    method: 'POST',
    data: { taskLimitCents, lowBalanceCents },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// 平台档会议转写的单独告知：{ version, body, acknowledged, acknowledgedAt }。
// 正文由服务端给，**不在前端硬编码**——文本与版本号分开放必然出现「改了文案忘了推版本」，
// 那时全体用户的旧确认会覆盖到他们从没看过的新处理方式。
export function getMeetingAsrNotice() {
  return request({
    url: '/api/platform-services/asr-notice',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// 确认（或撤回）告知。每台机器一次，绝不预勾选——预先勾选的同意在个保法下无效。
export function acknowledgeMeetingAsrNotice(acknowledged) {
  return request({
    url: '/api/platform-services/asr-notice',
    method: 'POST',
    data: { acknowledged: !!acknowledged },
    header: {
      'Content-Type': 'application/json',
    },
  }).then(unwrapEnvelope);
}

// ===================== 用户认证相关 API ==============}


// 用户注册
export function register(username, password, displayName) {
  return request({
    url: '/api/auth/register',
    method: 'POST',
    data: {
      username,
      password,
      displayName,
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 用户登录
export function login(username, password, smsCode) {
  return request({
    url: '/api/auth/login',
    method: 'POST',
    data: {
      username,
      password,
      ...(smsCode ? { smsCode } : {}),
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 发送短信验证码。scene='login' 需带 username/password（发往已绑定手机号）；
// scene='bind' 需已登录，带 phone（发往待绑定的新手机号）。
export function sendSmsCode(payload) {
  return request({
    url: '/api/auth/sms/send-code',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 绑定/更换手机号（验证码走 sendSmsCode 的 bind 场景）
export function bindPhone(phone, code) {
  return request({
    url: '/api/auth/sms/bind',
    method: 'POST',
    data: { phone, code },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 发送邮箱验证码。与 sendSmsCode 逐一对称：scene='login' 需带 username/password
// （发往已绑定邮箱）；scene='bind' 需已登录，带 email（发往待绑定的新邮箱）。
export function sendMailCode(payload) {
  return request({
    url: '/api/auth/mail/send-code',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 绑定/更换邮箱（验证码走 sendMailCode 的 bind 场景）
export function bindEmail(email, code) {
  return request({
    url: '/api/auth/mail/bind',
    method: 'POST',
    data: { email, code },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 邮箱免密登录第一步：发码。后端对「已注册」和「未注册」回同一个结果
// （防账号枚举），所以这里成功也不代表该邮箱有账号。
export function mailLoginSendCode(email) {
  return request({
    url: '/api/auth/mail-login/send-code',
    method: 'POST',
    data: { email },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 邮箱免密登录第二步：验码换会话，回包结构与密码登录一致
export function mailLoginVerify(email, code) {
  return request({
    url: '/api/auth/mail-login/verify',
    method: 'POST',
    data: { email, code },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 认证器（TOTP）：开始绑定，返回 { secret, provisioningUri }。此时尚未生效
export function totpSetup() {
  return request({ url: '/api/auth/totp/setup', method: 'POST' });
}

// 认证器：验一次码完成绑定
export function totpActivate(code) {
  return request({
    url: '/api/auth/totp/activate',
    method: 'POST',
    data: { code },
    header: { 'Content-Type': 'application/json' },
  });
}

// 认证器：解绑（必须带当前码）
export function totpDisable(code) {
  return request({
    url: '/api/auth/totp/disable',
    method: 'POST',
    data: { code },
    header: { 'Content-Type': 'application/json' },
  });
}

export function clientLogin(accessCode, displayName) {
  return request({
    url: '/api/auth/client-login',
    method: 'POST',
    data: { accessCode, displayName },
    header: { 'Content-Type': 'application/json' }
  })
}

export function inviteClient(projectId, clientName, shareHistory = false) {
  return request({
    url: `/api/projects/${projectId}/invite/client`,
    method: 'POST',
    data: { clientName, shareHistory: shareHistory === true },
    header: { 'Content-Type': 'application/json' }
  })
}

// 获取当前登录用户信息
export function getCurrentUser() {
  return request({
    url: '/api/auth/me',
    method: 'GET',
  });
}

// 上传用户头像
export function uploadAvatar(filePath) {
  const baseUrl = getApiBaseUrl()
  const url = `${baseUrl}/api/users/avatar`
  const sessionId = getSessionId()

  return new Promise((resolve, reject) => {
    uni.uploadFile({
      url: url,
      filePath: filePath,
      name: 'file',
      header: {
        'X-Session-Id': sessionId
      },
      success: (uploadFileRes) => {
        if (uploadFileRes.statusCode === 200) {
          try {
            const data = JSON.parse(uploadFileRes.data)
            if (data.code === 0) {
              resolve(data)
            } else {
              reject(new Error(data.message || t('common.uploadFailed')))
            }
          } catch (e) {
            reject(new Error(t('common.parseResponseFailed')))
          }
        } else {
          reject(noteAnswer(url, uploadFileRes.statusCode, uploadFileRes.data, undefined, 'POST') || new Error('HTTP Error ' + uploadFileRes.statusCode))
        }
      },
      fail: (err) => {
        reject(err)
      }
    })
  })
}

// 用户登出
export function logout() {
  return request({
    url: '/api/auth/logout',
    method: 'POST',
  });
}

export const ensureScratchProject = () => {
  return request({
    url: '/api/projects/scratch',
    method: 'POST'
  })
}

export const copyScratchToProject = (data) => request({ url: '/api/projects/scratch/copy-to-project', method: 'POST', data })

export const promoteScratchProject = (projectId, data = {}) => {
  return request({
    url: `/api/projects/${projectId}/promote`,
    method: 'POST',
    data
  })
}

// 获取当前用户的项目列表
export function getMyProjects() {
  return request({
    url: '/api/projects/my',
    method: 'GET',
  });
}

// 新建任务时的项目下拉选项（设置页「我的待办」，dev-board#872）：只要 id/name。
// 单独一个封装是刻意的——scripts/check-navigation-contract.mjs 禁止个人组栏目
// 再引用 getMyProjects（防止把整摊项目列表页拖回设置页），这里只取选项、不渲染项目。
export async function getTaskProjectOptions() {
  const list = await request({ url: '/api/projects/my', method: 'GET' });
  // myRole 要带上：弹窗按 writableProjects 过滤可写项目，缺了它清单会被滤成空
  return (Array.isArray(list) ? list : []).map((p) => ({ id: p.id, name: p.name, myRole: p.myRole }));
}

// 删除项目
// data.pluginFilesLater 为真：案卷已删，插件为它存的文件还没清掉，后端稍后再清。界面一律走 deleteProjectAndTell
export function deleteProject(projectId) {
  return request({
    url: `/api/projects/${projectId}`,
    method: 'DELETE',
  });
}

// 获取项目详情
export function getProject(projectId) {
  return request({
    url: `/api/projects/${projectId}`,
    method: 'GET',
  });
}

// 删这个案卷时还会一起删的、别处问不到的内容；回 { data: { assessments, transcripts } }（评估材料、腾讯会议逐字稿；只有负责人能问，dev-board#3020、#3032）
export function getProjectAlsoDeleted(projectId) {
  return request({
    url: `/api/projects/${projectId}/also-deleted`,
    method: 'GET',
  });
}

// 重命名项目
export function renameProject(projectId, name) {
  return request({
    url: `/api/projects/${projectId}`,
    method: 'PUT',
    data: { name },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// ===================== 项目文件管理相关 API ==============}


/**
 * 按项目内相对路径反查文件（计划审阅 dev-board#1022）：路径取自对话里「已保存到项目文件」那行。
 * 返回 { fileId, name, parentId }；没有这份文件（HTTP 404）返回 null。
 */
export async function resolveProjectFileByPath(projectId, path) {
  try {
    return await request({
      url: `/api/projects/${projectId}/files/resolve?path=${encodeURIComponent(path)}`,
      method: 'GET',
    });
  } catch (e) {
    if (e && e.status === 404) return null;
    throw e;
  }
}

// 本机磁盘对账完成通知，建立连接时也补读一次。
export function subscribeLocalProjectFileChanges(projectId, onChange) {
  return subscribeProjectFileChanges(projectId, {
    url: `${getApiBaseUrl()}/api/projects/${encodeURIComponent(projectId)}/files/changes`,
    getHeaders: getAuthHeaders,
    onChange,
  });
}

// 获取项目文件列表
export function getProjectFiles(projectId, parentId = null, tree = false) {
  const params = []
  if (parentId !== null) {
    params.push(`parentId=${parentId}`)
  }
  if (tree) {
    params.push('tree=true')
  }
  const queryString = params.length > 0 ? `?${params.join('&')}` : ''
  return request({
    url: `/api/projects/${projectId}/files${queryString}`,
    method: 'GET',
  });
}

// 标签恢复只需要少量文件元数据，不加载整棵文件树与标签关联。
export async function getProjectFilesByIds(projectId, ids) {
  const files = []
  for (let start = 0; start < ids.length; start += 200) {
    const batch = ids.slice(start, start + 200).map(encodeURIComponent).join(',')
    const result = await request({
      // 旧后端忽略 ids 时仍返回完整树，避免把子目录文件误判为已删除。
      url: `/api/projects/${projectId}/files?tree=true&ids=${batch}`,
      method: 'GET',
    })
    files.push(...result)
  }
  return files
}

// 创建文件夹
export function createFolder(projectId, parentId, name) {
  return request({
    url: `/api/projects/${projectId}/files/folder`,
    method: 'POST',
    data: {
      parentId,
      name,
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 压缩包（zip/7z/rar）条目列表（预览）
export function getArchiveEntries(projectId, fileId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/archive/entries`,
    method: 'GET',
  });
}

export function getArchiveEntryUrl(projectId, fileId, path) {
  return `${getApiBaseUrl()}/api/projects/${encodeURIComponent(projectId)}/files/${encodeURIComponent(fileId)}/archive/entry?path=${encodeURIComponent(path)}`;
}

export function importArchiveEntry(projectId, fileId, path, parentId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/archive/import-entry`,
    method: 'POST',
    data: { path, parentId },
    header: { 'Content-Type': 'application/json' },
  });
}

// 解压压缩包到其所在目录下的新文件夹，返回新建的根文件夹记录
export function extractArchive(projectId, fileId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/archive/extract`,
    method: 'POST',
    header: {
      'Content-Type': 'application/json',
    },
  });
}

/** {running}: whether the local backend is still writing or registering files in bulk, in any project. */
export function getFileWork() {
  return request({ url: '/api/desktop/file-work', method: 'GET', timeout: 5000, logBody: false, accountPrompt: false });
}

// 创建文件
// wpsFileId 由服务端生成（dev-board#1035），这里不再传
export function createFile(projectId, parentId, name, fileType, fileSize, filePath) {
  return request({
    url: `/api/projects/${projectId}/files/file`,
    method: 'POST',
    data: {
      parentId,
      name,
      fileType,
      fileSize,
      filePath,
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 从本机绝对路径复制一个文件进项目目录（桌面端拖入资源管理器，dev-board#409）。
// 只有单机模式的后端接受它；浏览器端拿不到路径，走 createFile + /upload 那条老路。
export function importLocalFile(projectId, sourcePath, parentId) {
  return request({
    url: `/api/projects/${projectId}/files/import-local`,
    method: 'POST',
    data: {
      sourcePath,
      parentId,
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 重命名文件或文件夹
export function renameFile(projectId, fileId, name) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/rename`,
    method: 'PUT',
    data: {
      name,
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 删除文件或文件夹
export function deleteFile(projectId, fileId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}`,
    method: 'DELETE',
  });
}



// 永久删除文件。diskHandled：桌面壳已把磁盘上的文件送进系统废纸篓，后端只清行
// （dev-board#1051，只在 local-mode 生效）。
export function deleteFilePerm(projectId, fileId, { diskHandled = false } = {}) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/permanent${diskHandled ? '?diskHandled=true' : ''}`,
    method: 'DELETE',
  });
}

// 彻底删除这一项（含子孙）会从磁盘移走的物理绝对路径 → { data: { paths: [...] } }
// （dev-board#1051，仅 local-mode）。
export function getFilePermDiskPaths(projectId, fileId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/permanent/disk-paths`,
    method: 'GET',
  });
}

// 还原文件
export function restoreFile(projectId, fileId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/restore`,
    method: 'POST',
  });
}

// 获取回收站文件
export function getRecycleBinFiles(projectId) {
  return request({
    url: `/api/projects/${projectId}/files/recycle-bin`,
    method: 'GET',
  });
}

// 移动文件或文件夹（拖拽排序）
export function moveFile(projectId, fileId, parentId, sortOrder) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/move`,
    method: 'PUT',
    data: {
      parentId,
      sortOrder,
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 批量删除文件/文件夹
export function batchDeleteFiles(projectId, fileIds) {
  return request({
    url: `/api/projects/${projectId}/files/batch/delete`,
    method: 'POST',
    data: {
      fileIds
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 批量移动文件/文件夹
export function batchMoveFiles(projectId, fileIds, targetParentId) {
  return request({
    url: `/api/projects/${projectId}/files/batch/move`,
    method: 'POST',
    data: {
      fileIds,
      targetParentId
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 批量复制文件/文件夹
// 「导出对外稿 → 清洁稿」（dev-board#2460）：接受全部修订、去掉批注，另存进 parentId 文件夹
export function cleanCopyFile(projectId, fileId, parentId, name) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/clean-copy`,
    method: 'POST',
    data: { parentId, name },
    header: { 'Content-Type': 'application/json' },
  });
}

export function batchCopyFiles(projectId, fileIds, targetParentId) {
  return request({
    url: `/api/projects/${projectId}/files/batch/copy`,
    method: 'POST',
    data: {
      fileIds,
      targetParentId
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 右键「打印」：取可打印的 PDF 字节（Office/图片后端现转，不落新文件），返回 Blob
export async function fetchPrintablePdf(projectId, fileId) {
  const res = await fetch(`${getApiBaseUrl()}/api/projects/${projectId}/files/${fileId}/print-pdf`, {
    headers: getAuthHeaders() || {},
  })
  if (!res.ok) {
    const down = await noteResponse(res.url, res)
    if (down) throw down
    let message = ''
    try { message = (await res.json()).message || '' } catch (e) { /* 非 JSON 报错体 */ }
    throw new Error(message || `HTTP ${res.status}`)
  }
  return res.blob()
}

// 编辑器导出的 PDF 补上源文件的 AIGC 标识（dev-board#3049）。不用补或没补成都返回原字节，不耽误导出
export async function labelExportedPdf(projectId, fileId, bytes) {
  try {
    const res = await fetch(`${getApiBaseUrl()}/api/projects/${projectId}/files/${fileId}/pdf-label`, {
      method: 'POST',
      headers: { ...(getAuthHeaders() || {}), 'Content-Type': 'application/octet-stream' },
      body: bytes,
      signal: AbortSignal.timeout(20000),
    })
    return res.status === 200 ? new Uint8Array(await res.arrayBuffer()) : bytes
  } catch (e) {
    return bytes
  }
}

// 右键「压缩为 ZIP」：选中的文件/文件夹打成一个 zip，存在首项所在目录
export function compressFilesToZip(projectId, fileIds) {
  return request({
    url: `/api/projects/${projectId}/files/batch/zip`,
    method: 'POST',
    timeout: 300000,
    data: {
      fileIds,
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 单个文件（Word/PPT/Excel/图片）转为 PDF（dev-board#1291）
export function convertFileToPdf(projectId, fileId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/convert-pdf`,
    method: 'POST',
    timeout: 120000,
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 多个文件分别转 PDF 后合并为一个 PDF（dev-board#1291）
// progressId：合并期间凭它用 getMergePdfProgress 读正在处理第几份（dev-board#2485）
export function mergeFilesToPdf(projectId, fileIds, progressId) {
  return request({
    url: `/api/projects/${projectId}/files/batch/merge-pdf`,
    method: 'POST',
    timeout: 180000,
    data: {
      fileIds,
      progressId,
    },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

export function getMergePdfProgress(projectId, progressId) {
  return request({
    url: `/api/projects/${projectId}/files/batch/merge-pdf/progress?progressId=${encodeURIComponent(progressId)}`,
    method: 'GET',
  });
}


// ===================== 脱敏处理 API ==============}

// ===================== 脱敏处理 API ==============}

export function getSensitiveOptions(opts = {}) {
  return request({ signal: opts.signal, logBody: false,
    url: '/api/sensitive/options',
    method: 'GET',
  });
}

export function desensitizeFile(payload, opts = {}) {
  return request({ signal: opts.signal, logBody: false,
    url: '/api/sensitive/desensitize',
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
    timeout: 300000, // 5 minutes timeout for large files
  });
}

export function previewSensitiveFile(payload, opts = {}) {
  return request({ signal: opts.signal, logBody: false, url: '/api/sensitive/preview', method: 'POST', data: payload, timeout: 300000 });
}

export function getSensitiveRecovery(payload, opts = {}) {
  return request({ signal: opts.signal, logBody: false, url: '/api/sensitive/recovery', method: 'POST', data: payload });
}

export function restoreSensitiveFile(payload, opts = {}) {
  return request({ signal: opts.signal, logBody: false, url: '/api/sensitive/restore', method: 'POST', data: payload, timeout: 300000 });
}

// 项目脱敏映射表（dev-board#1897）：无密码时只回是否存在；带密码回原文词条，只给本机面板，不进 AI。
export function getSensitiveMapping(payload, opts = {}) {
  return request({ signal: opts.signal, logBody: false, url: '/api/sensitive/mapping', method: 'POST', data: payload, timeout: 120000 });
}

export function saveSensitiveMapping(payload, opts = {}) {
  return request({ signal: opts.signal, logBody: false, url: '/api/sensitive/mapping/save', method: 'POST', data: payload, timeout: 120000 });
}

export function getRetainedOfficeOriginal(projectId, fileId) {
  return request({ url: `/api/files/${fileId}/original?projectId=${encodeURIComponent(projectId)}`, method: 'GET' })
}

export function restoreRetainedOfficeOriginal(projectId, fileId, expectedSha256, fileUid, consent = []) {
  return request({ url: `/api/files/${fileId}/original/restore?projectId=${encodeURIComponent(projectId)}`,
    method: 'POST', data: { expectedSha256, fileUid, consent: consent.join(',') }, logBody: false })
}

export function listKeptOfficeFiles(projectId) {
  return request({ url: `/api/files/kept-office-files?projectId=${encodeURIComponent(projectId)}`, method: 'GET', logBody: false })
}
export function deleteKeptOfficeFile(projectId, entry) {
  return request({ url: `/api/files/kept-office-files/delete?projectId=${encodeURIComponent(projectId)}`, method: 'POST', data: entry, logBody: false })
}

export function listOfficeRecoveryDrafts(projectId, fileId) {
  return request({ url: `/api/files/${fileId}/office-drafts?projectId=${encodeURIComponent(projectId)}`, method: 'GET', logBody: false })
}

export async function readOfficeRecoveryDraft(projectId, fileId, draft) {
  const url = `${getApiBaseUrl().replace(/\/$/, '')}/api/files/${fileId}/office-drafts/${encodeURIComponent(draft.id)}?projectId=${encodeURIComponent(projectId)}&documentSession=${encodeURIComponent(draft.context.documentSession)}&sha256=${encodeURIComponent(draft.sha256)}`
  const response = await fetch(url, { headers: getAuthHeaders(), cache: 'no-store' })
  if (!response.ok) throw (await noteResponse(url, response)) || new Error('OFFICE_DRAFT_UNAVAILABLE')
  const bytes = new Uint8Array(await response.arrayBuffer())
  const hash = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)), b => b.toString(16).padStart(2, '0')).join('')
  if (bytes.length !== draft.size || hash !== draft.sha256) throw new Error('OFFICE_DRAFT_DAMAGED')
  return bytes
}

// 获取文件详情
export function getFileDetail(projectId, fileId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}`,
    method: 'GET',
  });
}

// 读一份项目文件原始字节的 URL（GET /api/files/{id}/download，带认证头 fetch/XHR）。
// fileId 一律传数字主键（dev-board#1035）；名字按「读字节」取，不是「下载到本地」（dev-board#1036）。
export function getFileBytesUrl(fileId) {
  const baseUrl = getApiBaseUrl()
  return `${baseUrl}/api/files/${fileId}/download`
}

// QTA 的本机兼容音频副本；不替代下载原件的 URL。
export function getFileAudioPreviewUrl(fileId) {
  return `${getApiBaseUrl()}/api/files/${fileId}/audio-preview`
}

// 覆盖写一份项目文件字节的 URL（POST /api/files/{id}/upload，multipart "file" 或
// octet-stream），与 getFileBytesUrl 同一数字主键契约。
export function getFileWriteUrl(fileId) {
  const baseUrl = getApiBaseUrl()
  return `${baseUrl}/api/files/${fileId}/upload`
}

// 拉一份项目文件的原始字节（比对稿要拿磁盘上的最新版本做基线，dev-board#1120）。
// 裸 XHR + getAuthHeaders：request() 那层没有 arraybuffer 通道（LibreOfficeEditor 的
// fetchArrayBuffer 同款写法）；60s 上限、空字节由调用方语义拒绝。
export function fetchProjectFileBytes(fileId, timeoutMs = 60000) {
  const baseUrl = getApiBaseUrl()
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('GET', `${baseUrl.replace(/\/$/, '')}/api/files/${fileId}/download`)
    xhr.responseType = 'arraybuffer'
    xhr.timeout = timeoutMs
    const authHeaders = getAuthHeaders()
    Object.keys(authHeaders).forEach((key) => xhr.setRequestHeader(key, authHeaders[key]))
    xhr.onload = () => {
      if (xhr.status !== 200) {
        reject(new Error(`HTTP ${xhr.status}`))
        return
      }
      const body = xhr.response ? new Uint8Array(xhr.response) : new Uint8Array(0)
      if (!body.byteLength) {
        reject(new Error(t('common.networkError')))
        return
      }
      resolve(body)
    }
    xhr.onerror = () => reject(new Error(t('common.networkError')))
    xhr.ontimeout = () => reject(new Error(t('common.networkError')))
    xhr.send(null)
  })
}

// Web 插件面板入口 URL（插件规范 v2.3）。
// - 绝对 http(s) URL：旧形态，原样返回，宿主 iframe 直接打开外部页面（行为不变）
// - web/ 之下的相对路径：映射到后端静态服务 <apiBase>/api/plugin-web/<id>/<entry>
// apiBase 走 getApiBaseUrl()（桌面壳注入优先），生产同源时它是空串，返回相对路径同样可用。
export function resolvePluginEntryUrl(pluginId, entry) {
  if (!entry) return ''
  const raw = String(entry)
  if (/^https?:\/\//i.test(raw)) return raw
  const baseUrl = getApiBaseUrl() || ''
  // /api/plugin-web/<id>/ 的 URL 空间直接映射 plugins/<id>/web/ 的内容
  // （PluginWebController 的 subPath 是相对 web/ 的），而 manifest.frontendEntry
  // 带着 web/ 前缀——不剥掉会拼出 web/web/ 双前缀，服务端 404
  const rel = raw.replace(/^\/+/, '').replace(/^web\//, '')
    .split('/').filter(Boolean).map(encodeURIComponent).join('/')
  if (!rel) return ''
  return `${baseUrl.replace(/\/$/, '')}/api/plugin-web/${encodeURIComponent(pluginId)}/${rel}`
}

// dev-board#2134: the plugin's own manifest icon (relative image path inside its package), or null.
export function resolvePluginIconUrl(pluginId, icon) {
  if (!pluginId || !isPackageIconPath(icon)) return null
  const baseUrl = getApiBaseUrl() || ''
  return `${baseUrl.replace(/\/$/, '')}/api/plugin-web/${encodeURIComponent(pluginId)}/__icon`
}

// 获取文件文本内容。purpose 'read' = 朗读口径：接受修订、无 ⟦⟧ 标记、无批注（文本转语音导入）
export function getFileText(fileId, purpose) {
  return request({
    url: `/api/files/${fileId}/text${purpose === 'read' ? '?purpose=read' : ''}`,
    method: 'GET',
  });
}

// OCR：截图识别（后端调用阿里云）
export function ocrRecognize(imageBase64, payer) {
  return request({
    url: '/api/ocr/recognize',
    method: 'POST',
    data: { imageBase64, payer },
    header: {
      'Content-Type': 'application/json',
    },
  });
}

// 资源管理器右键「识别文字」：单个 PDF/图片识别（output: text|txt|docx），批量由前端逐个调用（tutorial-series#155）
export function recognizeProjectFileText(projectId, fileId, data) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/ocr`,
    method: 'POST',
    // 扫描件逐页识别，几十页要几分钟
    timeout: 1800000,
    data,
    header: { 'Content-Type': 'application/json' },
  })
}

// 欢迎页「先试一件事」的示例文件（kind: contract | scan），内容全部虚构。reuse：上次建的那份 { id, name }，服务端核对没改名、没动过才给回来
export function createSampleFile(projectId, kind, reuse) {
  return request({ url: `/api/projects/${projectId}/files/sample`, method: 'POST', data: { kind, ...(reuse ? { reuse: reuse.id, reuseName: reuse.name } : {}) } })
}

// 取消本批识别：服务端在下一页上传前停下，取消后不再落盘
export function cancelProjectFileOcr(projectId, jobId) {
  return request({
    url: `/api/projects/${projectId}/files/ocr/cancel`,
    method: 'POST',
    data: { jobId },
    header: { 'Content-Type': 'application/json' },
  })
}

// 收藏：我的收藏
export function getMyFavorites() {
  return request({
    url: '/api/favorites/my',
    method: 'GET',
  })
}

// 收藏：项目内收藏（支持搜索/限量，避免返回超大 meta/html 导致卡顿）
export function getProjectFavorites(projectId, q = '', limit = 80) {
  const qs = []
  if (q) qs.push(`q=${encodeURIComponent(q)}`)
  if (limit != null) qs.push(`limit=${encodeURIComponent(String(limit))}`)
  const queryString = qs.length ? `?${qs.join('&')}` : ''
  return request({
    url: `/api/projects/${projectId}/favorites${queryString}`,
    method: 'GET',
  })
}

// ===================== EasyVoice (TTS) ==============}


// The local speech service starts on first use (dev-board#2226); uni.request's 60 s default can end
// before a slow PC has finished starting it.
const TTS_TIMEOUT = 600000

export function getTtsVoices() {
  return request({
    url: '/api/tts/voices',
    method: 'GET',
    timeout: TTS_TIMEOUT
  });
}

export function generateTtsAudio(payload, options = {}) {
  return request({
    url: '/api/tts/generate',
    method: 'POST',
    data: payload,
    timeout: TTS_TIMEOUT,
    signal: options.signal,
    logBody: false,
    responseType: 'arraybuffer'
  });
}

// 浏览器面板（Web/H5 iframe 链路）的代理票据：iframe 发不了 X-Session-Id 头、会话 id 又不能进 URL，
// 由这次已登录请求换一张绑定用户、几分钟有效的签名票据，随 /api/browser/proxy 链接走
export function createBrowserProxyTicket() {
  return request({ url: '/api/browser/ticket', method: 'POST', accountPrompt: false })
}

export function createProjectFavorite(projectId, payload) {
  return request({
    url: `/api/projects/${projectId}/favorites`,
    method: 'POST',
    data: payload,
    header: {
      'Content-Type': 'application/json',
    },
  })
}

// 证据链接 EvidenceLink（报告文字 <-> 底稿文件关联事实表，spec §2.2）。
// 旧 /doc-links POST 已 410，一律走这组。linkKey 只含 [A-Za-z0-9_]。
export function createEvidenceLink(projectId, body) {
  return request({ url: `/api/projects/${projectId}/evidence-links`, method: 'POST', data: body })
}
export function getEvidenceLink(projectId, linkKey) {
  return request({ url: `/api/projects/${projectId}/evidence-links/${encodeURIComponent(linkKey)}`, method: 'GET' })
}
// query 里 null/undefined 的键剔掉（PluginPane 会传 {status: undefined}），免得序列化成 "undefined"
export function listEvidenceLinks(projectId, query = {}) {
  const data = {}
  for (const k of Object.keys(query || {})) if (query[k] != null && query[k] !== '') data[k] = query[k]
  return request({ url: `/api/projects/${projectId}/evidence-links`, method: 'GET', data })
}
export function addEvidenceTargets(projectId, linkKey, targets) {
  return request({ url: `/api/projects/${projectId}/evidence-links/${encodeURIComponent(linkKey)}/targets`, method: 'POST', data: targets })
}
export function updateEvidenceTarget(projectId, targetId, patch) {
  return request({ url: `/api/projects/${projectId}/evidence-links/targets/${targetId}`, method: 'PATCH', data: patch })
}
export function removeEvidenceTarget(projectId, targetId) {
  return request({ url: `/api/projects/${projectId}/evidence-links/targets/${targetId}`, method: 'DELETE' })
}
export function deleteEvidenceLink(projectId, linkKey) {
  return request({ url: `/api/projects/${projectId}/evidence-links/${encodeURIComponent(linkKey)}`, method: 'DELETE' })
}
export function reportEvidenceAnchors(projectId, docFileId, reports) {
  return request({ url: `/api/projects/${projectId}/evidence-links/anchors/report`, method: 'POST', data: { docFileId, reports } })
}
export function keepEvidenceAnchor(projectId, linkKey, text) {
  return request({ url: `/api/projects/${projectId}/evidence-links/${encodeURIComponent(linkKey)}/keep`, method: 'POST', data: { text } })
}
export function rebindEvidenceLink(projectId, linkKey, body) {
  return request({ url: `/api/projects/${projectId}/evidence-links/${encodeURIComponent(linkKey)}/rebind`, method: 'POST', data: body })
}
export function evidenceRefCounts(projectId, fileIds) {
  return request({ url: `/api/projects/${projectId}/evidence-links/ref-counts`, method: 'GET', data: { fileIds: (fileIds || []).join(',') } })
}

// 文档解析 /「依据」窗格（dev-board#181/#182）。契约见 .claude/agents/doc-insight.md。
// 四个端点全在 /api/projects/{pid}/insight 之下；未登录一律 200 + {code:4010}，
// 由 request() 的统一信封处理（这里不另做分支）。
/** 发起解析（异步）。返回时 run 已落库为 RUNNING，调用方立刻可以轮询 getInsight。 */
export function reviewDocumentLayout(projectId, data) {
  return request({ url: `/api/projects/${projectId}/visual-review`, method: 'POST', data, logBody: false, timeout: 120000 })
}
// options.accountPrompt=false：编辑器停笔后自动排的 AI 审校，未登录时不弹登录层（D1）。
export function reviewDocInsight(projectId, data, options = {}) {
  return request({ url: `/api/projects/${projectId}/insight/review`, method: 'POST', data, logBody: false, timeout: data.deep ? 120000 : 30000, ...options })
}
export function parseDocInsight(projectId, docFileId, payer) {
  return request({ url: `/api/projects/${projectId}/insight/parse`, method: 'POST', data: { docFileId, payer } })
}
/** 最近一次解析结果：run + 实体（列表里不带检索详情）+ 全部发现（含 detail）。run=null = 没解析过。 */
export function getDocInsight(projectId, docFileId) {
  return request({ url: `/api/projects/${projectId}/insight`, method: 'GET', data: { docFileId } })
}
/** 单个实体的检索详情（列表刻意瘦身，展开时才拉）。 */
export function getDocInsightEntity(projectId, entityId) {
  return request({ url: `/api/projects/${projectId}/insight/entities/${entityId}`, method: 'GET' })
}
/** 重新检索一个实体（绕过 7 天缓存，花外部库额度，要写权限）。 */
export function refreshDocInsightEntity(projectId, entityId, payer) {
  return request({ url: `/api/projects/${projectId}/insight/entities/${entityId}/refresh${payer ? '?payer=' + encodeURIComponent(payer) : ''}`, method: 'POST' })
}

// Local writing vocabulary. Only lookupWritingSelection performs external retrieval.
// 打开文档时的后台读写（词表、设置、学习、自动补全）不弹账户/登录框：会话失效时静默失败，
// 由用户主动操作（改写、采用建议）时再提示（office-tier1 O8：无账户时打字途中冒出登录框）。
export function listWritingCompletions(projectId) {
  return request({ url: `/api/projects/${projectId}/completion`, method: 'GET', accountPrompt: false })
}

// Explicit semantic writing requests; merely opening a document never generates text.
export function getSemanticWritingSettings(projectId) {
  return request({ logBody: false, url: `/api/projects/${projectId}/writing/settings`, method: 'GET', accountPrompt: false })
}
export function saveSemanticWritingSettings(projectId, data) {
  return request({ logBody: false, url: `/api/projects/${projectId}/writing/settings`, method: 'PUT', data })
}
export function createSemanticWritingSuggestion(projectId, data) {
  return request({ logBody: false, url: `/api/projects/${projectId}/writing/suggestions`, method: 'POST', data, timeout: 120000,
    ...(data && data.mode === 'autocomplete' ? { accountPrompt: false } : {}) })
}
export function getSemanticWritingSuggestion(projectId, id) {
  return request({ logBody: false, url: `/api/projects/${projectId}/writing/suggestions/${encodeURIComponent(id)}`, method: 'GET' })
}
export function cancelSemanticWritingSuggestion(projectId, id) {
  return request({ logBody: false, url: `/api/projects/${projectId}/writing/suggestions/${encodeURIComponent(id)}`, method: 'DELETE' })
}
export function acceptSemanticWritingSuggestion(projectId, id, data) {
  return request({ logBody: false, url: `/api/projects/${projectId}/writing/suggestions/${encodeURIComponent(id)}/accept`, method: 'POST', data })
}
export function getWritingCompletionDetail(projectId, id) {
  return request({ url: `/api/projects/${projectId}/completion/entries/${encodeURIComponent(id)}`, method: 'GET' })
}
export function learnWritingCompletions(projectId, data) {
  return request({ url: `/api/projects/${projectId}/completion/learn`, method: 'POST', data, accountPrompt: false })
}
export function deleteWritingCompletion(projectId, id) {
  return request({ url: `/api/projects/${projectId}/completion/entries/${encodeURIComponent(id)}`, method: 'DELETE' })
}
export function clearWritingCompletions(projectId, scope) {
  return request({ url: `/api/projects/${projectId}/completion/learned?scope=${encodeURIComponent(scope)}`, method: 'DELETE' })
}
export function lookupWritingSelection(projectId, data) {
  return request({ url: `/api/projects/${projectId}/completion/lookup`, method: 'POST', data, timeout: 90000 })
}

export function deleteFavorite(favoriteId) {
  return request({
    url: `/api/favorites/${favoriteId}`,
    method: 'DELETE',
  })
}

export function getFavoriteImageUrl(favoriteId) {
  const baseUrl = getApiBaseUrl()
  const token = getSessionId()
  return `${baseUrl}/api/favorites/${favoriteId}/image?token=${token || ''}`
}

// 剪贴板（Paste-like）
export function listClipboard(q, limit = 50) {
  const queryString = q ? `?q=${encodeURIComponent(q)}&limit=${limit}` : `?limit=${limit}`
  return request({
    url: `/api/clipboard${queryString}`,
    method: 'GET',
  })
}

// 本机文件存储位置：{ path, defaultPath, custom, available, movedAt }
export function getStorageLocation() {
  return request({
    url: '/api/storage/location',
    method: 'GET',
  }).then(unwrapEnvelope)
}

// Disk space used by version history: { counting, counted, incomplete, totalBytes, upTo, projects }.
// Answers at once with the last result; refresh starts a new count in the background.
export function getVersionUsage(refresh) {
  return request({
    url: `/api/storage/version-usage?refresh=${refresh ? 'true' : 'false'}`,
    method: 'GET',
  }).then(unwrapEnvelope)
}

// "Free Up Space": { available, phase, stopping, position, total, bytes, projects, problems }.
// check, release and stop answer at once; the work runs in the background and is followed with getVersionSpace.
export function getVersionSpace() {
  return request({ url: '/api/storage/version-space', method: 'GET' }).then(unwrapEnvelope)
}

export function checkVersionSpace() {
  return request({ url: '/api/storage/version-space/check', method: 'POST' }).then(unwrapEnvelope)
}

export function releaseVersionSpace() {
  return request({ url: '/api/storage/version-space/release', method: 'POST' }).then(unwrapEnvelope)
}

export function stopVersionSpace() {
  return request({ url: '/api/storage/version-space/stop', method: 'POST' }).then(unwrapEnvelope)
}

// 迁移存储位置。后端先复制再校验再切指针，原目录保留为备份；失败会回滚且保持原位置。
// 返回整个响应体（含 message），调用方要区分 code=0 与失败文案。
export function moveStorageLocation(path) {
  return request({
    url: '/api/storage/location',
    method: 'POST',
    data: { path },
    header: { 'Content-Type': 'application/json' },
  })
}

// 恢复默认存储位置。只换指针，不搬也不删任何文件——自选目录里的数据原样留在原处。
// 不要求权益：权益失效 + 自选目录不可访问时，这是用户唯一的出口。
export function resetStorageLocation() {
  return request({
    url: '/api/storage/location/reset',
    method: 'POST',
    header: { 'Content-Type': 'application/json' },
  })
}

export function saveClipboardText(text) {
  return request({
    url: '/api/clipboard/text',
    method: 'POST',
    data: { text },
    header: { 'Content-Type': 'application/json' },
  })
}

// 桌面端复制了一个文件：只传本机路径，由后端自己 copy 进剪贴板库（仅 local-mode，dev-board B14）。
// 此前渲染进程要先把整个文件读进内存再走 saveClipboardFile 上传一遍。
export function saveClipboardLocalFile(sourcePath) {
  return request({
    url: '/api/clipboard/file-local',
    method: 'POST',
    data: { sourcePath },
    header: { 'Content-Type': 'application/json' },
  })
}

export async function saveClipboardFile(fileObj, type = 'FILE') {
  const baseUrl = getApiBaseUrl()
  const url = `${baseUrl}/api/clipboard/file`
  const sessionId = getSessionId()

  const writeHeaders = await getCloudWriteHeaders(url, 'POST', { 'X-Session-Id': sessionId })
  return new Promise((resolve, reject) => {
    // Use native XMLHttpRequest or fetch to ensure Blob/File upload works reliably in H5/Electron
    const formData = new FormData()
    // fileObj.file is the DOM File from project-overview.vue
    if (fileObj.file) {
      formData.append('file', fileObj.file)
    } else {
      reject(new Error('No file object'))
      return
    }
    if (type) formData.append('type', type)

    const xhr = new XMLHttpRequest()
    xhr.open('POST', url)
    Object.entries(writeHeaders).forEach(([key, value]) => xhr.setRequestHeader(key, value))

    xhr.onload = () => {
      if (xhr.status === 200) {
        try {
          const data = JSON.parse(xhr.responseText)
          if (data.code === 0) {
            resolve(data)
          } else {
            reject(new Error(data.message || t('common.uploadFailed')))
          }
        } catch (e) {
          reject(new Error(t('common.parseResponseFailed')))
        }
      } else {
        reject(noteXhr(url, xhr, 'POST') || new Error('HTTP Error ' + xhr.status))
      }
    }

    xhr.onerror = () => reject(new Error('Network Error'))

    xhr.send(formData)
  })
}

export function deleteClipboardItem(id) {
  return request({
    url: `/api/clipboard/${id}`,
    method: 'DELETE',
  })
}

// 「全部清空」：删除当前用户全部剪贴板记录（dev-board#1713）
export function clearClipboard() {
  return request({
    url: '/api/clipboard',
    method: 'DELETE',
  })
}

/**
 * 提交一条用户反馈（正文 + 图片 + 语音，一次 multipart 请求）。
 * 分步上传会在网络抖动时留下一堆没有正文的空反馈——而反馈恰恰是「出问题时」提交的。
 * @param {{kind:string,text:string,projectId:number|null,page:string,clientContext:object}} payload
 * @param {File[]} files 图片（image/*）与语音（audio/*），服务端按 MIME 分类
 */
export function submitFeedback(payload, files = []) {
  const baseUrl = getApiBaseUrl()
  const sessionId = getSessionId()
  const form = new FormData()
  form.append('payload', JSON.stringify(payload || {}))
  for (const f of files) {
    if (f) form.append('files', f, f.name)
  }
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', `${baseUrl.replace(/\/$/, '')}/api/feedback`)
    if (sessionId) xhr.setRequestHeader('X-Session-Id', sessionId)
    xhr.onload = () => {
      if (xhr.status !== 200) {
        reject(noteXhr(xhr.responseURL, xhr, 'POST') || new Error(t('common.submitFailedWithStatus', { status: xhr.status })))
        return
      }
      try {
        const data = JSON.parse(xhr.responseText)
        if (data.code === 0) resolve(data)
        else reject(new Error(data.message || t('common.submitFailed')))
      } catch (e) {
        reject(new Error(t('common.parseResponseFailed')))
      }
    }
    xhr.onerror = () => reject(new Error(t('common.networkError')))
    xhr.send(form)
  })
}

/** 我的反馈（浮窗「我的反馈」视图用）：只回当前用户自己提交过的行，不需要管理员。 */
export function getMyFeedback() {
  return request({ url: '/api/feedback/mine', method: 'GET' })
}

/** 反馈列表（管理员）。 */
export function getFeedbackList(status = '', limit = 50) {
  const q = status ? `?status=${encodeURIComponent(status)}&limit=${limit}` : `?limit=${limit}`
  return request({ url: `/api/feedback${q}`, method: 'GET' })
}

/** 单条反馈详情：附件清单 + 分诊结论 + 提交现场（管理员）。 */
export function getFeedbackDetail(id) {
  return request({ url: `/api/feedback/${id}`, method: 'GET' })
}

/** 优化者：手动跑一轮 / 查状态（管理员）。 */
export function runOptimizer() {
  return request({ url: '/api/optimizer/run', method: 'POST' })
}

export function getOptimizerStatus() {
  return request({ url: '/api/optimizer/status', method: 'GET' })
}

export const getProjectVariables = (projectId) => {
  return request({
    url: `/api/variables/project/${projectId}`,
    method: 'GET'
  })
}

export const saveProjectVariable = (data) => {
  return request({
    url: '/api/variables',
    method: 'POST',
    data
  })
}

export const deleteProjectVariable = (id) => {
  return request({
    url: `/api/variables/${id}`,
    method: 'DELETE'
  })
}

// 用户变量（用户收藏/自维护）
export const getUserVariables = () => {
  return request({
    url: `/api/variables/user`,
    method: 'GET'
  })
}

export const saveUserVariable = (data) => {
  return request({
    url: '/api/variables/user',
    method: 'POST',
    data
  })
}

export const deleteUserVariable = (id) => {
  return request({
    url: `/api/variables/user/${id}`,
    method: 'DELETE'
  })
}

// ===================== 项目成员管理 ==============}

export function getProjectMembers(projectId) {
  return request({
    url: `/api/projects/${projectId}/members`,
    method: 'GET'
  })
}

// 负责人注销后，有资格的成员接手项目（dev-board#2715）。expectedOwnerRevision 是确认时看到的那一版，
// 期间负责人变了会被拒（data.errorKind='owner_changed'），不会覆盖别人的接手。
export function claimProjectOwnership(projectId, expectedOwnerRevision) {
  return request({
    url: `/api/projects/${projectId}/claim-ownership`,
    method: 'POST',
    data: { expectedOwnerRevision, confirmed: true }
  })
}

// 负责人注销前邀请同事接手，被邀请的人在这里答复。同意时带上邀请那一版。
export function answerProjectHandover(projectId, invitationId, accept, expectedOwnerRevision) {
  return request({ url: `/api/projects/${projectId}/handover-invitations/${invitationId}/${accept ? 'accept' : 'decline'}`, method: 'POST',
    data: accept ? { expectedOwnerRevision, confirmed: true } : {} })
}

// 本机轨的「先查人」。与云端轨的 lookupCloudMember 同一张卡片契约：
// {found, displayName, avatarUrl, maskedContact, alreadyMember, currentRole, message}，
// found=false 也是 code=0 的正常回包（message 是「让对方先登录一次再加」那句话），
// 界面就地显示即可，不要弹成故障提示。
export function lookupProjectMember(projectId, identifier) {
  return request({
    url: `/api/projects/${projectId}/members/lookup?identifier=${encodeURIComponent(identifier || '')}`,
    method: 'GET'
  })
}

export function addProjectMember(projectId, username, role) {
  return request({
    url: `/api/projects/${projectId}/members`,
    method: 'POST',
    data: { username, role },
    header: { 'Content-Type': 'application/json' }
  })
}

export function removeProjectMember(projectId, userId) {
  return request({
    url: `/api/projects/${projectId}/members/${userId}`,
    method: 'DELETE'
  })
}

// ===================== 文件变量管理 ==============}

export function getFileVariables(fileId) {
  return request({
    url: `/api/file-variables?fileId=${fileId}`,
    method: 'GET'
  })
}

export function saveFileVariable(data) {
  return request({
    url: '/api/file-variables',
    method: 'POST',
    data,
    header: { 'Content-Type': 'application/json' }
  })
}

export function deleteFileVariable(id) {
  return request({
    url: `/api/file-variables/${id}`,
    method: 'DELETE'
  })
}

// ===================== 用户活动日志 ==============}

export function logActivity(actionType, targetId, targetName, duration, metaInfo, projectId) {
  return request({
    url: '/api/activity/log',
    method: 'POST',
    data: {
      actionType,
      targetId,
      targetName,
      duration,
      metaInfo,
      projectId
    },
    header: { 'Content-Type': 'application/json' }
  })
}

// range: { from, to }（YYYY-MM-DD，闭区间，可选）；不传时后端返回最近 500 条。返回体多一个 truncated。
export function getUserActivityHistory(range = {}) {
  const data = {}
  if (range.from) data.from = range.from
  if (range.to) data.to = range.to
  return request({
    url: '/api/activity/history',
    method: 'GET',
    data
  })
}

// 本人在某项目上的工作记录汇总（按月/类别小时数与用时最多的文件）；插件 worklog.summary 服务用
export function getProjectWorklogSummary(projectId) {
  return request({
    url: '/api/activity/project-summary',
    method: 'GET',
    data: { projectId }
  })
}

// ===================== 产品埋点（匿名使用统计，与活动日志无关） ==============}

export function logTelemetryEvent(eventName, attrs) {
  return request({
    url: '/api/telemetry/event',
    method: 'POST',
    data: { eventName, attrs },
    header: { 'Content-Type': 'application/json' }
  })
}

// 应用语言（zh-CN / en-US）。权威源在前端 utils/appLanguage.js，这两个函数只负责
// 把值镜像到后端 system_setting（后端据此选 system prompt 语言与文案语言）。
export function getAppLanguageRemote() {
  return request({
    url: '/api/app/language',
    method: 'GET'
  })
}

export function saveAppLanguageRemote(language) {
  return request({
    url: '/api/app/language',
    method: 'POST',
    data: { language },
    header: { 'Content-Type': 'application/json' }
  })
}

// ===================== 团队（dev-board#496） ==============}

//
// 全部经本地后端 /api/account/team* 透传到官网（Bearer awdk_ 在后端加），
// 前端从不直连官网。信封与全站一致：request() 解出 {code,data}，unwrapEnvelope 取 data。
//
// 动词说明：本机这一层用 GET/POST/PUT/DELETE，没有 PATCH——uni.request 的 method
// 枚举里根本没有它。出站到官网那一跳仍是 PATCH（后端 AccountService 负责）。

// 我的团队。无团队时回 { team: null, invites: [...] }（我手机号收到的邀请）。
export function getTeam() {
  return request({ url: '/api/account/team', method: 'GET' }).then(unwrapEnvelope);
}

export function createTeam(name) {
  return request({
    url: '/api/account/team',
    method: 'POST',
    data: { name },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 只传要改的字段：整表回传会把没碰过的开关一起改掉（后端也会拒空 patch）。
export function updateTeam(patch) {
  return request({
    url: '/api/account/team',
    method: 'PUT',
    data: patch,
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

export function createTeamInvite(phone, role) {
  return request({
    url: '/api/account/team/invites',
    method: 'POST',
    data: { phone, role },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

export function revokeTeamInvite(inviteId) {
  return request({
    url: `/api/account/team/invites/${encodeURIComponent(inviteId)}`,
    method: 'DELETE',
  }).then(unwrapEnvelope);
}

export function acceptTeamInvite(inviteId) {
  return request({
    url: `/api/account/team/invites/${encodeURIComponent(inviteId)}/accept`,
    method: 'POST',
    data: {},
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

export function updateTeamMemberRole(accountId, role) {
  return request({
    url: `/api/account/team/members/${encodeURIComponent(accountId)}`,
    method: 'PUT',
    data: { role },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 设置成员职务（合伙人 / 律师助理……，展示标签不涉权限）；空串 = 清除。OWNER/ADMIN 可设，官网裁决。
export function updateTeamMemberTitle(accountId, title) {
  return request({
    url: `/api/account/team/members/${encodeURIComponent(accountId)}`,
    method: 'PUT',
    data: { title: title == null ? '' : String(title) },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 移除成员，或本人退出团队（OWNER 不可退出，后端/官网会拒）。
export function removeTeamMember(accountId) {
  return request({
    url: `/api/account/team/members/${encodeURIComponent(accountId)}`,
    method: 'DELETE',
  }).then(unwrapEnvelope);
}

// range 只有 7 / 30 / 90 三档，scope 只有 team / firm，其余值后端会归一。
// scope=firm 能不能看由官网按角色判，前端只负责把用户选的视角带上去。
export function getTeamSummary(range = 7, scope = 'team') {
  return request({
    url: `/api/account/team/summary?range=${range}&scope=${encodeURIComponent(scope)}`,
    method: 'GET',
  }).then(unwrapEnvelope);
}

// ---- 层级与加入流程（设计 §10.3）----

// 用 8 位团队邀请码加入。已有团队时官网回 409，走业务信封。
export function joinTeam(code) {
  return request({
    url: '/api/account/team/join',
    method: 'POST',
    data: { code },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 重置团队邀请码：旧码立刻失效，已加入的成员不受影响。
export function regenerateTeamJoinCode() {
  return request({
    url: '/api/account/team/join-code/regenerate',
    method: 'POST',
    data: {},
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 创建律所，本团队成为总部团队。
export function createFirm(name) {
  return request({
    url: '/api/account/team/firm',
    method: 'POST',
    data: { name },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 本团队按律所邀请码并入律所。
export function joinFirm(code) {
  return request({
    url: '/api/account/team/firm/join',
    method: 'POST',
    data: { code },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 改律所名。本机这一跳是 PUT，出站到官网仍是 PATCH（后端负责）。
export function updateFirm(name) {
  return request({
    url: '/api/account/team/firm',
    method: 'PUT',
    data: { name },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 本所工作量看板开关（总部 OWNER/ADMIN，dev-board#1890）。能不能改由官网判。
export function updateFirmWorkloadBoard(enabled) {
  return request({
    url: '/api/account/team/firm',
    method: 'PUT',
    data: { workloadBoardEnabled: !!enabled },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

export function regenerateFirmJoinCode() {
  return request({
    url: '/api/account/team/firm/join-code/regenerate',
    method: 'POST',
    data: {},
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 把某个团队移出律所，或本团队自己退出律所（总部团队不可退出，官网会拒）。
export function removeFirmTeam(teamId) {
  return request({
    url: `/api/account/team/firm/teams/${encodeURIComponent(teamId)}`,
    method: 'DELETE',
  }).then(unwrapEnvelope);
}

// 给项目短码起别名。空串表示清掉别名，退回显示短码。
export function setTeamProjectAlias(projectKey, label) {
  return request({
    url: `/api/account/team/projects/${encodeURIComponent(projectKey)}/alias`,
    method: 'PUT',
    data: { label },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 本机的「向团队共享使用统计」开关（默认关）+ 上次上报时间。纯本机状态，不打官网。
export function getTeamUsageSharing() {
  return request({ url: '/api/account/team/usage-sharing', method: 'GET' }).then(unwrapEnvelope);
}

export function setTeamUsageSharing(enabled) {
  return request({
    url: '/api/account/team/usage-sharing',
    method: 'PUT',
    data: { enabled },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 立即上报。回 { uploaded, skipped, reason?, lastUploadAt }——skipped 时 reason 是
// 机器可读的跳过原因（disabled / not_local_mode / not_connected / no_team）。
export function uploadTeamUsageNow() {
  return request({
    url: '/api/account/team/usage-sharing/upload-now',
    method: 'POST',
    data: {},
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

// 项目名上云前的一次性确认（C4）。回 { decided, granted, version, body, names }——
// body 是告知正文，与版本号同源在后端（改文案就推版本、旧决定作废），前端只负责摆出来；
// names 是「这台机器上还没传的那几天里会带上的项目名」，纯本机聚合，不打官网。
export function getTeamProjectNameNotice() {
  return request({
    url: '/api/account/team/usage-sharing/project-names',
    method: 'GET',
  }).then(unwrapEnvelope);
}

// granted=true 项目名随统计上传；false 只传不可逆短码（统计其余部分照常上报）。
export function setTeamProjectNameConsent(granted) {
  return request({
    url: '/api/account/team/usage-sharing/project-names',
    method: 'POST',
    data: { granted },
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope);
}

export function getTelemetrySettings() {
  return request({
    url: '/api/telemetry/settings',
    method: 'GET'
  })
}

export function updateTelemetrySettings(payload) {
  return request({
    url: '/api/telemetry/settings',
    method: 'POST',
    data: payload,
    header: { 'Content-Type': 'application/json' }
  })
}

// 文档 Generator 元数据开关（可溯源性设计规范附录 B4）。GET 同时下发 application——
// 要写进 docProps/app.xml 的那个串由后端从 ProductIdentity 派生，前端不许自己拼版本号。
export function getDocumentGeneratorSettings() {
  return request({
    url: '/api/document/generator/settings',
    method: 'GET'
  })
}

export function updateDocumentGeneratorSettings(payload) {
  return request({
    url: '/api/document/generator/settings',
    method: 'PUT',
    data: payload,
    header: { 'Content-Type': 'application/json' }
  })
}

export function getTelemetrySummary(days = 30) {
  return request({
    url: `/api/telemetry/summary?days=${days}`,
    method: 'GET'
  })
}

// ===================== 尽调清单管理 (Due Diligence) ==============}

// 放进团队案件库的案卷，清单以案件库为准（dev-board#1050）：桌面端本机 /api/dd/* 整体转发到
// 案件库（后端 DdCloudProxyFilter）。清单/清单项 id 是案件库那一侧的，本机后端只能靠 projectId
// 认出该往哪转——所以 dd 系列统一在末位收一个可选的 projectId，带上就拼成 ?projectId=。
// 不带时行为与以前一样（本机库 / 案件库自己）。
export function ddUrl(path, projectId) {
  if (projectId == null || projectId === '') return path
  return `${path}${path.includes('?') ? '&' : '?'}projectId=${encodeURIComponent(projectId)}`
}

export function getDdRequests(projectId) {
  return request({
    url: `/api/dd/projects/${projectId}`,
    method: 'GET'
  })
}

export function createDdRequest(projectId, payload) {
  return request({
    url: `/api/dd/projects/${projectId}`,
    method: 'POST',
    data: payload,
    header: { 'Content-Type': 'application/json' }
  })
}

export function getDdRequestDetails(requestId, projectId) {
  return request({
    url: ddUrl(`/api/dd/requests/${requestId}`, projectId),
    method: 'GET'
  })
}

// 律师审核（dev-board#1057）：status 取 APPROVED / REJECTED / UPLOADED（撤回结论）；
// 驳回必须带 reason，后端落成一条「驳回：」前缀的留言。非法流转回 HTTP 400。
export function updateDdItemStatus(itemId, status, reason, projectId) {
  return request({
    url: ddUrl(`/api/dd/items/${itemId}/status`, projectId),
    method: 'PUT',
    data: reason ? { status, reason } : { status },
    header: { 'Content-Type': 'application/json' }
  })
}

export function updateDdItemInfo(itemId, title, description, projectId) {
  return request({
    url: ddUrl(`/api/dd/items/${itemId}/info`, projectId),
    method: 'PUT',
    data: { title, description },
    header: { 'Content-Type': 'application/json' }
  })
}

export function addDdItemComment(itemId, content, projectId) {
  return request({
    url: ddUrl(`/api/dd/items/${itemId}/comments`, projectId),
    method: 'POST',
    data: { content },
    header: { 'Content-Type': 'application/json' }
  })
}

export function getDdItemComments(itemId, projectId) {
  return request({
    url: ddUrl(`/api/dd/items/${itemId}/comments`, projectId),
    method: 'GET'
  })
}

export function deleteDdItem(itemId, projectId) {
  return request({
    url: ddUrl(`/api/dd/items/${itemId}`, projectId),
    method: 'DELETE'
  })
}

export function deleteDdRequest(requestId, projectId) {
  return request({
    url: ddUrl(`/api/dd/requests/${requestId}`, projectId),
    method: 'DELETE'
  })
}

export function copyDdRequest(requestId, projectId) {
  return request({
    url: ddUrl(`/api/dd/requests/${requestId}/copy`, projectId),
    method: 'POST'
  })
}

// ===================== 股东大会核查 (Shareholder Meeting) ==============}

export function getShareholderMeetingChecks(projectId) {
  return request({
    url: `/api/shareholder-meeting/projects/${projectId}`,
    method: 'GET'
  })
}

export function createShareholderMeetingCheck(projectId, payload) {
  return request({
    url: `/api/shareholder-meeting/projects/${projectId}`,
    method: 'POST',
    data: payload,
    header: { 'Content-Type': 'application/json' }
  })
}

export function updateShareholderMeetingCheck(checkId, payload) {
  return request({
    url: `/api/shareholder-meeting/${checkId}`,
    method: 'PUT',
    data: payload,
    header: { 'Content-Type': 'application/json' }
  })
}

export function deleteShareholderMeetingCheck(checkId) {
  return request({
    url: `/api/shareholder-meeting/${checkId}`,
    method: 'DELETE'
  })
}

export function attachShareholderMeetingMaterial(checkId, slot, fileId) {
  return request({
    url: `/api/shareholder-meeting/${checkId}/materials`,
    method: 'POST',
    data: { slot, fileId },
    header: { 'Content-Type': 'application/json' }
  })
}

export function detachShareholderMeetingMaterial(checkId, slot, fileId) {
  return request({
    url: `/api/shareholder-meeting/${checkId}/materials?slot=${encodeURIComponent(slot)}&fileId=${fileId}`,
    method: 'DELETE'
  })
}

export function fetchShareholderMeetingCninfo(checkId, market) {
  const suffix = market ? `?market=${encodeURIComponent(market)}` : ''
  return request({
    url: `/api/shareholder-meeting/${checkId}/fetch-cninfo${suffix}`,
    method: 'POST'
  })
}

export function startShareholderMeetingCheck(checkId) {
  return request({
    url: `/api/shareholder-meeting/${checkId}/start`,
    method: 'POST'
  })
}

export function bindShareholderMeetingConversation(checkId, conversationId, status) {
  return request({
    url: `/api/shareholder-meeting/${checkId}/conversation`,
    method: 'PUT',
    data: { conversationId, status },
    header: { 'Content-Type': 'application/json' }
  })
}

// ===================== 会议录音 (Meeting Recording) ==============}

export function createMeetingRecording(projectId) {
  return request({
    url: `/api/meetings/projects/${projectId}`,
    method: 'POST'
  })
}

export function getMeetingRecordings(projectId) {
  return request({
    url: `/api/meetings/projects/${projectId}`,
    method: 'GET'
  })
}

// 「录音自动转写并生成笔录」项目开关（dev-board#1888）；当前值随 getMeetingRecordings 的 autoInterview 返回
export function setMeetingAutoInterview(projectId, enabled) {
  return request({
    url: `/api/meetings/projects/${projectId}/auto-interview`,
    method: 'PUT',
    data: { enabled: !!enabled },
    header: { 'Content-Type': 'application/json' }
  })
}

// 转写中后端会顺手向听悟问一次进度（poll-on-read），前端定时调它即可推进状态
export function getMeetingRecording(meetingId) {
  return request({
    url: `/api/meetings/${meetingId}`,
    method: 'GET'
  }).then(recording => {
    // Submission and poll failures can happen in background jobs, outside this request.
    // The same host facade serves the built-in panel, media player and voice plugin bridge.
    if (isDesktopHost() && ['TRANSCRIBING', 'FAILED'].includes(recording?.status)) {
      void getAccountStatus().catch(() => {})
    }
    return recording
  })
}

export function finishMeetingRecording(meetingId, durationMs, transcribe) {
  return request({
    url: `/api/meetings/${meetingId}/finish`,
    method: 'POST',
    data: { durationMs, transcribe },
    header: { 'Content-Type': 'application/json' }
  })
}

export function transcribeMeetingRecording(meetingId) {
  return request({
    url: `/api/meetings/${meetingId}/transcribe`,
    method: 'POST'
  })
}

// 资源管理器右键转写：把项目里已有的音频文件注册成会议记录并（凭证已配时）自动提交转写。
// 返回 { meeting, configured, submitted }（dev-board#227）
export function registerMeetingFromFile(projectId, fileId) {
  return request({
    url: `/api/meetings/projects/${projectId}/register-file`,
    method: 'POST',
    data: { fileId },
    header: { 'Content-Type': 'application/json' }
  })
}

// 按文件反查会议记录（播放器字幕按钮用，dev-board#1024）。返回 { meeting }，
// 没转写过是常态：meeting 为 null，不是 404。
export function getMeetingByFile(projectId, fileId) {
  return request({
    url: `/api/meetings/projects/${projectId}/by-file/${fileId}`,
    method: 'GET'
  })
}

export function updateMeetingRecording(meetingId, payload) {
  return request({
    url: `/api/meetings/${meetingId}`,
    method: 'PATCH',
    data: payload,
    header: { 'Content-Type': 'application/json' }
  })
}

export function exportMeetingTranscript(meetingId) {
  return request({
    url: `/api/meetings/${meetingId}/export`,
    method: 'POST'
  })
}

export function getMeetingTodosPrompt(meetingId) {
  return request({
    url: `/api/meetings/${meetingId}/todos-prompt`,
    method: 'POST'
  })
}

export function getMeetingMinutesPrompt(meetingId, format) {
  // format='interview'：同一链路改出问答体访谈笔录（问题 31）；缺省为会议纪要
  return request({
    url: `/api/meetings/${meetingId}/minutes-prompt${format === 'interview' ? '?format=interview' : ''}`,
    method: 'POST'
  })
}

export function deleteMeetingRecording(meetingId) {
  return request({
    url: `/api/meetings/${meetingId}`,
    method: 'DELETE'
  })
}

// ==================== 编辑器操作结果回调 =============}


export function getProjectVersionActionState(operationId, conversationId, stepId) {
  const step = stepId ? `&stepId=${encodeURIComponent(stepId)}` : ''
  return request({ url: `/api/ai/agent/version-action/state?operationId=${encodeURIComponent(operationId)}&conversationId=${encodeURIComponent(conversationId)}${step}`, method: 'GET' })
}

export function executeProjectVersionAction(operationId, conversationId) {
  return request({ url: '/api/ai/agent/version-action/execute', method: 'POST', data: { operationId, conversationId } })
}

export function continueProjectVersionMerge(data) {
  return request({ url: '/api/ai/agent/version-action/merge', method: 'POST', data })
}

export async function continueProjectVersionMergeFile({ operationId, conversationId, stepId, path, bytes, name }) {
  const form = new FormData()
  for (const [key, value] of Object.entries({ operationId, conversationId, stepId, path })) form.append(key, value)
  form.append('file', bytes instanceof Blob ? bytes : new Blob([bytes], { type: 'application/octet-stream' }), name || String(path).split('/').pop())
  const url = `${getApiBaseUrl().replace(/\/$/, '')}/api/ai/agent/version-action/merge-file`
  const writeHeaders = await getCloudWriteHeaders(url)
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', url)
    Object.entries(writeHeaders).forEach(([key, value]) => xhr.setRequestHeader(key, value))
    xhr.timeout = 180000
    xhr.onload = () => {
      const down = noteXhr(url, xhr, 'POST')
      if (down) { reject(down); return }
      try {
        const data = JSON.parse(xhr.responseText)
        if (xhr.status === 200 && data.code === 0) resolve(data)
        else reject(new Error(data.message || t('common.submitFailed')))
      } catch { reject(new Error(t('common.parseResponseFailed'))) }
    }
    xhr.onerror = xhr.ontimeout = () => reject(new Error(t('common.networkError')))
    xhr.send(form)
  })
}

export function getCheckpointRestoreWriteState(conversationId, fileId, restoreId) {
  return request({
    url: `/api/ai/agent/checkpoint-restore-state?conversationId=${encodeURIComponent(conversationId)}&fileId=${encodeURIComponent(fileId)}&restoreId=${encodeURIComponent(restoreId)}`,
    method: 'GET'
  })
}

/** requestId -> 认领到它时用的凭证。之后回报这条指令的结果都要带上，后端只认持有凭证的一方说「没有写入」。 */
const wonClaims = new Map()
const unansweredSuccesses = new Set()

/**
 * 执行一条编辑器指令前向后端认领。返回 false = 不许执行：后端已经不等它了，或同一条已经认领过。
 * 两次尝试用同一张凭证，前一次其实认领到了、只是回答丢在路上，也分得清。
 * 两次都没连上时不执行，并带着凭证告诉后端「没有写入」，免得它等到超时；后端明确说不许执行时
 * 可能是别人正在执行，什么也不说。
 */
export async function claimEditorCommand(conversationId, requestId) {
  const claimToken = Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('')
  for (let attempt = 0; attempt < 2; attempt++) {
    try {
      const res = await request({
        url: '/api/ai/agent/editor-claim',
        method: 'POST',
        data: { conversationId, requestId, claimToken },
        header: { 'Content-Type': 'application/json' }
      })
      if (res?.mayRun !== true) return false
      wonClaims.set(requestId, claimToken)
      return true
    } catch (e) {
      if (e?.maybeProcessed || e?.status === 502 || e?.maintenance) break // 可能已经处理，或正在维护：不再自动发第二次（dev-board#3198）
      /* 没连上，再试一次 */
    }
  }
  const error = t('agentStream.docStreamReasonBlocked')
  sendEditorResult(conversationId, requestId, false, { error, code: 'EDITOR_NOT_EXECUTED', retryable: true }, error, claimToken).catch(() => {})
  return false
}

/**
 * 一条指令只有一个结果：「做成了」那次回报得了 502 或维护中，执行处的 catch 随后报的「没做成」不发，
 * 否则后端会以为没写入、让 AI 再写一遍（dev-board#3198）。
 *
 * 发送编辑器操作结果到后端（双轨迁移：新路由 /editor-result；后端同版本起
 * 保留旧路由 /wps-result 别名供旧前端使用，见 docs/AI_ARCHITECTURE.md Phase 3）
 * @param {string} conversationId - 会话 ID
 * @param {string} requestId - 请求 ID
 * @param {boolean} success - 是否成功
 * @param {Object} data - 结果数据
 * @param {string} error - 错误信息
 * @param {string} claimToken - 认领凭证；默认用认领时记下的那张
 */
export function sendEditorResult(conversationId, requestId, success, data, error = null, claimToken = wonClaims.get(requestId)) {
  if (!success && unansweredSuccesses.has(requestId)) return Promise.resolve(null)
  const sent = request({
    url: '/api/ai/agent/editor-result',
    method: 'POST',
    data: {
      conversationId,
      requestId,
      success,
      data,
      error,
      ...(claimToken ? { claimToken } : {})
    },
    header: { 'Content-Type': 'application/json' }
  })
  // 后端收下以后凭证就没用了；没送到的留着，重发还要带
  sent.then(() => wonClaims.delete(requestId), e => { if (success && (e?.maybeProcessed || e?.status === 502 || e?.maintenance)) unansweredSuccesses.add(requestId) })
  return sent
}

// ==================== 标签管理 (Tag Management) =============}

export function getProjectTags(projectId, opts = {}) {
  return request({ signal: opts.signal, logBody: false,
    url: `/api/projects/${projectId}/tags`,
    method: 'GET'
  })
}

export function createTag(projectId, data) {
  return request({
    url: `/api/projects/${projectId}/tags`,
    method: 'POST',
    data,
    header: { 'Content-Type': 'application/json' }
  })
}

export function updateTag(projectId, tagId, data) {
  return request({
    url: `/api/projects/${projectId}/tags/${tagId}`,
    method: 'PUT',
    data,
    header: { 'Content-Type': 'application/json' }
  })
}

export function deleteTag(projectId, tagId) {
  return request({
    url: `/api/projects/${projectId}/tags/${tagId}`,
    method: 'DELETE'
  })
}

export function addTagToFile(projectId, fileId, tagId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/tags`,
    method: 'POST',
    data: { tagId },
    header: { 'Content-Type': 'application/json' }
  })
}

export function removeTagFromFile(projectId, fileId, tagId) {
  return request({
    url: `/api/projects/${projectId}/files/${fileId}/tags/${tagId}`,
    method: 'DELETE'
  })
}

// 全文搜索。opts.signal 可选：新查询发起时由 SearchPanel 取消上一次在途请求
export function searchProjectContent(projectId, payload, opts = {}) {
  return request({
    url: `/api/projects/${projectId}/search`,
    method: 'POST',
    data: payload,
    timeout: payload.filenameOnly ? 60000 : 300000,
    header: { 'Content-Type': 'application/json' },
    signal: opts.signal
  })
}

export default {
  getApiBaseUrl,
  request,
  exportAiDocx,
  fetchCompanyBasicInfo,
  createProject,
  openLocalProject,
  getProjectLocalPath,
  getFileLocalPath,
  register,
  login,
  clientLogin,
  inviteClient,
  getCurrentUser,
  logout,
  getMyProjects,
  deleteProject,
  getProject,
  getProjectFiles,
  createFolder,
  createFile,
  importLocalFile,
  renameFile,
  deleteFile,
  moveFile,
  getFileDetail,
  getFileBytesUrl,
  getFileWriteUrl,
  ocrRecognize,
  getMyFavorites,
  getProjectFavorites,
  createProjectFavorite,
  deleteFavorite,
  getFavoriteImageUrl,
  listClipboard,
  saveClipboardText,
  deleteClipboardItem,
  clearClipboard,
  getProjectVariables,
  saveProjectVariable,
  deleteProjectVariable,
  getUserVariables,
  saveUserVariable,
  deleteUserVariable,
  getProjectMembers,
  lookupProjectMember,
  addProjectMember,
  removeProjectMember,
  getFileVariables,
  saveFileVariable,
  deleteFileVariable,
  logActivity,
  getUserActivityHistory,
  getAdminConfig,
  saveAdminConfig,
  getOwnAiAccount,
  setOwnAiActive,
  saveOwnAiModels,
  getAdminUsers,
  getPlatformServices,
  getPlatformServiceRemote,
  setPlatformServiceProvider,
  savePlatformBudget,
  getMeetingAsrNotice,
  acknowledgeMeetingAsrNotice,
  // DD Files
  ddUrl,
  getDdRequests,
  createDdRequest,
  getDdRequestDetails,
  updateDdItemStatus,
  updateDdItemInfo,
  addDdItemComment,
  getDdItemComments,
  deleteDdItem,
  deleteDdRequest,
  copyDdRequest,
  getShareholderMeetingChecks,
  createShareholderMeetingCheck,
  updateShareholderMeetingCheck,
  deleteShareholderMeetingCheck,
  attachShareholderMeetingMaterial,
  detachShareholderMeetingMaterial,
  fetchShareholderMeetingCninfo,
  startShareholderMeetingCheck,
  bindShareholderMeetingConversation,
  // Desensitization
  getSensitiveOptions,
  desensitizeFile,
  // WPS 操作
  sendEditorResult,
  addDdRequestItems(requestId, content, projectId) {
    return request({
      url: ddUrl(`/api/dd/requests/${requestId}/items`, projectId),
      method: 'POST',
      data: { content },
      header: { 'Content-Type': 'application/json' }
    })
  },
  addDdItem(requestId, parentId, projectId) {
    return request({
      url: ddUrl(`/api/dd/requests/${requestId}/item`, projectId),
      method: 'POST',
      data: { parentId },
      header: { 'Content-Type': 'application/json' }
    })
  },
  moveDdItem(itemId, parentId, projectId) {
    return request({
      url: ddUrl(`/api/dd/items/${itemId}/parent`, projectId),
      method: 'PUT',
      data: { parentId },
      header: { 'Content-Type': 'application/json' }
    })
  },
  updateDdRequest(requestId, name, projectId) {
    return request({
      url: ddUrl(`/api/dd/requests/${requestId}`, projectId),
      method: 'PUT',
      data: { name },
      header: { 'Content-Type': 'application/json' }
    })
  },

  /**
   * 文档比较 - 提取两个文档的文本内容
   * @param {number} sourceId 源文档 ID（基准文档）
   * @param {number} targetId 目标文档 ID（比较对象）
   * @returns {Promise<{code: number, data: {source: {id, name, text}, target: {id, name, text}}}>}
   */
  compareDocuments(sourceId, targetId) {
    return request({
      url: `/api/files/compare?sourceId=${sourceId}&targetId=${targetId}`,
      method: 'GET'
    })
  },
  // Tag Management
  getProjectTags,
  createTag,
  updateTag,
  deleteTag,
  addTagToFile,
  removeTagFromFile,
  searchProjectContent,
  // 项目概览页（pages/project-home）
  getProjectOverviewStats,
  getProjectProfile,
  saveProjectProfileField,
  getProjectConversations,
  getProjectTasks
}

// ==================== 项目概览页（pages/project-home） =============}

// 五个端点一律返回信封：request() 见到 {code:0,...} 时 resolve 的是整个响应体，
// 所以调用方一律写 `const res = await getProjectProfile(id); res.data.fields`。
// 反例：getMyProjects 走的是裸数组（ProjectController 直接返 List），别照抄这里加 .data。

export function getProjectOverviewStats(projectId) {
  return request({
    url: `/api/projects/${projectId}/overview/stats`,
    method: 'GET'
  });
}

export function getProjectProfile(projectId) {
  return request({
    url: `/api/projects/${projectId}/profile`,
    logBody: false,
    method: 'GET'
  });
}

/**
 * value 传空串 = 清空该字段（服务端删行；openedAt 因此回落建档时间默认值）。
 * expected = 打开编辑时库里的值（没有就传 null）：与现在的不同时不写，回 reason=PROFILE_CHANGED，data.field 是现在的内容。
 * 旧服务器忽略它。
 */
export function saveProjectProfileField(projectId, fieldKey, value, expected) {
  return request({
    url: `/api/projects/${projectId}/profile/${encodeURIComponent(fieldKey)}`,
    method: 'PUT',
    data: { value, expected: expected == null ? null : expected },
    header: { 'Content-Type': 'application/json' },
    logBody: false // 客户、对方与下一步的原文不进控制台
  });
}

/** 手填的下一步标为完成：记一条已完成的任务并清空这一句，一次做完。data = { expected, taskUid }；旧服务器没有这个接口（HTTP 404 或 405）。 */
export function completeProjectNextStep(projectId, data) {
  return request({ url: `/api/projects/${projectId}/profile/nextStep/complete`, method: 'POST', data, logBody: false });
}

/** 撤销上面那一步。data = { taskUid, value }；回包 taskKept=true 表示那条任务已被改过，没有删。 */
export function restoreProjectNextStep(projectId, data) {
  return request({ url: `/api/projects/${projectId}/profile/nextStep/restore`, method: 'POST', data, logBody: false });
}

/** options.before / options.beforeId 是上一页最后一条的 (updatedAt, conversationId) 复合游标，成对传。 */
export function getProjectConversations(projectId, options = {}) {
  return request({
    url: `/api/projects/${projectId}/conversations`,
    method: 'GET',
    params: {
      limit: options.limit || 20,
      ...(options.before ? { before: options.before } : {}),
      ...(options.beforeId ? { beforeId: options.beforeId } : {})
    }
  });
}

/**
 * B 期（日历/任务系统）起返回真实任务列表，响应形状 {code:0,data:{tasks:[...]}} 不变。
 * options.fileId（dev-board#896）：只要关联了该文件的事项（file_id 列与关联表任一命中）。
 */
export function getProjectTasks(projectId, options = {}) {
  const params = {}
  if (options.fileId != null) params.fileId = options.fileId
  if (options.from) params.from = options.from
  if (options.to) params.to = options.to
  return request({
    url: `/api/projects/${projectId}/tasks`,
    method: 'GET',
    ...(Object.keys(params).length ? { params } : {})
  });
}

/** 单个项目的事项概览 {code:0,data:{overdue,today,week,nextDue}}（工作台 rail 徽标用，dev-board#896）。 */
export function getProjectTaskSummary(projectId) {
  return request({
    url: `/api/projects/${projectId}/tasks/summary`,
    method: 'GET'
  });
}

// ==================== 日历/任务（B 期，spec: docs/superpowers/specs/2026-08-20-calendar-view-design.md） =============}


/**
 * data: {projectId, title, dueDate(ISO 日期), dueTime?(HH:mm), type?, priority?, notes?, assigneeId?,
 * remindBefore?, fileIds?:[]}（旧 fileId 仍接受），source 由后端定为 user。
 */
export function createTask(data) {
  return request({
    url: '/api/tasks',
    method: 'POST',
    data
  });
}

/**
 * data 可含 title/dueDate/dueTime/status(OPEN|DONE)/type/priority/notes/assigneeId/remindBefore/fileIds
 * 的任意子集；显式 null 清空 dueTime/notes/assigneeId/remindBefore；fileIds 出现即整体替换关联集合。
 */
export function updateTask(taskId, data) {
  return request({
    url: `/api/tasks/${taskId}`,
    method: 'PUT',
    data
  });
}

export function deleteTask(taskId) {
  return request({
    url: `/api/tasks/${taskId}`,
    method: 'DELETE'
  });
}

/** 跨项目全盘日历。from/to 为 ISO 日期（含端点），返回 {code:0,data:{tasks:[...含 projectName]}}。 */
export function getCalendarTasks(from, to) {
  return request({
    url: '/api/calendar',
    method: 'GET',
    params: { from, to }
  });
}

/**
 * 当前用户可见项目内未完成事项的概览（dev-board#896）：
 * {code:0,data:{overdue,today,week,nextDue}}，week = 今天起 7 天内（含今天），nextDue 为事项或 null。
 */
export function getCalendarSummary() {
  return request({
    url: '/api/calendar/summary',
    method: 'GET'
  });
}

// ==================== 版本记录 =============}

// 术语对齐 spec 第四节：对外只说「版本 / 本次工作」，不说 commit / branch。

export function getVersionExitProjects() {
  return request({ url: '/api/projects/exit-projects', method: 'GET' });
}

export function getVersionExitStatus(projectId) {
  return request({ url: `/api/projects/${projectId}/version/exit-status`, method: 'GET', timeout: 8000 });
}

export function getVersionStatus(projectId) {
  return request({
    url: `/api/projects/${projectId}/version/status`,
    method: 'GET'
  });
}

export function enableVersionControl(projectId) {
  return request({
    url: `/api/projects/${projectId}/version/enable`,
    method: 'POST'
  });
}

// 关闭版本记录并删除全部历史（dev-board#438）。只有项目负责人能调；工作区里的文件一个不动。
export function disableVersionControl(projectId) {
  return request({
    url: `/api/projects/${projectId}/version/disable`,
    method: 'POST'
  });
}

export function getVersionTimeline(projectId, limit = 50, fileId) {
  let url = `/api/projects/${projectId}/version/timeline?limit=${limit}`
  if (fileId) url += `&fileId=${fileId}`
  return request({
    url,
    method: 'GET'
  });
}

export function getVersionChanges(projectId, sha) {
  return request({
    url: `/api/projects/${projectId}/version/versions/${encodeURIComponent(sha)}/changes`,
    method: 'GET'
  });
}

// 统一历史（dev-board#624）：主线 + 各进行中稿 + origin/master 的 `--all` 视图，游标分页。
// opts: {limit, cursor, author, fileId, q, from, to, includeAuto}
// 回 {head, ahead, behind, remoteAheadAuthors, remoteAheadBySelf, entries[], nextCursor}。
export function getVersionHistory(projectId, opts = {}) {
  const qs = []
  const put = (k, v) => {
    if (v === undefined || v === null || v === '') return
    qs.push(`${k}=${encodeURIComponent(v)}`)
  }
  put('limit', opts.limit || 100)
  put('cursor', opts.cursor)
  put('author', opts.author)
  put('fileId', opts.fileId)
  put('q', opts.q)
  put('from', opts.from)
  put('to', opts.to)
  if (opts.includeAuto) qs.push('includeAuto=true')
  return request({
    url: `/api/projects/${projectId}/version/history?${qs.join('&')}`,
    method: 'GET'
  });
}

// 逐段溯源（dev-board#632）：这份文件的每一段/每一格/每一页，最后是哪一版改的。
// 回 {ref, kind, units:[{key, textHash, sha, shortId, authorName, self, when, title, type}],
//     truncated, computing}。computing=true 表示后端还在算，前端 3 秒后重试。
export function getProvenance(projectId, fileId, ref) {
  const qs = [`fileId=${encodeURIComponent(fileId)}`]
  if (ref) qs.push(`ref=${encodeURIComponent(ref)}`)
  return request({
    url: `/api/projects/${projectId}/version/provenance?${qs.join('&')}`,
    method: 'GET'
  });
}

// 任意两版之间的文件增删改清单（「对比这两版」）。from/to 是 ref（sha 即可）。
export function getVersionCompare(projectId, from, to) {
  return request({
    url: `/api/projects/${projectId}/version/compare?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}`,
    method: 'GET'
  });
}

export function endWorkSession(projectId, title, requestId, { timeout } = {}) {
  return request({
    url: `/api/projects/${projectId}/version/session/end`,
    method: 'POST',
    data: { title: title || '', ...(requestId ? { requestId } : {}) },
    ...(timeout ? { timeout } : {})
  });
}

// 提交弹窗的「AI 写说明」：只回一句建议标题，不改仓库
export function suggestSessionTitle(projectId) {
  return request({
    url: `/api/projects/${projectId}/version/session/suggest-title`,
    method: 'POST'
  });
}

export function discardWorkSession(projectId) {
  return request({
    url: `/api/projects/${projectId}/version/session/discard`,
    method: 'POST'
  });
}

export function resumeWorkSession(projectId) {
  return request({
    url: `/api/projects/${projectId}/version/session/resume`,
    method: 'POST'
  });
}

export function revertToVersion(projectId, ref) {
  return request({
    url: `/api/projects/${projectId}/version/revert`,
    method: 'POST',
    data: { ref }
  });
}

// 标记重要版本（需命名，如「发客户第一稿」）。
export function markVersionMilestone(projectId, sha, name) {
  return request({
    url: `/api/projects/${projectId}/version/versions/${encodeURIComponent(sha)}/milestone`,
    method: 'POST',
    data: { name }
  });
}

// 版本对比降级：取某一版某文件抽取出的纯文本。
export function getVersionFileText(projectId, ref, path) {
  return request({
    url: `/api/projects/${projectId}/version/versions/${encodeURIComponent(ref)}/file-text?path=${encodeURIComponent(path)}`,
    method: 'GET'
  });
}

// 版本对比：取某一版某文件的原始字节（octet-stream）。返回 Uint8Array。
// 走裸 fetch 而非上面的 request()——后端这个接口成功时是二进制流，出错时才是
// {code,message} JSON（HTTP 恒 200，见 VersionController.onVersionError），
// request() 的 uni.request 封装是围绕统一 {code,data} JSON 设计的，二进制走裸
// fetch 更直接（MarkdownPreview.vue 已有同样的 fetch+getAuthHeaders 先例）。
export async function fetchVersionFileBytes(projectId, ref, path) {
  const baseUrl = getApiBaseUrl();
  const url = `${baseUrl.replace(/\/$/, '')}/api/projects/${projectId}/version/versions/${encodeURIComponent(ref)}/file-bytes?path=${encodeURIComponent(path)}`;
  const resp = await fetch(url, { headers: getAuthHeaders() });
  const down = await noteResponse(url, resp);
  if (down) throw down;
  const ct = resp.headers.get('content-type') || '';
  if (ct.includes('application/json')) {
    const j = await resp.json();
    throw new Error((j && j.message) || t('common.readVersionFileFailed'));
  }
  if (!resp.ok) throw new Error(t('common.readVersionFileFailed'));
  return new Uint8Array(await resp.arrayBuffer());
}

// ---- 稿：创建、双向切线、采纳/裁决/中止/放弃（第 3 期） -----------------

// 另起一稿。ref 为空取当前版本。
export function createDraft(projectId, ref, name) {
  return request({
    url: `/api/projects/${projectId}/version/draft`,
    method: 'POST',
    data: { ref: ref || '', name }
  });
}

export function listDrafts(projectId) {
  return request({
    url: `/api/projects/${projectId}/version/drafts`,
    method: 'GET'
  });
}

export function switchToDraft(projectId, draftId) {
  return request({
    url: `/api/projects/${projectId}/version/draft/${draftId}/switch`,
    method: 'POST'
  });
}

export function switchToMainline(projectId) {
  return request({
    url: `/api/projects/${projectId}/version/switch-mainline`,
    method: 'POST'
  });
}

export function adoptDraft(projectId, draftId) {
  return request({
    url: `/api/projects/${projectId}/version/draft/${draftId}/adopt`,
    method: 'POST'
  });
}

// resolutions: { [path]: 'MAIN' | 'DRAFT' | 'BOTH' }
export function resolveAdopt(projectId, draftId, resolutions) {
  return request({
    url: `/api/projects/${projectId}/version/draft/${draftId}/resolve`,
    method: 'POST',
    data: { resolutions }
  });
}

export function abortAdopt(projectId, draftId) {
  return request({
    url: `/api/projects/${projectId}/version/draft/${draftId}/abort-adopt`,
    method: 'POST'
  });
}

export function abandonDraft(projectId, draftId) {
  return request({
    url: `/api/projects/${projectId}/version/draft/${draftId}/abandon`,
    method: 'POST'
  });
}

// ---- 三方合并：结构化分析、逐份落盘（spec 2026-09-14-docx-three-way-merge-design §4.3–4.5）----
// 三个裁决语境（采纳 / 取回 / 结束工作撞车）共用这三个端点：后端按 MERGE_HEAD 反查语境，
// 不信客户端传的 ctx（ctx 只用来校验一致）。

// 某一份冲突文件的完整三方分析：overlaps 的三栏文字、重放计划、基线单元。
// /status 里的 documentMerges 只有计数，逐处裁决界面要靠这个端点拿正文。
export function getMergeAnalysis(projectId, path) {
  return request({
    url: `/api/projects/${projectId}/version/merge/analysis?path=${encodeURIComponent(path)}`,
    method: 'GET'
  });
}

// 合并后的字节 + 逐处决定清单落盘（multipart）。
// 走裸 XHR 而不是上面的 request()：uni.request 那层不传 FormData，而合并结果是整份
// docx 字节（几 MB），塞进 JSON 里 base64 一圈既慢又白占内存（saveClipboardFile /
// submitFeedback 已是同样的写法）。
// bytes：Uint8Array（引擎 export_document 的出参）；decisions：Decision[] 数组，
// 元素 {key, side: 'M'|'T'|'', action: 'A'|'R'|'X'|'F'}，mode=auto 时允许为空。
export async function postMergeResolveFile(projectId, { path, mode, decisions, bytes, name, ctx, mainRef, otherRef }) {
  const baseUrl = getApiBaseUrl()
  const sessionId = getSessionId()
  const form = new FormData()
  form.append('path', path)
  form.append('mode', mode || 'manual')
  form.append('decisions', JSON.stringify(decisions || []))
  if (ctx) form.append('ctx', ctx)
  if (mainRef) form.append('mainRef', mainRef)
  if (otherRef) form.append('otherRef', otherRef)
  if (bytes) {
    const blob = bytes instanceof Blob ? bytes : new Blob([bytes], { type: 'application/octet-stream' })
    form.append('file', blob, name || (String(path).split('/').pop() || 'merged.bin'))
  }
  const writeHeaders = await getCloudWriteHeaders(`${baseUrl.replace(/\/$/, '')}/api/projects/${projectId}/version/merge/resolve-file`, 'POST', { 'X-Session-Id': sessionId })
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', `${baseUrl.replace(/\/$/, '')}/api/projects/${projectId}/version/merge/resolve-file`)
    Object.entries(writeHeaders).forEach(([key, value]) => xhr.setRequestHeader(key, value))
    xhr.onload = () => {
      if (xhr.status !== 200) {
        reject(noteXhr(xhr.responseURL, xhr, 'POST') || new Error(t('common.submitFailedWithStatus', { status: xhr.status })))
        return
      }
      try {
        const data = JSON.parse(xhr.responseText)
        if (data.code === 0) resolve(data)
        else reject(new Error(data.message || t('common.submitFailed')))
      } catch (e) {
        reject(new Error(t('common.parseResponseFailed')))
      }
    }
    xhr.onerror = () => reject(new Error(t('common.networkError')))
    xhr.send(form)
  })
}

// 比对稿落盘（dev-board#1120）：multipart file=整份生成的 docx 字节 + 双方文件主键与
// SHA256。服务端负责最终命名（客户端只给建议名）、哈希守卫与原子落盘；响应与 createFile
// 为直接 ProjectFile。裸 XHR 不手写 Content-Type（multipart 边界由
// FormData 生成，手写会破坏 boundary）。
export async function createComparisonFile(projectId, { bytes, name, baseFileId, revisedFileId, baseSha256, revisedSha256 }, timeoutMs = 60000) {
  const baseUrl = getApiBaseUrl()
  const sessionId = getSessionId()
  const form = new FormData()
  const blob = bytes instanceof Blob ? bytes : new Blob([bytes], { type: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document' })
  form.append('file', blob, name || 'comparison.docx')
  form.append('baseFileId', String(baseFileId))
  form.append('revisedFileId', String(revisedFileId))
  form.append('baseSha256', baseSha256 || '')
  form.append('revisedSha256', revisedSha256 || '')
  const writeHeaders = await getCloudWriteHeaders(`${baseUrl.replace(/\/$/, '')}/api/projects/${projectId}/files/comparison`, 'POST', { 'X-Session-Id': sessionId })
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest()
    xhr.open('POST', `${baseUrl.replace(/\/$/, '')}/api/projects/${projectId}/files/comparison`)
    Object.entries(writeHeaders).forEach(([key, value]) => xhr.setRequestHeader(key, value))
    xhr.timeout = timeoutMs
    xhr.onload = () => {
      const down = noteXhr(xhr.responseURL, xhr, 'POST')
      if (down) { reject(down); return }
      let data
      try { data = JSON.parse(xhr.responseText) } catch (e) {
        reject(new Error(t('common.parseResponseFailed')))
        return
      }
      if (xhr.status === 200 && data && data.id != null) {
        resolve(data)
        return
      }
      const error = new Error((data && data.message) || t('common.submitFailed'))
      if (data && data.reason) error.reason = data.reason
      reject(error)
    }
    xhr.onerror = () => reject(new Error(t('common.networkError')))
    xhr.ontimeout = () => reject(new Error(t('common.networkError')))
    xhr.send(form)
  })
}

// xlsx / pptx：合并文件由后端 POI 按 decisions 拼，前端只送决定，不送字节。
// decisions 为空数组 = 自动模式（把另一侧独有的改动全部合入）。
export function postMergeResolveStructured(projectId, { path, decisions, ctx, mainRef, otherRef }) {
  return request({
    url: `/api/projects/${projectId}/version/merge/resolve-structured`,
    method: 'POST',
    data: { path, decisions: decisions || [], ...(ctx ? { ctx } : {}), ...(mainRef ? { mainRef } : {}), ...(otherRef ? { otherRef } : {}) }
  });
}

// 某一份进行中稿自己的时间线（VersionTimeline 的分叉线用，Phase B）。响应形状与
// /timeline 一致（含 parents），后端并行开发中——调用方需自行处理 404/失败降级，
// 不要假设这个端点一定存在。
export function getDraftTimeline(projectId, draftId, limit = 50) {
  return request({
    url: `/api/projects/${projectId}/version/drafts/${draftId}/timeline?limit=${limit}`,
    method: 'GET'
  });
}

// ==================== 云端协作（v2）=============}

// 术语：push=上传到云端 pull=从云端更新 clone=从云端接一个项目。界面零 Git 术语。

// 账号口令连一个案件库。dev-board#440 起**界面上没有调用方**了：普通用户一律连官方
// 案件库，自建部署把 cloud.collab.base-url 指到自己的服务器。端点本身保留（自建用户
// 可直接调，app-e2e J11 也走它连测试用的团队服务器），所以这个包装一并留着，别当死代码清掉。
export function cloudConnect(serverUrl, username, password, deviceName) {
  return request({ url: '/api/cloud/connect', method: 'POST',
    data: { serverUrl, username, password, deviceName } })
}

export function listCloudConnections() {
  return request({ url: '/api/cloud/connections', method: 'GET' })
}

// dev-board#440 撤掉「退出这个案件库」按钮后，界面上唯一的调用方是 LibraryConnectionList
// （连着多于一条连接、「放进团队案件库」被拒时就地断开，问题 126）；e2e 清场也用它。
export function disconnectCloudConnection(connectionId) {
  return request({ url: `/api/cloud/connections/${connectionId}/disconnect`, method: 'POST' })
}

export function listRemoteProjects(connectionId) {
  return request({ url: `/api/cloud/connections/${connectionId}/remote-projects`, method: 'GET' })
}

// connectionId 可省：不传就由后端连官方案件库再共享（零配置直连）。
// 显式传 undefined/null 时不要把这个键发上去——后端按「有没有这个键」分流。
export function shareProjectToCloud(projectId, connectionId) {
  const data = {}
  if (connectionId !== undefined && connectionId !== null) data.connectionId = connectionId
  // C42: sharing uploads the case's large files as 交稿 does. On the 60 s default the lawyer was told it failed
  // while the backend was still uploading; same 30-min wait, progress line and dead-service probe as uploadToCloud
  return withTransferProgress(projectId, (signal) =>
    request({ url: `/api/cloud/projects/${projectId}/share`, method: 'POST', data, timeout: 1800000, signal }), transferProgressUi)
}

// 官方团队案件库：{available, connected, serverUrl, username}。界面只读 available 这一位
// （地址不给律师看）：为假表示本站暂不提供（国际站），此时界面上就没有可放进去的案件库。
export function getOfficialCloud() {
  return request({ url: '/api/cloud/official', method: 'GET' })
}

// 用本机的官网账户一键连上官方案件库（幂等，重复调不会多建连接）。
export function connectOfficialCloud() {
  return request({ url: '/api/cloud/connect-official', method: 'POST' })
}

// 律师明确点了「重新连接云端」：指纹没变也换新令牌（默认的一键连接会复用已被撤掉的旧令牌）
export function reconnectOfficialCloud() {
  return request({ url: '/api/cloud/reconnect-official', method: 'POST' })
}

// 「重新绑定这份案卷」的前半步：只拆本机绑定，本机文件与案件库里那份都不动；随后再 share
export function unbindCloudProject(projectId) {
  return request({ url: `/api/cloud/projects/${projectId}/unbind`, method: 'POST' })
}

// localRoot（可选，dev-board#1040）：取回到本机自选文件夹（绝对路径，桌面端 local-mode 才放行）；
// 不传 = 软件托管目录，与原来一样
export function acceptCloudProject(connectionId, remoteProjectId, localRoot) {
  const data = { connectionId, remoteProjectId }
  if (localRoot) data.localRoot = localRoot
  // C32：大案卷慢网克隆要几分钟，不能沿用 60 秒默认超时（界面报超时而后端照常克隆完）。
  // 还没有本地项目可查进度，存活探针用不占仓库锁的连接列表；不显示进度。
  return withTransferProgress(null, (signal) => request({ url: '/api/cloud/accept', method: 'POST', data, timeout: 1800000, signal }), {
    read: () => request({ url: '/api/cloud/connections', method: 'GET', timeout: 4000 }),
    show: () => {}, hide: () => {}, t,
  })
}

// dev-board#2143：从团队案件库删除这份案卷（访问码随之作废，客户和同事都无法再打开）并拆掉本机绑定；
// 本机文件不动。只有负责人能做；连不上或被拒时什么都不改，报错原样抛出
export function removeFromCaseLibrary(projectId) {
  return request({ url: `/api/cloud/projects/${projectId}/remove-from-library`, method: 'POST' })
}

// dev-board#3020：移除之前先问案件库那份有没有评估材料，回 { data: { assessments } }；连不上或老版本案件库会报错
export function getLibraryAlsoDeleted(projectId) {
  return request({ url: `/api/cloud/projects/${projectId}/library-also-deleted`, method: 'GET' })
}

export function getCloudStatus(projectId) {
  return observeCloudConnectivity(projectId, 'status', () =>
    request({ url: `/api/cloud/projects/${projectId}/status`, method: 'GET' }))
}

// C9: opts.fresh only from the explicit 「刷新状态」 (re-reads the member's role; automatic checks keep the cache)
export function checkCloud(projectId, opts = {}) {
  return observeCloudConnectivity(projectId, 'check', () =>
    request({ url: `/api/cloud/projects/${projectId}/check${opts.fresh ? '?fresh=1' : ''}`, method: 'POST' }))
}

// C12：这份案卷里只在共享人电脑上的文件（文件树徽标、占位）
export function getCloudLocalOnly(projectId) {
  return request({ url: `/api/cloud/projects/${projectId}/local-only`, method: 'GET' })
}

export function getCloudTransfer(projectId) {
  // 也是 30 分钟大请求的存活探针：本身必须很快超时，冻住的后端几秒内就能认出来
  return request({ url: `/api/cloud/projects/${projectId}/transfer`, method: 'GET', timeout: 4000 })
}

// 大文件慢传时给出进度（见 utils/transferProgress.js）：不挡操作的 loading，字节在走就更新
const transferProgressUi = {
  // 状态栏那一格（CloudTransferStatus）也立刻开始快查，不等它 15 秒一次的慢轮询
  start: (projectId) => {
    try {
      uni.$emit('awd:cloud-transfer-kick', projectId)
      // C12 nit: one progress line at a time - the status-bar cell stands down while this one shows
      uni.$emit('awd:cloud-transfer-foreground', { projectId, on: true })
    } catch { /* no event bus */ }
  },
  end: (projectId) => { try { uni.$emit('awd:cloud-transfer-foreground', { projectId, on: false }) } catch { /* no event bus */ } },
  read: getCloudTransfer,
  show: (title) => uni.showLoading({ title, mask: false }),
  hide: () => uni.hideLoading(),
  t,
}

export function uploadToCloud(projectId) {
  // C32：慢网大文件交稿可以超过 60 秒默认超时；后端失联由 withTransferProgress 的探针提前收手
  return withTransferProgress(projectId, (signal) => observeCloudConnectivity(projectId, 'upload', () =>
    request({ url: `/api/cloud/projects/${projectId}/upload`, method: 'POST', timeout: 1800000, signal })), transferProgressUi)
    .then((res) => {
      // C12：交稿成功但有文件留在本机：说清楚是哪几份、怎么共享（同一组只说一次）
      const d = (res && res.data) || {}
      if (d.status === 'UPLOADED') {
        noticeLocalOnly(projectId, d.localOnlyFiles, {
          t, showModal: (o) => uni.showModal(o), openBackup: () => uni.$emit('awd:open-backup-consent'),
        })
      }
      return res
    })
}

export function updateFromCloud(projectId) {
  return withTransferProgress(projectId, (signal) => observeCloudConnectivity(projectId, 'update', () =>
    request({ url: `/api/cloud/projects/${projectId}/update`, method: 'POST', timeout: 1800000, signal })), transferProgressUi)
}

// resolutions: { [path]: 'MAIN' | 'DRAFT' | 'BOTH' }（语境映射见 AdoptConflictDialog）
export function resolveCloudMerge(projectId, resolutions) {
  return request({ url: `/api/cloud/projects/${projectId}/resolve`, method: 'POST',
    data: { resolutions } })
}

export function abortCloudMerge(projectId) {
  return request({ url: `/api/cloud/projects/${projectId}/abort`, method: 'POST' })
}

export function resolveSessionEnd(projectId, sessionId, resolutions) {
  return request({ url: `/api/projects/${projectId}/version/session/resolve-end`, method: 'POST',
    data: { sessionId, resolutions } })
}

export function abortSessionEnd(projectId) {
  return request({ url: `/api/projects/${projectId}/version/session/abort-end`, method: 'POST' })
}

// 成员代理：转发到云端项目实际的成员列表/邀请（不是本地项目成员）。
export function getCloudMembers(projectId) {
  return request({ url: `/api/cloud/projects/${projectId}/members`, method: 'GET' })
}

// 案件库那边的协作事件（谁交了稿 / 谁签出 / 谁取回 / 谁加了人），桌面端经本机后端代理。
// 回 {selfUserId, selfTokenId, events:[...]}——前两个字段用来把事件行说成「你」还是同事。
export function getCloudEvents(projectId, opts = {}) {
  const qs = [`limit=${opts.limit || 100}`]
  if (opts.before) qs.push(`before=${encodeURIComponent(opts.before)}`)
  return request({ url: `/api/cloud/projects/${projectId}/events?${qs.join('&')}`, method: 'GET' })
}

// 案件库上的项目由本机后端转过去接手；没成时原因在 error.kind（网页直连在 error.data.errorKind）。
export function claimCloudOwnership(projectId, expectedOwnerRevision) {
  return request({ url: `/api/cloud/projects/${projectId}/claim-ownership`, method: 'POST',
    data: { expectedOwnerRevision, confirmed: true } })
}

// 答复案件库上的接手邀请，同样由本机后端转过去。
export function answerCloudHandover(projectId, invitationId, accept, expectedOwnerRevision) {
  return request({ url: `/api/cloud/projects/${projectId}/handover-invitations/${invitationId}/${accept ? 'accept' : 'decline'}`, method: 'POST',
    data: accept ? { expectedOwnerRevision, confirmed: true } : {} })
}

// 先查人：回 {found, displayName, avatarUrl, maskedContact, alreadyMember, currentRole, message}。
// found=false 也是 code=0 的正常回包（message 里是「让对方先登录一次再加」那句话），
// 界面就地显示即可，不要弹成故障提示。
export function lookupCloudMember(projectId, identifier) {
  return request({
    url: `/api/cloud/projects/${projectId}/members/lookup?identifier=${encodeURIComponent(identifier || '')}`,
    method: 'GET',
  })
}

// identifier：同事的手机号或邮箱（律师不知道对方在案件库里的账号名，那是桥接自动生成的）。
// 用户名仍可传，服务端把它当兜底。
export function addCloudMember(projectId, identifier, role) {
  return request({ url: `/api/cloud/projects/${projectId}/members`, method: 'POST',
    data: { identifier, role } })
}

// 案件库上移出一位参与人（dev-board#1050）：撤销客户访问码与移出同事共用。
// remoteUserId 是案件库那一侧的 userId（参与人列表 / 签码回执的 clientUserId），不是本机 user.id。
// C9：改案件库上一位参与人的角色（ADMIN | PARTICIPANT | READ_ONLY）
export function changeCloudMemberRole(projectId, remoteUserId, role) {
  return request({ url: `/api/cloud/projects/${projectId}/members/${remoteUserId}/role`, method: 'PUT', data: { role } })
}

export function removeCloudMember(projectId, remoteUserId) {
  return request({ url: `/api/cloud/projects/${projectId}/members/${remoteUserId}`, method: 'DELETE' })
}

// 经案件库签发客户访问码（dev-board#1050）。回 {accessCode, expiresAt, clientUserId, clientUrl}；
// 发给客户的链接是 `${clientUrl}#code=<码>`（utils/memberLookup.js clientPortalLink）。
// shareHistory：客户在项目沟通里能否看加入之前的消息（B4），默认 false
export function inviteCloudClient(projectId, clientName, shareHistory = false) {
  return request({ url: `/api/cloud/projects/${projectId}/invite/client`, method: 'POST',
    data: { clientName, shareHistory: shareHistory === true }, header: { 'Content-Type': 'application/json' } })
}

// ==================== 记忆同步 =============}

// repoKey：user-{userId}-memory / project-{projectId}-memory。
// 凭据只写不读：status 只回打码后的 secretMasked；保存时 secret 留空表示沿用已存令牌。
// dev-board#440 起 admin 里的「记忆同步」分区（自填 Git 地址/账号/令牌）已撤，这四个
// 包装暂时没有界面调用方；后端 MemorySyncController 一字未动，自建用户直接调端点配置。

export function getMemorySyncStatus(repoKey) {
  return request({ url: `/api/memory-sync/${repoKey}/status`, method: 'GET' })
}

export function setMemorySyncRemote(repoKey, { url, username, secret }) {
  return request({ url: `/api/memory-sync/${repoKey}/remote`, method: 'POST',
    data: { url, username, secret } })
}

export function removeMemorySyncRemote(repoKey) {
  return request({ url: `/api/memory-sync/${repoKey}/remote`, method: 'DELETE' })
}

export function syncMemoryNow(repoKey) {
  return request({ url: `/api/memory-sync/${repoKey}/sync`, method: 'POST' })
}

// ==================== Agent inbox / mid-run steering =============}


export function getAgentInbox(conversationId) {
  return request({
    url: `/api/agent/inbox/${encodeURIComponent(conversationId)}`,
    method: 'GET',
  }).then(unwrapEnvelope)
}

export function updateAgentInboxItem(conversationId, messageId, patch) {
  return request({
    url: `/api/agent/inbox/${encodeURIComponent(conversationId)}/${encodeURIComponent(messageId)}`,
    method: 'PATCH',
    data: patch,
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope)
}

export function deleteAgentInboxItem(conversationId, messageId, expectedRevision) {
  return request({
    url: `/api/agent/inbox/${encodeURIComponent(conversationId)}/${encodeURIComponent(messageId)}?expectedRevision=${encodeURIComponent(expectedRevision)}`,
    method: 'DELETE',
  }).then(unwrapEnvelope)
}

// ==================== Canonical Markdown memory =============}


export function getMemorySpaces(projectId) {
  return request({
    url: '/api/ai/memory/spaces',
    method: 'GET',
    params: projectId ? { projectId } : {},
  }).then(unwrapEnvelope)
}

export function getMemoryFiles(spaceId) {
  return request({
    url: '/api/ai/memory/files',
    method: 'GET',
    params: { spaceId },
  }).then(unwrapEnvelope)
}

export function getMemoryFile(spaceId, path) {
  return request({
    url: '/api/ai/memory/file',
    method: 'GET',
    params: { spaceId, path },
  }).then(unwrapEnvelope)
}

export function saveMemoryFile({ spaceId, path, content, expectedRevision }) {
  return request({
    url: '/api/ai/memory/file',
    method: 'PUT',
    data: { spaceId, path, content, expectedRevision },
    logBody: false,
    header: { 'Content-Type': 'application/json' },
  }).then(unwrapEnvelope)
}

export function deleteMemoryFile(spaceId, path, expectedRevision) {
  return request({
    url: `/api/ai/memory/file?spaceId=${encodeURIComponent(spaceId)}&path=${encodeURIComponent(path)}&expectedRevision=${encodeURIComponent(expectedRevision)}`,
    method: 'DELETE',
  }).then(unwrapEnvelope)
}

/** AI 自己记下的项目要点（当事人、日期、金额），不是文件；其他空间为空。 */
export function getMemoryFacts(spaceId) {
  return request({ url: '/api/ai/memory/facts', method: 'GET', params: { spaceId }, logBody: false }).then(unwrapEnvelope)
}

export function clearMemoryFacts(spaceId) {
  return request({ url: `/api/ai/memory/facts?spaceId=${encodeURIComponent(spaceId)}`, method: 'DELETE' }).then(unwrapEnvelope)
}

export function downloadMemoryFile(spaceId, path) {
  return request({
    url: '/api/ai/memory/download',
    method: 'GET',
    params: { spaceId, path },
    responseType: 'arraybuffer',
    logBody: false,
  })
}


// ==================== 诉讼可视化（litviz） =============}


/** 出图环境自检：{available, reason, python, graphviz}。graphviz 只影响流程图一种布局。 */
export function getLitigationVisualStatus() {
  return request({ url: '/api/litigation-visual/status', method: 'GET' })
}

/** 本项目已生成的图（图廊）。识别靠后端的 wpsFileId 标记，用户自己放的 svg 不会混进来。 */
export function getLitigationDiagrams(projectId) {
  return request({ url: `/api/litigation-visual/projects/${projectId}/diagrams`, method: 'GET' })
}

/** 根据保存的语义地图重画；调用方必须先确认覆盖当前手工修改。 */
export function restyleLitigationDiagram(projectId, folderId, mode, confirmOverwrite = false) {
  return request({
    url: `/api/litigation-visual/projects/${projectId}/restyle`,
    method: 'POST',
    data: { folderId, mode, confirmOverwrite },
    header: { 'Content-Type': 'application/json' }
  })
}

/** 取「开始出图」要发给 AI 的那句话（触发词由服务端保证在正文里）。 */
export function getLitigationKickoffPrompt(projectId, payload) {
  return request({
    url: `/api/litigation-visual/projects/${projectId}/kickoff`,
    method: 'POST',
    data: payload,
    header: { 'Content-Type': 'application/json' }
  })
}

/**
 * 保存内嵌 draw.io 里改完的图。后端一次同步三份产物（.drawio / .svg / .png）——
 * 只写回 .drawio 的话，用户改完图去插图，插进文书的还是旧的那张。
 * @param payload {{xml:string, svg:string}} svg 留空则只存 XML
 */
export function saveDrawioDiagram(projectId, fileId, payload) {
  return request({
    url: `/api/litigation-visual/projects/${projectId}/drawio/${fileId}`,
    method: 'POST',
    data: payload,
    header: { 'Content-Type': 'application/json' }
  })
}

// ==================== 腾讯会议 (tmeet CLI) =============}


export function getTmeetAuthStatus() {
  return request({
    url: '/api/tmeet/auth/status',
    method: 'GET'
  })
}

export function loginTmeet() {
  return request({
    url: '/api/tmeet/auth/login-start',
    method: 'POST'
  })
}

export function logoutTmeet() {
  return request({
    url: '/api/tmeet/auth/logout',
    method: 'POST'
  })
}

export function getTmeetSyncConfig() {
  return request({
    url: '/api/tmeet/config',
    method: 'GET'
  })
}

export function updateTmeetSyncConfig(data) {
  return request({
    url: '/api/tmeet/config',
    method: 'POST',
    data,
    header: { 'Content-Type': 'application/json' }
  })
}

export function syncTmeetMeetings(options = {}) {
  const params = new URLSearchParams()
  if (options.projectId != null) params.set('projectId', String(options.projectId))
  if (options.force != null) params.set('force', String(options.force))
  const query = params.toString()
  return request({
    url: `/api/tmeet/sync${query ? `?${query}` : ''}`,
    method: 'POST'
  })
}

export function getTmeetMeetings(params = {}) {
  return request({
    url: '/api/tmeet/meetings',
    method: 'GET',
    data: params
  })
}

export function getTmeetMeetingDetail(recordId) {
  return request({
    url: `/api/tmeet/meetings/${recordId}`,
    method: 'GET'
  })
}

export function linkTmeetProject(recordId, projectId) {
  return request({
    url: `/api/tmeet/meetings/${recordId}/link-project`,
    method: 'POST',
    data: { projectId }
  })
}

export function exportTmeetToDoc(recordId, projectId) {
  return request({
    url: `/api/tmeet/meetings/${recordId}/export-doc`,
    method: 'POST',
    data: { projectId }
  })
}

export function getTmeetMinutesPrompt(recordId) {
  return request({
    url: `/api/tmeet/meetings/${recordId}/minutes-prompt`,
    method: 'POST'
  })
}

export function getTmeetTodosPrompt(recordId) {
  return request({
    url: `/api/tmeet/meetings/${recordId}/todos-prompt`,
    method: 'POST'
  })
}



// 桌面本机手机收件状态（不改变云端中转契约）。
export function getMobileReceiveStatus(projectKey = '') {
  return request({ url: '/api/mobile-receive/status', method: 'GET', data: { projectKey } })
}
export function checkMobileReceive() {
  return request({ url: '/api/mobile-receive/check', method: 'POST' })
}
/** 设置里的「检查连接」：这台电脑能不能连到服务器、为什么不能（dev-board#1918）。 */
export function checkConnection() {
  return request({ url: '/api/mobile-receive/connection-check', method: 'POST', timeout: 30000 })
}

export function getAccountProjectCatalog() {
  return request({ url: '/api/mobile-receive/catalog', method: 'GET' })
}
export function requestAccountCatalog(method, path, body, accountScope) {
  return request({ url: '/api/mobile-receive/catalog/request', method: 'POST', data: { method, path, body, accountScope } })
}
export function importAccountCatalogFile(data) {
  return request({ url: '/api/mobile-receive/catalog/import', method: 'POST', data, timeout: 600000 })
}

/** retry：用户打开了备份设置，云空间已满的暂停立即重试一次（dev-board#2240）。后台轮询不要带。 */
export function getMobileBackupConsent({ retry = false } = {}) {
  return request({ url: '/api/mobile-receive/backup-consent' + (retry ? '?retry=true' : ''), method: 'GET' })
}
export function setMobileBackupConsent(data) {
  return request({ url: '/api/mobile-receive/backup-consent', method: 'PUT', data })
}
/** 电脑上找不到、云端备份还在的文件（dev-board#3025）：先列给用户看，删不删由用户定。 */
export function getMissingMobileBackups() {
  return request({ url: '/api/mobile-receive/missing-backups', method: 'GET', timeout: 120000 })
}
export function deleteMissingMobileBackups(data) {
  return request({ url: '/api/mobile-receive/missing-backups/delete', method: 'POST', data, timeout: 600000 })
}

export async function requestPluginIm(pluginId, projectId, action, params) {
  // 会话助理在云端用 AI：第一次叫它时先问（dev-board#2650）；人与人的消息不受影响
  if (action === 'agentReply') {
    const account = getCloudAccountGeneration()
    await requireCloudConsent()
    if (account !== getCloudAccountGeneration()) throw new Error(t('common.cloudAccessRefresh'))
  }
  return request({
    url: `/api/plugins/${encodeURIComponent(pluginId)}/im`,
    method: 'POST', data: { projectId, action, params }, timeout: 120000
  })
}

export const requestPluginNotifications = (pluginId, action, params = {}) => request({
  url: `/api/plugins/${encodeURIComponent(pluginId)}/notifications`,
  method: 'POST', data: { action, params }, logBody: false
})

export const requestPluginLawFirm = (pluginId, projectId, action, params = {}) => request({
  url: `/api/plugins/${encodeURIComponent(pluginId)}/lawfirm`,
  method: 'POST',
  data: { projectId, action, params }
})

export const createPluginProject = (pluginId, payload = {}) => request({
  url: `/api/plugins/${encodeURIComponent(pluginId)}/projects`,
  method: 'POST',
  data: payload
})

export const requestPluginBidLeads = (pluginId, operation, params = {}, { signal } = {}) => request({
  url: `/api/plugins/${encodeURIComponent(pluginId)}/bid-leads/${encodeURIComponent(operation)}`,
  method: 'POST',
  data: params,
  signal,
  logBody: false
})

export const getLawFirmOverview = (params = {}) => request({
  url: '/api/lawfirm/overview',
  method: 'GET',
  data: params
})

export const requestLawFirmAction = (action, params = {}, projectId = null) => request({
  url: '/api/lawfirm/action',
  method: 'POST',
  data: { projectId, action, params }
})

export const ensureLawFirmPlugin = () => request({
  url: '/api/lawfirm/ensure-plugin',
  method: 'POST',
  data: {}
})

export const getLawFirmFinanceCsvUrl = () => `${getApiBaseUrl()}/api/lawfirm/finance/export-csv`



// Graceful desktop restart. Attempt identity prevents a delayed prepare after cancellation.
export const prepareAgentRestart = (data) => request({ url: '/api/agent/restart/prepare', method: 'POST', data })
export const abortAgentRestart = (data) => request({ url: '/api/agent/restart/abort', method: 'POST', data })
export const getPendingAgentRestarts = () => request({ url: '/api/agent/restart/pending', method: 'GET' })
export const resumeAgentRestart = (data) => request({ url: '/api/agent/restart/resume', method: 'POST', data })

export function getProjectFileAccess(projectId, fileId) {
  return request({
    url: `/api/projects/${encodeURIComponent(projectId)}/files/${encodeURIComponent(fileId)}/access`,
    method: 'GET'
  }).then(unwrapEnvelope)
}

export function updateProjectFileAccess(projectId, fileId, clientVisible) {
  return request({
    url: `/api/projects/${encodeURIComponent(projectId)}/files/${encodeURIComponent(fileId)}/access`,
    method: 'PUT', data: { clientVisible }
  }).then(unwrapEnvelope)
}

/** 「不给 AI 看」（dev-board#2801）：redactedFileId 是脱敏后的那份，被拦时给律师和 AI 指路用。 */
export function updateProjectFileAiAccess(projectId, fileId, aiBlocked, redactedFileId) {
  return request({
    url: `/api/projects/${encodeURIComponent(projectId)}/files/${encodeURIComponent(fileId)}/ai-access`,
    method: 'PUT', data: redactedFileId == null ? { aiBlocked } : { aiBlocked, redactedFileId }
  }).then(unwrapEnvelope)
}

// Only trusted host settings expose development service approval.
export function getPluginDevTrust(pluginId) {
  return request({ url: `/api/plugins/${encodeURIComponent(pluginId)}/dev-trust`, method: 'GET', logBody: false })
}
export function setPluginDevTrust(pluginId, trusted) {
  return request({ url: `/api/plugins/${encodeURIComponent(pluginId)}/dev-trust`, method: 'POST', data: { trusted }, logBody: false })
}

// Explicit OCR fallback preference and authenticated per-task decisions.
export const getOcrRouting = () => request({ url: '/api/ocr/routing', method: 'GET' })
export const setOcrRouting = data => request({ url: '/api/ocr/routing', method: 'PUT', data })
export const chooseOcrRouting = data => request({ url: '/api/ocr/routing/choice', method: 'POST', data })

// AI 读取的云端识别确认卡（dev-board#1901）：choice = once / always / skip
export const chooseOcrConsent = data => request({ url: '/api/ocr/consent/choice', method: 'POST', data })

// Snapshot scope is held only in the originating UI task, so a late cancellation targets its account/server.
export const cancelOcrRouting = (data, scope) => request({
  url: scope ? scope.baseUrl.replace(/\/$/, '') + '/api/ocr/routing/cancel' : '/api/ocr/routing/cancel',
  method: 'POST', data, header: scope?.headers, logBody: false,
})

// ===================== Harness² 用户自进化控制面板 API (dev-board#1481) ==============}

export const getHarnessEvolutions = (params = {}) => request({
  url: '/api/agent/harness/evolutions',
  method: 'GET',
  data: params,
})

export const switchHarnessEvolutionScope = (id, scope) => request({
  url: `/api/agent/harness/evolutions/${encodeURIComponent(id)}/scope`,
  method: 'POST',
  data: { scope },
  header: { 'Content-Type': 'application/json' },
})

export const promoteHarnessEvolutionToSkill = (id, payload = {}) => request({
  url: `/api/agent/harness/evolutions/${encodeURIComponent(id)}/promote-skill`,
  method: 'POST',
  data: payload,
  header: { 'Content-Type': 'application/json' },
})

export const revertHarnessEvolution = (id) => request({
  url: `/api/agent/harness/evolutions/${encodeURIComponent(id)}`,
  method: 'DELETE',
})


// 本机「对外 MCP 服务」开关（仅单机模式；其余模式 404）。enable 响应带一次性令牌，不记日志。
export const getLocalMcpServerStatus = () => request({ logBody: false, url: '/api/mcp-server/status' })
export const enableLocalMcpServer = () => request({ logBody: false, url: '/api/mcp-server/enable', method: 'POST' })
export const disableLocalMcpServer = () => request({ logBody: false, url: '/api/mcp-server/disable', method: 'POST' })

// Independent user-scoped MCP connections. Credentials are write-only.
export const getMcpConnections = () => request({ logBody: false, url: '/api/mcp/connections' })
export const saveMcpConnection = (id, data, scopeToken) => request({ header: { 'X-MCP-Scope': scopeToken }, logBody: false, url: '/api/mcp/connections' + (id ? '/' + encodeURIComponent(id) : ''), method: id ? 'PUT' : 'POST', data })
export const testMcpConnection = (id, scopeToken, data = {}) => request({ header: { 'X-MCP-Scope': scopeToken }, logBody: false, url: `/api/mcp/connections/${encodeURIComponent(id)}/test`, method: 'POST', data, timeout: 200000 })
export const setMcpConnectionEnabled = (id, enabled, scopeToken) => request({ header: { 'X-MCP-Scope': scopeToken }, logBody: false, url: `/api/mcp/connections/${encodeURIComponent(id)}/enable`, method: 'POST', data: { enabled } })
export const deleteMcpConnection = (id, scopeToken) => request({ header: { 'X-MCP-Scope': scopeToken }, logBody: false, url: `/api/mcp/connections/${encodeURIComponent(id)}`, method: 'DELETE' })

export const previewMcpImport = (json, scopeToken) => request({ header: { 'X-MCP-Scope': scopeToken }, logBody: false, url: '/api/mcp/import/preview', method: 'POST', data: { json } })
export const importMcpConnections = (json, selectedIndices, scopeToken) => request({ header: { 'X-MCP-Scope': scopeToken }, logBody: false, url: '/api/mcp/import', method: 'POST', data: { json, selectedIndices } })
export const authorizeMcpConnection = (id, scopeToken) => request({ header: { 'X-MCP-Scope': scopeToken }, logBody: false, url: `/api/mcp/connections/${encodeURIComponent(id)}/oauth/authorize`, method: 'POST', timeout: 75000 })
export const disconnectMcpOAuth = (id, scopeToken) => request({ header: { 'X-MCP-Scope': scopeToken }, logBody: false, url: `/api/mcp/connections/${encodeURIComponent(id)}/oauth`, method: 'DELETE' })

// ==================== 外部 Agent 待审修订（MCP propose_revision，docs/plans/agent-app-control.md C7） =============}

export const listPendingRevisions = (params) => request({ url: '/api/revisions/pending', method: 'GET', params })
export const acceptPendingRevision = (id) => request({ url: `/api/revisions/pending/${encodeURIComponent(id)}/accept`, method: 'POST' })
export const markPendingRevisionApplied = (id) => request({ url: `/api/revisions/pending/${encodeURIComponent(id)}/applied`, method: 'POST' })
export const recordPendingRevisionProgress = (id, appliedCount) => request({ url: `/api/revisions/pending/${encodeURIComponent(id)}/progress`, method: 'POST', data: { appliedCount } })
export const rejectPendingRevision = (id) => request({ url: `/api/revisions/pending/${encodeURIComponent(id)}/reject`, method: 'POST' })
export const getMcpServerStatus = () => request({ url: '/api/mcp-server/status', method: 'GET' })

// ---- 律所审计日志（readiness S20）----
// 走律所云端统一入口 POST /api/lawfirm/cloud：服务端直接分发，桌面端经网关转发到官方协作服务。
// 身份与「是否律所管理员」一律由服务端按账户名录判定；这里只传动作与筛选条件。
export function firmCloudAction(action, params = {}) {
  return request({
    url: '/api/lawfirm/cloud',
    method: 'POST',
    data: { action, params },
    header: { 'Content-Type': 'application/json' },
    accountPrompt: false,
  }).then(unwrapEnvelope)
}

// Q24：一轮对话的实扣金额（国内站平台通道）。后端代查官网，凭据与计费标记不出后端。
export const getTurnCost = (conversationId, runId) => request({
  url: `/api/agent/turn-cost/${encodeURIComponent(conversationId)}/${encodeURIComponent(runId)}`,
  method: 'GET'
})

// ---- 远程访问（dev-board#1918，只有电脑本机有这组接口）：都返回最新的整份状态。回答里有核对码，不进控制台 ----
function remoteAccessCall(url = '', method = 'GET', data) {
  return request({ url: `/api/remote-access${url}`, method, data, accountPrompt: false, logBody: false }).then(unwrapEnvelope)
}
export const getRemoteAccess = () => remoteAccessCall()
export const setRemoteAccessEnabled = (enabled) => remoteAccessCall('', 'PUT', { enabled })
export const setRemoteKeepAwake = (mode) => remoteAccessCall('/keep-awake', 'PUT', { mode })
export const startAddingRemoteDevice = () => remoteAccessCall('/adding', 'POST')
export const decideRemoteDevice = (id, allow) => remoteAccessCall(`/pending/${encodeURIComponent(id)}`, 'POST', { allow })
export const revokeRemoteDevice = (id) => remoteAccessCall(`/devices/${encodeURIComponent(id)}`, 'DELETE')

// ---- 团队 vault（本机 Markdown 文件夹，兼容 Obsidian；dev-board#1895） ----
// 失败时 err.data.error 是机器码（conflict/exists/not_found/invalid_path/…），文案由调用方按码本地化。
function vaultCall(url, method = 'GET', data, timeout) {
  return request({ url: `/api/vault${url}`, method, data, accountPrompt: false, ...(timeout ? { timeout } : {}) }).then(unwrapEnvelope);
}
const vq = (path) => `path=${encodeURIComponent(path)}`;
export const getVaultInfo = (refresh = false) => vaultCall(`/info?refresh=${refresh ? 'true' : 'false'}`);
export const setVaultLocation = (path, confirmed = false) => vaultCall('/location', 'PUT', { path: path || '', confirmed });
export const getVaultTree = () => vaultCall('/tree');
export const readVaultNote = (path) => vaultCall(`/note?${vq(path)}`);
export const writeVaultNote = (path, content, expectedRevision) =>
  vaultCall('/note', 'PUT', { path, content, expectedRevision });
export const createVaultEntry = (path, { content = '', dir = false } = {}) =>
  vaultCall('/create', 'POST', { path, content, dir });
export const renameVaultEntry = (from, to, updateLinks = true) =>
  vaultCall('/rename', 'POST', { from, to, updateLinks });
export const deleteVaultEntry = (path) => vaultCall('/delete', 'POST', { path });
export const getVaultBacklinks = (path) => vaultCall(`/backlinks?${vq(path)}`);
export const getVaultUnresolved = () => vaultCall('/unresolved');
export const resolveVaultLink = (target, from) =>
  vaultCall(`/resolve?target=${encodeURIComponent(target)}&from=${encodeURIComponent(from || '')}`);
export const suggestVaultLinks = (q) => vaultCall(`/suggest?q=${encodeURIComponent(q || '')}`);
export const searchVault = (q) => vaultCall(`/search?q=${encodeURIComponent(q || '')}`);
export const saveMarkdownToVault = (folder, name, markdown, category) =>
  vaultCall('/save', 'POST', { folder, name, markdown, category });
// 存入项目文件（dev-board#2472）：category = template|guide|memo，replaceNames = 存前替换当事人名称；后端顺带生成 AI 摘要
export const importFileToVault = (fileId, folder, name, { category, replaceNames } = {}) =>
  vaultCall('/import-file', 'POST', { fileId, folder, name, category, replaceNames: !!replaceNames }, 150000);
export const previewVaultImport = (fileId) => vaultCall('/import-file/preview', 'POST', { fileId }, 60000);
export const getVaultFileCopies = (fileId) => vaultCall(`/copies?fileId=${encodeURIComponent(fileId)}`);
// 知识库首页、问知识库、已核 / 待核（dev-board#2472，知识库方案 A）
export const getVaultHome = () => vaultCall('/home');
export const getVaultNoteReview = (path) => vaultCall(`/review?${vq(path)}`);
export const markVaultNoteChecked = (path) => vaultCall('/review/check', 'POST', { path });
export const askVault = (question) => vaultCall('/ask', 'POST', { question }, 150000);
// 首次引导（dev-board#2007）：把一个资料文件夹整理成知识库
export const scanVaultOnboarding = (path) => vaultCall('/onboarding/scan', 'POST', { path });
export const startVaultOnboarding = (path, destination) => vaultCall('/onboarding/start', 'POST', { path, destination });
export const resumeVaultOnboarding = (destination) => vaultCall('/onboarding/resume', 'POST', { destination });
export const pauseVaultOnboarding = () => vaultCall('/onboarding/pause', 'POST', {});
export const getVaultOnboarding = () => vaultCall('/onboarding/status').then((d) => (d && d.job) || null);
export const dismissVaultOnboarding = () => vaultCall('/onboarding/dismiss', 'POST', {});
export const vaultRawUrl = (path) => `${getApiBaseUrl()}/api/vault/raw?${vq(path)}`;
export function subscribeVaultEvents(onEvent) {
  return subscribeProjectFileChanges('vault', {
    url: `${getApiBaseUrl()}/api/vault/events`,
    getHeaders: getAuthHeaders,
    onEvent,
  });
}
// 团队同步（A2）：状态、立即同步、暂停、历史、回退、锁定（管理员）
export const getVaultSyncStatus = () => vaultCall('/sync/status');
export const syncVaultNow = () => vaultCall('/sync/now', 'POST', {});
export const setVaultSyncPaused = (paused) => vaultCall('/sync/pause', 'POST', { paused: !!paused });
export const getVaultHistory = (path, before) =>
  vaultCall(`/sync/history?${vq(path)}${before ? `&before=${encodeURIComponent(before)}` : ''}`);
export const revertVaultFile = (path, revision) => vaultCall('/sync/revert', 'POST', { path, revision });
export const setVaultFolderLock = (folder, locked) => vaultCall('/sync/lock', 'POST', { folder, locked: !!locked });
// 内置公开合同模板库（dev-board#2563）：目录、只读预览、幂等导入、安全本机路径解析
// Folders only AI on this computer may read (dev-board#3009)
export const getVaultLocalAiFolders = () => vaultCall('/local-ai-folders');
export const setVaultLocalAiFolder = (folder, on) => vaultCall('/local-ai-folders', 'POST', { folder, on });
export const rewriteVaultLocalAiFolders = () => vaultCall('/local-ai-folders', 'POST', { rewrite: true });
export const getVaultLocalAiSetup = () => vaultCall('/local-ai');
export const getVaultStarterTemplates = () => vaultCall('/starter-templates');
export const previewVaultStarterTemplate = (id) =>
  vaultCall(`/starter-templates/preview?id=${encodeURIComponent(id)}`);
export const importVaultStarterTemplates = (ids, targetFolder = '') =>
  vaultCall('/starter-templates/import', 'POST', { ids, targetFolder }, 60000);
export const getVaultDiskPath = (path) => vaultCall(`/disk-path?${vq(path)}`);

// Built-in CourtListener connector: status/save never contact the provider.
export const getCourtListener = () => request({ url: '/api/connectors/courtlistener', logBody: false, accountPrompt: false })
export const saveCourtListener = (data, scopeToken) => request({ url: '/api/connectors/courtlistener', method: 'PUT', data, header: { 'X-MCP-Scope': scopeToken }, logBody: false, accountPrompt: false })
export const testCourtListener = (scopeToken) => request({ url: '/api/connectors/courtlistener/test', method: 'POST', header: { 'X-MCP-Scope': scopeToken }, logBody: false, accountPrompt: false, timeout: 60000 })

// ---- Tamper-Evident Matter Archive Export & Verification (dev-board#2566) ----

export function getMatterArchiveSigningStatus(projectId) {
  return request({
    url: `/api/projects/${projectId}/archive/signing-status`,
    method: 'GET',
  });
}

export function generateMatterArchiveSigningKey(projectId, overwrite = false) {
  return request({
    url: `/api/projects/${projectId}/archive/signing-key/generate?overwrite=${overwrite ? 'true' : 'false'}`,
    method: 'POST',
  });
}

export async function exportMatterArchive(projectId, { sign } = {}) {
  const baseUrl = getApiBaseUrl().replace(/\/$/, '');
  const query = typeof sign === 'boolean' ? `?sign=${sign ? 'true' : 'false'}` : '';
  const url = `${baseUrl}/api/projects/${projectId}/archive/export${query}`;
  const resp = await fetch(url, {
    method: 'POST',
    headers: getAuthHeaders() || {},
  });
  const contentType = resp.headers.get('content-type') || '';
  if (!resp.ok || contentType.includes('application/json')) {
    const down = await noteResponse(url, resp, 'POST');
    if (down) throw down;
    let msg = t('version.archiveExportFailed');
    try {
      const json = await resp.json();
      if (json && json.message) msg = json.message;
    } catch {
      // ignore non-JSON error
    }
    throw new Error(msg);
  }
  const blob = await resp.blob();
  const suggested = resp.headers.get('x-suggested-filename') || '';
  const disposition = resp.headers.get('content-disposition') || '';
  let fileName = suggested;
  if (!fileName) {
    const utf8Match = /filename\*=UTF-8''([^;]+)/i.exec(disposition);
    const plainMatch = /filename="([^"]+)"/i.exec(disposition);
    if (utf8Match) fileName = decodeURIComponent(utf8Match[1]);
    else if (plainMatch) fileName = plainMatch[1];
  }
  return {
    blob,
    fileName: fileName || `matter-${projectId}-archive.zip`,
    manifestDigest: resp.headers.get('x-awd-manifest-digest') || '',
    signed: resp.headers.get('x-awd-archive-signed') === 'true',
    keyId: resp.headers.get('x-awd-archive-key-id') || '',
    fileCount: Number(resp.headers.get('x-awd-archive-file-count') || 0),
  };
}

export async function verifyMatterArchive(file, { projectId = null, publicKeyPem = '' } = {}) {
  const baseUrl = getApiBaseUrl().replace(/\/$/, '');
  const endpoint = projectId != null
    ? `${baseUrl}/api/projects/${projectId}/archive/verify`
    : `${baseUrl}/api/archive/verify`;
  const form = new FormData();
  form.append('file', file, file.name || 'archive.zip');
  if (publicKeyPem && publicKeyPem.trim()) {
    form.append('publicKeyPem', publicKeyPem.trim());
  }
  // multipart 边界由浏览器生成，带上 JSON 的 Content-Type 后端解析不了文件。
  const headers = { ...getAuthHeaders() };
  delete headers['Content-Type'];
  const resp = await fetch(endpoint, {
    method: 'POST',
    headers,
    body: form,
  });
  const down = await noteResponse(endpoint, resp);
  if (down) throw down;
  let payload = null;
  try {
    payload = await resp.json();
  } catch {
    throw new Error(t('common.parseResponseFailed'));
  }
  if (!resp.ok || !payload || payload.code !== 0) {
    throw new Error((payload && payload.message) || t('version.archiveVerifyFailed'));
  }
  return payload.data;
}
