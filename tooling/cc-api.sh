#!/system/bin/sh
# Thin client for the app's loopback Android capability bridge.
SELF=$(cd "$(dirname "$0")" && pwd)
PREFIX=$(dirname "$SELF")
TOKEN_FILE="$PREFIX/../cc-api.token"
if [ "$#" -eq 0 ]; then
  echo "usage: cc-api '/path?query'"
  echo "endpoints: /ping /device /open /notify /clipboard /toast /share /apps /volume /vibrate"
  echo "           /location /record /camera /contacts /sms /call /screen /tap /swipe /screenshot"
  echo "           /type /longpress /back /home /recents /scroll"
  echo "           /speak /flashlight /foreground /notifications /app-info /force-stop"
  echo "           /brightness /video /intent /calendar /alarm /sensor"
  echo "           /wait /click-id /doubletap /drag /pinch /scroll-until"
  echo "           /open-notifications /open-quick-settings /open-settings"
  echo "           /ls /read-file /write-file /share-file /play-audio /stop-audio /listen"
  echo "           /geocode /reverse-geocode /network /sensor-list /ringer /app-icon"
  echo "           /cancel-notification /cancel-all /sms-list /call-log /calendar-events"
  echo "           /install /uninstall /screen-record /save-screenshot"
  echo "           /claude-sync /help"
  exit 1
fi
TOKEN=$(cat "$TOKEN_FILE" 2>/dev/null)
[ -n "$TOKEN" ] || { echo "cc-api: token missing; launch the app first" >&2; exit 1; }
exec "$PREFIX/bin/curl" -sS -m 240 -H "X-CC-Token: $TOKEN" "http://127.0.0.1:28765$*"
