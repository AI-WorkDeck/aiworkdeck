// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { defineConfig } from "vite";
import uni from "@dcloudio/vite-plugin-uni";
import brand from "../brand/tools/vite-plugin-brand.mjs";
import { browserSafeChunks } from "./scripts/browser-safe-chunks.mjs";
import { uniInputSync } from "./scripts/uni-input-sync.mjs";
import { noFrameworkEgress } from "./scripts/no-framework-egress.mjs";
import { localMonaco } from "./scripts/local-monaco.mjs";
import { vueSharedGate } from "./scripts/vue-shared-gate.mjs";
import { isQuickstartActive, quickstartEditorPlugin } from "./scripts/quickstart-editor-plugin.mjs";
// https://vitejs.dev/config/
const quickstartActive = isQuickstartActive(process.env);
const editorPlugin = quickstartEditorPlugin(process.env);
// @dcloudio/vite-plugin-uni sets process.env.VITE_ROOT_DIR to the local checkout path; strip it from
// Vite's client-side config.env so build-machine paths (e.g. a Windows checkout folder) are never
// serialized into production bundles.
const stripBuildRootEnv = {
    name: "awd-strip-vite-root-dir",
    configResolved(config) {
        if (config.env && "VITE_ROOT_DIR" in config.env) {
            delete config.env.VITE_ROOT_DIR;
        }
    },
};
export default defineConfig({
    // uniInputSync：输入框 v-model 同步回写，修「点按钮时只剩第一个字」（UI-INPUT1）
    plugins: [stripBuildRootEnv, brand({ assets: { "static/iconmark_v2.png": "logo.mark", "static/logo_full_v2.png": "logo.lockup" } }),
        uniInputSync(), uni(), noFrameworkEgress(), localMonaco(), browserSafeChunks(), vueSharedGate(), ...(editorPlugin ? [editorPlugin] : [])],
    resolve: {
        alias: {
            "punycode.js": "punycode",
        }
    },
    base: "./",
    server: {
        host: quickstartActive ? "127.0.0.1" : "0.0.0.0", // quickstart 同源代理仅监听本机回环；常规开发保持既有配置
        port: 5173,
        strictPort: quickstartActive, // quickstart 下固定端口，避免静默漂移；常规开发保持既有行为
        open: false, // 不自动打开浏览器
        cors: quickstartActive ? false : true, // quickstart 关闭 Vite 宽泛 CORS，由同源代理严格拦截跨站请求
        hmr: {
            overlay: true, // 显示错误覆盖层
        },
    },
    // 配置静态资源
    publicDir: "static",
    build: {
        rollupOptions: {
            output: {
                // dev-board#2141: a lazily loaded locale is one chunk (not one per namespace), so switching
                // language is one request. zh-CN / en-US stay in the main bundle (fallback chain).
                manualChunks(id) {
                    const m = id.match(/\/src\/locales\/([a-z]{2}-[A-Z]{2})\//);
                    if (m && m[1] !== "zh-CN" && m[1] !== "en-US") return `locale-${m[1]}`;
                    return undefined;
                },
            },
        },
    },
});
