package io.github.rippelz.rustudio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Foreground Service with PARTIAL_WAKE_LOCK and a REAL Universal MCP Bridge executor loop.
 *
 * 1. Long-polls Cloud Run (/api/bridge/poll/roblox?wait_seconds=10&version=rustudio-redmi15-exec)
 *    with automatic Cloudflare Worker fallback.
 * 2. When a task arrives, reads Rustudio's own local MCP config (files/config/rustudio/mcp.json)
 *    and forwards the Luau command via JSON-RPC `tools/call` (`run_luau`) to
 *    http://127.0.0.1:<port>/mcp.
 * 3. Always POSTs the real result (or exact error) back to /api/bridge/result/{task_id} so callers
 *    never hit a silent 55s timeout.
 */
public class KeepAliveService extends Service {
    private static final String TAG = "RustudioKeepAlive";
    private static final String CHANNEL_ID = "rustudio_session_keepalive";
    private static final int NOTIF_ID = 41010;
    private static final int DEFAULT_LOCAL_MCP_PORT = 44755;

    private static final String PRIMARY_BASE = "https://universal-3d-mcp-852540749475.europe-west2.run.app";
    private static final String FALLBACK_BASE = "https://gemer-mcp.xucovano.workers.dev";
    private static final String CLIENT_VERSION = "rustudio-redmi15-exec";
    private static final String CAPABILITIES = "luau,instances,workspace,import_asset,scene_inspect,local_mcp_exec";

    public static final String ACTION_STOP = "io.github.rippelz.rustudio.ACTION_STOP_KEEPALIVE";

    private static volatile boolean running = false;
    private PowerManager.WakeLock wakeLock;
    private Thread bridgeThread;
    private volatile boolean bridgeActive = false;

    public static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAndCleanup();
            return START_NOT_STICKY;
        }
        try {
            Notification notif = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                );
            } else {
                startForeground(NOTIF_ID, notif);
            }
            running = true;
            acquireWakeLock();
            startBridgeLoop();
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed; continuing without FGS keep-alive", t);
            running = false;
            stopSelf();
        }
        return START_STICKY;
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GeminiStudio:rustudio_mcp");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    private void startBridgeLoop() {
        if (bridgeActive) return;
        bridgeActive = true;
        bridgeThread = new Thread(() -> {
            long backoffMs = 1000L;
            while (bridgeActive) {
                String activeBase = PRIMARY_BASE;
                String pollBody = httpGet(
                    PRIMARY_BASE + "/api/bridge/poll/roblox?wait_seconds=10&version="
                        + CLIENT_VERSION + "&capabilities=" + CAPABILITIES,
                    18000
                );
                if (pollBody == null) {
                    activeBase = FALLBACK_BASE;
                    pollBody = httpGet(
                        FALLBACK_BASE + "/api/bridge/poll/roblox?wait_seconds=10&version="
                            + CLIENT_VERSION + "&capabilities=" + CAPABILITIES,
                        18000
                    );
                }

                if (pollBody == null) {
                    backoffMs = Math.min(5000L, backoffMs + 1000L);
                    sleepQuietly(backoffMs);
                    continue;
                }

                backoffMs = 200L;
                String taskId = null;
                try {
                    JSONObject resp = new JSONObject(pollBody);
                    JSONObject task = resp.optJSONObject("task");
                    if (task != null && task.has("task_id") && !task.isNull("task_id")) {
                        taskId = task.getString("task_id");
                        Log.i(TAG, "Received MCP task " + taskId);
                        JSONObject result = executeTaskViaLocalMcp(task);
                        postResult(activeBase, taskId, result);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Bridge poll/dispatch error", t);
                    if (taskId != null && !taskId.isEmpty()) {
                        postResult(activeBase, taskId, errorResult("Dispatch exception: " + t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage())));
                    }
                    sleepQuietly(1000L);
                }
            }
        }, "rustudio-mcp-bridge");
        bridgeThread.setDaemon(true);
        bridgeThread.start();
    }

    private JSONObject executeTaskViaLocalMcp(JSONObject task) {
        try {
            String actionType = task.optString("action_type", "luau");
            String luauCode = task.optString("luau_code", "");
            if ("import_asset".equals(actionType) && luauCode.isEmpty()) {
                String assetName = task.optString("asset_name", "ImportedAsset")
                    .replace("\\", "\\\\").replace("\"", "\\\"");
                String fmt = task.optString("format", "fbx")
                    .replace("\\", "\\\\").replace("\"", "\\\"");
                luauCode = "local m = Instance.new('Model') m.Name = \"" + assetName
                    + "\" m:SetAttribute('SourceFormat', \"" + fmt
                    + "\") m:SetAttribute('ImportedBy', 'universal-3d-mcp') m.Parent = workspace return m:GetFullName()";
            }

            if (luauCode.trim().isEmpty()) {
                return errorResult("Empty luau_code payload");
            }

            LocalMcpConfig cfg = loadLocalMcpConfig();
            if (!cfg.enabled) {
                return errorResult(
                    "Rustudio local MCP server is disabled. Open MCP Server settings inside Gemini Studio and turn it ON."
                );
            }

            JSONObject rpc = new JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "tools/call")
                .put("params", new JSONObject()
                    .put("name", "run_luau")
                    .put("arguments", new JSONObject()
                        .put("code", luauCode)
                        .put("target", "edit")
                        .put("timeout", 40)));

            String localUrl = "http://127.0.0.1:" + cfg.port + "/mcp";
            HttpResult localResp = httpPostJson(localUrl, rpc.toString(), cfg.requireToken ? cfg.token : null, 45000);
            if (localResp.status < 200 || localResp.status >= 300) {
                return errorResult(
                    "Local Rustudio MCP returned HTTP " + localResp.status + " on 127.0.0.1:" + cfg.port
                        + " — " + trimForError(localResp.body)
                );
            }

            String jsonText = extractJsonPayload(localResp.body);
            JSONObject rpcOut = new JSONObject(jsonText);
            if (rpcOut.has("error") && !rpcOut.isNull("error")) {
                return errorResult("Local MCP error: " + rpcOut.get("error").toString());
            }

            JSONObject resObj = rpcOut.optJSONObject("result");
            boolean isError = resObj != null && resObj.optBoolean("isError", false);
            StringBuilder textOut = new StringBuilder();
            if (resObj != null) {
                JSONArray content = resObj.optJSONArray("content");
                if (content != null) {
                    for (int i = 0; i < content.length(); i++) {
                        JSONObject item = content.optJSONObject(i);
                        if (item != null && "text".equals(item.optString("type"))) {
                            if (textOut.length() > 0) textOut.append("\n");
                            textOut.append(item.optString("text", ""));
                        }
                    }
                }
            }

            JSONObject out = new JSONObject();
            out.put("ok", !isError);
            out.put("app_name", "roblox");
            if (isError) {
                out.put("error", textOut.length() > 0 ? textOut.toString() : "run_luau failed");
            } else {
                out.put("output", new JSONObject()
                    .put("target_service", task.optString("target_service", "Workspace"))
                    .put("result", textOut.toString()));
            }
            return out;
        } catch (Throwable t) {
            return errorResult(t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
        }
    }

    private void postResult(String activeBase, String taskId, JSONObject result) {
        String payload = result.toString();
        String path = "/api/bridge/result/" + taskId;
        String otherBase = PRIMARY_BASE.equals(activeBase) ? FALLBACK_BASE : PRIMARY_BASE;
        String[] targets = new String[] { activeBase, otherBase, activeBase };
        for (int i = 0; i < targets.length; i++) {
            HttpResult r = httpPostJson(targets[i] + path, payload, null, 15000);
            if (r.status >= 200 && r.status < 300) {
                Log.i(TAG, "Posted result for " + taskId + " to " + targets[i] + " (HTTP " + r.status + ")");
                return;
            }
            Log.w(TAG, "Result POST attempt " + (i + 1) + " failed for " + taskId + " (HTTP " + r.status + "): " + trimForError(r.body));
            sleepQuietly(500L);
        }
    }

    private static JSONObject errorResult(String msg) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", false);
            obj.put("app_name", "roblox");
            obj.put("error", msg);
        } catch (Throwable ignored) {
        }
        return obj;
    }

    private LocalMcpConfig loadLocalMcpConfig() {
        LocalMcpConfig cfg = new LocalMcpConfig();
        File[] candidates = new File[] {
            new File(getFilesDir(), "config/rustudio/mcp.json"),
            new File(getFilesDir(), ".config/rustudio/mcp.json"),
        };
        for (File f : candidates) {
            if (!f.exists() || !f.isFile()) continue;
            try (InputStream in = new FileInputStream(f)) {
                String raw = readAll(in);
                JSONObject obj = new JSONObject(raw);
                cfg.port = obj.optInt("port", DEFAULT_LOCAL_MCP_PORT);
                cfg.token = obj.optString("token", "");
                cfg.requireToken = obj.optBoolean("require_token", true);
                cfg.enabled = obj.optBoolean("enabled", true);
                return cfg;
            } catch (Throwable t) {
                Log.w(TAG, "Failed reading mcp.json from " + f.getAbsolutePath(), t);
            }
        }
        return cfg;
    }

    private static final class LocalMcpConfig {
        int port = DEFAULT_LOCAL_MCP_PORT;
        String token = "";
        boolean requireToken = true;
        boolean enabled = true;
    }

    private static final class HttpResult {
        final int status;
        final String body;

        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static String httpGet(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(timeoutMs);
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                try (InputStream in = conn.getInputStream()) {
                    return readAll(in);
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpResult httpPostJson(String urlStr, String jsonBody, String bearerToken, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json, text/event-stream");
            if (bearerToken != null && !bearerToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
                out.flush();
            }
            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            String body = stream != null ? readAll(stream) : "";
            return new HttpResult(code, body);
        } catch (Throwable t) {
            return new HttpResult(0, t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String extractJsonPayload(String body) {
        if (body == null) return "{}";
        String trimmed = body.trim();
        if (trimmed.startsWith("{")) return trimmed;
        // Handle SSE framing (`data: {...}`) from Streamable HTTP MCP servers.
        String lastData = null;
        for (String line : trimmed.split("\n")) {
            String s = line.trim();
            if (s.startsWith("data:")) {
                String val = s.substring(5).trim();
                if (val.startsWith("{")) lastData = val;
            }
        }
        return lastData != null ? lastData : trimmed;
    }

    private static String readAll(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private static String trimForError(String text) {
        if (text == null) return "";
        String t = text.replace('\n', ' ').trim();
        return t.length() > 240 ? t.substring(0, 240) + "..." : t;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        stopAndCleanup();
        android.os.Process.killProcess(android.os.Process.myPid());
        System.exit(0);
    }

    @Override
    public void onDestroy() {
        running = false;
        bridgeActive = false;
        if (bridgeThread != null) bridgeThread.interrupt();
        releaseWakeLock();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopAndCleanup() {
        running = false;
        bridgeActive = false;
        if (bridgeThread != null) bridgeThread.interrupt();
        releaseWakeLock();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                @SuppressWarnings("deprecation")
                boolean remove = true;
                stopForeground(remove);
            }
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID,
            "Active Editor Session",
            NotificationManager.IMPORTANCE_LOW
        );
        ch.setDescription("Keeps Gemini Studio MCP bridge alive in the background.");
        ch.setShowBadge(false);
        ch.setSound(null, null);
        ch.enableVibration(false);
        ch.enableLights(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent resumeIntent = new Intent(this, RustudioActivity.class);
        resumeIntent.addFlags(
            Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        );
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent resumePi = PendingIntent.getActivity(this, 1, resumeIntent, piFlags);

        Intent stopIntent = new Intent(this, KeepAliveService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stopIntent, piFlags);

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);

        int icon = getApplicationInfo().icon;
        if (icon != 0) {
            b.setSmallIcon(icon);
        }
        b.setContentTitle("Gemini Studio · MCP Executor Online")
            .setContentText("Cloud Run + Cloudflare bridge active. Tap to return.")
            .setContentIntent(resumePi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFERRED);
        }

        Notification.Action stopAction = new Notification.Action.Builder(
            null,
            "Stop Bridge",
            stopPi
        ).build();
        b.addAction(stopAction);

        return b.build();
    }
}
