package com.termux.app.api;

import android.content.Context;
import android.util.Log;

import com.termux.BuildConfig;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;

/**
 * Installs the tools that live in APK assets into $PREFIX on every app version
 * change. Bootstrap is only extracted when the prefix is first created, so
 * without this an APK update could not refresh the launcher, API client or the
 * MCP server.
 */
public final class BundledTools {

    private static final String TAG = "BundledTools";
    private static final String MARKER = "etc/cc-tools.version";
    private static final String[] TOOLS = {"cc-mcp", "cc-login", "cc-api"};
    private static final String[] TARGETS = {"bin/cc-mcp", "bin/login", "bin/cc-api"};

    private BundledTools() {}

    public static void ensure(Context context) {
        File prefix = new File(context.getFilesDir(), "usr");
        File bin = new File(prefix, "bin");
        if (!bin.isDirectory()) return; // bootstrap not extracted yet

        File marker = new File(prefix, MARKER);
        String current = BuildConfig.VERSION_CODE + ":" + BuildConfig.VERSION_NAME;
        if (marker.isFile() && current.equals(read(marker).trim())) return;

        for (int i = 0; i < TOOLS.length; i++) {
            try {
                copyAsset(context, TOOLS[i], new File(prefix, TARGETS[i]));
            } catch (Exception e) {
                Log.e(TAG, "Failed to install " + TARGETS[i], e);
                return;
            }
        }
        try {
            File parent = marker.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IllegalStateException("cannot create " + parent);
            }
            try (FileOutputStream out = new FileOutputStream(marker)) {
                out.write(current.getBytes());
            }
            android.system.Os.chmod(marker.getAbsolutePath(), 0600);
        } catch (Exception e) {
            Log.e(TAG, "Failed to write tools marker", e);
        }
    }

    private static void copyAsset(Context context, String asset, File target) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IllegalStateException("cannot create " + parent);
        }
        File tmp = new File(target.getAbsolutePath() + ".tmp");
        try (InputStream in = context.getAssets().open(asset);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        }
        if (target.exists() && !target.delete()) throw new IllegalStateException("cannot replace " + target);
        if (!tmp.renameTo(target)) throw new IllegalStateException("cannot move " + asset);
        try {
            android.system.Os.chmod(target.getAbsolutePath(), 0700);
        } catch (Exception ignored) {
        }
    }

    private static String read(File file) {
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), "UTF-8"))) {
            String line;
            while ((line = reader.readLine()) != null) builder.append(line);
        } catch (Exception e) {
            return "";
        }
        return builder.toString();
    }
}
