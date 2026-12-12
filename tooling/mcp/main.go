// cc-mcp is a stdio MCP server that exposes the CC Terminal loopback bridge as
// native MCP tools. It is statically linked and bundled into the bootstrap.
package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

const (
	apiBase   = "http://127.0.0.1:28765"
	tokenFile = "/data/data/com.zzh.cc/files/cc-api.token"
	version   = "1.0.0"
)

type request struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Method  string          `json:"method"`
	Params  json.RawMessage `json:"params"`
}

type tool struct {
	Name        string                 `json:"name"`
	Description string                 `json:"description"`
	InputSchema map[string]interface{} `json:"inputSchema"`
}

type callParams struct {
	Name      string                 `json:"name"`
	Arguments map[string]interface{} `json:"arguments"`
}

var tools = []tool{
	toolDef("device_info", "Android device information: model, Android version, battery, charging, storage, screen.", nil),
	toolDef("open", "Open a URL or launch an installed app by package name.", map[string]interface{}{"target": strProp("URL or package name")}, "target"),
	toolDef("notify", "Post an Android notification.", map[string]interface{}{"title": strProp("Notification title"), "text": strProp("Notification body")}, "text"),
	toolDef("clipboard_get", "Read the current clipboard text.", nil),
	toolDef("clipboard_set", "Replace the clipboard text.", map[string]interface{}{"text": strProp("Text to copy")}, "text"),
	toolDef("toast", "Show a short Android toast.", map[string]interface{}{"text": strProp("Toast text")}, "text"),
	toolDef("share", "Open the system share sheet with text.", map[string]interface{}{"text": strProp("Text to share")}, "text"),
	toolDef("list_apps", "List installed apps, optionally filtered by label or package.", map[string]interface{}{"filter": strProp("Optional filter")}),
	toolDef("set_volume", "Get or set a volume stream. stream: music/ring/alarm/notification/system/call.", map[string]interface{}{"stream": strProp("Stream name"), "level": intProp("0-100; omit to read")}),
	toolDef("vibrate", "Vibrate the phone for N milliseconds.", map[string]interface{}{"ms": intProp("Duration in ms (1-5000)")}),
	toolDef("get_location", "Get the current latitude/longitude fix.", nil),
	toolDef("record_audio", "Record microphone audio to an .m4a file under CC/recordings.", map[string]interface{}{"seconds": intProp("1-60 seconds"), "file": strProp("Optional file name")}),
	toolDef("take_photo", "Open the system camera to take a photo; the user presses the shutter.", map[string]interface{}{"file": strProp("Optional file name")}),
	toolDef("search_contacts", "Search contacts by name or number.", map[string]interface{}{"q": strProp("Search text")}),
	toolDef("send_sms", "Send an SMS. The app asks the user to confirm first.", map[string]interface{}{"to": strProp("Phone number"), "text": strProp("Message")}, "to", "text"),
	toolDef("make_call", "Place a phone call. The app asks the user to confirm first.", map[string]interface{}{"number": strProp("Phone number")}, "number"),
	toolDef("read_screen", "Read the current screen's accessibility node tree as text.", nil),
	toolDef("tap", "Tap a UI element by text/content description, or at x/y coordinates.", map[string]interface{}{"text": strProp("Text to find"), "x": intProp("X coordinate"), "y": intProp("Y coordinate")}),
	toolDef("swipe", "Swipe from (x1,y1) to (x2,y2) over duration milliseconds.", map[string]interface{}{"x1": intProp("Start X"), "y1": intProp("Start Y"), "x2": intProp("End X"), "y2": intProp("End Y"), "ms": intProp("Duration ms")}, "x1", "y1", "x2", "y2"),
	toolDef("screenshot", "Capture the screen to a PNG file under CC/screenshots (Android 11+; accessibility service must be enabled).", map[string]interface{}{"file": strProp("Optional file name")}),
	toolDef("type_text", "Set text in the focused editable field (use after tapping an input).", map[string]interface{}{"text": strProp("Text to type")}, "text"),
	toolDef("long_press", "Long-press a UI element by text, or at x/y.", map[string]interface{}{"text": strProp("Text to find"), "x": intProp("X coordinate"), "y": intProp("Y coordinate")}),
	toolDef("back", "Perform the global Back action.", nil),
	toolDef("home", "Go to the home screen.", nil),
	toolDef("recents", "Open the recent-tasks screen.", nil),
	toolDef("scroll", "Scroll the focused or first scrollable view.", map[string]interface{}{"direction": strProp("down or up"), "text": strProp("Optional anchor text")}),
	toolDef("speak", "Speak text with the system text-to-speech engine.", map[string]interface{}{"text": strProp("Text to speak"), "lang": strProp("zh or en")}, "text"),
	toolDef("flashlight", "Turn the camera flashlight on or off.", map[string]interface{}{"state": strProp("on or off")}),
	toolDef("foreground_app", "Package name of the app currently in the foreground.", nil),
	toolDef("list_notifications", "List active notifications.", map[string]interface{}{"limit": intProp("1-100")}),
	toolDef("app_info", "Installed app label, version and timestamps.", map[string]interface{}{"package": strProp("Package name")}, "package"),
	toolDef("force_stop", "Kill an app's background processes.", map[string]interface{}{"package": strProp("Package name")}, "package"),
	toolDef("set_brightness", "Set screen brightness 0-100 (needs the modify-system-settings grant).", map[string]interface{}{"level": intProp("0-100")}, "level"),
	toolDef("record_video", "Record a video with the system camera app.", map[string]interface{}{"file": strProp("Optional file name")}),
	toolDef("send_intent", "Start an activity by action/data/package.", map[string]interface{}{"action": strProp("Intent action"), "data": strProp("Data URI"), "package": strProp("Package"), "type": strProp("MIME type")}),
	toolDef("add_calendar_event", "Open the calendar editor with a new event.", map[string]interface{}{"title": strProp("Event title"), "begin": intProp("Start epoch ms"), "end": intProp("End epoch ms")}, "title"),
	toolDef("set_alarm", "Create an alarm in the clock app.", map[string]interface{}{"hour": intProp("0-23"), "minute": intProp("0-59"), "message": strProp("Optional label")}, "hour", "minute"),
	toolDef("read_sensor", "Read one sensor sample: accelerometer, light, proximity or gyroscope.", map[string]interface{}{"type": strProp("Sensor name")}),
	toolDef("wait_for_text", "Wait until the given text appears on screen.", map[string]interface{}{"text": strProp("Text to wait for"), "timeout": intProp("Seconds (1-60)")}, "text"),
	toolDef("click_by_id", "Click the first view whose resource id contains the string.", map[string]interface{}{"id": strProp("View resource id substring")}, "id"),
	toolDef("double_tap", "Double-tap at coordinates.", map[string]interface{}{"x": intProp("X"), "y": intProp("Y")}, "x", "y"),
	toolDef("drag", "Drag from one point to another.", map[string]interface{}{"x1": intProp("Start X"), "y1": intProp("Start Y"), "x2": intProp("End X"), "y2": intProp("End Y"), "ms": intProp("Duration ms")}, "x1", "y1", "x2", "y2"),
	toolDef("pinch", "Pinch to zoom in or out at a point.", map[string]interface{}{"x": intProp("Center X"), "y": intProp("Center Y"), "direction": strProp("in or out")}, "x", "y"),
	toolDef("scroll_until", "Scroll until the text appears.", map[string]interface{}{"text": strProp("Text to find"), "attempts": intProp("Max scrolls")}, "text"),
	toolDef("open_notifications", "Open the notification shade.", nil),
	toolDef("open_quick_settings", "Open the quick settings panel.", nil),
	toolDef("open_settings", "Open a system settings panel.", map[string]interface{}{"panel": strProp("wifi/bluetooth/location/notifications/app/settings"), "package": strProp("Package for panel=app")}),
	toolDef("list_dir", "List a directory.", map[string]interface{}{"path": strProp("Directory path")}),
	toolDef("read_file", "Read a UTF-8 text file up to 256 KiB.", map[string]interface{}{"path": strProp("File path")}, "path"),
	toolDef("write_file", "Write a UTF-8 text file.", map[string]interface{}{"path": strProp("File path"), "text": strProp("Content")}, "path", "text"),
	toolDef("share_file", "Share a file through the system share sheet.", map[string]interface{}{"path": strProp("File path")}, "path"),
	toolDef("play_audio", "Play an audio file.", map[string]interface{}{"path": strProp("Audio file path")}, "path"),
	toolDef("stop_audio", "Stop playback.", nil),
	toolDef("listen", "Open speech recognition and return after the user speaks.", nil),
	toolDef("geocode", "Convert an address to coordinates.", map[string]interface{}{"address": strProp("Address text")}, "address"),
	toolDef("reverse_geocode", "Convert coordinates to an address.", map[string]interface{}{"lat": numProp("Latitude"), "lon": numProp("Longitude")}, "lat", "lon"),
	toolDef("network_info", "Active network transports, IP addresses and DNS.", nil),
	toolDef("sensor_list", "List all sensors.", nil),
	toolDef("ringer_mode", "Get or set the ringer mode.", map[string]interface{}{"mode": strProp("silent/vibrate/normal; omit to read")}),
	toolDef("app_icon", "Save an app icon PNG under CC/icons.", map[string]interface{}{"package": strProp("Package name")}, "package"),
	toolDef("cancel_notification", "Cancel one notification by key.", map[string]interface{}{"key": strProp("Notification key")}, "key"),
	toolDef("cancel_all_notifications", "Cancel all notifications.", nil),
	toolDef("list_sms", "List recent SMS messages.", map[string]interface{}{"limit": intProp("Max 200")}),
	toolDef("list_call_log", "List recent calls.", map[string]interface{}{"limit": intProp("Max 200")}),
	toolDef("list_calendar_events", "List calendar events.", map[string]interface{}{"limit": intProp("Max 200")}),
	toolDef("install_apk", "Open the package installer for an APK.", map[string]interface{}{"path": strProp("APK path")}, "path"),
	toolDef("uninstall_app", "Open the uninstall dialog for an app.", map[string]interface{}{"package": strProp("Package name")}, "package"),
	toolDef("screen_record", "Record the screen to an MP4 (asks for capture permission).", map[string]interface{}{"seconds": intProp("1-120"), "file": strProp("Optional file name")}),
	toolDef("save_screenshot", "Save a screenshot PNG.", map[string]interface{}{"file": strProp("Optional file name")}),
}

type simpleTool struct {
	path   string
	params map[string]string
}

var simpleTools = map[string]simpleTool{
	"wait_for_text":            {"/wait", map[string]string{"timeout": "timeout", "text": "text"}},
	"click_by_id":              {"/click-id", map[string]string{"id": "id"}},
	"double_tap":               {"/doubletap", map[string]string{"x": "x", "y": "y"}},
	"drag":                     {"/drag", map[string]string{"x1": "x1", "y1": "y1", "x2": "x2", "y2": "y2", "ms": "ms"}},
	"pinch":                    {"/pinch", map[string]string{"x": "x", "y": "y", "direction": "dir"}},
	"scroll_until":             {"/scroll-until", map[string]string{"text": "text", "attempts": "attempts"}},
	"open_notifications":       {"/open-notifications", map[string]string{}},
	"open_quick_settings":      {"/open-quick-settings", map[string]string{}},
	"open_settings":            {"/open-settings", map[string]string{"panel": "panel", "package": "package"}},
	"list_dir":                 {"/ls", map[string]string{"path": "path"}},
	"read_file":                {"/read-file", map[string]string{"path": "path"}},
	"write_file":               {"/write-file", map[string]string{"path": "path", "text": "text"}},
	"share_file":               {"/share-file", map[string]string{"path": "path"}},
	"play_audio":               {"/play-audio", map[string]string{"path": "path"}},
	"stop_audio":               {"/stop-audio", map[string]string{}},
	"listen":                   {"/listen", map[string]string{}},
	"geocode":                  {"/geocode", map[string]string{"address": "address"}},
	"reverse_geocode":          {"/reverse-geocode", map[string]string{"lat": "lat", "lon": "lon"}},
	"network_info":             {"/network", map[string]string{}},
	"sensor_list":              {"/sensor-list", map[string]string{}},
	"ringer_mode":              {"/ringer", map[string]string{"mode": "mode"}},
	"app_icon":                 {"/app-icon", map[string]string{"package": "package"}},
	"cancel_notification":      {"/cancel-notification", map[string]string{"key": "key"}},
	"cancel_all_notifications": {"/cancel-all", map[string]string{}},
	"list_sms":                 {"/sms-list", map[string]string{"limit": "limit"}},
	"list_call_log":            {"/call-log", map[string]string{"limit": "limit"}},
	"list_calendar_events":     {"/calendar-events", map[string]string{"limit": "limit"}},
	"install_apk":              {"/install", map[string]string{"path": "path"}},
	"uninstall_app":            {"/uninstall", map[string]string{"package": "package"}},
	"screen_record":            {"/screen-record", map[string]string{"seconds": "seconds", "file": "file"}},
	"save_screenshot":          {"/save-screenshot", map[string]string{"file": "file"}},
}

func strProp(desc string) map[string]interface{} {
	return map[string]interface{}{"type": "string", "description": desc}
}

func numProp(desc string) map[string]interface{} {
	return map[string]interface{}{"type": "number", "description": desc}
}

func intProp(desc string) map[string]interface{} {
	return map[string]interface{}{"type": "integer", "description": desc}
}

func toolDef(name, desc string, props map[string]interface{}, required ...string) tool {
	if props == nil {
		props = map[string]interface{}{}
	}
	schema := map[string]interface{}{"type": "object", "properties": props}
	if len(required) > 0 {
		schema["required"] = required
	}
	return tool{Name: name, Description: desc, InputSchema: schema}
}

func main() {
	reader := bufio.NewReader(os.Stdin)
	writer := bufio.NewWriter(os.Stdout)
	defer writer.Flush()

	for {
		line, err := reader.ReadString('\n')
		if err != nil {
			if err == io.EOF && strings.TrimSpace(line) == "" {
				return
			}
			if err != io.EOF {
				return
			}
		}
		line = strings.TrimSpace(line)
		if line == "" {
			if err == io.EOF {
				return
			}
			continue
		}
		var req request
		if json.Unmarshal([]byte(line), &req) != nil {
			continue
		}
		respond := func(result interface{}, rpcErr map[string]interface{}) {
			msg := map[string]interface{}{"jsonrpc": "2.0", "id": req.ID}
			if rpcErr != nil {
				msg["error"] = rpcErr
			} else {
				msg["result"] = result
			}
			encoded, _ := json.Marshal(msg)
			writer.Write(encoded)
			writer.WriteByte('\n')
			writer.Flush()
		}

		switch req.Method {
		case "initialize":
			respond(map[string]interface{}{
				"protocolVersion": "2024-11-05",
				"capabilities":    map[string]interface{}{"tools": map[string]interface{}{}},
				"serverInfo":      map[string]interface{}{"name": "cc-android", "version": version},
			}, nil)
		case "notifications/initialized", "notifications/cancelled":
			// notification: no response
		case "ping":
			respond(map[string]interface{}{}, nil)
		case "tools/list":
			respond(map[string]interface{}{"tools": tools}, nil)
		case "tools/call":
			var params callParams
			if json.Unmarshal(req.Params, &params) != nil {
				respond(nil, rpcError(-32602, "invalid params"))
				continue
			}
			text, isError := runTool(params.Name, params.Arguments)
			result := map[string]interface{}{
				"content": []map[string]interface{}{{"type": "text", "text": text}},
				"isError": isError,
			}
			respond(result, nil)
		default:
			respond(nil, rpcError(-32601, "method not found: "+req.Method))
		}
		if err == io.EOF {
			return
		}
	}
}

func rpcError(code int, message string) map[string]interface{} {
	return map[string]interface{}{"code": code, "message": message}
}

func argText(args map[string]interface{}, key string) string {
	if args == nil {
		return ""
	}
	switch value := args[key].(type) {
	case string:
		return value
	case float64:
		return strconv.FormatFloat(value, 'f', -1, 64)
	case bool:
		return strconv.FormatBool(value)
	case int:
		return strconv.Itoa(value)
	}
	return ""
}

func argString(args map[string]interface{}, key string) string {
	if args == nil {
		return ""
	}
	if value, ok := args[key]; ok {
		switch typed := value.(type) {
		case string:
			return typed
		case float64:
			return fmt.Sprintf("%.0f", typed)
		case bool:
			return fmt.Sprintf("%t", typed)
		}
	}
	return ""
}

func argInt(args map[string]interface{}, key string) (int, bool) {
	if args == nil {
		return 0, false
	}
	switch typed := args[key].(type) {
	case float64:
		return int(typed), true
	case int:
		return typed, true
	}
	return 0, false
}

func runTool(name string, args map[string]interface{}) (string, bool) {
	q := url.Values{}
	if spec, ok := simpleTools[name]; ok {
		for arg, key := range spec.params {
			if value := argText(args, arg); value != "" {
				q.Set(key, value)
			}
		}
		return call(spec.path, q)
	}
	switch name {
	case "device_info":
		return call("/device", q)
	case "open":
		q.Set("target", argString(args, "target"))
	case "notify":
		q.Set("title", argString(args, "title"))
		q.Set("text", argString(args, "text"))
	case "clipboard_get":
		return call("/clipboard", q)
	case "clipboard_set":
		q.Set("set", argString(args, "text"))
	case "toast":
		q.Set("text", argString(args, "text"))
	case "share":
		q.Set("text", argString(args, "text"))
	case "list_apps":
		q.Set("filter", argString(args, "filter"))
	case "set_volume":
		q.Set("stream", argString(args, "stream"))
		if level, ok := argInt(args, "level"); ok {
			q.Set("level", fmt.Sprintf("%d", level))
		}
	case "vibrate":
		if ms, ok := argInt(args, "ms"); ok {
			q.Set("ms", fmt.Sprintf("%d", ms))
		}
	case "get_location":
		return call("/location", q)
	case "record_audio":
		if seconds, ok := argInt(args, "seconds"); ok {
			q.Set("seconds", fmt.Sprintf("%d", seconds))
		}
		q.Set("file", argString(args, "file"))
	case "take_photo":
		q.Set("file", argString(args, "file"))
	case "search_contacts":
		q.Set("q", argString(args, "q"))
	case "send_sms":
		q.Set("to", argString(args, "to"))
		q.Set("text", argString(args, "text"))
	case "make_call":
		q.Set("number", argString(args, "number"))
	case "read_screen":
		return call("/screen", q)
	case "tap":
		q.Set("text", argString(args, "text"))
		if x, ok := argInt(args, "x"); ok {
			q.Set("x", fmt.Sprintf("%d", x))
		}
		if y, ok := argInt(args, "y"); ok {
			q.Set("y", fmt.Sprintf("%d", y))
		}
	case "swipe":
		for _, key := range []string{"x1", "y1", "x2", "y2", "ms"} {
			if v, ok := argInt(args, key); ok {
				q.Set(key, fmt.Sprintf("%d", v))
			}
		}
	case "screenshot":
		q.Set("file", argString(args, "file"))
	case "type_text":
		q.Set("text", argString(args, "text"))
	case "long_press":
		q.Set("text", argString(args, "text"))
		if x, ok := argInt(args, "x"); ok {
			q.Set("x", fmt.Sprintf("%d", x))
		}
		if y, ok := argInt(args, "y"); ok {
			q.Set("y", fmt.Sprintf("%d", y))
		}
	case "back", "home", "recents":
		// no arguments
	case "scroll":
		q.Set("dir", argString(args, "direction"))
		q.Set("text", argString(args, "text"))
	case "speak":
		q.Set("text", argString(args, "text"))
		q.Set("lang", argString(args, "lang"))
	case "flashlight":
		q.Set("state", argString(args, "state"))
	case "foreground_app":
		return call("/foreground", q)
	case "list_notifications":
		if limit, ok := argInt(args, "limit"); ok {
			q.Set("limit", fmt.Sprintf("%d", limit))
		}
	case "app_info":
		q.Set("package", argString(args, "package"))
	case "force_stop":
		q.Set("package", argString(args, "package"))
	case "set_brightness":
		if level, ok := argInt(args, "level"); ok {
			q.Set("level", fmt.Sprintf("%d", level))
		}
	case "record_video":
		q.Set("file", argString(args, "file"))
	case "send_intent":
		q.Set("action", argString(args, "action"))
		q.Set("data", argString(args, "data"))
		q.Set("package", argString(args, "package"))
		q.Set("type", argString(args, "type"))
	case "add_calendar_event":
		q.Set("title", argString(args, "title"))
		if begin, ok := argInt(args, "begin"); ok {
			q.Set("begin", fmt.Sprintf("%d", begin))
		}
		if end, ok := argInt(args, "end"); ok {
			q.Set("end", fmt.Sprintf("%d", end))
		}
	case "set_alarm":
		if hour, ok := argInt(args, "hour"); ok {
			q.Set("hour", fmt.Sprintf("%d", hour))
		}
		if minute, ok := argInt(args, "minute"); ok {
			q.Set("minute", fmt.Sprintf("%d", minute))
		}
		q.Set("message", argString(args, "message"))
	case "read_sensor":
		q.Set("type", argString(args, "type"))
	default:
		return "unknown tool: " + name, true
	}
	path := "/" + strings.ReplaceAll(name, "_", "-")
	switch name {
	case "device_info", "clipboard_get", "clipboard_set", "toast", "share", "list_apps", "set_volume", "vibrate", "notify":
		path = "/" + map[string]string{
			"device_info": "/device", "clipboard_get": "/clipboard", "clipboard_set": "/clipboard",
			"toast": "/toast", "share": "/share", "list_apps": "/apps",
			"set_volume": "/volume", "vibrate": "/vibrate", "notify": "/notify",
		}[name]
	case "open":
		path = "/open"
	case "get_location":
		path = "/location"
	case "record_audio":
		path = "/record"
	case "take_photo":
		path = "/camera"
	case "search_contacts":
		path = "/contacts"
	case "send_sms":
		path = "/sms"
	case "make_call":
		path = "/call"
	case "read_screen":
		path = "/screen"
	case "tap":
		path = "/tap"
	case "swipe":
		path = "/swipe"
	case "screenshot":
		path = "/screenshot"
	case "type_text":
		path = "/type"
	case "long_press":
		path = "/longpress"
	case "back":
		path = "/back"
	case "home":
		path = "/home"
	case "recents":
		path = "/recents"
	case "scroll":
		path = "/scroll"
	case "speak":
		path = "/speak"
	case "flashlight":
		path = "/flashlight"
	case "foreground_app":
		path = "/foreground"
	case "list_notifications":
		path = "/notifications"
	case "app_info":
		path = "/app-info"
	case "force_stop":
		path = "/force-stop"
	case "set_brightness":
		path = "/brightness"
	case "record_video":
		path = "/video"
	case "send_intent":
		path = "/intent"
	case "add_calendar_event":
		path = "/calendar"
	case "set_alarm":
		path = "/alarm"
	case "read_sensor":
		path = "/sensor"
	}
	return call(path, q)
}

func call(path string, q url.Values) (string, bool) {
	token, err := os.ReadFile(tokenFile)
	if err != nil {
		return "cc-api token unavailable; is the app running? " + err.Error(), true
	}
	requestURL := apiBase + path
	if encoded := q.Encode(); encoded != "" {
		requestURL += "?" + encoded
	}
	req, err := http.NewRequest(http.MethodGet, requestURL, nil)
	if err != nil {
		return err.Error(), true
	}
	req.Header.Set("X-CC-Token", strings.TrimSpace(string(token)))
	client := &http.Client{Timeout: 240 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return "bridge request failed: " + err.Error(), true
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	text := string(body)
	return text, resp.StatusCode != http.StatusOK
}
