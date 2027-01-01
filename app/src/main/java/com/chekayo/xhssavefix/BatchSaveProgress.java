package com.chekayo.xhssavefix;

import android.app.Activity;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XposedBridge;

/**
 * 后台保存进度控制器（贴近小红书原生底部 Snackbar 位置与交互，保留轻量圆环胶囊美学）：
 * - 非阻塞：不弹出模态 AlertDialog，用户可继续浏览/切换页面
 * - 底部圆环进度胶囊：固定在底部评论栏上方，滑入/滑出动画，支持点击或左右/下滑关闭
 *   · 多图：显示「正在下载 1/x 张图」，圆环按 (已完成 + 当前张字节占比) / 总张数平滑推进
 *   · 单图：显示「正在下载 x/总大小 MB」（统一 MB 保留两位小数），未知长度时自动降级
 * - 系统通知栏进度条：多图即时推送，单图在大文件(>2MB)或耗时较长(>1.2s)时按需推送
 */
public final class BatchSaveProgress {

    interface ProgressListener {
        void onProgress(long downloadedBytes, long totalBytes);
    }

    private static final String TAG = "[xhs-savefix] ";
    private static final int PILL_ID = 0x7ACC0031;
    private static final String CHANNEL_ID = "xhs_savefix_batch_progress";
    private static final String CHANNEL_NAME = "SaveFix 下载进度";
    private static final int NOTIF_BASE_ID = 0x7ACC1000;
    private static final long SINGLE_PILL_DELAY_MS = 120L;
    private static final long SINGLE_NOTIF_BYTES_THRESHOLD = 2L * 1024 * 1024;
    private static final long SINGLE_NOTIF_TIME_THRESHOLD_MS = 1200L;
    private static final double BYTES_PER_MB = 1048576.0;
    private static final AtomicInteger NOTIF_SEQ = new AtomicInteger(1);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean LIFECYCLE_HOOKED = new AtomicBoolean(false);

    private static volatile WeakReference<Activity> sResumedAct = null;
    private static final Object STATE_LOCK = new Object();
    private static final List<Session> ACTIVE_SESSIONS = new ArrayList<>();
    private static boolean sChannelCreated = false;
    private static volatile boolean sPillHiddenByUser = false;
    private static boolean sShowingFinal = false;
    private static boolean sFinalSuccess = true;
    private static String sFinalText = "";
    private static Context sFinalToastFallbackCtx = null;
    private static int sOverlapFailedCount = 0;
    private static Runnable sAutoHideTask = null;

    private BatchSaveProgress() {}

    static void runOnMain(Runnable r) {
        if (r == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            MAIN.post(r);
        }
    }

    static void postDelayed(Runnable r, long delayMs) {
        if (r == null) return;
        MAIN.postDelayed(r, Math.max(0L, delayMs));
    }

    static void trackActivity(Activity act) {
        if (act != null) ensureLifecycleHook(act);
    }

    private static volatile boolean sHasResumedAct = false;
    private static final java.util.concurrent.atomic.AtomicBoolean PILL_REFRESH_PENDING =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final int TAG_DISMISSING = 0x7ACC0032;
    private static final int TAG_MULTILINE = 0x7ACC0033;
    private static volatile long sLastNotifPermCheckMs = 0L;
    private static volatile boolean sLastNotifPermOk = false;
    private static volatile NotificationManager sCachedNm = null;

    private static NotificationManager getNotificationManager(Context appCtx) {
        NotificationManager nm = sCachedNm;
        if (nm != null) return nm;
        if (appCtx == null) return null;
        nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) sCachedNm = nm;
        return nm;
    }

    static Activity getCurrentActivityOr(Activity fallback) {
        if (sHasResumedAct) {
            WeakReference<Activity> ref = sResumedAct;
            Activity a = ref == null ? null : ref.get();
            if (isAlive(a)) return a;
        }
        if (isAlive(fallback)) return fallback;
        return null;
    }

    private static boolean isAlive(Activity a) {
        if (a == null || a.isFinishing()) return false;
        if (Build.VERSION.SDK_INT >= 17 && a.isDestroyed()) return false;
        return true;
    }

    private static boolean hasAttachableContent(Activity a) {
        if (!isAlive(a)) return false;
        try {
            android.view.Window w = a.getWindow();
            if (w == null || w.getDecorView() == null) return false;
            return a.findViewById(android.R.id.content) instanceof ViewGroup;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void showToastFallback(final Context ctx, final String msg) {
        if (ctx == null || msg == null || msg.isEmpty()) return;
        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        runOnMain(new Runnable() {
            @Override
            public void run() {
                try {
                    android.widget.Toast.makeText(appCtx, msg, android.widget.Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void ensureLifecycleHook(Activity act) {
        if (!isAlive(act)) return;
        Context appCtx = act.getApplicationContext();
        if (!(appCtx instanceof Application)) {
            if (!LIFECYCLE_HOOKED.get()) {
                sResumedAct = new WeakReference<>(act);
                sHasResumedAct = true;
            }
            return;
        }
        if (!LIFECYCLE_HOOKED.compareAndSet(false, true)) return;
        sResumedAct = new WeakReference<>(act);
        sHasResumedAct = true;
        try {
            ((Application) appCtx).registerActivityLifecycleCallbacks(
                    new Application.ActivityLifecycleCallbacks() {
                        @Override
                        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

                        @Override
                        public void onActivityStarted(Activity activity) {}

                        @Override
                        public void onActivityResumed(Activity activity) {
                            sResumedAct = new WeakReference<>(activity);
                            sHasResumedAct = true;
                            refreshPillOnMain();
                        }

                        @Override
                        public void onActivityPaused(Activity activity) {
                            WeakReference<Activity> ref = sResumedAct;
                            if (ref != null && ref.get() == activity) {
                                sHasResumedAct = false;
                            }
                            detachPillFrom(activity);
                        }

                        @Override
                        public void onActivityStopped(Activity activity) {}

                        @Override
                        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

                        @Override
                        public void onActivityDestroyed(Activity activity) {
                            WeakReference<Activity> ref = sResumedAct;
                            if (ref != null && ref.get() == activity) {
                                sHasResumedAct = false;
                            }
                            detachPillFrom(activity);
                        }
                    });
        } catch (Throwable t) {
            XposedBridge.log(TAG + "BatchSaveProgress lifecycle hook err: " + t);
        }
    }

    static final class Session {
        final Context appCtx;
        final String modeLabel;
        final int total;
        final int notifId;
        final boolean byteMode;
        final long startMs;

        volatile int done = 0;
        volatile int ok = 0;
        volatile long bytesDone = 0L;
        volatile long bytesTotal = -1L;
        volatile float itemFraction = 0f;
        volatile String customStatus = null;
        final java.util.concurrent.atomic.AtomicBoolean finished =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        volatile boolean notifPosted = false;
        volatile boolean pillReady = true;
        volatile android.net.Uri lastSavedUri = null;
        volatile String lastSavedMime = null;
        long lastUiMs = 0L;
        long lastStatusUiMs = 0L;
        boolean lastStatusIndet = false;
        long lastNotifyMs = 0L;
        volatile long lastActivityMs = 0L;
        volatile long lastProgressUptimeMs = 0L;

        void setSavedMedia(android.net.Uri uri, String mime) {
            if (uri != null) {
                this.lastSavedUri = uri;
                this.lastSavedMime = mime;
            }
        }

        Session(Context appCtx, String modeLabel, int total, int notifId, boolean byteMode) {
            this.appCtx = appCtx;
            this.modeLabel = modeLabel;
            this.total = total;
            this.notifId = notifId;
            this.byteMode = byteMode;
            this.startMs = System.currentTimeMillis();
            this.lastActivityMs = this.startMs;
            this.lastProgressUptimeMs = android.os.SystemClock.uptimeMillis();
            this.pillReady = !byteMode;
        }

        void updateBytes(long dl, long tot) {
            if (this.finished.get()) return;
            long now = System.currentTimeMillis();
            this.lastActivityMs = now;
            this.lastProgressUptimeMs = android.os.SystemClock.uptimeMillis();
            this.customStatus = null;
            this.bytesDone = Math.max(0L, dl);
            this.bytesTotal = tot;
            if (tot > 0L) {
                float f = (float) ((double) this.bytesDone / (double) tot);
                if (f < 0f) f = 0f;
                if (f > 1f) f = 1f;
                this.itemFraction = f;
            } else {
                this.itemFraction = -1f;
            }
            if (this.pillReady && !sPillHiddenByUser && (now - lastUiMs >= 65L || (tot > 0L && dl >= tot))) {
                lastUiMs = now;
                refreshPillOnMain();
            }
            if (byteMode && notifId != 0) {
                boolean shouldPost = notifPosted
                        || tot >= SINGLE_NOTIF_BYTES_THRESHOLD
                        || (now - startMs) >= SINGLE_NOTIF_TIME_THRESHOLD_MS;
                if (shouldPost && (!notifPosted || now - lastNotifyMs >= 500L || (tot > 0L && dl >= tot))) {
                    lastNotifyMs = now;
                    notifPosted = true;
                    String text = formatSingleByteText(this.bytesDone, this.bytesTotal);
                    int pct = this.itemFraction >= 0f ? Math.round(this.itemFraction * 1000f) : -1;
                    notifyByteProgress(appCtx, notifId, modeLabel, text, pct);
                }
            }
        }

        void setStatus(String status, float fraction) {
            if (this.finished.get()) return;
            long now = System.currentTimeMillis();
            this.lastActivityMs = now;
            this.lastProgressUptimeMs = android.os.SystemClock.uptimeMillis();
            boolean first = (this.customStatus == null);
            boolean indet = (fraction < 0f);
            this.customStatus = status;
            this.itemFraction = fraction;
            if (first || fraction >= 1f || indet != this.lastStatusIndet || now - this.lastStatusUiMs >= 65L) {
                this.lastStatusUiMs = now;
                this.lastStatusIndet = indet;
                refreshPillOnMain();
            }
        }

        void step(int doneCount, int okCount) {
            if (this.finished.get()) return;
            long now = System.currentTimeMillis();
            this.lastActivityMs = now;
            this.lastProgressUptimeMs = android.os.SystemClock.uptimeMillis();
            this.done = doneCount;
            this.ok = okCount;
            this.bytesDone = 0L;
            this.bytesTotal = -1L;
            this.itemFraction = 0f;
            this.customStatus = null;
            if (doneCount == 0 || doneCount >= total || now - lastNotifyMs >= 500L) {
                lastNotifyMs = now;
                notifPosted = true;
                notifyMultiProgress(appCtx, notifId, modeLabel, doneCount, okCount, total);
            }
            refreshPillOnMain();
        }

        void finish(int okCount, int liveOkCount) {
            finish(okCount, liveOkCount, 0);
        }

        void finish(int okCount, int liveOkCount, int skippedCount) {
            finish(okCount, liveOkCount, skippedCount, 0);
        }

        void finish(int okCount, int liveOkCount, int skippedCount, int partialCount) {
            int failCount = Math.max(0, total - okCount - skippedCount - partialCount);
            String failSuffix;
            if (partialCount > 0 && failCount > 0) {
                failSuffix = "（" + partialCount + " 项部分失败，失败 " + failCount + "）";
            } else if (partialCount > 0) {
                failSuffix = "（" + partialCount + " 项部分失败）";
            } else if (failCount > 0) {
                failSuffix = "（失败 " + failCount + "）";
            } else {
                failSuffix = "";
            }
            String finalMsg;
            String notifMsg;
            if (skippedCount > 0 && okCount == 0 && partialCount == 0) {
                finalMsg = "下载成功" + failSuffix + "\n已跳过下载相册已有图片";
                notifMsg = "下载成功，已跳过下载相册已有 " + skippedCount + " 张图片" + failSuffix;
            } else if (skippedCount > 0) {
                finalMsg = liveOkCount > 0
                        ? ("下载成功 " + okCount + " 张（含 " + liveOkCount + " 实况）" + failSuffix + "\n已跳过下载相册已有 " + skippedCount + " 张图片")
                        : ("下载成功 " + okCount + " 张" + failSuffix + "\n已跳过下载相册已有 " + skippedCount + " 张图片");
                notifMsg = finalMsg.replace('\n', '，') + "（" + modeLabel + "）";
            } else if (okCount == 0 && skippedCount == 0 && partialCount > 0) {
                finalMsg = "下载成功 " + partialCount + "/" + total + " 张（部分失败）";
                notifMsg = "下载完成 " + partialCount + "/" + total + " 张（" + partialCount + " 项部分失败，" + modeLabel + "）";
            } else if (okCount == 0 && skippedCount == 0) {
                finalMsg = "下载失败 0/" + total + " 张\n请检查网络或权限后重试";
                notifMsg = "下载失败 0/" + total + " 张（" + modeLabel + "）";
            } else {
                finalMsg = liveOkCount > 0
                        ? ("下载成功 " + okCount + "/" + total + " 张（含 " + liveOkCount + " 实况）" + failSuffix)
                        : ("下载成功 " + okCount + "/" + total + " 张" + failSuffix);
                notifMsg = liveOkCount > 0
                        ? ("下载成功 " + okCount + "/" + total + " 张（含 " + liveOkCount + " 实况" + failSuffix + "，" + modeLabel + "）")
                        : ("下载成功 " + okCount + "/" + total + " 张" + failSuffix + "（" + modeLabel + "）");
            }
            boolean ok = okCount > 0 || skippedCount > 0 || partialCount > 0;
            finishInternal(ok, finalMsg, notifMsg, ok ? 2400L : 2600L);
        }

        void finishSingle(boolean success, String finalMsg) {
            String msg = finalMsg;
            if (!success && (msg == null || msg.isEmpty())) {
                msg = "下载失败\n请检查网络或权限后重试";
            }
            String notifMsg = msg == null ? "" : msg.replace('\n', ' ');
            finishInternal(success, msg, notifMsg, success ? 1900L : 2600L, true);
        }

        void finishFallback(String finalMsg) {
            String msg = (finalMsg == null || finalMsg.isEmpty()) ? "下载失败 改用原生保存" : finalMsg;
            String notifMsg = msg.replace('\n', ' ');
            finishInternal(false, msg, notifMsg, 2600L, false);
        }

        void cancelSilent() {
            boolean shouldHide;
            synchronized (STATE_LOCK) {
                if (!this.finished.compareAndSet(false, true)) return;
                ACTIVE_SESSIONS.remove(this);
                shouldHide = ACTIVE_SESSIONS.isEmpty() && !sShowingFinal;
            }
            if (shouldHide) {
                Activity cur = getCurrentActivityOr(null);
                if (cur != null) animateDetachPillFrom(cur);
            } else {
                refreshPillOnMain();
            }
        }

        private void finishInternal(boolean success, String finalMsg, String notifMsg, long hideDelayMs) {
            finishInternal(success, finalMsg, notifMsg, hideDelayMs, true);
        }

        private void finishInternal(boolean success, String finalMsg, String notifMsg,
                                    long hideDelayMs, boolean countOverlapFailure) {
            String effectiveFinal = finalMsg;
            String effectiveNotif = notifMsg;
            synchronized (STATE_LOCK) {
                if (!this.finished.compareAndSet(false, true)) return;
                this.done = total;
                if (success) this.ok = total;
                this.itemFraction = success ? 1f : 0f;
                this.customStatus = null;
                ACTIVE_SESSIONS.remove(this);
                if (!ACTIVE_SESSIONS.isEmpty()) {
                    if (!success && countOverlapFailure) sOverlapFailedCount++;
                } else {
                    if (sOverlapFailedCount > 0) {
                        String overlapSuffix = "（另有 " + sOverlapFailedCount + " 项失败）";
                        if (success) {
                            effectiveFinal = (effectiveFinal == null ? "" : effectiveFinal) + overlapSuffix;
                            effectiveNotif = (effectiveNotif == null ? "" : effectiveNotif) + overlapSuffix;
                        }
                        sOverlapFailedCount = 0;
                    }
                    if (sAutoHideTask != null) {
                        MAIN.removeCallbacks(sAutoHideTask);
                        sAutoHideTask = null;
                    }
                    sShowingFinal = true;
                    sFinalSuccess = success;
                    sFinalText = effectiveFinal;
                    sFinalToastFallbackCtx = appCtx;
                    sPillHiddenByUser = false;
                    final Runnable hideTask = new Runnable() {
                        @Override
                        public void run() {
                            synchronized (STATE_LOCK) {
                                if (!ACTIVE_SESSIONS.isEmpty()) return;
                                sShowingFinal = false;
                                sFinalToastFallbackCtx = null;
                                sAutoHideTask = null;
                            }
                            Activity cur = getCurrentActivityOr(null);
                            if (cur != null) animateDetachPillFrom(cur);
                        }
                    };
                    sAutoHideTask = hideTask;
                    MAIN.postDelayed(hideTask, hideDelayMs);
                }
            }
            if (notifPosted && notifId != 0) {
                boolean isVideo = modeLabel != null && modeLabel.contains("视频");
                notifyFinished(appCtx, notifId, byteMode ? (success ? "下载完成" : "下载失败") : "批量下载完成",
                        effectiveNotif, isVideo, lastSavedUri, lastSavedMime);
            }
            refreshPillOnMain();
        }
    }

    static String formatDoneWithFile(String extOrMime, long bytes) {
        String fmt = "";
        if (extOrMime != null) {
            String s = extOrMime.trim().toLowerCase(Locale.US);
            if (".jpg".equals(s) || ".jpeg".equals(s) || "image/jpeg".equals(s)) {
                fmt = "JPG";
            } else if (".png".equals(s) || "image/png".equals(s)) {
                fmt = "PNG";
            } else if (".webp".equals(s) || "image/webp".equals(s)) {
                fmt = "WEBP";
            } else if (".gif".equals(s) || "image/gif".equals(s)) {
                fmt = "GIF";
            } else if (".heic".equals(s) || "image/heic".equals(s)) {
                fmt = "HEIC";
            } else if (".heif".equals(s) || "image/heif".equals(s)) {
                fmt = "HEIF";
            } else if (".mp4".equals(s) || "video/mp4".equals(s)) {
                fmt = "MP4";
            } else if (s.startsWith(".") && s.length() > 1) {
                fmt = s.substring(1).toUpperCase(Locale.US);
            } else {
                int slash = s.indexOf('/');
                if (slash >= 0 && slash + 1 < s.length()) {
                    fmt = s.substring(slash + 1).toUpperCase(Locale.US);
                }
            }
        }
        if (bytes > 0L && !fmt.isEmpty()) {
            return String.format(Locale.US, "下载成功 %s %.2f MB", fmt, bytes / BYTES_PER_MB);
        }
        if (bytes > 0L) {
            return String.format(Locale.US, "下载成功 %.2f MB", bytes / BYTES_PER_MB);
        }
        if (!fmt.isEmpty()) {
            return "下载成功 " + fmt;
        }
        return "下载成功";
    }

    static Session startNative(Activity act, String initialTitle) {
        return startStatus(act, "原生保存", initialTitle);
    }

    static Session startStatus(Activity act, String modeLabel, String initialTitle) {
        Activity live = isAlive(act) ? act : getCurrentActivityOr(act);
        if (live != null) ensureLifecycleHook(live);
        Context appCtx = live != null ? live.getApplicationContext() : null;
        if (appCtx == null) appCtx = live;
        String safeMode = (modeLabel == null || modeLabel.isEmpty()) ? "状态" : modeLabel;
        final Session s = new Session(appCtx, safeMode, 1, 0, true);
        s.pillReady = true;
        s.customStatus = (initialTitle == null || initialTitle.isEmpty()) ? "正在下载…" : initialTitle;
        s.itemFraction = -1f;
        synchronized (STATE_LOCK) {
            if (ACTIVE_SESSIONS.isEmpty()) sOverlapFailedCount = 0;
            if (sAutoHideTask != null) {
                MAIN.removeCallbacks(sAutoHideTask);
                sAutoHideTask = null;
            }
            sShowingFinal = false;
            sFinalToastFallbackCtx = null;
            sPillHiddenByUser = false;
            ACTIVE_SESSIONS.add(s);
        }
        refreshPillOnMain();
        final long idleTimeoutMs = 25000L;
        final long stalledTimeoutMs = 45000L;
        final Runnable watchdog = new Runnable() {
            @Override
            public void run() {
                if (s.finished.get()) return;
                long timeoutMs = s.itemFraction >= 0f ? stalledTimeoutMs : idleTimeoutMs;
                long elapsed = android.os.SystemClock.uptimeMillis() - s.lastProgressUptimeMs;
                if (elapsed >= timeoutMs) {
                    s.cancelSilent();
                } else {
                    MAIN.postDelayed(this, Math.max(5000L, timeoutMs - elapsed));
                }
            }
        };
        MAIN.postDelayed(watchdog, idleTimeoutMs);
        return s;
    }

    static boolean showTransient(Activity optAct, boolean success, String msg) {
        Activity act = isAlive(optAct) ? optAct : getCurrentActivityOr(null);
        if (!hasAttachableContent(act)) return false;
        ensureLifecycleHook(act);
        String display = (msg == null || msg.isEmpty())
                ? (success ? "下载成功" : "下载失败\n请检查网络或权限后重试") : msg;
        boolean needRefresh = false;
        boolean prevShowingFinal = false;
        boolean prevFinalSuccess = true;
        String prevFinalText = "";
        Context prevFallbackCtx = null;
        Runnable prevAutoHide = null;
        Runnable hideTask = null;
        synchronized (STATE_LOCK) {
            if (!ACTIVE_SESSIONS.isEmpty()) {
                boolean allNative = true;
                for (Session s : ACTIVE_SESSIONS) {
                    if (!"原生保存".equals(s.modeLabel)) {
                        allNative = false;
                        break;
                    }
                }
                if (!allNative) return false;
                if (success && ACTIVE_SESSIONS.size() > 1) {
                    Session oldest = ACTIVE_SESSIONS.remove(0);
                    oldest.finished.compareAndSet(false, true);
                    needRefresh = true;
                } else {
                    for (Session s : ACTIVE_SESSIONS) {
                        s.finished.compareAndSet(false, true);
                    }
                    ACTIVE_SESSIONS.clear();
                }
            }
            if (!needRefresh) {
                prevAutoHide = sAutoHideTask;
                if (sAutoHideTask != null) {
                    MAIN.removeCallbacks(sAutoHideTask);
                    sAutoHideTask = null;
                }
                prevShowingFinal = sShowingFinal;
                prevFinalSuccess = sFinalSuccess;
                prevFinalText = sFinalText;
                prevFallbackCtx = sFinalToastFallbackCtx;
                sShowingFinal = true;
                sFinalSuccess = success;
                sFinalText = display;
                sFinalToastFallbackCtx = null;
                sPillHiddenByUser = false;
                hideTask = new Runnable() {
                    @Override
                    public void run() {
                        synchronized (STATE_LOCK) {
                            if (!ACTIVE_SESSIONS.isEmpty()) return;
                            sShowingFinal = false;
                            sFinalToastFallbackCtx = null;
                            sAutoHideTask = null;
                        }
                        Activity cur = getCurrentActivityOr(null);
                        if (cur != null) animateDetachPillFrom(cur);
                    }
                };
                sAutoHideTask = hideTask;
                MAIN.postDelayed(hideTask, success ? 1900L : 2600L);
            }
        }
        if (!needRefresh && Looper.myLooper() == Looper.getMainLooper()) {
            boolean attached = attachOrUpdatePill(act, false, success, false, success ? 1f : 0f, display);
            if (!attached) {
                synchronized (STATE_LOCK) {
                    if (sAutoHideTask == hideTask) {
                        MAIN.removeCallbacks(hideTask);
                        sAutoHideTask = prevAutoHide;
                        sShowingFinal = prevShowingFinal;
                        sFinalSuccess = prevFinalSuccess;
                        sFinalText = prevFinalText;
                        sFinalToastFallbackCtx = prevFallbackCtx;
                        if (prevShowingFinal && prevAutoHide != null) {
                            MAIN.postDelayed(prevAutoHide, 1900L);
                        }
                    }
                }
                return false;
            }
            return true;
        }
        refreshPillOnMain();
        return true;
    }

    static Session start(Activity act, String modeLabel, int total) {
        Activity live = isAlive(act) ? act : getCurrentActivityOr(act);
        if (live != null) ensureLifecycleHook(live);
        Context appCtx = live != null ? live.getApplicationContext() : null;
        if (appCtx == null) appCtx = live;
        int notifId = NOTIF_BASE_ID + (NOTIF_SEQ.incrementAndGet() & 0x7FFF);
        Session s = new Session(appCtx, modeLabel, Math.max(1, total), notifId, false);
        synchronized (STATE_LOCK) {
            if (ACTIVE_SESSIONS.isEmpty()) sOverlapFailedCount = 0;
            if (sAutoHideTask != null) {
                MAIN.removeCallbacks(sAutoHideTask);
                sAutoHideTask = null;
            }
            sShowingFinal = false;
            sFinalToastFallbackCtx = null;
            sPillHiddenByUser = false;
            ACTIVE_SESSIONS.add(s);
        }
        s.lastNotifyMs = System.currentTimeMillis();
        s.notifPosted = true;
        notifyMultiProgress(appCtx, notifId, modeLabel, 0, 0, s.total);
        refreshPillOnMain();
        return s;
    }

    static Session startSingle(Activity act, String modeLabel) {
        Activity live = isAlive(act) ? act : getCurrentActivityOr(act);
        if (live != null) ensureLifecycleHook(live);
        Context appCtx = live != null ? live.getApplicationContext() : null;
        if (appCtx == null) appCtx = live;
        int notifId = NOTIF_BASE_ID + (NOTIF_SEQ.incrementAndGet() & 0x7FFF);
        final Session s = new Session(appCtx, modeLabel, 1, notifId, true);
        synchronized (STATE_LOCK) {
            if (ACTIVE_SESSIONS.isEmpty()) sOverlapFailedCount = 0;
            if (sAutoHideTask != null) {
                MAIN.removeCallbacks(sAutoHideTask);
                sAutoHideTask = null;
            }
            sShowingFinal = false;
            sFinalToastFallbackCtx = null;
            sPillHiddenByUser = false;
            ACTIVE_SESSIONS.add(s);
        }
        // 延迟 120ms 再展示下载中胶囊，避免极快小图闪屏
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (s.finished.get()) return;
                s.pillReady = true;
                refreshPillOnMain();
            }
        }, SINGLE_PILL_DELAY_MS);
        return s;
    }

    private static String formatSingleByteText(long dl, long tot) {
        double dlMb = dl / BYTES_PER_MB;
        if (tot > 0L) {
            double totMb = tot / BYTES_PER_MB;
            if (dlMb > totMb) dlMb = totMb;
            return String.format(Locale.US, "正在下载 %.2f/%.2f MB", dlMb, totMb);
        }
        if (dl > 0L) {
            return String.format(Locale.US, "正在下载 %.2f MB", dlMb);
        }
        return "正在下载…";
    }

    // ---------- 迷你圆环悬浮胶囊 ----------

    private static final Runnable PILL_REFRESH_TASK = new Runnable() {
        @Override
        public void run() {
            PILL_REFRESH_PENDING.set(false);
            final boolean inProgress;
            final boolean success;
            final boolean indeterminate;
            final float progress;
            final String text;
            final boolean hidden;
            synchronized (STATE_LOCK) {
                hidden = sPillHiddenByUser;
                if (!ACTIVE_SESSIONS.isEmpty()) {
                    Session readySingle = null;
                    boolean anyReady = false;
                    boolean hasMulti = false;
                    int sumTotal = 0;
                    int sumDone = 0;
                    int sumOk = 0;
                    float sumFrac = 0f;
                    boolean curIndeterminate = false;
                    boolean anyVideo = false;
                    boolean anyImage = false;
                    int visibleCount = 0;

                    for (Session s : ACTIVE_SESSIONS) {
                        if (!s.pillReady) continue;
                        anyReady = true;
                        visibleCount++;
                        if (s.modeLabel != null && s.modeLabel.contains("视频")) {
                            anyVideo = true;
                        } else {
                            anyImage = true;
                        }
                        if (!s.byteMode || s.total > 1) {
                            hasMulti = true;
                        } else {
                            readySingle = s;
                        }
                        sumTotal += s.total;
                        sumDone += s.done;
                        sumOk += s.ok;
                        if (s.itemFraction < 0f) {
                            curIndeterminate = true;
                        } else {
                            sumFrac += s.itemFraction;
                        }
                    }

                    if (!anyReady) {
                        Activity cur = getCurrentActivityOr(null);
                        if (cur != null) {
                            try {
                                ViewGroup content = (ViewGroup) cur.findViewById(android.R.id.content);
                                View existing = content == null ? null : content.findViewById(PILL_ID);
                                if (existing != null && !Boolean.TRUE.equals(existing.getTag(TAG_DISMISSING))) {
                                    boolean showingFinal = (existing instanceof LinearLayout)
                                            && ((LinearLayout) existing).getChildCount() >= 1
                                            && ((LinearLayout) existing).getChildAt(0).getVisibility() != View.VISIBLE;
                                    if (hidden || showingFinal) {
                                        detachPillFrom(cur);
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                        return;
                    }

                    inProgress = true;
                    success = true;
                    if (!hasMulti && visibleCount == 1 && readySingle != null) {
                        if (readySingle.customStatus != null) {
                            text = readySingle.customStatus;
                            indeterminate = readySingle.itemFraction < 0f;
                            progress = readySingle.itemFraction < 0f ? 0f : readySingle.itemFraction;
                        } else {
                            text = formatSingleByteText(readySingle.bytesDone, readySingle.bytesTotal);
                            indeterminate = readySingle.bytesTotal <= 0L;
                            progress = readySingle.itemFraction < 0f ? 0f : readySingle.itemFraction;
                        }
                    } else {
                        int current = Math.min(sumDone + 1, Math.max(1, sumTotal));
                        int failed = Math.max(0, sumDone - sumOk);
                        String unit = anyVideo ? (anyImage ? "项" : "个视频") : "张图";
                        if (failed == 0) {
                            text = "正在下载 " + current + "/" + sumTotal + " " + unit;
                        } else {
                            text = "正在下载 " + current + "/" + sumTotal + " " + unit + "（失败 " + failed + "）";
                        }
                        float overall = sumTotal > 0 ? ((sumDone + sumFrac) / (float) sumTotal) : 0f;
                        if (overall < 0f) overall = 0f;
                        if (overall > 1f) overall = 1f;
                        progress = overall;
                        indeterminate = curIndeterminate && sumDone == 0 && overall <= 0.01f;
                    }
                } else if (sShowingFinal) {
                    inProgress = false;
                    success = sFinalSuccess;
                    indeterminate = false;
                    progress = success ? 1f : 0f;
                    text = sFinalText;
                } else {
                    Activity cur = getCurrentActivityOr(null);
                    if (cur != null) {
                        try {
                            ViewGroup content = (ViewGroup) cur.findViewById(android.R.id.content);
                            View existing = content == null ? null : content.findViewById(PILL_ID);
                            if (existing != null && Boolean.TRUE.equals(existing.getTag(TAG_DISMISSING))) {
                                return;
                            }
                        } catch (Throwable ignored) {}
                        detachPillFrom(cur);
                    }
                    return;
                }
            }
            Activity cur = getCurrentActivityOr(null);
            if (cur == null) {
                if (!inProgress) {
                    Context fbCtx;
                    synchronized (STATE_LOCK) {
                        fbCtx = sFinalToastFallbackCtx;
                        sFinalToastFallbackCtx = null;
                    }
                    if (fbCtx != null) showToastFallback(fbCtx, text);
                }
                return;
            }
            if (hidden) {
                try {
                    ViewGroup content = (ViewGroup) cur.findViewById(android.R.id.content);
                    View existing = content == null ? null : content.findViewById(PILL_ID);
                    if (existing != null && Boolean.TRUE.equals(existing.getTag(TAG_DISMISSING))) {
                        return;
                    }
                } catch (Throwable ignored) {}
                detachPillFrom(cur);
                return;
            }
            boolean attached = attachOrUpdatePill(cur, inProgress, success, indeterminate, progress, text);
            if (!attached && !inProgress) {
                Context fbCtx;
                synchronized (STATE_LOCK) {
                    fbCtx = sFinalToastFallbackCtx;
                    sFinalToastFallbackCtx = null;
                }
                if (fbCtx != null) showToastFallback(fbCtx, text);
            }
        }
    };

    private static void refreshPillOnMain() {
        if (!PILL_REFRESH_PENDING.compareAndSet(false, true)) return;
        runOnMain(PILL_REFRESH_TASK);
    }

    private static boolean attachOrUpdatePill(final Activity act, boolean inProgress,
                                              boolean success, boolean indeterminate,
                                              float progress, String text) {
        if (!hasAttachableContent(act)) return false;
        try {
            ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
            if (content == null) return false;
            boolean night = BatchImagePicker.isNightMode(act);
            boolean isError = !inProgress && !success;
            int bgColor = isError
                    ? (night ? 0xD93A1E22 : 0xE6FFF2F3)
                    : (night ? 0xE026252B : 0xE3FFFFFF);
            int strokeColor = isError
                    ? (night ? 0x66FF4D5E : 0x4DFF2442)
                    : (night ? 0x33FFFFFF : 0x1F000000);
            String statePrefix = (night ? "1" : "0") + (isError ? "E:" : "N:");
            View existing = content.findViewById(PILL_ID);
            LinearLayout pill;
            RingProgressView ring;
            TextView iconTv;
            TextView labelTv;
            if (existing instanceof LinearLayout && ((LinearLayout) existing).getChildCount() >= 3
                    && ((LinearLayout) existing).getChildAt(0) instanceof RingProgressView) {
                pill = (LinearLayout) existing;
                ring = (RingProgressView) pill.getChildAt(0);
                iconTv = (TextView) pill.getChildAt(1);
                labelTv = (TextView) pill.getChildAt(2);
                if (!Boolean.TRUE.equals(pill.getTag()) && Boolean.TRUE.equals(pill.getTag(TAG_DISMISSING))) {
                    pill.setTag(TAG_DISMISSING, null);
                    pill.animate().setListener(null);
                    pill.animate().cancel();
                    pill.setAlpha(1f);
                    pill.setTranslationX(0f);
                    pill.setTranslationY(0f);
                }
                if (pill.getBackground() instanceof GradientDrawable) {
                    String lastKey = labelTv.getTag() instanceof String ? (String) labelTv.getTag() : "";
                    if (!lastKey.startsWith(statePrefix)) {
                        GradientDrawable bg = (GradientDrawable) pill.getBackground();
                        bg.setColor(bgColor);
                        bg.setStroke(Math.max(1, dp(act, 0.5f)), strokeColor);
                    }
                }
            } else {
                if (existing != null) content.removeView(existing);
                pill = new LinearLayout(act);
                pill.setId(PILL_ID);
                pill.setOrientation(LinearLayout.HORIZONTAL);
                pill.setGravity(Gravity.CENTER_VERTICAL);
                pill.setPadding(dp(act, 16), dp(act, 10), dp(act, 18), dp(act, 10));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(bgColor);
                bg.setCornerRadius(dp(act, 22));
                bg.setStroke(Math.max(1, dp(act, 0.5f)), strokeColor);
                pill.setBackground(bg);
                if (Build.VERSION.SDK_INT >= 21) {
                    pill.setElevation(dp(act, 8));
                }
                pill.setClickable(true);
                final int touchSlop = android.view.ViewConfiguration.get(act).getScaledTouchSlop();
                final float dismissX = dp(act, 48);
                final float dismissY = dp(act, 28);
                final float flingX = dp(act, 450);
                final float flingY = dp(act, 350);
                final float minFlingDistX = dp(act, 16);
                final float minFlingDistY = dp(act, 10);
                final float fadeDist = dp(act, 140);
                pill.setOnTouchListener(new View.OnTouchListener() {
                    private float downX;
                    private float downY;
                    private float prevX;
                    private float prevY;
                    private long prevTimeMs;
                    private float vx;
                    private float vy;
                    private boolean dragging;
                    private int dragMode; // 0=none, 1=horizontal, 2=down

                    @Override
                    public boolean onTouch(View v, android.view.MotionEvent ev) {
                        int action = ev.getActionMasked();
                        if (action == android.view.MotionEvent.ACTION_DOWN) {
                            v.setTag(TAG_DISMISSING, null);
                            v.animate().setListener(null);
                            v.animate().cancel();
                            downX = ev.getRawX();
                            downY = ev.getRawY();
                            prevX = downX;
                            prevY = downY;
                            prevTimeMs = ev.getEventTime();
                            vx = 0f;
                            vy = 0f;
                            dragging = false;
                            dragMode = 0;
                            v.setTag(Boolean.TRUE);
                            return true;
                        }
                        if (action == android.view.MotionEvent.ACTION_MOVE) {
                            float curX = ev.getRawX();
                            float curY = ev.getRawY();
                            long curT = ev.getEventTime();
                            long dt = curT - prevTimeMs;
                            if (dt > 0) {
                                vx = (curX - prevX) * 1000f / dt;
                                vy = (curY - prevY) * 1000f / dt;
                                prevX = curX;
                                prevY = curY;
                                prevTimeMs = curT;
                            }
                            float dx = curX - downX;
                            float dy = curY - downY;
                            if (!dragging) {
                                if (Math.abs(dx) > touchSlop || dy > touchSlop) {
                                    dragging = true;
                                    dragMode = Math.abs(dx) >= Math.abs(dy) ? 1 : 2;
                                } else {
                                    return true;
                                }
                            }
                            if (dragMode == 1) {
                                v.setTranslationX(dx);
                                v.setTranslationY(0f);
                                v.setAlpha(Math.max(0.25f, 1f - Math.abs(dx) / fadeDist));
                            } else if (dragMode == 2) {
                                float ty = Math.max(0f, dy);
                                v.setTranslationX(0f);
                                v.setTranslationY(ty);
                                v.setAlpha(Math.max(0.25f, 1f - ty / fadeDist));
                            }
                            return true;
                        }
                        if (action == android.view.MotionEvent.ACTION_UP) {
                            v.setTag(Boolean.FALSE);
                            float dx = ev.getRawX() - downX;
                            float dy = ev.getRawY() - downY;
                            boolean dismissHoriz = dragging && dragMode == 1
                                    && (Math.abs(dx) > dismissX
                                        || (Math.abs(vx) > flingX && Math.abs(dx) > minFlingDistX && (dx * vx > 0f)));
                            boolean dismissDown = dragging && dragMode == 2
                                    && (dy > dismissY || (vy > flingY && dy > minFlingDistY));
                            boolean allowTapDismiss;
                            synchronized (STATE_LOCK) {
                                allowTapDismiss = ACTIVE_SESSIONS.isEmpty();
                            }
                            if ((!dragging && allowTapDismiss) || dismissHoriz || dismissDown) {
                                synchronized (STATE_LOCK) {
                                    sPillHiddenByUser = true;
                                }
                                float targetX = dismissHoriz ? (dx > 0 ? dp(act, 180) : -dp(act, 180)) : 0f;
                                float targetY = dismissHoriz ? 0f : dp(act, 24);
                                dismissPillView(act, v, targetX, targetY);
                            } else {
                                v.animate().setListener(null);
                                v.animate().translationX(0f).translationY(0f).alpha(1f)
                                        .setDuration(180L)
                                        .setInterpolator(new android.view.animation.DecelerateInterpolator())
                                        .start();
                            }
                            return true;
                        }
                        if (action == android.view.MotionEvent.ACTION_CANCEL) {
                            v.setTag(Boolean.FALSE);
                            v.animate().setListener(null);
                            v.animate().translationX(0f).translationY(0f).alpha(1f)
                                    .setDuration(180L)
                                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                                    .start();
                            return true;
                        }
                        return false;
                    }
                });

                ring = new RingProgressView(act, night);
                LinearLayout.LayoutParams ringLp = new LinearLayout.LayoutParams(dp(act, 18), dp(act, 18));
                ringLp.rightMargin = dp(act, 9);
                pill.addView(ring, ringLp);

                iconTv = new TextView(act);
                iconTv.setTextSize(14.5f);
                iconTv.setTypeface(null, Typeface.BOLD);
                LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                iconLp.rightMargin = dp(act, 8);
                pill.addView(iconTv, iconLp);

                labelTv = new TextView(act);
                labelTv.setTextSize(13.5f);
                labelTv.setTypeface(null, Typeface.NORMAL);
                labelTv.setTextColor(night ? 0xFFF2F2F2 : 0xFF222222);
                labelTv.setSingleLine(false);
                labelTv.setMaxLines(3);
                if (Build.VERSION.SDK_INT >= 21) {
                    labelTv.setFontFeatureSettings("tnum");
                }
                labelTv.setLineSpacing(dp(act, 2f), 1.0f);
                labelTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                pill.addView(labelTv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
                lp.bottomMargin = dp(act, 73);
                lp.leftMargin = dp(act, 15);
                lp.rightMargin = dp(act, 15);
                content.addView(pill, lp);

                pill.setAlpha(0f);
                pill.setTranslationY(dp(act, 16));
                pill.animate().alpha(1f).translationY(0f).setDuration(200L)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator())
                        .start();
            }

            if (inProgress) {
                if (ring.getVisibility() != View.VISIBLE) ring.setVisibility(View.VISIBLE);
                ring.setTrackNight(night);
                ring.setState(indeterminate, progress);
                if (iconTv.getVisibility() != View.GONE) iconTv.setVisibility(View.GONE);
            } else {
                if (ring.getVisibility() != View.GONE) ring.setVisibility(View.GONE);
                if (iconTv.getVisibility() != View.VISIBLE) iconTv.setVisibility(View.VISIBLE);
                iconTv.setText(success ? "✓" : "✕");
                iconTv.setTextColor(success
                        ? BatchImagePicker.COLOR_XHS_RED
                        : (night ? 0xFFFF5C6C : 0xFFD91E36));
            }
            String safeText = text == null ? "" : text;
            String renderKey = statePrefix + safeText;
            if (!renderKey.equals(labelTv.getTag())) {
                int primaryColor = isError
                        ? (night ? 0xFFFFE5E7 : 0xFF8C1422)
                        : (night ? 0xFFF2F2F2 : 0xFF222222);
                int secondaryColor = isError
                        ? (night ? 0xFFD9A3A8 : 0xFFA63A46)
                        : (night ? 0xFFC2C2C6 : 0xFF666666);
                labelTv.setTextColor(primaryColor);
                int nl = safeText.indexOf('\n');
                boolean isMultiLine = (nl > 0 && nl < safeText.length() - 1);
                Object prevMulti = labelTv.getTag(TAG_MULTILINE);
                if (!(prevMulti instanceof Boolean) || ((Boolean) prevMulti).booleanValue() != isMultiLine) {
                    labelTv.setTag(TAG_MULTILINE, Boolean.valueOf(isMultiLine));
                    labelTv.setTypeface(isMultiLine ? Typeface.DEFAULT : Typeface.DEFAULT_BOLD);
                    labelTv.setMaxLines(isMultiLine ? 4 : 3);
                }
                if (isMultiLine) {
                    android.text.SpannableString ss = new android.text.SpannableString(safeText);
                    ss.setSpan(new android.text.style.StyleSpan(Typeface.BOLD),
                            0, nl, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    ss.setSpan(new android.text.style.RelativeSizeSpan(0.88f),
                            nl + 1, safeText.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    ss.setSpan(new android.text.style.ForegroundColorSpan(secondaryColor),
                            nl + 1, safeText.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    labelTv.setText(ss);
                } else {
                    labelTv.setText(safeText);
                }
                labelTv.setTag(renderKey);
            }
            int childCount = content.getChildCount();
            if (childCount > 0 && content.getChildAt(childCount - 1) != pill) {
                pill.bringToFront();
            }
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "attachOrUpdatePill err: " + t);
            return false;
        }
    }

    private static void dismissPillView(final Activity act, final View pill, float targetX, float targetY) {
        if (pill == null) return;
        pill.setTag(TAG_DISMISSING, Boolean.TRUE);
        pill.animate().setListener(null);
        pill.animate().cancel();
        final boolean[] canceled = {false};
        pill.animate()
                .alpha(0f)
                .translationX(targetX)
                .translationY(targetY)
                .setDuration(160L)
                .setInterpolator(new android.view.animation.AccelerateInterpolator())
                .setListener(new android.animation.AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationCancel(android.animation.Animator animation) {
                        canceled[0] = true;
                    }

                    @Override
                    public void onAnimationEnd(android.animation.Animator animation) {
                        pill.animate().setListener(null);
                        pill.setTag(TAG_DISMISSING, null);
                        if (canceled[0]) return;
                        synchronized (STATE_LOCK) {
                            if (!sPillHiddenByUser && (!ACTIVE_SESSIONS.isEmpty() || sShowingFinal)) {
                                pill.setAlpha(1f);
                                pill.setTranslationX(0f);
                                pill.setTranslationY(0f);
                                return;
                            }
                        }
                        try {
                            android.view.ViewParent parent = pill.getParent();
                            if (parent instanceof ViewGroup) {
                                ((ViewGroup) parent).removeView(pill);
                            }
                        } catch (Throwable ignored) {}
                    }
                })
                .start();
    }

    private static void animateDetachPillFrom(final Activity act) {
        if (act == null) return;
        runOnMain(new Runnable() {
            @Override
            public void run() {
                synchronized (STATE_LOCK) {
                    if (!ACTIVE_SESSIONS.isEmpty() || sShowingFinal) return;
                }
                try {
                    ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
                    if (content == null) return;
                    View existing = content.findViewById(PILL_ID);
                    if (existing != null) {
                        dismissPillView(act, existing, 0f, dp(act, 12));
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void detachPillFrom(final Activity act) {
        if (act == null) return;
        runOnMain(new Runnable() {
            @Override
            public void run() {
                try {
                    ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
                    if (content == null) return;
                    View existing = content.findViewById(PILL_ID);
                    if (existing != null) {
                        existing.animate().cancel();
                        content.removeView(existing);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    /** 轻量自绘圆环进度条：灰底环 + 小红书红顺时针进度弧（支持不确定态旋转）。 */
    private static final class RingProgressView extends View {
        private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private final float strokePx;
        private boolean indeterminate = false;
        private float progress = 0f;
        private float sweepStart = -90f;

        private boolean trackNight;

        RingProgressView(Context ctx, boolean night) {
            super(ctx);
            this.trackNight = night;
            strokePx = Math.max(2f, dp(ctx, 2.4f));
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(strokePx);
            trackPaint.setColor(night ? 0x33FFFFFF : 0x1F000000);

            progressPaint.setStyle(Paint.Style.STROKE);
            progressPaint.setStrokeWidth(strokePx);
            progressPaint.setStrokeCap(Paint.Cap.ROUND);
            progressPaint.setColor(BatchImagePicker.COLOR_XHS_RED);
        }

        void setTrackNight(boolean night) {
            if (this.trackNight == night) return;
            this.trackNight = night;
            trackPaint.setColor(night ? 0x33FFFFFF : 0x1F000000);
            invalidate();
        }

        void setState(boolean indet, float frac) {
            float clamped = frac < 0f ? 0f : (frac > 1f ? 1f : frac);
            boolean changed = (this.indeterminate != indet) || Math.abs(this.progress - clamped) > 0.002f;
            this.indeterminate = indet;
            this.progress = clamped;
            if (changed) invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            float half = strokePx / 2f + 0.5f;
            bounds.set(half, half, w - half, h - half);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (bounds.isEmpty()) return;
            canvas.drawArc(bounds, 0f, 360f, false, trackPaint);
            if (indeterminate) {
                float angle = ((android.os.SystemClock.uptimeMillis() % 1000L) * 0.36f) - 90f;
                canvas.drawArc(bounds, angle, 95f, false, progressPaint);
                if (isShown()) {
                    postInvalidateOnAnimation();
                }
            } else {
                float sweep = progress * 360f;
                if (sweep > 0f) {
                    canvas.drawArc(bounds, -90f, Math.max(8f, sweep), false, progressPaint);
                }
            }
        }
    }

    // ---------- 通知栏进度条 ----------

    private static boolean canPostNotification(Context appCtx, NotificationManager nm) {
        if (appCtx == null || nm == null) return false;
        long now = System.currentTimeMillis();
        if (now - sLastNotifPermCheckMs < 3000L) return sLastNotifPermOk;
        boolean ok = false;
        try {
            ok = true;
            if (Build.VERSION.SDK_INT >= 24 && !nm.areNotificationsEnabled()) ok = false;
            if (ok && Build.VERSION.SDK_INT >= 33) {
                if (appCtx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
                    ok = false;
                }
            }
        } catch (Throwable ignored) {
            ok = false;
        }
        sLastNotifPermCheckMs = now;
        sLastNotifPermOk = ok;
        return ok;
    }

    private static void ensureChannel(NotificationManager nm) {
        if (sChannelCreated || Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("显示 SaveFix 后台保存图片与实况照片的进度");
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            sChannelCreated = true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ensureChannel err: " + t);
        }
    }

    private static void notifyMultiProgress(Context appCtx, int notifId, String modeLabel,
                                            int done, int ok, int total) {
        if (appCtx == null) return;
        try {
            NotificationManager nm = getNotificationManager(appCtx);
            if (!canPostNotification(appCtx, nm)) return;
            ensureChannel(nm);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(appCtx, CHANNEL_ID)
                    : new Notification.Builder(appCtx);
            int cur = Math.min(done + 1, total);
            String body = (ok == done)
                    ? ("正在下载 " + cur + "/" + total + " 张图")
                    : ("正在下载 " + cur + "/" + total + " 张图（失败 " + (done - ok) + "）");
            b.setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(modeLabel + " 下载中")
                    .setContentText(body)
                    .setSubText(cur + "/" + total)
                    .setProgress(total, done, false)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(false);
            nm.notify(notifId, b.build());
        } catch (Throwable t) {
            XposedBridge.log(TAG + "notifyMultiProgress err: " + t);
        }
    }

    private static void notifyByteProgress(Context appCtx, int notifId, String modeLabel,
                                           String body, int progressPerMille) {
        if (appCtx == null) return;
        try {
            NotificationManager nm = getNotificationManager(appCtx);
            if (!canPostNotification(appCtx, nm)) return;
            ensureChannel(nm);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(appCtx, CHANNEL_ID)
                    : new Notification.Builder(appCtx);
            b.setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(modeLabel + " 下载中")
                    .setContentText(body)
                    .setProgress(1000, Math.max(0, progressPerMille), progressPerMille < 0)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(false);
            nm.notify(notifId, b.build());
        } catch (Throwable t) {
            XposedBridge.log(TAG + "notifyByteProgress err: " + t);
        }
    }

    private static void notifyFinished(Context appCtx, int notifId, String title, String finalMsg,
                                       boolean isVideo, android.net.Uri lastUri, String lastMime) {
        if (appCtx == null) return;
        try {
            NotificationManager nm = getNotificationManager(appCtx);
            if (!canPostNotification(appCtx, nm)) return;
            ensureChannel(nm);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(appCtx, CHANNEL_ID)
                    : new Notification.Builder(appCtx);
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(finalMsg)
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true);
            try {
                Intent view = new Intent(Intent.ACTION_VIEW);
                if (lastUri != null && !"file".equals(lastUri.getScheme())) {
                    String mime = (lastMime != null && !lastMime.isEmpty())
                            ? lastMime : (isVideo ? "video/*" : "image/*");
                    view.setDataAndType(lastUri, mime);
                    view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } else {
                    android.net.Uri col = isVideo
                            ? android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                            : android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                    view.setDataAndType(col, isVideo ? "video/*" : "image/*");
                }
                view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
                PendingIntent pi = PendingIntent.getActivity(appCtx, notifId, view, flags);
                b.setContentIntent(pi);
            } catch (Throwable ignored) {}
            nm.notify(notifId, b.build());
        } catch (Throwable t) {
            XposedBridge.log(TAG + "notifyFinished err: " + t);
        }
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
