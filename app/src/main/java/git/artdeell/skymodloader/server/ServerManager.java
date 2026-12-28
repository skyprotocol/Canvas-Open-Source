package git.artdeell.skymodloader.server;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.net.ssl.SSLContext;

import git.artdeell.skymodloader.R;

public class ServerManager {
    private static final String TAG = "ServerManager";
    public static final String PREFS_NAME = "package_configs";
    public static final String KEY_CUSTOM_SERVER = "custom_server";
    public static final String KEY_SERVER_HOST = "server_host";
    public static final String KEY_LOCAL_SERVER = "local_server_enabled";
    public static final String DEFAULT_HOST = "";
    public static final String LOCAL_SERVER_HOST = "127.0.0.1";
    public static final int DEFAULT_LOCAL_HTTP_PORT = 8080;
    public static final int DEFAULT_LOCAL_SKYNET_PORT = 5413;

    private static LocalHttpServer localServer;

    public static String getDefaultHost() {
        return DEFAULT_HOST;
    }

    public static SharedPreferences getPrefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static String sanitizeHost(String host) {
        if (host == null) return "";
        return host.trim().replaceFirst("^https?://", "").replaceAll("/.*$", "");
    }

    public static boolean isCustomServerEnabled(Context context) {
        return getPrefs(context).getBoolean(KEY_CUSTOM_SERVER, false) || isLocalServerEnabled(context);
    }

    public static boolean isLocalServerEnabled(Context context) {
        return getPrefs(context).getBoolean(KEY_LOCAL_SERVER, false);
    }

    public static void setLocalServerEnabled(Context context, boolean enabled) {
        getPrefs(context).edit().putBoolean(KEY_LOCAL_SERVER, enabled).apply();
        if (enabled) {
            ensureLocalServerStarted(context);
        } else {
            stopLocalServer();
        }
    }

    private static final String REMOTE_CATALOG_COMMITS_API =
        "https://api.github.com/repos/MisterGatto/useful_zip/commits?path=local_server.zip&per_page=1";
    private static final String REMOTE_CATALOG_RAW_URL =
        "https://raw.githubusercontent.com/MisterGatto/useful_zip/main/local_server.zip";
    private static final String KEY_REMOTE_CATALOG_TAG = "local_server_remote_catalog_tag";
    private static final int MAX_CATALOG_ZIP_BYTES = 20 * 1024 * 1024;
    private static final AtomicBoolean catalogSyncRunning = new AtomicBoolean(false);

    public static synchronized LocalHttpServer ensureLocalServerStarted(Context context) {
        if (localServer != null && localServer.isRunning()) {
            if (!LocalEnetBridge.isRunning()) {
                LocalEnetBridge.start(LOCAL_SERVER_HOST, DEFAULT_LOCAL_SKYNET_PORT);
            }
            return localServer;
        }
        LocalEnetBridge.start(LOCAL_SERVER_HOST, DEFAULT_LOCAL_SKYNET_PORT);
        int skynetPort = LocalEnetBridge.getPort(DEFAULT_LOCAL_SKYNET_PORT);

        File baseDir = new File(context.getFilesDir(), "local_server");
        syncRemoteCatalogAsync(context.getApplicationContext());
        SSLContext sslContext = null;
        try (InputStream certStream = context.getAssets().open("local_server.p12")) {
            sslContext = LocalHttpServer.loadSslContext(certStream, "canvas".toCharArray());
        } catch (IOException e) {
            Log.w(TAG, "local_server.p12 asset unavailable, falling back to plain HTTP", e);
        }
        localServer = new LocalHttpServer(
            baseDir,
            LOCAL_SERVER_HOST,
            DEFAULT_LOCAL_HTTP_PORT,
            skynetPort,
            sslContext
        );
        try {
            localServer.start();
        } catch (IOException e) {
            Log.e(TAG, "Failed to start local test server", e);
        }
        return localServer;
    }

    public static void syncRemoteCatalogAsync(Context context) {
        if (!catalogSyncRunning.compareAndSet(false, true)) return;
        final Context appContext = context.getApplicationContext();
        final File baseDir = new File(appContext.getFilesDir(), "local_server");
        final SharedPreferences prefs = getPrefs(appContext);
        Thread t = new Thread(() -> {
            try {
                String json = httpGetString(REMOTE_CATALOG_COMMITS_API);
                JSONArray commits = new JSONArray(json);
                if (commits.length() == 0) return;
                String remoteSha = commits.getJSONObject(0).optString("sha", "").trim();
                if (remoteSha.isEmpty()) return;

                String savedSha = prefs.getString(KEY_REMOTE_CATALOG_TAG, "");
                File overridesDir = new File(baseDir, "overrides");
                File[] existing = overridesDir.listFiles();
                boolean hasLocalFiles = existing != null && existing.length > 0;
                if (remoteSha.equals(savedSha) && hasLocalFiles) {
                    return;
                }

                if (downloadAndUnpackCatalog(REMOTE_CATALOG_RAW_URL, baseDir)) {
                    prefs.edit().putString(KEY_REMOTE_CATALOG_TAG, remoteSha).apply();
                    Log.i(TAG, "Updated local server catalog to commit " + remoteSha);
                }
            } catch (IOException | JSONException e) {
                Log.w(TAG, "Remote catalog sync skipped: " + e.getMessage());
            } finally {
                catalogSyncRunning.set(false);
            }
        }, "CanvasCatalogSync");
        t.setDaemon(true);
        t.start();
    }

    private static String httpGetString(String urlString) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlString).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "Canvas-Open-Source");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int read;
                while ((read = in.read(buf)) > 0) {
                    out.write(buf, 0, read);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static boolean downloadAndUnpackCatalog(String urlString, File baseDir) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlString).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "Canvas-Open-Source");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            long len = conn.getContentLengthLong();
            if (len > MAX_CATALOG_ZIP_BYTES) {
                throw new IOException("Catalog zip too large: " + len);
            }
            try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
                return unpackCatalogZip(in, baseDir, true);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static boolean unpackCatalogZip(InputStream source, File baseDir, boolean overwrite) {
        File overridesDir = new File(baseDir, "overrides");
        if (!overridesDir.exists() && !overridesDir.mkdirs()) return false;
        String basePath;
        try {
            basePath = overridesDir.getCanonicalPath() + File.separator;
        } catch (IOException e) {
            return false;
        }
        int totalWritten = 0;
        try (ZipInputStream zis = new ZipInputStream(source)) {
            byte[] buf = new byte[4096];
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    zis.closeEntry();
                    continue;
                }
                File target = new File(overridesDir, entry.getName());
                if (!target.getCanonicalPath().startsWith(basePath)) {
                    zis.closeEntry();
                    continue;
                }
                if (!overwrite && target.isFile()) {
                    zis.closeEntry();
                    continue;
                }
                try (FileOutputStream out = new FileOutputStream(target)) {
                    int read;
                    while ((read = zis.read(buf)) > 0) {
                        totalWritten += read;
                        if (totalWritten > MAX_CATALOG_ZIP_BYTES) {
                            throw new IOException("Unpacked catalog exceeds limit");
                        }
                        out.write(buf, 0, read);
                    }
                }
                zis.closeEntry();
            }
            return totalWritten > 0;
        } catch (IOException e) {
            Log.w(TAG, "Failed to unpack catalog zip", e);
            return false;
        }
    }

    public static synchronized void stopLocalServer() {
        LocalEnetBridge.stop();
        if (localServer != null) {
            localServer.stop();
            localServer = null;
        }
    }

    public static synchronized boolean isLocalServerRunning() {
        return localServer != null && localServer.isRunning();
    }

    public static synchronized String getLocalServerAddress() {
        if (localServer != null && localServer.isRunning()) {
            return localServer.getHostAndPort();
        }
        return LOCAL_SERVER_HOST + ":" + DEFAULT_LOCAL_HTTP_PORT;
    }

    public static synchronized void resetLocalServerData(Context context) {
        if (localServer != null) {
            localServer.resetState();
            return;
        }
        File baseDir = new File(context.getFilesDir(), "local_server");
        new LocalServerState(baseDir).reset();
    }

    public static String getCurrentHost(Context context) {
        if (isLocalServerEnabled(context)) {
            return getLocalServerAddress();
        }
        return sanitizeHost(getPrefs(context).getString(KEY_SERVER_HOST, getDefaultHost()));
    }

    public static int getActiveBootLogoRes(Context context) {
        return R.drawable.banner2;
    }
}

