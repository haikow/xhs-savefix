package com.chekayo.xhssavefix;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 实况照片（Live Photo）无水印合成与保存工具。
 *
 * 参考说明：功能思路参考了 Xyner Nova「小红书 Live 照片去水印保存并保留动态播放」的特性设计
 * （Xyner Nova 为闭源项目，仅公开 APK 发布页 ALittle-Cool/Xyner-Nova-Public，未拷贝其任何代码）。
 * 本实现完全独立编写，通过调用小红书内置的各厂商实况照片 SDK（vivo/iQOO、Xiaomi/Redmi/POCO、
 * OPPO/OnePlus/Realme、Huawei、Honor、Meizu、Nubia/ZTE）合成系统相册原生可播放实况图，
 * 并在不支持厂商 SDK 的设备上自动回退至标准 Google Motion Photo V2 / MicroVideo V1 XMP 格式。
 */
public final class LivePhotoMuxer {

    private static final String TAG = "[xhs-savefix] ";
    private static final long MAX_VIDEO_BYTES = 250L * 1024 * 1024;
    private static final long MAX_MEM_READ_BYTES = 64L * 1024 * 1024;

    private LivePhotoMuxer() {}

    static boolean isJpeg(byte[] b) {
        return b != null && b.length >= 3
                && (b[0] & 0xFF) == 0xFF
                && (b[1] & 0xFF) == 0xD8
                && (b[2] & 0xFF) == 0xFF;
    }

    /**
     * 确保封面字节为 JPEG（各厂商实况编码器普遍要求 JPEG 封面）。
     * 原本就是 JPEG 时直接返回原数组，零重编码损耗。
     */
    static byte[] ensureJpegBytes(byte[] rawBytes) throws IOException {
        if (isJpeg(rawBytes)) {
            return rawBytes;
        }
        if (rawBytes == null || rawBytes.length == 0) {
            throw new IOException("empty cover image bytes");
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.length, bounds);
        int sample = 1;
        long pixels = (long) Math.max(0, bounds.outWidth) * (long) Math.max(0, bounds.outHeight);
        while (pixels > 0L && (pixels / ((long) sample * sample)) > 25000000L) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.length, opts);
        if (bmp == null) {
            throw new IOException("failed to decode non-JPEG cover image");
        }
        try {
            int initCap = Math.max(65536, Math.min(rawBytes.length, 4 * 1024 * 1024));
            ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 98, baos)) {
                throw new IOException("failed to compress cover bitmap to JPEG");
            }
            return baos.toByteArray();
        } finally {
            try { bmp.recycle(); } catch (Throwable ignored) {}
        }
    }

    static final int VIDEO_DL_OK = 1;
    static final int VIDEO_DL_DUP_FAST = 2;

    interface VideoPrefixDupChecker {
        boolean isFastDuplicate(long contentLen, byte[] prefix, int prefixLen);
    }

    static File downloadVideoToFile(List<String> urls, File dst) throws Exception {
        return downloadVideoToFile(urls, dst, null);
    }

    static File downloadVideoToFile(List<String> urls, File dst,
                                    BatchSaveProgress.ProgressListener listener) throws Exception {
        downloadVideoToFileCheckDup(urls, dst, listener, null, null);
        return dst;
    }

    static int downloadVideoToFileCheckDup(List<String> urls, File dst,
                                           BatchSaveProgress.ProgressListener listener,
                                           VideoPrefixDupChecker dupChecker,
                                           byte[][] outSha256) throws Exception {
        if (urls == null || urls.isEmpty()) {
            throw new IOException("no video URLs");
        }
        Exception lastErr = null;
        for (String urlStr : urls) {
            if (urlStr == null) continue;
            String u = urlStr.trim();
            if (!u.startsWith("http://") && !u.startsWith("https://")) continue;
            HttpURLConnection conn = null;
            FileOutputStream fos = null;
            InputStream is = null;
            boolean abortConn = true;
            try {
                conn = openConnectionWithRedirect(u, 8000, 30000);
                int code = conn.getResponseCode();
                if (code != 200) {
                    lastErr = new IOException("HTTP " + code + " for " + u);
                    continue;
                }
                long contentLen = android.os.Build.VERSION.SDK_INT >= 24
                        ? conn.getContentLengthLong() : conn.getContentLength();
                if (contentLen > MAX_VIDEO_BYTES) {
                    throw new IOException("video too large (>" + MAX_VIDEO_BYTES + "B)");
                }
                is = conn.getInputStream();
                byte[] initBuf = null;
                int initLen = 0;
                if (dupChecker != null && contentLen > 0L) {
                    int want = (int) Math.min(4096L, contentLen);
                    initBuf = new byte[want];
                    while (initLen < want) {
                        int r = is.read(initBuf, initLen, want - initLen);
                        if (r <= 0) break;
                        initLen += r;
                    }
                    if (initLen < want) {
                        lastErr = new IOException("truncated video (" + initLen + "/" + contentLen + "B)");
                        continue;
                    }
                    if (dupChecker.isFastDuplicate(contentLen, initBuf, initLen)) {
                        return VIDEO_DL_DUP_FAST;
                    }
                }
                File parent = dst.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                fos = new FileOutputStream(dst);
                java.security.MessageDigest md = null;
                if (outSha256 != null && outSha256.length > 0) {
                    try {
                        md = java.security.MessageDigest.getInstance("SHA-256");
                    } catch (Throwable ignored) {}
                }
                byte[] buf = new byte[65536];
                long total = 0L;
                int n;
                if (listener != null) listener.onProgress(0L, contentLen);
                if (initLen > 0) {
                    fos.write(initBuf, 0, initLen);
                    if (md != null) md.update(initBuf, 0, initLen);
                    total = initLen;
                    if (listener != null) listener.onProgress(total, contentLen);
                }
                while ((n = is.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_VIDEO_BYTES) {
                        throw new IOException("video too large (>250MB)");
                    }
                    fos.write(buf, 0, n);
                    if (md != null) md.update(buf, 0, n);
                    if (listener != null) listener.onProgress(total, contentLen);
                }
                fos.flush();
                fos.close();
                fos = null;
                is.close();
                is = null;
                if (contentLen > 0L && total < contentLen) {
                    lastErr = new IOException("truncated video (" + total + "/" + contentLen + "B)");
                    safeDelete(dst);
                    continue;
                }
                abortConn = false;
                if (total < 1024) {
                    lastErr = new IOException("video too small (" + total + "B)");
                    safeDelete(dst);
                    continue;
                }
                if (md != null && outSha256 != null && outSha256.length > 0) {
                    outSha256[0] = md.digest();
                }
                return VIDEO_DL_OK;
            } catch (Exception e) {
                lastErr = e;
                safeDelete(dst);
            } finally {
                if (is != null) {
                    try { is.close(); } catch (Throwable ignored) {}
                }
                if (fos != null) {
                    try { fos.close(); } catch (Throwable ignored) {}
                }
                if (abortConn && conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
        throw lastErr != null ? lastErr : new IOException("all live video URLs failed");
    }

    private static final class StreamCandidate {
        final int codecRank;
        final int defaultStream;
        final long pixels;
        final int fps;
        final int hdrType;
        final int bitrate;
        final String masterUrl;
        final List<String> backupUrls;

        StreamCandidate(int codecRank, int defaultStream, long pixels, int fps, int hdrType,
                        int bitrate, String masterUrl, List<String> backupUrls) {
            this.codecRank = codecRank;
            this.defaultStream = defaultStream;
            this.pixels = pixels;
            this.fps = fps;
            this.hdrType = hdrType;
            this.bitrate = bitrate;
            this.masterUrl = masterUrl;
            this.backupUrls = backupUrls;
        }
    }

    private static boolean isAllowedXhsCdnUrl(String url) {
        if (url == null) return false;
        String s = url.trim();
        if (!s.startsWith("http://") && !s.startsWith("https://")) return false;
        try {
            String host = new java.net.URI(s).getHost();
            if (host == null || host.isEmpty()) return false;
            String h = host.toLowerCase(Locale.US);
            return h.equals("xhscdn.com") || h.endsWith(".xhscdn.com")
                    || h.equals("xiaohongshu.com") || h.endsWith(".xiaohongshu.com");
        } catch (Throwable t) {
            return false;
        }
    }

    static HttpURLConnection openConnectionWithRedirect(String urlStr, int connectTimeoutMs,
                                                        int readTimeoutMs) throws IOException {
        String current = urlStr;
        for (int hop = 0; hop <= 3; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            int code;
            String loc;
            try {
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(connectTimeoutMs);
                conn.setReadTimeout(readTimeoutMs);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0");
                code = conn.getResponseCode();
                loc = (code == 301 || code == 302 || code == 303 || code == 307 || code == 308)
                        ? conn.getHeaderField("Location") : null;
            } catch (IOException e) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
                throw e;
            } catch (RuntimeException e) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
                throw e;
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
                if (loc == null || loc.trim().isEmpty() || hop >= 3) {
                    throw new IOException("HTTP " + code + " redirect failed for " + current);
                }
                String next = new URL(new URL(current), loc.trim()).toString();
                if (!isAllowedXhsCdnUrl(next)) {
                    throw new IOException("redirect to disallowed host: " + next);
                }
                current = next;
                continue;
            }
            return conn;
        }
        throw new IOException("too many redirects for " + urlStr);
    }

    private static void addHttpUrl(Set<String> out, String u) {
        if (u == null) return;
        String s = u.trim();
        if (s.startsWith("http://") || s.startsWith("https://")) {
            out.add(s);
        }
    }

    /**
     * 从 ImageBean 提取无水印实况视频直链（优先 h264 -> h265 -> h266，排除 fmp4）。
     */
    static List<String> extractLiveVideoUrls(Object imageBean) {
        return extractLiveVideoUrls(imageBean, false, false);
    }

    static List<String> extractLiveVideoUrls(Object imageBean, boolean preferHighest, boolean preferH265) {
        Set<String> ordered = new LinkedHashSet<>();
        if (imageBean == null) return new ArrayList<>();

        // 1) livePhoto (VideoInfoV2) -> media JSON
        try {
            Object livePhoto = XposedHelpers.getObjectField(imageBean, "livePhoto");
            if (livePhoto != null) {
                Object mediaObj = null;
                try {
                    mediaObj = XposedHelpers.getObjectField(livePhoto, "media");
                } catch (Throwable ignored) {}
                if (mediaObj != null) {
                    parseMediaJsonUrls(String.valueOf(mediaObj), ordered, preferHighest, preferH265);
                }
                try {
                    Object vi = XposedHelpers.callMethod(livePhoto, "b", "");
                    if (vi != null) {
                        String resolved = DexAutoAdapter.sResolvedViUrlGetter;
                        String[] getters = (resolved != null && !resolved.isEmpty())
                                ? new String[]{resolved, "g0", "e0", "c0"}
                                : new String[]{"g0", "e0", "c0"};
                        for (String gm : getters) {
                            try {
                                Object u = XposedHelpers.callMethod(vi, gm);
                                if (u instanceof String) {
                                    addHttpUrl(ordered, (String) u);
                                    break;
                                }
                            } catch (Throwable ignored) {}
                        }
                        if (vi instanceof String) {
                            addHttpUrl(ordered, (String) vi);
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}

        // 2) livePhotoUrl 字符串字段兜底
        try {
            Object lpu = XposedHelpers.getObjectField(imageBean, "livePhotoUrl");
            if (lpu instanceof String) addHttpUrl(ordered, (String) lpu);
        } catch (Throwable ignored) {}

        // 3) videoInfoFromLivePhoto 兜底
        try {
            Object vi = XposedHelpers.getObjectField(imageBean, "videoInfoFromLivePhoto");
            if (vi != null) {
                try {
                    Object u = XposedHelpers.getObjectField(vi, "url");
                    if (u instanceof String) addHttpUrl(ordered, (String) u);
                } catch (Throwable ignored) {}
                for (String gm : new String[]{"g0", "e0", "c0"}) {
                    try {
                        Object u = XposedHelpers.callMethod(vi, gm);
                        if (u instanceof String) {
                            addHttpUrl(ordered, (String) u);
                            break;
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}

        return new ArrayList<>(ordered);
    }

    static void parseMediaJsonUrls(String jsonStr, Set<String> out) {
        parseMediaJsonUrls(jsonStr, out, false, false);
    }

    static void parseMediaJsonUrls(String jsonStr, Set<String> out, final boolean preferHighest) {
        parseMediaJsonUrls(jsonStr, out, preferHighest, false);
    }

    static void parseMediaJsonUrls(String jsonStr, Set<String> out,
                                   final boolean preferHighest, final boolean preferH265) {
        if (jsonStr == null || jsonStr.isEmpty()) return;
        try {
            JSONObject root = new JSONObject(jsonStr);
            JSONObject stream = root.optJSONObject("stream");
            if (stream == null) return;
            String[] codecs = {"h264", "h265", "h266"};
            Comparator<StreamCandidate> cmp = new Comparator<StreamCandidate>() {
                @Override
                public int compare(StreamCandidate a, StreamCandidate b) {
                    if (preferHighest) {
                        if (a.pixels != b.pixels) {
                            return a.pixels > b.pixels ? -1 : 1;
                        }
                        if (preferH265) {
                            int aHdr = a.hdrType > 0 ? 1 : 0;
                            int bHdr = b.hdrType > 0 ? 1 : 0;
                            if (aHdr != bHdr) {
                                return bHdr - aHdr;
                            }
                            if (a.codecRank != b.codecRank) {
                                return Integer.compare(b.codecRank, a.codecRank);
                            }
                        } else if (a.codecRank != b.codecRank) {
                            return Integer.compare(a.codecRank, b.codecRank);
                        }
                        int aFpsTier = a.fps >= 48 ? 1 : 0;
                        int bFpsTier = b.fps >= 48 ? 1 : 0;
                        if (aFpsTier != bFpsTier) {
                            return bFpsTier - aFpsTier;
                        }
                        if (a.bitrate != b.bitrate) {
                            return Integer.compare(b.bitrate, a.bitrate);
                        }
                        return Integer.compare(b.defaultStream, a.defaultStream);
                    }
                    if (a.defaultStream != b.defaultStream) {
                        return Integer.compare(b.defaultStream, a.defaultStream);
                    }
                    if (a.pixels != b.pixels) {
                        return a.pixels > b.pixels ? -1 : 1;
                    }
                    return Integer.compare(b.bitrate, a.bitrate);
                }
            };
            List<StreamCandidate> pooledNonFmp4 = new ArrayList<>();
            List<StreamCandidate> pooledAll = new ArrayList<>();
            List<StreamCandidate> h266NonFmp4 = new ArrayList<>();
            List<StreamCandidate> h266All = new ArrayList<>();

            for (int cIdx = 0; cIdx < codecs.length; cIdx++) {
                String codec = codecs[cIdx];
                JSONArray arr = stream.optJSONArray(codec);
                if (arr == null || arr.length() == 0) continue;
                List<StreamCandidate> nonFmp4 = new ArrayList<>();
                List<StreamCandidate> all = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    String format = item.optString("format", "");
                    int defStream = item.optInt("default_stream", 0);
                    int w = item.optInt("width", 0);
                    int h = item.optInt("height", 0);
                    long pixels = (long) Math.max(0, w) * (long) Math.max(0, h);
                    int fps = (int) Math.round(item.optDouble("fps", 0.0));
                    int hdrType = item.optInt("hdr_type", 0);
                    int br = item.optInt("video_bitrate", 0);
                    if (br <= 0) br = item.optInt("avg_bitrate", 0);
                    String master = item.optString("master_url", "");
                    List<String> backups = new ArrayList<>();
                    JSONArray bArr = item.optJSONArray("backup_urls");
                    if (bArr != null) {
                        for (int j = 0; j < bArr.length(); j++) {
                            String bu = bArr.optString(j, "");
                            if (!bu.isEmpty()) backups.add(bu);
                        }
                    }
                    StreamCandidate sc = new StreamCandidate(cIdx, defStream, pixels, fps, hdrType, br, master, backups);
                    all.add(sc);
                    if (!"fmp4".equalsIgnoreCase(format)) {
                        nonFmp4.add(sc);
                    }
                }
                if (preferHighest) {
                    if (cIdx <= 1) {
                        pooledNonFmp4.addAll(nonFmp4);
                        pooledAll.addAll(all);
                    } else {
                        h266NonFmp4.addAll(nonFmp4);
                        h266All.addAll(all);
                    }
                } else {
                    List<StreamCandidate> chosen = nonFmp4.isEmpty() ? all : nonFmp4;
                    Collections.sort(chosen, cmp);
                    for (StreamCandidate sc : chosen) {
                        addHttpUrl(out, sc.masterUrl);
                        for (String bu : sc.backupUrls) {
                            addHttpUrl(out, bu);
                        }
                    }
                }
            }
            if (preferHighest) {
                List<StreamCandidate> primary = pooledNonFmp4.isEmpty() ? pooledAll : pooledNonFmp4;
                Collections.sort(primary, cmp);
                for (StreamCandidate sc : primary) {
                    addHttpUrl(out, sc.masterUrl);
                    for (String bu : sc.backupUrls) {
                        addHttpUrl(out, bu);
                    }
                }
                List<StreamCandidate> fallback = h266NonFmp4.isEmpty() ? h266All : h266NonFmp4;
                Collections.sort(fallback, cmp);
                for (StreamCandidate sc : fallback) {
                    addHttpUrl(out, sc.masterUrl);
                    for (String bu : sc.backupUrls) {
                        addHttpUrl(out, bu);
                    }
                }
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "parseMediaJsonUrls err: " + t);
        }
    }

    static final int SAVE_FAILED = 0;
    static final int SAVE_COVER_ONLY = 1;
    static final int SAVE_LIVE_OK = 2;

    /**
     * 合成并保存实况照片到系统相册。
     * Tier 1: 小红书内置厂商 SDK（vivo/iQOO、小米、华为及 MiniToolLivePhotoSaveService 全厂商覆盖）
     * Tier 2: 标准 Google Motion Photo V2 + MicroVideo V1 XMP（纯 Java）
     * Tier 3: 封面图与视频分别写入相册兜底
     *
     * @return SAVE_LIVE_OK（完整实况或封面+视频均已入相册）、SAVE_COVER_ONLY（仅封面已入相册，避免调用方重复保存）、SAVE_FAILED
     */
    static int saveLivePhoto(Activity act, ClassLoader appCl,
                             File jpegCoverFile, File mp4VideoFile, String baseName) {
        return saveLivePhoto(act, act, appCl, jpegCoverFile, mp4VideoFile, baseName);
    }

    static int saveLivePhoto(Context ctx, Activity optAct, ClassLoader appCl,
                             File jpegCoverFile, File mp4VideoFile, String baseName) {
        if (ctx == null || jpegCoverFile == null || mp4VideoFile == null
                || !jpegCoverFile.isFile() || jpegCoverFile.length() == 0
                || !mp4VideoFile.isFile() || mp4VideoFile.length() == 0) {
            return SAVE_FAILED;
        }
        Context appCtx = ctx.getApplicationContext();
        if (appCtx == null) appCtx = ctx;
        String safeBase = (baseName == null || baseName.isEmpty())
                ? ("XHS_LIVE_" + System.currentTimeMillis())
                : baseName.replaceAll("[^A-Za-z0-9._-]", "_");

        String mfr = ((Build.MANUFACTURER == null ? "" : Build.MANUFACTURER)
                + " " + (Build.BRAND == null ? "" : Build.BRAND)).toLowerCase(Locale.ROOT);

        // Tier 1a: vivo / iQOO
        if (mfr.contains("vivo") || mfr.contains("iqoo")) {
            if (trySaveVivo(appCtx, appCl, jpegCoverFile, mp4VideoFile, safeBase)) {
                return SAVE_LIVE_OK;
            }
        }
        // Tier 1b: Xiaomi / Redmi / POCO
        if (mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco")) {
            if (trySaveXiaomi(appCtx, appCl, jpegCoverFile, mp4VideoFile, safeBase)) {
                return SAVE_LIVE_OK;
            }
        }
        // Tier 1c: Huawei
        if (mfr.contains("huawei")) {
            if (trySaveHuawei(appCtx, appCl, jpegCoverFile, mp4VideoFile, safeBase)) {
                return SAVE_LIVE_OK;
            }
        }
        // Tier 1d: MiniToolLivePhotoSaveService (OPPO/OnePlus/Realme/Honor/Meizu/Nubia/ZTE 及兜底)
        if (optAct != null && !optAct.isFinishing()
                && !(Build.VERSION.SDK_INT >= 17 && optAct.isDestroyed())) {
            if (trySaveMiniToolService(optAct, appCl, jpegCoverFile, mp4VideoFile)) {
                return SAVE_LIVE_OK;
            }
        }

        // Tier 2: 标准 Android Google Motion Photo V2 + MicroVideo V1 XMP（流式写入避免 MP4 OOM）
        try {
            byte[] jpegBytes = ensureJpegBytes(readAllBytes(jpegCoverFile));
            String fileName = "MVIMG_" + safeBase + ".jpg";
            saveMotionPhotoStreaming(appCtx, jpegBytes, mp4VideoFile, fileName);
            XposedBridge.log(TAG + "livephoto muxed via standard MotionPhoto XMP: " + fileName);
            return SAVE_LIVE_OK;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "MotionPhoto XMP fallback err: " + t);
        }

        // Tier 3: 封面与视频分别入相册兜底（独立捕获，视频流式写入）
        Uri coverUri = null;
        Uri videoUri = null;
        try {
            byte[] jpegBytes = ensureJpegBytes(readAllBytes(jpegCoverFile));
            coverUri = XhsSaveFix.saveBytesToGallery(appCtx, jpegBytes, safeBase + ".jpg", "image/jpeg");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "livephoto separate cover save err: " + t);
        }
        try {
            videoUri = XhsSaveFix.saveVideoFileToGallery(appCtx, mp4VideoFile, safeBase + ".mp4");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "livephoto separate video save err: " + t);
        }
        if (coverUri != null && videoUri != null) {
            XposedBridge.log(TAG + "livephoto saved separately (cover+mp4): " + safeBase);
            return SAVE_LIVE_OK;
        }
        if (coverUri != null) {
            XposedBridge.log(TAG + "livephoto saved cover only (mp4 write failed): " + safeBase);
            return SAVE_COVER_ONLY;
        }
        if (videoUri != null) {
            XhsSaveFix.deleteGalleryUri(appCtx, videoUri);
        }
        return SAVE_FAILED;
    }

    private static boolean trySaveVivo(Context ctx, ClassLoader appCl,
                                       File jpegCoverFile, File mp4VideoFile, String baseName) {
        FileInputStream imgIn = null;
        FileInputStream vidIn = null;
        try {
            Class<?> factoryCls = appCl.loadClass("com.vivo.external_livephoto.VivoLivePhotoFactory");
            Object vlp = factoryCls.getMethod("create", Context.class).invoke(null, ctx);
            if (vlp == null) return false;
            Object supported = vlp.getClass().getMethod("isDeviceSupportLivePhoto").invoke(vlp);
            if (!Boolean.TRUE.equals(supported)) return false;

            File dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
            if (dcim == null) dcim = new File("/storage/emulated/0/DCIM/");
            if (!dcim.exists()) dcim.mkdirs();
            String dcimPath = dcim.getAbsolutePath();
            if (!dcimPath.endsWith("/")) dcimPath += "/";

            imgIn = new FileInputStream(jpegCoverFile);
            vidIn = new FileInputStream(mp4VideoFile);
            Method encode = vlp.getClass().getMethod("encode",
                    String.class, String.class, InputStream.class, InputStream.class);
            Object rc = encode.invoke(vlp, dcimPath, baseName, imgIn, vidIn);
            if (rc instanceof Integer && ((Integer) rc).intValue() == 0) {
                XposedBridge.log(TAG + "livephoto muxed via VivoLivePhoto: " + baseName);
                return true;
            }
            XposedBridge.log(TAG + "VivoLivePhoto encode returned: " + rc);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "VivoLivePhoto err: " + t);
        } finally {
            if (imgIn != null) {
                try { imgIn.close(); } catch (Throwable ignored) {}
            }
            if (vidIn != null) {
                try { vidIn.close(); } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static boolean trySaveXiaomi(Context ctx, ClassLoader appCl,
                                         File jpegCoverFile, File mp4VideoFile, String baseName) {
        File outFile = null;
        boolean useCache = Build.VERSION.SDK_INT >= 29;
        try {
            Class<?> cls = appCl.loadClass("com.xiaomi.livephoto.MiLivePhotoTools");
            Object supported = cls.getMethod("isDeviceSupportLivePhoto").invoke(null);
            if (!Boolean.TRUE.equals(supported)) return false;
            File outDir = useCache
                    ? ctx.getCacheDir()
                    : Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
            if (outDir == null) outDir = new File("/storage/emulated/0/DCIM/");
            if (!outDir.exists()) outDir.mkdirs();
            outFile = new File(outDir, baseName + ".jpg");
            Method mux = cls.getMethod("muxLivephoto",
                    Context.class, String.class, String.class, long.class, String.class);
            Object ok = mux.invoke(null, ctx.getApplicationContext(),
                    jpegCoverFile.getAbsolutePath(), mp4VideoFile.getAbsolutePath(),
                    Long.valueOf(0L), outFile.getAbsolutePath());
            if (Boolean.TRUE.equals(ok) && outFile.isFile() && outFile.length() > 0) {
                if (useCache) {
                    saveFileToGalleryStream(ctx, outFile, baseName + ".jpg", "image/jpeg");
                } else {
                    scanMediaFile(ctx, outFile);
                }
                XposedBridge.log(TAG + "livephoto muxed via MiLivePhotoTools: " + outFile.getName());
                return true;
            }
            safeDelete(outFile);
        } catch (Throwable t) {
            safeDelete(outFile);
            XposedBridge.log(TAG + "MiLivePhotoTools err: " + t);
        } finally {
            if (useCache) safeDelete(outFile);
        }
        return false;
    }

    private static boolean trySaveHuawei(Context ctx, ClassLoader appCl,
                                         File jpegCoverFile, File mp4VideoFile, String baseName) {
        FileOutputStream fos = null;
        File outFile = null;
        boolean saved = false;
        boolean useCache = Build.VERSION.SDK_INT >= 29;
        try {
            Class<?> cls = appCl.loadClass("com.huawei.camerakit.livephotosdk.LivePhotoUtils");
            Object supported = cls.getMethod("isDeviceSupportLivePhoto", Context.class).invoke(null, ctx);
            if (!Boolean.TRUE.equals(supported)) return false;
            File outDir = useCache
                    ? ctx.getCacheDir()
                    : Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
            if (outDir == null) outDir = new File("/storage/emulated/0/DCIM/");
            if (!outDir.exists()) outDir.mkdirs();
            outFile = new File(outDir, baseName + ".jpg");
            fos = new FileOutputStream(outFile);
            Method save = cls.getMethod("saveLivePhoto",
                    Context.class, FileOutputStream.class, String.class, String.class);
            save.invoke(null, ctx, fos,
                    jpegCoverFile.getAbsolutePath(), mp4VideoFile.getAbsolutePath());
            fos.flush();
            fos.close();
            fos = null;
            if (outFile.isFile() && outFile.length() > 0) {
                if (useCache) {
                    saveFileToGalleryStream(ctx, outFile, baseName + ".jpg", "image/jpeg");
                } else {
                    scanMediaFile(ctx, outFile);
                }
                saved = true;
                XposedBridge.log(TAG + "livephoto muxed via Huawei LivePhotoUtils: " + outFile.getName());
                return true;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "Huawei LivePhotoUtils err: " + t);
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
            if (!saved || useCache) safeDelete(outFile);
        }
        return false;
    }

    private static boolean trySaveMiniToolService(Activity act, ClassLoader appCl,
                                                  File jpegCoverFile, File mp4VideoFile) {
        try {
            Class<?> svcCls = appCl.loadClass(
                    "com.xingin.mp.apps.mini_tool.media.livephoto.MiniToolLivePhotoSaveService");
            Object svc = svcCls.getDeclaredConstructor().newInstance();
            Class<?> fn1Cls = appCl.loadClass("kotlin.jvm.functions.Function1");
            Object unitInst = null;
            try {
                unitInst = appCl.loadClass("kotlin.Unit").getField("INSTANCE").get(null);
            } catch (Throwable ignored) {}
            final Object UNIT = unitInst;

            final CountDownLatch latch = new CountDownLatch(1);
            final boolean[] ok = {false};
            Object cb = Proxy.newProxyInstance(appCl, new Class<?>[]{fn1Cls}, new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("invoke".equals(name)) {
                        String res = (args != null && args.length > 0 && args[0] != null)
                                ? String.valueOf(args[0]) : "";
                        ok[0] = "SUCCESS".equals(res);
                        latch.countDown();
                        return UNIT;
                    }
                    if ("toString".equals(name)) return "xhs-savefix-live-cb";
                    if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                    if ("equals".equals(name)) return proxy == (args != null && args.length > 0 ? args[0] : null);
                    return null;
                }
            });
            Method save = svcCls.getMethod("save", Activity.class, File.class, File.class, fn1Cls);
            save.invoke(svc, act, jpegCoverFile, mp4VideoFile, cb);
            latch.await(25, TimeUnit.SECONDS);
            if (ok[0]) {
                XposedBridge.log(TAG + "livephoto muxed via MiniToolLivePhotoSaveService");
                return true;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "MiniToolLivePhotoSaveService err: " + t);
        }
        return false;
    }

    private static void saveMotionPhotoStreaming(Context ctx, byte[] jpegBytes,
                                                 File mp4VideoFile, String displayName) throws IOException {
        if (!isJpeg(jpegBytes)) {
            throw new IOException("cover is not a valid JPEG");
        }
        long mp4Len = mp4VideoFile.length();
        String xmp =
                "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Adobe XMP Core 5.1.0-jc003\">\n"
                + "  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
                + "    <rdf:Description rdf:about=\"\"\n"
                + "        xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n"
                + "        xmlns:Camera=\"http://ns.google.com/photos/1.0/camera/\"\n"
                + "        xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n"
                + "        xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n"
                + "        GCamera:MicroVideo=\"1\"\n"
                + "        GCamera:MicroVideoVersion=\"1\"\n"
                + "        GCamera:MicroVideoOffset=\"" + mp4Len + "\"\n"
                + "        GCamera:MicroVideoPresentationTimestampUs=\"-1\"\n"
                + "        Camera:MotionPhoto=\"1\"\n"
                + "        Camera:MotionPhotoVersion=\"1\"\n"
                + "        Camera:MotionPhotoPresentationTimestampUs=\"-1\">\n"
                + "      <Container:Directory>\n"
                + "        <rdf:Seq>\n"
                + "          <rdf:li rdf:parseType=\"Resource\">\n"
                + "            <Container:Item\n"
                + "                Item:Mime=\"image/jpeg\"\n"
                + "                Item:Semantic=\"Primary\"\n"
                + "                Item:Length=\"0\"\n"
                + "                Item:Padding=\"0\"/>\n"
                + "          </rdf:li>\n"
                + "          <rdf:li rdf:parseType=\"Resource\">\n"
                + "            <Container:Item\n"
                + "                Item:Mime=\"video/mp4\"\n"
                + "                Item:Semantic=\"MotionPhoto\"\n"
                + "                Item:Length=\"" + mp4Len + "\"\n"
                + "                Item:Padding=\"0\"/>\n"
                + "          </rdf:li>\n"
                + "        </rdf:Seq>\n"
                + "      </Container:Directory>\n"
                + "    </rdf:Description>\n"
                + "  </rdf:RDF>\n"
                + "</x:xmpmeta>";
        byte[] header = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
        byte[] xmpBytes = xmp.getBytes(StandardCharsets.UTF_8);
        int app1Len = header.length + xmpBytes.length + 2;
        if (app1Len > 0xFFFF) {
            throw new IOException("XMP APP1 segment too large: " + app1Len);
        }
        java.io.OutputStream os = null;
        FileInputStream mp4In = null;
        android.net.Uri pendingUri = null;
        File legacyDst = null;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentResolver resolver = ctx.getContentResolver();
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName);
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/");
                cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
                pendingUri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (pendingUri == null) throw new IOException("MediaStore insert returned null");
                os = resolver.openOutputStream(pendingUri);
                if (os == null) throw new IOException("openOutputStream returned null");
            } else {
                File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
                if (dir == null) dir = new File("/storage/emulated/0/DCIM/");
                if (!dir.exists()) dir.mkdirs();
                legacyDst = new File(dir, displayName);
                os = new FileOutputStream(legacyDst);
            }
            byte[] jpegApp1Hdr = new byte[]{
                    (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1,
                    (byte) ((app1Len >> 8) & 0xFF), (byte) (app1Len & 0xFF)
            };
            os.write(jpegApp1Hdr);
            os.write(header);
            os.write(xmpBytes);
            os.write(jpegBytes, 2, jpegBytes.length - 2);
            mp4In = new FileInputStream(mp4VideoFile);
            byte[] buf = new byte[65536];
            int n;
            while ((n = mp4In.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.flush();
            os.close();
            os = null;
            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues done = new android.content.ContentValues();
                done.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                ctx.getContentResolver().update(pendingUri, done, null, null);
                pendingUri = null;
            } else if (legacyDst != null) {
                scanMediaFile(ctx, legacyDst);
                legacyDst = null;
            }
        } finally {
            if (mp4In != null) {
                try { mp4In.close(); } catch (Throwable ignored) {}
            }
            if (os != null) {
                try { os.close(); } catch (Throwable ignored) {}
            }
            if (pendingUri != null) {
                XhsSaveFix.deleteGalleryUri(ctx, pendingUri);
            }
            if (legacyDst != null) {
                safeDelete(legacyDst);
            }
        }
    }

    private static void saveFileToGalleryStream(Context ctx, File src, String displayName, String mime) throws IOException {
        if (Build.VERSION.SDK_INT < 29) {
            throw new IOException("saveFileToGalleryStream requires API >= 29");
        }
        android.content.ContentResolver resolver = ctx.getContentResolver();
        android.content.ContentValues cv = new android.content.ContentValues();
        cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName);
        cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
        cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/");
        cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
        android.net.Uri uri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new IOException("MediaStore insert returned null");
        FileInputStream fis = null;
        java.io.OutputStream os = null;
        boolean committed = false;
        try {
            os = resolver.openOutputStream(uri);
            if (os == null) throw new IOException("openOutputStream returned null");
            fis = new FileInputStream(src);
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.flush();
            os.close();
            os = null;
            android.content.ContentValues done = new android.content.ContentValues();
            done.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            committed = true;
        } finally {
            if (fis != null) {
                try { fis.close(); } catch (Throwable ignored) {}
            }
            if (os != null) {
                try { os.close(); } catch (Throwable ignored) {}
            }
            if (!committed) {
                XhsSaveFix.deleteGalleryUri(ctx, uri);
            }
        }
    }

    static byte[] readAllBytes(File f) throws IOException {
        long len = f.length();
        if (len > MAX_MEM_READ_BYTES) {
            throw new IOException("file too large for memory read (" + len + "B)");
        }
        FileInputStream fis = new FileInputStream(f);
        try {
            if (len > 0L) {
                int exactLen = (int) len;
                byte[] out = new byte[exactLen];
                int off = 0;
                while (off < exactLen) {
                    int r = fis.read(out, off, exactLen - off);
                    if (r <= 0) break;
                    off += r;
                }
                if (off == exactLen) {
                    int extra = fis.read();
                    if (extra < 0) return out;
                    ByteArrayOutputStream bo = new ByteArrayOutputStream(exactLen + 65536);
                    bo.write(out, 0, off);
                    bo.write(extra);
                    byte[] buf = new byte[65536];
                    long total = off + 1L;
                    int n;
                    while ((n = fis.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_MEM_READ_BYTES) {
                            throw new IOException("file too large for memory read (>" + MAX_MEM_READ_BYTES + "B)");
                        }
                        bo.write(buf, 0, n);
                    }
                    return bo.toByteArray();
                }
                byte[] trimmed = new byte[off];
                System.arraycopy(out, 0, trimmed, 0, off);
                return trimmed;
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream(65536);
            byte[] buf = new byte[65536];
            long total = 0L;
            int n;
            while ((n = fis.read(buf)) > 0) {
                total += n;
                if (total > MAX_MEM_READ_BYTES) {
                    throw new IOException("file too large for memory read (>" + MAX_MEM_READ_BYTES + "B)");
                }
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        } finally {
            try { fis.close(); } catch (Throwable ignored) {}
        }
    }

    private static void scanMediaFile(Context ctx, File file) {
        if (ctx == null || file == null) return;
        try {
            MediaScannerConnection.scanFile(ctx, new String[]{file.getAbsolutePath()}, null, null);
        } catch (Throwable ignored) {}
    }

    static void safeDelete(File f) {
        if (f != null) {
            try {
                if (f.exists()) f.delete();
            } catch (Throwable ignored) {}
        }
    }
}
