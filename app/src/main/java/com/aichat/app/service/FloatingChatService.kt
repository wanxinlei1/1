package com.aichat.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.aichat.app.MainActivity
import com.aichat.app.R
import com.aichat.app.data.repository.ChatRepository
import com.aichat.app.data.repository.ConversationRepository
import com.aichat.app.domain.model.ApiConfig
import com.aichat.app.domain.model.ChatMessage
import com.aichat.app.domain.model.Conversation
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.UUID
import javax.inject.Inject

@AndroidEntryPoint
class FloatingChatService : Service() {

    companion object {
        const val ACTION_REQUEST_SCREENSHOT_PERMISSION = "com.aichat.app.action.REQUEST_SCREENSHOT_PERMISSION"
        const val ACTION_SCREENSHOT_PERMISSION_RESULT = "com.aichat.app.action.SCREENSHOT_PERMISSION_RESULT"
        const val ACTION_SCREENSHOT_PERMISSION_DENIED = "com.aichat.app.action.SCREENSHOT_PERMISSION_DENIED"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val SCREENSHOT_NOTIFICATION_ID = 42
        private const val SCREENSHOT_CHANNEL_ID = "floating_chat_screenshot"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
    }

    @Inject lateinit var chatRepository: ChatRepository
    @Inject lateinit var conversationRepository: ConversationRepository

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var rootView: FrameLayout
    private lateinit var bubbleView: TextView
    private lateinit var panelView: LinearLayout
    private lateinit var messagesContainer: LinearLayout
    private lateinit var scrollView: ScrollView
    private lateinit var inputView: EditText
    private lateinit var sendButton: ImageButton
    private lateinit var screenshotButton: ImageButton
    private lateinit var screenshotPreviewView: TextView
    private lateinit var titleView: TextView

    private var isExpanded = false
    private var isSending = false
    private var isCapturingScreenshot = false
    private var rootSilentScreenshotEnabled = false
    private var shizukuSilentScreenshotEnabled = false
    private var apiConfig: ApiConfig? = null
    private var providers: List<ApiConfig> = emptyList()
    private var messages: List<ChatMessage> = emptyList()
    private var pendingScreenshotUri: String? = null
    private var currentConversationId: String? = null
    private var currentConversationCreatedAt: Long? = null
    private var isScreenshotForeground = false
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var pendingShizukuCapture = false
    private var shizukuScreenshotService: IShizukuScreenshotService? = null
    private val shizukuServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            shizukuScreenshotService = IShizukuScreenshotService.Stub.asInterface(service)
            if (pendingShizukuCapture) {
                pendingShizukuCapture = false
                captureWithShizukuService()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            shizukuScreenshotService = null
        }
    }
    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                val message = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    "Shizuku 已授权，再次点击截图即可静默截屏"
                } else {
                    "Shizuku 授权被拒绝"
                }
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createFloatingWindow()
        collectConfig()
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SCREENSHOT_PERMISSION_RESULT -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (data != null) {
                    captureScreen(resultCode, data)
                } else {
                    finishScreenshotCapture("截图授权数据无效")
                }
                return START_STICKY
            }
            ACTION_SCREENSHOT_PERMISSION_DENIED -> {
                finishScreenshotCapture("已取消截图授权")
                return START_STICKY
            }
        }
        if (::rootView.isInitialized) {
            expand()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceScope.cancel()
        if (::rootView.isInitialized) {
            runCatching { windowManager.removeView(rootView) }
        }
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.unbindUserService(shizukuUserServiceArgs(), shizukuServiceConnection, true) }
        releaseProjection()
        super.onDestroy()
    }

    private fun createFloatingWindow() {
        rootView = FrameLayout(this)
        bubbleView = createBubble()
        panelView = createPanel()
        rootView.addView(bubbleView)
        rootView.addView(panelView)
        collapse()

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(20)
            y = dp(120)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        windowManager.addView(rootView, params)
    }

    private fun createBubble(): TextView {
        return TextView(this).apply {
            text = "聊"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = roundedBackground(0xFF4F46E5.toInt(), dp(24).toFloat())
            layoutParams = FrameLayout.LayoutParams(dp(52), dp(52))
            setOnClickListener { expand() }
            setDragHandle(this)
        }
    }

    private fun createPanel(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(0xFFF9FAFB.toInt(), dp(18).toFloat())
            elevation = dp(8).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(320), dp(430))

            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(8), dp(8))
                background = roundedBackground(0xFFEEF2FF.toInt(), dp(18).toFloat())
            }
            setDragHandle(header)

            titleView = TextView(context).apply {
                text = "悬浮对话"
                textSize = 15f
                setTextColor(0xFF111827.toInt())
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(0, dp(6), dp(8), dp(6))
                setOnClickListener { showProviderMenu() }
            }
            val minimize = ImageButton(context).apply {
                setImageResource(android.R.drawable.arrow_down_float)
                setBackgroundColor(Color.TRANSPARENT)
                setColorFilter(0xFF4B5563.toInt())
                setOnClickListener { collapse() }
            }
            val close = ImageButton(context).apply {
                setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
                setBackgroundColor(Color.TRANSPARENT)
                setColorFilter(0xFF4B5563.toInt())
                setOnClickListener { stopSelf() }
            }
            header.addView(titleView)
            header.addView(minimize, LinearLayout.LayoutParams(dp(36), dp(36)))
            header.addView(close, LinearLayout.LayoutParams(dp(36), dp(36)))
            addView(header)

            scrollView = ScrollView(context).apply {
                isFillViewport = true
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            messagesContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            scrollView.addView(messagesContainer)
            addView(scrollView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ))

            val inputRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(10))
            }
            screenshotPreviewView = TextView(context).apply {
                text = "已附加截图，点此移除"
                textSize = 12f
                visibility = View.GONE
                setTextColor(0xFF4F46E5.toInt())
                setPadding(dp(12), dp(6), dp(12), dp(2))
                setOnClickListener {
                    pendingScreenshotUri = null
                    updateScreenshotPreview()
                }
            }
            addView(screenshotPreviewView)

            screenshotButton = ImageButton(context).apply {
                setImageResource(android.R.drawable.ic_menu_camera)
                setBackgroundColor(Color.TRANSPARENT)
                setColorFilter(0xFF4B5563.toInt())
                setOnClickListener { requestScreenshot() }
            }
            inputView = EditText(context).apply {
                hint = "输入消息..."
                textSize = 14f
                minLines = 1
                maxLines = 4
                setTextColor(0xFF111827.toInt())
                setHintTextColor(0xFF9CA3AF.toInt())
                background = roundedBackground(0xFFE5E7EB.toInt(), dp(18).toFloat())
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            sendButton = ImageButton(context).apply {
                setImageResource(android.R.drawable.ic_menu_send)
                setBackgroundColor(Color.TRANSPARENT)
                setColorFilter(0xFF4F46E5.toInt())
                setOnClickListener { sendMessage() }
            }
            inputRow.addView(screenshotButton, LinearLayout.LayoutParams(dp(40), dp(44)))
            inputRow.addView(inputView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            inputRow.addView(sendButton, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(inputRow)
        }
    }

    private fun collectConfig() {
        serviceScope.launch {
            chatRepository.apiConfig.collectLatest { config ->
                apiConfig = config
                updateTitle()
            }
        }
        serviceScope.launch {
            chatRepository.providers.collectLatest { providerList ->
                providers = providerList
                updateTitle()
            }
        }
        serviceScope.launch {
            chatRepository.rootSilentScreenshotEnabled.collectLatest { enabled ->
                rootSilentScreenshotEnabled = enabled
            }
        }
        serviceScope.launch {
            chatRepository.shizukuSilentScreenshotEnabled.collectLatest { enabled ->
                shizukuSilentScreenshotEnabled = enabled
            }
        }
    }

    private fun updateTitle() {
        val config = apiConfig
        titleView.text = if (config == null) {
            "未配置模型"
        } else {
            "${config.name.ifBlank { config.model }} ▾"
        }
    }

    private fun showProviderMenu() {
        if (providers.isEmpty()) {
            Toast.makeText(this, "请先回到主应用添加模型", Toast.LENGTH_SHORT).show()
            return
        }

        val activeId = apiConfig?.id
        PopupMenu(this, titleView).apply {
            providers.forEachIndexed { index, provider ->
                val label = buildString {
                    if (provider.id == activeId) append("✓ ")
                    append(provider.name.ifBlank { "未命名" })
                    append(" · ")
                    append(provider.model)
                }
                menu.add(0, index, index, label)
            }
            setOnMenuItemClickListener { item ->
                val provider = providers.getOrNull(item.itemId) ?: return@setOnMenuItemClickListener true
                if (provider.id != activeId && !isSending) {
                    serviceScope.launch {
                        chatRepository.setActiveProvider(provider.id)
                    }
                } else if (isSending) {
                    Toast.makeText(this@FloatingChatService, "回复生成中，稍后再切换", Toast.LENGTH_SHORT).show()
                }
                true
            }
            show()
        }
    }

    private fun sendMessage() {
        val text = inputView.text.toString().trim()
        val imageUri = pendingScreenshotUri
        if ((text.isBlank() && imageUri == null) || isSending) return

        val config = apiConfig
        if (config == null) {
            addSystemMessage("请先回到主应用配置 API。")
            return
        }

        isSending = true
        inputView.setText("")
        sendButton.isEnabled = false
        val userMessage = ChatMessage(
            content = text.ifBlank { "请分析这张截图" },
            isUser = true,
            imageUri = imageUri
        )
        pendingScreenshotUri = null
        updateScreenshotPreview()
        messages = messages + userMessage
        renderMessages(showLoading = true)

        serviceScope.launch {
            val result = withContext(Dispatchers.IO) {
                chatRepository.sendMessage(messages, config, this@FloatingChatService)
            }

            result.fold(
                onSuccess = { response ->
                    val aiMessage = ChatMessage(
                        content = response.content,
                        isUser = false,
                        reasoningContent = response.reasoningContent,
                        promptTokens = response.promptTokens,
                        completionTokens = response.completionTokens,
                        totalTokens = response.totalTokens,
                        fromCache = response.fromCache
                    )
                    messages = messages + aiMessage
                    renderMessages()
                    autoSave(config)
                },
                onFailure = { error ->
                    addSystemMessage(error.message ?: "发送失败")
                }
            )
            isSending = false
            sendButton.isEnabled = true
        }
    }

    private fun renderMessages(showLoading: Boolean = false) {
        messagesContainer.removeAllViews()
        if (messages.isEmpty()) {
            addSystemMessage("在悬浮窗里也可以继续提问。")
            return
        }
        messages.forEach { addMessageBubble(it.content, it.isUser) }
        if (showLoading) addMessageBubble("正在思考...", isUser = false)
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun addSystemMessage(text: String) {
        messagesContainer.removeAllViews()
        addMessageBubble(text, isUser = false)
    }

    private fun addMessageBubble(text: String, isUser: Boolean) {
        val bubble = TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(if (isUser) Color.WHITE else 0xFF111827.toInt())
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedBackground(
                if (isUser) 0xFF4F46E5.toInt() else 0xFFE5E7EB.toInt(),
                dp(14).toFloat()
            )
            maxWidth = dp(238)
        }
        val row = LinearLayout(this).apply {
            gravity = if (isUser) Gravity.END else Gravity.START
            setPadding(0, dp(4), 0, dp(4))
            addView(bubble)
        }
        messagesContainer.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun requestScreenshot() {
        if (isCapturingScreenshot) return
        if (shizukuSilentScreenshotEnabled) {
            requestShizukuSilentScreenshot()
            return
        }
        if (rootSilentScreenshotEnabled) {
            requestRootSilentScreenshot()
            return
        }
        requestProjectionScreenshot()
    }

    private fun requestProjectionScreenshot() {
        val projection = mediaProjection
        if (projection != null) {
            isCapturingScreenshot = true
            screenshotButton.isEnabled = false
            captureWithProjection(projection)
            return
        }

        isCapturingScreenshot = true
        screenshotButton.isEnabled = false
        Toast.makeText(this, "请授权截取屏幕", Toast.LENGTH_SHORT).show()
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                action = ACTION_REQUEST_SCREENSHOT_PERMISSION
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }

    private fun requestShizukuSilentScreenshot() {
        val permissionReady = runCatching {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!permissionReady) {
            val isRunning = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            if (!isRunning) {
                Toast.makeText(this, "Shizuku 未运行，改用其他截图方式", Toast.LENGTH_SHORT).show()
                requestFallbackSilentScreenshot()
                return
            }

            Toast.makeText(this, "请授权 Shizuku 截图权限", Toast.LENGTH_SHORT).show()
            runCatching {
                Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            }.onFailure {
                Toast.makeText(this, "无法请求 Shizuku 权限，改用其他截图方式", Toast.LENGTH_SHORT).show()
                requestFallbackSilentScreenshot()
            }
            return
        }

        isCapturingScreenshot = true
        screenshotButton.isEnabled = false
        rootView.visibility = View.INVISIBLE
        val service = shizukuScreenshotService
        if (service == null) {
            pendingShizukuCapture = true
            runCatching {
                Shizuku.bindUserService(shizukuUserServiceArgs(), shizukuServiceConnection)
            }.onFailure {
                pendingShizukuCapture = false
                rootView.visibility = View.VISIBLE
                isCapturingScreenshot = false
                screenshotButton.isEnabled = true
                Toast.makeText(this, "无法连接 Shizuku 服务，改用其他截图方式", Toast.LENGTH_SHORT).show()
                requestFallbackSilentScreenshot()
            }
            return
        }
        captureWithShizukuService()
    }

    private fun shizukuUserServiceArgs(): Shizuku.UserServiceArgs {
        return Shizuku.UserServiceArgs(ComponentName(this, ShizukuScreenshotService::class.java))
            .daemon(false)
            .processNameSuffix("screenshot")
            .debuggable(false)
            .version(1)
    }

    private fun captureWithShizukuService() {
        serviceScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { captureShizukuScreenshot() }
            }
            result.fold(
                onSuccess = { uri ->
                    pendingScreenshotUri = uri
                    updateScreenshotPreview()
                    finishScreenshotCapture("截图已附加")
                },
                onFailure = {
                    rootView.visibility = View.VISIBLE
                    isCapturingScreenshot = false
                    screenshotButton.isEnabled = true
                    Toast.makeText(
                        this@FloatingChatService,
                        "Shizuku 静默截图失败，改用其他截图方式",
                        Toast.LENGTH_SHORT
                    ).show()
                    requestFallbackSilentScreenshot()
                }
            )
        }
    }

    private fun requestFallbackSilentScreenshot() {
        if (rootSilentScreenshotEnabled) {
            requestRootSilentScreenshot()
        } else {
            requestProjectionScreenshot()
        }
    }

    private fun captureShizukuScreenshot(): String {
        val bytes = shizukuScreenshotService?.takeScreenshot()
            ?: throw IllegalStateException("Shizuku 服务未连接")

        val dir = File(cacheDir, "screenshots").also { it.mkdirs() }
        val file = File(dir, "shizuku-screenshot-${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { output ->
            output.write(bytes)
        }
        return Uri.fromFile(file).toString()
    }

    private fun requestRootSilentScreenshot() {
        isCapturingScreenshot = true
        screenshotButton.isEnabled = false
        rootView.visibility = View.INVISIBLE
        serviceScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { captureRootScreenshot() }
            }
            result.fold(
                onSuccess = { uri ->
                    pendingScreenshotUri = uri
                    updateScreenshotPreview()
                    finishScreenshotCapture("截图已附加")
                },
                onFailure = {
                    rootView.visibility = View.VISIBLE
                    isCapturingScreenshot = false
                    screenshotButton.isEnabled = true
                    Toast.makeText(
                        this@FloatingChatService,
                        "Root 静默截图失败，改用系统截图授权",
                        Toast.LENGTH_SHORT
                    ).show()
                    requestProjectionScreenshot()
                }
            )
        }
    }

    private fun captureRootScreenshot(): String {
        val dir = File(cacheDir, "screenshots").also { it.mkdirs() }
        val file = File(dir, "root-screenshot-${System.currentTimeMillis()}.png")
        val command = "screencap -p ${file.absolutePath}"
        val process = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
        val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            process.waitFor(5, TimeUnit.SECONDS)
        } else {
            process.waitFor()
            true
        }
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("su 截图超时")
        }
        val exitCode = process.exitValue()
        if (exitCode != 0 || !file.exists() || file.length() == 0L) {
            file.delete()
            throw IllegalStateException("su 截图失败")
        }
        return Uri.fromFile(file).toString()
    }

    private fun captureScreen(resultCode: Int, data: Intent) {
        startScreenshotForeground()
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data)
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mediaProjection = null
                releaseCaptureResources()
                stopForegroundCompat()
                isScreenshotForeground = false
                if (isCapturingScreenshot) {
                    finishScreenshotCapture("截图授权已结束")
                }
            }
        }, Handler(Looper.getMainLooper()))
        captureWithProjection(projection)
    }

    private fun captureWithProjection(projection: MediaProjection) {
        startScreenshotForeground()
        val metrics = resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        releaseCaptureResources()
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

        var captured = false
        imageReader?.setOnImageAvailableListener({ reader ->
            if (captured) return@setOnImageAvailableListener
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            captured = true
            serviceScope.launch {
                val uri = withContext(Dispatchers.IO) {
                    image.use { acquiredImage ->
                        val plane = acquiredImage.planes.first()
                        val buffer = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * width
                        val bitmap = Bitmap.createBitmap(
                            width + rowPadding / pixelStride,
                            height,
                            Bitmap.Config.ARGB_8888
                        )
                        bitmap.copyPixelsFromBuffer(buffer)
                        val cropped = Bitmap.createBitmap(bitmap, 0, 0, width, height)
                        bitmap.recycle()
                        saveScreenshot(cropped)
                    }
                }
                pendingScreenshotUri = uri
                updateScreenshotPreview()
                finishScreenshotCapture("截图已附加")
            }
        }, Handler(Looper.getMainLooper()))

        rootView.visibility = View.INVISIBLE
        Handler(Looper.getMainLooper()).postDelayed({
            virtualDisplay = projection.createVirtualDisplay(
                "NexusChatScreenshot",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                null
            )
        }, 250)

        Handler(Looper.getMainLooper()).postDelayed({
            if (!captured) finishScreenshotCapture("截图失败，请重试")
        }, 3000)
    }

    private fun saveScreenshot(bitmap: Bitmap): String {
        val dir = File(cacheDir, "screenshots").also { it.mkdirs() }
        val file = File(dir, "screenshot-${System.currentTimeMillis()}.jpg")
        FileOutputStream(file).use { output ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
        }
        bitmap.recycle()
        return Uri.fromFile(file).toString()
    }

    private fun updateScreenshotPreview() {
        screenshotPreviewView.visibility = if (pendingScreenshotUri == null) View.GONE else View.VISIBLE
    }

    private fun finishScreenshotCapture(message: String) {
        rootView.visibility = View.VISIBLE
        isCapturingScreenshot = false
        if (::screenshotButton.isInitialized) screenshotButton.isEnabled = true
        releaseCaptureResources()
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun startScreenshotForeground() {
        if (isScreenshotForeground) return
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    SCREENSHOT_CHANNEL_ID,
                    "悬浮窗截图",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val notification = NotificationCompat.Builder(this, SCREENSHOT_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("NexusChat 正在截图")
            .setContentText("用于把当前屏幕附加到悬浮窗对话")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                SCREENSHOT_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(SCREENSHOT_NOTIFICATION_ID, notification)
        }
        isScreenshotForeground = true
    }

    private fun stopForegroundCompat() {
        if (!isScreenshotForeground) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        isScreenshotForeground = false
    }

    private fun releaseCaptureResources() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
    }

    private fun releaseProjection() {
        releaseCaptureResources()
        val projection = mediaProjection
        mediaProjection = null
        projection?.stop()
        stopForegroundCompat()
    }

    private fun autoSave(config: ApiConfig) {
        if (messages.isEmpty() || messages.all { it.isUser }) return
        serviceScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val id = currentConversationId ?: UUID.randomUUID().toString().also {
                currentConversationId = it
                currentConversationCreatedAt = now
            }
            conversationRepository.save(
                Conversation(
                    id = id,
                    title = conversationRepository.generateTitle(messages),
                    model = config.model,
                    endpoint = config.endpoint,
                    createdAt = currentConversationCreatedAt ?: now,
                    updatedAt = now,
                    messages = messages
                )
            )
        }
    }

    private fun expand() {
        isExpanded = true
        bubbleView.visibility = View.GONE
        panelView.visibility = View.VISIBLE
        inputView.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(inputView, InputMethodManager.SHOW_IMPLICIT)
        if (messages.isEmpty()) renderMessages()
    }

    private fun collapse() {
        isExpanded = false
        panelView.visibility = View.GONE
        bubbleView.visibility = View.VISIBLE
    }

    private fun setDragHandle(view: View) {
        view.setOnTouchListener(object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var touchX = 0f
            private var touchY = 0f
            private var moved = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = params.x
                        startY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (kotlin.math.abs(dx) > dp(4) || kotlin.math.abs(dy) > dp(4)) moved = true
                        params.x = startX + dx
                        params.y = startY + dy
                        windowManager.updateViewLayout(rootView, params)
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) v.performClick()
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun roundedBackground(color: Int, radius: Float): android.graphics.drawable.GradientDrawable {
        return android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
