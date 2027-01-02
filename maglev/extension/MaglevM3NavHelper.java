package app.morphe.extension.maglev.patches.m3nav;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.atomic.AtomicBoolean;

import app.southstar21.extension.shared.bar.BarKit;

/**
 * Entry point invoked by MaglevM3NavPatch bytecode hooks on MainApplication.onCreate()
 * and MainActivity.onCreate(Bundle). Initializes southstar21's BarKit, seeds Morphe Manager
 * patch option defaults once, and attaches MaglevNavBar.
 */
@SuppressWarnings("unused")
public final class MaglevM3NavHelper {
    private static final String LOG_TAG = "MaglevM3Nav";
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    static volatile boolean installCalled;
    static volatile boolean activityReadyCalled;
    static volatile String lastActivityName = "(none)";
    static volatile String lastErrorWhere;
    static volatile Throwable lastError;

    private MaglevM3NavHelper() {
    }

    static void recordError(String where, Throwable error) {
        lastErrorWhere = where;
        lastError = error;
        Log.e(LOG_TAG, where, error);
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static boolean defaultEnabled() {
        return true;
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String initialStyle() {
        return "expressive";
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String initialExpressiveBar() {
        return "0";
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String initialDynamicColor() {
        return "true";
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String initialIconStyle() {
        return "m3e";
    }

    public static void install(@Nullable Context context) {
        installCalled = true;
        if (!defaultEnabled() || context == null) return;
        try {
            Context appCtx = context.getApplicationContext();
            if (!(appCtx instanceof Application)) return;
            if (!INSTALLED.compareAndSet(false, true)) return;

            BarKit.init(appCtx, MaglevApp.INSTANCE);
            MaglevSettings.seedInitialDefaults(
                    appCtx,
                    initialStyle(),
                    initialExpressiveBar(),
                    initialDynamicColor(),
                    initialIconStyle()
            );

            Application app = (Application) appCtx;
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle savedInstanceState) {
                    // Do NOT attach here: Activity.onCreate dispatches this callback inside super.onCreate()
                    // BEFORE ReactActivityDelegate.loadApp() calls AppCompatActivity.setContentView(), which
                    // replaces android.R.id.content (ensureSubDecor) and calls removeAllViews() on it.
                }

                @Override
                public void onActivityStarted(@NonNull Activity activity) {
                    attachIfMain(activity);
                }

                @Override
                public void onActivityResumed(@NonNull Activity activity) {
                    MaglevNavBar bar = attachIfMain(activity);
                    if (bar != null) bar.scheduleBootScans();
                }

                @Override
                public void onActivityPaused(@NonNull Activity activity) {
                }

                @Override
                public void onActivityStopped(@NonNull Activity activity) {
                }

                @Override
                public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(@NonNull Activity activity) {
                    if (activity.getClass().getName().startsWith("com.maglev")) {
                        MaglevNavBar.destroy(activity);
                    }
                }
            });
            Log.i(LOG_TAG, "install() completed");
        } catch (Throwable t) {
            recordError("install()", t);
        }
    }

    public static void onActivityReady(@Nullable Activity activity) {
        activityReadyCalled = true;
        if (activity != null) lastActivityName = activity.getClass().getName();
        if (!defaultEnabled() || activity == null) return;
        try {
            BarKit.init(activity, MaglevApp.INSTANCE);
            MaglevSettings.seedInitialDefaults(
                    activity,
                    initialStyle(),
                    initialExpressiveBar(),
                    initialDynamicColor(),
                    initialIconStyle()
            );
            MaglevNavBar bar = attachIfMain(activity);
            if (bar != null) bar.scheduleBootScans();
        } catch (Throwable t) {
            recordError("onActivityReady()", t);
        }
    }

    @Nullable
    private static MaglevNavBar attachIfMain(Activity activity) {
        String name = activity.getClass().getName();
        lastActivityName = name;
        if (!name.startsWith("com.maglev")) return null;
        return MaglevNavBar.attach(activity);
    }
}
