// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.plugin;

import com.checkba.model.entity.PluginDoc;
import com.checkba.model.entity.PluginDocEntry;
import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.PluginDocRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LangText;
import com.checkba.service.evidence.Ulid;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * 插件文档库（dev-board#2506，PLUGIN_SPEC §8.4 docs.*）：插件按项目存成套的工作底稿（如审阅表），
 * 存在宿主数据库里，团队成员按项目权限共享，取代 64 KB 的本机 KV。
 *
 * <p>每条条目带自己的版本号：{@code ifVersions} 对不上时整批不写、回 {@code conflicts}（谁改的、现在的值），
 * 不同条目互不冲突。一次 patch 要么全写要么全不写。配额对第三方插件同样适用。
 */
@Service
public class PluginDocService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    public static final int MAX_DOCS_PER_PROJECT = 50;
    public static final int MAX_ENTRIES_PER_DOC = 120_000;
    public static final long MAX_CHARS_PER_DOC = 32_000_000L;
    public static final long MAX_CHARS_PER_PROJECT = 128_000_000L;
    public static final int MAX_PATCH_ENTRIES = 500;
    public static final long MAX_PATCH_CHARS = 1_000_000L;
    /** 单值上限：MySQL TEXT 64 KB ÷ 中文 3 字节，留余量。 */
    public static final int MAX_VALUE_CHARS = 16_000;
    public static final int MAX_GET_LIMIT = 2_000;
    public static final int DEFAULT_GET_LIMIT = 500;
    /** 一页回给插件的值总量（postMessage 一次别太大）。 */
    static final long PAGE_CHARS = 1_000_000L;
    static final Pattern KEY = Pattern.compile("[A-Za-z0-9:._-]{1,160}");
    static final Pattern KIND = Pattern.compile("[A-Za-z0-9._-]{1,32}");
    static final Pattern DOC_ID = Pattern.compile("[0-9A-Za-z]{1,64}");
    static final int MAX_NAME = 120;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PluginDocRepository docs;
    private final PluginDocEntryRepository entries;
    private final UserRepository users;
    private final TransactionTemplate tx;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    /** 删表时一并删运行与结果及协作/分享记录（监听器按需延迟获取，避免与调用方循环依赖）。 */
    private final List<TableDeletionListener> deletionListeners = new ArrayList<>();
    private ObjectProvider<TableDeletionListener> deletionListenerProvider;

    public interface TableDeletionListener {
        void onTableDeleted(String pluginId, Long projectId, String tableRef);
        default void onTableDeleted(String pluginId, Long projectId, String tableRef, Long actorUserId) {
            onTableDeleted(pluginId, projectId, tableRef);
        }
    }

    public PluginDocService(PluginDocRepository docs, PluginDocEntryRepository entries, UserRepository users,
                            PlatformTransactionManager txManager) {
        this.docs = docs;
        this.entries = entries;
        this.users = users;
        this.tx = new TransactionTemplate(txManager);
    }

    public void setDeletionListener(TableDeletionListener listener) {
        this.deletionListeners.clear();
        if (listener != null) this.deletionListeners.add(listener);
    }

    public void setDeletionListeners(List<TableDeletionListener> listeners) {
        this.deletionListeners.clear();
        if (listeners != null) this.deletionListeners.addAll(listeners);
    }

    @Autowired(required = false)
    public void setDeletionListenerProvider(ObjectProvider<TableDeletionListener> provider) {
        this.deletionListenerProvider = provider;
    }

    private com.checkba.service.ProjectPresence presence;

    @Autowired(required = false)
    public void setPresence(com.checkba.service.ProjectPresence presence) {
        this.presence = presence;
    }

    /** 案卷锁内执行 body；案卷已删按「项目不存在」报，什么都不写（dev-board#3032）。 */
    private <T> T inCase(Long projectId, Supplier<T> body) {
        return tx.execute(status -> {
            if (presence != null && !presence.lock(projectId)) {
                throw PluginBridgeException.notFound(LangText.of("项目不存在", "Project not found"));
            }
            return body.get();
        });
    }

    // ------------------------------------------------------------------ queries

    public List<Map<String, Object>> list(String pluginId, Long projectId, String kind) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (PluginDoc d : docs.findByPluginIdAndProjectIdOrderByCreatedAtAsc(pluginId, projectId)) {
            if (kind != null && !kind.isEmpty() && !kind.equals(d.getKind())) continue;
            out.add(view(d));
        }
        return out;
    }

    public boolean exists(String docId) {
        return docs.existsById(docId);
    }

    /** 文档存在且属于 (插件, 项目)；否则 not_found（不区分「别人的」与「不存在」）。 */
    public PluginDoc require(String pluginId, Long projectId, String docId) {
        if (docId == null || !DOC_ID.matcher(docId).matches()) {
            throw PluginBridgeException.notFound(LangText.of("文档不存在", "Document not found"));
        }
        PluginDoc d = docs.findById(docId).orElse(null);
        if (d == null || !d.getPluginId().equals(pluginId) || !d.getProjectId().equals(projectId)) {
            throw PluginBridgeException.notFound(LangText.of("文档不存在", "Document not found"));
        }
        return d;
    }

    public Map<String, Object> create(String pluginId, Long projectId, Long userId, Object nameRaw, Object kindRaw) {
        String name = name(nameRaw);
        String kind = kindRaw instanceof String s ? s.trim() : "";
        if (!KIND.matcher(kind).matches()) {
            throw PluginBridgeException.invalid(LangText.of("kind 只能是 1–32 位字母、数字或 . _ -", "kind must be 1-32 letters, digits or . _ -"));
        }
        synchronized (lock(pluginId + "#" + projectId)) {
            if (docs.countByPluginIdAndProjectId(pluginId, projectId) >= MAX_DOCS_PER_PROJECT) {
                throw PluginBridgeException.quota(LangText.of("每个项目最多 " + MAX_DOCS_PER_PROJECT + " 份插件文档",
                        "At most " + MAX_DOCS_PER_PROJECT + " plugin documents per project"));
            }
            LocalDateTime now = LocalDateTime.now();
            PluginDoc d = new PluginDoc();
            d.setId(Ulid.next());
            d.setPluginId(pluginId);
            d.setProjectId(projectId);
            d.setKind(kind);
            d.setName(name);
            d.setVersion(1);
            d.setCreatedBy(userId);
            d.setUpdatedBy(userId);
            d.setCreatedAt(now);
            d.setUpdatedAt(now);
            return inCase(projectId, () -> {
                docs.save(d);
                return view(d);
            });
        }
    }

    /**
     * 读条目：给了 keys 就只回这些键；否则按键升序、可带前缀与 after 游标分页。
     * 一页不超过 limit 条、值总量不超过 {@link #PAGE_CHARS}；还有下一页时回 next（下一次的 after）。
     */
    public Map<String, Object> get(String pluginId, Long projectId, String docId, Object prefixRaw, Object keysRaw,
                                   Object afterRaw, Object limitRaw) {
        PluginDoc d = require(pluginId, projectId, docId);
        int limit = DEFAULT_GET_LIMIT;
        if (limitRaw != null) {
            if (!(limitRaw instanceof Number n) || n.intValue() < 1 || n.intValue() > MAX_GET_LIMIT) {
                throw PluginBridgeException.invalid(LangText.of("limit 应为 1–" + MAX_GET_LIMIT, "limit must be 1-" + MAX_GET_LIMIT));
            }
            limit = n.intValue();
        }
        List<PluginDocEntry> rows;
        if (keysRaw != null) {
            List<String> keys = keyList(keysRaw, MAX_GET_LIMIT, "keys");
            rows = keys.isEmpty() ? List.of() : new ArrayList<>(entries.findByDocIdAndEntryKeyIn(docId, keys));
            rows.sort((a, b) -> a.getEntryKey().compareTo(b.getEntryKey()));
        } else {
            String prefix = prefixRaw == null ? "" : optKey(prefixRaw, "prefix");
            String after = afterRaw == null ? "" : optKey(afterRaw, "after");
            rows = entries.page(docId, after, likePrefix(prefix), PageRequest.of(0, limit + 1));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        long chars = 0;
        String next = null;
        for (int i = 0; i < rows.size(); i++) {
            PluginDocEntry e = rows.get(i);
            if (keysRaw == null && i >= limit) {
                next = rows.get(i - 1).getEntryKey();
                break;
            }
            int len = e.getEntryValue() == null ? 0 : e.getEntryValue().length();
            if (!out.isEmpty() && chars + len > PAGE_CHARS) {
                if (keysRaw == null) next = rows.get(i - 1).getEntryKey();
                else throw PluginBridgeException.quota(LangText.of("一次读取的值太多，请分批读取", "Too much data in one read; read the keys in batches"));
                break;
            }
            chars += len;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", e.getEntryKey());
            m.put("value", parse(e.getEntryValue()));
            m.put("version", e.getVersion());
            out.add(m);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("doc", view(d));
        res.put("entries", out);
        if (next != null) res.put("next", next);
        return res;
    }

    // ------------------------------------------------------------------ writes

    /**
     * 写条目（全写或全不写）。ifVersions 里某键的版本对不上（不存在按 0 算）时一条都不写，回 conflicts。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> patch(String pluginId, Long projectId, Long userId, String docId,
                                     Object setRaw, Object removeRaw, Object ifVersionsRaw) {
        Map<String, Object> set = setRaw == null ? Map.of() : asMap(setRaw, "set");
        List<String> remove = removeRaw == null ? List.of() : keyList(removeRaw, MAX_PATCH_ENTRIES, "remove");
        Map<String, Object> ifVersions = ifVersionsRaw == null ? Map.of() : asMap(ifVersionsRaw, "ifVersions");
        if (set.size() + remove.size() > MAX_PATCH_ENTRIES) {
            throw PluginBridgeException.quota(LangText.of("一次最多改 " + MAX_PATCH_ENTRIES + " 条", "At most " + MAX_PATCH_ENTRIES + " entries per patch"));
        }
        Map<String, String> serialized = new LinkedHashMap<>();
        long patchChars = 0;
        for (Map.Entry<String, Object> e : set.entrySet()) {
            String key = e.getKey();
            if (!KEY.matcher(key).matches()) throw badKey(key);
            String json = json(e.getValue());
            if (json.length() > MAX_VALUE_CHARS) {
                throw PluginBridgeException.quota(LangText.of("条目 " + key + " 超过单值 " + MAX_VALUE_CHARS + " 字符上限",
                        "Entry " + key + " exceeds the " + MAX_VALUE_CHARS + "-character value limit"));
            }
            patchChars += key.length() + json.length();
            serialized.put(key, json);
        }
        if (patchChars > MAX_PATCH_CHARS) {
            throw PluginBridgeException.quota(LangText.of("一次写入超过 " + MAX_PATCH_CHARS + " 字符上限",
                    "A patch may write at most " + MAX_PATCH_CHARS + " characters"));
        }
        Map<String, Long> expected = new HashMap<>();
        for (Map.Entry<String, Object> e : ifVersions.entrySet()) {
            if (!KEY.matcher(e.getKey()).matches()) throw badKey(e.getKey());
            if (!(e.getValue() instanceof Number n) || n.longValue() < 0) {
                throw PluginBridgeException.invalid(LangText.of("ifVersions 的值必须是非负整数", "ifVersions values must be non-negative integers"));
            }
            expected.put(e.getKey(), n.longValue());
        }
        Set<String> touched = new LinkedHashSet<>(serialized.keySet());
        touched.addAll(remove);
        touched.addAll(expected.keySet());

        synchronized (lock(docId)) {
            return inCase(projectId, () -> {
                PluginDoc d = require(pluginId, projectId, docId);
                Map<String, PluginDocEntry> current = new HashMap<>();
                if (!touched.isEmpty()) {
                    for (PluginDocEntry e : entries.findByDocIdAndEntryKeyIn(docId, touched)) current.put(e.getEntryKey(), e);
                }
                List<Map<String, Object>> conflicts = new ArrayList<>();
                for (Map.Entry<String, Long> e : expected.entrySet()) {
                    PluginDocEntry cur = current.get(e.getKey());
                    long have = cur == null ? 0 : cur.getVersion();
                    if (have != e.getValue()) {
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("key", e.getKey());
                        c.put("version", have);
                        c.put("value", cur == null ? null : parse(cur.getEntryValue()));
                        c.put("updatedBy", cur == null ? null : userName(cur.getUpdatedBy()));
                        conflicts.add(c);
                    }
                }
                Map<String, Object> res = new LinkedHashMap<>();
                if (!conflicts.isEmpty()) {
                    res.put("version", d.getVersion());
                    res.put("entries", List.of());
                    res.put("conflicts", conflicts);
                    return res;
                }
                int count = d.getEntryCount();
                long size = d.getSizeChars();
                for (String key : remove) {
                    PluginDocEntry cur = current.get(key);
                    if (cur != null && !serialized.containsKey(key)) {
                        count--;
                        size -= key.length() + len(cur.getEntryValue());
                    }
                }
                for (Map.Entry<String, String> e : serialized.entrySet()) {
                    PluginDocEntry cur = current.get(e.getKey());
                    if (cur == null) count++;
                    else size -= e.getKey().length() + len(cur.getEntryValue());
                    size += e.getKey().length() + e.getValue().length();
                }
                if (count > MAX_ENTRIES_PER_DOC) {
                    throw PluginBridgeException.quota(LangText.of("一份文档最多 " + MAX_ENTRIES_PER_DOC + " 条",
                            "A document may hold at most " + MAX_ENTRIES_PER_DOC + " entries"));
                }
                if (size > MAX_CHARS_PER_DOC) {
                    throw PluginBridgeException.quota(LangText.of("一份文档最多 " + MAX_CHARS_PER_DOC + " 字符",
                            "A document may hold at most " + MAX_CHARS_PER_DOC + " characters"));
                }
                long projectTotal = docs.sumSizeChars(pluginId, projectId) - d.getSizeChars() + size;
                if (projectTotal > MAX_CHARS_PER_PROJECT) {
                    throw PluginBridgeException.quota(LangText.of("这个插件在本项目的文档总量超过 " + MAX_CHARS_PER_PROJECT + " 字符上限",
                            "This plugin's documents in this project exceed the " + MAX_CHARS_PER_PROJECT + "-character limit"));
                }
                LocalDateTime now = LocalDateTime.now();
                List<Map<String, Object>> written = new ArrayList<>();
                for (String key : remove) {
                    PluginDocEntry cur = current.get(key);
                    if (cur != null && !serialized.containsKey(key)) {
                        entries.delete(cur);
                        written.add(Map.of("key", key, "version", 0L));
                    }
                }
                List<PluginDocEntry> toSave = new ArrayList<>();
                for (Map.Entry<String, String> e : serialized.entrySet()) {
                    PluginDocEntry cur = current.get(e.getKey());
                    if (cur == null) {
                        cur = new PluginDocEntry();
                        cur.setDocId(docId);
                        cur.setEntryKey(e.getKey());
                        cur.setVersion(0);
                    }
                    cur.setEntryValue(e.getValue());
                    cur.setVersion(cur.getVersion() + 1);
                    cur.setUpdatedBy(userId);
                    cur.setUpdatedAt(now);
                    toSave.add(cur);
                }
                entries.saveAll(toSave);
                for (PluginDocEntry e : toSave) written.add(Map.of("key", e.getEntryKey(), "version", e.getVersion()));
                if (!written.isEmpty()) {
                    d.setVersion(d.getVersion() + 1);
                    d.setEntryCount(count);
                    d.setSizeChars(size);
                    d.setUpdatedBy(userId);
                    d.setUpdatedAt(now);
                    docs.save(d);
                }
                res.put("version", d.getVersion());
                res.put("entries", written);
                return res;
            });
        }
    }

    /**
     * 调用方要把本文档的 {@link #patch} 与自己的写库放进同一个事务时用（要么都提交要么都回滚）。
     * 文档锁一直持有到提交之后：patch 自己的锁在事务提交前就放掉了，别人会读着旧版本号把这次写入盖掉。
     */
    public <T> T inDocTransaction(String docId, Supplier<T> work) {
        synchronized (lock(docId)) {
            return tx.execute(status -> work.get());
        }
    }

    public void rename(String pluginId, Long projectId, Long userId, String docId, Object nameRaw) {
        String name = name(nameRaw);
        synchronized (lock(docId)) {
            PluginDoc d = require(pluginId, projectId, docId);
            d.setName(name);
            d.setVersion(d.getVersion() + 1);
            d.setUpdatedBy(userId);
            d.setUpdatedAt(LocalDateTime.now());
            inCase(projectId, () -> docs.save(d));
        }
    }

    /** 删文档，连同以它为表的抽取运行与结果、协作及分享数据。 */
    public void delete(String pluginId, Long projectId, String docId) {
        delete(pluginId, projectId, docId, null);
    }

    public void delete(String pluginId, Long projectId, String docId, Long actorUserId) {
        synchronized (lock(docId)) {
            PluginDoc d = require(pluginId, projectId, docId);
            tx.executeWithoutResult(status -> {
                for (TableDeletionListener listener : deletionListeners) {
                    if (listener != null) listener.onTableDeleted(pluginId, projectId, docId, actorUserId);
                }
                if (deletionListenerProvider != null) {
                    for (TableDeletionListener listener : deletionListenerProvider) {
                        if (listener != null && !deletionListeners.contains(listener)) {
                            listener.onTableDeleted(pluginId, projectId, docId, actorUserId);
                        }
                    }
                }
                entries.deleteByDocId(docId);
                docs.deleteById(d.getId());
            });
        }
        locks.remove(docId);
    }

    // ------------------------------------------------------------------ helpers

    private Object lock(String key) {
        return locks.computeIfAbsent(key, k -> new Object());
    }

    private Map<String, Object> view(PluginDoc d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.getId());
        m.put("name", d.getName());
        m.put("kind", d.getKind());
        m.put("version", d.getVersion());
        m.put("updatedAt", iso(d.getUpdatedAt()));
        m.put("updatedBy", userName(d.getUpdatedBy()));
        m.put("entryCount", d.getEntryCount());
        m.put("sizeChars", d.getSizeChars());
        return m;
    }

    static String iso(LocalDateTime t) {
        return t == null ? null : t.atZone(ZoneId.systemDefault()).toInstant().toString();
    }

    /** 给插件看的改动人：显示名，没有就用户名；不给手机号邮箱。 */
    String userName(Long userId) {
        if (userId == null) return null;
        try {
            return users.findById(userId).map(u -> u.getDisplayName() != null && !u.getDisplayName().isBlank()
                    ? u.getDisplayName() : u.getUsername()).orElseGet(() -> com.checkba.service.account.AccountNames.shown(accountNames, userId, null));
        } catch (Exception e) {
            return null;
        }
    }

    private static String name(Object raw) {
        String name = raw instanceof String s ? s.replaceAll("[\\p{Cntrl}]", " ").trim() : "";
        if (name.isEmpty() || name.length() > MAX_NAME) {
            throw PluginBridgeException.invalid(LangText.of("name 应为 1–" + MAX_NAME + " 字", "name must be 1-" + MAX_NAME + " characters"));
        }
        return name;
    }

    private static PluginBridgeException badKey(String key) {
        return PluginBridgeException.invalid(LangText.of("键只能是 1–160 位字母、数字或 : . _ -：", "Keys must be 1-160 letters, digits or : . _ -: ")
                + (key == null ? "" : key.substring(0, Math.min(40, key.length()))));
    }

    private static String optKey(Object raw, String field) {
        if (!(raw instanceof String s)) throw PluginBridgeException.invalid(field + LangText.of(" 必须是字符串", " must be a string"));
        if (s.isEmpty()) return s;
        if (!KEY.matcher(s).matches()) throw badKey(s);
        return s;
    }

    @SuppressWarnings("unchecked")
    private static List<String> keyList(Object raw, int max, String field) {
        if (!(raw instanceof List<?> list)) throw PluginBridgeException.invalid(field + LangText.of(" 必须是数组", " must be an array"));
        if (list.size() > max) throw PluginBridgeException.quota(field + LangText.of(" 最多 " + max + " 项", " allows at most " + max + " items"));
        Set<String> out = new LinkedHashSet<>();
        for (Object o : list) {
            if (!(o instanceof String s) || !KEY.matcher(s).matches()) throw badKey(o == null ? null : String.valueOf(o));
            out.add(s);
        }
        return new ArrayList<>(out);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw, String field) {
        if (!(raw instanceof Map<?, ?> m)) throw PluginBridgeException.invalid(field + LangText.of(" 必须是对象", " must be an object"));
        for (Object k : m.keySet()) if (!(k instanceof String)) throw PluginBridgeException.invalid(field + LangText.of(" 的键必须是字符串", " keys must be strings"));
        return (Map<String, Object>) m;
    }

    /** like 前缀：! 作转义符，把 % _ ! 当字面量。 */
    static String likePrefix(String prefix) {
        return prefix.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static int len(String s) {
        return s == null ? 0 : s.length();
    }

    private static String json(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw PluginBridgeException.invalid(LangText.of("值不是合法 JSON", "Value is not valid JSON"));
        }
    }

    private static Object parse(String json) {
        if (json == null) return null;
        try {
            JsonNode n = JSON.readTree(json);
            return JSON.treeToValue(n, Object.class);
        } catch (Exception e) {
            return null;
        }
    }
}
