package app.morphe.extension.youtube.patches.fullscreen;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.os.Build;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.shared.Logger;

/**
 * Transparent status bar & edge-to-edge controller for YouTube.
 *
 * Key architectural guarantees tailored to YouTube's MainCollapsingToolbarLayout / Toolbar hierarchy:
 * - Intercepts Window.setStatusBarColor, Window.setDecorFitsSystemWindows, and
 *   Window.setStatusBarContrastEnforced directly at call sites so YouTube cannot re-darken or
 *   re-inset the status bar across Home, Shorts, Subscriptions, You/Library, Playlists, and Search.
 * - NEVER adds top padding inside YouTube's fixed-height Toolbar / MainCollapsingToolbarLayout and
 *   NEVER mutates Toolbar.LayoutParams.height (which previously squished the YouTube logo and text
 *   into 16dp whenever YouTube re-measured Toolbar at ?attr/actionBarSize). Instead, offsets top
 *   bars cleanly via idempotent {@code lp.topMargin} ({@link MarginRecord}) on AppBarLayout's first
 *   visible non-spacer child (or standalone top/search bar), which:
 *     1. Preserves 100% native Toolbar height, logo size, and typography on every tab.
 *     2. Automatically participates in AppBarLayout.getTotalScrollRange() so scrolling content
 *        bleeds edge-to-edge all the way up to y = 0 behind the transparent status bar.
 *     3. Is guarded in O(1) inside OnPreDrawListener so if YouTube's ActionBarController resets
 *        LayoutParams or swaps AppBarLayout children on tab switches (e.g. You tab), topMargin is
 *        re-applied before a single glitched frame renders.
 * - Re-checks after tab-switch translationY animations finish via a debounced deferred sync so
 *   switching tabs never leaves the toolbar stuck behind the status bar.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class YouTubeTransparentStatusBarHelper {

    private static final int MAX_ENTRY_NAME_CACHE = 512;
    private static final int MAX_CONSECUTIVE_PREDRAW_SKIPS = 3;
    private static final long DEFERRED_ANIM_SETTLE_MS = 220L;

    private static WeakReference<Window> trackedYouTubeWindowRef = new WeakReference<>(null);
    private static WeakReference<View> trackedDecorViewRef = new WeakReference<>(null);

    private static final Set<View> hookedDecorViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> forceStripTopInsetViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> wrappedInsetViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> activePassThroughViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> suppressedTopScrims =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> clearedTopBarViews =
            Collections.newSetFromMap(new WeakHashMap<>());

    // Idempotent topMargin tracking for top bars / AppBarLayout first child / Search bars.
    private static final Map<View, MarginRecord> marginRecords = new WeakHashMap<>();
    // Maps each AppBarLayout to whichever child currently owns its status-bar topMargin.
    private static final Map<ViewGroup, WeakReference<View>> appBarManagedChild = new WeakHashMap<>();
    // Tracks AppBarLayouts onto which we mirrored a colored/gradient Toolbar background (e.g. Playlists).
    private static final Set<ViewGroup> mirroredAppBarBgs =
            Collections.newSetFromMap(new WeakHashMap<>());
    // Idempotent safe top padding strictly for full-height scroll containers & full-bleed hero/colored headers.
    private static final Map<View, PadRecord> padRecords = new WeakHashMap<>();
    // Original heights of collapsed pure status-bar spacer views so toggle-OFF restores them.
    private static final Map<View, Integer> collapsedSpacerHeights = new WeakHashMap<>();
    // Original margins/heights of decorative gradient backdrop views pulled up to y = 0.
    private static final Map<View, PulledBackdropRecord> pulledBackdropRecords = new WeakHashMap<>();

    private static final HashMap<Class<?>, StatusBarScrimMethods> STATUS_BAR_SCRIM_CACHE = new HashMap<>();
    private static final StatusBarScrimMethods NO_SCRIM_METHODS =
            new StatusBarScrimMethods(null, null, null, null, null, null, null);
    private static final HashMap<Class<?>, Method> SHAPE_FILL_COLOR_CACHE = new HashMap<>();
    private static final Method NO_FILL_METHOD;
    private static final Map<Integer, String> entryNameCache = new HashMap<>(128);
    private static final int[] tmpLoc = new int[2];

    static {
        Method sentinel = null;
        try {
            sentinel = Object.class.getMethod("toString");
        } catch (NoSuchMethodException ex) {
            Logger.printDebug(() -> "NO_FILL_METHOD sentinel init failed: " + ex.getMessage());
        }
        NO_FILL_METHOD = sentinel;
    }

    private static final class MarginRecord {
        final int baseTopMargin;
        int appliedPx;

        MarginRecord(int baseTopMargin) {
            this.baseTopMargin = baseTopMargin;
        }
    }

    private static final class PadRecord {
        final int basePadTop;
        final int baseLpHeight;
        final boolean hadFixedHeight;
        int appliedPx;

        PadRecord(int basePadTop, int baseLpHeight, boolean hadFixedHeight) {
            this.basePadTop = basePadTop;
            this.baseLpHeight = baseLpHeight;
            this.hadFixedHeight = hadFixedHeight;
        }
    }

    private static final class PulledBackdropRecord {
        final int origTopMargin;
        final int origLpHeight;
        final boolean hadFixedHeight;

        PulledBackdropRecord(int origTopMargin, int origLpHeight, boolean hadFixedHeight) {
            this.origTopMargin = origTopMargin;
            this.origLpHeight = origLpHeight;
            this.hadFixedHeight = hadFixedHeight;
        }
    }

    private YouTubeTransparentStatusBarHelper() {
    }

    private static boolean isActive() {
        return YouTubeFullscreenFilter.transparentStatusBarEnabled
                && YouTubeAddonSettings.TSB_ENABLED.get();
    }

    private static boolean isTrackedYouTubeWindow(@Nullable Window window) {
        if (window == null) {
            return false;
        }
        Window tracked = trackedYouTubeWindowRef.get();
        if (tracked != null && tracked == window) {
            return true;
        }
        Activity act = resolveActivity(window.getContext());
        if (act != null && YouTubeFullscreenFilter.isTargetActivity(act)) {
            trackedYouTubeWindowRef = new WeakReference<>(window);
            return true;
        }
        return false;
    }

    private static boolean isViewInTrackedWindow(@Nullable View view) {
        if (view == null) {
            return false;
        }
        Activity act = resolveActivity(view.getContext());
        if (act != null) {
            if (!YouTubeFullscreenFilter.isTargetActivity(act)) {
                return false;
            }
            if (YouTubeFullscreenFilter.isFloatingOrSplitMode(act)) {
                return false;
            }
            Window w = act.getWindow();
            if (w != null) {
                trackedYouTubeWindowRef = new WeakReference<>(w);
            }
            return true;
        }
        View decor = trackedDecorViewRef.get();
        return decor != null && view.getRootView() == decor;
    }

    @Nullable
    private static Activity resolveActivity(@Nullable Context ctx) {
        Context cur = ctx;
        int hops = 0;
        while (cur instanceof ContextWrapper && hops < 12) {
            if (cur instanceof Activity) {
                return (Activity) cur;
            }
            cur = ((ContextWrapper) cur).getBaseContext();
            hops++;
        }
        return (cur instanceof Activity) ? (Activity) cur : null;
    }

    // =========================================================================
    // Bytecode Call-Site Interception Entry Points (invoked by YouTubeFullscreenPatch.kt)
    // =========================================================================

    public static void setStatusBarColor(@Nullable Window window, int color) {
        if (window == null) {
            return;
        }
        try {
            if (isActive() && isTrackedYouTubeWindow(window)) {
                window.setStatusBarColor(Color.TRANSPARENT);
            } else {
                window.setStatusBarColor(color);
            }
        } catch (Exception ex) {
            Logger.printException(() -> "YouTube TSB setStatusBarColor failure", ex);
        }
    }

    public static void setDecorFitsSystemWindows(@Nullable Window window, boolean decorFitsSystemWindows) {
        if (window == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                if (isActive() && isTrackedYouTubeWindow(window)) {
                    window.setDecorFitsSystemWindows(false);
                } else {
                    window.setDecorFitsSystemWindows(decorFitsSystemWindows);
                }
            }
        } catch (Exception ex) {
            Logger.printException(() -> "YouTube TSB setDecorFitsSystemWindows failure", ex);
        }
    }

    public static void setStatusBarContrastEnforced(@Nullable Window window, boolean ensureContrast) {
        if (window == null) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                if (isActive() && isTrackedYouTubeWindow(window)) {
                    window.setStatusBarContrastEnforced(false);
                } else {
                    window.setStatusBarContrastEnforced(ensureContrast);
                }
            }
        } catch (Exception ex) {
            Logger.printException(() -> "YouTube TSB setStatusBarContrastEnforced failure", ex);
        }
    }

    public static void setOnApplyWindowInsetsListener(
            @Nullable View view,
            @Nullable View.OnApplyWindowInsetsListener listener
    ) {
        if (view == null) {
            return;
        }
        try {
            if (!isActive() || !isViewInTrackedWindow(view)
                    || listener instanceof WrappedInsetsListener
                    || listener instanceof ZeroTopPassThroughListener) {
                view.setOnApplyWindowInsetsListener(listener);
                return;
            }
            if (isProtectedPlayerOrNavView(view)) {
                view.setOnApplyWindowInsetsListener(listener);
                return;
            }
            if (listener == null) {
                if (forceStripTopInsetViews.contains(view)) {
                    view.setOnApplyWindowInsetsListener(ZeroTopPassThroughListener.INSTANCE);
                    wrappedInsetViews.add(view);
                } else {
                    view.setOnApplyWindowInsetsListener(null);
                }
                return;
            }
            view.setOnApplyWindowInsetsListener(new WrappedInsetsListener(listener));
            wrappedInsetViews.add(view);
        } catch (Exception ex) {
            Logger.printException(() -> "YouTube TSB setOnApplyWindowInsetsListener failure", ex);
            try {
                view.setOnApplyWindowInsetsListener(listener);
            } catch (Exception ignoredEx) {
                Logger.printDebug(() -> "Fallback setOnApplyWindowInsetsListener failed: " + ignoredEx.getMessage());
            }
        }
    }

    // =========================================================================
    // Pre-Layout WindowInsets Wrappers
    // =========================================================================

    private static final class ZeroTopPassThroughListener implements View.OnApplyWindowInsetsListener {
        static final ZeroTopPassThroughListener INSTANCE = new ZeroTopPassThroughListener();

        @Override
        public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
            if (insets == null || !isActive() || isProtectedPlayerOrNavSubtree(v)) {
                return v.onApplyWindowInsets(insets);
            }
            if (!activePassThroughViews.add(v)) {
                return insets;
            }
            try {
                int topInset = extractStatusBarTop(insets, v);
                if (topInset <= 0 || !forceStripTopInsetViews.contains(v)) {
                    return v.onApplyWindowInsets(insets);
                }
                WindowInsets res = v.onApplyWindowInsets(stripStatusBarTopFromInsets(insets));
                clearTopPaddingOrMarginIfStatusBarSized(v, getMaxStatusBarTolerance(v, topInset));
                // Restore real statusBars.top on the returned insets so child views know the real height.
                return restoreTopInset(res, insets);
            } catch (Exception ex) {
                Logger.printDebug(() -> "ZeroTopPassThroughListener failure: " + ex.getMessage());
                return insets;
            } finally {
                activePassThroughViews.remove(v);
            }
        }
    }

    private static final class WrappedInsetsListener implements View.OnApplyWindowInsetsListener {
        private final View.OnApplyWindowInsetsListener delegate;

        WrappedInsetsListener(View.OnApplyWindowInsetsListener delegate) {
            this.delegate = delegate;
        }

        @Override
        public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
            if (insets == null || !isActive() || isProtectedPlayerOrNavSubtree(v)) {
                return delegate.onApplyWindowInsets(v, insets);
            }

            try {
                markTrackedStateDirty();

                int topInset = extractStatusBarTop(insets, v);
                if (topInset <= 0) {
                    return delegate.onApplyWindowInsets(v, insets);
                }

                String resName = getViewEntryNameLower(v);
                boolean isReel = isReelOrShortsView(v, resName);
                if (isReel && !YouTubeAddonSettings.TSB_TRANSPARENT_SHORTS.get()) {
                    return delegate.onApplyWindowInsets(v, insets);
                }

                Class<?> cls = v.getClass();
                int maxTol = getMaxStatusBarTolerance(v, topInset);
                int extraPx = getExtraTopPaddingPx(v);
                int desiredTop = topInset + extraPx;

                // 1. Root / system chrome / WatchWhile / pane / CoordinatorLayout / DrawerLayout /
                //    FragmentContainerView / ScrimInsetsFrameLayout / stripped containers:
                //    keep at y = 0 and forward real statusBars.top to children via restoreTopInset.
                boolean isRootOrBrowseContainer = forceStripTopInsetViews.contains(v)
                        || isSystemChromeAboveContent(v)
                        || v.getId() == android.R.id.content
                        || v.getId() == YouTubeFullscreenFilter.paneFragmentContainerId
                        || resName.contains("watch_while")
                        || resName.contains("next_gen_watch_container")
                        || isSubclassNamed(cls, "CoordinatorLayout")
                        || isSubclassNamed(cls, "DrawerLayout")
                        || isSubclassNamed(cls, "FragmentContainerView")
                        || isSubclassNamed(cls, "ScrimInsetsFrameLayout");

                if (isRootOrBrowseContainer) {
                    boolean isAboveWatch = isAboveWatchWhile(v);
                    WindowInsets passed = isAboveWatch ? insets : stripStatusBarTopFromInsets(insets);
                    WindowInsets result = delegate.onApplyWindowInsets(v, passed);
                    clearTopPaddingOrMarginIfStatusBarSized(v, maxTol);
                    unclipContainer(v);
                    return restoreTopInset(result, insets);
                }

                // 2. AppBarLayout:
                //    For standard toolbar-height AppBarLayouts (Home/Subscriptions), strip top inset
                //    and offset its first visible child cleanly via lp.topMargin.
                //    For tall hero AppBarLayouts (You tab / Channel hero with ambient gradient),
                //    preserve its ambient gradient and let it flow full-bleed to y = 0 so its
                //    Toolbar and sibling hero profile header stay aligned with zero overlap.
                if (YouTubeScrollToolbarHelper.isAppBarLayoutClass(v)) {
                    unclipContainer(v);
                    boolean isTallHero = isTallHeroHeader(v, topInset);
                    if (YouTubeAddonSettings.TSB_SUPPRESS_SCRIMS.get()) {
                        clearScrimsOnViewGroup((ViewGroup) v, false, true, false, false, false, isTallHero);
                    }
                    if (isTallHero) {
                        return delegate.onApplyWindowInsets(v, insets);
                    }
                    WindowInsets result = delegate.onApplyWindowInsets(v, stripStatusBarTopFromInsets(insets));
                    clearTopPaddingOrMarginIfStatusBarSized(v, maxTol);
                    if (YouTubeAddonSettings.TSB_TRANSPARENT_TOP_BAR.get()) {
                        clearTopBarOpaqueBackground(v, topInset);
                        clearedTopBarViews.add(v);
                    }
                    if (v instanceof ViewGroup) {
                        ViewGroup appBar = (ViewGroup) v;
                        if (!hasAncestorTopInsetBelowWatchWhile(v, topInset)) {
                            applyAppBarFirstChildTopMargin(appBar, desiredTop, topInset);
                        }
                    }
                    return stripStatusBarTopFromInsets(result != null ? result : insets);
                }

                // 3. CollapsingToolbarLayout (e.g. YouTube's MainCollapsingToolbarLayout):
                //    For tall hero headers (You tab with ambient gradient + profile header), keep
                //    native status-bar insets and ambient gradient intact so Toolbar and profile
                //    content stay aligned at y = statusBarH while the gradient fills to y = 0.
                //    For toolbar-only CollapsingToolbarLayout (Home/Subscriptions), strip top inset
                //    so AppBarLayout positions it cleanly via topMargin with zero Toolbar squishing.
                if (isSubclassNamed(cls, "CollapsingToolbarLayout")) {
                    unclipContainer(v);
                    boolean isTallHero = isTallHeroHeader(v, topInset);
                    if (YouTubeAddonSettings.TSB_SUPPRESS_SCRIMS.get()) {
                        clearScrimsOnViewGroup((ViewGroup) v, false, false, true, false, false, isTallHero);
                    }
                    if (isTallHero) {
                        return delegate.onApplyWindowInsets(v, insets);
                    }
                    WindowInsets result = delegate.onApplyWindowInsets(v, stripStatusBarTopFromInsets(insets));
                    if (v.getPaddingTop() > 0 && v.getPaddingTop() <= maxTol) {
                        zeroTopPadding(v);
                    }
                    return stripStatusBarTopFromInsets(result != null ? result : insets);
                }

                // 4. Standalone Search header / Toolbar container (NOT inside AppBarLayout):
                //    Apply topMargin (NEVER paddingTop inside Toolbar!) and consume top for children.
                if (isStandaloneTopBarOrSearchContainer(v, resName)) {
                    WindowInsets result = delegate.onApplyWindowInsets(v, stripStatusBarTopFromInsets(insets));
                    if (!hasAppBarAncestor(v, trackedDecorViewRef.get())
                            && !hasAncestorTopInsetBelowWatchWhile(v, topInset)) {
                        if (YouTubeAddonSettings.TSB_SEARCH_SAFE_PADDING.get() || !resName.contains("search")) {
                            applyTopBarOffset(v, desiredTop);
                        }
                    }
                    if (YouTubeAddonSettings.TSB_TRANSPARENT_TOP_BAR.get()
                            && !resName.contains("search_box")) {
                        clearTopBarOpaqueBackground(v, topInset);
                        clearedTopBarViews.add(v);
                    }
                    return stripStatusBarTopFromInsets(result != null ? result : insets);
                }

                // 5. Shorts root containers: bleed video cleanly to y = 0 while restoring top for header.
                if (isReel && !resName.contains("header") && !resName.contains("top_bar")
                        && !resName.contains("toolbar")) {
                    WindowInsets result = delegate.onApplyWindowInsets(v, stripStatusBarTopFromInsets(insets));
                    clearTopPaddingOrMarginIfStatusBarSized(v, maxTol);
                    return restoreTopInset(result, insets);
                }
            } catch (Exception ex) {
                Logger.printDebug(() -> "WrappedInsetsListener guard fallback: " + ex.getMessage());
            }

            return delegate.onApplyWindowInsets(v, insets);
        }
    }

    private static void markTrackedStateDirty() {
        Activity act = YouTubeFullscreenFilter.currentActivityRef.get();
        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
            YouTubeFullscreenFilter.ActivityState state = YouTubeFullscreenFilter.getState(act);
            if (state != null) {
                state.tsbLayoutDirty = true;
            }
        }
    }

    private static WindowInsets stripStatusBarTopFromInsets(WindowInsets insets) {
        if (insets == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsets.Builder builder = new WindowInsets.Builder(insets);
                Insets sb = insets.getInsets(WindowInsets.Type.statusBars());
                if (sb.top != 0) {
                    builder.setInsets(WindowInsets.Type.statusBars(), Insets.of(sb.left, 0, sb.right, sb.bottom));
                }
                Insets sbIgn = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars());
                if (sbIgn.top != 0) {
                    builder.setInsetsIgnoringVisibility(
                            WindowInsets.Type.statusBars(),
                            Insets.of(sbIgn.left, 0, sbIgn.right, sbIgn.bottom)
                    );
                }
                Insets dc = insets.getInsets(WindowInsets.Type.displayCutout());
                if (dc.top != 0) {
                    builder.setInsets(WindowInsets.Type.displayCutout(), Insets.of(dc.left, 0, dc.right, dc.bottom));
                }
                return builder.build();
            }
            if (insets.getSystemWindowInsetTop() != 0) {
                return insets.replaceSystemWindowInsets(
                        insets.getSystemWindowInsetLeft(),
                        0,
                        insets.getSystemWindowInsetRight(),
                        insets.getSystemWindowInsetBottom()
                );
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "stripStatusBarTopFromInsets failed: " + ex.getMessage());
        }
        return insets;
    }

    private static WindowInsets restoreTopInset(@Nullable WindowInsets result, WindowInsets original) {
        if (original == null) {
            return result;
        }
        if (result == null) {
            return original;
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets origSb = original.getInsets(WindowInsets.Type.statusBars());
                Insets origSbIgn = original.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars());
                Insets origDc = original.getInsets(WindowInsets.Type.displayCutout());
                Insets resSb = result.getInsets(WindowInsets.Type.statusBars());
                Insets resSbIgn = result.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars());
                Insets resDc = result.getInsets(WindowInsets.Type.displayCutout());
                if (resSb.top == origSb.top && resSbIgn.top == origSbIgn.top && resDc.top == origDc.top) {
                    return result;
                }
                WindowInsets.Builder builder = new WindowInsets.Builder(result);
                if (resSb.top != origSb.top) {
                    builder.setInsets(
                            WindowInsets.Type.statusBars(),
                            Insets.of(resSb.left, origSb.top, resSb.right, resSb.bottom)
                    );
                }
                if (resSbIgn.top != origSbIgn.top) {
                    builder.setInsetsIgnoringVisibility(
                            WindowInsets.Type.statusBars(),
                            Insets.of(resSbIgn.left, origSbIgn.top, resSbIgn.right, resSbIgn.bottom)
                    );
                }
                if (resDc.top != origDc.top) {
                    builder.setInsets(
                            WindowInsets.Type.displayCutout(),
                            Insets.of(resDc.left, origDc.top, resDc.right, resDc.bottom)
                    );
                }
                return builder.build();
            }
            int origTop = original.getSystemWindowInsetTop();
            if (result.getSystemWindowInsetTop() != origTop) {
                return result.replaceSystemWindowInsets(
                        result.getSystemWindowInsetLeft(),
                        origTop,
                        result.getSystemWindowInsetRight(),
                        result.getSystemWindowInsetBottom()
                );
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "restoreTopInset failed: " + ex.getMessage());
        }
        return result;
    }

    private static int extractStatusBarTop(WindowInsets insets, View v) {
        if (insets != null) {
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    int sb = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
                    int dc = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
                    int top = Math.max(sb, dc);
                    if (top > 0) {
                        YouTubeFullscreenFilter.cachedStatusBarHeightPx = top;
                        return top;
                    }
                } else {
                    int top = insets.getSystemWindowInsetTop();
                    if (top > 0) {
                        YouTubeFullscreenFilter.cachedStatusBarHeightPx = top;
                        return top;
                    }
                }
            } catch (Exception ex) {
                Logger.printDebug(() -> "extractStatusBarTop failed: " + ex.getMessage());
            }
        }
        return YouTubeFullscreenFilter.cachedStatusBarHeightPx > 0
                ? YouTubeFullscreenFilter.cachedStatusBarHeightPx
                : YouTubeFullscreenFilter.readStatusBarHeightPx(v.getResources());
    }

    private static int getExtraTopPaddingPx(View v) {
        return YouTubeFullscreenFilter.dpToPx(
                v != null ? v.getResources() : null,
                Math.max(0, YouTubeAddonSettings.TSB_EXTRA_TOP_PADDING_DP.get())
        );
    }

    private static int getMinStatusBarPx(View v, int sbHeight) {
        return Math.max(8, sbHeight - YouTubeFullscreenFilter.dpToPx(v != null ? v.getResources() : null, 10));
    }

    private static int getMaxStatusBarTolerance(View v, int sbHeight) {
        int sb = sbHeight > 0
                ? sbHeight
                : (YouTubeFullscreenFilter.cachedStatusBarHeightPx > 0
                ? YouTubeFullscreenFilter.cachedStatusBarHeightPx
                : YouTubeFullscreenFilter.readStatusBarHeightPx(v != null ? v.getResources() : null));
        return Math.max(sb, YouTubeFullscreenFilter.dpToPx(v != null ? v.getResources() : null, 24))
                + YouTubeFullscreenFilter.dpToPx(v != null ? v.getResources() : null, 24);
    }

    // =========================================================================
    // Settings Live Refresh & Clean Restore
    // =========================================================================

    static void refreshFromSettings() {
        YouTubeFullscreenFilter.MAIN_HANDLER.post(() -> {
            try {
                Activity act = YouTubeFullscreenFilter.currentActivityRef.get();
                if (act == null || act.isFinishing() || act.isDestroyed()) {
                    return;
                }
                Window w = act.getWindow();
                View decor = (w != null) ? w.getDecorView() : null;
                if (decor == null) {
                    return;
                }
                YouTubeFullscreenFilter.ActivityState state = YouTubeFullscreenFilter.getState(act);

                if (!isActive()) {
                    restoreNativeState(decor, state);
                    return;
                }

                state.tsbLayoutDirty = true;
                state.tsbConsecutivePreDrawSkips = 0;
                applyTransparentStatusBarInternal(act, decor, state);
                decor.requestApplyInsets();
            } catch (Exception ex) {
                Logger.printException(() -> "YouTube TSB refreshFromSettings failure", ex);
            }
        });
    }

    private static void restoreNativeState(View decor, YouTubeFullscreenFilter.ActivityState state) {
        try {
            if (state != null && state.tsbDeferredSyncRunnable != null) {
                decor.removeCallbacks(state.tsbDeferredSyncRunnable);
                state.tsbDeferredSyncRunnable = null;
            }
            // Restore all idempotent topMargin records on top bars.
            ArrayList<View> margined = new ArrayList<>(marginRecords.keySet());
            for (int i = 0; i < margined.size(); i++) {
                View v = margined.get(i);
                MarginRecord rec = marginRecords.remove(v);
                if (v == null || rec == null) continue;
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                    if (mlp.topMargin != rec.baseTopMargin) {
                        mlp.topMargin = rec.baseTopMargin;
                        v.setLayoutParams(mlp);
                    }
                }
            }
            appBarManagedChild.clear();

            // Restore all idempotent top padding records on scroll containers.
            ArrayList<View> padded = new ArrayList<>(padRecords.keySet());
            for (int i = 0; i < padded.size(); i++) {
                View v = padded.get(i);
                PadRecord rec = padRecords.remove(v);
                if (v == null || rec == null) continue;
                v.setPadding(v.getPaddingLeft(), rec.basePadTop, v.getPaddingRight(), v.getPaddingBottom());
                if (rec.hadFixedHeight) {
                    ViewGroup.LayoutParams lp = v.getLayoutParams();
                    if (lp != null && lp.height != rec.baseLpHeight) {
                        lp.height = rec.baseLpHeight;
                        v.setLayoutParams(lp);
                    }
                }
            }

            // Restore collapsed status-bar spacer heights.
            ArrayList<View> spacers = new ArrayList<>(collapsedSpacerHeights.keySet());
            for (int i = 0; i < spacers.size(); i++) {
                View s = spacers.get(i);
                Integer origH = collapsedSpacerHeights.remove(s);
                if (s != null && origH != null) {
                    ViewGroup.LayoutParams lp = s.getLayoutParams();
                    if (lp != null && lp.height != origH) {
                        lp.height = origH;
                        s.setLayoutParams(lp);
                    }
                }
            }

            // Restore suppressed scrim views.
            ArrayList<View> scrims = new ArrayList<>(suppressedTopScrims);
            suppressedTopScrims.clear();
            for (int i = 0; i < scrims.size(); i++) {
                View s = scrims.get(i);
                if (s != null) {
                    s.setAlpha(1f);
                    s.setScaleY(1f);
                    if (s.getVisibility() == View.INVISIBLE) {
                        s.setVisibility(View.VISIBLE);
                    }
                }
            }

            // Restore pulled decorative gradient backdrops.
            ArrayList<View> backdrops = new ArrayList<>(pulledBackdropRecords.keySet());
            for (int i = 0; i < backdrops.size(); i++) {
                View b = backdrops.get(i);
                PulledBackdropRecord rec = pulledBackdropRecords.remove(b);
                if (b == null || rec == null) continue;
                ViewGroup.LayoutParams lp = b.getLayoutParams();
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                    boolean changed = false;
                    if (mlp.topMargin != rec.origTopMargin) {
                        mlp.topMargin = rec.origTopMargin;
                        changed = true;
                    }
                    if (rec.hadFixedHeight && mlp.height != rec.origLpHeight) {
                        mlp.height = rec.origLpHeight;
                        changed = true;
                    }
                    if (changed) {
                        b.setLayoutParams(mlp);
                    }
                }
            }

            // Clear any mirrored AppBarLayout backgrounds.
            ArrayList<ViewGroup> mirrored = new ArrayList<>(mirroredAppBarBgs);
            mirroredAppBarBgs.clear();
            for (int i = 0; i < mirrored.size(); i++) {
                ViewGroup ab = mirrored.get(i);
                if (ab != null) {
                    ab.setBackgroundColor(Color.TRANSPARENT);
                }
            }

            clearedTopBarViews.clear();
            forceStripTopInsetViews.clear();
            if (state != null) {
                state.tsbConsecutivePreDrawSkips = 0;
                state.trackedAppBarHeroMode = false;
                state.trackedAppBarColoredMode = false;
                state.trackedAppBarRef = new WeakReference<>(null);
                state.trackedAppBarFirstChildRef = new WeakReference<>(null);
            }
            decor.requestApplyInsets();
        } catch (Exception ex) {
            Logger.printDebug(() -> "restoreNativeState failed: " + ex.getMessage());
        }
    }

    // =========================================================================
    // O(1) PreDraw Guard, GlobalLayout Trigger & Post-Animation Deferred Sync
    // =========================================================================

    static void makeStatusBarBackgroundTransparent(View view) {
        if (!isActive() || !YouTubeAddonSettings.TSB_SUPPRESS_SCRIMS.get()) {
            return;
        }
        try {
            if (view != null) {
                silenceStatusBarScrimView(view);
                suppressedTopScrims.add(view);
            }
            Activity act = YouTubeFullscreenFilter.currentActivityRef.get();
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                configureTransparentStatusBarWindow(act);
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "makeStatusBarBackgroundTransparent failed: " + ex.getMessage());
        }
    }

    static void configureTransparentStatusBarWindow(Activity activity) {
        if (!isActive() || activity == null || YouTubeFullscreenFilter.isFloatingOrSplitMode(activity)) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        trackedYouTubeWindowRef = new WeakReference<>(window);
        try {
            WindowManager.LayoutParams attrs = window.getAttributes();
            if (attrs != null) {
                if ((attrs.flags & WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS) != 0) {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
                }
                if ((attrs.flags & WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS) == 0) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                }
                boolean attrsChanged = false;
                if (Build.VERSION.SDK_INT >= 30) {
                    if (attrs.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS) {
                        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                        attrsChanged = true;
                    }
                    int fitTypes = attrs.getFitInsetsTypes();
                    int nextFitTypes = fitTypes & ~WindowInsets.Type.statusBars();
                    if (nextFitTypes != fitTypes) {
                        attrs.setFitInsetsTypes(nextFitTypes);
                        attrsChanged = true;
                    }
                } else if (Build.VERSION.SDK_INT >= 28) {
                    if (attrs.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
                        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                        attrsChanged = true;
                    }
                }
                if (attrsChanged) {
                    window.setAttributes(attrs);
                }
            }

            if (window.getStatusBarColor() != Color.TRANSPARENT) {
                window.setStatusBarColor(Color.TRANSPARENT);
            }

            if (Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced()) {
                window.setStatusBarContrastEnforced(false);
            }

            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
            } else {
                View decor = window.getDecorView();
                if (decor != null) {
                    int flags = decor.getSystemUiVisibility();
                    int wanted = flags
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
                    if (wanted != flags) {
                        decor.setSystemUiVisibility(wanted);
                    }
                }
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "configureTransparentStatusBarWindow failed: " + ex.getMessage());
        }
    }

    static void ensurePreDrawGuardInstalled(
            Activity activity,
            View decor,
            YouTubeFullscreenFilter.ActivityState state
    ) {
        if (decor == null || state == null || hookedDecorViews.contains(decor)) {
            return;
        }
        hookedDecorViews.add(decor);
        trackedDecorViewRef = new WeakReference<>(decor);

        WeakReference<Activity> actRef = new WeakReference<>(activity);
        WeakReference<View> decorRef = new WeakReference<>(decor);

        state.tsbGlobalLayoutListener = () -> {
            if (isActive() && state.activityResumed) {
                state.tsbLayoutDirty = true;
            }
        };

        state.tsbPreDrawListener = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (!isActive() || !state.activityResumed) {
                    state.tsbConsecutivePreDrawSkips = 0;
                    return true;
                }
                Activity act = actRef.get();
                View dec = decorRef.get();
                if (act == null || dec == null || act.isFinishing() || act.isDestroyed()) {
                    state.tsbConsecutivePreDrawSkips = 0;
                    return true;
                }
                if (YouTubeFullscreenFilter.isFloatingOrSplitMode(act)) {
                    state.tsbConsecutivePreDrawSkips = 0;
                    return true;
                }

                // O(1) instant checks before every frame draws (zero tree walks during scroll!).
                try {
                    boolean frameMutated = false;

                    Window w = act.getWindow();
                    if (w != null && w.getStatusBarColor() != Color.TRANSPARENT) {
                        w.setStatusBarColor(Color.TRANSPARENT);
                    }

                    if (YouTubeAddonSettings.TSB_SUPPRESS_SCRIMS.get()) {
                        View sysBg = state.watchedSysStatusBgRef.get();
                        if (sysBg != null && (sysBg.getVisibility() == View.VISIBLE || sysBg.getAlpha() > 0f)) {
                            silenceStatusBarScrimView(sysBg);
                        }
                        if (!suppressedTopScrims.isEmpty()) {
                            for (View scrim : suppressedTopScrims) {
                                if (scrim != null && scrim.isAttachedToWindow()
                                        && (scrim.getVisibility() == View.VISIBLE || scrim.getAlpha() > 0f)) {
                                    silenceStatusBarScrimView(scrim);
                                }
                            }
                        }
                    }

                    int sbHForGuard = YouTubeFullscreenFilter.cachedStatusBarHeightPx;

                    if (YouTubeAddonSettings.TSB_TRANSPARENT_TOP_BAR.get() && !clearedTopBarViews.isEmpty()) {
                        for (View bar : clearedTopBarViews) {
                            if (bar != null && bar.isAttachedToWindow() && bar.isShown()) {
                                // Clear ONLY flat neutral black/dark-gray/white surfaces; colored playlist
                                // tints and gradient drawables are ALWAYS preserved!
                                Drawable bg = bar.getBackground();
                                if (isFlatNeutralSurfaceDrawable(bg, bar, sbHForGuard)) {
                                    bar.setBackgroundColor(Color.TRANSPARENT);
                                }
                            }
                        }
                    }

                    // O(1) guard on managed top-bar MarginRecords: if YouTube's ActionBarController
                    // replaces LayoutParams with topMargin = 0 or re-applies internal paddingTop on
                    // Toolbar during tab switches, restore immediately BEFORE draw!
                    // If a reused MainCollapsingToolbarLayout expanded into a tall hero header
                    // (You tab) or received a colored/gradient background (Playlist), defer to
                    // applyTransparentStatusBarInternal instead of forcing topMargin.
                    if (!marginRecords.isEmpty()) {
                        for (Map.Entry<View, MarginRecord> entry : marginRecords.entrySet()) {
                            View bar = entry.getKey();
                            MarginRecord rec = entry.getValue();
                            if (bar == null || rec == null || rec.appliedPx <= 0
                                    || !bar.isAttachedToWindow() || !bar.isShown()) {
                                continue;
                            }
                            if (sbHForGuard > 0
                                    && (isTallHeroHeader(bar, sbHForGuard)
                                    || (!isSubclassNamed(bar.getClass(), "Toolbar")
                                    && hasColoredOrGradientBackground(bar, sbHForGuard)))) {
                                state.tsbLayoutDirty = true;
                                continue;
                            }
                            ViewGroup.LayoutParams lp = bar.getLayoutParams();
                            if (lp instanceof ViewGroup.MarginLayoutParams) {
                                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                                int wanted = rec.baseTopMargin + rec.appliedPx;
                                if (mlp.topMargin != wanted) {
                                    mlp.topMargin = wanted;
                                    bar.setLayoutParams(mlp);
                                    frameMutated = true;
                                }
                            }
                            if (sbHForGuard > 0
                                    && stripInternalToolbarStatusBarPadding(
                                            bar,
                                            getMinStatusBarPx(bar, sbHForGuard),
                                            getMaxStatusBarTolerance(bar, sbHForGuard))) {
                                frameMutated = true;
                            }
                        }
                    }

                    // O(1) detection if YouTube's shared AppBarLayout swapped its first visible child,
                    // transitioned between toolbar mode and tall hero mode (You tab), OR gained/lost
                    // a colored/gradient background (Playlist page).
                    ViewGroup trackedAppBar = state.trackedAppBarRef.get();
                    if (trackedAppBar != null && trackedAppBar.isAttachedToWindow() && trackedAppBar.isShown()) {
                        if (sbHForGuard > 0) {
                            View curFirst = findFirstVisibleNonSpacerChild(trackedAppBar, sbHForGuard);
                            boolean curHero = isTallHeroHeader(trackedAppBar, sbHForGuard)
                                    || (curFirst != null && isTallHeroHeader(curFirst, sbHForGuard));
                            boolean curColored = (!mirroredAppBarBgs.contains(trackedAppBar)
                                    && hasColoredOrGradientBackground(trackedAppBar, sbHForGuard))
                                    || (curFirst != null && hasColoredOrGradientBackground(curFirst, sbHForGuard));
                            if (!curColored && curFirst instanceof ViewGroup) {
                                View innerTb = findToolbarInsideCollapsing((ViewGroup) curFirst, 0);
                                if (innerTb != null && hasColoredOrGradientBackground(innerTb, sbHForGuard)) {
                                    curColored = true;
                                }
                            }
                            if (curFirst != state.trackedAppBarFirstChildRef.get()
                                    || curHero != state.trackedAppBarHeroMode
                                    || curColored != state.trackedAppBarColoredMode) {
                                state.trackedAppBarFirstChildRef = new WeakReference<>(curFirst);
                                state.trackedAppBarHeroMode = curHero;
                                state.trackedAppBarColoredMode = curColored;
                                state.tsbLayoutDirty = true;
                            }
                        }
                    }

                    // O(1) detection of hide()+add() pane fragment swaps (Playlists, Channels, Search, You).
                    View pane = state.cachedPaneContainerRef.get();
                    if (pane instanceof ViewGroup) {
                        ViewGroup paneVg = (ViewGroup) pane;
                        int cnt = paneVg.getChildCount();
                        View topChild = findTopVisibleChild(paneVg);
                        int topVis = topChild != null ? topChild.getVisibility() : -1;
                        if (cnt != state.lastWatchedPaneChildCount
                                || topChild != state.lastWatchedPaneTopChildRef.get()
                                || topVis != state.lastWatchedPaneTopVis) {
                            state.lastWatchedPaneChildCount = cnt;
                            state.lastWatchedPaneTopChildRef = new WeakReference<>(topChild);
                            state.lastWatchedPaneTopVis = topVis;
                            state.tsbLayoutDirty = true;
                        }
                    }

                    if (state.tsbLayoutDirty) {
                        state.tsbLayoutDirty = false;
                        if (applyTransparentStatusBarInternal(act, dec, state)) {
                            frameMutated = true;
                        }
                    }

                    if (frameMutated && state.tsbConsecutivePreDrawSkips < MAX_CONSECUTIVE_PREDRAW_SKIPS) {
                        state.tsbConsecutivePreDrawSkips++;
                        return false;
                    }
                    state.tsbConsecutivePreDrawSkips = 0;
                } catch (Exception ex) {
                    state.tsbConsecutivePreDrawSkips = 0;
                    Logger.printDebug(() -> "YouTube TSB preDraw check error: " + ex.getMessage());
                }
                return true;
            }
        };

        ViewTreeObserver vto = decor.getViewTreeObserver();
        if (vto != null && vto.isAlive()) {
            vto.addOnGlobalLayoutListener(state.tsbGlobalLayoutListener);
            vto.addOnPreDrawListener(state.tsbPreDrawListener);
        }
    }

    static void detachPreDrawGuard(View decor, YouTubeFullscreenFilter.ActivityState state) {
        if (state == null) {
            return;
        }
        try {
            if (decor != null) {
                if (state.tsbDeferredSyncRunnable != null) {
                    decor.removeCallbacks(state.tsbDeferredSyncRunnable);
                }
                ViewTreeObserver vto = decor.getViewTreeObserver();
                if (vto != null && vto.isAlive()) {
                    if (state.tsbPreDrawListener != null) {
                        vto.removeOnPreDrawListener(state.tsbPreDrawListener);
                    }
                    if (state.tsbGlobalLayoutListener != null) {
                        vto.removeOnGlobalLayoutListener(state.tsbGlobalLayoutListener);
                    }
                }
                hookedDecorViews.remove(decor);
            }
            state.tsbPreDrawListener = null;
            state.tsbGlobalLayoutListener = null;
            state.tsbDeferredSyncRunnable = null;
            state.tsbConsecutivePreDrawSkips = 0;
        } catch (Exception ex) {
            Logger.printDebug(() -> "detachPreDrawGuard failed: " + ex.getMessage());
        }
    }

    private static void scheduleDeferredTsbSync(
            Activity activity,
            View decor,
            YouTubeFullscreenFilter.ActivityState state
    ) {
        if (decor == null || state == null || !isActive()) {
            return;
        }
        try {
            if (state.tsbDeferredSyncRunnable != null) {
                decor.removeCallbacks(state.tsbDeferredSyncRunnable);
            }
            WeakReference<Activity> actRef = new WeakReference<>(activity);
            WeakReference<View> decRef = new WeakReference<>(decor);
            state.tsbDeferredSyncRunnable = () -> {
                state.tsbDeferredSyncRunnable = null;
                Activity act = actRef.get();
                View dec = decRef.get();
                if (act == null || dec == null || act.isFinishing() || act.isDestroyed() || !isActive()) {
                    return;
                }
                state.tsbLayoutDirty = true;
                dec.invalidate();
            };
            decor.postDelayed(state.tsbDeferredSyncRunnable, DEFERRED_ANIM_SETTLE_MS);
        } catch (Exception ex) {
            Logger.printDebug(() -> "scheduleDeferredTsbSync failed: " + ex.getMessage());
        }
    }

    static void applyTransparentStatusBar(
            Activity activity,
            View decor,
            YouTubeFullscreenFilter.ActivityState state
    ) {
        applyTransparentStatusBarInternal(activity, decor, state);
    }

    private static boolean applyTransparentStatusBarInternal(
            Activity activity,
            View decor,
            YouTubeFullscreenFilter.ActivityState state
    ) {
        if (!isActive() || activity == null || decor == null
                || YouTubeFullscreenFilter.isFloatingOrSplitMode(activity)) {
            return false;
        }
        trackedDecorViewRef = new WeakReference<>(decor);
        configureTransparentStatusBarWindow(activity);
        ensurePreDrawGuardInstalled(activity, decor, state);

        View content = null;
        try {
            Window window = activity.getWindow();
            content = window != null ? window.findViewById(android.R.id.content) : null;
            YouTubeScrollToolbarHelper.ensurePaneContainerHooked(activity, content != null ? content : decor, state);
            watchActivePaneChildren(activity, content != null ? content : decor, state);
        } catch (Exception ex) {
            Logger.printDebug(() -> "applyTransparentStatusBar hook pane failed: " + ex.getMessage());
        }

        int screenW = decor.getWidth();
        int screenH = decor.getHeight();
        if ((screenW <= 0 || screenH <= 0) && activity.getResources() != null) {
            screenW = activity.getResources().getDisplayMetrics().widthPixels;
            screenH = activity.getResources().getDisplayMetrics().heightPixels;
        }
        int sbHeight = resolveLiveStatusBarHeightPx(activity, decor);
        if (screenW <= 0 || screenH <= 0 || sbHeight <= 0) {
            return false;
        }

        boolean mutated = false;
        boolean needsDeferredRecheck = false;
        try {
            if (YouTubeAddonSettings.TSB_SUPPRESS_SCRIMS.get()) {
                suppressDecorStatusBarOverlaysForTransparent(activity, decor, content, sbHeight, state);
            }
            if (clearRootContentTopInsetsForTransparent(decor, content, sbHeight)) {
                mutated = true;
            }
            int[] decorLoc = new int[2];
            decor.getLocationOnScreen(decorLoc);
            int decorTop = decorLoc[1];

            List<View> topBarCandidates = new ArrayList<>(6);
            List<EditText> searchEditTexts = new ArrayList<>(2);
            if (clearStatusBarScrimsInTree(
                    decor,
                    decor,
                    screenW,
                    screenH,
                    decorTop,
                    sbHeight,
                    state,
                    false,
                    0,
                    new int[2],
                    topBarCandidates,
                    searchEditTexts
            )) {
                mutated = true;
            }

            int extraTopPx = getExtraTopPaddingPx(decor);
            int desiredTop = sbHeight + extraTopPx;

            boolean handledSearch = false;
            if (YouTubeAddonSettings.TSB_SEARCH_SAFE_PADDING.get() && !searchEditTexts.isEmpty()) {
                for (int i = 0; i < searchEditTexts.size(); i++) {
                    EditText edit = searchEditTexts.get(i);
                    if (edit != null && edit.isShown()) {
                        handledSearch = true;
                        int res = enforceSearchBarInvariant(edit, decor, screenW, decorTop, sbHeight, desiredTop);
                        if (res == INVARIANT_MUTATED) {
                            mutated = true;
                        } else if (res == INVARIANT_DEFER) {
                            needsDeferredRecheck = true;
                        }
                    }
                }
            }

            for (int i = 0; i < topBarCandidates.size(); i++) {
                View topBar = topBarCandidates.get(i);
                if (topBar == null || !topBar.isShown()) {
                    continue;
                }
                if (handledSearch && containsVisibleSearchEditTextShallow(topBar, 0)) {
                    continue;
                }
                int res = enforceTopBarInvariant(topBar, decor, screenW, decorTop, sbHeight, desiredTop, state);
                if (res == INVARIANT_MUTATED) {
                    mutated = true;
                } else if (res == INVARIANT_DEFER) {
                    needsDeferredRecheck = true;
                }
            }

            if (needsDeferredRecheck) {
                scheduleDeferredTsbSync(activity, decor, state);
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "applyTransparentStatusBar pass failed: " + ex.getMessage());
        }
        return mutated;
    }

    static void detachWatchedPaneChildren(YouTubeFullscreenFilter.ActivityState state) {
        if (state == null || state.watchedPaneChildren.isEmpty()) {
            return;
        }
        try {
            ArrayList<View> views = new ArrayList<>(state.watchedPaneChildren.keySet());
            for (int i = 0; i < views.size(); i++) {
                View v = views.get(i);
                View.OnAttachStateChangeListener l = state.watchedPaneChildren.get(v);
                if (v != null && l != null) {
                    v.removeOnAttachStateChangeListener(l);
                }
            }
            state.watchedPaneChildren.clear();
        } catch (Exception ex) {
            Logger.printDebug(() -> "detachWatchedPaneChildren failed: " + ex.getMessage());
        }
    }

    static void detachSysStatusBgListener(YouTubeFullscreenFilter.ActivityState state) {
        if (state == null) {
            return;
        }
        try {
            View sysBg = state.watchedSysStatusBgRef.get();
            if (sysBg != null && state.statusBarBgLayoutListener != null) {
                sysBg.removeOnLayoutChangeListener(state.statusBarBgLayoutListener);
            }
            state.watchedSysStatusBgRef = new WeakReference<>(null);
        } catch (Exception ex) {
            Logger.printDebug(() -> "detachSysStatusBgListener failed: " + ex.getMessage());
        }
    }

    private static View findTopVisibleChild(ViewGroup vg) {
        for (int i = vg.getChildCount() - 1; i >= 0; i--) {
            View c = vg.getChildAt(i);
            if (c != null && c.getVisibility() == View.VISIBLE) {
                return c;
            }
        }
        return null;
    }

    private static void watchActivePaneChildren(
            Activity activity,
            View searchRoot,
            YouTubeFullscreenFilter.ActivityState state
    ) {
        if (state == null || searchRoot == null) {
            return;
        }
        View pane = state.cachedPaneContainerRef.get();
        if (pane == null && YouTubeFullscreenFilter.paneFragmentContainerId != 0) {
            pane = searchRoot.findViewById(YouTubeFullscreenFilter.paneFragmentContainerId);
        }
        if (!(pane instanceof ViewGroup)) {
            return;
        }
        ViewGroup paneVg = (ViewGroup) pane;
        int count = paneVg.getChildCount();
        state.lastWatchedPaneChildCount = count;
        View topChild = findTopVisibleChild(paneVg);
        state.lastWatchedPaneTopChildRef = new WeakReference<>(topChild);
        state.lastWatchedPaneTopVis = topChild != null ? topChild.getVisibility() : -1;

        for (int i = 0; i < count; i++) {
            View child = paneVg.getChildAt(i);
            if (child == null || state.watchedPaneChildren.containsKey(child)) {
                continue;
            }
            View.OnAttachStateChangeListener listener = new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    if (isActive()) {
                        state.tsbLayoutDirty = true;
                        YouTubeFullscreenFilter.scheduleTabSync();
                    }
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    state.watchedPaneChildren.remove(v);
                    if (isActive()) {
                        state.tsbLayoutDirty = true;
                        YouTubeFullscreenFilter.scheduleTabSync();
                    }
                }
            };
            child.addOnAttachStateChangeListener(listener);
            state.watchedPaneChildren.put(child, listener);
        }
    }

    private static void suppressDecorStatusBarOverlaysForTransparent(
            Activity activity,
            View decor,
            View content,
            int sbHeight,
            YouTubeFullscreenFilter.ActivityState state
    ) {
        View sysStatusBg = decor.findViewById(android.R.id.statusBarBackground);
        if (sysStatusBg != null) {
            silenceStatusBarScrimView(sysStatusBg);
            suppressedTopScrims.add(sysStatusBg);
            if (state != null && state.watchedSysStatusBgRef.get() != sysStatusBg) {
                detachSysStatusBgListener(state);
                WeakReference<Activity> actRef = new WeakReference<>(activity);
                state.statusBarBgLayoutListener = (v, l, t, r, b, ol, ot, or, ob) -> {
                    if (!isActive() || !YouTubeAddonSettings.TSB_SUPPRESS_SCRIMS.get()) {
                        return;
                    }
                    silenceStatusBarScrimView(v);
                    Activity act = actRef.get();
                    if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                        configureTransparentStatusBarWindow(act);
                    }
                };
                sysStatusBg.addOnLayoutChangeListener(state.statusBarBgLayoutListener);
                state.watchedSysStatusBgRef = new WeakReference<>(sysStatusBg);
            }
        }

        if (!(decor instanceof ViewGroup)) {
            return;
        }
        ViewGroup dvg = (ViewGroup) decor;
        int maxGuardH = sbHeight + YouTubeFullscreenFilter.dpToPx(activity.getResources(), 28);
        int topTol = YouTubeFullscreenFilter.dpToPx(activity.getResources(), 8);
        for (int i = 0; i < dvg.getChildCount(); i++) {
            View child = dvg.getChildAt(i);
            if (child == null) {
                continue;
            }
            int id = child.getId();
            if (id == android.R.id.navigationBarBackground) {
                continue;
            }
            if (id == android.R.id.statusBarBackground) {
                silenceStatusBarScrimView(child);
                suppressedTopScrims.add(child);
                continue;
            }
            if (child == content || (content != null && isDescendantOf(content, child))) {
                continue;
            }
            int h = child.getHeight();
            if (h > 0 && h <= maxGuardH && child.getTop() <= topTol) {
                silenceStatusBarScrimView(child);
                suppressedTopScrims.add(child);
            }
        }
    }

    private static boolean clearRootContentTopInsetsForTransparent(View decor, View content, int sbHeight) {
        boolean changed = false;
        int maxTol = getMaxStatusBarTolerance(decor, sbHeight);
        if (content != null) {
            View cur = content;
            int hops = 0;
            while (cur != null && cur != decor && hops < 6) {
                ensureZeroTopInsetsGuard(cur);
                if (clearTopPaddingOrMarginIfStatusBarSized(cur, maxTol)) {
                    changed = true;
                }
                unclipContainer(cur);
                ViewParent p = cur.getParent();
                cur = p instanceof View ? (View) p : null;
                hops++;
            }
        }
        ensureZeroTopInsetsGuard(decor);
        if (clearTopPaddingOrMarginIfStatusBarSized(decor, maxTol)) {
            changed = true;
        }
        return changed;
    }

    private static void ensureZeroTopInsetsGuard(View v) {
        if (v == null) {
            return;
        }
        forceStripTopInsetViews.add(v);
        if (!wrappedInsetViews.contains(v) && !isProtectedPlayerOrNavView(v)) {
            wrappedInsetViews.add(v);
            try {
                v.setOnApplyWindowInsetsListener(ZeroTopPassThroughListener.INSTANCE);
            } catch (Exception ex) {
                Logger.printDebug(() -> "ensureZeroTopInsetsGuard failed: " + ex.getMessage());
            }
        }
    }

    private static boolean clearTopPaddingOrMarginIfStatusBarSized(View v, int maxTol) {
        if (v == null) {
            return false;
        }
        boolean changed = false;
        try {
            int padTop = v.getPaddingTop();
            if (padTop > 0 && padTop <= maxTol) {
                v.setFitsSystemWindows(false);
                v.setPadding(v.getPaddingLeft(), 0, v.getPaddingRight(), v.getPaddingBottom());
                changed = true;
            }
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                if (mlp.topMargin > 0 && mlp.topMargin <= maxTol) {
                    mlp.topMargin = 0;
                    v.setLayoutParams(mlp);
                    changed = true;
                }
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "clearTopPaddingOrMarginIfStatusBarSized failed: " + ex.getMessage());
        }
        return changed;
    }

    private static boolean zeroTopPadding(View v) {
        if (v == null || v.getPaddingTop() == 0) {
            return false;
        }
        try {
            v.setFitsSystemWindows(false);
            v.setPadding(v.getPaddingLeft(), 0, v.getPaddingRight(), v.getPaddingBottom());
            return true;
        } catch (Exception ex) {
            Logger.printDebug(() -> "zeroTopPadding failed: " + ex.getMessage());
            return false;
        }
    }

    private static boolean zeroTopMargin(View v) {
        if (v == null) {
            return false;
        }
        try {
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                if (mlp.topMargin != 0) {
                    mlp.topMargin = 0;
                    v.setLayoutParams(mlp);
                    return true;
                }
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "zeroTopMargin failed: " + ex.getMessage());
        }
        return false;
    }

    private static int readTopMargin(View v) {
        if (v == null) {
            return 0;
        }
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        return (lp instanceof ViewGroup.MarginLayoutParams) ? ((ViewGroup.MarginLayoutParams) lp).topMargin : 0;
    }

    private static void unclipContainer(View v) {
        if (v == null) {
            return;
        }
        try {
            Rect clip = v.getClipBounds();
            if (clip != null && clip.top > 0) {
                v.setClipBounds(null);
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                if (vg.getClipToPadding()) {
                    vg.setClipToPadding(false);
                }
                if (!isSubclassNamed(vg.getClass(), "ViewPager") && vg.getClipChildren()) {
                    vg.setClipChildren(false);
                }
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "unclipContainer failed: " + ex.getMessage());
        }
    }

    private static boolean isDescendantOf(View child, View potentialAncestor) {
        if (child == null || potentialAncestor == null) {
            return false;
        }
        ViewParent p = child.getParent();
        while (p instanceof View) {
            if (p == potentialAncestor) {
                return true;
            }
            p = p.getParent();
        }
        return false;
    }

    private static boolean isSystemChromeAboveContent(View v) {
        View decor = trackedDecorViewRef.get();
        if (decor == null || v == null) {
            return false;
        }
        if (v == decor) {
            return true;
        }
        View content = decor.findViewById(android.R.id.content);
        return content != null && isDescendantOf(content, v);
    }

    private static boolean isAboveWatchWhile(View v) {
        if (v == null) {
            return false;
        }
        if (v.getId() == android.R.id.content) {
            return true;
        }
        String name = getViewEntryNameLower(v);
        return name.contains("accessibility_layer")
                || name.contains("main_layout_wrapper")
                || name.contains("watch_while_layout_wrapper");
    }

    private static boolean hasAncestorTopInsetBelowWatchWhile(View v, int statusBarH) {
        int minSb = getMinStatusBarPx(v, statusBarH);
        View decor = trackedDecorViewRef.get();
        ViewParent p = v.getParent();
        int hops = 0;
        while (p instanceof View && hops < 16) {
            View anc = (View) p;
            if (anc == decor || anc.getId() == android.R.id.content) {
                break;
            }
            String name = getViewEntryNameLower(anc);
            if (name.contains("watch_while") || name.contains("next_gen_watch_container")
                    || anc.getId() == YouTubeFullscreenFilter.paneFragmentContainerId) {
                break;
            }
            if (anc.getPaddingTop() >= minSb || readTopMargin(anc) >= minSb) {
                return true;
            }
            p = anc.getParent();
            hops++;
        }
        return false;
    }

    private static int resolveLiveStatusBarHeightPx(Activity activity, View decor) {
        if (decor != null && Build.VERSION.SDK_INT >= 30) {
            try {
                WindowInsets insets = decor.getRootWindowInsets();
                if (insets != null) {
                    int sb = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
                    int dc = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
                    int top = Math.max(sb, dc);
                    if (top > 0) {
                        YouTubeFullscreenFilter.cachedStatusBarHeightPx = top;
                        return top;
                    }
                }
            } catch (Exception ex) {
                Logger.printDebug(() -> "resolveLiveStatusBarHeightPx failed: " + ex.getMessage());
            }
        }
        int cached = YouTubeFullscreenFilter.cachedStatusBarHeightPx;
        if (cached > 0) {
            return cached;
        }
        return YouTubeFullscreenFilter.readStatusBarHeightPx(activity != null ? activity.getResources() : null);
    }

    private static void silenceStatusBarScrimView(View view) {
        if (view == null) {
            return;
        }
        try {
            Drawable bg = view.getBackground();
            if (bg != null && (!(bg instanceof ColorDrawable) || ((ColorDrawable) bg).getColor() != Color.TRANSPARENT)) {
                view.setBackgroundColor(Color.TRANSPARENT);
                view.setBackground(null);
            }
            if (view.getAlpha() != 0f) {
                view.setAlpha(0f);
            }
            if (view.getScaleY() != 0f) {
                view.setScaleY(0f);
            }
            if (view.getVisibility() != View.INVISIBLE) {
                view.setVisibility(View.INVISIBLE);
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "silenceStatusBarScrimView failed: " + ex.getMessage());
        }
    }

    /**
     * Returns {@code true} only for neutral flat black/dark-gray/white surface colors
     * (e.g. {@code #000000}, {@code #0F0F0F}, {@code #212121}, {@code #FFFFFF}).
     * Colored tints extracted from playlists or ambient gradients (e.g. burnt-orange, navy blue,
     * teal, purple) have chroma {@code max - min > 18} and return {@code false}.
     */
    private static boolean isNeutralSurfaceColor(int color) {
        if (Color.alpha(color) == 0) {
            return false;
        }
        int r = Color.red(color);
        int g = Color.green(color);
        int b = Color.blue(color);
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        return (max - min) <= 18 && (max <= 44 || min >= 230);
    }

    @Nullable
    private static Integer readMaterialShapeFillColor(Drawable bg) {
        Class<?> cls = bg.getClass();
        Method getter;
        synchronized (SHAPE_FILL_COLOR_CACHE) {
            getter = SHAPE_FILL_COLOR_CACHE.get(cls);
        }
        if (getter == null) {
            Method found = findPublicMethodNoArgs(cls, "getFillColor");
            synchronized (SHAPE_FILL_COLOR_CACHE) {
                SHAPE_FILL_COLOR_CACHE.put(cls, found != null ? found : NO_FILL_METHOD);
            }
            getter = found != null ? found : NO_FILL_METHOD;
        }
        if (getter == NO_FILL_METHOD) {
            return null;
        }
        try {
            Object res = getter.invoke(bg);
            if (res instanceof ColorStateList) {
                return ((ColorStateList) res).getDefaultColor();
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "readMaterialShapeFillColor failed: " + ex.getMessage());
        }
        return null;
    }

    @Nullable
    private static Method findPublicMethodNoArgs(Class<?> cls, String name) {
        try {
            Method m = cls.getMethod(name);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ex) {
            return null;
        } catch (Exception ex) {
            Logger.printDebug(() -> "findPublicMethodNoArgs(" + name + ") failed: " + ex.getMessage());
            return null;
        }
    }

    /**
     * Returns {@code true} only for flat neutral black/dark-gray/white surface backgrounds
     * (never for gradients, layer drawables, bitmaps, or colored playlist/ambient tints).
     */
    private static boolean isFlatNeutralSurfaceDrawable(@Nullable Drawable bg, View view, int statusBarH) {
        if (bg == null) {
            return false;
        }
        if (bg instanceof ColorDrawable) {
            return isNeutralSurfaceColor(((ColorDrawable) bg).getColor());
        }
        if (bg instanceof GradientDrawable || bg instanceof LayerDrawable) {
            return false;
        }
        String clsName = bg.getClass().getName();
        if (clsName.contains("MaterialShapeDrawable")) {
            Integer fillColor = readMaterialShapeFillColor(bg);
            if (fillColor != null) {
                return isNeutralSurfaceColor(fillColor);
            }
            int maxToolbarH = (statusBarH > 0 ? statusBarH : 0)
                    + YouTubeFullscreenFilter.dpToPx(view != null ? view.getResources() : null, 120);
            return view == null || !view.isLaidOut() || view.getHeight() <= maxToolbarH;
        }
        return false;
    }

    /**
     * Returns {@code true} if {@code v} carries a non-transparent colored tint or gradient background
     * (e.g. a Playlist's burnt-orange/blue/purple ambient header).
     */
    private static boolean hasColoredOrGradientBackground(@Nullable View v, int statusBarH) {
        if (v == null) {
            return false;
        }
        Drawable bg = v.getBackground();
        if (bg == null) {
            return false;
        }
        if (bg instanceof ColorDrawable) {
            int c = ((ColorDrawable) bg).getColor();
            return Color.alpha(c) > 0 && !isNeutralSurfaceColor(c);
        }
        return !isFlatNeutralSurfaceDrawable(bg, v, statusBarH);
    }

    /**
     * Detects YouTube's tall multi-section hero headers (such as the You tab with Accounts pill,
     * circular profile avatar, View channel / Get Premium buttons, or tall Playlist hero headers).
     */
    private static boolean isTallHeroHeader(@Nullable View v, int statusBarH) {
        if (v == null) {
            return false;
        }
        int sb = statusBarH > 0 ? statusBarH : Math.max(0, YouTubeFullscreenFilter.cachedStatusBarHeightPx);
        int heroThreshold = sb + YouTubeFullscreenFilter.dpToPx(v.getResources(), 140);
        if (v.isLaidOut() && v.getHeight() > heroThreshold) {
            return true;
        }
        if (v instanceof ViewGroup && YouTubeScrollToolbarHelper.isAppBarLayoutClass(v)) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View ch = vg.getChildAt(i);
                if (ch != null && ch.getVisibility() == View.VISIBLE
                        && ch.isLaidOut() && ch.getHeight() > heroThreshold) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void clearTopBarOpaqueBackground(View view, int statusBarH) {
        if (view == null) {
            return;
        }
        try {
            Drawable bg = view.getBackground();
            if (isFlatNeutralSurfaceDrawable(bg, view, statusBarH)) {
                view.setBackgroundColor(Color.TRANSPARENT);
            }
            if (view.getForeground() != null
                    && isFlatNeutralSurfaceDrawable(view.getForeground(), view, statusBarH)) {
                view.setForeground(null);
            }
            if (view.getElevation() > 0f) {
                view.setElevation(0f);
            }
            if (view.getStateListAnimator() != null) {
                view.setStateListAnimator(null);
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "clearTopBarOpaqueBackground failed: " + ex.getMessage());
        }
    }

    /**
     * Clears flat neutral black/dark-gray/white surface backgrounds on full-width container
     * wrappers inside an AppBarLayout / CollapsingToolbarLayout (depth 0..2), allowing full-screen
     * ambient gradients (such as the You tab's diagonal navy gradient) to shine seamlessly behind
     * the header while NEVER touching pill buttons, chips, avatars, or colored/gradient drawables.
     */
    private static void clearNeutralSurfaceBackgroundsInSubtree(
            View node,
            int screenWidth,
            int statusBarH,
            int depth
    ) {
        if (node == null || depth > 4 || node.getVisibility() != View.VISIBLE) {
            return;
        }
        if (node instanceof TextView || node instanceof ImageView
                || node instanceof Button || node instanceof EditText) {
            return;
        }
        String name = getViewEntryNameLower(node);
        if (name.contains("chip") || name.contains("search_box") || name.contains("pill")
                || name.contains("button")) {
            return;
        }
        if (depth == 0 || node.getWidth() >= (int) (screenWidth * 0.80f)) {
            Drawable bg = node.getBackground();
            if (isFlatNeutralSurfaceDrawable(bg, node, statusBarH)) {
                node.setBackgroundColor(Color.TRANSPARENT);
                clearedTopBarViews.add(node);
            }
            if (node.getForeground() != null
                    && isFlatNeutralSurfaceDrawable(node.getForeground(), node, statusBarH)) {
                node.setForeground(null);
            }
        }
        if (node instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) node;
            for (int i = 0; i < vg.getChildCount(); i++) {
                clearNeutralSurfaceBackgroundsInSubtree(vg.getChildAt(i), screenWidth, statusBarH, depth + 1);
            }
        }
    }

    private static boolean mirrorColoredBackgroundToAppBar(ViewGroup appBar, View source) {
        if (appBar == null || source == null) {
            return false;
        }
        try {
            Drawable srcBg = source.getBackground();
            if (srcBg == null) {
                return false;
            }
            if (srcBg instanceof ColorDrawable) {
                int c = ((ColorDrawable) srcBg).getColor();
                Drawable cur = appBar.getBackground();
                if (!(cur instanceof ColorDrawable) || ((ColorDrawable) cur).getColor() != c) {
                    appBar.setBackgroundColor(c);
                    mirroredAppBarBgs.add(appBar);
                    return true;
                }
                mirroredAppBarBgs.add(appBar);
                return false;
            }
            Drawable.ConstantState cs = srcBg.getConstantState();
            if (cs != null) {
                Drawable clone = cs.newDrawable(appBar.getResources());
                if (clone != null) {
                    appBar.setBackground(clone.mutate());
                    mirroredAppBarBgs.add(appBar);
                    return true;
                }
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "mirrorColoredBackgroundToAppBar failed: " + ex.getMessage());
        }
        return false;
    }

    private static boolean clearMirroredAppBarBackgroundIfAny(ViewGroup appBar) {
        if (appBar == null || !mirroredAppBarBgs.remove(appBar)) {
            return false;
        }
        try {
            appBar.setBackgroundColor(Color.TRANSPARENT);
            return true;
        } catch (Exception ex) {
            Logger.printDebug(() -> "clearMirroredAppBarBackgroundIfAny failed: " + ex.getMessage());
            return false;
        }
    }

    private static String getViewEntryNameLower(View view) {
        if (view == null) {
            return "";
        }
        int id = view.getId();
        if (id == View.NO_ID || id == 0) {
            return "";
        }
        String cached = entryNameCache.get(id);
        if (cached != null) {
            return cached;
        }
        String result = "";
        try {
            Resources res = view.getResources();
            if (res != null) {
                String name = res.getResourceEntryName(id);
                if (name != null) {
                    result = name.toLowerCase(Locale.US);
                }
            }
        } catch (Resources.NotFoundException ex) {
            result = "";
        } catch (Exception ex) {
            Logger.printDebug(() -> "getViewEntryNameLower failed: " + ex.getMessage());
        }
        if (entryNameCache.size() < MAX_ENTRY_NAME_CACHE) {
            entryNameCache.put(id, result);
        }
        return result;
    }

    private static boolean isProtectedPlayerOrNavView(View v) {
        if (v == null) {
            return false;
        }
        String name = getViewEntryNameLower(v);
        if (name.contains("pivot_bar") || name.contains("navigation_rail")
                || name.contains("bottom_bar") || name.contains("player_overlays")
                || name.contains("player_fragment") || name.contains("watch_player")
                || name.contains("next_gen_watch_player")) {
            return true;
        }
        String cls = v.getClass().getName();
        return cls.contains("PivotBar") || cls.contains("NavigationRail");
    }

    private static boolean isProtectedPlayerOrNavSubtree(View v) {
        View cur = v;
        int hops = 0;
        while (cur != null && hops < 8) {
            if (isProtectedPlayerOrNavView(cur)) {
                return true;
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
            hops++;
        }
        return false;
    }

    private static boolean isStandaloneTopBarOrSearchContainer(View v, String resNameLower) {
        if (YouTubeScrollToolbarHelper.isAppBarLayoutClass(v)) {
            return false;
        }
        if (isSubclassNamed(v.getClass(), "Toolbar") || isSubclassNamed(v.getClass(), "ActionBarContainer")) {
            return true;
        }
        return resNameLower.contains("search_bar")
                || resNameLower.contains("search_box_container")
                || resNameLower.contains("search_header")
                || resNameLower.contains("toolbar_container")
                || resNameLower.equals("action_bar_container");
    }

    private static boolean isKnownStatusBarSpacerView(View view, String resNameLower) {
        int id = view.getId();
        if (id != View.NO_ID && id != 0) {
            int[] ids = YouTubeFullscreenFilter.statusBarSpacerIds;
            for (int i = 0; i < ids.length; i++) {
                if (ids[i] == id) {
                    return true;
                }
            }
        }
        return resNameLower.contains("status_bar")
                || resNameLower.contains("statusbar")
                || resNameLower.contains("reel_top_scrim")
                || resNameLower.contains("top_scrim");
    }

    private static boolean isSubclassNamed(Class<?> cls, String needle) {
        Class<?> c = cls;
        for (int depth = 0; depth < 6 && c != null && c != ViewGroup.class && c != View.class && c != Object.class; depth++) {
            if (c.getName().contains(needle)) {
                return true;
            }
            c = c.getSuperclass();
        }
        return false;
    }

    private static boolean isEdgeToEdgeScrollContainer(ViewGroup vg) {
        Class<?> cls = vg.getClass();
        for (int depth = 0; depth < 6 && cls != null && cls != ViewGroup.class && cls != Object.class; depth++) {
            String name = cls.getName();
            if (name.contains("RecyclerView")
                    || name.contains("NestedScrollView")
                    || name.contains("SwipeRefreshLayout")
                    || name.contains("ViewPager")) {
                return true;
            }
            cls = cls.getSuperclass();
        }
        return false;
    }

    private static boolean isReelOrShortsView(View v, String resNameLower) {
        if (resNameLower.contains("reel") || resNameLower.contains("shorts")) {
            return true;
        }
        String clsName = v.getClass().getName().toLowerCase(Locale.US);
        return clsName.contains("reel") || clsName.contains("shorts");
    }

    private static boolean isPortraitNormalPlayerContainer(View v, String resNameLower, int screenHeight) {
        if (YouTubeFullscreenFilter.removeTopBlackBarEnabled
                && YouTubeAddonSettings.FULLSCREEN_BLACK_BAR_ENABLED.get()) {
            return false;
        }
        if (resNameLower.contains("reel") || resNameLower.contains("shorts")) {
            return false;
        }
        if (resNameLower.contains("player_fragment")
                || resNameLower.contains("watch_player")
                || resNameLower.contains("player_view")
                || resNameLower.contains("next_gen_watch_player")) {
            int h = v.getHeight();
            return h > 0 && h < (int) (screenHeight * 0.65f);
        }
        return false;
    }

    private static boolean isPureStatusBarSpacer(View v, int statusBarH) {
        if (v == null || v.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (isSubclassNamed(v.getClass(), "Toolbar")
                || isSubclassNamed(v.getClass(), "CollapsingToolbarLayout")) {
            return false;
        }
        if (v instanceof TextView || v instanceof ImageView || v instanceof EditText
                || v instanceof Button || v instanceof ProgressBar) {
            return false;
        }
        if (!v.isLaidOut() || v.getHeight() <= 0) {
            return false;
        }
        if (v instanceof ViewGroup && hasVisibleContentChild((ViewGroup) v, 0)) {
            return false;
        }
        int h = v.getHeight();
        int minSb = getMinStatusBarPx(v, statusBarH);
        int maxSb = statusBarH + YouTubeFullscreenFilter.dpToPx(v.getResources(), 20);
        return h >= minSb && h <= maxSb;
    }

    private static boolean collapseSpacer(View spacer) {
        if (spacer == null) {
            return false;
        }
        try {
            ViewGroup.LayoutParams lp = spacer.getLayoutParams();
            if (lp != null && lp.height != 0) {
                if (!collapsedSpacerHeights.containsKey(spacer)) {
                    collapsedSpacerHeights.put(spacer, lp.height);
                }
                lp.height = 0;
                spacer.setLayoutParams(lp);
                return true;
            }
            if (spacer.getVisibility() == View.VISIBLE) {
                spacer.setVisibility(View.GONE);
                return true;
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "collapseSpacer failed: " + ex.getMessage());
        }
        return false;
    }

    /**
     * Returns the first visible non-spacer child of {@code appBar}.
     * NEVER skips unmeasured (height == 0) children during cold start or tab transitions!
     */
    @Nullable
    private static View findFirstVisibleNonSpacerChild(ViewGroup appBar, int statusBarH) {
        int count = appBar.getChildCount();
        for (int i = 0; i < count; i++) {
            View ch = appBar.getChildAt(i);
            if (ch == null || ch.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (isPureStatusBarSpacer(ch, statusBarH)) {
                continue;
            }
            // Skip zero-height laid-out empty dividers (e.g. 1dp hairline) unless it's a Toolbar/CollapsingToolbar.
            if (ch.isLaidOut() && ch.getHeight() > 0
                    && ch.getHeight() <= YouTubeFullscreenFilter.dpToPx(ch.getResources(), 4)
                    && !isSubclassNamed(ch.getClass(), "Toolbar")
                    && !isSubclassNamed(ch.getClass(), "CollapsingToolbarLayout")) {
                continue;
            }
            return ch;
        }
        return null;
    }

    @Nullable
    private static View findToolbarInsideCollapsing(ViewGroup ctl, int depth) {
        if (ctl == null || depth > 3) {
            return null;
        }
        int count = ctl.getChildCount();
        for (int i = 0; i < count; i++) {
            View ch = ctl.getChildAt(i);
            if (ch == null || ch.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (isSubclassNamed(ch.getClass(), "Toolbar")) {
                return ch;
            }
            if (ch instanceof ViewGroup) {
                View inner = findToolbarInsideCollapsing((ViewGroup) ch, depth + 1);
                if (inner != null) {
                    return inner;
                }
            }
        }
        return null;
    }

    /**
     * Strips status-bar-sized internal {@code paddingTop} from a fixed-height {@code Toolbar} or
     * {@code CollapsingToolbarLayout} (and any inner {@code Toolbar} inside it) so YouTube's
     * logo and title text can never be squished when {@code lp.topMargin} already offsets the bar.
     */
    private static boolean stripInternalToolbarStatusBarPadding(View targetBar, int minSb, int maxSb) {
        if (targetBar == null) {
            return false;
        }
        boolean mutated = false;
        Class<?> cls = targetBar.getClass();
        boolean isToolbar = isSubclassNamed(cls, "Toolbar");
        boolean isCollapsing = isSubclassNamed(cls, "CollapsingToolbarLayout");
        if ((isToolbar || isCollapsing)
                && targetBar.getPaddingTop() >= minSb && targetBar.getPaddingTop() <= maxSb) {
            if (zeroTopPadding(targetBar)) {
                mutated = true;
            }
        }
        if (isCollapsing && targetBar instanceof ViewGroup) {
            View innerToolbar = findToolbarInsideCollapsing((ViewGroup) targetBar, 0);
            if (innerToolbar != null
                    && innerToolbar.getPaddingTop() >= minSb
                    && innerToolbar.getPaddingTop() <= maxSb) {
                if (zeroTopPadding(innerToolbar)) {
                    mutated = true;
                }
            }
        }
        return mutated;
    }

    /**
     * Resolves which direct child of {@code appBar} owns the status-bar offset.
     * Always returns the direct first visible non-spacer child (e.g. MainCollapsingToolbarLayout
     * or direct Toolbar). NEVER singles out an inner Toolbar inside a tall hero CollapsingToolbarLayout
     * (such as the You tab), because offsetting only the inner Toolbar shifts it onto sibling hero
     * content (e.g. the profile avatar)!
     */
    @Nullable
    private static View resolveAppBarOffsetTarget(ViewGroup appBar, int statusBarH) {
        return findFirstVisibleNonSpacerChild(appBar, statusBarH);
    }

    private static boolean applyAppBarFirstChildTopMargin(ViewGroup appBar, int desiredTopPx, int statusBarH) {
        View target = resolveAppBarOffsetTarget(appBar, statusBarH);
        if (target == null || isTallHeroHeader(appBar, statusBarH) || isTallHeroHeader(target, statusBarH)
                || (!isSubclassNamed(target.getClass(), "Toolbar")
                && hasColoredOrGradientBackground(target, statusBarH))) {
            return false;
        }
        boolean mutated = false;
        // If AppBarLayout switched its first visible child (e.g. Home -> Subscriptions), revert the previous child.
        WeakReference<View> prevRef = appBarManagedChild.get(appBar);
        View prev = prevRef != null ? prevRef.get() : null;
        if (prev != null && prev != target) {
            if (setIdempotentTopMargin(prev, 0)) {
                mutated = true;
            }
        }
        appBarManagedChild.put(appBar, new WeakReference<>(target));
        if (applyTopBarOffset(target, desiredTopPx)) {
            mutated = true;
        }
        return mutated;
    }

    /**
     * Offsets a top bar cleanly via {@code lp.topMargin} (NEVER adding paddingTop inside Toolbar,
     * so Toolbar's fixed 56dp height, YouTube logo, and title typography can NEVER be squished!).
     */
    private static boolean applyTopBarOffset(View target, int desiredTopPx) {
        if (target == null || desiredTopPx < 0) {
            return false;
        }
        ViewGroup.LayoutParams lp = target.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            return setIdempotentTopMargin(target, desiredTopPx);
        }
        return setIdempotentTopPadding(target, desiredTopPx);
    }

    private static boolean setIdempotentTopMargin(View target, int neededPx) {
        if (target == null || neededPx < 0) {
            return false;
        }
        try {
            ViewGroup.LayoutParams lp = target.getLayoutParams();
            if (!(lp instanceof ViewGroup.MarginLayoutParams)) {
                return false;
            }
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            MarginRecord rec = marginRecords.get(target);
            if (rec == null) {
                if (neededPx == 0) {
                    return false;
                }
                int baseMargin = mlp.topMargin;
                int sbH = YouTubeFullscreenFilter.cachedStatusBarHeightPx;
                if (sbH > 0 && baseMargin >= (sbH * 3) / 4
                        && baseMargin <= sbH + YouTubeFullscreenFilter.dpToPx(target.getResources(), 16)) {
                    baseMargin = 0;
                }
                rec = new MarginRecord(baseMargin);
                marginRecords.put(target, rec);
            }
            int desiredMargin = rec.baseTopMargin + neededPx;
            boolean changed = false;
            if (mlp.topMargin != desiredMargin) {
                mlp.topMargin = desiredMargin;
                target.setLayoutParams(mlp);
                changed = true;
            }
            if (rec.appliedPx != neededPx) {
                rec.appliedPx = neededPx;
            }
            return changed;
        } catch (Exception ex) {
            Logger.printDebug(() -> "setIdempotentTopMargin failed: " + ex.getMessage());
            return false;
        }
    }

    /**
     * Used strictly for full-height scroll containers (RecyclerView/SwipeRefreshLayout) or rare
     * non-MarginLayoutParams views — NEVER for YouTube's Toolbar / MainCollapsingToolbarLayout.
     */
    private static boolean setIdempotentTopPadding(View target, int neededPx) {
        if (target == null || neededPx < 0) {
            return false;
        }
        try {
            PadRecord rec = padRecords.get(target);
            if (rec == null) {
                if (neededPx == 0) {
                    return false;
                }
                ViewGroup.LayoutParams lp = target.getLayoutParams();
                int baseH = lp != null ? lp.height : ViewGroup.LayoutParams.WRAP_CONTENT;
                boolean fixed = baseH > 0;
                int basePad = target.getPaddingTop();
                int sbH = YouTubeFullscreenFilter.cachedStatusBarHeightPx;
                if (sbH > 0 && basePad >= (sbH * 3) / 4
                        && basePad <= sbH + YouTubeFullscreenFilter.dpToPx(target.getResources(), 16)) {
                    basePad = 0;
                    if (fixed && baseH > sbH) {
                        baseH -= sbH;
                    }
                }
                rec = new PadRecord(basePad, baseH, fixed);
                padRecords.put(target, rec);
            }
            boolean changed = false;
            int desiredPad = rec.basePadTop + neededPx;
            if (target.getPaddingTop() != desiredPad) {
                target.setPadding(
                        target.getPaddingLeft(),
                        desiredPad,
                        target.getPaddingRight(),
                        target.getPaddingBottom()
                );
                changed = true;
            }
            if (rec.hadFixedHeight) {
                ViewGroup.LayoutParams lp = target.getLayoutParams();
                int desiredH = rec.baseLpHeight + neededPx;
                if (lp != null && lp.height != desiredH) {
                    lp.height = desiredH;
                    target.setLayoutParams(lp);
                    changed = true;
                }
            }
            if (rec.appliedPx != neededPx) {
                rec.appliedPx = neededPx;
            }
            return changed;
        } catch (Exception ex) {
            Logger.printDebug(() -> "setIdempotentTopPadding failed: " + ex.getMessage());
            return false;
        }
    }

    private static void nullDeclaredDrawableFields(View view, String classNeedle) {
        try {
            Class<?> c = view.getClass();
            for (int depth = 0; depth < 6 && c != null && c != ViewGroup.class && c != View.class && c != Object.class; depth++) {
                String clsName = c.getName();
                // Strictly target framework/AndroidX/Material classes — NEVER null Drawable fields
                // on YouTube's own subclasses (e.g. MainCollapsingToolbarLayout's ambient gradient)!
                boolean isMaterialOrAndroidX = clsName.startsWith("com.google.android.material.")
                        || clsName.startsWith("androidx.");
                if (isMaterialOrAndroidX && clsName.contains(classNeedle)) {
                    Field[] fields = c.getDeclaredFields();
                    for (int i = 0; i < fields.length; i++) {
                        Field f = fields[i];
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
                c = c.getSuperclass();
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "nullDeclaredDrawableFields failed: " + ex.getMessage());
        }
    }

    private static void invokeNoThrow(View target, String methodName, Class<?> paramType, Object arg) {
        try {
            Method m = findPublicMethod(target.getClass(), methodName, paramType);
            if (m != null) {
                m.invoke(target, arg);
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "invokeNoThrow(" + methodName + ") failed: " + ex.getMessage());
        }
    }

    private static void clearScrimsOnViewGroup(
            ViewGroup vg,
            boolean isCoordinator,
            boolean isAppBar,
            boolean isCollapsing,
            boolean isDrawer,
            boolean isScrimInsets,
            boolean isTallHero
    ) {
        Class<?> cls = vg.getClass();
        StatusBarScrimMethods methods = getCachedStatusBarScrimMethods(cls);
        if (methods != null) {
            try {
                if (methods.setStatusBarScrim != null) {
                    methods.setStatusBarScrim.invoke(vg, new Object[]{null});
                }
                if (methods.setStatusBarScrimColor != null) {
                    methods.setStatusBarScrimColor.invoke(vg, Color.TRANSPARENT);
                }
                if (methods.setStatusBarBackground != null) {
                    methods.setStatusBarBackground.invoke(vg, new Object[]{null});
                }
                if (methods.setStatusBarBackgroundColor != null) {
                    methods.setStatusBarBackgroundColor.invoke(vg, Color.TRANSPARENT);
                }
                if (methods.setStatusBarForeground != null) {
                    methods.setStatusBarForeground.invoke(vg, new Object[]{null});
                }
                if (methods.setStatusBarForegroundColor != null) {
                    methods.setStatusBarForegroundColor.invoke(vg, Color.TRANSPARENT);
                }
                if (methods.setInsetForeground != null) {
                    methods.setInsetForeground.invoke(vg, new Object[]{null});
                }
            } catch (Exception ex) {
                Logger.printDebug(() -> "StatusBarScrimMethods invoke failed: " + ex.getMessage());
            }
        }

        if (isCoordinator) {
            nullDeclaredDrawableFields(vg, "CoordinatorLayout");
        }
        if (isDrawer) {
            nullDeclaredDrawableFields(vg, "DrawerLayout");
        }
        if (isCollapsing && !isTallHero) {
            invokeNoThrow(vg, "setContentScrimColor", int.class, Color.TRANSPARENT);
            invokeNoThrow(vg, "setContentScrim", Drawable.class, null);
            nullDeclaredDrawableFields(vg, "CollapsingToolbarLayout");
        }
        if (isScrimInsets) {
            invokeNoThrow(vg, "setDrawTopInsetForeground", boolean.class, Boolean.FALSE);
            nullDeclaredDrawableFields(vg, "ScrimInsetsFrameLayout");
        }
        if (isAppBar) {
            invokeNoThrow(vg, "setLiftOnScroll", boolean.class, Boolean.FALSE);
            invokeNoThrow(vg, "setLifted", boolean.class, Boolean.FALSE);
            if (!isTallHero) {
                nullDeclaredDrawableFields(vg, "AppBarLayout");
            }
        }
    }

    private static View findTopBarDescendant(ViewGroup root, int depth) {
        if (root == null || depth > 2) {
            return null;
        }
        int count = root.getChildCount();
        for (int i = 0; i < count; i++) {
            View ch = root.getChildAt(i);
            if (ch == null || ch.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (YouTubeScrollToolbarHelper.isAppBarLayoutClass(ch) || isSubclassNamed(ch.getClass(), "Toolbar")) {
                return ch;
            }
            String name = getViewEntryNameLower(ch);
            if (name.contains("reel_player_header") || name.contains("reel_top_bar")
                    || name.equals("toolbar") || name.equals("action_bar")) {
                return ch;
            }
            if (ch instanceof ViewGroup && !isEdgeToEdgeScrollContainer((ViewGroup) ch)) {
                View found = findTopBarDescendant((ViewGroup) ch, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static ViewGroup findDirectFullHeightScroller(ViewGroup parent, int screenHeight) {
        int count = parent.getChildCount();
        for (int i = 0; i < count; i++) {
            View ch = parent.getChildAt(i);
            if (ch instanceof ViewGroup && ch.getVisibility() == View.VISIBLE
                    && ch.getHeight() >= (int) (screenHeight * 0.45f)
                    && isEdgeToEdgeScrollContainer((ViewGroup) ch)) {
                return (ViewGroup) ch;
            }
        }
        return null;
    }

    private static boolean hasVisibleContentChild(ViewGroup vg, int depth) {
        if (vg == null || depth > 5) {
            return false;
        }
        int count = vg.getChildCount();
        for (int i = 0; i < count; i++) {
            View ch = vg.getChildAt(i);
            if (ch == null || ch.getVisibility() != View.VISIBLE) {
                continue;
            }
            if (ch.getWidth() <= 0 || ch.getHeight() <= 0) {
                continue;
            }
            if (ch instanceof TextView || ch instanceof ImageView || ch instanceof EditText || ch instanceof Button) {
                return true;
            }
            if (ch instanceof ViewGroup && hasVisibleContentChild((ViewGroup) ch, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsVisibleSearchEditTextShallow(View view, int depth) {
        if (view == null || depth > 5 || view.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (view instanceof EditText && view.isShown()) {
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsVisibleSearchEditTextShallow(vg.getChildAt(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Nullable
    private static View findToolbarContentLeaf(View root, int screenW, int statusBarH, int depth) {
        if (root == null || depth > 6 || root.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (root instanceof TextView || root instanceof ImageView || root instanceof EditText || root instanceof Button) {
            int w = root.getWidth();
            int h = root.getHeight();
            if (w > 0 && h > 0 && w < Math.round(screenW * 0.92f)
                    && h <= statusBarH + YouTubeFullscreenFilter.dpToPx(root.getResources(), 72)) {
                return root;
            }
            return null;
        }
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            View best = null;
            int bestTop = Integer.MAX_VALUE;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View ch = vg.getChildAt(i);
                if (ch == null || ch.getVisibility() != View.VISIBLE) {
                    continue;
                }
                View leaf = findToolbarContentLeaf(ch, screenW, statusBarH, depth + 1);
                if (leaf != null) {
                    leaf.getLocationOnScreen(tmpLoc);
                    if (tmpLoc[1] < bestTop) {
                        bestTop = tmpLoc[1];
                        best = leaf;
                    }
                }
            }
            return best;
        }
        return null;
    }

    private static boolean hasActiveVerticalTranslation(View v, View decorView) {
        View cur = v;
        int hops = 0;
        while (cur != null && cur != decorView && hops < 12) {
            if (Math.abs(cur.getTranslationY()) > 1.5f) {
                return true;
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
            hops++;
        }
        return false;
    }

    // =========================================================================
    // Geometric Single-Inset Visual Invariants (Zero Squishing, Zero Stuck Bars, Zero 2x Gaps)
    // =========================================================================

    private static final int INVARIANT_CLEAN = 0;
    private static final int INVARIANT_MUTATED = 1;
    private static final int INVARIANT_DEFER = 2;

    private static int enforceTopBarInvariant(
            View topBar,
            View decorView,
            int screenW,
            int decorTop,
            int statusBarH,
            int desiredTop,
            YouTubeFullscreenFilter.ActivityState state
    ) {
        if (!topBar.isLaidOut() || topBar.getWidth() <= 0 || topBar.getHeight() <= 0) {
            return INVARIANT_DEFER;
        }
        if (hasActiveVerticalTranslation(topBar, decorView)) {
            // Re-check once tab-switch translationY animation finishes!
            return INVARIANT_DEFER;
        }

        topBar.getLocationOnScreen(tmpLoc);
        int barTop = tmpLoc[1] - decorTop;
        // Currently scrolled partially or fully off-screen by AppBarLayout -> NEVER interfere!
        if (barTop < -2) {
            return INVARIANT_CLEAN;
        }

        boolean mutated = false;
        int minSb = getMinStatusBarPx(topBar, statusBarH);
        int maxSb = getMaxStatusBarTolerance(topBar, statusBarH);
        ViewGroup appBar = null;
        View targetBar = topBar;
        boolean isTallHero = isTallHeroHeader(topBar, statusBarH);

        if (topBar instanceof ViewGroup && YouTubeScrollToolbarHelper.isAppBarLayoutClass(topBar)) {
            appBar = (ViewGroup) topBar;
            if (state != null) {
                state.trackedAppBarRef = new WeakReference<>(appBar);
            }
            View resolved = resolveAppBarOffsetTarget(appBar, statusBarH);
            if (resolved != null) {
                targetBar = resolved;
                if (isTallHeroHeader(targetBar, statusBarH)) {
                    isTallHero = true;
                }
                if (state != null) {
                    state.trackedAppBarFirstChildRef = new WeakReference<>(targetBar);
                    state.trackedAppBarHeroMode = isTallHero;
                }
                // Revert any old managed sibling if AppBarLayout switched its active top child.
                WeakReference<View> prevRef = appBarManagedChild.get(appBar);
                View prev = prevRef != null ? prevRef.get() : null;
                if (prev != null && prev != targetBar && setIdempotentTopMargin(prev, 0)) {
                    mutated = true;
                }
                appBarManagedChild.put(appBar, new WeakReference<>(targetBar));
            }
            if (isTallHero) {
                if (readTopMargin(appBar) > 0 && readTopMargin(appBar) <= maxSb && zeroTopMargin(appBar)) {
                    mutated = true;
                }
            } else if (clearTopPaddingOrMarginIfStatusBarSized(appBar, maxSb)) {
                mutated = true;
            }
        }

        if (targetBar == null || !targetBar.isLaidOut() || targetBar.getWidth() <= 0 || targetBar.getHeight() <= 0) {
            return mutated ? INVARIANT_MUTATED : INVARIANT_DEFER;
        }

        View innerTb = (targetBar instanceof ViewGroup && !isSubclassNamed(targetBar.getClass(), "Toolbar"))
                ? findToolbarInsideCollapsing((ViewGroup) targetBar, 0)
                : null;
        boolean appBarColored = appBar != null
                && !mirroredAppBarBgs.contains(appBar)
                && hasColoredOrGradientBackground(appBar, statusBarH);
        boolean targetColored = hasColoredOrGradientBackground(targetBar, statusBarH);
        boolean innerColored = innerTb != null && hasColoredOrGradientBackground(innerTb, statusBarH);
        boolean anyColored = appBarColored || targetColored || innerColored;

        if (state != null && appBar != null) {
            state.trackedAppBarColoredMode = anyColored;
        }

        // Tall hero header path (You tab OR tall Playlist hero header):
        // - Keep targetBar at topMargin = 0 and pull uncolored ancestors to y = 0 so the hero
        //   gradient (whether on a full-screen backdrop or on targetBar itself) stretches seamlessly
        //   from y = 0 behind the status bar!
        // - NEVER offset innerToolbar independently via topMargin (prevents Accounts pill / avatar collision).
        // - If the top content leaf would sit behind the status bar, apply unified idempotent paddingTop
        //   on targetBar so Toolbar AND hero content move down TOGETHER below the status bar!
        if (isTallHero) {
            if (appBar != null && !innerColored && clearMirroredAppBarBackgroundIfAny(appBar)) {
                mutated = true;
            }
            int pulledUpPx = 0;
            MarginRecord existingRec = marginRecords.get(targetBar);
            if (existingRec != null && existingRec.appliedPx > 0) {
                pulledUpPx += existingRec.appliedPx;
                if (setIdempotentTopMargin(targetBar, 0)) {
                    mutated = true;
                }
            } else {
                int nativeMargin = readTopMargin(targetBar);
                if (nativeMargin >= minSb && nativeMargin <= maxSb && zeroTopMargin(targetBar)) {
                    pulledUpPx += nativeMargin;
                    mutated = true;
                }
            }
            if (innerTb != null) {
                MarginRecord innerRec = marginRecords.get(innerTb);
                if (innerRec != null && innerRec.appliedPx > 0 && setIdempotentTopMargin(innerTb, 0)) {
                    mutated = true;
                }
            }
            targetBar.getLocationOnScreen(tmpLoc);
            int curTargetTop = tmpLoc[1] - decorTop - pulledUpPx;
            if (curTargetTop >= minSb) {
                int ancPulled = pullUncoloredAncestorsToZero(targetBar, decorView, statusBarH, minSb, maxSb);
                if (ancPulled > 0) {
                    pulledUpPx += ancPulled;
                    mutated = true;
                }
            }
            int targetBarTop = tmpLoc[1] - decorTop - pulledUpPx;
            int barContentTop = targetBarTop + targetBar.getPaddingTop();
            View contentAnchor = findToolbarContentLeaf(targetBar, screenW, statusBarH, 0);
            int leafTop = barContentTop;
            if (contentAnchor != null) {
                contentAnchor.getLocationOnScreen(tmpLoc);
                leafTop = tmpLoc[1] - decorTop - pulledUpPx;
            }
            int tol2dp = YouTubeFullscreenFilter.dpToPx(targetBar.getResources(), 2);
            int minCollide = desiredTop - tol2dp;
            if (leafTop < minCollide) {
                if (setIdempotentTopPadding(targetBar, desiredTop)) {
                    mutated = true;
                }
            }
            return mutated ? INVARIANT_MUTATED : INVARIANT_CLEAN;
        }

        // Colored / gradient standard-height header path (e.g. Playlist toolbar header):
        // Stretch the playlist color/gradient seamlessly to y = 0 behind the status bar while keeping
        // the Toolbar icons (<-, search, :) strictly at y = statusBarH (never behind the status bar!).
        if (targetColored && !isSubclassNamed(targetBar.getClass(), "Toolbar")) {
            if (appBar != null && clearMirroredAppBarBackgroundIfAny(appBar)) {
                mutated = true;
            }
            int pulledUpPx = 0;
            MarginRecord existingRec = marginRecords.get(targetBar);
            if (existingRec != null && existingRec.appliedPx > 0) {
                pulledUpPx += existingRec.appliedPx;
                if (setIdempotentTopMargin(targetBar, 0)) {
                    mutated = true;
                }
            } else {
                int nativeMargin = readTopMargin(targetBar);
                if (nativeMargin >= minSb && nativeMargin <= maxSb && zeroTopMargin(targetBar)) {
                    pulledUpPx += nativeMargin;
                    mutated = true;
                }
            }
            targetBar.getLocationOnScreen(tmpLoc);
            int curTargetTop = tmpLoc[1] - decorTop - pulledUpPx;
            if (curTargetTop >= minSb) {
                int ancPulled = pullUncoloredAncestorsToZero(targetBar, decorView, statusBarH, minSb, maxSb);
                if (ancPulled > 0) {
                    pulledUpPx += ancPulled;
                    mutated = true;
                }
            }
            if (innerTb != null && stripInternalToolbarStatusBarPadding(innerTb, minSb, maxSb)) {
                mutated = true;
            }
            if (setIdempotentTopPadding(targetBar, desiredTop)) {
                mutated = true;
            }
            return mutated ? INVARIANT_MUTATED : INVARIANT_CLEAN;
        }

        // If AppBarLayout or its inner Toolbar holds a colored/gradient Playlist background, pull
        // uncolored ancestors to y = 0 and mirror inner Toolbar's color onto AppBarLayout so y = 0..statusBarH
        // seamlessly matches while MainCollapsingToolbarLayout stays offset via topMargin = desiredTop!
        if (appBar != null && (innerColored || (targetColored && isSubclassNamed(targetBar.getClass(), "Toolbar")))) {
            View colorSource = innerColored ? innerTb : targetBar;
            if (pullUncoloredAncestorsToZero(appBar, decorView, statusBarH, minSb, maxSb) > 0) {
                mutated = true;
            }
            if (mirrorColoredBackgroundToAppBar(appBar, colorSource)) {
                mutated = true;
            }
        } else if (appBar != null && appBarColored) {
            if (pullUncoloredAncestorsToZero(appBar, decorView, statusBarH, minSb, maxSb) > 0) {
                mutated = true;
            }
        } else if (appBar != null && clearMirroredAppBarBackgroundIfAny(appBar)) {
            mutated = true;
        }

        // Standard neutral toolbar path (Home, Subscriptions, Search, etc.):
        // If this shared MainCollapsingToolbarLayout previously carried hero/colored PadRecord,
        // revert that paddingTop cleanly before applying topMargin.
        PadRecord prevPad = padRecords.get(targetBar);
        if (prevPad != null && prevPad.appliedPx > 0 && setIdempotentTopPadding(targetBar, 0)) {
            mutated = true;
        }

        // If YouTube's own code applied status-bar paddingTop directly inside a fixed-height Toolbar
        // or MainCollapsingToolbarLayout (or its inner Toolbar), strip that internal paddingTop so
        // it cannot squish icons/text!
        if (stripInternalToolbarStatusBarPadding(targetBar, minSb, maxSb)) {
            mutated = true;
        }

        targetBar.getLocationOnScreen(tmpLoc);
        int targetBarTop = tmpLoc[1] - decorTop;
        if (targetBarTop < -2) {
            return mutated ? INVARIANT_MUTATED : INVARIANT_CLEAN;
        }
        int barContentTop = targetBarTop + targetBar.getPaddingTop();

        View contentAnchor = findToolbarContentLeaf(targetBar, screenW, statusBarH, 0);
        int leafTop = barContentTop;
        if (contentAnchor != null) {
            contentAnchor.getLocationOnScreen(tmpLoc);
            leafTop = tmpLoc[1] - decorTop;
        }

        int tol2dp = YouTubeFullscreenFilter.dpToPx(targetBar.getResources(), 2);
        int minCollide = desiredTop - tol2dp;
        int safeFloor = statusBarH - tol2dp;

        // Guard A: Toolbar colliding with / stuck behind the status bar -> apply clean topMargin!
        if (targetBarTop < minCollide || leafTop < minCollide) {
            if (applyTopBarOffset(targetBar, desiredTop)) {
                mutated = true;
            }
            return mutated ? INVARIANT_MUTATED : INVARIANT_CLEAN;
        }

        // Guard B: Stacked double inset / excessive dead space above Toolbar -> deduplicate!
        int barDeadSpaceTrigger = desiredTop + Math.min(
                YouTubeFullscreenFilter.dpToPx(targetBar.getResources(), 24),
                Math.round(statusBarH * 0.65f)
        );
        int leafDeadSpaceTrigger = desiredTop + Math.max(
                YouTubeFullscreenFilter.dpToPx(targetBar.getResources(), 28),
                Math.round(statusBarH * 0.65f)
        );

        boolean barHasGap = (barContentTop >= barDeadSpaceTrigger);
        boolean leafHasGap = (contentAnchor != null && leafTop >= leafDeadSpaceTrigger);
        if (!barHasGap && !leafHasGap) {
            return mutated ? INVARIANT_MUTATED : INVARIANT_CLEAN;
        }

        int trackedTop = barHasGap ? barContentTop : leafTop;
        int deadSpaceTrigger = barHasGap ? barDeadSpaceTrigger : leafDeadSpaceTrigger;

        List<View> chain = buildAncestorChain(targetBar, targetBar, decorView);

        // Pass 1: Strip outer status-bar insets strictly ABOVE targetBar so content pulls up to y = 0.
        for (int i = chain.size() - 1; i > 0 && trackedTop >= deadSpaceTrigger; i--) {
            View anc = chain.get(i);
            int pTop = anc.getPaddingTop();
            if (pTop >= minSb && pTop <= maxSb && trackedTop - pTop >= safeFloor) {
                if (zeroTopPadding(anc)) {
                    ensureZeroTopInsetsGuard(anc);
                    mutated = true;
                    trackedTop -= pTop;
                }
            }
            int mTop = readTopMargin(anc);
            if (trackedTop >= deadSpaceTrigger && mTop >= minSb && mTop <= maxSb
                    && trackedTop - mTop >= safeFloor) {
                if (zeroTopMargin(anc)) {
                    ensureZeroTopInsetsGuard(anc);
                    mutated = true;
                    trackedTop -= mTop;
                }
            }
        }

        // Pass 2: Collapse pure status-bar spacer siblings directly above any view in the chain.
        for (int i = 0; i < chain.size() && trackedTop >= deadSpaceTrigger; i++) {
            View anc = chain.get(i);
            if (!(anc.getParent() instanceof ViewGroup) || anc.getParent() instanceof FrameLayout) {
                continue;
            }
            ViewGroup parent = (ViewGroup) anc.getParent();
            anc.getLocationOnScreen(tmpLoc);
            int ancTop = tmpLoc[1] - decorTop;
            int tol6dp = YouTubeFullscreenFilter.dpToPx(parent.getResources(), 6);
            for (int s = 0; s < parent.getChildCount() && trackedTop >= deadSpaceTrigger; s++) {
                View sib = parent.getChildAt(s);
                if (sib == null || sib == anc || sib.getVisibility() != View.VISIBLE) {
                    continue;
                }
                int sibH = sib.getHeight();
                if (sibH < minSb || sibH > statusBarH + YouTubeFullscreenFilter.dpToPx(sib.getResources(), 64)) {
                    continue;
                }
                sib.getLocationOnScreen(tmpLoc);
                int sibTop = tmpLoc[1] - decorTop;
                if (sibTop + sibH > ancTop + tol6dp) {
                    continue;
                }
                if (isPureStatusBarSpacer(sib, statusBarH) && trackedTop - sibH >= safeFloor) {
                    if (collapseSpacer(sib)) {
                        mutated = true;
                        trackedTop -= sibH;
                    }
                }
            }
        }

        // Pass 3: If targetBar has BOTH topMargin and status-bar paddingTop, strip the paddingTop.
        if (trackedTop >= deadSpaceTrigger) {
            int pTop = targetBar.getPaddingTop();
            if (pTop >= minSb && pTop <= maxSb && trackedTop - pTop >= safeFloor) {
                if (zeroTopPadding(targetBar)) {
                    mutated = true;
                    trackedTop -= pTop;
                }
            }
        }

        return mutated ? INVARIANT_MUTATED : INVARIANT_CLEAN;
    }

    private static int enforceSearchBarInvariant(
            EditText searchEdit,
            View decorView,
            int screenW,
            int decorTop,
            int statusBarH,
            int desiredTop
    ) {
        if (!searchEdit.isLaidOut() || searchEdit.getWidth() <= 0 || searchEdit.getHeight() <= 0) {
            return INVARIANT_DEFER;
        }
        if (hasActiveVerticalTranslation(searchEdit, decorView)) {
            return INVARIANT_DEFER;
        }
        searchEdit.getLocationOnScreen(tmpLoc);
        int editTop = tmpLoc[1] - decorTop;
        if (editTop < -2 || editTop > statusBarH * 3 + YouTubeFullscreenFilter.dpToPx(searchEdit.getResources(), 96)) {
            return INVARIANT_CLEAN;
        }

        View headerTarget = null;
        View cur = searchEdit;
        int hops = 0;
        int maxBarH = statusBarH + YouTubeFullscreenFilter.dpToPx(searchEdit.getResources(), 112);
        while (cur != null && cur != decorView && cur.getId() != android.R.id.content && hops < 8) {
            String name = getViewEntryNameLower(cur);
            if (isSubclassNamed(cur.getClass(), "CollapsingToolbarLayout")
                    || isSubclassNamed(cur.getClass(), "Toolbar")
                    || name.contains("search_bar")
                    || name.contains("search_header")
                    || name.contains("toolbar_container")
                    || name.equals("action_bar_container")) {
                headerTarget = cur;
                // Keep walking one step if this Toolbar is directly inside a toolbar-height CollapsingToolbarLayout.
                if (cur.getParent() instanceof View
                        && isSubclassNamed(cur.getParent().getClass(), "CollapsingToolbarLayout")) {
                    headerTarget = (View) cur.getParent();
                }
                break;
            }
            if (cur instanceof ViewGroup && cur.getWidth() >= Math.round(screenW * 0.85f)
                    && cur.getHeight() > 0 && cur.getHeight() <= maxBarH) {
                headerTarget = cur;
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
            hops++;
        }
        if (headerTarget == null) {
            return INVARIANT_CLEAN;
        }

        int tol2dp = YouTubeFullscreenFilter.dpToPx(searchEdit.getResources(), 2);
        if (editTop < desiredTop - tol2dp) {
            return applyTopBarOffset(headerTarget, desiredTop) ? INVARIANT_MUTATED : INVARIANT_CLEAN;
        }

        int deadSpaceTrigger = desiredTop + Math.max(
                YouTubeFullscreenFilter.dpToPx(searchEdit.getResources(), 28),
                Math.round(statusBarH * 0.65f)
        );
        if (editTop >= deadSpaceTrigger) {
            boolean mutated = false;
            int minSb = getMinStatusBarPx(searchEdit, statusBarH);
            int maxSb = getMaxStatusBarTolerance(searchEdit, statusBarH);
            int safeFloor = statusBarH - tol2dp;
            int trackedTop = editTop;
            List<View> chain = buildAncestorChain(headerTarget, headerTarget, decorView);
            for (int i = chain.size() - 1; i > 0 && trackedTop >= deadSpaceTrigger; i--) {
                View anc = chain.get(i);
                int pTop = anc.getPaddingTop();
                if (pTop >= minSb && pTop <= maxSb && trackedTop - pTop >= safeFloor) {
                    if (zeroTopPadding(anc)) {
                        ensureZeroTopInsetsGuard(anc);
                        mutated = true;
                        trackedTop -= pTop;
                    }
                }
                int mTop = readTopMargin(anc);
                if (trackedTop >= deadSpaceTrigger && mTop >= minSb && mTop <= maxSb
                        && trackedTop - mTop >= safeFloor) {
                    if (zeroTopMargin(anc)) {
                        ensureZeroTopInsetsGuard(anc);
                        mutated = true;
                        trackedTop -= mTop;
                    }
                }
            }
            return mutated ? INVARIANT_MUTATED : INVARIANT_CLEAN;
        }
        return INVARIANT_CLEAN;
    }

    private static int pullUncoloredAncestorsToZero(
            View startNode,
            View decorView,
            int statusBarH,
            int minSb,
            int maxSb
    ) {
        int pulled = 0;
        List<View> chain = buildAncestorChain(startNode, startNode, decorView);
        for (int i = chain.size() - 1; i > 0; i--) {
            View anc = chain.get(i);
            if (hasColoredOrGradientBackground(anc, statusBarH)) {
                continue;
            }
            int pTop = anc.getPaddingTop();
            if (pTop >= minSb && pTop <= maxSb && zeroTopPadding(anc)) {
                ensureZeroTopInsetsGuard(anc);
                unclipContainer(anc);
                pulled += pTop;
            }
            int mTop = readTopMargin(anc);
            if (mTop >= minSb && mTop <= maxSb && zeroTopMargin(anc)) {
                ensureZeroTopInsetsGuard(anc);
                unclipContainer(anc);
                pulled += mTop;
            }
        }
        return pulled;
    }

    private static List<View> buildAncestorChain(View startNode, View targetBar, View decorView) {
        List<View> chain = new ArrayList<>(16);
        View cur = startNode;
        int hops = 0;
        while (cur != null && cur != decorView && cur.getId() != android.R.id.content && hops < 20) {
            chain.add(cur);
            String name = getViewEntryNameLower(cur);
            if (name.contains("watch_while") || name.contains("next_gen_watch_container")) {
                break;
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
            hops++;
        }
        return chain;
    }

    // =========================================================================
    // View Tree Pass: Scrim Clearing, Edge-to-Edge Unclipping & Candidate Collection
    // =========================================================================

    private static boolean clearStatusBarScrimsInTree(
            View view,
            View decorRoot,
            int screenWidth,
            int screenHeight,
            int decorTop,
            int statusBarHeight,
            YouTubeFullscreenFilter.ActivityState state,
            boolean insideReel,
            int depth,
            int[] loc,
            List<View> topBarCandidates,
            List<EditText> searchEditTexts
    ) {
        if (view == null || depth > 24 || view.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (isProtectedPlayerOrNavView(view)) {
            return false;
        }

        String resNameLower = getViewEntryNameLower(view);
        if (!insideReel && isPortraitNormalPlayerContainer(view, resNameLower, screenHeight)) {
            return false;
        }

        boolean nextInsideReel = insideReel || isReelOrShortsView(view, resNameLower);
        if (nextInsideReel && !YouTubeAddonSettings.TSB_TRANSPARENT_SHORTS.get()) {
            return false;
        }

        boolean mutated = false;
        boolean suppressScrims = YouTubeAddonSettings.TSB_SUPPRESS_SCRIMS.get();
        boolean transparentTopBar = YouTubeAddonSettings.TSB_TRANSPARENT_TOP_BAR.get();
        int extraTopPx = getExtraTopPaddingPx(view);

        if (view instanceof EditText && view.isShown()) {
            view.getLocationOnScreen(loc);
            int eTop = loc[1] - decorTop;
            if (eTop >= -4 && eTop <= statusBarHeight * 3 + YouTubeFullscreenFilter.dpToPx(view.getResources(), 96)) {
                searchEditTexts.add((EditText) view);
            }
            return false;
        }

        boolean isNonMediaLeaf = !(view instanceof TextView)
                && !(view instanceof ImageView)
                && !(view instanceof Button)
                && !(view instanceof ProgressBar)
                && !(view instanceof SurfaceView)
                && !(view instanceof TextureView);
        if (suppressScrims && isKnownStatusBarSpacerView(view, resNameLower) && isNonMediaLeaf) {
            if (!(view instanceof ViewGroup) || ((ViewGroup) view).getChildCount() == 0) {
                silenceStatusBarScrimView(view);
                suppressedTopScrims.add(view);
                return false;
            }
        }

        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            Class<?> cls = vg.getClass();

            boolean isCoordinator = isSubclassNamed(cls, "CoordinatorLayout");
            boolean isAppBar = YouTubeScrollToolbarHelper.isAppBarLayoutClass(vg);
            boolean isCollapsing = isSubclassNamed(cls, "CollapsingToolbarLayout");
            boolean isDrawer = isSubclassNamed(cls, "DrawerLayout");
            boolean isScrimInsets = isSubclassNamed(cls, "ScrimInsetsFrameLayout");
            boolean isToolbar = isSubclassNamed(cls, "Toolbar");

            boolean isTallHero = (isAppBar || isCollapsing) && isTallHeroHeader(vg, statusBarHeight);

            if (suppressScrims) {
                clearScrimsOnViewGroup(vg, isCoordinator, isAppBar, isCollapsing, isDrawer, isScrimInsets, isTallHero);
            }

            int w = vg.getWidth();
            int h = vg.getHeight();
            boolean isScrollable = isEdgeToEdgeScrollContainer(vg);
            Resources res = vg.getResources();

            boolean isTopBarNamed = isAppBar
                    || isToolbar
                    || isSubclassNamed(cls, "ActionBarContainer")
                    || resNameLower.contains("action_bar")
                    || resNameLower.contains("actionbar")
                    || resNameLower.contains("toolbar")
                    || resNameLower.contains("app_bar")
                    || resNameLower.contains("appbar")
                    || resNameLower.contains("top_bar")
                    || resNameLower.contains("topbar")
                    || resNameLower.contains("reel_player_header");

            // NEVER height-cap AppBarLayout (tall You/Channel/Playlist headers can exceed 180dp)
            // and NEVER drop an unmeasured cold-start AppBarLayout (enforceTopBarInvariant will defer).
            boolean isAppBarCandidate = isAppBar && !isScrollable && vg.isShown()
                    && (!vg.isLaidOut() || (w >= (int) (screenWidth * 0.70f) && h > 0));
            boolean isGenericTopBarCandidate = !isAppBar && isTopBarNamed && !isScrollable && vg.isShown()
                    && w >= (int) (screenWidth * 0.80f)
                    && h > 0 && h <= statusBarHeight + YouTubeFullscreenFilter.dpToPx(res, 180);

            if (isAppBarCandidate || isGenericTopBarCandidate) {
                boolean nearTop = !vg.isLaidOut();
                if (!nearTop) {
                    vg.getLocationOnScreen(loc);
                    int vTop = loc[1] - decorTop;
                    nearTop = vTop >= -4 && vTop <= statusBarHeight + YouTubeFullscreenFilter.dpToPx(res, 80);
                }
                if (nearTop) {
                    if (!hasAppBarAncestor(vg, decorRoot)
                            && !hasTrackedTopBarAncestor(vg, topBarCandidates, decorRoot)) {
                        topBarCandidates.add(vg);
                    }
                    if (transparentTopBar && vg.isLaidOut() && h > 0) {
                        // Clear ONLY flat neutral black/dark-gray/white surface backgrounds across
                        // AppBarLayout & its full-width wrappers (fixing the You-tab black rectangle
                        // over the diagonal navy gradient) while ALWAYS preserving colored/gradient
                        // playlist headers and pill buttons!
                        clearNeutralSurfaceBackgroundsInSubtree(vg, screenWidth, statusBarHeight, 0);
                        unclipContainer(vg);
                        if (!isTallHero && !hasColoredOrGradientBackground(vg, statusBarHeight)) {
                            clearTopBarOpaqueBackground(vg, statusBarHeight);
                            clearedTopBarViews.add(vg);
                        }
                    }
                }
            }

            // Enable edge-to-edge scrolling & strip blocking status-bar top insets from full-screen containers
            // (never strip AppBarLayout / CollapsingToolbarLayout / tall hero headers here — handled by enforceTopBarInvariant).
            if (!isAppBar && !isCollapsing && !isTallHero
                    && vg.isShown() && vg != decorRoot && vg.getId() != android.R.id.content
                    && w >= (int) (screenWidth * 0.85f) && h >= (int) (screenHeight * 0.45f)) {
                vg.getLocationOnScreen(loc);
                int vTop = loc[1] - decorTop;
                if (vTop >= -12 && vTop <= statusBarHeight + YouTubeFullscreenFilter.dpToPx(res, 18)) {
                    int minSb = getMinStatusBarPx(vg, statusBarHeight);
                    int maxSb = getMaxStatusBarTolerance(vg, statusBarHeight);

                    if (isScrollable) {
                        unclipContainer(vg);
                        ViewGroup.LayoutParams lp = vg.getLayoutParams();
                        if (lp instanceof ViewGroup.MarginLayoutParams) {
                            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                            if (mlp.topMargin >= minSb && mlp.topMargin <= maxSb) {
                                int shifted = mlp.topMargin;
                                mlp.topMargin = 0;
                                vg.setLayoutParams(mlp);
                                mutated = true;
                                if (!nextInsideReel) {
                                    if (setIdempotentTopPadding(vg, shifted + extraTopPx)) {
                                        mutated = true;
                                    }
                                }
                            }
                        }
                        if (nextInsideReel && vg.getPaddingTop() >= minSb && vg.getPaddingTop() <= maxSb) {
                            if (zeroTopPadding(vg)) {
                                mutated = true;
                            }
                        }
                    } else {
                        int pTop = vg.getPaddingTop();
                        int mTop = readTopMargin(vg);
                        int blockingInset = (pTop >= minSb && pTop <= maxSb)
                                ? pTop
                                : ((mTop >= minSb && mTop <= maxSb) ? mTop : 0);

                        if (blockingInset > 0) {
                            View topBarChild = findTopBarDescendant(vg, 0);
                            if (topBarChild != null || nextInsideReel) {
                                if (clearTopPaddingOrMarginIfStatusBarSized(vg, maxSb)) {
                                    mutated = true;
                                }
                                ensureZeroTopInsetsGuard(vg);
                                unclipContainer(vg);
                            } else {
                                ViewGroup scrollerChild = findDirectFullHeightScroller(vg, screenHeight);
                                if (scrollerChild != null) {
                                    if (setIdempotentTopPadding(scrollerChild, blockingInset + extraTopPx)) {
                                        mutated = true;
                                    }
                                    unclipContainer(scrollerChild);
                                    if (clearTopPaddingOrMarginIfStatusBarSized(vg, maxSb)) {
                                        mutated = true;
                                    }
                                    ensureZeroTopInsetsGuard(vg);
                                    unclipContainer(vg);
                                } else if (isCoordinator
                                        || vg.getId() == YouTubeFullscreenFilter.paneFragmentContainerId
                                        || resNameLower.contains("watch_while")
                                        || resNameLower.contains("next_gen_watch")) {
                                    if (clearTopPaddingOrMarginIfStatusBarSized(vg, maxSb)) {
                                        mutated = true;
                                    }
                                    ensureZeroTopInsetsGuard(vg);
                                    unclipContainer(vg);
                                }
                            }
                        } else if (isCoordinator
                                || vg.getId() == YouTubeFullscreenFilter.paneFragmentContainerId
                                || nextInsideReel) {
                            unclipContainer(vg);
                        }
                    }
                }
            }

            int count = vg.getChildCount();
            if (count == 0) {
                if (suppressScrims) {
                    maybeSilenceTopStatusBarLeafScrim(vg, screenWidth, decorTop, statusBarHeight, loc);
                }
                return mutated;
            }

            if (isSubclassNamed(cls, "RecyclerView") && !nextInsideReel) {
                return mutated;
            }

            for (int i = 0; i < count; i++) {
                if (clearStatusBarScrimsInTree(
                        vg.getChildAt(i),
                        decorRoot,
                        screenWidth,
                        screenHeight,
                        decorTop,
                        statusBarHeight,
                        state,
                        nextInsideReel,
                        depth + 1,
                        loc,
                        topBarCandidates,
                        searchEditTexts
                )) {
                    mutated = true;
                }
            }
            return mutated;
        }

        // Stretch full-width decorative colored/gradient backdrop views (e.g. Playlist gradient
        // backdrop starting at y = statusBarH due to topMargin) up to y = 0 behind the status bar.
        if (maybeStretchDecorativeGradientBackdrop(view, decorRoot, screenWidth, decorTop, statusBarHeight, loc)) {
            return true;
        }

        if (suppressScrims) {
            maybeSilenceTopStatusBarLeafScrim(view, screenWidth, decorTop, statusBarHeight, loc);
        }
        return false;
    }

    private static boolean maybeStretchDecorativeGradientBackdrop(
            View view,
            View decorRoot,
            int screenWidth,
            int decorTop,
            int statusBarHeight,
            int[] loc
    ) {
        if (view == null || view instanceof TextView || view instanceof Button
                || view instanceof EditText || view instanceof ProgressBar
                || view instanceof SurfaceView || view instanceof TextureView) {
            return false;
        }
        if (hasAppBarAncestor(view, decorRoot)) {
            return false;
        }
        int w = view.getWidth();
        int h = view.getHeight();
        if (w < (int) (screenWidth * 0.85f)
                || h < YouTubeFullscreenFilter.dpToPx(view.getResources(), 120)) {
            return false;
        }
        boolean hasVisualBackdrop = hasColoredOrGradientBackground(view, statusBarHeight)
                || (view instanceof ImageView && ((ImageView) view).getDrawable() != null);
        if (!hasVisualBackdrop) {
            return false;
        }
        int minSb = getMinStatusBarPx(view, statusBarHeight);
        int maxSb = getMaxStatusBarTolerance(view, statusBarHeight);
        int mTop = readTopMargin(view);
        if (mTop < minSb || mTop > maxSb) {
            return false;
        }
        view.getLocationOnScreen(loc);
        int vTop = loc[1] - decorTop;
        if (vTop < minSb || vTop > maxSb) {
            return false;
        }
        try {
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                if (!pulledBackdropRecords.containsKey(view)) {
                    pulledBackdropRecords.put(
                            view,
                            new PulledBackdropRecord(mlp.topMargin, mlp.height, mlp.height > 0)
                    );
                }
                int shifted = mlp.topMargin;
                mlp.topMargin = 0;
                if (mlp.height > 0) {
                    mlp.height += shifted;
                }
                view.setLayoutParams(mlp);
                return true;
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "maybeStretchDecorativeGradientBackdrop failed: " + ex.getMessage());
        }
        return false;
    }

    private static boolean hasAppBarAncestor(View view, View decorRoot) {
        ViewParent p = view.getParent();
        int hops = 0;
        while (p instanceof View && p != decorRoot && hops < 6) {
            if (YouTubeScrollToolbarHelper.isAppBarLayoutClass((View) p)) {
                return true;
            }
            p = p.getParent();
            hops++;
        }
        return false;
    }

    private static boolean hasTrackedTopBarAncestor(View view, List<View> tracked, View decorRoot) {
        if (tracked.isEmpty()) {
            return false;
        }
        ViewParent p = view.getParent();
        int hops = 0;
        while (p instanceof View && p != decorRoot && hops < 6) {
            for (int i = 0; i < tracked.size(); i++) {
                if (tracked.get(i) == p) {
                    return true;
                }
            }
            p = p.getParent();
            hops++;
        }
        return false;
    }

    private static void maybeSilenceTopStatusBarLeafScrim(
            View view,
            int screenWidth,
            int decorTop,
            int statusBarHeight,
            int[] loc
    ) {
        if (view instanceof TextView
                || view instanceof ImageView
                || view instanceof EditText
                || view instanceof Button
                || view instanceof ProgressBar
                || view instanceof SurfaceView
                || view instanceof TextureView) {
            return;
        }
        if (view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0f) {
            return;
        }
        int w = view.getWidth();
        int h = view.getHeight();
        Resources res = view.getResources();
        if (w < (int) (screenWidth * 0.80f)) {
            return;
        }
        int minH = Math.max(8, statusBarHeight - YouTubeFullscreenFilter.dpToPx(res, 12));
        int maxH = statusBarHeight + YouTubeFullscreenFilter.dpToPx(res, 20);
        if (h < minH || h > maxH) {
            return;
        }
        view.getLocationOnScreen(loc);
        int vTop = loc[1] - decorTop;
        int vBottom = vTop + h;
        if (vTop >= -YouTubeFullscreenFilter.dpToPx(res, 6)
                && vTop <= YouTubeFullscreenFilter.dpToPx(res, 8)
                && vBottom <= maxH) {
            silenceStatusBarScrimView(view);
            suppressedTopScrims.add(view);
        }
    }

    private static StatusBarScrimMethods getCachedStatusBarScrimMethods(Class<?> cls) {
        synchronized (STATUS_BAR_SCRIM_CACHE) {
            StatusBarScrimMethods cached = STATUS_BAR_SCRIM_CACHE.get(cls);
            if (cached != null) {
                return cached == NO_SCRIM_METHODS ? null : cached;
            }
        }
        Method setScrim = findPublicMethod(cls, "setStatusBarScrim", Drawable.class);
        Method setScrimColor = findPublicMethod(cls, "setStatusBarScrimColor", int.class);
        Method setBg = findPublicMethod(cls, "setStatusBarBackground", Drawable.class);
        Method setBgColor = findPublicMethod(cls, "setStatusBarBackgroundColor", int.class);
        Method setFg = findPublicMethod(cls, "setStatusBarForeground", Drawable.class);
        Method setFgColor = findPublicMethod(cls, "setStatusBarForegroundColor", int.class);
        Method setInsetFg = findPublicMethod(cls, "setInsetForeground", Drawable.class);

        StatusBarScrimMethods resolved = (setScrim != null || setScrimColor != null || setBg != null
                || setBgColor != null || setFg != null || setFgColor != null || setInsetFg != null)
                ? new StatusBarScrimMethods(setScrim, setScrimColor, setBg, setBgColor, setFg, setFgColor, setInsetFg)
                : NO_SCRIM_METHODS;
        synchronized (STATUS_BAR_SCRIM_CACHE) {
            STATUS_BAR_SCRIM_CACHE.put(cls, resolved);
        }
        return resolved == NO_SCRIM_METHODS ? null : resolved;
    }

    @Nullable
    private static Method findPublicMethod(Class<?> cls, String name, Class<?> paramType) {
        try {
            Method m = cls.getMethod(name, paramType);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ex) {
            return null;
        } catch (Exception ex) {
            Logger.printDebug(() -> "findPublicMethod(" + name + ") failed: " + ex.getMessage());
            return null;
        }
    }

    private static final class StatusBarScrimMethods {
        final Method setStatusBarScrim;
        final Method setStatusBarScrimColor;
        final Method setStatusBarBackground;
        final Method setStatusBarBackgroundColor;
        final Method setStatusBarForeground;
        final Method setStatusBarForegroundColor;
        final Method setInsetForeground;

        StatusBarScrimMethods(
                Method setStatusBarScrim,
                Method setStatusBarScrimColor,
                Method setStatusBarBackground,
                Method setStatusBarBackgroundColor,
                Method setStatusBarForeground,
                Method setStatusBarForegroundColor,
                Method setInsetForeground
        ) {
            this.setStatusBarScrim = setStatusBarScrim;
            this.setStatusBarScrimColor = setStatusBarScrimColor;
            this.setStatusBarBackground = setStatusBarBackground;
            this.setStatusBarBackgroundColor = setStatusBarBackgroundColor;
            this.setStatusBarForeground = setStatusBarForeground;
            this.setStatusBarForegroundColor = setStatusBarForegroundColor;
            this.setInsetForeground = setInsetForeground;
        }
    }
}
