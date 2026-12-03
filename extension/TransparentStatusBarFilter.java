package app.morphe.extension.music.patches.miniplayer;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Standalone runtime hook for YouTube Music's "Transparent status bar" patch.
 *
 * Design highlights:
 * - Strips ONLY top status-bar & top display-cutout insets on android.R.id.content while preserving
 *   navigation bar, IME (keyboard), and landscape side display-cutout insets 100% intact.
 * - Re-dispatches the real unstripped WindowInsets directly to @id/player_page so expanded Now Playing,
 *   Lyrics, and Up Next keep their native top safe area without adding padding to player_page itself
 *   (which would otherwise corrupt both stock and M3 Redesign collapsed miniplayers).
 * - Silences DecorView's statusBarBackground on its very own OnLayoutChange pass for zero single-frame
 *   black flashes, and clears canvas-drawn scrims (CoordinatorLayout, AppBarLayout, CollapsingToolbarLayout,
 *   DrawerLayout, ScrimInsetsFrameLayout) via cached public setters + R8-immune Drawable field clearing.
 * - Protects Search input pills, filter chips, cards, and buttons from background clearing, keeps
 *   Samples video feeds full-bleed to y = 0, and keeps Settings/Preference lists cleanly below their
 *   transparent padded Toolbar.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class TransparentStatusBarFilter {

    private static final int MAX_TREE_DEPTH = 24;
    private static final long CALM_RESCAN_INTERVAL_MS = 450L;

    private static volatile boolean idsResolved = false;
    private static int playerPageId = 0;
    private static int pivotBarId = 0;

    private static volatile boolean lifecycleRegistered = false;

    private static final Set<View> hookedDecorViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> hookedContentInsetViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> hookedSysStatusBgViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<Activity> pausedActivities =
            Collections.newSetFromMap(new WeakHashMap<>());

    private static final Map<Window, Long> lastInsetsApplyMs = new WeakHashMap<>();
    private static final Map<View, Integer> realStatusBarHeightByDecor = new WeakHashMap<>();
    private static final Map<View, WindowInsets> lastRealWindowInsetsByDecor = new WeakHashMap<>();
    private static final Map<View, WindowInsets> lastDispatchedPlayerInsets = new WeakHashMap<>();
    private static final Map<View, Long> lastFullScanByDecor = new WeakHashMap<>();
    private static final Map<View, Boolean> dirtyDecorViews = new WeakHashMap<>();

    // Enforced O(k) per frame in OnPreDrawListener so YT Music scroll/theme animations cannot re-darken them
    private static final Set<View> suppressedTopScrims =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> clearedTopBarBgViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> clearedRootTopPaddingViews =
            Collections.newSetFromMap(new WeakHashMap<>());

    // Orientation-aware spacing trackers: remember exact px added so portrait <-> landscape rotates cleanly
    private static final Map<View, Integer> appBarAppliedMarginPx = new WeakHashMap<>();
    private static final Map<View, WeakReference<View>> appBarSpacedChildRef = new WeakHashMap<>();
    private static final Map<View, Integer> headerAppliedPadPx = new WeakHashMap<>();

    // Tracks vertical scrollers extended behind the status bar: [appliedShiftPx, expectedPadTop]
    private static final Map<View, int[]> adjustedScrollables = new WeakHashMap<>();

    // Reflection caches for zero per-frame reflection overhead
    private static final Map<Class<?>, Map<String, Boolean>> classHierarchyCache = new WeakHashMap<>();
    private static final Map<Class<?>, ScrimMethodCache> scrimMethodCache = new WeakHashMap<>();
    private static final ScrimMethodCache NO_SCRIM_METHODS =
            new ScrimMethodCache(null, null, null, null, null, null, null, null, null, null, null, null);

    private static final int[] tmpLoc = new int[2];
    private static final int[] tmpLoc2 = new int[2];

    private TransparentStatusBarFilter() {}

    /**
     * Entry point injected by TransparentStatusBarPatch when YouTube Music builds its UI.
     */
    public static void onAttach(@Nullable View anchorView) {
        if (anchorView == null) return;
        try {
            ensureIdsResolved(anchorView.getContext());
            Activity activity = resolveActivity(anchorView.getContext());
            if (activity == null) return;
            registerActivityLifecycle(activity);
            attachToActivity(activity);
        } catch (Throwable ignored) {}
    }

    private static void ensureIdsResolved(@Nullable Context context) {
        if (idsResolved || context == null) return;
        try {
            Resources res = context.getResources();
            String pkg = context.getPackageName();
            if (res != null && pkg != null) {
                playerPageId = res.getIdentifier("player_page", "id", pkg);
                pivotBarId = res.getIdentifier("pivot_bar", "id", pkg);
                idsResolved = true;
            }
        } catch (Throwable ignored) {}
    }

    private static void registerActivityLifecycle(Activity activity) {
        if (lifecycleRegistered) return;
        try {
            Application app = activity.getApplication();
            if (app == null) return;
            lifecycleRegistered = true;
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity act, @Nullable Bundle savedInstanceState) {
                    try {
                        pausedActivities.remove(act);
                        attachToActivity(act);
                    } catch (Throwable ignored) {}
                }

                @Override public void onActivityStarted(@NonNull Activity act) {}

                @Override
                public void onActivityResumed(@NonNull Activity act) {
                    try {
                        pausedActivities.remove(act);
                        attachToActivity(act);
                        Window w = act.getWindow();
                        View decor = (w != null) ? w.getDecorView() : null;
                        if (w != null && decor != null && !isSkippedWindow(w)) {
                            applyWindowEdgeToEdge(w, decor, true);
                            dirtyDecorViews.put(decor, Boolean.TRUE);
                            decor.post(() -> {
                                try {
                                    syncTransparentStatusBar(act, w, decor, true);
                                } catch (Throwable ignored) {}
                            });
                        }
                    } catch (Throwable ignored) {}
                }

                @Override
                public void onActivityPaused(@NonNull Activity act) {
                    pausedActivities.add(act);
                }

                @Override public void onActivityStopped(@NonNull Activity act) {}
                @Override public void onActivitySaveInstanceState(@NonNull Activity act, @NonNull Bundle outState) {}

                @Override
                public void onActivityDestroyed(@NonNull Activity act) {
                    pausedActivities.remove(act);
                }
            });
        } catch (Throwable ignored) {}
    }

    private static boolean isSkippedWindow(@Nullable Window window) {
        return window == null || window.isFloating();
    }

    private static boolean isSettingsLikeActivity(@Nullable Activity activity) {
        if (activity == null) return false;
        String name = activity.getClass().getName().toLowerCase(Locale.US);
        return name.contains("settings")
                || name.contains("preference")
                || name.contains("license")
                || name.contains("legal")
                || name.contains("account")
                || name.contains("signin")
                || name.contains("auth");
    }

    private static void attachToActivity(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Window window = activity.getWindow();
        if (isSkippedWindow(window)) return;
        final View decorView = window.getDecorView();
        if (decorView == null) return;

        ensureIdsResolved(activity);
        installZeroTopInsetsInterceptor(decorView);
        applyWindowEdgeToEdge(window, decorView, true);

        if (!hookedDecorViews.add(decorView)) {
            return;
        }

        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final WeakReference<Window> winRef = new WeakReference<>(window);

        decorView.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null || pausedActivities.contains(act)) return;
            try {
                dirtyDecorViews.put(decorView, Boolean.TRUE);
                syncTransparentStatusBar(act, win, decorView, true);
            } catch (Throwable ignored) {}
        });

        decorView.getViewTreeObserver().addOnWindowFocusChangeListener(hasFocus -> {
            if (!hasFocus) return;
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null) return;
            try {
                applyWindowEdgeToEdge(win, decorView, true);
                dirtyDecorViews.put(decorView, Boolean.TRUE);
                syncTransparentStatusBar(act, win, decorView, true);
            } catch (Throwable ignored) {}
        });

        decorView.getViewTreeObserver().addOnPreDrawListener(() -> {
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null || pausedActivities.contains(act)) return true;
            try {
                syncTransparentStatusBar(act, win, decorView, false);
            } catch (Throwable ignored) {}
            return true;
        });

        decorView.post(() -> {
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null) return;
            try {
                installZeroTopInsetsInterceptor(decorView);
                applyWindowEdgeToEdge(win, decorView, true);
                syncTransparentStatusBar(act, win, decorView, true);
            } catch (Throwable ignored) {}
        });
    }

    /**
     * Installs an OnApplyWindowInsetsListener on android.R.id.content that strips ONLY top status-bar
     * and top display-cutout insets to 0 before dispatching downward to WatchWhileLayout and browse
     * screens, while preserving navigation bar, IME (keyboard), and landscape side cutout insets.
     *
     * Immediately afterwards, re-dispatches the real unstripped WindowInsets directly to @id/player_page
     * so expanded Now Playing / Lyrics / Up Next keep their native top safe area without corrupting
     * player_page's own paddingTop when collapsed into the miniplayer.
     */
    private static void installZeroTopInsetsInterceptor(final View decorView) {
        View contentView = decorView.findViewById(android.R.id.content);
        if (contentView == null) return;
        if (!hookedContentInsetViews.add(contentView)) return;

        contentView.setFitsSystemWindows(false);
        contentView.setOnApplyWindowInsetsListener((v, insets) -> {
            if (insets == null) return null;
            lastRealWindowInsetsByDecor.put(decorView, insets);
            int topH = extractStatusBarTopFromInsets(insets);
            if (topH > 0) {
                Integer prevH = realStatusBarHeightByDecor.put(decorView, topH);
                if (prevH == null || prevH != topH) {
                    dirtyDecorViews.put(decorView, Boolean.TRUE);
                }
            }
            WindowInsets zeroTop = stripTopSystemBarInsets(insets);
            WindowInsets result = v.onApplyWindowInsets(zeroTop);

            // Restore native top insets exclusively inside @id/player_page (Now Playing)
            if (playerPageId != 0) {
                View playerPage = decorView.findViewById(playerPageId);
                if (playerPage != null) {
                    redispatchRealInsetsToPlayerPage(playerPage, insets);
                }
            }
            return result;
        });

        if (contentView.isAttachedToWindow()) {
            contentView.requestApplyInsets();
        }
    }

    private static void redispatchRealInsetsToPlayerPage(View playerPage, @Nullable WindowInsets realInsets) {
        if (realInsets == null) return;
        if (lastDispatchedPlayerInsets.get(playerPage) == realInsets) return;
        try {
            lastDispatchedPlayerInsets.put(playerPage, realInsets);
            playerPage.dispatchApplyWindowInsets(realInsets);
        } catch (Throwable ignored) {}
    }

    private static int extractStatusBarTopFromInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            int sb = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
            int dc = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
            int top = Math.max(sb, dc);
            if (top > 0) return top;
            return insets.getInsets(WindowInsets.Type.statusBars()).top;
        }
        return insets.getSystemWindowInsetTop();
    }

    private static WindowInsets stripTopSystemBarInsets(WindowInsets insets) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets sb = insets.getInsets(WindowInsets.Type.statusBars());
                Insets sbIgn = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars());
                Insets dc = insets.getInsets(WindowInsets.Type.displayCutout());
                Insets dcIgn = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
                Insets mand = insets.getInsets(WindowInsets.Type.mandatorySystemGestures());
                Insets tappable = insets.getInsets(WindowInsets.Type.tappableElement());

                WindowInsets.Builder builder = new WindowInsets.Builder(insets)
                        .setInsets(WindowInsets.Type.statusBars(), Insets.of(sb.left, 0, sb.right, sb.bottom))
                        .setInsetsIgnoringVisibility(WindowInsets.Type.statusBars(), Insets.of(sbIgn.left, 0, sbIgn.right, sbIgn.bottom))
                        .setInsets(WindowInsets.Type.displayCutout(), Insets.of(dc.left, 0, dc.right, dc.bottom))
                        .setInsetsIgnoringVisibility(WindowInsets.Type.displayCutout(), Insets.of(dcIgn.left, 0, dcIgn.right, dcIgn.bottom))
                        .setInsets(WindowInsets.Type.mandatorySystemGestures(), Insets.of(mand.left, 0, mand.right, mand.bottom))
                        .setInsets(WindowInsets.Type.tappableElement(), Insets.of(tappable.left, 0, tappable.right, tappable.bottom));

                // Preserve side/bottom DisplayCutout in landscape; only null it when top-only
                if (dcIgn.left == 0 && dcIgn.right == 0 && dcIgn.bottom == 0) {
                    builder.setDisplayCutout(null);
                }
                return builder.build();
            }
            return insets.replaceSystemWindowInsets(
                    insets.getSystemWindowInsetLeft(),
                    0,
                    insets.getSystemWindowInsetRight(),
                    insets.getSystemWindowInsetBottom()
            );
        } catch (Throwable ignored) {
            return insets;
        }
    }

    private static void applyWindowEdgeToEdge(Window window, View decorView, boolean forceInsets) {
        try {
            WindowManager.LayoutParams wlp = window.getAttributes();
            if (wlp != null) {
                if ((wlp.flags & WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS) != 0) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
                }
                if ((wlp.flags & WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) == 0) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    int desiredCutout = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                            ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                            : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    boolean attrsChanged = false;
                    if (wlp.layoutInDisplayCutoutMode != desiredCutout) {
                        wlp.layoutInDisplayCutoutMode = desiredCutout;
                        attrsChanged = true;
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        int fitTypes = wlp.getFitInsetsTypes();
                        int nextFitTypes = fitTypes & ~WindowInsets.Type.statusBars();
                        if (nextFitTypes != fitTypes) {
                            wlp.setFitInsetsTypes(nextFitTypes);
                            attrsChanged = true;
                        }
                    }
                    if (attrsChanged) {
                        window.setAttributes(wlp);
                    }
                }
            }

            if (window.getStatusBarColor() != Color.TRANSPARENT) {
                window.setStatusBarColor(Color.TRANSPARENT);
                dirtyDecorViews.put(decorView, Boolean.TRUE);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && window.isStatusBarContrastEnforced()) {
                window.setStatusBarContrastEnforced(false);
            }

            boolean decorStillPushesTop = forceInsets;
            View contentView = decorView.findViewById(android.R.id.content);
            if (!decorStillPushesTop && contentView != null && decorView.isAttachedToWindow()) {
                decorView.getLocationOnScreen(tmpLoc);
                contentView.getLocationOnScreen(tmpLoc2);
                if (tmpLoc2[1] - tmpLoc[1] > 2) {
                    decorStillPushesTop = true;
                }
            }
            if (!decorStillPushesTop && decorView instanceof ViewGroup dvg && dvg.getChildCount() > 0) {
                View first = dvg.getChildAt(0);
                if (first != null && first.getId() != android.R.id.statusBarBackground
                        && first.getId() != android.R.id.navigationBarBackground) {
                    if (first.getTop() > 2 || first.getPaddingTop() > 2) {
                        decorStillPushesTop = true;
                    } else if (first.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp
                            && mlp.topMargin > 2) {
                        decorStillPushesTop = true;
                    }
                }
            }

            if (decorStillPushesTop) {
                long now = SystemClock.uptimeMillis();
                Long lastMs = lastInsetsApplyMs.get(window);
                if (lastMs == null || (now - lastMs) >= 300L) {
                    lastInsetsApplyMs.put(window, now);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        window.setDecorFitsSystemWindows(false);
                    }
                    int flags = decorView.getSystemUiVisibility();
                    int want = flags
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
                    if (want != flags) {
                        decorView.setSystemUiVisibility(want);
                    }
                    if (decorView.isAttachedToWindow()) {
                        decorView.requestApplyInsets();
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void syncTransparentStatusBar(
            Activity activity, Window window, View decorView, boolean forceScan
    ) {
        if (activity.isFinishing() || activity.isDestroyed() || !decorView.isAttachedToWindow()) {
            return;
        }

        // Fast O(1)/O(k) per-frame enforcement (zero allocations, safe at 120Hz)
        installZeroTopInsetsInterceptor(decorView);
        applyWindowEdgeToEdge(window, decorView, false);
        suppressDecorStatusBarOverlays(window, decorView);
        enforceTrackedViewsPerFrame();

        boolean isDirty = Boolean.TRUE.equals(dirtyDecorViews.get(decorView));
        long now = SystemClock.uptimeMillis();
        Long lastScan = lastFullScanByDecor.get(decorView);
        if (!forceScan && !isDirty && lastScan != null && (now - lastScan) < CALM_RESCAN_INTERVAL_MS) {
            return;
        }
        dirtyDecorViews.put(decorView, Boolean.FALSE);
        lastFullScanByDecor.put(decorView, now);

        int screenW = decorView.getWidth() > 0
                ? decorView.getWidth()
                : Resources.getSystem().getDisplayMetrics().widthPixels;
        int screenH = decorView.getHeight() > 0
                ? decorView.getHeight()
                : Resources.getSystem().getDisplayMetrics().heightPixels;
        if (screenW <= 0 || screenH <= 0) return;

        int statusBarH = getStatusBarHeight(decorView);
        if (statusBarH <= 0) return;

        decorView.getLocationOnScreen(tmpLoc);
        int decorTop = tmpLoc[1];

        View playerPage = (playerPageId != 0) ? decorView.findViewById(playerPageId) : null;
        View pivotBar = (pivotBarId != 0) ? decorView.findViewById(pivotBarId) : null;
        boolean settingsLike = isSettingsLikeActivity(activity);

        // 1. Ensure @id/player_page received the real unstripped WindowInsets (handles late inflation & rotation)
        if (playerPage != null) {
            WindowInsets realInsets = lastRealWindowInsetsByDecor.get(decorView);
            if (realInsets == null) {
                realInsets = decorView.getRootWindowInsets();
            }
            redispatchRealInsetsToPlayerPage(playerPage, realInsets);
        }

        // 2. Clear top-inset padding/margins on root structural containers
        clearRootContainerTopInsets(decorView, playerPage, pivotBar, statusBarH);

        // 3. Clear app-level status bar scrims, R8-safe canvas statusBarBackground/Foreground fields,
        //    opaque top bar backgrounds, and make AppBarLayouts scroll 100% past y = 0
        suppressTopStatusBarLayersRecursive(
                decorView, decorView, playerPage, pivotBar,
                screenW, decorTop, statusBarH, settingsLike, false, 0
        );

        // 4. Extend full-page vertical scrollers all the way to y = 0 behind the status bar icons
        //    (skipped on Settings/Preference screens so list rows never collide with the fixed Toolbar)
        if (!settingsLike) {
            makeScrollablesEdgeToEdgeTopRecursive(
                    decorView, decorView, playerPage, pivotBar,
                    screenW, screenH, decorTop, statusBarH, false, 0
            );
        }
    }

    private static void suppressDecorStatusBarOverlays(final Window window, final View decorView) {
        View sysStatusBg = decorView.findViewById(android.R.id.statusBarBackground);
        if (sysStatusBg != null) {
            suppressScrimView(sysStatusBg, true);
            if (hookedSysStatusBgViews.add(sysStatusBg)) {
                final WeakReference<Window> winRef = new WeakReference<>(window);
                final WeakReference<View> decorRef = new WeakReference<>(decorView);
                sysStatusBg.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or_, ob) -> {
                    try {
                        suppressScrimView(v, true);
                        Window w = winRef.get();
                        View d = decorRef.get();
                        if (w != null && d != null) {
                            applyWindowEdgeToEdge(w, d, false);
                        }
                    } catch (Throwable ignored) {}
                });
            }
        }
        if (!(decorView instanceof ViewGroup dvg)) return;
        int statusBarH = getStatusBarHeight(decorView);
        int maxGuardH = statusBarH + Math.round(dpToPx(28f));
        View contentView = decorView.findViewById(android.R.id.content);
        for (int i = 0; i < dvg.getChildCount(); i++) {
            View child = dvg.getChildAt(i);
            if (child == null) continue;
            int id = child.getId();
            if (id == android.R.id.navigationBarBackground) continue;
            if (id == android.R.id.statusBarBackground) {
                suppressScrimView(child, true);
                continue;
            }
            if (child == contentView || (contentView != null && isDescendantOf(contentView, child))) {
                continue;
            }
            int h = child.getHeight();
            if (h > 0 && h <= maxGuardH && child.getTop() <= Math.round(dpToPx(8f))) {
                suppressScrimView(child, true);
            }
        }
    }

    private static void enforceTrackedViewsPerFrame() {
        if (!suppressedTopScrims.isEmpty()) {
            for (View v : suppressedTopScrims) {
                if (v == null) continue;
                if (v.getAlpha() != 0f) {
                    v.setAlpha(0f);
                }
                if (v.getScaleY() != 0f) {
                    v.setScaleY(0f);
                }
                Drawable bg = v.getBackground();
                if (bg != null && (!(bg instanceof ColorDrawable cd) || cd.getColor() != Color.TRANSPARENT)) {
                    v.setBackgroundColor(Color.TRANSPARENT);
                    v.setBackground(null);
                }
                if (v.getId() == android.R.id.statusBarBackground && v.getVisibility() != View.INVISIBLE) {
                    v.setVisibility(View.INVISIBLE);
                }
            }
        }
        if (!clearedTopBarBgViews.isEmpty()) {
            for (View v : clearedTopBarBgViews) {
                if (v == null) continue;
                Drawable bg = v.getBackground();
                if (bg != null && (!(bg instanceof ColorDrawable cd) || cd.getColor() != Color.TRANSPARENT)) {
                    v.setBackgroundColor(Color.TRANSPARENT);
                }
                if (v.getForeground() != null) {
                    v.setForeground(null);
                }
                if (v.getElevation() > 0f) {
                    v.setElevation(0f);
                }
            }
        }
        if (!clearedRootTopPaddingViews.isEmpty()) {
            for (View v : clearedRootTopPaddingViews) {
                if (v == null) continue;
                if (v.getPaddingTop() != 0) {
                    v.setPadding(v.getPaddingLeft(), 0, v.getPaddingRight(), v.getPaddingBottom());
                }
                if (v.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp && mlp.topMargin > 0) {
                    mlp.topMargin = 0;
                    v.setLayoutParams(mlp);
                }
            }
        }
    }

    private static void clearRootContainerTopInsets(
            View decorView, @Nullable View playerPage, @Nullable View pivotBar, int statusBarH
    ) {
        int maxInsetTol = statusBarH + Math.round(dpToPx(18f));

        View contentView = decorView.findViewById(android.R.id.content);
        if (contentView != null) {
            View cur = contentView;
            int hops = 0;
            while (cur != null && cur != decorView && hops < 6) {
                clearTopInsetOnContainer(cur, maxInsetTol);
                unclipContainerAndBounds(cur, false);
                ViewParent p = cur.getParent();
                cur = (p instanceof View pv) ? pv : null;
                hops++;
            }
        }

        ViewGroup wwl = findWatchWhileLayout(contentView != null ? contentView : decorView, 0);
        if (wwl != null) {
            View cur = wwl;
            int hops = 0;
            while (cur != null && cur != decorView && hops < 10) {
                clearTopInsetOnContainer(cur, maxInsetTol);
                unclipContainerAndBounds(cur, false);
                ViewParent p = cur.getParent();
                cur = (p instanceof View pv) ? pv : null;
                hops++;
            }

            for (int i = 0; i < wwl.getChildCount(); i++) {
                View child = wwl.getChildAt(i);
                if (child == null || child == playerPage || child == pivotBar) continue;
                if (playerPage != null && isDescendantOf(playerPage, child)) continue;
                if (child.getClass().getName().contains("M3NavigationFilter$")) continue;
                if (child.getHeight() >= wwl.getHeight() * 0.55f) {
                    clearTopInsetOnContainer(child, maxInsetTol);
                    unclipContainerAndBounds(child, false);
                }
            }
        } else if (contentView instanceof ViewGroup contentVg) {
            for (int i = 0; i < contentVg.getChildCount(); i++) {
                View child = contentVg.getChildAt(i);
                if (child == null || child.getClass().getName().contains("M3NavigationFilter$")) continue;
                if (child.getHeight() >= contentVg.getHeight() * 0.55f) {
                    clearTopInsetOnContainer(child, maxInsetTol);
                    unclipContainerAndBounds(child, false);
                }
            }
        }
    }

    private static boolean clearTopInsetOnContainer(View view, int maxInsetTol) {
        boolean changed = false;
        int padTop = view.getPaddingTop();
        if (padTop > 0 && padTop <= maxInsetTol) {
            view.setFitsSystemWindows(false);
            view.setPadding(view.getPaddingLeft(), 0, view.getPaddingRight(), view.getPaddingBottom());
            clearedRootTopPaddingViews.add(view);
            changed = true;
        }
        if (view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp
                && mlp.topMargin > 0 && mlp.topMargin <= maxInsetTol) {
            mlp.topMargin = 0;
            view.setLayoutParams(mlp);
            clearedRootTopPaddingViews.add(view);
            changed = true;
        }
        return changed;
    }

    private static void unclipContainerAndBounds(View view, boolean preserveViewPagerChildrenClip) {
        Rect clip = view.getClipBounds();
        if (clip != null && clip.top > 0) {
            view.setClipBounds(null);
        }
        if (view instanceof ViewGroup vg) {
            if (vg.getClipToPadding()) vg.setClipToPadding(false);
            if ((!preserveViewPagerChildrenClip || !isSubclassOf(vg.getClass(), "ViewPager"))
                    && vg.getClipChildren()) {
                vg.setClipChildren(false);
            }
        }
    }

    @Nullable
    private static ViewGroup findWatchWhileLayout(@Nullable View view, int depth) {
        if (view == null || depth > 8) return null;
        if (view instanceof ViewGroup vg) {
            if (isSubclassOf(vg.getClass(), "WatchWhileLayout")) {
                return vg;
            }
            for (int i = 0; i < vg.getChildCount(); i++) {
                ViewGroup found = findWatchWhileLayout(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void suppressScrimView(View v, boolean hideVisibility) {
        suppressedTopScrims.add(v);
        if (v.getAlpha() != 0f) {
            v.setAlpha(0f);
        }
        if (v.getScaleY() != 0f) {
            v.setScaleY(0f);
        }
        Drawable bg = v.getBackground();
        if (bg != null && (!(bg instanceof ColorDrawable cd) || cd.getColor() != Color.TRANSPARENT)) {
            v.setBackgroundColor(Color.TRANSPARENT);
            v.setBackground(null);
        }
        if (hideVisibility && v.getVisibility() != View.INVISIBLE) {
            v.setVisibility(View.INVISIBLE);
        }
    }

    private static boolean isProtectedTopSurface(View view, String resName, int screenW) {
        if (view instanceof TextView || view instanceof EditText || view instanceof Button
                || view instanceof ImageView || view instanceof ProgressBar
                || view instanceof SurfaceView || view instanceof TextureView) {
            return true;
        }
        boolean isOuterChipBar = resName.contains("chip_bar") || resName.contains("chip_cloud");
        if (!isOuterChipBar) {
            if (resName.contains("search_box")
                    || resName.contains("search_plate")
                    || resName.contains("search_edit")
                    || resName.contains("search_bar_card")
                    || resName.contains("chip")
                    || resName.contains("pill")
                    || resName.contains("card")
                    || resName.contains("button")
                    || resName.contains("fab")
                    || resName.contains("badge")
                    || resName.contains("snackbar")
                    || resName.contains("toast")) {
                return true;
            }
        }
        // Protect rounded Search input container pills (< 96% width) while still allowing full-width outer toolbars
        if (view instanceof ViewGroup vg && view.getWidth() < Math.round(screenW * 0.96f)
                && containsEditTextShallow(vg, 0)) {
            return true;
        }
        return false;
    }

    private static boolean containsEditTextShallow(ViewGroup vg, int depth) {
        if (depth > 2) return false;
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            if (c instanceof EditText) return true;
            if (c instanceof ViewGroup childVg && containsEditTextShallow(childVg, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static void suppressTopStatusBarLayersRecursive(
            View view,
            View decorView,
            @Nullable View playerPage,
            @Nullable View pivotBar,
            int screenW,
            int decorTop,
            int statusBarH,
            boolean settingsLike,
            boolean insideVerticalScrollable,
            int depth
    ) {
        if (view == null || depth > MAX_TREE_DEPTH || view.getVisibility() != View.VISIBLE) return;
        if (view == playerPage || view == pivotBar) return;

        Class<?> cls = view.getClass();
        String clsName = cls.getName();
        if (clsName.contains("M3NavigationFilter$")) return;

        // Never strip backgrounds inside a RecyclerView/ScrollView's scrolling content items
        if (insideVerticalScrollable) return;
        boolean isThisScrollable = (view != decorView) && isVerticalScrollableView(view);

        // 1. Clear canvas-drawn status bar scrims via cached setters AND R8-immune Drawable field scan
        boolean isAppBar = isSubclassOf(cls, "AppBarLayout");
        boolean isCoordinator = isSubclassOf(cls, "CoordinatorLayout");
        boolean isDrawer = isSubclassOf(cls, "DrawerLayout");
        boolean isCollapsingToolbar = isSubclassOf(cls, "CollapsingToolbarLayout");
        boolean isScrimInsets = isSubclassOf(cls, "ScrimInsetsFrameLayout");
        boolean isToolbar = isSubclassOf(cls, "Toolbar");

        if (view instanceof ViewGroup) {
            applyCachedScrimMethods(view, isAppBar, isCollapsingToolbar, isScrimInsets);
            if (isCoordinator) {
                nullDeclaredDrawableFields(view, "CoordinatorLayout");
            }
            if (isDrawer) {
                nullDeclaredDrawableFields(view, "DrawerLayout");
            }
            if (isCollapsingToolbar) {
                nullDeclaredDrawableFields(view, "CollapsingToolbarLayout");
            }
            if (isScrimInsets) {
                nullDeclaredDrawableFields(view, "ScrimInsetsFrameLayout");
            }
            if (isAppBar) {
                nullDeclaredDrawableFields(view, "AppBarLayout");
            }
        }

        String resName = getEntryNameLower(view);
        boolean isStatusBarNamed = resName.contains("status_bar") || resName.contains("statusbar");
        boolean isSearchTopBar = resName.contains("search_toolbar")
                || resName.contains("search_header")
                || (resName.contains("search_bar") && !resName.contains("card"));
        boolean isTopBarNamed = isAppBar
                || isToolbar
                || isSearchTopBar
                || isSubclassOf(cls, "ActionBarContainer")
                || resName.contains("action_bar")
                || resName.contains("actionbar")
                || resName.contains("toolbar")
                || resName.contains("app_bar")
                || resName.contains("appbar")
                || resName.contains("top_bar")
                || resName.contains("topbar")
                || resName.contains("header_bar")
                || resName.contains("browse_header")
                || resName.contains("music_header")
                || resName.contains("pivot_header")
                || resName.contains("chip_bar")
                || resName.contains("chip_cloud")
                || resName.contains("scrim");

        int w = view.getWidth();
        int h = view.getHeight();

        // 2. Handle AppBarLayout & Toolbar / named top bars positioned near the top of the screen
        if (isTopBarNamed && !isThisScrollable && !isProtectedTopSurface(view, resName, screenW)) {
            view.getLocationOnScreen(tmpLoc2);
            int vTop = tmpLoc2[1] - decorTop;
            if (vTop <= statusBarH + Math.round(dpToPx(64f)) && w >= screenW * 0.80f && h > 0) {
                if (!settingsLike || isAppBar || isStatusBarNamed || resName.contains("scrim")) {
                    clearTopBarBackground(view);
                }
                if (isAppBar && view instanceof ViewGroup appBar) {
                    makeAppBarFullyScrollable(appBar, decorTop, statusBarH, settingsLike);
                } else if (isToolbar || isSearchTopBar || resName.equals("action_bar")
                        || resName.equals("toolbar") || resName.contains("header_bar")) {
                    ensureTopBarSafePadding(view, decorTop, statusBarH);
                }
            }
        }

        // 3. Suppress dedicated status bar background / scrim / custom-onDraw strips at y = 0..statusBarH
        boolean isLeafOrEmpty = !(view instanceof ViewGroup) || ((ViewGroup) view).getChildCount() == 0;
        boolean isNonContentOverlay = !(view instanceof TextView)
                && !(view instanceof EditText)
                && !(view instanceof Button)
                && !(view instanceof ProgressBar)
                && !(view instanceof SurfaceView)
                && !(view instanceof TextureView);

        if (isLeafOrEmpty && isNonContentOverlay && w >= screenW * 0.80f && h > 0) {
            if (isStatusBarNamed && h <= statusBarH + Math.round(dpToPx(24f))) {
                suppressScrimView(view, false);
                return;
            }
            if (h >= Math.max(8, statusBarH - Math.round(dpToPx(12f)))
                    && h <= statusBarH + Math.round(dpToPx(18f))) {
                view.getLocationOnScreen(tmpLoc2);
                int vTop = tmpLoc2[1] - decorTop;
                int vBottom = vTop + h;
                if (vTop >= -Math.round(dpToPx(6f)) && vTop <= Math.round(dpToPx(8f))
                        && vBottom <= statusBarH + Math.round(dpToPx(20f))) {
                    suppressScrimView(view, false);
                    return;
                }
            }
        }

        // 4. Clear non-transparent Drawable background/foreground on full-width top header ViewGroups
        //    overlapping the status bar area, while protecting Search pills, chips, cards, & Settings toolbars.
        if (!settingsLike && !isThisScrollable && view instanceof ViewGroup && view != decorView
                && view.getId() != android.R.id.content
                && w >= screenW * 0.85f
                && h > 0 && h <= statusBarH + Math.round(dpToPx(140f))
                && !isProtectedTopSurface(view, resName, screenW)) {
            Drawable bg = view.getBackground();
            boolean hasVisibleBg = (bg != null) && (!(bg instanceof ColorDrawable cd) || Color.alpha(cd.getColor()) > 0);
            if (isStatusBarNamed || hasVisibleBg || view.getForeground() != null) {
                view.getLocationOnScreen(tmpLoc2);
                int vTop = tmpLoc2[1] - decorTop;
                if (vTop <= statusBarH + Math.round(dpToPx(12f))) {
                    clearTopBarBackground(view);
                }
            }
        }

        if (view instanceof ViewGroup vg && !isThisScrollable) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                suppressTopStatusBarLayersRecursive(
                        vg.getChildAt(i), decorView, playerPage, pivotBar,
                        screenW, decorTop, statusBarH, settingsLike, false, depth + 1
                );
            }
        }
    }

    private static void clearTopBarBackground(View view) {
        clearedTopBarBgViews.add(view);
        Drawable bg = view.getBackground();
        if (bg != null) {
            if (!(bg instanceof ColorDrawable cd) || cd.getColor() != Color.TRANSPARENT) {
                view.setBackgroundColor(Color.TRANSPARENT);
            }
        }
        if (view.getForeground() != null) {
            view.setForeground(null);
        }
        if (view.getElevation() > 0f) {
            view.setElevation(0f);
        }
        if (view.getStateListAnimator() != null) {
            view.setStateListAnimator(null);
        }
    }

    private static void applyCachedScrimMethods(
            View view, boolean isAppBar, boolean isCollapsingToolbar, boolean isScrimInsets
    ) {
        ScrimMethodCache methods = getScrimMethods(view.getClass());
        if (methods == null) return;
        try {
            if (methods.setStatusBarBackground != null) methods.setStatusBarBackground.invoke(view, new Object[]{null});
            if (methods.setStatusBarBackgroundColor != null) methods.setStatusBarBackgroundColor.invoke(view, Color.TRANSPARENT);
            if (methods.setStatusBarForeground != null) methods.setStatusBarForeground.invoke(view, new Object[]{null});
            if (methods.setStatusBarForegroundColor != null) methods.setStatusBarForegroundColor.invoke(view, Color.TRANSPARENT);
            if (methods.setStatusBarScrim != null) methods.setStatusBarScrim.invoke(view, new Object[]{null});
            if (methods.setStatusBarScrimColor != null) methods.setStatusBarScrimColor.invoke(view, Color.TRANSPARENT);
            if (isCollapsingToolbar) {
                if (methods.setContentScrim != null) methods.setContentScrim.invoke(view, new Object[]{null});
                if (methods.setContentScrimColor != null) methods.setContentScrimColor.invoke(view, Color.TRANSPARENT);
            }
            if (isScrimInsets) {
                if (methods.setDrawTopInsetForeground != null) methods.setDrawTopInsetForeground.invoke(view, Boolean.FALSE);
                if (methods.setInsetForeground != null) methods.setInsetForeground.invoke(view, new Object[]{null});
            }
            if (isAppBar) {
                if (methods.setLiftOnScroll != null) methods.setLiftOnScroll.invoke(view, Boolean.FALSE);
                if (methods.setLifted != null) methods.setLifted.invoke(view, Boolean.FALSE);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Nulls out any non-static Drawable field declared directly on the specified class in the
     * view's hierarchy. Survives R8 field renaming because Drawable is an Android framework type.
     */
    private static void nullDeclaredDrawableFields(View view, String classNeedle) {
        try {
            for (Class<?> c = view.getClass(); c != null && c != ViewGroup.class && c != View.class; c = c.getSuperclass()) {
                if (c.getName().contains(classNeedle)) {
                    for (Field f : c.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers()) && f.getType() == Drawable.class) {
                            f.setAccessible(true);
                            if (f.get(view) != null) {
                                f.set(view, null);
                                view.invalidate();
                            }
                        }
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Makes an AppBarLayout completely transparent (including Material's canvas-drawn
     * statusBarForeground & liftOnScroll surface, R8-safe), keeps its resting Toolbar below
     * the status bar (orientation-aware), and lets it scroll 100% past y = 0 so sibling
     * RecyclerViews glide edge-to-edge behind the status bar icons.
     */
    private static void makeAppBarFullyScrollable(
            ViewGroup appBar, int decorTop, int statusBarH, boolean settingsLike
    ) {
        clearTopBarBackground(appBar);
        applyCachedScrimMethods(appBar, true, false, false);
        nullDeclaredDrawableFields(appBar, "AppBarLayout");
        unclipContainerAndBounds(appBar, false);

        // 1. Move AppBarLayout's own paddingTop into its first visible child so totalScrollRange covers 100% of height
        int abPadTop = appBar.getPaddingTop();
        if (abPadTop > 0) {
            View firstVisible = findFirstVisibleChild(appBar);
            appBar.setFitsSystemWindows(false);
            appBar.setPadding(appBar.getPaddingLeft(), 0, appBar.getPaddingRight(), appBar.getPaddingBottom());
            if (firstVisible != null && firstVisible.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                Integer prevAdded = appBarAppliedMarginPx.get(appBar);
                if (prevAdded == null || mlp.topMargin < statusBarH / 2) {
                    mlp.topMargin += abPadTop;
                    firstVisible.setLayoutParams(mlp);
                    appBarAppliedMarginPx.put(appBar, abPadTop);
                    appBarSpacedChildRef.put(appBar, new WeakReference<>(firstVisible));
                }
            }
        } else {
            Integer prevAdded = appBarAppliedMarginPx.get(appBar);
            if (prevAdded == null) {
                // Only evaluate resting position when AppBarLayout is actually resting at the top (not scrolled away!)
                appBar.getLocationOnScreen(tmpLoc2);
                int abTop = tmpLoc2[1] - decorTop;
                int topTol = Math.round(dpToPx(8f));
                if (abTop >= -topTol && abTop <= topTol) {
                    View firstVisible = findFirstVisibleChild(appBar);
                    if (firstVisible != null) {
                        firstVisible.getLocationOnScreen(tmpLoc2);
                        int fcTop = tmpLoc2[1] - decorTop;
                        int existingMargin = (firstVisible.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp0)
                                ? mlp0.topMargin : 0;
                        boolean alreadySpaced = fcTop >= statusBarH / 2
                                || firstVisible.getPaddingTop() >= statusBarH / 2
                                || existingMargin >= statusBarH / 2
                                || getEntryNameLower(firstVisible).contains("status_bar");
                        if (!alreadySpaced && firstVisible.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                            mlp.topMargin += statusBarH;
                            firstVisible.setLayoutParams(mlp);
                            appBarAppliedMarginPx.put(appBar, statusBarH);
                            appBarSpacedChildRef.put(appBar, new WeakReference<>(firstVisible));
                        } else {
                            appBarAppliedMarginPx.put(appBar, 0);
                        }
                    }
                }
            } else if (prevAdded > 0 && prevAdded != statusBarH) {
                // Orientation or cutout height changed: adjust the previously added topMargin by the exact delta
                WeakReference<View> childRef = appBarSpacedChildRef.get(appBar);
                View spacedChild = (childRef != null) ? childRef.get() : null;
                if (spacedChild != null && spacedChild.getParent() == appBar
                        && spacedChild.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) {
                    int delta = statusBarH - prevAdded;
                    mlp.topMargin = Math.max(0, mlp.topMargin + delta);
                    spacedChild.setLayoutParams(mlp);
                    appBarAppliedMarginPx.put(appBar, statusBarH);
                }
            }
        }

        // 2. Ensure EVERY child of AppBarLayout can scroll completely above y = 0 (R8-safe scrollFlags update)
        for (int i = 0; i < appBar.getChildCount(); i++) {
            View child = appBar.getChildAt(i);
            if (child == null) continue;
            String resName = getEntryNameLower(child);
            boolean isPureSpacer = resName.contains("status_bar")
                    || (!(child instanceof ViewGroup) && !(child instanceof TextView) && !(child instanceof ImageView)
                    && child.getHeight() > 0 && child.getHeight() <= statusBarH + Math.round(dpToPx(16f)));
            if (isPureSpacer) {
                suppressScrimView(child, false);
            } else if (!isProtectedTopSurface(child, resName, appBar.getWidth())) {
                clearTopBarBackground(child);
            }
            if (!settingsLike) {
                if (child.getMinimumHeight() > 0) {
                    child.setMinimumHeight(0);
                }
                ensureAppBarChildScrollFlags(child);
            }
        }
    }

    @Nullable
    private static View findFirstVisibleChild(ViewGroup vg) {
        for (int i = 0; i < vg.getChildCount(); i++) {
            View c = vg.getChildAt(i);
            if (c != null && c.getVisibility() == View.VISIBLE) return c;
        }
        return null;
    }

    private static void ensureAppBarChildScrollFlags(View child) {
        ViewGroup.LayoutParams lp = child.getLayoutParams();
        if (lp == null || !isSubclassOf(lp.getClass(), "AppBarLayout$LayoutParams")) return;
        try {
            Method getFlags = lp.getClass().getMethod("getScrollFlags");
            Method setFlags = lp.getClass().getMethod("setScrollFlags", int.class);
            Object curObj = getFlags.invoke(lp);
            if (curObj instanceof Integer cur) {
                // SCROLL_FLAG_SCROLL = 1, EXIT_UNTIL_COLLAPSED = 2, ENTER_ALWAYS = 4
                int next = (cur == 0) ? (1 | 4) : ((cur | 1) & ~2);
                if (next != cur) {
                    setFlags.invoke(lp, next);
                    child.setLayoutParams(lp);
                }
                return;
            }
        } catch (Throwable ignored) {}

        // R8-safe fallback: AppBarLayout$LayoutParams declares a single non-static int field (scrollFlags)
        try {
            for (Class<?> c = lp.getClass(); c != null && c != ViewGroup.MarginLayoutParams.class; c = c.getSuperclass()) {
                if (c.getName().contains("AppBarLayout$LayoutParams")) {
                    for (Field f : c.getDeclaredFields()) {
                        if (!Modifier.isStatic(f.getModifiers()) && f.getType() == int.class) {
                            f.setAccessible(true);
                            int cur = f.getInt(lp);
                            int next = (cur == 0) ? (1 | 4) : ((cur | 1) & ~2);
                            if (next != cur) {
                                f.setInt(lp, next);
                                child.setLayoutParams(lp);
                            }
                            return;
                        }
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void ensureTopBarSafePadding(View topBar, int decorTop, int statusBarH) {
        ViewParent p = topBar.getParent();
        while (p instanceof ViewGroup vg) {
            if (isSubclassOf(vg.getClass(), "AppBarLayout")) return;
            p = vg.getParent();
        }
        Integer prevPad = headerAppliedPadPx.get(topBar);
        if (prevPad != null) {
            if (prevPad > 0 && prevPad != statusBarH) {
                int delta = statusBarH - prevPad;
                ViewGroup.LayoutParams lp = topBar.getLayoutParams();
                if (lp != null && lp.height > 0) {
                    lp.height = Math.max(1, lp.height + delta);
                    topBar.setLayoutParams(lp);
                }
                topBar.setPadding(
                        topBar.getPaddingLeft(),
                        Math.max(0, topBar.getPaddingTop() + delta),
                        topBar.getPaddingRight(),
                        topBar.getPaddingBottom()
                );
                headerAppliedPadPx.put(topBar, statusBarH);
            }
            return;
        }
        topBar.getLocationOnScreen(tmpLoc2);
        int topY = tmpLoc2[1] - decorTop;
        int topTol = Math.round(dpToPx(8f));
        if (topY >= -topTol && topY <= topTol && topBar.getPaddingTop() < statusBarH / 2) {
            ViewGroup.LayoutParams lp = topBar.getLayoutParams();
            if (lp != null && lp.height > 0) {
                lp.height += statusBarH;
                topBar.setLayoutParams(lp);
            }
            topBar.setPadding(
                    topBar.getPaddingLeft(),
                    topBar.getPaddingTop() + statusBarH,
                    topBar.getPaddingRight(),
                    topBar.getPaddingBottom()
            );
            if (topBar instanceof ViewGroup vg) {
                vg.setClipToPadding(false);
            }
            headerAppliedPadPx.put(topBar, statusBarH);
        }
    }

    private static boolean isSamplesOrFullBleedFeed(View view, String resName) {
        if (resName.contains("sample") || resName.contains("reel") || resName.contains("shorts")) {
            return true;
        }
        String clsName = view.getClass().getName().toLowerCase(Locale.US);
        return clsName.contains("sample") || clsName.contains("reel") || clsName.contains("shorts");
    }

    private static void makeScrollablesEdgeToEdgeTopRecursive(
            View view,
            View decorView,
            @Nullable View playerPage,
            @Nullable View pivotBar,
            int screenW,
            int screenH,
            int decorTop,
            int statusBarH,
            boolean insideFullBleedFeed,
            int depth
    ) {
        if (view == null || depth > MAX_TREE_DEPTH || view.getVisibility() != View.VISIBLE) return;
        if (view == playerPage || view == pivotBar) return;

        String clsName = view.getClass().getName();
        if (clsName.contains("M3NavigationFilter$")) return;

        String resName = getEntryNameLower(view);
        boolean nextFullBleed = insideFullBleedFeed || isSamplesOrFullBleedFeed(view, resName);

        if (view != decorView && isVerticalScrollableView(view)) {
            int w = view.getWidth();
            int h = view.getHeight();
            if (w >= screenW * 0.85f && h >= screenH * 0.35f) {
                view.getLocationOnScreen(tmpLoc2);
                int rvScreenTop = tmpLoc2[1] - decorTop;
                if (rvScreenTop <= statusBarH + Math.round(dpToPx(180f))) {
                    configureScrollableForTopEdgeToEdge(
                            view, decorView, playerPage, screenW, screenH,
                            rvScreenTop, decorTop, statusBarH, nextFullBleed
                    );
                }
            }
            return;
        }

        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                makeScrollablesEdgeToEdgeTopRecursive(
                        vg.getChildAt(i), decorView, playerPage, pivotBar,
                        screenW, screenH, decorTop, statusBarH, nextFullBleed, depth + 1
                );
            }
        }
    }

    private static void configureScrollableForTopEdgeToEdge(
            View scrollable,
            View decorView,
            @Nullable View playerPage,
            int screenW,
            int screenH,
            int rvScreenTop,
            int decorTop,
            int statusBarH,
            boolean insideFullBleedFeed
    ) {
        unclipContainerAndBounds(scrollable, false);

        View coordinatorChild = findCoordinatorScrollingChild(scrollable);
        ViewGroup siblingAppBar = null;
        ViewGroup coord = null;
        if (coordinatorChild != null && coordinatorChild.getParent() instanceof ViewGroup coordVg) {
            coord = coordVg;
            siblingAppBar = findDirectChildSubclass(coordVg, "AppBarLayout");
        }
        boolean hasActiveAppBar = (siblingAppBar != null
                && siblingAppBar.getVisibility() == View.VISIBLE
                && siblingAppBar.getHeight() > 0);

        // Unclip ancestor chain all the way to DecorView AND clear any status-bar top inset padding/margin
        int maxInsetTol = statusBarH + Math.round(dpToPx(18f));
        int clearedAncestorTopPx = 0;
        ViewParent p = scrollable.getParent();
        int hops = 0;
        while (p instanceof ViewGroup ancestor && hops < 18) {
            if (ancestor == playerPage) break;
            unclipContainerAndBounds(ancestor, true);
            if (ancestor != decorView
                    && ancestor.getWidth() >= screenW * 0.90f
                    && ancestor.getHeight() >= screenH * 0.55f) {
                int prevPad = ancestor.getPaddingTop();
                int prevMargin = (ancestor.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp)
                        ? mlp.topMargin : 0;
                if (clearTopInsetOnContainer(ancestor, maxInsetTol)) {
                    if (prevPad > 0 && prevPad <= maxInsetTol) clearedAncestorTopPx += prevPad;
                    if (prevMargin > 0 && prevMargin <= maxInsetTol) clearedAncestorTopPx += prevMargin;
                }
            }
            if (ancestor == decorView) break;
            p = ancestor.getParent();
            hops++;
        }

        // Case 1: CoordinatorLayout + AppBarLayout
        if (hasActiveAppBar && coord != null) {
            applyCachedScrimMethods(coord, false, false, false);
            nullDeclaredDrawableFields(coord, "CoordinatorLayout");
            if (coord.getPaddingTop() > 0) {
                coord.setPadding(coord.getPaddingLeft(), 0, coord.getPaddingRight(), coord.getPaddingBottom());
            }
            makeAppBarFullyScrollable(siblingAppBar, decorTop, statusBarH, false);
            if (!scrollable.isNestedScrollingEnabled()) {
                scrollable.setNestedScrollingEnabled(true);
            }
            return;
        }

        // Case 2: Full-bleed Samples/Reels feed — clear any status-bar-sized top padding so video hits y = 0
        if (insideFullBleedFeed) {
            int padTop = scrollable.getPaddingTop();
            if (padTop > 0 && padTop <= maxInsetTol) {
                scrollable.setPadding(scrollable.getPaddingLeft(), 0, scrollable.getPaddingRight(), scrollable.getPaddingBottom());
            }
            return;
        }

        // Case 3: Non-AppBar vertical scroller
        int[] state = adjustedScrollables.get(scrollable);
        if (state == null) {
            int remainingTop = Math.max(0, rvScreenTop - clearedAncestorTopPx);
            int totalPadAdd = clearedAncestorTopPx;

            if (remainingTop > Math.round(dpToPx(4f)) && remainingTop <= statusBarH + Math.round(dpToPx(180f))) {
                View shiftTarget = resolveShiftTarget(scrollable, decorTop, rvScreenTop);
                if (extendTargetTopToZero(shiftTarget, remainingTop)) {
                    totalPadAdd += remainingTop;
                }
            }

            if (totalPadAdd > 0) {
                int newPadTop = scrollable.getPaddingTop() + totalPadAdd;
                scrollable.setPadding(
                        scrollable.getPaddingLeft(),
                        newPadTop,
                        scrollable.getPaddingRight(),
                        scrollable.getPaddingBottom()
                );
                adjustedScrollables.put(scrollable, new int[]{totalPadAdd, newPadTop});
            }
        } else {
            int shift = state[0];
            int expectedPadTop = state[1];
            int currentPadTop = scrollable.getPaddingTop();
            if (currentPadTop < shift) {
                int targetPad = currentPadTop + shift;
                scrollable.setPadding(
                        scrollable.getPaddingLeft(),
                        targetPad,
                        scrollable.getPaddingRight(),
                        scrollable.getPaddingBottom()
                );
                state[1] = targetPad;
            } else if (currentPadTop != expectedPadTop) {
                state[1] = currentPadTop;
            }
        }
    }

    private static View resolveShiftTarget(View scrollable, int decorTop, int rvScreenTop) {
        View target = scrollable;
        int hops = 0;
        while (hops < 4 && target.getParent() instanceof ViewGroup parentVg) {
            Class<?> pCls = parentVg.getClass();
            if (isSubclassOf(pCls, "WatchWhileLayout") || isSubclassOf(pCls, "CoordinatorLayout")
                    || isSubclassOf(pCls, "ViewPager") || parentVg.getId() == android.R.id.content) {
                break;
            }
            parentVg.getLocationOnScreen(tmpLoc2);
            int pTop = tmpLoc2[1] - decorTop;
            boolean sameTop = Math.abs(pTop - rvScreenTop) <= 2;
            boolean isSwipeWrapper = isSubclassOf(pCls, "SwipeRefresh");
            boolean isSingleWrapper = (parentVg instanceof FrameLayout && parentVg.getChildCount() == 1);
            if (sameTop && (isSwipeWrapper || isSingleWrapper)) {
                target = parentVg;
                hops++;
            } else {
                break;
            }
        }
        return target;
    }

    private static boolean extendTargetTopToZero(View target, int shiftPx) {
        ViewGroup.LayoutParams lp = target.getLayoutParams();
        if (!(lp instanceof ViewGroup.MarginLayoutParams mlp)) return false;
        ViewParent parent = target.getParent();
        if (!(parent instanceof ViewGroup parentVg)) return false;

        // Avoid negative topMargin inside a vertical LinearLayout with a visible fixed header above
        // (would overlap a non-scrolling Search/Toolbar AND leave an empty gap at the bottom).
        if (parentVg instanceof LinearLayout ll && ll.getOrientation() == LinearLayout.VERTICAL) {
            int idx = ll.indexOfChild(target);
            for (int i = 0; i < idx; i++) {
                View prev = ll.getChildAt(i);
                if (prev != null && prev.getVisibility() == View.VISIBLE && prev.getHeight() > 0) {
                    return false;
                }
            }
            if (mlp.topMargin > 0) {
                mlp.topMargin = Math.max(0, mlp.topMargin - shiftPx);
                target.setLayoutParams(mlp);
                return true;
            }
            return false;
        }

        if (parentVg instanceof RelativeLayout && lp instanceof RelativeLayout.LayoutParams rlp) {
            int belowId = rlp.getRule(RelativeLayout.BELOW);
            if (belowId != 0) {
                rlp.removeRule(RelativeLayout.BELOW);
                rlp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
                rlp.topMargin = 0;
                target.setLayoutParams(rlp);
                return true;
            }
        }

        if (isSubclassOf(parentVg.getClass(), "ConstraintLayout")) {
            try {
                Field topToBottomF = lp.getClass().getField("topToBottom");
                Field topToTopF = lp.getClass().getField("topToTop");
                int curTopToBottom = topToBottomF.getInt(lp);
                if (curTopToBottom != -1) {
                    topToBottomF.setInt(lp, -1);
                    topToTopF.setInt(lp, 0);
                    mlp.topMargin = 0;
                    target.setLayoutParams(lp);
                    return true;
                }
            } catch (Throwable ignored) {}
        }

        if (mlp.topMargin > 0) {
            mlp.topMargin = Math.max(0, mlp.topMargin - shiftPx);
            target.setLayoutParams(mlp);
            return true;
        }
        return false;
    }

    /**
     * Finds the direct CoordinatorLayout child wrapping {@code view} that has an AppBarLayout
     * ScrollingViewBehavior (works both with un-obfuscated getBehavior() and R8-obfuscated fields).
     */
    @Nullable
    private static View findCoordinatorScrollingChild(View view) {
        View cur = view;
        int hops = 0;
        while (cur != null && hops < 5) {
            ViewParent p = cur.getParent();
            if (p instanceof ViewGroup pg && isSubclassOf(pg.getClass(), "CoordinatorLayout")) {
                ViewGroup.LayoutParams lp = cur.getLayoutParams();
                if (lp != null && isSubclassOf(lp.getClass(), "CoordinatorLayout$LayoutParams")) {
                    Object behavior = extractCoordinatorBehavior(lp);
                    if (behavior != null && isSubclassOf(behavior.getClass(), "ScrollingViewBehavior")) {
                        return cur;
                    }
                    if (behavior != null && findDirectChildSubclass(pg, "AppBarLayout") != null) {
                        return cur;
                    }
                }
                return null;
            }
            cur = (p instanceof View pv) ? pv : null;
            hops++;
        }
        return null;
    }

    @Nullable
    private static Object extractCoordinatorBehavior(ViewGroup.LayoutParams lp) {
        try {
            Method getBehavior = lp.getClass().getMethod("getBehavior");
            return getBehavior.invoke(lp);
        } catch (Throwable ignored) {}
        try {
            for (Class<?> c = lp.getClass(); c != null && c != ViewGroup.MarginLayoutParams.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && isSubclassOf(f.getType(), "CoordinatorLayout$Behavior")) {
                        f.setAccessible(true);
                        Object val = f.get(lp);
                        if (val != null) return val;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @Nullable
    private static ViewGroup findDirectChildSubclass(ViewGroup parent, String classNameSubstring) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View c = parent.getChildAt(i);
            if (c instanceof ViewGroup vg && isSubclassOf(vg.getClass(), classNameSubstring)) {
                return vg;
            }
        }
        return null;
    }

    private static boolean isVerticalScrollableView(View view) {
        if (view instanceof ScrollView || view instanceof ListView) return true;
        Class<?> cls = view.getClass();
        if (isSubclassOf(cls, "RecyclerView") || isSubclassOf(cls, "NestedScrollView")) {
            return true;
        }
        if (view instanceof ViewGroup && !isSubclassOf(cls, "ViewPager")) {
            return view.canScrollVertically(1) || view.canScrollVertically(-1);
        }
        return false;
    }

    private static boolean isSubclassOf(Class<?> cls, String needle) {
        Map<String, Boolean> map = classHierarchyCache.get(cls);
        if (map != null) {
            Boolean cached = map.get(needle);
            if (cached != null) return cached;
        }
        boolean found = false;
        for (Class<?> t = cls; t != null && t != Object.class; t = t.getSuperclass()) {
            if (t.getName().contains(needle)) {
                found = true;
                break;
            }
        }
        if (map == null) {
            map = new HashMap<>(8);
            classHierarchyCache.put(cls, map);
        }
        map.put(needle, found);
        return found;
    }

    @Nullable
    private static ScrimMethodCache getScrimMethods(Class<?> cls) {
        ScrimMethodCache cached = scrimMethodCache.get(cls);
        if (cached != null) {
            return (cached == NO_SCRIM_METHODS) ? null : cached;
        }
        Method m1 = findPublicMethod(cls, "setStatusBarBackground", Drawable.class);
        Method m2 = findPublicMethod(cls, "setStatusBarBackgroundColor", int.class);
        Method m3 = findPublicMethod(cls, "setStatusBarForeground", Drawable.class);
        Method m4 = findPublicMethod(cls, "setStatusBarForegroundColor", int.class);
        Method m5 = findPublicMethod(cls, "setStatusBarScrim", Drawable.class);
        Method m6 = findPublicMethod(cls, "setStatusBarScrimColor", int.class);
        Method m7 = findPublicMethod(cls, "setContentScrim", Drawable.class);
        Method m8 = findPublicMethod(cls, "setContentScrimColor", int.class);
        Method m9 = findPublicMethod(cls, "setDrawTopInsetForeground", boolean.class);
        Method m10 = findPublicMethod(cls, "setInsetForeground", Drawable.class);
        Method m11 = findPublicMethod(cls, "setLiftOnScroll", boolean.class);
        Method m12 = findPublicMethod(cls, "setLifted", boolean.class);

        ScrimMethodCache resolved = (m1 != null || m2 != null || m3 != null || m4 != null
                || m5 != null || m6 != null || m7 != null || m8 != null
                || m9 != null || m10 != null || m11 != null || m12 != null)
                ? new ScrimMethodCache(m1, m2, m3, m4, m5, m6, m7, m8, m9, m10, m11, m12)
                : NO_SCRIM_METHODS;
        scrimMethodCache.put(cls, resolved);
        return (resolved == NO_SCRIM_METHODS) ? null : resolved;
    }

    @Nullable
    private static Method findPublicMethod(Class<?> cls, String name, Class<?> paramType) {
        try {
            return cls.getMethod(name, paramType);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class ScrimMethodCache {
        final Method setStatusBarBackground;
        final Method setStatusBarBackgroundColor;
        final Method setStatusBarForeground;
        final Method setStatusBarForegroundColor;
        final Method setStatusBarScrim;
        final Method setStatusBarScrimColor;
        final Method setContentScrim;
        final Method setContentScrimColor;
        final Method setDrawTopInsetForeground;
        final Method setInsetForeground;
        final Method setLiftOnScroll;
        final Method setLifted;

        ScrimMethodCache(
                Method setStatusBarBackground,
                Method setStatusBarBackgroundColor,
                Method setStatusBarForeground,
                Method setStatusBarForegroundColor,
                Method setStatusBarScrim,
                Method setStatusBarScrimColor,
                Method setContentScrim,
                Method setContentScrimColor,
                Method setDrawTopInsetForeground,
                Method setInsetForeground,
                Method setLiftOnScroll,
                Method setLifted
        ) {
            this.setStatusBarBackground = setStatusBarBackground;
            this.setStatusBarBackgroundColor = setStatusBarBackgroundColor;
            this.setStatusBarForeground = setStatusBarForeground;
            this.setStatusBarForegroundColor = setStatusBarForegroundColor;
            this.setStatusBarScrim = setStatusBarScrim;
            this.setStatusBarScrimColor = setStatusBarScrimColor;
            this.setContentScrim = setContentScrim;
            this.setContentScrimColor = setContentScrimColor;
            this.setDrawTopInsetForeground = setDrawTopInsetForeground;
            this.setInsetForeground = setInsetForeground;
            this.setLiftOnScroll = setLiftOnScroll;
            this.setLifted = setLifted;
        }
    }

    private static boolean isDescendantOf(View child, View potentialAncestor) {
        ViewParent p = child.getParent();
        while (p instanceof View pv) {
            if (pv == potentialAncestor) return true;
            p = pv.getParent();
        }
        return false;
    }

    private static int getStatusBarHeight(View decorView) {
        Integer saved = realStatusBarHeightByDecor.get(decorView);
        if (saved != null && saved > 0) return saved;

        WindowInsets insets = decorView.getRootWindowInsets();
        if (insets != null) {
            int top = extractStatusBarTopFromInsets(insets);
            if (top > 0) {
                realStatusBarHeightByDecor.put(decorView, top);
                return top;
            }
        }
        try {
            Resources res = decorView.getResources();
            int resId = res.getIdentifier("status_bar_height", "dimen", "android");
            if (resId > 0) {
                return res.getDimensionPixelSize(resId);
            }
        } catch (Throwable ignored) {}
        return Math.round(dpToPx(24f));
    }

    private static String getEntryNameLower(View view) {
        int id = view.getId();
        if (id == View.NO_ID) return "";
        try {
            return view.getResources().getResourceEntryName(id).toLowerCase(Locale.US);
        } catch (Throwable ignored) {
            return "";
        }
    }

    @Nullable
    private static Activity resolveActivity(Context context) {
        while (context instanceof ContextWrapper cw) {
            if (cw instanceof Activity act) return act;
            context = cw.getBaseContext();
        }
        return null;
    }

    private static float dpToPx(float dp) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, Resources.getSystem().getDisplayMetrics());
    }
}
