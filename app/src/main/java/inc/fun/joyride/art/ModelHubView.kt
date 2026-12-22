package inc.`fun`.joyride.art

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import inc.`fun`.joyride.ApiFormat
import inc.`fun`.joyride.ModelChannel
import inc.`fun`.joyride.ModelHubState
import inc.`fun`.joyride.OfficialProvider
import inc.`fun`.joyride.ProviderCategory
import inc.`fun`.joyride.R
import inc.`fun`.joyride.skydive.ConnectionTestResult
import inc.`fun`.joyride.skydive.LlmAgentClient
import inc.`fun`.joyride.skydive.ModelListResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val CARD_BG = 0xff16161b.toInt()
private const val CARD_STROKE = 0xff272730.toInt()
private const val BADGE_BG = 0xff252530.toInt()
private const val DIVIDER_COLOR = 0xff24242c.toInt()
private const val TEXT_PRIMARY = 0xfff2f2f7.toInt()
private const val TEXT_SECONDARY = 0xff9d9da8.toInt()
private const val TEXT_HINT = 0xff6e6e7a.toInt()
private const val ACCENT_BLUE = 0xff459dff.toInt()
private const val ACCENT_PURPLE = 0xff8b6dff.toInt()
private const val DOT_GREEN = 0xff28c76f.toInt()
private const val DOT_GRAY = 0xff63636e.toInt()
private const val INPUT_BG = 0xff1f1f26.toInt()

/**
 * Capability-categorized "模型" (Models) management screen:
 * 1. 实时音视频流 (ChatGPT Skydive / Gemini Live / OpenAI GPT-Live / 通义千问 Omni Live)
 * 2. 多模态视觉操控 (OpenRouter OAuth / 豆包 / OpenAI / Gemini / Claude / 通义千问百炼)
 * 3. 高效文本与套餐 API (DeepSeek / WorkBuddy 腾讯 TokenHub / 智谱 GLM / Kimi)
 * 4. 自定义渠道 (+ 添加渠道)
 */
internal class ModelHubView(
    context: Context,
    private val onboarding: Boolean,
    private val onBack: () -> Unit,
    private val onDone: () -> Unit,
    private val onOpenChannel: (ModelChannel, OfficialProvider?) -> Unit,
    private val onAddCustom: () -> Unit,
    private val onActivateChannel: (String) -> Unit,
    private val onChatGptLogin: () -> Unit,
    private val onChatGptManage: () -> Unit,
    private val onOpenRouterLogin: () -> Unit,
) : LinearLayout(context) {
    private val content = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(context.dp(20), context.dp(4), context.dp(20), context.dp(28))
    }
    private val activeSummaryView = TextView(context).apply {
        textSize = 14f
        setTextColor(ACCENT_BLUE)
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
        background = rounded(0xff142235.toInt(), context.dp(14), 0xff23456b.toInt())
    }
    private val continueButton = Button(context).apply {
        text = "继续"
        isAllCaps = false
        textSize = 17f
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setTextColor(Color.BLACK)
        minimumHeight = context.dp(56)
        stateListAnimator = null
        background = rounded(Color.WHITE, context.dp(100))
        setOnClickListener { onDone() }
    }
    private val listContainer = LinearLayout(context).apply { orientation = VERTICAL }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)

        val header = FrameLayout(context).apply {
            setPadding(context.dp(16), context.dp(8), context.dp(16), context.dp(8))
        }
        val backBtn = ImageButton(context).apply {
            setImageResource(R.drawable.back)
            contentDescription = "返回"
            background = rounded(CARD_BG, context.dp(22), CARD_STROKE)
            setOnClickListener { onBack() }
        }
        val title = TextView(context).apply {
            text = "模型"
            textSize = 20f
            setTextColor(TEXT_PRIMARY)
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            gravity = Gravity.CENTER
        }
        header.addView(backBtn, FrameLayout.LayoutParams(context.dp(44), context.dp(44), Gravity.START or Gravity.CENTER_VERTICAL))
        header.addView(title, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        addView(header, MATCH_PARENT, WRAP_CONTENT)

        val note = TextView(context).apply {
            text = "按交互能力分组管理，所有凭据均在设备本地加密存储，可随时一键切换。"
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
            setLineSpacing(context.dp(3).toFloat(), 1f)
        }
        content.addView(note, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(4)
            bottomMargin = context.dp(14)
        })
        content.addView(activeSummaryView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = context.dp(16)
        })
        content.addView(listContainer, MATCH_PARENT, WRAP_CONTENT)
        if (onboarding) {
            content.addView(continueButton, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = context.dp(22)
            })
        }
        addView(content, MATCH_PARENT, WRAP_CONTENT)
    }

    fun render(
        state: ModelHubState,
        chatSignedIn: Boolean,
        chatSigningIn: Boolean,
        openRouterSigningIn: Boolean = false,
    ) {
        val ready = state.hasAnyReadyEngine(chatSignedIn)
        activeSummaryView.text = if (ready) {
            "当前生效：${state.activeSummary(chatSignedIn)}"
        } else {
            "请按需选择下方实时音视频流、多模态视觉或高效文本模型进行登录/配置"
        }
        continueButton.isEnabled = ready
        continueButton.alpha = if (ready) 1f else 0.45f
        continueButton.visibility = if (onboarding) VISIBLE else GONE

        listContainer.removeAllViews()

        // ---- Section 1: 实时音视频流 (ChatGPT Skydive + Gemini Live + OpenAI GPT-Live + Qwen Omni Live) ----
        listContainer.addView(
            sectionHeader(
                ProviderCategory.REALTIME_STREAM.title,
                ProviderCategory.REALTIME_STREAM.subtitle,
                accentTag = "LIVE",
            )
        )
        val liveCard = cardContainer()
        val skydiveActive = chatSignedIn && state.isSkydiveActive()
        val chatSub = when {
            chatSigningIn -> "正在浏览器登录 ChatGPT…"
            chatSignedIn && skydiveActive -> "使用中 · WebRTC 官方订阅实时控屏"
            chatSignedIn -> "已登录 · 点击切换或管理账号"
            else -> "ChatGPT Pro 官方订阅 · WebRTC 实时音视频"
        }
        liveCard.addView(
            providerRow(
                badge = "G",
                title = "ChatGPT Skydive",
                subtitle = chatSub,
                connected = chatSignedIn,
                active = skydiveActive,
                isLive = true,
                actionPill = if (chatSignedIn) null else (if (chatSigningIn) "登录中" else "登录"),
                onRowClick = { if (chatSignedIn) onChatGptManage() else onChatGptLogin() },
                onQuickSelect = if (chatSignedIn && !skydiveActive) ({
                    onActivateChannel(ModelHubState.SKYDIVE_CHANNEL_ID)
                }) else null,
            )
        )
        val liveChannels = state.officialChannelsIn(ProviderCategory.REALTIME_STREAM)
        liveChannels.forEach { channel ->
            liveCard.addView(divider())
            val provider = OfficialProvider.fromChannelId(channel.id)
            val configured = channel.isConfigured()
            val active = configured && !state.isSkydiveActive() && state.activeChannelId == channel.id
            val sub = if (configured) {
                "${if (active) "使用中 · " else "已配置 · "}${channel.model}"
            } else {
                provider?.subtitle ?: "点击配置实时流 Key"
            }
            liveCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
                    isLive = true,
                    actionPill = if (configured) null else "配置",
                    onRowClick = { onOpenChannel(channel, provider) },
                    onQuickSelect = if (configured && !active) ({ onActivateChannel(channel.id) }) else null,
                )
            )
        }
        listContainer.addView(liveCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = context.dp(20)
        })

        // ---- Section 2: 多模态视觉操控 ----
        listContainer.addView(
            sectionHeader(
                ProviderCategory.MULTIMODAL_VISION.title,
                ProviderCategory.MULTIMODAL_VISION.subtitle,
            )
        )
        val visionCard = cardContainer()
        val visionChannels = state.officialChannelsIn(ProviderCategory.MULTIMODAL_VISION)
        visionChannels.forEachIndexed { idx, channel ->
            val provider = OfficialProvider.fromChannelId(channel.id)
            val configured = channel.isConfigured()
            val active = configured && !state.isSkydiveActive() && state.activeChannelId == channel.id
            val isOpenRouter = provider == OfficialProvider.OPENROUTER
            val sub = when {
                isOpenRouter && openRouterSigningIn -> "正在浏览器授权 OpenRouter…"
                configured -> {
                    val mode = if (channel.sendScreenshot) "视觉" else "控件树"
                    "${if (active) "使用中 · " else "已配置 · "}${channel.model} ($mode)"
                }
                else -> provider?.subtitle ?: "点击配置 API Key"
            }
            val pill = when {
                configured -> null
                isOpenRouter -> if (openRouterSigningIn) "登录中" else "登录"
                else -> "配置"
            }
            visionCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
                    isLive = false,
                    actionPill = pill,
                    onRowClick = {
                        if (isOpenRouter && !configured) onOpenRouterLogin()
                        else onOpenChannel(channel, provider)
                    },
                    onQuickSelect = if (configured && !active) ({ onActivateChannel(channel.id) }) else null,
                )
            )
            if (idx < visionChannels.lastIndex) visionCard.addView(divider())
        }
        listContainer.addView(visionCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = context.dp(20)
        })

        // ---- Section 3: 高效文本与套餐 API ----
        listContainer.addView(
            sectionHeader(
                ProviderCategory.FAST_TEXT_PLAN.title,
                ProviderCategory.FAST_TEXT_PLAN.subtitle,
            )
        )
        val textCard = cardContainer()
        val textChannels = state.officialChannelsIn(ProviderCategory.FAST_TEXT_PLAN)
        textChannels.forEachIndexed { idx, channel ->
            val provider = OfficialProvider.fromChannelId(channel.id)
            val configured = channel.isConfigured()
            val active = configured && !state.isSkydiveActive() && state.activeChannelId == channel.id
            val sub = if (configured) {
                val mode = if (channel.sendScreenshot) "视觉" else "控件树"
                "${if (active) "使用中 · " else "已配置 · "}${channel.model} ($mode)"
            } else {
                provider?.subtitle ?: "点击填入 API Key"
            }
            textCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
                    isLive = false,
                    actionPill = if (configured) null else "配置",
                    onRowClick = { onOpenChannel(channel, provider) },
                    onQuickSelect = if (configured && !active) ({ onActivateChannel(channel.id) }) else null,
                )
            )
            if (idx < textChannels.lastIndex) textCard.addView(divider())
        }
        listContainer.addView(textCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = context.dp(20)
        })

        // ---- Section 4: 自定义渠道 ----
        listContainer.addView(
            sectionHeader(
                "自定义渠道",
                "支持 OpenAI / Anthropic / Gemini Live / Qwen Live / GPT-Live 兼容服务",
            )
        )
        val customCard = cardContainer()
        val customs = state.customChannels()
        customs.forEach { channel ->
            val configured = channel.isConfigured()
            val active = configured && !state.isSkydiveActive() && state.activeChannelId == channel.id
            val proto = channel.apiFormat.shortLabel
            val mode = if (channel.isLiveStream()) "实时流" else if (channel.sendScreenshot) "视觉" else "控件树"
            val sub = "${if (active) "使用中 · " else ""}$proto · ${channel.model} ($mode)"
            customCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
                    isLive = channel.isLiveStream(),
                    actionPill = null,
                    onRowClick = { onOpenChannel(channel, null) },
                    onQuickSelect = if (configured && !active) ({ onActivateChannel(channel.id) }) else null,
                )
            )
            customCard.addView(divider())
        }
        customCard.addView(addChannelRow(onAddCustom))
        listContainer.addView(customCard, MATCH_PARENT, WRAP_CONTENT)
    }

    private fun sectionHeader(title: String, subtitle: String, accentTag: String? = null): LinearLayout =
        LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(4), 0, context.dp(4), context.dp(8))
            val topRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(context).apply {
                text = title
                textSize = 15f
                setTextColor(TEXT_PRIMARY)
                typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            })
            if (accentTag != null) {
                topRow.addView(TextView(context).apply {
                    text = accentTag
                    textSize = 10f
                    typeface = Typeface.create(Typeface.DEFAULT, 700, false)
                    setTextColor(Color.WHITE)
                    setPadding(context.dp(7), context.dp(2), context.dp(7), context.dp(2))
                    background = rounded(ACCENT_PURPLE, context.dp(6))
                }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) })
            }
            addView(topRow, MATCH_PARENT, WRAP_CONTENT)
            addView(TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(TEXT_HINT)
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
        }

    private fun cardContainer() = LinearLayout(context).apply {
        orientation = VERTICAL
        background = rounded(CARD_BG, context.dp(18), CARD_STROKE)
    }

    private fun divider() = View(context).apply {
        setBackgroundColor(DIVIDER_COLOR)
        layoutParams = LayoutParams(MATCH_PARENT, maxOf(1, context.dp(1))).apply {
            marginStart = context.dp(64)
            marginEnd = context.dp(16)
        }
    }

    private fun providerRow(
        badge: String,
        title: String,
        subtitle: String,
        connected: Boolean,
        active: Boolean,
        isLive: Boolean,
        actionPill: String?,
        onRowClick: () -> Unit,
        onQuickSelect: (() -> Unit)?,
    ): LinearLayout {
        val activeColor = if (isLive) ACCENT_PURPLE else ACCENT_BLUE
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(13), context.dp(16), context.dp(13))
            minimumHeight = context.dp(68)
            setOnClickListener { onRowClick() }

            val avatar = TextView(context).apply {
                text = badge
                textSize = 16f
                typeface = Typeface.create(Typeface.DEFAULT, 700, false)
                setTextColor(if (active) Color.WHITE else TEXT_PRIMARY)
                gravity = Gravity.CENTER
                background = rounded(if (active) activeColor else BADGE_BG, context.dp(20))
            }
            addView(avatar, LayoutParams(context.dp(40), context.dp(40)))

            val labels = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(context.dp(14), 0, context.dp(10), 0)
            }
            labels.addView(TextView(context).apply {
                text = title
                textSize = 16f
                typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                setTextColor(TEXT_PRIMARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            labels.addView(TextView(context).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(if (active) activeColor else TEXT_SECONDARY)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
            addView(labels, LayoutParams(0, WRAP_CONTENT, 1f))

            if (actionPill != null) {
                val pill = TextView(context).apply {
                    text = actionPill
                    textSize = 13f
                    typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                    setTextColor(TEXT_PRIMARY)
                    setPadding(context.dp(14), context.dp(7), context.dp(14), context.dp(7))
                    background = rounded(0xff2b2b36.toInt(), context.dp(100))
                    setOnClickListener { onRowClick() }
                }
                addView(pill, WRAP_CONTENT, WRAP_CONTENT)
            } else {
                if (onQuickSelect != null) {
                    val useBtn = TextView(context).apply {
                        text = "启用"
                        textSize = 12f
                        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                        setTextColor(ACCENT_BLUE)
                        setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
                        background = rounded(0xff142235.toInt(), context.dp(100), 0xff254973.toInt())
                        setOnClickListener { onQuickSelect() }
                    }
                    addView(useBtn, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = context.dp(10) })
                }
                val dot = View(context).apply {
                    background = rounded(if (connected) DOT_GREEN else DOT_GRAY, context.dp(4))
                }
                addView(dot, LayoutParams(context.dp(8), context.dp(8)).apply { marginEnd = context.dp(10) })

                val chevron = TextView(context).apply {
                    text = "›"
                    textSize = 20f
                    setTextColor(TEXT_HINT)
                }
                addView(chevron, WRAP_CONTENT, WRAP_CONTENT)
            }
        }
    }

    private fun addChannelRow(onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(15), context.dp(16), context.dp(15))
            minimumHeight = context.dp(66)
            setOnClickListener { onClick() }

            val plus = TextView(context).apply {
                text = "+"
                textSize = 24f
                setTextColor(ACCENT_BLUE)
                gravity = Gravity.CENTER
            }
            addView(plus, LayoutParams(context.dp(40), context.dp(40)))

            val labels = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(context.dp(14), 0, context.dp(8), 0)
            }
            labels.addView(TextView(context).apply {
                text = "添加渠道"
                textSize = 16f
                typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                setTextColor(TEXT_PRIMARY)
            })
            labels.addView(TextView(context).apply {
                text = "添加任意兼容接口、中转网关、硅基流动或本地 Ollama"
                textSize = 13f
                setTextColor(TEXT_SECONDARY)
                maxLines = 2
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
            addView(labels, LayoutParams(0, WRAP_CONTENT, 1f))
        }
    }
}

/** Modal editor for configuring any official or custom channel with real API model fetching and live connection test. */
internal object ChannelEditorDialog {
    fun show(
        context: Context,
        initial: ModelChannel,
        provider: OfficialProvider?,
        isNewCustom: Boolean,
        onOpenUrl: (Uri) -> Unit,
        onSave: (ModelChannel) -> Unit,
        onDelete: (() -> Unit)? = null,
        onBrowserOAuth: (() -> Unit)? = null,
    ): AlertDialog {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val scroll = ScrollView(context)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(16), context.dp(20), context.dp(12))
        }
        scroll.addView(root)

        fun fieldLabel(text: String) = TextView(context).apply {
            this.text = text
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
            setPadding(0, context.dp(10), 0, context.dp(4))
        }

        fun styledInput(initialText: String, hintText: String, password: Boolean = false) = EditText(context).apply {
            setText(initialText)
            hint = hintText
            setTextColor(TEXT_PRIMARY)
            setHintTextColor(TEXT_HINT)
            textSize = 15f
            isSingleLine = true
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = rounded(INPUT_BG, context.dp(10), CARD_STROKE)
            if (password) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }

        val nameInput = styledInput(initial.name, "例如：硅基流动 / 个人中转 / 本地 Ollama")
        val urlInput = styledInput(initial.baseUrl, "https://api.deepseek.com/v1")
        val keyInput = styledInput(initial.apiKey, "sk-... / AIza...", password = true)
        val modelInput = styledInput(initial.model, "点击下方按钮从 API 自动获取，或手动填写")
        val backendModelInput = styledInput(
            initial.backendModel.ifBlank { ModelChannel.DEFAULT_LIVE_BACKEND_MODEL },
            "例如：gpt-4.1-mini / gpt-6-luna",
        )
        val stepsInput = styledInput(initial.maxSteps.toString(), "25").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }

        var selectedFormat = initial.apiFormat
        val visionSwitch = Switch(context).apply {
            textSize = 14f
            setTextColor(TEXT_PRIMARY)
            isChecked = initial.sendScreenshot
        }

        val backendSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val stepsSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val formatButtons = LinkedHashMap<ApiFormat, Button>()

        fun refreshFormatUi() {
            for ((fmt, btn) in formatButtons) {
                val active = fmt == selectedFormat
                btn.setTextColor(if (active) Color.WHITE else TEXT_SECONDARY)
                btn.background = rounded(
                    if (active) (if (fmt.isLiveStream()) ACCENT_PURPLE else ACCENT_BLUE) else INPUT_BG,
                    context.dp(10),
                    if (active) (if (fmt.isLiveStream()) ACCENT_PURPLE else ACCENT_BLUE) else CARD_STROKE,
                )
            }
            backendSection.visibility = if (selectedFormat == ApiFormat.OPENAI_LIVE) View.VISIBLE else View.GONE
            stepsSection.visibility = if (selectedFormat.isLiveStream()) View.GONE else View.VISIBLE
            when (selectedFormat) {
                ApiFormat.OPENAI_LIVE -> {
                    visionSwitch.visibility = View.GONE
                }
                ApiFormat.GEMINI_LIVE, ApiFormat.QWEN_LIVE -> {
                    visionSwitch.visibility = View.VISIBLE
                    visionSwitch.text = "推送实时屏幕画面（约 1 FPS 视频帧）"
                }
                else -> {
                    visionSwitch.visibility = View.VISIBLE
                    visionSwitch.text = "发送屏幕截图（视觉模型开启，纯文本关闭）"
                }
            }
        }

        lateinit var dialogRef: AlertDialog

        if (provider?.supportsBrowserOAuth == true && onBrowserOAuth != null) {
            val oauthBtn = Button(context).apply {
                text = if (initial.apiKey.isNotBlank()) "重新通过浏览器一键登录 ${provider.title}" else "浏览器一键登录 ${provider.title}（自动填 Key）"
                isAllCaps = false
                textSize = 14f
                typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                stateListAnimator = null
                setTextColor(Color.WHITE)
                background = rounded(ACCENT_BLUE, context.dp(12))
                setOnClickListener {
                    dialogRef.dismiss()
                    onBrowserOAuth()
                }
            }
            root.addView(oauthBtn, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(46)).apply {
                bottomMargin = context.dp(8)
            })
        }

        if (provider != null && provider.endpointPresets.isNotEmpty()) {
            root.addView(fieldLabel("套餐 / 区域节点（一键切换地址）"))
            val row = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (ep in provider.endpointPresets) {
                val chip = TextView(context).apply {
                    text = ep.label
                    textSize = 12f
                    setTextColor(ACCENT_BLUE)
                    setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                    background = rounded(0xff142235.toInt(), context.dp(100), 0xff254973.toInt())
                    setOnClickListener {
                        urlInput.setText(ep.baseUrl)
                        modelInput.setText(ep.suggestedModel)
                        selectedFormat = ep.apiFormat
                        if (ep.backendModel.isNotBlank()) backendModelInput.setText(ep.backendModel)
                        refreshFormatUi()
                    }
                }
                strip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                })
            }
            row.addView(strip)
            root.addView(row, MATCH_PARENT, WRAP_CONTENT)
        }

        // Quick templates for custom channels
        if (!initial.official) {
            root.addView(fieldLabel("快捷模板（一键填充）"))
            data class CustomTpl(val label: String, val url: String, val model: String, val fmt: ApiFormat, val vision: Boolean)
            val templates = listOf(
                CustomTpl("硅基流动", "https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3", ApiFormat.OPENAI, false),
                CustomTpl("豆包 Coding Plan", "https://ark.cn-beijing.volces.com/api/coding/v3", "ark-code-latest", ApiFormat.OPENAI, true),
                CustomTpl("腾讯 TokenHub", "https://tokenhub.tencentmaas.com/v1", "deepseek-v3", ApiFormat.OPENAI, false),
                CustomTpl("Gemini Live", "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent", "gemini-live-1", ApiFormat.GEMINI_LIVE, true),
                CustomTpl("Qwen Omni Live", "wss://dashscope.aliyuncs.com/api-ws/v1/realtime", "qwen3.5-omni-plus-realtime", ApiFormat.QWEN_LIVE, true),
                CustomTpl("本地 Ollama", "http://127.0.0.1:11434/v1", "qwen2.5vl:7b", ApiFormat.OPENAI, true),
            )
            val row = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (tpl in templates) {
                val chip = TextView(context).apply {
                    text = tpl.label
                    textSize = 12f
                    setTextColor(TEXT_PRIMARY)
                    setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                    background = rounded(BADGE_BG, context.dp(100), CARD_STROKE)
                    setOnClickListener {
                        if (nameInput.text.isNullOrBlank() || nameInput.text.toString() == "自定义渠道") {
                            nameInput.setText(tpl.label)
                        }
                        urlInput.setText(tpl.url)
                        modelInput.setText(tpl.model)
                        visionSwitch.isChecked = tpl.vision
                        selectedFormat = tpl.fmt
                        refreshFormatUi()
                    }
                }
                strip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                })
            }
            row.addView(strip)
            root.addView(row, MATCH_PARENT, WRAP_CONTENT)

            root.addView(fieldLabel("渠道名称"))
            root.addView(nameInput, MATCH_PARENT, WRAP_CONTENT)
        }

        root.addView(fieldLabel("接口协议"))
        val fmtScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val fmtStrip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (fmt in ApiFormat.entries) {
            val btn = Button(context).apply {
                text = fmt.shortLabel
                isAllCaps = false
                textSize = 12.5f
                stateListAnimator = null
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                minimumWidth = 0
                minWidth = 0
                setOnClickListener {
                    selectedFormat = fmt
                    refreshFormatUi()
                }
            }
            formatButtons[fmt] = btn
            fmtStrip.addView(btn, LinearLayout.LayoutParams(WRAP_CONTENT, context.dp(36)).apply {
                marginEnd = context.dp(8)
            })
        }
        fmtScroll.addView(fmtStrip)
        root.addView(fmtScroll, MATCH_PARENT, WRAP_CONTENT)

        root.addView(fieldLabel("接口地址 (Base URL / WebSocket URL)"))
        root.addView(urlInput, MATCH_PARENT, WRAP_CONTENT)

        val keyHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(10), 0, context.dp(4))
        }
        keyHeader.addView(TextView(context).apply {
            text = "API Key"
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        keyHeader.addView(TextView(context).apply {
            text = "粘贴"
            textSize = 13f
            setTextColor(ACCENT_BLUE)
            setPadding(context.dp(8), 0, context.dp(12), 0)
            setOnClickListener {
                val cm = context.getSystemService(ClipboardManager::class.java)
                val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                if (clip.isNotEmpty()) {
                    keyInput.setText(clip)
                    keyInput.setSelection(clip.length)
                } else {
                    Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                }
            }
        })
        if (provider != null && provider.consoleUrl.isNotEmpty()) {
            keyHeader.addView(TextView(context).apply {
                text = "去官网获取 Key ›"
                textSize = 13f
                setTextColor(ACCENT_BLUE)
                setOnClickListener { onOpenUrl(Uri.parse(provider.consoleUrl)) }
            })
        }
        root.addView(keyHeader, MATCH_PARENT, WRAP_CONTENT)
        root.addView(keyInput, MATCH_PARENT, WRAP_CONTENT)

        var keyVisible = false
        val toggleKey = TextView(context).apply {
            text = "显示 API Key"
            textSize = 12f
            setTextColor(TEXT_SECONDARY)
            setPadding(context.dp(2), context.dp(6), 0, 0)
            setOnClickListener {
                keyVisible = !keyVisible
                keyInput.inputType = if (keyVisible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                keyInput.setSelection(keyInput.text.length)
                text = if (keyVisible) "隐藏 API Key" else "显示 API Key"
            }
        }
        root.addView(toggleKey)

        // ---- Model Name + Real, Prominent "从 API 获取模型列表" Button + Loaded Model Chips ----
        root.addView(fieldLabel("模型名称 (Model)"))
        root.addView(modelInput, MATCH_PARENT, WRAP_CONTENT)

        val fetchModelsBtn = Button(context).apply {
            text = "⟳  从 API 获取模型列表"
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.create(Typeface.DEFAULT, 600, false)
            stateListAnimator = null
            setTextColor(ACCENT_BLUE)
            background = rounded(0xff142235.toInt(), context.dp(10), 0xff2b598a.toInt())
        }
        root.addView(fetchModelsBtn, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(42)).apply {
            topMargin = context.dp(8)
        })

        val fetchedStatusView = TextView(context).apply {
            textSize = 12.5f
            setTextColor(TEXT_SECONDARY)
            visibility = View.GONE
            setPadding(context.dp(2), context.dp(6), context.dp(2), context.dp(2))
        }
        root.addView(fetchedStatusView, MATCH_PARENT, WRAP_CONTENT)

        val fetchedStripScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
        }
        val fetchedStrip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fetchedStripScroll.addView(fetchedStrip)
        root.addView(fetchedStripScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })

        if (provider != null && provider.suggestedModels.isNotEmpty()) {
            root.addView(fieldLabel("常用推荐模型（也可点选）"))
            val row = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (suggested in provider.suggestedModels) {
                val chip = TextView(context).apply {
                    text = suggested
                    textSize = 12f
                    setTextColor(TEXT_PRIMARY)
                    setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                    background = rounded(BADGE_BG, context.dp(100), CARD_STROKE)
                    setOnClickListener {
                        modelInput.setText(suggested)
                        modelInput.setSelection(suggested.length)
                    }
                }
                strip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                })
            }
            row.addView(strip)
            root.addView(row, MATCH_PARENT, WRAP_CONTENT)
        }

        // OpenAI GPT-Live backend delegation model selector
        backendSection.addView(fieldLabel("后端工具推理模型 (GPT-Live Delegation Model)"))
        backendSection.addView(backendModelInput, MATCH_PARENT, WRAP_CONTENT)
        val backendChipScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val backendChipStrip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (bm in listOf("gpt-4.1-mini", "gpt-6-luna", "gpt-4o-mini", "gpt-4.1")) {
            val chip = TextView(context).apply {
                text = bm
                textSize = 12f
                setTextColor(TEXT_PRIMARY)
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                background = rounded(BADGE_BG, context.dp(100), CARD_STROKE)
                setOnClickListener { backendModelInput.setText(bm) }
            }
            backendChipStrip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = context.dp(8)
            })
        }
        backendChipScroll.addView(backendChipStrip)
        backendSection.addView(backendChipScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        root.addView(backendSection, MATCH_PARENT, WRAP_CONTENT)

        root.addView(visionSwitch, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(14)
        })

        stepsSection.addView(fieldLabel("单次任务最大步数 (5-60)"))
        stepsSection.addView(stepsInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(stepsSection, MATCH_PARENT, WRAP_CONTENT)

        val testResultView = TextView(context).apply {
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
            visibility = View.GONE
            setPadding(0, context.dp(10), 0, 0)
        }
        val testButton = Button(context).apply {
            text = "测试连接"
            isAllCaps = false
            textSize = 14f
            stateListAnimator = null
            setTextColor(TEXT_PRIMARY)
            background = rounded(BADGE_BG, context.dp(10), CARD_STROKE)
        }
        root.addView(testButton, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(44)).apply {
            topMargin = context.dp(14)
        })
        root.addView(testResultView, MATCH_PARENT, WRAP_CONTENT)

        refreshFormatUi()

        fun buildChannel(): ModelChannel {
            val cleanName = if (initial.official) initial.name else nameInput.text.toString().trim().ifEmpty { "自定义渠道" }
            val steps = stepsInput.text.toString().trim().toIntOrNull() ?: ModelChannel.DEFAULT_MAX_STEPS
            return initial.copy(
                name = cleanName,
                badge = if (initial.official) initial.badge else cleanName.take(1).uppercase().ifEmpty { "M" },
                baseUrl = urlInput.text.toString().trim(),
                apiKey = keyInput.text.toString().trim(),
                model = modelInput.text.toString().trim(),
                apiFormat = selectedFormat,
                sendScreenshot = visionSwitch.isChecked,
                maxSteps = steps.coerceIn(ModelChannel.MIN_STEPS, ModelChannel.MAX_STEPS),
                backendModel = backendModelInput.text.toString().trim(),
            )
        }

        fun showModelPicker(allModels: List<String>) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(8))
            }
            val search = styledInput("", "输入关键词筛选模型…")
            val filtered = ArrayList(allModels)
            val adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, filtered)
            val listView = ListView(context).apply {
                this.adapter = adapter
                dividerHeight = 1
            }
            search.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString()?.trim()?.lowercase().orEmpty()
                    filtered.clear()
                    if (q.isEmpty()) filtered.addAll(allModels)
                    else filtered.addAll(allModels.filter { it.lowercase().contains(q) })
                    adapter.notifyDataSetChanged()
                }
            })
            box.addView(search, MATCH_PARENT, WRAP_CONTENT)
            box.addView(listView, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(340)).apply {
                topMargin = context.dp(10)
            })
            val picker = AlertDialog.Builder(context)
                .setTitle("从 API 选择模型（共 ${allModels.size} 个）")
                .setView(box)
                .setNegativeButton("关闭", null)
                .create()
            listView.setOnItemClickListener { _, _, position, _ ->
                val picked = filtered.getOrNull(position) ?: return@setOnItemClickListener
                modelInput.setText(picked)
                modelInput.setSelection(picked.length)
                picker.dismiss()
            }
            picker.show()
        }

        var loadedModels: List<String> = emptyList()

        fun renderLoadedStrip(models: List<String>, latencyMs: Long) {
            loadedModels = models
            fetchedStatusView.visibility = View.VISIBLE
            fetchedStatusView.setTextColor(DOT_GREEN)
            fetchedStatusView.text = "✓ 已从 API 加载 ${models.size} 个模型 ($latencyMs ms)，点下方标签或查看全部："
            fetchedStrip.removeAllViews()
            val allChip = TextView(context).apply {
                text = "搜索全部 (${models.size}) ›"
                textSize = 12f
                typeface = Typeface.create(Typeface.DEFAULT, 600, false)
                setTextColor(Color.WHITE)
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                background = rounded(ACCENT_BLUE, context.dp(100))
                setOnClickListener { showModelPicker(loadedModels) }
            }
            fetchedStrip.addView(allChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = context.dp(8)
            })
            for (m in models.take(15)) {
                val chip = TextView(context).apply {
                    text = m
                    textSize = 12f
                    setTextColor(DOT_GREEN)
                    setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                    background = rounded(0xff13291d.toInt(), context.dp(100), 0xff22593b.toInt())
                    setOnClickListener {
                        modelInput.setText(m)
                        modelInput.setSelection(m.length)
                    }
                }
                fetchedStrip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                })
            }
            fetchedStripScroll.visibility = View.VISIBLE
        }

        fetchModelsBtn.setOnClickListener {
            val candidate = buildChannel()
            if (candidate.apiKey.trim().isEmpty() && !candidate.isLocalHost()) {
                fetchedStatusView.visibility = View.VISIBLE
                fetchedStatusView.setTextColor(0xffff6b6b.toInt())
                fetchedStatusView.text = "请先在上方填写 API Key，再点击从 API 获取模型列表"
                return@setOnClickListener
            }
            val modelsUrl = candidate.modelsUrl()
            if (modelsUrl.isEmpty()) {
                fetchedStatusView.visibility = View.VISIBLE
                fetchedStatusView.setTextColor(0xffff6b6b.toInt())
                fetchedStatusView.text = "请先填写有效的接口地址"
                return@setOnClickListener
            }
            fetchModelsBtn.isEnabled = false
            fetchModelsBtn.text = "正在从 API 拉取模型列表…"
            fetchedStatusView.visibility = View.VISIBLE
            fetchedStatusView.setTextColor(TEXT_SECONDARY)
            fetchedStatusView.text = "请求：$modelsUrl"
            scope.launch {
                val res = withContext(Dispatchers.IO) { LlmAgentClient(candidate).use { it.fetchModels() } }
                fetchModelsBtn.isEnabled = true
                fetchModelsBtn.text = "⟳  重新从 API 获取模型列表"
                when (res) {
                    is ModelListResult.Success -> {
                        renderLoadedStrip(res.models, res.latencyMs)
                        showModelPicker(res.models)
                    }
                    is ModelListResult.Failure -> {
                        fetchedStatusView.setTextColor(0xffff6b6b.toInt())
                        fetchedStatusView.text = "获取失败：${res.message}"
                    }
                }
            }
        }

        testButton.setOnClickListener {
            val candidate = buildChannel()
            val invalid = candidate.validate()
            if (invalid != null) {
                testResultView.visibility = View.VISIBLE
                testResultView.setTextColor(0xffff6b6b.toInt())
                testResultView.text = invalid
                return@setOnClickListener
            }
            testButton.isEnabled = false
            testResultView.visibility = View.VISIBLE
            testResultView.setTextColor(TEXT_SECONDARY)
            testResultView.text = "正在测试 ${candidate.endpointUrl()} …"
            scope.launch {
                val res = withContext(Dispatchers.IO) { LlmAgentClient(candidate).use { it.testConnection() } }
                testButton.isEnabled = true
                when (res) {
                    is ConnectionTestResult.Success -> {
                        testResultView.setTextColor(DOT_GREEN)
                        testResultView.text = "连接成功 (${res.latencyMs} ms)：${res.reply}"
                    }
                    is ConnectionTestResult.Failure -> {
                        testResultView.setTextColor(0xffff6b6b.toInt())
                        testResultView.text = "连接失败：${res.message}"
                    }
                }
            }
        }

        val builder = AlertDialog.Builder(context)
            .setTitle(if (isNewCustom) "添加自定义渠道" else "${initial.name} 配置")
            .setView(scroll)
            .setPositiveButton("保存并启用", null)
            .setNegativeButton("取消", null)
        if (!initial.official && !isNewCustom && onDelete != null) {
            builder.setNeutralButton("删除渠道") { _, _ -> onDelete() }
        }
        val dialog = builder.create()
        dialogRef = dialog
        dialog.setOnDismissListener { scope.cancel() }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val candidate = buildChannel()
                val err = candidate.validate()
                if (err != null) {
                    testResultView.visibility = View.VISIBLE
                    testResultView.setTextColor(0xffff6b6b.toInt())
                    testResultView.text = err
                } else {
                    onSave(candidate)
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
        return dialog
    }
}

private fun rounded(fill: Int, radiusPx: Int, strokeColor: Int? = null): GradientDrawable =
    GradientDrawable().apply {
        cornerRadius = radiusPx.toFloat()
        setColor(fill)
        if (strokeColor != null) setStroke(1, strokeColor)
    }
