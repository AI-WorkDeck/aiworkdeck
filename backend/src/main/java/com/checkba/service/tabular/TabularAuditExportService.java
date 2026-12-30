// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.tabular;

import com.checkba.repository.TabularAuditEventRepository;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginProjectGate;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Keyset pagination includes archived tables and never depends on surviving document entries. */
@Service
public class TabularAuditExportService {
    public static final List<String> FIELDS = List.of("id", "projectId", "tableId", "fileId", "columnId", "eventType",
            "actorType", "actorUserId", "actorName", "modelName", "createdAt", "sourceVersion", "batchId",
            "oldValue", "newValue", "detail", "archivedAt", "archivedBy");
    private final TabularAuditEventRepository events;
    private final PluginProjectGate gate;
    private final ObjectMapper json;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;
    public TabularAuditExportService(TabularAuditEventRepository events, PluginProjectGate gate, ObjectMapper json) {
        this.events = events; this.gate = gate; this.json = json;
    }

    public Map<String, Object> page(String pluginId, Long projectId, Long userId, String tableId,
            Long fileId, String columnId, Integer size, String after) {
        gate.require(pluginId, projectId, userId, false);
        if (after != null && !after.matches("[0-9A-Z]{26}"))
            throw PluginBridgeException.invalid(TabularText.get("invalid"));
        int limit = size == null ? 100 : Math.max(1, Math.min(500, size));
        var rows = events.pageTimeline(pluginId, projectId, tableId, fileId, columnId, after, PageRequest.of(0, limit + 1));
        boolean more = rows.size() > limit;
        var visible = more ? rows.subList(0, limit) : rows;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("events", visible.stream().map(e -> TabularCollabService.auditView(e, accountNames)).toList());
        result.put("next", more ? visible.get(visible.size() - 1).getId() : null);
        return result;
    }

    /** Constant page memory, quoted CSV values (including formula protection), or lossless JSON. */
    public void write(String pluginId, Long projectId, Long userId, String tableId, String format, OutputStream output) throws IOException {
        Writer writer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        boolean csv = "csv".equals(format);
        if (csv) writer.write(String.join(",", FIELDS) + "\r\n"); else writer.write("[");
        String after = null;
        boolean first = true;
        do {
            Map<String, Object> page = page(pluginId, projectId, userId, tableId, null, null, 500, after);
            @SuppressWarnings("unchecked") var rows = (List<Map<String, Object>>) page.get("events");
            for (var row : rows) {
                if (csv) {
                    List<String> values = new ArrayList<>();
                    for (String field : FIELDS) {
                        Object value = row.get(field);
                        values.add(csv(value instanceof Map<?, ?> || value instanceof List<?> ? json.writeValueAsString(value) : Objects.toString(value, "")));
                    }
                    writer.write(String.join(",", values) + "\r\n");
                } else {
                    if (!first) writer.write(",");
                    writer.write(json.writeValueAsString(row));
                }
                first = false;
            }
            after = (String) page.get("next");
            writer.flush();
        } while (after != null);
        if (!csv) writer.write("]");
        writer.flush();
    }

    static String csv(String value) {
        // Spreadsheet applications may treat quoted values as formulas too.
        String checked = value.stripLeading();
        if (!checked.isEmpty() && "=+-@".indexOf(checked.charAt(0)) >= 0) value = "'" + value;
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
