package app.morphe.extension.youtube.patches.fullscreen;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.ActionMode;
import android.view.KeyEvent;
import android.view.KeyboardShortcutGroup;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SearchEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.AdapterView;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.RadioButton;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import app.morphe.extension.shared.Logger;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Orchestrates YouTube's "Unified menus" patch:
 *
 * 1. Observes taps on the watch action bar's three-dot ("•••") overflow button (and optionally
 *    the player settings gear button).
 * 2. Invisibly harvests live rows (titles, right-side values like "1080p" / "1.0" / "Off",
 *    live switch ON/OFF and disabled states, native dividers, real 24dp icons, and Elements tap
 *    handlers) across:
 *      - Menu A: Watch action-bar three-dot overflow (Save, Report, etc.)
 *      - Menu B: Player overlay settings (Add to Morphe queue, Video effect, Quality,
 *                Playback speed, Captions, Lock screen, On-the-go, etc.)
 *      - Menu C: Flattened "More" / Additional settings submenu (Loop video, Ambient mode,
 *                Stable volume, Sleep timer, etc.)
 * 3. Presents everything in one clean YouTube-styled bottom sheet ({@link YouTubeUnifiedMenusSheet}).
 * 4. Executes clicked rows cleanly — toggling switches in-place without closing the unified sheet,
 *    or dismissing and opening the corresponding native YouTube picker / action seamlessly.
 */
@SuppressWarnings("unused")
public final class YouTubeUnifiedMenusHelper {

    // Verified from YouTube Elements protobufs (language-independent).
    private static final byte[] ADDITIONAL_SETTINGS_FIELD_TAG = new byte[]{
            (byte) 0x9A, (byte) 0xC6, (byte) 0xCE, (byte) 0xFF, 0x0D
    };
    private static final byte[] ADDITIONAL_SETTINGS_TOKEN =
            "additional_settings".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SLEEP_TIMER_SHEET_TOKEN =
            "sleep_timer_sheet_content".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SLEEP_TIMER_GENERIC_TOKEN =
            "sleep_timer".getBytes(StandardCharsets.US_ASCII);

    private static final String[] OVERFLOW_BUTTON_ID_NAMES = {
            "player_overflow_button",
            "settings_button",
            "player_settings_button",
            "overflow_button"
    };

    private static final String[] ADDITIONAL_SETTINGS_RES_NAMES = {
            "additional_settings",
            "additional_settings_title",
            "settings_additional_settings",
            "more_settings",
            "overflow_additional_settings",
            "overflow_more_settings",
            "player_overflow_additional_settings",
            "player_additional_settings"
    };

    private static final String[] FALLBACK_MORE_LABELS = {
            "more",
            "additional settings",
            "more settings",
            "configuración adicional",
            "ajustes adicionales",
            "más",
            "paramètres supplémentaires",
            "plus",
            "weitere einstellungen",
            "mehr",
            "configurações adicionais",
            "mais",
            "अतिरिक्त सेटिंग",
            "और",
            "その他の設定",
            "その他",
            "추가 설정",
            "더보기",
            "дополнительные настройки",
            "ещё",
            "altre impostazioni",
            "altro",
            "setelan tambahan",
            "lainnya",
            "ek ayarlar",
            "diğer",
            "إعدادات إضافية",
            "المزيد",
            "dodatkowe ustawienia",
            "więcej",
            "aanvullende instellingen",
            "meer",
            "cài đặt bổ sung",
            "thêm",
            "การตั้งค่าเพิ่มเติม",
            "เพิ่มเติม",
            "其他设置",
            "更多",
            "其他設定"
    };

    // Feed-card-only / non-action-bar labels used to reject wrong bottom sheets cleanly.
    private static final String[] REJECT_MENU_A_LABELS = {
            "not interested",
            "don't recommend channel",
            "do not recommend channel",
            "play next in queue",
            "save to watch later",
            "remove from watch history",
            "why this ad",
            "copy link",
            "quality",
            "playback speed",
            "loop video",
            "ambient mode",
            "stable volume",
            "sleep timer",
            "lock screen",
            "higher picture quality",
            "data saver",
            "sexual content",
            "violent or repulsive",
            "hateful or abusive",
            "harassment or bullying",
            "harmful or dangerous",
            "spam or misleading",
            "1080p",
            "720p",
            "480p",
            "360p"
    };

    private static final String[] KNOWN_PLAYER_SETTINGS_KEYWORDS = {
            "quality",
            "playback speed",
            "speed",
            "captions",
            "subtitles",
            "lock screen",
            "loop video",
            "ambient mode",
            "stable volume",
            "sleep timer",
            "additional settings",
            "more",
            "video effect",
            "on-the-go",
            "audio track",
            "morphe queue",
            "calidad",
            "velocidad",
            "qualité",
            "vitesse",
            "qualität",
            "geschwindigkeit",
            "画質",
            "再生速度",
            "화질",
            "재생 속도",
            "качество",
            "скорость"
    };

    private static final String[] KNOWN_SWITCH_KEYWORDS = {
            "loop video",
            "ambient mode",
            "stable volume",
            "cinematic lighting",
            "voice boost",
            "single loop",
            "auto-dubbing",
            "annotations"
    };

    private static final String[] KNOWN_CHEVRON_KEYWORDS = {
            "quality",
            "playback speed",
            "sleep timer",
            "audio track",
            "captions",
            "subtitles"
    };

    private static final String[] NON_OVERFLOW_ACTION_BUTTON_LABELS = {
            "like",
            "dislike",
            "share",
            "subscribe",
            "subscribed",
            "unsubscribe",
            "join",
            "download",
            "clip",
            "remix",
            "thanks",
            "super thanks",
            "ask",
            "comment",
            "comments",
            "description",
            "chapters",
            "save"
    };

    // State machine states
    private static final int STATE_IDLE = 0;
    private static final int STATE_HARVEST_A = 1;
    private static final int STATE_HARVEST_B = 2;
    private static final int STATE_HARVEST_C = 3;
    private static final int STATE_REPLAY_A = 4;
    private static final int STATE_REPLAY_B = 5;
    private static final int STATE_REPLAY_C_NAV = 6;
    private static final int STATE_REPLAY_C_CLICK = 7;
    private static final int STATE_REPLAY_SETTLE = 8;
    private static final int STATE_REPLAY_TOGGLE_B = 9;
    private static final int STATE_REPLAY_TOGGLE_C = 10;

    // Touch classification zones
    private static final int TAP_ZONE_OTHER = 0;
    private static final int TAP_ZONE_WATCH_ACTION_BAR = 1;
    private static final int TAP_ZONE_PLAYER_OVERLAY = 2;

    // Timings
    private static final long TAP_INTERCEPT_WINDOW_MS = 1000L;
    private static final long POLL_INTERVAL_MS = 28L;
    private static final long HARVEST_HARD_TIMEOUT_MS = 1250L;
    private static final long REPLAY_HARD_TIMEOUT_MS = 1050L;
    private static final long REPLAY_SETTLE_DELAY_MS = 160L;
    private static final long TOGGLE_DISMISS_DELAY_MS = 125L;
    private static final long DIRECT_EXEC_VERIFY_DELAY_MS = 240L;
    private static final long BYPASS_WINDOW_MS = 450L;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile boolean patchEnabled = false;
    private static volatile boolean lifecycleRegistered = false;
    private static volatile boolean stringsResolved = false;

    private static volatile WeakReference<Activity> currentActivityRef = new WeakReference<>(null);
    private static final WeakHashMap<View, Boolean> hookedGearHideViews = new WeakHashMap<>();

    // Localized "More" / "Additional settings" labels
    private static final List<String> moreRowLabels = new ArrayList<>();

    // Recent tap tracking
    private static volatile int lastTapZone = TAP_ZONE_OTHER;
    private static volatile long lastTapUptimeMs = 0L;
    private static volatile float lastActionBarTapRawX = -1f;
    private static volatile float lastActionBarTapRawY = -1f;
    private static volatile WeakReference<View> lastActionBarTapViewRef = new WeakReference<>(null);
    private static volatile long bypassUnifiedUntilMs = 0L;

    // Active unified sheet dialog
    private static volatile WeakReference<Dialog> activeUnifiedSheetRef = new WeakReference<>(null);
    private static volatile boolean unifiedSheetShowing = false;

    // State machine runtime fields
    private static volatile int state = STATE_IDLE;
    private static long stateStartMs = 0L;
    private static int pollCount = 0;
    private static boolean harvestStartedFromPlayerGear = false;
    private static boolean sawInitialRowsA = false;
    private static boolean sawInitialRowsB = false;
    private static boolean sawInitialRowsC = false;
    private static boolean moreTriggeredInHarvest = false;
    private static boolean moreTriggeredInReplay = false;

    private static final List<YouTubeUnifiedMenusSheet.MenuEntry> harvestedMenuA = new ArrayList<>();
    private static final List<YouTubeUnifiedMenusSheet.MenuEntry> harvestedMenuB = new ArrayList<>();
    private static final List<YouTubeUnifiedMenusSheet.MenuEntry> harvestedMenuC = new ArrayList<>();
    private static final Set<String> menuBSignature = new HashSet<>();
    private static final Set<String> replayPreClickSignature = new HashSet<>();

    @Nullable
    private static YouTubeUnifiedMenusSheet.MenuEntry pendingReplayEntry = null;
    private static WeakReference<Object> capturedMoreHandlerRef = new WeakReference<>(null);
    private static WeakReference<Object> capturedSleepTimerHandlerRef = new WeakReference<>(null);

    // Observed dialogs & popups
    private static WeakReference<Dialog> lastObservedDialogRef = new WeakReference<>(null);
    private static WeakReference<PopupWindow> lastObservedPopupRef = new WeakReference<>(null);
    private static volatile long lastFlyoutEventMs = 0L;

    // Cloaking references
    private static WeakReference<Dialog> cloakedDialogRef = new WeakReference<>(null);
    private static WeakReference<PopupWindow> cloakedPopupRef = new WeakReference<>(null);
    private static float savedDimAmount = -1f;
    private static boolean savedNotFocusableFlag = false;

    // Active scheduled runnables
    @Nullable
    private static Runnable activePollRunnable = null;
    @Nullable
    private static Runnable activeTimeoutRunnable = null;
    @Nullable
    private static Runnable activeSettleRunnable = null;

    // Cached ElementsTapHandler reflection handles
    private static volatile Class<?> cachedTapHandlerClass = null;
    private static volatile Method cachedTapInvokeMethod = null;
    private static volatile Field cachedCommandHolderField = null;
    private static volatile Method cachedCommandHolderGetter = null;
    private static volatile boolean cachedCommandFieldIsDirect = false;
    private static volatile Method cachedProtoToByteArrayMethod = null;

    private YouTubeUnifiedMenusHelper() {
    }

    // -------------------------------------------------------------------------
    // Patch entry points
    // -------------------------------------------------------------------------

    /**
     * Hooked at index 0 of YouTube's MainActivity.onCreate(Bundle).
     */
    public static void onUnifiedMenusPatchEnabled(@Nullable Activity activity) {
        patchEnabled = true;
        if (activity == null) {
            return;
        }
        currentActivityRef = new WeakReference<>(activity);
        resolveLocalizedLabelsOnce(activity);
        registerLifecycleOnce(activity);
        MAIN_HANDLER.post(() -> {
            installWindowTouchObserver(activity);
            syncPlayerGearHiding(activity);
        });
    }

    private static boolean isActive() {
        return patchEnabled && YouTubeAddonSettings.UNIFIED_MENUS_ENABLED.get();
    }

    /**
     * Live-updates state when the user changes Unified Menus settings in Morphe Settings.
     */
    public static void refreshFromSettings() {
        MAIN_HANDLER.post(() -> {
            if (!isActive()) {
                resetStateMachine(true);
                dismissUnifiedSheetQuietly();
            }
            Activity act = currentActivityRef.get();
            if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                if (isActive()) {
                    installWindowTouchObserver(act);
                }
                syncPlayerGearHiding(act);
            }
        });
    }

    /**
     * Hooked right before every return-object in BaseBottomSheetDialogFragment.onCreateDialog(Bundle).
     */
    public static void onBottomSheetDialogCreated(@Nullable Dialog dialog) {
        if (!isActive() || dialog == null) {
            return;
        }
        if (dialog == activeUnifiedSheetRef.get()) {
            return;
        }
        if (YouTubeSleepTimerHelper.isAutomationActive()) {
            return;
        }

        lastObservedDialogRef = new WeakReference<>(dialog);
        lastFlyoutEventMs = SystemClock.uptimeMillis();

        int curState = state;
        if (curState == STATE_IDLE) {
            if (unifiedSheetShowing || SystemClock.uptimeMillis() < bypassUnifiedUntilMs) {
                return;
            }
            long sinceTap = SystemClock.uptimeMillis() - lastTapUptimeMs;
            if (sinceTap > TAP_INTERCEPT_WINDOW_MS) {
                return;
            }
            Activity act = currentActivityRef.get();
            if (act == null || act.isFinishing() || act.isDestroyed() || !isWatchPageExpanded(act)) {
                return;
            }

            if (lastTapZone == TAP_ZONE_WATCH_ACTION_BAR) {
                beginHarvestFromMenuA(dialog);
            } else if (lastTapZone == TAP_ZONE_PLAYER_OVERLAY
                    && YouTubeAddonSettings.UNIFIED_MENUS_UNIFY_PLAYER_GEAR.get()) {
                beginHarvestFromMenuB(dialog, null);
            }
            return;
        }

        if (curState == STATE_REPLAY_SETTLE) {
            // A brand-new native picker sheet (Quality, Playback speed, Save, Report, Sleep timer, etc.)
            // opened as the result of clicking an item in our Unified Menu! Reveal it and clean up!
            MAIN_HANDLER.post(() -> onReplayTargetSheetOpened(dialog, null));
            return;
        }

        if (curState == STATE_HARVEST_B
                || curState == STATE_HARVEST_C
                || curState == STATE_REPLAY_A
                || curState == STATE_REPLAY_B
                || curState == STATE_REPLAY_C_NAV
                || curState == STATE_REPLAY_C_CLICK
                || curState == STATE_REPLAY_TOGGLE_B
                || curState == STATE_REPLAY_TOGGLE_C) {
            boolean keepSheetFocused = (curState == STATE_REPLAY_TOGGLE_B || curState == STATE_REPLAY_TOGGLE_C);
            cloakDialog(dialog, keepSheetFocused);
            schedulePoll(dialog, null);
        }
    }

    /**
     * Hooked right before PopupWindow.setOnDismissListener(...) for landscape / tablet flyouts.
     */
    public static void onPopupWindowFlyoutCreated(@Nullable PopupWindow popupWindow) {
        if (!isActive() || popupWindow == null) {
            return;
        }
        if (YouTubeSleepTimerHelper.isAutomationActive()) {
            return;
        }

        lastObservedPopupRef = new WeakReference<>(popupWindow);
        lastFlyoutEventMs = SystemClock.uptimeMillis();

        int curState = state;
        if (curState == STATE_IDLE) {
            if (unifiedSheetShowing || SystemClock.uptimeMillis() < bypassUnifiedUntilMs) {
                return;
            }
            long sinceTap = SystemClock.uptimeMillis() - lastTapUptimeMs;
            if (sinceTap <= TAP_INTERCEPT_WINDOW_MS
                    && lastTapZone == TAP_ZONE_PLAYER_OVERLAY
                    && YouTubeAddonSettings.UNIFIED_MENUS_UNIFY_PLAYER_GEAR.get()) {
                Activity act = currentActivityRef.get();
                if (act != null && !act.isFinishing() && !act.isDestroyed() && isWatchPageExpanded(act)) {
                    beginHarvestFromMenuB(null, popupWindow);
                }
            }
            return;
        }

        if (curState == STATE_REPLAY_SETTLE) {
            MAIN_HANDLER.post(() -> onReplayTargetSheetOpened(null, popupWindow));
            return;
        }

        if (curState == STATE_HARVEST_B
                || curState == STATE_HARVEST_C
                || curState == STATE_REPLAY_B
                || curState == STATE_REPLAY_C_NAV
                || curState == STATE_REPLAY_C_CLICK
                || curState == STATE_REPLAY_TOGGLE_B
                || curState == STATE_REPLAY_TOGGLE_C) {
            cloakPopupWindow(popupWindow);
            MAIN_HANDLER.post(() -> {
                if (state != STATE_IDLE && state != STATE_REPLAY_SETTLE) {
                    cloakPopupWindow(popupWindow);
                    schedulePoll(null, popupWindow);
                }
            });
        }
    }

    /**
     * Hooked at the end of YouTube's ElementsTapHandler constructor.
     * Zero-overhead O(1) no-op when STATE_IDLE.
     */
    public static void onElementsTapHandlerCreated(@Nullable Object tapHandler) {
        if (!isActive() || tapHandler == null) {
            return;
        }
        int curState = state;
        if (curState == STATE_IDLE || curState == STATE_REPLAY_SETTLE) {
            return;
        }
        try {
            byte[] cmdBytes = extractTapHandlerCommandBytes(tapHandler);
            if (cmdBytes == null || cmdBytes.length == 0) {
                return;
            }
            if (isAdditionalSettingsCommandBytes(cmdBytes)) {
                capturedMoreHandlerRef = new WeakReference<>(tapHandler);
            } else if (isSleepTimerCommandBytes(cmdBytes)) {
                capturedSleepTimerHandlerRef = new WeakReference<>(tapHandler);
            }
        } catch (RuntimeException e) {
            Logger.printDebug(() -> "UnifiedMenus ElementsTapHandler inspection failed: " + e.getMessage());
        }
    }

    /**
     * Hooked at index 0 of YouTube's CommandRouter executeCommand(Command, Map).
     * Reserved for future command-level hooks; strictly no-op in idle state.
     */
    public static void onCommandExecuted(
            @Nullable Object router,
            @Nullable Object command,
            @Nullable Map<?, ?> context
    ) {
        // Currently ElementsTapHandler + cloaked row replay covers all menus cleanly.
    }

    // -------------------------------------------------------------------------
    // Harvest Pipeline: Menu A -> Menu B -> Menu C -> Unified Sheet
    // -------------------------------------------------------------------------

    private static void beginHarvestFromMenuA(Dialog dialogA) {
        resetStateMachine(false);
        state = STATE_HARVEST_A;
        stateStartMs = SystemClock.uptimeMillis();
        pollCount = 0;
        harvestStartedFromPlayerGear = false;
        sawInitialRowsA = false;
        sawInitialRowsB = false;
        sawInitialRowsC = false;
        moreTriggeredInHarvest = false;
        harvestedMenuA.clear();
        harvestedMenuB.clear();
        harvestedMenuC.clear();
        menuBSignature.clear();
        capturedMoreHandlerRef = new WeakReference<>(null);
        capturedSleepTimerHandlerRef = new WeakReference<>(null);

        cloakDialog(dialogA, false);
        armHardTimeout(HARVEST_HARD_TIMEOUT_MS, true);
        schedulePoll(dialogA, null);
    }

    private static void beginHarvestFromMenuB(@Nullable Dialog dialogB, @Nullable PopupWindow popupB) {
        resetStateMachine(false);
        state = STATE_HARVEST_B;
        stateStartMs = SystemClock.uptimeMillis();
        pollCount = 0;
        harvestStartedFromPlayerGear = true;
        sawInitialRowsA = false;
        sawInitialRowsB = false;
        sawInitialRowsC = false;
        moreTriggeredInHarvest = false;
        harvestedMenuA.clear();
        harvestedMenuB.clear();
        harvestedMenuC.clear();
        menuBSignature.clear();
        capturedMoreHandlerRef = new WeakReference<>(null);
        capturedSleepTimerHandlerRef = new WeakReference<>(null);

        if (dialogB != null) {
            cloakDialog(dialogB, false);
        }
        if (popupB != null) {
            cloakPopupWindow(popupB);
        }
        armHardTimeout(HARVEST_HARD_TIMEOUT_MS, true);
        MAIN_HANDLER.post(() -> {
            if (state == STATE_HARVEST_B) {
                if (popupB != null) {
                    cloakPopupWindow(popupB);
                }
                schedulePoll(dialogB, popupB);
            }
        });
    }

    private static void transitionHarvestAToB(@Nullable Dialog dialogA) {
        dismissQuietly(dialogA);
        clearCloakedDialogRef(dialogA);

        Activity act = currentActivityRef.get();
        View overflowBtn = (act != null) ? findPlayerOverflowButton(act) : null;
        if (!YouTubeAddonSettings.UNIFIED_MENUS_INCLUDE_PLAYER.get() || overflowBtn == null) {
            assembleAndShowUnifiedSheet();
            return;
        }

        state = STATE_HARVEST_B;
        pollCount = 0;
        sawInitialRowsB = false;
        moreTriggeredInHarvest = false;
        capturedMoreHandlerRef = new WeakReference<>(null);

        final long beforeEventMs = lastFlyoutEventMs;
        boolean clicked = overflowBtn.performClick();
        if (!clicked) {
            dispatchSyntheticTap(overflowBtn);
        }

        // Fallback in case YouTube reused an existing Dialog or PopupWindow instance
        MAIN_HANDLER.postDelayed(() -> {
            if (state != STATE_HARVEST_B || lastFlyoutEventMs != beforeEventMs) {
                return;
            }
            Dialog existingDlg = lastObservedDialogRef.get();
            if (existingDlg != null && existingDlg != dialogA && existingDlg.isShowing()) {
                cloakDialog(existingDlg, false);
                schedulePoll(existingDlg, null);
                return;
            }
            PopupWindow existingPopup = lastObservedPopupRef.get();
            if (existingPopup != null && existingPopup.isShowing()) {
                cloakPopupWindow(existingPopup);
                schedulePoll(null, existingPopup);
                return;
            }
            // If player settings failed to open, still show Menu A cleanly.
            assembleAndShowUnifiedSheet();
        }, 120L);
    }

    private static void transitionHarvestBToC(
            @Nullable Dialog dialogB,
            @Nullable PopupWindow popupB,
            @Nullable ExtractedRow moreRow
    ) {
        Object moreHandler = capturedMoreHandlerRef.get();
        if (!YouTubeAddonSettings.UNIFIED_MENUS_FLATTEN_MORE.get()
                || (moreHandler == null && moreRow == null)) {
            dismissQuietly(dialogB);
            dismissQuietly(popupB);
            clearCloakedDialogRef(dialogB);
            clearCloakedPopupRef(popupB);
            assembleAndShowUnifiedSheet();
            return;
        }

        moreTriggeredInHarvest = true;
        state = STATE_HARVEST_C;
        pollCount = 0;
        sawInitialRowsC = false;

        boolean invoked = false;
        if (moreHandler != null) {
            invoked = invokeElementsTapHandler(moreHandler, moreRow != null ? moreRow.clickTarget : null);
        }
        if (!invoked && moreRow != null) {
            clickExtractedRow(moreRow);
        }

        // Continue polling the same dialog/popup in case Menu C replaces Menu B in-place;
        // if a new Dialog/PopupWindow opens, onBottomSheetDialogCreated will switch polling to it.
        schedulePoll(dialogB, popupB);
    }

    private static void finishHarvestAndShow(@Nullable Dialog activeDialog, @Nullable PopupWindow activePopup) {
        dismissQuietly(activeDialog);
        dismissQuietly(activePopup);
        Dialog cloakedDlg = cloakedDialogRef.get();
        if (cloakedDlg != null && cloakedDlg != activeDialog) {
            dismissQuietly(cloakedDlg);
        }
        PopupWindow cloakedPopup = cloakedPopupRef.get();
        if (cloakedPopup != null && cloakedPopup != activePopup) {
            dismissQuietly(cloakedPopup);
        }
        clearCloakedDialogRef(activeDialog);
        clearCloakedDialogRef(cloakedDlg);
        clearCloakedPopupRef(activePopup);
        clearCloakedPopupRef(cloakedPopup);

        assembleAndShowUnifiedSheet();
    }

    private static void assembleAndShowUnifiedSheet() {
        stopPollAndTimeout();
        state = STATE_IDLE;

        Activity act = currentActivityRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            recycleHarvestedBitmaps();
            return;
        }

        boolean playerFirst = "PLAYER_FIRST".equals(YouTubeAddonSettings.UNIFIED_MENUS_SECTION_ORDER.get());
        List<YouTubeUnifiedMenusSheet.MenuEntry> combined = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        if (playerFirst) {
            appendSection(combined, seenKeys, harvestedMenuB, false);
            appendSection(combined, seenKeys, harvestedMenuC, !combined.isEmpty());
            appendSection(combined, seenKeys, harvestedMenuA, !combined.isEmpty());
        } else {
            appendSection(combined, seenKeys, harvestedMenuA, false);
            appendSection(combined, seenKeys, harvestedMenuB, !combined.isEmpty());
            appendSection(combined, seenKeys, harvestedMenuC, !combined.isEmpty());
        }

        harvestedMenuA.clear();
        harvestedMenuB.clear();
        harvestedMenuC.clear();

        if (combined.isEmpty()) {
            return;
        }

        dismissUnifiedSheetQuietly();
        unifiedSheetShowing = true;
        Dialog sheet = YouTubeUnifiedMenusSheet.show(
                act,
                combined,
                YouTubeUnifiedMenusHelper::onUnifiedEntryClicked,
                () -> {
                    unifiedSheetShowing = false;
                    activeUnifiedSheetRef = new WeakReference<>(null);
                }
        );
        if (sheet != null) {
            activeUnifiedSheetRef = new WeakReference<>(sheet);
        } else {
            unifiedSheetShowing = false;
        }
    }

    private static void appendSection(
            List<YouTubeUnifiedMenusSheet.MenuEntry> out,
            Set<String> seenKeys,
            List<YouTubeUnifiedMenusSheet.MenuEntry> section,
            boolean addSectionDivider
    ) {
        boolean firstAddedInSection = false;
        for (int i = 0; i < section.size(); i++) {
            YouTubeUnifiedMenusSheet.MenuEntry entry = section.get(i);
            if (entry.normalizedKey.isEmpty() || !seenKeys.add(entry.normalizedKey)) {
                if (entry.iconBitmap != null && !entry.iconBitmap.isRecycled()) {
                    try {
                        entry.iconBitmap.recycle();
                    } catch (RuntimeException ignored) {
                    }
                    entry.iconBitmap = null;
                }
                continue;
            }
            if (!firstAddedInSection && addSectionDivider) {
                entry.dividerBefore = true;
            }
            firstAddedInSection = true;
            out.add(entry);
        }
    }

    private static void recycleHarvestedBitmaps() {
        recycleEntryBitmaps(harvestedMenuA);
        recycleEntryBitmaps(harvestedMenuB);
        recycleEntryBitmaps(harvestedMenuC);
        harvestedMenuA.clear();
        harvestedMenuB.clear();
        harvestedMenuC.clear();
    }

    private static void recycleEntryBitmaps(List<YouTubeUnifiedMenusSheet.MenuEntry> list) {
        for (int i = 0; i < list.size(); i++) {
            Bitmap bmp = list.get(i).iconBitmap;
            if (bmp != null && !bmp.isRecycled()) {
                try {
                    bmp.recycle();
                } catch (RuntimeException ignored) {
                }
            }
            list.get(i).iconBitmap = null;
        }
    }

    // -------------------------------------------------------------------------
    // Unified Sheet Click Execution (Direct Elements Handler + Cloaked Replay)
    // -------------------------------------------------------------------------

    private static void onUnifiedEntryClicked(
            @NonNull YouTubeUnifiedMenusSheet.MenuEntry entry,
            @Nullable Dialog sheetDialog
    ) {
        // Case 1: Interactive toggle switch (Loop video, Ambient mode, Stable volume, etc.)
        // Keep the Unified Sheet smoothly open while toggling behind the scenes!
        if (entry.isSwitch) {
            if (entry.tapHandler != null && invokeElementsTapHandler(entry.tapHandler, null)) {
                return;
            }
            startSilentToggleReplay(entry);
            return;
        }

        // Case 2: Action or sub-picker (Save, Report, Quality, Playback speed, Sleep timer, etc.)
        // Dismiss our Unified Sheet first so the native YouTube picker / action presents cleanly.
        dismissUnifiedSheetQuietly();

        // Fast 0ms direct path if we captured a dedicated ElementsTapHandler (e.g., Sleep timer)
        if (entry.tapHandler != null) {
            final long beforeEventMs = lastFlyoutEventMs;
            bypassUnifiedUntilMs = SystemClock.uptimeMillis() + BYPASS_WINDOW_MS;
            if (invokeElementsTapHandler(entry.tapHandler, null)) {
                MAIN_HANDLER.postDelayed(() -> {
                    if (didFlyoutOpenSince(beforeEventMs)) {
                        return;
                    }
                    startActionReplay(entry);
                }, DIRECT_EXEC_VERIFY_DELAY_MS);
                return;
            }
        }

        // Standard cloaked replay path (works identically for classic ListView, Morphe queue, & Litho)
        MAIN_HANDLER.postDelayed(() -> startActionReplay(entry), 40L);
    }

    private static void startActionReplay(@NonNull YouTubeUnifiedMenusSheet.MenuEntry entry) {
        resetStateMachine(false);
        pendingReplayEntry = entry;
        stateStartMs = SystemClock.uptimeMillis();
        pollCount = 0;
        moreTriggeredInReplay = false;
        replayPreClickSignature.clear();
        capturedMoreHandlerRef = new WeakReference<>(null);
        bypassUnifiedUntilMs = SystemClock.uptimeMillis() + REPLAY_HARD_TIMEOUT_MS;

        Activity act = currentActivityRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return;
        }

        if (entry.source == YouTubeUnifiedMenusSheet.SOURCE_ACTION_BAR) {
            state = STATE_REPLAY_A;
            armHardTimeout(REPLAY_HARD_TIMEOUT_MS, true);
            triggerActionBarOverflowReplay(act);
            return;
        }

        View overflowBtn = findPlayerOverflowButton(act);
        if (overflowBtn == null) {
            return;
        }

        state = (entry.source == YouTubeUnifiedMenusSheet.SOURCE_PLAYER_MORE)
                ? STATE_REPLAY_C_NAV
                : STATE_REPLAY_B;
        armHardTimeout(REPLAY_HARD_TIMEOUT_MS, true);

        final long beforeEventMs = lastFlyoutEventMs;
        if (!overflowBtn.performClick()) {
            dispatchSyntheticTap(overflowBtn);
        }
        scheduleReusedFlyoutFallback(beforeEventMs, false);
    }

    private static void startSilentToggleReplay(@NonNull YouTubeUnifiedMenusSheet.MenuEntry entry) {
        resetStateMachine(false);
        pendingReplayEntry = entry;
        stateStartMs = SystemClock.uptimeMillis();
        pollCount = 0;
        moreTriggeredInReplay = false;
        replayPreClickSignature.clear();
        capturedMoreHandlerRef = new WeakReference<>(null);

        Activity act = currentActivityRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            return;
        }
        View overflowBtn = findPlayerOverflowButton(act);
        if (overflowBtn == null) {
            return;
        }

        state = (entry.source == YouTubeUnifiedMenusSheet.SOURCE_PLAYER_MORE)
                ? STATE_REPLAY_TOGGLE_B
                : STATE_REPLAY_TOGGLE_C;
        armHardTimeout(REPLAY_HARD_TIMEOUT_MS, false);

        final long beforeEventMs = lastFlyoutEventMs;
        if (!overflowBtn.performClick()) {
            dispatchSyntheticTap(overflowBtn);
        }
        scheduleReusedFlyoutFallback(beforeEventMs, true);
    }

    private static void triggerActionBarOverflowReplay(Activity activity) {
        final long beforeEventMs = lastFlyoutEventMs;
        View savedView = lastActionBarTapViewRef.get();
        boolean triggered = false;
        if (savedView != null && savedView.isAttachedToWindow() && savedView.isShown()) {
            triggered = savedView.performClick();
            if (!triggered) {
                dispatchSyntheticTap(savedView);
                triggered = true;
            }
        }
        if (!triggered && lastActionBarTapRawX >= 0f && lastActionBarTapRawY >= 0f) {
            Window w = activity.getWindow();
            View decor = (w != null) ? w.getDecorView() : null;
            if (decor != null) {
                View hit = findDeepestVisibleViewAt(decor, lastActionBarTapRawX, lastActionBarTapRawY);
                View clickable = (hit != null) ? findClickableAncestor(hit) : null;
                if (clickable != null) {
                    if (!clickable.performClick()) {
                        dispatchSyntheticTap(clickable);
                    }
                    triggered = true;
                }
            }
        }
        if (!triggered) {
            resetStateMachine(false);
            return;
        }
        scheduleReusedFlyoutFallback(beforeEventMs, false);
    }

    private static void scheduleReusedFlyoutFallback(final long beforeEventMs, final boolean keepSheetFocused) {
        MAIN_HANDLER.postDelayed(() -> {
            if (state == STATE_IDLE || state == STATE_REPLAY_SETTLE || lastFlyoutEventMs != beforeEventMs) {
                return;
            }
            Dialog existingDlg = lastObservedDialogRef.get();
            if (existingDlg != null && existingDlg != activeUnifiedSheetRef.get() && existingDlg.isShowing()) {
                cloakDialog(existingDlg, keepSheetFocused);
                schedulePoll(existingDlg, null);
                return;
            }
            PopupWindow existingPopup = lastObservedPopupRef.get();
            if (existingPopup != null && existingPopup.isShowing()) {
                cloakPopupWindow(existingPopup);
                schedulePoll(null, existingPopup);
            }
        }, 100L);
    }

    private static void onReplayTargetSheetOpened(@Nullable Dialog newDialog, @Nullable PopupWindow newPopup) {
        Dialog oldCloaked = cloakedDialogRef.get();
        PopupWindow oldPopup = cloakedPopupRef.get();
        stopPollAndTimeout();
        state = STATE_IDLE;
        pendingReplayEntry = null;
        bypassUnifiedUntilMs = SystemClock.uptimeMillis() + BYPASS_WINDOW_MS;

        if (newDialog != null) {
            revealDialog(newDialog);
        }
        if (newPopup != null) {
            revealPopupWindow(newPopup);
        }
        if (oldCloaked != null && oldCloaked != newDialog) {
            dismissQuietly(oldCloaked);
            clearCloakedDialogRef(oldCloaked);
        }
        if (oldPopup != null && oldPopup != newPopup) {
            dismissQuietly(oldPopup);
            clearCloakedPopupRef(oldPopup);
        }
    }

    private static void scheduleReplaySettleCheck(
            @Nullable final Dialog prevDialog,
            @Nullable final PopupWindow prevPopup
    ) {
        if (activeSettleRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activeSettleRunnable);
        }
        final WeakReference<Dialog> prevDlgRef = new WeakReference<>(prevDialog);
        final WeakReference<PopupWindow> prevPopupRef = new WeakReference<>(prevPopup);
        activeSettleRunnable = () -> {
            activeSettleRunnable = null;
            if (state != STATE_REPLAY_SETTLE) {
                return;
            }
            Dialog prevDlg = prevDlgRef.get();
            PopupWindow prevPw = prevPopupRef.get();

            Dialog latestDlg = lastObservedDialogRef.get();
            if (latestDlg != null
                    && latestDlg != prevDlg
                    && latestDlg != activeUnifiedSheetRef.get()
                    && latestDlg.isShowing()) {
                onReplayTargetSheetOpened(latestDlg, null);
                return;
            }
            PopupWindow latestPw = lastObservedPopupRef.get();
            if (latestPw != null && latestPw != prevPw && latestPw.isShowing()) {
                onReplayTargetSheetOpened(null, latestPw);
                return;
            }

            // Check if prevDlg stayed open because YouTube replaced its content in-place (e.g., Quality picker)
            // vs stayed unchanged after an instant action (e.g., Lock screen / Add to Morphe queue).
            if (prevDlg != null && prevDlg.isShowing()) {
                Window w = prevDlg.getWindow();
                View decor = (w != null) ? w.getDecorView() : null;
                boolean contentChanged = (decor != null) && hasMenuContentChanged(decor, replayPreClickSignature);
                boolean stillTopFocused = (decor == null || decor.hasWindowFocus());

                stopPollAndTimeout();
                state = STATE_IDLE;
                pendingReplayEntry = null;

                if (contentChanged && stillTopFocused) {
                    revealDialog(prevDlg);
                } else {
                    dismissQuietly(prevDlg);
                    clearCloakedDialogRef(prevDlg);
                }
                return;
            }

            if (prevPw != null && prevPw.isShowing()) {
                View content = prevPw.getContentView();
                boolean contentChanged = (content != null) && hasMenuContentChanged(content, replayPreClickSignature);
                stopPollAndTimeout();
                state = STATE_IDLE;
                pendingReplayEntry = null;
                if (contentChanged) {
                    revealPopupWindow(prevPw);
                } else {
                    dismissQuietly(prevPw);
                    clearCloakedPopupRef(prevPw);
                }
                return;
            }

            stopPollAndTimeout();
            state = STATE_IDLE;
            pendingReplayEntry = null;
        };
        MAIN_HANDLER.postDelayed(activeSettleRunnable, REPLAY_SETTLE_DELAY_MS);
    }

    // -------------------------------------------------------------------------
    // Core Polling Loop (handles Harvest A/B/C and Replay A/B/C/Toggle)
    // -------------------------------------------------------------------------

    private static void schedulePoll(@Nullable final Dialog dialog, @Nullable final PopupWindow popup) {
        stopActivePoll();
        final WeakReference<Dialog> dlgRef = new WeakReference<>(dialog);
        final WeakReference<PopupWindow> pwRef = new WeakReference<>(popup);

        activePollRunnable = new Runnable() {
            @Override
            public void run() {
                int curState = state;
                if (curState == STATE_IDLE || curState == STATE_REPLAY_SETTLE) {
                    return;
                }
                Dialog dlg = dlgRef.get();
                PopupWindow pw = pwRef.get();
                View root = getRootView(dlg, pw);
                if (root == null) {
                    MAIN_HANDLER.postDelayed(this, POLL_INTERVAL_MS);
                    return;
                }
                if (root.getAlpha() > 0f) {
                    root.setAlpha(0f);
                }
                pollCount++;

                switch (curState) {
                    case STATE_HARVEST_A:
                        handlePollHarvestA(dlg, root, this);
                        return;
                    case STATE_HARVEST_B:
                        handlePollHarvestB(dlg, pw, root, this);
                        return;
                    case STATE_HARVEST_C:
                        handlePollHarvestC(dlg, pw, root, this);
                        return;
                    case STATE_REPLAY_A:
                    case STATE_REPLAY_B:
                    case STATE_REPLAY_C_CLICK:
                        handlePollReplayDirectClick(dlg, pw, root, curState, this);
                        return;
                    case STATE_REPLAY_C_NAV:
                    case STATE_REPLAY_TOGGLE_B:
                        handlePollReplayMoreNav(dlg, pw, root, curState, this);
                        return;
                    case STATE_REPLAY_TOGGLE_C:
                        handlePollReplayToggleClick(dlg, pw, root, this);
                        return;
                    default:
                        return;
                }
            }
        };
        MAIN_HANDLER.postDelayed(activePollRunnable, 22L);
    }

    private static void handlePollHarvestA(@Nullable Dialog dlg, View root, Runnable repoll) {
        // Immediately reject sheets with RadioButtons / EditTexts / SeekBars (Report, Quality, Share, etc.)
        if (containsDisqualifyingInputControls(root)) {
            abortAndReveal(dlg, null);
            return;
        }

        List<ExtractedRow> rows = extractMenuRows(root);
        if (rows.isEmpty()) {
            if (pollCount >= 14) {
                abortAndReveal(dlg, null);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }

        // Wait 1 extra frame so all rows (e.g., Save + Report) finish mounting & laying out icons.
        if (!sawInitialRowsA) {
            sawInitialRowsA = true;
            MAIN_HANDLER.postDelayed(repoll, 35L);
            return;
        }

        if (!isValidActionBarOverflowMenu(rows)) {
            abortAndReveal(dlg, null);
            return;
        }

        harvestedMenuA.clear();
        for (int i = 0; i < rows.size(); i++) {
            ExtractedRow r = rows.get(i);
            harvestedMenuA.add(toMenuEntry(
                    YouTubeUnifiedMenusSheet.SOURCE_ACTION_BAR,
                    r,
                    i,
                    null
            ));
        }

        stopActivePoll();
        transitionHarvestAToB(dlg);
    }

    private static void handlePollHarvestB(
            @Nullable Dialog dlg,
            @Nullable PopupWindow pw,
            View root,
            Runnable repoll
    ) {
        List<ExtractedRow> rows = extractMenuRows(root);
        if (rows.isEmpty() || (rows.size() < 2 && pollCount < 4)) {
            if (pollCount >= 16) {
                if (harvestStartedFromPlayerGear) {
                    abortAndReveal(dlg, pw);
                } else {
                    finishHarvestAndShow(dlg, pw);
                }
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }

        // One settle tick so Morphe queue & all player rows finish binding icons & values.
        if (!sawInitialRowsB) {
            sawInitialRowsB = true;
            MAIN_HANDLER.postDelayed(repoll, 40L);
            return;
        }

        if (harvestStartedFromPlayerGear && !looksLikePlayerSettingsMenu(rows)) {
            abortAndReveal(dlg, pw);
            return;
        }

        harvestedMenuB.clear();
        menuBSignature.clear();
        ExtractedRow moreRow = null;
        boolean flattenMore = YouTubeAddonSettings.UNIFIED_MENUS_FLATTEN_MORE.get();

        for (int i = 0; i < rows.size(); i++) {
            ExtractedRow r = rows.get(i);
            menuBSignature.add(r.normalizedKey);
            if (isMoreRow(r.normalizedKey)) {
                moreRow = r;
                if (flattenMore) {
                    continue; // Omit redundant "More >" row; its contents are flattened below!
                }
            }
            Object directHandler = isSleepTimerLabel(r.normalizedKey)
                    ? capturedSleepTimerHandlerRef.get()
                    : null;
            harvestedMenuB.add(toMenuEntry(
                    YouTubeUnifiedMenusSheet.SOURCE_PLAYER_MAIN,
                    r,
                    i,
                    directHandler
            ));
        }

        stopActivePoll();
        transitionHarvestBToC(dlg, pw, moreRow);
    }

    private static void handlePollHarvestC(
            @Nullable Dialog dlg,
            @Nullable PopupWindow pw,
            View root,
            Runnable repoll
    ) {
        List<ExtractedRow> rows = extractMenuRows(root);
        boolean switchedToMenuC = isMenuCContentLoaded(rows, menuBSignature);
        if (!switchedToMenuC) {
            if (pollCount >= 18) {
                finishHarvestAndShow(dlg, pw);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }

        // One settle tick so toggle switches & "Off" subtitle finish binding.
        if (!sawInitialRowsC) {
            sawInitialRowsC = true;
            MAIN_HANDLER.postDelayed(repoll, 40L);
            return;
        }

        harvestedMenuC.clear();
        for (int i = 0; i < rows.size(); i++) {
            ExtractedRow r = rows.get(i);
            if (isMoreRow(r.normalizedKey)) {
                continue;
            }
            Object directHandler = isSleepTimerLabel(r.normalizedKey)
                    ? capturedSleepTimerHandlerRef.get()
                    : null;
            harvestedMenuC.add(toMenuEntry(
                    YouTubeUnifiedMenusSheet.SOURCE_PLAYER_MORE,
                    r,
                    i,
                    directHandler
            ));
        }

        stopActivePoll();
        finishHarvestAndShow(dlg, pw);
    }

    private static void handlePollReplayDirectClick(
            @Nullable Dialog dlg,
            @Nullable PopupWindow pw,
            View root,
            int curState,
            Runnable repoll
    ) {
        YouTubeUnifiedMenusSheet.MenuEntry target = pendingReplayEntry;
        if (target == null) {
            resetStateMachine(true);
            return;
        }
        List<ExtractedRow> rows = extractMenuRows(root);
        if (curState == STATE_REPLAY_C_CLICK && !isMenuCContentLoaded(rows, replayPreClickSignature)) {
            if (pollCount >= 20) {
                abortAndReveal(dlg, pw);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }
        if (rows.isEmpty()) {
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }

        ExtractedRow matched = findMatchingExtractedRow(rows, target);
        if (matched == null) {
            if (pollCount >= 14) {
                abortAndReveal(dlg, pw);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }

        // Snapshot current sheet signature before clicking so settle check knows if content swapped in-place.
        replayPreClickSignature.clear();
        for (int i = 0; i < rows.size(); i++) {
            replayPreClickSignature.add(rows.get(i).normalizedKey);
        }

        stopActivePoll();
        state = STATE_REPLAY_SETTLE;
        clickExtractedRow(matched);
        scheduleReplaySettleCheck(dlg, pw);
    }

    private static void handlePollReplayMoreNav(
            @Nullable Dialog dlg,
            @Nullable PopupWindow pw,
            View root,
            int curState,
            Runnable repoll
    ) {
        List<ExtractedRow> rows = extractMenuRows(root);
        Object moreHandler = capturedMoreHandlerRef.get();
        ExtractedRow moreRow = null;
        for (int i = 0; i < rows.size(); i++) {
            if (isMoreRow(rows.get(i).normalizedKey)) {
                moreRow = rows.get(i);
                break;
            }
        }

        if (moreHandler == null && moreRow == null) {
            if (pollCount >= 14) {
                if (curState == STATE_REPLAY_TOGGLE_B) {
                    dismissCloakedAndReset();
                } else {
                    abortAndReveal(dlg, pw);
                }
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }

        replayPreClickSignature.clear();
        for (int i = 0; i < rows.size(); i++) {
            replayPreClickSignature.add(rows.get(i).normalizedKey);
        }

        moreTriggeredInReplay = true;
        pollCount = 0;
        state = (curState == STATE_REPLAY_TOGGLE_B) ? STATE_REPLAY_TOGGLE_C : STATE_REPLAY_C_CLICK;

        boolean invoked = false;
        if (moreHandler != null) {
            invoked = invokeElementsTapHandler(moreHandler, moreRow != null ? moreRow.clickTarget : null);
        }
        if (!invoked && moreRow != null) {
            clickExtractedRow(moreRow);
        }

        MAIN_HANDLER.postDelayed(repoll, 45L);
    }

    private static void handlePollReplayToggleClick(
            @Nullable Dialog dlg,
            @Nullable PopupWindow pw,
            View root,
            Runnable repoll
    ) {
        YouTubeUnifiedMenusSheet.MenuEntry target = pendingReplayEntry;
        if (target == null) {
            dismissCloakedAndReset();
            return;
        }
        List<ExtractedRow> rows = extractMenuRows(root);
        if (moreTriggeredInReplay && !isMenuCContentLoaded(rows, replayPreClickSignature)) {
            if (pollCount >= 20) {
                dismissCloakedAndReset();
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }
        if (rows.isEmpty()) {
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }

        ExtractedRow matched = findMatchingExtractedRow(rows, target);
        if (matched == null) {
            if (pollCount >= 14) {
                dismissCloakedAndReset();
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }

        stopActivePoll();
        clickExtractedRow(matched);

        // Give YouTube ~125ms to commit the toggle command, then silently close the cloaked sheet
        // while keeping our Unified Menu sheet cleanly open!
        final WeakReference<Dialog> dRef = new WeakReference<>(dlg);
        final WeakReference<PopupWindow> pRef = new WeakReference<>(pw);
        MAIN_HANDLER.postDelayed(() -> {
            dismissQuietly(dRef.get());
            dismissQuietly(pRef.get());
            dismissCloakedAndReset();
        }, TOGGLE_DISMISS_DELAY_MS);
    }

    // -------------------------------------------------------------------------
    // Row Extraction, Icon Capture & Menu Classification
    // -------------------------------------------------------------------------

    private static final class ExtractedRow {
        final View rowView;
        final View clickTarget;
        final int virtualNodeId;
        final String title;
        final String valueText;
        final String normalizedKey;
        final boolean isSwitch;
        final boolean isChecked;
        final boolean isEnabled;
        final boolean hasChevron;
        final boolean dividerBefore;
        @Nullable
        final Bitmap iconBitmap;

        ExtractedRow(
                View rowView,
                View clickTarget,
                int virtualNodeId,
                String title,
                String valueText,
                String normalizedKey,
                boolean isSwitch,
                boolean isChecked,
                boolean isEnabled,
                boolean hasChevron,
                boolean dividerBefore,
                @Nullable Bitmap iconBitmap
        ) {
            this.rowView = rowView;
            this.clickTarget = clickTarget;
            this.virtualNodeId = virtualNodeId;
            this.title = title;
            this.valueText = valueText;
            this.normalizedKey = normalizedKey;
            this.isSwitch = isSwitch;
            this.isChecked = isChecked;
            this.isEnabled = isEnabled;
            this.hasChevron = hasChevron;
            this.dividerBefore = dividerBefore;
            this.iconBitmap = iconBitmap;
        }
    }

    private static YouTubeUnifiedMenusSheet.MenuEntry toMenuEntry(
            int source,
            ExtractedRow r,
            int index,
            @Nullable Object tapHandler
    ) {
        return new YouTubeUnifiedMenusSheet.MenuEntry(
                source,
                r.title,
                r.valueText,
                r.normalizedKey,
                index,
                r.isSwitch,
                r.isChecked,
                r.isEnabled,
                r.hasChevron,
                r.dividerBefore,
                r.iconBitmap,
                tapHandler
        );
    }

    private static List<ExtractedRow> extractMenuRows(View root) {
        List<ExtractedRow> out = new ArrayList<>();
        if (root == null) {
            return out;
        }
        float density = root.getResources().getDisplayMetrics().density;
        int minRowH = Math.round(32f * density);
        int maxRowH = Math.round(112f * density);
        int maxDividerH = Math.round(20f * density);

        // 1. Find the primary menu list container (ListView, RecyclerView, or vertical LinearLayout).
        ViewGroup listContainer = findBestMenuListContainer(root, density);
        if (listContainer != null) {
            boolean pendingDivider = false;
            int childCount = listContainer.getChildCount();

            // Sort direct children by visual Y so out-of-order RecyclerView children stay in visual order.
            List<View> children = new ArrayList<>(childCount);
            for (int i = 0; i < childCount; i++) {
                View c = listContainer.getChildAt(i);
                if (c != null && c.getVisibility() == View.VISIBLE) {
                    children.add(c);
                }
            }
            Collections.sort(children, Comparator.comparingInt(View::getTop));

            for (int i = 0; i < children.size(); i++) {
                View child = children.get(i);
                int h = child.getHeight();
                if (h <= 0) {
                    continue;
                }
                if (h <= maxDividerH) {
                    // Thin divider / spacer view (e.g., separator between Video effect and Quality)
                    if (!out.isEmpty() && !hasAnyReadableText(child)) {
                        pendingDivider = true;
                    }
                    continue;
                }

                // Some Litho sheets wrap multiple rows inside a single RecyclerView item container.
                if (h > maxRowH && child instanceof ViewGroup vg) {
                    boolean addedNested = extractRowsFromNestedContainer(
                            vg, out, pendingDivider, minRowH, maxRowH, maxDividerH, density
                    );
                    if (addedNested) {
                        pendingDivider = false;
                    }
                    continue;
                }

                ExtractedRow row = parseRowView(child, pendingDivider, density);
                if (row != null) {
                    out.add(row);
                    pendingDivider = false;
                }
            }
        }

        // 2. Fallback: if list container heuristic yielded nothing, walk for clickable row-sized nodes.
        if (out.isEmpty()) {
            collectFallbackClickableRows(root, out, minRowH, maxRowH, density, 0);
        }

        // 3. Final fallback: flattened Litho canvas exposing rows strictly via AccessibilityNodeProvider.
        if (out.isEmpty()) {
            collectVirtualProviderRows(root, out, 0);
        }

        return out;
    }

    private static void collectVirtualProviderRows(View view, List<ExtractedRow> out, int depth) {
        if (view == null || depth > 14 || view.getVisibility() != View.VISIBLE) {
            return;
        }
        try {
            AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
            if (provider != null) {
                AccessibilityNodeInfo host = null;
                try {
                    host = provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
                    if (host != null && host.getChildCount() > 0) {
                        int count = Math.min(host.getChildCount(), 24);
                        for (int vid = 0; vid < count; vid++) {
                            AccessibilityNodeInfo child = null;
                            try {
                                child = provider.createAccessibilityNodeInfo(vid);
                                if (child == null) continue;
                                List<TextSegment> segs = new ArrayList<>(2);
                                RowMeta meta = new RowMeta();
                                meta.virtualNodeId = vid;
                                applyAccessibilityInfo(child, segs, meta, vid);
                                if (segs.isEmpty()) continue;
                                String raw = segs.get(0).text.trim();
                                if (raw.isEmpty() || raw.length() > 72) continue;
                                String title = raw;
                                String val = "";
                                int sep = raw.indexOf(", ");
                                if (sep > 0 && sep < raw.length() - 1) {
                                    String left = raw.substring(0, sep).trim();
                                    String right = raw.substring(sep + 2).trim();
                                    String rl = right.toLowerCase(Locale.ROOT);
                                    if (rl.equals("on") || rl.equals("off") || rl.equals("checked") || rl.equals("unchecked")) {
                                        title = left;
                                        if (meta.isSwitch || isKnownSwitchLabel(left.toLowerCase(Locale.ROOT))) {
                                            meta.isSwitch = true;
                                            meta.isChecked = rl.equals("on") || rl.equals("checked");
                                        } else {
                                            val = right;
                                        }
                                    } else if (right.length() <= 24) {
                                        title = left;
                                        val = right;
                                    }
                                }
                                String key = normalizeTitleKey(title);
                                if (key.isEmpty()) continue;
                                boolean dup = false;
                                for (int i = 0; i < out.size(); i++) {
                                    if (out.get(i).normalizedKey.equals(key)) {
                                        dup = true;
                                        break;
                                    }
                                }
                                if (dup) continue;
                                boolean hasChevron = !meta.isSwitch
                                        && (!val.isEmpty() || isKnownChevronLabel(key) || isMoreRow(key));
                                out.add(new ExtractedRow(
                                        view,
                                        view,
                                        vid,
                                        title,
                                        val,
                                        key,
                                        meta.isSwitch,
                                        meta.isChecked,
                                        meta.isEnabled,
                                        hasChevron,
                                        false,
                                        null
                                ));
                            } catch (RuntimeException ignored) {
                            } finally {
                                recycleQuietly(child);
                            }
                        }
                    }
                } finally {
                    recycleQuietly(host);
                }
            }
        } catch (RuntimeException ignored) {
        }
        if (out.isEmpty() && view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectVirtualProviderRows(vg.getChildAt(i), out, depth + 1);
            }
        }
    }

    private static boolean extractRowsFromNestedContainer(
            ViewGroup container,
            List<ExtractedRow> out,
            boolean initialDivider,
            int minRowH,
            int maxRowH,
            int maxDividerH,
            float density
    ) {
        boolean pendingDivider = initialDivider;
        int startSize = out.size();
        int count = container.getChildCount();
        List<View> children = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            View c = container.getChildAt(i);
            if (c != null && c.getVisibility() == View.VISIBLE) {
                children.add(c);
            }
        }
        Collections.sort(children, Comparator.comparingInt(View::getTop));

        for (int i = 0; i < children.size(); i++) {
            View c = children.get(i);
            int h = c.getHeight();
            if (h <= 0) continue;
            if (h <= maxDividerH) {
                if (!out.isEmpty() && !hasAnyReadableText(c)) {
                    pendingDivider = true;
                }
                continue;
            }
            if (h > maxRowH && c instanceof ViewGroup vg) {
                if (extractRowsFromNestedContainer(vg, out, pendingDivider, minRowH, maxRowH, maxDividerH, density)) {
                    pendingDivider = false;
                }
                continue;
            }
            if (h >= minRowH && h <= maxRowH) {
                ExtractedRow row = parseRowView(c, pendingDivider, density);
                if (row != null) {
                    out.add(row);
                    pendingDivider = false;
                }
            }
        }
        return out.size() > startSize;
    }

    private static void collectFallbackClickableRows(
            View view,
            List<ExtractedRow> out,
            int minRowH,
            int maxRowH,
            float density,
            int depth
    ) {
        if (view == null || depth > 18 || view.getVisibility() != View.VISIBLE) {
            return;
        }
        int h = view.getHeight();
        int w = view.getWidth();
        int screenW = view.getResources().getDisplayMetrics().widthPixels;
        if (h >= minRowH && h <= maxRowH && w >= screenW * 0.45f) {
            ExtractedRow row = parseRowView(view, false, density);
            if (row != null) {
                // Avoid duplicate nested matches for the exact same normalized title
                boolean dup = false;
                for (int i = 0; i < out.size(); i++) {
                    if (out.get(i).normalizedKey.equals(row.normalizedKey)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    out.add(row);
                    return;
                }
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectFallbackClickableRows(vg.getChildAt(i), out, minRowH, maxRowH, density, depth + 1);
            }
        }
    }

    @Nullable
    private static ViewGroup findBestMenuListContainer(View root, float density) {
        ViewGroup[] best = new ViewGroup[1];
        int[] bestScore = new int[]{-1};
        findBestMenuListContainerRecursive(root, density, best, bestScore, 0);
        return best[0];
    }

    private static void findBestMenuListContainerRecursive(
            View view,
            float density,
            ViewGroup[] best,
            int[] bestScore,
            int depth
    ) {
        if (view == null || depth > 16 || view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (view instanceof ViewGroup vg) {
            int childCount = vg.getChildCount();
            if (childCount > 0) {
                String cls = vg.getClass().getSimpleName();
                boolean isList = (vg instanceof ListView)
                        || (vg instanceof AdapterView<?>)
                        || cls.contains("RecyclerView")
                        || cls.contains("ListView");
                boolean isVertLinear = (vg instanceof LinearLayout ll)
                        && ll.getOrientation() == LinearLayout.VERTICAL;

                int rowLikeChildren = 0;
                int minH = Math.round(32f * density);
                int maxH = Math.round(120f * density);
                for (int i = 0; i < childCount; i++) {
                    View c = vg.getChildAt(i);
                    if (c != null && c.getVisibility() == View.VISIBLE) {
                        int ch = c.getHeight();
                        if (ch >= minH && ch <= maxH && hasAnyReadableText(c)) {
                            rowLikeChildren++;
                        }
                    }
                }

                if (rowLikeChildren > 0 || (isList && childCount >= 1)) {
                    int score = rowLikeChildren * 10 + (isList ? 25 : (isVertLinear ? 8 : 0));
                    if (score > bestScore[0]) {
                        bestScore[0] = score;
                        best[0] = vg;
                    }
                }
            }
            for (int i = 0; i < childCount; i++) {
                findBestMenuListContainerRecursive(vg.getChildAt(i), density, best, bestScore, depth + 1);
            }
        }
    }

    @Nullable
    private static ExtractedRow parseRowView(View rowView, boolean dividerBefore, float density) {
        // 1. Collect ordered text pieces & check switch / enabled / chevron metadata.
        List<TextSegment> textSegments = new ArrayList<>(4);
        RowMeta meta = new RowMeta();
        meta.isEnabled = rowView.isEnabled() && rowView.getAlpha() >= 0.65f;

        inspectRowSubtree(rowView, rowView, textSegments, meta, 0);

        if (textSegments.isEmpty()) {
            return null;
        }

        // Deduplicate identical consecutive text segments
        List<String> orderedTexts = new ArrayList<>(textSegments.size());
        for (int i = 0; i < textSegments.size(); i++) {
            String t = textSegments.get(i).text.trim();
            if (t.isEmpty()) continue;
            if (!orderedTexts.contains(t)) {
                orderedTexts.add(t);
            }
        }
        if (orderedTexts.isEmpty()) {
            return null;
        }

        String title = orderedTexts.get(0);
        String valueText = "";

        if (orderedTexts.size() >= 2) {
            // Secondary text on the right (e.g. "1080p", "1.0", "Off")
            String candidateVal = orderedTexts.get(1);
            if (!isRedundantStateText(candidateVal, meta.isSwitch)) {
                valueText = candidateVal;
            }
        } else {
            // Single combined accessibility label like "Quality, 1080p" or "Sleep timer, Off" or "Loop video, Off"
            int sepIdx = title.indexOf(", ");
            if (sepIdx <= 0) {
                sepIdx = title.indexOf('\n');
            }
            if (sepIdx > 0 && sepIdx < title.length() - 1) {
                String left = title.substring(0, sepIdx).trim();
                String right = title.substring(sepIdx + (title.charAt(sepIdx) == ',' ? 2 : 1)).trim();
                // Strip trailing accessibility suffixes like ", switch" or ", button"
                String rightLower = right.toLowerCase(Locale.ROOT);
                if (rightLower.equals("switch") || rightLower.equals("button") || rightLower.equals("double tap to activate")) {
                    title = left;
                } else if (rightLower.equals("on") || rightLower.equals("checked") || rightLower.equals("enabled")) {
                    title = left;
                    if (meta.isSwitch || isKnownSwitchLabel(left.toLowerCase(Locale.ROOT))) {
                        meta.isSwitch = true;
                        meta.isChecked = true;
                    } else {
                        valueText = right;
                    }
                } else if (rightLower.equals("off") || rightLower.equals("unchecked") || rightLower.equals("not checked")) {
                    title = left;
                    if (meta.isSwitch || isKnownSwitchLabel(left.toLowerCase(Locale.ROOT))) {
                        meta.isSwitch = true;
                        meta.isChecked = false;
                    } else {
                        valueText = right;
                    }
                } else if (right.length() <= 26) {
                    title = left;
                    valueText = right;
                }
            }
        }

        // Clean up any trailing ", Off" / ", On" / " · " artifacts
        if (title.isEmpty() || title.length() > 72) {
            return null;
        }

        String normalizedKey = normalizeTitleKey(title);
        if (normalizedKey.isEmpty()) {
            return null;
        }

        // Infer switch state if it's a known toggle row whose switch was rendered via Litho without CompoundButton
        if (!meta.isSwitch && isKnownSwitchLabel(normalizedKey)) {
            meta.isSwitch = true;
            String vl = valueText.toLowerCase(Locale.ROOT);
            if (vl.equals("on") || vl.equals("enabled")) {
                meta.isChecked = true;
                valueText = "";
            } else if (vl.equals("off") || vl.equals("disabled")) {
                meta.isChecked = false;
                valueText = "";
            }
        }

        // If switch row, clear any "On"/"Off" valueText so the visual toggle switch displays cleanly alone
        if (meta.isSwitch) {
            String vl = valueText.toLowerCase(Locale.ROOT);
            if (vl.equals("on") || vl.equals("off") || vl.equals("enabled") || vl.equals("disabled")) {
                valueText = "";
            }
        }

        boolean hasChevron = !meta.isSwitch && (
                !valueText.isEmpty()
                        || meta.hasRightIcon
                        || isKnownChevronLabel(normalizedKey)
                        || isMoreRow(normalizedKey)
        );

        View clickTarget = findClickableWithinOrSelf(rowView);
        Bitmap iconBmp = captureRowIconBitmap(rowView, meta.leftIconView, density);

        return new ExtractedRow(
                rowView,
                clickTarget,
                meta.virtualNodeId,
                title,
                valueText,
                normalizedKey,
                meta.isSwitch,
                meta.isChecked,
                meta.isEnabled,
                hasChevron,
                dividerBefore,
                iconBmp
        );
    }

    private static final class TextSegment {
        final String text;
        final int orderPriority;

        TextSegment(String text, int orderPriority) {
            this.text = text;
            this.orderPriority = orderPriority;
        }
    }

    private static final class RowMeta {
        boolean isSwitch = false;
        boolean isChecked = false;
        boolean isEnabled = true;
        boolean hasRightIcon = false;
        int virtualNodeId = View.NO_ID;
        @Nullable
        ImageView leftIconView = null;
    }

    private static void inspectRowSubtree(
            View rowRoot,
            View view,
            List<TextSegment> outTexts,
            RowMeta meta,
            int depth
    ) {
        if (view == null || depth > 12 || view.getVisibility() != View.VISIBLE) {
            return;
        }
        int rowWidth = Math.max(rowRoot.getWidth(), 1);
        int relLeft = getRelativeLeft(view, rowRoot);

        // Detect CompoundButton (Switch / CheckBox)
        if (view instanceof CompoundButton cb) {
            meta.isSwitch = true;
            meta.isChecked = cb.isChecked();
            if (!cb.isEnabled() || cb.getAlpha() < 0.65f) {
                meta.isEnabled = false;
            }
            return;
        }

        // Detect ImageViews (left icon vs right chevron)
        if (view instanceof ImageView iv) {
            Drawable d = iv.getDrawable();
            if (d != null) {
                if (relLeft < rowWidth * 0.25f && meta.leftIconView == null) {
                    meta.leftIconView = iv;
                } else if (relLeft > rowWidth * 0.72f) {
                    meta.hasRightIcon = true;
                }
            }
            return;
        }

        // Detect TextView text & disabled dimness
        if (view instanceof TextView tv) {
            CharSequence t = tv.getText();
            if (!TextUtils.isEmpty(t)) {
                String s = t.toString().trim();
                if (!s.isEmpty()) {
                    outTexts.add(new TextSegment(s, relLeft));
                    if (outTexts.size() == 1) {
                        int alpha = Color.alpha(tv.getCurrentTextColor());
                        if (!tv.isEnabled() || tv.getAlpha() < 0.65f || alpha < 155) {
                            meta.isEnabled = false;
                        }
                    }
                }
            }
            return;
        }

        // Check view alpha / enabled on container nodes
        if (!view.isEnabled() || view.getAlpha() < 0.65f) {
            meta.isEnabled = false;
        }

        // Check Litho getTextContent().getTextItems() if available
        List<String> lithoTexts = extractLithoTextItems(view);
        if (!lithoTexts.isEmpty()) {
            for (int i = 0; i < lithoTexts.size(); i++) {
                outTexts.add(new TextSegment(lithoTexts.get(i), relLeft + i));
            }
        }

        // Inspect AccessibilityNodeInfo (catches Litho switches, disabled states, stateDescription, & titles)
        AccessibilityNodeInfo info = null;
        try {
            info = view.createAccessibilityNodeInfo();
            if (info != null) {
                applyAccessibilityInfo(info, outTexts, meta, relLeft);
            }
        } catch (RuntimeException ignored) {
        } finally {
            recycleQuietly(info);
        }

        // Inspect AccessibilityNodeProvider virtual children (Litho ExploreByTouchHelper)
        try {
            AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
            if (provider != null) {
                AccessibilityNodeInfo hostInfo = null;
                try {
                    hostInfo = provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
                    if (hostInfo != null) {
                        applyAccessibilityInfo(hostInfo, outTexts, meta, relLeft);
                        int childCount = Math.min(hostInfo.getChildCount(), 6);
                        for (int vid = 0; vid < childCount; vid++) {
                            AccessibilityNodeInfo childInfo = null;
                            try {
                                childInfo = provider.createAccessibilityNodeInfo(vid);
                                if (childInfo != null) {
                                    int beforeSize = outTexts.size();
                                    applyAccessibilityInfo(childInfo, outTexts, meta, relLeft + vid);
                                    if (outTexts.size() > beforeSize && meta.virtualNodeId == View.NO_ID) {
                                        meta.virtualNodeId = vid;
                                    }
                                }
                            } catch (RuntimeException ignored) {
                            } finally {
                                recycleQuietly(childInfo);
                            }
                        }
                    }
                } finally {
                    recycleQuietly(hostInfo);
                }
            }
        } catch (RuntimeException ignored) {
        }

        // Recurse into children sorted left-to-right so title precedes right-side value
        if (view instanceof ViewGroup vg) {
            int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                inspectRowSubtree(rowRoot, vg.getChildAt(i), outTexts, meta, depth + 1);
            }
        }
    }

    private static void applyAccessibilityInfo(
            AccessibilityNodeInfo info,
            List<TextSegment> outTexts,
            RowMeta meta,
            int orderPriority
    ) {
        CharSequence cls = info.getClassName();
        boolean isSwitchClass = cls != null && (
                cls.toString().contains("Switch")
                        || cls.toString().contains("Toggle")
                        || cls.toString().contains("CheckBox")
        );
        if (info.isCheckable() || isSwitchClass) {
            meta.isSwitch = true;
            if (info.isChecked()) {
                meta.isChecked = true;
            }
        }
        if (!info.isEnabled()) {
            meta.isEnabled = false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            CharSequence stateDesc = info.getStateDescription();
            if (!TextUtils.isEmpty(stateDesc)) {
                String sd = stateDesc.toString().trim().toLowerCase(Locale.ROOT);
                if (sd.equals("on") || sd.equals("checked") || sd.equals("enabled")) {
                    meta.isSwitch = true;
                    meta.isChecked = true;
                } else if (sd.equals("off") || sd.equals("not checked") || sd.equals("unchecked")) {
                    meta.isSwitch = true;
                }
            }
        }

        // Only add accessibility text if we didn't already get cleaner TextView / Litho text
        if (outTexts.isEmpty()) {
            CharSequence t = info.getText();
            if (!TextUtils.isEmpty(t)) {
                String s = t.toString().trim();
                if (!s.isEmpty()) {
                    outTexts.add(new TextSegment(s, orderPriority));
                }
            }
            CharSequence cd = info.getContentDescription();
            if (!TextUtils.isEmpty(cd)) {
                String s = cd.toString().trim();
                if (!s.isEmpty() && (outTexts.isEmpty() || !outTexts.get(0).text.equals(s))) {
                    outTexts.add(new TextSegment(s, orderPriority + 1));
                }
            }
        }
    }

    private static List<String> extractLithoTextItems(View view) {
        List<String> out = new ArrayList<>(2);
        if (view instanceof TextView || view instanceof ImageView) {
            return out;
        }
        try {
            Method getTextContent = view.getClass().getMethod("getTextContent");
            Object tc = getTextContent.invoke(view);
            if (tc != null) {
                Method getTextItems = tc.getClass().getMethod("getTextItems");
                Object items = getTextItems.invoke(tc);
                if (items instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof CharSequence cs) {
                            String s = cs.toString().trim();
                            if (!s.isEmpty()) {
                                out.add(s);
                            }
                        }
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return out;
    }

    @Nullable
    private static Bitmap captureRowIconBitmap(View rowView, @Nullable ImageView leftIconView, float density) {
        int sizePx = Math.max(16, Math.round(24f * density));
        try {
            // Path 1: Classic ImageView drawable (cleanest — zero background bleed!)
            if (leftIconView != null) {
                Drawable drawable = leftIconView.getDrawable();
                if (drawable != null) {
                    Drawable copy = (drawable.getConstantState() != null)
                            ? drawable.getConstantState().newDrawable(leftIconView.getResources()).mutate()
                            : drawable;
                    Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bmp);
                    copy.setBounds(0, 0, sizePx, sizePx);
                    copy.draw(canvas);
                    if (isValidIconBitmap(bmp)) {
                        return bmp;
                    }
                    bmp.recycle();
                }
            }

            // Path 2: Litho ComponentHost mounted ImageContent drawables
            Drawable lithoIcon = findFirstSmallLeftDrawable(rowView, rowView, density, 0);
            if (lithoIcon != null) {
                Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bmp);
                Rect saved = lithoIcon.copyBounds();
                lithoIcon.setBounds(0, 0, sizePx, sizePx);
                lithoIcon.draw(canvas);
                lithoIcon.setBounds(saved);
                if (isValidIconBitmap(bmp)) {
                    return bmp;
                }
                bmp.recycle();
            }
        } catch (RuntimeException e) {
            Logger.printDebug(() -> "Icon capture skipped: " + e.getMessage());
        }
        return null;
    }

    @Nullable
    private static Drawable findFirstSmallLeftDrawable(View rowRoot, View view, float density, int depth) {
        if (view == null || depth > 6 || view.getVisibility() != View.VISIBLE) {
            return null;
        }
        int relLeft = getRelativeLeft(view, rowRoot);
        int rowW = Math.max(rowRoot.getWidth(), 1);
        if (relLeft < rowW * 0.25f) {
            try {
                Method getImageContent = view.getClass().getMethod("getImageContent");
                Object ic = getImageContent.invoke(view);
                if (ic != null) {
                    Method getImageItems = ic.getClass().getMethod("getImageItems");
                    Object items = getImageItems.invoke(ic);
                    if (items instanceof List<?> list && !list.isEmpty()) {
                        for (Object item : list) {
                            if (item instanceof Drawable d) {
                                Rect b = d.getBounds();
                                int maxIconPx = Math.round(40f * density);
                                if (b.isEmpty() || (b.width() <= maxIconPx && b.height() <= maxIconPx)) {
                                    return d;
                                }
                            }
                        }
                    }
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                Drawable found = findFirstSmallLeftDrawable(rowRoot, vg.getChildAt(i), density, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /**
     * Rejects empty/blank bitmaps and solid-filled squares so only crisp icons are rendered.
     */
    private static boolean isValidIconBitmap(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int nonTransparent = 0;
        int total = 0;
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                total++;
                if (Color.alpha(bmp.getPixel(x, y)) > 24) {
                    nonTransparent++;
                }
            }
        }
        if (total == 0) return false;
        float coverage = (float) nonTransparent / (float) total;
        return coverage >= 0.02f && coverage <= 0.80f;
    }

    private static boolean isValidActionBarOverflowMenu(List<ExtractedRow> rows) {
        if (rows.isEmpty() || rows.size() > 10) {
            return false;
        }
        for (int i = 0; i < rows.size(); i++) {
            String key = rows.get(i).normalizedKey;
            for (String reject : REJECT_MENU_A_LABELS) {
                if (key.equals(reject) || key.contains(reject)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean looksLikePlayerSettingsMenu(List<ExtractedRow> rows) {
        if (rows.isEmpty()) return false;
        int hits = 0;
        for (int i = 0; i < rows.size(); i++) {
            String key = rows.get(i).normalizedKey;
            for (String kw : KNOWN_PLAYER_SETTINGS_KEYWORDS) {
                if (key.equals(kw) || key.contains(kw)) {
                    hits++;
                    break;
                }
            }
        }
        return hits >= 1;
    }

    private static boolean isMenuCContentLoaded(List<ExtractedRow> rows, Set<String> previousSignature) {
        if (rows.isEmpty()) {
            return false;
        }
        boolean hasMoreRow = false;
        int novelRows = 0;
        for (int i = 0; i < rows.size(); i++) {
            String k = rows.get(i).normalizedKey;
            if (isMoreRow(k)) {
                hasMoreRow = true;
            }
            if (!previousSignature.contains(k)) {
                novelRows++;
            }
        }
        return !hasMoreRow && novelRows >= 1;
    }

    private static boolean hasMenuContentChanged(View root, Set<String> previousSignature) {
        if (previousSignature.isEmpty()) {
            return true;
        }
        List<ExtractedRow> current = extractMenuRows(root);
        if (current.isEmpty()) {
            return true;
        }
        int novel = 0;
        for (int i = 0; i < current.size(); i++) {
            if (!previousSignature.contains(current.get(i).normalizedKey)) {
                novel++;
            }
        }
        return novel >= 1;
    }

    private static boolean containsDisqualifyingInputControls(View view) {
        return containsDisqualifyingRecursive(view, 0);
    }

    private static boolean containsDisqualifyingRecursive(View view, int depth) {
        if (view == null || depth > 14 || view.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (view instanceof RadioButton || view instanceof EditText || view instanceof SeekBar) {
            return true;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsDisqualifyingRecursive(vg.getChildAt(i), depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Nullable
    private static ExtractedRow findMatchingExtractedRow(
            List<ExtractedRow> rows,
            YouTubeUnifiedMenusSheet.MenuEntry target
    ) {
        // 1. Exact normalized key match
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).normalizedKey.equals(target.normalizedKey)) {
                return rows.get(i);
            }
        }
        // 2. Prefix / substring match
        for (int i = 0; i < rows.size(); i++) {
            String k = rows.get(i).normalizedKey;
            if (k.startsWith(target.normalizedKey) || target.normalizedKey.startsWith(k)) {
                return rows.get(i);
            }
        }
        // 3. Fallback by row index if within bounds
        if (target.rowIndex >= 0 && target.rowIndex < rows.size()) {
            return rows.get(target.rowIndex);
        }
        return null;
    }

    private static boolean isMoreRow(String normalizedKey) {
        for (int i = 0; i < moreRowLabels.size(); i++) {
            String lbl = moreRowLabels.get(i);
            if (normalizedKey.equals(lbl)) {
                return true;
            }
        }
        return normalizedKey.equals("more")
                || normalizedKey.equals("additional settings")
                || normalizedKey.equals("more settings");
    }

    private static boolean isSleepTimerLabel(String normalizedKey) {
        return normalizedKey.contains("sleep timer")
                || normalizedKey.contains("temporizador")
                || normalizedKey.contains("minuteur")
                || normalizedKey.contains("schlaftimer")
                || normalizedKey.contains("スリープ")
                || normalizedKey.contains("취침")
                || normalizedKey.contains("таймер сна")
                || normalizedKey.contains("睡眠");
    }

    private static boolean isKnownSwitchLabel(String normalizedKey) {
        for (String kw : KNOWN_SWITCH_KEYWORDS) {
            if (normalizedKey.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isKnownChevronLabel(String normalizedKey) {
        for (String kw : KNOWN_CHEVRON_KEYWORDS) {
            if (normalizedKey.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRedundantStateText(String text, boolean isSwitch) {
        String lower = text.trim().toLowerCase(Locale.ROOT);
        if (lower.equals("button") || lower.equals("switch")) {
            return true;
        }
        return isSwitch && (lower.equals("on") || lower.equals("off") || lower.equals("checked") || lower.equals("unchecked"));
    }

    private static String normalizeTitleKey(String title) {
        return title.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static boolean hasAnyReadableText(View view) {
        if (view instanceof TextView tv && !TextUtils.isEmpty(tv.getText())) {
            return true;
        }
        if (!TextUtils.isEmpty(view.getContentDescription())) {
            return true;
        }
        if (!extractLithoTextItems(view).isEmpty()) {
            return true;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c != null && c.getVisibility() == View.VISIBLE && hasAnyReadableText(c)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int getRelativeLeft(View view, View ancestor) {
        int left = 0;
        View cur = view;
        int hops = 0;
        while (cur != null && cur != ancestor && hops < 12) {
            left += cur.getLeft();
            ViewParent p = cur.getParent();
            cur = (p instanceof View pv) ? pv : null;
            hops++;
        }
        return left;
    }

    private static View findClickableWithinOrSelf(View rowView) {
        if (rowView.isClickable()) {
            return rowView;
        }
        if (rowView instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c != null && c.getVisibility() == View.VISIBLE && c.isClickable()) {
                    return c;
                }
            }
        }
        return rowView;
    }

    private static void clickExtractedRow(ExtractedRow row) {
        try {
            // 1. Virtual node click (Litho ExploreByTouchHelper)
            if (row.virtualNodeId != View.NO_ID) {
                AccessibilityNodeProvider provider = row.rowView.getAccessibilityNodeProvider();
                if (provider != null && provider.performAction(
                        row.virtualNodeId,
                        AccessibilityNodeInfo.ACTION_CLICK,
                        null
                )) {
                    return;
                }
            }

            // 2. Classic ListView / AdapterView item click
            View cur = row.rowView;
            for (int hops = 0; hops < 4 && cur != null; hops++) {
                ViewParent p = cur.getParent();
                if (p instanceof AdapterView<?> av) {
                    int pos = av.getPositionForView(cur);
                    if (pos != AdapterView.INVALID_POSITION) {
                        if (av.performItemClick(cur, pos, av.getItemIdAtPosition(pos))) {
                            return;
                        }
                    }
                    break;
                }
                cur = (p instanceof View pv) ? pv : null;
            }

            // 3. CompoundButton direct toggle if switch row
            CompoundButton cb = findCompoundButton(row.rowView);
            if (cb != null && cb.isEnabled()) {
                if (cb.performClick()) {
                    return;
                }
            }

            // 4. Standard clickable View / Litho ComponentClickListener
            if (row.clickTarget.performClick()) {
                return;
            }
            if (row.rowView != row.clickTarget && row.rowView.performClick()) {
                return;
            }

            // 5. Synthetic touch fallback
            dispatchSyntheticTap(row.clickTarget);
        } catch (RuntimeException e) {
            Logger.printDebug(() -> "UnifiedMenus row click failed: " + e.getMessage());
        }
    }

    @Nullable
    private static CompoundButton findCompoundButton(View view) {
        if (view instanceof CompoundButton cb) {
            return cb;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                CompoundButton found = findCompoundButton(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Watch-Page Detection & MainActivity Touch-Zone Observer
    // -------------------------------------------------------------------------

    private static void installWindowTouchObserver(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        Window.Callback current = window.getCallback();
        if (current == null || current instanceof TouchObserverWindowCallback) {
            return;
        }
        window.setCallback(new TouchObserverWindowCallback(activity, current));
    }

    private static void onActivityTouchUp(Activity activity, float rawX, float rawY) {
        if (!isActive() || unifiedSheetShowing || state != STATE_IDLE) {
            return;
        }
        if (!isWatchPageExpanded(activity)) {
            lastTapZone = TAP_ZONE_OTHER;
            return;
        }

        Window w = activity.getWindow();
        View decor = (w != null) ? w.getDecorView() : null;
        if (decor == null) {
            lastTapZone = TAP_ZONE_OTHER;
            return;
        }

        // 1. Check player overlay area (top-right gear button zone)
        View watchPlayer = findViewByResName(activity, "watch_player");
        Rect playerRect = new Rect();
        boolean hasPlayerRect = (watchPlayer != null && watchPlayer.isShown()
                && watchPlayer.getGlobalVisibleRect(playerRect));

        if (hasPlayerRect && playerRect.contains(Math.round(rawX), Math.round(rawY))) {
            View overflowBtn = findPlayerOverflowButton(activity);
            boolean hitOverflow = false;
            if (overflowBtn != null && overflowBtn.isShown()) {
                Rect btnRect = new Rect();
                if (overflowBtn.getGlobalVisibleRect(btnRect)) {
                    int slop = Math.round(14f * activity.getResources().getDisplayMetrics().density);
                    btnRect.inset(-slop, -slop);
                    hitOverflow = btnRect.contains(Math.round(rawX), Math.round(rawY));
                }
            }
            if (hitOverflow) {
                lastTapZone = TAP_ZONE_PLAYER_OVERLAY;
                lastTapUptimeMs = SystemClock.uptimeMillis();
            } else {
                lastTapZone = TAP_ZONE_OTHER;
            }
            return;
        }

        // 2. Check watch action-bar region directly below the player (title + channel + action buttons)
        float density = activity.getResources().getDisplayMetrics().density;
        int minActionY = hasPlayerRect ? (playerRect.bottom - Math.round(8f * density)) : 0;
        int maxActionY = hasPlayerRect
                ? (playerRect.bottom + Math.round(380f * density))
                : Math.round(activity.getResources().getDisplayMetrics().heightPixels * 0.72f);

        if (rawY < minActionY || rawY > maxActionY) {
            lastTapZone = TAP_ZONE_OTHER;
            return;
        }

        View hit = findDeepestVisibleViewAt(decor, rawX, rawY);
        if (hit == null || isInsideEngagementPanelOrComments(hit)) {
            lastTapZone = TAP_ZONE_OTHER;
            return;
        }

        View clickable = findClickableAncestor(hit);
        View inspectView = (clickable != null) ? clickable : hit;
        if (isKnownNonOverflowActionButton(inspectView)) {
            lastTapZone = TAP_ZONE_OTHER;
            return;
        }

        lastTapZone = TAP_ZONE_WATCH_ACTION_BAR;
        lastTapUptimeMs = SystemClock.uptimeMillis();
        lastActionBarTapRawX = rawX;
        lastActionBarTapRawY = rawY;
        lastActionBarTapViewRef = new WeakReference<>(inspectView);
    }

    private static boolean isWatchPageExpanded(Activity activity) {
        View watchPlayer = findViewByResName(activity, "watch_player");
        if (watchPlayer == null || !watchPlayer.isShown()) {
            return false;
        }
        int screenW = activity.getResources().getDisplayMetrics().widthPixels;
        if (watchPlayer.getWidth() < screenW * 0.65f) {
            // Miniplayer is active, not expanded watch page.
            return false;
        }
        View meta = findViewByResName(activity, "video_metadata_layout");
        if (meta != null && meta.isShown()) {
            return true;
        }
        View panel = findViewByResName(activity, "watch_panel");
        if (panel != null && panel.isShown()) {
            return true;
        }
        // In landscape fullscreen, watch_player fills the screen cleanly.
        return activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
    }

    private static boolean isInsideEngagementPanelOrComments(View view) {
        View cur = view;
        int hops = 0;
        while (cur != null && hops < 16) {
            int id = cur.getId();
            if (id != View.NO_ID) {
                try {
                    String name = cur.getResources().getResourceEntryName(id).toLowerCase(Locale.ROOT);
                    if (name.contains("engagement_panel") || name.contains("comment")) {
                        return true;
                    }
                    if (name.equals("video_metadata_layout") || name.equals("watch_panel")) {
                        return false;
                    }
                } catch (Resources.NotFoundException ignored) {
                }
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View pv) ? pv : null;
            hops++;
        }
        return false;
    }

    private static boolean isKnownNonOverflowActionButton(View view) {
        StringBuilder sb = new StringBuilder();
        collectQuickAccessibilityText(view, sb, 0);
        String text = sb.toString().trim().toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return false;
        }
        // Never reject explicit overflow / more buttons
        if (text.contains("more") || text.contains("overflow") || text.contains("action menu") || text.contains("options")) {
            return false;
        }
        for (String label : NON_OVERFLOW_ACTION_BUTTON_LABELS) {
            if (text.equals(label) || text.startsWith(label + " ")) {
                return true;
            }
        }
        return false;
    }

    private static void collectQuickAccessibilityText(View v, StringBuilder out, int depth) {
        if (v == null || depth > 4 || v.getVisibility() != View.VISIBLE) return;
        CharSequence cd = v.getContentDescription();
        if (!TextUtils.isEmpty(cd)) {
            if (out.length() > 0) out.append(' ');
            out.append(cd);
        }
        if (v instanceof TextView tv && !TextUtils.isEmpty(tv.getText())) {
            if (out.length() > 0) out.append(' ');
            out.append(tv.getText());
        }
        if (v instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectQuickAccessibilityText(vg.getChildAt(i), out, depth + 1);
            }
        }
    }

    @Nullable
    private static View findDeepestVisibleViewAt(View root, float rawX, float rawY) {
        if (root == null || root.getVisibility() != View.VISIBLE) {
            return null;
        }
        int[] loc = new int[2];
        root.getLocationOnScreen(loc);
        if (rawX < loc[0] || rawX > loc[0] + root.getWidth()
                || rawY < loc[1] || rawY > loc[1] + root.getHeight()) {
            return null;
        }
        if (root instanceof ViewGroup vg) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View hit = findDeepestVisibleViewAt(vg.getChildAt(i), rawX, rawY);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return root;
    }

    @Nullable
    private static View findClickableAncestor(View view) {
        View cur = view;
        for (int hops = 0; hops < 6 && cur != null; hops++) {
            if (cur.isClickable() && cur.isEnabled() && cur.getVisibility() == View.VISIBLE) {
                return cur;
            }
            ViewParent p = cur.getParent();
            cur = (p instanceof View pv) ? pv : null;
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Optional Portrait Player Settings Gear Hiding
    // -------------------------------------------------------------------------

    private static void syncPlayerGearHiding(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        View gear = findPlayerOverflowButton(activity);
        if (gear == null) {
            return;
        }
        boolean shouldHideInPortrait = isActive() && YouTubeAddonSettings.UNIFIED_MENUS_HIDE_PLAYER_GEAR.get();
        if (shouldHideInPortrait) {
            if (!hookedGearHideViews.containsKey(gear)) {
                hookedGearHideViews.put(gear, Boolean.TRUE);
                final WeakReference<View> gearRef = new WeakReference<>(gear);
                gear.getViewTreeObserver().addOnPreDrawListener(() -> {
                    View g = gearRef.get();
                    if (g == null || !g.isAttachedToWindow()) {
                        return true;
                    }
                    boolean hideNow = isActive()
                            && YouTubeAddonSettings.UNIFIED_MENUS_HIDE_PLAYER_GEAR.get()
                            && g.getResources().getConfiguration().orientation != Configuration.ORIENTATION_LANDSCAPE;
                    if (hideNow && g.getVisibility() == View.VISIBLE) {
                        g.setVisibility(View.GONE);
                    }
                    return true;
                });
            }
            if (gear.getResources().getConfiguration().orientation != Configuration.ORIENTATION_LANDSCAPE) {
                gear.setVisibility(View.GONE);
            }
        } else {
            if (gear.getVisibility() == View.GONE) {
                gear.setVisibility(View.VISIBLE);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Cloaking, Revealing & State Reset Helpers (zero stuck-cloak guarantee)
    // -------------------------------------------------------------------------

    private static void cloakDialog(@Nullable Dialog dialog, boolean nonFocusable) {
        if (dialog == null) return;
        try {
            Dialog prev = cloakedDialogRef.get();
            if (prev != null && prev != dialog && prev.isShowing()) {
                dismissQuietly(prev);
            }
            cloakedDialogRef = new WeakReference<>(dialog);
            Window w = dialog.getWindow();
            if (w != null) {
                WindowManager.LayoutParams lp = w.getAttributes();
                if (lp != null && savedDimAmount < 0f) {
                    savedDimAmount = lp.dimAmount;
                }
                w.setDimAmount(0f);
                if (nonFocusable) {
                    savedNotFocusableFlag = true;
                    w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                }
                View decor = w.getDecorView();
                if (decor != null) {
                    decor.setAlpha(0f);
                }
            }
        } catch (RuntimeException e) {
            Logger.printDebug(() -> "UnifiedMenus cloakDialog failed: " + e.getMessage());
        }
    }

    private static void cloakPopupWindow(@Nullable PopupWindow popup) {
        if (popup == null) return;
        try {
            PopupWindow prev = cloakedPopupRef.get();
            if (prev != null && prev != popup && prev.isShowing()) {
                dismissQuietly(prev);
            }
            cloakedPopupRef = new WeakReference<>(popup);
            View content = popup.getContentView();
            if (content != null) {
                content.setAlpha(0f);
            }
        } catch (RuntimeException e) {
            Logger.printDebug(() -> "UnifiedMenus cloakPopupWindow failed: " + e.getMessage());
        }
    }

    private static void revealDialog(@Nullable Dialog dialog) {
        if (dialog == null) return;
        try {
            Window w = dialog.getWindow();
            if (w != null) {
                if (savedNotFocusableFlag) {
                    w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                    savedNotFocusableFlag = false;
                }
                w.setDimAmount(savedDimAmount >= 0f ? savedDimAmount : 0.5f);
                View decor = w.getDecorView();
                if (decor != null && decor.getAlpha() < 1f) {
                    decor.setAlpha(1f);
                }
            }
        } catch (RuntimeException e) {
            Logger.printDebug(() -> "UnifiedMenus revealDialog failed: " + e.getMessage());
        } finally {
            clearCloakedDialogRef(dialog);
        }
    }

    private static void revealPopupWindow(@Nullable PopupWindow popup) {
        if (popup == null) return;
        try {
            View content = popup.getContentView();
            if (content != null && content.getAlpha() < 1f) {
                content.setAlpha(1f);
            }
        } catch (RuntimeException e) {
            Logger.printDebug(() -> "UnifiedMenus revealPopupWindow failed: " + e.getMessage());
        } finally {
            clearCloakedPopupRef(popup);
        }
    }

    private static void abortAndReveal(@Nullable Dialog preferredDialog, @Nullable PopupWindow preferredPopup) {
        Dialog cloakedDlg = cloakedDialogRef.get();
        PopupWindow cloakedPw = cloakedPopupRef.get();
        resetStateMachine(false);
        recycleHarvestedBitmaps();
        if (cloakedDlg != null) revealDialog(cloakedDlg);
        if (preferredDialog != null && preferredDialog != cloakedDlg) revealDialog(preferredDialog);
        if (cloakedPw != null) revealPopupWindow(cloakedPw);
        if (preferredPopup != null && preferredPopup != cloakedPw) revealPopupWindow(preferredPopup);
    }

    private static void dismissCloakedAndReset() {
        Dialog cloakedDlg = cloakedDialogRef.get();
        PopupWindow cloakedPw = cloakedPopupRef.get();
        resetStateMachine(false);
        dismissQuietly(cloakedDlg);
        dismissQuietly(cloakedPw);
        clearCloakedDialogRef(cloakedDlg);
        clearCloakedPopupRef(cloakedPw);
    }

    private static void resetStateMachine(boolean revealAnyCloaked) {
        state = STATE_IDLE;
        pendingReplayEntry = null;
        stopPollAndTimeout();
        if (revealAnyCloaked) {
            Dialog d = cloakedDialogRef.get();
            if (d != null) revealDialog(d);
            PopupWindow p = cloakedPopupRef.get();
            if (p != null) revealPopupWindow(p);
        }
    }

    private static void stopActivePoll() {
        if (activePollRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activePollRunnable);
            activePollRunnable = null;
        }
    }

    private static void stopPollAndTimeout() {
        stopActivePoll();
        if (activeTimeoutRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activeTimeoutRunnable);
            activeTimeoutRunnable = null;
        }
        if (activeSettleRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activeSettleRunnable);
            activeSettleRunnable = null;
        }
    }

    private static void armHardTimeout(long timeoutMs, final boolean revealOnTimeout) {
        if (activeTimeoutRunnable != null) {
            MAIN_HANDLER.removeCallbacks(activeTimeoutRunnable);
        }
        activeTimeoutRunnable = () -> {
            activeTimeoutRunnable = null;
            if (state == STATE_IDLE) {
                return;
            }
            if ((state == STATE_HARVEST_B || state == STATE_HARVEST_C)
                    && (!harvestedMenuA.isEmpty() || !harvestedMenuB.isEmpty())) {
                // Even if Menu B/C timed out, show what we already harvested!
                finishHarvestAndShow(cloakedDialogRef.get(), cloakedPopupRef.get());
            } else if (revealOnTimeout) {
                abortAndReveal(cloakedDialogRef.get(), cloakedPopupRef.get());
            } else {
                dismissCloakedAndReset();
            }
        };
        MAIN_HANDLER.postDelayed(activeTimeoutRunnable, timeoutMs);
    }

    private static void clearCloakedDialogRef(@Nullable Dialog dialog) {
        if (cloakedDialogRef.get() == dialog) {
            cloakedDialogRef = new WeakReference<>(null);
            savedDimAmount = -1f;
            savedNotFocusableFlag = false;
        }
    }

    private static void clearCloakedPopupRef(@Nullable PopupWindow popup) {
        if (cloakedPopupRef.get() == popup) {
            cloakedPopupRef = new WeakReference<>(null);
        }
    }

    private static void dismissUnifiedSheetQuietly() {
        Dialog sheet = activeUnifiedSheetRef.get();
        unifiedSheetShowing = false;
        activeUnifiedSheetRef = new WeakReference<>(null);
        dismissQuietly(sheet);
    }

    private static void dismissQuietly(@Nullable Dialog dialog) {
        if (dialog == null) return;
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void dismissQuietly(@Nullable PopupWindow popup) {
        if (popup == null) return;
        try {
            if (popup.isShowing()) {
                popup.dismiss();
            }
        } catch (RuntimeException ignored) {
        }
    }

    @Nullable
    private static View getRootView(@Nullable Dialog dlg, @Nullable PopupWindow pw) {
        if (dlg != null) {
            Window w = dlg.getWindow();
            return (w != null) ? w.getDecorView() : null;
        }
        if (pw != null) {
            return pw.getContentView();
        }
        return null;
    }

    private static boolean didFlyoutOpenSince(long beforeEventMs) {
        if (lastFlyoutEventMs != beforeEventMs) {
            return true;
        }
        Dialog d = lastObservedDialogRef.get();
        if (d != null && d != activeUnifiedSheetRef.get() && d.isShowing()) {
            return true;
        }
        PopupWindow p = lastObservedPopupRef.get();
        return p != null && p.isShowing();
    }

    // -------------------------------------------------------------------------
    // ElementsTapHandler Reflection & Protobuf Byte Matching
    // -------------------------------------------------------------------------

    private static void ensureTapHandlerReflectionResolved(Class<?> handlerClass) {
        if (cachedTapHandlerClass == handlerClass && cachedTapInvokeMethod != null) {
            return;
        }
        synchronized (YouTubeUnifiedMenusHelper.class) {
            if (cachedTapHandlerClass == handlerClass && cachedTapInvokeMethod != null) {
                return;
            }
            Method tapMethod = null;
            Field holderField = null;
            Method holderGetter = null;
            boolean directCmdField = false;

            Class<?> cur = handlerClass;
            while (cur != null && cur != Object.class && tapMethod == null) {
                for (Method m : cur.getDeclaredMethods()) {
                    if (m.getReturnType() != void.class) continue;
                    Class<?>[] params = m.getParameterTypes();
                    if (params.length == 3
                            && params[0] == View.class
                            && params[2] == MotionEvent.class) {
                        m.setAccessible(true);
                        tapMethod = m;
                        break;
                    }
                }
                cur = cur.getSuperclass();
            }

            cur = handlerClass;
            while (cur != null && cur != Object.class && holderField == null) {
                for (Field f : cur.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> ft = f.getType();
                    if (ft.isPrimitive() || ft == String.class) continue;
                    if (isElementsCommandClass(ft)) {
                        f.setAccessible(true);
                        holderField = f;
                        directCmdField = true;
                        break;
                    }
                    Method getter = findElementsCommandGetter(ft);
                    if (getter != null) {
                        f.setAccessible(true);
                        holderField = f;
                        holderGetter = getter;
                        directCmdField = false;
                        break;
                    }
                }
                cur = cur.getSuperclass();
            }

            cachedTapInvokeMethod = tapMethod;
            cachedCommandHolderField = holderField;
            cachedCommandHolderGetter = holderGetter;
            cachedCommandFieldIsDirect = directCmdField;
            cachedTapHandlerClass = handlerClass;
        }
    }

    private static boolean isElementsCommandClass(Class<?> cls) {
        String name = cls.getName();
        return name.endsWith("CommandOuterClass$Command")
                || name.equals("com.google.protos.youtube.elements.CommandOuterClass$Command");
    }

    @Nullable
    private static Method findElementsCommandGetter(Class<?> holderType) {
        try {
            for (Method m : holderType.getDeclaredMethods()) {
                if (m.getParameterTypes().length == 0
                        && !Modifier.isStatic(m.getModifiers())
                        && isElementsCommandClass(m.getReturnType())) {
                    m.setAccessible(true);
                    return m;
                }
            }
            for (Method m : holderType.getMethods()) {
                if (m.getParameterTypes().length == 0
                        && !Modifier.isStatic(m.getModifiers())
                        && isElementsCommandClass(m.getReturnType())) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    @Nullable
    private static byte[] extractTapHandlerCommandBytes(Object tapHandler) {
        try {
            ensureTapHandlerReflectionResolved(tapHandler.getClass());
            Field field = cachedCommandHolderField;
            if (field == null) return null;
            Object holderOrCmd = field.get(tapHandler);
            if (holderOrCmd == null) return null;
            Object cmdObj;
            if (cachedCommandFieldIsDirect) {
                cmdObj = holderOrCmd;
            } else {
                Method getter = cachedCommandHolderGetter;
                if (getter == null) return null;
                cmdObj = getter.invoke(holderOrCmd);
            }
            return (cmdObj != null) ? serializeCommand(cmdObj) : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static boolean invokeElementsTapHandler(Object tapHandler, @Nullable View anchor) {
        try {
            ensureTapHandlerReflectionResolved(tapHandler.getClass());
            Method tapMethod = cachedTapInvokeMethod;
            if (tapMethod == null) return false;
            try {
                tapMethod.invoke(tapHandler, new Object[]{null, null, null});
                return true;
            } catch (ReflectiveOperationException | RuntimeException firstErr) {
                View fallback = (anchor != null && anchor.isAttachedToWindow())
                        ? anchor
                        : findPlayerOverflowButton(currentActivityRef.get());
                if (fallback != null) {
                    tapMethod.invoke(tapHandler, new Object[]{fallback, null, null});
                    return true;
                }
                return false;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    @Nullable
    private static byte[] serializeCommand(Object command) {
        try {
            Method m = cachedProtoToByteArrayMethod;
            if (m == null || !m.getDeclaringClass().isInstance(command)) {
                m = command.getClass().getMethod("toByteArray");
                cachedProtoToByteArrayMethod = m;
            }
            Object result = m.invoke(command);
            return (result instanceof byte[] b) ? b : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static boolean isAdditionalSettingsCommandBytes(byte[] bytes) {
        return containsBytes(bytes, ADDITIONAL_SETTINGS_FIELD_TAG)
                || containsAsciiIgnoreCase(bytes, ADDITIONAL_SETTINGS_TOKEN);
    }

    private static boolean isSleepTimerCommandBytes(byte[] bytes) {
        return containsBytes(bytes, SLEEP_TIMER_SHEET_TOKEN)
                || containsAsciiIgnoreCase(bytes, SLEEP_TIMER_GENERIC_TOKEN);
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        int limit = haystack.length - needle.length;
        if (limit < 0) return false;
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    private static boolean containsAsciiIgnoreCase(byte[] haystack, byte[] lowerNeedle) {
        int limit = haystack.length - lowerNeedle.length;
        if (limit < 0) return false;
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < lowerNeedle.length; j++) {
                byte b = haystack[i + j];
                if (b >= 'A' && b <= 'Z') b = (byte) (b + 32);
                if (b != lowerNeedle[j]) continue outer;
            }
            return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Utility Helpers (Player overflow lookup, synthetic tap, localized labels, lifecycle)
    // -------------------------------------------------------------------------

    @Nullable
    private static View findPlayerOverflowButton(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        Resources res = activity.getResources();
        String pkg = activity.getPackageName();
        for (String idName : OVERFLOW_BUTTON_ID_NAMES) {
            int id = res.getIdentifier(idName, "id", pkg);
            if (id == 0) continue;
            View found = activity.findViewById(id);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    @Nullable
    private static View findViewByResName(@Nullable Activity activity, String resName) {
        if (activity == null) return null;
        int id = activity.getResources().getIdentifier(resName, "id", activity.getPackageName());
        return (id != 0) ? activity.findViewById(id) : null;
    }

    private static void dispatchSyntheticTap(View view) {
        try {
            int w = view.getWidth();
            int h = view.getHeight();
            float x = (w > 0) ? w * 0.5f : 10f;
            float y = (h > 0) ? h * 0.5f : 10f;
            long downTime = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
            MotionEvent up = MotionEvent.obtain(downTime, downTime + 20L, MotionEvent.ACTION_UP, x, y, 0);
            try {
                view.dispatchTouchEvent(down);
                view.dispatchTouchEvent(up);
            } finally {
                down.recycle();
                up.recycle();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void recycleQuietly(@Nullable AccessibilityNodeInfo info) {
        if (info != null) {
            try {
                info.recycle();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static void resolveLocalizedLabelsOnce(@Nullable Context ctx) {
        if (stringsResolved || ctx == null) {
            return;
        }
        synchronized (YouTubeUnifiedMenusHelper.class) {
            if (stringsResolved) {
                return;
            }
            Set<String> set = new LinkedHashSet<>();
            try {
                Resources res = ctx.getResources();
                String pkg = ctx.getPackageName();
                for (String resName : ADDITIONAL_SETTINGS_RES_NAMES) {
                    int id = res.getIdentifier(resName, "string", pkg);
                    if (id == 0) continue;
                    String val = res.getString(id);
                    if (!TextUtils.isEmpty(val)) {
                        String trimmed = val.trim().toLowerCase(Locale.ROOT);
                        if (!trimmed.isEmpty() && trimmed.length() <= 48) {
                            set.add(trimmed);
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
            set.addAll(Arrays.asList(FALLBACK_MORE_LABELS));
            moreRowLabels.clear();
            moreRowLabels.addAll(set);
            stringsResolved = true;
        }
    }

    private static void registerLifecycleOnce(Activity activity) {
        if (lifecycleRegistered) {
            return;
        }
        Application app = activity.getApplication();
        if (app == null) {
            return;
        }
        synchronized (YouTubeUnifiedMenusHelper.class) {
            if (lifecycleRegistered) {
                return;
            }
            lifecycleRegistered = true;
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity act, @Nullable Bundle savedInstanceState) {
                    if (isMainActivity(act)) {
                        currentActivityRef = new WeakReference<>(act);
                        MAIN_HANDLER.post(() -> installWindowTouchObserver(act));
                    }
                }

                @Override
                public void onActivityStarted(@NonNull Activity act) {
                    if (isMainActivity(act)) {
                        currentActivityRef = new WeakReference<>(act);
                    }
                }

                @Override
                public void onActivityResumed(@NonNull Activity act) {
                    if (isMainActivity(act)) {
                        currentActivityRef = new WeakReference<>(act);
                        installWindowTouchObserver(act);
                        syncPlayerGearHiding(act);
                    }
                }

                @Override
                public void onActivityPaused(@NonNull Activity act) {
                    if (isMainActivity(act) && state != STATE_IDLE) {
                        resetStateMachine(true);
                    }
                }

                @Override
                public void onActivityStopped(@NonNull Activity act) {
                }

                @Override
                public void onActivitySaveInstanceState(@NonNull Activity act, @NonNull Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(@NonNull Activity act) {
                    if (currentActivityRef.get() == act) {
                        resetStateMachine(false);
                        dismissUnifiedSheetQuietly();
                    }
                }
            });
        }
    }

    private static boolean isMainActivity(@Nullable Activity activity) {
        if (activity == null) return false;
        String name = activity.getClass().getName();
        return name.endsWith(".MainActivity")
                || name.endsWith(".WatchWhileActivity")
                || name.contains("watchwhile");
    }

    // -------------------------------------------------------------------------
    // Clean delegating Window.Callback for MainActivity tap-zone classification
    // -------------------------------------------------------------------------

    private static final class TouchObserverWindowCallback implements Window.Callback {
        private final WeakReference<Activity> activityRef;
        private final Window.Callback delegate;
        private final int touchSlop;
        private float downRawX = -1f;
        private float downRawY = -1f;

        TouchObserverWindowCallback(Activity activity, Window.Callback delegate) {
            this.activityRef = new WeakReference<>(activity);
            this.delegate = delegate;
            this.touchSlop = ViewConfiguration.get(activity).getScaledTouchSlop();
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            if (event != null && isActive()) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                } else if (action == MotionEvent.ACTION_UP) {
                    float upX = event.getRawX();
                    float upY = event.getRawY();
                    float dx = Math.abs(upX - downRawX);
                    float dy = Math.abs(upY - downRawY);
                    if (dx <= touchSlop * 2.5f && dy <= touchSlop * 2.5f) {
                        Activity act = activityRef.get();
                        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                            try {
                                onActivityTouchUp(act, upX, upY);
                            } catch (RuntimeException ignored) {
                            }
                        }
                    }
                }
            }
            return delegate.dispatchTouchEvent(event);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            return delegate.dispatchKeyEvent(event);
        }

        @Override
        public boolean dispatchKeyShortcutEvent(KeyEvent event) {
            return delegate.dispatchKeyShortcutEvent(event);
        }

        @Override
        public boolean dispatchTrackballEvent(MotionEvent event) {
            return delegate.dispatchTrackballEvent(event);
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent event) {
            return delegate.dispatchGenericMotionEvent(event);
        }

        @Override
        public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent event) {
            return delegate.dispatchPopulateAccessibilityEvent(event);
        }

        @Nullable
        @Override
        public View onCreatePanelView(int featureId) {
            return delegate.onCreatePanelView(featureId);
        }

        @Override
        public boolean onCreatePanelMenu(int featureId, @NonNull Menu menu) {
            return delegate.onCreatePanelMenu(featureId, menu);
        }

        @Override
        public boolean onPreparePanel(int featureId, @Nullable View view, @NonNull Menu menu) {
            return delegate.onPreparePanel(featureId, view, menu);
        }

        @Override
        public boolean onMenuOpened(int featureId, @NonNull Menu menu) {
            return delegate.onMenuOpened(featureId, menu);
        }

        @Override
        public boolean onMenuItemSelected(int featureId, @NonNull MenuItem item) {
            return delegate.onMenuItemSelected(featureId, item);
        }

        @Override
        public void onWindowAttributesChanged(WindowManager.LayoutParams attrs) {
            delegate.onWindowAttributesChanged(attrs);
        }

        @Override
        public void onContentChanged() {
            delegate.onContentChanged();
        }

        @Override
        public void onWindowFocusChanged(boolean hasFocus) {
            delegate.onWindowFocusChanged(hasFocus);
        }

        @Override
        public void onAttachedToWindow() {
            delegate.onAttachedToWindow();
        }

        @Override
        public void onDetachedFromWindow() {
            delegate.onDetachedFromWindow();
        }

        @Override
        public void onPanelClosed(int featureId, @NonNull Menu menu) {
            delegate.onPanelClosed(featureId, menu);
        }

        @Override
        public boolean onSearchRequested() {
            return delegate.onSearchRequested();
        }

        @Override
        public boolean onSearchRequested(SearchEvent searchEvent) {
            return delegate.onSearchRequested(searchEvent);
        }

        @Nullable
        @Override
        public ActionMode onWindowStartingActionMode(ActionMode.Callback callback) {
            return delegate.onWindowStartingActionMode(callback);
        }

        @Nullable
        @Override
        public ActionMode onWindowStartingActionMode(ActionMode.Callback callback, int type) {
            return delegate.onWindowStartingActionMode(callback, type);
        }

        @Override
        public void onActionModeStarted(ActionMode mode) {
            delegate.onActionModeStarted(mode);
        }

        @Override
        public void onActionModeFinished(ActionMode mode) {
            delegate.onActionModeFinished(mode);
        }

        @Override
        public void onProvideKeyboardShortcuts(
                List<KeyboardShortcutGroup> data,
                @Nullable Menu menu,
                int deviceId
        ) {
            delegate.onProvideKeyboardShortcuts(data, menu, deviceId);
        }

        @Override
        public void onPointerCaptureChanged(boolean hasCapture) {
            delegate.onPointerCaptureChanged(hasCapture);
        }
    }
}
