package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import inc.`fun`.joyride.ModelChannel
import inc.`fun`.joyride.TaskHistoryStore
import inc.`fun`.joyride.TaskRunRecord
import inc.`fun`.joyride.TaskRunStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Executes a user goal using any configured OpenAI or Anthropic model channel.
 * Streams action lines via SSE, runs multi-step combos immediately, and uses accessibility
 * events to shorten inter-step waits.
 */
internal class CustomAgentRunner(
    private val owner: SkydiveForeground,
    private val ax: SkydiveWindows,
    private val screen: Rect,
    private val controls: SkydiveOverlays,
    private val gesture: SkydiveGesture,
    private val channel: ModelChannel,
    private val task: String,
) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val shotPool = Executors.newSingleThreadExecutor { Thread(it, "Joyride-Shot") }
    private val client = LlmAgentClient(channel)
    private val historyStore = TaskHistoryStore(owner)
    private val startedWallMs = System.currentTimeMillis()
    private val startedMonoMs = SystemClock.elapsedRealtime()
    private val traceLines = CopyOnWriteArrayList<String>()
    private val persisted = AtomicBoolean(false)
    private val uiSeq = AtomicInteger(0)
    private val lastUiMs = AtomicLong(0L)
    @Volatile private var closed = false

    fun onUiEvent() {
        uiSeq.incrementAndGet()
        lastUiMs.set(SystemClock.elapsedRealtime())
    }

    fun start() {
        scope.launch {
            try {
                executeLoop()
            } catch (_: CancellationException) {
                // Stopped by user or service teardown.
            } catch (e: Exception) {
                Log.w("Joyride", "Agent loop error: ${e.message}", e)
                finishSession("执行出错：${e.message ?: e.javaClass.simpleName}", showPill = true, status = TaskRunStatus.FAILED)
            }
        }
    }

    private suspend fun executeLoop() {
        runOnMain {
            owner.connected(voice = false)
            controls.announce("任务：${task.take(28)}")
        }
        awaitUiQuiet(uiSeq.get(), minMs = 280L, maxMs = 850L)

        val history = ArrayList<AgentHistoryStep>()
        val limit = channel.maxSteps.coerceIn(ModelChannel.MIN_STEPS, ModelChannel.MAX_STEPS)
        var emptyStreak = 0

        for (step in 1..limit) {
            if (closed) return
            val tree = runOnMain { ScreenCapture.captureTree(ax, screen.width(), screen.height()) }
            if (closed) return

            val shot = if (channel.sendScreenshot) {
                ScreenCapture.captureScreenshotBase64(ax, shotPool)
            } else null
            if (closed) return

            runOnMain {
                controls.announce(if (step == 1) "${channel.name} 正在识别界面…" else "思考中 ($step/$limit)…")
            }

            val queue = Channel<AgentAction>(Channel.UNLIMITED)
            var streamErr: Throwable? = null
            val producer = scope.launch(Dispatchers.IO) {
                try {
                    client.streamNextActions(task, tree, shot, history, step, limit) { act ->
                        queue.trySend(act)
                    }
                } catch (err: Throwable) {
                    streamErr = err
                } finally {
                    queue.close()
                }
            }

            val ranLabels = ArrayList<String>(4)
            val ranOutcomes = ArrayList<String>(4)
            var leftScreen = false
            var doneNotice: String? = null
            var batchCount = 0

            for (act in queue) {
                if (closed) {
                    producer.cancel()
                    return
                }
                if (act.isTerminal()) {
                    producer.cancel()
                    doneNotice = act.say.ifBlank {
                        if (act.op == "done") "任务已完成" else "请手动确认后继续"
                    }
                    break
                }
                if (leftScreen && act.element != null) {
                    ranOutcomes.add("skipped")
                    break
                }
                if (++batchCount > 4) break

                val beforeSeq = uiSeq.get()
                runOnMain { controls.announce(act.say.ifBlank { shortNotice(act) }) }

                val outcome = performOne(act, tree)
                ranLabels.add(shortRecord(act))
                ranOutcomes.add(outcome.tag)

                if (outcome.navigated) {
                    leftScreen = true
                    break
                }
                if (act.op == "tap" && !closed) {
                    awaitUiQuiet(beforeSeq, minMs = 160L, maxMs = 420L)
                }
            }

            producer.join()
            if (closed) return

            if (doneNotice != null) {
                traceLines.add("#$step [done] $doneNotice")
                finishSession(doneNotice, showPill = true, completed = true, status = TaskRunStatus.COMPLETED)
                return
            }

            val failure = streamErr
            if (failure != null && ranLabels.isEmpty()) {
                val msg = "模型调用失败：${failure.message ?: failure.javaClass.simpleName}"
                traceLines.add("#$step [error] $msg")
                finishSession(msg, showPill = true, status = TaskRunStatus.FAILED)
                return
            }

            if (ranLabels.isEmpty()) {
                if (++emptyStreak >= 2) {
                    finishSession("模型未返回有效操作，已停止", showPill = true, status = TaskRunStatus.FAILED)
                    return
                }
                delay(350L)
                continue
            }
            emptyStreak = 0

            val appShort = tree.packageName.substringAfterLast('.').ifBlank { tree.packageName }
            val actionStr = ranLabels.joinToString(" -> ")
            val outcomeStr = ranOutcomes.joinToString(", ")
            traceLines.add("#$step [$appShort] $actionStr => $outcomeStr")
            history.add(
                AgentHistoryStep(
                    stepNumber = step,
                    app = appShort,
                    actionsSummary = actionStr,
                    resultSummary = outcomeStr,
                )
            )
            awaitUiQuiet(uiSeq.get(), minMs = 200L, maxMs = if (leftScreen) 1050L else 620L)
        }

        finishSession("已达到最大步数 ($limit 步)", showPill = true, status = TaskRunStatus.STOPPED)
    }

    private data class StepOutcome(val ok: Boolean, val tag: String, val navigated: Boolean = false)

    private suspend fun performOne(act: AgentAction, tree: ScreenTree): StepOutcome {
        return when (act.op) {
            "open" -> {
                val query = act.app.orEmpty().trim()
                if (query.isEmpty()) return StepOutcome(false, "empty_app")
                val ok = runOnMain { launchInstalledApp(query) }
                StepOutcome(ok, if (ok) "opened($query)" else "not_found($query)", navigated = ok)
            }

            "tap", "long_press" -> {
                val pt = resolveTarget(act, tree) ?: return StepOutcome(false, "no_target")
                if (pt.sensitive) {
                    finishSession("遇到密码或敏感区域，请亲自操作", showPill = true)
                    return StepOutcome(false, "sensitive_stop")
                }
                val ok = sendTouch(
                    method = "click",
                    params = JSONObject()
                        .put("x", pt.x)
                        .put("y", pt.y)
                        .put("mouse_button", if (act.op == "long_press") "right" else "left")
                )
                StepOutcome(ok, if (ok) "ok" else "cancelled")
            }

            "swipe" -> {
                val w = screen.width()
                val h = screen.height()
                val coords = when (act.direction) {
                    "up" -> intArrayOf(w / 2, (h * 0.76f).toInt(), w / 2, (h * 0.24f).toInt())
                    "down" -> intArrayOf(w / 2, (h * 0.26f).toInt(), w / 2, (h * 0.76f).toInt())
                    "left" -> intArrayOf((w * 0.82f).toInt(), h / 2, (w * 0.18f).toInt(), h / 2)
                    "right" -> intArrayOf((w * 0.18f).toInt(), h / 2, (w * 0.82f).toInt(), h / 2)
                    else -> intArrayOf(
                        act.x ?: (w / 2),
                        act.y ?: (h * 0.70f).toInt(),
                        act.endX ?: (w / 2),
                        act.endY ?: (h * 0.30f).toInt(),
                    )
                }
                val ok = sendTouch(
                    method = "drag",
                    params = JSONObject()
                        .put("from_x", coords[0].coerceIn(1, w - 2))
                        .put("from_y", coords[1].coerceIn(1, h - 2))
                        .put("to_x", coords[2].coerceIn(1, w - 2))
                        .put("to_y", coords[3].coerceIn(1, h - 2))
                )
                StepOutcome(ok, if (ok) "swiped" else "swipe_cancelled")
            }

            "type" -> {
                val content = act.text.orEmpty()
                if (content.isEmpty()) return StepOutcome(false, "empty_text")
                val focusPt = if (act.element != null || (act.x != null && act.y != null)) {
                    resolveTarget(act, tree)
                } else null
                if (focusPt != null) {
                    if (focusPt.sensitive) {
                        finishSession("遇到密码输入框，请手动输入", showPill = true)
                        return StepOutcome(false, "sensitive_stop")
                    }
                    val beforeSeq = uiSeq.get()
                    sendTouch("click", JSONObject().put("x", focusPt.x).put("y", focusPt.y))
                    awaitUiQuiet(beforeSeq, minMs = 220L, maxMs = 520L)
                }
                val ok = runOnMain {
                    val target = ax.target() ?: return@runOnMain false
                    if (act.clearFirst) {
                        SkydiveEditor.apply(ax, target, JSONObject().put("key", "ctrl+a"), null)
                        SkydiveEditor.apply(ax, target, JSONObject().put("key", "backspace"), null)
                    }
                    val written = SkydiveEditor.apply(ax, target, JSONObject(), content)
                    if (written && act.submit) {
                        SkydiveEditor.apply(ax, target, JSONObject().put("key", "enter"), null)
                    }
                    written
                }
                StepOutcome(ok, if (ok) "typed" else "editor_missing", navigated = ok && act.submit)
            }

            "key" -> {
                val keyName = act.key.orEmpty().ifBlank { "enter" }
                val ok = runOnMain {
                    when (keyName) {
                        "back", "esc", "escape" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        "home" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        "recents" -> ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
                        else -> ax.target()?.let { SkydiveEditor.apply(ax, it, JSONObject().put("key", keyName), null) } == true
                    }
                }
                val nav = keyName in setOf("back", "home", "recents", "enter")
                StepOutcome(ok, if (ok) "key($keyName)" else "key_err($keyName)", navigated = nav)
            }

            "back" -> StepOutcome(
                ok = runOnMain { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) },
                tag = "back",
                navigated = true,
            )

            "home" -> StepOutcome(
                ok = runOnMain { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) },
                tag = "home",
                navigated = true,
            )

            "recents" -> StepOutcome(
                ok = runOnMain { ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS) },
                tag = "recents",
                navigated = true,
            )

            "wait" -> {
                val ms = (act.durationMs ?: 650).coerceIn(150, 3000).toLong()
                delay(ms)
                StepOutcome(true, "wait(${ms}ms)")
            }

            else -> StepOutcome(false, "unknown(${act.op})")
        }
    }

    private data class TargetCoord(val x: Int, val y: Int, val sensitive: Boolean = false)

    private fun resolveTarget(act: AgentAction, tree: ScreenTree): TargetCoord? {
        act.element?.let { id ->
            val node = tree.elementByIndex(id) ?: return null
            return TargetCoord(
                x = node.centerX.coerceIn(1, screen.width() - 2),
                y = node.centerY.coerceIn(1, screen.height() - 2),
                sensitive = node.sensitive,
            )
        }
        val px = act.x ?: return null
        val py = act.y ?: return null
        return TargetCoord(px.coerceIn(1, screen.width() - 2), py.coerceIn(1, screen.height() - 2))
    }

    private suspend fun sendTouch(method: String, params: JSONObject): Boolean =
        withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine { cont ->
                main.post {
                    if (closed) {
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
        while (!closed && SystemClock.elapsedRealtime() < until) {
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

    private fun shortNotice(act: AgentAction): String = when (act.op) {
        "open" -> "打开 ${act.app.orEmpty()}"
        "tap" -> "点击"
        "long_press" -> "长按"
        "swipe" -> "滑动"
        "type" -> "输入文字"
        "back" -> "返回"
        "home" -> "回到桌面"
        "recents" -> "多任务"
        "wait" -> "等待中…"
        else -> "执行中…"
    }

    private fun shortRecord(act: AgentAction): String = when (act.op) {
        "open" -> "open(${act.app})"
        "tap" -> act.element?.let { "tap([$it])" } ?: "tap(${act.x},${act.y})"
        "long_press" -> act.element?.let { "long_press([$it])" } ?: "long_press(${act.x},${act.y})"
        "swipe" -> act.direction?.let { "swipe($it)" } ?: "swipe"
        "type" -> "type(${act.text?.take(16)})"
        else -> act.op
    }

    private fun persistOnce(status: TaskRunStatus, finalMessage: String) {
        if (!persisted.compareAndSet(false, true)) return
        val elapsed = (SystemClock.elapsedRealtime() - startedMonoMs).coerceAtLeast(0L)
        runCatching {
            historyStore.record(
                TaskRunRecord(
                    id = startedWallMs,
                    timestampMs = startedWallMs,
                    task = task,
                    modelSummary = channel.displaySummary(),
                    status = status,
                    finalMessage = finalMessage,
                    durationMs = elapsed,
                    steps = traceLines.toList(),
                )
            )
        }
    }

    private fun finishSession(
        reason: String,
        showPill: Boolean = true,
        completed: Boolean = false,
        status: TaskRunStatus = if (completed) TaskRunStatus.COMPLETED else TaskRunStatus.STOPPED,
    ) {
        persistOnce(status, reason)
        main.post {
            if (!closed) {
                owner.end(reason = reason, timedOut = showPill, accessDenied = false, customCompleted = completed)
            }
        }
    }

    override fun close() {
        persistOnce(TaskRunStatus.STOPPED, "已停止")
        closed = true
        client.close()
        scope.cancel()
        shotPool.shutdownNow()
    }
}
