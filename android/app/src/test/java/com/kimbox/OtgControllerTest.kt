package com.kimbox

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Looper
import android.os.Parcelable
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.Closeable
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "zh-rCN-w390dp-h844dp-xhdpi")
class OtgControllerTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val usb get() = shadowOf(ctx.getSystemService(UsbManager::class.java))
    private val main get() = shadowOf(Looper.getMainLooper())
    private val asks = mutableListOf<PendingIntent>()
    private val opened = mutableListOf<String>()
    private val closed = mutableListOf<String>()
    private val messages = mutableListOf<String>()
    private fun controller() = OtgController(ctx, {}, { messages.add(it) },
        ask = { _, token -> asks.add(token) },
        publish = { d, path, _ ->
            opened.add(d.deviceName)
            assertEquals(OtgController.directory(ctx), path.parentFile)
            Closeable { closed.add(d.deviceName) }
        }).apply { start() }

    private fun device(bus: Int = 1, type: Int = 7, product: Int = 0x1234): UsbDevice {
        val ctor = UsbDevice::class.java.constructors.single { it.parameterCount == 10 }
        val d = ctor.newInstance("/dev/bus/usb/001/00$bus", 0x03f0, product, type, 0, 0,
            "Test", "Printer", "1.0", "secret") as UsbDevice
        UsbDevice::class.java.getMethod("setConfigurations", Array<Parcelable>::class.java)
            .invoke(d, emptyArray<Parcelable>() as Any)
        return d
    }

    @Test fun evenExistingSystemPermissionNeedsExplicitActionAndStopsIndependently() {
        val a = device()
        val b = device(2)
        usb.addOrUpdateUsbDevice(a, true)
        usb.addOrUpdateUsbDevice(b, true)
        controller().use { c ->
            assertTrue(c.needsAttention)
            assertTrue(opened.isEmpty())
            val first = c.devices.first()
            c.allow(first)
            c.allow(first)
            assertEquals(listOf(a.deviceName), opened)
            assertTrue(c.needsAttention)
            c.allow(c.devices.last())
            assertNotEquals(c.endpoint(first), c.endpoint(c.devices.last()))
            assertFalse(c.needsAttention)
            c.stop(first)
            c.scan()
            assertNull(c.endpoint(first))
            assertFalse(c.needsAttention)
            assertEquals(listOf(a.deviceName), closed)
            usb.removeUsbDevice(a)
            c.scan()
            usb.addOrUpdateUsbDevice(a, true)
            c.scan()
            assertTrue(c.needsAttention)
            assertNull(c.endpoint(first))
            c.allow(first) // 旧确认框
            assertNull(c.endpoint(first))
        }
        assertEquals(opened, closed)
    }

    @Test fun denialAndSpoofedGrantDoNotPublishAndRetryChecksRealPermission() {
        val a = device()
        usb.addOrUpdateUsbDevice(a, false)
        controller().use { c ->
            val d = c.devices.single()
            c.allow(d)
            c.allow(d)
            assertEquals(1, asks.size)
            asks.single().send(ctx, 0, Intent().putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true))
            main.idle()
            assertNull(c.pending)
            assertTrue(opened.isEmpty())
            assertFalse(c.needsAttention)
            c.allow(d)
            usb.addOrUpdateUsbDevice(a, true)
            asks.last().send()
            main.idle()
            assertEquals(listOf(a.deviceName), opened)
            assertTrue(c.endpoint(d)!!.name.matches(Regex("03f0-1234-[0-9a-f]{12}\\.sock")))
            usb.revokePermission(a, ctx.packageName)
            c.scan()
            assertEquals(opened, closed)
            assertTrue(c.needsAttention)
        }
    }

    @Test fun detachCancelsPendingEvenIfSameDeviceAddressIsReused() {
        val a = device()
        usb.addOrUpdateUsbDevice(a, false)
        controller().use { c ->
            c.allow(c.devices.single())
            val stale = shadowOf(asks.single()).savedIntent
            ctx.sendBroadcast(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, a))
            main.idle()
            assertNull(c.pending)
            usb.addOrUpdateUsbDevice(a, true)
            ctx.sendBroadcast(stale)
            main.idle()
            assertTrue(opened.isEmpty())
            assertTrue(c.needsAttention)
        }
    }

    @Test fun noCameraPermissionRequestAndTimeoutDoesNotShare() {
        usb.addOrUpdateUsbDevice(device(type = UsbConstants.USB_CLASS_VIDEO), false)
        usb.addOrUpdateUsbDevice(device(2), false)
        controller().use { c ->
            val printer = c.devices.single()
            c.allow(printer)
            main.idleFor(91, TimeUnit.SECONDS)
            assertTrue(c.needsAttention)
            assertNull(c.pending)
            assertTrue(opened.isEmpty())
            assertTrue(messages.single().contains("超时"))
        }
    }

    private fun tree(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { tree(view.getChildAt(it)) } else emptyList()

    @Test fun disablingStopsExistingSharesCancelsPendingAndPersistsAcrossRestart() {
        val a = device()
        val b = device(2)
        usb.addOrUpdateUsbDevice(a, true)
        usb.addOrUpdateUsbDevice(b, false)
        controller().use { c ->
            assertTrue(c.detectionEnabled)
            c.setForeground(true)
            c.allow(c.devices.first())
            c.allow(c.devices.last())
            val stale = shadowOf(asks.single()).savedIntent
            c.enableDetection(false)
            assertNull(c.pending)
            assertEquals(listOf(a.deviceName), closed)
            usb.addOrUpdateUsbDevice(b, true)
            ctx.sendBroadcast(stale)
            ctx.sendBroadcast(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED))
            main.idleFor(95, TimeUnit.SECONDS)
            assertTrue(c.devices.isEmpty())
            assertFalse(c.needsAttention)
            assertFalse(messages.any { it.contains("超时") })
        }
        controller().use { c ->
            c.setForeground(true)
            assertFalse(c.detectionEnabled)
            assertTrue(c.devices.isEmpty())
            c.enableDetection(true)
            assertEquals(2, c.devices.size)
            assertTrue(c.needsAttention)
            assertTrue(c.devices.all { c.endpoint(it) == null })
            assertEquals(listOf(a.deviceName), opened)
            assertEquals(1, asks.size)
        }
    }

    private fun visibleViews() = tree(ShadowDialog.getLatestDialog().window!!.decorView)
    private fun labels() = visibleViews().filterIsInstance<TextView>().map { it.text.toString() }
    private fun row(label: String): View {
        var view: View = visibleViews().filterIsInstance<TextView>().first { it.text.toString() == label }
        while (!view.isClickable) view = view.parent as View
        return view
    }

    private fun hasDot(label: String): Boolean {
        val icon = (row(label) as ViewGroup).getChildAt(0) as ViewGroup
        return icon.childCount == 2
    }

    private fun click(label: String) {
        assertTrue(row(label).performClick())
        main.idle()
    }

    @Test fun hotplugGuidesThroughAdvancedSettingsToLabAndDoesNotOpenAPrompt() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        try {
            val a = activity.get()
            val floating = tree(a.window.decorView).first { it.contentDescription?.startsWith("设置") == true }
            MainActivity::class.java.getDeclaredMethod("showSettingsDialog").apply { isAccessible = true }.invoke(a)
            val dialog = ShadowDialog.getLatestDialog()
            val printer = device()
            assertFalse(floating.contentDescription.contains("USB"))
            assertFalse(labels().any { "OTG" in it || "实验室" in it })
            assertFalse(hasDot("高级设置"))
            usb.addOrUpdateUsbDevice(printer, false)
            main.idleFor(2600, TimeUnit.MILLISECONDS)
            assertTrue(hasDot("高级设置"))
            assertTrue(floating.contentDescription.contains("USB"))
            assertTrue(labels().any { it.contains("实验室检测到 USB 设备") })
            assertFalse(labels().contains("实验室"))
            assertSame(dialog, ShadowDialog.getLatestDialog())
            click("高级设置")
            assertTrue(labels().contains("实验室"))
            assertTrue(hasDot("实验室"))
            assertTrue(labels().contains("有 USB 设备可授权给 Agent"))
            usb.removeUsbDevice(printer)
            main.idleFor(2600, TimeUnit.MILLISECONDS)
            assertFalse(floating.contentDescription.contains("USB"))
            assertFalse(hasDot("实验室"))
            assertFalse(labels().contains("有 USB 设备可授权给 Agent"))
            click("实验室")
            assertTrue(labels().any { "仍在实验阶段" in it })
            assertTrue(labels().contains("检测 OTG 设备"))
            val toggle = visibleViews().filterIsInstance<Switch>().single()
            assertTrue(toggle.isChecked)
            usb.addOrUpdateUsbDevice(printer, false)
            main.idleFor(2600, TimeUnit.MILLISECONDS)
            assertTrue(labels().any { "Printer" in it })
            visibleViews().filterIsInstance<Switch>().single().performClick()
            main.idle()
            assertFalse(visibleViews().filterIsInstance<Switch>().single().isChecked)
            assertFalse(labels().any { "Printer" in it })
            assertFalse(floating.contentDescription.contains("USB"))
            toggle.performClick()
            main.idle()
            assertTrue(labels().any { "Printer" in it })
            assertTrue(floating.contentDescription.contains("USB"))
            toggle.performClick()
            main.idle()
            click("返回高级设置")
            assertTrue(labels().contains("OTG 设备检测已关闭"))
            assertFalse(hasDot("实验室"))
            click("返回设置")
            assertFalse(labels().any { "OTG" in it || "实验室" in it })
            ShadowDialog.getLatestDialog().dismiss()
        } finally {
            activity.pause().stop().destroy()
        }
    }
}
