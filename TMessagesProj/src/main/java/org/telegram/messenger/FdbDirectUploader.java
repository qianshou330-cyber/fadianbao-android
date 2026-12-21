package org.telegram.messenger;

import android.os.SystemClock;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FaDianBao Round 20 pure-Java parallel direct media uploader:
 *  - Same-user SHA-256 instant deduplication (<= 256 MiB files)
 *  - Mode 1: 4-way parallel 4 MiB chunked PUT directly to Aliyun OSS V4 presigned URLs
 *  - Mode 2: Automatic single-step fallback to ESA HTTP/3 CDN chunked PUT (/api/v1/media/upload/part)
 *  - Seamless caller fallback to standard MTProto on any unrecoverable error
 *  - Zero JNI changes, default Android system TLS verification only, zero token logging.
 */
public final class FdbDirectUploader {

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final int ABORT_TIMEOUT_MS = 5_000;
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;
    private static final int MAX_JSON_RESPONSE_BYTES = 256 * 1024;
    private static final int PRESIGN_BATCH_SIZE = 64;
    private static final long MAX_SHA256_BYTES = 256L * 1024L * 1024L;
    private static final long PROGRESS_MIN_INTERVAL_MS = 100L;
    private static final long PROGRESS_MIN_DELTA_BYTES = 64L * 1024L;
    private static final long[] RETRY_BACKOFF_MS = new long[] { 600L, 1500L, 3000L };

    private static final AtomicInteger WORKER_THREAD_SEQ = new AtomicInteger(1);
    private static final AtomicInteger ORCH_THREAD_SEQ = new AtomicInteger(1);

    // Dedicated bounded 4-thread daemon pool for 4 MiB chunk HTTP PUTs.
    private static final ExecutorService PART_EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "fdb-direct-upload-worker-" + WORKER_THREAD_SEQ.getAndIncrement());
        t.setDaemon(true);
        return t;
    });

    // Dedicated bounded orchestrator pool matching FileLoader's 2 concurrent big-file uploads.
    private static final ExecutorService ORCHESTRATOR_EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "fdb-direct-upload-orch-" + ORCH_THREAD_SEQ.getAndIncrement());
        t.setDaemon(true);
        return t;
    });

    // Best-effort non-blocking /abort executor so cancel() never blocks caller threads.
    private static final ExecutorService ABORT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "fdb-direct-upload-abort");
        t.setDaemon(true);
        return t;
    });

    public interface Callback {
        void onProgress(long uploadedBytes, long totalBytes);
        void onSuccess(int totalParts, boolean instantHit, String mode);
        void onFallbackToMtproto(String reason);
    }

    private enum SessionStatus {
        SUCCEEDED,
        FALLBACK_TO_CDN,
        CANCELLED,
        FAILED
    }

    private static final class SessionOutcome {
        final SessionStatus status;
        final int totalParts;
        final boolean instantHit;
        final String mode;
        final String reason;

        SessionOutcome(SessionStatus status, int totalParts, boolean instantHit, String mode, String reason) {
            this.status = status;
            this.totalParts = totalParts;
            this.instantHit = instantHit;
            this.mode = mode;
            this.reason = reason;
        }
    }

    private static final class PartUploadException extends IOException {
        final int httpCode;
        final boolean nonRetryable;

        PartUploadException(String message, int httpCode, boolean nonRetryable) {
            super(message);
            this.httpCode = httpCode;
            this.nonRetryable = nonRetryable;
        }
    }

    private final File file;
    private final long fileSize;
    private final String fileName;
    private final String mimeType;
    private final String kind;
    private final long mtprotoFileId;
    private final String baseUrl;
    private final String uploadToken;
    private final long defaultChunkBytes;
    private final int concurrency;
    private final Callback callback;

    private static final int MAX_NETWORK_RESET_RETRIES = 2;
    private static final long NETWORK_RESET_RETRY_DELAY_MS = 250L;

    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean terminalEmitted = new AtomicBoolean(false);
    private final AtomicInteger networkEpoch = new AtomicInteger(0);
    private final AtomicReference<String> activeUploadId = new AtomicReference<>(null);
    private final AtomicReference<Future<?>> orchestratorFuture = new AtomicReference<>(null);
    private final Object connectionsLock = new Object();
    private final Set<HttpURLConnection> activeConnections = new HashSet<>();
    private final Set<Future<?>> activeWorkerFutures = new HashSet<>();

    private final AtomicLong inFlightAndDoneBytes = new AtomicLong(0L);
    private final AtomicLong maxReportedBytes = new AtomicLong(0L);
    private final AtomicLong lastProgressReportMs = new AtomicLong(0L);
    private final AtomicLong lastProgressReportBytes = new AtomicLong(0L);

    public FdbDirectUploader(
            File file,
            long fileSize,
            int fileType,
            long mtprotoFileId,
            FdbConfig cfg,
            String uploadToken,
            Callback callback
    ) {
        this.file = file;
        this.fileSize = fileSize;
        String rawName = file != null ? file.getName() : "file";
        this.fileName = TextUtils.isEmpty(rawName) ? "file" : rawName;
        this.kind = inferKind(fileType);
        this.mimeType = inferMimeType(this.fileName, this.kind);
        this.mtprotoFileId = mtprotoFileId;
        this.baseUrl = normalizeHttpsUrl(cfg != null ? cfg.getDirectUploadBaseUrl() : FdbConfig.OFFICIAL_CDN_BASE_URL);
        this.uploadToken = uploadToken != null ? uploadToken.trim() : "";
        long cfgChunk = cfg != null ? cfg.getDirectUploadChunkBytes() : (4L * 1024L * 1024L);
        this.defaultChunkBytes = cfgChunk >= (1024L * 1024L) ? cfgChunk : (4L * 1024L * 1024L);
        int cfgConc = cfg != null ? cfg.getDirectUploadConcurrency() : 4;
        this.concurrency = Math.max(1, Math.min(4, cfgConc));
        this.callback = callback;
    }

    public static String inferKind(int fileType) {
        if (fileType == ConnectionsManager.FileTypeVideo) {
            return "video";
        } else if (fileType == ConnectionsManager.FileTypePhoto) {
            return "image";
        } else if (fileType == ConnectionsManager.FileTypeAudio) {
            return "voice";
        }
        return "file";
    }

    public static String inferMimeType(String fileName, String kind) {
        String lower = fileName != null ? fileName.toLowerCase(Locale.US) : "";
        if (lower.endsWith(".mp4") || lower.endsWith(".m4v")) {
            return "video/mp4";
        } else if (lower.endsWith(".mov")) {
            return "video/quicktime";
        } else if (lower.endsWith(".webm")) {
            return "video/webm";
        } else if (lower.endsWith(".mkv")) {
            return "video/x-matroska";
        } else if (lower.endsWith(".3gp")) {
            return "video/3gpp";
        } else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        } else if (lower.endsWith(".png")) {
            return "image/png";
        } else if (lower.endsWith(".webp")) {
            return "image/webp";
        } else if (lower.endsWith(".gif")) {
            return "image/gif";
        } else if (lower.endsWith(".ogg") || lower.endsWith(".opus")) {
            return "audio/ogg";
        } else if (lower.endsWith(".mp3")) {
            return "audio/mpeg";
        } else if (lower.endsWith(".m4a")) {
            return "audio/mp4";
        } else if (lower.endsWith(".wav")) {
            return "audio/wav";
        } else if (lower.endsWith(".pdf")) {
            return "application/pdf";
        } else if (lower.endsWith(".zip")) {
            return "application/zip";
        }
        if ("video".equals(kind)) {
            return "video/mp4";
        } else if ("image".equals(kind)) {
            return "image/jpeg";
        } else if ("voice".equals(kind)) {
            return "audio/ogg";
        }
        return "application/octet-stream";
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        if (cancelled.get()) {
            return;
        }
        if (file == null || !file.exists() || !file.isFile() || fileSize <= 0L || TextUtils.isEmpty(baseUrl) || TextUtils.isEmpty(uploadToken)) {
            emitFallback("invalid_preconditions");
            return;
        }
        try {
            Future<?> fut = ORCHESTRATOR_EXECUTOR.submit(this::runUpload);
            orchestratorFuture.set(fut);
            if (cancelled.get()) {
                fut.cancel(true);
            }
        } catch (Throwable t) {
            emitFallback("orchestrator_submit_failed:" + t.getClass().getSimpleName());
        }
    }

    private void registerConnection(HttpURLConnection conn, Set<HttpURLConnection> sessionConns, AtomicBoolean sessionFailed) throws IOException {
        synchronized (connectionsLock) {
            if (cancelled.get() || (sessionFailed != null && sessionFailed.get())) {
                throw new IOException("aborted");
            }
            activeConnections.add(conn);
            if (sessionConns != null) {
                sessionConns.add(conn);
            }
        }
    }

    private void unregisterConnection(HttpURLConnection conn, Set<HttpURLConnection> sessionConns) {
        synchronized (connectionsLock) {
            activeConnections.remove(conn);
            if (sessionConns != null) {
                sessionConns.remove(conn);
            }
        }
    }

    /**
     * Proactively disconnects in-flight zombie HTTP sockets when network connectivity changes
     * (e.g. Wi-Fi <-> Cellular) so blocked workers abort quickly and resume on the new interface.
     */
    public void onNetworkChanged() {
        if (cancelled.get() || terminalEmitted.get()) {
            return;
        }
        networkEpoch.incrementAndGet();
        final List<HttpURLConnection> connsSnapshot;
        synchronized (connectionsLock) {
            if (activeConnections.isEmpty()) {
                return;
            }
            connsSnapshot = new ArrayList<>(activeConnections);
            activeConnections.clear();
        }
        try {
            ABORT_EXECUTOR.submit(() -> {
                for (HttpURLConnection conn : connsSnapshot) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
            for (HttpURLConnection conn : connsSnapshot) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored2) {
                }
            }
        }
    }

    private static void disconnectAsync(List<HttpURLConnection> conns) {
        if (conns == null || conns.isEmpty()) {
            return;
        }
        try {
            ABORT_EXECUTOR.submit(() -> {
                for (HttpURLConnection conn : conns) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
            for (HttpURLConnection conn : conns) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored2) {
                }
            }
        }
    }

    public void cancel() {
        if (!cancelled.compareAndSet(false, true)) {
            return;
        }
        terminalEmitted.set(true);
        final List<HttpURLConnection> connsSnapshot;
        final List<Future<?>> workersSnapshot;
        synchronized (connectionsLock) {
            connsSnapshot = new ArrayList<>(activeConnections);
            activeConnections.clear();
            workersSnapshot = new ArrayList<>(activeWorkerFutures);
            activeWorkerFutures.clear();
        }
        disconnectAsync(connsSnapshot);
        for (Future<?> f : workersSnapshot) {
            try {
                f.cancel(true);
            } catch (Throwable ignored) {
            }
        }
        Future<?> orch = orchestratorFuture.getAndSet(null);
        if (orch != null) {
            try {
                orch.cancel(true);
            } catch (Throwable ignored) {
            }
        }
        String uploadId = activeUploadId.getAndSet(null);
        if (!TextUtils.isEmpty(uploadId)) {
            sendAbortAsync(uploadId);
        }
    }

    private void runUpload() {
        try {
            String sha256 = "";
            if (fileSize <= MAX_SHA256_BYTES && !"voice".equals(kind)) {
                sha256 = computeSha256Hex(file);
                if (cancelled.get()) {
                    return;
                }
            }

            SessionOutcome primary = executeSession(sha256, "");
            if (cancelled.get() || primary.status == SessionStatus.CANCELLED) {
                return;
            }
            if (primary.status == SessionStatus.SUCCEEDED) {
                emitSuccess(primary.totalParts, primary.instantHit, primary.mode);
                return;
            }

            if (primary.status == SessionStatus.FALLBACK_TO_CDN) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.d("FdbDirectUploader: OSS direct failed (" + primary.reason + "), switching once to cdn_chunked");
                }
                inFlightAndDoneBytes.set(0L);
                SessionOutcome fallback = executeSession(sha256, "cdn_chunked");
                if (cancelled.get() || fallback.status == SessionStatus.CANCELLED) {
                    return;
                }
                if (fallback.status == SessionStatus.SUCCEEDED) {
                    emitSuccess(fallback.totalParts, fallback.instantHit, fallback.mode);
                    return;
                }
                emitFallback(fallback.reason != null ? fallback.reason : "cdn_chunked_failed");
                return;
            }

            emitFallback(primary.reason != null ? primary.reason : "direct_upload_failed");
        } catch (Throwable t) {
            if (!cancelled.get()) {
                String uploadId = activeUploadId.getAndSet(null);
                if (!TextUtils.isEmpty(uploadId)) {
                    sendAbortAsync(uploadId);
                }
                emitFallback("unexpected:" + t.getClass().getSimpleName());
            }
        }
    }

    private SessionOutcome executeSession(String sha256, String preferMode) {
        if (cancelled.get()) {
            return new SessionOutcome(SessionStatus.CANCELLED, 0, false, preferMode, "cancelled");
        }

        // 1. POST /api/v1/media/upload/init
        JSONObject initResp;
        try {
            JSONObject initReq = new JSONObject();
            initReq.put("file_name", fileName);
            initReq.put("mime_type", mimeType);
            initReq.put("size_bytes", fileSize);
            initReq.put("kind", kind);
            if (!TextUtils.isEmpty(sha256)) {
                initReq.put("sha256", sha256);
            }
            initReq.put("mtproto_file_id", mtprotoFileId);
            initReq.put("client_platform", "android");
            if (!TextUtils.isEmpty(preferMode)) {
                initReq.put("prefer_mode", preferMode);
            }
            initResp = postControlJson(baseUrl + "/api/v1/media/upload/init", initReq, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
        } catch (Throwable t) {
            if (cancelled.get()) {
                return new SessionOutcome(SessionStatus.CANCELLED, 0, false, preferMode, "cancelled");
            }
            return new SessionOutcome(SessionStatus.FAILED, 0, false, preferMode, "init_failed:" + safeErr(t));
        }

        if (cancelled.get()) {
            String maybeId = initResp.optString("upload_id", "");
            if (!TextUtils.isEmpty(maybeId)) {
                sendAbortAsync(maybeId);
            }
            return new SessionOutcome(SessionStatus.CANCELLED, 0, false, preferMode, "cancelled");
        }

        if (initResp.optBoolean("instant_hit", false)) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("FdbDirectUploader: same-user SHA-256 instant hit size=" + fileSize);
            }
            return new SessionOutcome(SessionStatus.SUCCEEDED, 1, true, "instant_hit", null);
        }

        final String mode = initResp.optString("mode", "");
        final String uploadId = initResp.optString("upload_id", "");
        final long partSize = initResp.optLong("part_size", defaultChunkBytes);
        final int totalParts = initResp.optInt("total_parts", 0);
        String rawPartCt = initResp.optString("part_content_type", "application/octet-stream");
        final String partContentType = TextUtils.isEmpty(rawPartCt) ? "application/octet-stream" : rawPartCt;
        final String partUrlTemplate = initResp.optString("part_url_template", "");

        final boolean isOssMode = "oss_presigned".equals(mode);
        final boolean isCdnMode = "cdn_chunked".equals(mode);

        if (TextUtils.isEmpty(uploadId) || partSize <= 0L || totalParts < 1 || (!isOssMode && !isCdnMode)) {
            if (!TextUtils.isEmpty(uploadId)) {
                sendAbortAsync(uploadId);
            }
            return new SessionOutcome(SessionStatus.FAILED, 0, false, mode, "invalid_init_response");
        }
        long expectedParts = (fileSize + partSize - 1L) / partSize;
        if (expectedParts != totalParts) {
            sendAbortAsync(uploadId);
            return new SessionOutcome(SessionStatus.FAILED, 0, false, mode, "part_layout_mismatch");
        }
        if (isCdnMode && TextUtils.isEmpty(partUrlTemplate)) {
            sendAbortAsync(uploadId);
            return new SessionOutcome(SessionStatus.FAILED, 0, false, mode, "missing_part_url_template");
        }

        activeUploadId.set(uploadId);
        if (cancelled.get()) {
            if (activeUploadId.compareAndSet(uploadId, null)) {
                sendAbortAsync(uploadId);
            }
            return new SessionOutcome(SessionStatus.CANCELLED, 0, false, mode, "cancelled");
        }

        final ConcurrentHashMap<Integer, String> presignedUrls = new ConcurrentHashMap<>();
        if (isOssMode) {
            JSONObject urlsObj = initResp.optJSONObject("presigned_urls");
            if (urlsObj != null) {
                parsePresignedUrlsInto(urlsObj, presignedUrls);
            }
        }

        // 2. Upload parts in parallel using bounded PART_EXECUTOR
        final ConcurrentHashMap<Integer, String> partEtags = new ConcurrentHashMap<>(totalParts);
        final AtomicInteger nextPartNum = new AtomicInteger(1);
        final AtomicInteger completedPartsCount = new AtomicInteger(0);
        final AtomicBoolean sessionFailed = new AtomicBoolean(false);
        final AtomicReference<String> sessionErrorReason = new AtomicReference<>(null);
        final Object presignLock = new Object();
        final Set<HttpURLConnection> sessionConns = new HashSet<>();

        int workerCount = Math.max(1, Math.min(concurrency, totalParts));
        List<Future<?>> workerFutures = new ArrayList<>(workerCount);

        for (int w = 0; w < workerCount; w++) {
            Runnable workerTask = () -> {
                RandomAccessFile raf = null;
                byte[] ioBuf = new byte[STREAM_BUFFER_BYTES];
                try {
                    raf = new RandomAccessFile(file, "r");
                    while (!cancelled.get() && !sessionFailed.get()) {
                        int partNum = nextPartNum.getAndIncrement();
                        if (partNum > totalParts) {
                            break;
                        }
                        long offset = (long) (partNum - 1) * partSize;
                        long chunkLen = Math.min(partSize, fileSize - offset);
                        if (chunkLen <= 0L) {
                            sessionErrorReason.compareAndSet(null, "invalid_chunk_len");
                            sessionFailed.set(true);
                            break;
                        }
                        try {
                            String etag;
                            if (isOssMode) {
                                etag = uploadOssPartWithRetry(
                                        raf, ioBuf, uploadId, partNum, totalParts, offset, chunkLen,
                                        partContentType, presignedUrls, presignLock, completedPartsCount,
                                        sessionFailed, sessionConns
                                );
                            } else {
                                etag = uploadCdnPartWithRetry(
                                        raf, ioBuf, partUrlTemplate, partNum, offset, chunkLen,
                                        sessionFailed, sessionConns
                                );
                            }
                            if (cancelled.get() || sessionFailed.get()) {
                                break;
                            }
                            if (TextUtils.isEmpty(etag)) {
                                sessionErrorReason.compareAndSet(null, "empty_etag_part_" + partNum);
                                sessionFailed.set(true);
                                break;
                            }
                            partEtags.put(partNum, etag);
                            completedPartsCount.incrementAndGet();
                        } catch (Throwable partErr) {
                            if (!cancelled.get()) {
                                sessionErrorReason.compareAndSet(null, "part_" + partNum + ":" + safeErr(partErr));
                                List<HttpURLConnection> siblingConns;
                                synchronized (connectionsLock) {
                                    sessionFailed.set(true);
                                    siblingConns = new ArrayList<>(sessionConns);
                                    sessionConns.clear();
                                }
                                // Abort any sibling in-flight requests in this session quickly without blocking caller
                                disconnectAsync(siblingConns);
                            }
                            break;
                        }
                    }
                } catch (Throwable openErr) {
                    if (!cancelled.get()) {
                        sessionErrorReason.compareAndSet(null, "raf_open:" + safeErr(openErr));
                        sessionFailed.set(true);
                    }
                } finally {
                    if (raf != null) {
                        try {
                            raf.close();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            };
            synchronized (connectionsLock) {
                if (cancelled.get() || sessionFailed.get()) {
                    break;
                }
                Future<?> f = PART_EXECUTOR.submit(workerTask);
                workerFutures.add(f);
                activeWorkerFutures.add(f);
            }
        }

        for (Future<?> f : workerFutures) {
            try {
                f.get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                sessionFailed.set(true);
            } catch (CancellationException ce) {
                sessionFailed.set(true);
            } catch (ExecutionException ee) {
                sessionErrorReason.compareAndSet(null, "worker_exec:" + safeErr(ee.getCause() != null ? ee.getCause() : ee));
                sessionFailed.set(true);
            } finally {
                synchronized (connectionsLock) {
                    activeWorkerFutures.remove(f);
                }
            }
        }
        synchronized (connectionsLock) {
            sessionConns.clear();
        }

        if (cancelled.get()) {
            if (activeUploadId.compareAndSet(uploadId, null)) {
                sendAbortAsync(uploadId);
            }
            return new SessionOutcome(SessionStatus.CANCELLED, 0, false, mode, "cancelled");
        }

        if (sessionFailed.get() || partEtags.size() != totalParts) {
            if (activeUploadId.compareAndSet(uploadId, null)) {
                sendAbortAsync(uploadId);
            }
            String errReason = sessionErrorReason.get();
            if (TextUtils.isEmpty(errReason)) {
                errReason = "incomplete_parts_" + partEtags.size() + "_of_" + totalParts;
            }
            if (isOssMode && TextUtils.isEmpty(preferMode)) {
                return new SessionOutcome(SessionStatus.FALLBACK_TO_CDN, 0, false, mode, errReason);
            }
            return new SessionOutcome(SessionStatus.FAILED, 0, false, mode, errReason);
        }

        // 3. POST /api/v1/media/upload/complete
        try {
            JSONArray partsArr = new JSONArray();
            for (int pn = 1; pn <= totalParts; pn++) {
                String etag = partEtags.get(pn);
                if (TextUtils.isEmpty(etag)) {
                    throw new IOException("missing etag for part " + pn);
                }
                JSONObject pObj = new JSONObject();
                pObj.put("part_number", pn);
                pObj.put("etag", etag);
                partsArr.put(pObj);
            }
            JSONObject completeReq = new JSONObject();
            completeReq.put("upload_id", uploadId);
            completeReq.put("parts", partsArr);
            if (!TextUtils.isEmpty(sha256)) {
                completeReq.put("sha256", sha256);
            }
            JSONObject completeResp = postControlJson(baseUrl + "/api/v1/media/upload/complete", completeReq, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
            if (cancelled.get()) {
                return new SessionOutcome(SessionStatus.CANCELLED, 0, false, mode, "cancelled");
            }
            boolean ok = completeResp.optBoolean("ok", false) || !TextUtils.isEmpty(completeResp.optString("file_id", ""));
            if (!ok) {
                throw new IOException("complete response missing ok/file_id");
            }
            activeUploadId.compareAndSet(uploadId, null);
            return new SessionOutcome(SessionStatus.SUCCEEDED, totalParts, false, mode, null);
        } catch (Throwable completeErr) {
            if (activeUploadId.compareAndSet(uploadId, null)) {
                sendAbortAsync(uploadId);
            }
            if (cancelled.get()) {
                return new SessionOutcome(SessionStatus.CANCELLED, 0, false, mode, "cancelled");
            }
            String reason = "complete_failed:" + safeErr(completeErr);
            if (isOssMode && TextUtils.isEmpty(preferMode)) {
                return new SessionOutcome(SessionStatus.FALLBACK_TO_CDN, 0, false, mode, reason);
            }
            return new SessionOutcome(SessionStatus.FAILED, 0, false, mode, reason);
        }
    }

    private String uploadOssPartWithRetry(
            RandomAccessFile raf,
            byte[] ioBuf,
            String uploadId,
            int partNum,
            int totalParts,
            long offset,
            long chunkLen,
            String partContentType,
            ConcurrentHashMap<Integer, String> presignedUrls,
            Object presignLock,
            AtomicInteger completedPartsCount,
            AtomicBoolean sessionFailed,
            Set<HttpURLConnection> sessionConns
    ) throws IOException {
        boolean refreshedAfter403 = false;
        IOException lastErr = null;
        int maxRetries = RETRY_BACKOFF_MS.length;
        int networkResetRetries = 0;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            if (cancelled.get() || sessionFailed.get()) {
                throw new IOException("aborted");
            }
            if (attempt > 0) {
                long sleepMs = RETRY_BACKOFF_MS[Math.min(attempt - 1, RETRY_BACKOFF_MS.length - 1)];
                sleepInterruptibly(sleepMs);
                if (cancelled.get() || sessionFailed.get()) {
                    throw new IOException("aborted");
                }
            }
            int epochBefore = networkEpoch.get();
            try {
                String putUrl = getOrFetchPresignedUrl(uploadId, partNum, totalParts, presignedUrls, presignLock, false);
                if (TextUtils.isEmpty(putUrl)) {
                    throw new PartUploadException("missing presigned url for part " + partNum, 0, true);
                }
                return putPartToOss(raf, ioBuf, putUrl, offset, chunkLen, partContentType, sessionFailed, sessionConns);
            } catch (PartUploadException pue) {
                lastErr = pue;
                // If OSS was already working (>0 completed parts) and a 403 occurs (e.g. 15-min URL expiry), refresh once.
                // Decrement attempt so even a 403 on the final attempt gets one clean retry with the refreshed URL.
                if (pue.httpCode == 403 && completedPartsCount.get() > 0 && !refreshedAfter403) {
                    String refreshed = null;
                    boolean transientRefreshError = false;
                    try {
                        refreshed = getOrFetchPresignedUrl(uploadId, partNum, totalParts, presignedUrls, presignLock, true);
                    } catch (IOException refreshErr) {
                        lastErr = refreshErr;
                        transientRefreshError = !(refreshErr instanceof PartUploadException && ((PartUploadException) refreshErr).nonRetryable);
                        if (BuildVars.LOGS_ENABLED) {
                            FileLog.e("FdbDirectUploader 403 presign refresh failed part=" + partNum, refreshErr);
                        }
                    }
                    if (!TextUtils.isEmpty(refreshed)) {
                        refreshedAfter403 = true;
                        if (attempt >= maxRetries) {
                            attempt = maxRetries - 1;
                        }
                        continue;
                    }
                    if (transientRefreshError) {
                        continue;
                    }
                    refreshedAfter403 = true;
                }
                if (pue.nonRetryable) {
                    throw pue;
                }
                // Before any OSS part has succeeded, fail over to cdn_chunked after at most 1 retry so blocked OSS doesn't stall.
                if (completedPartsCount.get() == 0 && attempt >= 1) {
                    throw pue;
                }
            } catch (IOException ioe) {
                lastErr = ioe;
                if (!cancelled.get() && !sessionFailed.get()
                        && epochBefore != networkEpoch.get()
                        && networkResetRetries < MAX_NETWORK_RESET_RETRIES) {
                    networkResetRetries++;
                    sleepInterruptibly(NETWORK_RESET_RETRY_DELAY_MS);
                    attempt--;
                    continue;
                }
                if (completedPartsCount.get() == 0 && attempt >= 1) {
                    throw ioe;
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException("oss_part_failed_" + partNum);
    }

    private String uploadCdnPartWithRetry(
            RandomAccessFile raf,
            byte[] ioBuf,
            String partUrlTemplate,
            int partNum,
            long offset,
            long chunkLen,
            AtomicBoolean sessionFailed,
            Set<HttpURLConnection> sessionConns
    ) throws IOException {
        String relOrAbs = partUrlTemplate.replace("{part}", String.valueOf(partNum));
        String putUrl;
        if (relOrAbs.toLowerCase(Locale.US).startsWith("https://")) {
            putUrl = relOrAbs;
        } else {
            putUrl = baseUrl + (relOrAbs.startsWith("/") ? relOrAbs : "/" + relOrAbs);
        }

        IOException lastErr = null;
        int networkResetRetries = 0;
        for (int attempt = 0; attempt <= RETRY_BACKOFF_MS.length; attempt++) {
            if (cancelled.get() || sessionFailed.get()) {
                throw new IOException("aborted");
            }
            if (attempt > 0) {
                long sleepMs = RETRY_BACKOFF_MS[Math.min(attempt - 1, RETRY_BACKOFF_MS.length - 1)];
                sleepInterruptibly(sleepMs);
                if (cancelled.get() || sessionFailed.get()) {
                    throw new IOException("aborted");
                }
            }
            int epochBefore = networkEpoch.get();
            try {
                return putPartToCdn(raf, ioBuf, putUrl, offset, chunkLen, sessionFailed, sessionConns);
            } catch (PartUploadException pue) {
                lastErr = pue;
                if (pue.nonRetryable) {
                    throw pue;
                }
            } catch (IOException ioe) {
                lastErr = ioe;
                if (!cancelled.get() && !sessionFailed.get()
                        && epochBefore != networkEpoch.get()
                        && networkResetRetries < MAX_NETWORK_RESET_RETRIES) {
                    networkResetRetries++;
                    sleepInterruptibly(NETWORK_RESET_RETRY_DELAY_MS);
                    attempt--;
                    continue;
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException("cdn_part_failed_" + partNum);
    }

    /**
     * Mode 1: Direct PUT to Aliyun OSS V4 presigned URL.
     * CRITICAL: Sends ONLY Content-Type: application/octet-stream (NO Authorization, NO X-Fdb-Upload-Token, NO x-oss-* headers)
     * and uses setFixedLengthStreamingMode(chunkLen) for zero-copy streaming.
     */
    private String putPartToOss(
            RandomAccessFile raf,
            byte[] ioBuf,
            String presignedUrl,
            long offset,
            long chunkLen,
            String partContentType,
            AtomicBoolean sessionFailed,
            Set<HttpURLConnection> sessionConns
    ) throws IOException {
        HttpURLConnection conn = null;
        long[] bytesAccounted = new long[1];
        boolean succeeded = false;
        try {
            if (cancelled.get() || (sessionFailed != null && sessionFailed.get())) {
                throw new IOException("aborted");
            }
            conn = openHttpsConnection(presignedUrl, "PUT", CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", partContentType);
            conn.setFixedLengthStreamingMode(chunkLen);

            registerConnection(conn, sessionConns, sessionFailed);

            streamChunkToConnection(raf, ioBuf, conn, offset, chunkLen, sessionFailed, bytesAccounted);
            int code = conn.getResponseCode();
            drainResponse(conn, code >= 200 && code < 300);

            if (code >= 200 && code < 300) {
                String etag = conn.getHeaderField("ETag");
                if (TextUtils.isEmpty(etag)) {
                    etag = conn.getHeaderField("etag");
                }
                if (TextUtils.isEmpty(etag) || TextUtils.isEmpty(etag.trim())) {
                    throw new PartUploadException("missing ETag header from OSS", code, true);
                }
                succeeded = true;
                return etag.trim();
            }
            boolean nonRetryable = (code == 400 || code == 401 || code == 403 || code == 404);
            throw new PartUploadException("OSS PUT HTTP " + code + " (" + sanitizeUrlForLog(presignedUrl) + ")", code, nonRetryable);
        } finally {
            if (!succeeded && bytesAccounted[0] > 0L) {
                rollbackProgressBytes(bytesAccounted[0]);
            }
            if (conn != null) {
                unregisterConnection(conn, sessionConns);
                if (!succeeded) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    /**
     * Mode 2: ESA HTTP/3 CDN chunked PUT fallback with X-Fdb-Upload-Token.
     */
    private String putPartToCdn(
            RandomAccessFile raf,
            byte[] ioBuf,
            String partUrl,
            long offset,
            long chunkLen,
            AtomicBoolean sessionFailed,
            Set<HttpURLConnection> sessionConns
    ) throws IOException {
        HttpURLConnection conn = null;
        long[] bytesAccounted = new long[1];
        boolean succeeded = false;
        try {
            if (cancelled.get() || (sessionFailed != null && sessionFailed.get())) {
                throw new IOException("aborted");
            }
            conn = openHttpsConnection(partUrl, "PUT", CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/octet-stream");
            conn.setRequestProperty("X-Fdb-Upload-Token", uploadToken);
            conn.setFixedLengthStreamingMode(chunkLen);

            registerConnection(conn, sessionConns, sessionFailed);

            streamChunkToConnection(raf, ioBuf, conn, offset, chunkLen, sessionFailed, bytesAccounted);
            int code = conn.getResponseCode();
            String body = readResponseBody(conn, code >= 200 && code < 300);

            if (code >= 200 && code < 300) {
                String etag = "";
                if (!TextUtils.isEmpty(body)) {
                    try {
                        JSONObject json = new JSONObject(body);
                        etag = json.optString("etag", "");
                    } catch (Throwable ignored) {
                    }
                }
                if (TextUtils.isEmpty(etag)) {
                    etag = conn.getHeaderField("ETag");
                }
                if (TextUtils.isEmpty(etag) || TextUtils.isEmpty(etag.trim())) {
                    throw new PartUploadException("missing etag from cdn_chunked", code, false);
                }
                succeeded = true;
                return etag.trim();
            }
            boolean nonRetryable = (code == 400 || code == 401 || code == 403 || code == 404 || code == 409 || code == 413);
            throw new PartUploadException("CDN PUT HTTP " + code, code, nonRetryable);
        } finally {
            if (!succeeded && bytesAccounted[0] > 0L) {
                rollbackProgressBytes(bytesAccounted[0]);
            }
            if (conn != null) {
                unregisterConnection(conn, sessionConns);
                if (!succeeded) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    private void streamChunkToConnection(
            RandomAccessFile raf,
            byte[] ioBuf,
            HttpURLConnection conn,
            long offset,
            long chunkLen,
            AtomicBoolean sessionFailed,
            long[] accountedOut
    ) throws IOException {
        raf.seek(offset);
        long remaining = chunkLen;
        try (OutputStream os = conn.getOutputStream()) {
            while (remaining > 0L) {
                if (cancelled.get() || sessionFailed.get()) {
                    throw new IOException("aborted");
                }
                int toRead = (int) Math.min(ioBuf.length, remaining);
                int n = raf.read(ioBuf, 0, toRead);
                if (n <= 0) {
                    throw new IOException("unexpected EOF at offset " + (offset + accountedOut[0]));
                }
                os.write(ioBuf, 0, n);
                remaining -= n;
                accountedOut[0] += n;
                onBytesWritten(n);
            }
            os.flush();
        }
    }

    private String getOrFetchPresignedUrl(
            String uploadId,
            int partNumber,
            int totalParts,
            ConcurrentHashMap<Integer, String> presignedUrls,
            Object presignLock,
            boolean forceRefresh
    ) throws IOException {
        if (!forceRefresh) {
            String existing = presignedUrls.get(partNumber);
            if (!TextUtils.isEmpty(existing)) {
                return existing;
            }
        }
        synchronized (presignLock) {
            if (!forceRefresh) {
                String existing = presignedUrls.get(partNumber);
                if (!TextUtils.isEmpty(existing)) {
                    return existing;
                }
            }
            JSONArray partNumbers = new JSONArray();
            if (forceRefresh) {
                partNumbers.put(partNumber);
            } else {
                for (int pn = partNumber; pn <= totalParts && partNumbers.length() < PRESIGN_BATCH_SIZE; pn++) {
                    if (!presignedUrls.containsKey(pn)) {
                        partNumbers.put(pn);
                    }
                }
                if (partNumbers.length() == 0) {
                    partNumbers.put(partNumber);
                }
            }
            try {
                JSONObject req = new JSONObject();
                req.put("upload_id", uploadId);
                req.put("part_numbers", partNumbers);
                JSONObject resp = postControlJson(baseUrl + "/api/v1/media/upload/presign", req, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS);
                JSONObject urlsObj = resp.optJSONObject("presigned_urls");
                if (urlsObj != null) {
                    parsePresignedUrlsInto(urlsObj, presignedUrls);
                }
            } catch (IOException ioe) {
                throw ioe;
            } catch (Throwable t) {
                throw new IOException("presign_failed:" + t.getClass().getSimpleName());
            }
            return presignedUrls.get(partNumber);
        }
    }

    private static void parsePresignedUrlsInto(JSONObject urlsObj, ConcurrentHashMap<Integer, String> out) {
        Iterator<String> keys = urlsObj.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            String val = urlsObj.optString(key, "");
            if (TextUtils.isEmpty(val) || !val.toLowerCase(Locale.US).startsWith("https://")) {
                continue;
            }
            try {
                int pn = Integer.parseInt(key.trim());
                if (pn >= 1) {
                    out.put(pn, val);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private JSONObject postControlJson(String urlStr, JSONObject payload, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        IOException lastErr = null;
        for (int netAttempt = 0; netAttempt <= 1; netAttempt++) {
            if (cancelled.get()) {
                throw new IOException("aborted");
            }
            int epochBefore = networkEpoch.get();
            HttpURLConnection conn = null;
            boolean ok = false;
            try {
                conn = openHttpsConnection(urlStr, "POST", connectTimeoutMs, readTimeoutMs);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("X-Fdb-Upload-Token", uploadToken);
                conn.setFixedLengthStreamingMode(bodyBytes.length);

                registerConnection(conn, null, null);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bodyBytes);
                    os.flush();
                }
                int code = conn.getResponseCode();
                String respBody = readResponseBody(conn, code >= 200 && code < 300);
                if (code >= 200 && code < 300) {
                    ok = true;
                    try {
                        return TextUtils.isEmpty(respBody) ? new JSONObject() : new JSONObject(respBody);
                    } catch (Throwable parseErr) {
                        throw new IOException("invalid_json_response");
                    }
                }
                throw new PartUploadException("HTTP " + code + " on " + sanitizeUrlForLog(urlStr), code, true);
            } catch (PartUploadException pue) {
                throw pue;
            } catch (IOException ioe) {
                lastErr = ioe;
                if (!cancelled.get() && epochBefore != networkEpoch.get() && netAttempt == 0) {
                    sleepInterruptibly(NETWORK_RESET_RETRY_DELAY_MS);
                    continue;
                }
                throw ioe;
            } finally {
                if (conn != null) {
                    unregisterConnection(conn, null);
                    if (!ok) {
                        try {
                            conn.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException("control_request_failed");
    }

    private void sendAbortAsync(final String uploadId) {
        if (TextUtils.isEmpty(uploadId) || TextUtils.isEmpty(baseUrl) || TextUtils.isEmpty(uploadToken)) {
            return;
        }
        try {
            ABORT_EXECUTOR.submit(() -> {
                HttpURLConnection conn = null;
                try {
                    JSONObject body = new JSONObject();
                    body.put("upload_id", uploadId);
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    conn = openHttpsConnection(baseUrl + "/api/v1/media/upload/abort", "POST", ABORT_TIMEOUT_MS, ABORT_TIMEOUT_MS);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setRequestProperty("X-Fdb-Upload-Token", uploadToken);
                    conn.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(bytes);
                        os.flush();
                    }
                    int code = conn.getResponseCode();
                    drainResponse(conn, code >= 200 && code < 300);
                } catch (Throwable ignored) {
                } finally {
                    if (conn != null) {
                        try {
                            conn.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static HttpURLConnection openHttpsConnection(String urlStr, String method, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        if (TextUtils.isEmpty(urlStr) || !urlStr.toLowerCase(Locale.US).startsWith("https://")) {
            throw new IOException("non_https_url_rejected");
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setUseCaches(false);
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        return conn;
    }

    private static void drainResponse(HttpURLConnection conn, boolean isSuccess) {
        InputStream in = null;
        try {
            in = isSuccess ? conn.getInputStream() : conn.getErrorStream();
            if (in != null) {
                byte[] buf = new byte[4096];
                int total = 0;
                int n;
                while (total < MAX_JSON_RESPONSE_BYTES && (n = in.read(buf)) != -1) {
                    total += n;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readResponseBody(HttpURLConnection conn, boolean isSuccess) {
        InputStream in = null;
        try {
            in = isSuccess ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) {
                return "";
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while (total < MAX_JSON_RESPONSE_BYTES && (n = in.read(buf, 0, Math.min(buf.length, MAX_JSON_RESPONSE_BYTES - total))) != -1) {
                baos.write(buf, 0, n);
                total += n;
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private String computeSha256Hex(File target) {
        try (FileInputStream fis = new FileInputStream(target)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[STREAM_BUFFER_BYTES];
            int n;
            while ((n = fis.read(buf)) != -1) {
                if (cancelled.get()) {
                    return "";
                }
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            char[] hexChars = new char[digest.length * 2];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                hexChars[i * 2] = digits[v >>> 4];
                hexChars[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(hexChars);
        } catch (Throwable t) {
            return "";
        }
    }

    private void onBytesWritten(long delta) {
        if (delta <= 0L || cancelled.get() || terminalEmitted.get()) {
            return;
        }
        long current = inFlightAndDoneBytes.addAndGet(delta);
        long cap = Math.max(0L, fileSize - 1L);
        long clamped = Math.min(current, cap);

        long prevMax;
        do {
            prevMax = maxReportedBytes.get();
            if (clamped <= prevMax) {
                return;
            }
        } while (!maxReportedBytes.compareAndSet(prevMax, clamped));

        long now = SystemClock.elapsedRealtime();
        long lastMs = lastProgressReportMs.get();
        long lastBytes = lastProgressReportBytes.get();
        boolean intervalReached = now - lastMs >= PROGRESS_MIN_INTERVAL_MS;
        boolean bytesReached = clamped - lastBytes >= PROGRESS_MIN_DELTA_BYTES && (now - lastMs >= 50L);
        if ((intervalReached || bytesReached) && lastProgressReportMs.compareAndSet(lastMs, now)) {
            lastProgressReportBytes.set(clamped);
            if (callback != null && !cancelled.get() && !terminalEmitted.get()) {
                callback.onProgress(clamped, fileSize);
            }
        }
    }

    private void rollbackProgressBytes(long delta) {
        if (delta <= 0L) {
            return;
        }
        long cur;
        long next;
        do {
            cur = inFlightAndDoneBytes.get();
            next = Math.max(0L, cur - delta);
        } while (!inFlightAndDoneBytes.compareAndSet(cur, next));
    }

    private void emitSuccess(int totalParts, boolean instantHit, String mode) {
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        if (callback != null) {
            callback.onProgress(fileSize, fileSize);
            callback.onSuccess(Math.max(1, totalParts), instantHit, mode);
        }
    }

    private void emitFallback(String reason) {
        if (cancelled.get() || !terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        if (callback != null) {
            callback.onFallbackToMtproto(reason);
        }
    }

    private void sleepInterruptibly(long ms) throws IOException {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
    }

    private static String normalizeHttpsUrl(String raw) {
        if (TextUtils.isEmpty(raw)) {
            return "";
        }
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s.toLowerCase(Locale.US).startsWith("https://") ? s : "";
    }

    private static String sanitizeUrlForLog(String url) {
        if (TextUtils.isEmpty(url)) {
            return "";
        }
        int q = url.indexOf('?');
        return q >= 0 ? url.substring(0, q) : url;
    }

    private static String safeErr(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String name = t.getClass().getSimpleName();
        String msg = t.getMessage();
        if (TextUtils.isEmpty(msg)) {
            return name;
        }
        int q = msg.indexOf('?');
        if (q >= 0) {
            msg = msg.substring(0, q);
        }
        if (msg.length() > 120) {
            msg = msg.substring(0, 120);
        }
        return name + "(" + msg + ")";
    }
}
