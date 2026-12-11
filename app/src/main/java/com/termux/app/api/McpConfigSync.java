package com.termux.app.api;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Applies the unified user configuration file on every app start.
 *
 * Source: /storage/emulated/0/CC/claude配置.txt
 *
 *     # 权限模式：normal（普通，有审批）或 bypass（跳过所有权限确认，危险）
 *     权限: normal
 *
 *     [mcp]
 *     name | https://host/mcp | optional-token
 *
 * The MCP part is authoritative for the servers it manages: a name recorded by
 * a previous sync but absent now is removed from the config. Servers added by
 * other tools are never touched. The permission mode is written to a small
 * marker file the launcher reads before starting Claude Code.
 */
public final class McpConfigSync {

    private static final String TAG = "McpConfigSync";
    public static final String SOURCE = "/storage/emulated/0/CC/claude配置.txt";
    public static final String LEGACY = "/storage/emulated/0/CC/mcp.txt";
    private static final String MANAGED = "/storage/emulated/0/CC/.claude/.cc-mcp-managed.json";
    public static final String MODE_FILE = "/storage/emulated/0/CC/.claude/.cc-permission-mode";

    private static final Pattern MODE_LINE = Pattern.compile(
            "^(?:权限|权限模式|permission|mode)\\s*[:=：]\\s*(.+)$",
            Pattern.CASE_INSENSITIVE);

    private McpConfigSync() {}

    public static JSONObject sync(Context context) throws Exception {
        File source = new File(SOURCE);
        if (!source.isFile()) {
            File legacy = new File(LEGACY);
            if (legacy.isFile()) {
                source = legacy;
            } else {
                return new JSONObject().put("ok", true)
                        .put("source", SOURCE).put("found", false);
            }
        }

        Map<String, JSONObject> servers = new LinkedHashMap<>();
        String mode = "normal";
        boolean inMcp = true;
        int skipped = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(source), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.replace("﻿", "").trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("[") && line.endsWith("]")) {
                    String section = line.substring(1, line.length() - 1).toLowerCase();
                    inMcp = section.contains("mcp");
                    continue;
                }
                Matcher modeMatcher = MODE_LINE.matcher(line);
                if (modeMatcher.matches()) {
                    mode = normalizeMode(modeMatcher.group(1).trim());
                    continue;
                }
                if (!inMcp) continue;
                String[] parts = line.split("\\|", -1);
                if (parts.length < 2) {
                    skipped++;
                    continue;
                }
                String name = sanitize(parts[0].trim());
                String url = parts[1].trim();
                String token = parts.length > 2 ? parts[2].trim() : "";
                if (name.isEmpty() || !isHttpUrl(url)) {
                    skipped++;
                    continue;
                }
                JSONObject server = new JSONObject();
                server.put("type", "http");
                server.put("url", url);
                if (!token.isEmpty()) {
                    JSONObject headers = new JSONObject();
                    headers.put("Authorization", "Bearer " + token);
                    server.put("headers", headers);
                }
                servers.put(name, server);
            }
        }

        List<String> remove = new ArrayList<>();
        for (String previous : readManaged()) {
            if (!servers.containsKey(previous)) remove.add(previous);
        }

        Map<String, JSONObject> all = new LinkedHashMap<>(servers);
        JSONObject builtin = new JSONObject();
        builtin.put("type", "stdio");
        builtin.put("command", new File(context.getFilesDir(), "usr/bin/cc-mcp").getAbsolutePath());
        builtin.put("args", new JSONArray());
        all.put("cc_android", builtin);

        String homeJson = new File(context.getFilesDir(), "home/.claude.json").getAbsolutePath();
        String[] targets = {
                "/storage/emulated/0/CC/.claude/.claude.json",
                homeJson,
        };
        int written = 0;
        for (String target : targets) {
            try {
                mergeInto(new File(target), all, remove);
                written++;
            } catch (Exception e) {
                Log.e(TAG, "Failed to update " + target, e);
            }
        }
        writeManaged(servers.keySet());
        writeMode(mode);

        JSONObject result = new JSONObject().put("ok", true)
                .put("source", source.getAbsolutePath())
                .put("found", true)
                .put("mode", mode)
                .put("servers", servers.size())
                .put("removed", remove.size())
                .put("skipped", skipped)
                .put("files_written", written)
                .put("names", new JSONArray(servers.keySet()));
        Log.i(TAG, "Applied config: mode=" + mode + ", servers=" + servers.size()
                + ", removed=" + remove.size() + ", files=" + written);
        return result;
    }

    private static String normalizeMode(String raw) {
        String value = raw.toLowerCase();
        if (value.contains("bypass") || value.contains("绕过") || value.contains("全权限")
                || value.contains("skip") || value.contains("跳过")) {
            return "bypass";
        }
        return "normal";
    }

    private static void writeMode(String mode) throws Exception {
        File file = new File(MODE_FILE);
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IllegalStateException("cannot create " + parent);
        }
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write((mode + "\n").getBytes(StandardCharsets.UTF_8));
        }
        try {
            android.system.Os.chmod(file.getAbsolutePath(), 0600);
        } catch (Exception ignored) {
        }
    }

    private static void mergeInto(File file, Map<String, JSONObject> servers,
                                  List<String> remove) throws Exception {
        JSONObject root = new JSONObject();
        if (file.isFile()) {
            String text = readFile(file);
            if (!text.trim().isEmpty()) {
                try {
                    root = new JSONObject(text);
                } catch (Exception e) {
                    Log.e(TAG, "Existing config is not valid JSON, replacing: " + file, e);
                    root = new JSONObject();
                }
            }
        }
        JSONObject existing = root.optJSONObject("mcpServers");
        if (existing == null) existing = new JSONObject();
        for (String name : remove) existing.remove(name);
        for (Map.Entry<String, JSONObject> entry : servers.entrySet()) {
            existing.put(entry.getKey(), entry.getValue());
        }
        root.put("mcpServers", existing);

        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IllegalStateException("cannot create " + parent);
        }
        File tmp = new File(file.getAbsolutePath() + ".cc-tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(file)) {
            tmp.delete();
            throw new IllegalStateException("cannot replace " + file);
        }
        try {
            android.system.Os.chmod(file.getAbsolutePath(), 0600);
        } catch (Exception ignored) {
        }
    }

    private static List<String> readManaged() {
        List<String> names = new ArrayList<>();
        File file = new File(MANAGED);
        if (!file.isFile()) return names;
        try {
            JSONArray array = new JSONArray(readFile(file));
            for (int i = 0; i < array.length(); i++) {
                String name = array.optString(i);
                if (!name.isEmpty()) names.add(name);
            }
        } catch (Exception e) {
            Log.e(TAG, "Ignoring unreadable managed list", e);
        }
        return names;
    }

    private static void writeManaged(Iterable<String> names) throws Exception {
        JSONArray array = new JSONArray();
        for (String name : names) array.put(name);
        File file = new File(MANAGED);
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IllegalStateException("cannot create " + parent);
        }
        File tmp = new File(file.getAbsolutePath() + ".cc-tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(array.toString(2).getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(file)) {
            tmp.delete();
            throw new IllegalStateException("cannot replace " + file);
        }
        try {
            android.system.Os.chmod(file.getAbsolutePath(), 0600);
        } catch (Exception ignored) {
        }
    }

    private static String readFile(File file) throws Exception {
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) builder.append(line).append('\n');
        }
        return builder.toString();
    }

    private static boolean isHttpUrl(String value) {
        return value.startsWith("http://") || value.startsWith("https://");
    }

    private static String sanitize(String name) {
        StringBuilder builder = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.') {
                builder.append(c);
            } else if (builder.length() > 0 && builder.charAt(builder.length() - 1) != '-') {
                builder.append('-');
            }
        }
        return builder.toString().replaceAll("-+$", "");
    }
}
