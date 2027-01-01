// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.util.ExactLengthInputStream;
import com.checkba.util.LogSafe;
import com.checkba.model.entity.HandDeletedFile;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import com.checkba.service.CompanyNetworkBlock;
import com.checkba.service.ServerMaintenance;
import com.checkba.service.LangText;
import com.checkba.service.LocalIdentityService;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 桌面侧手机同步客户端（spec：aiworkdeck_mobile docs/specs/2026-08-20-project-sync-relay.md）。
 *
 * <p>账户已连接（本机持有 awdk_）时自动工作，零配置：
 * <ul>
 *   <li>用 awdk_ 到云中转后端换 awdt_ 设备令牌（存 ${awd.data-dir}/mobile-relay.json，0600）；</li>
 *   <li>周期把本机项目清单 {key, name} 推到云端目录（手机端「选择项目」的数据源）；</li>
 *   <li>轮询中转区取回现场影像，落到项目「现场影像/YYYY-MM-DD/」，落盘成功即 ACK
 *       （云端 ACK 后立即删 blob——落地即删）。</li>
 *   <li>跟在同一轮询节奏后响应跨设备文件传输命令（dev-board#251 B 侧）：LIST 回清单、
 *       PULL 把本机文件流式回传、PUSH 把对方投来的文件落到「跨设备文件/YYYY-MM-DD/」；
 *       命中传输往来时进入 5 秒一次的热窗口短轮询，见 {@link #pollTransferCommands()}。</li>
 *   <li>与云端保持一条 SSE「门铃」常连（dev-board#719）：收到 nudge 立刻取件，
 *       把插件里的 AI 要读的项目文件抽成文字回传（{@link #pollReferenceRequests()}）。
 *       门铃只是「快一点」，断线或旧云端不支持时全靠上面那轮 60 秒轮询兜底。</li>
 * </ul>
 *
 * <p>只在 {@code security.local-mode=true}（单机桌面版）活动：云后端与团队服务器
 * 都没有 AccountService 凭据，天然不跑，这里再加一道显式闸。
 *
 * <p>换账号守卫：state 里记录账户指纹，与 {@link AccountService#accountFingerprintOrNull()}
 * 不一致时作废缓存令牌重新桥接——平台 AI key 曾因漏掉这一步把额度记到前一个账号头上
 * （PR#334 的根因），同一形状的坑不踩第二次。
 */
@Service
@Slf4j
public class MobileRelayClientService {

    private final boolean enabled;
    private final boolean localMode;
    private final String configuredBaseUrl;
    @Autowired(required = false) private ProjectCatalogService projectCatalog;
    @Autowired(required = false) private com.checkba.repository.HandDeletedFileRepository handDeletedFiles;
    @Autowired(required = false) private com.checkba.repository.ProjectRemoteRepository projectRemotes;
    @Autowired(required = false) private com.checkba.repository.CloudConnectionRepository cloudConnections;
    @Autowired(required = false) private com.checkba.service.task.ProjectTaskService mobileTasks;
    @Autowired(required = false) private com.checkba.service.ProjectProfileService mobileProfiles;
    @Autowired(required = false) private com.checkba.service.ProjectFileAccessService mobileFileAccess;
    @Autowired(required=false) private DesktopAssistantCopyImportService assistantCopyImporter;
    @Autowired(required=false) private com.checkba.repository.DesktopAssistantCopyReceiptRepository assistantCopyReceipts;
    private final AtomicBoolean assistantCopyRunning = new AtomicBoolean();
    private final AtomicBoolean calendarSyncRunning = new AtomicBoolean();
    private final AtomicBoolean assistantSyncRunning = new AtomicBoolean();

    @Autowired(required=false) private com.checkba.version.objects.LocalVersionObjectStore versionObjectStore;
    @Autowired(required=false) private MobileDirectoryPurgeMarkers directoryPurgeMarkers;
    private final AtomicBoolean versionBackupRunning = new AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong versionBackupGeneration = new java.util.concurrent.atomic.AtomicLong();
    private volatile String versionBackupScope;
    private volatile Map<String,Object> versionBackupStatus = Map.of("state","idle","pendingObjects",0,"lastError","");

    /**
     * dev-board#2240: after a QUOTA_FULL refusal both backup workers pause instead of asking every minute.
     * The pause ends after an hour, or as soon as something that could change the answer changes: consent,
     * subscription or cloud access (the consent snapshot), history deleted on this device (pending purges),
     * or the user opening backup settings ({@link #retryCloudBackupNow()}).
     */
    private volatile QuotaPause quotaPause;
    record QuotaPause(long untilMillis, String fingerprint, String message) {}
    static final long QUOTA_BACKOFF_MS = 3_600_000L;
    /** The cloud frees the space of purged history within about a minute, so right after a purge ask again soon. */
    static final long QUOTA_RECHECK_MS = 90_000L;
    private volatile long purgeAcceptedMillis;

    /** A QUOTA_FULL answer from the cloud, with the user-facing text already built. */
    static final class QuotaFullException extends IOException {
        QuotaFullException(String message) { super(message); }
    }

    private static QuotaFullException quotaFull(JsonNode response) {
        long quota=response.path("quotaBytes").asLong(0);
        String message=quota>0 ? CloudBillingText.get("backupQuotaFull").replace("{gb}",CloudStorageQuotaService.gigabytes(quota))
                : response.path("message").asText(CloudBillingText.get("storageLimit"));
        return new QuotaFullException(message);
    }

    private static boolean isQuotaFull(JsonNode response) {
        return CloudQuotaFullException.REASON.equals(response.path("reason").asText());
    }

    /** The latest time given to anything sent, and later than the newest thing the cloud is known to have. */
    private final AtomicLong latestSource = new AtomicLong();

    /**
     * dev-board#3198: when something about to be sent was read. The clock may have been a few minutes fast and then
     * corrected; what is read after that must still count as newer. A clock set back further is simply followed: the
     * cloud does not compare such times.
     */
    private Instant sourceNow() {
        long now = System.currentTimeMillis();
        return Instant.ofEpochMilli(latestSource.updateAndGet(last -> last - now > 300_000 ? now : Math.max(now, last)));
    }

    /**
     * The cloud refused this as older than what it has. The answer reached us, so this is not a request that arrived late:
     * what was just read here is the newest there is, and is sent again with a later time.
     *
     * @return that time, or null if the answer is anything else
     */
    private Instant timeToSendAgain(HttpResponse<String> response) {
        if (response == null || response.statusCode() != 200 || response.body() == null
                || !response.body().contains(OlderSourceException.REASON)) return null;
        try {
            JsonNode answer = mapper.readTree(response.body());
            long newest = answer.path("newestSourceAt").asLong(0);
            if (newest <= 0 || !OlderSourceException.REASON.equals(answer.path("reason").asText())) return null;
            latestSource.accumulateAndGet(newest + 1, Math::max);
            return Instant.ofEpochMilli(newest + 1);
        } catch (IOException e) {
            return null;
        }
    }

    private HttpResponse<String> sendInOrder(Instant readAt, java.util.function.Function<Instant, HttpResponse<String>> send) {
        HttpResponse<String> response = send.apply(readAt);
        Instant later = timeToSendAgain(response);
        return later == null ? response : send.apply(later);
    }

    private String quotaFingerprint(JsonNode consent) {
        int purges;
        try { purges=versionObjectStore==null ? 0 : versionObjectStore.pendingCloudPurges().size(); }
        catch(IOException e) { purges=-1; }
        JsonNode access=consent.path("cloudAccess");
        // The account scope keeps one account's full quota from pausing (and labelling) another account's backups.
        return catalogAccountScope()+"|"+consent.path("enabled").asText()+"|"+consent.path("backupPaused").asText()+"|"+consent.path("subscriptionActive").asText()
                +"|"+access.path("canWrite").asText()+"|"+access.path("epoch").asText()+"|"+purges;
    }

    /** True while paused for quota; clears the pause once it expires or its fingerprint no longer matches. */
    private boolean quotaPaused(JsonNode consent) {
        QuotaPause pause=quotaPause;
        if(pause==null) return false;
        if(System.currentTimeMillis()<pause.untilMillis() && pause.fingerprint().equals(quotaFingerprint(consent))) return true;
        quotaPause=null;
        return false;
    }

    private void pauseForQuota(JsonNode consent, QuotaFullException e, int pending) {
        long now=System.currentTimeMillis();
        long wait=now-purgeAcceptedMillis<3*QUOTA_RECHECK_MS ? QUOTA_RECHECK_MS : QUOTA_BACKOFF_MS;
        quotaPause=new QuotaPause(now+wait, consent==null ? "" : quotaFingerprint(consent), e.getMessage());
        versionBackupStatus=Map.of("state","quota_full","pendingObjects",Math.max(1,pending),"lastError",e.getMessage());
        log.info("Cloud backup space full; next attempt within {} min or when consent, plan or local history changes",
                Math.max(1,wait/60_000));
    }

    /** The user opened backup settings: try again now instead of waiting out a quota pause. */
    public void retryCloudBackupNow() {
        if(quotaPause==null) return;
        quotaPause=null;
        if(active()) {
            dispatchNudge("backup", this::syncFileBackups);
            dispatchNudge("version-backup", this::syncVersionObjectBackups);
        }
    }

    /** Local authenticated proxy; cloud device tokens never enter the renderer. */
    public List<Map<String, Object>> catalog() {
        if (!active()) return List.of();
        String scope = catalogAccountScope();
        pushDirectory();
        CatalogSession session = beginCatalogSession(scope);
        try {
            HttpResponse<String> response = catalogExchange(session, "GET", "/api/mobile/catalog", null);
            if (response == null || response.statusCode() == 404) return List.of();
            if (response.statusCode() != 200) throw new IOException("Cloud catalogue unavailable");
            JsonNode data = mapper.readTree(response.body());
            if (!data.isArray()) throw new IOException("Cloud catalogue unavailable");
            List<Map<String, Object>> result = mapper.convertValue(data, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            for (Map<String, Object> item : result) {
                item.put("accountScope", scope);
                JsonNode locations = mapper.valueToTree(item.get("locations"));
                for (JsonNode location : locations) {
                    if ("desktop".equals(location.path("kind").asText()) && deviceId().equals(location.path("deviceId").asText())) {
                        Long id = parseLongOrNull(location.path("key").asText());
                        if (id != null && projectRepository.findById(id).filter(p -> localIdentityService.localUserId().equals(p.getUserId())).isPresent()) {
                            item.put("localProjectId", id);
                        }
                    }
                }
            }
            requireCatalogAccountScope(scope);
            return result;
        } catch (IOException e) { throw new IllegalStateException(LangText.of("云端项目目录暂不可用", "Cloud project catalogue is unavailable"), e); }
    }

    public String catalogAccountScope() {
        String fingerprint = accountService.accountFingerprintOrNull();
        return fingerprint == null ? "" : sha256("catalog:" + fingerprint);
    }
    public void requireCatalogAccountScope(String scope) {
        if (scope == null || scope.isBlank() || !scope.equals(catalogAccountScope())) throw new IllegalArgumentException(
                LangText.of("账户已变化，请刷新项目目录", "Account changed; refresh the project catalogue"));
    }

    private record CloudEpochSnapshot(String token,long epoch) {}
    private final java.util.concurrent.atomic.AtomicReference<CloudEpochSnapshot> cloudEpoch = new java.util.concurrent.atomic.AtomicReference<>();
    private final class CatalogSession {
        private final String scope, token;
        private Long epoch;
        CatalogSession(String scope,String token) { this.scope=scope;this.token=token; }
        String scope() { return scope; }
        String token() { return token; }
        void captureEpoch(JsonNode data) {
            JsonNode value=data.path("cloudAccess").path("epoch");
            if(value.isIntegralNumber() && epoch==null) {
                epoch=value.asLong();
                cloudEpoch.updateAndGet(old->old!=null && token.equals(old.token()) && old.epoch()>epoch ? old:new CloudEpochSnapshot(token,epoch));
            }
        }
        HttpRequest.Builder fence(HttpRequest.Builder builder) {
            return epoch==null ? builder : builder.setHeader("X-Cloud-Epoch",Long.toString(epoch));
        }
    }
    private static boolean cloudAllowed(JsonNode state,String capability) {
        return state.path("cloudAccess").isObject() ? state.path("cloudAccess").path(capability).asBoolean()
                : state.path("subscriptionActive").asBoolean();
    }
    private CatalogSession beginCatalogSession(String scope) {
        requireCatalogAccountScope(scope);
        String token = currentToken();
        requireCatalogAccountScope(scope);
        if (token == null) {
            // Q20：账户连着、只是云端中转站这会儿连不上（桥接失败）时，不能说「请先连接账户」——
            // 用户刚登录完，看到这句只会以为登录没成功
            throw new IllegalArgumentException(active()
                    ? LangText.of("暂时连不上云端服务，账户本身没有问题。请检查网络，稍后再试。",
                            "Can't reach the cloud service right now; your account is fine. Check your connection and try again later.")
                    : LangText.of("请先连接账户", "Connect your account first"));
        }
        return new CatalogSession(scope, token);
    }
    /** A catalogue operation never rebinds credentials halfway through an account switch. */
    private HttpResponse<String> catalogExchange(CatalogSession session, String method, String path, String body) {
        requireCatalogAccountScope(session.scope());
        HttpRequest.Builder builder = session.fence(request(session.token(), path)).header("X-Session-Id", session.token()).header("Content-Type", "application/json");
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        try {
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            requireCatalogAccountScope(session.scope());
            return response;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException(LangText.of("云端请求失败", "Cloud request failed"), e);
        }
    }
    private void acknowledgeCatalogTransfer(CatalogSession session, Long transferId) {
        if (transferId == null) { requireCatalogAccountScope(session.scope()); return; }
        if (!okEnvelope(catalogExchange(session, "POST", "/api/mobile/transfer/" + transferId + "/ack", "{}"))) {
            throw new IllegalStateException(LangText.of("文件已保存，收件确认待重试", "File saved; retry to confirm delivery"));
        }
    }
    public JsonNode catalogRequest(String method, String path, JsonNode body, String scope) {
        return readCatalogJson(beginCatalogSession(scope), method, path, body);
    }

    private JsonNode readCatalogJson(CatalogSession session, String method, String path, JsonNode body) {
        boolean allowed = "GET".equals(method) && (path.matches("/api/mobile/catalog/[0-9a-f-]{36}/files")
                || path.matches("/api/mobile/transfer/[0-9]+") || path.matches("/api/mobile/transfer/quote\\?bytes=[0-9]+"))
                || "POST".equals(method) && (path.equals("/api/mobile/transfer/list") || path.equals("/api/mobile/transfer/pull"));
        if (!allowed || !active()) throw new IllegalArgumentException("Invalid catalogue operation");
        try {
            HttpResponse<String> response = catalogExchange(session, method, path, body == null ? null : mapper.writeValueAsString(body));
            if (response == null || response.statusCode() != 200) throw new IOException("Cloud unavailable");
            JsonNode result = mapper.readTree(response.body());
            if (result.has("code") && result.path("code").asInt() != 0) throw new IllegalArgumentException(result.path("message").asText("Cloud request failed"));
            requireCatalogAccountScope(session.scope());
            return result;
        } catch (IOException e) { throw new IllegalStateException(LangText.of("云端请求失败", "Cloud request failed"), e); }
    }

    /** Download to a local project before acknowledging a disposable transfer. */
    public synchronized Map<String, Object> importCatalogFile(Long targetProjectId, String projectUid, String fileUid, Long transferId, String scope) {
        if (!active()) throw new IllegalArgumentException(LangText.of("请先连接账户", "Connect your account first"));
        CatalogSession session = beginCatalogSession(scope);
        Long userId = localIdentityService.localUserId();
        projectRepository.findById(targetProjectId).filter(p -> userId.equals(p.getUserId()))
                .orElseThrow(() -> new IllegalArgumentException("Project not found"));
        String name, marker, path;
        long size;
        boolean alreadyDelivered = false;
        if (transferId != null) {
            JsonNode transfer = readCatalogJson(session, "GET", "/api/mobile/transfer/" + transferId, null).path("transfer");
            alreadyDelivered = "DELIVERED".equals(transfer.path("status").asText());
            if (!alreadyDelivered && !"STAGED".equals(transfer.path("status").asText())) throw new IllegalArgumentException("Transfer is not ready");
            name = transfer.path("fileName").asText(); size = transfer.path("fileSize").asLong();
            marker = "transfer-" + transferId; path = "/api/mobile/transfer/" + transferId + "/content";
        } else {
            if (ProjectCatalogService.validUid(projectUid) == null || ProjectCatalogService.validUid(fileUid) == null) throw new IllegalArgumentException("Invalid file identity");
            JsonNode list = readCatalogJson(session, "GET", "/api/mobile/catalog/" + projectUid + "/files", null);
            JsonNode found = null;
            for (JsonNode file : list.path("files")) if (fileUid.equals(file.path("uid").asText())
                    && !file.path("isFolder").asBoolean()
                    && Set.of("cloud", "backup").contains(file.path("source").asText())) found = file;
            if (found == null) throw new IllegalArgumentException("File not found");
            name = found.path("name").asText(); size = found.path("size").asLong(); marker = fileUid;
            path = ("backup".equals(found.path("source").asText()) ? "/api/mobile/preview/catalog/" : "/api/mobile/catalog/")
                    + projectUid + "/files/" + fileUid + "/content";
        }
        String clean = name.replace('\\', '/'); clean = clean.substring(clean.lastIndexOf('/') + 1);
        int dot = clean.lastIndexOf('.');
        String stem = dot > 0 ? clean.substring(0, dot) : clean;
        String ext = dot > 0 ? clean.substring(dot) : "";
        if (stem.length() > 100) stem = stem.substring(0,100);
        String landed = stem + "-" + marker + ext;
        ProjectFile folder = projectFileService.getFilesByParent(targetProjectId, null).stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsFolder()) && "云端文件".equals(f.getName())).findFirst()
                .orElseGet(() -> projectFileService.createFolder(targetProjectId, null, "云端文件", userId));
        Map<String, String> ids = Map.of("cloudFetchId", documentOrigin() + ":" + marker);
        List<ProjectFile> fetched = projectFileService.getFilesByParent(targetProjectId, folder.getId()).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
        // 早期取回的没有编号，只有名字
        ProjectFile sameName = fetched.stream().filter(f -> landed.equals(f.getName()) && mayBeSame(f, ids)).findFirst().orElse(null);
        ProjectFile existing = fetched.stream().filter(f -> sameIds(f, ids)).findFirst().orElse(null);
        // 回执一发云端即删传输原件：只凭名字不补回执，下载后内容一致才算同一份
        if (existing == null && (transferId == null || alreadyDelivered)) existing = sameName;
        if (existing != null) {
            requireCatalogAccountScope(scope);
            if (projectCatalog != null) projectCatalog.preserveImportedFileUid(existing, fileUid);
            acknowledgeCatalogTransfer(session, transferId);
            return Map.of("fileId", existing.getId(), "projectId", targetProjectId);
        }
        if (alreadyDelivered) throw new IllegalArgumentException(LangText.of("文件已取回，请在原目标项目查找", "File was already downloaded; check the original destination project"));
        String storagePath = "projects/" + targetProjectId + "/云端文件/" + landed;
        String temp = "projects/" + targetProjectId + "/.catalog-" + UUID.randomUUID() + ".tmp";
        var store = storageServiceFactory.getStorageService();
        boolean handedOver = false;
        ProjectFile landedFile;
        try {
            requireCatalogAccountScope(scope);
            MessageDigest digest = newSha256();
            HttpRequest request = request(session.token(), path, Duration.ofMinutes(10)).header("X-Session-Id", session.token()).GET().build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream content = response.body()) {
                if (response.statusCode() != 200 || !response.headers().firstValue("Content-Type").orElse("").startsWith("application/octet-stream")) throw new IOException("Invalid file response");
                store.save(temp, new java.security.DigestInputStream(content, digest));
                if (store.load(temp).contentLength() != size) throw new IOException("File length mismatch");
            }
            String received = HexFormat.of().formatHex(digest.digest());
            // 核对账户放在移到位之前：不通过时项目里什么都没变
            requireCatalogAccountScope(scope);
            landedFile = sameName != null && holds(store, sameName.getFilePath(), received)
                    ? claim(targetProjectId, sameName, ids) : null;
            if (landedFile == null) {
                handedOver = true;
                landedFile = placeAndRegister(store, targetProjectId, folder.getId(), landed, storagePath,
                        fileTypeOf(landed, "bin"), size, ids, temp, received, userId);
            }
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException(LangText.of("取回失败，请重试", "Download failed; please retry"), e);
        } finally {
            if (!handedOver) deleteTemporary(store, temp);
        }
        requireCatalogAccountScope(scope);
        if (projectCatalog != null) projectCatalog.preserveImportedFileUid(landedFile, fileUid);
        acknowledgeCatalogTransfer(session, transferId);
        return Map.of("fileId", landedFile.getId(), "projectId", targetProjectId);
    }

    /** Consent belongs to the connected account, never to this installation. */
    /**
     * 本账户在云端服务器上的 AI 单独同意（dev-board#2650）：GET 查、POST 同意、DELETE 不同意。没有连着账户返回 null。
     * {@code scope} = 开始回答时的 {@link #catalogAccountScope()}：中途换了账户就抛，不把一个人的回答记到另一个人名下。
     */
    public JsonNode aiConsent(String method, String scope) {
        if (!active()) return null;
        try {
            HttpResponse<String> response = catalogExchange(beginCatalogSession(scope), method, "/api/ai/cross-border-consent", null);
            JsonNode data = response.statusCode() == 200 ? mapper.readTree(response.body()) : null;
            if (data == null || !data.path("applies").isBoolean()) throw new IOException("Consent request failed");
            return data;
        } catch (IOException e) {
            throw new IllegalStateException(LangText.of("云端请求失败", "Cloud request failed"), e);
        }
    }

    public JsonNode backupConsent() { return backupConsent(false); }

    /** {@code retry}: the user opened backup settings (not the 60 s background refresh). */
    public JsonNode backupConsent(boolean retry) {
        if (!active()) return mapper.createObjectNode().put("available", false);
        if (retry) retryCloudBackupNow();
        String scope = catalogAccountScope();
        JsonNode result = readConsent(beginCatalogSession(scope));
        ObjectNode out = (ObjectNode) result.deepCopy();
        out.put("accountScope", scope);
        out.put("available", true);
        out.set("objectBackup",mapper.valueToTree(scope.equals(versionBackupScope) ? versionBackupStatus
                : Map.of("state","idle","pendingObjects",0,"lastError","")));
        MissingBackups missing = missingBackups;
        List<String> keys = missing != null && scope.equals(missing.scope()) && out.path("enabled").asBoolean()
                ? missing.keys() : List.of();
        out.put("missingBackups", keys.size());
        out.put("missingBackupsKey", keys.isEmpty() ? "" : keys.size() + "-" + Integer.toHexString(keys.hashCode()));
        return out;
    }

    /**
     * Every read of the backup consent goes through here. Without {@code backupRead=1} the cloud takes this for an old
     * desktop and answers {@code canWrite=false} on accounts that never connected usage billing, paid plan or not.
     */
    private JsonNode readConsent(CatalogSession session) {
        return backupJson(session, "GET", "/api/mobile/backup-consent?backupRead=1", null);
    }

    public JsonNode setBackupConsent(boolean enabled, String version, String scope) {
        if (!enabled) { versionBackupGeneration.incrementAndGet(); missingBackups = null; }
        quotaPause = null;
        CatalogSession session = beginCatalogSession(scope);
        ObjectNode body = mapper.createObjectNode().put("enabled", enabled).put("consentVersion", version);
        JsonNode result = backupJson(session, "PUT", "/api/mobile/backup-consent?backupRead=1", body);
        if (enabled) {
            dispatchNudge("backup", this::syncFileBackups);
            dispatchNudge("version-backup", this::syncVersionObjectBackups);
        }
        return result;
    }

    private JsonNode backupJson(CatalogSession session, String method, String path, JsonNode body) {
        try {
            return backupJson(session, catalogExchange(session, method, path,
                    body == null ? null : mapper.writeValueAsString(body)));
        } catch (IOException e) {
            throw new IllegalStateException(LangText.of("云备份暂不可用，请重试", "Cloud backup is unavailable; please retry"), e);
        }
    }

    private JsonNode backupJson(CatalogSession session, HttpResponse<String> response) {
        try {
            if (response.statusCode() != 200) throw new IOException("Backup request failed");
            JsonNode data = mapper.readTree(response.body());
            if (!data.isObject() || data.path("code").asInt(0) != 0)
                throw new IOException("Backup request failed");
            session.captureEpoch(data);
            return data;
        } catch (IOException e) {
            throw new IllegalStateException(LangText.of("云备份暂不可用，请重试", "Cloud backup is unavailable; please retry"), e);
        }
    }

    // dev-board#3198: after failed rounds the scheduled ones wait longer and at different moments on every computer
    private final com.checkba.service.BackgroundRetry backupRetry = new com.checkba.service.BackgroundRetry(120_000, 600_000);
    private final com.checkba.service.BackgroundRetry versionBackupRetry = new com.checkba.service.BackgroundRetry(120_000, 600_000);
    private final com.checkba.service.BackgroundRetry calendarRetry = new com.checkba.service.BackgroundRetry(120_000, 600_000);

    @Scheduled(initialDelay = 75_000, fixedDelay = 60_000)
    public void scheduleFileBackups() {
        if (active()) {
            if (backupRetry.due()) dispatchNudge("backup", this::syncFileBackups);
            if (versionBackupRetry.due()) dispatchNudge("version-backup", this::syncVersionObjectBackups);
        }
    }

    /** A sharing request may never silently override the account's file backup decision. */
    public void requireVersionObjectCloudConsent() {
        try {
            JsonNode consent=backupConsent();
            if(!consent.path("enabled").asBoolean() || !cloudAllowed(consent,"canWrite"))
                throw new IllegalStateException("consent");
        } catch(RuntimeException e) {
            throw com.checkba.version.VersionException.userFacing(CloudBillingText.get("versionsBackupNeeded"));
        }
    }

    private static String versionBackupError(JsonNode response) {
        String message=response.path("message").asText("");
        if(message.contains("空间") || message.toLowerCase(java.util.Locale.ROOT).contains("storage is full"))
            return LangText.of("云端空间不足，本地版本已保留；释放空间后会自动重试",
                    "Cloud storage is full. Local versions are safe; synchronization will retry after space is available");
        return LangText.of("大文件版本备份未完成，本地版本已保留，将自动重试",
                "Large-file backup is incomplete. Local versions are safe; synchronization will retry");
    }

    private JsonNode versionObjectResponse(HttpResponse<String> response) throws IOException {
        if(response.statusCode()==404) throw new IOException(LangText.of(
                "云端暂不支持大文件版本备份，本地版本已保留", "The server does not yet support large-file version backup. Local versions are safe"));
        if(response.statusCode()!=200) throw new IOException(LangText.of(
                "云端连接暂不可用，本地版本已保留，将自动重试", "Cloud connection is unavailable. Local versions are safe; synchronization will retry"));
        JsonNode result=mapper.readTree(response.body());
        if(result.isObject() && isQuotaFull(result)) throw quotaFull(result);
        if(!result.isObject() || result.path("code").asInt(0)!=0) throw new IOException(versionBackupError(result));
        return result;
    }

    private JsonNode versionObjectJson(CatalogSession session,String method,String path) throws IOException {
        return versionObjectResponse(catalogExchange(session,method,path,null));
    }

    private void requireVersionBackupActive(CatalogSession session,long generation) {
        requireCatalogAccountScope(session.scope());
        if(generation!=versionBackupGeneration.get()) throw new java.util.concurrent.CancellationException();
        JsonNode consent=readConsent(session);
        if(!consent.path("enabled").asBoolean() || !cloudAllowed(consent,"canWrite")
                || (session.epoch!=null && consent.path("cloudAccess").path("epoch").asLong(-1)!=session.epoch)
                || generation!=versionBackupGeneration.get()) throw new java.util.concurrent.CancellationException();
    }

    /** Explicit recovery only: no downloads from save/status paths; import publishes after whole-object verification. */
    public void restoreVersionObject(long projectId,com.checkba.version.objects.LocalVersionObjectStore.ObjectRef ref) throws IOException {
        if(!active() || versionObjectStore==null) throw new IOException(LangText.of("云备份暂不可用","Cloud backup unavailable"));
        Project project=projectRepository.findById(projectId).orElseThrow(()->new IllegalArgumentException("Project not found"));
        if(!Objects.equals(project.getUserId(),localIdentityService.localUserId())) throw new IllegalArgumentException("Project not found");
        CatalogSession session=beginCatalogSession(catalogAccountScope());
        String query="?deviceId="+queryValue(deviceId())+"&projectKey="+projectId;
        String base="/api/mobile/backup/version-objects/"+ref.sha256();
        JsonNode status=versionObjectJson(session,"GET",base+query+"&size="+ref.size());
        if(!status.path("complete").asBoolean() || !ref.sha256().equals(status.path("sha256").asText())
                || status.path("size").asLong(-1)!=ref.size()) throw new IOException("Version object backup is incomplete");
        List<String> directHosts=com.checkba.brand.BrandConfig.get().fileDownloadHosts(
                com.checkba.version.OfficialCloudEndpoint.siteOf(accountService.connectionSnapshot().baseUrl()));
        boolean tryDirect=!directHosts.isEmpty();
        Path temporary=Files.createTempFile("awd-version-restore-",".part");
        try {
            try(OutputStream output=Files.newOutputStream(temporary)) {
                byte[] buffer=new byte[65536];
                for(int index=0;index<MobileVersionObjectService.partCount(ref.size());index++) {
                    requireCatalogAccountScope(session.scope());
                    long expected=Math.min(MobileVersionObjectService.PART_BYTES,ref.size()-index*MobileVersionObjectService.PART_BYTES);
                    if(tryDirect) {
                        DirectPart direct=directPart(session,base+"/parts/"+index+"/direct"+query,directHosts,expected,output);
                        if(direct==DirectPart.WRITTEN) continue;
                        tryDirect=direct!=DirectPart.NOT_OFFERED;
                    }
                    HttpRequest request=request(session.token(), base+"/parts/"+index+query,Duration.ofMinutes(10))
                            .header("X-Session-Id",session.token()).GET().build();
                    HttpResponse<InputStream> response;
                    try {response=http.send(request,HttpResponse.BodyHandlers.ofInputStream());}
                    catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
                    try(InputStream input=new com.checkba.util.DeadlineInputStream(response.body(), Duration.ofSeconds(90))) {
                        requireCatalogAccountScope(session.scope());
                        if(response.statusCode()!=200 || !response.headers().firstValue("Content-Type").orElse("").startsWith("application/octet-stream")
                                || response.headers().firstValueAsLong("Content-Length").orElse(-1)!=expected)
                            throw new IOException("Version object download rejected");
                        long count=0;int n;
                        while((n=input.read(buffer))!=-1) {
                            requireCatalogAccountScope(session.scope());
                            count+=n;if(count>expected) throw new IOException("Version object download length mismatch");
                            output.write(buffer,0,n);
                        }
                        if(count!=expected) throw new IOException("Version object download truncated");
                    }
                }
            }
            requireCatalogAccountScope(session.scope());
            try(InputStream input=Files.newInputStream(temporary)){versionObjectStore.importObject(projectId,ref,input);}
        } finally {Files.deleteIfExists(temporary);}
    }

    private enum DirectPart { WRITTEN, FAILED, NOT_OFFERED }

    /**
     * dev-board#2939：先试从对象存储直接取这一块。落在自己的临时文件里，长度与校验和都对了才接到 output 后面；
     * 没取成时 output 一个字节都没动，调用方照旧经服务器取。账户换了、接到 output 时写失败，都照样抛出。
     */
    private DirectPart directPart(CatalogSession session,String path,List<String> hosts,long expected,OutputStream output) throws IOException {
        String site=tokenBaseUrl(session.token());
        if(!directDownloads.mayTry(site)) return DirectPart.NOT_OFFERED;
        Path part=null;
        try {
            try {
                HttpResponse<String> response=catalogExchange(session,"GET",path,null);
                if(response.statusCode()==404) {directDownloads.unsupported(site);return DirectPart.NOT_OFFERED;}
                JsonNode offer=versionObjectResponse(response);
                if(!offer.path("direct").asBoolean()) return DirectPart.NOT_OFFERED;
                if(offer.path("size").asLong(-1)!=expected) throw new IOException("Direct download offer does not match");
                part=directDownloads.newPart();
                directDownloads.fetch(offer.path("url").asText(),hosts,part,expected,offer.path("sha256").asText(),
                        ()->requireCatalogAccountScope(session.scope()));
                directDownloads.succeeded(site);
            } catch(IOException|IllegalStateException e) {
                directDownloads.failed(site);
                log.info("Direct download of a history part failed, using the server instead: {}",LogSafe.why(e));
                return DirectPart.FAILED;
            }
            requireCatalogAccountScope(session.scope());
            Files.copy(part,output);
            return DirectPart.WRITTEN;
        } finally {if(part!=null) Files.deleteIfExists(part);}
    }

    /**
     * dev-board#2028: history deleted on this device (history turned off, project deleted) is purged from the
     * cloud. A failure keeps the marker for the next run and never blocks other uploads: purging is per project,
     * and if a re-enabled project's new objects get purged along the way, the loop below re-uploads them.
     */
    private void purgeDeletedHistory(CatalogSession session) {
        List<Long> pending;
        try { pending=versionObjectStore.pendingCloudPurges(); }
        catch(IOException e) { log.warn("Version history purge list unreadable: {}", e.toString()); return; }
        for(Long projectId:pending) {
            try {
                requireCatalogAccountScope(session.scope());
                HttpResponse<String> response=catalogExchange(session,"DELETE","/api/mobile/backup/version-objects?deviceId="
                        +queryValue(deviceId())+"&projectKey="+projectId,null);
                if(response.statusCode()!=200) {
                    log.info("Cloud copies of deleted history not purged yet (HTTP {}), will retry: project={}",response.statusCode(),projectId);
                    continue;
                }
                versionObjectStore.clearCloudPurge(projectId);
                purgeAcceptedMillis=System.currentTimeMillis();
                log.info("Cloud copies of deleted history queued for deletion: project={} rows={}",projectId,
                        mapper.readTree(response.body()).path("pendingDeletion").asInt(-1));
            } catch(IOException|RuntimeException e) {
                if(e instanceof java.util.concurrent.CancellationException c) throw c;
                log.info("Cloud copies of deleted history not purged yet, will retry: project={} ({})",projectId,LogSafe.why(e));
            }
        }
    }

    /** Independent worker: immutable bytes are uploaded only after affirmative remote consent. */
    void syncVersionObjectBackups() {
        if(!active() || versionObjectStore==null || !versionBackupRunning.compareAndSet(false,true)) return;
        int pending=0;
        long generation=versionBackupGeneration.get();
        JsonNode consent=null;
        boolean ok=true;
        try {
            CatalogSession session=beginCatalogSession(catalogAccountScope());
            versionBackupScope=session.scope();
            consent=readConsent(session);
            if(!consent.path("enabled").asBoolean() || !cloudAllowed(consent,"canWrite")) {
                // dev-board#2265: after a plan ends nothing new is uploaded, but history deleted here still leaves the cloud.
                if(consent.path("enabled").asBoolean()) purgeDeletedHistory(session);
                versionBackupStatus=Map.of("state","disabled","pendingObjects",0,"lastError","");return;
            }
            if(quotaPaused(consent)) {
                // Still send pending history deletions: they free the space this pause is waiting for, and a
                // completed one changes the fingerprint so the next run tries the upload again.
                requireCatalogAccountScope(session.scope());
                purgeDeletedHistory(session);
                return; // status stays quota_full with its message
            }
            pushDirectory();requireCatalogAccountScope(session.scope());
            purgeDeletedHistory(session);
            record LocalObject(long projectId,com.checkba.version.objects.LocalVersionObjectStore.ObjectRef ref) {}
            List<LocalObject> local=new ArrayList<>();
            for(Project project:projectRepository.findByUserIdOrderByCreatedAtDesc(localIdentityService.localUserId())) {
                if(project.isLooseFileWorkspace() || project.isAssistantWorkspace()) continue;
                for(var ref:versionObjectStore.list(project.getId())) local.add(new LocalObject(project.getId(),ref));
            }
            pending=local.size();
            versionBackupStatus=Map.of("state","syncing","pendingObjects",pending,"lastError","");
            for(var object:local) {
                requireCatalogAccountScope(session.scope());
                var ref=object.ref();
                String query="?deviceId="+queryValue(deviceId())+"&projectKey="+object.projectId()+"&size="+ref.size();
                String base="/api/mobile/backup/version-objects/"+ref.sha256();
                JsonNode remote=versionObjectJson(session,"GET",base+query);
                if(!remote.path("complete").asBoolean()) {
                    Set<Integer> uploaded=new java.util.HashSet<>();
                    for(JsonNode part:remote.path("parts")) uploaded.add(part.asInt());
                    requireVersionBackupActive(session,generation);
                    try(InputStream input=versionObjectStore.open(object.projectId(),ref.sha256())) {
                        for(int index=0;index<MobileVersionObjectService.partCount(ref.size());index++) {
                            requireVersionBackupActive(session,generation);
                            int length=(int)Math.min(MobileVersionObjectService.PART_BYTES,
                                    ref.size()-index*MobileVersionObjectService.PART_BYTES);
                            if(uploaded.contains(index)) {input.skipNBytes(length);continue;}
                            byte[] bytes=input.readNBytes(length);
                            if(bytes.length!=length) throw new IOException("Local version object is incomplete");
                            String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                            requireCatalogAccountScope(session.scope());
                            if(generation!=versionBackupGeneration.get()) throw new java.util.concurrent.CancellationException();
                            HttpRequest request=session.fence(request(session.token(), base+"/parts/"+index+query+"&partSha="+hash,Duration.ofMinutes(10)))
                                    .header("X-Session-Id",session.token()).header("Content-Type","application/octet-stream")
                                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
                            JsonNode result=versionObjectResponse(http.send(request,HttpResponse.BodyHandlers.ofString()));
                            requireCatalogAccountScope(session.scope());
                            if(!hash.equals(result.path("sha256").asText()) || result.path("size").asLong(-1)!=length)
                                throw new IOException("Version object upload verification failed");
                        }
                    }
                    requireVersionBackupActive(session,generation);
                    HttpRequest finish=session.fence(request(session.token(), base+"/complete"+query,Duration.ofMinutes(10)))
                            .header("X-Session-Id",session.token()).POST(HttpRequest.BodyPublishers.noBody()).build();
                    JsonNode completed=versionObjectResponse(http.send(finish,HttpResponse.BodyHandlers.ofString()));
                    requireCatalogAccountScope(session.scope());
                    if(!completed.path("complete").asBoolean() || !ref.sha256().equals(completed.path("sha256").asText()))
                        throw new IOException("Version object completion was not confirmed");
                }
                versionBackupStatus=Map.of("state","syncing","pendingObjects",--pending,"lastError","");
            }
            versionBackupStatus=Map.of("state","synced","pendingObjects",0,"lastError","");
        } catch(Exception e) {
            if(e instanceof java.util.concurrent.CancellationException) {
                versionBackupStatus=Map.of("state","disabled","pendingObjects",Math.max(0,pending),"lastError","");return;
            }
            if(e instanceof QuotaFullException full) { pauseForQuota(consent,full,pending); return; }
            ok=false;
            if(e instanceof InterruptedException) Thread.currentThread().interrupt();
            String message=e instanceof IOException && e.getMessage()!=null
                    && (e.getMessage().contains("本地版本") || e.getMessage().contains("Local versions")) ? e.getMessage()
                    : LangText.of("大文件版本同步暂不可用，本地版本已保留，将自动重试",
                            "Large-file synchronization is unavailable. Local versions are safe; synchronization will retry");
            versionBackupStatus=Map.of("state","pending","pendingObjects",Math.max(1,pending),"lastError",message);
            log.warn("Version object backup incomplete; local objects retained ({})",e.getClass().getSimpleName());
        } finally {versionBackupRetry.done(ok);versionBackupRunning.set(false);}
    }

    /** Separate worker: large backups cannot block the camera inbox or desktop heartbeat. */
    private final AtomicBoolean backupRunning = new AtomicBoolean();

    void syncFileBackups() {
        if (!active() || !backupRunning.compareAndSet(false, true)) return;
        JsonNode consent = null;
        boolean ok = true;
        try {
            CatalogSession session = beginCatalogSession(catalogAccountScope());
            consent = readConsent(session);
            if (!consent.path("enabled").asBoolean()) return;
            // Before the plan and quota checks: deleting needs neither, and it frees the space a paused upload waits for.
            Map<String, JsonNode> previous = reconcileBackups(session);
            if (!cloudAllowed(consent,"canWrite") || quotaPaused(consent)) return;
            pushDirectory();
            requireCatalogAccountScope(session.scope());
            String device = deviceId();
            for (Project project : projectRepository.findByUserIdOrderByCreatedAtDesc(localIdentityService.localUserId())) {
                if (project.isLooseFileWorkspace() || project.isAssistantWorkspace()) continue;
                requireCatalogAccountScope(session.scope());
                String projectKey = project.getId().toString();
                Instant listedAt = sourceNow(); // before reading: a late request must not pass for a newer one
                List<ProjectFile> tree = projectFileService.getFileTree(project.getId());
                Map<Long, ProjectFile> byId = new HashMap<>();
                for (ProjectFile file : tree) if (file.getId() != null) byId.put(file.getId(), file);
                ObjectNode manifest = mapper.createObjectNode().put("deviceId", device).put("projectKey", projectKey);
                ArrayNode entries = manifest.putArray("files");
                for (ProjectFile file : tree) {
                    boolean folder = Boolean.TRUE.equals(file.getIsFolder());
                    // Metadata may include unsupported files; bytes never leave this machine.
                    ObjectNode entry = entries.addObject();
                    entry.put("id", file.getId().toString());
                    String uid = projectCatalog != null ? projectCatalog.ensureFileUid(file) : file.getUid();
                    entry.put("uid", uid); entry.put("name", file.getName());
                    entry.put("path", listEntryPath(file, byId)); entry.put("isFolder", folder);
                    entry.put("parentId", file.getParentId() == null ? null : file.getParentId().toString());
                    entry.put("size", file.getFileSize() == null ? 0L : file.getFileSize());
                    // The copy stays for the lawyer's phone; the phone assistant must not read it (dev-board#2801)
                    if (!com.checkba.service.ProjectFileAccessService.canAiRead(file)) entry.put("aiBlocked", true);
                }
                manifest.put("totalCount", entries.size());
                backupJson(session, sendInOrder(listedAt, at -> catalogExchange(session, "PUT", "/api/mobile/backup/manifest",
                        manifest.put("sourceUpdatedAt", at.toString()).toString())));
                for (ProjectFile file : tree) {
                    if (Boolean.TRUE.equals(file.getIsFolder()) || !MobilePreviewPolicy.supports(file.getName())) continue;
                    if (file.getFilePath() == null) continue;
                    String identity = projectKey + ":" + file.getId();
                    // C12: e.g. a colleague's 「仅在 X 的电脑上」 placeholder has no bytes here. Skip it instead of
                    // aborting the whole run every minute.
                    // Ask first: load() logs an ERROR for a missing file (lane C r3: one per minute); the catch is
                    // only for a file removed between the two calls.
                    var storage = storageServiceFactory.getStorageService();
                    if (!storage.exists(file.getFilePath())) continue;
                    org.springframework.core.io.Resource resource;
                    try { resource = storage.load(file.getFilePath()); }
                    catch (com.checkba.storage.StorageException missing) { continue; }
                    long size = resource.contentLength();
                    if (size > MobileTransferService.MAX_TRANSFER_BYTES) continue;
                    JsonNode old = previous.get(identity);
                    Instant fileReadAt = sourceNow();
                    MessageDigest digest = MessageDigest.getInstance("SHA-256");
                    try (InputStream input = resource.getInputStream()) {
                        byte[] buffer = new byte[65536]; int count;
                        while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
                    }
                    String hash = HexFormat.of().formatHex(digest.digest());
                    String path = listEntryPath(file, byId);
                    if (old != null && hash.equals(old.path("sha256").asText())
                            && path.equals(old.path("path").asText()) && file.getName().equals(old.path("name").asText())) continue;
                    String uid = projectCatalog != null ? projectCatalog.ensureFileUid(file) : file.getUid();
                    if (ProjectCatalogService.validUid(uid) == null) continue;
                    String query = "?deviceId=" + queryValue(device) + "&projectKey=" + queryValue(projectKey)
                            + "&fileId=" + file.getId() + "&uid=" + queryValue(uid)
                            + "&name=" + queryValue(file.getName()) + "&path=" + queryValue(path) + "&sha256=" + hash;
                    if (file.getParentId() != null) query += "&parentId=" + file.getParentId();
                    HttpResponse<String> response = uploadBackup(session, query, file.getName(), resource, fileReadAt);
                    Instant later = timeToSendAgain(response);
                    if (later != null) response = uploadBackup(session, query, file.getName(), resource, later);
                    if (response.statusCode() != 200) throw new IOException("Backup upload rejected");
                    JsonNode result = mapper.readTree(response.body());
                    if (isQuotaFull(result)) throw quotaFull(result);
                    if (result.path("code").asInt(0) != 0 || !hash.equals(result.path("sha256").asText()))
                        throw new IOException("Backup upload rejected");
                }
            }
        } catch (Exception e) {
            if (e instanceof QuotaFullException full) { pauseForQuota(consent, full, 1); return; }
            ok = false;
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Cloud file backup incomplete; will retry on next scheduled check ({})", e.getClass().getSimpleName());
        } finally { backupRetry.done(ok); backupRunning.set(false); }
    }

    private HttpResponse<String> uploadBackup(CatalogSession session, String query, String name,
            org.springframework.core.io.Resource resource, Instant readAt) throws IOException, InterruptedException {
        requireCatalogAccountScope(session.scope());
        String boundary = MultipartBody.newBoundary();
        try (InputStream input = resource.getInputStream()) {
            HttpRequest req = session.fence(request(session.token(), "/api/mobile/backup/files" + query
                            + "&sourceUpdatedAt=" + queryValue(readAt.toString()), Duration.ofMinutes(10)))
                    .header("X-Session-Id", session.token())
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .PUT(MultipartBody.filePublisher(boundary, "file", name, input)).build();
            HttpResponse<String> response = http.send(req, HttpResponse.BodyHandlers.ofString());
            requireCatalogAccountScope(session.scope());
            return response;
        }
    }

    private void deleteFileBackup(CatalogSession session, String device, JsonNode backup) {
        String path = "/api/mobile/backup/files?deviceId=" + queryValue(device)
                + "&projectKey=" + queryValue(backup.path("projectKey").asText())
                + "&fileId=" + queryValue(backup.path("id").asText()) + "&sourceUpdatedAt=";
        backupJson(session, sendInOrder(sourceNow(), at -> catalogExchange(session, "DELETE", path + queryValue(at.toString()), null)));
    }

    /** Backups nobody deleted in the app whose file is not on this computer. The user decides about them. */
    private volatile MissingBackups missingBackups;

    private record MissingBackups(String scope, List<String> keys) {}

    /** {@code deletedByHand}: with the record that proves it. */
    private record BackupScan(Map<String, JsonNode> all, Map<String, List<HandDeletedFile>> deletedByHand,
                              List<HandDeletedFile> outdated, Map<String, String> missing) {}

    private static String backupKey(JsonNode backup) {
        return backup.path("projectKey").asText() + ":" + backup.path("id").asText();
    }

    /**
     * dev-board#3025, with and without a plan: not on the disk is not the same as deleted. A drive can be unplugged, a
     * folder half copied or moved to iCloud, an index rebuilt. So a backup leaves the cloud only if the user deleted the
     * file in the app ({@link com.checkba.service.ProjectFileService#deleteByHand}); every other one stays and is
     * reported as missing. One failed listing ends the run with nothing deleted. Deleting a whole project has its own
     * purge marker ({@link #purgeDeletedDirectoryEntries}).
     *
     * @return the backups still in the cloud, by project and file number
     */
    private Map<String, JsonNode> reconcileBackups(CatalogSession session) throws IOException {
        BackupScan scan = scanBackups(session);
        if (!scan.outdated().isEmpty()) handDeletedFiles.deleteAll(scan.outdated());
        for (var entry : scan.deletedByHand().entrySet()) {
            deleteFileBackup(session, deviceId(), scan.all().remove(entry.getKey()));
            // Done. Were the backup ever brought back in the cloud, it must not be deleted a second time.
            handDeletedFiles.deleteAll(entry.getValue());
            quotaPause = null;
        }
        missingBackups = new MissingBackups(session.scope(), scan.missing().keySet().stream().sorted().toList());
        return scan.all();
    }

    private BackupScan scanBackups(CatalogSession session) throws IOException {
        // Before the files: a file seen below was restored after the record was made, never the other way round.
        List<HandDeletedFile> records = handDeletedFiles == null ? List.of() : handDeletedFiles.findAll();
        Map<String, JsonNode> all = new LinkedHashMap<>();
        for (JsonNode file : backupJson(session, "GET", "/api/mobile/backup/files?deviceId=" + queryValue(deviceId()), null).path("files"))
            all.put(backupKey(file), file);
        Map<String, Project> projects = new LinkedHashMap<>();
        Map<String, List<ProjectFile>> byUid = new HashMap<>();
        Map<String, ProjectFile> byKey = new HashMap<>();
        Set<String> live = new HashSet<>();
        for (Project project : projectRepository.findByUserIdOrderByCreatedAtDesc(localIdentityService.localUserId())) {
            projects.put(project.getId().toString(), project);
            for (ProjectFile file : projectFileService.filesIncludingRecycled(project.getId())) {
                byKey.put(project.getId() + ":" + file.getId(), file);
                if (file.getUid() == null) continue;
                byUid.computeIfAbsent(file.getUid(), uid -> new ArrayList<>()).add(file);
                if (!Boolean.TRUE.equals(file.getIsDeleted())) live.add(project.getId() + ":" + file.getUid());
            }
        }
        Set<String> beingDeleted = new HashSet<>();
        if (directoryPurgeMarkers != null) for (Long id : directoryPurgeMarkers.pending()) beingDeleted.add(id.toString());

        Map<String, List<HandDeletedFile>> proof = new HashMap<>();
        List<HandDeletedFile> outdated = new ArrayList<>();
        for (HandDeletedFile record : records) {
            String key = record.getProjectId() + ":" + record.getFileUid();
            if (live.contains(key)) outdated.add(record);
            else proof.computeIfAbsent(key, k -> new ArrayList<>()).add(record);
        }
        Map<String, List<HandDeletedFile>> deletedByHand = new LinkedHashMap<>();
        Map<String, String> missing = new LinkedHashMap<>();
        Map<String, Set<String>> pathsHere = new HashMap<>();
        for (var entry : all.entrySet()) {
            JsonNode backup = entry.getValue();
            String projectKey = backup.path("projectKey").asText(), uid = backup.path("uid").asText("");
            if (beingDeleted.contains(projectKey)) continue;
            List<HandDeletedFile> byHand = uid.isEmpty() ? null : proof.get(projectKey + ":" + uid);
            if (byHand != null) { deletedByHand.put(entry.getKey(), byHand); continue; }
            ProjectFile numbered = byKey.get(entry.getKey());
            if (uid.isEmpty() ? numbered != null && onDisk(numbered)
                    : byUid.getOrDefault(uid, List.of()).stream().anyMatch(this::onDisk)) continue;
            // A drive that was away comes back under new numbers: the same place in the same project.
            Project project = projects.get(projectKey);
            if (project != null && pathsHere.computeIfAbsent(projectKey, k -> livePaths(project)).contains(backup.path("path").asText())) continue;
            missing.put(entry.getKey(), project == null ? "" : project.getName());
        }
        return new BackupScan(all, deletedByHand, outdated, missing);
    }

    private boolean onDisk(ProjectFile file) {
        return file.getFilePath() != null && storageServiceFactory.getStorageService().exists(file.getFilePath());
    }

    private Set<String> livePaths(Project project) {
        List<ProjectFile> tree = projectFileService.getFileTree(project.getId());
        Map<Long, ProjectFile> byId = new HashMap<>();
        for (ProjectFile file : tree) byId.put(file.getId(), file);
        Set<String> paths = new HashSet<>();
        for (ProjectFile file : tree) if (!Boolean.TRUE.equals(file.getIsFolder()) && onDisk(file)) paths.add(listEntryPath(file, byId));
        return paths;
    }

    /** What the user is asked about, looked up now: a drive may have come back since the last run. */
    public Map<String, Object> missingBackups() {
        return missingBackups(beginCatalogSession(catalogAccountScope()));
    }

    private Map<String, Object> missingBackups(CatalogSession session) {
        BackupScan scan = scanEnabledBackups(session);
        missingBackups = new MissingBackups(session.scope(), scan.missing().keySet().stream().sorted().toList());
        List<Map<String, Object>> files = new ArrayList<>();
        scan.missing().forEach((key, projectName) -> {
            JsonNode backup = scan.all().get(key);
            files.add(Map.of("projectKey", backup.path("projectKey").asText(), "id", backup.path("id").asText(),
                    "sha256", backup.path("sha256").asText(), "path", backup.path("path").asText(),
                    "projectName", projectName, "size", backup.path("size").asLong()));
        });
        return Map.of("accountScope", session.scope(), "files", files);
    }

    private BackupScan scanEnabledBackups(CatalogSession session) {
        try {
            if (!readConsent(session).path("enabled").asBoolean())
                return new BackupScan(Map.of(), Map.of(), List.of(), Map.of());
            return scanBackups(session);
        } catch (IOException e) {
            throw new IllegalStateException(LangText.of("云端请求失败", "Cloud request failed"), e);
        }
    }

    /** Deletes the listed backups, except those whose file has turned up or whose copy has changed since the user looked. */
    public Map<String, Object> deleteMissingBackups(String scope, JsonNode files) {
        CatalogSession session = beginCatalogSession(scope);
        BackupScan scan = scanEnabledBackups(session);
        for (JsonNode file : files) {
            JsonNode backup = scan.missing().containsKey(backupKey(file)) ? scan.all().get(backupKey(file)) : null;
            if (backup != null && backup.path("sha256").asText().equals(file.path("sha256").asText()))
                deleteFileBackup(session, deviceId(), backup);
        }
        quotaPause = null;
        return missingBackups(session);
    }

    private static String queryValue(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Long cloudProjectId(Project project) {
        if (projectRemotes == null || cloudConnections == null) return null;
        return projectRemotes.findByProjectId(project.getId()).flatMap(remote ->
                cloudConnections.findById(remote.getConnectionId()).filter(connection ->
                        project.getUserId().equals(connection.getUserId()) &&
                        relayBaseUrl(accountService.connectionSnapshot().baseUrl()).equals(connection.getServerUrl().replaceAll("/+$", "")))
                        .map(connection -> parseLongOrNull(remote.getRemoteProjectId()))).orElse(null);
    }
    private final AccountService accountService;
    private final LocalIdentityService localIdentityService;
    private final ProjectRepository projectRepository;
    private final ProjectFileService projectFileService;
    @Autowired(required=false) private MobileCaptureMoveFiles captureMoveFiles;
    @Autowired private DocumentMirrorWriter documentMirror;
    @Autowired private com.checkba.service.LocalProjectService localProjects;
    @Autowired(required=false) private MobileCaptureOrganizationService captureOrganization;
    /** 「录音自动转写并生成笔录」（dev-board#1888）：开关关闭时它什么都不做；@Lazy 免得把转写链路拉进本类的启动顺序。 */
    @Autowired(required=false) @org.springframework.context.annotation.Lazy
    private com.checkba.service.meeting.MeetingAutoInterviewService autoInterview;
    private final StorageServiceFactory storageServiceFactory;
    private final com.checkba.service.ProjectAiMessageService projectAiMessageService;
    private final DesktopRefHandler desktopRefHandler;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path stateFile;
    /** 全类出站共用。换掉它（{@link #renewHttp}）就是丢开它名下已建的连接；在途请求留在旧的上面自己走完。 */
    private volatile HttpClient http = newHttpClient();

    private static HttpClient newHttpClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /** 凭短时签名地址直接从对象存储下载（dev-board#2939）；测试里换成允许本机地址的一份。 */
    private DirectDownloader directDownloads = new DirectDownloader();

    /** 上次成功推送的目录哈希：清单没变就不重复出站。 */
    private volatile String lastPushedHash;

    private final Object stateLock = new Object();
    private RelayState state;

    /** /transfer/commands 404（旧服务器没有这条路由）：进程内记住不再徒劳打它——服务器
     *  升级后要重启桌面端才恢复，这里权衡为可接受（spec 2.3）。 */
    private volatile boolean transferCommandsUnsupported = false;
    /** /conversations/inbox 404（旧服务器）：同款进程内静默钉死（dev-board#298）。 */
    private volatile boolean convSyncUnsupported = false;
    /** 热窗口截止时间戳（epoch millis）：命中传输命令或服务端 hot=true 时顺延。 */
    private volatile long transferHotUntil = 0L;
    /** 防止 pollInbox 的常规调用与热循环自身重入出两条并行循环。 */
    private final AtomicBoolean hotLoopRunning = new AtomicBoolean(false);
    /** 热窗口专用单线程 executor（daemon，惰性创建），不占用 @Scheduled 的调度线程。 */
    private volatile ExecutorService hotExecutor;
    /** 关停位（{@link #shutdown()}）：置位后热循环不再起，在跑的下一轮即退出。 */
    private volatile boolean closed = false;
    /** 热窗口时长与轮询间隔：包可见非 final，测试用短值覆盖，避免真睡 120 秒。 */
    static long TRANSFER_HOT_WINDOW_MS = 120_000L;
    static long TRANSFER_HOT_POLL_INTERVAL_MS = 5_000L;

    /** /desktop/stream 404（旧服务器没有门铃流）：进程内钉死，同 transferCommandsUnsupported 的惯例。 */
    private volatile boolean streamUnsupported = false;
    /** /ref/requests 404（旧服务器）：同款进程内静默钉死（dev-board#718）。 */
    private volatile boolean refUnsupported = false;
    /** 手机「待你决定」桌面实时中转开关（dev-board#2509 Slice 3 / Item 419）：默认开启，显式设 false 可关闭；纯内存转发不落库。 */
    @Value("${mobile.relay.assignments-enabled:true}")
    private boolean assignmentRelayEnabled = true;
    @Autowired(required = false)
    private DesktopAssignmentRelayHandler desktopAssignmentRelayHandler;
    private volatile boolean assignmentRelayUnsupported = false;
    /** 门铃线程（daemon，惰性创建）：持有那条 SSE 常连，收到 nudge 立刻取件。 */
    private volatile ExecutorService doorbellExecutor;
    /** 取件线程（daemon，惰性创建）：取件一律不在读 SSE 的那条线程上跑，见 {@link #dispatchNudge}。 */
    private volatile ExecutorService nudgeExecutor;
    /** 每种取件是否已有一次在排队：同种不堆积（取件本来就是「把待办一次取空」）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicBoolean> nudgeQueued =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 防止 ensureDoorbell 的重复调用出两条并行的门铃循环。 */
    private final AtomicBoolean doorbellRunning = new AtomicBoolean(false);
    /** 关停位：@PreDestroy 与测试收尾置位，循环下一轮即退出。 */
    private volatile boolean doorbellStopped = false;
    /** 断线重连退避：连接活够 {@link #DOORBELL_STABLE_MS} 才复位到下限。包可见非 final，测试用短值覆盖。 */
    static long DOORBELL_MIN_BACKOFF_MS = 1_000L;
    static long DOORBELL_MAX_BACKOFF_MS = 60_000L;
    /**
     * 「这次是条好连接」的门槛：连上并活够这么久，退避才复位。
     *
     * <p>云端 {@code DesktopStreamService.connect} 在建连那一刻就无条件写 {@code event:ready}，
     * 所以「收到过 ready」只等于「请求拿到了响应」，一条活 50 毫秒的连接与活一小时的连接
     * 在这件事上没有区别。只按 ready 复位就会在「每次都连得上、连上就被立刻断开」
     * （SSE 前面的 nginx 配错/过载）时退化成 1 Hz 重连循环，而每次重连云端都要按
     * {@code awdt_} 令牌查一次库——装机量有多少就是每秒多少次。这正是插件侧 SSE
     * 早就修过并写进注释的那个形状（sse.js STABLE_CONNECTION_MS，dev-board#285）。
     *
     * <p>取云端心跳间隔（15 秒）的两倍：低于它的连接一律当作短命连接继续翻倍退避。
     */
    static long DOORBELL_STABLE_MS = 30_000L;
    /**
     * 门铃流多久没有任何一行就当线已经断了（dev-board#1918）。云端每 15 秒一个 ping，留够连丢四个的余地；
     * 睡眠、换网络、拔网线之后两头都收不到断线通知，不设这条线就会一直等下去。
     */
    static long DOORBELL_SILENT_MS = 75_000L;
    /** 一个期限里检查几次：75 秒查 15 次，即每 5 秒一次，发现得最多晚 5 秒。 */
    static final int DOORBELL_SILENT_CHECKS = 15;
    /**
     * 门铃流这么久没有动静，就当它暂时靠不住，改为主动取件，直到重新有动静（dev-board#1918）。
     * 云端每 15 秒一个 ping；手机的一条请求只等 {@link MobileAssignmentRelayStore#TTL_MS} 30 秒，要在那之前取到。
     */
    static long DOORBELL_QUIET_MS = 20_000L;
    /**
     * 主动取件的间隔。每次取交办中转，每 {@link #POLL_REF_EVERY} 次再取一次参考请求：
     * 门铃不通时每台电脑每分钟 12 + 3 = 15 次请求，门铃通着时 0 次。
     */
    static long POLL_MS = 5_000L;
    static final int POLL_REF_EVERY = 4;
    /** 主动取件连不上时间隔翻倍，最多到这么久。 */
    static long POLL_MAX_MS = 60_000L;
    private volatile ScheduledExecutorService doorbellWatch;
    /** 正在读、已经收到 ready 的那条门铃流的动静；没有这样一条流时为 null。 */
    private volatile DoorbellSilence doorbellHeard;
    /** 被同一身份的另一个程序顶替，还没再连：那边在取件，这边不抢。 */
    private volatile boolean doorbellTakenOver;
    /** 有一次主动取件还没回来。 */
    private final AtomicBoolean pollRunning = new AtomicBoolean();
    /** 主动取件的间隔，连续失败时翻倍；nanoTime 到 pollNotBefore 之前不取。 */
    private volatile long pollDelay;
    private volatile long pollNotBefore = System.nanoTime();
    private final AtomicInteger pollCount = new AtomicInteger();
    /** 断开正在建或正在读的那条门铃流；没有时为 null。 */
    private volatile Runnable doorbellAbort;
    /** 每次系统唤醒加一：正在读的流被断开、正在等的退避被跳过，都靠它。 */
    private final Semaphore doorbellWake = new Semaphore(0);
    /** 系统唤醒过几次：取走之后机器睡过的指令不再执行，见 {@link RelayDeadline}。 */
    private final AtomicLong wakes = new AtomicLong();
    /** 单测可换。单位是毫秒与纳秒。 */
    java.util.function.LongSupplier wallClock = System::currentTimeMillis;
    java.util.function.LongSupplier monoClock = System::nanoTime;

    // 本次运行的收件记录：只保留最近 100 件，不持久化第二套文件台账。
    private final AtomicBoolean inboxRunning = new AtomicBoolean(false);
    /** 收件箱/传输命令下载响应体的读取期限：ofInputStream 拿到响应头后 HttpRequest.timeout 不再约束读取，卡住的下载会让 inboxRunning 永远不释放。
     *  这是整次下载的总期限而非空闲期限：按 200MB 上限留到 30 分钟（约 110KB/s），免得慢网络上的正常大文件每轮都被掐断。 */
    Duration inboxBodyDeadline = Duration.ofMinutes(30);
    private final Map<Long, Map<String, Object>> receiptItems = new LinkedHashMap<>();
    private String receiptAccount;
    /** 没收全的件：影像与文档按云端编号，投送按负的命令编号（两种编号各数各的）。只在内存里，换账户清空。 */
    private final Map<Long, Incomplete> incomplete = new HashMap<>();
    /** 时间来源，测试用。 */
    java.util.function.LongSupplier clock = System::currentTimeMillis;

    private record Incomplete(int failures, long retryAt) {}
    private volatile String inboxAccount;
    private volatile long lastInboxCheck;
    private volatile String inboxError = "";
    /** 最近一次请求是不是被公司网络挡下的。等到有请求走通才清，重试进行中不清，面板不会来回变（dev-board#1918）。 */
    private volatile CompanyNetworkBlock networkBlock;
    /** Inbox checks that failed in a row for the current account; the first success resets it (dev-board#2517). */
    private int inboxFailuresInARow;
    /** This many failed checks in a row (about five minutes) count as a broken connection, not a blip. */
    static final int CONNECTION_LOST_AFTER = 5;
    /**
     * Accounts that have had a photo, video or recording from a phone in this device's inbox, kept on disk
     * (SHA-256 of a device secret plus the website account id, one per line). Only those accounts are told about a broken connection:
     * an account that never used the phone app must not see the item at all. Office/WPS add-in document mirrors
     * come through the same inbox and do not count. A separate file so older builds still read mobile-relay.json.
     */
    private final Path phoneUseFile;
    private Set<String> phoneUseAccounts;
    /**
     * Random secret created on this device the first time phone use is recorded, mixed into every line so the
     * same account gives different lines on different devices. Kept next to the flag file; never sent anywhere.
     */
    private final Path phoneUseSaltFile;
    private String phoneUseSalt;

    public synchronized Map<String, Object> receiveStatus(String projectKey) {
        resetReceiptsForAccount();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", active());
        out.put("checking", inboxRunning.get() && Objects.equals(inboxAccount, receiptAccount));
        out.put("deviceId", deviceId());
        out.put("deviceName", deviceName());
        out.put("lastCheckedAt", lastInboxCheck);
        out.put("error", inboxError);
        out.put("connectionLost", inboxFailuresInARow >= CONNECTION_LOST_AFTER && usedPhone());
        CompanyNetworkBlock block = networkBlock;
        out.put("connectionReason", block == null ? "" : block.code);
        out.put("connectionHost", block == null ? "" : relayHost());
        out.put("project", projectInfo(projectKey));
        out.put("items", receiptItems.values().stream().map(LinkedHashMap::new).toList());
        return out;
    }

    /** 用户点「立即检查」：没收全、正在等下一次的件也马上再取一次。 */
    public void receiveNow() {
        synchronized (this) { incomplete.replaceAll((id, before) -> new Incomplete(before.failures(), 0)); }
        if (active() && !inboxRunning.get()) dispatchNudge("media", this::pollInbox);
    }

    /**
     * 这一件没收全，定下次什么时候再取：第一次下一轮就取（多半只是断网），之后等 5 分钟，每次翻倍，最长 6 小时。
     * 一直收不全时不能每轮都整份重下。
     *
     * @param account 这一轮取件时的账户；下载途中换了账户就不记，不能算到后一个账户头上
     */
    private synchronized void recordIncomplete(String account, JsonNode item) {
        if (!receiptsBelongTo(account)) return;
        receipt(account, item, "failed", "incomplete", null);
        long id = item.path("id").asLong();
        int failures = incomplete.containsKey(id) ? incomplete.get(id).failures() + 1 : 1;
        long wait = failures == 1 ? 0 : Math.min(Duration.ofMinutes(5).toMillis() << Math.min(failures - 2, 10), Duration.ofHours(6).toMillis());
        incomplete.put(id, new Incomplete(failures, clock.getAsLong() + wait));
    }

    private synchronized boolean waitingToRetry(long id) {
        resetReceiptsForAccount();
        Incomplete before = incomplete.get(id);
        return before != null && clock.getAsLong() < before.retryAt();
    }

    /** 云端清单里已经没有的件不会再有重取的机会：不再等，改成「没收下，云端已不再提供」，不能悄悄消失。 */
    private synchronized void forgetIncompleteExcept(String account, JsonNode listed, boolean transfers) {
        if (!receiptsBelongTo(account)) return;
        Set<Long> ids = new HashSet<>();
        for (JsonNode item : listed) ids.add(transfers ? -item.path("id").asLong() : item.path("id").asLong());
        incomplete.keySet().removeIf(id -> {
            if (id < 0 != transfers || ids.contains(id)) return false;
            Map<String, Object> row = receiptItems.get(id);
            if (row != null) {
                row.put("message", "gone");
                row.put("updatedAt", System.currentTimeMillis());
            }
            return true;
        });
    }

    private synchronized boolean receiptShown(long id) { return receiptItems.containsKey(id); }

    private static boolean receivedIncomplete(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause())
            if (t instanceof ExactLengthInputStream.IncompleteException) return true;
        return false;
    }

    private synchronized void resetReceiptsForAccount() {
        String fingerprint = accountService.accountFingerprintOrNull();
        if (!Objects.equals(receiptAccount, fingerprint)) {
            receiptItems.clear();
            incomplete.clear();
            lastInboxCheck = 0;
            inboxError = "";
            inboxFailuresInARow = 0;
            receiptAccount = fingerprint;
        }
    }

    /** 换账户时先清掉前一个账户的收件状态，再看这一轮取件是不是当前账户的。 */
    private synchronized boolean receiptsBelongTo(String account) {
        resetReceiptsForAccount();
        return Objects.equals(account, receiptAccount);
    }

    private synchronized void updateInboxCheck(String account, Long checkedAt, String error) {
        if (!receiptsBelongTo(account)) return;
        if (checkedAt != null) { lastInboxCheck = checkedAt; inboxFailuresInARow = 0; }
        if (!error.isEmpty()) inboxFailuresInARow++;
        inboxError = error;
    }

    /**
     * Who used the phone, stable across sign-ins: the website account id. The key fingerprint changes on every
     * sign-in (each one issues a new awdk_ key), so it is only the fallback for a connection saved before the
     * account id was recorded.
     */
    private String phoneUseKey(boolean createSalt) {
        String salt = phoneUseSalt(createSalt);
        if (salt == null) return null;
        String accountId = accountService.currentAccountIdOrNull();
        if (accountId != null) return sha256(salt + "account:" + accountId);
        String fingerprint = accountService.accountFingerprintOrNull();
        return fingerprint == null ? null : sha256(salt + "key:" + fingerprint);
    }

    /** The device secret; created only when recording (a lookup without one has nothing to match). */
    private String phoneUseSalt(boolean create) {
        if (phoneUseSalt != null) return phoneUseSalt;
        try {
            if (Files.exists(phoneUseSaltFile)) {
                String stored = Files.readString(phoneUseSaltFile).trim();
                if (!stored.isEmpty()) return phoneUseSalt = stored;
            }
            if (!create) return null;
            byte[] secret = new byte[32];
            new java.security.SecureRandom().nextBytes(secret);
            String fresh = HexFormat.of().formatHex(secret);
            Files.createDirectories(phoneUseSaltFile.getParent());
            Files.writeString(phoneUseSaltFile, fresh);
            AccountService.restrictPermissions(phoneUseSaltFile);
            return phoneUseSalt = fresh;
        } catch (IOException e) {
            log.warn("手机同步：手机使用记录密钥读写失败 {}", phoneUseSaltFile, e);
            return null;
        }
    }

    private synchronized boolean usedPhone() {
        String key = phoneUseKey(false);
        return key != null && phoneUseAccounts().contains(key);
    }

    private synchronized void recordPhoneUse() {
        String key = phoneUseKey(true);
        if (key == null || !phoneUseAccounts().add(key)) return;
        try {
            Files.createDirectories(phoneUseFile.getParent());
            Files.write(phoneUseFile, phoneUseAccounts);
            AccountService.restrictPermissions(phoneUseFile);
        } catch (IOException e) {
            log.warn("手机同步：手机使用记录写入失败 {}", phoneUseFile, e);
        }
    }

    /** Photos, videos and recordings come from the phone app; "document" is an Office/WPS add-in mirror. */
    private static boolean cameFromAPhone(JsonNode items) {
        for (JsonNode item : items)
            if (Set.of("image", "video", "audio").contains(item.path("mediaType").asText())) return true;
        return false;
    }

    private Set<String> phoneUseAccounts() {
        if (phoneUseAccounts == null) {
            phoneUseAccounts = new LinkedHashSet<>();
            try {
                if (Files.exists(phoneUseFile)) for (String line : Files.readAllLines(phoneUseFile))
                    if (!line.isBlank()) phoneUseAccounts.add(line.trim());
            } catch (IOException e) {
                log.warn("手机同步：手机使用记录读取失败 {}", phoneUseFile, e);
            }
        }
        return phoneUseAccounts;
    }

    private Map<String, Object> projectInfo(String key) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key == null ? "" : key);
        try {
            projectRepository.findById(Long.parseLong(key)).filter(p ->
                    localIdentityService.localUserId().equals(p.getUserId())).ifPresent(p -> {
                out.put("name", p.getName());
                out.put("path", p.getLocalRoot() == null ? "" : p.getLocalRoot());
            });
        } catch (NumberFormatException ignored) { }
        return out;
    }

    private void receipt(JsonNode item, String phase, String message) { receipt(item, phase, message, null); }

    private void receipt(JsonNode item, String phase, String message, ProjectFile landed) {
        receipt(inboxAccount, item, phase, message, landed);
    }

    /**
     * @param account 这一轮取件时的账户。投送可由门铃与热窗口直接触发，不经过收件轮询，所以不能看 {@link #inboxAccount}
     * @param landed  实际登记的那一行，名字可能带编号；null 时按预定的名字显示
     */
    private synchronized void receipt(String account, JsonNode item, String phase, String message, ProjectFile landed) {
        if (!receiptsBelongTo(account)) return;
        long id = item.path("id").asLong();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("fileName", item.path("fileName").asText());
        row.put("project", projectInfo(item.path("projectKey").asText()));
        row.put("phase", phase);
        row.put("message", message);
        String root = captureRootName(item.path("projectKey").asText(), item.path("mediaType").asText());
        String prefix = "projects/" + item.path("projectKey").asText() + "/";
        if (landed != null && landed.getFilePath() != null && landed.getFilePath().startsWith(prefix))
            row.put("savedPath", landed.getFilePath().substring(prefix.length()));
        else row.put("savedPath", "document".equals(item.path("mediaType").asText())
                ? root + "/" + sanitizedDocName(item.path("fileName").asText())
                : root + "/" + captureDate(item) + "/" + landedFileName(item.path("fileName").asText(), item.path("clientMediaId").asText()));
        row.put("updatedAt", System.currentTimeMillis());
        receiptItems.remove(id);
        receiptItems.put(id, row);
        if (phase.startsWith("saved")) incomplete.remove(id);
        while (receiptItems.size() > 100) receiptItems.remove(receiptItems.keySet().iterator().next());
    }

    /** 持久化结构：${awd.data-dir}/mobile-relay.json */
    public static class RelayState {
        public String deviceId;
        public String token;
        public String accountFingerprint;
        public String serverUrl;
    }

    @Autowired
    public MobileRelayClientService(
            @Value("${mobile.relay.enabled:true}") boolean enabled,
            @Value("${security.local-mode:false}") boolean localMode,
            @Value("${mobile.relay.base-url:}") String configuredBaseUrl,
            @Value("${ai.account.base-url}") String accountBaseUrl,
            @Value("${security.license.dir:${awd.data-dir}}") String stateDir,
            AccountService accountService,
            LocalIdentityService localIdentityService,
            ProjectRepository projectRepository,
            ProjectFileService projectFileService,
            StorageServiceFactory storageServiceFactory,
            com.checkba.service.ProjectAiMessageService projectAiMessageService,
            DesktopRefHandler desktopRefHandler) {
        this.enabled = enabled;
        this.localMode = localMode;
        // 国际站账户连到国际中转，大陆站连大陆中转——跟着账户走，别让尽调影像跨境
        this.configuredBaseUrl = configuredBaseUrl == null ? "" : configuredBaseUrl.replaceAll("/+$", "");
        this.accountService = accountService;
        this.localIdentityService = localIdentityService;
        this.projectRepository = projectRepository;
        this.projectFileService = projectFileService;
        this.storageServiceFactory = storageServiceFactory;
        this.projectAiMessageService = projectAiMessageService;
        this.desktopRefHandler = desktopRefHandler;
        this.stateFile = Path.of(stateDir, "mobile-relay.json");
        this.phoneUseFile = Path.of(stateDir, "mobile-receive-used");
        this.phoneUseSaltFile = Path.of(stateDir, "mobile-receive-used.salt");
    }

    // ==================== 周期任务 ====================

    @Scheduled(initialDelay = 70_000, fixedDelay = 60_000)
    public void scheduleMobileCalendar() {
        if (active() && calendarRetry.due()) dispatchNudge("calendar-sync", this::syncMobileCalendar);
    }

    @Scheduled(initialDelay = 90_000, fixedDelay = 600_000)
    public void scheduleMobileAssistant() {
        if (active()) dispatchNudge("assistant-sync", this::syncMobileAssistant);
    }

    /** No task content leaves the desktop before the account's explicit calendar consent. */
    public void syncMobileCalendar() {
        if (!active() || mobileTasks == null || !calendarSyncRunning.compareAndSet(false, true)) return;
        boolean ok = true;
        try {
            CatalogSession session = beginCatalogSession(catalogAccountScope());
            JsonNode settings = workspaceJson(session, "GET", "/api/mobile/calendar/settings", null);
            if (!settings.path("enabled").asBoolean() || !cloudAllowed(settings,"canWrite")) return;
            List<Project> projects = pushWorkspaceDirectory(session);
            if (projects.isEmpty()) return;
            requireCatalogAccountScope(session.scope());
            ObjectNode body = mapper.createObjectNode().put("deviceId", deviceId())
                    .put("timeZone", java.time.ZoneId.systemDefault().getId())
                    .put("sourceUpdatedAt", java.time.Instant.now().toString());
            ArrayNode events = body.putArray("events");
            List<Map.Entry<Long, Map<String, Object>>> tasks = new ArrayList<>();
            for (Project project : projects) {
                for (Map<String, Object> task : mobileTasks.listByProjectFor(localIdentityService.localUserId(), project.getId(), null, null, null)) {
                    tasks.add(Map.entry(project.getId(), task));
                }
            }
            tasks.sort((a, b) -> {
                int reminder = Boolean.compare(a.getValue().get("remindBefore") == null, b.getValue().get("remindBefore") == null);
                if (reminder != 0) return reminder;
                int status = Boolean.compare("DONE".equals(a.getValue().get("status")), "DONE".equals(b.getValue().get("status")));
                if (status != 0) return status;
                int due = Objects.toString(a.getValue().get("dueDate"), "9999-12-31").compareTo(Objects.toString(b.getValue().get("dueDate"), "9999-12-31"));
                return due != 0 ? due : Objects.toString(a.getValue().get("id"), "").compareTo(Objects.toString(b.getValue().get("id"), ""));
            });
            boolean truncated = false;
            for (Map.Entry<Long, Map<String, Object>> task : tasks) {
                if (events.size() >= 5000) {
                    truncated = true;
                    break;
                }
                ObjectNode event = events.addObject().put("projectKey", task.getKey().toString())
                        .put("taskId", String.valueOf(task.getValue().get("id"))).put("title", String.valueOf(task.getValue().get("title")))
                        .put("dueDate", String.valueOf(task.getValue().get("dueDate"))).put("status", String.valueOf(task.getValue().get("status")));
                if (task.getValue().get("dueTime") != null) event.put("dueTime", task.getValue().get("dueTime").toString());
                if (task.getValue().get("remindBefore") instanceof Number n) event.put("remindBefore", n.intValue());
                ArrayNode files = event.putArray("files");
                if (task.getValue().get("files") instanceof List<?> linked) for (Object raw : linked) {
                    if (raw instanceof Map<?, ?> file && file.get("fileId") != null)
                        files.addObject().put("fileId", file.get("fileId").toString())
                                .put("fileName", Objects.toString(file.get("fileName"), ""));
                }
            }
            body.put("truncated", truncated);
            if (truncated) log.warn("Mobile calendar snapshot limited to 5000 tasks");
            // Publish only a fully read, explicitly capped snapshot. Failed reads never erase prior data.
            workspaceJson(session, "PUT", "/api/mobile/calendar/snapshots", body);
        } catch (Exception e) {
            ok = false;
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Mobile calendar sync pending retry ({})", e.getClass().getSimpleName());
        } finally { calendarRetry.done(ok); calendarSyncRunning.set(false); }
    }

    /** Cloud extracts document evidence from already consented backups; this sends only project facts and tasks. */
    public void syncMobileAssistant() {
        if (!active() || mobileTasks == null || mobileProfiles == null || !assistantSyncRunning.compareAndSet(false, true)) return;
        try {
            CatalogSession session = beginCatalogSession(catalogAccountScope());
            JsonNode status = workspaceJson(session, "GET", "/api/mobile/assistant/status", null);
            if (!status.path("enabled").asBoolean() || !cloudAllowed(status,"canWrite")
                    || !status.path("backupEnabled").asBoolean()) return;
            // Cleanup candidates intentionally include summaries already hidden by the current
            // directory, so an independently scheduled directory push cannot strand deleted projects.
            JsonNode summaries = workspaceJson(session, "GET", "/api/mobile/assistant/summaries?includeRemoved=true", null);
            List<Project> projects = pushWorkspaceDirectory(session);
            requireCatalogAccountScope(session.scope());
            List<JsonNode> own = new ArrayList<>();
            for (JsonNode summary : summaries.isArray() ? summaries : summaries.path("summaries"))
                if (deviceId().equals(summary.path("deviceId").asText())) own.add(summary);
            Set<String> keys = projects.stream().map(p -> p.getId().toString()).collect(java.util.stream.Collectors.toSet());
            // Nothing here: the last project was deleted, or this is an empty instance sharing a real computer's identity.
            // The cloud directory tells which, because only a deletion takes a row out of it.
            if (projects.isEmpty() && !own.isEmpty()) keys = cloudDirectoryKeys(session);
            for (Project project : projects) {
                requireCatalogAccountScope(session.scope());
                if (!projectRepository.existsById(project.getId())) continue; // deleted since the list was read
                try {
                    StringBuilder context = new StringBuilder("Project: ").append(project.getName()).append('\n');
                    context.append("Profile: ").append(mobileProfiles.getProfileFor(localIdentityService.localUserId(), project.getId())).append('\n');
                    context.append("Tasks: ").append(mobileTasks.listByProjectFor(localIdentityService.localUserId(), project.getId(), null, null, null));
                    if (mobileFileAccess != null)
                        context = new StringBuilder(mobileFileAccess.hideBlockedNames(project.getId(), context.toString()));
                    if (context.length() > 23_900) context.setLength(23_900);
                    if (context.length() == 23_900) context.append("\n[Context truncated; consult source files for detail.]");
                    ObjectNode body = mapper.createObjectNode().put("deviceId", deviceId())
                            .put("projectKey", project.getId().toString()).put("projectName", project.getName())
                            .put("sourceUpdatedAt", java.time.Instant.now().toString()).put("context", context.toString());
                    workspaceJson(session, "PUT", "/api/mobile/assistant/snapshots", body);
                } catch (Exception e) {
                    requireCatalogAccountScope(session.scope());
                    if (e instanceof InterruptedException) { Thread.currentThread().interrupt(); throw e; }
                    log.warn("One mobile project summary pending retry ({})", e.getClass().getSimpleName());
                }
            }
            for (JsonNode summary : own) if (!keys.contains(summary.path("projectKey").asText()))
                workspaceJson(session, "DELETE", "/api/mobile/assistant/snapshots?deviceId=" + queryValue(deviceId())
                        + "&projectKey=" + queryValue(summary.path("projectKey").asText()), null);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.warn("Mobile assistant summary sync pending retry ({})", e.getClass().getSimpleName());
        } finally { assistantSyncRunning.set(false); }
    }

    private List<Project> mobileWorkspaceProjects() {
        return projectRepository.findByUserIdOrderByCreatedAtDesc(localIdentityService.localUserId()).stream()
                .filter(p -> p.getId() != null && p.getName() != null && !p.isLooseFileWorkspace() && !p.isAssistantWorkspace()).toList();
    }

    /** This computer's projects in the cloud directory. The endpoint answers with a bare array. */
    private Set<String> cloudDirectoryKeys(CatalogSession session) throws IOException {
        HttpResponse<String> response = catalogExchange(session, "GET", "/api/mobile/projects", null);
        JsonNode rows = response.statusCode() == 200 ? mapper.readTree(response.body()) : null;
        if (rows == null || !rows.isArray()) throw new IOException("Project directory unavailable");
        Set<String> keys = new HashSet<>();
        for (JsonNode row : rows) if (deviceId().equals(row.path("deviceId").asText())) keys.add(row.path("key").asText());
        return keys;
    }

    /** Removes what was deleted here, then sends what is left; returns the projects the cloud accepted. */
    private List<Project> pushWorkspaceDirectory(CatalogSession session) throws IOException {
        synchronized (directoryTurn) {
            purgeDeletedDirectoryEntries((method, path) -> catalogExchange(session, method, path, null));
            requireCatalogAccountScope(session.scope());
            Instant readAt = sourceNow();
            List<Project> projects = mobileWorkspaceProjects();
            return projects.isEmpty() ? projects : sendWorkspaceDirectory(session, projects, readAt);
        }
    }

    private List<Project> sendWorkspaceDirectory(CatalogSession session, List<Project> projects, Instant readAt) throws IOException {
        ObjectNode body = mapper.createObjectNode().put("deviceId", deviceId()).put("deviceName", deviceName());
        ArrayNode entries = body.putArray("projects");
        for (Project p : projects) {
            ObjectNode entry = entries.addObject().put("key", p.getId().toString()).put("name", p.getName());
            entry.put("projectType", p.getProjectType());
            entry.put("owned", Objects.equals(localIdentityService.localUserId(), p.getUserId()));
            String uid = projectCatalog != null ? projectCatalog.ensureProjectUid(p) : p.getUid();
            if (uid != null) entry.put("projectUid", uid);
            Long cloudId = cloudProjectId(p);
            if (cloudId != null) entry.put("cloudProjectId", cloudId);
        }
        // Never rebind the credential mid-operation, including the directory prerequisite.
        HttpResponse<String> response = sendInOrder(readAt, at -> catalogExchange(session, "PUT", "/api/mobile/projects",
                body.put("sourceUpdatedAt", at.toString()).toString()));
        if (!okEnvelope(response)) throw new IOException("Project directory sync unavailable");
        JsonNode result = mapper.readTree(response.body());
        if (result.path("truncated").asBoolean(false)) {
            int stored = result.path("count").asInt(-1);
            if (stored < 0 || stored > projects.size()) throw new IOException("Invalid directory sync count");
            log.warn("Mobile workspace directory limited to {} of {} projects", stored, projects.size());
            return projects.subList(0, stored);
        }
        return projects;
    }

    private JsonNode workspaceJson(CatalogSession session, String method, String path, JsonNode body)
            throws IOException, InterruptedException {
        requireCatalogAccountScope(session.scope());
        HttpRequest.Builder builder = session.fence(request(session.token(), path, Duration.ofMinutes(3)))
                .header("X-Session-Id", session.token()).header("Content-Type", "application/json");
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        requireCatalogAccountScope(session.scope());
        if (response.statusCode() != 200) throw new IOException("Workspace sync unavailable");
        JsonNode envelope = mapper.readTree(response.body());
        if (!envelope.has("code") || envelope.path("code").asInt(-1) != 0 || !envelope.has("data"))
            throw new IOException("Workspace sync failed");
        session.captureEpoch(envelope.path("data"));
        return envelope.path("data");
    }

    /**
     * One turn at a time: remove what was deleted, read the list, send it (dev-board#3020). A list read before a deletion
     * and sent after its removal would put the project back, with nothing left to remove it again.
     */
    private final Object directoryTurn = new Object();

    private interface DirectoryCall { HttpResponse<String> send(String method, String path) throws Exception; }

    /**
     * dev-board#2189: projects deleted here leave the cloud directory by key (the empty-list guard never lets the
     * last one go). Runs before every push, so the catalogue Refresh sees it at once. Failure keeps the marker.
     */
    private void purgeDeletedDirectoryEntries(DirectoryCall call) {
        if (directoryPurgeMarkers == null) return;
        List<Long> pending;
        try { pending = directoryPurgeMarkers.pending(); }
        catch (IOException e) { log.warn("Deleted-project directory marker list unreadable: {}", e.toString()); return; }
        for (Long projectId : pending) {
            try {
                // Still here: the delete has not committed yet (or rolled back). Keep the marker, never clear it early.
                if (projectRepository.existsById(projectId)) continue;
                HttpResponse<String> response = call.send("DELETE", "/api/mobile/projects?deviceId=" + queryValue(deviceId())
                        + "&projectKey=" + projectId);
                if (!okEnvelope(response)) {
                    log.info("Deleted project not yet removed from the cloud directory (HTTP {}), will retry: project={}",
                            response == null ? -1 : response.statusCode(), projectId);
                    continue;
                }
                directoryPurgeMarkers.clear(projectId);
                lastPushedHash = null;
                log.info("Deleted project removed from the cloud directory: project={}", projectId);
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                log.info("Deleted project not yet removed from the cloud directory, will retry: project={} ({})", projectId, LogSafe.why(e));
            }
        }
    }

    /** 项目目录推送：启动后 45 秒首推，此后每 10 分钟（清单无变化则跳过出站）。 */
    @Scheduled(initialDelay = 45_000, fixedDelay = 600_000)
    public void pushDirectory() {
        if (!active()) return;
        synchronized (directoryTurn) { pushDirectoryInTurn(); }
    }

    private void pushDirectoryInTurn() {
        try {
            purgeDeletedDirectoryEntries((method, path) -> authed(method, path, null));
            Long userId = localIdentityService.localUserId();
            Instant readAt = sourceNow();
            List<Project> projects = projectRepository.findByUserIdOrderByCreatedAtDesc(userId);
            ObjectNode body = mapper.createObjectNode();
            body.put("deviceId", deviceId());
            body.put("deviceName", deviceName());
            ArrayNode arr = body.putArray("projects");
            for (Project p : projects) {
                if (p.getId() == null || p.getName() == null || p.isLooseFileWorkspace() || p.isAssistantWorkspace()) continue;
                ObjectNode e = arr.addObject();
                e.put("key", String.valueOf(p.getId()));
                e.put("name", p.getName());
                e.put("projectType", p.getProjectType());
                e.put("owned", Objects.equals(userId, p.getUserId()));
                String uid = projectCatalog != null ? projectCatalog.ensureProjectUid(p) : p.getUid();
                if (uid != null) e.put("projectUid", uid);
                Long cloudId = cloudProjectId(p);
                if (cloudId != null) e.put("cloudProjectId", cloudId);
            }
            // 空清单不推送：同一台机器上 e2e/dev/优化者等多个后端实例共享同一份
            // ${awd.data-dir}/mobile-relay.json 的 relay 身份，测试实例本地库是空的，
            // 推空清单会把真桌面端的云端目录整批顶成 0 行（服务端也有守卫，这里从源头掐掉）。
            if (arr.isEmpty()) {
                log.info("手机同步：本机项目清单为空，跳过目录推送（防空清单顶掉云端目录）");
                return;
            }
            String hash = sha256(mapper.writeValueAsString(body));
            if (hash.equals(lastPushedHash)) return;
            // The cloud may store this and lose the answer; until it answers, what it holds is unknown.
            lastPushedHash = null;

            HttpResponse<String> resp = sendInOrder(readAt, at -> authed("PUT", "/api/mobile/projects",
                    body.put("sourceUpdatedAt", at.toString()).toString()));
            if (okEnvelope(resp)) {
                lastPushedHash = hash;
                // 尽调 P3#5：服务端超过 MAX_DIR_ENTRIES 时不再整批拒绝，改成截断 + 明确
                // 报告 truncated——这里必须读出来单独吼一句，不能让"HTTP 2xx = 全部同步
                // 成功"这个默认假设吞掉"其实只同步了前 1000 个"这件事。
                JsonNode respBody = mapper.readTree(resp.body());
                if (respBody.path("truncated").asBoolean(false)) {
                    // 数字全部取服务端的口径（totalCount/count），不与本地 arr.size() 混用——
                    // 服务端截断判断以它收到并落库的条数为准，才是"其实同步了多少"的真相。
                    int total = respBody.path("totalCount").asInt(arr.size());
                    int stored = respBody.path("count").asInt(0);
                    log.warn("手机同步：本机项目数 {} 超过云端目录上限，仅同步了前 {} 个，其余 {} 个未同步到手机端",
                            total, stored, Math.max(0, total - stored));
                } else {
                    log.info("手机同步：项目目录已推送（{} 项）", arr.size());
                }
            } else if (resp != null) {
                log.warn("手机同步：目录推送失败 {}", LogSafe.upstream(resp.statusCode(), resp.body(), null));
            }
        } catch (Exception e) {
            log.warn("手机同步：目录推送异常（下轮重试）", e);
        }
    }

    /** 影像取件：每 60 秒轮询，逐件落盘 + ACK。任一件失败不影响其余。 */
    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    public void pollInbox() {
        if (!active() || !inboxRunning.compareAndSet(false, true)) return;
        resetReceiptsForAccount();
        inboxAccount = accountService.accountFingerprintOrNull();
        updateInboxCheck(inboxAccount, null, "");
        try {
            HttpResponse<String> resp = authed("GET", "/api/mobile/inbox?deviceId=" + deviceId(), null);
            if (resp == null || resp.statusCode() < 200 || resp.statusCode() >= 300) {
                updateInboxCheck(inboxAccount, null, "connection");
                return;
            }
            JsonNode items = mapper.readTree(resp.body());
            if (!items.isArray()) {
                updateInboxCheck(inboxAccount, null, "connection");
                return;
            }
            updateInboxCheck(inboxAccount, System.currentTimeMillis(), "");
            if (cameFromAPhone(items) && Objects.equals(inboxAccount, accountService.accountFingerprintOrNull())) recordPhoneUse();
            forgetIncompleteExcept(inboxAccount, items, false);
            // 还没到重取时间的件，收件状态保持上次的「没收全」
            List<JsonNode> due = new ArrayList<>();
            for (JsonNode item : items) if (!waitingToRetry(item.path("id").asLong())) due.add(item);
            for (JsonNode item : due) receipt(item, "pending", "");
            for (JsonNode item : due) {
                try {
                    receipt(item, "receiving", "");
                    landAndAck(item);
                } catch (Exception e) {
                    if (receivedIncomplete(e)) recordIncomplete(inboxAccount, item);
                    else receipt(item, "failed", "save");
                    log.warn("手机同步：影像 {} 落盘失败（留在中转区下轮重试）",
                            item.path("id").asLong(), LogSafe.trace(e));
                }
            }
        } catch (Exception e) {
            updateInboxCheck(inboxAccount, null, "connection");
            log.warn("手机同步：取件轮询异常（下轮重试）", e);
        } finally {
            try {
                // 跨设备文件传输（dev-board#251 B 侧）跟在同一轮询节奏后面，不单独占一个
                // @Scheduled——放 finally 而不是紧跟 try-catch 之后，是因为上面 try 块里
                // 有好几处 return（空收件箱/响应异常），那些 return 会直接跳出整个方法，
                // 不放 finally 的话大多数轮次（收件箱通常是空的）根本轮不到这一句。
                pollTransferCommands();
                pollMediaMoves();
                // 插件对话镜像（dev-board#298）同理挂在 finally：早 return 不能把它饿死。
                pollConversationSync();
                pollAssistantCopies();
                // 参考读取（dev-board#718）：门铃是「快一点」，这一轮才是兜底——门铃断线、
                // 旧云端没有门铃流时，取件全靠这里。同样必须在 finally。
                pollReferenceRequests();
                // 手机「待你决定」实时中转（dev-board#2509 Slice 3 / Item 419）：默认开启，可经 mobile.relay.assignments-enabled=false 关闭。
                pollAssignmentRelayRequests();
            } finally {
                inboxRunning.set(false);
            }
        }
    }

    /** Frozen account/token and per-request local tombstones fence replay after reconnect or account switching. */
    void pollMediaMoves() {
        if(captureMoveFiles==null || !active()) return;
        try {
            CatalogSession session=beginCatalogSession(catalogAccountScope());
            String device=deviceId();
            HttpResponse<String> response=catalogExchange(session,"GET","/api/mobile/media/moves/commands?deviceId="+device,null);
            if(!okEnvelope(response)) return;
            JsonNode commands=mapper.readTree(response.body()).path("commands");
            if(!commands.isArray()) return;
            for(JsonNode node:commands) {
                requireCatalogAccountScope(session.scope());
                var command=mapper.treeToValue(node,MobileMediaMoveService.Command.class);
                if(!device.equals(command.deviceId()) || command.expiresAt()<System.currentTimeMillis()) continue;
                MobileMediaMoveService.Result result;
                try {
                    var verified=captureMoveFiles.execute(session.scope(),localIdentityService.localUserId(),command,
                            ()->requireCatalogAccountScope(session.scope()));
                    result=new MobileMediaMoveService.Result(command.commandId(),device,command.action(),true,
                            verified.sha256(),verified.fileId(),verified.fileUid(),null);
                } catch(RuntimeException failure) {
                    requireCatalogAccountScope(session.scope());
                    result=new MobileMediaMoveService.Result(command.commandId(),device,command.action(),false,null,null,null,
                            failure instanceof IllegalArgumentException?"ARCHIVE_CHANGED":null);
                }
                requireCatalogAccountScope(session.scope());
                catalogExchange(session,"POST","/api/mobile/media/moves/"+command.requestId()+"/result",mapper.writeValueAsString(result));
            }
        } catch(Exception failure) { log.debug("Capture move polling deferred: {}",failure.getClass().getSimpleName()); }
    }

    // ==================== 落盘 ====================

    // 影像/录音根目录名见 CaptureFolderNames（X44：随界面语言新建、已有则沿用；录音与影像分开）。
    /** 跨设备投送（PUSH）落盘根目录名，与「现场影像/现场录音」并列。 */
    private static final String TRANSFER_ROOT_FOLDER = "跨设备文件";

    private void landAndAck(JsonNode item) throws IOException, InterruptedException {
        long itemId = item.path("id").asLong();
        long projectId;
        try {
            projectId = Long.parseLong(item.path("projectKey").asText());
        } catch (NumberFormatException e) {
            log.warn("手机同步：影像 {} 的项目标识无法解析: {}", itemId, item.path("projectKey").asText());
            receipt(item, "failed", "project");
            return;
        }
        Long userId = localIdentityService.localUserId();
        Optional<Project> project = projectRepository.findById(projectId);
        if (project.isEmpty() || !userId.equals(project.get().getUserId())) {
            // 项目已删或不属于本机用户：不 ACK（云端 7 天 TTL 兜底），只告警
            log.warn("手机同步：影像 {} 指向的项目 {} 不存在或不属于本机用户，留置", itemId, projectId);
            receipt(item, "failed", "project");
            return;
        }
        if ("document".equals(item.path("mediaType").asText(""))) {
            landDocumentAndAck(item, itemId, projectId, userId);
            return;
        }

        String dateStr = captureDate(item);
        // 根目录按类型分流：音频进「现场录音」，图片/视频照旧进「现场影像」。
        String mediaType = item.path("mediaType").asText("image");
        // X44：根目录名随界面语言起名，但项目里已有任一语言的同类根目录就沿用它（不改名、不另建）。
        String rootFolderName = captureRootName(String.valueOf(projectId), mediaType);
        String landedName = landedFileName(item.path("fileName").asText(),
                item.path("clientMediaId").asText());
        // 幂等判据：有没有登记着同一个影像编号、同一个云端来源的 project_file 行，含回收站、含改过名或挪过位置的，不看文件名。
        // 影像编号由手机生成，云端只保证它在同一账号内唯一，所以来源也要对得上。
        // 前提是「行存在 ⇒ 字节已经真的落好」（见 landReceived 的顺序）；回执一到，云端就删中转区原件，
        // 所以认不准时必须另存一份，不能补回执。
        String captureId = item.path("clientMediaId").asText();
        Map<String, String> ids = new LinkedHashMap<>();
        ids.put(CAPTURE_ID_KEY, captureId);
        if (!captureId.isBlank()) ids.put(CAPTURE_SOURCE_KEY, documentOrigin());
        ProjectFile landed = findReceived(projectFileService.filesIncludingRecycled(projectId), ids);
        if (landed == null) {
            String token = currentToken();
            if (token == null) { receipt(item, "failed", "connection"); return; }
            HttpRequest req = request(token, "/api/mobile/inbox/" + itemId + "/content")
                    .header("X-Session-Id", token).GET().build();
            HttpResponse<InputStream> content = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            // 拒绝响应也是 HTTP 200（JSON 信封）——不验 Content-Type 就落盘，
            // 会把 {"code":4010} 当成照片字节写进项目
            String contentType = content.headers().firstValue("Content-Type").orElse("");
            if (content.statusCode() < 200 || content.statusCode() >= 300
                    || !contentType.startsWith("application/octet-stream")) {
                try (InputStream in = new com.checkba.util.DeadlineInputStream(content.body(), inboxBodyDeadline)) { in.transferTo(OutputStream.nullOutputStream()); }
                log.warn("手机同步：影像 {} 内容下载失败 status={} contentType={}",
                        itemId, content.statusCode(), contentType);
                receipt(item, "failed", "download");
                return;
            }

            // fileType 落**扩展名**，不是 mediaType（dev-board#417）。project_file.file_type
            // 在全仓的语义只有一个：文件扩展名。前端整条「这份文件能怎么用」的判定都读它——
            // isFileTypeSupported（白名单里是 jpg/png/mp4…，没有 image/video/audio）、
            // isAudioFile（右键「转写」，dev-board#228）、FileTypeIcon。写成 "image" 的后果
            // 是手机传上来的照片在文件树里点开只弹「无法打开文件：暂不支持打开此类型文件…
            // 文件类型：image」，而字节本身完好无损——用户看到的是"证据丢了"。
            // 同一文件的其余三条落地路径（landDocumentAndAck / 传输 PUSH / MobileTransferService
            // .saveToProject）本来就落扩展名，只有这里落错。
            try (ExactLengthInputStream in = wholeBody(content, item)) {
                landed = landReceived(projectId, rootFolderName, dateStr, landedName, fileTypeOf(landedName, mediaType),
                        in.expected(), ids, in, userId);
            }
            log.info("手机同步：影像 {} 已落盘 项目={} 文件名={}",
                    itemId, projectId, LogSafe.chars(landed.getName()));
        }
        // 用户已经删进回收站的，只补回执：不写盘、不另存，也不再加标签或转写
        boolean recycled = Boolean.TRUE.equals(landed.getIsDeleted());
        if (!recycled && captureMoveFiles != null)
            captureMoveFiles.rememberCapture(projectId, landed.getFilePath(), captureId);
        if (!recycled && captureOrganization != null && item.path("organization").isObject()) {
            captureOrganization.attach(userId,projectId,landed.getId(),mapper.convertValue(item.path("organization"),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}));
        }
        // 录音落盘后按项目开关自动提交转写（幂等：同一文件只注册一条记录、只自动提交一次；不抛异常）
        // 只认「现场录音」（mediaType=audio）：手机视频不在开关范围内，不能顺手转写计费
        if (!recycled && autoInterview != null && "audio".equals(mediaType)
                && com.checkba.service.meeting.MeetingRecordingService.isAudioFileName(landedName)
                && autoInterview.isEnabled(projectId)) {
            autoInterview.onAudioLanded(projectId, landed.getId(), userId);
        }
        HttpResponse<String> ack = authed("POST", "/api/mobile/inbox/" + itemId + "/ack", "{}");
        receipt(item, okEnvelope(ack) ? "saved" : "savedPendingAck", "", recycled ? null : landed);
        if (!okEnvelope(ack)) {
            log.warn("手机同步：影像 {} ACK 失败（已落盘，下轮按编号认出后补发）", itemId);
        }
    }

    /**
     * 要落盘的响应正文：读到末尾时字节数必须与已知的大小完全一致，否则抛出，这一份就写不成、不登记、不回执，以后重新取。
     * 回执一到云端就删原件，所以列表里的大小与响应声明的长度有哪个就核对哪个；两样都没有就无从知道收全没有，直接拒收。
     * （本产品的云端从第一版起两样都给，走到拒收说明中间的代理改过响应。）
     */
    private ExactLengthInputStream wholeBody(HttpResponse<InputStream> content, JsonNode listed) throws IOException {
        java.util.OptionalLong declared = content.headers().firstValueAsLong("Content-Length");
        JsonNode size = listed.path("fileSize");
        boolean known = size.isIntegralNumber();
        if (declared.isEmpty() && !known || declared.isPresent() && known && declared.getAsLong() != size.asLong()) {
            content.body().close();
            throw new ExactLengthInputStream.IncompleteException(
                    "Response length " + declared + ", listed size " + (known ? size.asLong() : "-"), null);
        }
        return new ExactLengthInputStream(
                new com.checkba.util.DeadlineInputStream(content.body(), inboxBodyDeadline),
                known ? size.asLong() : declared.getAsLong());
    }

    /**
     * 登记行 metaJson 里「这一份是从哪来的」。影像写完整的 clientMediaId（移动影像也读它，值不能变）
     * 与云端来源两项；投送写一项「云端来源:命令编号」。各项都相同才是同一份。
     */
    private static final String CAPTURE_ID_KEY = "mobileCaptureId";
    private static final String CAPTURE_SOURCE_KEY = "mobileCaptureSource";
    private static final String TRANSFER_ID_KEY = "mobileTransferId";

    /** 已经收过的那一份（含回收站里的）；在用的优先。没有编号或没收过返回 null。 */
    private ProjectFile findReceived(List<ProjectFile> files, Map<String, String> ids) {
        if (!numbered(ids)) return null;
        ProjectFile recycled = null;
        for (ProjectFile file : files) {
            if (!sameIds(file, ids)) continue;
            if (!Boolean.TRUE.equals(file.getIsDeleted())) return file;
            recycled = file;
        }
        return recycled;
    }

    private static boolean numbered(Map<String, String> ids) {
        return ids.values().stream().noneMatch(String::isBlank);
    }

    private boolean sameIds(ProjectFile file, Map<String, String> ids) {
        return ids.entrySet().stream().allMatch(e -> e.getValue().equals(metaValue(file, e.getKey())));
    }

    /** 这一行没有写着属于另一份：每一项要么没写，要么相同。 */
    private boolean mayBeSame(ProjectFile file, Map<String, String> ids) {
        return ids.entrySet().stream().allMatch(e -> {
            String value = metaValue(file, e.getKey());
            return value == null || value.equals(e.getValue());
        });
    }

    private String metaValue(ProjectFile file, String key) {
        String meta = file.getMetaJson();
        if (meta == null || !meta.contains(key)) return null;
        try {
            return mapper.readTree(meta).path(key).asText(null);
        } catch (IOException e) {
            return null;
        }
    }

    /** 给已有的登记行补上编号，返回读回来的那一行；没有补上（或行已不在）返回 null。 */
    private ProjectFile claim(long projectId, ProjectFile file, Map<String, String> ids) {
        if (numbered(ids)) ids.forEach((key, value) -> projectFileService.addMetaValue(file.getId(), key, value));
        return projectFileService.filesIncludingRecycled(projectId).stream()
                .filter(f -> f.getId().equals(file.getId()) && (!numbered(ids) || sameIds(f, ids)))
                .findFirst().orElse(null);
    }

    /**
     * 把收到的一份落进「根目录/日期/」并登记，返回登记的那一行。调用前已按编号查过，没有收过。
     *
     * <p>顺序不能反：字节先完整写进临时文件，再无覆盖地移到位，最后带着编号登记。登记一旦提交就救不回来，
     * 此后「行存在」就等于「字节已落好」，回执一发云端即删原件。位置上原有的文件（回收站里的、没登记的、
     * 另一份影像或投送的）一个字节都不动：
     * <ul>
     * <li>早期登记没有编号（同一根目录下同名），或有编号没有来源：内容与收到的一致，才算同一份，补齐后返回；</li>
     * <li>位置上有没登记的文件且内容一致（上次写完盘、没来得及登记）：直接登记它；</li>
     * <li>其余一律换带编号的名字另存。</li>
     * </ul>
     */
    private ProjectFile landReceived(long projectId, String rootName, String dateStr, String name, String fileType,
                                     long fileSize, Map<String, String> ids, InputStream content, Long userId)
            throws IOException {
        StorageService store = storageServiceFactory.getStorageService();
        String rootPath = "projects/" + projectId + "/" + rootName + "/";
        String wanted = rootPath + dateStr + "/" + name;
        List<ProjectFile> files = projectFileService.filesIncludingRecycled(projectId);
        List<ProjectFile> unsure = files.stream()
                .filter(f -> f.getFilePath() != null && mayBeSame(f, ids)
                        && (ids.keySet().stream().anyMatch(key -> metaValue(f, key) != null)
                        || f.getFilePath().startsWith(rootPath) && f.getFilePath().endsWith("/" + name)))
                .sorted(java.util.Comparator.comparing(f -> Boolean.TRUE.equals(f.getIsDeleted()))).toList();
        // 可能只需补回执时先不建文件夹：用户已把整个日期文件夹删进回收站，不替他再建一个
        ProjectFile day = unsure.isEmpty() ? ensureDayFolder(projectId, rootName, dateStr, userId) : null;
        String temp = rootPath + dateStr + "/~$awd-receive-" + UUID.randomUUID() + ".tmp";
        boolean handedOver = false;
        try {
            MessageDigest digest = newSha256();
            store.save(temp, new java.security.DigestInputStream(content, digest));
            String received = HexFormat.of().formatHex(digest.digest());
            for (ProjectFile earlier : unsure) {
                if (!holds(store, earlier.getFilePath(), received)) continue;
                ProjectFile claimed = claim(projectId, earlier, ids);
                if (claimed != null) return claimed;   // 编号没补上就另存，不凭它补回执
            }
            if (day == null) day = ensureDayFolder(projectId, rootName, dateStr, userId);
            handedOver = true;
            return placeAndRegister(store, projectId, day.getId(), name, wanted, fileType, fileSize, ids, temp, received, userId);
        } finally {
            if (!handedOver) deleteTemporary(store, temp);
        }
    }

    /**
     * 临时文件已写完整：无覆盖地移到位，再带着编号登记，返回登记的那一行。位置上原有的文件不动（规则见
     * {@link #landReceived}）。不论成败，临时文件都由这里收走。
     */
    private ProjectFile placeAndRegister(StorageService store, long projectId, Long folderId, String name, String wanted,
                                         String fileType, long fileSize, Map<String, String> ids, String temp,
                                         String received, Long userId) throws IOException {
        boolean moved = false;
        try {
            String meta = numbered(ids) ? mapper.writeValueAsString(ids) : null;
            ProjectFileService.NewFilePlace place = projectFileService.availablePlace(projectId, folderId, name);
            if (!name.equals(place.name())
                    && projectFileService.filesIncludingRecycled(projectId).stream().noneMatch(f -> samePath(wanted, f.getFilePath()))
                    && holds(store, wanted, received)) {
                return projectFileService.registerFile(projectId, folderId, name, fileType, fileSize, wanted, meta, userId);
            }
            store.moveNew(temp, place.filePath());
            moved = true;
            try {
                return projectFileService.registerFile(projectId, folderId, place.name(), fileType, fileSize,
                        place.filePath(), meta, userId);
            } catch (RuntimeException e) {
                ProjectFile claimed = null;
                try {
                    claimed = afterFailedRegistration(store, projectId, place.filePath(), received, ids);
                } catch (RuntimeException again) {
                    e.addSuppressed(again);
                }
                if (claimed == null) throw e;
                return claimed;
            }
        } finally {
            if (!moved) deleteTemporary(store, temp);
        }
    }

    private static void deleteTemporary(StorageService store, String temp) {
        try {
            store.delete(temp);
        } catch (RuntimeException e) {
            log.warn("手机同步：接收用的临时文件没有删掉（名字以 ~$ 或点开头，不进文件列表与版本记录）", e);
        }
    }

    /**
     * 文件已移到位、登记却失败。那个位置现在的内容仍是刚收到的，才轮得到处理：文件夹监听抢先登记了它就认下
     * 那一行（用户随后删进回收站的也算）；没有任何一行指着它就删掉，免得每轮重试多留一份。
     * 其他情况什么都不动，返回 null，由调用方抛出原异常，不补回执。
     */
    private ProjectFile afterFailedRegistration(StorageService store, long projectId, String path, String received,
                                                Map<String, String> ids) {
        if (!holds(store, path, received)) return null;
        List<ProjectFile> rows = projectFileService.filesIncludingRecycled(projectId).stream()
                .filter(f -> samePath(path, f.getFilePath()))
                .sorted(java.util.Comparator.comparing(f -> Boolean.TRUE.equals(f.getIsDeleted()))).toList();
        if (rows.isEmpty()) {
            store.delete(path);
            return null;
        }
        for (ProjectFile row : rows) {
            // samePath 不分大小写，分大小写的磁盘上可能是另一个文件，所以按这一行自己的路径再核一次内容
            if (!mayBeSame(row, ids) || !path.equals(row.getFilePath()) && !holds(store, row.getFilePath(), received)) continue;
            ProjectFile claimed = claim(projectId, row, ids);
            if (claimed != null) return claimed;
        }
        return null;
    }

    private ProjectFile ensureDayFolder(long projectId, String rootName, String dateStr, Long userId) {
        ProjectFile root = ensureFolder(projectId, null, rootName, userId);
        return ensureFolder(projectId, root.getId(), dateStr, userId);
    }

    /** 只差大小写或 Unicode 写法的路径，在 Mac 与 Windows 上通常是同一个文件。 */
    static boolean samePath(String a, String b) {
        return b != null && java.text.Normalizer.normalize(a, java.text.Normalizer.Form.NFC)
                .equalsIgnoreCase(java.text.Normalizer.normalize(b, java.text.Normalizer.Form.NFC));
    }

    /** 这个位置现在的内容是不是刚收到的那一份；读不到就当不是（调用方会另存或重试，不丢内容）。 */
    static boolean holds(StorageService store, String path, String sha256) {
        try {
            if (!store.exists(path)) return false;
            MessageDigest digest = newSha256();
            try (InputStream in = new java.security.DigestInputStream(store.load(path).getInputStream(), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest()).equals(sha256);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 插件文档镜像落盘（dev-board#299）：「插件文档/<原名>」固定路径**覆盖**，覆盖前的旧内容由
     * {@link DocumentMirrorWriter} 留一份。
     *
     * <p>与 media 的日期目录 + marker 文件名相反：镜像语义的锚点是路径唯一，同名新快照顶替旧内容。
     * 覆盖的原子化：字节先写同目录临时 key，再 {@code storage.move} 顶替（本地实现 Files.move
     * 同卷原子）——写失败旧文件完好、不 ACK、下轮重试；同字节重放（ACK 丢失的重试）无害。
     * 临时名以 {@code ~$} 开头：文件夹监听、磁盘扫描与版本库都忽略它，带 UUID 不与 Office 锁文件重名。
     * 库侧 createOrUpdateFile：行已在则只更新 fileSize/updatedAt，不在则建行。顺序仍是
     * 字节先落、库后动（与 landAndAck 同一数据安全红线）。
     */
    private void landDocumentAndAck(JsonNode item, long itemId, long projectId, Long userId)
            throws IOException, InterruptedException {
        String landedName = sanitizedDocName(item.path("fileName").asText());
        String docRoot = captureRootName(String.valueOf(projectId), "document");
        String finalPath = String.format("projects/%d/%s/%s", projectId, docRoot, landedName);
        DocumentMirrorWriter.Snapshot snapshot = DocumentMirrorWriter.Snapshot.of(itemId, item.path("createdAt").asText(""),
                documentOrigin());
        if (documentMirror.superseded(projectId, finalPath, snapshot)) {
            // 每份快照都是整份文档：更新的已经落盘，这一份不下载、不落盘，照常回执，云端不再下发
            log.info("手机同步：插件文档 {} 已被更新的快照取代，只回执 项目={}", itemId, projectId);
            ackDocument(item, itemId);
            return;
        }
        ProjectFile root = localProjects.withReconciliationLock(projectId, () -> projectFileService.getFilesByParent(projectId, null).stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsFolder()) && docRoot.equals(f.getName()))
                .findFirst().orElseGet(() -> projectFileService.createFolderQuietly(projectId, null, docRoot, userId)));

        String token = currentToken();
        if (token == null) { receipt(item, "failed", "connection"); return; }
        HttpRequest req = request(token, "/api/mobile/inbox/" + itemId + "/content")
                .header("X-Session-Id", token).GET().build();
        HttpResponse<InputStream> content = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        String contentType = content.headers().firstValue("Content-Type").orElse("");
        if (content.statusCode() < 200 || content.statusCode() >= 300
                || !contentType.startsWith("application/octet-stream")) {
            try (InputStream in = new com.checkba.util.DeadlineInputStream(content.body(), inboxBodyDeadline)) { in.transferTo(OutputStream.nullOutputStream()); }
            log.warn("手机同步：插件文档 {} 内容下载失败 status={} contentType={}",
                    itemId, content.statusCode(), contentType);
            receipt(item, "failed", "download");
            return;
        }

        String tmpPath = String.format("projects/%d/%s/~$awd-mirror-%s.tmp", projectId, docRoot, UUID.randomUUID());
        int dot = landedName.lastIndexOf('.');
        String ext = dot > 0 && dot < landedName.length() - 1 ? landedName.substring(dot + 1).toLowerCase() : "";
        try {
            long size;
            try (ExactLengthInputStream in = wholeBody(content, item)) {
                size = in.expected();
                storageServiceFactory.getStorageService().save(tmpPath, in);
            }
            // 与本机目录导入/对账同锁，顺序始终为目录锁 → 内容写入锁；下载已在锁外完成。
            localProjects.withReconciliationLock(projectId, () -> {
                documentMirror.replace(projectId, tmpPath, finalPath, snapshot, () -> projectFileService.registerMirroredFile(
                        projectId, root.getId(), landedName, ext, size, finalPath, userId));
                return null;
            });
        } catch (Exception e) {
            log.warn("手机同步：插件文档 {} 落盘失败，留待下轮重试", itemId, LogSafe.trace(e));
            try {
                storageServiceFactory.getStorageService().delete(tmpPath);
            } catch (Exception ignored) {
                // 临时文件残留无害，TTL/人工清理兜底
            }
            // 版本记录正忙时下一轮自动再收，不提示用户去查空间与目录
            boolean busy = e instanceof com.checkba.version.VersionException v && "VERSION_BUSY".equals(v.getKind());
            if (receivedIncomplete(e)) recordIncomplete(inboxAccount, item);
            else receipt(item, busy ? "pending" : "failed", busy ? "" : "save");
            return;
        }
        log.info("手机同步：插件文档 {} 已镜像 项目={} 文件名={}", itemId, projectId,
                LogSafe.chars(landedName));
        ackDocument(item, itemId);
    }

    /** 哪个云端的哪个账号，只留哈希。账号编号重新登录不变；老连接没存下编号时退回指纹，至多重新登录后多落一次。 */
    private String documentOrigin() {
        String account = accountService.currentAccountIdOrNull();
        return sha256(relayBaseUrl(accountService.connectionSnapshot().baseUrl()) + "\n"
                + (account != null ? "account:" + account : "key:" + accountService.accountFingerprintOrNull()));
    }

    private void ackDocument(JsonNode item, long itemId) {
        HttpResponse<String> ack = authed("POST", "/api/mobile/inbox/" + itemId + "/ack", "{}");
        receipt(item, okEnvelope(ack) ? "saved" : "savedPendingAck", "");
        if (!okEnvelope(ack)) {
            log.warn("手机同步：插件文档 {} ACK 失败（下轮只补回执，不再落盘）", itemId);
        }
    }

    /** 镜像文件名：剥路径、trim、空名兜底（无 marker——路径唯一正是覆盖语义的锚点）。 */
    static String sanitizedDocName(String fileName) {
        String n = fileName == null ? "" : fileName.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).trim();
        return n.isEmpty() ? "document" : n;
    }

    /** X44：本项目里该类根目录的实际名字（已有任一语言的就沿用），没有则按界面语言新起。 */
    private String captureRootName(String projectKey, String mediaType) {
        CaptureFolderNames.Kind kind = CaptureFolderNames.forMediaType(mediaType);
        try {
            long projectId = Long.parseLong(projectKey);
            java.util.Set<String> rootNames = projectFileService.getFilesByParent(projectId, null).stream()
                    .filter(f -> Boolean.TRUE.equals(f.getIsFolder()) && !Boolean.TRUE.equals(f.getIsDeleted()))
                    .map(ProjectFile::getName).collect(java.util.stream.Collectors.toSet());
            return CaptureFolderNames.resolve(kind, rootNames);
        } catch (RuntimeException e) {
            return kind.localized();
        }
    }

    private ProjectFile ensureFolder(Long projectId, Long parentId, String name, Long userId) {
        Optional<ProjectFile> existing = projectFileService.getFilesByParent(projectId, parentId).stream()
                .filter(f -> Boolean.TRUE.equals(f.getIsFolder()) && name.equals(f.getName()))
                .findFirst();
        return existing.orElseGet(() -> projectFileService.createFolder(projectId, parentId, name, userId));
    }

    /**
     * 落库的 fileType：文件名的扩展名（小写）；名字没有扩展名时退回 fallback（mediaType），
     * 不写空串——ContextAssemblerService 那条「无扩展名时才认 fileType=image」的视觉判定
     * 正好靠它兜底。
     */
    static String fileTypeOf(String fileName, String fallback) {
        if (fileName == null) return fallback;
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) {
            return fileName.substring(dot + 1).toLowerCase();
        }
        return fallback;
    }

    /** 落盘文件名 = 原名 + clientMediaId 前 8 位，便于辨认；重收靠登记行里的完整编号认，不靠名字。 */
    static String landedFileName(String fileName, String clientMediaId) {
        String n = fileName == null ? "" : fileName.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).trim();
        if (n.isEmpty()) n = "media";
        String marker = clientMediaId == null || clientMediaId.length() < 8
                ? "00000000" : clientMediaId.substring(0, 8).toLowerCase();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) + "-" + marker + n.substring(dot) : n + "-" + marker;
    }

    /** 归档日期：优先拍摄时间，缺失用中转区入库时间，再缺用今天（桌面机本地时区）。 */
    static String captureDate(JsonNode item) {
        for (String field : new String[]{"capturedAt", "createdAt"}) {
            String v = item.path(field).asText(null);
            if (v != null && !v.isBlank()) {
                try {
                    return LocalDateTime.parse(v).toLocalDate().toString();
                } catch (Exception ignored) {
                    // 归档日期是尽力而为的元数据，解析不了就退下一级
                }
            }
        }
        return LocalDate.now().toString();
    }

    // ==================== 插件对话镜像（dev-board#298 桌面侧） ====================

    /**
     * 拉取绑定项目里插件对话的消息增量并导入本地库。跟在 pollInbox 每轮末尾（finally）。
     *
     * <p>逐行导入：projectKey 解析不到本地项目（已删/不属本机用户）的行留置不 ACK（云端
     * 30 天 TTL 兜底，与 media 地雷 3 同口径）；content 空白/坏 role 的行导入被拒但照样
     * ACK——它们永远导不进去，留着只会把队列堵死。导入完成的行按 id 批量 ACK；
     * 会话标题以云端下发的为准（LLM 起名/插件端改名都发生在云端）。
     */
    void pollConversationSync() {
        if (!active()) return;
        if (convSyncUnsupported) return;
        try {
            HttpResponse<String> resp = authed("GET",
                    "/api/mobile/conversations/inbox?deviceId=" + deviceId(), null);
            if (resp == null) return;
            if (resp.statusCode() == 404) {
                convSyncUnsupported = true;
                log.info("手机同步：服务器未开通插件对话镜像（/conversations/inbox 404），"
                        + "本次运行不再轮询（服务器升级后重启桌面端恢复）");
                return;
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return;
            JsonNode rows = mapper.readTree(resp.body());
            if (!rows.isArray() || rows.isEmpty()) return;
            Long userId = localIdentityService.localUserId();
            List<Long> ackIds = new ArrayList<>();
            Map<String, String> titles = new HashMap<>();
            int imported = 0;
            for (JsonNode row : rows) {
                long rowId = row.path("id").asLong();
                Long projectId = parseLongOrNull(row.path("projectKey").asText());
                Project project = projectId == null ? null : projectRepository.findById(projectId).orElse(null);
                if (project == null || !userId.equals(project.getUserId())) {
                    // 留置：项目不存在/不属本机用户，云端 TTL 兜底
                    continue;
                }
                LocalDateTime createdAt = null;
                try {
                    String ts = row.path("messageCreatedAt").asText(null);
                    if (ts != null && !ts.isBlank()) createdAt = LocalDateTime.parse(ts);
                } catch (Exception ignored) {
                    // 时间戳是保序元数据，坏了退回导入时刻
                }
                var saved = projectAiMessageService.importExternalMessage(
                        projectId, userId,
                        row.path("conversationId").asText(null),
                        row.path("role").asText(null),
                        row.path("content").asText(null),
                        row.path("displayContent").asText(null),
                        row.path("sourceChannel").asText(null),
                        row.path("sourceMessageId").isNumber() ? row.path("sourceMessageId").asLong() : null,
                        createdAt,
                        row.path("amountNote").asText(null));
                if (saved != null) {
                    imported++;
                    String title = row.path("title").asText(null);
                    if (title != null && !title.isBlank()) {
                        titles.put(saved.getConversationId(), title);
                    }
                }
                // 导入成功或被拒（空白/坏 role，永远导不进去）都 ACK；只有项目缺失留置
                ackIds.add(rowId);
            }
            for (Map.Entry<String, String> e : titles.entrySet()) {
                projectAiMessageService.updateConversationTitle(e.getKey(), e.getValue());
            }
            if (!ackIds.isEmpty()) {
                ObjectNode body = mapper.createObjectNode();
                ArrayNode arr = body.putArray("ids");
                for (Long id : ackIds) arr.add(id);
                HttpResponse<String> ack = authed("POST", "/api/mobile/conversations/ack",
                        mapper.writeValueAsString(body));
                if (!okEnvelope(ack)) {
                    log.warn("手机同步：对话镜像 ACK 失败（已导入 {} 条，下轮按幂等键去重）", imported);
                }
            }
            if (imported > 0) {
                log.info("手机同步：插件对话镜像导入 {} 条消息", imported);
            }
        } catch (Exception e) {
            log.warn("手机同步：对话镜像轮询异常（下轮重试）", e);
        }
    }

    /** Independent whole-conversation transport; old Office queues and old servers remain unaffected. */
    void pollAssistantCopies() {
        if(!active() || assistantCopyImporter==null || !assistantCopyRunning.compareAndSet(false,true))return;
        try {
            long generation=accountService.connectionVersion();
            CatalogSession session=beginCatalogSession(catalogAccountScope());
            var frozen=new DesktopAssistantCopyImportService.Session(tokenBaseUrl(session.token()),accountService.currentAccountIdOrNull(),
                    accountService.accountFingerprintOrNull(),generation,deviceId(),localIdentityService.localUserId());
            requireAssistantSession(session,frozen);
            // Local committed receipts outlive cloud payload expiry and deleted local conversations.
            retryAssistantAcknowledgements(session,frozen);
            HttpResponse<String> response=catalogExchange(session,"GET",
                    "/api/mobile/assistant/desktop-copies/pending?deviceId="+frozen.deviceId(),null);
            requireAssistantSession(session,frozen);
            if(!okEnvelope(response))return; // Includes 404 while the new endpoint has not been deployed.
            JsonNode pending=mapper.readTree(response.body()).path("data");
            if(!pending.isArray())return;
            for(JsonNode envelope:pending) {
                try {
                    requireAssistantSession(session,frozen);
                    java.time.Instant expires=java.time.Instant.parse(envelope.path("expiresAt").asText());
                    if(!expires.isAfter(java.time.Instant.now()))continue;
                    String status="DELIVERED",error=null;
                    com.checkba.model.entity.DesktopAssistantCopyReceipt imported=null;
                    try { imported=assistantCopyImporter.importCopy(frozen,envelope); }
                    catch(DesktopAssistantCopyImportService.Rejected rejected){status="FAILED";error=rejected.getMessage();}
                    // Transient database/IO failures escape before this point, leaving the cloud item queued.
                    requireAssistantSession(session,frozen);
                    String requestId=envelope.path("requestId").asText();
                    if(!UUID.fromString(requestId).toString().equals(requestId))continue;
                    ObjectNode ack=mapper.createObjectNode().put("deviceId",frozen.deviceId())
                            .put("targetProjectUid",envelope.path("targetProjectUid").asText())
                            .put("sha256",envelope.path("sha256").asText()).put("status",status);
                    if(error!=null)ack.put("error",error);
                    HttpResponse<String> result=catalogExchange(session,"POST",
                            "/api/mobile/assistant/desktop-copies/"+requestId+"/ack",mapper.writeValueAsString(ack));
                    requireAssistantSession(session,frozen);
                    if(!okEnvelope(result))log.debug("Assistant copy acknowledgement deferred");
                    else if(imported!=null && assistantCopyReceipts!=null)
                        assistantCopyReceipts.markAcknowledged(imported.getId(),java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
                } catch(Exception failure) {
                    log.debug("Assistant copy pending retry ({})",failure.getClass().getSimpleName());
                }
            }
        } catch(Exception failure) {
            log.debug("Assistant copy polling deferred ({})",failure.getClass().getSimpleName());
        } finally { assistantCopyRunning.set(false); }
    }

    private void retryAssistantAcknowledgements(CatalogSession session,DesktopAssistantCopyImportService.Session frozen) {
        if(assistantCopyReceipts==null)return;
        String scope=DesktopAssistantCopyImportService.sha256(frozen.site()+"\n"+frozen.accountId());
        for(var receipt:assistantCopyReceipts.findByAccountScopeAndTargetDeviceIdAndAcknowledgedAtIsNullOrderByImportedAtAsc(scope,frozen.deviceId())) {
            try {
                requireAssistantSession(session,frozen);
                String requestId=receipt.getRequestId();
                if(!UUID.fromString(requestId).toString().equals(requestId))continue;
                ObjectNode ack=mapper.createObjectNode().put("deviceId",frozen.deviceId())
                        .put("targetProjectUid",receipt.getProjectUid()).put("sha256",receipt.getSha256()).put("status","DELIVERED");
                HttpResponse<String> result=catalogExchange(session,"POST",
                        "/api/mobile/assistant/desktop-copies/"+requestId+"/ack",mapper.writeValueAsString(ack));
                requireAssistantSession(session,frozen);
                if(okEnvelope(result))assistantCopyReceipts.markAcknowledged(receipt.getId(),java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
            } catch(Exception failure) {
                log.debug("Assistant committed receipt acknowledgement deferred ({})",failure.getClass().getSimpleName());
            }
        }
    }

    private void requireAssistantSession(CatalogSession session,DesktopAssistantCopyImportService.Session frozen) {
        if(!active()||!frozen.deviceId().equals(deviceId()))throw new IllegalStateException("ASSISTANT_COPY_SESSION_CHANGED");
        requireCatalogAccountScope(session.scope());
        if(!frozen.site().equals(tokenBaseUrl(session.token())))throw new IllegalStateException("ASSISTANT_COPY_SITE_CHANGED");
        assistantCopyImporter.requireSession(frozen);
    }

    // ==================== 跨设备文件传输（dev-board#251 B 侧） ====================

    /**
     * 传输命令轮询：跟在 pollInbox 每轮末尾；命中热窗口后由独立线程以短间隔连续追加调用
     * （见 {@link #enterHotWindow()}）。逐条处理，单条失败不影响其余。
     */
    void pollTransferCommands() {
        if (!active()) return;
        if (transferCommandsUnsupported) return;
        String account = accountService.accountFingerprintOrNull();
        try {
            HttpResponse<String> resp = authed("GET",
                    "/api/mobile/transfer/commands?deviceId=" + deviceId(), null);
            if (resp == null) return;
            if (resp.statusCode() == 404) {
                transferCommandsUnsupported = true;
                log.info("手机同步：服务器未开通跨设备传输（/transfer/commands 404），"
                        + "本次运行不再轮询（服务器升级后重启桌面端恢复）");
                return;
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return;
            JsonNode body = mapper.readTree(resp.body());
            JsonNode commands = body.path("commands");
            boolean handledAny = false;
            if (commands.isArray()) {
                forgetIncompleteExcept(account, commands, true);
                for (JsonNode cmd : commands) {
                    // 没收全、还在等下一次的投送不算「处理过」，否则热窗口一直续下去
                    if (waitingToRetry(-cmd.path("id").asLong())) continue;
                    try {
                        handleTransferCommand(account, cmd);
                    } catch (Exception e) {
                        log.warn("手机同步：传输命令 {} 处理失败（不影响其余命令）",
                                cmd.path("id").asLong(), e);
                    }
                    handledAny = true;
                }
            }
            if (body.path("hot").asBoolean(false) || handledAny) {
                enterHotWindow();
            }
        } catch (Exception e) {
            log.warn("手机同步：传输命令轮询异常（下轮重试）", e);
        }
    }

    private void handleTransferCommand(String account, JsonNode cmd) throws IOException, InterruptedException {
        long id = cmd.path("id").asLong();
        String kind = cmd.path("kind").asText("");
        switch (kind) {
            case "LIST":
                handleListCommand(id, cmd);
                break;
            case "PULL":
                handlePullCommand(id, cmd);
                break;
            case "PUSH":
                handlePushCommand(account, id, cmd);
                break;
            default:
                // 前向兼容：服务端以后加新 kind，旧桌面端不该炸，跳过就好
                log.debug("手机同步：未知传输命令类型 {}（id={}），跳过", kind, id);
        }
    }

    /** LIST：组本机项目的文件清单（含文件夹）上报；项目不存在/不属本机用户则 /fail。 */
    private void handleListCommand(long id, JsonNode cmd) {
        Long userId = localIdentityService.localUserId();
        Long projectId = parseLongOrNull(cmd.path("projectKey").asText());
        Project project = projectId == null ? null : projectRepository.findById(projectId).orElse(null);
        if (project == null || !userId.equals(project.getUserId())) {
            failTransfer(id, LangText.of("项目不存在或已删除", "The project does not exist or has been deleted"));
            return;
        }
        List<ProjectFile> tree = projectFileService.getFileTree(projectId);
        Map<Long, ProjectFile> byId = new HashMap<>();
        for (ProjectFile f : tree) {
            if (f.getId() != null) byId.put(f.getId(), f);
        }
        ObjectNode body = mapper.createObjectNode();
        ArrayNode files = body.putArray("files");
        int totalCount = 0;
        for (ProjectFile f : tree) {
            totalCount++;
            if (files.size() >= 2000) continue; // 只上报前 2000 条，仍统计完整数量
            ObjectNode e = files.addObject();
            e.put("id", String.valueOf(f.getId()));
            if (projectCatalog != null) e.put("uid", projectCatalog.ensureFileUid(f));
            else if (f.getUid() != null) e.put("uid", f.getUid());
            e.put("name", f.getName());
            e.put("path", listEntryPath(f, byId));
            e.put("isFolder", Boolean.TRUE.equals(f.getIsFolder()));
            if (f.getParentId() == null) e.putNull("parentId");
            else e.put("parentId", f.getParentId().toString());
            e.put("size", f.getFileSize() == null ? 0L : f.getFileSize());
        }
        body.put("totalCount", totalCount);
        String payload;
        try {
            payload = mapper.writeValueAsString(body);
        } catch (Exception e) {
            log.warn("手机同步：传输命令 {} 清单序列化失败", id, e);
            return;
        }
        HttpResponse<String> resp = authed("POST", "/api/mobile/transfer/" + id + "/files", payload);
        if (!okEnvelope(resp)) {
            log.warn("手机同步：传输命令 {} 清单上报失败", id);
        }
    }

    /** 清单条目的 path：按 parentId 逐级拼文件夹名以 "/" 连接，根下就是文件名。 */
    private static String listEntryPath(ProjectFile file, Map<Long, ProjectFile> byId) {
        Deque<String> segments = new ArrayDeque<>();
        segments.addFirst(file.getName());
        Long parentId = file.getParentId();
        int depth = 0;
        while (parentId != null && depth++ < 32) {
            ProjectFile parent = byId.get(parentId);
            if (parent == null) break;
            segments.addFirst(parent.getName());
            parentId = parent.getParentId();
        }
        return String.join("/", segments);
    }

    /**
     * PULL：把本机 remoteFileId 对应的文件流式回传。校验不过（文件/项目不存在或不属本机
     * 用户、文件与命令所在项目不一致）是确定性失败 → /fail；网络/IO 失败（含读盘失败）
     * 不报 fail，留待下轮重试——两者不能混为一谈，否则瞬态故障会被误判成永久失败退款。
     */
    private void handlePullCommand(long id, JsonNode cmd) {
        Long userId = localIdentityService.localUserId();
        Long projectId = parseLongOrNull(cmd.path("projectKey").asText());
        Long remoteFileId = parseLongOrNull(cmd.path("remoteFileId").asText());
        ProjectFile file = null;
        if (remoteFileId != null) {
            try {
                file = projectFileService.getFile(remoteFileId);
            } catch (Exception e) {
                file = null;
            }
        }
        Project project = projectId == null ? null : projectRepository.findById(projectId).orElse(null);
        boolean valid = file != null && project != null && userId.equals(project.getUserId())
                && projectId.equals(file.getProjectId()) && !Boolean.TRUE.equals(file.getIsFolder());
        if (!valid) {
            failTransfer(id, LangText.of("文件不存在或已移动", "The file does not exist or has been moved"));
            return;
        }
        if (cmd.path("previewOnly").asBoolean() && !MobilePreviewPolicy.supports(file.getName())) {
            failTransfer(id, MobilePreviewPolicy.unsupported());
            return;
        }
        String fileName = file.getName();
        try {
            var resource = storageServiceFactory.getStorageService().load(file.getFilePath());
            try (InputStream in = resource.getInputStream()) {
                uploadPulledFile(id, fileName, in);
            }
        } catch (Exception e) {
            log.warn("手机同步：传输命令 {} 拉取上传失败，留待下轮重试", id, e);
        }
    }

    /** PULL 上传：60 秒的默认超时不够传 200MB，单独给 10 分钟；multipart 真流式，不缓冲整份文件。 */
    private void uploadPulledFile(long id, String fileName, InputStream fileStream)
            throws IOException, InterruptedException {
        String token = currentToken();
        if (token == null) return;
        String boundary = MultipartBody.newBoundary();
        HttpRequest req = request(token, "/api/mobile/transfer/" + id + "/upload", Duration.ofMinutes(10))
                .header("X-Session-Id", token)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(MultipartBody.filePublisher(boundary, "file", fileName, fileStream))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (authRejected(resp)) {
            // 文件流已经读过一次没法重放：作废令牌，交给下一轮用新令牌重新发起整条 PULL
            invalidateToken();
            log.warn("手机同步：传输命令 {} 上传鉴权被拒，令牌已作废，下轮重新拉取", id);
            return;
        }
        if (!okEnvelope(resp)) {
            log.warn("手机同步：传输命令 {} 上传响应异常 status={}", id, resp.statusCode());
        }
    }

    /**
     * PUSH：下载对方投来的内容，落到本机 projectKey 对应项目「跨设备文件/YYYY-MM-DD/」。
     * 与 landAndAck 的现场影像不同：PUSH 有退款通道，项目确定不存在要 /fail 触发云端退款，
     * 不能像 media 那样只告警留置。
     */
    private void handlePushCommand(String account, long id, JsonNode cmd) throws IOException, InterruptedException {
        Long userId = localIdentityService.localUserId();
        Long projectId = parseLongOrNull(cmd.path("projectKey").asText());
        Project project = projectId == null ? null : projectRepository.findById(projectId).orElse(null);
        if (project == null || !userId.equals(project.getUserId())) {
            failTransfer(id, LangText.of("项目不存在或已删除", "The project does not exist or has been deleted"));
            return;
        }
        // 幂等判据同 landAndAck：按命令编号认，跨天、改名、删进回收站都认得出。命令编号只在同一个云端账号内唯一
        Map<String, String> ids = Map.of(TRANSFER_ID_KEY, documentOrigin() + ":" + id);
        if (findReceived(projectFileService.filesIncludingRecycled(projectId), ids) != null) {
            ackTransfer(id);
            return;
        }
        String token = currentToken();
        if (token == null) return;
        HttpResponse<InputStream> content;
        try {
            HttpRequest req = request(token, "/api/mobile/transfer/" + id + "/content", Duration.ofMinutes(10))
                    .header("X-Session-Id", token).GET().build();
            content = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            log.warn("手机同步：传输命令 {} 内容下载异常，留待下轮重试", id, e);
            return;
        }
        // 拒绝响应也是 HTTP 200（JSON 信封）——不验 Content-Type 就落盘，同 landAndAck 的地雷
        String contentType = content.headers().firstValue("Content-Type").orElse("");
        if (content.statusCode() < 200 || content.statusCode() >= 300
                || !contentType.startsWith("application/octet-stream")) {
            try (InputStream in = new com.checkba.util.DeadlineInputStream(content.body(), inboxBodyDeadline)) { in.transferTo(OutputStream.nullOutputStream()); }
            log.warn("手机同步：传输命令 {} 内容下载失败 status={} contentType={}",
                    id, content.statusCode(), contentType);
            return;
        }

        String fileName = landedPushFileName(cmd.path("fileName").asText("file"), id);
        String ext = "";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0 && dot < fileName.length() - 1) ext = fileName.substring(dot + 1).toLowerCase();
        // 投送平时不进收件状态，只有没收全时才显示，收全后随之改成已保存
        ObjectNode shown = cmd.<ObjectNode>deepCopy().put("id", -id);
        try (ExactLengthInputStream in = wholeBody(content, cmd)) {
            ProjectFile landed = landReceived(projectId, TRANSFER_ROOT_FOLDER, LocalDate.now().toString(), fileName, ext,
                    in.expected(), ids, in, userId);
            log.info("手机同步：投送命令 {} 已落盘 项目={} 文件名={}",
                    id, projectId, LogSafe.chars(landed.getName()));
            if (receiptShown(-id)) receipt(account, shown, "saved", "", landed);
        } catch (Exception e) {
            log.warn("手机同步：传输命令 {} 落盘失败，留待下轮重试", id, LogSafe.trace(e));
            if (receivedIncomplete(e)) recordIncomplete(account, shown);
            return;
        }
        ackTransfer(id);
    }

    private void ackTransfer(long id) {
        HttpResponse<String> ack = authed("POST", "/api/mobile/transfer/" + id + "/ack", "{}");
        if (!okEnvelope(ack)) {
            log.warn("手机同步：传输命令 {} ACK 失败（已落盘，下轮按编号认出后补 ACK）", id);
        }
    }

    /** PUSH 落盘文件名 = 原名 + t<命令 id>，便于辨认；重收靠登记行里的编号认，不靠名字。 */
    static String landedPushFileName(String fileName, long commandId) {
        String n = fileName == null ? "" : fileName.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).trim();
        if (n.isEmpty()) n = "file";
        String marker = "t" + commandId;
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) + "-" + marker + n.substring(dot) : n + "-" + marker;
    }

    /** B 报确定性失败（文件/项目不存在）：触发云端 FAILED + 退款（如已扣）。 */
    private void failTransfer(long id, String message) {
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("message", message);
            HttpResponse<String> resp = authed("POST", "/api/mobile/transfer/" + id + "/fail",
                    mapper.writeValueAsString(body));
            if (!okEnvelope(resp)) {
                log.warn("手机同步：传输命令 {} 上报失败也没能成功（下轮重试）", id);
            }
        } catch (Exception e) {
            log.warn("手机同步：传输命令 {} 上报失败异常", id, e);
        }
    }

    private static Long parseLongOrNull(String value) {
        try {
            return Long.parseLong(value);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 命中传输往来（服务端 hot=true 或本轮处理过任意命令）：顺延热窗口截止时间，
     * 并确保热循环线程在跑。AtomicBoolean 防重入——循环自身调用 pollTransferCommands 时
     * 再次命中热窗口只会顺延 transferHotUntil，不会再启动第二条循环。
     */
    private void enterHotWindow() {
        if (closed) return;
        transferHotUntil = System.currentTimeMillis() + TRANSFER_HOT_WINDOW_MS;
        if (hotLoopRunning.compareAndSet(false, true)) {
            ensureHotExecutor().submit(this::runHotLoop);
        }
    }

    private synchronized ExecutorService ensureHotExecutor() {
        if (hotExecutor == null) {
            hotExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "mobile-transfer-hot-poll");
                t.setDaemon(true);
                return t;
            });
        }
        return hotExecutor;
    }

    private void runHotLoop() {
        try {
            while (true) {
                try {
                    Thread.sleep(TRANSFER_HOT_POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (closed || !active() || System.currentTimeMillis() >= transferHotUntil) return;
                pollTransferCommands();
            }
        } finally {
            hotLoopRunning.set(false);
        }
    }

    // ==================== 门铃流与参考读取（dev-board#718 #719） ====================

    /**
     * 门铃看门人：账户连上之后才谈得上建流，而账户可能在启动之后才连——所以这件事要反复看，
     * 不能只在 @PostConstruct 做一次。已在跑、旧服务器不支持、已关停时都是空操作。
     */
    @Scheduled(initialDelay = 20_000, fixedDelay = 30_000)
    public void ensureDoorbell() {
        if (!active() || streamUnsupported || doorbellStopped) return;
        startDoorbell();
    }

    /**
     * 系统刚从睡眠醒来（dev-board#1918）：睡前的连接多半已经死了又没人通知，不等 {@link #DOORBELL_SILENT_MS}，
     * 立即在新连接上重连；正在退避等待的也不等了。
     */
    public void reconnectAfterWake() {
        wakes.incrementAndGet();
        renewHttp();
        if (doorbellStopped || !doorbellRunning.get()) return; // 没起门铃的，ensureDoorbell 会管
        log.info("手机同步：系统已唤醒，重建桌面端常连");
        pollDelay = 0;
        pollNotBefore = System.nanoTime();
        doorbellWake.release();
        Runnable abort = doorbellAbort;
        if (abort != null) abort.run();
    }

    /**
     * 丢开已建的连接。HTTP/2 下门铃与取件共用一条连接，线断了却没人知道时，只重开门铃会又落回那条死连接上，
     * 取件也一直超时。旧客户端不关：上面可能还有正在传的大文件，走完就由回收清理。
     */
    private void renewHttp() {
        http = newHttpClient();
    }

    boolean takenOver() {
        return doorbellTakenOver;
    }

    /** 起门铃线程（已在跑则什么也不做）。 */
    void startDoorbell() {
        if (doorbellStopped || !doorbellRunning.compareAndSet(false, true)) return;
        doorbellExecutor().submit(this::runDoorbell);
    }

    /**
     * 关停全部后台循环（热轮询、门铃、取件）：进程收尾与测试收尾都用它（dev-board#2107）。
     * 热循环每轮会按当时的窗口常量顺延截止时间，不关停就可能对着早已关掉的端口再轮询两分钟；
     * 该端口被后面别的测试的本地服务器复用时，请求就打到人家身上。
     */
    @jakarta.annotation.PreDestroy
    void shutdown() {
        closed = true;
        stopDoorbell();
        ExecutorService hot = hotExecutor;
        if (hot != null) hot.shutdownNow();
    }

    /** 关停门铃：别让 daemon 线程带着退避循环活过来源对象。 */
    void stopDoorbell() {
        doorbellStopped = true;
        ExecutorService executor = doorbellExecutor;
        if (executor != null) executor.shutdownNow();
        ExecutorService nudges = nudgeExecutor;
        if (nudges != null) nudges.shutdownNow();
        ExecutorService watch = doorbellWatch;
        if (watch != null) watch.shutdownNow();
    }

    private synchronized ScheduledExecutorService doorbellWatch() {
        if (doorbellWatch == null) {
            doorbellWatch = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mobile-relay-doorbell-watch");
                t.setDaemon(true);
                return t;
            });
        }
        return doorbellWatch;
    }

    private synchronized ExecutorService doorbellExecutor() {
        if (doorbellExecutor == null) {
            doorbellExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "mobile-relay-doorbell");
                t.setDaemon(true);
                return t;
            });
        }
        return doorbellExecutor;
    }

    /** 门铃流的一轮结果：决定下一轮要不要连、等多久。 */
    enum Doorbell { CONNECTED, FAILED, SUPERSEDED, UNSUPPORTED, REBIND, SILENT }

    /**
     * 断线重连循环：连上并活够 {@link #DOORBELL_STABLE_MS} 才把退避复位；被别的连接顶掉
     * （superseded）时按最大退避等，免得同机多个实例共用 relay 身份互相顶成死循环
     * （mobile-sync 地雷 8 的同形状风险）。
     */
    private void runDoorbell() {
        long backoff = DOORBELL_MIN_BACKOFF_MS;
        java.util.concurrent.ScheduledFuture<?> poll = null;
        try {
            poll = doorbellWatch().scheduleWithFixedDelay(this::pollWhileDoorbellIsDown, POLL_MS, POLL_MS, TimeUnit.MILLISECONDS);
            while (active() && !streamUnsupported && !doorbellStopped) {
                Doorbell outcome;
                long openedAt = System.currentTimeMillis();
                doorbellTakenOver = false;
                try {
                    outcome = openDoorbellStream();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    outcome = Doorbell.FAILED;
                    log.debug("手机同步：门铃流断开（{}），稍后重连", e.getClass().getSimpleName());
                }
                if (outcome == Doorbell.UNSUPPORTED || doorbellStopped || !active()) return;
                doorbellTakenOver = outcome == Doorbell.SUPERSEDED;
                // 刚断开就去取一次：重连前的空档里云端照样算这台电脑在线，手机的请求也不用等
                if (outcome == Doorbell.CONNECTED) pollWhileDoorbellIsDown();
                backoff = nextDoorbellBackoff(backoff, outcome, System.currentTimeMillis() - openedAt);
                try {
                    if (doorbellWake.tryAcquire(backoff, TimeUnit.MILLISECONDS)) {
                        doorbellWake.drainPermits();
                        backoff = DOORBELL_MIN_BACKOFF_MS;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } finally {
            if (poll != null) poll.cancel(false);
            doorbellRunning.set(false);
        }
    }

    /**
     * 门铃不通时隔 {@link #POLL_MS} 主动取一次件（dev-board#1918）：公司代理把门铃流攒住，或一到时间就切断它时，
     * 手机的请求照样在期限内送到；一有动静就停。请求带 {@code polling=1}，云端据此把这台电脑算在线。
     */
    private void pollWhileDoorbellIsDown() {
        DoorbellSilence heard = doorbellHeard;
        if (doorbellTakenOver || heard != null && heard.ms() < DOORBELL_QUIET_MS) {
            pollDelay = 0;
            pollNotBefore = System.nanoTime();
            pollCount.set(0);
            return;
        }
        if (doorbellStopped || System.nanoTime() - pollNotBefore < 0 || !pollRunning.compareAndSet(false, true)) return;
        try {
            nudgeExecutor().submit(() -> {
                try {
                    boolean relay = assignmentRelayEnabled && desktopAssignmentRelayHandler != null && !assignmentRelayUnsupported;
                    boolean reached = !relay || collectAssignmentRelayRequests(true);
                    if (!relay) {
                        reached = collectReferenceRequests(true);
                    } else if (reached && pollCount.getAndIncrement() % POLL_REF_EVERY == 0) {
                        // 读项目文件可能很久，不能挡住下一次取件
                        dispatchNudge("ref", () -> collectReferenceRequests(true));
                    }
                    pollDelay = reached ? 0 : Math.min(Math.max(pollDelay, POLL_MS) * 2, POLL_MAX_MS);
                    pollNotBefore = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(pollDelay);
                } finally {
                    pollRunning.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            pollRunning.set(false); // 关停中
        }
    }

    /**
     * 下一轮的退避时长。
     *
     * @param current  本轮用的退避
     * @param outcome  本轮结局
     * @param livedMs  这条流从发起请求到断开活了多久
     *
     * <p>只有<b>活够 {@link #DOORBELL_STABLE_MS} 的 CONNECTED</b> 才复位：连上即被断的形态
     * （relay 前的 nginx 对 SSE 配错/过载，头发完就关）同样会走到 CONNECTED，按它复位
     * 就是每秒一次重连、每秒一次令牌查库，而且永远不会自己好。短命连接一律继续翻倍。
     *
     * <p>REBIND 是本机主动断开去换账号令牌的，不算故障，照常立刻重连。SILENT 本身已经等满了
     * {@link #DOORBELL_SILENT_MS}，再快也是 76 秒一次，不必再加码。
     */
    static long nextDoorbellBackoff(long current, Doorbell outcome, long livedMs) {
        long doubled = Math.min(Math.max(current, DOORBELL_MIN_BACKOFF_MS) * 2, DOORBELL_MAX_BACKOFF_MS);
        return switch (outcome) {
            case REBIND, SILENT -> DOORBELL_MIN_BACKOFF_MS;
            case CONNECTED -> livedMs >= DOORBELL_STABLE_MS ? DOORBELL_MIN_BACKOFF_MS : doubled;
            case SUPERSEDED -> DOORBELL_MAX_BACKOFF_MS;
            default -> doubled;
        };
    }

    /**
     * 连一次门铃流并一直读到断开。
     *
     * <p>不设整条流的总时限（它本来就要一直开着），只设「多久没有动静」的期限：从发起请求算起，
     * 每读到一行重新计时，满 {@link #DOORBELL_SILENT_MS} 就断开重连（dev-board#1918）。连响应头都等不到的也算。
     * 计时取墙上时钟与单调时钟里走得多的那个：睡眠期间后者会停，用户改系统时间会让前者倒退。
     *
     * <p>换账号守卫：云端在**建连那一刻**把这条流登记在 (userId, deviceId) 名下，之后不再
     * 重新鉴权。用户换账号后其余出站都经 {@link #currentToken()} 自动改投新账号，唯独这条流
     * 还挂在旧账号上——新账号那边 {@code isOnline} 恒为假，ref_list / ref_read 直接被拒，
     * 且报的是「桌面端版本较旧」这种完全不对的诊断。所以每读到一行就比一次账户指纹
     * （云端每 15 秒一个 ping，至多晚一个 ping 的工夫），变了就断开重连。
     */
    private Doorbell openDoorbellStream() throws IOException, InterruptedException {
        String token = currentToken();
        if (token == null) return Doorbell.FAILED;
        String boundFingerprint = accountService.accountFingerprintOrNull();
        HttpRequest req = HttpRequest.newBuilder(
                        URI.create(tokenBaseUrl(token) + "/api/mobile/desktop/stream?deviceId=" + deviceId()))
                .header("X-Session-Id", token)
                .header("Accept", "text/event-stream")
                // 连上就让手机看得到是哪台电脑，不等目录推送；头里放不了中文，编码后再带
                .header("X-Device-Name", java.net.URLEncoder.encode(deviceName(), StandardCharsets.UTF_8))
                .GET().build();
        CompletableFuture<HttpResponse<java.util.stream.Stream<String>>> pending =
                http.sendAsync(req, HttpResponse.BodyHandlers.ofLines());
        // 还没有响应的取消掉；已经在读的关掉响应体，读流的线程随即醒来
        Runnable abort = () -> {
            if (!pending.cancel(true)) pending.thenAccept(r -> r.body().close());
        };
        DoorbellSilence silence = new DoorbellSilence();
        AtomicBoolean silent = new AtomicBoolean();
        long every = Math.max(1, DOORBELL_SILENT_MS / DOORBELL_SILENT_CHECKS);
        var watch = doorbellWatch().scheduleWithFixedDelay(() -> {
            if (silence.ms() < DOORBELL_SILENT_MS || !silent.compareAndSet(false, true)) return;
            log.info("手机同步：桌面端常连 {} 秒没有动静，断开重连", DOORBELL_SILENT_MS / 1000);
            renewHttp();
            abort.run();
        }, every, every, TimeUnit.MILLISECONDS);
        doorbellAbort = abort;
        try {
            if (doorbellWake.availablePermits() > 0) abort.run(); // 唤醒恰好落在发起与登记之间
            Doorbell outcome = readDoorbellStream(pending.get(), boundFingerprint, silence);
            return silent.get() ? Doorbell.SILENT : outcome;
        } catch (InterruptedException e) {
            abort.run(); // 关停：别把连接留在后面
            throw e;
        } catch (ExecutionException | RuntimeException e) {
            if (silent.get()) return Doorbell.SILENT;
            throw e instanceof ExecutionException && e.getCause() instanceof IOException io
                    ? io : new IOException(e);
        } finally {
            watch.cancel(false);
            doorbellAbort = null;
            doorbellHeard = null;
        }
    }

    /** 距上一次有动静多久。 */
    private static final class DoorbellSilence {
        private volatile long wall = System.currentTimeMillis();
        private volatile long mono = System.nanoTime();

        void reset() {
            wall = System.currentTimeMillis();
            mono = System.nanoTime();
        }

        long ms() {
            return Math.max(System.currentTimeMillis() - wall, (System.nanoTime() - mono) / 1_000_000);
        }
    }

    private Doorbell readDoorbellStream(HttpResponse<java.util.stream.Stream<String>> resp, String boundFingerprint,
                                        DoorbellSilence silence) {
        Doorbell early = doorbellEarlyExit(resp.statusCode(), resp.body());
        if (early != null) return early;

        boolean ready = false;
        String event = null;
        try (java.util.stream.Stream<String> lines = resp.body()) {
            for (java.util.Iterator<String> it = lines.iterator(); it.hasNext(); ) {
                String line = it.next();
                silence.reset();
                if (doorbellStopped || !active()) return Doorbell.CONNECTED;
                if (accountSwitched(boundFingerprint)) {
                    log.info("手机同步：账户已切换，重建桌面端常连");
                    return Doorbell.REBIND;
                }
                if (line.startsWith("event:")) {
                    event = line.substring("event:".length()).trim();
                    if ("ready".equals(event)) {
                        ready = true;
                        doorbellHeard = silence;
                        // 没连上那会儿来的请求没有门铃可按，补取一次
                        if (assignmentRelayEnabled) dispatchNudge("assignment", this::pollAssignmentRelayRequests);
                        dispatchNudge("ref", this::pollReferenceRequests);
                        log.info("手机同步：桌面端常连已建立");
                    } else if ("superseded".equals(event)) {
                        log.info("手机同步：桌面端常连被同设备的新连接顶替");
                        return Doorbell.SUPERSEDED;
                    }
                } else if (line.startsWith("data:")) {
                    if ("nudge".equals(event)) {
                        handleNudge(line.substring("data:".length()).trim());
                    }
                    event = null;
                }
            }
        } catch (java.io.UncheckedIOException e) {
            // 代理到点硬切断：连上过就不算故障，否则活满一分钟的连接也会把重连间隔翻到上限（dev-board#1918）
            if (!ready) throw e;
        }
        return ready ? Doorbell.CONNECTED : Doorbell.FAILED;
    }

    /**
     * 门铃响应的非 2xx 分支：<b>先关掉响应体，再收工</b>。
     *
     * <p>{@code BodyHandlers.ofLines()} 交回来的是惰性流：订阅一直挂着，直到流被消费完或被
     * close。提前 return 而不碰 {@code resp.body()} 的话，这条连接（HTTP/2 下是这条 stream）
     * 永远不释放。而 {@code http} 是本类所有出站共用的一个客户端——取件轮询、传输命令、
     * 参考结果回传都走它。relay 前面的 nginx 502/503 一段时间，门铃就按退避一遍遍重连，
     * 每次漏一条，攒到 MAX_CONCURRENT_STREAMS 就把其余手机同步功能一起拖死，直到重启进程。
     *
     * @return 非 2xx 时的结局；2xx 返回 null，由调用方接着读这条流
     */
    Doorbell doorbellEarlyExit(int status, java.util.stream.Stream<String> body) {
        if (status >= 200 && status < 300) return null;
        if (body != null) body.close();
        if (status == 404) {
            streamUnsupported = true;
            log.info("手机同步：服务器未开通桌面端常连（/desktop/stream 404），"
                    + "本次运行不再尝试（服务器升级后重启桌面端恢复）");
            return Doorbell.UNSUPPORTED;
        }
        if (status == 401) {
            // SSE 没法回 JSON 信封，鉴权失败是裸 401：作废令牌，下一轮用新令牌重连
            invalidateToken();
        }
        return Doorbell.FAILED;
    }

    /** 门铃载荷只有类型，不含内容；按类型立刻去取件（取件本身仍走带令牌的普通请求）。 */
    private void handleNudge(String data) {
        String kind;
        try {
            kind = mapper.readTree(data).path("kind").asText("");
        } catch (Exception e) {
            return;
        }
        switch (kind) {
            case "ref" -> dispatchNudge(kind, this::pollReferenceRequests);
            case "transfer" -> dispatchNudge(kind, this::pollTransferCommands);
            case "assignment" -> {
                if (assignmentRelayEnabled) dispatchNudge(kind, this::pollAssignmentRelayRequests);
            }
            // 前向兼容：以后加的类型旧桌面端不认识，安静跳过
            default -> log.debug("手机同步：未知门铃类型 {}", kind);
        }
    }

    /**
     * 取件放到读流那条线程之外跑。
     *
     * <p>在门铃线程上直接取件的话，一次 200MB 的 PULL / PUSH（{@code Duration.ofMinutes(10)}）
     * 能把它按住十分钟，这期间流里后来的每一条 nudge 都读不到——而云端那侧
     * {@link ReferenceRequestStore#TTL_MS} 只有 60 秒，且 {@code stream.isOnline} 仍报在线，
     * 于是参考读取被照常受理、然后白等到超时，律师看到的是「桌面端 60 秒内未响应」。
     *
     * <p>每种取件各自一条任务、互不挡道；同种已经排着一次就不再追加——取件本来就是
     * 「把待办一次取空」，堆积没有意义。排队标记在任务**开始时**清掉，这样任务跑着时
     * 新来的 nudge 仍会再排一次（那是新到的待办，不能吞）。
     */
    private void dispatchNudge(String kind, Runnable task) {
        AtomicBoolean queued = nudgeQueued.computeIfAbsent(kind, k -> new AtomicBoolean());
        if (!queued.compareAndSet(false, true)) return;
        try {
            nudgeExecutor().submit(() -> {
                queued.set(false);
                try {
                    task.run();
                } catch (RuntimeException e) {
                    log.warn("手机同步：门铃取件 {} 异常（下一次门铃或轮询重试）", kind, e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            queued.set(false); // 关停中
        }
    }

    private synchronized ExecutorService nudgeExecutor() {
        if (nudgeExecutor == null) {
            // 缓存池：并发上限由 nudgeQueued 的按种类收敛管着（最多一种一条在跑、一条在排），
            // 不用固定线程数——固定 1 条就等于把参考读取排在十分钟的传输后面，正是要治的病
            nudgeExecutor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "mobile-relay-nudge");
                t.setDaemon(true);
                return t;
            });
        }
        return nudgeExecutor;
    }

    /** 建流时的账户指纹与此刻不一致 = 用户换了账号。指纹暂时取不到（null）不算换人。 */
    private boolean accountSwitched(String boundFingerprint) {
        String now = accountService.accountFingerprintOrNull();
        return now != null && !now.equals(boundFingerprint);
    }

    /**
     * 参考读取取件：门铃响时立刻调一次，此外跟在 pollInbox 每轮末尾兜底。
     * 逐条处理，单条失败不影响其余；结果必须回传，否则云端那一侧要白等 60 秒。
     */
    void pollReferenceRequests() {
        collectReferenceRequests(false);
    }

    /** @param polling 门铃不通时的主动取件；返回云端有没有正常答复 */
    private boolean collectReferenceRequests(boolean polling) {
        if (!active() || refUnsupported) return true;
        try {
            HttpResponse<String> resp = authed("GET",
                    "/api/mobile/ref/requests?deviceId=" + deviceId() + (polling ? "&polling=1" : ""), null);
            if (resp == null) return false;
            if (resp.statusCode() == 404) {
                refUnsupported = true;
                log.info("手机同步：服务器未开通参考读取（/ref/requests 404），"
                        + "本次运行不再轮询（服务器升级后重启桌面端恢复）");
                return true;
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return false;
            JsonNode requests = mapper.readTree(resp.body()).path("requests");
            for (JsonNode request : requests) {
                try {
                    handleReferenceRequest(request);
                } catch (Exception e) {
                    log.warn("手机同步：参考请求 {} 处理失败（不影响其余）",
                            request.path("id").asText(""), e);
                }
            }
            return true;
        } catch (Exception e) {
            log.warn("手机同步：参考请求轮询异常（下轮重试）", e);
            return false;
        }
    }

    /** id 只收 UUID 形态：它要拼进回传 URL，路径穿越的老坑（clientMediaId）不踩第二次。 */
    private static final java.util.regex.Pattern REF_REQUEST_ID =
            java.util.regex.Pattern.compile("[0-9a-zA-Z-]{1,64}");

    private void handleReferenceRequest(JsonNode request) throws IOException {
        String id = request.path("id").asText("");
        String kind = request.path("kind").asText("");
        if (!REF_REQUEST_ID.matcher(id).matches()) {
            log.warn("手机同步：参考请求标识不合法，跳过");
            return;
        }
        long started = System.currentTimeMillis();
        Map<String, Object> result;
        try {
            result = desktopRefHandler.handle(referencePayload(request));
        } catch (RuntimeException e) {
            // handler 承诺永不抛，这里只是最后一道：不回传等于让云端白等 60 秒
            log.warn("手机同步：参考请求 {} 处理异常", id, e);
            result = Map.of("ok", false, "error", "桌面端处理失败，可稍后重试。");
        }
        Object text = result.get("text");
        Object entries = result.get("entries");
        log.info("手机同步：参考请求 {} 已处理 kind={} ok={} chars={} entries={} 耗时={}ms", id, kind,
                result.get("ok"),
                text instanceof String s ? s.length() : 0,
                entries instanceof List<?> l ? l.size() : 0,
                System.currentTimeMillis() - started);
        HttpResponse<String> resp = authed("POST", "/api/mobile/ref/" + id + "/result",
                mapper.writeValueAsString(result));
        if (!okEnvelope(resp)) {
            log.warn("手机同步：参考请求 {} 结果回传失败", id);
        }
    }

    /** 只把契约里的字段交给 handler：云端以后多带字段也不会被当成参数悄悄生效。 */
    private static Map<String, Object> referencePayload(JsonNode request) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("id", request.path("id").asText(""));
        payload.put("kind", request.path("kind").asText(""));
        payload.put("projectKey", request.path("projectKey").asText(""));
        if (request.hasNonNull("path")) payload.put("path", request.path("path").asText());
        if (request.hasNonNull("keyword")) payload.put("keyword", request.path("keyword").asText());
        return payload;
    }

    /** 仅供单测装配手机交办实时中转处理器，保持 assignmentRelayEnabled 的生产默认值不变。 */
    void setDesktopAssignmentRelayHandlerForTest(DesktopAssignmentRelayHandler handler) {
        this.desktopAssignmentRelayHandler = handler;
        this.assignmentRelayUnsupported = false;
    }

    /** 仅供单测覆盖手机交办实时中转开关与处理器（例如验证显式关闭 opt-out）。 */
    void configureAssignmentRelayForTest(boolean enabled, DesktopAssignmentRelayHandler handler) {
        this.assignmentRelayEnabled = enabled;
        this.desktopAssignmentRelayHandler = handler;
        this.assignmentRelayUnsupported = false;
    }

    /** 手机「待你决定」实时中转取件（dev-board#2509 Slice 3 / Item 419）：默认开启，设 mobile.relay.assignments-enabled=false 可彻底关闭。 */
    void pollAssignmentRelayRequests() {
        collectAssignmentRelayRequests(false);
    }

    /** @param polling 门铃不通时的主动取件；返回云端有没有正常答复 */
    private boolean collectAssignmentRelayRequests(boolean polling) {
        if (!assignmentRelayEnabled || desktopAssignmentRelayHandler == null || !active()) return true;
        if (assignmentRelayUnsupported) return true;
        try {
            // 远程访问（dev-board#1918）：没打开时云端当场回绝，不把请求发过来
            String workbench = desktopAssignmentRelayHandler.workbenchCapability();
            // 从发请求之前起算，路上耽搁的也算；同一批里排在后面的，等前面几条的时间也算
            RelayDeadline asked = RelayDeadline.startingNow(wallClock, monoClock, wakes::get);
            HttpResponse<String> resp = authed("GET",
                    "/api/mobile/assignments/relay/requests?deviceId=" + deviceId()
                            + (workbench == null ? "" : "&workbench=" + workbench)
                            // 助理动作（dev-board#2588）：mobile.relay.assistants-enabled=false 时云端不会把它们发过来
                            + "&assistants=" + (desktopAssignmentRelayHandler.assistantsEnabled()
                            ? MobileAssignmentRelayStore.ON : MobileAssignmentRelayStore.OFF)
                            + (polling ? "&polling=1" : ""), null);
            if (resp == null) return false;
            if (resp.statusCode() == 404) {
                assignmentRelayUnsupported = true;
                log.info("手机同步：服务器未开通交办实时中转（/assignments/relay/requests 404），本次运行不再轮询");
                return true;
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return false;
            JsonNode requests = mapper.readTree(resp.body()).path("requests");
            for (JsonNode request : requests) {
                try {
                    handleAssignmentRelayRequest(request, asked);
                } catch (Exception e) {
                    log.warn("手机同步：交办中转请求 {} 处理失败（不影响其余）type={}",
                            request.path("id").asText(""), e.getClass().getSimpleName());
                }
            }
            return true;
        } catch (Exception e) {
            // 只记类型：解析出错时异常里带着请求正文的片段
            log.warn("手机同步：交办中转轮询异常（下轮重试）type={}", e.getClass().getSimpleName());
            return false;
        }
    }

    private void handleAssignmentRelayRequest(JsonNode request, RelayDeadline asked) throws IOException {
        String id = request.path("id").asText("");
        String action = request.path("action").asText("");
        if (!REF_REQUEST_ID.matcher(id).matches()) {
            log.warn("手机同步：交办中转请求标识不合法，跳过");
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", id);
        payload.put("action", action);
        if (request.hasNonNull("params") && request.get("params").isObject()) {
            payload.put("params", mapper.convertValue(request.get("params"),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
        }
        // 旧版本云端不发 remainingMs：按它最多等的 30 秒，从取件起算。发了却不是整数的，说不准，不执行
        JsonNode remaining = request.path("remainingMs");
        RelayDeadline deadline = remaining.isMissingNode() ? asked
                : asked.allowing(remaining.isIntegralNumber() ? remaining.asLong() : 0);
        Map<String, Object> result;
        try {
            result = desktopAssignmentRelayHandler.handle(payload, deadline);
            if (MobileAssistantRelayException.COMMAND_EXPIRED.equals(result.get("code"))) {
                log.warn("手机同步：手机指令 {} 已过期，没有执行 action={}", id, action.matches("[A-Z_]{1,40}") ? action : "?");
            }
        } catch (RuntimeException e) {
            log.warn("手机同步：交办中转请求 {} 处理异常 type={}", id, e.getClass().getSimpleName());
            result = Map.of("ok", false, "error", "桌面端处理失败，可稍后重试。");
        }
        HttpResponse<String> resp = authed("POST", "/api/mobile/assignments/relay/" + id + "/result?deviceId=" + deviceId(),
                mapper.writeValueAsString(result));
        if (!okEnvelope(resp)) {
            log.warn("手机同步：交办中转请求 {} 结果回传失败", id);
        }
    }

    // ==================== 凭据与传输 ====================

    private boolean active() {
        return enabled && localMode && accountService.currentKeyOrNull() != null;
    }

    /** 带令牌出站；鉴权失败时作废令牌重新桥接并重试一次。 */
    private HttpResponse<String> authed(String method, String path, String jsonBody) {
        String token = currentToken();
        if (token == null) return null;
        try {
            HttpResponse<String> resp = send(method, path, jsonBody, token);
            if (authRejected(resp)) {
                invalidateToken();
                token = currentToken();
                if (token == null) return resp;
                resp = send(method, path, jsonBody, token);
            }
            networkBlock = CompanyNetworkBlock.of(resp.statusCode());
            ServerMaintenance.note(String.valueOf(resp.uri()), resp.statusCode(), resp.body());
            return resp;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            else networkBlock = CompanyNetworkBlock.of(e);
            log.warn("手机同步：出站失败 {} {}", method, path, e);
            return null;
        }
    }

    /**
     * 鉴权被拒的两种形态都要认：裸 401，以及全站惯例的「HTTP 200 + code 4010 信封」
     * （GlobalExceptionHandler 对 UnauthorizedException 统一返回 200）。只看 401 的话，
     * 令牌失效后目录推送会被当成功、永不重桥接——上线冒烟时抓到的真形态。
     */
    private boolean authRejected(HttpResponse<String> resp) {
        if (resp.statusCode() == 401) return true;
        String body = resp.body();
        if (body == null || !body.startsWith("{")) return false;
        try {
            return mapper.readTree(body).path("code").asInt(0)
                    == com.checkba.config.GlobalExceptionHandler.CODE_UNAUTHENTICATED;
        } catch (Exception e) {
            return false;
        }
    }

    /** 业务成功 = HTTP 2xx 且（无信封 code 或 code==0）。4010 拒绝也是 200，光看状态码会误判。 */
    private boolean okEnvelope(HttpResponse<String> resp) {
        if (resp == null || resp.statusCode() < 200 || resp.statusCode() >= 300) return false;
        String body = resp.body();
        if (body == null || !body.startsWith("{")) return true;
        try {
            return mapper.readTree(body).path("code").asInt(0) == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private HttpResponse<String> send(String method, String path, String jsonBody, String token)
            throws IOException, InterruptedException {
        HttpRequest.Builder b = request(token, path);
        b.header("X-Session-Id", token);
        if (jsonBody != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpRequest req = b.build();
        if (!"GET".equals(method)) return http.send(req, HttpResponse.BodyHandlers.ofString());
        return retryTransientOnce(() -> http.send(req, HttpResponse.BodyHandlers.ofString()));
    }

    interface HttpCall<T> { T call() throws IOException, InterruptedException; }

    /**
     * 轮询 GET 遇到「握手被对端掐断 / 没收到任何字节就断开」时立刻再试一次（patrol 20261202-2250）：
     * 代理或 NAT 在路径上时，每隔一轮就有一次 SSLHandshakeException，状态栏随之闪红「需要处理」。
     * JDK 只会自动重试复用连接过期这一种情况，新连接握手失败不重试。只重试幂等 GET、只一次；超时不重试（免得翻倍等待）。
     */
    static <T> T retryTransientOnce(HttpCall<T> call) throws IOException, InterruptedException {
        try {
            return call.call();
        } catch (IOException e) {
            if (!droppedByPeer(e) || CompanyNetworkBlock.of(e) != null) throw e;
            log.debug("手机同步：连接被对端断开，立即重试一次: {}", e.toString());
            return call.call();
        }
    }

    /** HttpClient.send 会把底层异常包一层 IOException，所以顺着 cause 找。 */
    private static boolean droppedByPeer(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof javax.net.ssl.SSLHandshakeException || t instanceof java.io.EOFException) return true;
        }
        return false;
    }

    private HttpRequest.Builder request(String token, String path) {
        return request(token, path, Duration.ofSeconds(60));
    }

    /** 自定义超时的重载：PULL 上传 / PUSH 内容下载最大 200MB，60 秒默认超时不够用。 */
    private HttpRequest.Builder request(String token, String path, Duration timeout) {
        var builder=HttpRequest.newBuilder(URI.create(tokenBaseUrl(token) + path)).timeout(timeout);
        var snapshot=cloudEpoch.get();
        if(snapshot!=null && Objects.equals(token,snapshot.token())) builder.header("X-Cloud-Epoch",Long.toString(snapshot.epoch()));
        return builder;
    }

    /** 本产品自己的服务器：账户官网与手机中转。「检查连接」逐个去连，也是要请网管放行的全部地址；没登录也有。 */
    public List<String> serverAddresses() {
        String site = accountService.connectionSnapshot().baseUrl();
        return java.util.stream.Stream.of(relayBaseUrl(site), site).distinct().toList();
    }

    /** 要请网管放行的那个地址。 */
    private String relayHost() {
        String host = URI.create(relayBaseUrl(accountService.connectionSnapshot().baseUrl())).getHost();
        return host == null ? "" : host;
    }

    private String relayBaseUrl(String accountBaseUrl) {
        if (!configuredBaseUrl.isBlank()) return configuredBaseUrl;
        return com.checkba.brand.BrandConfig.get().host(
                com.checkba.version.OfficialCloudEndpoint.siteOf(accountBaseUrl), "cloudBackend");
    }

    private String tokenBaseUrl(String token) {
        synchronized (stateLock) {
            RelayState state = loadState();
            AccountService.ConnectionSnapshot connection = accountService.connectionSnapshot();
            if (!Objects.equals(token, state.token) || token == null
                    || !Objects.equals(connection.fingerprint(), state.accountFingerprint)
                    || !Objects.equals(relayBaseUrl(connection.baseUrl()), state.serverUrl))
                throw new IllegalStateException(LangText.of("账户已变化，请重试", "Account changed; please try again"));
            return state.serverUrl;
        }
    }

    /** 取当前令牌；没有或账户已换人则（重新）桥接。 */
    private String currentToken() {
        synchronized (stateLock) {
            RelayState s = loadState();
            AccountService.ConnectionSnapshot connection = accountService.connectionSnapshot();
            String fingerprint = connection.fingerprint();
            String baseUrl = relayBaseUrl(connection.baseUrl());
            if (baseUrl.equals(s.serverUrl) && s.token != null && fingerprint != null && fingerprint.equals(s.accountFingerprint)) {
                return s.token;
            }
            return bridgeLocked(s, connection, baseUrl);
        }
    }

    private void invalidateToken() {
        synchronized (stateLock) {
            RelayState s = loadState();
            s.token = null;
            s.accountFingerprint = null;
            saveState(s);
        }
    }

    private String bridgeLocked(RelayState s, AccountService.ConnectionSnapshot connection, String baseUrl) {
        String key = connection.key();
        String fingerprint = connection.fingerprint();
        if (key == null) return null;
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("key", key);
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/auth/awdk-login"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            networkBlock = CompanyNetworkBlock.of(resp.statusCode());
            ServerMaintenance.note(String.valueOf(resp.uri()), resp.statusCode(), resp.body());
            if (networkBlock != null) {
                log.warn("手机同步：桥接失败，代理要密码");
                return null;
            }
            JsonNode json = mapper.readTree(resp.body());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && json.path("code").asInt(-1) == 0) {
                synchronized (accountService) {
                if (!accountService.isCurrentConnection(connection)) return null;
                s.serverUrl = baseUrl;
                s.token = json.path("data").path("token").asText(null);
                s.accountFingerprint = fingerprint;
                saveState(s);
                log.info("手机同步：已桥接到 {}", baseUrl);
                return s.token;
                }
            }
            log.warn("手机同步：桥接失败 {}", LogSafe.upstream(resp.statusCode(), resp.body(), null));
            return null;
        } catch (Exception e) {
            networkBlock = CompanyNetworkBlock.of(e);
            log.warn("手机同步：桥接异常", e);
            return null;
        }
    }

    // ==================== 状态文件 ====================

    String deviceId() {
        synchronized (stateLock) {
            return loadState().deviceId;
        }
    }

    String deviceName() {
        String host = System.getenv().getOrDefault("HOSTNAME", "");
        if (host.isBlank()) {
            try {
                host = java.net.InetAddress.getLocalHost().getHostName();
            } catch (Exception ignored) {
                host = "Desktop";
            }
        }
        return host.length() > 128 ? host.substring(0, 128) : host;
    }

    private RelayState loadState() {
        if (state != null) return state;
        RelayState s = null;
        try {
            if (Files.exists(stateFile)) {
                s = mapper.readValue(Files.readAllBytes(stateFile), RelayState.class);
            }
        } catch (Exception e) {
            log.warn("手机同步：状态文件损坏，重建 {}", stateFile, e);
        }
        if (s == null) s = new RelayState();
        if (s.deviceId == null || s.deviceId.isBlank()) {
            s.deviceId = UUID.randomUUID().toString();
            saveState(s);
        }
        state = s;
        return s;
    }

    private void saveState(RelayState s) {
        try {
            Files.createDirectories(stateFile.getParent());
            Files.write(stateFile, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(s));
            AccountService.restrictPermissions(stateFile);
            state = s;
        } catch (IOException e) {
            log.warn("手机同步：状态文件写入失败 {}", stateFile, e);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
