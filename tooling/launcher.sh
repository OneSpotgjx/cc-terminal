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
    while [ "$i" -lt 60 ]; do
        storage_ok && return 0
        [ "$i" = 5 ] && echo "等待你在系统弹窗中允许“文件和媒体”权限…"
        sleep 1
        i=$((i + 1))
    done
    return 1
}

if ! storage_ok; then
    echo "CC Terminal 需要“文件和媒体”权限，用来保存配置和工作区。"
    echo "请在系统弹窗中允许；没有弹窗时可到 系统设置 → 应用 → CC Terminal → 权限 打开。"
    if ! request_storage; then
        echo
        echo "未获得共享存储权限，回退到应用私有目录。"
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
if [ ! -f "$CFG" ] && [ -f "$CC_HOME/mcp.txt" ]; then
    {
        echo '# 从 mcp.txt 迁移'
        echo '权限: normal'
        echo
        echo '[mcp]'
        cat "$CC_HOME/mcp.txt"
    } > "$CFG"
fi
if [ ! -f "$CFG" ]; then
    cat > "$CFG" <<'EOF'
# Claude Code 配置（每次启动读取，改完重启 App 生效）
# URL / API key / 模型留空时，会自动从 .claude 里已有的配置回填

# 1) 中转地址（Anthropic 兼容，https:// 开头）
URL:

# 2) API key
API key:

# 3) 模型名称，最多 4 个，每行一个
模型名称:

# 4) 权限：normal = 普通（有审批）；bypass = 跳过所有确认（危险）
权限: normal

[mcp]
# 外部 MCP 服务器（可选）
# 写法一（单行）：名称 | 地址 | token(可选)
# 写法二（多行）：名称一行、地址一行、token 可选第三行
#   多个服务器之间用空行隔开；有的 3 行、有的 2 行都可以
EOF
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
    echo "        CC Terminal · Claude Code"
    echo "=========================================="
    echo "请填写 Anthropic 兼容中转服务的配置。"
    echo "注意：配置保存在 $CONF/settings.json，"
    echo "共享存储上的文件可能被其他应用读取。"
    echo

    printf 'Base URL (https://...): '
    read -r URL
    case "$URL" in
        https://*) ;;
        *) echo "必须以 https:// 开头"; return 1 ;;
    esac
    valid_json_text "$URL" || { echo "URL 含有非法字符"; return 1; }

    printf 'API Token: '
    stty -echo 2>/dev/null
    read -r TOKEN
    stty echo 2>/dev/null
    echo
    [ -n "$TOKEN" ] || { echo "Token 不能为空"; return 1; }
    valid_json_text "$TOKEN" || { echo "Token 含有非法字符"; return 1; }

    printf '模型名 (例如 claude-sonnet-4-5): '
    read -r MODEL
    [ -n "$MODEL" ] || { echo "模型名不能为空"; return 1; }
    valid_json_text "$MODEL" || { echo "模型名含有非法字符"; return 1; }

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
    mv "$CONF/settings.json.tmp" "$CONF/settings.json"
    chmod 600 "$CONF/settings.json" 2>/dev/null
    echo "已保存：$CONF/settings.json"
    return 0
}

configured() {
    [ -f "$CONF/settings.json" ] &&
        grep -q 'ANTHROPIC_AUTH_TOKEN' "$CONF/settings.json" 2>/dev/null &&
        grep -q 'ANTHROPIC_BASE_URL' "$CONF/settings.json" 2>/dev/null
}

seed_notes() {
    if [ -f "$CONF/CLAUDE.md" ] && grep -q '调用前先' "$CONF/CLAUDE.md" 2>/dev/null; then
        rm -f "$CONF/CLAUDE.md"
    fi
    if [ -f "$CONF/CLAUDE.md" ] && grep -q 'CC Terminal' "$CONF/CLAUDE.md" 2>/dev/null; then
        sed -i 's/CC Terminal/Claude Code/g' "$CONF/CLAUDE.md" 2>/dev/null
    fi
    [ -f "$CONF/CLAUDE.md" ] && grep -q 'cc-api' "$CONF/CLAUDE.md" 2>/dev/null && return
    cat >> "$CONF/CLAUDE.md" <<'EOF'

## Claude Code Android capabilities (English)
You are Claude Code, running inside a standalone Android app (Claude Code), not
the Termux app. If asked what you are, say you are Claude Code and that you are
running in this Android app. The userland is Android bionic plus a bundled glibc
loader.

**Android actions: two equivalent interfaces are available. Use the
`mcp__cc_android__*` MCP tools for simple, single Android operations when they
are listed; use the `cc-api` shell command for multi-step work, loops,
pipelines, manual inspection, or when no MCP tool covers the action. Pick
whichever fits the task — do not force one.**

Call `cc-api '/path?query'` to use Android capabilities. The script injects the
API token automatically and returns JSON. URL-encode query values.
- `/device` - model, Android version, battery, storage, screen
- `/open?target=URL|PACKAGE` - open a URL or launch an app
- `/notify?title=&text=` - post a notification
- `/clipboard` (read); `/clipboard?set=TEXT` (write)
- `/share?text=` - system share sheet
- `/apps?filter=` - installed apps
- `/volume?stream=music&level=0-100`; `/vibrate?ms=200`; `/toast?text=`
- `/location` - GPS fix
- `/record?seconds=10&file=` - microphone recording
- `/camera?file=` - system camera photo (the user presses the shutter)
- `/contacts?q=` - search contacts
- `/sms?to=&text=` - send SMS (the app asks the user to confirm)
- `/call?number=` - place a call (the app asks the user to confirm)
- `/screen` - accessibility node tree as text
- `/tap?text=...` or `/tap?x=&y=`; `/swipe?x1=&y1=&x2=&y2=&ms=`
- `/screenshot?file=` - save a PNG (Android 11+, accessibility enabled)
- `/help` - full endpoint list

Screen/tap/swipe/screenshot require the user to enable this app's
accessibility service in Android settings. SMS and calls always require an
in-app confirmation.

The same capabilities are exposed both as `mcp__cc_android__*` MCP tools and as
`cc-api` endpoints. Choose the interface that fits the task.

Unified config: `/storage/emulated/0/CC/claude配置.txt` is re-read on every launch.
It holds `URL:`, `API key:`, up to four model names under `模型名称:`, the
permission mode (`权限: normal|bypass`) and the `[mcp]` server list. Filling URL
and API key there writes Claude Code's settings automatically.
EOF
}

start_claude() {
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
    MODE=$(tr -d ' \r\n' < "$CC_HOME/.claude/.cc-permission-mode" 2>/dev/null)
    if [ "$MODE" = "bypass" ]; then
        echo "⚠️ 权限模式：bypass（跳过所有确认）"
        exec "$PREFIX/bin/cc-claude" --permission-mode bypassPermissions "$@"
    fi
    exec "$PREFIX/bin/cc-claude" "$@"
}

if configured; then
    start_claude "$@"
fi

while :; do
    echo
    echo "1) 配置 API（Base URL / Token / 模型）"
    echo "2) 进入 shell"
    echo "3) 退出"
    printf '选择 [1]: '
    read -r choice
    case "${choice:-1}" in
        1) ask_settings && start_claude "$@" ;;
        2) exec "$PREFIX/bin/bash" -l ;;
        3) exit 0 ;;
        *) echo "请输入 1-3" ;;
    esac
done
