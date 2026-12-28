package com.haecksenwerk.nico

import android.app.PendingIntent
import android.content.*
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbManager
import android.os.*
import android.view.*
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.*
import androidx.lifecycle.lifecycleScope
import com.haecksenwerk.nico.ptp.*
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MonitorActivity : ComponentActivity() {
    private val usb by lazy { getSystemService(UsbManager::class.java)!! }
    private val prefs by lazy { getSharedPreferences("studio", MODE_PRIVATE) }
    private val permit by lazy { "$packageName.USB_PERMISSION" }
    private val amber = 0xFFFFC566.toInt()
    private val night = 0xFF14171B.toInt()
    private lateinit var screen: ScopeView
    private lateinit var rail: LinearLayout
    private lateinit var toolPanel: ScrollView
    private lateinit var badge: TextView
    private lateinit var progress: TextView
    private data class Export(val photo: PtpObjectInfo, val ratio: Float)
    private var request: Export? = null
    private var displayedPhoto: PtpObjectInfo? = null
    private val legacyPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && album) requestSave() else note("未保存，请授予照片写入权限")
    }
    private fun requestSave() {
        if (request != null) return
        val photo = displayedPhoto ?: return note("请等待照片加载")
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            legacyPermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        request = Export(photo,screen.ratio)
        progress.text = "读取 ${photo.filename} …"
        progress.isVisible = true
        bar(true)
    }
    private suspend fun exportPhoto(s: PtpSession, task: Export) {
        val photo = task.photo
        try {
            val source = java.io.File.createTempFile("camera-", ".tmp",cacheDir)
            try {
                withContext(Dispatchers.IO) {
                    val size = source.outputStream().buffered().use { s.downloadObject(photo.handle,it) }
                    check(size > 0 && (photo.objectSize !in 1L..0xfffffffeL || size == photo.objectSize)) {
                        "原图传输不完整"
                    }
                }
                progress.text = "反挤压 ${task.ratio}×   ·   正在保存…"
                val label = withContext(Dispatchers.IO) {
                    PhotoExport.save(applicationContext,source,photo.filename,task.ratio)
                }
                Toast.makeText(this,"已保存至 Pictures/NICO Studio\n$label",Toast.LENGTH_LONG).show()
            } finally { source.delete() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Toast.makeText(this,"未保存 · ${e.message}",Toast.LENGTH_LONG).show()
        } finally {
            request = null
            progress.isVisible = false
        }
    }
    private lateinit var top: LinearLayout
    private lateinit var bottom: HorizontalScrollView
    private lateinit var row: LinearLayout
    private lateinit var state: TextView
    private lateinit var stats: TextView
    private lateinit var empty: LinearLayout
    private lateinit var hint: TextView
    private lateinit var connectKey: TextView
    private var worker: Job? = null
    private var active = false
    private var manualStop = false
    private var waiting = false
    private var reconnect = false
    private var album = false
    private var selection = PhotoSelection()
    private var hasOlder = false
    private var count = 0
    private var autoReview = false
    private var viewRevision = 0
    private var overlayRevision = 0
    private var lastNotice = 0L
    private fun dp(v: Int) = (resources.displayMetrics.density * v).toInt()
    private fun now() = SystemClock.elapsedRealtime()
    private fun note(s: String) {
        if (active && now() - lastNotice > 900) {
            Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
            lastNotice = now()
        }
    }
    private fun textView(s: String, size: Float = 13f) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(10), 0, dp(10), 0)
    }
    private fun chip(s: String, selected: Boolean, click: () -> Unit) = textView(s).apply {
        setTextColor(if (selected) night else Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(if (selected) amber else 0xDB15191F.toInt())
            setStroke(dp(1), if (selected) amber else 0x55546170)
        }
        layoutParams = LinearLayout.LayoutParams(-2, dp(44)).apply { marginEnd = dp(6) }
        minWidth = dp(48)
        setOnClickListener { click() }
    }
    private fun bar(show: Boolean) {
        top.isVisible = show
        toolPanel.isVisible = show && !empty.isVisible
        bottom.isVisible = show && !empty.isVisible
    }
    private fun idle(message: String) {
        request = null
        displayedPhoto = null
        progress.isVisible = false
        badge.text = "  USB  "
        screen.frame = null
        album = false
        viewRevision++
        screen.reset()
        empty.isVisible = true
        hint.text = message
        state.text = "NICO   /   STUDIO"
        stats.text = "USB    ·    Z 30"
        bar(true)
    }
    private fun showAlbum(on: Boolean) {
        if (request != null) return note("正在保存，请稍候")
        displayedPhoto = null
        badge.text = if (on) "  SD  " else "  LIVE  "
        album = on
        selection = PhotoSelection()
        hasOlder = true
        count = 0
        viewRevision++
        screen.frame = null
        screen.reset()
        stats.text = ""
        state.text = if (on) "正在读取存储卡…" else "正在恢复取景…"
        bar(true)
        tools()
        bottom.scrollTo(0, 0)
    }
    private fun movePhoto(delta: Int) {
        if (!album || request != null) return
        if (!selection.move(delta, count, hasOlder)) {
            note(if (delta < 0) "已到最新" else "没有更早的照片")
            return
        }
        displayedPhoto = null
        screen.reset()
        if (selection.pendingAdvance) state.text = "读取更早的照片…"
    }
    private fun tools() {
        rail.removeAllViews()
        row.removeAllViews()
        fun key(label: String, selected: Boolean = false, action: () -> Unit) {
            row.addView(chip(label, selected) { if (request == null) action() })
        }
        fun side(label: String, selected: Boolean, action: () -> Unit) {
            val color = if (selected) amber else 0xFFE4E9EF.toInt()
            val mark = ScopeMark(label,color).apply { setBounds(0,0,dp(21),dp(21)) }
            rail.addView(textView(label,10f).apply {
                setTextColor(color)
                setPadding(0,dp(5),0,dp(4))
                setCompoundDrawables(null,mark,null,null)
                compoundDrawablePadding = dp(2)
                background = GradientDrawable().apply {
                    cornerRadius = dp(7).toFloat()
                    setColor(if (selected) 0xEA392B18.toInt() else 0xDA101419.toInt())
                    setStroke(dp(1),if (selected) amber else 0x404D5560)
                }
                isSelected = selected
                setOnClickListener { if (request == null) action() }
            }, LinearLayout.LayoutParams(dp(50),dp(50)).apply { bottomMargin = dp(4) })
        }
        fun save() {
            prefs.edit().putFloat("ratio", screen.ratio).putFloat("guide", screen.guide)
                .putBoolean("grid", screen.grid).putBoolean("peak", screen.peak)
                .putBoolean("zebra", screen.zebra).putBoolean("hist", screen.histogram)
                .putBoolean("auto", autoReview).apply()
            screen.invalidate()
            tools()
        }
        if (album) {
            key("保存到手机", true) { requestSave() }
            key("取景") { showAlbum(false) }
            key("‹ 较新") { movePhoto(-1) }
            key("较早 ›") { movePhoto(1) }
            key("高清") { selection.detail() }
        } else side("回看",false) { showAlbum(true) }
        key("${screen.ratio.toString().removeSuffix(".0")}×", screen.ratio != 1f) {
            val values = listOf(1f, 1.33f, 1.5f, 1.8f, 2f)
            android.app.AlertDialog.Builder(this).setTitle("反挤压倍率")
                .setSingleChoiceItems(arrayOf("1× 原始画面","1.33×","1.5×","1.8×","2×"),
                    values.indexOf(screen.ratio)) { dialog, i ->
                    screen.ratio = values[i]; screen.reset(); save(); dialog.dismiss()
                }.show()
        }
        key(if (screen.guide == 0f) "画幅" else if (screen.guide == 2.39f) "2.39:1" else "16:9",
            screen.guide != 0f) {
            screen.guide = when (screen.guide) { 0f -> 2.39f; 2.39f -> 16f/9; else -> 0f }
            save()
        }
        side("网格", screen.grid) { screen.grid = !screen.grid; save() }
        side("峰值", screen.peak) { screen.peak = !screen.peak; overlayRevision++; save() }
        side("斑马", screen.zebra) { screen.zebra = !screen.zebra; overlayRevision++; save() }
        side("直方图", screen.histogram) { screen.histogram = !screen.histogram; overlayRevision++; save() }
        if (!album) key("拍后回显", autoReview) { autoReview = !autoReview; save() }
        key("断开") {
            manualStop = true
            reconnect = false
            worker?.cancel()
            idle("已断开 · 点击下方重新连接")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        screen = ScopeView(this).apply {
            ratio = prefs.getFloat("ratio", 2f)
            guide = prefs.getFloat("guide", 0f)
            grid = prefs.getBoolean("grid", false)
            peak = prefs.getBoolean("peak", false)
            zebra = prefs.getBoolean("zebra", false)
            histogram = prefs.getBoolean("hist", false)
            turnPage = { movePhoto(it) }
            tap = { if (request == null && !empty.isVisible) bar(!this@MonitorActivity.top.isVisible) }
        }
        autoReview = prefs.getBoolean("auto", false)
        root.addView(screen, FrameLayout.LayoutParams(-1,-1))
        val chrome = FrameLayout(this)
        root.addView(chrome, FrameLayout.LayoutParams(-1,-1))
        ViewCompat.setOnApplyWindowInsetsListener(chrome) { v, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        top = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xE4080B10.toInt(),0x7406090C))
        }
        state = textView("", 13f).apply {
            setTextColor(amber); gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        stats = textView("", 12f).apply { typeface = Typeface.MONOSPACE }
        badge = textView("  USB  ",11f).apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0,0,0,0)
            setTextColor(night)
            background = GradientDrawable().apply { cornerRadius = dp(3).toFloat(); setColor(0xFF75ECC1.toInt()) }
        }
        top.addView(badge,LinearLayout.LayoutParams(-2,dp(19)).apply { marginStart = dp(12) })
        top.addView(state, LinearLayout.LayoutParams(0,-1,1f))
        top.addView(stats)
        chrome.addView(top, FrameLayout.LayoutParams(-1,dp(32),Gravity.TOP))
        row = LinearLayout(this).apply { gravity = Gravity.CENTER; setPadding(dp(10),0,dp(4),0) }
        bottom = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,intArrayOf(0xDD06080A.toInt(),0x00000000))
            addView(row, ViewGroup.LayoutParams(-2,-1))
        }
        chrome.addView(bottom, FrameLayout.LayoutParams(-1,dp(56),Gravity.BOTTOM))
        rail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        toolPanel = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(rail)
        }
        chrome.addView(toolPanel, FrameLayout.LayoutParams(dp(50),-2,Gravity.END or Gravity.CENTER_VERTICAL).apply {
            marginEnd = dp(10); topMargin = dp(38); bottomMargin = dp(62)
        })
        progress = textView("",14f).apply {
            setTextColor(amber)
            background = GradientDrawable().apply {
                setColor(0xF0121519.toInt()); cornerRadius = dp(8).toFloat()
            }
            isVisible = false
        }
        chrome.addView(progress, FrameLayout.LayoutParams(-2,dp(48),Gravity.CENTER))
        empty = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        empty.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF10161C.toInt(),0xFF06080B.toInt())).apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            gradientRadius = dp(300).toFloat()
        }
        empty.addView(ImageView(this).apply { setImageDrawable(ScopeMark("取景",amber)) },
            LinearLayout.LayoutParams(dp(56),dp(56)))
        empty.addView(textView("NICO  STUDIO",22f).apply {
            letterSpacing = 0.15f; typeface = Typeface.DEFAULT_BOLD
        })
        empty.addView(textView("Z 30    /    USB MONITOR",11f).apply {
            setTextColor(amber); typeface = Typeface.MONOSPACE
        })
        hint = textView("",14f).apply { setTextColor(0xFFB8C2D0.toInt()) }
        empty.addView(hint, LinearLayout.LayoutParams(-1, dp(52)))
        connectKey = chip("  连接相机  ",true) { manualStop = false; connect() }
        empty.addView(connectKey)
        chrome.addView(empty, FrameLayout.LayoutParams(-1,-1))
        top.bringToFront()
        setContentView(root)
        WindowCompat.getInsetsController(window,root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        idle("使用 USB 数据线连接相机并开机")
        tools()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    screen.zoomed() -> screen.reset()
                    album -> showAlbum(false)
                    !top.isVisible -> bar(true)
                    else -> finish()
                }
            }
        })
        androidx.core.content.ContextCompat.registerReceiver(this, receiver, IntentFilter().apply {
            addAction(permit)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    private fun camera() = usb.deviceList.values.singleOrNull { it.vendorId == PtpConstants.NIKON_VENDOR_ID }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                permit -> {
                    waiting = false
                    if (camera()?.let { usb.hasPermission(it) } == true) connect()
                    else idle("未获得 USB 授权，请点击连接重试")
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (camera() == null) {
                    waiting = false
                    worker?.cancel()
                    idle("连接已断开，请检查 USB 数据线")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (camera() != null) {
                    manualStop = false
                    connect()
                }
            }
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) { manualStop = false; connect() }
    }
    override fun onStart() { super.onStart(); active = true; connect() }
    override fun onStop() {
        active = false
        waiting = false
        worker?.cancel()
        idle("已暂停")
        super.onStop()
    }
    override fun onDestroy() { unregisterReceiver(receiver); super.onDestroy() }

    private fun connect() {
        if (!active || manualStop || waiting) return
        if (worker?.isCompleted == false) {
            if (worker?.isActive == false) reconnect = true
            return
        }
        val device = camera() ?: return idle("请接入一台尼康相机，确认 USB 支持数据传输")
        if (!usb.hasPermission(device)) {
            waiting = true
            idle("请允许 NICO Studio 访问 USB 设备")
            usb.requestPermission(device, PendingIntent.getBroadcast(this, 0,
                Intent(permit).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
            return
        }
        idle("正在连接…")
        worker = lifecycleScope.launch {
            try {
                monitor(PtpTransport(usb,device))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                idle("连接中断 · ${e.message?.take(55) ?: "请重新连接相机"}")
            } finally {
                if (reconnect) { reconnect = false; screen.post { connect() } }
            }
        }
    }

    private suspend fun decode(bytes: ByteArray): MonitorFrame? {
        val peak = screen.peak
        val zebra = screen.zebra
        val hist = screen.histogram
        return withContext(Dispatchers.Default) { renderFrame(bytes,peak,zebra,hist) }
    }

    // Only this coroutine owns the PTP session. Leave card browsing at a transaction boundary.
    private suspend fun browse(s: PtpSession, rev: Int) {
        fun here() = album && rev == viewRevision
        val pick = selection
        val cursor = RecentPhotos(s.getStorageIds(), { sid, parent ->
            val reply = s.sendCommandReadAllData(PtpConstants.OP_GET_OBJECT_HANDLES, listOf(sid,0L,parent))
            if (reply.response.code != PtpConstants.RC_OK || reply.payload.size < 4) longArrayOf()
            else {
                val buf = ByteBuffer.wrap(reply.payload).order(ByteOrder.LITTLE_ENDIAN)
                LongArray(buf.int.coerceIn(0,buf.remaining()/4)) { buf.int.toLong() and 0xffffffffL }
            }
        }, { handle ->
            try { s.getObjectInfo(handle) } catch (_: PtpResponseException) { null }
        })
        val thumbs = android.util.LruCache<Long,ByteArray>(12)
        suspend fun thumbnail(id: Long): ByteArray? {
            thumbs.get(id)?.let { return it }
            return try {
                s.getThumb(id).also { if (it.size <= 512 * 1024) thumbs.put(id,it) }
            } catch (_: PtpResponseException) { null }
        }
        var page = 1
        var displayed = -1
        var drawnOverlay = -1
        var displayedId = -1L
        var fullData: ByteArray? = null
        var fullId = -1L
        var prefetched = -1
        fun updateCounter() {
            stats.text = if (count == 0) "" else "${pick.index+1} / $count" + if (hasOlder) "+" else ""
        }
        while (here()) {
            val task = request
            if (task != null) {
                exportPhoto(s,task)
                continue
            }
            // Show one frame before filling the first page. A new page is requested only at its edge.
            if (page > 0 || pick.pendingAdvance) {
                val first = page == 1
                val before = cursor.photos.size
                cursor.nextPage(if (first) 1 else if (page == 9) 9 else 10) { here() }
                if (!here()) return
                count = cursor.photos.size
                hasOlder = cursor.more
                page = if (first && count == 1 && hasOlder) 9 else 0
                if (!first || count == 0) pick.finishPage(count)
                updateCounter()
                if (count == 0 && !hasOlder) {
                    note("没有可读取的照片，请检查存储卡")
                    showAlbum(false)
                    return
                }
                if (count == before && hasOlder) {
                    state.text = "本批无照片，点「较早」继续"
                } else if (count == before && !hasOlder) {
                    note("没有更早的照片")
                    displayed = -1
                }
            }
            if (count == 0) { delay(40); continue }
            val pos = pick.index
            val ticket = pick.generation
            val overlay = overlayRevision
            val item = cursor.photos[pos]
            val id = item.handle
            fun current() = here() && ticket == pick.generation && !pick.pendingAdvance
            if (displayed != ticket || drawnOverlay != overlay || displayedId != id) {
                updateCounter()
                state.text = "读取   ·   ${item.filename}"
                if (displayedId != id) {
                    displayedPhoto = null
                    screen.frame = null
                    fullData = null
                    fullId = -1L
                }
                val preview = thumbnail(id)
                if (!current()) continue
                val canRead = item.objectFormat == PtpConstants.OBJ_FORMAT_JPEG && item.objectSize in 1L..16777216L
                if ((pick.hd || preview == null || preview.isEmpty()) && fullId != id && canRead && current()) {
                    state.text = "读取高清   ·   ${item.filename}"
                    val bytes = try { s.getPartialObject(id,0L,item.objectSize) }
                        catch (_: PtpResponseException) { null }
                    if (!current()) continue
                    if (bytes != null && bytes.size.toLong() == item.objectSize) {
                        fullId = id
                        fullData = bytes
                    }
                }
                val full = fullId == id && pick.hd
                val data = if (full || preview == null || preview.isEmpty()) fullData else preview
                val picture = data?.let { decode(it) }
                if (!current() || overlayRevision != overlay) continue
                screen.frame = picture
                displayedPhoto = if (picture == null) null else item
                val kind = when {
                    picture == null -> "无法解码"
                    data === fullData -> "JPEG"
                    pick.hd -> "仅缩略图"
                    else -> "预览"
                }
                state.text = "$kind   ·   ${item.filename}"
                displayed = ticket
                displayedId = id
                drawnOverlay = overlay
                if (page == 9) continue
            } else if (prefetched != ticket && pos+1 < count) {
                prefetched = ticket
                thumbnail(cursor.photos[pos+1].handle)
            }
            delay(25)
        }
    }

    private suspend fun monitor(t: PtpTransport) {
        val s = PtpSession(t)
        var opened = false
        var live = false
        suspend fun start() {
            for (attempt in 1..8) {
                val rc = s.startLiveView()
                if (rc == PtpConstants.RC_OK) {
                    live = true
                    delay(250)
                    return
                }
                if (rc != PtpConstants.RC_DEVICE_BUSY) error("取景 0x${rc.toString(16)}")
                delay(300)
            }
            error("相机忙，请稍后重试")
        }
        suspend fun stop() {
            if (!live) return
            val rc = s.sendCommand(PtpConstants.OP_NIKON_END_LIVEVIEW).code
            if (rc != PtpConstants.RC_OK && rc != PtpConstants.RC_NIKON_NOT_LIVEVIEW)
                error("停止取景 0x${rc.toString(16)}")
            live = false
        }
        try {
            check(withContext(Dispatchers.IO) { t.open() }) { "USB 接口被占用，请退出其他相机应用" }
            s.requireOk(s.openSession(),"Open")
            opened = true
            album = false
            tools()
            bottom.scrollTo(0,0)
            var lastEvent = 0L
            var since = now()
            var frames = 0
            var missed = 0
            var restarts = 0
            var drainEvents = true
            while (currentCoroutineContext().isActive) {
                if (album) {
                    val rev = viewRevision
                    stop()
                    if (album && rev == viewRevision) {
                        try { browse(s,rev) }
                        catch (e: PtpResponseException) {
                            note("回看不可用 · 0x${e.code.toString(16)}")
                            if (album && rev == viewRevision) showAlbum(false)
                        }
                    }
                    if (!album) { state.text = "正在恢复取景…"; stats.text = "" }
                    drainEvents = true
                    continue
                }
                if (!live) {
                    start()
                    since = now()
                    frames = 0
                    missed = 0
                }
                val rev = viewRevision
                val bytes = try { s.getLiveViewImage()?.jpeg } catch (e: PtpException) {
                    when (e.message) {
                        "NotLiveView" -> {
                            live = false
                            check(++restarts <= 4) { "相机已退出取景" }
                            delay(450)
                            continue
                        }
                        "DeviceBusy" -> null
                        else -> throw e
                    }
                }
                if (bytes == null) {
                    if (++missed == 15) state.text = "等待相机…"
                    check(missed < 100) { "未收到预览帧" }
                    delay(70)
                    continue
                }
                val image = decode(bytes) ?: error("无法解码预览")
                if (album || rev != viewRevision) continue
                restarts = 0
                missed = 0
                if (empty.isVisible) { empty.isVisible = false; bar(true) }
                badge.text = "  LIVE  "
                state.text = "Z 30    /    USB"
                screen.frame = image
                frames++
                val elapsed = now()-since
                if (elapsed >= 1000 || stats.text.isEmpty()) {
                    val rate = if (elapsed >= 1000) "${frames*1000/elapsed} fps" else "USB"
                    stats.text = "${image.bitmap.width} × ${image.bitmap.height}    ·    $rate"
                    if (elapsed >= 1000) { since = now(); frames = 0 }
                }
                if (!autoReview) drainEvents = true
                if (autoReview && now()-lastEvent > 450) {
                    lastEvent = now()
                    val event = s.getNikonEvents().lastOrNull { it.first == PtpConstants.EVENT_OBJECT_ADDED }
                    if (!drainEvents && event != null && !album) {
                        val thumb = try { s.getThumb(event.second.toLong() and 0xffffffffL) }
                            catch (_: PtpResponseException) { null }
                        val photo = thumb?.let { decode(it) }
                        if (photo != null && rev == viewRevision) {
                            state.text = "拍后回显   ·   缩略图"
                            screen.frame = photo
                            val until = now()+1800
                            while (now() < until && rev == viewRevision && autoReview) delay(60)
                            since = now()
                            frames = 0
                        }
                    }
                    drainEvents = false
                }
                delay(12)
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { stop() }
                if (opened) runCatching { s.closeSession() }
                withContext(Dispatchers.IO) { t.close() }
            }
        }
    }
}
