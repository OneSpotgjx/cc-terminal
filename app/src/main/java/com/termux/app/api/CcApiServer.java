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
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.provider.MediaStore;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.speech.tts.TextToSpeech;
import android.telephony.SmsManager;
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
                        "GET /claude-sync"}));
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
                        .put("id", item.getId()));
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
