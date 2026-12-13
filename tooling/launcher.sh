#!/system/bin/sh
# CC Terminal first-run launcher. Installed as $PREFIX/bin/login, which Termux
# runs for every new terminal session.

PREFIX=/data/data/com.zzh.cc/files/usr
CC_HOME=/storage/emulated/0/CC
CONF="$CC_HOME/.claude"

storage_ok() {
    [ -d /storage/emulated/0 ] || return 1
    probe=/storage/emulated/0/.cc-terminal-write-test
    ( : > "$probe" ) 2>/dev/null || return 1
    rm -f "$probe" 2>/dev/null
    return 0
}

request_storage() {
    am broadcast --user 0 \
        -a com.zzh.cc.app.reload_style \
        --es com.zzh.cc.app.reload_style storage \
        com.zzh.cc >/dev/null 2>&1
    i=0
    while [ "$i" -lt 10 ]; do
        storage_ok && return 0
        sleep 1
        i=$((i + 1))
    done
    echo "没有弹出授权窗口，正在为你打开“所有文件访问权限”设置页…"
    echo "请把“授予管理所有文件的权限”开关打开，然后按返回键回到 App。"
    am start -a android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION \
        -d "package:com.zzh.cc" >/dev/null 2>&1 ||
        am start -a android.settings.APPLICATION_DETAILS_SETTINGS \
            -d "package:com.zzh.cc" >/dev/null 2>&1
    i=0
    while [ "$i" -lt 90 ]; do
        storage_ok && { echo "✅ 存储权限已开启。"; return 0; }
        [ "$i" = 40 ] && echo "设置页没打开的话，请手动到：系统设置 → 应用 → Claude Code → 权限，开启“文件和媒体/所有文件访问”。"
        sleep 1
        i=$((i + 1))
    done
    return 1
}

if ! storage_ok; then
    echo "⚠️  Claude Code 需要“文件和媒体”权限，用来保存配置和工作区。"
    echo "    没有这个权限，配置只能放在 App 私有目录，卸载后就会丢失。"
    if ! request_storage; then
        echo
        echo "⚠️  未获得共享存储权限，配置将保存在 App 私有目录，卸载 App 后丢失。"
        echo "    想改用共享目录：到 系统设置 → 应用 → Claude Code → 权限，"
        echo "    开启“文件和媒体/所有文件访问”后，重新打开 App 即可。"
        CC_HOME="$HOME"
        CONF="$HOME/.claude"
    fi
fi

mkdir -p "$CC_HOME/workspace" "$CONF" 2>/dev/null

# glibc reads $PREFIX/glibc/etc/resolv.conf (Android has no /etc/resolv.conf).
# Refresh it from the device's current DNS so VPN/network changes are followed.
refresh_dns() {
    dns=$(getprop net.dns1 2>/dev/null)
    dns="$dns $(getprop net.dns2 2>/dev/null)"
    case "$dns" in
        *[0-9]*) ;;
        *) dns=$(dumpsys connectivity 2>/dev/null | grep 'DnsAddresses' | \
                grep -oE '([0-9]{1,3}\.){3}[0-9]{1,3}' | head -3 | tr '\n' ' ') ;;
    esac
    [ -n "$(echo "$dns" | tr -d ' ')" ] || dns="114.114.114.114 223.5.5.5"
    dns=$(echo "$dns" | tr -s ' ')
    mkdir -p "$PREFIX/glibc/etc" 2>/dev/null
    {
        for d in $dns; do echo "nameserver $d"; done
        echo "options timeout:2 attempts:2"
    } > "$PREFIX/glibc/etc/resolv.conf" 2>/dev/null
}

refresh_dns

# Self-heal prefixes created by older builds: the bridge client may be absent
# because bootstrap is only extracted when the prefix is first created.
if [ ! -x "$PREFIX/bin/cc-api" ]; then
    cat > "$PREFIX/bin/cc-api" <<'API'
#!/system/bin/sh
SELF=$(cd "$(dirname "$0")" && pwd)
PREFIX=$(dirname "$SELF")
TOKEN_FILE="$PREFIX/../cc-api.token"
if [ "$#" -eq 0 ]; then
  echo "usage: cc-api '/path?query'"
  echo "endpoints: /ping /device /open /notify /clipboard /toast /share /apps /volume /vibrate /claude-sync /help"
  exit 1
fi
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)
[ -n "$TOKEN" ] || { echo "cc-api: token missing; launch the app first" >&2; exit 1; }
exec "$PREFIX/bin/curl" -sS -m 240 -H "X-CC-Token: $TOKEN" "http://127.0.0.1:28765$*"
API
    chmod 700 "$PREFIX/bin/cc-api" 2>/dev/null
fi

# Unified user configuration: permission mode plus MCP servers, re-read on
# every launch.
CFG="$CC_HOME/claude配置.txt"
# Treat an empty file as missing too, otherwise a failed write leaves the user
# with a 0-byte file and no examples.
if [ ! -s "$CFG" ]; then
    if [ -f "$CC_HOME/mcp.txt" ]; then
        {
            echo '# 从 mcp.txt 迁移'
            echo '权限: normal'
            echo
            echo '[mcp]'
            cat "$CC_HOME/mcp.txt"
        } > "$CFG"
    else
        cat > "$CFG" <<'EOF'
# Claude Code 配置（每次启动读取，改完重新打开 App 生效）
# URL / API key / 模型留空时，会自动使用 App 里已经填好的配置

# 1) 接口地址（支持 http:// 或 https://）
#    示例：URL: https://api.example.com
URL:

# 2) 密钥（API key）
#    示例：API key: sk-xxxxxxxxxxxxxxxx
API key:

# 3) 模型名称，最多 4 个，每行一个
#    示例：模型名称: claude-sonnet-4-5
模型名称:

# 4) 权限：normal = 普通（每次操作要确认）；bypass = 跳过确认（危险）
权限: normal

[mcp]
# 外部 MCP 服务器（可选），没有就留空
# 写法一（单行）：名称 | 地址 | token(可选)
#    示例：my-tools | https://example.com/mcp | optional-token
# 写法二（多行）：名称一行、地址一行、token 可选第三行
#    多个服务器之间用空行隔开
EOF
    fi
    if [ ! -s "$CFG" ]; then
        echo "⚠️ 无法写入配置示例：$CFG"
        echo "    请检查存储空间或 App 的存储权限，然后重新打开 App。"
    fi
fi
i=0
while [ "$i" -lt 5 ]; do
    "$PREFIX/bin/cc-api" '/claude-sync' >/dev/null 2>&1 && break
    sleep 1
    i=$((i + 1))
done

valid_json_text() {
    case "$1" in
        *'"'*|*'\'*|*'
'*) return 1 ;;
    esac
    return 0
}

ask_settings() {
    echo
    echo "=========================================="
    echo "     Claude Code · 配置向导（共 3 步）"
    echo "=========================================="
    echo "开始前请准备好这 3 样东西（在 API 服务商后台都能找到）："
    echo "  ① 接口地址 Base URL：以 http:// 或 https:// 开头"
    echo "  ② 密钥 Token：通常以 sk- 开头"
    echo "  ③ 模型名 Model：例如 claude-sonnet-4-5"
    echo
    echo "小提示：密钥只保存在本机，不会上传到别处。"
    echo "        任何一步输入 0 都可以返回菜单。"
    echo

    while :; do
        echo "------------------------------------------"
        echo "第 1 步 / 共 3 步：接口地址（Base URL）"
        echo "------------------------------------------"
        echo "粘贴服务商给你的地址，支持 http:// 或 https://，例如："
        echo "  https://api.example.com"
        printf 'Base URL: '
        read -r URL
        URL=$(printf '%s' "$URL" | tr -d ' \r\n\t')
        [ "$URL" = "0" ] && { echo "已取消，返回菜单。"; return 1; }
        case "$URL" in
            "") echo "❌ 地址不能为空。请粘贴服务商给的接口地址；没有的话先去服务商后台复制。"; continue ;;
            http://*|https://*) ;;
            *://*) echo "❌ 只支持 http:// 或 https:// 开头的地址，请检查是不是复制错了。"; continue ;;
            *.*) URL="https://$URL"; echo "（已自动补全为 $URL）" ;;
            *) echo "❌ 地址格式不对。它应该像 https://api.example.com 或 http://api.example.com"; continue ;;
        esac
        valid_json_text "$URL" || { echo "❌ 地址里有引号、反斜杠或换行，请重新复制。"; continue; }
        break
    done

    while :; do
        echo
        echo "------------------------------------------"
        echo "第 2 步 / 共 3 步：密钥（Token）"
        echo "------------------------------------------"
        echo "粘贴服务商给你的密钥。输入时屏幕上不会显示，"
        echo "这是正常现象；粘贴后直接按回车。"
        printf 'Token: '
        stty -echo 2>/dev/null
        read -r TOKEN
        stty echo 2>/dev/null
        echo
        TOKEN=$(printf '%s' "$TOKEN" | tr -d ' \r\n\t')
        [ "$TOKEN" = "0" ] && { echo "已取消，返回菜单。"; return 1; }
        [ -n "$TOKEN" ] || { echo "❌ 密钥不能为空。请粘贴后按回车；输入 0 可返回菜单。"; continue; }
        valid_json_text "$TOKEN" || { echo "❌ 密钥里有引号或反斜杠，可能是复制不完整，请重新复制。"; continue; }
        break
    done

    while :; do
        echo
        echo "------------------------------------------"
        echo "第 3 步 / 共 3 步：模型名（Model）"
        echo "------------------------------------------"
        echo "填写服务商提供的模型名称，例如："
        echo "  claude-sonnet-4-5"
        echo "不确定的话可以问服务商，或先填这个再试。"
        printf '模型名: '
        read -r MODEL
        MODEL=$(printf '%s' "$MODEL" | tr -d ' \r\n\t')
        [ "$MODEL" = "0" ] && { echo "已取消，返回菜单。"; return 1; }
        [ -n "$MODEL" ] || { echo "❌ 模型名不能为空；输入 0 可返回菜单。"; continue; }
        valid_json_text "$MODEL" || { echo "❌ 模型名里有引号或反斜杠，请检查后重新输入。"; continue; }
        break
    done

    umask 077
    cat > "$CONF/settings.json.tmp" <<EOF
{
  "env": {
    "ANTHROPIC_BASE_URL": "$URL",
    "ANTHROPIC_AUTH_TOKEN": "$TOKEN",
    "ANTHROPIC_MODEL": "$MODEL"
  },
  "permissions": {
    "defaultMode": "acceptEdits"
  }
}
EOF
    if ! mv "$CONF/settings.json.tmp" "$CONF/settings.json" 2>/dev/null; then
        echo
        echo "❌ 保存配置失败：无法写入 $CONF/settings.json。"
        echo "   可能原因：存储空间不足，或 App 没有存储权限。"
        echo "   请清理空间或检查权限后重试；输入 0 可返回菜单。"
        return 1
    fi
    chmod 600 "$CONF/settings.json" 2>/dev/null
    echo
    echo "✅ 配置已保存。"
    echo "正在启动 Claude Code，首次启动可能需要约 1 分钟…"
    return 0
}

configured() {
    [ -f "$CONF/settings.json" ] &&
        grep -q 'ANTHROPIC_AUTH_TOKEN' "$CONF/settings.json" 2>/dev/null &&
        grep -q 'ANTHROPIC_BASE_URL' "$CONF/settings.json" 2>/dev/null
}

seed_notes() {
    md="$CONF/CLAUDE.md"
    # Files generated by older builds are replaced with the current notes.
    if [ -f "$md" ] && grep -q '调用前先' "$md" 2>/dev/null; then
        rm -f "$md"
    fi
    if [ -f "$md" ] && grep -q '^## Claude Code Android capabilities (English)' "$md" 2>/dev/null; then
        rm -f "$md"
    fi
    [ -s "$md" ] && return
    cat > "$md" <<'EOF'
# CLAUDE.md — Android Standalone Claude Code

## 1. Runtime & Hard Boundaries
- Host & Userland: Running inside a standalone Android app (not Termux), backed by Android bionic + a bundled glibc loader. Expect non-standard Linux FHS paths; prefer Python/Node/POSIX tools and check `LD_LIBRARY_PATH` when invoking native binaries.
- System Partition Red Line (Hard Rule): Never modify `/system`, `/system_ext`, `/product`, `/vendor`, `/odm`, `/my_product`, or any file inside them.
  - Forbidden: `mount -o rw,remount`, writing/deleting/editing files there, `fastboot flash`, changing persistent system properties.
  - Allowed: read-only inspection (`ls`, `cat`, `grep`, `strings`).
  - Why: Baseline is `erofs` read-only; root does not authorize breaking system partition immutability. Any system behavior change requires user approval first and must use a KernelSU module overlay. When unsure whether a path belongs to a system partition, check `mount | grep` first.

---

## 2. Device Control & Root Priority
Choose the lowest-friction, safest interface for the task:
1. `mcp__cc_android__*`: Prefer for simple, single Android actions when available in tool declarations.
2. `cc-api '/path?query'`: Use for multi-step flows, loops, shell pipelines, debugging, or endpoints without an MCP tool. `cc-api` injects auth tokens automatically and returns JSON.
   - Always URL-encode query values (especially Chinese, spaces, or symbols, e.g., via `python3 -c 'import urllib.parse...'`).
   - Run `cc-api '/help'` if endpoint parameters are unclear.
   - Key routes: `/device`, `/apps?filter=`, `/open?target=URL|PACKAGE`, `/clipboard`, `/clipboard?set=TEXT`, `/share?text=`, `/notify?title=&text=`, `/toast?text=`, `/vibrate?ms=200`, `/volume?stream=music&level=0-100`, `/location`, `/record?seconds=10&file=`, `/camera?file=`, `/contacts?q=`, `/sms?to=&text=`, `/call?number=`, `/screen`, `/tap?text=...` or `/tap?x=&y=`, `/swipe?x1=&y1=&x2=&y2=&ms=`, `/screenshot?file=`.
3. `su -c`: Use only when reading/writing protected root paths or running root-only commands—never as a substitute for `mcp__cc_android__*` or `cc-api`.
   - Quote commands containing spaces, `|`, `>`, or `$` (e.g., `su -c 'dumpsys battery | grep -E "level|status"'`).
   - Root shells may have a narrowed `PATH`; use full paths or explicit `export PATH` for custom tools/scripts. If `su` is missing or denied, inspect `which su` and common paths (`/system/bin/su`, `/system/xbin/su`, `/sbin/su`) instead of looping retries.

---

## 3. Permissions, Privacy & Output Paths
- Accessibility UI (`/screen`, `/tap`, `/swipe`, `/screenshot`): Requires Claude Code's Accessibility Service enabled in Android settings. If empty nodes or permission errors occur, stop retrying and instruct the user in Chinese to enable it in system accessibility settings. Prefer `/tap?text=...`; when using `/tap?x=&y=`, inspect `/screen` bounds first and allow brief UI settling time.
- High-Risk & Sensitive Actions: `/sms` and `/call` prompt for in-app confirmation—state target and message/number before calling, then remind the user to confirm on screen. Read `/clipboard`, `/contacts`, `/location` or call `/record`, `/screenshot` only when the user asks.
- Artifacts: Save screenshots, recordings, and exports under `/storage/emulated/0/CC/output/` (`mkdir -p` first) by default and report the full path.

---

## 4. Coding & Execution Discipline
Bias toward caution and simplicity over cleverness on non-trivial tasks:
- Think Before Coding: State assumptions explicitly; surface multiple interpretations or simpler alternatives instead of guessing silently; ask when requirements are ambiguous.
- Simplicity First: Write the minimum code that solves the task. Avoid speculative features, premature abstractions, unrequested config knobs, and impossible-case error handling.
- Surgical Changes: Touch only lines needed for the request. Keep existing style, do not refactor unrelated code, and clean up only symbols orphaned by your own edits.
- Goal-Driven Execution: Define verifiable checks before editing, outline a brief `step -> verify` plan for multi-step work, and fix root causes rather than weakening tests or adding hacks.

---

## 5. Communication & Context Hygiene
- Language & Mobile Layout: Reply in concise Simplified Chinese. Lead with the answer/result, keep code lines short (~60-80 chars) to avoid horizontal scrolling on mobile, and bold key paths, statuses, and values.
- Context Hygiene: Keep instructions focused; use `/compact` or `/clear` before context grows bloated or when switching unrelated tasks instead of pushing through noisy context.
EOF
    if [ ! -s "$md" ]; then
        echo "⚠️ 无法写入 $md"
        echo "    请检查存储空间或 App 的存储权限，然后重新打开 App。"
    fi
}

start_claude() {
    if [ ! -x "$PREFIX/bin/cc-claude" ]; then
        echo "❌ 启动失败：找不到 Claude Code 程序。"
        echo "   请卸载后重新安装 App，或重新下载安装包覆盖安装。"
        return 1
    fi
    seed_notes
    export CLAUDE_CONFIG_DIR="$CONF"
    export ANTHROPIC_BASE_URL ANTHROPIC_AUTH_TOKEN ANTHROPIC_MODEL
    export DISABLE_AUTOUPDATER=1
    export DISABLE_TELEMETRY=1
    export DISABLE_ERROR_REPORTING=1
    export CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1
    if [ ! -e "$HOME/.claude" ]; then
        ln -s "$CONF" "$HOME/.claude" 2>/dev/null
    fi
    cd "$CC_HOME/workspace" 2>/dev/null || cd "$HOME"
    echo "启动 Claude Code…（输入 /exit 退出）"
    MODE=$(cat "$CC_HOME/.claude/.cc-permission-mode" 2>/dev/null | tr -d ' \r\n')
    if [ "$MODE" = "bypass" ]; then
        echo "⚠️ 权限模式：bypass（跳过所有确认）"
        exec "$PREFIX/bin/cc-claude" --permission-mode bypassPermissions "$@"
    fi
    exec "$PREFIX/bin/cc-claude" "$@"
}

if configured; then
    start_claude "$@"
fi

if [ -f "$CONF/settings.json" ] && ! configured; then
    echo
    echo "⚠️  检测到配置文件不完整或已损坏（缺少接口地址或密钥），请重新配置。"
fi

while :; do
    echo
    echo "=========================================="
    echo "     Claude Code · 初次使用"
    echo "=========================================="
    echo "这个 App 让你在手机上直接使用 Claude Code。"
    echo "首次使用只需配置一次 API，之后打开 App 就会直接进入。"
    echo
    echo "请选择："
    echo "  1) 开始配置（推荐，直接按回车即可）"
    echo "  2) 进入命令行（高级用户，输入 exit 返回这里）"
    echo "  3) 退出"
    printf '选择 [1]: '
    read -r choice
    case "${choice:-1}" in
        1) ask_settings && start_claude "$@" ;;
        2) echo "输入 exit 可返回本菜单"; "$PREFIX/bin/bash" -l ;;
        3) exit 0 ;;
        *) echo "❌ 请输入 1、2 或 3（直接回车 = 1）" ;;
    esac
done
