package com.chekayo.xhssavefix;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 更新提示(参照 FeishuKit/com.chekayo.feishuantirecall 的 UpdateBanner + 设置注入):
 *
 * 1) 打开小红书时:hook 主页 IndexActivityV2.onResume,一次进程内异步拉 version.json
 *    (jsDelivr/fastly/ghproxy/raw 镜像链),远端 versionCode > 本地 时在
 *    android.R.id.content 顶部插一条横幅——点击去下载,✕ 记住忽略该版本。
 * 2) 设置页入口:hook SettingActivityV2.onCreate,右下角加一枚悬浮「SaveFix」药丸,
 *    点开模块面板(当前版本/最新版本/changelog/去下载/忽略此版本)。
 *
 * 本地版本号优先读自身 PackageInfo(com.chekayo.xhssavefix),受 Android 11+ 包可见性或
 * 隐藏应用列表拦截时回退到编译期常量;忽略版本持久化在宿主 filesDir 下的小文件
 * (模块以宿主 uid 运行,直接可写)。
 */
public final class UpdatePrompt {

    private static final String TAG = "[xhs-savefix] ";
    private static final String SELF_PKG = "com.chekayo.xhssavefix";
    private static final String MAIN_ACTIVITY = "com.xingin.xhs.index.v2.IndexActivityV2";
    private static final String SETTING_ACTIVITY = "com.xingin.matrix.setting.SettingActivityV2";
    private static final int BANNER_ID = 0x7ACC0002;
    private static final int PILL_ID = 0x7ACC0003;
    private static final long CHECK_INTERVAL_MS = 2L * 3600 * 1000; // 2h 内复用内存结果并在页面重建时补挂横幅
    private static final long RETRY_INTERVAL_MS = 10L * 60 * 1000;  // 全镜像失败时至少隔 10min 再自动重试

    /** 与 AndroidManifest versionName/versionCode 同步(PackageInfo 不可见时的回退基准) */
    static final String MODULE_VERSION = "1.3.1";
    static final int MODULE_VERSION_CODE = 9;

    static final String SAVE_MODE_RAW = "raw";
    static final String SAVE_MODE_COMPRESSED = "compressed";
    static final String SAVE_MODE_ASK = "ask";

    private static final int MODE_RAW_ID = 0x7ACC0011;
    private static final int MODE_COMPRESSED_ID = 0x7ACC0012;
    private static final int MODE_ASK_ID = 0x7ACC0013;

    static String getSaveMode(android.content.Context ctx) {
        if (ctx == null) return SAVE_MODE_ASK;
        try {
            File f = new File(ctx.getFilesDir(), "xhs_savefix_save_mode.txt");
            if (!f.exists()) return SAVE_MODE_ASK;
            byte[] b = new byte[32];
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            int n = fis.read(b);
            fis.close();
            if (n <= 0) return SAVE_MODE_ASK;
            String val = new String(b, 0, n, "UTF-8").trim().toLowerCase();
            if (SAVE_MODE_RAW.equals(val)) return SAVE_MODE_RAW;
            if (SAVE_MODE_COMPRESSED.equals(val)) return SAVE_MODE_COMPRESSED;
            return SAVE_MODE_ASK;
        } catch (Throwable t) {
            return SAVE_MODE_ASK;
        }
    }

    static void setSaveMode(android.content.Context ctx, String mode) {
        if (ctx == null) return;
        String norm = SAVE_MODE_ASK;
        if (SAVE_MODE_RAW.equalsIgnoreCase(mode)) norm = SAVE_MODE_RAW;
        else if (SAVE_MODE_COMPRESSED.equalsIgnoreCase(mode)) norm = SAVE_MODE_COMPRESSED;
        try {
            File f = new File(ctx.getFilesDir(), "xhs_savefix_save_mode.txt");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            fos.write(norm.getBytes("UTF-8"));
            fos.close();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "persist save mode failed: " + t);
        }
    }

    /** 开源地址与官方电报群(面板里露出) */
    private static final String REPO_URL = "https://github.com/haikow/xhs-savefix";
    private static final String REPO_URL_LSPREPO = "https://github.com/Xposed-Modules-Repo/com.chekayo.xhssavefix";
    private static final String TG_GROUP_URL = "https://t.me/xhssavefix";

    /** version.json 镜像链：优先实时源(ghproxy/raw 无 24h 分支缓存)，再回退 fastly/cdn jsDelivr */
    private static final String[] MIRRORS = {
            "https://ghproxy.net/https://raw.githubusercontent.com/haikow/xhs-savefix/main/version.json",
            "https://gh-proxy.com/raw.githubusercontent.com/haikow/xhs-savefix/main/version.json",
            "https://raw.githubusercontent.com/haikow/xhs-savefix/main/version.json",
            "https://fastly.jsdelivr.net/gh/haikow/xhs-savefix@main/version.json",
            "https://cdn.jsdelivr.net/gh/haikow/xhs-savefix@main/version.json",
    };

    private static volatile boolean installed = false;
    private static volatile boolean checkingNow = false;
    private static volatile String latestJson = null;   // 最近一次拉到的 version.json 原文
    private static volatile long lastCheckAt = 0L;
    private static volatile long lastAttemptAt = 0L;

    public static void install(de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam lpparam) {
        if (installed) return;
        installed = true;
        final de.robv.android.xposed.XC_MethodHook onResumeHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    // 每次主页 onResume 都走缓存友好的 runCheck：
                    // 1) 若冷启动后宿主重建了 content 视图导致横幅被清，立即零网络开销补挂横幅；
                    // 2) 若进程常驻后台超过 2h，自动重新拉取新版通知。
                    runCheck((Activity) param.thisObject, null, false, true, null);
                } catch (Throwable ignored) {
                }
            }
        };
        try {
            XposedHelpers.findAndHookMethod(MAIN_ACTIVITY, lpparam.classLoader, "onResume", onResumeHook);
            XposedBridge.log(TAG + "UpdatePrompt: " + MAIN_ACTIVITY + ".onResume 已 hook");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "UpdatePrompt hook MainActivity failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(SETTING_ACTIVITY, lpparam.classLoader, "onCreate",
                    android.os.Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                addSettingsPill((Activity) param.thisObject);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "settings pill failed: " + t);
                            }
                        }
                    });
            XposedBridge.log(TAG + "UpdatePrompt: " + SETTING_ACTIVITY + ".onCreate 已 hook");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "UpdatePrompt hook SettingActivity failed: " + t);
        }
    }

    // ---------- 检查 ----------

    private static final class Result {
        final int versionCode;
        final String versionName;
        final String changelog;
        final String downloadUrl;
        final java.util.List<String> downloads;

        Result(int vc, String vn, String cl, String du, java.util.List<String> dls) {
            versionCode = vc;
            versionName = vn;
            changelog = cl;
            downloadUrl = du;
            downloads = dls;
        }
    }

    private static Result parse(String json) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            String du = "";
            java.util.List<String> dls = new java.util.ArrayList<String>();
            org.json.JSONArray da = o.optJSONArray("downloads");
            if (da != null) {
                for (int i = 0; i < da.length(); i++) {
                    String item = da.optString(i, "").trim();
                    if (!item.isEmpty() && !dls.contains(item)) dls.add(item);
                }
            }
            if (!dls.isEmpty()) du = dls.get(0);
            if (du.isEmpty()) {
                du = o.optString("download", "").trim();
                if (!du.isEmpty()) dls.add(du);
            }
            return new Result(o.optInt("versionCode", 0), o.optString("versionName", ""),
                    o.optString("changelog", ""), du, dls);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String fetch(boolean sampleMultiple) {
        String bestJson = null;
        int bestVc = -1;
        int okSamples = 0;
        long minuteBucket = System.currentTimeMillis() / 60000L;
        for (String base : MIRRORS) {
            HttpURLConnection c = null;
            try {
                String u = base.contains("jsdelivr.net") ? base : (base + "?_t=" + minuteBucket);
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setUseCaches(false);
                c.setConnectTimeout(4500);
                c.setReadTimeout(7000);
                c.setRequestProperty("User-Agent", "xhs-savefix");
                c.setRequestProperty("Cache-Control", "no-cache");
                c.setRequestProperty("Pragma", "no-cache");
                if (c.getResponseCode() != 200) {
                    continue;
                }
                InputStream is = c.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
                is.close();
                String text = new String(bo.toByteArray(), "UTF-8");
                Result parsed = parse(text);
                if (parsed == null || parsed.versionCode <= 0) continue;
                okSamples++;
                if (parsed.versionCode > bestVc) {
                    bestVc = parsed.versionCode;
                    bestJson = text;
                }
                // 自动检查命中首个有效实时源即止；手动强刷多采样 1 个镜像取最高 versionCode 防单点缓存滞后
                if (!sampleMultiple || okSamples >= 2) {
                    break;
                }
            } catch (Throwable ignore) {
                // 换下一个镜像
            } finally {
                if (c != null) {
                    try { c.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
        return bestJson;
    }

    /** 后台检查更新。force=true 忽略缓存强拉;banner=true 有新版时弹主页横幅;cb 在 UI 线程回调结果(可能 null=失败)。 */
    private interface CheckCallback {
        void onResult(Result r);
    }

    private static void runCheck(final Activity act, final TextView tv, final boolean force,
                                 final boolean banner, final CheckCallback cb) {
        long now = System.currentTimeMillis();
        if (!force) {
            if (latestJson != null && now - lastCheckAt < CHECK_INTERVAL_MS) {
                deliver(act, tv, parse(latestJson), banner, cb);
                return;
            }
            if (checkingNow || (lastAttemptAt > 0 && now - lastAttemptAt < RETRY_INTERVAL_MS)) {
                if (latestJson != null) deliver(act, tv, parse(latestJson), banner, cb);
                return;
            }
        }
        checkingNow = true;
        lastAttemptAt = now;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String json = null;
                try {
                    json = fetch(force);
                    if (json != null) {
                        latestJson = json;
                        lastCheckAt = System.currentTimeMillis();
                    }
                } finally {
                    checkingNow = false;
                }
                final Result r = json == null ? (latestJson == null ? null : parse(latestJson)) : parse(json);
                if (act != null) {
                    act.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            deliver(act, tv, r, banner, cb);
                        }
                    });
                }
            }
        }, "xhs-savefix-upd").start();
    }

    private static final class LocalVersion {
        final int versionCode;
        final String versionName;

        LocalVersion(int vc, String vn) {
            versionCode = vc;
            versionName = vn;
        }
    }

    @SuppressWarnings("deprecation")
    private static LocalVersion localVersion(Activity act) {
        if (act != null) {
            try {
                android.content.pm.PackageInfo pi =
                        act.getPackageManager().getPackageInfo(SELF_PKG, 0);
                if (pi != null) {
                    int vc = android.os.Build.VERSION.SDK_INT >= 28
                            ? (int) pi.getLongVersionCode()
                            : pi.versionCode;
                    String vn = pi.versionName;
                    if (vc > 0 && vn != null && !vn.isEmpty()) {
                        return new LocalVersion(vc, vn);
                    }
                }
            } catch (Throwable ignored) {
                // Android 11+ 包可见性限制或隐藏应用列表拦截时回退到编译期常量
            }
        }
        return new LocalVersion(MODULE_VERSION_CODE, MODULE_VERSION);
    }

    private static void deliver(Activity act, TextView tv, Result r, boolean banner, CheckCallback cb) {
        LocalVersion local = localVersion(act);
        if (tv != null) tv.setText(describe(r, act, local));
        if (r != null && banner && r.versionCode > local.versionCode
                && act != null && r.versionCode != dismissed(act)) {
            showBanner(act, r, local);
        }
        if (cb != null) cb.onResult(r);
    }

    private static String describe(Result r, Activity act, LocalVersion local) {
        if (r == null) return "检查失败:所有镜像都不可达,稍后再试";
        if (r.versionCode <= local.versionCode) return "已是最新版本 v" + local.versionName;
        StringBuilder sb = new StringBuilder("发现新版本 v").append(r.versionName)
                .append("（当前 v").append(local.versionName).append("）");
        if (r.changelog != null && !r.changelog.isEmpty()) sb.append("\n\n").append(r.changelog);
        if (act != null && r.versionCode == dismissed(act)) sb.append("\n\n（你已选择忽略此版本）");
        return sb.toString();
    }

    // ---------- 主页横幅 ----------

    private static void showBanner(final Activity act, final Result r, final LocalVersion local) {
        try {
            final ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
            if (content == null) return;
            View existing = content.findViewById(BANNER_ID);
            if (existing != null) {
                existing.bringToFront();
                return;
            }

            final LinearLayout bar = new LinearLayout(act);
            bar.setId(BANNER_ID);
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setBackgroundColor(0xFFFF2442); // 小红书红
            bar.setPadding(dp(act, 14), statusBarH(act) + dp(act, 8), dp(act, 10), dp(act, 8));
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                bar.setElevation(dp(act, 16));
            }
            bar.setClickable(true);

            TextView tv = new TextView(act);
            tv.setText("🔄 XHS SaveFix 有新版 v" + r.versionName
                    + "（当前 v" + local.versionName + "）· 点击更新");
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(14f);
            bar.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView close = new TextView(act);
            close.setText("✕");
            close.setTextColor(0xFFFFE1E6);
            close.setTextSize(16f);
            close.setPadding(dp(act, 14), 0, dp(act, 6), 0);
            bar.addView(close, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            bar.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openDownloadChoice(act, r);
                }
            });
            close.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    setDismissed(act, r.versionCode);
                    ViewGroup barV = (ViewGroup) v.getParent();
                    ViewGroup parent = barV != null ? (ViewGroup) barV.getParent() : null;
                    if (parent != null) parent.removeView(barV);
                }
            });

            content.addView(bar, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
            bar.bringToFront();
            // 冷启动时宿主可能稍后重建/插入顶栏视图，延迟复核确保横幅不被覆盖或清空
            content.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (act.isFinishing() || r.versionCode == dismissed(act)) return;
                        ViewGroup curContent = (ViewGroup) act.findViewById(android.R.id.content);
                        if (curContent == null) return;
                        View curBar = curContent.findViewById(BANNER_ID);
                        if (curBar == null) {
                            showBanner(act, r, local);
                        } else {
                            curBar.bringToFront();
                        }
                    } catch (Throwable ignored) {}
                }
            }, 1200L);
            XposedBridge.log(TAG + "更新横幅已展示: v" + r.versionName);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "show banner failed: " + t);
        }
    }

    private static void openDownloadChoice(final Activity act, final Result r) {
        if (r == null) return;
        if (r.downloads == null || r.downloads.size() <= 1 || act == null || act.isFinishing()) {
            openUrl(act, r.downloadUrl);
            return;
        }
        final java.util.List<String> urls = r.downloads;
        String[] labels = new String[urls.size()];
        for (int i = 0; i < urls.size(); i++) {
            String u = urls.get(i);
            if (u.contains("ghproxy") || u.contains("gh-proxy")) {
                labels[i] = "🚀 国内加速直链 (ghproxy · 推荐)";
            } else if (u.contains("fastly.jsdelivr.net")) {
                labels[i] = "⚡ 国内 CDN 镜像 (Fastly jsDelivr)";
            } else if (u.contains("cdn.jsdelivr.net")) {
                labels[i] = "🌐 jsDelivr 主镜像 (cdn.jsdelivr.net)";
            } else if (u.contains("t.me/")) {
                labels[i] = "🍠 Telegram 官方群 (红🍠种地 · 置顶直下)";
            } else if (u.contains("Xposed-Modules-Repo")) {
                labels[i] = "📦 LSPosed 模块仓库 Release 页";
            } else {
                labels[i] = "🐙 GitHub 官方 Release 页";
            }
        }
        String title = "下载 XHS SaveFix v" + r.versionName;
        new AlertDialog.Builder(act)
                .setTitle(title)
                .setItems(labels, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        if (which >= 0 && which < urls.size()) {
                            openUrl(act, urls.get(which));
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- 设置页入口 ----------

    private static void addSettingsPill(final Activity act) {
        try {
            ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
            if (content == null || content.findViewById(PILL_ID) != null) return;

            TextView pill = new TextView(act);
            pill.setId(PILL_ID);
            pill.setText("SaveFix ⚙");
            pill.setTextColor(Color.WHITE);
            pill.setTextSize(12f);
            pill.setTypeface(null, Typeface.BOLD);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(act, 14), dp(act, 8), dp(act, 14), dp(act, 8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xCCFF2442);
            bg.setCornerRadius(dp(act, 20));
            pill.setBackground(bg);
            pill.setElevation(dp(act, 4));
            pill.setClickable(true);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.BOTTOM | Gravity.END;
            lp.rightMargin = dp(act, 16);
            lp.bottomMargin = dp(act, 40);
            pill.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showPanel(act);
                }
            });
            content.addView(pill, lp);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "add pill failed: " + t);
        }
    }

    private static void showPanel(final Activity act) {
        final LocalVersion local = localVersion(act);
        final TextView tv = new TextView(act);
        tv.setTextSize(14f);
        tv.setLineSpacing(dp(act, 2), 1f);
        tv.setPadding(dp(act, 20), dp(act, 8), dp(act, 20), dp(act, 4));

        // 动作行:检查更新 | GitHub 开源 | 去下载(有新版才显示) | 忽略此版本(有新版才显示)
        final LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        row.setPadding(dp(act, 12), dp(act, 6), dp(act, 12), dp(act, 4));

        final TextView dlBtn = chip(act, "去下载");
        final TextView ignBtn = chip(act, "忽略此版本");
        dlBtn.setVisibility(View.GONE);
        ignBtn.setVisibility(View.GONE);

        TextView checkBtn = chip(act, "检查更新");
        checkBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final LocalVersion cur = localVersion(act);
                tv.setText("当前 v" + cur.versionName + "\n正在检查更新…");
                runCheck(act, tv, true, false, new CheckCallback() {
                    @Override
                    public void onResult(Result r) {
                        boolean isNew = r != null && r.versionCode > cur.versionCode;
                        dlBtn.setVisibility(isNew ? View.VISIBLE : View.GONE);
                        ignBtn.setVisibility(isNew ? View.VISIBLE : View.GONE);
                    }
                });
            }
        });
        TextView ghBtn = chip(act, "GitHub");
        ghBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openUrl(act, REPO_URL);
            }
        });
        TextView tgBtn = chip(act, "Telegram 群");
        tgBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openUrl(act, TG_GROUP_URL);
            }
        });
        dlBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Result r = latestJson == null ? null : parse(latestJson);
                if (r != null) openDownloadChoice(act, r);
            }
        });
        ignBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Result r = latestJson == null ? null : parse(latestJson);
                if (r != null) setDismissed(act, r.versionCode);
                dlBtn.setVisibility(View.GONE);
                ignBtn.setVisibility(View.GONE);
            }
        });
        row.addView(checkBtn, chipLp(act));
        row.addView(ghBtn, chipLp(act));
        row.addView(tgBtn, chipLp(act));
        row.addView(dlBtn, chipLp(act));
        row.addView(ignBtn, chipLp(act));

        final LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);

        // 图片保存模式选择器(运行时立即生效,无需重启)
        LinearLayout modeBox = new LinearLayout(act);
        modeBox.setOrientation(LinearLayout.VERTICAL);
        modeBox.setPadding(dp(act, 20), dp(act, 14), dp(act, 20), dp(act, 8));

        TextView modeTitle = new TextView(act);
        modeTitle.setText("图片保存模式（立即生效，无需重启）");
        modeTitle.setTextSize(14f);
        modeTitle.setTypeface(null, Typeface.BOLD);
        modeBox.addView(modeTitle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.RadioGroup rg = new android.widget.RadioGroup(act);
        rg.setOrientation(android.widget.RadioGroup.VERTICAL);
        rg.setPadding(0, dp(act, 6), 0, 0);

        android.widget.RadioButton rbAsk = new android.widget.RadioButton(act);
        rbAsk.setId(MODE_ASK_ID);
        rbAsk.setText("每次下载时选择清晰度（弹窗询问）");
        rbAsk.setTextSize(13.5f);
        rg.addView(rbAsk);

        android.widget.RadioButton rbRaw = new android.widget.RadioButton(act);
        rbRaw.setId(MODE_RAW_ID);
        rbRaw.setText("默认 CDN 原图直下（无二次压缩）");
        rbRaw.setTextSize(13.5f);
        rg.addView(rbRaw);

        android.widget.RadioButton rbCmp = new android.widget.RadioButton(act);
        rbCmp.setId(MODE_COMPRESSED_ID);
        rbCmp.setText("默认小红书原生保存（压缩 JPG，无水印）");
        rbCmp.setTextSize(13.5f);
        rg.addView(rbCmp);

        String curMode = getSaveMode(act);
        if (SAVE_MODE_RAW.equals(curMode)) {
            rg.check(MODE_RAW_ID);
        } else if (SAVE_MODE_COMPRESSED.equals(curMode)) {
            rg.check(MODE_COMPRESSED_ID);
        } else {
            rg.check(MODE_ASK_ID);
        }
        rg.setOnCheckedChangeListener(new android.widget.RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.RadioGroup group, int checkedId) {
                String mode;
                String msg;
                if (checkedId == MODE_RAW_ID) {
                    mode = SAVE_MODE_RAW;
                    msg = "已切换：默认 CDN 原图直下";
                } else if (checkedId == MODE_COMPRESSED_ID) {
                    mode = SAVE_MODE_COMPRESSED;
                    msg = "已切换：默认小红书原生保存（压缩 JPG）";
                } else {
                    mode = SAVE_MODE_ASK;
                    msg = "已切换：每次下载时弹窗选择清晰度";
                }
                setSaveMode(act, mode);
                android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show();
            }
        });
        modeBox.addView(rg, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(modeBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(act);
        divider.setBackgroundColor(0x22000000);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(act, 1)));
        divLp.leftMargin = dp(act, 20);
        divLp.rightMargin = dp(act, 20);
        divLp.topMargin = dp(act, 4);
        divLp.bottomMargin = dp(act, 6);
        box.addView(divider, divLp);

        box.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(act)
                .setTitle("XHS SaveFix v" + local.versionName)
                .setView(new ScrollViewWrap(act, box))
                .setNegativeButton("关闭", null)
                .show();

        runCheck(act, tv, false, false, new CheckCallback() {
            @Override
            public void onResult(Result r) {
                boolean isNew = r != null && r.versionCode > local.versionCode;
                dlBtn.setVisibility(isNew ? View.VISIBLE : View.GONE);
                ignBtn.setVisibility(isNew ? View.VISIBLE : View.GONE);
            }
        });
    }

    /** 面板小按钮(圆角 chip) */
    private static TextView chip(Activity act, String text) {
        TextView c = new TextView(act);
        c.setText(text);
        c.setTextSize(13f);
        c.setTextColor(Color.WHITE);
        c.setPadding(dp(act, 14), dp(act, 7), dp(act, 14), dp(act, 7));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFF2442);
        bg.setCornerRadius(dp(act, 16));
        c.setBackground(bg);
        c.setClickable(true);
        return c;
    }

    private static LinearLayout.LayoutParams chipLp(Activity act) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(act, 8);
        return lp;
    }

    /** ScrollView 包一层,防止 changelog 过长 + AlertDialog 触摸失效问题 */
    private static final class ScrollViewWrap extends android.widget.ScrollView {
        ScrollViewWrap(Activity a, View child) {
            super(a);
            addView(child, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        @Override
        public boolean onTouchEvent(android.view.MotionEvent ev) {
            requestDisallowInterceptTouchEvent(true);
            return super.onTouchEvent(ev);
        }
    }

    // ---------- 忽略版本持久化 / 工具 ----------

    private static File ignoreFile(Activity act) {
        return new File(act.getFilesDir(), "xhs_savefix_ignore.txt");
    }

    private static int dismissed(Activity act) {
        try {
            byte[] b = new byte[32];
            java.io.FileInputStream fis = new java.io.FileInputStream(ignoreFile(act));
            int n = fis.read(b);
            fis.close();
            return n <= 0 ? 0 : Integer.parseInt(new String(b, 0, n).trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void setDismissed(Activity act, int vc) {
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(ignoreFile(act));
            fos.write(String.valueOf(vc).getBytes("UTF-8"));
            fos.close();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "persist dismissed failed: " + t);
        }
    }

    private static void openUrl(android.content.Context ctx, String url) {
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(url));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "open url failed: " + url);
        }
    }

    private static int dp(Activity a, float v) {
        return (int) (v * a.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static int statusBarH(Activity a) {
        int id = a.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? a.getResources().getDimensionPixelSize(id) : dp(a, 24);
    }
}
