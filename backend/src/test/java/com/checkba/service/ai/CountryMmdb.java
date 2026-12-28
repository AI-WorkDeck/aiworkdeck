// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test helper: writes a tiny IPv4 country file (mmdb, 24-bit records) in the layout of DB-IP "IP to Country Lite". Invented data on
 * documentation addresses. The same file as the website's {@code scripts/fixtures/mmdb-country-fixture.ts}.
 */
public final class CountryMmdb {
    private CountryMmdb() {}

    /** First three address parts → country. Anything else is not in the file. */
    private static final Map<String, String> BLOCKS = new LinkedHashMap<>(Map.of("198.51.100", "US", "203.0.113", "CN", "192.0.2", "HK",
            "100.64.0", "MO", "100.64.1", "JP", "100.64.2", "RU", "100.64.3", "ZZ"));

    public static String ip(String country) {
        return BLOCKS.entrySet().stream().filter(e -> e.getValue().equals(country)).findFirst().map(e -> e.getKey() + ".7").orElse("100.64.200.9");
    }

    public static Path write(Path file, Instant built) throws Exception { return write(file, built, BLOCKS); }

    public static Path write(Path file, Instant built, Map<String, String> blocks) throws Exception {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        List<int[]> tree = new ArrayList<>(List.of(new int[]{0, 0})); // 0 = nothing, >0 = node, <0 = -(data offset) - 1
        for (var block : blocks.entrySet()) {
            int offset = data.size();
            data.write(encode(Map.of("country", Map.of("iso_code", block.getValue()))));
            int address = 0;
            for (String part : block.getKey().split("\\.")) address = address << 8 | Integer.parseInt(part);
            int node = 0;
            for (int bit = 23; bit >= 0; bit--) {
                int side = address >> bit & 1;
                if (bit == 0) tree.get(node)[side] = -offset - 1;
                else {
                    if (tree.get(node)[side] == 0) { tree.add(new int[]{0, 0}); tree.get(node)[side] = tree.size() - 1; }
                    node = tree.get(node)[side];
                }
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int[] node : tree) for (int child : node) {
            int value = child == 0 ? tree.size() : child > 0 ? child : tree.size() + 16 - child - 1;
            out.write(value >> 16); out.write(value >> 8); out.write(value);
        }
        out.write(new byte[16]);
        out.write(data.toByteArray());
        out.write(new byte[]{(byte) 0xAB, (byte) 0xCD, (byte) 0xEF});
        out.write("MaxMind.com".getBytes(StandardCharsets.US_ASCII));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("node_count", (long) tree.size());
        meta.put("record_size", 24);
        meta.put("ip_version", 4);
        meta.put("database_type", "DBIP-Country-Lite");
        meta.put("languages", List.of("en"));
        meta.put("binary_format_major_version", 2);
        meta.put("binary_format_minor_version", 0);
        meta.put("build_epoch", BigInteger.valueOf(built.getEpochSecond()));
        meta.put("description", Map.of("en", "test"));
        out.write(encode(meta));
        return Files.write(file, out.toByteArray());
    }

    /** Integer = uint16, Long = uint32, BigInteger = uint64. */
    private static byte[] encode(Object value) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (value instanceof String s) {
            byte[] text = s.getBytes(StandardCharsets.UTF_8);
            out.write(2 << 5 | text.length);
            out.write(text);
        } else if (value instanceof Map<?, ?> map) {
            out.write(7 << 5 | map.size());
            for (var e : map.entrySet()) { out.write(encode(e.getKey())); out.write(encode(e.getValue())); }
        } else if (value instanceof List<?> list) {
            out.write(list.size());
            out.write(11 - 7);
            for (Object e : list) out.write(encode(e));
        } else {
            BigInteger number = new BigInteger(value.toString());
            byte[] bytes = number.signum() == 0 ? new byte[0] : number.toByteArray();
            if (bytes.length > 0 && bytes[0] == 0) bytes = java.util.Arrays.copyOfRange(bytes, 1, bytes.length);
            int type = value instanceof Integer ? 5 : value instanceof Long ? 6 : 9;
            if (type <= 7) out.write(type << 5 | bytes.length);
            else { out.write(bytes.length); out.write(type - 7); }
            out.write(bytes);
        }
        return out.toByteArray();
    }
}
