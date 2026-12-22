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
private const val DOT_GREEN = 0xff28c76f.toInt()
private const val DOT_GRAY = 0xff63636e.toInt()
private const val INPUT_BG = 0xff1f1f26.toInt()

/**
 * Grouped "模型" (Models) management screen modeled on a clean channel hub:
 * - 官方 / 套餐 API (DeepSeek / 豆包火山方舟 / WorkBuddy 腾讯 TokenHub / OpenAI / Gemini / Claude)
 * - 订阅 / 一键登录 (ChatGPT Skydive OAuth + OpenRouter PKCE OAuth)
 * - 自定义 (+ 添加渠道 for OpenAI / Anthropic compatible gateways)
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

        // Header bar: circular back button + centered "模型" title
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
            text = "保存在当前设备加密存储，仅影响新任务的模型选择。\n所有渠道独立保存，随时可一键切换。"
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
            "请任选下方渠道登录或配置（支持 DeepSeek、豆包、WorkBuddy 套餐、OpenRouter 一键登录等）"
        }
        continueButton.isEnabled = ready
        continueButton.alpha = if (ready) 1f else 0.45f
        continueButton.visibility = if (onboarding) VISIBLE else GONE

        listContainer.removeAllViews()

        // Section 1: 订阅 / 浏览器一键登录
        listContainer.addView(sectionHeader("订阅与一键登录"))
        val subCard = cardContainer()
        val skydiveActive = chatSignedIn && state.isSkydiveActive()
        val chatSub = when {
            chatSigningIn -> "正在浏览器登录 ChatGPT…"
            chatSignedIn && skydiveActive -> "使用中 · Skydive 官方实时控屏"
            chatSignedIn -> "已登录 · 点击切换或管理"
            else -> "ChatGPT Pro 官方订阅实时控屏"
        }
        subCard.addView(
            providerRow(
                badge = "G",
                title = "ChatGPT",
                subtitle = chatSub,
                connected = chatSignedIn,
                active = skydiveActive,
                actionPill = if (chatSignedIn) null else (if (chatSigningIn) "登录中" else "登录"),
                onRowClick = {
                    if (chatSignedIn) onChatGptManage() else onChatGptLogin()
                },
                onQuickSelect = if (chatSignedIn && !skydiveActive) ({
                    onActivateChannel(ModelHubState.SKYDIVE_CHANNEL_ID)
                }) else null,
            )
        )
        subCard.addView(divider())
        val orChannel = state.channelById(OfficialProvider.OPENROUTER.channelId)
            ?: OfficialProvider.OPENROUTER.defaultChannel()
        val orConfigured = orChannel.isConfigured()
        val orActive = orConfigured && !state.isSkydiveActive() && state.activeChannelId == orChannel.id
        val orSub = when {
            openRouterSigningIn -> "正在浏览器授权 OpenRouter…"
            orConfigured -> "${if (orActive) "使用中 · " else "已登录 · "}${orChannel.model}"
            else -> "官方 OAuth 一键登录 · 聚合 DeepSeek / Claude / GPT / Gemini"
        }
        subCard.addView(
            providerRow(
                badge = "R",
                title = "OpenRouter",
                subtitle = orSub,
                connected = orConfigured,
                active = orActive,
                actionPill = if (orConfigured) null else (if (openRouterSigningIn) "登录中" else "登录"),
                onRowClick = {
                    if (orConfigured) onOpenChannel(orChannel, OfficialProvider.OPENROUTER)
                    else onOpenRouterLogin()
                },
                onQuickSelect = if (orConfigured && !orActive) ({
                    onActivateChannel(orChannel.id)
                }) else null,
            )
        )
        listContainer.addView(subCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = context.dp(18)
        })

        // Section 2: 官方 / 套餐 API
        listContainer.addView(sectionHeader("官方与套餐 API"))
        val officialCard = cardContainer()
        val apiOfficials = state.officialChannels().filter { it.id != OfficialProvider.OPENROUTER.channelId }
        apiOfficials.forEachIndexed { idx, channel ->
            val provider = OfficialProvider.fromChannelId(channel.id)
            val configured = channel.isConfigured()
            val active = configured && !state.isSkydiveActive() && state.activeChannelId == channel.id
            val sub = if (configured) {
                val mode = if (channel.sendScreenshot) "视觉" else "控件树"
                "${if (active) "使用中 · " else "已配置 · "}${channel.model} ($mode)"
            } else {
                provider?.subtitle ?: "点击填入 API Key"
            }
            officialCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
                    actionPill = if (configured) null else "配置",
                    onRowClick = { onOpenChannel(channel, provider) },
                    onQuickSelect = if (configured && !active) ({ onActivateChannel(channel.id) }) else null,
                )
            )
            if (idx < apiOfficials.lastIndex) officialCard.addView(divider())
        }
        listContainer.addView(officialCard, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = context.dp(18)
        })

        // Section 3: 自定义
        listContainer.addView(sectionHeader("自定义"))
        val customCard = cardContainer()
        val customs = state.customChannels()
        customs.forEach { channel ->
            val configured = channel.isConfigured()
            val active = configured && !state.isSkydiveActive() && state.activeChannelId == channel.id
            val proto = if (channel.apiFormat == ApiFormat.ANTHROPIC) "Anthropic" else "OpenAI"
            val mode = if (channel.sendScreenshot) "视觉" else "控件树"
            val sub = "${if (active) "使用中 · " else ""}$proto · ${channel.model} ($mode)"
            customCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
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

    private fun sectionHeader(title: String) = TextView(context).apply {
        text = title
        textSize = 14f
        setTextColor(TEXT_SECONDARY)
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setPadding(context.dp(4), 0, context.dp(4), context.dp(8))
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
        actionPill: String?,
        onRowClick: () -> Unit,
        onQuickSelect: (() -> Unit)?,
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
            minimumHeight = context.dp(68)
            setOnClickListener { onRowClick() }

            val avatar = TextView(context).apply {
                text = badge
                textSize = 16f
                typeface = Typeface.create(Typeface.DEFAULT, 700, false)
                setTextColor(if (active) Color.WHITE else TEXT_PRIMARY)
                gravity = Gravity.CENTER
                background = rounded(if (active) ACCENT_BLUE else BADGE_BG, context.dp(20))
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
                textSize = 13f
                setTextColor(if (active) ACCENT_BLUE else TEXT_SECONDARY)
                maxLines = 1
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
                text = "OpenAI、Anthropic 兼容的服务（反重力 / WorkBuddy / 中转等）"
                textSize = 13f
                setTextColor(TEXT_SECONDARY)
                maxLines = 2
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
            addView(labels, LayoutParams(0, WRAP_CONTENT, 1f))
        }
    }
}

/** Modal editor for configuring any official or custom OpenAI/Anthropic channel with live connection test. */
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

        val nameInput = styledInput(initial.name, "例如：反重力代理 / WorkBuddy / 硅基流动")
        val urlInput = styledInput(initial.baseUrl, "https://api.deepseek.com/v1")
        val keyInput = styledInput(initial.apiKey, "sk-...", password = true)
        val modelInput = styledInput(initial.model, "例如：deepseek-chat / doubao-seed-2.0-lite")
        val stepsInput = styledInput(initial.maxSteps.toString(), "25").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }

        var selectedFormat = initial.apiFormat
        val visionSwitch = Switch(context).apply {
            text = "发送屏幕截图（视觉模型开启，DeepSeek 纯文本关闭）"
            textSize = 14f
            setTextColor(TEXT_PRIMARY)
            isChecked = initial.sendScreenshot
        }

        val openAiFormatBtn = Button(context)
        val anthropicFormatBtn = Button(context)
        fun refreshFormatButtons() {
            fun styleBtn(btn: Button, active: Boolean, label: String) {
                btn.text = label
                btn.isAllCaps = false
                btn.textSize = 13f
                btn.stateListAnimator = null
                btn.setTextColor(if (active) Color.WHITE else TEXT_SECONDARY)
                btn.background = rounded(
                    if (active) ACCENT_BLUE else INPUT_BG,
                    context.dp(10),
                    if (active) ACCENT_BLUE else CARD_STROKE,
                )
            }
            styleBtn(openAiFormatBtn, selectedFormat == ApiFormat.OPENAI, "OpenAI 兼容")
            styleBtn(anthropicFormatBtn, selectedFormat == ApiFormat.ANTHROPIC, "Anthropic 原生")
        }
        openAiFormatBtn.setOnClickListener { selectedFormat = ApiFormat.OPENAI; refreshFormatButtons() }
        anthropicFormatBtn.setOnClickListener { selectedFormat = ApiFormat.ANTHROPIC; refreshFormatButtons() }
        refreshFormatButtons()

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
            root.addView(fieldLabel("套餐 / 接入模式（一键切换地址）"))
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
                        refreshFormatButtons()
                    }
                }
                strip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                })
            }
            row.addView(strip)
            root.addView(row, MATCH_PARENT, WRAP_CONTENT)
        }

        // Quick template bar for custom channels or model chips for official providers
        if (!initial.official) {
            root.addView(fieldLabel("快捷模板（一键填充）"))
            val templates = listOf(
                Triple("豆包 Coding Plan", "https://ark.cn-beijing.volces.com/api/coding/v3", "ark-code-latest" to true),
                Triple("腾讯 TokenHub", "https://tokenhub.tencentmaas.com/v1", "deepseek-v3" to false),
                Triple("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat" to false),
                Triple("硅基流动", "https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3" to false),
                Triple("OpenRouter", "https://openrouter.ai/api/v1", "google/gemini-2.5-flash" to true),
                Triple("本地 Ollama", "http://127.0.0.1:11434/v1", "qwen2.5vl:7b" to true),
            )
            val row = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for ((label, url, modelPair) in templates) {
                val chip = TextView(context).apply {
                    text = label
                    textSize = 12f
                    setTextColor(TEXT_PRIMARY)
                    setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                    background = rounded(BADGE_BG, context.dp(100), CARD_STROKE)
                    setOnClickListener {
                        if (nameInput.text.isNullOrBlank() || nameInput.text.toString() == "自定义渠道") {
                            nameInput.setText(label)
                        }
                        urlInput.setText(url)
                        modelInput.setText(modelPair.first)
                        visionSwitch.isChecked = modelPair.second
                        selectedFormat = ApiFormat.OPENAI
                        refreshFormatButtons()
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
        } else if (provider != null && provider.suggestedModels.isNotEmpty()) {
            root.addView(fieldLabel("快捷切换模型"))
            val row = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (suggested in provider.suggestedModels) {
                val chip = TextView(context).apply {
                    text = suggested
                    textSize = 12f
                    setTextColor(TEXT_PRIMARY)
                    setPadding(context.dp(12), context.dp(7), context.dp(12), context.dp(7))
                    background = rounded(BADGE_BG, context.dp(100), CARD_STROKE)
                    setOnClickListener { modelInput.setText(suggested) }
                }
                strip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                })
            }
            row.addView(strip)
            root.addView(row, MATCH_PARENT, WRAP_CONTENT)
        }

        root.addView(fieldLabel("接口协议"))
        val formatRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        formatRow.addView(openAiFormatBtn, LinearLayout.LayoutParams(0, context.dp(40), 1f).apply { marginEnd = context.dp(8) })
        formatRow.addView(anthropicFormatBtn, LinearLayout.LayoutParams(0, context.dp(40), 1f))
        root.addView(formatRow, MATCH_PARENT, WRAP_CONTENT)

        root.addView(fieldLabel("Base URL（接口地址）"))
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

        val modelHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(10), 0, context.dp(4))
        }
        modelHeader.addView(TextView(context).apply {
            text = "模型名称 (Model)"
            textSize = 13f
            setTextColor(TEXT_SECONDARY)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val fetchModelsBtn = TextView(context).apply {
            text = "拉取列表 ›"
            textSize = 13f
            setTextColor(ACCENT_BLUE)
        }
        modelHeader.addView(fetchModelsBtn)
        root.addView(modelHeader, MATCH_PARENT, WRAP_CONTENT)
        root.addView(modelInput, MATCH_PARENT, WRAP_CONTENT)

        root.addView(visionSwitch, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(14)
        })

        root.addView(fieldLabel("单次任务最大步数 (5-60)"))
        root.addView(stepsInput, MATCH_PARENT, WRAP_CONTENT)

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
            )
        }

        fun showModelPicker(allModels: List<String>) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(8))
            }
            val search = styledInput("", "筛选模型名称…")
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
                .setTitle("选择模型（共 ${allModels.size} 个）")
                .setView(box)
                .setNegativeButton("取消", null)
                .create()
            listView.setOnItemClickListener { _, _, position, _ ->
                val picked = filtered.getOrNull(position) ?: return@setOnItemClickListener
                modelInput.setText(picked)
                modelInput.setSelection(picked.length)
                picker.dismiss()
            }
            picker.show()
        }

        fetchModelsBtn.setOnClickListener {
            val candidate = buildChannel()
            fetchModelsBtn.isEnabled = false
            fetchModelsBtn.text = "拉取中…"
            testResultView.visibility = View.VISIBLE
            testResultView.setTextColor(TEXT_SECONDARY)
            testResultView.text = "正在拉取 ${candidate.modelsUrl()} …"
            scope.launch {
                val res = withContext(Dispatchers.IO) { LlmAgentClient(candidate).use { it.fetchModels() } }
                fetchModelsBtn.isEnabled = true
                fetchModelsBtn.text = "拉取列表 ›"
                when (res) {
                    is ModelListResult.Success -> {
                        testResultView.setTextColor(DOT_GREEN)
                        testResultView.text = "拉取成功，共 ${res.models.size} 个模型 (${res.latencyMs} ms)"
                        showModelPicker(res.models)
                    }
                    is ModelListResult.Failure -> {
                        testResultView.setTextColor(0xffff6b6b.toInt())
                        testResultView.text = "拉取失败：${res.message}"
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
