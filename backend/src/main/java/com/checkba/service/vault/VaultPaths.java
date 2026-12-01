// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * vault 内相对路径的唯一入口：调用方给的字符串一律经这里变成磁盘路径。
 *
 * <ul>
 *   <li>只接受 / 分隔的相对路径；绝对路径、反斜杠、NUL、空段、{@code .}/{@code ..} 一律拒绝；</li>
 *   <li>任何一段以 {@code .} 开头都拒绝——{@code .obsidian/}（Obsidian 的配置，绝不写）、
 *       {@code .trash/}（删除目的地）、{@code .git/} 都不经 API 读写；</li>
 *   <li>从根往下逐段检查，路径上任何一段是符号链接就拒绝（防止经链接逃出 vault）；</li>
 *   <li>最深的已存在祖先取 realpath 后仍须位于根的 realpath 之下。</li>
 * </ul>
 * 根本身可以是符号链接（用户指向 iCloud/网盘里的文件夹很常见），所以比较一律以根的 realpath 为准。
 */
public final class VaultPaths {

    private VaultPaths() {}

    /** 路径不合法或越界。消息只用于日志，前端按 code 显示本地化文案。 */
    public static final class InvalidPathException extends IllegalArgumentException {
        public InvalidPathException(String message) {
            super(message);
        }
    }

    /**
     * 把 vault 相对路径解析成 rootReal 之下的绝对路径。
     *
     * @param rootReal 已取过 realpath 的 vault 根
     * @param rel      相对路径；allowRoot 时 null/空表示根本身
     */
    public static Path resolve(Path rootReal, String rel, boolean allowRoot) {
        String r = rel == null ? "" : rel;
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        if (r.isEmpty()) {
            if (allowRoot) return rootReal;
            throw new InvalidPathException("empty path");
        }
        if (r.indexOf('\0') >= 0 || r.indexOf('\\') >= 0) throw new InvalidPathException("bad character");
        if (r.startsWith("/") || r.matches("^[A-Za-z]:.*")) throw new InvalidPathException("absolute path");
        for (String seg : r.split("/", -1)) {
            if (seg.isEmpty() || seg.startsWith(".")) throw new InvalidPathException("bad segment");
        }
        Path p = rootReal.resolve(r).normalize();
        if (!p.startsWith(rootReal) || p.equals(rootReal)) throw new InvalidPathException("outside vault");

        Path cur = rootReal;
        Path deepestExisting = rootReal;
        for (Path seg : rootReal.relativize(p)) {
            cur = cur.resolve(seg);
            if (Files.isSymbolicLink(cur)) throw new InvalidPathException("symlink in path");
            if (!Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) break;
            deepestExisting = cur;
        }
        try {
            if (!deepestExisting.toRealPath().startsWith(rootReal)) throw new InvalidPathException("outside vault");
        } catch (IOException e) {
            throw new InvalidPathException("unreadable path");
        }
        return p;
    }

    /** API 传进来的相对路径统一成 NFC，与索引键一致。 */
    public static String nfc(String rel) {
        return rel == null ? null : java.text.Normalizer.normalize(rel, java.text.Normalizer.Form.NFC);
    }

    /** 磁盘路径 → vault 相对路径（/ 分隔）；不在根下或含隐藏段返回 null。 */
    public static String relativize(Path rootReal, Path abs) {
        if (abs == null) return null;
        Path n = abs.normalize();
        if (!n.startsWith(rootReal) || n.equals(rootReal)) return null;
        StringBuilder sb = new StringBuilder();
        for (Path seg : rootReal.relativize(n)) {
            String s = seg.toString();
            if (s.startsWith(".")) return null;
            if (sb.length() > 0) sb.append('/');
            sb.append(s);
        }
        // macOS 上别的程序可能用 NFD 写文件名（é = e + ◌́）；索引键一律 NFC，链接 [[é]] 才对得上
        return java.text.Normalizer.normalize(sb.toString(), java.text.Normalizer.Form.NFC);
    }

    /** Obsidian 链接里有特殊含义、不能出现在文件名里的字符（# 标题、^ 块、[ ] 链接、| 别名）。 */
    static final String LINK_BREAKING = "#^[]|";

    /** 文件/文件夹名是否合法：非空、不以 . 开头、不含 / \ 控制字符与会打断 [[链接]] 的字符。 */
    public static boolean isValidName(String name) {
        if (name == null || name.isBlank() || name.startsWith(".") || name.length() > 200) return false;
        for (char c : name.toCharArray()) {
            if (c == '/' || c == '\\' || c < 0x20 || LINK_BREAKING.indexOf(c) >= 0) return false;
        }
        return true;
    }

    /** 团队名做文件夹名：去掉各平台不允许的字符，首尾空格/点去掉，空了用 fallback。 */
    public static String folderName(String name, String fallback) {
        String s = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|#^\\[\\]\\p{Cntrl}]", " ")
                .replaceAll("\\s+", " ").trim();
        s = s.replaceAll("^[.\\s]+|[.\\s]+$", "");
        if (s.length() > 80) s = s.substring(0, 80).trim();
        return s.isEmpty() ? fallback : s;
    }
}
