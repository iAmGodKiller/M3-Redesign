package app.morphe.extension.music.patches.miniplayer;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.OvalShape;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Base64;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.view.animation.OvershootInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Runtime hook for the standalone "Playlist song like button" patch.
 *
 * Architecture:
 * 1. Observes YouTube Music's own Cronet InnerTube traffic (youtubei/v1/browse & youtubei/v1/like/*)
 *    with zero compile-time Cronet/Litho/RecyclerView dependencies to:
 *    - Capture live authenticated OAuth2/API headers from YouTube Music's own requests.
 *    - Parse playlist song entries (videoId, title, artist, like status, like/unlike params) from
 *      both protobuf wire format and JSON responses, including Liked Music and continuation pages.
 * 2. Renders a lightweight, pooled, frame-locked LikeButtonOverlayView inside the active playlist
 *    fragment's non-Litho host container (never mutating Litho ComponentHost children), placing a
 *    crisp Material thumbs-up button alongside each song row's 3-dot menu button.
 * 3. Toggles likes optimistically with spring animation + haptic feedback and commits via real
 *    authenticated InnerTube POST /youtubei/v1/like/like and /youtubei/v1/like/removelike requests.
 */
@SuppressWarnings({"unused", "deprecation"})
public final class PlaylistLikeButtonFilter {

    private static final String PREFS_NAME = "morphe_playlist_like_cache";
    private static final String PREF_LIKED_IDS = "liked_video_ids";
    private static final String PREF_UNLIKED_IDS = "unliked_video_ids";
    private static final String OVERLAY_TAG = "morphe_playlist_like_overlay";

    private static final int MAX_BUFFERED_RESPONSE_BYTES = 6 * 1024 * 1024;
    private static final int MAX_PROTO_DEPTH = 14;
    private static final int MAX_TREE_DEPTH = 22;
    private static final int MAX_CACHED_PREF_IDS = 1500;
    private static final int MAX_ENTRY_NAME_CACHE = 384;
    private static final int MAX_PLAYLIST_TRACKS = 2000;

    private static final int LIKE_STATE_UNKNOWN = -1;
    private static final int LIKE_STATE_UNLIKED = 0;
    private static final int LIKE_STATE_LIKED = 1;

    private static final String[] BROWSE_CONTAINER_NAMES = {
            "pane_fragment_container",
            "fragment_container",
            "browse_container",
            "main_container"
    };

    private static final Set<String> CAPTURED_HEADER_ALLOWLIST;
    private static final Set<String> INNERTUBE_SIGNATURE_HEADERS;
    static {
        Set<String> allow = new HashSet<>();
        allow.add("authorization");
        allow.add("x-goog-api-key");
        allow.add("x-goog-authuser");
        allow.add("x-goog-pageid");
        allow.add("x-goog-visitor-id");
        allow.add("x-android-package");
        allow.add("x-android-cert");
        allow.add("x-youtube-client-name");
        allow.add("x-youtube-client-version");
        allow.add("user-agent");
        allow.add("cookie");
        CAPTURED_HEADER_ALLOWLIST = Collections.unmodifiableSet(allow);

        Set<String> sig = new HashSet<>();
        sig.add("x-youtube-client-name");
        sig.add("x-goog-visitor-id");
        INNERTUBE_SIGNATURE_HEADERS = Collections.unmodifiableSet(sig);
    }

    private static final Pattern VIDEO_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{11}$");
    private static final Pattern YTIMG_VIDEO_ID_PATTERN =
            Pattern.compile("ytimg\\.com/vi(?:_webp)?/([A-Za-z0-9_-]{11})/");
    private static final Pattern DURATION_PATTERN =
            Pattern.compile("^\\d{1,2}:\\d{2}(?::\\d{2})?$");
    private static final Pattern NON_ALNUM_PATTERN =
            Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern WHITESPACE_PATTERN =
            Pattern.compile("\\s+");

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final ExecutorService BG_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MorphePlaylistLike");
        t.setDaemon(true);
        return t;
    });

    // Live InnerTube session state captured from YouTube Music's own Cronet requests
    private static final Object AUTH_LOCK = new Object();
    private static final Map<Object, Map<String, String>> stagedHeadersByBuilder =
            new WeakHashMap<>();
    private static final Map<String, String> liveAuthHeaders = new HashMap<>();
    private static volatile String liveInnerTubeBaseUrl = "https://youtubei.googleapis.com";
    private static volatile String liveApiKey = "";
    private static volatile String cachedAppVersion = "";

    // In-flight Cronet response capture buffers
    private static final Object STREAM_LOCK = new Object();
    private static final Map<Object, CaptureBuffer> activeBuffers = new WeakHashMap<>();

    // Parsed playlist track catalog & live like state
    private static final Object CATALOG_LOCK = new Object();
    private static final List<TrackInfo> activePlaylistTracks = new ArrayList<>();
    private static final Map<String, TrackInfo> trackByVideoId = new ConcurrentHashMap<>();
    private static final Map<String, List<TrackInfo>> tracksByNormTitle = new HashMap<>();
    private static final Map<String, Integer> likeStateByVideoId = new ConcurrentHashMap<>();
    private static final Set<String> inFlightVideoIds =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static volatile String activePlaylistId = "";
    private static volatile boolean activePlaylistIsLikedMusic = false;
    private static volatile long catalogVersion = 0L;

    // Activity & UI hook state
    private static volatile boolean idsResolved = false;
    private static volatile boolean prefsLoaded = false;
    private static volatile boolean lifecycleRegistered = false;
    private static volatile float appDensity = 0f;
    private static int playerPageId = 0;
    private static int pivotBarId = 0;
    private static int[] browseContainerIds = new int[0];

    private static WeakReference<Context> appContextRef = new WeakReference<>(null);
    private static WeakReference<Activity> trackedActivityRef = new WeakReference<>(null);
    private static WeakReference<View> trackedDecorRef = new WeakReference<>(null);
    private static final Set<View> hookedDecorViews =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<Activity> pausedActivities =
            Collections.newSetFromMap(new WeakHashMap<>());
    private static final Map<View, DecorUiState> uiStatesByDecor = new WeakHashMap<>();

    // Reflection caches
    private static final Map<Class<?>, Method> responseGetUrlCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Method> getTextContentCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Method> getTextItemsCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Method> getDrawablesCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Method> drawableGetTextCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Method> rvAdapterPosCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Method> rvGetLayoutMgrCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Method> lmCanScrollVertCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, Map<String, Boolean>> classHierarchyCache =
            new WeakHashMap<>();
    private static final Map<Integer, String> entryNameCache = new HashMap<>(128);
    private static final Method MISSING_METHOD;
    static {
        Method m = null;
        try {
            m = Object.class.getMethod("toString");
        } catch (Throwable ignored) {}
        MISSING_METHOD = m;
    }

    private static final int[] tmpLoc = new int[2];
    private static final int[] tmpLoc2 = new int[2];
    private static final int[] tmpLoc3 = new int[2];
    private static final Rect tmpClipRect = new Rect();

    private static final Runnable UI_REFRESH_RUNNABLE = () -> {
        try {
            View decor = trackedDecorRef.get();
            if (decor == null || !decor.isAttachedToWindow()) return;
            DecorUiState state = getDecorState(decor);
            state.needsRescan = true;
            syncOverlayForDecor(decor, state);
        } catch (Throwable ignored) {}
    };

    private PlaylistLikeButtonFilter() {}

    // =========================================================================
    // 1. Public Bytecode Hook Entry Points
    // =========================================================================

    public static void onMusicActivityCreated(@Nullable Activity activity) {
        if (activity == null || isNonMainActivity(activity)) return;
        try {
            ensureInitialized(activity);
            trackedActivityRef = new WeakReference<>(activity);
            registerActivityLifecycle(activity);
        } catch (Throwable ignored) {}
    }

    public static void onAttach(@Nullable View anchorView) {
        if (anchorView == null) return;
        try {
            ensureInitialized(anchorView.getContext());
            Activity act = resolveActivity(anchorView.getContext());
            if (act == null || isNonMainActivity(act)) return;
            trackedActivityRef = new WeakReference<>(act);
            registerActivityLifecycle(act);
            attachToActivity(act);
        } catch (Throwable ignored) {}
    }

    public static void onCronetRequestUrl(@Nullable String url) {
        if (url == null || !url.contains("/youtubei/v1/")) return;
        try {
            captureUrlMetadata(url);
        } catch (Throwable ignored) {}
    }

    public static void onCronetAddHeader(
            @Nullable Object builder, @Nullable String name, @Nullable String value
    ) {
        if (builder == null || name == null || value == null) return;
        String lower = name.toLowerCase(Locale.US);
        if (!CAPTURED_HEADER_ALLOWLIST.contains(lower)) return;
        try {
            synchronized (AUTH_LOCK) {
                Map<String, String> staged = stagedHeadersByBuilder.get(builder);
                if (staged == null) {
                    staged = new HashMap<>(8);
                    stagedHeadersByBuilder.put(builder, staged);
                }
                staged.put(lower, value);

                // Commit staged headers to the live InnerTube session once this builder shows
                // an InnerTube-exclusive signature header so GMS/Phenotype requests never poison auth.
                boolean isInnerTube = false;
                for (String sig : INNERTUBE_SIGNATURE_HEADERS) {
                    if (staged.containsKey(sig)) {
                        isInnerTube = true;
                        break;
                    }
                }
                if (isInnerTube) {
                    for (Map.Entry<String, String> entry : staged.entrySet()) {
                        String k = entry.getKey();
                        String v = entry.getValue();
                        if (v != null && !v.isEmpty()) {
                            liveAuthHeaders.put(k, v);
                            if ("x-goog-api-key".equals(k)) {
                                liveApiKey = v;
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void onCronetReadCompleted(
            @Nullable Object request, @Nullable Object responseInfo, @Nullable ByteBuffer buffer
    ) {
        if (request == null || responseInfo == null || buffer == null) return;
        try {
            String url = readResponseUrl(responseInfo);
            if (!isInterestingInnerTubeUrl(url)) return;
            captureUrlMetadata(url);

            int pos = buffer.position();
            if (pos <= 0) return;

            CaptureBuffer cap;
            synchronized (STREAM_LOCK) {
                cap = activeBuffers.get(request);
                if (cap == null) {
                    cap = new CaptureBuffer(url);
                    activeBuffers.put(request, cap);
                }
            }

            synchronized (cap) {
                if (cap.overflowed) return;

                int start = 0;
                ByteBuffer prevBuf = cap.lastBufferRef.get();
                if (prevBuf == buffer && pos > cap.lastPosition) {
                    start = cap.lastPosition;
                }
                int chunkLen = pos - start;
                if (chunkLen <= 0) return;
                if (cap.out.size() + chunkLen > MAX_BUFFERED_RESPONSE_BYTES) {
                    cap.overflowed = true;
                    cap.out.reset();
                    return;
                }

                ByteBuffer dup = buffer.duplicate();
                dup.limit(pos);
                dup.position(start);
                byte[] tmp = new byte[Math.min(chunkLen, 16384)];
                while (dup.hasRemaining()) {
                    int toRead = Math.min(dup.remaining(), tmp.length);
                    dup.get(tmp, 0, toRead);
                    cap.out.write(tmp, 0, toRead);
                }
                cap.lastBufferRef = new WeakReference<>(buffer);
                cap.lastPosition = pos;
            }
        } catch (Throwable ignored) {}
    }

    public static void onCronetSucceeded(@Nullable Object request, @Nullable Object responseInfo) {
        if (request == null) return;
        try {
            CaptureBuffer cap;
            synchronized (STREAM_LOCK) {
                cap = activeBuffers.remove(request);
            }
            if (cap == null) return;
            final byte[] payload;
            synchronized (cap) {
                if (cap.overflowed || cap.out.size() < 16) return;
                payload = cap.out.toByteArray();
            }
            final String url = (cap.url != null) ? cap.url : readResponseUrl(responseInfo);
            BG_EXECUTOR.execute(() -> {
                try {
                    processInnerTubeResponse(payload, url);
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    public static void onCronetClosed(@Nullable Object request) {
        if (request == null) return;
        try {
            synchronized (STREAM_LOCK) {
                activeBuffers.remove(request);
            }
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // 2. Cronet Response Parsing (Protobuf Wire Format & JSON)
    // =========================================================================

    private static boolean isInterestingInnerTubeUrl(@Nullable String url) {
        if (url == null) return false;
        return url.contains("/youtubei/v1/browse")
                || url.contains("/youtubei/v1/like/");
    }

    private static void captureUrlMetadata(@Nullable String url) {
        if (url == null) return;
        int apiIdx = url.indexOf("/youtubei/v1/");
        if (apiIdx > 8) {
            String base = url.substring(0, apiIdx);
            if (base.startsWith("https://")) {
                liveInnerTubeBaseUrl = base;
            }
        }
        int qIdx = url.indexOf('?');
        if (qIdx > 0) {
            String query = url.substring(qIdx + 1);
            int keyIdx = query.indexOf("key=");
            if (keyIdx >= 0) {
                int start = keyIdx + 4;
                int amp = query.indexOf('&', start);
                String key = (amp > start) ? query.substring(start, amp) : query.substring(start);
                if (!key.isEmpty() && key.length() <= 128) {
                    liveApiKey = key;
                }
            }
        }
    }

    @Nullable
    private static String readResponseUrl(@Nullable Object responseInfo) {
        if (responseInfo == null) return null;
        Class<?> cls = responseInfo.getClass();
        Method m = responseGetUrlCache.get(cls);
        if (m == null) {
            try {
                m = cls.getMethod("getUrl");
            } catch (Throwable ignored) {
                m = MISSING_METHOD;
            }
            responseGetUrlCache.put(cls, m);
        }
        if (m == MISSING_METHOD) return null;
        try {
            Object res = m.invoke(responseInfo);
            return (res instanceof String s) ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void processInnerTubeResponse(byte[] rawBytes, @Nullable String url) {
        byte[] data = maybeGunzip(rawBytes);
        if (data == null || data.length < 16) return;

        int firstNonWs = 0;
        while (firstNonWs < data.length && (data[firstNonWs] == ' ' || data[firstNonWs] == '\n'
                || data[firstNonWs] == '\r' || data[firstNonWs] == '\t')) {
            firstNonWs++;
        }
        if (firstNonWs < data.length && (data[firstNonWs] == '{' || data[firstNonWs] == '[')) {
            String jsonStr = new String(data, firstNonWs, data.length - firstNonWs, StandardCharsets.UTF_8);
            parseInnerTubeJson(jsonStr, url);
            return;
        }
        parseInnerTubeProtobuf(data, url);
    }

    private static byte[] maybeGunzip(byte[] raw) {
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B) {
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(raw));
                 ByteArrayOutputStream baos = new ByteArrayOutputStream(raw.length * 2)) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = gis.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_BUFFERED_RESPONSE_BYTES * 2) return raw;
                    baos.write(buf, 0, n);
                }
                return baos.toByteArray();
            } catch (Throwable ignored) {}
        }
        return raw;
    }

    /**
     * Parses YouTube Music Innertube protobuf responses cleanly without relying on fragile outer
     * wrapper field numbers. Extracts:
     * - LikeStatusEntity mutations (videoId -> LIKE / DISLIKE / INDIFFERENT)
     * - Playlist song items (tightest submessage containing 1 confirmed videoId + title/subtitle)
     */
    private static void parseInnerTubeProtobuf(byte[] data, @Nullable String url) {
        ParseBatch batch = new ParseBatch();
        scanProtobufSlice(data, 0, data.length, 0, batch);

        boolean updated = false;

        // Apply authoritative server LikeStatusEntity updates
        if (!batch.entityLikeStates.isEmpty()) {
            for (Map.Entry<String, Integer> e : batch.entityLikeStates.entrySet()) {
                likeStateByVideoId.put(e.getKey(), e.getValue());
                updated = true;
            }
        }

        // If this was a /like/* response, we're done after updating entity states
        if (url != null && url.contains("/youtubei/v1/like/")) {
            if (updated) {
                persistLikeCacheAsync();
                postUiRefresh();
            }
            return;
        }

        if (batch.tracks.isEmpty()) {
            if (updated) {
                postUiRefresh();
            }
            return;
        }

        // Determine dominant playlistId & whether this browse response is Liked Music
        String dominantPlaylistId = "";
        int maxPlCount = 0;
        for (Map.Entry<String, Integer> e : batch.playlistIdCounts.entrySet()) {
            if (e.getValue() > maxPlCount) {
                maxPlCount = e.getValue();
                dominantPlaylistId = e.getKey();
            }
        }
        boolean isLikedPlaylist = batch.hasLikedMusicMarker
                || "LM".equals(dominantPlaylistId)
                || "VLLM".equals(dominantPlaylistId)
                || "LL".equals(dominantPlaylistId);

        commitParsedPlaylistBatch(batch.tracks, dominantPlaylistId, isLikedPlaylist);
    }

    /**
     * Bottom-up / top-down wire-format protobuf scanner. Returns the set of confirmed videoIds
     * encountered inside [start, end) so we can identify the tightest enclosing song-row message.
     */
    private static Set<String> scanProtobufSlice(
            byte[] data, int start, int end, int depth, ParseBatch batch
    ) {
        if (depth > MAX_PROTO_DEPTH || start >= end) return Collections.emptySet();

        Set<String> confirmedVideoIds = null;
        List<String> directStrings = null;
        String field1String = null;
        String field2String = null;
        long field1Varint = -1L;
        long field2Varint = -1L;
        int fieldCount = 0;
        String watchVideoId = null;
        String watchPlaylistId = null;
        String likeTargetVideoId = null;
        int likeEndpointStatus = -1;
        String likeEndpointParams = null;

        int pos = start;
        while (pos < end) {
            long tagVal = readVarint(data, pos, end);
            if (tagVal <= 0) return Collections.emptySet();
            int nextPos = nextVarintPos(data, pos, end);
            if (nextPos < 0 || nextPos > end) return Collections.emptySet();
            pos = nextPos;

            int fieldNum = (int) (tagVal >>> 3);
            int wireType = (int) (tagVal & 0x7);
            if (fieldNum <= 0 || fieldNum > 536_870_911) return Collections.emptySet();
            fieldCount++;

            switch (wireType) {
                case 0 -> { // Varint
                    long val = readVarint(data, pos, end);
                    int np = nextVarintPos(data, pos, end);
                    if (np < 0 || np > end) return Collections.emptySet();
                    pos = np;
                    if (fieldNum == 1) field1Varint = val;
                    else if (fieldNum == 2) field2Varint = val;
                }
                case 1 -> { // 64-bit
                    if (pos + 8 > end) return Collections.emptySet();
                    pos += 8;
                }
                case 5 -> { // 32-bit
                    if (pos + 4 > end) return Collections.emptySet();
                    pos += 4;
                }
                case 2 -> { // Length-delimited (string, bytes, or nested message)
                    long lenLong = readVarint(data, pos, end);
                    int np = nextVarintPos(data, pos, end);
                    if (np < 0 || lenLong < 0 || lenLong > (end - np)) return Collections.emptySet();
                    int len = (int) lenLong;
                    int sliceStart = np;
                    int sliceEnd = np + len;
                    pos = sliceEnd;

                    if (len == 0) continue;

                    boolean likelyText = isLikelyUtf8Text(data, sliceStart, sliceEnd);
                    if (likelyText) {
                        String str = new String(data, sliceStart, len, StandardCharsets.UTF_8);
                        if (fieldNum == 1 && field1String == null) field1String = str;
                        else if (fieldNum == 2 && field2String == null) field2String = str;

                        // Check Liked Music playlist markers
                        if ("FEmusic_liked_videos".equals(str) || "VLLM".equals(str)
                                || "Liked music".equalsIgnoreCase(str)
                                || "Liked songs".equalsIgnoreCase(str)) {
                            batch.hasLikedMusicMarker = true;
                        }

                        // Thumbnail URL containing videoId: https://i.ytimg.com/vi/<videoId>/...
                        if (str.contains("ytimg.com/vi")) {
                            Matcher m = YTIMG_VIDEO_ID_PATTERN.matcher(str);
                            if (m.find()) {
                                String vid = m.group(1);
                                if (vid != null) {
                                    if (confirmedVideoIds == null) confirmedVideoIds = new LinkedHashSet<>(2);
                                    confirmedVideoIds.add(vid);
                                }
                            }
                        }

                        // Record WatchEndpoint-shaped pairs: tag 1 = 11-char videoId, tag 2 = playlistId
                        if (fieldNum == 1 && len == 11 && isValidVideoId(str)) {
                            watchVideoId = str;
                        } else if (fieldNum == 2 && isLikelyPlaylistId(str)) {
                            watchPlaylistId = str;
                        }

                        if (directStrings == null) directStrings = new ArrayList<>(4);
                        if (directStrings.size() < 24) {
                            directStrings.add(str);
                        }
                    }

                    // Also recurse into nested protobuf messages — including rare messages whose wire
                    // bytes happen to be printable ASCII (e.g. tag 0x0a/0x22 + ASCII length).
                    if (len >= 4 && (!likelyText || isValidProtobufMessage(data, sliceStart, sliceEnd))) {
                        // Inspect for nested LikeTarget { field 1: 11-char videoId }
                        if (fieldNum == 2 && len <= 64) {
                            String nestedVid = tryReadSingleFieldVideoId(data, sliceStart, sliceEnd);
                            if (nestedVid != null) {
                                likeTargetVideoId = nestedVid;
                            }
                        }
                        Set<String> childVids = scanProtobufSlice(data, sliceStart, sliceEnd, depth + 1, batch);
                        if (!childVids.isEmpty()) {
                            if (confirmedVideoIds == null) confirmedVideoIds = new LinkedHashSet<>(childVids.size() + 1);
                            confirmedVideoIds.addAll(childVids);
                        }
                    }
                }
                default -> {
                    return Collections.emptySet();
                }
            }
        }

        // Pattern 1: LikeStatusEntity { field 1: base64 entityKey(videoId), field 2: status in {0,1,2} }
        if (fieldCount >= 2 && fieldCount <= 4 && field1String != null
                && field2Varint >= 0L && field2Varint <= 2L) {
            String entityVid = tryExtractVideoIdFromEntityKey(field1String);
            if (entityVid != null) {
                int st = (field2Varint == 0L) ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED;
                batch.entityLikeStates.put(entityVid, st);
            }
        }

        // Pattern 2: WatchEndpoint { field 1: videoId, field 2: playlistId }
        if (watchVideoId != null && watchPlaylistId != null) {
            if (confirmedVideoIds == null) confirmedVideoIds = new LinkedHashSet<>(2);
            confirmedVideoIds.add(watchVideoId);
            batch.playlistIdCounts.merge(watchPlaylistId, 1, Integer::sum);
            batch.videoIdToPlaylistId.putIfAbsent(watchVideoId, watchPlaylistId);
        }

        // Pattern 3: LikeEndpoint { field 1: status in {0,1,2}, field 2: LikeTarget{videoId}, field 3/5: params }
        if (likeTargetVideoId != null && field1Varint >= 0L && field1Varint <= 2L) {
            if (confirmedVideoIds == null) confirmedVideoIds = new LinkedHashSet<>(2);
            confirmedVideoIds.add(likeTargetVideoId);
            likeEndpointStatus = (int) field1Varint;
            if (directStrings != null) {
                for (String s : directStrings) {
                    if (s.length() >= 8 && s.length() <= 160 && !s.contains(" ") && !s.startsWith("http")) {
                        likeEndpointParams = s;
                        break;
                    }
                }
            }
            if (likeEndpointStatus == 0 && likeEndpointParams != null) {
                batch.likeParamsByVideoId.putIfAbsent(likeTargetVideoId, likeEndpointParams);
            } else if (likeEndpointStatus == 2 && likeEndpointParams != null) {
                batch.removeLikeParamsByVideoId.putIfAbsent(likeTargetVideoId, likeEndpointParams);
            }
        }

        // Pattern 4: Tightest enclosing song-row message containing exactly 1 confirmed videoId
        int sliceSize = end - start;
        if (confirmedVideoIds != null && confirmedVideoIds.size() == 1
                && sliceSize >= 80 && sliceSize <= 48000) {
            String vid = confirmedVideoIds.iterator().next();
            if (!batch.seenTrackVideoIds.contains(vid)) {
                List<String> allDisplayTexts = collectDisplayTextsInSlice(data, start, end, 0);
                if (!allDisplayTexts.isEmpty()) {
                    TrackCandidate cand = buildTrackCandidate(vid, allDisplayTexts, batch);
                    if (cand != null) {
                        batch.seenTrackVideoIds.add(vid);
                        batch.tracks.add(cand);
                    }
                }
            }
        }

        return (confirmedVideoIds != null) ? confirmedVideoIds : Collections.emptySet();
    }

    @Nullable
    private static TrackCandidate buildTrackCandidate(
            String videoId, List<String> rawTexts, ParseBatch batch
    ) {
        String bestTitle = null;
        List<String> subtitles = new ArrayList<>(4);
        int inlineLikeHint = LIKE_STATE_UNKNOWN;

        for (String raw : rawTexts) {
            String t = raw.trim();
            if (t.isEmpty()) continue;
            String lower = t.toLowerCase(Locale.US);

            // Detect inline menu text indicating current like state
            if (lower.equals("remove from liked music") || lower.equals("remove from liked songs")
                    || lower.equals("unlike")) {
                inlineLikeHint = LIKE_STATE_LIKED;
                continue;
            }
            if (lower.equals("add to liked music") || lower.equals("add to liked songs")
                    || lower.equals("like")) {
                if (inlineLikeHint == LIKE_STATE_UNKNOWN) {
                    inlineLikeHint = LIKE_STATE_UNLIKED;
                }
                continue;
            }

            if (isNonTitleUiString(t, lower)) continue;

            if (bestTitle == null) {
                bestTitle = t;
            } else if (!t.equalsIgnoreCase(bestTitle) && subtitles.size() < 4) {
                subtitles.add(t);
            }
        }

        if (bestTitle == null) return null;

        String subtitleJoined = TextUtils.join(" ", subtitles);
        String plId = batch.videoIdToPlaylistId.get(videoId);
        String likeParams = batch.likeParamsByVideoId.get(videoId);
        String removeParams = batch.removeLikeParamsByVideoId.get(videoId);
        return new TrackCandidate(
                videoId, bestTitle, subtitleJoined,
                (plId != null) ? plId : "",
                inlineLikeHint,
                (likeParams != null) ? likeParams : "",
                (removeParams != null) ? removeParams : ""
        );
    }

    private static List<String> collectDisplayTextsInSlice(byte[] data, int start, int end, int depth) {
        List<String> out = new ArrayList<>(12);
        collectDisplayTextsRec(data, start, end, depth, out);
        return out;
    }

    private static void collectDisplayTextsRec(
            byte[] data, int start, int end, int depth, List<String> out
    ) {
        if (depth > 8 || start >= end || out.size() >= 40) return;
        int pos = start;
        while (pos < end && out.size() < 40) {
            long tagVal = readVarint(data, pos, end);
            if (tagVal <= 0) return;
            int np = nextVarintPos(data, pos, end);
            if (np < 0 || np > end) return;
            pos = np;
            int wireType = (int) (tagVal & 0x7);
            switch (wireType) {
                case 0 -> {
                    int n2 = nextVarintPos(data, pos, end);
                    if (n2 < 0 || n2 > end) return;
                    pos = n2;
                }
                case 1 -> {
                    if (pos + 8 > end) return;
                    pos += 8;
                }
                case 5 -> {
                    if (pos + 4 > end) return;
                    pos += 4;
                }
                case 2 -> {
                    long lenLong = readVarint(data, pos, end);
                    int n2 = nextVarintPos(data, pos, end);
                    if (n2 < 0 || lenLong < 0 || lenLong > (end - n2)) return;
                    int len = (int) lenLong;
                    int s = n2;
                    int e = n2 + len;
                    pos = e;
                    if (len >= 4 && isValidProtobufMessage(data, s, e)) {
                        collectDisplayTextsRec(data, s, e, depth + 1, out);
                    } else if (len >= 1 && len <= 160 && isLikelyDisplayUtf8(data, s, e)) {
                        String str = new String(data, s, len, StandardCharsets.UTF_8).trim();
                        if (!str.isEmpty() && !out.contains(str)) {
                            out.add(str);
                        }
                    } else if (len >= 4) {
                        collectDisplayTextsRec(data, s, e, depth + 1, out);
                    }
                }
                default -> {
                    return;
                }
            }
        }
    }

    private static void parseInnerTubeJson(String jsonStr, @Nullable String url) {
        try {
            JSONObject root = new JSONObject(jsonStr);
            ParseBatch batch = new ParseBatch();
            walkJson(root, batch, 0);

            for (Map.Entry<String, Integer> e : batch.entityLikeStates.entrySet()) {
                likeStateByVideoId.put(e.getKey(), e.getValue());
            }
            if (url != null && url.contains("/youtubei/v1/like/")) {
                persistLikeCacheAsync();
                postUiRefresh();
                return;
            }
            if (!batch.tracks.isEmpty()) {
                String domPl = "";
                int maxCnt = 0;
                for (Map.Entry<String, Integer> e : batch.playlistIdCounts.entrySet()) {
                    if (e.getValue() > maxCnt) {
                        maxCnt = e.getValue();
                        domPl = e.getKey();
                    }
                }
                boolean isLiked = batch.hasLikedMusicMarker
                        || "LM".equals(domPl) || "VLLM".equals(domPl) || "LL".equals(domPl);
                commitParsedPlaylistBatch(batch.tracks, domPl, isLiked);
            } else if (!batch.entityLikeStates.isEmpty()) {
                postUiRefresh();
            }
        } catch (Throwable ignored) {}
    }

    private static void walkJson(@Nullable Object node, ParseBatch batch, int depth) {
        if (node == null || depth > 18) return;
        if (node instanceof JSONObject obj) {
            if (obj.has("likeStatusEntity")) {
                JSONObject lse = obj.optJSONObject("likeStatusEntity");
                if (lse != null) {
                    String key = lse.optString("key", "");
                    String status = lse.optString("likeStatus", "");
                    String vid = tryExtractVideoIdFromEntityKey(key);
                    if (vid != null && !status.isEmpty()) {
                        batch.entityLikeStates.put(vid, "LIKE".equalsIgnoreCase(status)
                                ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED);
                    }
                }
            }
            if (obj.has("musicResponsiveListItemRenderer")) {
                JSONObject item = obj.optJSONObject("musicResponsiveListItemRenderer");
                if (item != null) {
                    extractJsonResponsiveListItem(item, batch);
                }
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                Object val = obj.opt(k);
                if ("browseId".equals(k) && val instanceof String s) {
                    if ("FEmusic_liked_videos".equals(s) || "VLLM".equals(s)) {
                        batch.hasLikedMusicMarker = true;
                    }
                }
                if (val instanceof JSONObject || val instanceof JSONArray) {
                    walkJson(val, batch, depth + 1);
                }
            }
        } else if (node instanceof JSONArray arr) {
            for (int i = 0; i < arr.length(); i++) {
                walkJson(arr.opt(i), batch, depth + 1);
            }
        }
    }

    private static void extractJsonResponsiveListItem(JSONObject item, ParseBatch batch) {
        String videoId = "";
        String playlistId = "";
        JSONObject pIdObj = item.optJSONObject("playlistItemData");
        if (pIdObj != null) {
            videoId = pIdObj.optString("videoId", "");
        }
        if (videoId.isEmpty()) {
            videoId = findJsonStringField(item, "videoId", 0);
        }
        if (!isValidVideoId(videoId) || batch.seenTrackVideoIds.contains(videoId)) return;

        playlistId = findJsonStringField(item, "playlistId", 0);
        if (isLikelyPlaylistId(playlistId)) {
            batch.playlistIdCounts.merge(playlistId, 1, Integer::sum);
        }

        List<String> texts = new ArrayList<>(6);
        JSONArray flexCols = item.optJSONArray("flexColumns");
        if (flexCols != null) {
            for (int i = 0; i < flexCols.length(); i++) {
                collectJsonRunTexts(flexCols.opt(i), texts, 0);
            }
        }
        if (texts.isEmpty()) return;

        String title = texts.get(0);
        String subtitle = (texts.size() > 1)
                ? TextUtils.join(" ", texts.subList(1, Math.min(texts.size(), 4)))
                : "";
        int likeHint = LIKE_STATE_UNKNOWN;
        String likeStatusStr = findJsonStringField(item, "likeStatus", 0);
        if ("LIKE".equalsIgnoreCase(likeStatusStr)) likeHint = LIKE_STATE_LIKED;
        else if ("INDIFFERENT".equalsIgnoreCase(likeStatusStr) || "DISLIKE".equalsIgnoreCase(likeStatusStr)) {
            likeHint = LIKE_STATE_UNLIKED;
        }

        batch.seenTrackVideoIds.add(videoId);
        batch.tracks.add(new TrackCandidate(videoId, title, subtitle, playlistId, likeHint, "", ""));
    }

    private static String findJsonStringField(@Nullable Object node, String targetKey, int depth) {
        if (node == null || depth > 8) return "";
        if (node instanceof JSONObject obj) {
            if (obj.has(targetKey)) {
                String v = obj.optString(targetKey, "");
                if (!v.isEmpty()) return v;
            }
            Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                String found = findJsonStringField(obj.opt(it.next()), targetKey, depth + 1);
                if (!found.isEmpty()) return found;
            }
        } else if (node instanceof JSONArray arr) {
            for (int i = 0; i < arr.length(); i++) {
                String found = findJsonStringField(arr.opt(i), targetKey, depth + 1);
                if (!found.isEmpty()) return found;
            }
        }
        return "";
    }

    private static void collectJsonRunTexts(@Nullable Object node, List<String> out, int depth) {
        if (node == null || depth > 8 || out.size() >= 10) return;
        if (node instanceof JSONObject obj) {
            if (obj.has("runs")) {
                JSONArray runs = obj.optJSONArray("runs");
                if (runs != null) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < runs.length(); i++) {
                        JSONObject r = runs.optJSONObject(i);
                        if (r != null) {
                            String txt = r.optString("text", "");
                            if (!txt.isEmpty()) sb.append(txt);
                        }
                    }
                    String joined = sb.toString().trim();
                    if (!joined.isEmpty()) out.add(joined);
                    return;
                }
            }
            Iterator<String> it = obj.keys();
            while (it.hasNext()) {
                collectJsonRunTexts(obj.opt(it.next()), out, depth + 1);
            }
        } else if (node instanceof JSONArray arr) {
            for (int i = 0; i < arr.length(); i++) {
                collectJsonRunTexts(arr.opt(i), out, depth + 1);
            }
        }
    }

    private static void commitParsedPlaylistBatch(
            List<TrackCandidate> candidates, String dominantPlaylistId, boolean isLikedPlaylist
    ) {
        synchronized (CATALOG_LOCK) {
            boolean samePlaylist = !dominantPlaylistId.isEmpty()
                    && dominantPlaylistId.equals(activePlaylistId);
            boolean isNewPlaylist = !samePlaylist && candidates.size() >= 2;
            if (isNewPlaylist) {
                activePlaylistTracks.clear();
                activePlaylistId = dominantPlaylistId;
                activePlaylistIsLikedMusic = isLikedPlaylist;
            } else if (isLikedPlaylist) {
                activePlaylistIsLikedMusic = true;
            }

            Set<String> existingActiveVids = new HashSet<>(activePlaylistTracks.size() * 2);
            for (TrackInfo t : activePlaylistTracks) {
                existingActiveVids.add(t.videoId);
            }

            for (TrackCandidate c : candidates) {
                TrackInfo info = new TrackInfo(
                        c.videoId,
                        c.title,
                        c.subtitle,
                        normalizeText(c.title),
                        normalizeText(c.subtitle),
                        c.likeParams,
                        c.removeLikeParams
                );
                trackByVideoId.put(c.videoId, info);
                if (!info.normTitle.isEmpty()) {
                    List<TrackInfo> list = tracksByNormTitle.get(info.normTitle);
                    if (list == null) {
                        list = new ArrayList<>(2);
                        tracksByNormTitle.put(info.normTitle, list);
                    }
                    boolean replaced = false;
                    for (int i = 0; i < list.size(); i++) {
                        if (list.get(i).videoId.equals(info.videoId)) {
                            list.set(i, info);
                            replaced = true;
                            break;
                        }
                    }
                    if (!replaced && list.size() < 12) {
                        list.add(info);
                    }
                }

                if (existingActiveVids.add(info.videoId) && activePlaylistTracks.size() < MAX_PLAYLIST_TRACKS) {
                    activePlaylistTracks.add(info);
                }

                // Update initial like state (never clobbering an explicit in-flight toggle)
                if (!inFlightVideoIds.contains(c.videoId)) {
                    if (isLikedPlaylist) {
                        likeStateByVideoId.put(c.videoId, LIKE_STATE_LIKED);
                    } else if (c.inlineLikeHint != LIKE_STATE_UNKNOWN) {
                        likeStateByVideoId.putIfAbsent(c.videoId, c.inlineLikeHint);
                    }
                }
            }
            catalogVersion++;
        }

        if (isLikedPlaylist) {
            persistLikeCacheAsync();
        }
        postUiRefresh();
    }

    // =========================================================================
    // 3. Authenticated InnerTube Like / Unlike Network Execution
    // =========================================================================

    private static boolean isSongLiked(String videoId) {
        Integer st = likeStateByVideoId.get(videoId);
        if (st != null) return st == LIKE_STATE_LIKED;
        return activePlaylistIsLikedMusic;
    }

    private static void toggleSongLike(Context context, TrackInfo track, LikeButtonView button) {
        final String videoId = track.videoId;
        final boolean currentlyLiked = isSongLiked(videoId);
        final boolean targetLiked = !currentlyLiked;

        // Optimistic immediate UI feedback
        likeStateByVideoId.put(videoId, targetLiked ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED);
        inFlightVideoIds.add(videoId);
        button.setLiked(targetLiked, true);
        button.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);

        final WeakReference<LikeButtonView> btnRef = new WeakReference<>(button);
        final Context appCtx = context.getApplicationContext();

        BG_EXECUTOR.execute(() -> {
            int result = sendInnerTubeLikeRequest(appCtx, track, targetLiked);
            inFlightVideoIds.remove(videoId);

            if (result == 0) {
                persistLikeCacheAsync();
                postUiRefresh();
            } else {
                // Revert optimistic state on failure
                likeStateByVideoId.put(videoId, currentlyLiked ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED);
                MAIN_HANDLER.post(() -> {
                    LikeButtonView b = btnRef.get();
                    if (b != null && videoId.equals(b.boundVideoId)) {
                        b.setLiked(currentlyLiked, false);
                    }
                    String msg = (result == -2)
                            ? "Sign in to YouTube Music to like songs"
                            : "Couldn't update like status";
                    try {
                        Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {}
                    postUiRefresh();
                });
            }
        });
    }

    /**
     * @return 0 on success, -2 if no live auth session, -1 on network/HTTP error
     */
    private static int sendInnerTubeLikeRequest(Context appCtx, TrackInfo track, boolean like) {
        Map<String, String> headersSnapshot;
        String baseUrl;
        String apiKey;
        synchronized (AUTH_LOCK) {
            headersSnapshot = new HashMap<>(liveAuthHeaders);
            baseUrl = liveInnerTubeBaseUrl;
            apiKey = liveApiKey;
        }

        String auth = headersSnapshot.get("authorization");
        String cookie = headersSnapshot.get("cookie");
        if (TextUtils.isEmpty(auth) && TextUtils.isEmpty(cookie)) {
            return -2;
        }

        String endpointPath = like ? "/youtubei/v1/like/like" : "/youtubei/v1/like/removelike";
        String fullUrl = baseUrl + endpointPath;
        if (!TextUtils.isEmpty(apiKey) && !headersSnapshot.containsKey("x-goog-api-key")) {
            fullUrl = fullUrl + "?key=" + Uri.encode(apiKey);
        }

        HttpURLConnection conn = null;
        try {
            String clientVersion = headersSnapshot.get("x-youtube-client-version");
            if (TextUtils.isEmpty(clientVersion)) {
                clientVersion = resolveAppVersion(appCtx);
            }
            String visitorData = headersSnapshot.get("x-goog-visitor-id");

            Locale loc = Locale.getDefault();
            String hl = (loc != null && !TextUtils.isEmpty(loc.getLanguage())) ? loc.getLanguage() : "en";
            String gl = (loc != null && !TextUtils.isEmpty(loc.getCountry())) ? loc.getCountry() : "US";

            JSONObject clientObj = new JSONObject();
            clientObj.put("clientName", "ANDROID_MUSIC");
            clientObj.put("clientVersion", clientVersion);
            clientObj.put("androidSdkVersion", Build.VERSION.SDK_INT);
            clientObj.put("osName", "Android");
            clientObj.put("osVersion", Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "14");
            clientObj.put("hl", hl);
            clientObj.put("gl", gl);
            if (!TextUtils.isEmpty(visitorData)) {
                clientObj.put("visitorData", visitorData);
            }

            JSONObject contextObj = new JSONObject();
            contextObj.put("client", clientObj);

            JSONObject targetObj = new JSONObject();
            targetObj.put("videoId", track.videoId);

            JSONObject bodyObj = new JSONObject();
            bodyObj.put("context", contextObj);
            bodyObj.put("target", targetObj);
            String params = like ? track.likeParams : track.removeLikeParams;
            if (!TextUtils.isEmpty(params)) {
                bodyObj.put("params", params);
            }

            byte[] bodyBytes = bodyObj.toString().getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL(fullUrl).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Accept-Encoding", "gzip");

            for (Map.Entry<String, String> h : headersSnapshot.entrySet()) {
                String k = h.getKey();
                String v = h.getValue();
                if (!TextUtils.isEmpty(v)) {
                    conn.setRequestProperty(canonicalHeaderName(k), v);
                }
            }
            if (!TextUtils.isEmpty(apiKey) && !headersSnapshot.containsKey("x-goog-api-key")) {
                conn.setRequestProperty("X-Goog-Api-Key", apiKey);
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
            }

            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            if (is != null) {
                try (InputStream ignored = is) {
                    byte[] drain = new byte[1024];
                    while (ignored.read(drain) > 0) {
                        // Drain cleanly for connection reuse
                    }
                }
            }
            return (code >= 200 && code < 300) ? 0 : -1;
        } catch (Throwable ignored) {
            return -1;
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static String canonicalHeaderName(String lower) {
        return switch (lower) {
            case "authorization" -> "Authorization";
            case "x-goog-api-key" -> "X-Goog-Api-Key";
            case "x-goog-authuser" -> "X-Goog-AuthUser";
            case "x-goog-pageid" -> "X-Goog-PageId";
            case "x-goog-visitor-id" -> "X-Goog-Visitor-Id";
            case "x-android-package" -> "X-Android-Package";
            case "x-android-cert" -> "X-Android-Cert";
            case "x-youtube-client-name" -> "X-YouTube-Client-Name";
            case "x-youtube-client-version" -> "X-YouTube-Client-Version";
            case "user-agent" -> "User-Agent";
            case "cookie" -> "Cookie";
            default -> lower;
        };
    }

    // =========================================================================
    // 4. Activity Lifecycle & Playlist Overlay Sync
    // =========================================================================

    private static void ensureInitialized(@Nullable Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (app != null) {
            appContextRef = new WeakReference<>(app);
        }
        if (!idsResolved) {
            try {
                Resources res = context.getResources();
                String pkg = context.getPackageName();
                if (res != null && pkg != null) {
                    appDensity = res.getDisplayMetrics().density;
                    playerPageId = res.getIdentifier("player_page", "id", pkg);
                    pivotBarId = res.getIdentifier("pivot_bar", "id", pkg);
                    int[] raw = new int[BROWSE_CONTAINER_NAMES.length];
                    int count = 0;
                    for (String name : BROWSE_CONTAINER_NAMES) {
                        int id = res.getIdentifier(name, "id", pkg);
                        if (id != 0) raw[count++] = id;
                    }
                    browseContainerIds = new int[count];
                    System.arraycopy(raw, 0, browseContainerIds, 0, count);
                    idsResolved = true;
                }
            } catch (Throwable ignored) {}
        }
        if (!prefsLoaded && app != null) {
            prefsLoaded = true;
            BG_EXECUTOR.execute(() -> loadLikeCache(app));
        }
    }

    private static void loadLikeCache(Context appCtx) {
        try {
            SharedPreferences sp = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            Set<String> liked = sp.getStringSet(PREF_LIKED_IDS, null);
            if (liked != null) {
                for (String vid : liked) {
                    if (isValidVideoId(vid)) {
                        likeStateByVideoId.putIfAbsent(vid, LIKE_STATE_LIKED);
                    }
                }
            }
            Set<String> unliked = sp.getStringSet(PREF_UNLIKED_IDS, null);
            if (unliked != null) {
                for (String vid : unliked) {
                    if (isValidVideoId(vid)) {
                        likeStateByVideoId.putIfAbsent(vid, LIKE_STATE_UNLIKED);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void persistLikeCacheAsync() {
        Context appCtx = appContextRef.get();
        if (appCtx == null) return;
        try {
            Set<String> liked = new LinkedHashSet<>();
            Set<String> unliked = new LinkedHashSet<>();
            for (Map.Entry<String, Integer> e : likeStateByVideoId.entrySet()) {
                if (e.getValue() == LIKE_STATE_LIKED && liked.size() < MAX_CACHED_PREF_IDS) {
                    liked.add(e.getKey());
                } else if (e.getValue() == LIKE_STATE_UNLIKED && unliked.size() < MAX_CACHED_PREF_IDS) {
                    unliked.add(e.getKey());
                }
            }
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putStringSet(PREF_LIKED_IDS, liked)
                    .putStringSet(PREF_UNLIKED_IDS, unliked)
                    .apply();
        } catch (Throwable ignored) {}
    }

    private static void registerActivityLifecycle(Activity activity) {
        if (lifecycleRegistered) return;
        try {
            Application app = activity.getApplication();
            if (app == null) return;
            synchronized (PlaylistLikeButtonFilter.class) {
                if (lifecycleRegistered) return;
                lifecycleRegistered = true;
            }
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity act, @Nullable Bundle savedInstanceState) {
                    if (!isMusicActivityClass(act)) return;
                    pausedActivities.remove(act);
                    trackedActivityRef = new WeakReference<>(act);
                }

                @Override public void onActivityStarted(@NonNull Activity act) {}

                @Override
                public void onActivityResumed(@NonNull Activity act) {
                    try {
                        if (!isMusicActivityClass(act)) return;
                        pausedActivities.remove(act);
                        trackedActivityRef = new WeakReference<>(act);
                        attachToActivity(act);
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

    private static void attachToActivity(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Window window = activity.getWindow();
        if (window == null || window.isFloating()) return;
        View decorView = window.getDecorView();
        if (decorView == null) return;

        ensureInitialized(activity);
        trackedDecorRef = new WeakReference<>(decorView);
        if (!hookedDecorViews.add(decorView)) {
            postUiRefresh();
            return;
        }

        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final WeakReference<View> decorRef = new WeakReference<>(decorView);
        final DecorUiState state = getDecorState(decorView);

        decorView.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Activity act = actRef.get();
            View dv = decorRef.get();
            if (act == null || dv == null || act.isFinishing() || act.isDestroyed()) return;
            if (pausedActivities.contains(act)) return;
            state.needsRescan = true;
        });

        decorView.getViewTreeObserver().addOnPreDrawListener(() -> {
            Activity act = actRef.get();
            View dv = decorRef.get();
            if (act == null || dv == null || act.isFinishing() || act.isDestroyed()) return true;
            if (pausedActivities.contains(act)) return true;
            try {
                syncOverlayForDecor(dv, state);
            } catch (Throwable ignored) {}
            return true;
        });

        decorView.post(UI_REFRESH_RUNNABLE);
    }

    private static void postUiRefresh() {
        MAIN_HANDLER.removeCallbacks(UI_REFRESH_RUNNABLE);
        MAIN_HANDLER.post(UI_REFRESH_RUNNABLE);
    }

    private static DecorUiState getDecorState(View decorView) {
        DecorUiState st = uiStatesByDecor.get(decorView);
        if (st == null) {
            st = new DecorUiState();
            uiStatesByDecor.put(decorView, st);
        }
        return st;
    }

    private static void syncOverlayForDecor(View decorView, DecorUiState state) {
        if (!decorView.isAttachedToWindow()) return;
        int screenW = decorView.getWidth();
        int screenH = decorView.getHeight();
        if (screenW <= 0 || screenH <= 0) return;

        // Hide overlay whenever Now Playing covers the browse screen
        View playerPage = (playerPageId != 0) ? decorView.findViewById(playerPageId) : null;
        if (playerPage != null && playerPage.isShown()) {
            playerPage.getLocationOnScreen(tmpLoc);
            decorView.getLocationOnScreen(tmpLoc2);
            int playerTop = tmpLoc[1] - tmpLoc2[1];
            if (playerTop < Math.round(screenH * 0.55f)) {
                hideOverlay(state);
                return;
            }
        }

        // Fast-path: reuse active playlist RecyclerView between layout changes so scroll sync is O(visible rows)
        long now = SystemClock.uptimeMillis();
        ViewGroup activeRv = state.activeRvRef.get();
        boolean rvStillValid = activeRv != null && activeRv.isAttachedToWindow() && activeRv.isShown()
                && activeRv.getWidth() >= Math.round(screenW * 0.80f)
                && activeRv.getHeight() >= Math.round(screenH * 0.22f);

        if (!rvStillValid || state.needsRescan || (now - state.lastStructureScanMs) > 450L) {
            state.needsRescan = false;
            state.lastStructureScanMs = now;

            ViewGroup browseContainer = resolveBrowseContainer(decorView, playerPage, state);
            if (browseContainer == null || !browseContainer.isShown()) {
                hideOverlay(state);
                return;
            }

            View topFragment = findTopVisibleChild(browseContainer);
            if (topFragment == null || !topFragment.isShown()) {
                hideOverlay(state);
                return;
            }

            // Never show on Search or top-level tabs without a detail/playlist Back button
            if (hasVisibleSearchInput(topFragment, 0) || !isPlaylistDetailFragment(topFragment, screenW)) {
                state.activeRvRef = new WeakReference<>(null);
                hideOverlay(state);
                return;
            }

            ViewGroup prevRv = state.activeRvRef.get();
            activeRv = findPrimaryVerticalRecyclerView(topFragment, screenW, screenH, 0);
            if (activeRv != prevRv) {
                state.adapterToTrackOffset = Integer.MIN_VALUE;
                state.minSongAdapterPos = Integer.MAX_VALUE;
            }
            state.activeRvRef = new WeakReference<>(activeRv);
            state.activeFragmentRef = new WeakReference<>(topFragment);
        }

        if (activeRv == null || !activeRv.isAttachedToWindow() || !activeRv.isShown()) {
            hideOverlay(state);
            return;
        }

        // Ensure we have parsed playlist tracks to bind to rows
        boolean hasTracks;
        synchronized (CATALOG_LOCK) {
            hasTracks = !activePlaylistTracks.isEmpty() || !tracksByNormTitle.isEmpty();
        }
        if (!hasTracks) {
            hideOverlay(state);
            return;
        }

        PlaylistLikeOverlayView overlay = ensureOverlayAttached(activeRv, state);
        if (overlay == null) {
            hideOverlay(state);
            return;
        }

        syncOverlayButtons(overlay, activeRv, decorView, playerPage, state);
    }

    private static void hideOverlay(DecorUiState state) {
        PlaylistLikeOverlayView ov = state.overlayRef.get();
        if (ov != null) {
            ov.hideAllButtons();
            if (ov.getVisibility() != View.GONE) {
                ov.setVisibility(View.GONE);
            }
        }
    }

    @Nullable
    private static PlaylistLikeOverlayView ensureOverlayAttached(ViewGroup rv, DecorUiState state) {
        ViewGroup host = findSafeOverlayHost(rv, state.activeFragmentRef.get());
        if (host == null) return null;

        PlaylistLikeOverlayView existing = state.overlayRef.get();
        if (existing != null && existing.getParent() == host) {
            return existing;
        }
        if (existing != null && existing.getParent() instanceof ViewGroup oldParent) {
            try {
                oldParent.removeView(existing);
            } catch (Throwable ignored) {}
        }

        View tagged = host.findViewWithTag(OVERLAY_TAG);
        if (tagged instanceof PlaylistLikeOverlayView ov) {
            state.overlayRef = new WeakReference<>(ov);
            return ov;
        }

        PlaylistLikeOverlayView overlay = new PlaylistLikeOverlayView(host.getContext());
        overlay.setTag(OVERLAY_TAG);
        overlay.setClickable(false);
        overlay.setFocusable(false);
        overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        try {
            host.addView(overlay, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            ));
            overlay.bringToFront();
            state.overlayRef = new WeakReference<>(overlay);
            return overlay;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Walks upward from the playlist RecyclerView to the nearest non-Litho overlay-safe container
     * (FrameLayout / CoordinatorLayout / RelativeLayout / ConstraintLayout / SwipeRefreshLayout)
     * strictly inside the active browse fragment. Never touches ComponentHost / LithoView!
     */
    @Nullable
    private static ViewGroup findSafeOverlayHost(ViewGroup rv, @Nullable View fragmentRoot) {
        ViewParent p = rv.getParent();
        int hops = 0;
        while (p instanceof ViewGroup vg && hops < 8) {
            Class<?> cls = vg.getClass();
            if (isSubclassOf(cls, "WatchWhileLayout")) break;
            if (!isLithoHost(cls) && !(vg instanceof LinearLayout)
                    && !isSubclassOf(cls, "RecyclerView")
                    && !isSubclassOf(cls, "SwipeRefreshLayout")
                    && !isSubclassOf(cls, "ViewPager")) {
                return vg;
            }
            if (vg == fragmentRoot) break;
            p = vg.getParent();
            hops++;
        }
        return null;
    }

    private static void syncOverlayButtons(
            PlaylistLikeOverlayView overlay,
            ViewGroup rv,
            View decorView,
            @Nullable View playerPage,
            DecorUiState state
    ) {
        if (!(overlay.getParent() instanceof ViewGroup host)) return;
        int hostW = host.getWidth();
        int hostH = host.getHeight();
        if (hostW <= 0 || hostH <= 0) return;

        host.getLocationOnScreen(tmpLoc);
        int hostScreenL = tmpLoc[0];
        int hostScreenT = tmpLoc[1];

        rv.getLocationOnScreen(tmpLoc2);
        int rvL = tmpLoc2[0] - hostScreenL;
        int rvT = tmpLoc2[1] - hostScreenT;
        int rvR = rvL + rv.getWidth();
        int rvB = rvT + rv.getHeight();

        // Clamp overlay bottom above miniplayer / pivot bar so buttons never draw over bottom chrome
        int bottomLimit = rvB;
        if (playerPage != null && playerPage.isShown()) {
            playerPage.getLocationOnScreen(tmpLoc3);
            int pTopInHost = tmpLoc3[1] - hostScreenT;
            if (pTopInHost > rvT && pTopInHost < bottomLimit) {
                bottomLimit = pTopInHost;
            }
        }
        View pivotBar = (pivotBarId != 0) ? decorView.findViewById(pivotBarId) : null;
        if (pivotBar != null && pivotBar.isShown()) {
            pivotBar.getLocationOnScreen(tmpLoc3);
            int pbTopInHost = tmpLoc3[1] - hostScreenT;
            if (pbTopInHost > rvT && pbTopInHost < bottomLimit) {
                bottomLimit = pbTopInHost;
            }
        }

        // Clamp overlay top below any pinned Toolbar inside the active fragment
        int topLimit = rvT;
        View frag = state.activeFragmentRef.get();
        if (frag != null) {
            View topBar = findVisibleToolbarOrAppBar(frag, 0);
            if (topBar != null && topBar.isShown()) {
                topBar.getLocationOnScreen(tmpLoc3);
                int barBottomInHost = (tmpLoc3[1] + topBar.getHeight()) - hostScreenT;
                // Only clip below a pinned/collapsed toolbar height (<= 140dp); scrolling headers move with RV
                if (topBar.getHeight() <= Math.round(dpToPx(140f))
                        && barBottomInHost > topLimit && barBottomInHost < bottomLimit) {
                    topLimit = barBottomInHost;
                }
            }
        }

        tmpClipRect.set(
                Math.max(0, rvL),
                Math.max(0, topLimit),
                Math.min(hostW, rvR),
                Math.min(hostH, bottomLimit)
        );
        if (tmpClipRect.isEmpty()) {
            overlay.hideAllButtons();
            overlay.setVisibility(View.GONE);
            return;
        }
        overlay.setViewportClip(tmpClipRect);

        int rvW = rv.getWidth();
        int minRowH = Math.round(dpToPx(44f));
        int maxRowH = Math.round(dpToPx(112f));
        int btnSize = Math.round(dpToPx(38f));
        int gapBeforeMenu = Math.round(dpToPx(2f));

        if (!activePlaylistId.equals(state.lastPlaylistId)) {
            state.lastPlaylistId = activePlaylistId;
            state.adapterToTrackOffset = Integer.MIN_VALUE;
            state.minSongAdapterPos = Integer.MAX_VALUE;
        }

        int visibleMatchedCount = 0;
        int childCount = rv.getChildCount();

        for (int i = 0; i < childCount; i++) {
            View row = rv.getChildAt(i);
            if (row == null || row.getVisibility() != View.VISIBLE) continue;

            int rowW = row.getWidth();
            int rowH = row.getHeight();
            if (rowW < Math.round(rvW * 0.82f) || rowH < minRowH || rowH > maxRowH) continue;

            row.getLocationOnScreen(tmpLoc3);
            int rowScreenL = tmpLoc3[0];
            int rowScreenT = tmpLoc3[1];
            int rowTopInHost = rowScreenT - hostScreenT;
            int rowBotInHost = rowTopInHost + rowH;
            if (rowBotInHost <= tmpClipRect.top || rowTopInHost >= tmpClipRect.bottom) continue;

            View menuBtn = findRowMenuButton(row, rowScreenL, rowScreenL + rowW, rowScreenT, rowH);
            if (menuBtn == null) continue;

            int adapterPos = getRecyclerAdapterPosition(rv, row);
            if (adapterPos >= 0 && adapterPos < state.minSongAdapterPos) {
                state.minSongAdapterPos = adapterPos;
            }
            int songOffset = -1;
            if (adapterPos >= 0) {
                if (state.adapterToTrackOffset != Integer.MIN_VALUE) {
                    songOffset = adapterPos - state.adapterToTrackOffset;
                } else if (state.minSongAdapterPos != Integer.MAX_VALUE) {
                    songOffset = adapterPos - state.minSongAdapterPos;
                }
            }

            TrackInfo track = resolveTrackForRow(row, songOffset, adapterPos, state);
            if (track == null) continue;

            menuBtn.getLocationOnScreen(tmpLoc3);
            int menuLeftInHost = tmpLoc3[0] - hostScreenL;
            int menuCenterYInHost = (tmpLoc3[1] - hostScreenT) + (menuBtn.getHeight() / 2);

            int btnRight = menuLeftInHost - gapBeforeMenu;
            int btnLeft = btnRight - btnSize;
            int btnTop = menuCenterYInHost - (btnSize / 2);
            if (btnLeft < Math.round(dpToPx(80f))) continue;

            overlay.placeButton(
                    visibleMatchedCount,
                    track,
                    isSongLiked(track.videoId),
                    btnLeft,
                    btnTop,
                    btnSize
            );
            visibleMatchedCount++;
        }

        overlay.finishFrame(visibleMatchedCount);
        int wantVis = (visibleMatchedCount > 0) ? View.VISIBLE : View.GONE;
        if (overlay.getVisibility() != wantVis) {
            overlay.setVisibility(wantVis);
        }
    }

    // =========================================================================
    // 5. Playlist Screen Detection, Row Menu Finder & Track Matcher
    // =========================================================================

    private static boolean isPlaylistDetailFragment(View fragmentRoot, int screenW) {
        // Detail/playlist screens always have a Back / Up navigation button on the top-left of their
        // Toolbar or AppBar header (unlike Home / Samples / Explore / Library top-level tabs).
        return hasVisibleBackNavigationButton(fragmentRoot, screenW, 0);
    }

    private static boolean hasVisibleBackNavigationButton(View view, int screenW, int depth) {
        if (view == null || depth > 10 || view.getVisibility() != View.VISIBLE) return false;
        Class<?> cls = view.getClass();
        if (isSubclassOf(cls, "RecyclerView") || isSubclassOf(cls, "ViewPager")) return false;

        if (isSubclassOf(cls, "Toolbar") && view instanceof ViewGroup tb) {
            for (int i = 0; i < tb.getChildCount(); i++) {
                View ch = tb.getChildAt(i);
                if (ch == null || ch.getVisibility() != View.VISIBLE) continue;
                if (isBackButtonCandidate(ch, tb, screenW, true)) return true;
            }
        }
        if (isBackButtonCandidate(view, null, screenW, false)) return true;

        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasVisibleBackNavigationButton(vg.getChildAt(i), screenW, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isBackButtonCandidate(
            View v, @Nullable ViewGroup toolbar, int screenW, boolean insideToolbar
    ) {
        if (!v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
        int maxBtnW = Math.round(dpToPx(72f));
        if (v.getWidth() > maxBtnW || v.getHeight() > maxBtnW) return false;

        CharSequence cd = v.getContentDescription();
        String cdLower = (cd != null) ? cd.toString().toLowerCase(Locale.US) : "";
        if (!cdLower.isEmpty()) {
            if (cdLower.contains("navigate up") || cdLower.equals("back")
                    || cdLower.contains("go back") || cdLower.contains("navigate back")) {
                return true;
            }
        }
        String name = getEntryNameLower(v);
        if (name.contains("back_button") || name.contains("back_navigation")
                || name.equals("navigation_button") || name.equals("up_button")) {
            return true;
        }

        // Language-agnostic fallback: Toolbar's start-edge clickable ImageButton/ImageView
        // (Home has a wide non-square logo; Explore/Library have a TextView title on the start edge)
        if (insideToolbar && toolbar != null && v instanceof ImageView && v.isClickable()) {
            int minIcon = Math.round(dpToPx(24f));
            int maxIcon = Math.round(dpToPx(64f));
            if (v.getWidth() >= minIcon && v.getWidth() <= maxIcon
                    && v.getHeight() >= minIcon && v.getHeight() <= maxIcon) {
                boolean isRtl = toolbar.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
                int startMargin = Math.round(dpToPx(24f));
                boolean atStartEdge = isRtl
                        ? (v.getRight() >= toolbar.getWidth() - startMargin)
                        : (v.getLeft() <= startMargin);
                if (atStartEdge && !isNonBackToolbarIcon(cdLower, name)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isNonBackToolbarIcon(String cdLower, String entryName) {
        return cdLower.contains("search") || cdLower.contains("cast") || cdLower.contains("account")
                || cdLower.contains("profile") || cdLower.contains("menu") || cdLower.contains("more")
                || cdLower.contains("share") || cdLower.contains("settings") || cdLower.contains("logo")
                || entryName.contains("search") || entryName.contains("cast") || entryName.contains("avatar")
                || entryName.contains("profile") || entryName.contains("logo") || entryName.contains("menu");
    }

    private static boolean hasVisibleSearchInput(View view, int depth) {
        if (view == null || depth > 8 || view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof EditText et && et.isShown()) return true;
        if (view instanceof ViewGroup vg && !isSubclassOf(vg.getClass(), "RecyclerView")) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasVisibleSearchInput(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    @Nullable
    private static ViewGroup findPrimaryVerticalRecyclerView(
            View view, int screenW, int screenH, int depth
    ) {
        if (view == null || depth > MAX_TREE_DEPTH || view.getVisibility() != View.VISIBLE) return null;
        if (OVERLAY_TAG.equals(view.getTag())) return null;
        Class<?> cls = view.getClass();
        if (cls.getName().startsWith("app.morphe.extension.")) return null;

        if (view instanceof ViewGroup vg && isSubclassOf(cls, "RecyclerView")) {
            if (vg.isShown() && vg.getWidth() >= Math.round(screenW * 0.80f)
                    && vg.getHeight() >= Math.round(screenH * 0.25f)
                    && isVerticalRecyclerView(vg)) {
                return vg;
            }
            return null;
        }

        if (view instanceof ViewGroup vg) {
            ViewGroup best = null;
            int bestArea = 0;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                ViewGroup cand = findPrimaryVerticalRecyclerView(vg.getChildAt(i), screenW, screenH, depth + 1);
                if (cand != null) {
                    int area = cand.getWidth() * cand.getHeight();
                    if (area > bestArea) {
                        bestArea = area;
                        best = cand;
                    }
                }
            }
            return best;
        }
        return null;
    }

    private static boolean isVerticalRecyclerView(ViewGroup rv) {
        try {
            Class<?> rvCls = rv.getClass();
            Method getLm = rvGetLayoutMgrCache.get(rvCls);
            if (getLm == null) {
                try {
                    getLm = rvCls.getMethod("getLayoutManager");
                } catch (Throwable ignored) {
                    getLm = MISSING_METHOD;
                }
                rvGetLayoutMgrCache.put(rvCls, getLm);
            }
            if (getLm != MISSING_METHOD) {
                Object lm = getLm.invoke(rv);
                if (lm != null) {
                    Class<?> lmCls = lm.getClass();
                    Method canVert = lmCanScrollVertCache.get(lmCls);
                    if (canVert == null) {
                        try {
                            canVert = lmCls.getMethod("canScrollVertically");
                        } catch (Throwable ignored) {
                            canVert = MISSING_METHOD;
                        }
                        lmCanScrollVertCache.put(lmCls, canVert);
                    }
                    if (canVert != MISSING_METHOD) {
                        Object res = canVert.invoke(lm);
                        if (res instanceof Boolean b) return b;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return rv.getHeight() >= Math.round(dpToPx(240f));
    }

    /**
     * Locates the 3-dot overflow menu button anchored at the right edge of a song row
     * (works for both Litho ComponentHost menu nodes and XML @id/contextual_menu_anchor).
     */
    @Nullable
    private static View findRowMenuButton(
            View row, int rowScreenL, int rowScreenR, int rowScreenT, int rowH
    ) {
        int minW = Math.round(dpToPx(22f));
        int maxW = Math.round(dpToPx(68f));
        int minH = Math.round(dpToPx(22f));
        int rightTol = Math.round(dpToPx(28f));

        BestMenuHolder holder = new BestMenuHolder();
        scanForMenuButton(row, row, rowScreenL, rowScreenR, rowScreenT, rowH, minW, maxW, minH, rightTol, 0, holder);
        return holder.best;
    }

    private static void scanForMenuButton(
            View view,
            View rowRoot,
            int rowScreenL,
            int rowScreenR,
            int rowScreenT,
            int rowH,
            int minW,
            int maxW,
            int minH,
            int rightTol,
            int depth,
            BestMenuHolder holder
    ) {
        if (view == null || depth > 8 || view.getVisibility() != View.VISIBLE) return;
        if (view != rowRoot && view.isShown()) {
            int w = view.getWidth();
            int h = view.getHeight();
            if (w >= minW && w <= maxW && h >= minH && h <= rowH + Math.round(dpToPx(8f))) {
                view.getLocationOnScreen(tmpLoc3);
                int vL = tmpLoc3[0];
                int vR = vL + w;
                if (vR >= rowScreenR - rightTol && vL > rowScreenL + (rowScreenR - rowScreenL) / 2) {
                    int score = 0;
                    String name = getEntryNameLower(view);
                    if (name.contains("menu") || name.contains("overflow")) score += 80;
                    CharSequence cd = view.getContentDescription();
                    if (cd != null) {
                        String lower = cd.toString().toLowerCase(Locale.US);
                        if (lower.contains("menu") || lower.contains("more") || lower.contains("action")
                                || lower.contains("options")) {
                            score += 70;
                        }
                    }
                    if (view.isClickable()) score += 45;
                    if (view instanceof ImageView) score += 20;
                    // Prefer the clickable wrapper (36-48dp) over its inner 24dp ImageView
                    if (view.isClickable() && w >= Math.round(dpToPx(32f))) score += 25;
                    // Favor rightmost position
                    score += Math.max(0, 20 - (rowScreenR - vR) / 4);

                    if (score > holder.score) {
                        holder.score = score;
                        holder.best = view;
                    }
                }
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                scanForMenuButton(
                        vg.getChildAt(i), rowRoot, rowScreenL, rowScreenR, rowScreenT, rowH,
                        minW, maxW, minH, rightTol, depth + 1, holder
                );
            }
        }
    }

    @Nullable
    private static TrackInfo resolveTrackForRow(
            View row, int songOffset, int adapterPos, DecorUiState state
    ) {
        List<String> rowTexts = extractRowTexts(row);
        String combinedNorm = "";
        if (!rowTexts.isEmpty()) {
            StringBuilder sb = new StringBuilder(96);
            for (String s : rowTexts) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(s);
            }
            combinedNorm = normalizeText(sb.toString());
        }

        synchronized (CATALOG_LOCK) {
            // 1. Exact or contained title match in the active playlist first
            if (!combinedNorm.isEmpty()) {
                TrackInfo bestActive = findBestTextMatch(activePlaylistTracks, rowTexts, combinedNorm);
                if (bestActive != null) {
                    if (adapterPos >= 0) {
                        int idx = activePlaylistTracks.indexOf(bestActive);
                        if (idx >= 0) {
                            state.adapterToTrackOffset = adapterPos - idx;
                        }
                    }
                    return bestActive;
                }

                // 2. Fallback to global normalized title index
                for (String raw : rowTexts) {
                    String norm = normalizeText(raw);
                    if (norm.length() < 2) continue;
                    List<TrackInfo> candidates = tracksByNormTitle.get(norm);
                    if (candidates != null && !candidates.isEmpty()) {
                        if (candidates.size() == 1) return candidates.get(0);
                        TrackInfo disambiguated = findBestTextMatch(candidates, rowTexts, combinedNorm);
                        if (disambiguated != null) return disambiguated;
                        return candidates.get(0);
                    }
                }
            }

            // 3. Ordered positional fallback inside the active playlist (handles symbols / emoji titles)
            if (songOffset >= 0 && songOffset < activePlaylistTracks.size()) {
                return activePlaylistTracks.get(songOffset);
            }
        }
        return null;
    }

    @Nullable
    private static TrackInfo findBestTextMatch(
            List<TrackInfo> candidates, List<String> rowTexts, String combinedNorm
    ) {
        TrackInfo best = null;
        int bestScore = 0;

        for (TrackInfo t : candidates) {
            if (t.normTitle.isEmpty()) continue;
            int score = 0;

            for (String raw : rowTexts) {
                String n = normalizeText(raw);
                if (n.equals(t.normTitle)) {
                    score = Math.max(score, 100);
                } else if (n.startsWith(t.normTitle + " ") || (t.normTitle.length() >= 4 && n.contains(t.normTitle))) {
                    score = Math.max(score, 75);
                }
            }
            if (score == 0 && t.normTitle.length() >= 3 && combinedNorm.contains(t.normTitle)) {
                score = 65;
            }
            if (score == 0) continue;

            // Bonus when subtitle/artist also matches (disambiguates duplicate song titles!)
            if (!t.normSubtitle.isEmpty()) {
                String[] tokens = t.normSubtitle.split(" ");
                int matchedTokens = 0;
                for (String tok : tokens) {
                    if (tok.length() >= 3 && combinedNorm.contains(tok)) {
                        matchedTokens++;
                    }
                }
                score += Math.min(35, matchedTokens * 12);
            }
            // Prefer longer title matches over short substring collisions
            score += Math.min(15, t.normTitle.length());

            if (score > bestScore) {
                bestScore = score;
                best = t;
            }
        }
        return (bestScore >= 65) ? best : null;
    }

    private static List<String> extractRowTexts(View row) {
        List<String> out = new ArrayList<>(6);
        collectRowTextsRec(row, 0, out);
        return out;
    }

    private static void collectRowTextsRec(View view, int depth, List<String> out) {
        if (view == null || depth > 8 || view.getVisibility() != View.VISIBLE || out.size() >= 12) return;

        CharSequence cd = view.getContentDescription();
        if (cd != null && cd.length() > 0) {
            String s = cd.toString().trim();
            if (!isMenuContentDescription(s) && !out.contains(s)) {
                out.add(s);
                // Split comma/bullet separated accessibility descriptions (e.g. "Song Title, Artist, 3:20")
                String[] parts = s.split("[,•·\\n]");
                if (parts.length > 1) {
                    for (String part : parts) {
                        String p = part.trim();
                        if (p.length() >= 2 && !out.contains(p) && out.size() < 12) {
                            out.add(p);
                        }
                    }
                }
            }
        }

        if (view instanceof TextView tv) {
            CharSequence txt = tv.getText();
            if (txt != null && txt.length() > 0) {
                String s = txt.toString().trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        }

        if (isLithoHost(view.getClass())) {
            extractLithoHostTexts(view, out);
        }

        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectRowTextsRec(vg.getChildAt(i), depth + 1, out);
            }
        }
    }

    private static void extractLithoHostTexts(View host, List<String> out) {
        if (out.size() >= 12) return;
        Class<?> cls = host.getClass();

        // Strategy A: ComponentHost.getTextContent().getTextItems()
        try {
            Method getTc = getTextContentCache.get(cls);
            if (getTc == null) {
                try {
                    getTc = cls.getMethod("getTextContent");
                } catch (Throwable ignored) {
                    getTc = MISSING_METHOD;
                }
                getTextContentCache.put(cls, getTc);
            }
            if (getTc != MISSING_METHOD) {
                Object tc = getTc.invoke(host);
                if (tc != null) {
                    Class<?> tcCls = tc.getClass();
                    Method getItems = getTextItemsCache.get(tcCls);
                    if (getItems == null) {
                        try {
                            getItems = tcCls.getMethod("getTextItems");
                        } catch (Throwable ignored) {
                            getItems = MISSING_METHOD;
                        }
                        getTextItemsCache.put(tcCls, getItems);
                    }
                    if (getItems != MISSING_METHOD) {
                        Object items = getItems.invoke(tc);
                        if (items instanceof List<?> list) {
                            for (Object item : list) {
                                if (item instanceof CharSequence cs && cs.length() > 0) {
                                    String s = cs.toString().trim();
                                    if (!s.isEmpty() && !out.contains(s) && out.size() < 12) {
                                        out.add(s);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Strategy B: ComponentHost.getDrawables() -> TextDrawable.getText()
        if (out.size() < 4) {
            try {
                Method getDr = getDrawablesCache.get(cls);
                if (getDr == null) {
                    try {
                        getDr = cls.getMethod("getDrawables");
                    } catch (Throwable ignored) {
                        getDr = MISSING_METHOD;
                    }
                    getDrawablesCache.put(cls, getDr);
                }
                if (getDr != MISSING_METHOD) {
                    Object drs = getDr.invoke(host);
                    if (drs instanceof List<?> list) {
                        for (Object d : list) {
                            if (d == null) continue;
                            Class<?> dCls = d.getClass();
                            Method getText = drawableGetTextCache.get(dCls);
                            if (getText == null) {
                                try {
                                    getText = dCls.getMethod("getText");
                                } catch (Throwable ignored) {
                                    getText = MISSING_METHOD;
                                }
                                drawableGetTextCache.put(dCls, getText);
                            }
                            if (getText != MISSING_METHOD) {
                                Object t = getText.invoke(d);
                                if (t instanceof CharSequence cs && cs.length() > 0) {
                                    String s = cs.toString().trim();
                                    if (!s.isEmpty() && !out.contains(s) && out.size() < 12) {
                                        out.add(s);
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static boolean isMenuContentDescription(String s) {
        String lower = s.toLowerCase(Locale.US);
        return lower.equals("more") || lower.equals("menu") || lower.equals("more options")
                || lower.equals("action menu") || lower.startsWith("more actions")
                || lower.startsWith("more options");
    }

    private static int getRecyclerAdapterPosition(ViewGroup rv, View child) {
        try {
            Class<?> cls = rv.getClass();
            Method m = rvAdapterPosCache.get(cls);
            if (m == null) {
                try {
                    m = cls.getMethod("getChildAdapterPosition", View.class);
                } catch (Throwable ignored) {
                    m = MISSING_METHOD;
                }
                rvAdapterPosCache.put(cls, m);
            }
            if (m != MISSING_METHOD) {
                Object res = m.invoke(rv, child);
                if (res instanceof Integer pos) return pos;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    // =========================================================================
    // 6. Lightweight Pooled Overlay & Native Material Thumbs-Up Button View
    // =========================================================================

    private static final class PlaylistLikeOverlayView extends FrameLayout {
        private final List<LikeButtonView> pool = new ArrayList<>(16);
        private final Rect clipRect = new Rect();
        private boolean hasClip = false;

        PlaylistLikeOverlayView(Context context) {
            super(context);
            setWillNotDraw(true);
            setClipChildren(true);
            setClipToPadding(false);
        }

        void setViewportClip(Rect rect) {
            if (!hasClip || !clipRect.equals(rect)) {
                clipRect.set(rect);
                hasClip = true;
                setClipBounds(new Rect(clipRect));
            }
        }

        void placeButton(
                int index, TrackInfo track, boolean liked, int left, int top, int sizePx
        ) {
            LikeButtonView btn;
            if (index < pool.size()) {
                btn = pool.get(index);
            } else {
                btn = new LikeButtonView(getContext());
                pool.add(btn);
                addView(btn, new LayoutParams(sizePx, sizePx));
            }
            btn.bind(track, liked);
            if (btn.getVisibility() != View.VISIBLE) {
                btn.setVisibility(View.VISIBLE);
            }
            if (btn.getWidth() != sizePx || btn.getHeight() != sizePx) {
                int spec = MeasureSpec.makeMeasureSpec(sizePx, MeasureSpec.EXACTLY);
                btn.measure(spec, spec);
                btn.layout(0, 0, sizePx, sizePx);
            }
            if (Math.abs(btn.getTranslationX() - left) > 0.5f) {
                btn.setTranslationX(left);
            }
            if (Math.abs(btn.getTranslationY() - top) > 0.5f) {
                btn.setTranslationY(top);
            }
        }

        void finishFrame(int activeCount) {
            for (int i = activeCount; i < pool.size(); i++) {
                LikeButtonView btn = pool.get(i);
                if (btn.getVisibility() != View.GONE) {
                    btn.setVisibility(View.GONE);
                    btn.clearBinding();
                }
            }
        }

        void hideAllButtons() {
            finishFrame(0);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            // Block touches on buttons visually clipped behind Toolbar / Miniplayer
            if (hasClip && ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                if (!clipRect.contains(Math.round(ev.getX()), Math.round(ev.getY()))) {
                    return false;
                }
            }
            return super.dispatchTouchEvent(ev);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            // Never consume touches outside our active LikeButtonView children
            return false;
        }
    }

    private static final class LikeButtonView extends View {
        private static final int COLOR_UNLIKED = 0xB8FFFFFF;
        private static final int COLOR_LIKED = 0xFFFFFFFF;
        private static final int COLOR_RIPPLE = 0x33FFFFFF;
        private static final OvershootInterpolator SPRING_INTERP = new OvershootInterpolator(2.4f);

        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path iconPath = new Path();
        private final Path scaledPath = new Path();
        private final Matrix scaleMatrix = new Matrix();

        @Nullable String boundVideoId = null;
        @Nullable private TrackInfo boundTrack = null;
        private boolean liked = false;
        private int lastDrawnSize = 0;

        LikeButtonView(Context context) {
            super(context);
            setClickable(true);
            setFocusable(true);

            ShapeDrawable mask = new ShapeDrawable(new OvalShape());
            mask.getPaint().setColor(Color.WHITE);
            setBackground(new RippleDrawable(ColorStateList.valueOf(COLOR_RIPPLE), null, mask));

            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(COLOR_LIKED);

            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setColor(COLOR_UNLIKED);

            buildThumbsUpUnitPath(iconPath);

            setOnClickListener(v -> {
                TrackInfo tr = boundTrack;
                if (tr != null) {
                    toggleSongLike(getContext(), tr, this);
                }
            });
        }

        void bind(TrackInfo track, boolean isLiked) {
            this.boundTrack = track;
            this.boundVideoId = track.videoId;
            if (this.liked != isLiked) {
                this.liked = isLiked;
                invalidate();
            }
            String desc = (isLiked ? "Unlike " : "Like ") + track.title;
            if (!TextUtils.equals(desc, getContentDescription())) {
                setContentDescription(desc);
            }
        }

        void clearBinding() {
            this.boundTrack = null;
            this.boundVideoId = null;
        }

        void setLiked(boolean isLiked, boolean animate) {
            this.liked = isLiked;
            if (boundTrack != null) {
                setContentDescription((isLiked ? "Unlike " : "Like ") + boundTrack.title);
            }
            invalidate();
            if (animate) {
                animate().cancel();
                setScaleX(0.78f);
                setScaleY(0.78f);
                animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(220L)
                        .setInterpolator(SPRING_INTERP)
                        .start();
            }
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            int minSide = Math.min(w, h);
            if (minSide != lastDrawnSize) {
                lastDrawnSize = minSide;
                float iconPx = dpToPx(19f);
                float scale = iconPx / 24f;
                float tx = (w - iconPx) * 0.5f;
                float ty = (h - iconPx) * 0.5f;
                scaleMatrix.reset();
                scaleMatrix.setScale(scale, scale);
                scaleMatrix.postTranslate(tx, ty);
                iconPath.transform(scaleMatrix, scaledPath);
                strokePaint.setStrokeWidth(Math.max(1.5f, dpToPx(1.75f)));
            }

            if (liked) {
                canvas.drawPath(scaledPath, fillPaint);
            } else {
                canvas.drawPath(scaledPath, strokePaint);
            }
        }

        /**
         * Builds a clean Material-style Thumbs-Up vector inside a 24x24 viewport matching
         * YouTube Music's Now Playing like icon proportions.
         */
        private static void buildThumbsUpUnitPath(Path path) {
            path.reset();
            // Left cuff
            path.addRoundRect(2.5f, 10.2f, 6.2f, 20.5f, 1.1f, 1.1f, Path.Direction.CW);
            // Hand + raised thumb silhouette
            path.moveTo(8.5f, 10.4f);
            path.lineTo(13.1f, 3.6f);
            path.cubicTo(13.6f, 2.9f, 14.7f, 2.9f, 15.2f, 3.6f);
            path.cubicTo(15.7f, 4.3f, 15.6f, 5.4f, 15.2f, 6.5f);
            path.lineTo(14.3f, 9.2f);
            path.lineTo(19.4f, 9.2f);
            path.cubicTo(20.7f, 9.2f, 21.6f, 10.4f, 21.3f, 11.7f);
            path.lineTo(19.9f, 18.4f);
            path.cubicTo(19.6f, 19.6f, 18.6f, 20.5f, 17.3f, 20.5f);
            path.lineTo(10.0f, 20.5f);
            path.cubicTo(9.1f, 20.5f, 8.5f, 19.8f, 8.5f, 18.9f);
            path.close();
        }
    }

    // =========================================================================
    // 7. Wire-Format Protobuf, EntityKey & General Helpers
    // =========================================================================

    @Nullable
    private static String tryExtractVideoIdFromEntityKey(String rawKey) {
        if (rawKey.length() < 12 || rawKey.length() > 96) return null;
        try {
            String key = rawKey.contains("%")
                    ? URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name())
                    : rawKey;
            byte[] decoded = Base64.decode(key, Base64.DEFAULT | Base64.URL_SAFE);
            if (decoded == null || decoded.length < 13 || decoded.length > 64) return null;

            // EntityKey protobuf typically encodes field 2 = videoId (11 ASCII chars)
            // and field 3 = entityType varint (e.g. 31 / 62 / etc.).
            int pos = 0;
            String foundVid = null;
            boolean hasTypeVarint = false;
            while (pos < decoded.length) {
                long tagVal = readVarint(decoded, pos, decoded.length);
                if (tagVal <= 0) break;
                int np = nextVarintPos(decoded, pos, decoded.length);
                if (np < 0) break;
                pos = np;
                int fNum = (int) (tagVal >>> 3);
                int wt = (int) (tagVal & 0x7);
                if (wt == 0) {
                    long val = readVarint(decoded, pos, decoded.length);
                    int n2 = nextVarintPos(decoded, pos, decoded.length);
                    if (n2 < 0) break;
                    pos = n2;
                    if (fNum == 3 && val > 0 && val < 10000) {
                        hasTypeVarint = true;
                    }
                } else if (wt == 2) {
                    long len = readVarint(decoded, pos, decoded.length);
                    int n2 = nextVarintPos(decoded, pos, decoded.length);
                    if (n2 < 0 || len < 0 || n2 + len > decoded.length) break;
                    if (len == 11 && isLikelyUtf8Text(decoded, n2, n2 + 11)) {
                        String cand = new String(decoded, n2, 11, StandardCharsets.UTF_8);
                        if (isValidVideoId(cand)) {
                            foundVid = cand;
                        }
                    }
                    pos = n2 + (int) len;
                } else {
                    break;
                }
            }
            return (foundVid != null && hasTypeVarint) ? foundVid : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static String tryReadSingleFieldVideoId(byte[] data, int start, int end) {
        int pos = start;
        while (pos < end) {
            long tagVal = readVarint(data, pos, end);
            if (tagVal <= 0) return null;
            int np = nextVarintPos(data, pos, end);
            if (np < 0 || np > end) return null;
            pos = np;
            int fNum = (int) (tagVal >>> 3);
            int wt = (int) (tagVal & 0x7);
            if (wt == 2) {
                long len = readVarint(data, pos, end);
                int n2 = nextVarintPos(data, pos, end);
                if (n2 < 0 || len < 0 || n2 + len > end) return null;
                if (fNum == 1 && len == 11 && isLikelyUtf8Text(data, n2, n2 + 11)) {
                    String s = new String(data, n2, 11, StandardCharsets.UTF_8);
                    if (isValidVideoId(s)) return s;
                }
                pos = n2 + (int) len;
            } else if (wt == 0) {
                int n2 = nextVarintPos(data, pos, end);
                if (n2 < 0) return null;
                pos = n2;
            } else if (wt == 1) {
                pos += 8;
            } else if (wt == 5) {
                pos += 4;
            } else {
                return null;
            }
        }
        return null;
    }

    private static boolean isValidVideoId(@Nullable String s) {
        if (s == null || s.length() != 11) return false;
        if (!VIDEO_ID_PATTERN.matcher(s).matches()) return false;
        // Reject obvious English/all-lowercase UI words of length 11 (e.g. "placeholder")
        boolean hasDigitOrUpperOrSym = false;
        for (int i = 0; i < 11; i++) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || c == '_' || c == '-') {
                hasDigitOrUpperOrSym = true;
                break;
            }
        }
        return hasDigitOrUpperOrSym;
    }

    private static boolean isLikelyPlaylistId(@Nullable String s) {
        if (s == null || s.length() < 2 || s.length() > 128) return false;
        if ("LM".equals(s) || "LL".equals(s) || "WL".equals(s)) return true;
        return s.startsWith("PL") || s.startsWith("RD") || s.startsWith("OLAK")
                || s.startsWith("VL") || s.startsWith("UU") || s.startsWith("FL");
    }

    private static boolean isNonTitleUiString(String s, String lower) {
        if (s.length() > 140) return true;
        if (s.startsWith("http://") || s.startsWith("https://") || s.startsWith("//")) return true;
        if (s.startsWith("FEmusic") || s.startsWith("VL") || s.startsWith("PL")
                || s.startsWith("RDCLAK") || s.startsWith("OLAK") || s.startsWith("MPREb")) {
            return true;
        }
        if (DURATION_PATTERN.matcher(s).matches()) return true;
        if (s.matches("^\\d{1,4}$")) return true;
        if (s.contains("/") && !s.contains(" ")) return true;
        if (s.indexOf('_') >= 0 && !s.contains(" ")) return true;
        if (isValidVideoId(s) && !s.contains(" ")) return true;
        if (s.length() >= 20 && !s.contains(" ") && s.matches("^[A-Za-z0-9_+=/%-]+$")) return true;
        return lower.equals("song") || lower.equals("video") || lower.equals("episode")
                || lower.equals("play") || lower.equals("shuffle") || lower.equals("save")
                || lower.equals("download") || lower.equals("share") || lower.equals("start radio")
                || lower.equals("play next") || lower.equals("add to queue")
                || lower.equals("add to playlist") || lower.equals("go to album")
                || lower.equals("go to artist") || lower.equals("remove from playlist")
                || lower.equals("explicit") || lower.equals("e") || lower.equals("•")
                || lower.equals("·") || lower.equals("music_list_item")
                || lower.startsWith("music_") || lower.startsWith("ytm_");
    }

    private static boolean isLikelyUtf8Text(byte[] data, int start, int end) {
        if (end <= start) return false;
        int i = start;
        while (i < end) {
            int b = data[i] & 0xFF;
            if (b < 0x20) {
                if (b != '\n' && b != '\r' && b != '\t') return false;
                i++;
            } else if (b < 0x7F) {
                i++;
            } else if ((b & 0xE0) == 0xC0) {
                if (i + 1 >= end || (data[i + 1] & 0xC0) != 0x80) return false;
                i += 2;
            } else if ((b & 0xF0) == 0xE0) {
                if (i + 2 >= end || (data[i + 1] & 0xC0) != 0x80 || (data[i + 2] & 0xC0) != 0x80) return false;
                i += 3;
            } else if ((b & 0xF8) == 0xF0) {
                if (i + 3 >= end || (data[i + 1] & 0xC0) != 0x80
                        || (data[i + 2] & 0xC0) != 0x80 || (data[i + 3] & 0xC0) != 0x80) return false;
                i += 4;
            } else {
                return false;
            }
        }
        return true;
    }

    private static boolean isLikelyDisplayUtf8(byte[] data, int start, int end) {
        if (end <= start) return false;
        // Song titles/artists never start with raw ASCII control bytes like 0x0A (protobuf field 1 tag)
        if ((data[start] & 0xFF) < 0x20) return false;
        if (!isLikelyUtf8Text(data, start, end)) return false;
        boolean hasLetterOrDigit = false;
        for (int i = start; i < end; i++) {
            int b = data[i] & 0xFF;
            if (b >= 0x80 || (b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9')) {
                hasLetterOrDigit = true;
                break;
            }
        }
        return hasLetterOrDigit;
    }

    /**
     * Checks whether [start, end) parses cleanly from start to exact end as a valid protobuf
     * message with at least one length-delimited field, catching rare nested messages whose wire
     * bytes happen to fall in the printable ASCII range.
     */
    private static boolean isValidProtobufMessage(byte[] data, int start, int end) {
        if (end - start < 4) return false;
        int pos = start;
        int fields = 0;
        int lenDelimFields = 0;
        while (pos < end) {
            long tagVal = readVarint(data, pos, end);
            if (tagVal <= 0) return false;
            int np = nextVarintPos(data, pos, end);
            if (np < 0 || np > end) return false;
            pos = np;
            int fNum = (int) (tagVal >>> 3);
            int wt = (int) (tagVal & 0x7);
            if (fNum <= 0 || fNum > 536_870_911) return false;
            fields++;
            switch (wt) {
                case 0 -> {
                    int n2 = nextVarintPos(data, pos, end);
                    if (n2 < 0 || n2 > end) return false;
                    pos = n2;
                }
                case 1 -> {
                    if (pos + 8 > end) return false;
                    pos += 8;
                }
                case 5 -> {
                    if (pos + 4 > end) return false;
                    pos += 4;
                }
                case 2 -> {
                    long lenLong = readVarint(data, pos, end);
                    int n2 = nextVarintPos(data, pos, end);
                    if (n2 < 0 || lenLong < 0 || lenLong > (end - n2)) return false;
                    pos = n2 + (int) lenLong;
                    lenDelimFields++;
                }
                default -> {
                    return false;
                }
            }
        }
        return pos == end && fields >= 1 && lenDelimFields >= 1;
    }

    private static long readVarint(byte[] data, int pos, int end) {
        long res = 0L;
        int shift = 0;
        while (pos < end && shift < 64) {
            int b = data[pos++] & 0xFF;
            res |= ((long) (b & 0x7F)) << shift;
            if ((b & 0x80) == 0) return res;
            shift += 7;
        }
        return -1L;
    }

    private static int nextVarintPos(byte[] data, int pos, int end) {
        int count = 0;
        while (pos < end && count < 10) {
            int b = data[pos++] & 0xFF;
            if ((b & 0x80) == 0) return pos;
            count++;
        }
        return -1;
    }

    private static String normalizeText(@Nullable String s) {
        if (s == null || s.isEmpty()) return "";
        String cleaned = NON_ALNUM_PATTERN.matcher(s.toLowerCase(Locale.US)).replaceAll(" ");
        return WHITESPACE_PATTERN.matcher(cleaned).replaceAll(" ").trim();
    }

    @Nullable
    private static ViewGroup resolveBrowseContainer(
            View decorView, @Nullable View playerPage, DecorUiState state
    ) {
        ViewGroup cached = state.browseContainerRef.get();
        if (cached != null && cached.isAttachedToWindow()) return cached;
        for (int id : browseContainerIds) {
            View found = decorView.findViewById(id);
            if (found instanceof ViewGroup vg) {
                state.browseContainerRef = new WeakReference<>(vg);
                return vg;
            }
        }
        if (playerPage != null && playerPage.getParent() instanceof ViewGroup wwl
                && isSubclassOf(wwl.getClass(), "WatchWhileLayout")) {
            ViewGroup best = null;
            int bestArea = 0;
            for (int i = 0; i < wwl.getChildCount(); i++) {
                View c = wwl.getChildAt(i);
                if (!(c instanceof ViewGroup vg) || c == playerPage) continue;
                if (pivotBarId != 0 && c.getId() == pivotBarId) continue;
                if (c.getClass().getName().startsWith("app.morphe.extension.")) continue;
                int area = vg.getWidth() * vg.getHeight();
                if (area > bestArea) {
                    bestArea = area;
                    best = vg;
                }
            }
            if (best != null) {
                state.browseContainerRef = new WeakReference<>(best);
                return best;
            }
        }
        return null;
    }

    @Nullable
    private static View findTopVisibleChild(ViewGroup vg) {
        for (int i = vg.getChildCount() - 1; i >= 0; i--) {
            View c = vg.getChildAt(i);
            if (c != null && c.getVisibility() == View.VISIBLE) return c;
        }
        return null;
    }

    @Nullable
    private static View findVisibleToolbarOrAppBar(View view, int depth) {
        if (view == null || depth > 7 || view.getVisibility() != View.VISIBLE) return null;
        Class<?> cls = view.getClass();
        if (isSubclassOf(cls, "Toolbar") || isSubclassOf(cls, "AppBarLayout")) {
            return view;
        }
        if (view instanceof ViewGroup vg && !isSubclassOf(cls, "RecyclerView")) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findVisibleToolbarOrAppBar(vg.getChildAt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean isLithoHost(Class<?> cls) {
        return isSubclassOf(cls, "ComponentHost") || isSubclassOf(cls, "LithoView");
    }

    private static boolean isSubclassOf(Class<?> cls, String simpleName) {
        Map<String, Boolean> map = classHierarchyCache.get(cls);
        if (map != null) {
            Boolean cached = map.get(simpleName);
            if (cached != null) return cached;
        } else {
            map = new HashMap<>(8);
            classHierarchyCache.put(cls, map);
        }
        boolean matched = false;
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            if (simpleName.equals(cur.getSimpleName())) {
                matched = true;
                break;
            }
        }
        map.put(simpleName, matched);
        return matched;
    }

    private static String getEntryNameLower(View v) {
        int id = v.getId();
        if (id == View.NO_ID || id == 0) return "";
        String cached = entryNameCache.get(id);
        if (cached != null) return cached;
        String resolved = "";
        try {
            Resources res = v.getResources();
            if (res != null) {
                String name = res.getResourceEntryName(id);
                if (name != null) resolved = name.toLowerCase(Locale.US);
            }
        } catch (Throwable ignored) {}
        if (entryNameCache.size() >= MAX_ENTRY_NAME_CACHE) {
            entryNameCache.clear();
        }
        entryNameCache.put(id, resolved);
        return resolved;
    }

    private static String resolveAppVersion(Context appCtx) {
        if (!TextUtils.isEmpty(cachedAppVersion)) return cachedAppVersion;
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            if (pi != null && !TextUtils.isEmpty(pi.versionName)) {
                cachedAppVersion = pi.versionName;
                return cachedAppVersion;
            }
        } catch (Throwable ignored) {}
        return "9.49.51";
    }

    @Nullable
    private static Activity resolveActivity(@Nullable Context ctx) {
        int hops = 0;
        while (ctx instanceof ContextWrapper && hops < 12) {
            if (ctx instanceof Activity act) return act;
            ctx = ((ContextWrapper) ctx).getBaseContext();
            hops++;
        }
        return null;
    }

    private static boolean isNonMainActivity(@Nullable Activity activity) {
        if (activity == null) return true;
        String name = activity.getClass().getName().toLowerCase(Locale.US);
        return name.contains("settings") || name.contains("preference")
                || name.contains("license") || name.contains("legal")
                || name.contains("signin") || name.contains("auth");
    }

    private static boolean isMusicActivityClass(@Nullable Activity activity) {
        if (activity == null || isNonMainActivity(activity)) return false;
        if (activity == trackedActivityRef.get()) return true;
        String name = activity.getClass().getName();
        return name.endsWith(".MusicActivity") || name.contains("MusicActivity");
    }

    private static float dpToPx(float dp) {
        float d = (appDensity > 0f) ? appDensity : Resources.getSystem().getDisplayMetrics().density;
        return dp * d;
    }

    // =========================================================================
    // 8. Data Holders
    // =========================================================================

    private static final class CaptureBuffer {
        @Nullable final String url;
        final ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        WeakReference<ByteBuffer> lastBufferRef = new WeakReference<>(null);
        int lastPosition = 0;
        boolean overflowed = false;

        CaptureBuffer(@Nullable String url) {
            this.url = url;
        }
    }

    private static final class TrackCandidate {
        final String videoId;
        final String title;
        final String subtitle;
        final String playlistId;
        final int inlineLikeHint;
        final String likeParams;
        final String removeLikeParams;

        TrackCandidate(
                String videoId, String title, String subtitle, String playlistId,
                int inlineLikeHint, String likeParams, String removeLikeParams
        ) {
            this.videoId = videoId;
            this.title = title;
            this.subtitle = subtitle;
            this.playlistId = playlistId;
            this.inlineLikeHint = inlineLikeHint;
            this.likeParams = likeParams;
            this.removeLikeParams = removeLikeParams;
        }
    }

    private static final class TrackInfo {
        final String videoId;
        final String title;
        final String subtitle;
        final String normTitle;
        final String normSubtitle;
        final String likeParams;
        final String removeLikeParams;

        TrackInfo(
                String videoId, String title, String subtitle,
                String normTitle, String normSubtitle,
                String likeParams, String removeLikeParams
        ) {
            this.videoId = videoId;
            this.title = title;
            this.subtitle = subtitle;
            this.normTitle = normTitle;
            this.normSubtitle = normSubtitle;
            this.likeParams = likeParams;
            this.removeLikeParams = removeLikeParams;
        }
    }

    private static final class ParseBatch {
        final List<TrackCandidate> tracks = new ArrayList<>(32);
        final Set<String> seenTrackVideoIds = new HashSet<>(64);
        final Map<String, Integer> entityLikeStates = new HashMap<>(64);
        final Map<String, Integer> playlistIdCounts = new HashMap<>(4);
        final Map<String, String> videoIdToPlaylistId = new HashMap<>(64);
        final Map<String, String> likeParamsByVideoId = new HashMap<>(64);
        final Map<String, String> removeLikeParamsByVideoId = new HashMap<>(64);
        boolean hasLikedMusicMarker = false;
    }

    private static final class BestMenuHolder {
        @Nullable View best = null;
        int score = 0;
    }

    private static final class DecorUiState {
        boolean needsRescan = true;
        long lastStructureScanMs = 0L;
        String lastPlaylistId = "";
        int adapterToTrackOffset = Integer.MIN_VALUE;
        int minSongAdapterPos = Integer.MAX_VALUE;
        WeakReference<ViewGroup> browseContainerRef = new WeakReference<>(null);
        WeakReference<View> activeFragmentRef = new WeakReference<>(null);
        WeakReference<ViewGroup> activeRvRef = new WeakReference<>(null);
        WeakReference<PlaylistLikeOverlayView> overlayRef = new WeakReference<>(null);
    }
}
