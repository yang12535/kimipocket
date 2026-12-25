package com.kimbox

import android.app.AlertDialog
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

class ShareImportFakeProvider : ContentProvider() {
    val queryGates = ConcurrentHashMap<String, CountDownLatch>()
    val displayNames = ConcurrentHashMap<String, String>()
    val payloads = ConcurrentHashMap<String, ByteArray>()
    private val openSeq = AtomicInteger(0)

    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String = "application/octet-stream"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        queryGates[uri.toString()]?.let { gate -> awaitIgnoring(gate) }
        val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        val name = displayNames[uri.toString()] ?: (uri.lastPathSegment ?: "shared.bin")
        val size = payloads[uri.toString()]?.size ?: 64
        cursor.addRow(arrayOf(name, size))
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: error("provider context missing")
        val bytes = payloads[uri.toString()] ?: "healthy-payload".toByteArray()
        val file = File(ctx.cacheDir, "fake-provider-${openSeq.incrementAndGet()}.bin")
        file.writeBytes(bytes)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }
}

/** 阻塞直到测试放行 readGate，忽略中断/close 模拟顽固卡死源；放行后才吐出剩余字节。 */
private class GatedStream(
    private val data: ByteArray,
    private val readGate: CountDownLatch? = null,
) : InputStream() {
    private var pos = 0
    @Volatile var closeCalled = false

    override fun read(): Int {
        val b = ByteArray(1)
        val n = read(b, 0, 1)
        return if (n < 0) -1 else b[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (readGate != null) {
            awaitIgnoring(readGate)
            if (pos >= data.size) return -1
        }
        if (pos >= data.size) return -1
        val n = minOf(len, data.size - pos)
        System.arraycopy(data, pos, b, off, n)
        pos += n
        return n
    }

    override fun close() {
        closeCalled = true
        super.close()
    }
}

private fun awaitIgnoring(gate: CountDownLatch) {
    var done = false
    while (!done) {
        try {
            gate.await()
            done = true
        } catch (_: InterruptedException) {
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareImportIssue36Test {
    companion object {
        private const val AUTHORITY = "com.kimbox.test.p2.stalling.provider"
    }

    private var fakeProvider: ShareImportFakeProvider? = null

    private fun fake(): ShareImportFakeProvider {
        fakeProvider?.let { return it }
        val created = Robolectric.setupContentProvider(ShareImportFakeProvider::class.java, AUTHORITY)
        fakeProvider = created
        return created
    }

    private fun uriFor(suffix: String): Uri = Uri.parse("content://$AUTHORITY/$suffix")

    private fun registerStream(uri: Uri, supplier: () -> InputStream) {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri, Supplier { supplier() })
    }

    @After
    fun cleanup() {
        fakeProvider?.let { fp ->
            fp.queryGates.values.forEach { it.countDown() }
        }
        while (true) {
            val d = ShadowDialog.getLatestDialog() ?: break
            if (!d.isShowing) break
            d.dismiss()
        }
        val dir = StagingArea.dir(RuntimeEnvironment.getApplication())
        dir.listFiles()?.forEach { if (it.isFile) it.delete() }
    }

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun dialogTexts(): List<String> {
        val d = ShadowDialog.getLatestDialog() ?: return emptyList()
        val decor = d.window?.decorView ?: return emptyList()
        return views(decor).filterIsInstance<TextView>().map { it.text.toString() }
    }

    private fun pumpUntil(timeoutMs: Long = 8_000L, condition: () -> Boolean): Boolean {
        val main = shadowOf(Looper.getMainLooper())
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            main.idle()
            if (condition()) return true
            Thread.sleep(25)
        }
        main.idle()
        return condition()
    }

    private fun pumpFailureDialogAndAcknowledge(timeoutMs: Long, expectedReasonPart: String): List<String> {
        val shown = pumpUntil(timeoutMs) { dialogTexts().any { it.contains(expectedReasonPart) } }
        val texts = dialogTexts()
        assertTrue("未等到包含「$expectedReasonPart」的失败清单，实际 texts=$texts, shown=$shown", shown)
        val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
        val btn = dialog?.getButton(AlertDialog.BUTTON_POSITIVE)
        assertTrue("失败弹窗应有「知道了」按钮，texts=$texts", btn != null)
        btn!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        return texts
    }

    private fun visibleNames(activity: ShareReceiveActivity): List<String> =
        StagingArea.list(activity).map { it.name }.sorted()

    private fun assertNoHiddenLeftovers(app: android.app.Application) {
        val hidden = StagingArea.dir(app).listFiles().orEmpty().filter {
            it.name.startsWith(StagingFiles.PART_PREFIX) || it.name.startsWith(StagingFiles.PENDING_PREFIX)
        }
        assertTrue("不得残留隐藏 .part/.pending：$hidden", hidden.isEmpty())
    }

    @Test
    fun stuckOpenTimesOutAndLateStreamIsClosedThenNextShareImports() {
        val app = RuntimeEnvironment.getApplication()
        val stallUri = uriFor("open-stall")
        val gate = CountDownLatch(1)
        val openStarted = CountDownLatch(1)
        val lateStream = GatedStream("late-opened-bytes".toByteArray())
        registerStream(stallUri) {
            openStarted.countDown()
            awaitIgnoring(gate)
            lateStream
        }

        val intent = Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, stallUri)
        val controller = Robolectric.buildActivity(ShareReceiveActivity::class.java, intent)
        controller.get().importTimeouts = StagingTimeouts(queryMs = 400, getTypeMs = 300, openMs = 700, readStallMs = 700, pollMs = 20)
        val activity = controller.setup().get()

        val texts = pumpFailureDialogAndAcknowledge(10_000, "来源响应超时")
        assertEquals(0L, openStarted.count)
        assertTrue(texts.any { it.contains("来源响应超时") })
        assertTrue("点「知道了」后页面结束", activity.isFinishing)
        assertTrue("超时文件不得公开到中转站", StagingArea.list(app).isEmpty())

        // 放行卡死的 open：迟到返回的流必须被主动 close，绝不落盘。
        gate.countDown()
        assertTrue("迟到返回的流应被关闭", pumpUntil(3_000) { lateStream.closeCalled })
        pumpUntil(400) { false }
        assertTrue(StagingArea.list(app).isEmpty())
        assertNoHiddenLeftovers(app)

        val okUri = uriFor("healthy-after-open-stall")
        val okBytes = "打开卡死恢复后的正常内容".toByteArray()
        fake().payloads[okUri.toString()] = okBytes
        fake().displayNames[okUri.toString()] = "healthy.txt"
        val intent2 = Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, okUri)
        val activity2 = Robolectric.buildActivity(ShareReceiveActivity::class.java, intent2).setup().get()
        assertTrue("后续正常分享不能排在卡死线程后面", pumpUntil(6_000) { activity2.isFinishing && StagingArea.list(app).isNotEmpty() })
        assertEquals(listOf("healthy.txt"), visibleNames(activity2))
        assertTrue(okBytes.contentEquals(StagingArea.list(app).single().readBytes()))
    }

    @Test
    fun stuckQueryTimesOutThenOpenFallbackStillImports() {
        val app = RuntimeEnvironment.getApplication()
        val uri = uriFor("querydoc.txt")
        val gate = CountDownLatch(1)
        fake().queryGates[uri.toString()] = gate
        val payload = "query 卡死但 open 正常".toByteArray()
        fake().payloads[uri.toString()] = payload

        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
        val controller = Robolectric.buildActivity(ShareReceiveActivity::class.java, intent)
        controller.get().importTimeouts = StagingTimeouts(queryMs = 500, getTypeMs = 300, openMs = 1_500, readStallMs = 1_500, pollMs = 20)
        val activity = controller.setup().get()

        assertTrue("query 超时后应经 open 回退成功导入并 finish", pumpUntil(8_000) { activity.isFinishing })
        gate.countDown()
        val saved = StagingArea.list(app)
        assertEquals("query 超时后按 uri 兜底名读取，仍应成功", listOf("querydoc.txt"), saved.map { it.name })
        assertTrue(payload.contentEquals(saved.single().readBytes()))
    }

    @Test
    fun stuckReadStallIsolatesHealthySiblingAndDiscardsLateOutput() {
        val app = RuntimeEnvironment.getApplication()
        val stallUri = uriFor("stall-read-1")
        val readGate = CountDownLatch(1)
        val lateStream = GatedStream(ByteArray(128) { 1 }, readGate)
        registerStream(stallUri) { lateStream }
        val okUri = uriFor("sibling.txt")
        val okBytes = "同批健康兄弟文件内容".toByteArray()
        fake().payloads[okUri.toString()] = okBytes
        fake().displayNames[okUri.toString()] = "sibling.txt"

        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(stallUri, okUri))
        val controller = Robolectric.buildActivity(ShareReceiveActivity::class.java, intent)
        controller.get().importTimeouts = StagingTimeouts(queryMs = 300, getTypeMs = 300, openMs = 800, readStallMs = 800, pollMs = 20)
        val activity = controller.setup().get()

        pumpFailureDialogAndAcknowledge(12_000, "读取超时")
        assertTrue("点「知道了」后整批结束", activity.isFinishing)
        val saved = StagingArea.list(app)
        assertEquals(listOf("sibling.txt"), saved.map { it.name })
        assertTrue(okBytes.contentEquals(saved.single().readBytes()))
        assertNoHiddenLeftovers(app)

        // 超时后才放行迟到字节：即便 worker 随后继续读，产出也会被 itemAborted/延迟清理丢弃。
        readGate.countDown()
        pumpUntil(1_200) { false }
        assertEquals(listOf("sibling.txt"), visibleNames(activity))
        assertNoHiddenLeftovers(app)
    }

    @Test
    fun userCancelDuringStuckOpenFinishesImmediatelyWithoutVisibleResidue() {
        val app = RuntimeEnvironment.getApplication()
        val uri = uriFor("cancel-during-open")
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val lateStream = GatedStream(ByteArray(32) { 3 })
        registerStream(uri) {
            started.countDown()
            awaitIgnoring(gate)
            lateStream
        }

        val intent = Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, uri)
        val controller = Robolectric.buildActivity(ShareReceiveActivity::class.java, intent)
        controller.get().importTimeouts = StagingTimeouts(queryMs = 2_000, openMs = 15_000, readStallMs = 15_000, pollMs = 20)
        val activity = controller.setup().get()

        assertTrue("provider open 应已开始", pumpUntil(3_000) { started.count == 0L })
        activity.onBackPressed()
        assertTrue("用户取消必须立即 finish，不等卡死 open", activity.isFinishing)
        pumpUntil(2_000) { StagingArea.list(app).isEmpty() }
        assertTrue(StagingArea.list(app).isEmpty())
        assertNoHiddenLeftovers(app)

        gate.countDown()
        assertTrue(pumpUntil(3_000) { lateStream.closeCalled })
        assertTrue(StagingArea.list(app).isEmpty())
        assertNoHiddenLeftovers(app)
    }

    @Test
    fun startupMaintenancePurgesStaleHiddenFilesAndOccupiedBytesCountsFreshPart() {
        val app = RuntimeEnvironment.getApplication()
        val dir = StagingArea.dir(app)
        val now = System.currentTimeMillis()
        val oldPart = File(dir, ".part-crash-old.tmp").apply {
            writeText("old-part"); assertTrue(setLastModified(now - StagingFiles.STALE_PART_MS - 10_000))
        }
        val oldPending = File(dir, ".pending-crash-old-1234.tmp").apply {
            writeText("old-pending"); assertTrue(setLastModified(now - StagingFiles.STALE_PART_MS - 10_000))
        }
        val freshPart = File(dir, ".part-active-other.tmp").apply {
            writeText("fresh-hidden-part"); assertTrue(setLastModified(now - 1_000))
        }
        assertTrue(StagingArea.occupiedBytes(app) >= freshPart.length())

        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "启动清理测试正文")
        val activity = Robolectric.buildActivity(ShareReceiveActivity::class.java, intent).setup().get()
        assertTrue(pumpUntil(6_000) { activity.isFinishing })
        assertFalse("超期 .part 应在启动时清理，不需等新文件复制", oldPart.exists())
        assertFalse("超期 .pending 应在启动时清理", oldPending.exists())
        assertTrue("未过期的在途 .part 不得误删", freshPart.exists())
        assertEquals(listOf("分享正文.txt"), StagingArea.list(app).map { it.name })
    }
}
