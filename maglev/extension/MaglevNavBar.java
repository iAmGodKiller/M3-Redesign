package app.morphe.extension.maglev.patches.m3nav;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import app.southstar21.extension.shared.bar.BarBackdrop;
import app.southstar21.extension.shared.bar.BarIcon;
import app.southstar21.extension.shared.bar.BarSettings;
import app.southstar21.extension.shared.bar.BarSide;
import app.southstar21.extension.shared.bar.BarTab;
import app.southstar21.extension.shared.bar.FloatingBar;
import app.southstar21.extension.shared.menu.PatchesMenu;
import app.southstar21.extension.shared.settings.Dims;
import app.southstar21.extension.shared.settings.Fluid;

/**
 * Mounts southstar21's full FloatingBar (Liquid Glass, Frosted, Solid, and all 5 Material 3
 * Expressive bars + Glass/Expressive garages) inside a standalone FrameLayout overlay over
 * Maglev's ReactRootView, keeping React Native Fabric's Yoga tree completely untouched.
 *
 * Also integrates Maglev's Transfers '+' FAB as a matching detached round button beside the bar
 * (via FloatingBar.setSide), extends the active screen container beneath the hidden stock bar so
 * no black strip remains, and places the "Bar" tune button in Maglev's SETTINGS header.
 */
@SuppressLint("ViewConstructor")
final class MaglevNavBar implements FloatingBar.Listener {
    private static final String LOG_TAG = "MaglevM3Nav";
    private static final long SCAN_THROTTLE_MS = 180L;
    private static final long FALLBACK_PILL_DELAY_MS = 2500L;
    private static final long[] BOOT_DELAYS_MS = {250L, 650L, 1300L, 2600L};

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<Activity, MaglevNavBar> INSTANCES = new WeakHashMap<>();

    private final Activity activity;
    private final float density;
    private final FrameLayout contentRoot;
    private final FrameLayout host;
    private final SettingsPillButton settingsButton;
    private final View sideTapView;
    private final BarSide addSide = new BarSide(MaglevIcons.addIcon());
    private final RectF sideRect = new RectF();
    private final long startedAtMs = SystemClock.uptimeMillis();

    private final Map<String, View> tabViews = new HashMap<>();
    private final Map<String, BarIcon> cachedIcons = new HashMap<>();
    private final WeakHashMap<View, Boolean> guardedTabViews = new WeakHashMap<>();
    private final WeakHashMap<View, Boolean> guardedFabViews = new WeakHashMap<>();
    private final WeakHashMap<View, Integer> originalBottoms = new WeakHashMap<>();
    private final int[] tmpLoc = new int[2];

    private FloatingBar floating;
    private View reactRoot;
    private ViewGroup stockOuter;
    private ViewGroup stockRow;
    private WeakReference<View> fabRef = new WeakReference<>(null);
    private WeakReference<View> stockFabWrapRef = new WeakReference<>(null);
    private WeakReference<TextView> settingsHeaderRef = new WeakReference<>(null);
    private boolean attached;
    private boolean barHidden = true;
    private boolean stopped;
    private boolean dispatchingTap;
    private boolean dispatchingFabTap;
    private boolean sideRequested;
    private long lastScanMs;
    private long lastPeriodicScanMs;
    private int scanCount;
    private int lastTabMatchCount;
    private int lastIconStyle = -1;
    private String lastSignature = "";
    private boolean lastHeaderDark;
    private boolean lastButtonWarning;
    private boolean headerStyled;
    private float appliedFabShift = 0f;
    private boolean loggedBarFound;
    private boolean loggedHeaderFound;
    private boolean showingFallback;

    private final Runnable scanTask = this::scan;
    private final ViewTreeObserver.OnGlobalLayoutListener layoutListener = this::onLayoutTick;
    private final ViewTreeObserver.OnPreDrawListener preDrawListener = this::onPreDrawTick;

    private MaglevNavBar(Activity activity, FrameLayout contentRoot) {
        this.activity = activity;
        this.density = activity.getResources().getDisplayMetrics().density;
        this.contentRoot = contentRoot;

        this.host = new FrameLayout(activity);
        this.host.setClipChildren(false);
        this.host.setClipToPadding(false);
        this.host.setTranslationZ(Dims.dp(density, 24));

        // Transparent hit target laid directly over FloatingBar's drawn detached '+' side button.
        this.sideTapView = new View(activity);
        this.sideTapView.setVisibility(View.GONE);
        this.sideTapView.setClickable(true);
        this.sideTapView.setFocusable(true);
        this.sideTapView.setContentDescription("Add a link or torrent");
        this.sideTapView.setOnClickListener(v -> {
            if (!attached || activity.isFinishing() || activity.isDestroyed()) return;
            clickStockFab();
        });
        this.host.addView(this.sideTapView, new FrameLayout.LayoutParams(0, 0, Gravity.TOP | Gravity.START));

        this.settingsButton = new SettingsPillButton(activity, density);
        this.settingsButton.setVisibility(View.GONE);
        this.settingsButton.setOnClickListener(v -> {
            if (!attached || activity.isFinishing() || activity.isDestroyed()) return;
            if (showingFallback && (stopped || MaglevM3NavHelper.lastError != null || floating == null)) {
                showDiagnosticsDialog();
            } else {
                PatchesMenu.open(activity, MaglevApp.MENU, settingsButton);
            }
        });
        this.settingsButton.setOnLongClickListener(v -> {
            if (!attached || activity.isFinishing() || activity.isDestroyed()) return false;
            showDiagnosticsDialog();
            return true;
        });
        FrameLayout.LayoutParams btnLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Dims.dp(density, 40),
                Gravity.TOP | Gravity.END
        );
        btnLp.setMarginEnd(Dims.dp(density, 14));
        this.host.addView(this.settingsButton, btnLp);
    }

    static MaglevNavBar attach(Activity activity) {
        View rawContent = activity.findViewById(android.R.id.content);
        if (!(rawContent instanceof FrameLayout)) return null;
        FrameLayout content = (FrameLayout) rawContent;
        MaglevNavBar existing = INSTANCES.get(activity);
        if (existing != null && existing.attached) {
            if (existing.contentRoot == content && existing.host.getParent() == content) {
                return existing;
            }
            Log.w(LOG_TAG, "Overlay host detached or content root replaced; reattaching");
            INSTANCES.remove(activity);
            existing.detach();
        }
        MaglevNavBar bar = new MaglevNavBar(activity, content);
        INSTANCES.put(activity, bar);
        bar.start();
        Log.i(LOG_TAG, "Attached overlay host to " + activity.getClass().getName());
        return bar;
    }

    static void destroy(Activity activity) {
        MaglevNavBar bar = INSTANCES.remove(activity);
        if (bar != null) bar.detach();
    }

    void scheduleBootScans() {
        MAIN.removeCallbacks(scanTask);
        for (long delay : BOOT_DELAYS_MS) {
            MAIN.postDelayed(scanTask, delay);
        }
    }

    private void start() {
        if (attached) return;
        attached = true;
        if (host.getParent() instanceof ViewGroup && host.getParent() != contentRoot) {
            ((ViewGroup) host.getParent()).removeView(host);
        }
        if (host.getParent() != contentRoot) {
            contentRoot.addView(host, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            ));
        }
        View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        if (decor != null) {
            ViewTreeObserver vto = decor.getViewTreeObserver();
            if (vto.isAlive()) {
                vto.addOnGlobalLayoutListener(layoutListener);
                vto.addOnPreDrawListener(preDrawListener);
            }
        }
        PatchesMenu.afterRestart(activity, MaglevApp.MENU);
        MAIN.postDelayed(scanTask, 200L);
    }

    private void detach() {
        attached = false;
        MAIN.removeCallbacks(scanTask);
        View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        if (decor != null) {
            try {
                ViewTreeObserver vto = decor.getViewTreeObserver();
                if (vto.isAlive()) {
                    vto.removeOnGlobalLayoutListener(layoutListener);
                    vto.removeOnPreDrawListener(preDrawListener);
                }
            } catch (Throwable ignored) {
            }
        }
        restoreScreenBounds();
        restoreStockBar();
        restoreSideButton();
        restoreFab();
        if (floating != null) {
            try {
                floating.detach();
            } catch (Throwable ignored) {
            }
            floating = null;
        }
        if (host.getParent() instanceof ViewGroup) {
            ((ViewGroup) host.getParent()).removeView(host);
        }
    }

    private void onLayoutTick() {
        if (!attached) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastScanMs < SCAN_THROTTLE_MS) return;
        lastScanMs = now;
        scan();
    }

    private boolean onPreDrawTick() {
        if (!attached) return true;
        try {
            long now = SystemClock.uptimeMillis();
            if (!stopped && stockOuter != null && stockRow != null && stockOuter.isAttachedToWindow()) {
                if (floating != null && stockOuter.isShown() && !barHidden) {
                    if (stockOuter.getAlpha() != 0f) stockOuter.setAlpha(0f);
                    extendScreenUnderBar();
                    syncSideTapPosition();
                }
                if (!showingFallback) syncSettingsButtonPosition();
            }
            long interval = (barHidden || settingsHeaderRef.get() == null) ? 450L : 900L;
            if (now - lastPeriodicScanMs >= interval) {
                lastPeriodicScanMs = now;
                lastScanMs = now;
                scan();
            }
        } catch (Throwable t) {
            MaglevM3NavHelper.recordError("onPreDrawTick()", t);
        }
        return true;
    }

    private void scan() {
        if (!attached || activity.isFinishing() || activity.isDestroyed()) return;
        View liveContent = activity.findViewById(android.R.id.content);
        if (liveContent instanceof FrameLayout && (liveContent != contentRoot || host.getParent() != contentRoot)) {
            MaglevNavBar rebound = attach(activity);
            if (rebound != null && rebound != this) {
                rebound.scheduleBootScans();
            }
            return;
        }
        scanCount++;
        try {
            if (contentRoot.getChildCount() > 1 && contentRoot.getChildAt(contentRoot.getChildCount() - 1) != host) {
                host.bringToFront();
            }
        } catch (Throwable t) {
            MaglevM3NavHelper.recordError("host.bringToFront()", t);
        }

        View candidateRoot = findReactRoot();
        if (candidateRoot != null && reactRoot != candidateRoot) {
            reactRoot = candidateRoot;
            if (floating != null) {
                try {
                    floating.setBackdrop(BarBackdrop.of(reactRoot));
                } catch (Throwable t) {
                    MaglevM3NavHelper.recordError("setBackdrop()", t);
                }
            }
        }

        // Always update Settings/fallback button independently so a FloatingBar failure can never hide it.
        try {
            updateSettingsButton(reactRoot);
        } catch (Throwable t) {
            MaglevM3NavHelper.recordError("updateSettingsButton()", t);
        }

        if (reactRoot == null || stopped) return;

        try {
            int pageColor = MaglevBar.findPageColor(stockOuter != null ? stockOuter : reactRoot);
            if (pageColor != 0 && MaglevApp.updateThemeFromPageColor(pageColor)) {
                headerStyled = false;
                if (floating != null) floating.refresh();
            }

            if (!BarSettings.ON.get()) {
                restoreScreenBounds();
                restoreStockBar();
                restoreSideButton();
                restoreFab();
                if (floating != null) {
                    floating.setHidden(true);
                    barHidden = true;
                }
                return;
            }

            MaglevBar.FoundBar found = MaglevBar.find(activity, reactRoot);
            if (found == null) {
                lastTabMatchCount = 0;
                barHidden = true;
                if (floating != null) floating.setHidden(true);
                restoreSideButton();
                restoreFab();
                return;
            }

            lastTabMatchCount = found.tabs.size();
            if (!loggedBarFound) {
                loggedBarFound = true;
                Log.i(LOG_TAG, "Found Maglev tab bar with " + found.tabs.size() + " tabs");
            }

            stockOuter = found.outer;
            stockRow = found.row;

            int barBg = MaglevBar.findPageColor(stockOuter);
            if (barBg != 0 && MaglevApp.updateThemeFromPageColor(barBg)) {
                headerStyled = false;
                if (floating != null) floating.refresh();
            }

            if (floating == null && !stopped) {
                floating = FloatingBar.attach(host, this);
                floating.setBackdrop(BarBackdrop.of(reactRoot));
                floating.setEdgeBlur(true);
                sideTapView.bringToFront();
                settingsButton.bringToFront();
            }

            if (floating != null && !stopped) {
                hideStockBar();
                extendScreenUnderBar();
                syncTabs(found.tabs);
                if (barHidden) {
                    barHidden = false;
                    floating.setHidden(false);
                }
                syncSideButton(reactRoot);
            }
        } catch (Throwable t) {
            MaglevM3NavHelper.recordError("scan()", t);
            restoreScreenBounds();
            restoreStockBar();
            restoreSideButton();
            restoreFab();
            try {
                updateSettingsButton(reactRoot);
            } catch (Throwable ignored) {
            }
        }
    }

    /** Prefer ReactRootView/ReactSurfaceView; otherwise choose the largest visible child of contentRoot. */
    private View findReactRoot() {
        View largest = null;
        long largestArea = 0L;
        for (int i = 0; i < contentRoot.getChildCount(); i++) {
            View c = contentRoot.getChildAt(i);
            if (c == host || c.getVisibility() != View.VISIBLE) continue;
            int w = c.getWidth(), h = c.getHeight();
            if (w <= 0 || h <= 0) continue;
            String cls = c.getClass().getName();
            if (cls.contains("ReactRoot") || cls.contains("ReactSurface")) {
                return c;
            }
            long area = (long) w * h;
            if (area > largestArea) {
                largestArea = area;
                largest = c;
            }
        }
        return largest;
    }

    private void syncTabs(List<MaglevBar.TabInfo> foundTabs) {
        if (floating == null) return;
        int iconStyle = MaglevSettings.ICON_STYLE.get();
        if (iconStyle != lastIconStyle) {
            cachedIcons.clear();
            lastIconStyle = iconStyle;
            lastSignature = "";
        }

        StringBuilder sig = new StringBuilder();
        List<BarTab> barTabs = new ArrayList<>(foundTabs.size());
        String selectedId = null;

        tabViews.clear();
        for (MaglevBar.TabInfo info : foundTabs) {
            tabViews.put(info.id, info.view);
            guardStockTabTouch(info.view);

            BarIcon icon = cachedIcons.get(info.id);
            if (icon == null || iconStyle == MaglevIcons.STYLE_ORIGINAL) {
                icon = MaglevIcons.forTab(info.id, iconStyle, info.view);
                cachedIcons.put(info.id, icon);
            }

            BarTab bt = new BarTab(info.id, info.label, icon);
            if (info.badge != 0) bt = bt.badge(info.badge);
            barTabs.add(bt);

            if (info.selected) selectedId = info.id;
            sig.append(info.id).append(':').append(info.badge).append('|');
        }

        String nextSig = sig.toString();
        if (!nextSig.equals(lastSignature)) {
            lastSignature = nextSig;
            floating.setTabs(barTabs);
        }
        if (selectedId != null) {
            floating.select(selectedId);
        }
    }

    private void hideStockBar() {
        if (stockOuter == null) return;
        if (stockOuter.getAlpha() != 0f) stockOuter.setAlpha(0f);
        if (stockOuter.getImportantForAccessibility() != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
            stockOuter.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
    }

    /**
     * Maglev's BottomTabBar is in-flow (not position:absolute), so hiding stockOuter leaves a blank
     * dark band below the screen scene. Extend full-width scene/scroll containers down to the bottom
     * of BottomTabView without mutating Yoga children so content flows cleanly behind the floating bar.
     */
    private void extendScreenUnderBar() {
        if (stockOuter == null) return;
        ViewParent parent = stockOuter.getParent();
        if (!(parent instanceof ViewGroup)) return;
        ViewGroup tabHost = (ViewGroup) parent;
        int hostH = tabHost.getHeight();
        int stockH = stockOuter.getHeight();
        int stockTop = stockOuter.getTop();
        if (hostH <= 0 || stockH <= 0 || stockTop <= 0) return;

        int minW = Math.round(stockOuter.getWidth() * 0.88f);
        if (tabHost.getClipChildren()) tabHost.setClipChildren(false);
        if (tabHost.getClipToPadding()) tabHost.setClipToPadding(false);

        for (int i = 0; i < tabHost.getChildCount(); i++) {
            View child = tabHost.getChildAt(i);
            if (child == stockOuter || child.getVisibility() != View.VISIBLE) continue;
            if (child.getWidth() < minW) continue;
            if (child.getTop() > stockTop - 200) continue;
            int b = child.getBottom();
            // Extend only full-screen scene siblings that currently stop at the stock bar (or were already extended).
            if ((Math.abs(b - stockTop) <= 16 || originalBottoms.containsKey(child)) && b != hostH) {
                extendViewAndDescendants(child, hostH, 0, stockH, minW, 0);
            }
        }
    }

    private void extendViewAndDescendants(View view, int hostH, int parentTopInHost, int stockH, int minW, int depth) {
        if (view == null || view.getVisibility() != View.VISIBLE || depth > 8) return;
        if (view.getWidth() < minW) return;
        int targetBottom = hostH - parentTopInHost;
        int curBottom = view.getBottom();
        if (curBottom >= targetBottom - stockH - 20 && curBottom < targetBottom) {
            if (!originalBottoms.containsKey(view)) {
                originalBottoms.put(view, curBottom);
            }
            view.setBottom(targetBottom);
        } else if (curBottom != targetBottom) {
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            if (vg.getClipChildren()) vg.setClipChildren(false);
            if (vg.getClipToPadding()) vg.setClipToPadding(false);
            int nextParentTop = parentTopInHost + vg.getTop();
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child != stockOuter && child.getVisibility() == View.VISIBLE && child.getWidth() >= minW) {
                    extendViewAndDescendants(child, hostH, nextParentTop, stockH, minW, depth + 1);
                }
            }
        }
    }

    private void restoreScreenBounds() {
        if (originalBottoms.isEmpty()) return;
        for (Map.Entry<View, Integer> entry : originalBottoms.entrySet()) {
            View v = entry.getKey();
            Integer orig = entry.getValue();
            if (v != null && orig != null && v.isAttachedToWindow()) {
                try {
                    v.setBottom(orig);
                } catch (Throwable ignored) {
                }
            }
        }
        originalBottoms.clear();
    }

    private void restoreStockBar() {
        if (stockOuter != null) {
            stockOuter.setAlpha(1f);
            stockOuter.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private void guardStockTabTouch(View tabView) {
        if (guardedTabViews.containsKey(tabView)) return;
        guardedTabViews.put(tabView, Boolean.TRUE);
        tabView.setOnTouchListener((v, e) -> !dispatchingTap && floating != null && !barHidden && !stopped);
    }

    @SuppressLint("ClickableViewAccessibility")
    private void guardStockFabTouch(View fabView) {
        if (guardedFabViews.containsKey(fabView)) return;
        guardedFabViews.put(fabView, Boolean.TRUE);
        fabView.setOnTouchListener((v, e) -> !dispatchingFabTap && sideRequested && floating != null && !barHidden && !stopped);
    }

    private void clickStockTab(String id) {
        View target = tabViews.get(id);
        if (target == null || !target.isAttachedToWindow()) {
            scan();
            target = tabViews.get(id);
        }
        if (target == null) return;
        dispatchSyntheticTap(target, false);
        MAIN.postDelayed(scanTask, 90L);
    }

    private void clickStockFab() {
        View fab = fabRef.get();
        if ((fab == null || !fab.isAttachedToWindow() || !fab.isShown()) && reactRoot != null) {
            fab = MaglevBar.findAddFab(reactRoot, reactRoot.getHeight(), tmpLoc, 0);
            if (fab != null) fabRef = new WeakReference<>(fab);
        }
        if (fab == null) return;
        dispatchSyntheticTap(fab, true);
        MAIN.postDelayed(scanTask, 120L);
    }

    /** Synthesizes a real down/up MotionEvent at reactRoot coordinates so RN Fabric Pressable triggers navigation & haptics. */
    private void dispatchSyntheticTap(View target, boolean isFab) {
        View dispatchTarget = reactRoot != null ? reactRoot : target;
        int[] tLoc = new int[2];
        int[] rLoc = new int[2];
        target.getLocationInWindow(tLoc);
        dispatchTarget.getLocationInWindow(rLoc);
        float x = (tLoc[0] - rLoc[0]) + target.getWidth() * 0.5f;
        float y = (tLoc[1] - rLoc[1]) + target.getHeight() * 0.5f;
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(downTime, downTime + 20L, MotionEvent.ACTION_UP, x, y, 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        if (isFab) dispatchingFabTap = true;
        else dispatchingTap = true;
        try {
            boolean handled = dispatchTarget.dispatchTouchEvent(down);
            dispatchTarget.dispatchTouchEvent(up);
            if (!handled) target.performClick();
        } catch (Throwable t) {
            try {
                target.performClick();
            } catch (Throwable ignored) {
            }
        } finally {
            if (isFab) dispatchingFabTap = false;
            else dispatchingTap = false;
            down.recycle();
            up.recycle();
        }
    }

    private void syncSideButton(View root) {
        if (floating == null || barHidden || stopped || !MaglevSettings.INTEGRATED_ADD_BUTTON.get() || !floating.hasRoomForSide()) {
            restoreSideButton();
            adjustFab(root);
            return;
        }
        View fab = MaglevBar.findAddFab(root, root.getHeight(), tmpLoc, 0);
        if (fab == null) {
            restoreSideButton();
            restoreFab();
            return;
        }
        restoreFab();
        fabRef = new WeakReference<>(fab);
        guardStockFabTouch(fab);

        View wrap = MaglevBar.findAddFabWrapper(fab);
        View prevWrap = stockFabWrapRef.get();
        if (prevWrap != null && prevWrap != wrap) {
            prevWrap.setAlpha(1f);
            prevWrap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }
        stockFabWrapRef = new WeakReference<>(wrap);
        if (wrap.getAlpha() != 0f) wrap.setAlpha(0f);
        if (wrap.getImportantForAccessibility() != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
            wrap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }

        if (!sideRequested) {
            sideRequested = true;
            floating.setSide(addSide);
            sideTapView.bringToFront();
        }
        syncSideTapPosition();
    }

    private void syncSideTapPosition() {
        if (!sideRequested || floating == null || barHidden || stopped || !floating.side(sideRect)) {
            if (sideTapView.getVisibility() != View.GONE) {
                sideTapView.setVisibility(View.GONE);
            }
            return;
        }
        int left = Math.round(sideRect.left);
        int top = Math.round(sideRect.top);
        int w = Math.max(1, Math.round(sideRect.width()));
        int h = Math.max(1, Math.round(sideRect.height()));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) sideTapView.getLayoutParams();
        if (lp.leftMargin != left || lp.topMargin != top || lp.width != w || lp.height != h) {
            lp.leftMargin = left;
            lp.topMargin = top;
            lp.width = w;
            lp.height = h;
            sideTapView.setLayoutParams(lp);
        }
        if (sideTapView.getVisibility() != View.VISIBLE) {
            sideTapView.setVisibility(View.VISIBLE);
            sideTapView.bringToFront();
        }
    }

    private void restoreSideButton() {
        if (sideRequested) {
            sideRequested = false;
            if (floating != null) {
                try {
                    floating.setSide(null);
                } catch (Throwable ignored) {
                }
            }
        }
        if (sideTapView.getVisibility() != View.GONE) {
            sideTapView.setVisibility(View.GONE);
        }
        View wrap = stockFabWrapRef.get();
        if (wrap != null) {
            wrap.setAlpha(1f);
            wrap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
            stockFabWrapRef = new WeakReference<>(null);
        }
    }

    private void adjustFab(View root) {
        if (!MaglevSettings.RAISE_FAB.get() || floating == null || stockOuter == null || barHidden) {
            restoreFab();
            return;
        }
        int extra = floating.height() - stockOuter.getHeight();
        if (extra <= 0) {
            restoreFab();
            return;
        }
        View fab = fabRef.get();
        if (fab == null || !fab.isAttachedToWindow()) {
            fab = MaglevBar.findAddFab(root, root.getHeight(), tmpLoc, 0);
            if (fab != null) fabRef = new WeakReference<>(fab);
        }
        if (fab != null) {
            float targetShift = -extra;
            if (Math.abs(appliedFabShift - targetShift) > 1f) {
                appliedFabShift = targetShift;
                fab.animate().translationY(targetShift).setDuration(140L).start();
            }
        }
    }

    private void restoreFab() {
        View fab = fabRef.get();
        if (fab != null && appliedFabShift != 0f) {
            appliedFabShift = 0f;
            fab.animate().translationY(0f).setDuration(140L).start();
        }
    }

    @SuppressWarnings("deprecation")
    private int statusBarTopPx() {
        try {
            WindowInsets insets = host.getRootWindowInsets();
            if (insets != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    return insets.getInsets(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
                }
                return insets.getSystemWindowInsetTop();
            }
        } catch (Throwable ignored) {
        }
        return Dims.dp(density, 36);
    }

    private void updateSettingsButton(View root) {
        boolean barBroken = stopped || MaglevM3NavHelper.lastError != null;
        boolean elapsed = SystemClock.uptimeMillis() - startedAtMs >= FALLBACK_PILL_DELAY_MS;
        boolean dark = true;
        try {
            dark = MaglevApp.INSTANCE.dark(activity);
        } catch (Throwable t) {
            MaglevM3NavHelper.recordError("dark()", t);
            barBroken = true;
        }

        TextView header = null;
        if (root != null) {
            try {
                if (MaglevSettings.HEADER_BUTTON.get()) {
                    header = MaglevBar.findSettingsHeader(root, density);
                }
            } catch (Throwable t) {
                MaglevM3NavHelper.recordError("findSettingsHeader()", t);
                barBroken = true;
            }
        }
        boolean needFallback = barBroken || (elapsed && floating == null);

        if (header != null) {
            showingFallback = false;
            settingsHeaderRef = new WeakReference<>(header);
            if (!loggedHeaderFound) {
                loggedHeaderFound = true;
                Log.i(LOG_TAG, "Found Maglev SETTINGS header button anchor");
            }
            applyButtonStyle(dark, barBroken);
            positionSettingsButton(header);
            if (settingsButton.getVisibility() != View.VISIBLE) {
                settingsButton.setVisibility(View.VISIBLE);
                settingsButton.bringToFront();
            }
            return;
        }

        settingsHeaderRef = new WeakReference<>(null);
        if (needFallback) {
            showingFallback = true;
            applyButtonStyle(dark, true);
            int targetTop = statusBarTopPx() + Dims.dp(density, 8);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) settingsButton.getLayoutParams();
            if (Math.abs(lp.topMargin - targetTop) > 1) {
                lp.topMargin = targetTop;
                settingsButton.setLayoutParams(lp);
            }
            if (settingsButton.getVisibility() != View.VISIBLE) {
                settingsButton.setVisibility(View.VISIBLE);
                settingsButton.bringToFront();
            }
            return;
        }

        showingFallback = false;
        if (settingsButton.getVisibility() != View.GONE) {
            settingsButton.setVisibility(View.GONE);
        }
    }

    private void applyButtonStyle(boolean dark, boolean warning) {
        if (!headerStyled || dark != lastHeaderDark || warning != lastButtonWarning) {
            headerStyled = true;
            lastHeaderDark = dark;
            lastButtonWarning = warning;
            settingsButton.applyTheme(dark, warning);
        }
    }

    private void syncSettingsButtonPosition() {
        if (settingsButton.getVisibility() != View.VISIBLE || showingFallback) return;
        TextView header = settingsHeaderRef.get();
        if (header == null || !header.isAttachedToWindow() || !header.isShown()) {
            settingsButton.setVisibility(View.GONE);
            return;
        }
        positionSettingsButton(header);
    }

    private void positionSettingsButton(TextView header) {
        header.getLocationInWindow(tmpLoc);
        int headerCenterY = tmpLoc[1] + header.getHeight() / 2;
        host.getLocationInWindow(tmpLoc);
        int targetTop = Math.round(headerCenterY - tmpLoc[1] - Dims.dp(density, 20));
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) settingsButton.getLayoutParams();
        if (Math.abs(lp.topMargin - targetTop) > 1) {
            lp.topMargin = Math.max(Dims.dp(density, 4), targetTop);
            settingsButton.setLayoutParams(lp);
        }
    }

    private void showDiagnosticsDialog() {
        String report = buildDiagnosticReport();
        ScrollView scroll = new ScrollView(activity);
        TextView body = new TextView(activity);
        body.setText(report);
        body.setTextIsSelectable(true);
        body.setTextSize(11.5f);
        body.setTypeface(Typeface.MONOSPACE);
        int pad = Dims.dp(density, 14);
        body.setPadding(pad, pad, pad, pad);
        scroll.addView(body);

        new AlertDialog.Builder(activity)
                .setTitle("M3-Redesign Maglev Diagnostics")
                .setView(scroll)
                .setPositiveButton("Open Bar Menu", (d, w) -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        PatchesMenu.open(activity, MaglevApp.MENU, settingsButton);
                    }
                })
                .setNeutralButton("Copy", (d, w) -> {
                    try {
                        ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("Maglev M3 Diagnostics", report));
                            Toast.makeText(activity, "Copied diagnostics", Toast.LENGTH_SHORT).show();
                        }
                    } catch (Throwable ignored) {
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private String buildDiagnosticReport() {
        StringBuilder sb = new StringBuilder();
        try {
            PackageInfo pi = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            sb.append("pkg=").append(activity.getPackageName())
                    .append(" v=").append(pi.versionName)
                    .append(" (").append(pi.getLongVersionCode()).append(")\n");
        } catch (Throwable t) {
            sb.append("pkg=").append(activity.getPackageName()).append('\n');
        }
        sb.append("sdk=").append(Build.VERSION.SDK_INT)
                .append(" density=").append(density).append('\n');
        sb.append("installCalled=").append(MaglevM3NavHelper.installCalled)
                .append(" onActivityReady=").append(MaglevM3NavHelper.activityReadyCalled)
                .append(" act=").append(MaglevM3NavHelper.lastActivityName).append('\n');
        sb.append("barOn=").append(safeBarOn())
                .append(" floating=").append(floating != null)
                .append(" stopped=").append(stopped)
                .append(" barHidden=").append(barHidden)
                .append(" tabs=").append(lastTabMatchCount)
                .append(" scans=").append(scanCount).append('\n');
        View liveContent = activity.findViewById(android.R.id.content);
        sb.append("host=").append(host.getWidth()).append("x").append(host.getHeight())
                .append(" z=").append(host.getZ())
                .append(" hostParent=").append(host.getParent() == null ? "null" : host.getParent().getClass().getSimpleName())
                .append(" contentMatch=").append(liveContent == contentRoot)
                .append(" contentChildren=").append(contentRoot.getChildCount()).append('\n');
        for (int i = 0; i < contentRoot.getChildCount(); i++) {
            View c = contentRoot.getChildAt(i);
            sb.append("  [").append(i).append("] ").append(c.getClass().getSimpleName())
                    .append(" ").append(c.getWidth()).append("x").append(c.getHeight())
                    .append(" vis=").append(c.getVisibility())
                    .append(" z=").append(c.getZ())
                    .append(c == host ? " (HOST)" : "")
                    .append(c == reactRoot ? " (ROOT)" : "").append('\n');
        }
        if (MaglevM3NavHelper.lastError != null) {
            sb.append("\nLAST ERROR @ ").append(MaglevM3NavHelper.lastErrorWhere).append(":\n");
            StringWriter sw = new StringWriter();
            MaglevM3NavHelper.lastError.printStackTrace(new PrintWriter(sw));
            String trace = sw.toString();
            if (trace.length() > 1600) trace = trace.substring(0, 1600) + "...";
            sb.append(trace).append('\n');
        }
        sb.append('\n').append(MaglevBar.describeTree(activity, reactRoot));
        return sb.toString();
    }

    private static String safeBarOn() {
        try {
            return String.valueOf(BarSettings.ON.get());
        } catch (Throwable t) {
            return "ERR:" + t.getClass().getSimpleName();
        }
    }

    // region FloatingBar.Listener

    @Override
    public void onTab(BarTab tab) {
        clickStockTab(tab.id);
    }

    @Override
    public void onReselect(BarTab tab) {
        clickStockTab(tab.id);
    }

    @Override
    public boolean onHold(BarTab tab) {
        if (!MaglevSettings.LONG_PRESS_MENU.get()) return false;
        if ("settings".equals(tab.id) || "index".equals(tab.id)) {
            PatchesMenu.open(activity, MaglevApp.MENU, floating != null ? floating.view() : host);
            return true;
        }
        return false;
    }

    @Override
    public void onReserve(int px, boolean floats) {
        if (reactRoot != null && !barHidden) {
            syncSideButton(reactRoot);
        }
    }

    @Override
    public void onStopped() {
        stopped = true;
        restoreScreenBounds();
        restoreStockBar();
        restoreSideButton();
        restoreFab();
        floating = null;
        try {
            updateSettingsButton(reactRoot);
        } catch (Throwable ignored) {
        }
    }

    // endregion

    /** Crisp Material 3 Expressive pill button placed in Maglev's SETTINGS header (or fallback corner on error). */
    private static final class SettingsPillButton extends LinearLayout {
        private final TuneIconView iconView;
        private final TextView label;
        private final float density;

        SettingsPillButton(Activity activity, float density) {
            super(activity);
            this.density = density;
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(Dims.dp(density, 12), 0, Dims.dp(density, 14), 0);
            setContentDescription("Open M3-Redesign Bar and Style settings");

            iconView = new TuneIconView(activity);
            int iconSize = Dims.dp(density, 18);
            addView(iconView, new LayoutParams(iconSize, iconSize));

            label = new TextView(activity);
            label.setText("Bar");
            label.setTextSize(13f);
            label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            LayoutParams labelLp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            labelLp.setMarginStart(Dims.dp(density, 6));
            addView(label, labelLp);

            Fluid.press(this);
            applyTheme(true, false);
        }

        void applyTheme(boolean dark, boolean warning) {
            label.setText(warning ? "Bar !" : "Bar");
            int bg;
            int fg;
            int border;
            if (warning) {
                bg = dark ? 0xFF4B1D1D : 0xFFFFDAD6;
                fg = dark ? 0xFFFFB4AB : 0xFF410002;
                border = dark ? 0x80FFB4AB : 0x80BA1A1A;
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    bg = getContext().getColor(dark ? android.R.color.system_accent1_700 : android.R.color.system_accent1_100);
                    fg = getContext().getColor(dark ? android.R.color.system_accent1_100 : android.R.color.system_accent1_800);
                    border = (getContext().getColor(dark ? android.R.color.system_accent1_200 : android.R.color.system_accent1_600) & 0x00FFFFFF) | (80 << 24);
                } catch (Throwable ignored) {
                    bg = dark ? 0xFF283516 : 0xFFE3F4C5;
                    fg = dark ? 0xFFCCFF00 : 0xFF2E4E00;
                    border = dark ? 0x50CCFF00 : 0x404D7C0F;
                }
            } else {
                bg = dark ? 0xFF283516 : 0xFFE3F4C5;
                fg = dark ? 0xFFCCFF00 : 0xFF2E4E00;
                border = dark ? 0x50CCFF00 : 0x404D7C0F;
            }
            GradientDrawable pill = new GradientDrawable();
            pill.setShape(GradientDrawable.RECTANGLE);
            pill.setCornerRadius(Dims.dp(density, 20));
            pill.setColor(bg);
            pill.setStroke(Math.max(1, Dims.dp(density, 1)), border);
            setBackground(pill);
            label.setTextColor(fg);
            iconView.setColor(fg);
        }
    }

    private static final class TuneIconView extends View {
        private int color = Color.WHITE;

        TuneIconView(Activity activity) {
            super(activity);
        }

        void setColor(int color) {
            this.color = color;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            MaglevIcons.drawTuneIcon(canvas, Math.min(getWidth(), getHeight()), color);
        }
    }
}
