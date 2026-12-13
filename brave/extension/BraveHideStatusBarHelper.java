package app.morphe.extension.brave.patches.hidestatusbar;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hides the Android status bar across Brave Browser activities while keeping the navigation bar
 * intact, handling display cutouts cleanly, reclaiming top status-bar space, and re-applying
 * whenever Brave exits fullscreen media or regains window focus.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class BraveHideStatusBarHelper {

    private static final String LOG_TAG = "BraveHideStatusBar";

    private static final String CUTOUT_SHORT_EDGES = "short_edges";
    private static final String CUTOUT_ALWAYS = "always";
    private static final String CUTOUT_DEFAULT = "default";

    private static final long ENFORCE_DEBOUNCE_MS = 120L;
    private static final long POST_APPLY_DELAY_MS = 150L;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final WeakHashMap<Window, WindowGuard> GUARDS = new WeakHashMap<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private BraveHideStatusBarHelper() {
    }

    // Patched at build time by BraveHideStatusBarPatch via returnEarly(...).
    private static boolean defaultEnabled() {
        return true;
    }

    // Patched at build time by BraveHideStatusBarPatch via returnEarly(...).
    private static String cutoutMode() {
        return CUTOUT_SHORT_EDGES;
    }

    // Patched at build time by BraveHideStatusBarPatch via returnEarly(...).
    private static boolean reclaimTopSpace() {
        return true;
    }

    // Patched at build time by BraveHideStatusBarPatch via returnEarly(...).
    private static boolean hideInCustomTabs() {
        return true;
    }

    // Patched at build time by BraveHideStatusBarPatch via returnEarly(...).
    private static boolean hideInSettings() {
        return true;
    }

    /**
     * Injection point: called from Brave's Application.onCreate().
     */
    public static void install(@Nullable Context context) {
        if (!defaultEnabled() || context == null) {
            return;
        }
        try {
            Context appContext = context.getApplicationContext();
            if (!(appContext instanceof Application)) {
                return;
            }
            if (!INSTALLED.compareAndSet(false, true)) {
                return;
            }
            Application application = (Application) appContext;
            application.registerActivityLifecycleCallbacks(new StatusBarLifecycleCallbacks());
        } catch (Throwable ex) {
            Log.e(LOG_TAG, "install failure", ex);
        }
    }

    /**
     * Injection point: called from Brave's ChromeTabbedActivity / BraveActivity / ChromeActivity
     * onCreate(Bundle) as a belt-and-suspenders entry point.
     */
    public static void onActivityReady(@Nullable Activity activity) {
        if (!defaultEnabled() || activity == null) {
            return;
        }
        try {
            install(activity.getApplicationContext());
            scheduleAttachAndApply(activity);
        } catch (Throwable ex) {
            Log.e(LOG_TAG, "onActivityReady failure", ex);
        }
    }

    private static void scheduleAttachAndApply(Activity activity) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            attachAndApply(activity);
        } else {
            WeakReference<Activity> ref = new WeakReference<>(activity);
            MAIN_HANDLER.post(() -> {
                Activity target = ref.get();
                if (target != null) {
                    attachAndApply(target);
                }
            });
        }
    }

    private static void attachAndApply(Activity activity) {
        if (!shouldApplyToActivity(activity)) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        applyToWindow(activity, window);

        WindowGuard guard = GUARDS.get(window);
        if (guard == null) {
            guard = new WindowGuard(activity, window);
            GUARDS.put(window, guard);
            guard.attach();
        }

        // Run one extra pass after Brave finishes inflating its root layout / EdgeToEdge setup.
        View decorView = window.peekDecorView();
        if (decorView != null) {
            WeakReference<Activity> activityRef = new WeakReference<>(activity);
            decorView.post(() -> {
                Activity current = activityRef.get();
                if (current != null && shouldApplyToActivity(current)) {
                    Window w = current.getWindow();
                    if (w != null) {
                        applyToWindow(current, w);
                    }
                }
            });
        }
    }

    private static void detachWindow(Activity activity) {
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        WindowGuard guard = GUARDS.remove(window);
        if (guard != null) {
            guard.detach();
        }
    }

    private static boolean shouldApplyToActivity(Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        if (activity.isInPictureInPictureMode()) {
            return false;
        }
        String className = activity.getClass().getName();
        if (!hideInCustomTabs() && className.contains("CustomTab")) {
            return false;
        }
        if (!hideInSettings()
                && (className.contains("SettingsActivity") || className.contains("Preferences"))) {
            return false;
        }
        return true;
    }

    private static void applyToWindow(Activity activity, Window window) {
        if (!shouldApplyToActivity(activity)) {
            return;
        }
        View decorView = window.getDecorView();
        if (decorView == null) {
            return;
        }

        applyDisplayCutoutMode(window);
        applyTransparentStatusBarScrim(window);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            applyHideStatusBarApi30(window);
        } else {
            applyHideStatusBarLegacy(window, decorView);
        }

        if (reclaimTopSpace()) {
            suppressStatusBarScrimAndTopPadding(decorView);
        }
    }

    private static void applyDisplayCutoutMode(Window window) {
        String mode = cutoutMode();
        if (CUTOUT_DEFAULT.equals(mode)) {
            return;
        }
        final int desiredCutoutMode;
        if (CUTOUT_ALWAYS.equals(mode) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            desiredCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else {
            desiredCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        WindowManager.LayoutParams lp = window.getAttributes();
        if (lp != null && lp.layoutInDisplayCutoutMode != desiredCutoutMode) {
            lp.layoutInDisplayCutoutMode = desiredCutoutMode;
            window.setAttributes(lp);
        }
    }

    private static void applyTransparentStatusBarScrim(Window window) {
        if (window.getStatusBarColor() != Color.TRANSPARENT) {
            window.setStatusBarColor(Color.TRANSPARENT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && window.isStatusBarContrastEnforced()) {
            window.setStatusBarContrastEnforced(false);
        }
    }

    private static void applyHideStatusBarApi30(Window window) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return;
        }
        WindowManager.LayoutParams lp = window.getAttributes();
        if (lp != null && (lp.flags & WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN) != 0) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN);
        }
        WindowInsetsController controller = window.getInsetsController();
        if (controller != null) {
            controller.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsets.Type.statusBars());
        }
    }

    private static void applyHideStatusBarLegacy(Window window, View decorView) {
        WindowManager.LayoutParams lp = window.getAttributes();
        if (lp != null) {
            if ((lp.flags & WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN) != 0) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN);
            }
            if ((lp.flags & WindowManager.LayoutParams.FLAG_FULLSCREEN) == 0) {
                window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            }
        }
        final int currentVis = decorView.getSystemUiVisibility();
        final int desiredVis = currentVis
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
        if (desiredVis != currentVis) {
            decorView.setSystemUiVisibility(desiredVis);
        }
    }

    private static void suppressStatusBarScrimAndTopPadding(View decorView) {
        View scrim = decorView.findViewById(android.R.id.statusBarBackground);
        if (scrim != null && scrim.getAlpha() != 0f) {
            scrim.setAlpha(0f);
        }
        if (decorView.getPaddingTop() > 0) {
            decorView.setPadding(
                    decorView.getPaddingLeft(),
                    0,
                    decorView.getPaddingRight(),
                    decorView.getPaddingBottom());
        }
        View content = decorView.findViewById(android.R.id.content);
        if (content != null && content.getPaddingTop() > 0) {
            content.setPadding(
                    content.getPaddingLeft(),
                    0,
                    content.getPaddingRight(),
                    content.getPaddingBottom());
        }
    }

    private static boolean isStatusBarCurrentlyVisible(View decorView) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsets insets = decorView.getRootWindowInsets();
            return insets != null && insets.isVisible(WindowInsets.Type.statusBars());
        }
        return (decorView.getSystemUiVisibility() & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0;
    }

    private static boolean hasResidualTopScrimOrPadding(View decorView) {
        if (decorView.getPaddingTop() > 0) {
            return true;
        }
        View content = decorView.findViewById(android.R.id.content);
        if (content != null && content.getPaddingTop() > 0) {
            return true;
        }
        View scrim = decorView.findViewById(android.R.id.statusBarBackground);
        return scrim != null && scrim.getVisibility() == View.VISIBLE && scrim.getAlpha() > 0f;
    }

    private static final class StatusBarLifecycleCallbacks
            implements Application.ActivityLifecycleCallbacks {

        @Override
        public void onActivityCreated(Activity activity, @Nullable Bundle savedInstanceState) {
            try {
                attachAndApply(activity);
            } catch (Throwable ex) {
                Log.e(LOG_TAG, "onActivityCreated failure", ex);
            }
        }

        @Override
        public void onActivityStarted(Activity activity) {
            try {
                attachAndApply(activity);
            } catch (Throwable ex) {
                Log.e(LOG_TAG, "onActivityStarted failure", ex);
            }
        }

        @Override
        public void onActivityResumed(Activity activity) {
            try {
                attachAndApply(activity);
                // Delayed follow-up for Chromium post-resume layout / fullscreen transitions.
                WeakReference<Activity> ref = new WeakReference<>(activity);
                MAIN_HANDLER.postDelayed(() -> {
                    Activity current = ref.get();
                    if (current != null && shouldApplyToActivity(current)) {
                        Window window = current.getWindow();
                        if (window != null) {
                            applyToWindow(current, window);
                        }
                    }
                }, POST_APPLY_DELAY_MS);
            } catch (Throwable ex) {
                Log.e(LOG_TAG, "onActivityResumed failure", ex);
            }
        }

        @Override
        public void onActivityPaused(Activity activity) {
        }

        @Override
        public void onActivityStopped(Activity activity) {
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
            try {
                detachWindow(activity);
            } catch (Throwable ex) {
                Log.e(LOG_TAG, "onActivityDestroyed failure", ex);
            }
        }
    }

    private static final class WindowGuard
            implements View.OnAttachStateChangeListener,
            ViewTreeObserver.OnWindowFocusChangeListener,
            ViewTreeObserver.OnGlobalLayoutListener {

        private final WeakReference<Activity> activityRef;
        private final WeakReference<Window> windowRef;
        private boolean treeListenersAttached;
        private long lastEnforceUptimeMs;

        WindowGuard(Activity activity, Window window) {
            this.activityRef = new WeakReference<>(activity);
            this.windowRef = new WeakReference<>(window);
        }

        void attach() {
            Window window = windowRef.get();
            if (window == null) {
                return;
            }
            View decorView = window.getDecorView();
            if (decorView == null) {
                return;
            }
            decorView.addOnAttachStateChangeListener(this);
            attachTreeListeners(decorView);
        }

        void detach() {
            Window window = windowRef.get();
            if (window == null) {
                return;
            }
            View decorView = window.peekDecorView();
            if (decorView == null) {
                return;
            }
            decorView.removeOnAttachStateChangeListener(this);
            detachTreeListeners(decorView);
        }

        private void attachTreeListeners(View decorView) {
            if (treeListenersAttached) {
                return;
            }
            ViewTreeObserver observer = decorView.getViewTreeObserver();
            if (observer != null && observer.isAlive()) {
                observer.addOnWindowFocusChangeListener(this);
                observer.addOnGlobalLayoutListener(this);
                treeListenersAttached = true;
            }
        }

        private void detachTreeListeners(View decorView) {
            if (!treeListenersAttached) {
                return;
            }
            ViewTreeObserver observer = decorView.getViewTreeObserver();
            if (observer != null && observer.isAlive()) {
                observer.removeOnWindowFocusChangeListener(this);
                observer.removeOnGlobalLayoutListener(this);
            }
            treeListenersAttached = false;
        }

        @Override
        public void onViewAttachedToWindow(View v) {
            try {
                attachTreeListeners(v);
                Activity activity = activityRef.get();
                Window window = windowRef.get();
                if (activity != null && window != null) {
                    applyToWindow(activity, window);
                }
            } catch (Throwable ex) {
                Log.e(LOG_TAG, "onViewAttachedToWindow failure", ex);
            }
        }

        @Override
        public void onViewDetachedFromWindow(View v) {
            try {
                detachTreeListeners(v);
            } catch (Throwable ex) {
                Log.e(LOG_TAG, "onViewDetachedFromWindow failure", ex);
            }
        }

        @Override
        public void onWindowFocusChanged(boolean hasFocus) {
            if (!hasFocus) {
                return;
            }
            try {
                Activity activity = activityRef.get();
                Window window = windowRef.get();
                if (activity != null && window != null) {
                    applyToWindow(activity, window);
                }
            } catch (Throwable ex) {
                Log.e(LOG_TAG, "onWindowFocusChanged failure", ex);
            }
        }

        @Override
        public void onGlobalLayout() {
            try {
                Activity activity = activityRef.get();
                Window window = windowRef.get();
                if (activity == null || window == null || !shouldApplyToActivity(activity)) {
                    return;
                }
                View decorView = window.peekDecorView();
                if (decorView == null) {
                    return;
                }
                final boolean needsHide = isStatusBarCurrentlyVisible(decorView);
                final boolean needsReclaim =
                        reclaimTopSpace() && hasResidualTopScrimOrPadding(decorView);
                if (!needsHide && !needsReclaim) {
                    return;
                }
                final long now = SystemClock.uptimeMillis();
                if (now - lastEnforceUptimeMs < ENFORCE_DEBOUNCE_MS) {
                    return;
                }
                lastEnforceUptimeMs = now;
                applyToWindow(activity, window);
            } catch (Throwable ex) {
                Log.e(LOG_TAG, "onGlobalLayout failure", ex);
            }
        }
    }
}
