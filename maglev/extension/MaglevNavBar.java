package app.morphe.extension.maglev.patches.m3nav;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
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
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import app.southstar21.extension.shared.bar.BarBackdrop;
import app.southstar21.extension.shared.bar.BarIcon;
import app.southstar21.extension.shared.bar.BarKit;
import app.southstar21.extension.shared.bar.BarSettings;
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
 * Also integrates the Material 3 Expressive "Bar" tune button directly into the top-right
 * corner of Maglev's SETTINGS header so PatchesMenu is always one tap away.
 */
@SuppressLint("ViewConstructor")
final class MaglevNavBar implements FloatingBar.Listener {
    private static final String LOG_TAG = "MaglevM3Nav";
    private static final long SCAN_THROTTLE_MS = 180L;
    private static final long[] BOOT_DELAYS_MS = {300L, 800L, 1600L, 2800L};

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<Activity, MaglevNavBar> INSTANCES = new WeakHashMap<>();

    private final Activity activity;
    private final float density;
    private final FrameLayout contentRoot;
    private final FrameLayout host;
    private final SettingsPillButton settingsButton;

    private final Map<String, View> tabViews = new HashMap<>();
    private final Map<String, BarIcon> cachedIcons = new HashMap<>();
    private final WeakHashMap<View, Boolean> guardedTabViews = new WeakHashMap<>();
    private final int[] tmpLoc = new int[2];

    private FloatingBar floating;
    private View reactRoot;
    private ViewGroup stockOuter;
    private ViewGroup stockRow;
    private WeakReference<View> fabRef = new WeakReference<>(null);
    private WeakReference<TextView> settingsHeaderRef = new WeakReference<>(null);
    private boolean attached;
    private boolean barHidden = true;
    private boolean stopped;
    private boolean dispatchingTap;
    private long lastScanMs;
    private int lastIconStyle = -1;
    private String lastSignature = "";
    private boolean lastHeaderDark;
    private boolean headerStyled;
    private float appliedFabShift = 0f;

    private boolean loggedBarFound;
    private boolean loggedHeaderFound;
    private long lastPeriodicScanMs;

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

        this.settingsButton = new SettingsPillButton(activity, density);
        this.settingsButton.setVisibility(View.GONE);
        this.settingsButton.setOnClickListener(v -> {
            if (!attached || activity.isFinishing() || activity.isDestroyed()) return;
            PatchesMenu.open(activity, MaglevApp.MENU, settingsButton);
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
        MaglevNavBar existing = INSTANCES.get(activity);
        if (existing != null && existing.attached) return existing;
        View rawContent = activity.findViewById(android.R.id.content);
        if (!(rawContent instanceof FrameLayout)) return null;
        FrameLayout content = (FrameLayout) rawContent;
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
        for (long delay : BOOT_DELAYS_MS) {
            MAIN.postDelayed(scanTask, delay);
        }
    }

    private void start() {
        if (attached) return;
        attached = true;
        contentRoot.addView(host, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        if (decor != null) {
            ViewTreeObserver vto = decor.getViewTreeObserver();
            vto.addOnGlobalLayoutListener(layoutListener);
            vto.addOnPreDrawListener(preDrawListener);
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
        restoreStockBar();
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
        if (!attached || stopped) return true;
        try {
            long now = SystemClock.uptimeMillis();
            if (stockOuter != null && stockRow != null && stockOuter.isAttachedToWindow()) {
                if (floating != null && stockOuter.isShown() && !barHidden) {
                    if (stockOuter.getAlpha() != 0f) stockOuter.setAlpha(0f);
                }
                syncSettingsButtonPosition();
            }
            // Fallback periodic scan in case RN screen/tab transitions do not fire OnGlobalLayout.
            long interval = (barHidden || settingsHeaderRef.get() == null) ? 450L : 900L;
            if (now - lastPeriodicScanMs >= interval) {
                lastPeriodicScanMs = now;
                lastScanMs = now;
                scan();
            }
        } catch (Throwable t) {
            Log.w(LOG_TAG, "preDraw skipped: " + t.getMessage());
        }
        return true;
    }

    private void scan() {
        if (!attached || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            // Ensure host stays above ReactRootView if RN added sibling overlays.
            if (contentRoot.getChildCount() > 1 && contentRoot.getChildAt(contentRoot.getChildCount() - 1) != host) {
                host.bringToFront();
            }

            View candidateRoot = findReactRoot();
            if (candidateRoot == null) return;
            if (reactRoot != candidateRoot) {
                reactRoot = candidateRoot;
                if (floating != null) {
                    floating.setBackdrop(BarBackdrop.of(reactRoot));
                }
            }

            // Detect theme updates even before bar is found.
            int pageColor = MaglevBar.findPageColor(stockOuter != null ? stockOuter : reactRoot);
            if (pageColor != 0 && MaglevApp.updateThemeFromPageColor(pageColor)) {
                headerStyled = false;
                if (floating != null) floating.refresh();
            }

            if (!BarSettings.ON.get()) {
                restoreStockBar();
                restoreFab();
                if (floating != null) {
                    floating.setHidden(true);
                    barHidden = true;
                }
                updateSettingsButton(reactRoot);
                return;
            }

            MaglevBar.FoundBar found = MaglevBar.find(activity, reactRoot);
            if (found == null) {
                barHidden = true;
                if (floating != null) floating.setHidden(true);
                restoreFab();
                updateSettingsButton(reactRoot);
                return;
            }

            if (!loggedBarFound) {
                loggedBarFound = true;
                Log.i(LOG_TAG, "Found Maglev tab bar with " + found.tabs.size() + " tabs");
            }

            stockOuter = found.outer;
            stockRow = found.row;

            // Update theme from stock tab bar's opaque background (OLED / Dim / Light).
            int barBg = MaglevBar.findPageColor(stockOuter);
            if (barBg != 0 && MaglevApp.updateThemeFromPageColor(barBg)) {
                headerStyled = false;
                if (floating != null) floating.refresh();
            }

            if (floating == null && !stopped) {
                floating = FloatingBar.attach(host, this);
                floating.setBackdrop(BarBackdrop.of(reactRoot));
                floating.setEdgeBlur(true);
                // Keep our integrated Settings pill button above the bar overlay.
                settingsButton.bringToFront();
            }

            if (floating != null && !stopped) {
                hideStockBar();
                syncTabs(found.tabs);
                if (barHidden) {
                    barHidden = false;
                    floating.setHidden(false);
                }
                adjustFab(reactRoot);
            }

            updateSettingsButton(reactRoot);
        } catch (Throwable t) {
            Log.e(LOG_TAG, "scan failed", t);
        }
    }

    private View findReactRoot() {
        for (int i = 0; i < contentRoot.getChildCount(); i++) {
            View c = contentRoot.getChildAt(i);
            if (c != host && c.getVisibility() == View.VISIBLE && c.getWidth() > 0 && c.getHeight() > 0) {
                return c;
            }
        }
        return null;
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

    /** Synthesizes a real down/up MotionEvent at reactRoot coordinates so RN Fabric Pressable triggers navigation & haptics. */
    private void clickStockTab(String id) {
        View target = tabViews.get(id);
        if (target == null || !target.isAttachedToWindow()) {
            scan();
            target = tabViews.get(id);
        }
        if (target == null) return;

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
        dispatchingTap = true;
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
            dispatchingTap = false;
            down.recycle();
            up.recycle();
        }
        MAIN.postDelayed(scanTask, 90L);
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

    private void updateSettingsButton(View root) {
        if (!MaglevSettings.HEADER_BUTTON.get()) {
            settingsHeaderRef = new WeakReference<>(null);
            if (settingsButton.getVisibility() != View.GONE) settingsButton.setVisibility(View.GONE);
            return;
        }
        TextView header = MaglevBar.findSettingsHeader(root, density);
        if (header == null) {
            settingsHeaderRef = new WeakReference<>(null);
            if (settingsButton.getVisibility() != View.GONE) settingsButton.setVisibility(View.GONE);
            return;
        }
        settingsHeaderRef = new WeakReference<>(header);
        if (!loggedHeaderFound) {
            loggedHeaderFound = true;
            Log.i(LOG_TAG, "Found Maglev SETTINGS header button anchor");
        }
        boolean dark = MaglevApp.INSTANCE.dark(activity);
        if (!headerStyled || dark != lastHeaderDark) {
            headerStyled = true;
            lastHeaderDark = dark;
            settingsButton.applyTheme(dark);
        }
        positionSettingsButton(header);
        if (settingsButton.getVisibility() != View.VISIBLE) {
            settingsButton.setVisibility(View.VISIBLE);
            settingsButton.bringToFront();
        }
    }

    private void syncSettingsButtonPosition() {
        if (settingsButton.getVisibility() != View.VISIBLE) return;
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
            adjustFab(reactRoot);
        }
    }

    @Override
    public void onStopped() {
        stopped = true;
        restoreStockBar();
        restoreFab();
        floating = null;
    }

    // endregion

    /** Crisp Material 3 Expressive pill button placed in Maglev's SETTINGS header. */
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
            applyTheme(true);
        }

        void applyTheme(boolean dark) {
            int bg;
            int fg;
            int border;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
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
