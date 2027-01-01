package com.chekayo.xhssavefix;

import android.content.pm.ApplicationInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 纯 Java 轻量 DEX 索引自动适配引擎（方案 B）：
 * - 零 native .so / 零第三方依赖，完全兼容 Java 8 --no-desugaring 与 pr_gate.py G1~G8。
 * - 仅在内置静态候选表有未命中的未知宿主版本时启动：
 *   1) 先查 filesDir/xhs_savefix_dex_cache.json（按 APK 体积+mtime 指纹校验），命中则同步热挂（<5ms）。
 *   2) 未命中则在低优先级后台线程逐个流式扫描 classes*.dex 索引表（单 DEX 读取后立即释放），
 *      仅对命中的极少数候选类执行最小化指令宽度遍历，原子写入缓存并回调热挂 Hook。
 */
final class DexAutoAdapter {

    interface Callback {
        void onResolved(Mapping mapping);
    }

    static final class Mapping {
        String fingerprint = "";

        String rawImgCls = "";
        String rawImgMethod = "";

        String vidBranchCls = "";
        String vidBranchMethod = "";
        String vidBranchP1 = "";
        String vidBranchP3 = "";
        String vidBranchP4 = "";
        String vidBranchP7 = "";
        String nfVideoGetter = "";
        String viUrlGetter = "";

        String vidAlbumCls = "";
        String vidAlbumMethod = "";
        String vidAlbumP2 = "";

        String snackbarCls = "";
        String sbShow = "";
        String sbSuccess = "";
        String sbDismiss = "";
        String sbProgInt = "";
        String sbProgSuffix = "";
        String sbShareTrack = "";
        String sbTitleV = "";
        String sbTitleW = "";

        String toastCls = "";
        String toastMethod = "";

        String liveCls = "";
        String liveFMethod = "";
        String liveCMethod = "";
        String liveCArg0 = "";
        String liveCArg1 = "";

        String lpCls = "";
        String lpCtor1 = "";
        String lpCtor2 = "";
        String lpBMethod = "";
        String lpBArg0 = "";
        String lpBArg2 = "";
        String lpBArg3 = "";

        final List<String> shareTargets = new ArrayList<String>(); // "cls:method"
        String svcRegistryCls = "";

        boolean hasAnyHit() {
            return notEmpty(rawImgCls) || notEmpty(vidBranchCls) || notEmpty(vidAlbumCls)
                    || notEmpty(snackbarCls) || notEmpty(toastCls) || notEmpty(liveCls)
                    || notEmpty(lpCls) || !shareTargets.isEmpty() || notEmpty(svcRegistryCls);
        }

        boolean isComplete() {
            return notEmpty(rawImgCls) && notEmpty(rawImgMethod)
                    && notEmpty(vidBranchCls) && notEmpty(vidBranchMethod)
                    && notEmpty(vidAlbumCls) && notEmpty(vidAlbumMethod)
                    && notEmpty(snackbarCls) && notEmpty(sbShow) && notEmpty(sbSuccess)
                    && notEmpty(sbDismiss) && notEmpty(sbProgInt) && notEmpty(sbProgSuffix)
                    && notEmpty(toastCls) && notEmpty(toastMethod)
                    && notEmpty(liveCls) && notEmpty(liveFMethod) && notEmpty(liveCMethod)
                    && notEmpty(lpCls) && notEmpty(lpBMethod)
                    && !shareTargets.isEmpty();
        }

        String summary() {
            return "raw=" + rawImgCls + "." + rawImgMethod
                    + " vid=" + vidBranchCls + "." + vidBranchMethod + "/" + vidAlbumMethod
                    + "(" + nfVideoGetter + "/" + viUrlGetter + ")"
                    + " sb=" + snackbarCls + "(" + sbShow + "/" + sbSuccess + "/" + sbDismiss
                    + "," + sbProgInt + "/" + sbProgSuffix + "/" + sbShareTrack
                    + "," + sbTitleV + "/" + sbTitleW + ")"
                    + " toast=" + toastCls + "." + toastMethod
                    + " live=" + liveCls + "." + liveFMethod + "/" + liveCMethod
                    + " lp=" + lpCls + "." + lpBMethod
                    + " share=" + shareTargets
                    + " svc=" + svcRegistryCls;
        }

        String toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("fingerprint", safe(fingerprint));
            o.put("rawImgCls", safe(rawImgCls));
            o.put("rawImgMethod", safe(rawImgMethod));
            o.put("vidBranchCls", safe(vidBranchCls));
            o.put("vidBranchMethod", safe(vidBranchMethod));
            o.put("vidBranchP1", safe(vidBranchP1));
            o.put("vidBranchP3", safe(vidBranchP3));
            o.put("vidBranchP4", safe(vidBranchP4));
            o.put("vidBranchP7", safe(vidBranchP7));
            o.put("nfVideoGetter", safe(nfVideoGetter));
            o.put("viUrlGetter", safe(viUrlGetter));
            o.put("vidAlbumCls", safe(vidAlbumCls));
            o.put("vidAlbumMethod", safe(vidAlbumMethod));
            o.put("vidAlbumP2", safe(vidAlbumP2));
            o.put("snackbarCls", safe(snackbarCls));
            o.put("sbShow", safe(sbShow));
            o.put("sbSuccess", safe(sbSuccess));
            o.put("sbDismiss", safe(sbDismiss));
            o.put("sbProgInt", safe(sbProgInt));
            o.put("sbProgSuffix", safe(sbProgSuffix));
            o.put("sbShareTrack", safe(sbShareTrack));
            o.put("sbTitleV", safe(sbTitleV));
            o.put("sbTitleW", safe(sbTitleW));
            o.put("toastCls", safe(toastCls));
            o.put("toastMethod", safe(toastMethod));
            o.put("liveCls", safe(liveCls));
            o.put("liveFMethod", safe(liveFMethod));
            o.put("liveCMethod", safe(liveCMethod));
            o.put("liveCArg0", safe(liveCArg0));
            o.put("liveCArg1", safe(liveCArg1));
            o.put("lpCls", safe(lpCls));
            o.put("lpCtor1", safe(lpCtor1));
            o.put("lpCtor2", safe(lpCtor2));
            o.put("lpBMethod", safe(lpBMethod));
            o.put("lpBArg0", safe(lpBArg0));
            o.put("lpBArg2", safe(lpBArg2));
            o.put("lpBArg3", safe(lpBArg3));
            JSONArray arr = new JSONArray();
            for (int i = 0; i < shareTargets.size(); i++) {
                arr.put(shareTargets.get(i));
            }
            o.put("shareTargets", arr);
            o.put("svcRegistryCls", safe(svcRegistryCls));
            return o.toString();
        }

        static Mapping fromJson(String json) {
            try {
                JSONObject o = new JSONObject(json);
                Mapping m = new Mapping();
                m.fingerprint = o.optString("fingerprint", "");
                m.rawImgCls = o.optString("rawImgCls", "");
                m.rawImgMethod = o.optString("rawImgMethod", "");
                m.vidBranchCls = o.optString("vidBranchCls", "");
                m.vidBranchMethod = o.optString("vidBranchMethod", "");
                m.vidBranchP1 = o.optString("vidBranchP1", "");
                m.vidBranchP3 = o.optString("vidBranchP3", "");
                m.vidBranchP4 = o.optString("vidBranchP4", "");
                m.vidBranchP7 = o.optString("vidBranchP7", "");
                m.nfVideoGetter = o.optString("nfVideoGetter", "");
                m.viUrlGetter = o.optString("viUrlGetter", "");
                m.vidAlbumCls = o.optString("vidAlbumCls", "");
                m.vidAlbumMethod = o.optString("vidAlbumMethod", "");
                m.vidAlbumP2 = o.optString("vidAlbumP2", "");
                m.snackbarCls = o.optString("snackbarCls", "");
                m.sbShow = o.optString("sbShow", "");
                m.sbSuccess = o.optString("sbSuccess", "");
                m.sbDismiss = o.optString("sbDismiss", "");
                m.sbProgInt = o.optString("sbProgInt", "");
                m.sbProgSuffix = o.optString("sbProgSuffix", "");
                m.sbShareTrack = o.optString("sbShareTrack", "");
                m.sbTitleV = o.optString("sbTitleV", "");
                m.sbTitleW = o.optString("sbTitleW", "");
                m.toastCls = o.optString("toastCls", "");
                m.toastMethod = o.optString("toastMethod", "");
                m.liveCls = o.optString("liveCls", "");
                m.liveFMethod = o.optString("liveFMethod", "");
                m.liveCMethod = o.optString("liveCMethod", "");
                m.liveCArg0 = o.optString("liveCArg0", "");
                m.liveCArg1 = o.optString("liveCArg1", "");
                m.lpCls = o.optString("lpCls", "");
                m.lpCtor1 = o.optString("lpCtor1", "");
                m.lpCtor2 = o.optString("lpCtor2", "");
                m.lpBMethod = o.optString("lpBMethod", "");
                m.lpBArg0 = o.optString("lpBArg0", "");
                m.lpBArg2 = o.optString("lpBArg2", "");
                m.lpBArg3 = o.optString("lpBArg3", "");
                JSONArray arr = o.optJSONArray("shareTargets");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String s = arr.optString(i, "");
                        if (notEmpty(s)) m.shareTargets.add(s);
                    }
                }
                m.svcRegistryCls = o.optString("svcRegistryCls", "");
                return m;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static final String TAG = "[xhs-savefix] ";
    private static final String CACHE_FILE_NAME = "xhs_savefix_dex_cache.json";
    private static final long MAX_DEX_BYTES = 40L * 1024 * 1024;

    // 宿主稳定未混淆类型描述符（R8 不会改名）
    private static final String T_ACTIVITY = "Landroid/app/Activity;";
    private static final String T_STRING = "Ljava/lang/String;";
    private static final String T_CHARSEQ = "Ljava/lang/CharSequence;";
    private static final String T_OBJECT = "Ljava/lang/Object;";
    private static final String T_CLASS = "Ljava/lang/Class;";
    private static final String T_VIEW_GROUP = "Landroid/view/ViewGroup;";
    private static final String T_LINEAR_LAYOUT = "Landroid/widget/LinearLayout;";
    private static final String T_ON_CLICK = "Landroid/view/View$OnClickListener;";
    private static final String T_FN1 = "Lkotlin/jvm/functions/Function1;";
    private static final String T_FN0 = "Lkotlin/jvm/functions/Function0;";
    private static final String T_OBS = "Lio/reactivex/Observable;";
    private static final String T_NOTE_FEED = "Lcom/xingin/entities/notedetail/NoteFeed;";
    private static final String T_VIDEO_INFO = "Lcom/xingin/entities/VideoInfo;";
    private static final String T_SCOPE_PROVIDER = "Lcom/uber/autodispose/ScopeProvider;";
    private static final String T_SNACKBAR_BINDING =
            "Lcom/xingin/redview/databinding/RedViewSaveProgressWithShareSnackbarBinding;";
    private static final String T_SHARE_USER_VIEW = "Lcom/xingin/sharesdk/ui/view/ShareUserView;";
    private static final String T_SHARE_USER_FRIES =
            "Lcom/xingin/sharesdk/ui/view/ShareUserViewWithFries;";

    // 字段特征位
    private static final int F_SNACKBAR_BINDING = 1;
    private static final int F_SHARE_VIEW = 1 << 1;
    private static final int F_ACTIVITY = 1 << 2;
    private static final int F_SCOPE = 1 << 3;
    private static final int F_SELF = 1 << 4;

    // 方法原型特征位
    private static final int P_RAW_IMG = 1;
    private static final int P_VID_BRANCH = 1 << 1;
    private static final int P_VID_ALBUM = 1 << 2;
    private static final int P_TOAST = 1 << 3;
    private static final int P_VOID_Z = 1 << 4;
    private static final int P_LIVE_F = 1 << 5;
    private static final int P_LIVE_C = 1 << 6;
    private static final int P_LP_CTOR = 1 << 7;
    private static final int P_LP_B = 1 << 8;
    private static final int P_SHARE = 1 << 9;
    private static final int P_SVC = 1 << 10;

    private static final int[] OP_WIDTH = buildOpWidthTable();
    private static final AtomicBoolean SCAN_STARTED = new AtomicBoolean(false);

    static volatile String sResolvedSvcRegistry = null;
    static volatile String sResolvedViUrlGetter = null;

    private DexAutoAdapter() {}

    static void publishResolved(Mapping m) {
        if (m == null) return;
        if (notEmpty(m.svcRegistryCls)) sResolvedSvcRegistry = m.svcRegistryCls;
        if (notEmpty(m.viUrlGetter)) sResolvedViUrlGetter = m.viUrlGetter;
    }

    private static ApplicationInfo getAppInfo(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Object v = XposedHelpers.getObjectField(lpparam, "appInfo");
            return v instanceof ApplicationInfo ? (ApplicationInfo) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<String> collectApkPaths(ApplicationInfo ai) {
        List<String> out = new ArrayList<String>();
        if (ai == null) return out;
        if (notEmpty(ai.sourceDir)) out.add(ai.sourceDir);
        if (ai.splitSourceDirs != null) {
            for (int i = 0; i < ai.splitSourceDirs.length; i++) {
                String sp = ai.splitSourceDirs[i];
                if (notEmpty(sp)) out.add(sp);
            }
        }
        return out;
    }

    private static String computeFingerprint(List<String> apkPaths) {
        if (apkPaths.isEmpty()) return "";
        File base = new File(apkPaths.get(0));
        long len = base.length();
        long mt = base.lastModified();
        int splitHash = 0;
        for (int i = 1; i < apkPaths.size(); i++) {
            File f = new File(apkPaths.get(i));
            splitHash = splitHash * 31 + (int) (f.length() ^ (f.lastModified() >>> 16));
        }
        return "v1_m" + UpdatePrompt.MODULE_VERSION_CODE + "_" + len + "_" + mt
                + "_" + apkPaths.size() + "_" + Integer.toHexString(splitHash);
    }

    private static File resolveCacheFile(ApplicationInfo ai) {
        File filesDir = (ai != null && notEmpty(ai.dataDir))
                ? new File(ai.dataDir, "files")
                : new File("/data/data/com.xingin.xhs/files");
        return new File(filesDir, CACHE_FILE_NAME);
    }

    static Mapping loadCachedMapping(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            ApplicationInfo ai = getAppInfo(lpparam);
            if (ai == null) return null;
            List<String> apks = collectApkPaths(ai);
            String fp = computeFingerprint(apks);
            if (fp.isEmpty()) return null;
            File cf = resolveCacheFile(ai);
            if (!cf.isFile() || cf.length() <= 0 || cf.length() > 64 * 1024) return null;
            FileInputStream fis = new FileInputStream(cf);
            byte[] buf;
            try {
                int exact = (int) cf.length();
                ByteArrayOutputStream bo = new ByteArrayOutputStream(exact);
                byte[] tmp = new byte[4096];
                int n;
                while ((n = fis.read(tmp)) > 0) bo.write(tmp, 0, n);
                buf = bo.toByteArray();
            } finally {
                try { fis.close(); } catch (Throwable ignored) {}
            }
            Mapping m = Mapping.fromJson(new String(buf, StandardCharsets.UTF_8));
            if (m != null && fp.equals(m.fingerprint)) {
                publishResolved(m);
                XposedBridge.log(TAG + "DexAutoAdapter: loaded cached mapping fp=" + fp + " " + m.summary());
                return m;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "DexAutoAdapter: load cache err: " + t);
        }
        return null;
    }

    private static void saveCachedMapping(File cacheFile, Mapping m) {
        if (cacheFile == null || m == null) return;
        File tmp = new File(cacheFile.getParentFile(), cacheFile.getName() + ".tmp");
        FileOutputStream fos = null;
        try {
            File parent = cacheFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            byte[] bytes = m.toJson().getBytes(StandardCharsets.UTF_8);
            fos = new FileOutputStream(tmp);
            fos.write(bytes);
            fos.flush();
            fos.close();
            fos = null;
            if (!tmp.renameTo(cacheFile)) {
                FileOutputStream fos2 = null;
                try {
                    fos2 = new FileOutputStream(cacheFile);
                    fos2.write(bytes);
                    fos2.flush();
                } finally {
                    if (fos2 != null) {
                        try { fos2.close(); } catch (Throwable ignored) {}
                    }
                }
                tmp.delete();
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + "DexAutoAdapter: save cache err: " + t);
            try { tmp.delete(); } catch (Throwable ignored) {}
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
        }
    }

    static void scheduleAsyncScan(final XC_LoadPackage.LoadPackageParam lpparam, final Callback cb) {
        if (!SCAN_STARTED.compareAndSet(false, true)) return;
        final ApplicationInfo ai = getAppInfo(lpparam);
        final List<String> apkPaths = collectApkPaths(ai);
        final String fp = computeFingerprint(apkPaths);
        if (apkPaths.isEmpty() || fp.isEmpty()) {
            XposedBridge.log(TAG + "DexAutoAdapter: missing appInfo.sourceDir, skip auto-scan");
            return;
        }
        final File cacheFile = resolveCacheFile(ai);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    Mapping m = scanApks(apkPaths, fp);
                    long elapsed = System.currentTimeMillis() - t0;
                    if (m != null && m.hasAnyHit()) {
                        publishResolved(m);
                        saveCachedMapping(cacheFile, m);
                        XposedBridge.log(TAG + "DexAutoAdapter: scanned " + apkPaths.size()
                                + " apk(s) in " + elapsed + "ms fp=" + fp
                                + " complete=" + m.isComplete() + " " + m.summary());
                        if (cb != null) cb.onResolved(m);
                    } else {
                        XposedBridge.log(TAG + "DexAutoAdapter: scanned " + apkPaths.size()
                                + " apk(s) in " + elapsed + "ms fp=" + fp + " with zero hits, skip caching");
                    }
                } catch (Throwable e) {
                    XposedBridge.log(TAG + "DexAutoAdapter: scan failed: " + e);
                }
            }
        }, "xhs-savefix-dexscan");
        t.setPriority(Thread.MIN_PRIORITY);
        t.setDaemon(true);
        t.start();
    }

    // ---------- 纯 Java DEX 索引解析 ----------

    private static Mapping scanApks(List<String> apkPaths, String fingerprint) {
        Mapping m = new Mapping();
        m.fingerprint = fingerprint;
        int bestSvcCount = 0;

        for (int a = 0; a < apkPaths.size(); a++) {
            String path = apkPaths.get(a);
            ZipFile zf = null;
            try {
                zf = new ZipFile(path);
                Enumeration<? extends ZipEntry> en = zf.entries();
                while (en.hasMoreElements()) {
                    ZipEntry ze = en.nextElement();
                    String name = ze.getName();
                    if (!name.startsWith("classes") || !name.endsWith(".dex") || name.indexOf('/') >= 0) {
                        continue;
                    }
                    try {
                        long sz = ze.getSize();
                        if (sz > MAX_DEX_BYTES) continue;
                        byte[] data = readEntryBytes(zf, ze);
                        if (data == null || data.length < 112) continue;
                        if (data[0] != 'd' || data[1] != 'e' || data[2] != 'x' || data[3] != '\n') continue;
                        bestSvcCount = scanSingleDex(data, m, bestSvcCount);
                    } catch (Throwable dexErr) {
                        XposedBridge.log(TAG + "DexAutoAdapter: skip bad dex " + name + " in " + path + ": " + dexErr);
                    }
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + "DexAutoAdapter: read apk err (" + path + "): " + t);
            } finally {
                if (zf != null) {
                    try { zf.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return m;
    }

    private static byte[] readEntryBytes(ZipFile zf, ZipEntry ze) {
        InputStream is = null;
        try {
            long sz = ze.getSize();
            is = zf.getInputStream(ze);
            if (sz > 0L && sz <= MAX_DEX_BYTES) {
                int exact = (int) sz;
                byte[] out = new byte[exact];
                int off = 0;
                while (off < exact) {
                    int r = is.read(out, off, exact - off);
                    if (r <= 0) break;
                    off += r;
                }
                if (off == exact) return out;
                byte[] trimmed = new byte[off];
                System.arraycopy(out, 0, trimmed, 0, off);
                return trimmed;
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream(262144);
            byte[] buf = new byte[65536];
            long total = 0L;
            int n;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > MAX_DEX_BYTES) return null;
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (is != null) {
                try { is.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static int scanSingleDex(byte[] data, Mapping out, int bestSvcCount) {
        final int strCnt = readInt(data, 56);
        final int strOff = readInt(data, 60);
        final int typeCnt = readInt(data, 64);
        final int typeOff = readInt(data, 68);
        final int protoCnt = readInt(data, 72);
        final int protoOff = readInt(data, 76);
        final int fieldCnt = readInt(data, 80);
        final int fieldOff = readInt(data, 84);
        final int methCnt = readInt(data, 88);
        final int methOff = readInt(data, 92);
        final int clsCnt = readInt(data, 96);
        final int clsOff = readInt(data, 100);
        if (strCnt <= 0 || typeCnt <= 0 || protoCnt <= 0 || methCnt <= 0 || clsCnt <= 0) {
            return bestSvcCount;
        }

        final String[] strCache = new String[strCnt];
        final int[] typeStrIdx = new int[typeCnt];
        for (int i = 0; i < typeCnt; i++) {
            typeStrIdx[i] = readInt(data, typeOff + i * 4);
        }

        // 预分类 proto_ids（一次扫描）
        final int[] protoFlags = new int[protoCnt];
        for (int pi = 0; pi < protoCnt; pi++) {
            int po = protoOff + pi * 12;
            String retT = getType(data, strOff, strCache, typeStrIdx, readInt(data, po + 4));
            int paramsOff = readInt(data, po + 8);
            int pCnt = paramsOff == 0 ? 0 : readInt(data, paramsOff);
            if (pCnt == 1 && "V".equals(retT)) {
                String p0 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4));
                if ("Z".equals(p0)) protoFlags[pi] |= P_VOID_Z;
            } else if (pCnt == 1 && T_OBJECT.equals(retT)) {
                String p0 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4));
                if (T_CLASS.equals(p0)) protoFlags[pi] |= P_SVC;
            } else if (pCnt == 2 && T_OBS.equals(retT)) {
                String p0 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4));
                String p1 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 6));
                if (T_STRING.equals(p0) && "Z".equals(p1)) protoFlags[pi] |= P_LIVE_F;
            } else if (pCnt == 2 && "V".equals(retT)) {
                String p0 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4));
                String p1 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 6));
                if (T_OBJECT.equals(p0) && "I".equals(p1)) protoFlags[pi] |= P_SHARE;
            } else if (pCnt == 3 && "V".equals(retT)) {
                String p0 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4));
                String p1 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 6));
                String p2 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 8));
                if (T_NOTE_FEED.equals(p0)) {
                    protoFlags[pi] |= P_LP_CTOR;
                } else if ("Z".equals(p2) && isObfuscatedClassParam(p0) && isObfuscatedClassParam(p1)) {
                    protoFlags[pi] |= P_LIVE_C;
                }
            } else if (pCnt == 4) {
                String p1 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 6));
                String p2 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 8));
                if (T_VIEW_GROUP.equals(p1) && retT.equals(p2)) protoFlags[pi] |= P_LP_B;
            } else if (pCnt == 8 && "V".equals(retT)) {
                String p0 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4));
                String p2 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 8));
                String p5 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 14));
                String p6 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 16));
                if (T_ACTIVITY.equals(p0) && T_NOTE_FEED.equals(p2) && "I".equals(p5) && "Z".equals(p6)) {
                    protoFlags[pi] |= P_VID_BRANCH;
                }
            } else if (pCnt == 9 && "V".equals(retT)) {
                String p0 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4));
                if ("Z".equals(p0)) {
                    String p1 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 6));
                    String p3 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 10));
                    String p4 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 12));
                    String p5 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 14));
                    String p6 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 16));
                    String p7 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 18));
                    String p8 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 20));
                    if (T_ACTIVITY.equals(p1) && T_NOTE_FEED.equals(p3) && "I".equals(p4) && "Z".equals(p5)
                            && T_VIEW_GROUP.equals(p6) && T_FN1.equals(p7) && T_FN0.equals(p8)) {
                        protoFlags[pi] |= P_VID_ALBUM;
                    }
                } else if (T_CHARSEQ.equals(p0)) {
                    String p1 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 6));
                    String p2 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 8));
                    String p3 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 10));
                    String p5 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 14));
                    String p6 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 16));
                    String p7 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 18));
                    if ("I".equals(p1) && "I".equals(p2) && "I".equals(p3)
                            && T_ON_CLICK.equals(p5) && "Z".equals(p6) && T_STRING.equals(p7)) {
                        protoFlags[pi] |= P_TOAST;
                    }
                }
            } else if (pCnt == 11 && "V".equals(retT)) {
                String p0 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4));
                String p1 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 6));
                String p2 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 8));
                String p3 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 10));
                String p4 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 12));
                String p5 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 14));
                String p6 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 16));
                String p7 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 18));
                String p8 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 20));
                String p9 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 22));
                String p10 = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 24));
                if (T_ACTIVITY.equals(p0) && T_STRING.equals(p1) && T_STRING.equals(p2)
                        && T_STRING.equals(p3) && T_STRING.equals(p4) && "Z".equals(p5)
                        && T_FN1.equals(p6) && T_FN1.equals(p7) && "Z".equals(p8)
                        && "Z".equals(p9) && "Z".equals(p10)) {
                    protoFlags[pi] |= P_RAW_IMG;
                }
            }
        }

        // 本 DEX 定义的类集合（class_type_idx -> {super_type_idx, class_data_off}）
        final Map<Integer, int[]> defined = new HashMap<Integer, int[]>(clsCnt);
        for (int ci = 0; ci < clsCnt; ci++) {
            int co = clsOff + ci * 32;
            int cIdx = readInt(data, co);
            int sIdx = readInt(data, co + 8);
            int cdOff = readInt(data, co + 24);
            defined.put(Integer.valueOf(cIdx), new int[]{sIdx, cdOff});
        }

        // 类字段特征位图
        final Map<Integer, Integer> clsFieldFlags = new HashMap<Integer, Integer>(256);
        for (int fi = 0; fi < fieldCnt; fi++) {
            int fo = fieldOff + fi * 8;
            int cIdx = readUShort(data, fo);
            if (!defined.containsKey(Integer.valueOf(cIdx))) continue;
            int tIdx = readUShort(data, fo + 2);
            int bit = 0;
            if (tIdx == cIdx) {
                bit = F_SELF;
            } else {
                String ft = getType(data, strOff, strCache, typeStrIdx, tIdx);
                if (T_SNACKBAR_BINDING.equals(ft)) bit = F_SNACKBAR_BINDING;
                else if (T_SHARE_USER_VIEW.equals(ft) || T_SHARE_USER_FRIES.equals(ft)) bit = F_SHARE_VIEW;
                else if (T_ACTIVITY.equals(ft)) bit = F_ACTIVITY;
                else if (T_SCOPE_PROVIDER.equals(ft)) bit = F_SCOPE;
            }
            if (bit != 0) {
                Integer key = Integer.valueOf(cIdx);
                Integer prev = clsFieldFlags.get(key);
                clsFieldFlags.put(key, Integer.valueOf((prev == null ? 0 : prev.intValue()) | bit));
            }
        }

        // 扫描 method_ids（只关注本 DEX 定义且命中原型特征位的方法）
        Map<Integer, Integer> liveFMap = new HashMap<Integer, Integer>();
        Map<Integer, Integer> liveCMap = new HashMap<Integer, Integer>();
        Map<Integer, Integer> lpCtorMap = new HashMap<Integer, Integer>();
        Map<Integer, Integer> lpBMap = new HashMap<Integer, Integer>();
        Map<Integer, Integer> svcCountMap = new HashMap<Integer, Integer>();
        Set<Integer> svcHasB = new HashSet<Integer>();

        for (int mi = 0; mi < methCnt; mi++) {
            int mo = methOff + mi * 8;
            int pIdx = readUShort(data, mo + 2);
            int pf = protoFlags[pIdx];
            if (pf == 0) continue;
            int cIdx = readUShort(data, mo);
            Integer cKey = Integer.valueOf(cIdx);
            int[] def = defined.get(cKey);
            if (def == null) continue;
            int nIdx = readInt(data, mo + 4);
            String mn = getStr(data, strOff, strCache, nIdx);
            Integer ffObj = clsFieldFlags.get(cKey);
            int ff = ffObj == null ? 0 : ffObj.intValue();

            if ((pf & P_RAW_IMG) != 0 && !"<init>".equals(mn) && !notEmpty(out.rawImgCls)) {
                out.rawImgCls = toJavaName(getType(data, strOff, strCache, typeStrIdx, cIdx));
                out.rawImgMethod = mn;
            }
            if ((pf & P_VID_BRANCH) != 0 && !notEmpty(out.vidBranchCls)) {
                String[] params = getProtoParams(data, protoOff, strOff, strCache, typeStrIdx, pIdx);
                if (params.length == 8) {
                    out.vidBranchCls = toJavaName(getType(data, strOff, strCache, typeStrIdx, cIdx));
                    out.vidBranchMethod = mn;
                    out.vidBranchP1 = toJavaName(params[1]);
                    out.vidBranchP3 = toJavaName(params[3]);
                    out.vidBranchP4 = toJavaName(params[4]);
                    out.vidBranchP7 = toJavaName(params[7]);
                    extractVideoBranchGetters(data, strOff, strCache, typeStrIdx, protoOff, methOff, def[1], mi, out);
                }
            }
            if ((pf & P_VID_ALBUM) != 0 && !notEmpty(out.vidAlbumCls)) {
                String[] params = getProtoParams(data, protoOff, strOff, strCache, typeStrIdx, pIdx);
                if (params.length == 9) {
                    out.vidAlbumCls = toJavaName(getType(data, strOff, strCache, typeStrIdx, cIdx));
                    out.vidAlbumMethod = mn;
                    out.vidAlbumP2 = toJavaName(params[2]);
                }
            }
            if ((pf & P_TOAST) != 0 && !notEmpty(out.toastCls)) {
                out.toastCls = toJavaName(getType(data, strOff, strCache, typeStrIdx, cIdx));
                out.toastMethod = mn;
            }
            if ((pf & P_VOID_Z) != 0 && "setShowShare".equals(mn)
                    && (ff & F_SNACKBAR_BINDING) != 0 && !notEmpty(out.snackbarCls)) {
                out.snackbarCls = toJavaName(getType(data, strOff, strCache, typeStrIdx, cIdx));
                extractSnackbarMeta(data, strOff, strCache, typeStrIdx, protoOff, fieldOff, methOff, defined, cKey, out);
            }
            if ((pf & P_LIVE_F) != 0 && (ff & (F_ACTIVITY | F_SCOPE)) == (F_ACTIVITY | F_SCOPE)) {
                liveFMap.put(cKey, Integer.valueOf(mi));
            }
            if ((pf & P_LIVE_C) != 0 && (ff & (F_ACTIVITY | F_SCOPE)) == (F_ACTIVITY | F_SCOPE)) {
                liveCMap.put(cKey, Integer.valueOf(mi));
            }
            if ((pf & P_LP_CTOR) != 0 && "<init>".equals(mn)) {
                lpCtorMap.put(cKey, Integer.valueOf(pIdx));
            }
            if ((pf & P_LP_B) != 0) {
                lpBMap.put(cKey, Integer.valueOf(mi));
            }
            if ((pf & P_SHARE) != 0 && (ff & F_SHARE_VIEW) != 0 && def[0] >= 0) {
                String sup = getType(data, strOff, strCache, typeStrIdx, def[0]);
                if (T_LINEAR_LAYOUT.equals(sup)) {
                    String entry = toJavaName(getType(data, strOff, strCache, typeStrIdx, cIdx)) + ":" + mn;
                    if (!out.shareTargets.contains(entry)) {
                        out.shareTargets.add(entry);
                    }
                }
            }
            if ((pf & P_SVC) != 0 && (ff & F_SELF) != 0) {
                Integer prev = svcCountMap.get(cKey);
                svcCountMap.put(cKey, Integer.valueOf((prev == null ? 0 : prev.intValue()) + 1));
                if ("b".equals(mn)) svcHasB.add(cKey);
            }
        }

        // 组合校验 LivePhoto
        if (!notEmpty(out.liveCls)) {
            for (Map.Entry<Integer, Integer> e : liveFMap.entrySet()) {
                Integer cMi = liveCMap.get(e.getKey());
                if (cMi == null) continue;
                int fMi = e.getValue().intValue();
                int cMiVal = cMi.intValue();
                out.liveCls = toJavaName(getType(data, strOff, strCache, typeStrIdx, e.getKey().intValue()));
                out.liveFMethod = getStr(data, strOff, strCache, readInt(data, methOff + fMi * 8 + 4));
                int cMo = methOff + cMiVal * 8;
                int cPIdx = readUShort(data, cMo + 2);
                String[] cParams = getProtoParams(data, protoOff, strOff, strCache, typeStrIdx, cPIdx);
                out.liveCMethod = getStr(data, strOff, strCache, readInt(data, cMo + 4));
                if (cParams.length >= 2) {
                    out.liveCArg0 = toJavaName(cParams[0]);
                    out.liveCArg1 = toJavaName(cParams[1]);
                }
                break;
            }
        }

        // 组合校验 LongPress DownloadLinkerProvider（按字符串锚点消歧）
        if (!notEmpty(out.lpCls) && !lpCtorMap.isEmpty() && !lpBMap.isEmpty()) {
            int dlStrIdx = findStringIndex(data, strOff, strCache, "DownloadLinkerProvider");
            if (dlStrIdx >= 0) {
                for (Map.Entry<Integer, Integer> e : lpCtorMap.entrySet()) {
                    Integer cKey = e.getKey();
                    Integer bMiObj = lpBMap.get(cKey);
                    if (bMiObj == null) continue;
                    int[] def = defined.get(cKey);
                    if (def == null || def[1] == 0) continue;
                    if (!classContainsString(data, def[1], methOff, dlStrIdx)) continue;
                    int ctorPIdx = e.getValue().intValue();
                    String[] cParams = getProtoParams(data, protoOff, strOff, strCache, typeStrIdx, ctorPIdx);
                    int bMi = bMiObj.intValue();
                    int bMo = methOff + bMi * 8;
                    String[] bParams = getProtoParams(data, protoOff, strOff, strCache, typeStrIdx, readUShort(data, bMo + 2));
                    out.lpCls = toJavaName(getType(data, strOff, strCache, typeStrIdx, cKey.intValue()));
                    if (cParams.length >= 3) {
                        out.lpCtor1 = toJavaName(cParams[1]);
                        out.lpCtor2 = toJavaName(cParams[2]);
                    }
                    out.lpBMethod = getStr(data, strOff, strCache, readInt(data, bMo + 4));
                    if (bParams.length >= 4) {
                        out.lpBArg0 = toJavaName(bParams[0]);
                        out.lpBArg2 = toJavaName(bParams[2]);
                        out.lpBArg3 = toJavaName(bParams[3]);
                    }
                    break;
                }
            }
        }

        // 选取最佳 CommentService 注册表候选（静态自类型单例 + 最多 Class->Object 方法且含 b）
        for (Map.Entry<Integer, Integer> e : svcCountMap.entrySet()) {
            int cnt = e.getValue().intValue();
            if (cnt >= 8 && cnt > bestSvcCount && svcHasB.contains(e.getKey())) {
                bestSvcCount = cnt;
                out.svcRegistryCls = toJavaName(getType(data, strOff, strCache, typeStrIdx, e.getKey().intValue()));
            }
        }
        return bestSvcCount;
    }

    private static void extractVideoBranchGetters(byte[] data, int strOff, String[] strCache,
                                                  int[] typeStrIdx, int protoOff, int methOff,
                                                  int classDataOff, int targetMethIdx, Mapping out) {
        if (classDataOff == 0) return;
        int coff = findMethodCodeOff(data, classDataOff, targetMethIdx);
        if (coff == 0) return;
        List<Integer> invoked = new ArrayList<Integer>(32);
        walkCode(data, coff, null, null, invoked, -1);
        for (int i = 0; i < invoked.size(); i++) {
            int tm = invoked.get(i).intValue();
            int tMo = methOff + tm * 8;
            String tCls = getType(data, strOff, strCache, typeStrIdx, readUShort(data, tMo));
            int tPIdx = readUShort(data, tMo + 2);
            int po = protoOff + tPIdx * 12;
            int paramsOff = readInt(data, po + 8);
            if (paramsOff != 0 && readInt(data, paramsOff) != 0) continue;
            String retT = getType(data, strOff, strCache, typeStrIdx, readInt(data, po + 4));
            if (!notEmpty(out.nfVideoGetter) && T_NOTE_FEED.equals(tCls) && T_VIDEO_INFO.equals(retT)) {
                out.nfVideoGetter = getStr(data, strOff, strCache, readInt(data, tMo + 4));
            } else if (!notEmpty(out.viUrlGetter) && T_VIDEO_INFO.equals(tCls) && T_STRING.equals(retT)) {
                out.viUrlGetter = getStr(data, strOff, strCache, readInt(data, tMo + 4));
            }
            if (notEmpty(out.nfVideoGetter) && notEmpty(out.viUrlGetter)) break;
        }
    }

    private static void extractSnackbarMeta(byte[] data, int strOff, String[] strCache,
                                            int[] typeStrIdx, int protoOff, int fieldOff, int methOff,
                                            Map<Integer, int[]> defined, Integer cKey, Mapping out) {
        int[] def = defined.get(cKey);
        if (def == null || def[1] == 0) return;

        // 沿同 DEX 父类链缓存 0 参 void 方法的指令长度，用于区分 dismiss 与 show
        Map<Integer, Integer> supVoidSizes = new HashMap<Integer, Integer>();
        int curSup = def[0];
        for (int hop = 0; hop < 4 && curSup >= 0; hop++) {
            int[] sDef = defined.get(Integer.valueOf(curSup));
            if (sDef == null || sDef[1] == 0) break;
            List<int[]> sMethods = readClassMethods(data, sDef[1]);
            for (int i = 0; i < sMethods.size(); i++) {
                int[] mc = sMethods.get(i);
                if (mc[1] == 0) continue;
                int po = protoOff + readUShort(data, methOff + mc[0] * 8 + 2) * 12;
                String retT = getType(data, strOff, strCache, typeStrIdx, readInt(data, po + 4));
                int paramsOff = readInt(data, po + 8);
                if ("V".equals(retT) && (paramsOff == 0 || readInt(data, paramsOff) == 0)) {
                    supVoidSizes.put(Integer.valueOf(mc[0]), Integer.valueOf(readInt(data, mc[1] + 12)));
                }
            }
            curSup = sDef[0];
        }

        List<int[]> methods = readClassMethods(data, def[1]);
        String tinyA = null;
        int tinyASz = -1;
        String tinyB = null;
        int tinyBSz = -1;

        for (int i = 0; i < methods.size(); i++) {
            int mi = methods.get(i)[0];
            int coff = methods.get(i)[1];
            int mo = methOff + mi * 8;
            String mn = getStr(data, strOff, strCache, readInt(data, mo + 4));
            if ("<init>".equals(mn) || "<clinit>".equals(mn) || "reset".equals(mn)) continue;
            int pIdx = readUShort(data, mo + 2);
            int po = protoOff + pIdx * 12;
            String retT = getType(data, strOff, strCache, typeStrIdx, readInt(data, po + 4));
            String[] params = getProtoParams(data, protoOff, strOff, strCache, typeStrIdx, pIdx);
            if (!"V".equals(retT)) continue;

            if (params.length == 1 && "I".equals(params[0]) && !mn.startsWith("set")) {
                out.sbProgInt = mn;
            } else if (params.length == 2 && "I".equals(params[0]) && T_STRING.equals(params[1])) {
                out.sbProgSuffix = mn;
            } else if (params.length == 2 && "I".equals(params[0]) && T_FN0.equals(params[1])) {
                out.sbShareTrack = mn;
            } else if ("setProgressingTitle".equals(mn) && coff != 0) {
                List<Integer> putFields = new ArrayList<Integer>(2);
                walkCode(data, coff, null, putFields, null, -1);
                if (!putFields.isEmpty()) {
                    out.sbTitleV = getStr(data, strOff, strCache,
                            readInt(data, fieldOff + putFields.get(0).intValue() * 8 + 4));
                }
            } else if ("setSuccessMainTitle".equals(mn) && coff != 0) {
                List<Integer> putFields = new ArrayList<Integer>(2);
                walkCode(data, coff, null, putFields, null, -1);
                if (!putFields.isEmpty()) {
                    out.sbTitleW = getStr(data, strOff, strCache,
                            readInt(data, fieldOff + putFields.get(0).intValue() * 8 + 4));
                }
            } else if (params.length == 0 && coff != 0) {
                int insSz = readInt(data, coff + 12);
                if (insSz > 40) {
                    out.sbSuccess = mn;
                } else {
                    List<Integer> called = new ArrayList<Integer>(4);
                    walkCode(data, coff, null, null, called, -1);
                    int targetSz = -1;
                    for (int k = 0; k < called.size(); k++) {
                        Integer szObj = supVoidSizes.get(called.get(k));
                        if (szObj != null && szObj.intValue() > targetSz) {
                            targetSz = szObj.intValue();
                        }
                    }
                    if (tinyA == null) {
                        tinyA = mn;
                        tinyASz = targetSz;
                    } else if (tinyB == null) {
                        tinyB = mn;
                        tinyBSz = targetSz;
                    }
                }
            }
        }
        if (tinyA != null && tinyB != null) {
            if (tinyASz >= 0 && tinyBSz >= 0 && tinyASz != tinyBSz) {
                if (tinyASz < tinyBSz) {
                    out.sbDismiss = tinyA;
                    out.sbShow = tinyB;
                } else {
                    out.sbDismiss = tinyB;
                    out.sbShow = tinyA;
                }
            } else {
                XposedBridge.log(TAG + "DexAutoAdapter: ambiguous sbDismiss/sbShow ("
                        + tinyA + "=" + tinyASz + ", " + tinyB + "=" + tinyBSz + "), leave unset");
            }
        }
    }

    private static boolean classContainsString(byte[] data, int classDataOff, int methOff, int targetStrIdx) {
        List<int[]> methods = readClassMethods(data, classDataOff);
        for (int i = 0; i < methods.size(); i++) {
            int coff = methods.get(i)[1];
            if (coff == 0) continue;
            boolean[] hit = new boolean[1];
            walkCode(data, coff, hit, null, null, targetStrIdx);
            if (hit[0]) return true;
        }
        return false;
    }

    private static int findStringIndex(byte[] data, int strOff, String[] strCache, String target) {
        int lo = 0;
        int hi = strCache.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            String s = getStr(data, strOff, strCache, mid);
            int cmp = s.compareTo(target);
            if (cmp == 0) return mid;
            if (cmp < 0) lo = mid + 1;
            else hi = mid - 1;
        }
        return -1;
    }

    private static int findMethodCodeOff(byte[] data, int classDataOff, int targetMethIdx) {
        List<int[]> methods = readClassMethods(data, classDataOff);
        for (int i = 0; i < methods.size(); i++) {
            int[] mc = methods.get(i);
            if (mc[0] == targetMethIdx) return mc[1];
        }
        return 0;
    }

    private static List<int[]> readClassMethods(byte[] data, int classDataOff) {
        List<int[]> out = new ArrayList<int[]>();
        int[] p = new int[]{classDataOff};
        int sf = readUleb128(data, p);
        int inf = readUleb128(data, p);
        int dm = readUleb128(data, p);
        int vm = readUleb128(data, p);
        for (int i = 0; i < sf + inf; i++) {
            readUleb128(data, p);
            readUleb128(data, p);
        }
        int midx = 0;
        for (int i = 0; i < dm; i++) {
            midx += readUleb128(data, p);
            readUleb128(data, p);
            int coff = readUleb128(data, p);
            out.add(new int[]{midx, coff});
        }
        midx = 0;
        for (int i = 0; i < vm; i++) {
            midx += readUleb128(data, p);
            readUleb128(data, p);
            int coff = readUleb128(data, p);
            out.add(new int[]{midx, coff});
        }
        return out;
    }

    private static void walkCode(byte[] data, int coff, boolean[] strHit,
                                 List<Integer> putFields, List<Integer> invokedMethods,
                                 int targetStrIdx) {
        int insnsSize = readInt(data, coff + 12);
        int base = coff + 16;
        int pc = 0;
        while (pc < insnsSize) {
            int u0 = readUShort(data, base + pc * 2);
            int op = u0 & 0xFF;
            if (op == 0x00) {
                int hi = u0 >>> 8;
                if (hi == 0x01 && pc + 1 < insnsSize) {
                    int sz = readUShort(data, base + (pc + 1) * 2);
                    pc += sz * 2 + 4;
                    continue;
                } else if (hi == 0x02 && pc + 1 < insnsSize) {
                    int sz = readUShort(data, base + (pc + 1) * 2);
                    pc += sz * 4 + 2;
                    continue;
                } else if (hi == 0x03 && pc + 3 < insnsSize) {
                    int ew = readUShort(data, base + (pc + 1) * 2);
                    int sz = readInt(data, base + (pc + 2) * 2);
                    pc += (sz * ew + 1) / 2 + 4;
                    continue;
                }
            } else if (strHit != null && op == 0x1a && pc + 1 < insnsSize) {
                if (readUShort(data, base + (pc + 1) * 2) == targetStrIdx) {
                    strHit[0] = true;
                    return;
                }
            } else if (strHit != null && op == 0x1b && pc + 2 < insnsSize) {
                if (readInt(data, base + (pc + 1) * 2) == targetStrIdx) {
                    strHit[0] = true;
                    return;
                }
            } else if (putFields != null && op == 0x5b && pc + 1 < insnsSize) {
                putFields.add(Integer.valueOf(readUShort(data, base + (pc + 1) * 2)));
            } else if (invokedMethods != null && (op == 0x6e || op == 0x6f || op == 0x74 || op == 0x75) && pc + 1 < insnsSize) {
                invokedMethods.add(Integer.valueOf(readUShort(data, base + (pc + 1) * 2)));
            }
            int step = OP_WIDTH[op];
            pc += step <= 0 ? 1 : step;
        }
    }

    private static int[] buildOpWidthTable() {
        int[] w = new int[256];
        for (int i = 0; i < 256; i++) w[i] = 1;
        int[] two = {0x02, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20, 0x22, 0x23, 0x29};
        for (int i = 0; i < two.length; i++) w[two[i]] = 2;
        for (int op = 0x2d; op <= 0x3d; op++) w[op] = 2;
        for (int op = 0x44; op <= 0x6d; op++) w[op] = 2;
        for (int op = 0x90; op <= 0xaf; op++) w[op] = 2;
        for (int op = 0xd0; op <= 0xe2; op++) w[op] = 2;
        int[] three = {0x03, 0x06, 0x09, 0x14, 0x17, 0x1b, 0x24, 0x25, 0x26, 0x2a, 0x2b, 0x2c, 0xfc, 0xfd};
        for (int i = 0; i < three.length; i++) w[three[i]] = 3;
        for (int op = 0x6e; op <= 0x72; op++) w[op] = 3;
        for (int op = 0x74; op <= 0x78; op++) w[op] = 3;
        w[0xfa] = 4;
        w[0xfb] = 4;
        w[0x18] = 5;
        return w;
    }

    private static boolean isObfuscatedClassParam(String desc) {
        return desc.length() > 2 && desc.charAt(0) == 'L'
                && !desc.startsWith("Ljava/") && !desc.startsWith("Lkotlin/")
                && !desc.startsWith("Landroid/");
    }

    private static String toJavaName(String desc) {
        if (desc == null || desc.isEmpty()) return "";
        if (desc.charAt(0) == 'L' && desc.charAt(desc.length() - 1) == ';') {
            return desc.substring(1, desc.length() - 1).replace('/', '.');
        }
        return desc;
    }

    private static String[] getProtoParams(byte[] data, int protoOff, int strOff,
                                           String[] strCache, int[] typeStrIdx, int pIdx) {
        int paramsOff = readInt(data, protoOff + pIdx * 12 + 8);
        if (paramsOff == 0) return new String[0];
        int cnt = readInt(data, paramsOff);
        String[] out = new String[cnt];
        for (int i = 0; i < cnt; i++) {
            out[i] = getType(data, strOff, strCache, typeStrIdx, readUShort(data, paramsOff + 4 + i * 2));
        }
        return out;
    }

    private static String getType(byte[] data, int strOff, String[] strCache, int[] typeStrIdx, int tIdx) {
        return getStr(data, strOff, strCache, typeStrIdx[tIdx]);
    }

    private static String getStr(byte[] data, int strOff, String[] strCache, int sIdx) {
        String s = strCache[sIdx];
        if (s != null) return s;
        int off = readInt(data, strOff + sIdx * 4);
        int[] p = new int[]{off};
        readUleb128(data, p); // skip utf16_size
        int start = p[0];
        int end = start;
        while (end < data.length && data[end] != 0) end++;
        s = new String(data, start, end - start, StandardCharsets.UTF_8);
        strCache[sIdx] = s;
        return s;
    }

    private static int readUleb128(byte[] data, int[] pos) {
        int result = 0;
        int shift = 0;
        int p = pos[0];
        while (true) {
            int b = data[p++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        pos[0] = p;
        return result;
    }

    private static int readUShort(byte[] data, int off) {
        return (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8);
    }

    private static int readInt(byte[] data, int off) {
        return (data[off] & 0xFF)
                | ((data[off + 1] & 0xFF) << 8)
                | ((data[off + 2] & 0xFF) << 16)
                | ((data[off + 3] & 0xFF) << 24);
    }

    private static boolean notEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
