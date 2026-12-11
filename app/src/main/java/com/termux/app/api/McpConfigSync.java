package com.termux.app.api;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads a plain-text MCP server list from shared storage and merges it into the
 * Claude Code user configuration, so users can add HTTP MCP servers by editing
 * a file instead of running `claude mcp add`.
 *
 * Format, one server per line:
 *     name | https://host/mcp | optional-token
 * Lines starting with # are comments. The token, when present, is sent as
 * `Authorization: Bearer <token>`. Existing mcpServers entries are preserved;
 * entries with the same name are replaced.
 */
public final class McpConfigSync {

    private static final String TAG = "McpConfigSync";
    public static final String SOURCE = "/storage/emulated/0/CC/mcp.txt";

    private McpConfigSync() {}

    public static JSONObject sync(Context context) throws Exception {
        File source = new File(SOURCE);
        JSONObject result = new JSONObject().put("ok", true).put("source", SOURCE);
        if (!source.isFile()) {
            return result.put("found", false);
        }

        Map<String, JSONObject> servers = new LinkedHashMap<>();
        int skipped = 0;
        int lineNumber = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(source), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                line = line.replace("﻿", "").trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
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

        String homeJson = new File(context.getFilesDir().getParentFile(), "home/.claude.json").getAbsolutePath();
        String[] targets = {
                "/storage/emulated/0/CC/.claude/.claude.json",
                homeJson,
        };
        int written = 0;
        for (String target : targets) {
            try {
                mergeInto(new File(target), servers);
                written++;
            } catch (Exception e) {
                Log.e(TAG, "Failed to update " + target, e);
            }
        }

        result.put("found", true)
                .put("servers", servers.size())
                .put("skipped", skipped)
                .put("files_written", written)
                .put("names", new org.json.JSONArray(servers.keySet()));
        Log.i(TAG, "Synced " + servers.size() + " MCP servers into " + written + " config files");
        return result;
    }

    private static void mergeInto(File file, Map<String, JSONObject> servers) throws Exception {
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
