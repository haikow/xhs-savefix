package com.chekayo.xhssavefix;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 小红书增强模块(com.xingin.xhs),三件事:
 *
 * 1) 解除「作者关闭下载/保存」(原 SaveFix 功能),两条门都拆:
 *    - 旧门:笔记数据带 com.xingin.entities.MediaSaveConfig,JSON "disable_save" -> getter b()。
 *      下载路径 DownloadController.onDownloadClick 里 if(b()){toast;return;}。hook 成恒 false。
 *    - 新门(v9.33.x 服务端灰度,issue #2):笔记详情下发权限数组
 *      [{"reason":"作者已关闭下载权限，无法保存","type":"image_download","enable":false},...],
 *      模型 com.xingin.entities.notedetail.FunctionSwitch(enable/reason/type, getter a/b/c)。
 *      长按面板(ap8/e)与分享面板(sv8/u)里「保存图片」按 switch==null||!a() 置灰。
 *      hook a():image_download/video_download 时强制 true。
 *      同结构的旧字段 ShareInfoDetail$Operate(type/.../disable/disableToast) 一并处理。
 *
 * 2) 去水印(保存到相册的图不叠水印):
 *    保存合成器 jm7.j.a(原图, 作者水印, 滤镜, AI标签, disableWaterMark, disableAiWaterMark):
 *      if(!disableWaterMark && 作者水印!=null) 画右下角作者昵称+水印图;
 *      if(!disableAiWaterMark && AI标签!=null) 画左下角「AI生成」标签。
 *    两个开关都是服务端字段:
 *      disableWaterMark  <- MediaSaveConfig.c() (JSON "disable_watermark")
 *      disableAiWaterMark<- ImageBean.u()       (JSON "disable_ai",仅 AIGC 帖有)
 *    注意方向:disable_watermark=true 才是不加水印。旧版模块把 c() 强制成 false,
 *    反而把作者水印强制画上了;现改为恒 true。AI 标签把 ImageBean.u() 恒 true,
 *    另加兜底 hook 混淆类 jm7.j.b()(AI 标签位图构造)返回 null(绑定 9.33.4,失败不致命)。
 *
 * 2.5) 视频保存(第三道门):长按面板通过后,点保存还会请求服务端
 *      GET /api/sns/v10/note/video/save?note_id=X,作者关闭时服务端回
 *      {"data":{"msg":"作者已关闭下载功能，可尝试其他分享方式","disable":true}},无下载地址。
 *      模块平时扫 /api/sns/ 响应缓存 noteId -> 播放用 h264 mp4 直链,
 *      拦到该接口 disable:true 时改写为 disable:false 并注入 download_url,让客户端正常落盘。
 *
 * 3) 采集(Harvest):在 app 进程内挂 okhttp interceptor,抓「搜索结果 / 笔记详情」响应体。
 *    小红书 okhttp3 未混淆,x-s/x-t 签名、登录态、设备指纹都由 app 自己完成,
 *    interceptor 拿到的是解好的明文响应,直接落盘 ndjson,供站外 pipeline 抽公司名/账号/方案。
 *    开关:创建文件 /sdcard/xhs-harvest/OFF 即停止采集(当纯 SaveFix 用),删掉恢复。
 */
public class XhsSaveFix implements IXposedHookLoadPackage {

    private static final String XHS = "com.xingin.xhs";
    private static final String CFG = "com.xingin.entities.MediaSaveConfig";
    private static final String FUNCTION_SWITCH = "com.xingin.entities.notedetail.FunctionSwitch";

    // 只落盘这些接口的响应(含公司名/账号/方案正文),避免图片流等噪声塞满磁盘。
    private static final String[] HARVEST_KEYS = {
        "/search/notes",     // 关键词搜索结果列表(标题+作者+红书号)
        "/search/videos",
        "/search/onebox",    // 企业号/品牌聚合卡
        "/search/user",      // 用户维度搜索结果(直接搜出相关账号)
        "/note/imagefeed",   // 图文笔记正文
        "/note/comment/list",      // 评论区(求内推/简历发我/楼主回复的微信邮箱)
        "/comment/l1/sub/page",    // 楼中楼:父评论+子评论(v1/interaction/comment/l1/sub/page)
        "/note/comment/sub_comments", // 楼中楼:子评论分页(v3)
        "/v10/note",         // 笔记详情 feed
        "/user/info",        // 用户主页详情(v3/user/info):昵称/简介/官网/联系方式 -> 公司归属+邮箱主力
        "/note/user/posted", // 用户发布的笔记(账号滚雪球:看这个号在发什么、@了谁)
    };

    private static final File OUT_DIR_PRIMARY = new File("/sdcard/xhs-harvest");
    // fallback:app 内部目录,一定可写,root adb pull 得到。
    private static final File OUT_DIR_FALLBACK =
        new File("/data/data/com.xingin.xhs/files/xhs-harvest");

    private static final Object WRITE_LOCK = new Object();
    private static volatile File resolvedOutFile = null;
    private static final long MAX_BODY = 512 * 1024; // 单条响应最多记 512KB

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!XHS.equals(lpparam.packageName)) return;
        try {
            Object proc = XposedHelpers.getObjectField(lpparam, "processName");
            if (proc instanceof String && !XHS.equals(proc)) return;
        } catch (Throwable ignored) {}

        hookSaveFix(lpparam);
        hookNoWatermark(lpparam);
        hookVideoDownloadBranch(lpparam);
        hookRawCdnImageSave(lpparam);
        hookNativeSaveSnackbar(lpparam);
        hookLivePhotoSave(lpparam);
        hookBatchSaveLongPress(lpparam);
        hookVideoAlbumChoice(lpparam);
        hookDownloadDisabledBadge(lpparam);
        hookCommentMediaSave(lpparam);
        UpdatePrompt.install(lpparam);
        hookHarvest(lpparam);
        maybeRunAutoDexAdapt(lpparam);
    }

    private final java.util.concurrent.atomic.AtomicBoolean sHookedVideoBranch =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean sHookedRawCdn =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean sHookedSnackbar =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean sHookedToast =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean sHookedLiveF =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean sHookedLiveC =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean sHookedLongPress =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean sHookedSharePanel =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean sHookedVideoAlbum =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    private boolean hasMissingObfuscatedHooks() {
        return !sHookedVideoBranch.get()
            || !sHookedRawCdn.get()
            || !sHookedSnackbar.get()
            || !sHookedToast.get()
            || !sHookedLiveF.get()
            || !sHookedLiveC.get()
            || !sHookedLongPress.get()
            || !sHookedSharePanel.get()
            || !sHookedVideoAlbum.get();
    }

    private void maybeRunAutoDexAdapt(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (!hasMissingObfuscatedHooks()) return;
        final ClassLoader cl = lpparam.classLoader;
        DexAutoAdapter.Mapping cached = DexAutoAdapter.loadCachedMapping(lpparam);
        if (cached != null) {
            applyAutoMapping(cl, cached);
        }
        if (!hasMissingObfuscatedHooks()) return;
        DexAutoAdapter.scheduleAsyncScan(lpparam, new DexAutoAdapter.Callback() {
            @Override
            public void onResolved(DexAutoAdapter.Mapping mapping) {
                applyAutoMapping(cl, mapping);
            }
        });
    }

    private void applyAutoMapping(ClassLoader cl, DexAutoAdapter.Mapping m) {
        if (m == null || cl == null) return;
        if (!sHookedVideoBranch.get() && !m.vidBranchCls.isEmpty() && !m.vidBranchMethod.isEmpty()) {
            tryHookVideoDownloadBranch(cl, m.vidBranchCls, m.vidBranchMethod,
                m.vidBranchP1, m.vidBranchP3, m.vidBranchP4, m.vidBranchP7,
                m.nfVideoGetter, m.viUrlGetter);
        }
        if (!sHookedRawCdn.get() && !m.rawImgCls.isEmpty() && !m.rawImgMethod.isEmpty()) {
            tryHookRawCdnImageSave(cl, m.rawImgCls, m.rawImgMethod);
        }
        if (!sHookedSnackbar.get() && !m.snackbarCls.isEmpty()) {
            tryHookNativeSaveSnackbar(cl, m.snackbarCls,
                m.sbShow, m.sbSuccess, m.sbDismiss, m.sbProgInt, m.sbProgSuffix, m.sbShareTrack,
                m.sbTitleV.isEmpty() ? "v" : m.sbTitleV,
                m.sbTitleW.isEmpty() ? "w" : m.sbTitleW);
        }
        if (!sHookedToast.get() && !m.toastCls.isEmpty() && !m.toastMethod.isEmpty()) {
            tryHookSaveToast(cl, m.toastCls, m.toastMethod);
        }
        if (!sHookedLiveF.get() && !m.liveCls.isEmpty() && !m.liveFMethod.isEmpty()) {
            tryHookLivePhotoF(cl, m.liveCls, m.liveFMethod);
        }
        if (!sHookedLiveC.get() && !m.liveCls.isEmpty() && !m.liveCMethod.isEmpty()
                && !m.liveCArg0.isEmpty() && !m.liveCArg1.isEmpty()) {
            tryHookLivePhotoC(cl, m.liveCls, m.liveCMethod, m.liveCArg0, m.liveCArg1);
        }
        if (!sHookedLongPress.get() && !m.lpCls.isEmpty() && !m.lpBMethod.isEmpty()) {
            tryHookLongPressPanel(cl, m.lpCls, m.lpCtor1, m.lpCtor2,
                m.lpBMethod, m.lpBArg0, m.lpBArg2, m.lpBArg3);
        }
        if (!sHookedSharePanel.get() && !m.shareTargets.isEmpty()) {
            int ok = 0;
            for (int i = 0; i < m.shareTargets.size(); i++) {
                String entry = m.shareTargets.get(i);
                int sep = entry.indexOf(':');
                if (sep <= 0 || sep >= entry.length() - 1) continue;
                if (tryHookSharePanelTarget(cl, entry.substring(0, sep), entry.substring(sep + 1))) {
                    ok++;
                }
            }
            if (ok > 0) sHookedSharePanel.set(true);
        }
        if (!sHookedVideoAlbum.get() && !m.vidAlbumCls.isEmpty() && !m.vidAlbumMethod.isEmpty()) {
            tryHookVideoAlbumChoice(cl, m.vidAlbumCls, m.vidAlbumMethod, m.vidAlbumP2);
        }
    }

    // ---------- 1. SaveFix ----------

    private static Method probeBooleanGetter(Class<?> cls, String fieldName, String... fallbacks) {
        if (cls != null && fieldName != null && !fieldName.isEmpty()) {
            try {
                java.lang.reflect.Field f = null;
                Class<?> cur = cls;
                while (cur != null && cur != Object.class) {
                    try {
                        f = cur.getDeclaredField(fieldName);
                        break;
                    } catch (NoSuchFieldException ignored) {
                        cur = cur.getSuperclass();
                    }
                }
                if (f != null && f.getType() == boolean.class) {
                    f.setAccessible(true);
                    java.lang.reflect.Constructor<?> ctor = cls.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    Object probe = ctor.newInstance();
                    for (Method m : cls.getDeclaredMethods()) {
                        if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                        if (m.getParameterTypes().length != 0) continue;
                        if (m.getReturnType() != boolean.class) continue;
                        try {
                            m.setAccessible(true);
                            f.setBoolean(probe, false);
                            if (!Boolean.FALSE.equals(m.invoke(probe))) continue;
                            f.setBoolean(probe, true);
                            if (Boolean.TRUE.equals(m.invoke(probe))) return m;
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (cls != null && fallbacks != null) {
            for (String name : fallbacks) {
                if (name == null || name.isEmpty()) continue;
                try {
                    Method m = cls.getDeclaredMethod(name);
                    if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())
                            && m.getReturnType() == boolean.class) {
                        m.setAccessible(true);
                        return m;
                    }
                } catch (NoSuchMethodException ignored) {}
            }
        }
        return null;
    }

    private static Method findMethodOrByParams(Class<?> cls, String preferredName, Class<?>... pts) {
        if (cls == null) return null;
        if (preferredName != null && !preferredName.isEmpty()) {
            try {
                Method m = cls.getDeclaredMethod(preferredName, pts);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {}
        }
        for (Method m : cls.getDeclaredMethods()) {
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            if (pts.length == 1 && pts[0] == int.class && m.getName().startsWith("set")) continue;
            Class<?>[] mp = m.getParameterTypes();
            if (mp.length != pts.length) continue;
            boolean ok = true;
            for (int i = 0; i < pts.length; i++) {
                if (mp[i] != pts[i]) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Object makeEnabledFunctionSwitch(Class<?> fsCls, String type) throws Throwable {
        Object sw = fsCls.getDeclaredConstructor().newInstance();
        XposedHelpers.setObjectField(sw, "type", type);
        java.lang.reflect.Field enF = fsCls.getDeclaredField("enable");
        enF.setAccessible(true);
        enF.setBoolean(sw, true);
        XposedHelpers.setObjectField(sw, "reason", "");
        try {
            XposedHelpers.setObjectField(sw, "toast", "");
        } catch (Throwable ignored) {}
        return sw;
    }

    private void hookSaveFix(XC_LoadPackage.LoadPackageParam lpparam) {
        // 旧门:disable_save -> 动态哨兵探测 getter(回退 b()),恒 false,DownloadController.onDownloadClick 放行。
        try {
            Class<?> cfgCls = lpparam.classLoader.loadClass(CFG);
            Method mDisableSave = probeBooleanGetter(cfgCls, "disableSaveMedia", "b");
            if (mDisableSave != null) {
                XposedBridge.hookMethod(mDisableSave, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (Boolean.TRUE.equals(param.getResult())) param.setResult(Boolean.FALSE);
                    }
                });
                XposedBridge.log("[xhs-savefix] hooked MediaSaveConfig." + mDisableSave.getName()
                    + "() (disableSaveMedia) -> false");
            } else {
                XposedBridge.log("[xhs-savefix] MediaSaveConfig disableSaveMedia getter not found");
            }
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook MediaSaveConfig disableSaveMedia failed: " + t);
        }

        // 新门(issue #2):服务端权限数组 FunctionSwitch[type/enable/reason(/toast)]。
        // enable getter 动态哨兵探测(回退 a());直接读未混淆字段 "type" 以兼容各版本。
        // 仅对图片/视频下载类型强制 enable=true,不动 edit/privacy 等作者自己的管理开关。
        try {
            Class<?> fsCls = lpparam.classLoader.loadClass(FUNCTION_SWITCH);
            Method mEnable = probeBooleanGetter(fsCls, "enable", "a");
            if (mEnable != null) {
                XposedBridge.hookMethod(mEnable,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (Boolean.TRUE.equals(param.getResult())) return;
                                Object type = XposedHelpers.getObjectField(param.thisObject, "type");
                                if ("image_download".equals(type) || "video_download".equals(type)) {
                                    param.setResult(Boolean.TRUE);
                                }
                            } catch (Throwable t) { // 宿主改混淆名时不许异常穿透进保存菜单
                                XposedBridge.log("[xhs-savefix] FunctionSwitch enable cb err: " + t);
                            }
                        }
                    });
                XposedBridge.log("[xhs-savefix] hooked FunctionSwitch." + mEnable.getName()
                    + "() (image/video_download enable) -> true");
            } else {
                XposedBridge.log("[xhs-savefix] FunctionSwitch enable getter not found");
            }
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook FunctionSwitch enable failed: " + t);
        }

        // 空窗期兜底: 首次点进未缓存帖子时,详情接口未返回前 NoteFeed.functionSwitch 为 null 或缺少下载项。
        // 长按菜单 tu9.g$a.a 在找不到 image_download 时直接置灰,不会调用 FunctionSwitch.a()。
        // 这里用哨兵对象动态定位 functionSwitch 的 getter(零硬编码混淆名,自动兼容 9.60.1 l0() / 9.56.0 i0()),
        // 仅在返回值缺少 image_download/video_download 时补齐启用态合成对象,不改动原字段。
        try {
            Class<?> nfCls = XposedHelpers.findClass("com.xingin.entities.notedetail.NoteFeed", lpparam.classLoader);
            Class<?> fsCls = XposedHelpers.findClass(FUNCTION_SWITCH, lpparam.classLoader);
            Object probe = nfCls.getDeclaredConstructor().newInstance();
            List<Object> sentinel = new java.util.ArrayList<>();
            XposedHelpers.setObjectField(probe, "functionSwitch", sentinel);
            Method fsGetter = null;
            for (Method m : nfCls.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                if (m.getParameterTypes().length != 0) continue;
                if (m.getReturnType() != List.class) continue;
                try {
                    m.setAccessible(true);
                    if (m.invoke(probe) == sentinel) {
                        fsGetter = m;
                        break;
                    }
                } catch (Throwable ignored) {}
            }
            if (fsGetter != null) {
                final Object imgSwitch = makeEnabledFunctionSwitch(fsCls, "image_download");
                final Object vidSwitch = makeEnabledFunctionSwitch(fsCls, "video_download");
                final List<Object> fallbackList = java.util.Collections.unmodifiableList(
                    java.util.Arrays.asList(imgSwitch, vidSwitch));
                XposedBridge.hookMethod(fsGetter, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object res = param.getResult();
                            if (res == null) {
                                param.setResult(fallbackList);
                                return;
                            }
                            if (!(res instanceof List)) return;
                            List<?> list = (List<?>) res;
                            if (list.isEmpty()) {
                                param.setResult(fallbackList);
                                return;
                            }
                            boolean hasImg = false;
                            boolean hasVid = false;
                            for (int i = 0; i < list.size(); i++) {
                                Object item = list.get(i);
                                if (item == null) continue;
                                String type = safeStrField(item, "type");
                                if ("image_download".equals(type)) hasImg = true;
                                else if ("video_download".equals(type)) hasVid = true;
                                if (hasImg && hasVid) return;
                            }
                            List<Object> copy = new java.util.ArrayList<Object>(list.size() + 2);
                            copy.addAll(list);
                            if (!hasImg) copy.add(imgSwitch);
                            if (!hasVid) copy.add(vidSwitch);
                            param.setResult(copy);
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-savefix] NoteFeed.functionSwitch fallback err: " + t);
                        }
                    }
                });
                XposedBridge.log("[xhs-savefix] hooked NoteFeed." + fsGetter.getName()
                    + "() (functionSwitch fallback -> image/video_download enabled)");
            } else {
                XposedBridge.log("[xhs-savefix] NoteFeed functionSwitch getter not found (non-fatal)");
            }
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook NoteFeed functionSwitch fallback failed (non-fatal): " + t);
        }

        // 兼容旧字段:shareInfo.function_entries 的 Operate.disable 动态哨兵探测(回退 a()),
        // 直接读未混淆字段 "type" 以兼容各版本。
        try {
            Class<?> opCls = lpparam.classLoader.loadClass("com.xingin.entities.ShareInfoDetail$Operate");
            Method mDisable = probeBooleanGetter(opCls, "disable", "a");
            if (mDisable != null) {
                XposedBridge.hookMethod(mDisable, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!Boolean.TRUE.equals(param.getResult())) return;
                            Object type = XposedHelpers.getObjectField(param.thisObject, "type");
                            if ("image_download".equals(type) || "video_download".equals(type)) {
                                param.setResult(Boolean.FALSE);
                            }
                        } catch (Throwable t) { // 宿主改混淆名时不许异常穿透进保存菜单
                            XposedBridge.log("[xhs-savefix] Operate disable cb err: " + t);
                        }
                    }
                });
                XposedBridge.log("[xhs-savefix] hooked ShareInfoDetail$Operate." + mDisable.getName()
                    + "() (image/video_download disable) -> false");
            } else {
                XposedBridge.log("[xhs-savefix] ShareInfoDetail$Operate disable getter not found");
            }
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook Operate disable failed: " + t);
        }
    }

    // ---------- 1.5 去水印 ----------

    private void hookNoWatermark(XC_LoadPackage.LoadPackageParam lpparam) {
        // 作者水印:disable_watermark -> 动态哨兵探测 getter(回退 c()),恒 true(=不画水印)。
        // 合成器判定 if(!disableWaterMark && wm!=null) draw,见 jm7.j.a()。
        try {
            Class<?> cfgCls = lpparam.classLoader.loadClass(CFG);
            Method mDisableWm = probeBooleanGetter(cfgCls, "disableWaterMark", "c");
            if (mDisableWm != null) {
                XposedBridge.hookMethod(mDisableWm, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (UpdatePrompt.isRemoveWatermarkEnabledCached()) {
                            param.setResult(Boolean.TRUE);
                        }
                    }
                });
                XposedBridge.log("[xhs-savefix] hooked MediaSaveConfig." + mDisableWm.getName()
                    + "() (disableWaterMark) -> true");
            } else {
                XposedBridge.log("[xhs-savefix] MediaSaveConfig disableWaterMark getter not found");
            }
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook MediaSaveConfig disableWaterMark failed: " + t);
        }

        // AI生成标签:disable_ai -> 动态哨兵探测 getter(回退 getDisableAi/w/u)。
        try {
            Class<?> imgCls = lpparam.classLoader.loadClass("com.xingin.entities.ImageBean");
            Method mAi = probeBooleanGetter(imgCls, "disableAi", "getDisableAi", "w", "u");
            if (mAi != null) {
                XposedBridge.hookMethod(mAi, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (UpdatePrompt.isRemoveWatermarkEnabledCached()
                                && !Boolean.TRUE.equals(param.getResult())) {
                            param.setResult(Boolean.TRUE);
                        }
                    }
                });
                XposedBridge.log("[xhs-savefix] hooked ImageBean." + mAi.getName()
                    + "() (disable_ai) -> true");
            } else {
                XposedBridge.log("[xhs-savefix] hook ImageBean disable_ai failed: no boolean getter found");
            }
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook ImageBean disable_ai failed: " + t);
        }

        // 兜底(9.33.x 的 jm7.j.b)已移除:合成器条件是 !disableAi && 标签!=null,
        // 上面的 u() 恒 true 后永不绘制,b() 兜底冗余;且 jm7 是混淆名每版轮换
        // (9.54.1 已变),留着只会刷启动失败日志。若服务端不再下发 disable_ai 再重启此兜底。
    }

    // ---------- 2. Harvest ----------

    private void hookHarvest(final XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader cl = lpparam.classLoader;
        appClassLoader = cl;
        final Class<?> interceptorCls;
        try {
            interceptorCls = cl.loadClass("okhttp3.Interceptor");
        } catch (Throwable t) {
            XposedBridge.log("[xhs-harvest] okhttp3.Interceptor not found, skip: " + t);
            return;
        }

        // 缓存 OkHttp 反射句柄，消除每次 HTTP 请求的重复方法查找开销
        final java.lang.reflect.Method[] okMethods = new java.lang.reflect.Method[8];
        // [0]=chain.request, [1]=chain.call, [2]=chain.proceed, [3]=req.url, [4]=req.method, [5]=resp.code, [6]=resp.peekBody, [7]=body.string
        final java.lang.reflect.Field[] callClientField = new java.lang.reflect.Field[1];

        // 反射代理实现 okhttp3.Interceptor,插进每个 OkHttpClient 的 application interceptors。
        final Object interceptorProxy = Proxy.newProxyInstance(cl,
            new Class<?>[]{interceptorCls}, new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                    if (!"intercept".equals(method.getName()) || args == null || args.length != 1) {
                        // equals/hashCode/toString 等默认行为
                        if ("toString".equals(method.getName())) return "xhs-harvest-interceptor";
                        if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                        if ("equals".equals(method.getName())) return proxy == args[0];
                        return null;
                    }
                    Object chain = args[0];
                    Object request;
                    try {
                        Method mReq = okMethods[0];
                        if (mReq == null) {
                            mReq = chain.getClass().getMethod("request");
                            okMethods[0] = mReq;
                        }
                        request = mReq.invoke(chain);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause() == null ? e : e.getCause(); // 还原原始异常
                    }
                    if (sApiClient == null) {
                        try { // 记下真正服务 API 请求的 client(带鉴权链),楼中楼自动展开要用
                            Method mCall = okMethods[1];
                            if (mCall == null) {
                                mCall = chain.getClass().getMethod("call");
                                okMethods[1] = mCall;
                            }
                            Object callObj = mCall.invoke(chain);
                            java.lang.reflect.Field cf = callClientField[0];
                            if (cf == null) {
                                cf = callObj.getClass().getDeclaredField("client");
                                cf.setAccessible(true);
                                callClientField[0] = cf;
                            }
                            Object clObj = cf.get(callObj);
                            if (clObj != null) sApiClient = clObj;
                        } catch (Throwable ignored) {}
                    }
                    Object response;
                    try {
                        Method mProc = okMethods[2];
                        if (mProc == null) {
                            mProc = chain.getClass().getMethod("proceed", request.getClass());
                            okMethods[2] = mProc;
                        }
                        response = mProc.invoke(chain, request);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        Throwable c = e.getCause() == null ? e : e.getCause();
                        if (c instanceof java.io.IOException || c instanceof RuntimeException
                                || c instanceof Error) throw c;
                        throw new RuntimeException(c);
                    }
                    String reqUrl = null;
                    String peekedBody = null;
                    int respCode = -1;
                    try {
                        Method mUrl = okMethods[3];
                        if (mUrl == null) {
                            mUrl = request.getClass().getMethod("url");
                            okMethods[3] = mUrl;
                        }
                        reqUrl = String.valueOf(mUrl.invoke(request));
                    } catch (Throwable ignored) {}
                    if (reqUrl != null && reqUrl.contains("/api/sns/")) {
                        try {
                            Method mCode = okMethods[5];
                            if (mCode == null) {
                                mCode = response.getClass().getMethod("code");
                                okMethods[5] = mCode;
                            }
                            respCode = ((Integer) mCode.invoke(response)).intValue();
                        } catch (Throwable ignored) {}
                        if (respCode >= 200 && respCode < 300) {
                            try {
                                Method mPeek = okMethods[6];
                                if (mPeek == null) {
                                    mPeek = response.getClass().getMethod("peekBody", long.class);
                                    okMethods[6] = mPeek;
                                }
                                Object peek = mPeek.invoke(response, Long.valueOf(MAX_BODY));
                                if (peek != null) {
                                    Method mStr = okMethods[7];
                                    if (mStr == null) {
                                        mStr = peek.getClass().getMethod("string");
                                        okMethods[7] = mStr;
                                    }
                                    peekedBody = (String) mStr.invoke(peek);
                                }
                            } catch (Throwable ignored) {}
                        }
                        try {
                            response = maybeVideoSaveFix(reqUrl, peekedBody, response);
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-savefix] video fix err: " + t);
                        }
                    }
                    try {
                        if (reqUrl != null && !isOff()) {
                            maybeCapture(request, response, reqUrl, respCode, peekedBody, okMethods);
                        }
                    } catch (Throwable t) {
                        XposedBridge.log("[xhs-harvest] capture err: " + t);
                    }
                    return response;
                }
            });

        try {
            XposedHelpers.findAndHookMethod("okhttp3.OkHttpClient$Builder", cl, "build",
                new XC_MethodHook() {
                    @Override
                    @SuppressWarnings("unchecked")
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            List<Object> its = (List<Object>) XposedHelpers.getObjectField(
                                param.thisObject, "interceptors");
                            if (its != null && !its.contains(interceptorProxy)) {
                                its.add(interceptorProxy);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-harvest] inject interceptor failed: " + t);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        // 记录宿主构建的 client(楼中楼自动展开要借它的签名链)
                        try {
                            Object built = param.getResult();
                            if (built != null) rememberClient(built);
                        } catch (Throwable ignored) {}
                    }
                });
            XposedBridge.log("[xhs-harvest] armed: hooked OkHttpClient$Builder.build()");
        } catch (Throwable t) {
            XposedBridge.log("[xhs-harvest] hook build() failed: " + t);
        }
    }

    // ---------- 1.7 楼中楼自动展开(借宿主 OkHttpClient 主动发子评论请求) ----------

    // okhttp interceptor 本身是被动的;但模块跑在宿主进程里,可以拿着宿主构建的
    // OkHttpClient 主动 enqueue 请求——x-s/x-t 签名由宿主自己的 interceptor 链完成,
    // 等于"借宿主的手"发请求。响应天然流经我们注入的 interceptor,自动落盘。
    // 场景:抓评论区时发现 sub_has_more 的楼,自动把每个楼的子评论拉全,不用人点"展开回复"。
    private static final java.util.List<Object> HOST_CLIENTS =
        java.util.Collections.synchronizedList(new java.util.ArrayList<Object>());
    private static volatile Object sApiClient = null;   // 已验证能用的 client
    private static final java.util.Set<String> EXPANDED_ROOTS =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static final java.util.Set<String> SEEN_SUB_IDS =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    // 主动发起的子评论请求登记(noteId|commentId|start原值),响应回流时消费标记。
    // 只有带标记的响应才触发续抓链;宿主 UI 自己翻页的响应只落盘不触发。
    // 根因修复:宿主分页响应也流经我们注入的 interceptor,此前对每个 sub_comments
    // 响应都无条件 queueNextSubPage,造成"宿主翻页 × 模块续抓"乘法放大
    // (上游反馈用户翻 3 次评论产生 2317 次请求的失控根因)。
    // 不碰撞保证(2026-11-15 实测宿主 URL):宿主 start 传 JSON 游标对象
    // (%7B%22cursor%22...),模块只传纯子评 id 或空串,同一楼同游标不会串。
    private static final java.util.Set<String> SELF_PENDING =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private static void registerSelf(String noteId, String commentId, String start) {
        if (SELF_PENDING.size() > 200) SELF_PENDING.clear(); // 泄漏兜底(请求失败标记残留)
        SELF_PENDING.add(noteId + "|" + commentId + "|" + (start == null ? "" : start));
    }

    private static boolean consumeSelf(String url) {
        String nid = queryParam(url, "note_id");
        String cid = queryParam(url, "comment_id");
        if (nid == null || cid == null) return false;
        String st = queryParam(url, "start");
        return SELF_PENDING.remove(nid + "|" + cid + "|" + (st == null ? "" : st));
    }
    private static final int MAX_PAGES_PER_FLOOR = 3;   // 单楼子页上限(每页5条,覆盖15条子评足够)
    private static final int MAX_FLOORS_PER_NOTE = 40;  // 单帖排队楼层数上限
    private static final java.util.concurrent.ExecutorService EXPAND_POOL =
        java.util.concurrent.Executors.newSingleThreadExecutor();
    private static volatile long sLastExpandAt = 0L;
    private static volatile int sExpandCount = 0;
    private static final int EXPAND_MAX_PER_RUN = 60;   // 单进程会话上限,风控友好
    // 人像节奏规则(见 tools/README.md):默认 stealth 档像人;harvest 目录建 FAST 文件切 verify 快档
    private static volatile int sPauseCounter = 0;
    private static volatile int sPauseAt = 5 + (int) (Math.random() * 5); // 每 5-9 个请求插一次阅读停顿

    private static volatile long sFastModeCacheMs = 0L;
    private static volatile boolean sFastModeCacheVal = false;
    private static volatile long sOffCacheMs = 0L;
    private static volatile boolean sOffCacheVal = false;
    private static volatile long sProbeCacheMs = 0L;
    private static volatile boolean sProbeCacheVal = false;

    private static boolean fastMode() {
        long now = System.currentTimeMillis();
        if (now - sFastModeCacheMs < 5000L) return sFastModeCacheVal;
        boolean v = new File(OUT_DIR_PRIMARY, "FAST").exists()
            || new File(OUT_DIR_FALLBACK, "FAST").exists();
        sFastModeCacheVal = v;
        sFastModeCacheMs = now;
        return v;
    }

    /** 下一个请求前要等的毫秒数:verify 0.8-1.5s;stealth 2-6s,每 5-9 个请求加 8-20s 阅读停顿 */
    private static long nextGap() {
        long g = fastMode() ? 800 + (long) (Math.random() * 700)
                            : 2000 + (long) (Math.random() * 4000);
        if (!fastMode() && ++sPauseCounter % sPauseAt == 0) {
            g += 8000 + (long) (Math.random() * 12000);
            sPauseAt = 5 + (int) (Math.random() * 5); // 重新随机下一个停顿点
        }
        return g;
    }

    // 已展开楼层持久化(宿主 filesDir),重装/重启不重复请求
    private static volatile boolean sRootsLoaded = false;
    private static File rootsFile() {
        return new File(OUT_DIR_FALLBACK, "expanded_roots.txt");
    }
    private static void loadExpandedRoots() {
        if (sRootsLoaded) return;
        synchronized (EXPANDED_ROOTS) {
            if (sRootsLoaded) return;
            try {
                java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader(rootsFile()));
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) EXPANDED_ROOTS.add(line);
                }
                r.close();
            } catch (Throwable ignored) {}
            sRootsLoaded = true;
        }
    }
    private static void persistRoot(String key) {
        try {
            java.io.FileWriter w = new java.io.FileWriter(rootsFile(), true);
            w.write(key + "\n");
            w.close();
        } catch (Throwable ignored) {}
    }

    private static final java.util.Map<String, Integer> PAGE_COUNTERS =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static int pageCounter(String key) {
        Integer v = PAGE_COUNTERS.get(key);
        return v == null ? 0 : v;
    }
    private static void bumpCounter(String key) {
        PAGE_COUNTERS.put(key, pageCounter(key) + 1);
    }

    private static void rememberClient(Object client) {
        synchronized (HOST_CLIENTS) {
            if (HOST_CLIENTS.size() >= 8) HOST_CLIENTS.remove(0);
            HOST_CLIENTS.add(client);
        }
    }

    /** 捕获到主评论分页后,把其中 sub_has_more 的楼排队自动展开 */
    private static void autoExpandSubComments(String url, String body) {
        if (sExpandCount >= EXPAND_MAX_PER_RUN) return;
        loadExpandedRoots();
        final String noteId = queryParam(url, "note_id");
        if (noteId == null) return;
        try {
            org.json.JSONObject o = new org.json.JSONObject(body);
            org.json.JSONObject d = o.optJSONObject("data");
            org.json.JSONArray cs = d == null ? null : d.optJSONArray("comments");
            if (cs == null) return;
            final java.util.List<String> roots = new java.util.ArrayList<>();
            for (int i = 0; i < cs.length(); i++) {
                org.json.JSONObject c = cs.optJSONObject(i);
                if (c == null) continue;
                loadExpandedRoots();
                org.json.JSONArray pre = c.optJSONArray("sub_comments");
                if (pre != null) {
                    for (int j = 0; j < pre.length(); j++) {
                        org.json.JSONObject p0 = pre.optJSONObject(j);
                        if (p0 != null) SEEN_SUB_IDS.add(p0.optString("id", ""));
                    }
                }
                org.json.JSONArray inl = c.optJSONArray("sub_comments");
                int inline = inl == null ? 0 : inl.length();
                boolean more = c.optBoolean("sub_has_more", false);
                int cnt = c.optInt("sub_comment_count", 0);
                // 注意:服务端对部分楼不下发 sub_has_more,且内联条与子评列表可能不同步
                // (实测 sub_cnt=1、内联=1 但内联那条不在子评列表里),因此只要 cnt>0 就排队,
                // expanded_roots 持久化兜底保证每楼只发一轮。
                if (!more && cnt <= 0) continue;
                String rid = c.optString("id", "");
                if (rid.isEmpty()) continue;
                String key = noteId + "/" + rid;
                if (!EXPANDED_ROOTS.add(key)) continue;
                persistRoot(key);
                // 逆向结论(mr7/a + SubCommentLoadMoreBinderV2 链):宿主正常浏览时
                // startId 恒为空串(n0()/x() 都返回 "");内联预览条不在子评分页序列里,
                // 拿它当游标会取空。首采页永远 start="",续页由 queueNextSubPage 链式翻。
                roots.add(rid + "|");
            }
            if (roots.isEmpty()) return;
            // 单帖楼层数上限: 防大评论区一次性排满队列
            int queuedForNote = 0;
            for (String k : EXPANDED_ROOTS) {
                if (k.startsWith(noteId + "/")) queuedForNote++;
            }
            int overflow = roots.size() + queuedForNote - MAX_FLOORS_PER_NOTE;
            if (overflow > 0) {
                roots.subList(Math.max(0, roots.size() - overflow), roots.size()).clear();
                XposedBridge.log("[xhs-harvest] 单帖楼层数截断" + overflow
                    + " (累计" + queuedForNote + ",上限" + MAX_FLOORS_PER_NOTE + ")");
            }
            final ClassLoader cl2 = appClassLoader;
            EXPAND_POOL.execute(new Runnable() {
                @Override
                public void run() {
                    for (String pair : roots) {
                        String rid = pair;
                        String startArg = "";
                        int bar = pair.indexOf('|');
                        if (bar > 0) { rid = pair.substring(0, bar); startArg = pair.substring(bar + 1); }
                        if (sExpandCount >= EXPAND_MAX_PER_RUN) break;
                        try {
                            long gap = nextGap() - (System.currentTimeMillis() - sLastExpandAt);
                            if (gap > 0) Thread.sleep(gap);
                            sLastExpandAt = System.currentTimeMillis();
                            sExpandCount++;
                            persistRoot(noteId + "/" + rid);
                            // 逆向确认的精确路径(与宿主 UI 完全同参):kr9.c 单例 → CommentService(edith)
                            //   → getSubCommentsV3(noteId, rid, start="", num=5, source="", filter="",
                            //     top="", top_v2="", page_context="", scene="", re_expand=false)
                            // 签名/shield/公共参数/sid 全由宿主栈补;响应流经我们的 interceptor 落盘。
                            Class<?> svcCls = cl2.loadClass(
                                "com.xingin.matrix.comment.model.service.CommentService");
                            Object registry = serviceRegistry(cl2);
                            Object svc = XposedHelpers.callMethod(registry, "b", svcCls);
                            registerSelf(noteId, rid, startArg); // 首页响应回流时凭此标记续抓
                            Object obs = callSubComments(svc, cl2, noteId, rid, startArg);
                            XposedHelpers.callMethod(obs, "subscribe");
                            XposedBridge.log("[xhs-harvest] auto-expand fired " + noteId + "/" + rid);
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-harvest] auto-expand err: " + t);
                        }
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private static Object noopConsumer(ClassLoader cl) {
        try {
            Class<?> c = cl.loadClass("io.reactivex.functions.Consumer");
            return java.lang.reflect.Proxy.newProxyInstance(cl, new Class<?>[]{c},
                new java.lang.reflect.InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, java.lang.reflect.Method m, Object[] a) {
                        return null;
                    }
                });
        } catch (Throwable t) {
            return null;
        }
    }

    // 子评论每页服务端上限 5 条;页间隔与楼层间隔同规则(人像节奏)
    // 防失控: 页数上限/楼层数上限/新增性校验(0新增立即停链)/指数退避
    private static void queueNextSubPage(String url, String body) {
        try {
            if (sExpandCount >= EXPAND_MAX_PER_RUN) return;
            org.json.JSONObject o = new org.json.JSONObject(body);
            org.json.JSONObject d = o.optJSONObject("data");
            if (d == null || !d.optBoolean("has_more", false)) return;
            org.json.JSONArray cs = d.optJSONArray("comments");
            if (cs == null || cs.length() == 0) return;
            // 新增性校验: 本页所有子评都已见过 → 游标未前进,立即终止(防服务器游标循环)
            int fresh = 0;
            for (int i = 0; i < cs.length(); i++) {
                org.json.JSONObject c = cs.optJSONObject(i);
                if (c != null && SEEN_SUB_IDS.add(c.optString("id", ""))) fresh++;
            }
            if (fresh == 0) {
                XposedBridge.log("[xhs-harvest] 子页0新增,终止该楼续抓(防游标循环)");
                return;
            }
            org.json.JSONObject last = cs.optJSONObject(cs.length() - 1);
            String startId = last == null ? null : last.optString("id", "");
            if (startId == null || startId.isEmpty()) return;
            final String noteId = queryParam(url, "note_id");
            final String commentId = queryParam(url, "comment_id");
            if (noteId == null || commentId == null) return;
            // 页数上限: 同一楼的页计数器(noteId/commentId/#pages)。
            // 计数器只数续页(首页在 autoExpandSubComments 发,不进这里),
            // 含首页总共 MAX_PAGES_PER_FLOOR 页 → 续页数到 MAX-1 就停(实测曾 off-by-one 到 4 页)。
            String pageKey = noteId + "/" + commentId + "#pages";
            int pages = pageCounter(pageKey);
            if (pages >= MAX_PAGES_PER_FLOOR - 1) {
                XposedBridge.log("[xhs-harvest] 该楼已达页数上限(" + MAX_PAGES_PER_FLOOR + "),停止续抓");
                return;
            }
            bumpCounter(pageKey);
            final String start = startId;
            final ClassLoader cl2 = appClassLoader;
            if (!EXPANDED_ROOTS.add(noteId + "/" + commentId + "#p" + startId)) return;
            EXPAND_POOL.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        long gap = nextGap() - (System.currentTimeMillis() - sLastExpandAt);
                        if (gap > 0) Thread.sleep(gap);
                        sLastExpandAt = System.currentTimeMillis();
                        sExpandCount++;
                        Object registry = serviceRegistry(cl2);
                        Object svc = XposedHelpers.callMethod(registry, "b",
                                cl2.loadClass("com.xingin.matrix.comment.model.service.CommentService"));
                        registerSelf(noteId, commentId, start); // 续页响应回流时凭此标记再续
                        Object obs = callSubComments(svc, cl2, noteId, commentId, start);
                        XposedHelpers.callMethod(obs, "subscribe");
                        XposedBridge.log("[xhs-harvest] auto-expand next-page " + noteId + "/"
                                + commentId + " start=" + start);
                    } catch (Throwable t) {
                        XposedBridge.log("[xhs-harvest] next-page err: " + t);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }


    /** Retrofit 服务注册表单例。9.33.x=kr9.c,9.54.x=i0b.c,9.56.0=q8b.c;
     *  静态字段名随混淆轮换(f236068a/a),一律用"静态自类型字段"扫描兜底。 */
    private static Object serviceRegistry(ClassLoader cl) throws Throwable {
        java.util.List<String> cands = new java.util.ArrayList<String>();
        String resolved = DexAutoAdapter.sResolvedSvcRegistry;
        if (resolved != null && !resolved.isEmpty()) cands.add(resolved);
        cands.add("r6b.c");
        cands.add("q8b.c");
        cands.add("i0b.c");
        cands.add("kr9.c");
        for (int ci = 0; ci < cands.size(); ci++) {
            String name = cands.get(ci);
            try {
                Class<?> kls = cl.loadClass(name);
                for (Class<?> c = kls; c != null; c = c.getSuperclass()) {
                    for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())
                                && f.getType().getName().equals(c.getName())) {
                            f.setAccessible(true);
                            return f.get(null);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        throw new IllegalStateException("comment service registry not found (q8b.c/i0b.c/kr9.c)");
    }

    /** getSubCommentsV3 兼容调用:9.33.x 11 参,9.54.x 末尾新增 @t("container")(宿主
     *  AB 关闭时也传空串,ya9/h.h() 逆向确认) → 先试 12 参,回退 11 参。 */
    private static Object callSubComments(Object svc, ClassLoader cl,
            Object noteId, Object commentId, String start) throws Throwable {
        try {
            return XposedHelpers.callMethod(svc, "getSubCommentsV3",
                    noteId, commentId, start, 5, "", "", "", "", "", "", Boolean.FALSE, "");
        } catch (Throwable t12) {
            return XposedHelpers.callMethod(svc, "getSubCommentsV3",
                    noteId, commentId, start, 5, "", "", "", "", "", "", Boolean.FALSE);
        }
    }

    private static String uriHost(String url) {
        try {
            java.net.URI u = java.net.URI.create(url);
            return u.getScheme() + "://" + u.getHost();
        } catch (Throwable t) {
            return "https://edith.xiaohongshu.com";
        }
    }

    /** 用宿主 client 发 GET;逐个尝试记住的 client,成功者记为 sApiClient。响应由我们自己的 interceptor 落盘。 */
    private static String fetchViaHost(String urlStr) throws Throwable {
        List<Object> tries = new java.util.ArrayList<>();
        if (sApiClient != null) tries.add(sApiClient);
        synchronized (HOST_CLIENTS) { tries.addAll(HOST_CLIENTS); }
        Throwable last = null;
        for (Object client : tries) {
            try {
                Class<?> rbCls = appClassLoader.loadClass("okhttp3.Request$Builder");
                Object rb = rbCls.getDeclaredConstructor().newInstance();
                XposedHelpers.callMethod(rb, "url", urlStr);
                Object req = XposedHelpers.callMethod(rb, "build");
                Object call = XposedHelpers.callMethod(client, "newCall", req);
                Object resp = XposedHelpers.callMethod(call, "execute");
                try {
                    int code = (int) XposedHelpers.callMethod(resp, "code");
                    Object body = XposedHelpers.callMethod(resp, "body");
                    String text = body == null ? "" : (String) XposedHelpers.callMethod(body, "string");
                    // HTTP 200 不够:业务码 -100(登录已过期)说明这个 client 没挂鉴权链,换下一个
                    XposedBridge.log("[xhs-harvest] client try: code=" + code
                            + " head=" + text.substring(0, Math.min(80, text.length())).replace('\n',' '));
                    if (code == 200 && text.startsWith("{") && !text.contains("登录已过期")
                            && !text.contains("\"success\":false")) {
                        sApiClient = client;
                        return text;
                    }
                } finally {
                    try { XposedHelpers.callMethod(resp, "close"); } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                XposedBridge.log("[xhs-harvest] client try err: " + t);
                last = t;
            }
        }
        if (last != null) throw last;
        return null;
    }

    // ---------- 1.8 视频保存(第三道门) ----------

    // 视频保存除了 FunctionSwitch 菜单门,还有服务端接口门:
    //   GET /api/sns/v10/note/video/save?note_id=X
    // 作者关闭时返回 {"result":0,"success":true,"data":{"msg":"作者已关闭下载功能，可尝试其他分享方式",
    //   "note_id":"X","disable":true}},没有 download_url;模型 wj6.f(disable/status/note_id/download_url/msg)。
    // 策略:平时扫 /api/sns/ 响应,缓存 noteId -> 播放用 h264 mp4 直链(video_info_v2.stream.h264[0].master_url);
    // 拦到 video/save 的 disable:true 时,改写为 disable:false 并注入 download_url,让客户端走正常下载落盘。
    private static final java.util.Map<String, String> VIDEO_URLS =
        new java.util.concurrent.ConcurrentHashMap<String, String>();
    private static final java.util.regex.Pattern P_MASTER_MP4 = java.util.regex.Pattern.compile(
        "\"(?:h265|h264)\"\\s*:\\s*\\[.{0,4000}?\"master_url\"\\s*:\\s*\"(http[^\"]+?\\.mp4[^\"]*?)\"");
    private static final java.util.regex.Pattern P_NOTE_ID = java.util.regex.Pattern.compile(
        "\"(?:id|note_id)\"\\s*:\\s*\"([0-9a-f]{16,32})\"");

    private Object maybeVideoSaveFix(String url, String body, Object response) throws Throwable {
        if (url == null || response == null || body == null || body.isEmpty()) return response;

        if (url.contains("/note/video/save")) {
            return patchVideoSaveResponse(url, body, response);
        }

        if (UpdatePrompt.isDisabledBadgeEnabledCached()) {
            recordDisabledFromApiJson(body);
        }

        // 楼中楼子页:has_more=true 时排队下一页(start=本页最后一条子评论id)。
        // 只认自己发起的请求(消费 SELF_PENDING 标记才继续)——宿主 UI 自己翻页的
        // 响应流经 interceptor 时只落盘,不再触发续抓,根除乘法放大。
        if (url.contains("/note/comment/sub_comments") && consumeSelf(url)) {
            queueNextSubPage(url, body);
        }

        // 缓存:noteId -> h264 mp4 直链
        int idx = body.indexOf("\"video_info_v2\"");
        while (idx >= 0) {
            fillVideoUrl(body, idx);
            idx = body.indexOf("\"video_info_v2\"", idx + 16);
        }
        return response;
    }

    private void fillVideoUrl(String body, int v2Idx) {
        java.util.regex.Matcher m = P_MASTER_MP4.matcher(body);
        m.region(v2Idx, Math.min(body.length(), v2Idx + 6000));
        if (!m.find()) return;
        String mp4 = m.group(1);
        int from = Math.max(0, v2Idx - 8000);
        java.util.regex.Matcher idm = P_NOTE_ID.matcher(body);
        idm.region(from, v2Idx);
        String noteId = null;
        while (idm.find()) noteId = idm.group(1); // 取离 video_info_v2 最近的一个
        if (noteId == null || VIDEO_URLS.containsKey(noteId)) return;
        if (VIDEO_URLS.size() > 500) VIDEO_URLS.clear();
        VIDEO_URLS.put(noteId, mp4);
    }

    private Object patchVideoSaveResponse(String url, String body, Object response) throws Throwable {
        if (!body.contains("\"disable\"")) return response;
        String noteId = queryParam(url, "note_id");
        String mp4 = noteId == null ? null : VIDEO_URLS.get(noteId);
        // disable 恒 false;status 必须显式为 2(客户端轮询本接口直到 status==2 才开始下载,
        // 0/1=未就绪继续轮询,其他=失败;服务端拒绝时不带 status 字段,默认 0 -> 死循环)。
        // download_url 尽力注入(有缓存时);没有也行——客户端 z6 分支会用 VideoInfo.Z(),
        // 即内存里从 videoV2 播放流构造的 h264 master_url,始终有值。
        String patched = body.replaceAll("\"disable\"\\s*:\\s*true", "\"disable\":false");
        if (patched.contains("\"status\"")) {
            patched = patched.replaceAll("\"status\"\\s*:\\s*\\d+", "\"status\":2");
        } else {
            patched = patched.replace("\"disable\":false", "\"disable\":false,\"status\":2");
        }
        if (mp4 != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"note_id\"\\s*:\\s*\"([^\"]+)\"").matcher(patched);
            if (m.find()) {
                String ins = "\"note_id\":\"" + m.group(1) + "\",\"download_url\":\"" + mp4 + "\"";
                patched = patched.substring(0, m.start()) + ins + patched.substring(m.end());
            } else {
                patched = patched.replace("\"status\":2", "\"download_url\":\"" + mp4 + "\",\"status\":2");
            }
        }
        XposedBridge.log("[xhs-savefix] video/save rewritten (disable:false + status:2"
            + (mp4 != null ? " + download_url" : "") + "), noteId=" + noteId);
        return rebuildResponse(response, patched);
    }

    private Object rebuildResponse(Object response, String text) throws Throwable {
        Object oldBody = XposedHelpers.callMethod(response, "body");
        Object mediaType = oldBody == null ? null : XposedHelpers.callMethod(oldBody, "contentType");
        Object newBody = createResponseBody(mediaType, text);
        if (newBody == null) {
            XposedBridge.log("[xhs-savefix] ResponseBody.create failed, keep original");
            return response;
        }
        Object builder = XposedHelpers.callMethod(response, "newBuilder");
        XposedHelpers.callMethod(builder, "body", newBody);
        return XposedHelpers.callMethod(builder, "build");
    }

    // okhttp3(未混淆)三种 create 签名依次尝试:Kotlin companion、(MediaType,String)、(String,MediaType)
    private static volatile ClassLoader appClassLoader;

    private Object createResponseBody(Object mediaType, String text) {
        ClassLoader cl = appClassLoader;
        try {
            Class<?> c = XposedHelpers.findClass("okhttp3.ResponseBody", cl);
            Object companion = XposedHelpers.getStaticObjectField(c, "Companion");
            return XposedHelpers.callMethod(companion, "create", text, mediaType);
        } catch (Throwable ignored) {}
        try {
            Class<?> c = XposedHelpers.findClass("okhttp3.ResponseBody", cl);
            return XposedHelpers.callStaticMethod(c, "create", mediaType, text);
        } catch (Throwable ignored) {}
        try {
            Class<?> c = XposedHelpers.findClass("okhttp3.ResponseBody", cl);
            return XposedHelpers.callStaticMethod(c, "create", text, mediaType);
        } catch (Throwable ignored) {}
        return null;
    }

    private static String queryParam(String url, String key) {
        int i = url.indexOf('?' + key + '=');
        if (i < 0) i = url.indexOf('&' + key + '=');
        if (i < 0) return null;
        int s = i + key.length() + 2;
        int e = url.indexOf('&', s);
        if (e < 0) e = url.length();
        return url.substring(s, e);
    }

    // 视频下载分支纠偏:wh8.o1.a(activity, aVar, noteFeed, fVar, w0Var, int, z6, oVar) 里
    // if(z6) 用 noteFeed.s2().Z()(VideoInfo.url,别人的视频服务端不下发,是空的)
    // else    用 fVar.b()(wj6.f.download_url,官方/我们注入的直链)。
    // 我们把 disableWaterMark 强制 true 后 z6 恒为 true,别人的视频就拿到空 URL -> 进度卡 0。
    // 这里在 Z() 为空且 download_url 非空时把 z6 翻成 false,强制走直链。
    // (混淆类/方法名,绑定 9.33.4;失败只影响视频保存,不影响其他功能)
    private void hookVideoDownloadBranch(XC_LoadPackage.LoadPackageParam lpparam) {
        // 9.33.x=wh8.o1(s2()/Z(), 参数 jra.a/wj6.f/sv9.w0/y06.o);
        // 9.54.x=gl9.q1(y2()/f0(), 参数 m1c.a/tj7.f/c5b.z0/jp6.o),逆向 out8/gl9/q1.java:149;
        // 9.56.0=ts9.r1(z2()/c0(), 参数 k9c.a/an7.f/kdb.c1/zq6.o)。
        // 分支结构不变:if(z) 用 NoteFeed 视频自身 url else 用响应模型 download_url(fVar.b())。
        String[][] targets = {
            {"bp9.t1", "u8c.a", "lh7.h", "zbb.f1", "ew6.o", "I2", "g0"},
            {"hn9.s1", "q6c.a", "yf7.h", "x9b.f1", "yu6.o", "F2", "e0"},
            {"ts9.r1", "k9c.a", "an7.f", "kdb.c1", "zq6.o", "z2", "c0"},
            {"gl9.q1", "m1c.a", "tj7.f", "c5b.z0", "jp6.o", "y2", "f0"},
            {"wh8.o1", "jra.a", "wj6.f", "sv9.w0", "y06.o", "s2", "Z"},
        };
        for (String[] tg : targets) {
            if (tryHookVideoDownloadBranch(lpparam.classLoader, tg[0], "a",
                    tg[1], tg[2], tg[3], tg[4], tg[5], tg[6])) {
                return;
            }
        }
    }

    private boolean tryHookVideoDownloadBranch(ClassLoader cl, final String clsName, final String methodName,
                                               String p1, String p3, String p4, String p7,
                                               final String nfVideoGetter, final String viUrlGetter) {
        if (sHookedVideoBranch.get()) return true;
        try {
            XposedHelpers.findAndHookMethod(clsName, cl, methodName,
                "android.app.Activity", p1, "com.xingin.entities.notedetail.NoteFeed",
                p3, p4, int.class, boolean.class, p7,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object[] a = param.args;
                        if (a == null || a.length < 8 || !Boolean.TRUE.equals(a[6])) return;
                        String z = null;
                        try {
                            Object vi = XposedHelpers.callMethod(a[2], nfVideoGetter);
                            if (vi != null) {
                                Object r = XposedHelpers.callMethod(vi, viUrlGetter);
                                z = r == null ? null : String.valueOf(r);
                            }
                        } catch (Throwable ignored) {}
                        if (z != null && !z.isEmpty()) return; // 自己的视频:有值,保持原分支
                        String dl = null;
                        try {
                            Object r = XposedHelpers.callMethod(a[3], "b");
                            dl = r == null ? null : String.valueOf(r);
                        } catch (Throwable ignored) {}
                        if (dl == null || dl.isEmpty()) {
                            dl = findUrlGetterResult(a[3]);
                        }
                        if (dl != null && !dl.isEmpty()) {
                            a[6] = Boolean.FALSE;
                            XposedBridge.log("[xhs-savefix] " + clsName
                                    + "." + methodName + ": url empty, use download_url=" + dl);
                        }
                    }
                });
            sHookedVideoBranch.set(true);
            XposedBridge.log("[xhs-savefix] hooked " + clsName + "." + methodName + " (video download branch)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + clsName + "." + methodName + " failed (non-fatal): " + t);
            return false;
        }
    }

    // ---------- 1.6 CDN 原图直下(跳过客户端解码+Canvas+JPEG重编码,可在 SaveFix 面板切换回原生压缩 JPG) ----------

    static volatile String sImageSaveHelperClass = "pq8.i";
    static volatile String sImageSaveHelperMethod = "i";

    private static final ThreadLocal<Boolean> BYPASS_RAW_CDN = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> SUPPRESS_NATIVE_SAVE_UI = new ThreadLocal<>();
    static final java.util.concurrent.atomic.AtomicInteger sNativeBatchDepth =
        new java.util.concurrent.atomic.AtomicInteger(0);
    private static volatile long sSuppressNativeSaveUntilMs = 0L;

    private static boolean isSuppressingNativeSaveUi() {
        return Boolean.TRUE.equals(SUPPRESS_NATIVE_SAVE_UI.get())
                || sNativeBatchDepth.get() > 0
                || System.currentTimeMillis() < sSuppressNativeSaveUntilMs;
    }
    private static final ThreadLocal<Boolean> BYPASS_VIDEO_ALBUM_ASK = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> BYPASS_LIVE_ASK = new ThreadLocal<>();
    private static final ThreadLocal<String> LIVE_UNWATERMARKED_VIDEO_URL = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> LIVE_COVER_USE_RAW = new ThreadLocal<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.List<String>> sLiveVideoUrlsByFileId =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.List<String>> sLiveVideoUrlsH265ByFileId =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, java.util.List<String>> sLiveVideoUrlsH264ByFileId =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Boolean> sPendingLiveCoverRaw =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_RAW_IMAGE_BYTES = 50 * 1024 * 1024;
    private interface AskConsumer {
        void accept(boolean useRaw);
    }

    private static final Object ASK_LOCK = new Object();
    private static boolean sAskDialogOpen = false;
    private static long sAskGen = 0L;
    private static java.lang.ref.WeakReference<android.app.AlertDialog> sActiveAskDialog = null;
    private static java.lang.ref.WeakReference<android.app.Activity> sActiveAskAct = null;
    private static final java.util.List<AskConsumer> sAskWaiters = new java.util.ArrayList<>();
    private static final java.util.List<Runnable> sAskCancels = new java.util.ArrayList<>();

    static void onHostActivityDestroyed(android.app.Activity act) {
        if (act == null) return;
        android.app.AlertDialog toDismiss = null;
        java.util.List<Runnable> toCancel = null;
        synchronized (ASK_LOCK) {
            android.app.Activity askAct = sActiveAskAct == null ? null : sActiveAskAct.get();
            if (askAct == act) {
                toDismiss = sActiveAskDialog == null ? null : sActiveAskDialog.get();
                sActiveAskDialog = null;
                sActiveAskAct = null;
                sAskDialogOpen = false;
                sAskGen++;
                toCancel = new java.util.ArrayList<>(sAskCancels);
                sAskWaiters.clear();
                sAskCancels.clear();
            }
        }
        if (toDismiss != null) {
            try { toDismiss.setOnDismissListener(null); } catch (Throwable ignored) {}
            try { toDismiss.setOnCancelListener(null); } catch (Throwable ignored) {}
            try { toDismiss.dismiss(); } catch (Throwable ignored) {}
        }
        if (toCancel != null) {
            for (Runnable r : toCancel) {
                try { r.run(); } catch (Throwable t) {
                    XposedBridge.log("[xhs-savefix] ask cancel err: " + t);
                }
            }
        }
    }

    private static volatile long sLastCacheCleanupMs = 0L;
    private static final java.util.Set<String> sActiveTempFiles =
        java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static final class RawWaiter {
        final android.app.Activity act;
        final Object okCb;
        final Object errCb;

        RawWaiter(android.app.Activity act, Object okCb, Object errCb) {
            this.act = act;
            this.okCb = okCb;
            this.errCb = errCb;
        }
    }

    private static final java.util.Map<String, java.util.List<RawWaiter>> IN_FLIGHT_RAW_WAITERS =
        new java.util.HashMap<>();

    static void registerActiveTemp(File f) {
        if (f != null) sActiveTempFiles.add(f.getName());
    }

    static void unregisterActiveTemp(File f) {
        if (f != null) sActiveTempFiles.remove(f.getName());
    }

    private static void cleanupStaleRawCache(File cacheDir) {
        if (cacheDir == null || !cacheDir.isDirectory()) return;
        long now = System.currentTimeMillis();
        if (now - sLastCacheCleanupMs < 60000L) return;
        sLastCacheCleanupMs = now;
        try {
            File[] files = cacheDir.listFiles();
            if (files == null) return;
            long cutoff = now - 5L * 60L * 1000L;
            for (int i = 0; i < files.length; i++) {
                File f = files[i];
                if (f != null && f.isFile() && f.lastModified() < cutoff) {
                    String n = f.getName();
                    if (sActiveTempFiles.contains(n)) continue;
                    if (n.startsWith("XHS_RAW_") || n.startsWith("XHS_LIVE_")
                            || n.startsWith("xhs_raw_vid_")
                            || n.startsWith("xhs_live_") || n.startsWith("xhs_nlive_")) {
                        LivePhotoMuxer.safeDelete(f);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static final java.util.concurrent.ScheduledExecutorService DELETE_EXECUTOR =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "xhs-savefix-del");
                t.setDaemon(true);
                return t;
            }
        });

    private static void scheduleDeleteFile(final File f, long delayMs) {
        if (f == null) return;
        try {
            DELETE_EXECUTOR.schedule(new Runnable() {
                @Override
                public void run() {
                    LivePhotoMuxer.safeDelete(f);
                }
            }, Math.max(0L, delayMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            LivePhotoMuxer.safeDelete(f);
        }
    }

    private static void invokeNativeSave(java.lang.reflect.Member method, Object thisObj, Object[] origArgs) {
        sSuppressNativeSaveUntilMs = 0L;
        BYPASS_RAW_CDN.set(Boolean.TRUE);
        try {
            XposedBridge.invokeOriginalMethod(method, thisObj, origArgs);
        } catch (Throwable t2) {
            XposedBridge.log("[xhs-savefix] raw-cdn fallback err: " + t2);
        } finally {
            BYPASS_RAW_CDN.remove();
        }
    }

    private static void resolveAskWaiters(long expectedGen, boolean raw) {
        java.util.List<AskConsumer> toRun;
        synchronized (ASK_LOCK) {
            if (sAskGen != expectedGen) return;
            sAskDialogOpen = false;
            sActiveAskDialog = null;
            sActiveAskAct = null;
            sAskGen++;
            toRun = new java.util.ArrayList<>(sAskWaiters);
            sAskWaiters.clear();
            sAskCancels.clear();
        }
        for (AskConsumer c : toRun) {
            try { c.accept(raw); } catch (Throwable t) {
                XposedBridge.log("[xhs-savefix] ask waiter err: " + t);
            }
        }
    }

    private static void cancelAskWaiters(long expectedGen) {
        java.util.List<Runnable> toCancel;
        synchronized (ASK_LOCK) {
            if (sAskGen != expectedGen) return;
            sAskDialogOpen = false;
            sActiveAskDialog = null;
            sActiveAskAct = null;
            sAskGen++;
            toCancel = new java.util.ArrayList<>(sAskCancels);
            sAskWaiters.clear();
            sAskCancels.clear();
        }
        for (Runnable r : toCancel) {
            try { r.run(); } catch (Throwable t) {
                XposedBridge.log("[xhs-savefix] ask cancel err: " + t);
            }
        }
    }

    private static void startRawCdnDownload(final android.app.Activity act, final String token,
                                            final java.lang.reflect.Member method, final Object thisObj,
                                            final Object[] origArgs) {
        startRawCdnDownload(act, token, method, thisObj, origArgs, true, false);
    }

    private static void startRawCdnDownload(final android.app.Activity act, final String token,
                                            final java.lang.reflect.Member method, final Object thisObj,
                                            final Object[] origArgs, final boolean saveToGallery,
                                            final boolean requireJpeg) {
        final boolean trackToken = saveToGallery && token != null && !token.isEmpty();
        if (trackToken) {
            synchronized (IN_FLIGHT_RAW_WAITERS) {
                java.util.List<RawWaiter> existing = IN_FLIGHT_RAW_WAITERS.get(token);
                if (existing != null) {
                    existing.add(new RawWaiter(act, origArgs[6], origArgs[7]));
                    XposedBridge.log("[xhs-savefix] raw-cdn duplicate tap coalesced (in-flight): " + token);
                    return;
                }
                IN_FLIGHT_RAW_WAITERS.put(token, new java.util.ArrayList<RawWaiter>());
            }
        }
        final BatchSaveProgress.Session prog = saveToGallery
            ? BatchSaveProgress.startSingle(act, "CDN 原图")
            : null;
        final BatchSaveProgress.ProgressListener listener = prog == null ? null
            : new BatchSaveProgress.ProgressListener() {
                @Override
                public void onProgress(long downloadedBytes, long totalBytes) {
                    prog.updateBytes(downloadedBytes, totalBytes);
                }
            };
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                File sharedCallbackFile = null;
                boolean sharedOk = false;
                try {
                    cleanupStaleRawCache(act.getCacheDir());
                    String safeId = makeSafeTokenId(token);
                    final boolean skipDup = saveToGallery && UpdatePrompt.isSkipDuplicateEnabled(act);

                    byte[][] outBytes = new byte[1][];
                    String[] outMeta = new String[2]; // [0]=contentType, [1]=usedUrl
                    byte[][] outSha256 = skipDup ? new byte[1][] : null;
                    String fallbackDirectUrl = (origArgs != null && origArgs.length > 3 && origArgs[3] instanceof String)
                        ? (String) origArgs[3] : null;
                    downloadRawCdnImage(token, fallbackDirectUrl, outBytes, outMeta, listener,
                        skipDup ? act : null, skipDup ? safeId : null, outSha256);
                    final String contentType = outMeta[0];
                    final String usedUrl = outMeta[1];

                    if (skipDup && "DUP_FAST".equals(contentType)) {
                        XposedBridge.log("[xhs-savefix] raw-cdn fast-skipped duplicate (4KB): " + safeId
                            + " from " + usedUrl);
                        if (prog != null) {
                            prog.finishSingle(true, "下载成功\n已跳过下载相册已有图片");
                        }
                        sSuppressNativeSaveUntilMs = System.currentTimeMillis() + 1200L;
                        File stubFile = new File(act.getCacheDir(),
                            "XHS_RAW_DUP_" + System.currentTimeMillis() + ".tmp");
                        try { stubFile.createNewFile(); } catch (Throwable ignored) {}
                        sharedCallbackFile = stubFile;
                        sharedOk = true;
                        return;
                    }

                    byte[] bytes = outBytes[0];
                    final String ext;
                    final String mime;
                    if (requireJpeg) {
                        bytes = LivePhotoMuxer.ensureJpegBytes(bytes);
                        ext = ".jpg";
                        mime = "image/jpeg";
                        outSha256 = null; // 转为 JPEG 后哈希已变化，惰性重算
                    } else {
                        String[] fmt = detectImageFormat(bytes, contentType);
                        ext = fmt[0];
                        mime = fmt[1];
                    }
                    final byte[] finalBytes = bytes;

                    final String prefix = saveToGallery ? "XHS_RAW_" : "XHS_RAW_LIVE_";
                    final String displayName = prefix + System.currentTimeMillis() + "_" + safeId + ext;

                    if (saveToGallery) {
                        if (skipDup
                                && hasDuplicateImageInGallery(act, finalBytes, outSha256 != null ? outSha256[0] : null)) {
                            XposedBridge.log("[xhs-savefix] raw-cdn skipped duplicate: " + displayName
                                + " (" + finalBytes.length + "B)");
                            if (prog != null) {
                                prog.finishSingle(true, "下载成功\n已跳过下载相册已有图片");
                            }
                            sSuppressNativeSaveUntilMs = System.currentTimeMillis() + 1200L;
                            File stubFile = new File(act.getCacheDir(),
                                "XHS_RAW_DUP_" + System.currentTimeMillis() + ".tmp");
                            try { stubFile.createNewFile(); } catch (Throwable ignored) {}
                            sharedCallbackFile = stubFile;
                            sharedOk = true;
                            return;
                        }
                        android.net.Uri savedUri = saveBytesToGallery(act, finalBytes, displayName, mime);
                        if (prog != null) prog.setSavedMedia(savedUri, mime);
                        XposedBridge.log("[xhs-savefix] raw-cdn saved: " + displayName
                            + " (" + mime + ", " + finalBytes.length + "B) from " + usedUrl);
                        if (prog != null) {
                            String doneMsg = BatchSaveProgress.formatDoneWithFile(ext, finalBytes.length);
                            prog.finishSingle(true, doneMsg);
                        }
                        sSuppressNativeSaveUntilMs = System.currentTimeMillis() + 1200L;
                        sharedOk = true;
                        try {
                            File cacheFile = new File(act.getCacheDir(), displayName);
                            FileOutputStream cfos = new FileOutputStream(cacheFile);
                            try {
                                cfos.write(finalBytes);
                                cfos.flush();
                            } finally {
                                try { cfos.close(); } catch (Throwable ignored) {}
                            }
                            sharedCallbackFile = cacheFile;
                        } catch (Throwable cacheErr) {
                            XposedBridge.log("[xhs-savefix] raw-cdn post-commit cache err (gallery saved): " + cacheErr);
                        }
                    } else {
                        final File cacheFile = new File(act.getCacheDir(), displayName);
                        FileOutputStream cfos = new FileOutputStream(cacheFile);
                        try {
                            cfos.write(finalBytes);
                            cfos.flush();
                        } finally {
                            try { cfos.close(); } catch (Throwable ignored) {}
                        }
                        XposedBridge.log("[xhs-savefix] raw-cdn cached (live cover): " + displayName
                            + " (" + mime + ", " + finalBytes.length + "B) from " + usedUrl);
                        act.runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                boolean invoked = false;
                                try {
                                    if (origArgs[6] != null) {
                                        XposedHelpers.callMethod(origArgs[6], "invoke", cacheFile);
                                        invoked = true;
                                    }
                                } catch (Throwable cbErr) {
                                    XposedBridge.log("[xhs-savefix] raw-cdn callback err: " + cbErr);
                                } finally {
                                    if (!invoked) {
                                        scheduleDeleteFile(cacheFile, 3000L);
                                    }
                                }
                            }
                        });
                    }
                } catch (Throwable err) {
                    XposedBridge.log("[xhs-savefix] raw-cdn failed (" + err + "), fallback to native save");
                    if (prog != null) {
                        prog.finishFallback("下载失败 改用原生保存");
                    }
                    act.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            invokeNativeSave(method, thisObj, origArgs);
                        }
                    });
                } finally {
                    final java.util.List<RawWaiter> waiters;
                    if (trackToken) {
                        synchronized (IN_FLIGHT_RAW_WAITERS) {
                            waiters = IN_FLIGHT_RAW_WAITERS.remove(token);
                        }
                    } else {
                        waiters = null;
                    }
                    if (trackToken) {
                        final File cbFile = sharedCallbackFile;
                        final boolean isOk = sharedOk;
                        BatchSaveProgress.runOnMain(new Runnable() {
                            @Override
                            public void run() {
                                SUPPRESS_NATIVE_SAVE_UI.set(Boolean.TRUE);
                                try {
                                    if (isOk) {
                                        if (origArgs[6] != null && cbFile != null) {
                                            try {
                                                XposedHelpers.callMethod(origArgs[6], "invoke", cbFile);
                                            } catch (Throwable cbErr) {
                                                XposedBridge.log("[xhs-savefix] raw-cdn callback err: " + cbErr);
                                            }
                                        } else if (origArgs[7] != null) {
                                            try {
                                                XposedHelpers.callMethod(origArgs[7], "invoke", Integer.valueOf(-1));
                                            } catch (Throwable ignored) {}
                                        }
                                        if (waiters != null) {
                                            for (RawWaiter w : waiters) {
                                                try {
                                                    if (w.okCb != null && cbFile != null) {
                                                        XposedHelpers.callMethod(w.okCb, "invoke", cbFile);
                                                    } else if (w.errCb != null) {
                                                        XposedHelpers.callMethod(w.errCb, "invoke", Integer.valueOf(-1));
                                                    }
                                                } catch (Throwable wErr) {
                                                    XposedBridge.log("[xhs-savefix] raw-cdn waiter cb err: " + wErr);
                                                }
                                            }
                                        }
                                    } else if (waiters != null) {
                                        for (RawWaiter w : waiters) {
                                            try {
                                                if (w.errCb != null) {
                                                    XposedHelpers.callMethod(w.errCb, "invoke", Integer.valueOf(-1));
                                                }
                                            } catch (Throwable wErr) {
                                                XposedBridge.log("[xhs-savefix] raw-cdn waiter err cb err: " + wErr);
                                            }
                                        }
                                    }
                                } finally {
                                    SUPPRESS_NATIVE_SAVE_UI.remove();
                                    if (cbFile != null) {
                                        scheduleDeleteFile(cbFile, 3000L);
                                    }
                                }
                            }
                        });
                    }
                }
            }
        }, "xhs-savefix-rawcdn");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable startErr) {
            final java.util.List<RawWaiter> waiters;
            if (trackToken) {
                synchronized (IN_FLIGHT_RAW_WAITERS) {
                    waiters = IN_FLIGHT_RAW_WAITERS.remove(token);
                }
            } else {
                waiters = null;
            }
            if (prog != null) prog.finishSingle(false, "下载失败\n请稍后重试");
            BatchSaveProgress.runOnMain(new Runnable() {
                @Override
                public void run() {
                    if (origArgs[7] != null) {
                        try {
                            XposedHelpers.callMethod(origArgs[7], "invoke", Integer.valueOf(-1));
                        } catch (Throwable ignored) {}
                    }
                    if (waiters != null) {
                        for (RawWaiter w : waiters) {
                            if (w.errCb != null) {
                                try {
                                    XposedHelpers.callMethod(w.errCb, "invoke", Integer.valueOf(-1));
                                } catch (Throwable ignored) {}
                            }
                        }
                    }
                }
            });
            XposedBridge.log("[xhs-savefix] raw-cdn thread start err: " + startErr);
        }
    }

    private static void showClarityChoiceDialog(final android.app.Activity act,
                                                final String titleText,
                                                final String descText,
                                                final AskConsumer onChoose,
                                                final Runnable onCancel) {
        showClarityChoiceDialog(act, titleText, descText, "CDN下载原图", "原生压缩JPG", onChoose, onCancel, -1L, null, null);
    }

    private static void showClarityChoiceDialog(final android.app.Activity act,
                                                final String titleText,
                                                final String descText,
                                                final String rawBtnText,
                                                final String nativeBtnText,
                                                final AskConsumer onChoose,
                                                final Runnable onCancel) {
        showClarityChoiceDialog(act, titleText, descText, rawBtnText, nativeBtnText, onChoose, onCancel, -1L, null, null);
    }

    private static void showClarityChoiceDialog(final android.app.Activity act,
                                                final String titleText,
                                                final String descText,
                                                final String rawBtnText,
                                                final String nativeBtnText,
                                                final AskConsumer onChoose,
                                                final Runnable onCancel,
                                                final long trackedAskGen) {
        showClarityChoiceDialog(act, titleText, descText, rawBtnText, nativeBtnText, onChoose, onCancel, trackedAskGen, null, null);
    }

    private static void showClarityChoiceDialog(final android.app.Activity act,
                                                final String titleText,
                                                final String descText,
                                                final String rawBtnText,
                                                final String nativeBtnText,
                                                final AskConsumer onChoose,
                                                final Runnable onCancel,
                                                final long trackedAskGen,
                                                final String extraBtnText,
                                                final Runnable onExtra) {
        if (act == null || act.isFinishing() || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
            if (trackedAskGen >= 0L) {
                cancelAskWaiters(trackedAskGen);
            } else if (onChoose != null) {
                onChoose.accept(true);
            }
            return;
        }
        int padH = BatchImagePicker.dp(act, 16);
        android.widget.LinearLayout root = BatchImagePicker.makeBottomSheetRoot(act, true);
        root.setPadding(padH, 0, padH, BatchImagePicker.navBarInset(act) + BatchImagePicker.dp(act, 14));

        android.widget.LinearLayout card = new android.widget.LinearLayout(act);
        card.setOrientation(android.widget.LinearLayout.VERTICAL);
        card.setPadding(BatchImagePicker.dp(act, 16), BatchImagePicker.dp(act, 16),
            BatchImagePicker.dp(act, 16), BatchImagePicker.dp(act, 16));
        android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
        cardBg.setColor(BatchImagePicker.colorSurface(act));
        cardBg.setCornerRadius(BatchImagePicker.dp(act, 16));
        card.setBackground(cardBg);

        android.widget.TextView titleTv = new android.widget.TextView(act);
        titleTv.setText(titleText);
        titleTv.setTextSize(16.5f);
        titleTv.setTypeface(null, android.graphics.Typeface.BOLD);
        titleTv.setTextColor(BatchImagePicker.colorTextPrimary(act));
        titleTv.setPadding(0, 0, 0, BatchImagePicker.dp(act, 6));
        card.addView(titleTv, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.TextView desc = new android.widget.TextView(act);
        desc.setText(descText);
        desc.setTextSize(13f);
        desc.setTextColor(BatchImagePicker.colorTextSecondary(act));
        desc.setLineSpacing(BatchImagePicker.dp(act, 3), 1f);
        card.addView(desc, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        final boolean[] rememberChecked = {false};
        final android.widget.LinearLayout rememberRow = new android.widget.LinearLayout(act);
        rememberRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        rememberRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        rememberRow.setPadding(0, BatchImagePicker.dp(act, 8), 0, BatchImagePicker.dp(act, 4));
        rememberRow.setBackground(BatchImagePicker.wrapRipple(act, null, false));
        rememberRow.setClickable(true);

        final android.widget.TextView checkCircle = new android.widget.TextView(act);
        checkCircle.setGravity(android.view.Gravity.CENTER);
        checkCircle.setTextSize(11f);
        checkCircle.setTypeface(null, android.graphics.Typeface.BOLD);
        checkCircle.setTextColor(android.graphics.Color.WHITE);
        final android.graphics.drawable.GradientDrawable circleBg = new android.graphics.drawable.GradientDrawable();
        circleBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        checkCircle.setBackground(circleBg);
        rememberRow.addView(checkCircle, new android.widget.LinearLayout.LayoutParams(
            BatchImagePicker.dp(act, 18), BatchImagePicker.dp(act, 18)));

        android.widget.TextView rememberTv = new android.widget.TextView(act);
        rememberTv.setText("记住为默认（可在 设置 → XHS SaveFix 修改）");
        rememberTv.setTextSize(13f);
        rememberTv.setTextColor(BatchImagePicker.colorTextSecondary(act));
        android.widget.LinearLayout.LayoutParams rTvLp = new android.widget.LinearLayout.LayoutParams(
            0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rTvLp.leftMargin = BatchImagePicker.dp(act, 8);
        rememberRow.addView(rememberTv, rTvLp);

        final Runnable refreshRemember = new Runnable() {
            @Override
            public void run() {
                if (rememberChecked[0]) {
                    circleBg.setColor(BatchImagePicker.COLOR_XHS_RED);
                    circleBg.setStroke(0, android.graphics.Color.TRANSPARENT);
                    checkCircle.setText("✓");
                } else {
                    circleBg.setColor(android.graphics.Color.TRANSPARENT);
                    circleBg.setStroke(Math.max(2, BatchImagePicker.dp(act, 1.5f)),
                        BatchImagePicker.colorTextMuted(act));
                    checkCircle.setText("");
                }
            }
        };
        refreshRemember.run();
        rememberRow.setAccessibilityDelegate(new android.view.View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(android.view.View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setCheckable(true);
                info.setChecked(rememberChecked[0]);
            }
        });
        rememberRow.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                rememberChecked[0] = !rememberChecked[0];
                refreshRemember.run();
            }
        });
        android.widget.LinearLayout.LayoutParams cbLp = new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        cbLp.topMargin = BatchImagePicker.dp(act, 6);
        card.addView(rememberRow, cbLp);

        android.widget.LinearLayout btnBox = new android.widget.LinearLayout(act);
        btnBox.setOrientation(android.widget.LinearLayout.VERTICAL);
        btnBox.setPadding(0, BatchImagePicker.dp(act, 14), 0, 0);

        android.widget.LinearLayout actionRow = new android.widget.LinearLayout(act);
        actionRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);

        android.widget.TextView btnRaw = BatchImagePicker.makeActionBtn(
            act, BatchImagePicker.COLOR_XHS_RED, android.graphics.Color.WHITE, true);
        btnRaw.setText(rawBtnText);
        android.widget.LinearLayout.LayoutParams rawLp = new android.widget.LinearLayout.LayoutParams(
            0, BatchImagePicker.dp(act, 44), 1f);
        rawLp.rightMargin = BatchImagePicker.dp(act, 8);
        actionRow.addView(btnRaw, rawLp);

        android.widget.TextView btnCmp = BatchImagePicker.makeActionBtn(
            act, BatchImagePicker.colorSecondaryFill(act), BatchImagePicker.colorTextPrimary(act), true);
        btnCmp.setText(nativeBtnText);
        android.widget.LinearLayout.LayoutParams cmpLp = new android.widget.LinearLayout.LayoutParams(
            0, BatchImagePicker.dp(act, 44), 1f);
        actionRow.addView(btnCmp, cmpLp);
        btnBox.addView(actionRow, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.TextView btnExtra = null;
        if (extraBtnText != null && !extraBtnText.isEmpty() && onExtra != null) {
            btnExtra = BatchImagePicker.makeActionBtn(
                act, BatchImagePicker.colorSecondaryFill(act), BatchImagePicker.colorTextPrimary(act), true);
            btnExtra.setText(extraBtnText);
            android.widget.LinearLayout.LayoutParams exLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, BatchImagePicker.dp(act, 44));
            exLp.topMargin = BatchImagePicker.dp(act, 8);
            btnBox.addView(btnExtra, exLp);
        }

        card.addView(btnBox, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(card, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.LinearLayout cancelCard = BatchImagePicker.makeCancelCard(act, null);
        android.view.View btnCancel = cancelCard.getChildAt(0);
        android.widget.LinearLayout.LayoutParams cLp = new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = BatchImagePicker.dp(act, 10);
        root.addView(cancelCard, cLp);

        final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(act).create();
        dialog.setView(root, 0, 0, 0, 0);
        final boolean[] handled = {false};

        if (btnExtra != null) {
            btnExtra.setOnClickListener(new android.view.View.OnClickListener() {
                @Override
                public void onClick(android.view.View v) {
                    if (handled[0]) return;
                    handled[0] = true;
                    dialog.dismiss();
                    onExtra.run();
                }
            });
        }

        btnRaw.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (handled[0]) return;
                handled[0] = true;
                if (rememberChecked[0]) {
                    UpdatePrompt.setSaveMode(act, UpdatePrompt.SAVE_MODE_RAW);
                }
                dialog.dismiss();
                onChoose.accept(true);
            }
        });
        btnCmp.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (handled[0]) return;
                handled[0] = true;
                if (rememberChecked[0]) {
                    UpdatePrompt.setSaveMode(act, UpdatePrompt.SAVE_MODE_COMPRESSED);
                }
                dialog.dismiss();
                onChoose.accept(false);
            }
        });
        btnCancel.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (handled[0]) return;
                handled[0] = true;
                dialog.dismiss();
                if (onCancel != null) onCancel.run();
            }
        });
        dialog.setOnCancelListener(new android.content.DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(android.content.DialogInterface d) {
                if (handled[0]) return;
                handled[0] = true;
                if (onCancel != null) onCancel.run();
            }
        });
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                if (handled[0]) return;
                handled[0] = true;
                if (onCancel != null) onCancel.run();
            }
        });

        try {
            dialog.show();
            if (trackedAskGen >= 0L) {
                synchronized (ASK_LOCK) {
                    if (sAskGen == trackedAskGen) {
                        sActiveAskDialog = new java.lang.ref.WeakReference<>(dialog);
                        sActiveAskAct = new java.lang.ref.WeakReference<>(act);
                    }
                }
            }
            BatchImagePicker.applyBottomSheetWindow(dialog, act);
        } catch (Throwable showErr) {
            XposedBridge.log("[xhs-savefix] clarity dialog show err: " + showErr);
            if (!handled[0]) {
                handled[0] = true;
                if (onCancel != null) {
                    onCancel.run();
                } else if (onChoose != null) {
                    onChoose.accept(true);
                }
            }
        }
    }

    // ---------- 1.9 图集视频 / 影集帖二级保存选择（独立方法，避免与 PR #5 的 hookVideoDownloadBranch 冲突） ----------

    private static void addHttpVideoUrl(java.util.Set<String> out, String u) {
        if (u == null) return;
        String s = u.trim();
        if (s.startsWith("http://") || s.startsWith("https://")) {
            out.add(s);
        }
    }

    private static List<String> extractNoteVideoCdnUrls(Object noteFeed, String noteId) {
        java.util.Set<String> ordered = new java.util.LinkedHashSet<>();
        if (noteFeed != null) {
            try {
                Object v2 = XposedHelpers.getObjectField(noteFeed, "videoV2");
                if (v2 != null) {
                    Object mediaObj = XposedHelpers.getObjectField(v2, "media");
                    if (mediaObj != null) {
                        LivePhotoMuxer.parseMediaJsonUrls(String.valueOf(mediaObj), ordered, true,
                            UpdatePrompt.isPreferH265VideoEnabledCached());
                    }
                }
            } catch (Throwable ignored) {}

            String[] viFields = {"video", "videoV1"};
            for (String vf : viFields) {
                try {
                    Object vi = XposedHelpers.getObjectField(noteFeed, vf);
                    if (vi == null) continue;
                    try {
                        String m2 = safeStrField(vi, "mediaV2");
                        if (m2 != null && !m2.isEmpty()) {
                            LivePhotoMuxer.parseMediaJsonUrls(m2, ordered, true,
                                UpdatePrompt.isPreferH265VideoEnabledCached());
                        }
                    } catch (Throwable ignored) {}
                    try {
                        String vij = safeStrField(vi, "videoInfoJson");
                        if (vij != null && !vij.isEmpty()) {
                            LivePhotoMuxer.parseMediaJsonUrls(vij, ordered, true,
                                UpdatePrompt.isPreferH265VideoEnabledCached());
                        }
                    } catch (Throwable ignored) {}
                    try {
                        addHttpVideoUrl(ordered, safeStrField(vi, "url"));
                    } catch (Throwable ignored) {}
                    String resolvedViGetter = DexAutoAdapter.sResolvedViUrlGetter;
                    if (resolvedViGetter != null && !resolvedViGetter.isEmpty()) {
                        try {
                            Object u = XposedHelpers.callMethod(vi, resolvedViGetter);
                            if (u instanceof String) addHttpVideoUrl(ordered, (String) u);
                        } catch (Throwable ignored) {}
                    }
                    try {
                        Object u = XposedHelpers.callMethod(vi, "g0");
                        if (u instanceof String) addHttpVideoUrl(ordered, (String) u);
                    } catch (Throwable ignored) {}
                    try {
                        Object u = XposedHelpers.callMethod(vi, "e0");
                        if (u instanceof String) addHttpVideoUrl(ordered, (String) u);
                    } catch (Throwable ignored) {}
                    try {
                        Object u = XposedHelpers.callMethod(vi, "c0");
                        if (u instanceof String) addHttpVideoUrl(ordered, (String) u);
                    } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
            }
        }
        if (noteId != null && !noteId.isEmpty()) {
            addHttpVideoUrl(ordered, VIDEO_URLS.get(noteId));
        }
        return new java.util.ArrayList<>(ordered);
    }

    static android.net.Uri saveVideoFileToGallery(android.content.Context ctx, File srcFile,
                                                          String displayName) throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                android.os.Environment.DIRECTORY_DCIM);
            values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
            android.net.Uri uri = resolver.insert(
                android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new java.io.IOException("MediaStore video insert returned null");
            java.io.FileInputStream fis = null;
            java.io.OutputStream os = null;
            try {
                fis = new java.io.FileInputStream(srcFile);
                os = resolver.openOutputStream(uri);
                if (os == null) throw new java.io.IOException("openOutputStream returned null");
                byte[] buf = new byte[65536];
                int n;
                while ((n = fis.read(buf)) > 0) {
                    os.write(buf, 0, n);
                }
                os.flush();
                os.close();
                os = null;
                fis.close();
                fis = null;
                values.clear();
                values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(uri, values, null, null);
                return uri;
            } catch (Throwable e) {
                if (fis != null) {
                    try { fis.close(); } catch (Throwable ignored) {}
                    fis = null;
                }
                if (os != null) {
                    try { os.close(); } catch (Throwable ignored) {}
                    os = null;
                }
                try { resolver.delete(uri, null, null); } catch (Throwable ignored) {}
                if (e instanceof Exception) throw (Exception) e;
                throw new java.io.IOException(e);
            } finally {
                if (fis != null) {
                    try { fis.close(); } catch (Throwable ignored) {}
                }
                if (os != null) {
                    try { os.close(); } catch (Throwable ignored) {}
                }
            }
        } else {
            File dir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DCIM);
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, displayName);
            java.io.FileInputStream fis = null;
            FileOutputStream fos = null;
            boolean copiedOk = false;
            try {
                fis = new java.io.FileInputStream(srcFile);
                fos = new FileOutputStream(dst);
                byte[] buf = new byte[65536];
                int n;
                while ((n = fis.read(buf)) > 0) {
                    fos.write(buf, 0, n);
                }
                fos.flush();
                copiedOk = true;
            } finally {
                if (fis != null) {
                    try { fis.close(); } catch (Throwable ignored) {}
                }
                if (fos != null) {
                    try { fos.close(); } catch (Throwable ignored) {}
                }
                if (!copiedOk) {
                    LivePhotoMuxer.safeDelete(dst);
                }
            }
            android.net.Uri uri = android.net.Uri.fromFile(dst);
            try {
                android.media.MediaScannerConnection.scanFile(
                    ctx, new String[]{dst.getAbsolutePath()}, null, null);
            } catch (Throwable ignored) {}
            return uri;
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger sVideoTempSeq =
        new java.util.concurrent.atomic.AtomicInteger(1);

    private static boolean hasSaveFixDuplicateVideoByPrefix(android.content.Context ctx,
                                                            String safeId, long contentLen,
                                                            byte[] prefix, int prefixLen) {
        if (ctx == null || safeId == null || safeId.isEmpty()
                || contentLen <= 0 || prefix == null || prefixLen <= 0) {
            return false;
        }
        android.database.Cursor cursor = null;
        try {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            android.net.Uri collection = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            String[] projection = new String[]{android.provider.MediaStore.MediaColumns._ID};
            String selection = android.os.Build.VERSION.SDK_INT >= 29
                ? (android.provider.MediaStore.MediaColumns.SIZE + "=? AND "
                    + android.provider.MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\' AND "
                    + android.provider.MediaStore.MediaColumns.IS_PENDING + "=0")
                : (android.provider.MediaStore.MediaColumns.SIZE + "=? AND "
                    + android.provider.MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\'");
            String[] selectionArgs = new String[]{
                String.valueOf(contentLen),
                "XHS\\_VIDEO\\_%\\_" + escapeLike(safeId) + ".%"
            };
            String sortOrder = android.provider.MediaStore.MediaColumns.DATE_ADDED + " DESC";
            cursor = resolver.query(collection, projection, selection, selectionArgs, sortOrder);
            if (cursor == null) return false;
            int idCol = cursor.getColumnIndex(android.provider.MediaStore.MediaColumns._ID);
            int scanned = 0;
            int rowCount = 0;
            while (idCol >= 0 && scanned < MAX_DUP_SCAN && rowCount < 100 && cursor.moveToNext()) {
                rowCount++;
                long id = cursor.getLong(idCol);
                android.net.Uri itemUri = android.content.ContentUris.withAppendedId(collection, id);
                java.io.InputStream is = null;
                try {
                    is = resolver.openInputStream(itemUri);
                    if (is == null) continue;
                    scanned++;
                    if (hasPrefixMatch(is, prefix, prefixLen)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (is != null) {
                        try { is.close(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static byte[] sha256File(File f, byte[] buf) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        java.io.FileInputStream fis = null;
        try {
            fis = new java.io.FileInputStream(f);
            int n;
            while ((n = fis.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return md.digest();
        } finally {
            if (fis != null) {
                try { fis.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static boolean videoStreamMatchesFile(java.io.InputStream is, File targetFile,
                                                  byte[] targetPrefix, int prefixLen,
                                                  byte[][] targetHashHolder, byte[] buf,
                                                  java.security.MessageDigest md) throws Exception {
        int firstLen = is.read(buf);
        if (firstLen <= 0) return false;
        int cmpLen = Math.min(prefixLen, firstLen);
        for (int i = 0; i < cmpLen; i++) {
            if (buf[i] != targetPrefix[i]) return false;
        }
        md.reset();
        md.update(buf, 0, firstLen);
        if (targetHashHolder[0] == null) {
            targetHashHolder[0] = sha256File(targetFile, new byte[DUP_IO_BUF_SIZE]);
        }
        int n;
        while ((n = is.read(buf)) > 0) {
            md.update(buf, 0, n);
        }
        return java.security.MessageDigest.isEqual(targetHashHolder[0], md.digest());
    }

    static boolean hasDuplicateVideoInGallery(android.content.Context ctx, File targetFile,
                                              byte[] precomputedHash) {
        if (ctx == null || targetFile == null || !targetFile.isFile() || targetFile.length() == 0) {
            return false;
        }
        final long targetSize = targetFile.length();
        final int wantPrefix = (int) Math.min(DUP_PREFIX_LEN, targetSize);
        byte[] targetPrefix = new byte[wantPrefix];
        int prefixLen = 0;
        java.io.FileInputStream pfis = null;
        try {
            pfis = new java.io.FileInputStream(targetFile);
            while (prefixLen < wantPrefix) {
                int r = pfis.read(targetPrefix, prefixLen, wantPrefix - prefixLen);
                if (r <= 0) break;
                prefixLen += r;
            }
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (pfis != null) {
                try { pfis.close(); } catch (Throwable ignored) {}
            }
        }
        if (prefixLen <= 0) return false;
        final byte[][] targetHashHolder = new byte[][]{precomputedHash};

        android.database.Cursor cursor = null;
        try {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            android.net.Uri collection = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
            String[] projection = new String[]{android.provider.MediaStore.MediaColumns._ID};
            String selection = android.os.Build.VERSION.SDK_INT >= 29
                ? (android.provider.MediaStore.MediaColumns.SIZE + "=? AND "
                    + android.provider.MediaStore.MediaColumns.IS_PENDING + "=0")
                : (android.provider.MediaStore.MediaColumns.SIZE + "=?");
            String[] selectionArgs = new String[]{String.valueOf(targetSize)};
            String sortOrder = android.provider.MediaStore.MediaColumns.DATE_ADDED + " DESC";
            cursor = resolver.query(collection, projection, selection, selectionArgs, sortOrder);
            if (cursor != null) {
                int idCol = cursor.getColumnIndex(android.provider.MediaStore.MediaColumns._ID);
                int scanned = 0;
                int rowCount = 0;
                byte[] reusableBuf = new byte[DUP_IO_BUF_SIZE];
                java.security.MessageDigest reusableMd = java.security.MessageDigest.getInstance("SHA-256");
                while (idCol >= 0 && scanned < MAX_DUP_SCAN && rowCount < 100 && cursor.moveToNext()) {
                    rowCount++;
                    long id = cursor.getLong(idCol);
                    android.net.Uri itemUri = android.content.ContentUris.withAppendedId(collection, id);
                    java.io.InputStream is = null;
                    try {
                        is = resolver.openInputStream(itemUri);
                        if (is == null) continue;
                        scanned++;
                        if (videoStreamMatchesFile(is, targetFile, targetPrefix, prefixLen,
                                targetHashHolder, reusableBuf, reusableMd)) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (is != null) {
                            try { is.close(); } catch (Throwable ignored) {}
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Throwable ignored) {}
            }
        }

        if (android.os.Build.VERSION.SDK_INT < 29) {
            try {
                File dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DCIM);
                if (dir != null && dir.isDirectory()) {
                    File[] files = dir.listFiles();
                    if (files != null) {
                        int scanned = 0;
                        byte[] reusableBuf = new byte[DUP_IO_BUF_SIZE];
                        java.security.MessageDigest reusableMd = java.security.MessageDigest.getInstance("SHA-256");
                        for (int i = 0; i < files.length && scanned < MAX_DUP_SCAN; i++) {
                            File f = files[i];
                            if (f == null || !f.isFile() || f.length() != targetSize) continue;
                            scanned++;
                            java.io.FileInputStream fis = null;
                            try {
                                fis = new java.io.FileInputStream(f);
                                if (videoStreamMatchesFile(fis, targetFile, targetPrefix, prefixLen,
                                        targetHashHolder, reusableBuf, reusableMd)) {
                                    return true;
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                if (fis != null) {
                                    try { fis.close(); } catch (Throwable ignored) {}
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /** 返回 1=已保存，2=相册已存在相同视频故跳过。 */
    static int downloadAndSaveRawCdnVideoCheckDup(final android.content.Context appCtx,
                                                  String idSeed,
                                                  List<String> videoUrls,
                                                  BatchSaveProgress.ProgressListener listener,
                                                  final boolean skipDuplicate,
                                                  android.net.Uri[] outUri,
                                                  long[] outSize) throws Exception {
        long ts = System.currentTimeMillis();
        int seq = sVideoTempSeq.getAndIncrement();
        cleanupStaleRawCache(appCtx.getCacheDir());
        String safeId = makeSafeTokenId(idSeed);
        final String dupSafeId = safeId;
        File tmpFile = new File(appCtx.getCacheDir(), "xhs_raw_vid_" + ts + "_" + seq + ".mp4");
        registerActiveTemp(tmpFile);
        try {
            byte[][] outSha256 = skipDuplicate ? new byte[1][] : null;
            LivePhotoMuxer.VideoPrefixDupChecker checker = (skipDuplicate && !dupSafeId.isEmpty())
                ? new LivePhotoMuxer.VideoPrefixDupChecker() {
                    @Override
                    public boolean isFastDuplicate(long contentLen, byte[] prefix, int prefixLen) {
                        return hasSaveFixDuplicateVideoByPrefix(appCtx, dupSafeId, contentLen, prefix, prefixLen);
                    }
                }
                : null;
            int dlRes = LivePhotoMuxer.downloadVideoToFileCheckDup(videoUrls, tmpFile, listener, checker, outSha256);
            if (dlRes == LivePhotoMuxer.VIDEO_DL_DUP_FAST) {
                XposedBridge.log("[xhs-savefix] raw-cdn video fast-skipped duplicate (4KB): " + dupSafeId);
                return 2;
            }
            if (skipDuplicate && hasDuplicateVideoInGallery(appCtx, tmpFile,
                    outSha256 != null ? outSha256[0] : null)) {
                XposedBridge.log("[xhs-savefix] raw-cdn video skipped duplicate: " + dupSafeId
                    + " (" + tmpFile.length() + "B)");
                return 2;
            }
            String displayName = "XHS_VIDEO_" + ts + (safeId.isEmpty() ? "" : "_" + safeId) + ".mp4";
            android.net.Uri savedUri = saveVideoFileToGallery(appCtx, tmpFile, displayName);
            long size = tmpFile.length();
            if (outUri != null && outUri.length > 0) outUri[0] = savedUri;
            if (outSize != null && outSize.length > 0) outSize[0] = size;
            XposedBridge.log("[xhs-savefix] raw-cdn video saved: " + displayName + " (" + size + "B)");
            return 1;
        } finally {
            unregisterActiveTemp(tmpFile);
            LivePhotoMuxer.safeDelete(tmpFile);
        }
    }

    static BatchImagePicker.ImgItem extractVideoCoverItem(Object noteFeed) {
        if (noteFeed == null) return null;
        try {
            List<BatchImagePicker.ImgItem> imgs = BatchImagePicker.extractImages(noteFeed);
            if (imgs != null && !imgs.isEmpty()) {
                int idx = 0;
                try {
                    Object ci = XposedHelpers.getObjectField(noteFeed, "coverImageIndex");
                    if (ci instanceof Integer) idx = ((Integer) ci).intValue();
                } catch (Throwable ignored) {}
                if (idx < 0 || idx >= imgs.size()) idx = 0;
                BatchImagePicker.ImgItem picked = imgs.get(idx);
                if (picked != null && ((picked.cdnToken != null && !picked.cdnToken.isEmpty())
                        || (picked.url != null && !picked.url.isEmpty()))) {
                    return picked;
                }
            }
        } catch (Throwable ignored) {}

        String bestUrl = null;
        try {
            Object v2 = XposedHelpers.getObjectField(noteFeed, "videoV2");
            if (v2 != null) {
                Object im = XposedHelpers.getObjectField(v2, "image");
                if (im != null) {
                    for (String fn : new String[]{"firstFrame", "thumbnail", "originGifUrl", "gifUrl"}) {
                        String u = safeStrField(im, fn);
                        if (u != null && isAllowedXhsMediaUrl(u)) {
                            bestUrl = u;
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (bestUrl == null) {
            for (String vf : new String[]{"video", "videoV1"}) {
                try {
                    Object vi = XposedHelpers.getObjectField(noteFeed, vf);
                    if (vi == null) continue;
                    String u = safeStrField(vi, "firstFrame");
                    if (u != null && isAllowedXhsMediaUrl(u)) {
                        bestUrl = u;
                        break;
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (bestUrl == null) return null;
        String token = extractCdnToken(null, bestUrl);
        return new BatchImagePicker.ImgItem(1, "", bestUrl, bestUrl,
            token == null ? "" : token, 0, 0, java.util.Collections.<String>emptyList());
    }

    static void downloadSingleRawImageItem(final android.app.Activity act,
                                           final BatchImagePicker.ImgItem item,
                                           final String progressTitle,
                                           final String doneLabel) {
        if (act == null || item == null) return;
        final android.content.Context appCtx = act.getApplicationContext() != null
            ? act.getApplicationContext() : act;
        final BatchSaveProgress.Session prog = BatchSaveProgress.startSingle(act, progressTitle);
        final BatchSaveProgress.ProgressListener listener = new BatchSaveProgress.ProgressListener() {
            @Override
            public void onProgress(long downloadedBytes, long totalBytes) {
                prog.updateBytes(downloadedBytes, totalBytes);
            }
        };
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.net.Uri[] outUri = new android.net.Uri[1];
                    String[] outMime = new String[1];
                    long[] outSize = new long[1];
                    String tok = (item.cdnToken != null && !item.cdnToken.isEmpty()) ? item.cdnToken : null;
                    int res = downloadAndSaveRawCdnCheckDup(
                        appCtx, tok, item.url, listener,
                        UpdatePrompt.isSkipDuplicateEnabled(appCtx), outUri, outMime, outSize);
                    if (res == 2) {
                        prog.finishSingle(true, "下载成功\n已跳过下载相册已有图片");
                    } else {
                        if (outUri[0] != null) prog.setSavedMedia(outUri[0], outMime[0]);
                        String msg = outSize[0] > 0
                            ? BatchSaveProgress.formatDoneWithFile(outMime[0], outSize[0])
                            : (doneLabel != null && !doneLabel.isEmpty() ? doneLabel : "下载成功");
                        prog.finishSingle(true, msg);
                    }
                } catch (Throwable err) {
                    XposedBridge.log("[xhs-savefix] single raw item failed: " + err);
                    prog.finishSingle(false, "下载失败\n请检查网络或权限后重试");
                }
            }
        }, "xhs-savefix-single-raw");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable err) {
            XposedBridge.log("[xhs-savefix] start single-raw thread failed: " + err);
            prog.finishSingle(false, "下载失败\n系统资源不足，请重试");
        }
    }

    private static void startRawCdnVideoDownload(final android.app.Activity act,
                                                 final String noteId,
                                                 final List<String> videoUrls,
                                                 final Runnable fallbackNative) {
        startRawCdnVideoDownload(act, noteId, videoUrls, fallbackNative, "CDN 视频");
    }

    private static void startRawCdnVideoDownload(final android.app.Activity act,
                                                 final String noteId,
                                                 final List<String> videoUrls,
                                                 final Runnable fallbackNative,
                                                 final String progressTitle) {
        final android.content.Context appCtx = act.getApplicationContext() != null
            ? act.getApplicationContext() : act;
        final BatchSaveProgress.Session prog = BatchSaveProgress.startSingle(act, progressTitle);
        final BatchSaveProgress.ProgressListener listener = new BatchSaveProgress.ProgressListener() {
            @Override
            public void onProgress(long downloadedBytes, long totalBytes) {
                prog.updateBytes(downloadedBytes, totalBytes);
            }
        };
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.net.Uri[] outUri = new android.net.Uri[1];
                    long[] outSize = new long[1];
                    int res = downloadAndSaveRawCdnVideoCheckDup(
                        appCtx, noteId, videoUrls, listener,
                        UpdatePrompt.isSkipDuplicateEnabled(appCtx), outUri, outSize);
                    if (res == 2) {
                        prog.finishSingle(true, "下载成功\n已跳过下载相册已有视频");
                    } else {
                        if (outUri[0] != null) prog.setSavedMedia(outUri[0], "video/mp4");
                        String doneMsg;
                        if ("实况视频".equals(progressTitle)) {
                            doneMsg = outSize[0] > 0
                                ? String.format(java.util.Locale.US, "下载成功 实况视频 %.2f MB", outSize[0] / 1048576.0)
                                : "下载成功 实况视频";
                        } else {
                            doneMsg = BatchSaveProgress.formatDoneWithFile(".mp4", outSize[0]);
                        }
                        prog.finishSingle(true, doneMsg);
                    }
                } catch (Throwable err) {
                    XposedBridge.log("[xhs-savefix] raw-cdn video failed (" + err + "), fallback native");
                    if (fallbackNative != null) {
                        prog.finishFallback("下载失败 改用原生保存");
                        fallbackNative.run();
                    } else {
                        prog.finishSingle(false, "下载失败\n请检查网络或权限后重试");
                    }
                }
            }
        }, "xhs-savefix-rawvid");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable err) {
            XposedBridge.log("[xhs-savefix] start rawvid thread failed: " + err);
            if (fallbackNative != null) {
                prog.finishFallback("下载失败 改用原生保存");
                fallbackNative.run();
            } else {
                prog.finishSingle(false, "下载失败\n系统资源不足，请重试");
            }
        }
    }

    private static void handleVideoSaveWithMode(final android.app.Activity act,
                                                final String noteId,
                                                final List<String> videoUrls,
                                                final BatchImagePicker.ImgItem coverItem,
                                                final Runnable invokeNativeVideo) {
        String mode = UpdatePrompt.getSaveMode(act);
        if (UpdatePrompt.SAVE_MODE_COMPRESSED.equals(mode) || videoUrls == null || videoUrls.isEmpty()) {
            sSuppressNativeSaveUntilMs = 0L;
            invokeNativeVideo.run();
            return;
        }
        if (UpdatePrompt.SAVE_MODE_RAW.equals(mode)) {
            startRawCdnVideoDownload(act, noteId, videoUrls, invokeNativeVideo);
            return;
        }
        showClarityChoiceDialog(
            act,
            "选择视频保存方式",
            "CDN下载视频：直接下载原始视频流，无二次转码\n原生压缩MP4：小红书自带保存流程（去水印可选）",
            "CDN下载视频",
            "原生压缩MP4",
            new AskConsumer() {
                @Override
                public void accept(boolean useRaw) {
                    if (useRaw) {
                        startRawCdnVideoDownload(act, noteId, videoUrls, invokeNativeVideo);
                    } else {
                        sSuppressNativeSaveUntilMs = 0L;
                        invokeNativeVideo.run();
                    }
                }
            },
            null,
            -1L,
            coverItem != null ? "保存视频封面原图" : null,
            coverItem != null ? new Runnable() {
                @Override
                public void run() {
                    downloadSingleRawImageItem(act, coverItem, "视频封面", "下载成功 视频封面");
                }
            } : null);
    }

    private void hookVideoAlbumChoice(final XC_LoadPackage.LoadPackageParam lpparam) {
        // 图集视频/影集帖与普通视频帖：
        // 拦截 9.61.0 bp9.t1.b / 9.60.1 hn9.s1.b / 9.56.0 ts9.r1.b
        String[][] targets = {
            {"bp9.t1", "zbb.f1"},
            {"hn9.s1", "x9b.f1"},
            {"ts9.r1", "kdb.c1"},
        };
        for (final String[] tg : targets) {
            if (tryHookVideoAlbumChoice(lpparam.classLoader, tg[0], "b", tg[1])) {
                return;
            }
        }
    }

    private boolean tryHookVideoAlbumChoice(final ClassLoader cl, final String clsName,
                                            final String methodName, String p2) {
        if (sHookedVideoAlbum.get()) return true;
        try {
            XposedHelpers.findAndHookMethod(clsName, cl, methodName,
                boolean.class, "android.app.Activity", p2,
                "com.xingin.entities.notedetail.NoteFeed", int.class, boolean.class,
                "android.view.ViewGroup", "kotlin.jvm.functions.Function1",
                "kotlin.jvm.functions.Function0",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        if (Boolean.TRUE.equals(BYPASS_VIDEO_ALBUM_ASK.get())) return;
                        final Object[] args = param.args;
                        if (args == null || args.length < 9
                                || !(args[1] instanceof android.app.Activity)
                                || args[3] == null) {
                            return;
                        }
                        final android.app.Activity act = (android.app.Activity) args[1];
                        BatchSaveProgress.trackActivity(act);
                        UpdatePrompt.isRemoveWatermarkEnabled(act);
                        final Object noteFeed = args[3];
                        final List<BatchImagePicker.ImgItem> images = BatchImagePicker.extractImages(noteFeed);
                        final boolean isSlides = isSlidesNote(noteFeed);
                        final String noteId = safeStrField(noteFeed, "id");
                        UpdatePrompt.isPreferH265VideoEnabled(act);
                        final List<String> videoUrls = extractNoteVideoCdnUrls(noteFeed, noteId);
                        final BatchImagePicker.ImgItem coverItem = extractVideoCoverItem(noteFeed);
                        XposedBridge.log("[xhs-savefix] " + clsName + "." + methodName + " noteId=" + noteId
                            + " imgs=" + images.size() + " isSlides=" + isSlides
                            + " vidUrls=" + videoUrls.size() + " hasCover=" + (coverItem != null));
                        boolean isVideoAlbum = images.size() > 1
                            || (isSlides && (!images.isEmpty() || (noteId != null && !noteId.isEmpty())));

                        final Object[] origArgs = args.clone();
                        final Object thisObj = param.thisObject;
                        final java.lang.reflect.Member method = param.method;
                        final Runnable invokeNativeVideo = new Runnable() {
                            @Override
                            public void run() {
                                act.runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        BYPASS_VIDEO_ALBUM_ASK.set(Boolean.TRUE);
                                        try {
                                            XposedBridge.invokeOriginalMethod(method, thisObj, origArgs);
                                        } catch (Throwable t) {
                                            XposedBridge.log("[xhs-savefix] " + clsName + "." + methodName + " invokeVideo err: " + t);
                                        } finally {
                                            BYPASS_VIDEO_ALBUM_ASK.remove();
                                        }
                                    }
                                });
                            }
                        };
                        final Runnable handleVideoSave = new Runnable() {
                            @Override
                            public void run() {
                                handleVideoSaveWithMode(act, noteId, videoUrls, coverItem, invokeNativeVideo);
                            }
                        };

                        if (isVideoAlbum) {
                            param.setResult(null);
                            act.runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        showVideoOrImageDialog(act, cl,
                                            images, isSlides, noteId, handleVideoSave);
                                    } catch (Throwable t) {
                                        XposedBridge.log("[xhs-savefix] showVideoOrImageDialog err: " + t);
                                        handleVideoSave.run();
                                    }
                                }
                            });
                        } else {
                            String mode = UpdatePrompt.getSaveMode(act);
                            if (UpdatePrompt.SAVE_MODE_COMPRESSED.equals(mode) || videoUrls.isEmpty()) {
                                sSuppressNativeSaveUntilMs = 0L;
                                return;
                            }
                            param.setResult(null);
                            act.runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        handleVideoSave.run();
                                    } catch (Throwable t) {
                                        XposedBridge.log("[xhs-savefix] handleVideoSave err: " + t);
                                        invokeNativeVideo.run();
                                    }
                                }
                            });
                        }
                    }
                });
            sHookedVideoAlbum.set(true);
            XposedBridge.log("[xhs-savefix] hooked " + clsName + "." + methodName + " (video-album & video CDN choice)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + clsName + "." + methodName + " failed (non-fatal): " + t);
            return false;
        }
    }

    private static boolean isSlidesNote(Object noteFeed) {
        if (noteFeed == null) return false;
        try {
            Object attrs = XposedHelpers.getObjectField(noteFeed, "noteAttributes");
            if (attrs instanceof List) {
                for (Object item : (List<?>) attrs) {
                    if ("slides".equals(item)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String firstNonEmptyJsonStr(org.json.JSONObject obj, String... keys) {
        if (obj == null) return null;
        for (String k : keys) {
            String v = obj.optString(k, "");
            if (v != null) {
                v = v.trim();
                if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) return v;
            }
        }
        return null;
    }

    private static org.json.JSONArray findImagesListRecursive(Object node, String targetNoteId) {
        if (node instanceof org.json.JSONObject) {
            org.json.JSONObject obj = (org.json.JSONObject) node;
            org.json.JSONArray arr = obj.optJSONArray("images_list");
            if (arr != null && arr.length() > 0) {
                String id = firstNonEmptyJsonStr(obj, "id", "note_id");
                if (targetNoteId == null || targetNoteId.isEmpty() || targetNoteId.equals(id)) {
                    return arr;
                }
            }
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                org.json.JSONArray found = findImagesListRecursive(obj.opt(k), targetNoteId);
                if (found != null && found.length() > 0) return found;
            }
        } else if (node instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONArray found = findImagesListRecursive(arr.opt(i), targetNoteId);
                if (found != null && found.length() > 0) return found;
            }
        }
        return null;
    }

    private static List<BatchImagePicker.ImgItem> fetchNoteImagesViaApi(String noteId) {
        List<BatchImagePicker.ImgItem> out = new java.util.ArrayList<>();
        if (noteId == null || noteId.isEmpty()) return out;
        try {
            String url = "https://edith.xiaohongshu.com/api/sns/v1/note/imagefeed?note_id="
                + java.net.URLEncoder.encode(noteId, "UTF-8")
                + "&page=1&num=1&fetch_mode=1&source=explore_feed";
            String text = fetchViaHost(url);
            if (text == null || text.isEmpty()) return out;
            org.json.JSONObject root = new org.json.JSONObject(text);
            org.json.JSONObject data = root.optJSONObject("data");
            Object searchRoot = data != null ? data : root;
            org.json.JSONArray arr = findImagesListRecursive(searchRoot, noteId);
            if (arr == null || arr.length() == 0) {
                arr = findImagesListRecursive(searchRoot, null);
            }
            if (arr == null) return out;
            int idx = 1;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject im = arr.optJSONObject(i);
                if (im == null) continue;
                String fid = firstNonEmptyJsonStr(im, "fileid", "file_id", "large_image_file_id", "trace_id");
                String u = firstNonEmptyJsonStr(im, "url");
                String uLarge = firstNonEmptyJsonStr(im, "url_size_large");
                String uSmall = firstNonEmptyJsonStr(im, "url_size_small");
                String orig = firstNonEmptyJsonStr(im, "original");
                String fullUrl = u != null ? u : (uLarge != null ? uLarge : orig);
                String token = extractCdnToken(fid, fullUrl);
                if (token == null) token = extractCdnToken(null, uSmall);
                if ((fullUrl == null || fullUrl.isEmpty()) && token != null) {
                    fullUrl = "https://sns-img-bd.xhscdn.com/" + token;
                }
                String thumbUrl = uSmall != null ? uSmall : fullUrl;
                if ((thumbUrl == null || thumbUrl.isEmpty()) && token != null) {
                    thumbUrl = "https://sns-img-bd.xhscdn.com/" + token + "?imageView2/2/w/360/format/jpg";
                }
                if ((token == null || token.isEmpty()) && (fullUrl == null || fullUrl.isEmpty())) {
                    continue;
                }
                int w = im.optInt("width", 0);
                int h = im.optInt("height", 0);
                java.util.Set<String> liveSet = new java.util.LinkedHashSet<String>();
                try {
                    org.json.JSONObject lpObj = im.optJSONObject("live_photo");
                    if (lpObj != null) {
                        String mStr = lpObj.optString("media", "");
                        if (mStr != null && !mStr.isEmpty()) {
                            LivePhotoMuxer.parseMediaJsonUrls(mStr, liveSet, true,
                                UpdatePrompt.isPreferH265VideoEnabledCached());
                        } else {
                            LivePhotoMuxer.parseMediaJsonUrls(lpObj.toString(), liveSet, true,
                                UpdatePrompt.isPreferH265VideoEnabledCached());
                        }
                    }
                    String lpu = firstNonEmptyJsonStr(im, "live_photo_url", "livePhotoUrl");
                    if (lpu != null && (lpu.startsWith("http://") || lpu.startsWith("https://"))) {
                        liveSet.add(lpu);
                    }
                    if (im.optJSONObject("stream") != null) {
                        LivePhotoMuxer.parseMediaJsonUrls(im.toString(), liveSet, true,
                            UpdatePrompt.isPreferH265VideoEnabledCached());
                    }
                } catch (Throwable ignored) {}
                out.add(new BatchImagePicker.ImgItem(
                    idx++,
                    fid == null ? "" : fid,
                    fullUrl == null ? "" : fullUrl,
                    thumbUrl == null ? "" : thumbUrl,
                    token,
                    w,
                    h,
                    new java.util.ArrayList<String>(liveSet)));
            }
            XposedBridge.log("[xhs-savefix] fetchNoteImagesViaApi noteId=" + noteId
                + " got " + out.size() + " images");
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] fetchNoteImagesViaApi err: " + t);
        }
        return out;
    }

    private static void showVideoOrImageDialog(final android.app.Activity act,
                                               final ClassLoader appCl,
                                               final List<BatchImagePicker.ImgItem> images,
                                               final boolean isSlides,
                                               final String noteId,
                                               final Runnable onChooseVideo) {
        if (act.isFinishing() || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
            onChooseVideo.run();
            return;
        }
        int liveCnt = 0;
        for (int i = 0; i < images.size(); i++) {
            if (images.get(i).isLivePhoto()) liveCnt++;
        }
        String titleText = images.size() > 1
            ? "选择保存方式（检测到 " + images.size() + " 张图集"
                + (liveCnt > 0 ? " · 含 " + liveCnt + " 张实况" : "") + "）"
            : "选择保存方式（检测到图集视频）";
        String descText = "此帖子以视频形式展示，但包含原始图片资源：\n"
            + "· 保存为图片：二级选择 CDN下载原图 / 原生压缩JPG\n"
            + "· 保存为视频：按保存模式选择 CDN下载视频 / 原生压缩MP4";

        int padH = BatchImagePicker.dp(act, 16);
        android.widget.LinearLayout root = BatchImagePicker.makeBottomSheetRoot(act, true);
        root.setPadding(padH, 0, padH, BatchImagePicker.navBarInset(act) + BatchImagePicker.dp(act, 14));

        android.widget.LinearLayout card = new android.widget.LinearLayout(act);
        card.setOrientation(android.widget.LinearLayout.VERTICAL);
        card.setPadding(BatchImagePicker.dp(act, 16), BatchImagePicker.dp(act, 16),
            BatchImagePicker.dp(act, 16), BatchImagePicker.dp(act, 16));
        android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
        cardBg.setColor(BatchImagePicker.colorSurface(act));
        cardBg.setCornerRadius(BatchImagePicker.dp(act, 16));
        card.setBackground(cardBg);

        android.widget.TextView titleTv = new android.widget.TextView(act);
        titleTv.setText(titleText);
        titleTv.setTextSize(16.5f);
        titleTv.setTypeface(null, android.graphics.Typeface.BOLD);
        titleTv.setTextColor(BatchImagePicker.colorTextPrimary(act));
        titleTv.setPadding(0, 0, 0, BatchImagePicker.dp(act, 6));
        card.addView(titleTv, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.TextView desc = new android.widget.TextView(act);
        desc.setText(descText);
        desc.setTextSize(13f);
        desc.setTextColor(BatchImagePicker.colorTextSecondary(act));
        desc.setLineSpacing(BatchImagePicker.dp(act, 3), 1f);
        card.addView(desc, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.LinearLayout btnBox = new android.widget.LinearLayout(act);
        btnBox.setOrientation(android.widget.LinearLayout.VERTICAL);
        btnBox.setPadding(0, BatchImagePicker.dp(act, 16), 0, 0);

        android.widget.LinearLayout actionRow = new android.widget.LinearLayout(act);
        actionRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);

        android.widget.TextView btnImg = BatchImagePicker.makeActionBtn(
            act, BatchImagePicker.COLOR_XHS_RED, android.graphics.Color.WHITE, true);
        btnImg.setText(images.size() > 1 ? "保存为图片 (" + images.size() + ")" : "保存为图片");
        android.widget.LinearLayout.LayoutParams imgLp = new android.widget.LinearLayout.LayoutParams(
            0, BatchImagePicker.dp(act, 44), 1f);
        imgLp.rightMargin = BatchImagePicker.dp(act, 8);
        actionRow.addView(btnImg, imgLp);

        android.widget.TextView btnVid = BatchImagePicker.makeActionBtn(
            act, BatchImagePicker.colorSecondaryFill(act), BatchImagePicker.colorTextPrimary(act), true);
        btnVid.setText("保存为视频");
        android.widget.LinearLayout.LayoutParams vidLp = new android.widget.LinearLayout.LayoutParams(
            0, BatchImagePicker.dp(act, 44), 1f);
        actionRow.addView(btnVid, vidLp);
        btnBox.addView(actionRow, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        card.addView(btnBox, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(card, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.LinearLayout cancelCard = BatchImagePicker.makeCancelCard(act, null);
        android.view.View btnCancel = cancelCard.getChildAt(0);
        android.widget.LinearLayout.LayoutParams cLp = new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = BatchImagePicker.dp(act, 10);
        root.addView(cancelCard, cLp);

        final android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(act).create();
        dialog.setView(root, 0, 0, 0, 0);
        final boolean[] handled = {false};

        btnImg.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (handled[0]) return;
                handled[0] = true;
                dialog.dismiss();
                if (images.size() > 1) {
                    BatchImagePicker.showItems(act, appCl, images);
                    return;
                }
                final BatchSaveProgress.Session fetchProg = BatchSaveProgress.startStatus(act, "获取图集", "正在获取图集…");
                Thread ft = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        List<BatchImagePicker.ImgItem> fetched = null;
                        try {
                            if (noteId != null && !noteId.isEmpty()) {
                                fetched = fetchNoteImagesViaApi(noteId);
                            }
                        } finally {
                            fetchProg.cancelSilent();
                        }
                        final List<BatchImagePicker.ImgItem> finalItems =
                            (fetched != null && fetched.size() > images.size()) ? fetched : images;
                        act.runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (act.isFinishing() || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
                                    return;
                                }
                                if (finalItems.size() > 1) {
                                    BatchImagePicker.showItems(act, appCl, finalItems);
                                } else if (finalItems.size() == 1) {
                                    String mode = UpdatePrompt.getSaveMode(act);
                                    if (UpdatePrompt.SAVE_MODE_RAW.equals(mode)) {
                                        BatchImagePicker.downloadBatchRaw(act, appCl, finalItems);
                                    } else if (UpdatePrompt.SAVE_MODE_COMPRESSED.equals(mode)) {
                                        BatchImagePicker.downloadBatchNative(act, appCl, finalItems);
                                    } else {
                                        showClarityChoiceDialog(
                                            act,
                                            "选择图片保存方式",
                                            "CDN下载原图：保持原始分辨率与格式，无二次压缩\n原生压缩JPG：小红书自带保存流程（去水印可选）",
                                            new AskConsumer() {
                                                @Override
                                                public void accept(boolean useRaw) {
                                                    if (useRaw) {
                                                        BatchImagePicker.downloadBatchRaw(act, appCl, finalItems);
                                                    } else {
                                                        BatchImagePicker.downloadBatchNative(act, appCl, finalItems);
                                                    }
                                                }
                                            },
                                            null);
                                    }
                                } else {
                                    android.widget.Toast.makeText(act,
                                        "未获取到原始图片，改为保存视频",
                                        android.widget.Toast.LENGTH_SHORT).show();
                                    onChooseVideo.run();
                                }
                            }
                        });
                    }
                }, "xhs-savefix-slides-img");
                ft.setDaemon(true);
                ft.start();
            }
        });
        btnVid.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (handled[0]) return;
                handled[0] = true;
                dialog.dismiss();
                onChooseVideo.run();
            }
        });
        btnCancel.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                if (handled[0]) return;
                handled[0] = true;
                dialog.dismiss();
            }
        });
        dialog.show();
        BatchImagePicker.applyBottomSheetWindow(dialog, act);
    }

    private void hookRawCdnImageSave(XC_LoadPackage.LoadPackageParam lpparam) {
        String[] helperCandidates = {"pq8.i", "bp8.i", "wu8.i"};
        for (final String helperCls : helperCandidates) {
            if (tryHookRawCdnImageSave(lpparam.classLoader, helperCls, "i")) {
                return;
            }
        }
    }

    private boolean tryHookRawCdnImageSave(ClassLoader cl, final String helperCls, final String methodName) {
        if (sHookedRawCdn.get()) return true;
        try {
            XposedHelpers.findAndHookMethod(helperCls, cl, methodName,
                "android.app.Activity", String.class, String.class, String.class, String.class,
                boolean.class, "kotlin.jvm.functions.Function1", "kotlin.jvm.functions.Function1",
                boolean.class, boolean.class, boolean.class,
                new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(final MethodHookParam param) {
                            final Object[] args = param.args;
                            if (args != null && args.length >= 6 && args[0] instanceof android.app.Activity) {
                                android.app.Activity wmAct = (android.app.Activity) args[0];
                                if (UpdatePrompt.isRemoveWatermarkEnabled(wmAct) && Boolean.FALSE.equals(args[5])) {
                                    args[5] = Boolean.TRUE;
                                }
                            }
                            if (Boolean.TRUE.equals(BYPASS_RAW_CDN.get())) return;
                            if (args == null || args.length < 11) return;
                            if (!(args[0] instanceof android.app.Activity)) return;
                            final android.app.Activity act = (android.app.Activity) args[0];
                            BatchSaveProgress.trackActivity(act);
                            UpdatePrompt.isRemoveWatermarkEnabled(act);
                            final String fileId = args[1] instanceof String ? (String) args[1] : null;
                            final String imageUrl = args[3] instanceof String ? (String) args[3] : null;
                            // 有滤镜参数时走原生流程保留滤镜
                            if (args[4] instanceof String && !((String) args[4]).isEmpty()) return;

                            // 实况照片封面下载(z2==false): 按用户选择走 CDN 原图或原生压缩封面,均不直接单独入相册
                            Boolean liveCoverRaw = LIVE_COVER_USE_RAW.get();
                            if (!Boolean.TRUE.equals(args[8])) {
                                Boolean removedId = (fileId != null && !fileId.isEmpty())
                                    ? sPendingLiveCoverRaw.remove(fileId) : null;
                                Boolean removedUrl = (imageUrl != null && !imageUrl.isEmpty())
                                    ? sPendingLiveCoverRaw.remove(imageUrl) : null;
                                if (liveCoverRaw == null) {
                                    liveCoverRaw = removedId != null ? removedId : removedUrl;
                                }
                            } else if (liveCoverRaw != null) {
                                if (fileId != null && !fileId.isEmpty()) sPendingLiveCoverRaw.remove(fileId);
                                if (imageUrl != null && !imageUrl.isEmpty()) sPendingLiveCoverRaw.remove(imageUrl);
                            }
                            if (sPendingLiveCoverRaw.size() > 200) {
                                sPendingLiveCoverRaw.clear();
                            }
                            if (liveCoverRaw != null) {
                                if (!liveCoverRaw.booleanValue()) return;
                                final String liveToken = extractCdnToken(fileId, imageUrl);
                                if (liveToken == null || liveToken.isEmpty()) return;
                                param.setResult(null);
                                startRawCdnDownload(act, liveToken, param.method, param.thisObject, args.clone(), false, true);
                                return;
                            }

                            // z2==false 且非实况保存路径(如临时分享),走原生流程
                            if (!Boolean.TRUE.equals(args[8])) return;

                            final String mode = UpdatePrompt.getSaveMode(act);
                            if (UpdatePrompt.SAVE_MODE_COMPRESSED.equals(mode)) {
                                sSuppressNativeSaveUntilMs = 0L;
                                XposedBridge.log("[xhs-savefix] raw-cdn skipped (mode=compressed)");
                                return;
                            }
                            final String token = extractCdnToken(fileId, imageUrl);
                            if (token == null || token.isEmpty()) return;

                            final Object[] origArgs = args.clone();
                            final Object thisObj = param.thisObject;
                            final java.lang.reflect.Member method = param.method;

                            if (UpdatePrompt.SAVE_MODE_RAW.equals(mode)) {
                                param.setResult(null);
                                startRawCdnDownload(act, token, method, thisObj, origArgs);
                                return;
                            }

                            param.setResult(null);
                            final AskConsumer dispatchChoice = new AskConsumer() {
                                @Override
                                public void accept(boolean useRaw) {
                                    if (useRaw) {
                                        startRawCdnDownload(act, token, method, thisObj, origArgs);
                                    } else {
                                        act.runOnUiThread(new Runnable() {
                                            @Override
                                            public void run() {
                                                invokeNativeSave(method, thisObj, origArgs);
                                            }
                                        });
                                    }
                                }
                            };
                            final Runnable cancelChoice = new Runnable() {
                                @Override
                                public void run() {
                                    if (origArgs[7] != null) {
                                        act.runOnUiThread(new Runnable() {
                                            @Override
                                            public void run() {
                                                try {
                                                    XposedHelpers.callMethod(origArgs[7], "invoke", Integer.valueOf(-1));
                                                } catch (Throwable ignored) {}
                                            }
                                        });
                                    }
                                }
                            };

                            final long myGen;
                            synchronized (ASK_LOCK) {
                                if (sAskDialogOpen) {
                                    android.app.Activity askAct = sActiveAskAct == null ? null : sActiveAskAct.get();
                                    android.app.AlertDialog askDlg = sActiveAskDialog == null ? null : sActiveAskDialog.get();
                                    boolean stale = askAct == null || askAct.isFinishing()
                                        || (android.os.Build.VERSION.SDK_INT >= 17 && askAct.isDestroyed())
                                        || (askDlg != null && !askDlg.isShowing());
                                    if (!stale) {
                                        sAskWaiters.add(dispatchChoice);
                                        sAskCancels.add(cancelChoice);
                                        return; // 并发调用共享同一个弹窗
                                    }
                                    sAskDialogOpen = false;
                                    sActiveAskDialog = null;
                                    sActiveAskAct = null;
                                    sAskWaiters.clear();
                                    sAskCancels.clear();
                                }
                                myGen = ++sAskGen;
                                sAskWaiters.add(dispatchChoice);
                                sAskCancels.add(cancelChoice);
                                sAskDialogOpen = true;
                                sActiveAskAct = new java.lang.ref.WeakReference<>(act);
                            }

                            act.runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        synchronized (ASK_LOCK) {
                                            if (sAskGen != myGen) return;
                                        }
                                        showClarityChoiceDialog(
                                            act,
                                            "选择图片保存方式",
                                            "CDN下载原图：保持原始分辨率与格式，无二次压缩\n原生压缩JPG：小红书自带保存流程（去水印可选）",
                                            "CDN下载原图",
                                            "原生压缩JPG",
                                            new AskConsumer() {
                                                @Override
                                                public void accept(boolean useRaw) {
                                                    resolveAskWaiters(myGen, useRaw);
                                                }
                                            },
                                            new Runnable() {
                                                @Override
                                                public void run() {
                                                    cancelAskWaiters(myGen);
                                                }
                                            },
                                            myGen);
                                    } catch (Throwable e) {
                                        XposedBridge.log("[xhs-savefix] ask dialog err: " + e);
                                        resolveAskWaiters(myGen, true);
                                    }
                                }
                            });
                        }
                    });
                sImageSaveHelperClass = helperCls;
                sImageSaveHelperMethod = methodName;
                sHookedRawCdn.set(true);
                XposedBridge.log("[xhs-savefix] hooked " + helperCls + "." + methodName + " (raw CDN image save)");
                return true;
            } catch (Throwable t) {
                XposedBridge.log("[xhs-savefix] hook " + helperCls + "." + methodName + " failed (non-fatal): " + t);
                return false;
            }
    }

    private static final class NativeSnackbarMirror {
        volatile BatchSaveProgress.Session session;
        volatile boolean finished;
        volatile int lastProgress;
    }

    private static final java.util.WeakHashMap<Object, NativeSnackbarMirror> NATIVE_SNACKBAR_STATES =
        new java.util.WeakHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, java.lang.reflect.Field[]> SNACKBAR_VG_FIELD_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>();

    private static NativeSnackbarMirror getSnackbarMirror(Object snackbarObj) {
        synchronized (NATIVE_SNACKBAR_STATES) {
            NativeSnackbarMirror m = NATIVE_SNACKBAR_STATES.get(snackbarObj);
            if (m == null) {
                m = new NativeSnackbarMirror();
                NATIVE_SNACKBAR_STATES.put(snackbarObj, m);
            }
            return m;
        }
    }

    private static android.app.Activity extractActivityFromSnackbar(Object snackbarObj) {
        if (snackbarObj != null) {
            try {
                Class<?> cls = snackbarObj.getClass();
                java.lang.reflect.Field[] fields = SNACKBAR_VG_FIELD_CACHE.get(cls);
                if (fields == null) {
                    java.util.List<java.lang.reflect.Field> list = new java.util.ArrayList<>();
                    Class<?> c = cls;
                    while (c != null && c != Object.class) {
                        java.lang.reflect.Field[] fs = c.getDeclaredFields();
                        for (int i = 0; i < fs.length; i++) {
                            if (android.view.ViewGroup.class.isAssignableFrom(fs[i].getType())) {
                                fs[i].setAccessible(true);
                                list.add(fs[i]);
                            }
                        }
                        c = c.getSuperclass();
                    }
                    fields = list.toArray(new java.lang.reflect.Field[0]);
                    SNACKBAR_VG_FIELD_CACHE.put(cls, fields);
                }
                for (int i = 0; i < fields.length; i++) {
                    Object vg = fields[i].get(snackbarObj);
                    if (vg instanceof android.view.View) {
                        android.content.Context ctx = ((android.view.View) vg).getContext();
                        int depth = 0;
                        while (ctx instanceof android.content.ContextWrapper && depth < 12) {
                            if (ctx instanceof android.app.Activity) {
                                return (android.app.Activity) ctx;
                            }
                            ctx = ((android.content.ContextWrapper) ctx).getBaseContext();
                            depth++;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return BatchSaveProgress.getCurrentActivityOr(null);
    }

    private static String readCachedStrField(Object obj, java.lang.reflect.Field cached, String fallbackName) {
        if (obj == null) return null;
        if (cached != null) {
            try {
                Object v = cached.get(obj);
                return v instanceof String ? (String) v : null;
            } catch (Throwable ignored) {}
        }
        return safeStrField(obj, fallbackName);
    }

    /**
     * 1.65 统一所有保存状态 UI 到底部圆环胶囊：
     * - 将原生底部 SaveProgressWithShareSnackbar（q6c.j / k9c.j）镜像重定向到 BatchSaveProgress 胶囊
     * - 全局隐藏原生「微信 分享」按钮，并保留未混淆 ViewBinding 构造函数兜底
     * - 将频控居中白色「保存成功」吐司（ggd.o.g / hid.o.g）重定向到同一个底部胶囊
     */
    private void hookNativeSaveSnackbar(XC_LoadPackage.LoadPackageParam lpparam) {
        String[][] snackbarCandidates = {
            // {clsName, showMethod, successMethod, dismissMethod, progressIntMethod, progressSuffixMethod, shareTrackMethod}
            {"u8c.j", "b", "d",  "a", "W", "c", "z"}, // 9.61.0
            {"q6c.j", "Y", "a0", "X", "W", "Z", "u"}, // 9.60.1
            {"k9c.j", "b", "d",  "a", "W", "c", "z"}  // 9.56.0
        };
        for (int i = 0; i < snackbarCandidates.length; i++) {
            if (tryHookNativeSaveSnackbar(lpparam.classLoader,
                    snackbarCandidates[i][0], snackbarCandidates[i][1], snackbarCandidates[i][2],
                    snackbarCandidates[i][3], snackbarCandidates[i][4], snackbarCandidates[i][5],
                    snackbarCandidates[i][6], "v", "w")) {
                break;
            }
        }

        // 未混淆 ViewBinding 兜底：小红书升级导致 q6c.j/k9c.j 改名时，仍隐藏微信分享容器
        try {
            Class<?> bindingCls = lpparam.classLoader.loadClass(
                "com.xingin.redview.databinding.RedViewSaveProgressWithShareSnackbarBinding");
            java.lang.reflect.Constructor<?>[] ctors = bindingCls.getDeclaredConstructors();
            XC_MethodHook hideShareHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length < 11) return;
                        Object last = param.args[param.args.length - 1];
                        if (last instanceof android.widget.FrameLayout) {
                            android.widget.FrameLayout v = (android.widget.FrameLayout) last;
                            v.setVisibility(android.view.View.GONE);
                            v.setClickable(false);
                            v.setFocusable(false);
                            android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
                            if (lp != null) {
                                lp.width = 0;
                                lp.height = 0;
                                v.setLayoutParams(lp);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            };
            for (int ci = 0; ci < ctors.length; ci++) {
                XposedBridge.hookMethod(ctors[ci], hideShareHook);
            }
            XposedBridge.log("[xhs-savefix] hooked RedViewSaveProgressWithShareSnackbarBinding.<init> (fallback hide WeChat share)");
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook RedViewSaveProgressWithShareSnackbarBinding failed (non-fatal): " + t);
        }

        String[] toastCandidates = {"oid.o", "ggd.o", "hid.o"};
        for (int i = 0; i < toastCandidates.length; i++) {
            if (tryHookSaveToast(lpparam.classLoader, toastCandidates[i], "g")) {
                break;
            }
        }
    }

    private boolean tryHookNativeSaveSnackbar(ClassLoader cl, final String clsName,
                                              String showMethod, String successMethod,
                                              String dismissMethod, String progressIntMethod,
                                              String progressSuffixMethod, String shareTrackMethod,
                                              final String titleVName, final String titleWName) {
        if (sHookedSnackbar.get()) return true;
        try {
            final Class<?> clsObj = cl.loadClass(clsName);
            try {
                clsObj.getDeclaredMethod("setShowShare", boolean.class);
            } catch (Throwable notMatch) {
                return false;
            }
            java.lang.reflect.Field tvf = null;
            java.lang.reflect.Field twf = null;
            try {
                tvf = clsObj.getDeclaredField(titleVName);
                tvf.setAccessible(true);
            } catch (Throwable ignored) {}
            try {
                twf = clsObj.getDeclaredField(titleWName);
                twf.setAccessible(true);
            } catch (Throwable ignored) {}
            final java.lang.reflect.Field titleVField = tvf;
            final java.lang.reflect.Field titleWField = twf;
            // 预解析所有必要方法（沿父类链查找），避免部分挂钩后抛异常导致半挂钩吞掉原生 UI
            Method mSetShowShare = findMethodInHierarchy(clsObj, "setShowShare", boolean.class);
            Method mReset = findMethodInHierarchy(clsObj, "reset");
            Method mGetProgress = findMethodInHierarchy(clsObj, "getProgress");
            if (mSetShowShare == null || mReset == null || mGetProgress == null) {
                return false;
            }
            Method mProgInt = findMethodOrByParams(clsObj, progressIntMethod, int.class);
            Method mProgSuffix = findMethodOrByParams(clsObj, progressSuffixMethod, int.class, String.class);
            Method mSuccess = (successMethod != null && !successMethod.isEmpty())
                ? findMethodInHierarchy(clsObj, successMethod) : null;
            Method mShow = (showMethod != null && !showMethod.isEmpty())
                ? findMethodInHierarchy(clsObj, showMethod) : null;
            Method mDismiss = (dismissMethod != null && !dismissMethod.isEmpty())
                ? findMethodInHierarchy(clsObj, dismissMethod) : null;
            if (mSuccess == null || mShow == null || mDismiss == null) {
                XposedBridge.log("[xhs-savefix] skip snackbar hook " + clsName
                    + ": missing required method (success/show/dismiss)");
                return false;
            }
            Method mProgressingTitle = findMethodInHierarchy(clsObj, "setProgressingTitle", String.class);
            Method mShareTrack = null;
            try {
                Class<?> fn0Cls = cl.loadClass("kotlin.jvm.functions.Function0");
                mShareTrack = findMethodOrByParams(clsObj, shareTrackMethod, int.class, fn0Cls);
            } catch (Throwable ignored) {}

            java.util.List<XC_MethodHook.Unhook> unhooks = new java.util.ArrayList<>();
            try {
                unhooks.add(XposedBridge.hookMethod(mSetShowShare,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.args[0] = Boolean.FALSE;
                        }
                    }));
                if (mProgressingTitle != null) {
                    unhooks.add(XposedBridge.hookMethod(mProgressingTitle,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (param.args != null && param.args.length > 0
                                        && param.args[0] instanceof String
                                        && !((String) param.args[0]).isEmpty()) {
                                    NativeSnackbarMirror m = getSnackbarMirror(param.thisObject);
                                    synchronized (m) {
                                        m.finished = false;
                                    }
                                }
                            }
                        }));
                }
                unhooks.add(XposedBridge.hookMethod(mReset,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            NativeSnackbarMirror m = getSnackbarMirror(param.thisObject);
                            synchronized (m) {
                                if (m.session != null && !m.session.finished.get()) {
                                    m.session.cancelSilent();
                                }
                                m.session = null;
                                m.finished = false;
                                m.lastProgress = 0;
                            }
                        }
                    }));
                unhooks.add(XposedBridge.hookMethod(mGetProgress,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            NativeSnackbarMirror m = getSnackbarMirror(param.thisObject);
                            synchronized (m) {
                                param.setResult(Integer.valueOf(m.lastProgress));
                            }
                        }
                    }));
                if (mShareTrack != null) {
                    unhooks.add(XposedBridge.hookMethod(mShareTrack,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                param.setResult(null);
                            }
                        }));
                }
                if (mProgInt != null) {
                    unhooks.add(XposedBridge.hookMethod(mProgInt,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                param.setResult(null);
                                if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Integer)) {
                                    return;
                                }
                                int pct = ((Integer) param.args[0]).intValue();
                                if (pct < 0) pct = 0;
                                if (pct > 100) pct = 100;
                                NativeSnackbarMirror m = getSnackbarMirror(param.thisObject);
                                synchronized (m) {
                                    m.lastProgress = pct;
                                    if (isSuppressingNativeSaveUi() || m.finished) return;
                                    String title = "正在下载";
                                    if (m.session != null && m.session.finished.get()) {
                                        m.finished = true;
                                        return;
                                    }
                                    if (m.session == null && pct > 0 && pct < 100) {
                                        m.session = BatchSaveProgress.startNative(
                                            extractActivityFromSnackbar(param.thisObject), title);
                                    }
                                    if (m.session == null || m.session.finished.get()) return;
                                    m.session.setStatus(title + " " + pct + "%", pct / 100f);
                                }
                            }
                        }));
                }
                if (mProgSuffix != null) {
                    unhooks.add(XposedBridge.hookMethod(mProgSuffix,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                param.setResult(null);
                                if (param.args == null || param.args.length < 1 || !(param.args[0] instanceof Integer)) {
                                    return;
                                }
                                int pct = ((Integer) param.args[0]).intValue();
                                if (pct < 0) pct = 0;
                                if (pct > 100) pct = 100;
                                NativeSnackbarMirror m = getSnackbarMirror(param.thisObject);
                                synchronized (m) {
                                    m.lastProgress = pct;
                                    if (isSuppressingNativeSaveUi() || m.finished) return;
                                    String title = "正在下载";
                                    if (m.session != null && m.session.finished.get()) {
                                        m.finished = true;
                                        return;
                                    }
                                    if (m.session == null && pct > 0 && pct < 100) {
                                        m.session = BatchSaveProgress.startNative(
                                            extractActivityFromSnackbar(param.thisObject), title);
                                    }
                                    if (m.session == null || m.session.finished.get()) return;
                                    String rawSuffix = (param.args.length >= 2 && param.args[1] instanceof String)
                                        ? (String) param.args[1] : null;
                                    String suffix = (rawSuffix != null && !rawSuffix.isEmpty())
                                        ? (" " + rawSuffix) : (" " + pct + "%");
                                    m.session.setStatus(title + suffix, pct / 100f);
                                }
                            }
                        }));
                }
                if (mSuccess != null) {
                    unhooks.add(XposedBridge.hookMethod(mSuccess,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                param.setResult(null);
                                NativeSnackbarMirror m = getSnackbarMirror(param.thisObject);
                                synchronized (m) {
                                    m.finished = true;
                                    m.lastProgress = 100;
                                    if (isSuppressingNativeSaveUi()) {
                                        if (m.session != null && !m.session.finished.get()) {
                                            m.session.cancelSilent();
                                        }
                                        m.session = null;
                                        return;
                                    }
                                    String title = "下载成功";
                                    if (m.session != null && !m.session.finished.get()) {
                                        m.session.finishSingle(true, title);
                                        m.session = null;
                                    } else {
                                        BatchSaveProgress.showTransient(
                                            extractActivityFromSnackbar(param.thisObject), true, title);
                                    }
                                }
                            }
                        }));
                }
                if (mShow != null) {
                    unhooks.add(XposedBridge.hookMethod(mShow,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                param.setResult(null);
                                NativeSnackbarMirror m = getSnackbarMirror(param.thisObject);
                                synchronized (m) {
                                    // 单图/实况保存完成后，宿主会先调用 d() 置为完成态，再调用 b() 挂载显示；
                                    // 若已 finished，不能覆盖为无终止信号的「正在保存…」转圈。
                                    if (m.finished) {
                                        return;
                                    }
                                    if (m.session != null && !m.session.finished.get()) {
                                        m.session.cancelSilent();
                                    }
                                    m.session = null;
                                    m.lastProgress = 0;
                                    if (isSuppressingNativeSaveUi()) return;
                                    m.session = BatchSaveProgress.startNative(
                                        extractActivityFromSnackbar(param.thisObject), "正在下载…");
                                }
                            }
                        }));
                }
                if (mDismiss != null) {
                    unhooks.add(XposedBridge.hookMethod(mDismiss,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                param.setResult(null);
                                NativeSnackbarMirror m = getSnackbarMirror(param.thisObject);
                                synchronized (m) {
                                    if (m.session != null && !m.session.finished.get()) {
                                        m.session.cancelSilent();
                                    }
                                    m.session = null;
                                    m.finished = false;
                                }
                            }
                        }));
                }
            } catch (Throwable hookErr) {
                for (int i = unhooks.size() - 1; i >= 0; i--) {
                    try {
                        Object u = unhooks.get(i);
                        if (u != null) u.getClass().getMethod("unhook").invoke(u);
                    } catch (Throwable ignored) {}
                }
                throw hookErr;
            }
            sHookedSnackbar.set(true);
            XposedBridge.log("[xhs-savefix] hooked " + clsName
                + " (unify save snackbar to bottom capsule + hide WeChat share)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + clsName + " failed (non-fatal): " + t);
            return false;
        }
    }

    private boolean tryHookSaveToast(ClassLoader cl, final String toastCls, final String methodName) {
        if (sHookedToast.get()) return true;
        try {
            Class<?> clsObj = cl.loadClass(toastCls);
            Method funnel = null;
            Method[] ms = clsObj.getDeclaredMethods();
            for (int j = 0; j < ms.length; j++) {
                Method m = ms[j];
                if (methodName.equals(m.getName())) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 9 && CharSequence.class.isAssignableFrom(pt[0])) {
                        funnel = m;
                        break;
                    }
                }
            }
            if (funnel == null) return false;
            XposedBridge.hookMethod(funnel,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args != null && param.args.length > 0 && param.args[0] instanceof CharSequence) {
                            String rawMsg = param.args[0].toString().trim();
                            String msg = P_TRAIL_PUNCT.matcher(rawMsg).replaceFirst("");
                            boolean isOk = "保存成功".equals(msg) || "图片保存成功".equals(msg)
                                    || "视频保存成功".equals(msg) || "已保存到相册".equals(msg)
                                    || "图片已保存到相册".equals(msg) || "视频已保存到相册".equals(msg)
                                    || "实况照片已保存".equals(msg);
                            boolean isErr = "保存失败".equals(msg) || "图片保存失败".equals(msg)
                                    || "视频保存失败".equals(msg) || "下载失败".equals(msg);
                            if (isOk || isErr) {
                                android.app.Activity curAct = BatchSaveProgress.getCurrentActivityOr(null);
                                if (curAct == null) return;
                                if (isSuppressingNativeSaveUi()) {
                                    if (sNativeBatchDepth.get() == 0) {
                                        param.setResult(null);
                                    }
                                    return;
                                }
                                boolean shown = BatchSaveProgress.showTransient(
                                    curAct, isOk, isOk ? "下载成功" : "下载失败\n请检查网络或权限后重试");
                                if (shown) {
                                    param.setResult(null);
                                }
                            }
                        }
                    }
                });
            sHookedToast.set(true);
            XposedBridge.log("[xhs-savefix] hooked " + toastCls + "." + methodName + " (unify save-success toast to capsule)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + toastCls + "." + methodName + " failed (non-fatal): " + t);
            return false;
        }
    }

    // ---------- 1.7 实况照片（Live Photo）无水印动态保存 ----------
    // 功能思路参考 Xyner Nova「小红书 Live 照片去水印保存并保留动态播放」设计

    private static void cacheLiveVideoUrl(String liveFileId, String liveVideoUrl) {
        if (liveFileId == null || liveFileId.isEmpty() || liveVideoUrl == null || liveVideoUrl.isEmpty()) return;
        java.util.List<String> list = sLiveVideoUrlsByFileId.get(liveFileId);
        if (list == null) {
            if (sLiveVideoUrlsByFileId.size() > 200) {
                sLiveVideoUrlsByFileId.clear();
            }
            list = new java.util.concurrent.CopyOnWriteArrayList<>();
            java.util.List<String> prev = sLiveVideoUrlsByFileId.putIfAbsent(liveFileId, list);
            if (prev != null) list = prev;
        }
        if (!list.contains(liveVideoUrl)) {
            list.add(liveVideoUrl);
        }
    }

    private static void cacheLiveVideoUrls(String liveFileId, java.util.List<String> urls) {
        if (liveFileId == null || liveFileId.isEmpty() || urls == null || urls.isEmpty()) return;
        for (int i = 0; i < urls.size(); i++) {
            cacheLiveVideoUrl(liveFileId, urls.get(i));
        }
    }

    private static void cacheLiveVideoUrlLists(String liveFileId,
                                               java.util.List<String> h265Order,
                                               java.util.List<String> h264Order) {
        if (liveFileId == null || liveFileId.isEmpty()) return;
        if (sLiveVideoUrlsH265ByFileId.size() > 200) sLiveVideoUrlsH265ByFileId.clear();
        if (sLiveVideoUrlsH264ByFileId.size() > 200) sLiveVideoUrlsH264ByFileId.clear();
        if (h265Order != null && !h265Order.isEmpty()) {
            sLiveVideoUrlsH265ByFileId.put(liveFileId, new java.util.concurrent.CopyOnWriteArrayList<>(h265Order));
            cacheLiveVideoUrls(liveFileId, h265Order);
        }
        if (h264Order != null && !h264Order.isEmpty()) {
            sLiveVideoUrlsH264ByFileId.put(liveFileId, new java.util.concurrent.CopyOnWriteArrayList<>(h264Order));
            cacheLiveVideoUrls(liveFileId, h264Order);
        }
    }

    private static java.util.List<String> getRankedLiveVideoUrls(String liveFileId, String fallbackUrl) {
        boolean preferH265 = UpdatePrompt.isPreferH265VideoEnabledCached();
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (liveFileId != null && !liveFileId.isEmpty()) {
            java.util.List<String> preferred = preferH265
                ? sLiveVideoUrlsH265ByFileId.get(liveFileId)
                : sLiveVideoUrlsH264ByFileId.get(liveFileId);
            java.util.List<String> secondary = preferH265
                ? sLiveVideoUrlsH264ByFileId.get(liveFileId)
                : sLiveVideoUrlsH265ByFileId.get(liveFileId);
            if (preferred != null) {
                for (int i = 0; i < preferred.size(); i++) {
                    String u = preferred.get(i);
                    if (u != null && !u.isEmpty()) out.add(u);
                }
            }
            if (secondary != null) {
                for (int i = 0; i < secondary.size(); i++) {
                    String u = secondary.get(i);
                    if (u != null && !u.isEmpty()) out.add(u);
                }
            }
            java.util.List<String> fallbackList = sLiveVideoUrlsByFileId.get(liveFileId);
            if (fallbackList != null) {
                for (int i = 0; i < fallbackList.size(); i++) {
                    String u = fallbackList.get(i);
                    if (u != null && !u.isEmpty()) out.add(u);
                }
            }
        }
        if (fallbackUrl != null && !fallbackUrl.isEmpty()) {
            out.add(fallbackUrl);
        }
        return new java.util.ArrayList<>(out);
    }

    private void hookLivePhotoSave(final XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader cl = lpparam.classLoader;

        // 1) 9.61.0 jy9.j.f / 9.60.1 pw9.j.f / 9.56.0 b2a.j.f(fileId, isBatch): 绕过带水印实况视频接口,直接返回原始无水印视频流 URL
        String[] liveFCandidates = {"jy9.j", "pw9.j", "b2a.j"};
        for (final String liveCls : liveFCandidates) {
            if (tryHookLivePhotoF(cl, liveCls, "f")) {
                break;
            }
        }

        // 2) 9.61.0 jy9.j.c / 9.60.1 pw9.j.c / 9.56.0 b2a.j.b: 拦截单张实况照片保存
        String[][] liveBCandidates = {
            {"jy9.j", "c", "v4a.m", "pq9.i"},
            {"pw9.j", "c", "y2a.m", "vo9.i"},
            {"b2a.j", "b", "v7a.m", "hu9.i"},
        };
        for (final String[] tg : liveBCandidates) {
            if (tryHookLivePhotoC(cl, tg[0], tg[1], tg[2], tg[3])) {
                return;
            }
        }
    }

    private boolean tryHookLivePhotoF(final ClassLoader cl, final String liveCls, final String methodName) {
        if (sHookedLiveF.get()) return true;
        try {
            XposedHelpers.findAndHookMethod(liveCls, cl, methodName,
                String.class, boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!UpdatePrompt.isRemoveWatermarkEnabledCached()) return;
                        try {
                            String unwatermarked = LIVE_UNWATERMARKED_VIDEO_URL.get();
                            if ((unwatermarked == null || unwatermarked.isEmpty())
                                    && param.args != null && param.args.length > 0
                                    && param.args[0] instanceof String) {
                                java.util.List<String> ranked = getRankedLiveVideoUrls((String) param.args[0], null);
                                if (!ranked.isEmpty()) unwatermarked = ranked.get(0);
                            }
                            if (unwatermarked != null && !unwatermarked.isEmpty()) {
                                Class<?> obsCls = cl.loadClass("io.reactivex.Observable");
                                java.lang.reflect.Method just = obsCls.getMethod("just", Object.class);
                                Object obs = just.invoke(null, unwatermarked);
                                param.setResult(obs);
                                XposedBridge.log("[xhs-savefix] live-photo video bypassed watermark API -> direct stream");
                            }
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-savefix] " + liveCls + "." + methodName + " override err: " + t);
                        }
                    }
                });
            sHookedLiveF.set(true);
            XposedBridge.log("[xhs-savefix] hooked " + liveCls + "." + methodName + " (live-photo unwatermarked video)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + liveCls + "." + methodName + " failed (non-fatal): " + t);
            return false;
        }
    }

    private boolean tryHookLivePhotoC(ClassLoader cl, final String clsName, final String methodName,
                                      String arg0, String arg1) {
        if (sHookedLiveC.get()) return true;
        try {
            XposedHelpers.findAndHookMethod(clsName, cl, methodName,
                arg0, arg1, boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        if (param.args == null || param.args.length < 3) return;
                        Object iVar = param.args[1];
                        if (iVar == null) return;
                        String liveVideoUrlTmp = safeStrField(iVar, "g");
                        if (liveVideoUrlTmp == null || liveVideoUrlTmp.isEmpty()) {
                            liveVideoUrlTmp = findUrlFieldByHint(iVar, true, null);
                        }
                        final String liveVideoUrl = liveVideoUrlTmp;
                        if (liveVideoUrl == null || liveVideoUrl.isEmpty()) return;

                        final String liveFileId = safeStrField(iVar, "f");
                        cacheLiveVideoUrl(liveFileId, liveVideoUrl);
                        final java.util.List<String> liveVideoCandidates = getRankedLiveVideoUrls(liveFileId, liveVideoUrl);

                        if (Boolean.TRUE.equals(BYPASS_LIVE_ASK.get())) return;

                        Object actObj = null;
                        try {
                            actObj = XposedHelpers.getObjectField(param.thisObject, "a");
                        } catch (Throwable ignored) {}
                        if (!(actObj instanceof android.app.Activity)) {
                            actObj = findFieldValueByType(param.thisObject, android.app.Activity.class);
                        }
                        if (!(actObj instanceof android.app.Activity)) return;
                        final android.app.Activity act = (android.app.Activity) actObj;
                        BatchSaveProgress.trackActivity(act);

                        final String imgFileId = safeStrField(iVar, "a");
                        String imgUrlTmp = safeStrField(iVar, "c");
                        if (imgUrlTmp == null || imgUrlTmp.isEmpty()) {
                            imgUrlTmp = findUrlFieldByHint(iVar, false, liveVideoUrl);
                        }
                        final String imgUrl = imgUrlTmp;
                        final String liveMode = UpdatePrompt.getLivePhotoMode(act);

                        if (UpdatePrompt.LIVE_MODE_VIDEO.equals(liveMode)) {
                            param.setResult(null);
                            startRawCdnVideoDownload(act, liveFileId, liveVideoCandidates, null, "实况视频");
                            return;
                        }
                        if (UpdatePrompt.LIVE_MODE_IMAGE.equals(liveMode)) {
                            param.setResult(null);
                            final String tok = extractCdnToken(imgFileId, imgUrl);
                            final BatchImagePicker.ImgItem coverItem = new BatchImagePicker.ImgItem(
                                1, imgFileId == null ? "" : imgFileId,
                                imgUrl == null ? "" : imgUrl,
                                imgUrl == null ? "" : imgUrl,
                                tok == null ? "" : tok, 0, 0,
                                java.util.Collections.<String>emptyList());
                            final String saveMode = UpdatePrompt.getSaveMode(act);
                            if (UpdatePrompt.SAVE_MODE_RAW.equals(saveMode)) {
                                downloadSingleRawImageItem(act, coverItem, "实况静态原图", "下载成功 静态原图");
                            } else if (UpdatePrompt.SAVE_MODE_COMPRESSED.equals(saveMode)) {
                                BatchImagePicker.downloadBatchNative(act, cl,
                                    java.util.Collections.singletonList(coverItem));
                            } else {
                                act.runOnUiThread(new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            showClarityChoiceDialog(
                                                act,
                                                "选择实况静态图保存方式",
                                                "当前实况导出格式为「仅存静态原图」：\nCDN下载原图：原始分辨率无压缩\n原生压缩JPG：小红书自带保存流程",
                                                new AskConsumer() {
                                                    @Override
                                                    public void accept(boolean useRaw) {
                                                        if (useRaw) {
                                                            downloadSingleRawImageItem(act, coverItem, "实况静态原图", "下载成功 静态原图");
                                                        } else {
                                                            BatchImagePicker.downloadBatchNative(act, cl,
                                                                java.util.Collections.singletonList(coverItem));
                                                        }
                                                    }
                                                },
                                                null);
                                        } catch (Throwable err) {
                                            XposedBridge.log("[xhs-savefix] live image ask dialog err: " + err);
                                            downloadSingleRawImageItem(act, coverItem, "实况静态原图", "下载成功 静态原图");
                                        }
                                    }
                                });
                            }
                            return;
                        }
                        if (UpdatePrompt.LIVE_MODE_BOTH.equals(liveMode)) {
                            param.setResult(null);
                            startSingleLiveBothDownload(act, imgFileId, imgUrl, liveFileId, liveVideoCandidates);
                            return;
                        }

                        final String mode = UpdatePrompt.getSaveMode(act);

                        if (UpdatePrompt.SAVE_MODE_ASK.equals(mode)) {
                            param.setResult(null);
                            final Object thisObj = param.thisObject;
                            final java.lang.reflect.Member method = param.method;
                            final Object[] origArgs = param.args.clone();

                            act.runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    final AskConsumer invokeMux = new AskConsumer() {
                                        @Override
                                        public void accept(boolean useRaw) {
                                            if (useRaw) {
                                                if (imgFileId != null && !imgFileId.isEmpty()) {
                                                    sPendingLiveCoverRaw.put(imgFileId, Boolean.TRUE);
                                                }
                                                if (imgUrl != null && !imgUrl.isEmpty()) {
                                                    sPendingLiveCoverRaw.put(imgUrl, Boolean.TRUE);
                                                }
                                            }
                                            BYPASS_LIVE_ASK.set(Boolean.TRUE);
                                            LIVE_UNWATERMARKED_VIDEO_URL.set(liveVideoCandidates.isEmpty() ? liveVideoUrl : liveVideoCandidates.get(0));
                                            LIVE_COVER_USE_RAW.set(Boolean.valueOf(useRaw));
                                            try {
                                                XposedBridge.invokeOriginalMethod(method, thisObj, origArgs);
                                            } catch (Throwable t) {
                                                XposedBridge.log("[xhs-savefix] live-photo invoke err: " + t);
                                            } finally {
                                                BYPASS_LIVE_ASK.remove();
                                                LIVE_UNWATERMARKED_VIDEO_URL.remove();
                                                LIVE_COVER_USE_RAW.remove();
                                            }
                                        }
                                    };
                                    try {
                                        final String tok = extractCdnToken(imgFileId, imgUrl);
                                        final BatchImagePicker.ImgItem coverItem =
                                            ((imgUrl != null && !imgUrl.isEmpty()) || (tok != null && !tok.isEmpty()))
                                                ? new BatchImagePicker.ImgItem(
                                                    1, imgFileId == null ? "" : imgFileId,
                                                    imgUrl == null ? "" : imgUrl,
                                                    imgUrl == null ? "" : imgUrl,
                                                    tok == null ? "" : tok, 0, 0,
                                                    java.util.Collections.<String>emptyList())
                                                : null;
                                        String curLiveLabel = UpdatePrompt.liveModeShortLabel(act);
                                        showClarityChoiceDialog(
                                            act,
                                            "选择实况照片保存方式",
                                            "CDN下载原图：无压缩封面原图 + 无水印实况视频\n原生压缩JPG：小红书自带压缩封面保存流程",
                                            "CDN下载原图",
                                            "原生压缩JPG",
                                            invokeMux,
                                            null,
                                            -1L,
                                            "实况导出格式：" + curLiveLabel + " ▾",
                                            new Runnable() {
                                                @Override
                                                public void run() {
                                                    UpdatePrompt.showLiveModePickerDialog(act, null, new Runnable() {
                                                        @Override
                                                        public void run() {
                                                            String chosen = UpdatePrompt.getLivePhotoMode(act);
                                                            if (UpdatePrompt.LIVE_MODE_VIDEO.equals(chosen)) {
                                                                startRawCdnVideoDownload(act, liveFileId,
                                                                    liveVideoCandidates, null, "实况视频");
                                                            } else if (UpdatePrompt.LIVE_MODE_IMAGE.equals(chosen)) {
                                                                if (coverItem != null) {
                                                                    downloadSingleRawImageItem(act, coverItem,
                                                                        "实况静态原图", "下载成功 静态原图");
                                                                }
                                                            } else if (UpdatePrompt.LIVE_MODE_BOTH.equals(chosen)) {
                                                                startSingleLiveBothDownload(act, imgFileId, imgUrl,
                                                                    liveFileId, liveVideoCandidates);
                                                            } else {
                                                                invokeMux.accept(true);
                                                            }
                                                        }
                                                    });
                                                }
                                            });
                                    } catch (Throwable e) {
                                        XposedBridge.log("[xhs-savefix] live-photo ask dialog err: " + e + ", fallback mux");
                                        invokeMux.accept(true);
                                    }
                                }
                            });
                            return;
                        }

                        boolean useRaw = UpdatePrompt.SAVE_MODE_RAW.equals(mode);
                        if (useRaw) {
                            if (imgFileId != null && !imgFileId.isEmpty()) {
                                sPendingLiveCoverRaw.put(imgFileId, Boolean.TRUE);
                            }
                            if (imgUrl != null && !imgUrl.isEmpty()) {
                                sPendingLiveCoverRaw.put(imgUrl, Boolean.TRUE);
                            }
                        }
                        LIVE_UNWATERMARKED_VIDEO_URL.set(
                            liveVideoCandidates.isEmpty() ? liveVideoUrl : liveVideoCandidates.get(0));
                        LIVE_COVER_USE_RAW.set(Boolean.valueOf(useRaw));
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!Boolean.TRUE.equals(BYPASS_LIVE_ASK.get())) {
                            LIVE_UNWATERMARKED_VIDEO_URL.remove();
                            LIVE_COVER_USE_RAW.remove();
                        }
                    }
                });
            sHookedLiveC.set(true);
            XposedBridge.log("[xhs-savefix] hooked " + clsName + "." + methodName + " (live-photo clarity dialog)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + clsName + "." + methodName + " failed (non-fatal): " + t);
            return false;
        }
    }

    private static void startSingleLiveBothDownload(final android.app.Activity act,
                                                    final String imgFileId, final String imgUrl,
                                                    final String liveFileId,
                                                    final java.util.List<String> liveVideoUrls) {
        final android.content.Context appCtx = act.getApplicationContext() != null
            ? act.getApplicationContext() : act;
        final String tok = extractCdnToken(imgFileId, imgUrl);
        final BatchSaveProgress.Session prog = BatchSaveProgress.startSingle(act, "实况图+视频");
        final BatchSaveProgress.ProgressListener listener = new BatchSaveProgress.ProgressListener() {
            @Override
            public void onProgress(long downloadedBytes, long totalBytes) {
                prog.updateBytes(downloadedBytes, totalBytes);
            }
        };
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean skipDup = UpdatePrompt.isSkipDuplicateEnabled(appCtx);
                int imgRes = 0;
                int vidRes = 0;
                android.net.Uri[] outUri = new android.net.Uri[1];
                String[] outMime = new String[1];
                try {
                    imgRes = downloadAndSaveRawCdnCheckDup(
                        appCtx, tok, imgUrl, listener, skipDup, outUri, outMime);
                } catch (Throwable e) {
                    XposedBridge.log("[xhs-savefix] live both img err: " + e);
                }
                try {
                    android.net.Uri[] vidUri = new android.net.Uri[1];
                    long[] vidSize = new long[1];
                    vidRes = downloadAndSaveRawCdnVideoCheckDup(
                        appCtx, liveFileId, liveVideoUrls,
                        listener, skipDup, vidUri, vidSize);
                    if (outUri[0] == null && vidUri[0] != null) {
                        outUri[0] = vidUri[0];
                        outMime[0] = "video/mp4";
                    }
                } catch (Throwable e) {
                    XposedBridge.log("[xhs-savefix] live both vid err: " + e);
                }
                if (outUri[0] != null) prog.setSavedMedia(outUri[0], outMime[0]);
                if (imgRes == 2 && vidRes == 2) {
                    prog.finishSingle(true, "下载成功\n已跳过下载相册已有图片和视频");
                } else if (imgRes > 0 && vidRes > 0) {
                    prog.finishSingle(true, "下载成功 原图 + 视频");
                } else if (imgRes > 0) {
                    prog.finishSingle(true, "下载成功 原图（视频失败）");
                } else if (vidRes > 0) {
                    prog.finishSingle(true, "下载成功 视频（原图失败）");
                } else {
                    prog.finishSingle(false, "下载失败\n请检查网络或权限后重试");
                }
            }
        }, "xhs-savefix-live-both");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable err) {
            XposedBridge.log("[xhs-savefix] start live-both thread failed: " + err);
            prog.finishSingle(false, "下载失败\n系统资源不足，请重试");
        }
    }

    static void runWithBypassRawCdn(Runnable r) {
        BYPASS_RAW_CDN.set(Boolean.TRUE);
        try {
            r.run();
        } finally {
            BYPASS_RAW_CDN.remove();
        }
    }

    private static final int MAX_DUP_SCAN = 20;
    private static final int DUP_PREFIX_LEN = 4096;
    private static final int DUP_IO_BUF_SIZE = 65536;
    private static final java.util.regex.Pattern P_SAFE_ID =
        java.util.regex.Pattern.compile("[^A-Za-z0-9._-]");
    private static final java.util.regex.Pattern P_TRAIL_PUNCT =
        java.util.regex.Pattern.compile("[！。!.]+$");

    private static byte[] sha256Bytes(byte[] data) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        return md.digest(data);
    }

    private static boolean hasPrefixMatch(java.io.InputStream is, byte[] target, int checkLen) throws Exception {
        byte[] buf = new byte[Math.min(DUP_IO_BUF_SIZE, checkLen)];
        int offset = 0;
        while (offset < checkLen) {
            int want = Math.min(buf.length, checkLen - offset);
            int n = is.read(buf, 0, want);
            if (n <= 0) return false;
            for (int i = 0; i < n; i++) {
                if (buf[i] != target[offset + i]) return false;
            }
            offset += n;
        }
        return true;
    }

    private static String makeSafeTokenId(String token) {
        if (token == null || token.isEmpty()) return "";
        String safe = P_SAFE_ID.matcher(token).replaceAll("_");
        if (safe.length() > 70) {
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            try {
                crc.update(token.getBytes("UTF-8"));
            } catch (Throwable ignored) {}
            safe = safe.substring(0, 61) + "_"
                + String.format(java.util.Locale.US, "%08x", Long.valueOf(crc.getValue()));
        }
        return safe;
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * 快速预检：复用单次 GET 请求的前 4KB 字节与 MediaStore 中已保存的同名 XHS_RAW_* 文件比对，
     * 命中则立即中止后续下载（节省 99%+ 流量）。任意异常均安全降级返回 false。
     */
    private static boolean hasSaveFixDuplicateByTokenAndPrefix(android.content.Context ctx,
                                                               String safeId, long contentLen,
                                                               byte[] prefix, int prefixLen) {
        if (ctx == null || safeId == null || safeId.isEmpty()
                || contentLen <= 0 || prefix == null || prefixLen <= 0) {
            return false;
        }
        android.database.Cursor cursor = null;
        try {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            android.net.Uri collection = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            String[] projection = new String[]{android.provider.MediaStore.MediaColumns._ID};
            String selection = android.os.Build.VERSION.SDK_INT >= 29
                ? (android.provider.MediaStore.MediaColumns.SIZE + "=? AND "
                    + android.provider.MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\' AND "
                    + android.provider.MediaStore.MediaColumns.IS_PENDING + "=0")
                : (android.provider.MediaStore.MediaColumns.SIZE + "=? AND "
                    + android.provider.MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\'");
            String[] selectionArgs = new String[]{
                String.valueOf(contentLen),
                "XHS\\_RAW\\_%\\_" + escapeLike(safeId) + ".%"
            };
            String sortOrder = android.provider.MediaStore.MediaColumns.DATE_ADDED + " DESC";
            cursor = resolver.query(collection, projection, selection, selectionArgs, sortOrder);
            if (cursor == null) return false;
            int idCol = cursor.getColumnIndex(android.provider.MediaStore.MediaColumns._ID);
            int scanned = 0;
            int rowCount = 0;
            while (idCol >= 0 && scanned < MAX_DUP_SCAN && rowCount < 100 && cursor.moveToNext()) {
                rowCount++;
                long id = cursor.getLong(idCol);
                android.net.Uri itemUri = android.content.ContentUris.withAppendedId(collection, id);
                java.io.InputStream is = null;
                try {
                    is = resolver.openInputStream(itemUri);
                    if (is == null) continue;
                    scanned++;
                    if (hasPrefixMatch(is, prefix, prefixLen)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (is != null) {
                        try { is.close(); } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static boolean streamMatchesTarget(java.io.InputStream is, byte[] targetBytes,
                                               byte[][] targetHashHolder, byte[] buf,
                                               java.security.MessageDigest md) throws Exception {
        int firstLen = is.read(buf);
        if (firstLen <= 0) return false;
        int cmpLen = Math.min(Math.min(DUP_PREFIX_LEN, targetBytes.length), firstLen);
        for (int i = 0; i < cmpLen; i++) {
            if (buf[i] != targetBytes[i]) {
                return false;
            }
        }
        if (targetHashHolder[0] == null) {
            targetHashHolder[0] = sha256Bytes(targetBytes);
        }
        md.reset();
        md.update(buf, 0, firstLen);
        int n;
        while ((n = is.read(buf)) > 0) {
            md.update(buf, 0, n);
        }
        return java.security.MessageDigest.isEqual(targetHashHolder[0], md.digest());
    }

    static boolean hasDuplicateImageInGallery(android.content.Context ctx, byte[] targetBytes) {
        return hasDuplicateImageInGallery(ctx, targetBytes, null);
    }

    /**
     * 检查系统相册中是否已存在字节级完全相同的图片（先按 SIZE 过滤 + DATE_ADDED DESC，
     * 前 4KB 快速否决，再复用或惰性计算 SHA-256，64KB 缓冲流式读取）。
     * 未授权相册、部分授权或任意查询异常均安全降级返回 false，不阻塞正常保存。
     */
    static boolean hasDuplicateImageInGallery(android.content.Context ctx, byte[] targetBytes,
                                              byte[] precomputedHash) {
        if (ctx == null || targetBytes == null || targetBytes.length == 0) return false;
        final long targetSize = targetBytes.length;
        final byte[][] targetHashHolder = new byte[][]{precomputedHash};

        // 1) MediaStore 精确按文件大小筛选（API 29+ 排除 IS_PENDING=1 的写入中文件）
        android.database.Cursor cursor = null;
        try {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            android.net.Uri collection = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            String[] projection = new String[]{android.provider.MediaStore.MediaColumns._ID};
            String selection = android.os.Build.VERSION.SDK_INT >= 29
                ? (android.provider.MediaStore.MediaColumns.SIZE + "=? AND "
                    + android.provider.MediaStore.MediaColumns.IS_PENDING + "=0")
                : (android.provider.MediaStore.MediaColumns.SIZE + "=?");
            String[] selectionArgs = new String[]{String.valueOf(targetSize)};
            String sortOrder = android.provider.MediaStore.MediaColumns.DATE_ADDED + " DESC";
            cursor = resolver.query(collection, projection, selection, selectionArgs, sortOrder);
            if (cursor != null) {
                int idCol = cursor.getColumnIndex(android.provider.MediaStore.MediaColumns._ID);
                int scanned = 0;
                int rowCount = 0;
                byte[] reusableBuf = new byte[DUP_IO_BUF_SIZE];
                java.security.MessageDigest reusableMd = java.security.MessageDigest.getInstance("SHA-256");
                while (idCol >= 0 && scanned < MAX_DUP_SCAN && rowCount < 100 && cursor.moveToNext()) {
                    rowCount++;
                    long id = cursor.getLong(idCol);
                    android.net.Uri itemUri = android.content.ContentUris.withAppendedId(collection, id);
                    java.io.InputStream is = null;
                    try {
                        is = resolver.openInputStream(itemUri);
                        if (is == null) continue;
                        scanned++;
                        if (streamMatchesTarget(is, targetBytes, targetHashHolder, reusableBuf, reusableMd)) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                        // 无权限/部分授权/文件已移除时跳过该候选
                    } finally {
                        if (is != null) {
                            try { is.close(); } catch (Throwable ignored) {}
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
            // 未授权相册或 SecurityException，安全放行
        } finally {
            if (cursor != null) {
                try { cursor.close(); } catch (Throwable ignored) {}
            }
        }

        // 2) 旧版 Android（API < 29）兜底扫描 DCIM 目录中尚未被 MediaStore 索引的文件
        if (android.os.Build.VERSION.SDK_INT < 29) {
            try {
                File dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DCIM);
                if (dir != null && dir.isDirectory()) {
                    File[] files = dir.listFiles();
                    if (files != null) {
                        int scanned = 0;
                        byte[] reusableBuf = new byte[DUP_IO_BUF_SIZE];
                        java.security.MessageDigest reusableMd = java.security.MessageDigest.getInstance("SHA-256");
                        for (int i = 0; i < files.length && scanned < MAX_DUP_SCAN; i++) {
                            File f = files[i];
                            if (f == null || !f.isFile() || f.length() != targetSize) continue;
                            scanned++;
                            java.io.FileInputStream fis = null;
                            try {
                                fis = new java.io.FileInputStream(f);
                                if (streamMatchesTarget(fis, targetBytes, targetHashHolder, reusableBuf, reusableMd)) {
                                    return true;
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                if (fis != null) {
                                    try { fis.close(); } catch (Throwable ignored) {}
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    static String downloadAndSaveRawCdn(android.content.Context ctx, String token) throws Exception {
        return downloadAndSaveRawCdn(ctx, token, null);
    }

    static String downloadAndSaveRawCdn(android.content.Context ctx, String token,
                                        BatchSaveProgress.ProgressListener listener) throws Exception {
        byte[][] outBytes = new byte[1][];
        String[] outMeta = new String[2];
        downloadRawCdnImage(token, outBytes, outMeta, listener);
        byte[] bytes = outBytes[0];
        String contentType = outMeta[0];
        String usedUrl = outMeta[1];
        String[] fmt = detectImageFormat(bytes, contentType);
        String ext = fmt[0];
        String mime = fmt[1];
        String safeId = makeSafeTokenId(token);
        String displayName = "XHS_RAW_" + System.currentTimeMillis() + "_" + safeId + ext;
        saveBytesToGallery(ctx, bytes, displayName, mime);
        XposedBridge.log("[xhs-savefix] batch raw-cdn saved: " + displayName
            + " (" + mime + ", " + bytes.length + "B) from " + usedUrl);
        return displayName;
    }

    /** 返回 1=已保存，2=相册已存在相同图片故跳过。 */
    static int downloadAndSaveRawCdnCheckDup(android.content.Context ctx, String token,
                                             BatchSaveProgress.ProgressListener listener,
                                             boolean skipDuplicate) throws Exception {
        return downloadAndSaveRawCdnCheckDup(ctx, token, listener, skipDuplicate, null, null);
    }

    static int downloadAndSaveRawCdnCheckDup(android.content.Context ctx, String token,
                                             BatchSaveProgress.ProgressListener listener,
                                             boolean skipDuplicate,
                                             android.net.Uri[] outUri, String[] outMime) throws Exception {
        return downloadAndSaveRawCdnCheckDup(ctx, token, null, listener, skipDuplicate, outUri, outMime);
    }

    static int downloadAndSaveRawCdnCheckDup(android.content.Context ctx, String token,
                                             String fallbackDirectUrl,
                                             BatchSaveProgress.ProgressListener listener,
                                             boolean skipDuplicate,
                                             android.net.Uri[] outUri, String[] outMime) throws Exception {
        return downloadAndSaveRawCdnCheckDup(ctx, token, fallbackDirectUrl, listener,
            skipDuplicate, outUri, outMime, null);
    }

    static int downloadAndSaveRawCdnCheckDup(android.content.Context ctx, String token,
                                             String fallbackDirectUrl,
                                             BatchSaveProgress.ProgressListener listener,
                                             boolean skipDuplicate,
                                             android.net.Uri[] outUri, String[] outMime,
                                             long[] outSize) throws Exception {
        String idSeed = (token != null && !token.isEmpty()) ? token : fallbackDirectUrl;
        String safeId = makeSafeTokenId(idSeed);
        byte[][] outBytes = new byte[1][];
        String[] outMeta = new String[2];
        byte[][] outSha256 = skipDuplicate ? new byte[1][] : null;
        downloadRawCdnImage(token, fallbackDirectUrl, outBytes, outMeta, listener,
            skipDuplicate ? ctx : null, skipDuplicate ? safeId : null, outSha256);
        String contentType = outMeta[0];
        String usedUrl = outMeta[1];
        if (skipDuplicate && "DUP_FAST".equals(contentType)) {
            XposedBridge.log("[xhs-savefix] batch raw-cdn fast-skipped duplicate (4KB): " + safeId
                + " from " + usedUrl);
            return 2;
        }
        byte[] bytes = outBytes[0];
        String[] fmt = detectImageFormat(bytes, contentType);
        String ext = fmt[0];
        String mime = fmt[1];
        String displayName = "XHS_RAW_" + System.currentTimeMillis() + "_" + safeId + ext;
        if (skipDuplicate && hasDuplicateImageInGallery(ctx, bytes, outSha256 != null ? outSha256[0] : null)) {
            XposedBridge.log("[xhs-savefix] batch raw-cdn skipped duplicate: " + displayName
                + " (" + bytes.length + "B)");
            return 2;
        }
        android.net.Uri savedUri = saveBytesToGallery(ctx, bytes, displayName, mime);
        if (outUri != null && outUri.length > 0) outUri[0] = savedUri;
        if (outMime != null && outMime.length > 0) outMime[0] = mime;
        if (outSize != null && outSize.length > 0) outSize[0] = bytes.length;
        XposedBridge.log("[xhs-savefix] batch raw-cdn saved: " + displayName
            + " (" + mime + ", " + bytes.length + "B) from " + usedUrl);
        return 1;
    }

    static String extractCdnToken(String fileId, String imageUrl) {
        if (fileId != null) {
            String f = fileId.trim();
            while (f.startsWith("/")) f = f.substring(1);
            if (!f.isEmpty() && !f.contains("://") && f.indexOf(' ') < 0 && f.indexOf('\t') < 0) {
                int q = f.indexOf('?');
                if (q >= 0) f = f.substring(0, q);
                int ex = f.indexOf('!');
                if (ex >= 0) f = f.substring(0, ex);
                if (!f.isEmpty()) return f;
            }
        }
        if (imageUrl != null) {
            String u = imageUrl.trim();
            int scheme = u.indexOf("://");
            if (scheme >= 0) {
                int q = u.indexOf('?');
                if (q >= 0) u = u.substring(0, q);
                int ex = u.indexOf('!');
                if (ex >= 0) u = u.substring(0, ex);
                int slash = u.indexOf('/', scheme + 3);
                if (slash >= 0) {
                    String path = u.substring(slash + 1);
                    int npp = path.indexOf("notes_pre_post/");
                    if (npp >= 0) return path.substring(npp);
                    int sp = path.indexOf("spectrum/");
                    if (sp >= 0) return path.substring(sp);
                    while (path.startsWith("/")) path = path.substring(1);
                    if (!path.isEmpty()) return path;
                }
            }
        }
        return null;
    }

    static void downloadRawCdnImage(String token, byte[][] outBytes, String[] outMeta) throws Exception {
        downloadRawCdnImage(token, outBytes, outMeta, null, null, null, null);
    }

    static void downloadRawCdnImage(String token, byte[][] outBytes, String[] outMeta,
                                    BatchSaveProgress.ProgressListener listener) throws Exception {
        downloadRawCdnImage(token, outBytes, outMeta, listener, null, null, null);
    }

    private static boolean isAllowedXhsMediaUrl(String url) {
        if (url == null) return false;
        String s = url.trim();
        if (!s.startsWith("http://") && !s.startsWith("https://")) return false;
        String host;
        try {
            host = new java.net.URI(s).getHost();
        } catch (Throwable t) {
            return false;
        }
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase(java.util.Locale.US);
        return h.equals("xhscdn.com") || h.endsWith(".xhscdn.com")
            || h.equals("xiaohongshu.com") || h.endsWith(".xiaohongshu.com");
    }

    private static String stripCdnResizeSuffix(String url) {
        if (url == null) return null;
        String s = url.trim();
        int iv = s.indexOf("?imageView2/");
        if (iv > 0) {
            s = s.substring(0, iv);
        } else {
            int iv2 = s.indexOf("&imageView2/");
            if (iv2 > 0) s = s.substring(0, iv2);
        }
        int scheme = s.indexOf("://");
        int pathStart = scheme >= 0 ? s.indexOf('/', scheme + 3) : -1;
        int q = s.indexOf('?');
        int end = q >= 0 ? q : s.length();
        int ex = s.indexOf('!', pathStart >= 0 ? pathStart : 0);
        if (ex > 0 && ex < end) {
            s = s.substring(0, ex) + (q >= 0 ? s.substring(q) : "");
        }
        return s;
    }

    static void downloadRawCdnImage(String token, byte[][] outBytes, String[] outMeta,
                                    BatchSaveProgress.ProgressListener listener,
                                    android.content.Context dupCtx, String safeIdForDup,
                                    byte[][] outSha256) throws Exception {
        downloadRawCdnImage(token, null, outBytes, outMeta, listener, dupCtx, safeIdForDup, outSha256);
    }

    static void downloadRawCdnImage(String token, String fallbackDirectUrl,
                                    byte[][] outBytes, String[] outMeta,
                                    BatchSaveProgress.ProgressListener listener,
                                    android.content.Context dupCtx, String safeIdForDup,
                                    byte[][] outSha256) throws Exception {
        java.util.Set<String> candSet = new java.util.LinkedHashSet<>();
        if (token != null && !token.isEmpty()) {
            candSet.add("https://sns-img-bd.xhscdn.com/" + token);
            candSet.add("https://ci.xiaohongshu.com/" + token);
        }
        if (fallbackDirectUrl != null && isAllowedXhsMediaUrl(fallbackDirectUrl)) {
            String stripped = stripCdnResizeSuffix(fallbackDirectUrl);
            if (stripped != null && isAllowedXhsMediaUrl(stripped)) {
                candSet.add(stripped);
            }
            candSet.add(fallbackDirectUrl.trim());
        }
        if (candSet.isEmpty()) {
            throw new java.io.IOException("no valid CDN image URL");
        }
        String[] candidates = candSet.toArray(new String[0]);
        Exception lastErr = null;
        for (String urlStr : candidates) {
            java.net.HttpURLConnection conn = null;
            java.io.InputStream is = null;
            boolean abortConn = true;
            try {
                conn = LivePhotoMuxer.openConnectionWithRedirect(urlStr, 8000, 15000);
                int code = conn.getResponseCode();
                if (code != 200) {
                    lastErr = new java.io.IOException("HTTP " + code + " for " + urlStr);
                    continue;
                }
                long contentLen = android.os.Build.VERSION.SDK_INT >= 24
                    ? conn.getContentLengthLong() : conn.getContentLength();
                if (contentLen > MAX_RAW_IMAGE_BYTES) {
                    throw new java.io.IOException("image too large (>" + MAX_RAW_IMAGE_BYTES + "B)");
                }
                String ct = conn.getContentType();
                is = conn.getInputStream();
                byte[] buf = new byte[65536];
                int total = 0;
                if (listener != null) listener.onProgress(0L, contentLen);

                // 可选 4KB 前缀快速去重预检：复用当前 GET 连接，命中立即中止后续下载
                byte[] initBuf = null;
                int initLen = 0;
                if (dupCtx != null && safeIdForDup != null && contentLen > 0L) {
                    int want = (int) Math.min(DUP_PREFIX_LEN, contentLen);
                    initBuf = new byte[want];
                    while (initLen < want) {
                        int r = is.read(initBuf, initLen, want - initLen);
                        if (r <= 0) break;
                        initLen += r;
                    }
                    total = initLen;
                    if (initLen < want) {
                        throw new java.io.IOException("truncated image (" + initLen + "/" + contentLen + "B)");
                    }
                    if (hasSaveFixDuplicateByTokenAndPrefix(dupCtx, safeIdForDup, contentLen, initBuf, initLen)) {
                        outBytes[0] = null;
                        outMeta[0] = "DUP_FAST";
                        outMeta[1] = urlStr;
                        return;
                    }
                }

                java.security.MessageDigest md = null;
                if (outSha256 != null) {
                    try {
                        md = java.security.MessageDigest.getInstance("SHA-256");
                    } catch (Throwable ignored) {}
                }
                byte[] data;
                if (contentLen > 0L && contentLen <= MAX_RAW_IMAGE_BYTES) {
                    int exactLen = (int) contentLen;
                    byte[] exact = new byte[exactLen];
                    if (initLen > 0) {
                        System.arraycopy(initBuf, 0, exact, 0, Math.min(initLen, exactLen));
                        if (md != null) md.update(exact, 0, Math.min(initLen, exactLen));
                        if (listener != null) listener.onProgress(total, contentLen);
                    }
                    int off = Math.min(initLen, exactLen);
                    while (off < exactLen) {
                        int r = is.read(exact, off, exactLen - off);
                        if (r <= 0) break;
                        if (md != null) md.update(exact, off, r);
                        off += r;
                        total = off;
                        if (listener != null) listener.onProgress(total, contentLen);
                    }
                    int extra = (off == exactLen) ? is.read() : -1;
                    if (extra < 0) {
                        if (off == exactLen) {
                            data = exact;
                        } else {
                            throw new java.io.IOException("truncated image (" + off + "/" + exactLen + "B)");
                        }
                    } else {
                        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(exactLen + 65536);
                        bo.write(exact, 0, off);
                        bo.write(extra);
                        if (md != null) md.update((byte) extra);
                        total = off + 1;
                        int n;
                        while ((n = is.read(buf)) > 0) {
                            total += n;
                            if (total > MAX_RAW_IMAGE_BYTES) {
                                throw new java.io.IOException("image too large (>50MB)");
                            }
                            bo.write(buf, 0, n);
                            if (md != null) md.update(buf, 0, n);
                            if (listener != null) listener.onProgress(total, contentLen);
                        }
                        data = bo.toByteArray();
                    }
                } else {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream(65536);
                    if (initLen > 0) {
                        bo.write(initBuf, 0, initLen);
                        if (md != null) md.update(initBuf, 0, initLen);
                        if (listener != null) listener.onProgress(total, contentLen);
                    }
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_RAW_IMAGE_BYTES) {
                            throw new java.io.IOException("image too large (>50MB)");
                        }
                        bo.write(buf, 0, n);
                        if (md != null) md.update(buf, 0, n);
                        if (listener != null) listener.onProgress(total, contentLen);
                    }
                    data = bo.toByteArray();
                }
                is.close();
                is = null;
                abortConn = false;
                if (data.length < 64) {
                    lastErr = new java.io.IOException("image too small (" + data.length + "B)");
                    continue;
                }
                outBytes[0] = data;
                outMeta[0] = ct == null ? "" : ct;
                outMeta[1] = urlStr;
                if (outSha256 != null && md != null) {
                    outSha256[0] = md.digest();
                }
                return;
            } catch (Exception e) {
                lastErr = e;
                if (e.getMessage() != null && e.getMessage().startsWith("image too large")) {
                    break;
                }
            } finally {
                if (is != null) {
                    try { is.close(); } catch (Throwable ignored) {}
                }
                if (abortConn && conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
        throw lastErr != null ? lastErr : new java.io.IOException("all CDN candidates failed");
    }

    static String[] detectImageFormat(byte[] b, String contentType) {
        if (b.length >= 12) {
            if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) {
                return new String[]{".jpg", "image/jpeg"};
            }
            if ((b[0] & 0xFF) == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47) {
                return new String[]{".png", "image/png"};
            }
            if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                    && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
                return new String[]{".webp", "image/webp"};
            }
            if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F' && b[3] == '8'
                    && (b[4] == '7' || b[4] == '9') && b[5] == 'a') {
                return new String[]{".gif", "image/gif"};
            }
            if (b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
                String brand = new String(b, 8, 4, StandardCharsets.US_ASCII).toLowerCase();
                if (brand.equals("heic") || brand.equals("heix") || brand.equals("hevc")
                        || brand.equals("mif1") || brand.equals("msf1")) {
                    return new String[]{".heic", "image/heic"};
                }
                if (brand.equals("avif") || brand.equals("avis")) {
                    return new String[]{".avif", "image/avif"};
                }
            }
        }
        String ct = contentType == null ? "" : contentType.toLowerCase();
        if (ct.contains("png")) return new String[]{".png", "image/png"};
        if (ct.contains("webp")) return new String[]{".webp", "image/webp"};
        if (ct.contains("heic") || ct.contains("heif")) return new String[]{".heic", "image/heic"};
        if (ct.contains("avif")) return new String[]{".avif", "image/avif"};
        if (ct.contains("gif")) return new String[]{".gif", "image/gif"};
        return new String[]{".jpg", "image/jpeg"};
    }

    static android.net.Uri saveBytesToGallery(android.content.Context ctx, byte[] bytes, String displayName, String mime) throws Exception {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName);
            values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DCIM);
            values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
            boolean isVideo = mime != null && mime.toLowerCase(java.util.Locale.ROOT).startsWith("video/");
            android.net.Uri collection = isVideo
                ? android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            android.net.Uri uri = resolver.insert(collection, values);
            if (uri == null) throw new java.io.IOException("MediaStore insert returned null");
            java.io.OutputStream os = null;
            try {
                os = resolver.openOutputStream(uri);
                if (os == null) throw new java.io.IOException("openOutputStream returned null");
                os.write(bytes);
                os.flush();
                os.close();
                os = null;
                values.clear();
                values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(uri, values, null, null);
                return uri;
            } catch (Throwable e) {
                if (os != null) {
                    try { os.close(); } catch (Throwable ignored) {}
                    os = null;
                }
                try { resolver.delete(uri, null, null); } catch (Throwable ignored) {}
                if (e instanceof Exception) throw (Exception) e;
                throw new java.io.IOException(e);
            } finally {
                if (os != null) {
                    try { os.close(); } catch (Throwable ignored) {}
                }
            }
        } else {
            File dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DCIM);
            if (!dir.exists()) dir.mkdirs();
            File dst = new File(dir, displayName);
            FileOutputStream fos = null;
            boolean writtenOk = false;
            try {
                fos = new FileOutputStream(dst);
                fos.write(bytes);
                fos.flush();
                writtenOk = true;
            } finally {
                if (fos != null) {
                    try { fos.close(); } catch (Throwable ignored) {}
                }
                if (!writtenOk) {
                    LivePhotoMuxer.safeDelete(dst);
                }
            }
            android.net.Uri uri = android.net.Uri.fromFile(dst);
            try {
                android.media.MediaScannerConnection.scanFile(
                    ctx, new String[]{dst.getAbsolutePath()}, null, null);
            } catch (Throwable ignored) {}
            return uri;
        }
    }

    static void deleteGalleryUri(android.content.Context ctx, android.net.Uri uri) {
        if (ctx == null || uri == null) return;
        try {
            if ("file".equals(uri.getScheme())) {
                String p = uri.getPath();
                if (p != null) {
                    File f = new File(p);
                    if (f.exists()) f.delete();
                }
            } else {
                ctx.getContentResolver().delete(uri, null, null);
            }
        } catch (Throwable ignored) {}
    }

    // ---------- 1.8 长按「保存图片」按钮弹出缩略图批量保存选择器 ----------

    private static volatile java.lang.ref.WeakReference<Object> sCurrentNoteFeed = null;
    private static volatile java.lang.ref.WeakReference<android.app.Dialog> sLastPanelDialog = null;
    private static final int TAG_BATCH_HOOKED = 0x7ACC0021;

    private static Object getCurrentNoteFeed() {
        java.lang.ref.WeakReference<Object> ref = sCurrentNoteFeed;
        return ref == null ? null : ref.get();
    }

    private static void dismissLastPanelDialog() {
        try {
            java.lang.ref.WeakReference<android.app.Dialog> ref = sLastPanelDialog;
            if (ref == null) return;
            android.app.Dialog d = ref.get();
            if (d != null && d.isShowing() && !(d instanceof android.app.AlertDialog)) {
                d.dismiss();
            }
            sLastPanelDialog = null;
        } catch (Throwable ignored) {}
    }

    private static String safeStrField(Object obj, String name) {
        if (obj == null) return null;
        try {
            Object v = XposedHelpers.getObjectField(obj, name);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>... params) {
        if (cls == null || name == null || name.isEmpty()) return null;
        Class<?> c = cls;
        for (int depth = 0; depth < 6 && c != null && c != Object.class; depth++) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static Object findFieldValueByType(Object obj, Class<?> targetType) {
        if (obj == null || targetType == null) return null;
        Class<?> c = obj.getClass();
        for (int depth = 0; depth < 3 && c != null && c != Object.class; depth++) {
            try {
                java.lang.reflect.Field[] fs = c.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    if (java.lang.reflect.Modifier.isStatic(fs[i].getModifiers())) continue;
                    if (!targetType.isAssignableFrom(fs[i].getType())) continue;
                    fs[i].setAccessible(true);
                    Object v = fs[i].get(obj);
                    if (v != null && targetType.isInstance(v)) return v;
                }
            } catch (Throwable ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static String findUrlGetterResult(Object obj) {
        if (obj == null) return null;
        Method[] ms;
        try {
            ms = obj.getClass().getDeclaredMethods();
        } catch (Throwable ignored) {
            return null;
        }
        for (int i = 0; i < ms.length; i++) {
            try {
                Method m = ms[i];
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                if (m.getParameterTypes().length != 0 || m.getReturnType() != String.class) continue;
                m.setAccessible(true);
                Object v = m.invoke(obj);
                if (v instanceof String) {
                    String s = ((String) v).trim();
                    if (s.startsWith("http://") || s.startsWith("https://")) return s;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static String findUrlFieldByHint(Object obj, boolean wantVideo, String exclude) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        for (int depth = 0; depth < 2 && c != null && c != Object.class; depth++) {
            try {
                java.lang.reflect.Field[] fs = c.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    if (java.lang.reflect.Modifier.isStatic(fs[i].getModifiers())) continue;
                    if (fs[i].getType() != String.class) continue;
                    fs[i].setAccessible(true);
                    Object v = fs[i].get(obj);
                    if (!(v instanceof String)) continue;
                    String s = ((String) v).trim();
                    if (!s.startsWith("http://") && !s.startsWith("https://")) continue;
                    if (exclude != null && exclude.equals(s)) continue;
                    String low = s.toLowerCase(java.util.Locale.US);
                    boolean looksImage = low.contains("sns-img") || low.contains("sns-webpic") || low.contains("/spectrum/");
                    boolean looksVideo = !looksImage && (low.contains(".mp4") || low.contains("sns-video"));
                    if (wantVideo ? looksVideo : !looksVideo) return s;
                }
            } catch (Throwable ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static boolean isShareSaveImageItem(String type, String label) {
        if (type != null) {
            String tl = type.toLowerCase();
            if (tl.equals("download_all_image_new")) return true;
            if ((tl.contains("download_image") || tl.contains("save_image"))
                    && !tl.contains("video") && !tl.contains("qr")
                    && !tl.contains("poster") && !tl.contains("draft")) {
                return true;
            }
        }
        if (label != null) {
            if ((label.contains("保存图片") || label.contains("保存全部") || label.contains("保存到相册"))
                    && !label.contains("视频") && !label.contains("二维码") && !label.contains("海报")) {
                return true;
            }
        }
        return false;
    }

    private static void attachBatchLongPress(final android.view.View root, final Object noteFeedRef,
                                             final ClassLoader appCl, final boolean useCurrentFeed) {
        if (root == null) return;
        final android.view.View.OnLongClickListener listener = new android.view.View.OnLongClickListener() {
            @Override
            public boolean onLongClick(android.view.View v) {
                try {
                    Object nf = useCurrentFeed ? getCurrentNoteFeed() : noteFeedRef;
                    if (nf == null) nf = getCurrentNoteFeed();
                    if (nf == null) {
                        android.widget.Toast.makeText(v.getContext(),
                            "未获取到当前帖子图片列表", android.widget.Toast.LENGTH_SHORT).show();
                        return true;
                    }
                    android.app.Activity act = BatchImagePicker.findActivity(v.getContext());
                    if (act == null) {
                        android.widget.Toast.makeText(v.getContext(),
                            "无法打开选择器（无宿主 Activity）", android.widget.Toast.LENGTH_SHORT).show();
                        return true;
                    }
                    try { v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignored) {}
                    dismissLastPanelDialog();
                    final android.app.Activity fAct = act;
                    final Object fNf = nf;
                    fAct.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            BatchImagePicker.show(fAct, appCl, fNf);
                        }
                    });
                    return true;
                } catch (Throwable t) {
                    XposedBridge.log("[xhs-savefix] batch long-click err: " + t);
                    return true;
                }
            }
        };
        attachToClickableRecursive(root, listener, 0);
        root.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (useCurrentFeed && !Boolean.TRUE.equals(root.getTag(TAG_BATCH_HOOKED))) {
                        return;
                    }
                    int attached = attachToClickableRecursive(root, listener, 0);
                    if (attached == 0) {
                        bindBatchLongPressView(root, listener);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void bindBatchLongPressView(android.view.View v,
                                               android.view.View.OnLongClickListener l) {
        if (v == null) return;
        v.setTag(TAG_BATCH_HOOKED, Boolean.TRUE);
        v.setLongClickable(true);
        v.setOnLongClickListener(l);
    }

    private static int attachToClickableRecursive(android.view.View v,
                                                  android.view.View.OnLongClickListener l, int depth) {
        if (v == null || depth > 5) return 0;
        int count = 0;
        if (v.isClickable() || v.hasOnClickListeners()) {
            bindBatchLongPressView(v, l);
            count++;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                android.view.View c = vg.getChildAt(i);
                if (c != null) count += attachToClickableRecursive(c, l, depth + 1);
            }
        }
        return count;
    }

    private static void clearBatchLongPressRecursive(android.view.View v, int depth) {
        if (v == null || depth > 5) return;
        if (Boolean.TRUE.equals(v.getTag(TAG_BATCH_HOOKED))) {
            v.setTag(TAG_BATCH_HOOKED, null);
            v.setOnLongClickListener(null);
            v.setLongClickable(false);
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                android.view.View c = vg.getChildAt(i);
                if (c != null) clearBatchLongPressRecursive(c, depth + 1);
            }
        }
    }

    private void hookBatchSaveLongPress(final XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader cl = lpparam.classLoader;

        // 1) 追踪当前浏览的 NoteFeed(哨兵动态定位 imageList getter,兼容各版本混淆名偏移)
        try {
            Class<?> nfCls = cl.loadClass("com.xingin.entities.notedetail.NoteFeed");
            Method imgListGetter = null;
            try {
                Object probe = nfCls.getDeclaredConstructor().newInstance();
                List<Object> sentinel = new java.util.ArrayList<>();
                XposedHelpers.setObjectField(probe, "imageList", sentinel);
                for (Method m : nfCls.getDeclaredMethods()) {
                    if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                    if (m.getParameterTypes().length != 0) continue;
                    if (m.getReturnType() != List.class) continue;
                    try {
                        m.setAccessible(true);
                        if (m.invoke(probe) == sentinel) {
                            imgListGetter = m;
                            break;
                        }
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
            if (imgListGetter == null) {
                try {
                    imgListGetter = nfCls.getDeclaredMethod("i0");
                } catch (NoSuchMethodException ignored) {}
            }
            if (imgListGetter != null) {
                XposedBridge.hookMethod(imgListGetter, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object nf = param.thisObject;
                            if (nf == null || nf == getCurrentNoteFeed()) return;
                            Object list = param.getResult();
                            if (list instanceof List && !((List<?>) list).isEmpty()) {
                                sCurrentNoteFeed = new java.lang.ref.WeakReference<>(nf);
                                if (UpdatePrompt.isDisabledBadgeEnabledCached()) {
                                    recordNoteDownloadState(nf);
                                }
                                try {
                                    for (Object bean : (List<?>) list) {
                                        if (bean == null) continue;
                                        String lfid = safeStrField(bean, "livePhotoVideoFileId");
                                        if (lfid == null || lfid.isEmpty()) continue;
                                        List<String> lurlsH265 = LivePhotoMuxer.extractLiveVideoUrls(bean, true, true);
                                        List<String> lurlsH264 = LivePhotoMuxer.extractLiveVideoUrls(bean, true, false);
                                        if (!lurlsH265.isEmpty() || !lurlsH264.isEmpty()) {
                                            cacheLiveVideoUrlLists(lfid, lurlsH265, lurlsH264);
                                        }
                                    }
                                } catch (Throwable ignored) {}
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                XposedBridge.log("[xhs-savefix] hooked NoteFeed." + imgListGetter.getName()
                    + "() (imageList tracker)");
            } else {
                XposedBridge.log("[xhs-savefix] NoteFeed imageList getter not found (non-fatal)");
            }
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook NoteFeed imageList tracker failed (non-fatal): " + t);
        }

        // 2) 追踪长按/分享底部弹窗,便于长按保存按钮时自动收起原面板
        try {
            XposedHelpers.findAndHookMethod(android.app.Dialog.class.getName(), cl, "show",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object d = param.thisObject;
                            if (!(d instanceof android.app.Dialog)
                                    || (d instanceof android.app.AlertDialog)
                                    || (d instanceof android.app.ProgressDialog)) return;
                            sLastPanelDialog = new java.lang.ref.WeakReference<>((android.app.Dialog) d);
                            CommentPanelMedia pendingCmt = peekPendingCommentShareMedia();
                            if (pendingCmt != null) {
                                tryInjectCommentMediaSaveAction((android.app.Dialog) d, cl, pendingCmt);
                            } else if (d.getClass().getName().endsWith("NoteCommentOperatePanelDialog")) {
                                tryInjectCommentMediaSaveAction((android.app.Dialog) d, cl, null);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook Dialog.show failed (non-fatal): " + t);
        }

        // 3) 长按面板「保存图片」按钮: 9.61.0 nw9.g / 9.60.1 tu9.g / 9.56.0 f0a.g (DownloadLinkerProvider)
        String[][] lpCandidates = {
            {"nw9.g", "rp9.g", "dqe.e", "hb9.l", "qm7.u", "qm7.d"},
            {"tu9.g", "xn9.g", "rne.e", "n99.l", "dl7.u", "dl7.d"},
            {"f0a.g", "jt9.g", "gpe.e", "df9.l", "es7.u", "es7.d"},
        };
        for (final String[] tg : lpCandidates) {
            if (tryHookLongPressPanel(cl, tg[0], tg[1], tg[2], "b", tg[3], tg[4], tg[5])) {
                break;
            }
        }

        // 4) 分享面板「保存图片」按钮: 9.61.0 jlc.j.o3 / jlc.r.o3, 9.60.1 fjc.j.j3 / fjc.r.j3, 9.56.0 wlc.j.b3 / wlc.r.b3
        String[][] shareCandidates = {
            {"jlc.j", "o3"},
            {"jlc.r", "o3"},
            {"fjc.j", "j3"},
            {"fjc.r", "j3"},
            {"wlc.j", "b3"},
            {"wlc.r", "b3"},
        };
        int shareHooked = 0;
        for (final String[] tg : shareCandidates) {
            if (tryHookSharePanelTarget(cl, tg[0], tg[1])) {
                shareHooked++;
                if (shareHooked >= 2) break;
            }
        }
        if (shareHooked > 0) {
            sHookedSharePanel.set(true);
        }
    }

    private boolean tryHookLongPressPanel(final ClassLoader cl, final String clsName,
                                          String ctor1, String ctor2, final String bMethod,
                                          String bArg0, String bArg2, String bArg3) {
        if (sHookedLongPress.get()) return true;
        try {
            XposedHelpers.findAndHookConstructor(clsName, cl,
                "com.xingin.entities.notedetail.NoteFeed", ctor1, ctor2,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args != null && param.args.length > 0 && param.args[0] != null) {
                                sCurrentNoteFeed = new java.lang.ref.WeakReference<>(param.args[0]);
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            XposedHelpers.findAndHookMethod(clsName, cl, bMethod,
                bArg0, android.view.ViewGroup.class, bArg2, bArg3,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object res = param.getResult();
                            if (res == null) return;
                            Object nf = null;
                            try { nf = XposedHelpers.getObjectField(param.thisObject, "a"); } catch (Throwable ignored) {}
                            if (nf == null || !nf.getClass().getName().endsWith("NoteFeed")) {
                                nf = null;
                                try {
                                    Class<?> nfCls = cl.loadClass("com.xingin.entities.notedetail.NoteFeed");
                                    nf = findFieldValueByType(param.thisObject, nfCls);
                                } catch (Throwable ignored) {}
                            }
                            if (nf != null) sCurrentNoteFeed = new java.lang.ref.WeakReference<>(nf);
                            Object viewObj = null;
                            try { viewObj = XposedHelpers.getObjectField(res, "s"); } catch (Throwable ignored) {}
                            if (!(viewObj instanceof android.view.View)) {
                                viewObj = findFieldValueByType(res, android.view.View.class);
                            }
                            if (viewObj instanceof android.view.View) {
                                attachBatchLongPress((android.view.View) viewObj, nf, cl, false);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-savefix] " + clsName + "." + bMethod + " attach err: " + t);
                        }
                    }
                });
            sHookedLongPress.set(true);
            XposedBridge.log("[xhs-savefix] hooked " + clsName + "." + bMethod + " (long-press panel batch save)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + clsName + "." + bMethod + " failed (non-fatal): " + t);
            return false;
        }
    }

    private boolean tryHookSharePanelTarget(final ClassLoader cl, final String clsName, final String mName) {
        try {
            XposedHelpers.findAndHookMethod(clsName, cl, mName,
                Object.class, int.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!(param.thisObject instanceof android.view.View)) return;
                            android.view.View self = (android.view.View) param.thisObject;
                            Object item = (param.args != null && param.args.length > 0) ? param.args[0] : null;
                            String type = safeStrField(item, "a");
                            String label = safeStrField(item, "c");
                            boolean isSaveImg = isShareSaveImageItem(type, label);
                            if (!isSaveImg && item != null) {
                                try {
                                    java.lang.reflect.Field[] fs = item.getClass().getDeclaredFields();
                                    for (int i = 0; i < fs.length; i++) {
                                        if (java.lang.reflect.Modifier.isStatic(fs[i].getModifiers())) continue;
                                        if (fs[i].getType() != String.class) continue;
                                        fs[i].setAccessible(true);
                                        Object v = fs[i].get(item);
                                        if (v instanceof String && isShareSaveImageItem((String) v, (String) v)) {
                                            isSaveImg = true;
                                            break;
                                        }
                                    }
                                } catch (Throwable ignored) {}
                            }

                            if (isSaveImg) {
                                self.setTag(TAG_BATCH_HOOKED, Boolean.TRUE);
                                attachBatchLongPress(self, null, cl, true);
                            } else {
                                clearBatchLongPressRecursive(self, 0);
                            }
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-savefix] " + clsName + "." + mName + " attach err: " + t);
                        }
                    }
                });
            XposedBridge.log("[xhs-savefix] hooked " + clsName + "." + mName + " (share panel batch save)");
            return true;
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + clsName + "." + mName + " failed (non-fatal): " + t);
            return false;
        }
    }

    // ---------- 1.95 发帖时间旁标注「⊘ 作者已关闭下载」 ----------

    private static final String DISABLED_BADGE_FULL_TEXT = "作者已关闭下载";
    private static final String DISABLED_BADGE_MID_TEXT = "已关闭下载";
    private static final String DISABLED_BADGE_TEXT = "禁下载";

    private static boolean hasDisabledBadgeText(CharSequence cs) {
        if (cs == null || cs.length() == 0) return false;
        if (cs instanceof android.text.Spanned) {
            ProhibitIconSpan[] spans = ((android.text.Spanned) cs)
                .getSpans(0, cs.length(), ProhibitIconSpan.class);
            if (spans != null && spans.length > 0) return true;
        }
        String s = cs.toString();
        return s.contains(DISABLED_BADGE_FULL_TEXT)
            || s.contains(DISABLED_BADGE_MID_TEXT)
            || s.contains(DISABLED_BADGE_TEXT);
    }
    private static final int BADGE_VIEW_ID = 0x7ACC0041;
    private static final int TAG_ORIG_KITT_TOP_MARGIN = 0x7ACC0042;
    private static final int TAG_LAID_OUT_EXTRA = 0x7ACC0043;
    private static final int TAG_KITT_TIME_TV = 0x7ACC0044;
    private static final int TAG_TS_GEN = 0x7ACC0045;
    private static final int TAG_TS_RENDER_KEY = 0x7ACC0046;
    private static final int TAG_BADGE_RENDER_KEY = 0x7ACC0047;

    private static boolean isViewAttached(android.view.View v) {
        if (v == null) return false;
        return android.os.Build.VERSION.SDK_INT >= 19
            ? v.isAttachedToWindow() : (v.getWindowToken() != null);
    }
    private static final int MAX_DISABLED_RECORDS = 60;
    private static final int MAX_ACTIVE_KITT_VIEWS = 8;
    private static final java.util.regex.Pattern P_PUBLISH_TIME = java.util.regex.Pattern.compile(
        "^(编辑于\\s*)?(\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}日?|\\d{1,2}[-/.月]\\d{1,2}日?|(?:今天|昨天|前天)\\s*\\d{1,2}:\\d{2}|刚刚|\\d+\\s*(?:秒|分钟|小时|天)前)(\\s+\\S+)?$");
    private static final java.util.regex.Pattern P_HHMM = java.util.regex.Pattern.compile("(\\d{1,2}:\\d{2})");
    private static final java.util.regex.Pattern P_YMD = java.util.regex.Pattern.compile("(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})");
    private static final java.util.regex.Pattern P_MD = java.util.regex.Pattern.compile("(?<!\\d[-/.])(\\d{1,2})[-/.月](\\d{1,2})");

    private static final class DisabledNoteRecord {
        final long tSec;
        final long uSec;
        final String ip;
        final boolean disabled;

        DisabledNoteRecord(long tSec, long uSec, String ip, boolean disabled) {
            this.tSec = tSec;
            this.uSec = uSec;
            this.ip = ip == null ? "" : ip.trim();
            this.disabled = disabled;
        }
    }

    private static final class ActiveKittEntry {
        final java.lang.ref.WeakReference<android.widget.TextView> tvRef;
        final java.lang.ref.WeakReference<android.view.ViewGroup> parentRef;

        ActiveKittEntry(android.widget.TextView tv, android.view.ViewGroup parent) {
            this.tvRef = new java.lang.ref.WeakReference<>(tv);
            this.parentRef = new java.lang.ref.WeakReference<>(parent);
        }
    }

    private static final class ActiveTimeSwitchEntry {
        final java.lang.ref.WeakReference<android.widget.TextView> tvRef;
        final CharSequence origText;
        final long j;
        final long j2;
        final String ip;

        ActiveTimeSwitchEntry(android.widget.TextView tv, CharSequence origText, long j, long j2, String ip) {
            this.tvRef = new java.lang.ref.WeakReference<>(tv);
            this.origText = origText;
            this.j = j;
            this.j2 = j2;
            this.ip = ip == null ? "" : ip;
        }
    }

    private static final java.util.List<DisabledNoteRecord> sDisabledRecords =
        new java.util.ArrayList<>();
    private static final java.util.List<ActiveKittEntry> sActiveKittViews =
        new java.util.ArrayList<>();
    private static final java.util.List<ActiveTimeSwitchEntry> sActiveTimeSwitchViews =
        new java.util.ArrayList<>();
    private static final java.util.Map<String, Boolean> sDisabledByTimeKey =
        java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> eldest) {
                return size() > 300;
            }
        });
    private static final ThreadLocal<Boolean> sThreadBindDisabled = new ThreadLocal<>();

    private static long parseUnixSeconds(Object v) {
        if (v == null) return 0L;
        long val = 0L;
        if (v instanceof Number) {
            val = ((Number) v).longValue();
        } else {
            String s = String.valueOf(v).trim();
            if (s.isEmpty()) return 0L;
            try {
                val = Long.parseLong(s);
            } catch (Throwable ignored) {
                return 0L;
            }
        }
        if (val <= 0L) return 0L;
        return val > 100000000000L ? (val / 1000L) : val;
    }

    private static void putTimeState(long tSec, long uSec, String ip, boolean disabled) {
        putTimeState(tSec, uSec, ip, disabled, true);
    }

    private static boolean putTimeState(long tSec, long uSec, String ip, boolean disabled, boolean notifyUi) {
        if (tSec <= 0L && uSec <= 0L) return false;
        String ipNorm = ip == null ? "" : ip.trim();
        Boolean flag = Boolean.valueOf(disabled);
        boolean changed = false;
        if (tSec > 0L) {
            if (!flag.equals(sDisabledByTimeKey.put("ti:" + tSec + "|" + ipNorm, flag))) changed = true;
            if (!flag.equals(sDisabledByTimeKey.put("t:" + tSec, flag))) changed = true;
        }
        if (uSec > 0L) {
            if (!flag.equals(sDisabledByTimeKey.put("ui:" + uSec + "|" + ipNorm, flag))) changed = true;
            if (!flag.equals(sDisabledByTimeKey.put("u:" + uSec, flag))) changed = true;
        }
        synchronized (sDisabledRecords) {
            for (int i = sDisabledRecords.size() - 1; i >= 0; i--) {
                DisabledNoteRecord old = sDisabledRecords.get(i);
                if (old.tSec == tSec && old.uSec == uSec && old.ip.equals(ipNorm)) {
                    if (old.disabled == disabled) {
                        break;
                    }
                    sDisabledRecords.remove(i);
                    sDisabledRecords.add(new DisabledNoteRecord(tSec, uSec, ipNorm, disabled));
                    changed = true;
                    break;
                }
                if (i == 0) {
                    if (sDisabledRecords.size() >= MAX_DISABLED_RECORDS) {
                        sDisabledRecords.remove(0);
                    }
                    sDisabledRecords.add(new DisabledNoteRecord(tSec, uSec, ipNorm, disabled));
                }
            }
            if (sDisabledRecords.isEmpty()) {
                sDisabledRecords.add(new DisabledNoteRecord(tSec, uSec, ipNorm, disabled));
            }
        }
        if (!notifyUi || !changed) return changed;
        refreshActiveDisabledBadges();
        return true;
    }

    private static void registerActiveTimeSwitchView(android.widget.TextView tv, CharSequence origText,
                                                     long j, long j2, String ip) {
        if (tv == null || origText == null) return;
        synchronized (sActiveTimeSwitchViews) {
            for (int i = sActiveTimeSwitchViews.size() - 1; i >= 0; i--) {
                android.widget.TextView oldTv = sActiveTimeSwitchViews.get(i).tvRef.get();
                if (oldTv == null || oldTv == tv) {
                    sActiveTimeSwitchViews.remove(i);
                }
            }
            sActiveTimeSwitchViews.add(new ActiveTimeSwitchEntry(tv, origText, j, j2, ip));
            while (sActiveTimeSwitchViews.size() > MAX_ACTIVE_KITT_VIEWS) {
                sActiveTimeSwitchViews.remove(0);
            }
        }
    }

    private static void applyTimeSwitchBadge(final android.widget.TextView tv, final CharSequence origText,
                                             final long j, final long j2, final String ip) {
        Object tag = tv == null ? null : tv.getTag(TAG_TS_GEN);
        int gen = (tag instanceof Integer) ? ((Integer) tag).intValue() : 0;
        applyTimeSwitchBadge(tv, origText, j, j2, ip, gen, false);
    }

    private static void applyTimeSwitchBadge(final android.widget.TextView tv, final CharSequence origText,
                                             final long j, final long j2, final String ip,
                                             final int expectedGen, boolean retried) {
        if (tv == null || origText == null || origText.length() == 0) return;
        boolean show = UpdatePrompt.isDisabledBadgeEnabled(tv.getContext())
            && lookupDownloadDisabled(j, j2, ip);
        if (!show) {
            tv.setTag(TAG_TS_RENDER_KEY, null);
            CharSequence cur = tv.getText();
            if (hasDisabledBadgeText(cur)) {
                tv.setText(origText);
            }
            return;
        }
        final String origStr = origText.toString();
        if (hasDisabledBadgeText(origText)) return;
        String sep = origStr.endsWith(" ") ? " " : "  ";
        int availHostW = tv.getWidth();
        android.view.ViewGroup.LayoutParams lp = tv.getLayoutParams();
        if (lp != null && lp.width == android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                && tv.getParent() instanceof android.view.View) {
            android.view.View parent = (android.view.View) tv.getParent();
            if (parent.getWidth() > 0) {
                int rightMargin = (lp instanceof android.view.ViewGroup.MarginLayoutParams)
                    ? ((android.view.ViewGroup.MarginLayoutParams) lp).rightMargin : 0;
                availHostW = parent.getWidth() - parent.getPaddingRight() - tv.getLeft() - rightMargin;
                int maxW = tv.getMaxWidth();
                if (maxW > 0 && maxW < Integer.MAX_VALUE && maxW < availHostW) {
                    availHostW = maxW;
                }
            }
        }
        if (availHostW <= 0 && !retried) {
            tv.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!isViewAttached(tv)) return;
                        if (!Integer.valueOf(expectedGen).equals(tv.getTag(TAG_TS_GEN))) return;
                        CharSequence cur = tv.getText();
                        if (cur != null && cur.toString().startsWith(origStr)) {
                            applyTimeSwitchBadge(tv, origText, j, j2, ip, expectedGen, true);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        }
        String chosen = DISABLED_BADGE_FULL_TEXT;
        boolean withText = true;
        if (availHostW > 0) {
            android.graphics.Paint p = tv.getPaint();
            float baseW = p.measureText(origStr + sep) + tv.getPaddingLeft() + tv.getPaddingRight();
            float ts = tv.getTextSize();
            float iconW = ts * 1.12f;
            float avail = availHostW - baseW;
            if (avail >= iconW + p.measureText(DISABLED_BADGE_FULL_TEXT)) {
                chosen = DISABLED_BADGE_FULL_TEXT;
            } else if (avail >= iconW + p.measureText(DISABLED_BADGE_MID_TEXT)) {
                chosen = DISABLED_BADGE_MID_TEXT;
            } else if (avail >= iconW + p.measureText(DISABLED_BADGE_TEXT)) {
                chosen = DISABLED_BADGE_TEXT;
            } else {
                withText = false;
            }
        }
        String renderKey = origStr + "|" + withText + "|" + (withText ? chosen : "");
        if (renderKey.equals(tv.getTag(TAG_TS_RENDER_KEY)) && hasDisabledBadgeText(tv.getText())) {
            return;
        }
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(origText);
        sb.append(sep);
        int iconStart = sb.length();
        sb.append("\uFFFC");
        sb.setSpan(new ProhibitIconSpan(withText), iconStart, iconStart + 1,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (withText) {
            sb.append(chosen);
        }
        tv.setTag(TAG_TS_RENDER_KEY, renderKey);
        tv.setText(sb);
    }

    static void refreshActiveDisabledBadges() {
        final java.util.List<ActiveKittEntry> kittSnapshot;
        synchronized (sActiveKittViews) {
            for (int i = sActiveKittViews.size() - 1; i >= 0; i--) {
                ActiveKittEntry e = sActiveKittViews.get(i);
                android.widget.TextView t = e.tvRef.get();
                if (t == null || e.parentRef.get() == null) {
                    sActiveKittViews.remove(i);
                }
            }
            kittSnapshot = new java.util.ArrayList<>(sActiveKittViews);
        }
        final java.util.List<ActiveTimeSwitchEntry> tsSnapshot;
        synchronized (sActiveTimeSwitchViews) {
            for (int i = sActiveTimeSwitchViews.size() - 1; i >= 0; i--) {
                if (sActiveTimeSwitchViews.get(i).tvRef.get() == null) {
                    sActiveTimeSwitchViews.remove(i);
                }
            }
            tsSnapshot = new java.util.ArrayList<>(sActiveTimeSwitchViews);
        }
        if (kittSnapshot.isEmpty() && tsSnapshot.isEmpty()) return;
        BatchSaveProgress.runOnMain(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < kittSnapshot.size(); i++) {
                    ActiveKittEntry e = kittSnapshot.get(i);
                    android.widget.TextView tv = e.tvRef.get();
                    android.view.ViewGroup parent = e.parentRef.get();
                    if (tv != null && parent != null && isViewAttached(tv)) {
                        try {
                            updateKittDisabledBadge(tv, parent, 0);
                        } catch (Throwable ignored) {}
                    }
                }
                for (int i = 0; i < tsSnapshot.size(); i++) {
                    ActiveTimeSwitchEntry e = tsSnapshot.get(i);
                    android.widget.TextView tv = e.tvRef.get();
                    if (tv != null && isViewAttached(tv)) {
                        CharSequence cur = tv.getText();
                        String origStr = e.origText == null ? "" : e.origText.toString();
                        if (cur != null && !origStr.isEmpty() && cur.toString().startsWith(origStr)) {
                            try {
                                applyTimeSwitchBadge(tv, e.origText, e.j, e.j2, e.ip);
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            }
        });
    }

    private static void registerActiveKittView(android.widget.TextView tv, android.view.ViewGroup parent) {
        if (tv == null || parent == null) return;
        synchronized (sActiveKittViews) {
            for (int i = sActiveKittViews.size() - 1; i >= 0; i--) {
                ActiveKittEntry e = sActiveKittViews.get(i);
                android.widget.TextView oldTv = e.tvRef.get();
                android.view.ViewGroup oldP = e.parentRef.get();
                if (oldTv == null || oldP == null || oldTv == tv) {
                    sActiveKittViews.remove(i);
                }
            }
            sActiveKittViews.add(new ActiveKittEntry(tv, parent));
            while (sActiveKittViews.size() > MAX_ACTIVE_KITT_VIEWS) {
                sActiveKittViews.remove(0);
            }
        }
    }

    private static boolean isPublishTimeText(String txt) {
        if (txt == null || txt.isEmpty() || txt.length() > 36) return false;
        return P_PUBLISH_TIME.matcher(txt).matches();
    }

    private static String normalizeIp(String ip) {
        if (ip == null) return "";
        String s = ip.trim();
        if (s.startsWith("IP属地：")) s = s.substring(5).trim();
        if (s.startsWith("IP属地:")) s = s.substring(5).trim();
        return s;
    }

    private static boolean ipMatches(String uiIp, String recIp) {
        String a = normalizeIp(uiIp);
        String b = normalizeIp(recIp);
        if (a.isEmpty() || b.isEmpty()) return true;
        if (a.equals(b)) return true;
        if (a.length() >= 2 && b.length() >= 2 && (a.endsWith(b) || b.endsWith(a))) {
            return true;
        }
        return false;
    }

    private static final java.util.regex.Pattern P_REL_NUM = java.util.regex.Pattern.compile("(\\d+)");
    private static final ThreadLocal<java.util.Calendar> TL_CAL = new ThreadLocal<java.util.Calendar>() {
        @Override protected java.util.Calendar initialValue() {
            return java.util.Calendar.getInstance(java.util.Locale.CHINA);
        }
    };

    private static boolean epochMatchesYmd(long sec, int y, int m, int d) {
        if (sec <= 0L) return false;
        java.util.Calendar cal = TL_CAL.get();
        cal.setTimeInMillis(sec * 1000L);
        return cal.get(java.util.Calendar.YEAR) == y
            && (cal.get(java.util.Calendar.MONTH) + 1) == m
            && cal.get(java.util.Calendar.DAY_OF_MONTH) == d;
    }

    private static boolean epochMatchesMd(long sec, int m, int d) {
        if (sec <= 0L) return false;
        java.util.Calendar cal = TL_CAL.get();
        cal.setTimeInMillis(sec * 1000L);
        return (cal.get(java.util.Calendar.MONTH) + 1) == m
            && cal.get(java.util.Calendar.DAY_OF_MONTH) == d;
    }

    private static boolean epochMatchesHm(long sec, int hh, int mm) {
        if (sec <= 0L) return false;
        java.util.Calendar cal = TL_CAL.get();
        cal.setTimeInMillis(sec * 1000L);
        return cal.get(java.util.Calendar.HOUR_OF_DAY) == hh
            && cal.get(java.util.Calendar.MINUTE) == mm;
    }

    private static boolean matchesTimeAndIp(DisabledNoteRecord rec, String timeText, String ipText) {
        if (rec == null) return false;
        if (!ipMatches(ipText, rec.ip)) {
            return false;
        }
        // 1) 完整年月日优先（避免 "2025-10-01" 被误识别为 MM-dd）
        java.util.regex.Matcher ymd = P_YMD.matcher(timeText);
        if (ymd.find()) {
            try {
                int y = Integer.parseInt(ymd.group(1));
                int m = Integer.parseInt(ymd.group(2));
                int d = Integer.parseInt(ymd.group(3));
                return epochMatchesYmd(rec.tSec, y, m, d) || epochMatchesYmd(rec.uSec, y, m, d);
            } catch (Throwable ignored) {
                return false;
            }
        }
        // 2) 月-日 / M月d日
        java.util.regex.Matcher md = P_MD.matcher(timeText);
        if (md.find()) {
            try {
                int m = Integer.parseInt(md.group(1));
                int d = Integer.parseInt(md.group(2));
                if (m >= 1 && m <= 12 && d >= 1 && d <= 31) {
                    return epochMatchesMd(rec.tSec, m, d) || epochMatchesMd(rec.uSec, m, d);
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        // 3) 时:分（今天/昨天/前天 HH:mm）
        java.util.regex.Matcher hm = P_HHMM.matcher(timeText);
        if (hm.find()) {
            try {
                String target = hm.group(1);
                int colon = target.indexOf(':');
                if (colon > 0) {
                    int hh = Integer.parseInt(target.substring(0, colon));
                    int mm = Integer.parseInt(target.substring(colon + 1));
                    return epochMatchesHm(rec.tSec, hh, mm) || epochMatchesHm(rec.uSec, hh, mm);
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        // 4) 相对时间（按具体单位限制容差，避免 "2分钟前" 误匹配两天前记录）
        if (timeText.contains("刚刚") || timeText.contains("秒前") || timeText.contains("分钟前")
                || timeText.contains("小时前") || timeText.contains("天前")) {
            long nowSec = System.currentTimeMillis() / 1000L;
            long maxDiff;
            if (timeText.contains("刚刚") || timeText.contains("秒前")) {
                maxDiff = 900L;
            } else {
                long n = 1L;
                java.util.regex.Matcher num = P_REL_NUM.matcher(timeText);
                if (num.find()) {
                    try { n = Math.max(1L, Long.parseLong(num.group(1))); } catch (Throwable ignored) {}
                }
                if (timeText.contains("分钟前")) {
                    maxDiff = Math.min(10800L, n * 60L + 3600L);
                } else if (timeText.contains("小时前")) {
                    maxDiff = Math.min(129600L, n * 3600L + 7200L);
                } else {
                    maxDiff = (n + 2L) * 86400L;
                }
            }
            return (rec.tSec > 0L && Math.abs(nowSec - rec.tSec) <= maxDiff)
                || (rec.uSec > 0L && Math.abs(nowSec - rec.uSec) <= maxDiff);
        }
        return false;
    }

    private static boolean lookupKittDownloadDisabled(String timeText, String ipText) {
        synchronized (sDisabledRecords) {
            for (int i = sDisabledRecords.size() - 1; i >= 0; i--) {
                DisabledNoteRecord rec = sDisabledRecords.get(i);
                if (matchesTimeAndIp(rec, timeText, ipText)) {
                    return rec.disabled;
                }
            }
        }
        Object nf = getCurrentNoteFeed();
        if (nf != null && isAuthorDownloadDisabled(nf)) {
            long nfT = 0L;
            long nfU = 0L;
            try {
                Object v = XposedHelpers.getObjectField(nf, "time");
                if (v instanceof Number) {
                    long raw = ((Number) v).longValue();
                    nfT = raw > 100000000000L ? (raw / 1000L) : raw;
                }
            } catch (Throwable ignored) {}
            try {
                Object v = XposedHelpers.getObjectField(nf, "lastUpdateTime");
                if (v instanceof Number) {
                    long raw = ((Number) v).longValue();
                    nfU = raw > 100000000000L ? (raw / 1000L) : raw;
                }
            } catch (Throwable ignored) {}
            String nfIp = safeStrField(nf, "ipLocation");
            DisabledNoteRecord nfRec = new DisabledNoteRecord(nfT, nfU, nfIp == null ? "" : nfIp.trim(), true);
            if (matchesTimeAndIp(nfRec, timeText, ipText)) {
                return true;
            }
        }
        return false;
    }

    private static void collectVisibleTextSiblings(android.view.View v, android.widget.TextView skipTv,
                                                   java.util.List<android.widget.TextView> out) {
        if (v == null || v.getVisibility() != android.view.View.VISIBLE) return;
        if (v instanceof android.widget.TextView) {
            if (v != skipTv) {
                CharSequence cs = ((android.widget.TextView) v).getText();
                if (cs != null && cs.toString().trim().length() > 0) {
                    out.add((android.widget.TextView) v);
                }
            }
            return;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectVisibleTextSiblings(vg.getChildAt(i), skipTv, out);
            }
        }
    }

    private static int[] relativeOffset(android.view.View child, android.view.View ancestor) {
        int ox = 0;
        int oy = 0;
        android.view.View cur = child;
        while (cur != null) {
            if (cur == ancestor) return new int[]{ox, oy};
            ox += cur.getLeft();
            oy += cur.getTop();
            android.view.ViewParent p = cur.getParent();
            cur = (p instanceof android.view.View) ? (android.view.View) p : null;
        }
        return null;
    }

    private static android.view.View findKittChild(android.view.ViewGroup containerParent) {
        for (int i = 0; i < containerParent.getChildCount(); i++) {
            android.view.View c = containerParent.getChildAt(i);
            if (c != null && "com.xingin.android.xycanvas.kitt.DslKittContainer".equals(c.getClass().getName())) {
                return c;
            }
        }
        return null;
    }

    private static int getOrigKittTopMargin(android.view.View kittView) {
        if (kittView == null) return 0;
        Object orig = kittView.getTag(TAG_ORIG_KITT_TOP_MARGIN);
        if (orig instanceof Integer) {
            return ((Integer) orig).intValue();
        }
        android.view.ViewGroup.LayoutParams lp = kittView.getLayoutParams();
        return (lp instanceof android.view.ViewGroup.MarginLayoutParams)
            ? ((android.view.ViewGroup.MarginLayoutParams) lp).topMargin : 0;
    }

    private static void restoreKittTopMargin(android.view.View kittView) {
        if (kittView == null) return;
        Object orig = kittView.getTag(TAG_ORIG_KITT_TOP_MARGIN);
        if (orig instanceof Integer && kittView.getLayoutParams() instanceof android.view.ViewGroup.MarginLayoutParams) {
            android.view.ViewGroup.MarginLayoutParams lp =
                (android.view.ViewGroup.MarginLayoutParams) kittView.getLayoutParams();
            int target = ((Integer) orig).intValue();
            if (lp.topMargin != target) {
                int pendingExtra = Math.max(0, lp.topMargin - target);
                kittView.setTag(TAG_LAID_OUT_EXTRA, pendingExtra > 0 ? Integer.valueOf(pendingExtra) : null);
                lp.topMargin = target;
                kittView.setLayoutParams(lp);
            } else {
                kittView.setTag(TAG_LAID_OUT_EXTRA, null);
            }
            kittView.setTag(TAG_ORIG_KITT_TOP_MARGIN, null);
        } else {
            kittView.setTag(TAG_LAID_OUT_EXTRA, null);
        }
    }

    private static boolean setKittExtraTopMargin(android.view.View kittView, int extraPx) {
        if (kittView == null || !(kittView.getLayoutParams() instanceof android.view.ViewGroup.MarginLayoutParams)) {
            return false;
        }
        android.view.ViewGroup.MarginLayoutParams lp =
            (android.view.ViewGroup.MarginLayoutParams) kittView.getLayoutParams();
        int baseTop;
        Object orig = kittView.getTag(TAG_ORIG_KITT_TOP_MARGIN);
        if (orig instanceof Integer) {
            baseTop = ((Integer) orig).intValue();
        } else {
            baseTop = lp.topMargin;
            kittView.setTag(TAG_ORIG_KITT_TOP_MARGIN, Integer.valueOf(baseTop));
        }
        int target = baseTop + Math.max(0, extraPx);
        if (lp.topMargin != target) {
            lp.topMargin = target;
            kittView.setLayoutParams(lp);
        }
        return true;
    }

    private static int findDislikeLeft(android.view.View v, android.view.ViewGroup containerParent, int fallback) {
        if (v == null || v.getVisibility() != android.view.View.VISIBLE) return fallback;
        if (v instanceof android.widget.TextView) {
            CharSequence cs = ((android.widget.TextView) v).getText();
            if (cs != null && cs.toString().contains("不喜欢")) {
                // 使用外层胶囊容器的左边缘（而非内部 TextView），避免与「不喜欢」边框重叠
                android.view.View target = (v.getParent() instanceof android.view.View
                    && v.getParent() != containerParent) ? (android.view.View) v.getParent() : v;
                int[] off = relativeOffset(target, containerParent);
                if (off != null && off[0] > 0) {
                    return Math.min(fallback, off[0]);
                }
            }
            return fallback;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                fallback = findDislikeLeft(vg.getChildAt(i), containerParent, fallback);
            }
        }
        return fallback;
    }

    private static void updateKittDisabledBadge(final android.widget.TextView timeTv,
                                                final android.view.ViewGroup containerParent,
                                                final int retryCount) {
        if (timeTv == null || containerParent == null) return;
        String timeText = timeTv.getText() == null ? "" : timeTv.getText().toString().trim();
        if (!isPublishTimeText(timeText)) return;

        // 收集同一行所有可见 TextView 与最右侧元素（向上最多查 2 层到 DslKittContainer 下方，
        // 以涵盖「ⓘ 内容为自主拍摄」「已声明原创 >」等同级兄弟容器，同时避开右侧「不喜欢」胶囊）
        java.util.List<android.widget.TextView> siblings = new java.util.ArrayList<>();
        android.view.ViewGroup scanRoot = (timeTv.getParent() instanceof android.view.ViewGroup)
            ? (android.view.ViewGroup) timeTv.getParent() : null;
        if (scanRoot != null && scanRoot.getParent() instanceof android.view.ViewGroup) {
            android.view.ViewGroup up = (android.view.ViewGroup) scanRoot.getParent();
            String un = up.getClass().getName();
            if (!"com.xingin.android.xycanvas.kitt.DslKittContainer".equals(un) && up != containerParent) {
                scanRoot = up;
            }
        }
        int parentW = containerParent.getWidth();
        int dislikeBoundaryX = parentW > 0 ? (parentW - BatchImagePicker.dp(timeTv.getContext(), 92)) : Integer.MAX_VALUE;
        int dislikeLeft = findDislikeLeft(containerParent, containerParent,
            parentW > 0 ? (parentW - BatchImagePicker.dp(timeTv.getContext(), 84)) : Integer.MAX_VALUE);
        if (scanRoot != null) {
            collectVisibleTextSiblings(scanRoot, timeTv, siblings);
        }
        android.widget.TextView ipTv = null;
        android.view.View rightmostView = timeTv;
        int[] timeOff = relativeOffset(timeTv, containerParent);
        int leftmostX = (timeOff != null) ? timeOff[0] : 0;
        int rightmostRight = (timeOff != null) ? (timeOff[0] + timeTv.getWidth()) : -1;
        int timeCenterY = (timeOff != null) ? (timeOff[1] + timeTv.getHeight() / 2) : -1;
        for (int i = 0; i < siblings.size(); i++) {
            android.widget.TextView s = siblings.get(i);
            String st = s.getText().toString().trim();
            if (st.contains("不喜欢")) continue;
            int[] so = relativeOffset(s, containerParent);
            if (so == null || so[0] >= dislikeBoundaryX) continue;
            // 仅考虑与发帖时间处于同一水平行的元素
            if (timeCenterY >= 0 && Math.abs((so[1] + s.getHeight() / 2) - timeCenterY) > BatchImagePicker.dp(timeTv.getContext(), 16)) {
                continue;
            }
            if (so[0] < leftmostX) {
                leftmostX = so[0];
            }
            // IP 必在时间文本右侧，排除左侧独立的「编辑于」前缀与声明标签
            if (ipTv == null && (timeOff == null || so[0] >= timeOff[0])
                    && !st.contains("原创") && !st.contains("拍摄")
                    && !st.contains("AI") && !st.contains("编辑")) {
                ipTv = s;
            }
            int r = so[0] + s.getWidth();
            if (r > rightmostRight) {
                rightmostRight = r;
                rightmostView = s;
            }
        }
        // 检查最右侧非文字元素（如「已声明原创」右侧小箭头）
        if (scanRoot != null && rightmostView != timeTv && rightmostView.getParent() instanceof android.view.ViewGroup) {
            android.view.ViewGroup rightGroup = (android.view.ViewGroup) rightmostView.getParent();
            for (int i = 0; i < rightGroup.getChildCount(); i++) {
                android.view.View c = rightGroup.getChildAt(i);
                if (c == null || c.getVisibility() != android.view.View.VISIBLE) continue;
                int[] co = relativeOffset(c, containerParent);
                if (co == null || co[0] >= dislikeBoundaryX) continue;
                int r = co[0] + c.getWidth();
                if (r > rightmostRight) {
                    rightmostRight = r;
                    rightmostView = c;
                }
            }
        }

        android.view.View kittView = findKittChild(containerParent);
        String ipText = ipTv == null ? "" : ipTv.getText().toString().trim();
        if (ipText.isEmpty()) {
            java.util.regex.Matcher pm = P_PUBLISH_TIME.matcher(timeText);
            if (pm.matches() && pm.group(3) != null) {
                ipText = pm.group(3).trim();
            }
        }
        boolean featureOn = UpdatePrompt.isDisabledBadgeEnabled(timeTv.getContext());
        boolean disabled = featureOn && lookupKittDownloadDisabled(timeText, ipText);
        android.view.View existing = containerParent.findViewById(BADGE_VIEW_ID);
        if (!disabled) {
            if (existing != null) existing.setVisibility(android.view.View.GONE);
            restoreKittTopMargin(kittView);
            return;
        }

        if (timeTv.getWidth() == 0 || timeTv.isLayoutRequested()) {
            if (retryCount < 2) {
                timeTv.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (!isViewAttached(timeTv)) return;
                            updateKittDisabledBadge(timeTv, containerParent, retryCount + 1);
                        } catch (Throwable ignored) {}
                    }
                }, retryCount == 0 ? 100L : 250L);
                return;
            }
            if (timeTv.getWidth() == 0) return;
        }

        if (timeOff == null) return;
        int[] rightOff = relativeOffset(rightmostView, containerParent);
        if (rightOff == null) {
            rightOff = timeOff;
            rightmostView = timeTv;
        }
        int extraTop = 0;
        if (kittView != null) {
            if (!kittView.isLayoutRequested()) {
                int curTopMargin = (kittView.getLayoutParams() instanceof android.view.ViewGroup.MarginLayoutParams)
                    ? ((android.view.ViewGroup.MarginLayoutParams) kittView.getLayoutParams()).topMargin : 0;
                extraTop = Math.max(0, curTopMargin - getOrigKittTopMargin(kittView));
                kittView.setTag(TAG_LAID_OUT_EXTRA, Integer.valueOf(extraTop));
            } else {
                Object laid = kittView.getTag(TAG_LAID_OUT_EXTRA);
                if (laid instanceof Integer) {
                    extraTop = Math.max(0, ((Integer) laid).intValue());
                }
            }
        }
        int baseTimeTop = Math.max(0, timeOff[1] - extraTop);

        android.content.Context ctx = timeTv.getContext();
        android.widget.TextView badge;
        if (existing instanceof android.widget.TextView) {
            badge = (android.widget.TextView) existing;
        } else {
            badge = new android.widget.TextView(ctx);
            badge.setId(BADGE_VIEW_ID);
            containerParent.addView(badge);
        }
        containerParent.setClipChildren(false);
        containerParent.setClipToPadding(false);

        badge.setTypeface(timeTv.getTypeface());
        badge.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, timeTv.getTextSize());
        badge.setTextColor(timeTv.getTextColors());
        badge.setPaintFlags(timeTv.getPaintFlags());
        badge.setIncludeFontPadding(timeTv.getIncludeFontPadding());
        badge.setGravity(android.view.Gravity.CENTER_VERTICAL);
        badge.setSingleLine(true);
        badge.setEllipsize(android.text.TextUtils.TruncateAt.END);

        float ts = timeTv.getTextSize();
        int padBuf = BatchImagePicker.dp(ctx, 2);
        int fullNeed = Math.round(ts * 1.12f + badge.getPaint().measureText(DISABLED_BADGE_FULL_TEXT)) + padBuf;
        int midNeed = Math.round(ts * 1.12f + badge.getPaint().measureText(DISABLED_BADGE_MID_TEXT)) + padBuf;
        int shortNeed = Math.round(ts * 1.12f + badge.getPaint().measureText(DISABLED_BADGE_TEXT)) + padBuf;
        int iconNeed = Math.round(ts * 0.92f) + padBuf;

        int inlineLeft = rightOff[0] + rightmostView.getWidth() + BatchImagePicker.dp(ctx, 6);
        int tightInlineLeft = rightOff[0] + rightmostView.getWidth() + BatchImagePicker.dp(ctx, 4);
        int rightReserve = BatchImagePicker.dp(ctx, 4);
        int fullAvail = (dislikeLeft < Integer.MAX_VALUE)
            ? (dislikeLeft - inlineLeft - rightReserve)
            : BatchImagePicker.dp(ctx, 180);
        int iconAvail = (dislikeLeft < Integer.MAX_VALUE)
            ? (dislikeLeft - tightInlineLeft - rightReserve)
            : BatchImagePicker.dp(ctx, 180);
        int lineH = timeTv.getHeight() > 0 ? timeTv.getHeight() : android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        int leftMargin;
        int topMargin;
        int maxW;
        if (fullAvail >= fullNeed) {
            // 第1档：同行完整显示「⊘作者已关闭下载」
            sb.append("\uFFFC");
            sb.setSpan(new ProhibitIconSpan(true), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(DISABLED_BADGE_FULL_TEXT);
            leftMargin = inlineLeft;
            topMargin = baseTimeTop;
            maxW = fullAvail;
            restoreKittTopMargin(kittView);
        } else if (fullAvail >= midNeed) {
            // 第2档：同行降级显示「⊘已关闭下载」
            sb.append("\uFFFC");
            sb.setSpan(new ProhibitIconSpan(true), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(DISABLED_BADGE_MID_TEXT);
            leftMargin = inlineLeft;
            topMargin = baseTimeTop;
            maxW = fullAvail;
            restoreKittTopMargin(kittView);
        } else if (fullAvail >= shortNeed) {
            // 第3档：同行降级显示「⊘禁下载」
            sb.append("\uFFFC");
            sb.setSpan(new ProhibitIconSpan(true), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(DISABLED_BADGE_TEXT);
            leftMargin = inlineLeft;
            topMargin = baseTimeTop;
            maxW = fullAvail;
            restoreKittTopMargin(kittView);
        } else if (iconAvail >= iconNeed) {
            // 第4档：同行空间极窄时缩减为仅「⊘」图标，绝不换行
            sb.append("\uFFFC");
            sb.setSpan(new ProhibitIconSpan(false), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            leftMargin = tightInlineLeft;
            topMargin = baseTimeTop;
            maxW = iconAvail;
            restoreKittTopMargin(kittView);
        } else {
            // 第5档：极端双标签占满整行时，将原时间行下移，把完整「⊘作者已关闭下载」放在时间行上方（对齐整行最左边缘）
            sb.append("\uFFFC");
            sb.setSpan(new ProhibitIconSpan(true), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.append(DISABLED_BADGE_FULL_TEXT);
            leftMargin = leftmostX;
            topMargin = baseTimeTop;
            int rowH = timeTv.getHeight() > 0 ? timeTv.getHeight() : BatchImagePicker.dp(ctx, 18);
            maxW = parentW > 0 ? Math.max(BatchImagePicker.dp(ctx, 100), parentW - leftMargin - BatchImagePicker.dp(ctx, 16))
                : BatchImagePicker.dp(ctx, 200);
            if (!setKittExtraTopMargin(kittView, rowH + BatchImagePicker.dp(ctx, 4))) {
                // 无法下移时间行时隐藏徽章，避免与原行文字重叠
                badge.setVisibility(android.view.View.GONE);
                return;
            }
        }
        String badgeRenderKey = sb.toString() + ":" + maxW + ":" + timeTv.getCurrentTextColor();
        if (!badgeRenderKey.equals(badge.getTag(TAG_BADGE_RENDER_KEY))) {
            badge.setTag(TAG_BADGE_RENDER_KEY, badgeRenderKey);
            badge.setText(sb);
        }

        android.view.ViewGroup.LayoutParams curLp = badge.getLayoutParams();
        boolean lpChanged = !(curLp instanceof android.widget.FrameLayout.LayoutParams)
            || ((android.widget.FrameLayout.LayoutParams) curLp).leftMargin != leftMargin
            || ((android.widget.FrameLayout.LayoutParams) curLp).topMargin != topMargin
            || curLp.height != lineH;
        if (lpChanged) {
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, lineH,
                android.view.Gravity.TOP | android.view.Gravity.START);
            lp.leftMargin = leftMargin;
            lp.topMargin = topMargin;
            badge.setLayoutParams(lp);
        }
        badge.setMaxWidth(maxW);
        if (badge.getVisibility() != android.view.View.VISIBLE) {
            badge.setVisibility(android.view.View.VISIBLE);
        }
        if (containerParent.getChildCount() > 0
                && containerParent.getChildAt(containerParent.getChildCount() - 1) != badge) {
            badge.bringToFront();
        }
    }

    private static boolean lookupDownloadDisabled(long j, long j2, String ip) {
        Boolean threadFlag = sThreadBindDisabled.get();
        if (threadFlag != null) return threadFlag.booleanValue();
        String ipNorm = ip == null ? "" : ip.trim();
        long s1 = j > 100000000000L ? (j / 1000L) : j;
        long s2 = j2 > 100000000000L ? (j2 / 1000L) : j2;
        String[] keys = new String[]{
            s1 > 0L ? ("ti:" + s1 + "|" + ipNorm) : null,
            s2 > 0L ? ("ui:" + s2 + "|" + ipNorm) : null,
            (s1 > 0L && s2 == 0L) ? ("ui:" + s1 + "|" + ipNorm) : null,
            s1 > 0L ? ("t:" + s1) : null,
            s2 > 0L ? ("u:" + s2) : null,
            (s1 > 0L && s2 == 0L) ? ("u:" + s1) : null,
        };
        for (String k : keys) {
            if (k == null) continue;
            Boolean v = sDisabledByTimeKey.get(k);
            if (v != null) return v.booleanValue();
        }
        return false;
    }

    private static boolean readBoolField(Object obj, String fieldName) {
        if (obj == null) return false;
        try {
            Object v = XposedHelpers.getObjectField(obj, fieldName);
            return Boolean.TRUE.equals(v);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isAuthorDownloadDisabled(Object noteFeed) {
        if (noteFeed == null) return false;
        try {
            Object cfg = XposedHelpers.getObjectField(noteFeed, "mediaSaveConfig");
            if (cfg != null && readBoolField(cfg, "disableSaveMedia")) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            Object switches = XposedHelpers.getObjectField(noteFeed, "functionSwitch");
            if (switches instanceof List) {
                for (Object item : (List<?>) switches) {
                    if (item == null) continue;
                    String type = safeStrField(item, "type");
                    if ("image_download".equals(type) || "video_download".equals(type)) {
                        Object en = XposedHelpers.getObjectField(item, "enable");
                        if (Boolean.FALSE.equals(en)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            Object shareInfo = XposedHelpers.getObjectField(noteFeed, "shareInfo");
            if (shareInfo != null) {
                Object entries = XposedHelpers.getObjectField(shareInfo, "functionEntries");
                if (entries instanceof List) {
                    for (Object item : (List<?>) entries) {
                        if (item == null) continue;
                        String type = safeStrField(item, "type");
                        if ("image_download".equals(type) || "video_download".equals(type)) {
                            if (readBoolField(item, "disable")) {
                                return true;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    static void recordNoteDownloadState(Object noteFeed) {
        if (noteFeed == null) return;
        try {
            boolean disabled = isAuthorDownloadDisabled(noteFeed);
            long tSec = 0L;
            long uSec = 0L;
            try { tSec = parseUnixSeconds(XposedHelpers.getObjectField(noteFeed, "time")); } catch (Throwable ignored) {}
            try { uSec = parseUnixSeconds(XposedHelpers.getObjectField(noteFeed, "lastUpdateTime")); } catch (Throwable ignored) {}
            if (tSec <= 0L || uSec <= 0L) {
                try {
                    Object nt = XposedHelpers.getObjectField(noteFeed, "noteTime");
                    if (nt != null) {
                        if (tSec <= 0L) tSec = parseUnixSeconds(XposedHelpers.getObjectField(nt, "createTime"));
                        if (uSec <= 0L) uSec = parseUnixSeconds(XposedHelpers.getObjectField(nt, "updateTime"));
                    }
                } catch (Throwable ignored) {}
            }
            String ip = safeStrField(noteFeed, "ipLocation");
            putTimeState(tSec, uSec, ip, disabled);
            if (disabled) {
                String nid = safeStrField(noteFeed, "id");
                XposedBridge.log("[xhs-savefix] note download disabled detected: id=" + nid
                    + " t=" + tSec + " u=" + uSec + " ip=" + (ip == null ? "" : ip));
            }
        } catch (Throwable ignored) {}
    }

    static void recordDisabledFromApiJson(String body) {
        if (body == null || body.isEmpty()) return;
        if (!body.contains("\"disable_save\"")
                && !body.contains("\"function_switch\"")
                && !body.contains("\"function_entries\"")) {
            return;
        }
        try {
            org.json.JSONObject root = new org.json.JSONObject(body);
            boolean[] anyChanged = {false};
            scanJsonForDownloadState(root, 0, anyChanged);
            if (anyChanged[0]) {
                refreshActiveDisabledBadges();
            }
        } catch (Throwable ignored) {}
    }

    private static void scanJsonForDownloadState(Object node, int depth, boolean[] anyChanged) {
        if (node == null || depth > 10) return;
        if (node instanceof org.json.JSONObject) {
            org.json.JSONObject obj = (org.json.JSONObject) node;
            boolean hasTime = obj.has("time") || obj.has("create_time")
                || obj.has("last_update_time") || obj.has("update_time");
            boolean hasFlags = obj.has("media_save_config") || obj.has("function_switch") || obj.has("share_info");
            if (hasTime && hasFlags) {
                boolean disabled = false;
                org.json.JSONObject msc = obj.optJSONObject("media_save_config");
                if (msc != null && msc.optBoolean("disable_save", false)) {
                    disabled = true;
                }
                if (!disabled) {
                    org.json.JSONArray fs = obj.optJSONArray("function_switch");
                    if (fs != null) {
                        for (int i = 0; i < fs.length(); i++) {
                            org.json.JSONObject sw = fs.optJSONObject(i);
                            if (sw == null) continue;
                            String type = sw.optString("type", "");
                            if (("image_download".equals(type) || "video_download".equals(type))
                                    && sw.has("enable") && !sw.optBoolean("enable", true)) {
                                disabled = true;
                                break;
                            }
                        }
                    }
                }
                if (!disabled) {
                    org.json.JSONObject si = obj.optJSONObject("share_info");
                    org.json.JSONArray fe = si == null ? null : si.optJSONArray("function_entries");
                    if (fe != null) {
                        for (int i = 0; i < fe.length(); i++) {
                            org.json.JSONObject en = fe.optJSONObject(i);
                            if (en == null) continue;
                            String type = en.optString("type", "");
                            if (("image_download".equals(type) || "video_download".equals(type))
                                    && en.optBoolean("disable", false)) {
                                disabled = true;
                                break;
                            }
                        }
                    }
                }
                long tSec = parseUnixSeconds(obj.opt("time"));
                if (tSec <= 0L) tSec = parseUnixSeconds(obj.opt("create_time"));
                long uSec = parseUnixSeconds(obj.opt("last_update_time"));
                if (uSec <= 0L) uSec = parseUnixSeconds(obj.opt("update_time"));
                String ip = obj.optString("ip_location", "");
                if (putTimeState(tSec, uSec, ip, disabled, false)) {
                    anyChanged[0] = true;
                }
                if (disabled) {
                    XposedBridge.log("[xhs-savefix] api note download disabled detected: id="
                        + obj.optString("id", "") + " t=" + tSec + " u=" + uSec + " ip=" + ip);
                }
            }
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                Object child = obj.opt(k);
                if (child instanceof org.json.JSONObject || child instanceof org.json.JSONArray) {
                    scanJsonForDownloadState(child, depth + 1, anyChanged);
                }
            }
        } else if (node instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                Object child = arr.opt(i);
                if (child instanceof org.json.JSONObject || child instanceof org.json.JSONArray) {
                    scanJsonForDownloadState(child, depth + 1, anyChanged);
                }
            }
        }
    }

    private static final class ProhibitIconSpan extends android.text.style.ReplacementSpan {
        private final boolean trailingSpace;

        ProhibitIconSpan() {
            this(true);
        }

        ProhibitIconSpan(boolean trailingSpace) {
            this.trailingSpace = trailingSpace;
        }

        @Override
        public int getSize(android.graphics.Paint paint, CharSequence text, int start, int end,
                           android.graphics.Paint.FontMetricsInt fm) {
            float ts = paint.getTextSize();
            return Math.round(ts * (trailingSpace ? 1.12f : 0.92f));
        }

        private final android.graphics.Paint iconPaint =
            new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        @Override
        public void draw(android.graphics.Canvas canvas, CharSequence text, int start, int end,
                         float x, int top, int y, int bottom, android.graphics.Paint paint) {
            float ts = paint.getTextSize();
            float dia = ts * 0.86f;
            float stroke = Math.max(1.3f, dia * 0.115f);
            float r = (dia - stroke) / 2f;
            android.graphics.Paint.FontMetrics fm = paint.getFontMetrics();
            float cy = y + (fm.ascent + fm.descent) / 2f;
            float cx = x + dia / 2f;

            iconPaint.setColor(paint.getColor());
            iconPaint.setStyle(android.graphics.Paint.Style.STROKE);
            iconPaint.setStrokeWidth(stroke);
            iconPaint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            canvas.drawCircle(cx, cy, r, iconPaint);
            float d = r * 0.707f;
            canvas.drawLine(cx - d, cy - d, cx + d, cy + d, iconPaint);
        }
    }

    private void hookDownloadDisabledBadge(XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader cl = lpparam.classLoader;

        // 1) 从 Parcelable 反序列化处捕获 NoteFeed 原始下载权限标志（优先读 CREATOR.getClass()，回退 NoteFeed$a）
        try {
            Class<?> creatorCls = null;
            try {
                Class<?> nfCls = cl.loadClass("com.xingin.entities.notedetail.NoteFeed");
                Object creator = nfCls.getField("CREATOR").get(null);
                if (creator != null) creatorCls = creator.getClass();
            } catch (Throwable ignored) {}
            if (creatorCls == null) {
                creatorCls = cl.loadClass("com.xingin.entities.notedetail.NoteFeed$a");
            }
            Method cfp = creatorCls.getDeclaredMethod("createFromParcel", android.os.Parcel.class);
            XposedBridge.hookMethod(cfp, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!UpdatePrompt.isDisabledBadgeEnabledCached()) return;
                    Object res = param.getResult();
                    if (res != null) recordNoteDownloadState(res);
                }
            });
            XposedBridge.log("[xhs-savefix] hooked " + creatorCls.getName() + ".createFromParcel (disabled badge)");
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook NoteFeed CREATOR.createFromParcel failed (non-fatal): " + t);
        }

        // 2) 图文详情页 NoteDetailNKIPresenter$c (9.60.1) / $d (9.56.0) + 内部类结构回退
        XC_MethodHook nkiAcceptHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!UpdatePrompt.isDisabledBadgeEnabledCached()) return;
                try {
                    Object arg = (param.args != null && param.args.length > 0) ? param.args[0] : null;
                    if (arg == null) return;
                    Object val = null;
                    try {
                        val = XposedHelpers.getObjectField(arg, "value");
                    } catch (Throwable ignored) {
                        val = arg;
                    }
                    if (val != null) {
                        Object nf = null;
                        try {
                            nf = XposedHelpers.getObjectField(val, "a");
                        } catch (Throwable ignored) {}
                        if (nf != null && nf.getClass().getName().endsWith("NoteFeed")) {
                            recordNoteDownloadState(nf);
                            sThreadBindDisabled.set(Boolean.valueOf(isAuthorDownloadDisabled(nf)));
                        }
                    }
                } catch (Throwable ignored) {}
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sThreadBindDisabled.remove();
            }
        };
        boolean nkiHooked = false;
        for (final String nkiCls : new String[]{
                "com.xingin.matrix.notedetail.v3.nki.NoteDetailNKIPresenter$c",
                "com.xingin.matrix.notedetail.v3.nki.NoteDetailNKIPresenter$d"}) {
            try {
                XposedHelpers.findAndHookMethod(nkiCls, cl, "accept", Object.class, nkiAcceptHook);
                XposedBridge.log("[xhs-savefix] hooked " + nkiCls + ".accept (disabled badge)");
                nkiHooked = true;
                break;
            } catch (Throwable t) {
                XposedBridge.log("[xhs-savefix] hook " + nkiCls + ".accept failed (non-fatal): " + t);
            }
        }
        if (!nkiHooked) {
            try {
                Class<?> outerCls = cl.loadClass("com.xingin.matrix.notedetail.v3.nki.NoteDetailNKIPresenter");
                int cnt = 0;
                for (Class<?> inner : outerCls.getDeclaredClasses()) {
                    try {
                        Method m = inner.getDeclaredMethod("accept", Object.class);
                        XposedBridge.hookMethod(m, nkiAcceptHook);
                        cnt++;
                    } catch (NoSuchMethodException ignored) {}
                }
                if (cnt > 0) {
                    XposedBridge.log("[xhs-savefix] hooked NoteDetailNKIPresenter inner accept methods=" + cnt);
                }
            } catch (Throwable ignored) {}
        }

        // 3) 视频详情页 VideoNoteContentView: 绑定时间前记录当前 NoteFeed 状态
        try {
            Class<?> videoCls = XposedHelpers.findClass(
                "com.xingin.matrix.detail.item.video.content.VideoNoteContentView", cl);
            XC_MethodHook vHook = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!UpdatePrompt.isDisabledBadgeEnabledCached()) return;
                    if (param.args == null) return;
                    for (Object a : param.args) {
                        if (a != null && "com.xingin.entities.notedetail.NoteFeed".equals(a.getClass().getName())) {
                            recordNoteDownloadState(a);
                            sThreadBindDisabled.set(Boolean.valueOf(isAuthorDownloadDisabled(a)));
                            break;
                        }
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sThreadBindDisabled.remove();
                }
            };
            int vCount = 0;
            for (Method m : videoCls.getDeclaredMethods()) {
                Class<?>[] pts = m.getParameterTypes();
                boolean hasTv = false;
                boolean hasNf = false;
                for (Class<?> pt : pts) {
                    String pn = pt.getName();
                    if ("com.xingin.matrix.widget.TimeSwitchTextView".equals(pn)) hasTv = true;
                    if ("com.xingin.entities.notedetail.NoteFeed".equals(pn)) hasNf = true;
                }
                if (hasTv && hasNf) {
                    XposedBridge.hookMethod(m, vHook);
                    vCount++;
                }
            }
            XposedBridge.log("[xhs-savefix] hooked VideoNoteContentView time methods=" + vCount);
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook VideoNoteContentView failed (non-fatal): " + t);
        }

        // 4) TimeSwitchTextView.c(long, long, String, Privacy)（回退按 (long,long,String,...) 签名扫描）
        try {
            Class<?> tsCls = cl.loadClass("com.xingin.matrix.widget.TimeSwitchTextView");
            Method tsMethod = null;
            try {
                Class<?> privCls = cl.loadClass("com.xingin.entities.Privacy");
                tsMethod = tsCls.getDeclaredMethod("c", long.class, long.class, String.class, privCls);
            } catch (Throwable ignored) {}
            if (tsMethod == null) {
                for (Method m : tsCls.getDeclaredMethods()) {
                    if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length >= 3 && pts[0] == long.class && pts[1] == long.class && pts[2] == String.class) {
                        tsMethod = m;
                        break;
                    }
                }
            }
            if (tsMethod != null) {
                XposedBridge.hookMethod(tsMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!(param.thisObject instanceof android.widget.TextView)) return;
                            Object[] args = param.args;
                            if (args == null || args.length < 3) return;
                            long j = ((Long) args[0]).longValue();
                            long j2 = ((Long) args[1]).longValue();
                            String ip = args[2] instanceof String ? (String) args[2] : "";
                            android.widget.TextView tv = (android.widget.TextView) param.thisObject;
                            if (!UpdatePrompt.isDisabledBadgeEnabledCached()) return;
                            CharSequence cur = tv.getText();
                            if (cur == null || cur.length() == 0) return;
                            if (hasDisabledBadgeText(cur)) return;
                            Object oldGenObj = tv.getTag(TAG_TS_GEN);
                            int nextGen = (oldGenObj instanceof Integer ? ((Integer) oldGenObj).intValue() : 0) + 1;
                            tv.setTag(TAG_TS_GEN, Integer.valueOf(nextGen));
                            registerActiveTimeSwitchView(tv, cur, j, j2, ip);
                            applyTimeSwitchBadge(tv, cur, j, j2, ip, nextGen, false);
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-savefix] TimeSwitchTextView badge err: " + t);
                        }
                    }
                });
                XposedBridge.log("[xhs-savefix] hooked TimeSwitchTextView." + tsMethod.getName() + " (disabled badge)");
            } else {
                XposedBridge.log("[xhs-savefix] TimeSwitchTextView time method not found (non-fatal)");
            }
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook TimeSwitchTextView failed (non-fatal): " + t);
        }

        // 5) TextTokenCustomView.setText (9.60.1 xycanvas/kitt 图文详情页发帖时间+IP 行)
        try {
            XposedHelpers.findAndHookMethod(
                "com.xingin.xhstheme.view.texttoken.view.TextTokenCustomView", cl,
                "setText", CharSequence.class, android.widget.TextView.BufferType.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!(param.thisObject instanceof android.widget.TextView)) return;
                            final android.widget.TextView tv = (android.widget.TextView) param.thisObject;
                            final boolean wasTimeTv = Boolean.TRUE.equals(tv.getTag(TAG_KITT_TIME_TV));
                            boolean featureOn = UpdatePrompt.isDisabledBadgeEnabledCached();
                            if (!featureOn || param.args == null || param.args.length < 1 || param.args[0] == null) {
                                if (wasTimeTv) {
                                    clearKittBadgeForTv(tv);
                                }
                                return;
                            }
                            CharSequence rawArg = param.args[0] instanceof CharSequence ? (CharSequence) param.args[0] : null;
                            if (!wasTimeTv && rawArg != null && rawArg.length() > 36) return;
                            if (!wasTimeTv && rawArg != null && rawArg.length() >= 2) {
                                char c0 = rawArg.charAt(0);
                                boolean maybeTime = (c0 >= '0' && c0 <= '9')
                                    || c0 == '编' || c0 == '今' || c0 == '昨' || c0 == '前' || c0 == '刚';
                                if (!maybeTime) return;
                            }
                            android.app.Activity act = BatchImagePicker.findActivity(tv.getContext());
                            if (act != null && act.getClass().getName().endsWith("IndexActivityV2")) return;
                            String txt = param.args[0].toString().trim();
                            if (!isPublishTimeText(txt)) {
                                if (wasTimeTv) {
                                    clearKittBadgeForTv(tv);
                                }
                                return;
                            }

                            // 异步查找并挂载（避免 setText 阶段 DslKittContainer 尚未 attach 到父 FrameLayout）
                            tv.post(new Runnable() {
                                private int attempts = 0;

                                @Override
                                public void run() {
                                    try {
                                        if (!isViewAttached(tv)) return;
                                        CharSequence curCs = tv.getText();
                                        if (curCs == null || !isPublishTimeText(curCs.toString().trim())) return;
                                        android.view.View kittContainer = null;
                                        android.view.ViewParent p = tv.getParent();
                                        int hops = 0;
                                        while (p != null && hops < 12) {
                                            String cn = p.getClass().getName();
                                            if (cn.contains("NoteDetailUnderContentWidgetAreaView")
                                                    || cn.contains("CommentItemView")
                                                    || cn.contains("SubComment")) {
                                                tv.setTag(TAG_KITT_TIME_TV, null);
                                                return;
                                            }
                                            if ("com.xingin.android.xycanvas.kitt.DslKittContainer".equals(cn)
                                                    && p instanceof android.view.View) {
                                                kittContainer = (android.view.View) p;
                                                break;
                                            }
                                            p = p.getParent();
                                            hops++;
                                        }
                                        if (kittContainer == null) {
                                            boolean hitScrollRoot = false;
                                            android.view.ViewParent sp = tv.getParent();
                                            for (int sh = 0; sp != null && sh < 12; sh++, sp = sp.getParent()) {
                                                String scn = sp.getClass().getName();
                                                if (scn.contains("RecyclerView") || scn.contains("ListView")
                                                        || scn.contains("ScrollView")) {
                                                    hitScrollRoot = true;
                                                    break;
                                                }
                                            }
                                            if (!hitScrollRoot && attempts++ < 2) {
                                                tv.postDelayed(this, attempts == 1 ? 100L : 250L);
                                            }
                                            return;
                                        }
                                        tv.setTag(TAG_KITT_TIME_TV, Boolean.TRUE);
                                        android.view.ViewParent kp = kittContainer.getParent();
                                        if (!(kp instanceof android.widget.FrameLayout)) return;
                                        android.widget.FrameLayout containerParent = (android.widget.FrameLayout) kp;
                                        registerActiveKittView(tv, containerParent);
                                        updateKittDisabledBadge(tv, containerParent, 0);
                                    } catch (Throwable ignored) {}
                                }
                            });
                        } catch (Throwable t) {
                            XposedBridge.log("[xhs-savefix] TextTokenCustomView badge err: " + t);
                        }
                    }
                });
            XposedBridge.log("[xhs-savefix] hooked TextTokenCustomView.setText (kitt disabled badge)");
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook TextTokenCustomView.setText failed (non-fatal): " + t);
        }
    }

    private static void clearKittBadgeForTv(android.widget.TextView tv) {
        if (tv == null) return;
        tv.setTag(TAG_KITT_TIME_TV, null);
        android.view.ViewParent p = tv.getParent();
        int hops = 0;
        while (p != null && hops < 12) {
            if ("com.xingin.android.xycanvas.kitt.DslKittContainer".equals(p.getClass().getName())
                    && p instanceof android.view.View) {
                android.view.View kittC = (android.view.View) p;
                restoreKittTopMargin(kittC);
                if (kittC.getParent() instanceof android.view.ViewGroup) {
                    android.view.View oldBadge = ((android.view.ViewGroup) kittC.getParent()).findViewById(BADGE_VIEW_ID);
                    if (oldBadge != null) oldBadge.setVisibility(android.view.View.GONE);
                }
                break;
            }
            p = p.getParent();
            hops++;
        }
    }

    private void maybeCapture(Object request, Object response, String url, int code,
                              String peekedBody, Method[] okMethods) throws Throwable {
        boolean hit = matches(url);
        if (!hit) {
            // PROBE 模式:白名单外的 /api/sns/ 请求只记 url(不含 body),用于发现新接口路径。
            if (isProbe() && url.contains("/api/sns/")) {
                int c = code >= 0 ? code : ((Integer) XposedHelpers.callMethod(response, "code")).intValue();
                writeUrl(url, c);
            }
            return;
        }

        int finalCode = code;
        if (finalCode < 0) {
            Method mCode = okMethods[5];
            if (mCode == null) {
                mCode = response.getClass().getMethod("code");
                okMethods[5] = mCode;
            }
            finalCode = ((Integer) mCode.invoke(response)).intValue();
        }

        String body = peekedBody;
        if (body == null) {
            Method mPeek = okMethods[6];
            if (mPeek == null) {
                mPeek = response.getClass().getMethod("peekBody", long.class);
                okMethods[6] = mPeek;
            }
            Object peek = mPeek.invoke(response, Long.valueOf(MAX_BODY));
            if (peek != null) {
                Method mStr = okMethods[7];
                if (mStr == null) {
                    mStr = peek.getClass().getMethod("string");
                    okMethods[7] = mStr;
                }
                body = (String) mStr.invoke(peek);
            }
        }
        if (body == null || body.isEmpty()) return;

        Method mMethod = okMethods[4];
        if (mMethod == null) {
            mMethod = request.getClass().getMethod("method");
            okMethods[4] = mMethod;
        }
        String method = String.valueOf(mMethod.invoke(request));
        writeLine(buildJson(method, url, finalCode, body));
        // 楼中楼自动展开:主评论分页落盘后,把 sub_has_more 的楼排队拉全
        if (url.contains("/note/comment/list")) {
            autoExpandSubComments(url, body);
        }
    }

    private static boolean matches(String url) {
        for (String k : HARVEST_KEYS) if (url.contains(k)) return true;
        return false;
    }

    private static boolean isOff() {
        long now = System.currentTimeMillis();
        if (now - sOffCacheMs < 5000L) return sOffCacheVal;
        boolean v = new File(OUT_DIR_PRIMARY, "OFF").exists()
            || new File(OUT_DIR_FALLBACK, "OFF").exists();
        sOffCacheVal = v;
        sOffCacheMs = now;
        return v;
    }

    private static boolean isProbe() {
        long now = System.currentTimeMillis();
        if (now - sProbeCacheMs < 5000L) return sProbeCacheVal;
        boolean v = new File(OUT_DIR_PRIMARY, "PROBE").exists()
            || new File(OUT_DIR_FALLBACK, "PROBE").exists();
        sProbeCacheVal = v;
        sProbeCacheMs = now;
        return v;
    }

    // 探测:把去掉 query 的接口路径去重记到 urls.log(同目录),便于发现 search/user、用户简介、关注列表等 path。
    private static final java.util.Set<String> SEEN_PATHS =
        java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private static void writeUrl(String url, int code) {
        int q = url.indexOf('?');
        String path = q >= 0 ? url.substring(0, q) : url;
        if (!SEEN_PATHS.add(path)) return; // 每个 path 只记一次
        File out = resolveOutFile();
        if (out == null) return;
        File log = new File(out.getParentFile(), "urls.log");
        synchronized (WRITE_LOCK) {
            try (FileOutputStream fos = new FileOutputStream(log, true);
                 Writer w = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                w.write(code + " " + path + "\n");
            } catch (Throwable t) {
                XposedBridge.log("[xhs-harvest] url log failed: " + t);
            }
        }
    }

    // 一行 ndjson:{"ts","method","url","code","body":<原始响应字符串>}
    private static String buildJson(String method, String url, int code, String body) {
        StringBuilder sb = new StringBuilder(body.length() + 128);
        sb.append("{\"ts\":").append(System.currentTimeMillis()).append(",\"method\":\"");
        appendEscaped(sb, method);
        sb.append("\",\"url\":\"");
        appendEscaped(sb, url);
        sb.append("\",\"code\":").append(code).append(",\"body\":\"");
        appendEscaped(sb, body);
        sb.append("\"}");
        return sb.toString();
    }

    private static void writeLine(String line) {
        File out = resolveOutFile();
        if (out == null) return;
        synchronized (WRITE_LOCK) {
            try (FileOutputStream fos = new FileOutputStream(out, true);
                 Writer w = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                w.write(line);
                w.write('\n');
            } catch (Throwable t) {
                XposedBridge.log("[xhs-harvest] write failed: " + t);
            }
        }
    }

    private static File resolveOutFile() {
        File f = resolvedOutFile;
        if (f != null) return f;
        synchronized (WRITE_LOCK) {
            if (resolvedOutFile != null) return resolvedOutFile;
            for (File dir : new File[]{OUT_DIR_PRIMARY, OUT_DIR_FALLBACK}) {
                try {
                    if (!dir.exists()) dir.mkdirs();
                    File cand = new File(dir, "notes.ndjson");
                    // 试写一次确认可写
                    try (FileOutputStream t = new FileOutputStream(cand, true)) {
                        // ok
                    }
                    resolvedOutFile = cand;
                    XposedBridge.log("[xhs-harvest] output -> " + cand.getAbsolutePath());
                    return cand;
                } catch (Throwable ignore) {
                    // 换下一个候选
                }
            }
            XposedBridge.log("[xhs-harvest] no writable output dir, capture disabled");
            return null;
        }
    }

    private static void appendEscaped(StringBuilder b, String s) {
        if (s == null) return;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n");  break;
                case '\r': b.append("\\r");  break;
                case '\t': b.append("\\t");  break;
                default:
                    if (c < 0x20) b.append(String.format(java.util.Locale.US, "\\u%04x", Integer.valueOf(c)));
                    else b.append(c);
            }
        }
    }

    // ---------- 1.11 评论区图片 / 动图 / 表情包无水印原图保存（零混淆类名） ----------

    private static final int TAG_COMMENT_SAVE_INJECTED = 0x58534620;

    private static final class CommentPanelMedia {
        final List<BatchImagePicker.ImgItem> items;
        final boolean hasSticker;

        CommentPanelMedia(List<BatchImagePicker.ImgItem> items, boolean hasSticker) {
            this.items = items;
            this.hasSticker = hasSticker;
        }
    }

    private static final java.util.WeakHashMap<android.app.Dialog, CommentPanelMedia> sCommentDialogMedia =
        new java.util.WeakHashMap<>();
    private static final java.util.WeakHashMap<android.view.View, CommentPanelMedia> sCommentViewMedia =
        new java.util.WeakHashMap<>();
    private static final java.util.concurrent.atomic.AtomicBoolean sCommentPanelBuilderHooked =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean sShareProxyImplHooked =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final Object sPendingCommentLock = new Object();
    private static CommentPanelMedia sPendingCommentShareMedia = null;
    private static long sPendingCommentShareTs = 0L;

    private static CommentPanelMedia recordPendingCommentMediaFromArgs(String src, Object[] args) {
        if (args == null) return null;
        Object cmtInfo = null;
        for (int ai = 0; ai < args.length && cmtInfo == null; ai++) {
            cmtInfo = findCommentInfoByBfs(args[ai]);
        }
        if (cmtInfo == null) {
            XposedBridge.log("[xhs-savefix] " + src + ": CommentCommentInfo not found in args");
            return null;
        }
        CommentPanelMedia media = extractCommentMedia(cmtInfo);
        if (media == null || media.items.isEmpty()) {
            clearPendingCommentShareMedia();
            return null;
        }
        synchronized (sPendingCommentLock) {
            sPendingCommentShareMedia = media;
            sPendingCommentShareTs = android.os.SystemClock.uptimeMillis();
        }
        final CommentPanelMedia capturedMedia = media;
        BatchSaveProgress.postDelayed(new Runnable() {
            @Override
            public void run() {
                clearPendingCommentShareMedia(capturedMedia);
            }
        }, 800L);
        XposedBridge.log("[xhs-savefix] " + src + ": captured comment media items="
            + media.items.size() + " sticker=" + media.hasSticker);
        return media;
    }

    private static void clearPendingCommentShareMedia() {
        synchronized (sPendingCommentLock) {
            sPendingCommentShareMedia = null;
            sPendingCommentShareTs = 0L;
        }
    }

    private static void clearPendingCommentShareMedia(CommentPanelMedia expected) {
        if (expected == null) return;
        synchronized (sPendingCommentLock) {
            if (sPendingCommentShareMedia == expected) {
                sPendingCommentShareMedia = null;
                sPendingCommentShareTs = 0L;
            }
        }
    }

    private static CommentPanelMedia peekPendingCommentShareMedia() {
        synchronized (sPendingCommentLock) {
            if (sPendingCommentShareMedia != null
                    && (android.os.SystemClock.uptimeMillis() - sPendingCommentShareTs) <= 1000L) {
                return sPendingCommentShareMedia;
            }
            sPendingCommentShareMedia = null;
            sPendingCommentShareTs = 0L;
            return null;
        }
    }

    private static boolean consumePendingCommentShareMedia(CommentPanelMedia expected) {
        synchronized (sPendingCommentLock) {
            if (expected != null && sPendingCommentShareMedia == expected
                    && (android.os.SystemClock.uptimeMillis() - sPendingCommentShareTs) <= 1000L) {
                sPendingCommentShareMedia = null;
                sPendingCommentShareTs = 0L;
                return true;
            }
            return false;
        }
    }

    private static boolean hookCommentPanelBuilderClass(Class<?> cls) {
        if (cls == null) return false;
        java.lang.reflect.Method target = null;
        try {
            java.lang.reflect.Method[] ms = cls.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                java.lang.reflect.Method m = ms[i];
                if (java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                if (!android.view.View.class.isAssignableFrom(m.getReturnType())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length != 1 || !pts[0].isInterface()) continue;
                try {
                    java.lang.reflect.Method gc = pts[0].getMethod("getContext");
                    if (android.content.Context.class.isAssignableFrom(gc.getReturnType())) {
                        target = m;
                        break;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
            return false;
        }
        if (target == null) return false;
        if (!sCommentPanelBuilderHooked.compareAndSet(false, true)) return true;
        try {
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object res = param.getResult();
                        if (!(res instanceof android.view.View)) return;
                        Object cmtInfo = findCommentInfoByBfs(param.thisObject);
                        if (cmtInfo == null) return;
                        CommentPanelMedia media = extractCommentMedia(cmtInfo);
                        if (media != null && !media.items.isEmpty()) {
                            synchronized (sCommentViewMedia) {
                                sCommentViewMedia.put((android.view.View) res, media);
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            });
            XposedBridge.log("[xhs-savefix] hooked comment panel builder: "
                + cls.getName() + "." + target.getName());
            return true;
        } catch (Throwable t) {
            sCommentPanelBuilderHooked.set(false);
            XposedBridge.log("[xhs-savefix] hook comment panel builder failed: " + t);
            return false;
        }
    }

    private static void hookCommentPanelBinding(final ClassLoader cl, final String clsName, final boolean isNewBinding) {
        try {
            Class<?> bCls = cl.loadClass(clsName);
            java.lang.reflect.Constructor<?>[] ctors = bCls.getDeclaredConstructors();
            for (int i = 0; i < ctors.length; i++) {
                XposedBridge.hookMethod(ctors[i], new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args == null || param.args.length < (isNewBinding ? 2 : 1)) return;
                            if (!(param.args[0] instanceof android.view.View)) return;
                            android.view.View rootView = (android.view.View) param.args[0];
                            Object contObj = isNewBinding ? param.args[1] : param.args[0];
                            if (!(contObj instanceof android.widget.LinearLayout)) return;
                            android.widget.LinearLayout container = (android.widget.LinearLayout) contObj;
                            if (!sCommentPanelBuilderHooked.get()) {
                                StackTraceElement[] st = Thread.currentThread().getStackTrace();
                                for (int si = 0; si < st.length; si++) {
                                    String cn = st[si].getClassName();
                                    if (cn == null || cn.startsWith("java.") || cn.startsWith("dalvik.")
                                            || cn.startsWith("android.") || cn.startsWith("de.robv.")
                                            || cn.startsWith("com.chekayo.") || cn.startsWith("com.xingin.robust.")
                                            || cn.startsWith("com.xingin.matrix.comment.databinding.")) {
                                        continue;
                                    }
                                    try {
                                        if (hookCommentPanelBuilderClass(cl.loadClass(cn))) {
                                            break;
                                        }
                                    } catch (Throwable ignored) {}
                                }
                            }
                            scheduleInjectCommentCardOnView(rootView, container, cl);
                        } catch (Throwable ignored) {}
                    }
                });
            }
            XposedBridge.log("[xhs-savefix] hooked " + clsName + " ctors=" + ctors.length);
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook " + clsName + " skipped: " + t);
        }
    }

    private void hookCommentMediaSave(final XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader cl = lpparam.classLoader;
        try {
            Class<?> dlgCls = cl.loadClass(
                "com.xingin.comment.dialog.operate.note.base.panel.NoteCommentOperatePanelDialog");
            java.lang.reflect.Constructor<?>[] ctors = dlgCls.getDeclaredConstructors();
            for (int i = 0; i < ctors.length; i++) {
                XposedBridge.hookMethod(ctors[i], new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!(param.thisObject instanceof android.app.Dialog)) return;
                            android.app.Dialog dlg = (android.app.Dialog) param.thisObject;
                            Object cmtInfo = null;
                            if (param.args != null) {
                                for (int ai = 0; ai < param.args.length && cmtInfo == null; ai++) {
                                    cmtInfo = findCommentInfoByBfs(param.args[ai]);
                                }
                            }
                            if (cmtInfo != null) {
                                CommentPanelMedia media = extractCommentMedia(cmtInfo);
                                if (media != null && !media.items.isEmpty()) {
                                    synchronized (sCommentDialogMedia) {
                                        sCommentDialogMedia.put(dlg, media);
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                });
            }
            XposedBridge.log("[xhs-savefix] hooked NoteCommentOperatePanelDialog ctors=" + ctors.length
                + " (comment media save)");
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook NoteCommentOperatePanelDialog failed (non-fatal): " + t);
        }
        try {
            hookCommentPanelBuilderClass(cl.loadClass("y95.f"));
        } catch (Throwable ignored) {}
        hookCommentPanelBinding(cl,
            "com.xingin.matrix.comment.databinding.CommentOperateDialogComponentNotePanelLayoutBinding", false);
        hookCommentPanelBinding(cl,
            "com.xingin.matrix.comment.databinding.CommentOperateDialogComponentNotePanelLayoutNewBinding", true);
        try {
            final Class<?> shareProxyCls = cl.loadClass("android.xingin.com.spi.share.IShareProxy");
            final Class<?> shareHelperCls = cl.loadClass("android.xingin.com.spi.share.IShareProxy$a");
            final Class<?> noteItemCls = cl.loadClass("com.xingin.entities.NoteItemBean");
            java.lang.reflect.Method[] ms = shareHelperCls.getDeclaredMethods();
            int hookedShare = 0;
            for (int i = 0; i < ms.length; i++) {
                java.lang.reflect.Method m = ms[i];
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length < 8 || pts[0] != shareProxyCls
                        || pts[1] != android.app.Activity.class || pts[2] != noteItemCls) {
                    continue;
                }
                if (pts[3].isEnum() || pts[3] == String.class || pts[3].isPrimitive()) {
                    continue;
                }
                boolean hasView = false;
                boolean hasMap = false;
                for (int pi = 0; pi < pts.length; pi++) {
                    if (pts[pi] == android.view.View.class) hasView = true;
                    if (java.util.Map.class.isAssignableFrom(pts[pi])) hasMap = true;
                }
                if (!hasView || hasMap) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args != null && param.args.length > 0 && param.args[0] != null
                                    && sShareProxyImplHooked.compareAndSet(false, true)) {
                                Class<?> implCls = param.args[0].getClass();
                                XC_MethodHook implHook = new XC_MethodHook() {
                                    @Override
                                    protected void beforeHookedMethod(MethodHookParam p2) {
                                        try {
                                            recordPendingCommentMediaFromArgs("IShareProxy.impl", p2.args);
                                        } catch (Throwable ignored) {}
                                    }
                                };
                                XposedBridge.hookAllMethods(implCls, "noteCommentShare", implHook);
                                XposedBridge.hookAllMethods(implCls, "noteCommentImageShare", implHook);
                                XposedBridge.log("[xhs-savefix] hooked IShareProxy impl: " + implCls.getName());
                            }
                            recordPendingCommentMediaFromArgs("IShareProxy$a", param.args);
                        } catch (Throwable ignored) {}
                    }
                });
                hookedShare++;
            }
            XposedBridge.log("[xhs-savefix] hooked IShareProxy$a comment share methods=" + hookedShare);
        } catch (Throwable t) {
            XposedBridge.log("[xhs-savefix] hook IShareProxy$a failed (non-fatal): " + t);
        }
    }

    private static Object findCommentInfoByBfs(Object root) {
        if (root == null) return null;
        java.util.ArrayDeque<Object> queue = new java.util.ArrayDeque<>();
        java.util.ArrayDeque<Integer> depths = new java.util.ArrayDeque<>();
        java.util.IdentityHashMap<Object, Boolean> seen = new java.util.IdentityHashMap<>();
        queue.add(root);
        depths.add(Integer.valueOf(0));
        seen.put(root, Boolean.TRUE);
        int visited = 0;
        while (!queue.isEmpty() && visited < 200) {
            Object cur = queue.poll();
            int d = depths.poll().intValue();
            if (cur == null) continue;
            visited++;
            String cn = cur.getClass().getName();
            if ("com.xingin.entities.CommentCommentInfo".equals(cn)) {
                return cur;
            }
            if (d >= 6) continue;
            if (cur instanceof Class || cur instanceof String || cur instanceof Number || cur instanceof Boolean
                    || cur instanceof Character || cur instanceof android.view.View
                    || cur instanceof android.content.Context || cur instanceof java.lang.ref.Reference) {
                continue;
            }
            if (cn.startsWith("java.") || cn.startsWith("android.") || cn.startsWith("androidx.")
                    || cn.startsWith("kotlin.jvm.internal.Reflection")
                    || cn.startsWith("kotlin.reflect.")) {
                continue;
            }
            Class<?> cls = cur.getClass();
            for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
                java.lang.reflect.Field[] fs;
                try {
                    fs = c.getDeclaredFields();
                } catch (Throwable ignored) {
                    continue;
                }
                for (int i = 0; i < fs.length; i++) {
                    java.lang.reflect.Field f = fs[i];
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    if (f.getType().isPrimitive()) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(cur);
                        if (v != null && !seen.containsKey(v)) {
                            seen.put(v, Boolean.TRUE);
                            queue.add(v);
                            depths.add(Integer.valueOf(d + 1));
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private static CommentPanelMedia extractCommentMedia(Object commentInfo) {
        if (commentInfo == null) return null;
        Object picsObj = null;
        try {
            picsObj = XposedHelpers.getObjectField(commentInfo, "pictures");
        } catch (Throwable ignored) {}
        if (!(picsObj instanceof List)) return null;
        List<?> pics = (List<?>) picsObj;
        if (pics.isEmpty()) return null;

        List<BatchImagePicker.ImgItem> out = new java.util.ArrayList<>();
        boolean hasSticker = false;
        int idx = 1;
        for (int i = 0; i < pics.size(); i++) {
            Object p = pics.get(i);
            if (p == null) continue;
            boolean isSticker = false;
            String bestUrl = null;
            String fid = null;

            String animUrl = safeStrField(p, "animatedUrl");
            String animFid = safeStrField(p, "animatedFileId");
            if (animUrl != null && isAllowedXhsMediaUrl(animUrl)) {
                bestUrl = animUrl;
                fid = animFid;
                isSticker = true;
            }

            Object meme = null;
            try { meme = XposedHelpers.getObjectField(p, "memeInfo"); } catch (Throwable ignored) {}
            if (meme != null) {
                isSticker = true;
                if (bestUrl == null) {
                    String mu = safeStrField(meme, "imageUrl");
                    if (mu != null && isAllowedXhsMediaUrl(mu)) {
                        bestUrl = mu;
                        fid = null;
                    }
                }
            }

            Object sticker = null;
            try { sticker = XposedHelpers.getObjectField(p, "stickerInfo"); } catch (Throwable ignored) {}
            if (sticker != null) {
                isSticker = true;
                if (bestUrl == null) {
                    String su = safeStrField(sticker, "backgroundUrl");
                    if (su != null && isAllowedXhsMediaUrl(su)) {
                        bestUrl = su;
                    }
                }
            }

            if (bestUrl == null) {
                String origUrl = safeStrField(p, "originalPicUrl");
                String picUrl = safeStrField(p, "picUrl");
                String pFid = safeStrField(p, "fileId");
                if (origUrl != null && isAllowedXhsMediaUrl(origUrl)) {
                    bestUrl = origUrl;
                    fid = pFid;
                } else if (picUrl != null && isAllowedXhsMediaUrl(picUrl)) {
                    bestUrl = picUrl;
                    fid = pFid;
                } else if (pFid != null && !pFid.trim().isEmpty()) {
                    fid = pFid.trim();
                }
            }

            String token = extractCdnToken(fid, bestUrl);
            if ((bestUrl == null || bestUrl.isEmpty()) && (token == null || token.isEmpty())) {
                continue;
            }
            if (bestUrl == null || bestUrl.isEmpty()) {
                bestUrl = "https://sns-img-bd.xhscdn.com/" + token;
            }
            int w = 0;
            int h = 0;
            try { w = ((Integer) XposedHelpers.getObjectField(p, "width")).intValue(); } catch (Throwable ignored) {}
            try { h = ((Integer) XposedHelpers.getObjectField(p, "height")).intValue(); } catch (Throwable ignored) {}
            if (isSticker) hasSticker = true;
            out.add(new BatchImagePicker.ImgItem(
                idx++, fid == null ? "" : fid, bestUrl, bestUrl,
                token == null ? "" : token, w, h,
                java.util.Collections.<String>emptyList()));
        }
        return out.isEmpty() ? null : new CommentPanelMedia(out, hasSticker);
    }

    private static android.widget.LinearLayout findCommentPanelContainer(android.view.View v, int depth, boolean scrollOnly) {
        if (v == null || depth > 14) return null;
        if (v instanceof android.widget.LinearLayout) {
            android.widget.LinearLayout ll = (android.widget.LinearLayout) v;
            String cn = ll.getClass().getName();
            boolean inScroll = ll.getParent() instanceof android.widget.ScrollView
                || (ll.getParent() != null && ll.getParent().getClass().getName().contains("NestedScrollView"));
            if (ll.getOrientation() == android.widget.LinearLayout.VERTICAL
                    && ll.getChildCount() >= 1
                    && (inScroll || (!scrollOnly && cn.contains("RoundLinearLayout")))) {
                return ll;
            }
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                android.widget.LinearLayout found = findCommentPanelContainer(vg.getChildAt(i), depth + 1, scrollOnly);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static Object findCommentInfoFromViewListeners(android.view.View v, int depth) {
        if (v == null || depth > 8) return null;
        try {
            Object tag = v.getTag();
            if (tag != null) {
                Object info = findCommentInfoByBfs(tag);
                if (info != null) return info;
            }
        } catch (Throwable ignored) {}
        try {
            Object li = XposedHelpers.getObjectField(v, "mListenerInfo");
            if (li != null) {
                Object clist = XposedHelpers.getObjectField(li, "mOnClickListener");
                if (clist != null) {
                    Object info = findCommentInfoByBfs(clist);
                    if (info != null) return info;
                }
            }
        } catch (Throwable ignored) {}
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                Object found = findCommentInfoFromViewListeners(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void injectCommentCardIntoContainer(
            final android.app.Activity act,
            final ClassLoader cl,
            final android.widget.LinearLayout container,
            final android.view.View rootView,
            final android.app.Dialog dlg,
            final CommentPanelMedia finalMedia) {
        if (Boolean.TRUE.equals(container.getTag(TAG_COMMENT_SAVE_INJECTED))) return;
        if (rootView != null && Boolean.TRUE.equals(rootView.getTag(TAG_COMMENT_SAVE_INJECTED))) return;
        container.setTag(TAG_COMMENT_SAVE_INJECTED, Boolean.TRUE);
        if (rootView != null) {
            rootView.setTag(TAG_COMMENT_SAVE_INJECTED, Boolean.TRUE);
        }

        android.widget.LinearLayout card = new android.widget.LinearLayout(act);
        card.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        card.setGravity(android.view.Gravity.CENTER_VERTICAL);
        int padH = BatchImagePicker.dp(act, 16);
        int padV = BatchImagePicker.dp(act, 15);
        card.setPadding(padH, padV, padH, padV);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(BatchImagePicker.colorShareCardSurface(act));
        bg.setCornerRadius(BatchImagePicker.dp(act, 16));
        card.setBackground(BatchImagePicker.wrapRipple(act, bg, false));
        card.setClickable(true);

        android.widget.ImageView iconIv = new android.widget.ImageView(act);
        int iconSz = BatchImagePicker.dp(act, 20);
        iconIv.setImageDrawable(UpdatePrompt.createSaveFixIcon(BatchImagePicker.colorTextPrimary(act)));
        android.widget.LinearLayout.LayoutParams iconLp =
            new android.widget.LinearLayout.LayoutParams(iconSz, iconSz);
        iconLp.rightMargin = BatchImagePicker.dp(act, 12);
        card.addView(iconIv, iconLp);

        android.widget.TextView labelTv = new android.widget.TextView(act);
        String label;
        if (finalMedia.items.size() > 1) {
            label = "保存评论全部原图（" + finalMedia.items.size() + " 张，无水印）";
        } else if (finalMedia.hasSticker) {
            label = "保存评论表情/动图（无水印）";
        } else {
            label = "保存评论原图（无水印）";
        }
        labelTv.setText(label);
        labelTv.setTextSize(15f);
        labelTv.setTextColor(BatchImagePicker.colorTextPrimary(act));
        card.addView(labelTv, new android.widget.LinearLayout.LayoutParams(
            0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        android.widget.TextView tagTv = new android.widget.TextView(act);
        tagTv.setText("CDN原图");
        tagTv.setTextSize(12f);
        tagTv.setTextColor(BatchImagePicker.colorTextMuted(act));
        card.addView(tagTv, new android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        card.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                try {
                    if (dlg != null) {
                        dlg.dismiss();
                    } else if (rootView != null) {
                        Object obs = rootView.getTag();
                        if (obs != null) {
                            Class<?> unitCls = cl.loadClass("kotlin.Unit");
                            Object unitInst = unitCls.getField("INSTANCE").get(null);
                            XposedHelpers.callMethod(obs, "onNext", unitInst);
                        }
                    }
                } catch (Throwable t) {
                    XposedBridge.log("[xhs-savefix] dismiss comment panel err: " + t);
                }
                if (finalMedia.items.size() > 1) {
                    BatchImagePicker.showItems(act, cl, finalMedia.items);
                } else {
                    String pt = finalMedia.hasSticker ? "评论表情/动图" : "评论原图";
                    String dt = finalMedia.hasSticker ? "下载成功 表情动图" : "下载成功 评论原图";
                    downloadSingleRawImageItem(act, finalMedia.items.get(0), pt, dt);
                }
            }
        });

        android.widget.LinearLayout.LayoutParams cardLp =
            new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.leftMargin = BatchImagePicker.dp(act, 16);
        cardLp.rightMargin = BatchImagePicker.dp(act, 16);
        int insertIdx = 0;
        if (container.getChildCount() >= 2
                && !(container.getChildAt(0) instanceof android.widget.LinearLayout)) {
            insertIdx = 1;
            cardLp.topMargin = 0;
            cardLp.bottomMargin = BatchImagePicker.dp(act, 12);
        } else {
            cardLp.topMargin = BatchImagePicker.dp(act, 10);
            cardLp.bottomMargin = BatchImagePicker.dp(act, 2);
        }
        if (container.getChildCount() > insertIdx) {
            android.view.ViewGroup.LayoutParams sibLp = container.getChildAt(insertIdx).getLayoutParams();
            if (sibLp instanceof android.view.ViewGroup.MarginLayoutParams) {
                android.view.ViewGroup.MarginLayoutParams mlp = (android.view.ViewGroup.MarginLayoutParams) sibLp;
                if (mlp.leftMargin > 0) {
                    cardLp.leftMargin = mlp.leftMargin;
                    cardLp.rightMargin = mlp.rightMargin;
                }
            }
        }
        container.addView(card, insertIdx, cardLp);
        XposedBridge.log("[xhs-savefix] injected comment media save action items="
            + finalMedia.items.size() + " sticker=" + finalMedia.hasSticker);
    }

    private static void scheduleInjectCommentCardOnView(
            final android.view.View rootView,
            final android.widget.LinearLayout container,
            final ClassLoader cl) {
        container.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (Boolean.TRUE.equals(container.getTag(TAG_COMMENT_SAVE_INJECTED))) return;
                    if (rootView != null && Boolean.TRUE.equals(rootView.getTag(TAG_COMMENT_SAVE_INJECTED))) return;
                    CommentPanelMedia media;
                    synchronized (sCommentViewMedia) {
                        media = sCommentViewMedia.get(rootView);
                    }
                    if (media == null) {
                        Object found = findCommentInfoFromViewListeners(container, 0);
                        if (found != null) {
                            media = extractCommentMedia(found);
                            if (media != null && rootView != null) {
                                synchronized (sCommentViewMedia) {
                                    sCommentViewMedia.put(rootView, media);
                                }
                            }
                        }
                    }
                    if (media == null || media.items.isEmpty()) return;
                    final android.app.Activity act = BatchImagePicker.findActivity(container.getContext());
                    if (act == null || act.isFinishing()
                            || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
                        return;
                    }
                    injectCommentCardIntoContainer(act, cl, container, rootView, null, media);
                } catch (Throwable t) {
                    XposedBridge.log("[xhs-savefix] inject comment view action err: " + t);
                }
            }
        });
    }

    private static void tryInjectCommentMediaSaveAction(final android.app.Dialog dlg,
                                                        final ClassLoader cl,
                                                        final CommentPanelMedia pendingCandidate) {
        CommentPanelMedia media;
        synchronized (sCommentDialogMedia) {
            media = sCommentDialogMedia.get(dlg);
        }
        boolean usedPending = false;
        if (media == null) {
            Object found = findCommentInfoByBfs(dlg);
            if (found != null) {
                CommentPanelMedia ownMedia = extractCommentMedia(found);
                if (ownMedia != null && !ownMedia.items.isEmpty()) {
                    media = ownMedia;
                    synchronized (sCommentDialogMedia) {
                        sCommentDialogMedia.put(dlg, ownMedia);
                    }
                } else {
                    // 此弹窗本身绑定的是无图/无表情评论，严禁混入其它评论的 pending 媒体
                    return;
                }
            } else if (pendingCandidate != null) {
                media = pendingCandidate;
                usedPending = true;
            } else {
                XposedBridge.log("[xhs-savefix] comment panel: CommentCommentInfo not found via BFS");
            }
        }
        if (media == null || media.items.isEmpty()) return;
        final CommentPanelMedia finalMedia = media;
        final boolean needConsumePending = usedPending;
        android.view.Window w = dlg.getWindow();
        if (w == null || w.getDecorView() == null) return;
        final android.view.View decor = w.getDecorView();
        decor.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!dlg.isShowing()) return;
                    if (Boolean.TRUE.equals(decor.getTag(TAG_COMMENT_SAVE_INJECTED))) return;
                    android.widget.LinearLayout container = findCommentPanelContainer(decor, 0, true);
                    if (container == null) {
                        container = findCommentPanelContainer(decor, 0, false);
                    }
                    if (container == null) {
                        XposedBridge.log("[xhs-savefix] comment panel container not found");
                        return;
                    }
                    if (Boolean.TRUE.equals(container.getTag(TAG_COMMENT_SAVE_INJECTED))) return;
                    if (needConsumePending && !consumePendingCommentShareMedia(pendingCandidate)) {
                        return;
                    }
                    if (needConsumePending) {
                        synchronized (sCommentDialogMedia) {
                            sCommentDialogMedia.put(dlg, pendingCandidate);
                        }
                    }
                    final android.app.Activity act = BatchImagePicker.findActivity(dlg.getContext());
                    if (act == null || act.isFinishing()
                            || (android.os.Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
                        return;
                    }
                    decor.setTag(TAG_COMMENT_SAVE_INJECTED, Boolean.TRUE);
                    injectCommentCardIntoContainer(act, cl, container, null, dlg, finalMedia);
                } catch (Throwable t) {
                    XposedBridge.log("[xhs-savefix] inject comment media action err: " + t);
                }
            }
        });
    }
}
