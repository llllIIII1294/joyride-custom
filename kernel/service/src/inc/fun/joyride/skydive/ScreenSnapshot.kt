package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** A single interactive or informative UI element extracted from Android's accessibility tree. */
data class ScreenElement(
    val index: Int,
    val className: String,
    val text: String,
    val contentDesc: String,
    val resourceId: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
    val focused: Boolean,
    val sensitive: Boolean,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/** Compact representation of the current foreground screen for LLM reasoning. */
data class ScreenTree(
    val packageName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val keyboardVisible: Boolean,
    val elements: List<ScreenElement>,
) {
    fun elementByIndex(index: Int): ScreenElement? = elements.firstOrNull { it.index == index }

    /** Formats a token-efficient description optimized for fast LLM TTFT and high click accuracy. */
    fun toPromptText(maxElements: Int = Int.MAX_VALUE): String = buildString {
        append("App: ").append(packageName.ifBlank { "unknown" })
            .append(" | Screen: ").append(screenWidth).append('x').append(screenHeight)
            .append(" | IME: ").append(if (keyboardVisible) "on" else "off")
            .append('\n')
        if (elements.isEmpty()) {
            append("(No accessible UI nodes found on current window)")
            return@buildString
        }
        for (el in elements.take(maxElements)) {
            append('[').append(el.index).append("] ")
            append(el.className)
            val label = buildString {
                if (el.sensitive) {
                    append("[PASSWORD]")
                } else {
                    if (el.text.isNotEmpty()) append(el.text)
                    if (el.contentDesc.isNotEmpty() && !el.contentDesc.equals(el.text, ignoreCase = true)) {
                        if (isNotEmpty()) append(" / ")
                        append(el.contentDesc)
                    }
                }
            }
            if (label.isNotEmpty()) {
                append(" \"").append(label.replace("\"", "'")).append('"')
            }
            if (el.resourceId.isNotEmpty()) {
                append(" id=").append(el.resourceId)
            }
            if (el.clickable) append(" click")
            if (el.editable) append(" edit")
            if (el.scrollable) append(" scroll")
            if (el.focused) append(" focus")
            if (el.checked == true) append(" checked")
            else if (el.checked == false) append(" unchecked")
            if (el.sensitive) append(" sensitive")
            append(" (").append(el.centerX).append(',').append(el.centerY).append(')')
            append('\n')
        }
    }
}

/** Pure helper utilities for formatting and filtering accessibility elements (JVM-testable). */
internal object ScreenTreeSanitizer {
    const val MAX_ELEMENTS = 110
    const val MAX_LABEL_CHARS = 72

    fun shortClassName(raw: String?): String {
        if (raw.isNullOrBlank()) return "View"
        return raw.substringAfterLast('.').ifBlank { "View" }
    }

    fun shortResourceId(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.substringAfterLast('/').take(32)
    }

    fun cleanText(raw: CharSequence?): String {
        if (raw.isNullOrBlank()) return ""
        val collapsed = raw.toString().replace(Regex("\\s+"), " ").trim()
        return if (collapsed.length > MAX_LABEL_CHARS) collapsed.take(MAX_LABEL_CHARS - 1) + "…" else collapsed
    }

    fun isInsideScreen(left: Int, top: Int, right: Int, bottom: Int, width: Int, height: Int): Boolean {
        if (right <= left || bottom <= top) return false
        if (right <= 0 || bottom <= 0 || left >= width || top >= height) return false
        val w = minOf(right, width) - maxOf(left, 0)
        val h = minOf(bottom, height) - maxOf(top, 0)
        return w >= 4 && h >= 4
    }
}

/** Captures the live accessibility UI tree and optional downscaled JPEG screenshot. */
internal object ScreenCapture {
    fun captureTree(ax: SkydiveWindows, screenWidth: Int, screenHeight: Int): ScreenTree {
        val allWindows = runCatching { ax.windows }.getOrNull().orEmpty()
        val keyboardVisible = allWindows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val focused = allWindows.firstOrNull {
            it.displayId == Display.DEFAULT_DISPLAY && it.isFocused &&
                it.root?.packageName?.toString() != ax.packageName
        } ?: allWindows.firstOrNull {
            it.displayId == Display.DEFAULT_DISPLAY && it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.root?.packageName?.toString() != ax.packageName
        }
        val root = focused?.root ?: runCatching { ax.rootInActiveWindow }.getOrNull()
        val pkg = root?.packageName?.toString().orEmpty()
        if (root == null || pkg == ax.packageName) {
            return ScreenTree(pkg, screenWidth, screenHeight, keyboardVisible, emptyList())
        }

        val collected = ArrayList<ScreenElement>(64)
        val seenKeys = HashSet<String>(128)
        walk(root, screenWidth, screenHeight, collected, seenKeys, depth = 0)
        return ScreenTree(pkg, screenWidth, screenHeight, keyboardVisible, collected)
    }

    private fun walk(
        node: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int,
        out: MutableList<ScreenElement>,
        seenKeys: MutableSet<String>,
        depth: Int,
    ) {
        if (out.size >= ScreenTreeSanitizer.MAX_ELEMENTS || depth > 28) return
        if (!node.isVisibleToUser) return

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val inScreen = ScreenTreeSanitizer.isInsideScreen(
            bounds.left, bounds.top, bounds.right, bounds.bottom, screenWidth, screenHeight
        )

        val sensitive = node.isPassword || SkydiveEditor.sensitive(node.inputType)
        val clickable = node.isClickable && node.isEnabled
        val editable = node.isEditable && node.isEnabled
        val scrollable = node.isScrollable
        val checkable = node.isCheckable
        val focused = node.isFocused

        val ownText = if (sensitive) "" else ScreenTreeSanitizer.cleanText(
            if (node.isShowingHintText) node.hintText else node.text
        )
        val ownDesc = if (sensitive) "" else ScreenTreeSanitizer.cleanText(node.contentDescription)
        val resId = ScreenTreeSanitizer.shortResourceId(node.viewIdResourceName)

        // If this is a clickable container without its own text, fold non-interactive child labels
        // into this single element to keep token count small and speed up LLM inference.
        var mergedText = ownText
        var absorbedChildren = false
        if (inScreen && clickable && !editable && !scrollable && ownText.isEmpty() && ownDesc.isEmpty() && node.childCount in 1..6) {
            val childLabels = ArrayList<String>(4)
            var hasInteractiveChild = false
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                if (child.isClickable || child.isEditable || child.isScrollable || child.isCheckable) {
                    hasInteractiveChild = true
                    break
                }
                collectSimpleLabels(child, childLabels, maxDepth = 3)
            }
            if (!hasInteractiveChild && childLabels.isNotEmpty()) {
                mergedText = ScreenTreeSanitizer.cleanText(childLabels.distinct().joinToString(" · "))
                absorbedChildren = true
            }
        }

        val meaningful = inScreen && (
            clickable || editable || scrollable || checkable || sensitive ||
                mergedText.isNotEmpty() || ownDesc.isNotEmpty()
        )

        if (meaningful) {
            val clampedLeft = bounds.left.coerceIn(0, screenWidth - 1)
            val clampedTop = bounds.top.coerceIn(0, screenHeight - 1)
            val clampedRight = bounds.right.coerceIn(clampedLeft + 1, screenWidth)
            val clampedBottom = bounds.bottom.coerceIn(clampedTop + 1, screenHeight)
            val cx = (clampedLeft + clampedRight) / 2
            val cy = (clampedTop + clampedBottom) / 2
            val dedupKey = "${cx / 12},${cy / 12}|$mergedText|$ownDesc|$clickable|$editable|$scrollable"
            if (seenKeys.add(dedupKey)) {
                out.add(
                    ScreenElement(
                        index = out.size + 1,
                        className = ScreenTreeSanitizer.shortClassName(node.className?.toString()),
                        text = mergedText,
                        contentDesc = ownDesc,
                        resourceId = resId,
                        left = clampedLeft,
                        top = clampedTop,
                        right = clampedRight,
                        bottom = clampedBottom,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        checked = if (checkable) node.isChecked else null,
                        focused = focused,
                        sensitive = sensitive,
                    )
                )
            }
        }

        if (absorbedChildren) return
        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= ScreenTreeSanitizer.MAX_ELEMENTS) break
            val child = node.getChild(i) ?: continue
            walk(child, screenWidth, screenHeight, out, seenKeys, depth + 1)
        }
    }

    private fun collectSimpleLabels(node: AccessibilityNodeInfo, out: MutableList<String>, maxDepth: Int) {
        if (maxDepth <= 0 || out.size >= 4 || !node.isVisibleToUser) return
        if (node.isPassword || SkydiveEditor.sensitive(node.inputType)) {
            out.add("[PASSWORD]")
            return
        }
        val t = ScreenTreeSanitizer.cleanText(if (node.isShowingHintText) node.hintText else node.text)
        if (t.isNotEmpty()) out.add(t)
        else {
            val d = ScreenTreeSanitizer.cleanText(node.contentDescription)
            if (d.isNotEmpty()) out.add(d)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectSimpleLabels(child, out, maxDepth - 1)
        }
    }

    /** Captures a compact 540px-wide JPEG screenshot via AccessibilityService (no MediaProjection popup). */
    suspend fun captureScreenshotBase64(
        ax: SkydiveWindows,
        executor: Executor,
        maxShortEdge: Int = 540,
        jpegQuality: Int = 68,
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(2500L) {
            suspendCancellableCoroutine { cont ->
                try {
                    ax.takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        executor,
                        object : AccessibilityService.TakeScreenshotCallback {
                            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                                val encoded = try {
                                    screenshot.hardwareBuffer.use { buffer ->
                                        val raw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                            ?: return@use null
                                        try {
                                            val soft = raw.copy(Bitmap.Config.ARGB_8888, false) ?: return@use null
                                            try {
                                                encodeScaledJpeg(soft, maxShortEdge, jpegQuality)
                                            } finally {
                                                soft.recycle()
                                            }
                                        } finally {
                                            raw.recycle()
                                        }
                                    }
                                } catch (_: Throwable) {
                                    null
                                }
                                if (cont.isActive) cont.resume(encoded)
                            }

                            override fun onFailure(errorCode: Int) {
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    )
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    private fun encodeScaledJpeg(bitmap: Bitmap, maxShortEdge: Int, quality: Int): String {
        val w = bitmap.width
        val h = bitmap.height
        val shortEdge = minOf(w, h)
        val target = if (shortEdge > maxShortEdge) {
            val scale = maxShortEdge.toFloat() / shortEdge
            Bitmap.createScaledBitmap(
                bitmap,
                (w * scale).roundToInt().coerceAtLeast(1),
                (h * scale).roundToInt().coerceAtLeast(1),
                true
            )
        } else bitmap
        return try {
            val bytes = ByteArrayOutputStream(32 * 1024)
            target.compress(Bitmap.CompressFormat.JPEG, quality, bytes)
            Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (target !== bitmap) target.recycle()
        }
    }
}
