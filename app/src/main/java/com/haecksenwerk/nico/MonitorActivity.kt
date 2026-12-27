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
    private val commands = Channel<String>(Channel.CONFLATED)
    private lateinit var status: TextView
    private lateinit var preview: ImageView
    private val history = ArrayDeque<String>()
    private var ratio = 2
    private var frameAspect = 0f
    private var worker: Job? = null

    private fun log(line: String) {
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
        for (name in listOf("连接", "REC 诊断", "应用模式 9435", "A 直接取景", "停止取景", "退出应用模式", "断开", "2× / 1×", "备用 D1F0")) {
            panel.addView(Button(this).apply {
                text = name
                setOnClickListener {
                    when (name) {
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
            // Track only transitions made by this session. Never request PC control.
            var appPath = 0
            suspend fun readApp(): Int? {
                try {
                    val raw = s.getDevicePropValue(0xD1F0)
                    val value = raw.singleOrNull()?.toInt()?.and(255)
                    log("D1F0 = ${value ?: "?"}")
                    return value
                } catch (e: PtpResponseException) {
                    log("D1F0 RC 0x${e.code.toString(16)}")
                    return null
                }
            }
            var frames = 0
            var misses = 0
            fun ok(label: String, code: Int): Boolean {
                log("$label 0x${code.toString(16)}")
                return code == PtpConstants.RC_OK
            }
            suspend fun switchApp(path: Int, enable: Boolean) {
                if (live) { log("请先停止取景"); return }
                if (enable) {
                    if (appPath != 0) { log("请先退出应用模式"); return }
                    val before = readApp()
                    if (before == 1) { log("已处于应用模式"); return }
                    if (before != 0 && (before != null || path == 0xD1F0)) {
                        log("无法确认原值，跳过"); return
                    }
                }
                val value = if (enable) 1L else 0L
                withContext(NonCancellable) {
                    when (path) {
                        0x9435 -> {
                            val rc = s.sendCommand(path, listOf(value)).code
                            if (!ok("9435($value)", rc)) return@withContext
                        }
                        0xD1F0 -> try {
                            s.setDevicePropValueRaw(path, value, 0x0002)
                            log("D1F0($value) OK")
                        } catch (e: PtpResponseException) {
                            log("写 D1F0 RC 0x${e.code.toString(16)}")
                            return@withContext
                        }
                        else -> return@withContext
                    }
                    appPath = if (enable) path else 0
                    delay(300)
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
                while (isActive) {
                    val action = if (live) commands.tryReceive().getOrNull() else commands.receive()
                    when (action) {
                        "应用模式 9435" -> switchApp(0x9435, true)
                        "备用 D1F0" -> switchApp(0xD1F0, true)
                        "退出应用模式" -> switchApp(appPath, false)
                        "REC 诊断" -> {
                            readApp()
                            val stage = (if (appPath != 0) "APP" else "机身") + (if (live) "/LV" else "/待机")
                            try {
                                // Nikon MovRecProhibitCondition is a little-endian UINT32.
                                // Keep unknown bits intact. No application mode or property writes.
                                val raw = s.getDevicePropValue(0xD0A4)
                                if (raw.size == 4) {
                                    val mask = s.decodeUint32(raw) and 0xffffffffL
                                    val bits = (0..31).filter { (mask and (1L shl it)) != 0L }
                                    log("$stage D0A4\n0x${mask.toString(16).padStart(8, '0')}\nbit $bits")
                                } else {
                                    log("$stage D0A4 长度 ${raw.size}")
                                }
                            } catch (e: PtpResponseException) {
                                log("$stage D0A4 返回 0x${e.code.toString(16)}")
                            }
                        }
                        "断开" -> break
                        "停止取景" -> stopStream()
                        "A 直接取景" -> {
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
                                if (frames == 1) log("首帧 ${ratio}×")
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
                    runCatching { stopStream() }.onFailure { log("End failed") }
                    if (appPath != 0) runCatching { switchApp(appPath, false) }.onFailure { log("退出应用模式失败") }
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
