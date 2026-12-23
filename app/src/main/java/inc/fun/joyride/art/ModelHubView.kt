package inc.`fun`.joyride.art

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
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
        val side = context.dp(30)
        setPadding(side, context.dp(4), side, context.dp(24))
    }
    private val activeSummaryView = context.joyrideLabel("", 15, ink, 500).apply {
        setPadding(context.dp(16), context.dp(14), context.dp(16), context.dp(14))
        background = context.panelSurface(18)
    }
    private val continueButton = context.joyridePill(context.getString(R.string.models_continue)) { onDone() }
    private val listContainer = LinearLayout(context).apply { orientation = VERTICAL }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.BLACK)

        val header = FrameLayout(context).apply {
            setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(4))
        }
        val backBtn = context.joyrideBack(context.getString(R.string.models_back), onBack)
        val title = context.joyrideTitle(context.getString(R.string.models_title))
        header.addView(backBtn, FrameLayout.LayoutParams(context.dp(48), context.dp(48), Gravity.START or Gravity.CENTER_VERTICAL))
        header.addView(title, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        addView(header, MATCH_PARENT, WRAP_CONTENT)

        val note = context.joyrideLabel(context.getString(R.string.models_note))
        content.addView(note, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(8)
            bottomMargin = context.dp(16)
        })
        content.addView(activeSummaryView, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = context.dp(20)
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
            context.getString(R.string.models_active, state.activeSummary(chatSignedIn))
        } else {
            context.getString(R.string.models_pick_hint)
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
                accentTag = context.getString(R.string.models_live_tag),
            )
        )
        val liveCard = cardContainer()
        val skydiveActive = chatSignedIn && state.isSkydiveActive()
        val chatSub = when {
            chatSigningIn -> context.getString(R.string.models_chatgpt_signing)
            chatSignedIn && skydiveActive -> context.getString(R.string.models_chatgpt_active)
            chatSignedIn -> context.getString(R.string.models_chatgpt_signed_in)
            else -> context.getString(R.string.models_chatgpt_idle)
        }
        liveCard.addView(
            providerRow(
                badge = "G",
                title = "ChatGPT Skydive",
                subtitle = chatSub,
                connected = chatSignedIn,
                active = skydiveActive,
                actionPill = if (chatSignedIn) null else (
                    if (chatSigningIn) context.getString(R.string.models_logging_in)
                    else context.getString(R.string.models_login)
                    ),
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
                "${if (active) context.getString(R.string.models_in_use) else context.getString(R.string.models_configured)}${channel.model}"
            } else {
                provider?.subtitle ?: context.getString(R.string.models_configured_live)
            }
            liveCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
                    actionPill = if (configured) null else context.getString(R.string.models_configure),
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
                isOpenRouter && openRouterSigningIn -> context.getString(R.string.models_openrouter_signing)
                configured -> {
                    val mode = context.getString(
                        if (channel.sendScreenshot) R.string.models_mode_vision else R.string.models_mode_tree
                    )
                    "${if (active) context.getString(R.string.models_in_use) else context.getString(R.string.models_configured)}${channel.model} ($mode)"
                }
                else -> provider?.subtitle ?: context.getString(R.string.models_configured_key)
            }
            val pill = when {
                configured -> null
                isOpenRouter -> if (openRouterSigningIn) context.getString(R.string.models_logging_in)
                else context.getString(R.string.models_login)
                else -> context.getString(R.string.models_configure)
            }
            visionCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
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
                val mode = context.getString(
                    if (channel.sendScreenshot) R.string.models_mode_vision else R.string.models_mode_tree
                )
                "${if (active) context.getString(R.string.models_in_use) else context.getString(R.string.models_configured)}${channel.model} ($mode)"
            } else {
                provider?.subtitle ?: context.getString(R.string.models_fill_key)
            }
            textCard.addView(
                providerRow(
                    badge = channel.badge,
                    title = channel.name,
                    subtitle = sub,
                    connected = configured,
                    active = active,
                    actionPill = if (configured) null else context.getString(R.string.models_configure),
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
                context.getString(R.string.models_custom_section),
                context.getString(R.string.models_custom_section_detail),
            )
        )
        val customCard = cardContainer()
        val customs = state.customChannels()
        customs.forEach { channel ->
            val configured = channel.isConfigured()
            val active = configured && !state.isSkydiveActive() && state.activeChannelId == channel.id
            val proto = channel.apiFormat.shortLabel
            val mode = context.getString(
                when {
                    channel.isLiveStream() -> R.string.models_mode_live
                    channel.sendScreenshot -> R.string.models_mode_vision
                    else -> R.string.models_mode_tree
                }
            )
            val sub = "${if (active) context.getString(R.string.models_in_use) else ""}$proto · ${channel.model} ($mode)"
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

    private fun sectionHeader(title: String, subtitle: String, accentTag: String? = null): LinearLayout =
        LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(4), 0, context.dp(4), context.dp(8))
            val topRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(context.joyrideLabel(title, 15, ink, 600, Gravity.START))
            if (accentTag != null) {
                topRow.addView(context.joyrideCompactPill(accentTag, primary = true), LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginStart = context.dp(8)
                })
            }
            addView(topRow, MATCH_PARENT, WRAP_CONTENT)
            addView(context.joyrideLabel(subtitle, 13, muted, 500, Gravity.START), LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = context.dp(2)
            })
        }

    private fun cardContainer() = LinearLayout(context).apply {
        orientation = VERTICAL
        background = context.panelSurface(18)
    }

    private fun divider() = View(context).apply {
        setBackgroundColor(0x14FFFFFF)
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
            setPadding(context.dp(16), context.dp(13), context.dp(16), context.dp(13))
            minimumHeight = context.dp(68)
            setOnClickListener { onRowClick() }

            val avatar = TextView(context).apply {
                text = badge
                textSize = 16f
                includeFontPadding = false
                typeface = Typeface.create(Typeface.DEFAULT, 700, false)
                setTextColor(if (active) Color.BLACK else ink)
                gravity = Gravity.CENTER
                background = roundedFill(if (active) Color.WHITE else secondaryFill, context.dp(20))
            }
            addView(avatar, LayoutParams(context.dp(40), context.dp(40)))

            val labels = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(context.dp(14), 0, context.dp(10), 0)
            }
            labels.addView(context.joyrideLabel(title, 16, ink, 600, Gravity.START).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            labels.addView(context.joyrideLabel(subtitle, 13, if (active) link else muted, 500, Gravity.START).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) })
            addView(labels, LayoutParams(0, WRAP_CONTENT, 1f))

            if (actionPill != null) {
                addView(context.joyrideCompactPill(actionPill, primary = false, tap = onRowClick), WRAP_CONTENT, WRAP_CONTENT)
            } else {
                if (onQuickSelect != null) {
                    addView(
                        context.joyrideCompactPill(context.getString(R.string.models_enable), primary = false, tap = onQuickSelect),
                        LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = context.dp(10) },
                    )
                }
                val chevron = TextView(context).apply {
                    text = "›"
                    textSize = 20f
                    setTextColor(if (connected) muted else placeholder)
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
                setTextColor(ink)
                gravity = Gravity.CENTER
            }
            addView(plus, LayoutParams(context.dp(40), context.dp(40)))

            val labels = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(context.dp(14), 0, context.dp(8), 0)
            }
            labels.addView(context.joyrideLabel(context.getString(R.string.models_add_channel), 16, ink, 600, Gravity.START))
            labels.addView(
                context.joyrideLabel(context.getString(R.string.models_add_channel_detail), 13, muted, 500, Gravity.START).apply {
                    maxLines = 2
                },
                LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(2) },
            )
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

        fun fieldLabel(text: String) = context.joyrideLabel(text, 13, muted, 500, Gravity.START).apply {
            setPadding(0, context.dp(10), 0, context.dp(4))
        }

        fun styledInput(initialText: String, hintText: String, password: Boolean = false) =
            context.joyrideField(initialText, hintText, password)

        val nameInput = styledInput(initial.name, context.getString(R.string.editor_channel_name_hint))
        val urlInput = styledInput(initial.baseUrl, "https://api.deepseek.com/v1")
        val keyInput = styledInput(initial.apiKey, "sk-... / AIza...", password = true)
        val modelInput = styledInput(initial.model, context.getString(R.string.editor_model_hint))
        val backendModelInput = styledInput(
            initial.backendModel.ifBlank { ModelChannel.DEFAULT_LIVE_BACKEND_MODEL },
            context.getString(R.string.editor_backend_hint),
        )
        val stepsInput = styledInput(initial.maxSteps.toString(), "25").apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }

        var selectedFormat = initial.apiFormat
        val visionSwitch = Switch(context).apply {
            textSize = 14f
            setTextColor(ink)
            isChecked = initial.sendScreenshot
        }

        val backendSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val stepsSection = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val formatButtons = LinkedHashMap<ApiFormat, TextView>()

        fun refreshFormatUi() {
            for ((fmt, chip) in formatButtons) {
                val active = fmt == selectedFormat
                chip.setTextColor(if (active) Color.BLACK else ink)
                chip.background = roundedFill(if (active) Color.WHITE else secondaryFill, context.dp(100))
            }
            backendSection.visibility = if (selectedFormat == ApiFormat.OPENAI_LIVE) View.VISIBLE else View.GONE
            stepsSection.visibility = if (selectedFormat.isLiveStream()) View.GONE else View.VISIBLE
            when (selectedFormat) {
                ApiFormat.OPENAI_LIVE -> {
                    visionSwitch.visibility = View.GONE
                }
                ApiFormat.GEMINI_LIVE, ApiFormat.QWEN_LIVE -> {
                    visionSwitch.visibility = View.VISIBLE
                    visionSwitch.text = context.getString(R.string.editor_push_frames)
                }
                else -> {
                    visionSwitch.visibility = View.VISIBLE
                    visionSwitch.text = context.getString(R.string.editor_send_screenshot)
                }
            }
        }

        lateinit var dialogRef: AlertDialog

        if (provider?.supportsBrowserOAuth == true && onBrowserOAuth != null) {
            val oauthBtn = context.joyridePill(
                context.getString(
                    if (initial.apiKey.isNotBlank()) R.string.editor_oauth_again else R.string.editor_oauth,
                    provider.title,
                )
            ) {
                dialogRef.dismiss()
                onBrowserOAuth()
            }
            root.addView(oauthBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = context.dp(8)
            })
        }

        if (provider != null && provider.endpointPresets.isNotEmpty()) {
            root.addView(fieldLabel(context.getString(R.string.editor_presets)))
            val row = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (ep in provider.endpointPresets) {
                val chip = context.joyrideChip(ep.label) {
                    urlInput.setText(ep.baseUrl)
                    modelInput.setText(ep.suggestedModel)
                    selectedFormat = ep.apiFormat
                    if (ep.backendModel.isNotBlank()) backendModelInput.setText(ep.backendModel)
                    refreshFormatUi()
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
            root.addView(fieldLabel(context.getString(R.string.editor_templates)))
            data class CustomTpl(val label: String, val url: String, val model: String, val fmt: ApiFormat, val vision: Boolean)
            val templates = listOf(
                CustomTpl(context.getString(R.string.editor_tpl_siliconflow), "https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3", ApiFormat.OPENAI, false),
                CustomTpl(context.getString(R.string.editor_tpl_doubao), "https://ark.cn-beijing.volces.com/api/coding/v3", "ark-code-latest", ApiFormat.OPENAI, true),
                CustomTpl(context.getString(R.string.editor_tpl_tokenhub), "https://tokenhub.tencentmaas.com/v1", "deepseek-v3", ApiFormat.OPENAI, false),
                CustomTpl(context.getString(R.string.editor_tpl_gemini_live), "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent", "gemini-live-1", ApiFormat.GEMINI_LIVE, true),
                CustomTpl(context.getString(R.string.editor_tpl_qwen_live), "wss://dashscope.aliyuncs.com/api-ws/v1/realtime", "qwen3.5-omni-plus-realtime", ApiFormat.QWEN_LIVE, true),
                CustomTpl(context.getString(R.string.editor_tpl_ollama), "http://127.0.0.1:11434/v1", "qwen2.5vl:7b", ApiFormat.OPENAI, true),
            )
            val row = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (tpl in templates) {
                val chip = context.joyrideChip(tpl.label) {
                    if (nameInput.text.isNullOrBlank() || nameInput.text.toString() == "自定义渠道") {
                        nameInput.setText(tpl.label)
                    }
                    urlInput.setText(tpl.url)
                    modelInput.setText(tpl.model)
                    visionSwitch.isChecked = tpl.vision
                    selectedFormat = tpl.fmt
                    refreshFormatUi()
                }
                strip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                })
            }
            row.addView(strip)
            root.addView(row, MATCH_PARENT, WRAP_CONTENT)

            root.addView(fieldLabel(context.getString(R.string.editor_channel_name)))
            root.addView(nameInput, MATCH_PARENT, WRAP_CONTENT)
        }

        root.addView(fieldLabel(context.getString(R.string.editor_protocol)))
        val fmtScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val fmtStrip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (fmt in ApiFormat.entries) {
            val chip = context.joyrideChip(fmt.shortLabel) {
                selectedFormat = fmt
                refreshFormatUi()
            }
            formatButtons[fmt] = chip
            fmtStrip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = context.dp(8)
            })
        }
        fmtScroll.addView(fmtStrip)
        root.addView(fmtScroll, MATCH_PARENT, WRAP_CONTENT)

        root.addView(fieldLabel(context.getString(R.string.editor_base_url)))
        root.addView(urlInput, MATCH_PARENT, WRAP_CONTENT)

        val keyHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dp(10), 0, context.dp(4))
        }
        keyHeader.addView(context.joyrideLabel(context.getString(R.string.editor_api_key), 13, muted, 500, Gravity.START), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        keyHeader.addView(context.joyrideLabel(context.getString(R.string.editor_paste), 13, link, 600, Gravity.START).apply {
            setPadding(context.dp(8), 0, context.dp(12), 0)
            setOnClickListener {
                val cm = context.getSystemService(ClipboardManager::class.java)
                val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                if (clip.isNotEmpty()) {
                    keyInput.setText(clip)
                    keyInput.setSelection(clip.length)
                } else {
                    Toast.makeText(context, context.getString(R.string.editor_clipboard_empty), Toast.LENGTH_SHORT).show()
                }
            }
        })
        if (provider != null && provider.consoleUrl.isNotEmpty()) {
            keyHeader.addView(context.joyrideLabel(context.getString(R.string.editor_get_key), 13, link, 600, Gravity.START).apply {
                setOnClickListener { onOpenUrl(Uri.parse(provider.consoleUrl)) }
            })
        }
        root.addView(keyHeader, MATCH_PARENT, WRAP_CONTENT)
        root.addView(keyInput, MATCH_PARENT, WRAP_CONTENT)

        var keyVisible = false
        val toggleKey = context.joyrideLabel(context.getString(R.string.editor_show_key), 13, muted, 500, Gravity.START).apply {
            setPadding(context.dp(2), context.dp(6), 0, 0)
            setOnClickListener {
                keyVisible = !keyVisible
                keyInput.inputType = if (keyVisible) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                keyInput.setSelection(keyInput.text.length)
                text = context.getString(if (keyVisible) R.string.editor_hide_key else R.string.editor_show_key)
            }
        }
        root.addView(toggleKey)

        // ---- Model Name + Real, Prominent "从接口获取模型列表" Button + Loaded Model Chips ----
        root.addView(fieldLabel(context.getString(R.string.editor_model)))
        root.addView(modelInput, MATCH_PARENT, WRAP_CONTENT)

        val fetchModelsBtn = context.joyridePill(context.getString(R.string.editor_fetch_models), primary = false) {}
        root.addView(fetchModelsBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = context.dp(8)
        })

        val fetchedStatusView = context.joyrideLabel("", 13, muted, 500, Gravity.START).apply {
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
            root.addView(fieldLabel(context.getString(R.string.editor_suggested_models)))
            val row = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
            val strip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (suggested in provider.suggestedModels) {
                val chip = context.joyrideChip(suggested) {
                    modelInput.setText(suggested)
                    modelInput.setSelection(suggested.length)
                }
                strip.addView(chip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginEnd = context.dp(8)
                })
            }
            row.addView(strip)
            root.addView(row, MATCH_PARENT, WRAP_CONTENT)
        }

        // OpenAI GPT-Live backend delegation model selector
        backendSection.addView(fieldLabel(context.getString(R.string.editor_backend_model)))
        backendSection.addView(backendModelInput, MATCH_PARENT, WRAP_CONTENT)
        val backendChipScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val backendChipStrip = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (bm in listOf("gpt-4.1-mini", "gpt-6-luna", "gpt-4o-mini", "gpt-4.1")) {
            val chip = context.joyrideChip(bm) { backendModelInput.setText(bm) }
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

        stepsSection.addView(fieldLabel(context.getString(R.string.editor_max_steps)))
        stepsSection.addView(stepsInput, MATCH_PARENT, WRAP_CONTENT)
        root.addView(stepsSection, MATCH_PARENT, WRAP_CONTENT)

        val testResultView = context.joyrideLabel("", 13, muted, 500, Gravity.START).apply {
            visibility = View.GONE
            setPadding(0, context.dp(10), 0, 0)
        }
        val testButton = context.joyridePill(context.getString(R.string.editor_test), primary = false) {}
        root.addView(testButton, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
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
            val search = styledInput("", context.getString(R.string.editor_filter_models))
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
                .setTitle(context.getString(R.string.editor_pick_model_title, allModels.size))
                .setView(box)
                .setNegativeButton(context.getString(R.string.editor_close), null)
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
            fetchedStatusView.setTextColor(success)
            fetchedStatusView.text = context.getString(R.string.editor_models_loaded, models.size, latencyMs)
            fetchedStrip.removeAllViews()
            val allChip = context.joyrideChip(context.getString(R.string.editor_search_models, models.size), selected = true) {
                showModelPicker(loadedModels)
            }
            fetchedStrip.addView(allChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = context.dp(8)
            })
            for (m in models.take(15)) {
                val chip = context.joyrideChip(m) {
                    modelInput.setText(m)
                    modelInput.setSelection(m.length)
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
                fetchedStatusView.setTextColor(danger)
                fetchedStatusView.text = context.getString(R.string.editor_need_key)
                return@setOnClickListener
            }
            val modelsUrl = candidate.modelsUrl()
            if (modelsUrl.isEmpty()) {
                fetchedStatusView.visibility = View.VISIBLE
                fetchedStatusView.setTextColor(danger)
                fetchedStatusView.text = context.getString(R.string.editor_need_url)
                return@setOnClickListener
            }
            fetchModelsBtn.isEnabled = false
            fetchModelsBtn.text = context.getString(R.string.editor_fetching_models)
            fetchedStatusView.visibility = View.VISIBLE
            fetchedStatusView.setTextColor(muted)
            fetchedStatusView.text = context.getString(R.string.editor_requesting, modelsUrl)
            scope.launch {
                val res = withContext(Dispatchers.IO) { LlmAgentClient(candidate).use { it.fetchModels() } }
                fetchModelsBtn.isEnabled = true
                fetchModelsBtn.text = context.getString(R.string.editor_refetch_models)
                when (res) {
                    is ModelListResult.Success -> {
                        renderLoadedStrip(res.models, res.latencyMs)
                        showModelPicker(res.models)
                    }
                    is ModelListResult.Failure -> {
                        fetchedStatusView.setTextColor(danger)
                        fetchedStatusView.text = context.getString(R.string.editor_models_failed, res.message)
                    }
                }
            }
        }

        testButton.setOnClickListener {
            val candidate = buildChannel()
            val invalid = candidate.validate()
            if (invalid != null) {
                testResultView.visibility = View.VISIBLE
                testResultView.setTextColor(danger)
                testResultView.text = invalid
                return@setOnClickListener
            }
            testButton.isEnabled = false
            testResultView.visibility = View.VISIBLE
            testResultView.setTextColor(muted)
            testResultView.text = context.getString(R.string.editor_testing, candidate.endpointUrl())
            scope.launch {
                val res = withContext(Dispatchers.IO) { LlmAgentClient(candidate).use { it.testConnection() } }
                testButton.isEnabled = true
                when (res) {
                    is ConnectionTestResult.Success -> {
                        testResultView.setTextColor(success)
                        testResultView.text = context.getString(R.string.editor_test_ok, res.latencyMs, res.reply)
                    }
                    is ConnectionTestResult.Failure -> {
                        testResultView.setTextColor(danger)
                        testResultView.text = context.getString(R.string.editor_test_fail, res.message)
                    }
                }
            }
        }

        val builder = AlertDialog.Builder(context)
            .setTitle(
                if (isNewCustom) context.getString(R.string.editor_add_title)
                else context.getString(R.string.editor_config_title, initial.name)
            )
            .setView(scroll)
            .setPositiveButton(context.getString(R.string.editor_save), null)
            .setNegativeButton(context.getString(R.string.editor_cancel), null)
        if (!initial.official && !isNewCustom && onDelete != null) {
            builder.setNeutralButton(context.getString(R.string.editor_delete)) { _, _ -> onDelete() }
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
                    testResultView.setTextColor(danger)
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
