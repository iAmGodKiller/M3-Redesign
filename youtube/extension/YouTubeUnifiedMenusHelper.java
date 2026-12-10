package app.morphe.extension.youtube.patches.fullscreen;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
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
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.RadioButton;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.theme.ThemeUtils;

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
 * In-place "Unified menus" engine for YouTube:
 *
 * Keeps YouTube's preexisting native three-dot bottom sheet (Save, Report, etc.) completely
 * untouched as the single sheet shown to the user, silently reads live Player Settings and
 * flattened "More" options in the background, and appends those options directly inside the
 * preexisting bottom sheet matching its exact native row height, padding, font, colors,
 * dividers, icons, and ripple.
 */
@SuppressWarnings("unused")
public final class YouTubeUnifiedMenusHelper {

    private static final String INJECTED_SECTION_TAG = "morphe_yt_unified_menus_injected";

    private static final int SOURCE_PLAYER_MAIN = 2;
    private static final int SOURCE_PLAYER_MORE = 3;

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

    // Feed-card / picker / non-action-bar labels used to ensure we NEVER touch wrong sheets.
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

    // State machine
    private static final int STATE_IDLE = 0;
    private static final int STATE_VERIFY_HOST_A = 1;
    private static final int STATE_BG_HARVEST_B = 2;
    private static final int STATE_BG_HARVEST_C = 3;
    private static final int STATE_REOPEN_HOST_A = 4;
    private static final int STATE_GEAR_VERIFY_B = 5;
    private static final int STATE_GEAR_HARVEST_C = 6;
    private static final int STATE_GEAR_REOPEN_B = 7;
    private static final int STATE_REPLAY_B = 8;
    private static final int STATE_REPLAY_C_NAV = 9;
    private static final int STATE_REPLAY_C_CLICK = 10;
    private static final int STATE_REPLAY_SETTLE = 11;
    private static final int STATE_REPLAY_TOGGLE_B = 12;
    private static final int STATE_REPLAY_TOGGLE_C = 13;

    // Touch classification zones
    private static final int TAP_ZONE_OTHER = 0;
    private static final int TAP_ZONE_WATCH_ACTION_BAR = 1;
    private static final int TAP_ZONE_PLAYER_OVERLAY = 2;

    // Timings
    private static final long TAP_INTERCEPT_WINDOW_MS = 1000L;
    private static final long POLL_INTERVAL_MS = 28L;
    private static final long HARVEST_HARD_TIMEOUT_MS = 1250L;
    private static final long REOPEN_HARD_TIMEOUT_MS = 850L;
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
    private static volatile long bypassUntilMs = 0L;

    // Preexisting host dialog (YouTube's real native three-dot DialogA or gear DialogB)
    private static volatile WeakReference<Dialog> hostDialogRef = new WeakReference<>(null);
    private static final Set<String> hostExistingKeys = new HashSet<>();
    @Nullable
    private static NativeRowMetrics hostMetrics = null;

    // State machine runtime fields
    private static volatile int state = STATE_IDLE;
    private static int pollCount = 0;
    private static boolean sawInitialRows = false;
    private static boolean moreTriggeredInReplay = false;

    private static final List<InjectedEntry> harvestedB = new ArrayList<>();
    private static final List<InjectedEntry> harvestedC = new ArrayList<>();
    private static final List<InjectedEntry> pendingReopenEntries = new ArrayList<>();
    private static final Set<String> menuBSignature = new HashSet<>();
    private static final Set<String> replayPreClickSignature = new HashSet<>();

    @Nullable
    private static InjectedEntry pendingReplayEntry = null;
    private static WeakReference<Object> capturedMoreHandlerRef = new WeakReference<>(null);
    private static WeakReference<Object> capturedSleepTimerHandlerRef = new WeakReference<>(null);

    // Observed dialogs & popups
    private static WeakReference<Dialog> lastObservedDialogRef = new WeakReference<>(null);
    private static WeakReference<PopupWindow> lastObservedPopupRef = new WeakReference<>(null);
    private static volatile long lastFlyoutEventMs = 0L;

    // Cloaked background dialog / popup refs (ONLY ever used for temporary background reads/replays)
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

    public static void refreshFromSettings() {
        MAIN_HANDLER.post(() -> {
            if (!isActive()) {
                resetStateMachine(true);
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

    public static void onBottomSheetDialogCreated(@Nullable Dialog dialog) {
        if (!isActive() || dialog == null) {
            return;
        }
        if (YouTubeSleepTimerHelper.isAutomationActive()) {
            return;
        }

        lastObservedDialogRef = new WeakReference<>(dialog);
        lastFlyoutEventMs = SystemClock.uptimeMillis();

        int curState = state;
        if (curState == STATE_IDLE) {
            if (SystemClock.uptimeMillis() < bypassUntilMs) {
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
                beginVerifyHostMenuA(dialog);
            } else if (lastTapZone == TAP_ZONE_PLAYER_OVERLAY
                    && YouTubeAddonSettings.UNIFIED_MENUS_UNIFY_PLAYER_GEAR.get()
                    && YouTubeAddonSettings.UNIFIED_MENUS_FLATTEN_MORE.get()) {
                beginVerifyGearMenuB(dialog);
            }
            return;
        }

        if (curState == STATE_REOPEN_HOST_A) {
            // YouTube reopened its real preexisting three-dot menu (Save, Report); inject our entries right in!
            hostDialogRef = new WeakReference<>(dialog);
            pollCount = 0;
            sawInitialRows = false;
            schedulePoll(dialog, null);
            return;
        }

        if (curState == STATE_GEAR_REOPEN_B) {
            // YouTube reopened its real preexisting player settings sheet; hide More & inject Menu C right in!
            hostDialogRef = new WeakReference<>(dialog);
            pollCount = 0;
            sawInitialRows = false;
            schedulePoll(dialog, null);
            return;
        }

        if (curState == STATE_REPLAY_SETTLE) {
            MAIN_HANDLER.post(() -> onReplayTargetSheetOpened(dialog, null));
            return;
        }

        if (curState == STATE_BG_HARVEST_B
                || curState == STATE_BG_HARVEST_C
                || curState == STATE_GEAR_HARVEST_C
                || curState == STATE_REPLAY_B
                || curState == STATE_REPLAY_C_NAV
                || curState == STATE_REPLAY_C_CLICK
                || curState == STATE_REPLAY_TOGGLE_B
                || curState == STATE_REPLAY_TOGGLE_C) {
            boolean keepHostFocused = (curState == STATE_BG_HARVEST_B
                    || curState == STATE_BG_HARVEST_C
                    || curState == STATE_REPLAY_TOGGLE_B
                    || curState == STATE_REPLAY_TOGGLE_C);
            cloakDialog(dialog, keepHostFocused);
            schedulePoll(dialog, null);
        }
    }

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
        if (curState == STATE_REPLAY_SETTLE) {
            MAIN_HANDLER.post(() -> onReplayTargetSheetOpened(null, popupWindow));
            return;
        }

        if (curState == STATE_BG_HARVEST_B
                || curState == STATE_BG_HARVEST_C
                || curState == STATE_GEAR_HARVEST_C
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

    public static void onElementsTapHandlerCreated(@Nullable Object tapHandler) {
        if (!isActive() || tapHandler == null) {
            return;
        }
        int curState = state;
        if (curState == STATE_IDLE
                || curState == STATE_VERIFY_HOST_A
                || curState == STATE_REOPEN_HOST_A
                || curState == STATE_REPLAY_SETTLE) {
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

    public static void onCommandExecuted(
            @Nullable Object router,
            @Nullable Object command,
            @Nullable Map<?, ?> context
    ) {
        // Handled natively via in-place host views + ElementsTapHandler + silent replay.
    }

    // -------------------------------------------------------------------------
    // Flow 1: Preexisting Three-Dot Menu (DialogA) Verification & Background Read
    // -------------------------------------------------------------------------

    private static void beginVerifyHostMenuA(Dialog dialogA) {
        resetStateMachine(false);
        state = STATE_VERIFY_HOST_A;
        hostDialogRef = new WeakReference<>(dialogA);
        hostExistingKeys.clear();
        hostMetrics = null;
        pollCount = 0;
        sawInitialRows = false;
        recycleEntries(harvestedB);
        recycleEntries(harvestedC);
        recycleEntries(pendingReopenEntries);
        menuBSignature.clear();
        capturedMoreHandlerRef = new WeakReference<>(null);
        capturedSleepTimerHandlerRef = new WeakReference<>(null);

        // NOTE: Never cloak dialogA! Let YouTube's preexisting menu open normally.
        armHardTimeout(HARVEST_HARD_TIMEOUT_MS, false);
        schedulePoll(dialogA, null);
    }

    private static void beginVerifyGearMenuB(Dialog dialogB) {
        resetStateMachine(false);
        state = STATE_GEAR_VERIFY_B;
        hostDialogRef = new WeakReference<>(dialogB);
        hostExistingKeys.clear();
        hostMetrics = null;
        pollCount = 0;
        sawInitialRows = false;
        recycleEntries(harvestedB);
        recycleEntries(harvestedC);
        recycleEntries(pendingReopenEntries);
        menuBSignature.clear();
        capturedMoreHandlerRef = new WeakReference<>(null);
        capturedSleepTimerHandlerRef = new WeakReference<>(null);

        armHardTimeout(HARVEST_HARD_TIMEOUT_MS, false);
        schedulePoll(dialogB, null);
    }

    private static void startBackgroundPlayerHarvest() {
        Activity act = currentActivityRef.get();
        View overflowBtn = (act != null) ? findPlayerOverflowButton(act) : null;
        if (!YouTubeAddonSettings.UNIFIED_MENUS_INCLUDE_PLAYER.get() || overflowBtn == null) {
            resetStateMachine(false);
            return;
        }

        state = STATE_BG_HARVEST_B;
        pollCount = 0;
        sawInitialRows = false;
        capturedMoreHandlerRef = new WeakReference<>(null);

        final long beforeEventMs = lastFlyoutEventMs;
        if (!overflowBtn.performClick()) {
            dispatchSyntheticTap(overflowBtn);
        }

        MAIN_HANDLER.postDelayed(() -> {
            if (state != STATE_BG_HARVEST_B || lastFlyoutEventMs != beforeEventMs) {
                return;
            }
            Dialog existingDlg = lastObservedDialogRef.get();
            if (existingDlg != null && existingDlg != hostDialogRef.get() && existingDlg.isShowing()) {
                cloakDialog(existingDlg, true);
                schedulePoll(existingDlg, null);
                return;
            }
            PopupWindow existingPopup = lastObservedPopupRef.get();
            if (existingPopup != null && existingPopup.isShowing()) {
                cloakPopupWindow(existingPopup);
                schedulePoll(null, existingPopup);
                return;
            }
            resetStateMachine(false);
        }, 120L);
    }

    private static void transitionBgHarvestBToC(
            @Nullable Dialog dialogB,
            @Nullable PopupWindow popupB,
            @Nullable ExtractedRow moreRow
    ) {
        Object moreHandler = capturedMoreHandlerRef.get();
        if (!YouTubeAddonSettings.UNIFIED_MENUS_FLATTEN_MORE.get()
                || (moreHandler == null && moreRow == null)) {
            finishBackgroundHarvestAndInject(dialogB, popupB);
            return;
        }

        state = STATE_BG_HARVEST_C;
        pollCount = 0;
        sawInitialRows = false;

        boolean invoked = false;
        if (moreHandler != null) {
            invoked = invokeElementsTapHandler(moreHandler, moreRow != null ? moreRow.clickTarget : null);
        }
        if (!invoked && moreRow != null) {
            clickExtractedRow(moreRow);
        }
        schedulePoll(dialogB, popupB);
    }

    private static void finishBackgroundHarvestAndInject(
            @Nullable Dialog bgDialog,
            @Nullable PopupWindow bgPopup
    ) {
        dismissQuietly(bgDialog);
        dismissQuietly(bgPopup);
        Dialog cloakedDlg = cloakedDialogRef.get();
        if (cloakedDlg != null && cloakedDlg != bgDialog && cloakedDlg != hostDialogRef.get()) {
            dismissQuietly(cloakedDlg);
        }
        PopupWindow cloakedPw = cloakedPopupRef.get();
        if (cloakedPw != null && cloakedPw != bgPopup) {
            dismissQuietly(cloakedPw);
        }
        clearCloakedDialogRef(bgDialog);
        clearCloakedDialogRef(cloakedDlg);
        clearCloakedPopupRef(bgPopup);
        clearCloakedPopupRef(cloakedPw);

        // Combine harvested Menu B + Menu C entries, deduplicating against hostDialog's existing rows.
        List<InjectedEntry> toInject = buildCombinedInjectedList(harvestedB, harvestedC, hostExistingKeys);
        harvestedB.clear();
        harvestedC.clear();

        if (toInject.isEmpty()) {
            resetStateMachine(false);
            return;
        }

        // Case 1: Preexisting DialogA stayed open on screen -> inject right into it immediately!
        Dialog hostDlg = hostDialogRef.get();
        if (hostDlg != null && hostDlg.isShowing()) {
            stopPollAndTimeout();
            state = STATE_IDLE;
            boolean placeAbove = "PLAYER_FIRST".equals(YouTubeAddonSettings.UNIFIED_MENUS_SECTION_ORDER.get());
            injectEntriesIntoHostDialog(hostDlg, toInject, hostMetrics, placeAbove, false);
            return;
        }

        // Case 2: YouTube's BottomSheetController auto-dismissed DialogA when opening DialogB.
        // Re-open YouTube's real preexisting DialogA and inject toInject on its very first frame!
        Activity act = currentActivityRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed()) {
            recycleEntries(toInject);
            resetStateMachine(false);
            return;
        }
        pendingReopenEntries.clear();
        pendingReopenEntries.addAll(toInject);
        state = STATE_REOPEN_HOST_A;
        pollCount = 0;
        sawInitialRows = false;
        armHardTimeout(REOPEN_HARD_TIMEOUT_MS, false);
        triggerActionBarOverflowReopen(act);
    }

    private static void finishGearHarvestAndReopenB(@Nullable Dialog bgDialog, @Nullable PopupWindow bgPopup) {
        dismissQuietly(bgDialog);
        dismissQuietly(bgPopup);
        Dialog cloakedDlg = cloakedDialogRef.get();
        if (cloakedDlg != null && cloakedDlg != bgDialog) {
            dismissQuietly(cloakedDlg);
        }
        PopupWindow cloakedPw = cloakedPopupRef.get();
        if (cloakedPw != null && cloakedPw != bgPopup) {
            dismissQuietly(cloakedPw);
        }
        clearCloakedDialogRef(bgDialog);
        clearCloakedDialogRef(cloakedDlg);
        clearCloakedPopupRef(bgPopup);
        clearCloakedPopupRef(cloakedPw);

        List<InjectedEntry> toInject = buildCombinedInjectedList(Collections.emptyList(), harvestedC, hostExistingKeys);
        harvestedC.clear();
        if (toInject.isEmpty()) {
            resetStateMachine(false);
            return;
        }

        Activity act = currentActivityRef.get();
        View overflowBtn = (act != null) ? findPlayerOverflowButton(act) : null;
        if (overflowBtn == null) {
            recycleEntries(toInject);
            resetStateMachine(false);
            return;
        }

        pendingReopenEntries.clear();
        pendingReopenEntries.addAll(toInject);
        state = STATE_GEAR_REOPEN_B;
        pollCount = 0;
        sawInitialRows = false;
        armHardTimeout(REOPEN_HARD_TIMEOUT_MS, false);
        if (!overflowBtn.performClick()) {
            dispatchSyntheticTap(overflowBtn);
        }
    }

    private static List<InjectedEntry> buildCombinedInjectedList(
            List<InjectedEntry> sectionB,
            List<InjectedEntry> sectionC,
            Set<String> alreadyInHost
    ) {
        List<InjectedEntry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>(alreadyInHost);

        for (int i = 0; i < sectionB.size(); i++) {
            InjectedEntry e = sectionB.get(i);
            if (!e.normalizedKey.isEmpty() && seen.add(e.normalizedKey)) {
                out.add(e);
            } else {
                recycleEntry(e);
            }
        }

        boolean firstCAdded = false;
        boolean hadB = !out.isEmpty();
        for (int i = 0; i < sectionC.size(); i++) {
            InjectedEntry e = sectionC.get(i);
            if (!e.normalizedKey.isEmpty() && seen.add(e.normalizedKey)) {
                if (!firstCAdded && hadB) {
                    e.dividerBefore = true;
                }
                firstCAdded = true;
                out.add(e);
            } else {
                recycleEntry(e);
            }
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // In-Place Injection into YouTube's Preexisting Bottom Sheet
    // -------------------------------------------------------------------------

    private static void injectEntriesIntoHostDialog(
            @NonNull Dialog hostDialog,
            @NonNull List<InjectedEntry> entries,
            @Nullable NativeRowMetrics fallbackMetrics,
            boolean placeAboveExisting,
            boolean hideMoreRowInHost
    ) {
        try {
            Window window = hostDialog.getWindow();
            View decor = (window != null) ? window.getDecorView() : null;
            if (decor == null || entries.isEmpty()) {
                recycleEntries(entries);
                return;
            }
            if (decor.findViewWithTag(INJECTED_SECTION_TAG) != null) {
                recycleEntries(entries);
                return;
            }

            List<ExtractedRow> liveHostRows = extractMenuRows(decor);
            if (hideMoreRowInHost) {
                for (int i = 0; i < liveHostRows.size(); i++) {
                    ExtractedRow r = liveHostRows.get(i);
                    if (isMoreRow(r.normalizedKey)) {
                        r.rowView.setVisibility(View.GONE);
                    }
                }
            }

            Context ctx = hostDialog.getContext();
            NativeRowMetrics metrics = NativeRowMetrics.measureFrom(hostDialog, decor, liveHostRows, fallbackMetrics);
            float density = ctx.getResources().getDisplayMetrics().density;

            ViewGroup listContainer = findBestMenuListContainer(decor, density);
            if (listContainer == null) {
                recycleEntries(entries);
                return;
            }

            // Build the native-styled section containing the appended rows
            LinearLayout sectionContainer = new LinearLayout(ctx);
            sectionContainer.setTag(INJECTED_SECTION_TAG);
            sectionContainer.setOrientation(LinearLayout.VERTICAL);
            sectionContainer.setLayoutParams(new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            if (!placeAboveExisting) {
                sectionContainer.addView(createNativeDivider(ctx, metrics.dividerColor, density));
            }

            final WeakReference<Dialog> hostDlgRef = new WeakReference<>(hostDialog);
            for (int i = 0; i < entries.size(); i++) {
                InjectedEntry entry = entries.get(i);
                if (i > 0 && entry.dividerBefore) {
                    sectionContainer.addView(createNativeDivider(ctx, metrics.dividerColor, density));
                }
                View rowView = buildNativeStyledRow(ctx, entry, metrics, density, hostDlgRef);
                sectionContainer.addView(rowView);
            }

            if (placeAboveExisting) {
                sectionContainer.addView(createNativeDivider(ctx, metrics.dividerColor, density));
            }

            // Recycle captured bitmaps cleanly when the preexisting dialog detaches/dismisses
            final List<Bitmap> ownedBitmaps = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).iconBitmap != null) {
                    ownedBitmaps.add(entries.get(i).iconBitmap);
                }
            }
            sectionContainer.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    for (int i = 0; i < ownedBitmaps.size(); i++) {
                        Bitmap b = ownedBitmaps.get(i);
                        if (b != null && !b.isRecycled()) {
                            try {
                                b.recycle();
                            } catch (RuntimeException ignored) {
                            }
                        }
                    }
                    ownedBitmaps.clear();
                }
            });

            // Attach into YouTube's preexisting list container seamlessly
            if (listContainer instanceof ListView lv) {
                sectionContainer.setLayoutParams(new ListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                ));
                if (placeAboveExisting) {
                    lv.addHeaderView(sectionContainer, null, false);
                } else {
                    lv.addFooterView(sectionContainer, null, false);
                }
            } else {
                attachSectionBesideContainer(ctx, listContainer, sectionContainer, placeAboveExisting);
            }

            // Expand preexisting BottomSheetBehavior so all appended rows are smoothly visible
            decor.post(() -> expandBottomSheetBehavior(hostDialog, decor));
        } catch (RuntimeException e) {
            Logger.printException(() -> "Failed injecting rows into preexisting YouTube menu", e);
            recycleEntries(entries);
        }
    }

    private static void attachSectionBesideContainer(
            Context ctx,
            ViewGroup listContainer,
            LinearLayout sectionContainer,
            boolean placeAboveExisting
    ) {
        ViewParent vp = listContainer.getParent();
        if (!(vp instanceof ViewGroup parent)) {
            return;
        }
        int idx = parent.indexOfChild(listContainer);
        if (idx < 0) {
            return;
        }

        // If already inside a vertical LinearLayout that sits inside a ScrollView, insert directly!
        if (parent instanceof LinearLayout ll
                && ll.getOrientation() == LinearLayout.VERTICAL
                && hasScrollableAncestor(parent)) {
            ll.addView(sectionContainer, placeAboveExisting ? idx : idx + 1);
            return;
        }

        // Otherwise wrap listContainer + sectionContainer together inside one native ScrollView
        // at listContainer's exact slot inside YouTube's preexisting bottom sheet!
        ViewGroup.LayoutParams origLp = listContainer.getLayoutParams();
        parent.removeViewAt(idx);

        ScrollView unifiedScroll = new ScrollView(ctx);
        unifiedScroll.setVerticalScrollBarEnabled(false);
        unifiedScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        unifiedScroll.setFillViewport(false);

        LinearLayout stack = new LinearLayout(ctx);
        stack.setOrientation(LinearLayout.VERTICAL);

        listContainer.setNestedScrollingEnabled(false);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );

        if (placeAboveExisting) {
            stack.addView(sectionContainer, secLp);
            stack.addView(listContainer, listLp);
        } else {
            stack.addView(listContainer, listLp);
            stack.addView(sectionContainer, secLp);
        }

        unifiedScroll.addView(stack, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        int maxHeight = Math.round(ctx.getResources().getDisplayMetrics().heightPixels * 0.80f);
        unifiedScroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            if (v.getHeight() > maxHeight) {
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp != null && lp.height != maxHeight) {
                    lp.height = maxHeight;
                    v.setLayoutParams(lp);
                }
            }
        });

        ViewGroup.LayoutParams scrollLp = (origLp != null)
                ? origLp
                : new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
        scrollLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        parent.addView(unifiedScroll, idx, scrollLp);
    }

    private static boolean hasScrollableAncestor(View view) {
        ViewParent p = view.getParent();
        int hops = 0;
        while (p != null && hops < 6) {
            if (p instanceof ScrollView || p.getClass().getSimpleName().contains("NestedScrollView")) {
                return true;
            }
            p = p.getParent();
            hops++;
        }
        return false;
    }

    private static void expandBottomSheetBehavior(Dialog dialog, View decor) {
        try {
            Context ctx = dialog.getContext();
            int sheetId = ctx.getResources().getIdentifier("design_bottom_sheet", "id", ctx.getPackageName());
            View sheet = (sheetId != 0) ? decor.findViewById(sheetId) : null;
            if (sheet == null) {
                return;
            }
            ViewGroup.LayoutParams lp = sheet.getLayoutParams();
            if (lp == null) {
                return;
            }
            Method getBehavior = null;
            try {
                getBehavior = lp.getClass().getMethod("getBehavior");
            } catch (NoSuchMethodException ignored) {
                return;
            }
            Object behavior = getBehavior.invoke(lp);
            if (behavior == null) {
                return;
            }
            try {
                Method setSkipCollapsed = behavior.getClass().getMethod("setSkipCollapsed", boolean.class);
                setSkipCollapsed.invoke(behavior, true);
            } catch (ReflectiveOperationException ignored) {
            }
            try {
                Method setState = behavior.getClass().getMethod("setState", int.class);
                setState.invoke(behavior, 3); // BottomSheetBehavior.STATE_EXPANDED
            } catch (ReflectiveOperationException ignored) {
            }
            sheet.requestLayout();
        } catch (ReflectiveOperationException | RuntimeException e) {
            Logger.printDebug(() -> "BottomSheetBehavior expand skipped: " + e.getMessage());
        }
    }

    private static View createNativeDivider(Context ctx, int color, float density) {
        FrameLayout wrap = new FrameLayout(ctx);
        int vPad = Math.round(6f * density);
        wrap.setPadding(0, vPad, 0, vPad);
        View line = new View(ctx);
        line.setBackgroundColor(color);
        wrap.addView(line, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Math.max(1, Math.round(1f * density))
        ));
        return wrap;
    }

    @SuppressWarnings("UseSwitchCompatOrMaterialCode")
    private static View buildNativeStyledRow(
            Context ctx,
            InjectedEntry entry,
            NativeRowMetrics metrics,
            float density,
            WeakReference<Dialog> hostDialogRef
    ) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(metrics.rowHeightPx);
        int padV = Math.round(10f * density);
        row.setPadding(metrics.padLeftPx, padV, metrics.padRightPx, padV);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        if (entry.isEnabled) {
            row.setClickable(true);
            row.setFocusable(true);
            TypedValue outVal = new TypedValue();
            if (ctx.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)
                    && outVal.resourceId != 0) {
                row.setBackgroundResource(outVal.resourceId);
            }
        } else {
            row.setClickable(false);
            row.setFocusable(false);
            row.setAlpha(0.42f);
        }

        // Left icon (real native Bitmap captured directly from YouTube's Menu B / Menu C row)
        ImageView iconView = new ImageView(ctx);
        iconView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (entry.iconBitmap != null && !entry.iconBitmap.isRecycled()) {
            iconView.setImageDrawable(new BitmapDrawable(ctx.getResources(), entry.iconBitmap));
        } else {
            iconView.setImageDrawable(new MinimalFallbackIconDrawable(metrics.primaryTextColor, density));
        }
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(metrics.iconSizePx, metrics.iconSizePx);
        iconLp.rightMargin = metrics.iconGapPx;
        row.addView(iconView, iconLp);

        // Primary title styled identically to YouTube's preexisting rows (Save / Report)
        TextView titleTv = new TextView(ctx);
        titleTv.setText(entry.title);
        titleTv.setTextColor(metrics.primaryTextColor);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, metrics.textSizePx);
        if (metrics.typeface != null) {
            titleTv.setTypeface(metrics.typeface);
        }
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
        );
        titleLp.rightMargin = Math.round(12f * density);
        row.addView(titleTv, titleLp);

        // Right accessory: native Android Switch OR (valueText + subtle chevron)
        if (entry.isSwitch) {
            Switch toggle = new Switch(ctx);
            toggle.setClickable(false);
            toggle.setFocusable(false);
            toggle.setChecked(entry.isChecked);
            toggle.setEnabled(entry.isEnabled);
            applyNativeSwitchColors(toggle, metrics.isDark);
            row.addView(toggle, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            if (entry.isEnabled) {
                row.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    entry.isChecked = !entry.isChecked;
                    toggle.setChecked(entry.isChecked);
                    onInjectedEntryClicked(entry, hostDialogRef.get());
                });
            }
        } else {
            if (!entry.valueText.isEmpty()) {
                TextView valueTv = new TextView(ctx);
                valueTv.setText(entry.valueText);
                valueTv.setTextColor(metrics.secondaryTextColor);
                valueTv.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(12f * density, metrics.textSizePx * 0.88f));
                if (metrics.typeface != null) {
                    valueTv.setTypeface(metrics.typeface);
                }
                valueTv.setSingleLine(true);
                valueTv.setEllipsize(TextUtils.TruncateAt.END);
                valueTv.setMaxWidth(Math.round(130f * density));
                LinearLayout.LayoutParams valLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                if (entry.hasChevron) {
                    valLp.rightMargin = Math.round(4f * density);
                }
                row.addView(valueTv, valLp);
            }

            if (entry.hasChevron) {
                ImageView chevron = new ImageView(ctx);
                chevron.setScaleType(ImageView.ScaleType.FIT_CENTER);
                chevron.setImageDrawable(new SubtleChevronDrawable(metrics.secondaryTextColor, density));
                int sz = Math.round(18f * density);
                row.addView(chevron, new LinearLayout.LayoutParams(sz, sz));
            }

            if (entry.isEnabled) {
                row.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    onInjectedEntryClicked(entry, hostDialogRef.get());
                });
            }
        }

        return row;
    }

    @SuppressWarnings("UseSwitchCompatOrMaterialCode")
    private static void applyNativeSwitchColors(Switch toggle, boolean isDark) {
        int[][] states = new int[][]{
                new int[]{android.R.attr.state_checked},
                new int[]{}
        };
        int[] thumbColors = isDark
                ? new int[]{0xFFF1F1F1, 0xFFAAAAAA}
                : new int[]{0xFF0F0F0F, 0xFFECECEC};
        int[] trackColors = isDark
                ? new int[]{0x99F1F1F1, 0x66606060}
                : new int[]{0x800F0F0F, 0x55888888};
        toggle.setThumbTintList(new ColorStateList(states, thumbColors));
        toggle.setTrackTintList(new ColorStateList(states, trackColors));
    }

    // -------------------------------------------------------------------------
    // NativeRowMetrics — measured live from YouTube's preexisting rows (Save/Report)
    // -------------------------------------------------------------------------

    private static final class NativeRowMetrics {
        final int rowHeightPx;
        final int padLeftPx;
        final int padRightPx;
        final int iconSizePx;
        final int iconGapPx;
        final float textSizePx;
        @Nullable
        final Typeface typeface;
        final int primaryTextColor;
        final int secondaryTextColor;
        final int dividerColor;
        final boolean isDark;

        NativeRowMetrics(
                int rowHeightPx,
                int padLeftPx,
                int padRightPx,
                int iconSizePx,
                int iconGapPx,
                float textSizePx,
                @Nullable Typeface typeface,
                int primaryTextColor,
                int secondaryTextColor,
                int dividerColor,
                boolean isDark
        ) {
            this.rowHeightPx = rowHeightPx;
            this.padLeftPx = padLeftPx;
            this.padRightPx = padRightPx;
            this.iconSizePx = iconSizePx;
            this.iconGapPx = iconGapPx;
            this.textSizePx = textSizePx;
            this.typeface = typeface;
            this.primaryTextColor = primaryTextColor;
            this.secondaryTextColor = secondaryTextColor;
            this.dividerColor = dividerColor;
            this.isDark = isDark;
        }

        static NativeRowMetrics measureFrom(
                Dialog dialog,
                View decor,
                List<ExtractedRow> liveRows,
                @Nullable NativeRowMetrics fallback
        ) {
            if (liveRows.isEmpty() && fallback != null) {
                return fallback;
            }
            Context ctx = dialog.getContext();
            float d = ctx.getResources().getDisplayMetrics().density;

            boolean dark = detectDarkTheme(ctx, decor);
            int rowH = Math.round(48f * d);
            int padL = Math.round(16f * d);
            int padR = Math.round(16f * d);
            int iconSz = Math.round(24f * d);
            int iconGap = Math.round(20f * d);
            float textSz = 16f * ctx.getResources().getDisplayMetrics().scaledDensity;
            Typeface tf = Typeface.DEFAULT;
            int primaryColor = dark ? 0xFFF1F1F1 : 0xFF0F0F0F;
            int secondaryColor = dark ? 0xFFAAAAAA : 0xFF606060;
            int dividerColor = dark ? 0xFF282828 : 0xFFE5E5E5;

            if (!liveRows.isEmpty()) {
                View sampleRow = liveRows.get(0).rowView;
                int measuredH = sampleRow.getHeight();
                if (measuredH >= Math.round(40f * d) && measuredH <= Math.round(68f * d)) {
                    rowH = measuredH;
                }
                ImageView sampleIcon = findFirstLeftImageView(sampleRow, sampleRow);
                TextView sampleTitle = findFirstTextView(sampleRow);

                if (sampleIcon != null) {
                    int left = getRelativeLeft(sampleIcon, sampleRow);
                    if (left >= Math.round(8f * d) && left <= Math.round(32f * d)) {
                        padL = left;
                    }
                    int iw = sampleIcon.getWidth();
                    if (iw >= Math.round(18f * d) && iw <= Math.round(32f * d)) {
                        iconSz = iw;
                    }
                    if (sampleTitle != null) {
                        int titleLeft = getRelativeLeft(sampleTitle, sampleRow);
                        int gap = titleLeft - (left + iconSz);
                        if (gap >= Math.round(10f * d) && gap <= Math.round(36f * d)) {
                            iconGap = gap;
                        }
                    }
                }
                if (sampleTitle != null) {
                    float ts = sampleTitle.getTextSize();
                    if (ts >= 12f * d && ts <= 22f * d) {
                        textSz = ts;
                    }
                    if (sampleTitle.getTypeface() != null) {
                        tf = sampleTitle.getTypeface();
                    }
                    int tc = sampleTitle.getCurrentTextColor();
                    if (Color.alpha(tc) > 160) {
                        primaryColor = tc;
                        double lum = (0.299 * Color.red(tc) + 0.587 * Color.green(tc) + 0.114 * Color.blue(tc)) / 255.0;
                        dark = lum > 0.5;
                        secondaryColor = dark ? 0xFFAAAAAA : 0xFF606060;
                        dividerColor = dark ? 0xFF282828 : 0xFFE5E5E5;
                    }
                }
            }

            return new NativeRowMetrics(
                    rowH, padL, padR, iconSz, iconGap, textSz, tf,
                    primaryColor, secondaryColor, dividerColor, dark
            );
        }

        private static boolean detectDarkTheme(Context ctx, View decor) {
            try {
                int bg = ThemeUtils.getAppBackgroundColor();
                double lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255.0;
                return lum < 0.5;
            } catch (RuntimeException ignored) {
                int nightMode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                return nightMode == Configuration.UI_MODE_NIGHT_YES;
            }
        }
    }

    @Nullable
    private static ImageView findFirstLeftImageView(View root, View cur) {
        if (cur == null || cur.getVisibility() != View.VISIBLE) return null;
        if (cur instanceof ImageView iv && iv.getDrawable() != null) {
            int relL = getRelativeLeft(iv, root);
            if (relL < Math.max(root.getWidth(), 1) * 0.30f) {
                return iv;
            }
        }
        if (cur instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                ImageView found = findFirstLeftImageView(root, vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    @Nullable
    private static TextView findFirstTextView(View cur) {
        if (cur == null || cur.getVisibility() != View.VISIBLE) return null;
        if (cur instanceof TextView tv && !TextUtils.isEmpty(tv.getText())) {
            return tv;
        }
        if (cur instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView found = findFirstTextView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Clicking an Injected Option (Switches in-place, Pickers/Actions via Native Replay)
    // -------------------------------------------------------------------------

    private static void onInjectedEntryClicked(@NonNull InjectedEntry entry, @Nullable Dialog hostDialog) {
        // Case 1: Switch row (Loop video, Ambient mode, Stable volume) -> keep hostDialog open!
        if (entry.isSwitch) {
            if (entry.tapHandler != null && invokeElementsTapHandler(entry.tapHandler, null)) {
                return;
            }
            startSilentToggleReplay(entry);
            return;
        }

        // Case 2: Picker or instant action -> dismiss hostDialog and trigger native YouTube action!
        dismissQuietly(hostDialog);

        if (entry.tapHandler != null) {
            final long beforeEventMs = lastFlyoutEventMs;
            bypassUntilMs = SystemClock.uptimeMillis() + BYPASS_WINDOW_MS;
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

        MAIN_HANDLER.postDelayed(() -> startActionReplay(entry), 35L);
    }

    private static void startActionReplay(@NonNull InjectedEntry entry) {
        resetStateMachine(false);
        pendingReplayEntry = entry;
        pollCount = 0;
        moreTriggeredInReplay = false;
        replayPreClickSignature.clear();
        capturedMoreHandlerRef = new WeakReference<>(null);
        bypassUntilMs = SystemClock.uptimeMillis() + REPLAY_HARD_TIMEOUT_MS;

        Activity act = currentActivityRef.get();
        View overflowBtn = (act != null) ? findPlayerOverflowButton(act) : null;
        if (overflowBtn == null) {
            return;
        }

        state = (entry.source == SOURCE_PLAYER_MORE) ? STATE_REPLAY_C_NAV : STATE_REPLAY_B;
        armHardTimeout(REPLAY_HARD_TIMEOUT_MS, true);

        final long beforeEventMs = lastFlyoutEventMs;
        if (!overflowBtn.performClick()) {
            dispatchSyntheticTap(overflowBtn);
        }
        scheduleReusedFlyoutFallback(beforeEventMs, false);
    }

    private static void startSilentToggleReplay(@NonNull InjectedEntry entry) {
        resetStateMachine(false);
        pendingReplayEntry = entry;
        pollCount = 0;
        moreTriggeredInReplay = false;
        replayPreClickSignature.clear();
        capturedMoreHandlerRef = new WeakReference<>(null);

        Activity act = currentActivityRef.get();
        View overflowBtn = (act != null) ? findPlayerOverflowButton(act) : null;
        if (overflowBtn == null) {
            return;
        }

        state = (entry.source == SOURCE_PLAYER_MORE) ? STATE_REPLAY_TOGGLE_B : STATE_REPLAY_TOGGLE_C;
        armHardTimeout(REPLAY_HARD_TIMEOUT_MS, false);

        final long beforeEventMs = lastFlyoutEventMs;
        if (!overflowBtn.performClick()) {
            dispatchSyntheticTap(overflowBtn);
        }
        scheduleReusedFlyoutFallback(beforeEventMs, true);
    }

    private static void triggerActionBarOverflowReopen(Activity activity) {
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
            recycleEntries(pendingReopenEntries);
            resetStateMachine(false);
        }
    }

    private static void scheduleReusedFlyoutFallback(final long beforeEventMs, final boolean keepHostFocused) {
        MAIN_HANDLER.postDelayed(() -> {
            if (state == STATE_IDLE || state == STATE_REPLAY_SETTLE || lastFlyoutEventMs != beforeEventMs) {
                return;
            }
            Dialog existingDlg = lastObservedDialogRef.get();
            if (existingDlg != null && existingDlg != hostDialogRef.get() && existingDlg.isShowing()) {
                cloakDialog(existingDlg, keepHostFocused);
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
        bypassUntilMs = SystemClock.uptimeMillis() + BYPASS_WINDOW_MS;

        if (newDialog != null) revealDialog(newDialog);
        if (newPopup != null) revealPopupWindow(newPopup);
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
                    && latestDlg != hostDialogRef.get()
                    && latestDlg.isShowing()) {
                onReplayTargetSheetOpened(latestDlg, null);
                return;
            }
            PopupWindow latestPw = lastObservedPopupRef.get();
            if (latestPw != null && latestPw != prevPw && latestPw.isShowing()) {
                onReplayTargetSheetOpened(null, latestPw);
                return;
            }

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
    // Core Polling Loop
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

                // Keep ONLY background harvest / replay dialogs invisible — NEVER host dialogs!
                boolean shouldStayInvisible = (curState == STATE_BG_HARVEST_B
                        || curState == STATE_BG_HARVEST_C
                        || curState == STATE_GEAR_HARVEST_C
                        || curState == STATE_REPLAY_B
                        || curState == STATE_REPLAY_C_NAV
                        || curState == STATE_REPLAY_C_CLICK
                        || curState == STATE_REPLAY_TOGGLE_B
                        || curState == STATE_REPLAY_TOGGLE_C);
                if (shouldStayInvisible && root.getAlpha() > 0f) {
                    root.setAlpha(0f);
                }

                pollCount++;

                switch (curState) {
                    case STATE_VERIFY_HOST_A:
                        handlePollVerifyHostA(dlg, root, this);
                        return;
                    case STATE_BG_HARVEST_B:
                        handlePollBgHarvestB(dlg, pw, root, this);
                        return;
                    case STATE_BG_HARVEST_C:
                    case STATE_GEAR_HARVEST_C:
                        handlePollBgHarvestC(dlg, pw, root, curState, this);
                        return;
                    case STATE_REOPEN_HOST_A:
                        handlePollReopenHostA(dlg, root, this);
                        return;
                    case STATE_GEAR_VERIFY_B:
                        handlePollGearVerifyB(dlg, root, this);
                        return;
                    case STATE_GEAR_REOPEN_B:
                        handlePollGearReopenB(dlg, root, this);
                        return;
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
        MAIN_HANDLER.postDelayed(activePollRunnable, 24L);
    }

    private static void handlePollVerifyHostA(@Nullable Dialog dlg, View root, Runnable repoll) {
        if (dlg == null || !dlg.isShowing() || containsDisqualifyingInputControls(root)) {
            resetStateMachine(false);
            return;
        }
        List<ExtractedRow> rows = extractMenuRows(root);
        if (rows.isEmpty()) {
            if (pollCount >= 14) {
                resetStateMachine(false);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }
        if (!sawInitialRows) {
            sawInitialRows = true;
            MAIN_HANDLER.postDelayed(repoll, 32L);
            return;
        }
        if (!isValidActionBarOverflowMenu(rows)) {
            resetStateMachine(false);
            return;
        }

        hostExistingKeys.clear();
        for (int i = 0; i < rows.size(); i++) {
            hostExistingKeys.add(rows.get(i).normalizedKey);
        }
        hostMetrics = NativeRowMetrics.measureFrom(dlg, root, rows, null);

        stopActivePoll();
        startBackgroundPlayerHarvest();
    }

    private static void handlePollBgHarvestB(
            @Nullable Dialog dlg,
            @Nullable PopupWindow pw,
            View root,
            Runnable repoll
    ) {
        List<ExtractedRow> rows = extractMenuRows(root);
        if (rows.isEmpty() || (rows.size() < 2 && pollCount < 4)) {
            if (pollCount >= 16) {
                finishBackgroundHarvestAndInject(dlg, pw);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }
        if (!sawInitialRows) {
            sawInitialRows = true;
            MAIN_HANDLER.postDelayed(repoll, 36L);
            return;
        }

        recycleEntries(harvestedB);
        menuBSignature.clear();
        ExtractedRow moreRow = null;
        boolean flattenMore = YouTubeAddonSettings.UNIFIED_MENUS_FLATTEN_MORE.get();

        for (int i = 0; i < rows.size(); i++) {
            ExtractedRow r = rows.get(i);
            menuBSignature.add(r.normalizedKey);
            if (isMoreRow(r.normalizedKey)) {
                moreRow = r;
                if (flattenMore) {
                    recycleBitmapQuietly(r.iconBitmap);
                    continue;
                }
            }
            Object directHandler = isSleepTimerLabel(r.normalizedKey)
                    ? capturedSleepTimerHandlerRef.get()
                    : null;
            harvestedB.add(toInjectedEntry(SOURCE_PLAYER_MAIN, r, i, directHandler));
        }

        stopActivePoll();
        transitionBgHarvestBToC(dlg, pw, moreRow);
    }

    private static void handlePollBgHarvestC(
            @Nullable Dialog dlg,
            @Nullable PopupWindow pw,
            View root,
            int curState,
            Runnable repoll
    ) {
        List<ExtractedRow> rows = extractMenuRows(root);
        if (!isMenuCContentLoaded(rows, menuBSignature)) {
            if (pollCount >= 18) {
                if (curState == STATE_GEAR_HARVEST_C) {
                    finishGearHarvestAndReopenB(dlg, pw);
                } else {
                    finishBackgroundHarvestAndInject(dlg, pw);
                }
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }
        if (!sawInitialRows) {
            sawInitialRows = true;
            MAIN_HANDLER.postDelayed(repoll, 38L);
            return;
        }

        recycleEntries(harvestedC);
        for (int i = 0; i < rows.size(); i++) {
            ExtractedRow r = rows.get(i);
            if (isMoreRow(r.normalizedKey)) {
                recycleBitmapQuietly(r.iconBitmap);
                continue;
            }
            Object directHandler = isSleepTimerLabel(r.normalizedKey)
                    ? capturedSleepTimerHandlerRef.get()
                    : null;
            harvestedC.add(toInjectedEntry(SOURCE_PLAYER_MORE, r, i, directHandler));
        }

        stopActivePoll();
        if (curState == STATE_GEAR_HARVEST_C) {
            finishGearHarvestAndReopenB(dlg, pw);
        } else {
            finishBackgroundHarvestAndInject(dlg, pw);
        }
    }

    private static void handlePollReopenHostA(@Nullable Dialog dlg, View root, Runnable repoll) {
        if (dlg == null || !dlg.isShowing()) {
            recycleEntries(pendingReopenEntries);
            resetStateMachine(false);
            return;
        }
        List<ExtractedRow> rows = extractMenuRows(root);
        if (rows.isEmpty()) {
            if (pollCount >= 14) {
                recycleEntries(pendingReopenEntries);
                resetStateMachine(false);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }
        List<InjectedEntry> toInject = new ArrayList<>(pendingReopenEntries);
        pendingReopenEntries.clear();
        stopPollAndTimeout();
        state = STATE_IDLE;
        boolean placeAbove = "PLAYER_FIRST".equals(YouTubeAddonSettings.UNIFIED_MENUS_SECTION_ORDER.get());
        injectEntriesIntoHostDialog(dlg, toInject, hostMetrics, placeAbove, false);
    }

    private static void handlePollGearVerifyB(@Nullable Dialog dlg, View root, Runnable repoll) {
        if (dlg == null || !dlg.isShowing()) {
            resetStateMachine(false);
            return;
        }
        List<ExtractedRow> rows = extractMenuRows(root);
        if (rows.isEmpty() || (rows.size() < 2 && pollCount < 4)) {
            if (pollCount >= 14) {
                resetStateMachine(false);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }
        if (!looksLikePlayerSettingsMenu(rows)) {
            resetStateMachine(false);
            return;
        }
        ExtractedRow moreRow = null;
        menuBSignature.clear();
        hostExistingKeys.clear();
        for (int i = 0; i < rows.size(); i++) {
            String k = rows.get(i).normalizedKey;
            menuBSignature.add(k);
            hostExistingKeys.add(k);
            if (isMoreRow(k)) {
                moreRow = rows.get(i);
            }
        }
        Object moreHandler = capturedMoreHandlerRef.get();
        if (moreRow == null && moreHandler == null) {
            resetStateMachine(false);
            return;
        }
        hostMetrics = NativeRowMetrics.measureFrom(dlg, root, rows, null);

        // Cloak this sheet briefly to read Menu C, then reopen Menu B with More replaced by Menu C!
        state = STATE_GEAR_HARVEST_C;
        pollCount = 0;
        sawInitialRows = false;
        cloakDialog(dlg, false);
        boolean invoked = (moreHandler != null)
                && invokeElementsTapHandler(moreHandler, moreRow != null ? moreRow.clickTarget : null);
        if (!invoked && moreRow != null) {
            clickExtractedRow(moreRow);
        }
        schedulePoll(dlg, null);
    }

    private static void handlePollGearReopenB(@Nullable Dialog dlg, View root, Runnable repoll) {
        if (dlg == null || !dlg.isShowing()) {
            recycleEntries(pendingReopenEntries);
            resetStateMachine(false);
            return;
        }
        List<ExtractedRow> rows = extractMenuRows(root);
        if (rows.isEmpty()) {
            if (pollCount >= 14) {
                recycleEntries(pendingReopenEntries);
                resetStateMachine(false);
                return;
            }
            MAIN_HANDLER.postDelayed(repoll, POLL_INTERVAL_MS);
            return;
        }
        List<InjectedEntry> toInject = new ArrayList<>(pendingReopenEntries);
        pendingReopenEntries.clear();
        stopPollAndTimeout();
        state = STATE_IDLE;
        injectEntriesIntoHostDialog(dlg, toInject, hostMetrics, false, true);
    }

    private static void handlePollReplayDirectClick(
            @Nullable Dialog dlg,
            @Nullable PopupWindow pw,
            View root,
            int curState,
            Runnable repoll
    ) {
        InjectedEntry target = pendingReplayEntry;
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

        boolean invoked = (moreHandler != null)
                && invokeElementsTapHandler(moreHandler, moreRow != null ? moreRow.clickTarget : null);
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
        InjectedEntry target = pendingReplayEntry;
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

        final WeakReference<Dialog> dRef = new WeakReference<>(dlg);
        final WeakReference<PopupWindow> pRef = new WeakReference<>(pw);
        MAIN_HANDLER.postDelayed(() -> {
            dismissQuietly(dRef.get());
            dismissQuietly(pRef.get());
            dismissCloakedAndReset();
        }, TOGGLE_DISMISS_DELAY_MS);
    }

    // -------------------------------------------------------------------------
    // Models, Row Extraction & Live Icon Capture
    // -------------------------------------------------------------------------

    private static final class InjectedEntry {
        final int source;
        final String title;
        final String valueText;
        final String normalizedKey;
        final int rowIndex;
        final boolean isSwitch;
        boolean isChecked;
        final boolean isEnabled;
        final boolean hasChevron;
        boolean dividerBefore;
        @Nullable
        Bitmap iconBitmap;
        @Nullable
        final Object tapHandler;

        InjectedEntry(
                int source,
                String title,
                String valueText,
                String normalizedKey,
                int rowIndex,
                boolean isSwitch,
                boolean isChecked,
                boolean isEnabled,
                boolean hasChevron,
                boolean dividerBefore,
                @Nullable Bitmap iconBitmap,
                @Nullable Object tapHandler
        ) {
            this.source = source;
            this.title = title;
            this.valueText = valueText != null ? valueText : "";
            this.normalizedKey = normalizedKey;
            this.rowIndex = rowIndex;
            this.isSwitch = isSwitch;
            this.isChecked = isChecked;
            this.isEnabled = isEnabled;
            this.hasChevron = hasChevron;
            this.dividerBefore = dividerBefore;
            this.iconBitmap = iconBitmap;
            this.tapHandler = tapHandler;
        }
    }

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

    private static InjectedEntry toInjectedEntry(
            int source,
            ExtractedRow r,
            int index,
            @Nullable Object tapHandler
    ) {
        return new InjectedEntry(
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

    private static void recycleEntries(List<InjectedEntry> list) {
        for (int i = 0; i < list.size(); i++) {
            recycleEntry(list.get(i));
        }
        list.clear();
    }

    private static void recycleEntry(@Nullable InjectedEntry e) {
        if (e != null) {
            recycleBitmapQuietly(e.iconBitmap);
            e.iconBitmap = null;
        }
    }

    private static void recycleBitmapQuietly(@Nullable Bitmap bmp) {
        if (bmp != null && !bmp.isRecycled()) {
            try {
                bmp.recycle();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static List<ExtractedRow> extractMenuRows(View root) {
        List<ExtractedRow> out = new ArrayList<>();
        if (root == null) return out;

        float density = root.getResources().getDisplayMetrics().density;
        int minRowH = Math.round(32f * density);
        int maxRowH = Math.round(112f * density);
        int maxDividerH = Math.round(20f * density);

        ViewGroup listContainer = findBestMenuListContainer(root, density);
        if (listContainer != null) {
            boolean pendingDivider = false;
            int childCount = listContainer.getChildCount();
            List<View> children = new ArrayList<>(childCount);
            for (int i = 0; i < childCount; i++) {
                View c = listContainer.getChildAt(i);
                if (c != null && c.getVisibility() == View.VISIBLE && !INJECTED_SECTION_TAG.equals(c.getTag())) {
                    children.add(c);
                }
            }
            Collections.sort(children, Comparator.comparingInt(View::getTop));

            for (int i = 0; i < children.size(); i++) {
                View child = children.get(i);
                int h = child.getHeight();
                if (h <= 0) continue;
                if (h <= maxDividerH) {
                    if (!out.isEmpty() && !hasAnyReadableText(child)) {
                        pendingDivider = true;
                    }
                    continue;
                }
                if (h > maxRowH && child instanceof ViewGroup vg) {
                    if (extractRowsFromNestedContainer(vg, out, pendingDivider, minRowH, maxRowH, maxDividerH, density)) {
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

        if (out.isEmpty()) {
            collectFallbackClickableRows(root, out, minRowH, maxRowH, density, 0);
        }
        if (out.isEmpty()) {
            collectVirtualProviderRows(root, out, 0);
        }
        return out;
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
            if (c != null && c.getVisibility() == View.VISIBLE && !INJECTED_SECTION_TAG.equals(c.getTag())) {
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
        if (view == null || depth > 18 || view.getVisibility() != View.VISIBLE
                || INJECTED_SECTION_TAG.equals(view.getTag())) {
            return;
        }
        int h = view.getHeight();
        int w = view.getWidth();
        int screenW = view.getResources().getDisplayMetrics().widthPixels;
        if (h >= minRowH && h <= maxRowH && w >= screenW * 0.45f) {
            ExtractedRow row = parseRowView(view, false, density);
            if (row != null) {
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
                recycleBitmapQuietly(row.iconBitmap);
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectFallbackClickableRows(vg.getChildAt(i), out, minRowH, maxRowH, density, depth + 1);
            }
        }
    }

    private static void collectVirtualProviderRows(View view, List<ExtractedRow> out, int depth) {
        if (view == null || depth > 14 || view.getVisibility() != View.VISIBLE
                || INJECTED_SECTION_TAG.equals(view.getTag())) {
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
                                        view, view, vid, title, val, key,
                                        meta.isSwitch, meta.isChecked, meta.isEnabled,
                                        hasChevron, false, null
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
        if (view == null || depth > 16 || view.getVisibility() != View.VISIBLE
                || INJECTED_SECTION_TAG.equals(view.getTag())) {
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
                    if (c != null && c.getVisibility() == View.VISIBLE && !INJECTED_SECTION_TAG.equals(c.getTag())) {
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
        List<TextSegment> textSegments = new ArrayList<>(4);
        RowMeta meta = new RowMeta();
        meta.isEnabled = rowView.isEnabled() && rowView.getAlpha() >= 0.65f;

        inspectRowSubtree(rowView, rowView, textSegments, meta, 0);
        if (textSegments.isEmpty()) return null;

        List<String> orderedTexts = new ArrayList<>(textSegments.size());
        for (int i = 0; i < textSegments.size(); i++) {
            String t = textSegments.get(i).text.trim();
            if (!t.isEmpty() && !orderedTexts.contains(t)) {
                orderedTexts.add(t);
            }
        }
        if (orderedTexts.isEmpty()) return null;

        String title = orderedTexts.get(0);
        String valueText = "";

        if (orderedTexts.size() >= 2) {
            String candidateVal = orderedTexts.get(1);
            if (!isRedundantStateText(candidateVal, meta.isSwitch)) {
                valueText = candidateVal;
            }
        } else {
            int sepIdx = title.indexOf(", ");
            if (sepIdx <= 0) sepIdx = title.indexOf('\n');
            if (sepIdx > 0 && sepIdx < title.length() - 1) {
                String left = title.substring(0, sepIdx).trim();
                String right = title.substring(sepIdx + (title.charAt(sepIdx) == ',' ? 2 : 1)).trim();
                String rl = right.toLowerCase(Locale.ROOT);
                if (rl.equals("switch") || rl.equals("button") || rl.equals("double tap to activate")) {
                    title = left;
                } else if (rl.equals("on") || rl.equals("checked") || rl.equals("enabled")) {
                    title = left;
                    if (meta.isSwitch || isKnownSwitchLabel(left.toLowerCase(Locale.ROOT))) {
                        meta.isSwitch = true;
                        meta.isChecked = true;
                    } else {
                        valueText = right;
                    }
                } else if (rl.equals("off") || rl.equals("unchecked") || rl.equals("not checked")) {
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

        if (title.isEmpty() || title.length() > 72) return null;
        String normalizedKey = normalizeTitleKey(title);
        if (normalizedKey.isEmpty()) return null;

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
        // Only spend work capturing icon bitmaps during background harvest states
        boolean needIcon = (state == STATE_BG_HARVEST_B
                || state == STATE_BG_HARVEST_C
                || state == STATE_GEAR_HARVEST_C);
        Bitmap iconBmp = needIcon ? captureRowIconBitmap(rowView, meta.leftIconView, density) : null;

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
        if (view == null || depth > 12 || view.getVisibility() != View.VISIBLE) return;

        int rowWidth = Math.max(rowRoot.getWidth(), 1);
        int relLeft = getRelativeLeft(view, rowRoot);

        if (view instanceof CompoundButton cb) {
            meta.isSwitch = true;
            meta.isChecked = cb.isChecked();
            if (!cb.isEnabled() || cb.getAlpha() < 0.65f) meta.isEnabled = false;
            return;
        }

        if (view instanceof ImageView iv) {
            if (iv.getDrawable() != null) {
                if (relLeft < rowWidth * 0.25f && meta.leftIconView == null) {
                    meta.leftIconView = iv;
                } else if (relLeft > rowWidth * 0.72f) {
                    meta.hasRightIcon = true;
                }
            }
            return;
        }

        if (view instanceof TextView tv) {
            CharSequence t = tv.getText();
            if (!TextUtils.isEmpty(t)) {
                String s = t.toString().trim();
                if (!s.isEmpty()) {
                    outTexts.add(new TextSegment(s, relLeft));
                    if (outTexts.size() == 1) {
                        if (!tv.isEnabled() || tv.getAlpha() < 0.65f || Color.alpha(tv.getCurrentTextColor()) < 155) {
                            meta.isEnabled = false;
                        }
                    }
                }
            }
            return;
        }

        if (!view.isEnabled() || view.getAlpha() < 0.65f) {
            meta.isEnabled = false;
        }

        List<String> lithoTexts = extractLithoTextItems(view);
        for (int i = 0; i < lithoTexts.size(); i++) {
            outTexts.add(new TextSegment(lithoTexts.get(i), relLeft + i));
        }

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
                                    int before = outTexts.size();
                                    applyAccessibilityInfo(childInfo, outTexts, meta, relLeft + vid);
                                    if (outTexts.size() > before && meta.virtualNodeId == View.NO_ID) {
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

        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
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
            if (info.isChecked()) meta.isChecked = true;
        }
        if (!info.isEnabled()) meta.isEnabled = false;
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

        if (outTexts.isEmpty()) {
            CharSequence t = info.getText();
            if (!TextUtils.isEmpty(t)) {
                String s = t.toString().trim();
                if (!s.isEmpty()) outTexts.add(new TextSegment(s, orderPriority));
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
        if (view instanceof TextView || view instanceof ImageView) return out;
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
                            if (!s.isEmpty()) out.add(s);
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
            // 1. Classic ImageView drawable (clean native icon directly from YouTube's row)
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
                    if (isValidIconBitmap(bmp)) return bmp;
                    bmp.recycle();
                }
            }

            // 2. Litho mounted ImageContent drawable on left side of row
            Drawable lithoIcon = findFirstSmallLeftDrawable(rowView, rowView, density, 0);
            if (lithoIcon != null) {
                Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(bmp);
                Rect saved = lithoIcon.copyBounds();
                lithoIcon.setBounds(0, 0, sizePx, sizePx);
                lithoIcon.draw(canvas);
                lithoIcon.setBounds(saved);
                if (isValidIconBitmap(bmp)) return bmp;
                bmp.recycle();
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    @Nullable
    private static Drawable findFirstSmallLeftDrawable(View rowRoot, View view, float density, int depth) {
        if (view == null || depth > 6 || view.getVisibility() != View.VISIBLE) return null;
        int relLeft = getRelativeLeft(view, rowRoot);
        int rowW = Math.max(rowRoot.getWidth(), 1);
        if (relLeft < rowW * 0.25f) {
            try {
                Method getImageContent = view.getClass().getMethod("getImageContent");
                Object ic = getImageContent.invoke(view);
                if (ic != null) {
                    Method getImageItems = ic.getClass().getMethod("getImageItems");
                    Object items = getImageItems.invoke(ic);
                    if (items instanceof List<?> list) {
                        int maxIconPx = Math.round(40f * density);
                        for (Object item : list) {
                            if (item instanceof Drawable d) {
                                Rect b = d.getBounds();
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
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean isValidIconBitmap(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int nonTransparent = 0;
        int total = 0;
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                total++;
                if (Color.alpha(bmp.getPixel(x, y)) > 24) nonTransparent++;
            }
        }
        if (total == 0) return false;
        float coverage = (float) nonTransparent / (float) total;
        return coverage >= 0.02f && coverage <= 0.80f;
    }

    private static boolean isValidActionBarOverflowMenu(List<ExtractedRow> rows) {
        if (rows.isEmpty() || rows.size() > 10) return false;
        for (int i = 0; i < rows.size(); i++) {
            String key = rows.get(i).normalizedKey;
            for (String reject : REJECT_MENU_A_LABELS) {
                if (key.equals(reject) || key.contains(reject)) return false;
            }
        }
        return true;
    }

    private static boolean looksLikePlayerSettingsMenu(List<ExtractedRow> rows) {
        if (rows.isEmpty()) return false;
        for (int i = 0; i < rows.size(); i++) {
            String key = rows.get(i).normalizedKey;
            for (String kw : KNOWN_PLAYER_SETTINGS_KEYWORDS) {
                if (key.equals(kw) || key.contains(kw)) return true;
            }
        }
        return false;
    }

    private static boolean isMenuCContentLoaded(List<ExtractedRow> rows, Set<String> previousSignature) {
        if (rows.isEmpty()) return false;
        boolean hasMoreRow = false;
        int novelRows = 0;
        for (int i = 0; i < rows.size(); i++) {
            String k = rows.get(i).normalizedKey;
            if (isMoreRow(k)) hasMoreRow = true;
            if (!previousSignature.contains(k)) novelRows++;
        }
        return !hasMoreRow && novelRows >= 1;
    }

    private static boolean hasMenuContentChanged(View root, Set<String> previousSignature) {
        if (previousSignature.isEmpty()) return true;
        List<ExtractedRow> current = extractMenuRows(root);
        if (current.isEmpty()) return true;
        for (int i = 0; i < current.size(); i++) {
            if (!previousSignature.contains(current.get(i).normalizedKey)) return true;
        }
        return false;
    }

    private static boolean containsDisqualifyingInputControls(View view) {
        return containsDisqualifyingRecursive(view, 0);
    }

    private static boolean containsDisqualifyingRecursive(View view, int depth) {
        if (view == null || depth > 14 || view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof RadioButton || view instanceof EditText || view instanceof SeekBar) return true;
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsDisqualifyingRecursive(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    @Nullable
    private static ExtractedRow findMatchingExtractedRow(List<ExtractedRow> rows, InjectedEntry target) {
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).normalizedKey.equals(target.normalizedKey)) return rows.get(i);
        }
        for (int i = 0; i < rows.size(); i++) {
            String k = rows.get(i).normalizedKey;
            if (k.startsWith(target.normalizedKey) || target.normalizedKey.startsWith(k)) return rows.get(i);
        }
        if (target.rowIndex >= 0 && target.rowIndex < rows.size()) {
            return rows.get(target.rowIndex);
        }
        return null;
    }

    private static boolean isMoreRow(String normalizedKey) {
        for (int i = 0; i < moreRowLabels.size(); i++) {
            if (normalizedKey.equals(moreRowLabels.get(i))) return true;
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
            if (normalizedKey.contains(kw)) return true;
        }
        return false;
    }

    private static boolean isKnownChevronLabel(String normalizedKey) {
        for (String kw : KNOWN_CHEVRON_KEYWORDS) {
            if (normalizedKey.contains(kw)) return true;
        }
        return false;
    }

    private static boolean isRedundantStateText(String text, boolean isSwitch) {
        String lower = text.trim().toLowerCase(Locale.ROOT);
        if (lower.equals("button") || lower.equals("switch")) return true;
        return isSwitch && (lower.equals("on") || lower.equals("off") || lower.equals("checked") || lower.equals("unchecked"));
    }

    private static String normalizeTitleKey(String title) {
        return title.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static boolean hasAnyReadableText(View view) {
        if (view instanceof TextView tv && !TextUtils.isEmpty(tv.getText())) return true;
        if (!TextUtils.isEmpty(view.getContentDescription())) return true;
        if (!extractLithoTextItems(view).isEmpty()) return true;
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c != null && c.getVisibility() == View.VISIBLE && hasAnyReadableText(c)) return true;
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
        if (rowView.isClickable()) return rowView;
        if (rowView instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View c = vg.getChildAt(i);
                if (c != null && c.getVisibility() == View.VISIBLE && c.isClickable()) return c;
            }
        }
        return rowView;
    }

    private static void clickExtractedRow(ExtractedRow row) {
        try {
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
            View cur = row.rowView;
            for (int hops = 0; hops < 4 && cur != null; hops++) {
                ViewParent p = cur.getParent();
                if (p instanceof AdapterView<?> av) {
                    int pos = av.getPositionForView(cur);
                    if (pos != AdapterView.INVALID_POSITION
                            && av.performItemClick(cur, pos, av.getItemIdAtPosition(pos))) {
                        return;
                    }
                    break;
                }
                cur = (p instanceof View pv) ? pv : null;
            }
            CompoundButton cb = findCompoundButton(row.rowView);
            if (cb != null && cb.isEnabled() && cb.performClick()) return;
            if (row.clickTarget.performClick()) return;
            if (row.rowView != row.clickTarget && row.rowView.performClick()) return;
            dispatchSyntheticTap(row.clickTarget);
        } catch (RuntimeException e) {
            Logger.printDebug(() -> "UnifiedMenus row click failed: " + e.getMessage());
        }
    }

    @Nullable
    private static CompoundButton findCompoundButton(View view) {
        if (view instanceof CompoundButton cb) return cb;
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
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Window window = activity.getWindow();
        if (window == null) return;
        Window.Callback current = window.getCallback();
        if (current == null || current instanceof TouchObserverWindowCallback) return;
        window.setCallback(new TouchObserverWindowCallback(activity, current));
    }

    private static void onActivityTouchUp(Activity activity, float rawX, float rawY) {
        if (!isActive() || state != STATE_IDLE) return;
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
        if (watchPlayer == null || !watchPlayer.isShown()) return false;
        int screenW = activity.getResources().getDisplayMetrics().widthPixels;
        if (watchPlayer.getWidth() < screenW * 0.65f) return false;
        View meta = findViewByResName(activity, "video_metadata_layout");
        if (meta != null && meta.isShown()) return true;
        View panel = findViewByResName(activity, "watch_panel");
        if (panel != null && panel.isShown()) return true;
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
                    if (name.contains("engagement_panel") || name.contains("comment")) return true;
                    if (name.equals("video_metadata_layout") || name.equals("watch_panel")) return false;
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
        if (text.isEmpty()) return false;
        if (text.contains("more") || text.contains("overflow") || text.contains("action menu") || text.contains("options")) {
            return false;
        }
        for (String label : NON_OVERFLOW_ACTION_BUTTON_LABELS) {
            if (text.equals(label) || text.startsWith(label + " ")) return true;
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
        if (root == null || root.getVisibility() != View.VISIBLE) return null;
        int[] loc = new int[2];
        root.getLocationOnScreen(loc);
        if (rawX < loc[0] || rawX > loc[0] + root.getWidth()
                || rawY < loc[1] || rawY > loc[1] + root.getHeight()) {
            return null;
        }
        if (root instanceof ViewGroup vg) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View hit = findDeepestVisibleViewAt(vg.getChildAt(i), rawX, rawY);
                if (hit != null) return hit;
            }
        }
        return root;
    }

    @Nullable
    private static View findClickableAncestor(View view) {
        View cur = view;
        for (int hops = 0; hops < 6 && cur != null; hops++) {
            if (cur.isClickable() && cur.isEnabled() && cur.getVisibility() == View.VISIBLE) return cur;
            ViewParent p = cur.getParent();
            cur = (p instanceof View pv) ? pv : null;
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // Optional Portrait Player Gear Hiding
    // -------------------------------------------------------------------------

    private static void syncPlayerGearHiding(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        View gear = findPlayerOverflowButton(activity);
        if (gear == null) return;
        boolean shouldHideInPortrait = isActive() && YouTubeAddonSettings.UNIFIED_MENUS_HIDE_PLAYER_GEAR.get();
        if (shouldHideInPortrait) {
            if (!hookedGearHideViews.containsKey(gear)) {
                hookedGearHideViews.put(gear, Boolean.TRUE);
                final WeakReference<View> gearRef = new WeakReference<>(gear);
                gear.getViewTreeObserver().addOnPreDrawListener(() -> {
                    View g = gearRef.get();
                    if (g == null || !g.isAttachedToWindow()) return true;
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
        } else if (gear.getVisibility() == View.GONE) {
            gear.setVisibility(View.VISIBLE);
        }
    }

    // -------------------------------------------------------------------------
    // Cloaking, Revealing & State Reset Helpers
    // -------------------------------------------------------------------------

    private static void cloakDialog(@Nullable Dialog dialog, boolean nonFocusable) {
        if (dialog == null || dialog == hostDialogRef.get()) return;
        try {
            Dialog prev = cloakedDialogRef.get();
            if (prev != null && prev != dialog && prev != hostDialogRef.get() && prev.isShowing()) {
                dismissQuietly(prev);
            }
            cloakedDialogRef = new WeakReference<>(dialog);
            Window w = dialog.getWindow();
            if (w != null) {
                WindowManager.LayoutParams lp = w.getAttributes();
                if (lp != null && savedDimAmount < 0f) savedDimAmount = lp.dimAmount;
                w.setDimAmount(0f);
                if (nonFocusable) {
                    savedNotFocusableFlag = true;
                    w.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                }
                View decor = w.getDecorView();
                if (decor != null) decor.setAlpha(0f);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static void cloakPopupWindow(@Nullable PopupWindow popup) {
        if (popup == null) return;
        try {
            PopupWindow prev = cloakedPopupRef.get();
            if (prev != null && prev != popup && prev.isShowing()) dismissQuietly(prev);
            cloakedPopupRef = new WeakReference<>(popup);
            View content = popup.getContentView();
            if (content != null) content.setAlpha(0f);
        } catch (RuntimeException ignored) {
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
                if (decor != null && decor.getAlpha() < 1f) decor.setAlpha(1f);
            }
        } catch (RuntimeException ignored) {
        } finally {
            clearCloakedDialogRef(dialog);
        }
    }

    private static void revealPopupWindow(@Nullable PopupWindow popup) {
        if (popup == null) return;
        try {
            View content = popup.getContentView();
            if (content != null && content.getAlpha() < 1f) content.setAlpha(1f);
        } catch (RuntimeException ignored) {
        } finally {
            clearCloakedPopupRef(popup);
        }
    }

    private static void abortAndReveal(@Nullable Dialog preferredDialog, @Nullable PopupWindow preferredPopup) {
        Dialog cloakedDlg = cloakedDialogRef.get();
        PopupWindow cloakedPw = cloakedPopupRef.get();
        resetStateMachine(false);
        if (cloakedDlg != null) revealDialog(cloakedDlg);
        if (preferredDialog != null && preferredDialog != cloakedDlg) revealDialog(preferredDialog);
        if (cloakedPw != null) revealPopupWindow(cloakedPw);
        if (preferredPopup != null && preferredPopup != cloakedPw) revealPopupWindow(preferredPopup);
    }

    private static void dismissCloakedAndReset() {
        Dialog cloakedDlg = cloakedDialogRef.get();
        PopupWindow cloakedPw = cloakedPopupRef.get();
        resetStateMachine(false);
        if (cloakedDlg != null && cloakedDlg != hostDialogRef.get()) dismissQuietly(cloakedDlg);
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
            if (state == STATE_IDLE) return;
            if ((state == STATE_BG_HARVEST_B || state == STATE_BG_HARVEST_C)
                    && (!harvestedB.isEmpty() || !harvestedC.isEmpty())) {
                finishBackgroundHarvestAndInject(cloakedDialogRef.get(), cloakedPopupRef.get());
            } else if (revealOnTimeout) {
                abortAndReveal(cloakedDialogRef.get(), cloakedPopupRef.get());
            } else {
                recycleEntries(harvestedB);
                recycleEntries(harvestedC);
                recycleEntries(pendingReopenEntries);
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

    private static void dismissQuietly(@Nullable Dialog dialog) {
        if (dialog == null) return;
        try {
            if (dialog.isShowing()) dialog.dismiss();
        } catch (RuntimeException ignored) {
        }
    }

    private static void dismissQuietly(@Nullable PopupWindow popup) {
        if (popup == null) return;
        try {
            if (popup.isShowing()) popup.dismiss();
        } catch (RuntimeException ignored) {
        }
    }

    @Nullable
    private static View getRootView(@Nullable Dialog dlg, @Nullable PopupWindow pw) {
        if (dlg != null) {
            Window w = dlg.getWindow();
            return (w != null) ? w.getDecorView() : null;
        }
        return (pw != null) ? pw.getContentView() : null;
    }

    private static boolean didFlyoutOpenSince(long beforeEventMs) {
        if (lastFlyoutEventMs != beforeEventMs) return true;
        Dialog d = lastObservedDialogRef.get();
        if (d != null && d != hostDialogRef.get() && d.isShowing()) return true;
        PopupWindow p = lastObservedPopupRef.get();
        return p != null && p.isShowing();
    }

    // -------------------------------------------------------------------------
    // ElementsTapHandler Reflection & Protobuf Byte Matching
    // -------------------------------------------------------------------------

    private static void ensureTapHandlerReflectionResolved(Class<?> handlerClass) {
        if (cachedTapHandlerClass == handlerClass && cachedTapInvokeMethod != null) return;
        synchronized (YouTubeUnifiedMenusHelper.class) {
            if (cachedTapHandlerClass == handlerClass && cachedTapInvokeMethod != null) return;
            Method tapMethod = null;
            Field holderField = null;
            Method holderGetter = null;
            boolean directCmdField = false;

            Class<?> cur = handlerClass;
            while (cur != null && cur != Object.class && tapMethod == null) {
                for (Method m : cur.getDeclaredMethods()) {
                    if (m.getReturnType() != void.class) continue;
                    Class<?>[] params = m.getParameterTypes();
                    if (params.length == 3 && params[0] == View.class && params[2] == MotionEvent.class) {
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
    // Utility Helpers & Minimal Drawables (chevron + rare null-icon placeholder)
    // -------------------------------------------------------------------------

    @Nullable
    private static View findPlayerOverflowButton(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return null;
        Resources res = activity.getResources();
        String pkg = activity.getPackageName();
        for (String idName : OVERFLOW_BUTTON_ID_NAMES) {
            int id = res.getIdentifier(idName, "id", pkg);
            if (id == 0) continue;
            View found = activity.findViewById(id);
            if (found != null) return found;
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
        if (stringsResolved || ctx == null) return;
        synchronized (YouTubeUnifiedMenusHelper.class) {
            if (stringsResolved) return;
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
                        if (!trimmed.isEmpty() && trimmed.length() <= 48) set.add(trimmed);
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
        if (lifecycleRegistered) return;
        Application app = activity.getApplication();
        if (app == null) return;
        synchronized (YouTubeUnifiedMenusHelper.class) {
            if (lifecycleRegistered) return;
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
                    if (isMainActivity(act)) currentActivityRef = new WeakReference<>(act);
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
                        recycleEntries(harvestedB);
                        recycleEntries(harvestedC);
                        recycleEntries(pendingReopenEntries);
                        resetStateMachine(false);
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

    private static final class SubtleChevronDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final int sizePx;

        SubtleChevronDrawable(int color, float density) {
            this.sizePx = Math.round(18f * density);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public int getIntrinsicWidth() { return sizePx; }
        @Override public int getIntrinsicHeight() { return sizePx; }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect b = getBounds();
            if (b.isEmpty()) return;
            float s = Math.min(b.width(), b.height());
            float ox = b.left + (b.width() - s) * 0.5f;
            float oy = b.top + (b.height() - s) * 0.5f;
            paint.setStrokeWidth(s * 0.105f);
            path.reset();
            path.moveTo(ox + s * 0.36f, oy + s * 0.22f);
            path.lineTo(ox + s * 0.66f, oy + s * 0.50f);
            path.lineTo(ox + s * 0.36f, oy + s * 0.78f);
            canvas.drawPath(path, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(@Nullable ColorFilter cf) { paint.setColorFilter(cf); invalidateSelf(); }
        @Override @SuppressWarnings("deprecation") public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class MinimalFallbackIconDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int sizePx;

        MinimalFallbackIconDrawable(int color, float density) {
            this.sizePx = Math.round(24f * density);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
        }

        @Override public int getIntrinsicWidth() { return sizePx; }
        @Override public int getIntrinsicHeight() { return sizePx; }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect b = getBounds();
            if (b.isEmpty()) return;
            float s = Math.min(b.width(), b.height());
            paint.setStrokeWidth(s * 0.08f);
            canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), s * 0.30f, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(@Nullable ColorFilter cf) { paint.setColorFilter(cf); invalidateSelf(); }
        @Override @SuppressWarnings("deprecation") public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    // -------------------------------------------------------------------------
    // Delegating Window.Callback for MainActivity tap-zone classification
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
                    if (Math.abs(upX - downRawX) <= touchSlop * 2.5f
                            && Math.abs(upY - downRawY) <= touchSlop * 2.5f) {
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

        @Override public boolean dispatchKeyEvent(KeyEvent event) { return delegate.dispatchKeyEvent(event); }
        @Override public boolean dispatchKeyShortcutEvent(KeyEvent event) { return delegate.dispatchKeyShortcutEvent(event); }
        @Override public boolean dispatchTrackballEvent(MotionEvent event) { return delegate.dispatchTrackballEvent(event); }
        @Override public boolean dispatchGenericMotionEvent(MotionEvent event) { return delegate.dispatchGenericMotionEvent(event); }
        @Override public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent event) { return delegate.dispatchPopulateAccessibilityEvent(event); }
        @Nullable @Override public View onCreatePanelView(int featureId) { return delegate.onCreatePanelView(featureId); }
        @Override public boolean onCreatePanelMenu(int featureId, @NonNull Menu menu) { return delegate.onCreatePanelMenu(featureId, menu); }
        @Override public boolean onPreparePanel(int featureId, @Nullable View view, @NonNull Menu menu) { return delegate.onPreparePanel(featureId, view, menu); }
        @Override public boolean onMenuOpened(int featureId, @NonNull Menu menu) { return delegate.onMenuOpened(featureId, menu); }
        @Override public boolean onMenuItemSelected(int featureId, @NonNull MenuItem item) { return delegate.onMenuItemSelected(featureId, item); }
        @Override public void onWindowAttributesChanged(WindowManager.LayoutParams attrs) { delegate.onWindowAttributesChanged(attrs); }
        @Override public void onContentChanged() { delegate.onContentChanged(); }
        @Override public void onWindowFocusChanged(boolean hasFocus) { delegate.onWindowFocusChanged(hasFocus); }
        @Override public void onAttachedToWindow() { delegate.onAttachedToWindow(); }
        @Override public void onDetachedFromWindow() { delegate.onDetachedFromWindow(); }
        @Override public void onPanelClosed(int featureId, @NonNull Menu menu) { delegate.onPanelClosed(featureId, menu); }
        @Override public boolean onSearchRequested() { return delegate.onSearchRequested(); }
        @Override public boolean onSearchRequested(SearchEvent searchEvent) { return delegate.onSearchRequested(searchEvent); }
        @Nullable @Override public ActionMode onWindowStartingActionMode(ActionMode.Callback callback) { return delegate.onWindowStartingActionMode(callback); }
        @Nullable @Override public ActionMode onWindowStartingActionMode(ActionMode.Callback callback, int type) { return delegate.onWindowStartingActionMode(callback, type); }
        @Override public void onActionModeStarted(ActionMode mode) { delegate.onActionModeStarted(mode); }
        @Override public void onActionModeFinished(ActionMode mode) { delegate.onActionModeFinished(mode); }
        @Override public void onProvideKeyboardShortcuts(List<KeyboardShortcutGroup> data, @Nullable Menu menu, int deviceId) { delegate.onProvideKeyboardShortcuts(data, menu, deviceId); }
        @Override public void onPointerCaptureChanged(boolean hasCapture) { delegate.onPointerCaptureChanged(hasCapture); }
    }
}
