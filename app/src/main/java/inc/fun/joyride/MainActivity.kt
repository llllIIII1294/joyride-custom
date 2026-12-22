package inc.`fun`.joyride

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.*
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import inc.`fun`.joyride.art.*
import inc.`fun`.joyride.skydive.SkydiveForeground
import inc.`fun`.joyride.skydive.SkydiveWindows
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.net.UnknownHostException

class MainActivity : ComponentActivity() {
    // Only the state-checked loopback request can authenticate the user.
    private val authTab = AuthTabIntent.registerActivityResultLauncher(this) { result ->
        if (result.resultCode == AuthTabIntent.RESULT_CANCELED) cancelCallback?.invoke()
    }
    private enum class Page { WELCOME, SIGN_IN, MODELS, ACCESS, HOME }
    private val login by lazy { ChatLogin(applicationContext) }
    private val models by lazy { ModelConfigStore(applicationContext) }
    private val historyStore by lazy { TaskHistoryStore(applicationContext) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = SkydiveForeground.active != null
    private val connected get() = SkydiveWindows.instance != null
    private val controls by lazy { ComponentName(this, SkydiveWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    // A service can still be enabled while Android is rebinding it after an update.
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }
    private lateinit var container: ScrollView
    private lateinit var pages: FrameLayout
    private val current get() = pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private var awaitingLogin = false
    private var modelsFromHome = false
    private enum class AccessStep { INTRO, GUIDE, RETRY }
    private var accessStep = AccessStep.INTRO
    private var accessDenied = false
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var pendingCustomTask: String? = null
    private var pendingLiveStream = false
    private var pendingLiveTask = ""
    private var pendingSpeechAutoRun = true
    private var voiceHint = ""
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null
    private var voiceInput: VoiceTaskInput? = null

    private fun hubState(): ModelHubState = models.load()
    private fun hasReadyEngine(): Boolean = hubState().hasAnyReadyEngine(login.signedIn)
    private fun activeEngineMode(): EngineMode = hubState().activeMode(login.signedIn)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        voiceInput = VoiceTaskInput(
            context = this,
            onState = { _, hint ->
                voiceHint = hint
                refresh()
            },
            onPartial = { partial ->
                (current as? HomeView)?.setTaskText(partial)
            },
            onResult = { text, autoRun ->
                voiceHint = ""
                (current as? HomeView)?.setTaskText(text)
                if (autoRun) startActiveTask(text) else refresh()
            },
            onFallbackIntent = { intent, autoRun ->
                pendingSpeechAutoRun = autoRun
                try {
                    startActivityForResult(intent, SPEECH_DIALOG)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, "未检测到系统语音识别服务，请直接输入文字", Toast.LENGTH_LONG).show()
                }
            },
            onError = { err ->
                voiceHint = ""
                message = err
                refresh()
            },
        )
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(520)) / 2).coerceAtLeast(0)
                v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
                insets
            }
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        setContentView(container)
        unwrapped = state?.getBoolean("unwrapped") == true
        awaitingLogin = state?.getBoolean("awaitingLogin") ?: signing
        modelsFromHome = state?.getBoolean("modelsFromHome") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        pendingCustomTask = state?.getString("pendingCustomTask")
        pendingLiveStream = state?.getBoolean("pendingLiveStream") == true
        pendingLiveTask = state?.getString("pendingLiveTask").orEmpty()
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        accessDenied = state?.getBoolean("accessDenied") == true
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)
        show(when {
            live -> Page.HOME
            saved != null -> saved
            !setup.getBoolean("welcomed", false) -> Page.WELCOME
            !hasReadyEngine() -> Page.SIGN_IN
            !setup.getBoolean("finished", false) -> Page.ACCESS
            else -> Page.HOME
        })
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putBoolean("awaitingLogin", awaitingLogin)
        out.putBoolean("modelsFromHome", modelsFromHome)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("accessDenied", accessDenied)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putString("pendingCustomTask", pendingCustomTask)
        out.putBoolean("pendingLiveStream", pendingLiveStream)
        out.putString("pendingLiveTask", pendingLiveTask)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun openModelsPage(fromHome: Boolean) {
        modelsFromHome = fromHome
        show(Page.MODELS, rebuild = true)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.SIGN_IN && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) pages.removeAllViews()
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.SIGN_IN)
            }
            Page.SIGN_IN -> SetupView(this, false, ::goBack, ::onSignInPrimary, ::signIn)
            Page.MODELS -> ModelHubView(
                context = this,
                onboarding = !modelsFromHome,
                onBack = ::goBack,
                onDone = {
                    if (modelsFromHome || setup.getBoolean("finished", false)) show(Page.HOME)
                    else show(Page.ACCESS)
                },
                onOpenChannel = { channel, provider -> openChannelEditor(channel, provider, isNewCustom = false) },
                onAddCustom = { openChannelEditor(ModelChannel.newCustom(), null, isNewCustom = true) },
                onActivateChannel = { channelId ->
                    models.activateChannel(channelId)
                    accessDenied = false
                    message = ""
                    refresh()
                },
                onChatGptLogin = ::signIn,
                onChatGptManage = ::showChatGptOptions,
                onOpenRouterLogin = ::signInOpenRouter,
            )
            Page.ACCESS -> SetupView(this, true, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(
                context = this,
                start = { handleStartButton() },
                options = ::options,
                discord = { browse(Uri.parse("https://discord.gg/qYBbGmwBhr")) },
                onModelClick = { openModelsPage(fromHome = true) },
                onRunText = { task -> startActiveTask(task) },
                onVoiceClick = { requestVoiceTaskInput(autoRun = true) },
                onHistoryClick = ::openTaskHistory,
            )
        }
        pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
        if (intro != null) {
            // Cover the greeting in place. Joy stays at his final pose until the new page passes.
            intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            screen.setBackgroundColor(Color.BLACK)
            screen.translationX = intro.width.toFloat()
            screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                .withEndAction { pages.removeView(intro) }.start()
        }
        container.scrollTo(0, 0)
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.SIGN_IN || next == Page.MODELS || next == Page.ACCESS)
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        refresh()
    }

    private fun openChannelEditor(channel: ModelChannel, provider: OfficialProvider?, isNewCustom: Boolean) {
        dialog?.dismiss()
        dialog = ChannelEditorDialog.show(
            context = this,
            initial = channel,
            provider = provider,
            isNewCustom = isNewCustom,
            onOpenUrl = ::browse,
            onSave = { updated ->
                models.upsertChannel(updated, activate = true)
                accessDenied = false
                message = ""
                refresh()
            },
            onDelete = if (!channel.official && !isNewCustom) ({
                models.removeCustomChannel(channel.id)
                refresh()
            }) else null,
            onBrowserOAuth = if (provider == OfficialProvider.OPENROUTER) ::signInOpenRouter else null,
        )
    }

    private fun openTaskHistory() {
        dialog?.dismiss()
        dialog = TaskHistoryDialog.show(
            context = this,
            records = historyStore.loadAll(),
            onRerun = { task ->
                (current as? HomeView)?.setTaskText(task)
                startActiveTask(task)
            },
            onClear = {
                historyStore.clear()
                Toast.makeText(this, "任务记录已清空", Toast.LENGTH_SHORT).show()
            },
        )
    }

    private fun onSignInPrimary() {
        when {
            signing -> signIn()
            hasReadyEngine() -> show(Page.ACCESS)
            else -> openModelsPage(fromHome = false)
        }
    }

    private fun showChatGptOptions() {
        val items = arrayOf("切换使用 ChatGPT (Skydive)", "切换账号或工作区", "退出 ChatGPT 登录")
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle("ChatGPT 订阅")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        models.activateChannel(ModelHubState.SKYDIVE_CHANNEL_ID)
                        accessDenied = false
                        message = ""
                        refresh()
                    }
                    1 -> signIn()
                    2 -> {
                        login.signOut()
                        accessDenied = false
                        val hub = hubState()
                        if (hub.isSkydiveActive()) {
                            hub.anyConfiguredCustomChannel()?.let { models.activateChannel(it.id) }
                        }
                        refresh()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun goBack() {
        when (page) {
            Page.SIGN_IN -> { unwrapped = true; show(Page.WELCOME) }
            Page.MODELS -> {
                if (modelsFromHome && hasReadyEngine()) show(Page.HOME)
                else show(Page.SIGN_IN)
            }
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> if (pendingStart) skip() else openModelsPage(fromHome = false)
                }
            }
            else -> Unit
        }
    }

    private fun refresh() {
        val hub = hubState()
        val ready = hub.hasAnyReadyEngine(login.signedIn)
        val engineMode = hub.activeMode(login.signedIn)

        if (page == Page.HOME && denialPending && !live) {
            denialPending = false
            accessDenied = true
            widgetStart = false
            pendingStart = false
            pendingCustomTask = null
            controlsWait.deadline = 0L
            awaitingLogin = false
            signInError = null
            offerWidget = false
        }
        if ((page == Page.SIGN_IN || page == Page.MODELS) && awaitingLogin && login.signedIn) {
            awaitingLogin = false
            models.activateChannel(ModelHubState.SKYDIVE_CHANNEL_ID)
            if (page == Page.SIGN_IN) return show(Page.ACCESS)
        }
        if ((page == Page.ACCESS || page == Page.HOME) && !ready && !live) {
            pendingStart = false
            pendingCustomTask = null
            controlsWait.deadline = 0L
            return show(Page.SIGN_IN)
        }
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) return finishSetup()

        when (val view = current) {
            is ModelHubView -> {
                view.render(
                    hub,
                    chatSignedIn = login.signedIn,
                    chatSigningIn = signing || finishingLogin,
                    openRouterSigningIn = openRouterSigning,
                )
            }
            is SetupView -> if (page == Page.SIGN_IN) {
                val title = "选择模型或登录方式"
                if (finishingLogin) view.show(title, getString(R.string.sharing_notice), "正在完成 ChatGPT 登录…", busy = true)
                else if (signing) view.show(
                    title,
                    "请在浏览器中完成 ChatGPT 登录，然后返回此处。",
                    if (browserUrl == null) "正在打开登录页…" else "继续 ChatGPT 登录",
                    busy = browserUrl == null,
                    secondaryLabel = "改用 DeepSeek / 豆包 / 自定义模型",
                    secondaryAction = { openModelsPage(fromHome = false) },
                )
                else view.show(
                    title = title,
                    body = signInError ?: "支持 DeepSeek、豆包（火山方舟套餐）、WorkBuddy（腾讯 TokenHub）、OpenRouter 一键登录、GPT、Gemini、Claude，也保留 ChatGPT 登录。",
                    button = if (ready) "继续（${hub.activeSummary(login.signedIn)}）" else "登录 / 配置模型（DeepSeek / 豆包等）",
                    secondaryLabel = if (ready) "管理 / 切换模型渠道" else "使用 ChatGPT 账号登录",
                    secondaryAction = {
                        if (ready) openModelsPage(fromHome = false) else signIn()
                    },
                )
            } else {
                val title = "I can use any app you ask me to"
                val controls = getString(R.string.controls_name)
                if (controlsEnabled) view.show(title, "You can turn off $controls in Accessibility at any time.", "Continue")
                else if (accessStep != AccessStep.INTRO)
                    view.showAccessHelp(accessStep == AccessStep.RETRY, ::openAppInfo, ::showAccessGuide, accessGuide)
                else view.show(title, getString(R.string.enable_controls, controls),
                    "Enable app access", canSkip = true)
            }
            is HomeView -> {
                if ((accessDenied || awaitingLogin) && !live && engineMode == EngineMode.SKYDIVE) {
                    if (signing || (accessDenied && (!awaitingLogin || signInError != null))) {
                        return view.showAccount(signing, finishingLogin, browserUrl != null, signInError, ::signIn)
                    }
                    message = signInError.orEmpty()
                    awaitingLogin = false
                    accessDenied = false
                }
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> return show(Page.ACCESS)
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> onControlsReadyForPendingStart()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            pendingCustomTask = null
                            pendingLiveStream = false
                            pendingLiveTask = ""
                            message = getString(R.string.controls_timeout)
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = when {
                    voiceHint.isNotEmpty() -> voiceHint
                    controlsWait.deadline != 0L -> getString(R.string.controls_wait)
                    else -> message
                }
                val isLiveChannel = engineMode == EngineMode.LIVE_STREAM
                val showCustomComposer = (engineMode == EngineMode.CUSTOM || isLiveChannel) && !live && !pendingStart
                view.show(live, pendingStart, status, if (offerWidget) ::addWidget else null)
                view.showCustomControls(
                    showBadge = !live,
                    modelSummary = hub.activeSummary(login.signedIn),
                    showComposer = showCustomComposer,
                    listening = voiceInput?.isListening == true,
                    liveStreamMode = isLiveChannel,
                )
            }
        }
    }

    private fun handleStartButton() {
        if (live) {
            SkydiveForeground.active?.end()
            return
        }
        when (activeEngineMode()) {
            EngineMode.LIVE_STREAM -> {
                val typed = (current as? HomeView)?.taskText().orEmpty()
                startLiveStream(typed)
            }
            EngineMode.CUSTOM -> {
                val typed = (current as? HomeView)?.taskText().orEmpty()
                if (typed.isNotEmpty()) startCustomTask(typed)
                else requestVoiceTaskInput(autoRun = true)
            }
            EngineMode.SKYDIVE -> startVoice()
        }
    }

    private fun startActiveTask(rawTask: String) {
        if (activeEngineMode() == EngineMode.LIVE_STREAM) {
            startLiveStream(rawTask)
        } else {
            startCustomTask(rawTask)
        }
    }

    private fun startLiveStream(initialTask: String) {
        if (page != Page.HOME || signing || live || pendingStart) return
        val channel = hubState().effectiveCustomChannel()
        if (channel == null || !channel.isLiveStream()) {
            openModelsPage(fromHome = true)
            return
        }
        voiceInput?.cancel()
        offerWidget = false
        message = ""
        pendingCustomTask = null
        pendingLiveStream = true
        pendingLiveTask = initialTask.trim()
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun startCustomTask(rawTask: String) {
        val task = rawTask.trim()
        if (task.isEmpty()) {
            message = "请先输入任务或点击语音说出指令"
            refresh()
            return
        }
        if (page != Page.HOME || signing || live || pendingStart) return
        val channel = hubState().effectiveCustomChannel()
        if (channel == null) {
            openModelsPage(fromHome = true)
            return
        }
        voiceInput?.cancel()
        offerWidget = false
        message = ""
        pendingLiveStream = false
        pendingLiveTask = ""
        pendingCustomTask = task
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoiceTaskInput(autoRun: Boolean) {
        if (live || pendingStart) return
        if (voiceInput?.isListening == true) {
            voiceInput?.stop()
            return
        }
        pendingSpeechAutoRun = autoRun
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), VOICE_MIC_PERMISSION)
        } else {
            voiceInput?.start(autoRun)
        }
    }

    private fun onControlsReadyForPendingStart() {
        val customTask = pendingCustomTask
        if (customTask != null) {
            pendingStart = false
            pendingCustomTask = null
            if (!connected) {
                message = getString(R.string.controls_timeout)
            } else {
                (current as? HomeView)?.setTaskText("")
                startForegroundService(
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra(SkydiveForeground.EXTRA_CUSTOM_MODE, true)
                        .putExtra(SkydiveForeground.EXTRA_TASK, customTask)
                )
            }
            refresh()
        } else if (pendingLiveStream) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
            } else {
                launchLiveStreamOrShare()
            }
        } else {
            requestVoicePermissions()
        }
    }

    private fun launchLiveStreamOrShare() {
        val channel = hubState().effectiveCustomChannel()
        if (channel == null || !channel.isLiveStream()) {
            pendingStart = false
            pendingLiveStream = false
            pendingLiveTask = ""
            openModelsPage(fromHome = true)
            return
        }
        if (channel.apiFormat.needsScreenProjection()) {
            share()
            return
        }
        val task = pendingLiveTask
        pendingStart = false
        pendingLiveStream = false
        pendingLiveTask = ""
        if (!connected) {
            message = getString(R.string.controls_timeout)
        } else {
            (current as? HomeView)?.setTaskText("")
            startForegroundService(
                Intent(this, SkydiveForeground::class.java)
                    .putExtra(SkydiveForeground.EXTRA_LIVE_MODE, true)
                    .putExtra(SkydiveForeground.EXTRA_TASK, task)
            )
        }
        refresh()
    }

    private fun browse(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSignIn(uri: Uri): Boolean {
        val browser = CustomTabsClient.getPackageName(this, null)
        if (browser != null && CustomTabsClient.isAuthTabSupported(this, browser)) {
            val tab = AuthTabIntent.Builder().build()
            tab.intent.setPackage(browser)
            try {
                tab.launch(authTab, uri, ChatLogin.RETURN_SCHEME)
                return true
            } catch (_: ActivityNotFoundException) {
                // The browser may have changed since the capability check.
            }
        }
        startActivity(Intent(Intent.ACTION_VIEW, uri))
        return false
    }

    private fun signIn() {
        val switching = page == Page.HOME || (page == Page.MODELS && login.signedIn)
        if (!switching && login.signedIn && page == Page.SIGN_IN) return show(Page.ACCESS)
        awaitingLogin = true
        if (signing) {
            try {
                browserUrl?.let { openSignIn(it) }
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "A web browser is required.", Toast.LENGTH_LONG).show()
            }
            return
        }
        signing = true
        signInError = null
        refresh()
        val auth = login
        val app = applicationContext
        val service = Intent(app, SignInService::class.java)
        fun finishCallback() {
            if (cancelCallback == null) return
            cancelCallback = null
            browserUrl = null
            app.stopService(service)
        }
        loginScope.launch {
            val failure = runCatching {
                auth.login(switching = switching, openBrowser = { uri, cancel ->
                    withContext(Dispatchers.Main) {
                        val activity = awaitActivity()
                        activity.startForegroundService(service)
                        cancelCallback = cancel
                        browserUrl = uri
                        activity.openSignIn(uri)
                    }
                }, awaitReturn = {
                    withContext(Dispatchers.Main) {
                        finishCallback()
                        finishingLogin = true
                        visible.value?.refresh()
                        awaitActivity()
                        Unit
                    }
                })
            }.exceptionOrNull()
            withContext(Dispatchers.Main) {
                finishCallback()
                signing = false
                finishingLogin = false
                signInError = when (failure) {
                    null -> null
                    is ActivityNotFoundException -> "A web browser is required."
                    is ChatLogin.Denied -> "Sign-in didn’t complete. Try again."
                    is UnknownHostException -> "Couldn’t reach OpenAI. Check your connection and try again."
                    is TimeoutCancellationException, is java.net.SocketTimeoutException -> "Sign-in timed out. Try again."
                    is ChatLogin.ExchangeFailed -> "OpenAI couldn’t complete sign-in (HTTP ${failure.status}). Try again."
                    else -> "Sign-in didn’t finish. Check your browser and try again."
                }
                if (failure != null) android.util.Log.w("Joyride", "Sign-in failed: " + failure.javaClass.simpleName)
                visible.value?.refresh()
            }
        }
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Touch and hold Joyride, then tap App info.", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            // Stock Settings scrolls to and highlights this preference. Other Settings apps can ignore it.
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", controls.flattenToString()))
            accessStep = AccessStep.GUIDE
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)),
                Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Open Accessibility in Android Settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        pendingCustomTask = null
        pendingLiveStream = false
        pendingLiveTask = ""
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        val resumeTask = pendingCustomTask
        val resumeLive = pendingLiveStream
        val resumeLiveTask = pendingLiveTask
        pendingStart = false
        pendingCustomTask = null
        pendingLiveStream = false
        pendingLiveTask = ""
        show(Page.HOME)
        if (resumeStart) {
            when {
                resumeLive -> startLiveStream(resumeLiveTask)
                resumeTask != null -> startCustomTask(resumeTask)
                else -> startVoice()
            }
        }
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this).setTitle(R.string.add_widget).setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (pendingStart || signing || popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.InstantPopupMenu)
        val session = SkydiveForeground.active
        if (session != null) {
            val current = session.muted
            if (current != null) {
                options.menu.add(if (current) R.string.unmute_microphone else R.string.mute_microphone).setOnMenuItemClickListener {
                    session.setMicrophoneMuted(!current)
                    true
                }
            } else {
                options.menu.add(R.string.stop_session).setOnMenuItemClickListener {
                    session.end()
                    true
                }
            }
            options.setOnDismissListener { popup = null }
            popup = options
            return options.show()
        }
        options.menu.add(R.string.menu_models).setOnMenuItemClickListener {
            openModelsPage(fromHome = true)
            true
        }
        options.menu.add(R.string.menu_history).setOnMenuItemClickListener {
            openTaskHistory()
            true
        }
        options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
            addWidget()
            true
        }
        options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
            addTile()
            true
        }
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                unwrapped = false
                show(Page.WELCOME)
                true
            }
        }
        if (login.signedIn && !accessDenied) options.menu.add(R.string.switch_account).setOnMenuItemClickListener {
            signIn()
            true
        }
        if (login.signedIn) {
            options.menu.add(R.string.sign_out).setOnMenuItemClickListener {
                accessDenied = false
                awaitingLogin = false
                login.signOut()
                message = ""
                if (hasReadyEngine()) {
                    hubState().anyConfiguredCustomChannel()?.let { models.activateChannel(it.id) }
                    refresh()
                } else {
                    setup.edit().remove("finished").apply()
                    show(Page.SIGN_IN)
                }
                true
            }
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun startVoice() {
        if (page != Page.HOME || accessDenied || signing || live || pendingStart) return
        offerWidget = false
        message = ""
        if (!login.signedIn) return openModelsPage(fromHome = true)
        pendingCustomTask = null
        pendingLiveStream = false
        pendingLiveTask = ""
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun requestVoicePermissions() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MICROPHONE)
        else share()
    }

    private fun share() {
        val manager = getSystemService(MediaProjectionManager::class.java)!!
        val prompt = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        startActivityForResult(prompt, SCREEN)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == VOICE_MIC_PERMISSION) {
            if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                voiceInput?.start(pendingSpeechAutoRun)
            } else {
                message = "请允许麦克风权限以使用语音输入，或直接输入文字"
                refresh()
            }
            return
        }
        if (code != MICROPHONE || !pendingStart) return
        if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (pendingLiveStream) launchLiveStreamOrShare() else share()
        } else {
            pendingStart = false
            pendingLiveStream = false
            pendingLiveTask = ""
            message = "请允许麦克风权限以开启实时音视频通话"
            refresh()
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == SPEECH_DIALOG) {
            if (result == RESULT_OK && data != null) {
                val spoken = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty()) {
                    (current as? HomeView)?.setTaskText(spoken)
                    if (pendingSpeechAutoRun) startActiveTask(spoken)
                }
            }
            return
        }
        if (code != SCREEN || !pendingStart) return
        val wasLive = pendingLiveStream
        val liveTask = pendingLiveTask
        pendingStart = false
        pendingLiveStream = false
        pendingLiveTask = ""
        if (result == RESULT_OK && data != null && !live) {
            if (!connected) {
                message = getString(R.string.controls_timeout)
            } else if (wasLive) {
                (current as? HomeView)?.setTaskText("")
                startForegroundService(
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra(SkydiveForeground.EXTRA_LIVE_MODE, true)
                        .putExtra("projection", data)
                        .putExtra(SkydiveForeground.EXTRA_TASK, liveTask)
                )
            } else if (login.signedIn) {
                startForegroundService(
                    Intent(this, SkydiveForeground::class.java)
                        .putExtra("projection", data)
                        .putExtra("task", "")
                )
            }
        }
        refresh()
    }

    // Only the private widget alias may request Start. Recents and ordinary launches just open the UI.
    private fun isWidgetStart(source: Intent) = source.component?.className == "$packageName.WidgetStart" &&
        source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        refresh()
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                handleStartButton()
            }
        }
    }

    override fun onPause() {
        main.removeCallbacks(reconnectTimeout)
        voiceInput?.cancel()
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    private fun signInOpenRouter() {
        if (openRouterSigning || signing) {
            browserUrl?.let {
                runCatching { openSignIn(it) }
            }
            return
        }
        openRouterSigning = true
        refresh()
        val app = applicationContext
        val auth = OpenRouterLogin(app)
        val service = Intent(app, SignInService::class.java)
        fun finishCallback() {
            if (cancelCallback == null) return
            cancelCallback = null
            browserUrl = null
            app.stopService(service)
        }
        loginScope.launch {
            val result = runCatching {
                auth.login(
                    openBrowser = { uri, cancel ->
                        withContext(Dispatchers.Main) {
                            val activity = awaitActivity()
                            activity.startForegroundService(service)
                            cancelCallback = cancel
                            browserUrl = uri
                            activity.openSignIn(uri)
                        }
                    },
                    awaitReturn = {
                        withContext(Dispatchers.Main) {
                            finishCallback()
                            visible.value?.refresh()
                            awaitActivity()
                            Unit
                        }
                    },
                )
            }
            withContext(Dispatchers.Main) {
                finishCallback()
                openRouterSigning = false
                result.onSuccess { apiKey ->
                    val existing = models.load().channelById(OfficialProvider.OPENROUTER.channelId)
                        ?: OfficialProvider.OPENROUTER.defaultChannel()
                    models.upsertChannel(existing.copy(apiKey = apiKey), activate = true)
                    accessDenied = false
                    message = ""
                    Toast.makeText(this@MainActivity, "OpenRouter 登录成功并已启用", Toast.LENGTH_SHORT).show()
                }.onFailure { failure ->
                    val reason = when (failure) {
                        is ActivityNotFoundException -> "未找到系统浏览器"
                        is OpenRouterLogin.Denied -> "已取消 OpenRouter 登录"
                        is UnknownHostException -> "无法连接 OpenRouter，请检查网络"
                        is TimeoutCancellationException, is java.net.SocketTimeoutException -> "登录超时，请重试"
                        is OpenRouterLogin.ExchangeFailed -> "OpenRouter 授权失败 (HTTP ${failure.status})"
                        else -> "OpenRouter 登录失败：${failure.message ?: failure.javaClass.simpleName}"
                    }
                    Toast.makeText(this@MainActivity, reason, Toast.LENGTH_LONG).show()
                }
                visible.value?.refresh()
            }
        }
    }

    override fun onDestroy() {
        voiceInput?.cancel()
        dialog?.dismiss()
        super.onDestroy()
    }

    companion object {
        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        private const val MICROPHONE = 1
        private const val SCREEN = 2
        private const val VOICE_MIC_PERMISSION = 3
        private const val SPEECH_DIALOG = 4
        private val visible = MutableStateFlow<MainActivity?>(null)
        private val loginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("ChatGPT sign-in"))
        private const val RETURN_TIMEOUT_MS = 180_000L
        private suspend fun awaitActivity() = withTimeout(RETURN_TIMEOUT_MS) { visible.filterNotNull().first() }

        private var finishingLogin = false
        private var signing = false
        private var openRouterSigning = false
        private var browserUrl: Uri? = null
        private var cancelCallback: (() -> Unit)? = null
        private var signInError: String? = null
        private var message = ""
        private var denialPending = false

        internal fun skydiveDenied() {
            denialPending = true
            update("")
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.refresh()
        }
    }
}
