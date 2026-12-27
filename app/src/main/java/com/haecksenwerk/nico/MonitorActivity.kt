package com.haecksenwerk.nico

import android.app.PendingIntent
import android.content.Intent
import android.graphics.BitmapFactory
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.haecksenwerk.nico.ptp.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

class MonitorActivity : ComponentActivity() {
    private val usb by lazy { getSystemService(UsbManager::class.java)!! }
    private val commands = Channel<String>(Channel.BUFFERED)
    private lateinit var status: TextView
    private lateinit var preview: ImageView
    private val sessionLog = ArrayDeque<String>()
    private val history = ArrayDeque<String>()
    private var ratio = 2
    private var frameAspect = 0f
    private var worker: Job? = null

    private fun log(line: String) {
        sessionLog.addLast(line)
        if (sessionLog.size > 120) sessionLog.removeFirst()
        history.addLast(line)
        if (history.size > 8) history.removeFirst()
        status.text = history.joinToString("\n")
    }

    private fun fit() {
        if (frameAspect <= 0) return
        val box = preview.parent as FrameLayout
        val aspect = frameAspect * ratio
        val w = minOf(box.width, (box.height * aspect).toInt())
        if (w > 0) preview.layoutParams = FrameLayout.LayoutParams(
            w, (w / aspect).toInt(), android.view.Gravity.CENTER
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = LinearLayout(this).apply {
            setFitsSystemWindows(true)
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        preview = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
        val box = FrameLayout(this)
        box.addView(preview)
        box.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }
        root.addView(box, LinearLayout.LayoutParams(0, -1, 1f))
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        status = TextView(this).apply { setTextColor(-1); textSize = 13f }
        panel.addView(status)
        log("连接后先观察机身")
        for (name in listOf("连接", "REC 诊断", "A 直接取景", "试录 5 秒", "停止录像", "停止取景", "PC 接管", "应用模式 9435", "归还机身", "退出应用模式", "断开", "2× / 1×", "复制日志")) {
            panel.addView(Button(this).apply {
                text = name
                setOnClickListener {
                    when (name) {
                        "复制日志" -> {
                            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText(
                                "Z30", sessionLog.joinToString("\n")
                            ))
                        }
                        "试录 5 秒" -> {
                            val session = worker
                            if (session?.isActive == true) {
                                android.app.AlertDialog.Builder(this@MonitorActivity)
                                    .setTitle("在 Z30 存储卡上试录？")
                                    .setMessage("确认相机处于视频待机且未录像。约 5 秒后发送停止请求。请检查机身是否停止、写卡是否结束。")
                                    .setNegativeButton("取消", null)
                                    .setPositiveButton("开始试录") { _, _ ->
                                        if (worker === session && session.isActive) commands.trySend(name)
                                    }.show()
                            } else log("请先连接")
                        }
                        "连接" -> connect()
                        "2× / 1×" -> {
                            ratio = 3 - ratio
                            fit()
                            log("显示 ${ratio}×")
                        }
                        else -> if (worker?.isActive == true) commands.trySend(name)
                            else log("请先连接")
                    }
                }
            })
        }
        root.addView(ScrollView(this).apply { addView(panel) },
            LinearLayout.LayoutParams((180 * resources.displayMetrics.density).toInt(), -1))
        setContentView(root)
    }

    private fun connect() {
        if (worker?.isCompleted == false) return
        val device = usb.deviceList.values.singleOrNull { it.vendorId == PtpConstants.NIKON_VENDOR_ID }
            ?: return log("请只连接一台尼康")
        if (!usb.hasPermission(device)) {
            usb.requestPermission(device, PendingIntent.getBroadcast(this, 0,
                Intent("$packageName.USB").setPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
            return log("授权后再点连接")
        }
        while (commands.tryReceive().isSuccess) { /* discard previous session */ }
        worker = lifecycleScope.launch {
            val transport = PtpTransport(usb, device)
            val s = PtpSession(transport)
            var opened = false
            var live = false
            // The baseline monitor never requests PC control. Only the explicit PC test does.
            var pc = false
            var appPath = 0
            var movieOps = false
            var events = false
            var pendingStop = false
            var stopAt = Long.MAX_VALUE
            var lastPoll = 0L
            var initialFrames = 0
            var complete = false
            // DeviceInfo: log only relevant operation flags, never serial numbers.
            suspend fun capabilities() {
                val data = s.getDeviceInfo()
                try {
                    val buf = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    buf.position(8)
                    val chars = buf.get().toInt() and 255
                    buf.position(11 + chars * 2)
                    val count = buf.int
                    require(count in 0..(buf.remaining() / 2))
                    val ops = List(count) { buf.short.toInt() and 65535 }.toSet()
                    movieOps = 0x920A in ops && 0x920B in ops
                    events = PtpConstants.OP_NIKON_GET_EVENT in ops
                    val flags = listOf(0x9435, 0x90C2, 0x9201, 0x920A, 0x920B, 0x9439)
                    log("1001 OP " + flags.joinToString(" ") {
                        it.toString(16) + if (it in ops) "+" else "-"
                    })
                } catch (e: RuntimeException) {
                    log("1001 格式未知 len=${data.size}")
                }
            }
            suspend fun snapshot(stage: String) {
                suspend fun prop(code: Int, size: Int): String {
                    return try {
                        val raw = s.getDevicePropValue(code)
                        if (raw.size != size) "len=${raw.size}"
                        else if (size == 1) (raw[0].toInt() and 255).toString()
                        else "0x" + (s.decodeUint32(raw) and 0xffffffffL).toString(16).padStart(8, '0')
                    } catch (e: PtpResponseException) {
                        "RC=" + e.code.toString(16)
                    }
                }
                val mask = prop(0xD0A4, 4)
                val selector = prop(0xD1A6, 1)
                val cameraLv = prop(0xD1B8, 1)
                log("$stage D0A4=$mask D1A6=$selector D1B8=$cameraLv")
            }
            var frames = 0
            var misses = 0
            fun ok(label: String, code: Int): Boolean {
                log("$label 0x${code.toString(16)}")
                return code == PtpConstants.RC_OK
            }
            suspend fun switchPc(enable: Boolean) {
                if (pc == enable) { log(if (pc) "已接管" else "未接管"); return }
                if (live && enable) { log("请先停止取景"); return }
                val value = if (enable) 1 else 0
                withContext(NonCancellable) {
                    if (ok("90C2($value)", s.changeCameraMode(value))) {
                        pc = enable
                        delay(400)
                    }
                }
            }
            suspend fun switchApp(enable: Boolean) {
                if (live && enable) { log("请先停止取景"); return }
                if (enable == (appPath != 0)) { log("无需切换 9435"); return }
                val value = if (enable) 1L else 0L
                withContext(NonCancellable) {
                    val rc = s.sendCommand(0x9435, listOf(value)).code
                    if (ok("9435($value)", rc)) {
                        appPath = if (enable) 0x9435 else 0
                        delay(400)
                    }
                }
            }
            suspend fun movieEvents() {
                if (!events) return
                for ((code, param) in s.getNikonEvents()) {
                    if (code !in listOf(0xC105, 0xC108, 0xC10A)) continue
                    log("事件 ${code.toString(16)} p=${param.toUInt().toString(16)}")
                    if (code == 0xC108 || code == 0xC105) {
                        complete = code == 0xC108
                        pendingStop = false
                        stopAt = Long.MAX_VALUE
                    }
                }
            }
            suspend fun stopMovie() {
                if (!pendingStop) return
                withContext(NonCancellable) {
                    stopAt = Long.MAX_VALUE
                    log("试录期间预览帧数 ${frames - initialFrames}")
                    for (attempt in 1..3) {
                        val rc = s.sendCommand(0x920B).code
                        if (ok("920B", rc)) {
                            pendingStop = false
                            break
                        }
                        if (rc != 0x2019) break
                        delay(300)
                    }
                    if (!pendingStop && events) {
                        val end = android.os.SystemClock.elapsedRealtime() + 4500
                        while (!complete && android.os.SystemClock.elapsedRealtime() < end) {
                            delay(250)
                            movieEvents()
                        }
                    }
                    if (pendingStop) log("停止未确认，请重试停止并检查机身")
                    else if (!complete) log("未收到 C108，请检查机身写卡状态")
                }
            }
            suspend fun stopStream() {
                if (live && ok("End", s.sendCommand(PtpConstants.OP_NIKON_END_LIVEVIEW).code)) {
                    live = false
                    preview.setImageDrawable(null)
                }
            }
            try {
                check(withContext(Dispatchers.IO) { transport.open() }) { "USB open failed" }
                opened = ok("Open", s.openSession().code)
                if (!opened) return@launch
                capabilities()
                while (isActive) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (pendingStop && now >= stopAt) stopMovie()
                    if (pendingStop && now - lastPoll >= 600) {
                        lastPoll = now
                        movieEvents()
                    }
                    val action = if (live) commands.tryReceive().getOrNull() else commands.receive()
                    if (pendingStop && action != null && action != "停止录像") {
                        log("请先停止录像")
                        continue
                    }
                    when (action) {
                        "试录 5 秒" -> {
                            if (!movieOps || !live || pc || frames == 0) {
                                log("需支持 920A/B 且 A 取景有画面")
                                continue
                            }
                            val selector = s.getDevicePropValue(0xD1A6).singleOrNull()?.toInt()
                            if (selector != 1) { log("请切到视频模式"); continue }
                            log("事件轮询=$events")
                            if (events) s.getNikonEvents() // discard old notifications
                            complete = false
                            withContext(NonCancellable) {
                                pendingStop = ok("920A", s.sendCommand(0x920A).code)
                                if (pendingStop) {
                                    initialFrames = frames
                                    stopAt = android.os.SystemClock.elapsedRealtime() + 5000
                                    log("已接受，等待机身确认")
                                }
                            }
                            if (!pendingStop) snapshot("920A拒绝后")
                        }
                        "停止录像" -> if (pendingStop) stopMovie() else log("无本次试录待停止")
                        "应用模式 9435" -> { switchApp(true); snapshot("9435请求后") }
                        "PC 接管" -> { switchPc(true); snapshot("接管请求后") }
                        "归还机身" -> { switchPc(false); snapshot("归还请求后") }
                        "退出应用模式" -> { switchApp(false); snapshot("退出请求后") }
                        "REC 诊断" -> snapshot(if (live) "LV" else "待机")
                        "断开" -> break
                        "停止取景" -> stopStream()
                        "A 直接取景" -> {
                            if (pc) { log("请先归还机身"); continue }
                            if (live) continue
                            live = ok("Start", s.startLiveView())
                            if (!live) log("取景未启动")
                            frames = 0
                            misses = 0
                            delay(300)
                        }
                        null -> {
                            val jpeg = try { s.getLiveViewImage()?.jpeg }
                            catch (e: PtpException) {
                                if (e.message != "DeviceBusy") throw e
                                null
                            }
                            val bitmap = jpeg?.let { withContext(Dispatchers.Default) {
                                BitmapFactory.decodeByteArray(it, 0, it.size)
                            } }
                            if (bitmap == null) {
                                misses += 1
                                check(misses < 25) { "无有效帧" }
                            } else {
                                misses = 0
                                val aspect = bitmap.width.toFloat() / bitmap.height
                                if (aspect != frameAspect) { frameAspect = aspect; fit() }
                                preview.setImageBitmap(bitmap)
                                frames += 1
                                if (frames == 1) {
                                    log("首帧 ${ratio}×")
                                    snapshot("首帧后")
                                }
                            }
                            delay(80)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log(e.message ?: "USB error")
            } finally {
                withContext(NonCancellable) {
                    if (pendingStop) runCatching { stopMovie() }.onFailure { log("请检查机身录像状态") }
                    runCatching { stopStream() }.onFailure { log("End failed") }
                    if (appPath != 0) runCatching { switchApp(false) }.onFailure { log("退出应用模式失败") }
                    if (pc) runCatching { switchPc(false) }.onFailure { log("归还失败") }
                    if (opened) runCatching { ok("Close", s.closeSession().code) }
                        .onFailure { log("Close failed") }
                    withContext(Dispatchers.IO) { transport.close() }
                    preview.setImageDrawable(null)
                }
            }
        }
    }

    override fun onStop() {
        worker?.cancel()
        super.onStop()
    }
}
