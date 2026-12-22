package inc.`fun`.joyride.art

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import inc.`fun`.joyride.TaskRunRecord
import inc.`fun`.joyride.TaskRunStatus

/** Dialog displaying recent custom-model task runs, full step traces, copy, and one-tap re-run. */
internal object TaskHistoryDialog {
    fun show(
        context: Context,
        records: List<TaskRunRecord>,
        onRerun: (String) -> Unit,
        onClear: () -> Unit,
    ): AlertDialog {
        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(18), context.dp(12), context.dp(18), context.dp(12))
        }
        scroll.addView(container)

        lateinit var listDialog: AlertDialog

        if (records.isEmpty()) {
            container.addView(TextView(context).apply {
                text = "还没有任务执行记录。\n在首页输入文字或用语音下发任务后，这里会保存每一步的操作日志。"
                textSize = 14f
                setTextColor(0xff9d9da8.toInt())
                setLineSpacing(context.dp(4).toFloat(), 1f)
                setPadding(context.dp(4), context.dp(16), context.dp(4), context.dp(16))
            })
        } else {
            for (rec in records) {
                val statusColor = when (rec.status) {
                    TaskRunStatus.COMPLETED -> 0xff28c76f.toInt()
                    TaskRunStatus.FAILED -> 0xffff6b6b.toInt()
                    TaskRunStatus.STOPPED -> 0xff9d9da8.toInt()
                }
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(12))
                    background = GradientDrawable().apply {
                        cornerRadius = context.dp(14).toFloat()
                        setColor(0xff1b1b22.toInt())
                        setStroke(1, 0xff2b2b36.toInt())
                    }
                    setOnClickListener {
                        showDetail(context, rec, onRerun = {
                            listDialog.dismiss()
                            onRerun(it)
                        })
                    }
                }
                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(TextView(context).apply {
                    text = rec.task.ifBlank { "(空任务)" }
                    textSize = 15f
                    typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                    setTextColor(0xfff2f2f7.toInt())
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                topRow.addView(TextView(context).apply {
                    text = rec.status.label
                    textSize = 12f
                    typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                    setTextColor(statusColor)
                    setPadding(context.dp(8), 0, 0, 0)
                })
                card.addView(topRow, MATCH_PARENT, WRAP_CONTENT)

                card.addView(TextView(context).apply {
                    text = "${rec.formatTime()} · ${rec.steps.size} 步 · ${rec.formatDuration()} · ${rec.modelSummary}"
                    textSize = 12f
                    setTextColor(0xff9d9da8.toInt())
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })

                if (rec.finalMessage.isNotBlank()) {
                    card.addView(TextView(context).apply {
                        text = rec.finalMessage
                        textSize = 13f
                        setTextColor(0xffc9c9d4.toInt())
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(4) })
                }

                container.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = context.dp(10)
                })
            }
        }

        val builder = AlertDialog.Builder(context)
            .setTitle("任务历史与日志")
            .setView(scroll)
            .setPositiveButton("关闭", null)
        if (records.isNotEmpty()) {
            builder.setNeutralButton("清空记录") { _, _ -> onClear() }
        }
        listDialog = builder.create()
        listDialog.show()
        return listDialog
    }

    private fun showDetail(context: Context, rec: TaskRunRecord, onRerun: (String) -> Unit) {
        val logText = rec.formatFullLog()
        val scroll = ScrollView(context)
        val view = TextView(context).apply {
            text = logText
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(0xffe6e6ec.toInt())
            setTextIsSelectable(true)
            setPadding(context.dp(18), context.dp(14), context.dp(18), context.dp(14))
            setLineSpacing(context.dp(3).toFloat(), 1f)
        }
        scroll.addView(view)
        AlertDialog.Builder(context)
            .setTitle("执行日志")
            .setView(scroll)
            .setPositiveButton("重新执行") { _, _ -> onRerun(rec.task) }
            .setNeutralButton("复制日志") { _, _ ->
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.setPrimaryClip(ClipData.newPlainText("Joyride Task Log", logText))
                Toast.makeText(context, "日志已复制", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }
}
