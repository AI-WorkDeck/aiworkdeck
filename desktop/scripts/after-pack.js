// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// electron-builder 的 afterPack 钩子（安装包瘦身 dev-board#528）。
//
// ── 为什么需要它 ──
// package.json 的 `electronLanguages` 在 mac 上**只裁**
// `Contents/Resources/*.lproj`——那批目录里除了 InfoPlist.strings 什么都没有，
// 删掉几乎不省体积（但它们决定 macOS 给应用定的语言，mac 段必须按目录名写
// 写全 20 种界面语言，见 tests/mac-lproj-locale.test.js，BUG-28、dev-board#2202）。真正的语言包在
// `Contents/Frameworks/Electron Framework.framework/Versions/A/Resources/*.lproj`
// 里（每个 lproj 一份 locale.pak），Electron 30.5.1 上是 55 个、合计约 37 MB，
// electron-builder 的 electronLanguages 完全不碰它。
// 所以这一刀只能自己补。
//
// ── 为什么放在 afterPack ──
// app-builder-lib 24.13.3 的 `out/platformPackager.js` 里，
// 第 232 行 `await this.info.afterPack(packContext)` 早于
// 第 239 行 `await this.doSignAfterPack(...)`；mac 的 universal 分支同理，
// `out/macPackager.js` 第 125 行 afterPack、第 126 行 doSignAfterPack。
// 也就是钩子跑完才签名，删文件不会破坏 code signature。
// **升级 electron-builder 后要回头核这两处的先后**——若签名跑到前面，
// 这个钩子会把签好的 framework 改脏，Gatekeeper 直接判无效。
//
// 只在 darwin 上动手：Windows 的语言包是 `locales/*.pak` 平铺在 resources 旁边，
// electron-builder 的 electronLanguages 已经裁得掉，不需要这一刀。

const fs = require('fs');
const path = require('path');

/**
 * 保留的语言目录 = mac.electronLanguages（20 种界面语言，20 份合计约 2.7 MB）：两处必须一致，
 * 否则应用认得系统语言、Chromium 自带界面（PDF 查看器菜单）却没有对应的语言包。
 * Base.lproj 当前 Electron 版本里没有，留着是防它哪天回来。
 */
const KEEP_LPROJ = [...require('../package.json').build.mac.electronLanguages.map((l) => `${l}.lproj`), 'Base.lproj'];

const FRAMEWORK_RESOURCES = path.join(
    'Contents',
    'Frameworks',
    'Electron Framework.framework',
    'Versions',
    'A',
    'Resources',
);

/** 递归求一个目录的字节数（lproj 里目前只有 locale.pak，但不假设）。 */
function dirBytes(dir) {
    let total = 0;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) total += dirBytes(full);
        else if (entry.isFile()) total += fs.statSync(full).size;
    }
    return total;
}

/**
 * 删掉 resourcesDir 下 keep 之外的所有 *.lproj。
 *
 * @param {string} resourcesDir Electron Framework 的 Versions/A/Resources 目录
 * @param {string[]} keep 要保留的目录名（形如 'en.lproj'）
 * @returns {{ removed: string[], keptCount: number, bytes: number }}
 *          removed = 被删掉的目录名，keptCount = 保留下来的 lproj 个数，
 *          bytes = 删掉的字节数
 *
 * 目录不存在直接抛：这一步默默 no-op 的话，Electron 改了布局也没人知道，
 * 37 MB 的回归会一路混进发版包（这类"只做不断言"的步骤在本仓栽过）。
 */
function pruneFrameworkLocales(resourcesDir, keep = KEEP_LPROJ) {
    if (!fs.existsSync(resourcesDir)) {
        throw new Error(`Electron Framework Resources not found: ${resourcesDir}`);
    }
    const keepSet = new Set(keep);
    const removed = [];
    let keptCount = 0;
    let bytes = 0;

    for (const name of fs.readdirSync(resourcesDir)) {
        if (!name.endsWith('.lproj')) continue;
        if (keepSet.has(name)) {
            keptCount++;
            continue;
        }
        const full = path.join(resourcesDir, name);
        bytes += dirBytes(full);
        fs.rmSync(full, { recursive: true, force: true });
        removed.push(name);
    }
    return { removed, keptCount, bytes };
}

// jlink emits some legal notices as 0444. Squirrel.Mac removes quarantine
// before taking ownership; removexattr returns EACCES for these read-only files
// even when they belong to the installing user (dev-board#1368).
// Normalize only regular legal files before the enclosing app is signed.
function makeJreLegalFilesOwnerWritable(dir) {
    let changed = 0;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, entry.name);
        if (entry.isDirectory()) changed += makeJreLegalFilesOwnerWritable(full);
        else if (entry.isFile()) {
            const mode = fs.statSync(full).mode & 0o7777;
            if (!(mode & 0o200)) {
                fs.chmodSync(full, mode | 0o200);
                changed++;
            }
        }
    }
    return changed;
}

// electron-builder Arch enum (builder-util): only the values we package.
const ARCH_NAMES = { 1: 'x64', 3: 'arm64' };

/**
 * Backend CDS archive (POLISH D21, see backend-cds.js). It runs the bundled JVM, so it
 * only works when packaging for this machine's platform and arch; cross builds skip it
 * (the app then starts without the archive, as before). Runs here because afterPack
 * sees the final files: the archive records jar size + mtime, and nothing after this
 * hook rewrites the jars (mac signing only adds CodeResources).
 */
async function buildCdsForPackage(context, resourcesDir, build = require('./backend-cds').buildBackendCds) {
    const arch = ARCH_NAMES[context.arch];
    if (context.electronPlatformName !== process.platform || arch !== process.arch) {
        console.log(`  • backend CDS archive  skipped (cross build ${context.electronPlatformName}-${arch} on ${process.platform}-${process.arch})`);
        return null;
    }
    if (!fs.existsSync(path.join(resourcesDir, 'backend', 'lib')) || !fs.existsSync(path.join(resourcesDir, 'jre'))) {
        console.log('  • backend CDS archive  skipped (no bundled backend/jre)');
        return null;
    }
    return build(resourcesDir);
}

/**
 * The plugins this edition leaves out are removed before signing, both the bundled plugin (official-plugins/<id>)
 * and the skill of the same id (skills/<id>): the brand's features.excludePlugins, and for the clean profile
 * (dev-board#1941) legal/licence-policy.json profiles.clean.excludePlugins. Both are read from the packaged
 * brand.json, the file the app itself reads.
 */
function pruneExcludedPlugins(resourcesDir, cleanPlugins = require('../../legal/licence-policy.json').profiles.clean.excludePlugins) {
    const { features } = JSON.parse(fs.readFileSync(path.join(resourcesDir, 'brand.json'), 'utf8'));
    const excluded = [...new Set([...(features.buildProfile === 'clean' ? cleanPlugins : []), ...(features.excludePlugins || [])])];
    if (!excluded.length) return [];
    const removed = [];
    for (const folder of ['official-plugins', 'skills']) {
        const root = path.join(resourcesDir, folder);
        if (!fs.existsSync(root)) throw new Error(`bundled ${folder} not found: ${root}`);
        for (const id of excluded) {
            const dir = path.join(root, id);
            if (!fs.existsSync(dir)) continue;
            fs.rmSync(dir, { recursive: true, force: true });
            removed.push(`${folder}/${id}`);
            if (fs.existsSync(dir)) throw new Error(`build still bundles ${folder}/${id}`);
        }
    }
    console.log(`  • removed ${removed.join(', ') || '(nothing present)'}`);
    return removed;
}

/** electron-builder afterPack 钩子。 */
module.exports = async (context) => {
    const frontendResources = context.electronPlatformName === 'darwin'
        ? path.join(context.appOutDir, `${context.packager.appInfo.productFilename}.app`, 'Contents', 'Resources')
        : path.join(context.appOutDir, 'resources');
    require('../../frontend/scripts/check-vue-shared.cjs').checkVueSharedDist(
        path.join(frontendResources, 'frontend', 'dist', 'build', 'h5'));
    if (context.electronPlatformName !== 'darwin') {
        pruneExcludedPlugins(path.join(context.appOutDir, 'resources'));
        // The ARM64 shell pass throws its resources away; the x64 pass carries both architectures.
        if (context.electronPlatformName === 'win32' && process.platform === 'win32' && ARCH_NAMES[context.arch] === 'x64') {
            await require('./build-windows-power').buildWindowsPower(path.join(context.appOutDir, 'resources'),
                { sign: (file) => context.packager.signIf(file) });
        }
        await buildCdsForPackage(context, path.join(context.appOutDir, 'resources'));
        return;
    }

    const appDir = path.join(context.appOutDir, `${context.packager.appInfo.productFilename}.app`);
    pruneExcludedPlugins(path.join(appDir, 'Contents', 'Resources'));
    const writable = makeJreLegalFilesOwnerWritable(path.join(appDir, 'Contents/Resources/jre/legal'));
    console.log(`  • prepare JRE legal permissions  ownerWritable=${writable}`);
    const resourcesDir = path.join(
        appDir,
        FRAMEWORK_RESOURCES,
    );
    const { removed, keptCount, bytes } = pruneFrameworkLocales(resourcesDir, KEEP_LPROJ);
    console.log(
        `  • prune framework locales  removed=${removed.length} kept=${keptCount} ` +
            `freed=${(bytes / 1024 / 1024).toFixed(1)} MB`,
    );
    await buildCdsForPackage(context, path.join(appDir, 'Contents', 'Resources'));
};

module.exports.pruneFrameworkLocales = pruneFrameworkLocales;
module.exports.KEEP_LPROJ = KEEP_LPROJ;
module.exports.buildCdsForPackage = buildCdsForPackage;
module.exports.pruneExcludedPlugins = pruneExcludedPlugins;
