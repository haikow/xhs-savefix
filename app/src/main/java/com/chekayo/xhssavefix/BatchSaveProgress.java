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
import android.content.res.ColorStateList;
import android.graphics.Color;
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
import android.widget.ProgressBar;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XposedBridge;

/**
 * 批量保存后台进度控制器：
 * - 非阻塞：不弹出模态 AlertDialog，用户可继续浏览/切换页面
 * - 迷你悬浮窗：在当前小红书 Activity 顶部居中显示紧凑胶囊（无需悬浮窗权限，跨页面自动跟随，点击可收起）
 * - 系统通知栏进度条：若小红书已开启通知权限，同时在通知栏推送低打扰进度通知（完成后可点击跳转相册）
 */
public final class BatchSaveProgress {

    private static final String TAG = "[xhs-savefix] ";
    private static final int PILL_ID = 0x7ACC0031;
    private static final String CHANNEL_ID = "xhs_savefix_batch_progress";
    private static final String CHANNEL_NAME = "SaveFix 批量保存进度";
    private static final int NOTIF_BASE_ID = 0x7ACC1000;
    private static final AtomicInteger NOTIF_SEQ = new AtomicInteger(1);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean LIFECYCLE_HOOKED = new AtomicBoolean(false);

    private static volatile WeakReference<Activity> sResumedAct = null;
    private static final Object STATE_LOCK = new Object();
    private static final List<Session> ACTIVE_SESSIONS = new ArrayList<>();
    private static boolean sChannelCreated = false;
    private static boolean sPillHiddenByUser = false;
    private static boolean sShowingFinal = false;
    private static boolean sFinalSuccess = true;
    private static String sFinalText = "";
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

    static Activity getCurrentActivityOr(Activity fallback) {
        WeakReference<Activity> ref = sResumedAct;
        Activity a = ref == null ? null : ref.get();
        if (isAlive(a)) return a;
        if (isAlive(fallback)) return fallback;
        return null;
    }

    private static boolean isAlive(Activity a) {
        if (a == null || a.isFinishing()) return false;
        if (Build.VERSION.SDK_INT >= 17 && a.isDestroyed()) return false;
        return true;
    }

    private static void ensureLifecycleHook(Activity act) {
        if (act == null) return;
        sResumedAct = new WeakReference<>(act);
        if (!LIFECYCLE_HOOKED.compareAndSet(false, true)) return;
        try {
            Context appCtx = act.getApplicationContext();
            if (!(appCtx instanceof Application)) return;
            ((Application) appCtx).registerActivityLifecycleCallbacks(
                    new Application.ActivityLifecycleCallbacks() {
                        @Override
                        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

                        @Override
                        public void onActivityStarted(Activity activity) {}

                        @Override
                        public void onActivityResumed(Activity activity) {
                            sResumedAct = new WeakReference<>(activity);
                            refreshPillOnMain();
                        }

                        @Override
                        public void onActivityPaused(Activity activity) {
                            detachPillFrom(activity);
                        }

                        @Override
                        public void onActivityStopped(Activity activity) {}

                        @Override
                        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

                        @Override
                        public void onActivityDestroyed(Activity activity) {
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
        volatile int done = 0;
        volatile int ok = 0;
        volatile boolean finished = false;
        long lastNotifyMs = 0L;

        Session(Context appCtx, String modeLabel, int total, int notifId) {
            this.appCtx = appCtx;
            this.modeLabel = modeLabel;
            this.total = total;
            this.notifId = notifId;
        }

        void step(int doneCount, int okCount) {
            this.done = doneCount;
            this.ok = okCount;
            long now = System.currentTimeMillis();
            if (doneCount == 0 || doneCount >= total || now - lastNotifyMs >= 250L) {
                lastNotifyMs = now;
                notifyProgress(appCtx, notifId, modeLabel, doneCount, okCount, total);
            }
            refreshPillOnMain();
        }

        void finish(int okCount, int liveOkCount) {
            if (this.finished) return;
            this.finished = true;
            this.done = total;
            this.ok = okCount;

            final String finalMsg = liveOkCount > 0
                    ? ("保存完成 " + okCount + "/" + total + " 张（含 " + liveOkCount + " 实况）")
                    : ("保存完成 " + okCount + "/" + total + " 张");
            final String notifMsg = liveOkCount > 0
                    ? ("保存成功 " + okCount + "/" + total + " 张（含 " + liveOkCount + " 张实况，" + modeLabel + "）")
                    : ("保存成功 " + okCount + "/" + total + " 张（" + modeLabel + "）");

            notifyFinished(appCtx, notifId, notifMsg);

            synchronized (STATE_LOCK) {
                ACTIVE_SESSIONS.remove(this);
                if (ACTIVE_SESSIONS.isEmpty()) {
                    if (sAutoHideTask != null) {
                        MAIN.removeCallbacks(sAutoHideTask);
                        sAutoHideTask = null;
                    }
                    sShowingFinal = true;
                    sFinalSuccess = okCount > 0;
                    sFinalText = finalMsg;
                    sPillHiddenByUser = false;
                    final Runnable hideTask = new Runnable() {
                        @Override
                        public void run() {
                            synchronized (STATE_LOCK) {
                                if (!ACTIVE_SESSIONS.isEmpty()) return;
                                sShowingFinal = false;
                                sAutoHideTask = null;
                            }
                            Activity cur = getCurrentActivityOr(null);
                            if (cur != null) detachPillFrom(cur);
                        }
                    };
                    sAutoHideTask = hideTask;
                    MAIN.postDelayed(hideTask, 2600L);
                }
            }
            refreshPillOnMain();
        }
    }

    static Session start(Activity act, String modeLabel, int total) {
        ensureLifecycleHook(act);
        Context appCtx = act.getApplicationContext();
        if (appCtx == null) appCtx = act;
        int notifId = NOTIF_BASE_ID + (NOTIF_SEQ.incrementAndGet() & 0x7FFF);
        Session s = new Session(appCtx, modeLabel, total, notifId);
        synchronized (STATE_LOCK) {
            if (sAutoHideTask != null) {
                MAIN.removeCallbacks(sAutoHideTask);
                sAutoHideTask = null;
            }
            sShowingFinal = false;
            sPillHiddenByUser = false;
            ACTIVE_SESSIONS.add(s);
        }
        s.lastNotifyMs = System.currentTimeMillis();
        notifyProgress(appCtx, notifId, modeLabel, 0, 0, total);
        refreshPillOnMain();
        return s;
    }

    // ---------- 迷你悬浮窗 ----------

    private static void refreshPillOnMain() {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                final boolean inProgress;
                final boolean success;
                final String text;
                final boolean hidden;
                synchronized (STATE_LOCK) {
                    hidden = sPillHiddenByUser;
                    if (!ACTIVE_SESSIONS.isEmpty()) {
                        inProgress = true;
                        success = true;
                        int sumTotal = 0;
                        int sumDone = 0;
                        int sumOk = 0;
                        for (Session s : ACTIVE_SESSIONS) {
                            sumTotal += s.total;
                            sumDone += s.done;
                            sumOk += s.ok;
                        }
                        if (sumDone == 0) {
                            text = "后台保存中 0/" + sumTotal + " 张";
                        } else if (sumOk == sumDone) {
                            text = "保存成功 " + sumOk + "/" + sumTotal + " 张";
                        } else {
                            text = "保存成功 " + sumOk + "/" + sumTotal + " 张（失败 " + (sumDone - sumOk) + "）";
                        }
                    } else if (sShowingFinal) {
                        inProgress = false;
                        success = sFinalSuccess;
                        text = sFinalText;
                    } else {
                        Activity cur = getCurrentActivityOr(null);
                        if (cur != null) detachPillFrom(cur);
                        return;
                    }
                }
                Activity cur = getCurrentActivityOr(null);
                if (cur == null) return;
                if (hidden) {
                    detachPillFrom(cur);
                    return;
                }
                attachOrUpdatePill(cur, inProgress, success, text);
            }
        });
    }

    private static void attachOrUpdatePill(final Activity act, boolean inProgress,
                                           boolean success, String text) {
        if (!isAlive(act)) return;
        try {
            ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
            if (content == null) return;
            View existing = content.findViewById(PILL_ID);
            LinearLayout pill;
            ProgressBar pb;
            TextView iconTv;
            TextView labelTv;
            if (existing instanceof LinearLayout && ((LinearLayout) existing).getChildCount() >= 3) {
                pill = (LinearLayout) existing;
                pb = (ProgressBar) pill.getChildAt(0);
                iconTv = (TextView) pill.getChildAt(1);
                labelTv = (TextView) pill.getChildAt(2);
            } else {
                if (existing != null) content.removeView(existing);
                pill = new LinearLayout(act);
                pill.setId(PILL_ID);
                pill.setOrientation(LinearLayout.HORIZONTAL);
                pill.setGravity(Gravity.CENTER_VERTICAL);
                pill.setPadding(dp(act, 14), dp(act, 8), dp(act, 14), dp(act, 8));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xE61F1F1F);
                bg.setCornerRadius(dp(act, 20));
                bg.setStroke(Math.max(1, dp(act, 0.5f)), 0x26FFFFFF);
                pill.setBackground(bg);
                if (Build.VERSION.SDK_INT >= 21) {
                    pill.setElevation(dp(act, 6));
                }
                pill.setClickable(true);
                pill.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        synchronized (STATE_LOCK) {
                            sPillHiddenByUser = true;
                        }
                        detachPillFrom(act);
                    }
                });

                pb = new ProgressBar(act);
                pb.setIndeterminate(true);
                if (Build.VERSION.SDK_INT >= 21) {
                    pb.setIndeterminateTintList(ColorStateList.valueOf(BatchImagePicker.COLOR_XHS_RED));
                }
                LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(dp(act, 16), dp(act, 16));
                pbLp.rightMargin = dp(act, 8);
                pill.addView(pb, pbLp);

                iconTv = new TextView(act);
                iconTv.setTextSize(13f);
                iconTv.setTypeface(null, Typeface.BOLD);
                LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                iconLp.rightMargin = dp(act, 6);
                pill.addView(iconTv, iconLp);

                labelTv = new TextView(act);
                labelTv.setTextSize(13f);
                labelTv.setTypeface(null, Typeface.BOLD);
                labelTv.setTextColor(Color.WHITE);
                labelTv.setSingleLine(true);
                pill.addView(labelTv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                lp.topMargin = statusBarH(act) + dp(act, 10);
                content.addView(pill, lp);
            }

            pb.setVisibility(inProgress ? View.VISIBLE : View.GONE);
            if (inProgress) {
                iconTv.setVisibility(View.GONE);
            } else {
                iconTv.setVisibility(View.VISIBLE);
                iconTv.setText(success ? "✓" : "✕");
                iconTv.setTextColor(success ? 0xFF34C759 : 0xFFFF453A);
            }
            labelTv.setText(text);
            pill.bringToFront();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "attachOrUpdatePill err: " + t);
        }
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
                    if (existing != null) content.removeView(existing);
                } catch (Throwable ignored) {}
            }
        });
    }

    // ---------- 通知栏进度条 ----------

    private static boolean canPostNotification(Context appCtx) {
        if (appCtx == null) return false;
        try {
            NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            if (Build.VERSION.SDK_INT >= 24 && !nm.areNotificationsEnabled()) return false;
            if (Build.VERSION.SDK_INT >= 33) {
                if (appCtx.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != PackageManager.PERMISSION_GRANTED) {
                    return false;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void ensureChannel(NotificationManager nm) {
        if (sChannelCreated || Build.VERSION.SDK_INT < 26) return;
        try {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("显示 SaveFix 后台批量保存图片与实况照片的进度");
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            sChannelCreated = true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ensureChannel err: " + t);
        }
    }

    private static void notifyProgress(Context appCtx, int notifId, String modeLabel,
                                       int done, int ok, int total) {
        if (!canPostNotification(appCtx)) return;
        try {
            NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            ensureChannel(nm);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(appCtx, CHANNEL_ID)
                    : new Notification.Builder(appCtx);
            String body = done == 0
                    ? ("准备保存 0/" + total + " 张")
                    : (ok == done
                        ? ("保存成功 " + ok + "/" + total + " 张")
                        : ("保存成功 " + ok + "/" + total + " 张（已处理 " + done + "/" + total + "）"));
            b.setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(modeLabel + " 后台保存中")
                    .setContentText(body)
                    .setSubText(done + "/" + total)
                    .setProgress(total, done, false)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(false);
            nm.notify(notifId, b.build());
        } catch (Throwable t) {
            XposedBridge.log(TAG + "notifyProgress err: " + t);
        }
    }

    private static void notifyFinished(Context appCtx, int notifId, String finalMsg) {
        if (!canPostNotification(appCtx)) return;
        try {
            NotificationManager nm = (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            ensureChannel(nm);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(appCtx, CHANNEL_ID)
                    : new Notification.Builder(appCtx);
            b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("批量保存完成")
                    .setContentText(finalMsg)
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true);
            try {
                Intent view = new Intent(Intent.ACTION_VIEW);
                view.setType("image/*");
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

    private static int statusBarH(Context ctx) {
        try {
            int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) return ctx.getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) {}
        return dp(ctx, 28);
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
