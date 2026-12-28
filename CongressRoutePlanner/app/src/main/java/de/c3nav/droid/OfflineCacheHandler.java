package de.c3nav.droid;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * Serves the c3nav web app through a persistent device cache.
 *
 * - HTML and API responses are loaded from the network when possible (so the
 *   map stays up to date) and fall back to the cached copy when the network is
 *   slow, flaky or gone.
 * - Tiles and hashed static assets are served from the cache first, which
 *   makes the map render immediately and reliably even at a crowded venue.
 * - Every successful GET response is stored on the device.
 */
public class OfflineCacheHandler {
    private static final String TAG = "c3navOffline";
    static final String PREF_MAP_UPDATE = "offlineMapUpdate";
    private static final int MAX_BODY_BYTES = 64 * 1024 * 1024;
    private static final Pattern TILE_PATH = Pattern.compile("^/\\d+/-?\\d+/-?\\d+/-?\\d+/[^/]+\\.(webp|png)$");

    public static class FetchResult {
        public int status;
        public String contentType;
        public String encoding;
        public String etag;
        public byte[] body;
        public String finalUrl;
    }

    private final Context context;
    private final MapCache cache;
    private final String instanceBaseUrl;
    private final String instanceHost;
    private final SharedPreferences prefs;
    private final ExecutorService revalidateExecutor = Executors.newFixedThreadPool(2);
    private final Set<String> revalidating = Collections.synchronizedSet(new HashSet<String>());
    private volatile long backoffUntil = 0;

    public OfflineCacheHandler(Context context, String instanceBaseUrl, MapCache cache) {
        this.context = context.getApplicationContext();
        this.cache = cache;
        String base = instanceBaseUrl;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        this.instanceBaseUrl = base;
        this.instanceHost = Uri.parse(base).getHost();
        this.prefs = this.context.getSharedPreferences("c3nav_offline", Context.MODE_PRIVATE);
    }

    public MapCache getCache() {
        return cache;
    }

    public String getInstanceBaseUrl() {
        return instanceBaseUrl;
    }

    public boolean isCacheableHost(String host) {
        if (host == null) return false;
        host = host.toLowerCase(Locale.US);
        return host.equals(instanceHost) || host.equals("c3nav.de") || host.endsWith(".c3nav.de");
    }

    public WebResourceResponse intercept(WebResourceRequest request) {
        try {
            if (request == null || request.getUrl() == null) return null;
            String method = request.getMethod();
            if (method == null || !method.equalsIgnoreCase("GET")) return null;
            Uri uri = request.getUrl();
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) return null;
            String host = uri.getHost();
            if (!isCacheableHost(host)) return null;
            Map<String, String> requestHeaders = request.getRequestHeaders();
            if (requestHeaders != null) {
                for (String key : requestHeaders.keySet()) {
                    if (key != null && key.equalsIgnoreCase("Range")) return null;
                }
            }
            String url = uri.toString();
            String path = uri.getPath() == null ? "/" : uri.getPath();
            boolean tile = !host.equalsIgnoreCase(instanceHost) || TILE_PATH.matcher(path).matches();
            boolean immutable = path.startsWith("/static/");
            if (tile || immutable) {
                return serveCacheFirst(url, requestHeaders, tile);
            }
            return serveNetworkFirst(url, path, requestHeaders);
        } catch (Exception e) {
            Log.w(TAG, "request interception failed", e);
            return null;
        }
    }

    private WebResourceResponse serveCacheFirst(String url, Map<String, String> requestHeaders, boolean tile) {
        MapCache.Entry cached = cache.get(url);
        if (cached != null && cached.status == 200) {
            FileInputStream in = null;
            try {
                in = new FileInputStream(cache.getBodyFile(cached));
            } catch (IOException e) {
                in = null;
            }
            if (in != null) {
                if (tile) maybeRevalidateTile(url, cached);
                return buildResponse(cached.contentType, cached.encoding, 200, in);
            }
        }
        if (!canUseNetwork(cached == null)) return null;
        FetchResult result = fetch(url, requestHeaders, 4000, 8000);
        if (result == null) {
            networkFailed();
            return null;
        }
        networkSucceeded();
        if (result.status == 200 && result.body != null) {
            String mapUpdate = tile ? currentMapUpdate() : null;
            try {
                cache.put(url, result.body, result.contentType, result.encoding, result.etag, mapUpdate);
            } catch (IOException e) {
                Log.w(TAG, "could not cache " + url, e);
            }
            return buildResponse(result.contentType, result.encoding, 200, new ByteArrayInputStream(result.body));
        }
        return buildResponse(result);
    }

    private WebResourceResponse serveNetworkFirst(String url, String path, Map<String, String> requestHeaders) {
        MapCache.Entry cached = cache.get(url);
        if (canUseNetwork(cached == null)) {
            Map<String, String> headers = new HashMap<>();
            if (requestHeaders != null) headers.putAll(requestHeaders);
            if (cached != null && cached.etag != null) headers.put("If-None-Match", cached.etag);
            FetchResult result = fetch(url, headers, 2000, 3000);
            if (result != null) {
                networkSucceeded();
                if (result.status == 304 && cached != null) {
                    cache.updateAfterRevalidation(url, result.etag, null);
                    return openCached(cached);
                }
                if (result.status == 200 && result.body != null) {
                    boolean api = path.startsWith("/api/");
                    if (api && !isJson(result.contentType)) {
                        // e.g. a captive portal or error page instead of API JSON
                        if (cached != null) return openCached(cached);
                        return buildResponse(result.contentType, result.encoding, 200, new ByteArrayInputStream(result.body));
                    }
                    try {
                        cache.put(url, result.body, result.contentType, result.encoding, result.etag, null);
                    } catch (IOException e) {
                        Log.w(TAG, "could not cache " + url, e);
                    }
                    recordMapUpdate(url, result.body);
                    return buildResponse(result.contentType, result.encoding, 200, new ByteArrayInputStream(result.body));
                }
                if (cached != null && (result.status >= 500 || result.status == 429 || result.status == 403)) {
                    return openCached(cached);
                }
                return buildResponse(result);
            }
            networkFailed();
        }
        if (cached != null) return openCached(cached);
        return null;
    }

    private WebResourceResponse openCached(MapCache.Entry cached) {
        try {
            return buildResponse(cached.contentType, cached.encoding, 200, new FileInputStream(cache.getBodyFile(cached)));
        } catch (IOException e) {
            Log.w(TAG, "cached body missing for " + cached.url, e);
            return null;
        }
    }

    private boolean isJson(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.US).contains("json");
    }

    private boolean canUseNetwork(boolean cacheMiss) {
        if (!isNetworkAvailable()) return false;
        if (cacheMiss) return true;
        return System.currentTimeMillis() >= backoffUntil;
    }

    private void networkFailed() {
        backoffUntil = System.currentTimeMillis() + 10000;
    }

    private void networkSucceeded() {
        backoffUntil = 0;
    }

    private String currentMapUpdate() {
        return prefs.getString(PREF_MAP_UPDATE, null);
    }

    private void recordMapUpdate(String url, byte[] body) {
        if (body == null) return;
        if (!(url.endsWith("/updates/fetch") || url.endsWith("/updates/fetch/"))) return;
        try {
            JSONObject o = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String mu = o.optString("last_map_update", null);
            if (mu != null && !mu.isEmpty() && !"null".equals(mu)) {
                prefs.edit().putString(PREF_MAP_UPDATE, mu).apply();
            }
        } catch (Exception e) {
            Log.d(TAG, "could not parse updates/fetch response", e);
        }
    }

    private void maybeRevalidateTile(final String url, MapCache.Entry cached) {
        final String mapUpdate = currentMapUpdate();
        if (mapUpdate == null || mapUpdate.equals(cached.mapUpdate)) return;
        if (!isNetworkAvailable()) return;
        if (!revalidating.add(url)) return;
        final Map<String, String> headers = new HashMap<>();
        if (cached.etag != null) headers.put("If-None-Match", cached.etag);
        revalidateExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    FetchResult result = fetch(url, headers, 4000, 8000);
                    if (result == null) return;
                    if (result.status == 304) {
                        cache.updateAfterRevalidation(url, result.etag, mapUpdate);
                    } else if (result.status == 200 && result.body != null) {
                        cache.put(url, result.body, result.contentType, result.encoding, result.etag, mapUpdate);
                    }
                } catch (IOException e) {
                    Log.d(TAG, "tile revalidation failed for " + url, e);
                } finally {
                    revalidating.remove(url);
                }
            }
        });
    }

    private WebResourceResponse buildResponse(String contentType, String encoding, int status, InputStream data) {
        String mime = "application/octet-stream";
        String charset = encoding;
        if (contentType != null) {
            String[] parts = contentType.split(";");
            if (!parts[0].trim().isEmpty()) mime = parts[0].trim();
            for (int i = 1; i < parts.length; i++) {
                String p = parts[i].trim();
                if (p.toLowerCase(Locale.US).startsWith("charset=")) {
                    charset = p.substring("charset=".length()).trim().replace("\"", "");
                }
            }
        }
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("Access-Control-Allow-Origin", "*");
        return new WebResourceResponse(mime, charset, status, status == 200 ? "OK" : "Error", headers, data);
    }

    private WebResourceResponse buildResponse(FetchResult result) {
        InputStream in = result.body != null ? new ByteArrayInputStream(result.body) : new ByteArrayInputStream(new byte[0]);
        return buildResponse(result.contentType, result.encoding, result.status, in);
    }

    @SuppressWarnings("deprecation")
    public boolean isNetworkAvailable() {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            NetworkInfo info = cm.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * Performs a GET request (following redirects, storing cookies in the
     * WebView cookie jar) and returns the complete response. Used both for
     * intercepted WebView requests and by the offline map downloader.
     */
    public FetchResult fetch(String url, Map<String, String> requestHeaders, int connectTimeout, int readTimeout) {
        try {
            return fetchInternal(url, requestHeaders, connectTimeout, readTimeout);
        } catch (IOException e) {
            Log.d(TAG, "fetch failed: " + url + " (" + e.getMessage() + ")");
            return null;
        }
    }

    private FetchResult fetchInternal(String url, Map<String, String> requestHeaders, int connectTimeout, int readTimeout) throws IOException {
        String current = url;
        for (int redirect = 0; redirect <= 5; redirect++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(connectTimeout);
                conn.setReadTimeout(readTimeout);
                conn.setRequestMethod("GET");
                conn.setUseCaches(false);
                String[] forward = {"Accept", "Accept-Language", "User-Agent", "X-API-Key", "Referer", "Origin"};
                for (String name : forward) {
                    String value = getHeaderIgnoreCase(requestHeaders, name);
                    if (value != null) conn.setRequestProperty(name, value);
                }
                if (redirect == 0) {
                    String inm = getHeaderIgnoreCase(requestHeaders, "If-None-Match");
                    if (inm != null) conn.setRequestProperty("If-None-Match", inm);
                }
                if (conn.getRequestProperty("User-Agent") == null) {
                    conn.setRequestProperty("User-Agent", "c3navClient/Android/" + android.os.Build.VERSION.SDK_INT);
                }
                String cookie = CookieManager.getInstance().getCookie(current);
                if (cookie != null && !cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);
                conn.connect();
                int status = conn.getResponseCode();
                captureCookies(conn, current);
                FetchResult result = new FetchResult();
                result.status = status;
                result.contentType = conn.getContentType();
                result.etag = conn.getHeaderField("ETag");
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location != null) {
                        current = new URL(new URL(current), location).toString();
                        conn.disconnect();
                        continue;
                    }
                }
                result.finalUrl = current;
                if (status == 304 || status == 204) {
                    conn.disconnect();
                    return result;
                }
                InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (is != null) {
                    try {
                        result.body = readAll(is);
                    } finally {
                        is.close();
                    }
                }
                return result;
            } catch (IOException e) {
                conn.disconnect();
                throw e;
            }
        }
        throw new IOException("too many redirects");
    }

    private static String getHeaderIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) return entry.getValue();
        }
        return null;
    }

    private static void captureCookies(HttpURLConnection conn, String url) {
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers == null) return;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase("Set-Cookie") && entry.getValue() != null) {
                for (String value : entry.getValue()) {
                    try {
                        CookieManager.getInstance().setCookie(url, value);
                    } catch (Exception e) {
                        Log.w(TAG, "could not store cookie", e);
                    }
                }
            }
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int r;
        while ((r = in.read(buf)) != -1) {
            out.write(buf, 0, r);
            if (out.size() > MAX_BODY_BYTES) throw new IOException("response too large");
        }
        return out.toByteArray();
    }
}
