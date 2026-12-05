package app.morphe.extension.music.patches.miniplayer;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;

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
 * Lightweight, visual-only runtime hook for YouTube Music's "Transparent status bar" patch.
 *
 * Design principles (zero layout or animation interference):
 * - Strictly attaches ONLY to YouTube Music's main Watch/Browse activity (never hooks Morphe
 *   Settings / GoogleApiActivity, YouTube Music Settings, dialogs, or secondary activities).
 * - NEVER mutates paddingTop, topMargin, LayoutParams.height, minimumHeight, AppBarLayout scroll
 *   flags, or view visibility on app containers, and NEVER registers an OnPreDrawListener.
 * - Only configures transparent edge-to-edge window flags, silences android.R.id.statusBarBackground,
 *   and clears canvas-drawn status bar scrims on CoordinatorLayout / DrawerLayout /
 *   ScrimInsetsFrameLayout / AppBarLayout once settled (never during active scrolling).
 */
@SuppressWarnings({"unused", "deprecation"})
public final class TransparentStatusBarFilter {

    private static final int MAX_TREE_DEPTH = 18;
    private static final long SETTLED_SCAN_DELAY_MS = 220L;
    private static final long SCROLL_DEFER_MS = 350L;
    private static final long MIN_SCAN_INTERVAL_MS = 500L;

    private static volatile boolean idsResolved = false;
    private static int playerPageId = 0;
    private static int pivotBarId = 0;

    private static volatile boolean lifecycleRegistered = false;
    @Nullable private static volatile Class<?> mainActivityClass = null;

    private static final Set<View> hookedDecorViews =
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
                            silenceSystemStatusBarBackground(w, decor);
                            scheduleScrimSweep(new WeakReference<>(act), new WeakReference<>(w), decor);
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
        silenceSystemStatusBarBackground(window, decorView);

        if (!hookedDecorViews.add(decorView)) {
            return;
        }

        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final WeakReference<Window> winRef = new WeakReference<>(window);

        decorView.getViewTreeObserver().addOnScrollChangedListener(() -> {
            lastScrollMsByDecor.put(decorView, SystemClock.uptimeMillis());
        });

        decorView.getViewTreeObserver().addOnWindowFocusChangeListener(hasFocus -> {
            if (!hasFocus) return;
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null || pausedActivities.contains(act)) return;
            try {
                applyWindowTransparency(win, decorView);
                silenceSystemStatusBarBackground(win, decorView);
                scheduleScrimSweep(actRef, winRef, decorView);
            } catch (Throwable ignored) {}
        });

        decorView.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null || pausedActivities.contains(act)) return;
            try {
                scheduleScrimSweep(actRef, winRef, decorView);
            } catch (Throwable ignored) {}
        });

        decorView.post(() -> {
            Activity act = actRef.get();
            Window win = winRef.get();
            if (act == null || win == null) return;
            try {
                applyWindowTransparency(win, decorView);
                silenceSystemStatusBarBackground(win, decorView);
                runScrimSweep(act, win, decorView, true);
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
        } catch (Throwable ignored) {}
    }

    private static void silenceSystemStatusBarBackground(Window window, View decorView) {
        View sysStatusBg = decorView.findViewById(android.R.id.statusBarBackground);
        if (sysStatusBg == null) return;
        hideSystemStatusBarView(sysStatusBg);
        if (hookedSysStatusBgViews.add(sysStatusBg)) {
            final WeakReference<Window> winRef = new WeakReference<>(window);
            final WeakReference<View> decorRef = new WeakReference<>(decorView);
            sysStatusBg.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or_, ob) -> {
                try {
                    hideSystemStatusBarView(v);
                    Window w = winRef.get();
                    View d = decorRef.get();
                    if (w != null && d != null && w.getStatusBarColor() != Color.TRANSPARENT) {
                        w.setStatusBarColor(Color.TRANSPARENT);
                    }
                } catch (Throwable ignored) {}
            });
        }
    }

    private static void hideSystemStatusBarView(View v) {
        if (v.getAlpha() != 0f) v.setAlpha(0f);
        if (v.getBackground() != null) v.setBackground(null);
        if (v.getVisibility() != View.INVISIBLE) v.setVisibility(View.INVISIBLE);
    }

    private static void scheduleScrimSweep(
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
                scheduleScrimSweep(actRef, winRef, decorView);
                return;
            }
            try {
                runScrimSweep(act, win, decorView, false);
            } catch (Throwable ignored) {}
        };
        pendingScanByDecor.put(decorView, task);
        decorView.postDelayed(task, SETTLED_SCAN_DELAY_MS);
    }

    private static void runScrimSweep(Activity activity, Window window, View decorView, boolean force) {
        if (activity.isFinishing() || activity.isDestroyed() || !decorView.isAttachedToWindow()) return;
        long now = SystemClock.uptimeMillis();
        Long lastScan = lastScanMsByDecor.get(decorView);
        if (!force && lastScan != null && (now - lastScan) < MIN_SCAN_INTERVAL_MS) return;
        lastScanMsByDecor.put(decorView, now);

        if (window.getStatusBarColor() != Color.TRANSPARENT) {
            window.setStatusBarColor(Color.TRANSPARENT);
        }
        silenceSystemStatusBarBackground(window, decorView);

        View playerPage = (playerPageId != 0) ? decorView.findViewById(playerPageId) : null;
        View pivotBar = (pivotBarId != 0) ? decorView.findViewById(pivotBarId) : null;
        clearCanvasScrimsRecursive(decorView, playerPage, pivotBar, 0);
    }

    /**
     * Purely visual sweep: clears canvas-drawn status bar scrims without ever changing padding,
     * margins, layout params, or visibility.
     */
    private static void clearCanvasScrimsRecursive(
            View view, @Nullable View playerPage, @Nullable View pivotBar, int depth
    ) {
        if (view == null || depth > MAX_TREE_DEPTH || view.getVisibility() == View.GONE) return;
        if (view == playerPage || view == pivotBar) return;
        if (!(view instanceof ViewGroup vg)) return;

        Class<?> cls = vg.getClass();
        String clsName = cls.getName();
        if (clsName.startsWith("app.morphe.extension.music.patches.miniplayer.")) return;
        if (isSubclassOf(cls, "RecyclerView")) return;

        boolean isCoordinator = isSubclassOf(cls, "CoordinatorLayout");
        boolean isDrawer = isSubclassOf(cls, "DrawerLayout");
        boolean isScrimInsets = isSubclassOf(cls, "ScrimInsetsFrameLayout");
        boolean isAppBar = isSubclassOf(cls, "AppBarLayout");

        if (isCoordinator || isDrawer || isScrimInsets || isAppBar
                || isSubclassOf(cls, "CollapsingToolbarLayout")) {
            applyCachedStatusBarScrimMethods(vg, isAppBar, isScrimInsets);
        }
        if (isCoordinator) nullDeclaredDrawableFields(vg, "CoordinatorLayout");
        if (isDrawer) nullDeclaredDrawableFields(vg, "DrawerLayout");
        if (isScrimInsets) nullDeclaredDrawableFields(vg, "ScrimInsetsFrameLayout");
        if (isAppBar) nullDeclaredDrawableFields(vg, "AppBarLayout");

        for (int i = 0, count = vg.getChildCount(); i < count; i++) {
            clearCanvasScrimsRecursive(vg.getChildAt(i), playerPage, pivotBar, depth + 1);
        }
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
