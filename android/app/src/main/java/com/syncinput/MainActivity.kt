package com.syncinput

import android.animation.ValueAnimator
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.Html
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.google.zxing.integration.android.IntentIntegrator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SessionDescription
import org.webrtc.SdpObserver
import java.util.UUID
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.io.OutputStreamWriter
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private lateinit var root: FrameLayout
    private lateinit var header: FrameLayout
    private lateinit var welcome: LinearLayout
    private lateinit var inputPanel: LinearLayout
    private lateinit var editor: EditText
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var welcomeTitle: TextView
    private lateinit var welcomeSubtitle: TextView
    private lateinit var statusText: TextView
    private lateinit var themeButton: ImageButton
    private lateinit var connectionLightButton: ImageButton
    private var menuPopup: PopupWindow? = null
    private var menuDrawerRoot: FrameLayout? = null
    private var menuDrawerPage: View? = null
    private var menuOverlayAnimator: ValueAnimator? = null
    private var menuDismissAnimating = false
    private var menuHostInput: EditText? = null
    private var menuPortInput: EditText? = null
    private var menuTokenInput: EditText? = null
    private var menuLocalIdInput: EditText? = null
    private var menuLocalPasswordInput: EditText? = null
    private var menuTargetIdInput: EditText? = null
    private var menuTargetPasswordInput: EditText? = null
    private var pendingRemoteServerExportText: String? = null
    private var qrScanMode = QrScanMode.CONNECT

    private val collapsedHeight by lazy { dp(190) }
    private val prefs by lazy { getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
    private var expanded = false
    private var darkMode = false
    private var serverUrl = ""
    private var remoteEnabled = false
    private var accessToken = ""
    private var localSyncId = DEFAULT_ROOM_ID
    private var localSyncPassword = ""
    private var targetSyncId = ""
    private var targetSyncPassword = ""
    private var editorFontSize = DEFAULT_FONT_SIZE
    private var editorFontFamily = FONT_DEFAULT
    private var panelAnimator: ValueAnimator? = null
    private var panelCornerRadius = 0f
    private var lastEditorText = ""
    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncClient by lazy {
        OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    private var syncSocket: WebSocket? = null
    private var localIdentitySocket: WebSocket? = null
    private var syncProtocol = SyncProtocol.UNKNOWN
    private var syncConnected = false
    private var syncManuallyClosed = false
    private var syncingFromRemote = false
    private var remoteRev = 0L
    private var syncSeq = 0L
    private val pendingSends = linkedMapOf<Long, PendingSync>()
    private var lastAckRttMs: Long? = null
    private var forceNextFullSync = false
    private var recoverLocalTextAfterState: String? = null
    private var syncedEditorText = ""
    private var deviceId = ""
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var peerDataChannel: DataChannel? = null
    private var peerTargetId: String? = null
    private var p2pReady = false
    private var p2pSignalSeq = 0L
    private var p2pPingSeq = 0L
    private var lastNativeUdpProbeKey = ""
    @Volatile private var nativeUdpSocket: DatagramSocket? = null
    @Volatile private var nativeUdpSessionKey = ""
    @Volatile private var nativeUdpClientId = 0L
    private val nativeUdpLock = Any()
    private val pendingIceCandidates = mutableListOf<IceCandidate>()
    private val seenRemoteEdits = linkedSetOf<String>()
    private val sendSyncRunnable = Runnable { sendCurrentContent() }
    private val reconnectRunnable = Runnable { connectSync() }
    private val tucaoTicker = object : Runnable {
        override fun run() {
            if (!::statusText.isInitialized) return
            setStatusMessage(nextTucaoMessage())
            root.postDelayed(this, randomTucaoDelay())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val hasRemotePreference = prefs.contains(KEY_REMOTE_ENABLED)
        serverUrl = if (hasRemotePreference) prefs.getString(KEY_SERVER_URL, "") ?: "" else ""
        remoteEnabled = prefs.getBoolean(KEY_REMOTE_ENABLED, false)
        if (serverUrl.isBlank()) {
            remoteEnabled = false
            prefs.edit().putBoolean(KEY_REMOTE_ENABLED, false).apply()
        }
        accessToken = prefs.getString(KEY_ACCESS_TOKEN, "") ?: ""
        deviceId = loadDeviceId()
        localSyncId = loadRoomId()
        localSyncPassword = loadRoomPassword()
        targetSyncId = prefs.getString(KEY_TARGET_ROOM_ID, "")?.let { normalizeRoomId(it) }.orEmpty()
        targetSyncPassword = prefs.getString(KEY_TARGET_ROOM_PASSWORD, "")?.trim().orEmpty()
        darkMode = prefs.getBoolean(KEY_DARK_MODE, false)
        editorFontSize = prefs.getFloat(KEY_FONT_SIZE, DEFAULT_FONT_SIZE)
        editorFontFamily = prefs.getString(KEY_FONT_FAMILY, FONT_DEFAULT) ?: FONT_DEFAULT
        configureWindow(window)

        root = FrameLayout(this).apply {
            setBackgroundColor(pageColor())
            clipChildren = false
            isClickable = true
            setOnClickListener {
                if (!expanded) {
                    editor.clearFocus()
                    hideKeyboard()
                }
            }
        }

        header = buildHeader()
        welcome = buildWelcome()
        inputPanel = buildInputPanel()
        panelCornerRadius = dp(30).toFloat()

        root.addView(header)
        root.addView(welcome)
        root.addView(inputPanel)
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (expanded && panelAnimator?.isRunning != true && root.height > 0) {
                val params = inputPanel.layoutParams as FrameLayout.LayoutParams
                params.height = root.height
                inputPanel.layoutParams = params
            }
        }

        setContentView(root)
        startTucaoCycle(true)
        connectSync()
    }

    private fun configureWindow(window: Window) {
        window.statusBarColor = pageColor()
        window.navigationBarColor = pageColor()
        window.decorView.systemUiVisibility = if (darkMode) {
            0
        } else {
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
    }

    private fun buildHeader(): FrameLayout {
        val bar = FrameLayout(this)
        bar.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(96),
            Gravity.TOP
        )

        val leftActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val scan = compactIconButton(R.drawable.ic_menu_lines).apply {
            contentDescription = "菜单"
            setOnClickListener { showMenuPanel() }
        }
        leftActions.addView(scan, LinearLayout.LayoutParams(dp(38), dp(42)))
        connectionLightButton = compactIconButton(R.drawable.ic_connection_light, tint = false).apply {
            contentDescription = "连接状态"
        }
        leftActions.addView(connectionLightButton, LinearLayout.LayoutParams(dp(38), dp(42)).apply {
            leftMargin = dp(4)
        })
        updateConnectionLight()
        bar.addView(leftActions, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(42),
            Gravity.START or Gravity.TOP
        ).apply {
            leftMargin = dp(16)
            topMargin = dp(16)
        })

        val titleBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        titleText = TextView(this).apply {
            text = "SyncInput"
            setTextColor(primaryTextColor())
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        titleBlock.addView(titleText)
        subtitleText = TextView(this).apply {
            text = subtitleLabel()
            setTextColor(mutedTextColor())
            textSize = 15f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleBlock.addView(subtitleText)
        bar.addView(titleBlock, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ))

        val rightActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        themeButton = compactIconButton(themeIcon(), tint = false).apply {
            contentDescription = "颜色模式"
            setOnClickListener { toggleColorMode() }
        }
        rightActions.addView(themeButton, LinearLayout.LayoutParams(dp(38), dp(42)))
        val newChat = compactIconButton(R.drawable.ic_chat_add).apply {
            contentDescription = "聊天模式"
        }
        rightActions.addView(newChat, LinearLayout.LayoutParams(dp(38), dp(42)).apply {
            leftMargin = dp(4)
        })
        bar.addView(rightActions, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(42),
            Gravity.END or Gravity.TOP
        ).apply {
            rightMargin = dp(16)
            topMargin = dp(16)
        })
        return bar
    }

    private fun buildWelcome(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                bottomMargin = dp(126)
            }

            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.logo_strawberry)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                elevation = dp(8).toFloat()
            }, LinearLayout.LayoutParams(dp(212), dp(212)))

            welcomeTitle = TextView(this@MainActivity).apply {
                text = "欢迎使用 SyncInput!"
                setTextColor(primaryTextColor())
                textSize = 28f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            addView(welcomeTitle, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(34)
            })

            welcomeSubtitle = TextView(this@MainActivity).apply {
                text = "手机与电脑共享同一个输入框"
                setTextColor(mutedTextColor())
                textSize = 15f
                gravity = Gravity.CENTER
            }
            addView(welcomeSubtitle, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            })
        }
    }

    private fun buildInputPanel(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(22), dp(16), dp(12))
            background = panelBackground(dp(30).toFloat())
            elevation = dp(18).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                collapsedHeight,
                Gravity.BOTTOM
            )

            editor = BackAwareEditText(this@MainActivity) { event ->
                handleBackKey(event)
            }.apply {
                hint = "发送消息..."
                setHintTextColor(mutedTextColor())
                setTextColor(primaryTextColor())
                textSize = editorFontSize
                typeface = typefaceFor(editorFontFamily)
                gravity = Gravity.TOP or Gravity.START
                background = null
                minLines = 3
                inputType = InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                setSingleLine(false)
                isVerticalScrollBarEnabled = true
                setPadding(0, 0, 0, 0)
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) expandInput()
                }
                setOnClickListener { expandInput() }
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) {
                        handleEditorTextChanged(s?.toString().orEmpty())
                        scheduleSyncSend()
                    }
                })
            }
            addView(editor, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ))

            addView(buildInputToolbar(), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(42)
            ))
        }
    }

    private fun buildInputToolbar(): LinearLayout {
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL

            statusText = TextView(this@MainActivity).apply {
                text = statusLabel()
                setTextColor(Color.rgb(250, 127, 81))
                textSize = 13f
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(statusText, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            })

        }
    }

    private fun iconButton(icon: Int, tint: Boolean = true): ImageButton {
        return ImageButton(this).apply {
            setImageResource(icon)
            setBackgroundColor(Color.TRANSPARENT)
            if (tint) {
                setColorFilter(primaryTextColor())
            } else {
                clearColorFilter()
            }
            scaleType = ImageView.ScaleType.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
    }

    private fun compactIconButton(icon: Int, tint: Boolean = true): ImageButton {
        return ImageButton(this).apply {
            setImageResource(icon)
            setBackgroundColor(Color.TRANSPARENT)
            if (tint) {
                setColorFilter(primaryTextColor())
            } else {
                clearColorFilter()
            }
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            adjustViewBounds = true
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
    }

    private fun themeIcon(): Int {
        return if (darkMode) R.drawable.theme_sun else R.drawable.theme_moon
    }

    private fun updateConnectionLight() {
        if (!::connectionLightButton.isInitialized) return
        val healthy = remoteEnabled && serverUrl.isNotBlank() && syncConnected && syncProtocol != SyncProtocol.UNKNOWN
        if (healthy) {
            connectionLightButton.clearColorFilter()
            connectionLightButton.alpha = 1f
            connectionLightButton.contentDescription = "连接通畅"
        } else {
            val matrix = ColorMatrix().apply { setSaturation(0f) }
            connectionLightButton.colorFilter = ColorMatrixColorFilter(matrix)
            connectionLightButton.alpha = 0.48f
            connectionLightButton.contentDescription = "连接不通畅"
        }
    }

    private fun startQrScan(mode: QrScanMode = QrScanMode.CONNECT) {
        qrScanMode = mode
        dismissMenuPanel(animated = false)
        if (expanded) collapseInput()
        IntentIntegrator(this).apply {
            setCaptureActivity(QrScanActivity::class.java)
            setDesiredBarcodeFormats(listOf("QR_CODE"))
            setPrompt(if (mode == QrScanMode.IMPORT_REMOTE_SERVER) "扫描远程服务器配置二维码" else "扫描 Win 客户端二维码")
            setBeepEnabled(false)
            setBarcodeImageEnabled(false)
            setOrientationLocked(false)
        }.initiateScan()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_EXPORT_REMOTE_SERVER_FILE) {
            handleExportRemoteServerFileResult(resultCode, data)
            return
        }
        if (requestCode == REQUEST_IMPORT_REMOTE_SERVER_FILE) {
            handleImportRemoteServerFileResult(resultCode, data)
            return
        }
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            val mode = qrScanMode
            qrScanMode = QrScanMode.CONNECT
            val scanned = result.contents
            if (scanned.isNullOrBlank()) {
                setStatusMessage(statusLabel())
            } else if (mode == QrScanMode.IMPORT_REMOTE_SERVER) {
                importRemoteServerConfigText(scanned)
            } else {
                applyScannedServer(scanned)
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun applyScannedServer(raw: String) {
        val parsed = parseServer(raw)
        if (parsed == null) {
            setStatusMessage("二维码格式无效")
            return
        }
        serverUrl = parsed.url
        accessToken = parsed.token ?: accessToken
        parsed.roomId?.let { targetSyncId = it }
        parsed.roomPassword?.let { targetSyncPassword = it }
        remoteEnabled = true
        prefs.edit()
            .putString(KEY_SERVER_URL, serverUrl)
            .putString(KEY_ACCESS_TOKEN, accessToken)
            .putString(KEY_TARGET_ROOM_ID, targetSyncId)
            .putString(KEY_TARGET_ROOM_PASSWORD, targetSyncPassword)
            .putBoolean(KEY_REMOTE_ENABLED, true)
            .apply()
        subtitleText.text = subtitleLabel()
        setStatusMessage(statusLabel())
        startTucaoCycle(false)
        connectSync()
    }

    private fun normalizeServer(raw: String): String? {
        return parseServer(raw)?.url
    }

    private fun parseServer(raw: String): ParsedServer? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("syncinput://", ignoreCase = true)) {
            val syncUri = Uri.parse(trimmed)
            val server = syncUri.getQueryParameter("server")
                ?: syncUri.getQueryParameter("url")
                ?: syncUri.host
            val token = syncUri.getQueryParameter("token")
                ?: syncUri.getQueryParameter("access_token")
            val roomId = syncUri.getQueryParameter("id")
                ?: syncUri.getQueryParameter("room_id")
                ?: syncUri.getQueryParameter("room")
            val roomPassword = syncUri.getQueryParameter("password")
                ?: syncUri.getQueryParameter("room_password")
            return server?.let { parseServer(it) }?.let {
                it.copy(
                    token = token ?: it.token,
                    roomId = normalizeRoomId(roomId.orEmpty()) ?: it.roomId,
                    roomPassword = roomPassword?.trim()?.takeIf { value -> value.isNotEmpty() } ?: it.roomPassword
                )
            }
        }

        val candidate = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val uri = Uri.parse(candidate)
        val scheme = uri.scheme?.lowercase()
        val host = uri.host
        if (scheme !in SUPPORTED_SCHEMES || host.isNullOrBlank()) return null

        val port = if (uri.port > 0) ":${uri.port}" else ""
        val portValue = if (uri.port > 0) uri.port.toString() else ""
        val path = uri.encodedPath
            ?.takeIf { it.isNotBlank() && it != "/" }
            ?: ""
        val token = uri.getQueryParameter("token")
            ?: uri.getQueryParameter("access_token")
        val roomId = uri.getQueryParameter("id")
            ?: uri.getQueryParameter("room_id")
            ?: uri.getQueryParameter("room")
        val roomPassword = uri.getQueryParameter("password")
            ?: uri.getQueryParameter("room_password")
        return ParsedServer(
            "$scheme://$host$port$path",
            host,
            portValue,
            token,
            normalizeRoomId(roomId.orEmpty()),
            roomPassword?.trim()?.takeIf { it.isNotEmpty() }
        )
    }

    private fun subtitleLabel(): String {
        return if (!remoteEnabled || serverUrl.isBlank()) "远程同步输入框" else displayServer(serverUrl)
    }

    private fun statusLabel(): String {
        return "吐槽栏"
    }

    private fun setStatusMessage(message: String) {
        if (::statusText.isInitialized) statusText.text = message
    }

    private fun handleEditorTextChanged(text: String) {
        if (!::root.isInitialized || !::statusText.isInitialized) return
        root.removeCallbacks(tucaoTicker)
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            lastEditorText = ""
            root.postDelayed(tucaoTicker, 1200L)
            return
        }
        if (trimmed != lastEditorText) {
            lastEditorText = trimmed
            setStatusMessage(pick(TYPING_MSGS))
            root.postDelayed(tucaoTicker, randomTucaoDelay())
        }
    }

    private fun startTucaoCycle(immediate: Boolean = false) {
        if (!::root.isInitialized || !::statusText.isInitialized) return
        root.removeCallbacks(tucaoTicker)
        if (immediate) {
            setStatusMessage(nextTucaoMessage())
        }
        root.postDelayed(tucaoTicker, randomTucaoDelay())
    }

    private fun nextTucaoMessage(): String {
        return if (!remoteEnabled || serverUrl.isBlank()) {
            pick(NO_SERVER_MSGS)
        } else if (editor.text?.toString()?.trim().isNullOrEmpty()) {
            pick(IDLE_MSGS)
        } else {
            pick(AFTER_TYPING_MSGS)
        }
    }

    private fun pick(items: Array<String>): String {
        return items[(Math.random() * items.size).toInt().coerceIn(0, items.lastIndex)]
    }

    private fun randomTucaoDelay(): Long {
        return (5000L + (Math.random() * 10000L).toLong())
    }

    private fun displayServer(value: String): String {
        val uri = Uri.parse(value)
        val host = uri.host ?: return value
        val port = if (uri.port > 0) ":${uri.port}" else ""
        return "$host$port"
    }

    private fun loadDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = "android-${UUID.randomUUID()}"
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        return generated
    }

    private fun loadRoomId(): String {
        val existing = prefs.getString(KEY_ROOM_ID, null)
            ?.let { normalizeRoomId(it) }
        if (!existing.isNullOrBlank()) return existing
        val generated = generateSyncId()
        prefs.edit().putString(KEY_ROOM_ID, generated).apply()
        return generated
    }

    private fun loadRoomPassword(): String {
        val existing = prefs.getString(KEY_ROOM_PASSWORD, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (!existing.isNullOrBlank()) return existing
        val generated = generateRoomPassword()
        prefs.edit().putString(KEY_ROOM_PASSWORD, generated).apply()
        return generated
    }

    private fun effectiveRoomId(): String {
        return targetSyncId.takeIf { it.isNotBlank() } ?: localSyncId
    }

    private fun effectiveRoomPassword(): String {
        return targetSyncPassword.takeIf { it.isNotBlank() } ?: localSyncPassword
    }

    private fun normalizeRoomId(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length > 128) return null
        return if (trimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' }) trimmed else null
    }

    private fun generateSyncId(): String {
        val value = 100_000_000 + java.security.SecureRandom().nextInt(900_000_000)
        return value.toString()
    }

    private fun generateRoomPassword(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"
        val random = java.security.SecureRandom()
        return buildString {
            repeat(8) {
                append(alphabet[random.nextInt(alphabet.length)])
            }
        }
    }

    private fun connectSync() {
        if (!remoteEnabled || serverUrl.isBlank()) {
            disconnectSync()
            return
        }
        val wsUrl = buildWebSocketUrl(serverUrl) ?: run {
            setStatusMessage("服务器地址无效")
            return
        }

        syncManuallyClosed = false
        mainHandler.removeCallbacks(reconnectRunnable)
        syncSocket?.cancel()
        syncSocket = null
        syncConnected = false
        syncProtocol = SyncProtocol.UNKNOWN
        updateConnectionLight()
        remoteRev = 0L
        pendingSends.clear()
        forceNextFullSync = false
        recoverLocalTextAfterState = null
        seenRemoteEdits.clear()
        resetP2P()
        closeNativeUdpSocket()
        lastNativeUdpProbeKey = ""
        syncedEditorText = editor.text?.toString().orEmpty()
        Log.i(
            TAG,
            "connectSync wsUrl=$wsUrl remoteEnabled=$remoteEnabled tokenPresent=${accessToken.isNotBlank()}"
        )
        setStatusMessage("正在连接 ${displayServer(serverUrl)}")

        val request = Request.Builder().url(wsUrl).build()
        syncSocket = syncClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "websocket onOpen http=${response.code}")
                runOnUiThread {
                    syncConnected = true
                    updateConnectionLight()
                    setStatusMessage("已连接，等待同步状态")
                    sendRemoteHello(webSocket)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                Log.d(TAG, "websocket onMessage ${text.take(160)}")
                runOnUiThread { handleSyncMessage(text) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                Log.w(TAG, "websocket binary message size=${bytes.size}")
                runOnUiThread {
                    setStatusMessage("收到压缩消息，但 Android 暂未启用压缩")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "websocket onClosing code=$code reason=$reason")
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "websocket onClosed code=$code reason=$reason")
                runOnUiThread { handleSyncClosed(reason.ifBlank { "连接已关闭" }) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "websocket onFailure http=${response?.code}", t)
                runOnUiThread { handleSyncClosed(t.message ?: "连接失败") }
            }
        })
    }

    private fun disconnectSync() {
        syncManuallyClosed = true
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(sendSyncRunnable)
        syncConnected = false
        syncProtocol = SyncProtocol.UNKNOWN
        updateConnectionLight()
        pendingSends.clear()
        forceNextFullSync = false
        recoverLocalTextAfterState = null
        seenRemoteEdits.clear()
        resetP2P()
        closeNativeUdpSocket()
        lastNativeUdpProbeKey = ""
        syncSocket?.close(1000, "user disabled remote sync")
        syncSocket = null
        localIdentitySocket?.close(1000, "user disabled remote sync")
        localIdentitySocket = null
    }

    private fun handleSyncClosed(reason: String) {
        syncConnected = false
        syncProtocol = SyncProtocol.UNKNOWN
        updateConnectionLight()
        syncSocket = null
        pendingSends.clear()
        forceNextFullSync = false
        recoverLocalTextAfterState = null
        p2pReady = false
        if (syncManuallyClosed || !remoteEnabled || serverUrl.isBlank()) return
        setStatusMessage("同步断开：$reason")
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
    }

    private fun sendRemoteHello(webSocket: WebSocket) {
        val connectRoomId = effectiveRoomId()
        val connectRoomPassword = effectiveRoomPassword()
        val hello = JSONObject()
            .put("type", "client.hello")
            .put("v", 1)
            .put("room_id", connectRoomId)
            .put("device_id", deviceId)
            .put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("capabilities", JSONObject()
                .put("compression", org.json.JSONArray().put("none"))
                .put("patch", true)
                .put("assets", false)
                .put("p2p", ANDROID_NATIVE_P2P_ENABLED)
            )
        if (connectRoomPassword.isNotBlank()) {
            hello.put("room_password", connectRoomPassword)
        }
        if (accessToken.isNotBlank()) {
            hello.put("token", accessToken)
        }
        Log.i(TAG, "send client.hello room=$connectRoomId tokenPresent=${accessToken.isNotBlank()}")
        webSocket.send(hello.toString())
    }

    private fun syncLocalIdentityToServer() {
        val wsUrl = buildWebSocketUrl(serverUrl) ?: run {
            setStatusMessage("服务器地址无效")
            return
        }
        val roomId = localSyncId
        val roomPassword = localSyncPassword
        val token = accessToken
        val registerDeviceId = "${deviceId}-local"

        localIdentitySocket?.cancel()
        val request = Request.Builder().url(wsUrl).build()
        localIdentitySocket = syncClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val hello = JSONObject()
                    .put("type", "client.hello")
                    .put("v", 1)
                    .put("room_id", roomId)
                    .put("device_id", registerDeviceId)
                    .put("device_name", "${Build.MANUFACTURER} ${Build.MODEL} 本机 ID".trim())
                    .put("capabilities", JSONObject()
                        .put("compression", org.json.JSONArray().put("none"))
                        .put("patch", false)
                        .put("assets", false)
                        .put("p2p", false)
                    )
                if (roomPassword.isNotBlank()) {
                    hello.put("room_password", roomPassword)
                }
                if (token.isNotBlank()) {
                    hello.put("token", token)
                }
                Log.i(TAG, "sync local identity room=$roomId tokenPresent=${token.isNotBlank()}")
                webSocket.send(hello.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull()
                when (message?.optString("type")) {
                    "server.hello" -> {
                        webSocket.close(1000, "local identity synced")
                        runOnUiThread {
                            if (targetSyncId.isNotBlank()) {
                                setStatusMessage("本机 ID 已同步；当前仍连接目标 ID")
                            }
                        }
                    }
                    "error" -> {
                        val error = message.optString("message", "服务器拒绝本机 ID")
                        webSocket.close(1008, error)
                        runOnUiThread {
                            setStatusMessage("本机 ID 同步失败：$error")
                        }
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (localIdentitySocket === webSocket) {
                    localIdentitySocket = null
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "sync local identity failed http=${response?.code}", t)
                if (localIdentitySocket === webSocket) {
                    localIdentitySocket = null
                }
                runOnUiThread {
                    setStatusMessage("本机 ID 同步失败：${t.message ?: "连接失败"}")
                }
            }
        })
    }

    private fun maybeStartNativeUdpProbe(msg: JSONObject) {
        val transport = msg.optJSONObject("transport")
        val udp = transport?.optJSONObject("udp") ?: return
        if (!udp.optBoolean("enabled", false)) return
        val transportToken = udp.optString("token").takeIf { it.isNotBlank() } ?: return
        val clientId = msg.optLong("client_id", -1L)
        if (clientId < 0L) return
        nativeUdpClientId = clientId
        val roomId = msg.optString("room_id", effectiveRoomId()).takeIf { it.isNotBlank() } ?: return
        val udpPort = udp.optInt("port", -1)
        val target = resolveUdpTarget(udpPort) ?: run {
            Log.w(TAG, "udp probe skipped: invalid serverUrl=$serverUrl udpPort=$udpPort")
            return
        }
        val probeKey = "$roomId:$clientId:${target.hostString}:${target.port}:$transportToken"
        if (probeKey == lastNativeUdpProbeKey) return
        lastNativeUdpProbeKey = probeKey

        val request = JSONObject()
            .put("type", "nat.probe")
            .put("v", 1)
            .put("room_id", roomId)
            .put("device_id", deviceId)
            .put("client_id", clientId)
            .put("transport_token", transportToken)
        if (accessToken.isNotBlank()) {
            request.put("access_token", accessToken)
        }

        Thread {
            runUdpProbe(probeKey, target, request)
        }.apply {
            name = "SyncInputUdpProbe"
            isDaemon = true
            start()
        }
    }

    private fun resolveUdpTarget(udpPort: Int): InetSocketAddress? {
        val uri = Uri.parse(serverUrl)
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = when {
            udpPort > 0 -> udpPort
            uri.port > 0 -> uri.port
            uri.scheme.equals("https", ignoreCase = true) || uri.scheme.equals("wss", ignoreCase = true) -> 443
            uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("ws", ignoreCase = true) || uri.scheme.isNullOrBlank() -> 80
            else -> return null
        }
        return InetSocketAddress(host, port)
    }

    private fun runUdpProbe(probeKey: String, target: InetSocketAddress, request: JSONObject) {
        val frame = encodeUdpControl(request)
        val buffer = ByteArray(UDP_CONTROL_MAX_BYTES)
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.soTimeout = UDP_PROBE_TIMEOUT_MS
            val packet = DatagramPacket(frame, frame.size, target)
            socket.send(packet)
            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            val decoded = decodeUdpControl(response.data, response.length)
            if (decoded == null) {
                Log.w(TAG, "udp probe response ignored: bad control frame")
                return
            }
            if (decoded.optString("type") == "nat.probe.ok") {
                val keepSocket = socket
                socket = null
                installNativeUdpSocket(probeKey, keepSocket)
            }
            runOnUiThread { handleNativeUdpProbeResponse(decoded) }
        } catch (err: Exception) {
            Log.w(TAG, "udp probe failed target=$target", err)
        } finally {
            socket?.close()
        }
    }

    private fun installNativeUdpSocket(sessionKey: String, socket: DatagramSocket) {
        synchronized(nativeUdpLock) {
            if (nativeUdpSessionKey == sessionKey && nativeUdpSocket === socket) return
            nativeUdpSocket?.close()
            nativeUdpSessionKey = sessionKey
            nativeUdpSocket = socket
        }
        Thread {
            listenNativeUdp(sessionKey, socket)
        }.apply {
            name = "SyncInputUdpListen"
            isDaemon = true
            start()
        }
    }

    private fun closeNativeUdpSocket() {
        synchronized(nativeUdpLock) {
            nativeUdpSessionKey = ""
            nativeUdpClientId = 0L
            nativeUdpSocket?.close()
            nativeUdpSocket = null
        }
    }

    private fun listenNativeUdp(sessionKey: String, socket: DatagramSocket) {
        val buffer = ByteArray(UDP_CONTROL_MAX_BYTES)
        socket.soTimeout = UDP_LISTEN_TIMEOUT_MS
        while (!socket.isClosed && nativeUdpSessionKey == sessionKey) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val msg = decodeUdpControl(packet.data, packet.length) ?: continue
                handleNativeUdpControl(sessionKey, socket, msg, InetSocketAddress(packet.address, packet.port))
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (err: Exception) {
                if (!socket.isClosed) Log.w(TAG, "udp listen failed", err)
                break
            }
        }
    }

    private fun handleNativeUdpControl(
        sessionKey: String,
        socket: DatagramSocket,
        msg: JSONObject,
        source: InetSocketAddress
    ) {
        try {
            when (msg.optString("type")) {
                "peer.punch" -> {
                    val reply = JSONObject()
                        .put("type", "peer.punch.ok")
                        .put("v", 1)
                        .put("room_id", effectiveRoomId())
                        .put("device_id", deviceId)
                        .put("client_id", nativeUdpClientId)
                        .put("nonce", msg.optString("nonce"))
                    sendNativeUdpControl(sessionKey, socket, source, reply)
                    Log.i(TAG, "udp peer punch from=${msg.optString("device_id")} addr=$source")
                }
                "peer.punch.ok" -> {
                    Log.i(TAG, "udp peer punch ok from=${msg.optString("device_id")} nonce=${msg.optString("nonce")}")
                }
            }
        } catch (err: Exception) {
            Log.w(TAG, "udp control handling failed", err)
        }
    }

    private fun sendNativeUdpControl(
        sessionKey: String,
        socket: DatagramSocket,
        target: InetSocketAddress,
        message: JSONObject
    ) {
        if (nativeUdpSessionKey != sessionKey || socket.isClosed) return
        val frame = encodeUdpControl(message)
        socket.send(DatagramPacket(frame, frame.size, target))
    }

    private fun encodeUdpControl(message: JSONObject): ByteArray {
        val payload = message.toString().toByteArray(StandardCharsets.UTF_8)
        val frame = ByteArray(UDP_CONTROL_MAGIC.size + payload.size)
        System.arraycopy(UDP_CONTROL_MAGIC, 0, frame, 0, UDP_CONTROL_MAGIC.size)
        System.arraycopy(payload, 0, frame, UDP_CONTROL_MAGIC.size, payload.size)
        return frame
    }

    private fun decodeUdpControl(data: ByteArray, length: Int): JSONObject? {
        if (length <= UDP_CONTROL_MAGIC.size || length > UDP_CONTROL_MAX_BYTES) return null
        for (index in UDP_CONTROL_MAGIC.indices) {
            if (data[index] != UDP_CONTROL_MAGIC[index]) return null
        }
        return try {
            JSONObject(String(data, UDP_CONTROL_MAGIC.size, length - UDP_CONTROL_MAGIC.size, StandardCharsets.UTF_8))
        } catch (err: JSONException) {
            Log.w(TAG, "bad udp control json", err)
            null
        }
    }

    private fun handleNativeUdpProbeResponse(msg: JSONObject) {
        when (msg.optString("type")) {
            "nat.probe.ok" -> {
                val observed = msg.optString("observed_addr")
                Log.i(TAG, "udp probe ok observed=$observed")
                handleNativeUdpPeers(msg.optJSONArray("peers"))
            }
            "nat.probe.error" -> {
                Log.w(TAG, "udp probe error ${msg.optString("code")}: ${msg.optString("message")}")
            }
            else -> Log.d(TAG, "ignored udp control ${msg.optString("type")}")
        }
    }

    private fun handleNativeUdpPeers(peers: JSONArray?) {
        if (peers == null) return
        var count = 0
        for (index in 0 until peers.length()) {
            val peer = peers.optJSONObject(index) ?: continue
            val peerDeviceId = peer.optString("device_id")
            val publicAddr = peer.optString("public_addr")
            if (peerDeviceId.isBlank() || peerDeviceId == deviceId || publicAddr.isBlank()) continue
            count += 1
            Log.i(TAG, "udp peer candidate device=$peerDeviceId addr=$publicAddr")
            startNativeUdpPunch(peer)
        }
        if (count > 0) {
            Log.i(TAG, "udp peer candidates updated count=$count")
        }
    }

    private fun startNativeUdpPunch(peer: JSONObject) {
        val sessionKey = nativeUdpSessionKey.takeIf { it.isNotBlank() } ?: return
        val socket = nativeUdpSocket?.takeIf { !it.isClosed } ?: return
        val target = parseUdpEndpoint(peer.optString("public_addr")) ?: return
        val nonce = "${nativeUdpClientId}-${System.currentTimeMillis()}"
        val message = JSONObject()
            .put("type", "peer.punch")
            .put("v", 1)
            .put("room_id", effectiveRoomId())
            .put("device_id", deviceId)
            .put("client_id", nativeUdpClientId)
            .put("nonce", nonce)
        Thread {
            try {
                repeat(8) {
                    sendNativeUdpControl(sessionKey, socket, target, message)
                    Thread.sleep(35L)
                }
                Log.i(TAG, "udp peer punch sent device=${peer.optString("device_id")} addr=$target")
            } catch (err: Exception) {
                Log.w(TAG, "udp peer punch failed", err)
            }
        }.apply {
            name = "SyncInputUdpPunch"
            isDaemon = true
            start()
        }
    }

    private fun parseUdpEndpoint(value: String): InetSocketAddress? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        return try {
            if (trimmed.startsWith("[")) {
                val end = trimmed.indexOf(']')
                if (end <= 1 || end + 2 > trimmed.length || trimmed[end + 1] != ':') return null
                val host = trimmed.substring(1, end)
                val port = trimmed.substring(end + 2).toInt()
                InetSocketAddress(host, port)
            } else {
                val split = trimmed.lastIndexOf(':')
                if (split <= 0 || split >= trimmed.lastIndex) return null
                val host = trimmed.substring(0, split)
                val port = trimmed.substring(split + 1).toInt()
                InetSocketAddress(host, port)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun ensurePeerFactory(): PeerConnectionFactory {
        check(ANDROID_NATIVE_P2P_ENABLED) { "Android native WebRTC is disabled" }
        peerConnectionFactory?.let { return it }
        val options = PeerConnectionFactory.InitializationOptions.builder(this)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(options)
        return PeerConnectionFactory.builder()
            .createPeerConnectionFactory()
            .also { peerConnectionFactory = it }
    }

    private fun choosePeer(peers: JSONArray?): String? {
        if (peers == null) return null
        val ids = mutableListOf<String>()
        for (index in 0 until peers.length()) {
            val id = peers.optJSONObject(index)?.optString("device_id").orEmpty()
            if (id.isNotBlank() && id != deviceId) ids += id
        }
        return ids.sorted().firstOrNull()
    }

    private fun maybeStartP2P(peers: JSONArray?) {
        if (!ANDROID_NATIVE_P2P_ENABLED) {
            peerTargetId = null
            resetP2P()
            return
        }
        if (syncProtocol != SyncProtocol.REMOTE) return
        val target = choosePeer(peers)
        if (target == null) {
            peerTargetId = null
            resetP2P()
            return
        }
        if (peerTargetId != target) {
            peerTargetId = target
            resetP2P()
        }
        if (deviceId < target && peerConnection == null) {
            createPeerConnection(target, initiator = true)
        }
    }

    private fun resetP2P() {
        p2pReady = false
        pendingIceCandidates.clear()
        peerDataChannel?.unregisterObserver()
        peerDataChannel?.close()
        peerConnection?.close()
        peerDataChannel = null
        peerConnection = null
    }

    private fun createPeerConnection(target: String, initiator: Boolean) {
        if (!ANDROID_NATIVE_P2P_ENABLED) return
        resetP2P()
        peerTargetId = target
        val config = PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        )
        peerConnection = ensurePeerFactory().createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
            override fun onAddStream(stream: MediaStream?) = Unit
            override fun onRemoveStream(stream: MediaStream?) = Unit
            override fun onRenegotiationNeeded() = Unit
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == PeerConnection.IceConnectionState.FAILED ||
                    state == PeerConnection.IceConnectionState.DISCONNECTED ||
                    state == PeerConnection.IceConnectionState.CLOSED
                ) {
                    p2pReady = false
                }
            }

            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                sendPeerSignal(JSONObject()
                    .put("kind", "candidate")
                    .put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                )
            }

            override fun onDataChannel(channel: DataChannel?) {
                if (channel != null) setupPeerDataChannel(channel)
            }
        })

        if (initiator) {
            val channel = peerConnection?.createDataChannel("syncinput", DataChannel.Init())
            if (channel != null) setupPeerDataChannel(channel)
            peerConnection?.createOffer(object : SimpleSdpObserver() {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null) return
                    peerConnection?.setLocalDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            sendPeerSignal(JSONObject()
                                .put("kind", "offer")
                                .put("sdp", desc.description)
                            )
                        }
                    }, desc)
                }
            }, MediaConstraints())
        }
    }

    private fun setupPeerDataChannel(channel: DataChannel) {
        peerDataChannel?.unregisterObserver()
        peerDataChannel = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                if (channel.state() == DataChannel.State.OPEN) {
                    p2pReady = false
                    p2pPingSeq += 1
                    sendPeerData(JSONObject()
                        .put("type", "p2p.ping")
                        .put("id", p2pPingSeq)
                        .put("ts", System.currentTimeMillis())
                    )
                } else if (channel.state() == DataChannel.State.CLOSED) {
                    p2pReady = false
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null || buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                try {
                    handlePeerData(JSONObject(String(bytes, StandardCharsets.UTF_8)))
                } catch (err: JSONException) {
                    Log.w(TAG, "bad p2p data", err)
                }
            }
        })
    }

    private fun sendPeerSignal(payload: JSONObject, to: String? = peerTargetId) {
        if (!ANDROID_NATIVE_P2P_ENABLED) return
        val target = to ?: return
        val webSocket = syncSocket ?: return
        p2pSignalSeq += 1
        webSocket.send(JSONObject()
            .put("type", "peer.signal")
            .put("v", 1)
            .put("room_id", effectiveRoomId())
            .put("device_id", deviceId)
            .put("seq", p2pSignalSeq)
            .put("to", target)
            .put("payload", payload)
            .toString()
        )
    }

    private fun sendPeerData(value: JSONObject): Boolean {
        if (!ANDROID_NATIVE_P2P_ENABLED) return false
        val channel = peerDataChannel ?: return false
        if (channel.state() != DataChannel.State.OPEN) return false
        val bytes = value.toString().toByteArray(StandardCharsets.UTF_8)
        return channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    private fun sendP2PEdit(value: JSONObject): Boolean {
        if (!ANDROID_NATIVE_P2P_ENABLED) return false
        if (!p2pReady) return false
        return sendPeerData(value)
    }

    private fun handlePeerData(msg: JSONObject) {
        if (!ANDROID_NATIVE_P2P_ENABLED) return
        if (msg.optString("device_id") == deviceId) return
        when (msg.optString("type")) {
            "p2p.ping" -> sendPeerData(JSONObject()
                .put("type", "p2p.pong")
                .put("id", msg.optLong("id"))
                .put("ts", msg.optLong("ts"))
            )
            "p2p.pong" -> {
                p2pReady = true
                setStatusMessage("P2P ready")
            }
            "edit.full" -> {
                if (rememberRemoteEdit(msg.optString("device_id"), msg.optLong("seq", -1L))) return
                applyRemotePayload(msg.optJSONObject("payload"))
            }
            "edit.patch" -> {
                if (rememberRemoteEdit(msg.optString("device_id"), msg.optLong("seq", -1L))) return
                if (!applyRemotePatch(msg.optJSONObject("patch"))) requestRemoteState()
            }
        }
    }

    private fun handlePeerSignal(msg: JSONObject) {
        val from = msg.optString("from")
        if (from.isBlank() || from == deviceId) return
        val payload = msg.optJSONObject("payload") ?: return
        if (payload.optString("kind") == "udp.endpoint") {
            val peer = payload.optJSONObject("peer") ?: return
            handleNativeUdpPeers(JSONArray().put(peer))
            return
        }
        if (!ANDROID_NATIVE_P2P_ENABLED) return
        if (peerConnection == null || peerTargetId != from) {
            createPeerConnection(from, initiator = false)
        }
        when (payload.optString("kind")) {
            "offer" -> {
                val offer = SessionDescription(SessionDescription.Type.OFFER, payload.optString("sdp"))
                peerConnection?.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        drainPendingIceCandidates()
                        peerConnection?.createAnswer(object : SimpleSdpObserver() {
                            override fun onCreateSuccess(desc: SessionDescription?) {
                                if (desc == null) return
                                peerConnection?.setLocalDescription(object : SimpleSdpObserver() {
                                    override fun onSetSuccess() {
                                        sendPeerSignal(JSONObject()
                                            .put("kind", "answer")
                                            .put("sdp", desc.description)
                                        , from)
                                    }
                                }, desc)
                            }
                        }, MediaConstraints())
                    }
                }, offer)
            }
            "answer" -> {
                val answer = SessionDescription(SessionDescription.Type.ANSWER, payload.optString("sdp"))
                peerConnection?.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        drainPendingIceCandidates()
                    }
                }, answer)
            }
            "candidate" -> {
                val candidate = IceCandidate(
                    payload.optString("sdpMid"),
                    payload.optInt("sdpMLineIndex"),
                    payload.optString("candidate")
                )
                if (peerConnection?.remoteDescription != null) {
                    peerConnection?.addIceCandidate(candidate)
                } else {
                    pendingIceCandidates += candidate
                }
            }
        }
    }

    private fun drainPendingIceCandidates() {
        val connection = peerConnection ?: return
        pendingIceCandidates.forEach { connection.addIceCandidate(it) }
        pendingIceCandidates.clear()
    }

    private fun remoteEditKey(device: String, seq: Long): String? {
        return if (device.isNotBlank() && seq >= 0L) "$device:$seq" else null
    }

    private fun rememberRemoteEdit(device: String, seq: Long): Boolean {
        val key = remoteEditKey(device, seq) ?: return false
        val seen = key in seenRemoteEdits
        seenRemoteEdits += key
        while (seenRemoteEdits.size > MAX_SEEN_REMOTE_EDITS) {
            seenRemoteEdits.remove(seenRemoteEdits.first())
        }
        return seen
    }

    private fun handleSyncMessage(text: String) {
        val msg = try {
            JSONObject(text)
        } catch (_: JSONException) {
            setStatusMessage("同步消息格式无效")
            Log.w(TAG, "invalid sync message")
            return
        }

        val messageType = msg.optString("type")
        Log.i(TAG, "handleSyncMessage type=$messageType")
        when (messageType) {
            "server.hello" -> {
                syncProtocol = SyncProtocol.REMOTE
                updateConnectionLight()
                remoteRev = msg.optLong("rev", remoteRev)
                maybeStartNativeUdpProbe(msg)
                maybeStartP2P(msg.optJSONArray("peers"))
                setStatusMessage("远程服务器已连接")
            }
            "state" -> {
                syncProtocol = SyncProtocol.REMOTE
                remoteRev = msg.optLong("rev", remoteRev)
                applyRemotePayload(msg.optJSONObject("payload"))
                retryRecoveredLocalTextIfNeeded()
                setStatusMessage("同步状态已更新")
            }
            "remote.edit" -> {
                syncProtocol = SyncProtocol.REMOTE
                remoteRev = msg.optLong("rev", remoteRev)
                if (msg.optString("device_id") == deviceId) return
                if (rememberRemoteEdit(msg.optString("device_id"), msg.optLong("seq", -1L))) return
                applyRemotePayload(msg.optJSONObject("payload"))
                setStatusMessage("收到远端修改")
            }
            "remote.patch" -> {
                syncProtocol = SyncProtocol.REMOTE
                remoteRev = msg.optLong("rev", remoteRev)
                if (msg.optString("device_id") == deviceId) return
                if (rememberRemoteEdit(msg.optString("device_id"), msg.optLong("seq", -1L))) return
                if (!applyRemotePatch(msg.optJSONObject("patch"))) {
                    requestRemoteState()
                } else {
                    setStatusMessage("Remote edit received")
                }
            }
            "ack" -> {
                syncProtocol = SyncProtocol.REMOTE
                handleRemoteAck(msg)
            }
            "conflict" -> {
                syncProtocol = SyncProtocol.REMOTE
                recoverFromRemoteConflict(
                    msg.optJSONObject("payload"),
                    msg.optLong("current_rev", remoteRev)
                )
                setStatusMessage("同步冲突，已重发本地内容")
            }
            "presence" -> {
                val count = msg.optInt("count", 1)
                maybeStartP2P(msg.optJSONArray("peers"))
                setStatusMessage(if (count >= 2) "对端已连接" else "已连接，等待对端")
            }
            "peer.signal" -> handlePeerSignal(msg)
            "signal.ack" -> Unit
            "pong" -> Unit
            "error" -> {
                val code = msg.optString("code", "error")
                if (code == "apply_failed") {
                    recoverLocalTextAfterState = editor.text?.toString().orEmpty()
                    pendingSends.clear()
                    forceNextFullSync = true
                    requestRemoteState()
                }
                val message = msg.optString("message", "同步错误")
                setStatusMessage("$code: $message")
            }
            "content" -> {
                syncProtocol = SyncProtocol.LEGACY
                updateConnectionLight()
                applyRemoteText(legacyHtmlToText(msg.optString("data", "")))
                setStatusMessage("局域网同步已连接")
            }
            "clients" -> {
                syncProtocol = SyncProtocol.LEGACY
                updateConnectionLight()
                val count = msg.optInt("count", 1)
                setStatusMessage(if (count >= 2) "手机与电脑已连接" else "已连接，等待电脑")
            }
        }
    }

    private fun applyRemotePayload(payload: JSONObject?) {
        if (payload == null) return
        when (payload.optString("kind", "text")) {
            "text" -> applyRemoteText(payload.optString("text", ""))
            "html" -> applyRemoteText(legacyHtmlToText(payload.optString("html", "")))
            else -> applyRemoteText(payload.optString("text", ""))
        }
    }

    private fun applyRemoteText(text: String) {
        if (!::editor.isInitialized) return
        if (editor.text?.toString() == text) {
            syncedEditorText = text
            return
        }
        syncingFromRemote = true
        editor.setText(text)
        editor.setSelection(editor.text?.length ?: 0)
        syncingFromRemote = false
        lastEditorText = text.trim()
        syncedEditorText = text
    }

    private fun applyRemotePatch(patch: JSONObject?): Boolean {
        if (patch == null || patch.optString("kind", "text") != "text") return false
        if (!::editor.isInitialized) return false
        val current = editor.text?.toString().orEmpty()
        val start = patch.optInt("start", -1)
        val end = patch.optInt("end", -1)
        if (start < 0 || end < start || end > current.length) return false
        val insert = patch.optString("text", "")
        syncingFromRemote = true
        editor.text?.replace(start, end, insert)
        val next = editor.text?.toString().orEmpty()
        val selection = (start + insert.length).coerceAtMost(editor.text?.length ?: 0)
        editor.setSelection(selection)
        syncingFromRemote = false
        lastEditorText = next.trim()
        syncedEditorText = next
        return true
    }

    private fun restoreLocalTextForRetry(text: String) {
        if (!::editor.isInitialized) return
        syncingFromRemote = true
        editor.setText(text)
        editor.setSelection(editor.text?.length ?: 0)
        syncingFromRemote = false
        lastEditorText = text.trim()
    }

    private fun retryRecoveredLocalTextIfNeeded() {
        val localText = recoverLocalTextAfterState ?: return
        recoverLocalTextAfterState = null
        if (localText != syncedEditorText) {
            restoreLocalTextForRetry(localText)
            forceNextFullSync = true
            mainHandler.post(sendSyncRunnable)
        }
    }

    private fun recoverFromRemoteConflict(payload: JSONObject?, currentRev: Long) {
        val localText = editor.text?.toString().orEmpty()
        val hadPending = pendingSends.isNotEmpty()
        pendingSends.clear()
        remoteRev = currentRev
        applyRemotePayload(payload)
        if (hadPending && localText != syncedEditorText) {
            restoreLocalTextForRetry(localText)
            forceNextFullSync = true
            mainHandler.post(sendSyncRunnable)
        }
    }

    private fun requestRemoteState() {
        syncSocket?.send(JSONObject().put("type", "state.get").toString())
    }

    private fun trackPendingSend(seq: Long, clientTs: Long, text: String) {
        pendingSends[seq] = PendingSync(clientTs, text)
        while (pendingSends.size > MAX_PENDING_SENDS) {
            val firstKey = pendingSends.keys.firstOrNull() ?: break
            pendingSends.remove(firstKey)
        }
    }

    private fun handleRemoteAck(msg: JSONObject) {
        remoteRev = msg.optLong("rev", remoteRev)
        val seq = msg.optLong("seq", -1L)
        val pending = pendingSends[seq]
        val sentAt = if (msg.has("client_ts") && !msg.isNull("client_ts")) {
            msg.optLong("client_ts", -1L)
        } else {
            pending?.clientTs ?: -1L
        }
        if (sentAt > 0L) {
            lastAckRttMs = (System.currentTimeMillis() - sentAt).coerceAtLeast(0L)
            Log.d(TAG, "sync ack seq=$seq rev=$remoteRev rtt=${lastAckRttMs}ms")
        }
        if (pending != null) {
            syncedEditorText = pending.text
        }
        pendingSends.remove(seq)
        if (editor.text?.toString().orEmpty() != syncedEditorText) {
            mainHandler.post(sendSyncRunnable)
        }
    }

    private fun scheduleSyncSend() {
        if (syncingFromRemote) return
        if (!remoteEnabled || serverUrl.isBlank() || !syncConnected) return
        mainHandler.removeCallbacks(sendSyncRunnable)
        mainHandler.postDelayed(sendSyncRunnable, SYNC_DEBOUNCE_MS)
    }

    private fun sendCurrentContent() {
        if (!remoteEnabled || serverUrl.isBlank() || !syncConnected) return
        val webSocket = syncSocket ?: return
        val text = editor.text?.toString().orEmpty()
        when (syncProtocol) {
            SyncProtocol.REMOTE -> sendRemoteEdit(webSocket, text)
            SyncProtocol.LEGACY -> sendLegacyEdit(webSocket, text)
            SyncProtocol.UNKNOWN -> Unit
        }
    }

    private fun sendRemoteEdit(webSocket: WebSocket, text: String) {
        if (pendingSends.isNotEmpty()) return
        val patch = if (forceNextFullSync) null else buildTextPatch(syncedEditorText, text)
        if (!forceNextFullSync && patch == null) return
        val baseRev = remoteRev
        syncSeq += 1
        val clientTs = System.currentTimeMillis()
        val edit = JSONObject()
            .put("type", if (forceNextFullSync) "edit.full" else "edit.patch")
            .put("v", 1)
            .put("room_id", effectiveRoomId())
            .put("device_id", deviceId)
            .put("seq", syncSeq)
            .put("client_ts", clientTs)
            .put("base_rev", baseRev)
        if (forceNextFullSync) {
            edit.put("payload", JSONObject()
                .put("kind", "text")
                .put("text", text)
            )
        } else if (patch != null) {
            edit.put("patch", JSONObject()
                .put("kind", "text")
                .put("start", patch.start)
                .put("end", patch.end)
                .put("text", patch.text)
            )
        }
        if (webSocket.send(edit.toString())) {
            trackPendingSend(syncSeq, clientTs, text)
            sendP2PEdit(edit)
            forceNextFullSync = false
        }
    }

    private fun buildTextPatch(before: String, after: String): TextPatch? {
        if (before == after) return null
        var start = 0
        val beforeLength = before.length
        val afterLength = after.length
        while (start < beforeLength && start < afterLength && before[start] == after[start]) {
            start += 1
        }
        var beforeEnd = beforeLength
        var afterEnd = afterLength
        while (beforeEnd > start && afterEnd > start && before[beforeEnd - 1] == after[afterEnd - 1]) {
            beforeEnd -= 1
            afterEnd -= 1
        }
        return TextPatch(start, beforeEnd, after.substring(start, afterEnd))
    }

    private fun sendLegacyEdit(webSocket: WebSocket, text: String) {
        val edit = JSONObject()
            .put("type", "content")
            .put("data", plainTextToLegacyHtml(text))
        webSocket.send(edit.toString())
    }

    private fun buildWebSocketUrl(value: String): String? {
        val uri = Uri.parse(value)
        val host = uri.host ?: return null
        val scheme = when (uri.scheme?.lowercase()) {
            "https", "wss" -> "wss"
            "http", "ws", null -> "ws"
            else -> return null
        }
        val authority = buildString {
            append(host)
            if (uri.port > 0) append(":").append(uri.port)
        }
        val path = uri.encodedPath
            ?.takeIf { it.isNotBlank() && it != "/" }
            ?: "/ws"
        return Uri.Builder()
            .scheme(scheme)
            .encodedAuthority(authority)
            .encodedPath(path)
            .build()
            .toString()
    }

    private fun plainTextToLegacyHtml(value: String): String {
        return TextUtils.htmlEncode(value).replace("\n", "<br>")
    }

    private fun legacyHtmlToText(value: String): String {
        return Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString()
            .trimEnd('\n')
    }

    private fun showMenuPanel() {
        dismissMenuPanel(animated = false)
        hideKeyboard()

        val panelWidth = ((root.width * 0.86f).toInt())
            .coerceAtMost(dp(380))
            .coerceAtLeast(dp(292))
        val drawerRoot = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        val drawerPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = drawerBackground(menuColor(), dp(28).toFloat())
            elevation = dp(12).toFloat()
            isClickable = true
            translationX = -panelWidth.toFloat()
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), 0, dp(18), dp(18))
        }

        val parsedServer = parseServer(serverUrl)
        val hostInput = serverHostInput(parsedServer?.host.orEmpty())
        val portInput = serverPortInput(parsedServer?.port.orEmpty())
        val localIdInput = localIdInput()
        val localPasswordInput = localPasswordInput()
        val targetIdInput = targetIdInput()
        val targetPasswordInput = targetPasswordInput()
        val tokenInput = accessTokenInput()
        menuHostInput = hostInput
        menuPortInput = portInput
        menuLocalIdInput = localIdInput
        menuLocalPasswordInput = localPasswordInput
        menuTargetIdInput = targetIdInput
        menuTargetPasswordInput = targetPasswordInput
        menuTokenInput = tokenInput
        val remoteSwitch = CheckBox(this).apply {
            isChecked = remoteEnabled
            setTextColor(primaryTextColor())
            buttonTintList = android.content.res.ColorStateList.valueOf(accentColor())
            setOnCheckedChangeListener { _, checked ->
                remoteEnabled = checked
                setRemoteControlsEnabled(checked, hostInput, portInput, tokenInput)
                prefs.edit().putBoolean(KEY_REMOTE_ENABLED, checked).apply()
                subtitleText.text = subtitleLabel()
                setStatusMessage(statusLabel())
                if (checked) {
                    connectSync()
                } else {
                    disconnectSync()
                }
            }
        }
        setRemoteControlsEnabled(remoteEnabled, hostInput, portInput, tokenInput)
        panel.addView(collapsibleMenuSection("输入") { content ->
            content.addView(settingRow("字体大小", fontSizeControl()))
            content.addView(settingRow("字体", fontFamilyControl()))
        })
        panel.addView(menuDivider())
        panel.addView(collapsibleMenuSection("本机 ID") { content ->
            content.addView(settingRow("ID", localIdInput))
            content.addView(settingRow("Password", localPasswordInput))
            content.addView(menuActions(
                menuAction("保存并同步", selected = true) {
                    saveMenuLocalIdentity()
                    hideKeyboard()
                }
            ))
        })
        panel.addView(menuDivider())
        panel.addView(collapsibleMenuSection("目标 ID") { content ->
            content.addView(settingRow("ID", targetIdInput))
            content.addView(settingRow("Password", targetPasswordInput))
            content.addView(menuActions(
                menuAction("连接目标", selected = true) {
                    saveMenuTargetIdentity()
                    hideKeyboard()
                },
                menuAction("扫一扫连接") {
                    dismissMenuPanel { startQrScan() }
                },
                menuAction("清除目标") {
                    clearTargetCredentials(targetIdInput, targetPasswordInput)
                }
            ))
        })
        panel.addView(menuDivider())
        panel.addView(collapsibleMenuSection("服务器配置", initiallyExpanded = false) { content ->
            content.addView(settingRow("远程服务器", remoteSwitch))
            content.addView(settingRow("IP/域名", hostInput))
            content.addView(settingRow("端口", portInput))
            content.addView(settingRow("Token", tokenInput))
            content.addView(menuActions(
                menuAction("更新服务器", selected = true) {
                    saveMenuServerInputs()
                    hideKeyboard()
                },
                menuAction("清除服务器") {
                    clearServer(hostInput, portInput, tokenInput)
                    remoteSwitch.isChecked = false
                }
            ))
            content.addView(menuSubSection("导出远程服务器"))
            content.addView(menuActions(
                menuAction("导出文件") {
                    exportRemoteServerConfigToFile()
                },
                menuAction("导出二维码") {
                    showRemoteServerConfigQr()
                }
            ))
            content.addView(menuSubSection("导入远程服务器"))
            content.addView(menuActions(
                menuAction("导入文件") {
                    importRemoteServerConfigFromFile()
                },
                menuAction("扫码导入") {
                    dismissMenuPanel { startQrScan(QrScanMode.IMPORT_REMOTE_SERVER) }
                }
            ))
        })
        panel.addView(menuDivider())
        panel.addView(collapsibleMenuSection("界面") { content ->
            content.addView(settingRow("颜色模式", menuAction(if (darkMode) "浅色模式" else "深色模式") {
                toggleColorMode()
            }))
        })

        val scroller = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            isClickable = true
            addView(panel, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        drawerPage.addView(menuHeader("设置"), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        drawerPage.addView(scroller, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        drawerPage.addView(menuFooter(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        drawerRoot.addView(drawerPage, FrameLayout.LayoutParams(
            panelWidth,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.START
        ))

        menuPopup = PopupWindow(
            drawerRoot,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            true
        ).apply {
            isOutsideTouchable = false
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(10).toFloat()
            setOnDismissListener {
                if (!menuDismissAnimating) {
                    menuPopup = null
                    menuDrawerRoot = null
                    menuDrawerPage = null
                    menuOverlayAnimator?.cancel()
                    menuOverlayAnimator = null
                }
            }
            showAtLocation(root, Gravity.START or Gravity.TOP, 0, 0)
        }
        menuDrawerRoot = drawerRoot
        menuDrawerPage = drawerPage
        drawerRoot.setOnClickListener { dismissMenuPanel() }
        drawerRoot.isFocusableInTouchMode = true
        drawerRoot.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismissMenuPanel()
                true
            } else {
                false
            }
        }
        drawerRoot.requestFocus()
        drawerRoot.post {
            animateDrawerOverlay(drawerRoot, 0, 96, MENU_ANIM_MS)
            drawerPage.animate()
                .translationX(0f)
                .setDuration(MENU_ANIM_MS)
                .setInterpolator(DecelerateInterpolator(1.4f))
                .start()
        }
    }

    private fun dismissMenuPanel(animated: Boolean = true, afterDismiss: (() -> Unit)? = null) {
        val popup = menuPopup
        val drawerRoot = menuDrawerRoot
        val drawerPage = menuDrawerPage
        if (popup == null || drawerRoot == null || drawerPage == null || !animated) {
            menuOverlayAnimator?.cancel()
            menuOverlayAnimator = null
            drawerPage?.animate()?.cancel()
            popup?.dismiss()
            menuPopup = null
            menuDrawerRoot = null
            menuDrawerPage = null
            menuDismissAnimating = false
            afterDismiss?.invoke()
            return
        }
        if (menuDismissAnimating) return
        menuDismissAnimating = true
        drawerPage.animate().cancel()
        animateDrawerOverlay(drawerRoot, 96, 0, MENU_ANIM_MS)
        drawerPage.animate()
            .translationX(-drawerPage.width.coerceAtLeast(1).toFloat())
            .setDuration(MENU_ANIM_MS)
            .setInterpolator(DecelerateInterpolator(1.1f))
            .withEndAction {
                popup.dismiss()
                menuPopup = null
                menuDrawerRoot = null
                menuDrawerPage = null
                menuOverlayAnimator = null
                menuDismissAnimating = false
                afterDismiss?.invoke()
            }
            .start()
    }

    private fun animateDrawerOverlay(view: View, fromAlpha: Int, toAlpha: Int, durationMs: Long) {
        menuOverlayAnimator?.cancel()
        menuOverlayAnimator = ValueAnimator.ofInt(fromAlpha, toAlpha).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener { animator ->
                view.setBackgroundColor(Color.argb(animator.animatedValue as Int, 0, 0, 0))
            }
            start()
        }
    }

    private fun menuHeader(textValue: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(26), dp(18), dp(12))
            addView(TextView(this@MainActivity).apply {
                text = textValue
                setTextColor(primaryTextColor())
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, dp(46), 1f))
            addView(ImageButton(this@MainActivity).apply {
                setImageResource(R.drawable.ic_scan_fast)
                clearColorFilter()
                background = roundedStrokeBackground(menuItemColor(), dp(12).toFloat(), subtleBorderColor())
                contentDescription = "扫一扫"
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(9), dp(9), dp(9), dp(9))
                setOnClickListener {
                    dismissMenuPanel { startQrScan() }
                }
            }, LinearLayout.LayoutParams(dp(46), dp(46)))
        }
    }

    private fun menuSection(textValue: String): TextView {
        return TextView(this).apply {
            text = textValue
            setTextColor(mutedTextColor())
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.04f
            setPadding(dp(4), dp(8), dp(4), dp(6))
        }
    }

    private fun menuSubSection(textValue: String): TextView {
        return menuSection(textValue).apply {
            setPadding(dp(4), dp(14), dp(4), dp(4))
        }
    }

    private fun collapsibleMenuSection(
        textValue: String,
        initiallyExpanded: Boolean = true,
        buildContent: (LinearLayout) -> Unit
    ): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        buildContent(content)

        val arrow = TextView(this).apply {
            text = if (initiallyExpanded) "-" else "+"
            setTextColor(primaryTextColor())
            textSize = 18f
            gravity = Gravity.CENTER
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setPadding(dp(4), dp(10), dp(2), dp(8))
            addView(TextView(this@MainActivity).apply {
                text = textValue
                setTextColor(primaryTextColor())
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0f
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(arrow, LinearLayout.LayoutParams(dp(28), dp(28)))
            setOnClickListener {
                setCollapsibleContentExpanded(content, arrow, content.visibility != View.VISIBLE)
            }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(content, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            if (!initiallyExpanded) content.visibility = View.GONE
        }
    }

    private fun setCollapsibleContentExpanded(content: View, indicator: TextView, expanded: Boolean) {
        if (expanded && content.visibility == View.VISIBLE) return
        if (!expanded && content.visibility != View.VISIBLE) return

        val parentWidth = ((content.parent as? View)?.width ?: root.width).coerceAtLeast(dp(260))
        val widthSpec = View.MeasureSpec.makeMeasureSpec(parentWidth, View.MeasureSpec.AT_MOST)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        content.measure(widthSpec, heightSpec)
        val targetHeight = content.measuredHeight.coerceAtLeast(1)
        val startHeight = if (expanded) 0 else content.height.coerceAtLeast(targetHeight)
        val endHeight = if (expanded) targetHeight else 0
        val params = content.layoutParams

        if (expanded) {
            content.visibility = View.VISIBLE
            content.alpha = 0f
            params.height = 0
            content.layoutParams = params
        }
        indicator.text = if (expanded) "-" else "+"
        ValueAnimator.ofInt(startHeight, endHeight).apply {
            duration = SECTION_ANIM_MS
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener { animator ->
                val value = animator.animatedValue as Int
                params.height = value
                content.layoutParams = params
                content.alpha = if (expanded) {
                    value.toFloat() / targetHeight
                } else {
                    value.toFloat() / startHeight.coerceAtLeast(1)
                }.coerceIn(0f, 1f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    params.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    content.layoutParams = params
                    content.alpha = 1f
                    if (!expanded) content.visibility = View.GONE
                }
            })
            start()
        }
    }

    private fun settingRow(label: String, control: View): LinearLayout {
        return LinearLayout(this).apply {
            if (control is CheckBox) {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(10))
                addView(TextView(this@MainActivity).apply {
                    text = label
                    setTextColor(primaryTextColor())
                    textSize = 15f
                    gravity = Gravity.CENTER_VERTICAL
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, dp(50), 1f))
                addView(control, LinearLayout.LayoutParams(dp(54), dp(50)))
                return@apply
            }

            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            setPadding(0, dp(8), 0, dp(12))
            addView(TextView(this@MainActivity).apply {
                text = label
                setTextColor(mutedTextColor())
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(6)
            })
            addView(control, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                if (control is EditText) dp(52) else ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun fontSizeControl(): LinearLayout {
        val value = TextView(this).apply {
            text = editorFontSize.toInt().toString()
            setTextColor(primaryTextColor())
            textSize = 14f
            gravity = Gravity.CENTER
        }
        fun changeFont(delta: Float) {
            editorFontSize = (editorFontSize + delta).coerceIn(14f, 30f)
            value.text = editorFontSize.toInt().toString()
            prefs.edit().putFloat(KEY_FONT_SIZE, editorFontSize).apply()
            applyEditorFont()
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(menuAction("-") { changeFont(-1f) }, LinearLayout.LayoutParams(dp(40), dp(36)))
            addView(value, LinearLayout.LayoutParams(dp(48), dp(36)))
            addView(menuAction("+") { changeFont(1f) }, LinearLayout.LayoutParams(dp(40), dp(36)))
        }
    }

    private fun fontFamilyControl(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val choices = listOf(
                FONT_DEFAULT to "默认",
                FONT_SERIF to "衬线",
                FONT_MONO to "等宽"
            )
            choices.forEachIndexed { index, (value, label) ->
                addView(menuAction(label, editorFontFamily == value) {
                    editorFontFamily = value
                    prefs.edit().putString(KEY_FONT_FAMILY, value).apply()
                    applyEditorFont()
                    dismissMenuPanel(animated = false) { showMenuPanel() }
                }, LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                    if (index > 0) leftMargin = dp(6)
                })
            }
        }
    }

    private fun serverHostInput(value: String): EditText {
        return menuEditText(value, "服务器 IP 或域名", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
    }

    private fun serverPortInput(value: String): EditText {
        return menuEditText(value, "8787", InputType.TYPE_CLASS_NUMBER).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(5))
        }
    }

    private fun localIdInput(): EditText {
        return menuEditText(
            localSyncId,
            "Local ID",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            enabled = true
        ).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(128))
        }
    }

    private fun localPasswordInput(): EditText {
        return menuPasswordEditText(
            localSyncPassword,
            "Local Password",
            enabled = true
        )
    }

    private fun targetIdInput(): EditText {
        return menuEditText(
            targetSyncId,
            "Target ID",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            enabled = true
        ).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(128))
        }
    }

    private fun targetPasswordInput(): EditText {
        return menuPasswordEditText(
            targetSyncPassword,
            "Target Password",
            enabled = true
        )
    }

    private fun accessTokenInput(): EditText {
        return menuPasswordEditText(
            accessToken,
            "可选，服务端要求时填写",
            enabled = remoteEnabled
        )
    }

    private fun menuPasswordEditText(
        value: String,
        placeholder: String,
        enabled: Boolean = remoteEnabled
    ): EditText {
        return menuEditText(
            value,
            placeholder,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            enabled
        ).apply {
            attachPasswordVisibilityToggle(this)
        }
    }

    private fun menuEditText(
        value: String,
        placeholder: String,
        inputKind: Int,
        enabled: Boolean = remoteEnabled
    ): EditText {
        return EditText(this).apply {
            setText(value)
            hint = placeholder
            setSingleLine(true)
            textSize = 15f
            setTextColor(primaryTextColor())
            setHintTextColor(mutedTextColor())
            inputType = inputKind
            imeOptions = EditorInfo.IME_ACTION_DONE
            minHeight = dp(52)
            background = roundedStrokeBackground(menuItemColor(), dp(12).toFloat(), subtleBorderColor())
            setPadding(dp(14), 0, dp(14), 0)
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.62f
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    saveMenuServerInputs()
                    hideKeyboard()
                    true
                } else {
                    false
                }
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) saveMenuServerInputs()
            }
        }
    }

    private fun attachPasswordVisibilityToggle(input: EditText) {
        var visible = false

        fun applyVisibility() {
            input.inputType = InputType.TYPE_CLASS_TEXT or if (visible) {
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            input.typeface = Typeface.DEFAULT
            input.setSelection(input.text?.length ?: 0)
            input.setCompoundDrawablesWithIntrinsicBounds(
                0,
                0,
                if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                0
            )
            input.compoundDrawablePadding = dp(10)
            input.compoundDrawables[2]?.setTint(mutedTextColor())
        }

        applyVisibility()
        input.setOnTouchListener { view, event ->
            if (event.action != MotionEvent.ACTION_UP || !input.isEnabled) return@setOnTouchListener false
            val icon = input.compoundDrawables[2] ?: return@setOnTouchListener false
            val iconWidth = icon.intrinsicWidth.coerceAtLeast(dp(24))
            val iconStart = input.width - input.paddingRight - iconWidth - dp(10)
            if (event.x < iconStart) return@setOnTouchListener false

            visible = !visible
            applyVisibility()
            view.performClick()
            true
        }
    }

    private fun menuActions(vararg actions: View): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
            actions.forEachIndexed { index, view ->
                addView(view, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    if (index > 0) leftMargin = dp(8)
                })
            }
        }
    }

    private fun menuAction(textValue: String, selected: Boolean = false, action: () -> Unit): TextView {
        return TextView(this).apply {
            text = textValue
            setTextColor(if (selected) Color.WHITE else primaryTextColor())
            textSize = 14f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            minHeight = dp(42)
            setPadding(dp(10), 0, dp(10), 0)
            background = roundedStrokeBackground(
                if (selected) accentColor() else menuItemColor(),
                dp(11).toFloat(),
                if (selected) accentColor() else subtleBorderColor()
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }
    }

    private fun menuFooter(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), 0, dp(18), dp(14))
            addView(View(this@MainActivity).apply {
                setBackgroundColor(subtleBorderColor())
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                bottomMargin = dp(10)
            })

            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(ImageButton(this@MainActivity).apply {
                setImageResource(R.drawable.ic_github)
                clearColorFilter()
                background = roundedStrokeBackground(menuItemColor(), dp(10).toFloat(), subtleBorderColor())
                contentDescription = "GitHub"
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setOnClickListener { openUrl("https://github.com/wjxjmj/syncinput") }
            }, LinearLayout.LayoutParams(dp(40), dp(40)))

            row.addView(TextView(this@MainActivity).apply {
                text = "v${appVersionName()}"
                setTextColor(mutedTextColor())
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
            }, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
            })

            row.addView(menuAction("检查更新") {
                openUrl("https://github.com/wjxjmj/syncinput/releases")
            }, LinearLayout.LayoutParams(dp(112), dp(38)))
            addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    @Suppress("DEPRECATION")
    private fun appVersionName(): String {
        return runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"
        }.getOrDefault("0.0.0")
    }

    private fun menuDivider(): View {
        return View(this).apply {
            setBackgroundColor(subtleBorderColor())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(1)
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(4)
            }
        }
    }

    private fun buildRemoteServerConfigJson(config: RemoteServerConfig): JSONObject {
        return JSONObject()
            .put("type", "syncinput.remote-server")
            .put("v", 1)
            .put("server", config.server)
            .put("host", config.host)
            .put("port", config.port)
            .put("access_token", config.accessToken)
            .put("exported_at", System.currentTimeMillis())
    }

    private fun buildRemoteServerConfigUri(config: RemoteServerConfig): String {
        return Uri.Builder()
            .scheme("syncinput")
            .authority("server")
            .appendQueryParameter("v", "1")
            .appendQueryParameter("server", config.server)
            .appendQueryParameter("host", config.host)
            .appendQueryParameter("port", config.port)
            .appendQueryParameter("access_token", config.accessToken)
            .build()
            .toString()
    }

    private fun exportRemoteServerConfigToFile() {
        val config = currentRemoteServerConfig() ?: return
        pendingRemoteServerExportText = buildRemoteServerConfigJson(config).toString(2)
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "syncinput-remote-server.json")
        }
        try {
            startActivityForResult(intent, REQUEST_EXPORT_REMOTE_SERVER_FILE)
        } catch (err: Exception) {
            pendingRemoteServerExportText = null
            Log.w(TAG, "open remote server export picker failed", err)
            setStatusMessage("无法打开文件导出")
        }
    }

    private fun handleExportRemoteServerFileResult(resultCode: Int, data: Intent?) {
        val text = pendingRemoteServerExportText
        pendingRemoteServerExportText = null
        if (resultCode != RESULT_OK || data?.data == null || text == null) {
            setStatusMessage("服务器配置导出已取消")
            return
        }
        try {
            contentResolver.openOutputStream(data.data!!)?.use { stream ->
                OutputStreamWriter(stream, StandardCharsets.UTF_8).use { writer ->
                    writer.write(text)
                }
            } ?: error("openOutputStream returned null")
            setStatusMessage("服务器配置文件已导出")
        } catch (err: Exception) {
            Log.w(TAG, "write remote server export failed", err)
            setStatusMessage("服务器配置导出失败")
        }
    }

    private fun importRemoteServerConfigFromFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQUEST_IMPORT_REMOTE_SERVER_FILE)
        } catch (err: Exception) {
            Log.w(TAG, "open remote server import picker failed", err)
            setStatusMessage("无法打开文件导入")
        }
    }

    private fun handleImportRemoteServerFileResult(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data?.data == null) {
            setStatusMessage("服务器配置导入已取消")
            return
        }
        try {
            val text = contentResolver.openInputStream(data.data!!)?.use { stream ->
                stream.bufferedReader(StandardCharsets.UTF_8).use { reader -> reader.readText() }
            } ?: error("openInputStream returned null")
            importRemoteServerConfigText(text)
        } catch (err: Exception) {
            Log.w(TAG, "read remote server import failed", err)
            setStatusMessage("服务器配置读取失败")
        }
    }

    private fun showRemoteServerConfigQr() {
        val config = currentRemoteServerConfig() ?: return
        dismissMenuPanel(animated = false)
        val dialog = Dialog(this)
        val qrSize = dp(238)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(20))
            background = drawerBackground(menuColor(), dp(22).toFloat())
            addView(TextView(this@MainActivity).apply {
                text = "远程服务器"
                setTextColor(primaryTextColor())
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            addView(ImageView(this@MainActivity).apply {
                setImageBitmap(makeQrBitmap(buildRemoteServerConfigUri(config), qrSize))
                adjustViewBounds = true
                background = roundedStrokeBackground(Color.WHITE, dp(14).toFloat(), subtleBorderColor())
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }, LinearLayout.LayoutParams(qrSize, qrSize).apply {
                topMargin = dp(18)
            })
            addView(TextView(this@MainActivity).apply {
                text = displayServer(config.server)
                setTextColor(mutedTextColor())
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(14)
            })
            addView(menuAction("关闭") { dialog.dismiss() }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(42)
            ).apply {
                topMargin = dp(16)
            })
        }
        dialog.setContentView(content)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
    }

    private fun makeQrBitmap(value: String, size: Int): Bitmap {
        val matrix = MultiFormatWriter().encode(value, BarcodeFormat.QR_CODE, size, size)
        val pixels = IntArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                pixels[y * size + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, size, 0, 0, size, size)
        }
    }

    private fun currentRemoteServerConfig(): RemoteServerConfig? {
        val parsedCurrent = parseServer(serverUrl)
        val hostRaw = menuHostInput?.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: parsedCurrent?.host.orEmpty()
        val portRaw = menuPortInput?.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: parsedCurrent?.port.orEmpty()
        val tokenRaw = menuTokenInput?.text?.toString()?.trim() ?: accessToken
        if (hostRaw.isBlank()) {
            setStatusMessage("服务器地址为空")
            return null
        }
        if (portRaw.isNotBlank()) {
            val portNumber = portRaw.toIntOrNull()
            if (portNumber == null || portNumber !in 1..65535) {
                setStatusMessage("端口无效")
                return null
            }
        }
        val parsed = if (hostRaw.contains("://") || hostRaw.contains("/")) {
            parseServer(hostRaw)
        } else {
            parseServer("http://$hostRaw${if (portRaw.isNotBlank()) ":$portRaw" else ""}")
        }
        if (parsed == null) {
            setStatusMessage("服务器地址无效")
            return null
        }
        return RemoteServerConfig(parsed.url, parsed.host, parsed.port, tokenRaw)
    }

    private fun importRemoteServerConfigText(raw: String) {
        val config = parseRemoteServerConfig(raw)
        if (config == null) {
            setStatusMessage("服务器配置格式无效")
            return
        }
        applyRemoteServerConfig(config)
    }

    private fun parseRemoteServerConfig(raw: String): RemoteServerConfig? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("syncinput://", ignoreCase = true)) {
            val uri = Uri.parse(trimmed)
            if (!uri.host.equals("server", ignoreCase = true) &&
                !uri.host.equals("connect", ignoreCase = true)
            ) return null
            return remoteServerConfigFromValues(
                uri.getQueryParameter("server") ?: uri.getQueryParameter("url"),
                uri.getQueryParameter("host") ?: uri.getQueryParameter("ip"),
                uri.getQueryParameter("port"),
                uri.getQueryParameter("access_token") ?: uri.getQueryParameter("token")
            )
        }
        return try {
            val json = JSONObject(trimmed)
            val type = json.optString("type")
            if (type.isNotBlank() &&
                type != "syncinput.remote-server" &&
                type != "syncinput.remote_server"
            ) return null
            remoteServerConfigFromValues(
                json.optString("server").ifBlank { json.optString("url") },
                json.optString("host").ifBlank { json.optString("ip") },
                json.optString("port"),
                json.optString("access_token").ifBlank { json.optString("token") }
            )
        } catch (_: JSONException) {
            parseServer(trimmed)?.let {
                RemoteServerConfig(it.url, it.host, it.port, it.token.orEmpty())
            }
        }
    }

    private fun remoteServerConfigFromValues(
        serverRaw: String?,
        hostRaw: String?,
        portRaw: String?,
        tokenRaw: String?
    ): RemoteServerConfig? {
        val server = serverRaw?.trim().orEmpty()
        val host = hostRaw?.trim().orEmpty()
        val port = portRaw?.trim().orEmpty()
        val parsed = when {
            server.isNotBlank() -> parseServer(server)
            host.isNotBlank() -> {
                if (port.isNotBlank() && port.toIntOrNull()?.let { it !in 1..65535 } != false) {
                    null
                } else {
                    parseServer("http://$host${if (port.isNotBlank()) ":$port" else ""}")
                }
            }
            else -> null
        } ?: return null
        return RemoteServerConfig(parsed.url, parsed.host, parsed.port, tokenRaw?.trim().orEmpty())
    }

    private fun applyRemoteServerConfig(config: RemoteServerConfig) {
        serverUrl = config.server
        accessToken = config.accessToken
        remoteEnabled = true
        prefs.edit()
            .putString(KEY_SERVER_URL, serverUrl)
            .putString(KEY_ACCESS_TOKEN, accessToken)
            .putBoolean(KEY_REMOTE_ENABLED, true)
            .apply()
        menuHostInput?.setText(config.host)
        menuPortInput?.setText(config.port)
        menuTokenInput?.setText(config.accessToken)
        subtitleText.text = subtitleLabel()
        setStatusMessage("远程服务器配置已导入")
        startTucaoCycle(false)
        connectSync()
    }

    private fun saveMenuServerInputs() {
        val hostInput = menuHostInput ?: return
        val portInput = menuPortInput ?: return
        val localIdInput = menuLocalIdInput ?: return
        val localPasswordInput = menuLocalPasswordInput ?: return
        val targetIdInput = menuTargetIdInput ?: return
        val targetPasswordInput = menuTargetPasswordInput ?: return
        val tokenInput = menuTokenInput ?: return
        saveServerInputs(
            hostInput.text?.toString().orEmpty(),
            portInput.text?.toString().orEmpty(),
            localIdInput.text?.toString().orEmpty(),
            localPasswordInput.text?.toString().orEmpty(),
            targetIdInput.text?.toString().orEmpty(),
            targetPasswordInput.text?.toString().orEmpty(),
            tokenInput.text?.toString().orEmpty(),
            hostInput,
            portInput,
            localIdInput,
            localPasswordInput,
            targetIdInput,
            targetPasswordInput
        )
    }

    private fun saveMenuLocalIdentity() {
        val localIdInput = menuLocalIdInput ?: return
        val localPasswordInput = menuLocalPasswordInput ?: return
        if (!saveLocalCredentials(
                localIdInput.text?.toString().orEmpty(),
                localPasswordInput.text?.toString().orEmpty(),
                localIdInput,
                localPasswordInput
            )
        ) {
            return
        }
        subtitleText.text = subtitleLabel()
        startTucaoCycle(false)
        if (remoteEnabled && serverUrl.isNotBlank()) {
            setStatusMessage("本机 ID 已保存，正在同步到服务器")
            if (targetSyncId.isNotBlank()) {
                syncLocalIdentityToServer()
            }
            connectSync()
        } else {
            setStatusMessage("本机 ID 已保存")
        }
    }

    private fun saveMenuTargetIdentity() {
        val targetIdInput = menuTargetIdInput ?: return
        val targetPasswordInput = menuTargetPasswordInput ?: return
        if (!saveTargetCredentials(
                targetIdInput.text?.toString().orEmpty(),
                targetPasswordInput.text?.toString().orEmpty(),
                targetIdInput,
                targetPasswordInput
            )
        ) {
            return
        }
        subtitleText.text = subtitleLabel()
        startTucaoCycle(false)
        if (remoteEnabled && serverUrl.isNotBlank()) {
            setStatusMessage(
                if (targetSyncId.isBlank()) {
                    "目标 ID 已清空，正在连接本机 ID"
                } else {
                    "正在连接目标 ID"
                }
            )
            connectSync()
        } else {
            setStatusMessage("目标 ID 已保存")
        }
    }

    private fun saveServerInputs(
        hostRaw: String,
        portRaw: String,
        localIdRaw: String,
        localPasswordRaw: String,
        targetIdRaw: String,
        targetPasswordRaw: String,
        tokenRaw: String,
        hostInput: EditText? = null,
        portInput: EditText? = null,
        localIdInput: EditText? = null,
        localPasswordInput: EditText? = null,
        targetIdInput: EditText? = null,
        targetPasswordInput: EditText? = null
    ) {
        val host = hostRaw.trim()
        val port = portRaw.trim()
        if (!saveRoomCredentials(
                localIdRaw,
                localPasswordRaw,
                targetIdRaw,
                targetPasswordRaw,
                localIdInput,
                localPasswordInput,
                targetIdInput,
                targetPasswordInput
            )
        ) {
            return
        }
        accessToken = tokenRaw.trim()
        prefs.edit().putString(KEY_ACCESS_TOKEN, accessToken).apply()

        if (host.isBlank()) {
            serverUrl = ""
            prefs.edit()
                .remove(KEY_SERVER_URL)
                .putBoolean(KEY_REMOTE_ENABLED, remoteEnabled)
                .apply()
            subtitleText.text = subtitleLabel()
            setStatusMessage(statusLabel())
            return
        }

        if (port.isNotBlank()) {
            val portNumber = port.toIntOrNull()
            if (portNumber == null || portNumber !in 1..65535) {
                setStatusMessage("端口无效")
                return
            }
        }

        val parsed = if (host.contains("://") || host.contains("/")) {
            parseServer(host)
        } else {
            parseServer("http://$host${if (port.isNotBlank()) ":$port" else ""}")
        }
        if (parsed == null) {
            setStatusMessage("服务器地址无效")
            return
        }

        serverUrl = parsed.url
        remoteEnabled = true
        prefs.edit()
            .putString(KEY_SERVER_URL, serverUrl)
            .putString(KEY_ACCESS_TOKEN, accessToken)
            .putBoolean(KEY_REMOTE_ENABLED, true)
            .apply()

        if (hostInput != null && hostInput.text?.toString() != parsed.host) {
            hostInput.setText(parsed.host)
            hostInput.setSelection(hostInput.text?.length ?: 0)
        }
        if (portInput != null && portInput.text?.toString() != parsed.port) {
            portInput.setText(parsed.port)
            portInput.setSelection(portInput.text?.length ?: 0)
        }
        subtitleText.text = subtitleLabel()
        setStatusMessage(statusLabel())
        startTucaoCycle(false)
        connectSync()
    }

    private fun saveLocalCredentials(
        localIdRaw: String,
        localPasswordRaw: String,
        localIdInput: EditText? = null,
        localPasswordInput: EditText? = null
    ): Boolean {
        val normalizedLocalId = normalizeRoomId(localIdRaw)
        if (normalizedLocalId == null) {
            setStatusMessage("本机 ID 无效")
            return false
        }
        val normalizedLocalPassword = localPasswordRaw.trim()
        if (normalizedLocalPassword.isEmpty()) {
            setStatusMessage("本机密码不能为空")
            return false
        }

        localSyncId = normalizedLocalId
        localSyncPassword = normalizedLocalPassword
        prefs.edit()
            .putString(KEY_ROOM_ID, localSyncId)
            .putString(KEY_ROOM_PASSWORD, localSyncPassword)
            .apply()
        syncCredentialInput(localIdInput, localSyncId)
        syncCredentialInput(localPasswordInput, localSyncPassword)
        return true
    }

    private fun saveTargetCredentials(
        targetIdRaw: String,
        targetPasswordRaw: String,
        targetIdInput: EditText? = null,
        targetPasswordInput: EditText? = null
    ): Boolean {
        val targetIdTrimmed = targetIdRaw.trim()
        val normalizedTargetId = if (targetIdTrimmed.isEmpty()) "" else normalizeRoomId(targetIdTrimmed)
        if (normalizedTargetId == null) {
            setStatusMessage("目标 ID 无效")
            return false
        }
        val normalizedTargetPassword = targetPasswordRaw.trim()
        if (normalizedTargetId.isNotEmpty() && normalizedTargetPassword.isEmpty()) {
            setStatusMessage("目标密码不能为空")
            return false
        }

        targetSyncId = normalizedTargetId
        targetSyncPassword = if (targetSyncId.isEmpty()) "" else normalizedTargetPassword
        prefs.edit()
            .putString(KEY_TARGET_ROOM_ID, targetSyncId)
            .putString(KEY_TARGET_ROOM_PASSWORD, targetSyncPassword)
            .apply()
        syncCredentialInput(targetIdInput, targetSyncId)
        syncCredentialInput(targetPasswordInput, targetSyncPassword)
        return true
    }

    private fun saveRoomCredentials(
        localIdRaw: String,
        localPasswordRaw: String,
        targetIdRaw: String,
        targetPasswordRaw: String,
        localIdInput: EditText? = null,
        localPasswordInput: EditText? = null,
        targetIdInput: EditText? = null,
        targetPasswordInput: EditText? = null
    ): Boolean {
        val normalizedLocalId = normalizeRoomId(localIdRaw)
        if (normalizedLocalId == null) {
            setStatusMessage("Local ID invalid")
            return false
        }
        val normalizedLocalPassword = localPasswordRaw.trim()
        if (normalizedLocalPassword.isEmpty()) {
            setStatusMessage("Local password required")
            return false
        }

        val targetIdTrimmed = targetIdRaw.trim()
        val normalizedTargetId = if (targetIdTrimmed.isEmpty()) "" else normalizeRoomId(targetIdTrimmed)
        if (normalizedTargetId == null) {
            setStatusMessage("Target ID invalid")
            return false
        }
        val normalizedTargetPassword = targetPasswordRaw.trim()
        if (normalizedTargetId.isNotEmpty() && normalizedTargetPassword.isEmpty()) {
            setStatusMessage("Target password required")
            return false
        }

        localSyncId = normalizedLocalId
        localSyncPassword = normalizedLocalPassword
        targetSyncId = normalizedTargetId
        targetSyncPassword = if (targetSyncId.isEmpty()) "" else normalizedTargetPassword
        prefs.edit()
            .putString(KEY_ROOM_ID, localSyncId)
            .putString(KEY_ROOM_PASSWORD, localSyncPassword)
            .putString(KEY_TARGET_ROOM_ID, targetSyncId)
            .putString(KEY_TARGET_ROOM_PASSWORD, targetSyncPassword)
            .apply()
        syncCredentialInput(localIdInput, localSyncId)
        syncCredentialInput(localPasswordInput, localSyncPassword)
        syncCredentialInput(targetIdInput, targetSyncId)
        syncCredentialInput(targetPasswordInput, targetSyncPassword)
        return true
    }

    private fun syncCredentialInput(input: EditText?, value: String) {
        if (input != null && input.text?.toString() != value) {
            input.setText(value)
            input.setSelection(input.text?.length ?: 0)
        }
    }

    private fun clearServer(
        hostInput: EditText? = null,
        portInput: EditText? = null,
        tokenInput: EditText? = null
    ) {
        serverUrl = ""
        remoteEnabled = false
        accessToken = ""
        prefs.edit()
            .remove(KEY_SERVER_URL)
            .remove(KEY_ACCESS_TOKEN)
            .putBoolean(KEY_REMOTE_ENABLED, false)
            .apply()
        hostInput?.setText("")
        portInput?.setText("")
        tokenInput?.setText("")
        setRemoteControlsEnabled(false, hostInput, portInput, tokenInput)
        subtitleText.text = subtitleLabel()
        setStatusMessage(statusLabel())
        startTucaoCycle(false)
        disconnectSync()
    }

    private fun clearTargetCredentials(
        targetIdInput: EditText? = null,
        targetPasswordInput: EditText? = null
    ) {
        targetSyncId = ""
        targetSyncPassword = ""
        prefs.edit()
            .remove(KEY_TARGET_ROOM_ID)
            .remove(KEY_TARGET_ROOM_PASSWORD)
            .apply()
        targetIdInput?.setText("")
        targetPasswordInput?.setText("")
        setStatusMessage("Target cleared")
        if (remoteEnabled && serverUrl.isNotBlank()) {
            connectSync()
        }
    }

    private fun setRemoteControlsEnabled(enabled: Boolean, vararg controls: EditText?) {
        controls.forEach { control ->
            control?.isEnabled = enabled
            control?.alpha = if (enabled) 1f else 0.52f
        }
    }

    private fun openUrl(url: String) {
        dismissMenuPanel {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
    }

    private fun applyEditorFont() {
        if (!::editor.isInitialized) return
        editor.textSize = editorFontSize
        editor.typeface = typefaceFor(editorFontFamily)
    }

    private fun typefaceFor(value: String): Typeface {
        return when (value) {
            FONT_SERIF -> Typeface.SERIF
            FONT_MONO -> Typeface.MONOSPACE
            else -> Typeface.DEFAULT
        }
    }

    private fun toggleColorMode() {
        darkMode = !darkMode
        prefs.edit().putBoolean(KEY_DARK_MODE, darkMode).apply()
        configureWindow(window)
        root.setBackgroundColor(pageColor())
        inputPanel.background = panelBackground(panelCornerRadius)
        dismissMenuPanel(animated = false)
        if (::themeButton.isInitialized) themeButton.setImageResource(themeIcon())
        editor.setTextColor(primaryTextColor())
        editor.setHintTextColor(mutedTextColor())
        titleText.setTextColor(primaryTextColor())
        subtitleText.setTextColor(mutedTextColor())
        welcomeTitle.setTextColor(primaryTextColor())
        welcomeSubtitle.setTextColor(mutedTextColor())
        statusText.setTextColor(Color.rgb(250, 127, 81))
        tintImageButtons(root, primaryTextColor())
        if (::themeButton.isInitialized) themeButton.clearColorFilter()
        updateConnectionLight()
    }

    private fun expandInput() {
        if (expanded || root.height == 0) return
        expanded = true
        inputPanel.bringToFront()
        animatePanel(expanding = true)
    }

    private fun collapseInput() {
        if (!expanded) return
        expanded = false
        editor.clearFocus()
        hideKeyboard()
        animatePanel(expanding = false)
    }

    private fun animatePanel(expanding: Boolean) {
        panelAnimator?.cancel()
        val params = inputPanel.layoutParams as FrameLayout.LayoutParams
        val startHeight = inputPanel.height.takeIf { it > 0 } ?: params.height
        val targetHeight = if (expanding) root.height else collapsedHeight
        val startRadius = panelCornerRadius
        val targetRadius = if (expanding) 0f else dp(30).toFloat()
        val startWelcomeAlpha = welcome.alpha
        val targetWelcomeAlpha = if (expanding) 0f else 1f
        val startHeaderAlpha = header.alpha
        val targetHeaderAlpha = if (expanding) 0f else 1f
        val startWelcomeY = welcome.translationY
        val targetWelcomeY = if (expanding) -dp(28).toFloat() else 0f

        panelAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PANEL_ANIM_MS
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { animator ->
                val t = animator.animatedValue as Float
                params.height = lerp(startHeight.toFloat(), targetHeight.toFloat(), t).toInt()
                inputPanel.layoutParams = params
                panelCornerRadius = lerp(startRadius, targetRadius, t)
                inputPanel.background = panelBackground(panelCornerRadius)
                welcome.alpha = lerp(startWelcomeAlpha, targetWelcomeAlpha, t)
                welcome.translationY = lerp(startWelcomeY, targetWelcomeY, t)
                header.alpha = lerp(startHeaderAlpha, targetHeaderAlpha, t)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationEnd(animation: Animator) {
                    if (cancelled) return
                    params.height = targetHeight
                    inputPanel.layoutParams = params
                    panelCornerRadius = targetRadius
                    inputPanel.background = panelBackground(panelCornerRadius)
                    welcome.alpha = targetWelcomeAlpha
                    welcome.translationY = targetWelcomeY
                    header.alpha = targetHeaderAlpha
                    panelAnimator = null
                    if (expanding && editor.hasFocus()) {
                        editor.postDelayed({ showKeyboard() }, 40L)
                    }
                }

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                    panelAnimator = null
                }
            })
            if (expanding && editor.hasFocus()) {
                editor.postDelayed({ showKeyboard() }, 120L)
            }
            start()
        }
    }

    private fun panelBackground(radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(panelColor())
            cornerRadii = floatArrayOf(radius, radius, radius, radius, 0f, 0f, 0f, 0f)
        }
    }

    private fun roundedBackground(color: Int, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }
    }

    private fun drawerBackground(color: Int, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadii = floatArrayOf(0f, 0f, radius, radius, radius, radius, 0f, 0f)
        }
    }

    private fun roundedStrokeBackground(color: Int, radius: Float, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
            setStroke(dp(1), strokeColor)
        }
    }

    private fun tintImageButtons(view: View, color: Int) {
        if (::themeButton.isInitialized && view === themeButton) return
        if (::connectionLightButton.isInitialized && view === connectionLightButton) return
        if (view is ImageButton) view.setColorFilter(color)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                tintImageButtons(view.getChildAt(index), color)
            }
        }
    }

    private fun pageColor(): Int {
        return if (darkMode) Color.rgb(0, 0, 0) else Color.rgb(250, 250, 250)
    }

    private fun panelColor(): Int {
        return if (darkMode) Color.rgb(12, 12, 14) else Color.rgb(245, 245, 247)
    }

    private fun menuColor(): Int {
        return if (darkMode) Color.rgb(24, 24, 28) else Color.rgb(255, 255, 255)
    }

    private fun menuItemColor(): Int {
        return if (darkMode) Color.rgb(36, 36, 40) else Color.rgb(245, 245, 247)
    }

    private fun subtleBorderColor(): Int {
        return if (darkMode) Color.rgb(54, 54, 60) else Color.rgb(226, 226, 232)
    }

    private fun accentColor(): Int {
        return Color.rgb(250, 127, 81)
    }

    private fun primaryTextColor(): Int {
        return if (darkMode) Color.rgb(224, 224, 224) else Color.rgb(30, 30, 30)
    }

    private fun mutedTextColor(): Int {
        return if (darkMode) Color.rgb(86, 86, 86) else Color.rgb(172, 172, 172)
    }

    private fun showKeyboard() {
        editor.post {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(editor.windowToken, 0)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && handleBackKey(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun handleBackKey(event: KeyEvent? = null): Boolean {
        if (!expanded) return false
        if (event == null || event.action == KeyEvent.ACTION_UP) {
            collapseInput()
        }
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!handleBackKey()) super.onBackPressed()
    }

    override fun onDestroy() {
        disconnectSync()
        if (::root.isInitialized) root.removeCallbacks(tucaoTicker)
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density + 0.5f).toInt()
    }

    private fun lerp(start: Float, end: Float, t: Float): Float {
        return start + (end - start) * t
    }

    private class BackAwareEditText(
        context: Context,
        private val onBackKey: (KeyEvent) -> Boolean
    ) : EditText(context) {
        override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK && onBackKey(event)) {
                return true
            }
            return super.onKeyPreIme(keyCode, event)
        }
    }

    private data class ParsedServer(
        val url: String,
        val host: String,
        val port: String,
        val token: String?,
        val roomId: String?,
        val roomPassword: String?
    )

    private data class TextPatch(
        val start: Int,
        val end: Int,
        val text: String
    )

    private data class PendingSync(
        val clientTs: Long,
        val text: String
    )

    private data class RemoteServerConfig(
        val server: String,
        val host: String,
        val port: String,
        val accessToken: String
    )

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private enum class SyncProtocol {
        UNKNOWN,
        REMOTE,
        LEGACY
    }

    private enum class QrScanMode {
        CONNECT,
        IMPORT_REMOTE_SERVER
    }

    private companion object {
        const val TAG = "SyncInput"
        const val PREFS_NAME = "syncinput"
        const val KEY_SERVER_URL = "serverUrl"
        const val KEY_ACCESS_TOKEN = "accessToken"
        const val KEY_ROOM_ID = "roomId"
        const val KEY_ROOM_PASSWORD = "roomPassword"
        const val KEY_TARGET_ROOM_ID = "targetRoomId"
        const val KEY_TARGET_ROOM_PASSWORD = "targetRoomPassword"
        const val KEY_DEVICE_ID = "deviceId"
        const val KEY_REMOTE_ENABLED = "remoteEnabled"
        const val KEY_DARK_MODE = "darkMode"
        const val KEY_FONT_SIZE = "fontSize"
        const val KEY_FONT_FAMILY = "fontFamily"
        const val FONT_DEFAULT = "default"
        const val FONT_SERIF = "serif"
        const val FONT_MONO = "mono"
        const val DEFAULT_FONT_SIZE = 21f
        const val DEFAULT_ROOM_ID = "default"
        const val ANDROID_NATIVE_P2P_ENABLED = false
        const val SYNC_DEBOUNCE_MS = 60L
        const val MAX_PENDING_SENDS = 64
        const val MAX_SEEN_REMOTE_EDITS = 256
        const val RECONNECT_DELAY_MS = 2000L
        const val PANEL_ANIM_MS = 360L
        const val MENU_ANIM_MS = 240L
        const val SECTION_ANIM_MS = 180L
        const val REQUEST_EXPORT_REMOTE_SERVER_FILE = 7101
        const val REQUEST_IMPORT_REMOTE_SERVER_FILE = 7102
        const val UDP_CONTROL_MAX_BYTES = 16 * 1024
        const val UDP_PROBE_TIMEOUT_MS = 4000
        const val UDP_LISTEN_TIMEOUT_MS = 30000
        val UDP_CONTROL_MAGIC = byteArrayOf(0x53, 0x49, 0x55, 0x44, 0x50, 0x31, 0x00, 0x00)
        val SUPPORTED_SCHEMES = setOf("http", "https", "ws", "wss")
        val NO_SERVER_MSGS = arrayOf(
            "点左上角扫一扫，扫 Win 客户端二维码即可连接",
            "还没有服务器地址，先扫个码吧",
            "同一套输入框，先把电脑和手机接上线",
            "服务器未配置，吐槽栏暂时只能吐槽配置",
            "远程服务器没填，手机还不知道往哪同步",
            "IP 和端口分开填，别把整串地址塞进一个框",
            "Token 是可选的，服务端要求时再填",
            "准备好了，等你扫一下二维码"
        )
        val TYPING_MSGS = arrayOf(
            "收到，正在准备同步",
            "你打字，我盯着",
            "输入变化已捕获",
            "别急，内容正在路上",
            "这一串字看起来有点东西",
            "同步输入框已进入工作状态",
            "继续打，吐槽栏在看",
            "手机端输入中"
        )
        val IDLE_MSGS = arrayOf(
            "就绪，等待输入...",
            "输入框空着，吐槽栏也有点无聊",
            "服务器已配置，等一段文字出发",
            "可以开始输入了",
            "安静得像刚启动的输入框",
            "准备同步，等你动手",
            "当前没有内容变化",
            "SyncInput 待命中"
        )
        val AFTER_TYPING_MSGS = arrayOf(
            "停下来了？我先记着",
            "内容已更新，继续也行",
            "这一版文字先放在这里",
            "同步状态看起来不错",
            "如果对面在线，它应该也看到了",
            "输入暂歇，吐槽继续",
            "不错，已经有内容了",
            "等下一次修改"
        )
    }
}
