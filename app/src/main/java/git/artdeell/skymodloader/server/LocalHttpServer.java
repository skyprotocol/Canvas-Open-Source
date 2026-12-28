package git.artdeell.skymodloader.server;

import android.util.Log;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Minimal embedded HTTP/1.1 + WebSocket (/account/ws) server bound to localhost.
 * Designed strictly for single-user local testing inside Canvas with zero external deps.
 */
public class LocalHttpServer {
    private static final String TAG = "LocalHttpServer";
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_HEADER_BYTES = 32 * 1024;
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

    private final String host;
    private final int preferredPort;
    private final LocalServerState state;
    private final LocalServerRoutes routes;
    private final SSLContext sslContext;

    private ServerSocket serverSocket;
    private ExecutorService executor;
    private Thread acceptThread;
    private volatile boolean running;
    private volatile int boundPort;

    public LocalHttpServer(File baseDir, String host, int preferredPort, int skynetPort) {
        this(baseDir, host, preferredPort, skynetPort, null);
    }

    public LocalHttpServer(File baseDir, String host, int preferredPort, int skynetPort, SSLContext sslContext) {
        this.host = (host == null || host.isEmpty()) ? "127.0.0.1" : host;
        this.preferredPort = preferredPort;
        this.state = new LocalServerState(baseDir);
        this.routes = new LocalServerRoutes(this.state, this.host, skynetPort);
        this.sslContext = sslContext;
    }

    public static SSLContext loadSslContext(InputStream pkcs12Stream, char[] password) {
        if (pkcs12Stream == null) return null;
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(pkcs12Stream, password);
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, password);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            return ctx;
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize local TLS context", e);
            return null;
        }
    }

    public synchronized void start() throws IOException {
        if (running) return;
        InetAddress addr = InetAddress.getByName(host);
        try {
            serverSocket = createServerSocket(preferredPort, addr);
        } catch (IOException busy) {
            // Fall back to an ephemeral port if the preferred port is already in use.
            serverSocket = createServerSocket(0, addr);
        }
        boundPort = serverSocket.getLocalPort();
        running = true;
        executor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "CanvasLocalServerWorker");
            t.setDaemon(true);
            return t;
        });
        acceptThread = new Thread(this::acceptLoop, "CanvasLocalServerAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        String scheme = sslContext != null ? "https" : "http";
        Log.i(TAG, "Local test server listening on " + scheme + "://" + host + ":" + boundPort);
    }

    private ServerSocket createServerSocket(int port, InetAddress addr) throws IOException {
        if (sslContext != null) {
            return sslContext.getServerSocketFactory().createServerSocket(port, 32, addr);
        }
        return new ServerSocket(port, 32, addr);
    }

    public boolean isTlsEnabled() {
        return sslContext != null;
    }

    public synchronized void stop() {
        running = false;
        closeQuietly(serverSocket);
        serverSocket = null;
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        acceptThread = null;
        boundPort = 0;
    }

    public boolean isRunning() {
        return running;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return boundPort;
    }

    public String getHostAndPort() {
        return boundPort > 0 ? host + ":" + boundPort : host + ":" + preferredPort;
    }

    public void resetState() {
        state.reset();
    }

    public LocalServerState getState() {
        return state;
    }

    private void acceptLoop() {
        while (running) {
            try {
                ServerSocket ss = this.serverSocket;
                if (ss == null || ss.isClosed()) break;
                Socket client = ss.accept();
                client.setSoTimeout(15000);
                ExecutorService pool = this.executor;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleClient(client));
                } else {
                    closeQuietly(client);
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "Accept error: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            while (running) {
                byte[] headerBytes = readUntilHeaderEnd(in);
                if (headerBytes == null || headerBytes.length == 0) return;

                String headerText = new String(headerBytes, StandardCharsets.ISO_8859_1);
                String[] lines = headerText.split("\r\n");
                if (lines.length == 0) return;

                String[] requestLine = lines[0].split(" ");
                if (requestLine.length < 2) return;
                String method = requestLine[0].trim();
                String target = requestLine[1].trim();

                Map<String, String> headers = new HashMap<>();
                for (int i = 1; i < lines.length; i++) {
                    int colon = lines[i].indexOf(':');
                    if (colon > 0) {
                        String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                        String value = lines[i].substring(colon + 1).trim();
                        headers.put(name, value);
                    }
                }

                // Handle /account/ws WebSocket upgrade.
                String upgrade = headers.get("upgrade");
                if ("websocket".equalsIgnoreCase(upgrade) && target.startsWith("/account/ws")) {
                    handleWebSocket(s, in, out, headers.get("sec-websocket-key"));
                    return;
                }

                int contentLength = 0;
                String clHeader = headers.get("content-length");
                if (clHeader != null) {
                    try {
                        contentLength = Math.max(0, Math.min(MAX_BODY_BYTES, Integer.parseInt(clHeader)));
                    } catch (NumberFormatException ignored) {
                    }
                }

                String body = contentLength > 0 ? readFixed(in, contentLength) : "";
                String connHeader = headers.getOrDefault("connection", "");
                boolean keepAlive = !"close".equalsIgnoreCase(connHeader);
                LocalServerRoutes.Response response = routes.dispatch(method, target, body);
                Log.i(TAG, method + " " + target + " -> " + response.status + " (" + response.body.length() + " bytes)");
                writeHttpResponse(out, response, keepAlive);
                if (!keepAlive) return;
            }
        } catch (IOException e) {
            Log.d(TAG, "Client socket closed: " + e.getMessage());
        }
    }

    private void handleWebSocket(Socket socket, InputStream in, OutputStream out, String clientKey) throws IOException {
        if (clientKey == null || clientKey.isEmpty()) {
            writeHttpResponse(out, LocalServerRoutes.Response.json(400, "{\"error\":\"missing_ws_key\"}"), false);
            return;
        }
        String accept = computeWebSocketAccept(clientKey);
        String handshake = "HTTP/1.1 101 Switching Protocols\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(handshake.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        // Keep connection open and answer ping/close frames cleanly.
        socket.setSoTimeout(0);
        while (running) {
            int b1 = in.read();
            if (b1 == -1) break;
            int b2 = in.read();
            if (b2 == -1) break;

            int opcode = b1 & 0x0F;
            boolean masked = (b2 & 0x80) != 0;
            long length = b2 & 0x7F;
            if (length == 126) {
                int hi = in.read();
                int lo = in.read();
                if (hi == -1 || lo == -1) break;
                length = ((hi & 0xFF) << 8) | (lo & 0xFF);
            } else if (length == 127) {
                break; // Ignore unexpectedly huge frames.
            }
            byte[] mask = new byte[4];
            if (masked && !readBytes(in, mask)) break;
            byte[] payload = new byte[(int) length];
            if (length > 0 && !readBytes(in, payload)) break;
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }

            if (opcode == 0x08) { // Close
                out.write(new byte[]{(byte) 0x88, 0x00});
                out.flush();
                break;
            } else if (opcode == 0x09) { // Ping -> Pong
                out.write((byte) 0x8A);
                out.write((byte) (payload.length & 0x7F));
                if (payload.length > 0) out.write(payload);
                out.flush();
            }
        }
    }

    private static String computeWebSocketAccept(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((key.trim() + WS_GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] readUntilHeaderEnd(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        int state = 0;
        while (out.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b == -1) break;
            out.write(b);
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
                if (state == 4) {
                    return out.toByteArray();
                }
            } else {
                state = (b == '\r') ? 1 : 0;
            }
        }
        return null;
    }

    private static String readFixed(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        if (!readBytes(in, buf)) return "";
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static boolean readBytes(InputStream in, byte[] target) throws IOException {
        int offset = 0;
        while (offset < target.length) {
            int read = in.read(target, offset, target.length - offset);
            if (read == -1) return false;
            offset += read;
        }
        return true;
    }

    private static void writeHttpResponse(OutputStream out, LocalServerRoutes.Response response, boolean keepAlive) throws IOException {
        byte[] bodyBytes = response.body.getBytes(StandardCharsets.UTF_8);
        String reason = reasonPhrase(response.status);
        String headers = "HTTP/1.1 " + response.status + " " + reason + "\r\n"
            + "Content-Type: " + response.contentType + "\r\n"
            + "Content-Length: " + bodyBytes.length + "\r\n"
            + "Access-Control-Allow-Origin: *\r\n"
            + "Connection: " + (keepAlive ? "keep-alive" : "close") + "\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        if (bodyBytes.length > 0) {
            out.write(bodyBytes);
        }
        out.flush();
    }

    private static String reasonPhrase(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 404: return "Not Found";
            default: return "OK";
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
        }
    }
}

/**
 * Route dispatcher for the embedded single-user local test server.
 * Covers the core, catalog, progression, and stub routes observed in Sky Private Project.
 */
class LocalServerRoutes {
    public static final int DEFAULT_BUILD_VERSION = 433304;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final LocalServerState state;
    private final String skynetHost;
    private final int skynetPort;

    private static final Map<String, String> STATIC_OVERRIDE_FILES = createStaticOverrides();
    private static final Set<String> LIST_STUB_ROUTES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "/account/get_friends",
        "/account/get_online_friends",
        "/account/get_blocked_friends",
        "/account/get_external_friends",
        "/account/get_external_rewards",
        "/account/get_friend_statues",
        "/account/get_invites",
        "/account/get_pending_messages",
        "/account/get_surveys",
        "/account/get_account_world_quests",
        "/account/get_level_pickups",
        "/account/get_generic_shop_item_tracking_info",
        "/account/lootboxes/get",
        "/service/message/api/v1/get",
        "/service/message/api/v2/get_all",
        "/service/relationship/api/v1/free_gifts/get_pending",
        "/service/relationship/api/v1/get_all_friend_gist",
        "/service/relationship/api/v1/get_follow",
        "/service/social-feed/api/v1/get_by_ids",
        "/service/social-feed/api/v1/get_reactions",
        "/service/social-feed/api/v1/get_user_feeds",
        "/service/social-feed/api/v2/comments",
        "/service/social-feed/api/v2/get_curated_feeds",
        "/service/social-feed/api/v2/get_daily_free",
        "/service/social-feed/api/v2/get_penpals",
        "/service/quest/api/v1/get_player_quests",
        "/service/quest/api/v1/get_player_quests_by_name",
        "/service/quest/api/v1/check_for_previous_completion",
        "/service/infraction/api/v1/get_infractions_status_decorated",
        "/service/infraction/api/v1/get_infractions_status_many"
    )));

    private static final Set<String> OBJECT_STUB_ROUTES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "/account/accept_invite",
        "/account/ack_forge_rate_reset",
        "/account/chat/send",
        "/account/check_invite",
        "/account/claim_message_gift",
        "/account/claim_message_gifts",
        "/account/create_invite",
        "/account/give_candle",
        "/account/link_external",
        "/account/report/create_report",
        "/account/send_message",
        "/account/serendipity/get",
        "/account/set_friend_block",
        "/account/set_friend_mute",
        "/account/set_friend_name",
        "/account/set_friend_nickname",
        "/account/star/get",
        "/account/support/get",
        "/account/support/has_reply",
        "/account/translate",
        "/account/update_friend_nickname",
        "/account/get_app_badge_number",
        "/account/get_rank",
        "/account/commerce/ack_external",
        "/account/commerce/friend_info",
        "/account/commerce/fulfill",
        "/account/commerce/receipt",
        "/account/commerce/submit_order",
        "/account/commerce/update",
        "/account/commerce/update_external",
        "/service/message/api/v1/mark_received",
        "/service/message/api/v1/mark_seen",
        "/service/message/api/v1/redeem",
        "/service/recording/api/v2/create",
        "/service/recording/api/v2/get",
        "/service/recording/api/v2/update",
        "/service/relationship/api/v1/add_follow",
        "/service/relationship/api/v1/free_gifts/claim",
        "/service/relationship/api/v1/free_gifts/send",
        "/service/relationship/api/v1/get_follower_count",
        "/service/relationship/api/v1/get_soft_deleted_friend_by_id",
        "/service/relationship/api/v1/set_friend_soft_delete",
        "/service/relationship/api/v1/update_friend_constellation_pages",
        "/service/reservation/api/v1/reserve",
        "/service/social-feed/api/v1/attempt",
        "/service/social-feed/api/v1/create",
        "/service/social-feed/api/v1/delete",
        "/service/social-feed/api/v1/like",
        "/service/social-feed/api/v1/report",
        "/service/social-feed/api/v1/succeed",
        "/service/social-feed/api/v2/create",
        "/service/social-feed/api/v2/get_penpal_by_sender_receiver",
        "/service/social-feed/api/v2/get_penpal_status",
        "/service/social-feed/api/v2/like",
        "/service/stage/api/v1/get",
        "/service/stage/api/v1/set",
        "/service/status/api/v1/set_player_profile",
        "/service/trust/api/v1/get",
        "/starwatch/auth/api/v1/auth",
        "/internal/notify_inbox",
        "/api-docs",
        "/manifest"
    )));

    public LocalServerRoutes(LocalServerState state, String skynetHost, int skynetPort) {
        this.state = state;
        this.skynetHost = skynetHost == null || skynetHost.isEmpty() ? "127.0.0.1" : skynetHost;
        this.skynetPort = skynetPort;
    }

    public static class Response {
        public final int status;
        public final String contentType;
        public final String body;

        public Response(int status, String contentType, String body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
        }

        public static Response json(int status, String json) {
            return new Response(status, "application/json; charset=utf-8", json);
        }

        public static Response ok(JSONObject obj) {
            return json(200, obj.toString());
        }

        public static Response ok(JSONArray arr) {
            return json(200, arr.toString());
        }
    }

    public Response dispatch(String method, String rawPath, String bodyText) {
        String path = normalizePath(rawPath);
        if ("OPTIONS".equalsIgnoreCase(method)) {
            return new Response(204, "text/plain", "");
        }
        if (path.endsWith("/auth/api/v1/token")) {
            return Response.ok(newObject(
                "host", skynetHost,
                "prefix", "",
                "status", "OK",
                "token", state.getSessionToken()
            ));
        }

        JSONObject req = parseBodyObject(bodyText);

        // 1. Health & Boot
        switch (path) {
            case "/health":
                return Response.ok(newObject("status", "ok", "mode", "local_test", "skynet_port", skynetPort));
            case "/account/get_latest_build_version":
                return Response.ok(buildVersionPayload());
            case "/account/get_motd":
                long nowSec = System.currentTimeMillis() / 1000L;
                return Response.ok(newObject(
                    "status", 0,
                    "motd", "Canvas Local Test Server",
                    "motd_title", "Local Sandbox",
                    "motd_timestamp", nowSec,
                    "motd_version", DEFAULT_BUILD_VERSION,
                    "motd_buttons", new JSONArray(),
                    "motd_season_end", nowSec + 86400L * 30L
                ));
            case "/account/get_event_schedule":
                return Response.ok(buildEventSchedulePayload());
            case "/account/get_vars":
                return serveStaticOrDefault(path, newObject("vars", new JSONObject()));
            case "/account/device_capabilities/lookup":
                return Response.ok(newObject("device_capabilities", JSONObject.NULL));

            // 2. Authentication & Session (exact retail format from https_proxy.py)
            case "/account/auth/login":
            case "/account/auth/create":
                return Response.ok(buildAuthPayload(req));
            case "/auth/api/v1/token":
                return Response.ok(newObject(
                    "host", skynetHost,
                    "prefix", "",
                    "status", "OK",
                    "token", state.getSessionToken()
                ));
            case "/account/code/verify":
                return Response.ok(newObject("status", 0, "verified", true));

            // 3. Account / User / Profile / Sync
            case "/account/userdata":
            case "/account/get_user":
            case "/account/sync":
                return Response.ok(buildProfilePayload());
            case "/account/get_player_info":
                return Response.ok(newObject("result", "ok", "serendipity_types", new JSONArray()));
            case "/service/status/api/v1/get_player_profile":
                return Response.ok(newObject("personality_type", 0));

            // 4. Matchmaking (numeric IPv4, ms move_ts, 64-hex sig)
            case "/account/find_prev_or_empty":
            case "/account/find_previous_or_empty":
            case "/account/join_random_game":
            case "/account/join_previous_game":
            case "/account/join_friend_game":
                return Response.ok(buildMatchmakingPayload(req));
            case "/account/set_joinable":
                state.setJoinable(req.optBoolean("joinable", false));
                return Response.ok(newObject("status", 0, "joinable", state.isJoinable()));

            // 5. Currency / Outfit / Unlocks / Progression
            case "/account/get_currency":
                return Response.ok(buildCurrencyPayload());
            case "/account/get_outfit":
                JSONObject savedOutfit = state.getOutfit();
                if (savedOutfit.length() == 0) {
                    return Response.ok(newObject("result", "should_sync"));
                }
                return Response.ok(newObject("result", "ok", "set_outfit", savedOutfit));
            case "/account/get_remote_outfit":
                return Response.ok(newObject("result", "ok", "set_outfit", state.getOutfit()));
            case "/account/set_outfit":
                JSONObject outfit = req.optJSONObject("outfit");
                if (outfit == null) outfit = req.optJSONObject("set_outfit");
                state.setOutfit(outfit != null ? outfit : req);
                return Response.ok(newObject("result", "ok", "set_outfit", state.getOutfit()));

            case "/account/get_unlocks":
            case "/account/unlocks":
                return Response.ok(buildUnlocksPayload());
            case "/service/status/api/v1/get_unlocks":
                return Response.ok(buildStatusUnlocksPayload());
            case "/service/status/api/v1/add_unlock":
                state.addUnlocksFromJson(req);
                return Response.ok(buildStatusUnlocksPayload());
            case "/service/status/api/v1/delete_unlock":
                state.removeUnlock(req.optString("unlock", req.optString("id", req.optString("name", ""))));
                return Response.ok(buildStatusUnlocksPayload());

            case "/account/get_checkpoints":
                return Response.ok(buildCheckpointsPayload());
            case "/account/set_checkpoint":
                state.addCheckpoint(req.optString("checkpoint", req.optString("id", "")));
                return Response.ok(buildCheckpointsPayload());

            case "/account/get_collectibles":
                return Response.ok(buildCollectiblesPayload());
            case "/account/collect_collectible":
                state.addCollectible(req.optString("collectible", req.optString("id", "")));
                return Response.ok(buildCollectiblesPayload());
            case "/account/collect_pickup_batch":
                state.addCurrency("wax", Math.max(0, req.optInt("amount", req.optInt("wax", 1))));
                return Response.ok(buildCurrencyPayload());

            case "/account/wing_buffs/get":
                return Response.ok(buildWingBuffsPayload());
            case "/account/wing_buffs/collect":
                String buffId = req.optString("name", req.optString("wing_buff", req.optString("id", "")));
                state.addWingBuff(buffId);
                JSONArray updatedBuffs = new JSONArray();
                if (!buffId.isEmpty()) {
                    updatedBuffs.put(newObject(
                        "name", buffId,
                        "collected", true,
                        "deposited", false,
                        "last_conversion", 0,
                        "deposit_id", 0
                    ));
                }
                return Response.ok(newObject("result", "ok", "update_wing_buffs", updatedBuffs));

            case "/account/buy_candle_wax":
                state.addCurrency("candles", 1);
                return Response.ok(mergeStatus(state.getCurrency()));
            case "/account/purchase_spirit_shop_item":
            case "/account/purchase_generic_shop_item":
            case "/account/purchase_unlock_list":
            case "/account/purchase_dye":
            case "/account/purchase_event_buff":
            case "/account/claim_quest_reward":
            case "/account/season_finalize":
                state.addUnlocksFromJson(req);
                return Response.ok(newObject(
                    "status", 0,
                    "currency", state.getCurrency(),
                    "unlocks", state.getUnlocks()
                ));

            case "/account/get_achievement_stats":
                return Response.ok(buildAchievementStatsPayload());
            case "/account/set_achievement_stats":
                JSONObject stats = req.optJSONObject("stats");
                state.mergeAchievementStats(stats != null ? stats : req);
                return Response.ok(buildAchievementStatsPayload());

            case "/account/buff/get_buff_defs":
                return Response.ok(newObject("get_buff_defs", new JSONArray()));
            case "/account/buff/get_buffs1":
                return Response.ok(newObject("get_buffs", new JSONArray(), "get_buffs_sign", ""));
            case "/account/consumable/get_consumable_defs":
                return Response.ok(newObject("get_consumable_defs", new JSONArray()));
            case "/account/consumable/get_consumables1":
                return Response.ok(newObject("get_consumables", new JSONArray()));

            case "/account/get_rank":
                return Response.ok(newObject("set_rank", newObject(
                    "is_beginner", false,
                    "is_shepherd", false,
                    "social", 0.0
                )));
            case "/account/get_app_badge_number":
                return Response.ok(newObject("set_app_badge_number", 0));
            case "/account/get_account_world_quests":
                return Response.ok(newObject("set_world_quests", new JSONArray()));
            case "/account/get_external_friends":
                return Response.ok(newObject("external_account_friends", new JSONArray()));
            case "/account/get_invites":
                return Response.ok(newObject("invites", new JSONArray()));
            case "/account/get_pending_messages":
                return Response.ok(newObject(
                    "set_recvd_messages", new JSONArray(),
                    "set_sent_messages", new JSONArray()
                ));
            case "/account/lootboxes/get":
                return Response.ok(newObject("get_lootboxes", new JSONArray()));
            case "/account/serendipity/get":
                return Response.ok(newObject("serendipity_matches", new JSONArray()));
            case "/account/star/get":
                return Response.ok(newObject(
                    "get_star_tag_defs", new JSONArray(),
                    "star_tag_links", new JSONArray()
                ));
            case "/service/relationship/api/v1/free_gifts/get_pending":
                return Response.ok(newObject(
                    "set_recvd_free_gifts", new JSONArray(),
                    "set_sent_free_gifts", new JSONArray()
                ));
            case "/service/relationship/api/v1/get_all_friend_gist":
                return Response.ok(newObject("friends", new JSONArray(), "result", "ok"));
            case "/service/relationship/api/v1/get_follower_count":
                return Response.ok(newObject("count", 0));
            case "/service/infraction/api/v1/get_infractions_status_decorated":
                return Response.ok(newObject("access_status", JSONObject.NULL, "status", "ok"));
            case "/service/message/api/v2/get_all":
                return Response.ok(newObject("messages", new JSONArray(), "status", "ok"));
            case "/service/social-feed/api/v1/get_user_feeds":
                return Response.ok(newObject("feeds", new JSONArray()));
            case "/service/social-feed/api/v2/get_curated_feeds":
                return Response.ok(newObject("inner_ring", new JSONObject(), "outer_ring", JSONObject.NULL));
            case "/service/social-feed/api/v2/get_penpals":
                return Response.ok(newObject("penpals", new JSONArray()));
            case "/service/trust/api/v1/get":
                return Response.ok(newObject("npcs", new JSONArray(), "players", new JSONArray()));

            case "/account/get_blocked_friends":
                return Response.ok(newObject("set_blocked_friends", new JSONObject()));
            case "/account/get_friends":
                return Response.ok(newObject("set_friends", new JSONArray()));
            case "/account/get_friend_statues":
                return Response.ok(newObject("set_friend_statues", new JSONArray(), "constellation_friend_pages", new JSONArray()));
            case "/account/get_online_friends":
                return Response.ok(newObject("online_friends", new JSONArray()));
            case "/account/get_surveys":
                return Response.ok(newObject("surveys", new JSONArray()));
            case "/account/get_spirit_shops":
                return Response.ok(buildSpiritShopsPayload(req));
            case "/account/get_reward_rotation_defs":
                return Response.ok(newObject(
                    "result", "ok",
                    "status", 0,
                    "reward_rotation_defs", new JSONArray(),
                    "get_reward_rotation_defs", new JSONArray()
                ));
            case "/account/get_level_pickups":
                return Response.ok(newObject(
                    "result", "ok",
                    "level", 0,
                    "pickups", new JSONArray(),
                    "global_pickups", new JSONArray(),
                    "pickup_emitters", new JSONArray()
                ));
            case "/service/quest/api/v1/get_player_quests":
                return Response.ok(newObject(
                    "active", new JSONArray(),
                    "canceled", new JSONArray(),
                    "collected", new JSONArray(),
                    "failed", new JSONArray(),
                    "inactive", new JSONArray(),
                    "succeeded", new JSONArray(),
                    "suspended", new JSONArray()
                ));
            case "/service/quest/api/v1/get_player_quests_by_name":
                return Response.ok(newObject("results", new JSONObject()));
            case "/service/quest/api/v1/check_for_previous_completion":
                return Response.ok(newObject("results", new JSONArray()));
            case "/service/quest/api/v1/get_quest_schedule":
                return serveStaticOrDefault(path, newObject("quest_schedule", new JSONArray()));
            default:
                break;
        }

        // 6. Static catalog routes (support optional overrides on disk)
        if (STATIC_OVERRIDE_FILES.containsKey(path)) {
            return serveStaticOrDefault(path, newObject("status", 0, "items", new JSONArray()));
        }

        // 7. Known stub routes & safe prefix fallbacks
        if (LIST_STUB_ROUTES.contains(path)) {
            return Response.ok(new JSONArray());
        }
        if (OBJECT_STUB_ROUTES.contains(path)
            || path.startsWith("/account/")
            || path.startsWith("/service/")
            || path.startsWith("/auth/")
            || path.startsWith("/commerce/")
            || path.startsWith("/event/")
            || path.startsWith("/api/")
            || path.startsWith("/starwatch/")
            || path.startsWith("/tgc/sky/")
            || path.startsWith("/ugc/")) {
            return Response.ok(newObject("status", 0));
        }

        return Response.json(404, newObject("error", "not_found", "path", path).toString());
    }

    private Response serveStaticOrDefault(String path, JSONObject fallback) {
        String fileName = STATIC_OVERRIDE_FILES.get(path);
        if (fileName != null) {
            String raw = state.readOverrideRaw(fileName);
            if (raw != null && !raw.trim().isEmpty()) {
                return Response.json(200, raw);
            }
        }
        return Response.ok(fallback);
    }

    private JSONObject buildVersionPayload() {
        JSONObject tos = newObject(
            "version", 4,
            "tos_url", "https://legal.thatskygame.com/?p=hc/en/17-sky-children-of-the-light/faq/460-eula-terms-of-service/",
            "pp_url", "https://legal.thatskygame.com/?p=hc/en/17-sky-children-of-the-light/faq/461-privacy-policy/"
        );
        return newObject(
            "latest_build_version", DEFAULT_BUILD_VERSION,
            "min_gpu_rating", 540,
            "maintenance_mode", false,
            "maintenance_msg", "",
            "app_store_uri", "https://store.steampowered.com/app/2325290/Sky_Children_of_the_Light/",
            "tos", tos,
            "cs_enabled", true,
            "cs_db_enabled", false,
            "country_code", "IT"
        );
    }

    private JSONObject buildAuthPayload(JSONObject req) {
        String reqDevice = req != null ? req.optString("device", "") : "";
        String deviceId = !reqDevice.isEmpty() ? reqDevice : state.getDeviceId();
        String session = state.refreshSessionToken();
        JSONObject authInfo = newObject(
            "user", state.getUserId(),
            "device", deviceId,
            "key", "0000000000000000000000000000000000000000000000000f00000000000000",
            "recovery_token", ""
        );
        JSONArray resources = new JSONArray(Arrays.asList(
            "device_capabilities", "userdata", "set_friends", "set_friend_statues",
            "online_friends", "set_rank", "currency", "forge_rates", "motd",
            "outfit_defs", "achievements", "achievement_stats", "relationship_defs",
            "questionnaires", "event_schedule", "set_world_quests", "iap_list",
            "invite_list", "unlocks", "get_shop", "spirit_shops", "collectibles",
            "wing_buffs", "gift_messages", "set_app_badge_number", "get_consumable_defs",
            "get_consumables", "get_buff_defs", "get_buffs", "get_lootboxes",
            "checkpoints", "generic_shop_defs", "external_account_friends",
            "serendipity_matches", "get_star_tag_defs", "status_unlocks",
            "free_gifts", "get_map_defs", "achievement_defs", "achievement_stats_tracking",
            "event_currency_defs", "infractions", "get_user_profile", "emote_sequences",
            "video_defs", "radiance_spawn_defs", "messages"
        ));
        return newObject(
            "result", "ok",
            "authinfo", authInfo,
            "session", session,
            "resource_list", resources,
            "external_links", new JSONArray(),
            "player_badge_type", 0
        );
    }

    private JSONObject buildCurrencyPayload() {
        JSONObject currency = state.readOverrideJson("all_currencies.json");
        if (currency == null) {
            currency = new JSONObject();
        }
        JSONObject local = state.getCurrency();
        if (local != null) {
            java.util.Iterator<String> keys = local.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (!currency.has(k)) {
                    LocalServerState.putSafe(currency, k, local.opt(k));
                }
            }
        }
        return newObject(
            "result", "ok",
            "status", 0,
            "user_id", state.getUserId(),
            "currency", currency
        );
    }

    private JSONArray readOverrideArray(String fileName) {
        String raw = state.readOverrideRaw(fileName);
        if (raw == null || raw.trim().isEmpty()) return new JSONArray();
        try {
            return new JSONArray(raw);
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    private JSONObject buildUnlocksPayload() {
        JSONArray baseIds = readOverrideArray("all_unlock_ids.json");
        JSONArray extra = state.getUnlocks();
        Set<String> seen = new HashSet<>();
        JSONArray list = new JSONArray();
        for (int i = 0; i < baseIds.length(); i++) {
            String name = baseIds.optString(i, "");
            if (!name.isEmpty() && seen.add(name)) {
                list.put(newObject("name", name, "type", "spiritshop", "ack", false, "created_at", 0));
            }
        }
        for (int i = 0; i < extra.length(); i++) {
            String name = extra.optString(i, "");
            if (!name.isEmpty() && seen.add(name)) {
                list.put(newObject("name", name, "type", "spiritshop", "ack", false, "created_at", 0));
            }
        }
        return newObject(
            "result", "ok",
            "unlocks", list,
            "unlocks_total_count", list.length()
        );
    }

    private JSONObject buildSpiritShopsPayload(JSONObject req) {
        JSONObject root = state.readOverrideJson("spirit_shops.json");
        JSONArray all = root != null ? root.optJSONArray("spirit_shops") : null;
        if (all == null) {
            all = new JSONArray();
        }
        int total = all.length();
        int limit = req != null ? req.optInt("l", 1000) : 1000;
        int offset = req != null ? req.optInt("o", 0) : 0;
        if (limit <= 0) limit = 1000;
        if (offset < 0) offset = 0;
        int end = Math.min(total, offset + limit);
        JSONArray page = new JSONArray();
        for (int i = offset; i < end; i++) {
            Object item = all.opt(i);
            if (item != null) page.put(item);
        }
        return newObject(
            "result", "ok",
            "spirit_shops", page,
            "spirit_shops_total_count", total,
            "spirit_shops_version", 403162
        );
    }

    private JSONObject buildEventSchedulePayload() {
        JSONObject root = state.readOverrideJson("event_schedule.json");
        if (root == null) {
            root = new JSONObject();
        }
        JSONObject schedule = root.optJSONObject("event_schedule");
        if (schedule == null) {
            schedule = new JSONObject();
            LocalServerState.putSafe(schedule, "base_time", 1587366000L);
            LocalServerState.putSafe(schedule, "events", new JSONArray());
            LocalServerState.putSafe(root, "event_schedule", schedule);
        }
        long nowSec = System.currentTimeMillis() / 1000L;
        LocalServerState.putSafe(schedule, "server_time", nowSec);
        LocalServerState.putSafe(schedule, "valid_until", nowSec + 1800L);
        return root;
    }

    private JSONObject buildStatusUnlocksPayload() {
        JSONArray base = readOverrideArray("all_status_unlocks.json");
        JSONArray extra = state.getUnlocks();
        Set<String> seen = new HashSet<>();
        JSONArray list = new JSONArray();
        for (int i = 0; i < base.length(); i++) {
            JSONObject entry = base.optJSONObject(i);
            if (entry == null) continue;
            String name = entry.optString("name", "");
            if (name.isEmpty() || !isSafeStatusUnlock(name) || !seen.add(name)) continue;
            try {
                JSONObject copy = new JSONObject(entry.toString());
                copy.put("ack", true);
                if (copy.optLong("unlocked_at", 0L) <= 0L) {
                    copy.put("unlocked_at", 1787441463L);
                }
                list.put(copy);
            } catch (JSONException ignored) {
            }
        }
        for (int i = 0; i < extra.length(); i++) {
            String name = extra.optString(i, "");
            if (!name.isEmpty() && isSafeStatusUnlock(name) && seen.add(name)) {
                list.put(newObject("name", name, "type", "level", "ack", true, "unlocked_at", 1787441463L));
            }
        }
        return newObject(
            "status_unlocks", list,
            "status_unlocks_total_count", list.length()
        );
    }

    private static boolean isSafeStatusUnlock(String name) {
        if (name.startsWith("timeline:") || name.startsWith("ap06unlock_") || name.startsWith("XXDepositingQueued")) {
            return false;
        }
        return name.endsWith("_found")
            || name.endsWith("StatueForm")
            || "FinishedIntro".equals(name)
            || "PlayedFlyingIntro".equals(name)
            || "MainstreetFinishedOnboarding".equals(name)
            || "MainstreetFinishedStorm".equals(name)
            || "OnboardedInMainstreet".equals(name)
            || "LearnedResume".equals(name)
            || "UiMapTutorialPlayed".equals(name)
            || "MapAnywhereFirstTutorialPlayed".equals(name)
            || "MapAnywhereSecondTutorialPlayed".equals(name)
            || "UiEmoteFavoritesUnlockedMessageSeen".equals(name)
            || "TrustHasSeenEmoteLvlsPlayed".equals(name);
    }

    private JSONObject buildCollectiblesPayload() {
        JSONArray collectibles = readOverrideArray("all_spirit_collectibles.json");
        return newObject(
            "result", "ok",
            "collectibles", collectibles,
            "collectibles_total_count", collectibles.length()
        );
    }

    private JSONObject buildCheckpointsPayload() {
        JSONArray raw = readOverrideArray("all_realm_checkpoints.json");
        JSONArray checkpoints = new JSONArray();
        String userId = state.getUserId();
        for (int i = 0; i < raw.length(); i++) {
            JSONObject cp = raw.optJSONObject(i);
            if (cp == null) continue;
            try {
                JSONObject copy = new JSONObject(cp.toString());
                copy.put("user", userId);
                checkpoints.put(copy);
            } catch (JSONException ignored) {
            }
        }
        return newObject(
            "result", "ok",
            "checkpoints", checkpoints
        );
    }

    private JSONObject buildWingBuffsPayload() {
        JSONArray ids = readOverrideArray("all_wing_buffs.json");
        JSONArray buffs = new JSONArray();
        for (int i = 0; i < ids.length(); i++) {
            String name = ids.optString(i, "");
            if (!name.isEmpty()) {
                buffs.put(newObject(
                    "name", name,
                    "collected", true,
                    "deposited", false,
                    "last_conversion", 0,
                    "deposit_id", 0
                ));
            }
        }
        return newObject(
            "result", "ok",
            "wing_buffs", buffs
        );
    }

    private JSONObject buildAchievementStatsPayload() {
        JSONObject stored = state.getAchievementStats();
        JSONArray list = stored.optJSONArray("achievement_stats");
        if (list == null) {
            list = new JSONArray();
        }
        return newObject("achievement_stats", list);
    }

    private JSONObject buildProfilePayload() {
        return newObject(
            "status", 0,
            "user_id", state.getUserId(),
            "session_token", state.getSessionToken(),
            "nickname", state.getNickname(),
            "created_at", state.getCreatedAt(),
            "currency", buildCurrencyPayload().optJSONObject("currency"),
            "outfit", state.getOutfit(),
            "unlocks", state.getUnlocks(),
            "checkpoints", state.getCheckpoints(),
            "achievement_stats", state.getAchievementStats()
        );
    }

    private JSONObject buildMatchmakingPayload(JSONObject req) {
        long moveTs = System.currentTimeMillis();
        return newObject(
            "uri", skynetHost + ":" + skynetPort,
            "move_ts", moveTs,
            "sig", randomHex(32),
            "platform_filter", 0,
            "result", "ok"
        );
    }

    private static JSONObject mergeStatus(JSONObject obj) {
        JSONObject result = obj != null ? obj : new JSONObject();
        LocalServerState.putSafe(result, "status", 0);
        return result;
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return "/";
        int q = rawPath.indexOf('?');
        String clean = q >= 0 ? rawPath.substring(0, q) : rawPath;
        if (clean.length() > 1 && clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        return clean;
    }

    private static JSONObject parseBodyObject(String bodyText) {
        if (bodyText == null) return new JSONObject();
        String trimmed = bodyText.trim();
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return new JSONObject();
        try {
            return new JSONObject(trimmed);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(byteCount * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static JSONObject newObject(Object... kv) {
        JSONObject obj = new JSONObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            LocalServerState.putSafe(obj, String.valueOf(kv[i]), kv[i + 1]);
        }
        return obj;
    }

    private static Map<String, String> createStaticOverrides() {
        Map<String, String> map = new HashMap<>();
        map.put("/account/get_spirit_shops", "spirit_shops.json");
        map.put("/account/get_generic_shops", "generic_shops.json");
        map.put("/account/get_shop", "get_shop.json");
        map.put("/account/get_iap_list", "iap_list.json");
        map.put("/account/iap_list", "iap_list.json");
        map.put("/account/iaplist", "iap_list.json");
        map.put("/account/commerce/product_info", "product_info.json");
        map.put("/account/get_event_schedule", "event_schedule.json");
        map.put("/account/get_event_currency_defs", "event_currency_defs.json");
        map.put("/account/get_reward_rotation_defs", "reward_rotation_defs.json");
        map.put("/account/get_map_defs", "map_defs.json");
        map.put("/account/get_radiance_spawn_defs", "radiance_spawn_defs.json");
        map.put("/account/get_video_defs", "video_defs.json");
        map.put("/account/get_relationship_abilities", "relationship_abilities.json");
        map.put("/account/quest/get_quest_defs", "quest_defs.json");
        map.put("/account/trust/get_trust_activity_defs", "trust_activity_defs.json");
        map.put("/account/trust/get_trust_group_defs", "trust_group_defs.json");
        map.put("/account/trust/get_trust_tier_defs", "trust_tier_defs.json");
        map.put("/account/get_forge_rates", "forge_rates.json");
        map.put("/account/get_vars", "vars.json");
        map.put("/service/quest/api/v1/get_quest_schedule", "quest_schedule.json");
        return Collections.unmodifiableMap(map);
    }
}

/**
 * Thread-safe local JSON state for single-user testing inside Canvas.
 * No SQLite or external dependencies required.
 */
class LocalServerState {
    private static final String FILE_NAME = "local_server_state.json";

    private final File stateFile;
    private final File overridesDir;
    private JSONObject data;

    public LocalServerState(File baseDir) {
        if (baseDir != null && !baseDir.exists()) {
            baseDir.mkdirs();
        }
        this.stateFile = baseDir != null ? new File(baseDir, FILE_NAME) : null;
        this.overridesDir = baseDir != null ? new File(baseDir, "overrides") : null;
        this.data = loadOrCreateDefault();
    }

    public File getOverridesDir() {
        return overridesDir;
    }

    public synchronized JSONObject readOverrideJson(String fileName) {
        if (overridesDir == null) return null;
        File file = new File(overridesDir, fileName);
        if (!file.isFile()) return null;
        try {
            String raw = readAll(file);
            return new JSONObject(raw);
        } catch (IOException | JSONException ignored) {
            return null;
        }
    }

    public synchronized String readOverrideRaw(String fileName) {
        if (overridesDir == null) return null;
        File file = new File(overridesDir, fileName);
        if (!file.isFile()) return null;
        try {
            return readAll(file);
        } catch (IOException ignored) {
            return null;
        }
    }

    public synchronized JSONObject snapshot() {
        try {
            return new JSONObject(data.toString());
        } catch (JSONException e) {
            return createDefaultState();
        }
    }

    public synchronized String getUserId() {
        return data.optString("user_id", "");
    }

    public synchronized String getDeviceId() {
        String deviceId = data.optString("device_id", "");
        if (deviceId.isEmpty()) {
            deviceId = UUID.randomUUID().toString();
            putSafe(data, "device_id", deviceId);
            persist();
        }
        return deviceId;
    }

    public synchronized String getSessionToken() {
        return data.optString("session_token", "");
    }

    public synchronized String getNickname() {
        return data.optString("nickname", "LocalSkyChild");
    }

    public synchronized long getCreatedAt() {
        return data.optLong("created_at", 1724760000L);
    }

    public synchronized boolean isJoinable() {
        return data.optBoolean("joinable", false);
    }

    public synchronized void setJoinable(boolean joinable) {
        putSafe(data, "joinable", joinable);
        persist();
    }

    public synchronized String refreshSessionToken() {
        String token = UUID.randomUUID().toString().replace("-", "");
        putSafe(data, "session_token", token);
        persist();
        return token;
    }

    public synchronized JSONObject getCurrency() {
        return copyObject(data.optJSONObject("currency"));
    }

    public synchronized JSONObject getOutfit() {
        return copyObject(data.optJSONObject("outfit"));
    }

    public synchronized void setOutfit(JSONObject outfit) {
        if (outfit == null) return;
        JSONObject current = data.optJSONObject("outfit");
        if (current == null) {
            current = new JSONObject();
            putSafe(data, "outfit", current);
        }
        Iterator<String> keys = outfit.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            putSafe(current, key, outfit.opt(key));
        }
        persist();
    }

    public synchronized JSONArray getUnlocks() {
        return copyArray(data.optJSONArray("unlocks"));
    }

    public synchronized void addUnlock(String unlockId) {
        if (unlockId == null || unlockId.isEmpty()) return;
        JSONArray unlocks = ensureArray("unlocks");
        if (!containsString(unlocks, unlockId)) {
            unlocks.put(unlockId);
            persist();
        }
    }

    public synchronized void addUnlocksFromJson(JSONObject body) {
        if (body == null) return;
        String single = body.optString("unlock", body.optString("id", body.optString("name", "")));
        if (!single.isEmpty()) {
            addUnlock(single);
        }
        JSONArray list = body.optJSONArray("unlocks");
        if (list == null) list = body.optJSONArray("items");
        if (list == null) list = body.optJSONArray("ids");
        if (list != null) {
            JSONArray unlocks = ensureArray("unlocks");
            boolean changed = false;
            for (int i = 0; i < list.length(); i++) {
                String value = list.optString(i, "");
                if (!value.isEmpty() && !containsString(unlocks, value)) {
                    unlocks.put(value);
                    changed = true;
                }
            }
            if (changed) persist();
        }
    }

    public synchronized void removeUnlock(String unlockId) {
        if (unlockId == null || unlockId.isEmpty()) return;
        JSONArray unlocks = ensureArray("unlocks");
        JSONArray filtered = new JSONArray();
        boolean changed = false;
        for (int i = 0; i < unlocks.length(); i++) {
            String value = unlocks.optString(i, "");
            if (unlockId.equals(value)) {
                changed = true;
            } else {
                filtered.put(value);
            }
        }
        if (changed) {
            putSafe(data, "unlocks", filtered);
            persist();
        }
    }

    public synchronized JSONArray getCheckpoints() {
        return copyArray(data.optJSONArray("checkpoints"));
    }

    public synchronized void addCheckpoint(String checkpointId) {
        if (checkpointId == null || checkpointId.isEmpty()) return;
        JSONArray checkpoints = ensureArray("checkpoints");
        if (!containsString(checkpoints, checkpointId)) {
            checkpoints.put(checkpointId);
            persist();
        }
    }

    public synchronized JSONArray getCollectibles() {
        return copyArray(data.optJSONArray("collectibles"));
    }

    public synchronized void addCollectible(String collectibleId) {
        if (collectibleId == null || collectibleId.isEmpty()) return;
        JSONArray collectibles = ensureArray("collectibles");
        if (!containsString(collectibles, collectibleId)) {
            collectibles.put(collectibleId);
            persist();
        }
    }

    public synchronized JSONArray getWingBuffs() {
        return copyArray(data.optJSONArray("wing_buffs"));
    }

    public synchronized void addWingBuff(String buffId) {
        if (buffId == null || buffId.isEmpty()) return;
        JSONArray buffs = ensureArray("wing_buffs");
        if (!containsString(buffs, buffId)) {
            buffs.put(buffId);
            persist();
        }
    }

    public synchronized JSONObject getAchievementStats() {
        return copyObject(data.optJSONObject("achievement_stats"));
    }

    public synchronized void mergeAchievementStats(JSONObject stats) {
        if (stats == null) return;
        JSONObject current = data.optJSONObject("achievement_stats");
        if (current == null) {
            current = new JSONObject();
            putSafe(data, "achievement_stats", current);
        }
        Iterator<String> keys = stats.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            putSafe(current, key, stats.opt(key));
        }
        persist();
    }

    public synchronized void addCurrency(String field, int delta) {
        JSONObject currency = data.optJSONObject("currency");
        if (currency == null) {
            currency = defaultCurrency();
            putSafe(data, "currency", currency);
        }
        int next = Math.max(0, currency.optInt(field, 0) + delta);
        putSafe(currency, field, next);
        persist();
    }

    public synchronized void reset() {
        this.data = createDefaultState();
        persist();
    }

    private JSONObject loadOrCreateDefault() {
        if (stateFile != null && stateFile.isFile()) {
            try {
                return new JSONObject(readAll(stateFile));
            } catch (IOException | JSONException ignored) {
                // Fall back to clean defaults if the saved file is corrupt.
            }
        }
        JSONObject fresh = createDefaultState();
        this.data = fresh;
        persist();
        return fresh;
    }

    private void persist() {
        if (stateFile == null) return;
        File parent = stateFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (FileOutputStream out = new FileOutputStream(stateFile)) {
            out.write(data.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (IOException | JSONException ignored) {
        }
    }

    private JSONArray ensureArray(String key) {
        JSONArray array = data.optJSONArray(key);
        if (array == null) {
            array = new JSONArray();
            putSafe(data, key, array);
        }
        return array;
    }

    private static boolean containsString(JSONArray array, String target) {
        for (int i = 0; i < array.length(); i++) {
            if (target.equals(array.optString(i, ""))) return true;
        }
        return false;
    }

    private static JSONObject createDefaultState() {
        JSONObject root = new JSONObject();
        putSafe(root, "user_id", UUID.randomUUID().toString());
        putSafe(root, "device_id", UUID.randomUUID().toString());
        putSafe(root, "session_token", UUID.randomUUID().toString().replace("-", ""));
        putSafe(root, "nickname", "LocalSkyChild");
        putSafe(root, "created_at", System.currentTimeMillis() / 1000L);
        putSafe(root, "joinable", false);
        putSafe(root, "currency", defaultCurrency());
        putSafe(root, "outfit", new JSONObject());
        putSafe(root, "unlocks", new JSONArray());
        putSafe(root, "checkpoints", new JSONArray());
        putSafe(root, "collectibles", new JSONArray());
        putSafe(root, "wing_buffs", new JSONArray());
        putSafe(root, "achievement_stats", new JSONObject());
        return root;
    }

    private static JSONObject defaultCurrency() {
        JSONObject currency = new JSONObject();
        putSafe(currency, "candles", 999);
        putSafe(currency, "heart", 999);
        putSafe(currency, "prestige", 999);
        putSafe(currency, "season_candle", 999);
        putSafe(currency, "season_heart", 999);
        putSafe(currency, "vip", 1);
        putSafe(currency, "wax", 0);
        putSafe(currency, "color_red", 999);
        putSafe(currency, "color_yellow", 999);
        putSafe(currency, "color_green", 999);
        putSafe(currency, "color_cyan", 999);
        putSafe(currency, "color_blue", 999);
        putSafe(currency, "color_magenta", 999);
        putSafe(currency, "color_black", 999);
        putSafe(currency, "color_white", 999);
        return currency;
    }

    private static JSONObject copyObject(JSONObject source) {
        if (source == null) return new JSONObject();
        try {
            return new JSONObject(source.toString());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static JSONArray copyArray(JSONArray source) {
        if (source == null) return new JSONArray();
        try {
            return new JSONArray(source.toString());
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    private static String readAll(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), 4 * 1024 * 1024)];
            int offset = 0;
            while (offset < buf.length) {
                int read = in.read(buf, offset, buf.length - offset);
                if (read <= 0) break;
                offset += read;
            }
            return new String(buf, 0, offset, StandardCharsets.UTF_8);
        }
    }

    static void putSafe(JSONObject obj, String key, Object value) {
        try {
            obj.put(key, value);
        } catch (JSONException ignored) {
        }
    }
}

/**
 * Safe JNI bridge to the embedded ENet 1.3.18 local UDP server in libciphered.so.
 */
final class LocalEnetBridge {
    private static final String TAG = "LocalEnetBridge";
    private static volatile boolean unavailable;

    private LocalEnetBridge() {}

    public static boolean start(String host, int port) {
        if (unavailable) return false;
        try {
            return nativeStart(host, port);
        } catch (UnsatisfiedLinkError missing) {
            unavailable = true;
            Log.w(TAG, "Native ENet bridge unavailable", missing);
            return false;
        }
    }

    public static void stop() {
        if (unavailable) return;
        try {
            nativeStop();
        } catch (UnsatisfiedLinkError missing) {
            unavailable = true;
        }
    }

    public static boolean isRunning() {
        if (unavailable) return false;
        try {
            return nativeIsRunning();
        } catch (UnsatisfiedLinkError missing) {
            unavailable = true;
            return false;
        }
    }

    public static int getPort(int fallback) {
        if (unavailable) return fallback;
        try {
            int port = nativeGetPort();
            return port > 0 ? port : fallback;
        } catch (UnsatisfiedLinkError missing) {
            unavailable = true;
            return fallback;
        }
    }

    private static native boolean nativeStart(String host, int port);
    private static native void nativeStop();
    private static native boolean nativeIsRunning();
    private static native int nativeGetPort();
}
