package com.termux.app.api;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.media.MediaRecorder;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.provider.AlarmClock;
import android.provider.CallLog;
import android.provider.CalendarContract;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.speech.RecognizerIntent;
import android.provider.MediaStore;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.speech.tts.TextToSpeech;
import android.telephony.SmsManager;
import android.provider.Telephony;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Loopback HTTP bridge that lets the bundled shell (and therefore the agent)
 * use a small, explicit set of Android capabilities. Bound to 127.0.0.1 and
 * gated by a token stored in the app's private files directory, so only a
 * process running as this app's uid can call it.
 */
public final class CcApiServer {

    private static final String TAG = "CcApiServer";
    private static final int PORT = 28765;
    private static final String TOKEN_FILE = "cc-api.token";
    private static final String CHANNEL_ID = "cc-api";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicInteger NOTIFY_ID = new AtomicInteger(1);
    private static volatile TextToSpeech tts;
    private static volatile MediaPlayer player;

    private static volatile boolean started = false;
    private static Context app;
    private static String token;

    private CcApiServer() {}

    public static synchronized void start(Context context) {
        if (started) return;
        started = true;
        app = context.getApplicationContext();
        try {
            token = loadOrCreateToken();
        } catch (Exception e) {
            Log.e(TAG, "Failed to prepare API token", e);
            return;
        }
        Thread server = new Thread(() -> {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
                Log.i(TAG, "Listening on 127.0.0.1:" + PORT);
                while (true) {
                    Socket client = socket.accept();
                    Thread worker = new Thread(() -> handle(client), "cc-api-conn");
                    worker.setDaemon(true);
                    worker.start();
                }
            } catch (Exception e) {
                Log.e(TAG, "Server stopped", e);
            }
        }, "cc-api-server");
        server.setDaemon(true);
        server.start();
    }

    private static String loadOrCreateToken() throws Exception {
        File file = new File(app.getFilesDir(), TOKEN_FILE);
        if (file.isFile()) {
            String existing = readFile(file).trim();
            if (existing.length() >= 32) return existing;
        }
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        StringBuilder builder = new StringBuilder();
        for (byte b : random) builder.append(String.format("%02x", b));
        String value = builder.toString();
        try (FileWriter writer = new FileWriter(file)) {
            writer.write(value);
        }
        try {
            android.system.Os.chmod(file.getAbsolutePath(), 0600);
        } catch (Exception ignored) {
        }
        return value;
    }

    private static String readFile(File file) throws Exception {
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) builder.append(line);
        }
        return builder.toString();
    }

    private static void handle(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(35000);
            BufferedReader in = new BufferedReader(new InputStreamReader(
                    client.getInputStream(), StandardCharsets.UTF_8));
            OutputStream out = client.getOutputStream();

            String requestLine = in.readLine();
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] requestParts = requestLine.split(" ");
            if (requestParts.length < 2) return;

            String headerToken = null;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("X-CC-Token")) {
                    headerToken = line.substring(colon + 1).trim();
                }
            }

            if (token == null || headerToken == null || !constantTimeEquals(token, headerToken)) {
                respond(out, 403, error("invalid or missing X-CC-Token"));
                return;
            }

            String target = requestParts[1];
            URI uri = URI.create("http://127.0.0.1" + target);
            String path = uri.getPath();
            Map<String, String> query = parseQuery(uri.getRawQuery());

            try {
                JSONObject result = route(path, query);
                respond(out, 200, result.toString());
            } catch (ApiException e) {
                respond(out, e.status, error(e.getMessage()));
            } catch (Exception e) {
                Log.e(TAG, "Request failed: " + target, e);
                respond(out, 500, error(e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        } catch (Exception e) {
            Log.e(TAG, "Connection failed", e);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) diff |= a.charAt(i) ^ b.charAt(i);
        return diff == 0;
    }

    private static JSONObject route(String path, Map<String, String> q) throws Exception {
        if (path == null) throw new ApiException(400, "missing path");
        switch (path) {
            case "/ping":
                return ok().put("port", PORT);
            case "/device":
                return device();
            case "/open":
                return open(required(q, "target"));
            case "/notify":
                return notifyUser(opt(q, "title", "CC Terminal"), required(q, "text"));
            case "/clipboard":
                return clipboard(q);
            case "/toast":
                return toast(required(q, "text"));
            case "/share":
                return share(required(q, "text"));
            case "/apps":
                return apps(opt(q, "filter", ""));
            case "/volume":
                return volume(q);
            case "/vibrate":
                return vibrate(opt(q, "ms", "200"));
            case "/location":
                return location();
            case "/record":
                return record(q);
            case "/camera":
                return camera(q);
            case "/contacts":
                return contacts(q);
            case "/sms":
                return sms(q);
            case "/call":
                return call(q);
            case "/screen":
                return screen();
            case "/tap":
                return tap(q);
            case "/swipe":
                return swipe(q);
            case "/screenshot":
                return screenshot(q);
            case "/type":
                return typeText(q);
            case "/longpress":
                return longPress(q);
            case "/back":
                return globalAction(AccessibilityService.GLOBAL_ACTION_BACK, "back");
            case "/home":
                return globalAction(AccessibilityService.GLOBAL_ACTION_HOME, "home");
            case "/recents":
                return globalAction(AccessibilityService.GLOBAL_ACTION_RECENTS, "recents");
            case "/scroll":
                return scroll(q);
            case "/speak":
                return speak(q);
            case "/flashlight":
                return flashlight(q);
            case "/foreground":
                return foreground();
            case "/notifications":
                return notifications(q);
            case "/app-info":
                return appInfo(q);
            case "/force-stop":
                return forceStop(q);
            case "/brightness":
                return brightness(q);
            case "/video":
                return recordVideo(q);
            case "/intent":
                return sendIntent(q);
            case "/calendar":
                return calendarEvent(q);
            case "/alarm":
                return alarm(q);
            case "/sensor":
                return sensor(q);
            case "/wait":
                return waitForText(q);
            case "/click-id":
                return clickById(q);
            case "/doubletap":
                return doubleTap(q);
            case "/drag":
                return drag(q);
            case "/pinch":
                return pinch(q);
            case "/scroll-until":
                return scrollUntil(q);
            case "/open-notifications":
                return openSystemPanel("notifications");
            case "/open-quick-settings":
                return openSystemPanel("quick");
            case "/open-settings":
                return openSettings(q);
            case "/ls":
                return listDir(q);
            case "/read-file":
                return readTextFile(q);
            case "/write-file":
                return writeTextFile(q);
            case "/share-file":
                return shareFile(q);
            case "/play-audio":
                return playAudio(q);
            case "/stop-audio":
                return stopAudio();
            case "/listen":
                return listen();
            case "/geocode":
                return geocode(q);
            case "/reverse-geocode":
                return reverseGeocode(q);
            case "/network":
                return networkInfo();
            case "/sensor-list":
                return sensorList();
            case "/ringer":
                return ringer(q);
            case "/app-icon":
                return appIcon(q);
            case "/cancel-notification":
                return cancelNotification(q);
            case "/cancel-all":
                return cancelAll();
            case "/sms-list":
                return smsList(q);
            case "/call-log":
                return callLog(q);
            case "/calendar-events":
                return calendarEvents(q);
            case "/install":
                return installApk(q);
            case "/uninstall":
                return uninstall(q);
            case "/screen-record":
                return screenRecord(q);
            case "/save-screenshot":
                return screenshot(q);
            case "/mcp-sync":
            case "/claude-sync":
                return McpConfigSync.sync(app);
            case "/help":
                return ok().put("endpoints", new JSONArray(new String[]{
                        "GET /ping", "GET /device", "GET /open?target=URL|PACKAGE",
                        "GET /notify?title=&text=", "GET /clipboard[?set=TEXT]",
                        "GET /toast?text=", "GET /share?text=", "GET /apps?filter=",
                        "GET /volume?stream=music&level=0-100", "GET /vibrate?ms=200",
                        "GET /location", "GET /record?seconds=10&file=",
                        "GET /camera?file=", "GET /contacts?q=",
                        "GET /sms?to=&text=", "GET /call?number=",
                        "GET /screen", "GET /tap?text=|x=&y=", "GET /swipe?x1=&y1=&x2=&y2=&ms=",
                        "GET /screenshot?file=", "GET /type?text=", "GET /longpress?text=|x=&y=",
                        "GET /back", "GET /home", "GET /recents", "GET /scroll?dir=down|up",
                        "GET /speak?text=&lang=", "GET /flashlight?state=on|off",
                        "GET /foreground", "GET /notifications?limit=",
                        "GET /app-info?package=", "GET /force-stop?package=",
                        "GET /brightness?level=0-100", "GET /video?file=",
                        "GET /intent?action=&data=&package=&type=",
                        "GET /calendar?title=&begin=&end=", "GET /alarm?hour=&minute=",
                        "GET /sensor?type=accelerometer|light|proximity|gyroscope",
                        "GET /wait?text=&timeout=", "GET /click-id?id=",
                        "GET /doubletap?x=&y=", "GET /drag?x1=&y1=&x2=&y2=&ms=",
                        "GET /pinch?x=&y=&dir=in|out", "GET /scroll-until?text=",
                        "GET /open-notifications", "GET /open-quick-settings",
                        "GET /open-settings?panel=", "GET /ls?path=",
                        "GET /read-file?path=", "GET /write-file?path=&text=",
                        "GET /share-file?path=", "GET /play-audio?path=", "GET /stop-audio",
                        "GET /listen", "GET /geocode?address=", "GET /reverse-geocode?lat=&lon=",
                        "GET /network", "GET /sensor-list", "GET /ringer?mode=",
                        "GET /app-icon?package=", "GET /cancel-notification?key=",
                        "GET /cancel-all", "GET /sms-list?limit=", "GET /call-log?limit=",
                        "GET /calendar-events?limit=", "GET /install?path=",
                        "GET /uninstall?package=", "GET /screen-record?seconds=",
                        "GET /save-screenshot?file=", "GET /claude-sync"}));
            default:
                throw new ApiException(404, "unknown endpoint " + path);
        }
    }

    private static JSONObject device() throws Exception {
        JSONObject o = ok();
        o.put("model", Build.MODEL);
        o.put("brand", Build.BRAND);
        o.put("manufacturer", Build.MANUFACTURER);
        o.put("android", Build.VERSION.RELEASE);
        o.put("sdk", Build.VERSION.SDK_INT);

        BatteryManager battery = (BatteryManager) app.getSystemService(Context.BATTERY_SERVICE);
        if (battery != null) {
            o.put("battery", battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY));
        }
        Intent status = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (status != null) {
            int state = status.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            o.put("charging", state == BatteryManager.BATTERY_STATUS_CHARGING
                    || state == BatteryManager.BATTERY_STATUS_FULL);
        }

        StatFs data = new StatFs(Environment.getDataDirectory().getPath());
        long total = data.getBlockCountLong() * data.getBlockSizeLong();
        long free = data.getAvailableBlocksLong() * data.getBlockSizeLong();
        o.put("storage_total", total);
        o.put("storage_free", free);

        DisplayMetrics metrics = app.getResources().getDisplayMetrics();
        o.put("screen_width", metrics.widthPixels);
        o.put("screen_height", metrics.heightPixels);
        o.put("screen_density", metrics.densityDpi);
        return o;
    }

    private static JSONObject open(String target) throws Exception {
        Intent intent = null;
        if (target.startsWith("http://") || target.startsWith("https://")
                || target.startsWith("mailto:") || target.startsWith("tel:")) {
            intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
        } else {
            Intent launch = app.getPackageManager().getLaunchIntentForPackage(target);
            if (launch != null) intent = launch;
        }
        if (intent == null) throw new ApiException(404, "no activity for " + target);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(intent);
        return ok().put("target", target);
    }

    private static JSONObject notifyUser(String title, String text) throws Exception {
        NotificationManager manager =
                (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) throw new ApiException(500, "notification service unavailable");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "CC Terminal API", NotificationManager.IMPORTANCE_DEFAULT);
            manager.createNotificationChannel(channel);
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(app, CHANNEL_ID)
                : new Notification.Builder(app);
        builder.setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text));
        manager.notify(NOTIFY_ID.incrementAndGet(), builder.build());
        return ok();
    }

    private static JSONObject clipboard(Map<String, String> q) throws Exception {
        ClipboardManager manager =
                (ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE);
        if (manager == null) throw new ApiException(500, "clipboard service unavailable");
        if (q.containsKey("set")) {
            manager.setPrimaryClip(ClipData.newPlainText("cc-api", q.get("set")));
            return ok();
        }
        try {
            ClipData clip = manager.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return ok().put("text", "");
            CharSequence text = clip.getItemAt(0).coerceToText(app);
            return ok().put("text", text == null ? "" : text.toString());
        } catch (SecurityException e) {
            throw new ApiException(403, "clipboard is only readable while the app is in the foreground");
        }
    }

    private static JSONObject toast(String text) throws Exception {
        MAIN.post(() -> Toast.makeText(app, text, Toast.LENGTH_SHORT).show());
        return ok();
    }

    private static JSONObject share(String text) throws Exception {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text);
        Intent chooser = Intent.createChooser(send, "Share");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(chooser);
        return ok();
    }

    private static JSONObject apps(String filter) throws Exception {
        PackageManager pm = app.getPackageManager();
        List<ApplicationInfo> installed = pm.getInstalledApplications(0);
        String needle = filter.toLowerCase();
        JSONArray list = new JSONArray();
        int count = 0;
        for (ApplicationInfo info : installed) {
            String label = pm.getApplicationLabel(info).toString();
            if (!needle.isEmpty()
                    && !label.toLowerCase().contains(needle)
                    && !info.packageName.toLowerCase().contains(needle)) continue;
            JSONObject item = new JSONObject();
            item.put("package", info.packageName);
            item.put("label", label);
            list.put(item);
            if (++count >= 100) break;
        }
        return ok().put("count", count).put("apps", list);
    }

    private static JSONObject volume(Map<String, String> q) throws Exception {
        AudioManager audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) throw new ApiException(500, "audio service unavailable");
        int stream = streamOf(opt(q, "stream", "music"));
        int max = audio.getStreamMaxVolume(stream);
        if (q.containsKey("level")) {
            int level = Integer.parseInt(q.get("level"));
            level = Math.max(0, Math.min(100, level));
            audio.setStreamVolume(stream, Math.round(max * level / 100f), 0);
        }
        int current = audio.getStreamVolume(stream);
        return ok().put("stream", opt(q, "stream", "music"))
                .put("level", max == 0 ? 0 : Math.round(current * 100f / max))
                .put("max", max);
    }

    private static int streamOf(String name) {
        switch (name) {
            case "ring": return AudioManager.STREAM_RING;
            case "alarm": return AudioManager.STREAM_ALARM;
            case "notification": return AudioManager.STREAM_NOTIFICATION;
            case "system": return AudioManager.STREAM_SYSTEM;
            case "call": return AudioManager.STREAM_VOICE_CALL;
            default: return AudioManager.STREAM_MUSIC;
        }
    }

    private static JSONObject vibrate(String ms) throws Exception {
        Vibrator vibrator = (Vibrator) app.getSystemService(Context.VIBRATOR_SERVICE);
        if (vibrator == null || !vibrator.hasVibrator()) {
            throw new ApiException(501, "no vibrator");
        }
        long duration = Math.max(1, Math.min(5000, Long.parseLong(ms)));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE));
        } else {
            vibrator.vibrate(duration);
        }
        return ok();
    }

    private static JSONObject waitForText(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        String needle = required(q, "text");
        int timeout;
        try {
            timeout = Integer.parseInt(opt(q, "timeout", "10"));
        } catch (NumberFormatException e) {
            timeout = 10;
        }
        timeout = Math.max(1, Math.min(60, timeout));
        long deadline = System.currentTimeMillis() + timeout * 1000L;
        while (System.currentTimeMillis() < deadline) {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root != null && findByText(root, needle, 0) != null) {
                return ok().put("found", true).put("text", needle);
            }
            Thread.sleep(300);
        }
        throw new ApiException(504, "text not found within " + timeout + "s: " + needle);
    }

    private static JSONObject clickById(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        String id = required(q, "id");
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        AccessibilityNodeInfo node = findById(root, id, 0);
        if (node == null) throw new ApiException(404, "view id not found: " + id);
        AccessibilityNodeInfo target = node;
        while (target != null && !target.isClickable()) target = target.getParent();
        if (target == null || !target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            throw new ApiException(500, "view is not clickable: " + id);
        }
        return ok().put("id", id);
    }

    private static JSONObject doubleTap(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        int x = Integer.parseInt(required(q, "x"));
        int y = Integer.parseInt(required(q, "y"));
        Path path = new Path();
        path.moveTo(x, y);
        if (!gesture(service, path, 50)) throw new ApiException(500, "first tap cancelled");
        Thread.sleep(80);
        if (!gesture(service, path, 50)) throw new ApiException(500, "second tap cancelled");
        return ok().put("x", x).put("y", y);
    }

    private static JSONObject drag(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        int x1 = Integer.parseInt(required(q, "x1"));
        int y1 = Integer.parseInt(required(q, "y1"));
        int x2 = Integer.parseInt(required(q, "x2"));
        int y2 = Integer.parseInt(required(q, "y2"));
        int ms;
        try {
            ms = Integer.parseInt(opt(q, "ms", "800"));
        } catch (NumberFormatException e) {
            ms = 800;
        }
        ms = Math.max(100, Math.min(5000, ms));
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        if (!gesture(service, path, ms)) throw new ApiException(500, "drag cancelled");
        return ok().put("ms", ms);
    }

    private static JSONObject pinch(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        int x = Integer.parseInt(required(q, "x"));
        int y = Integer.parseInt(required(q, "y"));
        boolean zoomOut = "out".equalsIgnoreCase(opt(q, "dir", "out"));
        int from = zoomOut ? 80 : 260;
        int to = zoomOut ? 260 : 80;
        Path first = new Path();
        first.moveTo(x - from, y);
        first.lineTo(x - to, y);
        Path second = new Path();
        second.moveTo(x + from, y);
        second.lineTo(x + to, y);
        GestureDescription description = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(first, 0, 300))
                .addStroke(new GestureDescription.StrokeDescription(second, 0, 300))
                .build();
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] done = {false};
        boolean dispatched = service.dispatchGesture(description,
                new AccessibilityService.GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gestureDescription) {
                        done[0] = true;
                        latch.countDown();
                    }

                    @Override
                    public void onCancelled(GestureDescription gestureDescription) {
                        latch.countDown();
                    }
                }, null);
        if (!dispatched) throw new ApiException(500, "pinch dispatch failed");
        latch.await(5, TimeUnit.SECONDS);
        if (!done[0]) throw new ApiException(500, "pinch cancelled");
        return ok().put("dir", zoomOut ? "out" : "in");
    }

    private static JSONObject scrollUntil(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        String needle = required(q, "text");
        int attempts;
        try {
            attempts = Integer.parseInt(opt(q, "attempts", "10"));
        } catch (NumberFormatException e) {
            attempts = 10;
        }
        attempts = Math.max(1, Math.min(50, attempts));
        for (int i = 0; i < attempts; i++) {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root != null && findByText(root, needle, 0) != null) {
                return ok().put("found", true).put("attempts", i);
            }
            AccessibilityNodeInfo scrollable = findScrollable(root, 0);
            if (scrollable == null) throw new ApiException(404, "no scrollable view");
            if (!scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                throw new ApiException(500, "scroll action failed");
            }
            Thread.sleep(350);
        }
        throw new ApiException(504, "text not found after " + attempts + " scrolls: " + needle);
    }

    private static JSONObject openSystemPanel(String panel) throws Exception {
        CcAccessibilityService service = accessibility();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            throw new ApiException(501, "requires Android 12+");
        }
        int action = "quick".equals(panel)
                ? AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                : AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS;
        if (!service.performGlobalAction(action)) throw new ApiException(500, "global action failed");
        return ok().put("panel", panel);
    }

    private static JSONObject openSettings(Map<String, String> q) throws Exception {
        String panel = opt(q, "panel", "settings").toLowerCase(Locale.ROOT);
        Intent intent;
        switch (panel) {
            case "wifi": intent = new Intent(Settings.ACTION_WIFI_SETTINGS); break;
            case "bluetooth": intent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS); break;
            case "location": intent = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS); break;
            case "notifications": intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS); break;
            case "app": {
                String pkg = required(q, "package");
                intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + pkg));
                break;
            }
            default: intent = new Intent(Settings.ACTION_SETTINGS); break;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(intent);
        return ok().put("panel", panel);
    }

    private static JSONObject listDir(Map<String, String> q) throws Exception {
        File dir = userFile(opt(q, "path", "/storage/emulated/0/CC"));
        if (!dir.isDirectory()) throw new ApiException(404, "not a directory: " + dir);
        File[] files = dir.listFiles();
        JSONArray list = new JSONArray();
        if (files != null) {
            java.util.Arrays.sort(files, java.util.Comparator.comparing(File::getName));
            for (File file : files) {
                if (list.length() >= 500) break;
                list.put(new JSONObject()
                        .put("name", file.getName())
                        .put("dir", file.isDirectory())
                        .put("size", file.length())
                        .put("mtime", file.lastModified()));
            }
        }
        return ok().put("path", dir.getAbsolutePath()).put("entries", list);
    }

    private static JSONObject readTextFile(Map<String, String> q) throws Exception {
        File file = userFile(required(q, "path"));
        if (!file.isFile()) throw new ApiException(404, "not a file: " + file);
        if (file.length() > 262_144) throw new ApiException(413, "file is larger than 256 KiB");
        String text = readFile(file);
        return ok().put("path", file.getAbsolutePath()).put("text", text);
    }

    private static JSONObject writeTextFile(Map<String, String> q) throws Exception {
        File file = userFile(required(q, "path"));
        String text = required(q, "text");
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new ApiException(500, "cannot create " + parent);
        }
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return ok().put("path", file.getAbsolutePath()).put("bytes", file.length());
    }

    private static JSONObject shareFile(Map<String, String> q) throws Exception {
        File file = userFile(required(q, "path"));
        if (!file.isFile()) throw new ApiException(404, "not a file: " + file);
        Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + ".ccfiles", file);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("application/octet-stream");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(send, "Share file");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(chooser);
        return ok().put("path", file.getAbsolutePath());
    }

    private static JSONObject playAudio(Map<String, String> q) throws Exception {
        File file = userFile(required(q, "path"));
        if (!file.isFile()) throw new ApiException(404, "not a file: " + file);
        synchronized (CcApiServer.class) {
            if (player != null) {
                try {
                    player.stop();
                    player.release();
                } catch (Exception ignored) {
                }
                player = null;
            }
            MediaPlayer created = new MediaPlayer();
            created.setDataSource(file.getAbsolutePath());
            created.prepare();
            created.start();
            player = created;
        }
        return ok().put("path", file.getAbsolutePath());
    }

    private static JSONObject stopAudio() {
        synchronized (CcApiServer.class) {
            if (player != null) {
                try {
                    player.stop();
                    player.release();
                } catch (Exception ignored) {
                }
                player = null;
            }
        }
        return ok();
    }

    private static JSONObject listen() throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.RECORD_AUDIO)) {
            throw new ApiException(403, "microphone permission denied");
        }
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak now");
        int result = UiBridge.startForResult(intent, 60);
        if (result != Activity.RESULT_OK) throw new ApiException(408, "speech recognition canceled");
        return ok();
    }

    private static JSONObject geocode(Map<String, String> q) throws Exception {
        String address = required(q, "address");
        Geocoder geocoder = new Geocoder(app, Locale.getDefault());
        List<Address> results = geocoder.getFromLocationName(address, 1);
        if (results == null || results.isEmpty()) throw new ApiException(404, "address not found");
        Address first = results.get(0);
        return ok().put("latitude", first.getLatitude())
                .put("longitude", first.getLongitude())
                .put("address", String.valueOf(first.getAddressLine(0)));
    }

    private static JSONObject reverseGeocode(Map<String, String> q) throws Exception {
        double latitude = Double.parseDouble(required(q, "lat"));
        double longitude = Double.parseDouble(required(q, "lon"));
        Geocoder geocoder = new Geocoder(app, Locale.getDefault());
        List<Address> results = geocoder.getFromLocation(latitude, longitude, 1);
        if (results == null || results.isEmpty()) throw new ApiException(404, "no address at this location");
        Address first = results.get(0);
        return ok().put("address", String.valueOf(first.getAddressLine(0)));
    }

    private static JSONObject networkInfo() throws Exception {
        ConnectivityManager manager =
                (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) throw new ApiException(500, "connectivity service unavailable");
        android.net.Network network = manager.getActiveNetwork();
        JSONObject info = ok();
        if (network == null) return info.put("connected", false);
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
        info.put("connected", true);
        if (capabilities != null) {
            info.put("wifi", capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                    .put("cellular", capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
                    .put("vpn", capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                    .put("ethernet", capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        }
        LinkProperties properties = manager.getLinkProperties(network);
        if (properties != null) {
            JSONArray addresses = new JSONArray();
            for (android.net.LinkAddress address : properties.getLinkAddresses()) {
                addresses.put(address.getAddress().getHostAddress());
            }
            JSONArray dns = new JSONArray();
            for (java.net.InetAddress server : properties.getDnsServers()) {
                dns.put(server.getHostAddress());
            }
            info.put("addresses", addresses).put("dns", dns);
        }
        return info;
    }

    private static JSONObject sensorList() throws Exception {
        SensorManager manager = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        if (manager == null) throw new ApiException(500, "sensor service unavailable");
        JSONArray list = new JSONArray();
        for (Sensor sensor : manager.getSensorList(Sensor.TYPE_ALL)) {
            list.put(new JSONObject()
                    .put("name", sensor.getName())
                    .put("type", sensor.getType())
                    .put("vendor", sensor.getVendor())
                    .put("version", sensor.getVersion()));
        }
        return ok().put("count", list.length()).put("sensors", list);
    }

    private static JSONObject ringer(Map<String, String> q) throws Exception {
        AudioManager audio = (AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) throw new ApiException(500, "audio service unavailable");
        String mode = opt(q, "mode", "");
        if (mode.isEmpty()) {
            int current = audio.getRingerMode();
            String name = current == AudioManager.RINGER_MODE_SILENT ? "silent"
                    : current == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "normal";
            return ok().put("mode", name);
        }
        int value;
        switch (mode.toLowerCase(Locale.ROOT)) {
            case "silent": value = AudioManager.RINGER_MODE_SILENT; break;
            case "vibrate": value = AudioManager.RINGER_MODE_VIBRATE; break;
            default: value = AudioManager.RINGER_MODE_NORMAL; break;
        }
        try {
            audio.setRingerMode(value);
        } catch (SecurityException e) {
            throw new ApiException(403, "do-not-disturb permission is required");
        }
        return ok().put("mode", mode);
    }

    private static JSONObject appIcon(Map<String, String> q) throws Exception {
        String pkg = required(q, "package");
        Drawable icon = app.getPackageManager().getApplicationIcon(pkg);
        int width = Math.max(1, icon.getIntrinsicWidth());
        int height = Math.max(1, icon.getIntrinsicHeight());
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        icon.setBounds(0, 0, width, height);
        icon.draw(canvas);
        File out = outputFile("icons", null, ".png");
        try (FileOutputStream stream = new FileOutputStream(out)) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
        }
        bitmap.recycle();
        return ok().put("path", out.getAbsolutePath()).put("bytes", out.length());
    }

    private static JSONObject cancelNotification(Map<String, String> q) throws Exception {
        CcNotificationListener listener = CcNotificationListener.get();
        if (listener == null) throw new ApiException(403, "grant notification access first");
        String key = required(q, "key");
        listener.cancelNotification(key);
        return ok().put("key", key);
    }

    private static JSONObject cancelAll() throws Exception {
        CcNotificationListener listener = CcNotificationListener.get();
        if (listener == null) throw new ApiException(403, "grant notification access first");
        listener.cancelAllNotifications();
        return ok();
    }

    private static File userFile(String path) {
        if (path == null || path.trim().isEmpty()) throw new ApiException(400, "path required");
        File file = new File(path.trim());
        if (!file.isAbsolute()) file = new File("/storage/emulated/0/CC", path.trim());
        String absolute = file.getAbsolutePath();
        if (absolute.contains("..")) throw new ApiException(400, "invalid path");
        if (!(absolute.startsWith("/storage/emulated/0/")
                || absolute.startsWith("/data/data/com.zzh.cc/files/"))) {
            throw new ApiException(403, "path outside the allowed roots");
        }
        return file;
    }

    private static AccessibilityNodeInfo findById(AccessibilityNodeInfo node, String id, int depth) {
        if (node == null || depth > 30) return null;
        String viewId = node.getViewIdResourceName();
        if (viewId != null && viewId.contains(id)) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findById(node.getChild(i), id, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private static JSONObject smsList(Map<String, String> q) throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.READ_SMS)) {
            throw new ApiException(403, "read-sms permission denied");
        }
        int limit;
        try {
            limit = Integer.parseInt(opt(q, "limit", "30"));
        } catch (NumberFormatException e) {
            limit = 30;
        }
        limit = Math.max(1, Math.min(200, limit));
        JSONArray list = new JSONArray();
        try (android.database.Cursor cursor = app.getContentResolver().query(
                Telephony.Sms.Inbox.CONTENT_URI,
                new String[]{Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE},
                null, null, Telephony.Sms.DATE + " DESC")) {
            while (cursor != null && cursor.moveToNext() && list.length() < limit) {
                list.put(new JSONObject()
                        .put("from", cursor.getString(0))
                        .put("text", cursor.getString(1))
                        .put("date", cursor.getLong(2)));
            }
        }
        return ok().put("count", list.length()).put("messages", list);
    }

    private static JSONObject callLog(Map<String, String> q) throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.READ_CALL_LOG)) {
            throw new ApiException(403, "read-call-log permission denied");
        }
        int limit;
        try {
            limit = Integer.parseInt(opt(q, "limit", "30"));
        } catch (NumberFormatException e) {
            limit = 30;
        }
        limit = Math.max(1, Math.min(200, limit));
        JSONArray list = new JSONArray();
        try (android.database.Cursor cursor = app.getContentResolver().query(
                CallLog.Calls.CONTENT_URI,
                new String[]{CallLog.Calls.NUMBER, CallLog.Calls.TYPE,
                        CallLog.Calls.DATE, CallLog.Calls.DURATION},
                null, null, CallLog.Calls.DATE + " DESC")) {
            while (cursor != null && cursor.moveToNext() && list.length() < limit) {
                int type = cursor.getInt(1);
                String direction = type == CallLog.Calls.INCOMING_TYPE ? "incoming"
                        : type == CallLog.Calls.OUTGOING_TYPE ? "outgoing"
                        : type == CallLog.Calls.MISSED_TYPE ? "missed"
                        : type == CallLog.Calls.REJECTED_TYPE ? "rejected"
                        : type == CallLog.Calls.BLOCKED_TYPE ? "blocked" : String.valueOf(type);
                list.put(new JSONObject()
                        .put("number", cursor.getString(0))
                        .put("type", direction)
                        .put("date", cursor.getLong(2))
                        .put("duration", cursor.getLong(3)));
            }
        }
        return ok().put("count", list.length()).put("calls", list);
    }

    private static JSONObject calendarEvents(Map<String, String> q) throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.READ_CALENDAR)) {
            throw new ApiException(403, "read-calendar permission denied");
        }
        int limit;
        try {
            limit = Integer.parseInt(opt(q, "limit", "50"));
        } catch (NumberFormatException e) {
            limit = 50;
        }
        limit = Math.max(1, Math.min(200, limit));
        JSONArray list = new JSONArray();
        try (android.database.Cursor cursor = app.getContentResolver().query(
                CalendarContract.Events.CONTENT_URI,
                new String[]{CalendarContract.Events.TITLE,
                        CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND},
                null, null, CalendarContract.Events.DTSTART + " ASC")) {
            while (cursor != null && cursor.moveToNext() && list.length() < limit) {
                list.put(new JSONObject()
                        .put("title", cursor.getString(0))
                        .put("begin", cursor.getLong(1))
                        .put("end", cursor.getLong(2)));
            }
        }
        return ok().put("count", list.length()).put("events", list);
    }

    private static JSONObject installApk(Map<String, String> q) throws Exception {
        File file = userFile(required(q, "path"));
        if (!file.isFile()) throw new ApiException(404, "not a file: " + file);
        Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + ".ccfiles", file);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(intent);
        return ok().put("path", file.getAbsolutePath());
    }

    private static JSONObject uninstall(Map<String, String> q) throws Exception {
        String pkg = required(q, "package");
        Intent intent = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(intent);
        return ok().put("package", pkg);
    }

    private static JSONObject screenRecord(Map<String, String> q) throws Exception {
        MediaProjectionManager manager =
                (MediaProjectionManager) app.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager == null) throw new ApiException(500, "screen capture service unavailable");
        int seconds;
        try {
            seconds = Integer.parseInt(opt(q, "seconds", "10"));
        } catch (NumberFormatException e) {
            seconds = 10;
        }
        seconds = Math.max(1, Math.min(120, seconds));
        int result = UiBridge.startForResult(manager.createScreenCaptureIntent(), 60);
        Intent permissionData = UiBridge.lastResultData();
        if (result != Activity.RESULT_OK || permissionData == null) {
            throw new ApiException(408, "screen capture permission denied");
        }
        File out = outputFile("videos", q.get("file"), ".mp4");
        DisplayMetrics metrics = app.getResources().getDisplayMetrics();
        int width = Math.max(2, metrics.widthPixels & ~1);
        int height = Math.max(2, metrics.heightPixels & ~1);
        MediaRecorder recorder = null;
        MediaProjection projection = null;
        VirtualDisplay display = null;
        try {
            recorder = new MediaRecorder();
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(width, height);
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(8_000_000);
            recorder.setOutputFile(out.getAbsolutePath());
            recorder.prepare();
            projection = manager.getMediaProjection(result, permissionData);
            display = projection.createVirtualDisplay("cc-record", width, height,
                    metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    recorder.getSurface(), null, null);
            recorder.start();
            Thread.sleep(seconds * 1000L);
            recorder.stop();
        } catch (Exception e) {
            throw new ApiException(500, "screen recording failed: " + e.getMessage());
        } finally {
            if (recorder != null) {
                try {
                    recorder.release();
                } catch (Exception ignored) {
                }
            }
            if (display != null) {
                try {
                    display.release();
                } catch (Exception ignored) {
                }
            }
            if (projection != null) {
                try {
                    projection.stop();
                } catch (Exception ignored) {
                }
            }
        }
        return ok().put("path", out.getAbsolutePath()).put("bytes", out.length())
                .put("seconds", seconds);
    }

    private static JSONObject speak(Map<String, String> q) throws Exception {
        String text = required(q, "text");
        String language = opt(q, "lang", "zh");
        Locale locale = language.toLowerCase(Locale.ROOT).startsWith("en")
                ? Locale.US : Locale.SIMPLIFIED_CHINESE;
        synchronized (CcApiServer.class) {
            if (tts == null) {
                final CountDownLatch latch = new CountDownLatch(1);
                final boolean[] ready = {false};
                tts = new TextToSpeech(app, status -> {
                    ready[0] = status == TextToSpeech.SUCCESS;
                    latch.countDown();
                });
                latch.await(10, TimeUnit.SECONDS);
                if (!ready[0]) throw new ApiException(500, "text-to-speech initialization failed");
            }
            tts.setLanguage(locale);
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "cc-api");
        }
        return ok().put("chars", text.length());
    }

    private static JSONObject flashlight(Map<String, String> q) throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.CAMERA)) {
            throw new ApiException(403, "camera permission denied");
        }
        CameraManager manager = (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) throw new ApiException(500, "camera service unavailable");
        String torchId = null;
        for (String id : manager.getCameraIdList()) {
            Boolean available = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            if (Boolean.TRUE.equals(available)) {
                torchId = id;
                break;
            }
        }
        if (torchId == null) throw new ApiException(501, "no flashlight");
        boolean on = !"off".equalsIgnoreCase(opt(q, "state", "on"));
        manager.setTorchMode(torchId, on);
        return ok().put("on", on);
    }

    private static JSONObject foreground() throws Exception {
        CcAccessibilityService service = accessibility();
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        String pkg = root == null ? "" : String.valueOf(root.getPackageName());
        return ok().put("package", pkg);
    }

    private static JSONObject notifications(Map<String, String> q) throws Exception {
        CcNotificationListener listener = CcNotificationListener.get();
        if (listener == null) {
            throw new ApiException(403, "grant notification access to this app in system settings first");
        }
        int limit;
        try {
            limit = Integer.parseInt(opt(q, "limit", "30"));
        } catch (NumberFormatException e) {
            limit = 30;
        }
        limit = Math.max(1, Math.min(100, limit));
        JSONArray list = new JSONArray();
        StatusBarNotification[] active = listener.getActiveNotifications();
        if (active != null) {
            for (StatusBarNotification item : active) {
                if (list.length() >= limit) break;
                android.app.Notification notification = item.getNotification();
                Bundle extras = notification == null ? null : notification.extras;
                String title = extras == null ? "" : String.valueOf(
                        extras.getCharSequence(android.app.Notification.EXTRA_TITLE));
                String text = extras == null ? "" : String.valueOf(
                        extras.getCharSequence(android.app.Notification.EXTRA_TEXT));
                list.put(new JSONObject()
                        .put("package", item.getPackageName())
                        .put("title", title.equals("null") ? "" : title)
                        .put("text", text.equals("null") ? "" : text)
                        .put("time", item.getPostTime())
                        .put("id", item.getId())
                        .put("key", item.getKey()));
            }
        }
        return ok().put("count", list.length()).put("notifications", list);
    }

    private static JSONObject appInfo(Map<String, String> q) throws Exception {
        String pkg = required(q, "package");
        PackageManager pm = app.getPackageManager();
        ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
        PackageInfo packageInfo = pm.getPackageInfo(pkg, 0);
        return ok().put("package", pkg)
                .put("label", String.valueOf(pm.getApplicationLabel(info)))
                .put("version", packageInfo.versionName == null ? "" : packageInfo.versionName)
                .put("first_install", packageInfo.firstInstallTime)
                .put("last_update", packageInfo.lastUpdateTime)
                .put("system", (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0);
    }

    private static JSONObject forceStop(Map<String, String> q) throws Exception {
        String pkg = required(q, "package");
        ActivityManager manager = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) throw new ApiException(500, "activity service unavailable");
        manager.killBackgroundProcesses(pkg);
        return ok().put("package", pkg).put("note", "background processes only");
    }

    private static JSONObject brightness(Map<String, String> q) throws Exception {
        int level;
        try {
            level = Integer.parseInt(required(q, "level"));
        } catch (NumberFormatException e) {
            throw new ApiException(400, "level must be 0-100");
        }
        level = Math.max(0, Math.min(100, level));
        if (!Settings.System.canWrite(app)) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:" + app.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(intent);
            throw new ApiException(403, "grant the modify-system-settings permission, then retry");
        }
        Settings.System.putInt(app.getContentResolver(),
                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
        int value = Math.max(1, Math.round(255 * level / 100f));
        Settings.System.putInt(app.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, value);
        return ok().put("level", level);
    }

    private static JSONObject recordVideo(Map<String, String> q) throws Exception {
        File out = outputFile("videos", q.get("file"), ".mp4");
        Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + ".ccfiles", out);
        Intent intent = new Intent(MediaStore.ACTION_VIDEO_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        int result = UiBridge.startForResult(intent, 300);
        if (result != Activity.RESULT_OK) throw new ApiException(408, "video recording canceled or timed out");
        if (!out.isFile()) throw new ApiException(500, "camera returned no file");
        return ok().put("path", out.getAbsolutePath()).put("bytes", out.length());
    }

    private static JSONObject sendIntent(Map<String, String> q) throws Exception {
        String action = opt(q, "action", "");
        String data = opt(q, "data", "");
        String pkg = opt(q, "package", "");
        String type = opt(q, "type", "");
        if (action.isEmpty() && data.isEmpty()) throw new ApiException(400, "action or data required");
        Intent intent = new Intent(action.isEmpty() ? Intent.ACTION_VIEW : action);
        if (!data.isEmpty()) intent.setData(Uri.parse(data));
        if (!pkg.isEmpty()) intent.setPackage(pkg);
        if (!type.isEmpty()) intent.setType(type);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            app.startActivity(intent);
        } catch (android.content.ActivityNotFoundException e) {
            throw new ApiException(404, "no activity handles this intent");
        }
        return ok();
    }

    private static JSONObject calendarEvent(Map<String, String> q) throws Exception {
        String title = required(q, "title");
        long now = System.currentTimeMillis();
        long begin;
        long end;
        try {
            begin = Long.parseLong(opt(q, "begin", String.valueOf(now + 3_600_000L)));
            end = Long.parseLong(opt(q, "end", String.valueOf(begin + 3_600_000L)));
        } catch (NumberFormatException e) {
            throw new ApiException(400, "begin/end must be epoch milliseconds");
        }
        Intent intent = new Intent(Intent.ACTION_INSERT)
                .setData(CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(intent);
        return ok().put("title", title).put("begin", begin).put("end", end);
    }

    private static JSONObject alarm(Map<String, String> q) throws Exception {
        int hour;
        int minute;
        try {
            hour = Integer.parseInt(required(q, "hour"));
            minute = Integer.parseInt(required(q, "minute"));
        } catch (NumberFormatException e) {
            throw new ApiException(400, "hour/minute must be integers");
        }
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            throw new ApiException(400, "hour 0-23, minute 0-59");
        }
        Intent intent = new Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute);
        String message = opt(q, "message", "");
        if (!message.isEmpty()) intent.putExtra(AlarmClock.EXTRA_MESSAGE, message);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(intent);
        return ok().put("hour", hour).put("minute", minute);
    }

    private static JSONObject sensor(Map<String, String> q) throws Exception {
        String typeName = opt(q, "type", "accelerometer").toLowerCase(Locale.ROOT);
        int type;
        switch (typeName) {
            case "light": type = Sensor.TYPE_LIGHT; break;
            case "proximity": type = Sensor.TYPE_PROXIMITY; break;
            case "gyroscope": type = Sensor.TYPE_GYROSCOPE; break;
            default: type = Sensor.TYPE_ACCELEROMETER; break;
        }
        SensorManager manager = (SensorManager) app.getSystemService(Context.SENSOR_SERVICE);
        if (manager == null) throw new ApiException(500, "sensor service unavailable");
        Sensor sensor = manager.getDefaultSensor(type);
        if (sensor == null) throw new ApiException(501, "sensor not available: " + typeName);
        final CountDownLatch latch = new CountDownLatch(1);
        final float[][] values = {null};
        SensorEventListener listener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                if (values[0] == null) {
                    values[0] = event.values.clone();
                    latch.countDown();
                }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };
        manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL);
        latch.await(5, TimeUnit.SECONDS);
        manager.unregisterListener(listener);
        if (values[0] == null) throw new ApiException(504, "no sensor event received");
        JSONArray array = new JSONArray();
        for (float value : values[0]) array.put(value);
        return ok().put("type", typeName).put("values", array);
    }

    private static CcAccessibilityService accessibility() {
        CcAccessibilityService service = CcAccessibilityService.get();
        if (service == null) {
            throw new ApiException(403,
                    "enable accessibility for CC Terminal in system settings first");
        }
        return service;
    }

    private static JSONObject screen() throws Exception {
        CcAccessibilityService service = accessibility();
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null) throw new ApiException(503, "no active window");
        StringBuilder text = new StringBuilder();
        int[] count = {0};
        dumpNode(root, 0, text, count);
        return ok().put("nodes", count[0]).put("text", text.toString());
    }

    private static void dumpNode(AccessibilityNodeInfo node, int depth,
                                 StringBuilder out, int[] count) {
        if (node == null || count[0] >= 600) return;
        count[0]++;
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        out.append(spaces(depth)).append(node.getClassName());
        CharSequence label = node.getText();
        if (label != null && label.length() > 0) {
            out.append(" text=\"").append(escape(label.toString())).append('"');
        }
        CharSequence description = node.getContentDescription();
        if (description != null && description.length() > 0) {
            out.append(" desc=\"").append(escape(description.toString())).append('"');
        }
        out.append(" clickable=").append(node.isClickable())
                .append(" bounds=[").append(bounds.left).append(',').append(bounds.top)
                .append("][").append(bounds.right).append(',').append(bounds.bottom).append("]\n");
        for (int i = 0; i < node.getChildCount(); i++) {
            dumpNode(node.getChild(i), depth + 1, out, count);
        }
    }

    private static JSONObject tap(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        if (q.containsKey("x") && q.containsKey("y")) {
            int x = Integer.parseInt(q.get("x"));
            int y = Integer.parseInt(q.get("y"));
            Path path = new Path();
            path.moveTo(x, y);
            if (!gesture(service, path, 50)) throw new ApiException(500, "tap cancelled");
            return ok().put("by", "coordinates").put("x", x).put("y", y);
        }
        String needle = required(q, "text");
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        AccessibilityNodeInfo node = findByText(root, needle, 0);
        if (node == null) throw new ApiException(404, "text not found: " + needle);
        AccessibilityNodeInfo clickable = node;
        while (clickable != null && !clickable.isClickable()) clickable = clickable.getParent();
        if (clickable == null || !clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            throw new ApiException(500, "node is not clickable: " + needle);
        }
        return ok().put("by", "text").put("text", needle);
    }

    private static JSONObject swipe(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        int x1 = Integer.parseInt(required(q, "x1"));
        int y1 = Integer.parseInt(required(q, "y1"));
        int x2 = Integer.parseInt(required(q, "x2"));
        int y2 = Integer.parseInt(required(q, "y2"));
        int ms;
        try {
            ms = Integer.parseInt(opt(q, "ms", "300"));
        } catch (NumberFormatException e) {
            ms = 300;
        }
        ms = Math.max(50, Math.min(3000, ms));
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        if (!gesture(service, path, ms)) throw new ApiException(500, "swipe cancelled");
        return ok().put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2).put("ms", ms);
    }

    private static boolean gesture(CcAccessibilityService service, Path path, long durationMs)
            throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            throw new ApiException(501, "gestures require Android 7+");
        }
        GestureDescription description = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] completed = {false};
        boolean dispatched = service.dispatchGesture(description,
                new AccessibilityService.GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gestureDescription) {
                        completed[0] = true;
                        latch.countDown();
                    }

                    @Override
                    public void onCancelled(GestureDescription gestureDescription) {
                        latch.countDown();
                    }
                }, null);
        if (!dispatched) throw new ApiException(500, "gesture dispatch failed");
        latch.await(5, TimeUnit.SECONDS);
        return completed[0];
    }

    private static JSONObject screenshot(Map<String, String> q) throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw new ApiException(501, "screenshot requires Android 11+");
        }
        CcAccessibilityService service = accessibility();
        File out = outputFile("screenshots", q.get("file"), ".png");
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] error = {null};
        java.util.concurrent.Executor executor = command -> MAIN.post(command);
        service.takeScreenshot(Display.DEFAULT_DISPLAY, executor,
                new AccessibilityService.TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(AccessibilityService.ScreenshotResult result) {
                        try {
                            HardwareBuffer buffer = result.getHardwareBuffer();
                            Bitmap bitmap = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                            if (bitmap == null) throw new IllegalStateException("cannot wrap screenshot");
                            Bitmap copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
                            buffer.close();
                            if (copy == null) throw new IllegalStateException("cannot copy screenshot");
                            try (java.io.FileOutputStream stream = new java.io.FileOutputStream(out)) {
                                copy.compress(Bitmap.CompressFormat.PNG, 100, stream);
                            }
                            copy.recycle();
                        } catch (Exception e) {
                            error[0] = e.getMessage();
                        } finally {
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onFailure(int reason) {
                        error[0] = "screenshot failed: " + reason;
                        latch.countDown();
                    }
                });
        latch.await(20, TimeUnit.SECONDS);
        if (error[0] != null) throw new ApiException(500, error[0]);
        if (!out.isFile()) throw new ApiException(500, "screenshot not saved");
        return ok().put("path", out.getAbsolutePath()).put("bytes", out.length());
    }

    private static JSONObject typeText(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        String text = required(q, "text");
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        AccessibilityNodeInfo target = root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (target == null) target = findEditable(root, 0);
        if (target == null) throw new ApiException(404, "no editable field is focused");
        Bundle arguments = new Bundle();
        arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) {
            throw new ApiException(500, "ACTION_SET_TEXT failed");
        }
        return ok().put("typed", text.length());
    }

    private static JSONObject longPress(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        if (q.containsKey("x") && q.containsKey("y")) {
            int x = Integer.parseInt(q.get("x"));
            int y = Integer.parseInt(q.get("y"));
            Path path = new Path();
            path.moveTo(x, y);
            if (!gesture(service, path, 700)) throw new ApiException(500, "long press cancelled");
            return ok().put("by", "coordinates").put("x", x).put("y", y);
        }
        String needle = required(q, "text");
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        AccessibilityNodeInfo node = findByText(root, needle, 0);
        if (node == null) throw new ApiException(404, "text not found: " + needle);
        AccessibilityNodeInfo target = node;
        while (target != null && !target.isLongClickable()) target = target.getParent();
        if (target == null || !target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
            throw new ApiException(500, "node is not long-clickable: " + needle);
        }
        return ok().put("by", "text").put("text", needle);
    }

    private static JSONObject globalAction(int action, String name) throws Exception {
        CcAccessibilityService service = accessibility();
        if (!service.performGlobalAction(action)) {
            throw new ApiException(500, "global action failed: " + name);
        }
        return ok().put("action", name);
    }

    private static JSONObject scroll(Map<String, String> q) throws Exception {
        CcAccessibilityService service = accessibility();
        String direction = opt(q, "dir", "down");
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        AccessibilityNodeInfo target = null;
        if (q.containsKey("text")) {
            AccessibilityNodeInfo node = findByText(root, q.get("text"), 0);
            target = node;
            while (target != null && !target.isScrollable()) target = target.getParent();
        } else if (root != null) {
            AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            target = focus;
            while (target != null && !target.isScrollable()) target = target.getParent();
            if (target == null) target = findScrollable(root, 0);
        }
        if (target == null) throw new ApiException(404, "no scrollable view found");
        int action = direction.equalsIgnoreCase("up")
                ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
        if (!target.performAction(action)) throw new ApiException(500, "scroll action failed");
        return ok().put("dir", direction);
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isEditable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findEditable(node.getChild(i), depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private static AccessibilityNodeInfo findScrollable(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 30) return null;
        if (node.isScrollable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findScrollable(node.getChild(i), depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private static AccessibilityNodeInfo findByText(AccessibilityNodeInfo node, String needle,
                                                    int depth) {
        if (node == null || depth > 30) return null;
        CharSequence text = node.getText();
        CharSequence description = node.getContentDescription();
        if ((text != null && text.toString().contains(needle))
                || (description != null && description.toString().contains(needle))) {
            return node;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findByText(node.getChild(i), needle, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private static String spaces(int count) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < count; i++) builder.append("  ");
        return builder.toString();
    }

    private static String escape(String value) {
        return value.replace('"', '\'').replace('\n', ' ').replace('\r', ' ');
    }

    private static JSONObject location() throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION)) {
            throw new ApiException(403, "location permission denied");
        }
        LocationManager manager = (LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
        if (manager == null) throw new ApiException(500, "location service unavailable");
        String provider = manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                ? LocationManager.GPS_PROVIDER : LocationManager.NETWORK_PROVIDER;
        if (!manager.isProviderEnabled(provider)) throw new ApiException(503, "location providers disabled");

        final CountDownLatch latch = new CountDownLatch(1);
        final Location[] box = new Location[1];
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                box[0] = location;
                latch.countDown();
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {}

            @Override
            public void onProviderEnabled(String provider) {}

            @Override
            public void onProviderDisabled(String provider) {}
        };
        manager.requestSingleUpdate(provider, listener, Looper.getMainLooper());
        latch.await(20, TimeUnit.SECONDS);
        Location location = box[0];
        if (location == null) location = manager.getLastKnownLocation(provider);
        if (location == null) throw new ApiException(504, "no location fix; enable GPS and retry");
        return ok().put("latitude", location.getLatitude())
                .put("longitude", location.getLongitude())
                .put("accuracy", location.getAccuracy())
                .put("provider", location.getProvider())
                .put("time", location.getTime());
    }

    private static JSONObject record(Map<String, String> q) throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.RECORD_AUDIO)) {
            throw new ApiException(403, "microphone permission denied");
        }
        int seconds;
        try {
            seconds = Integer.parseInt(opt(q, "seconds", "10"));
        } catch (NumberFormatException e) {
            seconds = 10;
        }
        seconds = Math.max(1, Math.min(60, seconds));
        File out = outputFile("recordings", q.get("file"), ".m4a");
        MediaRecorder recorder = null;
        try {
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setOutputFile(out.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            Thread.sleep(seconds * 1000L);
            recorder.stop();
        } catch (Exception e) {
            throw new ApiException(500, "recording failed: " + e.getMessage());
        } finally {
            if (recorder != null) {
                try {
                    recorder.release();
                } catch (Exception ignored) {
                }
            }
        }
        return ok().put("path", out.getAbsolutePath()).put("bytes", out.length()).put("seconds", seconds);
    }

    private static JSONObject camera(Map<String, String> q) throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.CAMERA)) {
            throw new ApiException(403, "camera permission denied");
        }
        File out = outputFile("photos", q.get("file"), ".jpg");
        Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + ".ccfiles", out);
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        int result = UiBridge.startForResult(intent, 180);
        if (result != Activity.RESULT_OK) throw new ApiException(408, "camera canceled or timed out");
        if (!out.isFile()) throw new ApiException(500, "camera returned no file");
        return ok().put("path", out.getAbsolutePath()).put("bytes", out.length());
    }

    private static JSONObject contacts(Map<String, String> q) throws Exception {
        if (!UiBridge.ensurePermissions(Manifest.permission.READ_CONTACTS)) {
            throw new ApiException(403, "contacts permission denied");
        }
        String filter = opt(q, "q", "");
        String selection = filter.isEmpty() ? null
                : ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ? OR "
                + ContactsContract.CommonDataKinds.Phone.NUMBER + " LIKE ?";
        String[] args = filter.isEmpty() ? null : new String[]{"%" + filter + "%", "%" + filter + "%"};
        JSONArray list = new JSONArray();
        try (android.database.Cursor cursor = app.getContentResolver().query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER},
                selection, args, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
            while (cursor != null && cursor.moveToNext() && list.length() < 100) {
                list.put(new JSONObject()
                        .put("name", cursor.getString(0))
                        .put("number", cursor.getString(1)));
            }
        }
        return ok().put("count", list.length()).put("contacts", list);
    }

    private static JSONObject sms(Map<String, String> q) throws Exception {
        String to = required(q, "to");
        String text = required(q, "text");
        if (!UiBridge.ensurePermissions(Manifest.permission.SEND_SMS)) {
            throw new ApiException(403, "sms permission denied");
        }
        if (!UiBridge.confirm("发送短信", "发给 " + to + "：\n" + text)) {
            throw new ApiException(403, "canceled by user");
        }
        SmsManager.getDefault().sendTextMessage(to, null, text, null, null);
        return ok().put("to", to);
    }

    private static JSONObject call(Map<String, String> q) throws Exception {
        String number = required(q, "number");
        if (!UiBridge.ensurePermissions(Manifest.permission.CALL_PHONE)) {
            throw new ApiException(403, "call permission denied");
        }
        if (!UiBridge.confirm("拨打电话", "拨打 " + number + "？")) {
            throw new ApiException(403, "canceled by user");
        }
        Intent intent = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number)));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        app.startActivity(intent);
        return ok().put("number", number);
    }

    private static File outputFile(String subdir, String requested, String extension) {
        File root = new File("/storage/emulated/0/CC");
        File dir = new File(root, subdir);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new ApiException(500, "cannot create " + dir);
        }
        File file;
        String name = requested == null ? "" : requested.trim();
        if (name.isEmpty()) {
            file = new File(dir, "cc-" + System.currentTimeMillis() + extension);
        } else {
            if (name.contains("..")) throw new ApiException(400, "invalid file name");
            file = name.startsWith("/") ? new File(name) : new File(dir, name);
            if (!file.getAbsolutePath().startsWith(root.getAbsolutePath() + "/")) {
                throw new ApiException(400, "file must be under " + root);
            }
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new ApiException(500, "cannot create " + parent);
            }
        }
        return file;
    }

    private static String required(Map<String, String> q, String name) {
        String value = q.get(name);
        if (value == null || value.isEmpty()) throw new ApiException(400, "missing " + name);
        return value;
    }

    private static String opt(Map<String, String> q, String name, String fallback) {
        String value = q.get(name);
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return result;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            try {
                String key = eq < 0 ? pair : pair.substring(0, eq);
                String value = eq < 0 ? "" : pair.substring(eq + 1);
                result.put(URLDecoder.decode(key, "UTF-8"), URLDecoder.decode(value, "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    private static JSONObject ok() {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", true);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static String error(String message) {
        try {
            return new JSONObject().put("ok", false).put("error", message).toString();
        } catch (Exception e) {
            return "{\"ok\":false}";
        }
    }

    private static void respond(OutputStream out, int status, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + (status == 200 ? "OK" : "Error") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }

    private static final class ApiException extends RuntimeException {
        final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }
}
