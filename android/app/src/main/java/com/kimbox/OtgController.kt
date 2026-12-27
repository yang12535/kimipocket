package com.kimbox

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.util.UUID

/** 仅在主线程管理授权。系统许可和用户本次允许交给 Agent 是两件事。 */
internal class OtgController(
    private val context: Context,
    private val changed: () -> Unit,
    private val notifyUser: (String) -> Unit,
    private val ask: (UsbDevice, PendingIntent) -> Unit = { d, result ->
        requireNotNull(context.getSystemService(UsbManager::class.java)).requestPermission(d, result)
    },
    private val publish: (UsbDevice, File, () -> Unit) -> Closeable = { device, path, failed ->
        val manager = requireNotNull(context.getSystemService(UsbManager::class.java))
        val connection = checkNotNull(manager.openDevice(device))
        try { OtgEndpoint.start(path, connection.fileDescriptor, failed) }
        finally { connection.close() }
    },
) : Closeable {
    data class Device(val name: String, val vid: Int, val pid: Int, val label: String) {
        val ids get() = "%04x:%04x".format(vid, pid)
    }

    companion object {
        fun directory(ctx: Context) = File(ctx.filesDir, "otg")
        private val filePattern = Regex("[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.sock")
    }

    private val prefs = context.getSharedPreferences("otg_lab", Context.MODE_PRIVATE)
    var detectionEnabled = prefs.getBoolean("detect", true)
        private set
    private val usb by lazy { context.getSystemService(UsbManager::class.java) }
    private val handler = Handler(Looper.getMainLooper())
    private val shared = mutableMapOf<Device, Pair<File, Closeable>>()
    private val dismissed = mutableSetOf<Device>()
    private var request: PendingIntent? = null
    private var closed = false
    private var watching = false
    private var foreground = false
    // 部分系统只用 Activity Intent 通知插入。仅在主界面可见且开关开启时补查。
    private val poll = object : Runnable {
        override fun run() {
            if (!watching || !foreground) return
            scan()
            handler.postDelayed(this, 2500)
        }
    }

    fun setForeground(visible: Boolean) {
        foreground = visible
        handler.removeCallbacks(poll)
        if (visible && watching) poll.run()
    }

    fun enableDetection(enable: Boolean) {
        if (closed || detectionEnabled == enable) return
        detectionEnabled = enable
        prefs.edit().putBoolean("detect", enable).apply()
        if (enable) watch() else stopWatching()
        changed()
    }

    private val timeout = Runnable {
        cancelRequest()
        changed()
        notifyUser("USB 授权超时，请重新选择设备")
    }
    var pending: Device? = null
        private set
    var devices: List<Device> = emptyList()
        private set
    val needsAttention get() = devices.any { needsAttention(it) }
    fun needsAttention(d: Device) = d !in shared && d != pending && d !in dismissed
    fun endpoint(d: Device): File? = shared[d]?.first

    private val receiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(ctx: Context, intent: Intent) {
            if (!watching) return
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val removed = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    devices.filter { it.name == removed?.deviceName }.forEach { forget(it) }
                    devices = devices.filterNot { it.name == removed?.deviceName }
                    scan()
                    changed()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scan()
            }
        }
    }

    private var resultReceiver: BroadcastReceiver? = null

    private fun register(filter: IntentFilter, receiver: BroadcastReceiver = this.receiver) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
    }

    private fun isPrivateDir(dir: File) = runCatching {
        dir.isDirectory && dir.canonicalFile == File(context.filesDir.canonicalFile, "otg")
    }.getOrDefault(false)

    fun start() {
        val dir = directory(context)
        // 进程非正常退出后只清理本功能留下的套接字，不递归清理目录。
        if (isPrivateDir(dir)) {
            dir.listFiles()?.filter { filePattern.matches(it.name) }?.forEach {
                runCatching { if (OsConstants.S_ISSOCK(Os.lstat(it.path).st_mode)) it.delete() }
            }
        }
        if (detectionEnabled) watch()
    }

    private fun watch() {
        if (closed || watching || usb == null) return
        try {
            register(IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED).apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            })
        } catch (_: RuntimeException) {
            return // 可选功能不可用时不阻断主界面启动
        }
        watching = true
        if (foreground) poll.run() else scan()
    }

    private fun connected(): Map<Device, UsbDevice> = try {
        usb?.deviceList.orEmpty().values.filterNot { d ->
            // 不为 USB 视频采集额外申请相机权限。
            Build.VERSION.SDK_INT >= 28 && (d.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO })
        }.associateBy { d ->
            val label = d.productName.orEmpty().replace(Regex("[\\p{Cc}\\p{Cf}]"), "").trim().take(64)
            Device(d.deviceName, d.vendorId, d.productId, label.ifBlank { "USB 设备" })
        }
    } catch (_: Exception) { emptyMap() }

    private fun permitted(d: UsbDevice) = runCatching { usb?.hasPermission(d) == true }.getOrDefault(false)

    fun scan() {
        if (closed || !watching) return
        val now = connected()
        val updated = now.keys.sortedBy { it.name }
        val lost = devices.filter { d -> d !in now || (d in shared && !permitted(now.getValue(d))) }
        if (updated == devices && lost.isEmpty()) return
        lost.forEach { forget(it) }
        // 保留仍在连接的对象身份；拔出重插后，旧确认框不得授权新设备。
        devices = updated.map { item -> devices.firstOrNull { it == item } ?: item }
        changed()
    }

    fun allow(d: Device) {
        if (!watching || pending != null || d in shared) return
        if (devices.none { it === d }) return notifyUser("设备连接已变化，请重新选择")
        val actual = connected()[d] ?: return scan()
        if (permitted(actual)) {
            share(d, actual)
        } else {
            try {
                val key = context.packageName + ".OTG." + UUID.randomUUID()
                pending = d
                val callback = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context, intent: Intent) {
                        if (intent.action != key || resultReceiver !== this || closed) return
                        cancelRequest()
                        // 不信任广播中的授权位和设备，重新向系统核对用户选择的那一台。
                        val current = connected()[d]
                        when {
                            current == null -> notifyUser("设备已断开")
                            permitted(current) -> share(d, current)
                            else -> {
                                dismissed.add(d)
                                notifyUser("未授权，可在设置中重试")
                            }
                        }
                        scan()
                        changed()
                    }
                }
                register(IntentFilter(key), callback)
                resultReceiver = callback
                val result = PendingIntent.getBroadcast(context, 0, Intent(key).setPackage(context.packageName),
                    PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
                request = result
                handler.postDelayed(timeout, 90_000)
                ask(actual, result)
            } catch (_: Exception) {
                cancelRequest()
                notifyUser("无法请求 USB 权限，请检查 OTG 连接")
            }
        }
        changed()
    }

    private fun cancelRequest() {
        handler.removeCallbacks(timeout)
        resultReceiver?.let { context.unregisterReceiver(it) }
        resultReceiver = null
        request?.cancel()
        request = null
        pending = null
    }

    private fun share(d: Device, actual: UsbDevice) {
        val dir = directory(context)
        try {
            if (!dir.exists()) dir.mkdir()
            check(isPrivateDir(dir))
            val nonce = UUID.randomUUID().toString().replace("-", "").take(12)
            val path = File(dir, "%04x-%04x-%s.sock".format(d.vid, d.pid, nonce))
            val listener = publish(actual, path) {
                handler.post {
                    if (endpoint(d) == path) {
                        forget(d)
                        changed()
                        notifyUser("OTG 端点已停止，请重新授权")
                    }
                }
            }
            shared[d] = path to listener
            dismissed.remove(d)
            notifyUser("OTG 已授权，可复制接入说明给 Agent")
        } catch (_: Exception) {
            notifyUser("无法打开 USB 设备或建立内部端点，请重新连接后再试")
        }
    }

    fun stop(d: Device) {
        if (devices.none { it === d }) return
        forget(d)
        dismissed.add(d)
        changed()
    }

    private fun forget(d: Device) {
        if (pending == d) cancelRequest()
        shared.remove(d)?.second?.close()
        dismissed.remove(d)
    }

    override fun close() {
        closed = true
        stopWatching()
    }

    private fun stopWatching() {
        if (!watching) return
        watching = false
        handler.removeCallbacks(poll)
        context.unregisterReceiver(receiver)
        cancelRequest()
        devices.forEach { forget(it) }
        dismissed.clear()
        devices = emptyList()
    }
}
