package de.c3nav.droid;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Downloads everything the c3nav web app needs to show the map into the
 * persistent {@link MapCache}: HTML, CSS, JS, fonts, all map location data,
 * all location geometries and details, plus the map tiles for every level
 * from the lowest zoom level up to a chosen maximum zoom level.
 */
public class OfflineMapDownloader {
    private static final String TAG = "c3navOffline";
    public static final int MAX_ZOOM_OVERVIEW = 3;
    public static final int MAX_ZOOM_STANDARD = 4;
    public static final int MAX_ZOOM_FULL = 5;
    public static final String PREF_DOWNLOADED_AT = "offlineMapDownloadedAt";
    public static final String PREF_MAX_ZOOM = "offlineMapMaxZoom";
    public static final String PREF_THEME = "offlineMapTheme";
    private static final int MIN_ZOOM = -2;
    private static final int TILE_WORKERS = 8;
    private static final int API_WORKERS = 8;

    private static final Pattern HREF_SRC = Pattern.compile("(?:href|src)\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern CSS_URL = Pattern.compile("url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ABSOLUTE_STATIC = Pattern.compile("(/static/[^\"'()\\s<>]+)");

    public interface Listener {
        void onProgress(Progress progress);
        void onFinished(boolean success, boolean cancelled, String message);
    }

    public static class Progress {
        public String phase;
        public int done;
        public int total;
        public long bytes;
        public boolean indeterminate;
    }

    private static class CancelledException extends Exception {
    }

    private static class TileGroup {
        final String levelId;
        final int z;
        final int x0;
        final int y0;
        final int width;
        final int height;

        TileGroup(String levelId, int z, int x0, int y0, int width, int height) {
            this.levelId = levelId;
            this.z = z;
            this.x0 = x0;
            this.y0 = y0;
            this.width = width;
            this.height = height;
        }
    }

    private final Context context;
    private final OfflineCacheHandler http;
    private final MapCache cache;
    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final String baseUrl;
    private volatile boolean running = false;
    private volatile boolean cancelled = false;
    private volatile Listener listener;
    private final AtomicLong totalBytes = new AtomicLong();

    public OfflineMapDownloader(Context context, OfflineCacheHandler http) {
        this.context = context.getApplicationContext();
        this.http = http;
        this.cache = http.getCache();
        this.prefs = this.context.getSharedPreferences("c3nav_offline", Context.MODE_PRIVATE);
        this.baseUrl = http.getInstanceBaseUrl();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    public void cancel() {
        cancelled = true;
    }

    public void start(final int maxZoom) {
        if (running) return;
        running = true;
        cancelled = false;
        totalBytes.set(0);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runDownload(maxZoom);
            }
        }, "offline-map-download");
        t.start();
    }

    private void runDownload(int maxZoom) {
        boolean success = true;
        String message = null;
        try {
            message = doDownload(maxZoom);
        } catch (CancelledException e) {
            success = false;
        } catch (Exception e) {
            Log.e(TAG, "offline map download failed", e);
            success = false;
            message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
        running = false;
        final boolean ok = success && !cancelled;
        final boolean wasCancelled = cancelled;
        final String msg = message;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) l.onFinished(ok, wasCancelled, msg);
            }
        });
    }

    private void emit(String phase, int done, int total, boolean indeterminate) {
        final Progress p = new Progress();
        p.phase = phase;
        p.done = done;
        p.total = total;
        p.bytes = totalBytes.get();
        p.indeterminate = indeterminate;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) l.onProgress(p);
            }
        });
    }

    private void checkCancelled() throws CancelledException {
        if (cancelled) throw new CancelledException();
    }

    private String doDownload(int maxZoom) throws Exception {
        emit("Preparing", 0, 0, true);
        String home = baseUrl + "/";
        OfflineCacheHandler.FetchResult homeResult = fetchWithRetry(home, null, 8000, 12000);
        if (homeResult == null || homeResult.status != 200 || homeResult.body == null) {
            throw new IOException("c3nav page could not be loaded");
        }
        checkCancelled();
        String html = new String(homeResult.body, StandardCharsets.UTF_8);
        cache.put(home, homeResult.body, homeResult.contentType, homeResult.encoding, homeResult.etag, null);
        totalBytes.addAndGet(homeResult.body.length);

        String tileServer = attr(html, "data-tile-server");
        String levelsJson = attr(html, "data-levels");
        String boundsJson = attr(html, "data-bounds");
        if (tileServer == null || levelsJson == null || boundsJson == null) {
            throw new IOException("c3nav page has an unexpected format");
        }
        tileServer = unescapeAttribute(tileServer);
        if (!tileServer.endsWith("/")) tileServer += "/";
        final String tileServerBase = tileServer;
        JSONArray levels = new JSONArray(levelsJson);
        JSONArray bounds = new JSONArray(boundsJson);
        double minLng = bounds.getJSONArray(0).getDouble(0);
        double minLat = bounds.getJSONArray(0).getDouble(1);
        double maxLng = bounds.getJSONArray(1).getDouble(0);
        double maxLat = bounds.getJSONArray(1).getDouble(1);
        JSONObject themes = parseThemes(html);
        String themeId = parseActiveTheme(html);
        if (themeId == null || themeId.isEmpty()) themeId = "0";

        // 1. static app files (HTML references, inline CSS, marker icons)
        emit("Downloading app files", 0, 0, true);
        LinkedHashSet<String> pending = new LinkedHashSet<>();
        collectStaticRefs(html, home, pending);
        String[] extra = {
                "/static/img/marker-icon-default.png", "/static/img/marker-icon-default-2x.png",
                "/static/img/marker-icon-origin.png", "/static/img/marker-icon-origin-2x.png",
                "/static/img/marker-icon-destination.png", "/static/img/marker-icon-destination-2x.png",
                "/static/img/marker-icon-nearby.png", "/static/img/marker-icon-nearby-2x.png",
                "/static/img/marker-shadow.png",
                "/static/leaflet/images/marker-icon.png", "/static/leaflet/images/marker-icon-2x.png",
                "/static/leaflet/images/marker-shadow.png", "/static/leaflet/images/layers.png",
                "/static/leaflet/images/layers-2x.png",
                "/static/material-symbols/MaterialSymbolsOutlined.codepoints"
        };
        for (String p : extra) pending.add(absoluteUrl(home, p));
        Set<String> seenStatic = new HashSet<>();
        int staticDone = 0;
        int staticFailed = 0;
        while (!pending.isEmpty()) {
            checkCancelled();
            String url = pending.iterator().next();
            pending.remove(url);
            if (!seenStatic.add(url)) continue;
            emit("Downloading app files", staticDone, seenStatic.size() + pending.size(), true);
            OfflineCacheHandler.FetchResult r = fetchWithRetry(url, null, 6000, 10000);
            staticDone++;
            if (r != null && r.status == 200 && r.body != null) {
                cache.put(url, r.body, r.contentType, r.encoding, r.etag, null);
                totalBytes.addAndGet(r.body.length);
                boolean css = (r.contentType != null && r.contentType.toLowerCase(Locale.US).contains("css")) || url.endsWith(".css");
                if (css) {
                    LinkedHashSet<String> nested = new LinkedHashSet<>();
                    collectCssRefs(new String(r.body, StandardCharsets.UTF_8), url, nested);
                    pending.addAll(nested);
                }
            } else {
                staticFailed++;
            }
        }

        // 2. API session, locations, map data
        emit("Downloading map data", 0, 0, true);
        String apiBase = baseUrl + "/api/v2/";
        String sessionUrl = apiBase + "auth/session/";
        OfflineCacheHandler.FetchResult session = fetchWithRetry(sessionUrl, null, 8000, 12000);
        if (session == null || session.status != 200 || session.body == null) {
            throw new IOException("c3nav API session could not be loaded");
        }
        checkCancelled();
        cache.put(sessionUrl, session.body, session.contentType, session.encoding, session.etag, null);
        totalBytes.addAndGet(session.body.length);
        String apiKey = "";
        try {
            apiKey = new JSONObject(new String(session.body, StandardCharsets.UTF_8)).optString("key", "");
        } catch (Exception e) {
            Log.w(TAG, "could not parse API session", e);
        }
        Map<String, String> apiHeaders = new HashMap<>();
        apiHeaders.put("Accept", "application/json");
        if (!apiKey.isEmpty()) apiHeaders.put("X-API-Key", apiKey);

        String locationsUrl = apiBase + "map/locations/?searchable=true";
        OfflineCacheHandler.FetchResult locResult = fetchWithRetry(locationsUrl, apiHeaders, 8000, 20000);
        if (locResult == null || locResult.status != 200 || locResult.body == null) {
            throw new IOException("map locations could not be loaded");
        }
        checkCancelled();
        cache.put(locationsUrl, locResult.body, locResult.contentType, locResult.encoding, locResult.etag, null);
        totalBytes.addAndGet(locResult.body.length);
        JSONArray locations = new JSONArray(new String(locResult.body, StandardCharsets.UTF_8));

        List<String> apiUrls = new ArrayList<>();
        apiUrls.add(apiBase + "map/load/");
        apiUrls.add(apiBase + "updates/fetch/");
        apiUrls.add(apiBase + "updates/fetch");
        try {
            Iterator<String> themeKeys = themes.keys();
            while (themeKeys.hasNext()) {
                apiUrls.add(apiBase + "map/legend/" + themeKeys.next() + "/");
            }
        } catch (Exception ignored) {
        }
        LinkedHashSet<String> iconRefs = new LinkedHashSet<>();
        for (int i = 0; i < locations.length(); i++) {
            JSONObject loc = locations.optJSONObject(i);
            if (loc == null) continue;
            String id = loc.optString("id", "");
            if (!id.isEmpty()) {
                apiUrls.add(apiBase + "map/locations/" + id + "/geometry/");
                apiUrls.add(apiBase + "map/locations/" + id + "/display");
            }
            String icon = loc.optString("effective_icon", "");
            if (icon.contains(".")) iconRefs.add(absoluteUrl(home, "/static/site/img/icons/" + icon));
            String rawIcon = loc.optString("icon", "");
            if (rawIcon.contains(".")) iconRefs.add(absoluteUrl(home, "/static/site/img/icons/" + rawIcon));
        }
        for (String iconUrl : iconRefs) {
            if (!seenStatic.contains(iconUrl)) {
                OfflineCacheHandler.FetchResult r = fetchWithRetry(iconUrl, null, 6000, 10000);
                if (r != null && r.status == 200 && r.body != null) {
                    cache.put(iconUrl, r.body, r.contentType, r.encoding, r.etag, null);
                    totalBytes.addAndGet(r.body.length);
                }
            }
        }

        final AtomicInteger apiDone = new AtomicInteger();
        final AtomicInteger apiErrors = new AtomicInteger();
        final int apiTotal = apiUrls.size();
        final Map<String, String> apiHeadersFinal = apiHeaders;
        ExecutorService apiPool = Executors.newFixedThreadPool(API_WORKERS);
        try {
            final AtomicInteger apiIndex = new AtomicInteger();
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < API_WORKERS; w++) {
                futures.add(apiPool.submit(new Runnable() {
                    @Override
                    public void run() {
                        while (!cancelled) {
                            int idx = apiIndex.getAndIncrement();
                            if (idx >= apiUrls.size()) return;
                            String url = apiUrls.get(idx);
                            OfflineCacheHandler.FetchResult r = fetchWithRetry(url, apiHeadersFinal, 8000, 15000);
                            if (r != null && r.status == 200 && r.body != null) {
                                try {
                                    cache.put(url, r.body, r.contentType, r.encoding, r.etag, null);
                                    totalBytes.addAndGet(r.body.length);
                                    if (url.endsWith("/updates/fetch") || url.endsWith("/updates/fetch/")) {
                                        recordMapUpdate(r.body);
                                    }
                                } catch (IOException e) {
                                    Log.w(TAG, "could not store " + url, e);
                                }
                            } else {
                                apiErrors.incrementAndGet();
                            }
                            emit("Downloading map data", apiDone.incrementAndGet(), apiUrls.size(), false);
                        }
                    }
                }));
            }
            for (Future<?> f : futures) {
                try {
                    f.get();
                } catch (Exception ignored) {
                }
            }
        } finally {
            apiPool.shutdown();
        }
        checkCancelled();

        // 3. tiles for every level and zoom level
        List<TileGroup> groups = new ArrayList<>();
        long tileTotal = 0;
        for (int li = 0; li < levels.length(); li++) {
            Object levelValue = levels.getJSONArray(li).get(0);
            String levelId = String.valueOf(levelValue);
            for (int z = MIN_ZOOM; z <= maxZoom; z++) {
                double scale = Math.pow(2, z) / 256.0;
                int x0 = (int) Math.floor(minLng * scale);
                int x1 = (int) Math.floor(maxLng * scale);
                int y0 = (int) Math.floor(-maxLat * scale);
                int y1 = (int) Math.floor(-minLat * scale);
                if (x1 < x0 || y1 < y0) continue;
                int width = x1 - x0 + 1;
                int height = y1 - y0 + 1;
                groups.add(new TileGroup(levelId, z, x0, y0, width, height));
                tileTotal += (long) width * height;
            }
        }
        final int tileTotalInt = tileTotal > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) tileTotal;
        final String mapUpdate = prefs.getString(OfflineCacheHandler.PREF_MAP_UPDATE, null);
        final String tileTheme = themeId;
        emit("Downloading map tiles", 0, tileTotalInt, false);

        final AtomicInteger tilesDone = new AtomicInteger();
        final AtomicInteger tileErrors = new AtomicInteger();
        final AtomicInteger lastPercent = new AtomicInteger(-1);
        ExecutorService tilePool = Executors.newFixedThreadPool(TILE_WORKERS + 2);
        try {
            for (final TileGroup g : groups) {
                checkCancelled();
                final int count = g.width * g.height;
                final AtomicInteger next = new AtomicInteger();
                List<Future<?>> futures = new ArrayList<>();
                int workers = Math.min(TILE_WORKERS, count);
                for (int w = 0; w < workers; w++) {
                    futures.add(tilePool.submit(new Runnable() {
                        @Override
                        public void run() {
                            while (!cancelled) {
                                int i = next.getAndIncrement();
                                if (i >= count) return;
                                int x = g.x0 + (i % g.width);
                                int y = g.y0 + (i / g.width);
                                String url = tileServerBase + g.levelId + "/" + g.z + "/" + x + "/" + y + "/" + tileTheme + ".webp";
                                MapCache.Entry cached = cache.get(url);
                                Map<String, String> headers = null;
                                if (cached != null && cached.etag != null) {
                                    headers = new HashMap<>();
                                    headers.put("If-None-Match", cached.etag);
                                }
                                OfflineCacheHandler.FetchResult r = http.fetch(url, headers, 4000, 8000);
                                if (r == null) r = http.fetch(url, headers, 4000, 8000);
                                try {
                                    if (r != null && r.status == 304 && cached != null) {
                                        cache.updateAfterRevalidation(url, r.etag, mapUpdate);
                                    } else if (r != null && r.status == 200 && r.body != null) {
                                        cache.put(url, r.body, r.contentType, r.encoding, r.etag, mapUpdate);
                                        totalBytes.addAndGet(r.body.length);
                                    } else if (r == null && cached == null) {
                                        tileErrors.incrementAndGet();
                                    } else if (r != null && r.status != 404 && r.status != 403 && cached == null) {
                                        tileErrors.incrementAndGet();
                                    }
                                } catch (IOException e) {
                                    tileErrors.incrementAndGet();
                                }
                                int done = tilesDone.incrementAndGet();
                                int pct = tileTotalInt == 0 ? 100 : (int) ((long) done * 100 / tileTotalInt);
                                if (pct != lastPercent.get()) {
                                    lastPercent.set(pct);
                                    emit("Downloading map tiles", done, tileTotalInt, false);
                                }
                            }
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (Exception ignored) {
                    }
                }
            }
        } finally {
            tilePool.shutdown();
        }
        checkCancelled();
        emit("Finishing", tileTotalInt, tileTotalInt, false);

        prefs.edit()
                .putLong(PREF_DOWNLOADED_AT, System.currentTimeMillis())
                .putInt(PREF_MAX_ZOOM, maxZoom)
                .putString(PREF_THEME, themeId)
                .apply();

        String result = String.format(Locale.US, "%d tiles", tilesDone.get());
        if (staticFailed > 0 || apiErrors.get() > 0 || tileErrors.get() > 0) {
            result += String.format(Locale.US, ", %d app files / %d map data / %d tiles failed",
                    staticFailed, apiErrors.get(), tileErrors.get());
        }
        return result;
    }

    private void recordMapUpdate(byte[] body) {
        try {
            JSONObject o = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String mu = o.optString("last_map_update", null);
            if (mu != null && !mu.isEmpty() && !"null".equals(mu)) {
                prefs.edit().putString(OfflineCacheHandler.PREF_MAP_UPDATE, mu).apply();
            }
        } catch (Exception ignored) {
        }
    }

    private OfflineCacheHandler.FetchResult fetchWithRetry(String url, Map<String, String> headers, int connectTimeout, int readTimeout) {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (cancelled) return null;
            OfflineCacheHandler.FetchResult r = http.fetch(url, headers, connectTimeout, readTimeout);
            if (r != null && ((r.status >= 200 && r.status < 400) || r.status == 404 || r.status == 403)) return r;
        }
        return null;
    }

    private static void collectStaticRefs(String text, String base, Set<String> out) {
        Matcher m = ABSOLUTE_STATIC.matcher(text);
        while (m.find()) {
            out.add(absoluteUrl(base, unescapeAttribute(m.group(1))));
        }
        Matcher h = HREF_SRC.matcher(text);
        while (h.find()) {
            String ref = unescapeAttribute(h.group(1));
            if (ref.startsWith("data:") || ref.startsWith("#") || ref.startsWith("javascript:")) continue;
            String abs = absoluteUrl(base, ref);
            if (abs.startsWith("http://") || abs.startsWith("https://")) {
                try {
                    if (abs.startsWith(base) && (ref.contains(".css") || ref.contains(".js") || ref.contains(".png")
                            || ref.contains(".webp") || ref.contains(".svg") || ref.contains(".woff") || ref.contains(".gif")
                            || ref.contains("/static/"))) {
                        out.add(abs);
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void collectCssRefs(String css, String cssUrl, Set<String> out) {
        Matcher m = CSS_URL.matcher(css);
        while (m.find()) {
            String ref = m.group(1).trim();
            if (ref.startsWith("data:") || ref.startsWith("#")) continue;
            String abs = absoluteUrl(cssUrl, ref);
            if (abs.startsWith("http://") || abs.startsWith("https://")) out.add(abs);
        }
    }

    private static String absoluteUrl(String base, String ref) {
        try {
            return new URL(new URL(base), ref).toString();
        } catch (Exception e) {
            return ref;
        }
    }

    private static String attr(String html, String name) {
        Matcher m = Pattern.compile(Pattern.quote(name) + "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')").matcher(html);
        if (m.find()) return m.group(1) != null ? m.group(1) : m.group(2);
        return null;
    }

    private static String unescapeAttribute(String value) {
        return value.replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"");
    }

    private static JSONObject parseThemes(String html) {
        Matcher m = Pattern.compile("<script[^>]*id=[\"']c3nav-themes[\"'][^>]*>(.*?)</script>", Pattern.DOTALL).matcher(html);
        if (m.find()) {
            try {
                return new JSONObject(m.group(1));
            } catch (Exception ignored) {
            }
        }
        return new JSONObject();
    }

    private static String parseActiveTheme(String html) {
        Matcher m = Pattern.compile("<script[^>]*id=[\"']c3nav-active-theme[\"'][^>]*>(.*?)</script>", Pattern.DOTALL).matcher(html);
        if (m.find()) return m.group(1).replace("\"", "").trim();
        return null;
    }
}
