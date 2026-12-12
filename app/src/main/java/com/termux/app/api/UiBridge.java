package com.termux.app.api;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Small mediator between the loopback API and the foreground TermuxActivity:
 * runtime permission prompts, activity results (camera), and confirmation
 * dialogs for sensitive actions.
 */
public final class UiBridge {

    private static final String TAG = "UiBridge";
    private static final AtomicInteger NEXT_CODE = new AtomicInteger(5000);
    private static final Map<Integer, CountDownLatch> PERMISSION_WAITERS = new ConcurrentHashMap<>();
    private static final Map<Integer, CountDownLatch> RESULT_WAITERS = new ConcurrentHashMap<>();
    private static final Map<Integer, Integer> RESULT_CODES = new ConcurrentHashMap<>();

    private static volatile Activity activity;
    private static volatile Intent lastResultData;

    private UiBridge() {}

    public static void attach(Activity value) {
        activity = value;
    }

    public static void detach(Activity value) {
        if (activity == value) activity = null;
    }

    public static Activity activity() {
        return activity;
    }

    public static boolean hasPermission(String permission) {
        Activity a = activity;
        return a != null && a.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** Request missing runtime permissions and wait for the user's answer. */
    public static boolean ensurePermissions(String... permissions) throws Exception {
        Activity a = activity;
        if (a == null) throw new IllegalStateException("app is not in the foreground");
        List<String> missing = new ArrayList<>();
        for (String permission : permissions) {
            if (a.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                missing.add(permission);
            }
        }
        if (missing.isEmpty()) return true;

        int code = NEXT_CODE.incrementAndGet();
        CountDownLatch latch = new CountDownLatch(1);
        PERMISSION_WAITERS.put(code, latch);
        a.runOnUiThread(() -> a.requestPermissions(missing.toArray(new String[0]), code));
        latch.await(90, TimeUnit.SECONDS);
        PERMISSION_WAITERS.remove(code);

        for (String permission : permissions) {
            if (a.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    public static void onPermissionsResult(int requestCode) {
        CountDownLatch latch = PERMISSION_WAITERS.get(requestCode);
        if (latch != null) latch.countDown();
    }

    /** Start an activity for result and wait; returns RESULT_CANCELED on timeout. */
    public static int startForResult(Intent intent, int timeoutSeconds) throws Exception {
        Activity a = activity;
        if (a == null) throw new IllegalStateException("app is not in the foreground");
        int code = NEXT_CODE.incrementAndGet();
        CountDownLatch latch = new CountDownLatch(1);
        RESULT_WAITERS.put(code, latch);
        a.runOnUiThread(() -> a.startActivityForResult(intent, code));
        latch.await(timeoutSeconds, TimeUnit.SECONDS);
        RESULT_WAITERS.remove(code);
        Integer result = RESULT_CODES.remove(code);
        return result == null ? Activity.RESULT_CANCELED : result;
    }

    public static Intent lastResultData() {
        return lastResultData;
    }

    public static void onActivityResult(int requestCode, int resultCode, Intent data) {
        lastResultData = data;
        RESULT_CODES.put(requestCode, resultCode);
        CountDownLatch latch = RESULT_WAITERS.get(requestCode);
        if (latch != null) latch.countDown();
    }

    /** Ask the user to confirm a sensitive action; returns false on timeout. */
    public static boolean confirm(String title, String message) throws Exception {
        Activity a = activity;
        if (a == null) throw new IllegalStateException("app is not in the foreground");
        final boolean[] answer = {false};
        final CountDownLatch latch = new CountDownLatch(1);
        a.runOnUiThread(() -> {
            try {
                new AlertDialog.Builder(a)
                        .setTitle(title)
                        .setMessage(message)
                        .setPositiveButton("允许", (dialog, which) -> {
                            answer[0] = true;
                            latch.countDown();
                        })
                        .setNegativeButton("取消", (dialog, which) -> latch.countDown())
                        .setCancelable(false)
                        .show();
            } catch (Exception e) {
                Log.e(TAG, "confirmation dialog failed", e);
                latch.countDown();
            }
        });
        return latch.await(90, TimeUnit.SECONDS) && answer[0];
    }
}
