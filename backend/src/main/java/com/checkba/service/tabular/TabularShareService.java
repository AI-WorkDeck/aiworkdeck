// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tabular;

import com.checkba.model.entity.ExtractionCell;
import com.checkba.model.entity.PluginDoc;
import com.checkba.model.entity.PluginDocEntry;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.TabularAuditEvent;
import com.checkba.model.entity.TabularTableShare;
import com.checkba.repository.ExtractionCellRepository;
import com.checkba.repository.PluginDocEntryRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.TabularTableShareRepository;
import com.checkba.service.LangText;
import com.checkba.service.evidence.Ulid;
import com.checkba.service.plugin.PluginDocService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * External Scoped Read-Only Share service for Tabular Review tables (dev-board#2558).
 *
 * <p>Security guarantees:
 * <ul>
 *   <li>Only project administrators (OWNER / ADMIN; never PARTICIPANT, READ_ONLY, CLIENT, or cross-project users)
 *       may create, list, or revoke shares.</li>
 *   <li>Share tokens are 256-bit cryptographically random URL-safe strings stored ONLY as SHA-256 hex digests.</li>
 *   <li>Optional passcodes are hashed with BCrypt (strength 10) and protected by per-(IP, token) brute-force lockout.</li>
 *   <li>Strict column allowlist &amp; field projection: NEVER exposes unselected columns, local/project paths,
 *       other tables or project files, internal lawyer comments, audit logs, internal notes, or user IDs/emails.</li>
 * </ul>
 */
@Service
public class TabularShareService implements PluginDocService.TableDeletionListener {

    public static final int DEFAULT_EXPIRE_DAYS = 7;
    public static final int MAX_EXPIRE_DAYS = 365;
    public static final int MAX_SHARES_PER_TABLE = 50;
    public static final int MIN_PASSCODE_LENGTH = 4;
    public static final int MAX_PASSCODE_LENGTH = 64;

    private static final int TOKEN_BYTES = 32; // 256 bits of entropy
    private static final Pattern RAW_TOKEN_PATTERN = Pattern.compile("[A-Za-z0-9_-]{32,128}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final BCryptPasswordEncoder BCRYPT = new BCryptPasswordEncoder(10);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final TabularTableShareRepository shares;
    private final PluginDocService docService;
    private final PluginDocEntryRepository docEntries;
    private final ExtractionCellRepository extractionCells;
    private final ProjectFileRepository projectFiles;
    private final TabularCollabService collabService;
    private final TabularShareRateLimiter rateLimiter;

    private boolean localMode = false;
    private String publicBaseUrl = "";
    private com.checkba.service.ai.extraction.DocumentReadService documentReader;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentReader(com.checkba.service.ai.extraction.DocumentReadService reader) { documentReader = reader; }

    public TabularShareService(TabularTableShareRepository shares,
                               PluginDocService docService,
                               PluginDocEntryRepository docEntries,
                               ExtractionCellRepository extractionCells,
                               ProjectFileRepository projectFiles,
                               TabularCollabService collabService,
                               TabularShareRateLimiter rateLimiter) {
        this.shares = shares;
        this.docService = docService;
        this.docEntries = docEntries;
        this.extractionCells = extractionCells;
        this.projectFiles = projectFiles;
        this.collabService = collabService;
        this.rateLimiter = rateLimiter;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDeploymentMode(
            @org.springframework.beans.factory.annotation.Value("${security.local-mode:false}") boolean localMode,
            @org.springframework.beans.factory.annotation.Value("${app.public-base-url:}") String publicBaseUrl) {
        this.localMode = localMode;
        this.publicBaseUrl = publicBaseUrl == null ? "" : publicBaseUrl.trim().replaceAll("/+$", "");
    }

    public boolean isExternalShareSupported() {
        return !localMode;
    }

    // ------------------------------------------------------------------ admin operations

    @Transactional
    public Map<String, Object> createShare(String pluginId, Long projectId, String tableRef,
                                           Long callerUserId, Map<String, Object> body) {
        requireAdmin(projectId, callerUserId);
        if (!isExternalShareSupported()) {
            throw TabularShareException.badRequest("LOCAL_MODE_UNSUPPORTED",
                    LangText.of("当前为桌面本地模式，未配置对外可访问服务地址，暂不支持生成外部只读链接",
                            "External share links are unavailable in local desktop mode without a configured public server URL"));
        }
        PluginDoc doc = docService.require(pluginId, projectId, tableRef);
        Map<String, Object> req = body == null ? Map.of() : body;

        List<TabularTableShare> existing = shares.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(
                pluginId, projectId, tableRef);
        if (existing.size() >= MAX_SHARES_PER_TABLE) {
            throw TabularShareException.badRequest("SHARE_LIMIT_REACHED",
                    LangText.of("每张表最多保留 " + MAX_SHARES_PER_TABLE + " 条分享记录",
                            "At most " + MAX_SHARES_PER_TABLE + " share links per table"));
        }

        // Load table structure to validate selected columns strictly
        TableData tableData = loadTableData(pluginId, projectId, tableRef);
        if (tableData.columns.isEmpty()) {
            throw TabularShareException.badRequest("EMPTY_TABLE",
                    LangText.of("该表还没有列，无法分享", "This table has no columns to share"));
        }

        List<String> selectedCols = parseSelectedColumns(req.get("selectedColumns"), tableData.columns);
        String viewMode = parseViewMode(req.get("viewMode"));
        boolean includeQuotes = Boolean.TRUE.equals(req.get("includeQuotes"));
        boolean allowExport = Boolean.TRUE.equals(req.get("allowExport"));
        String title = parseTitle(req.get("title"), doc.getName());
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expiresAt = parseExpiry(req.get("expiresInDays"), req.get("expiresAt"), now);

        String rawPasscode = req.get("passcode") instanceof String s ? s.trim() : "";
        String passcodeHash = null;
        if (!rawPasscode.isEmpty()) {
            if (rawPasscode.length() < MIN_PASSCODE_LENGTH || rawPasscode.length() > MAX_PASSCODE_LENGTH) {
                throw TabularShareException.badRequest("INVALID_PASSCODE_FORMAT",
                        LangText.of("访问密码长度应为 " + MIN_PASSCODE_LENGTH + "–" + MAX_PASSCODE_LENGTH + " 位",
                                "Passcode must be " + MIN_PASSCODE_LENGTH + "-" + MAX_PASSCODE_LENGTH + " characters"));
            }
            passcodeHash = BCRYPT.encode(rawPasscode);
        }

        String rawToken = generateToken();
        String tokenHash = sha256Hex(rawToken);

        String snapshotJson = null;
        if (TabularTableShare.MODE_SNAPSHOT.equals(viewMode)) {
            Map<String, Object> projected = buildProjectedPayload(tableData, selectedCols, includeQuotes, false);
            snapshotJson = writeJson(projected);
        }

        TabularTableShare share = new TabularTableShare();
        share.setId(Ulid.next());
        share.setPluginId(pluginId);
        share.setProjectId(projectId);
        share.setTableRef(tableRef);
        share.setTitle(title);
        share.setTokenHash(tokenHash);
        share.setTokenPrefix(rawToken.substring(0, 8));
        share.setSelectedColumnsJson(writeJson(selectedCols));
        share.setIncludeQuotes(includeQuotes);
        share.setAllowExport(allowExport);
        share.setViewMode(viewMode);
        share.setSnapshotJson(snapshotJson);
        share.setHasPasscode(passcodeHash != null);
        share.setPasscodeHash(passcodeHash);
        share.setExpiresAt(expiresAt);
        share.setCreatedBy(callerUserId);
        share.setCreatedAt(now);
        share.setAccessCount(0L);
        shares.save(share);

        collabService.recordShareAudit(pluginId, projectId, tableRef, callerUserId,
                TabularAuditEvent.SHARE_CREATED, share.getId(), share.getTitle());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("share", adminShareView(share, now));
        // Raw token returned ONLY ONCE on creation
        out.put("token", rawToken);
        out.put("sharePath", "/share/tabular/" + rawToken);
        if (!publicBaseUrl.isEmpty()) {
            out.put("shareUrl", publicBaseUrl + "/share/tabular/" + rawToken);
        }
        return out;
    }

    public Map<String, Object> listShares(String pluginId, Long projectId, String tableRef, Long callerUserId) {
        requireAdmin(projectId, callerUserId);
        docService.require(pluginId, projectId, tableRef);
        LocalDateTime now = LocalDateTime.now();
        List<TabularTableShare> rows = shares.findByPluginIdAndProjectIdAndTableRefOrderByCreatedAtDesc(
                pluginId, projectId, tableRef);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (TabularTableShare s : rows) out.add(adminShareView(s, now));
        return Map.of("shares", out);
    }

    @Transactional
    public Map<String, Object> revokeShare(String pluginId, Long projectId, String tableRef,
                                           String shareId, Long callerUserId) {
        requireAdmin(projectId, callerUserId);
        docService.require(pluginId, projectId, tableRef);
        if (shareId == null || shareId.isBlank()) {
            throw TabularShareException.badRequest("INVALID_SHARE_ID",
                    LangText.of("缺少分享 ID", "Missing shareId"));
        }
        TabularTableShare share = shares.findById(shareId.trim()).orElse(null);
        if (share == null
                || !pluginId.equals(share.getPluginId())
                || !projectId.equals(share.getProjectId())
                || !tableRef.equals(share.getTableRef())) {
            throw TabularShareException.notFound("SHARE_NOT_FOUND",
                    LangText.of("分享链接不存在", "Share link not found"));
        }
        LocalDateTime now = LocalDateTime.now();
        if (share.getRevokedAt() == null) {
            share.setRevokedAt(now);
            share.setRevokedBy(callerUserId);
            shares.save(share);
            collabService.recordShareAudit(pluginId, projectId, tableRef, callerUserId,
                    TabularAuditEvent.SHARE_REVOKED, share.getId(), share.getTitle());
        }
        return Map.of("share", adminShareView(share, now));
    }

    // ------------------------------------------------------------------ public read-only access

    public Map<String, Object> getPublicMeta(String rawToken, String clientIp) {
        rateLimiter.checkIpRate(clientIp);
        TabularTableShare share = resolveActiveShare(rawToken);
        return publicShareHeader(share);
    }

    @Transactional
    public Map<String, Object> accessPublicShare(String rawToken, String passcode, String clientIp) {
        rateLimiter.checkIpRate(clientIp);
        if (rawToken == null || !RAW_TOKEN_PATTERN.matcher(rawToken).matches()) {
            throw TabularShareException.notFound("SHARE_NOT_FOUND",
                    LangText.of("分享链接无效或不存在", "Share link is invalid or does not exist"));
        }
        String tokenHash = sha256Hex(rawToken);
        // Check brute-force lock BEFORE verifying passcode so locked attackers cannot keep probing
        rateLimiter.checkPasscodeLock(clientIp, tokenHash);

        TabularTableShare share = shares.findByTokenHash(tokenHash).orElse(null);
        if (share == null) {
            throw TabularShareException.notFound("SHARE_NOT_FOUND",
                    LangText.of("分享链接无效或不存在", "Share link is invalid or does not exist"));
        }
        LocalDateTime now = LocalDateTime.now();
        assertNotRevokedOrExpired(share, now);

        if (share.isHasPasscode()) {
            String presented = passcode == null ? "" : passcode.trim();
            if (presented.isEmpty()) {
                throw TabularShareException.unauthorized("PASSCODE_REQUIRED",
                        LangText.of("请输入访问密码", "Access passcode is required"));
            }
            if (share.getPasscodeHash() == null || !BCRYPT.matches(presented, share.getPasscodeHash())) {
                rateLimiter.recordPasscodeFailure(clientIp, tokenHash);
                throw TabularShareException.unauthorized("INVALID_PASSCODE",
                        LangText.of("访问密码不正确", "Incorrect passcode"));
            }
            rateLimiter.clearPasscodeFailures(clientIp, tokenHash);
        }

        // Atomic update isolated from revocation fields: concurrent revoke immediately wins
        int updated = shares.incrementAccessIfActive(share.getId(), now);
        if (updated == 0) {
            TabularTableShare fresh = shares.findById(share.getId()).orElse(null);
            if (fresh != null) {
                assertNotRevokedOrExpired(fresh, now);
            }
            throw TabularShareException.gone("SHARE_REVOKED",
                    LangText.of("此分享链接已被吊销或已过期", "This share link has been revoked or expired"));
        }

        Map<String, Object> tablePayload;
        if (TabularTableShare.MODE_SNAPSHOT.equals(share.getViewMode()) && share.getSnapshotJson() != null) {
            tablePayload = readMapJson(share.getSnapshotJson());
        } else {
            List<String> selectedCols = readStringListJson(share.getSelectedColumnsJson());
            TableData liveData = loadTableData(share.getPluginId(), share.getProjectId(), share.getTableRef());
            boolean approvedOnly = TabularTableShare.MODE_LIVE_APPROVED_ONLY.equals(share.getViewMode());
            tablePayload = buildProjectedPayload(liveData, selectedCols, share.isIncludeQuotes(), approvedOnly);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("share", publicShareHeader(share));
        out.put("columns", tablePayload.getOrDefault("columns", List.of()));
        out.put("rows", tablePayload.getOrDefault("rows", List.of()));
        return out;
    }

    @Override
    public void onTableDeleted(String pluginId, Long projectId, String tableRef) {
        shares.deleteTable(pluginId, projectId, tableRef);
    }

    // ------------------------------------------------------------------ strict projection (zero leakage)

    private TableData loadTableData(String pluginId, Long projectId, String tableRef) {
        List<PluginDocEntry> entries = docEntries.page(tableRef, "", "%", PageRequest.of(0, 20_000));
        List<ColInfo> cols = new ArrayList<>();
        List<RowInfo> rows = new ArrayList<>();
        Map<String, JsonNode> rvByKey = new HashMap<>();

        for (PluginDocEntry e : entries) {
            String key = e.getEntryKey();
            if (key == null) continue;
            JsonNode val = readTreeSafe(e.getEntryValue());
            if (val == null || !val.isObject()) continue;
            if (key.startsWith("col:")) {
                String id = key.substring(4);
                cols.add(new ColInfo(id, val.path("title").asText(id), val.path("type").asText("text"), val.path("order").asInt(0)));
            } else if (key.startsWith("row:")) {
                if (val.path("off").asBoolean(false)) continue;
                String fidStr = key.substring(4);
                Long fid = parseLongOrNull(fidStr);
                if (fid != null) {
                    rows.add(new RowInfo(fid, val.path("pathAtAdd").asText(""), val.path("order").asInt(0)));
                }
            } else if (key.startsWith("rv:")) {
                rvByKey.put(key.substring(3), val);
            }
        }
        cols.sort(Comparator.comparingInt(ColInfo::order));
        rows.sort(Comparator.comparingInt(RowInfo::order));

        Set<Long> fileIds = new LinkedHashSet<>();
        for (RowInfo r : rows) fileIds.add(r.fileId);
        Map<Long, String> safeNames = new HashMap<>();
        if (!fileIds.isEmpty()) {
            for (ProjectFile pf : projectFiles.findAllById(fileIds)) {
                if (projectId.equals(pf.getProjectId())) {
                    safeNames.put(pf.getId(), sanitizeDocumentName(pf.getName()));
                }
            }
        }

        Map<String, ExtractionCell> cellByKey = new HashMap<>();
        for (ExtractionCell c : extractionCells.findByPluginIdAndProjectIdAndTableRef(pluginId, projectId, tableRef)) {
            cellByKey.put(c.getFileId() + ":" + c.getColumnId(), c);
        }

        return new TableData(cols, rows, safeNames, rvByKey, cellByKey);
    }

    /**
     * Strictly projects ONLY allowed columns, sanitized document basenames (never paths),
     * public cell answers (never internal lawyer notes, comments, audit logs, assignees, or user info),
     * and optional verbatim quotes (without internal locators or file IDs).
     */
    private Map<String, Object> buildProjectedPayload(TableData data, List<String> selectedCols,
                                                      boolean includeQuotes, boolean approvedOnly) {
        var playbookVersions = com.checkba.service.ai.extraction.PlaybookVersions.load(data.cellByKey.values(), projectFiles, documentReader);
        Set<String> allowed = new LinkedHashSet<>(selectedCols);
        List<ColInfo> cols = new ArrayList<>();
        List<Map<String, Object>> colViews = new ArrayList<>();
        for (ColInfo c : data.columns) {
            if (!allowed.contains(c.id)) continue;
            cols.add(c);
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("id", c.id);
            cm.put("title", c.title);
            cm.put("type", c.type);
            colViews.add(cm);
        }

        List<Map<String, Object>> rowViews = new ArrayList<>();
        int rowIndex = 0;
        for (RowInfo r : data.rows) {
            String docName = data.safeNames.getOrDefault(r.fileId, sanitizeDocumentName(r.pathAtAdd));
            Map<String, Object> projectedCells = new LinkedHashMap<>();
            boolean hasApprovedCell = false;

            for (ColInfo c : cols) {
                String k = r.fileId + ":" + c.id;
                JsonNode rv = data.rvByKey.get(k);
                ExtractionCell cell = data.cellByKey.get(k);
                String rvState = rv == null ? null : rv.path("state").asText(null);
                boolean confirmedValid = "confirmed".equals(rvState)
                        && !com.checkba.service.ai.extraction.PlaybookVersions.stale(cell, playbookVersions)
                        && isConfirmationStillValid(rv, cell);
                boolean isApproved = "edited".equals(rvState) || confirmedValid;

                if (approvedOnly && !isApproved) {
                    continue;
                }
                if (isApproved) hasApprovedCell = true;

                Map<String, Object> cellView = projectCell(c, cell, rv, confirmedValid, includeQuotes);
                if (cellView != null) {
                    projectedCells.put(c.id, cellView);
                }
            }

            if (approvedOnly && !hasApprovedCell) {
                continue;
            }
            rowIndex++;
            Map<String, Object> rm = new LinkedHashMap<>();
            rm.put("rowKey", "r" + rowIndex);
            rm.put("documentName", docName);
            rm.put("cells", projectedCells);
            rowViews.add(rm);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", colViews);
        out.put("rows", rowViews);
        return out;
    }

    private Map<String, Object> projectCell(ColInfo col, ExtractionCell cell, JsonNode rv,
                                            boolean confirmed, boolean includeQuotes) {
        String rvState = rv == null ? null : rv.path("state").asText(null);
        boolean edited = "edited".equals(rvState);

        String value = null;
        String shortCode = null;
        String status = "pending";
        String reason = null;

        if (edited) {
            status = "verified";
            if ("yesno".equals(col.type)) {
                shortCode = rv.path("short").asText("none");
                value = shortCode;
            } else {
                value = rv.path("value").asText("");
            }
            // Deliberately do NOT copy rv.note (internal lawyer notes stay private)
        } else if (cell != null && cell.getBasis() != null && !"not_read".equals(cell.getBasis())) {
            status = confirmed ? "verified" : ("silent".equals(cell.getBasis()) ? "not_stated" : "ai_draft");
            JsonNode valNode = readTreeSafe(cell.getValueJson());
            if ("silent".equals(cell.getBasis())) {
                shortCode = "none";
                value = "";
            } else if ("yesno".equals(col.type)) {
                if (valNode != null && valNode.has("bool") && !valNode.get("bool").isNull()) {
                    shortCode = valNode.get("bool").asBoolean() ? "yes" : "no";
                    value = shortCode;
                } else {
                    shortCode = "check";
                    value = "check";
                }
            } else if ("date".equals(col.type) && valNode != null && valNode.hasNonNull("date")) {
                value = valNode.get("date").asText();
            } else if ("amount".equals(col.type) && valNode != null && valNode.has("amount") && valNode.get("amount").isObject()) {
                JsonNode amt = valNode.get("amount");
                String cur = amt.path("currency").asText("");
                String num = amt.path("value").asText("");
                value = valNode.path("text").asText(cur.isEmpty() ? num : cur + " " + num);
            } else if (valNode != null && valNode.hasNonNull("text")) {
                value = valNode.get("text").asText();
            } else if (cell.getDetail() != null) {
                value = cell.getDetail();
            }
            if (valNode != null && valNode.hasNonNull("reason")) {
                reason = valNode.get("reason").asText();
            }
        } else if (confirmed) {
            status = "verified";
            if ("yesno".equals(col.type)) {
                shortCode = rv.path("short").asText("none");
                value = shortCode;
            } else {
                value = rv.path("value").asText("");
            }
        } else {
            return null;
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("value", value == null ? "" : value);
        if (shortCode != null) m.put("short", shortCode);
        if (reason != null && !reason.isBlank()) m.put("reason", reason);
        m.put("status", status);

        if (includeQuotes && cell != null && cell.getQuotesJson() != null) {
            List<Map<String, Object>> safeQuotes = projectQuotes(cell.getQuotesJson());
            if (!safeQuotes.isEmpty()) m.put("quotes", safeQuotes);
        }
        return m;
    }

    private List<Map<String, Object>> projectQuotes(String quotesJson) {
        JsonNode arr = readTreeSafe(quotesJson);
        if (arr == null || !arr.isArray()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode q : arr) {
            String text = q.path("text").asText("");
            if (text.isBlank()) text = q.path("locator").path("quote").asText("");
            if (text.isBlank()) continue;
            Map<String, Object> qm = new LinkedHashMap<>();
            qm.put("text", text);
            int page = q.path("locator").path("page").asInt(0);
            if (page > 0) qm.put("page", page);
            out.add(qm);
        }
        return out;
    }

    /**
     * Matches panel's {@code answerHash(cell)} check in {@code table-model.js}:
     * if the AI answer changed after confirmation, {@code confirmed} is stale and must NOT be treated as verified.
     */
    private boolean isConfirmationStillValid(JsonNode rv, ExtractionCell cell) {
        if (rv == null || !"confirmed".equals(rv.path("state").asText(null))) return false;
        if (cell == null || cell.getBasis() == null || "not_read".equals(cell.getBasis())) {
            // Legacy confirmed cell without extraction row
            return true;
        }
        String expectedHash = rv.path("aiHash").asText("");
        if (!expectedHash.isEmpty()) {
            return expectedHash.equals(answerHash(cell));
        }
        long expectedSeq = rv.path("aiSeq").asLong(0L);
        if (expectedSeq > 0L && cell.getSeq() > 0L) {
            return expectedSeq == cell.getSeq();
        }
        return true;
    }

    static String answerHash(ExtractionCell cell) {
        if (cell == null) return "";
        Object basis = cell.getBasis();
        JsonNode valueNode = readTreeSafe(cell.getValueJson());
        List<String> quoteTexts = new ArrayList<>();
        JsonNode quotesArr = readTreeSafe(cell.getQuotesJson());
        if (quotesArr != null && quotesArr.isArray()) {
            for (JsonNode q : quotesArr) {
                quoteTexts.add(q.path("text").asText(""));
            }
        }
        JsonNode conflictNode = readTreeSafe(cell.getConflictJson());
        String conflictKind = (conflictNode != null && conflictNode.isObject() && conflictNode.hasNonNull("kind"))
                ? conflictNode.get("kind").asText()
                : null;
        List<Object> tuple = new ArrayList<>(4);
        tuple.add(basis);
        tuple.add(valueNode);
        tuple.add(quoteTexts);
        tuple.add(conflictKind);
        if (cell.getPlaybookContentHash() != null) tuple.add(cell.getPlaybookContentHash());
        return sha256Hex(writeJson(tuple)).substring(0, 16);
    }

    /** Strips any directory prefix or Windows/POSIX path separators so local/project paths never leak. */
    static String sanitizeDocumentName(String raw) {
        if (raw == null || raw.isBlank()) return "Document";
        String clean = raw.replace('\\', '/');
        int slash = clean.lastIndexOf('/');
        String base = slash >= 0 ? clean.substring(slash + 1) : clean;
        base = base.replaceAll("[\\p{Cntrl}]", "").trim();
        return base.isEmpty() ? "Document" : base;
    }

    // ------------------------------------------------------------------ validation & formatting

    private void requireAdmin(Long projectId, Long callerUserId) {
        if (callerUserId == null || !collabService.isProjectAdmin(projectId, callerUserId)) {
            throw TabularShareException.forbidden("ADMIN_REQUIRED",
                    LangText.of("权限不足：只有项目管理员可以管理对外分享链接",
                            "Insufficient permissions: only project administrators can manage external share links"));
        }
    }

    private TabularTableShare resolveActiveShare(String rawToken) {
        if (rawToken == null || !RAW_TOKEN_PATTERN.matcher(rawToken).matches()) {
            throw TabularShareException.notFound("SHARE_NOT_FOUND",
                    LangText.of("分享链接无效或不存在", "Share link is invalid or does not exist"));
        }
        TabularTableShare share = shares.findByTokenHash(sha256Hex(rawToken)).orElse(null);
        if (share == null) {
            throw TabularShareException.notFound("SHARE_NOT_FOUND",
                    LangText.of("分享链接无效或不存在", "Share link is invalid or does not exist"));
        }
        assertNotRevokedOrExpired(share, LocalDateTime.now());
        return share;
    }

    private static void assertNotRevokedOrExpired(TabularTableShare share, LocalDateTime now) {
        if (share.getRevokedAt() != null) {
            throw TabularShareException.gone("SHARE_REVOKED",
                    LangText.of("此分享链接已被吊销", "This share link has been revoked"));
        }
        if (share.getExpiresAt() != null && share.getExpiresAt().isBefore(now)) {
            throw TabularShareException.gone("SHARE_EXPIRED",
                    LangText.of("此分享链接已过期", "This share link has expired"));
        }
    }

    private static List<String> parseSelectedColumns(Object raw, List<ColInfo> tableCols) {
        Set<String> validIds = new LinkedHashSet<>();
        for (ColInfo c : tableCols) validIds.add(c.id);
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw TabularShareException.badRequest("COLUMNS_REQUIRED",
                    LangText.of("请至少选择一列进行分享", "Select at least one column to share"));
        }
        List<String> selected = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object o : list) {
            if (!(o instanceof String s) || !validIds.contains(s)) {
                throw TabularShareException.badRequest("INVALID_COLUMN",
                        LangText.of("所选列不存在于当前审阅表", "Selected column does not exist in this review table"));
            }
            if (seen.add(s)) selected.add(s);
        }
        return selected;
    }

    private static String parseViewMode(Object raw) {
        if (raw == null) return TabularTableShare.MODE_SNAPSHOT;
        String s = String.valueOf(raw).trim();
        if (TabularTableShare.MODE_SNAPSHOT.equals(s) || TabularTableShare.MODE_LIVE_APPROVED_ONLY.equals(s)) {
            return s;
        }
        throw TabularShareException.badRequest("INVALID_VIEW_MODE",
                LangText.of("分享视图模式无效", "Invalid share view mode"));
    }

    private static String parseTitle(Object raw, String fallback) {
        String t = raw instanceof String s ? s.replaceAll("[\\p{Cntrl}]", " ").trim() : "";
        if (t.isEmpty()) t = fallback == null || fallback.isBlank() ? "Tabular Review" : fallback.trim();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    private static LocalDateTime parseExpiry(Object daysRaw, Object isoRaw, LocalDateTime now) {
        if (isoRaw instanceof String iso && !iso.isBlank()) {
            try {
                Instant inst = Instant.parse(iso.trim());
                LocalDateTime dt = LocalDateTime.ofInstant(inst, ZoneId.systemDefault());
                if (!dt.isAfter(now)) {
                    throw TabularShareException.badRequest("INVALID_EXPIRY",
                            LangText.of("过期时间必须晚于当前时间", "Expiration time must be in the future"));
                }
                if (dt.isAfter(now.plusDays(MAX_EXPIRE_DAYS))) {
                    throw TabularShareException.badRequest("INVALID_EXPIRY",
                            LangText.of("过期时间最长为 " + MAX_EXPIRE_DAYS + " 天",
                                    "Expiration cannot exceed " + MAX_EXPIRE_DAYS + " days"));
                }
                return dt;
            } catch (TabularShareException e) {
                throw e;
            } catch (Exception e) {
                throw TabularShareException.badRequest("INVALID_EXPIRY",
                        LangText.of("过期时间格式无效", "Invalid expiration timestamp"));
            }
        }
        int days = DEFAULT_EXPIRE_DAYS;
        if (daysRaw instanceof Number n) {
            days = n.intValue();
        }
        if (days < 1 || days > MAX_EXPIRE_DAYS) {
            throw TabularShareException.badRequest("INVALID_EXPIRY",
                    LangText.of("有效期应为 1–" + MAX_EXPIRE_DAYS + " 天",
                            "Expiration must be between 1 and " + MAX_EXPIRE_DAYS + " days"));
        }
        return now.plusDays(days);
    }

    private static Map<String, Object> adminShareView(TabularTableShare s, LocalDateTime now) {
        String status;
        if (s.getRevokedAt() != null) status = "REVOKED";
        else if (s.getExpiresAt() != null && s.getExpiresAt().isBefore(now)) status = "EXPIRED";
        else status = "ACTIVE";

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("title", s.getTitle());
        m.put("tokenPrefix", s.getTokenPrefix());
        m.put("status", status);
        m.put("selectedColumns", readStringListJson(s.getSelectedColumnsJson()));
        m.put("includeQuotes", s.isIncludeQuotes());
        m.put("allowExport", s.isAllowExport());
        m.put("viewMode", s.getViewMode());
        m.put("hasPasscode", s.isHasPasscode());
        m.put("expiresAt", TabularCollabService.iso(s.getExpiresAt()));
        m.put("revokedAt", TabularCollabService.iso(s.getRevokedAt()));
        m.put("createdAt", TabularCollabService.iso(s.getCreatedAt()));
        m.put("accessCount", s.getAccessCount());
        m.put("lastAccessedAt", TabularCollabService.iso(s.getLastAccessedAt()));
        return m;
    }

    private static Map<String, Object> publicShareHeader(TabularTableShare s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", s.getTitle());
        m.put("requiresPasscode", s.isHasPasscode());
        m.put("viewMode", s.getViewMode());
        m.put("includeQuotes", s.isIncludeQuotes());
        m.put("allowExport", s.isAllowExport());
        m.put("expiresAt", TabularCollabService.iso(s.getExpiresAt()));
        m.put("createdAt", TabularCollabService.iso(s.getCreatedAt()));
        return m;
    }

    public static String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String writeJson(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize share payload", e);
        }
    }

    private static Map<String, Object> readMapJson(String s) {
        try {
            return JSON.readValue(s, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static List<String> readStringListJson(String s) {
        if (s == null || s.isBlank()) return List.of();
        try {
            return JSON.readValue(s, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private static JsonNode readTreeSafe(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static Long parseLongOrNull(String s) {
        try {
            return Long.parseLong(s);
        } catch (Exception e) {
            return null;
        }
    }

    private record ColInfo(String id, String title, String type, int order) {}
    private record RowInfo(Long fileId, String pathAtAdd, int order) {}
    private record TableData(List<ColInfo> columns, List<RowInfo> rows, Map<Long, String> safeNames,
                             Map<String, JsonNode> rvByKey, Map<String, ExtractionCell> cellByKey) {}
}
