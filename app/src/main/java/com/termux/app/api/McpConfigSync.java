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
    private static final Pattern URL_LINE = Pattern.compile(
            "^(?:url|base\\s*url|base_url|地址|接口地址)\\s*[:：]\\s*(.*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern KEY_LINE = Pattern.compile(
            "^(?:api\\s*key|apikey|token|密钥|api\\s*密钥)\\s*[:：]\\s*(.*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MODELS_LINE = Pattern.compile(
            "^(?:模型名称|模型|models?|model)\\s*[:：]\\s*(.*)$",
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
        String baseUrl = "";
        String apiToken = "";
        List<String> models = new ArrayList<>();
        boolean inMcp = true;
        boolean collectingModels = false;
        List<String> mcpBlock = new ArrayList<>();
        int skipped = 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(source), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.replace("﻿", "").trim();
                if (line.isEmpty()) {
                    finalizeMcpBlock(servers, mcpBlock);
                    collectingModels = false;
                    continue;
                }
                if (line.startsWith("#")) continue;
                if (line.startsWith("[") && line.endsWith("]")) {
                    String section = line.substring(1, line.length() - 1).toLowerCase();
                    finalizeMcpBlock(servers, mcpBlock);
                    inMcp = section.contains("mcp");
                    collectingModels = false;
                    continue;
                }
                Matcher modeMatcher = MODE_LINE.matcher(line);
                if (modeMatcher.matches()) {
                    mode = normalizeMode(modeMatcher.group(1).trim());
                    collectingModels = false;
                    continue;
                }
                Matcher urlMatcher = URL_LINE.matcher(line);
                if (urlMatcher.matches()) {
                    baseUrl = urlMatcher.group(1).trim();
                    collectingModels = false;
                    continue;
                }
                Matcher keyMatcher = KEY_LINE.matcher(line);
                if (keyMatcher.matches()) {
                    apiToken = keyMatcher.group(1).trim();
                    collectingModels = false;
                    continue;
                }
                Matcher modelMatcher = MODELS_LINE.matcher(line);
                if (modelMatcher.matches()) {
                    String first = modelMatcher.group(1).trim();
                    if (!first.isEmpty() && models.size() < 4) models.add(first);
                    collectingModels = true;
                    continue;
                }
                if (collectingModels && models.size() < 4) {
                    models.add(line);
                    continue;
                }
                if (inMcp) {
                    if (line.contains("|")) {
                        finalizeMcpBlock(servers, mcpBlock);
                        String[] parts = line.split("\\|", -1);
                        putServer(servers, parts[0].trim(),
                                parts[1].trim(), parts.length > 2 ? parts[2].trim() : "");
                    } else {
                        mcpBlock.add(line);
                    }
                    continue;
                }
                skipped++;
            }
        }

        finalizeMcpBlock(servers, mcpBlock);

        boolean apiConfigured = !baseUrl.isEmpty() && !apiToken.isEmpty();
        if (apiConfigured) writeClaudeSettings(context, baseUrl, apiToken, models);
        reverseFill(source, baseUrl, apiToken, models);
        ensurePermissionHint(source);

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
                .put("api_configured", apiConfigured)
                .put("models", models.size())
                .put("servers", servers.size())
                .put("removed", remove.size())
                .put("skipped", skipped)
                .put("files_written", written)
                .put("names", new JSONArray(servers.keySet()));
        Log.i(TAG, "Applied config: mode=" + mode + ", servers=" + servers.size()
                + ", removed=" + remove.size() + ", files=" + written);
        return result;
    }

    /** Insert a warning comment above the permission line when it is missing. */
    private static void ensurePermissionHint(File source) throws Exception {
        if (!source.getAbsolutePath().equals(SOURCE)) return;
        List<String> lines = readLines(source);
        int index = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (MODE_LINE.matcher(lines.get(i).trim()).matches()) {
                index = i;
                break;
            }
        }
        if (index < 0) return;
        String hint = "# 权限：normal = 普通（有审批）；bypass = 跳过所有权限确认（危险）";
        if (index > 0) {
            String previous = lines.get(index - 1).trim();
            if (previous.startsWith("#") && previous.contains("bypass")
                    && (previous.contains("危险") || previous.toLowerCase().contains("dangerous"))) {
                return;
            }
        }
        lines.add(index, hint);
        writeLines(source, lines);
    }

    /**
     * Mirror values that exist in Claude's settings back into the user file when
     * the corresponding fields are still empty. Values in the file always win.
     */
    private static void reverseFill(File source, String baseUrl, String apiToken,
                                    List<String> models) throws Exception {
        if (!source.getAbsolutePath().equals(SOURCE)) return;
        File settingsFile = new File("/storage/emulated/0/CC/.claude/settings.json");
        if (!settingsFile.isFile()) return;
        JSONObject root;
        try {
            root = new JSONObject(readFile(settingsFile));
        } catch (Exception e) {
            return;
        }
        JSONObject env = root.optJSONObject("env");
        if (env == null) return;

        String effectiveUrl = baseUrl.isEmpty() ? env.optString("ANTHROPIC_BASE_URL", "") : baseUrl;
        String effectiveToken = apiToken.isEmpty()
                ? env.optString("ANTHROPIC_AUTH_TOKEN", env.optString("ANTHROPIC_API_KEY", ""))
                : apiToken;
        List<String> effectiveModels = new ArrayList<>(models);
        if (effectiveModels.isEmpty()) {
            addModel(effectiveModels, env, "ANTHROPIC_MODEL");
            addModel(effectiveModels, env, "ANTHROPIC_DEFAULT_SONNET_MODEL");
            addModel(effectiveModels, env, "ANTHROPIC_DEFAULT_OPUS_MODEL");
            addModel(effectiveModels, env, "ANTHROPIC_DEFAULT_HAIKU_MODEL");
        }
        if (effectiveUrl.isEmpty() && effectiveToken.isEmpty() && effectiveModels.isEmpty()) return;

        List<String> lines = readLines(source);
        boolean changed = false;
        int modelHeader = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            Matcher urlMatcher = URL_LINE.matcher(line);
            if (urlMatcher.matches()) {
                if (urlMatcher.group(1).trim().isEmpty() && !effectiveUrl.isEmpty()) {
                    lines.set(i, "URL: " + effectiveUrl);
                    changed = true;
                }
                continue;
            }
            Matcher keyMatcher = KEY_LINE.matcher(line);
            if (keyMatcher.matches()) {
                if (keyMatcher.group(1).trim().isEmpty() && !effectiveToken.isEmpty()) {
                    lines.set(i, "API key: " + effectiveToken);
                    changed = true;
                }
                continue;
            }
            if (MODELS_LINE.matcher(line).matches()) modelHeader = i;
        }

        if (models.isEmpty() && modelHeader >= 0 && !effectiveModels.isEmpty()) {
            int end = modelHeader + 1;
            while (end < lines.size() && !lines.get(end).trim().isEmpty()) end++;
            if (end == modelHeader + 1) {
                List<String> insert = new ArrayList<>();
                for (int i = 0; i < effectiveModels.size() && i < 4; i++) {
                    insert.add(effectiveModels.get(i));
                }
                lines.addAll(modelHeader + 1, insert);
                changed = true;
            }
        }

        if (changed) writeLines(source, lines);
    }

    private static void addModel(List<String> models, JSONObject env, String key) {
        String value = env.optString(key, "").trim();
        if (!value.isEmpty() && !models.contains(value) && models.size() < 4) models.add(value);
    }

    private static List<String> readLines(File file) throws Exception {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) lines.add(line);
        }
        return lines;
    }

    private static void writeLines(File file, List<String> lines) throws Exception {
        File tmp = new File(file.getAbsolutePath() + ".cc-tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            for (String line : lines) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            }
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

    private static void finalizeMcpBlock(Map<String, JSONObject> servers, List<String> block) {
        try {
            if (block.size() >= 2) {
                String token = block.size() >= 3 ? block.get(2).trim() : "";
                if (token.toLowerCase().startsWith("token:")) token = token.substring(6).trim();
                else if (token.startsWith("令牌:")) token = token.substring(3).trim();
                putServer(servers, block.get(0), block.get(1), token);
            }
        } catch (Exception ignored) {
        }
        block.clear();
    }

    private static void putServer(Map<String, JSONObject> servers, String rawName,
                                  String url, String token) throws Exception {
        String name = sanitize(rawName);
        if (name.isEmpty() || !isHttpUrl(url)) return;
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

    private static void writeClaudeSettings(Context context, String baseUrl, String token,
                                            List<String> models) throws Exception {
        File file = new File("/storage/emulated/0/CC/.claude/settings.json");
        JSONObject root = new JSONObject();
        if (file.isFile()) {
            String existing = readFile(file).trim();
            if (!existing.isEmpty()) {
                try {
                    root = new JSONObject(existing);
                } catch (Exception e) {
                    Log.e(TAG, "Existing settings.json is not valid JSON", e);
                }
            }
        }
        JSONObject env = root.optJSONObject("env");
        if (env == null) env = new JSONObject();
        env.put("ANTHROPIC_BASE_URL", baseUrl);
        env.put("ANTHROPIC_AUTH_TOKEN", token);
        env.remove("ANTHROPIC_DEFAULT_SONNET_MODEL");
        env.remove("ANTHROPIC_DEFAULT_OPUS_MODEL");
        env.remove("ANTHROPIC_DEFAULT_HAIKU_MODEL");
        if (!models.isEmpty()) {
            env.put("ANTHROPIC_MODEL", models.get(0));
            String[] aliases = {
                    "ANTHROPIC_DEFAULT_SONNET_MODEL",
                    "ANTHROPIC_DEFAULT_OPUS_MODEL",
                    "ANTHROPIC_DEFAULT_HAIKU_MODEL",
            };
            for (int i = 1; i < models.size() && i <= aliases.length; i++) {
                env.put(aliases[i - 1], models.get(i));
            }
        }
        root.put("env", env);
        if (!root.has("permissions")) {
            JSONObject permissions = new JSONObject();
            permissions.put("defaultMode", "acceptEdits");
            root.put("permissions", permissions);
        }

        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IllegalStateException("cannot create " + parent);
        }
        File tmp = new File(file.getAbsolutePath() + ".cc-tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(pretty(root).getBytes(StandardCharsets.UTF_8));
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
            out.write(pretty(root).getBytes(StandardCharsets.UTF_8));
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
            out.write(pretty(array).getBytes(StandardCharsets.UTF_8));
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

    private static String pretty(JSONObject object) throws Exception {
        return object.toString(2).replace("\\/", "/");
    }

    private static String pretty(JSONArray array) throws Exception {
        return array.toString(2).replace("\\/", "/");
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
