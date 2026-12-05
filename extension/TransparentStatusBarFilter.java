package app.morphe.extension.music.patches.miniplayer;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.SparseArray;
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
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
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

/**
 * Visual-only runtime hook for YouTube Music's "Transparent status bar" patch.
 *
 * Design principles (true edge-to-edge transparency with zero layout or animation jitter):
 * - Strictly attaches ONLY to YouTube Music's main Watch/Browse activity (never hooks Morphe
 *   Settings / GoogleApiActivity, YouTube Music Settings, dialogs, or secondary activities).
 * - NEVER registers an OnPreDrawListener, NEVER mutates paddingTop / topMargin / LayoutParams /
 *   minimumHeight / AppBarLayout scroll flags, and NEVER sets View.GONE (uses View.INVISIBLE +
 *   alpha=0 + scaleY=0 so silencing a scrim never triggers a relayout).
 * - Combines native edge-to-edge window flags (with a one-time requestApplyInsets per DecorView),
 *   DecorView overlay suppression, Material/AndroidX canvas scrim clearing, dedicated status-bar
 *   leaf scrim silencing, transparent top-bar backgrounds (preserving search boxes/chips/hero art),
 *   and draw-only clipToPadding=false unclipping on scrolling containers.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class TransparentStatusBarFilter {

    private static final int MAX_TREE_DEPTH = 22;
    private static final long SETTLED_SCAN_DELAY_MS = 160L;
    private static final long SCROLL_DEFER_MS = 280L;
    private static final long MIN_SCAN_INTERVAL_MS = 350L;

    private static volatile boolean idsResolved = false;
    private static int playerPageId = 0;
    private static int pivotBarId = 0;
    private static int cachedStatusBarHeightPx = 0;

    private static volatile boolean lifecycleRegistered = false;
    @Nullable private static volatile Class<?> mainActivityClass = null;

    private static final Set<View> hookedDecorViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> insetsRequestedDecorViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> hookedSysStatusBgViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<Activity> pausedActivities =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<View> configuredAppBars =
            Collections.newSetFromMap(new WeakHashMap<>());

    private static final Map<View, Long> lastScrollMsByDecor = new WeakHashMap<>();
    private static final Map<View, Long> lastScanMsByDecor = new WeakHashMap<>();
    private static final Map<View, Runnable> pendingScanByDecor = new WeakHashMap<>();

    private static final SparseArray<String> resourceEntryNameCache = new SparseArray<>();
    private static final Map<Class<?>, Map<String, Boolean>> classHierarchyCache = new WeakHashMap<>();
    private static final Map<Class<?>, ScrimMethodCache> scrimMethodCache = new WeakHashMap<>();
    private static final Map<Class<?>, Field[]> declaredDrawableFieldsCache = new WeakHashMap<>();
    private static final Field[] NO_FIELDS = new Field[0];
    private static final ScrimMethodCache NO_SCRIM_METHODS =
            new ScrimMethodCache(null, null, null, null, null, null, null, null, null, null);

    private TransparentStatusBarFilter() {}

    /**
     * Entry point injected by TransparentStatusBarPatch when YouTube Music builds its main UI.
     */
    public static void onAttach(@Nullable View anchorView) {
        if (anchorView == null) return;
        try {
            ensureIdsResolved(anchorView.getContext());
            Activity activity = resolveActivity(anchorView.getContext());
            if (activity == null) return;
            if (!isSecondaryActivity(activity) && mainActivityClass == null) {
                mainActivityClass = activity.getClass();
            }
            if (isSkippedActivity(activity)) return;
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
                int sbId = res.getIdentifier("status_bar_height", "dimen", "android");
                if (sbId != 0) {
                    cachedStatusBarHeightPx = res.getDimensionPixelSize(sbId);
                }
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
                        if (isSkippedActivity(act)) return;
                        attachToActivity(act);
                    } catch (Throwable ignored) {}
                }

                @Override public void onActivityStarted(@NonNull Activity act) {}

                @Override
                public void onActivityResumed(@NonNull Activity act) {
                    try {
                        pausedActivities.remove(act);
                        if (isSkippedActivity(act)) return;
                        attachToActivity(act);
                        Window w = act.getWindow();
                        View decor = (w != null) ? w.getDecorView() : null;
                        if (w != null && decor != null && !w.isFloating()) {
                            applyWindowTransparency(w, decor);
                            suppressDecorStatusBarOverlays(act, w, decor);
                            scheduleVisualSweep(new WeakReference<>(act), new WeakReference<>(w), decor);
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

    private static boolean isSecondaryActivity(@Nullable Activity activity) {
        if (activity == null) return true;
        String name = activity.getClass().getName().toLowerCase(Locale.US);
        return name.contains("settings")
                || name.contains("preference")
                || name.contains("googleapiactivity")
                || name.contains("license")
                || name.contains("legal")
                || name.contains("account")
                || name.contains("signin")
                || name.contains("auth");
    }

    private static boolean isSkippedActivity(@Nullable Activity activity) {
        if (activity == null || isSecondaryActivity(activity)) return true;
        Class<?> mainCls = mainActivityClass;
        return mainCls != null && activity.getClass() != mainCls;
    }

    private static void attachToActivity(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (isSkippedActivity(activity)) return;
        Window window = activity.getWindow();
        if (window == null || window.isFloating()) return;
        final View decorView = window.getDecorView();
        if (decorView == null) return;

        ensureIdsResolved(activity);
        applyWindowTransparency(window, decorView);
        suppressDecorStatusBarOverlays(activity, window, decorView);

        if (!hookedDecorViews.add(decorView)) {
            return;
        }

        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final WeakReference<Window> winRef = new WeakReference<>(window);

        decorView.getViewTreeObserver().addOnScrollChangedListener(() ->
                lastScrollMsByDecor.put(decorView, SystemClock.uptimeMillis()));

        decorView.getViewTreeObserver().addOnWindowFocusChangeListener(hasFocus -> {
            if (!hasFocus) return;
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null || pausedActivities.contains(act)) return;
            try {
                applyWindowTransparency(win, decorView);
                suppressDecorStatusBarOverlays(act, win, decorView);
                scheduleVisualSweep(actRef, winRef, decorView);
            } catch (Throwable ignored) {}
        });

        decorView.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null || pausedActivities.contains(act)) return;
            try {
                scheduleVisualSweep(actRef, winRef, decorView);
            } catch (Throwable ignored) {}
        });

        decorView.post(() -> {
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null) return;
            try {
                applyWindowTransparency(win, decorView);
                suppressDecorStatusBarOverlays(act, win, decorView);
                runVisualSweep(act, win, decorView, true);
            } catch (Throwable ignored) {}
        });
    }

    private static void applyWindowTransparency(Window window, View decorView) {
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
                    boolean changed = false;
                    if (wlp.layoutInDisplayCutoutMode != desiredCutout) {
                        wlp.layoutInDisplayCutoutMode = desiredCutout;
                        changed = true;
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        int fitTypes = wlp.getFitInsetsTypes();
                        int nextFitTypes = fitTypes & ~WindowInsets.Type.statusBars();
                        if (nextFitTypes != fitTypes) {
                            wlp.setFitInsetsTypes(nextFitTypes);
                            changed = true;
                        }
                    }
                    if (changed) {
                        window.setAttributes(wlp);
                    }
                }
            }

            if (window.getStatusBarColor() != Color.TRANSPARENT) {
                window.setStatusBarColor(Color.TRANSPARENT);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && window.isStatusBarContrastEnforced()) {
                window.setStatusBarContrastEnforced(false);
            }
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
            if (insetsRequestedDecorViews.add(decorView)) {
                decorView.requestApplyInsets();
            }
        } catch (Throwable ignored) {}
    }

    private static void suppressDecorStatusBarOverlays(Activity activity, Window window, View decorView) {
        View sysStatusBg = decorView.findViewById(android.R.id.statusBarBackground);
        if (sysStatusBg != null) {
            silenceScrimView(sysStatusBg);
            if (hookedSysStatusBgViews.add(sysStatusBg)) {
                final WeakReference<Window> winRef = new WeakReference<>(window);
                sysStatusBg.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or_, ob) -> {
                    try {
                        silenceScrimView(v);
                        Window w = winRef.get();
                        if (w != null && w.getStatusBarColor() != Color.TRANSPARENT) {
                            w.setStatusBarColor(Color.TRANSPARENT);
                        }
                    } catch (Throwable ignored) {}
                });
            }
        }

        if (!(decorView instanceof ViewGroup dvg)) return;
        View content = window.findViewById(android.R.id.content);
        int sbHeight = resolveLiveStatusBarHeightPx(activity, decorView);
        if (sbHeight <= 0) return;
        Resources res = activity.getResources();
        int maxGuardH = sbHeight + dpToPx(res, 28);
        int topTol = dpToPx(res, 8);
        for (int i = 0, count = dvg.getChildCount(); i < count; i++) {
            View child = dvg.getChildAt(i);
            if (child == null) continue;
            int id = child.getId();
            if (id == android.R.id.navigationBarBackground) continue;
            if (id == android.R.id.statusBarBackground) {
                silenceScrimView(child);
                continue;
            }
            if (child == content || (content != null && isDescendantOf(content, child))) continue;
            int h = child.getHeight();
            if (h > 0 && h <= maxGuardH && child.getTop() <= topTol) {
                silenceScrimView(child);
            }
        }
    }

    /**
     * Silences a status-bar scrim view visually without changing its layout participation
     * (INVISIBLE + alpha=0 + scaleY=0 + background=null never triggers a relayout pass).
     */
    private static void silenceScrimView(View v) {
        try {
            Drawable bg = v.getBackground();
            if (bg != null && (!(bg instanceof ColorDrawable cd) || cd.getColor() != Color.TRANSPARENT)) {
                v.setBackgroundColor(Color.TRANSPARENT);
                v.setBackground(null);
            }
            if (v.getAlpha() != 0f) v.setAlpha(0f);
            if (v.getScaleY() != 0f) v.setScaleY(0f);
            if (v.getVisibility() != View.INVISIBLE) v.setVisibility(View.INVISIBLE);
        } catch (Throwable ignored) {}
    }

    private static void clearTopBarOpaqueBackground(View view) {
        try {
            Drawable bg = view.getBackground();
            if (bg != null && (!(bg instanceof ColorDrawable cd) || cd.getColor() != Color.TRANSPARENT)) {
                view.setBackgroundColor(Color.TRANSPARENT);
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
        } catch (Throwable ignored) {}
    }

    private static void unclipContainer(View v) {
        try {
            Rect clip = v.getClipBounds();
            if (clip != null && clip.top > 0) {
                v.setClipBounds(null);
            }
            if (v instanceof ViewGroup vg) {
                if (vg.getClipToPadding()) {
                    vg.setClipToPadding(false);
                }
                if (!isSubclassOf(vg.getClass(), "ViewPager") && vg.getClipChildren()) {
                    vg.setClipChildren(false);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void scheduleVisualSweep(
            WeakReference<Activity> actRef, WeakReference<Window> winRef, View decorView
    ) {
        Runnable prev = pendingScanByDecor.get(decorView);
        if (prev != null) {
            decorView.removeCallbacks(prev);
        }
        Runnable task = () -> {
            pendingScanByDecor.remove(decorView);
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null || pausedActivities.contains(act)) return;
            long now = SystemClock.uptimeMillis();
            Long lastScroll = lastScrollMsByDecor.get(decorView);
            if (lastScroll != null && (now - lastScroll) < SCROLL_DEFER_MS) {
                scheduleVisualSweep(actRef, winRef, decorView);
                return;
            }
            try {
                runVisualSweep(act, win, decorView, false);
            } catch (Throwable ignored) {}
        };
        pendingScanByDecor.put(decorView, task);
        decorView.postDelayed(task, SETTLED_SCAN_DELAY_MS);
    }

    private static void runVisualSweep(Activity activity, Window window, View decorView, boolean force) {
        if (activity.isFinishing() || activity.isDestroyed() || !decorView.isAttachedToWindow()) return;
        long now = SystemClock.uptimeMillis();
        Long lastScan = lastScanMsByDecor.get(decorView);
        if (!force && lastScan != null && (now - lastScan) < MIN_SCAN_INTERVAL_MS) return;
        lastScanMsByDecor.put(decorView, now);

        if (window.getStatusBarColor() != Color.TRANSPARENT) {
            window.setStatusBarColor(Color.TRANSPARENT);
        }
        suppressDecorStatusBarOverlays(activity, window, decorView);

        int screenW = decorView.getWidth();
        int screenH = decorView.getHeight();
        Resources res = activity.getResources();
        if ((screenW <= 0 || screenH <= 0) && res != null) {
            screenW = res.getDisplayMetrics().widthPixels;
            screenH = res.getDisplayMetrics().heightPixels;
        }
        int sbHeight = resolveLiveStatusBarHeightPx(activity, decorView);
        if (screenW <= 0 || screenH <= 0 || sbHeight <= 0) return;

        int[] loc = new int[2];
        decorView.getLocationOnScreen(loc);
        int decorTop = loc[1];

        View playerPage = (playerPageId != 0) ? decorView.findViewById(playerPageId) : null;
        View pivotBar = (pivotBarId != 0) ? decorView.findViewById(pivotBarId) : null;

        sweepVisualScrimsRecursive(
                decorView, playerPage, pivotBar, screenW, screenH, decorTop, sbHeight, res, loc, 0
        );
    }

    /**
     * Purely visual sweep: clears status-bar scrims, opaque top-bar backgrounds, and draw clipping
     * without ever mutating padding, margins, heights, layout params, or View.GONE.
     */
    private static void sweepVisualScrimsRecursive(
            View view,
            @Nullable View playerPage,
            @Nullable View pivotBar,
            int screenW,
            int screenH,
            int decorTop,
            int sbHeight,
            @Nullable Resources res,
            int[] loc,
            int depth
    ) {
        if (view == null || depth > MAX_TREE_DEPTH || view.getVisibility() == View.GONE) return;
        if (view == playerPage || view == pivotBar) return;

        Class<?> cls = view.getClass();
        String clsName = cls.getName();
        if (clsName.startsWith("app.morphe.extension.music.patches.miniplayer.")) return;

        String resNameLower = getViewEntryNameLower(view);
        boolean isNonMediaLeaf = isNonMediaLeafType(view);

        // 1. Named status-bar scrim / spacer views (visual silence via INVISIBLE + scaleY=0).
        if (isKnownStatusBarScrimName(resNameLower)) {
            boolean isEmptyOrLeaf = !(view instanceof ViewGroup vg) || vg.getChildCount() == 0;
            if (isEmptyOrLeaf && (isNonMediaLeaf || (view instanceof ImageView && isTopStatusBarBand(view, decorTop, sbHeight, res, loc)))) {
                silenceScrimView(view);
                return;
            }
        }

        if (!(view instanceof ViewGroup vg)) {
            maybeSilenceTopStatusBarLeafScrim(view, screenW, decorTop, sbHeight, res, loc);
            return;
        }

        boolean isCoordinator = isSubclassOf(cls, "CoordinatorLayout");
        boolean isDrawer = isSubclassOf(cls, "DrawerLayout");
        boolean isScrimInsets = isSubclassOf(cls, "ScrimInsetsFrameLayout");
        boolean isAppBar = isSubclassOf(cls, "AppBarLayout");
        boolean isCollapsing = isSubclassOf(cls, "CollapsingToolbarLayout");
        boolean isToolbar = isSubclassOf(cls, "Toolbar");
        boolean isRecycler = isSubclassOf(cls, "RecyclerView");
        boolean isScrollable = isRecycler
                || isSubclassOf(cls, "NestedScrollView")
                || isSubclassOf(cls, "SwipeRefreshLayout")
                || isSubclassOf(cls, "ViewPager");

        // 2. Canvas-drawn status bar scrims on Material / AndroidX containers.
        if (isCoordinator || isDrawer || isScrimInsets || isAppBar || isCollapsing) {
            applyCachedStatusBarScrimMethods(vg, isAppBar, isScrimInsets);
        }
        if (isCoordinator) nullDeclaredDrawableFields(vg, "CoordinatorLayout");
        if (isDrawer) nullDeclaredDrawableFields(vg, "DrawerLayout");
        if (isScrimInsets) nullDeclaredDrawableFields(vg, "ScrimInsetsFrameLayout");
        if (isAppBar) nullDeclaredDrawableFields(vg, "AppBarLayout");
        if (isCollapsing) nullDeclaredDrawableFields(vg, "CollapsingToolbarLayout");

        int w = vg.getWidth();
        int h = vg.getHeight();

        // 3. Make AppBarLayout, Toolbar, ActionBarContainer, and top header bars transparent so
        //    Home/Explore/Library/Playlists never paint a solid black band behind the status bar
        //    (leaves tall album/playlist hero art, search inputs, and chips untouched).
        boolean isTopBarNamed = isAppBar
                || isToolbar
                || isSubclassOf(cls, "ActionBarContainer")
                || resNameLower.contains("action_bar")
                || resNameLower.contains("actionbar")
                || resNameLower.contains("toolbar")
                || resNameLower.contains("app_bar")
                || resNameLower.contains("appbar")
                || resNameLower.contains("top_bar")
                || resNameLower.contains("topbar");

        if (isTopBarNamed && !isScrollable && vg.isShown()
                && !isProtectedSearchOrChipName(resNameLower)
                && w >= (int) (screenW * 0.80f)
                && h > 0 && h <= sbHeight + dpToPx(res, 128)) {
            vg.getLocationOnScreen(loc);
            int vTop = loc[1] - decorTop;
            if (vTop <= sbHeight + dpToPx(res, 64)) {
                clearTopBarOpaqueBackground(vg);
                unclipContainer(vg);
                if (isToolbar && vg.getParent() instanceof View parentView) {
                    int pw = parentView.getWidth();
                    int ph = parentView.getHeight();
                    if (pw >= (int) (screenW * 0.80f)
                            && ph > 0 && ph <= sbHeight + dpToPx(res, 128)
                            && !isProtectedSearchOrChipName(getViewEntryNameLower(parentView))) {
                        parentView.getLocationOnScreen(loc);
                        if ((loc[1] - decorTop) <= sbHeight + dpToPx(res, 48)) {
                            clearTopBarOpaqueBackground(parentView);
                            unclipContainer(parentView);
                        }
                    }
                }
                if (isAppBar) {
                    for (int i = 0, abCount = vg.getChildCount(); i < abCount; i++) {
                        View abChild = vg.getChildAt(i);
                        if (abChild != null && abChild.getVisibility() == View.VISIBLE
                                && isNonMediaLeafType(abChild)
                                && abChild.getWidth() >= (int) (screenW * 0.80f)
                                && abChild.getHeight() > 0
                                && abChild.getHeight() <= sbHeight + dpToPx(res, 96)) {
                            String chName = getViewEntryNameLower(abChild);
                            if (!isProtectedSearchOrChipName(chName)) {
                                clearTopBarOpaqueBackground(abChild);
                            }
                        }
                    }
                }
            }
        }

        // 4. Draw-only unclipping on full-width scrolling & top layout containers so cards scroll
        //    visibly behind the transparent status bar without touching any padding or margins.
        if (vg.isShown() && w >= (int) (screenW * 0.85f) && h >= (int) (screenH * 0.45f)) {
            if (isCoordinator || isScrollable) {
                unclipContainer(vg);
            }
        }

        // 5. Empty ViewGroup scrim pinned at y == 0 with status-bar height.
        int count = vg.getChildCount();
        if (count == 0) {
            maybeSilenceTopStatusBarLeafScrim(vg, screenW, decorTop, sbHeight, res, loc);
            return;
        }

        // Never descend into RecyclerView feed items.
        if (isRecycler) return;

        for (int i = 0; i < count; i++) {
            sweepVisualScrimsRecursive(
                    vg.getChildAt(i), playerPage, pivotBar, screenW, screenH, decorTop, sbHeight, res, loc, depth + 1
            );
        }
    }

    private static void maybeSilenceTopStatusBarLeafScrim(
            View view, int screenW, int decorTop, int sbHeight, @Nullable Resources res, int[] loc
    ) {
        if (!isNonMediaLeafType(view)) return;
        if (view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0f) return;
        int w = view.getWidth();
        int h = view.getHeight();
        if (w < (int) (screenW * 0.80f)) return;
        int minH = Math.max(8, sbHeight - dpToPx(res, 12));
        int maxH = sbHeight + dpToPx(res, 20);
        if (h < minH || h > maxH) return;
        view.getLocationOnScreen(loc);
        int vTop = loc[1] - decorTop;
        int vBottom = vTop + h;
        if (vTop >= -dpToPx(res, 6) && vTop <= dpToPx(res, 8) && vBottom <= maxH) {
            silenceScrimView(view);
        }
    }

    private static boolean isTopStatusBarBand(
            View view, int decorTop, int sbHeight, @Nullable Resources res, int[] loc
    ) {
        int h = view.getHeight();
        if (h <= 0 || h > sbHeight + dpToPx(res, 24)) return false;
        view.getLocationOnScreen(loc);
        int vTop = loc[1] - decorTop;
        return vTop >= -dpToPx(res, 6) && vTop <= dpToPx(res, 8);
    }

    private static boolean isNonMediaLeafType(View view) {
        return !(view instanceof TextView)
                && !(view instanceof ImageView)
                && !(view instanceof EditText)
                && !(view instanceof Button)
                && !(view instanceof ProgressBar)
                && !(view instanceof SurfaceView)
                && !(view instanceof TextureView);
    }

    private static boolean isKnownStatusBarScrimName(String resNameLower) {
        if (resNameLower.isEmpty()) return false;
        return resNameLower.contains("status_bar")
                || resNameLower.contains("statusbar")
                || resNameLower.contains("top_scrim")
                || resNameLower.contains("action_bar_background")
                || resNameLower.contains("toolbar_background");
    }

    private static boolean isProtectedSearchOrChipName(String resNameLower) {
        if (resNameLower.isEmpty()) return false;
        return resNameLower.contains("chip")
                || resNameLower.contains("search")
                || resNameLower.contains("query")
                || resNameLower.contains("input")
                || resNameLower.contains("edit");
    }

    private static String getViewEntryNameLower(View view) {
        int id = view.getId();
        if (id == View.NO_ID || id == 0) return "";
        String cached = resourceEntryNameCache.get(id);
        if (cached != null) return cached;
        String resolved = "";
        try {
            Resources res = view.getResources();
            if (res != null) {
                String name = res.getResourceEntryName(id);
                if (name != null) {
                    resolved = name.toLowerCase(Locale.US);
                }
            }
        } catch (Throwable ignored) {}
        resourceEntryNameCache.put(id, resolved);
        return resolved;
    }

    private static int resolveLiveStatusBarHeightPx(@Nullable Activity activity, @Nullable View decor) {
        if (decor != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                WindowInsets insets = decor.getRootWindowInsets();
                if (insets != null) {
                    int sb = insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top;
                    int dc = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
                    int top = Math.max(sb, dc);
                    if (top > 0) return top;
                }
            } catch (Throwable ignored) {}
        }
        if (cachedStatusBarHeightPx > 0) return cachedStatusBarHeightPx;
        if (activity != null && activity.getResources() != null) {
            try {
                Resources res = activity.getResources();
                int id = res.getIdentifier("status_bar_height", "dimen", "android");
                if (id != 0) {
                    cachedStatusBarHeightPx = res.getDimensionPixelSize(id);
                    return cachedStatusBarHeightPx;
                }
            } catch (Throwable ignored) {}
        }
        return 0;
    }

    private static int dpToPx(@Nullable Resources res, int dp) {
        float density = (res != null) ? res.getDisplayMetrics().density : 2.5f;
        return Math.round(dp * density);
    }

    private static boolean isDescendantOf(View child, View potentialAncestor) {
        ViewParent p = child.getParent();
        while (p instanceof View pv) {
            if (pv == potentialAncestor) return true;
            p = pv.getParent();
        }
        return false;
    }

    private static void applyCachedStatusBarScrimMethods(View view, boolean isAppBar, boolean isScrimInsets) {
        ScrimMethodCache methods = getScrimMethods(view.getClass());
        if (methods == null) return;
        try {
            if (methods.setStatusBarBackground != null) {
                methods.setStatusBarBackground.invoke(view, new Object[]{null});
            } else if (methods.setStatusBarBackgroundColor != null) {
                methods.setStatusBarBackgroundColor.invoke(view, Color.TRANSPARENT);
            }
            if (methods.setStatusBarForeground != null) {
                methods.setStatusBarForeground.invoke(view, new Object[]{null});
            } else if (methods.setStatusBarForegroundColor != null) {
                methods.setStatusBarForegroundColor.invoke(view, Color.TRANSPARENT);
            }
            if (methods.setStatusBarScrim != null) {
                methods.setStatusBarScrim.invoke(view, new Object[]{null});
            } else if (methods.setStatusBarScrimColor != null) {
                methods.setStatusBarScrimColor.invoke(view, Color.TRANSPARENT);
            }
            if (isScrimInsets) {
                if (methods.setDrawTopInsetForeground != null) methods.setDrawTopInsetForeground.invoke(view, Boolean.FALSE);
                if (methods.setInsetForeground != null) methods.setInsetForeground.invoke(view, new Object[]{null});
            }
            if (isAppBar && configuredAppBars.add(view)) {
                if (methods.setLiftOnScroll != null) methods.setLiftOnScroll.invoke(view, Boolean.FALSE);
                if (methods.setLifted != null) methods.setLifted.invoke(view, Boolean.FALSE);
            }
        } catch (Throwable ignored) {}
    }

    private static void nullDeclaredDrawableFields(View view, String classNeedle) {
        try {
            for (Class<?> c = view.getClass(); c != null && c != ViewGroup.class && c != View.class; c = c.getSuperclass()) {
                if (c.getName().contains(classNeedle)) {
                    Field[] fields = declaredDrawableFieldsCache.get(c);
                    if (fields == null) {
                        List<Field> list = new ArrayList<>(4);
                        for (Field f : c.getDeclaredFields()) {
                            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == Drawable.class) {
                                f.setAccessible(true);
                                list.add(f);
                            }
                        }
                        fields = list.isEmpty() ? NO_FIELDS : list.toArray(new Field[0]);
                        declaredDrawableFieldsCache.put(c, fields);
                    }
                    for (Field f : fields) {
                        if (f.get(view) != null) {
                            f.set(view, null);
                            view.invalidate();
                        }
                    }
                    break;
                }
            }
        } catch (Throwable ignored) {}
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
        Method m7 = findPublicMethod(cls, "setDrawTopInsetForeground", boolean.class);
        Method m8 = findPublicMethod(cls, "setInsetForeground", Drawable.class);
        Method m9 = findPublicMethod(cls, "setLiftOnScroll", boolean.class);
        Method m10 = findPublicMethod(cls, "setLifted", boolean.class);

        ScrimMethodCache resolved = (m1 != null || m2 != null || m3 != null || m4 != null
                || m5 != null || m6 != null || m7 != null || m8 != null || m9 != null || m10 != null)
                ? new ScrimMethodCache(m1, m2, m3, m4, m5, m6, m7, m8, m9, m10)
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
            this.setDrawTopInsetForeground = setDrawTopInsetForeground;
            this.setInsetForeground = setInsetForeground;
            this.setLiftOnScroll = setLiftOnScroll;
            this.setLifted = setLifted;
        }
    }

    @Nullable
    private static Activity resolveActivity(@Nullable Context context) {
        while (context instanceof ContextWrapper cw) {
            if (cw instanceof Activity act) return act;
            context = cw.getBaseContext();
        }
        return null;
    }
}
