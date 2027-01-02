// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import {
	createSSRApp
} from "vue";
import App from "./App.vue";
import EditorNoticeRow from "./components/EditorNoticeRow.vue";
import OfficeRecoveryBar from "./components/OfficeRecoveryBar.vue";
import PendingRevisionBar from "./components/PendingRevisionBar.vue";
import AssignmentDraftBar from "./components/assignments/AssignmentDraftBar.vue";
import AwdEmptyState from "./components/AwdEmptyState.vue";
import AwdInlineError from "./components/AwdInlineError.vue";
import AwdLoadingBlock from "./components/AwdLoadingBlock.vue";
import { recordFrontendError } from "./utils/errorBuffer.js";
import { i18n, initialLocaleReady } from "./i18n/index.js";
import { isClientPortalBuild, capturePortalCode, portalRoute } from "./utils/clientPortal.js";
import { codeFromHash } from "./utils/memberLookup.js";

// 客户门户构建（dev-board#1050）：路由起来之前先把 #code= 取走并清掉，见 utils/clientPortal.js
if (isClientPortalBuild()) capturePortalCode(null, codeFromHash);
import { vAwdModal } from "./utils/modalEscape.js";
import { vAwdOutside } from "./utils/outsidePress.js";
import { vGlassThrough } from "./utils/glassThrough.js";
// #ifdef H5
import { installUniDialogBridge } from "./utils/dialog.js";
import { installUniToastBridge } from "./utils/toast.js";
// #endif

export function createApp() {
	const app = createSSRApp(App);
	// i18n（EN 版）：locale 由 utils/appLanguage.js 决定；语言切换走整页 reload
	app.use(i18n);
	// dev-board#2141: 18 locales are lazy chunks; hold the first mount until the saved one is in (capped), so the
	// first screen never flashes the fallback language. uni's H5 entry calls mount() and ignores its return value.
	const mountNow = app.mount.bind(app);
	const localeReady = initialLocaleReady();
	app.mount = (...args) => { localeReady.then(() => mountNow(...args)); };
	// 工具栏与文档之间高度固定的一行，编辑器上方的提示条都在它里面（LibreOfficeEditor 模板内使用）
	app.component("EditorNoticeRow", EditorNoticeRow);
	// 编辑器顶栏的外部修订待审条（LibreOfficeEditor 模板内使用）
	app.component("PendingRevisionBar", PendingRevisionBar);
	app.component("OfficeRecoveryBar", OfficeRecoveryBar);
	// 交办待处理草稿的文档内决定条（Round-5 P1 #4c；LibreOfficeEditor 模板内使用）
	app.component("AssignmentDraftBar", AssignmentDraftBar);
	// X-S1：统一的空 / 错误 / 加载态，全局注册，列表与面板直接用
	app.component("AwdEmptyState", AwdEmptyState);
	app.component("AwdInlineError", AwdInlineError);
	app.component("AwdLoadingBlock", AwdLoadingBlock);
	// 自绘弹窗：Esc 关闭最上层、关闭后焦点回到打开它的元素（dev-board#2154，见 utils/modalEscape.js）。
	// 单独 createApp 挂载的弹窗（requireAccount / feedbackWidget / permissionOnboarding）各自也注册一遍。
	app.directive("awd-modal", vAwdModal);
	app.directive("awd-outside", vAwdOutside); // 「点外面就关」的透明遮罩都挂它（dev-board#3203）
	app.directive("glass-through", vGlassThrough);
	// #ifdef H5
	// uni.showModal / uni.showActionSheet 转发到应用内对话框 AwdDialog（dev-board#849）：
	// uni-h5 自带的弹窗缺省按钮是写死的英文 OK/Cancel、字体掉到衬线字。
	// 走拦截器而不是改写属性，理由见 utils/dialog.js 顶部注释。小程序端不接管。
	installUniDialogBridge();
	// uni.showToast / hideToast / showLoading / hideLoading 转发到统一 toast 体系
	// AwdToast（dev-board#891）：三种语义一套视觉、多条纵向堆叠不互相覆盖。
	// 同样走拦截器，理由见 utils/toast.js 顶部注释。
	installUniToastBridge();
	// #endif
	// 客户门户构建：门户包里只有门户 / 项目列表 / 工作台三页，其余硬编码跳转一律改写回门户
	if (isClientPortalBuild()) {
		["navigateTo", "redirectTo", "reLaunch"].forEach((t) => {
			uni.addInterceptor(t, {
				invoke(args) {
					if (args && args.url) args.url = portalRoute(args.url);
					return true;
				},
			});
		});
	}
	
	// 全局错误处理：捕获未处理的 Promise rejection
	if (typeof window !== 'undefined') {
		window.addEventListener('unhandledrejection', (event) => {
			// 只记录真正的错误，忽略一些已知的、不影响功能的错误
			const error = event.reason
			const errorMsg = error?.message || error?.msg || String(error)
			
			// 过滤掉一些已知的、不影响功能的错误
			const ignoredPatterns = [
				'ResizeObserver loop',  // 浏览器已知问题，不影响功能
				'Non-Error promise rejection',  // 某些库的已知问题
			]
			
			const shouldIgnore = ignoredPatterns.some(pattern => 
				errorMsg.includes(pattern)
			)
			
			if (!shouldIgnore) {
				console.error('未处理的 Promise rejection:', {
					reason: error,
					message: errorMsg,
					stack: error?.stack
				})
				// 同时记进环形缓冲，供反馈浮窗附带「最近的报错」——
				// 用户点开反馈时早已离这声报错几十秒，控制台里没人会去翻
				recordFrontendError({ kind: 'unhandledrejection', message: errorMsg, stack: error?.stack })
				// 阻止默认行为（在控制台显示），但我们已经记录了
				// event.preventDefault()
			}
		})
		
		// 全局错误处理：捕获运行时错误
		window.addEventListener('error', (event) => {
			// 过滤掉一些已知的、不影响功能的错误
			const errorMsg = event.message || ''
			const ignoredPatterns = [
				'ResizeObserver loop',
				'Script error',  // 跨域脚本错误，无法获取详细信息
			]
			
			const shouldIgnore = ignoredPatterns.some(pattern => 
				errorMsg.includes(pattern)
			)
			
			if (!shouldIgnore) {
				console.error('全局错误:', {
					message: event.message,
					filename: event.filename,
					lineno: event.lineno,
					colno: event.colno,
					error: event.error
				})
				recordFrontendError({
					kind: 'error',
					message: errorMsg,
					source: (event.filename || '') + ':' + event.lineno + ':' + event.colno,
					stack: event.error?.stack
				})
			}
		})
	}
	
	return {
		app,
	};
}
