package com.chekayo.xhssavefix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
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
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 更新提示与原生设置入口：
 *
 * 1) 打开小红书时:hook 主页 IndexActivityV2.onResume,一次进程内异步拉 version.json
 *    (jsDelivr/fastly/ghproxy/raw 镜像链),远端 versionCode > 本地 时在
 *    android.R.id.content 顶部插一条横幅——点击去下载,✕ 记住忽略该版本。
 * 2) 设置页入口:通过未混淆的 SettingItemDiff 与 MultiTypeAdapter 将「XHS SaveFix」
 *    作为独立圆角卡片插入小红书原生设置页顶部，并复用宿主深色/浅色模式与点击效果；
 *    仅当未来宿主大改设置页架构导致原生注入未命中时才回退到右上角悬浮入口。
 * 3) 模块设置面板与下载源选择均采用小红书原生风格的底部抽屉卡片 UI。
 */
public final class UpdatePrompt {

    private static final String TAG = "[xhs-savefix] ";
    private static final String SELF_PKG = "com.chekayo.xhssavefix";
    private static final String MAIN_ACTIVITY = "com.xingin.xhs.index.v2.IndexActivityV2";
    private static final String SETTING_ACTIVITY = "com.xingin.matrix.setting.SettingActivityV2";
    private static final String SETTING_DIFF_CLASS = "com.xingin.redview.setting.SettingItemDiff";
    private static final String MULTITYPE_ADAPTER_CLASS = "com.drakeet.multitype.MultiTypeAdapter";
    private static final String ENTRY_TITLE = "XHS SaveFix";
    private static final int BANNER_ID = 0x7ACC0002;
    private static final int PILL_ID = 0x7ACC0003;
    private static final int TAG_SAVEFIX_ROW = 0x7ACC0021;
    private static final int TAG_ORIG_BOTTOM_MARGIN = 0x7ACC0022;
    private static final long CHECK_INTERVAL_MS = 2L * 3600 * 1000; // 2h 内复用内存结果并在页面重建时补挂横幅
    private static final long RETRY_INTERVAL_MS = 10L * 60 * 1000;  // 全镜像失败时至少隔 10min 再自动重试

    /** 与 AndroidManifest versionName/versionCode 同步(PackageInfo 不可见时的回退基准) */
    static final String MODULE_VERSION = "1.4.3";
    static final int MODULE_VERSION_CODE = 13;

    static final String SAVE_MODE_RAW = "raw";
    static final String SAVE_MODE_COMPRESSED = "compressed";
    static final String SAVE_MODE_ASK = "ask";

    private static final String[] MAIN_SETTING_MARKERS = {
            "账号与安全", "通用设置", "隐私设置", "关于小红书", "通知设置",
            "Account", "General", "Privacy", "About"
    };

    private static final String CONFIG_MISSING = new String("");
    private static final String CONFIG_READ_ERROR = new String("");

    private static String readConfigFileFromDir(File dir, String fileName, int maxBytes) {
        if (dir == null || !dir.isDirectory() || !dir.canRead()) return CONFIG_READ_ERROR;
        java.io.FileInputStream fis = null;
        try {
            File f = new File(dir, fileName);
            if (!f.exists()) return CONFIG_MISSING;
            byte[] b = new byte[maxBytes];
            fis = new java.io.FileInputStream(f);
            int n = fis.read(b);
            return n <= 0 ? "" : new String(b, 0, n, "UTF-8").trim();
        } catch (Throwable ignored) {
            return CONFIG_READ_ERROR;
        } finally {
            if (fis != null) {
                try { fis.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static String readConfigFile(Context ctx, String fileName, int maxBytes) {
        if (ctx == null) return CONFIG_READ_ERROR;
        File dir = ctx.getFilesDir();
        if (dir == null) return CONFIG_READ_ERROR;
        return readConfigFileFromDir(dir, fileName, maxBytes);
    }

    private static void preloadFromAppInfo(de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            if (lpparam == null) return;
            android.content.pm.ApplicationInfo appInfo =
                    (android.content.pm.ApplicationInfo) XposedHelpers.getObjectField(lpparam, "appInfo");
            if (appInfo == null || appInfo.dataDir == null || appInfo.dataDir.isEmpty()) {
                return;
            }
            File filesDir = new File(appInfo.dataDir, "files");
            if (sSaveMode == null) {
                String raw = readConfigFileFromDir(filesDir, "xhs_savefix_save_mode.txt", 32);
                if (raw != CONFIG_READ_ERROR) {
                    String mode = SAVE_MODE_ASK;
                    if (raw != CONFIG_MISSING && !raw.isEmpty()) {
                        String val = raw.toLowerCase();
                        if (SAVE_MODE_RAW.equals(val)) mode = SAVE_MODE_RAW;
                        else if (SAVE_MODE_COMPRESSED.equals(val)) mode = SAVE_MODE_COMPRESSED;
                    }
                    sSaveMode = mode;
                }
            }
            if (sRemoveWatermarkEnabled == null) {
                String raw = readConfigFileFromDir(filesDir, "xhs_savefix_remove_watermark.txt", 16);
                if (raw != CONFIG_READ_ERROR) {
                    sRemoveWatermarkEnabled = Boolean.valueOf(parseDefaultTrueFlag(raw));
                }
            }
            if (sSkipDuplicateEnabled == null) {
                String raw = readConfigFileFromDir(filesDir, "xhs_savefix_skip_duplicate.txt", 16);
                if (raw != CONFIG_READ_ERROR) {
                    sSkipDuplicateEnabled = Boolean.valueOf("1".equals(raw) || "true".equalsIgnoreCase(raw));
                }
            }
            if (sDisabledBadgeEnabled == null) {
                String raw = readConfigFileFromDir(filesDir, "xhs_savefix_disabled_badge.txt", 16);
                if (raw != CONFIG_READ_ERROR) {
                    sDisabledBadgeEnabled = Boolean.valueOf("1".equals(raw) || "true".equalsIgnoreCase(raw));
                }
            }
            if (sLivePhotoMode == null) {
                String raw = readConfigFileFromDir(filesDir, "xhs_savefix_live_mode.txt", 32);
                if (raw != CONFIG_READ_ERROR) {
                    String mode = LIVE_MODE_MUX;
                    if (raw != CONFIG_MISSING && !raw.isEmpty()) {
                        String val = raw.toLowerCase();
                        if (LIVE_MODE_IMAGE.equals(val)) mode = LIVE_MODE_IMAGE;
                        else if (LIVE_MODE_VIDEO.equals(val)) mode = LIVE_MODE_VIDEO;
                        else if (LIVE_MODE_BOTH.equals(val)) mode = LIVE_MODE_BOTH;
                    }
                    sLivePhotoMode = mode;
                }
            }
            if (sPreferH265Video == null) {
                String raw = readConfigFileFromDir(filesDir, "xhs_savefix_prefer_h265.txt", 16);
                if (raw != CONFIG_READ_ERROR) {
                    sPreferH265Video = Boolean.valueOf(parseDefaultTrueFlag(raw));
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void writeFileAtomic(File target, String content, String logLabel) {
        if (target == null || content == null) return;
        byte[] data;
        try {
            data = content.getBytes("UTF-8");
        } catch (Throwable t) {
            return;
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            try { parent.mkdirs(); } catch (Throwable ignored) {}
        }
        File tmp = new File(parent, target.getName() + ".tmp");
        java.io.FileOutputStream fos = null;
        boolean tmpOk = false;
        try {
            fos = new java.io.FileOutputStream(tmp);
            fos.write(data);
            fos.flush();
            tmpOk = true;
        } catch (Throwable ignored) {
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
        }
        if (tmpOk && tmp.renameTo(target)) {
            return;
        }
        try { tmp.delete(); } catch (Throwable ignored) {}
        java.io.FileOutputStream direct = null;
        try {
            direct = new java.io.FileOutputStream(target);
            direct.write(data);
            direct.flush();
        } catch (Throwable t) {
            XposedBridge.log(TAG + logLabel + ": " + t);
        } finally {
            if (direct != null) {
                try { direct.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void writeConfigFile(Context ctx, String fileName, String content, String logLabel) {
        if (ctx == null) return;
        File dir = ctx.getFilesDir();
        if (dir == null) return;
        writeFileAtomic(new File(dir, fileName), content, logLabel);
    }

    private static boolean parseDefaultTrueFlag(String raw) {
        if (raw == CONFIG_MISSING || raw == CONFIG_READ_ERROR || raw.isEmpty()) return true;
        if ("0".equals(raw) || "false".equalsIgnoreCase(raw)) return false;
        return true;
    }

    private static volatile String sSaveMode = null;

    static String getSaveMode(Context ctx) {
        String cached = sSaveMode;
        if (cached != null) return cached;
        if (ctx == null) return SAVE_MODE_ASK;
        String raw = readConfigFile(ctx, "xhs_savefix_save_mode.txt", 32);
        String mode = SAVE_MODE_ASK;
        if (raw != CONFIG_MISSING && raw != CONFIG_READ_ERROR && !raw.isEmpty()) {
            String val = raw.toLowerCase();
            if (SAVE_MODE_RAW.equals(val)) mode = SAVE_MODE_RAW;
            else if (SAVE_MODE_COMPRESSED.equals(val)) mode = SAVE_MODE_COMPRESSED;
        }
        if (raw != CONFIG_READ_ERROR) {
            sSaveMode = mode;
        }
        return mode;
    }

    static void setSaveMode(Context ctx, String mode) {
        String norm = SAVE_MODE_ASK;
        if (SAVE_MODE_RAW.equalsIgnoreCase(mode)) norm = SAVE_MODE_RAW;
        else if (SAVE_MODE_COMPRESSED.equalsIgnoreCase(mode)) norm = SAVE_MODE_COMPRESSED;
        sSaveMode = norm;
        writeConfigFile(ctx, "xhs_savefix_save_mode.txt", norm, "persist save mode failed");
    }

    private static String modeShortLabel(Context ctx) {
        String m = getSaveMode(ctx);
        if (SAVE_MODE_RAW.equals(m)) return "CDN直下";
        if (SAVE_MODE_COMPRESSED.equals(m)) return "原生压缩";
        return "每次询问";
    }

    private static volatile Boolean sRemoveWatermarkEnabled = null;

    static boolean isRemoveWatermarkEnabled(Context ctx) {
        Boolean cached = sRemoveWatermarkEnabled;
        if (cached != null) return cached.booleanValue();
        if (ctx == null) return true;
        String raw = readConfigFile(ctx, "xhs_savefix_remove_watermark.txt", 16);
        boolean val = parseDefaultTrueFlag(raw);
        if (raw != CONFIG_READ_ERROR) {
            sRemoveWatermarkEnabled = Boolean.valueOf(val);
        }
        return val;
    }

    static boolean isRemoveWatermarkEnabledCached() {
        Boolean cached = sRemoveWatermarkEnabled;
        return cached == null ? true : cached.booleanValue();
    }

    static void setRemoveWatermarkEnabled(Context ctx, boolean enabled) {
        sRemoveWatermarkEnabled = Boolean.valueOf(enabled);
        writeConfigFile(ctx, "xhs_savefix_remove_watermark.txt", enabled ? "1" : "0",
                "persist remove watermark failed");
    }

    private static volatile Boolean sSkipDuplicateEnabled = null;

    static boolean isSkipDuplicateEnabled(Context ctx) {
        Boolean cached = sSkipDuplicateEnabled;
        if (cached != null) return cached.booleanValue();
        if (ctx == null) return false;
        String raw = readConfigFile(ctx, "xhs_savefix_skip_duplicate.txt", 16);
        boolean val = "1".equals(raw) || "true".equalsIgnoreCase(raw);
        if (raw != CONFIG_READ_ERROR) {
            sSkipDuplicateEnabled = Boolean.valueOf(val);
        }
        return val;
    }

    static void setSkipDuplicateEnabled(Context ctx, boolean enabled) {
        sSkipDuplicateEnabled = Boolean.valueOf(enabled);
        writeConfigFile(ctx, "xhs_savefix_skip_duplicate.txt", enabled ? "1" : "0",
                "persist skip duplicate failed");
    }

    private static volatile Boolean sDisabledBadgeEnabled = null;

    static boolean isDisabledBadgeEnabled(Context ctx) {
        Boolean cached = sDisabledBadgeEnabled;
        if (cached != null) return cached.booleanValue();
        if (ctx == null) return false;
        String raw = readConfigFile(ctx, "xhs_savefix_disabled_badge.txt", 16);
        boolean val = "1".equals(raw) || "true".equalsIgnoreCase(raw);
        if (raw != CONFIG_READ_ERROR) {
            sDisabledBadgeEnabled = Boolean.valueOf(val);
        }
        return val;
    }

    static boolean isDisabledBadgeEnabledCached() {
        Boolean cached = sDisabledBadgeEnabled;
        return cached == null ? false : cached.booleanValue();
    }

    static void setDisabledBadgeEnabled(Context ctx, boolean enabled) {
        sDisabledBadgeEnabled = Boolean.valueOf(enabled);
        writeConfigFile(ctx, "xhs_savefix_disabled_badge.txt", enabled ? "1" : "0",
                "persist disabled badge failed");
        XhsSaveFix.refreshActiveDisabledBadges();
    }

    static final String LIVE_MODE_MUX = "mux";
    static final String LIVE_MODE_IMAGE = "image";
    static final String LIVE_MODE_VIDEO = "video";
    static final String LIVE_MODE_BOTH = "both";

    private static volatile String sLivePhotoMode = null;

    static String getLivePhotoMode(Context ctx) {
        String cached = sLivePhotoMode;
        if (cached != null) return cached;
        if (ctx == null) return LIVE_MODE_MUX;
        String raw = readConfigFile(ctx, "xhs_savefix_live_mode.txt", 32);
        String mode = LIVE_MODE_MUX;
        if (raw != CONFIG_MISSING && raw != CONFIG_READ_ERROR && !raw.isEmpty()) {
            String val = raw.toLowerCase();
            if (LIVE_MODE_IMAGE.equals(val)) mode = LIVE_MODE_IMAGE;
            else if (LIVE_MODE_VIDEO.equals(val)) mode = LIVE_MODE_VIDEO;
            else if (LIVE_MODE_BOTH.equals(val)) mode = LIVE_MODE_BOTH;
        }
        if (raw != CONFIG_READ_ERROR) {
            sLivePhotoMode = mode;
        }
        return mode;
    }

    static String getLivePhotoModeCached() {
        String cached = sLivePhotoMode;
        return cached == null ? LIVE_MODE_MUX : cached;
    }

    static void setLivePhotoMode(Context ctx, String mode) {
        String norm = LIVE_MODE_MUX;
        if (LIVE_MODE_IMAGE.equalsIgnoreCase(mode)) norm = LIVE_MODE_IMAGE;
        else if (LIVE_MODE_VIDEO.equalsIgnoreCase(mode)) norm = LIVE_MODE_VIDEO;
        else if (LIVE_MODE_BOTH.equalsIgnoreCase(mode)) norm = LIVE_MODE_BOTH;
        sLivePhotoMode = norm;
        writeConfigFile(ctx, "xhs_savefix_live_mode.txt", norm, "persist live photo mode failed");
    }

    static String liveModeShortLabel(Context ctx) {
        String m = getLivePhotoMode(ctx);
        if (LIVE_MODE_IMAGE.equals(m)) return "仅存原图";
        if (LIVE_MODE_VIDEO.equals(m)) return "仅存 MP4";
        if (LIVE_MODE_BOTH.equals(m)) return "图 + 视频";
        return "合成实况";
    }

    private static volatile Boolean sPreferH265Video = null;

    static boolean isPreferH265VideoEnabled(Context ctx) {
        Boolean cached = sPreferH265Video;
        if (cached != null) return cached.booleanValue();
        if (ctx == null) return true;
        String raw = readConfigFile(ctx, "xhs_savefix_prefer_h265.txt", 16);
        boolean val = parseDefaultTrueFlag(raw);
        if (raw != CONFIG_READ_ERROR) {
            sPreferH265Video = Boolean.valueOf(val);
        }
        return val;
    }

    static boolean isPreferH265VideoEnabledCached() {
        Boolean cached = sPreferH265Video;
        return cached == null ? true : cached.booleanValue();
    }

    static void setPreferH265VideoEnabled(Context ctx, boolean enabled) {
        sPreferH265Video = Boolean.valueOf(enabled);
        writeConfigFile(ctx, "xhs_savefix_prefer_h265.txt", enabled ? "1" : "0",
                "persist prefer h265 failed");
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

    // 原生设置页注入运行时缓存（零硬编码混淆类名）
    private static volatile WeakReference<Activity> sSettingAct = null;
    private static volatile boolean sNativeInjected = false;
    private static volatile WeakReference<Object> sInjectedBean = null;
    private static volatile WeakReference<Object> sSettingAdapter = null;
    private static volatile int sSettingAdapterPos = -1;

    private static volatile Class<?> sBeanClass = null;
    private static volatile Constructor<?> sBeanCtor = null;
    private static volatile String[] sBeanFieldNames = null;
    private static volatile Field sLeftTextField = null;
    private static volatile Field sRightTextField = null;
    private static volatile Field sRightTextColorField = null;
    private static volatile Field sLeftIconResField = null;
    private static volatile Object sTypeTextTextArrow = null;
    private static volatile Field sAdapterItemsField = null;
    private static volatile boolean sAdapterItemsSearched = false;

    public static void install(de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam lpparam) {
        if (installed) return;
        installed = true;
        preloadFromAppInfo(lpparam);
        final ClassLoader cl = lpparam.classLoader;

        try {
            XposedHelpers.findAndHookMethod(MAIN_ACTIVITY, cl, "onCreate",
                    android.os.Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Activity act = (Activity) param.thisObject;
                                BatchSaveProgress.trackActivity(act);
                                isRemoveWatermarkEnabled(act);
                                isDisabledBadgeEnabled(act);
                                isSkipDuplicateEnabled(act);
                                getLivePhotoMode(act);
                                isPreferH265VideoEnabled(act);
                            } catch (Throwable ignored) {}
                        }
                    });
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.findAndHookMethod(MAIN_ACTIVITY, cl, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity act = (Activity) param.thisObject;
                        BatchSaveProgress.trackActivity(act);
                        isRemoveWatermarkEnabled(act);
                        isDisabledBadgeEnabled(act);
                        isSkipDuplicateEnabled(act);
                        getLivePhotoMode(act);
                        isPreferH265VideoEnabled(act);
                        runCheck(act, false, true, null);
                    } catch (Throwable ignored) {}
                }
            });
            XposedBridge.log(TAG + "UpdatePrompt: " + MAIN_ACTIVITY + ".onResume 已 hook");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "UpdatePrompt hook MainActivity failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(SETTING_ACTIVITY, cl, "onCreate",
                    android.os.Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Activity act = (Activity) param.thisObject;
                            isRemoveWatermarkEnabled(act);
                            isDisabledBadgeEnabled(act);
                            isSkipDuplicateEnabled(act);
                            getSaveMode(act);
                            getLivePhotoMode(act);
                            isPreferH265VideoEnabled(act);
                            sSettingAct = new WeakReference<>(act);
                            sNativeInjected = false;
                            sInjectedBean = null;
                            sSettingAdapter = null;
                            sSettingAdapterPos = -1;
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            final Activity act = (Activity) param.thisObject;
                            sSettingAct = new WeakReference<>(act);
                            try {
                                ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
                                if (content != null) {
                                    content.postDelayed(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (act.isFinishing()) return;
                                            if (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed()) return;
                                            if (!sNativeInjected && getSettingActivity() == act) {
                                                XposedBridge.log(TAG + "native SettingItemDiff not hit, using fallback pill");
                                                addSettingsPill(act);
                                            }
                                        }
                                    }, 800L);
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + "settings fallback schedule err: " + t);
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod("android.app.Activity", cl, "onDestroy", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof Activity) {
                        XhsSaveFix.onHostActivityDestroyed((Activity) param.thisObject);
                    }
                    if (getSettingActivity() == param.thisObject) {
                        sSettingAct = null;
                        sNativeInjected = false;
                        sInjectedBean = null;
                        sSettingAdapter = null;
                        sSettingAdapterPos = -1;
                    }
                }
            });
            XposedBridge.log(TAG + "UpdatePrompt: " + SETTING_ACTIVITY + " lifecycle 已 hook");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "UpdatePrompt hook SettingActivity failed: " + t);
        }

        // 原生设置列表注入：hook 未混淆的 SettingItemDiff(List oldList, List newList)
        try {
            Class<?> diffCls = XposedHelpers.findClass(SETTING_DIFF_CLASS, cl);
            int ctorHooked = 0;
            XC_MethodHook diffHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        maybeInjectNativeSettingRow(param.args);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + "SettingItemDiff inject err: " + t);
                    }
                }
            };
            for (Constructor<?> c : diffCls.getDeclaredConstructors()) {
                XposedBridge.hookMethod(c, diffHook);
                ctorHooked++;
            }
            XposedBridge.log(TAG + "UpdatePrompt: " + SETTING_DIFF_CLASS + " ctors hooked=" + ctorHooked);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "UpdatePrompt hook SettingItemDiff failed: " + t);
        }

        // 原生设置条目点击拦截：hook 未混淆的 MultiTypeAdapter.onBindViewHolder
        try {
            Class<?> adapterCls = XposedHelpers.findClass(MULTITYPE_ADAPTER_CLASS, cl);
            XposedBridge.hookAllMethods(adapterCls, "onBindViewHolder", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        maybeBindSaveFixRowClick(param.thisObject, param.args);
                    } catch (Throwable ignored) {}
                }
            });
            XposedBridge.log(TAG + "UpdatePrompt: " + MULTITYPE_ADAPTER_CLASS + ".onBindViewHolder 已 hook");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "UpdatePrompt hook MultiTypeAdapter failed: " + t);
        }
    }

    private static Activity getSettingActivity() {
        WeakReference<Activity> ref = sSettingAct;
        return ref == null ? null : ref.get();
    }

    private static String settingRowRightText(Activity act) {
        if (latestJson != null && act != null) {
            Result r = parse(latestJson);
            LocalVersion local = localVersion(act);
            if (r != null && r.versionCode > local.versionCode && r.versionCode != dismissed(act)) {
                return "有新版 v" + r.versionName;
            }
        }
        return modeShortLabel(act);
    }

    private static boolean isMainSettingList(List<?> list) {
        for (Object item : list) {
            if (item == null) continue;
            String ts = item.toString();
            if (ts == null || !ts.startsWith("SettingNewBean(")) continue;
            for (String marker : MAIN_SETTING_MARKERS) {
                if (ts.contains("leftText=" + marker)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean ensureBeanMeta(Object sample) {
        if (sBeanClass == sample.getClass() && sBeanCtor != null && sLeftTextField != null && sRightTextField != null) {
            return true;
        }
        try {
            Class<?> cls = sample.getClass();
            String ts = sample.toString();
            if (ts == null || !ts.startsWith("SettingNewBean(") || !ts.endsWith(")")) {
                XposedBridge.log(TAG + "ensureBeanMeta bad toString: " + ts);
                return false;
            }
            String inner = ts.substring("SettingNewBean(".length(), ts.length() - 1);
            List<String> names = new ArrayList<>();
            int idx = 0;
            int len = inner.length();
            while (idx < len) {
                int eq = inner.indexOf('=', idx);
                if (eq <= idx) break;
                String name = inner.substring(idx, eq).trim();
                int pos = eq + 1;
                int depthParen = 0;
                int depthBracket = 0;
                int depthBrace = 0;
                int nextComma = -1;
                while (pos < len) {
                    char ch = inner.charAt(pos);
                    if (ch == '(') depthParen++;
                    else if (ch == ')' && depthParen > 0) depthParen--;
                    else if (ch == '[') depthBracket++;
                    else if (ch == ']' && depthBracket > 0) depthBracket--;
                    else if (ch == '{') depthBrace++;
                    else if (ch == '}' && depthBrace > 0) depthBrace--;
                    else if (ch == ',' && depthParen == 0 && depthBracket == 0 && depthBrace == 0
                            && pos + 1 < len && inner.charAt(pos + 1) == ' ') {
                        int lookEq = inner.indexOf('=', pos + 2);
                        if (lookEq > pos + 2) {
                            String candidate = inner.substring(pos + 2, lookEq).trim();
                            if (candidate.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                                nextComma = pos;
                                break;
                            }
                        }
                    }
                    pos++;
                }
                names.add(name);
                if (nextComma < 0) break;
                idx = nextComma + 2;
            }
            if (names.size() < 8) {
                XposedBridge.log(TAG + "ensureBeanMeta too few names=" + names.size());
                return false;
            }

            // 查找与字段数量匹配的完整主构造函数
            Constructor<?> bestCtor = null;
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                if (c.getParameterTypes().length == names.size()) {
                    bestCtor = c;
                    break;
                }
            }
            if (bestCtor == null) {
                StringBuilder sb = new StringBuilder();
                for (Constructor<?> c : cls.getDeclaredConstructors()) {
                    sb.append(c.getParameterTypes().length).append(',');
                }
                XposedBridge.log(TAG + "ensureBeanMeta no ctor match names=" + names.size() + " ctors=" + sb + " names=" + names);
                return false;
            }
            bestCtor.setAccessible(true);

            // 按非静态字段声明顺序映射 leftText / rightText / rightTextColor / type
            List<Field> instanceFields = new ArrayList<>();
            for (Field f : cls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    instanceFields.add(f);
                }
            }
            int leftIdx = names.indexOf("leftText");
            int rightIdx = names.indexOf("rightText");
            int rightColorIdx = names.indexOf("rightTextColor");
            int leftIconIdx = names.indexOf("leftIconRes");
            int typeIdx = names.indexOf("type");
            if (leftIdx < 0 || rightIdx < 0 || typeIdx < 0) {
                XposedBridge.log(TAG + "ensureBeanMeta missing idx left=" + leftIdx + " right=" + rightIdx + " type=" + typeIdx);
                return false;
            }

            // 按字段类型验证匹配（Kotlin 数据类与 toString 顺序一致）
            Field leftF = findMatchingField(cls, instanceFields, leftIdx, sample, "leftText");
            Field rightF = findMatchingField(cls, instanceFields, rightIdx, sample, "rightText");
            Field rightColorF = rightColorIdx >= 0 && rightColorIdx < instanceFields.size()
                    && instanceFields.get(rightColorIdx).getType() == int.class
                    ? instanceFields.get(rightColorIdx) : null;
            Field leftIconF = leftIconIdx >= 0 && leftIconIdx < instanceFields.size()
                    && (instanceFields.get(leftIconIdx).getType() == int.class
                        || instanceFields.get(leftIconIdx).getType() == Integer.class)
                    ? instanceFields.get(leftIconIdx) : null;

            Class<?> typeCls = bestCtor.getParameterTypes()[typeIdx];
            Object typeVal = null;
            if (typeCls.isEnum()) {
                Object[] constants = typeCls.getEnumConstants();
                if (constants != null) {
                    for (Object ec : constants) {
                        if ("TEXT_TEXT_ARROW".equals(String.valueOf(ec))) {
                            typeVal = ec;
                            break;
                        }
                    }
                    if (typeVal == null) {
                        for (Object ec : constants) {
                            if ("TEXT_ARROW".equals(String.valueOf(ec))) {
                                typeVal = ec;
                                break;
                            }
                        }
                    }
                }
            }
            if (leftF == null || rightF == null || typeVal == null) {
                XposedBridge.log(TAG + "ensureBeanMeta null meta leftF=" + leftF + " rightF=" + rightF
                        + " typeVal=" + typeVal + " typeCls=" + typeCls.getName()
                        + " isEnum=" + typeCls.isEnum() + " typeIdx=" + typeIdx);
                return false;
            }

            sBeanClass = cls;
            sBeanCtor = bestCtor;
            sBeanFieldNames = names.toArray(new String[0]);
            sLeftTextField = leftF;
            sRightTextField = rightF;
            sRightTextColorField = rightColorF;
            sLeftIconResField = leftIconF;
            sTypeTextTextArrow = typeVal;
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "ensureBeanMeta err: " + t);
            return false;
        }
    }

    private static Field findMatchingField(Class<?> cls, List<Field> instanceFields,
                                           int toStringIdx, Object sample, String label) {
        if (toStringIdx >= 0 && toStringIdx < instanceFields.size()) {
            Field f = instanceFields.get(toStringIdx);
            if (f.getType() == String.class) return f;
        }
        // Fallback: 从 toString 解析目标值反查唯一 String 字段
        String ts = sample.toString();
        String key = label + "=";
        int start = ts.indexOf(key);
        if (start >= 0) {
            start += key.length();
            int end = ts.indexOf(", ", start);
            String val = end >= 0 ? ts.substring(start, end) : ts.substring(start, ts.length() - 1);
            if (!val.isEmpty()) {
                for (Field f : instanceFields) {
                    if (f.getType() != String.class) continue;
                    try {
                        if (val.equals(f.get(sample))) return f;
                    } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private static Object createSaveFixSettingBean(Activity act, Object sample) {
        if (!ensureBeanMeta(sample)) return null;
        try {
            Class<?>[] paramTypes = sBeanCtor.getParameterTypes();
            String[] names = sBeanFieldNames;
            Object[] ctorArgs = new Object[paramTypes.length];
            int sampleRightColor = 0;
            if (sRightTextColorField != null) {
                try {
                    sampleRightColor = sRightTextColorField.getInt(sample);
                } catch (Throwable ignored) {}
            }
            int sampleLeftIconRes = readLeftIconRes(sample);
            for (int i = 0; i < paramTypes.length; i++) {
                String n = i < names.length ? names[i] : "";
                Class<?> t = paramTypes[i];
                if ("leftText".equals(n)) {
                    ctorArgs[i] = ENTRY_TITLE;
                } else if ("rightText".equals(n)) {
                    ctorArgs[i] = settingRowRightText(act);
                } else if ("rightTextColor".equals(n) && t == int.class) {
                    ctorArgs[i] = Integer.valueOf(sampleRightColor);
                } else if ("leftIconRes".equals(n) && (t == int.class || t == Integer.class)) {
                    ctorArgs[i] = Integer.valueOf(sampleLeftIconRes);
                } else if ("isTopRadius".equals(n) && t == boolean.class) {
                    ctorArgs[i] = Boolean.TRUE;
                } else if ("isBottomRadius".equals(n) && t == boolean.class) {
                    ctorArgs[i] = Boolean.TRUE;
                } else if ("type".equals(n)) {
                    ctorArgs[i] = sTypeTextTextArrow;
                } else if (t == String.class) {
                    ctorArgs[i] = "";
                } else if (t == int.class) {
                    ctorArgs[i] = Integer.valueOf(0);
                } else if (t == boolean.class) {
                    ctorArgs[i] = Boolean.FALSE;
                } else if (t == long.class) {
                    ctorArgs[i] = Long.valueOf(0L);
                } else {
                    ctorArgs[i] = null;
                }
            }
            return sBeanCtor.newInstance(ctorArgs);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "createSaveFixSettingBean err: " + t);
            return null;
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void maybeInjectNativeSettingRow(Object[] args) {
        Activity act = getSettingActivity();
        if (act == null) return;
        if (args == null || args.length < 2 || !(args[1] instanceof List)) {
            XposedBridge.log(TAG + "SettingItemDiff called with unexpected args len="
                    + (args == null ? -1 : args.length));
            return;
        }
        List newList = (List) args[1];
        if (newList.isEmpty()) {
            XposedBridge.log(TAG + "SettingItemDiff newList empty");
            return;
        }

        Object sample = null;
        Object sampleWithIcon = null;
        for (int i = 0; i < newList.size(); i++) {
            Object item = newList.get(i);
            if (item == null) continue;
            if (isSaveFixSettingBean(item)) {
                try {
                    if (sRightTextField != null) {
                        sRightTextField.set(item, settingRowRightText(act));
                    }
                } catch (Throwable ignored) {}
                sInjectedBean = new WeakReference<>(item);
                sNativeInjected = true;
                removeSettingsPill(act);
                return;
            }
            String ts = item.toString();
            if (ts != null && ts.startsWith("SettingNewBean(")) {
                if (sample == null) sample = item;
                if (sampleWithIcon == null && parseLeftIconResFromToString(ts) != 0) {
                    sampleWithIcon = item;
                }
            }
        }
        if (sampleWithIcon != null) sample = sampleWithIcon;
        if (sample == null) return;
        if (!isMainSettingList(newList)) return;

        Object bean = createSaveFixSettingBean(act, sample);
        if (bean == null) {
            XposedBridge.log(TAG + "SettingItemDiff createSaveFixSettingBean returned null");
            return;
        }
        newList.add(0, bean);
        sInjectedBean = new WeakReference<>(bean);
        sNativeInjected = true;
        removeSettingsPill(act);
        XposedBridge.log(TAG + "native SettingNewBean injected at top of SettingActivityV2");
    }

    private static boolean isSaveFixSettingBean(Object item) {
        if (item == null) return false;
        WeakReference<Object> ref = sInjectedBean;
        if (ref != null && ref.get() == item) return true;
        if (sLeftTextField != null && sBeanClass == item.getClass()) {
            try {
                return ENTRY_TITLE.equals(sLeftTextField.get(item));
            } catch (Throwable ignored) {}
        }
        if (sBeanClass != null && item.getClass() != sBeanClass) return false;
        String ts = item.toString();
        return ts != null && ts.startsWith("SettingNewBean(") && ts.contains("leftText=" + ENTRY_TITLE + ",");
    }

    private static List<?> getAdapterItems(Object adapter) {
        if (adapter == null) return null;
        if (!sAdapterItemsSearched) {
            sAdapterItemsSearched = true;
            try {
                for (Field f : adapter.getClass().getDeclaredFields()) {
                    if (List.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        sAdapterItemsField = f;
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (sAdapterItemsField != null) {
            try {
                Object v = sAdapterItemsField.get(adapter);
                if (v instanceof List) return (List<?>) v;
            } catch (Throwable ignored) {}
        }
        try {
            Method m = adapter.getClass().getMethod("getItems");
            Object v = m.invoke(adapter);
            if (v instanceof List) return (List<?>) v;
        } catch (Throwable ignored) {}
        return null;
    }

    private static void maybeBindSaveFixRowClick(Object adapter, Object[] args) {
        final Activity act = getSettingActivity();
        if (act == null || !sNativeInjected || args == null || args.length < 2) return;
        if (!(args[1] instanceof Integer)) return;
        int pos = ((Integer) args[1]).intValue();
        List<?> items = getAdapterItems(adapter);
        if (items == null || pos < 0 || pos >= items.size()) return;
        Object item = items.get(pos);
        Object holder = args[0];
        if (holder == null) return;
        final View itemView;
        try {
            Object v = XposedHelpers.getObjectField(holder, "itemView");
            if (!(v instanceof View)) return;
            itemView = (View) v;
        } catch (Throwable ignored) {
            return;
        }

        if (!isSaveFixSettingBean(item)) {
            if (Boolean.TRUE.equals(itemView.getTag(TAG_SAVEFIX_ROW))) {
                itemView.setTag(TAG_SAVEFIX_ROW, null);
                Object origMargin = itemView.getTag(TAG_ORIG_BOTTOM_MARGIN);
                if (origMargin instanceof Integer
                        && itemView.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) itemView.getLayoutParams();
                    lp.bottomMargin = ((Integer) origMargin).intValue();
                    itemView.setLayoutParams(lp);
                }
                itemView.setTag(TAG_ORIG_BOTTOM_MARGIN, null);
            }
            return;
        }

        if (itemView.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) itemView.getLayoutParams();
            if (itemView.getTag(TAG_ORIG_BOTTOM_MARGIN) == null) {
                itemView.setTag(TAG_ORIG_BOTTOM_MARGIN, Integer.valueOf(lp.bottomMargin));
            }
            int gap = dp(act, 12);
            if (lp.bottomMargin != gap) {
                lp.bottomMargin = gap;
                itemView.setLayoutParams(lp);
            }
        }

        sSettingAdapter = new WeakReference<>(adapter);
        sSettingAdapterPos = pos;
        itemView.setTag(TAG_SAVEFIX_ROW, Boolean.TRUE);
        final View.OnClickListener clickListener = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!Boolean.TRUE.equals(v.getTag(TAG_SAVEFIX_ROW))) return;
                Activity cur = getSettingActivity();
                if (cur != null && !cur.isFinishing()) {
                    showPanel(cur);
                }
            }
        };
        itemView.setClickable(true);
        itemView.setOnClickListener(clickListener);
        applySaveFixRowIcon(itemView);
        itemView.post(new Runnable() {
            @Override
            public void run() {
                if (Boolean.TRUE.equals(itemView.getTag(TAG_SAVEFIX_ROW))) {
                    itemView.setClickable(true);
                    itemView.setOnClickListener(clickListener);
                    applySaveFixRowIcon(itemView);
                }
            }
        });
    }

    private static int readLeftIconRes(Object sample) {
        if (sample == null) return 0;
        if (sLeftIconResField != null) {
            try {
                Object v = sLeftIconResField.get(sample);
                if (v instanceof Integer) {
                    int iv = ((Integer) v).intValue();
                    if (iv != 0) return iv;
                }
            } catch (Throwable ignored) {}
        }
        return parseLeftIconResFromToString(sample.toString());
    }

    private static int parseLeftIconResFromToString(String ts) {
        if (ts == null) return 0;
        String key = "leftIconRes=";
        int idx = ts.indexOf(key);
        if (idx < 0) return 0;
        idx += key.length();
        int end = idx;
        while (end < ts.length()) {
            char c = ts.charAt(end);
            if (c >= '0' && c <= '9') end++;
            else break;
        }
        if (end <= idx) return 0;
        try {
            return Integer.parseInt(ts.substring(idx, end));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static TextView findTitleTextView(View v) {
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null && ENTRY_TITLE.equals(cs.toString().trim())) {
                return (TextView) v;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView found = findTitleTextView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void applySaveFixRowIcon(View itemView) {
        if (itemView == null) return;
        try {
            TextView titleTv = findTitleTextView(itemView);
            if (titleTv == null) return;
            android.view.ViewParent p = titleTv.getParent();
            if (!(p instanceof ViewGroup)) return;
            ViewGroup row = (ViewGroup) p;
            int tvIdx = row.indexOfChild(titleTv);
            android.widget.ImageView iconView = null;
            for (int i = 0; i < row.getChildCount(); i++) {
                View c = row.getChildAt(i);
                if (c instanceof android.widget.ImageView) {
                    iconView = (android.widget.ImageView) c;
                    if (i < tvIdx) break;
                }
            }
            if (iconView == null) return;
            iconView.setVisibility(View.VISIBLE);
            iconView.clearColorFilter();
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                iconView.setImageTintList(null);
            }
            iconView.setImageDrawable(new SaveFixIconDrawable(titleTv.getCurrentTextColor()));
        } catch (Throwable ignored) {}
    }

    static android.graphics.drawable.Drawable createSaveFixIcon(int color) {
        return new SaveFixIconDrawable(color);
    }

    private static void showLiveModePickerDialog(final Activity act, final TextView rightLabel) {
        showLiveModePickerDialog(act, rightLabel, null);
    }

    static void showLiveModePickerDialog(final Activity act, final TextView rightLabel, final Runnable onChanged) {
        if (act == null || act.isFinishing()
                || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
            return;
        }
        int padH = dp(act, 16);
        LinearLayout root = BatchImagePicker.makeBottomSheetRoot(act, true);
        root.setPadding(padH, 0, padH, BatchImagePicker.navBarInset(act) + dp(act, 14));

        TextView titleTv = new TextView(act);
        titleTv.setText("实况照片导出格式");
        titleTv.setTextSize(16.5f);
        titleTv.setTypeface(null, Typeface.BOLD);
        titleTv.setTextColor(BatchImagePicker.colorTextPrimary(act));
        titleTv.setPadding(0, dp(act, 8), 0, dp(act, 4));
        root.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView descTv = new TextView(act);
        descTv.setText("适用于单张与批量实况照片保存（立即生效）");
        descTv.setTextSize(12.5f);
        descTv.setTextColor(BatchImagePicker.colorTextSecondary(act));
        descTv.setPadding(0, 0, 0, dp(act, 12));
        root.addView(descTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout card = makeGroupCard(act);
        final String[] keys = {LIVE_MODE_MUX, LIVE_MODE_IMAGE, LIVE_MODE_VIDEO, LIVE_MODE_BOTH};
        final String[] titles = {
                "合成实况照片（默认）",
                "仅存静态原图",
                "仅存无水印动态视频 MP4",
                "分别保存原图 + 视频 MP4"
        };
        final String[] subs = {
                "保留动态实况格式，优先使用厂商实况 SDK 合成",
                "只保存封面静态图片，节省存储空间",
                "均直下无水印原始动态视频流",
                "同时将无水印静态原图与 MP4 分别写入相册"
        };
        final String[] toasts = {
                "实况导出：合成实况照片",
                "实况导出：仅存静态原图",
                "实况导出：仅存无水印 MP4",
                "实况导出：分别保存原图 + MP4"
        };
        final String cur = getLivePhotoMode(act);
        final AlertDialog dialog = new AlertDialog.Builder(act).create();
        for (int i = 0; i < keys.length; i++) {
            final int idx = i;
            if (i > 0) card.addView(makeDivider(act));
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(act, 16), dp(act, 13), dp(act, 16), dp(act, 13));
            row.setBackground(BatchImagePicker.wrapRipple(act, null, false));
            row.setClickable(true);

            LinearLayout textCol = new LinearLayout(act);
            textCol.setOrientation(LinearLayout.VERTICAL);

            TextView t = new TextView(act);
            t.setText(titles[i]);
            t.setTextSize(15f);
            t.setTextColor(BatchImagePicker.colorTextPrimary(act));
            textCol.addView(t);

            TextView sub = new TextView(act);
            sub.setText(subs[i]);
            sub.setTextSize(12.5f);
            sub.setTextColor(BatchImagePicker.colorTextMuted(act));
            sub.setPadding(0, dp(act, 2), 0, 0);
            textCol.addView(sub);

            row.addView(textCol, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tick = new TextView(act);
            tick.setText("✓");
            tick.setTextSize(16f);
            tick.setTypeface(null, Typeface.BOLD);
            tick.setTextColor(BatchImagePicker.COLOR_XHS_RED);
            tick.setPadding(dp(act, 10), 0, 0, 0);
            tick.setVisibility(keys[i].equals(cur) ? View.VISIBLE : View.INVISIBLE);
            row.addView(tick, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    setLivePhotoMode(act, keys[idx]);
                    if (rightLabel != null) rightLabel.setText(liveModeShortLabel(act));
                    if (onChanged != null) onChanged.run();
                    dialog.dismiss();
                    Toast.makeText(act, toasts[idx], Toast.LENGTH_SHORT).show();
                }
            });
            card.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        root.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout cancelCard = BatchImagePicker.makeCancelCard(act, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = dp(act, 10);
        root.addView(cancelCard, cLp);

        dialog.setView(root, 0, 0, 0, 0);
        if (!isActivityAlive(act)) return;
        try {
            dialog.show();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "showLiveModePickerDialog show err: " + t);
            return;
        }
        BatchImagePicker.applyBottomSheetWindow(dialog, act);
        try {
            android.view.Window w = dialog.getWindow();
            if (w != null) {
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.45f;
                w.setAttributes(lp);
            }
        } catch (Throwable ignored) {}
    }

    private static final class SaveFixIconDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path arrowPath = new android.graphics.Path();
        private final android.graphics.Path trayPath = new android.graphics.Path();

        SaveFixIconDrawable(int color) {
            paint.setColor(color);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            float s = Math.min(w, h);
            if (s <= 0f) return;

            float ox = b.left + (w - s) * 0.5f;
            float oy = b.top + (h - s) * 0.5f;
            float cx = ox + s * 0.5f;
            paint.setStrokeWidth(Math.max(2f, s * 0.072f));

            // 垂直下载箭杆
            canvas.drawLine(cx, oy + s * 0.16f, cx, oy + s * 0.61f, paint);

            // 箭头
            arrowPath.reset();
            arrowPath.moveTo(cx - s * 0.17f, oy + s * 0.45f);
            arrowPath.lineTo(cx, oy + s * 0.62f);
            arrowPath.lineTo(cx + s * 0.17f, oy + s * 0.45f);
            canvas.drawPath(arrowPath, paint);

            // 底部圆角托盘
            float left = ox + s * 0.16f;
            float right = ox + s * 0.84f;
            float top = oy + s * 0.60f;
            float bottom = oy + s * 0.84f;
            float r = s * 0.10f;
            trayPath.reset();
            trayPath.moveTo(left, top);
            trayPath.lineTo(left, bottom - r);
            trayPath.quadTo(left, bottom, left + r, bottom);
            trayPath.lineTo(right - r, bottom);
            trayPath.quadTo(right, bottom, right, bottom - r);
            trayPath.lineTo(right, top);
            canvas.drawPath(trayPath, paint);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    private static void refreshInjectedRowText(Activity act) {
        Object bean = sInjectedBean == null ? null : sInjectedBean.get();
        if (bean != null && sRightTextField != null) {
            try {
                sRightTextField.set(bean, settingRowRightText(act));
            } catch (Throwable ignored) {}
        }
        Object adapter = sSettingAdapter == null ? null : sSettingAdapter.get();
        int pos = sSettingAdapterPos;
        if (adapter != null && pos >= 0) {
            try {
                XposedHelpers.callMethod(adapter, "notifyItemChanged", Integer.valueOf(pos));
            } catch (Throwable ignored) {}
        }
    }

    // ---------- 检查 ----------

    private static final class Result {
        final int versionCode;
        final String versionName;
        final String changelog;
        final String downloadUrl;
        final List<String> downloads;

        Result(int vc, String vn, String cl, String du, List<String> dls) {
            versionCode = vc;
            versionName = vn;
            changelog = cl;
            downloadUrl = du;
            downloads = dls;
        }
    }

    private static final int MAX_VERSION_JSON_BYTES = 64 * 1024;

    private static boolean isActivityAlive(Activity act) {
        return act != null && !act.isFinishing()
                && (android.os.Build.VERSION.SDK_INT < 17 || !act.isDestroyed());
    }

    private static boolean matchesAllowedPrefix(String u, String prefix) {
        if (prefix.endsWith("/")) {
            return u.startsWith(prefix);
        }
        if (u.equals(prefix)) return true;
        if (!u.startsWith(prefix)) return false;
        char next = u.charAt(prefix.length());
        return next == '/' || next == '?' || next == '#' || next == '@';
    }

    private static boolean isTrustedUpdateUrl(String u) {
        if (u == null) return false;
        String s = u.trim();
        if (!s.startsWith("https://")) return false;
        return matchesAllowedPrefix(s, REPO_URL)
                || matchesAllowedPrefix(s, "https://ghproxy.net/https://github.com/haikow/xhs-savefix/")
                || matchesAllowedPrefix(s, "https://github.com/Xposed-Modules-Repo/com.chekayo.xhssavefix")
                || matchesAllowedPrefix(s, "https://t.me/xhssavefix")
                || matchesAllowedPrefix(s, "https://raw.githubusercontent.com/haikow/xhs-savefix/")
                || matchesAllowedPrefix(s, "https://cdn.jsdelivr.net/gh/haikow/xhs-savefix")
                || matchesAllowedPrefix(s, "https://fastly.jsdelivr.net/gh/haikow/xhs-savefix")
                || matchesAllowedPrefix(s, "https://ghproxy.net/https://raw.githubusercontent.com/haikow/xhs-savefix/")
                || matchesAllowedPrefix(s, "https://gh-proxy.com/raw.githubusercontent.com/haikow/xhs-savefix/");
    }

    private static Result parse(String json) {
        try {
            org.json.JSONObject o = new org.json.JSONObject(json);
            String du = "";
            List<String> dls = new ArrayList<String>();
            org.json.JSONArray da = o.optJSONArray("downloads");
            if (da != null) {
                for (int i = 0; i < da.length(); i++) {
                    String item = da.optString(i, "").trim();
                    if (!item.isEmpty() && isTrustedUpdateUrl(item) && !dls.contains(item)) {
                        dls.add(item);
                    }
                }
            }
            if (!dls.isEmpty()) du = dls.get(0);
            if (du.isEmpty()) {
                String single = o.optString("download", "").trim();
                if (!single.isEmpty() && isTrustedUpdateUrl(single)) {
                    du = single;
                    dls.add(du);
                }
            }
            if (du.isEmpty()) {
                du = REPO_URL + "/releases/latest";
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
                InputStream is = null;
                byte[] bodyBytes = null;
                boolean tooLarge = false;
                try {
                    is = c.getInputStream();
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int totalRead = 0;
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        totalRead += n;
                        if (totalRead > MAX_VERSION_JSON_BYTES) {
                            tooLarge = true;
                            break;
                        }
                        bo.write(buf, 0, n);
                    }
                    if (!tooLarge) {
                        bodyBytes = bo.toByteArray();
                    }
                } finally {
                    if (is != null) {
                        try { is.close(); } catch (Throwable ignored) {}
                    }
                }
                if (tooLarge || bodyBytes == null) {
                    continue;
                }
                String text = new String(bodyBytes, "UTF-8");
                Result parsed = parse(text);
                if (parsed == null || parsed.versionCode <= 0) continue;
                okSamples++;
                if (parsed.versionCode > bestVc) {
                    bestVc = parsed.versionCode;
                    bestJson = text;
                }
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

    private interface CheckCallback {
        void onResult(Result r);
    }

    private static final List<CheckCallback> PENDING_CBS = new ArrayList<CheckCallback>();

    private static void runCheck(final Activity act, final boolean force,
                                 final boolean banner, final CheckCallback cb) {
        long now = System.currentTimeMillis();
        if (!force) {
            if (latestJson != null && now - lastCheckAt < CHECK_INTERVAL_MS) {
                deliver(act, parse(latestJson), banner, cb);
                return;
            }
            synchronized (PENDING_CBS) {
                if (checkingNow) {
                    if (cb != null) PENDING_CBS.add(cb);
                    return;
                }
                if (lastAttemptAt > 0 && now - lastAttemptAt < RETRY_INTERVAL_MS) {
                    if (latestJson != null) deliver(act, parse(latestJson), banner, cb);
                    else if (cb != null) cb.onResult(null);
                    return;
                }
                checkingNow = true;
                lastAttemptAt = now;
            }
        } else {
            synchronized (PENDING_CBS) {
                if (checkingNow) {
                    if (cb != null) PENDING_CBS.add(cb);
                    return;
                }
                checkingNow = true;
                lastAttemptAt = now;
            }
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                String json = null;
                Result parsed = null;
                final List<CheckCallback> waiters;
                try {
                    json = fetch(force);
                    if (json != null) {
                        latestJson = json;
                        lastCheckAt = System.currentTimeMillis();
                    }
                    parsed = json == null ? (force || latestJson == null ? null : parse(latestJson)) : parse(json);
                } catch (Throwable ignored) {
                } finally {
                    synchronized (PENDING_CBS) {
                        checkingNow = false;
                        waiters = new ArrayList<CheckCallback>(PENDING_CBS);
                        PENDING_CBS.clear();
                    }
                }
                final Result r = parsed;
                if (act != null) {
                    act.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            deliver(act, r, banner, cb);
                            for (int i = 0; i < waiters.size(); i++) {
                                try {
                                    waiters.get(i).onResult(r);
                                } catch (Throwable ignored) {}
                            }
                        }
                    });
                } else {
                    for (int i = 0; i < waiters.size(); i++) {
                        try {
                            waiters.get(i).onResult(r);
                        } catch (Throwable ignored) {}
                    }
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
            } catch (Throwable ignored) {}
        }
        return new LocalVersion(MODULE_VERSION_CODE, MODULE_VERSION);
    }

    private static void deliver(Activity act, Result r, boolean banner, CheckCallback cb) {
        LocalVersion local = localVersion(act);
        if (r != null && banner && r.versionCode > local.versionCode
                && act != null && !act.isFinishing()
                && !(android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())
                && r.versionCode != dismissed(act)) {
            showBanner(act, r, local);
        }
        if (cb != null) cb.onResult(r);
    }

    // ---------- 主页横幅 ----------

    private static void showBanner(final Activity act, final Result r, final LocalVersion local) {
        if (act == null || act.isFinishing()
                || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
            return;
        }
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
            bar.setBackgroundColor(BatchImagePicker.COLOR_XHS_RED);
            bar.setPadding(dp(act, 14), statusBarH(act) + dp(act, 8), dp(act, 10), dp(act, 8));
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                bar.setElevation(dp(act, 16));
            }
            bar.setClickable(true);

            TextView tv = new TextView(act);
            tv.setText("XHS SaveFix 有新版 v" + r.versionName
                    + "（当前 v" + local.versionName + "）· 点击更新");
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(14f);
            bar.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView close = new TextView(act);
            close.setText("✕");
            close.setTextColor(0xFFFFE1E6);
            close.setTextSize(16f);
            close.setPadding(dp(act, 14), dp(act, 8), dp(act, 8), dp(act, 8));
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
            content.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (act.isFinishing()
                                || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())
                                || r.versionCode == dismissed(act)) return;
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
        if (r == null || act == null) return;
        String fallbackUrl = (r.downloadUrl != null && !r.downloadUrl.isEmpty())
                ? r.downloadUrl : (REPO_URL + "/releases/latest");
        if (!isActivityAlive(act) || r.downloads == null || r.downloads.size() <= 1) {
            openUrl(act, fallbackUrl);
            return;
        }
        final List<String> urls = r.downloads;
        LinearLayout root = BatchImagePicker.makeBottomSheetRoot(act, true);
        int padH = dp(act, 16);
        root.setPadding(0, 0, 0, BatchImagePicker.navBarInset(act) + dp(act, 14));

        TextView header = new TextView(act);
        header.setText("选择下载源 · v" + r.versionName);
        header.setTextSize(16.5f);
        header.setTypeface(null, Typeface.BOLD);
        header.setTextColor(BatchImagePicker.colorTextPrimary(act));
        header.setGravity(Gravity.START);
        header.setPadding(padH, dp(act, 8), padH, dp(act, 12));
        root.addView(header);

        LinearLayout card = makeGroupCard(act);
        final AlertDialog dialog = new AlertDialog.Builder(act).create();
        dialog.setView(root, 0, 0, 0, 0);
        for (int i = 0; i < urls.size(); i++) {
            final String u = urls.get(i);
            String label;
            if (u.contains("ghproxy") || u.contains("gh-proxy")) {
                label = "国内加速直链（ghproxy · 推荐）";
            } else if (u.contains("fastly.jsdelivr.net")) {
                label = "国内 CDN 镜像（Fastly jsDelivr）";
            } else if (u.contains("cdn.jsdelivr.net")) {
                label = "jsDelivr 主镜像";
            } else if (u.contains("t.me/")) {
                label = "Telegram 官方群（置顶直下）";
            } else if (u.contains("Xposed-Modules-Repo")) {
                label = "LSPosed 模块仓库 Release 页";
            } else {
                label = "GitHub 官方 Release 页";
            }
            if (i > 0) card.addView(makeDivider(act));
            card.addView(makeArrowRow(act, label, "", false, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    openUrl(act, u);
                }
            }));
        }
        ScrollView scroll = new ScrollView(act);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.leftMargin = padH;
        cardLp.rightMargin = padH;
        LinearLayout cardWrap = new LinearLayout(act);
        cardWrap.setOrientation(LinearLayout.VERTICAL);
        cardWrap.addView(card, cardLp);
        scroll.addView(cardWrap, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout cancelCard = BatchImagePicker.makeCancelCard(act, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = dp(act, 10);
        cLp.leftMargin = padH;
        cLp.rightMargin = padH;
        root.addView(cancelCard, cLp);

        try {
            dialog.show();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "openDownloadChoice show err: " + t);
            openUrl(act, fallbackUrl);
            return;
        }
        BatchImagePicker.applyBottomSheetWindow(dialog, act);
        try {
            android.view.Window w = dialog.getWindow();
            if (w != null) {
                w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
                android.view.WindowManager.LayoutParams lp = w.getAttributes();
                lp.dimAmount = 0.45f;
                w.setAttributes(lp);
            }
        } catch (Throwable ignored) {}
    }

    // ---------- 兜底悬浮入口（仅原生注入未命中时启用） ----------

    private static void removeSettingsPill(final Activity act) {
        if (act == null) return;
        BatchSaveProgress.runOnMain(new Runnable() {
            @Override
            public void run() {
                try {
                    ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
                    if (content == null) return;
                    View pill = content.findViewById(PILL_ID);
                    if (pill != null) {
                        content.removeView(pill);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void addSettingsPill(final Activity act) {
        try {
            ViewGroup content = (ViewGroup) act.findViewById(android.R.id.content);
            if (content == null || content.findViewById(PILL_ID) != null) return;

            TextView pill = new TextView(act);
            pill.setId(PILL_ID);
            pill.setText("SaveFix");
            pill.setTextColor(BatchImagePicker.colorTextPrimary(act));
            pill.setTextSize(12.5f);
            pill.setTypeface(null, Typeface.BOLD);
            pill.setGravity(Gravity.CENTER);
            pill.setPadding(dp(act, 14), dp(act, 7), dp(act, 14), dp(act, 7));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(BatchImagePicker.colorSurface(act));
            bg.setStroke(Math.max(1, dp(act, 0.5f)), BatchImagePicker.colorDivider(act));
            bg.setCornerRadius(dp(act, 18));
            pill.setBackground(bg);
            if (android.os.Build.VERSION.SDK_INT >= 21) {
                pill.setElevation(dp(act, 4));
            }
            pill.setClickable(true);

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.rightMargin = dp(act, 16);
            lp.topMargin = statusBarH(act) + dp(act, 52);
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

    // ---------- 原生风格分组底部抽屉面板 ----------

    private static void showPanel(final Activity act) {
        if (!isActivityAlive(act)) return;
        final LocalVersion local = localVersion(act);
        final int padH = dp(act, 16);
        final LinearLayout root = BatchImagePicker.makeBottomSheetRoot(act, true);
        final AlertDialog dialog = new AlertDialog.Builder(act).create();
        dialog.setView(root, 0, 0, 0, 0);

        // 标题栏
        LinearLayout topBar = new LinearLayout(act);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(padH, dp(act, 8), padH, dp(act, 10));

        TextView titleTv = new TextView(act);
        titleTv.setText(ENTRY_TITLE);
        titleTv.setTextSize(17f);
        titleTv.setTypeface(null, Typeface.BOLD);
        titleTv.setTextColor(BatchImagePicker.colorTextPrimary(act));
        topBar.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView verBadge = new TextView(act);
        verBadge.setText("v" + local.versionName);
        verBadge.setTextSize(11.5f);
        verBadge.setTextColor(BatchImagePicker.colorTextSecondary(act));
        verBadge.setPadding(dp(act, 7), dp(act, 2), dp(act, 7), dp(act, 2));
        GradientDrawable vbg = new GradientDrawable();
        vbg.setColor(BatchImagePicker.colorSecondaryFill(act));
        vbg.setCornerRadius(dp(act, 10));
        verBadge.setBackground(vbg);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.leftMargin = dp(act, 8);
        topBar.addView(verBadge, vlp);

        View spacer = new View(act);
        topBar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView closeTv = new TextView(act);
        closeTv.setText("完成");
        closeTv.setTextSize(14.5f);
        closeTv.setTypeface(null, Typeface.BOLD);
        closeTv.setTextColor(BatchImagePicker.COLOR_XHS_RED);
        closeTv.setPadding(dp(act, 8), dp(act, 4), dp(act, 2), dp(act, 4));
        closeTv.setBackground(BatchImagePicker.wrapRipple(act, null, false));
        closeTv.setClickable(true);
        closeTv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        topBar.addView(closeTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(padH, 0, padH, BatchImagePicker.navBarInset(act) + dp(act, 18));

        // 分组 1：保存模式（图片 / 视频）
        body.addView(makeSectionLabel(act, "保存模式（图片 / 视频，立即生效）"));
        LinearLayout modeCard = makeGroupCard(act);
        final TextView[] checks = new TextView[3];
        final String[] modeKeys = {SAVE_MODE_ASK, SAVE_MODE_RAW, SAVE_MODE_COMPRESSED};
        final String[] modeTitles = {
                "每次下载时选择",
                "默认 CDN下载原图 / 视频",
                "默认原生压缩（JPG / MP4）"
        };
        final String[] modeSubs = {
                "保存图片或视频时弹出清晰度选择抽屉",
                "直接下载原始文件，跳过二次压缩与加水印",
                "小红书自带保存流程（受移除水印开关控制）"
        };
        final String[] modeToasts = {
                "已切换：每次下载时选择",
                "已切换：默认 CDN下载原图 / 视频",
                "已切换：默认原生压缩（JPG / MP4）"
        };

        final Runnable refreshChecks = new Runnable() {
            @Override
            public void run() {
                String cur = getSaveMode(act);
                for (int i = 0; i < 3; i++) {
                    boolean active = modeKeys[i].equals(cur);
                    checks[i].setVisibility(active ? View.VISIBLE : View.INVISIBLE);
                }
            }
        };

        for (int i = 0; i < 3; i++) {
            final int idx = i;
            if (i > 0) modeCard.addView(makeDivider(act));
            LinearLayout row = new LinearLayout(act);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(act, 16), dp(act, 13), dp(act, 16), dp(act, 13));
            row.setBackground(BatchImagePicker.wrapRipple(act, null, false));
            row.setClickable(true);

            LinearLayout textCol = new LinearLayout(act);
            textCol.setOrientation(LinearLayout.VERTICAL);

            TextView t = new TextView(act);
            t.setText(modeTitles[i]);
            t.setTextSize(15f);
            t.setTextColor(BatchImagePicker.colorTextPrimary(act));
            textCol.addView(t);

            TextView sub = new TextView(act);
            sub.setText(modeSubs[i]);
            sub.setTextSize(12.5f);
            sub.setTextColor(BatchImagePicker.colorTextMuted(act));
            sub.setPadding(0, dp(act, 2), 0, 0);
            textCol.addView(sub);

            row.addView(textCol, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tick = new TextView(act);
            tick.setText("✓");
            tick.setTextSize(16f);
            tick.setTypeface(null, Typeface.BOLD);
            tick.setTextColor(BatchImagePicker.COLOR_XHS_RED);
            tick.setPadding(dp(act, 10), 0, 0, 0);
            checks[i] = tick;
            row.addView(tick, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    setSaveMode(act, modeKeys[idx]);
                    refreshChecks.run();
                    refreshInjectedRowText(act);
                    Toast.makeText(act, modeToasts[idx], Toast.LENGTH_SHORT).show();
                }
            });
            modeCard.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        refreshChecks.run();
        body.addView(modeCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 分组 2：功能开关
        body.addView(makeSectionLabel(act, "功能开关"));
        LinearLayout switchCard = makeGroupCard(act);
        switchCard.addView(makeSwitchRow(
                act,
                "移除水印",
                "原生保存图片、实况与视频时去除作者水印与 AI 标签（默认开启）",
                isRemoveWatermarkEnabled(act),
                new SwitchCallback() {
                    @Override
                    public void onToggle(boolean enabled) {
                        setRemoveWatermarkEnabled(act, enabled);
                        Toast.makeText(act,
                                enabled ? "已开启移除水印" : "已关闭移除水印",
                                Toast.LENGTH_SHORT).show();
                    }
                }));
        switchCard.addView(makeDivider(act));
        switchCard.addView(makeSwitchRow(
                act,
                "显示「⊘禁下载」标签",
                "在禁下载帖子时间旁标注提示（默认关闭）",
                isDisabledBadgeEnabled(act),
                new SwitchCallback() {
                    @Override
                    public void onToggle(boolean enabled) {
                        setDisabledBadgeEnabled(act, enabled);
                        Toast.makeText(act,
                                enabled ? "已开启「⊘禁下载」标签" : "已关闭「⊘禁下载」标签",
                                Toast.LENGTH_SHORT).show();
                    }
                }));
        switchCard.addView(makeDivider(act));
        switchCard.addView(makeSwitchRow(
                act,
                "跳过已保存的相同图片/视频",
                "保存原图或直下视频前校验本地相册，已有相同文件则跳过（默认关闭）",
                isSkipDuplicateEnabled(act),
                new SwitchCallback() {
                    @Override
                    public void onToggle(boolean enabled) {
                        setSkipDuplicateEnabled(act, enabled);
                        Toast.makeText(act,
                                enabled ? "已开启：保存时跳过相同图片/视频" : "已关闭：保存时跳过相同图片/视频",
                                Toast.LENGTH_SHORT).show();
                    }
                }));
        switchCard.addView(makeDivider(act));
        switchCard.addView(makeSwitchRow(
                act,
                "视频直下优先 H.265 原画",
                "同分辨率优先 H.265 / HDR 流，关闭则优先 H.264 兼容（默认开启）",
                isPreferH265VideoEnabled(act),
                new SwitchCallback() {
                    @Override
                    public void onToggle(boolean enabled) {
                        setPreferH265VideoEnabled(act, enabled);
                        Toast.makeText(act,
                                enabled ? "已开启：视频直下优先 H.265 原画" : "已关闭：视频直下优先 H.264 兼容",
                                Toast.LENGTH_SHORT).show();
                    }
                }));
        switchCard.addView(makeDivider(act));
        final TextView liveModeRightTv = new TextView(act);
        liveModeRightTv.setText(liveModeShortLabel(act));
        liveModeRightTv.setTextSize(13.5f);
        liveModeRightTv.setTextColor(BatchImagePicker.colorTextSecondary(act));
        switchCard.addView(makeCustomArrowRow(act, "实况照片导出格式", liveModeRightTv, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showLiveModePickerDialog(act, liveModeRightTv);
            }
        }));
        body.addView(switchCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 分组 3：更新与关于
        body.addView(makeSectionLabel(act, "更新与关于"));
        LinearLayout aboutCard = makeGroupCard(act);

        final TextView updateRightTv = new TextView(act);
        updateRightTv.setText("检查中…");
        updateRightTv.setTextSize(13.5f);
        updateRightTv.setTextColor(BatchImagePicker.colorTextSecondary(act));

        final TextView changelogTv = new TextView(act);
        changelogTv.setTextSize(12.5f);
        changelogTv.setTextColor(BatchImagePicker.colorTextSecondary(act));
        changelogTv.setLineSpacing(dp(act, 2), 1f);
        changelogTv.setPadding(dp(act, 16), 0, dp(act, 16), dp(act, 12));
        changelogTv.setVisibility(View.GONE);

        final View dlDiv = makeDivider(act);
        final View ignDiv = makeDivider(act);
        dlDiv.setVisibility(View.GONE);
        ignDiv.setVisibility(View.GONE);

        final View dlRow = makeArrowRow(act, "下载新版本", "", true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Result r = latestJson == null ? null : parse(latestJson);
                if (r != null) {
                    dialog.dismiss();
                    openDownloadChoice(act, r);
                }
            }
        });
        dlRow.setVisibility(View.GONE);

        final View[] ignRowRef = new View[1];
        final View ignRow = makeArrowRow(act, "忽略此版本", "", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Result r = latestJson == null ? null : parse(latestJson);
                if (r != null) setDismissed(act, r.versionCode);
                dlDiv.setVisibility(View.GONE);
                dlRow.setVisibility(View.GONE);
                ignDiv.setVisibility(View.GONE);
                if (ignRowRef[0] != null) ignRowRef[0].setVisibility(View.GONE);
                changelogTv.setVisibility(View.GONE);
                refreshInjectedRowText(act);
                Toast.makeText(act, "已忽略当前新版提示", Toast.LENGTH_SHORT).show();
            }
        });
        ignRowRef[0] = ignRow;
        ignRow.setVisibility(View.GONE);

        final CheckCallback onUpdateResult = new CheckCallback() {
            @Override
            public void onResult(Result r) {
                if (!dialog.isShowing() || act.isFinishing()
                        || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
                    return;
                }
                LocalVersion cur = localVersion(act);
                if (r == null) {
                    updateRightTv.setText("检查失败，点击重试");
                    updateRightTv.setTextColor(BatchImagePicker.colorTextSecondary(act));
                    dlDiv.setVisibility(View.GONE);
                    dlRow.setVisibility(View.GONE);
                    ignDiv.setVisibility(View.GONE);
                    ignRow.setVisibility(View.GONE);
                    changelogTv.setVisibility(View.GONE);
                    return;
                }
                boolean isNew = r.versionCode > cur.versionCode;
                if (isNew) {
                    updateRightTv.setText("发现新版 v" + r.versionName);
                    updateRightTv.setTextColor(BatchImagePicker.COLOR_XHS_RED);
                    if (r.changelog != null && !r.changelog.isEmpty()) {
                        changelogTv.setText(r.changelog);
                        changelogTv.setVisibility(View.VISIBLE);
                    } else {
                        changelogTv.setText("");
                        changelogTv.setVisibility(View.GONE);
                    }
                    dlDiv.setVisibility(View.VISIBLE);
                    dlRow.setVisibility(View.VISIBLE);
                    ignDiv.setVisibility(View.VISIBLE);
                    ignRow.setVisibility(View.VISIBLE);
                } else {
                    updateRightTv.setText("已是最新 v" + cur.versionName);
                    updateRightTv.setTextColor(BatchImagePicker.colorTextSecondary(act));
                    dlDiv.setVisibility(View.GONE);
                    dlRow.setVisibility(View.GONE);
                    ignDiv.setVisibility(View.GONE);
                    ignRow.setVisibility(View.GONE);
                    changelogTv.setVisibility(View.GONE);
                }
                refreshInjectedRowText(act);
            }
        };

        LinearLayout checkRow = makeCustomArrowRow(act, "检查更新", updateRightTv, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                updateRightTv.setText("检查中…");
                updateRightTv.setTextColor(BatchImagePicker.colorTextSecondary(act));
                runCheck(act, true, false, onUpdateResult);
            }
        });
        aboutCard.addView(checkRow);
        aboutCard.addView(changelogTv);
        aboutCard.addView(dlDiv);
        aboutCard.addView(dlRow);
        aboutCard.addView(ignDiv);
        aboutCard.addView(ignRow);
        aboutCard.addView(makeDivider(act));
        aboutCard.addView(makeArrowRow(act, "GitHub 开源仓库", "查看源码", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openUrl(act, REPO_URL);
            }
        }));
        aboutCard.addView(makeDivider(act));
        aboutCard.addView(makeArrowRow(act, "Telegram 交流群", "红🍠种地", false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openUrl(act, TG_GROUP_URL);
            }
        }));
        body.addView(aboutCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(act);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(body, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        BatchImagePicker.enableHalfExpand(root, act, 0.62f, 0.88f);
        if (!isActivityAlive(act)) return;
        try {
            dialog.show();
        } catch (Throwable t) {
            XposedBridge.log(TAG + "showPanel show err: " + t);
            return;
        }
        BatchImagePicker.applyBottomSheetWindow(dialog, act);
        runCheck(act, false, false, onUpdateResult);
    }

    private interface SwitchCallback {
        void onToggle(boolean enabled);
    }

    private static LinearLayout makeSwitchRow(Activity act, String title, String subtitle,
                                              boolean initialOn, final SwitchCallback cb) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(act, 16), dp(act, 13), dp(act, 16), dp(act, 13));
        row.setBackground(BatchImagePicker.wrapRipple(act, null, false));
        row.setClickable(true);

        LinearLayout textCol = new LinearLayout(act);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleTv = new TextView(act);
        titleTv.setText(title);
        titleTv.setTextSize(15f);
        titleTv.setTextColor(BatchImagePicker.colorTextPrimary(act));
        textCol.addView(titleTv);

        TextView subTv = new TextView(act);
        subTv.setText(subtitle);
        subTv.setTextSize(12.5f);
        subTv.setTextColor(BatchImagePicker.colorTextMuted(act));
        subTv.setPadding(0, dp(act, 2), 0, 0);
        textCol.addView(subTv);

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final boolean nightMode = BatchImagePicker.isNightMode(act);
        final FrameLayout switchTrack = new FrameLayout(act);
        final GradientDrawable trackBg = new GradientDrawable();
        trackBg.setCornerRadius(dp(act, 12));
        switchTrack.setBackground(trackBg);

        final View switchThumb = new View(act);
        GradientDrawable thumbBg = new GradientDrawable();
        thumbBg.setShape(GradientDrawable.OVAL);
        thumbBg.setColor(Color.WHITE);
        switchThumb.setBackground(thumbBg);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            switchThumb.setElevation(dp(act, 1));
        }
        final int thumbInset = dp(act, 2);
        final FrameLayout.LayoutParams thumbLp = new FrameLayout.LayoutParams(dp(act, 20), dp(act, 20));
        thumbLp.setMargins(thumbInset, 0, thumbInset, 0);
        switchTrack.addView(switchThumb, thumbLp);

        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(dp(act, 42), dp(act, 24));
        trackLp.leftMargin = dp(act, 12);
        row.addView(switchTrack, trackLp);

        final boolean[] state = {initialOn};
        final Runnable refresh = new Runnable() {
            @Override
            public void run() {
                boolean on = state[0];
                trackBg.setColor(on ? BatchImagePicker.COLOR_XHS_RED : (nightMode ? 0xFF34333A : 0xFFE0E0E4));
                thumbLp.gravity = (on ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL;
                switchThumb.setLayoutParams(thumbLp);
                row.setContentDescription(title + "，" + (on ? "已开启" : "已关闭"));
            }
        };
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setCheckable(true);
                info.setChecked(state[0]);
            }
        });
        refresh.run();

        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                state[0] = !state[0];
                refresh.run();
                if (cb != null) cb.onToggle(state[0]);
            }
        });
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private static TextView makeSectionLabel(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(12.5f);
        tv.setTextColor(BatchImagePicker.colorTextMuted(ctx));
        tv.setPadding(dp(ctx, 10), dp(ctx, 12), dp(ctx, 10), dp(ctx, 6));
        return tv;
    }

    private static LinearLayout makeGroupCard(Context ctx) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BatchImagePicker.colorSurface(ctx));
        bg.setCornerRadius(dp(ctx, 16));
        card.setBackground(bg);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            card.setClipToOutline(true);
        }
        return card;
    }

    private static View makeDivider(Context ctx) {
        View d = new View(ctx);
        d.setBackgroundColor(BatchImagePicker.colorDivider(ctx));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 0.5f)));
        lp.leftMargin = dp(ctx, 16);
        lp.rightMargin = dp(ctx, 16);
        d.setLayoutParams(lp);
        return d;
    }

    private static LinearLayout makeArrowRow(Context ctx, String left, String right,
                                             boolean accentLeft, View.OnClickListener l) {
        TextView rightTv = new TextView(ctx);
        rightTv.setText(right);
        rightTv.setTextSize(13.5f);
        rightTv.setTextColor(BatchImagePicker.colorTextSecondary(ctx));
        LinearLayout row = makeCustomArrowRow(ctx, left, rightTv, l);
        if (accentLeft) {
            TextView leftTv = (TextView) row.getChildAt(0);
            leftTv.setTextColor(BatchImagePicker.COLOR_XHS_RED);
            leftTv.setTypeface(null, Typeface.BOLD);
        }
        return row;
    }

    private static LinearLayout makeCustomArrowRow(Context ctx, String left, TextView rightTv,
                                                   View.OnClickListener l) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 14), dp(ctx, 14));
        row.setBackground(BatchImagePicker.wrapRipple(ctx, null, false));
        row.setClickable(true);
        row.setOnClickListener(l);

        TextView leftTv = new TextView(ctx);
        leftTv.setText(left);
        leftTv.setTextSize(15f);
        leftTv.setTextColor(BatchImagePicker.colorTextPrimary(ctx));
        row.addView(leftTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (rightTv != null) {
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.rightMargin = dp(ctx, 4);
            row.addView(rightTv, rlp);
        }

        TextView arrow = new TextView(ctx);
        arrow.setText("›");
        arrow.setTextSize(19f);
        arrow.setTextColor(BatchImagePicker.colorTextMuted(ctx));
        arrow.setPadding(dp(ctx, 2), 0, 0, dp(ctx, 1));
        row.addView(arrow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    // ---------- 忽略版本持久化 / 工具 ----------

    private static File ignoreFile(Activity act) {
        return new File(act.getFilesDir(), "xhs_savefix_ignore.txt");
    }

    private static int dismissed(Activity act) {
        java.io.FileInputStream fis = null;
        try {
            byte[] b = new byte[32];
            fis = new java.io.FileInputStream(ignoreFile(act));
            int n = fis.read(b);
            return n <= 0 ? 0 : Integer.parseInt(new String(b, 0, n, "UTF-8").trim());
        } catch (Throwable t) {
            return 0;
        } finally {
            if (fis != null) {
                try { fis.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static void setDismissed(Activity act, int vc) {
        writeFileAtomic(ignoreFile(act), String.valueOf(vc), "persist dismissed failed");
    }

    private static void openUrl(Context ctx, String url) {
        if (ctx == null) return;
        String target = (url == null || url.trim().isEmpty())
                ? (REPO_URL + "/releases/latest") : url.trim();
        if (!isTrustedUpdateUrl(target)) {
            XposedBridge.log(TAG + "blocked untrusted update url: " + target);
            target = REPO_URL + "/releases/latest";
        }
        try {
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(target));
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "open url failed: " + target + " err=" + t);
            try {
                Toast.makeText(ctx, "无法打开链接，请确认已安装浏览器", Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
        }
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    @SuppressWarnings("deprecation")
    private static int statusBarH(Activity a) {
        if (a != null && android.os.Build.VERSION.SDK_INT >= 23) {
            try {
                android.view.Window w = a.getWindow();
                View decor = w == null ? null : w.getDecorView();
                android.view.WindowInsets wi = decor == null ? null : decor.getRootWindowInsets();
                if (wi != null) {
                    int top = android.os.Build.VERSION.SDK_INT >= 30
                            ? wi.getInsets(android.view.WindowInsets.Type.statusBars()).top
                            : wi.getSystemWindowInsetTop();
                    return Math.max(0, top);
                }
            } catch (Throwable ignored) {}
        }
        int id = a.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? a.getResources().getDimensionPixelSize(id) : dp(a, 24);
    }
}
