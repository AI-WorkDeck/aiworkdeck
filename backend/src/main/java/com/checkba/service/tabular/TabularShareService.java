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
import com.checkba.service.ai.extraction.DocumentReadService;
import com.checkba.service.evidence.Ulid;
import com.checkba.service.plugin.PluginDocService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * External Scoped Read-Only Share service for Tabular Review tables (dev-board#2558, #2572).
 *
 * <p>Security &amp; consistency guarantees:
 * <ul>
 *   <li>Only project administrators (OWNER / ADMIN; never PARTICIPANT, READ_ONLY, CLIENT, or cross-project users)
 *       may create, list, or revoke shares.</li>
 *   <li>Share tokens are 256-bit cryptographically random URL-safe strings stored ONLY as SHA-256 hex digests.</li>
 *   <li>Optional passcodes are hashed with BCrypt (strength 10) and protected by per-(IP, token) brute-force lockout.</li>
 *   <li>Complete multi-page loading (never truncated at 20,000 entries) using the unified {@link TabularTableReaderService}
 *       {@code EffectiveCell} model (respecting lawyer edits, batch reclassifications, frozen confirmed-batch values,
 *       and live file/group/prompt staleness &amp; confirmation invalidation).</li>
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

    private TabularTableReaderService tableReader;
    private DocumentReadService documentReadService;

    private boolean localMode = false;
    private String publicBaseUrl = "";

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

    @Autowired(required = false)
    public void setTableReader(TabularTableReaderService tableReader) {
        this.tableReader = tableReader;
    }

    @Autowired(required = false)
    public void setDocumentReadService(DocumentReadService documentReadService) {
        this.documentReadService = documentReadService;
    }

    public void setDocumentReader(DocumentReadService reader) {
        this.documentReadService = reader;
    }

    @Autowired(required = false)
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

        // Load unified authoritative snapshot (complete multi-page load) to validate columns & project snapshot
        LoadedShareTable loaded = loadShareTable(pluginId, projectId, doc);
        if (loaded.snapshot().columns().isEmpty()) {
            throw TabularShareException.badRequest("EMPTY_TABLE",
                    LangText.of("该表还没有列，无法分享", "This table has no columns to share"));
        }

        List<String> selectedCols = parseSelectedColumns(req.get("selectedColumns"), loaded.snapshot().columns());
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
            Map<String, Object> projected = buildProjectedPayload(loaded, selectedCols, includeQuotes, false);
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
            try (var attempt = rateLimiter.reservePasscodeAttempt(clientIp, tokenHash)) {
                if (share.getPasscodeHash() == null || !BCRYPT.matches(presented, share.getPasscodeHash())) {
                    attempt.keep();
                    throw TabularShareException.unauthorized("INVALID_PASSCODE",
                            LangText.of("访问密码不正确", "Incorrect passcode"));
                }
                attempt.succeed();
            }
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
            PluginDoc doc = docService.require(share.getPluginId(), share.getProjectId(), share.getTableRef());
            LoadedShareTable liveData = loadShareTable(share.getPluginId(), share.getProjectId(), doc);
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

    private record LoadedShareTable(TabularTableSnapshot snapshot, Map<String, ExtractionCell> cellByKey) {}

    private LoadedShareTable loadShareTable(String pluginId, Long projectId, PluginDoc doc) {
        List<ExtractionCell> allCells = extractionCells.findByPluginIdAndProjectIdAndTableRef(
                pluginId, projectId, doc.getId());
        Map<String, ExtractionCell> cellByKey = new HashMap<>();
        for (ExtractionCell c : allCells) {
            cellByKey.put(TabularTableSnapshot.cellKey(c.getFileId(), c.getColumnId()), c);
        }

        if (tableReader != null) {
            TabularTableSnapshot snap = tableReader.loadSnapshot(pluginId, projectId, doc.getId(), documentReadService);
            return new LoadedShareTable(snap, cellByKey);
        }

        // Fallback when instantiated directly in tests without TabularTableReaderService:
        // still uses the exact same consistent multi-page entry loader & unified EffectiveCell engine!
        TabularTableReaderService.ConsistentEntryLoad loaded =
                TabularTableReaderService.loadConsistentEntries(
                        () -> docService.require(pluginId, projectId, doc.getId()), docEntries, doc, "%");
        List<ProjectFile> files = projectFiles.findByProjectId(projectId);
        Map<Long, String> playbookVersions = com.checkba.service.ai.extraction.PlaybookVersions.load(
                allCells, projectFiles, documentReadService);
        TabularTableSnapshot snap = TabularTableReaderService.assembleSnapshot(
                pluginId, projectId, loaded.doc(), loaded.entries(), files, allCells,
                Map.of(), Map.of(), documentReadService, playbookVersions);
        return new LoadedShareTable(snap, cellByKey);
    }

    /**
     * Strictly projects ONLY allowed columns, sanitized document basenames (never paths),
     * unified {@code EffectiveCell} answers (respecting lawyer edits, batch reclassifications,
     * frozen confirmed-batch values, and live staleness/confirmation validity — while NEVER leaking
     * internal lawyer notes, comments, audit logs, assignees, or user info),
     * and optional verbatim quotes (with sanitized member basename only, never internal fileIds or paths).
     */
    private Map<String, Object> buildProjectedPayload(LoadedShareTable data, List<String> selectedCols,
                                                      boolean includeQuotes, boolean approvedOnly) {
        TabularTableSnapshot snap = data.snapshot();
        Set<String> allowed = new LinkedHashSet<>(selectedCols);
        List<TabularTableSnapshot.ColumnDef> cols = new ArrayList<>();
        List<Map<String, Object>> colViews = new ArrayList<>();
        for (TabularTableSnapshot.ColumnDef c : snap.columns()) {
            if (!allowed.contains(c.id())) continue;
            cols.add(c);
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("id", c.id());
            cm.put("title", c.title());
            cm.put("type", c.type());
            colViews.add(cm);
        }

        List<Map<String, Object>> rowViews = new ArrayList<>();
        int rowIndex = 0;
        for (TabularTableSnapshot.RowEntry r : snap.activeRows()) {
            String docName = sanitizeDocumentName(r.fileName());
            Map<String, Object> projectedCells = new LinkedHashMap<>();
            boolean hasApprovedCell = false;

            for (TabularTableSnapshot.ColumnDef c : cols) {
                String k = TabularTableSnapshot.cellKey(r.fileId(), c.id());
                TabularTableSnapshot.EffectiveCell eff = snap.cell(r.fileId(), c.id());
                Map<String, Object> rawRv = snap.rawRvByKey().get(k);
                ExtractionCell rawCell = data.cellByKey().get(k);

                boolean isApproved = eff != null && (eff.lawyerEdited() || eff.lawyerConfirmed());
                if (approvedOnly && !isApproved) {
                    continue;
                }
                if (isApproved) hasApprovedCell = true;

                Map<String, Object> cellView = projectCell(c, eff, rawCell, rawRv, includeQuotes);
                if (cellView != null) {
                    projectedCells.put(c.id(), cellView);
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

    private Map<String, Object> projectCell(TabularTableSnapshot.ColumnDef col,
                                            TabularTableSnapshot.EffectiveCell eff,
                                            ExtractionCell cell,
                                            Map<String, Object> rv,
                                            boolean includeQuotes) {
        if (eff == null) return null;

        String value = null;
        String shortCode = null;
        String status = "pending";
        String reason = null;

        JsonNode valNode = cell == null ? null : readTreeSafe(cell.getValueJson());
        if (valNode != null && valNode.hasNonNull("reason")) {
            reason = valNode.get("reason").asText();
        }

        if (eff.lawyerEdited()) {
            status = "verified";
            if ("yesno".equals(col.type()) && rv != null && rv.get("short") != null) {
                shortCode = String.valueOf(rv.get("short")).trim();
                value = shortCode;
            } else {
                value = eff.effectiveValue();
            }
            // Deliberately do NOT copy rv.note (internal lawyer notes stay private)
            reason = null;
        } else if (eff.batchEdited()) {
            // Respect batch reclassification AND confirmed-after-batch value (P0-6 + P0-7)
            status = eff.lawyerConfirmed() ? "verified" : (eff.stale() ? "stale" : "ai_draft");
            if ("yesno".equals(col.type()) && rv != null && rv.get("batchShort") != null) {
                shortCode = String.valueOf(rv.get("batchShort")).trim();
                value = shortCode;
            } else {
                value = eff.effectiveValue();
            }
            // Deliberately do NOT copy rv.note or internal batchNote comments; keep AI extraction reason only
        } else if (eff.lawyerConfirmed() && rv != null
                && (rv.get("confirmedValue") != null || rv.get("confirmedShort") != null)) {
            status = "verified";
            if ("yesno".equals(col.type()) && rv.get("confirmedShort") != null) {
                shortCode = String.valueOf(rv.get("confirmedShort")).trim();
                value = shortCode;
            } else {
                value = eff.effectiveValue();
            }
        } else if (cell != null && cell.getBasis() != null && !"not_read".equals(cell.getBasis())) {
            status = eff.lawyerConfirmed() ? "verified"
                    : (eff.stale() ? "stale" : ("silent".equals(cell.getBasis()) ? "not_stated" : "ai_draft"));
            if ("silent".equals(cell.getBasis())) {
                shortCode = "none";
                value = "";
            } else if ("yesno".equals(col.type())) {
                JsonNode conflictNode = readTreeSafe(cell.getConflictJson());
                String conflictKind = (conflictNode != null && conflictNode.isObject())
                        ? conflictNode.path("kind").asText("") : "";
                boolean nonAmendedConflict = !conflictKind.isEmpty() && !"amended".equals(conflictKind);
                if (nonAmendedConflict || !cell.isVerified()
                        || valNode == null || !valNode.has("bool") || valNode.get("bool").isNull()) {
                    shortCode = "check";
                    value = "check";
                } else {
                    shortCode = valNode.get("bool").asBoolean() ? "yes" : "no";
                    value = shortCode;
                }
            } else if ("date".equals(col.type()) && valNode != null && valNode.hasNonNull("date")) {
                value = valNode.get("date").asText();
            } else if ("amount".equals(col.type()) && valNode != null && valNode.has("amount") && valNode.get("amount").isObject()) {
                JsonNode amt = valNode.get("amount");
                String cur = amt.path("currency").asText("");
                String num = amt.path("value").asText("");
                value = valNode.path("text").asText(cur.isEmpty() ? num : cur + " " + num);
            } else if (valNode != null && valNode.hasNonNull("text")) {
                value = valNode.get("text").asText();
            } else if (valNode != null && valNode.hasNonNull("choice")) {
                value = valNode.get("choice").asText();
            } else if (valNode != null && valNode.hasNonNull("date")) {
                value = valNode.get("date").asText();
            } else if (!eff.effectiveValue().isBlank()) {
                value = eff.effectiveValue();
            } else if (cell.getDetail() != null) {
                value = cell.getDetail();
            }
        } else if (eff.lawyerConfirmed()) {
            status = "verified";
            if ("yesno".equals(col.type()) && rv != null && rv.get("short") != null) {
                shortCode = String.valueOf(rv.get("short")).trim();
                value = shortCode;
            } else {
                value = eff.effectiveValue();
            }
            reason = null;
        } else {
            return null;
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("value", value == null ? "" : value);
        if (shortCode != null) m.put("short", shortCode);
        if (reason != null && !reason.isBlank()) m.put("reason", reason);
        m.put("status", status);
        if (eff.stale()) m.put("stale", true);

        if (includeQuotes && !eff.quotes().isEmpty()) {
            List<Map<String, Object>> safeQuotes = projectQuotes(eff.quotes());
            if (!safeQuotes.isEmpty()) m.put("quotes", safeQuotes);
        }
        return m;
    }

    /**
     * Projects verbatim quotes with strict field whitelist: text, optional page, and optional sanitized
     * sourceFile basename (for File Group member attribution, P1-1) — NEVER internal fileId or paths.
     */
    private List<Map<String, Object>> projectQuotes(List<TabularTableSnapshot.QuoteRef> quotes) {
        if (quotes == null || quotes.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (TabularTableSnapshot.QuoteRef q : quotes) {
            if (q == null || q.text() == null || q.text().isBlank()) continue;
            Map<String, Object> qm = new LinkedHashMap<>();
            qm.put("text", q.text());
            if (q.page() != null && q.page() > 0) qm.put("page", q.page());
            if (q.fileName() != null && !q.fileName().isBlank()) {
                qm.put("sourceFile", sanitizeDocumentName(q.fileName()));
            }
            if (q.sourceVersion() != null && !q.sourceVersion().isBlank()) {
                qm.put("sourceVersion", q.sourceVersion());
            }
            out.add(qm);
        }
        return out;
    }

    static String answerHash(ExtractionCell cell) {
        return TabularTableReaderService.answerHash(cell);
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

    private void assertNotRevokedOrExpired(TabularTableShare share, LocalDateTime now) {
        // A deleted case answers like a revoked link, so the answer does not tell that the case ever existed
        if (share.getRevokedAt() != null || !collabService.projectExists(share.getProjectId())) {
            throw TabularShareException.gone("SHARE_REVOKED",
                    LangText.of("此分享链接已被吊销", "This share link has been revoked"));
        }
        if (share.getExpiresAt() != null && share.getExpiresAt().isBefore(now)) {
            throw TabularShareException.gone("SHARE_EXPIRED",
                    LangText.of("此分享链接已过期", "This share link has expired"));
        }
    }

    private static List<String> parseSelectedColumns(Object raw, List<TabularTableSnapshot.ColumnDef> tableCols) {
        Set<String> validIds = new LinkedHashSet<>();
        for (TabularTableSnapshot.ColumnDef c : tableCols) validIds.add(c.id());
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
}
