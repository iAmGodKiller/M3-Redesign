package app.morphe.extension.maglev.patches.m3nav;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;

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
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private MaglevM3NavHelper() {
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
    private static boolean initialDynamicColor() {
        return true;
    }

    // Patched at build time by MaglevM3NavPatch via returnEarly(...).
    private static String initialIconStyle() {
        return "m3e";
    }

    public static void install(@Nullable Context context) {
        if (!defaultEnabled() || context == null) return;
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
                attachIfMain(activity);
            }

            @Override
            public void onActivityStarted(@NonNull Activity activity) {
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
    }

    public static void onActivityReady(@Nullable Activity activity) {
        if (!defaultEnabled() || activity == null) return;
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
    }

    @Nullable
    private static MaglevNavBar attachIfMain(Activity activity) {
        String name = activity.getClass().getName();
        if (!name.startsWith("com.maglev")) return null;
        return MaglevNavBar.attach(activity);
    }
}
