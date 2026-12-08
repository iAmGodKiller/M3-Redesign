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
import android.text.Layout;
import android.text.TextUtils;
import android.util.Base64;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.animation.OvershootInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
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
import java.lang.reflect.Field;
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
    private static final int MAX_PROTO_DEPTH = 32;
    private static final int MAX_TREE_DEPTH = 28;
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

    // In-flight Cronet response capture buffers & callback -> URL mapping
    private static final Object STREAM_LOCK = new Object();
    private static final Map<Object, CaptureBuffer> activeBuffers = new WeakHashMap<>();
    private static final Map<Object, String> urlByCallback = new WeakHashMap<>();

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

    private static final Map<Class<?>, Field[]> textLayoutFieldsCache =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Field[] NO_FIELDS = new Field[0];

    private static final int[] tmpLoc = new int[2];
    private static final int[] tmpLoc2 = new int[2];
    private static final int[] tmpLoc3 = new int[2];
    private static final Rect tmpClipRect = new Rect();
    private static final Rect tmpA11yRect = new Rect();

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

    public static void onCronetNewRequest(@Nullable String url, @Nullable Object callback) {
        if (url == null) return;
        try {
            if (url.contains("/youtubei/v1/")) {
                captureUrlMetadata(url);
            }
            if (callback != null && isInterestingInnerTubeUrl(url)) {
                synchronized (STREAM_LOCK) {
                    urlByCallback.put(callback, url);
                }
            }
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
                // an InnerTube-exclusive signature header or YouTube Music User-Agent so GMS/Phenotype
                // requests never poison InnerTube auth or API key.
                boolean isInnerTube = false;
                for (String sig : INNERTUBE_SIGNATURE_HEADERS) {
                    if (staged.containsKey(sig)) {
                        isInnerTube = true;
                        break;
                    }
                }
                if (!isInnerTube) {
                    String ua = staged.get("user-agent");
                    if (ua != null && ua.toLowerCase(Locale.US).contains("youtube.music")) {
                        isInnerTube = true;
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
            @Nullable Object callback,
            @Nullable Object request,
            @Nullable Object responseInfo,
            @Nullable ByteBuffer buffer
    ) {
        if (request == null || buffer == null) return;
        try {
            String url = resolveCronetUrl(callback, responseInfo);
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
                long prefixHash = computeBufferPrefixHash(buffer, pos);
                if (prevBuf == buffer && pos > cap.lastPosition
                        && cap.lastPosition >= 8 && prefixHash == cap.lastPrefixHash) {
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
                cap.lastPrefixHash = prefixHash;
            }
        } catch (Throwable ignored) {}
    }

    private static long computeBufferPrefixHash(ByteBuffer buffer, int pos) {
        int count = Math.min(pos, 8);
        long h = 0L;
        for (int i = 0; i < count; i++) {
            h = (h << 8) | (buffer.get(i) & 0xFFL);
        }
        return h;
    }

    public static void onCronetSucceeded(
            @Nullable Object callback, @Nullable Object request, @Nullable Object responseInfo
    ) {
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
            final String url = (cap.url != null) ? cap.url : resolveCronetUrl(callback, responseInfo);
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

    @Nullable
    private static String resolveCronetUrl(@Nullable Object callback, @Nullable Object responseInfo) {
        if (callback != null) {
            synchronized (STREAM_LOCK) {
                String mapped = urlByCallback.get(callback);
                if (mapped != null) return mapped;
            }
        }
        return readResponseUrl(responseInfo);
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
            m = findAccessibleMethod(cls, "getUrl");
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

    /**
     * Resolves a method across public superclasses/interfaces first and sets it accessible so
     * reflection never throws IllegalAccessException on package-private GMS Cronet or R8 subclasses.
     */
    private static Method findAccessibleMethod(Class<?> cls, String name, Class<?>... paramTypes) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
            for (Class<?> iface : cur.getInterfaces()) {
                try {
                    Method m = iface.getMethod(name, paramTypes);
                    m.setAccessible(true);
                    return m;
                } catch (Throwable ignored) {}
            }
        }
        try {
            Method m = cls.getMethod(name, paramTypes);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return MISSING_METHOD;
        }
    }

    private static void processInnerTubeResponse(byte[] rawBytes, @Nullable String url) {
        byte[] data = unwrapGrpcAndGunzip(rawBytes);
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

    private static byte[] unwrapGrpcAndGunzip(byte[] raw) {
        if (raw == null || raw.length < 5) return raw;
        // Detect 5-byte gRPC length-prefixed frame: [compressedFlag:0|1][big-endian len:4][payload]
        int flag = raw[0] & 0xFF;
        if (flag == 0 || flag == 1) {
            int frameLen = ((raw[1] & 0xFF) << 24)
                    | ((raw[2] & 0xFF) << 16)
                    | ((raw[3] & 0xFF) << 8)
                    | (raw[4] & 0xFF);
            if (frameLen > 0 && 5 + frameLen <= raw.length && frameLen <= MAX_BUFFERED_RESPONSE_BYTES) {
                byte[] frame = new byte[frameLen];
                System.arraycopy(raw, 5, frame, 0, frameLen);
                return maybeGunzip(frame);
            }
        }
        return maybeGunzip(raw);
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

        // Pattern 2: WatchEndpoint { field 1: videoId, field 2: playlistId (or field 2/3 index/params) }
        if (watchVideoId != null && (watchPlaylistId != null || (fieldCount >= 2 && fieldCount <= 12))) {
            if (watchPlaylistId != null || field2Varint >= 0L) {
                if (confirmedVideoIds == null) confirmedVideoIds = new LinkedHashSet<>(2);
                confirmedVideoIds.add(watchVideoId);
                if (watchPlaylistId != null) {
                    batch.playlistIdCounts.merge(watchPlaylistId, 1, Integer::sum);
                    batch.videoIdToPlaylistId.putIfAbsent(watchVideoId, watchPlaylistId);
                }
            }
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
        if (depth > 20 || start >= end || out.size() >= 40) return;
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

    private static boolean isSongLiked(String stateKey) {
        Integer st = likeStateByVideoId.get(stateKey);
        if (st != null) return st == LIKE_STATE_LIKED;
        return activePlaylistIsLikedMusic;
    }

    private static void toggleSongLike(Context context, TrackInfo track, LikeButtonView button) {
        final String stateKey = track.stateKey();
        final boolean currentlyLiked = isSongLiked(stateKey);
        final boolean targetLiked = !currentlyLiked;

        // Optimistic immediate UI feedback
        likeStateByVideoId.put(stateKey, targetLiked ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED);
        inFlightVideoIds.add(stateKey);
        button.setLiked(targetLiked, true);
        button.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);

        final WeakReference<LikeButtonView> btnRef = new WeakReference<>(button);
        final Context appCtx = context.getApplicationContext();

        BG_EXECUTOR.execute(() -> {
            TrackInfo resolved = track;
            // If the playlist was loaded from local cache before Cronet observed /browse,
            // resolve the exact videoId on-demand via authenticated InnerTube search.
            if (!isValidVideoId(resolved.videoId)) {
                String foundVid = searchVideoIdForTrack(appCtx, track);
                if (isValidVideoId(foundVid)) {
                    resolved = new TrackInfo(
                            foundVid, track.title, track.subtitle,
                            track.normTitle, track.normSubtitle, "", ""
                    );
                    synchronized (CATALOG_LOCK) {
                        trackByVideoId.put(foundVid, resolved);
                        if (!resolved.normTitle.isEmpty()) {
                            List<TrackInfo> list = tracksByNormTitle.get(resolved.normTitle);
                            if (list == null) {
                                list = new ArrayList<>(2);
                                tracksByNormTitle.put(resolved.normTitle, list);
                            }
                            boolean exists = false;
                            for (TrackInfo t : list) {
                                if (foundVid.equals(t.videoId)) {
                                    exists = true;
                                    break;
                                }
                            }
                            if (!exists) list.add(resolved);
                        }
                    }
                    likeStateByVideoId.put(foundVid, targetLiked ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED);
                } else {
                    inFlightVideoIds.remove(stateKey);
                    revertLikeOnMainThread(appCtx, btnRef, stateKey, currentlyLiked,
                            foundVid == null ? -2 : -1);
                    return;
                }
            }

            int result = sendInnerTubeLikeRequest(appCtx, resolved, targetLiked);
            inFlightVideoIds.remove(stateKey);

            if (result == 0) {
                likeStateByVideoId.put(resolved.videoId, targetLiked ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED);
                persistLikeCacheAsync();
                postUiRefresh();
            } else {
                likeStateByVideoId.put(resolved.videoId, currentlyLiked ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED);
                revertLikeOnMainThread(appCtx, btnRef, stateKey, currentlyLiked, result);
            }
        });
    }

    private static void revertLikeOnMainThread(
            Context appCtx,
            WeakReference<LikeButtonView> btnRef,
            String stateKey,
            boolean prevLiked,
            int errorCode
    ) {
        likeStateByVideoId.put(stateKey, prevLiked ? LIKE_STATE_LIKED : LIKE_STATE_UNLIKED);
        MAIN_HANDLER.post(() -> {
            LikeButtonView b = btnRef.get();
            if (b != null && stateKey.equals(b.boundStateKey)) {
                b.setLiked(prevLiked, false);
            }
            String msg = (errorCode == -2)
                    ? "Sign in to YouTube Music to like songs"
                    : "Couldn't update like status";
            try {
                Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
            postUiRefresh();
        });
    }

    /**
     * Resolves a cached/offline playlist song's videoId via authenticated InnerTube search.
     * @return valid 11-char videoId, "" if not found/network error, or null if not signed in
     */
    @Nullable
    private static String searchVideoIdForTrack(Context appCtx, TrackInfo track) {
        String query = (track.title + " " + track.subtitle).trim();
        if (query.isEmpty()) return "";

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
            return null;
        }

        String fullUrl = baseUrl + "/youtubei/v1/search?alt=json";
        if (!TextUtils.isEmpty(apiKey) && !headersSnapshot.containsKey("x-goog-api-key")) {
            fullUrl = fullUrl + "&key=" + Uri.encode(apiKey);
        }

        HttpURLConnection conn = null;
        try {
            JSONObject bodyObj = new JSONObject();
            bodyObj.put("context", buildInnerTubeContextJson(appCtx, headersSnapshot));
            bodyObj.put("query", query);
            // Filter to Songs tab in YouTube Music search
            bodyObj.put("params", "EgWKAQIIAWoMEAMQBBAJEAoQBRAV");

            byte[] bodyBytes = bodyObj.toString().getBytes(StandardCharsets.UTF_8);
            conn = openInnerTubePost(fullUrl, headersSnapshot, apiKey);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bodyBytes);
            }

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return "";
            String respText = readStreamAsUtf8(conn);
            if (TextUtils.isEmpty(respText)) return "";

            JSONObject root = new JSONObject(respText);
            ParseBatch searchBatch = new ParseBatch();
            walkJson(root, searchBatch, 0);
            if (!searchBatch.tracks.isEmpty()) {
                // Prefer best title+artist match, else top song result
                TrackInfo best = null;
                List<String> rowTexts = new ArrayList<>(2);
                rowTexts.add(track.title);
                if (!track.subtitle.isEmpty()) rowTexts.add(track.subtitle);
                String combined = normalizeText(query);
                List<TrackInfo> cands = new ArrayList<>(searchBatch.tracks.size());
                for (TrackCandidate c : searchBatch.tracks) {
                    cands.add(new TrackInfo(c.videoId, c.title, c.subtitle,
                            normalizeText(c.title), normalizeText(c.subtitle), "", ""));
                }
                best = findBestTextMatch(cands, rowTexts, combined);
                return (best != null) ? best.videoId : searchBatch.tracks.get(0).videoId;
            }
            String fallbackVid = findJsonStringField(root, "videoId", 0);
            return isValidVideoId(fallbackVid) ? fallbackVid : "";
        } catch (Throwable ignored) {
            return "";
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }
        }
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
        String fullUrl = baseUrl + endpointPath + "?alt=json";
        if (!TextUtils.isEmpty(apiKey) && !headersSnapshot.containsKey("x-goog-api-key")) {
            fullUrl = fullUrl + "&key=" + Uri.encode(apiKey);
        }

        HttpURLConnection conn = null;
        try {
            JSONObject targetObj = new JSONObject();
            targetObj.put("videoId", track.videoId);

            JSONObject bodyObj = new JSONObject();
            bodyObj.put("context", buildInnerTubeContextJson(appCtx, headersSnapshot));
            bodyObj.put("target", targetObj);
            String params = like ? track.likeParams : track.removeLikeParams;
            if (!TextUtils.isEmpty(params)) {
                bodyObj.put("params", params);
            }

            byte[] bodyBytes = bodyObj.toString().getBytes(StandardCharsets.UTF_8);
            conn = openInnerTubePost(fullUrl, headersSnapshot, apiKey);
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

    private static JSONObject buildInnerTubeContextJson(
            Context appCtx, Map<String, String> headersSnapshot
    ) throws Exception {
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
        return contextObj;
    }

    private static HttpURLConnection openInnerTubePost(
            String fullUrl, Map<String, String> headersSnapshot, String apiKey
    ) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(fullUrl).openConnection();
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
        return conn;
    }

    private static String readStreamAsUtf8(HttpURLConnection conn) {
        try (InputStream rawIs = conn.getInputStream()) {
            if (rawIs == null) return "";
            String enc = conn.getContentEncoding();
            InputStream is = (enc != null && enc.toLowerCase(Locale.US).contains("gzip"))
                    ? new GZIPInputStream(rawIs) : rawIs;
            ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[4096];
            int n;
            int total = 0;
            while ((n = is.read(buf)) > 0) {
                total += n;
                if (total > 2 * 1024 * 1024) break;
                baos.write(buf, 0, n);
            }
            return baos.toString(StandardCharsets.UTF_8.name());
        } catch (Throwable ignored) {
            return "";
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

                @Override
                public void onActivityStarted(@NonNull Activity act) {
                    try {
                        if (!isMusicActivityClass(act)) return;
                        pausedActivities.remove(act);
                        trackedActivityRef = new WeakReference<>(act);
                        attachToActivity(act);
                    } catch (Throwable ignored) {}
                }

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

        decorView.getLocationOnScreen(tmpLoc2);
        int decorLeft = tmpLoc2[0];
        int decorTop = tmpLoc2[1];

        // Hide overlay whenever Now Playing covers the browse screen
        View playerPage = (playerPageId != 0) ? decorView.findViewById(playerPageId) : null;
        if (playerPage != null && playerPage.isShown()
                && playerPage.getAlpha() > 0.15f
                && playerPage.getHeight() >= Math.round(screenH * 0.45f)) {
            playerPage.getLocationOnScreen(tmpLoc);
            int playerTop = tmpLoc[1] - decorTop;
            if (playerTop < Math.round(screenH * 0.55f)) {
                hideOverlay(state);
                return;
            }
        }

        // Fast-path: reuse active playlist list between layout changes so scroll sync is O(visible rows)
        long now = SystemClock.uptimeMillis();
        ViewGroup activeList = state.activeRvRef.get();
        boolean listStillValid = activeList != null && activeList.isAttachedToWindow()
                && activeList.isShown()
                && activeList.getWidth() >= Math.round(screenW * 0.78f)
                && activeList.getHeight() >= Math.round(screenH * 0.20f)
                && isViewOnScreenHorizontally(activeList, decorLeft, screenW);

        if (!listStillValid || state.needsRescan || (now - state.lastStructureScanMs) > 400L) {
            state.needsRescan = false;
            state.lastStructureScanMs = now;

            View pivotBar = (pivotBarId != 0) ? decorView.findViewById(pivotBarId) : null;
            ViewGroup browseContainer = resolveBrowseContainer(decorView, playerPage, state);
            View frontRoot = resolveFrontmostBrowseRoot(browseContainer, decorLeft, screenW, screenH);
            View searchRoot = (frontRoot != null) ? frontRoot
                    : ((browseContainer != null && browseContainer.isShown()) ? browseContainer : decorView);

            // Never show on active Search screen
            if (hasVisibleSearchInput(searchRoot, playerPage, pivotBar, decorLeft, decorTop, screenW, 0)
                    || (searchRoot != decorView
                            && hasVisibleSearchInput(decorView, playerPage, pivotBar, decorLeft, decorTop, screenW, 0))) {
                state.activeRvRef = new WeakReference<>(null);
                hideOverlay(state);
                return;
            }

            // Detect detail/playlist screen:
            //  1) Primary: visible Back/Up button in top app bar (depth <= 28, handles Toolbar,
            //     ImageButton, ImageView, and Litho ComponentHost back arrows, never skips ViewPager).
            //  2) Secondary: not a top-level root tab (Home logo / Explore / Library root) AND has
            //     a playlist header or active parsed playlist tracks.
            boolean hasBackNav = hasVisibleBackNavigationButton(
                    searchRoot, playerPage, pivotBar, decorLeft, decorTop, screenW, 0
            ) || (searchRoot != decorView && hasVisibleBackNavigationButton(
                    decorView, playerPage, pivotBar, decorLeft, decorTop, screenW, 0
            ));

            boolean isTopLevelRootTab = !hasBackNav
                    && isTopLevelTabScreen(searchRoot, decorView, playerPage, pivotBar, decorLeft, decorTop, screenW);

            if (isTopLevelRootTab) {
                state.activeRvRef = new WeakReference<>(null);
                hideOverlay(state);
                return;
            }

            ViewGroup prevList = state.activeRvRef.get();
            activeList = findPrimaryVerticalList(searchRoot, playerPage, pivotBar, decorLeft, screenW, screenH, 0);
            if (activeList == null && searchRoot != decorView) {
                activeList = findPrimaryVerticalList(decorView, playerPage, pivotBar, decorLeft, screenW, screenH, 0);
            }
            if (activeList != prevList) {
                state.adapterToTrackOffset = Integer.MIN_VALUE;
                state.minSongAdapterPos = Integer.MAX_VALUE;
            }
            state.activeRvRef = new WeakReference<>(activeList);
            state.activeFragmentRef = new WeakReference<>(searchRoot);
            state.hasConfirmedBackNav = hasBackNav;
        }

        if (activeList == null || !activeList.isAttachedToWindow() || !activeList.isShown()) {
            hideOverlay(state);
            return;
        }

        PlaylistLikeOverlayView overlay = ensureOverlayAttached(decorView, state);
        if (overlay == null) {
            hideOverlay(state);
            return;
        }

        syncOverlayButtons(overlay, activeList, decorView, playerPage, state);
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

    /**
     * Attaches the overlay directly to android.R.id.content (the standard ContentFrameLayout used
     * by M3NavigationFilter), positioned BEFORE any M3NavCapsulesView overlay so it is ALWAYS full-
     * screen, NEVER collapsed to 0x0 or hidden by YouTube's LoadingFrameLayout, and always sits
     * cleanly below M3 bottom navigation capsules and Android dialog/bottom-sheet windows.
     */
    @Nullable
    private static PlaylistLikeOverlayView ensureOverlayAttached(
            View decorView, DecorUiState state
    ) {
        View contentView = decorView.findViewById(android.R.id.content);
        ViewGroup host = (contentView instanceof ViewGroup vg)
                ? vg
                : ((decorView instanceof ViewGroup vg) ? vg : null);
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
        overlay.setTranslationZ(0f);
        overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        int insertIndex = host.getChildCount();
        for (int i = 0; i < host.getChildCount(); i++) {
            View ch = host.getChildAt(i);
            if (ch != null && ch.getClass().getName().startsWith("app.morphe.extension.")) {
                insertIndex = i;
                break;
            }
        }
        try {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            );
            host.addView(overlay, insertIndex, lp);
            state.overlayRef = new WeakReference<>(overlay);
            return overlay;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void syncOverlayButtons(
            PlaylistLikeOverlayView overlay,
            ViewGroup listRoot,
            View decorView,
            @Nullable View playerPage,
            DecorUiState state
    ) {
        if (!(overlay.getParent() instanceof ViewGroup host)) return;
        int hostW = host.getWidth();
        int hostH = host.getHeight();
        if (hostW <= 0 || hostH <= 0) return;

        // Guarantee overlay is measured & laid out on its very first frame
        if (!overlay.isLaidOut() || overlay.getWidth() != hostW || overlay.getHeight() != hostH) {
            int wSpec = View.MeasureSpec.makeMeasureSpec(hostW, View.MeasureSpec.EXACTLY);
            int hSpec = View.MeasureSpec.makeMeasureSpec(hostH, View.MeasureSpec.EXACTLY);
            overlay.measure(wSpec, hSpec);
            overlay.layout(0, 0, hostW, hostH);
        }

        overlay.getLocationOnScreen(tmpLoc);
        int originScreenL = tmpLoc[0];
        int originScreenT = tmpLoc[1];
        int originW = overlay.getWidth();
        int originH = overlay.getHeight();

        listRoot.getLocationOnScreen(tmpLoc2);
        int rvL = tmpLoc2[0] - originScreenL;
        int rvT = tmpLoc2[1] - originScreenT;
        int rvW = listRoot.getWidth();
        int rvR = rvL + rvW;
        int rvB = rvT + listRoot.getHeight();

        // Clamp overlay bottom above miniplayer / pivot bar so buttons never draw over bottom chrome
        int bottomLimit = rvB;
        if (playerPage != null && playerPage.isShown() && playerPage.getAlpha() > 0.15f) {
            playerPage.getLocationOnScreen(tmpLoc3);
            int pTopInOrigin = tmpLoc3[1] - originScreenT;
            if (pTopInOrigin > rvT && pTopInOrigin < bottomLimit) {
                bottomLimit = pTopInOrigin;
            }
        }
        View pivotBar = (pivotBarId != 0) ? decorView.findViewById(pivotBarId) : null;
        if (pivotBar != null && pivotBar.isShown()) {
            pivotBar.getLocationOnScreen(tmpLoc3);
            int pbTopInOrigin = tmpLoc3[1] - originScreenT;
            if (pbTopInOrigin > rvT && pbTopInOrigin < bottomLimit) {
                bottomLimit = pbTopInOrigin;
            }
        }

        // Clamp overlay top below any pinned Toolbar so scrolled rows clip cleanly beneath it
        int topLimit = rvT;
        View activeRoot = state.activeFragmentRef.get();
        View barSearchRoot = (activeRoot != null && activeRoot.isAttachedToWindow()) ? activeRoot : decorView;
        View topBar = findVisibleToolbar(barSearchRoot, playerPage, pivotBar, originScreenT, 0);
        if (topBar == null && barSearchRoot != decorView) {
            topBar = findVisibleToolbar(decorView, playerPage, pivotBar, originScreenT, 0);
        }
        if (topBar != null && topBar.isShown()) {
            topBar.getLocationOnScreen(tmpLoc3);
            int barBottomInOrigin = (tmpLoc3[1] + topBar.getHeight()) - originScreenT;
            if (topBar.getHeight() <= Math.round(dpToPx(150f))
                    && barBottomInOrigin > topLimit && barBottomInOrigin < bottomLimit) {
                topLimit = barBottomInOrigin;
            }
        }

        tmpClipRect.set(
                Math.max(0, rvL),
                Math.max(0, topLimit),
                Math.min(originW, rvR),
                Math.min(originH, bottomLimit)
        );
        if (tmpClipRect.isEmpty()) {
            overlay.hideAllButtons();
            overlay.setVisibility(View.GONE);
            return;
        }
        overlay.setViewportClip(tmpClipRect);

        if (!activePlaylistId.equals(state.lastPlaylistId)) {
            state.lastPlaylistId = activePlaylistId;
            state.adapterToTrackOffset = Integer.MIN_VALUE;
            state.minSongAdapterPos = Integer.MAX_VALUE;
        }

        int minRowH = Math.round(dpToPx(44f));
        int maxRowH = Math.round(dpToPx(112f));
        int minRowW = Math.round(rvW * 0.78f);

        // Collect all visible song-sized row candidates recursively (handles BOTH direct RecyclerView
        // item rows AND multi-song Litho/Elements shelf containers whose height > 112dp).
        List<RowCandidate> candidates = new ArrayList<>(16);
        collectSongRowCandidates(
                listRoot, minRowW, minRowH, maxRowH, originScreenL, originScreenT, tmpClipRect, 0, candidates
        );

        if (candidates.isEmpty()) {
            overlay.hideAllButtons();
            overlay.setVisibility(View.GONE);
            return;
        }

        // Compute dominant repeating song-row height (e.g. 64dp or 72dp) so completely flat/opaque
        // Litho rows inside a playlist screen are still recognized reliably without R8 reflection.
        int uniformBandMin = Math.round(dpToPx(52f));
        int uniformBandMax = Math.round(dpToPx(92f));
        int uniformTol = Math.round(dpToPx(4f));
        int dominantUniformH = findDominantRepeatingRowHeight(candidates, uniformBandMin, uniformBandMax, uniformTol);

        int btnSize = Math.round(dpToPx(38f));
        int gapBeforeMenu = Math.round(dpToPx(2f));
        int flatMenuReserve = Math.round(dpToPx(50f));
        int visibleMatchedCount = 0;

        for (int idx = 0; idx < candidates.size(); idx++) {
            RowCandidate cand = candidates.get(idx);
            View row = cand.view;

            View menuBtn = findRowMenuButton(row, cand.screenL, cand.screenR, cand.screenT, cand.height);
            RowInspection inspected = inspectRow(row, cand.screenL, cand.screenR, cand.screenT, cand.height);
            List<String> rowTexts = inspected.texts;

            // Reject obvious section headers / playlist action bars / chip strips
            if (isNonSongRow(row, rowTexts)) {
                continue;
            }

            int adapterPos = getRecyclerAdapterPosition(listRoot, row);
            int songOffset = -1;
            if (adapterPos >= 0) {
                if (state.adapterToTrackOffset != Integer.MIN_VALUE) {
                    songOffset = adapterPos - state.adapterToTrackOffset;
                } else if (state.minSongAdapterPos != Integer.MAX_VALUE) {
                    songOffset = adapterPos - state.minSongAdapterPos;
                }
            }

            TrackInfo track = resolveTrackForRow(rowTexts, songOffset, adapterPos, state);

            boolean hasMenuAnchor = (menuBtn != null) || (inspected.virtualMenuRect != null);
            boolean looksLikeFlatSong = isLikelyFlatLithoSongRow(row, rowTexts, cand.screenL, cand.height);
            boolean matchesUniformStack = state.hasConfirmedBackNav
                    && dominantUniformH > 0
                    && Math.abs(cand.height - dominantUniformH) <= uniformTol;

            if (!hasMenuAnchor && track == null && !looksLikeFlatSong && !matchesUniformStack) {
                continue;
            }
            if (!state.hasConfirmedBackNav && track == null && !hasMenuAnchor) {
                // Without a confirmed Back button, require either a real/virtual 3-dot menu anchor
                // or a Cronet-parsed track match so non-playlist pages never show spurious buttons.
                continue;
            }

            if (adapterPos >= 0 && adapterPos < state.minSongAdapterPos) {
                state.minSongAdapterPos = adapterPos;
            }

            if (track == null) {
                // Fall back to visual index if getChildAdapterPosition was R8-obfuscated so a valid
                // song row is NEVER silently dropped.
                int posFallback = (adapterPos >= 0) ? adapterPos : visibleMatchedCount;
                track = buildPendingTrackFromRowTexts(rowTexts, posFallback);
                if (track == null) continue;
            }

            int btnRight;
            int btnCenterY;
            if (menuBtn != null) {
                menuBtn.getLocationOnScreen(tmpLoc3);
                int menuLeftInOrigin = tmpLoc3[0] - originScreenL;
                btnRight = menuLeftInOrigin - gapBeforeMenu;
                btnCenterY = (tmpLoc3[1] - originScreenT) + (menuBtn.getHeight() / 2);
            } else if (inspected.virtualMenuRect != null) {
                int menuLeftInOrigin = inspected.virtualMenuRect.left - originScreenL;
                btnRight = menuLeftInOrigin - gapBeforeMenu;
                btnCenterY = inspected.virtualMenuRect.centerY() - originScreenT;
            } else {
                // Flat Litho ComponentHost row: 3-dot icon is drawn natively in the rightmost 48dp
                btnRight = (cand.screenR - originScreenL) - flatMenuReserve;
                btnCenterY = cand.topInOrigin + (cand.height / 2);
            }

            int btnLeft = btnRight - btnSize;
            int btnTop = btnCenterY - (btnSize / 2);
            if (btnLeft < Math.round(dpToPx(80f))) continue;

            overlay.placeButton(
                    visibleMatchedCount,
                    track,
                    isSongLiked(track.stateKey()),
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
    // 5. Playlist Screen Detection, Row Discovery, Accessibility & Track Matcher
    // =========================================================================

    @Nullable
    private static View resolveFrontmostBrowseRoot(
            @Nullable ViewGroup browseContainer, int decorLeft, int screenW, int screenH
    ) {
        if (browseContainer == null || !browseContainer.isShown()) return null;
        int minW = Math.round(screenW * 0.75f);
        int minH = Math.round(screenH * 0.30f);
        for (int i = browseContainer.getChildCount() - 1; i >= 0; i--) {
            View child = browseContainer.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE || child.getAlpha() <= 0.15f) continue;
            if (child.getClass().getName().startsWith("app.morphe.extension.")) continue;
            if (child instanceof ViewGroup vg && vg.getChildCount() == 0) continue;
            if (child.getWidth() >= minW && child.getHeight() >= minH
                    && isViewOnScreenHorizontally(child, decorLeft, screenW)) {
                return child;
            }
        }
        return browseContainer;
    }

    private static boolean isViewOnScreenHorizontally(View view, int decorLeft, int screenW) {
        view.getLocationOnScreen(tmpLoc3);
        int relL = tmpLoc3[0] - decorLeft;
        int relR = relL + view.getWidth();
        int visibleW = Math.min(screenW, relR) - Math.max(0, relL);
        return visibleW >= Math.round(screenW * 0.50f);
    }

    private static boolean hasVisibleBackNavigationButton(
            View view, @Nullable View playerPage, @Nullable View pivotBar,
            int decorLeft, int decorTop, int screenW, int depth
    ) {
        if (view == null || depth > MAX_TREE_DEPTH || view.getVisibility() != View.VISIBLE) return false;
        if (view.getAlpha() <= 0.10f) return false;
        if (view == playerPage || view == pivotBar || OVERLAY_TAG.equals(view.getTag())) return false;
        Class<?> cls = view.getClass();
        if (cls.getName().startsWith("app.morphe.extension.")) return false;
        // Skip vertical content lists (song items never hold the top app-bar Back button),
        // but NEVER skip ViewPager / horizontal containers that may host the active playlist pane.
        if (isSubclassOf(cls, "RecyclerView") && isVerticalScrollableContainer(view)) return false;

        if (isSubclassOf(cls, "Toolbar") && view instanceof ViewGroup tb) {
            for (int i = 0; i < tb.getChildCount(); i++) {
                View ch = tb.getChildAt(i);
                if (ch == null || ch.getVisibility() != View.VISIBLE) continue;
                if (isBackButtonCandidate(ch, tb, decorLeft, decorTop, screenW, true)) return true;
            }
        }
        if (isBackButtonCandidate(view, null, decorLeft, decorTop, screenW, false)) return true;

        if (view instanceof ViewGroup vg) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                if (hasVisibleBackNavigationButton(
                        vg.getChildAt(i), playerPage, pivotBar, decorLeft, decorTop, screenW, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isBackButtonCandidate(
            View v, @Nullable ViewGroup toolbar, int decorLeft, int decorTop, int screenW, boolean insideToolbar
    ) {
        if (!v.isShown() || v.getAlpha() <= 0.10f || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
        int maxBtnW = Math.round(dpToPx(76f));
        if (v.getWidth() > maxBtnW || v.getHeight() > maxBtnW) return false;

        // Only consider controls in the top app-bar region of the window
        v.getLocationOnScreen(tmpLoc3);
        int leftInWin = tmpLoc3[0] - decorLeft;
        int topInWin = tmpLoc3[1] - decorTop;
        if (leftInWin + v.getWidth() <= 0 || leftInWin >= screenW) return false;
        if (topInWin < -Math.round(dpToPx(8f)) || topInWin > Math.round(dpToPx(190f))) {
            return false;
        }

        CharSequence cd = v.getContentDescription();
        String cdLower = (cd != null) ? cd.toString().toLowerCase(Locale.US) : "";
        if (isBackContentDescription(cdLower)) return true;

        String name = getEntryNameLower(v);
        if (name.contains("back_button") || name.contains("back_navigation")
                || name.equals("navigation_button") || name.equals("up_button")) {
            return true;
        }

        // Language-agnostic fallback: top-start clickable square icon (ImageView, ImageButton,
        // FrameLayout wrapper, or Litho ComponentHost)
        boolean clickableIcon = v.isClickable()
                || (v.getParent() instanceof View pv && pv.isClickable() && pv.getWidth() <= maxBtnW);
        boolean isIconType = (v instanceof ImageView) || insideToolbar || isLithoHost(v.getClass());
        if (clickableIcon && isIconType) {
            int minIcon = Math.round(dpToPx(20f));
            int maxIcon = Math.round(dpToPx(68f));
            if (v.getWidth() >= minIcon && v.getWidth() <= maxIcon
                    && v.getHeight() >= minIcon && v.getHeight() <= maxIcon) {
                boolean isRtl = (toolbar != null ? toolbar.getLayoutDirection() : v.getLayoutDirection())
                        == View.LAYOUT_DIRECTION_RTL;
                int startMargin = Math.round(dpToPx(36f));
                boolean atStartEdge;
                if (insideToolbar && toolbar != null) {
                    atStartEdge = isRtl
                            ? (v.getRight() >= toolbar.getWidth() - startMargin)
                            : (v.getLeft() <= startMargin);
                } else {
                    int rightInWin = leftInWin + v.getWidth();
                    atStartEdge = isRtl
                            ? (rightInWin >= screenW - startMargin)
                            : (leftInWin <= startMargin);
                }
                if (atStartEdge && !isNonBackToolbarIcon(cdLower, name)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isBackContentDescription(String cdLower) {
        if (cdLower.isEmpty()) return false;
        return cdLower.contains("navigate up") || cdLower.equals("back")
                || cdLower.contains("go back") || cdLower.contains("navigate back")
                || cdLower.equals("up");
    }

    private static boolean isNonBackToolbarIcon(String cdLower, String entryName) {
        return cdLower.contains("search") || cdLower.contains("cast") || cdLower.contains("account")
                || cdLower.contains("profile") || cdLower.contains("menu") || cdLower.contains("more")
                || cdLower.contains("share") || cdLower.contains("settings") || cdLower.contains("logo")
                || cdLower.contains("notification") || cdLower.contains("close")
                || cdLower.contains("home") || cdLower.contains("youtube music")
                || entryName.contains("search") || entryName.contains("cast") || entryName.contains("avatar")
                || entryName.contains("profile") || entryName.contains("logo") || entryName.contains("menu")
                || entryName.contains("close") || entryName.contains("music_logo");
    }

    /**
     * Identifies top-level root tabs (Home logo, Explore/Library/Samples headers) when no Back
     * button is visible, preventing false buttons on root tabs while allowing detail/playlist pages
     * even if a future YT Music release changes how the Back button is rendered.
     */
    private static boolean isTopLevelTabScreen(
            View searchRoot, View decorView, @Nullable View playerPage, @Nullable View pivotBar,
            int decorLeft, int decorTop, int screenW
    ) {
        return hasTopLevelTabHeader(searchRoot, playerPage, pivotBar, decorLeft, decorTop, screenW, 0)
                || (searchRoot != decorView
                        && hasTopLevelTabHeader(decorView, playerPage, pivotBar, decorLeft, decorTop, screenW, 0));
    }

    private static boolean hasTopLevelTabHeader(
            View view, @Nullable View playerPage, @Nullable View pivotBar,
            int decorLeft, int decorTop, int screenW, int depth
    ) {
        if (view == null || depth > 16 || view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0.1f) {
            return false;
        }
        if (view == playerPage || view == pivotBar || OVERLAY_TAG.equals(view.getTag())) return false;
        Class<?> cls = view.getClass();
        if (cls.getName().startsWith("app.morphe.extension.")) return false;
        if (isSubclassOf(cls, "RecyclerView") && isVerticalScrollableContainer(view)) return false;

        int w = view.getWidth();
        int h = view.getHeight();
        if (w > 0 && h > 0) {
            view.getLocationOnScreen(tmpLoc3);
            int topInWin = tmpLoc3[1] - decorTop;
            int leftInWin = tmpLoc3[0] - decorLeft;
            if (topInWin >= -Math.round(dpToPx(8f)) && topInWin <= Math.round(dpToPx(150f))
                    && leftInWin >= 0 && leftInWin < Math.round(screenW * 0.45f)) {
                String name = getEntryNameLower(view);
                if (name.contains("music_logo") || name.contains("action_bar_logo")
                        || name.contains("youtube_music_logo")) {
                    return true;
                }
                if (view instanceof ImageView && w >= Math.round(dpToPx(64f))
                        && h >= Math.round(dpToPx(18f)) && h <= Math.round(dpToPx(44f))
                        && w > Math.round(h * 1.6f)) {
                    CharSequence cd = view.getContentDescription();
                    if (cd != null && cd.toString().toLowerCase(Locale.US).contains("music")) {
                        return true;
                    }
                }
                if (view instanceof TextView tv && tv.getText() != null) {
                    String txt = tv.getText().toString().trim().toLowerCase(Locale.US);
                    if (txt.equals("home") || txt.equals("explore") || txt.equals("samples")
                            || txt.equals("library") || txt.equals("upgrade")) {
                        return true;
                    }
                }
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                if (hasTopLevelTabHeader(
                        vg.getChildAt(i), playerPage, pivotBar, decorLeft, decorTop, screenW, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasVisibleSearchInput(
            View view, @Nullable View playerPage, @Nullable View pivotBar,
            int decorLeft, int decorTop, int screenW, int depth
    ) {
        if (view == null || depth > 14 || view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0.1f) {
            return false;
        }
        if (view == playerPage || view == pivotBar || OVERLAY_TAG.equals(view.getTag())) return false;
        Class<?> cls = view.getClass();
        if (isSubclassOf(cls, "RecyclerView") && isVerticalScrollableContainer(view)) return false;

        int w = view.getWidth();
        int h = view.getHeight();
        if (view instanceof EditText et && et.isShown()
                && w >= Math.round(dpToPx(60f)) && h >= Math.round(dpToPx(16f))) {
            et.getLocationOnScreen(tmpLoc3);
            int relL = tmpLoc3[0] - decorLeft;
            int relT = tmpLoc3[1] - decorTop;
            if (relL + w > 0 && relL < screenW && relT >= -Math.round(dpToPx(8f))
                    && relT <= Math.round(dpToPx(180f))) {
                return true;
            }
        }
        String name = getEntryNameLower(view);
        if ((name.contains("search_edit_text") || name.contains("search_query") || name.contains("search_box"))
                && view.isShown() && w > Math.round(dpToPx(120f)) && h >= Math.round(dpToPx(24f))) {
            view.getLocationOnScreen(tmpLoc3);
            int relL = tmpLoc3[0] - decorLeft;
            int relT = tmpLoc3[1] - decorTop;
            if (relL + w > 0 && relL < screenW && relT >= -Math.round(dpToPx(8f))
                    && relT <= Math.round(dpToPx(160f))) {
                return true;
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                if (hasVisibleSearchInput(
                        vg.getChildAt(i), playerPage, pivotBar, decorLeft, decorTop, screenW, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Finds the frontmost on-screen vertical scrollable song list container (works even if
     * RecyclerView is R8-obfuscated or hosted inside ViewPager2's horizontal RecyclerViewImpl).
     */
    @Nullable
    private static ViewGroup findPrimaryVerticalList(
            View view, @Nullable View playerPage, @Nullable View pivotBar,
            int decorLeft, int screenW, int screenH, int depth
    ) {
        if (view == null || depth > MAX_TREE_DEPTH || view.getVisibility() != View.VISIBLE) return null;
        if (view.getAlpha() <= 0.10f) return null;
        if (view == playerPage || view == pivotBar || OVERLAY_TAG.equals(view.getTag())) return null;
        Class<?> cls = view.getClass();
        if (cls.getName().startsWith("app.morphe.extension.")) return null;

        if (view instanceof ViewGroup vg) {
            boolean bigEnough = vg.isShown()
                    && vg.getWidth() >= Math.round(screenW * 0.78f)
                    && vg.getHeight() >= Math.round(screenH * 0.20f)
                    && isViewOnScreenHorizontally(vg, decorLeft, screenW);

            boolean isVertScroll = bigEnough && isVerticalScrollableContainer(vg);
            if (isVertScroll && vg.getChildCount() > 0) {
                return vg;
            }

            // Recurse into children (frontmost z-order first!) — critically, NEVER abort on a
            // horizontal RecyclerView (such as ViewPager2's internal RecyclerViewImpl) or ViewPager!
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                ViewGroup found = findPrimaryVerticalList(
                        vg.getChildAt(i), playerPage, pivotBar, decorLeft, screenW, screenH, depth + 1);
                if (found != null) {
                    return found;
                }
            }

            // Short non-scrolling RecyclerView fallback (e.g. a 1-3 song playlist)
            if (bigEnough && isSubclassOf(cls, "RecyclerView") && isVerticalLayoutManagerOrTall(vg)) {
                return vg;
            }
        }
        return null;
    }

    private static boolean isVerticalScrollableContainer(View view) {
        Class<?> cls = view.getClass();
        if (isSubclassOf(cls, "ViewPager") || (view instanceof HorizontalScrollView)) {
            return false;
        }
        // 1. 100% unobfuscated Android SDK vertical scroll check
        if (view.canScrollVertically(1) || view.canScrollVertically(-1)) {
            return true;
        }
        // 2. RecyclerView / NestedScrollView check (for short playlists that fit on 1 screen)
        if (isSubclassOf(cls, "NestedScrollView")) {
            return true;
        }
        if (isSubclassOf(cls, "RecyclerView") && view instanceof ViewGroup vg) {
            return isVerticalLayoutManagerOrTall(vg);
        }
        return false;
    }

    private static boolean isVerticalLayoutManagerOrTall(ViewGroup rv) {
        if (rv.canScrollHorizontally(1) || rv.canScrollHorizontally(-1)) {
            return false;
        }
        try {
            Class<?> rvCls = rv.getClass();
            Method getLm = rvGetLayoutMgrCache.get(rvCls);
            if (getLm == null) {
                getLm = findAccessibleMethod(rvCls, "getLayoutManager");
                rvGetLayoutMgrCache.put(rvCls, getLm);
            }
            if (getLm != MISSING_METHOD) {
                Object lm = getLm.invoke(rv);
                if (lm != null) {
                    Class<?> lmCls = lm.getClass();
                    Method canVert = lmCanScrollVertCache.get(lmCls);
                    if (canVert == null) {
                        canVert = findAccessibleMethod(lmCls, "canScrollVertically");
                        lmCanScrollVertCache.put(lmCls, canVert);
                    }
                    if (canVert != MISSING_METHOD) {
                        Object res = canVert.invoke(lm);
                        if (res instanceof Boolean b) return b;
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Geometry fallback when LayoutManager methods are R8-obfuscated: verify stacked vertical children
        if (rv.getChildCount() >= 2) {
            View c0 = rv.getChildAt(0);
            View c1 = rv.getChildAt(1);
            if (c0 != null && c1 != null && c1.getTop() >= c0.getBottom() - Math.round(dpToPx(8f))) {
                return true;
            }
        }
        return rv.getHeight() >= Math.round(dpToPx(240f));
    }

    /**
     * Recursively collects visible song-sized row candidates from the vertical playlist list,
     * supporting both direct RecyclerView item rows AND multi-song Litho/Elements shelf containers.
     */
    private static void collectSongRowCandidates(
            ViewGroup container,
            int minRowW,
            int minRowH,
            int maxRowH,
            int originScreenL,
            int originScreenT,
            Rect clipRect,
            int depth,
            List<RowCandidate> out
    ) {
        if (container == null || depth > 6 || out.size() >= 48) return;
        int count = container.getChildCount();
        for (int i = 0; i < count && out.size() < 48; i++) {
            View child = container.getChildAt(i);
            if (child == null || child.getVisibility() != View.VISIBLE || child.getAlpha() <= 0.10f) continue;

            int w = child.getWidth();
            int h = child.getHeight();
            if (w < minRowW || h < minRowH) continue;

            child.getLocationOnScreen(tmpLoc3);
            int screenL = tmpLoc3[0];
            int screenT = tmpLoc3[1];
            int screenR = screenL + w;
            int topInOrigin = screenT - originScreenT;
            int botInOrigin = topInOrigin + h;
            if (botInOrigin <= clipRect.top || topInOrigin >= clipRect.bottom) continue;

            if (h <= maxRowH) {
                // Skip horizontal scrollers / carousels
                if (child instanceof HorizontalScrollView || isSubclassOf(child.getClass(), "ViewPager")) {
                    continue;
                }
                if (isSubclassOf(child.getClass(), "RecyclerView")
                        && (child.canScrollHorizontally(1) || child.canScrollHorizontally(-1))) {
                    continue;
                }
                if (!overlapsExistingRow(out, topInOrigin, botInOrigin)) {
                    out.add(new RowCandidate(child, screenL, screenT, screenR, topInOrigin, h));
                }
            } else if (child instanceof ViewGroup childVg) {
                // Tall shelf / section container: recurse inside to find individual song rows
                if (!isSubclassOf(child.getClass(), "ViewPager")
                        && !(child instanceof HorizontalScrollView)) {
                    collectSongRowCandidates(
                            childVg, minRowW, minRowH, maxRowH,
                            originScreenL, originScreenT, clipRect, depth + 1, out
                    );
                }
            }
        }
    }

    private static boolean overlapsExistingRow(List<RowCandidate> existing, int top, int bottom) {
        int mid = (top + bottom) / 2;
        for (int i = 0; i < existing.size(); i++) {
            RowCandidate c = existing.get(i);
            if (mid >= c.topInOrigin && mid <= c.topInOrigin + c.height) {
                return true;
            }
        }
        return false;
    }

    private static int findDominantRepeatingRowHeight(
            List<RowCandidate> candidates, int minH, int maxH, int tol
    ) {
        int bestH = 0;
        int bestCount = 0;
        int n = candidates.size();
        for (int i = 0; i < n; i++) {
            int h = candidates.get(i).height;
            if (h < minH || h > maxH) continue;
            int count = 0;
            for (int j = 0; j < n; j++) {
                if (Math.abs(candidates.get(j).height - h) <= tol) {
                    count++;
                }
            }
            if (count > bestCount) {
                bestCount = count;
                bestH = h;
            }
        }
        return (bestCount >= 2) ? bestH : 0;
    }

    private static boolean isNonSongRow(View row, List<String> rowTexts) {
        // Reject rows that contain a horizontal carousel or chip strip
        if (containsHorizontalScroller(row, 0)) return true;
        if (!rowTexts.isEmpty()) {
            String firstLower = rowTexts.get(0).trim().toLowerCase(Locale.US);
            if (isSectionHeaderOrActionRow(firstLower)) return true;
        }
        return false;
    }

    private static boolean containsHorizontalScroller(View view, int depth) {
        if (view == null || depth > 3 || view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof HorizontalScrollView) return true;
        Class<?> cls = view.getClass();
        if (isSubclassOf(cls, "ViewPager")) return true;
        if (isSubclassOf(cls, "RecyclerView")
                && (view.canScrollHorizontally(1) || view.canScrollHorizontally(-1))) {
            return true;
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (containsHorizontalScroller(vg.getChildAt(i), depth + 1)) return true;
            }
        }
        return false;
    }

    /**
     * Locates the 3-dot overflow menu button anchored at the right edge of a song row
     * (works for both Litho ComponentHost menu nodes and XML @id/contextual_menu_anchor).
     */
    @Nullable
    private static View findRowMenuButton(
            View row, int rowScreenL, int rowScreenR, int rowScreenT, int rowH
    ) {
        int minW = Math.round(dpToPx(20f));
        int maxW = Math.round(dpToPx(68f));
        int minH = Math.round(dpToPx(20f));
        int rightTol = Math.round(dpToPx(32f));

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
                    if (view.isClickable() && w >= Math.round(dpToPx(32f))) score += 25;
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
            List<String> rowTexts, int songOffset, int adapterPos, DecorUiState state
    ) {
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

    /**
     * Identifies a genuine flat Litho song row (which renders its 3-dot icon as a Drawable rather
     * than a separate child View) while rejecting section headers ("Suggestions"), chip strips,
     * and "Add a song" action rows.
     */
    private static boolean isLikelyFlatLithoSongRow(
            View row, List<String> rowTexts, int rowScreenL, int rowH
    ) {
        if (rowH < Math.round(dpToPx(48f)) || rowH > Math.round(dpToPx(104f))) return false;
        if (!rowTexts.isEmpty()) {
            String firstLower = rowTexts.get(0).trim().toLowerCase(Locale.US);
            if (isSectionHeaderOrActionRow(firstLower)) return false;
            if (rowTexts.size() >= 2) return true;
            String joined = rowTexts.get(0);
            if (joined.contains("•") || joined.contains("·") || joined.contains(",")) return true;
        }
        return hasLeftSideThumbnail(row, rowScreenL, 0);
    }

    private static boolean isSectionHeaderOrActionRow(String lower) {
        return lower.equals("suggestions") || lower.equals("recommended songs")
                || lower.equals("add a song") || lower.equals("add songs")
                || lower.equals("related") || lower.equals("about")
                || lower.equals("sort by") || lower.equals("playlist settings")
                || lower.equals("play all") || lower.equals("shuffle")
                || lower.equals("play") || lower.equals("download")
                || lower.equals("share") || lower.equals("edit playlist")
                || lower.startsWith("refresh") || lower.startsWith("show more")
                || lower.startsWith("see all");
    }

    private static boolean hasLeftSideThumbnail(View view, int rowScreenL, int depth) {
        if (view == null || depth > 5 || view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof ImageView iv && iv.isShown()) {
            int w = iv.getWidth();
            int h = iv.getHeight();
            int minThumb = Math.round(dpToPx(34f));
            int maxThumb = Math.round(dpToPx(72f));
            if (w >= minThumb && w <= maxThumb && h >= minThumb && h <= maxThumb) {
                iv.getLocationOnScreen(tmpLoc3);
                if (tmpLoc3[0] - rowScreenL <= Math.round(dpToPx(64f))) {
                    return true;
                }
            }
        }
        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasLeftSideThumbnail(vg.getChildAt(i), rowScreenL, depth + 1)) return true;
            }
        }
        return false;
    }

    @Nullable
    private static TrackInfo buildPendingTrackFromRowTexts(List<String> rowTexts, int posFallback) {
        String title = "";
        String subtitle = "";
        for (String raw : rowTexts) {
            String t = raw.trim();
            if (t.isEmpty() || isMenuContentDescription(t)) continue;
            String lower = t.toLowerCase(Locale.US);
            if (isSectionHeaderOrActionRow(lower) || DURATION_PATTERN.matcher(t).matches()) continue;
            if (title.isEmpty()) {
                title = t;
            } else if (!t.equalsIgnoreCase(title) && subtitle.isEmpty()) {
                subtitle = t;
                break;
            }
        }
        if (title.isEmpty()) {
            if (posFallback < 0) return null;
            title = "Track " + (posFallback + 1);
        }
        return new TrackInfo("", title, subtitle, normalizeText(title), normalizeText(subtitle), "", "");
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

    private static RowInspection inspectRow(
            View row, int rowScreenL, int rowScreenR, int rowScreenT, int rowH
    ) {
        RowInspection result = new RowInspection();
        inspectRowRec(row, rowScreenL, rowScreenR, rowScreenT, rowH, 0, result);
        return result;
    }

    private static void inspectRowRec(
            View view, int rowScreenL, int rowScreenR, int rowScreenT, int rowH,
            int depth, RowInspection out
    ) {
        if (view == null || depth > 8 || view.getVisibility() != View.VISIBLE) return;

        addRowTextCandidate(view.getContentDescription(), out.texts);

        if (view instanceof TextView tv) {
            addRowTextCandidate(tv.getText(), out.texts);
        }

        // Unobfuscated Android SDK AccessibilityNodeInfo + AccessibilityNodeProvider virtual nodes
        // (Litho's ComponentHost exposes song title/artist AND virtual 3-dot menu button bounds here!)
        if (out.texts.size() < 6 || out.virtualMenuRect == null) {
            extractAccessibilityInfoAndProvider(view, rowScreenL, rowScreenR, rowScreenT, rowH, out);
        }

        if (out.texts.size() < 4 && isLithoHost(view.getClass())) {
            extractLithoHostTexts(view, out.texts);
        }

        if (view instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                inspectRowRec(vg.getChildAt(i), rowScreenL, rowScreenR, rowScreenT, rowH, depth + 1, out);
            }
        }
    }

    private static void addRowTextCandidate(@Nullable CharSequence cs, List<String> out) {
        if (cs == null || cs.length() == 0 || out.size() >= 12) return;
        String s = cs.toString().trim();
        if (s.isEmpty() || isMenuContentDescription(s)) return;
        if (!out.contains(s)) {
            out.add(s);
        }
        // Split comma/bullet separated accessibility descriptions (e.g. "Song Title, Artist, 3:20")
        String[] parts = s.split("[,•·\\n]");
        if (parts.length > 1) {
            for (String part : parts) {
                String p = part.trim();
                if (p.length() >= 2 && !isMenuContentDescription(p)
                        && !out.contains(p) && out.size() < 12) {
                    out.add(p);
                }
            }
        }
    }

    private static void extractAccessibilityInfoAndProvider(
            View view, int rowScreenL, int rowScreenR, int rowScreenT, int rowH, RowInspection out
    ) {
        // 1. Direct View AccessibilityNodeInfo
        AccessibilityNodeInfo info = null;
        try {
            info = AccessibilityNodeInfo.obtain();
            view.onInitializeAccessibilityNodeInfo(info);
            addRowTextCandidate(info.getText(), out.texts);
            addRowTextCandidate(info.getContentDescription(), out.texts);
        } catch (Throwable ignored) {
        } finally {
            if (info != null) {
                try {
                    info.recycle();
                } catch (Throwable ignored) {}
            }
        }

        // 2. Virtual AccessibilityNodeProvider (used by Litho ComponentHost / ExploreByTouchHelper)
        try {
            AccessibilityNodeProvider provider = view.getAccessibilityNodeProvider();
            if (provider == null) return;

            AccessibilityNodeInfo hostInfo = null;
            int childCount = 0;
            try {
                hostInfo = provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID);
                if (hostInfo != null) {
                    addRowTextCandidate(hostInfo.getText(), out.texts);
                    addRowTextCandidate(hostInfo.getContentDescription(), out.texts);
                    childCount = Math.min(12, Math.max(0, hostInfo.getChildCount()));
                }
            } finally {
                if (hostInfo != null) {
                    try {
                        hostInfo.recycle();
                    } catch (Throwable ignored) {}
                }
            }

            int probeMax = Math.max(childCount, 6);
            int minW = Math.round(dpToPx(18f));
            int maxW = Math.round(dpToPx(68f));
            int rightTol = Math.round(dpToPx(32f));
            for (int vid = 0; vid < probeMax; vid++) {
                AccessibilityNodeInfo childInfo = null;
                try {
                    childInfo = provider.createAccessibilityNodeInfo(vid);
                    if (childInfo == null) continue;
                    CharSequence cText = childInfo.getText();
                    CharSequence cDesc = childInfo.getContentDescription();
                    addRowTextCandidate(cText, out.texts);
                    addRowTextCandidate(cDesc, out.texts);

                    // Detect virtual 3-dot overflow menu button bounds on the right edge
                    if (out.virtualMenuRect == null) {
                        childInfo.getBoundsInScreen(tmpA11yRect);
                        int bw = tmpA11yRect.width();
                        int bh = tmpA11yRect.height();
                        if (bw >= minW && bw <= maxW && bh >= minW && bh <= rowH + Math.round(dpToPx(8f))
                                && tmpA11yRect.right >= rowScreenR - rightTol
                                && tmpA11yRect.left > rowScreenL + (rowScreenR - rowScreenL) / 2
                                && tmpA11yRect.centerY() >= rowScreenT - Math.round(dpToPx(4f))
                                && tmpA11yRect.centerY() <= rowScreenT + rowH + Math.round(dpToPx(4f))) {
                            boolean isMenuDesc = (cDesc != null && isMenuContentDescription(cDesc.toString()))
                                    || (cText != null && isMenuContentDescription(cText.toString()));
                            if (isMenuDesc || childInfo.isClickable()) {
                                out.virtualMenuRect = new Rect(tmpA11yRect);
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (childInfo != null) {
                        try {
                            childInfo.recycle();
                        } catch (Throwable ignored) {}
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void extractLithoHostTexts(View host, List<String> out) {
        if (out.size() >= 12) return;
        Class<?> cls = host.getClass();

        // Strategy A: ComponentHost.getTextContent().getTextItems()
        try {
            Method getTc = getTextContentCache.get(cls);
            if (getTc == null) {
                getTc = findAccessibleMethod(cls, "getTextContent");
                getTextContentCache.put(cls, getTc);
            }
            if (getTc != MISSING_METHOD) {
                Object tc = getTc.invoke(host);
                if (tc != null) {
                    Class<?> tcCls = tc.getClass();
                    Method getItems = getTextItemsCache.get(tcCls);
                    if (getItems == null) {
                        getItems = findAccessibleMethod(tcCls, "getTextItems");
                        getTextItemsCache.put(tcCls, getItems);
                    }
                    if (getItems != MISSING_METHOD) {
                        Object items = getItems.invoke(tc);
                        if (items instanceof List<?> list) {
                            for (Object item : list) {
                                if (item instanceof CharSequence cs) {
                                    addRowTextCandidate(cs, out);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Strategy B: ComponentHost.getDrawables() -> TextDrawable.getText() or android.text.Layout field
        if (out.size() < 4) {
            try {
                Method getDr = getDrawablesCache.get(cls);
                if (getDr == null) {
                    getDr = findAccessibleMethod(cls, "getDrawables");
                    getDrawablesCache.put(cls, getDr);
                }
                if (getDr != MISSING_METHOD) {
                    Object drs = getDr.invoke(host);
                    if (drs instanceof List<?> list) {
                        for (Object d : list) {
                            if (d == null) continue;
                            extractDrawableText(d, out);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void extractDrawableText(Object drawable, List<String> out) {
        if (out.size() >= 12) return;
        Class<?> dCls = drawable.getClass();
        try {
            Method getText = drawableGetTextCache.get(dCls);
            if (getText == null) {
                getText = findAccessibleMethod(dCls, "getText");
                drawableGetTextCache.put(dCls, getText);
            }
            if (getText != MISSING_METHOD) {
                Object t = getText.invoke(drawable);
                if (t instanceof CharSequence cs) {
                    addRowTextCandidate(cs, out);
                    return;
                }
            }
        } catch (Throwable ignored) {}

        // R8-proof type-based scan: android.text.Layout and CharSequence fields on TextDrawable
        Field[] fields = textLayoutFieldsCache.get(dCls);
        if (fields == null) {
            List<Field> found = new ArrayList<>(2);
            for (Class<?> c = dCls; c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    for (Field f : c.getDeclaredFields()) {
                        Class<?> ft = f.getType();
                        if (Layout.class.isAssignableFrom(ft) || CharSequence.class.isAssignableFrom(ft)) {
                            f.setAccessible(true);
                            found.add(f);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            fields = found.isEmpty() ? NO_FIELDS : found.toArray(new Field[0]);
            textLayoutFieldsCache.put(dCls, fields);
        }
        for (Field f : fields) {
            try {
                Object val = f.get(drawable);
                if (val instanceof Layout layout) {
                    addRowTextCandidate(layout.getText(), out);
                } else if (val instanceof CharSequence cs) {
                    addRowTextCandidate(cs, out);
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
                m = findAccessibleMethod(cls, "getChildAdapterPosition", View.class);
                rvAdapterPosCache.put(cls, m);
            }
            if (m != MISSING_METHOD) {
                // Walk up to direct child of rv if row was nested inside a shelf container
                View cur = child;
                while (cur != null && cur.getParent() != rv && cur.getParent() instanceof View pv) {
                    cur = pv;
                }
                if (cur != null && cur.getParent() == rv) {
                    Object res = m.invoke(rv, cur);
                    if (res instanceof Integer pos) return pos;
                }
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

        @Nullable String boundStateKey = null;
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
            this.boundStateKey = track.stateKey();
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
            this.boundStateKey = null;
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
    private static View findVisibleToolbar(
            View view, @Nullable View playerPage, @Nullable View pivotBar,
            int originScreenT, int depth
    ) {
        if (view == null || depth > 24 || view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0.1f) {
            return null;
        }
        if (view == playerPage || view == pivotBar || OVERLAY_TAG.equals(view.getTag())) return null;
        Class<?> cls = view.getClass();
        if (cls.getName().startsWith("app.morphe.extension.")) return null;
        if (isSubclassOf(cls, "Toolbar") && view.getHeight() > 0 && view.getHeight() <= Math.round(dpToPx(150f))) {
            view.getLocationOnScreen(tmpLoc3);
            if (tmpLoc3[1] - originScreenT <= Math.round(dpToPx(120f))) {
                return view;
            }
        }
        if (view instanceof ViewGroup vg && !(isSubclassOf(cls, "RecyclerView") && isVerticalScrollableContainer(vg))) {
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View found = findVisibleToolbar(vg.getChildAt(i), playerPage, pivotBar, originScreenT, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean isLithoHost(Class<?> cls) {
        return isSubclassOf(cls, "ComponentHost") || isSubclassOf(cls, "LithoView");
    }

    private static boolean isSubclassOf(Class<?> cls, String needle) {
        Map<String, Boolean> map = classHierarchyCache.get(cls);
        if (map != null) {
            Boolean cached = map.get(needle);
            if (cached != null) return cached;
        } else {
            map = new HashMap<>(8);
            classHierarchyCache.put(cls, map);
        }
        boolean matched = false;
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            if (cur.getName().contains(needle)) {
                matched = true;
                break;
            }
        }
        map.put(needle, matched);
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
        long lastPrefixHash = 0L;
        boolean overflowed = false;

        CaptureBuffer(@Nullable String url) {
            this.url = url;
        }
    }

    private static final class RowCandidate {
        final View view;
        final int screenL;
        final int screenT;
        final int screenR;
        final int topInOrigin;
        final int height;

        RowCandidate(View view, int screenL, int screenT, int screenR, int topInOrigin, int height) {
            this.view = view;
            this.screenL = screenL;
            this.screenT = screenT;
            this.screenR = screenR;
            this.topInOrigin = topInOrigin;
            this.height = height;
        }
    }

    private static final class RowInspection {
        final List<String> texts = new ArrayList<>(6);
        @Nullable Rect virtualMenuRect = null;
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

        String stateKey() {
            if (isValidVideoId(videoId)) return videoId;
            return "pending:" + normTitle + "|" + normSubtitle;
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
        boolean hasConfirmedBackNav = false;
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
