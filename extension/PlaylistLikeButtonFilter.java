package app.morphe.extension.music.patches.miniplayer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.RelativeLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.facebook.litho.ComponentHost;
import com.facebook.litho.TextContent;

import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runtime extension for the "Playlist song like button" patch.
 *
 * Design:
 * 1. Classic XML playlists (user playlists, Liked Music, albums): hooks MusicTwoColumnItemPresenter
 *    on bind to read the row's exact MusicTwoColumnItemRenderer protobuf (videoId, playlistId,
 *    initial like state, and exact LikeEndpoint commands) and adds a real native clickable ImageView
 *    inside two_column_item_content next to contextual_menu_container so titles ellipsize cleanly
 *    and scrolling/swiping/animations stay 100% native.
 * 2. Litho playlists (e.g. Recap): inspects Litho Element protobufs and draws a native
 *    LikeButtonDrawable inside the row's ComponentHost ViewOverlay with touch handling in
 *    ComponentHost.dispatchTouchEvent.
 * 3. Command dispatch: captures BOTH the composite AccountScopeCommandRouter AND every
 *    CommandMappingFactory instance (Activity + Account scopes) on construction, using a mutable
 *    HashMap and synchronous unknown-command detection so LikeEndpoint (63158558) always executes
 *    through YouTube Music's authenticated Account-scoped handler.
 * 4. Live state sync: observes EntityMutationPayload updates and live like/dislike/removelike
 *    InnerTube requests to keep all visible classic and Litho rows synchronized.
 */
@SuppressWarnings("unused")
public final class PlaylistLikeButtonFilter {

    private static final String TAG = "MorphePlaylistLike";

    /**
     * Patch interface implemented on YouTube Music's CommandMappingFactory class.
     */
    public interface CommandExecutor {
        void patch_playlistLikeExecuteCommand(byte[] commandBytes);

        boolean patch_playlistLikeExecuteOnResolver(@Nullable Object resolver, byte[] commandBytes);

        @Nullable
        byte[] patch_playlistLikeSerializeCommand(@Nullable Object command);
    }

    /**
     * Patch interface implemented on YouTube Music's classic MusicTwoColumnItemPresenter class.
     */
    public interface TwoColumnPresenterBridge {
        @Nullable
        View patch_playlistLikeGetView();

        @Nullable
        Object patch_playlistLikeGetCommandResolver();

        @Nullable
        byte[] patch_playlistLikeSerializeItem(@Nullable Object item);
    }

    // Verified YouTube / YouTube Music InnerTube protobuf field numbers.
    private static final int COMMAND_BROWSE_ENDPOINT_FIELD = 48687626;
    private static final int COMMAND_SEARCH_ENDPOINT_FIELD = 48687709;
    private static final int COMMAND_WATCH_ENDPOINT_FIELD = 48687757;
    private static final int COMMAND_LIKE_ENDPOINT_FIELD = 63158558;
    private static final int ELEMENTS_INNERTUBE_COMMAND_FIELD = 169495254;
    private static final int BROWSE_ENDPOINT_BROWSE_ID_FIELD = 2;

    private static final int WATCH_ENDPOINT_VIDEO_ID_FIELD = 1;
    private static final int WATCH_ENDPOINT_PLAYLIST_ID_FIELD = 2;
    private static final int WATCH_ENDPOINT_PARAMS_FIELD = 5;
    private static final int WATCH_ENDPOINT_PLAYLIST_SET_VIDEO_ID_FIELD = 13;

    private static final int LIKE_ENDPOINT_STATUS_FIELD = 1;
    private static final int LIKE_ENDPOINT_TARGET_FIELD = 2;
    private static final int LIKE_ENDPOINT_LIKE_PARAMS_FIELD = 5;
    private static final int LIKE_ENDPOINT_REMOVE_LIKE_PARAMS_FIELD = 7;
    private static final int RATING_TARGET_VIDEO_ID_FIELD = 1;

    private static final int TOGGLE_MENU_DEFAULT_ENDPOINT_FIELD = 3;
    private static final int TOGGLE_MENU_TOGGLED_ENDPOINT_FIELD = 6;
    private static final int TOGGLE_MENU_IS_TOGGLED_FIELD = 7;

    private static final int LIKE_STATUS_ENTITY_KEY_FIELD = 1;
    private static final int LIKE_STATUS_ENTITY_STATUS_FIELD = 2;

    private static final int LIKE_STATUS_LIKE = 0;
    private static final int LIKE_STATUS_DISLIKE = 1;
    private static final int LIKE_STATUS_INDIFFERENT = 2;

    private static final int STATE_UNKNOWN = -1;
    private static final int STATE_UNLIKED = 0;
    private static final int STATE_LIKED = 1;

    private static final int WIRETYPE_VARINT = 0;
    private static final int WIRETYPE_FIXED64 = 1;
    private static final int WIRETYPE_LENGTH_DELIMITED = 2;
    private static final int WIRETYPE_FIXED32 = 5;
    private static final int MAX_PROTO_FIELD_NUMBER = 536_870_911;

    // Fast pre-scan wire tag bytes computed directly from field numbers.
    private static final byte[] WATCH_ENDPOINT_TAG_BYTES =
            encodeTagBytes(COMMAND_WATCH_ENDPOINT_FIELD, WIRETYPE_LENGTH_DELIMITED);
    private static final byte[] LIKE_ENDPOINT_TAG_BYTES =
            encodeTagBytes(COMMAND_LIKE_ENDPOINT_FIELD, WIRETYPE_LENGTH_DELIMITED);
    private static final byte[] PAGE_HEADER_MARKER =
            "music_page_header.".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BLURRED_HEADER_MARKER =
            "music_blurred_background_header.".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] RESPONSIVE_HEADER_MARKER =
            "music_responsive_header.".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DETAIL_HEADER_MARKER =
            "music_detail_header.".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] LIST_ITEM_MARKER =
            "music_list_item".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TWO_COLUMN_ITEM_MARKER =
            "music_two_column_item".getBytes(StandardCharsets.US_ASCII);

    private static final Pattern VIDEO_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{11}$");
    private static final Pattern YTIMG_VIDEO_ID_PATTERN =
            Pattern.compile("ytimg\\.com/vi(?:_webp)?/([A-Za-z0-9_-]{11})/");
    private static final Pattern DURATION_PATTERN = Pattern.compile("^\\d{1,2}:\\d{2}(?::\\d{2})?$");
    private static final Pattern NON_ALNUM_PATTERN = Pattern.compile("[^\\p{L}\\p{N}]+");

    private static final int MAX_PROTO_DEPTH = 24;
    private static final int MAX_ELEMENT_BYTES = 196_608;
    private static final int MAX_TRACK_CATALOG_SIZE = 1600;
    private static final int MAX_LIKE_STATE_CACHE_SIZE = 4000;
    private static final int MAX_ROW_TEXT_DEPTH = 6;
    private static final int MAX_PARENT_WALK = 16;

    private static final float MIN_ROW_HEIGHT_DP = 44f;
    private static final float MAX_ROW_HEIGHT_DP = 116f;
    private static final float MIN_ROW_WIDTH_RATIO = 0.65f;
    private static final float BUTTON_HIT_SIZE_DP = 40f;
    private static final float BUTTON_ICON_SIZE_DP = 20f;
    private static final float DEFAULT_MENU_RESERVE_DP = 48f;
    private static final float MAX_MENU_BUTTON_SIZE_DP = 64f;
    private static final float MIN_MENU_BUTTON_SIZE_DP = 24f;
    private static final float MIN_BUTTON_START_OFFSET_DP = 88f;
    private static final long REFRESH_DEBOUNCE_MS = 32L;
    private static final long ANIMATION_DURATION_MS = 230L;

    // App-range IDs to avoid collisions with framework or APK resources.
    private static final int TAG_ROW_HOLDER = 0x7F0A5E11;
    private static final int TAG_CLASSIC_HOLDER = 0x7F0A5E12;
    private static final int LIKE_BUTTON_VIEW_ID = 0x7F0B5E12;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    // CommandExecutor (CommandMappingFactory) and composite CommandResolver registries.
    private static final CopyOnWriteArrayList<WeakReference<CommandExecutor>> commandExecutors =
            new CopyOnWriteArrayList<>();
    private static final CopyOnWriteArrayList<WeakReference<Object>> compositeResolvers =
            new CopyOnWriteArrayList<>();

    @Nullable
    private static volatile CommandExecutor primaryExecutor;
    @Nullable
    private static volatile CommandExecutor likeCapableExecutor;

    // Main-thread synchronous dispatch tracking used to detect "Unknown command not resolved".
    private static boolean dispatchingLikeCommand = false;
    private static int dispatchResolvedCount = 0;
    private static int dispatchRejectedCount = 0;
    private static int dispatchLikeEndpointCount = 0;
    @Nullable
    private static CommandExecutor dispatchLastExecutor;
    @Nullable
    private static CommandExecutor dispatchAcceptedExecutor;

    private static volatile String activePlaylistId = "";
    private static volatile boolean activePageIsPlaylist = false;
    private static volatile boolean activePlaylistIsLikedMusic = false;

    // Cached view resource IDs resolved lazily from Context.
    private static volatile boolean viewIdsResolved = false;
    private static int idTwoColumnItemContent;
    private static int idContextualMenuContainer;
    private static int idContextualMenuAnchor;
    private static int idDetailsContainer;
    private static int idContributorAvatarsContainer;
    private static int idMusicPlayButton;
    private static int idDetailPageAppBar;
    private static int idPlaylistDetailPageHeader;
    private static int idQueueList;
    private static int idPlayerPage;
    private static int idMiniPlayer;

    private static final Object CATALOG_LOCK = new Object();
    private static final Map<String, TrackEntry> tracksByVideoId = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, TrackEntry> eldest) {
            return size() > MAX_TRACK_CATALOG_SIZE;
        }
    };
    private static final Map<String, List<TrackEntry>> tracksByNormTitle = new LinkedHashMap<>(256);

    private static final Map<String, Integer> likeStateByVideoId = new ConcurrentHashMap<>(256);

    // Main-thread only weak registries so live like changes refresh every visible row.
    private static final Map<ComponentHost, RowHolder> trackedHosts = new WeakHashMap<>(64);
    private static final Map<View, ClassicRowHolder> trackedClassicRows = new WeakHashMap<>(64);
    private static boolean refreshScheduled = false;

    private static final Runnable REFRESH_VISIBLE_ROWS_RUNNABLE = () -> {
        refreshScheduled = false;
        refreshAllTrackedRows();
    };

    private PlaylistLikeButtonFilter() {
    }

    // =========================================================================
    // Injection Points
    // =========================================================================

    /**
     * Injection point. Called at the end of every CommandMappingFactory constructor.
     */
    public static void onCommandExecutorCreated(@Nullable CommandExecutor executor) {
        try {
            if (executor == null) {
                return;
            }
            registerCommandExecutor(executor);
        } catch (Exception ex) {
            Log.e(TAG, "onCommandExecutorCreated failure", ex);
        }
    }

    /**
     * Injection point. Called at the end of composite CommandResolver constructors
     * (such as AccountScopeCommandRouter).
     */
    public static void onCompositeResolverCreated(@Nullable Object resolver) {
        try {
            if (resolver == null) {
                return;
            }
            registerCompositeResolver(resolver);
        } catch (Exception ex) {
            Log.e(TAG, "onCompositeResolverCreated failure", ex);
        }
    }

    /**
     * Injection point. Called right before CommandMappingFactory logs
     * "Unknown command not resolved".
     */
    public static void onCommandNotResolved() {
        if (dispatchingLikeCommand) {
            dispatchRejectedCount++;
            if (dispatchLastExecutor != null && dispatchAcceptedExecutor == dispatchLastExecutor) {
                dispatchAcceptedExecutor = null;
            }
        }
    }

    /**
     * Injection point. Called when YouTube Music's CommandMappingFactory resolves any Command.
     */
    public static void onCommandResolved(
            @Nullable CommandExecutor executor,
            @Nullable Object command
    ) {
        try {
            if (executor != null) {
                registerCommandExecutor(executor);
                if (dispatchingLikeCommand) {
                    dispatchResolvedCount++;
                    dispatchLastExecutor = executor;
                    dispatchAcceptedExecutor = executor;
                }
            }
            if (executor == null || command == null) {
                return;
            }
            byte[] bytes = executor.patch_playlistLikeSerializeCommand(command);
            if (bytes == null || bytes.length == 0) {
                return;
            }
            inspectCommandBytes(bytes, 0);
        } catch (Exception ex) {
            Log.e(TAG, "onCommandResolved failure", ex);
        }
    }

    /**
     * Injection point for 1-arg MusicTwoColumnItemPresenter bind methods.
     */
    public static void onTwoColumnItemBound1(
            @Nullable TwoColumnPresenterBridge bridge,
            @Nullable Object item
    ) {
        handleTwoColumnItemBound(bridge, item);
    }

    /**
     * Injection point for 2-arg MusicTwoColumnItemPresenter bind methods.
     */
    public static void onTwoColumnItemBound2(
            @Nullable TwoColumnPresenterBridge bridge,
            @Nullable Object presentContext,
            @Nullable Object item
    ) {
        handleTwoColumnItemBound(bridge, item);
    }

    /**
     * Injection point for 3-arg MusicTwoColumnItemPresenter bind methods.
     */
    public static void onTwoColumnItemBound3(
            @Nullable TwoColumnPresenterBridge bridge,
            @Nullable Object arg1,
            @Nullable Object arg2,
            @Nullable Object item
    ) {
        handleTwoColumnItemBound(bridge, item);
    }

    /**
     * Injection point. Called with raw Element protobuf bytes before Litho builds a component.
     */
    public static void onElementParsed(@Nullable byte[] bytes) {
        try {
            if (bytes == null || bytes.length < 16 || bytes.length > MAX_ELEMENT_BYTES) {
                return;
            }
            final boolean isHeader = containsBytes(bytes, PAGE_HEADER_MARKER)
                    || containsBytes(bytes, BLURRED_HEADER_MARKER)
                    || containsBytes(bytes, RESPONSIVE_HEADER_MARKER)
                    || containsBytes(bytes, DETAIL_HEADER_MARKER);
            final boolean hasWatchEndpoint = containsBytes(bytes, WATCH_ENDPOINT_TAG_BYTES);
            final boolean isListItem = hasWatchEndpoint
                    || containsBytes(bytes, LIST_ITEM_MARKER)
                    || containsBytes(bytes, TWO_COLUMN_ITEM_MARKER);

            if (!isHeader && !isListItem) {
                return;
            }

            if (isHeader) {
                parsePlaylistHeaderElement(bytes);
            }
            if (isListItem) {
                parseTrackRowElement(bytes);
            }
        } catch (Exception ex) {
            Log.e(TAG, "onElementParsed failure", ex);
        }
    }

    /**
     * Injection point. Called with the payload bytes of each server EntityMutationPayload.
     */
    public static void onEntityMutationPayload(@Nullable byte[] bytes) {
        try {
            if (bytes == null || bytes.length < 6 || bytes.length > 4096) {
                return;
            }
            parseEntityMutationBytes(bytes, 0);
        } catch (Exception ex) {
            Log.e(TAG, "onEntityMutationPayload failure", ex);
        }
    }

    /**
     * Injection point. Called when YouTube Music sends like/like, like/dislike, or like/removelike.
     */
    public static void onLikeEndpointSent(
            @Nullable String serviceName,
            @Nullable String videoId
    ) {
        try {
            if (dispatchingLikeCommand) {
                dispatchLikeEndpointCount++;
            }
            if (serviceName == null || videoId == null || !isValidVideoId(videoId)) {
                return;
            }
            final int newState;
            if ("like/like".equals(serviceName)) {
                newState = STATE_LIKED;
            } else if ("like/removelike".equals(serviceName) || "like/dislike".equals(serviceName)) {
                newState = STATE_UNLIKED;
            } else {
                return;
            }
            putLikeState(videoId, newState);
            scheduleVisibleRowRefresh();
        } catch (Exception ex) {
            Log.e(TAG, "onLikeEndpointSent failure", ex);
        }
    }

    /**
     * Injection point. Called at the end of ComponentHost.onLayout(ZIIII)V.
     */
    public static void onComponentHostLayout(@Nullable ComponentHost host) {
        try {
            if (host == null) {
                return;
            }
            if (!isRowSizedCandidate(host)) {
                detachIfAttached(host);
                return;
            }

            RowHolder existing = getHolder(host);
            if (!isEligibleLithoPlaylistRowContainer(host)) {
                if (existing != null) {
                    detachHolder(host, existing);
                }
                return;
            }

            if (existing == null) {
                existing = new RowHolder(host);
                trackedHosts.put(host, existing);
            }

            final boolean bound = bindRowHost(host, existing);
            if (!bound && !existing.deferredRetryPosted) {
                existing.deferredRetryPosted = true;
                RowHolder holderRef = existing;
                host.post(() -> {
                    holderRef.deferredRetryPosted = false;
                    if (host.isAttachedToWindow()) {
                        bindRowHost(host, holderRef);
                    }
                });
            }
        } catch (Exception ex) {
            Log.e(TAG, "onComponentHostLayout failure", ex);
        }
    }

    /**
     * Injection point. Called at the start of ComponentHost.dispatchTouchEvent(MotionEvent)Z.
     * Consumes ONLY taps within our like button rect; all other touches pass through untouched.
     */
    public static boolean onComponentHostTouch(
            @Nullable ComponentHost host,
            @Nullable MotionEvent event
    ) {
        try {
            if (host == null || event == null) {
                return false;
            }
            RowHolder holder = getHolder(host);
            if (holder == null || !holder.active || holder.drawable == null || holder.boundTrack == null) {
                return false;
            }
            return holder.handleTouchEvent(host, event);
        } catch (Exception ex) {
            Log.e(TAG, "onComponentHostTouch failure", ex);
            return false;
        }
    }

    // =========================================================================
    // Classic XML Playlist Row Binding (two_column_item_content)
    // =========================================================================

    private static void handleTwoColumnItemBound(
            @Nullable TwoColumnPresenterBridge bridge,
            @Nullable Object item
    ) {
        try {
            if (bridge == null) {
                return;
            }
            Object resolver = bridge.patch_playlistLikeGetCommandResolver();
            if (resolver != null) {
                registerCompositeResolver(resolver);
            }

            View rootView = bridge.patch_playlistLikeGetView();
            if (rootView == null) {
                return;
            }
            ensureViewIds(rootView.getContext());

            ClassicRowHolder holder = getOrCreateClassicHolder(rootView);
            byte[] itemBytes = bridge.patch_playlistLikeSerializeItem(item);
            if (itemBytes == null || itemBytes.length < 8) {
                holder.boundTrack = null;
                holder.hideButton();
                return;
            }

            TrackEntry entry = parseClassicTwoColumnItem(itemBytes);
            if (entry == null) {
                holder.boundTrack = null;
                holder.hideButton();
                return;
            }

            holder.boundTrack = entry;
            updateClassicRowButton(rootView, holder, false);
        } catch (Exception ex) {
            Log.e(TAG, "handleTwoColumnItemBound failure", ex);
        }
    }

    @Nullable
    private static TrackEntry parseClassicTwoColumnItem(byte[] bytes) {
        ElementTrackScan scan = new ElementTrackScan();
        scanElementProto(bytes, 0, bytes.length, 0, scan);

        String resolvedVideoId = scan.videoId;
        if ((resolvedVideoId == null || resolvedVideoId.isEmpty())
                && scan.thumbnailVideoId != null
                && isValidVideoId(scan.thumbnailVideoId)) {
            resolvedVideoId = scan.thumbnailVideoId;
        }
        if (resolvedVideoId == null || !isValidVideoId(resolvedVideoId)) {
            return null;
        }

        final boolean hasPlaylistSetId = scan.playlistSetVideoId != null && !scan.playlistSetVideoId.isEmpty();
        final boolean hasPlaylistId = scan.playlistId != null && !scan.playlistId.isEmpty();
        final String playlistId = hasPlaylistId ? normalizePlaylistId(scan.playlistId) : activePlaylistId;
        final boolean hasPlaylistContext = hasPlaylistSetId
                || (hasPlaylistId && !isRadioMixPlaylistId(playlistId));

        if (hasPlaylistSetId && hasPlaylistId && (scan.watchParams == null || scan.watchParams.isEmpty())) {
            activePageIsPlaylist = true;
            if (!playlistId.isEmpty()) {
                activePlaylistId = playlistId;
                if (isLikedMusicPlaylistId(playlistId)) {
                    activePlaylistIsLikedMusic = true;
                }
            }
        }

        String title = "";
        for (String raw : scan.displayStrings) {
            String trimmed = raw.trim();
            if (!trimmed.isEmpty() && !isNonTitleUiString(trimmed, trimmed.toLowerCase(Locale.US))) {
                title = trimmed;
                break;
            }
        }

        TrackEntry entry = new TrackEntry(
                resolvedVideoId,
                playlistId,
                title,
                normalizeForMatch(title),
                "",
                scan.likeParams,
                scan.removeLikeParams,
                scan.likeCommandBytes,
                scan.unlikeCommandBytes,
                hasPlaylistContext
        );

        // Authoritative initial like state from the row's own ToggleMenuServiceItemRenderer
        // (unless the user already mutated this videoId in this session).
        if (scan.inlineLikeState != STATE_UNKNOWN) {
            likeStateByVideoId.putIfAbsent(entry.videoId, scan.inlineLikeState);
        } else if (isLikedMusicPlaylistId(playlistId) || activePlaylistIsLikedMusic) {
            likeStateByVideoId.putIfAbsent(entry.videoId, STATE_LIKED);
        }

        synchronized (CATALOG_LOCK) {
            tracksByVideoId.put(entry.videoId, entry);
        }

        return entry;
    }

    private static ClassicRowHolder getOrCreateClassicHolder(View rootView) {
        Object tag = rootView.getTag(TAG_CLASSIC_HOLDER);
        if (tag instanceof ClassicRowHolder existing) {
            return existing;
        }
        ClassicRowHolder holder = new ClassicRowHolder(rootView);
        rootView.setTag(TAG_CLASSIC_HOLDER, holder);
        trackedClassicRows.put(rootView, holder);
        rootView.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(@NonNull View v) {
                try {
                    updateClassicRowButton(v, holder, false);
                } catch (Exception ex) {
                    Log.e(TAG, "ClassicRowHolder onViewAttachedToWindow failure", ex);
                }
            }

            @Override
            public void onViewDetachedFromWindow(@NonNull View v) {
                if (holder.drawable != null) {
                    holder.drawable.cancelAnimation();
                }
            }
        });
        return holder;
    }

    private static void updateClassicRowButton(
            View rootView,
            ClassicRowHolder holder,
            boolean animate
    ) {
        TrackEntry track = holder.boundTrack;
        if (track == null) {
            holder.hideButton();
            return;
        }

        View contentView = (idTwoColumnItemContent != 0)
                ? rootView.findViewById(idTwoColumnItemContent)
                : null;
        if (!(contentView instanceof RelativeLayout contentLayout)) {
            holder.hideButton();
            return;
        }

        View menuContainer = (idContextualMenuContainer != 0)
                ? contentLayout.findViewById(idContextualMenuContainer)
                : null;
        View menuAnchor = (idContextualMenuAnchor != 0)
                ? contentLayout.findViewById(idContextualMenuAnchor)
                : null;

        // Exclude non-song action rows such as "Add songs" where contextual_menu_anchor is GONE.
        if (menuContainer == null || menuAnchor == null || menuAnchor.getVisibility() != View.VISIBLE) {
            holder.hideButton();
            return;
        }

        if (!isEligibleClassicPlaylistRow(rootView, track)) {
            holder.hideButton();
            return;
        }

        View detailsContainer = (idDetailsContainer != 0)
                ? contentLayout.findViewById(idDetailsContainer)
                : null;
        View contributorAvatars = (idContributorAvatarsContainer != 0)
                ? contentLayout.findViewById(idContributorAvatarsContainer)
                : null;

        final boolean liked = isVideoLiked(track);
        holder.showAndBind(contentLayout, menuContainer, detailsContainer, contributorAvatars, track, liked, animate);
    }

    private static boolean isEligibleClassicPlaylistRow(View rootView, TrackEntry track) {
        final boolean hasPlayButton = idMusicPlayButton != 0 && rootView.findViewById(idMusicPlayButton) != null;

        if (!rootView.isAttachedToWindow()) {
            // During RecyclerView.onBindViewHolder before attachment, allow optimistic binding
            // for rows that carry playlist context or are bound while a playlist page is active.
            // OnAttachStateChangeListener re-verifies the exact parent chain immediately on attach.
            return track.hasPlaylistContext || (activePageIsPlaylist && hasPlayButton);
        }

        ViewParent parent = rootView.getParent();
        boolean insideVerticalList = false;
        boolean hasPlaylistDetailHeader = false;
        boolean hasDetailPageAppBar = false;
        int depth = 0;

        while (parent instanceof View parentView && depth < MAX_PARENT_WALK) {
            final int id = parentView.getId();
            if (isDisallowedAncestorId(parentView, id)) {
                return false;
            }

            String className = parentView.getClass().getName();
            if (className.contains("RecyclerView")) {
                if (parentView.canScrollHorizontally(1) || parentView.canScrollHorizontally(-1)) {
                    return false;
                }
                insideVerticalList = true;
            }

            if (!hasPlaylistDetailHeader && parentView instanceof ViewGroup vg) {
                if (idPlaylistDetailPageHeader != 0 && vg.findViewById(idPlaylistDetailPageHeader) != null) {
                    hasPlaylistDetailHeader = true;
                }
                if (!hasDetailPageAppBar && idDetailPageAppBar != 0 && vg.findViewById(idDetailPageAppBar) != null) {
                    hasDetailPageAppBar = true;
                }
            }

            parent = parentView.getParent();
            depth++;
        }

        if (!insideVerticalList) {
            return false;
        }
        if (hasPlaylistDetailHeader) {
            return true;
        }
        if (hasDetailPageAppBar && (activePageIsPlaylist || track.hasPlaylistContext)) {
            return true;
        }
        return activePageIsPlaylist && (track.hasPlaylistContext || hasPlayButton);
    }

    private static boolean isDisallowedAncestorId(View view, int id) {
        if (id == View.NO_ID || (id & 0xFF000000) == 0) {
            return false;
        }
        if (id == idQueueList || id == idPlayerPage || id == idMiniPlayer) {
            return true;
        }
        try {
            String entry = view.getResources().getResourceEntryName(id);
            return "player_page".equals(entry)
                    || "queue_list".equals(entry)
                    || "queue_container".equals(entry)
                    || "mini_player".equals(entry)
                    || "player_bottom_sheet".equals(entry)
                    || "design_bottom_sheet".equals(entry)
                    || entry.contains("bottom_sheet")
                    || entry.contains("menu_sheet")
                    || entry.contains("player_overlay");
        } catch (Resources.NotFoundException ex) {
            return false;
        }
    }

    private static void ensureViewIds(Context context) {
        if (viewIdsResolved) {
            return;
        }
        Resources res = context.getResources();
        String pkg = context.getPackageName();
        idTwoColumnItemContent = res.getIdentifier("two_column_item_content", "id", pkg);
        idContextualMenuContainer = res.getIdentifier("contextual_menu_container", "id", pkg);
        idContextualMenuAnchor = res.getIdentifier("contextual_menu_anchor", "id", pkg);
        idDetailsContainer = res.getIdentifier("details_container", "id", pkg);
        idContributorAvatarsContainer = res.getIdentifier("contributor_avatars_container", "id", pkg);
        idMusicPlayButton = res.getIdentifier("music_play_button", "id", pkg);
        idDetailPageAppBar = res.getIdentifier("detail_page_app_bar", "id", pkg);
        idPlaylistDetailPageHeader = res.getIdentifier("playlist_detail_page_header", "id", pkg);
        idQueueList = res.getIdentifier("queue_list", "id", pkg);
        idPlayerPage = res.getIdentifier("player_page", "id", pkg);
        idMiniPlayer = res.getIdentifier("mini_player", "id", pkg);
        viewIdsResolved = true;
    }

    // =========================================================================
    // Command, Element & Entity Protobuf Parsing
    // =========================================================================

    private static void inspectCommandBytes(byte[] bytes, int depth) {
        if (depth > 4 || bytes.length == 0) {
            return;
        }
        ProtoReader reader = new ProtoReader(bytes, 0, bytes.length);
        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int fieldNumber = tag >>> 3;
            final int wireType = tag & 7;
            if (fieldNumber == COMMAND_BROWSE_ENDPOINT_FIELD
                    && wireType == WIRETYPE_LENGTH_DELIMITED) {
                byte[] browseBytes = reader.readBytes();
                if (browseBytes == null) {
                    return;
                }
                String browseId = readStringField(browseBytes, BROWSE_ENDPOINT_BROWSE_ID_FIELD);
                if (browseId != null && !browseId.isEmpty()) {
                    onBrowseIdChanged(browseId);
                }
            } else if (fieldNumber == COMMAND_SEARCH_ENDPOINT_FIELD
                    && wireType == WIRETYPE_LENGTH_DELIMITED) {
                if (!reader.skipField(wireType)) {
                    return;
                }
                activePageIsPlaylist = false;
                activePlaylistIsLikedMusic = false;
                activePlaylistId = "";
                scheduleVisibleRowRefresh();
            } else if (fieldNumber == COMMAND_LIKE_ENDPOINT_FIELD
                    && wireType == WIRETYPE_LENGTH_DELIMITED) {
                byte[] likeBytes = reader.readBytes();
                if (likeBytes == null) {
                    return;
                }
                applyLikeEndpointBytes(likeBytes);
            } else if (fieldNumber == ELEMENTS_INNERTUBE_COMMAND_FIELD
                    && wireType == WIRETYPE_LENGTH_DELIMITED) {
                byte[] nested = reader.readBytes();
                if (nested == null) {
                    return;
                }
                inspectCommandBytes(nested, depth + 1);
            } else if (!reader.skipField(wireType)) {
                return;
            }
        }
    }

    private static void onBrowseIdChanged(String browseId) {
        if (isPlaylistOrAlbumBrowseId(browseId)) {
            String normalizedId = normalizePlaylistId(browseId);
            activePlaylistId = normalizedId;
            activePageIsPlaylist = true;
            activePlaylistIsLikedMusic = isLikedMusicPlaylistId(browseId)
                    || isLikedMusicPlaylistId(normalizedId);
            scheduleVisibleRowRefresh();
        } else if (isNonPlaylistTabBrowseId(browseId)) {
            activePageIsPlaylist = false;
            activePlaylistIsLikedMusic = false;
            activePlaylistId = "";
            scheduleVisibleRowRefresh();
        }
    }

    private static void applyLikeEndpointBytes(byte[] likeBytes) {
        ProtoReader reader = new ProtoReader(likeBytes, 0, likeBytes.length);
        int status = -1;
        String videoId = null;
        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int field = tag >>> 3;
            final int wireType = tag & 7;
            if (field == LIKE_ENDPOINT_STATUS_FIELD && wireType == WIRETYPE_VARINT) {
                status = (int) reader.readVarint64();
            } else if (field == LIKE_ENDPOINT_TARGET_FIELD
                    && wireType == WIRETYPE_LENGTH_DELIMITED) {
                byte[] targetBytes = reader.readBytes();
                if (targetBytes == null) {
                    return;
                }
                videoId = readStringField(targetBytes, RATING_TARGET_VIDEO_ID_FIELD);
            } else if (!reader.skipField(wireType)) {
                return;
            }
        }
        if (reader.malformed) {
            return;
        }
        if (videoId != null && isValidVideoId(videoId)
                && status >= LIKE_STATUS_LIKE && status <= LIKE_STATUS_INDIFFERENT) {
            putLikeState(videoId, status == LIKE_STATUS_LIKE ? STATE_LIKED : STATE_UNLIKED);
            scheduleVisibleRowRefresh();
        }
    }

    private static void parsePlaylistHeaderElement(byte[] bytes) {
        List<String> strings = new ArrayList<>(12);
        collectShortUtf8Strings(bytes, 0, bytes.length, 0, strings, 32);

        String foundPlaylistId = null;
        boolean foundLikedMarker = false;
        for (String s : strings) {
            if ("FEmusic_liked_videos".equals(s) || "VLLM".equals(s) || "LM".equals(s)
                    || "Liked music".equalsIgnoreCase(s) || "Liked songs".equalsIgnoreCase(s)) {
                foundLikedMarker = true;
            }
            if (foundPlaylistId == null && isLikelyPlaylistId(s)) {
                foundPlaylistId = normalizePlaylistId(s);
            }
        }
        if (foundPlaylistId != null || foundLikedMarker) {
            activePageIsPlaylist = true;
            if (foundPlaylistId != null && !foundPlaylistId.isEmpty()) {
                activePlaylistId = foundPlaylistId;
            } else if (foundLikedMarker) {
                activePlaylistId = "LM";
            }
            activePlaylistIsLikedMusic = foundLikedMarker || isLikedMusicPlaylistId(activePlaylistId);
            scheduleVisibleRowRefresh();
        }
    }

    private static void parseTrackRowElement(byte[] bytes) {
        ElementTrackScan scan = new ElementTrackScan();
        scanElementProto(bytes, 0, bytes.length, 0, scan);

        String resolvedVideoId = scan.videoId;
        if ((resolvedVideoId == null || resolvedVideoId.isEmpty())
                && activePageIsPlaylist
                && scan.thumbnailVideoId != null
                && isValidVideoId(scan.thumbnailVideoId)) {
            resolvedVideoId = scan.thumbnailVideoId;
        }
        if (resolvedVideoId == null || resolvedVideoId.isEmpty()) {
            return;
        }

        final boolean hasPlaylistSetId = scan.playlistSetVideoId != null && !scan.playlistSetVideoId.isEmpty();
        final boolean hasPlaylistId = scan.playlistId != null && !scan.playlistId.isEmpty();
        final boolean hasNoWatchParams = scan.watchParams == null || scan.watchParams.isEmpty();
        final boolean matchesActivePlaylist = hasPlaylistId
                && !activePlaylistId.isEmpty()
                && normalizePlaylistId(scan.playlistId).equals(activePlaylistId);

        if (hasPlaylistSetId && hasPlaylistId && hasNoWatchParams) {
            activePageIsPlaylist = true;
            String normalized = normalizePlaylistId(scan.playlistId);
            if (!normalized.isEmpty()) {
                activePlaylistId = normalized;
                if (isLikedMusicPlaylistId(normalized)) {
                    activePlaylistIsLikedMusic = true;
                }
            }
        }

        final boolean isPlaylistRow = (hasPlaylistSetId && hasPlaylistId)
                || matchesActivePlaylist
                || (activePageIsPlaylist && (hasPlaylistId || scan.thumbnailVideoId != null));

        if (!isPlaylistRow) {
            return;
        }

        String title = null;
        List<String> subtitles = new ArrayList<>(3);
        for (String raw : scan.displayStrings) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String lower = trimmed.toLowerCase(Locale.US);
            if (lower.equals("remove from liked music") || lower.equals("remove from liked songs")) {
                if (scan.inlineLikeState == STATE_UNKNOWN) {
                    scan.inlineLikeState = STATE_LIKED;
                }
                continue;
            }
            if (lower.equals("add to liked music") || lower.equals("add to liked songs")) {
                if (scan.inlineLikeState == STATE_UNKNOWN) {
                    scan.inlineLikeState = STATE_UNLIKED;
                }
                continue;
            }
            if (isNonTitleUiString(trimmed, lower)) {
                continue;
            }
            if (title == null) {
                title = trimmed;
            } else if (!trimmed.equalsIgnoreCase(title) && subtitles.size() < 3) {
                subtitles.add(trimmed);
            }
        }

        if (title == null) {
            return;
        }

        String normTitle = normalizeForMatch(title);
        if (normTitle.isEmpty()) {
            return;
        }
        String subtitleJoined = TextUtils.join(" ", subtitles);
        String normSubtitle = normalizeForMatch(subtitleJoined);
        String playlistId = hasPlaylistId ? normalizePlaylistId(scan.playlistId) : activePlaylistId;

        TrackEntry entry = new TrackEntry(
                resolvedVideoId,
                playlistId,
                title,
                normTitle,
                normSubtitle,
                scan.likeParams,
                scan.removeLikeParams,
                scan.likeCommandBytes,
                scan.unlikeCommandBytes,
                true
        );

        synchronized (CATALOG_LOCK) {
            tracksByVideoId.put(entry.videoId, entry);
            List<TrackEntry> bucket = tracksByNormTitle.get(normTitle);
            if (bucket == null) {
                bucket = new ArrayList<>(2);
                tracksByNormTitle.put(normTitle, bucket);
            }
            boolean replaced = false;
            for (int i = 0; i < bucket.size(); i++) {
                if (bucket.get(i).videoId.equals(entry.videoId)) {
                    bucket.set(i, entry);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                bucket.add(entry);
            }
        }

        if (scan.inlineLikeState != STATE_UNKNOWN) {
            likeStateByVideoId.putIfAbsent(entry.videoId, scan.inlineLikeState);
        } else if (isLikedMusicPlaylistId(playlistId) || activePlaylistIsLikedMusic) {
            likeStateByVideoId.putIfAbsent(entry.videoId, STATE_LIKED);
        }

        scheduleVisibleRowRefresh();
    }

    private static void scanElementProto(
            byte[] data,
            int offset,
            int length,
            int depth,
            ElementTrackScan out
    ) {
        if (depth > MAX_PROTO_DEPTH || length <= 0) {
            return;
        }
        ProtoReader reader = new ProtoReader(data, offset, length);
        String field1Str = null;
        int field2Varint = -1;
        int field7Varint = -1;
        int field3Off = -1;
        int field3Len = 0;
        int field6Off = -1;
        int field6Len = 0;
        int fieldCount = 0;

        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int fieldNumber = tag >>> 3;
            final int wireType = tag & 7;
            fieldCount++;

            if (wireType == WIRETYPE_VARINT) {
                long val = reader.readVarint64();
                if (reader.malformed) {
                    return;
                }
                if (fieldNumber == LIKE_STATUS_ENTITY_STATUS_FIELD && val >= 0 && val <= 2) {
                    field2Varint = (int) val;
                } else if (fieldNumber == TOGGLE_MENU_IS_TOGGLED_FIELD && (val == 0L || val == 1L)) {
                    field7Varint = (int) val;
                }
            } else if (wireType == WIRETYPE_LENGTH_DELIMITED) {
                int subLen = reader.readLength();
                if (subLen < 0) {
                    return;
                }
                int subOffset = reader.pos;
                reader.pos += subLen;
                if (subLen == 0) {
                    continue;
                }

                if (fieldNumber == TOGGLE_MENU_DEFAULT_ENDPOINT_FIELD) {
                    field3Off = subOffset;
                    field3Len = subLen;
                } else if (fieldNumber == TOGGLE_MENU_TOGGLED_ENDPOINT_FIELD) {
                    field6Off = subOffset;
                    field6Len = subLen;
                }

                if (fieldNumber == COMMAND_WATCH_ENDPOINT_FIELD) {
                    parseWatchEndpointSlice(data, subOffset, subLen, out);
                    continue;
                }
                if (fieldNumber == COMMAND_LIKE_ENDPOINT_FIELD) {
                    parseLikeEndpointSlice(data, subOffset, subLen, offset, length, out);
                    continue;
                }

                final boolean looksLikeText = isLikelyUtf8Text(data, subOffset, subLen);
                final boolean nestedProto = subLen >= 2
                        && (!looksLikeText || isValidProtobufSlice(data, subOffset, subLen, true));
                if (nestedProto) {
                    scanElementProto(data, subOffset, subLen, depth + 1, out);
                } else if (looksLikeText) {
                    String text = new String(data, subOffset, subLen, StandardCharsets.UTF_8);
                    if (fieldNumber == LIKE_STATUS_ENTITY_KEY_FIELD && field1Str == null) {
                        field1Str = text;
                    }
                    if (out.thumbnailVideoId == null && text.contains("ytimg.com/vi")) {
                        Matcher m = YTIMG_VIDEO_ID_PATTERN.matcher(text);
                        if (m.find()) {
                            out.thumbnailVideoId = m.group(1);
                        }
                    }
                    if (out.displayStrings.size() < 28 && subLen <= 180) {
                        out.displayStrings.add(text);
                    }
                }
            } else if (!reader.skipField(wireType)) {
                return;
            }
        }

        if (reader.malformed) {
            return;
        }

        // Locale-independent initial like state from ToggleMenuServiceItemRenderer:
        // field 3 = defaultServiceEndpoint, field 6 = toggledServiceEndpoint, field 7 = isToggled.
        if (field3Len > 0 && containsBytesSlice(data, field3Off, field3Len, LIKE_ENDPOINT_TAG_BYTES)) {
            int defaultStatus = extractLikeStatusFromCommandSlice(data, field3Off, field3Len);
            if (defaultStatus == LIKE_STATUS_LIKE) {
                out.inlineLikeState = (field7Varint == 1) ? STATE_LIKED : STATE_UNLIKED;
            } else if (defaultStatus == LIKE_STATUS_INDIFFERENT) {
                out.inlineLikeState = (field7Varint == 1) ? STATE_UNLIKED : STATE_LIKED;
            }
        } else if (field6Len > 0 && containsBytesSlice(data, field6Off, field6Len, LIKE_ENDPOINT_TAG_BYTES)) {
            int toggledStatus = extractLikeStatusFromCommandSlice(data, field6Off, field6Len);
            if (toggledStatus == LIKE_STATUS_INDIFFERENT) {
                out.inlineLikeState = (field7Varint == 1) ? STATE_LIKED : STATE_UNLIKED;
            } else if (toggledStatus == LIKE_STATUS_LIKE) {
                out.inlineLikeState = (field7Varint == 1) ? STATE_UNLIKED : STATE_LIKED;
            }
        }

        if (fieldCount >= 2 && fieldCount <= 4 && field1Str != null && field2Varint >= 0) {
            String entityVideoId = extractVideoIdFromLikeEntityKey(field1Str);
            if (entityVideoId != null) {
                final int state = (field2Varint == LIKE_STATUS_LIKE) ? STATE_LIKED : STATE_UNLIKED;
                putLikeState(entityVideoId, state);
                if (entityVideoId.equals(out.videoId)) {
                    out.inlineLikeState = state;
                }
            }
        }
    }

    private static int extractLikeStatusFromCommandSlice(byte[] data, int offset, int length) {
        ProtoReader reader = new ProtoReader(data, offset, length);
        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int field = tag >>> 3;
            final int wireType = tag & 7;
            if (field == COMMAND_LIKE_ENDPOINT_FIELD && wireType == WIRETYPE_LENGTH_DELIMITED) {
                int subLen = reader.readLength();
                if (subLen <= 0) {
                    return -1;
                }
                int subOff = reader.pos;
                reader.pos += subLen;
                ProtoReader likeReader = new ProtoReader(data, subOff, subLen);
                int lTag;
                while ((lTag = likeReader.readTag()) != 0) {
                    final int lField = lTag >>> 3;
                    final int lWire = lTag & 7;
                    if (lField == LIKE_ENDPOINT_STATUS_FIELD && lWire == WIRETYPE_VARINT) {
                        int status = (int) likeReader.readVarint64();
                        return likeReader.malformed ? -1 : status;
                    }
                    if (!likeReader.skipField(lWire)) {
                        return -1;
                    }
                }
                return -1;
            } else if (!reader.skipField(wireType)) {
                return -1;
            }
        }
        return -1;
    }

    private static void parseWatchEndpointSlice(
            byte[] data,
            int offset,
            int length,
            ElementTrackScan out
    ) {
        ProtoReader reader = new ProtoReader(data, offset, length);
        String vid = null;
        String plId = null;
        String setVidId = null;
        String params = null;
        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int field = tag >>> 3;
            final int wireType = tag & 7;
            if (wireType == WIRETYPE_LENGTH_DELIMITED) {
                switch (field) {
                    case WATCH_ENDPOINT_VIDEO_ID_FIELD -> vid = reader.readString();
                    case WATCH_ENDPOINT_PLAYLIST_ID_FIELD -> plId = reader.readString();
                    case WATCH_ENDPOINT_PARAMS_FIELD -> params = reader.readString();
                    case WATCH_ENDPOINT_PLAYLIST_SET_VIDEO_ID_FIELD -> setVidId = reader.readString();
                    default -> {
                        if (!reader.skipField(wireType)) {
                            return;
                        }
                    }
                }
                if (reader.malformed) {
                    return;
                }
            } else if (!reader.skipField(wireType)) {
                return;
            }
        }
        if (reader.malformed) {
            return;
        }

        if (vid != null && isValidVideoId(vid)) {
            if (out.videoId == null
                    || (plId != null && !plId.isEmpty() && (out.playlistId == null || out.playlistId.isEmpty()))) {
                out.videoId = vid;
                out.playlistId = plId;
                out.playlistSetVideoId = setVidId;
                out.watchParams = params;
            }
        }
    }

    private static void parseLikeEndpointSlice(
            byte[] data,
            int offset,
            int length,
            int parentCommandOffset,
            int parentCommandLength,
            ElementTrackScan out
    ) {
        ProtoReader reader = new ProtoReader(data, offset, length);
        int status = -1;
        String targetVid = null;
        String likeParams = null;
        String removeParams = null;
        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int field = tag >>> 3;
            final int wireType = tag & 7;
            if (field == LIKE_ENDPOINT_STATUS_FIELD && wireType == WIRETYPE_VARINT) {
                status = (int) reader.readVarint64();
            } else if (field == LIKE_ENDPOINT_TARGET_FIELD && wireType == WIRETYPE_LENGTH_DELIMITED) {
                byte[] targetBytes = reader.readBytes();
                if (targetBytes == null) {
                    return;
                }
                targetVid = readStringField(targetBytes, RATING_TARGET_VIDEO_ID_FIELD);
            } else if (field == LIKE_ENDPOINT_LIKE_PARAMS_FIELD && wireType == WIRETYPE_LENGTH_DELIMITED) {
                likeParams = reader.readString();
            } else if (field == LIKE_ENDPOINT_REMOVE_LIKE_PARAMS_FIELD && wireType == WIRETYPE_LENGTH_DELIMITED) {
                removeParams = reader.readString();
            } else if (!reader.skipField(wireType)) {
                return;
            }
            if (reader.malformed) {
                return;
            }
        }
        if (reader.malformed) {
            return;
        }

        if (targetVid != null && isValidVideoId(targetVid)) {
            if (out.videoId == null) {
                out.videoId = targetVid;
            }
            if (status == LIKE_STATUS_LIKE) {
                if (likeParams != null && !likeParams.isEmpty()) {
                    out.likeParams = likeParams;
                }
                if (out.likeCommandBytes == null && parentCommandLength > 0 && parentCommandLength <= 2048) {
                    out.likeCommandBytes = Arrays.copyOfRange(
                            data, parentCommandOffset, parentCommandOffset + parentCommandLength
                    );
                }
            } else if (status == LIKE_STATUS_INDIFFERENT) {
                if (removeParams != null && !removeParams.isEmpty()) {
                    out.removeLikeParams = removeParams;
                }
                if (out.unlikeCommandBytes == null && parentCommandLength > 0 && parentCommandLength <= 2048) {
                    out.unlikeCommandBytes = Arrays.copyOfRange(
                            data, parentCommandOffset, parentCommandOffset + parentCommandLength
                    );
                }
            }
        }
    }

    private static void parseEntityMutationBytes(byte[] data, int depth) {
        if (depth > 2 || data.length < 4) {
            return;
        }
        ProtoReader reader = new ProtoReader(data, 0, data.length);
        String keyStr = null;
        int statusVal = -1;
        int fieldCount = 0;
        byte[] nestedCandidate = null;

        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int field = tag >>> 3;
            final int wireType = tag & 7;
            fieldCount++;
            if (field == LIKE_STATUS_ENTITY_KEY_FIELD && wireType == WIRETYPE_LENGTH_DELIMITED) {
                byte[] raw = reader.readBytes();
                if (raw == null) {
                    return;
                }
                if (isLikelyUtf8Text(raw, 0, raw.length) && !isValidProtobufSlice(raw, 0, raw.length, true)) {
                    keyStr = new String(raw, StandardCharsets.UTF_8);
                } else if (nestedCandidate == null && raw.length >= 4) {
                    nestedCandidate = raw;
                }
            } else if (field == LIKE_STATUS_ENTITY_STATUS_FIELD && wireType == WIRETYPE_VARINT) {
                long v = reader.readVarint64();
                if (reader.malformed) {
                    return;
                }
                if (v >= LIKE_STATUS_LIKE && v <= LIKE_STATUS_INDIFFERENT) {
                    statusVal = (int) v;
                }
            } else if (wireType == WIRETYPE_LENGTH_DELIMITED && fieldCount == 1 && depth == 0) {
                nestedCandidate = reader.readBytes();
                if (nestedCandidate == null) {
                    return;
                }
            } else if (!reader.skipField(wireType)) {
                return;
            }
        }
        if (reader.malformed) {
            return;
        }

        if (keyStr != null && statusVal >= 0 && fieldCount <= 5) {
            String videoId = extractVideoIdFromLikeEntityKey(keyStr);
            if (videoId != null) {
                putLikeState(videoId, statusVal == LIKE_STATUS_LIKE ? STATE_LIKED : STATE_UNLIKED);
                scheduleVisibleRowRefresh();
                return;
            }
        }
        if (nestedCandidate != null && fieldCount == 1) {
            parseEntityMutationBytes(nestedCandidate, depth + 1);
        }
    }

    /**
     * Builds a serialized YouTube Music Command protobuf containing a LikeEndpoint extension
     * (field 63158558) with explicit proto2 status (LIKE=0 or INDIFFERENT=2) and video target.
     */
    static byte[] buildLikeCommandBytes(
            String videoId,
            boolean like,
            @Nullable String likeParams,
            @Nullable String removeLikeParams
    ) {
        ByteArrayOutputStream target = new ByteArrayOutputStream(16);
        writeLengthDelimited(target, RATING_TARGET_VIDEO_ID_FIELD, videoId.getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream likeEndpoint = new ByteArrayOutputStream(48);
        writeVarintField(likeEndpoint, LIKE_ENDPOINT_STATUS_FIELD, like ? LIKE_STATUS_LIKE : LIKE_STATUS_INDIFFERENT);
        writeLengthDelimited(likeEndpoint, LIKE_ENDPOINT_TARGET_FIELD, target.toByteArray());

        if (like && likeParams != null && !likeParams.isEmpty()) {
            writeLengthDelimited(likeEndpoint, LIKE_ENDPOINT_LIKE_PARAMS_FIELD, likeParams.getBytes(StandardCharsets.UTF_8));
        } else if (!like && removeLikeParams != null && !removeLikeParams.isEmpty()) {
            writeLengthDelimited(likeEndpoint, LIKE_ENDPOINT_REMOVE_LIKE_PARAMS_FIELD, removeLikeParams.getBytes(StandardCharsets.UTF_8));
        }

        ByteArrayOutputStream command = new ByteArrayOutputStream(64);
        writeLengthDelimited(command, COMMAND_LIKE_ENDPOINT_FIELD, likeEndpoint.toByteArray());
        return command.toByteArray();
    }

    private static byte[] encodeTagBytes(int fieldNumber, int wireType) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8);
        writeRawVarint(out, ((long) fieldNumber << 3) | (wireType & 7L));
        return out.toByteArray();
    }

    private static void writeVarintField(ByteArrayOutputStream out, int fieldNumber, int value) {
        writeRawVarint(out, ((long) fieldNumber << 3) | WIRETYPE_VARINT);
        writeRawVarint(out, value & 0xFFFFFFFFL);
    }

    private static void writeLengthDelimited(ByteArrayOutputStream out, int fieldNumber, byte[] value) {
        writeRawVarint(out, ((long) fieldNumber << 3) | WIRETYPE_LENGTH_DELIMITED);
        writeRawVarint(out, value.length);
        out.write(value, 0, value.length);
    }

    private static void writeRawVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
    }

    @Nullable
    private static String readStringField(byte[] bytes, int targetFieldNumber) {
        ProtoReader reader = new ProtoReader(bytes, 0, bytes.length);
        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int field = tag >>> 3;
            final int wireType = tag & 7;
            if (field == targetFieldNumber && wireType == WIRETYPE_LENGTH_DELIMITED) {
                return reader.readString();
            }
            if (!reader.skipField(wireType)) {
                return null;
            }
        }
        return null;
    }

    /**
     * Extracts an 11-character videoId from a URL-encoded Base64 LikeStatusEntity key.
     */
    @Nullable
    static String extractVideoIdFromLikeEntityKey(@Nullable String rawKey) {
        if (rawKey == null || rawKey.length() < 16 || rawKey.length() > 96) {
            return null;
        }
        try {
            String decodedStr = rawKey.indexOf('%') >= 0
                    ? URLDecoder.decode(rawKey, "UTF-8")
                    : rawKey;
            byte[] decoded;
            try {
                decoded = Base64.decode(decodedStr, Base64.URL_SAFE | Base64.NO_WRAP);
            } catch (IllegalArgumentException ex) {
                decoded = Base64.decode(decodedStr, Base64.DEFAULT);
            }
            if (decoded == null || decoded.length < 13 || decoded.length > 48) {
                return null;
            }
            String videoId = readStringField(decoded, 1);
            if (videoId != null && isValidVideoId(videoId)) {
                return videoId;
            }
        } catch (Exception ex) {
            Log.d(TAG, "Ignoring non-video LikeStatusEntity key", ex);
            return null;
        }
        return null;
    }

    // =========================================================================
    // CommandResolver Registry & Account-Scoped LikeEndpoint Dispatch
    // =========================================================================

    private static void registerCommandExecutor(CommandExecutor executor) {
        primaryExecutor = executor;
        for (WeakReference<CommandExecutor> ref : commandExecutors) {
            CommandExecutor existing = ref.get();
            if (existing == null) {
                commandExecutors.remove(ref);
            } else if (existing == executor) {
                return;
            }
        }
        commandExecutors.add(new WeakReference<>(executor));
    }

    private static void registerCompositeResolver(Object resolver) {
        for (WeakReference<Object> ref : compositeResolvers) {
            Object existing = ref.get();
            if (existing == null) {
                compositeResolvers.remove(ref);
            } else if (existing == resolver) {
                return;
            }
        }
        compositeResolvers.add(new WeakReference<>(resolver));
    }

    private static boolean dispatchLikeCommand(TrackEntry track, boolean targetLiked) {
        byte[] commandBytes = targetLiked ? track.likeCommandBytes : track.unlikeCommandBytes;
        if (commandBytes == null || commandBytes.length == 0) {
            commandBytes = buildLikeCommandBytes(
                    track.videoId,
                    targetLiked,
                    track.likeParams,
                    track.removeLikeParams
            );
        }

        // 1. Fast path: reuse the CommandMappingFactory instance already proven to handle LikeEndpoint.
        CommandExecutor cached = likeCapableExecutor;
        if (cached != null) {
            if (tryExecuteOnCommandExecutor(cached, commandBytes)) {
                return true;
            }
            likeCapableExecutor = null;
        }

        // 2. Primary path: route through composite CommandResolver (AccountScopeCommandRouter /
        //    presenter CommandResolver) which delegates LikeEndpoint to AccountScopeCommandRouterFragment.
        CommandExecutor bridge = primaryExecutor;
        if (bridge == null) {
            for (WeakReference<CommandExecutor> ref : commandExecutors) {
                CommandExecutor candidate = ref.get();
                if (candidate != null) {
                    bridge = candidate;
                    primaryExecutor = candidate;
                    break;
                }
            }
        }

        if (bridge != null) {
            for (WeakReference<Object> ref : compositeResolvers) {
                Object resolver = ref.get();
                if (resolver == null) {
                    compositeResolvers.remove(ref);
                    continue;
                }
                if (tryExecuteOnCompositeResolver(bridge, resolver, commandBytes)) {
                    return true;
                }
            }
        }

        // 3. Fallback path: iterate all captured CommandMappingFactory instances (Activity + Account
        //    scopes captured via <init>) until one resolves LikeEndpoint without rejecting.
        for (WeakReference<CommandExecutor> ref : commandExecutors) {
            CommandExecutor exec = ref.get();
            if (exec == null) {
                commandExecutors.remove(ref);
                continue;
            }
            if (exec == cached) {
                continue;
            }
            if (tryExecuteOnCommandExecutor(exec, commandBytes)) {
                likeCapableExecutor = exec;
                return true;
            }
        }

        Log.w(TAG, "No CommandResolver accepted LikeEndpoint for " + track.videoId
                + " (executors=" + commandExecutors.size()
                + ", composites=" + compositeResolvers.size() + ")");
        return false;
    }

    private static boolean tryExecuteOnCompositeResolver(
            CommandExecutor bridge,
            Object resolver,
            byte[] commandBytes
    ) {
        dispatchingLikeCommand = true;
        dispatchResolvedCount = 0;
        dispatchRejectedCount = 0;
        dispatchLikeEndpointCount = 0;
        dispatchLastExecutor = null;
        dispatchAcceptedExecutor = null;
        try {
            final boolean invoked = bridge.patch_playlistLikeExecuteOnResolver(resolver, commandBytes);
            if (!invoked) {
                return false;
            }
            final boolean acceptedByMappingFactory = dispatchResolvedCount > dispatchRejectedCount;
            final boolean sentLikeEndpoint = dispatchLikeEndpointCount > 0;
            final boolean handledDirectly = dispatchResolvedCount == 0 && dispatchRejectedCount == 0;
            if (acceptedByMappingFactory && dispatchAcceptedExecutor != null) {
                likeCapableExecutor = dispatchAcceptedExecutor;
            }
            return sentLikeEndpoint || acceptedByMappingFactory || handledDirectly;
        } catch (Exception ex) {
            Log.e(TAG, "Composite CommandResolver dispatch failed", ex);
            return false;
        } finally {
            dispatchingLikeCommand = false;
            dispatchLastExecutor = null;
            dispatchAcceptedExecutor = null;
        }
    }

    private static boolean tryExecuteOnCommandExecutor(
            CommandExecutor executor,
            byte[] commandBytes
    ) {
        dispatchingLikeCommand = true;
        dispatchResolvedCount = 0;
        dispatchRejectedCount = 0;
        dispatchLikeEndpointCount = 0;
        dispatchLastExecutor = null;
        dispatchAcceptedExecutor = null;
        try {
            executor.patch_playlistLikeExecuteCommand(commandBytes);
            return dispatchLikeEndpointCount > 0
                    || (dispatchRejectedCount == 0 && dispatchResolvedCount > 0);
        } catch (Exception ex) {
            Log.e(TAG, "CommandExecutor dispatch failed", ex);
            return false;
        } finally {
            dispatchingLikeCommand = false;
            dispatchLastExecutor = null;
            dispatchAcceptedExecutor = null;
        }
    }

    // =========================================================================
    // Native Litho ComponentHost Binding & Lifecycle
    // =========================================================================

    private static boolean bindRowHost(ComponentHost host, RowHolder holder) {
        if (!host.isAttachedToWindow() || !host.isShown() || !isRowSizedCandidate(host)) {
            holder.deactivate(host);
            return false;
        }

        if (hasAncestorOrDescendantHolder(host)) {
            holder.deactivate(host);
            return false;
        }

        List<String> rowTexts = collectRowTexts(host);
        if (rowTexts.isEmpty()) {
            holder.deactivate(host);
            return false;
        }

        TrackEntry matched = matchTrackForRow(rowTexts);
        if (matched == null) {
            holder.deactivate(host);
            return false;
        }

        final float density = host.getResources().getDisplayMetrics().density;
        final int hostW = host.getWidth();
        final int hostH = host.getHeight();
        final boolean isRtl = host.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;

        final int hitSize = Math.round(BUTTON_HIT_SIZE_DP * density);
        final int iconSize = Math.round(BUTTON_ICON_SIZE_DP * density);
        final int minStartOffset = Math.round(MIN_BUTTON_START_OFFSET_DP * density);

        Rect menuRect = findTrailingMenuRect(host, hostW, hostH, isRtl, density);

        final int left;
        final int centerY;
        if (menuRect != null) {
            centerY = menuRect.centerY();
            left = isRtl ? menuRect.right : (menuRect.left - hitSize);
        } else {
            final int menuReserve = Math.round(DEFAULT_MENU_RESERVE_DP * density);
            centerY = hostH / 2;
            left = isRtl ? menuReserve : (hostW - menuReserve - hitSize);
        }

        if ((!isRtl && left < minStartOffset) || (isRtl && (left + hitSize) > (hostW - minStartOffset))) {
            holder.deactivate(host);
            return false;
        }

        final int top = Math.max(0, Math.min(hostH - hitSize, centerY - (hitSize / 2)));
        final boolean liked = isVideoLiked(matched);

        holder.bind(host, matched, liked, left, top, left + hitSize, top + hitSize, iconSize, density);
        return true;
    }

    private static void refreshAllTrackedRows() {
        // Refresh classic XML playlist rows.
        if (!trackedClassicRows.isEmpty()) {
            List<View> rows = new ArrayList<>(trackedClassicRows.keySet());
            for (View row : rows) {
                ClassicRowHolder holder = trackedClassicRows.get(row);
                if (holder == null) {
                    continue;
                }
                if (!row.isAttachedToWindow()) {
                    continue;
                }
                updateClassicRowButton(row, holder, false);
            }
        }

        // Refresh Litho ComponentHost playlist rows.
        if (!trackedHosts.isEmpty()) {
            List<ComponentHost> hosts = new ArrayList<>(trackedHosts.keySet());
            for (ComponentHost host : hosts) {
                RowHolder holder = trackedHosts.get(host);
                if (holder == null) {
                    continue;
                }
                if (!host.isAttachedToWindow()) {
                    holder.deactivate(host);
                    continue;
                }
                if (holder.active && holder.boundTrack != null) {
                    if (isEligibleLithoPlaylistRowContainer(host)) {
                        final boolean liked = isVideoLiked(holder.boundTrack);
                        holder.updateLikedState(liked, false);
                    } else {
                        holder.deactivate(host);
                    }
                } else if (isEligibleLithoPlaylistRowContainer(host) && isRowSizedCandidate(host)) {
                    bindRowHost(host, holder);
                }
            }
        }
    }

    private static void scheduleVisibleRowRefresh() {
        MAIN_HANDLER.post(() -> {
            if (!refreshScheduled) {
                refreshScheduled = true;
                MAIN_HANDLER.postDelayed(REFRESH_VISIBLE_ROWS_RUNNABLE, REFRESH_DEBOUNCE_MS);
            }
        });
    }

    private static boolean isRowSizedCandidate(ComponentHost host) {
        final int w = host.getWidth();
        final int h = host.getHeight();
        if (w <= 0 || h <= 0) {
            return false;
        }
        final float density = host.getResources().getDisplayMetrics().density;
        final int screenW = host.getResources().getDisplayMetrics().widthPixels;
        final int minH = Math.round(MIN_ROW_HEIGHT_DP * density);
        final int maxH = Math.round(MAX_ROW_HEIGHT_DP * density);
        final int minW = Math.round(screenW * MIN_ROW_WIDTH_RATIO);
        return w >= minW && h >= minH && h <= maxH;
    }

    private static boolean isEligibleLithoPlaylistRowContainer(ComponentHost host) {
        ensureViewIds(host.getContext());
        ViewParent parent = host.getParent();
        boolean insideVerticalList = false;
        boolean hasPlaylistHeader = false;
        int depth = 0;

        while (parent instanceof View parentView && depth < MAX_PARENT_WALK) {
            if (parentView instanceof ComponentHost parentHost && isRowSizedCandidate(parentHost)) {
                return false;
            }

            final int id = parentView.getId();
            if (isDisallowedAncestorId(parentView, id)) {
                return false;
            }

            String className = parentView.getClass().getName();
            if (className.contains("RecyclerView")) {
                if (parentView.canScrollHorizontally(1) || parentView.canScrollHorizontally(-1)) {
                    return false;
                }
                insideVerticalList = true;
            }

            if (!hasPlaylistHeader && parentView instanceof ViewGroup vg
                    && idPlaylistDetailPageHeader != 0
                    && vg.findViewById(idPlaylistDetailPageHeader) != null) {
                hasPlaylistHeader = true;
            }

            parent = parentView.getParent();
            depth++;
        }

        return insideVerticalList && (activePageIsPlaylist || hasPlaylistHeader);
    }

    private static boolean hasAncestorOrDescendantHolder(ComponentHost host) {
        ViewParent p = host.getParent();
        int depth = 0;
        while (p instanceof View pv && depth < 4) {
            if (pv instanceof ComponentHost ch) {
                RowHolder h = getHolder(ch);
                if (h != null && h.active) {
                    return true;
                }
            }
            p = pv.getParent();
            depth++;
        }
        return hasActiveDescendantHolder(host, 0);
    }

    private static boolean hasActiveDescendantHolder(ViewGroup group, int depth) {
        if (depth > 3) {
            return false;
        }
        final int count = group.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = group.getChildAt(i);
            if (child instanceof ComponentHost ch) {
                RowHolder h = getHolder(ch);
                if (h != null && h.active) {
                    return true;
                }
            }
            if (child instanceof ViewGroup vg && hasActiveDescendantHolder(vg, depth + 1)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> collectRowTexts(ComponentHost host) {
        List<String> out = new ArrayList<>(6);
        collectViewTextsRecursive(host, 0, out);
        if (out.isEmpty()) {
            CharSequence cd = host.getContentDescription();
            if (cd != null && cd.length() > 0) {
                out.add(cd.toString());
            }
        }
        return out;
    }

    private static void collectViewTextsRecursive(View view, int depth, List<String> out) {
        if (depth > MAX_ROW_TEXT_DEPTH || out.size() >= 12) {
            return;
        }
        if (view instanceof ComponentHost ch) {
            TextContent tc = ch.getTextContent();
            if (tc != null) {
                List<CharSequence> items = tc.getTextItems();
                if (items != null) {
                    for (CharSequence cs : items) {
                        if (cs != null) {
                            String s = cs.toString().trim();
                            if (!s.isEmpty()) {
                                out.add(s);
                            }
                        }
                    }
                }
            }
        } else if (view instanceof TextView tv) {
            CharSequence text = tv.getText();
            if (text != null) {
                String s = text.toString().trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }

        if (view instanceof ViewGroup vg) {
            final int count = vg.getChildCount();
            for (int i = 0; i < count; i++) {
                View child = vg.getChildAt(i);
                if (child != null && child.getVisibility() == View.VISIBLE) {
                    collectViewTextsRecursive(child, depth + 1, out);
                }
            }
        }
    }

    @Nullable
    private static Rect findTrailingMenuRect(
            ComponentHost rowHost,
            int rowW,
            int rowH,
            boolean isRtl,
            float density
    ) {
        final int minSize = Math.round(MIN_MENU_BUTTON_SIZE_DP * density);
        final int maxSize = Math.round(MAX_MENU_BUTTON_SIZE_DP * density);
        final int edgeTolerance = Math.round(14f * density);
        return searchMenuChild(rowHost, 0, 0, rowW, rowH, isRtl, minSize, maxSize, edgeTolerance, 0);
    }

    @Nullable
    private static Rect searchMenuChild(
            ViewGroup parent,
            int offsetX,
            int offsetY,
            int rowW,
            int rowH,
            boolean isRtl,
            int minSize,
            int maxSize,
            int edgeTolerance,
            int depth
    ) {
        if (depth > 4) {
            return null;
        }
        Rect best = null;
        final int count = parent.getChildCount();
        for (int i = 0; i < count; i++) {
            View child = parent.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE) {
                continue;
            }
            final int w = child.getWidth();
            final int h = child.getHeight();
            if (w <= 0 || h <= 0) {
                continue;
            }
            final int relL = offsetX + child.getLeft();
            final int relT = offsetY + child.getTop();
            final int relR = relL + w;
            final int relB = relT + h;

            final boolean atTrailingEdge = isRtl
                    ? (relL <= edgeTolerance)
                    : (relR >= rowW - edgeTolerance);

            if (atTrailingEdge && w >= minSize && w <= maxSize && h >= minSize && h <= maxSize) {
                CharSequence cd = child.getContentDescription();
                String cdLower = (cd != null) ? cd.toString().toLowerCase(Locale.US) : "";
                final boolean looksLikeMenu = cdLower.contains("action") || cdLower.contains("menu")
                        || cdLower.contains("more") || cdLower.contains("option")
                        || child.isClickable() || child instanceof ImageView;
                if (looksLikeMenu) {
                    best = new Rect(relL, relT, relR, relB);
                    if (!cdLower.isEmpty()) {
                        return best;
                    }
                }
            }

            if (child instanceof ViewGroup vg) {
                Rect nested = searchMenuChild(
                        vg, relL, relT, rowW, rowH, isRtl, minSize, maxSize, edgeTolerance, depth + 1
                );
                if (nested != null) {
                    return nested;
                }
            }
        }
        return best;
    }

    @Nullable
    private static TrackEntry matchTrackForRow(List<String> rowTexts) {
        String primaryTitle = null;
        StringBuilder subtitleBuilder = new StringBuilder();

        for (String raw : rowTexts) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String lower = trimmed.toLowerCase(Locale.US);
            if (isNonTitleUiString(trimmed, lower)) {
                continue;
            }
            if (primaryTitle == null) {
                primaryTitle = trimmed;
            } else {
                if (subtitleBuilder.length() > 0) {
                    subtitleBuilder.append(' ');
                }
                subtitleBuilder.append(trimmed);
            }
        }

        if (primaryTitle == null) {
            return null;
        }
        String normTitle = normalizeForMatch(primaryTitle);
        if (normTitle.isEmpty()) {
            return null;
        }
        String normSubtitle = normalizeForMatch(subtitleBuilder.toString());

        synchronized (CATALOG_LOCK) {
            List<TrackEntry> candidates = tracksByNormTitle.get(normTitle);
            if (candidates == null || candidates.isEmpty()) {
                return null;
            }
            if (candidates.size() == 1) {
                TrackEntry single = candidates.get(0);
                if (!activePlaylistId.isEmpty() && !single.playlistId.isEmpty()
                        && !single.playlistId.equals(activePlaylistId)) {
                    return null;
                }
                return single;
            }

            TrackEntry best = null;
            int bestScore = -1;
            for (TrackEntry candidate : candidates) {
                int score = 0;
                if (!activePlaylistId.isEmpty() && activePlaylistId.equals(candidate.playlistId)) {
                    score += 100;
                }
                if (!normSubtitle.isEmpty() && !candidate.normSubtitle.isEmpty()) {
                    if (normSubtitle.equals(candidate.normSubtitle)) {
                        score += 50;
                    } else if (normSubtitle.contains(candidate.normSubtitle)
                            || candidate.normSubtitle.contains(normSubtitle)) {
                        score += 25;
                    }
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = candidate;
                }
            }
            return best;
        }
    }

    private static boolean isVideoLiked(TrackEntry track) {
        Integer state = likeStateByVideoId.get(track.videoId);
        if (state != null) {
            return state == STATE_LIKED;
        }
        return activePlaylistIsLikedMusic || isLikedMusicPlaylistId(track.playlistId);
    }

    private static void putLikeState(String videoId, int state) {
        if (likeStateByVideoId.size() > MAX_LIKE_STATE_CACHE_SIZE) {
            likeStateByVideoId.clear();
        }
        likeStateByVideoId.put(videoId, state);
    }

    private static void onClassicLikeButtonTapped(View buttonView, ClassicRowHolder holder) {
        TrackEntry track = holder.boundTrack;
        if (track == null) {
            return;
        }

        final boolean targetLiked = !isVideoLiked(track);
        putLikeState(track.videoId, targetLiked ? STATE_LIKED : STATE_UNLIKED);

        buttonView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        holder.updateLikedState(targetLiked, true);
        scheduleVisibleRowRefresh();

        if (!dispatchLikeCommand(track, targetLiked)) {
            putLikeState(track.videoId, targetLiked ? STATE_UNLIKED : STATE_LIKED);
            holder.updateLikedState(!targetLiked, false);
        }
    }

    private static void onLithoLikeButtonTapped(ComponentHost host, RowHolder holder) {
        TrackEntry track = holder.boundTrack;
        if (track == null) {
            return;
        }

        final boolean targetLiked = !isVideoLiked(track);
        putLikeState(track.videoId, targetLiked ? STATE_LIKED : STATE_UNLIKED);

        host.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        holder.updateLikedState(targetLiked, true);
        scheduleVisibleRowRefresh();

        if (!dispatchLikeCommand(track, targetLiked)) {
            putLikeState(track.videoId, targetLiked ? STATE_UNLIKED : STATE_LIKED);
            holder.updateLikedState(!targetLiked, false);
        }
    }

    @Nullable
    private static RowHolder getHolder(ComponentHost host) {
        Object tag = host.getTag(TAG_ROW_HOLDER);
        return (tag instanceof RowHolder rh) ? rh : null;
    }

    private static void detachIfAttached(ComponentHost host) {
        RowHolder holder = getHolder(host);
        if (holder != null) {
            detachHolder(host, holder);
        }
    }

    private static void detachHolder(ComponentHost host, RowHolder holder) {
        holder.deactivate(host);
        host.setTag(TAG_ROW_HOLDER, null);
        trackedHosts.remove(host);
    }

    // =========================================================================
    // String & Protobuf Utilities
    // =========================================================================

    private static void collectShortUtf8Strings(
            byte[] data,
            int offset,
            int length,
            int depth,
            List<String> out,
            int limit
    ) {
        if (depth > 14 || length <= 0 || out.size() >= limit) {
            return;
        }
        ProtoReader reader = new ProtoReader(data, offset, length);
        int tag;
        while ((tag = reader.readTag()) != 0 && out.size() < limit) {
            final int wireType = tag & 7;
            if (wireType == WIRETYPE_LENGTH_DELIMITED) {
                int subLen = reader.readLength();
                if (subLen < 0) {
                    return;
                }
                int subOffset = reader.pos;
                reader.pos += subLen;
                if (subLen == 0) {
                    continue;
                }
                final boolean looksLikeText = isLikelyUtf8Text(data, subOffset, subLen);
                final boolean nestedProto = subLen >= 2
                        && (!looksLikeText || isValidProtobufSlice(data, subOffset, subLen, true));
                if (nestedProto) {
                    collectShortUtf8Strings(data, subOffset, subLen, depth + 1, out, limit);
                } else if (looksLikeText && subLen <= 120) {
                    out.add(new String(data, subOffset, subLen, StandardCharsets.UTF_8));
                }
            } else if (!reader.skipField(wireType)) {
                return;
            }
        }
    }

    static boolean isValidProtobufSlice(
            byte[] data,
            int offset,
            int length,
            boolean requireControlOrMultiField
    ) {
        if (length < 2) {
            return false;
        }
        ProtoReader reader = new ProtoReader(data, offset, length);
        int fieldCount = 0;
        boolean hasLengthDelimited = false;

        int tag;
        while ((tag = reader.readTag()) != 0) {
            final int wireType = tag & 7;
            fieldCount++;
            if (wireType == WIRETYPE_LENGTH_DELIMITED) {
                int subLen = reader.readLength();
                if (subLen < 0) {
                    return false;
                }
                reader.pos += subLen;
                hasLengthDelimited = true;
            } else if (!reader.skipField(wireType)) {
                return false;
            }
        }

        if (reader.malformed || reader.pos != reader.end || fieldCount == 0) {
            return false;
        }

        if (!requireControlOrMultiField) {
            return true;
        }
        if (!hasLengthDelimited) {
            return false;
        }
        if (fieldCount >= 2) {
            return true;
        }
        final int end = offset + length;
        for (int i = offset; i < end; i++) {
            if ((data[i] & 0xFF) < 0x20) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsBytes(byte[] haystack, byte[] needle) {
        return containsBytesSlice(haystack, 0, haystack.length, needle);
    }

    private static boolean containsBytesSlice(byte[] haystack, int offset, int length, byte[] needle) {
        final int nLen = needle.length;
        final int max = offset + length - nLen;
        if (nLen == 0 || max < offset) {
            return false;
        }
        final byte first = needle[0];
        for (int i = offset; i <= max; i++) {
            if (haystack[i] != first) {
                continue;
            }
            int j = 1;
            while (j < nLen && haystack[i + j] == needle[j]) {
                j++;
            }
            if (j == nLen) {
                return true;
            }
        }
        return false;
    }

    static boolean isLikelyUtf8Text(byte[] data, int offset, int length) {
        if (length <= 0) {
            return false;
        }
        final int end = offset + length;
        int i = offset;
        while (i < end) {
            final int b = data[i] & 0xFF;
            if (b < 0x80) {
                if ((b < 0x20 && b != '\t' && b != '\n' && b != '\r') || b == 0x7F) {
                    return false;
                }
                i++;
            } else if (b >= 0xC2 && b <= 0xDF) {
                if (i + 1 >= end || (data[i + 1] & 0xC0) != 0x80) {
                    return false;
                }
                i += 2;
            } else if (b >= 0xE0 && b <= 0xEF) {
                if (i + 2 >= end) {
                    return false;
                }
                final int b1 = data[i + 1] & 0xFF;
                final int b2 = data[i + 2] & 0xFF;
                if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80) {
                    return false;
                }
                if (b == 0xE0 && b1 < 0xA0) {
                    return false;
                }
                if (b == 0xED && b1 >= 0xA0) {
                    return false;
                }
                i += 3;
            } else if (b >= 0xF0 && b <= 0xF4) {
                if (i + 3 >= end) {
                    return false;
                }
                final int b1 = data[i + 1] & 0xFF;
                final int b2 = data[i + 2] & 0xFF;
                final int b3 = data[i + 3] & 0xFF;
                if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80) {
                    return false;
                }
                if (b == 0xF0 && b1 < 0x90) {
                    return false;
                }
                if (b == 0xF4 && b1 >= 0x90) {
                    return false;
                }
                i += 4;
            } else {
                return false;
            }
        }
        return true;
    }

    /**
     * Zero-dependency protobuf wire-format reader operating directly on a byte slice.
     */
    private static final class ProtoReader {
        final byte[] data;
        int pos;
        final int end;
        boolean malformed;

        ProtoReader(byte[] data, int offset, int length) {
            this.data = data;
            this.pos = Math.max(0, offset);
            this.end = Math.min(data.length, this.pos + Math.max(0, length));
        }

        int readTag() {
            if (malformed || pos >= end) {
                return 0;
            }
            long raw = readVarint64();
            if (malformed || raw <= 0L || raw > 0xFFFFFFFFL) {
                malformed = true;
                return 0;
            }
            int tag = (int) raw;
            int fieldNumber = tag >>> 3;
            int wireType = tag & 7;
            if (fieldNumber < 1 || fieldNumber > MAX_PROTO_FIELD_NUMBER) {
                malformed = true;
                return 0;
            }
            if (wireType != WIRETYPE_VARINT
                    && wireType != WIRETYPE_FIXED64
                    && wireType != WIRETYPE_LENGTH_DELIMITED
                    && wireType != WIRETYPE_FIXED32) {
                malformed = true;
                return 0;
            }
            return tag;
        }

        long readVarint64() {
            long result = 0L;
            int shift = 0;
            while (shift < 64) {
                if (pos >= end) {
                    malformed = true;
                    return 0L;
                }
                int b = data[pos++] & 0xFF;
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return result;
                }
                shift += 7;
            }
            malformed = true;
            return 0L;
        }

        int readLength() {
            long len = readVarint64();
            if (malformed || len < 0L || len > (end - pos)) {
                malformed = true;
                return -1;
            }
            return (int) len;
        }

        @Nullable
        byte[] readBytes() {
            int len = readLength();
            if (len < 0) {
                return null;
            }
            byte[] out = new byte[len];
            System.arraycopy(data, pos, out, 0, len);
            pos += len;
            return out;
        }

        @Nullable
        String readString() {
            int len = readLength();
            if (len < 0) {
                return null;
            }
            String out = new String(data, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return out;
        }

        boolean skipField(int wireType) {
            if (malformed) {
                return false;
            }
            switch (wireType) {
                case WIRETYPE_VARINT -> {
                    readVarint64();
                    return !malformed;
                }
                case WIRETYPE_FIXED64 -> {
                    if (end - pos < 8) {
                        malformed = true;
                        return false;
                    }
                    pos += 8;
                    return true;
                }
                case WIRETYPE_LENGTH_DELIMITED -> {
                    int len = readLength();
                    if (len < 0) {
                        return false;
                    }
                    pos += len;
                    return true;
                }
                case WIRETYPE_FIXED32 -> {
                    if (end - pos < 4) {
                        malformed = true;
                        return false;
                    }
                    pos += 4;
                    return true;
                }
                default -> {
                    malformed = true;
                    return false;
                }
            }
        }
    }

    private static boolean isValidVideoId(String value) {
        return value.length() == 11 && VIDEO_ID_PATTERN.matcher(value).matches();
    }

    private static boolean isPlaylistOrAlbumBrowseId(String browseId) {
        return browseId.startsWith("VL")
                || browseId.startsWith("PL")
                || browseId.startsWith("OLAK")
                || browseId.startsWith("RDCLAK")
                || browseId.startsWith("MPRE")
                || "FEmusic_liked_videos".equals(browseId)
                || "LM".equals(browseId);
    }

    private static boolean isNonPlaylistTabBrowseId(String browseId) {
        return "FEmusic_home".equals(browseId)
                || "FEmusic_explore".equals(browseId)
                || "FEmusic_library_landing".equals(browseId)
                || "FEmusic_samples".equals(browseId)
                || "FEmusic_history".equals(browseId)
                || browseId.startsWith("UC")
                || browseId.startsWith("MPAD");
    }

    private static boolean isRadioMixPlaylistId(@Nullable String playlistId) {
        return playlistId != null && (playlistId.startsWith("RDAMVM") || playlistId.startsWith("RDEM"));
    }

    private static boolean isLikelyPlaylistId(String value) {
        if (value.length() < 2 || value.length() > 64) {
            return false;
        }
        return "LM".equals(value) || "VLLM".equals(value)
                || value.startsWith("VLPL") || value.startsWith("VLOLAK") || value.startsWith("VLRDCLAK")
                || value.startsWith("PL") || value.startsWith("OLAK") || value.startsWith("RDCLAK");
    }

    private static boolean isLikedMusicPlaylistId(@Nullable String playlistId) {
        return "LM".equals(playlistId) || "VLLM".equals(playlistId)
                || "FEmusic_liked_videos".equals(playlistId) || "LL".equals(playlistId);
    }

    private static String normalizePlaylistId(String id) {
        if (id.startsWith("VL") && id.length() > 2) {
            return id.substring(2);
        }
        if ("FEmusic_liked_videos".equals(id)) {
            return "LM";
        }
        return id;
    }

    private static String normalizeForMatch(String input) {
        return NON_ALNUM_PATTERN.matcher(input.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static boolean isNonTitleUiString(String raw, String lower) {
        if (raw.length() == 1 && !Character.isLetterOrDigit(raw.charAt(0))) {
            return true;
        }
        if (DURATION_PATTERN.matcher(raw).matches()) {
            return true;
        }
        if (raw.startsWith("http://") || raw.startsWith("https://") || raw.contains(".e|")
                || raw.endsWith(".eml") || raw.startsWith("music_") || raw.contains("ytimg.com")) {
            return true;
        }
        return lower.equals("e") || lower.equals("explicit") || lower.equals("song")
                || lower.equals("video") || lower.equals("more actions") || lower.equals("action menu")
                || lower.equals("menu") || lower.equals("play") || lower.equals("shuffle")
                || lower.equals("download") || lower.equals("downloaded") || lower.equals("share");
    }

    // =========================================================================
    // Data Models, Classic Native ImageView Holder & Litho Overlay Holder
    // =========================================================================

    private static final class ElementTrackScan {
        @Nullable
        String videoId;
        @Nullable
        String thumbnailVideoId;
        @Nullable
        String playlistId;
        @Nullable
        String playlistSetVideoId;
        @Nullable
        String watchParams;
        @Nullable
        String likeParams;
        @Nullable
        String removeLikeParams;
        @Nullable
        byte[] likeCommandBytes;
        @Nullable
        byte[] unlikeCommandBytes;
        int inlineLikeState = STATE_UNKNOWN;
        final List<String> displayStrings = new ArrayList<>(12);
    }

    private static final class TrackEntry {
        final String videoId;
        final String playlistId;
        final String title;
        final String normTitle;
        final String normSubtitle;
        @Nullable
        final String likeParams;
        @Nullable
        final String removeLikeParams;
        @Nullable
        final byte[] likeCommandBytes;
        @Nullable
        final byte[] unlikeCommandBytes;
        final boolean hasPlaylistContext;

        TrackEntry(
                String videoId,
                String playlistId,
                String title,
                String normTitle,
                String normSubtitle,
                @Nullable String likeParams,
                @Nullable String removeLikeParams,
                @Nullable byte[] likeCommandBytes,
                @Nullable byte[] unlikeCommandBytes,
                boolean hasPlaylistContext
        ) {
            this.videoId = videoId;
            this.playlistId = playlistId;
            this.title = title;
            this.normTitle = normTitle;
            this.normSubtitle = normSubtitle;
            this.likeParams = likeParams;
            this.removeLikeParams = removeLikeParams;
            this.likeCommandBytes = likeCommandBytes;
            this.unlikeCommandBytes = unlikeCommandBytes;
            this.hasPlaylistContext = hasPlaylistContext;
        }
    }

    /**
     * Native ImageView controller attached via View tag to a classic two_column_item_content row.
     */
    private static final class ClassicRowHolder {
        final View rootView;
        @Nullable
        TrackEntry boundTrack;
        @Nullable
        String lastRenderedVideoId;
        @Nullable
        ImageView buttonView;
        @Nullable
        LikeButtonDrawable drawable;
        @Nullable
        View trackedAvatarsView;
        @Nullable
        View trackedDetailsView;
        boolean savedOriginalRules;
        int originalAvatarsStartOf;
        int originalAvatarsLeftOf;
        int originalDetailsStartOf;
        int originalDetailsLeftOf;
        boolean adjustedDetailsRule;

        ClassicRowHolder(View rootView) {
            this.rootView = rootView;
        }

        void showAndBind(
                RelativeLayout contentLayout,
                View menuContainer,
                @Nullable View detailsContainer,
                @Nullable View contributorAvatars,
                TrackEntry track,
                boolean liked,
                boolean animate
        ) {
            Context ctx = contentLayout.getContext();
            final float density = ctx.getResources().getDisplayMetrics().density;
            final int hitSize = Math.round(BUTTON_HIT_SIZE_DP * density);
            final int iconSize = Math.round(BUTTON_ICON_SIZE_DP * density);

            if (buttonView == null) {
                View existing = contentLayout.findViewById(LIKE_BUTTON_VIEW_ID);
                if (existing instanceof ImageView iv) {
                    buttonView = iv;
                    if (iv.getDrawable() instanceof LikeButtonDrawable existingDrawable) {
                        drawable = existingDrawable;
                    }
                }
            }

            if (buttonView == null) {
                ImageView iv = new ImageView(ctx);
                iv.setId(LIKE_BUTTON_VIEW_ID);
                iv.setScaleType(ImageView.ScaleType.FIT_XY);
                iv.setClickable(true);
                iv.setFocusable(true);
                iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);

                TypedValue ripple = new TypedValue();
                if (ctx.getTheme().resolveAttribute(
                        android.R.attr.selectableItemBackgroundBorderless, ripple, true
                ) && ripple.resourceId != 0) {
                    iv.setBackgroundResource(ripple.resourceId);
                }

                LikeButtonDrawable d = new LikeButtonDrawable(density, iconSize);
                iv.setImageDrawable(d);
                iv.setOnClickListener(v -> onClassicLikeButtonTapped(v, this));

                RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(hitSize, hitSize);
                lp.addRule(RelativeLayout.CENTER_VERTICAL);
                if (menuContainer.getId() != View.NO_ID) {
                    lp.addRule(RelativeLayout.START_OF, menuContainer.getId());
                } else {
                    lp.addRule(RelativeLayout.ALIGN_PARENT_END);
                    lp.setMarginEnd(Math.round(DEFAULT_MENU_RESERVE_DP * density));
                }

                contentLayout.addView(iv, lp);
                buttonView = iv;
                drawable = d;
            } else if (drawable == null) {
                drawable = new LikeButtonDrawable(density, iconSize);
                buttonView.setImageDrawable(drawable);
            }

            if (!savedOriginalRules) {
                trackedAvatarsView = contributorAvatars;
                trackedDetailsView = detailsContainer;
                if (contributorAvatars != null
                        && contributorAvatars.getLayoutParams() instanceof RelativeLayout.LayoutParams avLp) {
                    originalAvatarsStartOf = avLp.getRule(RelativeLayout.START_OF);
                    originalAvatarsLeftOf = avLp.getRule(RelativeLayout.LEFT_OF);
                }
                if (detailsContainer != null
                        && detailsContainer.getLayoutParams() instanceof RelativeLayout.LayoutParams detLp) {
                    originalDetailsStartOf = detLp.getRule(RelativeLayout.START_OF);
                    originalDetailsLeftOf = detLp.getRule(RelativeLayout.LEFT_OF);
                }
                savedOriginalRules = true;
            }

            // Shift contributor_avatars_container (and details_container if anchored directly to
            // menuContainer) left of our like button so titles ellipsize cleanly without overlap.
            if (contributorAvatars != null
                    && contributorAvatars.getLayoutParams() instanceof RelativeLayout.LayoutParams avLp) {
                if (avLp.getRule(RelativeLayout.START_OF) != LIKE_BUTTON_VIEW_ID
                        || avLp.getRule(RelativeLayout.LEFT_OF) != 0) {
                    avLp.removeRule(RelativeLayout.LEFT_OF);
                    avLp.addRule(RelativeLayout.START_OF, LIKE_BUTTON_VIEW_ID);
                    contributorAvatars.setLayoutParams(avLp);
                }
            }
            if (detailsContainer != null
                    && detailsContainer.getLayoutParams() instanceof RelativeLayout.LayoutParams detLp) {
                final int curStartOf = detLp.getRule(RelativeLayout.START_OF);
                final int curLeftOf = detLp.getRule(RelativeLayout.LEFT_OF);
                final boolean anchoredToAvatars = contributorAvatars != null
                        && contributorAvatars.getId() != View.NO_ID
                        && (curStartOf == contributorAvatars.getId() || curLeftOf == contributorAvatars.getId());
                if (!anchoredToAvatars && curStartOf != LIKE_BUTTON_VIEW_ID) {
                    detLp.removeRule(RelativeLayout.LEFT_OF);
                    detLp.addRule(RelativeLayout.START_OF, LIKE_BUTTON_VIEW_ID);
                    detailsContainer.setLayoutParams(detLp);
                    adjustedDetailsRule = true;
                }
            }

            if (buttonView.getVisibility() != View.VISIBLE) {
                buttonView.setVisibility(View.VISIBLE);
            }
            buttonView.setContentDescription(liked ? "Unlike" : "Like");

            final boolean trackChanged = !track.videoId.equals(lastRenderedVideoId);
            lastRenderedVideoId = track.videoId;
            if (trackChanged) {
                drawable.setLikedImmediate(liked);
            } else {
                drawable.setLiked(liked, animate);
            }
        }

        void updateLikedState(boolean liked, boolean animate) {
            if (drawable != null && buttonView != null && buttonView.getVisibility() == View.VISIBLE) {
                buttonView.setContentDescription(liked ? "Unlike" : "Like");
                drawable.setLiked(liked, animate);
            }
        }

        void hideButton() {
            lastRenderedVideoId = null;
            if (drawable != null) {
                drawable.cancelAnimation();
            }
            if (buttonView != null && buttonView.getVisibility() != View.GONE) {
                buttonView.setVisibility(View.GONE);
            }
            if (savedOriginalRules) {
                if (trackedAvatarsView != null
                        && trackedAvatarsView.getLayoutParams() instanceof RelativeLayout.LayoutParams avLp) {
                    if (avLp.getRule(RelativeLayout.START_OF) == LIKE_BUTTON_VIEW_ID) {
                        if (originalAvatarsStartOf != 0) {
                            avLp.addRule(RelativeLayout.START_OF, originalAvatarsStartOf);
                        } else {
                            avLp.removeRule(RelativeLayout.START_OF);
                        }
                        if (originalAvatarsLeftOf != 0) {
                            avLp.addRule(RelativeLayout.LEFT_OF, originalAvatarsLeftOf);
                        }
                        trackedAvatarsView.setLayoutParams(avLp);
                    }
                }
                if (adjustedDetailsRule && trackedDetailsView != null
                        && trackedDetailsView.getLayoutParams() instanceof RelativeLayout.LayoutParams detLp) {
                    if (detLp.getRule(RelativeLayout.START_OF) == LIKE_BUTTON_VIEW_ID) {
                        if (originalDetailsStartOf != 0) {
                            detLp.addRule(RelativeLayout.START_OF, originalDetailsStartOf);
                        } else {
                            detLp.removeRule(RelativeLayout.START_OF);
                        }
                        if (originalDetailsLeftOf != 0) {
                            detLp.addRule(RelativeLayout.LEFT_OF, originalDetailsLeftOf);
                        }
                        trackedDetailsView.setLayoutParams(detLp);
                    }
                    adjustedDetailsRule = false;
                }
            }
        }
    }

    /**
     * Per-row overlay controller attached via View tag to a Litho playlist song's ComponentHost.
     */
    private static final class RowHolder {
        final int touchSlop;
        @Nullable
        LikeButtonDrawable drawable;
        @Nullable
        TrackEntry boundTrack;
        boolean active;
        boolean deferredRetryPosted;

        private final Rect hitRect = new Rect();
        private boolean trackingPress;
        private float downX;
        private float downY;

        RowHolder(ComponentHost host) {
            Context ctx = host.getContext();
            this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
            host.setTag(TAG_ROW_HOLDER, this);
        }

        void bind(
                ComponentHost host,
                TrackEntry track,
                boolean liked,
                int left,
                int top,
                int right,
                int bottom,
                int iconSize,
                float density
        ) {
            final boolean trackChanged = boundTrack == null || !boundTrack.videoId.equals(track.videoId);
            boundTrack = track;
            hitRect.set(left, top, right, bottom);

            if (drawable == null) {
                drawable = new LikeButtonDrawable(density, iconSize);
            }
            if (!active) {
                host.getOverlay().add(drawable);
                active = true;
            }

            drawable.setBounds(left, top, right, bottom);
            if (trackChanged) {
                drawable.setLikedImmediate(liked);
                trackingPress = false;
                drawable.setPressed(false);
            } else {
                drawable.setLiked(liked, false);
            }
        }

        void updateLikedState(boolean liked, boolean animate) {
            if (drawable != null && active) {
                drawable.setLiked(liked, animate);
            }
        }

        void deactivate(ComponentHost host) {
            trackingPress = false;
            boundTrack = null;
            if (active && drawable != null) {
                drawable.cancelAnimation();
                drawable.setPressed(false);
                host.getOverlay().remove(drawable);
            }
            active = false;
        }

        boolean handleTouchEvent(ComponentHost host, MotionEvent event) {
            final float x = event.getX();
            final float y = event.getY();
            final int action = event.getActionMasked();

            switch (action) {
                case MotionEvent.ACTION_DOWN -> {
                    if (!hitRect.contains(Math.round(x), Math.round(y))) {
                        trackingPress = false;
                        return false;
                    }
                    trackingPress = true;
                    downX = x;
                    downY = y;
                    if (drawable != null) {
                        drawable.setPressed(true);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    if (!trackingPress) {
                        return false;
                    }
                    final float dx = Math.abs(x - downX);
                    final float dy = Math.abs(y - downY);
                    if (dx > touchSlop || dy > touchSlop
                            || !hitRect.contains(Math.round(x), Math.round(y))) {
                        trackingPress = false;
                        if (drawable != null) {
                            drawable.setPressed(false);
                        }
                        return false;
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP -> {
                    if (!trackingPress) {
                        return false;
                    }
                    trackingPress = false;
                    if (drawable != null) {
                        drawable.setPressed(false);
                    }
                    if (hitRect.contains(Math.round(x), Math.round(y))) {
                        onLithoLikeButtonTapped(host, this);
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL -> {
                    if (trackingPress) {
                        trackingPress = false;
                        if (drawable != null) {
                            drawable.setPressed(false);
                        }
                    }
                    return false;
                }
                default -> {
                    return trackingPress;
                }
            }
        }
    }

    /**
     * Lightweight Material thumbs-up Drawable shared by classic ImageView buttons and Litho overlays.
     */
    private static final class LikeButtonDrawable extends Drawable {

        private static final int COLOR_LIKED = 0xFFFFFFFF;
        private static final int COLOR_UNLIKED = 0xBFFFFFFF;
        private static final int COLOR_RIPPLE = 0x2EFFFFFF;

        private final int iconSize;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ripplePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path thumbPath = new Path();
        private final Path cuffPath = new Path();
        private final Path scaledThumbPath = new Path();
        private final Path scaledCuffPath = new Path();
        private final Matrix pathMatrix = new Matrix();

        private boolean liked;
        private boolean pressed;
        private int alpha = 255;
        private float animScale = 1f;
        private float animRotationDeg = 0f;
        @Nullable
        private ValueAnimator animator;

        LikeButtonDrawable(float density, int iconSize) {
            this.iconSize = iconSize;

            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(COLOR_LIKED);

            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(1.55f * density);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setColor(COLOR_UNLIKED);

            ripplePaint.setStyle(Paint.Style.FILL);
            ripplePaint.setColor(COLOR_RIPPLE);

            buildMaterialThumbPaths();
        }

        private void buildMaterialThumbPaths() {
            cuffPath.reset();
            cuffPath.addRoundRect(2.2f, 10.2f, 5.8f, 20.6f, 0.9f, 0.9f, Path.Direction.CW);

            thumbPath.reset();
            thumbPath.moveTo(8.2f, 10.0f);
            thumbPath.lineTo(13.2f, 3.6f);
            thumbPath.cubicTo(13.8f, 2.9f, 14.9f, 2.8f, 15.5f, 3.4f);
            thumbPath.cubicTo(16.0f, 3.9f, 16.1f, 4.7f, 15.8f, 5.4f);
            thumbPath.lineTo(14.7f, 9.2f);
            thumbPath.lineTo(19.6f, 9.2f);
            thumbPath.cubicTo(20.9f, 9.2f, 21.8f, 10.3f, 21.5f, 11.6f);
            thumbPath.lineTo(20.0f, 18.6f);
            thumbPath.cubicTo(19.7f, 19.8f, 18.7f, 20.6f, 17.5f, 20.6f);
            thumbPath.lineTo(9.2f, 20.6f);
            thumbPath.cubicTo(8.6f, 20.6f, 8.2f, 20.1f, 8.2f, 19.5f);
            thumbPath.close();
        }

        void setLikedImmediate(boolean newLiked) {
            cancelAnimation();
            liked = newLiked;
            animScale = 1f;
            animRotationDeg = 0f;
            invalidateSelf();
        }

        void setLiked(boolean newLiked, boolean animate) {
            if (liked == newLiked && !animate) {
                return;
            }
            liked = newLiked;
            if (!animate) {
                cancelAnimation();
                animScale = 1f;
                animRotationDeg = 0f;
                invalidateSelf();
                return;
            }
            startBounceAnimation(newLiked);
        }

        void setPressed(boolean newPressed) {
            if (pressed != newPressed) {
                pressed = newPressed;
                invalidateSelf();
            }
        }

        void cancelAnimation() {
            if (animator != null) {
                animator.cancel();
                animator = null;
            }
        }

        private void startBounceAnimation(boolean liking) {
            cancelAnimation();
            ValueAnimator va = ValueAnimator.ofFloat(0f, 1f);
            va.setDuration(ANIMATION_DURATION_MS);
            va.setInterpolator(new DecelerateInterpolator());
            va.addUpdateListener(a -> {
                final float t = (float) a.getAnimatedValue();
                if (liking) {
                    if (t < 0.35f) {
                        final float p = t / 0.35f;
                        animScale = 1f - 0.16f * p;
                        animRotationDeg = -8f * p;
                    } else if (t < 0.72f) {
                        final float p = (t - 0.35f) / 0.37f;
                        animScale = 0.84f + 0.32f * p;
                        animRotationDeg = -8f + 10f * p;
                    } else {
                        final float p = (t - 0.72f) / 0.28f;
                        animScale = 1.16f - 0.16f * p;
                        animRotationDeg = 2f - 2f * p;
                    }
                } else {
                    final float wave = (float) Math.sin(t * Math.PI);
                    animScale = 1f - 0.14f * wave;
                    animRotationDeg = 0f;
                }
                invalidateSelf();
            });
            animator = va;
            va.start();
        }

        @Override
        protected void onBoundsChange(@NonNull Rect bounds) {
            super.onBoundsChange(bounds);
            final float scale = iconSize / 24f;
            final float dx = bounds.exactCenterX() - (iconSize * 0.5f);
            final float dy = bounds.exactCenterY() - (iconSize * 0.5f);
            pathMatrix.reset();
            pathMatrix.setScale(scale, scale);
            pathMatrix.postTranslate(dx, dy);
            thumbPath.transform(pathMatrix, scaledThumbPath);
            cuffPath.transform(pathMatrix, scaledCuffPath);
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect bounds = getBounds();
            if (bounds.isEmpty()) {
                return;
            }
            final float cx = bounds.exactCenterX();
            final float cy = bounds.exactCenterY();

            if (pressed) {
                final float radius = Math.min(bounds.width(), bounds.height()) * 0.45f;
                ripplePaint.setAlpha((Color.alpha(COLOR_RIPPLE) * alpha) / 255);
                canvas.drawCircle(cx, cy, radius, ripplePaint);
            }

            canvas.save();
            if (animScale != 1f || animRotationDeg != 0f) {
                canvas.scale(animScale, animScale, cx, cy);
                canvas.rotate(animRotationDeg, cx, cy);
            }

            if (liked) {
                fillPaint.setAlpha((Color.alpha(COLOR_LIKED) * alpha) / 255);
                canvas.drawPath(scaledCuffPath, fillPaint);
                canvas.drawPath(scaledThumbPath, fillPaint);
            } else {
                strokePaint.setAlpha((Color.alpha(COLOR_UNLIKED) * alpha) / 255);
                canvas.drawPath(scaledCuffPath, strokePaint);
                canvas.drawPath(scaledThumbPath, strokePaint);
            }
            canvas.restore();
        }

        @Override
        public void setAlpha(int alpha) {
            this.alpha = alpha;
            invalidateSelf();
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            fillPaint.setColorFilter(colorFilter);
            strokePaint.setColorFilter(colorFilter);
            invalidateSelf();
        }

        @Deprecated
        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
