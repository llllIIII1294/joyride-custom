package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Handler
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Shared Android phone-control tool schema and execution bridge for all real-time
 * audio-visual models (Gemini Live, Qwen-Omni-Realtime, OpenAI GPT-Live).
 */
internal class PhoneToolBridge(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
    private val screen: Rect,
    private val controls: SkydiveOverlays,
    private val gesture: SkydiveGesture,
    private val main: Handler,
    private val uiSeq: AtomicInteger,
    private val lastUiMs: AtomicLong,
    private val isClosed: () -> Boolean,
    private val onTrace: (String) -> Unit,
    private val onSensitivePause: (String) -> Unit,
) {
    @Volatile var latestTree: ScreenTree? = null
        private set

    suspend fun captureScreenTree(): ScreenTree {
        val tree = runOnMain { ScreenCapture.captureTree(ax, screen.width(), screen.height()) }
        latestTree = tree
        return tree
    }

    suspend fun executeTool(name: String, args: JSONObject): JSONObject {
        if (isClosed()) return JSONObject().put("ok", false).put("error", "session_closed")
        val toolName = name.trim().lowercase()
        return when (toolName) {
            "get_screen" -> {
                val tree = captureScreenTree()
                onTrace("[tool] get_screen -> ${tree.packageName.substringAfterLast('.')} (${tree.elements.size} elems)")
                JSONObject()
                    .put("ok", true)
                    .put("app", tree.packageName)
                    .put("screen_width", tree.screenWidth)
                    .put("screen_height", tree.screenHeight)
                    .put("ui", tree.toPromptText(maxElements = 45))
            }

            "open_app" -> {
                val app = args.optString("app_name", args.optString("app", "")).trim()
                if (app.isEmpty()) return err("missing app_name")
                val beforeSeq = uiSeq.get()
                runOnMain { controls.announce("打开 $app") }
                val ok = runOnMain { launchInstalledApp(app) }
                if (ok) awaitUiQuiet(beforeSeq, minMs = 450L, maxMs = 1200L)
                val tree = captureScreenTree()
                onTrace("[tool] open_app($app) -> ${if (ok) "ok" else "not_found"}")
                resultWithScreen(ok, if (ok) "opened $app" else "app not found: $app", tree)
            }

            "tap" -> {
                val tree = latestTree ?: captureScreenTree()
                val pt = resolvePoint(args, tree) ?: return err("need valid element_id or x/y coordinates")
                if (pt.sensitive) {
                    val msg = "遇到密码或敏感区域，请亲自操作"
                    onTrace("[tool] tap blocked (sensitive)")
                    onSensitivePause(msg)
                    return JSONObject().put("ok", false).put("blocked", true).put("message", msg)
                }
                val longPress = args.optBoolean("long_press", false)
                val beforeSeq = uiSeq.get()
                runOnMain { controls.announce(if (longPress) "长按" else "点击") }
                val ok = sendTouch(
                    method = "click",
                    params = JSONObject()
                        .put("x", pt.x)
                        .put("y", pt.y)
                        .put("mouse_button", if (longPress) "right" else "left"),
                )
                awaitUiQuiet(beforeSeq, minMs = 240L, maxMs = 750L)
                val after = captureScreenTree()
                onTrace("[tool] tap(${pt.label}) -> ${if (ok) "ok" else "cancelled"}")
                resultWithScreen(ok, "tapped ${pt.label}", after)
            }

            "swipe" -> {
                val dir = args.optString("direction", "up").trim().lowercase()
                val w = screen.width()
                val h = screen.height()
                val coords = when (dir) {
                    "down" -> intArrayOf(w / 2, (h * 0.26f).toInt(), w / 2, (h * 0.76f).toInt())
                    "left" -> intArrayOf((w * 0.82f).toInt(), h / 2, (w * 0.18f).toInt(), h / 2)
                    "right" -> intArrayOf((w * 0.18f).toInt(), h / 2, (w * 0.82f).toInt(), h / 2)
                    else -> intArrayOf(w / 2, (h * 0.76f).toInt(), w / 2, (h * 0.24f).toInt())
                }
                val beforeSeq = uiSeq.get()
                runOnMain { controls.announce("滑动 ($dir)") }
                val ok = sendTouch(
                    method = "drag",
                    params = JSONObject()
                        .put("from_x", coords[0].coerceIn(1, w - 2))
                        .put("from_y", coords[1].coerceIn(1, h - 2))
                        .put("to_x", coords[2].coerceIn(1, w - 2))
                        .put("to_y", coords[3].coerceIn(1, h - 2)),
                )
                awaitUiQuiet(beforeSeq, minMs = 260L, maxMs = 700L)
                val after = captureScreenTree()
                onTrace("[tool] swipe($dir) -> ${if (ok) "ok" else "cancelled"}")
                resultWithScreen(ok, "swiped $dir", after)
            }

            "type_text" -> {
                val content = args.optString("text", "")
                if (content.isEmpty()) return err("missing text")
                val submit = args.optBoolean("submit", false)
                val clearFirst = args.optBoolean("clear_first", false)
                val tree = latestTree ?: captureScreenTree()
                if (args.has("element_id") || (args.has("x") && args.has("y"))) {
                    val pt = resolvePoint(args, tree)
                    if (pt != null) {
                        if (pt.sensitive) {
                            val msg = "遇到密码输入框，请手动输入"
                            onTrace("[tool] type_text blocked (sensitive)")
                            onSensitivePause(msg)
                            return JSONObject().put("ok", false).put("blocked", true).put("message", msg)
                        }
                        val beforeFocus = uiSeq.get()
                        sendTouch("click", JSONObject().put("x", pt.x).put("y", pt.y))
                        awaitUiQuiet(beforeFocus, minMs = 220L, maxMs = 520L)
                    }
                }
                val beforeSeq = uiSeq.get()
                runOnMain { controls.announce("输入：${content.take(16)}") }
                val ok = runOnMain {
                    val target = ax.target() ?: return@runOnMain false
                    if (clearFirst) {
                        SkydiveEditor.apply(ax, target, JSONObject().put("key", "ctrl+a"), null)
                        SkydiveEditor.apply(ax, target, JSONObject().put("key", "backspace"), null)
                    }
                    val written = SkydiveEditor.apply(ax, target, JSONObject(), content)
                    if (written && submit) {
                        SkydiveEditor.apply(ax, target, JSONObject().put("key", "enter"), null)
                    }
                    written
                }
                awaitUiQuiet(beforeSeq, minMs = 220L, maxMs = if (submit) 800L else 420L)
                val after = captureScreenTree()
                onTrace("[tool] type_text(${content.take(18)}) -> ${if (ok) "ok" else "editor_missing"}")
                resultWithScreen(ok, if (ok) "typed text" else "no focused text box; tap input field first", after)
            }

            "press_key" -> {
                val key = args.optString("key", "back").trim().lowercase()
                val beforeSeq = uiSeq.get()
                runOnMain {
                    controls.announce(
                        when (key) {
                            "back" -> "返回"
                            "home" -> "回到桌面"
                            "recents" -> "多任务"
                            else -> "按键 $key"
                        }
                    )
                }
                val ok = runOnMain {
                    when (key) {
                        "back", "esc", "escape" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        "home" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        "recents" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                        else -> ax.target()?.let { SkydiveEditor.apply(ax, it, JSONObject().put("key", key), null) } == true
                    }
                }
                awaitUiQuiet(beforeSeq, minMs = 250L, maxMs = 750L)
                val after = captureScreenTree()
                onTrace("[tool] press_key($key) -> ${if (ok) "ok" else "failed"}")
                resultWithScreen(ok, "pressed $key", after)
            }

            "wait_ms" -> {
                val ms = args.optInt("ms", 700).coerceIn(150, 2500).toLong()
                delay(ms)
                val after = captureScreenTree()
                onTrace("[tool] wait_ms($ms)")
                resultWithScreen(true, "waited ${ms}ms", after)
            }

            else -> err("unknown tool: $name")
        }
    }

    private data class ResolvedPoint(val x: Int, val y: Int, val label: String, val sensitive: Boolean = false)

    private fun resolvePoint(args: JSONObject, tree: ScreenTree): ResolvedPoint? {
        if (args.has("element_id") && !args.isNull("element_id")) {
            val id = args.optInt("element_id", -1)
            val node = tree.elementByIndex(id)
            if (node != null) {
                return ResolvedPoint(
                    x = node.centerX.coerceIn(1, screen.width() - 2),
                    y = node.centerY.coerceIn(1, screen.height() - 2),
                    label = "[$id]",
                    sensitive = node.sensitive,
                )
            }
        }
        val nx = if (args.has("x_norm") && !args.isNull("x_norm")) args.optDouble("x_norm", -1.0) else -1.0
        val ny = if (args.has("y_norm") && !args.isNull("y_norm")) args.optDouble("y_norm", -1.0) else -1.0
        if (nx in 0.0..1000.0 && ny in 0.0..1000.0) {
            val px = ((nx / 1000.0) * screen.width()).toInt().coerceIn(1, screen.width() - 2)
            val py = ((ny / 1000.0) * screen.height()).toInt().coerceIn(1, screen.height() - 2)
            return ResolvedPoint(px, py, "norm(${nx.toInt()},${ny.toInt()})")
        }
        if (args.has("x") && args.has("y") && !args.isNull("x") && !args.isNull("y")) {
            val rawX = args.optDouble("x", -1.0)
            val rawY = args.optDouble("y", -1.0)
            if (rawX >= 0 && rawY >= 0) {
                // Treat 0..1 floats as fractions, 0..1000 when explicitly normalized, otherwise pixel coordinates.
                val px = if (rawX <= 1.0 && rawY <= 1.0) (rawX * screen.width()).toInt() else rawX.toInt()
                val py = if (rawX <= 1.0 && rawY <= 1.0) (rawY * screen.height()).toInt() else rawY.toInt()
                return ResolvedPoint(
                    x = px.coerceIn(1, screen.width() - 2),
                    y = py.coerceIn(1, screen.height() - 2),
                    label = "($px,$py)",
                )
            }
        }
        return null
    }

    private fun resultWithScreen(ok: Boolean, status: String, tree: ScreenTree): JSONObject =
        JSONObject()
            .put("ok", ok)
            .put("status", status)
            .put("app", tree.packageName)
            .put("ui", tree.toPromptText(maxElements = 40))

    private fun err(message: String): JSONObject =
        JSONObject().put("ok", false).put("error", message)

    private suspend fun sendTouch(method: String, params: JSONObject): Boolean =
        withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine { cont ->
                main.post {
                    if (isClosed()) {
                        if (cont.isActive) cont.resume(false)
                        return@post
                    }
                    gesture.apply(method, params, screen.width(), screen.height()) { ok ->
                        if (cont.isActive) cont.resume(ok)
                    }
                }
            }
        } ?: false

    private fun launchInstalledApp(query: String): Boolean {
        val pm = owner.packageManager
        pm.getLaunchIntentForPackage(query)?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return runCatching { owner.startActivity(intent); true }.getOrDefault(false)
        }
        val probe = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val installed = runCatching { pm.queryIntentActivities(probe, PackageManager.MATCH_ALL) }
            .getOrNull().orEmpty()
        val needle = query.trim().lowercase()
        val matched = installed.firstOrNull { ri ->
            val title = ri.loadLabel(pm).toString().trim().lowercase()
            val pkg = ri.activityInfo.packageName.lowercase()
            title == needle || pkg == needle
        } ?: installed.firstOrNull { ri ->
            val title = ri.loadLabel(pm).toString().trim().lowercase()
            val pkg = ri.activityInfo.packageName.lowercase()
            title.contains(needle) || (title.length >= 2 && needle.contains(title)) || pkg.contains(needle)
        } ?: return false
        val launch = pm.getLaunchIntentForPackage(matched.activityInfo.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return false
        return runCatching { owner.startActivity(launch); true }.getOrDefault(false)
    }

    private suspend fun awaitUiQuiet(beforeSeq: Int, minMs: Long, maxMs: Long) {
        delay(minMs)
        val until = SystemClock.elapsedRealtime() + (maxMs - minMs).coerceAtLeast(0L)
        while (!isClosed() && SystemClock.elapsedRealtime() < until) {
            if (uiSeq.get() != beforeSeq && SystemClock.elapsedRealtime() - lastUiMs.get() >= 150L) return
            delay(50L)
        }
    }

    private suspend fun <T> runOnMain(work: () -> T): T = suspendCancellableCoroutine { cont ->
        main.post {
            if (!cont.isActive) return@post
            try {
                cont.resume(work())
            } catch (t: Throwable) {
                cont.cancel(t)
            }
        }
    }

    companion object {
        const val LIVE_SYSTEM_PROMPT = """你是运行在用户 Android 手机上的实时音视频控屏助手。
你可以实时看到用户的手机屏幕画面，听到用户说话，并通过工具直接操作手机。
核心工作原则：
1. 回复简短自然（中文口语为主），边操作边用简短的一两句话告知进展，不要长篇大论。
2. 需要点击/输入前，优先调用 get_screen 获取最新控件编号 [0]..[N]，再调用 tap(element_id=...) 或 type_text(...)；若纯图片按钮无编号，可用 x_norm/y_norm (0-1000 归一化坐标) 点击。
3. 打开常见 App 直接调用 open_app(app_name=...)，比翻桌面快得多。
4. 遇到密码框、验证码、支付确认、转账或删除数据时，立刻停止自动操作，口头请用户亲自确认。"""

        private fun coreSchemas(): List<ToolSpec> = listOf(
            ToolSpec(
                name = "get_screen",
                description = "Read the current Android screen app name and numbered interactive UI elements ([0]..[N]) so taps and typing are pixel-accurate.",
                properties = JSONObject(),
                required = emptyList(),
            ),
            ToolSpec(
                name = "open_app",
                description = "Launch an installed Android app directly by display name (e.g. 微信, 设置, 美团, Chrome) or package name.",
                properties = JSONObject().put(
                    "app_name",
                    JSONObject().put("type", "string").put("description", "App name or package name to open")
                ),
                required = listOf("app_name"),
            ),
            ToolSpec(
                name = "tap",
                description = "Tap a UI element by element_id from get_screen (preferred), or by normalized coordinates x_norm/y_norm (0-1000).",
                properties = JSONObject()
                    .put("element_id", JSONObject().put("type", "integer").put("description", "Element index from get_screen"))
                    .put("x_norm", JSONObject().put("type", "number").put("description", "Horizontal position 0-1000 (0=left, 1000=right)"))
                    .put("y_norm", JSONObject().put("type", "number").put("description", "Vertical position 0-1000 (0=top, 1000=bottom)"))
                    .put("long_press", JSONObject().put("type", "boolean").put("description", "Set true for long press")),
                required = emptyList(),
            ),
            ToolSpec(
                name = "swipe",
                description = "Scroll or swipe the screen in a direction: up (scroll down), down (scroll up), left, or right.",
                properties = JSONObject().put(
                    "direction",
                    JSONObject()
                        .put("type", "string")
                        .put("description", "Direction: up, down, left, or right")
                ),
                required = listOf("direction"),
            ),
            ToolSpec(
                name = "type_text",
                description = "Type text into a text field (optionally tapping element_id first and optionally submitting with Enter).",
                properties = JSONObject()
                    .put("text", JSONObject().put("type", "string").put("description", "Text to type"))
                    .put("element_id", JSONObject().put("type", "integer").put("description", "Optional input element index to focus first"))
                    .put("submit", JSONObject().put("type", "boolean").put("description", "Press Enter/Search after typing"))
                    .put("clear_first", JSONObject().put("type", "boolean").put("description", "Clear existing text before typing")),
                required = listOf("text"),
            ),
            ToolSpec(
                name = "press_key",
                description = "Press a navigation or keyboard key: back, home, recents, or enter.",
                properties = JSONObject().put(
                    "key",
                    JSONObject().put("type", "string").put("description", "Key name: back, home, recents, or enter")
                ),
                required = listOf("key"),
            ),
            ToolSpec(
                name = "wait_ms",
                description = "Wait briefly (150-2500 ms) for animations or network loading, then return the refreshed screen.",
                properties = JSONObject().put(
                    "ms",
                    JSONObject().put("type", "integer").put("description", "Milliseconds to wait (150-2500)")
                ),
                required = emptyList(),
            ),
        )

        private data class ToolSpec(
            val name: String,
            val description: String,
            val properties: JSONObject,
            val required: List<String>,
        ) {
            fun parametersJson(): JSONObject = JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .apply {
                    if (required.isNotEmpty()) {
                        put("required", JSONArray(required))
                    }
                }
        }

        /** Gemini Live `BidiGenerateContentSetup.tools` JSONArray (`functionDeclarations`). */
        fun geminiToolsJson(): JSONArray {
            val decls = JSONArray()
            for (spec in coreSchemas()) {
                val obj = JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                if (spec.properties.length() > 0) {
                    obj.put("parameters", spec.parametersJson())
                }
                decls.put(obj)
            }
            return JSONArray().put(JSONObject().put("functionDeclarations", decls))
        }

        /** Qwen-Omni-Realtime `session.tools` JSONArray (`{type:"function", function:{...}}`). */
        fun qwenToolsJson(): JSONArray {
            val arr = JSONArray()
            for (spec in coreSchemas()) {
                val fn = JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                if (spec.properties.length() > 0) {
                    fn.put("parameters", spec.parametersJson())
                }
                arr.put(JSONObject().put("type", "function").put("function", fn))
            }
            return arr
        }

        /** OpenAI GPT-Live Responses delegation `delegation.responses.tools` JSONArray. */
        fun openAiResponsesToolsJson(): JSONArray {
            val arr = JSONArray()
            for (spec in coreSchemas()) {
                arr.put(
                    JSONObject()
                        .put("type", "function")
                        .put("name", spec.name)
                        .put("description", spec.description)
                        .put("parameters", spec.parametersJson())
                )
            }
            return arr
        }
    }
}
