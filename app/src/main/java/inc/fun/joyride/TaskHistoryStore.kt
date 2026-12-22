package inc.`fun`.joyride

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class TaskRunStatus(val wire: String, val label: String) {
    COMPLETED("completed", "完成"),
    STOPPED("stopped", "已停止"),
    FAILED("failed", "失败");

    companion object {
        fun fromWire(value: String?): TaskRunStatus =
            entries.firstOrNull { it.wire == value } ?: STOPPED
    }
}

/** One persisted execution record for a custom-model task, including step trace. */
data class TaskRunRecord(
    val id: Long,
    val timestampMs: Long,
    val task: String,
    val modelSummary: String,
    val status: TaskRunStatus,
    val finalMessage: String,
    val durationMs: Long,
    val steps: List<String>,
) {
    fun formatTime(): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(timestampMs))

    fun formatDuration(): String {
        val sec = (durationMs / 1000.0)
        return if (sec < 10) String.format(Locale.US, "%.1fs", sec)
        else "${(durationMs / 1000L)}s"
    }

    fun formatFullLog(): String = buildString {
        append("任务：").append(task).append('\n')
        append("模型：").append(modelSummary).append('\n')
        append("状态：").append(status.label)
            .append(" · ").append(steps.size).append(" 步 · ").append(formatDuration()).append('\n')
        append("时间：").append(formatTime()).append('\n')
        if (finalMessage.isNotBlank()) append("结果：").append(finalMessage).append('\n')
        if (steps.isNotEmpty()) {
            append("\n执行轨迹：\n")
            steps.forEach { append(it).append('\n') }
        }
    }.trimEnd()

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("timestamp_ms", timestampMs)
        .put("task", task)
        .put("model_summary", modelSummary)
        .put("status", status.wire)
        .put("final_message", finalMessage)
        .put("duration_ms", durationMs)
        .put("steps", JSONArray(steps))

    companion object {
        const val MAX_RECORDS = 20

        fun appendToList(existing: List<TaskRunRecord>, record: TaskRunRecord): List<TaskRunRecord> =
            (listOf(record) + existing).take(MAX_RECORDS)

        fun fromJson(json: JSONObject): TaskRunRecord {
            val arr = json.optJSONArray("steps")
            val stepList = ArrayList<String>(arr?.length() ?: 0)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let(stepList::add)
                }
            }
            return TaskRunRecord(
                id = json.optLong("id", System.currentTimeMillis()),
                timestampMs = json.optLong("timestamp_ms", System.currentTimeMillis()),
                task = json.optString("task", ""),
                modelSummary = json.optString("model_summary", ""),
                status = TaskRunStatus.fromWire(json.optString("status")),
                finalMessage = json.optString("final_message", ""),
                durationMs = json.optLong("duration_ms", 0L).coerceAtLeast(0L),
                steps = stepList,
            )
        }
    }
}

/** Local SharedPreferences store for recent custom-model task runs and step traces. */
class TaskHistoryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadAll(): List<TaskRunRecord> {
        val raw = prefs.getString(KEY_RECORDS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<TaskRunRecord>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(TaskRunRecord.fromJson(it)) }
            }
            list
        }.getOrDefault(emptyList())
    }

    fun record(entry: TaskRunRecord) {
        val updated = TaskRunRecord.appendToList(loadAll(), entry)
        val arr = JSONArray()
        updated.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(KEY_RECORDS, arr.toString()).apply()
    }

    fun clear() {
        prefs.edit().remove(KEY_RECORDS).apply()
    }

    companion object {
        private const val PREFS = "task_history"
        private const val KEY_RECORDS = "records"
    }
}
