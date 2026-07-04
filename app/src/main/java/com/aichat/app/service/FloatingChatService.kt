package com.aichat.app.service

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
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
import java.util.UUID
import javax.inject.Inject

@AndroidEntryPoint
class FloatingChatService : Service() {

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
    private lateinit var titleView: TextView

    private var isExpanded = false
    private var isSending = false
    private var apiConfig: ApiConfig? = null
    private var providers: List<ApiConfig> = emptyList()
    private var messages: List<ChatMessage> = emptyList()
    private var currentConversationId: String? = null
    private var currentConversationCreatedAt: Long? = null

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createFloatingWindow()
        collectConfig()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        if (text.isBlank() || isSending) return

        val config = apiConfig
        if (config == null) {
            addSystemMessage("请先回到主应用配置 API。")
            return
        }

        isSending = true
        inputView.setText("")
        sendButton.isEnabled = false
        val userMessage = ChatMessage(content = text, isUser = true)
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
