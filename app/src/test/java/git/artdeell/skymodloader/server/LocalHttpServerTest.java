package git.artdeell.skymodloader.server;

import static org.junit.Assert.*;

import android.app.Application;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, manifest = Config.NONE, sdk = 34)
public class LocalHttpServerTest {
    private File tempDir;
    private LocalHttpServer server;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("canvas-local-server-test").toFile();
        server = new LocalHttpServer(tempDir, "127.0.0.1", 0, 5413);
        server.start();
    }

    @After
    public void tearDown() {
        if (server != null) server.stop();
        if (tempDir != null) deleteRecursive(tempDir);
    }

    private static void deleteRecursive(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursive(c);
        }
        f.delete();
    }

    private JSONObject requestObject(String method, String path, String jsonBody) throws Exception {
        String raw = requestRaw(method, path, jsonBody);
        return new JSONObject(raw);
    }

    private String requestRaw(String method, String path, String jsonBody) throws Exception {
        URL url = new URL("http://" + server.getHostAndPort() + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }
        }
        assertEquals(200, conn.getResponseCode());
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            return sb.toString();
        }
    }

    @Test
    public void coreBootAndAuthEndpointsWork() throws Exception {
        JSONObject health = requestObject("GET", "/health", null);
        assertEquals("ok", health.getString("status"));

        JSONObject version = requestObject("GET", "/account/get_latest_build_version", null);
        assertEquals(LocalServerRoutes.DEFAULT_BUILD_VERSION, version.getInt("latest_build_version"));
        assertFalse(version.getBoolean("maintenance_mode"));

        JSONObject login = requestObject("POST", "/account/auth/login", "{}");
        assertEquals("ok", login.getString("result"));
        assertFalse(login.getJSONObject("authinfo").getString("user").isEmpty());
        assertFalse(login.getString("session").isEmpty());

        JSONObject token = requestObject("POST", "/auth/api/v1/token", "{}");
        assertEquals("OK", token.getString("status"));
        assertEquals(login.getString("session"), token.getString("token"));
    }

    @Test
    public void matchmakingUsesNumericHostMsTimestampAndHexSignature() throws Exception {
        JSONObject mm = requestObject("POST", "/account/find_prev_or_empty", "{\"level\":\"CandleSpace\"}");
        assertEquals("127.0.0.1:5413", mm.getString("uri"));
        assertTrue(mm.getLong("move_ts") > 1_000_000_000_000L);
        String sig = mm.getString("sig");
        assertEquals(64, sig.length());
        assertTrue(sig.matches("[0-9a-f]{64}"));
    }

    @Test
    public void progressionPersistsAndResets() throws Exception {
        requestObject("POST", "/account/set_outfit", "{\"outfit\":{\"cape\":\"red\"}}");
        requestObject("POST", "/service/status/api/v1/add_unlock", "{\"unlock\":\"cape_red\"}");
        requestObject("POST", "/account/set_checkpoint", "{\"checkpoint\":\"isle_01\"}");

        JSONObject profile = requestObject("GET", "/account/userdata", null);
        assertEquals("red", profile.getJSONObject("outfit").getString("cape"));
        assertEquals("cape_red", profile.getJSONArray("unlocks").getString(0));
        assertEquals("isle_01", profile.getJSONArray("checkpoints").getString(0));

        server.resetState();
        JSONObject afterReset = requestObject("GET", "/account/userdata", null);
        assertEquals(0, afterReset.getJSONObject("outfit").length());
        assertEquals(0, afterReset.getJSONArray("unlocks").length());
        assertEquals(0, afterReset.getJSONArray("checkpoints").length());
    }

    @Test
    public void staticOverrideAndStubFallbacksWork() throws Exception {
        File overrides = server.getState().getOverridesDir();
        assertTrue(overrides.mkdirs());
        Files.write(
            new File(overrides, "get_shop.json").toPath(),
            "{\"status\":0,\"custom_shop\":true}".getBytes(StandardCharsets.UTF_8)
        );
        JSONObject shop = requestObject("GET", "/account/get_shop", null);
        assertTrue(shop.getBoolean("custom_shop"));

        JSONArray friends = requestObject("GET", "/account/get_friends", null).getJSONArray("set_friends");
        assertEquals(0, friends.length());

        JSONObject stub = requestObject("POST", "/service/social-feed/api/v2/create", "{}");
        assertEquals(0, stub.getInt("status"));
    }

    @Test
    public void webSocketUpgradeReturns101() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
            OutputStream out = socket.getOutputStream();
            String req = "GET /account/ws HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + server.getPort() + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String statusLine = reader.readLine();
            assertEquals("HTTP/1.1 101 Switching Protocols", statusLine);
        }
    }
}
