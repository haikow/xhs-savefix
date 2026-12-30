package com.chekayo.xhssavefix;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.DialogInterface;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 批量保存选择器（长按「保存图片」按钮弹出）：
 * - 3 列缩略图网格，默认全选，点击切换勾选
 * - 右上角一键「全选 / 取消全选」
 * - 底部直接选择「CDN 原图」或「原生压缩 JPG」执行批量保存
 */
public final class BatchImagePicker {

    private static final String TAG = "[xhs-savefix] ";
    private static final int COLS = 3;
    private static final AtomicInteger TEMP_FILE_SEQ = new AtomicInteger(1);
    static final int COLOR_XHS_RED = 0xFFFF2442;
    static final int COLOR_DARK_BTN = 0xFF333333;

    static final class ImgItem {
        final int index; // 1-based
        final String fileId;
        final String url;
        final String thumbUrl;
        final String cdnToken;
        final int width;
        final int height;
        final List<String> liveVideoUrls;
        boolean selected = true;

        ImgItem(int index, String fileId, String url, String thumbUrl,
                String cdnToken, int width, int height, List<String> liveVideoUrls) {
            this.index = index;
            this.fileId = fileId;
            this.url = url;
            this.thumbUrl = thumbUrl;
            this.cdnToken = cdnToken;
            this.width = width;
            this.height = height;
            this.liveVideoUrls = liveVideoUrls;
        }

        boolean isLivePhoto() {
            return liveVideoUrls != null && !liveVideoUrls.isEmpty();
        }
    }

    private interface FileCallback {
        void onSaved(File file);
    }

    private BatchImagePicker() {}

    static Activity findActivity(Context ctx) {
        Context c = ctx;
        int depth = 0;
        while (c instanceof ContextWrapper && depth < 12) {
            if (c instanceof Activity) return (Activity) c;
            c = ((ContextWrapper) c).getBaseContext();
            depth++;
        }
        return null;
    }

    private static String strField(Object obj, String name) {
        if (obj == null) return null;
        try {
            Object v = XposedHelpers.getObjectField(obj, name);
            if (v instanceof String) {
                String s = ((String) v).trim();
                return s.isEmpty() ? null : s;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static int intField(Object obj, String name) {
        if (obj == null) return 0;
        try {
            Object v = XposedHelpers.getObjectField(obj, name);
            if (v instanceof Number) return ((Number) v).intValue();
        } catch (Throwable ignored) {}
        return 0;
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isEmpty()) return v;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static List<ImgItem> extractImages(Object noteFeed) {
        List<ImgItem> out = new ArrayList<>();
        if (noteFeed == null) return out;
        Object rawList = null;
        try {
            rawList = XposedHelpers.getObjectField(noteFeed, "imageList");
        } catch (Throwable t) {
            XposedBridge.log(TAG + "extractImages getObjectField failed: " + t);
            return out;
        }
        if (!(rawList instanceof List)) return out;
        List<Object> list = (List<Object>) rawList;
        int idx = 1;
        for (Object bean : list) {
            if (bean == null) continue;
            String fid = firstNonEmpty(
                    strField(bean, "fileId"),
                    strField(bean, "largeImageFileId"),
                    strField(bean, "fileid"),
                    strField(bean, "traceId"));
            String url = strField(bean, "url");
            String urlLarge = strField(bean, "url_size_large");
            String urlSmall = strField(bean, "url_size_small");
            String original = strField(bean, "original");
            String image = strField(bean, "image");

            String fullUrl = firstNonEmpty(url, urlLarge, original, image);
            String token = XhsSaveFix.extractCdnToken(fid, fullUrl);
            if (token == null) {
                token = XhsSaveFix.extractCdnToken(null, urlSmall);
            }
            if ((fullUrl == null || fullUrl.isEmpty()) && token != null) {
                fullUrl = "https://sns-img-bd.xhscdn.com/" + token;
            }
            String thumbUrl = firstNonEmpty(urlSmall, url);
            if ((thumbUrl == null || thumbUrl.isEmpty()) && token != null) {
                thumbUrl = "https://sns-img-bd.xhscdn.com/" + token + "?imageView2/2/w/360/format/jpg";
            }
            if ((token == null || token.isEmpty()) && (fullUrl == null || fullUrl.isEmpty())) {
                continue;
            }
            int w = intField(bean, "width");
            int h = intField(bean, "height");
            List<String> liveUrls = LivePhotoMuxer.extractLiveVideoUrls(bean);
            out.add(new ImgItem(idx++, fid == null ? "" : fid,
                    fullUrl == null ? "" : fullUrl,
                    thumbUrl == null ? "" : thumbUrl,
                    token, w, h, liveUrls));
        }
        return out;
    }

    public static void show(final Activity act, final ClassLoader appCl, final Object noteFeed) {
        if (act == null || act.isFinishing()
                || (Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
            return;
        }
        showItems(act, appCl, extractImages(noteFeed));
    }

    static void showItems(final Activity act, final ClassLoader appCl, final List<ImgItem> items) {
        if (act == null || act.isFinishing()
                || (Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
            return;
        }
        if (items == null || items.isEmpty()) {
            Toast.makeText(act, "当前帖子没有可保存的图片", Toast.LENGTH_SHORT).show();
            return;
        }

        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        final int screenW = dm.widthPixels;
        int decorH = (act.getWindow() != null && act.getWindow().getDecorView() != null)
                ? act.getWindow().getDecorView().getHeight() : 0;
        final int screenH = decorH > 0 ? decorH : dm.heightPixels;
        final int cols = (screenW > screenH) ? 5 : COLS;
        final int padH = dp(act, 16);
        final int gap = dp(act, 6);
        final int cellSize = Math.max(dp(act, 64),
                Math.min((screenW - padH * 2 - gap * (cols - 1)) / cols, Math.round(screenH * 0.28f)));

        final LinearLayout root = makeBottomSheetRoot(act, false);
        int navInset = navBarInset(act);
        root.setPadding(padH, 0, padH, navInset + dp(act, 14));
        if (root instanceof BottomSheetSwipeLayout) {
            ((BottomSheetSwipeLayout) root).setMaxHeightRatio(0.90f);
        }

        // --- Header ---
        LinearLayout header = new LinearLayout(act);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, dp(act, 6), 0, dp(act, 12));

        final TextView titleTv = new TextView(act);
        titleTv.setTextSize(16f);
        titleTv.setTypeface(null, Typeface.BOLD);
        titleTv.setTextColor(colorTextPrimary(act));
        header.addView(titleTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView toggleAllBtn = new TextView(act);
        toggleAllBtn.setTextSize(12.5f);
        toggleAllBtn.setTextColor(COLOR_XHS_RED);
        toggleAllBtn.setPadding(dp(act, 10), dp(act, 5), dp(act, 10), dp(act, 5));
        GradientDrawable toggleBg = new GradientDrawable();
        toggleBg.setColor(0x1AFF2442);
        toggleBg.setCornerRadius(dp(act, 14));
        toggleAllBtn.setBackground(wrapRipple(act, toggleBg, false));
        toggleAllBtn.setClickable(true);
        header.addView(toggleAllBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // --- Scrollable 3-column grid ---
        final ScrollView scroll = new ScrollView(act);
        scroll.setVerticalScrollBarEnabled(true);
        final LinearLayout grid = new LinearLayout(act);
        grid.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(grid, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int rowCount = (items.size() + cols - 1) / cols;
        int desiredGridH = rowCount * cellSize + Math.max(0, rowCount - 1) * gap;
        int maxSheetH = Math.round(screenH * 0.90f);
        int chromeH = dp(act, 206) + navInset;
        int maxScrollH = Math.max(0, maxSheetH - chromeH);
        int capRatioH = (int) (screenH * (screenW > screenH ? 0.45f : 0.52f));
        int scrollHeight = Math.min(desiredGridH, Math.min(maxScrollH, Math.max(capRatioH, cellSize * 3 + gap * 3)));
        if (desiredGridH <= maxScrollH && items.size() <= cols * 2) {
            scrollHeight = ViewGroup.LayoutParams.WRAP_CONTENT;
        }
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, scrollHeight);
        if (scrollHeight != ViewGroup.LayoutParams.WRAP_CONTENT && desiredGridH > maxScrollH) {
            scrollLp.height = 0;
            scrollLp.weight = 1f;
        }
        root.addView(scroll, scrollLp);

        // --- Bottom buttons ---
        LinearLayout btnBox = new LinearLayout(act);
        btnBox.setOrientation(LinearLayout.VERTICAL);
        btnBox.setPadding(0, dp(act, 14), 0, 0);

        LinearLayout actionRow = new LinearLayout(act);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);

        final TextView btnRaw = makeActionBtn(act, COLOR_XHS_RED, Color.WHITE, true);
        LinearLayout.LayoutParams rawLp = new LinearLayout.LayoutParams(
                0, dp(act, 44), 1f);
        rawLp.rightMargin = dp(act, 8);
        actionRow.addView(btnRaw, rawLp);

        final TextView btnCmp = makeActionBtn(act, colorSecondaryFill(act), colorTextPrimary(act), true);
        LinearLayout.LayoutParams cmpLp = new LinearLayout.LayoutParams(
                0, dp(act, 44), 1f);
        actionRow.addView(btnCmp, cmpLp);
        btnBox.addView(actionRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView btnCancel = makeCancelBtn(act);
        btnBox.addView(btnCancel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(btnBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // --- Thumbnail pool ---
        final ExecutorService pool = Executors.newFixedThreadPool(4, new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(1);
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "xhs-savefix-thumb-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        });
        final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        final int n = items.size();
        int liveCnt = 0;
        for (int i = 0; i < n; i++) {
            if (items.get(i).isLivePhoto()) liveCnt++;
        }
        final int totalLive = liveCnt;
        final View[] dimViews = new View[n];
        final View[] borderViews = new View[n];
        final TextView[] checkBadges = new TextView[n];

        final Runnable refreshUi = new Runnable() {
            @Override
            public void run() {
                int sel = 0;
                int selLive = 0;
                for (int i = 0; i < n; i++) {
                    ImgItem it = items.get(i);
                    boolean s = it.selected;
                    if (s) {
                        sel++;
                        if (it.isLivePhoto()) selLive++;
                    }
                    dimViews[i].setVisibility(s ? View.GONE : View.VISIBLE);
                    borderViews[i].setVisibility(s ? View.VISIBLE : View.GONE);
                    styleCheckBadge(act, checkBadges[i], s);
                }
                if (totalLive > 0) {
                    titleTv.setText("批量保存图片（已选 " + sel + " / " + n + " 张 · 含 " + selLive + " 张实况）");
                } else {
                    titleTv.setText("批量保存图片（已选 " + sel + " / " + n + " 张）");
                }
                toggleAllBtn.setText(sel == n ? "取消全选" : "全选");
                btnRaw.setText("CDN下载原图 (" + sel + ")");
                btnCmp.setText("原生压缩JPG (" + sel + ")");
                boolean hasSel = sel > 0;
                btnRaw.setEnabled(hasSel);
                btnCmp.setEnabled(hasSel);
                btnRaw.setAlpha(hasSel ? 1f : 0.4f);
                btnCmp.setAlpha(hasSel ? 1f : 0.4f);
            }
        };

        // Populate grid rows
        LinearLayout curRow = null;
        for (int i = 0; i < n; i++) {
            if (i % cols == 0) {
                curRow = new LinearLayout(act);
                curRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) rlp.topMargin = gap;
                grid.addView(curRow, rlp);
            }
            final int pos = i;
            final ImgItem item = items.get(i);

            FrameLayout cell = new FrameLayout(act);
            cell.setClickable(true);
            GradientDrawable cellBg = new GradientDrawable();
            cellBg.setColor(colorSecondaryFill(act));
            cellBg.setCornerRadius(dp(act, 6));
            cell.setBackground(cellBg);
            if (Build.VERSION.SDK_INT >= 21) {
                cell.setClipToOutline(true);
            }

            final ImageView iv = new ImageView(act);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setTag(Integer.valueOf(item.index));
            cell.addView(iv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            View dim = new View(act);
            dim.setBackgroundColor(0x66000000);
            dimViews[i] = dim;
            cell.addView(dim, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            View border = new View(act);
            GradientDrawable bd = new GradientDrawable();
            bd.setColor(Color.TRANSPARENT);
            bd.setCornerRadius(dp(act, 6));
            bd.setStroke(Math.max(2, dp(act, 2.5f)), COLOR_XHS_RED);
            border.setBackground(bd);
            borderViews[i] = border;
            cell.addView(border, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            // Top-left index badge
            TextView idxTv = new TextView(act);
            idxTv.setText(String.valueOf(item.index));
            idxTv.setTextSize(10.5f);
            idxTv.setTextColor(Color.WHITE);
            idxTv.setTypeface(null, Typeface.BOLD);
            idxTv.setPadding(dp(act, 5), dp(act, 1), dp(act, 5), dp(act, 1));
            GradientDrawable idxBg = new GradientDrawable();
            idxBg.setColor(0x88000000);
            idxBg.setCornerRadius(dp(act, 8));
            idxTv.setBackground(idxBg);
            FrameLayout.LayoutParams idxLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
            idxLp.leftMargin = dp(act, 5);
            idxLp.topMargin = dp(act, 5);
            cell.addView(idxTv, idxLp);

            // Top-right check circle
            TextView chkTv = new TextView(act);
            chkTv.setTextSize(12f);
            chkTv.setTextColor(Color.WHITE);
            chkTv.setTypeface(null, Typeface.BOLD);
            chkTv.setGravity(Gravity.CENTER);
            checkBadges[i] = chkTv;
            FrameLayout.LayoutParams chkLp = new FrameLayout.LayoutParams(
                    dp(act, 22), dp(act, 22), Gravity.TOP | Gravity.END);
            chkLp.rightMargin = dp(act, 5);
            chkLp.topMargin = dp(act, 5);
            cell.addView(chkTv, chkLp);

            // Bottom-left LIVE badge for Live Photos
            if (item.isLivePhoto()) {
                TextView liveTv = new TextView(act);
                liveTv.setText("● LIVE");
                liveTv.setTextSize(9.5f);
                liveTv.setTextColor(Color.WHITE);
                liveTv.setTypeface(null, Typeface.BOLD);
                liveTv.setPadding(dp(act, 5), dp(act, 1), dp(act, 5), dp(act, 1));
                GradientDrawable liveBg = new GradientDrawable();
                liveBg.setColor(0xCC000000);
                liveBg.setCornerRadius(dp(act, 8));
                liveTv.setBackground(liveBg);
                FrameLayout.LayoutParams liveLp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM | Gravity.START);
                liveLp.leftMargin = dp(act, 5);
                liveLp.bottomMargin = dp(act, 5);
                cell.addView(liveTv, liveLp);
            }

            cell.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    item.selected = !item.selected;
                    refreshUi.run();
                }
            });

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, cellSize, 1f);
            if (pos % cols != cols - 1) clp.rightMargin = gap;
            curRow.addView(cell, clp);

            // Async thumbnail fetch (with 6MB LRU cache)
            final String cacheKey = (item.cdnToken != null && !item.cdnToken.isEmpty())
                    ? item.cdnToken : item.thumbUrl;
            final Bitmap cachedBmp = (cacheKey != null && !cacheKey.isEmpty()) ? THUMB_CACHE.get(cacheKey) : null;
            if (cachedBmp != null && !cachedBmp.isRecycled()) {
                iv.setImageBitmap(cachedBmp);
            } else {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (closed.get()) return;
                        final Bitmap bmp = fetchThumbnail(item, closed);
                        if (bmp == null) return;
                        if (cacheKey != null && !cacheKey.isEmpty()) {
                            THUMB_CACHE.put(cacheKey, bmp);
                        }
                        if (closed.get()) return;
                        act.runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (closed.get() || bmp.isRecycled()) return;
                                if (Integer.valueOf(item.index).equals(iv.getTag())) {
                                    iv.setImageBitmap(bmp);
                                }
                            }
                        });
                    }
                });
            }
        }
        // Pad incomplete last row with empty spacers
        int rem = n % cols;
        if (rem != 0 && curRow != null) {
            for (int k = rem; k < cols; k++) {
                View spacer = new View(act);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, cellSize, 1f);
                if (k != cols - 1) slp.rightMargin = gap;
                curRow.addView(spacer, slp);
            }
        }

        refreshUi.run();

        final AlertDialog dialog = new AlertDialog.Builder(act).create();
        dialog.setView(root, 0, 0, 0, 0);

        final Runnable closePool = new Runnable() {
            @Override
            public void run() {
                if (closed.compareAndSet(false, true)) {
                    try { pool.shutdownNow(); } catch (Throwable ignored) {}
                }
            }
        };
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {}

            @Override
            public void onViewDetachedFromWindow(View v) {
                closePool.run();
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                closePool.run();
            }
        });

        toggleAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int sel = 0;
                for (ImgItem it : items) if (it.selected) sel++;
                boolean target = (sel < n);
                for (ImgItem it : items) it.selected = target;
                refreshUi.run();
            }
        });

        final boolean[] handled = {false};

        btnRaw.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (handled[0]) return;
                List<ImgItem> chosen = collectSelected(items);
                if (chosen.isEmpty()) return;
                handled[0] = true;
                dialog.dismiss();
                downloadBatchRaw(act, appCl, chosen);
            }
        });

        btnCmp.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (handled[0]) return;
                List<ImgItem> chosen = collectSelected(items);
                if (chosen.isEmpty()) return;
                handled[0] = true;
                dialog.dismiss();
                downloadBatchNative(act, appCl, chosen);
            }
        });

        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (handled[0]) return;
                handled[0] = true;
                dialog.dismiss();
            }
        });

        try {
            dialog.show();
            applyBottomSheetWindow(dialog, act);
        } catch (Throwable showErr) {
            closePool.run();
            XposedBridge.log(TAG + "showItems dialog.show failed: " + showErr);
        }
    }

    private static List<ImgItem> collectSelected(List<ImgItem> items) {
        List<ImgItem> out = new ArrayList<>();
        for (ImgItem it : items) {
            if (it.selected) out.add(it);
        }
        return out;
    }

    private static void styleCheckBadge(Context ctx, TextView tv, boolean selected) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        if (selected) {
            bg.setColor(COLOR_XHS_RED);
            bg.setStroke(Math.max(1, dp(ctx, 1.5f)), Color.WHITE);
            tv.setText("✓");
        } else {
            bg.setColor(0x66000000);
            bg.setStroke(Math.max(1, dp(ctx, 1.5f)), 0xCCFFFFFF);
            tv.setText("");
        }
        tv.setBackground(bg);
    }

    static boolean isNightMode(Context ctx) {
        if (ctx == null) return false;
        try {
            int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            return mode == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static int colorSurface(Context ctx) {
        return isNightMode(ctx) ? 0xFF1E1E1E : 0xFFFFFFFF;
    }

    static int colorSheetBg(Context ctx) {
        return isNightMode(ctx) ? 0xFF121212 : 0xFFF5F5F5;
    }

    static int colorSecondaryFill(Context ctx) {
        return isNightMode(ctx) ? 0xFF2C2C2E : 0xFFF2F2F2;
    }

    static int colorTextPrimary(Context ctx) {
        return isNightMode(ctx) ? 0xFFEAEAEA : 0xFF222222;
    }

    static int colorTextSecondary(Context ctx) {
        return isNightMode(ctx) ? 0xFFA0A0A0 : 0xFF666666;
    }

    static int colorTextMuted(Context ctx) {
        return isNightMode(ctx) ? 0xFF777777 : 0xFF999999;
    }

    static int colorDivider(Context ctx) {
        return isNightMode(ctx) ? 0x1AFFFFFF : 0x14000000;
    }

    private static final class BottomSheetSwipeLayout extends LinearLayout {
        private final int touchSlop;
        private AlertDialog boundDialog;
        private float downRawX;
        private float downRawY;
        private float dragStartRawY;
        private boolean dragging = false;
        private boolean dismissing = false;
        private View targetScroll = null;
        private VelocityTracker velocityTracker = null;
        private int peekHeightPx = 0;
        private int maxHeightPx = 0;
        private float peekRatio = 0f;
        private float maxRatio = 0f;
        private int collapsedOffset = 0;
        private boolean expanded = true;
        private boolean initialPeekApplied = false;

        BottomSheetSwipeLayout(Context ctx) {
            super(ctx);
            touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        }

        void bindDialog(AlertDialog dialog) {
            this.boundDialog = dialog;
        }

        void setMaxHeightRatio(float maxRatio) {
            this.maxRatio = maxRatio;
            if (maxRatio > 0f) {
                int screenH = getResources().getDisplayMetrics().heightPixels;
                if (screenH > 0) this.maxHeightPx = Math.round(screenH * maxRatio);
            }
        }

        void enablePeekDetentRatios(float peekRatio, float maxRatio) {
            this.peekRatio = peekRatio;
            this.maxRatio = maxRatio;
            int screenH = getResources().getDisplayMetrics().heightPixels;
            enablePeekDetent(screenH > 0 ? Math.round(screenH * peekRatio) : 0,
                    screenH > 0 ? Math.round(screenH * maxRatio) : 0);
        }

        void enablePeekDetent(int peekPx, int maxPx) {
            this.peekHeightPx = peekPx;
            this.maxHeightPx = maxPx;
            this.expanded = false;
            this.initialPeekApplied = false;
        }

        void toggleExpand() {
            if (dismissing || collapsedOffset <= 0) return;
            expanded = !expanded;
            animate()
                    .translationY(expanded ? 0f : collapsedOffset)
                    .setDuration(220L)
                    .setInterpolator(new DecelerateInterpolator(1.8f))
                    .start();
        }

        private float restTranslationY() {
            return (!expanded && collapsedOffset > 0) ? collapsedOffset : 0f;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (maxRatio > 0f || peekRatio > 0f) {
                int availH = 0;
                Activity host = findActivity(getContext());
                if (host != null && host.getWindow() != null && host.getWindow().getDecorView() != null) {
                    availH = host.getWindow().getDecorView().getHeight();
                }
                if (availH <= 0) {
                    availH = getResources().getDisplayMetrics().heightPixels;
                }
                if (availH > 0) {
                    if (maxRatio > 0f) maxHeightPx = Math.round(availH * maxRatio);
                    if (peekRatio > 0f) peekHeightPx = Math.round(availH * peekRatio);
                }
            }
            if (maxHeightPx > 0) {
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                int cap = (mode == MeasureSpec.UNSPECIFIED) ? maxHeightPx : Math.min(size, maxHeightPx);
                heightMeasureSpec = MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (peekHeightPx > 0 && h > peekHeightPx + dp(getContext(), 48)) {
                collapsedOffset = h - peekHeightPx;
                if (!initialPeekApplied) {
                    initialPeekApplied = true;
                    expanded = false;
                    setTranslationY(collapsedOffset);
                } else if (!dragging && !dismissing) {
                    animate().cancel();
                    setTranslationY(restTranslationY());
                }
            } else {
                collapsedOffset = 0;
                expanded = true;
                if (h > 0) initialPeekApplied = true;
                if (!dragging && !dismissing) {
                    animate().cancel();
                    setTranslationY(0f);
                }
            }
        }

        private void addRawToVelocityTracker(MotionEvent ev) {
            if (velocityTracker == null) {
                velocityTracker = VelocityTracker.obtain();
            }
            MotionEvent copy = MotionEvent.obtain(ev);
            copy.setLocation(ev.getRawX(), ev.getRawY());
            velocityTracker.addMovement(copy);
            copy.recycle();
        }

        private void snapBackIfNeeded() {
            float target = restTranslationY();
            if (!dismissing && Math.abs(getTranslationY() - target) > 0.5f) {
                animate()
                        .translationY(target)
                        .setDuration(180L)
                        .setInterpolator(new DecelerateInterpolator(1.8f))
                        .start();
            }
        }

        private void recycleTracker() {
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
        }

        private View findScrollableChildAt(ViewGroup vg, float rawX, float rawY) {
            int[] loc = new int[2];
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View child = vg.getChildAt(i);
                if (child == null || child.getVisibility() != View.VISIBLE) continue;
                child.getLocationOnScreen(loc);
                if (rawX >= loc[0] && rawX <= loc[0] + child.getWidth()
                        && rawY >= loc[1] && rawY <= loc[1] + child.getHeight()) {
                    if (child instanceof ViewGroup) {
                        View deeper = findScrollableChildAt((ViewGroup) child, rawX, rawY);
                        if (deeper != null) return deeper;
                    }
                    if (child instanceof ScrollView || child instanceof AbsListView) {
                        return child;
                    }
                }
            }
            return null;
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (dismissing) return true;
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                animate().cancel();
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                dragging = false;
                targetScroll = findScrollableChildAt(this, downRawX, downRawY);
                recycleTracker();
                addRawToVelocityTracker(ev);
                return false;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                addRawToVelocityTracker(ev);
                if (dragging) return true;
                float dx = ev.getRawX() - downRawX;
                float dy = ev.getRawY() - downRawY;
                if (!expanded && collapsedOffset > 0) {
                    if (dy < -touchSlop && Math.abs(dy) > Math.abs(dx) * 1.15f) {
                        dragging = true;
                        dragStartRawY = ev.getRawY() - getTranslationY();
                        return true;
                    }
                    if (dy > touchSlop && dy > Math.abs(dx) * 1.15f) {
                        if (targetScroll != null && targetScroll.canScrollVertically(-1)) {
                            return false;
                        }
                        dragging = true;
                        dragStartRawY = ev.getRawY() - getTranslationY();
                        return true;
                    }
                } else if (dy > touchSlop && dy > Math.abs(dx) * 1.15f) {
                    if (targetScroll != null && targetScroll.canScrollVertically(-1)) {
                        return false;
                    }
                    dragging = true;
                    dragStartRawY = ev.getRawY() - getTranslationY();
                    return true;
                }
                return false;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (!dragging) {
                    recycleTracker();
                    targetScroll = null;
                    snapBackIfNeeded();
                }
                return false;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (dismissing) return true;
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                animate().cancel();
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                dragStartRawY = downRawY - getTranslationY();
                dragging = false;
                recycleTracker();
                addRawToVelocityTracker(ev);
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                addRawToVelocityTracker(ev);
                float dx = ev.getRawX() - downRawX;
                float dy = ev.getRawY() - downRawY;
                if (!dragging) {
                    boolean canUp = !expanded && collapsedOffset > 0;
                    if ((canUp && Math.abs(dy) > touchSlop * 0.5f && Math.abs(dy) > Math.abs(dx))
                            || (dy > touchSlop * 0.5f && dy > Math.abs(dx))) {
                        dragging = true;
                        dragStartRawY = ev.getRawY() - getTranslationY();
                    }
                }
                if (dragging) {
                    float ty = Math.max(0f, ev.getRawY() - dragStartRawY);
                    setTranslationY(ty);
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                float vy = 0f;
                if (velocityTracker != null) {
                    addRawToVelocityTracker(ev);
                    velocityTracker.computeCurrentVelocity(1000);
                    vy = velocityTracker.getYVelocity();
                    recycleTracker();
                }
                targetScroll = null;
                if (dragging) {
                    dragging = false;
                    int h = Math.max(getHeight(), dp(getContext(), 200));
                    float dismissDist = Math.min(h * 0.25f, dp(getContext(), 110));
                    float flingVel = dp(getContext(), 750);
                    float curTy = getTranslationY();
                    if (collapsedOffset > 0) {
                        if (action != MotionEvent.ACTION_UP) {
                            snapBackIfNeeded();
                        } else {
                            boolean doExpand = vy <= -flingVel
                                    || (!expanded && curTy < collapsedOffset - dp(getContext(), 40))
                                    || (expanded && curTy < collapsedOffset * 0.35f && vy < flingVel);
                            boolean doDismiss = curTy >= collapsedOffset + dismissDist
                                    || (vy >= flingVel && curTy > collapsedOffset + dp(getContext(), 18))
                                    || (vy >= flingVel * 1.4f && curTy > dp(getContext(), 32));
                            if (doDismiss) {
                                dismissing = true;
                                animate()
                                        .translationY(h)
                                        .setDuration(170L)
                                        .setInterpolator(new AccelerateInterpolator(1.2f))
                                        .withEndAction(new Runnable() {
                                            @Override
                                            public void run() {
                                                try {
                                                    if (boundDialog != null && boundDialog.isShowing()) {
                                                        Window w = boundDialog.getWindow();
                                                        if (w != null) {
                                                            w.setWindowAnimations(0);
                                                        }
                                                        boundDialog.cancel();
                                                    }
                                                } catch (Throwable ignored) {}
                                            }
                                        })
                                        .start();
                            } else if (doExpand) {
                                expanded = true;
                                animate()
                                        .translationY(0f)
                                        .setDuration(210L)
                                        .setInterpolator(new DecelerateInterpolator(1.8f))
                                        .start();
                            } else {
                                expanded = false;
                                animate()
                                        .translationY(collapsedOffset)
                                        .setDuration(200L)
                                        .setInterpolator(new DecelerateInterpolator(1.8f))
                                        .start();
                            }
                        }
                    } else if (action == MotionEvent.ACTION_UP
                            && (curTy >= dismissDist
                                || (vy >= flingVel && curTy > dp(getContext(), 18)))) {
                        dismissing = true;
                        animate()
                                .translationY(h)
                                .setDuration(170L)
                                .setInterpolator(new AccelerateInterpolator(1.2f))
                                .withEndAction(new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            if (boundDialog != null && boundDialog.isShowing()) {
                                                Window w = boundDialog.getWindow();
                                                if (w != null) {
                                                    w.setWindowAnimations(0);
                                                }
                                                boundDialog.cancel();
                                            }
                                        } catch (Throwable ignored) {}
                                    }
                                })
                                .start();
                    } else {
                        animate()
                                .translationY(0f)
                                .setDuration(200L)
                                .setInterpolator(new DecelerateInterpolator(1.8f))
                                .start();
                    }
                } else {
                    snapBackIfNeeded();
                }
                return true;
            }
            return true;
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            recycleTracker();
        }
    }

    private static BottomSheetSwipeLayout findSwipeLayout(View v) {
        if (v instanceof BottomSheetSwipeLayout) return (BottomSheetSwipeLayout) v;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                BottomSheetSwipeLayout found = findSwipeLayout(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    static LinearLayout makeBottomSheetRoot(Activity act, boolean grouped) {
        BottomSheetSwipeLayout root = new BottomSheetSwipeLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        float r = dp(act, 16);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(grouped ? colorSheetBg(act) : colorSurface(act));
        bg.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        root.setBackground(bg);

        FrameLayout handleHit = new FrameLayout(act);
        handleHit.setPadding(0, dp(act, 14), 0, dp(act, 10));
        View handle = new View(act);
        GradientDrawable hbg = new GradientDrawable();
        hbg.setColor(isNightMode(act) ? 0x44FFFFFF : 0x22000000);
        hbg.setCornerRadius(dp(act, 2));
        handle.setBackground(hbg);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                dp(act, 36), dp(act, 4), Gravity.CENTER);
        handleHit.addView(handle, hlp);
        root.addView(handleHit, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return root;
    }

    static void enableHalfExpand(LinearLayout root, Activity act, float peekRatio, float maxRatio) {
        if (!(root instanceof BottomSheetSwipeLayout) || act == null) return;
        final BottomSheetSwipeLayout swipe = (BottomSheetSwipeLayout) root;
        swipe.enablePeekDetentRatios(peekRatio, maxRatio);
        if (swipe.getChildCount() > 0) {
            View handle = swipe.getChildAt(0);
            handle.setClickable(true);
            handle.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    swipe.toggleExpand();
                }
            });
        }
    }

    static void applyBottomSheetWindow(final AlertDialog dialog, Activity act) {
        try {
            dialog.setCanceledOnTouchOutside(true);
            Window w = dialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                w.setGravity(Gravity.BOTTOM);
                w.setWindowAnimations(android.R.style.Animation_InputMethod);
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.width = WindowManager.LayoutParams.MATCH_PARENT;
                lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
                lp.horizontalMargin = 0f;
                w.setAttributes(lp);
                View decor = w.getDecorView();
                if (decor != null) {
                    decor.setPadding(0, 0, 0, 0);
                    final BottomSheetSwipeLayout swipe = findSwipeLayout(decor);
                    if (swipe != null) {
                        swipe.bindDialog(dialog);
                        decor.setOnTouchListener(new View.OnTouchListener() {
                            @Override
                            public boolean onTouch(View v, MotionEvent ev) {
                                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                                    int[] loc = new int[2];
                                    swipe.getLocationOnScreen(loc);
                                    if (ev.getRawY() < loc[1]) {
                                        try { dialog.cancel(); } catch (Throwable ignored) {}
                                        return true;
                                    }
                                }
                                return false;
                            }
                        });
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    static int navBarInset(Context ctx) {
        if (ctx instanceof Activity && Build.VERSION.SDK_INT >= 23) {
            try {
                Window w = ((Activity) ctx).getWindow();
                View decor = w == null ? null : w.getDecorView();
                android.view.WindowInsets wi = decor == null ? null : decor.getRootWindowInsets();
                if (wi != null) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        return Math.max(0, wi.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom);
                    }
                    return Math.max(0, wi.getSystemWindowInsetBottom());
                }
            } catch (Throwable ignored) {}
        }
        try {
            int id = ctx.getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            if (id > 0) return ctx.getResources().getDimensionPixelSize(id);
        } catch (Throwable ignored) {}
        return dp(ctx, 16);
    }

    static android.graphics.drawable.Drawable wrapRipple(Context ctx,
                                                        android.graphics.drawable.Drawable bg,
                                                        boolean onRed) {
        int rippleColor = onRed ? 0x33FFFFFF : (isNightMode(ctx) ? 0x26FFFFFF : 0x1A000000);
        android.graphics.drawable.Drawable mask = (bg == null) ? new ColorDrawable(Color.WHITE) : null;
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(rippleColor), bg, mask);
    }

    static TextView makeCancelBtn(Context ctx) {
        TextView tv = new TextView(ctx);
        tv.setText("取消");
        tv.setTextSize(14f);
        tv.setTextColor(colorTextSecondary(ctx));
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, dp(ctx, 10), 0, dp(ctx, 2));
        tv.setBackground(wrapRipple(ctx, null, false));
        tv.setClickable(true);
        return tv;
    }

    static TextView makeActionBtn(Context ctx, int bgColor, int textColor, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(13.5f);
        tv.setTextColor(textColor);
        if (bold) tv.setTypeface(null, Typeface.BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(ctx, 21));
        tv.setBackground(wrapRipple(ctx, bg, bgColor == COLOR_XHS_RED));
        tv.setClickable(true);
        return tv;
    }

    private static final android.util.LruCache<String, Bitmap> THUMB_CACHE =
            new android.util.LruCache<String, Bitmap>(6 * 1024 * 1024) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value == null ? 0 : value.getByteCount();
                }
            };

    private static Bitmap fetchThumbnail(ImgItem item, java.util.concurrent.atomic.AtomicBoolean closed) {
        List<String> urls = new ArrayList<>();
        if (item.thumbUrl != null && item.thumbUrl.startsWith("http")) urls.add(item.thumbUrl);
        if (item.url != null && item.url.startsWith("http") && !urls.contains(item.url)) urls.add(item.url);
        if (item.cdnToken != null && !item.cdnToken.isEmpty()) {
            String raw = "https://sns-img-bd.xhscdn.com/" + item.cdnToken;
            if (!urls.contains(raw)) urls.add(raw);
        }
        for (String u : urls) {
            if (closed.get() || Thread.currentThread().isInterrupted()) return null;
            HttpURLConnection conn = null;
            InputStream is = null;
            boolean abortConn = true;
            try {
                conn = (HttpURLConnection) new URL(u).openConnection();
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0");
                if (conn.getResponseCode() != 200) continue;
                int cl = conn.getContentLength();
                int initCap = (cl > 0 && cl <= 8 * 1024 * 1024) ? cl : 16384;
                is = conn.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream(initCap);
                byte[] buf = new byte[16384];
                int n;
                int total = 0;
                while ((n = is.read(buf)) > 0) {
                    if (closed.get() || Thread.currentThread().isInterrupted()) return null;
                    total += n;
                    if (total > 8 * 1024 * 1024) return null;
                    bo.write(buf, 0, n);
                }
                is.close();
                is = null;
                abortConn = false;
                byte[] data = bo.toByteArray();
                if (data.length < 64) continue;
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                int sample = 1;
                int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
                while (maxDim / sample > 320) sample *= 2;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
                if (bmp != null) return bmp;
            } catch (Throwable ignored) {
            } finally {
                if (is != null) {
                    try { is.close(); } catch (Throwable ignored) {}
                }
                if (abortConn && conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private static int saveRawLiveOrStatic(Context appCtx, Activity optAct, ClassLoader appCl,
                                           ImgItem item, final BatchSaveProgress.Session prog,
                                           final boolean singleMode) {
        if (item == null || item.cdnToken == null || item.cdnToken.isEmpty()) return 0;
        final BatchSaveProgress.ProgressListener listener = prog == null ? null
                : new BatchSaveProgress.ProgressListener() {
                    @Override
                    public void onProgress(long downloadedBytes, long totalBytes) {
                        prog.updateBytes(downloadedBytes, totalBytes);
                    }
                };
        if (item.isLivePhoto()) {
            File coverFile = null;
            File videoFile = null;
            byte[] downloadedRaw = null;
            String downloadedCt = null;
            try {
                byte[][] outBytes = new byte[1][];
                String[] outMeta = new String[2];
                XhsSaveFix.downloadRawCdnImage(item.cdnToken, outBytes, outMeta, listener);
                downloadedRaw = outBytes[0];
                downloadedCt = outMeta[0];
                byte[] jpegBytes = LivePhotoMuxer.ensureJpegBytes(downloadedRaw);
                long ts = System.currentTimeMillis();
                int seq = TEMP_FILE_SEQ.getAndIncrement();
                coverFile = new File(appCtx.getCacheDir(), "xhs_live_cov_" + ts + "_" + seq + "_" + item.index + ".jpg");
                XhsSaveFix.registerActiveTemp(coverFile);
                FileOutputStream cfos = new FileOutputStream(coverFile);
                try {
                    cfos.write(jpegBytes);
                    cfos.flush();
                } finally {
                    try { cfos.close(); } catch (Throwable ignored) {}
                }
                videoFile = new File(appCtx.getCacheDir(), "xhs_live_vid_" + ts + "_" + seq + "_" + item.index + ".mp4");
                XhsSaveFix.registerActiveTemp(videoFile);
                LivePhotoMuxer.downloadVideoToFile(item.liveVideoUrls, videoFile, listener);
                if (singleMode && prog != null) {
                    prog.setStatus("正在合成实况…", 0.95f);
                }
                String baseName = "XHS_RAW_LIVE_" + ts + "_" + item.index;
                int res = LivePhotoMuxer.saveLivePhoto(appCtx, optAct, appCl, coverFile, videoFile, baseName);
                if (res == LivePhotoMuxer.SAVE_LIVE_OK) return 2;
                if (res == LivePhotoMuxer.SAVE_COVER_ONLY) return 1;
                if (downloadedRaw != null && downloadedRaw.length > 0) {
                    String[] fmt = XhsSaveFix.detectImageFormat(downloadedRaw, downloadedCt);
                    XhsSaveFix.saveBytesToGallery(appCtx, downloadedRaw,
                            "XHS_RAW_LIVE_COV_" + ts + "_" + item.index + fmt[0], fmt[1]);
                    return 1;
                }
            } catch (Throwable err) {
                XposedBridge.log(TAG + "raw live item " + item.index + " failed (" + err + "), fallback static raw");
                try {
                    if (downloadedRaw != null && downloadedRaw.length > 0) {
                        String[] fmt = XhsSaveFix.detectImageFormat(downloadedRaw, downloadedCt);
                        XhsSaveFix.saveBytesToGallery(appCtx, downloadedRaw,
                                "XHS_RAW_LIVE_COV_" + System.currentTimeMillis() + "_" + item.index + fmt[0], fmt[1]);
                    } else {
                        XhsSaveFix.downloadAndSaveRawCdn(appCtx, item.cdnToken, listener);
                    }
                    return 1;
                } catch (Throwable err2) {
                    XposedBridge.log(TAG + "raw live cover fallback failed: " + err2);
                }
            } finally {
                XhsSaveFix.unregisterActiveTemp(coverFile);
                XhsSaveFix.unregisterActiveTemp(videoFile);
                LivePhotoMuxer.safeDelete(coverFile);
                LivePhotoMuxer.safeDelete(videoFile);
            }
            return 0;
        }
        try {
            android.net.Uri[] outUri = new android.net.Uri[1];
            String[] outMime = new String[1];
            int res = XhsSaveFix.downloadAndSaveRawCdnCheckDup(
                    appCtx, item.cdnToken, listener, UpdatePrompt.isSkipDuplicateEnabled(appCtx),
                    outUri, outMime);
            if (prog != null && outUri[0] != null) {
                prog.setSavedMedia(outUri[0], outMime[0]);
            }
            return res == 2 ? 3 : 1;
        } catch (Throwable err) {
            XposedBridge.log(TAG + "batch-raw item " + item.index + " failed (" + err + "), fallback native");
            return 0;
        }
    }

    static void downloadBatchRaw(final Activity act, final ClassLoader appCl,
                                 final List<ImgItem> selected) {
        final int total = selected.size();
        final Context appCtx = act.getApplicationContext() != null ? act.getApplicationContext() : act;
        final boolean singleMode = (total == 1);
        final BatchSaveProgress.Session prog = singleMode
                ? BatchSaveProgress.startSingle(act, "CDN下载原图")
                : BatchSaveProgress.start(act, "CDN下载原图", total);

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                int ok = 0;
                int liveOk = 0;
                int skipped = 0;
                boolean hadLiveItem = false;
                boolean usedNativeFallback = false;
                for (int i = 0; i < total; i++) {
                    final ImgItem item = selected.get(i);
                    if (item.isLivePhoto()) hadLiveItem = true;
                    final int done = i + 1;
                    int r = saveRawLiveOrStatic(appCtx, BatchSaveProgress.getCurrentActivityOr(act),
                            appCl, item, prog, singleMode);
                    if (r == 3) {
                        skipped++;
                    } else {
                        boolean saved = r > 0;
                        if (r == 2) liveOk++;
                        if (!saved) {
                            Activity liveAct = BatchSaveProgress.getCurrentActivityOr(act);
                            if (liveAct != null) {
                                saved = invokeNativeSyncFallback(liveAct, appCl, item);
                                if (saved) usedNativeFallback = true;
                            }
                        }
                        if (saved) ok++;
                    }
                    if (!singleMode) {
                        prog.step(done, ok + skipped);
                    }
                }
                if (singleMode) {
                    if (skipped > 0) {
                        prog.finishSingle(true, "下载成功\n已跳过下载相册已有图片");
                    } else if (ok > 0) {
                        String msg = liveOk > 0
                                ? "已保存实况照片"
                                : (hadLiveItem && !usedNativeFallback
                                    ? "已保存封面原图（实况未合成）"
                                    : (usedNativeFallback ? "已通过原生保存" : "已保存原图"));
                        prog.finishSingle(true, msg);
                    } else {
                        prog.finishSingle(false, "保存失败");
                    }
                } else {
                    prog.finish(ok, liveOk, skipped);
                }
            }
        }, "xhs-savefix-batchraw");
        t.setDaemon(true);
        t.start();
    }

    private static boolean invokeNativeSyncFallback(final Activity act, final ClassLoader appCl,
                                                    final ImgItem item) {
        if (act == null) return false;
        final Object lock = new Object();
        final boolean[] done = {false};
        final boolean[] ok = {false};
        XhsSaveFix.sNativeBatchDepth.incrementAndGet();
        try {
            BatchSaveProgress.runOnMain(new Runnable() {
                @Override
                public void run() {
                    boolean started = callNativeSaveOne(act, appCl, item, true, new FileCallback() {
                        @Override
                        public void onSaved(File file) {
                            synchronized (lock) { ok[0] = true; done[0] = true; lock.notifyAll(); }
                        }
                    }, new Runnable() {
                        @Override
                        public void run() {
                            synchronized (lock) { ok[0] = false; done[0] = true; lock.notifyAll(); }
                        }
                    });
                    if (!started) {
                        synchronized (lock) { done[0] = true; lock.notifyAll(); }
                    }
                }
            });
            synchronized (lock) {
                long end = System.currentTimeMillis() + 20000L;
                while (!done[0]) {
                    long left = end - System.currentTimeMillis();
                    if (left <= 0) break;
                    try { lock.wait(left); } catch (InterruptedException ignored) { break; }
                }
            }
            return ok[0];
        } finally {
            XhsSaveFix.sNativeBatchDepth.decrementAndGet();
        }
    }

    static void downloadBatchNative(final Activity act, final ClassLoader appCl,
                                    final List<ImgItem> selected) {
        final int total = selected.size();
        final Context appCtx = act.getApplicationContext() != null ? act.getApplicationContext() : act;
        final BatchSaveProgress.Session prog = BatchSaveProgress.start(act, "原生压缩JPG", total);
        final AtomicInteger ok = new AtomicInteger(0);
        final AtomicInteger liveOk = new AtomicInteger(0);
        final AtomicInteger skipped = new AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicBoolean batchDone =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable finishBatchOnce = new Runnable() {
            @Override
            public void run() {
                if (!batchDone.compareAndSet(false, true)) return;
                XhsSaveFix.sNativeBatchDepth.decrementAndGet();
                prog.finish(ok.get(), liveOk.get(), skipped.get());
            }
        };
        XhsSaveFix.sNativeBatchDepth.incrementAndGet();
        try {
            runNextNative(appCtx, act, appCl, selected, 0, ok, liveOk, skipped, prog, finishBatchOnce);
        } catch (Throwable t) {
            XposedBridge.log(TAG + "downloadBatchNative fatal err: " + t);
            finishBatchOnce.run();
        }
    }

    private static void runNextNative(final Context appCtx, final Activity seedAct,
                                      final ClassLoader appCl, final List<ImgItem> selected,
                                      final int idx, final AtomicInteger ok, final AtomicInteger liveOk,
                                      final AtomicInteger skipped, final BatchSaveProgress.Session prog,
                                      final Runnable finishBatchOnce) {
        final int total = selected.size();
        if (idx >= total) {
            finishBatchOnce.run();
            return;
        }
        final ImgItem item = selected.get(idx);
        final boolean isLive = item.isLivePhoto();
        final java.util.concurrent.atomic.AtomicBoolean advanced =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean itemClaimed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final Runnable advance = new Runnable() {
            @Override
            public void run() {
                BatchSaveProgress.runOnMain(new Runnable() {
                    @Override
                    public void run() {
                        if (!advanced.compareAndSet(false, true)) return;
                        prog.step(idx + 1, ok.get() + skipped.get());
                        try {
                            runNextNative(appCtx, seedAct, appCl, selected, idx + 1, ok, liveOk, skipped, prog, finishBatchOnce);
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + "runNextNative err: " + t);
                            finishBatchOnce.run();
                        }
                    }
                });
            }
        };
        BatchSaveProgress.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (itemClaimed.compareAndSet(false, true)) {
                    XposedBridge.log(TAG + "batch-native item " + item.index + " timed out after 25s, advancing");
                    advance.run();
                }
            }
        }, 25000L);
        final FileCallback onOk = new FileCallback() {
            @Override
            public void onSaved(final File coverFile) {
                if (!itemClaimed.compareAndSet(false, true)) return;
                if (!isLive) {
                    ok.incrementAndGet();
                    advance.run();
                    return;
                }
                if (coverFile == null || !coverFile.isFile()) {
                    advance.run();
                    return;
                }
                XhsSaveFix.registerActiveTemp(coverFile);
                try {
                    Thread muxThread = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            File videoFile = null;
                            int res = LivePhotoMuxer.SAVE_FAILED;
                            try {
                                long ts = System.currentTimeMillis();
                                int seq = TEMP_FILE_SEQ.getAndIncrement();
                                videoFile = new File(appCtx.getCacheDir(), "xhs_nlive_vid_" + ts + "_" + seq + "_" + item.index + ".mp4");
                                XhsSaveFix.registerActiveTemp(videoFile);
                                // Note: XHS 9.60.1 pw9.j.f(String, boolean) is presenter-DI bound, so motion video always uses item.liveVideoUrls.
                                LivePhotoMuxer.downloadVideoToFile(item.liveVideoUrls, videoFile);
                                String baseName = "XHS_LIVE_" + ts + "_" + item.index;
                                res = LivePhotoMuxer.saveLivePhoto(
                                        appCtx, BatchSaveProgress.getCurrentActivityOr(seedAct),
                                        appCl, coverFile, videoFile, baseName);
                            } catch (Throwable err) {
                                XposedBridge.log(TAG + "batch-native live item " + item.index + " mux failed (" + err + "), save cover");
                            } finally {
                                XhsSaveFix.unregisterActiveTemp(videoFile);
                                LivePhotoMuxer.safeDelete(videoFile);
                            }
                            if (res == LivePhotoMuxer.SAVE_LIVE_OK) {
                                XhsSaveFix.unregisterActiveTemp(coverFile);
                                LivePhotoMuxer.safeDelete(coverFile);
                                ok.incrementAndGet();
                                liveOk.incrementAndGet();
                            } else if (res == LivePhotoMuxer.SAVE_COVER_ONLY) {
                                XhsSaveFix.unregisterActiveTemp(coverFile);
                                LivePhotoMuxer.safeDelete(coverFile);
                                ok.incrementAndGet();
                            } else {
                                try {
                                    byte[] covBytes = LivePhotoMuxer.ensureJpegBytes(LivePhotoMuxer.readAllBytes(coverFile));
                                    String name = "XHS_LIVE_COV_" + System.currentTimeMillis() + "_" + item.index + ".jpg";
                                    XhsSaveFix.saveBytesToGallery(appCtx, covBytes, name, "image/jpeg");
                                    ok.incrementAndGet();
                                } catch (Throwable e2) {
                                    XposedBridge.log(TAG + "batch-native cover fallback err: " + e2);
                                } finally {
                                    XhsSaveFix.unregisterActiveTemp(coverFile);
                                    LivePhotoMuxer.safeDelete(coverFile);
                                }
                            }
                            advance.run();
                        }
                    }, "xhs-savefix-nlive");
                    muxThread.setDaemon(true);
                    muxThread.start();
                } catch (Throwable t) {
                    XhsSaveFix.unregisterActiveTemp(coverFile);
                    XposedBridge.log(TAG + "muxThread start err: " + t);
                    advance.run();
                }
            }
        };
        final Runnable onErr = new Runnable() {
            @Override
            public void run() {
                if (!itemClaimed.compareAndSet(false, true)) return;
                advance.run();
            }
        };
        BatchSaveProgress.runOnMain(new Runnable() {
            @Override
            public void run() {
                if (itemClaimed.get()) return;
                try {
                    Activity liveAct = BatchSaveProgress.getCurrentActivityOr(seedAct);
                    if (liveAct == null) {
                        if (!itemClaimed.compareAndSet(false, true)) return;
                        if (item.cdnToken != null && !item.cdnToken.isEmpty()) {
                            try {
                                Thread fb = new Thread(new Runnable() {
                                    @Override
                                    public void run() {
                                        try {
                                            int r = saveRawLiveOrStatic(appCtx, null, appCl, item, prog, false);
                                            if (r == 3) {
                                                skipped.incrementAndGet();
                                            } else if (r > 0) {
                                                ok.incrementAndGet();
                                                if (r == 2) liveOk.incrementAndGet();
                                            }
                                        } catch (Throwable t) {
                                            XposedBridge.log(TAG + "batch-native fb err: " + t);
                                        } finally {
                                            advance.run();
                                        }
                                    }
                                }, "xhs-savefix-nfb");
                                fb.setDaemon(true);
                                fb.start();
                            } catch (Throwable startErr) {
                                XposedBridge.log(TAG + "batch-native fb start err: " + startErr);
                                advance.run();
                            }
                        } else {
                            advance.run();
                        }
                        return;
                    }
                    boolean started = callNativeSaveOne(liveAct, appCl, item, !isLive, onOk, onErr);
                    if (!started) onErr.run();
                } catch (Throwable t) {
                    XposedBridge.log(TAG + "runNextNative dispatch err: " + t);
                    if (itemClaimed.compareAndSet(false, true)) advance.run();
                }
            }
        });
    }

    private static volatile Class<?> sCachedHelperCls = null;
    private static volatile Object sCachedHelperObj = null;
    private static volatile Class<?> sCachedFn1Cls = null;
    private static volatile Object sCachedUnitInst = null;
    private static volatile Method sCachedSaveMethod = null;

    private static boolean callNativeSaveOne(final Activity act, final ClassLoader appCl,
                                             final ImgItem item, final boolean saveToGallery,
                                             final FileCallback onOk, final Runnable onErr) {
        try {
            final String hCls = XhsSaveFix.sImageSaveHelperClass;
            final String hMethod = XhsSaveFix.sImageSaveHelperMethod;
            Class<?> helperCls = sCachedHelperCls;
            Object helper = sCachedHelperObj;
            Class<?> fn1Cls = sCachedFn1Cls;
            Object unitInst = sCachedUnitInst;
            Method saveM = sCachedSaveMethod;
            if (helperCls == null || helper == null || fn1Cls == null || saveM == null) {
                helperCls = appCl.loadClass(hCls);
                Field af = null;
                try {
                    af = helperCls.getDeclaredField("a");
                } catch (Throwable ignored) {
                    for (Field f : helperCls.getDeclaredFields()) {
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) && f.getType() == helperCls) {
                            af = f;
                            break;
                        }
                    }
                }
                if (af == null) return false;
                af.setAccessible(true);
                helper = af.get(null);
                fn1Cls = appCl.loadClass("kotlin.jvm.functions.Function1");
                try {
                    unitInst = appCl.loadClass("kotlin.Unit").getField("INSTANCE").get(null);
                } catch (Throwable ignored) {}
                try {
                    saveM = helperCls.getMethod(hMethod,
                            Activity.class, String.class, String.class, String.class, String.class,
                            boolean.class, fn1Cls, fn1Cls, boolean.class, boolean.class, boolean.class);
                } catch (Throwable ignored) {
                    for (Method dm : helperCls.getDeclaredMethods()) {
                        Class<?>[] pt = dm.getParameterTypes();
                        if (pt.length == 11 && pt[0] == Activity.class && pt[1] == String.class
                                && pt[5] == boolean.class && pt[6] == fn1Cls && pt[7] == fn1Cls) {
                            dm.setAccessible(true);
                            saveM = dm;
                            break;
                        }
                    }
                }
                if (saveM == null) return false;
                sCachedHelperCls = helperCls;
                sCachedHelperObj = helper;
                sCachedFn1Cls = fn1Cls;
                sCachedUnitInst = unitInst;
                sCachedSaveMethod = saveM;
            }
            final Object UNIT = unitInst;
            final Object finalHelper = helper;
            final Method m = saveM;

            final Object okProxy = Proxy.newProxyInstance(appCl, new Class<?>[]{fn1Cls},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            if ("invoke".equals(method.getName())) {
                                File f = (args != null && args.length > 0 && args[0] instanceof File)
                                        ? (File) args[0] : null;
                                onOk.onSaved(f);
                                return UNIT;
                            }
                            if ("toString".equals(method.getName())) return "xhs-savefix-ok";
                            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                            if ("equals".equals(method.getName())) return proxy == args[0];
                            return null;
                        }
                    });
            final Object errProxy = Proxy.newProxyInstance(appCl, new Class<?>[]{fn1Cls},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            if ("invoke".equals(method.getName())) {
                                onErr.run();
                                return UNIT;
                            }
                            if ("toString".equals(method.getName())) return "xhs-savefix-err";
                            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                            if ("equals".equals(method.getName())) return proxy == args[0];
                            return null;
                        }
                    });

            final boolean removeWm = UpdatePrompt.isRemoveWatermarkEnabled(act);
            XhsSaveFix.runWithBypassRawCdn(new Runnable() {
                @Override
                public void run() {
                    try {
                        m.invoke(finalHelper, act,
                                item.fileId == null ? "" : item.fileId,
                                "",
                                item.url == null ? "" : item.url,
                                "",
                                Boolean.valueOf(removeWm),
                                okProxy,
                                errProxy,
                                Boolean.valueOf(saveToGallery),
                                Boolean.FALSE,
                                Boolean.valueOf(removeWm));
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + hCls + "." + hMethod + " invoke err: " + t);
                        onErr.run();
                    }
                }
            });
            return true;
        } catch (Throwable t) {
            XposedBridge.log(TAG + "callNativeSaveOne err: " + t);
            return false;
        }
    }

    static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
